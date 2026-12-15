package ru.company.production.dto;

public record RoleMenuConfigItem(
        String key,
        String label,
        String url,
        String icon,
        String group
) {
}
