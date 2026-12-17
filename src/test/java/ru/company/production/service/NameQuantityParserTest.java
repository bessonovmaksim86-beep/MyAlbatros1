package ru.company.production.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Количество ячеек из наименования позиции заказа.
 *
 * Проверяется пример из производства: у ДТМ3-10-1 перечисление
 * расстояний до точек измерения задаёт шестнадцать ячеек, и склад
 * обязан внести именно столько номеров.
 */
class NameQuantityParserTest {

    private static final String DTM3 =
            "Измеритель температуры многоточечный ДТМ3-10-1-16,00-0-16-00-1-0-0-0-100-3-I "
                    + "(расстояние до точек измерения: 0,8; 1,8; 2,8; 3,8; 4,8; 5,8; 6,8; "
                    + "7,8; 8,8; 9,8; 10,8; 11,8; 12,8; 13,8; 14,8; 15,8)";

    @Test
    @DisplayName("перечисление расстояний задаёт шестнадцать ячеек")
    void countsPointsOfMultiPointSensor() {
        assertEquals(16L, NameQuantityParser.count(
                DTM3, "расстояние до точек измерения", ";"
        ));
    }

    @Test
    @DisplayName("фраза ищется без учёта регистра")
    void ignoresCase() {
        assertEquals(16L, NameQuantityParser.count(
                DTM3, "Расстояние до точек измерения", ";"
        ));
    }

    @Test
    @DisplayName("закрывающая скобка обрывает перечисление")
    void stopsAtClosingBracket() {
        assertEquals(2L, NameQuantityParser.count(
                "Датчик (точки: 1; 2) исполнение 3; 4; 5",
                "точки",
                ";"
        ));
    }

    @Test
    @DisplayName("без фразы в наименовании количество не определено")
    void returnsZeroWithoutPhrase() {
        assertEquals(0L, NameQuantityParser.count(
                DTM3, "количество ячеек", ";"
        ));
    }

    @Test
    @DisplayName("без настройки фразы или разделителя количество не определено")
    void returnsZeroWithoutSetup() {
        assertEquals(0L, NameQuantityParser.count(DTM3, "", ";"));
        assertEquals(0L, NameQuantityParser.count(DTM3, "расстояние", ""));
        assertEquals(0L, NameQuantityParser.count(null, "расстояние", ";"));
    }

    @Test
    @DisplayName("пустые фрагменты перечисления не считаются")
    void ignoresEmptyParts() {
        assertEquals(2L, NameQuantityParser.count(
                "Датчик (точки: 1; ; 2; )", "точки", ";"
        ));
    }
}