-- ============================================================
-- Импорт приходных ордеров из выгрузки 1С + неотработанные заявки БВК
--
-- Раздел «Импорт ордеров из 1С»: диспетчер загружает выгрузку
-- документа «Поступление товаров и услуг». Каждая строка выгрузки
-- попадает в буфер order_import_rows, где ей назначено назначение:
--
--   * CELL — позиция опознана как действующая ячейка или подсборка
--     (наименование сверено со справочником классификаторов типа
--     «Ячейка»); при проведении строки склад получает ЧЕРНОВИК
--     оприходования (cell_receiving_batches без confirmed_at), а
--     серийные номера резервируются тем же механизмом, что и при
--     ручном приходе;
--   * COMPONENT — всё остальное (комплектующие, материалы, работы);
--     при проведении строки создаётся заявка во «Входной контроль
--     комплектующих» БВК с источником ONEC_IMPORT.
--
-- Разделение обязательно: черновики создаются только на ячейки и
-- подсборки, потому что только у них есть код изделия и префикс
-- серийного номера. Остальное не имеет номера изделия и приходит
-- сразу на входной контроль.
--
-- Журнал БВК дополнен отметкой обработки: заявка, созданная из
-- выгрузки, считается неотработанной, пока контролёр не нажал
-- «Провести». Список раздела и цифра у пункта меню показывают
-- только такие заявки — весь перечень при открытии не подгружается.
-- ============================================================

CREATE TABLE order_import_rows (
    id                  BIGINT        NOT NULL AUTO_INCREMENT,

    /* Партия загрузки: имя файла + дата/время. Одна и та же выгрузка,
       загруженная повторно, не удваивает очередь — строки сверяются
       по (batch_key, product_name, doc_number). */
    batch_key           VARCHAR(100)  NOT NULL,
    source_file         VARCHAR(255)  NULL,
    line_no             INT           NOT NULL,

    /* Реквизиты документа-основания из шапки выгрузки (СФ, ТН) или
       из строки, если 1С печатает их колонкой. */
    doc_number          VARCHAR(100)  NULL,
    doc_date            DATE          NULL,
    supplier_name       VARCHAR(255)  NULL,

    /* Наименование позиции — как в 1С, без правок: по нему строка
       сверяется с классификатором и его читает контролёр. */
    product_name        VARCHAR(500)  NOT NULL,

    /* Количество: тот же DECIMAL(15,3), что у прихода ячеек (V95) и
       у буфера ЗНП (V100) — единицы учёта бывают дробными. */
    quantity            DECIMAL(15, 3) NULL,

    /* Номер изменения: подставляется в черновик прихода, если
       совпадает с форматом «цифра» (Валидация как в CellReceivingForm). */
    change_number       VARCHAR(50)   NULL,

    /* ---- Результат распознавания ---- */

    /* Ячейка из справочника, на которую опознана позиция. Пусто —
       значит не ячейка (или опознание неоднозначно и диспетчер ещё
       не выбрал изделие). */
    classifier_id       BIGINT        NULL,

    /* В тексте позиции есть слово «подсборка»: черновик заводится
       как подсборка, то есть без отметки приёмки на склад. */
    subassembly         BOOLEAN       NOT NULL DEFAULT FALSE,

    /* CELL — черновик прихода, COMPONENT — заявка входного контроля. */
    destination         VARCHAR(20)   NOT NULL DEFAULT 'COMPONENT',

    /* PENDING — ждёт проведения; PROCESSED — черновик или заявка
       созданы; SKIPPED — диспетчер убрал строку из очереди. */
    status              VARCHAR(20)   NOT NULL DEFAULT 'PENDING',

    /* Проведённые строки держат ссылку на созданную партию или
       запись журнала: по ней строка скрывается из неотработанных и
       открывается там, где она continuation. */
    receiving_batch_id  BIGINT        NULL,
    journal_id          BIGINT        NULL,

    note                VARCHAR(2000) NULL,

    created_at          DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    processed_at        DATETIME(6)   NULL DEFAULT NULL,

    CONSTRAINT pk_order_import_rows
        PRIMARY KEY (id),

    CONSTRAINT fk_order_import_classifier
        FOREIGN KEY (classifier_id)
            REFERENCES product_classifier (id),

    CONSTRAINT fk_order_import_batch
        FOREIGN KEY (receiving_batch_id)
            REFERENCES cell_receiving_batches (id),

    CONSTRAINT fk_order_import_journal
        FOREIGN KEY (journal_id)
            REFERENCES input_control_components_journal (id),

    INDEX idx_order_import_status (status, id),
    INDEX idx_order_import_batch_key (batch_key, line_no),
    INDEX idx_order_import_order_number (doc_number),
    INDEX idx_order_import_product (product_name(100))

) ENGINE = InnoDB
  DEFAULT CHARACTER SET utf8mb4
  COLLATE utf8mb4_unicode_ci;

/* ------------------------------------------------------------
   Журнал входного контроля несерийных комплектующих: источник
   записи и отметка «проведена».
   ------------------------------------------------------------ */

ALTER TABLE input_control_components_journal
    ADD COLUMN source        VARCHAR(20) NOT NULL DEFAULT 'MANUAL' AFTER note,
    ADD COLUMN processed_at  DATETIME(6) NULL DEFAULT NULL AFTER source,
    ADD COLUMN processed_by  BIGINT        NULL AFTER processed_at,
    ADD COLUMN import_row_id BIGINT        NULL AFTER processed_by,

    ADD CONSTRAINT fk_journal_processed_by
        FOREIGN KEY (processed_by)
            REFERENCES app_users (id),

    ADD CONSTRAINT fk_journal_import_row
        FOREIGN KEY (import_row_id)
            REFERENCES order_import_rows (id);

/* Записи, внесённые до разделения на вручную и из 1С, обработаны:
   их проверил контролёр, который их вписал. Иначе при первом же
   открытии раздела весь архив ушёл бы в «неотработанные». */
UPDATE input_control_components_journal
SET processed_at = COALESCE(control_date, created_at),
    processed_by = checked_by
WHERE processed_at IS NULL;

CREATE INDEX idx_journal_source_processed
    ON input_control_components_journal (source, processed_at);
