package ru.company.production.service;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.Month;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Правило периода отчёта 1С: как из слова получить две даты.
 *
 * <p>Зачем правило, а не даты. Форма отчёта в 1С берёт период из
 * сохранённой настройки, и без подстановки она каждый раз строит
 * отчёт за ту дату, которая была записана в настройку: диспетчер
 * получил бы вчерашние заказы, нажав кнопку сегодня. Даты в каталоге
 * устарели бы на следующий день, поэтому администратор описывает
 * период словами, а даты считает программа в момент нажатия кнопки.
 *
 * <p>Правило — одно слово или пара «начало|конец»:
 *
 * <pre>
 *   месяц          с первого числа текущего месяца по сегодня
 *   неделя         с понедельника по сегодня
 *   -7д            последние семь дней
 *   сегодня        только сегодняшний день
 *   01.12.2026|10.12.2026   явный промежуток
 * </pre>
 *
 * <p>Пустое правило — «период не трогать»: отчёт строится за тот
 * период, который сохранён в его настройке 1С.
 */
public final class OneCReportPeriod {

    /** Формат, который понимает 1С в поле даты: 10.12.2026. */
    private static final DateTimeFormatter ONEC_DATE =
            DateTimeFormatter.ofPattern("dd.MM.uuuu");

    /**
     * Разбор даты с проверкой существования дня: 31.02.2026 должен
     * быть отказом, а не незаметным переносом на март.
     */
    private static final DateTimeFormatter INPUT_DATE =
            DateTimeFormatter.ofPattern("dd.MM.uuuu")
                    .withResolverStyle(ResolverStyle.STRICT);

    /**
     * Признак даты: сама проверка существования дня остаётся за
     * {@link #INPUT_DATE}, а образец только отсекает посторонний текст
     * до разбора.
     */
    private static final Pattern DATE_INPUT =
            Pattern.compile("^\\d{1,2}\\.\\d{1,2}\\.\\d{4}$");

    /** «-7д»: столько дней назад. */
    private static final Pattern DAYS_BACK =
            Pattern.compile("^-?(\\d{1,4})\\s*(д|дней|дня|d|days?)?$");

    /** Начало месяца: «месяц», «month», «этот месяц». */
    private static final Pattern MONTH_START =
            Pattern.compile("^(месяц|этот\\s+месяц|current\\s+month|month)$");

    /** Начало недели: «неделя», «week», «эта неделя». */
    private static final Pattern WEEK_START =
            Pattern.compile("^(неделя|эта\\s+неделя|current\\s+week|week)$");

    /** Начало квартала. */
    private static final Pattern QUARTER_START =
            Pattern.compile("^(квартал|этот\\s+квартал|quarter)$");

    /** Начало года. */
    private static final Pattern YEAR_START =
            Pattern.compile("^(год|этот\\s+год|year)$");

    /** Прошлый месяц: с его первого по последнее число. */
    private static final Pattern LAST_MONTH =
            Pattern.compile("^(прошлый\\s+месяц|last\\s+month)$");

    /** Прошлая неделя: с понедельника по воскресенье. */
    private static final Pattern LAST_WEEK =
            Pattern.compile("^(прошлая\\s+неделя|last\\s+week)$");

    /**
     * Что понимает программа; текст попадает в отказ и в подсказку
     * администратору, поэтому слова перечислены одним местом.
     */
    private static final String HELP =
            "месяц, неделя, квартал, год, прошлый месяц, прошлая неделя, "
                    + "-7д, сегодня, вчера или дата (01.12.2026)";

    /**
     * Даты периода в формате 1С; {@code null}, если правило не задано.
     *
     * @param rule  правило из каталога отчётов
     * @param today дата, от которой считается период
     * @throws IllegalArgumentException правило непонятное
     */
    public static String[] resolve(String rule, LocalDate today) {

        String value = rule == null ? "" : rule.trim();

        if (value.isEmpty()) {
            return null;
        }

        String[] parts = value.split("\\|", -1);

        LocalDate from = resolvePart(parts[0], today);
        LocalDate to = parts.length > 1 && !parts[1].trim().isEmpty()
                ? resolvePart(parts[1], today)
                : defaultEnd(parts[0], today);

        if (to.isBefore(from)) {
            throw new IllegalArgumentException(
                    "Период отчёта перевёрнут: начало «" + parts[0].trim()
                            + "» позже конца. Поменяйте части местами."
            );
        }

        return new String[]{ONEC_DATE.format(from), ONEC_DATE.format(to)};
    }

    /**
     * Проверка правила без результата: нужна, чтобы опечатка
     * всплыла в админке, а не после нажатия кнопки диспетчером.
     */
    public static void validate(String rule, LocalDate today) {
        resolve(rule, today);
    }

    /**
     * Конец периода, когда администратор задал только начало.
     *
     * Для «вчера» ожидаемо взять тот же день, а не сегодняшний:
     * иначе фраза «вчера» превратилась бы в промежуток «вчера —
     * сегодня».
     */
    private static LocalDate defaultEnd(String part, LocalDate today) {

        String value = normalize(part);

        if (isYesterday(value)) {
            return today.minusDays(1);
        }

        Matcher lastMonth = LAST_MONTH.matcher(value);

        if (lastMonth.matches()) {
            return today.minusMonths(1).withDayOfMonth(
                    today.minusMonths(1).lengthOfMonth());
        }

        Matcher lastWeek = LAST_WEEK.matcher(value);

        if (lastWeek.matches()) {
            return today.minusWeeks(1)
                    .with(DayOfWeek.SUNDAY);
        }

        Matcher date = DATE_INPUT.matcher(value);

        if (date.matches()) {
            return LocalDate.parse(value, INPUT_DATE);
        }

        return today;
    }

    /** Одна часть правила — одна дата. */
    private static LocalDate resolvePart(String part, LocalDate today) {

        String value = normalize(part);

        if (value.isEmpty()) {
            throw new IllegalArgumentException(
                    "В периоде отчёта не хватает начала. Можно: " + HELP
            );
        }

        if (value.equals("сегодня") || value.equals("today")) {
            return today;
        }

        if (isYesterday(value)) {
            return today.minusDays(1);
        }

        if (MONTH_START.matcher(value).matches()) {
            return today.withDayOfMonth(1);
        }

        if (WEEK_START.matcher(value).matches()) {
            return today.with(DayOfWeek.MONDAY);
        }

        if (QUARTER_START.matcher(value).matches()) {
            Month first = Month.of(((today.getMonthValue() - 1) / 3) * 3 + 1);

            return LocalDate.of(today.getYear(), first, 1);
        }

        if (YEAR_START.matcher(value).matches()) {
            return LocalDate.of(today.getYear(), 1, 1);
        }

        if (LAST_MONTH.matcher(value).matches()) {
            return today.minusMonths(1).withDayOfMonth(1);
        }

        if (LAST_WEEK.matcher(value).matches()) {
            return today.minusWeeks(1).with(DayOfWeek.MONDAY);
        }

        Matcher days = DAYS_BACK.matcher(value);

        if (days.matches()) {
            return today.minusDays(Long.parseLong(days.group(1)));
        }

        try {
            return LocalDate.parse(value, INPUT_DATE);
        } catch (DateTimeParseException ignored) {
            // Ниже общий отказ со списком понятных слов.
        }

        throw new IllegalArgumentException(
                "Не понимаю часть периода «" + part.trim() + "». Можно: "
                        + HELP
                        + ". Части разделяются вертикальной чертой: "
                        + "месяц|сегодня"
        );
    }

    /** Приведение к сравнимому виду: нижний регистр, одна пробел-строка. */
    private static String normalize(String part) {

        return part == null
                ? ""
                : part.trim().toLowerCase(Locale.ROOT)
                        .replaceAll("\\s+", " ");
    }

    private static boolean isYesterday(String normalized) {

        return normalized.equals("вчера") || normalized.equals("yesterday");
    }

    private OneCReportPeriod() {
    }
}
