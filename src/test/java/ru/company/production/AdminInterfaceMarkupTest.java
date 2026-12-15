package ru.company.production;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.StaticApplicationContext;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockServletContext;
import org.thymeleaf.context.WebContext;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.spring6.expression.ThymeleafEvaluationContext;
import org.thymeleaf.templatemode.TemplateMode;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;
import org.thymeleaf.web.servlet.IServletWebExchange;
import org.thymeleaf.web.servlet.JakartaServletWebApplication;
import ru.company.production.dto.MenuCatalogItemView;
import ru.company.production.dto.RoleMenuItemView;
import ru.company.production.dto.RoleMenuView;
import ru.company.production.entity.AppUser;
import ru.company.production.entity.CustomRole;
import ru.company.production.entity.OrganizationUnit;
import ru.company.production.entity.ProductionService;
import ru.company.production.entity.Role;
import ru.company.production.entity.RoleUser;
import ru.company.production.service.MenuCatalog;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Раздел администратора «Работа с интерфейсами» и справка служб
 * отдают разметку, а ошибки выражений Thymeleaf движок находит только
 * при рендеринге: опечатка в имени поля превращается в пустую ячейку,
 * и администратор сохраняет меню, не заметив, что список ролей пуст.
 * Поэтому страницы рендерятся настоящим движком и шаблонами из
 * classpath — это те же файлы, что видит администратор.
 */
class AdminInterfaceMarkupTest {

    @Test
    @DisplayName("каталог показывает пункт с пометкой интерфейса в скобках")
    void catalogShowsModuleInParentheses() {

        String html = render(
                "admin/interfaces",
                interfacesContext()
        );

        MenuCatalog.MenuItem first = MenuCatalog.items().get(0);
        String moduleTitle = MenuCatalog.moduleTitle(first.module());

        assertTrue(html.contains(
                        first.label() + " (" + moduleTitle + ")"),
                "подпись пункта без пометки интерфейса: " + first.label()
        );

        assertTrue(html.contains("data-key=\"" + first.key() + "\""),
                "каталог не отдал ключ пункта");

        assertTrue(html.contains("draggable=\"true\""),
                "пункты нельзя перетащить");

        assertTrue(html.contains("Визуализация"),
                "кнопка предпросмотра меню отсутствует");
    }

    @Test
    @DisplayName("собственная роль отдаёт ссылку удаления и базовую роль")
    void customRoleIsRemovable() {

        Map<String, Object> vars = interfacesContext();

        vars.put("roles", List.of(
                new RoleMenuView(
                        "CUSTOM:7",
                        "Кладовщик участка",
                        "STOREKEEPER",
                        "Кладовщик",
                        "Склад",
                        true,
                        7L,
                        true,
                        2L,
                        true
                )
        ));

        vars.put("selectedRoleKey", "CUSTOM:7");

        String html = render("admin/interfaces", vars);

        assertTrue(html.contains("/admin/interfaces/roles/7/delete"),
                "нельзя удалить собственную роль");

        assertTrue(html.contains("Кладовщик"),
                "базовая роль собственной роли не показана");

        assertTrue(html.contains("своё меню"),
                "настроенное меню роли не помечено");
    }

    @Test
    @DisplayName("меню роли отдаёт перетаскиваемые пункты")
    void menuItemsAreDraggable() {

        String html = render(
                "admin/interfaces",
                interfacesContext()
        );

        assertTrue(html.contains("id=\"menuList\""),
                "список меню роли отсутствует");

        assertTrue(html.contains("data-display-label="),
                "пункт меню не отдаёт подпись для предпросмотра");

        assertFalse(html.contains("id=\"menuEmpty\""),
                "подсказка о пустом меню показана при непустом меню");
    }

    @Test
    @DisplayName("пустое меню роли показывает подсказку")
    void emptyMenuShowsHint() {

        Map<String, Object> vars = interfacesContext();

        vars.put("menuItems", List.of());

        String html = render("admin/interfaces", vars);

        assertTrue(html.contains("id=\"menuEmpty\""),
                "подсказка о пустом меню пропала");
    }

    @Test
    @DisplayName("боковое меню администратора содержит новые разделы")
    void sidebarHasInterfaceSections() {

        String html = render(
                "admin/interfaces",
                interfacesContext()
        );

        assertTrue(html.contains("/admin/interfaces"),
                "раздел «Работа с интерфейсами» не добавлен в меню");

        assertTrue(html.contains("/admin/structure"),
                "раздел «Службы и отделы» не добавлен в меню");
    }

    @Test
    @DisplayName("справка служб и отделов отдаёт таблицы")
    void structurePageRenders() {

        ProductionService service = new ProductionService();
        service.setId(1L);
        service.setCode("СГМ");
        service.setName("Служба главного механика");

        ProductionService idleService = new ProductionService();
        idleService.setId(2L);
        idleService.setCode("ОТК");
        idleService.setName("Отдел технического контроля");
        idleService.setActive(false);

        OrganizationUnit unit = new OrganizationUnit();
        unit.setId(10L);
        unit.setCode("ЯЧЕЙКА-19");
        unit.setName("Ячейка 19 дюймов");
        unit.setService(service);

        Map<String, Object> vars = baseContext();

        vars.put("services", List.of(service, idleService));
        vars.put("units", List.of(unit));

        String html = render("admin/structure", vars);

        assertTrue(html.contains("Служба главного механика"),
                "служба не показана");

        assertTrue(html.contains("Ячейка 19 дюймов"),
                "отдел не показан");

        assertTrue(html.contains("СГМ — Служба главного механика"),
                "активная служба не попала в список выбора отдела");

        assertFalse(html.contains("ОТК — Отдел технического контроля"),
                "неактивная служба попала в список выбора отдела");
    }

    @Test
    @DisplayName("привязка пользователя отдаёт выбранную роль интерфейса")
    void userEditPageRenders() {

        ProductionService service = new ProductionService();
        service.setId(1L);
        service.setCode("СГМ");
        service.setName("Служба главного механика");

        OrganizationUnit unit = new OrganizationUnit();
        unit.setId(10L);
        unit.setCode("ЯЧЕЙКА-19");
        unit.setName("Ячейка 19 дюймов");
        unit.setService(service);

        CustomRole customRole = new CustomRole();
        customRole.setId(7L);
        customRole.setCode("CR_0123456789");
        customRole.setName("Кладовщик участка");
        customRole.setBaseRole(Role.SGP_EXECUTOR);
        customRole.setActive(true);

        AppUser user = new AppUser();
        user.setId(5L);
        user.setUsername("ivanov.ii");
        user.setFullName("Иванов Иван Иванович");
        user.setSpecialty("Кладовщик");
        user.setRole(Role.SGP_EXECUTOR);
        user.setRoleUser(RoleUser.EXECUTOR);
        user.setService(service);
        user.setOrganizationUnit(unit);
        user.setCustomRole(customRole);
        user.setActive(true);

        Map<String, Object> vars = baseContext();

        vars.put("editUser", user);
        vars.put("services", List.of(service));
        vars.put("organizationUnits", List.of(unit));
        vars.put("userTypes", RoleUser.values());
        vars.put("customRoles", List.of(customRole));

        String html = render("admin/user-edit", vars);

        assertTrue(html.contains("Иванов Иван Иванович"),
                "пользователь не показан");

        assertTrue(html.contains("selected"),
                "выбранная привязка не помечена в форме");

        assertTrue(html.contains("Кладовщик участка"),
                "назначенная роль интерфейса не показана");
    }

    private static Map<String, Object> interfacesContext() {

        Map<String, Object> vars = baseContext();

        RoleMenuView role = new RoleMenuView(
                "DISPATCHER",
                "Диспетчерский отдел",
                null,
                null,
                "Диспетчерский отдел",
                false,
                null,
                true,
                3L,
                false
        );

        vars.put("roles", List.of(role));
        vars.put("selectedRoleKey", "DISPATCHER");
        vars.put("menuItems", List.of(
                new RoleMenuItemView(
                        MenuCatalog.items().get(0).key(),
                        MenuCatalog.items().get(0).label(),
                        MenuCatalog.items().get(0).url(),
                        MenuCatalog.items().get(0).module(),
                        MenuCatalog.moduleTitle(MenuCatalog.items().get(0).module()),
                        MenuCatalog.items().get(0).section(),
                        MenuCatalog.items().get(0).icon(),
                        null
                )
        ));
        vars.put("catalog", catalogItems());
        vars.put("catalogModules", MenuCatalog.modules());
        vars.put("hasSavedMenu", false);
        vars.put("baseRoles", List.of(Role.SGP_EXECUTOR, Role.DISPATCHER));

        return vars;
    }

    private static List<MenuCatalogItemView> catalogItems() {

        return MenuCatalog.items()
                .stream()
                .map(item -> new MenuCatalogItemView(
                        item.key(),
                        item.label(),
                        item.label() + " ("
                                + MenuCatalog.moduleTitle(item.module()) + ")",
                        item.url(),
                        item.module(),
                        MenuCatalog.moduleTitle(item.module()),
                        item.section(),
                        item.icon()
                ))
                .toList();
    }

    private static Map<String, Object> baseContext() {

        Map<String, Object> vars = new HashMap<>();

        vars.put(
                ThymeleafEvaluationContext
                        .THYMELEAF_EVALUATION_CONTEXT_CONTEXT_VARIABLE_NAME,
                new ThymeleafEvaluationContext(
                        new StaticApplicationContext(),
                        null
                )
        );

        vars.put("userDisplayName", "Администратор");
        vars.put("userPosition", "Администратор системы");
        vars.put("roleMenuSections", List.of());

        return vars;
    }

    private static String render(String template, Map<String, Object> vars) {

        MockServletContext servletContext = new MockServletContext();

        IServletWebExchange exchange = JakartaServletWebApplication
                .buildApplication(servletContext)
                .buildExchange(
                        new MockHttpServletRequest(servletContext),
                        new MockHttpServletResponse()
                );

        return engine().process(
                template,
                new WebContext(
                        exchange,
                        Locale.forLanguageTag("ru-RU"),
                        vars
                )
        );
    }

    private static SpringTemplateEngine engine() {

        ClassLoaderTemplateResolver resolver =
                new ClassLoaderTemplateResolver();

        resolver.setPrefix("templates/");
        resolver.setSuffix(".html");
        resolver.setTemplateMode(TemplateMode.HTML);
        resolver.setCharacterEncoding("UTF-8");

        SpringTemplateEngine engine = new SpringTemplateEngine();

        engine.setTemplateResolver(resolver);

        return engine;
    }
}