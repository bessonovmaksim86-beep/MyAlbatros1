package ru.company.production.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.ForeignKey;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.CreationTimestamp;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * Необработанная строка ЗНП из выгрузки 1С.
 *
 * Хранится до момента обработки диспетчером: выбор типа (групповой /
 * производственный), привязка к ЗП/датчику и перемещение в
 * обработанный список.
 *
 * Иерархия восстанавливается через parent_row_id: если у ЗНП есть
 * родитель в файле, создаётся связь к строке буфера родителя.
 */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "znp_import_rows")
public class ZnpImportRow {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /* Партия загрузки (имя файла + дата/время): нужно для разделения
       нескольких загрузок и отмены одной из них. */
    @Column(name = "batch_key", nullable = false, length = 100)
    private String batchKey;

    @Column(name = "source_file", length = 255)
    private String sourceFile;

    @Column(name = "line_no", nullable = false)
    private int lineNo;

    @Column(name = "order_number", nullable = false, length = 50)
    private String orderNumber;

    @Column(name = "parent_number", length = 50)
    private String parentNumber;

    /*
     * Ссылка на строку буфера родителя (если в файле указана цепочка
     * подчинённости). null — верхний уровень (родителя нет).
     */
    @ManyToOne(fetch = FetchType.LAZY, optional = true)
    @JoinColumn(
            name = "parent_row_id",
            foreignKey = @ForeignKey(name = "fk_znp_import_parent")
    )
    private ZnpImportRow parentRow;

    @Column(name = "product_label", length = 500)
    private String productLabel; /* Спецификация / изделие */

    @Column(name = "change_label", length = 200)
    private String changeLabel; /* Изм.7 и т.п. */

    @Column(name = "extra_label", length = 200)
    private String extraLabel; /* Доп. описание / "Подсборка ЯК10..." */

    /* Количество из колонки «Приход»: тот же DECIMAL(15,3), что у
       заказа на производство (V16) — единицы учёта дробные. */
    @Column(name = "quantity", precision = 15, scale = 3)
    private BigDecimal quantity;

    /* Вид ЗНП: UNKNOWN / PRODUCTION / GROUP */
    @Enumerated(EnumType.STRING)
    @Column(name = "kind", nullable = false, length = 20)
    private ZnpImportKind kind;

    /* Автопризнак группового: quantity > 1 или есть hint "Подсборка..." */
    @Column(name = "group_suggested", nullable = false)
    private boolean groupSuggested;

    /* Статус: PENDING (необработанная), DONE (обработана), SKIPPED (пропущена) */
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private ZnpImportStatus status;

    /* Ссылка на созданный заказ на производство (для производственного ЗНП) */
    @ManyToOne(fetch = FetchType.LAZY, optional = true)
    @JoinColumn(
            name = "production_order_id",
            foreignKey = @ForeignKey(name = "fk_znp_import_created_order")
    )
    private ProductionOrder productionOrder;

    /* Примечание диспетчера при обработке */
    @Column(name = "note", length = 2000)
    private String note;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "processed_at")
    private LocalDateTime processedAt;

    /* ---- Вспомогательные поля (только чтение) ---- */

    @Transient
    public String getDisplayLabel() {
        return orderNumber + " → " +
                (parentNumber != null ? parentNumber : "верхний") + " | " +
                (kind != null ? kind.getDisplayName() : "—") + " | " +
                (quantity != null ? quantity.stripTrailingZeros().toPlainString() : "—");
    }

    @Transient
    public boolean isRoot() {
        return parentNumber == null || parentNumber.isBlank();
    }

    @Transient
    public String getKindDisplayName() {
        return kind == null ? "—" : kind.getDisplayName();
    }

    @Transient
    public String getStatusDisplayName() {
        return status == null ? "—" : status.getDisplayName();
    }

    @Transient
    public boolean needsZpAssignment() {
        return ZnpImportKind.PRODUCTION.equals(kind);
    }

    @Transient
    public boolean isGroupKind() {
        return ZnpImportKind.GROUP.equals(kind);
    }
}
