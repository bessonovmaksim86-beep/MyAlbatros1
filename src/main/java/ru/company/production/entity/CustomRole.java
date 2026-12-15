package ru.company.production.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.CreationTimestamp;

import java.time.LocalDateTime;

/**
 * Новая роль, заведённая администратором в конструкторе интерфейсов.
 *
 * Права и модуль наследуются от базовой роли (перечисление Role),
 * а собственное меню настраивается в role_menu_items под ключом
 * "CUSTOM:<id>".
 */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(
        name = "custom_roles",
        uniqueConstraints = {
                @UniqueConstraint(
                        name = "uk_custom_role_code",
                        columnNames = "code"
                ),
                @UniqueConstraint(
                        name = "uk_custom_role_name",
                        columnNames = "name"
                )
        }
)
public class CustomRole {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 50)
    private String code;

    @Column(nullable = false, length = 255)
    private String name;

    @Enumerated(EnumType.STRING)
    @Column(name = "base_role", nullable = false, length = 50)
    private Role baseRole;

    @Column(nullable = false)
    private boolean active = true;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;
}
