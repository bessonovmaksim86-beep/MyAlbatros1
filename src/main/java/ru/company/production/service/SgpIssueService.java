package ru.company.production.service;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.company.production.entity.AppUser;
import ru.company.production.entity.CustomerOrder;
import ru.company.production.entity.CustomerOrderItem;
import ru.company.production.entity.CustomerOrderItemStatus;
import ru.company.production.entity.CustomerOrderStatus;
import ru.company.production.entity.ProductClassifier;
import ru.company.production.entity.ProductSerial;
import ru.company.production.entity.ProductType;
import ru.company.production.entity.SgpStockItem;
import ru.company.production.entity.SgpStockStatus;
import ru.company.production.repository.CustomerOrderItemRepository;
import ru.company.production.repository.CustomerOrderItemView;
import ru.company.production.repository.CustomerOrderRepository;
import ru.company.production.repository.OrderClassifierPairView;
import ru.company.production.repository.ProductSerialRepository;
import ru.company.production.repository.SgpIssueOrderQueueView;
import ru.company.production.repository.SgpStockItemRepository;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Выдача позиций склада ГП в состав заказ-наряда покупателя (ЗП).
 *
 * Кладовщик выдаёт позиции СГП «на заказ» скопом, без привязки к конкретному
 * изделию: цех настройки привяжет прибор к изделию сам (см.
 * {@link SystemBindingService}). Поэтому здесь позиция СГП привязывается к
 * СТРОКЕ заказа покупателя по изделию (классификатору), а не к экземпляру
 * изделия. Тот же смысл, что у комплектования ячеек в групповой ЗНП
 * ({@link InstrumentKittingService}): склад набирает состав заказа, а
 * распределение по изделиям делает производство.
 *
 * Границы выдачи:
 * <ul>
 *   <li>позиция обязана быть свободной ({@link SgpStockStatus#ON_STOCK}) —
 *       выданную под систему или уже вошедшую в заказ вторично не отдают;</li>
 *   <li>номер не должен быть уже закреплён за другой строкой заказа — иначе
 *       одно изделие попало бы в два заказ-наряда;</li>
 *   <li>изделие позиции обязано быть в строках заказа: выдать в заказ то,
 *       чего в нём не заказывали, кладовщик не может;</li>
 *   <li>количество позиций одной строки не превышает заказанное количество —
 *       уже закреплённые номера (выпуском или этой же выдачей) считаются.</li>
 * </ul>
 *
 * Снятие позиции со СГП и откат привязки — отдельная операция (место в модели
 * заложено полем {@code removed_at}), здесь её нет.
 */
@Service
@RequiredArgsConstructor
public class SgpIssueService {

    /**
     * Статусы заказов, в которые выдача разрешена.
     *
     * Закрытый, отменённый, удалённый и приостановленный заказ позиции не
     * принимает: привязка к строке такого заказа исказила бы состав выпуска
     * и счётчик готовности заказа.
     */
    private static final Set<CustomerOrderStatus> ISSUABLE = EnumSet.of(
            CustomerOrderStatus.NEW,
            CustomerOrderStatus.IN_WORK,
            CustomerOrderStatus.PARTIALLY_DONE,
            CustomerOrderStatus.OVERDUED
    );

    private final CustomerOrderRepository orderRepository;
    private final CustomerOrderItemRepository itemRepository;
    private final SgpStockItemRepository sgpRepository;
    private final ProductSerialRepository serialRepository;
    private final SerialMovementJournalService journal;

    /**
     * Очередь выдачи: заказы покупателя, которым что-то можно выдать со СГП.
     *
     * Доступное количество по заказу считается суммой свободных позиций СГП
     * по изделиям строк заказа: и очередь, и карта свободных склада читаются
     * одним запросом каждый, чтобы экран из десятков заказов не превратился
     * в десятки обращений к базе.
     */
    @Transactional(readOnly = true)
    public List<IssueOrderRow> findQueue() {

        List<SgpIssueOrderQueueView> orders =
                orderRepository.findSgpIssueQueue(List.copyOf(ISSUABLE));

        if (orders.isEmpty()) {
            return List.of();
        }

        Map<Long, Long> freeByClassifier = freeByClassifier();

        List<Long> ids = orders.stream().map(SgpIssueOrderQueueView::getId)
                .filter(java.util.Objects::nonNull)
                .toList();

        Map<Long, List<Long>> classifiersByOrder = new LinkedHashMap<>();

        for (OrderClassifierPairView pair
                : itemRepository.findOrderClassifierPairs(ids)) {

            if (pair.getOrderId() == null) {
                continue;
            }

            classifiersByOrder
                    .computeIfAbsent(pair.getOrderId(), key -> new ArrayList<>())
                    .add(pair.getClassifierId());
        }

        List<IssueOrderRow> rows = new ArrayList<>(orders.size());

        for (SgpIssueOrderQueueView order : orders) {

            long available = classifiersByOrder
                    .getOrDefault(order.getId(), List.of())
                    .stream()
                    .mapToLong(classifierId ->
                            freeByClassifier.getOrDefault(classifierId, 0L))
                    .sum();

            rows.add(new IssueOrderRow(
                    order.getId(),
                    order.getNumber(),
                    order.getCustomerName(),
                    order.getDueDate(),
                    order.getStatus(),
                    available
            ));
        }

        return List.copyOf(rows);
    }

    /**
     * Экран выдачи заказа: его строки и свободные позиции СГП по изделиям
     * заказа.
     *
     * Позиции СГП отдаются сгруппированными по строке заказа, в которую они
     * попадут, — кладовщик видит, что именно уйдёт в каждую строку, и не
     * может отметить позицию, которой некуда деть.
     */
    @Transactional(readOnly = true)
    public IssueView loadView(Long orderId) {

        CustomerOrder order = requireIssuableOrder(orderId);

        List<CustomerOrderItemView> lines =
                itemRepository.findItemsByOrderId(orderId);

        Map<Long, Long> freeByClassifier = freeByClassifier();

        /*
         * Свободные позиции СГП группирую по изделию: строке заказа нужны
         * ровно те номера, чьё изделие в ней заказано.
         */
        Map<Long, List<SgpStockItem>> freeByItem = new LinkedHashMap<>();

        for (SgpStockItem item
                : sgpRepository.findAllByRemovedAtIsNullAndStatusOrderByArrivedAtAsc(
                        SgpStockStatus.ON_STOCK)) {

            Long classifierId = item.getClassifier() == null
                    ? null
                    : item.getClassifier().getId();

            if (classifierId == null) {
                continue;
            }

            freeByItem.computeIfAbsent(classifierId, key -> new ArrayList<>())
                    .add(item);
        }

        List<IssueLineRow> lineRows = new ArrayList<>(lines.size());

        for (CustomerOrderItemView line : lines) {

            if (line.getStatus() == CustomerOrderItemStatus.CANCELLED) {
                continue;
            }

            Long classifierId = line.getClassifierId();

            long bound = classifierId == null
                    ? 0L
                    : serialRepository.countByCustomerOrderItem_Id(line.getId());

            List<SgpStockItem> available = classifierId == null
                    ? List.of()
                    : freeByItem.getOrDefault(classifierId, List.of());

            /*
             * Строка закрыта заказанным количеством: позиций СГП к ней не
             * предлагают, иначе кладовщик отметил бы лишнее и получил отказ
             * при проведении.
             */
            long room = room(line, bound);

            List<IssueStockRow> stockRows = new ArrayList<>(
                    (int) Math.min(available.size(), room));

            for (int index = 0;
                    index < available.size() && index < room;
                    index++) {

                SgpStockItem stock = available.get(index);

                stockRows.add(new IssueStockRow(
                        stock.getId(),
                        stock.getSerialId(),
                        stock.getFullNumber(),
                        stock.getProductType() == null
                                ? "—"
                                : stock.getProductType().getDisplayName()
                ));
            }

            lineRows.add(new IssueLineRow(
                    line.getId(),
                    line.getItemPosition(),
                    classifierLabel(line),
                    quantityLabel(line),
                    bound,
                    freeByClassifier.getOrDefault(classifierId, 0L),
                    room,
                    stockRows
            ));
        }

        return new IssueView(order.getId(), order.getNumber(), lineRows);
    }

    /**
     * Проведение выдачи: выбранные позиции СГП входят в состав заказа.
     *
     * Номера привязываются к строке заказа по изделию, а позиция СГП гасится
     * ({@link SgpStockStatus#IN_ORDER}) с указанием строки — реестр СГП
     * продолжает её показывать, но уже как вошедшую в заказ.
     *
     * Позиции, не прошедшие проверку (не свободна, номер уже в заказе,
     * изделие не заказано, строка заполнена), собираются в отказ и в заказ
     * НЕ попадают; проведение отклоняется целиком, если принято хотя бы одно
     * такое решение — кладовщик обязан увидеть список и снять лишнее, а не
     * получить «половину заказа» молча.
     */
    @Transactional
    public IssueResult issue(Long orderId, List<Long> stockItemIds, AppUser user) {

        CustomerOrder order = requireIssuableOrder(orderId);

        if (stockItemIds == null || stockItemIds.isEmpty()) {
            return IssueResult.rejected(
                    "Не отмечено ни одной позиции для выдачи");
        }

        Map<Long, CustomerOrderItem> lineByClassifier =
                issuableLinesByClassifier(orderId);

        if (lineByClassifier.isEmpty()) {
            return IssueResult.rejected(
                    "В заказе «" + order.getNumber()
                            + "» нет строк, принимающих выдачу со склада ГП");
        }

        /*
         * Сколько номеров каждой строки уже закреплено: лимит строки
         * проверяется по факту закрепления, а не по количеству готовых
         * изделий, иначе выпуск и выдача удвоили бы состав заказа.
         */
        Map<Long, Long> boundByLine = new LinkedHashMap<>();
        Map<Long, CustomerOrderItem> chosenByLine = new LinkedHashMap<>();

        List<String> errors = new ArrayList<>();
        List<SgpStockItem> accepted = new ArrayList<>();
        List<ProductSerial> issuedSerials = new ArrayList<>();

        for (Long stockItemId : stockItemIds) {

            if (stockItemId == null) {
                continue;
            }

            SgpStockItem stock = sgpRepository.findById(stockItemId).orElse(null);

            if (stock == null || stock.getRemovedAt() != null) {
                errors.add("Позиция СГП не найдена на складе");
                continue;
            }

            if (stock.getStatus() != SgpStockStatus.ON_STOCK) {
                errors.add(stock.getFullNumber()
                        + " — уже " + statusPhrase(stock.getStatus()));
                continue;
            }

            Long classifierId = stock.getClassifier() == null
                    ? null
                    : stock.getClassifier().getId();

            CustomerOrderItem line = classifierId == null
                    ? null
                    : lineByClassifier.get(classifierId);

            if (line == null) {
                errors.add(stock.getFullNumber()
                        + " — изделие не заказано в этом заказ-наряде");
                continue;
            }

            ProductSerial serial = serialRepository
                    .findById(stock.getSerialId())
                    .orElse(null);

            if (serial == null) {
                errors.add(stock.getFullNumber() + " — номер не найден");
                continue;
            }

            if (serial.getCustomerOrderItem() != null) {
                errors.add(stock.getFullNumber()
                        + " — номер уже закреплён за заказ-нарядом");
                continue;
            }

            long bound = boundByLine.computeIfAbsent(line.getId(),
                    id -> serialRepository.countByCustomerOrderItem_Id(id));

            if (bound >= room(line, bound)) {
                errors.add(stock.getFullNumber() + " — строка «"
                        + line.getPosition() + "» уже заполнена ("
                        + quantityLabel(line.getQuantity(), line.getUnit()) + ")");
                continue;
            }

            boundByLine.merge(line.getId(), 1L, Long::sum);
            chosenByLine.putIfAbsent(line.getId(), line);

            serial.setCustomerOrderItem(line);
            accepted.add(stock);
            issuedSerials.add(serial);
        }

        if (!errors.isEmpty()) {
            return IssueResult.rejected(
                    "Выдача не проведена, проверьте позиции: "
                            + String.join("; ", errors));
        }

        if (accepted.isEmpty()) {
            return IssueResult.rejected(
                    "Нечего выдавать: отмеченные позиции уже разобраны");
        }

        for (SgpStockItem stock : accepted) {
            stock.setStatus(SgpStockStatus.IN_ORDER);
            stock.setOrderItemId(chosenByLine.get(stock.getClassifier().getId()).getId());
        }

        sgpRepository.saveAll(accepted);

        /*
         * Выдача обязана быть видна в журнале номера: позиция ушла со склада
         * ГП, и без строки паспорт показывал бы изделие «лежащим на СГП» —
         * разрыв, который потом не восстановишь.
         */
        journal.recordIssuedToOrder(
                issuedSerials, user, java.time.LocalDateTime.now());

        return IssueResult.accepted(
                "Выдано в заказ «" + order.getNumber() + "»: "
                        + accepted.size()
                        + " поз. Цех настройки привяжет приборы к изделиям"
                        + " на операции сборки системы.");
    }

    /*
     * ============================================================
     * ВЫДАЧА ПРИБОРА ПОД СИСТЕМУ (КОМПЛЕКТОВАНИЕ)
     * ============================================================
     */

    /**
     * Очередь выдачи приборов под системы.
     *
     * В очередь попадают заказы, где заказана СИСТЕМА и на СГП лежит
     * свободный ПРИБОР: выдача прибора под систему — не отгрузка, а
     * комплектование под сборку изделия, и без неё заказ-наряд с системами
     * провести нельзя (см. требование правила).
     *
     * «Доступно» здесь — число свободных приборов на складе вообще, а не по
     * изделию строки: прибор под систему подбирает цех настройки по составу
     * системы, склад обязан лишь обеспечить нужное количество.
     */
    @Transactional(readOnly = true)
    public List<IssueOrderRow> findSystemQueue() {

        List<SgpIssueOrderQueueView> orders =
                orderRepository.findSgpSystemQueue(List.copyOf(ISSUABLE));

        if (orders.isEmpty()) {
            return List.of();
        }

        long freeDevices = freeDevices().size();

        List<IssueOrderRow> rows = new ArrayList<>(orders.size());

        for (SgpIssueOrderQueueView order : orders) {
            rows.add(new IssueOrderRow(
                    order.getId(),
                    order.getNumber(),
                    order.getCustomerName(),
                    order.getDueDate(),
                    order.getStatus(),
                    freeDevices
            ));
        }

        return List.copyOf(rows);
    }

    /**
     * Экран выдачи приборов под системы: строки-системы заказа и свободные
     * приборы склада ГП.
     */
    @Transactional(readOnly = true)
    public SystemIssueView loadSystemView(Long orderId) {

        CustomerOrder order = requireIssuableOrder(orderId);

        List<CustomerOrderItem> systemLines = systemLines(orderId);

        List<IssueStockRow> devices = new ArrayList<>();

        for (SgpStockItem stock : freeDevices()) {
            devices.add(new IssueStockRow(
                    stock.getId(),
                    stock.getSerialId(),
                    stock.getFullNumber(),
                    stock.getProductType() == null
                            ? "—"
                            : stock.getProductType().getDisplayName()
            ));
        }

        long required = requiredSystems(systemLines);
        long issued = issuedForOrder(orderId, systemLines);

        return new SystemIssueView(
                order.getId(),
                order.getNumber(),
                systemLineLabels(systemLines),
                required,
                issued,
                Math.max(0L, required - issued),
                devices
        );
    }

    /**
     * Проведение выдачи приборов под системы.
     *
     * Позиция становится {@link SgpStockStatus#ISSUED_TO_SYSTEM} с указанием
     * строки-системы, под которую её взяли; номер системы здесь НЕ ставится
     * — система получает серийник и номер только на операции привязки в цехе
     * настройки (V104, V107), и цех обязан подтвердить полученный номер.
     *
     * За заказ отдаётся не больше приборов, чем заказано систем: иначе
     * лишние приборы зависли бы «выданными» без изделия.
     */
    @Transactional
    public IssueResult issueForSystem(Long orderId,
                                      List<Long> stockItemIds,
                                      AppUser user) {

        CustomerOrder order = requireIssuableOrder(orderId);

        if (stockItemIds == null || stockItemIds.isEmpty()) {
            return IssueResult.rejected(
                    "Не отмечено ни одного прибора для выдачи под систему");
        }

        List<CustomerOrderItem> systemLines = systemLines(orderId);

        if (systemLines.isEmpty()) {
            return IssueResult.rejected(
                    "В заказе «" + order.getNumber()
                            + "» нет строк-систем: выдавать прибор под систему некуда");
        }

        long required = requiredSystems(systemLines);
        long alreadyIssued = issuedForOrder(orderId, systemLines);
        long room = required < 0 ? Long.MAX_VALUE : Math.max(0L, required - alreadyIssued);

        List<String> errors = new ArrayList<>();
        List<SgpStockItem> accepted = new ArrayList<>();
        List<ProductSerial> issuedSerials = new ArrayList<>();

        Long lineId = systemLines.get(0).getId();

        for (Long stockItemId : stockItemIds) {

            if (stockItemId == null) {
                continue;
            }

            SgpStockItem stock = sgpRepository.findById(stockItemId).orElse(null);

            if (stock == null || stock.getRemovedAt() != null) {
                errors.add("Позиция СГП не найдена на складе");
                continue;
            }

            if (stock.getStatus() != SgpStockStatus.ON_STOCK) {
                errors.add(stock.getFullNumber()
                        + " — уже " + statusPhrase(stock.getStatus()));
                continue;
            }

            if (stock.getProductType() != ProductType.DEVICE) {
                errors.add(stock.getFullNumber() + " — под систему выдают прибор, а тут "
                        + (stock.getProductType() == null
                                ? "неизвестно что"
                                : stock.getProductType().getDisplayName().toLowerCase()));
                continue;
            }

            if (accepted.size() >= room) {
                errors.add(stock.getFullNumber() + " — приборов выдано уже по заказанному"
                        + " количеству систем (" + required + ")");
                continue;
            }

            ProductSerial serial = serialRepository
                    .findById(stock.getSerialId())
                    .orElse(null);

            if (serial == null) {
                errors.add(stock.getFullNumber() + " — номер не найден");
                continue;
            }

            stock.setStatus(SgpStockStatus.ISSUED_TO_SYSTEM);
            stock.setOrderItemId(lineId);

            accepted.add(stock);
            issuedSerials.add(serial);
        }

        if (!errors.isEmpty()) {
            return IssueResult.rejected(
                    "Выдача не проведена, проверьте приборы: "
                            + String.join("; ", errors));
        }

        if (accepted.isEmpty()) {
            return IssueResult.rejected(
                    "Нечего выдавать: отмеченные приборы уже разобраны");
        }

        sgpRepository.saveAll(accepted);

        journal.recordIssuedToSystem(
                issuedSerials, user, java.time.LocalDateTime.now());

        return IssueResult.accepted(
                "Выдано под системы заказа «" + order.getNumber() + "»: "
                        + accepted.size() + " приб. Начальник цеха настройки"
                        + " подтвердит номер прибора на операции получения.");
    }

    /** Свободные приборы склада ГП — то, что выдают под системы. */
    private List<SgpStockItem> freeDevices() {

        return sgpRepository
                .findAllByRemovedAtIsNullAndStatusOrderByArrivedAtAsc(
                        SgpStockStatus.ON_STOCK)
                .stream()
                .filter(item -> item.getProductType() == ProductType.DEVICE)
                .toList();
    }

    /** Строки заказа, в которых заказана система, в порядке позиций. */
    private List<CustomerOrderItem> systemLines(Long orderId) {

        return itemRepository.findByCustomerOrder_IdOrderByPositionAsc(orderId)
                .stream()
                .filter(item -> item.getStatus() != CustomerOrderItemStatus.CANCELLED)
                .filter(item -> item.getProductClassifier() != null
                        && item.getProductClassifier().getProductType()
                            == ProductType.SYSTEM)
                .toList();
    }

    /**
     * Сколько систем заказано суммой по строкам.
     *
     * {@code -1} — количество не задано ни в одной строке: ограничивать
     * выдачу тогда нечем, и экран обязан сказать «без ограничения», а не
     * показать нули.
     */
    private static long requiredSystems(List<CustomerOrderItem> systemLines) {

        long total = 0L;
        boolean unlimited = false;

        for (CustomerOrderItem line : systemLines) {
            if (line.getQuantity() == null) {
                unlimited = true;
                continue;
            }
            total += line.getQuantity().longValue();
        }

        return unlimited && total == 0L ? -1L : total;
    }

    /** Сколько приборов уже выдано под системы этого заказа. */
    private long issuedForOrder(Long orderId,
                                List<CustomerOrderItem> systemLines) {

        Set<Long> lineIds = new java.util.HashSet<>();

        for (CustomerOrderItem line : systemLines) {
            lineIds.add(line.getId());
        }

        if (lineIds.isEmpty()) {
            return 0L;
        }

        return sgpRepository
                .findAllByRemovedAtIsNullAndStatusOrderByArrivedAtAsc(
                        SgpStockStatus.ISSUED_TO_SYSTEM)
                .stream()
                .filter(item -> item.getOrderItemId() != null
                        && lineIds.contains(item.getOrderItemId()))
                .count();
    }

    /** Подписи строк-систем для экрана: «позиция — изделие (кол-во)». */
    private static List<String> systemLineLabels(List<CustomerOrderItem> lines) {

        List<String> labels = new ArrayList<>(lines.size());

        for (CustomerOrderItem line : lines) {

            ProductClassifier classifier = line.getProductClassifier();

            String name = classifier == null
                    || classifier.getDisplayName() == null
                    || classifier.getDisplayName().isBlank()
                    ? "Система без наименования"
                    : classifier.getDisplayName().trim();

            String quantity = line.getQuantity() == null
                    ? "количество не задано"
                    : line.getQuantity() + " шт.";

            labels.add("Строка " + (line.getPosition() == null ? "—" : line.getPosition())
                    + " — " + name + " (" + quantity + ")");
        }

        return labels;
    }

    /**
     * Строки заказа, принимающие выдачу, индексированные по изделию.
     *
     * Снятые с выполнения строки исключены: позиция не должна попасть в
     * отменённую строку заказа. Если одну номенклатуру заказывают несколько
     * строк, берётся первая незаполненная — порядок задаёт позиция строки.
     */
    private Map<Long, CustomerOrderItem> issuableLinesByClassifier(Long orderId) {

        Map<Long, CustomerOrderItem> result = new LinkedHashMap<>();

        for (CustomerOrderItem line
                : itemRepository.findByCustomerOrder_IdOrderByPositionAsc(orderId)) {

            if (line.getProductClassifier() == null
                    || line.getStatus() == CustomerOrderItemStatus.CANCELLED) {
                continue;
            }

            result.putIfAbsent(line.getProductClassifier().getId(), line);
        }

        return result;
    }

    /** Заказ, в который разрешена выдача; иначе — понятная ошибка экрана. */
    private CustomerOrder requireIssuableOrder(Long orderId) {

        CustomerOrder order = orderRepository.findById(orderId)
                .orElseThrow(() -> new jakarta.persistence.EntityNotFoundException(
                        "Заказ покупателя не найден"));

        if (!ISSUABLE.contains(order.getStatus())) {
            throw new IllegalStateException(
                    "Заказ «" + order.getNumber()
                            + "» в статусе «" + order.getStatus().getDisplayName()
                            + "» — выдача со склада ГП недоступна");
        }

        return order;
    }

    /** Свободные позиции СГП как карта «изделие → количество». */
    private Map<Long, Long> freeByClassifier() {

        Map<Long, Long> result = new LinkedHashMap<>();

        for (SgpStockItemRepository.SgpFreeCountProjection row
                : sgpRepository.findFreeCountsByClassifier()) {

            if (row.getClassifierId() != null) {
                result.put(row.getClassifierId(),
                        row.getFreeCount() == null ? 0L : row.getFreeCount());
            }
        }

        return result;
    }

    /**
     * Сколько позиций ещё принимает строка заказа.
     *
     * Незаданное количество трактуется как «не ограничено»: заказ без
     * количества — не повод запрещать выдачу, но и не повод показывать нули.
     */
    private static long room(CustomerOrderItemView line, long bound) {

        BigDecimal quantity = line.getQuantity();

        if (quantity == null) {
            return Long.MAX_VALUE;
        }

        return Math.max(0L, quantity.longValue() - bound);
    }

    /** Сколько позиций ещё принимает строка заказа (сущность). */
    private static long room(CustomerOrderItem line, long bound) {

        BigDecimal quantity = line.getQuantity();

        if (quantity == null) {
            return Long.MAX_VALUE;
        }

        return Math.max(0L, quantity.longValue() - bound);
    }

    /** Подпись изделия строки заказа: «код — наименование». */
    private static String classifierLabel(CustomerOrderItemView line) {

        String name = line.getClassifierName() == null
                || line.getClassifierName().isBlank()
                ? (line.getFullName() == null || line.getFullName().isBlank()
                        ? "Без наименования"
                        : line.getFullName().trim())
                : line.getClassifierName().trim();

        return line.getClassifierCode() == null
                ? name
                : line.getClassifierCode() + " — " + name;
    }

    /** Заказанное количество строки с единицей измерения. */
    private static String quantityLabel(CustomerOrderItemView line) {
        return quantityLabel(line.getQuantity(), line.getUnit());
    }

    /** Подпись количества: «12 шт.»; пустое количество названо незаданным. */
    private static String quantityLabel(BigDecimal quantity, Object unit) {

        String value = quantity == null ? "не задано" : String.valueOf(quantity);

        return unit == null ? value : value + " " + unit;
    }

    /** Подпись состояния позиции в тексте отказа. */
    private static String statusPhrase(SgpStockStatus status) {
        return status == SgpStockStatus.ISSUED_TO_SYSTEM
                ? "выдана под систему"
                : "вошла в состав заказ-наряда";
    }

    /**
     * Строка очереди выдачи.
     *
     * @param available свободных позиций СГП по изделиям строк заказа
     */
    public record IssueOrderRow(
            Long orderId,
            String number,
            String customerName,
            LocalDate dueDate,
            CustomerOrderStatus status,
            long available
    ) {

        public Long getOrderId() {
            return orderId;
        }

        public String getNumber() {
            return number;
        }

        public String getCustomerLabel() {
            return customerName == null || customerName.isBlank()
                    ? "Заказ без заказчика"
                    : customerName.trim();
        }

        public String getStatusLabel() {
            return status == null ? "—" : status.getDisplayName();
        }

        public LocalDate getDueDate() {
            return dueDate;
        }

        public long getAvailable() {
            return available;
        }
    }

    /**
     * Экран выдачи заказа: заказ и его строки со свободными позициями СГП.
     */
    public record IssueView(Long orderId, String number, List<IssueLineRow> lines) {

        public Long getOrderId() {
            return orderId;
        }

        public String getNumber() {
            return number;
        }

        public List<IssueLineRow> getLines() {
            return lines;
        }

        /** Есть ли что выдавать: экран без позиций обязан это сказать. */
        public boolean hasStock() {
            return lines.stream().anyMatch(line -> !line.getStock().isEmpty());
        }
    }

    /**
     * Строка заказа на экране выдачи.
     *
     * @param bound   сколько номеров уже закреплено за строкой
     * @param room    сколько позиций ещё принимает строка
     * @param free    сколько свободных позиций СГП по изделию строки
     * @param stock   позиции СГП, предлагаемые в эту строку
     */
    public record IssueLineRow(
            Long itemId,
            Integer position,
            String classifierLabel,
            String quantityLabel,
            long bound,
            long free,
            long room,
            List<IssueStockRow> stock
    ) {

        public Long getItemId() {
            return itemId;
        }

        public Integer getPosition() {
            return position;
        }

        public String getClassifierLabel() {
            return classifierLabel;
        }

        public String getQuantityLabel() {
            return quantityLabel;
        }

        public long getBound() {
            return bound;
        }

        public long getFree() {
            return free;
        }

        public long getRoom() {
            return room;
        }

        /**
         * Подпись лимита строки: незааданное количество называется
         * неограниченным, иначе кладовщик увидел бы в колонке несусветное
         * число вместо смысла «сколько угодно».
         */
        public String getRoomLabel() {
            return room == Long.MAX_VALUE ? "без ограничения" : String.valueOf(room);
        }

        public List<IssueStockRow> getStock() {
            return stock;
        }
    }

    /**
     * Экран выдачи приборов под системы.
     *
     * @param systemLines подписи строк-систем заказа — экран обязан показать,
     *                    под что именно берут приборы
     * @param required    сколько систем заказано (−1 — количество не задано)
     * @param issued      сколько приборов под системы заказа уже выдано
     * @param room        сколько приборов ещё можно выдать
     * @param devices     свободные приборы склада ГП
     */
    public record SystemIssueView(
            Long orderId,
            String number,
            List<String> systemLines,
            long required,
            long issued,
            long room,
            List<IssueStockRow> devices
    ) {

        public Long getOrderId() {
            return orderId;
        }

        public String getNumber() {
            return number;
        }

        public List<String> getSystemLines() {
            return systemLines;
        }

        public long getIssued() {
            return issued;
        }

        public List<IssueStockRow> getDevices() {
            return devices;
        }

        /** Есть ли что выдавать: экран без приборов обязан это сказать. */
        public boolean hasDevices() {
            return !devices.isEmpty();
        }

        /** Заказанное количество систем: незаданное называется прямо. */
        public String getRequiredLabel() {
            return required < 0 ? "не задано" : String.valueOf(required);
        }

        /** Сколько приборов ещё принимает заказ. */
        public String getRoomLabel() {
            return room == Long.MAX_VALUE ? "без ограничения" : String.valueOf(room);
        }
    }

    /** Позиция СГП, предлагаемая в строку заказа. */
    public record IssueStockRow(
            Long stockItemId,
            Long serialId,
            String fullNumber,
            String typeLabel
    ) {

        public Long getStockItemId() {
            return stockItemId;
        }

        public Long getSerialId() {
            return serialId;
        }

        public String getFullNumber() {
            return fullNumber;
        }

        public String getTypeLabel() {
            return typeLabel;
        }
    }

    /** Иток выдачи: проведена или отклонена с перечнем причин. */
    public record IssueResult(boolean completed, String message) {

        public static IssueResult accepted(String message) {
            return new IssueResult(true, message);
        }

        public static IssueResult rejected(String message) {
            return new IssueResult(false, message);
        }
    }
}
