package ru.company.production.dto;

/**
 * Единица показа работы в распределении: над чем именно мастер ставит
 * исполнителя.
 *
 * Основание строки определяет слово: выпуск и заказ покупателя подписаны
 * серийным номером датчика, групповой ЗНП — номером ячейки, внесённым
 * складом, а групповой заказ на приборы — номером прибора. Надпись обязана
 * идти от основания, а не быть одной на весь экран: «7 датч.» над семью
 * ячейками противоречит раскрытию строки, и мастер перестаёт доверять
 * любой цифре в таблице.
 */
public enum DistributionUnit {

    SENSOR("датчик", "датч.", "датчиков"),
    CELL("ячейка", "яч.", "ячеек"),
    DEVICE("прибор", "приб.", "приборов");

    private final String noun;
    private final String shortLabel;
    private final String genitivePlural;

    DistributionUnit(String noun, String shortLabel, String genitivePlural) {
        this.noun = noun;
        this.shortLabel = shortLabel;
        this.genitivePlural = genitivePlural;
    }

    /** Наименование одного изделия: «ячейка». */
    public String noun() {
        return noun;
    }

    /** Короткая подпись объёма строки: «яч.». */
    public String shortLabel() {
        return shortLabel;
    }

    /** Родительный падеж множественного числа: «нет ячеек». */
    public String genitivePlural() {
        return genitivePlural;
    }
}
