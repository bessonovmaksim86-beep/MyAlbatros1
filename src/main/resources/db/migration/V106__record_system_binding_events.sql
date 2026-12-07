-- ============================================================
-- V106 — РОЖДЕНИЕ СИСТЕМЫ И ВХОД ИЗДЕЛИЯ В СИСТЕМУ
--
-- Система собирается на операции привязки (настройка): исполнитель
-- вводит номер прибора (или несколько датчиков), система получает
-- серийный номер, а её состав записывается в
-- production_item_links (V17, служебные колонки V104).
--
-- До этого типа журнал не показывал ни рождения системы, ни входа
-- датчика в систему. Паспорт датчика обрывался на выпуске: по
-- хронологии нельзя было узнать, в какую систему вошёл номер и
-- когда, — ровно та же дыра, что закрыл ENTERED_INSTRUMENT для
-- ячейки и прибора (V94).
--
-- Добавлены два типа:
--   SYSTEM_CREATED  — номер системы родился на операции привязки
--                     (пишется на саму систему);
--   ENTERED_SYSTEM  — датчик или прибор вошёл в систему
--                     (пишется на составную часть, пара к
--                     ENTERED_INSTRUMENT).
--
-- Снятие привязки отдельного типа не получает: правка номера — тот
-- же шаг с новой записью, вторая строка того же шага удвоила бы
-- хронологию (см. V94).
--
-- MySQL не дополняет CHECK, а заменяет его, поэтому перечень
-- повторяется целиком — иначе ранее записанные события перестали бы
-- проходить проверку.
-- ============================================================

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
                'ENTERED_SYSTEM'
            )
        );
