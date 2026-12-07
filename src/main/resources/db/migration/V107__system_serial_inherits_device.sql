-- ============================================================
-- V107 — СЕРИЯ СИСТЕМЫ НАСЛЕДУЕТСЯ ОТ ПРИБОРА
--
-- Номер системы составляется из кода её классификатора и серии
-- прибора:
--
--     3007 (система) + 55555 (серия прибора 200155555)
--                                  → 300755555
--
-- Склейка уже работает: ProductSerial#getFullNumber() даёт
-- «код классификатора + %05d серии», поэтому достаточно записать
-- в product_serials.serial системы серию прибора — формулу вывода
-- менять не нужно.
--
-- НоSeries системы нельзя выдавать прежним порядком:
--
--   * SerialIssueService#reserveForItem резервирует max+1 на позиции
--     заказа покупателя. Для системы заранее неизвестно, какой
--     прибор в неё войдёт, — резерв выдал бы 300700001, настройка
--     выпустила бы 300755555, и резерв остался бы мёртвым номером,
--     занявшим серию (см. StartSerialService, V86);
--   * ряд систем стал бы разреженным по построению: его заполняют
--     серии приборов, а не счётчик.
--
-- Поэтому область нумерации системы задается прибором:
--
--     SYSTEM с прибором  → 'D'<id прибора>
--     SYSTEM без прибора → 'C'<id классификатора>   (обычный ряд)
--
-- Следствие, ради которого всё затевалось: уникальный ключ
-- (numbering_key, serial) запрещает вторую систему на тот же
-- прибор. Приборы 200100055 и 200300055 имеют одну серию 55, и при
-- прежней области 'C3007' обе дали бы 300700055 — коллизия,
-- которую приложение ловило бы только текстом ошибки. Область 'D'
-- делает серию прибора уникальной внутри неё, поэтому:
--
--   * две системы с одним прибором невозможны на уровне схемы;
--   * разные системы с разными приборами одной серии сосуществуют.
--
-- Система без прибора серии от прибора не имеет и остаётся на
-- обычном ряду своего классификатора — там донора серии нет
-- (датчиков в составе несколько), и счётчик max+1 корректен.
--
-- Сгенерированный столбец в MySQL не переопределяется на месте, а
-- участвует в уникальном ключе, поэтому ключ и столбец снимаются и
-- создаются заново. Существующие номера новому определению
-- удовлетворяют: для DEVICE, CELL и SYSTEM без прибора формула
-- даёт прежний 'C'<классификатор>, device_serial_id у них null.
-- ============================================================


-- ============================================================
-- 1. Прибор — донор серии
-- ============================================================

ALTER TABLE product_serials
    ADD COLUMN device_serial_id BIGINT NULL
        AFTER sensor_catalog_id;

ALTER TABLE product_serials
    ADD CONSTRAINT fk_product_serial_device
        FOREIGN KEY (device_serial_id)
            REFERENCES product_serials (id),
    ADD CONSTRAINT chk_product_serial_device_system
        CHECK (
            device_serial_id IS NULL OR product_type = 'SYSTEM'
        ),
    ADD CONSTRAINT chk_product_serial_donor_exclusive
        CHECK (
            device_serial_id IS NULL OR sensor_catalog_id IS NULL
        );

CREATE INDEX idx_product_serial_device
    ON product_serials (device_serial_id);


-- ============================================================
-- 2. Область нумерации и уникальный ключ
-- ============================================================

ALTER TABLE product_serials
    DROP INDEX uk_product_serial_numbering;

ALTER TABLE product_serials
    DROP COLUMN numbering_key;

ALTER TABLE product_serials
    ADD COLUMN numbering_key VARCHAR(32)
        GENERATED ALWAYS AS (
            CASE
                WHEN product_type = 'SENSOR'
                     AND sensor_catalog_id IS NOT NULL
                    THEN CONCAT('S', sensor_catalog_id)
                WHEN product_type = 'SYSTEM'
                     AND device_serial_id IS NOT NULL
                    THEN CONCAT('D', device_serial_id)
                ELSE CONCAT('C', product_classifier_id)
            END
        ) STORED
        AFTER device_serial_id;

ALTER TABLE product_serials
    ADD CONSTRAINT uk_product_serial_numbering
        UNIQUE (numbering_key, serial);
