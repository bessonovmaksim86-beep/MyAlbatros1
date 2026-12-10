package ru.company.production.service.checklist;

import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Разбор файла, скачанного из таблицы Битрикс24.
 *
 * <p>Проверяется то, что обещает форма: книгу Excel, CSV и
 * сохранённую страницу с таблицей — в одни и те же строки для
 * {@link B24TableParser}, пустой файл — в понятный отказ. Ссылка на
 * приватную таблицу не читается сервером вовсе (портал отвечает 403),
 * поэтому и проверять здесь нечего: путь один — файл.
 */
class B24SheetFetcherTest {

    private final B24SheetFetcher fetcher = new B24SheetFetcher();

    @Test
    @DisplayName("Сохранённая страница с таблицей становится строками")
    void htmlTableBecomesRows() {

        String page = """
                <html><body>
                  <table><tr><td>меню</td></tr></table>
                  <table>
                    <tr><th>№ п/п</th><th>Наименование</th></tr>
                    <tr><td>1</td><td>Кран&nbsp;шаровый</td></tr>
                  </table>
                </body></html>
                """;

        String tsv = fetcher.fromFile(
                "sheet.html",
                page.getBytes(StandardCharsets.UTF_8));

        assertTrue(tsv.contains("№ п/п\tНаименование"), tsv);
        assertTrue(tsv.contains("1\tКран шаровый"), tsv);
        /* Меню страницы — не позиция чек-листа и в разбор не уходит. */
        assertFalse(tsv.contains("меню"), tsv);
    }

    @Test
    @DisplayName("Книга Excel читается теми же строками")
    void workbookBecomesRows() throws Exception {

        ByteArrayOutputStream bytes = new ByteArrayOutputStream();

        try (XSSFWorkbook workbook = new XSSFWorkbook()) {
            var sheet = workbook.createSheet("Лист1");
            var row = sheet.createRow(0);
            row.createCell(0).setCellValue("Заказчик");
            row.createCell(1).setCellValue("ООО «Поставка»");
            workbook.write(bytes);
        }

        String tsv = fetcher.fromFile("sheet.xlsx", bytes.toByteArray());

        assertTrue(tsv.contains("Заказчик\tООО «Поставка»"), tsv);
    }

    @Test
    @DisplayName("CSV с точкой с запятой не рвёт наименование по запятой")
    void csvKeepsCommasInsideName() {

        String csv = String.join("\n",
                "№ п/п;Наименование;Кол-во",
                "1;Кабель ВВГ, 3 м;2");

        String tsv = fetcher.fromFile(
                "sheet.csv",
                csv.getBytes(StandardCharsets.UTF_8));

        assertTrue(tsv.contains("1\tКабель ВВГ, 3 м\t2"), tsv);
    }

    @Test
    @DisplayName("Файл с кавычками в CSV разбирается по ячейкам")
    void csvQuotesAreHonoured() {

        String csv = "1;\"Кабель, 3 м\";2";

        String tsv = fetcher.fromFile(
                "sheet.csv",
                csv.getBytes(StandardCharsets.UTF_8));

        assertTrue(tsv.contains("1\tКабель, 3 м\t2"), tsv);
    }

    @Test
    @DisplayName("Пустой файл — отказ, а не пустой разбор")
    void emptyFileIsRefused() {

        IllegalArgumentException error = assertThrows(
                IllegalArgumentException.class,
                () -> fetcher.fromFile("sheet.xlsx", new byte[0]));

        assertTrue(error.getMessage().contains("пустой"),
                error.getMessage());
    }

    @Test
    @DisplayName("Текст без таблицы не выдаётся за чек-лист")
    void textWithoutTableIsRefused() {

        IllegalArgumentException error = assertThrows(
                IllegalArgumentException.class,
                () -> fetcher.fromFile(
                        "notes.txt",
                        "просто заметка".getBytes(StandardCharsets.UTF_8)));

        assertTrue(error.getMessage().contains("не нашлось"),
                error.getMessage());
    }
}
