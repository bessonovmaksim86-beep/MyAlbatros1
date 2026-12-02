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
 * <p>Единица разбора — блок, а не строка. Выгрузка печатает каждую
 * позицию документа вертикальным блоком в колонке B, и блок всегда
 * начинается со строки самого документа:
 *
 * <pre>
 * Поступление товаров и услуг 00000002262 от 01.11.2017 16:16:26
 * Винт М4х12 А4                      ← наименование позиции
 * ТД "Суперболт"                     ← поставщик
 * 01.11.2017 16:16:26                ← дата поступления
 * Основной договор                   ← договор
 * Т15167                             ← номер товарной накладной
 * 01.11.2017 0:00:00                 ← дата товарной накладной
 * </pre>
 *
 * Порядок строк внутри блока менять нельзя, но полагаться на него
 * опасно: строки договора и накладной в разных документах печатаются
 * факультативно, а блок «Поступление товаров из переработки» приходит
 * вовсе без накладной. Поэтому строка блока опознаётся по своему
 * содержимому (дата, договор, номер накладной), а всё остальное
 * занимает освободившиеся роли — наименование, затем поставщик.
 *
 * <p>Блок без номера товарной накладной разбирается наравне с
 * остальными и несёт признак {@code noDocument}: приход из переработки
 * печатается без накладной, и это законный приход ячейки или
 * подсборки. Решение, годен ли такой блок в очередь, принимает сервис
 * по наименованию и контрагенту, а не парсер: комплектующую без
 * сопроводительного документа на входной контроль не оформляют, а
 * склад позицию примет и так.
 *
 * <p>Количество в выгрузке отрицательное (выгрузка считает приход
 * со стороны поставщика), поэтому берётся по модулю.
 *
 * <p>Фраза строки-заголовка («Поступление товаров и услуг 00000002262
 * от 01.11.2017 16:16:26») сохраняется целиком и уходит в примечание
 * созданного документа: по ней позицию находят в 1С, когда в системе
 * номер ТН уже ничего не объясняет.
 */
@Component
public class OneCOrderImportParser {

    /**
     * Начало блока: документ поступления с номером и датой.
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
     * Номер товарной накладной: «Т15167», «ТН № 15167», «51».
     *
     * Буква факультативна: приход из переработки и часть поставщиков
     * печатают номер накладной чистым числом («51»), и требование
     * буквы отбрасывало бы такие блоки как позиции без сопроводительного
     * документа — диспетчер терял бы приход целиком.
     *
     * От наименования номер отделяет то, что строка состоит из номера
     * вся: «Труба 12Х18Н10Т 30в» под шаблон не подходит, потому что
     * после цифр идут буквы.
     *
     * Буква в номер сохраняется: «Т15167» и «СФ 15167» — разные
     * сопроводительные документы одного и того же числа, и в очереди
     * диспетчер обязан видеть, какой из них принёс поставщик.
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

    /** Любое вхождение даты в текст — разбор заголовка блока. */
    private static final Pattern ANY_DATE = Pattern.compile(
            "(\\d{1,2}\\.\\d{1,2}\\.\\d{2,4})");

    /** Мягкие переносы, zero-width пробелы, BOM — то, что ломает сравнение. */
    private static final Pattern INVISIBLE = Pattern.compile(
            "[\\u00AD\\u200B\\u200C\\u200D\\u2060\\uFEFF]");

    /**
     * Разбирает книгу выгрузки.
     *
     * Листы перебираются все: в книге выгрузки рядом лежат «ЗНП» и
     * «приход», и брать первую вкладку значило бы зависеть от её
     * порядка. Годным считается лист, давший больше всего блоков.
     */
    public ParsedOrderImport parse(InputStream in) {

        try (Workbook workbook = WorkbookFactory.create(in)) {

            DataFormatter formatter = new DataFormatter();
            ParsedOrderImport best = null;

            for (int i = 0; i < workbook.getNumberOfSheets(); i++) {

                Sheet sheet = workbook.getSheetAt(i);
                ParsedOrderImport parsed = parseSheet(sheet, formatter);

                if (best == null
                        || parsed.rows().size() > best.rows().size()) {
                    best = parsed;
                }
            }

            if (best == null) {
                throw new IllegalArgumentException("В файле нет ни одного листа");
            }

            if (best.rows().isEmpty()) {
                throw new IllegalArgumentException(
                        "В листе «" + best.sheetName() + "» не найдено ни одной "
                                + "позиции. Позиция в выгрузке — блок, который "
                                + "начинается строкой «Поступление товаров и "
                                + "услуг … от …» и содержит наименование; "
                                + "проверьте, что выгружен лист «приход», "
                                + "а не «ЗНП»."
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
     * Разбирает один лист на блоки.
     *
     * Строки до первого блока (шапка отчёта, подписи) в блок не
     * попадают и просто пропускаются.
     */
    private ParsedOrderImport parseSheet(Sheet sheet, DataFormatter formatter) {

        List<OneCOrderRow> rows = new ArrayList<>();

        Block block = null;

        for (int r = 0; r <= sheet.getLastRowNum(); r++) {

            Row row = sheet.getRow(r);

            if (row == null) {
                continue;
            }

            String text = normalize(firstText(row, formatter));

            if (isBlockStart(text)) {
                /*
                 * Новый блок закрывает предыдущий: реквизиты позиции
                 * собраны, и держать блок открытым дальше не за чем.
                 *
                 * Количество строки заголовка берётся сразу: 1С печатает
                 * его и в ней, и, если в строках ниже колонка
                 * количества пуста, позиция осталась бы без количества.
                 */
                close(block, rows);
                block = new Block(r + 1, text, quantity(row));
                continue;
            }

            if (block == null || text.isEmpty()) {
                continue;
            }

            block.accept(text, quantity(row));
        }

        close(block, rows);

        return new ParsedOrderImport(sheet.getSheetName(), rows);
    }

    /**
     * Закрывает блок: позиция отдаётся разобранной в любом случае.
     *
     * Блок без накладной — тоже позиция: приход из переработки
     * существует, и отбрасывать его здесь значило бы лишать склад
     * прихода ячейки. Годность позиции для очереди решает сервис.
     */
    private static void close(Block block, List<OneCOrderRow> rows) {

        if (block == null || !block.isPosition()) {
            return;
        }

        rows.add(block.toRow());
    }

    /** Строка начала блока: документ поступления с номером и датой. */
    private static boolean isBlockStart(String text) {
        return !text.isEmpty() && BLOCK_START.matcher(text).matches();
    }

    /**
     * Напечатанная строка блока: первая непустая ячейка, не являющаяся
     * количеством.
     *
     * Выгрузка печатает блок в колонке B, а количество — в колонке C,
     * повторяя одно и то же число в каждой строке блока. Номер
     * накладной 1С печатает и текстом («Т15167»), и числом («51»),
     * поэтому числовая ячейка сама по себе ещё не количество:
     * количеством служит правая из них, а напечатанный номер остаётся
     * слева от неё. Отказ от всех числовых ячеек, как делалось раньше,
     * лишал позиций с числовым номером накладной — они уходили в
     * отброшенные.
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
     * накладной, и, возьмись парсер за первую, «51» стало бы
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

    /** Дата из текста заголовка блока — любое вхождение dd.mm.yyyy. */
    private static LocalDate dateOfText(String value) {

        if (value == null) {
            return null;
        }

        Matcher matcher = ANY_DATE.matcher(value);

        return matcher.find() ? toLocalDate(matcher.group(1)) : null;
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
     * Текущий блок: строки позиции собираются в роли по содержимому.
     *
     * Роли занимают в порядке распознавания: дата поступления, дата
     * накладной, номер накладной, договор; текст, который ни на что
     * не похож, становится сначала наименованием, затем поставщиком.
     * Так блок читается и с договором, и без него, и с накладной,
     * напечатанной до договора.
     */
    private static final class Block {

        private final int lineNo;
        private final String title;
        private final LocalDate documentDate;

        private String productName;
        private String change;
        private String supplier;
        private String transferNumber;
        private LocalDate transferDate;
        private LocalDate arrivalDate;
        private BigDecimal quantity;

        private Block(int lineNo, String title, BigDecimal startQuantity) {

            this.lineNo = lineNo;
            this.title = title;
            this.quantity = startQuantity;

            Matcher matcher = BLOCK_START.matcher(title);

            this.documentDate = matcher.matches()
                    ? toLocalDate(matcher.group(1))
                    : null;
        }

        private void accept(String text, BigDecimal lineQuantity) {

            if (lineQuantity != null && quantity == null) {
                quantity = lineQuantity;
            }

            LocalDate date = dateOfLine(text);

            if (date != null) {
                /*
                 * Первая дата блока — дата поступления, вторая — дата
                 * товарной накладной: так их печатает 1С.
                 */
                if (arrivalDate == null) {
                    arrivalDate = date;
                } else if (transferDate == null) {
                    transferDate = date;
                }

                return;
            }

            if (CONTRACT_LINE.matcher(text).find()) {
                return;
            }

            Matcher transfer = TRANSFER_DOCUMENT.matcher(text);

            if (transfer.matches() && transferNumber == null) {
                transferNumber = documentNumberOf(transfer.group(1));
                return;
            }

            if (productName == null) {
                /*
                 * Номер изменения вычитывается ДО очистки: «изм. 3» —
                 * часть напечатанной строки, и, убрав хвост сначала,
                 * изменение найти уже нечем.
                 */
                change = changeOf(text);
                productName = cleanName(text);
                return;
            }

            if (supplier == null) {
                supplier = text;
            }
        }

        /** Блок вообще похож на позицию: у него есть наименование. */
        private boolean isPosition() {
            return productName != null && !productName.isBlank();
        }

        /** В блоке напечатан номер товарной накладной. */
        private boolean hasTransferDocument() {
            return transferNumber != null;
        }

        private OneCOrderRow toRow() {

            /*
             * Датой сопроводительного документа служит дата
             * накладной; если её не напечатали, берётся дата
             * поступления, а иначе — дата самого документа.
             */
            LocalDate documentDay = transferDate != null
                    ? transferDate
                    : (arrivalDate != null ? arrivalDate : documentDate);

            return new OneCOrderRow(
                    lineNo,
                    title,
                    productName,
                    quantity,
                    supplier,
                    transferNumber,
                    documentDay,
                    change,
                    !hasTransferDocument()
            );
        }
    }

    /**
     * Результат разбора листа.
     *
     * @param sheetName лист, из которого взяты блоки
     * @param rows      разобранные позиции, в том числе без накладной —
     *                  годность каждой для очереди решает сервис
     */
    public record ParsedOrderImport(
            String sheetName,
            List<OneCOrderRow> rows
    ) {
    }
}
