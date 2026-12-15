package ru.company.production.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * Пункт сохранённого меню роли.
 *
 * role_key — либо имя перечисления Role, либо "CUSTOM:<id>" для
 * роли из справочника custom_roles. item_key — ключ пункта из
 * каталога MenuCatalog; подпись, адрес и иконка берутся оттуда,
 * чтобы переименование пункта в каталоге не ломало настройку.
 */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(
        name = "role_menu_items",
        uniqueConstraints = {
                @UniqueConstraint(
                        name = "uk_role_menu_item",
                        columnNames = {
                                "role_key",
                                "item_key"
                        }
                )
        }
)
public class RoleMenuItem {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "role_key", nullable = false, length = 120)
    private String roleKey;

    @Column(name = "item_key", nullable = false, length = 120)
    private String itemKey;

    @Column(name = "group_title", length = 255)
    private String groupTitle;

    @Column(name = "sort_order", nullable = false)
    private int sortOrder;
}
