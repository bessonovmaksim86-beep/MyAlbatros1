package ru.company.production.controller;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import ru.company.production.dto.MenuSaveItem;
import ru.company.production.entity.Role;
import ru.company.production.service.MenuCatalog;
import ru.company.production.service.RoleMenuService;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Раздел администратора «Работа с интерфейсами»: список ролей и
 * конструктор бокового меню каждой роли.
 */
@Controller
@RequestMapping("/admin/interfaces")
@RequiredArgsConstructor
public class AdminInterfaceController {

    private final RoleMenuService roleMenuService;
    private final ObjectMapper objectMapper;

    @GetMapping
    public String page(
            @RequestParam(name = "role", required = false) String roleKey,
            Model model
    ) {
        model.addAttribute("activePage", "interfaces");

        var roles = roleMenuService.roles();

        String selected = null;

        if (roleKey != null && !roleKey.isBlank()) {
            selected = roles.stream()
                    .anyMatch(role -> role.key().equals(roleKey))
                    ? roleKey
                    : null;
        }

        if (selected == null && !roles.isEmpty()) {
            selected = roles.get(0).key();
        }

        model.addAttribute("roles", roles);
        model.addAttribute("selectedRoleKey", selected);
        model.addAttribute(
                "menuItems",
                selected == null ? List.of() : roleMenuService.itemsForRole(selected)
        );
        model.addAttribute("catalog", catalogItems());
        model.addAttribute("catalogModules", MenuCatalog.modules());
        model.addAttribute(
                "hasSavedMenu",
                selected != null && roleMenuService.hasSavedMenu(selected)
        );
        model.addAttribute("baseRoles", baseRoles());

        return "admin/interfaces";
    }

    @PostMapping("/menu")
    public String saveMenu(
            @RequestParam("roleKey") String roleKey,
            @RequestParam("payload") String payload,
            RedirectAttributes redirectAttributes
    ) {
        try {
            List<MenuSaveItem> items = objectMapper.readValue(
                    payload,
                    new TypeReference<List<MenuSaveItem>>() {
                    }
            );

            roleMenuService.saveMenu(roleKey, items);

            redirectAttributes.addFlashAttribute(
                    "successMessage",
                    "Меню роли сохранено"
            );

        } catch (IllegalArgumentException exception) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage",
                    exception.getMessage()
            );

        } catch (Exception exception) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage",
                    "Не удалось разобрать состав меню"
            );
        }

        return redirect(roleKey);
    }

    @PostMapping("/reset")
    public String resetMenu(
            @RequestParam("roleKey") String roleKey,
            RedirectAttributes redirectAttributes
    ) {
        try {
            roleMenuService.resetMenu(roleKey);

            redirectAttributes.addFlashAttribute(
                    "successMessage",
                    "Меню сброшено к стандартному"
            );

        } catch (IllegalArgumentException exception) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage",
                    exception.getMessage()
            );
        }

        return redirect(roleKey);
    }

    @PostMapping("/roles")
    public String createRole(
            @RequestParam("name") String name,
            @RequestParam("baseRole") String baseRole,
            RedirectAttributes redirectAttributes
    ) {
        try {
            Role base = Role.valueOf(baseRole);

            var created = roleMenuService.createCustomRole(name, base);

            redirectAttributes.addFlashAttribute(
                    "successMessage",
                    "Роль «" + created.getName() + "» создана"
            );
            redirectAttributes.addFlashAttribute(
                    "selectedRoleKey",
                    RoleMenuService.CUSTOM_PREFIX + created.getId()
            );

        } catch (IllegalArgumentException exception) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage",
                    exception.getMessage()
            );

        } catch (Exception exception) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage",
                    "Не удалось создать роль"
            );
        }

        return "redirect:/admin/interfaces";
    }

    @PostMapping("/roles/{id}/delete")
    public String deleteRole(
            @PathVariable("id") Long id,
            RedirectAttributes redirectAttributes
    ) {
        try {
            roleMenuService.deleteCustomRole(id);

            redirectAttributes.addFlashAttribute(
                    "successMessage",
                    "Роль удалена"
            );

        } catch (IllegalArgumentException exception) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage",
                    exception.getMessage()
            );
        }

        return "redirect:/admin/interfaces";
    }

    private String redirect(String roleKey) {
        return "redirect:/admin/interfaces?role="
                + URLEncoder.encode(
                        roleKey == null ? "" : roleKey,
                        StandardCharsets.UTF_8
                );
    }

    private Role[] baseRoles() {
        return java.util.Arrays.stream(Role.values())
                .filter(role -> role != Role.ADMIN)
                .toArray(Role[]::new);
    }

    /**
     * Пункты каталога с подписью, в которой всегда указан интерфейс
     * (модуль): одинаковые названия пунктов разных отделов
     * различаются пометкой в скобках.
     */
    private List<ru.company.production.dto.MenuCatalogItemView> catalogItems() {
        return MenuCatalog.items().stream()
                .map(item -> {
                    String moduleTitle = MenuCatalog.moduleTitle(item.module());

                    return new ru.company.production.dto.MenuCatalogItemView(
                            item.key(),
                            item.label(),
                            item.label() + " (" + moduleTitle + ")",
                            item.url(),
                            item.module(),
                            moduleTitle,
                            item.section(),
                            item.icon()
                    );
                })
                .toList();
    }
}
