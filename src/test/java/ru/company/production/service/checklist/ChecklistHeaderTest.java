package ru.company.production.service.checklist;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Реквизиты заголовка чек-листа.
 *
 * Разбор общий для файла и вставки из Б24, поэтому проверяется здесь
 * отдельно от парсеров: от него зависит дата заказа в карточке —
 * подмена её сегодняшним числом обнаруживается только сверкой с
 * документом 1С.
 */
class ChecklistHeaderTest {

    @Test
    @DisplayName("Номер и дата — словесный месяц")
    void readsWordsDate() {

        String header = "Чек-лист приборов по заказу покупателя № 487"
                + " от 27 ноября 2026";

        assertEquals("487", ChecklistHeader.orderNumber(header));
        assertEquals(
                LocalDate.of(2026, 11, 27),
                ChecklistHeader.orderDate(header)
        );
    }

    @Test
    @DisplayName("Номер и дата — числовая дата")
    void readsDigitsDate() {

        String header = "Чек-лист датчиков по заказу покупателя № 470"
                + " от 03.12.2026";

        assertEquals("470", ChecklistHeader.orderNumber(header));
        assertEquals(
                LocalDate.of(2026, 12, 3),
                ChecklistHeader.orderDate(header)
        );
    }

    @Test
    @DisplayName("Год отсутствует — номер есть, дата не выдумывается")
    void monthWithoutYearIsNotADate() {

        String header = "Чек-лист приборов по заказу покупателя № 501"
                + " от 20 ноября";

        assertEquals("501", ChecklistHeader.orderNumber(header));
        assertNull(ChecklistHeader.orderDate(header));
    }

    @Test
    @DisplayName("Части заголовка в разных ячейках склеиваются")
    void partsOfHeaderInSeparateCells() {

        assertTrue(ChecklistHeader.looksLikeOrderHeader(
                "Чек-лист приборов по заказу покупателя"));
        assertTrue(ChecklistHeader.looksLikeOrderHeader("№ 487"));
        assertTrue(ChecklistHeader.looksLikeOrderHeader("от 27 ноября 2026"));
    }

    @Test
    @DisplayName("Строка позиции за заголовок не принимается")
    void itemRowIsNotAHeader() {

        assertFalse(ChecklistHeader.looksLikeOrderHeader(
                "1\tСигнализатор СУР-16-GAP-150, 1 шт"));
    }
}