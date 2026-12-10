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

import java.time.LocalDateTime;

/**
 * Группа брака: ячейки, у которых одна причина и один дальнейший
 * исход.
 *
 * Партию бракуют частями: часть ячеек возвращают поставщику по одному
 * дефекту, часть оставляют в изоляторе брака по другому. Одна причина
 * и одно решение на всю карточку такую партию описать не могут —
 * контролёр был бы вынужден выбирать меньшее зло и терять часть
 * информации о дефектах.
 *
 * Группа — не справочник, а часть проверки: карточка удаляет свои
 * группы вместе с собой, поэтому связь смотрит на карточку, а не
 * наоборот.
 */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "input_control_defect_groups")
public class InputControlDefectGroup {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(
            fetch = FetchType.LAZY,
            optional = false
    )
    @JoinColumn(
            name = "card_id",
            nullable = false,
            foreignKey = @ForeignKey(
                    name = "fk_input_control_group_card"
            )
    )
    private InputControlCard card;

    /** Исход для ячеек группы: изолятор брака либо возврат поставщику. */
    @Enumerated(EnumType.STRING)
    @Column(name = "decision", nullable = false, length = 30)
    private InputControlDecision decision;

    /** Брак признан по всей партии — отдельные номера не вводят. */
    @Column(name = "defect_all", nullable = false)
    private boolean defectAll;

    /**
     * Окончательный брак (V114): позиция больше ни в какой работе не
     * участвует.
     *
     * Отличается от обычного перемещения в изолятор не маршрутом —
     * ячейка так же уходит в изолятор, — а пометкой: её не ремонтируют
     * и не ждут по ней решения. Отметка живёт на группе, потому что
     * окончательность относится именно к этим номерам и этой причине.
     */
    @Column(name = "final_scrap", nullable = false)
    private boolean finalScrap;

    /**
     * Примечание группы (V114): у окончательного брака здесь стоит
     * «ОКОНЧАТЕЛЬНЫЙ БРАК!!!» и указанная причина.
     *
     * Хранится строкой, а не собирается из цепочки причин: текст
     * пометки — то, что контролёр увидел на экране, и пересобирать его
     * из справочника значило бы показывать не то, что было записано.
     */
    @Column(name = "note", length = 1200)
    private String note;

    /**
     * Место, куда группа легла в изоляторе брака (V117): стеллаж, полка.
     *
     * Реквизит тот же, что у перемещения на склад (V113), поэтому и
     * длина колонки та же: перечень изолятора показывает одну колонку
     * «Место», а не две похожие. Хранится у группы, а не у ячейки:
     * партию бракуют частями, и место решают для группы целиком —
     * одна позиция в ней или пять, лежат они вместе.
     *
     * Пусто у возврата поставщику (ячейку не кладут на хранение) и у
     * карточек, закрытых до появления поля.
     */
    @Column(name = "place", length = 50)
    private String place;

    /** Порядок групп на экране: дефекты перечисляют сверху вниз. */
    @Column(name = "sort_order", nullable = false)
    private int sortOrder = 1;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    /** Подпись решения — для перечня групп в закрытой карточке. */
    @Transient
    public String getDecisionLabel() {
        return decision == null ? "не выбрано" : decision.getDisplayName();
    }

    /** Модификатор CSS-класса подписи решения. */
    @Transient
    public String getDecisionBadgeClass() {
        return decision == null ? "draft" : decision.getBadgeClass();
    }

    /**
     * Место для перечней и карточки: пустое значение читается
     * прочерком, как и в перечне перемещений (V113).
     */
    @Transient
    public String getPlaceLabel() {
        return place == null || place.isBlank() ? "—" : place;
    }
}
