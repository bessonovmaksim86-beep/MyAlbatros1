package ru.company.production.dto;

/**
 * Операция маршрута заказа в подписи без её судьбы.
 *
 * Нужна странице выбора нового маршрута: администратор меняет маршрут,
 * уже видя, какие работы у заказа есть сейчас и сколько из них проведено.
 * Судьба операции (что с ней станет) появляется только в предпросмотре,
 * где известен второй маршрут, — здесь сравнивать ещё не с чем.
 *
 * @param operationName наименование операции
 * @param operationType тип операции (комплектование, приёмка и т. п.)
 * @param unitName      подразделение-исполнитель
 * @param plannedRows   сколько строк плана заведено по операции
 * @param doneRows      сколько из них проведено
 * @param kitting       относится ли операция к комплектованию заказа
 */
public record RouteOperationBrief(
        String operationName,
        String operationType,
        String unitName,
        long plannedRows,
        long doneRows,
        boolean kitting
) {

    /** Заведён ли по операции план. */
    public boolean hasPlan() {
        return plannedRows > 0;
    }

    /** Проведена ли по операции хоть одна работа. */
    public boolean hasDoneWork() {
        return doneRows > 0;
    }

    /** Подпись счётчиков: «план 24 · проведено 3». */
    public String getCounters() {
        if (plannedRows == 0) {
            return "план не заведен";
        }

        return "план " + plannedRows + " · проведено " + doneRows;
    }
}
