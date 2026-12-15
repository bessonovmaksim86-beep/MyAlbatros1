package ru.company.production.dto;

/**
 * Роль в списке конструктора интерфейсов.
 */
public record RoleMenuView(
        String key,
        String displayName,
        String baseRole,
        String baseRoleDisplayName,
        String moduleName,
        boolean custom,
        Long customId,
        boolean active,
        long userCount,
        boolean hasSavedMenu
) {
}
