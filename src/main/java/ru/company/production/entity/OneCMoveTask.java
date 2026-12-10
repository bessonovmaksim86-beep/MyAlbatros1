package ru.company.production.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * История оформления перемещения комплектующих в 1С.
 *
 * Каждая попытка распределения оставляет задачу: текст payload уже
 * собран, статус показывает, до какого этапа обработано, и есть
 * пояснение, если не удалось. Без истории «я это оформлял»
 * отличалось бы от «надо оформить ещё раз», а повторный документ
 * в 1С — ошибка, которую видно только при инвентаризации.
 *
 * payload хранит готовый текст для вставки в табличную часть
 * перемещения. Буфер обмена живёт секунды и принадлежит одному
 * человеку; здесь лежит тот же текст, чтобы документ можно было
 * восстановить, не пересобирая распределение.
 */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "onec_move_tasks")
public class OneCMoveTask {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Компонент — источник задачи (заявка входного контроля). */
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "component_id", nullable = false)
    private InputControlComponent component;

    /** Направление задачи: от него берут склад-получатель документа. */
    @Enumerated(EnumType.STRING)
    @Column(name = "destination", nullable = false, length = 20)
    private ComponentMoveDestination destination;

    /** Количество направления на момент формирования. Хранится копией, а не читается из распределения: распределение правят после оформления, а документ уже ушёл с конкретным числом. */
    @Column(name = "quantity", nullable = false)
    private int quantity;

    /** Наименование склада отправителя, подставленное в документ. */
    @Column(name = "warehouse_from", length = 255)
    private String warehouseFrom;

    /** Наименование склада получателя, подставленное в документ. */
    @Column(name = "warehouse_to", length = 255)
    private String warehouseTo;

    /** Проводить документ (записать с проводкой) или только сформировать. */
    @Column(name = "post_document", nullable = false)
    private boolean postDocument;

    /** Готовый текст для вставки в табличную часть перемещения. */
    @Column(name = "payload", columnDefinition = "TEXT")
    private String payload;

    /**
     * Статус обработки. Список закрытый: FORMED — сформировано и
     * передано контролёру; COPIED — контрольный пользователь забрал
     * текст из буфера; CONFIRMED — подтверждено, что документ в 1С
     * создан; ERROR — не удалось сформировать.
     */
    @Column(name = "status", nullable = false, length = 20)
    private String status = "FORMED";

    /** Пояснение при ошибке формирования. */
    @Column(name = "error_note", length = 1000)
    private String errorNote;

    /** Когда задачу создали. */
    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    /** Кто создал задачу. */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "created_by")
    private AppUser createdBy;

    /** Когда контролёр подтвердил, что документ в 1С создан. */
    @Column(name = "confirmed_at")
    private LocalDateTime confirmedAt;

    /** Отображаемое имя направления для перечень. */
    public String getDestinationName() {
        return destination == null ? null : destination.getDisplayName();
    }

    /** Номер задачи в человекочитаемом виде. */
    public String getLabel() {
        return "Задача перемещения в 1С #" + id;
    }
}
