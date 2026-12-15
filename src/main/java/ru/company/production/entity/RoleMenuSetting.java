package ru.company.production.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * Признак того, что для роли меню настроено администратором.
 *
 * Нужен, чтобы отличить «меню не настраивали» (рисуется шаблон
 * модуля) от «настроили и убрали все пункты» (меню пустое).
 */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "role_menu_settings")
public class RoleMenuSetting {

    @Id
    @Column(name = "role_key", length = 120)
    private String roleKey;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;
}
