package ru.company.production;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.StaticApplicationContext;
import org.thymeleaf.context.Context;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.spring6.expression.ThymeleafEvaluationContext;
import org.thymeleaf.templatemode.TemplateMode;
import org.thymeleaf.templateresolver.StringTemplateResolver;
import ru.company.production.dto.InputControlForm;
import ru.company.production.entity.InputControlDecision;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Блок группы брака обязан нести место хранения (V117).
 *
 * <p>Место контролёр вписывает один раз на группу, и в карточке проверки
 * оно существует только как поле формы: ни сервис, ни база не подскажут,
 * что разметка потеряла input. Потеряное поле молчало бы пустым значением
 * у каждой новой проверки, поэтому проверяют сам HTML фрагмента: имя
 * поля, его индекс и возвращённое значение.
 *
 * <p>Фрагмент рендерят движком из classpath: {@code templates/} лежат в
 * {@code target/classes} рядом с классами, поэтому тест не зависит от
 * раскладки рабочих папок.
 */
class DefectGroupPlaceMarkupTest {

    @Test
    @DisplayName("группа брака отдаёт поле места с именем своей группы")
    void placeFieldCarriesGroupIndexAndValue() {

        InputControlForm.DefectGroupForm group =
                new InputControlForm.DefectGroupForm();

        group.setPlace("Стеллаж 3, полка 2");
        group.setDecision(InputControlDecision.QUARANTINE.name());

        Context ctx = new Context();
        ctx.setVariable(
                ThymeleafEvaluationContext.THYMELEAF_EVALUATION_CONTEXT_CONTEXT_VARIABLE_NAME,
                new ThymeleafEvaluationContext(new StaticApplicationContext(), null)
        );
        ctx.setVariable("decisions", List.of(InputControlDecision.values()));
        ctx.setVariable("groupForm", group);
        /*
         * Индекс задают переменной, а не вызовом фрагмента: движок читает
         * файл целиком, а сервер передаёт сюда порядковый номер группы.
         */
        ctx.setVariable("idx", "2");

        String html = engine().process(templateSource(), ctx);

        assertTrue(html.contains("name=\"defectGroups[2].place\""),
                "поле места не уезжает на сервер: " + html);

        assertTrue(html.contains("id=\"bvkGroupPlace_2\""),
                "id поля места не совпал с индексом группы: " + html);

        assertTrue(html.contains("value=\"Стеллаж 3, полка 2\""),
                "внесённое место не вернулось в форму: " + html);
    }

    /**
     * Движок, трактующий переданную строку как содержимое шаблона:
     * разметку берут из рабочих {@code templates/}, а не из фикстур.
     */
    private static SpringTemplateEngine engine() {

        StringTemplateResolver resolver = new StringTemplateResolver();

        resolver.setTemplateMode(TemplateMode.HTML);

        SpringTemplateEngine engine = new SpringTemplateEngine();

        engine.setTemplateResolver(resolver);

        return engine;
    }

    /**
     * Разметка блока группы из classpath: {@code templates/} копируются в
     * {@code target/classes} вместе с классами, поэтому тест читает тот же
     * файл, что отдаёт браузеру контролёру.
     */
    private static String templateSource() {

        try (var in = DefectGroupPlaceMarkupTest.class.getClassLoader()
                .getResourceAsStream(
                        "templates/input-control/fragments/defect-group.html")) {

            if (in == null) {
                throw new IllegalStateException(
                        "разметка блока группы не найдена в classpath"
                );
            }

            return new String(in.readAllBytes(), StandardCharsets.UTF_8);

        } catch (IOException exception) {
            throw new IllegalStateException(
                    "разметка блока группы не читается", exception
            );
        }
    }
}
