package ru.company.production.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import ru.company.production.entity.*;
import ru.company.production.repository.*;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit-тесты статусных переходов заказа на производство:
 * <ul>
 *   <li>plan — «Новый» → «В работе»</li>
 *   <li>complete — частичное и полное выполнение</li>
 *   <li>cancel — отмена с каскадом на детей</li>
 *   <li>reopen — возврат отменённого ЗНП в «Новый»</li>
 *   <li>закрытый статус блокирует повторные действия</li>
 *   </ul>
 */
@ExtendWith(MockitoExtension.class)
class ProductionOrderServiceStatusTransitionsTest {

    @Mock private ProductionOrderRepository productionOrderRepository;
    @Mock private ProductionOrderItemRepository productionOrderItemRepository;
    @Mock private ProductSerialRepository productSerialRepository;
    @Mock private ProductSerialOperationRepository productSerialOperationRepository;
    @Mock private CustomerOrderRepository customerOrderRepository;
    @Mock private OperationRepository operationRepository;
    @Mock private ProductClassifierRepository productClassifierRepository;
    @Mock private TechProcessRepository techProcessRepository;
    @Mock private TechProcessClassifierRepository techProcessClassifierRepository;
    @Mock private TechProcessOperationRepository techProcessOperationRepository;
    @Mock private TechProcessKittingGroupRepository kittingGroupRepository;
    @Mock private OrderScheduleRowRepository orderScheduleRowRepository;
    @Mock private SerialProductionOrderRepository serialProductionOrderRepository;
    @Mock private SerialKittingService serialKittingService;
    @Mock private SerialIssueService serialIssueService;
    @Mock private SerialMovementJournalService journal;
    @Mock private OrderSchedulingService orderSchedulingService;
    @Mock private ZnpImportRowRepository znpImportRowRepository;
    @Mock private ZnpKittingGroupMatcher kittingGroupMatcher;

    private ProductionOrderService service;

    /*
     * Порядок аргументов повторяет порядок полей ProductionOrderService,
     * который задаёт Lombok @RequiredArgsConstructor: конструктор
     * позиционный, и переставленные репозитории молча дали бы сервису
     * чужие заглушки вместо проверяемых.
     */
    @BeforeEach
    void setUp() {
        service = new ProductionOrderService(
                productionOrderRepository,
                productionOrderItemRepository,
                productSerialRepository,
                productSerialOperationRepository,
                customerOrderRepository,
                operationRepository,
                productClassifierRepository,
                techProcessRepository,
                techProcessClassifierRepository,
                techProcessOperationRepository,
                kittingGroupRepository,
                orderScheduleRowRepository,
                orderSchedulingService,
                serialKittingService,
                serialIssueService,
                journal,
                serialProductionOrderRepository,
                znpImportRowRepository,
                kittingGroupMatcher
        );
    }

    /* ======================== ПЛАН / В РАБОТУ ======================== */

    @Nested
    @DisplayName("plan() — перевод в «В работе»")
    class PlanTests {

        @Test
        @DisplayName("plan: «Новый» → «В работе»")
        void planNewToInWork() {
            ProductionOrder order = createOrder(1L, ProductionOrderStatus.NEW);
            order.addItem(createItem(1L, 1L, ProductionItemStatus.NEW));

            when(productionOrderRepository.findDetailedById(1L))
                    .thenReturn(Optional.of(order));
            when(productionOrderRepository.save(any()))
                    .thenAnswer(i -> i.getArgument(0));
            when(productionOrderItemRepository.countByOrderId(1L))
                    .thenReturn(2L);
            when(productionOrderItemRepository.countWithoutZnpByOrderId(1L))
                    .thenReturn(0L);

            service.plan(1L);

            assertEquals(ProductionOrderStatus.IN_WORK, order.getStatus());
            /*
             * Позиции и серийники переводятся bulk-запросом по
             * идентификатору заказа (см. ProductionOrderService#applyStatus),
             * а не перебором загруженной коллекции, поэтому проверяется сам
             * запрос: in-memory статус позиции в тесте остался бы прежним.
             */
            verify(productionOrderItemRepository)
                    .updateStatusByOrderId(1L, ProductionItemStatus.IN_WORK);
            verify(productSerialRepository)
                    .updateStatusByOrderId(1L, ProductSerialStatus.IN_WORK);
        }

        @Test
        @DisplayName("plan: «В работе» → не меняет статус")
        void planAlreadyInWork() {
            ProductionOrder order = createOrder(1L, ProductionOrderStatus.IN_WORK);

            when(productionOrderRepository.findDetailedById(1L))
                    .thenReturn(Optional.of(order));
            when(productionOrderRepository.save(any()))
                    .thenAnswer(i -> i.getArgument(0));
            when(productionOrderItemRepository.countByOrderId(1L))
                    .thenReturn(0L);

            assertDoesNotThrow(() -> service.plan(1L));
            assertEquals(ProductionOrderStatus.IN_WORK, order.getStatus());
        }

        @Test
        @DisplayName("plan: «Выполнен» → исключение")
        void planDoneThrows() {
            ProductionOrder order = createOrder(1L, ProductionOrderStatus.DONE);

            when(productionOrderRepository.findDetailedById(1L))
                    .thenReturn(Optional.of(order));

            IllegalStateException ex = assertThrows(IllegalStateException.class,
                    () -> service.plan(1L));
            assertTrue(ex.getMessage().contains("уже закрыт"));
        }

        @Test
        @DisplayName("plan: «Отменён» → исключение")
        void planCancelledThrows() {
            ProductionOrder order = createOrder(1L, ProductionOrderStatus.CANCELLED);

            when(productionOrderRepository.findDetailedById(1L))
                    .thenReturn(Optional.of(order));

            IllegalStateException ex = assertThrows(IllegalStateException.class,
                    () -> service.plan(1L));
            assertTrue(ex.getMessage().contains("уже закрыт"));
        }

        @Test
        @DisplayName("plan: не все ЗНП → исключение")
        void planMissingZnpThrows() {
            ProductionOrder order = createOrder(1L, ProductionOrderStatus.NEW);

            when(productionOrderRepository.findDetailedById(1L))
                    .thenReturn(Optional.of(order));
            /*
             * save не стабится: отказ из-за неполных ЗНП обязан вернуться
             * до любых изменений статуса, и вызов save здесь означал бы,
             * что страж сработал слишком поздно.
             */
            when(productionOrderItemRepository.countByOrderId(1L))
                    .thenReturn(3L);
            when(productionOrderItemRepository.countWithoutZnpByOrderId(1L))
                    .thenReturn(1L);

            IllegalStateException ex = assertThrows(IllegalStateException.class,
                    () -> service.plan(1L));
            assertTrue(ex.getMessage().contains("ЗНП"));
        }

        /*
         * Атомарность позиции заказа покупателя.
         *
         * Позиция — это система, датчик внутри неё и номера ЗНП в
         * датчике. У корня своих привязанных серийников нет (система
         * помечается выпущенной заказом, а не входит в него), поэтому
         * проверка по одному заказу молча прошла бы как выполненная и
         * каскад увёл бы в работу датчик с незакрытыми операциями.
         */
        @Test
        @DisplayName("plan: неполные ЗНП датчика не дают взять в работу корень")
        void planRefusesWhenNestedZnpIncomplete() {

            ProductionOrder head = createOrder(1L, ProductionOrderStatus.NEW);
            ProductionOrder sensor = createOrder(2L, ProductionOrderStatus.NEW,
                    head);
            ProductSerial sensorSerial = createSensorSerial(288L, 1081L);

            when(productionOrderRepository.findDetailedById(1L))
                    .thenReturn(Optional.of(head));
            when(productionOrderItemRepository.countByOrderId(1L))
                    .thenReturn(0L);
            when(productionOrderItemRepository.countWithoutZnpByOrderId(1L))
                    .thenReturn(0L);
            when(productionOrderRepository.findActiveChildren(1L))
                    .thenReturn(List.of(sensor));
            when(productionOrderRepository.findActiveChildren(2L))
                    .thenReturn(List.of());

            /*
             * У корня привязанных серийников нет, у датчика — один.
             * Из двух групп маршрута закрыта одна: во второй ЗНП нет.
             */
            when(serialKittingService.findAttachedSerials(1L))
                    .thenReturn(List.of());
            when(serialKittingService.findAttachedSerials(2L))
                    .thenReturn(List.of(sensorSerial));
            when(kittingGroupMatcher.routeOf(1081L))
                    .thenReturn(createRoute(21L));
            when(techProcessOperationRepository.findKittingByProcess(
                    eq(21L), anyList()))
                    .thenReturn(List.of(
                            createKittingNode(500L, 1),
                            createKittingNode(501L, 2)
                    ));
            when(serialProductionOrderRepository
                    .findCoveredOperationIdsBySerialId(288L))
                    .thenReturn(Set.of(500L));

            IllegalStateException ex = assertThrows(IllegalStateException.class,
                    () -> service.plan(1L));

            assertTrue(ex.getMessage().contains("не все номера ЗНП"),
                    ex.getMessage());
            assertEquals(ProductionOrderStatus.NEW, head.getStatus(),
                    "отказ обязан вернуться до смены статуса");
        }

        @Test
        @DisplayName("plan: все ЗНП датчика заведены — корень берётся в работу")
        void planAllowsWhenNestedZnpComplete() {

            ProductionOrder head = createOrder(1L, ProductionOrderStatus.NEW);
            ProductionOrder sensor = createOrder(2L, ProductionOrderStatus.NEW,
                    head);
            ProductSerial sensorSerial = createSensorSerial(288L, 1081L);

            when(productionOrderRepository.findDetailedById(1L))
                    .thenReturn(Optional.of(head));
            when(productionOrderRepository.save(any()))
                    .thenAnswer(i -> i.getArgument(0));
            when(productionOrderItemRepository.countByOrderId(1L))
                    .thenReturn(0L);
            when(productionOrderItemRepository.countWithoutZnpByOrderId(1L))
                    .thenReturn(0L);
            when(productionOrderRepository.findActiveChildren(1L))
                    .thenReturn(List.of(sensor));
            when(productionOrderRepository.findActiveChildren(2L))
                    .thenReturn(List.of());

            when(serialKittingService.findAttachedSerials(1L))
                    .thenReturn(List.of());
            when(serialKittingService.findAttachedSerials(2L))
                    .thenReturn(List.of(sensorSerial));
            /*
             * Две группы маршрута, в каждой — по операции, и обе
             * закрыты: номер ЗНП есть у каждой группы.
             */
            when(kittingGroupMatcher.routeOf(1081L))
                    .thenReturn(createRoute(21L));
            when(techProcessOperationRepository.findKittingByProcess(
                    eq(21L), anyList()))
                    .thenReturn(List.of(
                            createKittingNode(500L, 1),
                            createKittingNode(501L, 2)
                    ));
            when(serialProductionOrderRepository
                    .findCoveredOperationIdsBySerialId(288L))
                    .thenReturn(Set.of(500L, 501L));

            service.plan(1L);

            assertEquals(ProductionOrderStatus.IN_WORK, head.getStatus());
        }

        /*
         * Маршрут выгрузки и маршрут планирования могут разойтись
         * (V112): ЗНП привязан к комплектовочной операции другого
         * техпроцесса, которой в плане заказа покупателя нет вовсе.
         * Требовать её подтверждения — значит навсегда заблокировать
         * взятие в работу, хотя сам заказ покупателя уже в плане.
         */
        @Test
        @DisplayName("plan: операция ЗНП вне плана заказа покупателя не блокирует")
        void planAllowsChildOperationOutsideOrderPlan() {

            ProductionOrder head = createOrder(1L, ProductionOrderStatus.NEW);
            ProductionOrder child = createOrder(2L, ProductionOrderStatus.NEW, head);
            child.setCustomerOrder(customerOrder(37L));

            when(productionOrderRepository.findDetailedById(1L))
                    .thenReturn(Optional.of(head));
            when(productionOrderRepository.save(any()))
                    .thenAnswer(i -> i.getArgument(0));
            when(productionOrderItemRepository.countByOrderId(1L))
                    .thenReturn(0L);
            when(productionOrderItemRepository.countWithoutZnpByOrderId(1L))
                    .thenReturn(0L);
            when(productionOrderRepository.findActiveChildren(1L))
                    .thenReturn(List.of(child));
            when(productionOrderRepository.findActiveChildren(2L))
                    .thenReturn(List.of());

            when(serialProductionOrderRepository
                    .findOperationIdsByProductionOrderId(2L))
                    .thenReturn(List.of(361L));
            when(orderScheduleRowRepository.countConfirmedByOrder(
                    37L, ScheduleRowStatus.CONFIRMED))
                    .thenReturn(1L);
            when(orderScheduleRowRepository.countConfirmedByOrderAndOperation(
                    37L, 361L, ScheduleRowStatus.CONFIRMED))
                    .thenReturn(0L);
            when(orderScheduleRowRepository.countByOrderAndOperation(37L, 361L))
                    .thenReturn(0L);

            service.plan(1L);

            assertEquals(ProductionOrderStatus.IN_WORK, head.getStatus());
        }

        @Test
        @DisplayName("plan: операция ЗНП в черновике плана блокирует взятие в работу")
        void planRefusesChildOperationInDraftPlan() {

            ProductionOrder head = createOrder(1L, ProductionOrderStatus.NEW);
            ProductionOrder child = createOrder(2L, ProductionOrderStatus.NEW, head);
            child.setCustomerOrder(customerOrder(37L));

            when(productionOrderRepository.findDetailedById(1L))
                    .thenReturn(Optional.of(head));
            when(productionOrderItemRepository.countByOrderId(1L))
                    .thenReturn(0L);
            when(productionOrderItemRepository.countWithoutZnpByOrderId(1L))
                    .thenReturn(0L);
            when(productionOrderRepository.findActiveChildren(1L))
                    .thenReturn(List.of(child));
            when(productionOrderRepository.findActiveChildren(2L))
                    .thenReturn(List.of());

            when(serialProductionOrderRepository
                    .findOperationIdsByProductionOrderId(2L))
                    .thenReturn(List.of(361L));
            when(orderScheduleRowRepository.countConfirmedByOrder(
                    37L, ScheduleRowStatus.CONFIRMED))
                    .thenReturn(1L);
            when(orderScheduleRowRepository.countConfirmedByOrderAndOperation(
                    37L, 361L, ScheduleRowStatus.CONFIRMED))
                    .thenReturn(0L);
            when(orderScheduleRowRepository.countByOrderAndOperation(37L, 361L))
                    .thenReturn(1L);

            IllegalStateException ex = assertThrows(IllegalStateException.class,
                    () -> service.plan(1L));

            assertTrue(ex.getMessage().contains("не поставлены в планирование"),
                    ex.getMessage());
            assertEquals(ProductionOrderStatus.NEW, head.getStatus());
        }

        /*
         * Маршрут выгрузки и маршрут планирования разошлись (V112):
         * комплектовочная операция привязанного ЗНП отсутствует в плане
         * заказа покупателя. Вместо отказа «не поставлены в
         * планирование» задание на комплектование создаётся в плане, и
         * взятие в работу проходит.
         */
        @Test
        @DisplayName("plan: недостающее задание на комплектование создаётся")
        void planCreatesMissingKittingTask() {

            ProductionOrder head = createOrder(1L, ProductionOrderStatus.NEW);
            ProductionOrder child = createOrder(2L, ProductionOrderStatus.NEW, head);

            CustomerOrder customerOrder = customerOrder(37L);
            child.setCustomerOrder(customerOrder);

            CustomerOrderItem item = new CustomerOrderItem();
            item.setId(500L);
            item.setPosition(22);
            item.setCustomerOrder(customerOrder);

            ProductSerial serial = createSensorSerial(288L, 1081L);
            serial.setCustomerOrderItem(item);

            Operation operation = new Operation();
            operation.setId(361L);

            SerialProductionOrder link = new SerialProductionOrder();
            link.setSerial(serial);
            link.setOperation(operation);
            link.setProductionOrder(child);

            TechProcess route = createRoute(21L);

            TechProcessOperation node = new TechProcessOperation();
            node.setOperation(operation);
            node.setTechProcess(route);
            node.setPosition(30);
            node.setLaborHours(new BigDecimal("1.000"));

            when(productionOrderRepository.findDetailedById(1L))
                    .thenReturn(Optional.of(head));
            when(productionOrderRepository.save(any()))
                    .thenAnswer(i -> i.getArgument(0));
            when(productionOrderItemRepository.countByOrderId(1L))
                    .thenReturn(0L);
            when(productionOrderItemRepository.countWithoutZnpByOrderId(1L))
                    .thenReturn(0L);
            when(productionOrderRepository.findActiveChildren(1L))
                    .thenReturn(List.of(child));
            when(productionOrderRepository.findActiveChildren(2L))
                    .thenReturn(List.of());

            when(serialProductionOrderRepository
                    .findDetailsByProductionOrderId(1L))
                    .thenReturn(List.of());
            when(serialProductionOrderRepository
                    .findDetailsByProductionOrderId(2L))
                    .thenReturn(List.of(link));

            /* Операции нет в плане заказа покупателя вовсе. */
            when(orderScheduleRowRepository.countByOrderAndOperation(
                    37L, 361L))
                    .thenReturn(0L);

            when(kittingGroupMatcher.routeOf(1081L))
                    .thenReturn(route);
            when(techProcessOperationRepository.findNodeOfProcessAndOperation(
                    21L, 361L))
                    .thenReturn(Optional.of(node));

            when(productionOrderItemRepository
                    .findSerialIdsByCustomerOrderItemOrdered(500L))
                    .thenReturn(List.of(288L));
            LocalDate planDate = LocalDate.now().plusDays(2);
            when(orderScheduleRowRepository.findMaxPlannedDateByOrderAndPosition(
                    37L, 22, ScheduleRowStatus.CONFIRMED))
                    .thenReturn(planDate);

            /* Страж планирования после достройки плана тоже проходит. */
            when(serialProductionOrderRepository
                    .findOperationIdsByProductionOrderId(2L))
                    .thenReturn(List.of(361L));
            when(orderScheduleRowRepository.countConfirmedByOrder(
                    37L, ScheduleRowStatus.CONFIRMED))
                    .thenReturn(1L);
            when(orderScheduleRowRepository.countConfirmedByOrderAndOperation(
                    37L, 361L, ScheduleRowStatus.CONFIRMED))
                    .thenReturn(0L);

            ProductionOrderService.PlanResult result = service.planWithResult(1L);

            assertEquals(1, result.kittingTasksCreated());
            assertEquals(ProductionOrderStatus.IN_WORK, head.getStatus());

            ArgumentCaptor<OrderScheduleRow> captor =
                    ArgumentCaptor.forClass(OrderScheduleRow.class);
            verify(orderScheduleRowRepository).save(captor.capture());

            OrderScheduleRow saved = captor.getValue();
            assertEquals(22, saved.getItemPosition());
            assertEquals(0, saved.getInstanceIndex());
            assertEquals(361L, saved.getOperation().getId());
            assertEquals(37L, saved.getCustomerOrder().getId());
            assertEquals(ScheduleRowStatus.CONFIRMED, saved.getStatus());
            assertEquals(planDate, saved.getPlannedDate());
        }

        /*
         * Разделы комплектования отбирают строки от today, и строка
         * «вчера» осталась бы невидимой для склада. Дата нового задания
         * не может быть раньше сегодняшнего.
         */
        @Test
        @DisplayName("plan: дата задания не может быть раньше сегодняшнего")
        void planNeverDatesKittingTaskInPast() {

            ProductionOrder head = createOrder(1L, ProductionOrderStatus.NEW);
            ProductionOrder child = createOrder(2L, ProductionOrderStatus.NEW, head);

            CustomerOrder customerOrder = customerOrder(37L);
            child.setCustomerOrder(customerOrder);

            CustomerOrderItem item = new CustomerOrderItem();
            item.setId(500L);
            item.setPosition(22);
            item.setCustomerOrder(customerOrder);

            ProductSerial serial = createSensorSerial(288L, 1081L);
            serial.setCustomerOrderItem(item);

            Operation operation = new Operation();
            operation.setId(361L);

            SerialProductionOrder link = new SerialProductionOrder();
            link.setSerial(serial);
            link.setOperation(operation);
            link.setProductionOrder(child);

            TechProcess route = createRoute(21L);

            TechProcessOperation node = new TechProcessOperation();
            node.setOperation(operation);
            node.setTechProcess(route);
            node.setPosition(30);

            when(productionOrderRepository.findDetailedById(1L))
                    .thenReturn(Optional.of(head));
            when(productionOrderRepository.save(any()))
                    .thenAnswer(i -> i.getArgument(0));
            when(productionOrderItemRepository.countByOrderId(1L))
                    .thenReturn(0L);
            when(productionOrderItemRepository.countWithoutZnpByOrderId(1L))
                    .thenReturn(0L);
            when(productionOrderRepository.findActiveChildren(1L))
                    .thenReturn(List.of(child));
            when(productionOrderRepository.findActiveChildren(2L))
                    .thenReturn(List.of());

            when(serialProductionOrderRepository
                    .findDetailsByProductionOrderId(1L))
                    .thenReturn(List.of());
            when(serialProductionOrderRepository
                    .findDetailsByProductionOrderId(2L))
                    .thenReturn(List.of(link));

            when(orderScheduleRowRepository.countByOrderAndOperation(
                    37L, 361L))
                    .thenReturn(0L);

            when(kittingGroupMatcher.routeOf(1081L))
                    .thenReturn(route);
            when(techProcessOperationRepository.findNodeOfProcessAndOperation(
                    21L, 361L))
                    .thenReturn(Optional.of(node));

            when(productionOrderItemRepository
                    .findSerialIdsByCustomerOrderItemOrdered(500L))
                    .thenReturn(List.of(288L));
            /* План позиции стоит вчера — заданию быть раньше не может. */
            when(orderScheduleRowRepository.findMaxPlannedDateByOrderAndPosition(
                    37L, 22, ScheduleRowStatus.CONFIRMED))
                    .thenReturn(LocalDate.now().minusDays(1));

            when(serialProductionOrderRepository
                    .findOperationIdsByProductionOrderId(2L))
                    .thenReturn(List.of(361L));
            when(orderScheduleRowRepository.countConfirmedByOrder(
                    37L, ScheduleRowStatus.CONFIRMED))
                    .thenReturn(1L);
            when(orderScheduleRowRepository.countConfirmedByOrderAndOperation(
                    37L, 361L, ScheduleRowStatus.CONFIRMED))
                    .thenReturn(0L);

            service.planWithResult(1L);

            ArgumentCaptor<OrderScheduleRow> captor =
                    ArgumentCaptor.forClass(OrderScheduleRow.class);
            verify(orderScheduleRowRepository).save(captor.capture());

            assertFalse(captor.getValue().getPlannedDate()
                    .isBefore(LocalDate.now()));
        }

        @Test
        @DisplayName("plan: заказ из выгрузки получает состав выпуска")
        void planIssuesReleaseOfImportedOrder() {

            ProductionOrder order = createOrder(1L, ProductionOrderStatus.NEW);

            ProductSerial serial = createSensorSerial(288L, 1081L);

            /*
             * Заказ, заведённый привязкой из выгрузки, проходит форму
             * создания мимо: состав у него пустой, а график подписывает
             * экземпляр номером из состава.
             */
            serial.setCustomerOrderItem(new CustomerOrderItem());

            when(productionOrderRepository.findDetailedById(1L))
                    .thenReturn(Optional.of(order));
            when(productionOrderItemRepository.countByOrderId(1L))
                    .thenReturn(0L);
            when(productionOrderItemRepository.countWithoutZnpByOrderId(1L))
                    .thenReturn(0L);
            when(productionOrderRepository.findActiveChildren(1L))
                    .thenReturn(List.of());
            when(productSerialRepository.findByProductionOrderId(1L))
                    .thenReturn(List.of(serial));
            when(serialKittingService.findAttachedSerials(1L))
                    .thenReturn(List.of());

            service.plan(1L);

            assertEquals(ProductionOrderStatus.IN_WORK, order.getStatus());

            /*
             * Номер ЗНП пишется на серийник: проверку «внесены ли все
             * номера ЗНП» позиция выпуска проходит по этому полю, и
             * позиция без номера заблокировала бы заказ навсегда.
             */
            assertEquals(order.getNumber(), serial.getZnpNumber());

            verify(productionOrderItemRepository).save(argThat(
                    (ProductionOrderItem item) -> item.getSerial() == serial
                            && item.getPosition() == 1
                            && item.getProductionOrder() == order
            ));
        }
    }

    /* ======================== ВЫПОЛНЕНИЕ ======================== */

    @Nested
    @DisplayName("complete() — перевод в «Выполнен»")
    class CompleteTests {

        @Test
        @DisplayName("complete: «В работе» → «Выполнен»")
        void completeInWork() {
            ProductionOrder order = createOrder(1L, ProductionOrderStatus.IN_WORK);
            ProductionOrderItem item = createItem(1L, 1L, ProductionItemStatus.IN_WORK);
            order.addItem(item);

            when(productionOrderRepository.findDetailedById(1L))
                    .thenReturn(Optional.of(order));
            when(productionOrderRepository.save(any()))
                    .thenAnswer(i -> i.getArgument(0));
            when(productionOrderItemRepository.countByOrderId(1L))
                    .thenReturn(1L);

            service.complete(1L);

            assertEquals(ProductionOrderStatus.DONE, order.getStatus());
            // Статус позиции — тоже bulk-запрос, см. planNewToInWork.
            verify(productionOrderItemRepository)
                    .updateStatusByOrderId(1L, ProductionItemStatus.DONE);
        }

        @Test
        @DisplayName("complete: «Частично выполнен» → «Выполнен»")
        void completePartiallyDone() {
            ProductionOrder order = createOrder(1L, ProductionOrderStatus.PARTIALLY_DONE);
            ProductionOrderItem item = createItem(1L, 1L, ProductionItemStatus.IN_WORK);
            order.addItem(item);

            when(productionOrderRepository.findDetailedById(1L))
                    .thenReturn(Optional.of(order));
            when(productionOrderRepository.save(any()))
                    .thenAnswer(i -> i.getArgument(0));
            when(productionOrderItemRepository.countByOrderId(1L))
                    .thenReturn(1L);

            service.complete(1L);

            assertEquals(ProductionOrderStatus.DONE, order.getStatus());
        }

        @Test
        @DisplayName("complete: «Новый» → «Выполнен»")
        void completeNew() {
            ProductionOrder order = createOrder(1L, ProductionOrderStatus.NEW);
            ProductionOrderItem item = createItem(1L, 1L, ProductionItemStatus.NEW);
            order.addItem(item);

            when(productionOrderRepository.findDetailedById(1L))
                    .thenReturn(Optional.of(order));
            when(productionOrderRepository.save(any()))
                    .thenAnswer(i -> i.getArgument(0));
            when(productionOrderItemRepository.countByOrderId(1L))
                    .thenReturn(1L);

            service.complete(1L);

            assertEquals(ProductionOrderStatus.DONE, order.getStatus());
        }

        @Test
        @DisplayName("complete: «Отменён» → исключение")
        void completeCancelledThrows() {
            ProductionOrder order = createOrder(1L, ProductionOrderStatus.CANCELLED);

            when(productionOrderRepository.findDetailedById(1L))
                    .thenReturn(Optional.of(order));

            IllegalStateException ex = assertThrows(IllegalStateException.class,
                    () -> service.complete(1L));
            assertTrue(ex.getMessage().contains("Отменённый"));
        }

        @Test
        @DisplayName("complete: «Выполнен» → «Выполнен» (no-op)")
        void completeAlreadyDone() {
            ProductionOrder order = createOrder(1L, ProductionOrderStatus.DONE);
            ProductionOrderItem item = createItem(1L, 1L, ProductionItemStatus.DONE);
            order.addItem(item);

            when(productionOrderRepository.findDetailedById(1L))
                    .thenReturn(Optional.of(order));
            when(productionOrderRepository.save(any()))
                    .thenAnswer(i -> i.getArgument(0));
            when(productionOrderItemRepository.countByOrderId(1L))
                    .thenReturn(1L);

            service.complete(1L);
            assertEquals(ProductionOrderStatus.DONE, order.getStatus());
        }

        @Test
        @DisplayName("complete: без изделий → исключение")
        void completeNoItemsThrows() {
            ProductionOrder order = createOrder(1L, ProductionOrderStatus.IN_WORK);

            when(productionOrderRepository.findDetailedById(1L))
                    .thenReturn(Optional.of(order));
            // См. planMissingZnpThrows: отказ «закрывать нечего» — до save.
            when(productionOrderItemRepository.countByOrderId(1L))
                    .thenReturn(0L);

            IllegalStateException ex = assertThrows(IllegalStateException.class,
                    () -> service.complete(1L));
            assertTrue(ex.getMessage().contains("нет изделий"));
        }
    }

    /* ======================== ОТМЕНА ======================== */

    @Nested
    @DisplayName("cancel() — отмена заказа")
    class CancelTests {

        @Test
        @DisplayName("cancel: «Новый» → «Отменён»")
        void cancelNew() {
            ProductionOrder order = createOrder(1L, ProductionOrderStatus.NEW);

            when(productionOrderRepository.findDetailedById(1L))
                    .thenReturn(Optional.of(order));
            when(productionOrderRepository.save(any()))
                    .thenAnswer(i -> i.getArgument(0));

            service.cancel(1L);

            assertEquals(ProductionOrderStatus.CANCELLED, order.getStatus());
        }

        @Test
        @DisplayName("cancel: «В работе» → «Отменён»")
        void cancelInWork() {
            ProductionOrder order = createOrder(1L, ProductionOrderStatus.IN_WORK);

            when(productionOrderRepository.findDetailedById(1L))
                    .thenReturn(Optional.of(order));
            when(productionOrderRepository.save(any()))
                    .thenAnswer(i -> i.getArgument(0));

            service.cancel(1L);

            assertEquals(ProductionOrderStatus.CANCELLED, order.getStatus());
        }

        @Test
        @DisplayName("cancel: «Отменён» → исключение")
        void cancelAlreadyCancelled() {
            ProductionOrder order = createOrder(1L, ProductionOrderStatus.CANCELLED);

            when(productionOrderRepository.findDetailedById(1L))
                    .thenReturn(Optional.of(order));

            IllegalStateException ex = assertThrows(IllegalStateException.class,
                    () -> service.cancel(1L));
            assertTrue(ex.getMessage().contains("уже отменён"));
        }

        @Test
        @DisplayName("cancel: «Выполнен» → исключение")
        void cancelDoneThrows() {
            ProductionOrder order = createOrder(1L, ProductionOrderStatus.DONE);

            when(productionOrderRepository.findDetailedById(1L))
                    .thenReturn(Optional.of(order));

            IllegalStateException ex = assertThrows(IllegalStateException.class,
                    () -> service.cancel(1L));
            assertTrue(ex.getMessage().contains("Выполненный"));
        }
    }

    /* ======================== ВОЗВРАТ ======================== */

    @Nested
    @DisplayName("reopen() — возврат отменённого ЗНП")
    class ReopenTests {

        @Test
        @DisplayName("reopen: «Отменён» → «Новый» (ЗНП)")
        void reopenCancelledComponent() {
            ProductionOrder order = createOrder(1L, ProductionOrderStatus.CANCELLED);
            order.setParentProductionOrder(createOrder(2L, ProductionOrderStatus.IN_WORK));

            when(productionOrderRepository.findDetailedById(1L))
                    .thenReturn(Optional.of(order));
            when(productionOrderRepository.save(any()))
                    .thenAnswer(i -> i.getArgument(0));

            service.reopen(1L);

            assertEquals(ProductionOrderStatus.NEW, order.getStatus());
        }

        @Test
        @DisplayName("reopen: выпуск → исключение")
        void reopenRootThrows() {
            ProductionOrder order = createOrder(1L, ProductionOrderStatus.CANCELLED);
            // isRoot() = true (parent = null, znpKind = KITTING)

            when(productionOrderRepository.findDetailedById(1L))
                    .thenReturn(Optional.of(order));

            IllegalStateException ex = assertThrows(IllegalStateException.class,
                    () -> service.reopen(1L));
            assertTrue(ex.getMessage().contains("только заказ-комплектующий"));
        }

        @Test
        @DisplayName("reopen: не отменён → исключение")
        void reopenNotCancelledThrows() {
            ProductionOrder order = createOrder(1L, ProductionOrderStatus.IN_WORK);
            order.setParentProductionOrder(createOrder(2L, ProductionOrderStatus.IN_WORK));

            when(productionOrderRepository.findDetailedById(1L))
                    .thenReturn(Optional.of(order));

            IllegalStateException ex = assertThrows(IllegalStateException.class,
                    () -> service.reopen(1L));
            assertTrue(ex.getMessage().contains("не отменён"));
        }
    }

    /* ======================== КАСКАД ======================== */

    @Nested
    @DisplayName("Каскадный перевод статусов")
    class CascadeTests {

        @Test
        @DisplayName("plan: каскад «В работе» на детей")
        void planCascadeToChildren() {
            ProductionOrder parent = createOrder(1L, ProductionOrderStatus.NEW);
            ProductionOrder child = createOrder(2L, ProductionOrderStatus.NEW, parent);

            when(productionOrderRepository.findDetailedById(1L))
                    .thenReturn(Optional.of(parent));
            when(productionOrderRepository.findActiveChildren(1L))
                    .thenReturn(List.of(child));
            when(productionOrderRepository.findActiveChildren(2L))
                    .thenReturn(List.of());
            when(productionOrderRepository.save(any()))
                    .thenAnswer(i -> i.getArgument(0));
            when(productionOrderItemRepository.countByOrderId(1L))
                    .thenReturn(0L);
            when(productionOrderItemRepository.countWithoutZnpByOrderId(1L))
                    .thenReturn(0L);

            service.plan(1L);

            assertEquals(ProductionOrderStatus.IN_WORK, parent.getStatus());
            assertEquals(ProductionOrderStatus.IN_WORK, child.getStatus());
        }

        @Test
        @DisplayName("cancel: каскад «Отменён» на детей")
        void cancelCascadeToChildren() {
            ProductionOrder parent = createOrder(1L, ProductionOrderStatus.IN_WORK);
            ProductionOrder child = createOrder(2L, ProductionOrderStatus.IN_WORK, parent);

            when(productionOrderRepository.findDetailedById(1L))
                    .thenReturn(Optional.of(parent));
            when(productionOrderRepository.findActiveChildren(1L))
                    .thenReturn(List.of(child));
            when(productionOrderRepository.findActiveChildren(2L))
                    .thenReturn(List.of());
            when(productionOrderRepository.save(any()))
                    .thenAnswer(i -> i.getArgument(0));

            service.cancel(1L);

            assertEquals(ProductionOrderStatus.CANCELLED, parent.getStatus());
            assertEquals(ProductionOrderStatus.CANCELLED, child.getStatus());
        }

        @Test
        @DisplayName("plan: не каскадит на закрытых детей")
        void planSkipClosedChildren() {
            ProductionOrder parent = createOrder(1L, ProductionOrderStatus.NEW);
            ProductionOrder closedChild = createOrder(2L, ProductionOrderStatus.DONE, parent);

            when(productionOrderRepository.findDetailedById(1L))
                    .thenReturn(Optional.of(parent));
            when(productionOrderRepository.findActiveChildren(1L))
                    .thenReturn(List.of(closedChild));
            /*
             * findActiveChildren(2L) не стабится: закрытый заказ не
             * обходится ни проверкой плана, ни каскадом, лишний стаб только
             * закрыл бы это поведение.
             */
            when(productionOrderRepository.save(any()))
                    .thenAnswer(i -> i.getArgument(0));
            when(productionOrderItemRepository.countByOrderId(1L))
                    .thenReturn(0L);
            when(productionOrderItemRepository.countWithoutZnpByOrderId(1L))
                    .thenReturn(0L);

            service.plan(1L);

            assertEquals(ProductionOrderStatus.IN_WORK, parent.getStatus());
            // Закрытый ребёнок не должен быть переведён
            assertEquals(ProductionOrderStatus.DONE, closedChild.getStatus());
            verify(productionOrderRepository, never()).save(closedChild);
        }
    }

    /* ======================== ЧАСТИЧНО ВЫПОЛНЕН ======================== */

    @Nested
    @DisplayName("Статус «Частично выполнен»")
    class PartiallyDoneTests {

        @Test
        @DisplayName("Статус PARTIALLY_DONE существует и имеет отображаемое имя")
        void partiallyDoneExists() {
            ProductionOrderStatus status = ProductionOrderStatus.PARTIALLY_DONE;
            assertNotNull(status.getDisplayName());
            assertEquals("Частично выполнен", status.getDisplayName());
        }

        @Test
        @DisplayName("PARTIALLY_DONE → complete → DONE")
        void partiallyDoneToDone() {
            ProductionOrder order = createOrder(1L, ProductionOrderStatus.PARTIALLY_DONE);
            ProductionOrderItem item = createItem(1L, 1L, ProductionItemStatus.IN_WORK);
            order.addItem(item);

            when(productionOrderRepository.findDetailedById(1L))
                    .thenReturn(Optional.of(order));
            when(productionOrderRepository.save(any()))
                    .thenAnswer(i -> i.getArgument(0));
            when(productionOrderItemRepository.countByOrderId(1L))
                    .thenReturn(1L);

            service.complete(1L);

            assertEquals(ProductionOrderStatus.DONE, order.getStatus());
        }
    }

    /* ======================== ВСПОМОГАТЕЛЬНЫЕ МЕТОДЫ ======================== */

    private ProductionOrder createOrder(Long id, ProductionOrderStatus status) {
        return createOrder(id, status, null);
    }

    /** Заказ покупателя — основание плана, по которому проверяется ЗНП. */
    private CustomerOrder customerOrder(Long id) {
        CustomerOrder order = new CustomerOrder();
        order.setId(id);
        return order;
    }

    private ProductionOrder createOrder(Long id, ProductionOrderStatus status,
                                        ProductionOrder parent) {
        ProductionOrder order = new ProductionOrder();
        order.setId(id);
        order.setStatus(status);
        order.setNumber("ЗНП-" + id);
        order.setActive(true);
        order.setZnpKind(ZnpKind.KITTING);
        order.setParentProductionOrder(parent);
        order.setItems(new ArrayList<>());
        return order;
    }

    private ProductionOrderItem createItem(Long id, Long orderId,
                                           ProductionItemStatus status) {
        ProductionOrderItem item = new ProductionOrderItem();
        item.setId(id);
        item.setStatus(status);
        item.setPosition(1);
        return item;
    }

    /**
     * Серийник датчика заказа покупателя.
     *
     * Маршрут комплектования ищется по классификатору изделия,
     * поэтому серийнику достаточно классификатора.
     */
    private ProductSerial createSensorSerial(Long id, Long classifierId) {

        ProductClassifier classifier = new ProductClassifier();
        classifier.setId(classifierId);

        ProductSerial serial = new ProductSerial();
        serial.setId(id);
        serial.setProductClassifier(classifier);

        return serial;
    }

    /** Маршрут изделия, по которому идут группы и операции комплектования. */
    private TechProcess createRoute(Long id) {

        TechProcess route = new TechProcess();
        route.setId(id);

        return route;
    }

    /** Узел базового маршрута: комплектовочная операция изделия. */
    private TechProcessOperation createKittingNode(Long operationId) {

        return createKittingNode(operationId, null);
    }

    /** Узел маршрута в группе комплектования: номер ЗНП ведётся по группе. */
    private TechProcessOperation createKittingNode(
            Long operationId,
            Integer groupSlot
    ) {

        Operation operation = new Operation();
        operation.setId(operationId);

        TechProcessOperation node = new TechProcessOperation();
        node.setId(operationId);
        node.setOperation(operation);
        node.setKittingGroupSlot(groupSlot);

        return node;
    }
}
