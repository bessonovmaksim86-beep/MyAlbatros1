-- ============================================================
-- V123 -- КОНСТРУКТОР МЕНЮ РОЛЕЙ И НОВЫЕ РОЛИ
--
-- Администратор настраивает боковое меню каждой роли: какие
-- пункты показывать и в каком порядке. Состав пунктов хранится
-- в role_menu_items по ключу роли: для стандартных ролей это
-- имя перечисления Role, для новых ролей — "CUSTOM:<id>".
-- Пустой набор строк означает «меню по умолчанию» (его рисует
-- шаблон модуля), поэтому существующие роли не требуют
-- начального заполнения.
--
-- Новые роли не могут появиться в перечислении Role (оно
-- зашито в права доступа), поэтому заводится справочник
-- custom_roles с базовой ролью: права и модуль берутся у
-- базовой роли, а меню настраивается своё. Учётная запись
-- может быть привязана к такой роли через custom_role_id.
-- ============================================================

CREATE TABLE custom_roles
(
    id         BIGINT       NOT NULL AUTO_INCREMENT,
    code       VARCHAR(50)  NOT NULL,
    name       VARCHAR(255) NOT NULL,
    base_role  VARCHAR(50)  NOT NULL,
    active     BOOLEAN      NOT NULL,
    created_at DATETIME(6)  NOT NULL,

    CONSTRAINT pk_custom_roles
        PRIMARY KEY (id),

    CONSTRAINT uk_custom_role_code
        UNIQUE (code),

    CONSTRAINT uk_custom_role_name
        UNIQUE (name)
) ENGINE = InnoDB
  DEFAULT CHARACTER SET utf8mb4
  COLLATE utf8mb4_unicode_ci;

CREATE TABLE role_menu_items
(
    id          BIGINT       NOT NULL AUTO_INCREMENT,
    role_key    VARCHAR(120) NOT NULL,
    item_key    VARCHAR(120) NOT NULL,
    group_title VARCHAR(255) NULL,
    sort_order  INT          NOT NULL,

    CONSTRAINT pk_role_menu_items
        PRIMARY KEY (id),

    CONSTRAINT uk_role_menu_item
        UNIQUE (role_key, item_key),

    INDEX idx_role_menu_items_role
        (role_key, sort_order)
) ENGINE = InnoDB
  DEFAULT CHARACTER SET utf8mb4
  COLLATE utf8mb4_unicode_ci;

CREATE TABLE role_menu_settings
(
    role_key   VARCHAR(120) NOT NULL,
    updated_at DATETIME(6)  NOT NULL,

    CONSTRAINT pk_role_menu_settings
        PRIMARY KEY (role_key)
) ENGINE = InnoDB
  DEFAULT CHARACTER SET utf8mb4
  COLLATE utf8mb4_unicode_ci;

ALTER TABLE app_users
    ADD COLUMN custom_role_id BIGINT NULL;

ALTER TABLE app_users
    ADD CONSTRAINT fk_app_user_custom_role
        FOREIGN KEY (custom_role_id)
            REFERENCES custom_roles (id);

ALTER TABLE app_users
    ADD INDEX idx_app_user_custom_role (custom_role_id);
