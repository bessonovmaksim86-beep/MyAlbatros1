-- ============================================================
-- V104 — ПРИВЯЗКА СОСТАВА СИСТЕМЫ К ЗАКАЗУ И ОПЕРАЦИИ
--
-- production_item_links хранит связи конкретных экземпляров:
--   ячейка ↔ прибор, ячейка ↔ датчик,
--   система ↔ датчик, система ↔ прибор.
--
-- До V104 таблица знала только «кто вошёл в кого». Этого хватало
-- для паспорта и разборки изделия, но не хватало для проверки
-- состава на СГП: FinishedProductClosureService не мог отличить
-- привязки, сделанные на конкретной операции в рамках конкретного
-- заказа-комплектующего, от произвольных записей.
--
-- Добавляются служебные колонки в production_item_links:
--   production_order_id — заказ-комплектующий (V37), в рамках
--                         которого состав был собран;
--   operation_id        — операция, на которой выполнен шаг
--                         привязки (настройка, комплектование);
--   created_by            — пользователь, выполнивший привязку.
--
-- Также добавляется колонка instance_serial_id в order_schedule_rows:
--   instance_serial_id  — серийный номер экземпляра операции.
--
-- До V104 экземпляр строки графика решался по instance_index
-- (порядковый номер внутри позиции): i-й серийник в составе заказа
-- подписывает i-ю строку. Это работает для датчика, прибора и ячейки,
-- но для системы — нет. Система рождается на середине маршрута,
-- когда серийники датчиков уже выпущены, а номер системы ещё не
-- создан. instance_index привязывает строку к датчику, и если
-- исполнитель переставил датчики местами — «Мои операции» и форма
-- привязки покажут не тот экземпляр.
--
-- instance_serial_id решает это: он заполняется при рождении
-- системы (SystemBirthService), и строки ПОСЛЕ настройки начинают
-- подписываться номером системы. Строки ДО настройки остаются null
-- и работают по instance_index как раньше.
--
-- В отличие от CellInstrumentBinding (V91) здесь не требуются
-- уникальные ключи: у системы может быть несколько датчиков,
-- а у одного датчика несколько систем в истории — связь не
-- единична, а исторична. Поэтому служебные колонки nullable, а
-- уникальный ключ uk_production_item_link остаётся прежним.
-- ============================================================

ALTER TABLE production_item_links
    ADD COLUMN production_order_id BIGINT NULL,
    ADD COLUMN operation_id BIGINT NULL,
    ADD COLUMN created_by BIGINT NULL;

ALTER TABLE production_item_links
    ADD CONSTRAINT fk_production_item_link_order
        FOREIGN KEY (production_order_id)
            REFERENCES production_orders (id),
    ADD CONSTRAINT fk_production_item_link_operation
        FOREIGN KEY (operation_id)
            REFERENCES operations (id),
    ADD CONSTRAINT fk_production_item_link_created_by
        FOREIGN KEY (created_by)
            REFERENCES app_users (id);

CREATE INDEX idx_production_item_link_order
    ON production_item_links (production_order_id);


-- ============================================================
-- ПОДПИСЬ ЭКЗЕМПЛЯРА СТРОКИ ГРАФИКА
-- ============================================================

ALTER TABLE order_schedule_rows
    ADD COLUMN instance_serial_id BIGINT NULL;

ALTER TABLE order_schedule_rows
    ADD CONSTRAINT fk_osr_instance_serial
        FOREIGN KEY (instance_serial_id)
            REFERENCES product_serials (id);

CREATE INDEX idx_osr_instance_serial
    ON order_schedule_rows (instance_serial_id);
