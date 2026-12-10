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
import org.hibernate.annotations.CreationTimestamp;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * Строка распределения количества заявки входного контроля.
 *
 * Контролёр разбирает позицию по частям: сколько-то годно, сколько-
 * то в брак, сколько-то обратно поставщику. Направление — отдельный
 * код, а не свободный текст, потому что из него берут
 * склад-получатель документа в 1С: опечатка в направлении («в
 * изолчтор») означала бы брак, уехавший на склад.
 *
 * Строк может быть несколько на одно направление (контролёр внёс
 * дважды, не заметив), поэтому перечню нужен не один адрес, а сумма.
 */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "input_control_component_moves")
public class InputControlComponentMove {

    /** Дата в том же виде, что у перечня заявки: дд.мм.гггг. */
    private static final DateTimeFormatter DATE_FORMATTER =
            DateTimeFormatter.ofPattern("dd.MM.yyyy");

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Заявка журнала, которую разбирают по направлениям. */
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "component_id", nullable = false)
    private InputControlComponent component;

    /** Куда уходит это количество. */
    @Enumerated(EnumType.STRING)
    @Column(name = "destination", nullable = false, length = 20)
    private ComponentMoveDestination destination;

    /** Количество в единицах учёта позиции, больше нуля. */
    @Column(name = "quantity", nullable = false)
    private int quantity;

    /** Пояснение контролёра к этой части (причина брака и тому подобное). */
    @Column(name = "note", length = 500)
    private String note;

    /** Когда внесли строку: распределение — решение контролёра, а не справочник. */
    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    /** Кто внёс распределение. */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "created_by")
    private AppUser createdBy;

    /**
     * Наименование направления для перечня: без признака направлений
     * «годное / всё остальное» в таблицу попадал бы сырой код.
     *
     * {@code null}, если направление не задано (строка из данных,
     * где код убрали): перечень читает его как пустое.
     */
    public String getDestinationName() {
        return destination == null ? null : destination.getDisplayName();
    }

    /** Дата внесения в том же формате, что у даты заявки. */
    public String getFormattedCreatedAt() {
        return createdAt == null ? null : createdAt.format(DATE_FORMATTER);
    }

    /**
     * Фамилия внёсшего распределение — по тому же правилу, что
     * подпись контролёра в заявке журнала: полное имя, а если его
     * в профиле нет — имя учётной записи.
     */
    public String getCreatorName() {
        if (createdBy == null) {
            return "—";
        }

        String fullName = createdBy.getFullName();

        return fullName != null && !fullName.isBlank()
                ? fullName
                : createdBy.getUsername();
    }
}
