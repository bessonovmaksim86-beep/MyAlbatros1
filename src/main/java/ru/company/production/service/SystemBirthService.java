package ru.company.production.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.company.production.entity.AppUser;
import ru.company.production.entity.ItemLinkType;
import ru.company.production.entity.OrderScheduleRow;
import ru.company.production.entity.Operation;
import ru.company.production.entity.ProductClassifier;
import ru.company.production.entity.ProductSerial;
import ru.company.production.entity.ProductSerialStatus;
import ru.company.production.entity.ProductType;
import ru.company.production.entity.ProductionItemLink;
import ru.company.production.entity.ProductionOrder;
import ru.company.production.repository.OrderScheduleRowRepository;
import ru.company.production.repository.ProductSerialRepository;
import ru.company.production.repository.ProductionItemLinkRepository;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Рождение системы: выдача номера, состав, переподпись экземпляра.
 *
 * Система — изделие, образуемое на операции привязки из датчика и
 * (необязательно) прибора. До этой операции системы в реестре нет
 * вовсе: исполнитель вводит серийники, сервис собирает из них
 * изделие, выдаёт ему номер и переключает строки плана с датчика на
 * систему.
 *
 * ТРИ СЛЕДСТВИЯ, определяющие конструкцию сервиса.
 *
 * 1. НОМЕР СИСТЕМЫ НАСЛЕДУЕТСЯ ОТ ПРИБОРА (V107).
 *    Серия системы есть серия прибора: 3007 + 55555 → 300755555.
 *    Прежний порядок (max+1 по классификатору) для системы неприменим:
 *    заранее неизвестно, какой прибор в неё войдёт, а резерв позиции
 *    (V45) занял бы серию, под которую система не попадёт.
 *    Область «D<прибор>» запрещает вторую систему на тот же прибор
 *    уникальным ключом, а не текстом ошибки.
 *    Система без прибора остаётся на ряду классификатора — донора
 *    серии нет, датчиков в составе несколько.
 *
 * 2. ЭКЗЕМПЛЯР ПЕРЕПОДПИСЫВАЕТСЯ, А НЕ СОЗДАЁТСЯ ЗАНОВО.
 *    Строки плана системы существовали до рождения номера
 *    (instance_index, V43), и после привязки непроведённые из них
 *    обязаны подписываться системой (instance_serial_id, V104).
 *    Проведённые строки — история датчика, их не переписывают:
 *    «проверка датчика» обязана остаться за датчиком, иначе паспорт
 *    потерял бы, кто настраивал деталь до сборки.
 *
 * 3. ДАТЧИК НЕ ИСЧЕЗАЕТ — ОН ВНУТРИ СИСТЕМЫ.
 *    Связь пишется в production_item_links (V17), а не «съедает»
 *    номер датчика. На складе и в паспорте датчик виден как часть
 *    изделия, а не как свободная позиция.
 *
 * СОСТАВ ЧИТАЕТСЯ ИЗ КЛАССИФИКАТОРА, А НЕ ИЗ ФОРМЫ.
 * system_components (V11) задаёт, какие роды датчиков и какой прибор
 * входят в систему и в каком количестве. Форма привязки обязана
 * требовать ровно этот перечень: исполнитель не вправе добавить в
 * изделие деталь, которой в нём по классификатору нет, и не вправе
 * пропустить обязательную. Проверки состава держит
 * {@link SystemBindingService}, здесь — сама запись.
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class SystemBirthService {

    private final ProductSerialRepository serialRepository;
    private final ProductionItemLinkRepository linkRepository;
    private final OrderScheduleRowRepository scheduleRowRepository;
    private final SerialMovementJournalService journal;

    /**
     * Собрать систему из датчиков и, если классификатор требует,
     * прибора.
     *
     * Метод идемпотентен по отношению к уже рождённой системе:
     * повторный вызов с той же строкой графика возвращает существующий
     * номер и не создаёт дубликатов состава. Повтор возможен, потому
     * что форму привязки открывают несколько раз — исполнитель правит
     * номер датчика, меняет прибор, — а система обязана остаться
     * одной.
     *
     * Возвращается экземпляр системы: вызывающему нужен её номер для
     * подписи строки и сообщения об успехе.
     */
    @Transactional
    public ProductSerial birth(OrderScheduleRow row,
                               ProductClassifier systemClassifier,
                               ProductSerial device,
                               List<ProductSerial> sensors,
                               AppUser user) {

        ProductionOrder order = row == null ? null : row.getProductionOrder();
        Operation operation = row == null ? null : row.getOperation();

        requireSystemClassifier(systemClassifier);

        /*
         * Уже рождённая система — тот же экземпляр, а не новый номер.
         *
         * Повторная привязка правит состав, а не пересобирает
         * изделие: иначе исполнитель, исправивший опечатку в номере
         * датчика, получил бы вторую систему, а прежняя осталась бы
         * висеть в реестре пустой.
         */
        ProductSerial existing = systemOf(row);

        if (existing != null) {
            requireSameClassifier(existing, systemClassifier);

            bindComposition(existing, device, sensors, order, operation, user);

            return existing;
        }

        /*
         * Прибор задаёт серию, поэтому проверяется до выдачи номера:
         * номер, выданный занятому прибору, откатывать пришлось бы
         * удалением из реестра, а ряд систем получил бы пропуск.
         */
        if (device != null) {
            requireDevice(device);
            requireDeviceFree(device);
        }

        ProductSerial system = newSerial(systemClassifier, device, order);

        system.setStatus(ProductSerialStatus.IN_WORK);

        /*
         * saveAndFlush обязателен: numbering_key — сгенерированный
         * столбец, и без записи в БД приложение не узнает ни области
         * нумерации, ни того, что уникальный ключ не нарушен.
         */
        ProductSerial saved = serialRepository.saveAndFlush(system);

        bindComposition(saved, device, sensors, order, operation, user);

        /*
         * Экземпляр переписывается сразу после рождения номера:
         * исполнитель обязан видеть систему в «Мои операции» и в
         * строке графика, а не только в реестре. Проведённые строки
         * не трогаются — см. обоснование в заголовке (п. 2).
         */
        rebindInstanceRows(row, saved);

        journal.recordSystemCreated(saved, device, order, user,
                LocalDateTime.now());

        return saved;
    }

    /**
     * Система, уже привязанная к экземпляру строки; null — ещё не
     * собрана.
     *
     * Читается из instance_serial_id, а не выводится из состава
     * заказа: это единственный надёжный признак того, что экземпляр
     * перешёл на систему.
     */
    @Transactional(readOnly = true)
    public ProductSerial systemOf(OrderScheduleRow row) {
        return row == null ? null : row.getInstanceSerial();
    }

    /**
     * Строка лежит после операции привязки — её экземпляр подписан
     * системой.
     *
     * Нужен проведению и распределению: такую строку нельзя
     * подписывать серийником выпуска по instance_index — i-й номер
     * выпуска это датчик, а не система.
     *
     * Сравнение с null не разыменовывает lazy-связь, поэтому метод
     * безопасен и вне сессии.
     */
    public boolean isAfterBirth(OrderScheduleRow row) {
        return row != null && row.getInstanceSerial() != null;
    }

    /**
     * Возврат БТК со строки привязки: система остаётся жить, со
     * строк после неё снимается подпись экземпляра.
     *
     * Аналогия с ячейкой (CellInstrumentBinding): привязка — факт
     * проведения, отменили проведение — отменили и привязку. Но саму
     * систему не удаляем: переделка идёт по тому же техпроцессу и
     * должна вернуться тем же номером, иначе рвётся трек в
     * испытаниях, паспорте и складе.
     *
     * Строки после ОТМЕНЁННОЙ операции возвращаются на обычный ряд
     * (выпуск, instance_index), потому что исполнитель может сменить
     * и датчик, и прибор: состав пересоберётся при новом проведении.
     * Оставлять за ними систему нельзя — на промежуточном времени
     * они повисли бы на отозванном составе.
     *
     * Если же снимают проведение операции ПОСЛЕ привязки
     * (например, испытаний), состав и подпись не трогаем: привязка
     * всё ещё проведена.
     *
     * @return число снятых подписей.
     */
    @Transactional
    public int detachAfterUnwrittenBirth(OrderScheduleRow unwritten) {
        if (unwritten == null) {
            return 0;
        }
        ProductSerial system = unwritten.getInstanceSerial();
        if (system == null) {
            return 0;                       // ряд жил обычный выпуском
        }
        Operation operation = unwritten.getOperation();
        Long operationId = operation == null ? null : operation.getId();
        if (operationId == null
                || !linkRepository.isBirthOperation(system.getId(),
                        operationId)) {
            return 0;                       // привязка остаётся в силе
        }
        int detached = 0;
        for (OrderScheduleRow row : followingRows(unwritten)) {
            if (row.getInstanceSerial() != null) {
                row.setInstanceSerial(null);
                scheduleRowRepository.save(row);
                detached++;
            }
        }
        log.info("Привязка системы {} к строке {} отозвана, "
                + "подписей снято: {}", system.getFullNumber(),
                unwritten.getId(), detached);
        return detached;
    }

    /**
     * Состав системы — датчики и прибор одним списком.
     *
     * Нужен форме и паспорту: исполнитель обязан видеть внесённое, а
     * не сверять по чужим перечням.
     */
    @Transactional(readOnly = true)
    public List<ProductionItemLink> compositionOf(ProductSerial system) {

        if (system == null || system.getId() == null) {
            return List.of();
        }

        return linkRepository.findCompositionOf(system.getId());
    }

    /* ============================================================
       НОМЕР
       ============================================================ */

    /**
     * Новый экземпляр системы: код классификатора + серия.
     *
     * С прибором — серия прибора, область «D<прибор>» (V107); без
     * прибора — обычный ряд классификатора, как у прибора и ячейки.
     */
    private ProductSerial newSerial(ProductClassifier classifier,
                                    ProductSerial device,
                                    ProductionOrder order) {

        ProductSerial serial = new ProductSerial();

        serial.setProductType(ProductType.SYSTEM);
        serial.setProductClassifier(classifier);
        serial.setIssuedProductionOrder(order);

        if (device != null) {
            serial.setDeviceSerial(device);
            serial.setSerial(device.getSerial());
        } else {
            serial.setSerial(nextFreeSerial(classifier));
        }

        return serial;
    }

    /**
     * Следующая свободная серия ряда классификатора — для системы без
     * прибора.
     *
     * Тот же порядок, что у SerialIssueService#firstFreeSerial: область
     * по классификатору, первый свободный номер от start_serial
     * (V86), пропуская занятые номера реестра.
     *
     * SerialIssueService не переиспользуется напрямую: он выводит тип
     * из классификатора и возвращает незаполненную сущность, а
     * системе нужна своя ветка нумерации (серия от прибора) и запись
     * device_serial_id — иначе два сервиса разошлись бы в правилах.
     */
    private int nextFreeSerial(ProductClassifier classifier) {

        String key = SerialNumbering.keyFor(classifier);

        int start = classifier.getStartSerialOrOne();

        Integer max = serialRepository.findMaxSerialByNumberingKey(key);

        int maxUsed = max == null ? 0 : max;

        int candidate = start;

        if (start <= maxUsed) {
            Set<Integer> used = new HashSet<>(
                    serialRepository.findSerialsInRange(
                            key, start, maxUsed
                    )
            );

            while (candidate <= maxUsed && used.contains(candidate)) {
                candidate++;
            }
        }

        while (candidate <= SerialNumbering.MAX_SERIAL
                && serialRepository.existsByNumberingKeyAndSerial(
                        key, candidate)) {
            candidate++;
        }

        if (candidate > SerialNumbering.MAX_SERIAL) {
            throw new IllegalStateException(
                    "Серии системы «" + classifier.getCode()
                            + "» исчерпаны: пятизначной нумерации не хватает"
            );
        }

        return candidate;
    }

    /* ============================================================
       СОСТАВ
       ============================================================ */

    /**
     * Записать вход составных частей в систему.
     *
     * Уже внесённый номер игнорируется: исполнитель мог добавить
     * датчик раньше, и правка прибора не обязана откатывать
     * сделанное, а вторая строка той же связи отклонилась бы
     * уникальным ключом uk_production_item_link.
     */
    private void bindComposition(ProductSerial system,
                                 ProductSerial device,
                                 List<ProductSerial> sensors,
                                 ProductionOrder order,
                                 Operation operation,
                                 AppUser user) {

        LocalDateTime now = LocalDateTime.now();

        if (device != null && !isBound(system, device)) {
            linkRepository.save(newLink(
                    system, device, ItemLinkType.SYSTEM_TO_DEVICE,
                    order, operation, user));

            journal.recordEnteredSystem(device, system, order, user, now);
        }

        if (sensors == null) {
            return;
        }

        for (ProductSerial sensor : sensors) {

            if (sensor == null || isBound(system, sensor)) {
                continue;
            }

            linkRepository.save(newLink(
                    system, sensor, ItemLinkType.SYSTEM_TO_SENSOR,
                    order, operation, user));

            journal.recordEnteredSystem(sensor, system, order, user, now);
        }
    }

    private boolean isBound(ProductSerial system, ProductSerial part) {

        if (system.getId() == null || part.getId() == null) {
            return false;
        }

        return linkRepository.isBound(system.getId(), part.getId());
    }

    private static ProductionItemLink newLink(
            ProductSerial system,
            ProductSerial part,
            ItemLinkType type,
            ProductionOrder order,
            Operation operation,
            AppUser user) {

        ProductionItemLink link = new ProductionItemLink();

        link.setParentSerial(system);
        link.setChildSerial(part);
        link.setLinkType(type);
        link.setProductionOrder(order);
        link.setOperation(operation);
        link.setCreatedBy(user);

        return link;
    }

    /* ============================================================
       ПЕРЕПОДПИСЬ ЭКЗЕМПЛЯРА
       ============================================================ */

    /**
     * Перевести непроведённые строки экземпляра на систему.
     *
     * Граница — сама строка привязки: она уже проведена (проведение и
     * вызывает рождение), и всё, что идёт после неё в маршруте,
     * обязано читаться системой. Строки до неё остаются за датчиком.
     *
     * Снятие проведения работает в обратную сторону: при возврате БТК
     * (V88) подпись снимается вместе с фактом, иначе переделка строки
     * настройки подписывалась бы системой, которой на момент настройки
     * ещё не существовало.
     */
    private void rebindInstanceRows(OrderScheduleRow birthRow,
                                    ProductSerial system) {

        for (OrderScheduleRow row : followingRows(birthRow)) {
            row.setInstanceSerial(system);
        }
    }

    /**
     * Непроведённые строки того же экземпляра после операции
     * привязки.
     *
     * Порядок задаёт seq маршрута (V43), а не идентификатор: строки
     * создаются пачкой, и порядок вставки мог не совпасть с порядком
     * операций.
     */
    private List<OrderScheduleRow> followingRows(OrderScheduleRow birthRow) {

        if (birthRow == null || birthRow.getSeq() == null) {
            return List.of();
        }

        List<OrderScheduleRow> following = new ArrayList<>();

        for (OrderScheduleRow row : instanceRows(birthRow)) {

            if (row.getSeq() != null
                    && row.getSeq() > birthRow.getSeq()
                    && row.getCompletedAt() == null) {
                following.add(row);
            }
        }

        return following;
    }

    /**
     * Все строки экземпляра — той же позиции и того же номера внутри
     * позиции.
     *
     * Тот же ключ экземпляра, что у ControlReturnService#instanceKey:
     * расхождение разбило бы экземпляр на два набора строк, и
     * испытания остались бы подписаны датчиком.
     */
    private List<OrderScheduleRow> instanceRows(OrderScheduleRow row) {

        ProductionOrder order = row.getProductionOrder();

        if (order != null && order.getId() != null) {
            return scheduleRowRepository
                    .findAllRowsOfProductionOrderInstance(
                            order.getId(),
                            row.getItemPosition(),
                            row.getInstanceIndex());
        }

        if (row.getCustomerOrder() != null
                && row.getCustomerOrder().getId() != null) {

            return scheduleRowRepository.findAllRowsOfInstance(
                    row.getCustomerOrder().getId(),
                    row.getItemPosition(),
                    row.getInstanceIndex());
        }

        return List.of();
    }

    /* ============================================================
       ПРОВЕРКИ
       ============================================================ */

    private static void requireSystemClassifier(ProductClassifier classifier) {

        if (classifier == null) {
            throw new IllegalArgumentException(
                    "Не указан классификатор системы"
            );
        }

        if (classifier.getProductType() != ProductType.SYSTEM) {
            throw new IllegalStateException(
                    "Классификатор «" + classifier.getCode() + "» — "
                            + classifier.getProductType().getDisplayName()
                            + ", а систему собирают классификатором типа "
                            + "«Система»"
            );
        }
    }

    private static void requireSameClassifier(
            ProductSerial system,
            ProductClassifier classifier
    ) {
        ProductClassifier current = system.getProductClassifier();

        if (current != null && !current.getId().equals(classifier.getId())) {
            throw new IllegalStateException(
                    "Экземпляр собран системой «" + current.getCode()
                            + "», а форма требует «" + classifier.getCode()
                            + "» — сменить классификатор системы нельзя"
            );
        }
    }

    private static void requireDevice(ProductSerial device) {

        if (device.getProductType() != ProductType.DEVICE) {
            throw new IllegalStateException(
                    "Номер «" + device.getFullNumber() + "» — "
                            + device.getTypeName()
                            + ", а систему собирают с прибором"
            );
        }
    }

    /**
     * Прибор не должен уже входить в систему.
     *
     * Уникальный ключ (numbering_key, serial) запретил бы вторую
     * систему на тот же прибор, но текстом нарушения целостности, а
     * исполнитель обязан увидеть, КАКАЯ система уже собрала прибор
     * (тот же приём, что deviceOwningCell у прибора с ячейкой, V91).
     */
    private void requireDeviceFree(ProductSerial device) {

        for (ProductSerial parent
                : linkRepository.findParentsOf(device.getId())) {

            if (parent.getProductType() == ProductType.SYSTEM) {
                throw new IllegalStateException(
                        "Прибор «" + device.getFullNumber()
                                + "» уже входит в систему «"
                                + parent.getFullNumber()
                                + "» — один прибор собирает одну систему"
                );
            }
        }
    }
}
