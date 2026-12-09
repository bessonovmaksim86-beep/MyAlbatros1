package ru.company.production.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import ru.company.production.entity.Operation;
import ru.company.production.entity.OperationName;
import ru.company.production.entity.TechProcessOperation;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Операции вне цепочки маршрута.
 *
 * Технолог вправе начать маршрут несколькими операциями и закончить
 * несколькими, но не вправе оставить операцию, которая ничем не
 * связана с остальными: она не входит ни в один путь маршрута, и
 * выпуск по такому техпроцессу идёт некомплектно. Проверка одна для
 * сохранения техпроцесса и для назначения маршрута позиции заказа,
 * поэтому правило проверяют напрямую.
 */
class TechProcessRouteIntegrityTest {

    @Test
    @DisplayName("цепочка операций — ошибок нет")
    void chain() {
        TechProcessOperation first = node("Комплектование");
        TechProcessOperation second = node("Лакирование");
        TechProcessOperation third = node("Контроль");

        dependsOn(second, first);
        dependsOn(third, second);

        assertTrue(TechProcessService.detachedOperationNames(
                List.of(first, second, third)).isEmpty());
    }

    @Test
    @DisplayName("одна операция без связей — это весь маршрут")
    void singleOperation() {
        assertTrue(TechProcessService.detachedOperationNames(
                List.of(node("Монтаж"))).isEmpty());
    }

    @Test
    @DisplayName("стартовые и конечные операции без одной стороны допустимы")
    void startsAndEnds() {
        TechProcessOperation first = node("Получение комплектации");
        TechProcessOperation second = node("Сборка");
        TechProcessOperation third = node("Контроль");
        TechProcessOperation fourth = node("Передача на склад");

        dependsOn(second, first);
        dependsOn(third, second);
        dependsOn(fourth, second);

        assertTrue(TechProcessService.detachedOperationNames(
                List.of(first, second, third, fourth)).isEmpty());
    }

    @Test
    @DisplayName("операция без входа и выхода — ошибка маршрута")
    void detachedOperation() {
        TechProcessOperation first = node("Комплектование");
        TechProcessOperation second = node("Лакирование");
        TechProcessOperation stray = node("Получение комплектации ЦН");

        dependsOn(second, first);

        assertEquals(
                List.of("«Получение комплектации ЦН»"),
                TechProcessService.detachedOperationNames(
                        List.of(first, second, stray))
        );
    }

    @Test
    @DisplayName("оторванная ветвь из двух операций — ошибка маршрута")
    void detachedBranch() {
        TechProcessOperation first = node("Сборка");
        TechProcessOperation second = node("Контроль");
        TechProcessOperation strayFirst = node("Маркировка");
        TechProcessOperation straySecond = node("Упаковка");

        dependsOn(second, first);
        dependsOn(straySecond, strayFirst);

        List<String> detached = TechProcessService.detachedOperationNames(
                List.of(first, second, strayFirst, straySecond));

        assertEquals(
                List.of("«Маркировка»", "«Упаковка»"),
                detached
        );
    }

    @Test
    @DisplayName("несколько стартовых операций в одном маршруте — не ошибка")
    void parallelStarts() {
        TechProcessOperation first = node("Получение комплектации");
        TechProcessOperation second = node("Заготовка корпуса");
        TechProcessOperation third = node("Сборка");

        dependsOn(third, first, second);

        assertTrue(TechProcessService.detachedOperationNames(
                List.of(first, second, third)).isEmpty());
    }

    /* Узел маршрута с подписью операции из справочника. */
    private static TechProcessOperation node(String name) {
        OperationName operationName = new OperationName();
        operationName.setName(name);

        Operation operation = new Operation();
        operation.setOperationName(operationName);

        TechProcessOperation node = new TechProcessOperation();
        node.setOperation(operation);

        return node;
    }

    private static void dependsOn(
            TechProcessOperation node,
            TechProcessOperation... predecessors
    ) {
        Set<TechProcessOperation> links = new LinkedHashSet<>();
        links.addAll(List.of(predecessors));
        node.setPredecessors(links);
    }
}
