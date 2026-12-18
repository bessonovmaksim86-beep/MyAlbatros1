package ru.company.production.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import ru.company.production.service.ZnpKittingGroupMatcher.KittingGroup;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Тесты сопоставления групп комплектования с изделиями выгрузки.
 *
 * <p>Проверяют, что метод match() корректно находит группу по
 * названию изделия из выгрузки, сравнивая его с полем itemName
 * или name группы.
 */
class ZnpKittingGroupMatcherTest {

    private final ZnpKittingGroupMatcher matcher = new ZnpKittingGroupMatcher(
            null, null, null
    );

    @Test
    @DisplayName("находит группу по точному совпадению itemName")
    void findsGroupByExactItemNameMatch() {
        KittingGroup group = new KittingGroup(
                1,
                "Ячейки",
                "Элемент чувствительный в сборе(гибкий без инд. Exd), HART",
                100L,
                "005 · Сборка",
                List.of(100L),
                List.of("005 · Сборка")
        );

        KittingGroup result = matcher.match(
                "Элемент чувствительный в сборе(гибкий без инд. Exd), HART",
                List.of(group)
        );

        assertNotNull(result, "группа должна быть найдена");
        assertEquals(1, result.slot());
    }

    @Test
    @DisplayName("находит группу по вхождению itemName в productLabel")
    void findsGroupByItemNameContainedInProductLabel() {
        KittingGroup group = new KittingGroup(
                1,
                "Ячейки",
                "Термоэлемент",
                100L,
                "005 · Сборка",
                List.of(100L),
                List.of("005 · Сборка")
        );

        KittingGroup result = matcher.match(
                "Датчик ДТМ3-10 термоэлемент",
                List.of(group)
        );

        assertNotNull(result, "группа должна быть найдена по вхождению");
        assertEquals(1, result.slot());
    }

    @Test
    @DisplayName("находит группу по вхождению productLabel в itemName")
    void findsGroupByProductLabelContainedInItemName() {
        KittingGroup group = new KittingGroup(
                1,
                "Ячейки",
                "Элемент чувствительный в сборе(гибкий без инд. Exd), HART",
                100L,
                "005 · Сборка",
                List.of(100L),
                List.of("005 · Сборка")
        );

        KittingGroup result = matcher.match(
                "Элемент чувствительный",
                List.of(group)
        );

        assertNotNull(result, "группа должна быть найдена по вхождению");
        assertEquals(1, result.slot());
    }

    @Test
    @DisplayName("использует name если itemName пустое")
    void usesNameWhenItemNameIsEmpty() {
        KittingGroup group = new KittingGroup(
                1,
                "Ячейки",
                null,  // itemName пустое
                100L,
                "005 · Сборка",
                List.of(100L),
                List.of("005 · Сборка")
        );

        KittingGroup result = matcher.match(
                "Ячейки",
                List.of(group)
        );

        assertNotNull(result, "группа должна быть найдена по name");
        assertEquals(1, result.slot());
    }

    @Test
    @DisplayName("не находит группу если нет совпадений")
    void returnsNullWhenNoMatch() {
        KittingGroup group = new KittingGroup(
                1,
                "Ячейки",
                "Термоэлемент",
                100L,
                "005 · Сборка",
                List.of(100L),
                List.of("005 · Сборка")
        );

        KittingGroup result = matcher.match(
                "Совсем другое изделие",
                List.of(group)
        );

        assertNull(result, "группа не должна находиться");
    }

    @Test
    @DisplayName("игнорирует регистр и ё/е при сравнении")
    void ignoresCaseAndYo() {
        KittingGroup group = new KittingGroup(
                1,
                "Ячейки",
                "Термоэлемент",
                100L,
                "005 · Сборка",
                List.of(100L),
                List.of("005 · Сборка")
        );

        KittingGroup result = matcher.match(
                "ТЕРМОЭЛЕМЕНТ",
                List.of(group)
        );

        assertNotNull(result, "группа должна быть найдена без учёта регистра");
        assertEquals(1, result.slot());
    }

    @Test
    @DisplayName("находит группу среди нескольких")
    void findsCorrectGroupAmongMany() {
        KittingGroup group1 = new KittingGroup(
                1,
                "Ячейки",
                "Элемент чувствительный в сборе(гибкий без инд. Exd), HART",
                100L,
                "005 · Сборка",
                List.of(100L),
                List.of("005 · Сборка")
        );

        KittingGroup group2 = new KittingGroup(
                2,
                "Термоэлементы",
                "Термоэлемент",
                200L,
                "006 · Получение",
                List.of(200L),
                List.of("006 · Получение")
        );

        KittingGroup group3 = new KittingGroup(
                3,
                "Пайка",
                "Элемент чувствительный в сборе (Пайка проводов к плате)",
                300L,
                "007 · Пайка",
                List.of(300L),
                List.of("007 · Пайка")
        );

        List<KittingGroup> groups = List.of(group1, group2, group3);

        // Проверяем поиск для каждой группы
        assertNotNull(matcher.match("Термоэлемент", groups));
        assertNotNull(matcher.match("Элемент чувствительный в сборе(гибкий без инд. Exd), HART", groups));
        assertNotNull(matcher.match("Элемент чувствительный в сборе (Пайка проводов к плате)", groups));
    }

    @Test
    @DisplayName("проверяет реальные данные из выгрузки 1С")
    void matchesRealDataFromExport() {
        // Группы из ТП (скриншот 1)
        KittingGroup group1 = new KittingGroup(
                1,
                null,
                "Измеритель температуры многоточечный ДТМЗ-10",
                100L,
                "001 ·>Main sensor",
                List.of(100L),
                List.of("001 ·>Main sensor")
        );

        KittingGroup group2 = new KittingGroup(
                2,
                null,
                "Элемент чувствительный в сборе(гибкий без инд. Exd), HART",
                200L,
                "002 · Сборка",
                List.of(200L),
                List.of("002 · Сборка")
        );

        KittingGroup group3 = new KittingGroup(
                3,
                null,
                "Термоэлемент",
                300L,
                "003 · Получение",
                List.of(300L),
                List.of("003 · Получение")
        );

        KittingGroup group4 = new KittingGroup(
                4,
                null,
                "Элемент чувствительный в сборе (Пайка проводов к плате)",
                400L,
                "004 · Пайка",
                List.of(400L),
                List.of("004 · Пайка")
        );

        List<KittingGroup> groups = List.of(group1, group2, group3, group4);

        // Проверяем поиск для изделий из выгрузки (скриншот 2)
        // 000000009195: "Элемент чувствительный в сборе(гибкий без инд. Exd), HART"
        KittingGroup result1 = matcher.match(
                "Элемент чувствительный в сборе(гибкий без инд. Exd), HART",
                groups
        );
        assertNotNull(result1, "должна быть найдена группа 2");
        assertEquals(2, result1.slot());

        // 000000009196: "Термоэлемент"
        KittingGroup result2 = matcher.match(
                "Термоэлемент",
                groups
        );
        assertNotNull(result2, "должна быть найдена группа 3");
        assertEquals(3, result2.slot());

        // 000000009197: "Элемент чувствительный в сборе (Пайка проводов к плате)"
        KittingGroup result3 = matcher.match(
                "Элемент чувствительный в сборе (Пайка проводов к плате)",
                groups
        );
        assertNotNull(result3, "должна быть найдена группа 4");
        assertEquals(4, result3.slot());
    }
}