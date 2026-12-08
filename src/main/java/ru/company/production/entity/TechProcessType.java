package ru.company.production.entity;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * Тип техпроцесса, по которому выпускается позиция заказа.
 *
 * «Базовое» — текущий (базовый) техпроцесс, привязанный к изделию
 * классификатора: выпуск изделия самого по себе.
 *
 * «На систему» — маршрут изделия в составе системы. Настройка
 * датчика, который собирают внутрь системы, отличается от настройки
 * одиночного датчика, поэтому технологу нужен второй маршрут, и
 * заказ выбирает его по этой роли (см. V112).
 */
@Getter
@RequiredArgsConstructor
public enum TechProcessType {

    BASIC("Базовое"),
    SYSTEM("На систему");

    private final String displayName;

    /** Тип по умолчанию: выпуск по базовому техпроцессу изделия. */
    public static TechProcessType orDefault(TechProcessType type) {
        return type == null ? BASIC : type;
    }
}
