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
import java.nio.charset.Charset;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Разбор выгрузки 1С «Поступление товаров и услуг» (УПП 1.3).
 *
 * <p>Главное, что проверяет тест: один документ — НЕ одна позиция.
 * Заголовок «Поступление товаров и услуг … от …» открывает документ,
 * а внутри него печатается столько позиций, сколько напечатано
 * наименований, и у каждой позиции своё количество стоит в строке её
 * наименования. Строка заголовка несёт сумму по документу: взять её за
 * количество значило бы удвоить приход — именно так и происходило на
 * выгрузке, где документ на -312,400 сложился из позиций по -192,000 и
 * по -120,400.
 *
 * <p>Второе: артикул — отдельная строка позиции, у которой колонка
 * количества пуста. Порядок его относительно наименования в выгрузке не
 * фиксирован (в образце первая позиция печатает артикул над
 * наименованием, вторая — под ним), поэтому роль обязана читаться из
 * содержимого строки, а не из её места в блоке.
 *
 * <p>Третье: выгрузка приходит и книгой Excel, и текстом с табуляцией
 * при том же расширении «.xls» — образец exa.xls именно текстовый. Оба
 * носителя обязаны разбираться в одни и те же позиции.
 *
 * <p>Ошибка в таком разборе в интерфейсе незаметна: очередь показывает
 * готовые строки, и диспетчер не увидит, что количество уехало суммой,
 * а артикул стал наименованием. Поэтому проверяются все роли позиции
 * сразу.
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

    /**
     * Пишет строку блока вместе с количеством в колонке правее.
     *
     * Так 1С печатает ВСЕ строки позиции: и наименование, и поставщика,
     * и даты, и номер накладной — у каждой строки напечатанное
     * количество позиции стоит справа. Пустое количество остаётся
     * только у артикула, и именно по нему артикул и опознаётся.
     */
    private void line(Sheet sheet, int[] cursor, String text, double quantity) {

        Row row = sheet.createRow(cursor[0]++);

        row.createCell(TEXT_COLUMN).setCellValue(text);
        row.createCell(QUANTITY_COLUMN).setCellValue(quantity);
    }

    /** Пишет строку позиции без количества — так печатается артикул. */
    private void articleLine(Sheet sheet, int[] cursor, String text) {

        Row row = sheet.createRow(cursor[0]++);

        row.createCell(TEXT_COLUMN).setCellValue(text);
        row.createCell(QUANTITY_COLUMN).setBlank();
    }

    /** Строка заголовка документа: текст и сумма по документу. */
    private void header(Sheet sheet, int[] cursor, String text, double total) {
        line(sheet, cursor, text, total);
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
     * Пишет одну позицию блока тем порядком, каким её печатает
     * выгрузка: наименование с количеством, поставщик, дата
     * поступления, договор, накладная, дата накладной.
     */
    private void position(Sheet sheet,
                          int[] cursor,
                          String product,
                          String supplier,
                          String arrivalDate,
                          String transferNumber,
                          String transferDate,
                          double quantity) {

        line(sheet, cursor, product, quantity);
        line(sheet, cursor, supplier, quantity);
        line(sheet, cursor, arrivalDate, quantity);
        line(sheet, cursor, "Основной договор", quantity);

        if (transferNumber != null) {
            line(sheet, cursor, transferNumber, quantity);
        }

        if (transferDate != null) {
            line(sheet, cursor, transferDate, quantity);
        }
    }

    /**
     * Пишет документ с одной позицией — общий случай приходной
     * выгрузки прошлых лет.
     */
    private void arrivalBlock(Sheet sheet,
                              int[] cursor,
                              String headerLine,
                              String product,
                              String supplier,
                              String arrivalDate,
                              String transferNumber,
                              String transferDate,
                              double quantity) {

        header(sheet, cursor, headerLine, quantity);
        position(sheet, cursor, product, supplier, arrivalDate,
                transferNumber, transferDate, quantity);
    }

    private OneCOrderImportParser.ParsedOrderImport parse(Workbook workbook)
            throws IOException {

        ByteArrayOutputStream out = new ByteArrayOutputStream();

        workbook.write(out);

        return parser.parse(
                new ByteArrayInputStream(out.toByteArray())
        );
    }

    /**
     * Разбирает текстовую выгрузку: строки через табуляцию, кодировка
     * Windows-1251 — так 1С выкладывает табличный документ, оставив
     * подсказанное имя «.xls».
     */
    private OneCOrderImportParser.ParsedOrderImport parseText(String text) {

        byte[] bytes = text.getBytes(
                Charset.forName("windows-1251")
        );

        return parser.parse(new ByteArrayInputStream(bytes));
    }

    /** Строка текстовой выгрузки: напечатанный текст и количество. */
    private static String tab(String text, String quantity) {
        return text + "\t" + quantity;
    }

    /** Строка текстовой выгрузки без количества — так печатан артикул. */
    private static String tab(String text) {
        return text + "\t";
    }

    // === Один документ — несколько позиций ==========================

    @Test
    @DisplayName("Документ с двумя позициями читается двумя строками очереди")
    void readsDocumentWithSeveralPositions() throws IOException {

        try (XSSFWorkbook workbook = new XSSFWorkbook()) {

            Sheet sheet = workbook.createSheet("приход");
            int[] cursor = {0};

            /*
             * Документ образца: сумма -312,4 сложена из позиций
             * -192,0 и -120,4. Разбор обязан отдать обе позиции с их
             * количествами, а не одну строку на 312.
             */
            header(sheet, cursor,
                    "Поступление товаров и услуг 00000001157 "
                            + "от 26.06.2025 15:14:54",
                    -312.4);

            articleLine(sheet, cursor, "артикул1");
            position(sheet, cursor,
                    "Труба 14х1,5-12Х18Н10Т ГОСТ 9941-81",
                    "Киберсталь",
                    "26.06.2025 15:14:54",
                    "2044",
                    "20.06.2025 0:00:00",
                    -192.0);

            position(sheet, cursor,
                    "Труба 20х2-12Х18Н10Т",
                    "Киберсталь",
                    "26.06.2025 15:14:54",
                    "2044",
                    "20.06.2025 0:00:00",
                    -120.4);

            List<OneCOrderRow> rows = parse(workbook).rows();

            assertEquals(2, rows.size());

            OneCOrderRow first = rows.get(0);
            OneCOrderRow second = rows.get(1);

            assertEquals("Труба 14х1,5-12Х18Н10Т ГОСТ 9941-81",
                    first.productName());
            assertEquals("Труба 20х2-12Х18Н10Т", second.productName());

            /*
             * Количество каждой позиции — из её строки наименования.
             * Сумма документа (-312,4) в позицию не берётся ни у
             * первой, ни у второй позиции.
             */
            assertEquals(0, first.quantity()
                    .compareTo(new BigDecimal("192")));
            assertEquals(0, second.quantity()
                    .compareTo(new BigDecimal("120.4")));

            /* Реквизиты документа повторяются в обеих позициях. */
            assertEquals("Киберсталь", first.supplier());
            assertEquals("Киберсталь", second.supplier());
            assertEquals("2044", first.docNumber());
            assertEquals("2044", second.docNumber());
            assertEquals(LocalDate.of(2025, 6, 20), first.docDate());
            assertEquals(LocalDate.of(2025, 6, 20), second.docDate());

            /* Фраза документа сохраняется у обеих позиций. */
            assertTrue(first.documentTitle().startsWith("Поступление"));
            assertEquals(first.documentTitle(), second.documentTitle());
        }
    }

    @Test
    @DisplayName("Количество позиции берётся из строки наименования, а не из строки документа")
    void takesQuantityFromNameLineNotFromDocumentLine() throws IOException {

        try (XSSFWorkbook workbook = new XSSFWorkbook()) {

            Sheet sheet = workbook.createSheet("приход");
            int[] cursor = {0};

            /*
             * Строка документа намеренно содержит число, не равное
             * количеству позиции: это сумма по документу. Если парсер
             * возьмёт её, приход вырастет вдвое.
             */
            header(sheet, cursor,
                    "Поступление товаров и услуг 00000001157 "
                            + "от 26.06.2025 15:14:54",
                    -312.4);
            line(sheet, cursor, "Труба 14х1,5-12Х18Н10Т", -192.0);
            line(sheet, cursor, "Киберсталь", -192.0);
            line(sheet, cursor, "26.06.2025 15:14:54", -192.0);
            line(sheet, cursor, "Договор №114", -192.0);
            numericLine(sheet, cursor, 2044d, -192.0);
            line(sheet, cursor, "20.06.2025 0:00:00", -192.0);

            OneCOrderRow row = parse(workbook).rows().get(0);

            assertEquals(0, row.quantity()
                    .compareTo(new BigDecimal("192")));
        }
    }

    // === Артикул ====================================================

    @Test
    @DisplayName("Строка позиции без количества читается артикулом")
    void readsArticleLineWithoutQuantity() throws IOException {

        try (XSSFWorkbook workbook = new XSSFWorkbook()) {

            Sheet sheet = workbook.createSheet("приход");
            int[] cursor = {0};

            header(sheet, cursor, ARRIVAL_HEADER, -4.0);
            articleLine(sheet, cursor, "УНКР.305446.009");
            position(sheet, cursor,
                    "Корпус",
                    "ТД \"Суперболт\"",
                    "01.11.2017 16:16:26",
                    "Т15167",
                    "01.11.2017 0:00:00",
                    -4.0);

            OneCOrderRow row = parse(workbook).rows().get(0);

            assertEquals("УНКР.305446.009", row.article());

            /*
             * Артикул не должен занять роль наименования: наименование
             * ищется по справочнику ячеек, и артикул сверялся бы с ним
             * впустую.
             */
            assertEquals("Корпус", row.productName());
            assertEquals("ТД \"Суперболт\"", row.supplier());
        }
    }

    @Test
    @DisplayName("Артикул печатается и над наименованием, и под ним — роль от порядка не зависит")
    void readsArticleBeforeOrAfterProductName() throws IOException {

        try (XSSFWorkbook workbook = new XSSFWorkbook()) {

            Sheet sheet = workbook.createSheet("приход");
            int[] cursor = {0};

            /*
             * Точно как в образце: у первой позиции артикул напечатан
             * над наименованием, у второй — под ним.
             */
            header(sheet, cursor,
                    "Поступление товаров и услуг 00000001157 "
                            + "от 26.06.2025 15:14:54",
                    -312.4);

            articleLine(sheet, cursor, "артикул1");
            position(sheet, cursor,
                    "Труба 14х1,5-12Х18Н10Т",
                    "Киберсталь",
                    "26.06.2025 15:14:54",
                    "2044",
                    "20.06.2025 0:00:00",
                    -192.0);

            position(sheet, cursor,
                    "Труба 20х2-12Х18Н10Т",
                    "Киберсталь",
                    "26.06.2025 15:14:54",
                    "2044",
                    "20.06.2025 0:00:00",
                    -120.4);
            articleLine(sheet, cursor, "артикул2");

            List<OneCOrderRow> rows = parse(workbook).rows();

            assertEquals(2, rows.size());
            assertEquals("артикул1", rows.get(0).article());
            assertEquals("артикул2", rows.get(1).article());

            /*
             * Артикул, пришедший после наименования, не должен был
             * открыть третью позицию и не должен был стать поставщиком:
             * поставщик у позиции ровно один.
             */
            assertEquals("Труба 20х2-12Х18Н10Т", rows.get(1).productName());
            assertEquals("Киберсталь", rows.get(1).supplier());
        }
    }

    @Test
    @DisplayName("Выгрузка без артикула читается позицией с пустым артикулом")
    void readsPositionWithoutArticle() throws IOException {

        try (XSSFWorkbook workbook = new XSSFWorkbook()) {

            Sheet sheet = workbook.createSheet("приход");
            int[] cursor = {0};

            /* Так печатают выгрузки старых лет: артикула в блоке нет. */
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

            OneCOrderRow row = parse(workbook).rows().get(0);

            assertNull(row.article());
            assertEquals("Винт М4х12 А4", row.productName());
            assertEquals("ТД \"Суперболт\"", row.supplier());
        }
    }

    // === Текстовая выгрузка =========================================

    @Test
    @DisplayName("Текстовая выгрузка с табуляцией читается теми же позициями, что и книга")
    void readsTabSeparatedTextExport() {

        /*
         * Точь-в-точь образец exa.xls: расширение «.xls», а содержимое
         * — текст в Windows-1251 с табами и CRLF. 1С так выкладывает
         * табличный документ, предложив оператору прежнее имя файла.
         */
        String export = String.join("\r\n",
                tab("Поступление товаров и услуг 00000001157 "
                        + "от 26.06.2025 15:14:54", "-312,400"),
                tab("артикул1"),
                tab("Труба 14х1,5-12Х18Н10Т ГОСТ 9941-81", "-192,000"),
                tab("Киберсталь", "-192,000"),
                tab("26.06.2025 15:14:54", "-192,000"),
                tab("Договор №114", "-192,000"),
                tab("2044", "-192,000"),
                tab("20.06.2025 0:00:00", "-192,000"),
                tab("Труба 20х2-12Х18Н10Т", "-120,400"),
                tab("артикул2"),
                tab("Киберсталь", "-120,400"),
                tab("26.06.2025 15:14:54", "-120,400"),
                tab("Договор №114", "-120,400"),
                tab("2044", "-120,400"),
                tab("20.06.2025 0:00:00", "-120,400")
        );

        List<OneCOrderRow> rows = parseText(export).rows();

        assertEquals(2, rows.size());

        OneCOrderRow first = rows.get(0);
        OneCOrderRow second = rows.get(1);

        assertEquals("артикул1", first.article());
        assertEquals("Труба 14х1,5-12Х18Н10Т ГОСТ 9941-81",
                first.productName());
        assertEquals(0, first.quantity()
                .compareTo(new BigDecimal("192")));

        assertEquals("артикул2", second.article());
        assertEquals("Труба 20х2-12Х18Н10Т", second.productName());
        assertEquals(0, second.quantity()
                .compareTo(new BigDecimal("120.4")));

        /*
         * Номер накладной, напечатанный числом, читается номером, а не
         * количеством: «2044» стало бы количеством позиции, и приход
         * вырос бы в десять раз.
         */
        assertEquals("2044", first.docNumber());
        assertEquals("2044", second.docNumber());
        assertEquals(LocalDate.of(2025, 6, 20), first.docDate());
        assertEquals("Киберсталь", first.supplier());
        assertFalse(first.noDocument());
    }

    @Test
    @DisplayName("Текстовая выгрузка в UTF-8 читается так же, как в Windows-1251")
    void readsUtf8TextExport() {

        String export = String.join("\n",
                tab(ARRIVAL_HEADER, "-4,000"),
                tab("Винт М4х12 А4", "-4,000"),
                tab("ТД \"Суперболт\"", "-4,000"),
                tab("01.11.2017 16:16:26", "-4,000"),
                tab("Основной договор", "-4,000"),
                tab("Т15167", "-4,000"),
                tab("01.11.2017 0:00:00", "-4,000")
        );

        List<OneCOrderRow> rows = parser.parse(
                new ByteArrayInputStream(
                        export.getBytes(java.nio.charset.StandardCharsets.UTF_8)
                )
        ).rows();

        assertEquals(1, rows.size());
        assertEquals("Винт М4х12 А4", rows.get(0).productName());
        assertEquals("ТД \"Суперболт\"", rows.get(0).supplier());
    }

    // === Номера, похожие на число ===================================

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
            header(sheet, cursor,
                    "Поступление товаров и услуг 00000003569 "
                            + "от 21.02.2017 16:08:42", -1.0);
            line(sheet, cursor, "Прокладка", -1.0);
            line(sheet, cursor, "ИВВА", -1.0);
            line(sheet, cursor, "21.02.2017 16:08:42", -1.0);
            line(sheet, cursor, "Основной договор", -1.0);
            numericLine(sheet, cursor, 51d, -1.0);
            line(sheet, cursor, "20.02.2017 0:00:00", -1.0);

            List<OneCOrderRow> rows = parse(workbook).rows();

            /*
             * Раньше такой блок уходил в отброшенные: номер без буквы не
             * опознавался накладной, и диспетчер терял приход.
             */
            assertEquals(1, rows.size());

            OneCOrderRow row = rows.get(0);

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

            header(sheet, cursor,
                    "Поступление товаров и услуг 00000003569 "
                            + "от 21.02.2017 16:08:42", -1.0);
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

            List<OneCOrderRow> rows = parse(workbook).rows();

            assertEquals(2, rows.size());
            assertEquals("51", rows.get(0).docNumber());
            assertEquals("Т15167", rows.get(1).docNumber());
        }
    }

    // === Фраза документа ============================================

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
    @DisplayName("Номер строки ведёт к наименованию позиции, а не к её артикулу")
    void lineNoPointsAtProductNameLine() throws IOException {

        try (XSSFWorkbook workbook = new XSSFWorkbook()) {

            Sheet sheet = workbook.createSheet("приход");
            int[] cursor = {0};

            /* Строки шапки отчёта до первого документа — не позиция. */
            line(sheet, cursor, "Отчёт по поступлению за ноябрь", 0.0);
            line(sheet, cursor, "", 0.0);

            header(sheet, cursor, ARRIVAL_HEADER, -4.0);
            articleLine(sheet, cursor, "артикул1");
            position(sheet, cursor,
                    "Винт М4х12 А4",
                    "ТД \"Суперболт\"",
                    "01.11.2017 16:16:26",
                    "Т15167",
                    "01.11.2017 0:00:00",
                    -4.0);

            OneCOrderRow row = parse(workbook).rows().get(0);

            /*
             * Диспетчер ищет позицию в файле по наименованию, и номер
             * строки обязан вести к ней: заголовок на строке 3, артикул
             * на 4, наименование на 5.
             */
            assertEquals(5, row.lineNo());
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

            List<OneCOrderRow> rows = parse(workbook).rows();

            /*
             * Оба блока доходят до сервиса: приход из переработки —
             * законный приход ячейки, и отбрасывать его при разборе
             * значило бы лишить склад позиции. Годность для очереди
             * определяется наименованием и контрагентом, а их парсер
             * обязан сохранить.
             */
            assertEquals(2, rows.size());

            assertFalse(rows.get(0).noDocument());

            OneCOrderRow noDocument = rows.get(1);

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
             * наименование, контрагент, дата, договор — и две пустые
             * строки вместо накладной. Пустые строки не должны ни
             * сдвинуть роли, ни остаться наименованием.
             */
            header(sheet, cursor,
                    "Поступление товаров из переработки 00000000538 "
                            + "от 24.11.2017 14:38:49", -2.0);
            line(sheet, cursor, "Поплавок", -2.0);
            line(sheet, cursor, "Руспромтехнология", -2.0);
            line(sheet, cursor, "24.11.2017 14:38:49", -2.0);
            line(sheet, cursor, "договор 055/08-Т/02/08 от 09.01.08", -2.0);
            line(sheet, cursor, "", -2.0);
            line(sheet, cursor, "", -2.0);

            List<OneCOrderRow> rows = parse(workbook).rows();

            assertEquals(1, rows.size());

            OneCOrderRow row = rows.get(0);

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

    // === Лист и файл ================================================

    @Test
    @DisplayName("Лист без блоков не ломает разбор: берутся блоки другого листа")
    void prefersSheetWithBlocks() throws IOException {

        try (XSSFWorkbook workbook = new XSSFWorkbook()) {

            Sheet znp = workbook.createSheet("ЗНП");
            int[] cursor = {0};

            line(znp, cursor, "ЗаказНаПроизводство.Номер", 0.0);
            line(znp, cursor, "0000001234", 0.0);
            line(znp, cursor, "Заказ на производство 1234 от 15.10.2026", 0.0);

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

            line(sheet, cursor, "ЗаказНаПроизводство.Номер", 0.0);
            line(sheet, cursor, "0000001234", 0.0);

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

    // === Реквизиты позиции ==========================================

    @Test
    @DisplayName("«изм. 3» внутри наименования становится номером изменения")
    void readsChangeInsideProductName() throws IOException {

        try (XSSFWorkbook workbook = new XSSFWorkbook()) {

            Sheet sheet = workbook.createSheet("приход");
            int[] cursor = {0};

            header(sheet, cursor, ARRIVAL_HEADER, -1.0);
            articleLine(sheet, cursor, "УНКР.713341.035");
            position(sheet, cursor,
                    "Втулка УНКР.713341.035 изм. 3",
                    "ООО «Прогресс»",
                    "01.11.2017 16:16:26",
                    "Т15167",
                    "01.11.2017 0:00:00",
                    -1.0);

            OneCOrderRow row = parse(workbook).rows().get(0);

            assertEquals("Втулка УНКР.713341.035", row.productName());
            assertEquals("3", row.changeNumber());

            /*
             * Номер изменения и артикул — разные реквизиты: артикул
             * печатается отдельной строкой, изменение стоит внутри
             * наименования, и подменять их нельзя.
             */
            assertEquals("УНКР.713341.035", row.article());
        }
    }

    @Test
    @DisplayName("Слово «подсборка» в наименовании сохраняется признаком позиции")
    void keepsSubassemblyHint() throws IOException {

        try (XSSFWorkbook workbook = new XSSFWorkbook()) {

            Sheet sheet = workbook.createSheet("приход");
            int[] cursor = {0};

            arrivalBlock(
                    sheet, cursor,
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

    @Test
    @DisplayName("Дробное количество позиции читается дробным, а не округляется парсером")
    void keepsFractionalQuantity() throws IOException {

        try (XSSFWorkbook workbook = new XSSFWorkbook()) {

            Sheet sheet = workbook.createSheet("приход");
            int[] cursor = {0};

            /* Труба мерная: количество позиции — не целое. */
            arrivalBlock(
                    sheet, cursor,
                    ARRIVAL_HEADER,
                    "Труба 20х2-12Х18Н10Т",
                    "Киберсталь",
                    "26.06.2025 15:14:54",
                    "Т15167",
                    "20.06.2025 0:00:00",
                    -120.4
            );

            OneCOrderRow row = parse(workbook).rows().get(0);

            /*
             * Округление — дело сервиса (ячейку нельзя принять
             * половиной), а парсер обязан сохранить то, что напечатано:
             * метраж трубы округлять не к чему.
             */
            assertEquals(0, row.quantity()
                    .compareTo(new BigDecimal("120.4")));
        }
    }
}
