package ru.company.production;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.StaticApplicationContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.web.csrf.DefaultCsrfToken;
import org.thymeleaf.context.WebContext;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.spring6.expression.ThymeleafEvaluationContext;
import org.thymeleaf.templatemode.TemplateMode;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;
import org.thymeleaf.web.servlet.JakartaServletWebApplication;

import ru.company.production.dto.OrderGanttView;
import ru.company.production.entity.Customer;
import ru.company.production.entity.CustomerOrder;
import ru.company.production.entity.CustomerOrderItemStatus;
import ru.company.production.entity.CustomerOrderStatus;
import ru.company.production.entity.CustomerOrderType;
import ru.company.production.entity.MeasurementUnit;
import ru.company.production.entity.Operation;
import ru.company.production.entity.OperationName;
import ru.company.production.entity.OrderScheduleRow;
import ru.company.production.entity.OrganizationUnit;
import ru.company.production.entity.ProductionItemStatus;
import ru.company.production.entity.ProductionOrder;
import ru.company.production.entity.ProductionOrderStatus;
import ru.company.production.entity.ProductType;
import ru.company.production.entity.ScheduleRowStatus;
import ru.company.production.entity.ZnpKind;
import ru.company.production.repository.CustomerOrderItemView;
import ru.company.production.repository.ProductionOrderItemView;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Паспорт ЗП и ЗНП обязан показывать позиции целиком, а не таблицей
 * с уезжающими за экран колонками.
 *
 * <p>Проверяется сама разметка: паспортная шапка с номером и метриками,
 * карточка каждой позиции с количеством, сроком, серийниками и
 * примечанием. Ошибку в выражении Thymeleaf иначе видно только в
 * браузере — страница молча отдала бы пустой блок.
 */
class OrderPassportMarkupTest {

    @Test
    @DisplayName("паспорт заказа покупателя: шапка и карточки позиций")
    void customerOrderPassportShowsWholeItems() {

        CustomerOrder order = new CustomerOrder();

        order.setNumber("ЗП-2026-014");
        order.setCustomer(customer("ООО «Заказчик»"));
        order.setOrderDate(LocalDate.of(2026, 3, 2));
        order.setDueDate(LocalDate.of(2026, 6, 30));
        order.setStatus(CustomerOrderStatus.IN_WORK);
        order.setOrderType(CustomerOrderType.PRODUCTION);
        order.setContractNumber("Д-17/26");
        order.setNote("Сборка по КД заказчика");

        Map<Integer, String> serials = new LinkedHashMap<>();
        serials.put(1, "121200022, 121200023");

        String html = render(
                "dispatcher/order/view",
                customerVariables(order, List.of(
                        customerItem(
                                1,
                                1212,
                                "ДУУ2М-100",
                                new BigDecimal("10"),
                                new BigDecimal("4"),
                                CustomerOrderItemStatus.IN_WORK,
                                "Датчик давления"
                        )
                ), serials)
        );

        assertTrue(html.contains("order-passport"),
                "паспортная шапка заказа не отрисована: " + html);

        assertTrue(html.contains("ЗП-2026-014"),
                "номер заказа не попал в паспорт");

        assertTrue(html.contains("ООО «Заказчик»"),
                "покупатель не попал в паспорт");

        assertTrue(html.contains("passport-items"),
                "список карточек позиций не отрисован");

        assertTrue(html.contains("ДУУ2М-100"),
                "наименование позиции потерялось");

        assertTrue(html.contains("Датчик давления"),
                "род датчика не показан в карточке позиции");

        assertTrue(html.contains("passport-progress__bar"),
                "полоса готовности позиции не отрисована");

        assertTrue(html.contains("121200022"),
                "серийные номера позиции не показаны");

        assertTrue(html.contains("width:40%"),
                "готовность 4 из 10 не превратилась в 40%: " + html);

        assertFalse(html.contains("Наименование изделия</th>"),
                "позиции заказа всё ещё выводятся широкой таблицей");
    }

    @Test
    @DisplayName("карточка заказа: диаграмма Ганта хода выполнения")
    void customerOrderShowsGanttOfPlan() {

        CustomerOrder order = new CustomerOrder();

        order.setNumber("ЗП-2026-014");
        order.setCustomer(customer("ООО «Заказчик»"));
        order.setOrderDate(LocalDate.of(2026, 3, 2));
        order.setDueDate(LocalDate.of(2026, 6, 30));
        order.setStatus(CustomerOrderStatus.IN_WORK);
        order.setOrderType(CustomerOrderType.PRODUCTION);

        Map<Integer, String> serials = new LinkedHashMap<>();
        serials.put(1, "121200022");

        Map<String, Object> variables = customerVariables(
                order,
                List.of(
                        customerItem(
                                1,
                                1212,
                                "ДУУ2М-100",
                                new BigDecimal("10"),
                                new BigDecimal("4"),
                                CustomerOrderItemStatus.IN_WORK,
                                "Датчик давления"
                        )
                ),
                serials
        );

        variables.put("gantt", OrderGanttView.of(
                List.of(
                        planRow(
                                "Монтаж датчика",
                                LocalDate.of(2026, 6, 10),
                                null,
                                new BigDecimal("4")
                        ),
                        planRow(
                                "Приёмка ОТК",
                                LocalDate.of(2026, 6, 12),
                                LocalDate.of(2026, 6, 12),
                                new BigDecimal("2")
                        )
                ),
                Map.of(1, 10),
                LocalDate.of(2026, 6, 11)
        ));

        String html = render("dispatcher/order/view", variables);

        assertTrue(html.contains("order-gantt"),
                "диаграмма Ганта не отрисована: " + html);

        assertTrue(html.contains("Ход выполнения заказа"),
                "заголовок диаграммы не показан");

        assertTrue(html.contains("Выполнено 1 из 2 операций"),
                "прогресс выполнения не показан");

        assertTrue(html.contains("Монтаж датчика"),
                "операция не попала на диаграмму");

        assertTrue(html.contains("Приёмка ОТК"),
                "проведённая операция не попала на диаграмму");

        assertTrue(html.contains("Поз. 1 · экз. 1/10"),
                "подпись экземпляра позиции не показана");

        assertTrue(html.contains("gantt-bar is-done"),
                "проведённая работа не помечена как выполненная");

        assertTrue(html.contains("gantt-bar is-overdue"),
                "просроченная работа не помечена как просроченная");

        assertTrue(html.contains("is-today"),
                "текущий день не выделен на шкале");
    }

    @Test
    @DisplayName("карточка заказа: после плана гаснет предпросмотр, «Взять в работу» доступна")
    void plannedOrderHidesPreviewButKeepsTakeToWork() {

        CustomerOrder order = new CustomerOrder();

        order.setNumber("ЗП-2026-014");
        order.setCustomer(customer("ООО «Заказчик»"));
        order.setOrderDate(LocalDate.of(2026, 3, 2));
        order.setDueDate(LocalDate.of(2026, 6, 30));
        order.setStatus(CustomerOrderStatus.NEW);
        order.setOrderType(CustomerOrderType.PRODUCTION);

        Map<String, Object> variables = customerVariables(
                order,
                List.of(
                        customerItem(
                                1,
                                1212,
                                "ДУУ2М-100",
                                new BigDecimal("10"),
                                new BigDecimal("4"),
                                CustomerOrderItemStatus.NEW,
                                "Датчик давления"
                        )
                ),
                new LinkedHashMap<>()
        );

        variables.put("planConfirmed", true);
        variables.put("planButtonDisabled", false);
        variables.put("planButtonHint", null);

        String html = render("dispatcher/order/view", variables);

        assertTrue(html.contains("Взять в работу"),
                "кнопка «Взять в работу» пропала у поставленного в план заказа");

        assertFalse(html.contains("schedule-preview"),
                "предпросмотр плана не скрыт после внесения плана");

        assertFalse(html.contains("disabled"),
                "«Взять в работу» заблокирована у поставленного в план заказа");

        assertFalse(html.contains(">Планировать заказ<"),
                "старая подпись кнопки осталась");
    }

    @Test
    @DisplayName("карточка заказа: «Взять в работу» гаснет у взятого в работу заказа")
    void planButtonDisabledForInWorkOrder() {

        CustomerOrder order = new CustomerOrder();

        order.setNumber("ЗП-2026-014");
        order.setCustomer(customer("ООО «Заказчик»"));
        order.setOrderDate(LocalDate.of(2026, 3, 2));
        order.setDueDate(LocalDate.of(2026, 6, 30));
        order.setStatus(CustomerOrderStatus.IN_WORK);
        order.setOrderType(CustomerOrderType.PRODUCTION);

        Map<String, Object> variables = customerVariables(
                order,
                List.of(
                        customerItem(
                                1,
                                1212,
                                "ДУУ2М-100",
                                new BigDecimal("10"),
                                new BigDecimal("4"),
                                CustomerOrderItemStatus.IN_WORK,
                                "Датчик давления"
                        )
                ),
                new LinkedHashMap<>()
        );

        variables.put("planConfirmed", true);
        variables.put("planButtonDisabled", true);
        variables.put("planButtonHint", "Заказ уже взят в работу");

        String html = render("dispatcher/order/view", variables);

        assertTrue(html.contains("Взять в работу"),
                "кнопка переименована не была: " + html);

        assertTrue(html.contains("disabled"),
                "кнопка не заблокирована у взятого в работу заказа");

        assertTrue(html.contains("Заказ уже взят в работу"),
                "причина блокировки не показана");

        assertFalse(html.contains("schedule-preview"),
                "предпросмотр плана не скрыт после внесения плана");
    }

    @Test
    @DisplayName("карточка заказа: признак «Поставлен в план» между статусом и видом заказа")
    void passportShowsPlanChipBetweenStatusAndType() {

        CustomerOrder order = new CustomerOrder();

        order.setNumber("ЗП-2026-014");
        order.setCustomer(customer("ООО «Заказчик»"));
        order.setOrderDate(LocalDate.of(2026, 3, 2));
        order.setDueDate(LocalDate.of(2026, 6, 30));
        order.setStatus(CustomerOrderStatus.IN_WORK);
        order.setOrderType(CustomerOrderType.PRODUCTION);

        Map<String, Object> variables = customerVariables(
                order,
                List.of(
                        customerItem(
                                1,
                                1212,
                                "ДУУ2М-100",
                                new BigDecimal("10"),
                                new BigDecimal("4"),
                                CustomerOrderItemStatus.IN_WORK,
                                "Датчик давления"
                        )
                ),
                new LinkedHashMap<>()
        );

        variables.put("planConfirmed", true);

        String html = render("dispatcher/order/view", variables);

        int statusAt = html.indexOf("В работе");
        int planAt = html.indexOf("Поставлен в план");
        int typeAt = html.indexOf("Производство");

        assertTrue(planAt >= 0,
                "чип «Поставлен в план» не отрисован: " + html);

        assertTrue(statusAt >= 0 && planAt > statusAt,
                "чип плана не встал после статуса «В работе»: " + html);

        assertTrue(typeAt >= 0 && planAt < typeAt,
                "чип плана не встал перед видом заказа «Производство»: " + html);

        variables.put("planConfirmed", false);

        String unplanned = render("dispatcher/order/view", variables);

        assertTrue(unplanned.contains("План не внесён"),
                "признак отсутствия плана не показан: " + unplanned);
    }

    @Test
    @DisplayName("паспорт ЗНП: шапка выпуска и карточки изделий")
    void productionOrderPassportShowsWholeItems() {

        ProductionOrder order = new ProductionOrder();

        order.setNumber("ЗНП-2026-007");
        order.setStatus(ProductionOrderStatus.IN_WORK);
        order.setOrderDate(LocalDate.of(2026, 2, 10));
        order.setDueDate(LocalDate.of(2026, 5, 20));
        order.setZnpKind(ZnpKind.KITTING);

        String html = render(
                "dispatcher/order/production-view",
                productionVariables(order, List.of(
                        productionItem(
                                1,
                                1212,
                                22,
                                "ДУУ2М-100",
                                ProductType.DEVICE,
                                ProductionItemStatus.IN_WORK,
                                1,
                                "ЗНП-2026-007/1"
                        )
                ))
        );

        assertTrue(html.contains("order-passport"),
                "паспортная шапка ЗНП не отрисована");

        assertTrue(html.contains("ЗНП-2026-007"),
                "номер ЗНП не попал в паспорт");

        assertTrue(html.contains("passport-items"),
                "карточки изделий выпуска не отрисованы");

        assertTrue(html.contains("121200022"),
                "полный номер изделия не показан");

        assertTrue(html.contains("passport-meta__label"),
                "реквизиты изделия не выведены");

        assertTrue(html.contains("ЗНП-2026-007/1"),
                "номер ЗНП изделия потерялся");

        assertTrue(html.contains("/passport/121200022"),
                "из карточки изделия не открывается паспорт изделия");

        assertFalse(html.contains("Номер изделия</th>"),
                "состав выпуска всё ещё выводится широкой таблицей");
    }

    // ------------------------------------------------------------------
    // Данные для шаблонов
    // ------------------------------------------------------------------

    private static Map<String, Object> customerVariables(
            CustomerOrder order,
            List<CustomerOrderItemView> items,
            Map<Integer, String> serials
    ) {
        Map<String, Object> variables = new HashMap<>();

        variables.put("activePage", "customerOrder");
        variables.put("order", order);
        variables.put("items", items);
        variables.put("serialsByItem", serials);

        return variables;
    }

    private static Map<String, Object> productionVariables(
            ProductionOrder order,
            List<ProductionOrderItemView> items
    ) {
        Map<String, Object> variables = new HashMap<>();

        variables.put("activePage", "productionOrder");
        variables.put("order", order);
        variables.put("items", items);
        variables.put("itemCount", items.size());
        variables.put("doneItemCount", 0L);
        variables.put("planBlockReason", null);
        variables.put("children", List.of());
        variables.put("kitting", List.of());
        variables.put("releaseSerials", List.of());
        variables.put("orderSerials", List.of());
        variables.put("znpKinds", List.of(ZnpKind.KITTING));

        return variables;
    }

    private static Customer customer(String name) {
        Customer customer = new Customer();
        customer.setCode("C-1");
        customer.setName(name);

        return customer;
    }

    private static CustomerOrderItemView customerItem(
            int position,
            int classifierCode,
            String name,
            BigDecimal quantity,
            BigDecimal done,
            CustomerOrderItemStatus status,
            String sensorClass
    ) {
        return new CustomerOrderItemView() {

            @Override
            public Long getId() {
                return (long) position;
            }

            @Override
            public Integer getItemPosition() {
                return position;
            }

            @Override
            public Long getClassifierId() {
                return 1L;
            }

            @Override
            public Integer getClassifierCode() {
                return classifierCode;
            }

            @Override
            public String getClassifierName() {
                return name;
            }

            @Override
            public String getSensorClassName() {
                return sensorClass;
            }

            @Override
            public String getFullName() {
                return name;
            }

            @Override
            public BigDecimal getQuantity() {
                return quantity;
            }

            @Override
            public BigDecimal getDoneQuantity() {
                return done;
            }

            @Override
            public MeasurementUnit getUnit() {
                return MeasurementUnit.PCS;
            }

            @Override
            public LocalDate getDueDate() {
                return LocalDate.of(2026, 5, 15);
            }

            @Override
            public CustomerOrderItemStatus getStatus() {
                return status;
            }

            @Override
            public String getNote() {
                return "Позиция под особый контроль ОТК";
            }
        };
    }

    private static ProductionOrderItemView productionItem(
            int position,
            int classifierCode,
            int serial,
            String name,
            ProductType productType,
            ProductionItemStatus status,
            Integer customerPosition,
            String znpNumber
    ) {
        return new ProductionOrderItemView() {

            @Override
            public Long getId() {
                return (long) position;
            }

            @Override
            public Integer getPosition() {
                return position;
            }

            @Override
            public Long getClassifierId() {
                return 1L;
            }

            @Override
            public Integer getClassifierCode() {
                return classifierCode;
            }

            @Override
            public String getClassifierName() {
                return name;
            }

            @Override
            public String getSensorClassName() {
                return name;
            }

            @Override
            public ProductType getProductType() {
                return productType;
            }

            @Override
            public Integer getSerialNumber() {
                return serial;
            }

            @Override
            public ProductionItemStatus getStatus() {
                return status;
            }

            @Override
            public Integer getCustomerOrderItemPosition() {
                return customerPosition;
            }

            @Override
            public String getNote() {
                return "Собрано по техпроцессу";
            }

            @Override
            public String getZnpNumber() {
                return znpNumber;
            }
        };
    }

    /** Строка плана заказа для диаграммы Ганта. */
    private static OrderScheduleRow planRow(
            String operationName,
            LocalDate plannedDate,
            LocalDate completedDate,
            BigDecimal laborHours
    ) {
        OperationName name = new OperationName();

        name.setId(1L);
        name.setName(operationName);

        Operation operation = new Operation();

        operation.setId(1L);
        operation.setOperationName(name);

        OrganizationUnit unit = new OrganizationUnit();

        unit.setId(1L);
        unit.setName("Цех №1");

        OrderScheduleRow row = new OrderScheduleRow();

        row.setId(1L);
        row.setItemPosition(1);
        row.setInstanceIndex(0);
        row.setOperation(operation);
        row.setOrganizationUnit(unit);
        row.setSeq(1);
        row.setPlannedDate(plannedDate);
        row.setLaborHours(laborHours);
        row.setStatus(ScheduleRowStatus.CONFIRMED);

        if (completedDate != null) {
            row.setCompletedAt(completedDate.atTime(16, 0));
        }

        return row;
    }

    // ------------------------------------------------------------------
    // Рендер
    // ------------------------------------------------------------------

    private static String render(
            String template,
            Map<String, Object> variables
    ) {
        ClassLoaderTemplateResolver resolver =
                new ClassLoaderTemplateResolver();

        resolver.setPrefix("templates/");
        resolver.setSuffix(".html");
        resolver.setTemplateMode(TemplateMode.HTML);
        resolver.setCharacterEncoding("UTF-8");

        SpringTemplateEngine engine = new SpringTemplateEngine();

        engine.setTemplateResolver(resolver);

        MockServletContext servletContext = new MockServletContext();

        JakartaServletWebApplication application =
                JakartaServletWebApplication.buildApplication(servletContext);

        MockHttpServletRequest request =
                new MockHttpServletRequest(servletContext);

        request.setContextPath("");

        variables.put(
                ThymeleafEvaluationContext
                        .THYMELEAF_EVALUATION_CONTEXT_CONTEXT_VARIABLE_NAME,
                new ThymeleafEvaluationContext(
                        new StaticApplicationContext(), null)
        );

        variables.put("userDisplayName", "Иванов Иван");
        variables.put("userPosition", "диспетчер");
        variables.put("_csrf",
                new DefaultCsrfToken("X-CSRF-TOKEN", "_csrf", "token"));

        WebContext ctx = new WebContext(
                application.buildExchange(
                        request, new MockHttpServletResponse()),
                Locale.forLanguageTag("ru"),
                variables
        );

        return engine.process(template, ctx);
    }
}
