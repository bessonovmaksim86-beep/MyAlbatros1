package ru.company.production.dto;

import ru.company.production.entity.TechProcessType;

import java.time.LocalDate;

/**
 * Форма планового расчёта.
 *
 * @param classifierId    идентификатор изделия
 * @param quantity        количество штук
 * @param startDate       дата начала производства
 * @param priorityId      приоритет планирования (справочник order_priorities)
 * @param techProcessType тип маршрута изделия: «базовое» или «на систему»
 */
public record CapacityForecastForm(
        Long classifierId,
        int quantity,
        LocalDate startDate,
        Long priorityId,
        TechProcessType techProcessType
) {

    /**
     * Расчёт по базовому маршруту: тип не указан — значит изделие
     * выпускают само по себе, а не в составе системы.
     */
    public CapacityForecastForm(
            Long classifierId,
            int quantity,
            LocalDate startDate,
            Long priorityId
    ) {
        this(
                classifierId,
                quantity,
                startDate,
                priorityId,
                TechProcessType.BASIC
        );
    }
}
