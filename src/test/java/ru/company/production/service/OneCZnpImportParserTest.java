package ru.company.production.service;

import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import ru.company.production.dto.OneCZnpImportRow;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Разбор выгрузки 1С «Заказы на производство» (отчёт УПП 1.3).
 *
 * <p>Смысл теста в форме блоков: заказ в выгрузке — не строка, а блок
 * из нескольких строк в колонке номеров. Ошибка разбора в интерфейсе
 * незаметна: очередь показывает строки, и диспетчер не увидит, что
 * потерялся родитель или что спецификация уехала в количество. Поэтому
 * проверяются все поля связи сразу — номер, родитель, изделие,
 * характеристика и количество.
 *
 * <p>Второй смысл — поиск колонок. В реальной выгрузке номера стоят в
 * колонке H, количество в колонке C, а заголовок пишется как
 * «ЗаказНаПроизводство.Номер». Тест держит именно этот расклад:
 * привязка к заголовку — единственное, что разбирает файлы, где
 * состав колонок меняют.
 */
class OneCZnpImportParserTest {

    /** Колонка с номером заказа — как в выгрузке на скриншоте. */
    private static final int NUMBER_COLUMN = 7;

    /** Колонка количества — левее блока с номерами. */
    private static final int QUANTITY_COLUMN = 2;

    /** Заголовок колонки номеров, как его печатает 1С. */
    private static final String NUMBER_HEADER = "ЗаказНаПроизводство.Номер";

    private final OneCZnpImportParser parser = new OneCZnpImportParser();

    // === Вспомогательная сборка файла ==============================

    /**
     * Пишет блок заказа: номер со следующей по порядку строкой
     * родителя, изделием, характеристикой и дописанием.
     *
     * @param cursor курсор строк листа (передвигается на размер блока)
     * @param pointer вторая строка блока — «Заказ на производство … от …»
     * @param product третья строка — спецификация или изделие
     * @param change четвёртая строка — характеристика («Изм.7»)
     * @param extra пятая строка — дописано либо «Нет»
     * @param quantity количество из колонки C
     */
    private void block(Sheet sheet,
                       int[] cursor,
                       String number,
                       String pointer,
                       String product,
                       String change,
                       String extra,
                       String quantity) {

        Row first = sheet.createRow(cursor[0]++);
        first.createCell(NUMBER_COLUMN).setCellValue(number);
        first.createCell(QUANTITY_COLUMN).setCellValue(quantity);

        Row second = sheet.createRow(cursor[0]++);
        second.createCell(NUMBER_COLUMN).setCellValue(pointer);

        Row third = sheet.createRow(cursor[0]++);
        third.createCell(NUMBER_COLUMN).setCellValue(product);

        Row fourth = sheet.createRow(cursor[0]++);
        fourth.createCell(NUMBER_COLUMN).setCellValue(change);

        Row fifth = sheet.createRow(cursor[0]++);
        fifth.createCell(NUMBER_COLUMN).setCellValue(extra);
    }

    /** Строка шапки отчёта: заголовки колонок на своих местах. */
    private void header(Sheet sheet) {
        Row row = sheet.createRow(0);
        row.createCell(NUMBER_COLUMN).setCellValue(NUMBER_HEADER);
        row.createCell(QUANTITY_COLUMN).setCellValue("Количество");
    }

    private byte[] workbook(Consumer<XSSFWorkbook> fill) throws IOException {
        try (XSSFWorkbook book = new XSSFWorkbook();
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {

            fill.accept(book);
            book.write(out);
            return out.toByteArray();
        }
    }

    /** Разбирает одностраничную выгрузку с одним блоком. */
    private List<OneCZnpImportRow> single(String number,
                                          String pointer,
                                          String product,
                                          String change,
                                          String extra,
                                          String quantity) throws IOException {

        byte[] bytes = workbook(book -> {
            Sheet sheet = book.createSheet("Заказы на производство");
            header(sheet);
            block(sheet, new int[]{1},
                    number, pointer, product, change, extra, quantity);
        });

        return parser.parse(new ByteArrayInputStream(bytes)).rows();
    }

    // === Проверки ==================================================

    @Test
    @DisplayName("блок выгрузки читается как один заказ")
    void readsBlockAsSingleRow() throws IOException {

        List<OneCZnpImportRow> rows = single(
                "0000007989",
                "",
                "Блок комбинированный БУЭП-2 468369.012-01-КС",
                "Изм.7",
                "Нет",
                "1");

        assertEquals(1, rows.size());

        OneCZnpImportRow row = rows.get(0);
        assertEquals("0000007989", row.orderNumber());
        assertNull(row.parentNumber(), "пустая строка родителя — заказ верхнего уровня");
        assertEquals("Блок комбинированный БУЭП-2 468369.012-01-КС",
                row.productLabel());
        assertEquals("Изм.7", row.changeLabel());
        assertEquals(0, new BigDecimal("1").compareTo(row.quantity()));
    }

    @Test
    @DisplayName("«Нет» в дополнительном описании — не значение")
    void ignoresAbsenceMarker() throws IOException {

        List<OneCZnpImportRow> rows = single(
                "0000007989", "", "Датчик 121200022", "Изм.7", "Нет", "1");

        assertNull(rows.get(0).extraLabel(),
                "1С печатает «Нет» там, где дописания нет");
    }

    @Test
    @DisplayName("дописанное описание сохраняется")
    void keepsRealExtraDescription() throws IOException {

        List<OneCZnpImportRow> rows = single(
                "0000007989", "", "Датчик 121200022", "Изм.7",
                "по требованию заказчика", "1");

        assertEquals("по требованию заказчика", rows.get(0).extraLabel());
    }

    @Test
    @DisplayName("родитель берётся из строки «Заказ на производство … от …»")
    void readsParentChain() throws IOException {

        byte[] bytes = workbook(book -> {
            Sheet sheet = book.createSheet("отчёт");
            header(sheet);

            int[] cursor = {1};
            block(sheet, cursor,
                    "0000007989", "", "Блок комбинированный", "Изм.7", "Нет", "1");
            block(sheet, cursor,
                    "0000007990",
                    "Заказ на производство 0000007989 от 12.10.2026 12:49:34",
                    "Подсборка ЯК10 468347.009", "(-7;-8;-pos.45)Лит.2", "Нет", "1");
            block(sheet, cursor,
                    "0000007992",
                    "Заказ на производство 0000007990 от 12.10.2026 12:49:34",
                    "Кабель 468347.009-01", "Нет", "Нет", "1");
        });

        List<OneCZnpImportRow> rows =
                parser.parse(new ByteArrayInputStream(bytes)).rows();

        assertEquals(3, rows.size());

        // Цепочка подчинённости: 7992 входит в 7990, тот — в 7989.
        assertNull(rows.get(0).parentNumber());
        assertEquals("0000007989", rows.get(1).parentNumber());
        assertEquals("0000007990", rows.get(2).parentNumber());
        assertEquals("(-7;-8;-pos.45)Лит.2", rows.get(1).changeLabel());
    }

    @Test
    @DisplayName("повтор одного заказа в выгрузке даёт две строки")
    void keepsRepeatedOrder() throws IOException {

        byte[] bytes = workbook(book -> {
            Sheet sheet = book.createSheet("отчёт");
            header(sheet);

            int[] cursor = {1};
            block(sheet, cursor, "0000007711", "", "Датчик 121200022", "Изм.7", "Нет", "1");
            block(sheet, cursor, "0000007711", "", "Датчик 121200022", "Изм.7", "Нет", "1");
        });

        var parsed = parser.parse(new ByteArrayInputStream(bytes));

        // Схлопывание дублей — дело сервиса: парсер обязан показать всё
        // и одновременно знать, что номеров уникальных меньше.
        assertEquals(2, parsed.rows().size());
        assertEquals(1, parsed.uniqueOrderCount());
    }

    @Test
    @DisplayName("строки без десятизначного номера блоком не считаются")
    void ignoresLinesWithoutOrderNumber() throws IOException {

        byte[] bytes = workbook(book -> {
            Sheet sheet = book.createSheet("отчёт");
            header(sheet);

            Row note = sheet.createRow(1);
            note.createCell(NUMBER_COLUMN).setCellValue("Итого по документу");

            block(sheet, new int[]{2},
                    "0000007711", "", "Датчик 121200022", "Изм.7", "Нет", "3");
        });

        List<OneCZnpImportRow> rows =
                parser.parse(new ByteArrayInputStream(bytes)).rows();

        assertEquals(1, rows.size());
        assertEquals(0, new BigDecimal("3").compareTo(rows.get(0).quantity()));
    }

    @Test
    @DisplayName("несколько листов: берутся строки листа с заказами")
    void picksSheetWithOrderNumbers() throws IOException {

        byte[] bytes = workbook(book -> {
            Sheet title = book.createSheet("Титул");
            title.createRow(0).createCell(NUMBER_COLUMN)
                    .setCellValue("Отчёт «Заказы на производство» за октябрь");

            Sheet sheet = book.createSheet("Заказы");
            header(sheet);
            block(sheet, new int[]{1},
                    "0000007711", "", "Датчик 121200022", "Изм.7", "Нет", "1");
        });

        var parsed = parser.parse(new ByteArrayInputStream(bytes));

        assertEquals(1, parsed.rows().size());
        assertEquals("0000007711", parsed.rows().get(0).orderNumber());
        assertEquals("Заказы", parsed.sheetName());
    }

    @Test
    @DisplayName("файл без заказов — понятный отказ")
    void rejectsFileWithoutOrders() throws IOException {

        byte[] bytes = workbook(book -> {
            Sheet sheet = book.createSheet("Титул");
            sheet.createRow(0).createCell(NUMBER_COLUMN).setCellValue("Отчёт");
        });

        IllegalArgumentException exception = assertThrows(
                IllegalArgumentException.class,
                () -> parser.parse(new ByteArrayInputStream(bytes)));

        assertTrue(exception.getMessage().contains("номером заказа"),
                "отказ должен объяснять, что выгружен не тот отчёт: "
                        + exception.getMessage());
    }

    // === Формат B: колонка «Номер» развёрнута в реквизиты документа ==

    /**
     * Строка блока формата B: в колонке номеров лежит либо полная
     * ссылка «Заказ на производство NNN от дата», либо изделие, либо
     * пусто. Количество пишется только на строке-заказе.
     */
    private void refLine(Sheet sheet, int[] cursor, String value,
                         String quantity) {
        Row row = sheet.createRow(cursor[0]++);
        row.createCell(NUMBER_COLUMN).setCellValue(value);

        if (quantity != null) {
            row.createCell(QUANTITY_COLUMN).setCellValue(quantity);
        }
    }

    @Test
    @DisplayName("формат B: 1-я ссылка — заказ, 2-я — родитель")
    void readsOrderAndParentFromConsecutiveReferences() throws IOException {

        byte[] bytes = workbook(book -> {
            Sheet sheet = book.createSheet("ЗНП");
            header(sheet);

            int[] cursor = {1};
            // Блок 1: заказ 196 входит в 195, изделие «Термоэлемент».
            refLine(sheet, cursor,
                    "Заказ на производство 0000000196 от 25.11.2026 10:28:18",
                    "1,000");
            refLine(sheet, cursor,
                    "Заказ на производство 0000000195 от 25.11.2026 10:28:18",
                    null);
            refLine(sheet, cursor, "", null);
            refLine(sheet, cursor, "Термоэлемент", null);

            // Блок 2: второй ссылки нет → заказ верхнего уровня.
            refLine(sheet, cursor,
                    "Заказ на производство 0000000198 от 25.11.2026 10:28:18",
                    "1,000");
            refLine(sheet, cursor, "Измеритель температуры", null);
        });

        List<OneCZnpImportRow> rows =
                parser.parse(new ByteArrayInputStream(bytes)).rows();

        assertEquals(2, rows.size());

        assertEquals("0000000196", rows.get(0).orderNumber());
        assertEquals("0000000195", rows.get(0).parentNumber(),
                "вторая ссылка блока — заказ, в который входит этот ЗНП");
        assertEquals("Термоэлемент", rows.get(0).productLabel());
        assertEquals(0, new BigDecimal("1").compareTo(rows.get(0).quantity()));

        assertEquals("0000000198", rows.get(1).orderNumber());
        assertNull(rows.get(1).parentNumber(),
                "нет второй ссылки — заказ самого верхнего уровня");
        assertEquals("Измеритель температуры", rows.get(1).productLabel());
    }

    @Test
    @DisplayName("формат B: голый «Заказ на производство» — не родитель")
    void ignoresLevelHeaderWithoutNumber() throws IOException {

        byte[] bytes = workbook(book -> {
            Sheet sheet = book.createSheet("ЗНП");
            header(sheet);

            int[] cursor = {1};
            refLine(sheet, cursor,
                    "Заказ на производство 0000000194 от 25.11.2026 10:28:18",
                    "1,000");
            // Пустой уровень: 1С печатает заголовок без номера и даты.
            refLine(sheet, cursor, "Заказ на производство", null);
            refLine(sheet, cursor,
                    "Элемент чувствительный в сборе(гибкий без инд. Exd), НART",
                    null);
        });

        List<OneCZnpImportRow> rows =
                parser.parse(new ByteArrayInputStream(bytes)).rows();

        assertEquals(1, rows.size());
        assertEquals("0000000194", rows.get(0).orderNumber());
        assertNull(rows.get(0).parentNumber(),
                "строка без номера — пустой уровень, а не родитель");
        assertEquals("Элемент чувствительный в сборе(гибкий без инд. Exd), НART",
                rows.get(0).productLabel());
    }

    @Test
    @DisplayName("формат B: заказ без родителя не чужой блок своим родителем")
    void headlessBlockDoesNotAdoptNextBlockParent() throws IOException {

        byte[] bytes = workbook(book -> {
            Sheet sheet = book.createSheet("ЗНП");
            header(sheet);

            int[] cursor = {1};
            // Верхний уровень: второй ссылки нет, сразу изделие.
            refLine(sheet, cursor,
                    "Заказ на производство 0000000193 от 25.11.2026 10:28:18",
                    "1,000");
            refLine(sheet, cursor, "", null);
            refLine(sheet, cursor,
                    "Измеритель температуры многоканальный ДТМ3 Исполнение 0",
                    null);
            refLine(sheet, cursor, "", null);

            // Следующий блок: его ссылку 193 не вправе считать родителем.
            refLine(sheet, cursor,
                    "Заказ на производство 0000000194 от 25.11.2026 10:28:18",
                    "1,000");
            refLine(sheet, cursor,
                    "Заказ на производство 0000000193 от 25.11.2026 10:28:18",
                    null);
            refLine(sheet, cursor, "Измеритель температуры ДТМ3-10", null);
        });

        List<OneCZnpImportRow> rows =
                parser.parse(new ByteArrayInputStream(bytes)).rows();

        assertEquals(2, rows.size());

        // Дефект был в том, что 193 терял статус верхнего уровня:
        // ссылка следующего блока становилась его родителем, и вся
        // иерархия съезжала, а узел 193 исчезал из очереди.
        assertEquals("0000000193", rows.get(0).orderNumber());
        assertNull(rows.get(0).parentNumber(),
                "заказ верхнего уровня не усыновляется следующим блоком");

        assertEquals("0000000194", rows.get(1).orderNumber());
        assertEquals("0000000193", rows.get(1).parentNumber());
    }

    @Test
    @DisplayName("формат B: обозначение исполнения — характеристика заказа")
    void keepsExecutionLevelAsChangeLabel() throws IOException {

        byte[] bytes = workbook(book -> {
            Sheet sheet = book.createSheet("ЗНП");
            header(sheet);

            int[] cursor = {1};
            refLine(sheet, cursor,
                    "Заказ на производство 00000009304 от 25.11.2026 10:28:22",
                    "1,000");
            refLine(sheet, cursor,
                    "Заказ на производство 00000009303 от 25.11.2026 10:28:22",
                    null);
            refLine(sheet, cursor,
                    "Измеритель температуры многоточечный ДТМ3-10", null);
            refLine(sheet, cursor, "1-16,00-0-16-00-1-0-0-0-100-3-I", null);
        });

        List<OneCZnpImportRow> rows =
                parser.parse(new ByteArrayInputStream(bytes)).rows();

        assertEquals(1, rows.size());

        OneCZnpImportRow row = rows.get(0);

        // Дефект был в том, что исполнение уходило в дополнительное
        // описание, а его очередь не показывает: диспетчер видел
        // «ДТМ3-10» без исполнения и не мог опознать датчик.
        assertEquals("Измеритель температуры многоточечный ДТМ3-10",
                row.productLabel());
        assertEquals("1-16,00-0-16-00-1-0-0-0-100-3-I", row.changeLabel(),
                "вторая строка блока — уровень «Характеристика»");
        assertNull(row.extraLabel(), "дописания в блоке нет");
    }

    @Test
    @DisplayName("групповой — только «Подсборка», количество не признак")
    void groupComesFromSubassemblyOnly() throws IOException {

        byte[] bytes = workbook(book -> {
            Sheet sheet = book.createSheet("отчёт");
            header(sheet);

            int[] cursor = {1};
            block(sheet, cursor, "0000007711", "", "Датчик 121200022", "Изм.7", "Нет", "1");
            block(sheet, cursor, "0000007712", "", "Ячейка 468369.001", "Изм.7", "Нет", "350");
            block(sheet, cursor, "0000007713", "", "Подсборка ЯК10 468347.009", "Нет", "Нет", "1");
        });

        var parsed = parser.parse(new ByteArrayInputStream(bytes));
        List<OneCZnpImportRow> rows = parsed.rows();

        assertFalse(rows.get(1).subassemblyHint(),
                "выпуск в 350 штук без подсборки — не групповой заказ");
        assertTrue(rows.get(2).subassemblyHint(),
                "изделие из подсборок подсказывает сборку ячеек из подсборок");
        assertTrue(parsed.hasGroupHints());
    }
}
