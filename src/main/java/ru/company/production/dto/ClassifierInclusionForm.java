package ru.company.production.dto;

import lombok.Getter;
import lombok.Setter;
import ru.company.production.entity.InclusionMode;
import ru.company.production.entity.MeasurementUnit;

import java.math.BigDecimal;

@Getter
@Setter
public class ClassifierInclusionForm {

    private Long targetId;

    private InclusionMode inclusionMode;

    private BigDecimal quantity;

    /*
     * Максимальное количество изделия в системе.
     * Необязательное: пусто — не ограничено.
     */
    private BigDecimal maxQuantity;

    /*
     * Количество брать из наименования изделия (V130): число ячеек
     * задаёт текст заказа, а не справочник. Фраза и разделитель
     * описывают, где в наименовании лежит перечисление
     * («расстояние до точек измерения» и «;»).
     */
    private boolean quantityFromName;

    private String namePhrase;

    private String nameSeparator;

    private MeasurementUnit unit;
}
