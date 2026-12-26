package ru.company.production.dto;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Подписи строки раздела «Комплектование ячеек по ЗНП».
 *
 * <p>Плоский список показывает в первой колонке номер ЗНП, а поле
 * внесения ячейки несёт подсказку прогресса: сколько номеров уже
 * вошло и сколько осталось до требования наименования изделия.
 * Проверки держат формулировки, которые видит кладовщик.
 */
class KittingZnpOperationRowTest {

    private static final LocalDate DATE = LocalDate.of(2026, 12, 20);

    /** Строка с требованием наименования: шестнадцать ячеек. */
    private static KittingZnpOperationRow row(long attached,
                                              Long requiredCells) {
        return new KittingZnpOperationRow(
                1L,
                "Комплектование ЯПР99",
                "ЗНП-2026-00000009086",
                "ЗП-2026-005",
                DATE,
                false,
                null,
                false,
                null,
                true,
                cellNumbers(attached),
                List.of("ЯПР99"),
                "ЯПР99",
                requiredCells,
                false
        );
    }

    private static List<String> cellNumbers(long count) {
        List<String> numbers = new java.util.ArrayList<>();

        for (long index = 0; index < count; index++) {
            numbers.add("5102000" + (index + 1));
        }

        return numbers;
    }

    @Test
    @DisplayName("номер заказа покупателя подписывается отдельной колонкой")
    void orderLabelFallsBackToDash() {
        assertEquals("ЗП-2026-005", row(0, 16L).orderLabel());

        KittingZnpOperationRow withoutOrder = new KittingZnpOperationRow(
                1L, "Комплектование", "ЗНП-1", null, DATE, false, null,
                false, null, true, List.of(), List.of(), "", null, false);

        assertEquals("—", withoutOrder.orderLabel());
    }

    @Test
    @DisplayName("до первого внесения поле предлагает ячейку")
    void placeholderBeforeFirstCell() {
        assertEquals("Ячейка: 9 цифр", row(0, 16L).attachPlaceholder());
    }

    @Test
    @DisplayName("после внесения поле показывает прогресс по наименованию")
    void placeholderCountsAttachedAndRemaining() {
        assertEquals("Внесено 3 из 16, осталось 13",
                row(3, 16L).attachPlaceholder());
    }

    @Test
    @DisplayName("без требования наименования поле просит ещё ячейку")
    void placeholderWithoutNameRequirement() {
        assertEquals("Ещё ячейка: 9 цифр", row(3, null).attachPlaceholder());
    }

    @Test
    @DisplayName("требование наименования: сколько ячеек осталось")
    void remainingCountsDownToZero() {
        assertEquals(13L, row(3, 16L).remaining());
        assertEquals(0L, row(16, 16L).remaining());
        assertEquals(0L, row(20, 16L).remaining());
    }

    @Test
    @DisplayName("подпись прогресса под полем ввода")
    void progressLabelShowsAttachedAndRemaining() {
        assertEquals("Внесено: 3 из 16 · осталось: 13",
                row(3, 16L).attachProgressLabel());
        assertEquals("Внесено: 16 из 16 · осталось: 0",
                row(16, 16L).attachProgressLabel());
    }

    @Test
    @DisplayName("без требования наименования прогресс показывает только факт")
    void progressLabelWithoutNameRequirement() {
        assertEquals("Внесено: 3", row(3, null).attachProgressLabel());
        assertEquals("", row(0, null).attachProgressLabel());
    }
}