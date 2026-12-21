package ru.company.production;

import java.time.LocalDate;
import java.util.HashMap;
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

import ru.company.production.dto.NumberCheckResult;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Панель «Ввести номера» в «Моих операциях».
 *
 * <p>Проверяется разметка: кнопка в шапке, перечень введённых номеров с
 * крестиком удаления, вердикт сервера напротив каждого номера и
 * закрытая панель, пока человек её не открыл. Ошибку в выражении
 * Thymeleaf иначе видно только в браузере — страница молча отдала бы
 * пустой блок вместо перечня номеров.
 */
class MyOperationsNumbersPanelMarkupTest {

    @Test
    @DisplayName("панель открыта: номер с вердиктом и номер с отказом")
    void openPanelShowsVerdicts() {

        String html = render(true);

        assertTrue(html.contains("numbersPanelToggle"),
                "кнопка «Ввести номера» не отрисована");

        assertTrue(html.contains("numbers-panel"),
                "панель ввода номеров не отрисована");

        assertTrue(html.contains("121200022"),
                "введённый номер не попал в перечень");

        assertTrue(html.contains("numbers-panel__remove"),
                "у номера нет кнопки удаления");

        assertTrue(html.contains("Сборка узла"),
                "название операции не показалось напротив доступного номера");

        assertTrue(html.contains("name=\"completeNumber\""),
                "кнопка «Провести» не отправляет номер работы");

        assertTrue(html.contains("Номер не назначен вам"),
                "причина отказа не показана у недоступного номера");

        assertTrue(html.contains("отметка параметров — только по одному"),
                "у операции с контролируемыми параметрами нет подписи о проведении по одному");

        assertTrue(html.contains("data-known=\"121200022,121200023\""),
                "перечень закреплённых номеров не доехал до подсветки");

        assertFalse(panelTag(html).contains("hidden"),
                "открытая панель отрисована свёрнутой");
    }

    @Test
    @DisplayName("панель закрыта: свёрнута и без перечня")
    void closedPanelIsHidden() {

        Map<String, Object> variables = variables(false);

        variables.put("numberChecks", List.of());

        String html = render(variables);

        assertTrue(html.contains("numbersPanelToggle"),
                "кнопка открытия панели пропала");

        assertTrue(panelTag(html).contains("hidden=\"hidden\""),
                "панель открыта без запроса человека: " + panelTag(html));
    }

    /**
     * Тег самой панели — по нему различаются открытое и свёрнутое
     * состояния: у свёрнутой есть атрибут hidden, у открытой его нет.
     */
    private static String panelTag(String html) {

        int idAt = html.indexOf("id=\"numbersPanel\"");

        assertTrue(idAt >= 0, "панель ввода номеров не отрисована: " + html);

        return html.substring(
                html.lastIndexOf("<section", idAt),
                html.indexOf('>', idAt) + 1
        );
    }

    // ------------------------------------------------------------------
    // Данные для шаблона
    // ------------------------------------------------------------------

    private static String render(boolean numbersPanel) {
        return render(variables(numbersPanel));
    }

    private static Map<String, Object> variables(boolean numbersPanel) {

        Map<String, Object> variables = new HashMap<>();

        variables.put("activePage", "my-operations");
        variables.put("moduleTitle", "Руководитель цеха");
        variables.put("workshopName", "Цех подготовки производства");
        variables.put("userDisplayName", "Иванов И.");
        variables.put("userPosition", "мастер");
        variables.put("isSKGeneral", false);
        variables.put("supervisor", false);
        variables.put("fullModule", false);
        variables.put("canViewUnit", false);
        variables.put("canScrap", false);
        variables.put("canRework", false);
        variables.put("btkModule", false);
        variables.put("bvkModule", false);
        variables.put("unitWord", "цех");
        variables.put("unitGenitive", "цеха");
        variables.put("myRegularOperationsCount", 0L);
        variables.put("myGroupOperationsCount", 0L);
        variables.put("myRegularCompletedCount", 0L);
        variables.put("myGroupCompletedCount", 0L);
        variables.put("kittingGroups", List.of());
        variables.put("kittingOrderCount", 0L);
        variables.put("returnMap", Map.of());
        variables.put("rowsWithReturnHistory", java.util.Set.of());

        variables.put("operationMode", "regular");
        variables.put("groupMode", false);
        variables.put("completedView", false);
        variables.put("expandedKey", null);
        variables.put("operations", List.of());

        variables.put("periodFrom", "2026-12-18");
        variables.put("periodTo", "2027-01-01");
        variables.put("periodLabel", "Период: 18.12.2026 — 01.01.2027");
        variables.put("periodFiltered", null);

        variables.put("numbersPanel", numbersPanel);
        variables.put("knownNumbersLabel", "121200022,121200023");
        variables.put("numberChecks", numbersPanel
                ? List.of(
                        NumberCheckResult.ready(
                                "121200022", "Сборка узла",
                                LocalDate.of(2026, 12, 20).toString(), 42L,
                                false),
                        NumberCheckResult.ready(
                                "121200023", "Настройка прибора",
                                LocalDate.of(2026, 12, 21).toString(), 43L,
                                true),
                        NumberCheckResult.rejected(
                                "121200099", List.of("Номер не назначен вам"))
                )
                : List.of());

        return variables;
    }

    // ------------------------------------------------------------------
    // Рендер
    // ------------------------------------------------------------------

    private static String render(Map<String, Object> variables) {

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

        variables.put("_csrf",
                new DefaultCsrfToken("X-CSRF-TOKEN", "_csrf", "token"));

        WebContext ctx = new WebContext(
                application.buildExchange(
                        request, new MockHttpServletResponse()),
                Locale.forLanguageTag("ru"),
                variables
        );

        return engine.process("my-operations/index", ctx);
    }
}