package ru.company.production.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import ru.company.production.entity.TechProcessClassifier;

import java.util.List;
import java.util.Optional;

/**
 * Связки «техпроцесс — изделие».
 *
 * Отдельный репозиторий нужен из-за признака базовости: базовый
 * техпроцесс один на изделие, поэтому при назначении базового
 * прежние отметки снимают одним запросом по всем маршрутам изделия.
 */
@Repository
public interface TechProcessClassifierRepository
        extends JpaRepository<TechProcessClassifier, Long> {

    List<TechProcessClassifier> findByClassifier_Id(Long classifierId);

    List<TechProcessClassifier> findByTechProcess_Id(Long techProcessId);

    Optional<TechProcessClassifier> findByTechProcess_IdAndClassifier_Id(
            Long techProcessId,
            Long classifierId
    );

    /**
     * Снимает базовость со всех маршрутов изделия.
     *
     * Массовый update (а не правка загруженных сущностей) держит
     * единственность базового одним обращением к базе: два клика
     * «сделать базовым» от разных технологов не оставят изделию два
     * основных маршрута.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update TechProcessClassifier link
            set link.basic = false
            where link.classifier.id = :classifierId
              and link.basic = true
            """)
    int clearBasicForClassifier(@Param("classifierId") Long classifierId);

    /**
     * Снимает роль «на систему» со всех маршрутов изделия.
     *
     * Тот же приём, что у базовости: единственность держит одно
     * обращение к базе, и два клика не оставят изделию два системных
     * маршрута.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update TechProcessClassifier link
            set link.systemPurpose = false
            where link.classifier.id = :classifierId
              and link.systemPurpose = true
            """)
    int clearSystemPurposeForClassifier(
            @Param("classifierId") Long classifierId
    );

    /**
     * Снимает обе роли со всех маршрутов изделия.
     *
     * Нужна перед назначением новой роли: базовый и «на систему» не
     * соседствуют ни в одной связке, поэтому прежнюю отметку снимают
     * обе — иначе изделие осталось бы с двумя основными маршрутами
     * разного назначения.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update TechProcessClassifier link
            set link.basic = false,
                link.systemPurpose = false
            where link.classifier.id = :classifierId
              and (link.basic = true or link.systemPurpose = true)
            """)
    int clearRolesForClassifier(@Param("classifierId") Long classifierId);

    /** Базовый маршрут изделия, если он назначен. */
    @Query("""
            select link
            from TechProcessClassifier link
            where link.classifier.id = :classifierId
              and link.basic = true
              and link.techProcess.active = true
            """)
    Optional<TechProcessClassifier> findBasicForClassifier(
            @Param("classifierId") Long classifierId
    );

    /**
     * Все активные маршруты изделия в порядке приоритета: базовый
     * первым, остальные — по коду.
     *
     * Нужен там, где маршрут выбирают не по базовости, а по тому,
     * чем маршрут настроен (см. ZnpKittingGroupMatcher#routeOf):
     * отметку «на систему» и базовость снимают вместе, поэтому
     * изделие остаётся без базового маршрута, а работа по нему
     * (группы комплектования, операции, отметки) продолжается.
     */
    @Query("""
            select link
            from TechProcessClassifier link
            join fetch link.techProcess process
            where link.classifier.id = :classifierId
              and process.active = true
            order by link.basic desc, process.code asc
            """)
    List<TechProcessClassifier> findActiveForClassifier(
            @Param("classifierId") Long classifierId
    );

    /** Маршрут изделия «на систему», если он назначен. */
    @Query("""
            select link
            from TechProcessClassifier link
            where link.classifier.id = :classifierId
              and link.systemPurpose = true
              and link.techProcess.active = true
            """)
    Optional<TechProcessClassifier> findSystemPurposeForClassifier(
            @Param("classifierId") Long classifierId
    );

    /**
     * Изделия, к которым применён техпроцесс, с пометкой базовости.
     *
     * Базовое изделие ставят на первое место: на странице применения
     * маршрута технологу нужно сразу видеть, для какого из изделий
     * этот маршрут основной.
     */
    @Query("""
            select
                classifier.id          as classifierId,
                classifier.code        as code,
                classifier.productType as productType,
                classifier.name        as name,
                sensor.name            as sensorClassName,
                link.basic             as basic
            from TechProcessClassifier link
            join link.classifier classifier
            left join classifier.sensorCatalog sensor
            where link.techProcess.id = :processId
            order by link.basic desc, classifier.code
            """)
    List<AppliedClassifierView> findAppliedClassifiers(
            @Param("processId") Long processId
    );

    /** Все активные маршруты сразу для всех изделий. */
    @Query("""
            select
                link.classifier.id as classifierId,
                process.id         as processId,
                process.code       as code,
                link.basic         as basic,
                link.systemPurpose as systemPurpose,
                (
                    select count(node)
                    from TechProcessOperation node
                    where node.techProcess = process
                ) as operationCount
            from TechProcessClassifier link
            join link.techProcess process
            where process.active = true
            order by link.classifier.id, link.basic desc,
                     link.systemPurpose desc, process.code
            """)
    List<ClassifierRouteLinkView> findAllActiveRoutes();
}