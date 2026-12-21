package ru.company.production.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import ru.company.production.entity.CustomerOrder;
import ru.company.production.entity.CustomerOrderItem;
import ru.company.production.entity.Operation;
import ru.company.production.entity.OperationName;
import ru.company.production.entity.OrderPriority;
import ru.company.production.entity.ProductClassifier;
import ru.company.production.entity.ProductType;
import ru.company.production.entity.TechProcess;
import ru.company.production.entity.TechProcessClassifier;
import ru.company.production.entity.TechProcessOperation;
import ru.company.production.entity.TechProcessType;
import ru.company.production.repository.CustomerOrderRepository;
import ru.company.production.repository.EmployeeAbsenceRepository;
import ru.company.production.repository.HolidayDayRepository;
import ru.company.production.repository.OrderScheduleRowRepository;
import ru.company.production.repository.ProductionOrderRepository;
import ru.company.production.repository.TechProcessClassifierRepository;
import ru.company.production.repository.TechProcessRepository;
import ru.company.production.repository.UserRepository;
import ru.company.production.repository.WorkshopStaffBindingRepository;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Позиция прибора в заказе покупателя не планируется.
 *
 * Прибор изготавливается заранее групповым заказом, передаётся на
 * склад ГП и выдаётся оттуда под систему (см.
 * {@link SgpIssueService#issueForSystem}), поэтому операции по нему в
 * заказе покупателя не распределяются, и его маршрут планировщику не
 * нужен вовсе.
 */
@ExtendWith(MockitoExtension.class)
class OrderSchedulingServiceDeviceItemTest {

    @Mock private CustomerOrderRepository customerOrderRepository;
    @Mock private ProductionOrderRepository productionOrderRepository;
    @Mock private TechProcessClassifierRepository
            techProcessClassifierRepository;
    @Mock private TechProcessRepository techProcessRepository;
    @Mock private OrderScheduleRowRepository scheduleRowRepository;
    @Mock private WorkshopStaffBindingRepository staffBindingRepository;
    @Mock private EmployeeAbsenceRepository employeeAbsenceRepository;
    @Mock private HolidayDayRepository holidayDayRepository;
    @Mock private OrderPriorityService orderPriorityService;
    @Mock private UserRepository userRepository;

    private OrderSchedulingService service;

    @BeforeEach
    void setUp() {
        service = new OrderSchedulingService(
                customerOrderRepository,
                productionOrderRepository,
                techProcessClassifierRepository,
                techProcessRepository,
                scheduleRowRepository,
                staffBindingRepository,
                employeeAbsenceRepository,
                holidayDayRepository,
                orderPriorityService,
                userRepository
        );
    }

    @Test
    @DisplayName("Операции прибора не попадают в план, операции датчика — попадают")
    void deviceItemIsNotScheduled() {
        Long orderId = 1L;
        Long sensorClassifierId = 10L;
        Long deviceClassifierId = 20L;

        ProductClassifier sensor = classifier(
                sensorClassifierId, ProductType.SENSOR, 10001, "Датчик");
        ProductClassifier device = classifier(
                deviceClassifierId, ProductType.DEVICE, 20001, "Прибор");

        TechProcess sensorProcess =
                process(100L, "ТП-100", 1000L, "Монтаж датчика");

        when(techProcessClassifierRepository
                .findBasicForClassifier(sensorClassifierId))
                .thenReturn(Optional.of(new TechProcessClassifier(
                        sensorProcess, sensor, true)));

        when(techProcessRepository.findFullById(100L))
                .thenReturn(Optional.of(sensorProcess));

        CustomerOrder order = new CustomerOrder();
        order.setId(orderId);
        order.setNumber("ЗП-2026-001");
        order.setPriority(priority());
        order.addItem(item(sensor, new BigDecimal("1")));
        order.addItem(item(device, new BigDecimal("1")));

        when(customerOrderRepository.findFullById(orderId))
                .thenReturn(Optional.of(order));

        OrderSchedulingService.ScheduleResult result =
                service.preview(orderId);

        assertEquals(1, result.rows().size());
        assertEquals(1, result.rows().get(0).itemPosition());
        assertEquals("Монтаж датчика",
                result.rows().get(0).operationName());

        /*
         * Маршрут прибора не запрашивается вовсе: прибор не должен
         * попасть ни в план, ни в распределение работ цеха.
         */
        verify(techProcessClassifierRepository, never())
                .findBasicForClassifier(deviceClassifierId);

        assertTrue(
                result.rows().stream()
                        .noneMatch(row -> row.itemPosition() == 2),
                "Позиция прибора не должна давать строк плана"
        );
    }

    private static ProductClassifier classifier(
            Long id,
            ProductType type,
            Integer code,
            String name
    ) {
        ProductClassifier classifier = new ProductClassifier();
        classifier.setId(id);
        classifier.setProductType(type);
        classifier.setCode(code);
        classifier.setName(name);

        return classifier;
    }

    private static CustomerOrderItem item(
            ProductClassifier classifier,
            BigDecimal quantity
    ) {
        CustomerOrderItem item = new CustomerOrderItem();
        item.setProductClassifier(classifier);
        item.setQuantity(quantity);
        item.setTechProcessType(TechProcessType.BASIC);

        return item;
    }

    private static OrderPriority priority() {
        OrderPriority priority = new OrderPriority();
        priority.setName("Обычный");
        priority.setStartDays(0);
        priority.setMaxLoadPercent(100);
        priority.setTransitionDays(0);
        priority.setMaxManufacturingDays(0);

        return priority;
    }

    private static TechProcess process(
            Long processId,
            String code,
            Long operationId,
            String operationName
    ) {
        OperationName name = new OperationName();
        name.setId(operationId + 1);
        name.setName(operationName);

        Operation operation = new Operation();
        operation.setId(operationId);
        operation.setOperationName(name);

        TechProcessOperation node = new TechProcessOperation();
        node.setId(operationId);
        node.setOperation(operation);
        node.setPredecessors(Set.of());
        node.setLaborHours(BigDecimal.ONE);

        TechProcess process = new TechProcess();
        process.setId(processId);
        process.setCode(code);
        process.setOperations(List.of(node));

        return process;
    }
}
