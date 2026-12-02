package ru.company.production;

import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationContext;
import org.springframework.context.support.StaticApplicationContext;
import org.thymeleaf.context.Context;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.spring6.expression.ThymeleafEvaluationContext;
import org.thymeleaf.templatemode.TemplateMode;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Временная проверка: подставляет ли Thymeleaf имя шаблона через
 * preprocessing в fragment-выражении (~{__${moduleLayout}__ ::
 * sidebar('staff')}), которым меню бюро рисуется на цеховых страницах.
 */
class ThymeleafPreprocessingProbeTest {

    @Test
    void fragmentNameFromVariable() {

        ClassLoaderTemplateResolver resolver = new ClassLoaderTemplateResolver();
        resolver.setPrefix("templates/");
        resolver.setSuffix(".html");
        resolver.setTemplateMode(TemplateMode.HTML);

        SpringTemplateEngine engine = new SpringTemplateEngine();
        engine.setTemplateResolver(resolver);

        StaticApplicationContext appContext = new StaticApplicationContext();
        appContext.refresh();
        engine.setApplicationContext(appContext);

        Context ctx = new Context();
        ctx.setVariable(
                ThymeleafEvaluationContext.THYMELEAF_EVALUATION_CONTEXT_CONTEXT_VARIABLE_NAME,
                new ThymeleafEvaluationContext(appContext, null)
        );
        ctx.setVariable("moduleLayout", "probe/panel");

        String html = engine.process(
                "<body><aside th:replace=\"~{__${moduleLayout}__ :: sidebar('staff')}\"></aside></body>",
                ctx
        );

        System.out.println("PROBE: " + html);
        assertTrue(html.contains("menu:staff"), html);
    }
}
