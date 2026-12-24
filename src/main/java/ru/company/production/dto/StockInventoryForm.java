package ru.company.production.dto;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.util.ArrayList;
import java.util.List;

/**
 * Данные внесения позиций при инвентаризации склада.
 *
 * Диспетчер вводит полные номера позиций (ячеек, подсборок или
 * приборов) по одному: каждый номер попадает в буфер, буфер
 * отправляется на сервер одной кнопкой «Внести на склад».
 *
 * Список номеров передаётся массивом параметра {@code numbers} —
 * по одному значению на каждый отсканированный или введённый номер.
 */
@Getter
@Setter
@NoArgsConstructor
public class StockInventoryForm {

    @NotNull(message = "Выберите изделие из списка")
    private Long classifierId;

    /** Полные номера позиций, накопленные в буфере формы. */
    private List<String> numbers = new ArrayList<>();

    @Size(max = 2000, message = "Примечание: не более 2000 символов")
    private String note;
}
