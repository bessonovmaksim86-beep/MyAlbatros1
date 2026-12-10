package ru.company.production.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockMultipartFile;
import ru.company.production.dto.OneCOrderRow;
import ru.company.production.entity.OrderImportRow;
import ru.company.production.entity.OrderImportStatus;
import ru.company.production.entity.ProductClassifier;
import ru.company.production.repository.OrderImportRowRepository;
import ru.company.production.repository.WarehouseSupplierRepository;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Отсечение повторов при загрузке выгрузки «Поступление товаров и услуг».
 *
 * <p>Повтор обязан отсеяться на загрузке, а не в очереди: позиция,
 * проведённая вчера, уже оставила черновик прихода с зарезервированным
 * диапазоном серийных номеров, и второй черновик той же позиции удвоил бы
 * приход, а снять его задним числом нельзя, не оставив следа в реестре.
 * Поэтому сверяются строки буфера любого статуса, а не только
 * необработанные.
 *
 * <p>Второй смысл — состав признаков. Номенклатура, документ и дата:
 * один и тот же номер накладной поставщик приносит в разные дни, и
 * сверка без даты отбросила бы второй законный приход.
 */
@ExtendWith(MockitoExtension.class)
class OrderImportServiceImportTest {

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

    // === Вспомогательное =============================================

    /** Позиция приходной выгрузки: «Винт М4х12 А4», Т15167 от 01.11.2017. */
    private static OneCOrderRow arrival(String product,
                                        String transferNumber,
                                        LocalDate transferDate) {

        return new OneCOrderRow(
                130,
                "Поступление товаров и услуг 00000002262 "
                        + "от 01.11.2017 16:16:26",
                product,
                new BigDecimal("4"),
                "ТД \"Суперболт\"",
                transferNumber,
                transferDate,
                null
        );
    }

    /**
     * Строка, уже лежащая в буфере: те же номенклатура, документ и дата.
     *
     * Номер напечатан без буквы — так его хранит более ранняя загрузка,
     * и сверка обязана увидеть тот же документ.
     */
    private static Object[] buffered(String product,
                                     String docNumber,
                                     LocalDate docDate) {

        return new Object[]{product, docNumber, docDate};
    }

    private MockMultipartFile file() {

        return new MockMultipartFile(
                "file", "приход.xls",
                "application/vnd.ms-excel", new byte[]{1}
        );
    }

    private void parsed(OneCOrderRow... rows) {

        when(parser.parse(any())).thenReturn(
                new OneCOrderImportParser.ParsedOrderImport(
                        "приход", List.of(rows)
                )
        );
    }

    /**
     * Приход из переработки: накладной нет, контрагент напечатан.
     *
     * Такой блок печатается без товарной накладной всегда, и решение о
     * нём принимает сервис: склад позицию примет, БВК — нет.
     */
    private static OneCOrderRow undocumented(String product,
                                             String supplier) {

        return new OneCOrderRow(
                137,
                "Поступление товаров из переработки 00000000538 "
                        + "от 24.11.2017 14:38:49",
                product,
                // Артикула в таких выгрузках нет — строка печатается без него.
                null,
                new BigDecimal("2"),
                supplier,
                null,
                LocalDate.of(2017, 11, 24),
                null,
                true
        );
    }

    /** Наименование опознано справочником как ячейка или подсборка. */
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

    private void matchedAsComponent(String product) {

        when(matcher.matchCell(product))
                .thenReturn(OrderProductMatcher.CellMatch.none("не найдено"));
    }

    // === Повтор той же позиции ========================================

    @Test
    @DisplayName("Позиция, уже занесённая ранее, в очередь не ложится второй раз")
    void skipsPositionAlreadyBuffered() {

        parsed(arrival("Винт М4х12 А4", "Т15167",
                LocalDate.of(2017, 11, 1)));

        when(rowRepository.findAllMatchFields()).thenReturn(List.<Object[]>of(
                buffered("Винт М4х12 А4", "15167", LocalDate.of(2017, 11, 1))
        ));

        OrderImportService.ImportSummary summary =
                service.importFile(file(), null);

        assertEquals(0, summary.saved());
        assertEquals(1, summary.repeated());

        verify(rowRepository, never()).save(any());
    }

    @Test
    @DisplayName("Буква в номере не мешает повтору: «Т15167» и «15167» — один документ")
    void ignoresLetterOfTransferNumber() {

        parsed(arrival("Винт М4х12 А4", "Т15167",
                LocalDate.of(2017, 11, 1)));

        when(rowRepository.findAllMatchFields()).thenReturn(List.<Object[]>of(
                buffered("Винт М4х12 А4", "Т15167", LocalDate.of(2017, 11, 1))
        ));

        assertEquals(1, service.importFile(file(), null).repeated());
    }

    @Test
    @DisplayName("Та же позиция в другой день — новый приход, не повтор")
    void keepsSamePositionOfAnotherDate() {

        parsed(arrival("Винт М4х12 А4", "Т15167",
                LocalDate.of(2017, 11, 5)));

        when(rowRepository.findAllMatchFields()).thenReturn(List.<Object[]>of(
                buffered("Винт М4х12 А4", "15167", LocalDate.of(2017, 11, 1))
        ));
        when(matcher.matchCell(anyString()))
                .thenReturn(OrderProductMatcher.CellMatch.none("не найдено"));

        OrderImportService.ImportSummary summary =
                service.importFile(file(), null);

        assertEquals(1, summary.saved());
        assertEquals(0, summary.repeated());

        verify(rowRepository).save(any());
    }

    // === Повтор внутри одного файла ===================================

    @Test
    @DisplayName("Одна и та же позиция дважды в файле кладётся один раз")
    void skipsRepeatInsideOneFile() {

        parsed(
                arrival("Прокладка", "51", LocalDate.of(2017, 2, 20)),
                arrival("Прокладка", "51", LocalDate.of(2017, 2, 20))
        );

        when(rowRepository.findAllMatchFields()).thenReturn(List.<Object[]>of());
        when(matcher.matchCell(anyString()))
                .thenReturn(OrderProductMatcher.CellMatch.none("не найдено"));

        OrderImportService.ImportSummary summary =
                service.importFile(file(), null);

        assertEquals(1, summary.saved());
        assertEquals(1, summary.repeated());

        verify(rowRepository, times(1)).save(any());
    }

    // === Итог загрузки ================================================

    @Test
    @DisplayName("Итог загрузки называет отсечённые повторы — диспетчер видит причину")
    void namesRepeatedInSummary() {

        parsed(arrival("Винт М4х12 А4", "Т15167",
                LocalDate.of(2017, 11, 1)));

        when(rowRepository.findAllMatchFields()).thenReturn(List.<Object[]>of(
                buffered("Винт М4х12 А4", "15167", LocalDate.of(2017, 11, 1))
        ));

        String message = service.importFile(file(), null).message();

        assertTrue(message.contains("уже занесено"),
                "Итог обязан объяснять, почему очередь пуста: " + message);
    }

    // === Приход из переработки: блок без товарной накладной ==========

    @Test
    @DisplayName("Приход из переработки ячейки с контрагентом в буфер кладётся")
    void keepsUndocumentedCellWithCounterparty() {

        parsed(undocumented("Поплавок УНКР.713341.035", "Руспромтехнология"));

        when(rowRepository.findAllMatchFields()).thenReturn(List.<Object[]>of());
        matchedAsCell("Поплавок УНКР.713341.035");

        OrderImportService.ImportSummary summary =
                service.importFile(file(), null);

        assertEquals(1, summary.saved());
        assertEquals(1, summary.cells());
        assertEquals(1, summary.noDocCells());

        verify(rowRepository).save(any());
    }

    @Test
    @DisplayName("Приход из переработки комплектующей кладётся под вопросом")
    void keepsUndocumentedComponentAsQuestionable() {

        parsed(undocumented("Поплавок", "Руспромтехнология"));

        when(rowRepository.findAllMatchFields()).thenReturn(List.<Object[]>of());
        matchedAsComponent("Поплавок");

        OrderImportService.ImportSummary summary =
                service.importFile(file(), null);

        assertEquals(1, summary.saved());
        assertEquals(0, summary.components());
        assertEquals(1, summary.questionable());

        ArgumentCaptor<OrderImportRow> saved =
                ArgumentCaptor.forClass(OrderImportRow.class);

        verify(rowRepository).save(saved.capture());

        assertEquals(OrderImportStatus.QUESTIONABLE,
                saved.getValue().getStatus(),
                "Позиция без накладной не должна попадать в общую очередь");
    }

    @Test
    @DisplayName("Приход из переработки без строки контрагента не заносится даже для ячейки")
    void dropsUndocumentedBlockWithoutCounterparty() {

        /*
         * Блок, где после реквизитов идут пустые строки: контрагента в
         * нём нет, и приход не на кого оформлять даже на складе.
         */
        parsed(undocumented("Поплавок УНКР.713341.035", null));

        when(rowRepository.findAllMatchFields()).thenReturn(List.<Object[]>of());
        matchedAsCell("Поплавок УНКР.713341.035");

        OrderImportService.ImportSummary summary =
                service.importFile(file(), null);

        assertEquals(0, summary.saved());
        assertEquals(1, summary.noDocNoSupplier());

        verify(rowRepository, never()).save(any());
    }

    @Test
    @DisplayName("Итог разделяет блоки без накладной: занесённые ячейки и позиции под вопросом")
    void separatesUndocumentedBlocksByDestination() {

        parsed(
                undocumented("Поплавок УНКР.713341.035", "Руспромтехнология"),
                undocumented("Прокладка", "ИВВА")
        );

        when(rowRepository.findAllMatchFields()).thenReturn(List.<Object[]>of());
        matchedAsCell("Поплавок УНКР.713341.035");
        matchedAsComponent("Прокладка");

        String message = service.importFile(file(), null).message();

        assertTrue(message.contains("ячеек/подсборок 1 — занесено"),
                "Занесённые блоки без накладной называются отдельно: " + message);
        assertTrue(message.contains("под вопросом 1"),
                "Позиции под вопросом называются отдельно: " + message);
    }

    @Test
    @DisplayName("Приход без накладной не путается с позицией с накладной того же дня")
    void keysUndocumentedBlockByItself() {

        /*
         * У блока без накладной номера нет, и его ключ обязан
         * отличаться от ключа позиции с номером: иначе второй блок того
         * же наименования и той же даты ушёл бы в «повторы».
         */
        parsed(
                arrival("Поплавок", "Т15167", LocalDate.of(2017, 11, 24)),
                undocumented("Поплавок", "Руспромтехнология")
        );

        when(rowRepository.findAllMatchFields()).thenReturn(List.<Object[]>of());
        matchedAsComponent("Поплавок");

        OrderImportService.ImportSummary summary =
                service.importFile(file(), null);

        assertEquals(2, summary.saved());
        assertEquals(1, summary.components());
        assertEquals(1, summary.questionable());

        verify(rowRepository, times(2)).save(any());
    }

    // === Вставка из буфера обмена ==================================

    /*
     * Вставка — равноправный файлу путь, и проверка повторов обязана
     * работать в ней одинаково: позиция, принятая вчера файлом,
     * сегодня может быть вставлена из буфера, и второй черновик прихода
     * удвоил бы поступление.
     */

    /** Разбор вставки: те же строки, что даёт файл. */
    private void parsedFromPaste(OneCOrderRow... rows) {

        when(parser.parseText(anyString())).thenReturn(
                new OneCOrderImportParser.ParsedOrderImport(
                        "вставка из буфера обмена", List.of(rows)
                )
        );
    }

    @Test
    @DisplayName("Вставка подписывает партию названием отчёта 1С")
    void pasteSignsBatchWithReportTitle() {

        parsedFromPaste(arrival("Винт М4х12", "Т15167",
                LocalDate.of(2017, 11, 1)));

        when(rowRepository.findAllMatchFields())
                .thenReturn(List.<Object[]>of());
        matchedAsComponent("Винт М4х12");

        service.importText("текст из буфера", "приход");

        ArgumentCaptor<OrderImportRow> saved =
                ArgumentCaptor.forClass(OrderImportRow.class);

        verify(rowRepository).save(saved.capture());

        assertTrue(saved.getValue().getBatchKey().contains("приход"),
                "партия обязана называться отчётом, из которого её взяли");
        assertTrue(saved.getValue().getSourceFile().contains("приход"),
                "источник строки — буфер обмена и название отчёта");
    }

    @Test
    @DisplayName("Вставка не повторяет позицию, уже занесённую файлом")
    void pasteSkipsPositionBufferedByFile() {

        parsedFromPaste(arrival("Винт М4х12", "Т15167",
                LocalDate.of(2017, 11, 1)));

        when(rowRepository.findAllMatchFields()).thenReturn(List.<Object[]>of(
                buffered("Винт М4х12", "Т15167", LocalDate.of(2017, 11, 1))
        ));

        assertEquals(1, service.importText("текст", "приход").repeated());

        verify(rowRepository, never()).save(any());
    }

    @Test
    @DisplayName("Длинное название отчёта не ломает партию")
    void pasteKeepsBatchKeyWithinColumn() {

        parsedFromPaste(arrival("Винт М4х12", "Т15167",
                LocalDate.of(2017, 11, 1)));

        when(rowRepository.findAllMatchFields())
                .thenReturn(List.<Object[]>of());
        matchedAsComponent("Винт М4х12");

        service.importText("текст", "отчёт ".repeat(40));

        ArgumentCaptor<OrderImportRow> saved =
                ArgumentCaptor.forClass(OrderImportRow.class);

        verify(rowRepository).save(saved.capture());

        /*
         * Колонка партии ограничена 100 символами, а название отчёта
         * задаёт администратор формой: без обрезки вставка падала бы на
         * ошибке БД, и диспетчер видел бы пустой экран вместо очереди.
         */
        assertTrue(saved.getValue().getBatchKey().length() <= 100,
                "длина партии: " + saved.getValue().getBatchKey().length());
    }
}
