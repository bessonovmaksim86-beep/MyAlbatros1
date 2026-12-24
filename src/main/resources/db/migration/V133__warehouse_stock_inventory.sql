-- ============================================================
-- ИНВЕНТАРИЗАЦИЯ СКЛАДА: ПОЗИЦИИ, ВНЕСЁННЫЕ ПРЕДЫДУЩЕЙ ВЕРСИЕЙ
--
-- Раздел «Инвентаризация склада» вносит на полки номера, которые
-- были выданы до перехода на текущую программу: их нет в реестре,
-- а ряд нумерации новой программы уже пошёл дальше. Приход склада
-- такой приход не описывает — у прихода есть поставщик, ордер и
-- диапазон, зарезервированный в момент формирования партии, а
-- здесь номер известен заранее, документ отсутствует, и позиция
-- попадает на склад сразу, минуя входной контроль и оприходование.
--
-- Поэтому факт вносится отдельной парой колонок, а не отметкой
-- приёмки: accepted_at означает «кладовщик принял позицию после
-- БВК», а здесь приёмки не было вовсе — номер просто перенесён с
-- прежнего учёта. По inventory_at строка реестра, поиск номера и
-- паспорт отвечают на два вопроса: «этот номер выдавался
-- предыдущей версией?» и «с какого момента позиция числится на
-- складе?».
--
-- Граница вносимого ряда — стартовый номер классификатора
-- (миграция V86): новая программа выдаёт номера от него вверх,
-- значит всё, что ниже, занято прежним учётом и внесению не
-- мешает. Проверка держится в сервисе, а не в CHECK: стартовый
-- номер задаёт администратор и меняет его кнопкой «Скинуть до».
-- ============================================================

ALTER TABLE product_serials
    ADD COLUMN inventory_at DATETIME(6) NULL,
    ADD COLUMN inventory_by BIGINT NULL,
    ADD CONSTRAINT fk_product_serial_inventory_by
        FOREIGN KEY (inventory_by) REFERENCES app_users(id);

/*
 * Отметка «выдан предыдущей версией» живёт в журнале перемещений
 * отдельным типом: по паспорту изделия должно быть видно, что номер
 * не оприходован складом и не выпущен производством, а внесён при
 * инвентаризации. Слияние с RECEIVED лишило бы паспорт ответа,
 * откуда взялся номер.
 *
 * MySQL не дополняет CHECK, а заменяет его, поэтому перечень
 * повторяют целиком — иначе ранее записанные события перестали бы
 * проходить проверку.
 */
ALTER TABLE serial_movement_events
    DROP CHECK chk_sme_event_type;

ALTER TABLE serial_movement_events
    ADD CONSTRAINT chk_sme_event_type
        CHECK (
            event_type IN (
                'RECEIVED',
                'ISSUED',
                'INPUT_CONTROL_PASSED',
                'SCRAP_REQUESTED',
                'QUARANTINED',
                'RETURNED_TO_SUPPLIER',
                'REPAIR_ORDERED',
                'REPAIR_DONE',
                'REPAIR_CANCELLED',
                'KITTED_TO_REPAIR_ZNP',
                'IN_PRODUCTION',
                'ENTERED_INSTRUMENT',
                'ACCEPTED',
                'CELL_READY',
                'TRANSFERRED_TO_WAREHOUSE',
                'RETURNED_TO_QUARANTINE',
                'RELEASE_CANCELLED',
                'UNIT_TRANSFERRED',
                'UNIT_ACCEPTED',
                'UNIT_REJECTED',
                'OPERATION_COMPLETED',
                'RETURNED_TO_REWORK',
                'SYSTEM_CREATED',
                'ENTERED_SYSTEM',
                'MOVED_TO_SGP',
                'ISSUED_TO_ORDER',
                'ISSUED_TO_SYSTEM',
                'SGP_ISSUE_CANCELLED',
                'INVENTORIZED'
            )
        );