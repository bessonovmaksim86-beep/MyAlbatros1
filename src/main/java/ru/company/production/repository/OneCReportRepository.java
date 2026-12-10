package ru.company.production.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import ru.company.production.entity.OneCReport;
import ru.company.production.entity.OneCReportKind;

import java.util.List;
import java.util.Optional;

/**
 * Каталог отчётов 1С.
 *
 * Отчётов мало (единицы), поэтому список читают целиком и на экран
 * админки, и на страницу диспетчера: отдельный запрос на каждую строку
 * выбора только множил бы обращения к базе.
 */
public interface OneCReportRepository extends JpaRepository<OneCReport, Long> {

    /** Все отчёты в порядке вывода: сначала ежедневные, затем прочие. */
    @Query("""
            SELECT r FROM OneCReport r
            ORDER BY r.sortNo ASC, r.id ASC
            """)
    List<OneCReport> findAllOrdered();

    /** Отчёты выбора диспетчера: только включённые, в порядке вывода. */
    @Query("""
            SELECT r FROM OneCReport r
            WHERE r.enabled = true
            ORDER BY r.sortNo ASC, r.id ASC
            """)
    List<OneCReport> findEnabledOrdered();

    /** Включённые отчёты конкретного разбора — выбор на странице импорта. */
    @Query("""
            SELECT r FROM OneCReport r
            WHERE r.enabled = true AND r.parserKind = :kind
            ORDER BY r.sortNo ASC, r.id ASC
            """)
    List<OneCReport> findEnabledOfKind(OneCReportKind kind);

    /** Строка по метке: метка уникальна и не должна повторяться. */
    Optional<OneCReport> findByCodeIgnoreCase(String code);

    /** Метка занята другой строкой? Нужна при заведении нового отчёта. */
    boolean existsByCodeIgnoreCase(String code);
}
