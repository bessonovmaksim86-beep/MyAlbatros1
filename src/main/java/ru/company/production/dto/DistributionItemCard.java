package ru.company.production.dto;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * Одно изделие (один датчик) внутри строки-операции распределения.
 *
 * Строка таблицы называет операцию, а решение о человеке мастер
 * принимает над конкретным датчиком: раскрытие операции даёт по блоку на
 * каждый экземпляр, и у каждого блока свой выбор исполнителя и своя
 * кнопка. Поэтому блок подписан серийным номером одного датчика, а не
 * списком серийников изделия.
 *
 * @param rowId         строка графика — ключ назначения и снятия
 * @param itemPosition  позиция заказа, для заказа на производство — null
 * @param instanceIndex номер экземпляра внутри позиции, 0-based
 * @param plannedDate   дата плана этой операции
 * @param serialNumber  серийный номер датчика, до выпуска — пусто
 * @param itemFullName  полное наименование изделия («как в КД»)
 * @param orderNumber   номер основания строки
 * @param hours         трудоёмкость экземпляра, человеко-часы
 * @param assigned      экземпляр закреплён за исполнителем
 * @param executorLabel закреплённый исполнитель (для распределённых)
 * @param cellNumber    номер ячейки, внесённой складом в групповой ЗНП
 *                      (V20); для строк выпуска — пусто
 * @param scrapped      экземпляр забракован — его ячейка снята с
 *                      комплектования (V90), проведение и распределение
 *                      запрещены
 * @param scrappedReason причина отбраковки — отображается вместо
 *                      статуса «В работе»
 * @param overdueDays   сколько дней просрочена: если дата плана прошла
 *                      и работа не проведена, сколько дней назад она
 *                      должна была быть выполнена; 0 — в норме
 * @param completedAt   факт проведения работы (V44); пусто, пока работа
 *                      не закрыта — план и факт разведены намеренно
 * @param planGapDays   чем факт разошёлся с планом: больше нуля — работа
 *                      проведена позже плана (срыв срока), меньше —
 *                      раньше (день плана освободился); 0 — в срок или
 *                      факта ещё нет
 */
public record DistributionItemCard(
        Long rowId,
        Integer itemPosition,
        Integer instanceIndex,
        LocalDate plannedDate,
        String serialNumber,
        String itemFullName,
        String orderNumber,
        BigDecimal hours,
        boolean assigned,
        String executorLabel,
        String cellNumber,
        boolean scrapped,
        String scrappedReason,
        long overdueDays,
        LocalDateTime completedAt,
        long planGapDays
) {

    /** Карточка без факта: работа ещё не проведена. */
    public DistributionItemCard(
            Long rowId,
            Integer itemPosition,
            Integer instanceIndex,
            LocalDate plannedDate,
            String serialNumber,
            String itemFullName,
            String orderNumber,
            BigDecimal hours,
            boolean assigned,
            String executorLabel,
            String cellNumber,
            boolean scrapped,
            String scrappedReason,
            long overdueDays
    ) {
        this(rowId, itemPosition, instanceIndex, plannedDate, serialNumber,
                itemFullName, orderNumber, hours, assigned, executorLabel,
                cellNumber, scrapped, scrappedReason, overdueDays, null, 0L);
    }

    private static final DateTimeFormatter RU_DATE =
            DateTimeFormatter.ofPattern("dd.MM.yyyy");

    private static final DateTimeFormatter RU_DATE_TIME =
            DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm");

    /**
     * Подпись датчика: серийный номер, а до выпуска — плановая подпись.
     *
     * Заказ планируется до выпуска (V43), поэтому до выпуска датчик
     * опознаётся позицией и номером внутри неё — прочерк оставил бы
     * мастера без ответа, над каким именно датчиком он ставит
     * исполнителя.
     */
    public String serialLabel() {
        return serialNumber == null || serialNumber.isBlank()
                ? planLabel()
                : serialNumber.trim();
    }

    /**
     * Номер ячейки — основная подпись датчика в групповой половине.
     *
     * У группового ЗНП серийного номера выпуска не бывает вовсе, и
     * изделие опознано номером, внесённым складом (V20). Прочерк
     * честнее плановой подписи «поз. · датчик»: работа существует до
     * того, как кладовщик внёс в заказ номер.
     */
    public String cellLabel() {
        return cellNumber == null || cellNumber.isBlank()
                ? "—"
                : cellNumber.trim();
    }

    /** Плановая подпись датчика: «поз. 3 · датчик 2». */
    public String planLabel() {
        int position = itemPosition == null ? 0 : itemPosition;
        int index = instanceIndex == null ? 0 : instanceIndex;

        return "поз. " + position + " · датчик " + (index + 1);
    }

    /** Дата плана внутри блока датчика. */
    public String formattedDate() {
        return plannedDate == null ? "—" : plannedDate.format(RU_DATE);
    }

    /** Наименование изделия одной строкой. */
    public String itemNameLabel() {
        return itemFullName == null || itemFullName.isBlank()
                ? "—"
                : itemFullName.trim();
    }

    /** Трудоёмкость датчика без хвостовых нулей. */
    public String hoursLabel() {
        if (hours == null) {
            return "—";
        }

        return hours.setScale(1, RoundingMode.HALF_UP)
                .stripTrailingZeros()
                .toPlainString();
    }

    /**
     * Подпись просрочки: «просрочка N дней».
     *
     * Вычисляется по разнице между сегодня и оригинальной датой плана —
     * даже если строку перенесли, просрочка остаётся и показывает,
     * насколько работа опоздала.
     */
    public long overdueDays() {
        return overdueDays;
    }

    /** Есть ли просрочка: блок рисуется с предупреждением. */
    public boolean overdue() {
        return overdueDays > 0;
    }

    /**
     * Подпись дня просрочки со склонением: «просрочка 1 день»,
     * «просрочка 3 дня», «просрочка 5 дней».
     *
     * Пустая строка, когда работы в графике — шаблон не рисует бейдж.
     */
    public String overdueLabel() {
        if (overdueDays <= 0) {
            return "";
        }

        long mod10 = overdueDays % 10;
        long mod100 = overdueDays % 100;

        String noun;

        if (mod10 == 1 && mod100 != 11) {
            noun = "день";
        } else if (mod10 >= 2 && mod10 <= 4 && (mod100 < 12 || mod100 > 14)) {
            noun = "дня";
        } else {
            noun = "дней";
        }

        return "просрочка " + overdueDays + " " + noun;
    }

    /*
     * ============================================================
     * План и факт
     * ============================================================
     *
     * Дата плана — обещание планировщика, дата проведения — то, что
     * сотрудник сделал. Разница между ними и есть то, ради чего раздел
     * существует: срыв срока по плану и фактически закрытую работу
     * нельзя показать одной цифрой, иначе досрочная работа выглядела бы
     * просроченной, а опоздание — сделанным вовремя.
     */

    /** Работа проведена: у неё есть факт выполнения. */
    public boolean completed() {
        return completedAt != null;
    }

    /** Фактическая дата проведения — «09.12.2026». */
    public String completedDateLabel() {
        return completedAt == null ? "—" : completedAt.format(RU_DATE);
    }

    /** Подпись факта: «проведена 09.12.2026 14:30». */
    public String completedLabel() {
        return completedAt == null
                ? "—"
                : completedAt.format(RU_DATE_TIME);
    }

    /** Факт позже плана — срыв срока. */
    public boolean planBroken() {
        return completed() && planGapDays > 0;
    }

    /**
     * Факт раньше плана: день плана освободился, потому что сотрудник
     * уже потратил на работу своё время.
     */
    public boolean completedEarly() {
        return completed() && planGapDays < 0;
    }

    /**
     * Подпись расхождения плана и факта: «срыв срока на 3 дня»,
     * «раньше плана на 2 дня», «в срок».
     *
     * Пустая строка, пока работы в графике нет: шаблон не рисует бейдж.
     */
    public String planGapLabel() {
        if (!completed()) {
            return "";
        }

        if (planGapDays == 0) {
            return "в срок";
        }

        long days = Math.abs(planGapDays);
        String noun = pluralDays(days);

        return planGapDays > 0
                ? "срыв срока на " + days + " " + noun
                : "раньше плана на " + days + " " + noun;
    }

    /** Склонение «день / дня / дней» для подписей раздела. */
    static String pluralDays(long days) {
        long mod10 = days % 10;
        long mod100 = days % 100;

        if (mod10 == 1 && mod100 != 11) {
            return "день";
        }

        if (mod10 >= 2 && mod10 <= 4 && (mod100 < 12 || mod100 > 14)) {
            return "дня";
        }

        return "дней";
    }

    /**
     * Подпись забракованного экземпляра: «Забраковано: причина».
     *
     * Появляется вместо «В работе» или «Завершено» и снимает право
     * выбора исполнителя — изделия на этом экземпляре больше нет.
     */
    public String scrappedLabel() {
        if (!scrapped) {
            return "—";
        }

        return scrappedReason == null || scrappedReason.isBlank()
                ? "Забраковано"
                : "Забраковано: " + scrappedReason.trim();
    }
}
