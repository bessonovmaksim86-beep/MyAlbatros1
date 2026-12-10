package ru.company.production.dto;

import java.util.List;

/**
 * Строка предпросмотра смены техпроцесса: одна операция маршрута.
 *
 * Строки строятся для объединения «текущий маршрут + новый маршрут», а
 * не для каждого по отдельности: администратору важно видеть операцию
 * один раз и понимать её судьбу, а не сверять два списка глазами.
 *
 * Счётчики показывают, сколько экземпляров заказа уже проведено и
 * сколько строк плана вообще заведено. Обе цифры нужны рядом: «проведено
 * 3 из 24» говорит, что операция в работе, а «проведено 24 из 24» — что
 * она закрыта целиком и снимать её нельзя.
 *
 * @param operationId    идентификатор операции справочника
 * @param operationName  наименование операции
 * @param operationType  тип операции (комплектование, приёмка и т. п.)
 * @param unitName       подразделение-исполнитель
 * @param inCurrentRoute операция есть в текущем маршруте заказа
 * @param inNewRoute     операция есть в выбранном новом маршруте
 * @param plannedRows    сколько строк плана заведено по операции
 * @param doneRows       сколько строк уже проведено
 * @param state          что произойдёт с операцией при выполнении
 */
public record RouteOperationChange(
        Long operationId,
        String operationName,
        String operationType,
        String unitName,
        boolean inCurrentRoute,
        boolean inNewRoute,
        long plannedRows,
        long doneRows,
        RouteOperationState state
) {

    /** Проведена ли по операции хоть одна работа. */
    public boolean hasDoneWork() {
        return doneRows > 0;
    }

    /** Заведён ли по операции план. */
    public boolean hasPlan() {
        return plannedRows > 0;
    }

    /**
     * Предупреждение строки: текст, который администратор обязан
     * прочитать, либо null, если операция безопасна.
     */
    public String getWarning() {
        if (state == RouteOperationState.KEPT_DONE) {
            return "Работа уже проведена — строки сохранятся как есть";
        }

        if (state == RouteOperationState.REMOVED) {
            return "Работа снимется с плана, хотя проведена не полностью";
        }

        return null;
    }

    /**
     * Наименование с подразделением — как в подписях операций маршрута
     * (см. ProductionOrderService#buildOperationLabel): одно и то же
     * имя операции встречается у разных цехов, и без подразделения
     * администратор не отличил бы их в таблице.
     */
    public String getLabel() {
        if (unitName == null || unitName.isBlank()) {
            return operationName;
        }

        return operationName + " — " + unitName;
    }

    /** Короткая подпись для перечня операций нового маршрута. */
    public String getShortLabel() {
        String base = operationName == null || operationName.isBlank()
                ? "Без названия"
                : operationName;

        return operationType == null || operationType.isBlank()
                ? base
                : base + " (" + operationType + ")";
    }
}
