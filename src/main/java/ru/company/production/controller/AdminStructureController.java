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
import ru.company.production.service.AdminStructureService;

/**
 * Раздел администратора «Службы и отделы»: создание служб, отделов
 * с привязкой к службе и снятие их с работы.
 */
@Controller
@RequestMapping("/admin/structure")
@RequiredArgsConstructor
public class AdminStructureController {

    private final AdminStructureService structureService;

    @GetMapping
    public String page(Model model) {
        model.addAttribute("activePage", "structure");
        model.addAttribute("services", structureService.services());
        model.addAttribute("units", structureService.units());

        return "admin/structure";
    }

    @PostMapping("/services")
    public String createService(
            @RequestParam("code") String code,
            @RequestParam("name") String name,
            RedirectAttributes redirectAttributes
    ) {
        try {
            var service = structureService.createService(code, name);

            redirectAttributes.addFlashAttribute(
                    "successMessage",
                    "Служба «" + service.getName() + "» создана"
            );

        } catch (IllegalArgumentException exception) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage",
                    exception.getMessage()
            );
        }

        return "redirect:/admin/structure";
    }

    @PostMapping("/services/{id}/toggle")
    public String toggleService(
            @PathVariable("id") Long id,
            RedirectAttributes redirectAttributes
    ) {
        toggle(redirectAttributes, () -> {
            structureService.toggleService(id);
            return "Служба обновлена";
        });

        return "redirect:/admin/structure";
    }

    @PostMapping("/units")
    public String createUnit(
            @RequestParam("code") String code,
            @RequestParam("name") String name,
            @RequestParam("serviceId") Long serviceId,
            RedirectAttributes redirectAttributes
    ) {
        try {
            var unit = structureService.createUnit(code, name, serviceId);

            redirectAttributes.addFlashAttribute(
                    "successMessage",
                    "Отдел «" + unit.getName() + "» создан"
            );

        } catch (IllegalArgumentException exception) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage",
                    exception.getMessage()
            );
        }

        return "redirect:/admin/structure";
    }

    @PostMapping("/units/{id}/toggle")
    public String toggleUnit(
            @PathVariable("id") Long id,
            RedirectAttributes redirectAttributes
    ) {
        toggle(redirectAttributes, () -> {
            structureService.toggleUnit(id);
            return "Отдел обновлён";
        });

        return "redirect:/admin/structure";
    }

    private void toggle(
            RedirectAttributes redirectAttributes,
            java.util.function.Supplier<String> action
    ) {
        try {
            redirectAttributes.addFlashAttribute(
                    "successMessage",
                    action.get()
            );

        } catch (IllegalArgumentException exception) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage",
                    exception.getMessage()
            );
        }
    }
}
