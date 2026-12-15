package ru.company.production.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import ru.company.production.entity.CustomRole;

import java.util.List;
import java.util.Optional;

public interface CustomRoleRepository
        extends JpaRepository<CustomRole, Long> {

    boolean existsByNameIgnoreCase(String name);

    boolean existsByCodeIgnoreCase(String code);

    Optional<CustomRole> findByCodeIgnoreCase(String code);

    List<CustomRole> findAllByOrderByNameAsc();

    List<CustomRole> findAllByActiveTrueOrderByNameAsc();
}
