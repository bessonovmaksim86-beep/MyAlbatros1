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
 * <p>Разбирается ТОЛЬКО документ «Поступление товаров и услуг».
 * Остальные заголовки отчёта — отчёт производства за смену,
 * оприходование материалов из производства, поступление из
 * переработки, заказ на производство — в выгрузке печатаются, но
 * приходом от поставщика не являются.
 *
 * <p>Состав строки позиции задаётся **шапкой отчёта** («Группировки
 * строк: Номенклатура; Номенклатура.Артикул; Контрагент; …»).
 * На листе, где артикул не включён в группировку, строки артикула в
 * позиции нет, и длина группы на одну строку короче. Именно поэтому
 * задавать роли строки фиксированным числом — не работает: на
 * одних листах артикул на 2-м месте, на других группы из 6 строк
 * без артикула, и позиции «съезжают» — за позицию принимается
 * контрагент, дата становится номером накладной и т. д.
 *
 * <p>Парсер распознаёт шапку автоматически и строит слоты. Если
 * шапки нет (текстовая выгрузка) — используется разбор по
 * содержимому строки: артикул опознаётся как строка без количества.
 *
 * <p>Единица разбора — позиция. После заголовка документа печатается
 * блок строк группы: наименование, артикул, поставщик, дата
 * поступления, договор, номер и дата накладной (состав зависит от
 * листа). Количество позиции берётся из строки наименования, а не
 * из заголовка, где 1С печатает сумму по документу.
 *
 * <p>Строка вида «Подсборка ЯПР56М» помечается флагом
 * subassemblyHint(): диспетчер видит такие строки отдельно.
 *
 * <p>Количество в выгрузке отрицательное (приход со стороны
 * поставщика), поэтому берётся по модулю.
 *
 * <p>Сумма, напечатанная в строке заголовка, уходит в примечание
 * первой позиции комплекта — диспетчер сверяет её с суммой
 * накладной глазами.
 */
@Component
public class OneCOrderImportParser {

    /**
     * Начало разбираемого документа: «Поступление товаров и услуг».
     *
     * Разбирается ровно этот документ и никакой другой. Отчёт
     * производства за смену, оприходование материалов из производства
     * и поступление из переработки печатаются той же группировкой
     * строк и выглядят для разбора один в один, но приходом от
     * поставщика не являются: оформлять по ним приход или заявку БВК
     * значит рисовать на склад то, чего от поставщика не привозили.
     *
     * Флаги {@code u} и {@code U} обязательны вместе с {@code i}: без
     * {@code u} Java применяет регистронезависимость только к латинице,
     * и «Поступление» с большой буквы не опозналось бы ни разу, а без
     * {@code U} граница слова {@code \b} не считает кириллицу буквами,
     * и она разрывается между «е» и пробелом.
     */
    private static final Pattern ORDER_TITLE = Pattern.compile(
            "(?iuU)^поступление\\s+товаров\\s+и\\s+услуг\\b");

    /**
     * Строка ЛЮБОГО документа отчёта: «Отчет производства за смену
     * 00000008107 от 02.11.2026 13:17:05».
     *
     * Признак — напечатанный номер документа и «от дата» в той же
     * строке. Такая строка закрывает текущий документ независимо от
     * того, разбирается она сама или нет: позиции следующего блока не
     * должны приписаться к предыдущему документу.
     */
    private static final Pattern ANY_DOCUMENT = Pattern.compile(
            "(?iuU)^.{2,120}?\\s\\d{6,}\\sот\\s+\\d{1,2}\\.\\d{1,2}\\.\\d{2,4}");

    /** Дата, напечатанная в строке документа: «… от 02.11.2026 11:38:50». */
    private static final Pattern DOCUMENT_DATE = Pattern.compile(
            "(?iuU)\\bот\\s+(\\d{1,2}\\.\\d{1,2}\\.\\d{2,4})");

    /** Строка, где напечатана только дата: «01.11.2017 16:16:26». */
    private static final Pattern DATE_LINE = Pattern.compile(
            "^\\s*(\\d{1,2}\\.\\d{1,2}\\.\\d{2,4})"
                    + "(?:\\s+\\d{1,2}[:.]\\d{2}(?::\\d{2})?)?\\s*$");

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
     * Строка шапки отчёта, перечисляющая группировки строк.
     *
     * Она и задаёт состав позиции: «Группировки строк: Документ
     * оприходования (Элементы); Номенклатура (Элементы);
     * Номенклатура.Артикул (Элементы); …». На листе, где артикул в
     * список не включён, строки артикула в позиции нет вовсе и группа
     * на одну строку короче — именно отсюда «съезд» ролей, если
     * порядок строк задавать числом, а не шапкой.
     */
    private static final Pattern GROUP_HEADER = Pattern.compile(
            "(?iuU)^группировки\\s+строк\\s*:\\s*(.+)$");

    /**
     * Номер товарной накладной: «Т15167», «ТН № 15167», «2044».
     *
     * Буква факультативна: часть поставщиков печатает номер накладной
     * чистым числом, и требование буквы отбрасывало бы такие блоки как
     * позиции без сопроводительного документа.
     */
    private static final Pattern TRANSFER_DOCUMENT = Pattern.compile(
            "(?iuU)^\\s*((?:тн?|t)?\\s*№?\\s*:?\\s*[0-9][0-9\\s/.-]*)$");

    /** Строка договора: «Основной договор», «договор 055/08-Т от 09.01.08». */
    private static final Pattern CONTRACT_LINE = Pattern.compile(
            "(?iuU)договор|соглашение\\b");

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
     * порядка.
     *
     * Годным считается лист с группировкой по артикулу: у него
     * позиция отдаёт и наименование, и артикул, и по нему диспетчер
     * сверяет приход с накладной. Листов без артикула это касается
     * тоже — но только когда листа с артикулом в книге нет вовсе:
     * в образце «знп.xls» старая вкладка печатает больше позиций, чем
     * актуальный «приход», и выбор по одному числу возвращал бы
     * устаревший набор.
     */
    private ParsedOrderImport parseWorkbook(byte[] bytes) {

        try (Workbook workbook =
                     WorkbookFactory.create(new ByteArrayInputStream(bytes))) {

            DataFormatter formatter = new DataFormatter();
            ParsedOrderImport best = null;
            ParsedOrderImport articleBest = null;

            for (int i = 0; i < workbook.getNumberOfSheets(); i++) {

                Sheet sheet = workbook.getSheetAt(i);

                List<Line> lines = linesOf(sheet, formatter);

                ParsedOrderImport parsed = parseLines(
                        lines, sheet.getSheetName()
                );

                Slots slots = slotsOf(lines);
                boolean hasArticle = slots != null && slots.hasArticle();

                if (hasArticle && (articleBest == null
                        || parsed.rows().size() > articleBest.rows().size())) {
                    articleBest = parsed;
                }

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

            return articleBest != null ? articleBest : best;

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

        return parseLines(
                textLines(decode(bytes).split("\r\n|\n|\r")), "выгрузка");
    }

    /**
     * Разбирает данные, вставленные из буфера обмена.
     *
     * Оператор копирует табличный документ отчёта прямо из окна 1С, и
     * буфер отдаёт те же строки с табуляцией, что и текстовая выгрузка,
     * — поэтому разбор общий. Отличается только то, что кодировку
     * угадывать не нужно: браузер принёс текст уже декодированным.
     */
    public ParsedOrderImport parseText(String text) {

        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException(
                    "Поле пустое: скопируйте данные отчёта из 1С и вставьте "
                            + "их сюда (Ctrl+V)"
            );
        }

        List<Line> lines = textLines(
                text.replace("\r\n", "\n").replace('\r', '\n')
                        .split("\n", -1));

        ParsedOrderImport parsed = parseLines(lines, PASTED_SOURCE);

        if (parsed.rows().isEmpty()) {
            throw new IllegalArgumentException(
                    "В вставленных данных не найдено ни одной позиции. "
                            + "Позиция — строка «Поступление товаров и услуг "
                            + "… от …» с напечатанными под ней наименованиями: "
                            + "проверьте, что скопирован отчёт по поступлениям, "
                            + "а не «ЗНП»."
            );
        }

        return parsed;
    }

    /** Подпись источника вставки: в буфере нет имён листов. */
    private static final String PASTED_SOURCE = "вставка из буфера обмена";

    /**
     * Строки текстовой выгрузки или вставки: текст строки и количество.
     */
    private static List<Line> textLines(String[] rawLines) {

        List<Line> lines = new ArrayList<>();
        int number = 0;

        for (String line : rawLines) {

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

        return lines;
    }

    /**
     * Строки листа: текст строки и напечатанное в ней количество.
     */
    private static List<Line> linesOf(Sheet sheet, DataFormatter formatter) {

        List<Line> lines = new ArrayList<>();

        for (int r = 0; r <= sheet.getLastRowNum(); r++) {

            Row row = sheet.getRow(r);

            /*
             * Пустая строка листа — разделитель позиций документа, и
             * потерять её значило бы склеить две позиции в одну: лист
             * отдаёт невыданную строку как отсутствующую, а не как
             * пустую.
             */
            lines.add(new Line(
                    r + 1,
                    row == null ? "" : normalize(firstText(row, formatter)),
                    row == null ? null : quantity(row)
            ));
        }

        return lines;
    }

    /**
     * Слоты группы позиции, извлечённые из шапки отчёта.
     *
     * Если шапка содержит строку «Группировки строк: Номенклатура;
     * Номенклатура.Артикул; Контрагент; Дата; Договор; Номер
     * документа сторонней организации; Дата документа сторонней
     * организации; Счет учета (БУ)», возвращает запись, где каждый
     * слот — индекс в группе (0-based), а не найденный — минус 1.
     * Если шапки нет — null: тогда используется разбор по
     * содержимому.
     */
    private static Slots slotsOf(List<Line> lines) {

        for (int i = 0; i < Math.min(20, lines.size()); i++) {

            Matcher m = GROUP_HEADER.matcher(lines.get(i).text());

            if (!m.find()) {
                continue;
            }

            String[] items = m.group(1).split(";");
            int name = -1, article = -1, supplier = -1;
            int arrival = -1, contract = -1;
            int transferNumber = -1, transferDate = -1;
            int total = 0;

            for (int j = 0; j < items.length; j++) {

                String item = items[j].trim()
                        .replaceAll("\\s*\\(.*\\)", "").trim();

                if (item.isEmpty()) {
                    continue;
                }

                /*
                 * Первая группировка — это «Документ оприходования»,
                 * она задаёт начало блока, а не строку позиции.
                 */
                if (item.toLowerCase().contains("документ оприход")) {
                    continue;
                }

                total++;
                String low = item.toLowerCase();

                /*
                 * Порядок проверок важен: группировка договора
                 * называется «Договор контрагента» и содержит слово
                 * «контрагент», а группировка артикула —
                 * «Номенклатура.Артикул» и содержит «Номенклатура».
                 * Проверь их в алфавитном порядке — поставщиком
                 * становился договор, и все роли группы съезжали.
                 */
                if (low.contains("артикул")) {
                    article = total - 1;
                } else if (low.contains("договор") || low.contains("соглашен")) {
                    contract = total - 1;
                } else if (low.contains("контрагент")) {
                    supplier = total - 1;
                } else if (low.contains("номенклатур")) {
                    name = total - 1;
                } else if (low.contains("сторон")) {
                    if (low.contains("номер")) {
                        transferNumber = total - 1;
                    } else if (low.contains("дата")) {
                        transferDate = total - 1;
                    }
                } else if (low.contains("дата")) {
                    arrival = total - 1;
                }
            }

            return new Slots(total, name, article, supplier,
                    arrival, contract, transferNumber, transferDate);
        }

        return null;
    }

    /**
     * Разбирает строки на документы и позиции.
     *
     * Строки до первого документа (шапка отчёта, подписи) в разбор не
     * попадают и просто пропускаются.
     */
    private ParsedOrderImport parseLines(List<Line> lines, String sheetName) {

        Slots slots = slotsOf(lines);

        return slots != null
                ? parseBySlots(lines, sheetName, slots)
                : parseByContent(lines, sheetName);
    }

    /**
     * Слот-режим: роли задаются МЕСТОМ в группе.
     *
     * Длина группы и состав извлечены из шапки «Группировки строк».
     * Строка договора в выгрузке может называться «Комплектация» или
     * быть пустой — содержимое не читается.
     */
    private ParsedOrderImport parseBySlots(List<Line> lines,
                                           String sheetName, Slots slots) {

        List<OneCOrderRow> rows = new ArrayList<>();

        for (int i = 0; i < lines.size(); i++) {

            if (!isOrderTitle(lines.get(i).text())) {
                continue;
            }

            Document document = new Document(lines.get(i));
            int next = i + 1;
            boolean first = true;

            while (next < lines.size()) {

                int blank = 0;
                while (next < lines.size() && lines.get(next).text().isEmpty()) {
                    blank++;
                    next++;
                }

                if (blank > 1 || next >= lines.size()
                        || isDocumentTitle(lines.get(next).text())) {
                    break;
                }

                OneCOrderRow row = readPositionBySlots(
                        lines, next, slots, document,
                        first ? document.sumNote() : null
                );

                if (row == null) {
                    break;
                }

                rows.add(row);
                first = false;
                next += slots.size;
            }

            i = next - 1;
        }

        return new ParsedOrderImport(sheetName, rows);
    }

    /**
     * Позиция по слотам: роли строк задаются их МЕСТОМ в группе.
     *
     * @param note примечание позиции: сумма из строки заголовка
     */
    private static OneCOrderRow readPositionBySlots(List<Line> lines,
                                                    int start, Slots slots,
                                                    Document document,
                                                    String note) {

        int nameIdx = slots.name >= 0 ? start + slots.name : start;
        int articleIdx = slots.article >= 0 ? start + slots.article : -1;

        Line named = at(lines, nameIdx);

        if (named.text().isEmpty() || dateOfLine(named.text()) != null) {
            return null;
        }

        String name = named.text();
        String article = articleIdx >= 0 ? at(lines, articleIdx).text() : null;
        String supplier = blankToNull(
                at(lines, start + (slots.supplier >= 0 ? slots.supplier : 1)).text()
        );

        /*
         * Если слот артикула есть, но строка пустая — это нормальная
         * ситуация: номенклатура без артикула.
         */
        if (articleIdx >= 0 && article == null) {
            article = null;
        }

        /*
         * Если слот артикула есть, но это дата (выгрузка старых лет
         * перепутала местами артикул и наименование) — меняем местами.
         */
        if (articleIdx >= 0 && dateOfLine(article) != null) {
            String tmp = name;
            name = article;
            article = tmp;
        }

        /*
         * Дата поступления: если слот есть — из слота, иначе ищем
         * первую строку-дату в группе.
         */
        LocalDate arrivalDate;

        if (slots.arrival >= 0) {
            arrivalDate = dateOfLine(
                    at(lines, start + slots.arrival).text()
            );
        } else {
            arrivalDate = dateOfLine(named.text());
        }

        if (arrivalDate == null) {
            for (int o = 1; o < slots.size; o++) {
                arrivalDate = dateOfLine(at(lines, start + o).text());
                if (arrivalDate != null) {
                    break;
                }
            }
        }

        /*
         * Договор: если слот есть — из слота. Иначе ищем строку с
         * ключевым словом.
         */
        String contract;

        if (slots.contract >= 0) {
            contract = at(lines, start + slots.contract).text();
        } else {
            contract = null;
        }

        /*
         * Номер и дата накладной: если слоты есть — из слотов.
         */
        String transferNumber;

        if (slots.transferNumber >= 0) {
            transferNumber = documentNumberOf(
                    at(lines, start + slots.transferNumber).text()
            );
        } else {
            transferNumber = null;
            for (int o = 0; o < slots.size; o++) {
                Matcher m = TRANSFER_DOCUMENT
                        .matcher(at(lines, start + o).text());
                if (m.matches()) {
                    transferNumber = documentNumberOf(m.group(1));
                    break;
                }
            }
        }

        LocalDate transferDate;

        if (slots.transferDate >= 0) {
            transferDate = dateOfLine(
                    at(lines, start + slots.transferDate).text()
            );
        } else {
            int dateCount = 0;
            for (int o = 0; o < slots.size; o++) {
                LocalDate d = dateOfLine(
                        at(lines, start + o).text()
                );
                if (d != null) {
                    dateCount++;
                    if (dateCount >= 2) {
                        transferDate = d;
                        break;
                    }
                }
            }
            transferDate = null;
        }

        LocalDate documentDay = transferDate != null
                ? transferDate
                : (arrivalDate != null ? arrivalDate : document.date());

        BigDecimal quantity = quantityOf(lines, start, named);

        return new OneCOrderRow(
                named.lineNo(),
                document.title(),
                cleanName(name),
                blankToNull(article),
                quantity,
                supplier,
                transferNumber,
                documentDay,
                changeOf(name),
                transferNumber == null,
                note
        );
    }

    /**
     * Количество позиции: из строки наименования, иначе — из первой
     * строки группы, где оно не пусто.
     */
    private static BigDecimal quantityOf(List<Line> lines, int start,
                                         Line named) {

        BigDecimal q = named.quantity();

        if (q != null) {
            return q;
        }

        for (int o = 0; o < lines.size() - start; o++) {
            q = at(lines, start + o).quantity();
            if (q != null) {
                return q;
            }
        }

        return null;
    }

    /** Строка группы; выход за лист — пустая строка. */
    private static Line at(List<Line> lines, int index) {

        return index >= 0 && index < lines.size()
                ? lines.get(index)
                : new Line(index + 1, "", null);
    }

    /** Строка заголовка разбираемого документа. */
    private static boolean isOrderTitle(String text) {

        return !text.isEmpty() && ORDER_TITLE.matcher(text).find();
    }

    /** Строка любого документа отчёта — разбираемого или нет. */
    private static boolean isDocumentTitle(String text) {

        return !text.isEmpty() && ANY_DOCUMENT.matcher(text).find();
    }

    /**
     * Режим по содержимому: для выгрузок без шапки группировок.
     *
     * Так печатают текстовые выгрузки старых лет: строка позиции
     * опознаётся по своему содержимому (дата, договор, номер
     * накладной), а строка без напечатанного количества служит
     * артикулом. Порядок артикула относительно наименования в таких
     * выгрузках не фиксирован.
     */
    private ParsedOrderImport parseByContent(List<Line> lines,
                                             String sheetName) {

        List<OneCOrderRow> rows = new ArrayList<>();

        Document document = null;
        Position position = null;

        for (Line line : lines) {

            String text = line.text();
            BigDecimal quantity = line.quantity();
            int r = line.lineNo();

            if (isDocumentTitle(text)) {

                if (position != null) {
                    rows.add(position.toRow(document));
                }

                document = isOrderTitle(text) ? new Document(line) : null;
                position = null;
                continue;
            }

            if (document == null || text.isEmpty()) {
                continue;
            }

            /*
             * Строка позиции без количества — артикул: все прочие
             * строки позиции несут напечатанное количество.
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

    /**
     * Гарантирует открытую позицию: строка реквизита не может начать
     * позицию сама, но без позиции её некуда положить.
     */
    private static Position ensure(Position position, int row) {

        return position != null ? position : new Position(row);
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
                    : plain(parsed.abs());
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
     * Число по-русски: целое — без дробного остатка, дробное — с
     * запятой, как печатает 1С.
     */
    private static String amount(BigDecimal value) {

        BigDecimal rounded = value.stripTrailingZeros();

        return rounded.scale() <= 0
                ? rounded.toPlainString()
                : rounded.toPlainString().replace('.', ',');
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
                .valueOf(amount.getNumericCellValue());

        return value.compareTo(BigDecimal.ZERO) == 0 ? null : plain(value.abs());
    }

    /**
     * Число без хвостовых нулей, но и без экспоненты.
     *
     * {@link BigDecimal#stripTrailingZeros()} даёт «6E+1» для 60, и
     * такое количество ушло бы и в примечание, и в сравнение строк.
     */
    private static BigDecimal plain(BigDecimal value) {

        BigDecimal rounded = value.stripTrailingZeros();

        return rounded.scale() < 0 ? rounded.setScale(0) : rounded;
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
     * Текущий документ: строка заголовка даёт его фразу, дату и
     * напечатанную сумму.
     *
     * Сумма в строке заголовка — не количество позиции, и в позицию
     * она не берётся; её диспетчер сверяет с суммой накладной, поэтому
     * она уходит в примечание первой строки очереди.
     */
    private record Document(String title, LocalDate date, BigDecimal sum) {

        private Document(Line line) {

            this(line.text(), dateOf(line.text()), line.quantity());
        }

        /** Примечание позиции: сумма, напечатанная в строке документа. */
        private String sumNote() {

            return sum == null ? null : "Сумма: " + amount(sum);
        }

        /** Дата, напечатанная в фразе документа: «… от 02.11.2026 …». */
        private static LocalDate dateOf(String text) {

            Matcher matcher = DOCUMENT_DATE.matcher(text);

            return matcher.find() ? toLocalDate(matcher.group(1)) : null;
        }
    }

    /**
     * Места ролей в группе строк позиции.
     *
     * Индекс отсчитывается от первой строки группы; роль, которой в
     * шапке нет, стоит как минус один — например, на листе без
     * группировки по артикулу строки артикула в позиции нет вовсе.
     *
     * @param size           строк в группе
     * @param name           наименование номенклатуры
     * @param article        артикул номенклатуры
     * @param supplier       контрагент
     * @param arrival        дата поступления
     * @param contract       договор
     * @param transferNumber номер документа поставщика
     * @param transferDate   дата документа поставщика
     */
    private record Slots(int size, int name, int article, int supplier,
                         int arrival, int contract,
                         int transferNumber, int transferDate) {

        /** Группировка по артикулу есть — лист годится для сверки артикулов. */
        private boolean hasArticle() {
            return article >= 0;
        }
    }

    /**
     * Текущая позиция в режиме разбора по содержимому.
     *
     * Роли занимают в порядке распознавания: артикул (строка без
     * количества), дата поступления, дата накладной, номер накладной;
     * текст с количеством становится сначала наименованием (и несёт
     * количество позиции), затем поставщиком.
     */
    private static final class Position {

        /**
         * Строка, где напечатано наименование позиции.
         *
         * Диспетчер ищет позицию в файле по наименованию, а не по
         * артикулу, и номер обязан вести именно к ней.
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

        /** Текст с количеством: наименование (и количество), затем поставщик. */
        private void acceptNamed(int lineNo, String text,
                                 BigDecimal lineQuantity) {

            if (productName == null) {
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

            LocalDate documentDay = transferDate != null
                    ? transferDate
                    : (arrivalDate != null ? arrivalDate
                    : (document != null ? document.date() : null));

            return new OneCOrderRow(
                    lineNo,
                    document != null ? document.title() : null,
                    productName,
                    article,
                    quantity,
                    blankToNull(supplier),
                    transferNumber,
                    documentDay,
                    change,
                    transferNumber == null,
                    document != null ? document.sumNote() : null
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
