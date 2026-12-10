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
import ru.company.production.entity.OneCReportKind;
import ru.company.production.service.OneCReportService;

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

    /** Список каталога и форма нового отчёта. */
    @GetMapping({"", "/"})
    public String index(Model model) {

        model.addAttribute("activePage", "oneCReports");
        model.addAttribute("reports", reportService.all());
        model.addAttribute("kinds", OneCReportKind.values());

        return "admin/1c-reports";
    }

    /** Новый отчёт: название, разбор, пояснение и порядок. */
    @PostMapping
    public String create(
            @RequestParam(name = "code", required = false) String code,
            @RequestParam(name = "title") String title,
            @RequestParam(name = "parserKind") String parserKind,
            @RequestParam(name = "hint", required = false) String hint,
            @RequestParam(name = "sortNo", required = false) String sortNo,
            @RequestParam(name = "enabled", required = false)
            String enabledFlag,
            RedirectAttributes redirectAttributes
    ) {
        try {
            reportService.create(code, title, parserKind, hint, sortNo,
                    enabledFlag != null);

            redirectAttributes.addFlashAttribute("successMessage",
                    "Отчёт «" + title.trim() + "» добавлен в каталог");
        } catch (IllegalArgumentException exception) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", exception.getMessage());
        }

        return "redirect:/admin/1c/reports";
    }

    /** Правка строки каталога: название и видимость. */
    @PostMapping("/{id}")
    public String update(
            @PathVariable("id") Long id,
            @RequestParam(name = "title") String title,
            @RequestParam(name = "parserKind") String parserKind,
            @RequestParam(name = "hint", required = false) String hint,
            @RequestParam(name = "sortNo", required = false) String sortNo,
            @RequestParam(name = "enabled", required = false)
            String enabledFlag,
            RedirectAttributes redirectAttributes
    ) {
        try {
            reportService.update(id, title, parserKind, hint, sortNo,
                    enabledFlag != null);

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
