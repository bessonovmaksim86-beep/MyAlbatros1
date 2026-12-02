-- ============================================================
-- Диагностика схемы после удаления строк из flyway_schema_history
-- Выполнять на проблемной машине ПЕРЕД любым восстановлением.
-- Результат: колонка present = 1, если объект/данные на месте.
-- ============================================================
USE production_system;
SET NAMES utf8mb4;

-- Миграции 92–102: таблицы, колонки, ограничения
SELECT 'V92  operation_control_params.cell_mode_key' AS obj,
       COUNT(*) AS present
FROM information_schema.columns
WHERE table_schema='production_system'
  AND table_name='operation_control_params'
  AND column_name='cell_mode_key'
UNION ALL
SELECT 'V92  uk_ocp_row_param_cell', COUNT(*)
FROM information_schema.table_constraints
WHERE table_schema='production_system' AND constraint_name='uk_ocp_row_param_cell'
UNION ALL
SELECT 'V93  input_control_components_journal', COUNT(*)
FROM information_schema.tables
WHERE table_schema='production_system' AND table_name='input_control_components_journal'
UNION ALL
SELECT 'V94  chk_sme_event_type полный (включает 87/89 типы)', COUNT(*)
FROM information_schema.check_constraints
WHERE constraint_schema='production_system'
  AND constraint_name='chk_sme_event_type'
  AND check_clause LIKE '%OPERATION_COMPLETED%'
  AND check_clause LIKE '%SCRAP_REQUESTED%'
  AND check_clause LIKE '%RETURNED_TO_REWORK%'
  AND check_clause LIKE '%ENTERED_INSTRUMENT%'
UNION ALL
SELECT 'V96  chk_production_order_znp_kind', COUNT(*)
FROM information_schema.table_constraints
WHERE table_schema='production_system' AND constraint_name='chk_production_order_znp_kind'
UNION ALL
SELECT 'V95  cell_receiving_batches.deleted', COUNT(*)
FROM information_schema.columns
WHERE table_schema='production_system'
  AND table_name='cell_receiving_batches'
  AND column_name='deleted'
UNION ALL
SELECT 'V97  product_classifier.print_number_over_qr', COUNT(*)
FROM information_schema.columns
WHERE table_schema='production_system'
  AND table_name='product_classifier'
  AND column_name='print_number_over_qr'
UNION ALL
SELECT 'V98  dtm3 search_parameters = 1,6,11,13', COUNT(*)
FROM sensor_catalog
WHERE search_parameters = '1,6,11,13'
UNION ALL
SELECT 'V99  work_without_plan', COUNT(*)
FROM information_schema.tables
WHERE table_schema='production_system' AND table_name='work_without_plan'
UNION ALL
SELECT 'V100 znp_import_rows', COUNT(*)
FROM information_schema.tables
WHERE table_schema='production_system' AND table_name='znp_import_rows'
UNION ALL
SELECT 'V101 order_import_rows', COUNT(*)
FROM information_schema.tables
WHERE table_schema='production_system' AND table_name='order_import_rows'
UNION ALL
SELECT 'V102 order_import_rows.document_title', COUNT(*)
FROM information_schema.columns
WHERE table_schema='production_system'
  AND table_name='order_import_rows'
  AND column_name='document_title'
UNION ALL
-- Фактические данные — подтверждают, что БД не пустая
SELECT 'данные  app_users', COUNT(*) FROM app_users
UNION ALL
SELECT 'данные  production_orders', COUNT(*) FROM production_orders
UNION ALL
SELECT 'данные  product_serials', COUNT(*) FROM product_serials
UNION ALL
SELECT 'данные  serial_movement_events', COUNT(*) FROM serial_movement_events
UNION ALL
SELECT 'данные  order_import_rows', COUNT(*) FROM order_import_rows;
