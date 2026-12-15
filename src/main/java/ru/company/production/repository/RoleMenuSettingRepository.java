package ru.company.production.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import ru.company.production.entity.RoleMenuSetting;

public interface RoleMenuSettingRepository
        extends JpaRepository<RoleMenuSetting, String> {
}
