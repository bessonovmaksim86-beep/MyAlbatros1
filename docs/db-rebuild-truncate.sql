-- ============================================================
-- Очистка ВСЕХ таблиц текущей базы перед загрузкой дампа данных.
-- Таблицу flyway_schema_history НЕ трогает: её ведёт Flyway.
--
-- Зачем нужен: миграции V1..V102 заполняют справочники
-- (пользователи, подразделения, поставщики, операции), а дамп
-- содержит те же строки уже с рабочими id. Без очистки загрузка
-- дампа упадёт на уникальных ключах (ERROR 1062).
--
-- Запуск:  mysql -uroot -p<пароль> production_system < db-rebuild-truncate.sql
-- ============================================================
SET NAMES utf8mb4;
-- Итоговый контрольный запрос склеивает ~90 подзапросов, стандартных
-- 1024 байт GROUP_CONCAT на это не хватает.
SET SESSION group_concat_max_len = 1048576;

DROP PROCEDURE IF EXISTS sp_truncate_all_tables;

DELIMITER $$

CREATE PROCEDURE sp_truncate_all_tables()
BEGIN
    DECLARE done INT DEFAULT 0;
    DECLARE tname VARCHAR(128);

    DECLARE cur CURSOR FOR
        SELECT table_name
        FROM information_schema.tables
        WHERE table_schema = DATABASE()
          AND table_type = 'BASE TABLE'
          AND table_name <> 'flyway_schema_history'
        ORDER BY table_name;

    DECLARE CONTINUE HANDLER FOR NOT FOUND SET done = 1;

    SET FOREIGN_KEY_CHECKS = 0;

    OPEN cur;
    truncate_loop: LOOP
        FETCH cur INTO tname;
        IF done = 1 THEN
            LEAVE truncate_loop;
        END IF;
        SET @sql = CONCAT('TRUNCATE TABLE `', tname, '`');
        PREPARE stmt FROM @sql;
        EXECUTE stmt;
        DEALLOCATE PREPARE stmt;
    END LOOP;
    CLOSE cur;

    SET FOREIGN_KEY_CHECKS = 1;
END$$

DELIMITER ;

CALL sp_truncate_all_tables();
DROP PROCEDURE sp_truncate_all_tables;

-- Сколько строк осталось во всех таблицах (должно быть 0)
SET @sql = (SELECT CONCAT('SELECT ', GROUP_CONCAT(agg SEPARATOR ' + '), ' AS rows_left_after_truncate')
            FROM (
                SELECT CONCAT('(SELECT COUNT(*) FROM `', table_name, '`)') AS agg
                FROM information_schema.tables
                WHERE table_schema = DATABASE()
                  AND table_type = 'BASE TABLE'
                  AND table_name <> 'flyway_schema_history'
            ) x);
PREPARE stmt FROM @sql;
EXECUTE stmt;
DEALLOCATE PREPARE stmt;
