package ru.company.production.service;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.company.production.entity.AppUser;
import ru.company.production.entity.ProductSerial;
import ru.company.production.entity.ProductType;
import ru.company.production.entity.SgpStockItem;
import ru.company.production.entity.SgpStockStatus;
import ru.company.production.repository.CustomerOrderItemRepository;
import ru.company.production.repository.ProductSerialRepository;
import ru.company.production.repository.ProductionItemLinkRepository;
import ru.company.production.repository.SgpIssueDestinationView;
import ru.company.production.repository.SgpStockItemRepository;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Склад ГП: перемещение приборов с склада полуфабрикатов, реестр позиций,
 * числящихся на складе ГП, и откат выдачи.
 *
 * <p>Ячейки на склад ГП не перемещают: склад полуфабрикатов комплектует из них
 * прибор сам и уже готовый прибор сдаёт на склад готовой продукции.</p>
 *
 * <p>Позиция склада живёт в {@code sgp_stock_items} отдельно от
 * {@code UnitHandover}: передача жёстко привязана к заказу, а складу ГП нужно
 * хранить позицию, которая заказа ещё не имеет. Откат выдачи — снятие выдачи у
 * строки позиции, а не удаление строки: номер обязан остаться на полке.</p>
 */
@Service
public class SgpStockService {

    /** Подпись даты перемещения в реестре. */
    private static final DateTimeFormatter MOMENT =
            DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm");

    private final ProductSerialRepository serialRepository;
    private final CustomerOrderItemRepository orderItemRepository;
    private final SgpStockItemRepository sgpRepository;
    private final ProductionItemLinkRepository linkRepository;
    private final SerialMovementJournalService journal;

    public SgpStockService(ProductSerialRepository serialRepository,
                           CustomerOrderItemRepository orderItemRepository,
                           SgpStockItemRepository sgpRepository,
                           ProductionItemLinkRepository linkRepository,
                           SerialMovementJournalService journal) {
        this.serialRepository = serialRepository;
        this.orderItemRepository = orderItemRepository;
        this.sgpRepository = sgpRepository;
        this.linkRepository = linkRepository;
        this.journal = journal;
    }

    // ------------------------------------------------------------------
    // Перемещение с склада полуфабрикатов на склад ГП
    // ------------------------------------------------------------------

    /**
     * Позиции, готовые к перемещению на склад ГП: принятые свободные ячейки и
     * приборы, ещё не вошедшие в заказ и уже не лежащие на ГП.
     */
    @Transactional(readOnly = true)
    public List<SgpTransferRow> findTransferCandidates() {
        return serialRepository.findSgpTransferCandidates().stream()
                .map(SgpTransferRow::of)
                .sorted(Comparator.comparing(SgpTransferRow::fullNumber,
                        Comparator.nullsLast(String::compareTo)))
                .toList();
    }

    /**
     * Перемещает позиции на склад ГП: создаёт строку позиции и пишет событие
     * журнала {@code MOVED_TO_SGP}. Приёмка ОТК при этом не меняется — склад
     * перекладывает готовую единицу, а не принимает её заново.
     *
     * @return число реально перемещённых позиций; ноль означает, что выбранные
     *         позиции уже ушли в заказ или уже лежат на ГП
     */
    @Transactional
    public int transferToSgp(List<Long> serialIds, AppUser user) {
        if (serialIds == null || serialIds.isEmpty()) {
            throw new IllegalArgumentException("Не выбран ни один номер.");
        }

        Set<Long> allowed = findTransferCandidates().stream()
                .map(SgpTransferRow::serialId)
                .filter(java.util.Objects::nonNull)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        LocalDateTime at = LocalDateTime.now();
        int moved = 0;

        for (Long serialId : new LinkedHashSet<>(serialIds)) {

            if (serialId == null || !allowed.contains(serialId)) {
                continue;
            }
            if (sgpRepository.findFirstBySerialIdAndRemovedAtIsNull(serialId).isPresent()) {
                continue;
            }

            ProductSerial serial = serialRepository.findById(serialId)
                    .orElse(null);
            if (serial == null) {
                continue;
            }

            SgpStockItem item = new SgpStockItem();
            item.setSerialId(serial.getId());
            item.setFullNumber(serial.getFullNumber());
            item.setProductType(serial.getProductType());
            item.setClassifier(serial.getProductClassifier());
            item.setStatus(SgpStockStatus.ON_STOCK);
            item.setArrivedAt(at);
            item.setArrivedBy(user);
            sgpRepository.save(item);

            journal.recordMovedToSgp(List.of(serial), user, at);
            moved++;
        }

        return moved;
    }

    // ------------------------------------------------------------------
    // Реестр позиций, числящихся на складе ГП
    // ------------------------------------------------------------------

    /** Позиции склада ГП; {@code status == null} — все числящиеся на складе. */
    @Transactional(readOnly = true)
    public List<SgpStockRow> findStockRows(SgpStockStatus status) {

        List<SgpStockItemRepository.SgpStockRowProjection> loaded =
                new ArrayList<>(sgpRepository.findStockRows().stream()
                        .filter(row -> row.getArrivedAt() != null)
                        .toList());
        loaded.sort(Comparator.comparing(
                SgpStockItemRepository.SgpStockRowProjection::getArrivedAt).reversed());

        Set<Long> orderItemIds = loaded.stream()
                .map(SgpStockItemRepository.SgpStockRowProjection::getOrderItemId)
                .filter(java.util.Objects::nonNull)
                .collect(Collectors.toSet());
        Map<Long, SgpIssueDestinationView> destinations = orderItemIds.isEmpty()
                ? Map.of()
                : orderItemRepository.findIssueDestinations(new ArrayList<>(orderItemIds))
                        .stream()
                        .filter(view -> view.getItemId() != null)
                        .collect(Collectors.toMap(SgpIssueDestinationView::getItemId,
                                view -> view, (a, b) -> a));

        Set<Long> assembled = boundToSystem(loaded.stream()
                .map(SgpStockItemRepository.SgpStockRowProjection::getSerialId)
                .filter(java.util.Objects::nonNull)
                .toList());

        return loaded.stream()
                .filter(row -> status == null || row.getStatus() == status)
                .map(row -> {
                    SgpIssueDestinationView destination = row.getOrderItemId() == null
                            ? null : destinations.get(row.getOrderItemId());

                    return new SgpStockRow(
                            row.getId(),
                            row.getSerialId(),
                            row.getFullNumber(),
                            row.getProductType(),
                            row.getClassifierCode(),
                            row.getClassifierName(),
                            row.getStatus(),
                            row.getArrivedAt(),
                            row.getArrivedByName(),
                            row.getOrderItemId(),
                            destination == null ? null : destination.getOrderNumber(),
                            destination == null ? null : destination.getItemPosition(),
                            row.getSystemSerialId(),
                            assembled.contains(row.getSerialId()));
                })
                .toList();
    }

    /**
     * Снимает выдачу позиции: она возвращается на склад ГП и снова доступна
     * для выдачи.
     *
     * Отказ один: цех настройки уже подтвердил изделие. Пока прибор привязан к
     * системе, позиция входит в собранное изделие, и снимать её обязан цех
     * своей отвязкой — иначе склад вырвал бы номер из состава.
     */
    @Transactional
    public CancelResult cancelIssue(Long stockItemId, AppUser user) {

        SgpStockItem item = sgpRepository.findByIdAndRemovedAtIsNull(stockItemId)
                .orElse(null);
        if (item == null) {
            return CancelResult.rejected(
                    "Позиция склада ГП не найдена: её уже сняли со склада.");
        }
        if (item.getStatus() == SgpStockStatus.ON_STOCK) {
            return CancelResult.rejected(
                    "Позиция «" + text(item.getFullNumber()) + "» не выдавалась: "
                            + "отменять нечего.");
        }

        ProductSerial serial = serialRepository.findById(item.getSerialId())
                .orElseThrow(() -> new IllegalStateException(
                        "Серийный номер позиции «" + text(item.getFullNumber())
                                + "» не найден: позицию проверяет администратор."));

        if (!boundToSystem(item.getSerialId()).isEmpty()) {
            return CancelResult.rejected(
                    "Цех настройки уже подтвердил изделие «" + text(item.getFullNumber())
                            + "»: выдачу отменяет цех настройки своей отвязкой.");
        }

        Long orderItemId = item.getOrderItemId();
        String orderNumber = null;
        if (orderItemId != null) {
            orderNumber = orderItemRepository.findIssueDestinations(List.of(orderItemId))
                    .stream()
                    .filter(view -> orderItemId.equals(view.getItemId()))
                    .findFirst()
                    .map(SgpIssueDestinationView::getOrderNumber)
                    .orElse(null);
            serial.setCustomerOrderItem(null);
        }

        item.setStatus(SgpStockStatus.ON_STOCK);
        item.setOrderItemId(null);
        item.setSystemSerialId(null);
        sgpRepository.save(item);

        journal.recordSgpIssueCancelled(List.of(serial), user, LocalDateTime.now());

        return CancelResult.accepted(orderNumber == null
                ? "Выдача позиции «" + text(item.getFullNumber())
                        + "» снята: она снова на складе ГП."
                : "Выдача позиции «" + text(item.getFullNumber()) + "» из заказа «"
                        + orderNumber + "» снята: она снова на складе ГП.");
    }

    // ------------------------------------------------------------------
    // Получение прибора под систему (цех настройки берёт прибор со склада ГП)
    // ------------------------------------------------------------------

    /**
     * Получение прибора складом ГП под конкретную систему: позиция помечается
     * выданной в систему и связывается с ней.
     *
     * Вызывается из привязки цеха настройки: номер система получает именно там,
     * поэтому и выдача под систему подтверждается тем же действием. Повтор
     * привязки того же прибора к той же системе ничего не меняет.
     */
    @Transactional
    public void confirmDeviceIntoSystem(Long deviceSerialId, Long systemSerialId) {

        SgpStockItem item = sgpRepository.findFirstBySerialIdAndRemovedAtIsNull(deviceSerialId)
                .orElseThrow(() -> new IllegalStateException(
                        "Прибор не получен со склада ГП: запросите выдачу прибора на складе ГП."));

        if (item.getStatus() == SgpStockStatus.ISSUED_TO_SYSTEM
                && systemSerialId.equals(item.getSystemSerialId())) {
            return;
        }
        if (item.getStatus() != SgpStockStatus.ON_STOCK
                && item.getStatus() != SgpStockStatus.IN_ORDER) {
            throw new IllegalStateException(
                    "Прибор «" + text(item.getFullNumber()) + "» уже выдан под другую систему.");
        }

        item.setStatus(SgpStockStatus.ISSUED_TO_SYSTEM);
        item.setSystemSerialId(systemSerialId);
        sgpRepository.save(item);

        if (item.getSerialId() != null) {
            serialRepository.findById(item.getSerialId()).ifPresent(serial ->
                    journal.recordIssuedToSystem(List.of(serial), null, LocalDateTime.now()));
        }
    }

    /**
     * Правило выдачи: прибор обязан быть выдан со склада ГП.
     *
     * Проверяется только вводимый прибор, а не весь состав системы: иначе
     * правило сломало бы изделия, собранные до его появления. Проведение
     * операции блокируется транзитивно — оно требует полного состава.
     */
    @Transactional(readOnly = true)
    public void requireDeviceIssuedFromSgp(ProductSerial device) {

        SgpStockItem item = sgpRepository
                .findFirstBySerialIdAndRemovedAtIsNull(device.getId())
                .orElseThrow(() -> new IllegalStateException(
                        "Прибор «" + text(device.getFullNumber())
                                + "» не числится на складе ГП: запросите его перемещение."));

        if (item.getStatus() != SgpStockStatus.ISSUED_TO_SYSTEM) {
            throw new IllegalStateException(
                    "Прибор «" + text(device.getFullNumber())
                            + "» не выдан со склада ГП под систему: выдачу выполняет склад ГП.");
        }
    }

    /** Сводка реестра для шапки раздела. */
    public StockSummary summarize(List<SgpStockRow> rows) {

        int free = 0;
        int issued = 0;
        int inOrder = 0;

        for (SgpStockRow row : rows) {
            if (row.status() == SgpStockStatus.ON_STOCK) {
                free++;
            } else if (row.status() == SgpStockStatus.ISSUED_TO_SYSTEM) {
                issued++;
            } else {
                inOrder++;
            }
        }

        return new StockSummary(rows.size(), free, issued, inOrder);
    }

    // ------------------------------------------------------------------
    // Служебное
    // ------------------------------------------------------------------

    /**
     * Номера, которые цех настройки уже привязал к системе.
     *
     * Учитывается роль «ребёнок»: принятый прибор сам является родителем своих
     * ячеек (V91), поэтому по связи «родитель» он ложно попал бы в привязанные.
     */
    private Set<Long> boundToSystem(List<Long> serialIds) {
        if (serialIds.isEmpty()) {
            return Set.of();
        }
        return new HashSet<>(linkRepository.findChildIdsBoundToSystem(serialIds));
    }

    private Set<Long> boundToSystem(Long serialId) {
        return serialId == null ? Set.of() : boundToSystem(List.of(serialId));
    }

    private static String text(String value) {
        return value == null ? "" : value;
    }

    /** Строка перечня «Перемещение на СГП». */
    public record SgpTransferRow(
            Long serialId,
            String fullNumber,
            ProductType productType,
            Long classifierId,
            String classifierName
    ) {

        static SgpTransferRow of(ProductSerialRepository.SgpTransferProjection row) {
            return new SgpTransferRow(
                    row.getId(),
                    composeFullNumber(row),
                    row.getProductType(),
                    row.getClassifierId(),
                    row.getClassifierName()
            );
        }

        /** Тот же номер, что у изделия: код классификатора + пятизначная серия. */
        private static String composeFullNumber(
                ProductSerialRepository.SgpTransferProjection row) {

            Integer code = row.getClassifierCode();
            Integer serial = row.getSerial();

            return (code == null ? "" : code)
                    + (serial == null ? "" : String.format("%05d", serial));
        }

        /** Вид позиции: прибор или ячейка. */
        public String typeLabel() {
            return productType == null ? "" : productType.getDisplayName();
        }

        /** Изделие позиции: код классификатора и наименование. */
        public String productLabel() {
            return text(classifierName);
        }
    }

    /** Строка реестра «Позиции на складе». */
    public record SgpStockRow(
            Long itemId,
            Long serialId,
            String fullNumber,
            ProductType productType,
            Integer classifierCode,
            String classifierName,
            SgpStockStatus status,
            LocalDateTime arrivedAt,
            String arrivedByName,
            Long orderItemId,
            String orderNumber,
            Integer orderItemPosition,
            Long systemSerialId,
            boolean assembled
    ) {

        /** Вид позиции: прибор или ячейка. */
        public String typeLabel() {
            return productType == null ? "" : productType.getDisplayName();
        }

        /** Изделие позиции: код классификатора и наименование. */
        public String productLabel() {
            String code = classifierCode == null ? "" : classifierCode + " — ";

            return code + text(classifierName);
        }

        /** Подпись состояния. */
        public String statusLabel() {
            return status == null ? "" : status.getTitle();
        }

        /**
         * Плашка состояния: свободная позиция зелёная, выданная — серая,
         * как в реестре наличия склада.
         */
        public String statusBadgeClass() {
            return status == SgpStockStatus.ON_STOCK ? "accepted" : "handed";
        }

        /** Назначение выдачи: заказ-наряд и строка либо система. */
        public String destinationLabel() {

            if (orderItemId != null && orderNumber != null) {
                return orderItemPosition == null
                        ? orderNumber
                        : orderNumber + " · строка " + orderItemPosition;
            }
            if (orderItemId != null) {
                return "заказ · строка " + orderItemPosition;
            }
            if (systemSerialId != null) {
                return "под систему";
            }

            return "—";
        }

        /** Дата и время перемещения на склад ГП. */
        public String arrivedLabel() {
            return arrivedAt == null ? "—" : MOMENT.format(arrivedAt);
        }

        /** Кто переместил позицию. */
        public String arrivedByLabel() {
            return arrivedByName == null || arrivedByName.isBlank() ? "—" : arrivedByName;
        }

        /**
         * Выдачу снимает кладовщик: только у выданной позиции, пока цех
         * настройки не подтвердил номер.
         */
        public boolean cancellable() {
            return status != SgpStockStatus.ON_STOCK && !assembled;
        }
    }

    /** Сводка реестра склада ГП. */
    public record StockSummary(int total, int free, int issued, int inOrder) {
    }

    /** Итог отмены выдачи: проведена или отклонена с причиной. */
    public record CancelResult(boolean completed, String message) {

        public static CancelResult accepted(String message) {
            return new CancelResult(true, message);
        }

        public static CancelResult rejected(String message) {
            return new CancelResult(false, message);
        }
    }
}
