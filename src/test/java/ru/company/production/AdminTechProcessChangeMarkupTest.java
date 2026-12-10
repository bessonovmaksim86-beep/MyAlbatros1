package ru.company.production;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.StaticApplicationContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockServletContext;
import org.thymeleaf.context.WebContext;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.spring6.expression.ThymeleafEvaluationContext;
import org.thymeleaf.templatemode.TemplateMode;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;
import org.thymeleaf.web.servlet.IServletWebExchange;
import org.thymeleaf.web.servlet.JakartaServletWebApplication;
import ru.company.production.dto.RouteOperationBrief;
import ru.company.production.dto.RouteOperationChange;
import ru.company.production.dto.RouteOperationState;
import ru.company.production.dto.TechProcessChangePreview;
import ru.company.production.entity.ProductionOrder;
import ru.company.production.entity.ProductionOrderStatus;
import ru.company.production.entity.TechProcess;
import ru.company.production.entity.ZnpKind;
import ru.company.production.repository.ClassifierRouteOptionView;
import ru.company.production.repository.ProductionOrderListItemView;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Раздел администратора «Техпроцесс заказа» обязан отдавать разметку.
 *
 * <p>Смена маршрута работающего заказа перестраивает план операций, и
 * цена молчаливой ошибки здесь — заказ, оставшийся без части работ.
 * Компиляция таких ошибок не ловит: выражения Thymeleaf движок разбирает
 * только при рендеринге, поэтому опечатка в имени поля записи или
 * проекции превращается в пустую ячейку таблицы — администратор же
 * принимает решение по этой таблице. Проверка рендерит все три страницы
 * раздела настоящими движком и шаблонами из classpath.
 *
 * <p>Проекции репозиториев подставлены {@link Proxy}: разделу нужны
 * только те колонки, что он показывает, а перечислять весь контракт
 * проекции в фикстуре значило бы ронять тест при любой правке списка
 * диспетчера. {@code default}-методы проекции (подписи вида «план 24 ·
 * проведено 3») вызываются настоящими — их текст и проверяют.
 */
class AdminTechProcessChangeMarkupTest {

    @Test
    @DisplayName("поиск раздела отдаёт строки заказа со ссылкой на выбор маршрута")
    void searchPageRendersOrderRows() {

        Map<String, Object> vars = context();
        vars.put("activePage", "techProcessChange");
        vars.put("query", "ЗНП");
        vars.put("orders", List.of(orderListItem()));

        String html = render("admin/tech-process-change", vars);

        assertTrue(html.contains("ЗНП-2026-007"),
                "номер заказа не в таблице: " + html);
        assertTrue(html.contains("/admin/tech-process-change/order/7"),
                "ссылка на выбор маршрута не ведёт к заказу: " + html);
        assertTrue(html.contains("ТП-ЯЧ-01"),
                "нынешний маршрут заказа не показан: " + html);
        assertTrue(html.contains("В работе"),
                "статус заказа не показан: " + html);
        assertTrue(html.contains("открыт 12.02.2026"),
                "дата заказа не собралась: " + html);
        assertTrue(html.contains("ЯЧ-01 — Ячейка 19 дюймов"),
                "изделие заказа не собралось: " + html);
    }

    @Test
    @DisplayName("страница выбора показывает операции заказа и маршруты изделия")
    void choosePageRendersOperationsAndRoutes() {

        Map<String, Object> vars = context();
        vars.put("activePage", "techProcessChange");
        vars.put("order", groupOrder());
        vars.put("routeOptions", List.of(routeOption()));
        vars.put("operations", List.of(
                new RouteOperationBrief(
                        "Комплектование подсборок",
                        "KITTING_SUBASSEMBLY",
                        "Склад полуфабрикатов",
                        24L,
                        3L,
                        true
                ),
                new RouteOperationBrief(
                        "Монтаж ячеек",
                        "PRODUCTION",
                        "Цех сборки",
                        24L,
                        0L,
                        false
                )
        ));

        String html = render("admin/tech-process-change-order", vars);

        assertTrue(html.contains("Комплектование подсборок"),
                "операция текущего маршрута не показана: " + html);
        assertTrue(html.contains("план 24 · проведено 3"),
                "счётчики работ по операции не сошлись: " + html);
        assertTrue(html.contains("Склад полуфабрикатов"),
                "подразделение операции потерялось: " + html);
        assertTrue(html.contains("value=\"11\""),
                "маршрут изделия не попал в выбор: " + html);
        assertTrue(html.contains("ТП-ЯЧ-02 · операций 6 · базовый"),
                "подпись маршрута не собралась: " + html);
        assertTrue(html.contains("name=\"keepKitting\""),
                "отметка сохранения комплектования потерялась: " + html);
        assertTrue(html.contains("value=\"7\""),
                "идентификатор заказа не уехал в предпросмотр: " + html);
    }

    @Test
    @DisplayName("предпросмотр показывает судьбу каждой операции и форму выполнения")
    void previewPageRendersFateOfEveryOperation() {

        Map<String, Object> vars = context();
        vars.put("activePage", "techProcessChange");
        vars.put("preview", preview(false));

        String html = render("admin/tech-process-change-preview", vars);

        assertTrue(html.contains("Останется — работа проведена"),
                "судьба проведённой операции не показана: " + html);
        assertTrue(html.contains("Перепланируется"),
                "судьба перепланируемой операции не показана: " + html);
        assertTrue(html.contains("Снимется с плана"),
                "судьба снимаемой операции не показана: " + html);
        assertTrue(html.contains("Добавится"),
                "судьба новой операции не показана: " + html);
        assertTrue(html.contains("Проведённых строк — 3"),
                "предупреждение о проведённых работах потерялось: " + html);
        assertTrue(html.contains("останется 24 · снимется 24"),
                "итог по строкам не сошёлся: " + html);
        assertTrue(html.contains("план 24 · проведено 3"),
                "счётчики строк по операции не показаны: " + html);
        assertTrue(html.contains("name=\"orderId\""),
                "форма выполнения не передаёт заказ: " + html);
        assertTrue(html.contains("name=\"techProcessId\""),
                "форма выполнения не передаёт маршрут: " + html);
        assertTrue(html.contains("/admin/tech-process-change/apply"),
                "форма выполнения не ведёт к смене маршрута: " + html);
    }

    @Test
    @DisplayName("предпросмотр с оставленным комплектованием метит его и не планирует новое")
    void previewPageMarksKeptKitting() {

        Map<String, Object> vars = context();
        vars.put("activePage", "techProcessChange");
        vars.put("preview", preview(true));

        String html = render("admin/tech-process-change-preview", vars);

        assertTrue(html.contains("Останется — комплектование"),
                "оставленное комплектование не помечено: " + html);
        assertTrue(html.contains("Не планируется — комплектование оставлено"),
                "комплектование нового маршрута не помечено пропущенным: " + html);
        assertTrue(html.contains("Комплектование подсборок"),
                "наименование оставляемого комплектования потерялось: " + html);
    }

    @Test
    @DisplayName("запрет смены маршрута закрывает форму выполнения")
    void blockedPreviewHidesApplyForm() {

        TechProcessChangePreview blocked = new TechProcessChangePreview(
                7L, "ЗНП-2026-007", "Групповой ЗНП на ячейки",
                "ЯЧ-01 — Ячейка 19''", "24", "В работе", "work",
                5L, "ТП-ЯЧ-01", 11L, "ТП-ЯЧ-02",
                false, true, "Комплектование подсборок", true,
                List.of(operation(
                        "Комплектование подсборок", 24L, 3L,
                        RouteOperationState.KEPT_DONE
                )),
                List.of("Проведённых строк — 3"),
                "По комплектованию «Комплектование подсборок» проведено 3 работ"
        );

        Map<String, Object> vars = context();
        vars.put("activePage", "techProcessChange");
        vars.put("preview", blocked);

        String html = render("admin/tech-process-change-preview", vars);

        assertTrue(html.contains("Выполнить смену нельзя"),
                "запрет не показан: " + html);
        assertTrue(html.contains("проведено 3 работ"),
                "причина запрета не показана: " + html);
        assertFalse(html.contains("/admin/tech-process-change/apply"),
                "форма выполнения доступна там, где смена запрещена: " + html);
    }

    /* ================================================================
     * Фикстуры
     * ================================================================ */

    /** Заказ в списке раздела: проекция списка диспетчера. */
    private static ProductionOrderListItemView orderListItem() {

        return view(ProductionOrderListItemView.class, Map.of(
                "getId", 7L,
                "getNumber", "ЗНП-2026-007",
                "getOrderDate", LocalDate.of(2026, 2, 12),
                "getZnpKind", ZnpKind.GROUP_CELL,
                "getClassifierCode", "ЯЧ-01",
                "getClassifierName", "Ячейка 19 дюймов",
                "getQuantity", new BigDecimal("24"),
                "getTechProcessCode", "ТП-ЯЧ-01",
                "getStatus", ProductionOrderStatus.IN_WORK
        ));
    }

    /** Заказ в карточке выбора маршрута. */
    private static ProductionOrder groupOrder() {

        TechProcess process = new TechProcess();
        process.setId(5L);
        process.setCode("ТП-ЯЧ-01");

        ProductionOrder order = new ProductionOrder();
        order.setId(7L);
        order.setNumber("ЗНП-2026-007");
        order.setStatus(ProductionOrderStatus.IN_WORK);
        order.setZnpKind(ZnpKind.GROUP_CELL);
        order.setQuantity(new BigDecimal("24"));
        order.setTechProcess(process);

        return order;
    }

    /** Маршрут изделия в выпадающем списке. */
    private static ClassifierRouteOptionView routeOption() {

        return view(ClassifierRouteOptionView.class, Map.of(
                "getId", 11L,
                "getCode", "ТП-ЯЧ-02",
                "isBasic", true,
                "isSystemPurpose", false,
                "getOperationCount", 6L
        ));
    }

    /**
     * Предпросмотр смены маршрута: по одной операции каждой судьбы.
     *
     * @param keepKitting отмечено ли сохранение комплектования
     */
    private static TechProcessChangePreview preview(boolean keepKitting) {

        List<RouteOperationChange> operations = List.of(
                operation("Контроль качества", 24L, 0L,
                        RouteOperationState.REPLANNED),
                operation("Комплектование подсборок", 24L, 3L,
                        keepKitting
                                ? RouteOperationState.KEPT_KITTING
                                : RouteOperationState.KEPT_DONE),
                operation("Регулировка", 24L, 0L,
                        RouteOperationState.REMOVED),
                operation(keepKitting
                                ? "Комплектование ячеек"
                                : "Тестирование БИС",
                        0L, 0L,
                        keepKitting
                                ? RouteOperationState.SKIPPED_KITTING
                                : RouteOperationState.ADDED)
        );

        return new TechProcessChangePreview(
                7L, "ЗНП-2026-007", "Групповой ЗНП на ячейки",
                "ЯЧ-01 — Ячейка 19''", "24", "В работе", "work",
                5L, "ТП-ЯЧ-01", 11L, "ТП-ЯЧ-02",
                keepKitting, true, "Комплектование подсборок", true,
                operations,
                List.of(
                        "Проведённых строк — 3. Они останутся на плане "
                                + "без изменений.",
                        "С плана снимется 24 непроведённых строк."
                ),
                null
        );
    }

    private static RouteOperationChange operation(String name,
                                                  long plannedRows,
                                                  long doneRows,
                                                  RouteOperationState state) {

        return new RouteOperationChange(
                (long) name.hashCode(),
                name,
                state == RouteOperationState.KEPT_KITTING
                        ? "KITTING_SUBASSEMBLY"
                        : "PRODUCTION",
                "Цех сборки",
                state != RouteOperationState.ADDED
                        && state != RouteOperationState.SKIPPED_KITTING,
                state != RouteOperationState.REMOVED
                        && state != RouteOperationState.DROPPED,
                plannedRows,
                doneRows,
                state
        );
    }

    /* ================================================================
     * Служебное
     * ================================================================ */

    /**
     * Движок, читающий шаблоны из classpath: {@code templates/} лежат в
     * {@code target/classes} рядом с классами, поэтому тест рендерит тот
     * же файл, что видит администратор, вместе с макетом админки.
     */
    private static SpringTemplateEngine engine() {

        ClassLoaderTemplateResolver resolver = new ClassLoaderTemplateResolver();

        resolver.setPrefix("templates/");
        resolver.setSuffix(".html");
        resolver.setTemplateMode(TemplateMode.HTML);
        resolver.setCharacterEncoding("UTF-8");

        SpringTemplateEngine engine = new SpringTemplateEngine();

        engine.setTemplateResolver(resolver);

        return engine;
    }

    /**
     * Переменные страницы.
     *
     * <p>Контекст выражений кладут сюда же: без него Spring-диалект
     * Thymeleaf не вычисляет SpEL, и любое {@code ${...}} падает.
     */
    private static Map<String, Object> context() {

        Map<String, Object> vars = new HashMap<>();

        vars.put(
                ThymeleafEvaluationContext.THYMELEAF_EVALUATION_CONTEXT_CONTEXT_VARIABLE_NAME,
                new ThymeleafEvaluationContext(new StaticApplicationContext(), null)
        );

        /*
         * Переменные макета админки: шапка показывает вошедшего и его
         * должность, а боковое меню — доступные разделы. Без них страница
         * падает не в разделе, а в общем макете, и причина ошибки не
         * указывает на смену техпроцесса.
         */
        vars.put("userDisplayName", "Администратор А.");
        vars.put("userPosition", "Администратор системы");
        vars.put("roleMenuSections", List.of());

        return vars;
    }

    /**
     * Рендер страницы.
     *
     * <p>Контекст веб-приложения, а не простой: страницы раздела
     * собирают ссылки на ресурсы через {@code @{/...}}, и обычный
     * {@code Context} на них падает — Thymeleaf не может разрешить
     * корень сайта без {@code IWebContext}.
     */
    private static String render(String template, Map<String, Object> vars) {

        MockServletContext servletContext = new MockServletContext();

        IServletWebExchange exchange = JakartaServletWebApplication
                .buildApplication(servletContext)
                .buildExchange(
                        new MockHttpServletRequest(servletContext),
                        new MockHttpServletResponse()
                );

        return engine().process(
                template,
                new WebContext(exchange, Locale.forLanguageTag("ru-RU"), vars)
        );
    }

    /**
     * Проекция репозитория из ответов по имени метода.
     *
     * <p>{@code default}-методы выполняются настоящими: подписи колонок
     * («В работе», «ЯЧ-01 — Ячейка…») собираются тем кодом, что и в
     * списке диспетчера, а не дублируются в фикстуре.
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
