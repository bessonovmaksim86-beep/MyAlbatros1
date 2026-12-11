-- ============================================================
-- V121 -- ОТДЕЛ «СКЛАД ГОТОВОЙ ПРОДУКЦИИ» В СЛУЖБЕ СГД
--
-- Склад готовой продукции числился за службой коммерческого
-- директора (SCD): отдел был там единственный заведённым для СГП, и
-- учётная запись руководителя СГП (SGP_MASTER) с этим отделом
-- получала бы границу сотрудников и распределения работ в чужой
-- службе. Отдел переносится в службу генерального директора (SGD) —
-- там же заведены склад полуфабрикатов и склад комплектации.
--
-- Служба коммерческого директора остаётся без изменений: её строки
-- справочника служб не трогаются, меняется только служба у отдела.
--
-- Код отдела сохранён прежним (FINISHED_PRODUCT_WAREHOUS): на него
-- ссылается WorkshopStaffService#ROLE_UNIT_CODES, и смена кода
-- отвязала бы существующие учётные записи.
--
-- Перенос идемпотентен: повторное применение не меняет строку, а на
-- чистой базе отдел создаётся, если его нет вовсе.
-- ============================================================

UPDATE organization_units ou
JOIN production_services ps
  ON ps.code = 'SGD'
SET ou.service_id = ps.id
WHERE ou.code = 'FINISHED_PRODUCT_WAREHOUS'
  AND ou.service_id <> ps.id;

INSERT INTO organization_units
    (code, name, service_id, active)
SELECT 'FINISHED_PRODUCT_WAREHOUS',
       'Склад готовой продукции',
       ps.id,
       TRUE
FROM production_services ps
WHERE ps.code = 'SGD'
  AND NOT EXISTS (
      SELECT 1
      FROM organization_units ou
      WHERE ou.code = 'FINISHED_PRODUCT_WAREHOUS'
  );
