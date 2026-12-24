package ru.company.production.service;

import ru.company.production.entity.Role;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Каталог пунктов бокового меню всех интерфейсов.
 *
 * Пункты повторяют существующие ссылки шаблонов (модули, подписи,
 * адреса и иконки). Ключ пункта хранится в настройках роли, поэтому
 * при изменении подписи или иконки в каталоге сохранённое меню
 * продолжает работать.
 */
public final class MenuCatalog {

    public record MenuItem(
            String key,
            String label,
            String url,
            String module,
            String section,
            String icon
    ) {
    }

    public record MenuModule(String code, String title) {
    }

    private static final String ICON_DASHBOARD =
            "M3 13h8V3H3v10Zm0 8h8v-6H3v6Zm10 0h8V11h-8v10Zm0-18v6h8V3h-8Z";
    private static final String ICON_DOC =
            "M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8l-6-6Zm0 2 4 4h-4V4Z";
    private static final String ICON_USERS =
            "M12 12a4 4 0 1 0 0-8 4 4 0 0 0 0 8Zm0 2c-3.31 0-8 1.66-8 5v3h16v-3c0-3.34-4.69-5-8-5Z";
    private static final String ICON_PEOPLE =
            "M16 11c1.66 0 3-1.34 3-3s-1.34-3-3-3-3 1.34-3 3 1.34 3 3 3Zm-8 0c1.66 0 3-1.34 3-3S9.66 5 8 5 5 6.34 5 8s1.34 3 3 3Zm0 2c-2.33 0-7 1.17-7 3.5V19h14v-2.5C15 14.17 10.33 13 8 13Zm8 0c-.29 0-.62.02-.97.05 1.16.84 1.97 1.97 1.97 3.45V19h6v-2.5c0-2.33-4.67-3.5-7-3.5Z";
    private static final String ICON_SHIELD =
            "M12 2 4 5v6c0 5 3.4 9.7 8 11 4.6-1.3 8-6 8-11V5l-8-3Z";
    private static final String ICON_LAYOUT =
            "M3 3h18v18H3V3Zm2 2v4h6V5H5Zm8 0v10h4V5h-4ZM5 11v6h6v-6H5Zm8 12v-6h4v6h-4Z";
    private static final String ICON_BUILDING =
            "M4 21V5l8-3 8 3v16h-6v-5h-4v5H4Zm4-10h2v2H8v-2Zm0-4h2v2H8V7Zm8 0h-2v2h2V7Zm0 4h-2v2h2v-2Z";
    private static final String ICON_CALENDAR =
            "M7 2h2v2h6V2h2v2h3a1 1 0 0 1 1 1v14a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V5a1 1 0 0 1 1-1h3V2Zm12 8H5v9h14V10Z";
    private static final String ICON_TRASH =
            "M9 3h6l1 2h4v2H4V5h4l1-2Zm-3 6h12l-.9 11.1a2 2 0 0 1-2 1.9H8.9a2 2 0 0 1-2-1.9L6 9Z";
    private static final String ICON_SWAP =
            "M7 7h9.2l-2.6-2.6L15 3l5 5-5 5-1.4-1.4L16.2 9H5V7h2Zm10 8H7.8l2.6 2.6L9 21l-5-5 5-5 1.4 1.4L7.8 15H19v2h-2Z";
    private static final String ICON_UPLOAD =
            "M12 3l4 4h-3v6h-2V7H8l4-4ZM5 17h14v2H5v-2Z";
    private static final String ICON_INTEGRATION =
            "M12 3 3 8v8l9 5 9-5V8l-9-5Zm0 2.3 6.1 3.4L12 12.1 5.9 8.7 12 5.3ZM5 10.3l6 3.4v5.6l-6-3.3v-5.7Zm8 9v-5.6l6-3.4v5.7l-6 3.3Z";
    private static final String ICON_GRAPH =
            "M16 6l2.29 2.29-4.88 4.88-4-4L2 16.59 3.41 18l6-6 4 4 6.3-6.29L22 12V6h-6Z";
    private static final String ICON_BARS =
            "M19 3H5c-1.1 0-2 .9-2 2v14c0 1.1.9 2 2 2h14c1.1 0 2-.9 2-2V5c0-1.1-.9-2-2-2Zm0 16H5V5h14v14ZM7 10h2v7H7v-7Zm4-3h2v10h-2V7Zm4 5h2v5h-2v-5Z";
    private static final String ICON_STATS =
            "M5 9h3v11H5V9Zm5.5-5h3v16h-3V4ZM16 13h3v7h-3v-7Z";
    private static final String ICON_CHECK =
            "M12 1 3 5v6c0 5.55 3.84 10.74 9 12 5.16-1.26 9-6.45 9-12V5l-9-4Zm-1.2 15.2-4-4 1.4-1.4 2.6 2.6 5.6-5.6 1.4 1.4-7 7Z";
    private static final String ICON_SHIELD_ALERT =
            "M12 2 4 5v6.09c0 5.05 3.41 9.76 8 10.91 4.59-1.15 8-5.86 8-10.91V5l-8-3Zm1 15h-2v-2h2v2Zm0-4h-2V9h2v4Z";
    private static final String ICON_BOX =
            "M12 2 3 6.5v11L12 22l9-4.5v-11L12 2Zm0 2.2 6.6 3.3L12 10.8 5.4 7.5 12 4.2ZM5 9.3l6 3v7.2l-6-3V9.3Zm8 10.2v-7.2l6-3v7.2l-6 3Z";
    private static final String ICON_WARN =
            "M12 2 2 21h20L12 2Zm0 4.6 6.4 12.4H5.6L12 6.6ZM11 10v4h2v-4h-2Zm0 5v2h2v-2h-2Z";
    private static final String ICON_SEARCH =
            "M15.5 14h-.79l-.28-.27a6.5 6.5 0 1 0-.7.7l.27.28v.79l5 4.99L20.49 19l-4.99-5Zm-6 0A4.5 4.5 0 1 1 14 9.5 4.5 4.5 0 0 1 9.5 14Z";
    private static final String ICON_PENCIL =
            "M3 17.25V21h3.75L17.81 9.94l-3.75-3.75L3 17.25ZM20.71 7.04a1 1 0 0 0 0-1.41l-2.34-2.34a1 1 0 0 0-1.41 0l-1.83 1.83 3.75 3.75 1.83-1.83Z";
    private static final String ICON_RETURN =
            "M12 5V1L7 6l5 5V7c3.31 0 6 2.69 6 6s-2.69 6-6 6-6-2.69-6-6H4c0 4.42 3.58 8 8 8s8-3.58 8-8-3.58-8-8-8Z";
    private static final String ICON_REPAIR =
            "M12 2 3 6v6c0 5 3.8 9.3 9 10 5.2-.7 9-5 9-10V6l-9-4Zm0 2.2 7 3.1V12c0 4.1-3 7.7-7 8.4-4-.7-7-4.3-7-8.4V7.3l7-3.1Zm-1 4.8v3.5H7.5l4.5 6 4.5-6H14V9h-2Z";
    private static final String ICON_OPERATIONS =
            "M4 3h16a2 2 0 0 1 2 2v4a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2Zm0 10h16a2 2 0 0 1 2 2v4a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2v-4a2 2 0 0 1 2-2Z";
    private static final String ICON_CIRCLE =
            "M12 2C6.48 2 2 6.48 2 12s4.48 10 10 10 10-4.48 10-10S17.52 2 12 2Z";

    private static final List<MenuModule> MODULES = List.of(
            new MenuModule("admin", "Администрирование"),
            new MenuModule("dispatcher", "Диспетчерский отдел"),
            new MenuModule("technology", "Технологический отдел"),
            new MenuModule("warehouse", "Склад"),
            new MenuModule("workshop", "Руководитель подразделения"),
            new MenuModule("input-control", "Бюро входного контроля"),
            new MenuModule("quality", "Служба качества"),
            new MenuModule("executor", "Исполнитель")
    );

    private static final List<MenuItem> ITEMS;
    private static final Map<String, MenuItem> BY_KEY;

    static {
        List<MenuItem> items = new ArrayList<>();

        // Администрирование
        items.add(item("admin.general", "Сводка", "/admin/general", "admin", "Основное", ICON_DASHBOARD));
        items.add(item("admin.users", "Пользователи", "/admin/users", "admin", "Основное", ICON_USERS));
        items.add(item("admin.roles", "Роли и вход", "/admin/roles", "admin", "Основное", ICON_SHIELD));
        items.add(item("admin.interfaces", "Работа с интерфейсами", "/admin/interfaces", "admin", "Основное", ICON_LAYOUT));
        items.add(item("admin.structure", "Службы и отделы", "/admin/structure", "admin", "Основное", ICON_BUILDING));
        items.add(item("admin.holidays", "Выходные и праздники", "/admin/holidays", "admin", "Основное", ICON_CALENDAR));
        items.add(item("admin.cleanup", "Очистка данных", "/admin/cleanup", "admin", "Основное", ICON_TRASH));
        items.add(item("admin.tech-process-change", "Техпроцесс заказа", "/admin/tech-process-change", "admin", "Основное", ICON_SWAP));
        items.add(item("admin.start-serials", "Стартовые номера серий", "/admin/start-serials", "admin", "Основное", ICON_CALENDAR));
        items.add(item("admin.input-control-import", "Внесение данных входного контроля", "/admin/input-control-import", "admin", "Внесение внешних данных", ICON_UPLOAD));
        items.add(item("admin.1c", "Интеграция с 1С", "/admin/1c", "admin", "Интеграция с 1С", ICON_INTEGRATION));
        items.add(item("admin.1c.move-settings", "Реквизиты перемещения", "/admin/1c/move-settings", "admin", "Интеграция с 1С", ICON_PENCIL));
        items.add(item("admin.1c.reports", "Отчёты 1С", "/admin/1c/reports", "admin", "Интеграция с 1С", ICON_DOC));

        // Диспетчерский отдел
        items.add(item("dispatcher.general", "Обзор отдела", "/dispatcher/general", "dispatcher", "Основное", ICON_DASHBOARD));
        items.add(item("dispatcher.customer-order", "Заказы покупателя", "/dispatcher/customer-order", "dispatcher", "Основное", ICON_DOC));
        items.add(item("dispatcher.customer", "Заказчик", "/dispatcher/customer", "dispatcher", "Справочники", ICON_USERS));
        items.add(item("dispatcher.priority", "Приоритеты", "/dispatcher/priority", "dispatcher", "Справочники", ICON_BARS));
        items.add(item("dispatcher.production-order", "Заказы на производство", "/dispatcher/production-order", "dispatcher", "Основное", ICON_BOX));
        items.add(item("dispatcher.group-znp", "Групповые ЗНП", "/dispatcher/group-znp", "dispatcher", "Основное", ICON_OPERATIONS));
        items.add(item("dispatcher.znp-import", "Импорт ЗНП из 1С", "/dispatcher/znp-import", "dispatcher", "Обмен с 1С", ICON_UPLOAD));
        items.add(item("dispatcher.order-import", "Занесение ордеров из 1С", "/dispatcher/order-import", "dispatcher", "Обмен с 1С", ICON_UPLOAD));
        items.add(item("dispatcher.capacity", "Анализ мощностей", "/dispatcher/capacity", "dispatcher", "Аналитика", ICON_GRAPH));
        items.add(item("dispatcher.capacity.actual", "Фактическая производительность", "/dispatcher/capacity/actual", "dispatcher", "Аналитика", ICON_GRAPH));
        items.add(item("dispatcher.capacity.forecast", "Плановый расчёт", "/dispatcher/capacity/forecast", "dispatcher", "Аналитика", ICON_GRAPH));

        // Технологический отдел
        items.add(item("technology.general", "Обзор отдела", "/technology/general", "technology", "Основное", ICON_DASHBOARD));
        items.add(item("technology.techprocess", "Техпроцессы", "/technology/techprocess", "technology", "Справочники", ICON_DOC));
        items.add(item("technology.operation", "Операции", "/technology/operation", "technology", "Справочники", ICON_OPERATIONS));
        items.add(item("technology.classifier", "Классификатор", "/technology/classifier", "technology", "Справочники", ICON_LAYOUT));
        items.add(item("technology.workplace", "Рабочие места", "/technology/workplace", "technology", "Справочники", ICON_OPERATIONS));
        items.add(item("technology.controlparam", "Контролируемые параметры", "/technology/controlparam", "technology", "Справочники", ICON_CHECK));

        // Склад
        items.add(item("warehouse.general", "Обзор склада", "/warehouse/general", "warehouse", "Основное", ICON_DASHBOARD));
        items.add(item("warehouse.stock", "Наличие на складе", "/warehouse/stock", "warehouse", "Основное", ICON_BOX));
        items.add(item("warehouse.scrap", "Отбраковка", "/warehouse/scrap", "warehouse", "Основное", ICON_WARN));
        items.add(item("warehouse.serial-search", "Поиск номера", "/warehouse/serial-search", "warehouse", "Основное", ICON_SEARCH));
        items.add(item("warehouse.receiving", "Оприходование ячеек", "/warehouse/receiving", "warehouse", "Подсборки", ICON_DOC));
        items.add(item("warehouse.acceptance", "Приёмка с БВК", "/warehouse/acceptance", "warehouse", "Подсборки", ICON_DOC));
        items.add(item("warehouse.quarantine-transfer", "Перемещение из изолятора", "/warehouse/quarantine-transfer", "warehouse", "Подсборки", ICON_DOC));
        items.add(item("warehouse.znp-acceptance", "Приёмка ячеек", "/warehouse/znp-acceptance", "warehouse", "Подсборки", ICON_DOC));
        items.add(item("warehouse.subassembly-kitting", "Комплектование подсборок", "/warehouse/subassembly-kitting", "warehouse", "Подсборки", ICON_DOC));
        items.add(item("warehouse.kitting-znp", "Комплектование ячеек по ЗНП", "/warehouse/kitting-znp", "warehouse", "Комплектование", ICON_DOC));
        items.add(item("warehouse.kitting-plain", "Комплектование деталей и материалов", "/warehouse/kitting-plain", "warehouse", "Комплектование", ICON_DOC));
        items.add(item("warehouse.devices", "Приёмка групповых ЗНП на приборы", "/warehouse/devices", "warehouse", "Приборы", ICON_DOC));
        items.add(item("warehouse.instrument-kitting", "Комплектация групп ЗНП на приборы", "/warehouse/instrument-kitting", "warehouse", "Приборы", ICON_DOC));
        items.add(item("warehouse.kitting-device", "Комплектование приборов для передачи на СГП", "/warehouse/kitting-device", "warehouse", "Приборы", ICON_DOC));
        items.add(item("warehouse.quarantine-transfer-cells", "Перемещение из изолятора", "/warehouse/quarantine-transfer/cells", "warehouse", "Ячейки", ICON_DOC));
        items.add(item("warehouse.inventory.cells", "Ячейки", "/warehouse/inventory/cells", "warehouse", "Инвентаризация склада", ICON_OPERATIONS));
        items.add(item("warehouse.inventory.subassemblies", "Подсборки", "/warehouse/inventory/subassemblies", "warehouse", "Инвентаризация склада", ICON_OPERATIONS));
        items.add(item("warehouse.inventory.devices", "Приборы", "/warehouse/inventory/devices", "warehouse", "Инвентаризация склада", ICON_OPERATIONS));
        items.add(item("warehouse.sgp.stock", "Позиции на складе", "/warehouse/sgp/stock", "warehouse", "Склад ГП", ICON_BOX));
        items.add(item("warehouse.sgp.acceptance", "Приёмка на склад", "/warehouse/sgp/acceptance", "warehouse", "Склад ГП", ICON_DOC));
        items.add(item("warehouse.sgp.issue", "Выдача в состав ЗП", "/warehouse/sgp/issue", "warehouse", "Склад ГП", ICON_BOX));
        items.add(item("warehouse.sgp.issue-system", "Выдача прибора под систему", "/warehouse/sgp/issue/system", "warehouse", "Склад ГП", ICON_BOX));
        items.add(item("warehouse.sgp.transfer", "Перемещение на СГП", "/warehouse/sgp/transfer", "warehouse", "Склад ГП", ICON_BOX));
        items.add(item("warehouse.staff", "Подразделение", "/workshop/staff", "warehouse", "Прочее", ICON_PEOPLE));
        items.add(item("warehouse.suppliers", "Поставщики", "/warehouse/suppliers", "warehouse", "Прочее", ICON_PENCIL));

        // Руководитель подразделения (цеховой модуль)
        items.add(item("workshop.staff", "Операции и рабочие места", "/workshop/staff", "workshop", "Основное", ICON_PEOPLE));
        items.add(item("workshop.productivity", "Статистика", "/workshop/productivity", "workshop", "Основное", ICON_STATS));
        items.add(item("workshop.without-plan", "Работа без плана", "/workshop/without-plan", "workshop", "Основное", ICON_PENCIL));
        items.add(item("workshop.distribution", "Распределение работ", "/workshop/distribution", "workshop", "Основное", ICON_CIRCLE));
        items.add(item("workshop.calendar", "Производственный календарь", "/workshop/calendar", "workshop", "Основное", ICON_CALENDAR));
        items.add(item("workshop.my-operations", "Мои операции", "/my-operations", "workshop", "Основное", ICON_CIRCLE));
        items.add(item("workshop.scrap", "Забраковать", "/workshop/scrap", "workshop", "Основное", ICON_TRASH));
        items.add(item("workshop.rework-return", "Возврат на доработку", "/workshop/rework-return", "workshop", "Основное", ICON_RETURN));
        items.add(item("workshop.bvk.general", "Обзор бюро", "/input-control/general", "workshop", "Бюро входного контроля", ICON_DASHBOARD));
        items.add(item("workshop.bvk.control", "Входной контроль", "/input-control/control", "workshop", "Бюро входного контроля", ICON_CHECK));
        items.add(item("workshop.bvk.returns", "Возврат поставщику", "/input-control/returns", "workshop", "Бюро входного контроля", ICON_RETURN));
        items.add(item("workshop.bvk.quarantine", "Изолятор брака", "/input-control/quarantine", "workshop", "Бюро входного контроля", ICON_SHIELD_ALERT));
        items.add(item("workshop.btk.defects", "Отбраковка", "/pending-defects/list", "workshop", "Бюро технического контроля", ICON_TRASH));
        items.add(item("workshop.btk.repair-kitting", "Комплектование на ремонт", "/technical-control/repair-kitting", "workshop", "Бюро технического контроля", ICON_REPAIR));
        items.add(item("workshop.sgp.stock", "Позиции на складе", "/warehouse/sgp/stock", "workshop", "Склад ГП", ICON_BOX));
        items.add(item("workshop.sgp.acceptance", "Приёмка на склад", "/warehouse/sgp/acceptance", "workshop", "Склад ГП", ICON_DOC));
        items.add(item("workshop.sgp.issue", "Выдача в состав ЗП", "/warehouse/sgp/issue", "workshop", "Склад ГП", ICON_BOX));
        items.add(item("workshop.sgp.issue-system", "Выдача прибора под систему", "/warehouse/sgp/issue/system", "workshop", "Склад ГП", ICON_BOX));  
        items.add(item("workshop.sgp.transfer", "Перемещение на СГП", "/warehouse/sgp/transfer", "workshop", "Склад ГП", ICON_BOX));

        // Бюро входного контроля
        items.add(item("input-control.general", "Обзор бюро", "/input-control/general", "input-control", "Основное", ICON_DASHBOARD));
        items.add(item("input-control.control", "Входной контроль", "/input-control/control", "input-control", "Основное", ICON_CHECK));
        items.add(item("input-control.components", "Входной контроль комплектующих", "/input-control/components", "input-control", "Основное", ICON_DOC));
        items.add(item("input-control.returns", "Возврат поставщику", "/input-control/returns", "input-control", "Основное", ICON_RETURN));
        items.add(item("input-control.defects", "Отбраковка", "/pending-defects/list", "input-control", "Основное", ICON_TRASH));
        items.add(item("input-control.quarantine", "Изолятор брака", "/input-control/quarantine", "input-control", "Основное", ICON_SHIELD_ALERT));
        items.add(item("input-control.quarantine-return", "Возврат в изолятор", "/input-control/quarantine-return", "input-control", "Основное", ICON_RETURN));
        items.add(item("input-control.repair-kitting", "Комплектование на ремонт", "/input-control/repair-kitting", "input-control", "Основное", ICON_REPAIR));
        items.add(item("input-control.staff", "Сотрудники", "/workshop/staff", "input-control", "Руководителю", ICON_PEOPLE));
        items.add(item("input-control.distribution", "Распределение работ", "/workshop/distribution", "input-control", "Руководителю", ICON_CIRCLE));
        items.add(item("input-control.calendar", "Производственный календарь", "/workshop/calendar", "input-control", "Руководителю", ICON_CALENDAR));

        // Служба качества
        items.add(item("quality.quarantine", "Изолятор брака", "/quality/quarantine", "quality", "Основное", ICON_SHIELD_ALERT));
        items.add(item("quality.staff", "Сотрудники", "/workshop/staff", "quality", "Основное", ICON_PEOPLE));
        items.add(item("quality.bvk.general", "Обзор бюро", "/input-control/general", "quality", "Реестры бюро", ICON_DASHBOARD));
        items.add(item("quality.bvk.control", "Входной контроль", "/input-control/control", "quality", "Реестры бюро", ICON_CHECK));
        items.add(item("quality.bvk.returns", "Возврат поставщику", "/input-control/returns", "quality", "Реестры бюро", ICON_RETURN));
        items.add(item("quality.bvk.quarantine", "Изолятор брака (БВК)", "/input-control/quarantine", "quality", "Реестры бюро", ICON_SHIELD_ALERT));
        items.add(item("quality.defects", "Отбраковка", "/pending-defects/list", "quality", "Реестры бюро", ICON_TRASH));
        items.add(item("quality.repair-kitting", "Комплектование на ремонт", "/technical-control/repair-kitting", "quality", "Реестры бюро", ICON_REPAIR));

        // Исполнитель
        items.add(item("executor.my-operations", "Мои операции", "/my-operations", "executor", "Основное", ICON_CIRCLE));

        ITEMS = Collections.unmodifiableList(items);

        Map<String, MenuItem> map = new LinkedHashMap<>();
        for (MenuItem menuItem : ITEMS) {
            map.put(menuItem.key(), menuItem);
        }
        BY_KEY = Collections.unmodifiableMap(map);
    }

    private MenuCatalog() {
    }

    private static MenuItem item(
            String key,
            String label,
            String url,
            String module,
            String section,
            String icon
    ) {
        return new MenuItem(key, label, url, module, section, icon);
    }

    public static List<MenuItem> items() {
        return ITEMS;
    }

    public static List<MenuModule> modules() {
        return MODULES;
    }

    public static MenuItem byKey(String key) {
        return key == null ? null : BY_KEY.get(key);
    }

    public static Map<String, MenuItem> byKeyMap() {
        return BY_KEY;
    }

    public static String moduleTitle(String code) {
        for (MenuModule module : MODULES) {
            if (module.code().equals(code)) {
                return module.title();
            }
        }
        return code;
    }

    /**
     * Стандартный набор пунктов роли — то меню, которое роль видит
     * без настройки администратора.
     */
    public static List<String> defaultKeys(Role role) {
        if (role == null) {
            return List.of();
        }

        return switch (role) {
            case DISPATCHER, SDP_SERVICE_HEAD_DISPATCHER -> List.of(
                    "dispatcher.general",
                    "dispatcher.customer-order",
                    "dispatcher.customer",
                    "dispatcher.priority",
                    "dispatcher.production-order",
                    "dispatcher.group-znp",
                    "dispatcher.znp-import",
                    "dispatcher.order-import",
                    "dispatcher.capacity",
                    "dispatcher.capacity.actual",
                    "dispatcher.capacity.forecast"
            );

            case SDP_SERVICE_HEAD_TECHNOLOGY -> List.of(
                    "technology.general",
                    "technology.techprocess",
                    "technology.operation",
                    "technology.classifier",
                    "technology.workplace",
                    "technology.controlparam"
            );

            case OMTSIK_EXECUTOR, OMTSIK_С_EXECUTOR -> List.of(
                    "warehouse.general",
                    "warehouse.stock",
                    "warehouse.scrap",
                    "warehouse.serial-search",
                    "warehouse.receiving",
                    "warehouse.acceptance",
                    "warehouse.quarantine-transfer",
                    "warehouse.znp-acceptance",
                    "warehouse.subassembly-kitting",
                    "warehouse.kitting-znp",
                    "warehouse.kitting-plain",
                    "warehouse.devices",
                    "warehouse.instrument-kitting",
                    "warehouse.kitting-device",
                    "warehouse.quarantine-transfer-cells",
                    "warehouse.inventory.cells",
                    "warehouse.inventory.subassemblies",
                    "warehouse.inventory.devices",
                    "warehouse.sgp.stock",
                    "warehouse.sgp.acceptance",
                    "warehouse.sgp.issue",
                    "warehouse.sgp.issue-system",
                    "warehouse.sgp.transfer",
                    "warehouse.suppliers"
            );

            case SGP_EXECUTOR -> List.of(
                    "warehouse.inventory.devices",
                    "warehouse.sgp.stock",
                    "warehouse.sgp.acceptance",
                    "warehouse.sgp.issue",
                    "warehouse.sgp.issue-system",
                    "warehouse.sgp.transfer"
            );

            case BVK_EXECUTOR -> List.of(
                    "input-control.general",
                    "input-control.control",
                    "input-control.components",
                    "input-control.returns",
                    "input-control.defects",
                    "input-control.quarantine",
                    "input-control.quarantine-return",
                    "input-control.repair-kitting"
            );

            /*
             * Распределения работ у бюро нет: строку берут из перечня
             * подразделения, и пункт меню вёл бы в 403
             * (AccessRoles#DISTRIBUTION_MANAGERS).
             */
            case BVK_MASTER -> List.of(
                    "input-control.general",
                    "input-control.control",
                    "input-control.components",
                    "input-control.returns",
                    "input-control.defects",
                    "input-control.quarantine",
                    "input-control.quarantine-return",
                    "input-control.repair-kitting",
                    "input-control.staff",
                    "input-control.calendar"
            );

            case SK_GENERAL -> List.of(
                    "quality.quarantine",
                    "quality.staff",
                    "quality.bvk.general",
                    "quality.bvk.control",
                    "quality.bvk.returns",
                    "quality.bvk.quarantine",
                    "quality.defects",
                    "quality.repair-kitting"
            );

            case SDP_SPP_MASTER, SDP_SA_MASTER, SDP_SC_MASTER,
                    SDP_ST_MASTER -> List.of(
                    "workshop.staff",
                    "workshop.productivity",
                    "workshop.without-plan",
                    "workshop.distribution",
                    "workshop.calendar",
                    "workshop.my-operations",
                    "workshop.scrap",
                    "workshop.rework-return"
            );

            /*
             * Склады, отдел метрологии и бюро технического контроля
             * работают без распределения: любой сотрудник подразделения
             * берёт из него любую работу сам
             * (WorkshopDistributionPolicy#isUnitPool), поэтому пункта
             * «Распределение работ» у них нет.
             */
            case SGM_MASTER -> List.of(
                    "workshop.staff",
                    "workshop.productivity",
                    "workshop.without-plan",
                    "workshop.calendar",
                    "workshop.my-operations",
                    "workshop.scrap",
                    "workshop.rework-return"
            );

            case OMTSIK_MASTER, OMTSIK_С_MASTER -> List.of(
                    "workshop.staff",
                    "workshop.productivity",
                    "workshop.without-plan",
                    "workshop.calendar",
                    "workshop.my-operations",
                    "workshop.rework-return"
            );

            case SGP_MASTER -> List.of(
                    "workshop.staff",
                    "workshop.productivity",
                    "workshop.without-plan",
                    "workshop.calendar",
                    "workshop.my-operations",
                    "workshop.rework-return",
                    "workshop.sgp.stock",
                    "workshop.sgp.acceptance",
                    "workshop.sgp.issue",
                    "workshop.sgp.issue-system",
                    "workshop.sgp.transfer"
            );

            case BTK_MASTER -> List.of(
                    "workshop.staff",
                    "workshop.productivity",
                    "workshop.without-plan",
                    "workshop.calendar",
                    "workshop.my-operations",
                    "workshop.rework-return",
                    "workshop.btk.defects",
                    "workshop.btk.repair-kitting"
            );

            case SDP_SPP_EXECUTOR, SDP_SA_EXECUTOR, SDP_SC_EXECUTOR,
                    SDP_ST_EXECUTOR, BTK_EXECUTOR -> List.of(
                    "executor.my-operations"
            );

            default -> List.of();
        };
    }

    /**
     * Уникальные ключи пунктов с сохранением порядка (дубли
     * отбрасываются).
     */
    public static List<String> normalizeKeys(List<String> keys) {
        if (keys == null) {
            return List.of();
        }

        Set<String> unique = new LinkedHashSet<>();
        for (String key : keys) {
            if (key != null && BY_KEY.containsKey(key)) {
                unique.add(key);
            }
        }
        return new ArrayList<>(unique);
    }
}
