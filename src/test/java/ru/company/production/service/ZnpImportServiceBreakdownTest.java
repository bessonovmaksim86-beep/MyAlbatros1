package ru.company.production.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import ru.company.production.entity.CustomerOrder;
import ru.company.production.entity.CustomerOrderItem;
import ru.company.production.entity.ProductClassifier;
import ru.company.production.entity.ProductSerial;
import ru.company.production.entity.ProductType;
import ru.company.production.entity.ZnpImportKind;
import ru.company.production.entity.ZnpImportRow;
import ru.company.production.entity.ZnpImportStatus;
import ru.company.production.entity.ZnpKind;
import ru.company.production.repository.CustomerOrderRepository;
 
import ru.company.production.repository.ProductionOrderRepository;
import ru.company.production.repository.ProductSerialRepository;
import ru.company.production.repository.SerialProductionOrderRepository;
import ru.company.production.repository.ZnpImportRowRepository;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Разбор дерева выгрузки, предзаполнение групповой формы и отбор
 * заказов покупателя — три вещи, которые диспетчер видит на странице
 * привязки
 * и в форме группового ЗНП.
 *
 * <p>Смысл проверок в одном: система обязана показать диспетчеру, ЧТО
 * она поняла из выгрузки, до того как что-либо создаст. Молча
 * распределить нерасшифрованное изделие или предложить заказ
 * покупателя без свободных серийников — значит отдать в производство
 * документ, который потом нельзя разобрать.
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
    private CustomerOrderRepository customerOrderRepository;

    @Mock
    private ZnpImportProductMatcher productMatcher;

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
    @DisplayName("отбор заказов покупателя")
    class CustomerOrders {

        private CustomerOrder customerOrder(long id, String number) {

            CustomerOrder order = new CustomerOrder();

            order.setId(id);
            order.setNumber(number);
            order.setOrderDate(LocalDate.of(2026, 11, 24));
            order.setActive(true);

            return order;
        }

        /**
         * Серийник позиции заказа покупателя.
         *
         * Реестр связывает номер с заказом через позицию: выпуска
         * (issued_production_order_id) у него нет, и искать свободные
         * номера надо именно по позиции.
         */
        private ProductSerial serial(
                long id,
                int number,
                ProductType type,
                long classifierId,
                CustomerOrder order,
                int position
        ) {

            ProductClassifier classifier = new ProductClassifier();

            classifier.setId(classifierId);

            CustomerOrderItem item = new CustomerOrderItem();

            item.setId(id + 1000);
            item.setPosition(position);
            item.setCustomerOrder(order);

            ProductSerial serial = new ProductSerial();

            serial.setId(id);
            serial.setSerial(number);
            serial.setProductType(type);
            serial.setProductClassifier(classifier);
            serial.setCustomerOrderItem(item);

            return serial;
        }

        /**
         * Отбор идёт от заказа покупателя, а не от выпуска: заказ
         * покупателя не имеет головного заказа на производство, и
         * кандидат — тот, где есть свободная пара «система + датчик».
         */
        @Test
        @DisplayName("заказ со свободной парой системы и датчика остаётся")
        void keepsOrderWithFreePair() {

            ZnpImportRow head = row(1L, "0000009193", "Система");

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));

            CustomerOrder order = customerOrder(35L, "ЗП-2026-478");

            when(customerOrderRepository.findAll())
                    .thenReturn(List.of(order));

            when(productMatcher.match(any(), any(), any()))
                    .thenAnswer(invocation -> "Система"
                            .equals(invocation.getArgument(0))
                            ? found(1571L, 3004, ProductType.SYSTEM, null)
                            : found(1081L, 1081, ProductType.SENSOR, 1L));

            when(productSerialRepository.findFreeSerialsOfProductInCustomerOrders(
                    any(), any(), any()))
                    .thenReturn(List.of(
                            serial(305L, 1, ProductType.SYSTEM, 1571L,
                                    order, 1),
                            serial(306L, 1, ProductType.SENSOR, 1081L,
                                    order, 2)
                    ));

            ZnpImportService.CustomerOrderFilter filter =
                    service.filterCustomerOrders(1L, false);

            assertEquals(1, filter.orders().size());
            assertEquals(35L, filter.orders().get(0).customerOrderId());
            assertEquals(1, filter.orders().get(0).freePairs());
            assertEquals(0, filter.hidden());
        }

        /**
         * Пары нет — заказ не кандидат: привязывать дерево не к чему,
         * и показывать его значило бы вести диспетчера к отказу.
         */
        @Test
        @DisplayName("заказ без свободных серийников отсекается")
        void hidesOrderWithoutFreeSerials() {

            ZnpImportRow head = row(1L, "0000009193", "Датчик ДУУ4МА");

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));

            CustomerOrder order = customerOrder(35L, "ЗП-2026-478");

            when(customerOrderRepository.findAll())
                    .thenReturn(List.of(order));

            when(productMatcher.match(any(), any(), any()))
                    .thenReturn(found(1010L, 1010, ProductType.SENSOR, 100L));

            when(productSerialRepository.findFreeSerialsOfProductInCustomerOrders(
                    any(), any(), any()))
                    .thenReturn(List.of());

            ZnpImportService.CustomerOrderFilter filter =
                    service.filterCustomerOrders(1L, false);

            assertTrue(filter.orders().isEmpty());
            assertEquals(1, filter.hidden());
        }

        /**
         * Система и датчик сопоставляются по номеру изделия, но если
         * номера не совпадают — заказ всё равно показывается: в нём
         * есть и свободная система, и свободный датчик нужных
         * классификаторов, и пара будет собрана на шаге выбора
         * серийных номеров.
         */
        @Test
        @DisplayName("заказ с несовпадающими номерами всё равно показывается")
        void keepsOrderWithMismatchedNumbers() {

            ZnpImportRow system = row(1L, "0000009193", "Система");
            ZnpImportRow sensor = child(system, 2L, "0000009194", "Датчик");

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(system));
            when(importRowRepository.findByStatusOrdered(
                    ZnpImportStatus.PENDING))
                    .thenReturn(List.of(system, sensor));

            CustomerOrder order = customerOrder(35L, "ЗП-2026-478");

            when(customerOrderRepository.findAll())
                    .thenReturn(List.of(order));

            when(productMatcher.match(any(), any(), any()))
                    .thenAnswer(invocation -> "Система"
                            .equals(invocation.getArgument(0))
                            ? found(1571L, 3004, ProductType.SYSTEM, null)
                            : found(1081L, 1081, ProductType.SENSOR, 1L));

            when(productSerialRepository
                    .findCustomerOrdersWithFreeSystemAndSensor(any(), any()))
                    .thenReturn(List.of(order.getId()));

            when(customerOrderRepository.findAllById(any()))
                    .thenReturn(List.of(order));

            ZnpImportService.CustomerOrderFilter filter =
                    service.filterCustomerOrders(1L, false);

            assertEquals(1, filter.orders().size());
        }

        /**
         * Дерево без системы комплектует само себя: пара состоит из
         * одного датчика, и заказ с таким номером — кандидат.
         */
        @Test
        @DisplayName("дерево без системы даёт пару из одного датчика")
        void keepsOrderWithoutSystemInTree() {

            ZnpImportRow head = row(1L, "0000009194", "Датчик ДУУ4МА");

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));

            CustomerOrder order = customerOrder(35L, "ЗП-2026-478");

            when(customerOrderRepository.findAll())
                    .thenReturn(List.of(order));

            when(productMatcher.match(any(), any(), any()))
                    .thenReturn(found(1081L, 1081, ProductType.SENSOR, 1L));

            when(productSerialRepository.findFreeSerialsOfProductInCustomerOrders(
                    any(), any(), any()))
                    .thenReturn(List.of(
                            serial(306L, 1, ProductType.SENSOR, 1081L,
                                    order, 2),
                            serial(308L, 2, ProductType.SENSOR, 1081L,
                                    order, 4)
                    ));

            ZnpImportService.CustomerOrderFilter filter =
                    service.filterCustomerOrders(1L, false);

            assertEquals(1, filter.orders().size());
            assertEquals(2, filter.orders().get(0).freePairs());
        }

        /**
         * «Показать все заказы» отдаёт все активные заказы и не трогает
         * подбор изделия: это аварийный путь, когда отбор пуст, и
         * сужать его по изделию нельзя.
         */
        @Test
        @DisplayName("режим «все заказы» отдаёт все активные")
        void allOrdersSkipProductSelection() {

            ZnpImportRow head = row(1L, "0000009193", "Система");

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));
            when(importRowRepository.findByStatusOrdered(
                    ZnpImportStatus.PENDING))
                    .thenReturn(List.of(head));

            when(customerOrderRepository.findAll())
                    .thenReturn(List.of(
                            customerOrder(34L, "ЗП-2026-477"),
                            customerOrder(35L, "ЗП-2026-478")
                    ));

            ZnpImportService.CustomerOrderFilter filter =
                    service.filterCustomerOrders(1L, true);

            assertEquals(2, filter.orders().size());
            assertEquals(0, filter.hidden());
            verifyNoInteractions(productSerialRepository);
        }

        /** Снятый заказ не показывается даже в режиме «все заказы». */
        @Test
        @DisplayName("снятый заказ не показывается")
        void hidesInactiveOrder() {

            ZnpImportRow head = row(1L, "0000009193", "Система");

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));
            when(importRowRepository.findByStatusOrdered(
                    ZnpImportStatus.PENDING))
                    .thenReturn(List.of(head));

            CustomerOrder inactive = customerOrder(34L, "ЗП-2026-477");

            inactive.setActive(false);

            when(customerOrderRepository.findAll())
                    .thenReturn(List.of(
                            inactive,
                            customerOrder(35L, "ЗП-2026-478")
                    ));

            ZnpImportService.CustomerOrderFilter filter =
                    service.filterCustomerOrders(1L, true);

            assertEquals(1, filter.orders().size());
            assertEquals(35L, filter.orders().get(0).customerOrderId());
        }

        @Test
        @DisplayName("нерасшифрованное изделие не запирает список")
        void unmatchableProductKeepsOrders() {

            ZnpImportRow head = row(1L, "0000009193", "Заглушка 469999.001");

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));

            when(customerOrderRepository.findAll())
                    .thenReturn(List.of(
                            customerOrder(34L, "ЗП-2026-477"),
                            customerOrder(35L, "ЗП-2026-478")
                    ));

            when(productMatcher.match(any(), any(), any()))
                    .thenReturn(notFound("обозначение не найдено"));

            ZnpImportService.CustomerOrderFilter filter =
                    service.filterCustomerOrders(1L, false);

            assertEquals(2, filter.orders().size(),
                    "пробел в классификаторе не имеет права лишать "
                            + "диспетчера работы");
            verifyNoInteractions(productSerialRepository);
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
