package ru.company.production.dto;

/**
 * Пункт меню роли для отображения в конструкторе.
 */
public record RoleMenuItemView(
        String key,
        String label,
        String url,
        String module,
        String moduleTitle,
        String section,
        String icon,
        String groupTitle
) {
}
