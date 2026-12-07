package ru.company.production.dto;

import ru.company.production.entity.InclusionMode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;

/**
 * Строка состава системы для формы привязки.
 *
 * Состав задан классификатором системы (system_components, V11) и
 * делится на два рода строк: род датчика (sensorCatalog) и прибор
 * (componentClassifier). Форма обязана показать ровно этот перечень:
 * исполнитель не вправе добавить в изделие деталь, которой в нём по
 * классификатору нет, и не вправе пропустить обязательную.
 *
 * Требуемое количество считается на ОДНУ систему: датчиков одного рода
 * в изделие входит {@code quantity} штук, но не больше
 * {@code maxQuantity}, если верхняя граница задана.
 *
 * @param kind            чем является строка: датчиком или прибором
 * @param refId           идентификатор рода (датчик) либо классификатора (прибор)
 * @param code            4-значный код классификатора; пусто для рода датчика
 * @param name            наименование рода или классификатора
 * @param inclusionMode   обязателен компонент или допускается
 * @param quantity        требуется на одну систему
 * @param maxQuantity     верхняя граница на одну систему; null — не ограничено
 * @param boundNumbers    полные номера, уже внесённые в эту систему
 */
public record SystemCompositionRow(
        Kind kind,
        Long refId,
        Integer code,
        String name,
        InclusionMode inclusionMode,
        BigDecimal quantity,
        BigDecimal maxQuantity,
        List<String> boundNumbers
) {

    /** Чем является строка состава — полем формы это решает. */
    public enum Kind { SENSOR, DEVICE }

    /** Приборная ли строка: у неё одно поле номера, а не матрица. */
    public boolean isDevice() {
        return kind == Kind.DEVICE;
    }

    /** Обязан ли компонент войти в систему. */
    public boolean mandatory() {
        return inclusionMode == InclusionMode.REQUIRED;
    }

    /** Сколько номеров этой строки уже внесено. */
    public int boundCount() {
        return boundNumbers == null ? 0 : boundNumbers.size();
    }

    /**
     * Верхняя граница строки: max_quantity, а при её отсутствии —
     * quantity.
     *
     * Граница обязана существовать всегда: без неё форма пустила бы в
     * изделие неограниченное число датчиков одного рода, и состав
     * перестал бы соответствовать классификатору.
     */
    public int limit() {
        BigDecimal cap = maxQuantity != null ? maxQuantity : quantity;

        if (cap == null || cap.signum() <= 0) {
            return 1;
        }

        return cap.setScale(0, RoundingMode.CEILING).intValue();
    }

    /** Требуемое минимумом количество (обязательный компонент). */
    public int required() {
        return mandatory() ? limit() : 0;
    }

    /** Строка закрыта: внесено столько, сколько требует классификатор. */
    public boolean completed() {
        return !mandatory() || boundCount() >= required();
    }

    /** Есть ли ещё место для номера этой строки. */
    public boolean hasRoom() {
        return boundCount() < limit();
    }

    /** Подпись «внесено/граница» для строки матрицы. */
    public String readinessLabel() {
        return boundCount() + " из " + limit()
                + (mandatory() ? " (обязательно)" : "");
    }

    /** Подпись строки для сообщений об ошибке. */
    public String label() {
        return code == null ? name : name + " (" + code + ")";
    }
}
