package ru.company.production.dto;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * Строка очереди распределения: одна операция одного дня плана.
 *
 * Единица показа — пара «операция + дата»: мастер читает список как
 * перечень работ, видит объём и часы, а решение о человеке принимает в
 * раскрытии, где блок отдан каждому датчику. Дата, заказ, серийник и
 * наименование изделия живут в блоке — там, где решение принимается, и
 * в строке таблицы они только спорили бы с соседними строками, у которых
 * заказов и датчиков несколько.
 *
 * @param operationId   операция справочника — часть ключа назначения
 * @param operationName наименование операции
 * @param plannedDate   дата плана группы
 * @param rowCount      сколько датчиков в группе
 * @param totalHours    суммарная трудоёмкость группы, человеко-часы
 * @param executors     сотрудники, способные выполнить операцию
 * @param items         датчики операции — по блоку на каждый экземпляр
 * @param assignedCount сколько датчиков уже закреплено за исполнителями
 * @param unit          единица показа группы: «датчик», «ячейка» или
 *                      «прибор» — по виду основания строки
 */
public record OperationDistributionView(
        Long operationId,
        String operationName,
        LocalDate plannedDate,
        long rowCount,
        BigDecimal totalHours,
        List<AssignableExecutor> executors,
        List<DistributionItemCard> items,
        long assignedCount,
        DistributionUnit unit
) {

    /** Строка таблицы писалась до появления единиц — датчик по умолчанию. */
    public OperationDistributionView(
            Long operationId,
            String operationName,
            LocalDate plannedDate,
            long rowCount,
            BigDecimal totalHours,
            List<AssignableExecutor> executors,
            List<DistributionItemCard> items,
            long assignedCount
    ) {
        this(operationId, operationName, plannedDate, rowCount, totalHours,
                executors, items, assignedCount, DistributionUnit.SENSOR);
    }

    /** Подпись строки: «Изготовление штанг». */
    public String title() {
        return operationName == null || operationName.isBlank()
                ? "операция " + operationId
                : operationName.trim();
    }

    /** Ни один сотрудник не способен: строка рисуется с предупреждением. */
    public boolean hasNoExecutor() {
        return executors == null || executors.isEmpty();
    }

    /**
     * Объём работы одной подписью: «5 яч. · 28 ч.».
     *
     * Строка обязана отвечать на вопрос «сколько работы», а не
     * «над чем именно»: датчики перечислены в раскрытии.
     *
     * Единица берётся из вида основания, а не пишется словом «датч.»:
     * в распределённых работах группового заказа лежат ячейки, и подпись
     * «7 датч.» над семью ячейками противоречила бы тому, что мастер
     * видит в раскрытии под строкой.
     */
    public String volumeLabel() {
        String hours = totalHours == null
                ? "—"
                : totalHours.setScale(1, RoundingMode.HALF_UP)
                        .stripTrailingZeros()
                        .toPlainString();

        return rowCount + " " + unit().shortLabel() + " · " + hours + " ч.";
    }

    /** Есть ли хотя бы один незакреплённый датчик. */
    public boolean hasUnassigned() {
        return items != null && assignedCount < items.size();
    }

    /**
     * Подпись статуса для бейджа строки.
     *
     * Считается по датчикам, а не по строкам плана: блок — один датчик,
     * поэтому «частично» означает «одни датчики операции уже у
     * сотрудников, другие ещё нет».
     */
    public String statusBadge() {
        if (items == null || items.isEmpty()) {
            return "нет " + unit().genitivePlural();
        }

        if (assignedCount == 0) {
            return "распределить";
        }

        return assignedCount == items.size()
                ? "распределено"
                : "частично";
    }

    /*
     * Цифры факта для половины «Выполненные работы».
     *
     * Сводка обязана отвечать на оба вопроса сразу: сколько работ
     * закрыто и сколько из них закрыто срывом срока. Одна только сумма
     * скрывала опоздания — мастер видел «10 проведено» и считал день
     * закрытым, хотя половина работ сдана позже плана.
     */

    /** Сколько изделий группы проведено. */
    public long completedCount() {
        return items == null
                ? 0L
                : items.stream().filter(DistributionItemCard::completed).count();
    }

    /** Сколько изделий группы сдано позже плана. */
    public long lateCount() {
        return items == null
                ? 0L
                : items.stream().filter(DistributionItemCard::planBroken).count();
    }

    /**
     * Подпись строки выполненной работы: «7 яч. · 1.4 ч. · срыв 2».
     *
     * Слово «срыв» появляется только там, где он есть: ряд строк без
     * опозданий не обязан кричать красным там, где всё в срок.
     */
    public String completedVolumeLabel() {
        String label = volumeLabel();
        long late = lateCount();

        return late > 0
                ? label + " · срыв " + late
                : label;
    }

    /** Есть в группе срыв срока — строка рисуется предупреждением. */
    public boolean hasLate() {
        return lateCount() > 0;
    }

    /** Исполнители группы одной строкой — колонка распределённых работ. */
    public String executorsLabel() {

        if (items == null) {
            return null;
        }

        List<String> names = new ArrayList<>();

        for (DistributionItemCard item : items) {
            String name = item.executorLabel();

            if (name != null && !name.isBlank() && !names.contains(name)) {
                names.add(name.trim());
            }
        }

        if (names.isEmpty()) {
            return null;
        }

        return names.size() > 2
                ? String.join(", ", names.stream().limit(2).toList())
                        + " … всего " + names.size()
                : String.join(", ", names);
    }
}
