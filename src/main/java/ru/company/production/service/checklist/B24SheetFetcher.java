package ru.company.production.service.checklist;

import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Приведение таблицы Битрикс24 к строкам, которые понимает
 * {@link B24TableParser}.
 *
 * Адрес вида {@code /sheet/<код>} Битрикс24 отдаёт только вошедшему
 * на портал сотруднику: анонимный запрос получает 403, а публичных
 * методов REST для объекта «Таблицы» у портала нет. Поэтому читать
 * ссылку на сервере нельзя в принципе — сессии диспетчера у сервера
 * нет.
 *
 * Рабочий путь другой: диспетчер скачивает таблицу в браузере (там
 * он уже авторизован) и отдаёт файл программе. Скачанное приходит
 * либо книгой Excel, либо текстом (CSV, TSV, сохранённая страница) —
 * всё это приводится к TSV, тому же виду, что попадает в буфер
 * обмена при копировании таблицы. Дальше работает единственный
 * разборчик — {@link B24TableParser}.
 */
@Component
public class B24SheetFetcher {

    /** Предел размера файла: таблица чек-листа на порядки меньше. */
    private static final int MAX_BYTES = 20 * 1024 * 1024;

    private static final Pattern TABLE = Pattern.compile(
            "<table[^>]*>(.*?)</table>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private static final Pattern ROW = Pattern.compile(
            "<tr[^>]*>(.*?)</tr>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private static final Pattern CELL = Pattern.compile(
            "<t[dh][^>]*>(.*?)</t[dh]>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private static final Pattern TAG = Pattern.compile("<[^>]+>");

    private static final Pattern SPACES = Pattern.compile("[ \\t\\u00A0]+");

    /**
     * Разбор файла, скачанного из таблицы Битрикс24 вручную.
     *
     * Формат определяется по содержимому, а не по расширению: книга
     * (XLS/XLSX) или текст (CSV, TSV, HTML-таблица). Так «Скачать» в
     * любом виде — книгой или текстом — попадает в разбор без
     * вопросов к диспетчеру о формате.
     *
     * @param fileName имя файла — только для текста ошибки
     * @param content  содержимое файла
     * @return строки через табуляцию — вход для {@link B24TableParser}
     * @throws IllegalArgumentException файл пуст или в нём нет таблицы;
     *                                  текст исключения показывается
     *                                  диспетчеру как есть
     */
    public String fromFile(String fileName, byte[] content) {

        if (content == null || content.length == 0) {
            throw new IllegalArgumentException(
                    "Файл пустой: в таблице нет данных или скачался "
                            + "не тот файл."
            );
        }

        if (content.length > MAX_BYTES) {
            throw new IllegalArgumentException(
                    "Файл больше " + (MAX_BYTES / 1024 / 1024)
                            + " МБ — это не похоже на чек-лист."
            );
        }

        String tsv = isWorkbook(content)
                ? fromWorkbook(content)
                : fromTextFile(content);

        if (tsv.isBlank()) {
            throw new IllegalArgumentException(
                    "В файле «" + safeName(fileName) + "» не нашлось "
                            + "таблицы. Скачайте таблицу ещё раз: в "
                            + "меню таблицы выберите «Скачать» или "
                            + "«Экспорт в Excel»."
            );
        }

        return tsv;
    }

    /**
     * Текст из файла: CSV, TSV или HTML-таблица.
     *
     * Разделитель колонок угадывается по содержимому: у CSV из
     * Битрикс24 это «;» (русская локаль Excel), у вставки из буфера —
     * табуляция, у сохранённой страницы — разметка.
     */
    private static String fromTextFile(byte[] content) {

        String text = new String(content, StandardCharsets.UTF_8);

        if (text.startsWith("\uFEFF")) {
            text = text.substring(1);
        }

        if (text.contains("<table")) {
            return fromHtmlOrText(content);
        }

        if (text.indexOf('\t') >= 0) {
            return text;
        }

        /*
         * Ни табуляции, ни разделителя — это не таблица, а заметка
         * или страница входа. Возвращается пусто, и вызывающий код
         * скажет диспетчеру, что таблицы в файле нет, вместо того
         * чтобы отдать одну колонку бессмысленного текста.
         */
        if (text.indexOf(';') < 0 && text.indexOf(',') < 0) {
            return "";
        }

        char delimiter = text.indexOf(';') >= 0 ? ';' : ',';

        StringBuilder out = new StringBuilder();

        for (String raw : text.split("\\R")) {
            if (raw.isBlank()) {
                continue;
            }

            out.append(String.join("\t", splitCsvLine(raw, delimiter)))
                    .append('\n');
        }

        return out.toString();
    }

    /**
     * Строка CSV в ячейки с учётом кавычек.
     *
     * В наименованиях позиций встречаются запятые и кавычки, поэтому
     * делить по разделителю «как есть» нельзя: «Кабель, 3 м» стал бы
     * двумя колонками, и наименование потерялось бы.
     */
    private static List<String> splitCsvLine(String line, char delimiter) {

        List<String> cells = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean quoted = false;

        for (int index = 0; index < line.length(); index++) {
            char symbol = line.charAt(index);

            if (symbol == '"') {
                if (quoted
                        && index + 1 < line.length()
                        && line.charAt(index + 1) == '"') {
                    cell.append('"');
                    index++;
                } else {
                    quoted = !quoted;
                }

                continue;
            }

            if (!quoted && symbol == delimiter) {
                cells.add(cell.toString().trim());
                cell.setLength(0);
                continue;
            }

            cell.append(symbol);
        }

        cells.add(cell.toString().trim());

        return cells;
    }

    /** Имя файла для текста ошибки: без пути и без пустоты. */
    private static String safeName(String fileName) {

        if (fileName == null || fileName.isBlank()) {
            return "без имени";
        }

        String name = fileName.replace('\\', '/');
        int slash = name.lastIndexOf('/');

        return slash >= 0 ? name.substring(slash + 1) : name;
    }

    /**
     * Книга Excel или нет — по сигнатуре файла, а не по расширению.
     *
     * XLSX — это ZIP ({@code PK}), XLS — составной документ OLE
     * ({@code D0 CF 11 E0}).
     */
    private static boolean isWorkbook(byte[] body) {

        if (body.length < 4) {
            return false;
        }

        boolean zip = body[0] == 0x50 && body[1] == 0x4B;

        boolean ole = (body[0] & 0xFF) == 0xD0
                && (body[1] & 0xFF) == 0xCF
                && (body[2] & 0xFF) == 0x11
                && (body[3] & 0xFF) == 0xE0;

        return zip || ole;
    }

    /**
     * Первый лист книги — в TSV.
     *
     * Ячейки форматируются так, как их видит человек в Excel: даты и
     * числа не должны приезжать сырыми значениями, иначе номер заказа
     * или срок из шапки чек-листа перестанут узнаваться.
     */
    private static String fromWorkbook(byte[] body) {

        try (Workbook workbook = WorkbookFactory.create(
                new ByteArrayInputStream(body))) {

            if (workbook.getNumberOfSheets() == 0) {
                return "";
            }

            Sheet sheet = workbook.getSheetAt(0);
            DataFormatter formatter = new DataFormatter(Locale.ROOT);
            StringBuilder out = new StringBuilder();

            for (Row row : sheet) {
                int last = row.getLastCellNum();

                if (last <= 0) {
                    continue;
                }

                StringBuilder line = new StringBuilder();

                for (int index = 0; index < last; index++) {
                    Cell cell = row.getCell(index);
                    String value = cell == null
                            ? ""
                            : formatter.formatCellValue(cell);

                    if (index > 0) {
                        line.append('\t');
                    }

                    line.append(value.replace('\t', ' ').trim());
                }

                out.append(line.toString().stripTrailing()).append('\n');
            }

            return out.toString();

        } catch (Exception exception) {
            throw new IllegalArgumentException(
                    "Не удалось прочитать книгу Excel: "
                            + exception.getMessage()
            );
        }
    }

    /**
     * HTML-таблица — в TSV.
     *
     * Берётся таблица с наибольшим числом ячеек: на сохранённой
     * странице портала вокруг таблицы чек-листа стоят меню и
     * служебные блоки, и первая таблица в разметке — не та, что нужна.
     */
    private static String fromHtmlOrText(byte[] body) {

        String text = new String(body, StandardCharsets.UTF_8);

        Matcher tables = TABLE.matcher(text);
        String best = null;
        int bestCells = 0;

        while (tables.find()) {
            String inner = tables.group(1);
            Matcher cells = CELL.matcher(inner);
            int count = 0;

            while (cells.find()) {
                count++;
            }

            if (count > bestCells) {
                bestCells = count;
                best = inner;
            }
        }

        if (best == null || bestCells == 0) {
            return "";
        }

        StringBuilder out = new StringBuilder();
        Matcher rows = ROW.matcher(best);

        while (rows.find()) {
            Matcher cells = CELL.matcher(rows.group(1));
            StringBuilder line = new StringBuilder();
            boolean first = true;

            while (cells.find()) {
                if (!first) {
                    line.append('\t');
                }

                first = false;
                line.append(cellText(cells.group(1)));
            }

            out.append(line.toString().stripTrailing()).append('\n');
        }

        return out.toString();
    }

    /** Текст ячейки: без тегов, с раскрытыми HTML-сущностями. */
    private static String cellText(String html) {

        String text = TAG.matcher(html.replace("<br>", " ")
                        .replace("<br/>", " ")
                        .replace("<br />", " "))
                .replaceAll(" ");

        text = text.replace("&nbsp;", " ")
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'");

        return SPACES.matcher(text).replaceAll(" ").trim();
    }
}
