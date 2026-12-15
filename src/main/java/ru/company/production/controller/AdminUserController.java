package ru.company.production.controller;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.validation.BindingResult;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import ru.company.production.dto.CreateUserForm;
import ru.company.production.entity.AppUser;
import ru.company.production.entity.Role;
import ru.company.production.entity.RoleUser;
import ru.company.production.repository.OrganizationUnitRepository;
import ru.company.production.repository.ProductionServiceRepository;
import ru.company.production.service.AdminUserService;
import ru.company.production.service.PasswordGenerator;
import ru.company.production.service.RoleMenuService;

import java.util.Map;

@Controller
@RequestMapping("/admin/users")
@RequiredArgsConstructor
public class AdminUserController {

    private final AdminUserService userService;
    private final PasswordGenerator passwordGenerator;

    private final OrganizationUnitRepository unitRepository;
    private final ProductionServiceRepository serviceRepository;
    private final RoleMenuService roleMenuService;

    @GetMapping
    public String page(Model model) {
        if (!model.containsAttribute("form")) {
            model.addAttribute(
                    "form",
                    new CreateUserForm()
            );
        }

        fillModel(model);

        return "admin/users";
    }

    @GetMapping("/suggest-login")
    @ResponseBody
    public Map<String, String> suggestLogin(
            @RequestParam(name = "fullName", defaultValue = "") String fullName
    ) {
        return Map.of(
                "login",
                userService.suggestLogin(fullName)
        );
    }

    @GetMapping("/generate-password")
    @ResponseBody
    public Map<String, String> generatePassword() {
        return Map.of(
                "password",
                passwordGenerator.generate()
        );
    }

    /*
     * Пароль отдаётся только по явному запросу администратора,
     * а не вместе со всем списком пользователей.
     */
    @GetMapping("/{id}/password")
    @ResponseBody
    public Map<String, String> password(@PathVariable("id") Long id) {
        try {
            return Map.of(
                    "password",
                    userService.revealPassword(id)
            );

        } catch (IllegalArgumentException exception) {
            return Map.of(
                    "password",
                    exception.getMessage()
            );
        }
    }

    @PostMapping
    public String create(
            @Valid @ModelAttribute("form") CreateUserForm form,
            BindingResult bindingResult,
            Model model,
            RedirectAttributes redirectAttributes
    ) {
        if (!bindingResult.hasErrors()) {
            try {
                AppUser created = userService.create(form);

                redirectAttributes.addFlashAttribute(
                        "successMessage",
                        "Пользователь создан. Логин: "
                                + created.getUsername()
                );

                return "redirect:/admin/users";

            } catch (IllegalArgumentException exception) {
                bindingResult.reject(
                        "create",
                        exception.getMessage()
                );
            }
        }

        fillModel(model);

        return "admin/users";
    }

    /*
     * Учётную запись отключают, а не удаляют: на неё ссылаются
     * заказы, ЗНП и приходные партии, поэтому физическое удаление
     * запрещено ограничениями внешних ключей.
     */
    @PostMapping("/{id}/deactivate")
    public String deactivate(
            @PathVariable("id") Long id,
            Authentication authentication,
            RedirectAttributes redirectAttributes
    ) {
        try {
            userService.deactivate(
                    id,
                    authentication.getName()
            );

            redirectAttributes.addFlashAttribute(
                    "successMessage",
                    "Учётная запись отключена"
            );

        } catch (IllegalArgumentException exception) {
            redirectAttributes.addFlashAttribute(
                    "error",
                    exception.getMessage()
            );
        }

        return "redirect:/admin/users";
    }

    @GetMapping("/{id}/edit")
    public String edit(
            @PathVariable("id") Long id,
            Model model
    ) {
        try {
            model.addAttribute("editUser", userService.findForEdit(id));
            fillModel(model);

            return "admin/user-edit";

        } catch (IllegalArgumentException exception) {
            return "redirect:/admin/users";
        }
    }

    @PostMapping("/{id}/update")
    public String update(
            @PathVariable("id") Long id,
            @RequestParam(name = "serviceId", required = false) Long serviceId,
            @RequestParam(name = "organizationUnitId", required = false)
            Long organizationUnitId,
            @RequestParam(name = "roleUser", required = false) RoleUser roleUser,
            @RequestParam(name = "customRoleId", required = false)
            Long customRoleId,
            RedirectAttributes redirectAttributes
    ) {
        try {
            userService.updateAssignment(
                    id,
                    serviceId,
                    organizationUnitId,
                    roleUser,
                    customRoleId
            );

            redirectAttributes.addFlashAttribute(
                    "success",
                    "Привязка пользователя сохранена"
            );

        } catch (IllegalArgumentException exception) {
            redirectAttributes.addFlashAttribute(
                    "error",
                    exception.getMessage()
            );
        }

        return "redirect:/admin/users";
    }

    private void fillModel(Model model) {
        model.addAttribute(
                "users",
                userService.findAll()
        );

        model.addAttribute(
                "roles",
                Role.values()
        );

        model.addAttribute(
                "userTypes",
                RoleUser.values()
        );

        model.addAttribute(
                "services",
                serviceRepository
                        .findAllByActiveTrueOrderByCodeAsc()
        );

        model.addAttribute(
                "organizationUnits",
                unitRepository
                        .findAllByActiveTrueOrderByNameAsc()
        );

        model.addAttribute(
                "customRoles",
                roleMenuService.activeCustomRoles()
        );
    }
}
