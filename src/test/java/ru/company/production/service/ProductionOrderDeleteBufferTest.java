package ru.company.production.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import ru.company.production.entity.ProductionOrder;
import ru.company.production.entity.ProductionOrderStatus;
import ru.company.production.entity.ZnpImportRow;
import ru.company.production.entity.ZnpImportStatus;
import ru.company.production.repository.CustomerOrderRepository;
import ru.company.production.repository.OperationRepository;
import ru.company.production.repository.OrderScheduleRowRepository;
import ru.company.production.repository.ProductClassifierRepository;
import ru.company.production.repository.ProductSerialOperationRepository;
import ru.company.production.repository.ProductSerialRepository;
import ru.company.production.repository.ProductionOrderItemRepository;
import ru.company.production.repository.ProductionOrderRepository;
import ru.company.production.repository.SerialProductionOrderRepository;
import ru.company.production.repository.TechProcessClassifierRepository;
import ru.company.production.repository.TechProcessKittingGroupRepository;
import ru.company.production.repository.TechProcessOperationRepository;
import ru.company.production.repository.TechProcessRepository;
import ru.company.production.repository.ZnpImportRowRepository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Удаление заказа на производство возвращает строку выгрузки 1С в
 * очередь необработанных.
 *
 * <p>Удаление мягкое: заказ снимается с работы (active = false), а
 * строка буфера, из которой он появился, снова становится PENDING —
 * диспетчер видит её в буфере и может привязать заказ заново.
 * Вышестоящий заказ уносит поддерево: потомки снимаются раньше
 * родителя, иначе проверка «в заказ входят комплектующие» не дала бы
 * его удалить.
 */
@ExtendWith(MockitoExtension.class)
class ProductionOrderDeleteBufferTest {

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

    @Test
    @DisplayName("удаление ЗНП возвращает его строку выгрузки в буфер необработанных")
    void deleteReturnsImportRowToPending() {

        ProductionOrder order = order(
                10L, "ЗНП-2026-010", ProductionOrderStatus.IN_WORK, null
        );

        ZnpImportRow row = row(5L, "0000009010");

        when(productionOrderRepository.findDetailedById(10L))
                .thenReturn(Optional.of(order));
        when(productionOrderRepository.save(any()))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(productionOrderRepository.existsActiveChildren(10L))
                .thenReturn(false);
        when(productSerialOperationRepository
                .existsPerformedByProductionOrderId(10L)).thenReturn(false);
        when(productSerialRepository.findByProductionOrderId(10L))
                .thenReturn(List.of());
        when(znpImportRowRepository
                .findByProductionOrderIdIn(List.of(10L)))
                .thenReturn(List.of(row));

        service.delete(10L);

        assertFalse(order.isActive(), "заказ обязан сняться с работы");

        assertEquals(ZnpImportStatus.PENDING, row.getStatus(),
                "строка выгрузки обязана вернуться в очередь");
        assertNull(row.getProcessedAt(),
                "отметка обработки обязана очиститься");
        assertNull(row.getNote(),
                "примечание обработки обязано очиститься");
        assertNull(row.getProductionOrder(),
                "связь с удалённым заказом обязана сняться");

        verify(znpImportRowRepository).saveAll(List.of(row));
    }

    @Test
    @DisplayName("вышестоящий заказ удаляет поддерево снизу вверх и возвращает все строки в буфер")
    void deleteSubtreeRemovesChildrenFirst() {

        ProductionOrder root = order(
                1L, "ЗНП-2026-001", ProductionOrderStatus.IN_WORK, null
        );
        ProductionOrder child = order(
                2L, "ЗНП-2026-002", ProductionOrderStatus.NEW, root
        );

        when(productionOrderRepository.findDetailedById(1L))
                .thenReturn(Optional.of(root));
        when(productionOrderRepository.findDetailedById(2L))
                .thenReturn(Optional.of(child));
        when(productionOrderRepository.findActiveChildren(1L))
                .thenReturn(List.of(child));
        when(productionOrderRepository.findActiveChildren(2L))
                .thenReturn(List.of());
        when(productionOrderRepository.save(any()))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(productionOrderRepository.existsActiveChildren(anyLong()))
                .thenReturn(false);
        when(productSerialOperationRepository
                .existsPerformedByProductionOrderId(anyLong()))
                .thenReturn(false);
        when(productSerialRepository.findByProductionOrderId(anyLong()))
                .thenReturn(List.of());

        ZnpImportRow rootRow = row(11L, "0000009001");
        ZnpImportRow childRow = row(12L, "0000009002");

        when(znpImportRowRepository
                .findByProductionOrderIdIn(List.of(1L)))
                .thenReturn(List.of(rootRow));
        when(znpImportRowRepository
                .findByProductionOrderIdIn(List.of(2L)))
                .thenReturn(List.of(childRow));

        List<ProductionOrder> removed = service.deleteSubtree(1L, null);

        assertEquals(List.of(child, root), removed,
                "потомок обязан сниматься раньше родителя");

        assertFalse(root.isActive());
        assertFalse(child.isActive());

        InOrder order = inOrder(znpImportRowRepository);
        order.verify(znpImportRowRepository).saveAll(List.of(childRow));
        order.verify(znpImportRowRepository).saveAll(List.of(rootRow));

        assertEquals(ZnpImportStatus.PENDING, childRow.getStatus());
        assertEquals(ZnpImportStatus.PENDING, rootRow.getStatus());
    }

    private static ProductionOrder order(
            Long id,
            String number,
            ProductionOrderStatus status,
            ProductionOrder parent
    ) {
        ProductionOrder order = new ProductionOrder();

        order.setId(id);
        order.setNumber(number);
        order.setStatus(status);
        order.setParentProductionOrder(parent);
        order.setActive(true);

        return order;
    }

    private static ZnpImportRow row(Long id, String number) {

        ZnpImportRow row = new ZnpImportRow();

        row.setId(id);
        row.setOrderNumber(number);
        row.setStatus(ZnpImportStatus.DONE);
        row.setProcessedAt(LocalDateTime.now());
        row.setNote("Привязан к заказу ЗП-2026-001");

        return row;
    }
}
