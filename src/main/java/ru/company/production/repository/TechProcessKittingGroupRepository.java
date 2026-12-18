package ru.company.production.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import ru.company.production.entity.TechProcessKittingGroup;

import java.util.List;

/**
 * Группы комплектования техпроцессов.
 *
 * Группы читают при парсинге выгрузки 1С: по ним подбирают
 * комплектовочную операцию датчика и сверяют названия изделий с
 * наименованиями ЗНП.
 */
public interface TechProcessKittingGroupRepository
        extends JpaRepository<TechProcessKittingGroup, Long> {

    /**
     * Группы базового активного маршрута изделия.
     *
     * У изделия один базовый маршрут, поэтому выборка даёт его
     * группы в порядке слотов.
     */
    @Query("""
            select grp
            from TechProcessKittingGroup grp
            join grp.techProcess process
            join TechProcessClassifier link
                 on link.techProcess.id = process.id
            where link.classifier.id = :classifierId
              and link.basic = true
              and process.active = true
            order by grp.slot asc
            """)
    List<TechProcessKittingGroup> findBasicByClassifier(
            @Param("classifierId") Long classifierId
    );

    /**
     * Группы любого активного маршрута изделия.
     *
     * Используется при разборе дерева выгрузки: если базовый маршрут
     * не содержит групп, но есть другой активный маршрут с группами —
     * их нужно найти для сопоставления с изделиями ЗНП.
     */
    @Query("""
            select grp
            from TechProcessKittingGroup grp
            join grp.techProcess process
            join TechProcessClassifier link
                 on link.techProcess.id = process.id
            where link.classifier.id = :classifierId
              and process.active = true
            order by link.basic desc, grp.slot asc
            """)
    List<TechProcessKittingGroup> findAnyActiveByClassifier(
            @Param("classifierId") Long classifierId
    );
}
