-- ============================================================
-- ПЕРЕМЕЩЕНИЕ КОМПЛЕКТУЮЩИХ В 1С: РАСПРЕДЕЛЕНИЕ, ЗАДАНИЯ, НАСТРОЙКИ
--
-- Контролёр БВК разбирает заявку входного контроля по количеству:
-- часть позиции идёт на склад, часть — в изолятор брака, часть —
-- обратно поставщику. В 1С каждому направлению соответствует свой
-- документ «Перемещение товаров», потому что у перемещения один
-- склад-получатель: годное уезжает на «Склад ТМЦ», а весь брак —
-- в «Изолятор брака». Значит из одной заявки получается до двух
-- документов, и их нельзя смешивать в одном.
--
-- 1. input_control_component_moves — сколько и куда.
--    Строка заявки получает построчное распределение количества, по
--    образцу подборок ячеек: там направление задаёт перечень
--    серийных номеров, здесь — просто число, потому что
--    комплектующие несёрные.
--
-- 2. onec_move_tasks — история оформления.
--    Каждое нажатие «Оформить в 1С» оставляет след: что, кому и в
--    каком режиме (только записать или провести) было передано. Без
--    истории контролёр не отличил бы «я это уже оформлял» от «надо
--    ещё раз», а повторный документ в 1С — ошибка, которую замечают
--    только при инвентаризации.
--
-- 3. onec_settings — реквизиты документа.
--    Склады, счета учёта, подразделение и режим проведения живут в
--    таблице, а не в коде: их подбирают при первом же пробном
--    проведении, и правка не должна требовать пересборки приложения.
-- ============================================================

-- ------------------------------------------------------------
-- 1. РАСПРЕДЕЛЕНИЕ КОЛИЧЕСТВА ПОЗЫЦИИ ПО НАПРАВЛЕНИЯМ
-- ------------------------------------------------------------

CREATE TABLE input_control_component_moves (
    id              BIGINT        NOT NULL AUTO_INCREMENT,

    /* Заявка журнала, из которой перемещают. Удаление заявки
       снимает и распределение: осиротевшие количества не должен
       видеть ни один перечень. */
    component_id    BIGINT        NOT NULL,

    /* Направление: GOOD — на склад, ISOLATOR — в изолятор брака,
       SUPPLIER_RETURN — возврат поставщику, FINAL_SCRAP —
       окончательный брак.

       Последние три в 1С едут в один и тот же «Изолятор брака»
       (см. V114: окончательность — признак, а не отдельный склад),
       но различаются в журнале: у возврата поставщику позиция с
       базы снимается, а у изолятора ждёт решения. */
    destination     VARCHAR(20)   NOT NULL,

    /* Количество в единицах учёта позиции. Целое, как и все
       количества этого журнала (total_quantity, checked_quantity):
       дробных комплектующих в приёмке нет. */
    quantity        INT           NOT NULL,

    note            VARCHAR(500)  NULL,

    created_at      DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6),

    /* Кто внёс распределение: разбор позиции ведёт конкретный
       контролёр, и количество брака без подписи спорно. */
    created_by      BIGINT        NULL,

    CONSTRAINT pk_component_moves
        PRIMARY KEY (id),

    CONSTRAINT fk_component_moves_component
        FOREIGN KEY (component_id)
            REFERENCES input_control_components_journal (id)
            ON DELETE CASCADE,

    CONSTRAINT fk_component_moves_author
        FOREIGN KEY (created_by)
            REFERENCES app_users (id),

    /* Направление обязано быть известным: список закрытый, и
       опечатка в коде исхода cheaper обходится на вставке, чем в
       разобранном документе 1С. */
    CONSTRAINT ck_component_moves_destination
        CHECK (destination IN
            ('GOOD', 'ISOLATOR', 'SUPPLIER_RETURN', 'FINAL_SCRAP')),

    /* Ноль бессмысленен: строка «переместить 0 штук» только
       занимает место в перечне и портит сумму распределения. */
    CONSTRAINT ck_component_moves_quantity
        CHECK (quantity > 0),

    INDEX idx_component_moves_component (component_id, destination)

) ENGINE = InnoDB
  DEFAULT CHARACTER SET utf8mb4
  COLLATE utf8mb4_unicode_ci;


-- ------------------------------------------------------------
-- 2. ИСТОРИЯ ОФОРМЛЕНИЯ ПЕРЕМЕЩЕНИЙ В 1С
-- ------------------------------------------------------------

CREATE TABLE onec_move_tasks (
    id              BIGINT        NOT NULL AUTO_INCREMENT,

    /* Заявка — источник документа. Одна заявка порождает задачи
       сколько угодно раз (переподготовка, отказ по остаткам),
       поэтому ссылка не уникальна: история обязана хранить каждую
       попытку, а не только последнюю. */
    component_id    BIGINT        NOT NULL,

    /* Направление этой задачи: из него берут склад-получатель. */
    destination     VARCHAR(20)   NOT NULL,

    /* Сумма направления на момент формирования. Хранится копией, а
       не читается из распределения: распределение правят после
       оформления, а документ в 1С уже ушёл с конкретным числом. */
    quantity        INT           NOT NULL,

    /* Наименования складов, подставленные в документ. Раздельно от
       настроек: склады переключают, а уже оформленные документы
       должны остаться читаемыми в прежнем виде. */
    warehouse_from  VARCHAR(255)  NULL,
    warehouse_to    VARCHAR(255)  NULL,

    /* Признак на момент формирования: проводить документ или только
       открыть заполненным. Настройка меняется, история — нет. */
    post_document   BOOLEAN       NOT NULL DEFAULT FALSE,

    /* Готовый текст для вставки в табличную часть перемещения.
       Буфер обмена живёт секунды и принадлежит одному человеку,
       поэтому он не источник истины: здесь лежит тот же текст,
       чтобы документ можно было восстановить, не пересобирая
       распределение. */
    payload         TEXT          NULL,

    /* FORMED — сформировано и отдано контролёру;
       COPIED — контролёр забрал текст в буфер;
       CONFIRMED — контролёр подтвердил, что документ в 1С создан. */
    status          VARCHAR(20)   NOT NULL DEFAULT 'FORMED',

    error_note      VARCHAR(1000) NULL,

    created_at      DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    created_by      BIGINT        NULL,
    confirmed_at    DATETIME(6)   NULL,

    CONSTRAINT pk_onec_move_tasks
        PRIMARY KEY (id),

    CONSTRAINT fk_onec_move_tasks_component
        FOREIGN KEY (component_id)
            REFERENCES input_control_components_journal (id)
            ON DELETE CASCADE,

    CONSTRAINT fk_onec_move_tasks_author
        FOREIGN KEY (created_by)
            REFERENCES app_users (id),

    CONSTRAINT ck_onec_move_tasks_status
        CHECK (status IN ('FORMED', 'COPIED', 'CONFIRMED', 'ERROR')),

    INDEX idx_onec_move_tasks_component (component_id, created_at),
    INDEX idx_onec_move_tasks_status (status, id)

) ENGINE = InnoDB
  DEFAULT CHARACTER SET utf8mb4
  COLLATE utf8mb4_unicode_ci;


-- ------------------------------------------------------------
-- 3. РЕКВИЗИТЫ ДОКУМЕНТА ПЕРЕМЕЩЕНИЯ

-- Значения ниже — те, что показаны на форме типового перемещения
-- базы «Альбатрос»: оба склада, подразделение ОТК, счета 10.01 и
-- качество «Новый». Счета учёта — 10.01, а не 10.04: на обоих
-- скриншотах проведённого документа в «Счет учета отп.» и
-- «Счет учета получ.» стоит 10.01.
-- ------------------------------------------------------------

CREATE TABLE onec_settings (
    setting_key     VARCHAR(80)   NOT NULL,
    setting_value   VARCHAR(500)  NULL,
    updated_at      DATETIME(6)   NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
                                ON UPDATE CURRENT_TIMESTAMP(6),

    CONSTRAINT pk_onec_settings
        PRIMARY KEY (setting_key)

) ENGINE = InnoDB
  DEFAULT CHARACTER SET utf8mb4
  COLLATE utf8mb4_unicode_ci;

INSERT INTO onec_settings (setting_key, setting_value) VALUES
    ('move.organization',        'АО "Альбатрос"'),
    ('move.warehouse.from',      'Склад БВК'),
    ('move.warehouse.good',      'Склад ТМЦ'),
    ('move.warehouse.isolator',  'Изолятор брака'),
    ('move.division',            'ОТК'),
    ('move.account.from',        '10.01'),
    ('move.account.to',          '10.01'),
    ('move.quality',             'Новый'),

    /* Проводить ли документ перемещения. Снято по умолчанию:
       первое оформление проверяют глазами в открытой форме, и
       автоматическое проведение до этой проверки выдало бы
       документы, которые потом править сторнированием. */
    ('move.post_document',       'false'),

    /* Отражение в регистрах учёта — как на типовой форме:
       управленческий и бухгалтерский, налоговый выключен. */
    ('move.reflect.accounting',  'true'),
    ('move.reflect.tax',         'false');
