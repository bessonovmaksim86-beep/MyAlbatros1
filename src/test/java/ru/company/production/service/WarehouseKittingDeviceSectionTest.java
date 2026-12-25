package ru.company.production.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import ru.company.production.entity.OperationTypeCode;
import ru.company.production.entity.OrganizationUnit;
import ru.company.production.repository.ClassifierInclusionRepository;
import ru.company.production.repository.OrganizationUnitRepository;
import ru.company.production.repository.OrderScheduleRowRepository;
import ru.company.production.repository.ProductClassifierRepository;
import ru.company.production.repository.ProductSerialRepository;
import ru.company.production.repository.ProductionOrderItemRepository;
import ru.company.production.repository.SerialProductionOrderRepository;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Раздел «Комплектование приборов» склада готовой продукции.
 *
 * <p>Склад ГП комплектует только то, что предусматривает
 * техпроцесс: прибор для системы выдают операцией
 * {@link OperationTypeCode#DEVICE_RECEIPT}. Нет такой операции в
 * маршруте — нет строки плана, и задание на склад не появляется.
 * Поэтому отбор раздела обязан идти по этому единственному типу и по
 * подразделению склада ГП, а не по общему набору комплектования:
 * иначе на складе появились бы чужие работы.
 */
@ExtendWith(MockitoExtension.class)
class WarehouseKittingDeviceSectionTest {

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
    }

    @Test
    @DisplayName("склад ГП берёт получение и комплектование прибора для системы")
    void deviceSectionTakesDeviceReceiptOnly() {

        assertEquals(
                List.of(
                        OperationTypeCode.DEVICE_RECEIPT.name(),
                        OperationTypeCode.KITTING_DEVICE.name()
                ),
                WarehouseKittingService.Section.DEVICE.operationTypeCodes()
        );

        assertEquals(
                "FINISHED_PRODUCT_WAREHOUS",
                WarehouseKittingService.Section.DEVICE.getUnitCode()
        );
    }

    @Test
    @DisplayName("разделы комплектования делят работу по типу операции")
    void otherSectionsKeepKittingTypes() {

        /*
         * Ячейки по ЗНП (KITTING_ZNP) — только в раздел «Комплектование
         * ячеек по ЗНП»; детали и материалы (KITTING) — только в
         * раздел «Комплектование деталей и материалов».
         */
        assertEquals(
                List.of(OperationTypeCode.KITTING_ZNP.name()),
                WarehouseKittingService.Section.ZNP.operationTypeCodes()
        );

        assertEquals(
                List.of(OperationTypeCode.KITTING.name()),
                WarehouseKittingService.Section.PLAIN.operationTypeCodes()
        );

        assertFalse(
                WarehouseKittingService.Section.ZNP.operationTypeCodes()
                        .contains(OperationTypeCode.DEVICE_RECEIPT.name())
        );

        assertFalse(
                WarehouseKittingService.Section.PLAIN.operationTypeCodes()
                        .contains(OperationTypeCode.KITTING_ZNP.name())
        );
    }

    @Test
    @DisplayName("список склада ГП отбирается по подразделению и типу прибора")
    void deviceOperationsFilterByUnitAndType() {

        OrganizationUnit unit = new OrganizationUnit();

        unit.setId(10L);

        when(organizationUnitRepository.findByCodeIgnoreCase(
                "FINISHED_PRODUCT_WAREHOUS"))
                .thenReturn(Optional.of(unit));

        service.findOperations(WarehouseKittingService.Section.DEVICE);

        verify(distributionService).findKittingOperations(
                List.of(10L),
                List.of(
                        OperationTypeCode.DEVICE_RECEIPT.name(),
                        OperationTypeCode.KITTING_DEVICE.name()
                )
        );
    }

    @Test
    @DisplayName("нет подразделения склада ГП — нет и работы")
    void missingUnitMeansNoWork() {

        when(organizationUnitRepository.findByCodeIgnoreCase(
                "FINISHED_PRODUCT_WAREHOUS"))
                .thenReturn(Optional.empty());

        assertTrue(
                service.findOperations(
                        WarehouseKittingService.Section.DEVICE
                ).isEmpty()
        );
    }
}