package ru.company.production.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.ModelAndView;
import ru.company.production.entity.ProductType;
import ru.company.production.entity.ProductionOrderStatus;
import ru.company.production.repository.CustomerOrderDateFormatter;
import ru.company.production.repository.ProductionOrderListItemView;
import ru.company.production.service.ProductionOrderListEnrichmentService;

import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Дозаполняет список заказов на производство серийниками и фильтрами.
 *
 * Работает ПОСЛЕ контроллера (postHandle), поэтому контроллер «Заказов
 * на производство» остаётся нетронутым: он кладёт в модель строки через
 * productionOrderRepository.findListItemsByKinds(...), а здесь они
 * читаются из модели, фильтруются и заменяются отфильтрованным списком.
 * Тот же вызов отдаёт колонку «Серийник(и)» и выпуски для селекта
 * фильтра.
 *
 * Почему интерцептор, а не правка контроллера: DispatcherController
 * обслуживает весь отдел диспетчера, и любая его правка обязывает
 * перезаписывать файл целиком с риском молча потерять чужой рабочий код.
 * Задача списка при этом полностью изолирована — ей нужны только
 * атрибуты модели, которые контроллер уже положил.
 *
 * Обработка ничего не делает, если ожидаемого атрибута в модели нет:
 * страница могла вернуться и без строк (например, это редирект после
 * сохранения), и вмешиваться тогда не во что.
 */
@Component
@RequiredArgsConstructor
public class ProductionOrderListInterceptor implements HandlerInterceptor {

    /* Атрибуты, которыми список и шаблон уже договорились. */
    private static final String ROWS = "productionOrders";
    private static final String SERIALS = "orderSerials";
    private static final String RELEASES = "rootOrders";

    /*
     * Узлы дерева для клиентской разметки. Атрибут отдаётся списком
     * Map, а не проекцией: Jackson сериализует прокси Spring Data не
     * гарантированно, а обычный Map из скаляров превращается в JSON
     * всегда одинаково.
     */
    private static final String TREE = "znpTree";

    private final ProductionOrderListEnrichmentService enrichmentService;

    @Override
    public void postHandle(
            @NonNull HttpServletRequest request,
            @NonNull HttpServletResponse response,
            @NonNull Object handler,
            ModelAndView modelAndView
    ) {

        if (modelAndView == null) {
            return;
        }

        Map<String, Object> model = modelAndView.getModel();

        if (!(model.get(ROWS) instanceof List<?> rowsAtAll)) {
            return;
        }

        @SuppressWarnings("unchecked")
        List<ProductionOrderListItemView> rows =
                (List<ProductionOrderListItemView>) rowsAtAll;

        /*
         * Значения читаются из параметров запроса, а не из формы:
         * фильтры отправляются GET'ом на тот же адрес, поэтому выбор
         * живёт в адресной строке и переживает перезагрузку.
         */
        ProductionOrderListEnrichmentService.Enriched enriched =
                enrichmentService.enrich(
                        rows,
                        productType(request),
                        status(request),
                        releaseOrderId(request)
                );

        List<Map<String, Object>> tree = treeOf(enriched);

        modelAndView.addObject(ROWS, enriched.rows());
        modelAndView.addObject(SERIALS, enriched.serialsByOrder());
        modelAndView.addObject(RELEASES, enriched.releases());
        modelAndView.addObject(TREE, tree);

        /*
         * Счётчики для подписи списка.
         *
         * «Показано записей: 94» ничего не говорило о содержимом: в
         * выдаче лежали и выпуски, и их ЗНП одной кучей. Диспетчеру
         * нужно число заказов верхнего уровня (ЗП) и сколько входящих
         * ЗНП показано под ними, поэтому считаем их по уже
         * построенному дереву: отдельный проход по строкам дал бы те же
         * числа, но второй раз.
         */
        modelAndView.addObject("treeRootCount", rootCountOf(tree));
        modelAndView.addObject("treeComponentCount",
                productionCountOf(tree) - rootCountOf(tree));
        modelAndView.addObject("treeCustomerCount", customerCountOf(tree));

        /*
         * Верх диапазона ползунка берётся из уже посчитанных глубин:
         * дерево строится одним проходом, и второй обход тех же связей
         * только плодил бы код.
         */
        modelAndView.addObject("treeMaxDepth", maxDepthOf(tree));
    }

    /*
     * Заказы верхнего уровня: заказ на производство без родителя-заказа.
     * Родителем может быть только заказ покупателя (строковый ключ
     * customer:…) — такая строка в счёт заказов на производство не идёт.
     */
    private static int rootCountOf(List<Map<String, Object>> tree) {

        int count = 0;

        for (Map<String, Object> node : tree) {

            if (Boolean.TRUE.equals(node.get("customer"))) {
                continue;
            }

            Object parent = node.get("parent");

            if (parent == null || parent instanceof String) {
                count++;
            }
        }

        return count;
    }

    /* Сколько всего заказов на производство (без строк заказчиков). */
    private static int productionCountOf(List<Map<String, Object>> tree) {

        int count = 0;

        for (Map<String, Object> node : tree) {

            if (!Boolean.TRUE.equals(node.get("customer"))) {
                count++;
            }
        }

        return count;
    }

    /* Сколько заказов покупателей в дереве. */
    private static int customerCountOf(List<Map<String, Object>> tree) {

        int count = 0;

        for (Map<String, Object> node : tree) {

            if (Boolean.TRUE.equals(node.get("customer"))) {
                count++;
            }
        }

        return count;
    }

    private static int maxDepthOf(List<Map<String, Object>> tree) {

        int max = 0;

        for (Map<String, Object> node : tree) {

            Object depth = node.get("depth");

            if (depth instanceof Integer integer && integer > max) {
                max = integer;
            }
        }

        return max;
    }

    /*
     * Плоский перечень узлов дерева.
     *
     * Связь родитель → ребёнок держится ИДЕНТИФИКАТОРОМ заказа
     * (parentOrderId): номер вводит диспетчер и он же приходит строкой
     * из выгрузки 1С, поэтому одинаковый номер у двух заказов подвесил
     * бы чужие ЗНП под одним выпуском. Идентификатор уникален всегда.
     *
     * Порядок строк сохранён как в списке, иерархию из него строит
     * скрипт: так фильтр по статусу или выпуску, убравший родителя, не
     * «теряет» детей — сироты остаются видимыми корнями.
     */
    private List<Map<String, Object>> treeOf(
            ProductionOrderListEnrichmentService.Enriched enriched) {

        List<ProductionOrderListItemView> rows = enriched.rows();
        Map<Long, String> serialsByOrder = enriched.serialsByOrder();

        if (rows == null || rows.isEmpty()) {
            return List.of();
        }

        /*
         * Строим Map идентификатор → узел, чтобы потом быстро найти детей.
         */
        List<Map<String, Object>> productionNodes = new ArrayList<>();
        Map<Object, Map<String, Object>> byId = new LinkedHashMap<>();

        for (ProductionOrderListItemView row : rows) {

            Map<String, Object> node = new LinkedHashMap<>();

            node.put("id", row.getId());
            node.put("number", row.getNumber());
            node.put("parent", row.getParentOrderId());
            node.put("kind", row.getKindColumn());
            node.put("component", row.isComponent());
            node.put("customer", false);
            node.put("serials", serialsOf(serialsByOrder, row.getId()));
            node.put("productDisplay",
                    displayOf(
                            enriched.productDisplaysByOrder(),
                            row.getId()));
            node.put("role",
                    displayOf(enriched.rolesByOrder(), row.getId()));

            /*
             * Название ЗНП из выгрузки 1С и наименование
             * комплектовочной операции: дерево подхватывает их
             * вместе с серийниками, чтобы диспетчер видел полную
             * картину заказа. Операции берутся из матрицы связок
             * (все операции группы комплектования), а не из одной
             * productionOperation заказа: заказ закрывает группу
             * целиком, и в группе может стоять несколько операций.
             */
            node.put("znpNumber",
                    displayOf(enriched.znpNumbersByOrder(), row.getId()));

            List<String> linkOperations =
                    enriched.operationNamesByOrder() == null
                            ? List.of()
                            : enriched.operationNamesByOrder()
                                    .getOrDefault(
                                            row.getId(), List.of());

            if (!linkOperations.isEmpty()) {
                node.put("operationName",
                        String.join(", ", linkOperations));
            } else {
                node.put("operationName",
                        row.getOperationName() == null
                                || row.getOperationName().isBlank()
                                ? "—"
                                : row.getOperationName());
            }
            node.put("orderDate", row.getFormattedOrderDate());
            node.put("customerOrderNumber", row.getCustomerOrderNumber());
            node.put("itemCount", row.getItemCount());
            node.put("doneProgress", row.getDoneProgress());
            node.put("dueDate", dueDateOf(enriched, row));
            node.put("statusName", row.getStatusDisplayName());
            node.put("statusClass", row.getStatusBadgeClass());
            node.put("statusCode", row.getStatus() == null
                    ? null
                    : row.getStatus().name());
            node.put("childCount", row.getChildCount());
            node.put("planAllowed", row.isPlanAllowed());
            node.put("planBlockReason", row.getPlanBlockReason());
            node.put("deleteConfirmText", row.getDeleteConfirmText());

            productionNodes.add(node);
            byId.put(row.getId(), node);
        }

        /*
         * Заказ покупателя — корень дерева. Его строка заводится один
         * раз, а под ней раскрываются заказы на производство этого
         * покупателя. Группировка по номеру заказа покупателя: номер
         * уникален (customer_orders.number), а идентификатора заказа
         * покупателя проекция строки не отдаёт.
         */
        Map<String, Map<String, Object>> customerNodes = new LinkedHashMap<>();

        for (Map<String, Object> node : productionNodes) {

            Object parent = node.get("parent");

            boolean topLevel = parent == null || !byId.containsKey(parent);

            if (!topLevel) {
                continue;
            }

            String customerNumber =
                    (String) node.get("customerOrderNumber");

            if (customerNumber == null || customerNumber.isBlank()) {
                continue;
            }

            Map<String, Object> customer =
                    customerNodes.get(customerNumber);

            if (customer == null) {
                customer = customerNode(customerNumber);
                customerNodes.put(customerNumber, customer);
                byId.put(customer.get("id"), customer);
            }

            node.put("parent", customer.get("id"));
        }

        /*
         * Итоговый порядок: заказ покупателя встаёт на месте первого
         * своего заказа на производство, чтобы не сбивать порядок
         * строк исходного списка.
         */
        List<Map<String, Object>> nodes = new ArrayList<>();
        Set<Object> placedCustomers = new HashSet<>();

        for (Map<String, Object> node : productionNodes) {

            Object parent = node.get("parent");

            if (parent instanceof String key && byId.containsKey(key)) {
                if (placedCustomers.add(key)) {
                    nodes.add(byId.get(key));
                }
            }

            nodes.add(node);
        }

        /*
         * Глубина и признак «есть дети» по итоговым связям.

         * Глубину считает подъём по цепочке родителей, а не чтение
         * depth у родителя: порядок строк в списке задан датой и
         * номером, поэтому родитель не обязан стоять раньше ребёнка.
         */
        Set<Object> parents = new HashSet<>();

        for (Map<String, Object> node : nodes) {

            Object parent = node.get("parent");

            if (parent != null) {
                parents.add(parent);
            }
        }

        for (Map<String, Object> node : nodes) {

            node.put("depth", depthOf(node.get("parent"), byId));
            node.put("hasChildren", parents.contains(node.get("id")));
        }

        return orderDepthFirst(nodes, parents);
    }

    /*
     * Строка-корень «Заказ покупателя». Полей заказа на производство у
     * неё нет: шаблон различает такие строки по признаку customer.
     */
    private static Map<String, Object> customerNode(String number) {

        Map<String, Object> node = new LinkedHashMap<>();

        node.put("id", "customer:" + number);
        node.put("number", number);
        node.put("parent", null);
        node.put("kind", "Заказ покупателя");
        node.put("component", false);
        node.put("customer", true);
        node.put("serials", "—");
        node.put("productDisplay", "—");
        node.put("role", "—");
        node.put("orderDate", "");
        node.put("customerOrderNumber", number);
        node.put("itemCount", null);
        node.put("doneProgress", "");
        node.put("dueDate", "");
        node.put("statusName", "");
        node.put("statusClass", "");
        node.put("statusCode", null);
        node.put("childCount", 0);
        node.put("planAllowed", false);
        node.put("planBlockReason", null);
        node.put("deleteConfirmText", null);

        return node;
    }

    /*
     * Обход в глубину: родитель идёт сразу перед своими детьми.
     *
     * Порядок исходного списка (дата, затем номер) ставит заказчика
     * рядом с его выпуском произвольно, а дерево читают сверху вниз:
     * строка ребёнка выше строки родителя выглядела бы ошибкой
     * вложенности.
     *
     * Корнями считают узлы без родителя И узлы, чьего родителя в списке
     * нет, — последний отсеян фильтром или снят с активности. Иначе
     * такая ветвь исчезла бы из выдачи целиком: обход идёт от корней,
     * и без этого допущения отфильтрованный список показал бы пустую
     * таблицу вместо детей.
     */
    private List<Map<String, Object>> orderDepthFirst(
            List<Map<String, Object>> nodes,
            Set<Object> parentIds) {

        Map<Object, List<Map<String, Object>>> childrenOf =
                new LinkedHashMap<>();

        for (Map<String, Object> node : nodes) {

            Object parent = node.get("parent");

            childrenOf
                    .computeIfAbsent(parent, key -> new ArrayList<>())
                    .add(node);
        }

        List<Map<String, Object>> roots = new ArrayList<>();

        for (Map<String, Object> node : nodes) {

            Object parent = node.get("parent");

            if (parent == null || !parentIds.contains(parent)) {
                roots.add(node);
            }
        }

        List<Map<String, Object>> ordered = new ArrayList<>(nodes.size());
        Set<Object> visited = new HashSet<>();
        Deque<Map<String, Object>> stack = new ArrayDeque<>();

        /*
         * Корни кладутся в стек в обратном порядке: стек разворачивает
         * последним положенный, и в выдаче порядок исходного списка
         * сохраняется — заказ покупателя не уезжает в конец.
         */
        for (int i = roots.size() - 1; i >= 0; i--) {
            stack.push(roots.get(i));
        }

        while (!stack.isEmpty()) {

            Map<String, Object> node = stack.pop();
            Object id = node.get("id");

            /* Цикл «родитель ↔ ребёнок» не должен зациклить обход. */
            if (!visited.add(id)) {
                continue;
            }

            ordered.add(node);

            List<Map<String, Object>> children =
                    childrenOf.getOrDefault(id, List.of());

            /*
             * Дети кладутся в стек в обратном порядке: стек разворачивает
             * последним положенный, и в выдаче они остаются в порядке
             * исходного списка.
             */
            for (int i = children.size() - 1; i >= 0; i--) {
                stack.push(children.get(i));
            }
        }

        /*
         * Узлы, не дошедшие обходом (замкнутый цикл ссылок), дописываются
         * в конце: список не имеет права потерять заказ.
         */
        for (Map<String, Object> node : nodes) {

            if (!visited.contains(node.get("id"))) {
                ordered.add(node);
            }
        }

        return ordered;
    }

    /*
     * Глубина узла по идентификатору его родителя: 0 у заказа без родителя.
     *
     * Родитель, отсутствующий в списке (снят с активности или отсеян
     * фильтром), глубину не увеличивает — узел становится корнем.
     * Множество посещённых идентификаторов держит обход на случай цикла
     * в ссылках «родитель ↔ ребёнок».
     */
    private int depthOf(Object parentId,
                        Map<Object, Map<String, Object>> byId) {

        int depth = 0;
        Set<Object> visited = new HashSet<>();

        while (parentId != null && visited.add(parentId)) {

            Map<String, Object> parent = byId.get(parentId);

            if (parent == null) {
                break;
            }

            depth++;
            parentId = parent.get("parent");
        }

        return depth;
    }

    private String serialsOf(Map<Long, String> serialsByOrder, Long orderId) {

        if (serialsByOrder == null || orderId == null) {
            return "—";
        }

        String serials = serialsByOrder.get(orderId);

        return serials == null || serials.isBlank() ? "—" : serials;
    }

    /*
     * Значение колонки по идентификатору заказа: у заказа, заведённого
     * вручную, строки выгрузки нет, и прочерк — честный ответ, а не
     * ошибка данных.
     */
    private String displayOf(Map<Long, String> values, Long orderId) {

        if (values == null || orderId == null) {
            return "—";
        }

        String value = values.get(orderId);

        return value == null || value.isBlank() ? "—" : value;
    }

    /*
     * Срок строки: дата окончания плана заказа, а если плана ещё нет —
     * срок из карточки. Пока заказ не взят в работу, планирования у
     * него нет, и прочерк вместо привычного срока диспетчер прочёл бы
     * как потерянные данные.
     */
    private String dueDateOf(
            ProductionOrderListEnrichmentService.Enriched enriched,
            ProductionOrderListItemView row) {

        Map<Long, LocalDate> planEndDates = enriched.planEndDatesByOrder();

        LocalDate planned = planEndDates == null || row.getId() == null
                ? null
                : planEndDates.get(row.getId());

        return planned != null
                ? CustomerOrderDateFormatter.format(planned)
                : row.getFormattedDueDate();
    }

    /*
     * Разбор параметров с защитой от мусора в адресной строке:
     * неизвестное значение трактуется как «фильтр не выбран». Страница
     * списка не должна падать на набранном вручную URL — иначе
     * пользователь теряет весь список из-за одной буквы.
     */
    private ProductType productType(HttpServletRequest request) {
        return parse(
                request.getParameter("productType"),
                ProductType.class
        );
    }

    private ProductionOrderStatus status(HttpServletRequest request) {
        return parse(
                request.getParameter("status"),
                ProductionOrderStatus.class
        );
    }

    private Long releaseOrderId(HttpServletRequest request) {

        String value = trimToNull(
                request.getParameter("releaseOrderId"));

        if (value == null) {
            return null;
        }

        try {
            return Long.valueOf(value);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private <E extends Enum<E>> E parse(
            String value,
            Class<E> type) {

        String text = trimToNull(value);

        if (text == null) {
            return null;
        }

        try {
            return Enum.valueOf(type, text);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private String trimToNull(String value) {

        if (value == null) {
            return null;
        }

        String text = value.trim();

        return text.isEmpty() ? null : text;
    }
}