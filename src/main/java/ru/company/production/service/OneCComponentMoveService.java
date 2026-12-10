package ru.company.production.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.company.production.entity.AppUser;
import ru.company.production.entity.ComponentMoveDestination;
import ru.company.production.entity.InputControlComponent;
import ru.company.production.entity.InputControlComponentMove;
import ru.company.production.entity.OneCMoveTask;
import ru.company.production.repository.InputControlComponentMoveRepository;
import ru.company.production.repository.InputControlComponentRepository;
import ru.company.production.repository.OneCMoveTaskRepository;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Разбор заявки входного контроля и оформление перемещений в 1С.
 *
 * Контролёр указывает, сколько из позиции годно и сколько в брак, а
 * приложение превращает это в документы «Перемещение товаров».
 *
 * Почему документов два, а не один. У перемещения в 1С ровно один
 * склад-получатель, поэтому годное («Склад ТМЦ») и брак («Изолятор
 * брака») физически не могут оказаться в одном документе. Направления
 * брака при этом сливаются в один документ: возврат поставщику и
 * окончательный брак лежат в изоляторе одной полкой (V114), и
 * плодить на них документы значило бы плодить проводки.
 *
 * Почему текст, а не проводка. Внешние соединения с базой
 * «Альбатрос» запрещены политикой администратора, поэтому
 * COM-обмен недоступен, а внешней обработки (.epf) у пользователей
 * нет — доступ к конфигуратору закрыт. Остаётся буфер обмена:
 * приложение готовит реквизиты и строку табличной части, контролёр
 * переносит их в открытую форму перемещения вставкой. Отсюда и
 * «открыть» вместо «провести»: код внутри 1С не выполняется, и
 * нажатие «Провести» остаётся за человеком, пока настройка
 * {@code move.post_document} не включена.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class OneCComponentMoveService {

    /** Разделитель колонок: 1С принимает строку табличной части по табуляции. */
    private static final String TAB = "\t";

    /** Маркер, с которого в payload начинается строка табличной части. */
    public static final String PART_MARKER = "[ТАБЛИЧНАЯ ЧАСТЬ]";

    private static final DateTimeFormatter DATE =
            DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm");

    private final InputControlComponentRepository journalRepository;
    private final InputControlComponentMoveRepository moveRepository;
    private final OneCMoveTaskRepository taskRepository;
    private final OneCMoveSettingsService settings;

    /* ------------------------------------------------------------
       РАСПРЕДЕЛЕНИЕ
       ------------------------------------------------------------ */

    /**
     * Строки распределения одной заявки.
     *
     * Пустой список — нормальное состояние: контролёр ещё не
     * разбирал позицию, и отсутствие строк не ошибка.
     */
    @Transactional(readOnly = true)
    public List<InputControlComponentMove> findMoves(Long componentId) {
        return moveRepository.findByComponentIdOrderById(componentId);
    }

    /**
     * Суммы распределения по направлениям заявки.
     *
     * Возвращает все четыре направления, включая нулевые: перечню
     * нужно показать «брак: 0», а не пустую клетку, иначе ноль
     * неотличим от «контролёр не дошёл».
     */
    @Transactional(readOnly = true)
    public Map<ComponentMoveDestination, Integer> sums(Long componentId) {
        Map<ComponentMoveDestination, Integer> sums =
                new EnumMap<>(ComponentMoveDestination.class);

        for (ComponentMoveDestination destination
                : ComponentMoveDestination.values()) {
            sums.put(destination, 0);
        }

        for (Object[] row : moveRepository.sumByDestination(componentId)) {
            sums.put((ComponentMoveDestination) row[0],
                    ((Number) row[1]).intValue());
        }

        return sums;
    }

    /**
     * Заменяет распределение заявки на введённое с экрана.
     *
     * Полная замена, а не дополнении: экран показывает все строки
     * сразу, и сохранение обязано сохранить ровно то, что видно.
     * Иначе удалённая контролёром строка продолжила бы ездить в 1С.
     *
     * Сумма распределения не имеет права превышать количество по
     * сопроводительному документу: переместить больше, чем
     * пришло, нельзя, и 1С это не проверит — она проведёт документ
     * с тем, что ей дали.
     */
    @Transactional
    public List<InputControlComponentMove> saveMoves(
            Long componentId,
            Map<ComponentMoveDestination, Integer> quantities,
            AppUser author
    ) {
        InputControlComponent component = requireComponent(componentId);

        moveRepository.deleteAll(
                moveRepository.findByComponentIdOrderById(componentId)
        );

        /* deleteAll в том же флаше не уходит в базу до чтения, а
           перечню после сохранения нужны только что внесённые
           строки — flush ставит удаление раньше вставки. */
        moveRepository.flush();

        Map<ComponentMoveDestination, Integer> entered =
                quantities == null ? Map.of() : quantities;

        int total = 0;

        for (ComponentMoveDestination destination
                : ComponentMoveDestination.values()) {

            int quantity = entered.getOrDefault(destination, 0);

            if (quantity <= 0) {
                continue;
            }

            InputControlComponentMove move = new InputControlComponentMove();
            move.setComponent(component);
            move.setDestination(destination);
            move.setQuantity(quantity);
            move.setCreatedBy(author);

            moveRepository.save(move);

            total += quantity;
        }

        Integer declared = component.getTotalQuantity();

        if (declared != null && declared > 0 && total > declared) {
            throw new IllegalArgumentException(
                    "Распределение больше количества по документу: "
                            + total + " против " + declared
            );
        }

        return moveRepository.findByComponentIdOrderById(componentId);
    }

    /* ------------------------------------------------------------
       ОФОРМЛЕНИЕ ПЕРЕМЕЩЕНИЙ
       ------------------------------------------------------------ */

    /**
     * Готовит документы перемещения по заявке.
     *
     * Одна задача на склад-получатель: годное отдельно, весь брак
     * отдельно. Направление без количества задачу не порождает —
     * пустое перемещение в 1С не проводят.
     *
     * Задачи сохраняются в историю сразу: с этого момента контролёр
     * видит, что оформлял, и повторный клик не выглядит первым.
     */
    @Transactional
    public List<OneCMoveTask> formTasks(Long componentId, AppUser author) {
        InputControlComponent component = requireComponent(componentId);

        Map<ComponentMoveDestination, Integer> sums = sums(componentId);

        if (sums.values().stream().allMatch(quantity -> quantity == 0)) {
            throw new IllegalStateException(
                    "Нечего перемещать: распределите количество позиции"
            );
        }

        boolean postDocument = settings.flag(OneCMoveSettingsService.POST_DOCUMENT);

        List<OneCMoveTask> tasks = new ArrayList<>();

        /* Годное и брак едут разными документами: склад-получатель
           у перемещения один. Направления брака сливаются, поэтому
           сумма считается по всем, что не на склад. */
        int good = sums.get(ComponentMoveDestination.GOOD);

        int scrap = sums.get(ComponentMoveDestination.ISOLATOR)
                + sums.get(ComponentMoveDestination.SUPPLIER_RETURN)
                + sums.get(ComponentMoveDestination.FINAL_SCRAP);

        if (good > 0) {
            tasks.add(saveTask(component, ComponentMoveDestination.GOOD,
                    good, postDocument, author));
        }

        if (scrap > 0) {
            tasks.add(saveTask(component, ComponentMoveDestination.ISOLATOR,
                    scrap, postDocument, author));
        }

        return tasks;
    }

    /** Задачи заявки в порядке формирования, свежие сверху. */
    @Transactional(readOnly = true)
    public List<OneCMoveTask> findTasks(Long componentId) {
        return taskRepository.findByComponentId(componentId);
    }

    /**
     * Отметка, что контролёр перенёс текст в 1С.
     *
     * Статус меняет только человек: приложение не видит, что
     * произошло в форме 1С, и выдумывать «документ создан» было бы
     * подделкой истории.
     */
    @Transactional
    public void markCopied(Long taskId) {
        OneCMoveTask task = taskRepository.findById(taskId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Задача не найдена"
                ));

        if ("FORMED".equals(task.getStatus())) {
            task.setStatus("COPIED");
            taskRepository.save(task);
        }
    }

    /** Подтверждение, что документ в 1С создан и, если нужно, проведён. */
    @Transactional
    public void markConfirmed(Long taskId) {
        OneCMoveTask task = taskRepository.findById(taskId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Задача не найдена"
                ));

        task.setStatus("CONFIRMED");
        task.setConfirmedAt(LocalDateTime.now());
        taskRepository.save(task);
    }

    /**
     * Реквизиты шапки для показа и переноса в форму 1С.
     *
     * Ответственный подставляется из учётной записи, которая открыла
     * экран: вкладка «Дополнительно» обязана показать того же
     * человека, что вошёл в 1С, и расхождение видно только рядом —
     * поэтому оба имени показываются вместе.
     */
    @Transactional(readOnly = true)
    public Map<String, String> headerOf(OneCMoveTask task, AppUser author) {
        Map<String, String> header = new LinkedHashMap<>();

        header.put("Организация", settings.value(OneCMoveSettingsService.ORGANIZATION));
        header.put("Дата", LocalDateTime.now().format(DATE));
        header.put("Склад отправитель", settings.value(OneCMoveSettingsService.WAREHOUSE_FROM));
        header.put("Склад получатель", task.getWarehouseTo());
        header.put("Подразделение", settings.value(OneCMoveSettingsService.DIVISION));
        header.put("Ответственный", fullName(author));
        header.put("Счёт учёта отправителя", settings.value(OneCMoveSettingsService.ACCOUNT_FROM));
        header.put("Счёт учёта получателя", settings.value(OneCMoveSettingsService.ACCOUNT_TO));
        header.put("Качество", settings.value(OneCMoveSettingsService.QUALITY));
        header.put("Отразить в", reflectLabel());

        return header;
    }

    /** Текст строки табличной части из payload: то, что вставляют в 1С. */
    public static String positionsOf(OneCMoveTask task) {
        String payload = task.getPayload();

        if (payload == null) {
            return "";
        }

        int marker = payload.indexOf(PART_MARKER);

        return marker < 0 ? payload : payload.substring(marker).trim();
    }

    /* ------------------------------------------------------------
       ВНУТРЕННЕЕ
       ------------------------------------------------------------ */

    /** Одна задача направления: реквизиты, текст и след в истории. */
    private OneCMoveTask saveTask(
            InputControlComponent component,
            ComponentMoveDestination destination,
            int quantity,
            boolean postDocument,
            AppUser author
    ) {
        String warehouseFrom =
                settings.value(OneCMoveSettingsService.WAREHOUSE_FROM);
        String warehouseTo = settings.value(destination.warehouseSettingKey());

        OneCMoveTask task = new OneCMoveTask();
        task.setComponent(component);
        task.setDestination(destination);
        task.setQuantity(quantity);
        task.setWarehouseFrom(warehouseFrom);
        task.setWarehouseTo(warehouseTo);
        task.setPostDocument(postDocument);
        task.setStatus("FORMED");
        task.setCreatedAt(LocalDateTime.now());
        task.setCreatedBy(author);
        task.setPayload(buildPayload(component, quantity, warehouseFrom,
                warehouseTo, postDocument));

        return taskRepository.save(task);
    }

    /**
     * Текст для переноса в форму перемещения.
     *
     * Две части. Первая — реквизиты шапки: их в 1С вставляют в
     * поля формы по очереди, автоматической вставки в шапку нет.
     * Вторая — строка табличной части одним рядом: её вставляют в
     * свободную строку таблицы, и 1С сама раскладывает значения по
     * колонкам.
     *
     * Колонки строки держат порядок типовой формы перемещения
     * (артикул, номенклатура, характеристика, серия, количество,
     * единица, коэффициент): вставка идёт по позиции колонки, и
     * переставленные местами артикул с наименованием дали бы
     * документ, где номенклатура выбрана по чужому артикулу.
     */
    private String buildPayload(
            InputControlComponent component,
            int quantity,
            String warehouseFrom,
            String warehouseTo,
            boolean postDocument
    ) {
        StringBuilder text = new StringBuilder();

        text.append("ПЕРЕМЕЩЕНИЕ ТОВАРОВ (товары, продукция)").append('\n');
        text.append("Организация:        ")
                .append(settings.value(OneCMoveSettingsService.ORGANIZATION))
                .append('\n');
        text.append("Склад отправитель: ").append(warehouseFrom).append('\n');
        text.append("Склад получатель:  ").append(warehouseTo).append('\n');
        text.append("Подразделение:     ")
                .append(settings.value(OneCMoveSettingsService.DIVISION))
                .append('\n');
        text.append("Счёт учёта отправителя: ")
                .append(settings.value(OneCMoveSettingsService.ACCOUNT_FROM))
                .append('\n');
        text.append("Счёт учёта получателя:  ")
                .append(settings.value(OneCMoveSettingsService.ACCOUNT_TO))
                .append('\n');
        text.append("Качество:            ")
                .append(settings.value(OneCMoveSettingsService.QUALITY))
                .append('\n');
        text.append("Отразить в:          ")
                .append(reflectLabel())
                .append('\n');
        text.append("Режим:               ")
                .append(postDocument
                        ? "записать и провести"
                        : "только записать (проведение проверяют глазами)")
                .append('\n');
        text.append('\n');
        text.append(PART_MARKER).append('\n');
        text.append(String.join(TAB,
                blank(component.getArticle()),
                blank(component.getProductName()),
                "",
                "",
                String.valueOf(quantity),
                "шт",
                "1,000"
        )).append('\n');

        return text.toString();
    }

    /** Текст признака отражения — как в чекбоксах типовой формы. */
    private String reflectLabel() {
        StringBuilder label = new StringBuilder();

        if (settings.flag(OneCMoveSettingsService.REFLECT_ACCOUNTING)) {
            label.append("упр. учет, бух. учет");
        } else {
            label.append("регистры не трогать");
        }

        if (settings.flag(OneCMoveSettingsService.REFLECT_TAX)) {
            label.append(", нал. учет");
        }

        return label.toString();
    }

    private InputControlComponent requireComponent(Long componentId) {
        return journalRepository.findDetailedById(componentId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Запись журнала не найдена"
                ));
    }

    /** Полное имя пользователя, как его печатает журнал. */
    private static String fullName(AppUser user) {
        if (user == null) {
            return "—";
        }

        String fullName = user.getFullName();

        return fullName != null && !fullName.isBlank()
                ? fullName
                : user.getUsername();
    }

    private static String blank(String value) {
        return value == null ? "" : value.trim();
    }
}
