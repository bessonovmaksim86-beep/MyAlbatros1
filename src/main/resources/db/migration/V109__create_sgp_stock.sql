-- ============================================================
-- V109: позиции на складе ГП (СГП)
--
-- Склад полуфабрикатов перемещает готовые ячейки и приборы на СГП; склад СГП
-- хранит их как единицы складского запаса, пока они не войдут в заказ покупателя
-- (состав ЗП), не будут выданы под систему или не отгружены отдельно. Это НЕ
-- производственные номера product_serials и не передача UnitHandover (та жёстко
-- завязана на заказ), а самостоятельный учёт размещения готовой единицы.
--
-- Тип позиции денормализован (product_type + classifier_id), чтобы реестр СГП не
-- зависел от того, останется ли номер в производственном потоке. Полный номер
-- хранится строкой (как full_number у unit_handover): реестр СГП печатает его
-- без обращения к product_serials и остаётся читаемым, даже если номер из
-- производственного перечня позже уберут.
--
-- Снятие строки со склада (removed_at/removed_by) — это и есть «возможность
-- отката номера» (возврат позиции на склад полуфабрикатов или отмена
-- списания).
-- ============================================================
CREATE TABLE IF NOT EXISTS sgp_stock_items (
    id                BIGINT       NOT NULL AUTO_INCREMENT,
    serial_id         BIGINT       NOT NULL COMMENT 'product_serials.id перемещённой единицы',
    full_number       VARCHAR(60)  NOT NULL COMMENT 'полный номер единицы на момент приёмки',
    product_type      VARCHAR(20)  NOT NULL COMMENT 'CELL/DEVICE/SYSTEM/SENSOR на момент приёмки',
    classifier_id     BIGINT       DEFAULT NULL COMMENT 'номенклатура для наименования в реестре',
    status            VARCHAR(30)  NOT NULL DEFAULT 'ON_STOCK' COMMENT 'ON_STOCK/ISSUED_TO_SYSTEM/IN_ORDER',
    arrived_at        DATETIME     NOT NULL COMMENT 'когда позиция прибыла на СГП',
    arrived_by        BIGINT       DEFAULT NULL COMMENT 'переместил со склада полуфабрикатов',
    order_item_id     BIGINT       DEFAULT NULL COMMENT 'позиция заказа покупателя (ЗП), куда вошла',
    system_serial_id  BIGINT       DEFAULT NULL COMMENT 'система, под которую выдана позиция',
    removed_at        DATETIME     DEFAULT NULL COMMENT 'снята со СГП (откат/списание)',
    removed_by        BIGINT       DEFAULT NULL COMMENT 'кто снял со СГП',
    PRIMARY KEY (id),
    UNIQUE KEY uk_sgp_stock_serial (serial_id),
    KEY idx_sgp_stock_status (status),
    KEY idx_sgp_stock_type (product_type),
    CONSTRAINT fk_sgp_stock_serial FOREIGN KEY (serial_id) REFERENCES product_serials (id) ON DELETE CASCADE,
    CONSTRAINT fk_sgp_stock_classifier FOREIGN KEY (classifier_id) REFERENCES product_classifier (id) ON DELETE SET NULL,
    CONSTRAINT fk_sgp_stock_arrived_by FOREIGN KEY (arrived_by) REFERENCES app_users (id) ON DELETE SET NULL,
    CONSTRAINT fk_sgp_stock_order_item FOREIGN KEY (order_item_id) REFERENCES customer_order_items (id) ON DELETE SET NULL,
    CONSTRAINT fk_sgp_stock_system_serial FOREIGN KEY (system_serial_id) REFERENCES product_serials (id) ON DELETE SET NULL,
    CONSTRAINT fk_sgp_stock_removed_by FOREIGN KEY (removed_by) REFERENCES app_users (id) ON DELETE SET NULL,
    CONSTRAINT chk_sgp_stock_type CHECK (product_type IN ('CELL','DEVICE','SYSTEM','SENSOR')),
    CONSTRAINT chk_sgp_stock_status CHECK (status IN ('ON_STOCK','ISSUED_TO_SYSTEM','IN_ORDER'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Позиции на складе ГП (СГП)';
