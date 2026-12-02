package ru.company.production.entity;

/**
 * Стадия обработки строки буфера импорта ЗНП.
 *
 * PENDING — строка ждёт решения диспетчера; видна в списке
 *   необработанных.
 * DONE — обработана: производственный ЗНП привязан к выпуску и
 *   датчику, либо групповой оформлен; из необработанных скрыта.
 * SKIPPED — диспетчер явно убрал строку из очереди (дубль, ошибка
 *   выгрузки, заказ уже заведён вручную).
 */
public enum ZnpImportStatus {

    PENDING("Необработанная"),
    DONE("Обработана"),
    SKIPPED("Пропущена");

    private final String displayName;

    ZnpImportStatus(String displayName) {
        this.displayName = displayName;
    }

    public String getDisplayName() {
        return displayName;
    }
}
