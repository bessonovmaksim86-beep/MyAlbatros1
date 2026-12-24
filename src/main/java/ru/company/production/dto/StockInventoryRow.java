package ru.company.production.dto;

import ru.company.production.entity.ProductSerial;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * Строка перечня позиций, внесённых при инвентаризации склада.
 *
 * Экран показывает, что уже перенесено с прежнего учёта: номер,
 * изделие, когда и кем внесено. Связи классификатора и сотрудника
 * читаются внутри транзакции сервиса, поэтому строка держит готовые
 * подписи, а не ленивые ссылки.
 */
public record StockInventoryRow(

        Long id,

        Integer classifierCode,

        String classifierName,

        Integer serial,

        LocalDateTime inventoryAt,

        String inventoryByName,

        String note
) {

    private static final DateTimeFormatter DATE_TIME_FMT =
            DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm");

    /** Строка по сущности реестра: поля читаются в открытой транзакции. */
    public static StockInventoryRow of(ProductSerial serial) {

        Integer code = serial.getProductClassifier() == null
                ? null
                : serial.getProductClassifier().getCode();

        String name = serial.getProductClassifier() == null
                ? null
                : serial.getProductClassifier().getDisplayName();

        String userName = serial.getInventoryBy() == null
                ? null
                : serial.getInventoryBy().getFullName();

        if (userName == null || userName.isBlank()) {
            userName = serial.getInventoryBy() == null
                    ? null
                    : serial.getInventoryBy().getUsername();
        }

        return new StockInventoryRow(
                serial.getId(),
                code,
                name,
                serial.getSerial(),
                serial.getInventoryAt(),
                userName,
                serial.getNote()
        );
    }

    /** Полный номер: код классификатора + пятизначная серия. */
    public String getFullNumber() {
        return (classifierCode == null ? "" : classifierCode)
                + String.format("%05d", serial == null ? 0 : serial);
    }

    /** Наименование изделия. */
    public String getDisplayName() {
        return classifierName == null || classifierName.isBlank()
                ? "Изделие"
                : classifierName.trim();
    }

    /** Момент внесения. */
    public String getFormattedInventoryAt() {
        return inventoryAt == null ? "—" : inventoryAt.format(DATE_TIME_FMT);
    }

    /** Кто внёс. */
    public String getInventoryByName() {
        return inventoryByName == null || inventoryByName.isBlank()
                ? "—"
                : inventoryByName;
    }

    /*
     * Дублирующие геттеры для Thymeleaf: record-аксессоры вида
     * <имя>() не совпадают с JavaBeans-соглашением, а шаблон
     * ожидает getX().
     */
    public Long getId() { return id; }
    public Integer getClassifierCode() { return classifierCode; }
    public String getClassifierName() { return classifierName; }
    public Integer getSerial() { return serial; }
    public LocalDateTime getInventoryAt() { return inventoryAt; }
    public String getNote() { return note; }
}
