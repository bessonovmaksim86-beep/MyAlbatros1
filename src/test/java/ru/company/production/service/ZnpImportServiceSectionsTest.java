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
import ru.company.production.repository.OperationRepository;
import ru.company.production.repository.ProductionOrderRepository;
import ru.company.production.repository.ProductSerialRepository;
import ru.company.production.repository.SerialProductionOrderRepository;
import ru.company.production.repository.ZnpImportRowRepository;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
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
    private OperationRepository operationRepository;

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
                operationRepository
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
}
