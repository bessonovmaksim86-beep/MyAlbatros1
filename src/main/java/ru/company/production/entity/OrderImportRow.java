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
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * Строка буфера импорта приходных ордеров из выгрузки 1С.
 *
 * Буфер — то, что отличает «занесение ордеров» от мгновенного
 * разбора файла: выгрузка попадает в него целиком, а документы
 * создаются только после того, как диспетчер проведёт строку. Так
 * расхождение разбора (позиция опознана не на то изделие, в тексте
 * перенос строки, в колонке количества дата) не превращается в
 * ошибочные черновики прихода с уже зарезервированными номерами.
 *
 * Судьба строки определяется назначением ({@link
 * OrderImportDestination}):
 *
 *   CELL      — при проведении создаётся {@link
 *               CellReceivingBatch} без confirmed_at, то есть
 *               черновик оприходования на складе;
 *   COMPONENT — при проведении создаётся {@link
 *               InputControlComponent} с источником ONEC_IMPORT, то
 *               есть заявка входного контроля БВК.
 *
 * Назначение проставляется при импорте по результатам сверки с
 * справочником классификаторов, но диспетчер может его поменять до
 * проведения: именно для этого строка и живёт в буфере.
 */
@Getter
@Setter
@NoArgsConstructor
@Entity
@Table(name = "order_import_rows")
public class OrderImportRow {

    private static final DateTimeFormatter DATE_FORMATTER =
            DateTimeFormatter.ofPattern("dd.MM.yyyy");

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Ключ партии загрузки: имя файла и дата/время импорта. */
    @Column(name = "batch_key", nullable = false, length = 100)
    private String batchKey;

    /** Имя загруженного файла. */
    @Column(name = "source_file", length = 255)
    private String sourceFile;

    /** Номер строки выгрузки — так же, как её видит диспетчер в 1С. */
    @Column(name = "line_no", nullable = false)
    private Integer lineNo;

    /**
     * Строка-заголовок блока выгрузки: «Поступление товаров и услуг
     * 00000002262 от 01.11.2017 16:16:26».
     *
     * Сохраняется целиком, а не разобранной на номер и дату: по этой
     * фразе позицию находят в 1С, когда напечатанный ниже номер
     * товарной накладной в системе уже ни к чему не привязывается.
     * Уходит в примечание созданного документа.
     */
    @Column(name = "document_title", length = 500)
    private String documentTitle;

    /** Номер сопроводительного документа (СФ, ТН) — из шапки или колонки. */
    @Column(name = "doc_number", length = 100)
    private String docNumber;

    /** Дата сопроводительного документа. */
    @Column(name = "doc_date")
    private LocalDate docDate;

    /**
     * Предприятие-поставщик как напечатано в выгрузке.
     *
     * Хранится строкой, а не ссылкой на {@link WarehouseSupplier}:
     * выгрузка пишет то, что ввёл оператор 1С, и справочник не всегда
     * содержит это написание. Привязку к справочнику делает сервис при
     * проведении строки — по нормализованному имени, а оставшееся
     * невязанным уходит свободной строкой, как в журнале БВК.
     */
    @Column(name = "supplier_name", length = 255)
    private String supplierName;

    /**
     * Наименование позиции — как в 1С, без правок.
     *
     * По нему строка сверяется с классификатором и его читает
     * диспетчер, поэтому менять его нельзя: правка написания
     * оторвёт строку от того, что написано в документе поставщика.
     */
    @Column(name = "product_name", nullable = false, length = 500)
    private String productName;

    /**
     * Артикул позиции — как напечатан в выгрузке, без правок.
     *
     * Отдельная строка позиции без количества; в выгрузках старых
     * лет её нет, и тогда поле пустое. По нему позицию ищут в 1С и в
     * накладной поставщика, поэтому переписывать его нельзя.
     */
    @Column(name = "article", length = 100)
    private String article;

    /** Количество по документу. */
    @Column(name = "quantity", precision = 15, scale = 3)
    private BigDecimal quantity;

    /** Номер изменения из выгрузки — уходит в черновик прихода. */
    @Column(name = "change_number", length = 50)
    private String changeNumber;

    /* ---- Результат распознавания ---- */

    /**
     * Ячейка из справочника классификаторов, на которую опознана
     * позиция.
     *
     * Пустое значение означает либо «не ячейка» (назначение
     * COMPONENT), либо «опознание неоднозначно» — диспетчер ещё не
     * выбрал изделие из подходящих.
     */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(
            name = "classifier_id",
            foreignKey = @ForeignKey(
                    name = "fk_order_import_classifier"
            )
    )
    private ProductClassifier classifier;

    /** В тексте позиции есть слово «подсборка». */
    @Column(name = "subassembly", nullable = false)
    private boolean subassembly;

    /** Куда уйдёт строка: черновик прихода или заявка БВК. */
    @Enumerated(EnumType.STRING)
    @Column(name = "destination", nullable = false, length = 20)
    private OrderImportDestination destination =
            OrderImportDestination.COMPONENT;

    /** Стадия обработки строки. */
    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 20)
    private OrderImportStatus status = OrderImportStatus.PENDING;

    /** Партия прихода, созданная при проведении (назначение CELL). */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(
            name = "receiving_batch_id",
            foreignKey = @ForeignKey(
                    name = "fk_order_import_batch"
            )
    )
    private CellReceivingBatch receivingBatch;

    /** Запись журнала БВК, созданная при проведении (COMPONENT). */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(
            name = "journal_id",
            foreignKey = @ForeignKey(
                    name = "fk_order_import_journal"
            )
    )
    private InputControlComponent journal;

    /** Пометка диспетчера: почему строку пропустили или исправили. */
    @Column(name = "note", length = 2000)
    private String note;

    @Column(name = "created_at", nullable = false)
    private LocalDateTime createdAt;

    /** Момент проведения строки. */
    @Column(name = "processed_at")
    private LocalDateTime processedAt;

    @PrePersist
    void normalize() {

        if (createdAt == null) {
            createdAt = LocalDateTime.now();
        }
        if (destination == null) {
            destination = OrderImportDestination.COMPONENT;
        }
        if (status == null) {
            status = OrderImportStatus.PENDING;
        }

        productName = trimToNull(productName);
        article = trimToNull(article);
        supplierName = trimToNull(supplierName);
        docNumber = trimToNull(docNumber);
        changeNumber = trimToNull(changeNumber);
    }

    private static String trimToNull(String value) {

        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    /**
     * Код ячейки для вывода: «ЯПР56», либо прочерк, если изделие
     * не опознано.
     */
    public String getCellCode() {
        return classifier != null ? classifier.getName() : "—";
    }

    /** Дата документа в привычном для 1С формате. */
    public String getFormattedDocDate() {
        return docDate != null ? docDate.format(DATE_FORMATTER) : "—";
    }

    /**
     * Сопроводительный документ так, как его читает диспетчер:
     * «ТН №419 от 23.11.2026».
     *
     * Выгрузка печатает номер накладной числом («419»), и без префикса
     * он неотличим от номера строки или артикула. Префикс не ставится
     * только тогда, когда 1С напечатала вид документа сама: «ТТН
     * 12345», «СФ 987».
     */
    public String getDocumentLabel() {

        if (docNumber == null || docNumber.isBlank()) {
            return "—";
        }

        String number = docNumber.trim();
        String label = Character.isDigit(number.charAt(0))
                ? "ТН №" + number
                : number;

        return docDate != null
                ? label + " от " + docDate.format(DATE_FORMATTER)
                : label;
    }

    /**
     * Строка ещё ждёт проведения.
     *
     * По этому признаку считается цифра у пункта меню: пропущенные
     * строки в неё не входят, диспетчер сам решил их не оформлять.
     */
    public boolean isPending() {
        return OrderImportStatus.PENDING.equals(status);
    }

    /** Назначение по-русски, для колонки очереди. */
    public String getDestinationLabel() {
        return destination == null ? "—" : destination.getDisplayName();
    }

    /** Стадия обработки по-русски. */
    public String getStatusLabel() {
        return status == null ? "—" : status.getDisplayName();
    }

    /**
     * Количество для вывода: целое без дробного остатка, дробное —
     * с запятой, как в 1С.
     */
    public String getQuantityLabel() {

        if (quantity == null) {
            return "—";
        }
        if (quantity.stripTrailingZeros().scale() <= 0) {
            return String.valueOf(quantity.intValue());
        }
        return quantity.stripTrailingZeros().toPlainString().replace('.', ',');
    }
}
