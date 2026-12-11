package ru.company.production.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.CreationTimestamp;

import java.time.LocalDateTime;

/**
 * Строка каталога отчётов 1С: название отчёта и его разбор.
 *
 * Оператор берёт данные из сохранённых отчётов 1С по тем именам, под
 * которыми они там лежат («1 znp», «приход»). Имена меняются в 1С без
 * ведома программы, поэтому они живут в таблице, а не в коде:
 * переименование отчёта или новый отчёт оформляются администратором
 * формой, без пересборки приложения.
 *
 * {@code code} — стабильная метка строки: её не переименовывают, когда
 * правят {@code title}. Название подписывает партию в буфере, поэтому
 * старые партии остаются читаемыми даже после переименования.
 */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "onec_reports")
public class OneCReport {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Стабильная метка отчёта, например {@code znp} или {@code receipt}. */
    @Column(name = "code", nullable = false, length = 40)
    private String code;

    /** Название отчёта так, как оно сохранено в 1С. */
    @Column(name = "title", nullable = false, length = 200)
    private String title;

    /** Какой разбор применять к вставленным данным. */
    @Enumerated(EnumType.STRING)
    @Column(name = "parser_kind", nullable = false, length = 20)
    private OneCReportKind parserKind;

    /** Пояснение на экране диспетчера, если в 1С есть похожие отчёты. */
    @Column(name = "hint", length = 500)
    private String hint;

    /**
     * Путь в меню 1С, по которому агент открывает отчёт.
     *
     * Пункты разделены вертикальной чертой: {@code Отчеты|1 znp}.
     * Пусто — агент не трогает меню и копирует уже открытое окно.
     * Путь задаётся администратором, потому что в разных базах 1С
     * отчёты лежат в разных группах.
     */
    @Column(name = "menu_path", length = 500)
    private String menuPath;

    /**
     * Название кнопки формирования отчёта в окне 1С.
     *
     * Пусто — «Сформировать»: так подписана кнопка в типовых отчётах.
     * Отдельное поле нужно для отчётов с другой подписью («Обновить»,
     * «Заполнить»).
     */
    @Column(name = "form_action", length = 100)
    private String formAction;

    /**
     * Выбор сохранённой настройки отчёта: кнопка и значение через
     * {@code |}.
     *
     * Универсальный отчёт 1С открывается пустым — данные в нём появляются
     * после восстановления настройки. Агент нажимает кнопку
     * («Восстановить настройку…»), затем двойным кликом открывает строку
     * в списке («ZNP»).
     *
     * Пусто — шага нет: обычный отчёт открывается сразу готовым к
     * копированию.
     */
    @Column(name = "setup_choice", length = 200)
    private String setupChoice;

    /**
     * Правило периода отчёта: «месяц», «неделя», «-7д», «сегодня» или
     * пару дат через {@code |}.
     *
     * Даты в каталоге не хранятся: они устарели бы на следующий день,
     * и отчёт каждый раз строился бы за дату, записанную в настройку
     * 1С. Правило же программа превращает в конкретные даты в момент
     * нажатия кнопки — см. {@code OneCReportPeriod}.
     *
     * Пусто — период не трогать: отчёт строится за период из своей
     * настройки.
     */
    @Column(name = "period_rule", length = 200)
    private String periodRule;

    /** Показывать ли отчёт в выборе у диспетчера. */
    @Column(name = "enabled", nullable = false)
    private boolean enabled = true;

    /** Порядок в выпадающем списке: первым ставят ежедневный отчёт. */
    @Column(name = "sort_no", nullable = false)
    private int sortNo;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    @PrePersist
    @PreUpdate
    void touch() {
        updatedAt = LocalDateTime.now();
    }
}
