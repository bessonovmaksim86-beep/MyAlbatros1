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
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * Позиция на складе ГП (СГП).
 *
 * Склад полуфабрикатов перемещает на СГП готовые ячейки и приборы; склад СГП
 * учитывает их как единицы складского запаса, пока позиция не войдёт в заказ
 * покупателя (состав ЗП), не будет выдана под систему или не отгружена как
 * отдельная единица. Это не передача {@link UnitHandover} (та жёстко привязана
 * к заказу) и не этап производства — самостоятельное размещение готовой единицы.
 *
 * Тип позиции ({@link #productType}) денормализован и фиксируется на приёмке,
 * чтобы реестр СГП оставался полным и после того, как номер перестанет быть
 * активным в производственном потоке. Наименование изделия и подпись
 * переместившего реестр берёт проекцией ({@code SgpStockRow}) — связи ленивые,
 * а транзакция к моменту отрисовки уже закрыта.
 */
@Entity
@Table(name = "sgp_stock_items")
@Getter
@Setter
@NoArgsConstructor
public class SgpStockItem {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** product_serials.id перемещённой единицы. */
    @Column(name = "serial_id", nullable = false, unique = true)
    private Long serialId;

    /**
     * Полный номер единицы на момент приёмки (код классификатора и серия).
     *
     * Хранится строкой, как у {@link UnitHandover#getFullNumber()}: реестр СГП
     * печатает номер без обращения к {@code product_serials} и остаётся
     * читаемым, даже если номер позже уберут из производственного перечня.
     */
    @Column(name = "full_number", nullable = false, length = 60)
    private String fullNumber;

    /** CELL/DEVICE/SYSTEM/SENSOR на момент приёмки. */
    @Enumerated(EnumType.STRING)
    @Column(name = "product_type", nullable = false, length = 20)
    private ProductType productType;

    /** Номенклатура — только для наименования в реестре. */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "classifier_id")
    private ProductClassifier classifier;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 30)
    private SgpStockStatus status = SgpStockStatus.ON_STOCK;

    @Column(name = "arrived_at", nullable = false)
    private LocalDateTime arrivedAt;

    /** Переместил со склада полуфабрикатов. */
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "arrived_by")
    private AppUser arrivedBy;

    /** Позиция заказа покупателя (ЗП), куда вошла позиция. */
    @Column(name = "order_item_id")
    private Long orderItemId;

    /** Система, под которую выдана позиция. */
    @Column(name = "system_serial_id")
    private Long systemSerialId;

    /** Снята со СГП (откат возврата на склад полуфабрикатов / отмена списания). */
    @Column(name = "removed_at")
    private LocalDateTime removedAt;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "removed_by")
    private AppUser removedBy;

    @PrePersist
    void defaultArrivedAt() {
        if (arrivedAt == null) {
            arrivedAt = LocalDateTime.now();
        }
        if (status == null) {
            status = SgpStockStatus.ON_STOCK;
        }
    }
}
