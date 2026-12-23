package ru.company.production.dto;

import ru.company.production.entity.OrderScheduleRow;
import ru.company.production.repository.CustomerOrderItemView;
import ru.company.production.service.ProductionOrderService;

import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Диаграмма Ганта хода выполнения заказа покупателя.
 *
 * Строки — операции экземпляров из внесённого в план графика
 * (CONFIRMED), столбцы — дни от первой до последней плановой даты.
 * Полоса стоит на плановой дате операции и красится по состоянию:
 * выполнено, просрочено, на сегодня, запланировано. Фактическая дата
 * проведения, если она не совпала с плановой, рисуется отдельным
 * маркером — по ней видно сдвиг факта относительно плана.
 *
 * Всё, что зависит от дат, считается здесь: диалект java8time в
 * шаблонах не подключён, а локальная логика в разметке из тех же дат
 * и так бы не выросла.
 */
public record OrderGanttView(
        List<Month> months,
        List<Day> days,
        List<Row> rows,
        int doneCount,
        int totalCount,
        int progressPercent,
        String rangeLabel
) {

    private static final DateTimeFormatter RU_DATE =
            DateTimeFormatter.ofPattern("dd.MM.yyyy");

    private static final String[] MONTH_NAMES = {
            "Январь", "Февраль", "Март", "Апрель",
            "Май", "Июнь", "Июль", "Август",
            "Сентябрь", "Октябрь", "Ноябрь", "Декабрь"
    };

    /** Месяц шкалы: подпись и число дней под ним. */
    public record Month(String label, int span) {
    }

    /** День шкалы: колонка диаграммы. */
    public record Day(
            String iso,
            int dayOfMonth,
            String weekday,
            boolean weekend,
            boolean today
    ) {
    }

    /** Строка диаграммы — операция экземпляра позиции заказа. */
    public record Row(
            String title,
            String subtitle,
            String plannedIso,
            String plannedDateText,
            String completedIso,
            String completedDateText,
            String statusClass,
            String statusText,
            String tooltip,
            String hoursText
    ) {

        /**
         * Факт проведения не совпал с плановой датой — на шкале нужен
         * отдельный маркер, иначе сдвиг факта остался бы невидимым.
         */
        public boolean showFactMarker() {
            return completedIso != null && !completedIso.equals(plannedIso);
        }
    }

    public boolean empty() {
        return rows == null || rows.isEmpty();
    }

    /**
     * Построение диаграммы по строкам плана.
     *
     * @param planRows         строки CONFIRMED заказа
     * @param instanceTotals   количество экземпляров по номеру позиции
     *                         (для подписи «экз. 1/10»)
     * @param today            текущая дата для отметки и просрочки
     */
    public static OrderGanttView of(
            List<OrderScheduleRow> planRows,
            Map<Integer, Integer> instanceTotals,
            LocalDate today
    ) {
        if (planRows == null || planRows.isEmpty()) {
            return new OrderGanttView(
                    List.of(), List.of(), List.of(),
                    0, 0, 0, null
            );
        }

        Map<Integer, Integer> totals = instanceTotals == null
                ? Map.of()
                : instanceTotals;

        LocalDate first = null;
        LocalDate last = null;

        List<Row> rows = new ArrayList<>();
        int doneCount = 0;

        for (OrderScheduleRow row : planRows) {
            LocalDate planned = row.getPlannedDate();
            LocalDate completed = row.getCompletedAt() == null
                    ? null
                    : row.getCompletedAt().toLocalDate();

            if (planned != null) {
                if (first == null || planned.isBefore(first)) {
                    first = planned;
                }

                if (last == null || planned.isAfter(last)) {
                    last = planned;
                }
            }

            if (completed != null) {
                if (first == null || completed.isBefore(first)) {
                    first = completed;
                }

                if (last == null || completed.isAfter(last)) {
                    last = completed;
                }
            }

            boolean done = completed != null;

            if (done) {
                doneCount++;
            }

            String statusClass;
            String statusText;

            if (done) {
                statusClass = "is-done";
                statusText = "Выполнено";
            } else if (planned != null && today != null
                    && planned.isBefore(today)) {
                statusClass = "is-overdue";
                statusText = "Просрочено";
            } else if (planned != null && today != null
                    && planned.isEqual(today)) {
                statusClass = "is-today";
                statusText = "На сегодня";
            } else {
                statusClass = "is-planned";
                statusText = "Запланировано";
            }

            String operationName = operationNameOf(row);
            String unitName = row.getOrganizationUnit() == null
                    ? "Подразделение не указано"
                    : row.getOrganizationUnit().getName();

            int position = row.getItemPosition() == null
                    ? 0
                    : row.getItemPosition();

            int instance = row.getInstanceIndex() == null
                    ? 0
                    : row.getInstanceIndex();

            Integer total = totals.get(position);

            String instanceLabel = total != null && total > 0
                    ? "экз. " + (instance + 1) + "/" + total
                    : "экз. " + (instance + 1);

            String plannedText = format(planned);
            String completedText = format(completed);

            String tooltip = operationName
                    + " · план: " + plannedText
                    + (completed == null
                            ? ""
                            : " · факт: " + completedText)
                    + " · " + statusText
                    + (row.getLaborHours() == null
                            ? ""
                            : " · " + hours(row.getLaborHours()) + " ч");

            rows.add(new Row(
                    operationName,
                    "Поз. " + position + " · " + instanceLabel
                            + " · " + unitName,
                    planned == null ? null : planned.toString(),
                    plannedText,
                    completed == null ? null : completed.toString(),
                    completedText,
                    statusClass,
                    statusText,
                    tooltip,
                    row.getLaborHours() == null
                            ? "—"
                            : hours(row.getLaborHours())
            ));
        }

        if (first == null) {
            first = today == null ? LocalDate.now() : today;
        }

        if (last == null) {
            last = first;
        }

        /*
         * Сегодняшний день добавляем в шкалу, только если он не раньше
         * начала плана: иначе диаграмма давно закрытого заказа
         * растянулась бы на годы пустых колонок. Просроченный план,
         * наоборот, дотягивается до сегодняшнего дня.
         */
        if (today != null && today.isAfter(last)) {
            last = today;
        }

        List<Day> days = new ArrayList<>();
        List<Month> months = new ArrayList<>();

        String currentMonthKey = null;
        int monthSpan = 0;

        for (LocalDate date = first; !date.isAfter(last);
             date = date.plusDays(1)) {
            DayOfWeek dow = date.getDayOfWeek();

            days.add(new Day(
                    date.toString(),
                    date.getDayOfMonth(),
                    weekdayShort(dow),
                    dow == DayOfWeek.SATURDAY || dow == DayOfWeek.SUNDAY,
                    date.equals(today)
            ));

            String monthKey = date.getYear() + "-" + date.getMonthValue();

            if (!monthKey.equals(currentMonthKey)) {
                if (currentMonthKey != null) {
                    months.add(new Month(
                            monthLabel(currentMonthKey),
                            monthSpan
                    ));
                }

                currentMonthKey = monthKey;
                monthSpan = 0;
            }

            monthSpan++;
        }

        if (currentMonthKey != null) {
            months.add(new Month(monthLabel(currentMonthKey), monthSpan));
        }

        int totalCount = rows.size();
        int percent = totalCount == 0
                ? 0
                : (int) Math.round(doneCount * 100.0 / totalCount);

        return new OrderGanttView(
                months,
                days,
                rows,
                doneCount,
                totalCount,
                percent,
                first.format(RU_DATE) + " — " + last.format(RU_DATE)
        );
    }

    /** Количество экземпляров по позициям заказа для подписей строк. */
    public static Map<Integer, Integer> totalsOf(
            List<? extends CustomerOrderItemView> items
    ) {
        Map<Integer, Integer> totals = new HashMap<>();

        if (items == null) {
            return totals;
        }

        for (CustomerOrderItemView item : items) {
            if (item.getPosition() == null) {
                continue;
            }

            totals.put(
                    item.getPosition(),
                    ProductionOrderService.instanceCount(item.getQuantity())
            );
        }

        return totals;
    }

    private static String operationNameOf(OrderScheduleRow row) {
        if (row.getOperation() == null) {
            return "Операция";
        }

        if (row.getOperation().getOperationName() == null) {
            return "Операция";
        }

        String name = row.getOperation().getOperationName().getName();

        return name == null || name.isBlank() ? "Операция" : name;
    }

    private static String format(LocalDate date) {
        return date == null ? "—" : date.format(RU_DATE);
    }

    private static String hours(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }

    private static String weekdayShort(DayOfWeek day) {
        return switch (day) {
            case MONDAY -> "Пн";
            case TUESDAY -> "Вт";
            case WEDNESDAY -> "Ср";
            case THURSDAY -> "Чт";
            case FRIDAY -> "Пт";
            case SATURDAY -> "Сб";
            case SUNDAY -> "Вс";
        };
    }

    private static String monthLabel(String monthKey) {
        String[] parts = monthKey.split("-");
        int year = Integer.parseInt(parts[0]);
        int month = Integer.parseInt(parts[1]);

        return MONTH_NAMES[month - 1] + " " + year;
    }
}
