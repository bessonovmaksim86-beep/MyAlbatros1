package ru.company.production.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import ru.company.production.entity.AppUser;
import ru.company.production.entity.ClassifierInclusion;
import ru.company.production.entity.Operation;
import ru.company.production.entity.OperationName;
import ru.company.production.entity.OperationType;
import ru.company.production.entity.OrderScheduleRow;
import ru.company.production.entity.ProductClassifier;
import ru.company.production.entity.ProductSerial;
import ru.company.production.entity.ProductType;
import ru.company.production.entity.ProductionOrder;
import ru.company.production.repository.ClassifierInclusionRepository;
import ru.company.production.repository.OrganizationUnitRepository;
import ru.company.production.repository.OrderScheduleRowRepository;
import ru.company.production.repository.ProductClassifierRepository;
import ru.company.production.repository.ProductSerialRepository;
import ru.company.production.repository.ProductionOrderItemRepository;
import ru.company.production.repository.SerialProductionOrderRepository;
import ru.company.production.repository.ZnpCellLinkView;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Количество ячеек из наименования изделия (V130).
 *
 * <p>У многоточечного датчика число ячеек задаёт текст заказа:
 * «Измеритель температуры многоточечный ДТМ3-10-1-16,00-… (расстояние
 * до точек измерения: 0,8; 1,8; …; 15,8)» — шестнадцать. Технолог
 * помечает позицию состава галочкой, и склад обязан внести ровно
 * столько номеров, а не один.
 *
 * <p>Проверяются обе границы: шестнадцатая ячейка проходит,
 * семнадцатая — отклоняется.
 */
@ExtendWith(MockitoExtension.class)
class WarehouseKittingNameQuantityTest {

    private static final long ROW_ID = 71L;
    private static final long ORDER_ID = 45L;
    private static final long CARRIER_CLASSIFIER_ID = 7L;
    private static final long CELL_CLASSIFIER_ID = 5L;
    private static final String CELL_NUMBER = "510200053";
    private static final LocalDateTime MOMENT =
            LocalDateTime.of(2026, 12, 15, 10, 0);

    /** Наименование позиции заказа: шестнадцать точек измерения. */
    private static final String DTM3 =
            "Измеритель температуры многоточечный ДТМ3-10-1-16,00-0-16-00-1-0-0-0-100-3-I "
                    + "(расстояние до точек измерения: 0,8; 1,8; 2,8; 3,8; 4,8; 5,8; "
                    + "6,8; 7,8; 8,8; 9,8; 10,8; 11,8; 12,8; 13,8; 14,8; 15,8)";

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

    /** Позиция состава: количество берётся из наименования. */
    private static ClassifierInclusion inclusion() {

        ClassifierInclusion inclusion = new ClassifierInclusion();
        inclusion.setQuantityFromName(true);
        inclusion.setNamePhrase("расстояние до точек измерения");
        inclusion.setNameSeparator(";");

        return inclusion;
    }

    /** Строка плана с комплектовочной операцией «Комплектование ЯПР99». */
    private static OrderScheduleRow scheduleRow() {

        OperationType type = new OperationType();
        type.setCode("KITTING_CELL");

        OperationName name = new OperationName();
        name.setName("Комплектование ЯПР99");

        Operation operation = new Operation();
        operation.setId(11L);
        operation.setOperationType(type);
        operation.setOperationName(name);

        ProductionOrder order = new ProductionOrder();
        order.setId(ORDER_ID);
        order.setNumber("ЗНП-16");

        OrderScheduleRow row = new OrderScheduleRow();
        row.setId(ROW_ID);
        row.setOperation(operation);
        row.setProductionOrder(order);

        return row;
    }

    /** Ячейка, принятая складом и отмеченная готовой. */
    private static ProductSerial acceptedCell() {

        ProductClassifier classifier = new ProductClassifier();
        classifier.setId(CELL_CLASSIFIER_ID);
        classifier.setCode(5102);
        classifier.setName("ЯПР99");

        ProductSerial serial = new ProductSerial();
        serial.setId(2L);
        serial.setProductType(ProductType.CELL);
        serial.setProductClassifier(classifier);
        serial.setAcceptedAt(MOMENT);
        serial.setCellReadyAt(MOMENT);

        return serial;
    }

    private static AppUser executor() {

        AppUser user = new AppUser();
        user.setId(3L);
        user.setUsername("spf-01");

        return user;
    }

    /** Строка матрицы «ячейка вошла в заказ» — ответ состава заказа. */
    private static ZnpCellLinkView cellLink(String znpNumber,
                                            String cellNumber) {

        return new ZnpCellLinkView() {

            @Override
            public String getZnpNumber() {
                return znpNumber;
            }

            @Override
            public Long getSerialId() {
                return 2L;
            }

            @Override
            public String getCellNumber() {
                return cellNumber;
            }
        };
    }

    /** Общие заглушки привязки: номер проходит все проверки склада. */
    private void stubAttach(long already) {

        when(scheduleRowRepository.findRowForAttachById(ROW_ID))
                .thenReturn(Optional.of(scheduleRow()));
        when(serialRepository.findDetailsByFullNumbers(List.of(CELL_NUMBER)))
                .thenReturn(List.of(acceptedCell()));
        when(quarantineTransferService.findActiveQuarantineNumbers())
                .thenReturn(Set.of());
        when(serialProductionOrderRepository.existsActiveLinkBySerialId(2L))
                .thenReturn(false);
        when(itemRepository.findCarrierClassifierIdsOfZnp(ORDER_ID))
                .thenReturn(List.of(CARRIER_CLASSIFIER_ID));
        when(inclusionRepository.findByOwnerAndTarget(
                CARRIER_CLASSIFIER_ID, CELL_CLASSIFIER_ID))
                .thenReturn(List.of(inclusion()));
        when(classifierRepository.findCellsByNameContaining(any()))
                .thenReturn(List.of());
        when(serialService.resolveItemNames(any()))
                .thenReturn(java.util.Map.of());
        when(serialService.itemNameOf(any(), any()))
                .thenReturn(DTM3);
        when(serialProductionOrderRepository.countCellsOfClassifierInOrder(
                ORDER_ID, CELL_CLASSIFIER_ID))
                .thenReturn(already);
    }

    @Test
    @DisplayName("шестнадцать ячеек по наименованию привязываются")
    void attachesCellWhenNameQuantityNotReached() {

        stubAttach(15L);

        when(scheduleRowRepository.countRowsOfProductionOrderAndOperation(
                any(), any())).thenReturn(0L);

        /*
         * Успешный ответ несёт состав заказа: раздел вносит номер
         * без перезагрузки страницы и обновляет список ячеек и
         * подсказку «внесено/осталось» прямо по ответу сервиса.
         */
        when(serialProductionOrderRepository.findCellsByZnpNumbers(
                List.of("ЗНП-16")))
                .thenReturn(List.of(cellLink("ЗНП-16", CELL_NUMBER)));

        WarehouseKittingService.KittingResult result =
                service.attachCellToZnp(ROW_ID, CELL_NUMBER, executor());

        assertTrue(result.completed(), result.message());
        verify(serialProductionOrderRepository).save(any());
        assertEquals(List.of(CELL_NUMBER), result.attachedNumbers());
    }

    @Test
    @DisplayName("плановая единица изделия не мешает внести вторую ячейку")
    void attachesSecondCellWhenPlanCountsDevicesNotCells() {

        stubAttach(1L);

        /*
         * План серийного ЗНП считает экземпляры изделия: один
         * датчик — одна строка графика. Шестнадцать ячеек, и вторая
         * ячейка обязана пройти — иначе склад останавливался на
         * первой.
         */
        when(scheduleRowRepository.countRowsOfProductionOrderAndOperation(
                any(), any())).thenReturn(1L);

        when(serialProductionOrderRepository.findCellsByZnpNumbers(
                List.of("ЗНП-16")))
                .thenReturn(List.of(
                        cellLink("ЗНП-16", "510200052"),
                        cellLink("ЗНП-16", CELL_NUMBER)));

        WarehouseKittingService.KittingResult result =
                service.attachCellToZnp(ROW_ID, CELL_NUMBER, executor());

        assertTrue(result.completed(), result.message());
        verify(serialProductionOrderRepository).save(any());
        assertEquals(2, result.attachedCount());
    }

    @Test
    @DisplayName("сверх количества из наименования ячейка не вносится")
    void rejectsCellBeyondNameQuantity() {

        stubAttach(16L);

        WarehouseKittingService.KittingResult result =
                service.attachCellToZnp(ROW_ID, CELL_NUMBER, executor());

        assertFalse(result.completed());
        assertTrue(result.message().contains("16"), result.message());
        verify(serialProductionOrderRepository, never()).save(any());
    }
}