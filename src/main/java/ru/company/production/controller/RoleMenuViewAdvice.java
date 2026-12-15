package ru.company.production.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ModelAttribute;
import ru.company.production.dto.RoleMenuConfig;
import ru.company.production.entity.AppUser;
import ru.company.production.entity.Role;
import ru.company.production.repository.UserRepository;
import ru.company.production.service.RoleMenuService;

/**
 * Передаёт во все страницы настроенное администратором меню роли.
 *
 * Скрипт role-menu.js применяет его к боковому меню модуля: скрывает
 * пункты, которых нет в настройке, добавляет недостающие и меняет
 * порядок. Если для роли настройки нет, атрибут не заполняется и
 * шаблон рисует стандартное меню.
 */
@ControllerAdvice
@RequiredArgsConstructor
public class RoleMenuViewAdvice {

    private final UserRepository userRepository;
    private final RoleMenuService roleMenuService;
    private final ObjectMapper objectMapper;

    @ModelAttribute
    public void addRoleMenuConfig(
            Authentication authentication,
            Model model
    ) {
        if (authentication == null
                || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            return;
        }

        AppUser user = userRepository
                .findWithUnitsByUsernameIgnoreCase(authentication.getName())
                .orElse(null);

        if (user == null
                || !user.isActive()
                || user.getRole() == Role.ADMIN) {
            return;
        }

        RoleMenuConfig config = roleMenuService.configForUser(user);

        if (config == null) {
            return;
        }

        try {
            model.addAttribute(
                    "roleMenuConfigJson",
                    objectMapper.writeValueAsString(config)
            );
        } catch (Exception ignored) {
            // Без сериализации интерфейс просто покажет стандартное меню.
        }
    }
}
