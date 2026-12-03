package ru.company.production.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import ru.company.production.dto.OrderImportManualForm;
import ru.company.production.entity.OrderImportDestination;
import ru.company.production.entity.OrderImportRow;
import ru.company.production.entity.OrderImportStatus;
import ru.company.production.entity.ProductClassifier;
import ru.company.production.repository.OrderImportRowRepository;
import ru.company.production.repository.WarehouseSupplierRepository;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Ручная позиция в буфере ордерного импорта.
 *
 * <p>Ручной ввод обязан пройти тот же путь, что и позиция из файла:
 * сверку со справочником ячеек, выбор направления и проверку на повтор.
 * Отличие одно — накладной у ручной строки может не быть, и тогда
 * позиция идёт в блок «под вопросом», а не в общую очередь: приход без
 * сопроводительного документа проводит только диспетчер, и для комплектующих
 * такую строку БВК сверить с бумагой не сможет.
 *
 * <p>Повтор отсекается и здесь: задвоенный черновик прихода, уже
 * зарезервировавший серийные номера, задним числом не снимается, поэтому
 * ручная строка сверяется с буфером теми же признаками, что и строка
 * файла — наименование, номер и дата документа.
 */
@ExtendWith(MockitoExtension.class)
class OrderImportServiceManualEntryTest {

    @Mock
    private OrderImportRowRepository rowRepository;

    @Mock
    private WarehouseSupplierRepository supplierRepository;

    @Mock
    private CellReceivingService receivingService;

    @Mock
    private InputControlComponentService componentService;

    @Mock
    private OneCOrderImportParser parser;

    @Mock
    private OrderProductMatcher matcher;

    private OrderImportService service;

    @BeforeEach
    void setUp() {

        service = new OrderImportService(
                rowRepository,
                supplierRepository,
                receivingService,
                componentService,
                parser,
                matcher
        );
    }

    // === Вспомогательное ==============================================

    /** Строка, уже лежащая в буфере: те же номенклатура, документ, дата. */
    private static Object[] buffered(String product,
                                     String docNumber,
                                     LocalDate docDate) {

        return new Object[]{product, docNumber, docDate};
    }

    /** Заполненная форма диспетчера: труба от «Киберсталь» по накладной. */
    private static OrderImportManualForm form() {

        OrderImportManualForm form = new OrderImportManualForm();

        form.setDocumentTitle(
                "Поступление товаров и услуг 00000001157 от 26.06.2025 15:14:54"
        );
        form.setProductName("Труба 14х1,5-12Х18Н10Т ГОСТ 9941-81");
        form.setArticle("артикул1");
        form.setQuantity("192");
        form.setSupplier("Киберсталь");
        form.setDocNumber("2044");
        form.setDocDate("20.06.2025");
        form.setChangeNumber("3");

        return form;
    }

    /** Буфер пуст: повтора нет. */
    private void emptyBuffer() {

        when(rowRepository.findAllMatchFields())
                .thenReturn(List.<Object[]>of());
    }

    /** Справочник не назвал позицию ячейкой — она идёт в БВК. */
    private void matchedAsComponent() {

        when(matcher.matchCell(anyString()))
                .thenReturn(OrderProductMatcher.CellMatch.none("не найдено"));
    }

    /** Наименование опознано справочником как ячейка. */
    private void matchedAsCell(String product) {

        ProductClassifier classifier = new ProductClassifier();

        classifier.setId(7L);
        classifier.setName(product);

        when(matcher.matchCell(product)).thenReturn(
                new OrderProductMatcher.CellMatch(
                        classifier, "7 — " + product, product,
                        List.of(), null
                )
        );
    }

    /** Строка, которую сервис положил в буфер. */
    private OrderImportRow saved() {

        ArgumentCaptor<OrderImportRow> captor =
                ArgumentCaptor.forClass(OrderImportRow.class);

        verify(rowRepository).save(captor.capture());

        return captor.getValue();
    }

    // === Позиция легла в буфер ========================================

    @Test
    @DisplayName("Ручная строка ложится в буфер со всеми реквизитами, включая артикул")
    void savesManualRowWithArticle() {

        emptyBuffer();
        matchedAsComponent();

        service.addManualRow(form());

        OrderImportRow row = saved();

        assertEquals("Труба 14х1,5-12Х18Н10Т ГОСТ 9941-81",
                row.getProductName());
        assertEquals("артикул1", row.getArticle());
        assertEquals("Киберсталь", row.getSupplierName());
        assertEquals("2044", row.getDocNumber());
        assertEquals(LocalDate.of(2025, 6, 20), row.getDocDate());
        assertEquals("3", row.getChangeNumber());
        assertEquals(0, row.getQuantity().compareTo(new BigDecimal("192")));

        /*
         * Фраза документа сохраняется и у ручной строки: по ней позицию
         * ищут в 1С, когда номер накладной ни к чему не привязан.
         */
        assertTrue(row.getDocumentTitle().startsWith("Поступление"));
    }

    @Test
    @DisplayName("Количество с запятой читается числом — диспетчер печатает как в 1С")
    void readsCommaAsDecimalSeparator() {

        emptyBuffer();
        matchedAsComponent();

        OrderImportManualForm form = form();

        form.setQuantity("120,4");

        service.addManualRow(form);

        assertEquals(0, saved().getQuantity()
                .compareTo(new BigDecimal("120.4")));
    }

    @Test
    @DisplayName("Позиция, названная справочником ячейкой, направляется складу")
    void routesMatchedCellToWarehouse() {

        emptyBuffer();
        matchedAsCell("Ячейка ПВБ1");

        OrderImportManualForm form = form();

        form.setProductName("Ячейка ПВБ1");

        service.addManualRow(form);

        OrderImportRow row = saved();

        assertEquals(OrderImportDestination.CELL, row.getDestination());
        assertEquals(OrderImportStatus.PENDING, row.getStatus());
    }

    @Test
    @DisplayName("Строка без накладной идёт в блок «под вопросом», а не в общую очередь")
    void putsRowWithoutTransferNumberUnderQuestion() {

        emptyBuffer();
        matchedAsComponent();

        OrderImportManualForm form = form();

        form.setDocNumber(null);
        form.setDocDate(null);

        service.addManualRow(form);

        OrderImportRow row = saved();

        assertEquals(OrderImportStatus.QUESTIONABLE, row.getStatus());

        /*
         * Датой строки без накладной служит пустая дата — выдумывать её
         * из сегодняшнего дня нельзя: документ подпишут не тем числом,
         * по которому позиция есть у поставщика.
         */
        assertNull(row.getDocDate());
    }

    @Test
    @DisplayName("Ячейка без накладной остаётся в общей очереди: склад принимает по факту прихода")
    void keepsCellWithoutTransferNumberInQueue() {

        emptyBuffer();
        matchedAsCell("Ячейка ПВБ1");

        OrderImportManualForm form = form();

        form.setProductName("Ячейка ПВБ1");
        form.setDocNumber(null);
        form.setDocDate(null);

        service.addManualRow(form);

        OrderImportRow row = saved();

        assertEquals(OrderImportStatus.PENDING, row.getStatus());
        assertEquals(OrderImportDestination.CELL, row.getDestination());
    }

    // === Отказ ========================================================

    @Test
    @DisplayName("Пустое наименование — отказ: по нему строка сверяется со справочником")
    void refusesWithoutProductName() {

        OrderImportManualForm form = form();

        form.setProductName("   ");

        IllegalArgumentException exception = assertThrows(
                IllegalArgumentException.class,
                () -> service.addManualRow(form)
        );

        assertTrue(exception.getMessage().contains("аименование"),
                exception.getMessage());

        verify(rowRepository, never()).save(any());
    }

    @Test
    @DisplayName("Пустой поставщик — отказ: приход оформляют на конкретную фирму")
    void refusesWithoutSupplier() {

        OrderImportManualForm form = form();

        form.setSupplier(null);

        IllegalArgumentException exception = assertThrows(
                IllegalArgumentException.class,
                () -> service.addManualRow(form)
        );

        assertTrue(exception.getMessage().contains("Поставщик")
                        || exception.getMessage().contains("оставщик"),
                exception.getMessage());

        verify(rowRepository, never()).save(any());
    }

    @Test
    @DisplayName("Количество не названо или не больше нуля — отказ")
    void refusesWithoutPositiveQuantity() {

        for (String quantity : new String[]{null, "", "0", "-4", "abc"}) {

            OrderImportManualForm form = form();

            form.setQuantity(quantity);

            assertThrows(IllegalArgumentException.class,
                    () -> service.addManualRow(form),
                    "Количество «" + quantity + "» не годится");
        }

        verify(rowRepository, never()).save(any());
    }

    @Test
    @DisplayName("Дата в непривычном виде — отказ с указанием нужного формата")
    void refusesUnreadableDate() {

        OrderImportManualForm form = form();

        form.setDocDate("2025 год июнь 20");

        IllegalArgumentException exception = assertThrows(
                IllegalArgumentException.class,
                () -> service.addManualRow(form)
        );

        assertTrue(exception.getMessage().contains("дд.мм.гггг"),
                exception.getMessage());
    }

    @Test
    @DisplayName("Дата в ISO читается: диспетчер копирует её из других экранных форм")
    void readsIsoDate() {

        emptyBuffer();
        matchedAsComponent();

        OrderImportManualForm form = form();

        form.setDocDate("2025-06-20");

        service.addManualRow(form);

        assertEquals(LocalDate.of(2025, 6, 20), saved().getDocDate());
    }

    @Test
    @DisplayName("Такая позиция уже в буфере — отказ: второй черновик не снимается")
    void refusesPositionAlreadyBuffered() {

        when(rowRepository.findAllMatchFields()).thenReturn(List.<Object[]>of(
                buffered("Труба 14х1,5-12Х18Н10Т ГОСТ 9941-81", "2044",
                        LocalDate.of(2025, 6, 20))
        ));

        IllegalArgumentException exception = assertThrows(
                IllegalArgumentException.class,
                () -> service.addManualRow(form())
        );

        assertTrue(exception.getMessage().contains("уже в буфере"),
                exception.getMessage());

        verify(rowRepository, never()).save(any());
    }
}
