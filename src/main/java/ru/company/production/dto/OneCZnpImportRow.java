package ru.company.production.dto;

import java.math.BigDecimal;

/**
 * Строка заказа на производство, извлечённая из выгрузки отчёта
 * «Заказы на производство» (1С: УПП 1.3).
 *
 * Единица обмена: одна запись = один заказ (ЗНП или ЗП) из листа.
 * Реквизиты блока берутся из разных строк группировки отчёта
 * (Номер → Основной заказ → Спецификация → Характеристика →
 * Дополнительное описание), поэтому запись собирает их воедино.
 *
 * @param orderNumber   номер заказа в 1С («0000007711»)
 * @param parentNumber  номер основного (родительского) заказа; null,
 *                      если блок не содержит строку «Заказ на
 *                      производство … от …» — то есть заказ верхнего
 *                      уровня
 * @param productLabel  спецификация: наименование и обозначение
 *                      изделия («Блок комбинированный БУЭП-2
 *                      468369.012-01-КС»); null, если уровень пуст
 * @param changeLabel   характеристика номенклатуры («Изм.7»,
 *                      «(-7;-8;-pos.45)Лит.2»); null если пусто
 * @param extraLabel    дополнительное описание номенклатуры; 1С
 *                      печатает «Нет», когда описания нет
 * @param quantity      количество (колонка «Приход»)
 * @param lineNo        номер строки листа — для разбора ошибок
 */
public record OneCZnpImportRow(
        String orderNumber,
        String parentNumber,
        String productLabel,
        String changeLabel,
        String extraLabel,
        BigDecimal quantity,
        int lineNo
) {

    /**
     * Похож ли заказ на групповой по признаку количества.
     *
     * Диспетчер называет явным признаком группового заказа количество
     * больше единицы: заказ на комплект внутри одного датчика
     * выпускается в одном экземпляре, а группа ячеек или подсборок
     * заявляется сразу множеством.
     */
    public boolean quantitySuggestsGroup() {
        return quantity != null && quantity.compareTo(BigDecimal.ONE) > 0;
    }

    /**
     * Несёт ли блок подсказку «Подсборка …».
     *
     * Строка вида «Подсборка ЯК10 468347.009» однозначно говорит, что
     * заказан выпуск подсборок, то есть это групповой ЗНП на
     * изготовление ячеек из подсборок — вид определяется без участия
     * диспетчера.
     */
    public boolean subassemblyHint() {
        return containsSubassembly(productLabel)
                || containsSubassembly(extraLabel);
    }

    private static boolean containsSubassembly(String value) {
        return value != null
                && value.toLowerCase().contains("подсборка");
    }
}
