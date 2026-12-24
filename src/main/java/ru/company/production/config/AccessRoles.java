package ru.company.production.config;

import ru.company.production.entity.Role;

/**
 * Наборы ролей, которым открыт раздел.
 *
 * <p>Раньше правила перечисляли роли строками. Это два отдельных риска.
 *
 * <p><b>Строка не проверяется компилятором.</b> Опечатка в имени не ломает
 * сборку: {@code hasRole("SDP_SPP_MASTR")} просто никогда не совпадёт, и
 * роль молча теряет раздел. Симптом далёкий от причины — «у мастера
 * пропала страница», а ошибка живёт в другом файле.
 *
 * <p><b>Часть имён содержит кириллицу.</b> {@link Role#OMTSIK_С_MASTER} и
 * {@link Role#OMTSIK_С_EXECUTOR} названы буквой «С» (U+0421), а не
 * латинской «C» (U+0043). В строковом литерале эти символы неразличимы
 * глазами, сравнение в Spring Security точное, и роль с «не той» буквой в
 * списке доступа не получает — выглядит это как «правило есть, но оно не
 * работает».
 *
 * <p>Через {@code Role.*.name()} расхождение между enum и правилом
 * становится ошибкой компиляции. Имя ролей в правах остаётся строкой
 * только на выходе: Spring Security прибавляет к нему префикс {@code ROLE_}
 * и сравнивает со authorities, которые выдаёт
 * {@code SecurityConfig#userDetailsService()}.
 *
 * <p>Обоснование состава каждого набора — в {@code docs/security-access.md}
 * (разделы 4–10). Правильный порядок правил внутри фильтра важнее их
 * содержания: применяется первое совпадение.
 */
final class AccessRoles {

    /** Мастера цехов СДП: подготовка производства, сборка, настройка, испытания. */
    static final String[] SDP_WORKSHOP_MASTERS = {
            Role.SDP_SPP_MASTER.name(),
            Role.SDP_SA_MASTER.name(),
            Role.SDP_SC_MASTER.name(),
            Role.SDP_ST_MASTER.name()
    };

    /** Руководители складов: полуфабрикатов и комплектации. */
    static final String[] WAREHOUSE_HEADS = {
            Role.OMTSIK_MASTER.name(),
            Role.OMTSIK_С_MASTER.name(),
            Role.SGP_MASTER.name()
    };

    /**
     * Руководители подразделений цехового модуля: цеха, склады, бюро
     * контроля, отдел метрологии. Границы внутри модуля проходит
     * подразделение учётной записи, а не роль.
     */
    static final String[] UNIT_MANAGERS = concat(
            SDP_WORKSHOP_MASTERS,
            WAREHOUSE_HEADS,
            Role.SGM_MASTER.name(),
            Role.BVK_MASTER.name(),
            Role.BTK_MASTER.name());

    /**
     * Сотрудники, операции и производственный календарь подразделения.
     *
     * <p>Это {@link #UNIT_MANAGERS} плюс руководитель службы качества:
     * отдельное правило перед общим {@code /workshop/**} существует
     * именно ради него (docs/security-access.md, раздел 5). Наборы
     * разведены, потому что полный цеховой модуль SK_GENERAL по-прежнему
     * закрыт, и склейка в один список открыла бы ему {@code /workshop/**}
     * целиком.
     */
    static final String[] UNIT_SECTIONS = withExtra(
            UNIT_MANAGERS, Role.SK_GENERAL.name());

    /**
     * Роли, которым распределение работ поручено по службе: мастера
     * цехов СДП, руководители технологического бюро и диспетчерского
     * отдела.
     *
     * <p>Складов, бюро контроля, отдела метрологии и руководителя
     * службы качества здесь нет намеренно. В этих подразделениях
     * работу не распределяют: строку берут из перечня подразделения, а
     * любой сотрудник выполняет всё, что на нём есть (см.
     * {@code WorkshopDistributionPolicy#isUnitPool}). Закрепление за
     * конкретным человеком отрезало бы остальным доступ к работе,
     * поэтому раздела у них нет вовсе — ни пункта меню, ни адреса.
     */
    static final String[] DISTRIBUTION_MANAGERS = concat(
            SDP_WORKSHOP_MASTERS,
            new String[]{
                    Role.SDP_SERVICE_HEAD_TECHNOLOGY.name(),
                    Role.SDP_SERVICE_HEAD_DISPATCHER.name(),
                    Role.DISPATCHER.name()
            });

    /** Кладовщики: полуфабрикатов и комплектования. */
    static final String[] WAREHOUSE_EXECUTORS = {
            Role.OMTSIK_EXECUTOR.name(),
            Role.OMTSIK_С_EXECUTOR.name()
    };

    /**
     * Склад готовой продукции: руководитель и исполнитель.
     *
     * <p>Раздел СГП живёт внутри {@code /warehouse/sgp/**}, но общее
     * правило склада пускает только кладовщиков полуфабрикатов и
     * комплектации. Поэтому у СГП свой набор и своё правило, стоящее
     * перед общим: иначе пункты «Позиции на складе», «Выдача в состав
     * ЗП» и «Выдача прибора под систему» вели бы руководителя и
     * исполнителя СГП в 403.
     *
     * <p>Руководитель СГП при этом остаётся в {@link #WAREHOUSE_HEADS}:
     * цеховой модуль и распределение работ открываются ему как
     * руководителю подразделения, а не как кладовщику.
     */
    static final String[] SGP_STAFF = {
            Role.SGP_MASTER.name(),
            Role.SGP_EXECUTOR.name()
    };

    /**
     * Инвентаризация склада: раздел «Приборы» открыт и складам
     * полуфабрикатов/комплектации, и складу ГП.
     *
     * <p>Подменю живёт в общем модуле склада ({@code /warehouse/inventory}),
     * а его общее правило пускает только кладовщиков полуфабрикатов и
     * комплектации. Склад ГП вносит инвентаризацией приборы — ячейки и
     * подсборки на СГП не переносятся, их путь лежит через склад
     * полуфабрикатов и перемещение, — поэтому право на раздел
     * «Приборы» у СГП своё и стоит перед общим правилом.
     */
    static final String[] WAREHOUSE_INVENTORY = concat(
            WAREHOUSE_EXECUTORS, SGP_STAFF);

    /**
     * Отбраковка позиции склада: кладовщики и руководители обоих
     * складов (полуфабрикатов и комплектации).
     *
     * <p>Раздел ведут те, кто отвечает за наличие: кладовщик видит
     * позицию на полке, руководитель — брак партии целиком. Общее
     * правило {@code /warehouse/**} пускает только исполнителей, поэтому
     * у раздела своё правило: руководитель склада ведёт отбраковку
     * наравне с кладовщиком, а вердикт по заявке остаётся за бюро
     * контроля.
     *
     * <p>Склада готовой продукции в наборе нет: отбраковывают ячейки и
     * подсборки склада полуфабрикатов и комплектации, а готовые приборы
     * СГП ведёт по своим правилам.
     */
    static final String[] WAREHOUSE_SCRAP_STAFF = {
            Role.OMTSIK_EXECUTOR.name(),
            Role.OMTSIK_С_EXECUTOR.name(),
            Role.OMTSIK_MASTER.name(),
            Role.OMTSIK_С_MASTER.name()
    };

    /** Сотрудники бюро входного контроля: исполнитель и руководитель. */
    static final String[] BVK_STAFF = {
            Role.BVK_EXECUTOR.name(),
            Role.BVK_MASTER.name()
    };

    /**
     * Кто вправе вести партию входного контроля: взять её, провести
     * контроль и закрыть проверку.
     *
     * <p>Это {@link #BVK_STAFF} плюс начальник службы качества: решение
     * по партии принимают в бюро, но партию может закрыть и тот, кто её
     * не открывал, — владельцем карточки становится тот, кто её провёл
     * (см. {@code docs/security-access.md}, раздел 8).
     *
     * <p>Набор открыт и на чтение карточек: требовать права решать, не
     * дав доступа к экрану, означало бы 403 на ссылке в тот же момент,
     * как роль получила право проводить.
     */
    static final String[] INPUT_CONTROL_DECIDERS = withExtra(
            BVK_STAFF, Role.SK_GENERAL.name());

    /**
     * Сотрудники бюро технического контроля: исполнитель и руководитель.
     *
     * Набор держится отдельно от {@link #BVK_STAFF}, а не склеивается с
     * ним: реестры партий (входной контроль, изолятор, возврат) —
     * предмет ведения БВК, и общий набор открыл бы их контролёру БТК,
     * который там не работает. Собственный раздел у БТК пока один —
     * комплектование ремонтных ЗНП.
     */
    static final String[] BTK_STAFF = {
            Role.BTK_EXECUTOR.name(),
            Role.BTK_MASTER.name()
    };

    /** Контролёры, ведущие заявки на отбраковку: БВК и БТК, обе роли. */
    static final String[] DEFECT_REQUEST_STAFF = {
            Role.BVK_EXECUTOR.name(),
            Role.BVK_MASTER.name(),
            Role.BTK_EXECUTOR.name(),
            Role.BTK_MASTER.name()
    };

    /**
     * Очередь отбраковки для чтения: контролёры бюро плюс начальник
     * службы качества.
     *
     * <p>Руководителю службы качества открыты те же пункты меню, что
     * мастерам БВК и БТК, и очередь заявок он читает вместе с ними.
     * Решение по заявке остаётся за бюро: POST набора не касается
     * (docs/security-access.md, раздел 10).
     */
    static final String[] DEFECT_REQUEST_READERS = withExtra(
            DEFECT_REQUEST_STAFF, Role.SK_GENERAL.name());

    /**
     * Реестр комплектования БТК для чтения: обе роли бюро плюс
     * начальник службы качества (те же основания, что у
     * {@link #DEFECT_REQUEST_READERS}; docs, раздел 11).
     */
    static final String[] BTK_REGISTRY_READERS = withExtra(
            BTK_STAFF, Role.SK_GENERAL.name());

    private AccessRoles() {
    }

    /**
     * Склейка наборов: списки ролей в правилах пересекаются, и отдельный
     * набор на каждое правило означал бы, что новую роль цеха надо
     * дописывать в четыре места.
     */
    private static String[] concat(String[] first, String[] rest) {
        String[] result = new String[first.length + rest.length];
        System.arraycopy(first, 0, result, 0, first.length);
        System.arraycopy(rest, 0, result, first.length, rest.length);
        return result;
    }

    /**
     * Набор плюс одна роль отдельно: иначе единственное отличие двух
     * соседних правил пришлось бы описывать копированием всего списка,
     * и новую роль цеха дописывали бы в оба.
     */
    private static String[] withExtra(String[] base, String extra) {
        return concat(base, new String[]{extra});
    }

    private static String[] concat(
            String[] first,
            String[] second,
            String... singles
    ) {
        String[] result = concat(first, second);
        String[] extended = new String[result.length + singles.length];
        System.arraycopy(result, 0, extended, 0, result.length);
        System.arraycopy(singles, 0, extended, result.length, singles.length);
        return extended;
    }
}
