package ru.company.production.dto;

import ru.company.production.entity.ZnpImportKind;
import ru.company.production.entity.ZnpImportRow;
import ru.company.production.entity.ZnpImportStatus;

import java.math.BigDecimal;
import java.util.List;

/**
 * Строка буфера необработанных ЗНП для страницы диспетчера.

 *
 * Сущность {@link ZnpImportRow} отдавать в шаблон нельзя: её связи
 * ленивые, а раздел работает при open-in-view: false. Здесь собрано
 * ровно то, что видит диспетчер, плюс производные величины, которые
 * сервис вычисляет пакетно (количество детей, подсказка вида).
 *
 * @param id              идентификатор строки буфера
 * @param orderNumber     номер заказа из 1С
 * @param parentNumber    номер родительского заказа из файла
 * @param productLabel    спецификация (изделие)
 * @param changeLabel     характеристика (изменение)
 * @param extraLabel      дополнительное описание
 * @param quantity        количество из колонки «Приход»
 * @param lineNo          строка листа — порядок в партии
 * @param batchKey        партия загрузки
 * @param kind            выбранный вид (UNKNOWN / PRODUCTION / GROUP)
 * @param status          стадия обработки
 * @param groupSuggested  автопризнак группового из файла
 * @param suggestedKind   вид, который система предлагает диспетчеру
 * @param suggestedReason пояснение предложения — видно в подсказке
 * @param children        номера прямых детей этого заказа в буфере
 * @param pendingChildren сколько из детей ещё не обработано
 * @param rootChain       цепочка родителей вверх (от ближайшего к
 *                        верхнему) — показывает место в подчинённости
 * @param positionLabel   «уровень N» для колонки структуры
 * @param parentRowId     идентификатор строки-родителя в этой же
 *                        выгрузке; по нему очередь собирается деревом —
 *                        это надёжнее номера родителя, потому что строка
 *                        родителя могла быть обработана раньше
 * @param attachBlocked   строка не привязывается сама: её родитель ещё
 *                        ждёт обработки, и дочерний заказ встанет на
 *                        следующий уровень только после привязки головы
 */
public record ZnpImportRowView(
        Long id,
        String orderNumber,
        String parentNumber,
        String productLabel,
        String changeLabel,
        String extraLabel,
        BigDecimal quantity,
        int lineNo,
        String batchKey,
        ZnpImportKind kind,
        ZnpImportStatus status,
        boolean groupSuggested,
        ZnpImportKind suggestedKind,
        String suggestedReason,
        List<String> children,
        long pendingChildren,
        List<String> rootChain,
        int level,
        Long parentRowId,
        boolean attachBlocked
) {

    /**
     * Собирает представление из строки буфера.
     *
     * Производные поля (дети, цепочка, предложение вида) приходят
     * параметрами: сервис считает их пакетно по всей выдаче, и
     * вызов на каждую строку дал бы N+1 запросов.
     */
    public static ZnpImportRowView of(
            ZnpImportRow row,
            ZnpImportKind suggestedKind,
            String suggestedReason,
            List<String> children,
            long pendingChildren,
            List<String> rootChain
    ) {
        ZnpImportRow parent = row.getParentRow();

        return new ZnpImportRowView(
                row.getId(),
                row.getOrderNumber(),
                row.getParentNumber(),
                row.getProductLabel(),
                row.getChangeLabel(),
                row.getExtraLabel(),
                row.getQuantity(),
                row.getLineNo(),
                row.getBatchKey(),
                row.getKind(),
                row.getStatus(),
                row.isGroupSuggested(),
                suggestedKind,
                suggestedReason,
                children,
                pendingChildren,
                rootChain,
                rootChain.size(),
                parent == null ? null : parent.getId(),
                parent != null
                        && parent.getStatus() == ZnpImportStatus.PENDING
        );
    }

    /** Количество без хвостовых нулей: «84», а не «84.000». */
    public String formattedQuantity() {
        return quantity == null
                ? "—"
                : quantity.stripTrailingZeros().toPlainString();
    }

    /** Есть ли у заказа дети — то есть является ли он головным. */
    public boolean hasChildren() {
        return children != null && !children.isEmpty();
    }

    /**
     * Подпись для колонки «Изделие»: наименование с обозначением и
     * изменением, как их печатает 1С.
     */
    public String productDisplay() {
        if (productLabel == null || productLabel.isBlank()) {
            return "—";
        }

        return changeLabel == null || changeLabel.isBlank()
                ? productLabel
                : productLabel + " · " + changeLabel;
    }

    /**
     * Подсказка по изделию для предзаполнения формы группового ЗНП.
     *
     * Обозначение вида «468347.009» вырезается из спецификации: форма
     * показывает его диспетчеру, чтобы тот нашёл изделие в
     * классификаторе глазами, а не сверял с файлом.
     */
    public String designationHint() {
        if (productLabel == null) {
            return "";
        }

        java.util.regex.Matcher matcher =
                java.util.regex.Pattern
                        // Диапазон обязан идти по возрастанию кодов
                        // (а-я, потом А-Я): «а-Я» Pattern отбивается
                        // с PatternSyntaxException, и страница очереди
                        // падала бы на каждой строке.
                        .compile("[0-9]{6}\\.[0-9]{2,3}(-[0-9A-Za-zа-яА-ЯёЁ]+)*")
                        .matcher(productLabel);

        return matcher.find() ? matcher.group() : "";
    }

    /**
     * Адрес формы оформления группового ЗНП для этой строки.
     *
     * Форма создания заказа одна на все режимы и определяет вид по
     * параметру {@code kind}: без подсказки файл не даёт основания
     * выбирать конкретный групповой вид, поэтому строка уходит на
     * GROUP_CELL — стартовую точку, из которой диспетчер уточнит вид в
     * форме. Подсказка «Подсборка …» даёт GROUP_SUBASSEMBLY: в отчёте
     * это заказ на изготовление ячеек из подсборок, и выбирать вид
     * вручную не нужно.
     *
     * Параметр {@code znpRow} передаёт идентификатор строки буфера:
     * форма использует его для предзаполнения — номер из 1С,
     * изделие и количество.
     */
    public String groupFormUrl() {
        return "/dispatcher/production-order/create?group=true&kind="
                + (hasSubassemblyHint() ? "GROUP_SUBASSEMBLY" : "GROUP_CELL")
                + "&znpRow=" + id;
    }

    /** Есть ли в строке подсказка «Подсборка» — признак вида V96. */
    public boolean hasSubassemblyHint() {
        return containsSubassembly(productLabel)
                || containsSubassembly(changeLabel)
                || containsSubassembly(extraLabel);
    }

    private static boolean containsSubassembly(String value) {
        return value != null && value.toLowerCase().contains("подсборка");
    }
}
