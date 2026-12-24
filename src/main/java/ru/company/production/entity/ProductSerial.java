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
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.CreationTimestamp;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * Серийный номер изделия в реестре.
 *
 * Реестр один на все типы изделий. Порядок нумерации задан не типом,
 * а областью (numbering_key):
 *
 *     888800122 → 888800123   прибор, ячейка, система — ряд своего
 *                             классификатора
 *
 *     119200111 → 119400112   датчик — ряд рода (sensor_catalog),
 *                             общий для всех классификаторов рода
 *
 * Полный номер изделия = 4 цифры кода классификатора + 5 цифр серии:
 *
 *     1212 (код) + 00022 (серия) → 121200022
 *
 * В базе серия хранится числом (22), пять знаков добавляются при выводе.
 */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(
        name = "product_serials",
        uniqueConstraints = @UniqueConstraint(
                name = "uk_product_serial_numbering",
                columnNames = {"numbering_key", "serial"}
        )
)
public class ProductSerial {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /* Тип изделия: определяет, что считается областью нумерации. */
    @Enumerated(EnumType.STRING)
    @Column(name = "product_type", nullable = false, length = 20)
    private ProductType productType;

    /* Порядковый номер в пределах области нумерации: 1..99999. */
    @Column(name = "serial", nullable = false)
    private int serial;

    /* Изделие, для которого выдан номер — даёт 4-значный префикс. */
    @ManyToOne(
            fetch = FetchType.LAZY,
            optional = false
    )
    @JoinColumn(
            name = "product_classifier_id",
            nullable = false,
            foreignKey = @ForeignKey(
                    name = "fk_product_serial_classifier"
            )
    )
    private ProductClassifier productClassifier;

    /*
     * Род датчика — область нумерации для типа SENSOR. У классификаторов
     * остальных типов null, и тогда областью служит сам классификатор.
     *
     * Колонка повторяет род классификатора сознательно: сгенерированный
     * столбец numbering_key не может обратиться к product_classifier, а
     * уникальный ключ обязан опираться на физическое значение.
     */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(
            name = "sensor_catalog_id",
            foreignKey = @ForeignKey(
                    name = "fk_product_serial_sensor_catalog"
            )
    )
    private SensorCatalog sensorCatalog;

    /*
     * Прибор — донор серии для системы (миграция V107).
     *
     * Номер системы составляется из кода её классификатора и серии
     * прибора: 3007 + 55555 → 300755555. Колонка хранит сам прибор,
     * а не переписанную серию, по двум причинам:
     *
     *   * область нумерации numbering_key строится как «D<прибор>»,
     *     и уникальный ключ (numbering_key, serial) запрещает вторую
     *     систему на тот же прибор — на уровне схемы, а не по тексту
     *     ошибки;
     *   * паспорт обязан показать, чьей серии номер обязан своим
     *     значением, иначе «300755555» выглядело бы случайным
     *     набором цифр.
     *
     * Заполнено только у SYSTEM с прибором в составе. У системы без
     * прибора null — там донора нет (датчиков несколько), и номер
     * идёт обычным рядом классификатора.
     */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(
            name = "device_serial_id",
            foreignKey = @ForeignKey(
                    name = "fk_product_serial_device"
            )
    )
    private ProductSerial deviceSerial;

    /*
     * Область нумерации: «C<классификатор>», «S<род датчика>» либо
     * «D<прибор>». Значение считает MySQL, приложение только читает
     * его.
     */
    @Column(
            name = "numbering_key",
            insertable = false,
            updatable = false
    )
    private String numberingKey;

    /* Заказ на производство, в рамках которого выдан номер. */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(
            name = "issued_production_order_id",
            foreignKey = @ForeignKey(
                    name = "fk_product_serial_production_order"
            )
    )
    private ProductionOrder issuedProductionOrder;

    /*
     * Позиция заказа покупателя, для которой выдан номер.
     *
     * Номер можно завести заранее — на этапе заказа покупателя, не
     * дожидаясь выпуска. Тогда выпуск переиспользует уже выданный
     * номер вместо нового: ряд датчика остаётся сквозным, а диспетчер
     * видит серийники сразу в заказе. У номеров, рождённых выпуском
     * или приходом, колонка null.
     */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(
            name = "customer_order_item_id",
            foreignKey = @ForeignKey(
                    name = "fk_product_serial_customer_order_item"
            )
    )
    private CustomerOrderItem customerOrderItem;

    /*
     * Партия оприходования склада, если номер выпущен приходом, а не
     * заказом на производство. У номеров выпуска она null.
     */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(
            name = "receiving_batch_id",
            foreignKey = @ForeignKey(
                    name = "fk_product_serial_receiving_batch"
            )
    )
    private CellReceivingBatch receivingBatch;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private ProductSerialStatus status = ProductSerialStatus.NEW;

    /*
     * Отметка входного контроля: какой вид контроля проведён, когда и
     * кем.
     *
     * Отметка стоит ОТДЕЛЬНО от status, а не внутри него: status
     * принадлежит производству и закреплён CHECK, и у одной колонки не
     * может быть двух хозяев — иначе производство затирало бы отметку
     * приёмки, а приёмка сбрасывала бы статус сборки.
     */
    @Enumerated(EnumType.STRING)
    @Column(name = "input_control_type", length = 20)
    private InputControlType inputControlType;

    @Column(name = "input_control_at")
    private LocalDateTime inputControlAt;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(
            name = "input_control_by",
            foreignKey = @ForeignKey(
                    name = "fk_product_serial_input_control_by"
            )
    )
    private AppUser inputControlBy;

    /*
     * Отметка приёмки на склад полуфабрикатов: ячейку принял кладовщик
     * после того, как партию проверило БВК.
     *
     * Стоит ОТДЕЛЬНО от input_control_* и от status: контроль отмечает
     * БВК, приёмку — склад, а status остаётся производством. Три
     * разных хозяина в одной колонке затёрли бы друг друга.
     */
    @Column(name = "accepted_at")
    private LocalDateTime acceptedAt;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(
            name = "accepted_by",
            foreignKey = @ForeignKey(
                    name = "fk_product_serial_accepted_by"
            )
    )
    private AppUser acceptedBy;

    /*
     * Момент, когда позиция превратилась в готовую ячейку.
     *
     * accepted_at означает «лежит на складе»: кладовщик принял партию
     * после БВК (или внёс в ЗНП V72), и позиция физически на полках.
     * Но до cell_ready_at позиция остаётся «подсборкой» — её нельзя
     * использовать в комплектовании, изоляторе и отчётах как ячейку.
     *
     * cell_ready_at ставится галочкой «отметить как готовые ячейки»
     * в «Приёмке с БВК» или автоматически при приёмке в «Комплектовании
     * подсборок» (V72). При обратном вызове ячейки на брак поле
     * остаётся: отметка готовности — исторический факт, а не текущий
     * статус.
     *
     * Обратная совместимость V75: все принятые после БВК до миграции
     * получают cell_ready_at = accepted_at.
     */
    @Column(name = "cell_ready_at")
    private LocalDateTime cellReadyAt;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(
            name = "cell_ready_by",
            foreignKey = @ForeignKey(
                    name = "fk_product_serial_ready_by"
            )
    )
    private AppUser cellReadyBy;

    /*
     * Внесение при инвентаризации склада (миграция V133).
     *
     * Номер выдан предыдущей версией программы: его нет в реестре,
     * а ряд нумерации новой программы уже пошёл дальше стартового
     * номера классификатора. Колонка стоит ОТДЕЛЬНО от accepted_at:
     * приёмка означает, что кладовщик принял позицию после БВК, а
     * здесь приёмки не было вовсе — позиция перенесена с прежнего
     * учёта и сразу легла на полку.
     *
     * По ней реестр наличия, поиск номера и паспорт отвечают на
     * вопрос «этот номер выдавался предыдущей версией?», а момент
     * внения — на вопрос «с какого числа позиция числится на
     * складе».
     */
    @Column(name = "inventory_at")
    private LocalDateTime inventoryAt;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(
            name = "inventory_by",
            foreignKey = @ForeignKey(
                    name = "fk_product_serial_inventory_by"
            )
    )
    private AppUser inventoryBy;

    @CreationTimestamp
    @Column(name = "issued_at", nullable = false, updatable = false)
    private LocalDateTime issuedAt;

    @Column(name = "note", length = 2000)
    private String note;

    /*
     * Номер ЗНП, привязанный к серийному номеру изделия.
     *
     * Заполняется оператором при создании выпуска (ЗП) или
     * комплектующего (ЗНП): напротив каждого серийного номера
     * появляется поле ввода, куда вносится номер ЗНП, под
     * которым данное изделие будет укомплектовано.
     *
     * Номер может быть один на несколько изделий — диспетчер
     * вписывает одно и то же значение в несколько строк.
     */
    @Column(name = "znp_number", length = 100)
    private String znpNumber;

    /** Серия в пять знаков с дополнением нулями: 22 → «00022». */
    public String getFormattedSerial() {
        return String.format("%05d", serial);
    }

    /**
     * Полный номер изделия: код классификатора + пятизначная серия.
     * Например 1212 и 22 → «121200022».
     *
     * Формула едина для всех типов, включая систему: у системы серию
     * даёт прибор (V107), поэтому 3007 и серия 55555 читаются как
     * «300755555» без особой ветки — склейка та же, отличается лишь
     * происхождение серии.
     */
    public String getFullNumber() {
        Integer code = productClassifier == null
                ? null
                : productClassifier.getCode();

        return (code == null ? "" : code) + getFormattedSerial();
    }

    /**
     * Прибор, чьей серии обязан номер системы (V107); null — у
     * системы без прибора и у изделий остальных типов.
     *
     * Отдаётся подпись, а не идентификатор: паспорт и форма
     * привязки показывают «собрана из прибора 200155555», и
     * обращаться к lazy-связи должен тот, кто уже читал экземпляр
     * детальным запросом.
     */
    @Transient
    public String getDeviceFullNumber() {
        return deviceSerial == null ? null : deviceSerial.getFullNumber();
    }

    /** Система, собранная с прибором (V107). */
    @Transient
    public boolean isSystemWithDevice() {
        return productType == ProductType.SYSTEM && deviceSerial != null;
    }

    /**
     * Готовая строка списка изделий: «121200022 - Название изделия».
     * Наименование берётся из классификатора, для датчика — из
     * справочника датчиков (getDisplayName()).
     */
    public String getDisplayLabel() {
        String name = productClassifier == null
                ? null
                : productClassifier.getDisplayName();

        return name == null || name.isBlank()
                ? getFullNumber()
                : getFullNumber() + " - " + name;
    }

    /**
     * Наименование изделия без номера.
     *
     * Нужно там, где номер уже выводится отдельной колонкой (выбор
     * датчиков в заказе-комплектующем), — дублировать его в той же
     * строке незачем. Связь классификатора ленивая, поэтому значение
     * отдаётся здесь, а список для таких мест читается детальным
     * запросом с fetch join.
     */
    @Transient
    public String getDisplayName() {
        String name = productClassifier == null
                ? null
                : productClassifier.getDisplayName();

        return name == null || name.isBlank()
                ? "Изделие"
                : name;
    }

    /** Тип изделия для подписи в списках. */
    @Transient
    public String getTypeName() {
        return productType == null ? "—" : productType.getDisplayName();
    }

    /*
     * Реквизиты прослеживаемости для сводки поиска.
     *
     * Связи ленивые, а open-in-view выключен: значения читаются внутри
     * readOnly-транзакции SearchSummaryService детальным запросом, и
     * только тогда обращение к номеру заказа безопасно.
     */

    /** Заказ на производство, выпустивший номер. */
    @Transient
    public String getProductionOrderNumber() {
        return issuedProductionOrder == null
                ? null
                : issuedProductionOrder.getNumber();
    }

    /** Позиция заказа покупателя, для которой выдан номер. */
    @Transient
    public String getCustomerOrderNumber() {
        if (customerOrderItem == null
                || customerOrderItem.getCustomerOrder() == null) {
            return null;
        }

        return customerOrderItem.getCustomerOrder().getNumber();
    }

    /** Приходный ордер партии, если номер выпущен приходом. */
    @Transient
    public String getIncomingOrderNumber() {
        return receivingBatch == null
                ? null
                : receivingBatch.getIncomingOrderNumber();
    }

    /** Ячейку отмечали входным контролем. */
    @Transient
    public boolean isInputControlPassed() {
        return inputControlType != null;
    }

    /** Ячейку принял склад полуфабрикатов после БВК. */
    @Transient
    public boolean isAccepted() {
        return acceptedAt != null;
    }

    /** Позиция отмечена как готовая ячейка. */
    @Transient
    public boolean isCellReady() {
        return cellReadyAt != null;
    }

    /**
     * Номер выдан предыдущей версией программы и внесён при
     * инвентаризации склада (миграция V133).
     */
    @Transient
    public boolean isInventorized() {
        return inventoryAt != null;
    }

    /*
     * Диалект Thymeleaf java8time в проект не подключён, поэтому даты
     * для шаблонов форматируют сами сущности — как CellReceivingBatch.
     */
    private static final DateTimeFormatter DATE_TIME_FORMATTER =
            DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm");

    /** Вид контроля для строки реестра: «Визуальный и технический». */
    @Transient
    public String getInputControlLabel() {
        return inputControlType == null
                ? "контроль не проведён"
                : inputControlType.getDisplayName();
    }

    @Transient
    public String getFormattedInputControlAt() {
        return inputControlAt == null
                ? "—"
                : inputControlAt.format(DATE_TIME_FORMATTER);
    }

    /** Контролёра выводят фамилией, а не логином учётной записи. */
    @Transient
    public String getInputControlByName() {
        if (inputControlBy == null) {
            return "—";
        }

        String fullName = inputControlBy.getFullName();

        return fullName == null || fullName.isBlank()
                ? inputControlBy.getUsername()
                : fullName;
    }

    /**
     * Готовая подпись прохода ячейки для карточки контроля:
     * «Визуальный · 22.09.2026 14:10 · Иванов И. И.».
     *
     * Строка собирает все три реквизита сразу: контролёр обязан
     * видеть не только факт отметки, но и кто и когда её поставил.
     */
    @Transient
    public String getInputControlMarkLabel() {
        return inputControlType == null
                ? "контроль не проведён"
                : inputControlType.getDisplayName()
                  + " · " + getFormattedInputControlAt()
                  + " · " + getInputControlByName();
    }

    @Transient
    public String getFormattedAcceptedAt() {
        return acceptedAt == null
                ? "—"
                : acceptedAt.format(DATE_TIME_FORMATTER);
    }

    /** Момент, когда позицию отметили готовой ячейкой. */
    @Transient
    public String getFormattedCellReadyAt() {
        return cellReadyAt == null
                ? "—"
                : cellReadyAt.format(DATE_TIME_FORMATTER);
    }

    /**
     * Момент внесения при инвентаризации: для строки поиска и
     * карточки изделия это «позиция появилась на складе».
     */
    @Transient
    public String getFormattedInventoryAt() {
        return inventoryAt == null
                ? "—"
                : inventoryAt.format(DATE_TIME_FORMATTER);
    }

    /** Внёсшего выводят фамилией, а не логином учётной записи. */
    @Transient
    public String getInventoryByName() {
        if (inventoryBy == null) {
            return "—";
        }

        String fullName = inventoryBy.getFullName();

        return fullName == null || fullName.isBlank()
                ? inventoryBy.getUsername()
                : fullName;
    }

    /** Кладовщика выводят фамилией, а не логином учётной записи. */
    @Transient
    public String getAcceptedByName() {
        if (acceptedBy == null) {
            return "—";
        }

        String fullName = acceptedBy.getFullName();

        return fullName == null || fullName.isBlank()
                ? acceptedBy.getUsername()
                : fullName;
    }

    /** Кладовщик, отметивший позицию готовой ячейкой. */
    @Transient
    public String getCellReadyByName() {
        if (cellReadyBy == null) {
            return "—";
        }

        String fullName = cellReadyBy.getFullName();

        return fullName == null || fullName.isBlank()
                ? cellReadyBy.getUsername()
                : fullName;
    }

    /**
     * Готовая подпись приёмки на склад для строки сводки поиска:
     * «15.10.2026 10:30 · Иванов И. И.» либо «приёмка не проведена».
     */
    @Transient
    public String getAcceptedMarkLabel() {
        if (acceptedAt == null) {
            return "приёмка не проведена";
        }

        return getFormattedAcceptedAt() + " · " + getAcceptedByName();
    }
}