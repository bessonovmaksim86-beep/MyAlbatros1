package ru.company.production.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;
import ru.company.production.entity.RoleMenuItem;

import java.util.List;

public interface RoleMenuItemRepository
        extends JpaRepository<RoleMenuItem, Long> {

    List<RoleMenuItem> findByRoleKeyOrderBySortOrderAscIdAsc(String roleKey);

    List<RoleMenuItem> findAllByOrderByRoleKeyAscSortOrderAscIdAsc();

    @Modifying
    @Transactional
    @Query("delete from RoleMenuItem item where item.roleKey = :roleKey")
    void deleteByRoleKey(@Param("roleKey") String roleKey);
}
