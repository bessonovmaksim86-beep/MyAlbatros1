package ru.company.production.controller;

import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import ru.company.production.service.AdminTechProcessChangeService;

/**
 * Раздел администратора «Техпроцесс заказа».
 *
 * Меняет техпроцесс группового или ремонтного заказа на производство,
 * когда маршрут назначен неверно, а заказ уже ведут. Раздел намеренно
 * трёхшаговый: поиск заказа, выбор маршрута (на этой же странице видно,
 * какие работы у заказа уже проведены) и предпросмотр с перечнем судеб
 * каждой операции. Выполнить смену можно только от формы предпросмотра —
 * по тому же принципу, что и очистка данных: администратор обязан увидеть
 * последствия до того, как план перестроится.
 */
@Controller
@RequestMapping("/admin/tech-process-change")
@RequiredArgsConstructor
public class AdminTechProcessChangeController {

    private final AdminTechProcessChangeService changeService;

    /** Страница поиска заказа. */
    @GetMapping({"", "/"})
    public String index(
            @RequestParam(name = "query", required = false) String query,
            Model model
    ) {
        model.addAttribute("activePage", "techProcessChange");

        model.addAttribute("query", query);
        model.addAttribute("orders", changeService.findOrders(query));

        return "admin/tech-process-change";
    }

    /** Выбор маршрута: карточка заказа, его текущие операции и список маршрутов. */
    @GetMapping("/order/{id}")
    public String choose(
            @PathVariable("id") Long id,
            Model model,
            RedirectAttributes redirectAttributes
    ) {
        model.addAttribute("activePage", "techProcessChange");

        try {
            model.addAttribute("order", changeService.findOrder(id));
            model.addAttribute("routeOptions", changeService.findRouteOptions(id));
            model.addAttribute("operations", changeService.currentOperations(id));
        } catch (
                IllegalArgumentException
                | IllegalStateException
                | EntityNotFoundException exception
        ) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage",
                    exception.getMessage()
            );

            return "redirect:/admin/tech-process-change";
        }

        return "admin/tech-process-change-order";
    }

    /** Предпросмотр: что станет с каждой операцией заказа. */
    @GetMapping("/preview")
    public String preview(
            @RequestParam("orderId") Long orderId,
            @RequestParam(name = "techProcessId", required = false) Long techProcessId,
            @RequestParam(name = "keepKitting", required = false, defaultValue = "false")
                    boolean keepKitting,
            Model model,
            RedirectAttributes redirectAttributes
    ) {
        model.addAttribute("activePage", "techProcessChange");

        try {
            model.addAttribute(
                    "preview",
                    changeService.preview(orderId, techProcessId, keepKitting)
            );
        } catch (
                IllegalArgumentException
                | IllegalStateException
                | EntityNotFoundException exception
        ) {
            /*
             * Причина относится к выбранной паре «заказ — маршрут»,
             * поэтому возврат идёт на страницу выбора, где этот выбор и
             * делали: на поиске она выглядела бы сообщением ни о чём.
             */
            redirectAttributes.addFlashAttribute(
                    "errorMessage",
                    exception.getMessage()
            );

            return "redirect:/admin/tech-process-change/order/" + orderId;
        }

        return "admin/tech-process-change-preview";
    }

    /** Смена техпроцесса заказа. */
    @PostMapping("/apply")
    public String apply(
            @RequestParam("orderId") Long orderId,
            @RequestParam(name = "techProcessId", required = false) Long techProcessId,
            @RequestParam(name = "keepKitting", required = false, defaultValue = "false")
                    boolean keepKitting,
            RedirectAttributes redirectAttributes
    ) {
        try {
            redirectAttributes.addFlashAttribute(
                    "successMessage",
                    changeService.apply(orderId, techProcessId, keepKitting)
            );
        } catch (
                IllegalArgumentException
                | IllegalStateException
                | EntityNotFoundException exception
        ) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage",
                    exception.getMessage()
            );

            return "redirect:/admin/tech-process-change/order/" + orderId;
        }

        return "redirect:/admin/tech-process-change";
    }
}
