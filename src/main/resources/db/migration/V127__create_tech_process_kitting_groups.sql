-- ============================================================
-- ГРУППЫ КОМПЛЕКТОВАНИЯ В ТЕХПРОЦЕССЕ
--
-- Новая методика сопоставления ЗНП: у техпроцесса появляется
-- набор групп комплектования (слоты 1..10). Операция
-- комплектования ссылается на слот группы, а сама группа хранит
-- название и название изделия для автоматической привязки ЗНП
-- при парсинге выгрузки 1С.
--
-- Изменения:
-- 1. Таблица tech_process_kitting_groups — группы маршрута.
-- 2. tech_process_operations.kitting_group_slot — слот группы
--    операции комплектования.
-- 3. tech_processes.main_sensor_group_slot — радиокнопка
--    «Основной датчик»: слот группы, чей ЗНП включает головной
--    датчик.
-- 4. Перенос старых маршрутов: каждой комплектовочной операции
--    присваивается слот по порядку её позиций, группы создаются
--    с пустыми названиями.
-- ============================================================

-- ============================================================
-- 1. ТАБЛИЦА ГРУПП КОМПЛЕКТОВАНИЯ
-- ============================================================

CREATE TABLE tech_process_kitting_groups
(
    id               BIGINT       NOT NULL AUTO_INCREMENT,
    tech_process_id  BIGINT       NOT NULL,
    slot             INT          NOT NULL,
    name             VARCHAR(255) NULL,
    item_name        VARCHAR(255) NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_tech_process_kitting_group_slot
        UNIQUE (tech_process_id, slot),
    CONSTRAINT fk_tech_process_kitting_group_process
        FOREIGN KEY (tech_process_id)
            REFERENCES tech_processes (id)
            ON DELETE CASCADE
) ENGINE = InnoDB;

CREATE INDEX idx_tech_process_kitting_group_process
    ON tech_process_kitting_groups (tech_process_id);

-- ============================================================
-- 2. СЛОТ ГРУППЫ У ОПЕРАЦИИ КОМПЛЕКТОВАНИЯ
-- ============================================================

ALTER TABLE tech_process_operations
    ADD COLUMN kitting_group_slot INT NULL AFTER note;

CREATE INDEX idx_tech_process_operation_kitting_slot
    ON tech_process_operations (tech_process_id, kitting_group_slot);

-- ============================================================
-- 3. ОСНОВНОЙ ДАТЧИК НА УРОВНЕ МАРШРУТА
-- ============================================================

ALTER TABLE tech_processes
    ADD COLUMN main_sensor_group_slot INT NULL;

-- ============================================================
-- 4. ПЕРЕНОС СТАРЫХ МАРШРУТОВ
--
-- Каждая комплектовочная операция старого маршрута получает
-- слот по порядку своих позиций (1, 2, …). Группы создаются с
-- пустыми названиями: технолог заполнит их при правке маршрута.
-- ============================================================

INSERT INTO tech_process_kitting_groups
    (tech_process_id, slot, name, item_name)
SELECT ranked.tech_process_id,
       ranked.rn,
       NULL,
       NULL
FROM (
    SELECT tpo.tech_process_id,
           tpo.operation_id,
           ROW_NUMBER() OVER (
               PARTITION BY tpo.tech_process_id
               ORDER BY tpo.position
           ) AS rn
    FROM tech_process_operations tpo
    JOIN operations o
        ON o.id = tpo.operation_id
    JOIN operation_types ot
        ON ot.id = o.operation_type_id
    WHERE ot.code IN (
        'KITTING',
        'KITTING_CELL',
        'KITTING_SUBASSEMBLY',
        'KITTING_ZNP',
        'KITTING_DEFECT_CELLS',
        'KITTING_DEFECT_UNITS'
    )
) ranked;

-- Номер слота считается тем же правилом, что и при создании
-- групп, поэтому кладётся во временную таблицу и подключается
-- к обновлению: оконную функцию в UPDATE MySQL не принимает.
CREATE TEMPORARY TABLE tmp_kitting_operation_slots
(
    op_row_id BIGINT NOT NULL,
    slot      INT    NOT NULL
);

INSERT INTO tmp_kitting_operation_slots (op_row_id, slot)
SELECT ranked.id,
       ranked.rn
FROM (
    SELECT tpo.id,
           ROW_NUMBER() OVER (
               PARTITION BY tpo.tech_process_id
               ORDER BY tpo.position
           ) AS rn
    FROM tech_process_operations tpo
    JOIN operations o
        ON o.id = tpo.operation_id
    JOIN operation_types ot
        ON ot.id = o.operation_type_id
    WHERE ot.code IN (
        'KITTING',
        'KITTING_CELL',
        'KITTING_SUBASSEMBLY',
        'KITTING_ZNP',
        'KITTING_DEFECT_CELLS',
        'KITTING_DEFECT_UNITS'
    )
) ranked;

UPDATE tech_process_operations tpo
JOIN tmp_kitting_operation_slots tmp
    ON tmp.op_row_id = tpo.id
SET tpo.kitting_group_slot = tmp.slot;

DROP TEMPORARY TABLE tmp_kitting_operation_slots;