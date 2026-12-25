package ru.company.production.dto;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * Группа операций, уже закреплённых за исполнителем.
 *
 * Второй взгляд на ту же пару «операция + дата плана», что и
 * {@link DistributionOperation}, но с другой стороны: там мастер
 * выбирает, кому отдать работу, здесь он видит, кому отдал, и может
 * передумать. Отдельный DTO нужен потому, что набор подписей разный:
 * распределённой группе нужны часы кандидатов, закреплённой — фамилия
 * исполнителя и подпись того, кто закрепил.
 *
 * Тот же DTO обслуживает меню «Мои операции»: там к закреплённым
 * работам добавляются операции получения комплектации, и различает их
 * поле {@code source}.
 *
 * @param operationId   операция справочника — ключ группы
 * @param operationCode шифр операции
 * @param operationName наименование операции
 * @param plannedDate   дата плана этой группы
 * @param rowCount      сколько экземпляров операции в группе
 * @param totalHours    суммарная трудоёмкость группы, человеко-часы
 * @param orderNumbers  заказы покупателя, которым принадлежат строки
 * @param executorName  исполнитель группы, если он закреплен
 * @param source        природа группы: «Распределено» или «Получение
 *                      комплектации» — в «Мои операции» две природы
 *                      смешиваются в один список
 * @param ownWork       группа закреплена планом, а не решением мастера:
 *                      получение комплектации либо операция с
 *                      руководящей ролью исполнителя. Такую работу нельзя
 *                      снять и нельзя переложить на подчинённого
 * @param instances     экземпляры операции: номер изделия, часы и
 *                      признак, можно ли провести этот экземпляр
 * @param serialNumbers серийные номера группы без повторов — подпись
 *                      строки таблицы до раскрытия панели
 * @param itemNames     наименования изделий группы без повторов
 * @param isDevice      группа относится к заказу на приборы
 *                      (GROUP_DEVICE): по этому признаку шаблон
 *                      переключает заголовки «Ячейки» ↔ «Приборы»
 */
public record AssignedOperationView(
        Long operationId,
        String operationCode,
        String operationName,
        LocalDate plannedDate,
        long rowCount,
        BigDecimal totalHours,
        List<String> orderNumbers,
        String executorName,
        String source,
        boolean ownWork,
        List<OperationInstance> instances,
        List<String> serialNumbers,
        List<String> itemNames,
        boolean isDevice
) {

    /**
     * Серийные номера группы одной строкой — та же подпись, что в
     * очереди распределения, чтобы оба списка читались одинаково.
     */
    public String serialsLabel() {
        if (serialNumbers == null || serialNumbers.isEmpty()) {
            return null;
        }

        String joined = String.join(", ", serialNumbers.stream()
                .limit(LABEL_LIMIT)
                .toList());

        return serialNumbers.size() > LABEL_LIMIT
                ? joined + " … всего " + serialNumbers.size()
                : joined;
    }

    /**
     * Наименование изделия главной строкой — та же подпись, что в
     * очереди распределения: полное обозначение занимает несколько
     * строк, поэтому показывается первое, а их число — счётчиком.
     */
    public String itemNameLabel() {
        if (itemNames == null || itemNames.isEmpty()) {
            return null;
        }

        String first = itemNames.get(0).trim();

        return itemNames.size() > 1
                ? first + " … ещё " + (itemNames.size() - 1)
                : first;
    }

    /** Все наименования группы — выводятся списком в панели раскрытия. */
    public List<String> distinctItemNames() {
        return itemNames == null ? List.of() : itemNames;
    }

    /**
     * Сколько экземпляров ждёт предшественника — по этой цифре
     * строка таблицы помечается другим цветом.
     *
     * Считаются только те экземпляры, которым кнопка «Провести
     * операцию» положена по назначению: у получения комплектации её
     * нет ни у одного изделия, и помечать такую группу ожидающей
     * означало бы обещать действие, которого в ней не предусмотрено.
     */
    public long blockedCount() {
        if (instances == null) {
            return 0L;
        }

        if (ownWork) {
            return 0L;
        }

        return instances.stream()
                .filter(inst -> inst.blocked() && !inst.completed())
                .count();
    }

    /** Есть ли в группе заблокированные экземпляры. */
    public boolean hasBlocked() {
        return blockedCount() > 0;
    }

    private static final DateTimeFormatter RU_DATE =
            DateTimeFormatter.ofPattern("dd.MM.yyyy");

    /** Сколько изделий перечисляется в подписи до обрезки. */
    private static final int LABEL_LIMIT = 4;

    /** Подпись группы для заголовка блока: «Сборка узла». */
    public String title() {
        return operationName == null || operationName.isBlank()
                ? "операция " + operationId
                : operationName.trim();
    }

    /** Дата плана в привычном формате — диалект java8time не подключён. */
    public String formattedDate() {
        return plannedDate == null ? "—" : plannedDate.format(RU_DATE);
    }

    /**
     * Дата плана параметром запроса: ISO-формат, который читает
     * контроллер, а не подпись для таблицы.
     *
     * Массив «операция + дата плана» — ключ группы (см.
     * WorkshopDistributionService#groupAssigned), поэтому массовое
     * проведение вызывается именно этой парой.
     */
    public String dateParam() {
        return plannedDate == null ? "" : plannedDate.toString();
    }

    /**
     * Заказы группы одной строкой: «ЗП-12, ЗП-18».
     */
    public String ordersLabel() {
        return orderNumbers == null || orderNumbers.isEmpty()
                ? "—"
                : String.join(", ", orderNumbers);
    }

    /**
     * Срок группы истёк, а факт не внесён — просрочка.
     *
     * Группа считается просроченной, если хотя бы один её
     * незакрытый экземпляр стоит с плановой датой в прошедшем:
     * закрытые экземпляры просрочены быть не могут, и строка, где
     * всё уже проведено, не несёт этого признака.
     */
    public boolean overdue() {
        if (instances == null || instances.isEmpty()
                || plannedDate == null
                || !plannedDate.isBefore(LocalDate.now())) {
            return false;
        }

        return instances.stream()
                .anyMatch(inst -> !inst.completed());
    }

    /**
     * Дата плана с признаком просрочки: «12.02.2026» или
     * «12.02.2026 (просрочено)».
     */
    public String plannedDateLabel() {
        return overdue()
                ? formattedDate() + " (просрочено)"
                : formattedDate();
    }

    /**
     * Заказы на производство (ЗНП) группы одной строкой: «ЗНП-2026-14,
     * ЗНП-2026-15». Собираются по экземплярам группы: номер ЗНП живёт
     * в экземпляре, а не в группе, и до привязки колонка остаётся
     * прочерком — работа ещё не подчинена заказу на производство.
     */
    public String znpLabel() {
        if (instances == null || instances.isEmpty()) {
            return "—";
        }

        List<String> numbers = instances.stream()
                .map(OperationInstance::znpNumber)
                .filter(number -> number != null && !number.isBlank())
                .map(String::trim)
                .distinct()
                .toList();

        return numbers.isEmpty() ? "—" : String.join(", ", numbers);
    }

    /** Трудоёмкость группы без хвостовых нулей. */
    public String hoursLabel() {
        if (totalHours == null) {
            return "—";
        }

        return totalHours.setScale(1, RoundingMode.HALF_UP)
                .stripTrailingZeros()
                .toPlainString();
    }

    /** Исполнитель или пояснение, что его не назначали. */
    public String executorLabel() {
        return executorName == null || executorName.isBlank()
                ? "не назначен"
                : executorName.trim();
    }

    /**
     * Изделия группы одной строкой: «поз. 3 · экз. 1, поз. 3 · экз. 2».
     *
     * Номер изделия исполнитель обязан видеть сразу, без раскрытия
     * строки: он определяет, какой именно экземпляр закрывать. Список
     * обрезается, иначе позиция на двадцать изделий растянула бы
     * строку таблицы — полный перечень остаётся в раскрывающемся
     * блоке.
     */
    public String instancesLabel() {
        if (instances == null || instances.isEmpty()) {
            return "—";
        }

        String joined = String.join(", ", instances.stream()
                .map(OperationInstance::productLabel)
                .limit(LABEL_LIMIT)
                .toList());

        return instances.size() > LABEL_LIMIT
                ? joined + " … всего " + instances.size()
                : joined;
    }

    /** Сколько экземпляров уже проведено — прогресс по группе. */
    public long completedCount() {
        if (instances == null) {
            return 0L;
        }

        return instances.stream().filter(OperationInstance::completed).count();
    }

    /**
     * Закрыта ли группа целиком — по этому признаку она уходит из
     * закреплённых работ в проведённые.
     *
     * Перенос считается группой, а не экземпляром, потому что строка
     * списка — именно группа «операция + дата плана»: разрезать её
     * между двумя половинами означало бы показать исполнителю строку без
     * части её экземпляров, и остаток работы перестал бы сходиться с
     * числом в шапке. Группа, где закрыт хотя бы один экземпляр,
     * остаётся в закреплённых работах — там виден и прогресс, и то, что
     * ещё осталось.
     */
    public boolean allCompleted() {
        if (instances == null || instances.isEmpty()) {
            return false;
        }

        return instances.stream().allMatch(OperationInstance::completed);
    }

    /**
     * Сколько экземпляров группа позволяет закрыть массово.
     *
     * Считается по тому же праву, что рисует кнопку единичного
     * проведения, но без экземпляров с контролируемыми параметрами:
     * они закрываются только формой отметки, и массовое проведение их
     * пропускает. Кнопка «Провести все» обязана обещать ровно то
     * число, которое она закроет.
     */
    public long bulkCompletableCount() {
        if (instances == null) {
            return 0L;
        }

        return instances.stream().filter(OperationInstance::bulkCompletable).count();
    }

    /** Есть ли что закрывать массово — по этой цифре кнопка появляется. */
    public boolean hasBulkCompletable() {
        return bulkCompletableCount() > 0;
    }

    /**
     * Проводимые массово экземпляры — их идентификаторы строк графика.
     *
     * Состав считает сервер по своему же списку (см.
     * MyOperationsController#completeGroup), а не форма: чужой или уже
     * закрытый экземпляр в запросе не появляется, потому что его просто
     * нет в перечне, который видит этот пользователь.
     */
    public List<Long> bulkCompletableRowIds() {
        if (instances == null) {
            return List.of();
        }

        return instances.stream()
                .filter(OperationInstance::bulkCompletable)
                .map(OperationInstance::rowId)
                .filter(java.util.Objects::nonNull)
                .toList();
    }

    /**
     * Сколько проводимых экземпляров требуют отметки параметров.
     *
     * Подпись рядом с массовой кнопкой: исполнитель видит, что часть
     * работы останется незакрытой и почему, — иначе неполный результат
     * выглядел бы как сбой кнопки.
     */
    public long controlParamCount() {
        if (instances == null) {
            return 0L;
        }

        return instances.stream()
                .filter(inst -> inst.canComplete() && inst.needsControlParams())
                .count();
    }
}