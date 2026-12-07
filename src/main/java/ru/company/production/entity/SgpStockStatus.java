package ru.company.production.entity;

/**
 * Жизненный цикл позиции на складе ГП (СГП).
 *
 * ON_STOCK — числится на складе, свободна (можно перенести в состав ЗП, выдать
 * под систему или отгрузить как отдельную единицу).
 * ISSUED_TO_SYSTEM — выдана складом СГП под систему (комплектование/получение).
 * IN_ORDER — вошла в состав заказа покупателя (ЗП).
 */
public enum SgpStockStatus {
    ON_STOCK("Числится на СГП"),
    ISSUED_TO_SYSTEM("Выдана под систему"),
    IN_ORDER("Вошла в состав ЗП");

    private final String title;

    SgpStockStatus(String title) {
        this.title = title;
    }

    public String getTitle() {
        return title;
    }
}
