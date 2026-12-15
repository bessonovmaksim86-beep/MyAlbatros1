package ru.company.production.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import ru.company.production.dto.OneCZnpImportRow;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Разбор реального текста, скопированного агентом из 1С.
 *
 * <p>Текст взят дословно из буфера обмена на живой базе: универсальный
 * отчёт «Заказы на производство» за период, скопированный целиком вместе
 * с шапкой, отборами и пустыми колонками группировок. Именно такой текст
 * приходит от агента, и именно на нём проверяется, что цепочка
 * «меню → период → копирование → разбор» доводит данные до очереди.
 *
 * <p>Отличие от файла Excel: у вставки нет имён листов и нет отступов
 * ячеек, поэтому уровни блоков восстанавливаются по строкам-ссылкам
 * «Заказ на производство NNN от дата».
 */
class OneCZnpImportParserPastedReportTest {

    private final OneCZnpImportParser parser = new OneCZnpImportParser();

    /** Шапка отчёта: её строки не должны стать позициями. */
    private static final String HEADER = String.join("\n",
            "\tЗаказы на производство\t",
            "\tПериод: 30.11.2026 - 01.12.2026\t",
            "\tПоказатели: Количество(Нач. остаток);\t",
            "\tГруппировки строк: Заказ на производство (Элементы);"
                    + " ЗаказНаПроизводство.Основной заказ на производство"
                    + " (Элементы); Номенклатура (Элементы);"
                    + " Характеристика номенклатуры (Элементы);\t",
            "\t\"Отборы:",
            "Заказ на производство.Дата  > 25.11.2026 0:00:00"
                    + " И < 01.12.2026 0:00:00;\"\t",
            "\t\t",
            "\tЗаказ на производство\tКоличество",
            "\tЗаказНаПроизводство.Основной заказ на производство"
                    + "\tНач. остаток",
            "\tНоменклатура\t",
            "\tХарактеристика номенклатуры\t",
            "\t\t"
    );

    @Test
    @DisplayName("Позиция с изделием читается из вставки универсального отчёта")
    void readsProductBlock() {

        String text = HEADER + "\n" + String.join("\n",
                "\tЗаказ на производство 00000009073 от 25.11.2026 10:20:56"
                        + "\t1,000",
                "\t\t1,000",
                "\tИзмеритель уровня многофункциональный  ДУУ4МА\t1,000",
                "\t\t1,000",
                "\t\t"
        );

        OneCZnpImportParser.ParsedZnpImport parsed = parser.parseText(text);

        assertEquals(1, parsed.rows().size(),
                "Один блок заказа — одна позиция");

        OneCZnpImportRow row = parsed.rows().get(0);

        assertEquals("00000009073", row.orderNumber(),
                "Номер заказа берётся из ссылки блока");
        assertEquals("Измеритель уровня многофункциональный  ДУУ4МА",
                row.productLabel(),
                "Изделие — строка между заказом и количеством");
        assertEquals(0, new BigDecimal("1.000").compareTo(row.quantity()),
                "Количество берётся из строки блока, а не из шапки");
    }

    @Test
    @DisplayName("Несколько заказов подряд дают несколько позиций")
    void readsSeveralBlocks() {

        String text = HEADER + "\n" + String.join("\n",
                "\tЗаказ на производство 00000009073 от 25.11.2026 10:20:56"
                        + "\t1,000",
                "\t\t1,000",
                "\tИзмеритель уровня многофункциональный  ДУУ4МА\t1,000",
                "\t\t1,000",
                "\t\t",
                "\tЗаказ на производство 00000009193 от 25.11.2026 10:28:18"
                        + "\t1,000",
                "\t\t1,000",
                "\tИзмеритель температуры многоканальный ДТМ3"
                        + " Исполнение 0\t1,000",
                "\t\t1,000",
                "\t\t"
        );

        OneCZnpImportParser.ParsedZnpImport parsed = parser.parseText(text);

        assertEquals(2, parsed.rows().size());
        assertEquals(2, parsed.uniqueOrderCount());

        assertEquals("00000009073", parsed.rows().get(0).orderNumber());
        assertEquals("00000009193", parsed.rows().get(1).orderNumber());
    }

    @Test
    @DisplayName("Родительский заказ восстанавливается по второй ссылке блока")
    void readsParentOrder() {

        String text = HEADER + "\n" + String.join("\n",
                "\tЗаказ на производство 00000009077 от 25.11.2026 11:19:55"
                        + "\t1,000",
                "\tЗаказ на производство 00000009076 от 25.11.2026 11:24:52"
                        + "\t1,000",
                "\tЭлемент чувствительный в сборе"
                        + " (Сборка закозонки 14мк)(слоеная .117)\t1,000",
                "\t\t1,000",
                "\t\t"
        );

        OneCZnpImportParser.ParsedZnpImport parsed = parser.parseText(text);

        assertEquals(1, parsed.rows().size());

        OneCZnpImportRow row = parsed.rows().get(0);

        assertEquals("00000009077", row.orderNumber(),
                "Первый заказ блока — сам заказ");
        assertEquals("00000009076", row.parentNumber(),
                "Вторая ссылка — заказ, в который он входит");
    }

    @Test
    @DisplayName("Шапка отчёта без позиций не выдаёт себя за заказы")
    void headerAloneGivesNoRows() {

        String text = HEADER;

        IllegalArgumentException exception = org.junit.jupiter.api.Assertions
                .assertThrows(IllegalArgumentException.class,
                        () -> parser.parseText(text));

        assertTrue(exception.getMessage().contains("не найдено")
                        || exception.getMessage().contains("номером заказа"),
                "Пустая шапка объясняется понятной причиной");
    }

    @Test
    @DisplayName("Строки шапки не попадают в позиции")
    void headerLinesAreNotPositions() {

        String text = HEADER + "\n" + String.join("\n",
                "\tЗаказ на производство 00000009073 от 25.11.2026 10:20:56"
                        + "\t1,000",
                "\t\t1,000",
                "\tИзмеритель уровня многофункциональный  ДУУ4МА\t1,000",
                "\t\t1,000",
                "\t\t"
        );

        OneCZnpImportParser.ParsedZnpImport parsed = parser.parseText(text);

        for (OneCZnpImportRow row : parsed.rows()) {
            assertFalse(row.productLabel().contains("Группировки строк"),
                    "Служебная строка шапки не становится изделием");
            assertFalse(row.productLabel().contains("Показатели"),
                    "Строка показателей не становится изделием");
        }
    }
}
