package ru.company.production.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import ru.company.production.entity.ProductType;
import ru.company.production.entity.ZnpImportKind;
import ru.company.production.entity.ZnpImportRow;
import ru.company.production.entity.ZnpImportStatus;
import ru.company.production.repository.CustomerOrderRepository;
 
import ru.company.production.repository.ProductionOrderRepository;
import ru.company.production.repository.ProductSerialRepository;
import ru.company.production.repository.SerialProductionOrderRepository;
import ru.company.production.repository.ZnpImportRowRepository;
import ru.company.production.service.ZnpKittingGroupMatcher.KittingGroup;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

/**
 * Разложение очереди буфера на четыре блока.
 *
 * <p>Смысл проверки — род строки, а не её номер. Диспетчер работает с
 * выгрузкой по родам заказов: дерево привязывается головным, подсборка
 * уходит в групповой заказ, прибор сверяется с классификатором, прочее
 * остаётся на ручное решение. Ошибка разложения в интерфейсе незаметна:
 * строка просто окажется не в том блоке, и диспетчер будет искать её не
 * там.
 *
 * <p>Главная граница — приоритет подчинённости над наименованием: заказ
 * с входящими остаётся в иерархии даже когда его изделие называет
 * подсборку. Разорвать такое дерево по блокам — значит потерять привязку
 * его частей.
 */
@ExtendWith(MockitoExtension.class)
class ZnpImportServiceSectionsTest {

    @Mock
    private ZnpImportRowRepository importRowRepository;

    @Mock
    private OneCZnpImportParser parser;

    @Mock
    private ProductionOrderRepository productionOrderRepository;

    @Mock
    private SerialProductionOrderRepository serialLinkRepository;

    @Mock
    private SerialKittingService serialKittingService;

    @Mock
    private ProductionOrderService productionOrderService;

    @Mock
    private ProductSerialRepository productSerialRepository;

    @Mock
    private ZnpImportProductMatcher productMatcher;

    @Mock
    private CustomerOrderRepository customerOrderRepository;

    @Mock
    private ZnpKittingGroupMatcher kittingGroupMatcher;

    private ZnpImportService service;

    @BeforeEach
    void setUp() {
        service = new ZnpImportService(
                importRowRepository,
                parser,
                productionOrderRepository,
                serialLinkRepository,
                serialKittingService,
                productionOrderService,
                productSerialRepository,
                customerOrderRepository,
                productMatcher,
                kittingGroupMatcher
        );
    }

    /** Строка буфера: заказ из файла, ещё не размеченный. */
    private ZnpImportRow row(long id, String number, String product) {
        ZnpImportRow row = new ZnpImportRow();

        row.setId(id);
        row.setBatchKey("выгрузка.xlsx");
        row.setLineNo((int) id);
        row.setOrderNumber(number);
        row.setProductLabel(product);
        row.setQuantity(BigDecimal.ONE);
        row.setStatus(ZnpImportStatus.PENDING);
        row.setKind(ZnpImportKind.UNKNOWN);

        return row;
    }

    /** Подбор: изделие нашлось как прибор. */
    private ZnpImportProductMatcher.ProductMatch device() {
        return new ZnpImportProductMatcher.ProductMatch(
                77L, 5116, "5116 — Прибор ПВС4",
                ProductType.DEVICE, null, "ПВС4", null, null
        );
    }

    /** Подбор: изделие не найдено. */
    private ZnpImportProductMatcher.ProductMatch none() {
        return ZnpImportProductMatcher.ProductMatch.none("не найдено");
    }

    @Nested
    @DisplayName("разложение по родам")
    class Classify {

        @Test
        @DisplayName("дерево уходит в иерархию целиком, с глубиной")
        void treeGoesToHierarchy() {
            ZnpImportRow head = row(1L, "0000007989", "Датчик ДУУ2М");
            ZnpImportRow child = row(2L, "0000007990", "Термоэлемент");
            child.setParentRow(head);

            when(importRowRepository.findByStatusOrdered(ZnpImportStatus.PENDING))
                    .thenReturn(List.of(head, child));

            ZnpImportService.ImportSections sections = service.sections();

            assertEquals(2, sections.hierarchy().size(),
                    "головной и входящий — оба в иерархии");
            assertEquals(0, sections.hierarchy().get(0).depth());
            assertEquals(1, sections.hierarchy().get(1).depth(),
                    "входящий отступает на уровень");
            assertEquals(1, sections.treeCount(),
                    "дерево одно, хотя строк две");
            assertTrue(sections.subassemblies().isEmpty());
            assertTrue(sections.devices().isEmpty());
            assertTrue(sections.unsorted().isEmpty());
        }

        @Test
        @DisplayName("одиночная подсборка — в блок подсборок")
        void singleSubassemblyGoesToSubassemblies() {
            ZnpImportRow sub = row(1L, "0000007713", "Подсборка ЯК10 468347.009");

            when(importRowRepository.findByStatusOrdered(ZnpImportStatus.PENDING))
                    .thenReturn(List.of(sub));

            ZnpImportService.ImportSections sections = service.sections();

            assertEquals(1, sections.subassemblies().size());
            assertEquals("0000007713",
                    sections.subassemblies().get(0).orderNumber());
            assertTrue(sections.hierarchy().isEmpty());
        }

        @Test
        @DisplayName("одиночный прибор из классификатора — в блок приборов")
        void deviceGoesToDevices() {
            ZnpImportRow device = row(1L, "0000007711", "Преобразователь ПВС4");

            when(importRowRepository.findByStatusOrdered(ZnpImportStatus.PENDING))
                    .thenReturn(List.of(device));
            when(productMatcher.match(any(), any(), any())).thenReturn(device());

            ZnpImportService.ImportSections sections = service.sections();

            assertEquals(1, sections.devices().size());
            assertTrue(sections.devices().get(0).matched());
            assertEquals("5116 — Прибор ПВС4",
                    sections.devices().get(0).matchLabel());
            assertTrue(sections.unsorted().isEmpty());
        }

        @Test
        @DisplayName("неотличимое изделие — в не отсортированное")
        void unknownGoesToUnsorted() {
            ZnpImportRow loose = row(1L, "0000007720", "Корпус-сфера с индикацией");

            when(importRowRepository.findByStatusOrdered(ZnpImportStatus.PENDING))
                    .thenReturn(List.of(loose));
            when(productMatcher.match(any(), any(), any())).thenReturn(none());

            ZnpImportService.ImportSections sections = service.sections();

            assertEquals(1, sections.unsorted().size());
            assertEquals("0000007720",
                    sections.unsorted().get(0).orderNumber());
        }

        @Test
        @DisplayName("подсборка с входящими остаётся в иерархии")
        void subassemblyWithChildrenStaysInHierarchy() {
            ZnpImportRow head = row(1L, "0000007713", "Подсборка ЯК10");
            ZnpImportRow child = row(2L, "0000007714", "Плата переходная");
            child.setParentRow(head);

            when(importRowRepository.findByStatusOrdered(ZnpImportStatus.PENDING))
                    .thenReturn(List.of(head, child));

            ZnpImportService.ImportSections sections = service.sections();

            assertEquals(2, sections.hierarchy().size(),
                    "дерево подсборки не разрывается по блокам");
            assertTrue(sections.subassemblies().isEmpty(),
                    "подсборка с детьми — не одиночная, в иерархии");
        }
    }

    @Nested
    @DisplayName("свёртки блоков")
    class Totals {

        @Test
        @DisplayName("пустая очередь пуста во всех блоках")
        void emptyQueue() {
            when(importRowRepository.findByStatusOrdered(ZnpImportStatus.PENDING))
                    .thenReturn(List.of());

            ZnpImportService.ImportSections sections = service.sections();

            assertTrue(sections.isEmpty());
            assertEquals(0, sections.total());
        }

        @Test
        @DisplayName("сумма блоков равна числу строк")
        void totalSumsBlocks() {
            ZnpImportRow head = row(1L, "1", "Датчик");
            ZnpImportRow child = row(2L, "2", "Термоэлемент");
            child.setParentRow(head);
            ZnpImportRow sub = row(3L, "3", "Подсборка ЯК10");
            ZnpImportRow device = row(4L, "4", "ПВС4");
            ZnpImportRow loose = row(5L, "5", "Корпус");

            when(importRowRepository.findByStatusOrdered(ZnpImportStatus.PENDING))
                    .thenReturn(List.of(head, child, sub, device, loose));
            lenient().when(productMatcher.match(any(), any(), any()))
                    .thenAnswer(invocation -> "ПВС4".equals(
                                    invocation.getArgument(0))
                            ? device()
                            : none());

            ZnpImportService.ImportSections sections = service.sections();

            assertEquals(5, sections.total(),
                    "каждая строка попадает ровно в один блок");
        }
    }

    @Nested
    @DisplayName("совпадение блока с ТП")
    class TechProcessMatch {

        /** Группа комплектования с названием изделия для сверки. */
        private KittingGroup group(int slot, String itemName) {
            return new KittingGroup(
                    slot,
                    null,
                    itemName,
                    100L + slot,
                    "Операция " + slot,
                    List.of(100L + slot),
                    List.of("Операция " + slot)
            );
        }

        /** Сверка названий так же, как в матчере: по вхождению. */
        private void stubTitleMatch() {
            lenient().when(kittingGroupMatcher.matchTitle(
                            anyString(), anyString()))
                    .thenAnswer(invocation -> {
                        String product = invocation.getArgument(0);
                        String title = invocation.getArgument(1);
                        String left = product.toLowerCase().trim();
                        String right = title.toLowerCase().trim();
                        return !left.isEmpty() && !right.isEmpty()
                                && (left.contains(right)
                                    || right.contains(left));
                    });
        }

        @Test
        @DisplayName("все строки блока совпали — код ТП и точное совпадение")
        void exactMatchShowsProcessCode() {
            ZnpImportRow head = row(1L, "00000009198",
                    "Измеритель температуры многоканальный ДТМ3 Исполнение 0");
            ZnpImportRow sensor = row(2L, "00000009199",
                    "Измеритель температуры многоточечный ДТМ3-10");
            sensor.setChangeLabel("1-16,00-0-16-00-1-0-0-0-100-3-I");
            sensor.setParentRow(head);
            ZnpImportRow cell = row(3L, "00000009200",
                    "Элемент чувствительный в сборе(гибкий  без инд. Exd), HART");
            cell.setParentRow(sensor);
            ZnpImportRow termo = row(4L, "00000009201", "Термоэлемент");
            termo.setParentRow(cell);
            ZnpImportRow plate = row(5L, "00000009202",
                    "Элемент чувствительный в сборе (Пайка проводов к плате)");
            plate.setParentRow(termo);

            when(importRowRepository.findByStatusOrdered(ZnpImportStatus.PENDING))
                    .thenReturn(List.of(head, sensor, cell, termo, plate));

            when(productMatcher.match(any(), any(), any()))
                    .thenAnswer(invocation -> {
                        String label = invocation.getArgument(0);
                        if (label != null && label.contains("ДТМ3 Исполнение")) {
                            return new ZnpImportProductMatcher.ProductMatch(
                                    1569L, 3004, "3004 — Система ДТМ3",
                                    ProductType.SYSTEM, null, "ДТМ3",
                                    List.of(), null);
                        }
                        if (label != null && label.contains("ДТМ3-10")) {
                            return new ZnpImportProductMatcher.ProductMatch(
                                    1081L, 1081, "1081 — 10-X-X",
                                    ProductType.SENSOR, 1L, "ДТМ3-10",
                                    List.of(), null);
                        }
                        return none();
                    });

            when(kittingGroupMatcher.groupsOf(1081L)).thenReturn(List.of(
                    group(1, "Измеритель температуры многоточечный ДТМ3-10"),
                    group(2, "Элемент чувствительный в сборе(гибкий  без инд. Exd), HART"),
                    group(3, "Термоэлемент"),
                    group(4, "Элемент чувствительный в сборе (Пайка проводов к плате)")
            ));
            when(kittingGroupMatcher.processCodeOf(1081L)).thenReturn("ТП-046");
            stubTitleMatch();

            ZnpImportService.ImportSections sections = service.sections();

            assertEquals(5, sections.hierarchy().size());
            for (ZnpImportService.HierarchyNode node : sections.hierarchy()) {
                assertTrue(node.processMatched(),
                        "ТП с подходящими группами найден");
                assertTrue(node.exactMatch(),
                        "совпали все строки блока, включая верхнюю");
                assertEquals("ТП-046", node.processCode(),
                        "показан код точно совпавшего ТП");
            }
        }

        @Test
        @DisplayName("совпала часть строк — отметка «есть» без кода ТП")
        void partialMatchShowsYes() {
            ZnpImportRow head = row(1L, "00000009073",
                    "Измеритель уровня многофункциональный  ДУУ4МА");
            ZnpImportRow sensor = row(2L, "00000009074",
                    "Датчик уровня ультразвуковой ДУУ2М-12-1");
            sensor.setChangeLabel("12,20-0,15-ОМ1,5**-2");
            sensor.setParentRow(head);
            ZnpImportRow kit = row(3L, "00000009075",
                    "Комплект УДСФ-В-150-1,6-1");
            kit.setParentRow(sensor);
            ZnpImportRow element = row(4L, "00000009076",
                    "Элемент чувствительный в сборе");
            element.setChangeLabel("Изм.23");
            element.setParentRow(kit);

            when(importRowRepository.findByStatusOrdered(ZnpImportStatus.PENDING))
                    .thenReturn(List.of(head, sensor, kit, element));

            when(productMatcher.match(any(), any(), any()))
                    .thenAnswer(invocation -> {
                        String label = invocation.getArgument(0);
                        if (label != null && label.contains("ДУУ4МА")) {
                            return new ZnpImportProductMatcher.ProductMatch(
                                    1580L, 3015, "3015 — Система ДУУ4МА",
                                    ProductType.SYSTEM, null, "ДУУ4МА",
                                    List.of(), null);
                        }
                        if (label != null && label.contains("ДУУ2М-12-1")) {
                            return new ZnpImportProductMatcher.ProductMatch(
                                    1236L, 1236, "1236 — 12-1",
                                    ProductType.SENSOR, 2L, "ДУУ2М-12-1",
                                    List.of(), null);
                        }
                        return none();
                    });

            when(kittingGroupMatcher.groupsOf(1236L)).thenReturn(List.of(
                    group(1, "Элемент чувствительный в сборе"),
                    group(2, "Датчик уровня ультразвуковой ДУУ2М-04-1")
            ));
            when(kittingGroupMatcher.processCodeOf(1236L)).thenReturn("ТП-021");
            stubTitleMatch();

            ZnpImportService.ImportSections sections = service.sections();

            assertEquals(4, sections.hierarchy().size());
            for (ZnpImportService.HierarchyNode node : sections.hierarchy()) {
                assertTrue(node.processMatched(),
                        "ТП с подходящими группами найден");
                assertFalse(node.exactMatch(),
                        "совпали не все строки блока");
                assertNull(node.processCode(),
                        "код ТП показывается только при точном совпадении");
            }
        }

        @Test
        @DisplayName("групп ТП нет — совпадения нет")
        void noGroupsNoMatch() {
            ZnpImportRow head = row(1L, "00000009073",
                    "Измеритель уровня многофункциональный  ДУУ4МА");
            ZnpImportRow sensor = row(2L, "00000009074",
                    "Датчик уровня ультразвуковой ДУУ2М-12-1");
            sensor.setParentRow(head);

            when(importRowRepository.findByStatusOrdered(ZnpImportStatus.PENDING))
                    .thenReturn(List.of(head, sensor));

            when(productMatcher.match(any(), any(), any()))
                    .thenAnswer(invocation -> {
                        String label = invocation.getArgument(0);
                        if (label != null && label.contains("ДУУ4МА")) {
                            return new ZnpImportProductMatcher.ProductMatch(
                                    1580L, 3015, "3015 — Система ДУУ4МА",
                                    ProductType.SYSTEM, null, "ДУУ4МА",
                                    List.of(), null);
                        }
                        if (label != null && label.contains("ДУУ2М-12-1")) {
                            return new ZnpImportProductMatcher.ProductMatch(
                                    1236L, 1236, "1236 — 12-1",
                                    ProductType.SENSOR, 2L, "ДУУ2М-12-1",
                                    List.of(), null);
                        }
                        return none();
                    });

            when(kittingGroupMatcher.groupsOf(1236L)).thenReturn(List.of());
            when(kittingGroupMatcher.groupsOf(1580L)).thenReturn(List.of());

            ZnpImportService.ImportSections sections = service.sections();

            assertEquals(2, sections.hierarchy().size());
            for (ZnpImportService.HierarchyNode node : sections.hierarchy()) {
                assertFalse(node.processMatched());
                assertFalse(node.exactMatch());
                assertNull(node.processCode());
            }
        }
    }
}
