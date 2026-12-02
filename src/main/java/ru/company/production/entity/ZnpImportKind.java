package ru.company.production.entity;

/**
 * Вид ЗНП при обработке строки буфера импорта из 1С.
 *
 * UNKNOWN — тип ещё не выбран диспетчером (сразу после импорта).
 * PRODUCTION — производственный ЗНП: привязывается к действующему ЗП
 *   (выпуску) и к серийнику (номеру датчика), входящие ЗНП распределяются
 *   автоматически.
 * GROUP — групповой ЗНП: оформляется отдельной страницей «Оформить
 *   групповой ЗНП».
 */
public enum ZnpImportKind {

    UNKNOWN("Не определён"),
    PRODUCTION("Производственный"),
    GROUP("Групповой");

    private final String displayName;

    ZnpImportKind(String displayName) {
        this.displayName = displayName;
    }

    public String getDisplayName() {
        return displayName;
    }

    /**
     * Вид по имени из формы.
     *
     * Пустое или неизвестное значение читается как {@link #UNKNOWN}, а
     * не отклоняется: селектор строки буфера отдаёт строку, и значение,
     * которого нет в перечне (например, после правки перечня), не должно
     * ронять разметку очереди — диспетчер увидит «не определён» и
     * выберет вид заново.
     */
    public static ZnpImportKind ofNullable(String value) {

        if (value == null || value.isBlank()) {
            return UNKNOWN;
        }

        try {
            return valueOf(value.trim().toUpperCase());
        } catch (IllegalArgumentException ignored) {
            return UNKNOWN;
        }
    }
}
