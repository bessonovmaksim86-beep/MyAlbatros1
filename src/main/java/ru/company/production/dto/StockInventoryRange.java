package ru.company.production.dto;

/**
 * Граница ряда, доступного к внесению при инвентаризации склада.
 *
 * Новая программа выдаёт номера классификатора от стартового номера
 * (миграция V86) вверх, значит всё, что ниже, — номера предыдущей
 * версии программы, и вносить их можно до стартового номера
 * невключая. Эти две границы и показывает экран: «ряд начинается с
 * N, вносить можно до N-1».
 *
 * Классификатор держится здесь же: экран показывает границу именно
 * выбранного изделия, а не общий текст.
 */
public record StockInventoryRange(

        Long classifierId,

        Integer classifierCode,

        String classifierName,

        int startSerial,

        int maxSerial,

        int alreadyCount
) {

    /** Ряд новой программы начинается с этого номера. */
    public String getStartFullNumber() {
        return fullNumber(startSerial);
    }

    /** Последний номер, который можно внести (стартовый минус один). */
    public String getMaxFullNumber() {
        return maxSerial < 1 ? "—" : fullNumber(maxSerial);
    }

    /** Есть ли куда вносить: стартовый номер больше единицы. */
    public boolean isRegisterable() {
        return maxSerial >= 1;
    }

    /** Внесено при инвентаризации по этому изделию. */
    public int getAlreadyCount() {
        return alreadyCount;
    }

    public Long getClassifierId() {
        return classifierId;
    }

    public Integer getClassifierCode() {
        return classifierCode;
    }

    public String getClassifierName() {
        return classifierName;
    }

    public int getStartSerial() {
        return startSerial;
    }

    public int getMaxSerial() {
        return maxSerial;
    }

    private String fullNumber(int serial) {
        return (classifierCode == null ? "" : classifierCode)
                + String.format("%05d", serial);
    }
}
