package ru.company.production.dto;

import java.util.List;
import java.util.Objects;

/**
 * Предпросмотр смены техпроцесса заказа на производство.
 *
 * Смена маршрута у заказа, по которому уже идут работы, — не правка
 * справочного поля: вместе с маршрутом меняется план операций, а часть
 * строк плана цех уже закрыл. Поэтому раздел устроен в два шага, как
 * очистка данных: первый только читает и показывает, второй выполняет
 * ровно показанное.
 *
 * @param orderId              идентификатор заказа
 * @param orderNumber          номер заказа
 * @param kindDisplayName      вид заказа («Групповой ЗНП на ячейки»)
 * @param classifierLabel      изделие заказа
 * @param quantity             заказанное количество
 * @param statusDisplayName    статус заказа
 * @param statusBadgeClass     модификатор CSS-класса статуса
 * @param currentTechProcessId идентификатор текущего маршрута
 * @param currentTechProcessCode код текущего маршрута
 * @param newTechProcessId     идентификатор выбранного маршрута
 * @param newTechProcessCode   код выбранного маршрута
 * @param keepKitting          отмечено ли сохранение комплектования
 * @param hasKittingOperation  есть ли в текущем маршруте комплектование
 * @param kittingOperationName наименование комплектования текущего маршрута
 * @param planExists           заведён ли по заказу план операций
 * @param operations           операции объединённого маршрута с судьбой
 * @param warnings             предупреждения, которые надо прочитать
 * @param blockReason          причина, по которой менять маршрут нельзя
 */
public record TechProcessChangePreview(
        Long orderId,
        String orderNumber,
        String kindDisplayName,
        String classifierLabel,
        String quantity,
        String statusDisplayName,
        String statusBadgeClass,
        Long currentTechProcessId,
        String currentTechProcessCode,
        Long newTechProcessId,
        String newTechProcessCode,
        boolean keepKitting,
        boolean hasKittingOperation,
        String kittingOperationName,
        boolean planExists,
        List<RouteOperationChange> operations,
        List<String> warnings,
        String blockReason
) {

    /** Разрешено ли выполнение смены маршрута. */
    public boolean isApplicable() {
        return blockReason == null;
    }

    /** Есть ли в заказе проведённые операции — повод для отдельного предупреждения. */
    public boolean hasDoneWork() {
        return operations.stream().anyMatch(RouteOperationChange::hasDoneWork);
    }

    /** Сколько строк плана будет снято. */
    public long removedRowCount() {
        return operations.stream()
                .filter(operation -> operation.state() == RouteOperationState.REMOVED
                        || operation.state() == RouteOperationState.DROPPED)
                .mapToLong(RouteOperationChange::plannedRows)
                .sum();
    }

    /** Сколько строк останется нетронутыми (проведённые и комплектование). */
    public long keptRowCount() {
        return operations.stream()
                .filter(operation -> operation.state() == RouteOperationState.KEPT_DONE
                        || operation.state() == RouteOperationState.KEPT_KITTING)
                .mapToLong(RouteOperationChange::plannedRows)
                .sum();
    }

    /** Операции, которые появятся в маршруте впервые. */
    public List<RouteOperationChange> getAddedOperations() {
        return operations.stream()
                .filter(operation -> operation.state() == RouteOperationState.ADDED)
                .toList();
    }

    /** Операции, которые снимаются с плана. */
    public List<RouteOperationChange> getRemovedOperations() {
        return operations.stream()
                .filter(operation -> operation.state() == RouteOperationState.REMOVED
                        || operation.state() == RouteOperationState.DROPPED)
                .toList();
    }

    /** Операции, которые останутся без изменений. */
    public List<RouteOperationChange> getKeptOperations() {
        return operations.stream()
                .filter(operation -> operation.state() == RouteOperationState.KEPT_DONE
                        || operation.state() == RouteOperationState.KEPT_KITTING)
                .toList();
    }

    /** Есть ли вообще что менять: маршруты совпадают и план не меняется. */
    public boolean isSameRoute() {
        return Objects.equals(currentTechProcessId, newTechProcessId);
    }
}
