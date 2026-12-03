package ru.company.production.service;

import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.springframework.stereotype.Component;
import ru.company.production.dto.OneCOrderRow;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Разбор выгрузки 1С «Поступление товаров и услуг» (УПП 1.3).
 *
 * <p>Единица разбора — позиция, но НЕ одна позиция на документ.
 * Заголовок «Поступление товаров и услуг … от …» открывает ДОКУМЕНТ,
 * а внутри него печатается одна или несколько позиций. Реквизиты
 * документа (поставщик, дата поступления, договор, накладная)
 * повторяются в подблоке каждой позиции, поэтому позиция читается
 * самодостаточной:
 *
 * <pre>
 * Поступление товаров и услуг 00000001157 от 26.06.2025 15:14:54  -312,400   ← документ (число = сумма)
 * артикул1                                                                      ← артикул 1-й позиции (числа нет)
 * Труба 14х1,5-12Х18Н10Т ГОСТ 9941-81  -192,000                                 ← наименование 1-й позиции + её количество
 * Киберсталь                       -192,000                                     ← поставщик
 * 26.06.2025 15:14:54             -192,000                                     ← дата поступления
 * Договор №114                    -192,000                                     ← договор
 * 2044                            -192,000                                     ← номер накладной
 * 20.06.2025 0:00:00              -192,000                                     ← дата накладной
 * Труба 20х2-12Х18Н10Т            -120,400                                     ← наименование 2-й позиции + её количество
 * артикул2                                                                      ← артикул 2-й позиции
 * …                                                                               (повтор реквизитов)
 * </pre>
 *
 * <p>Количество позиции берётся из строки её НАИМЕНОВАНИЯ, а не из
 * строки заголовка: в заголовке 1С печатает сумму по документу
 * (-312,400 = -192,000 + -120,400), и взять её за количество значило
 * бы удвоить приход. Строка заголовка не относится ни к какой позиции
 * и в позицию не попадает.
 *
 * <p>Артикул — отдельная строка позиции, у которой колонка количества
 * пуста (все прочие строки позиции несут напечатанное количество). По
 * этому признаку он отличается и от наименования, и от поставщика.
 * Порядок артикула относительно наименования в выгрузке не фиксирован
 * (в разных документах он печатается то над наименованием, то под
 * ним), поэтому роль определяется содержимым строки, а не позицией в
 * подблоке.
 *
 * <p>Новая позиция начинается, когда пришла очередная строка
 * «текст + количество», а у текущей позиции уже заняты и наименование,
 * и поставщик. Так документ с несколькими позициями разбирается на
 * столько строк очереди, сколько в нём напечатано наименований.
 *
 * <p>Строка блока опознаётся по своему содержимому (дата, договор,
 * номер накладной), а не по порядку: строки договора и накладной в
 * разных документах печатаются факультативно, а приход из переработки
 * приходит вовсе без накладной и тогда несёт признак {@code
 * noDocument}. Решение, годен ли такой блок в очередь, принимает
 * сервис по наименованию и контрагенту, а не парсер.
 *
 * <p>Количество в выгрузке отрицательное (выгрузка считает приход со
 * стороны поставщика), поэтому берётся по модулю.
 *
 * <p>Фраза строки-заголовка сохраняется целиком и уходит в примечание
 * созданного документа: по ней позицию находят в 1С.
 */
@Component
public class OneCOrderImportParser {

    /**
     * Начало документа: поступление с номером и датой.
     *
     * Покрывает и «Поступление товаров и услуг», и «Поступление
     * товаров из переработки»: общим остаётся слово «поступление» в
     * начале и пара «номер от дата» в конце.
     *
     * Хвост после даты разрешён: 1С печатает в той же строке время
     * документа, а разбор обязан опознать заголовок и с ним, и без
     * него.
     *
     * Флаги {@code u} и {@code U} обязательны вместе с {@code i}: без
     * {@code u} Java применяет регистронезависимость только к латинице,
     * и «Поступление» с большой буквы не опозналось бы ни разу, а без
     * {@code U} граница слова {@code \b} не считает кириллицу буквами,
     * и она разрывается между «е» и пробелом.
     */
    private static final Pattern BLOCK_START = Pattern.compile(
            "(?iuU)^поступление\\b.*?\\sот\\s+"
                    + "(\\d{1,2}\\.\\d{1,2}\\.\\d{2,4})(?:\\D.*)?$");

    /** Строка, где напечатана только дата: «01.11.2017 16:16:26». */
    private static final Pattern DATE_LINE = Pattern.compile(
            "^\\s*(\\d{1,2}\\.\\d{1,2}\\.\\d{2,4})"
                    + "(?:\\s+\\d{1,2}[:.]\\d{2}(?::\\d{2})?)?\\s*$");

    /**
     * Номер товарной накладной: «Т15167», «ТН № 15167», «2044».
     *
     * Буква факультативна: приход из переработки и часть поставщиков
     * печатают номер накладной чистым числом («2044»), и требование
     * буквы отбрасывало бы такие блоки как позиции без сопроводительного
     * документа — диспетчер терял бы приход целиком.
     *
     * От наименования номер отделяет то, что строка состоит из номера
     * вся: «Труба 12Х18Н10Т 30в» под шаблон не подходит, потому что
     * после цифр идут буквы.
     */
    private static final Pattern TRANSFER_DOCUMENT = Pattern.compile(
            "(?iuU)^\\s*((?:тн?|t)?\\s*№?\\s*:?\\s*[0-9][0-9\\s/.-]*)$");

    /** Строка договора: «Основной договор», «договор 055/08-Т/02/08 от 09.01.08». */
    private static final Pattern CONTRACT_LINE = Pattern.compile(
            "(?iuU)договор|соглашение\\b");

    /**
     * Наименование позиции и номер изменения в одной строке:
     * «Втулка УНКР.713341.035 изм. 3», «ЯПР56 (изм. 2)».
     *
     * Слово «изм» обязательно: «42» в конце обозначения — часть
     * артикула, а не изменение.
     */
    private static final Pattern INLINE_CHANGE = Pattern.compile(
            "(?iuU)[\\s(]*изм\\.?\\s*:?\\s*"
                    + "([0-9А-Яа-яa-zA-Z]+(?:[./-][0-9А-Яа-я]+)*)[)]?");

    /** Мягкие переносы, zero-width пробелы, BOM — то, что ломает сравнение. */
    private static final Pattern INVISIBLE = Pattern.compile(
            "[\\u00AD\\u200B\\u200C\\u200D\\u2060\\uFEFF]");

    /**
     * Разбирает файл выгрузки.
     *
     * <p>1С умеет выкладывать табличный документ и книгой Excel, и
     * текстом с табуляцией, а расширение при этом остаётся «.xls»:
     * файл {@code exa.xls} из образцов — именно текст в кодировке
     * Windows-1251. Разбор одинаков для обоих случаев, поэтому файл
     * сначала превращается в список строк «текст + количество», а
     * дальше роль строк читаются одними и теми же правилами.
     */
    public ParsedOrderImport parse(InputStream in) {

        byte[] bytes = read(in);

        ParsedOrderImport parsed = isWorkbook(bytes)
                ? parseWorkbook(bytes)
                : parseText(bytes);

        if (parsed.rows().isEmpty()) {
            throw new IllegalArgumentException(
                    "В листе «" + parsed.sheetName() + "» не найдено ни одной "
                            + "позиции. Позиция в выгрузке — строка "
                            + "«Поступление товаров и услуг … от …» и "
                            + "напечатанные под ней наименования; проверьте, "
                            + "что выгружен лист «приход», а не «ЗНП»."
            );
        }

        return parsed;
    }

    /**
     * Разбор книги Excel.
     *
     * Листы перебираются все: в книге выгрузки рядом лежат «ЗНП» и
     * «приход», и брать первую вкладку значило бы зависеть от её
     * порядка. Годным считается лист, давший больше всего позиций.
     */
    private ParsedOrderImport parseWorkbook(byte[] bytes) {

        try (Workbook workbook =
                     WorkbookFactory.create(new ByteArrayInputStream(bytes))) {

            DataFormatter formatter = new DataFormatter();
            ParsedOrderImport best = null;

            for (int i = 0; i < workbook.getNumberOfSheets(); i++) {

                Sheet sheet = workbook.getSheetAt(i);

                ParsedOrderImport parsed = parseLines(
                        linesOf(sheet, formatter), sheet.getSheetName()
                );

                if (best == null
                        || parsed.rows().size() > best.rows().size()) {
                    best = parsed;
                }
            }

            if (best == null) {
                throw new IllegalArgumentException(
                        "В файле нет ни одного листа"
                );
            }

            return best;

        } catch (IllegalArgumentException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new IllegalArgumentException(
                    "Не удалось прочитать файл выгрузки: " + exception.getMessage()
            );
        }
    }

    /**
     * Разбор текстовой выгрузки: строки, разделённые табуляцией.
     *
     * Так 1С выкладывает табличный документ, когда в диалоге сохранения
     * выбран «Текст (с разделителями табуляции)», — оператор при этом
     * видит подсказанное имя «.xls» и оставляет его.
     *
     * Кодировка не спрашивается: UTF-8 проверяется строгим
     * декодированием, а всё, что им не оказалось, читается как
     * Windows-1251 — в ней пишет русский Windows.
     */
    private ParsedOrderImport parseText(byte[] bytes) {

        List<Line> lines = new ArrayList<>();
        int number = 0;

        for (String line : decode(bytes).split("\r\n|\n|\r")) {

            number++;

            String[] cells = line.split("\t", -1);
            int amountColumn = -1;
            BigDecimal quantity = null;

            /*
             * Количеством служит правая колонка, годная для числа:
             * левее неё 1С печатает напечатанный номер накладной, и
             * «2044» стало бы количеством позиции.
             */
            for (int i = cells.length - 1; i >= 0; i--) {

                BigDecimal value = numberOf(cells[i]);

                if (value != null) {
                    quantity = value;
                    amountColumn = i;
                    break;
                }
            }

            String text = "";

            for (int i = 0; i < cells.length; i++) {

                /*
                 * Колонка количества — не напечатанный текст строки:
                 * её читает разбор числа. Прочие колонки читаются
                 * текстом, даже если похожи на число: «2044» — номер
                 * накладной, а не количество.
                 */
                if (i == amountColumn || cells[i].isBlank()) {
                    continue;
                }

                text = cells[i];
                break;
            }

            lines.add(new Line(number, normalize(text), quantity));
        }

        return parseLines(lines, "выгрузка");
    }

    /**
     * Строки листа: текст строки и напечатанное в ней количество.
     */
    private static List<Line> linesOf(Sheet sheet, DataFormatter formatter) {

        List<Line> lines = new ArrayList<>();

        for (int r = 0; r <= sheet.getLastRowNum(); r++) {

            Row row = sheet.getRow(r);

            if (row == null) {
                continue;
            }

            lines.add(new Line(
                    r + 1,
                    normalize(firstText(row, formatter)),
                    quantity(row)
            ));
        }

        return lines;
    }

    /**
     * Разбирает строки на документы и позиции.
     *
     * Строки до первого документа (шапка отчёта, подписи) в разбор не
     * попадают и просто пропускаются.
     */
    private ParsedOrderImport parseLines(List<Line> lines, String sheetName) {

        List<OneCOrderRow> rows = new ArrayList<>();

        Document document = null;
        Position position = null;

        for (Line line : lines) {

            String text = line.text();
            BigDecimal quantity = line.quantity();
            int r = line.lineNo();

            if (isBlockStart(text)) {
                /*
                 * Новый документ закрывает предыдущую позицию: число в
                 * строке заголовка — сумма по документу, и в позицию
                 * оно не берётся.
                 */
                if (position != null) {
                    rows.add(position.toRow(document));
                }

                document = new Document(text);
                position = null;
                continue;
            }

            if (document == null) {
                continue;
            }

            if (text.isEmpty()) {
                continue;
            }

            /*
             * Строка позиции без количества — артикул: все прочие
             * строки позиции несут напечатанное количество, пустое
             * число остаётся только у артикула.
             */
            if (quantity == null) {
                if (position == null) {
                    position = new Position(r);
                }

                position.acceptArticle(text);
                continue;
            }

            LocalDate date = dateOfLine(text);

            if (date != null) {
                position = ensure(position, r);
                position.acceptDate(date);
                continue;
            }

            if (CONTRACT_LINE.matcher(text).find()) {
                position = ensure(position, r);
                continue;
            }

            Matcher transfer = TRANSFER_DOCUMENT.matcher(text);

            if (transfer.matches()) {
                position = ensure(position, r);
                position.acceptTransfer(documentNumberOf(transfer.group(1)));
                continue;
            }

            /*
             * Текст с количеством — наименование, поставщик либо
             * начало новой позиции. Начало новой позиции — когда у
             * текущей заняты и наименование, и поставщик.
             */
            if (position != null && position.isFilled()) {
                rows.add(position.toRow(document));
                position = null;
            }

            if (position == null) {
                position = new Position(r);
            }

            position.acceptNamed(r, text, quantity);
        }

        if (position != null) {
            rows.add(position.toRow(document));
        }

        return new ParsedOrderImport(sheetName, rows);
    }

    /* ================================================================
     * Файл: книга это или текст
     * ================================================================ */

    /**
     * Книга это или текст.
     *
     * Книга опознаётся по своим сигнатурам — ZIP у .xlsx и OLE2 у
     * старого .xls; всё остальное читается текстом. Проверять
     * расширение нельзя: 1С предлагает «.xls» и для текстовой выгрузки.
     */
    private static boolean isWorkbook(byte[] bytes) {

        if (bytes.length < 8) {
            return false;
        }

        boolean zip = bytes[0] == 'P' && bytes[1] == 'K';
        boolean ole2 = (bytes[0] & 0xFF) == 0xD0
                && (bytes[1] & 0xFF) == 0xCF
                && (bytes[2] & 0xFF) == 0x11
                && (bytes[3] & 0xFF) == 0xE0;

        return zip || ole2;
    }

    /**
     * Текст выгрузки в нужной кодировке.
     *
     * UTF-8 проверяется строгим декодированием: он либо читается весь,
     * либо не читается. Непрочитанное — Windows-1251, в которой русский
     * Windows пишет файлы по умолчанию. Подставить неверную кодировку
     * значило бы получить позиции кракозябрами и потерять весь смысл
     * сверки со справочником.
     */
    private static String decode(byte[] bytes) {

        try {
            return java.nio.charset.StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(bytes))
                    .toString();
        } catch (java.nio.charset.CharacterCodingException exception) {
            return new String(bytes, java.nio.charset.Charset.forName("windows-1251"));
        }
    }

    /**
     * Число, напечатанное в ячейке выгрузки: «-312,400» → 312,4.
     *
     * Текст печатается с запятой, а не с точкой, и это не дробная часть
     * английского вида. По модулю — выгрузка считает приход
     * отрицательным числом.
     */
    private static BigDecimal numberOf(String value) {

        String text = value == null ? "" : value.trim();

        if (text.isEmpty() || !text.matches("[-+]?\\d{1,3}([,. ]\\d{3})*([,.]\\d+)?")) {
            return null;
        }

        try {
            BigDecimal parsed = new BigDecimal(
                    text.replace(" ", "").replace(",", ".")
            );

            return parsed.compareTo(BigDecimal.ZERO) == 0
                    ? null
                    : parsed.abs().stripTrailingZeros();
        } catch (NumberFormatException exception) {
            return null;
        }
    }

    private static byte[] read(InputStream in) {

        try {
            return in.readAllBytes();
        } catch (Exception exception) {
            throw new IllegalArgumentException(
                    "Не удалось прочитать файл выгрузки: " + exception.getMessage()
            );
        }
    }

    /**
     * Гарантирует открытую позицию: строка реквизита не может начать
     * позицию сама, но без позиции её некуда положить.
     */
    private static Position ensure(Position position, int row) {

        if (position != null) {
            return position;
        }

        return new Position(row);
    }

    /** Строка начала документа: поступление с номером и датой. */
    private static boolean isBlockStart(String text) {
        return !text.isEmpty() && BLOCK_START.matcher(text).matches();
    }

    /**
     * Напечатанная строка: первая непустая ячейка, не являющаяся
     * количеством.
     *
     * Выгрузка печатает строку позиции в текстовой колонке, а
     * количество — правее, повторяя одно и то же число в каждой строке
     * подблока позиции. Номер накладной 1С печатает и текстом
     * («Т15167»), и числом («2044»), поэтому числовая ячейка сама по
     * себе ещё не количество: количеством служит правая из них, а
     * напечатанный номер остаётся слева от неё.
     */
    private static String firstText(Row row, DataFormatter formatter) {

        Cell amount = quantityCell(row);

        for (Cell cell : row) {

            if (amount != null
                    && cell.getColumnIndex() == amount.getColumnIndex()) {
                continue;
            }

            String value = formatter.formatCellValue(cell);

            if (value != null && !value.isBlank()) {
                return value;
            }
        }

        return "";
    }

    /**
     * Количество строки: правая числовая ячейка, по модулю.
     *
     * Выгрузка считает приход отрицательным числом, а парсер обязан
     * отдать складу количество, какое склад и вводит руками.
     *
     * Правая ячейка, а не первая: левее неё стоит напечатанный номер
     * накладной, и, возьмись парсер за первую, «2044» стало бы
     * количеством позиции.
     */
    private static BigDecimal quantity(Row row) {

        Cell amount = quantityCell(row);

        if (amount == null) {
            return null;
        }

        BigDecimal value = BigDecimal
                .valueOf(amount.getNumericCellValue())
                .stripTrailingZeros();

        return value.compareTo(BigDecimal.ZERO) == 0 ? null : value.abs();
    }

    /**
     * Ячейка количества строки: самая правая числовая; дата — не она.
     *
     * Дата блока тоже хранится числом, но с форматом даты, и её читает
     * текстовый разбор строки: количество — правая числовая без
     * формата.
     */
    private static Cell quantityCell(Row row) {

        Cell found = null;

        for (Cell cell : row) {

            if (cell.getCellType() != CellType.NUMERIC
                    || DateUtil.isCellDateFormatted(cell)) {
                continue;
            }

            if (found == null
                    || cell.getColumnIndex() > found.getColumnIndex()) {
                found = cell;
            }
        }

        return found;
    }

    /**
     * Номер сопроводительного документа в виде, годном для очереди.
     *
     * Знаки «№» и «:» уходят, буква остаётся: «ТН № 15167» становится
     * «ТН 15167», «Т15167» остаётся «Т15167». Диспетчер сверяет этот
     * номер с бумажной накладной глазами, и знак номера ему мешает
     * больше, чем помогает.
     */
    private static String documentNumberOf(String value) {

        String cleaned = value
                .replace("№", " ")
                .replace(":", " ")
                .replaceAll("\\s+", " ")
                .trim();

        return cleaned.isEmpty() ? null : cleaned;
    }

    /** Дата строки блока; пустой текст и прочий текст — null. */
    private static LocalDate dateOfLine(String value) {

        Matcher matcher = DATE_LINE.matcher(value);

        return matcher.matches() ? toLocalDate(matcher.group(1)) : null;
    }

    /**
     * Дата по-русски; год из двух цифр читается как текущий вектор.
     */
    private static LocalDate toLocalDate(String value) {

        String[] parts = value.split("\\.");

        if (parts.length != 3) {
            return null;
        }

        try {
            int day = Integer.parseInt(parts[0]);
            int month = Integer.parseInt(parts[1]);
            int year = Integer.parseInt(parts[2]);

            if (year < 100) {
                year += 2000;
            }

            return LocalDate.of(year, month, day);
        } catch (RuntimeException exception) {
            return null;
        }
    }

    /** Номер изменения, напечатанный внутри наименования. */
    private static String changeOf(String value) {

        if (value == null) {
            return null;
        }

        Matcher matcher = INLINE_CHANGE.matcher(value);

        return matcher.find() ? blankToNull(matcher.group(1)) : null;
    }

    /** Наименование без хвоста изменения: «… 035 изм. 3» → «… 035». */
    private static String cleanName(String value) {
        return INLINE_CHANGE.matcher(value).replaceFirst("").trim();
    }

    private static String normalize(String raw) {

        if (raw == null) {
            return "";
        }

        return INVISIBLE.matcher(raw).replaceAll("")
                .replace('\u00A0', ' ')
                .replaceAll("\\s+", " ")
                .trim();
    }

    private static String blankToNull(String value) {

        if (value == null || value.isBlank()) {
            return null;
        }

        return value.trim();
    }

    /**
     * Текущий документ: строка заголовка даёт фразу и дату поступления
     * по документу. Позиции внутри документа собираются отдельно.
     */
    private static final class Document {

        private final String title;
        private final LocalDate documentDate;

        private Document(String title) {

            this.title = title;

            Matcher matcher = BLOCK_START.matcher(title);

            this.documentDate = matcher.matches()
                    ? toLocalDate(matcher.group(1))
                    : null;
        }
    }

    /**
     * Текущая позиция документа: строки подблока собираются в роли по
     * содержимому.
     *
     * Роли занимают в порядке распознавания: артикул (строка без
     * количества), дата поступления, дата накладной, номер накладной;
     * текст с количеством становится сначала наименованием (и несёт
     * количество позиции), затем поставщиком. Так позиция читается и с
     * договором, и без него, и с накладной, напечатанной до договора, и
     * с артикулом над наименованием или под ним.
     */
    private static final class Position {

        /**
         * Строка, где напечатано наименование позиции.
         *
         * Диспетчер ищет позицию в файле по наименованию, а не по
         * артикулу, и номер обязан вести именно к ней. Пока
         * наименование не найдено, остаётся номер первой строки
         * позиции — артикула или реквизита.
         */
        private int lineNo;

        private String article;
        private String productName;
        private String change;
        private String supplier;
        private String transferNumber;
        private LocalDate transferDate;
        private LocalDate arrivalDate;
        private BigDecimal quantity;

        private Position(int lineNo) {
            this.lineNo = lineNo;
        }

        /** Строка позиции без количества — артикул. */
        private void acceptArticle(String text) {

            if (article == null) {
                article = blankToNull(text);
            }
        }

        /** Дата блока: первая — поступления, вторая — накладной. */
        private void acceptDate(LocalDate date) {

            if (arrivalDate == null) {
                arrivalDate = date;
            } else if (transferDate == null) {
                transferDate = date;
            }
        }

        private void acceptTransfer(String number) {

            if (transferNumber == null) {
                transferNumber = number;
            }
        }

        /**
         * Текст с количеством: наименование (и количество позиции),
         * затем поставщик.
         */
        private void acceptNamed(int lineNo, String text,
                                 BigDecimal lineQuantity) {

            if (productName == null) {
                /*
                 * Номер изменения вычитывается ДО очистки: «изм. 3» —
                 * часть напечатанной строки, и, убрав хвост сначала,
                 * изменение найти уже нечем. Количество позиции — из
                 * её строки наименования, а не из заголовка документа.
                 */
                this.lineNo = lineNo;
                change = changeOf(text);
                productName = cleanName(text);
                quantity = lineQuantity;
                return;
            }

            if (supplier == null) {
                supplier = text;
            }
        }

        /** Позиция собрана: есть и наименование, и поставщик. */
        private boolean isFilled() {
            return productName != null && supplier != null;
        }

        private OneCOrderRow toRow(Document document) {

            /*
             * Датой сопроводительного документа служит дата накладной;
             * если её не напечатали, берётся дата поступления, а иначе
             * — дата самого документа.
             */
            LocalDate documentDay = transferDate != null
                    ? transferDate
                    : (arrivalDate != null ? arrivalDate
                    : (document != null ? document.documentDate : null));

            return new OneCOrderRow(
                    lineNo,
                    document != null ? document.title : null,
                    productName,
                    article,
                    quantity,
                    supplier,
                    transferNumber,
                    documentDay,
                    change,
                    transferNumber == null
            );
        }
    }

    /**
     * Строка выгрузки: напечатанный текст и количество, если оно в
     * строке стоит.
     *
     * Оба носителя выгрузки — книга Excel и текст с табуляцией —
     * сводятся к этому списку, чтобы роли строк читались одними
     * правилами, а не двумя почти одинаковыми разборами.
     */
    private record Line(int lineNo, String text, BigDecimal quantity) {
    }

    /**
     * Результат разбора листа.
     *
     * @param sheetName лист, из которого взяты позиции
     * @param rows      разобранные позиции, в том числе без накладной —
     *                  годность каждой для очереди решает сервис
     */
    public record ParsedOrderImport(
            String sheetName,
            List<OneCOrderRow> rows
    ) {
    }
}
