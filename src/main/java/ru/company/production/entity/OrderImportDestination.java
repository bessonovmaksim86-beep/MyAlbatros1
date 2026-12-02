package ru.company.production.entity;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * Куда уходит строка выгрузки «Поступление товаров и услуг».
 *
 * Разделение обязательное: у ячейки и подсборки есть код изделия и
 * префикс серийного номера, поэтому склад может завести на неё
 * черновик оприходования. У остального кода изделия нет — такую
 * позицию нельзя ни оприходовать по номерам, ни показать в реестре
 * приходов, и она идёт заявкой на входной контроль БВК.
 */
@Getter
@RequiredArgsConstructor
public enum OrderImportDestination {

    CELL("Ячейка / подсборка"),
    COMPONENT("Комплектующее (БВК)");

    private final String displayName;

    /**
     * Назначение по имени из формы.
     *
     * Неизвестное значение читается как {@link #COMPONENT}: строка,
     * для которой диспетчер выбрал назначение, которого нет в перечне,
     * не должна ронять разметку очереди, а безопасный исход — заявка
     * входного контроля, где позицию хотя бы прочитают, а не черновик
     * прихода на несуществующее изделие.
     */
    public static OrderImportDestination ofNullable(String value) {

        if (value == null || value.isBlank()) {
            return COMPONENT;
        }

        try {
            return valueOf(value.trim().toUpperCase());
        } catch (IllegalArgumentException ignored) {
            return COMPONENT;
        }
    }
}
