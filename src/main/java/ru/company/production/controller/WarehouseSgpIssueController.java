package ru.company.production.controller;

import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import ru.company.production.entity.AppUser;
import ru.company.production.repository.UserRepository;
import ru.company.production.service.SgpIssueService;

import java.util.List;

/**
 * Выдача позиций склада ГП в состав заказ-наряда покупателя.
 *
 * Пункт раздела «Склад ГП»: кладовщик выдаёт готовые позиции СГП на заказ
 * покупателя скопом, без привязки к конкретному изделию, — приборы к изделиям
 * привяжет цех настройки на операции сборки системы. Раздел повторяет механику
 * комплектования ячеек в групповой ЗНП: очередь заказов, экран заказа,
 * проведение списком отмеченных позиций.
 *
 * Адрес под {@code /warehouse/**}: право на него даёт правило модуля склада,
 * отдельного правила в конфигурации безопасности раздел не требует.
 *
 * Проведение идёт redirect'ом: повторный F5 не должен выдать позиции второй
 * раз (тот же приём, что у приёмки приборов).
 */
@Controller
@RequestMapping("/warehouse/sgp/issue")
@RequiredArgsConstructor
public class WarehouseSgpIssueController {

    private final SgpIssueService issueService;
    private final UserRepository userRepository;

    /** Очередь заказов, которым что-то можно выдать со склада ГП. */
    @GetMapping({"", "/"})
    public String queue(Model model) {
        model.addAttribute("activePage", "sgp-issue");
        model.addAttribute("rows", issueService.findQueue());

        return "warehouse/sgp/issue";
    }

    /** Экран выдачи заказа: его строки и свободные позиции СГП. */
    @GetMapping("/{orderId}")
    public String issuePage(
            @PathVariable("orderId") Long orderId,
            Model model,
            RedirectAttributes redirectAttributes
    ) {
        try {
            model.addAttribute("activePage", "sgp-issue");
            model.addAttribute("view", issueService.loadView(orderId));
        } catch (
                jakarta.persistence.EntityNotFoundException
                | IllegalStateException exception
        ) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", exception.getMessage());

            return "redirect:/warehouse/sgp/issue";
        }

        return "warehouse/sgp/issue-detail";
    }

    /** Проведение выдачи: отмеченные позиции входят в состав заказа. */
    @PostMapping("/{orderId}")
    public String issue(
            @PathVariable("orderId") Long orderId,
            @RequestParam(name = "stockItemIds", required = false)
                    List<Long> stockItemIds,
            Authentication authentication,
            RedirectAttributes redirectAttributes
    ) {
        try {
            AppUser user = userRepository
                    .findByUsernameIgnoreCase(authentication.getName())
                    .orElseThrow(() -> new IllegalStateException(
                            "Учётная запись сотрудника склада не найдена"
                    ));

            SgpIssueService.IssueResult result =
                    issueService.issue(orderId, stockItemIds, user);

            if (result.completed()) {
                redirectAttributes.addFlashAttribute(
                        "successMessage", result.message());
            } else {
                redirectAttributes.addFlashAttribute(
                        "errorMessage", result.message());
            }
        } catch (
                jakarta.persistence.EntityNotFoundException
                | IllegalStateException exception
        ) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", exception.getMessage());
        }

        return "redirect:/warehouse/sgp/issue/" + orderId;
    }

    /*
     * ============================================================
     * ВЫДАЧА ПРИБОРА ПОД СИСТЕМУ (КОМПЛЕКТОВАНИЕ)
     * ============================================================
     */

    /**
     * Очередь заказов, где заказана система и на складе ГП есть свободный
     * прибор.
     *
     * Отдельный маршрут, а не часть {@code /{orderId}}-очереди: выдача
     * прибора под систему — другая операция с другим итогом (позиция ждёт
     * подтверждения номера цехом настройки, а не уходит в состав заказа).
     */
    @GetMapping("/system")
    public String systemQueue(Model model) {
        model.addAttribute("activePage", "sgp-issue-system");
        model.addAttribute("rows", issueService.findSystemQueue());

        return "warehouse/sgp/issue-system";
    }

    /** Экран выдачи приборов под системы конкретного заказа. */
    @GetMapping("/system/{orderId}")
    public String systemIssuePage(
            @PathVariable("orderId") Long orderId,
            Model model,
            RedirectAttributes redirectAttributes
    ) {
        try {
            model.addAttribute("activePage", "sgp-issue-system");
            model.addAttribute("view", issueService.loadSystemView(orderId));
        } catch (
                jakarta.persistence.EntityNotFoundException
                | IllegalStateException exception
        ) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", exception.getMessage());

            return "redirect:/warehouse/sgp/issue/system";
        }

        return "warehouse/sgp/issue-system-detail";
    }

    /**
     * Проведение выдачи приборов под системы: цех настройки ещё обязан
     * подтвердить номер полученного прибора.
     */
    @PostMapping("/system/{orderId}")
    public String issueForSystem(
            @PathVariable("orderId") Long orderId,
            @RequestParam(name = "stockItemIds", required = false)
                    List<Long> stockItemIds,
            Authentication authentication,
            RedirectAttributes redirectAttributes
    ) {
        try {
            AppUser user = userRepository
                    .findByUsernameIgnoreCase(authentication.getName())
                    .orElseThrow(() -> new IllegalStateException(
                            "Учётная запись сотрудника склада не найдена"
                    ));

            SgpIssueService.IssueResult result =
                    issueService.issueForSystem(orderId, stockItemIds, user);

            if (result.completed()) {
                redirectAttributes.addFlashAttribute(
                        "successMessage", result.message());
            } else {
                redirectAttributes.addFlashAttribute(
                        "errorMessage", result.message());
            }
        } catch (
                jakarta.persistence.EntityNotFoundException
                | IllegalStateException exception
        ) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", exception.getMessage());
        }

        return "redirect:/warehouse/sgp/issue/system/" + orderId;
    }
}
