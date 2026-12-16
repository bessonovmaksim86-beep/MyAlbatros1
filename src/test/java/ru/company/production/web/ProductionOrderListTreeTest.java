package ru.company.production.web;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.servlet.ModelAndView;
import ru.company.production.repository.ProductionOrderListItemView;
import ru.company.production.service.ProductionOrderListEnrichmentService;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * Дерево списка заказов на производство связывается идентификатором
 * родителя, а не номером.
 *
 * <p>Проверяется обход в глубину (заказ идёт сразу перед своими
 * входящими ЗНП), глубина узлов и счётчики подписи: число заказов
 * верхнего уровня и число входящих ЗНП. Номер заказа вводит
 * диспетчер и он же приходит строкой из выгрузки 1С, поэтому два
 * заказа теоретически могут получить одинаковый номер, — тогда связь
 * «по номеру» подвесила бы чужие ЗНП под одним выпуском.
 */
@ExtendWith(MockitoExtension.class)
class ProductionOrderListTreeTest {

    @Mock
    private ProductionOrderListEnrichmentService enrichmentService;

    @Test
    @DisplayName("входящие ЗНП идут сразу своим заказом, глубина считается по цепочке")
    void childrenFollowTheirParent() {

        ProductionOrderListItemView release = row(1L, "ЗП-2026-001", null, null);
        ProductionOrderListItemView head = row(2L, "0000009304", 1L, null);
        ProductionOrderListItemView inner = row(3L, "0000009305", 2L, null);

        List<ProductionOrderListItemView> rows =
                List.of(inner, head, release);

        List<Map<String, Object>> tree = treeOf(rows);

        assertEquals(List.of("ЗП-2026-001", "0000009304", "0000009305"),
                numbersOf(tree),
                "заказ обязан стоять сразу перед входящими в него ЗНП");

        assertEquals(List.of(0, 1, 2), depthsOf(tree),
                "глубина считается по цепочке родителей");

        assertEquals(true, tree.get(0).get("hasChildren"));
        assertEquals(true, tree.get(1).get("hasChildren"));
        assertEquals(false, tree.get(2).get("hasChildren"));
    }

    @Test
    @DisplayName("подпись списка считает заказы верхнего уровня и входящие ЗНП")
    void countersSplitRootsAndComponents() {

        ProductionOrderListItemView release = row(1L, "ЗП-2026-001", null, null);
        ProductionOrderListItemView head = row(2L, "0000009304", 1L, null);
        ProductionOrderListItemView inner = row(3L, "0000009305", 2L, null);

        ModelAndView model = modelOf(List.of(release, head, inner));

        assertEquals(1, model.getModel().get("treeRootCount"),
                "заказ верхнего уровня посчитан неверно");

        assertEquals(2, model.getModel().get("treeComponentCount"),
                "входящие ЗНП посчитаны неверно");
    }

    @Test
    @DisplayName("корень дерева — заказ покупателя, под ним заказы на производство")
    void customerOrderBecomesRoot() {

        ProductionOrderListItemView release =
                rowWithCustomer(1L, "ЗНП-2026-001", null, "ЗП-2026-478");
        ProductionOrderListItemView head =
                rowWithCustomer(2L, "ЗНП-2026-00000009193", 1L, "ЗП-2026-478");

        List<Map<String, Object>> tree = treeOf(List.of(release, head));

        assertEquals(3, tree.size(),
                "заказ покупателя добавляется одной строкой-корнем");

        Map<String, Object> customer = tree.get(0);

        assertEquals("ЗП-2026-478", customer.get("number"));
        assertEquals(true, customer.get("customer"));
        assertEquals("customer:ЗП-2026-478", customer.get("id"));
        assertEquals(0, customer.get("depth"));
        assertEquals(true, customer.get("hasChildren"));

        assertEquals("ЗНП-2026-001", tree.get(1).get("number"));
        assertEquals("customer:ЗП-2026-478", tree.get(1).get("parent"),
                "заказ на производство входит в заказ покупателя");
        assertEquals(1, tree.get(1).get("depth"));

        assertEquals("ЗНП-2026-00000009193", tree.get(2).get("number"));
        assertEquals(1L, tree.get(2).get("parent"));
        assertEquals(2, tree.get(2).get("depth"));

        ModelAndView model = modelOf(List.of(release, head));

        assertEquals(1, model.getModel().get("treeCustomerCount"));
        assertEquals(1, model.getModel().get("treeRootCount"),
                "заказ покупателя не считается заказом на производство");
        assertEquals(1, model.getModel().get("treeComponentCount"));
    }

    @Test
    @DisplayName("заявка на привязку идёт по идентификатору родителя, а не по номеру")
    void linkUsesParentIdNotNumber() {

        /*
         * Два заказа с одинаковым номером: у второго есть входящая
         * ЗНП. По номеру она привязалась бы к первому (встреченному
         * раньше) и ушла бы не под тот заказ.
         */
        ProductionOrderListItemView first = row(1L, "0000009304", null, null);
        ProductionOrderListItemView second = row(2L, "0000009304", null, null);
        ProductionOrderListItemView child = row(3L, "0000009305", 2L, null);

        List<ProductionOrderListItemView> rows =
                List.of(first, second, child);

        List<Map<String, Object>> tree = treeOf(rows);

        /*
         * Порядок обхода — от корней, а корень с входящей ЗНП оказывается
         * вторым (стек разворачивает порядок), поэтому узлы ищутся по
         * идентификатору, а не по позиции в выдаче.
         */
        Map<Long, Map<String, Object>> byId = new LinkedHashMap<>();

        for (Map<String, Object> node : tree) {
            byId.put((Long) node.get("id"), node);
        }

        assertEquals(2L, byId.get(3L).get("parent"),
                "ЗНП обязана ссылаться на идентификатор своего родителя");

        assertEquals(1, byId.get(3L).get("depth"),
                "родитель найден не по идентификатору");

        assertTrue((Boolean) byId.get(2L).get("hasChildren"),
                "стрелка раскрытия потерялась у родителя входящей ЗНП");

        assertFalse((Boolean) byId.get(1L).get("hasChildren"),
                "чужая строка получила входящие ЗНП");
    }

    @Test
    @DisplayName("фильтр, убравший родителя, оставляет его детей корнями")
    void orphanBecomesRoot() {

        ProductionOrderListItemView child = row(3L, "0000009305", 2L, null);

        List<Map<String, Object>> tree = treeOf(List.of(child));

        assertEquals(2L, tree.get(0).get("parent"),
                "родитель обязан остаться виден в строке");

        assertEquals(0, tree.get(0).get("depth"),
                "заказ без родителя в списке обязан стать корнем");

        assertEquals(false, tree.get(0).get("hasChildren"));
    }

    /*
     * Дерево строится интерцептором списка; здесь вызывается ровно тот
     * путь, что и на странице, — иначе проверка ушла бы в обход.
     */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> treeOf(
            List<ProductionOrderListItemView> rows) {

        return (List<Map<String, Object>>)
                modelOf(rows).getModel().get("znpTree");
    }

    private ModelAndView modelOf(List<ProductionOrderListItemView> rows) {

        when(enrichmentService.enrich(any(), any(), any(), any()))
                .thenReturn(new ProductionOrderListEnrichmentService.Enriched(
                        rows, Map.of(), List.of()));

        ModelAndView model = new ModelAndView();
        model.addObject("productionOrders", rows);

        new ProductionOrderListInterceptor(enrichmentService)
                .postHandle(new MockHttpServletRequest(), null, null, model);

        return model;
    }

    private List<String> numbersOf(List<Map<String, Object>> tree) {
        return tree.stream()
                .map(node -> (String) node.get("number"))
                .toList();
    }

    private List<Integer> depthsOf(List<Map<String, Object>> tree) {
        return tree.stream()
                .map(node -> (Integer) node.get("depth"))
                .toList();
    }

    /** Строка списка: проекция из ответов по имени метода. */
    private static ProductionOrderListItemView row(
            Long id,
            String number,
            Long parentId,
            String parentNumber
    ) {
        return rowWithCustomer(id, number, parentId, null);
    }

    private static ProductionOrderListItemView rowWithCustomer(
            Long id,
            String number,
            Long parentId,
            String customerOrderNumber
    ) {
        Map<String, Object> answers = new LinkedHashMap<>();

        answers.put("getId", id);
        answers.put("getNumber", number);
        answers.put("getParentOrderId", parentId);
        answers.put("getParentOrderNumber", null);
        answers.put("getCustomerOrderNumber", customerOrderNumber);
        answers.put("getOrderDate", LocalDate.of(2026, 12, 1));
        answers.put("getDueDate", LocalDate.of(2026, 12, 20));
        answers.put("getItemCount", 1L);
        answers.put("getDoneItemCount", 0L);
        answers.put("getCellCount", 0L);
        answers.put("getChildCount", 0L);
        answers.put("getMissingZnpCount", 0L);

        return view(ProductionOrderListItemView.class, answers);
    }

    /**
     * Проекция репозитория из ответов по имени метода.
     *
     * <p>{@code default}-методы выполняются настоящими: уровень и
     * подписи колонок собираются тем кодом, что и в списке
     * диспетчера, а не дублируются в фикстуре.
     */
    private static <T> T view(Class<T> type, Map<String, Object> answers) {

        InvocationHandler handler = (proxy, method, args) -> {

            if (answers.containsKey(method.getName())) {
                return answers.get(method.getName());
            }

            if (method.isDefault()) {
                return InvocationHandler.invokeDefault(proxy, method, args);
            }

            Class<?> result = method.getReturnType();

            if (result == boolean.class) {
                return false;
            }

            if (result == long.class) {
                return 0L;
            }

            if (result == int.class) {
                return 0;
            }

            return null;
        };

        return type.cast(Proxy.newProxyInstance(
                type.getClassLoader(),
                new Class<?>[]{type},
                handler
        ));
    }
}