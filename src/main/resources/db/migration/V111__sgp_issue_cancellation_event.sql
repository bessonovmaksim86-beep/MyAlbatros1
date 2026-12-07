-- ============================================================
-- СКЛАД ГП: ОТКАТ ВЫДАЧИ ПОЗИЦИИ
--
-- Позицию со склада ГП выдают двумя путями: в состав заказ-наряда
-- покупателя или под сборку системы. Обе выдачи обратимы, пока цех
-- настройки не подтвердил номер изделия, — до этого момента позиция
-- лежит «выданной» только на бумаге, и ошибочную выдачу обязан можно
-- снять со склада, иначе кладовщик чинил бы её правкой реестра.
--
-- После привязки откат со склада закрыт: состав изделия меняет цех
-- своей отвязкой, иначе склад снял бы позицию из уже собранного
-- изделия.
--
-- Событие одно на оба случая: смысл у откатa один — позиция вернулась
-- на склад, — а из чего именно её возвращали читается хронологией
-- (предшествует ISSUED_TO_ORDER либо ISSUED_TO_SYSTEM). Отдельный тип
-- на каждую ветвь удвоил бы CHECK, не добавив паспорту ни одного
-- ответа — тот же приём, что с отказом от RE_QUARANTINED (V42).
--
-- MySQL не дополняет CHECK, а заменяет его, поэтому перечень
-- повторяют целиком — иначе ранее записанные события перестали бы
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
                'ENTERED_SYSTEM',
                'MOVED_TO_SGP',
                'ISSUED_TO_ORDER',
                'ISSUED_TO_SYSTEM',
                'SGP_ISSUE_CANCELLED'
            )
        );
