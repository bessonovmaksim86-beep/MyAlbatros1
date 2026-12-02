-- ============================================================
-- Проверка ПОЛНОТЫ загрузки данных после пересоздания базы
-- production_system.
--
-- Смысл: mysqldump пишет таблицы в алфавитном порядке и mysql
-- останавливается на первой же ошибке INSERT. Если загрузка
-- оборвалась, все таблицы после точки обрыва пусты или неполны,
-- а ссылки (FK) в уже загруженных таблицах ведут на отсутствующие
-- строки -- Hibernate отвечает на это FetchNotFoundException.
--
-- Запуск (из корня проекта):
--   mysql -uroot -p<pass> --default-character-set=utf8mb4 -t production_system < docs\db-data-load-check.sql
-- ============================================================
SET NAMES utf8mb4;
SET SESSION group_concat_max_len = 1048576;

-- ------------------------------------------------------------
-- 0. Быстрая проверка для GUI-клиента (без PREPARE).
--    Вставьте весь блок в HeidiSQL/MySQL Workbench и выполните.
--    Нужна выбранная база: USE production_system;
-- ------------------------------------------------------------

-- 0.1. Сколько строк и до какого id дошла каждая ключевая таблица.
--      Референс (локально):
--      product_classifier    750 строк, id 1001–1909
--      product_serials       116 строк
--      production_orders     32 строки
--      serial_movement_events 403 строки
--      order_import_rows     355 строк
--      znp_import_rows       13 строк
--      Если после какой-то таблицы счётчик = 0 — загрузка оборвалась.
-- ------------------------------------------------------------
--    Внимание: алиас назван rows_cnt, а не rows -- ROWS в MySQL 8.0
--    зарезервировано, "AS rows" даёт ERROR 1064.
SELECT 
  'product_classifier'    AS tbl, COUNT(*) AS rows_cnt, MIN(id) AS min_id, MAX(id) AS max_id
FROM product_classifier
UNION ALL
SELECT 'product_serials',       COUNT(*), MIN(id), MAX(id) FROM product_serials
UNION ALL
SELECT 'production_orders',     COUNT(*), MIN(id), MAX(id) FROM production_orders
UNION ALL
SELECT 'serial_movement_events',COUNT(*), MIN(id), MAX(id) FROM serial_movement_events
UNION ALL
SELECT 'order_import_rows',     COUNT(*), MIN(id), MAX(id) FROM order_import_rows
UNION ALL
SELECT 'znp_import_rows',       COUNT(*), MIN(id), MAX(id) FROM znp_import_rows
UNION ALL
SELECT 'customer_order_items',  COUNT(*), MIN(id), MAX(id) FROM customer_order_items
UNION ALL
SELECT 'production_order_items',COUNT(*), MIN(id), MAX(id) FROM production_order_items;

-- 0.2. Откуда берётся ссылка на отсутствующий product_classifier.id = 1908.
--      Пустой результат = нет ссылок на 1908 (сирот не в этих таблицах).
--      Строка с id = конкретная строка, которую Hibernate дёргает.
-- ------------------------------------------------------------
SELECT 'customer_order_items'   AS src, id, product_classifier_id AS ref_id
FROM customer_order_items WHERE product_classifier_id = 1908
UNION ALL
SELECT 'product_serials',        id, product_classifier_id FROM product_serials WHERE product_classifier_id = 1908
UNION ALL
SELECT 'production_orders',      id, product_classifier_id FROM production_orders WHERE product_classifier_id = 1908
UNION ALL
SELECT 'production_order_items', id, product_classifier_id FROM production_order_items WHERE product_classifier_id = 1908
UNION ALL
SELECT 'order_import_rows',      id, classifier_id           FROM order_import_rows WHERE classifier_id = 1908;

-- ------------------------------------------------------------
-- 1. Строки в каждой таблице, в том же порядке, в каком их
--    пишет mysqldump. Ищите место, где счётчики резко
--    обрываются на нуль -- это точка остановки загрузки.
-- ------------------------------------------------------------
SET @sql = (SELECT CONCAT('SELECT ', GROUP_CONCAT(q SEPARATOR ', '), ' FROM DUAL')
            FROM (
                SELECT CONCAT('(SELECT COUNT(*) FROM `', table_name, '`) AS `',
                              table_name, '`') AS q
                FROM information_schema.tables
                WHERE table_schema = DATABASE()
                  AND table_type = 'BASE TABLE'
                  AND table_name <> 'flyway_schema_history'
                ORDER BY table_name
            ) x);
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

-- ------------------------------------------------------------
-- 2. Классификатор: сколько строк и до какого id дошло.
--    Нормально: id от 1001 до 1909, 750 строк.
-- ------------------------------------------------------------
SELECT COUNT(*) AS classifier_rows, MIN(id) AS min_id, MAX(id) AS max_id
FROM product_classifier;

SELECT id AS existing_tail_id
FROM product_classifier
WHERE id >= 1890
ORDER BY id;

-- ------------------------------------------------------------
-- 3. Какие FK ведут на product_classifier и что будет при
--    удалении строки классификатора (RESTRICT = удалить строку
--    при живых ссылках нельзя, NULL/SET NULL = можно).
-- ------------------------------------------------------------
SELECT k.table_name,
       k.column_name,
       k.constraint_name,
       r.delete_rule
FROM information_schema.key_column_usage k
JOIN information_schema.referential_constraints r
  ON r.constraint_schema = k.constraint_schema
 AND r.constraint_name  = k.constraint_name
WHERE k.table_schema = DATABASE()
  AND k.referenced_table_name = 'product_classifier'
ORDER BY k.table_name, k.column_name;

-- ------------------------------------------------------------
-- 4. Сироты: строки, ссылающиеся на отсутствующий классификатор.
--    Пустой результат = ссылки целы, и тогда отсутствующий
--    1908 читается из колонки БЕЗ FK-ограничения (см. раздел 5).
-- ------------------------------------------------------------
SET @sql = (SELECT CONCAT('SELECT * FROM (', GROUP_CONCAT(q SEPARATOR ' UNION ALL '),
                          ') refs WHERE missing_rows > 0 ORDER BY missing_rows DESC')
            FROM (
                SELECT CONCAT('SELECT ''', k.table_name, '.', k.column_name,
                              ''' AS ref_column, COUNT(*) AS missing_rows FROM `',
                              k.table_name, '` t WHERE t.`', k.column_name,
                              '` IS NOT NULL AND NOT EXISTS (SELECT 1 FROM product_classifier p WHERE p.id = t.`',
                              k.column_name, '`)') AS q
                FROM information_schema.key_column_usage k
                WHERE k.table_schema = DATABASE()
                  AND k.referenced_table_name = 'product_classifier'
                GROUP BY k.table_name, k.column_name
            ) x);
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;

-- ------------------------------------------------------------
-- 5. То же, но по всем колонкам с classifier в имени -- на
--    случай, если ограничение FK в базе отсутствует.
-- ------------------------------------------------------------
SET @sql = (SELECT CONCAT('SELECT * FROM (', GROUP_CONCAT(q SEPARATOR ' UNION ALL '),
                          ') refs WHERE missing_rows > 0 ORDER BY missing_rows DESC')
            FROM (
                SELECT CONCAT('SELECT ''', c.table_name, '.', c.column_name,
                              ''' AS ref_column, COUNT(*) AS missing_rows FROM `',
                              c.table_name, '` t WHERE t.`', c.column_name,
                              '` IS NOT NULL AND NOT EXISTS (SELECT 1 FROM product_classifier p WHERE p.id = t.`',
                              c.column_name, '`)') AS q
                FROM information_schema.columns c
                JOIN information_schema.tables t
                  ON t.table_schema = c.table_schema AND t.table_name = c.table_name
                 AND t.table_type = 'BASE TABLE'
                WHERE c.table_schema = DATABASE()
                  AND c.column_name LIKE '%classifier%'
                  AND c.data_type IN ('bigint', 'int')
                  AND c.table_name <> 'product_classifier'
                GROUP BY c.table_name, c.column_name
            ) x);
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
