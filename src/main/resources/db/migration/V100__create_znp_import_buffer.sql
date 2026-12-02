-- ============================================================
-- Буфер необработанных ЗНП из выгрузки 1С
--
-- Отчёт 1С «Заказы на производство» (УПП 1.3) содержит блоки
-- заказов: номер, родитель (основной заказ), спецификация (изделие),
-- характеристика (изменение), доп.описание. Строки буфера хранят
-- распарсенные данные, восстановленную иерархию и статус обработки.
--
-- Диспетчер загружает файл, система заполняет буфер. Затем напротив
-- каждой строки диспетчер определяет тип ЗНП (групповой /
-- производственный), привязывает к ЗП и серийнику (для
-- производственного) или сразу оформляет групповой ЗНП.
-- ============================================================

CREATE TABLE znp_import_rows (
    id BIGINT AUTO_INCREMENT PRIMARY KEY,
    batch_key VARCHAR(100) NOT NULL,
    source_file VARCHAR(255) NULL,
    line_no INT NOT NULL,
    order_number VARCHAR(50) NOT NULL,
    parent_number VARCHAR(50) NULL,
    parent_row_id BIGINT NULL,
    product_label VARCHAR(500) NULL,
    change_label VARCHAR(200) NULL,
    extra_label VARCHAR(200) NULL,
    quantity DECIMAL(15,3) NULL,
    kind VARCHAR(20) NOT NULL DEFAULT 'UNKNOWN',
    group_suggested BOOLEAN NOT NULL DEFAULT FALSE,
    status VARCHAR(20) NOT NULL DEFAULT 'PENDING',
    production_order_id BIGINT NULL,
    note VARCHAR(2000) NULL,
    created_at DATETIME NOT NULL,
    processed_at DATETIME NULL,
    CONSTRAINT fk_znp_import_parent
        FOREIGN KEY (parent_row_id)
            REFERENCES znp_import_rows (id),
    CONSTRAINT fk_znp_import_created_order
        FOREIGN KEY (production_order_id)
            REFERENCES production_orders (id)
) ENGINE = InnoDB;

CREATE INDEX idx_znp_import_batch ON znp_import_rows (batch_key);
CREATE INDEX idx_znp_import_status ON znp_import_rows (status);
CREATE INDEX idx_znp_import_parent ON znp_import_rows (parent_row_id);
CREATE INDEX idx_znp_import_number ON znp_import_rows (order_number);
