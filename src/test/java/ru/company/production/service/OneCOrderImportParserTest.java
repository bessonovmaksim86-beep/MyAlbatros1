package ru.company.production.service;

import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import ru.company.production.dto.OneCOrderRow;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Разбор выгрузки 1С «Поступление товаров и услуг» (УПП 1.3).
 *
 * <p>Тест построен блоками, потому что блоком является и сама выгрузка:
 * позицию печатают вертикально, и строка «Поступление товаров и услуг
 * 00000002262 от 01.11.2017 16:16:26» начинает следующую позицию, а не
 * описывает предыдущую. Ошибка в таком разборе в интерфейсе незаметна:
 * очередь показывает готовые строки, и диспетчер не увидит, что
 * поставщик уехал наименованием, а дата накладной — датой поступления.
 * Поэтому проверяются все роли блока сразу.
 *
 * <p>Второй смысл теста — блоки без товарной накладной. Приход из
 * переработки печатается без накладной, и разбор обязан отдать такую
 * позицию со всеми реквизитами и с признаком «документа нет»: годна ли
 * она в очередь, решает сервис по наименованию и контрагенту. Молча
 * отброшенный блок выглядел бы как обрезанная выгрузка, поэтому блок
 * проверяется и на сохранение, и на признак.
 */
class OneCOrderImportParserTest {

    /** Колонка, в которую 1С печатает строки блока. */
    private static final int TEXT_COLUMN = 1;

    /** Колонка количества — правее текста блока. */
    private static final int QUANTITY_COLUMN = 2;

    /** Заголовок блока поступления — как его печатает 1С. */
    private static final String ARRIVAL_HEADER =
            "Поступление товаров и услуг 00000002262 от 01.11.2017 16:16:26";

    private final OneCOrderImportParser parser = new OneCOrderImportParser();

    // === Вспомогательная сборка файла ==============================

    /** Пишет строку блока: только текст, без количества. */
    private void line(Sheet sheet, int[] cursor, String text) {

        Row row = sheet.createRow(cursor[0]++);
        row.createCell(TEXT_COLUMN).setCellValue(text);
    }

    /** Пишет строку блока вместе с количеством в колонке правее. */
    private void line(Sheet sheet, int[] cursor, String text, double quantity) {

        Row row = sheet.createRow(cursor[0]++);

        row.createCell(TEXT_COLUMN).setCellValue(text);
        row.createCell(QUANTITY_COLUMN).setCellValue(quantity);
    }

    /**
     * Пишет строку блока, где напечатанное значение — число.
     *
     * Так 1С печатает номер накладной без буквы («51») и так же
     * печатает даты: ячейка выглядит числом, и разбор обязан прочесть
     * её строкой блока, а не количеством.
     */
    private void numericLine(Sheet sheet,
                             int[] cursor,
                             double printed,
                             double quantity) {

        Row row = sheet.createRow(cursor[0]++);

        row.createCell(TEXT_COLUMN).setCellValue(printed);
        row.createCell(QUANTITY_COLUMN).setCellValue(quantity);
    }

    /**
     * Пишет блок позиции в точности тем порядком, каким его печатает
     * выгрузка: документ, наименование, поставщик, дата поступления,
     * договор, накладная, дата накладной.
     */
    private void arrivalBlock(Sheet sheet,
                              int[] cursor,
                              String header,
                              String product,
                              String supplier,
                              String arrivalDate,
                              String transferNumber,
                              String transferDate,
                              double quantity) {

        line(sheet, cursor, header);
        line(sheet, cursor, product, quantity);
        line(sheet, cursor, supplier);
        line(sheet, cursor, arrivalDate);
        line(sheet, cursor, "Основной договор");

        if (transferNumber != null) {
            line(sheet, cursor, transferNumber);
        }

        if (transferDate != null) {
            line(sheet, cursor, transferDate);
        }
    }

    private OneCOrderImportParser.ParsedOrderImport parse(Workbook workbook)
            throws IOException {

        ByteArrayOutputStream out = new ByteArrayOutputStream();

        workbook.write(out);

        return parser.parse(
                new ByteArrayInputStream(out.toByteArray())
        );
    }

    // === Блок выгрузки ==============================================

    @Test
    @DisplayName("Блок выгрузки читается позицией: все реквизиты по своим ролям")
    void readsBlockAsOnePosition() throws IOException {

        try (XSSFWorkbook workbook = new XSSFWorkbook()) {

            Sheet sheet = workbook.createSheet("приход");
            int[] cursor = {0};

            /* Строки шапки отчёта до первого блока — не позиция. */
            line(sheet, cursor, "Отчёт по поступлению за ноябрь");
            line(sheet, cursor, "");

            arrivalBlock(
                    sheet, cursor,
                    ARRIVAL_HEADER,
                    "Винт М4х12 А4",
                    "ТД \"Суперболт\"",
                    "01.11.2017 16:16:26",
                    "Т15167",
                    "30.10.2017 0:00:00",
                    -4.0
            );

            OneCOrderImportParser.ParsedOrderImport parsed = parse(workbook);

            assertEquals("приход", parsed.sheetName());
            assertEquals(1, parsed.rows().size());

            OneCOrderRow row = parsed.rows().get(0);

            assertEquals("Винт М4х12 А4", row.productName());
            assertEquals("ТД \"Суперболт\"", row.supplier());
            assertEquals("Т15167", row.docNumber());

            /*
             * Датой документа служит дата накладной, а не дата
             * поступления: документ-основание сверяют с бумажной
             * накладной поставщика.
             */
            assertEquals(LocalDate.of(2017, 10, 30), row.docDate());

            /* Выгрузка считает приход отрицательным — берём по модулю. */
            assertEquals(0, row.quantity().compareTo(new BigDecimal("4")));
            assertNull(row.changeNumber());
        }
    }

    @Test
    @DisplayName("Фраза строки-заголовка сохраняется целиком — она уходит в примечание")
    void keepsWholeHeaderLineAsDocumentTitle() throws IOException {

        try (XSSFWorkbook workbook = new XSSFWorkbook()) {

            Sheet sheet = workbook.createSheet("приход");
            int[] cursor = {0};

            arrivalBlock(
                    sheet, cursor,
                    ARRIVAL_HEADER,
                    "Гайка М4 А4",
                    "ТД \"Суперболт\"",
                    "01.11.2017 16:16:26",
                    "Т15167",
                    "01.11.2017 0:00:00",
                    -100.0
            );

            OneCOrderRow row = parse(workbook).rows().get(0);

            /*
             * Номер и дата выгруженного документа должны читаться из
             * примечания так же, как они напечатаны в 1С: по ним
             * позицию ищут, когда номер накладной уже ни к чему не
             * привязывается.
             */
            assertEquals(ARRIVAL_HEADER, row.documentTitle());
        }
    }

    @Test
    @DisplayName("Несколько блоков читаются несколькими позициями")
    void readsEveryBlockOfSheet() throws IOException {

        try (XSSFWorkbook workbook = new XSSFWorkbook()) {

            Sheet sheet = workbook.createSheet("приход");
            int[] cursor = {0};

            arrivalBlock(
                    sheet, cursor,
                    ARRIVAL_HEADER,
                    "Винт М4х12 А4",
                    "ТД \"Суперболт\"",
                    "01.11.2017 16:16:26",
                    "Т15167",
                    "01.11.2017 0:00:00",
                    -4.0
            );

            arrivalBlock(
                    sheet, cursor,
                    "Поступление товаров и услуг 00000002265 от 26.10.2026 17:01:27",
                    "Ячейка ПВБ1",
                    "ООО «Вектор»",
                    "26.10.2026 17:01:27",
                    "ТН № 15199",
                    "26.10.2026 0:00:00",
                    -2.0
            );

            OneCOrderImportParser.ParsedOrderImport parsed = parse(workbook);

            assertEquals(2, parsed.rows().size());
            assertEquals("Винт М4х12 А4", parsed.rows().get(0).productName());
            assertEquals("Ячейка ПВБ1", parsed.rows().get(1).productName());

            /* Знак «№» в номер не попадает: диспетчер сверяет глазами. */
            assertEquals("ТН 15199", parsed.rows().get(1).docNumber());
        }
    }

    // === Номер накладной, напечатанный числом ========================

    @Test
    @DisplayName("Номер накладной без буквы и числовой ячейкой читается номером, а не количеством")
    void readsNumericTransferNumberWithoutLetter() throws IOException {

        try (XSSFWorkbook workbook = new XSSFWorkbook()) {

            Sheet sheet = workbook.createSheet("приход");
            int[] cursor = {0};

            /*
             * Блок приходной выгрузки точь-в-точь как его печатает 1С:
             * количество стоит в каждой строке блока, а номер накладной
             * напечатан числом без буквы.
             */
            line(sheet, cursor,
                    "Поступление товаров и услуг 00000003569 "
                            + "от 21.02.2017 16:08:42",
                    -1.0);
            line(sheet, cursor, "Прокладка", -1.0);
            line(sheet, cursor, "ИВВА", -1.0);
            line(sheet, cursor, "21.02.2017 16:08:42", -1.0);
            line(sheet, cursor, "Основной договор", -1.0);
            numericLine(sheet, cursor, 51d, -1.0);
            line(sheet, cursor, "20.02.2017 0:00:00", -1.0);

            OneCOrderImportParser.ParsedOrderImport parsed = parse(workbook);

            /*
             * Раньше такой блок уходил в отброшенные: номер без буквы не
             * опознавался накладной, и диспетчер терял приход.
             */
            assertEquals(1, parsed.rows().size());

            OneCOrderRow row = parsed.rows().get(0);

            assertEquals("Прокладка", row.productName());
            assertEquals("ИВВА", row.supplier());
            assertEquals("51", row.docNumber());
            assertEquals(LocalDate.of(2017, 2, 20), row.docDate());

            /*
             * Количество — из колонки количества, а не из напечатанного
             * номера: «51» было бы в пятьдесят раз больше прихода.
             */
            assertEquals(0, row.quantity().compareTo(BigDecimal.ONE));
        }
    }

    @Test
    @DisplayName("Смешанные блоки читаются все: и с «Т15167», и с «51»")
    void readsBothLetterAndNumberTransferDocuments() throws IOException {

        try (XSSFWorkbook workbook = new XSSFWorkbook()) {

            Sheet sheet = workbook.createSheet("приход");
            int[] cursor = {0};

            line(sheet, cursor,
                    "Поступление товаров и услуг 00000003569 "
                            + "от 21.02.2017 16:08:42",
                    -1.0);
            line(sheet, cursor, "Прокладка", -1.0);
            line(sheet, cursor, "ИВВА", -1.0);
            line(sheet, cursor, "21.02.2017 16:08:42", -1.0);
            line(sheet, cursor, "Основной договор", -1.0);
            numericLine(sheet, cursor, 51d, -1.0);
            line(sheet, cursor, "20.02.2017 0:00:00", -1.0);

            arrivalBlock(
                    sheet, cursor,
                    ARRIVAL_HEADER,
                    "Винт М4х12 А4",
                    "ТД \"Суперболт\"",
                    "01.11.2017 16:16:26",
                    "Т15167",
                    "01.11.2017 0:00:00",
                    -4.0
            );

            OneCOrderImportParser.ParsedOrderImport parsed = parse(workbook);

            assertEquals(2, parsed.rows().size());
            assertEquals("51", parsed.rows().get(0).docNumber());
            assertEquals("Т15167", parsed.rows().get(1).docNumber());
        }
    }

    // === Блоки без товарной накладной ================================

    @Test
    @DisplayName("Блок без накладной разбирается и помечается приходом без документа")
    void readsBlockWithoutTransferDocumentAsUndocumented() throws IOException {

        try (XSSFWorkbook workbook = new XSSFWorkbook()) {

            Sheet sheet = workbook.createSheet("приход");
            int[] cursor = {0};

            arrivalBlock(
                    sheet, cursor,
                    ARRIVAL_HEADER,
                    "Винт М4х12 А4",
                    "ТД \"Суперболт\"",
                    "01.11.2017 16:16:26",
                    "Т15167",
                    "01.11.2017 0:00:00",
                    -4.0
            );

            /* Приход из переработки: накладной в блоке нет. */
            arrivalBlock(
                    sheet, cursor,
                    "Поступление товаров из переработки 00000000538 "
                            + "от 10.10.2017 9:00:00",
                    "Корпус УНКР.713341.035",
                    "Цех № 4",
                    "10.10.2017 9:00:00",
                    null,
                    null,
                    -2.0
            );

            OneCOrderImportParser.ParsedOrderImport parsed = parse(workbook);

            /*
             * Оба блока доходят до сервиса: приход из переработки —
             * законный приход ячейки, и отбрасывать его при разборе
             * значило бы лишить склад позиции. Годность для очереди
             * определяется наименованием и контрагентом, а их парсер
             * обязан сохранить.
             */
            assertEquals(2, parsed.rows().size());

            assertFalse(parsed.rows().get(0).noDocument());

            OneCOrderRow noDocument = parsed.rows().get(1);

            assertTrue(noDocument.noDocument());
            assertEquals("Корпус УНКР.713341.035", noDocument.productName());
            assertEquals("Цех № 4", noDocument.supplier());
            assertNull(noDocument.docNumber());
            assertEquals(0, noDocument.quantity()
                    .compareTo(new BigDecimal("2")));
        }
    }

    @Test
    @DisplayName("Блок переработки со строкой контрагента читается целиком")
    void readsPererabotkaBlockWithCounterparty() throws IOException {

        try (XSSFWorkbook workbook = new XSSFWorkbook()) {

            Sheet sheet = workbook.createSheet("приход");
            int[] cursor = {0};

            /*
             * Блок из выгрузки пользователя: приход из переработки,
             * наименование, контрагент, дата, договор — и три пустые
             * строки вместо накладной. Пустые строки не должны ни
             * сдвинуть роли, ни остаться наименованием.
             */
            line(sheet, cursor,
                    "Поступление товаров из переработки 00000000538 "
                            + "от 24.11.2017 14:38:49", -2.0);
            line(sheet, cursor, "Поплавок", -2.0);
            line(sheet, cursor, "Руспромтехнология", -2.0);
            line(sheet, cursor, "24.11.2017 14:38:49", -2.0);
            line(sheet, cursor, "договор 055/08-Т/02/08 от 09.01.08", -2.0);
            line(sheet, cursor, "", -2.0);
            line(sheet, cursor, "", -2.0);

            OneCOrderImportParser.ParsedOrderImport parsed = parse(workbook);

            assertEquals(1, parsed.rows().size());

            OneCOrderRow row = parsed.rows().get(0);

            assertEquals("Поплавок", row.productName());
            assertEquals("Руспромтехнология", row.supplier());
            assertTrue(row.noDocument());
            assertNull(row.docNumber());
            assertEquals(0, row.quantity().compareTo(new BigDecimal("2")));
        }
    }

    @Test
    @DisplayName("Наименование с буквами и цифрами не принимается за номер накладной")
    void doesNotMistakeProductNameForTransferNumber() throws IOException {

        try (XSSFWorkbook workbook = new XSSFWorkbook()) {

            Sheet sheet = workbook.createSheet("приход");
            int[] cursor = {0};

            arrivalBlock(
                    sheet, cursor,
                    ARRIVAL_HEADER,
                    "Труба 12Х18Н10Т 30в",
                    "ООО «Металлснаб»",
                    "01.11.2017 16:16:26",
                    "Т15167",
                    "01.11.2017 0:00:00",
                    -6.0
            );

            OneCOrderRow row = parse(workbook).rows().get(0);

            /*
             * «Т» в начале и цифры внутри обозначения — ещё не
             * накладная: иначе наименование пропало бы, а в номер
             * уехала его часть.
             */
            assertEquals("Труба 12Х18Н10Т 30в", row.productName());
            assertEquals("Т15167", row.docNumber());
            assertEquals("ООО «Металлснаб»", row.supplier());
        }
    }

    @Test
    @DisplayName("Лист без блоков не ломает разбор: берутся блоки другого листа")
    void prefersSheetWithBlocks() throws IOException {

        try (XSSFWorkbook workbook = new XSSFWorkbook()) {

            Sheet znp = workbook.createSheet("ЗНП");
            int[] cursor = {0};

            line(znp, cursor, "ЗаказНаПроизводство.Номер");
            line(znp, cursor, "0000001234");
            line(znp, cursor, "Заказ на производство 1234 от 15.10.2026");

            Sheet arrival = workbook.createSheet("приход");

            arrivalBlock(
                    arrival, new int[]{0},
                    ARRIVAL_HEADER,
                    "Винт М4х12 А4",
                    "ТД \"Суперболт\"",
                    "01.11.2017 16:16:26",
                    "Т15167",
                    "01.11.2017 0:00:00",
                    -4.0
            );

            OneCOrderImportParser.ParsedOrderImport parsed = parse(workbook);

            assertEquals("приход", parsed.sheetName());
            assertEquals(1, parsed.rows().size());
        }
    }

    @Test
    @DisplayName("Файл без единого блока поступления — отказ с внятной причиной")
    void rejectsFileWithoutArrivalBlocks() throws IOException {

        try (XSSFWorkbook workbook = new XSSFWorkbook()) {

            Sheet sheet = workbook.createSheet("ЗНП");
            int[] cursor = {0};

            line(sheet, cursor, "ЗаказНаПроизводство.Номер");
            line(sheet, cursor, "0000001234");

            IllegalArgumentException exception = assertThrows(
                    IllegalArgumentException.class,
                    () -> parse(workbook)
            );

            assertTrue(
                    exception.getMessage().contains("Поступление товаров"),
                    "Сообщение должно объяснять, как выглядит позиция: "
                            + exception.getMessage()
            );
        }
    }

    // === Номер изменения внутри наименования =========================

    @Test
    @DisplayName("«изм. 3» внутри наименования становится номером изменения")
    void readsChangeInsideProductName() throws IOException {

        try (XSSFWorkbook workbook = new XSSFWorkbook()) {

            Sheet sheet = workbook.createSheet("приход");

            arrivalBlock(
                    sheet, new int[]{0},
                    ARRIVAL_HEADER,
                    "Втулка УНКР.713341.035 изм. 3",
                    "ООО «Прогресс»",
                    "01.11.2017 16:16:26",
                    "Т15167",
                    "01.11.2017 0:00:00",
                    -1.0
            );

            OneCOrderRow row = parse(workbook).rows().get(0);

            assertEquals("Втулка УНКР.713341.035", row.productName());
            assertEquals("3", row.changeNumber());
        }
    }

    @Test
    @DisplayName("Слово «подсборка» в наименовании сохраняется признаком позиции")
    void keepsSubassemblyHint() throws IOException {

        try (XSSFWorkbook workbook = new XSSFWorkbook()) {

            Sheet sheet = workbook.createSheet("приход");

            arrivalBlock(
                    sheet, new int[]{0},
                    ARRIVAL_HEADER,
                    "Подсборка ЯК10 468347.009",
                    "Цех № 2",
                    "01.11.2017 16:16:26",
                    "Т15167",
                    "01.11.2017 0:00:00",
                    -3.0
            );

            OneCOrderRow row = parse(workbook).rows().get(0);

            assertTrue(row.subassemblyHint());
        }
    }
}
