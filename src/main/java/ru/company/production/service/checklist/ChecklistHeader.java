package ru.company.production.service.checklist;

import java.time.LocalDate;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Реквизиты заголовка чек-листа: номер и дата заказа покупателя в 1С.
 *
 * Заголовок листа («Чек-лист приборов по заказу покупателя № 487 от
 * 27 ноября 2026») — единственное место, откуда до создания заказа
 * известен его номер в 1С и дата документа. Программа выдаёт заказу
 * собственный номер по шаблону ЗП-ГГГГ-NNN, поэтому номер 1С
 * сохраняется отдельно для сверки, а дата становится датой заказа:
 * карточка обязана совпадать с документом, а не с днём переноса.
 *
 * Разбор общий для обоих источников — файла чек-листа
 * ({@link ChecklistParser}) и вставки из таблицы Б24
 * ({@link B24TableParser}): правила одинаковые, и два похожих разбора
 * разъезжаются при первой же правке.
 *
 * Дата ищется отдельно от номера: в листах встречается и «№ 469 от
 * 20 ноября 2026», и «№ 469 от 20.11.2026», и «№ 469» вовсе без даты.
 * Требовать оба значения одним шаблоном — значит потерять номер в
 * последнем случае.
 */
final class ChecklistHeader {

    /*
     * Флаги обязательны во всех шаблонах с кириллицей: без UNICODE_CASE
     * флаг CASE_INSENSITIVE работает только для латиницы, и «Заказчик:»
     * с большой буквы не матчится вовсе.
     */
    private static final int REGEX_FLAGS =
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;

    /** Номер заказа: «по заказу покупателя № 487», «заказ покупателя 487». */
    private static final Pattern ORDER_NUMBER = Pattern.compile(
            "заказ[у]?\\s+покупателя\\s*(?:№|#)?\\s*(\\d+)",
            REGEX_FLAGS);

    /** Номер в отдельной ячейке: «№ 487». */
    private static final Pattern NUMBER_CELL = Pattern.compile(
            "№\\s*\\d+", REGEX_FLAGS);

    /** Дата заголовка в числовом виде — «20.11.2026». */
    private static final Pattern DATE_DIGITS = Pattern.compile(
            "от\\s*(\\d{1,2}[./]\\d{1,2}[./]\\d{4})", REGEX_FLAGS);

    /** Дата заголовка словесно — «20 ноября 2026». */
    private static final Pattern DATE_WORDS = Pattern.compile(
            "от\\s*(\\d{1,2})\\s+(январ[а-яё]*|феврал[а-яё]*|март[а-яё]*|"
                    + "апрел[а-яё]*|ма[а-яё]*|июн[а-яё]*|июл[а-яё]*|август[а-яё]*|"
                    + "сентябр[а-яё]*|октябр[а-яё]*|ноябр[а-яё]*|декабр[а-яё]*)"
                    + "(?:\\s+(\\d{4}))?",
            REGEX_FLAGS);

    /** Дата в формате дд.мм.гггг; нечитаемое значение — null. */
    private static final Pattern DATE_VALUE = Pattern.compile(
            "(\\d{1,2})[./](\\d{1,2})[./](\\d{4})");

    /**
     * Начало названия месяца — окончание не учитывается.
     *
     * «мар» стоит раньше «ма»: иначе «март» был бы принят за май.
     */
    private static final String[] MONTHS = {
            "янв", "фев", "мар", "апр", "ма", "июн",
            "июл", "авг", "сен", "окт", "ноя", "дек"
    };

    private ChecklistHeader() {
    }

    /** Номер заказа 1С из строки заголовка; нет номера — null. */
    static String orderNumber(String text) {

        if (text == null || text.isBlank()) {
            return null;
        }

        Matcher matcher = ORDER_NUMBER.matcher(text);

        return matcher.find() ? matcher.group(1) : null;
    }

    /** Дата заказа 1С из строки заголовка; нет даты — null. */
    static LocalDate orderDate(String text) {

        if (text == null || text.isBlank()) {
            return null;
        }

        Matcher digits = DATE_DIGITS.matcher(text);

        if (digits.find()) {
            return parseDate(digits.group(1));
        }

        Matcher words = DATE_WORDS.matcher(text);

        if (words.find()) {
            return parseMonthNameDate(
                    words.group(1), words.group(2), words.group(3)
            );
        }

        return null;
    }

    /**
     * Ячейка строки-заголовка заказа 1С.
     *
     * Заголовок узнаётся по слову «чек-лист», по подписи «заказ
     * покупателя №…», по номеру «№ 487» либо по дате «от 27 ноября
     * 2026». Признаки объединены, потому что при копировании таблицы
     * части заголовка расходятся по колонкам: строка собирается
     * целиком, и дата не теряется, когда номер уже найден в соседней
     * ячейке.
     */
    static boolean looksLikeOrderHeader(String text) {

        if (text == null || text.isBlank()) {
            return false;
        }

        String normalized = text
                .replace('\u00A0', ' ')
                .replaceAll("\\s+", " ")
                .trim()
                .toLowerCase(Locale.ROOT);

        return normalized.contains("чек-лист")
                || ORDER_NUMBER.matcher(text).find()
                || NUMBER_CELL.matcher(text).find()
                || DATE_DIGITS.matcher(text).find()
                || DATE_WORDS.matcher(text).find();
    }

    /** Дата в формате дд.мм.гггг; нечитаемое значение — null. */
    private static LocalDate parseDate(String value) {

        Matcher matcher = DATE_VALUE.matcher(value);

        if (!matcher.find()) {
            return null;
        }

        try {
            return LocalDate.of(
                    Integer.parseInt(matcher.group(3)),
                    Integer.parseInt(matcher.group(2)),
                    Integer.parseInt(matcher.group(1))
            );
        } catch (RuntimeException exception) {
            return null;
        }
    }

    /**
     * Дата, записанная словом: «20 ноября 2026».
     *
     * Месяц определяется по началу названия, поэтому «ноября»,
     * «ноябрю» и «ноябрь» читаются одинаково. Пустой год — не дата:
     * придумывать год программа не вправе.
     */
    private static LocalDate parseMonthNameDate(
            String day, String month, String year) {

        if (year == null || year.isBlank()) {
            return null;
        }

        String lower = month.toLowerCase(Locale.ROOT);

        Integer number = null;

        for (int i = 0; i < MONTHS.length; i++) {
            if (lower.startsWith(MONTHS[i])) {
                number = i + 1;
                break;
            }
        }

        if (number == null) {
            return null;
        }

        try {
            return LocalDate.of(
                    Integer.parseInt(year),
                    number,
                    Integer.parseInt(day)
            );
        } catch (RuntimeException exception) {
            return null;
        }
    }
}