package ru.company.production.dto;

/**
 * Пункт каталога в конструкторе интерфейсов.
 */
public record MenuCatalogItemView(
        String key,
        String label,
        String displayLabel,
        String url,
        String module,
        String moduleTitle,
        String section,
        String icon
) {
}
