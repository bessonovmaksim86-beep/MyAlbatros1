package ru.company.production;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.StaticApplicationContext;
import org.thymeleaf.context.Context;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.spring6.expression.ThymeleafEvaluationContext;
import org.thymeleaf.templatemode.TemplateMode;
import org.thymeleaf.templateresolver.StringTemplateResolver;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Проверка: подставляет ли Thymeleaf имя шаблона через preprocessing в
 * fragment-выражении (~{__${moduleLayout}__ :: sidebar('staff')}),
 * которым меню бюро рисуется на цеховых страницах.
 *
 * <p>Смысл проверки в том, что имя макета приходит из переменной, а не
 * зашито в разметку. Thymeleaf сперва раскрывает выражения вида
 * {@code __${var}__} и только потом разбирает ссылку на фрагмент; если
 * подстановка не произойдёт, движок будет искать шаблон с буквальным
 * именем «__${moduleLayout}__» и страница цеха останется без меню —
 * причём падением это не станет, просто пустой сайдбар.
 *
 * <p>Шаблоны заданы строками: {@link StringTemplateResolver} трактует
 * имя шаблона как его содержимое, поэтому фикстуры в classpath не
 * нужны и проверка не зависит от раскладки {@code templates/}.
 */
class ThymeleafPreprocessingProbeTest {

    /** Макет-фрагмент: имя этого шаблона и подставляется через переменную. */
    private static final String PANEL_TEMPLATE =
            "<div th:fragment=\"sidebar(mode)\">"
                    + "<span th:text=\"'menu:' + ${mode}\">menu:x</span>"
                    + "</div>";

    /** Страница, подключающая макет по имени из переменной. */
    private static final String PAGE_TEMPLATE =
            "<body><aside th:replace=\"~{__${moduleLayout}__ :: sidebar('staff')}\">"
                    + "</aside></body>";

    @Test
    @DisplayName("имя шаблона из переменной раскрывается до разбора фрагмента")
    void fragmentNameFromVariable() {

        StringTemplateResolver resolver = new StringTemplateResolver();
        resolver.setTemplateMode(TemplateMode.HTML);

        SpringTemplateEngine engine = new SpringTemplateEngine();
        engine.setTemplateResolver(resolver);

        // Движок Thymeleaf 3.1 не реализует ApplicationContextAware:
        // контекст передают переменной выражений, а не сеттером движка.
        StaticApplicationContext appContext = new StaticApplicationContext();
        appContext.refresh();

        Context ctx = new Context();
        ctx.setVariable(
                ThymeleafEvaluationContext.THYMELEAF_EVALUATION_CONTEXT_CONTEXT_VARIABLE_NAME,
                new ThymeleafEvaluationContext(appContext, null)
        );

        // Значение — содержимое шаблона, resolver читает его как есть.
        ctx.setVariable("moduleLayout", PANEL_TEMPLATE);

        String html = engine.process(PAGE_TEMPLATE, ctx);

        assertTrue(html.contains("menu:staff"),
                "preprocessing не подставил имя макета: " + html);
    }
}
