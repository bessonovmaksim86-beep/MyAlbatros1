package ru.company.production.controller;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import ru.company.production.config.OneCAgentProperties;
import ru.company.production.dto.OneCReportForm;
import ru.company.production.entity.OneCReport;
import ru.company.production.entity.OneCReportKind;
import ru.company.production.service.OneCAgentService;
import ru.company.production.service.OneCReportPeriod;
import ru.company.production.service.OneCReportService;

import java.time.LocalDate;

/**
 * Каталог отчётов 1С в модуле администрирования.
 *
 * Здесь администратор говорит программе, как в 1С называются отчёты,
 * которыми пользуются диспетчер и контролёр: «1 znp», «приход» и всё,
 * что появится потом. Название — единственный, что видит оператор в
 * списке выбора, и оно обязано совпадать с сохранённым отчётом в 1С;
 * разбор же выбирается по виду данных, а не по названию.
 *
 * Правка — POST: каталог читает страница диспетчера в момент вставки, и
 * изменение списка GET-ом осело бы в истории браузера и в кэше так, что
 * «обновить страницу» вернуло бы старое название.
 */
@Controller
@RequestMapping("/admin/1c/reports")
@RequiredArgsConstructor
public class AdminOneCReportsController {

    private final OneCReportService reportService;

    private final OneCAgentService agentService;

    private final OneCAgentProperties agentProperties;

    /** Список каталога и форма нового отчёта. */
    @GetMapping({"", "/"})
    public String index(Model model) {

        model.addAttribute("activePage", "oneCReports");
        model.addAttribute("reports", reportService.all());
        model.addAttribute("kinds", OneCReportKind.values());
        model.addAttribute("oneCAgentEnabled", agentProperties.isReady());

        return "admin/1c-reports";
    }

    /**
     * Дерево элементов окна 1С для настройки пути в меню.
     *
     * Названия пунктов меню в разных базах 1С не совпадают, и угадывать
     * их бессмысленно. Администратор снимает дерево прямо отсюда и
     * переносит названия в поле пути, не заходя в консоль.
     */
    @PostMapping("/ui")
    public String tree(
            @RequestParam(name = "title", required = false) String title,
            RedirectAttributes redirectAttributes
    ) {
        try {
            String tree = agentService.fetchTree(title);

            redirectAttributes.addFlashAttribute("agentTree", tree);
            redirectAttributes.addFlashAttribute("agentTreeTitle", title);
        } catch (IllegalArgumentException | IllegalStateException exception) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", exception.getMessage());
        }

        return "redirect:/admin/1c/reports";
    }

    /**
     * Проверка строки каталога на машине с 1С.
     *
     * Агент проходит тот же путь, что и при загрузке данных: меню,
     * период, восстановление настройки, кнопка формирования. Данные не
     * копируются — отчёт остаётся открытым в 1С.
     *
     * Без этой кнопки ошибка в пути меню или названии настройки
     * обнаруживалась бы только при загрузке, когда диспетчер уже ждёт
     * список позиций. Здесь администратор видит результат сразу, а
     * заголовок открытого окна показывает, что попадёт в поле
     * «название отчёта».
     */
    @PostMapping("/{id}/check")
    public String check(
            @PathVariable("id") Long id,
            RedirectAttributes redirectAttributes
    ) {
        OneCReport report;

        try {
            report = reportService.reportOf(id);
        } catch (IllegalArgumentException exception) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", exception.getMessage());
            return "redirect:/admin/1c/reports";
        }

        String[] period = OneCReportPeriod.resolve(
                report.getPeriodRule(), LocalDate.now());

        try {
            String opened = agentService.openReport(
                    report.getTitle(),
                    report.getMenuPath(),
                    report.getFormAction(),
                    report.getSetupChoice(),
                    period == null ? null : period[0],
                    period == null ? null : period[1]);

            redirectAttributes.addFlashAttribute("successMessage",
                    "Отчёт «" + report.getTitle() + "» открыт в 1С. "
                            + "Заголовок окна: " + opened
                            + (period == null ? "" : ". Период: "
                            + period[0] + " — " + period[1]));
        } catch (IllegalArgumentException | IllegalStateException exception) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", "Проверка отчёта «" + report.getTitle()
                            + "» не удалась: " + exception.getMessage());
        }

        return "redirect:/admin/1c/reports";
    }

    /** Новый отчёт: название, разбор, шаги открытия и период. */    @PostMapping
    public String create(
            @RequestParam(name = "code", required = false) String code,
            @RequestParam(name = "title") String title,
            @RequestParam(name = "parserKind") String parserKind,
            @RequestParam(name = "hint", required = false) String hint,
            @RequestParam(name = "menuPath", required = false) String menuPath,
            @RequestParam(name = "formAction", required = false)
            String formAction,
            @RequestParam(name = "setupChoice", required = false)
            String setupChoice,
            @RequestParam(name = "periodRule", required = false)
            String periodRule,
            @RequestParam(name = "sortNo", required = false) String sortNo,
            @RequestParam(name = "enabled", required = false)
            String enabledFlag,
            RedirectAttributes redirectAttributes
    ) {
        try {
            reportService.create(new OneCReportForm(code, title, parserKind,
                    hint, menuPath, formAction, setupChoice, periodRule,
                    sortNo, enabledFlag != null));

            redirectAttributes.addFlashAttribute("successMessage",
                    "Отчёт «" + title.trim() + "» добавлен в каталог");
        } catch (IllegalArgumentException exception) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", exception.getMessage());
        }

        return "redirect:/admin/1c/reports";
    }

    /** Правка строки каталога: название, шаги открытия и видимость. */
    @PostMapping("/{id}")
    public String update(
            @PathVariable("id") Long id,
            @RequestParam(name = "title") String title,
            @RequestParam(name = "parserKind") String parserKind,
            @RequestParam(name = "hint", required = false) String hint,
            @RequestParam(name = "menuPath", required = false) String menuPath,
            @RequestParam(name = "formAction", required = false)
            String formAction,
            @RequestParam(name = "setupChoice", required = false)
            String setupChoice,
            @RequestParam(name = "periodRule", required = false)
            String periodRule,
            @RequestParam(name = "sortNo", required = false) String sortNo,
            @RequestParam(name = "enabled", required = false)
            String enabledFlag,
            RedirectAttributes redirectAttributes
    ) {
        try {
            reportService.update(id, new OneCReportForm(null, title,
                    parserKind, hint, menuPath, formAction, setupChoice,
                    periodRule, sortNo, enabledFlag != null));

            redirectAttributes.addFlashAttribute("successMessage",
                    "Строка каталога обновлена");
        } catch (IllegalArgumentException exception) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", exception.getMessage());
        }

        return "redirect:/admin/1c/reports";
    }

    /** Показать или скрыть отчёт у диспетчера. */
    @PostMapping("/{id}/toggle")
    public String toggle(
            @PathVariable("id") Long id,
            RedirectAttributes redirectAttributes
    ) {
        try {
            reportService.toggle(id);
        } catch (IllegalArgumentException exception) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", exception.getMessage());
        }

        return "redirect:/admin/1c/reports";
    }

    /**
     * Удаление строки каталога.
     *
     * Скрывать обычно правильнее: отчёт остаётся в истории подписей
     * партий. Удаление не трогает уже занесённые партии — они подписаны
     * названием, а не ссылкой.
     */
    @PostMapping("/{id}/delete")
    public String delete(
            @PathVariable("id") Long id,
            RedirectAttributes redirectAttributes
    ) {
        try {
            reportService.delete(id);

            redirectAttributes.addFlashAttribute("successMessage",
                    "Строка удалена из каталога");
        } catch (IllegalArgumentException exception) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", exception.getMessage());
        }

        return "redirect:/admin/1c/reports";
    }
}
