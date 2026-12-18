package ru.company.production.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import ru.company.production.entity.Operation;
import ru.company.production.entity.OperationName;
import ru.company.production.entity.OperationType;
import ru.company.production.entity.OrderScheduleRow;
import ru.company.production.entity.OrganizationUnit;
import ru.company.production.repository.ClassifierInclusionRepository;
import ru.company.production.repository.KittingZnpLinkView;
import ru.company.production.repository.OrganizationUnitRepository;
import ru.company.production.repository.OrderScheduleRowRepository;
import ru.company.production.repository.ProductClassifierRepository;
import ru.company.production.repository.ProductSerialRepository;
import ru.company.production.repository.ProductionOrderItemRepository;
import ru.company.production.repository.ProductionOrderSerialProjection;
import ru.company.production.repository.SerialProductionOrderRepository;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Граница раздела «Комплектование деталей и материалов».
 *
 * <p>Раздел показывает работу, под которую заказ-комплектующий ещё не
 * поднят, но только по позициям, чей серийник уже выпущен: серийник
 * рождается вместе с выпуском, а выпуск — когда диспетчер взял заказ в
 * работу. Строка плана без серийника — работа, не выданная ещё ни
 * одному участнику, и в счётчике склада она появляться не вправе.
 */
@ExtendWith(MockitoExtension.class)
class WarehouseKittingPlainSectionTest {

    @Mock private OrganizationUnitRepository organizationUnitRepository;
    @Mock private WorkshopDistributionService distributionService;
    @Mock private WorkshopDistributionSerialService serialService;
    @Mock private SerialProductionOrderRepository serialProductionOrderRepository;
    @Mock private OrderScheduleRowRepository scheduleRowRepository;
    @Mock private ProductSerialRepository serialRepository;
    @Mock private ProductClassifierRepository classifierRepository;
    @Mock private ClassifierInclusionRepository inclusionRepository;
    @Mock private ProductionOrderItemRepository itemRepository;
    @Mock private SerialMovementJournalService journal;
    @Mock private UnitHandoverService handoverService;
    @Mock private QuarantineTransferService quarantineTransferService;

    private WarehouseKittingService service;

    @BeforeEach
    void setUp() {
        service = new WarehouseKittingService(
                organizationUnitRepository,
                distributionService,
                serialService,
                serialProductionOrderRepository,
                scheduleRowRepository,
                serialRepository,
                classifierRepository,
                inclusionRepository,
                itemRepository,
                journal,
                handoverService,
                quarantineTransferService
        );

        OrganizationUnit unit = new OrganizationUnit();
        unit.setId(5L);
        when(organizationUnitRepository.findByCodeIgnoreCase(
                "ASSEMBLY_WAREHOUSE"))
                .thenReturn(Optional.of(unit));
    }

    /** Строка плана склада с комплектовочной операцией. */
    private static OrderScheduleRow row(long id) {
        OperationType type = new OperationType();
        type.setCode("KITTING");

        OperationName name = new OperationName();
        name.setName("Комплектование");

        Operation operation = new Operation();
        operation.setId(9L);
        operation.setOperationType(type);
        operation.setOperationName(name);

        OrderScheduleRow row = new OrderScheduleRow();
        row.setId(id);
        row.setOperation(operation);
        return row;
    }

    @Test
    @DisplayName("строка без серийника не попадает в раздел и в счётчик")
    void plainHidesRowsWithoutSerial() {
        OrderScheduleRow issued = row(1L);
        OrderScheduleRow notIssued = row(2L);

        when(distributionService.findKittingRows(any(), any()))
                .thenReturn(List.of(issued, notIssued));

        /*
         * Серийник есть только у первой строки: выпуск по ней уже
         * выдан, вторая позиция ещё не выпущена.
         */
        ProductionOrderSerialProjection projection =
                mock(ProductionOrderSerialProjection.class);
        when(projection.getSerialId()).thenReturn(77L);
        when(serialService.resolve(any()))
                .thenReturn(Map.of(1L, projection));

        KittingZnpLinkView link = mock(KittingZnpLinkView.class);
        when(link.getSerialId()).thenReturn(77L);
        when(link.getOperationId()).thenReturn(9L);
        when(link.getZnpNumber())
                .thenReturn("ЗНП-2026-00000009198");

        when(serialProductionOrderRepository.findZnpLinksBySerialIds(any()))
                .thenReturn(List.of(link));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<OrderScheduleRow>> captor =
                ArgumentCaptor.forClass(List.class);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<Long, String>> znpCaptor =
                ArgumentCaptor.forClass(Map.class);

        when(distributionService.groupKittingRows(
                captor.capture(), znpCaptor.capture()))
                .thenReturn(List.of());

        service.findPlainOperations(
                WarehouseKittingService.Section.PLAIN);

        assertEquals(List.of(issued), captor.getValue(),
                "в раздел уходит только строка с выпущенным серийником");

        assertEquals("ЗНП-2026-00000009198",
                znpCaptor.getValue().get(1L),
                "номер ЗНП приходит из привязки «серийник + операция»");

        assertEquals(1L, service.countSections().plain(),
                "счётчик меню считает те же строки, что и список");
    }
}