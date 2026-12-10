package ru.company.production.service;

import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.springframework.stereotype.Component;
import ru.company.production.dto.OneCZnpImportRow;

import java.io.InputStream;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Разбор выгрузки отчёта «Заказы на производство» (1С: УПП 1.3).
 *
 * Отчёт выстроен матрицей с группировками:
 *   Номер → Основной заказ → Спецификация → Характеристика →
 *   Дополнительное описание
 *
 * Каждая группа образует блок из нескольких строк. Первый элемент
 * блока — строка с 10-значным номером заказа в колонке «Номер».
 * За ней следуют строки родительского заказа (если есть),
 * спецификации, характеристики и дополнительного описания.
 *
 * Из листа берутся блоки заказов. Блок начинается со строки-номера и
 * тянется до следующего блока. Строка-номер бывает двух видов: чистый
 * номер («0000007710») и полная ссылка на документ («Заказ на
 * производство 0000007710 от 12.10.2026 12:49:34»).
 *
 * Роль строки-номера задаёт позиция в блоке, а не формат: первая
 * строка-номер — сам заказ (ЗНП более низкого уровня), вторая — заказ,
 * в который этот ЗНП входит (родитель). Если второй строки-номера нет,
 * заказ верхнего уровня. Прочие непустые строки блока — изделие,
 * характеристика и дописание.
 *
 * Прочие строки блока раскладываются по порядку уровней группировки:
 * первая — спецификация (изделие), вторая — характеристика, третья —
 * дополнительное описание. Явный признак характеристики («Изм.», «Лит.»
 * или «(» в начале) переносит строку в характеристику независимо от
 * позиции; «Нет» — это отсутствие дописания, такая строка отбрасывается.
 *
 * Пустые строки пропускаются. Количество берётся из колонки
 * «Количество» (или «Приход») строки с номером заказа.
 */
@Component
public class OneCZnpImportParser {

    /**
     * Строка с 10-значным номером заказа (или 9–12 цифр).
     *
     * В отчёте 1С номера могут быть 10-значными, но в разных версиях
     * УПП встречаются 11-значные. Фолбэк — любая последовательность
     * от 9 до 12 цифр без разделителей; строки с текстом (родитель,
     * спецификация) не совпадут, а числовые значения в других колонках
     * в номерной колонке не встречаются.
     */
    private static final Pattern ORDER_NUMBER = Pattern.compile("^\\d{9,12}$");

    /**
     * Строка родительского заказа: «Заказ на производство 0000007710
     * от 12.10.2026 12:49:34».
     *
     * Время после даты факультативно; главное — извлечь номер
     * родителя.
     */
    private static final Pattern PARENT_LINE = Pattern.compile(
            "(?i)заказ\\s+на\\s+производство\\s+(\\d+)\\s+от",
            Pattern.UNICODE_CASE
    );

    /**
     * Строка характеристики: «Изм.7», «(-7;-8;-pos.45)Лит.2».
     *
     * Начинается с «Изм.» или «Лит.» или «(».
     */
    private static final Pattern CHANGE_LINE = Pattern.compile(
            "(?i)^(изм\\.|лит\\.|\\()",
            Pattern.UNICODE_CASE
    );

    /**
     * Строка дополнительного описания: «Нет».
     */
    private static final String EXTRA_NONE = "нет";

    /**
     * Разбирает книгу выгрузки.
     *
     * Листы перебираются все: в одной книге отчёт лежит на вкладке
     * с месяцем, и порядок вкладок никто не согласовывал. Годным
     * считается лист, давший больше всего строк заказов.
     */
    public ParsedZnpImport parse(InputStream in) {
        try (Workbook workbook = WorkbookFactory.create(in)) {

            DataFormatter formatter = new DataFormatter();
            ParsedZnpImport best = null;

            for (int i = 0; i < workbook.getNumberOfSheets(); i++) {
                Sheet sheet = workbook.getSheetAt(i);

                ParsedZnpImport parsed = parseSheet(sheet, formatter);

                if (best == null || parsed.rows().size() > best.rows().size()) {
                    best = parsed;
                }
            }

            if (best == null) {
                throw new IllegalArgumentException(
                        "В файле нет ни одного листа"
                );
            }

            if (best.rows().isEmpty()) {
                throw new IllegalArgumentException(
                        "В файле не найдено ни одной строки с номером "
                                + "заказа (ни чистым, ни «Заказ на "
                                + "производство … от …»). Проверьте, что "
                                + "выгружен отчёт «Заказы на производство», "
                                + "а не список документов."
                );
            }

            return best;
        } catch (IllegalArgumentException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new IllegalArgumentException(
                    "Не удалось прочитать файл выгрузки: "
                            + exception.getMessage()
            );
        }
    }

    /**
     * Разбирает данные, вставленные из буфера обмена.
     *
     * Оператор копирует табличный документ отчёта прямо из окна 1С
     * («Копировать», Ctrl+C) и вставляет в поле формы. Буфер отдаёт
     * строки с табуляцией между колонками — тот же состав колонок, что
     * и в листе, поэтому разбор общий: блоки ищутся по колонке номеров,
     * и только способ достать эту колонку отличается.
     *
     * Колонки определяются по содержимому, а не по счёту: состав
     * колонок универсального отчёта настраивает пользователь, и в двух
     * выгрузках «колонка B» — разные колонки.
     *
     * @param text содержимое вставки (строки, колонки через табуляцию)
     */
    public ParsedZnpImport parseText(String text) {

        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException(
                    "Поле пустое: скопируйте данные отчёта из 1С и вставьте "
                            + "их сюда (Ctrl+V)"
            );
        }

        List<String[]> rows = new ArrayList<>();

        for (String line : text.replace("\r\n", "\n").replace('\r', '\n')
                .split("\n", -1)) {
            rows.add(line.split("\t", -1));
        }

        int labelColumn = textLabelColumn(rows);

        if (labelColumn < 0) {
            throw new IllegalArgumentException(
                    "В вставленных данных нет колонки «Номер» — ни "
                            + "заголовка «Номер», ни строк с номером заказа "
                            + "из 9–12 цифр. Скопируйте табличный документ "
                            + "отчёта «Заказы на производство» целиком, а не "
                            + "его шапку и не список документов."
            );
        }

        int quantityColumn = textQuantityColumn(rows, labelColumn);

        List<CellLine> lines = new ArrayList<>();

        for (int i = 0; i < rows.size(); i++) {
            String[] cells = rows.get(i);

            lines.add(new CellLine(
                    i + 1,
                    cellOf(cells, labelColumn).trim(),
                    quantityColumn < 0
                            ? null
                            : parseDecimal(cellOf(cells, quantityColumn))
            ));
        }

        ParsedZnpImport parsed = parseLines(lines, PASTED_SOURCE);

        if (parsed.rows().isEmpty()) {
            throw new IllegalArgumentException(
                    "В вставленных данных не найдено ни одной строки с "
                            + "номером заказа (ни чистым, ни «Заказ на "
                            + "производство … от …»). Проверьте, что скопирован "
                            + "отчёт «Заказы на производство», а не список "
                            + "документов или другой отчёт."
            );
        }

        return parsed;
    }

    /** Подпись источника вставки: в буфере нет имён листов. */
    private static final String PASTED_SOURCE = "вставка из буфера обмена";

    /**
     * Колонка номеров во вставке: сначала по заголовку, иначе — по
     * числу строк, похожих на номер заказа.
     *
     * Подсчёт по всем колонкам, а не «первая подошедшая»: слева от
     * номеров стоят пустые колонки группировки, и первая непустая ячейка
     * к номерам отношения не имеет.
     */
    private static int textLabelColumn(List<String[]> rows) {

        for (int r = 0; r < Math.min(rows.size(), 15); r++) {
            String[] cells = rows.get(r);

            for (int c = 0; c < cells.length; c++) {
                if (isNumberHeader(cellOf(cells, c))) {
                    return c;
                }
            }
        }

        int best = -1;
        int bestHits = 0;

        for (int c = 0; c < columns(rows); c++) {

            int hits = 0;

            for (String[] cells : rows) {
                String value = cellOf(cells, c).trim();

                if (ORDER_NUMBER.matcher(value).matches()
                        || referenceNumber(value) != null) {
                    hits++;
                }
            }

            if (hits > bestHits) {
                best = c;
                bestHits = hits;
            }
        }

        return bestHits > 0 ? best : -1;
    }

    /**
     * Колонка количества во вставке: по заголовку, иначе — правее
     * колонки номеров там, где чаще всего стоит число.
     *
     * Правее — потому что левее номеров 1С печатает пустые колонки
     * группировок, а число там бывает служебным (например, уровнем
     * иерархии), и количество по нему завысилось бы.
     */
    private static int textQuantityColumn(List<String[]> rows, int labelColumn) {

        for (int r = 0; r < Math.min(rows.size(), 15); r++) {
            String[] cells = rows.get(r);

            for (int c = 0; c < cells.length; c++) {
                String normalized = normalize(cellOf(cells, c));

                if (normalized.equals("количество")
                        || normalized.equals("приход")
                        || normalized.endsWith(".количество")
                        || normalized.endsWith(".приход")) {
                    return c;
                }
            }
        }

        int best = -1;
        int bestHits = 0;

        for (int c = labelColumn + 1; c < columns(rows); c++) {

            int hits = 0;

            for (String[] cells : rows) {
                if (parseDecimal(cellOf(cells, c)) != null) {
                    hits++;
                }
            }

            if (hits > bestHits) {
                best = c;
                bestHits = hits;
            }
        }

        return best;
    }

    /** Ячейка строки; пусто, если колонки в строке нет. */
    private static String cellOf(String[] cells, int column) {

        if (column < 0 || column >= cells.length) {
            return "";
        }

        return cells[column] == null ? "" : cells[column];
    }

    /** Самая широкая строка вставки: число колонок в разборе. */
    private static int columns(List<String[]> rows) {

        int widest = 0;

        for (String[] cells : rows) {
            widest = Math.max(widest, cells.length);
        }

        return widest;
    }

    /**
     * Разбирает один лист: собирает блоки по номерам.
     *
     * Лист сначала приводится к списку {@link CellLine} — «номер колонки
     * + количество» каждой напечатанной строки. Разбор форматов работает
     * уже по этому списку, поэтому текстовая выгрузка (вставка из буфера
     * обмена) идёт тем же разбором, а не вторым его вариантом: два
     * похожих разбора разъезжаются при первой же правке, и правку потом
     * ищут по обоим.
     */
    private ParsedZnpImport parseSheet(
            Sheet sheet,
            DataFormatter formatter
    ) {
        return parseLines(cellLinesOf(sheet, formatter), sheet.getSheetName());
    }

    /**
     * Строки листа в виде, общем для листа и текста: колонка номеров и
     * колонка количества.
     *
     * Колонки ищутся по напечатанным заголовкам, а не берутся по счёту:
     * состав колонок универсального отчёта настраивает пользователь, и
     * «колонка B» в двух выгрузках — разные колонки.
     */
    private List<CellLine> cellLinesOf(Sheet sheet, DataFormatter formatter) {

        int labelColumn = findLabelColumn(sheet, formatter);
        int quantityColumn = findQuantityColumn(sheet, formatter);

        if (labelColumn < 0) {
            return List.of();
        }

        List<CellLine> lines = new ArrayList<>();

        for (int r = 0; r <= sheet.getLastRowNum(); r++) {
            Row row = sheet.getRow(r);

            if (row == null) {
                continue;
            }

            lines.add(new CellLine(
                    r + 1,
                    text(row, labelColumn, formatter).trim(),
                    number(row, quantityColumn, formatter)
            ));
        }

        return lines;
    }

    /**
     * Разобранный набор строк: формат блока задаётся содержимым колонки
     * номеров, а не источником данных.
     *
     * Формат колонок «Номер» бывает двух видов, и они противоречат друг
     * другу, поэтому формат определяется по листу заранее:
     *   A (старый) — в колонке есть чистые номера; полная ссылка
     *     «Заказ на производство … от …» внутри блока = родитель.
     *   B (новый) — чистых номеров нет, и заказ, и родитель печатаются
     *     полными ссылками; роль строки задаёт позиция в блоке
     *     (1-я ссылка = заказ, 2-я = родитель).
     */
    private ParsedZnpImport parseLines(List<CellLine> lines, String source) {

        if (lines.isEmpty()) {
            return new ParsedZnpImport(source, List.of());
        }

        List<OneCZnpImportRow> rows = hasPureNumberAnchors(lines)
                ? parseLinesFormatA(lines)
                : parseLinesFormatB(lines);

        return new ParsedZnpImport(source, rows);
    }

    /**
     * Одна напечатанная строка отчёта: её колонка номеров и количество.
     *
     * @param lineNo   номер строки источника (1-based) — попадает в
     *                 строку буфера, чтобы спорную позицию нашли в
     *                 выгрузке глазами
     * @param label    текст колонки «Номер»
     * @param quantity количество строки; {@code null}, если не читается
     */
    private record CellLine(int lineNo, String label, BigDecimal quantity) {
    }


    /**
     * Формат A: якорь блока — чистый номер, родитель извлекается из
     * строк блока по паттерну «Заказ на производство … от …».
     */
    private List<OneCZnpImportRow> parseLinesFormatA(List<CellLine> lines) {
        List<OneCZnpImportRow> result = new ArrayList<>();
        List<String> blockLines = new ArrayList<>();
        int blockStartLine = 0;
        BigDecimal blockQuantity = null;
        String blockNumber = null;

        for (CellLine line : lines) {

            String trimmed = line.label();

            if (ORDER_NUMBER.matcher(trimmed).matches()) {
                if (blockNumber != null) {
                    result.add(
                            buildRow(
                                    blockStartLine,
                                    blockNumber,
                                    null,
                                    blockLines,
                                    blockQuantity
                            )
                    );
                }

                blockLines = new ArrayList<>();
                blockStartLine = line.lineNo();
                blockQuantity = line.quantity();
                blockNumber = trimmed;
                continue;
            }

            // До первого номера строки листа — шапка отчёта.
            if (blockNumber == null) {
                continue;
            }

            if (!trimmed.isEmpty()) {
                blockLines.add(trimmed);
            }
        }

        if (blockNumber != null) {
            result.add(
                    buildRow(
                            blockStartLine,
                            blockNumber,
                            null,
                            blockLines,
                            blockQuantity
                    )
            );
        }

        return result;
    }

    /**
     * Формат B: якорь блока — полная ссылка «Заказ на производство NNN
     * от дата». Роль строки по позиции: 1-я ссылка — сам заказ, 2-я —
     * заказ, в который он входит (родитель).
     *
     * Родителем ссылка бывает, только пока в блоке не найдено изделие:
     * по форме отчёта родитель идёт второй строкой, до наименования.
     * Это отличает пропуск родителя (заказ верхнего уровня) от начала
     * следующего блока: без проверки ссылка следующего блока стала бы
     * родителем текущего, и вся иерархия съехала бы на уровень.
     */
    private List<OneCZnpImportRow> parseLinesFormatB(List<CellLine> lines) {
        List<OneCZnpImportRow> result = new ArrayList<>();
        List<String> blockLines = new ArrayList<>();
        int blockStartLine = 0;
        BigDecimal blockQuantity = null;
        String blockNumber = null;
        String blockParent = null;

        for (CellLine line : lines) {

            String trimmed = line.label();
            String reference = referenceNumber(trimmed);

            if (reference != null) {
                if (blockNumber == null) {
                    blockNumber = reference;
                    blockStartLine = line.lineNo();
                    blockQuantity = line.quantity();
                } else if (blockParent == null && blockLines.isEmpty()) {
                    blockParent = reference;
                } else {
                    result.add(
                            buildRow(
                                    blockStartLine,
                                    blockNumber,
                                    blockParent,
                                    blockLines,
                                    blockQuantity
                            )
                    );

                    blockLines = new ArrayList<>();
                    blockStartLine = line.lineNo();
                    blockQuantity = line.quantity();
                    blockNumber = reference;
                    blockParent = null;
                }
                continue;
            }

            if (blockNumber == null) {
                continue;
            }

            // Пустая строка и голый заголовок уровня в изделие не
            // годятся — их пропускаем.
            if (!trimmed.isEmpty() && !isLevelHeader(trimmed)) {
                blockLines.add(trimmed);
            }
        }

        if (blockNumber != null) {
            result.add(
                    buildRow(
                            blockStartLine,
                            blockNumber,
                            blockParent,
                            blockLines,
                            blockQuantity
                    )
            );
        }

        return result;
    }

    /**
     * Номер только из полной ссылки («Заказ на производство NNN от»)
     * — для формата B, где и заказ, и родитель печатаются полными
     * ссылками, а чистых номеров в колонке «Номер» нет.
     */
    private static String referenceNumber(String line) {
        Matcher parent = PARENT_LINE.matcher(line);

        return parent.find() ? parent.group(1) : null;
    }

    /**
     * Есть ли в колонке «Номер» хотя бы одна строка с чистым номером
     * (без полного текста). Определяет формат: true — A, false — B.
     */
    private boolean hasPureNumberAnchors(List<CellLine> lines) {
        for (CellLine line : lines) {
            if (ORDER_NUMBER.matcher(line.label()).matches()) {
                return true;
            }
        }

        return false;
    }

    /**
     * Голый заголовок уровня группировки — «Заказ на производство» без
     * номера. 1С печатает его, когда уровень пуст; как изделие или
     * дописание строка не годится.
     */
    private static boolean isLevelHeader(String line) {
        return normalize(line).startsWith("заказнапроизводство")
                && line.chars().noneMatch(Character::isDigit);
    }

    /**
     * Собирает одну строку заказа из строк блока.
     *
     * Родитель приходит либо готовым (формат B, где его извлёк
     * {@link #parseSheetFormatB} по позиции), либо строкой внутри блока
     * (формат A) — тогда он ищется здесь. Остальные строки блока —
     * спецификация (изделие), характеристика и дописание.
     */
    private OneCZnpImportRow buildRow(
            int orderLine,
            String orderNumber,
            String parentNumber,
            List<String> blockLines,
            BigDecimal quantity
    ) {
        String productLabel = null;
        String changeLabel = null;
        String extraLabel = null;

        for (String line : blockLines) {
            if (parentNumber == null) {
                Matcher parentMatcher = PARENT_LINE.matcher(line);

                if (parentMatcher.find()) {
                    parentNumber = parentMatcher.group(1);
                    continue;
                }
            }

            if (CHANGE_LINE.matcher(line).find()) {
                changeLabel = line;
                continue;
            }

            if (EXTRA_NONE.equalsIgnoreCase(line)) {
                // «Нет» — это отсутствие дописания, а не его текст:
                // в подсказках вида и в реквизитах строки оно только
                // мешает.
                continue;
            }

            // Порядок уровней отчёта фиксирован: Спецификация →
            // Характеристика → Дополнительное описание. Поэтому вторая
            // непустая строка блока — характеристика, третья —
            // дописание.
            //
            // Полагаться только на вид характеристики нельзя: 1С печатает
            // её и «Изм.7», и обозначением исполнения вида
            // «1-16,00-0-16-00-1-0-0-0-100-3-I». Такую строка в
            // дополнительное описание значило бы потерять исполнение —
            // по наименованию без него датчик не опознать.
            if (productLabel == null) {
                productLabel = line;
            } else if (changeLabel == null) {
                changeLabel = line;
            } else if (extraLabel == null) {
                extraLabel = line;
            }
        }

        return new OneCZnpImportRow(
                orderNumber,
                parentNumber,
                productLabel,
                changeLabel,
                extraLabel,
                quantity,
                orderLine
        );
    }

    /**
     * Ищет колонку «Номер» — якорь для разбора.
     *
     * Сравнение по нормализованному тексту ячейки (без пробелов и
     * переносов), а не по «содержит»: в шапке отчёта есть служебная
     * строка «Группировки строк: ЗаказНаПроизводство.Номер (Элементы);
     * …», и поиск по подстроке выбирал бы её колонку — колонку A, где
     * номеров нет. Разбор при этом не падал бы заметно: очередь
     * просто оставалась пустой.
     *
     * Нормализация нужна и потому, что 1С переносит заголовок внутри
     * ячейки: «ЗаказНаПроизводст\nво.Номер».
     */
    private int findLabelColumn(Sheet sheet, DataFormatter formatter) {
        for (int r = 0; r <= Math.min(sheet.getLastRowNum(), 15); r++) {
            Row row = sheet.getRow(r);

            if (row == null) {
                continue;
            }

            for (int c = 0; c < row.getLastCellNum(); c++) {
                if (isNumberHeader(text(row, c, formatter))) {
                    return c;
                }
            }
        }

        // Фолбэк: колонка B (индекс 1).
        return 1;
    }

    /** Заголовок колонки номеров: «…​.Номер», «Номер», «Номер заказа». */
    private static boolean isNumberHeader(String value) {
        String normalized = normalize(value);

        return normalized.equals("номер")
                || normalized.equals("номерзаказа")
                || normalized.equals("заказнапроизводство")
                || normalized.endsWith(".номер");
    }

    /**
     * Ищет колонку «Количество» / «Приход».
     *
     * Тот же принцип, что у {@link #findLabelColumn}: сравнение по
     * нормализованному значению, чтобы длинная служебная строка отчёта
     * не объявила собой колонку количества.
     */
    private int findQuantityColumn(Sheet sheet, DataFormatter formatter) {
        for (int r = 0; r <= Math.min(sheet.getLastRowNum(), 15); r++) {
            Row row = sheet.getRow(r);

            if (row == null) {
                continue;
            }

            for (int c = 0; c < row.getLastCellNum(); c++) {
                String normalized = normalize(text(row, c, formatter));

                if (normalized.equals("количество")
                        || normalized.equals("приход")
                        || normalized.endsWith(".количество")
                        || normalized.endsWith(".приход")) {
                    return c;
                }
            }
        }

        // Фолбэк: колонка C (индекс 2).
        return 2;
    }

    /** Текст ячейки в виде, пригодном для сравнения заголовка. */
    private static String normalize(String value) {
        return value.toLowerCase()
                .replace("\u00A0", "")
                .replace(" ", "")
                .replace("\t", "")
                .replace("\r", "")
                .replace("\n", "");
    }

    /** Текст ячейки колонки; пусто, если колонки или ячейки нет. */
    private static String text(
            Row row,
            int column,
            DataFormatter formatter
    ) {
        if (column < 0) {
            return "";
        }

        Cell cell = row.getCell(column);

        return cell == null ? "" : formatter.formatCellValue(cell).trim();
    }

    /**
     * Число из ячейки колонки количества.
     *
     * Аналогично {@code OneCAnalysisParser.number}: числовой тип
     * берётся как есть, текст приводится к числу.
     */
    private static BigDecimal number(
            Row row,
            int column,
            DataFormatter formatter
    ) {
        if (column < 0) {
            return null;
        }

        Cell cell = row.getCell(column);

        if (cell == null) {
            return null;
        }

        if (cell.getCellType() == CellType.NUMERIC) {
            return BigDecimal.valueOf(cell.getNumericCellValue());
        }

        if (cell.getCellType() == CellType.FORMULA) {
            try {
                return BigDecimal.valueOf(cell.getNumericCellValue());
            } catch (Exception exception) {
                return null;
            }
        }

        if (cell.getCellType() != CellType.STRING) {
            return null;
        }

        return parseDecimal(cell.getStringCellValue());
    }

    /** Число из текста с разделителями групп; нечитаемое — null. */
    private static BigDecimal parseDecimal(String value) {
        if (value == null) {
            return null;
        }

        String text = value.trim()
                .replace("\u00A0", "")
                .replace(" ", "");

        if (text.isEmpty()) {
            return null;
        }

        if (text.contains(",") && text.contains(".")) {
            text = text.replace(",", "");
        } else if (text.contains(",")) {
            text = text.replace(",", ".");
        }

        try {
            return new BigDecimal(text);
        } catch (NumberFormatException exception) {
            return null;
        }
    }

    /**
     * Разобранная выгрузка.
     *
     * @param sheetName имя листа, из которого взяты строки
     * @param rows      строки заказов
     */
    public record ParsedZnpImport(
            String sheetName,
            List<OneCZnpImportRow> rows
    ) {
        /**
         * Уникальные номера заказов в выгрузке.
         *
         * Заказ может повторяться в списке (разные позиции или
         * изменения), поэтому количество строк может превышать
         * количество уникальных номеров.
         */
        public int uniqueOrderCount() {
            return (int) rows.stream()
                    .map(OneCZnpImportRow::orderNumber)
                    .distinct()
                    .count();
        }

        /**
         * Есть ли в выгрузке заказы с подсказкой «Подсборка» — то есть
         * заведомо групповые. Количество такой подсказкой не считается:
         * множком выпускают и одиночные изделия внутри датчика.
         */
        public boolean hasGroupHints() {
            return rows.stream().anyMatch(OneCZnpImportRow::subassemblyHint);
        }
    }
}
