package ru.company.production.dto;

import java.util.List;

/**
 * Конфигурация меню, которая передаётся в интерфейс роли.
 */
public record RoleMenuConfig(
        boolean custom,
        List<RoleMenuConfigItem> items
) {
}
