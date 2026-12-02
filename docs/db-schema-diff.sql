-- ============================================================
-- Сравнение накопленной схемы с чистым прогоном V1..V102.
--
-- Зачем: если на машине схему правили вручную (колонка или таблица
-- в обход миграций), то после пересоздания базы такой колонки не
-- будет, и загрузка дампа данных упадёт на "Unknown column".
-- Проверка делается ДО удаления базы.
--
-- Подготовка второй базы (имена production_system и
-- production_system_fresh при необходимости поправьте ниже):
--   mysql -uroot -p<pass> -e "CREATE DATABASE production_system_fresh DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci"
--   mvn -o -q flyway:migrate -Dflyway.url=jdbc:mysql://localhost:3306/production_system_fresh -Dflyway.user=root -Dflyway.password=<pass> -Dflyway.locations=filesystem:src/main/resources/db/migration
--
-- Запуск сравнения:
--   mysql -uroot -p<pass> -t < docs\db-schema-diff.sql
--
-- Нормальный результат: во всех разделах пусто.
-- Очистка после проверки:
--   mysql -uroot -p<pass> -e "DROP DATABASE production_system_fresh"
-- ============================================================
SET NAMES utf8mb4;

SELECT '1. таблицы только в НАКОПЛЕННОЙ базе' AS section;
SELECT t.table_name AS only_in_old
FROM information_schema.tables t
WHERE t.table_schema = 'production_system'
  AND t.table_type = 'BASE TABLE'
  AND t.table_name NOT IN ('flyway_schema_history', 'flyway_schema_history_bak_20260922')
  AND t.table_name NOT IN (SELECT table_name FROM information_schema.tables
                           WHERE table_schema = 'production_system_fresh');

SELECT '2. таблицы только в НОВОЙ базе' AS section;
SELECT t.table_name AS only_in_new
FROM information_schema.tables t
WHERE t.table_schema = 'production_system_fresh'
  AND t.table_type = 'BASE TABLE'
  AND t.table_name <> 'flyway_schema_history'
  AND t.table_name NOT IN (SELECT table_name FROM information_schema.tables
                           WHERE table_schema = 'production_system');

SELECT '3. колонки только в НАКОПЛЕННОЙ базе' AS section;
SELECT c.table_name, c.column_name, c.column_type
FROM information_schema.columns c
WHERE c.table_schema = 'production_system'
  AND EXISTS (SELECT 1 FROM information_schema.tables t
              WHERE t.table_schema = 'production_system_fresh' AND t.table_name = c.table_name)
  AND NOT EXISTS (SELECT 1 FROM information_schema.columns c2
                  WHERE c2.table_schema = 'production_system_fresh'
                    AND c2.table_name = c.table_name AND c2.column_name = c.column_name)
ORDER BY c.table_name, c.column_name;

SELECT '4. колонки только в НОВОЙ базе' AS section;
SELECT c.table_name, c.column_name, c.column_type
FROM information_schema.columns c
WHERE c.table_schema = 'production_system_fresh'
  AND EXISTS (SELECT 1 FROM information_schema.tables t
              WHERE t.table_schema = 'production_system' AND t.table_name = c.table_name)
  AND NOT EXISTS (SELECT 1 FROM information_schema.columns c2
                  WHERE c2.table_schema = 'production_system'
                    AND c2.table_name = c.table_name AND c2.column_name = c.column_name)
ORDER BY c.table_name, c.column_name;

SELECT '5. колонки с РАЗНЫМ типом' AS section;
SELECT c1.table_name, c1.column_name,
       c1.column_type AS type_in_old, c2.column_type AS type_in_new
FROM information_schema.columns c1
JOIN information_schema.columns c2
  ON c2.table_schema = 'production_system_fresh'
 AND c2.table_name = c1.table_name
 AND c2.column_name = c1.column_name
WHERE c1.table_schema = 'production_system'
  AND c1.column_type <> c2.column_type
ORDER BY c1.table_name, c1.column_name;

SELECT '6. CHECK-ограничения: различия' AS section;
SELECT k1.constraint_name, k1.check_clause AS in_old, k2.check_clause AS in_new
FROM information_schema.check_constraints k1
LEFT JOIN information_schema.check_constraints k2
  ON k2.constraint_schema = 'production_system_fresh'
 AND k2.constraint_name = k1.constraint_name
WHERE k1.constraint_schema = 'production_system'
  AND (k2.check_clause IS NULL OR k2.check_clause <> k1.check_clause)
ORDER BY k1.constraint_name;
