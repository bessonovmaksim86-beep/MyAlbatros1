package ru.company.production.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import ru.company.production.entity.ProductSerial;
import ru.company.production.entity.ProductType;
import ru.company.production.entity.ProductionOrder;
import ru.company.production.entity.ZnpImportKind;
import ru.company.production.entity.ZnpImportRow;
import ru.company.production.entity.ZnpImportStatus;
import ru.company.production.entity.ZnpKind;
import ru.company.production.repository.ProductionOrderRepository;
import ru.company.production.repository.ProductSerialRepository;
import ru.company.production.repository.SerialProductionOrderRepository;
import ru.company.production.repository.ZnpImportRowRepository;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Разбор дерева выгрузки, предзаполнение групповой формы и отбор
 * выпусков — три вещи, которые диспетчер видит на странице привязки
 * и в форме группового ЗНП.
 *
 * <p>Смысл проверок в одном: система обязана показать диспетчеру, ЧТО
 * она поняла из выгрузки, до того как что-либо создаст. Молча
 * распределить нерасшифрованное изделие или предложить выпуск с
 * занятыми операциями — значит отдать в производство документ,
 * который потом нельзя разобрать, не трогая выпуск.
 */
@ExtendWith(MockitoExtension.class)
class ZnpImportServiceBreakdownTest {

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
                productMatcher
        );
    }

    /* ================================================================
     * Хелперы
     * ================================================================ */

    private ZnpImportRow row(long id, String number, String product) {

        ZnpImportRow row = new ZnpImportRow();

        row.setId(id);
        row.setBatchKey("выгрузка.xlsx");
        row.setLineNo((int) id);
        row.setOrderNumber(number);
        row.setProductLabel(product);
        row.setQuantity(BigDecimal.ONE);
        row.setStatus(ZnpImportStatus.PENDING);
        row.setKind(ZnpImportKind.PRODUCTION);

        return row;
    }

    private ZnpImportRow child(ZnpImportRow parent, long id, String number,
                               String product) {

        ZnpImportRow row = row(id, number, product);

        row.setParentNumber(parent.getOrderNumber());
        row.setParentRow(parent);

        return row;
    }

    private static ZnpImportProductMatcher.ProductMatch found(
            long classifierId, int code, ProductType type, Long sensorClassId
    ) {
        return new ZnpImportProductMatcher.ProductMatch(
                classifierId,
                code,
                code + " — " + type.getDisplayName(),
                type,
                sensorClassId,
                "ТОКЕН",
                List.of(),
                null
        );
    }

    private static ZnpImportProductMatcher.ProductMatch notFound(
            String problem
    ) {
        return new ZnpImportProductMatcher.ProductMatch(
                null, null, null, null, null, null, List.of(), problem
        );
    }

    /* ================================================================
     * Разбор дерева
     * ================================================================ */

    @Nested
    @DisplayName("разбор дерева")
    class Breakdown {

        @Test
        @DisplayName("головной заказ и входящие идут сверху вниз с уровнями")
        void walksTreeWithDepth() {

            ZnpImportRow head = row(1L, "0000008138",
                    "Измеритель уровня многофункциональный ДУУ4МА");
            ZnpImportRow sensor = child(head, 2L, "0000008139",
                    "Датчик уровня ультразвуковой ДУУ2М-01-1");
            ZnpImportRow element = child(sensor, 3L, "0000008140",
                    "Элемент чувствительный в сборке УНКР.433649.014");

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));
            when(importRowRepository.findByStatusOrdered(
                    ZnpImportStatus.PENDING))
                    .thenReturn(List.of(head, sensor, element));

            when(productMatcher.match(any(), any(), any()))
                    .thenReturn(found(10L, 1010, ProductType.SENSOR, 100L))
                    .thenReturn(found(11L, 1111, ProductType.SENSOR, 101L))
                    .thenReturn(found(12L, 1212, ProductType.CELL, null));

            List<ZnpImportService.TreeRow> tree = service.treeBreakdown(1L);

            assertEquals(3, tree.size());
            assertEquals(0, tree.get(0).depth());
            assertEquals(1, tree.get(1).depth());
            assertEquals(2, tree.get(2).depth(),
                    "внук обязан отступить на два уровня, а не на один");

            assertEquals("0000008138", tree.get(0).orderNumber());
            assertTrue(tree.get(0).matched());
        }

        @Test
        @DisplayName("головной заказ датчика помечается ЗНП на датчик")
        void namesSensorRoleForHead() {

            ZnpImportRow head = row(1L, "0000008138",
                    "Измеритель уровня многофункциональный ДУУ4МА");

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));
            when(importRowRepository.findByStatusOrdered(
                    ZnpImportStatus.PENDING))
                    .thenReturn(List.of(head));
            when(productMatcher.match(any(), any(), any()))
                    .thenReturn(found(10L, 1010, ProductType.SENSOR, 100L));

            List<ZnpImportService.TreeRow> tree = service.treeBreakdown(1L);

            assertTrue(tree.get(0).role().contains("датчик"),
                    tree.get(0).role());
        }

        @Test
        @DisplayName("система головного заказа видна как ЗНП на систему")
        void namesSystemRoleForHead() {

            ZnpImportRow head = row(1L, "0000009991",
                    "Система контроля 468369.012-01-КС");

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));
            when(importRowRepository.findByStatusOrdered(
                    ZnpImportStatus.PENDING))
                    .thenReturn(List.of(head));
            when(productMatcher.match(any(), any(), any()))
                    .thenReturn(found(10L, 1010, ProductType.SYSTEM, null));

            assertTrue(service.treeBreakdown(1L).get(0).role()
                    .contains("систему"));
        }

        @Test
        @DisplayName("штанга называется комплектованием штанг")
        void recognisesShaftLine() {

            ZnpImportRow head = row(1L, "0000008141", "Штанга УНКР.433649.020");
            ZnpImportRow shaft = child(head, 2L, "0000008142",
                    "Комплектование на штангу");

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));
            when(importRowRepository.findByStatusOrdered(
                    ZnpImportStatus.PENDING))
                    .thenReturn(List.of(head, shaft));
            when(productMatcher.match(any(), any(), any()))
                    .thenReturn(found(10L, 1010, ProductType.SENSOR, 100L))
                    .thenReturn(notFound("нет такого изделия"));

            List<ZnpImportService.TreeRow> tree = service.treeBreakdown(1L);

            assertEquals("комплектование штанг", tree.get(1).role(),
                    "слово «штанга» важнее подобранного изделия");
        }

        @Test
        @DisplayName("нерасшифрованное изделие остаётся с причиной")
        void keepsProblemText() {

            ZnpImportRow head = row(1L, "0000008143", "Заглушка 469999.001");

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));
            when(importRowRepository.findByStatusOrdered(
                    ZnpImportStatus.PENDING))
                    .thenReturn(List.of(head));
            when(productMatcher.match(any(), any(), any()))
                    .thenReturn(notFound("обозначение не найдено"));

            ZnpImportService.TreeRow line = service.treeBreakdown(1L).get(0);

            assertFalse(line.matched());
            assertTrue(line.hasProblem());
            assertEquals("обозначение не найдено", line.problem());
        }

        @Test
        @DisplayName("разбор требует необработанной строки")
        void rejectsProcessedRow() {

            ZnpImportRow head = row(1L, "0000008138", "Датчик ДУУ4МА");

            head.setStatus(ZnpImportStatus.DONE);

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));

            assertThrows(IllegalStateException.class,
                    () -> service.treeBreakdown(1L));
        }
    }

    /* ================================================================
     * Предзаполнение формы группового ЗНП
     * ================================================================ */

    @Nested
    @DisplayName("предзаполнение групповой формы")
    class Prefill {

        @Test
        @DisplayName("номер, количество и изделие приезжают в форму")
        void carriesNumberQuantityAndClassifier() {

            ZnpImportRow head = row(1L, "0000007003", "Подсборка ЯТВ11Р");

            head.setQuantity(new BigDecimal("80"));

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));
            when(productMatcher.match(any(), any(), any()))
                    .thenReturn(found(5116L, 5116, ProductType.CELL, null));

            ZnpImportService.GroupPrefill prefill = service.groupPrefill(1L);

            assertEquals("0000007003", prefill.orderNumber());
            assertEquals(0, new BigDecimal("80")
                    .compareTo(prefill.quantity()));
            assertEquals(5116L, prefill.classifierId());
            assertTrue(prefill.hasClassifier());
        }

        @Test
        @DisplayName("ячейка подходит заказу на ячейки")
        void cellFitsCellKind() {

            ZnpImportRow head = row(1L, "0000007003", "Подсборка ЯТВ11Р");

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));
            when(productMatcher.match(any(), any(), any()))
                    .thenReturn(found(5116L, 5116, ProductType.CELL, null));

            ZnpImportService.GroupPrefill prefill = service.groupPrefill(1L);

            assertTrue(prefill.fitsKind(ZnpKind.GROUP_CELL));
            assertFalse(prefill.fitsKind(ZnpKind.GROUP_DEVICE),
                    "справочник приборов ячейку не покажет");
        }

        @Test
        @DisplayName("комплектующему предзаполнение изделия не предлагается")
        void kittingKindHasNoClassifierList() {

            ZnpImportRow head = row(1L, "0000007003", "Датчик ДУУ4МА");

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));
            when(productMatcher.match(any(), any(), any()))
                    .thenReturn(found(1010L, 1010, ProductType.SENSOR, 100L));

            assertTrue(service.groupPrefill(1L).fitsKind(ZnpKind.KITTING),
                    "у комплектования справочника изделий нет, и "
                            + "ограничивать нечего");
        }

        @Test
        @DisplayName("неподобранное изделие не подставляется, но причина есть")
        void keepsProblemWithoutClassifier() {

            ZnpImportRow head = row(1L, "0000007003", "Заглушка 469999.001");

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));
            when(productMatcher.match(any(), any(), any()))
                    .thenReturn(notFound("обозначение не найдено"));

            ZnpImportService.GroupPrefill prefill = service.groupPrefill(1L);

            assertFalse(prefill.hasClassifier());
            assertNull(prefill.classifierId());
            assertFalse(prefill.fitsKind(ZnpKind.GROUP_CELL));
            assertEquals("обозначение не найдено", prefill.problem());
            assertEquals("0000007003", prefill.orderNumber(),
                    "номер и количество диспетчер всё равно обязан увидеть");
        }

        @Test
        @DisplayName("несколько вариантов уходят в форму списком")
        void passesVariants() {

            ZnpImportRow head = row(1L, "0000007003", "Подсборка ЯПР54");

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));
            when(productMatcher.match(any(), any(), any()))
                    .thenReturn(new ZnpImportProductMatcher.ProductMatch(
                            null, null, null, ProductType.CELL, null,
                            "ЯПР54",
                            List.of("10 — ЯПР54", "11 — ЯПР54М"),
                            "несколько изделий"
                    ));

            ZnpImportService.GroupPrefill prefill = service.groupPrefill(1L);

            assertEquals(2, prefill.variants().size());
            assertFalse(prefill.hasClassifier());
        }
    }

    /* ================================================================
     * Отбор выпусков
     * ================================================================ */

    @Nested
    @DisplayName("отбор выпусков")
    class Releases {

        private ProductionOrder release(long id, String number) {

            ProductionOrder order = new ProductionOrder();

            order.setId(id);
            order.setNumber(number);
            order.setActive(true);

            return order;
        }

        /**
         * Начатое комплектование не запирает заказ.
         *
         * Раньше отбор смотрел только на корни каталога и отбрасывал
         * заказ с активными детьми: выпуск, в который уже завели
         * комплектующие, пропадал из списка вместе со своим датчиком,
         * и привязать следующий заказ дерева было некуда.
         */
        @Test
        @DisplayName("выпуск с начатым комплектованием остаётся")
        void keepsReleaseWithStartedKitting() {

            ZnpImportRow head = row(1L, "0000008138", "Датчик ДУУ4МА");

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));
            when(productionOrderRepository.findActiveRoots())
                    .thenReturn(List.of(release(119L, "ЗП-2026-022")));
            when(productMatcher.match(any(), any(), any()))
                    .thenReturn(found(1010L, 1010, ProductType.SENSOR, 100L));
            when(productSerialRepository.findOrdersWithFreeSerialOfProduct(
                    1010L, 100L))
                    .thenReturn(List.of(release(119L, "ЗП-2026-022")));

            ZnpImportService.ReleaseFilter filter =
                    service.filterReleases(1L, false);

            assertEquals(1, filter.releases().size());
            assertEquals(0, filter.hidden());

            verify(productionOrderRepository, never())
                    .existsActiveChildren(anyLong());
        }

        @Test
        @DisplayName("заказ без свободного датчика изделия отсекается")
        void hidesReleaseOfOtherProduct() {

            ZnpImportRow head = row(1L, "0000008138",
                    "Датчик уровня ультразвуковой ДУУ2М");

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));
            when(productionOrderRepository.findActiveRoots())
                    .thenReturn(List.of(release(120L, "ЗП-2026-023")));
            when(productMatcher.match(any(), any(), any()))
                    .thenReturn(found(1010L, 1010, ProductType.SENSOR, 100L));
            when(productSerialRepository.findOrdersWithFreeSerialOfProduct(
                    1010L, 100L))
                    .thenReturn(List.of());

            ZnpImportService.ReleaseFilter filter =
                    service.filterReleases(1L, false);

            assertTrue(filter.releases().isEmpty());
            assertEquals(1, filter.hidden());
        }

        @Test
        @DisplayName("подходящий заказ остаётся в списке")
        void keepsMatchingRelease() {

            ZnpImportRow head = row(1L, "0000008138",
                    "Датчик уровня ультразвуковой ДУУ2М");

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));
            when(productionOrderRepository.findActiveRoots())
                    .thenReturn(List.of(release(120L, "ЗП-2026-023")));
            when(productMatcher.match(any(), any(), any()))
                    .thenReturn(found(1010L, 1010, ProductType.SENSOR, 100L));
            when(productSerialRepository.findOrdersWithFreeSerialOfProduct(
                    1010L, 100L))
                    .thenReturn(List.of(release(120L, "ЗП-2026-023")));

            ZnpImportService.ReleaseFilter filter =
                    service.filterReleases(1L, false);

            assertEquals(1, filter.releases().size());
            assertEquals(0, filter.hidden());
        }

        /**
         * Вложенный заказ тоже предлагается: датчик может быть
         * выпущен не корневым заказом, а ЗНП внутри него, и отбор по
         * иерархии терял бы его.
         */
        @Test
        @DisplayName("вложенный заказ с датчиком виден отбору")
        void keepsNestedRelease() {

            ZnpImportRow head = row(1L, "0000008138",
                    "Датчик уровня ультразвуковой ДУУ2М");

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));
            when(productionOrderRepository.findActiveRoots())
                    .thenReturn(List.of());
            when(productMatcher.match(any(), any(), any()))
                    .thenReturn(found(1010L, 1010, ProductType.SENSOR, 100L));
            when(productSerialRepository.findOrdersWithFreeSerialOfProduct(
                    1010L, 100L))
                    .thenReturn(List.of(release(121L, "ЗНП-333")));

            assertEquals(1,
                    service.filterReleases(1L, false).releases().size());
        }

        /**
         * «Показать все заказы» отдаёт все действующие заказы и не
         * трогает подбор изделия: это аварийный путь, когда отбор
         * пуст, и сужать его по изделию нельзя.
         */
        @Test
        @DisplayName("режим «все заказы» отдаёт все действующие")
        void allReleasesSkipProductSelection() {

            when(productSerialRepository
                    .findAllActiveForReleaseSelection())
                    .thenReturn(List.of(
                            release(119L, "ЗП-2026-022"),
                            release(120L, "ЗП-2026-023")
                    ));

            ZnpImportService.ReleaseFilter filter =
                    service.filterReleases(1L, true);

            assertEquals(2, filter.releases().size());
            assertEquals(0, filter.hidden());
            verifyNoInteractions(productMatcher, importRowRepository);
            verify(productionOrderRepository, never())
                    .findActiveRoots();
        }

        @Test
        @DisplayName("нерасшифрованное изделие не запирает список")
        void unmatchableProductKeepsReleases() {

            ZnpImportRow head = row(1L, "0000008138", "Заглушка 469999.001");

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));
            when(productionOrderRepository.findActiveRoots())
                    .thenReturn(List.of(release(120L, "ЗП-2026-023")));
            when(productMatcher.match(any(), any(), any()))
                    .thenReturn(notFound("обозначение не найдено"));

            ZnpImportService.ReleaseFilter filter =
                    service.filterReleases(1L, false);

            assertEquals(1, filter.releases().size(),
                    "пробел в классификаторе не имеет права лишать "
                            + "диспетчера работы");
            verifyNoInteractions(productSerialRepository);
        }

        @Test
        @DisplayName("обработка выпуска по изделию сверяется по роду датчика")
        void matchesBySensorClassAsWell() {

            ZnpImportRow head = row(1L, "0000008138",
                    "Датчик уровня ультразвуковой ДУУ2М");

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));
            when(productionOrderRepository.findActiveRoots())
                    .thenReturn(List.of(release(120L, "ЗП-2026-023")));
            when(productMatcher.match(any(), any(), any()))
                    .thenReturn(found(1010L, 1010, ProductType.SENSOR, 100L));
            when(productSerialRepository.findOrdersWithFreeSerialOfProduct(
                    anyLong(), anyLong()))
                    .thenReturn(List.of(release(120L, "ЗП-2026-023")));

            assertEquals(1, service.filterReleases(1L, false).releases().size());
        }
    }

    /* ================================================================
     * Несовпадение вида заказа и подобранного изделия
     * ================================================================ */

    @Nested
    @DisplayName("сверка подобранного изделия")
    class KindAgreement {

        @Test
        @DisplayName("для строки вне очереди предзаполнение отказывает")
        void rejectsProcessedRow() {

            ZnpImportRow head = row(1L, "0000007003", "Подсборка ЯТВ11Р");

            head.setStatus(ZnpImportStatus.SKIPPED);

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));

            assertThrows(IllegalStateException.class,
                    () -> service.groupPrefill(1L));
        }

        @Test
        @DisplayName("несуществующая строка даёт понятную ошибку")
        void rejectsUnknownRow() {

            when(importRowRepository.findById(eq(999L)))
                    .thenReturn(Optional.empty());

            assertThrows(IllegalArgumentException.class,
                    () -> service.groupPrefill(999L));
        }
    }
}
