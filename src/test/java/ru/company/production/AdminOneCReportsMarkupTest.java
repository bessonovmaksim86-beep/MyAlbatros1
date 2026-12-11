package ru.company.production;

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
import ru.company.production.entity.OneCReport;
import ru.company.production.entity.OneCReportKind;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Каталог отчётов 1С обязан показывать путь в меню и кнопку
 * формирования.
 *
 * <p>Эти поля — единственное место, где администратор говорит агенту,
 * как открыть отчёт в 1С. Если разметка потеряет input, форма молча
 * отправит пустое значение, сервис запишет {@code null}, и агент
 * перестанет открывать отчёт сам — без единой ошибки в журнале.
 * Поэтому проверяется сам HTML: имена полей, подставленные значения и
 * блок диагностики.
 *
 * <p>Страница рендерится целиком, вместе с фрагментами макета
 * админки: так проверка ловит и опечатку в имени переменной, которую
 * иначе видно только в браузере.
 */
class AdminOneCReportsMarkupTest {

    @Test
    @DisplayName("строка каталога несёт путь в меню и кнопку формирования")
    void rowCarriesMenuPathAndFormAction() {

        OneCReport report = new OneCReport();

        report.setCode("znp");
        report.setTitle("1 znp");
        report.setParserKind(OneCReportKind.ZNP);
        report.setHint("заказы цеха");
        report.setMenuPath("Отчеты|1 znp");
        report.setFormAction("Сформировать");
        report.setSetupChoice("Выбрать|ZNP");
        report.setPeriodRule("месяц");
        report.setSortNo(10);
        report.setEnabled(true);

        String html = render(List.of(report), true, null);

        assertTrue(html.contains("name=\"menuPath\""),
                "поле пути в меню пропало из формы: агент не сможет "
                        + "открыть отчёт");

        assertTrue(html.contains("value=\"Отчеты|1 znp\""),
                "сохранённый путь не вернулся в форму: " + html);

        assertTrue(html.contains("name=\"formAction\""),
                "поле кнопки формирования пропало из формы");

        assertTrue(html.contains("value=\"Сформировать\""),
                "сохранённая кнопка не вернулась в форму");

        /*
         * Универсальный отчёт 1С пуст без сохранённой настройки:
         * потеря поля означает, что агент откроет пустую форму.
         */
        assertTrue(html.contains("name=\"setupChoice\""),
                "поле выбора настройки пропало из формы");

        assertTrue(html.contains("value=\"Выбрать|ZNP\""),
                "сохранённая настройка не вернулась в форму");

        /*
         * Период в шапке формы отчёта: без поля правило нельзя ни
         * задать, ни поправить, и отчёт останется за период настройки.
         */
        assertTrue(html.contains("name=\"periodRule\""),
                "поле периода пропало из формы");

        assertTrue(html.contains("value=\"месяц\""),
                "сохранённое правило периода не вернулось в форму");
    }

    @Test
    @DisplayName("в строке каталога есть кнопка проверки отчёта в 1С")
    void rowCarriesCheckButton() {

        OneCReport report = new OneCReport();

        report.setId(7L);
        report.setCode("znp");
        report.setTitle("1 znp");
        report.setParserKind(OneCReportKind.ZNP);
        report.setMenuPath("Отчеты|1 znp");
        report.setFormAction("Сформировать");
        report.setSortNo(10);
        report.setEnabled(true);

        String html = render(List.of(report), true, null);

        assertTrue(html.contains("/admin/1c/reports/7/check"),
                "кнопка проверки не ведёт на проверку строки каталога: "
                        + "администратор не сможет открыть отчёт в 1С");

        assertTrue(html.contains("Проверить"),
                "подписи кнопки проверки нет на странице");
    }

    @Test
    @DisplayName("без настроенного агента кнопка проверки скрыта")
    void hidesCheckButtonWhenAgentDisabled() {

        OneCReport report = new OneCReport();

        report.setId(7L);
        report.setCode("znp");
        report.setTitle("1 znp");
        report.setParserKind(OneCReportKind.ZNP);
        report.setSortNo(10);
        report.setEnabled(true);

        String html = render(List.of(report), false, null);

        assertFalse(html.contains("/reports/7/check"),
                "кнопка проверки показана при выключенном агенте: "
                        + "нажатие даст ошибку вместо подсказки");
    }

    @Test
    @DisplayName("дерево элементов окна 1С выводится на странице")
    void printsAgentTree() {

        String html = render(List.of(), true,
                "0|Window|1 znp|\n1|MenuItem|Отчеты|");

        assertTrue(html.contains("class=\"agent-tree-text\""),
                "блок дерева не отрисован");

        assertTrue(html.contains("MenuItem"),
                "содержимое дерева потерялось: " + html);

        assertTrue(html.contains("/admin/1c/reports/ui"),
                "форма диагностики не отправляет запрос агенту");

        /*
         * POST без CSRF-токена Spring отклонит с 403, и кнопка будет
         * молча не работать — это уже случалось в этом проекте.
         */
        assertTrue(html.contains("name=\"_csrf\""),
                "в форме диагностики нет CSRF-токена: запрос получит 403");

        assertTrue(html.contains("value=\"tree-token\""),
                "CSRF-токен не подставлен в форму диагностики");
    }

    @Test
    @DisplayName("без настроенного агента диагностика заменяется подсказкой")
    void hidesDiagnosticsWhenAgentDisabled() {

        String html = render(List.of(), false, null);

        assertFalse(html.contains("Снять дерево окна 1С"),
                "кнопка диагностики показана при выключенном агенте");

        assertTrue(html.contains("Агент 1С не настроен"),
                "нет объяснения, почему диагностика недоступна");
    }

    /** Рендер страницы каталога так, как её отдаёт контроллер. */
    private static String render(
            List<OneCReport> reports,
            boolean agentEnabled,
            String agentTree
    ) {

        ClassLoaderTemplateResolver resolver =
                new ClassLoaderTemplateResolver();

        resolver.setPrefix("templates/");
        resolver.setSuffix(".html");
        resolver.setTemplateMode(TemplateMode.HTML);
        resolver.setCharacterEncoding("UTF-8");

        SpringTemplateEngine engine = new SpringTemplateEngine();

        engine.setTemplateResolver(resolver);

        /*
         * Страница ссылается на стили через @{/...}: без веб-контекста
         * Thymeleaf отказывается раскрывать такие адреса, поэтому
         * запрос и ответ подставляются заглушками.
         */
        MockServletContext servletContext = new MockServletContext();

        JakartaServletWebApplication application =
                JakartaServletWebApplication.buildApplication(servletContext);

        MockHttpServletRequest request =
                new MockHttpServletRequest(servletContext);

        request.setContextPath("");

        Map<String, Object> variables = new HashMap<>();

        variables.put(
                ThymeleafEvaluationContext.THYMELEAF_EVALUATION_CONTEXT_CONTEXT_VARIABLE_NAME,
                new ThymeleafEvaluationContext(
                        new StaticApplicationContext(), null)
        );

        variables.put("activePage", "oneCReports");
        variables.put("reports", reports);
        variables.put("kinds", OneCReportKind.values());
        variables.put("oneCAgentEnabled", agentEnabled);
        variables.put("agentTree", agentTree);
        variables.put("agentTreeTitle", agentTree == null ? null : "1 znp");
        variables.put("userDisplayName", "Иванов Иван");
        variables.put("userPosition", "Администратор");
        variables.put("_csrf",
                new DefaultCsrfToken("X-CSRF-TOKEN", "_csrf", "tree-token"));

        WebContext ctx = new WebContext(
                application.buildExchange(
                        request, new MockHttpServletResponse()),
                Locale.forLanguageTag("ru"),
                variables
        );

        return engine.process("admin/1c-reports", ctx);
    }
}
