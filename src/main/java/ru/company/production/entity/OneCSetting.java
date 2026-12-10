package ru.company.production.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * Реквизиты документа перемещения в 1С, настраиваемые из админки.
 *
 * Склады, счета учёта, подразделение и режим проведения переносятся
 * в таблицу, а не в код: их подбирают при первом же пробном
 * проведении, и правка не должна требовать пересборки приложения.
 * Значения по умолчанию заданы миграцией V115 — из типового
 * проведённого перемещения базы «Альбатрос».
 *
 * Отдельная таблица, а не настройки {@code application.yml}:
 * реквизит могут поправить без перезапуска приложения и без доступа
 * к серверу, где оно развёрнуто.
 */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "onec_settings")
public class OneCSetting {

    /** Ключ настройки, например {@code move.warehouse.from}. */
    @Id
    @Column(name = "setting_key", length = 80)
    private String key;

    /** Значение настройки. */
    @Column(name = "setting_value", length = 500)
    private String value;

    /** Когда последнее обновление произошло в таблице. */
    @Column(name = "updated_at", nullable = false, updatable = true)
    private LocalDateTime updatedAt;

    @PrePersist
    @PreUpdate
    void touch() {
        if (updatedAt == null) {
            updatedAt = LocalDateTime.now();
        }
    }
}
