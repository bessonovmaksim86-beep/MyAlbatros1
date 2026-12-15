package ru.company.production.service;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.company.production.dto.MenuSaveItem;
import ru.company.production.dto.RoleMenuConfig;
import ru.company.production.dto.RoleMenuConfigItem;
import ru.company.production.dto.RoleMenuItemView;
import ru.company.production.dto.RoleMenuView;
import ru.company.production.entity.AppUser;
import ru.company.production.entity.CustomRole;
import ru.company.production.entity.Role;
import ru.company.production.entity.RoleMenuItem;
import ru.company.production.entity.RoleMenuSetting;
import ru.company.production.repository.CustomRoleRepository;
import ru.company.production.repository.RoleMenuItemRepository;
import ru.company.production.repository.RoleMenuSettingRepository;
import ru.company.production.repository.UserRepository;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Настройка бокового меню ролей и справочник новых ролей.
 *
 * Меню стандартной роли хранится под ключом имени Role, новой —
 * под ключом "CUSTOM:<id>". Пока для роли нет записи в
 * role_menu_settings, интерфейс рисует стандартное меню шаблона.
 */
@Service
@RequiredArgsConstructor
public class RoleMenuService {

    public static final String CUSTOM_PREFIX = "CUSTOM:";

    private final RoleMenuItemRepository menuItemRepository;
    private final RoleMenuSettingRepository settingRepository;
    private final CustomRoleRepository customRoleRepository;
    private final UserRepository userRepository;

    public String roleKeyFor(AppUser user) {
        if (user == null) {
            return null;
        }

        if (user.getCustomRole() != null) {
            return CUSTOM_PREFIX + user.getCustomRole().getId();
        }

        return user.getRole() == null ? null : user.getRole().name();
    }

    @Transactional(readOnly = true)
    public List<RoleMenuView> roles() {
        List<RoleMenuView> result = new ArrayList<>();

        for (Role role : Role.values()) {
            if (role == Role.ADMIN) {
                continue;
            }

            result.add(new RoleMenuView(
                    role.name(),
                    role.getDisplayName(),
                    role.name(),
                    role.getDisplayName(),
                    ModuleRoutes.destinationFor(role).name(),
                    false,
                    null,
                    true,
                    userRepository.countByRole(role),
                    hasSavedMenu(role.name())
            ));
        }

        for (CustomRole customRole : customRoleRepository
                .findAllByOrderByNameAsc()) {
            result.add(new RoleMenuView(
                    CUSTOM_PREFIX + customRole.getId(),
                    customRole.getName(),
                    customRole.getBaseRole().name(),
                    customRole.getBaseRole().getDisplayName(),
                    ModuleRoutes.destinationFor(customRole.getBaseRole()).name(),
                    true,
                    customRole.getId(),
                    customRole.isActive(),
                    userRepository.countByCustomRoleId(customRole.getId()),
                    hasSavedMenu(CUSTOM_PREFIX + customRole.getId())
            ));
        }

        return result;
    }

    @Transactional(readOnly = true)
    public boolean roleExists(String roleKey) {
        if (roleKey == null || roleKey.isBlank()) {
            return false;
        }

        if (roleKey.startsWith(CUSTOM_PREFIX)) {
            return customRoleRepository.existsById(parseCustomRoleId(roleKey));
        }

        try {
            return Role.valueOf(roleKey) != Role.ADMIN;
        } catch (IllegalArgumentException exception) {
            return false;
        }
    }

    public Role baseRoleFor(String roleKey) {
        if (roleKey == null) {
            return null;
        }

        if (roleKey.startsWith(CUSTOM_PREFIX)) {
            return customRoleRepository.findById(parseCustomRoleId(roleKey))
                    .map(CustomRole::getBaseRole)
                    .orElse(null);
        }

        try {
            return Role.valueOf(roleKey);
        } catch (IllegalArgumentException exception) {
            return null;
        }
    }

    @Transactional(readOnly = true)
    public boolean hasSavedMenu(String roleKey) {
        return roleKey != null
                && settingRepository.existsById(roleKey);
    }

    @Transactional(readOnly = true)
    public List<RoleMenuItemView> itemsForRole(String roleKey) {
        if (!roleExists(roleKey)) {
            return List.of();
        }

        if (hasSavedMenu(roleKey)) {
            return savedViews(roleKey);
        }

        Role baseRole = baseRoleFor(roleKey);
        List<RoleMenuItemView> defaults = new ArrayList<>();

        for (String key : MenuCatalog.defaultKeys(baseRole)) {
            MenuCatalog.MenuItem item = MenuCatalog.byKey(key);

            if (item != null) {
                defaults.add(toView(item, null));
            }
        }

        return defaults;
    }

    @Transactional(readOnly = true)
    public RoleMenuConfig configForUser(AppUser user) {
        String roleKey = roleKeyFor(user);

        if (roleKey == null || !hasSavedMenu(roleKey)) {
            return null;
        }

        List<RoleMenuConfigItem> items = new ArrayList<>();

        for (RoleMenuItem saved : menuItemRepository
                .findByRoleKeyOrderBySortOrderAscIdAsc(roleKey)) {
            MenuCatalog.MenuItem item = MenuCatalog.byKey(saved.getItemKey());

            if (item == null) {
                continue;
            }

            items.add(new RoleMenuConfigItem(
                    item.key(),
                    item.label(),
                    item.url(),
                    item.icon(),
                    saved.getGroupTitle()
            ));
        }

        return new RoleMenuConfig(true, items);
    }

    @Transactional
    public void saveMenu(String roleKey, List<MenuSaveItem> items) {
        if (!roleExists(roleKey)) {
            throw new IllegalArgumentException("Роль не найдена");
        }

        menuItemRepository.deleteByRoleKey(roleKey);

        Set<String> seen = new HashSet<>();
        int order = 0;

        if (items != null) {
            for (MenuSaveItem item : items) {
                if (item == null || item.getKey() == null) {
                    continue;
                }

                MenuCatalog.MenuItem catalogItem =
                        MenuCatalog.byKey(item.getKey().trim());

                if (catalogItem == null || !seen.add(catalogItem.key())) {
                    continue;
                }

                RoleMenuItem entity = new RoleMenuItem();
                entity.setRoleKey(roleKey);
                entity.setItemKey(catalogItem.key());
                entity.setGroupTitle(normalizeGroup(item.getGroup()));
                entity.setSortOrder(order++);
                menuItemRepository.save(entity);
            }
        }

        RoleMenuSetting setting = settingRepository.findById(roleKey)
                .orElseGet(RoleMenuSetting::new);
        setting.setRoleKey(roleKey);
        setting.setUpdatedAt(LocalDateTime.now());
        settingRepository.save(setting);
    }

    @Transactional
    public void resetMenu(String roleKey) {
        if (!roleExists(roleKey)) {
            throw new IllegalArgumentException("Роль не найдена");
        }

        menuItemRepository.deleteByRoleKey(roleKey);
        settingRepository.deleteById(roleKey);
    }

    @Transactional
    public CustomRole createCustomRole(String name, Role baseRole) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Укажите название роли");
        }

        if (baseRole == null || baseRole == Role.ADMIN) {
            throw new IllegalArgumentException(
                    "Выберите базовую роль, кроме администратора"
            );
        }

        String trimmed = name.trim();

        if (customRoleRepository.existsByNameIgnoreCase(trimmed)) {
            throw new IllegalArgumentException(
                    "Роль с таким названием уже существует"
            );
        }

        CustomRole customRole = new CustomRole();
        customRole.setName(trimmed);
        customRole.setBaseRole(baseRole);
        customRole.setActive(true);
        customRole.setCode(generateCode());

        return customRoleRepository.save(customRole);
    }

    @Transactional
    public void deleteCustomRole(Long id) {
        CustomRole customRole = customRoleRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Роль не найдена"
                ));

        long users = userRepository.countByCustomRoleId(id);

        if (users > 0) {
            throw new IllegalArgumentException(
                    "Роль назначена пользователям (" + users
                            + "). Сначала снимите её у пользователей"
            );
        }

        menuItemRepository.deleteByRoleKey(CUSTOM_PREFIX + id);
        settingRepository.deleteById(CUSTOM_PREFIX + id);
        customRoleRepository.delete(customRole);
    }

    @Transactional(readOnly = true)
    public List<CustomRole> activeCustomRoles() {
        return customRoleRepository.findAllByActiveTrueOrderByNameAsc();
    }

    private List<RoleMenuItemView> savedViews(String roleKey) {
        List<RoleMenuItemView> views = new ArrayList<>();

        for (RoleMenuItem saved : menuItemRepository
                .findByRoleKeyOrderBySortOrderAscIdAsc(roleKey)) {
            MenuCatalog.MenuItem item = MenuCatalog.byKey(saved.getItemKey());

            if (item != null) {
                views.add(toView(item, saved.getGroupTitle()));
            }
        }

        return views;
    }

    private RoleMenuItemView toView(
            MenuCatalog.MenuItem item,
            String groupTitle
    ) {
        return new RoleMenuItemView(
                item.key(),
                item.label(),
                item.url(),
                item.module(),
                MenuCatalog.moduleTitle(item.module()),
                item.section(),
                item.icon(),
                groupTitle
        );
    }

    private String normalizeGroup(String group) {
        if (group == null || group.isBlank()) {
            return null;
        }

        String trimmed = group.trim();
        return trimmed.length() > 255 ? trimmed.substring(0, 255) : trimmed;
    }

    private String generateCode() {
        String code;

        do {
            code = "CR_"
                    + UUID.randomUUID()
                    .toString()
                    .replace("-", "")
                    .substring(0, 10)
                    .toUpperCase();
        } while (customRoleRepository.existsByCodeIgnoreCase(code));

        return code;
    }

    private Long parseCustomRoleId(String roleKey) {
        try {
            return Long.parseLong(
                    roleKey.substring(CUSTOM_PREFIX.length())
            );
        } catch (NumberFormatException exception) {
            return -1L;
        }
    }
}
