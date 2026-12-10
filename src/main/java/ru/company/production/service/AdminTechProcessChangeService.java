package ru.company.production.service;

import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.company.production.dto.GroupZnpKindProposal;
import ru.company.production.dto.RouteOperationBrief;
import ru.company.production.dto.RouteOperationChange;
import ru.company.production.dto.RouteOperationState;
import ru.company.production.dto.TechProcessChangePreview;
import ru.company.production.entity.KittingType;
import ru.company.production.entity.Operation;
import ru.company.production.entity.OrderScheduleRow;
import ru.company.production.entity.ProductionItemStatus;
import ru.company.production.entity.ProductionOrder;
import ru.company.production.entity.ProductionOrderStatus;
import ru.company.production.entity.TechProcess;
import ru.company.production.entity.TechProcessOperation;
import ru.company.production.entity.ZnpKind;
import ru.company.production.repository.ClassifierRouteOptionView;
import ru.company.production.repository.OrderScheduleRowRepository;
import ru.company.production.repository.ProductionOrderListItemView;
import ru.company.production.repository.ProductionOrderRepository;
import ru.company.production.repository.TechProcessOperationRepository;
import ru.company.production.repository.TechProcessRepository;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Смена техпроцесса группового заказа на производство.
 *
 * Диспетчер заводит групповой ЗНП маршрутом (V40) и берёт заказ в
 * работу — с этого момента маршрут превращается в план операций
 * (V56), а цех начинает закрывать работы. Если маршрут назначен
 * неверно, правка карточки заказа уже не помогает: план по старому
 * маршруту построен, и заказ продолжал бы идти чужими работами.
 * Раздел меняет маршрут работающего заказа так, чтобы факт выполненного
 * не пострадал.
 *
 * ПРАВИЛА.
 *
 *   • Проведённые строки плана не снимаются и не двигаются:
 *     completedAt — единственный факт, что экземпляр операцию закрыл
 *     (тот же принцип, что у снятия заказа с работы). Операция с
 *     проведёнными строками остаётся в предпросмотре как оставленная.
 *   • Комплектование по сборке остаётся по отметке администратора.
 *     Пока по нему есть проведённые работы, отметка обязательна:
 *     без неё заказ потерял бы работу, которую склад уже закрыл, а
 *     следующий шаг маршрута повис бы незакрытым.
 *   • Непроведённые строки снимаются, и план достраивается по новому
 *     маршруту тем же расчётом, что и при взятии в работу, — с учётом
 *     окончания сохранённых операций, чтобы работы не встали раньше
 *     уже запланированного комплектования.
 *
 * Раздел двухшаговый, как очистка данных: предпросмотр показывает
 * судьбу каждой операции, выполнить можно только показанное.
 */
@Service
@RequiredArgsConstructor
public class AdminTechProcessChangeService {

    /** Сколько заказов показывает поиск: раздел служебный, листать его незачем. */
    private static final int LIST_LIMIT = 50;

    /**
     * Типы операций, которыми заказ укомплектовывают.
     *
     * Те же коды, по которым комплектование опознают форма заказа и
     * разделы склада (см. ProductionOrderService#isKittingCellOrSubassembly):
     * признак обязан совпадать, иначе предпросмотр оставил бы на плане
     * операцию, которую склад своим комплектованием не считает.
     */
    private static final Set<String> KITTING_TYPE_CODES = Set.of(
            "KITTING_CELL",
            "KITTING_SUBASSEMBLY"
    );

    private final ProductionOrderRepository productionOrderRepository;
    private final ProductionOrderService productionOrderService;
    private final TechProcessRepository techProcessRepository;
    private final TechProcessOperationRepository techProcessOperationRepository;
    private final OrderScheduleRowRepository orderScheduleRowRepository;
    private final OrderSchedulingService orderSchedulingService;

    /**
     * Групповые и ремонтные заказы для поиска раздела.
     *
     * Отдаётся проекция списка диспетчера: раздел меняет те же заказы,
     * что ведёт «Групповые ЗНП», и второй набор колонок означал бы два
     * описания одного заказа. Термин ищется по номеру, изделию и коду
     * маршрута — по тому, чем заказ помнят.
     */
    @Transactional(readOnly = true)
    public List<ProductionOrderListItemView> findOrders(String term) {

        List<ProductionOrderListItemView> rows =
                productionOrderRepository.findListItemsByKinds(
                        ProductionItemStatus.DONE,
                        ZnpKind.groupKinds()
                );

        String needle = term == null ? "" : term.trim().toLowerCase(Locale.ROOT);

        if (needle.isEmpty()) {
            return rows.size() <= LIST_LIMIT
                    ? rows
                    : new ArrayList<>(rows.subList(0, LIST_LIMIT));
        }

        List<ProductionOrderListItemView> found = new ArrayList<>();

        for (ProductionOrderListItemView row : rows) {

            if (contains(row.getNumber(), needle)
                    || contains(row.getClassifierLabel(), needle)
                    || contains(row.getTechProcessDisplay(), needle)) {

                found.add(row);

                if (found.size() >= LIST_LIMIT) {
                    break;
                }
            }
        }

        return found;
    }

    /**
     * Заказ для карточки страницы выбора маршрута.
     *
     * Отдаётся заголовок со связями (номер, вид, изделие, количество,
     * маршрут, статус): раздел показывает тот же набор, что карточка
     * заказа, и собирать его второй раз отдельной проекцией незачем.
     */
    @Transactional(readOnly = true)
    public ProductionOrder findOrder(Long orderId) {
        return requireGroupOrder(orderId);
    }

    /**
     * Маршруты, которые можно поставить заказу: активные маршруты его
     * изделия, базовый первым.
     *
     * Выбор ограничен изделием намеренно: требования к маршруту заказа
     * проверяет сервис (ProductionOrderService#requireRouteForOrder), и
     * показывать то, что эта проверка отвергнет, значило бы предлагать
     * администратору заведомо невозможный выбор.
     */
    @Transactional(readOnly = true)
    public List<ClassifierRouteOptionView> findRouteOptions(Long orderId) {

        ProductionOrder order = requireGroupOrder(orderId);

        Long classifierId = order.getProductClassifier() == null
                ? null
                : order.getProductClassifier().getId();

        return classifierId == null
                ? List.of()
                : techProcessRepository.findRoutesForClassifier(classifierId);
    }

    /**
     * Операции текущего маршрута заказа с тем, что по ним уже сделано.
     *
     * Показаны на шаге выбора, а не только в предпросмотре: менять
     * маршрут, не видя, какие работы заказ уже прошёл, — значит выбирать
     * вслепую. Операции берутся из маршрута заказа, а их состояние — из
     * плана, то есть показываются работы так, как их видит цех.
     */
    @Transactional(readOnly = true)
    public List<RouteOperationBrief> currentOperations(Long orderId) {

        ProductionOrder order = requireGroupOrder(orderId);

        if (order.getTechProcess() == null) {
            return List.of();
        }

        Map<Long, long[]> stats = planStats(order.getId());
        List<RouteOperationBrief> rows = new ArrayList<>();

        for (TechProcessOperation node
                : techProcessOperationRepository.findAllOrderedForProcess(
                        order.getTechProcess().getId())) {

            long[] stat = statOf(stats, operationId(node));

            rows.add(new RouteOperationBrief(
                    operationName(node),
                    operationType(node),
                    unitName(node),
                    stat[0],
                    stat[1],
                    isKitting(node)
            ));
        }

        return rows;
    }

    /**
     * Предпросмотр смены маршрута: что станет с каждой операцией заказа.
     *
     * Проверка маршрута идёт та же, что при создании и правке заказа, и
     * ошибки она поднимает исключением: причина относится к выбранной
     * паре «заказ — маршрут», и показывать её надо на странице выбора,
     * а не в таблице судеб. Запреты же самого заказа (закрыт, снято
     * проведённое комплектование) возвращаются текстом в предпросмотре —
     * они объяснимы только на фоне перечня операций.
     */
    @Transactional(readOnly = true)
    public TechProcessChangePreview preview(
            Long orderId,
            Long techProcessId,
            boolean keepKitting
    ) {

        ProductionOrder order = requireGroupOrder(orderId);

        TechProcess process = productionOrderService
                .requireRouteForOrder(order, techProcessId);

        Long currentId = order.getTechProcess() == null
                ? null
                : order.getTechProcess().getId();

        if (Objects.equals(currentId, process.getId())) {
            throw new IllegalArgumentException(
                    "Техпроцесс «" + process.getCode() + "» уже назначен заказу «"
                            + order.getNumber() + "» — выберите другой маршрут"
            );
        }

        List<TechProcessOperation> currentRoute = currentId == null
                ? List.of()
                : techProcessOperationRepository.findAllOrderedForProcess(currentId);

        List<TechProcessOperation> newRoute = techProcessOperationRepository
                .findAllOrderedForProcess(process.getId());

        Map<Long, long[]> stats = planStats(order.getId());

        Set<Long> currentIds = operationIds(currentRoute);
        Set<Long> newIds = operationIds(newRoute);
        Set<Long> currentKitting = kittingOperationIds(currentRoute);

        long kittingDone = sumOf(stats, currentKitting, 1);
        long planRows = sumAll(stats);

        List<RouteOperationChange> operations = new ArrayList<>();

        for (TechProcessOperation node : currentRoute) {
            operations.add(changeOf(
                    node,
                    stats,
                    true,
                    newIds.contains(operationId(node)),
                    keepKitting && currentKitting.contains(operationId(node))
            ));
        }

        for (TechProcessOperation node : newRoute) {

            if (currentIds.contains(operationId(node))) {
                continue;
            }

            operations.add(newRouteChange(
                    node,
                    keepKitting && !currentKitting.isEmpty()
                            && isKitting(node)
            ));
        }

        String blockReason = blockReasonOf(order, kittingDone, keepKitting,
                kittingLabel(currentKitting, currentRoute));

        return new TechProcessChangePreview(
                order.getId(),
                order.getNumber(),
                order.getZnpKindDisplayName(),
                order.getClassifierLabel(),
                order.getFormattedQuantity(),
                order.getStatusDisplayName(),
                order.getStatusBadgeClass(),
                currentId,
                order.getTechProcessCode(),
                process.getId(),
                process.getCode(),
                keepKitting,
                !currentKitting.isEmpty(),
                kittingLabel(currentKitting, currentRoute),
                planRows > 0,
                operations,
                warningsOf(operations, keepKitting, planRows > 0,
                        currentKitting.isEmpty()),
                blockReason
        );
    }

    /**
     * Смена маршрута заказа.
     *
     * Выполняется ровно то, что показал предпросмотр: тот же разбор
     * операций даёт списки сохраняемых и пропускаемых операций, поэтому
     * администратор не может получить план, которого не видел.
     *
     * @return подпись выполненного для страницы поиска
     */
    @Transactional
    public String apply(
            Long orderId,
            Long techProcessId,
            boolean keepKitting
    ) {

        TechProcessChangePreview preview = preview(
                orderId,
                techProcessId,
                keepKitting
        );

        if (!preview.isApplicable()) {
            throw new IllegalStateException(preview.blockReason());
        }

        ProductionOrder order = requireGroupOrder(orderId);

        /*
         * Узлы прежнего маршрута читаются ДО смены: по ним определяют,
         * какое комплектование остаётся. После order.setTechProcess(...)
         * прежний маршрут заказа уже не вернуть.
         */
        Long currentId = order.getTechProcess() == null
                ? null
                : order.getTechProcess().getId();

        List<TechProcessOperation> currentRoute = currentId == null
                ? List.of()
                : techProcessOperationRepository.findAllOrderedForProcess(currentId);

        TechProcess process = productionOrderService
                .requireRouteForOrder(order, techProcessId);

        Set<Long> preserved = keepKitting
                ? kittingOperationIds(currentRoute)
                : Set.of();

        /*
         * Комплектование нового маршрута не планируют: заказ уже
         * укомплектован оставленной операцией, и вторая комплектовочная
         * работа дала бы заказу два начала.
         */
        Set<Long> skipped = preserved.isEmpty()
                ? Set.of()
                : kittingOperationIds(
                        techProcessOperationRepository
                                .findAllOrderedForProcess(process.getId()));

        order.setTechProcess(process);

        /*
         * Тип комплектования задаёт первая операция маршрута, поэтому он
         * меняется вместе с маршрутом — кроме случая, когда комплектование
         * оставлено: тогда заказ комплектуют прежней операцией, и тип
         * обязан остаться прежним, иначе склад стал бы искать не те позиции.
         */
        if (!keepKitting) {
            order.setKittingType(resolveKittingType(process, order));
        }

        ProductionOrder saved = productionOrderRepository.save(order);

        int created = preview.planExists()
                ? orderSchedulingService.rebuildProductionOrderPlan(
                        saved, preserved, skipped)
                : 0;

        StringBuilder result = new StringBuilder("Заказ «")
                .append(saved.getNumber())
                .append("» переведён на техпроцесс «")
                .append(process.getCode())
                .append("»");

        if (preview.planExists()) {
            result.append(created > 0
                    ? ", план перестроен: заведено " + created + " стр."
                    : ", план перестроен: новых строк не потребовалось");
        } else {
            result.append(", план ещё не заводился — операции рассчитаются "
                    + "при взятии в работу");
        }

        if (keepKitting && !preserved.isEmpty()) {
            result.append("; комплектование сохранено");
        }

        return result.toString();
    }

    /* ================================================================
     * Разбор операций
     * ================================================================ */

    /*
     * Судьба операции текущего маршрута.
     *
     * Порядок проверок — от необратимого к обратимому: проведённую работу
     * снять нельзя, поэтому KEPT_DONE стоит первым и перекрывает и
     * «перепланируется», и «снимется». Оставленное комплектование — второй
     * по силе случай: строки живые, но их решено не трогать.
     */
    private static RouteOperationChange changeOf(
            TechProcessOperation node,
            Map<Long, long[]> stats,
            boolean inCurrentRoute,
            boolean inNewRoute,
            boolean keepKitting
    ) {
        Long operationId = operationId(node);

        long rows = statOf(stats, operationId)[0];
        long done = statOf(stats, operationId)[1];

        RouteOperationState state;

        if (done > 0) {
            state = RouteOperationState.KEPT_DONE;
        } else if (keepKitting) {
            state = RouteOperationState.KEPT_KITTING;
        } else if (inNewRoute && rows > 0) {
            state = RouteOperationState.REPLANNED;
        } else if (rows > 0) {
            state = RouteOperationState.REMOVED;
        } else if (inNewRoute) {
            state = RouteOperationState.CARRIED;
        } else {
            state = RouteOperationState.DROPPED;
        }

        return new RouteOperationChange(
                operationId,
                operationName(node),
                operationType(node),
                unitName(node),
                inCurrentRoute,
                inNewRoute,
                rows,
                done,
                state
        );
    }

    /* Судьба операции, которой в прежнем маршруте не было. */
    private static RouteOperationChange newRouteChange(
            TechProcessOperation node,
            boolean skippedKitting
    ) {
        return new RouteOperationChange(
                operationId(node),
                operationName(node),
                operationType(node),
                unitName(node),
                false,
                true,
                0L,
                0L,
                skippedKitting
                        ? RouteOperationState.SKIPPED_KITTING
                        : RouteOperationState.ADDED
        );
    }

    /*
     * Строки плана по операциям заказа: «идентификатор операции →
     * {всего строк, проведено строк}».
     */
    private Map<Long, long[]> planStats(Long orderId) {

        Map<Long, long[]> stats = new LinkedHashMap<>();

        for (OrderScheduleRowRepository.PlanOperationStatView row
                : orderScheduleRowRepository
                        .findPlanStatsOfProductionOrder(orderId)) {

            if (row.getOperationId() == null) {
                continue;
            }

            stats.put(row.getOperationId(), new long[]{
                    row.getRowCount() == null ? 0L : row.getRowCount(),
                    row.getDoneCount() == null ? 0L : row.getDoneCount()
            });
        }

        return stats;
    }

    private static long[] statOf(Map<Long, long[]> stats, Long operationId) {
        long[] stat = stats.get(operationId);

        return stat == null ? new long[]{0L, 0L} : stat;
    }

    private static long sumOf(Map<Long, long[]> stats, Set<Long> operationIds,
                              int index) {

        long total = 0L;

        for (Long operationId : operationIds) {
            total += statOf(stats, operationId)[index];
        }

        return total;
    }

    private static long sumAll(Map<Long, long[]> stats) {

        long total = 0L;

        for (long[] stat : stats.values()) {
            total += stat[0];
        }

        return total;
    }

    private static Set<Long> operationIds(List<TechProcessOperation> route) {

        Set<Long> ids = new LinkedHashSet<>();

        for (TechProcessOperation node : route) {
            Long id = operationId(node);

            if (id != null) {
                ids.add(id);
            }
        }

        return ids;
    }

    /* Операции маршрута, которыми заказ укомплектовывают. */
    private static Set<Long> kittingOperationIds(
            List<TechProcessOperation> route) {

        Set<Long> ids = new LinkedHashSet<>();

        for (TechProcessOperation node : route) {

            if (!isKitting(node)) {
                continue;
            }

            Long id = operationId(node);

            if (id != null) {
                ids.add(id);
            }
        }

        return ids;
    }

    private static boolean isKitting(TechProcessOperation node) {
        String code = operationType(node);

        return code != null && KITTING_TYPE_CODES.contains(code.trim().toUpperCase());
    }

    /* Подпись оставляемого комплектования для предупреждений. */
    private static String kittingLabel(Set<Long> kittingIds,
                                       List<TechProcessOperation> route) {

        for (TechProcessOperation node : route) {

            if (kittingIds.contains(operationId(node))) {
                return operationName(node);
            }
        }

        return null;
    }

    /* ================================================================
     * Запреты и предупреждения
     * ================================================================ */

    private static String blockReasonOf(
            ProductionOrder order,
            long kittingDone,
            boolean keepKitting,
            String kittingName
    ) {

        ProductionOrderStatus status = order.getStatus();

        if (status == ProductionOrderStatus.DONE
                || status == ProductionOrderStatus.CANCELLED) {

            return "Заказ «" + order.getNumber() + "» закрыт со статусом «"
                    + order.getStatusDisplayName() + "» — смена техпроцесса "
                    + "доступна заказу, который ещё ведут";
        }

        if (kittingDone > 0 && !keepKitting) {
            return "По комплектованию"
                    + (kittingName == null ? "" : " «" + kittingName + "»")
                    + " проведено " + kittingDone
                    + " работ — смена маршрута без отметки «Оставить "
                    + "комплектование по сборке» сняла бы уже закрытую "
                    + "складом работу. Отметьте её, чтобы сохранить "
                    + "комплектование";
        }

        return null;
    }

    private static List<String> warningsOf(
            List<RouteOperationChange> operations,
            boolean keepKitting,
            boolean planExists,
            boolean noKittingInCurrentRoute
    ) {

        List<String> warnings = new ArrayList<>();

        if (!planExists) {
            warnings.add("План по заказу ещё не заведён: меняется только "
                    + "маршрут заказа, операции рассчитаются при взятии "
                    + "его в работу.");
        }

        long done = operations.stream()
                .mapToLong(RouteOperationChange::doneRows)
                .sum();

        if (done > 0) {
            warnings.add("Проведённых строк — " + done
                    + ". Они останутся на плане без изменений: снять "
                    + "такую работу можно только возвратом с контроля.");
        }

        long removed = operations.stream()
                .filter(operation -> operation.state() == RouteOperationState.REMOVED)
                .mapToLong(RouteOperationChange::plannedRows)
                .sum();

        if (removed > 0) {
            warnings.add("С плана снимется " + removed
                    + " непроведённых строк — цех перестанет видеть эти "
                    + "работы в распределении и в «Мои операции».");
        }

        long added = operations.stream()
                .filter(operation -> operation.state() == RouteOperationState.ADDED)
                .count();

        if (added > 0) {
            warnings.add("Добавится " + added
                    + " операций нового маршрута — их даты рассчитает "
                    + "планировщик по текущей загрузке подразделений.");
        }

        if (keepKitting && !noKittingInCurrentRoute) {
            warnings.add("Комплектование остаётся: его строки сохранят "
                    + "плановые даты и исполнителей, а комплектование "
                    + "нового маршрута планироваться не будет.");
        }

        return warnings;
    }

    /* ================================================================
     * Служебное
     * ================================================================ */

    /*
     * Заказ, которому меняют маршрут.
     *
     * Требование вида держится здесь, а не в меню раздела: выпуск и
     * заказ на комплектование ведут работами выпуска, и маршрута у них
     * нет — предложение поменять им «техпроцесс» было бы предложением
     * поменять то, чего в заказе нет.
     */
    private ProductionOrder requireGroupOrder(Long orderId) {

        ProductionOrder order = productionOrderRepository
                .findDetailedById(orderId)
                .orElseThrow(() -> new EntityNotFoundException(
                        "Заказ на производство не найден: " + orderId
                ));

        if (!order.isActive()) {
            throw new IllegalStateException(
                    "Заказ «" + order.getNumber() + "» снят с работы — "
                            + "сменить техпроцесс нельзя"
            );
        }

        if (order.getZnpKind() == null
                || !order.getZnpKind().requiresTechProcess()) {

            throw new IllegalStateException(
                    "Заказ «" + order.getNumber() + "» ведётся работами "
                            + "выпуска, а не собственным техпроцессом, — "
                            + "маршрут меняют только групповым и ремонтным "
                            + "заказам"
            );
        }

        return order;
    }

    /*
     * Тип комплектования по новому маршруту.
     *
     * Правила те же, что при создании заказа: тип задаёт первая операция
     * маршрута, и применим он только заказу на ячейки. Если маршрут
     * комплекса не задаёт, остаётся прежний тип — выдумывать его сервис
     * не вправе.
     */
    private KittingType resolveKittingType(TechProcess process,
                                           ProductionOrder order) {

        ZnpKind kind = order.getZnpKind();

        if (kind == null || !kind.isKittingTypeApplicable()) {
            return order.getKittingType();
        }

        GroupZnpKindProposal proposal = productionOrderService
                .resolveKindByTechProcess(process.getId());

        return proposal.isApplicable()
                ? proposal.kittingType()
                : order.getKittingType();
    }

    private static Long operationId(TechProcessOperation node) {
        return node.getOperation() == null ? null : node.getOperation().getId();
    }

    private static String operationName(TechProcessOperation node) {
        Operation operation = node.getOperation();

        if (operation == null || operation.getOperationName() == null
                || operation.getOperationName().getName() == null) {
            return "Без названия";
        }

        return operation.getOperationName().getName();
    }

    private static String operationType(TechProcessOperation node) {
        Operation operation = node.getOperation();

        if (operation == null || operation.getOperationType() == null) {
            return null;
        }

        return operation.getOperationType().getCode();
    }

    private static String unitName(TechProcessOperation node) {
        Operation operation = node.getOperation();

        if (operation == null || operation.getOrganizationUnit() == null) {
            return null;
        }

        return operation.getOrganizationUnit().getName();
    }

    private static boolean contains(String value, String needle) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(needle);
    }
}
