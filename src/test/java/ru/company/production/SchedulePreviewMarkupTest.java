package ru.company.production;

import java.time.LocalDate;
import java.util.List;
import java.util.Locale;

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

import ru.company.production.entity.OrderPriority;
import ru.company.production.service.OrderSchedulingService;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Предпросмотр календарного плана: выбор приоритета и пересчёт.
 *
 * <p>Приоритет задаёт правила расчёта (запуск, загрузка, переходы,
 * отсечка изготовления), поэтому в предпросмотре он обязан быть
 * выбором, а не подписью: неверное выражение Thymeleaf иначе видно
 * только в браузере — форма молча отдала бы readonly-текст.
 */
class SchedulePreviewMarkupTest {

    @Test
    @DisplayName("предпросмотр: приоритет выбирается и уходит в подтверждение")
    void priorityIsSelectableAndCarriedToConfirm() {

        OrderSchedulingService.ScheduleResult schedule =
                new OrderSchedulingService.ScheduleResult(
                        "ЗП-2026-014",
                        1L,
                        "Срочный",
                        LocalDate.of(2026, 6, 10),
                        LocalDate.of(2026, 6, 30),
                        LocalDate.of(2026, 6, 25),
                        LocalDate.of(2026, 6, 28),
                        true,
                        null,
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of()
                );

        String html = render(
                "dispatcher/order/schedule-preview",
                schedule,
                List.of(
                        priority(1L, "Срочный", 1, 95, 1, 20),
                        priority(2L, "Обычный", 5, 90, 2, 30)
                )
        );

        assertTrue(html.contains("name=\"priorityId\""),
                "выбор приоритета не отрисован: " + html);

        assertTrue(html.contains("Обычный"),
                "приоритеты из справочника не показаны");

        assertTrue(html.contains("selected"),
                "текущий приоритет расчёта не отмечен выбранным");

        assertTrue(html.contains(
                        "Срочный (запуск 1 р.д., загрузка 95%, переходы 1 р.д.)"),
                "правила приоритета не подписаны в списке");

        assertTrue(html.contains(
                        "/dispatcher/customer-order/14/schedule-confirm"),
                "кнопка «Внести план в заказ» не ведёт на подтверждение");

        assertTrue(html.contains("value=\"1\""),
                "выбранный приоритет не уходит в подтверждение плана");
    }

    private static OrderPriority priority(
            Long id,
            String name,
            int startDays,
            int maxLoadPercent,
            int transitionDays,
            int maxManufacturingDays
    ) {
        OrderPriority priority = new OrderPriority();

        priority.setId(id);
        priority.setName(name);
        priority.setStartDays(startDays);
        priority.setMaxLoadPercent(maxLoadPercent);
        priority.setTransitionDays(transitionDays);
        priority.setMaxManufacturingDays(maxManufacturingDays);
        priority.setBadgeClass("priority-ordinary");
        priority.setActive(true);

        return priority;
    }

    private static String render(
            String template,
            OrderSchedulingService.ScheduleResult schedule,
            List<OrderPriority> priorities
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

        java.util.Map<String, Object> variables = new java.util.HashMap<>();

        variables.put("activePage", "customerOrder");
        variables.put("schedule", schedule);
        variables.put("priorities", priorities);
        variables.put("orderId", 14L);
        variables.put("userDisplayName", "Иванов Иван");
        variables.put("userPosition", "диспетчер");
        variables.put("_csrf",
                new DefaultCsrfToken("X-CSRF-TOKEN", "_csrf", "token"));
        variables.put(
                ThymeleafEvaluationContext
                        .THYMELEAF_EVALUATION_CONTEXT_CONTEXT_VARIABLE_NAME,
                new ThymeleafEvaluationContext(
                        new StaticApplicationContext(), null)
        );

        WebContext ctx = new WebContext(
                application.buildExchange(
                        request, new MockHttpServletResponse()),
                Locale.forLanguageTag("ru"),
                variables
        );

        return engine.process(template, ctx);
    }
}
