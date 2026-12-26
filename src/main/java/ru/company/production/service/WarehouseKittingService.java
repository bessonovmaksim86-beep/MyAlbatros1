package ru.company.production.service;

import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.company.production.dto.AssignedOperationView;
import ru.company.production.dto.KittingZnpOperationRow;
import ru.company.production.entity.AppUser;
import ru.company.production.entity.ClassifierInclusion;
import ru.company.production.entity.Operation;
import ru.company.production.entity.OperationTypeCode;
import ru.company.production.entity.OrderScheduleRow;
import ru.company.production.entity.OrganizationUnit;
import ru.company.production.entity.ProductClassifier;
import ru.company.production.entity.ProductSerial;
import ru.company.production.entity.ProductType;
import ru.company.production.entity.ProductionOrder;
import ru.company.production.entity.SerialProductionOrder;
import ru.company.production.repository.ClassifierInclusionRepository;
import ru.company.production.repository.KittingZnpLinkView;
import ru.company.production.repository.OrganizationUnitRepository;     
import ru.company.production.repository.OrderScheduleRowRepository;     
import ru.company.production.repository.ProductionOrderItemRepository;
import ru.company.production.repository.ProductionOrderSerialProjection;
import ru.company.production.repository.ProductClassifierRepository;
import ru.company.production.repository.ProductSerialRepository;
import ru.company.production.repository.SerialProductionOrderRepository;
import ru.company.production.repository.ZnpCellLinkView;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Комплектование склада: операции, которые планировщик создал при
 * планировании заказа покупателя.
 *
 * Раздела три, и все видны каждой роли склада, потому что склады
 * работают по одному маршруту и различаются только подразделением:
 * склад комплектования собирает ЗНП, склад полуфабрикатов отдаёт
 * полуфабрикаты, а третий раздел добирает работу того же склада
 * комплектования, под которую заказ-комплектующий ещё не поднят.
 * Содержимое при этом всегда берётся по подразделению самого раздела, а
 * не по роли вошедшего: кладовщик, открывший чужой раздел, видит работу
 * того склада, на который смотрит, — так реестр складов остаётся
 * читаемым для обоих.
 *
 * Работой склада считаются получение комплектации и комплектовочная
 * операция: их планировщик закрепляет за подразделением, а не за
 * человеком, и цеховые этапы маршрута в раздел не попадают.
 */
@Service
@RequiredArgsConstructor
public class WarehouseKittingService {

    private static final Logger log =
            LoggerFactory.getLogger(WarehouseKittingService.class);

    /**
     * Раздел комплектования: его подразделение склада, адрес и подписи.
     *
     * Код подразделения — единственный признак границы. Он берётся из
     * справочника, а не из учётной записи вошедшего: раздел обязан
     * показать работу своего склада даже тогда, когда у кладовщика
     * подразделение в карточке не заполнено.
     */
    @Getter
    @RequiredArgsConstructor
    public enum Section {

        /** Склад комплектования собирает заказы-комплектующие (ЗНП). */
        ZNP(
                "ASSEMBLY_WAREHOUSE",
                "Комплектование ячеек по ЗНП",
                "Ячейки по заказам-комплектующим: изделия, которые нужно "
                        + "собрать из комплектации выпуска",
                "kitting-znp",
                "warehouse/kitting/znp",
                "znp"
        ),

        /**
         * Комплектование деталей и материалов: работа склада, под
         * которую диспетчер заказа не поднимал.
         *
         * Раздел обязан существовать, потому что прежняя граница
         * списка — «есть поднятый заказ» — прятала от склада всю
         * остальную его работу: строку плана планировщик создаёт при
         * планировании заказа покупателя, а заказ-комплектующий
         * диспетчер заводит позже и не для каждой позиции. Пока заказа
         * нет, кладовщик операцию не видел вовсе и не мог её провести,
         * а загрузка склада выглядела нулевой.
         *
         * Состав здесь неведом: вносить номер не в какой заказ, поэтому
         * колонки состава и поля ввода у раздела нет, а работа
         * закрывается одним фактом.
         */
        PLAIN(
                "ASSEMBLY_WAREHOUSE",
                "Комплектование деталей и материалов",
                "Комплектование деталей и материалов склада: работа, под "
                        + "которую заказ-комплектующий ещё не поднят, — "
                        + "проводится одним фактом, без внесения состава. "
                        + "Задание появляется, когда диспетчер взял заказ "
                        + "в работу",
                "kitting-plain",
                "warehouse/kitting/plain",
                "plain"
        ),

        /**
         * Склад готовой продукции передаёт прибор на СГП.
         *
         * Раздел существует только для маршрутов, в которых технолог
         * поставил операцию получения прибора для системы
         * ({@link OperationTypeCode#DEVICE_RECEIPT}): такая операция
         * закреплена за складом готовой продукции, и её строка графика
         * — отдельная работа склада. Нет операции в маршруте — нет и
         * строки графика, поэтому задание на склад не попадает и
         * раздел остаётся пустым: склад не выдумывает работу, которой
         * техпроцесс не предусматривает.
         *
         * Разрез плоский, как у «Комплектования деталей и
         * материалов»: прибор
         * выдаётся по строке плана, а не набирается из состава по
         * номерам, поэтому полей состава у раздела нет.
         */
        DEVICE(
                "FINISHED_PRODUCT_WAREHOUS",
                "Комплектование приборов для передачи на СГП",
                "Передача приборов на склад готовой продукции: склад ГП "
                        + "комплектует приборы системы. Работа появляется, "
                        + "только если в техпроцессе есть операция получения "
                        + "прибора",
                "kitting-device",
                "warehouse/kitting/device",
                "device"
        );

        private final String unitCode;
        private final String title;
        private final String description;
        private final String activePage;
        private final String view;

        /**
         * Идентификатор раздела в адресной строке.
         *
         * Поле, а не вычисление от числа разделов: адрес обязан
         * оставаться прежним при добавлении следующего раздела, иначе
         * закладки кладовщиков и ссылки шапки перестанут открывать
         * нужный склад.
         */
        private final String param;

        public String param() {
            return param;
        }

        /**
         * Типы операций, из которых складывается работа этого раздела.
         *
         * Разделы «Комплектование ячеек по ЗНП» и «Комплектование
         * деталей и материалов» делят работу по ТИПУ операции, а не
         * по наличию привязки к ЗНП: ячейки собирают только операции
         * комплектования ячеек по ЗНП (KITTING_ZNP), детали и
         * материалы — только операции комплектования (KITTING).
         *
         * Склад готовой продукции берёт получение прибора для системы
         * (DEVICE_RECEIPT) и комплектование прибора для системы
         * (KITTING_DEVICE): обе операции закреплены за складом ГП, и
         * обе являются работой этого склада.
         *
         * Признак живёт в разделе, а не в сервисе: два разреза одного
         * склада и его счётчик обязаны отбирать одну и ту же работу.
         */
        public List<String> operationTypeCodes() {
            return switch (this) {
                case DEVICE -> List.of(
                        OperationTypeCode.DEVICE_RECEIPT.name(),
                        OperationTypeCode.KITTING_DEVICE.name()
                );
                case ZNP ->
                        List.of(OperationTypeCode.KITTING_ZNP.name());
                case PLAIN ->
                        List.of(OperationTypeCode.KITTING.name());
            };
        }
    }

    /**
     * Типы операций, составляющие комплектование склада.
     *
     * Получение комплектации — работа по подбору комплектов под
     * выпуск, комплектовочная операция — работа по заказу-комплектующему
     * (V15). Оба типа закреплены планом за складом, поэтому раздел
     * обязан показать и те, и другие: выбор одного из них оставил бы
     * половину работы склада невидимой.
     */
    private static final List<String> KITTING_TYPE_CODES = java.util.stream.Stream
            .concat(
                    OperationTypeCode.kittingCodes().stream(),
                    java.util.stream.Stream.of(OperationTypeCode.KIT_RECEIPT)
            )
            .map(Enum::name)
            .toList();

    private final OrganizationUnitRepository organizationUnitRepository;
    private final WorkshopDistributionService distributionService;
    private final WorkshopDistributionSerialService serialService;
    private final SerialProductionOrderRepository serialProductionOrderRepository;
    private final OrderScheduleRowRepository scheduleRowRepository;
    private final ProductSerialRepository serialRepository;
    private final ProductClassifierRepository classifierRepository;
    private final ClassifierInclusionRepository inclusionRepository;
    private final ProductionOrderItemRepository itemRepository;
    private final SerialMovementJournalService journal;

    /*
     * Передача со склада в подразделение (V81): снятая с полки ячейка считается уехавшей только
     * после подтверждения цеха, поэтому её размещение и передача оформляются одним шагом.      
     */
    private final UnitHandoverService handoverService;

    /*
     * Изолятор брака (V63): ячейку бюро сняло с полки, и на складе она
     * не лежит, пока служба качества не передала её на приёмку, а склад
     * не принял. Раздел привязки обязан держать ту же границу, что
     * реестр наличия и комплектование подсборок, иначе ввод номера с
     * клавиатуры обошёл бы отсутствие позиции на перечне.
     */
    private final QuarantineTransferService quarantineTransferService;

    /** Подпись даты проведения в раскрытии изделия. */
    private static final DateTimeFormatter RU_DATE_TIME =
            DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm");

    /**
     * Длина полного номера изделия: код классификатора (4 цифры) плюс
     * серия (5 цифр) — тот же расчёт, что в реестре и глобальном
     * поиске (V17).
     */
    private static final int FULL_NUMBER_LENGTH = 9;

    /** Подпись внесения в матрицу — общая с разделом подсборок. */
    private static final String LINK_NOTE =
            "Комплектование ЗНП на складе";

    /**
     * Операции комплектования раздела за горизонт планирования.
     *
     * Пустой список, если подразделение склада в справочнике
     * отсутствует: раздел тогда объясняет отсутствие работы, а не
     * показывает чужую.
     */
    @Transactional(readOnly = true)
    public List<AssignedOperationView> findOperations(Section section) {
        List<Long> unitIds = unitIds(section);

        return unitIds.isEmpty()
                ? List.of()
                : distributionService.findKittingOperations(
                        unitIds, section.operationTypeCodes()
                );
    }

    /**
     * Операции комплектования деталей и материалов.
     *
     * Строки плана планировщик создаёт при планировании заказа
     * покупателя, а заказ-комплектующий диспетчер заводит позже и не
     * для каждой позиции.
     *
     * Раздел показывает ВСЕ строки своего типа (KITTING): и те, под
     * которые заказ-комплектующий уже поднят, и те, под которые ещё
     * нет. Состав здесь неведом: вносить номер не в какой заказ,
     * поэтому работа закрывается одним фактом проведения, без
     * проверки ячеек и состава. Номер ЗНП, если строка к нему
     * привязана, подписывает колонку «ЗНП» — его собирает
     * {@link #splitByZnp} из привязки «серийник + операция → заказ»
     * и передаёт в {@link WorkshopDistributionService#groupKittingRows}.
     *
     * Отбор тот же — горизонт, подразделение, типы операций — но
     * строка без серийника в раздел не попадает: серийник рождается
     * вместе с выпуском, а выпуск — когда диспетчер взял заказ в
     * работу.
     *
     * Границу «заказ взят в работу» держит отбор строк
     * {@link OrderScheduleRowRepository#findKittingForUnits}: план
     * планировщик создаёт раньше решения диспетчера, и до взятия
     * заказа в работу задания склада не существует.
     */
    @Transactional(readOnly = true)
    public List<AssignedOperationView> findPlainOperations(Section section) {
        KittingRows rows = splitByZnp(section);

        /*
         * Раздел «Комплектование деталей и материалов» показывает
         * ВСЕ строки своего типа (KITTING), а не только строки без
         * поднятого заказ-комплектующего: работу склада закрывает
         * кладовщик одним фактом проведения, и привязка ЗНП не
         * скрывает от него операцию.
         */
        List<OrderScheduleRow> all = new ArrayList<>(rows.withZnp());
        all.addAll(rows.withoutZnp());

        /*
         * Номера ЗНП по строкам графика: раздел показывает ВСЕ строки
         * своего типа, и колонка «ЗНП» подписывает каждую из них —
         * номер берётся из привязки «серийник + операция → заказ»,
         * которую этот же отбор уже прочитал.
         */
        return distributionService.groupKittingRows(
                all, rows.znpByRowId()
        );
    }

    /**
     * Строки комплектования склада, разрезанные по признаку «поднят
     * заказ-комплектующий».
     *
     * Один отбор на оба разреза и на оба счётчика меню: границы
     * разошлись бы, и кладовщик шёл бы по цифре, которая не сходится
     * с тем, что он увидит на экране.
     */
    private KittingRows splitByZnp(Section section) {

        List<Long> unitIds = unitIds(section);

        if (unitIds.isEmpty()) {
            return new KittingRows(List.of(), List.of(), Map.of());
        }

        List<OrderScheduleRow> rows = distributionService.findKittingRows(
                unitIds, section.operationTypeCodes()
        );

        if (rows.isEmpty()) {
            return new KittingRows(List.of(), List.of(), Map.of());
        }

        /*
         * Ключи «серийник + операция», под которые диспетчер уже
         * поднял заказ. Серийник строке графика даёт состав выпуска:
         * заказ планируется до выпуска, и строка номера не хранит.
         */
        Map<Long, ProductionOrderSerialProjection> serials =
                serialService.resolve(rows);

        Set<Long> serialIds = new LinkedHashSet<>();

        for (ProductionOrderSerialProjection serial : serials.values()) {
            if (serial != null && serial.getSerialId() != null) {
                serialIds.add(serial.getSerialId());
            }
        }

        Set<String> znpKeys = new LinkedHashSet<>();

        /*
         * Номер ЗНП по той же паре «серийник + операция»: он нужен
         * колонке «ЗНП» раздела «Комплектование деталей и
         * материалов». Один запрос отвечает и на вопрос «поднят ли
         * заказ», и на вопрос «какой именно номер подписывает
         * строку».
         */
        Map<String, String> znpByKey = new HashMap<>();

        if (!serialIds.isEmpty()) {
            for (KittingZnpLinkView link
                    : serialProductionOrderRepository
                            .findZnpLinksBySerialIds(serialIds)) {

                String key = pairKey(
                        link.getSerialId(), link.getOperationId()
                );

                znpKeys.add(key);
                znpByKey.put(key, link.getZnpNumber());
            }
        }

        /*
         * Строки без привязки: у строки без заказа привязки быть не
         * может, поэтому она остаётся в разделе «деталей и
         * материалов» — это и есть работа, поднятая планированием, но
         * не заказом.
         *
         * Строка без серийника в разделы не попадает вовсе: серийник
         * рождается вместе с выпуском, а выпуск — когда диспетчер взял
         * заказ в работу. До этого момента работа ещё не выдана, и
         * показывать её складу значило бы выдать кладовщику задания по
         * позициям, ЗНП которых ещё даже не привязаны.
         */
        List<OrderScheduleRow> withZnp = new ArrayList<>();
        List<OrderScheduleRow> withoutZnp = new ArrayList<>();

        /*
         * Номера ЗНП по строкам графика: только у строк с привязкой
         * «серийник + операция → заказ». Строка без привязки остаётся
         * без номера — колонка «ЗНП» покажет прочерк.
         */
        Map<Long, String> znpByRowId = new HashMap<>();

        for (OrderScheduleRow row : rows) {

            if (row.getOperation() == null) {
                continue;
            }

            ProductionOrderSerialProjection serial =
                    serials.get(row.getId());

            if (serial == null || serial.getSerialId() == null) {
                continue;
            }

            String key = pairKey(
                    serial.getSerialId(), row.getOperation().getId()
            );

            if (!znpKeys.contains(key)) {
                withoutZnp.add(row);
                continue;
            }

            withZnp.add(row);

            String znpNumber = znpByKey.get(key);

            if (znpNumber != null && row.getId() != null) {
                znpByRowId.put(row.getId(), znpNumber);
            }
        }

        return new KittingRows(withZnp, withoutZnp, znpByRowId);
    }

    /**
     * Строки склада, под которые заказ-комплектующий поднят и не
     * поднят. Обе половины держатся вместе: разделы и их счётчики
     * обязаны делить один и тот же объём работы.
     *
     * {@code znpByRowId} — номер заказа на производство для строк с
     * привязкой «серийник + операция → заказ»: по нему раздел
     * «Комплектование деталей и материалов» подписывает колонку «ЗНП».
     */
    private record KittingRows(
            List<OrderScheduleRow> withZnp,
            List<OrderScheduleRow> withoutZnp,
            Map<Long, String> znpByRowId
    ) {
    }

    /**
     * Комплектование ячеек по ЗНП разрезом «изделие → его операции».
     *
     * Плоский список операций: первая колонка — номер ЗНП, под
     * который диспетчер поднял заказ-комплектующий, затем операция,
     * заказ покупателя, состав ЗНП с полем внесения ячейки, план и
     * проведение. Тот же разрез, что у «Комплектования деталей и
     * материалов»: строка таблицы — одно проведение, раскрытия нет.
     *
     * В список попадают только операции с активным ЗНП: строка без
     * такого заказа складу не видна, потому что проводить её не под
     * что. Связь «серийник + операция → заказ» читается одним
     * пакетным запросом, зависимость маршрута — тем же правилом, что в
     * распределении, иначе два экрана разошлись бы во мнении о том,
     * можно ли проводить работу.
     *
     * Горизонт, отбор по подразделению и набор типов — общие с
     * {@link #findOperations}: два разреза одного раздела обязаны
     * показывать один и тот же объём работы.
     */
    @Transactional(readOnly = true)
    public List<KittingZnpOperationRow> findZnpOperations(Section section) {
        List<Long> unitIds = unitIds(section);

        if (unitIds.isEmpty()) {
            log.warn("[KITTING-DIAG] раздел {}: подразделение склада "
                            + "(код={}) не найдено в справочнике — список пуст",
                    section.name(), section.getUnitCode());
            return List.of();
        }

        List<OrderScheduleRow> rows = distributionService.findKittingRows(
                unitIds, section.operationTypeCodes()
        );

        if (rows.isEmpty()) {
            log.warn("[KITTING-DIAG] раздел {}: строк графика комплектования "
                            + "нет (unitIds={}, типы={}). Проверь: заказ "
                            + "покупателя спланирован и не в статусе НОВЫЙ, "
                            + "а операции привязаны к подразделению склада",
                    section.name(), unitIds, section.operationTypeCodes());
            return List.of();
        }

        /*
         * Серийник экземпляра: строка графика планирует изделие до
         * выпуска и номера не хранит, поэтому номер приходит из
         * состава выпуска по ключу «заказ + позиция + порядок».
         */
        Map<Long, ProductionOrderSerialProjection> serials =
                serialService.resolve(rows);

        if (serials.isEmpty()) {
            log.warn("[KITTING-DIAG] раздел {}: строк {} есть, но ни одна "
                            + "не подписана серийником — состав выпуска не "
                            + "создан (ЗНП не взят в работу?) или позиция "
                            + "строки не совпадает с составом",
                    section.name(), rows.size());
            return List.of();
        }

        Map<Long, String> blockers =
                distributionService.blockerLabelsOf(rows);

        Map<String, String> itemNames =
                serialService.resolveItemNames(rows);

        Set<Long> serialIds = new LinkedHashSet<>();

        for (ProductionOrderSerialProjection serial : serials.values()) {
            if (serial != null && serial.getSerialId() != null) {
                serialIds.add(serial.getSerialId());
            }
        }

        if (serialIds.isEmpty()) {
            log.warn("[KITTING-DIAG] раздел {}: серийники не определены "
                            + "(serials={})",
                    section.name(), serials.size());
            return List.of();
        }

        /*
         * Активные заказы-комплектующие: ключ пары «серийник +
         * операция», тот же, что в карточке выпуска.
         */
        Map<String, KittingZnpLinkView> znpByPair = new HashMap<>();
        Set<String> znpNumbers = new LinkedHashSet<>();

        List<KittingZnpLinkView> znpLinks =
                serialProductionOrderRepository
                        .findZnpLinksBySerialIds(serialIds);

        for (KittingZnpLinkView link : znpLinks) {

            znpByPair.put(
                    pairKey(link.getSerialId(), link.getOperationId()),
                    link
            );
            znpNumbers.add(link.getZnpNumber());
        }

        log.info("[KITTING-DIAG] раздел {}: unitIds={}, строк графика={}, "
                        + "серийников={}, связей серийник+операция→ЗНП={}",
                section.name(), unitIds, rows.size(), serialIds.size(),
                znpLinks.size());

        /*
         * Классификатор изделия-носителя: по нему ищется состав
         * (classifier_inclusion), задающий предел ячеек. Один запрос
         * на весь список — иначе каждая строка ходила бы в реестр
         * изделий отдельно.
         */
        Map<Long, Long> carrierClassifiers = new HashMap<>();

        for (ProductSerial carrier : serialRepository.findAllById(serialIds)) {
            if (carrier.getProductClassifier() != null) {
                carrierClassifiers.put(
                        carrier.getId(),
                        carrier.getProductClassifier().getId()
                );
            }
        }

        /*
         * Состав ЗНП — ячейки, привязанные к заказу по номеру.
         *
         * Один запрос: номер ЗНП известен из карточки операции, и
         * прямо по нему читаем ячейки матрицы, отфильтровав датчики.
         * Кладовщик видит, что уже вошло в заказ, до проведения.
         */
        Map<String, List<String>> cellsByZnp = new HashMap<>();

        if (!znpNumbers.isEmpty()) {
            for (ZnpCellLinkView cell
                    : serialProductionOrderRepository
                            .findCellsByZnpNumbers(znpNumbers)) {

                cellsByZnp
                        .computeIfAbsent(
                                cell.getZnpNumber(),
                                key -> new ArrayList<>()
                        )
                        .add(cell.getCellNumber());
            }
        }

        List<KittingZnpOperationRow> result = new ArrayList<>();

        /*
         * Кэш поиска по обозначению: одна операция встречается в
         * списке десятки раз (по числу изделий), и ходить в
         * классификатор каждый раз незачем. Ключ — пустая строка для
         * операции без обозначения: её результат тоже кэшируется и
         * остаётся пустым списком.
         */
        Map<String, List<ProductClassifier>> kindsByToken =
                new HashMap<>();

        for (OrderScheduleRow row : rows) {
            ProductionOrderSerialProjection serial =
                    serials.get(row.getId());

            if (serial == null || serial.getSerialId() == null
                    || row.getOperation() == null) {
                continue;
            }

            KittingZnpLinkView link = znpByPair.get(
                    pairKey(serial.getSerialId(),
                            row.getOperation().getId())
            );

            if (link == null) {
                continue;
            }

            String znpNumber = link.getZnpNumber();

            boolean completed = row.getCompletedAt() != null;

            /*
             * Просрочка: срок операции истёк, а факт не внесён.
             * Проведённая строка просрочена быть не может — для неё
             * просрочка не подписывается даже при прошедшей дате.
             */
            boolean overdue = !completed
                    && row.getPlannedDate() != null
                    && row.getPlannedDate().isBefore(LocalDate.now());
            String blocker = blockers.get(row.getId());

            String opName = row.getOperation().getOperationName() == null
                    ? null
                    : row.getOperation().getOperationName().getName();

            String designation = extractCellDesignation(opName);

            /*
             * Кэш делит работу на две ветки: обозначение пустое —
             * операция ячейку не называет, и в классификатор нечего
             * искать; непустое — вид ячейки ограничен списком записей.
             */
            List<ProductClassifier> cellKinds = kindsByToken.computeIfAbsent(
                    designation,
                    this::findCellKinds
            );

            String displayName = serial.getDisplayName() != null
                    ? serial.getDisplayName()
                    : serialService.itemNameOf(row, itemNames);

            /*
             * Сколько ячеек требует наименование изделия (V130).
             *
             * Число задаёт не справочник, а текст заказа: у ДТМ3-10
             * перечислены расстояния до точек измерения, и ячеек
             * столько, сколько элементов в перечислении. Ноль —
             * настройки нет или наименование её не содержит: тогда
             * работает привычная граница состава.
             */
            Long requiredCells = nameRequired(
                    carrierClassifiers.get(serial.getSerialId()),
                    cellKinds,
                    displayName
            );

            result.add(new KittingZnpOperationRow(
                    row.getId(),
                    opName,
                    znpNumber,
                    row.getCustomerOrder() == null
                            ? null
                            : row.getCustomerOrder().getNumber(),
                    row.getPlannedDate(),
                    completed,
                    completed
                            ? row.getCompletedAt().format(RU_DATE_TIME)
                            : null,
                    blocker != null,
                    blocker,
                    !completed && blocker == null,
                    cellsByZnp.getOrDefault(znpNumber, List.of()),
                    cellKinds.stream()
                            .map(ProductClassifier::getDisplayName)
                            .toList(),
                    designation,
                    requiredCells,
                    overdue
            ));
        }

        return result;
    }

    /**
     * Извлекает обозначение ячейки из наименования операции.
     *
     * Склад называет комплектовочную операцию по изделию, которое она
     * собирает: «Комплектование ЯПР20», «Получение ЯПР21». Обозначение
     * стоит последним словом, и именно оно отличает одну
     * комплектовочную операцию от другой. Правило держится на этом:
     * берётся последнее слово и принимается только то, в котором есть
     * цифра.
     *
     * Пустой ответ для «Комплектование», «Комплектование штанг» и
     * «Комплектование подсборок в групповой ЗНП»: наименование не
     * называет изделие, и ограничивать вид ячейки нечем — проверка
     * пропускается, а не отклоняет всё подряд.
     */
    static String extractCellDesignation(String operationName) {

        if (operationName == null || operationName.isBlank()) {
            return "";
        }

        String[] words = operationName.trim().split("\\s+");

        String last = words[words.length - 1];

        return CELL_DESIGNATION_PATTERN.matcher(last).matches()
                ? last
                : "";
    }

    /**
     * Ищет типы ячеек, которые допускает операция.
     *
     * По обозначению из наименования операции («ЯПР20») в
     * классификаторе берутся ячейки, содержащие его в наименовании:
     * «ЯПР20М» и «ЯПР20МД». Пустой список — обозначение в
     * классификаторе не найдено, и тогда вид ячейки не проверяется:
     * справочник заполняет технолог, и раздел не имеет права
     * блокировать работу из-за того, что в нём нет записи.
     *
     * Границу вхождения доводит здесь, а не запрос: «ЯПР2» —
     * подстрока «ЯПР20М», и без границы операция на ЯПР2 приняла бы
     * чужие ячейки. Наименование обязано содержать обозначение так,
     * чтобы за ним не шла цифра.
     */
    private List<ProductClassifier> findCellKinds(String token) {

        if (token == null || token.isBlank()) {
            return List.of();
        }

        return classifierRepository
                .findCellsByNameContaining(token)
                .stream()
                .filter(kind -> designationIn(kind.getDisplayName(), token))
                .toList();
    }

    /**
     * Наименование содержит обозначение, не продолженное цифрой.
     *
     * Публичный метод с расчётом на переиспользование в сопоставлении
     * выгрузки 1С (ZnpImportProductMatcher): правило границы одно —
     * «ЯПР2» не должно находить «ЯПР20М», — и дублировать его во
     * втором сервисе значило бы разъехаться при первой правке.
     */
    public static boolean designationIn(String name, String token) {

        if (name == null) {
            return false;
        }

        String lowerName = name.toLowerCase();
        String lowerToken = token.toLowerCase();

        for (int at = lowerName.indexOf(lowerToken);
                at >= 0;
                at = lowerName.indexOf(lowerToken, at + 1)) {

            int end = at + lowerToken.length();

            if (end >= lowerName.length()
                    || !Character.isDigit(lowerName.charAt(end))) {
                return true;
            }
        }

        return false;
    }

    /**
     * Обозначение ячейки: слово, в котором есть цифра.
     *
     * Буква в начале обязательна — голая цифра или дата плана не
     * должны быть прочитаны как наименование изделия.
     */
    private static final Pattern CELL_DESIGNATION_PATTERN =
            Pattern.compile("[А-Яа-яA-Za-z][А-Яа-яA-Za-z0-9]*\\d+"
                    + "[А-Яа-яA-Za-z0-9-]*");

    /**
     * Проверка состава заказа перед проведением операции.
     *
     * Раздел обязан отвергать проведение тем же набором причин, что и
     * привязку: кладовщик вносит номер в поле, и если он обошёл
     * проверку (страница устарела, номер подставлен напрямую), то
     * проведение закрыло бы работу с чужим составом. Отличие двух
     * кнопок только в результате: «Внести» проверяет номер и
     * заполняет состав, «Провести» проверяет состав и закрывает
     * строку графика.
     *
     * Операция, которая ячейку не называет («Комплектование поплавков
     * для датчика»), проверок не проходит вовсе: у неё нет ни поля
     * ввода, ни состава, и требовать от неё внесённых номеров было бы
     * выдуманным условием.
     *
     * Операция, называющая ячейку, не проводится с пустым составом:
     * закрытая без номеров работа означает, что склад сдал заказ, ни
     * одной ячейки в него не положив, — а восстановить, что именно там
     * лежало, после этого нечем.
     *
     * Проверяются ВСЕ внесённые ячейки, а не одна: заказ на три
     * изделия собран из трёх номеров, и ошибочен любой из них.
     *
     * {@code null} — проверок нет или состав чист; текст — причина
     * отказа, которую раздел показывает окном.
     */
    @Transactional(readOnly = true)
    public String validateAttachedCells(Long rowId) {

        OrderScheduleRow row = scheduleRowRepository
                .findRowForAttachById(rowId)
                .orElse(null);

        if (row == null || row.getOperation() == null) {
            return null;
        }

        String designation =
                extractCellDesignation(operationNameOf(row.getOperation()));

        if (designation.isBlank()) {
            return null;
        }

        ProductionOrder order = findZnpOrderOfRow(row);

        if (order == null) {
            return null;
        }

        List<SerialProductionOrder> attached =
                serialProductionOrderRepository.findAttachedByOrderIds(
                        List.of(order.getId()));

        if (attached.isEmpty()) {
            return "Операция «" + operationNameOf(row.getOperation())
                    + "» ждёт ячеек «" + designation + "»: в заказ «"
                    + order.getNumber() + "» не вошло ни одного номера — "
                    + "сначала внесите состав";
        }

        List<ProductClassifier> kinds = findCellKinds(designation);

        if (kinds.isEmpty()) {
            return null;
        }

        Set<Long> allowedIds = new LinkedHashSet<>();

        for (ProductClassifier kind : kinds) {
            allowedIds.add(kind.getId());
        }

        for (SerialProductionOrder link : attached) {

            ProductSerial cell = link.getSerial();

            if (cell == null || cell.getProductType() != ProductType.CELL
                    || cell.getProductClassifier() == null) {
                continue;
            }

            if (!allowedIds.contains(cell.getProductClassifier().getId())) {
                return "Ячейка " + cell.getFullNumber() + " («"
                        + cell.getDisplayName() + "») не подходит к операции «"
                        + operationNameOf(row.getOperation())
                        + "»: склад принимает " + namesOf(kinds)
                        + " — проверьте состав заказа";
            }
        }

        /*
         * Количество из наименования изделия (V130).
         *
         * У многоточечного датчика число ячеек задаёт текст заказа:
         * «…расстояние до точек измерения: 0,8; 1,8; …». Операция не
         * проводится, пока в заказ не вошло ровно столько номеров:
         * иначе работа закроется с недобором, а что именно не положили
         * — после закрытия не восстановить.
         */
        Long required = nameLimitOf(row, order, kinds);

        if (required != null) {

            long counted = attached.stream()
                    .map(SerialProductionOrder::getSerial)
                    .filter(cell -> cell != null
                            && cell.getProductClassifier() != null
                            && allowedIds.contains(
                                    cell.getProductClassifier().getId()))
                    .count();

            if (counted < required) {
                return "Операция «" + operationNameOf(row.getOperation())
                        + "» ждёт " + required + " яч. по наименованию изделия: "
                        + "в заказ «" + order.getNumber() + "» вошло "
                        + counted + " — внесите остальные номера";
            }
        }

        return null;
    }

    /** Перечень наименований для сообщения об отказе. */
    private static String namesOf(List<ProductClassifier> kinds) {
        return String.join(", ",
                kinds.stream().map(ProductClassifier::getDisplayName).toList());
    }

    /** Наименование операции — подпись для сообщений и поиска обозначения. */
    private static String operationNameOf(Operation operation) {
        return operation.getOperationName() == null
                || operation.getOperationName().getName() == null
                ? ""
                : operation.getOperationName().getName();
    }

    /** Ключ пары «серийник + операция» — общий с карточкой выпуска. */
    private static String pairKey(Long serialId, Long operationId) {
        return Objects.toString(serialId, "0")
                + "|" + Objects.toString(operationId, "0");
    }

    /**
     * Привязка одной ячейки к заказу-комплектующему работы склада.
     *
     * До этого момента состав ЗНП собирал только раздел «Комплектование
     * подсборок», да и то для режима V72 — «изготовление ячеек из
     * подсборок». Обычное комплектование ЗНП ячейку принять было нечем:
     * кладовщик видел номер ЗНП в карточке операции и обязан был идти
     * искать другой экран, чтобы вписать в него изделие, — а того экрана
     * у его роли часто не было вовсе.
     *
     * Границы держатся те же, что у {@code SubassemblyKittingService
     * .attachCells}, потому что два раздела выписывают одну и ту же
     * матрицу (V20) и не имеют права расходиться в том, что в неё
     * впускать:
     *
     *   * изделие обязано быть ячейкой, а не датчиком и не системой;
     *   * оно обязано лежать на складе принятым и готовым, иначе в
     *     заказ попадёт позиция, которой склад ещё не располагает;
     *   * свободным номер считает отсутствие АКТИВНОЙ связи: снятый с
     *     работы заказ ячейку не держит, внесённый в живой заказ —
     *     держит, и второй заказ получил бы тот же номер;
     *   * потолок состава — заказанное количество, а его даёт число
     *     открытых экземпляров строки графика: заказ без плана
     *     количества не имеет.
     *
     * Проведение строки графика здесь не производится: привязка
     * заполняет состав, а закрывает работу кладовщик отдельно —
     * существующим {@code POST /warehouse/kitting/complete}, который
     * проверяет и право, и блокировку по маршруту.
     */
    @Transactional
    public KittingResult attachCellToZnp(Long rowId,
                                         String cellNumberText,
                                         AppUser executor) {

        OrderScheduleRow row = scheduleRowRepository
                .findRowForAttachById(rowId)
                .orElse(null);

        if (row == null || row.getOperation() == null) {
            return KittingResult.rejected(
                    "Строка плана не найдена — привязать ячейку не к чему"
            );
        }

        /*
         * Заказ-комплектующий ищется тем же путём, что и в списке
         * раздела, а не по основанию строки графика.
         *
         * Прежний код читал row.getProductionOrder(), и для строк,
         * спланированных планировщиком заказа покупателя, он пуст:
         * основание такой строки — заказ покупателя (V43), а
         * заказ-комплектующий живёт в матрице (V20) как связь
         * «серийник + операция». Кладовщик видел «Строка плана не
         * найдена — привязать ячейку не к чему» на живой строке,
         * у которой заказ есть и он виден в той же колонке таблицы.
         */
        ProductionOrder order = findZnpOrderOfRow(row);

        if (order == null) {
            return KittingResult.rejected(
                    "Под работу «" + operationNameOf(row.getOperation())
                            + "» нет заказ-комплектующего — вносить ячейку "
                            + "не в состав чего"
            );
        }

        if (!order.isActive()) {
            return KittingResult.rejected(
                    "Заказ «" + order.getNumber() + "» снят с работы — "
                            + "в него ничего не вносят"
            );
        }

        Operation operation = row.getOperation();

        /*
         * Привязывать разрешено только комплектовочную операцию: её
         * тип раздел читает теми же кодами, что и границу своего
         * списка, иначе ячейка могла бы войти в заказ цеховым этапом.
         */
        String typeCode = operation.getOperationType() == null
                || operation.getOperationType().getCode() == null
                ? null
                : operation.getOperationType().getCode().trim()
                        .toUpperCase();

        if (typeCode == null || !KITTING_TYPE_CODES.contains(typeCode)) {
            return KittingResult.rejected(
                    "Ячейку вносят только под комплектовочную операцию, "
                            + "а здесь работа «"
                            + (operation.getOperationName() == null
                                    ? "без наименования"
                                    : operation.getOperationName().getName())
                            + "»"
            );
        }

        String number = normalizeNumber(cellNumberText);

        if (number == null) {
            return KittingResult.rejected(
                    "Введите серийный номер ячейки — девять цифр"
            );
        }

        ProductSerial cell = findCellByFullNumber(number);

        if (cell == null) {
            return KittingResult.rejected(
                    "Номер " + number + " не найден в реестре изделий"
            );
        }

        if (cell.getProductType() != ProductType.CELL) {
            return KittingResult.rejected(
                    number + " — не ячейка: в состав заказ-комплектующего "
                            + "кладут ячейку, а не датчик и не изделие целиком"
            );
        }

        /*
         * Проверка вида ячейки по обозначению из наименования операции.
         *
         * «Комплектование ЯПР20» → обозначение «ЯПР20» → классификатор
         * возвращает «ЯПР20М» и «ЯПР20МД». Кладовщик вписывает номер —
         * сервис сверяет, что классификатор вписанной ячейки стоит в
         * этом списке. Пустой список (в классификаторе такой строки
         * нет) проверку пропускает: справочник ведёт технолог, и
         * раздел не вправе блокировать работу из-за незаполненной
         * записи, а неполное наименование операции — обычное дело для
         * работ, которые ячейку не называют («Комплектование
         * штанг», «Комплектование» без суффикса).
         */
        List<ProductClassifier> kinds = findCellKinds(
                extractCellDesignation(operationNameOf(operation))
        );

        if (!kinds.isEmpty()
                && cell.getProductClassifier() != null
                && kinds.stream().noneMatch(kind ->
                        kind.getId().equals(cell.getProductClassifier().getId()))) {

            return KittingResult.rejected(
                    "Ячейка " + number + " не подходит к операции «"
                            + operationNameOf(operation) + "»: склад принимает "
                            + kinds.stream()
                                    .map(ProductClassifier::getDisplayName)
                                    .toList()
                            + " — внесённый номер относится к «"
                            + cell.getDisplayName() + "»"
            );
        }

        if (!cell.isAccepted() || !cell.isCellReady()) {
            return KittingResult.rejected(
                    "Ячейка " + number + " ещё не лежит на складе "
                            + "готовой — принять её в заказ нельзя"
            );
        }

        /*
         * Изолятор брака: отметка приёмки на позиции осталась, а самой
         * позиции на полке нет — бюро сняло её как брак. Без этой
         * проверки раздел принял бы забракованное изделие в состав ЗНП,
         * потому что перечни склада его уже не показывают, а поле ввода
         * номер принимает. Вывод из изолятора — приёмкой склада, а не
         * вводом номера.
         */
        if (quarantineTransferService.findActiveQuarantineNumbers()
                .contains(number)) {
            return KittingResult.rejected(
                    "Ячейка " + number + " в изоляторе брака — внести её "
                            + "в заказ нельзя. На склад её возвращает "
                            + "приёмка перемещения из изолятора"
            );
        }

        if (serialProductionOrderRepository.existsActiveLinkBySerialId(
                cell.getId())) {
            return KittingResult.rejected(
                    "Ячейка " + number + " уже вошла в действующий заказ "
                            + "— со свободных полок она снята"
            );
        }

        /*
         * Потолок состава.
         *
         * Первым ставится лимит самого изделия: классификатор
         * заказчика говорит «в эту систему допускается одна ячейка
         * 5102» (classifier_inclusion.max_quantity, V10), и это
         * требование сильнее плана — два экземпляра плана означают два
         * прибора, а не две ячейки в одном.
         *
         * Без него границей служило число экземпляров операции
         * (см. countRowsOfProductionOrderAndOperation), и на серийных
         * ЗНП оно равно нулю: план заказанного изделия спланирован по
         * основанию «заказ покупателя» (V43), у его строк
         * productionOrder пуст, а запрос считал по заказу-
         * комплектующему. Ноль читается как «размер не задан», и
         * потолок не применялся вовсе — склад вносил вторую ячейку в
         * заказ, где по справочнику допущена одна.
         */
        long already = alreadyAttachedCells(order, cell);

        Long limit = cellLimitOf(order, cell);

        /*
         * Количество из наименования изделия (V130) — тоже предел, и
         * более тесный: у многоточечного датчика число ячеек задаёт
         * текст заказа («…расстояние до точек измерения: 0,8; …»), и
         * внести больше, чем там перечислено, нельзя. Меньшее из двух
         * значений и становится границей.
         */
        Long nameLimit = nameLimitOf(
                row,
                order,
                kinds.isEmpty() && cell.getProductClassifier() != null
                        ? List.of(cell.getProductClassifier())
                        : kinds
        );

        if (nameLimit != null && (limit == null || nameLimit < limit)) {
            limit = nameLimit;
        }

        if (limit != null && already >= limit) {
            return KittingResult.rejected(
                    "В заказ «" + order.getNumber() + "» допущено " + limit
                            + " яч. «" + cell.getDisplayName() + "», уже вошло "
                            + already + " — сверх состава изделия номер не вносится"
            );
        }

        long required = plannedSizeOf(row, order, operation);

        /*
         * Количество из наименования (V130) задаёт не только потолок,
         * но и нижнюю границу состава: план серийного ЗНП считается по
         * заказу покупателя и даёт один экземпляр изделия, а ячеек в
         * нём столько, сколько точек измерения перечислено в
         * наименовании. Плановая единица здесь — прибор, а не ячейка,
         * поэтому она не может отказать на второй номер: без этого
         * склад вносил первую ячейку и получал «заказано 1, лишних
         * номеров не принимаем» на работе, где нужно тринадцать.
         */
        if (nameLimit != null && nameLimit > required) {
            required = nameLimit;
        }

        if (required > 0 && already >= required) {
            return KittingResult.rejected(
                    "В заказ «" + order.getNumber() + "» уже вошло "
                            + already + " яч. — заказано " + required
                            + ", лишних номеров не принимаем"
            );
        }

        SerialProductionOrder link = new SerialProductionOrder();

        link.setSerial(cell);
        link.setProductionOrder(order);
        link.setOperation(operation);
        link.setCreatedBy(executor);
        link.setNote(LINK_NOTE);

        serialProductionOrderRepository.save(link);

        /*
         * ЖУРНАЛ: событие хранит состояние номера НА МОМЕНТ записи
         * (serialStatus в снимке), поэтому запись идёт после смены
         * статуса — иначе история показала бы ячейку всё ещё лежащей
         * на складе.
         */
        journal.recordInProduction(List.of(cell), order, executor);

        /*
         * Передача подразделению-получателю (V81): ячейка снята с полки, но числится на складе,
         * пока цех не подтвердит приёмку. До этого момента её держит плашка ожидания в реестре.
         */
        handoverService.openForOrder(List.of(cell), order, operation, executor);

        /*
         * Обновлённый состав заказа: раздел вносит ячейку без
         * перезагрузки страницы и подставляет номера в строку прямо
         * из ответа, поэтому сервис читает матрицу заново — уже с
         * только что сохранённой связью.
         */
        List<String> attachedNumbers = serialProductionOrderRepository
                .findCellsByZnpNumbers(List.of(order.getNumber()))
                .stream()
                .map(ZnpCellLinkView::getCellNumber)
                .toList();

        return KittingResult.accepted(
                "Ячейка " + number + " вошла в заказ «" + order.getNumber()
                        + "»",
                attachedNumbers
        );
    }

    /**
     * Номер из поля ввода: только цифры, ровно девять.
     *
     * Поле принимает вставку из буфера и сканер, поэтому пробелы,
     * дефисы и перевод строки срезаются, а всё, что не стало девятью
     * цифрами, отклоняется — иначе кладовщик привязал бы ячейку по
     * неполному номеру и заметил бы это на сборке.
     */
    private static String normalizeNumber(String text) {

        if (text == null || text.isBlank()) {
            return null;
        }

        String digits = text.replaceAll("\\D", "");

        return digits.length() == FULL_NUMBER_LENGTH ? digits : null;
    }

    /**
     * Ячейка из реестра по полному номеру.
     *
     * Поиск арифметикой «код × 100000 + серия» — тот же, что в
     * глобальном поиске и в складском перечне: номер печатают именно
     * так, и разбор его на две части держит согласованность экрана с
     * реестром. Классификатор подтянут fetch join'ом: open-in-view
     * выключен, а наименование изделие печатает само.
     */
    private ProductSerial findCellByFullNumber(String fullNumber) {
        return serialRepository.findDetailsByFullNumbers(List.of(fullNumber))
                .stream()
                .findFirst()
                .orElse(null);
    }

    /**
     * Заказ-комплектующий, под который поднята данная строка графика.
     *
     * Ищется так же, как список раздела: строка графика находит свой
     * серийник по паре «заказ покупателя + позиция + индекс
     * экземпляра» (V43), а заказ-комплектующий — по паре «серийник +
     * операция» в матрице (V20). Основание строки для этого не годится:
     * у строк, спланированных планировщиком заказа покупателя,
     * productionOrder пуст, и прежний поиск по нему отклонял живую
     * работу с подписью «привязать ячейку не к чему».
     *
     * Среди найденных заказов предпочтён действующий: снятый с работы
     * заказ возвращается вызывающему коду отдельно, чтобы он подписал
     * отказ иначе, чем отсутствие заказа.
     */
    private ProductionOrder findZnpOrderOfRow(OrderScheduleRow row) {

        if (row.getOperation() == null) {
            return null;
        }

        /*
         * Строки группового ЗНП (V56) планируются самим заказом: у них
         * основание и есть заказ-комплектующий, и матрица к моменту
         * привязки ещё пуста — искать по серийнику нечего.
         */
        if (row.isProductionOrderBased()) {
            return row.getProductionOrder();
        }

        ProductionOrderSerialProjection serial =
                serialService.resolve(List.of(row)).get(row.getId());

        if (serial == null || serial.getSerialId() == null) {
            /*
             * Выпуск ещё не создан либо экземпляр не обеспечен номером:
             * у строки нет изделия, а значит, нет и пары, по которой
             * матрица связала бы её с заказом.
             */
            return row.getProductionOrder();
        }

        List<ProductionOrder> orders =
                serialProductionOrderRepository
                        .findZnpOrdersBySerialAndOperation(
                                serial.getSerialId(),
                                row.getOperation().getId()
                        );

        for (ProductionOrder candidate : orders) {
            if (candidate.isActive()) {
                return candidate;
            }
        }

        return orders.isEmpty() ? null : orders.get(0);
    }

    /**
     * Сколько ячеек такого же изделия уже вошло в заказ.
     *
     * Считается по классификатору, а не по всем строкам матрицы: в
     * той же матрице стоит изделие-носитель, и общий счётчик
     * приписывал бы ему роль ячейки («вошло 2» при одной внесённой).
     */
    private long alreadyAttachedCells(ProductionOrder order, ProductSerial cell) {

        Long classifierId = cell.getProductClassifier() == null
                ? null
                : cell.getProductClassifier().getId();

        return classifierId == null
                ? serialProductionOrderRepository
                        .countByProductionOrder_Id(order.getId())
                : serialProductionOrderRepository.countCellsOfClassifierInOrder(
                        order.getId(), classifierId);
    }

    /**
     * Сколько ячеек этого изделия допускает изделие-носитель заказа.
     *
     * Границу задаёт состав изделия из справочника
     * (classifier_inclusion, V10): «в датчик 1192 допускается одна
     * ячейка ЯПР20М». Она сильнее плана, потому что экземпляры плана
     * считают приборы, а не детали одного прибора.
     *
     * Носитель ищется составом заказ-комплектующего: в матрицу наряду с
     * ячейками входит выпускаемое изделие, и только оно имеет позицию
     * заказа покупателя. У группового ЗНП выпуска нет — выдача пустая,
     * и потолок по составу изделия к нему неприменим.
     *
     * Из нескольких записей справочника берётся наименьший предел:
     * заказ обязан уложиться в самый тесный из допущенных.
     *
     * @return null, если изделие заказа лимита не задаёт
     */
    private Long cellLimitOf(ProductionOrder order, ProductSerial cell) {

        Long cellClassifierId = cell.getProductClassifier() == null
                ? null
                : cell.getProductClassifier().getId();

        if (cellClassifierId == null || order.getId() == null) {
            return null;
        }

        Long limit = null;

        for (Long carrierId
                : itemRepository.findCarrierClassifierIdsOfZnp(order.getId())) {

            for (ClassifierInclusion inclusion
                    : inclusionRepository.findByOwnerAndTarget(
                            carrierId, cellClassifierId)) {

                BigDecimal max = inclusion.getMaxQuantity();

                if (max == null || max.signum() <= 0) {
                    continue;
                }

                /* Дробный предел округляется вниз: полупустая ячейка не бывает. */
                long allowed = max.setScale(0, RoundingMode.FLOOR).longValue();

                if (allowed > 0 && (limit == null || allowed < limit)) {
                    limit = allowed;
                }
            }
        }

        return limit;
    }

    /**
     * Сколько ячеек требует наименование изделия-носителя.
     *
     * У многоточечных датчиков число ячеек задаёт текст заказа:
     * «Измеритель температуры многоточечный ДТМ3-10-1-16,00-…
     * (расстояние до точек измерения: 0,8; 1,8; …; 15,8)» — ячеек
     * столько, сколько элементов в перечислении. Технолог помечает
     * такую позицию состава галочкой и указывает фразу и разделитель
     * (V130), а сервис считает элементы.
     *
     * Из нескольких записей справочника берётся наибольшее число:
     * требование «внести столько ячеек» сильнее, и занизить его
     * значило бы закрыть операцию с недобором. Ноль означает, что
     * настройки нет или фразы в наименовании не оказалось, — тогда
     * работает привычная граница состава.
     *
     * @param carrierClassifierId классификатор изделия-носителя
     * @param cellKinds           виды ячеек, допускаемые операцией
     * @param displayName         наименование изделия позиции заказа
     */
    private Long nameRequired(Long carrierClassifierId,
                              List<ProductClassifier> cellKinds,
                              String displayName) {

        if (carrierClassifierId == null
                || cellKinds == null || cellKinds.isEmpty()
                || displayName == null || displayName.isBlank()) {
            return null;
        }

        Long required = null;

        for (ProductClassifier cellKind : cellKinds) {

            for (ClassifierInclusion inclusion
                    : inclusionRepository.findByOwnerAndTarget(
                            carrierClassifierId, cellKind.getId())) {

                if (!inclusion.isQuantityFromName()) {
                    continue;
                }

                long counted = NameQuantityParser.count(
                        displayName,
                        inclusion.getNamePhrase(),
                        inclusion.getNameSeparator()
                );

                if (counted > 0 && (required == null || counted > required)) {
                    required = counted;
                }
            }
        }

        return required;
    }

    /**
     * Сколько ячеек этого вида требует наименование изделия-носителя.
     *
     * Отличие от {@link #nameRequired}: здесь вид ячейки уже известен
     * (кладовщик вносит конкретный номер), поэтому перебираются только
     * допущенные операцией виды. Наименование берётся из позиции
     * заказа покупателя — той же, чей текст печатает 1С.
     *
     * @return null, если настройки нет или наименование её не содержит
     */
    private Long nameLimitOf(OrderScheduleRow row,
                             ProductionOrder order,
                             List<ProductClassifier> cellKinds) {

        if (cellKinds == null || cellKinds.isEmpty()) {
            return null;
        }

        String displayName = serialService.itemNameOf(
                row, serialService.resolveItemNames(List.of(row))
        );

        if (displayName == null || displayName.isBlank()) {
            return null;
        }

        Long required = null;

        for (Long carrierId
                : itemRepository.findCarrierClassifierIdsOfZnp(order.getId())) {

            for (ProductClassifier cellKind : cellKinds) {

                for (ClassifierInclusion inclusion
                        : inclusionRepository.findByOwnerAndTarget(
                                carrierId, cellKind.getId())) {

                    if (!inclusion.isQuantityFromName()) {
                        continue;
                    }

                    long counted = NameQuantityParser.count(
                            displayName,
                            inclusion.getNamePhrase(),
                            inclusion.getNameSeparator()
                    );

                    if (counted > 0
                            && (required == null || counted > required)) {
                        required = counted;
                    }
                }
            }
        }

        return required;
    }

    /**
     * Размер комплектования по плану — сколько экземпляров операции
     * заказано.
     *
     * Считается по тому же основанию, которым спланирована строка:
     * групповой ЗНП планирует работу сам (V56), а работу серийного
     * заказ-комплектующего планируют по заказу покупателя (V43), и
     * подсчёт по заказу-комплектующему там даёт ноль.
     *
     * @return 0, если планом размер не задан — потолок тогда не
     *         применяется
     */
    private long plannedSizeOf(OrderScheduleRow row,
                               ProductionOrder order,
                               Operation operation) {

        if (operation.getId() == null) {
            return 0L;
        }

        if (row.isProductionOrderBased()) {
            return scheduleRowRepository
                    .countRowsOfProductionOrderAndOperation(
                            order.getId(), operation.getId());
        }

        if (row.getCustomerOrder() == null
                || row.getCustomerOrder().getId() == null
                || row.getItemPosition() == null) {
            return 0L;
        }

        return scheduleRowRepository
                .countRowsOfCustomerOrderItemAndOperation(
                        row.getCustomerOrder().getId(),
                        row.getItemPosition(),
                        operation.getId());
    }

    /**
     * Счётчики разделов комплектования — для бокового меню.
     *
     * Считаются тем же отбором, что и списки разделов, и одним
     * проходом на склад. Прежняя граница — «все строки плана склада» —
     * завышала цифру заказа, по которому заказ-комплектующий ещё не
     * поднят: планировщик создаёт такие строки при планировании
     * заказа покупателя, и счётчик показывал кладовщику работу,
     * которой у его склада пока нет.
     */
    @Transactional(readOnly = true)
    public KittingCounts countSections() {

        /*
         * Счётчики разделов считаются тем же отбором, что и их списки.
         *
         * «Комплектование ячеек по ЗНП» считает строки KITTING_ZNP с
         * поднятым заказ-комплектующим (список раздела показывает
         * только их), «Комплектование деталей и материалов» — все
         * строки KITTING своего склада, склад готовой продукции
         * считается отдельно.
         */
        KittingRows znpRows = splitByZnp(Section.ZNP);
        KittingRows plainRows = splitByZnp(Section.PLAIN);
        KittingRows device = splitByZnp(Section.DEVICE);

        /*
         * Склад готовой продукции считает все свои строки, а не
         * только те, под которые заказ-комплектующий не поднят:
         * список раздела берёт операции целиком (findOperations), и
         * счётчик обязан показывать ту же цифру. Поднятый заказ на
         * получение прибора работу не отменяет, а уточняет.
         */
        long deviceCount = device.withZnp().size()
                + device.withoutZnp().size();

        return new KittingCounts(
                znpRows.withZnp().size(),
                plainRows.withZnp().size() + plainRows.withoutZnp().size(),
                deviceCount
        );
    }

    /** Число работ каждого раздела комплектования. */
    public record KittingCounts(
            long znp,
            long plain,
            long device
    ) {
    }

    /** Раздел по параметру адреса; неизвестное значение — ЗНП. */
    public static Section ofNullable(String value) {
        if (value != null) {
            String normalized = value.trim().toLowerCase();

            for (Section section : Section.values()) {
                if (section.param().equals(normalized)) {
                    return section;
                }
            }
        }

        return Section.ZNP;
    }

    /*
     * Подразделение склада по коду справочника.
     *
     * Список, а не один идентификатор, — потому что выборка графика
     * отбирает работы по набору подразделений: если в справочнике
     * заведётся второе подразделение того же склада, раздел подхватит
     * его без правки кода.
     *
     * Исключение — «Комплектование ячеек по ЗНП»: его работа
     * определяется ТИПОМ операции (KITTING_ZNP), а не складом,
     * за которым техпроцесс закрепил операцию. В техпроцессе ячейки
     * стоят за складом полуфабрикатов, а раздел живёт за складом
     * комплектования, и отбор по подразделению оставил бы раздел
     * пустым. Поэтому раздел берёт ячейки по ЗНП по всем
     * подразделениям: тип операции уже уникален.
     */
    private List<Long> unitIds(Section section) {

        if (section == Section.ZNP) {
            return organizationUnitRepository
                    .findAllByActiveTrueOrderByNameAsc()
                    .stream()
                    .map(OrganizationUnit::getId)
                    .toList();
        }

        return organizationUnitRepository
                .findByCodeIgnoreCase(section.getUnitCode())
                .map(unit -> List.of(unit.getId()))
                .orElse(List.of());
    }

    /**
     * Итог привязки ячейки: проведено или отвергнуто и почему.
     *
     * Форма {@code SubassemblyKittingService.KittingResult} здесь не
     * переиспользуется намеренно: та несёт размер внесённого состава,
     * а разделу нужен только ответ кладовщику — одна ячейка за раз, и
     * число в сообщении ничего бы не добавило.
     *
     * {@code attachedNumbers} — состав заказа после успешного
     * внесения: раздел вносит номер без перезагрузки страницы и
     * обновляет список ячеек и подсказку «внесено/осталось» прямо по
     * ответу сервиса. У отказа список пуст.
     */
    public record KittingResult(boolean completed,
                                String message,
                                List<String> attachedNumbers) {

        public static KittingResult accepted(String message) {
            return new KittingResult(true, message, List.of());
        }

        public static KittingResult accepted(String message,
                                             List<String> attachedNumbers) {
            return new KittingResult(
                    true,
                    message,
                    attachedNumbers == null
                            ? List.of()
                            : attachedNumbers
            );
        }

        public static KittingResult rejected(String message) {
            return new KittingResult(false, message, List.of());
        }

        /** Сколько ячеек вошло в заказ — для подсказки «внесено/осталось». */
        public long attachedCount() {
            return attachedNumbers == null ? 0L : attachedNumbers.size();
        }
    }
}
