package ru.company.production.dto;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * Позиция выгрузки «Поступление товаров и услуг» (1С: УПП 1.3).
 *
 * Единица обмена: одна запись = один блок выгрузки, то есть одна
 * позиция документа поступления. Реквизиты берутся из строк блока,
 * а не из колонок: выгрузка печатает позицию вертикально.
 *
 * @param lineNo        номер строки листа, где начинается блок, — по
 *                      нему диспетчер находит позицию в файле
 * @param documentTitle строка самого документа («Поступление товаров
 *                      и услуг 00000002262 от 01.11.2017 16:16:26») —
 *                      уходит в примечание созданного документа
 * @param productName   наименование, марка, тип продукции
 * @param quantity      количество по документу (по модулю)
 * @param supplier      написание поставщика из выгрузки
 * @param docNumber     номер товарной накладной
 * @param docDate       дата товарной накладной
 * @param changeNumber  номер изменения из выгрузки
 * @param noDocument    в блоке нет товарной накладной: приход из
 *                      переработки печатается без неё, и по такому
 *                      блоку склад принимает только ячейку или
 *                      подсборку — комплектующую без сопроводительного
 *                      документа на входной контроль не оформляют
 */
public record OneCOrderRow(
        int lineNo,
        String documentTitle,
        String productName,
        BigDecimal quantity,
        String supplier,
        String docNumber,
        LocalDate docDate,
        String changeNumber,
        boolean noDocument
) {

    /** Позиция с накладной: общий случай приходной выгрузки. */
    public OneCOrderRow(int lineNo,
                        String documentTitle,
                        String productName,
                        BigDecimal quantity,
                        String supplier,
                        String docNumber,
                        LocalDate docDate,
                        String changeNumber) {

        this(lineNo, documentTitle, productName, quantity, supplier,
                docNumber, docDate, changeNumber, false);
    }

    /**
     * Несёт ли строка подсказку «Подсборка …».
     *
     * Строка вида «Подсборка ЯК10 468347.009» однозначно говорит, что
     * поступили подсборки, а не готовые ячейки: вид определяется без
     * участия диспетчера.
     */
    public boolean subassemblyHint() {
        return containsSubassembly(productName);
    }

    private static boolean containsSubassembly(String value) {
        return value != null
                && value.toLowerCase().contains("подсборка");
    }
}
