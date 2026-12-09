package ru.company.production.dto;

/**
 * Подпись загрузки сотрудника для ответа без перезагрузки страницы.
 *
 * Очередь распределения закрепляет работу запросом, и мастер обязан
 * увидеть пересчитанные часы под следующими выборами, не обновляя
 * экран. Ответ несёт уже готовые подписи, а не часы: правило «свободно =
 * смена минус занято» и показ перегруза живут в {@link AssignableExecutor},
 * и повторять их в браузере означало бы иметь два правила на один вопрос.
 *
 * @param id         идентификатор учётной записи
 * @param busy       занято часов в этот день
 * @param free       свободно часов в этот день
 * @param overloaded окна на этот день больше нет
 * @param absent     сотрудник в этот день отсутствует
 */
public record ExecutorLoadMark(
        Long id,
        String busy,
        String free,
        boolean overloaded,
        boolean absent
) {

    /** Та же загрузка, что показывает список под строкой распределения. */
    public static ExecutorLoadMark of(AssignableExecutor executor) {
        return new ExecutorLoadMark(
                executor.id(),
                executor.busyLabel(),
                executor.freeLabel(),
                executor.overloaded(),
                executor.absent()
        );
    }
}
