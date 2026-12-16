package ru.company.production.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import ru.company.production.entity.ZnpImportKind;
import ru.company.production.entity.ZnpImportRow;
import ru.company.production.entity.ZnpImportStatus;
import ru.company.production.repository.CustomerOrderRepository;
import ru.company.production.repository.OperationRepository;
import ru.company.production.repository.ProductionOrderRepository;
import ru.company.production.repository.ProductSerialRepository;
import ru.company.production.repository.SerialProductionOrderRepository;
import ru.company.production.repository.ZnpImportRowRepository;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Очистка буфера ЗНП кнопкой «Удалить все из буфера».
 *
 * <p>Главная проверка — подчинённость. Строка буфера ссылается на
 * строку буфера же ({@code parent_row_id}), и в очереди родитель с
 * потомком лежат рядом. Удалить родителя, не отцепив потомка, значит
 * сорвать очистку на внешнем ключе: диспетчер нажал кнопку, а буфер
 * остался неполностью разобран и без внятной причины. Поэтому тест
 * требует, чтобы ссылки потомков были разорваны и записаны ДО удалений.
 *
 * <p>Второй смысл — границы удаления. Обработанная строка помнит, из
 * какой выгрузки вырос её производственный заказ; удалив её, система
 * потеряла бы этот след без возможности восстановить.
 */
@ExtendWith(MockitoExtension.class)
class ZnpImportServiceClearBufferTest {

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

    // === Вспомогательное =============================================

    private static ZnpImportRow row(Long id, String orderNumber) {

        ZnpImportRow row = new ZnpImportRow();

        row.setId(id);
        row.setBatchKey("выгрузка.xls#2026-12-02T09:00");
        row.setLineNo(id.intValue());
        row.setOrderNumber(orderNumber);
        row.setKind(ZnpImportKind.PRODUCTION);
        row.setStatus(ZnpImportStatus.PENDING);

        return row;
    }

    /** Строка-потомок, повязанная на строку-родителя. */
    private static ZnpImportRow child(Long id, String orderNumber,
                                      ZnpImportRow parent) {

        ZnpImportRow row = row(id, orderNumber);

        row.setParentRow(parent);
        row.setParentNumber(parent.getOrderNumber());

        return row;
    }

    // === Пустой буфер =================================================

    @Test
    @DisplayName("Пустой буфер: ноль удалено, в репозиторий за удалениями не идут")
    void doesNothingOnEmptyBuffer() {

        when(importRowRepository.findUnprocessed()).thenReturn(List.of());

        assertEquals(0, service.clearBuffer());

        verifyNoInteractions(productMatcher, serialKittingService,
                productionOrderService);

        verify(importRowRepository, never()).deleteAll(anyList());
    }

    // === Границы удаления =============================================

    @Test
    @DisplayName("Удаляются только необработанные строки — их и вернул репозиторий")
    void deletesOnlyUnprocessedRows() {

        ZnpImportRow pending = row(1L, "0000001234");
        ZnpImportRow skipped = row(2L, "0000001235");

        skipped.setStatus(ZnpImportStatus.SKIPPED);

        /*
         * Обработанная строка в выборку не попадает — её отдаёт сам
         * запрос репозитория; сервис обязан удалить ровно то, что ему
         * назвали, и ни строкой больше.
         */
        when(importRowRepository.findUnprocessed())
                .thenReturn(List.of(pending, skipped));
        when(importRowRepository.findByParentRowIdIn(List.of(1L, 2L)))
                .thenReturn(List.of());

        assertEquals(2, service.clearBuffer());

        ArgumentCaptor<List<ZnpImportRow>> deleted =
                ArgumentCaptor.forClass(List.class);

        verify(importRowRepository).deleteAll(deleted.capture());

        assertEquals(List.of(pending, skipped), deleted.getValue());
    }

    // === Подчинённость =================================================

    @Test
    @DisplayName("Потомок удаляемой строки отвязывается до удалений")
    void detachesChildrenBeforeDeleting() {

        ZnpImportRow parent = row(1L, "0000001234");
        ZnpImportRow child = child(2L, "0000001240", parent);

        when(importRowRepository.findUnprocessed())
                .thenReturn(List.of(parent, child));
        when(importRowRepository.findByParentRowIdIn(List.of(1L, 2L)))
                .thenReturn(List.of(child));

        assertEquals(2, service.clearBuffer());

        /*
         * Ссылка рвётся в объекте и уходит в базу: пока она стоит,
         * удаление родителя нарушает внешний ключ, и вся очистка
         * откатывается.
         */
        assertNull(child.getParentRow());

        verify(importRowRepository).saveAll(List.of(child));

        /* Номер родителя остаётся: иерархию видно и без ссылки. */
        assertEquals("0000001234", child.getParentNumber());
    }

    @Test
    @DisplayName("Отвязка потомков записывается раньше удалений")
    void flushesDetachmentBeforeDelete() {

        ZnpImportRow parent = row(1L, "0000001234");
        ZnpImportRow child = child(2L, "0000001240", parent);

        when(importRowRepository.findUnprocessed())
                .thenReturn(List.of(parent, child));
        when(importRowRepository.findByParentRowIdIn(List.of(1L, 2L)))
                .thenReturn(List.of(child));

        service.clearBuffer();

        /*
         * Порядок проверок mockito и есть порядок обращений к базе:
         * saveAll → flush → deleteAll. Без flush Hibernate вправе
         * послать DELETE первым, и внешний ключ его отклонит.
         */
        org.mockito.InOrder order =
                org.mockito.Mockito.inOrder(importRowRepository);

        order.verify(importRowRepository).saveAll(List.of(child));
        order.verify(importRowRepository).flush();
        order.verify(importRowRepository).deleteAll(List.of(parent, child));
    }

    @Test
    @DisplayName("Без потомков лишний flush не делается")
    void skipsFlushWithoutChildren() {

        when(importRowRepository.findUnprocessed())
                .thenReturn(List.of(row(1L, "0000001234")));
        when(importRowRepository.findByParentRowIdIn(List.of(1L)))
                .thenReturn(List.of());

        service.clearBuffer();

        verify(importRowRepository, never()).saveAll(anyList());
        verify(importRowRepository, never()).flush();
    }
}
