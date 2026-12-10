package ru.company.production.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Правило периода отчёта: слово превращается в две даты.
 *
 * <p>Почему правило, а не даты в каталоге: даты, сохранённые вчера,
 * на следующий день означают уже другой период. Диспетчер нажал бы
 * кнопку и получил отчёт за прошлые сутки — молча, без ошибки. Поэтому
 * каталог хранит слово, а даты считаются в момент нажатия.
 *
 * <p>Дата в тестах фиксирована: проверяется не «сегодня», а правило
 * пересчёта, и тест не должен ломаться в первое число месяца.
 */
class OneCReportPeriodTest {

    /** Четверг, середина месяца — удобно и для недели, и для месяца. */
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 10);

    @Test
    @DisplayName("Пустое правило — период не трогаем")
    void emptyRuleMeansNoPeriod() {

        assertNull(OneCReportPeriod.resolve(null, TODAY));
        assertNull(OneCReportPeriod.resolve("   ", TODAY));
    }

    @Test
    @DisplayName("Сегодня и вчера — один день")
    void resolvesSingleDays() {

        assertArrayEquals(new String[]{"10.12.2026", "10.12.2026"},
                OneCReportPeriod.resolve("сегодня", TODAY));

        assertArrayEquals(new String[]{"09.12.2026", "09.12.2026"},
                OneCReportPeriod.resolve("вчера", TODAY));
    }

    @Test
    @DisplayName("«-7д» — от семи дней назад до сегодня")
    void resolvesDaysBack() {

        assertArrayEquals(new String[]{"03.12.2026", "10.12.2026"},
                OneCReportPeriod.resolve("-7д", TODAY));

        assertArrayEquals(new String[]{"03.12.2026", "10.12.2026"},
                OneCReportPeriod.resolve("7 дней", TODAY));
    }

    @Test
    @DisplayName("Месяц — с первого числа по сегодня")
    void resolvesCurrentMonth() {

        assertArrayEquals(new String[]{"01.12.2026", "10.12.2026"},
                OneCReportPeriod.resolve("месяц", TODAY));

        assertArrayEquals(new String[]{"01.12.2026", "10.12.2026"},
                OneCReportPeriod.resolve("этот месяц", TODAY));
    }

    @Test
    @DisplayName("Неделя начинается с понедельника")
    void resolvesCurrentWeek() {

        assertArrayEquals(new String[]{"07.12.2026", "10.12.2026"},
                OneCReportPeriod.resolve("неделя", TODAY));
    }

    @Test
    @DisplayName("Квартал и год начинаются с первого числа")
    void resolvesQuarterAndYear() {

        assertArrayEquals(new String[]{"01.10.2026", "10.12.2026"},
                OneCReportPeriod.resolve("квартал", TODAY));

        assertArrayEquals(new String[]{"01.01.2026", "10.12.2026"},
                OneCReportPeriod.resolve("год", TODAY));
    }

    @Test
    @DisplayName("Прошлый месяц — целиком, до последнего дня")
    void resolvesLastMonthInFull() {

        assertArrayEquals(new String[]{"01.11.2026", "30.11.2026"},
                OneCReportPeriod.resolve("прошлый месяц", TODAY));

        assertArrayEquals(new String[]{"01.02.2026", "28.02.2026"},
                OneCReportPeriod.resolve("прошлый месяц",
                        LocalDate.of(2026, 3, 5)),
                "февраль не должен превращаться в 30-е число");
    }

    @Test
    @DisplayName("Прошлая неделя — с понедельника по воскресенье")
    void resolvesLastWeekInFull() {

        assertArrayEquals(new String[]{"30.11.2026", "06.12.2026"},
                OneCReportPeriod.resolve("прошлая неделя", TODAY));
    }

    @Test
    @DisplayName("Точные даты задаются через черту")
    void resolvesExplicitDates() {

        assertArrayEquals(new String[]{"01.12.2026", "10.12.2026"},
                OneCReportPeriod.resolve("01.12.2026|10.12.2026", TODAY));

        assertArrayEquals(new String[]{"01.12.2026", "01.12.2026"},
                OneCReportPeriod.resolve("01.12.2026", TODAY),
                "одна дата — период из одного дня");
    }

    @Test
    @DisplayName("Несуществующий день отклоняется, а не переносится")
    void refusesImpossibleDate() {

        assertThrows(IllegalArgumentException.class,
                () -> OneCReportPeriod.resolve("31.02.2026", TODAY));
    }

    @Test
    @DisplayName("Перевёрнутый период отклоняется")
    void refusesReversedPeriod() {

        IllegalArgumentException exception = assertThrows(
                IllegalArgumentException.class,
                () -> OneCReportPeriod.resolve(
                        "10.12.2026|01.12.2026", TODAY));

        assertTrue(exception.getMessage().contains("10.12.2026"),
                "отказ обязан показывать, что именно перепутано: "
                        + exception.getMessage());
    }

    @Test
    @DisplayName("Непонятное правило отклоняется со списком допустимых")
    void refusesUnknownRule() {

        IllegalArgumentException exception = assertThrows(
                IllegalArgumentException.class,
                () -> OneCReportPeriod.resolve("позавчера", TODAY));

        assertTrue(exception.getMessage().contains("Можно"),
                "отказ обязан перечислять допустимые правила: "
                        + exception.getMessage());
        assertTrue(exception.getMessage().contains("-7д"),
                "в списке нет самого частого правила: "
                        + exception.getMessage());
    }

    @Test
    @DisplayName("Проверка при сохранении пропускает правильные правила")
    void validateAcceptsKnownRules() {

        assertDoesNotThrow(() -> OneCReportPeriod.validate("месяц", TODAY));
        assertDoesNotThrow(() -> OneCReportPeriod.validate("-7д", TODAY));
        assertDoesNotThrow(() -> OneCReportPeriod.validate(
                "01.12.2026|10.12.2026", TODAY));
        assertDoesNotThrow(() -> OneCReportPeriod.validate(null, TODAY));
        assertDoesNotThrow(() -> OneCReportPeriod.validate("  ", TODAY));
    }

    @Test
    @DisplayName("Даты выводятся в формате 1С")
    void formatsAsOneCDates() {

        String[] period = OneCReportPeriod.resolve("сегодня", TODAY);

        assertEquals(2, period.length);
        assertEquals("10.12.2026", period[0]);
        assertEquals("10.12.2026", period[1]);
    }
}
