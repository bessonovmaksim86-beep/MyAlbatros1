package ru.company.production.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import ru.company.production.entity.ProductSerialOperation;
import ru.company.production.entity.ProductSerialOperationStatus;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * План и факт цеховых операций по конкретным изделиям.
 *
 * Запросы построены так, чтобы матрица «изделие × операция» собиралась
 * одним обращением к базе: строки отдаются упорядоченными по изделию и
 * порядку операции, а сворачивание в колонки делает сервис.
 */
@Repository
public interface ProductSerialOperationRepository
        extends JpaRepository<ProductSerialOperation, Long> {

    /**
     * Все попытки операций изделия, упорядоченные для матрицы.
     *
     * Порядок: изделие → операция → попытка, поэтому переделки идут
     * сразу за первой попыткой и сервису не нужно сортировать в памяти.
     */
    @Query("""
            select op
            from ProductSerialOperation op
            left join fetch op.operation operation
            left join fetch operation.operationName operationName
            left join fetch op.executor executor
            left join fetch op.productionOrder ord
            where op.serial.id = :serialId
            order by op.seq, operationName.name, op.attempt
            """)
    List<ProductSerialOperation> findBySerialId(
            @Param("serialId") Long serialId
    );

    /**
     * Актуальные операции группы изделий — матрица одного заказа.
     *
     * Фильтр идёт по op.productionOrder, то есть по заказу, В РАМКАХ
     * КОТОРОГО операция выполнена (колонка production_order_id, V20), а
     * не по serial.issuedProductionOrder. Разница принципиальна:
     * issuedProductionOrder — заказ, выдавший серийник (ЗП), тогда как
     * матрицу строят по заказ-комплектующему (ЗНП), который входит в
     * изделие. Один ЗНП комплектует группу датчиков разных выпусков, а
     * один датчик укомплектован несколькими ЗНП, поэтому по заказу
     * выдачи номера матрица заказала бы чужие операции и потеряла свои.
     *
     * Актуальной считается попытка, после которой по этой же операции
     * нет следующей: переделанная попытка (REWORKED) из выдачи
     * исключается, видна только та, что в работе сейчас.
     */
    @Query("""
            select op
            from ProductSerialOperation op
            left join fetch op.serial serial
            left join fetch serial.productClassifier classifier
            left join fetch classifier.sensorCatalog
            left join fetch op.operation operation
            left join fetch operation.operationName operationName
            left join fetch op.executor executor
            where op.productionOrder.id = :productionOrderId
              and op.status <> :reworkedStatus
            order by serial.productType, serial.serial, op.seq
            """)
    List<ProductSerialOperation> findCurrentByProductionOrderId(
            @Param("productionOrderId") Long productionOrderId,
            @Param("reworkedStatus")
                    ProductSerialOperationStatus reworkedStatus
    );

    /**
     * Последняя попытка конкретной операции у изделия.
     *
     * По ней сервис решает, какой attempt записывать следующим при
     * возврате на доработку.
     */
    /*
     * Производный метод вместо @Query с limit: сортировка и отсечение
     * первой строки описаны именем, поэтому не зависят от того,
     * поддерживает ли диалект LIMIT в HQL.
     */
    Optional<ProductSerialOperation>
            findFirstBySerialIdAndOperationIdOrderByAttemptDesc(
                    Long serialId,
                    Long operationId
            );

    /**
     * Все попытки операции у изделия — для колонки истории переделок.
     */
    List<ProductSerialOperation>
            findBySerialIdAndOperationIdOrderByAttemptAsc(
                    Long serialId,
                    Long operationId
            );

    /**
     * Просроченные операции: план вышел, факта нет.
     *
     * today передаётся параметром, а не берётся из базы: запрос должен
     * оставаться воспроизводимым в тестах и не зависеть от часового
     * пояса сервера.
     */
    @Query("""
            select op
            from ProductSerialOperation op
            left join fetch op.serial serial
            left join fetch serial.productClassifier classifier
            left join fetch classifier.sensorCatalog
            left join fetch op.operation operation
            left join fetch operation.operationName operationName
            left join fetch op.executor executor
            where op.plannedDate is not null
              and op.actualDate is null
              and op.plannedDate < :today
              and op.status <> :reworkedStatus
            order by op.plannedDate, serial.productType, serial.serial
            """)
    List<ProductSerialOperation> findOverdue(
            @Param("today") LocalDate today,
            @Param("reworkedStatus")
                    ProductSerialOperationStatus reworkedStatus
    );

    /**
     * Операции, висящие на исполнителе, — его загрузка.
     */
    @Query("""
            select op
            from ProductSerialOperation op
            left join fetch op.serial serial
            left join fetch serial.productClassifier classifier
            left join fetch classifier.sensorCatalog
            left join fetch op.operation operation
            left join fetch operation.operationName operationName
            where op.executor.id = :executorId
              and op.actualDate is null
              and op.status <> :reworkedStatus
            order by op.plannedDate, serial.productType, serial.serial
            """)
    List<ProductSerialOperation> findOpenByExecutor(
            @Param("executorId") Long executorId,
            @Param("reworkedStatus")
                    ProductSerialOperationStatus reworkedStatus
    );

    /**
     * Операции, не закрытые по изделию: «что осталось сделать».
     */
    @Query("""
            select count(op)
            from ProductSerialOperation op
            where op.serial.id = :serialId
              and op.actualDate is null
              and op.status <> :reworkedStatus
            """)
    long countOpenBySerialId(
            @Param("serialId") Long serialId,
            @Param("reworkedStatus")
                    ProductSerialOperationStatus reworkedStatus
    );

    /**
     * Готовность изделия в процентах: доля закрытых попыток.
     *
     * Считаются только актуальные попытки — переделанные не должны
     * занижать процент.
     */
    @Query("""
            select count(op)
            from ProductSerialOperation op
            where op.serial.id = :serialId
              and op.status = :doneStatus
            """)
    long countDoneBySerialId(
            @Param("serialId") Long serialId,
            @Param("doneStatus") ProductSerialOperationStatus doneStatus
    );

    /**
     * Есть ли у изделия операции вообще — отличает «всё сделано»
     * от «маршрут не заведён».
     */
    boolean existsBySerial_Id(Long serialId);

    /**
     * Есть ли у изделия операции в рамках конкретного заказа.
     *
     * Нужен при отвязке заказ-комплектующего от датчика: снимать связь
     * нельзя, пока на неё ссылается история выполнения — иначе записи
     * остались бы на заказе, который к изделию больше не относится.
     */
    boolean existsBySerial_IdAndProductionOrder_Id(
            Long serialId,
            Long productionOrderId
    );

    /**
     * Есть ли по заказу проведения фактом ({@code actual_date}).
     *
     * Дата факта в рамках заказа — событие, а не намерение, и в
     * текущем маршруте её ставит склад: приёмка заказа-комплектующего
     * закрывает комплектовочную операцию принятых ячеек именно этим
     * заказом (см. ZnpAcceptanceService#closeKittingOperations). Поэтому
     * наличие такой строки и означает «по заказу проведены операции на
     * складе», а их отсутствие — что заказ содержит один план и
     * снимается с работы без потери истории.
     *
     * Переделанная попытка (REWORKED) тоже несёт дату факта: работа по
     * ней выполнялась, событие было — в отказе она участвует наравне с
     * закрытой.
     */
    @Query("""
            select count(op) > 0
            from ProductSerialOperation op
            where op.productionOrder.id = :productionOrderId
              and op.actualDate is not null
            """)
    boolean existsPerformedByProductionOrderId(
            @Param("productionOrderId") Long productionOrderId
    );

    /**
     * Есть ли факт по перечню изделий — независимо от того, каким
     * заказом операция поставлена.
     *
     * Нужен удалению выпуска (ЗП): сам выпуск складских операций не
     * проводит, но его датчики укомплектованы чужими ЗНП, и приёмка
     * такого ЗНП оставила факт на изделии выпуска. Освободить номер с
     * пройденной складом операцией — значит потерять прослеживаемость,
     * поэтому выпуск проверяют и по своим изделиям тоже.
     */
    @Query("""
            select count(op) > 0
            from ProductSerialOperation op
            where op.serial.id in :serialIds
              and op.actualDate is not null
            """)
    boolean existsPerformedBySerialIdIn(
            @Param("serialIds") java.util.Collection<Long> serialIds
    );

    /**
     * Снимает ЗАПЛАНИРОВАННЫЕ операции в рамках заказа при его удалении.
     *
     * Снятый с работы заказ не вправе оставлять в цеху и на складе
     * работу, которой не бывать: строка без факта — намерение, и
     * повисшая она осталась бы в матрице изделия и в загрузке
     * исполнителя. Проведённая строка — факт, она заказ переживает;
     * условие {@code actual_date is null} стоит и здесь, чтобы запрос
     * нельзя было применить к заказу с фактами в обход проверки сервиса.
     *
     * Только own-заказ: операции чужих ЗНП, вошедшие в те же изделия,
     * к удаляемому заказу не относятся (колонка production_order_id,
     * V20 — «в рамках какого заказа выполнена операция»).
     */
    @Modifying(
            flushAutomatically = true,
            clearAutomatically = true
    )
    @Query("""
            delete from ProductSerialOperation op
            where op.productionOrder.id = :productionOrderId
              and op.actualDate is null
            """)
    int deletePlannedByProductionOrderId(
            @Param("productionOrderId") Long productionOrderId
    );

    /**
     * Снимает статус «В работе» с незакрытых попыток при отмене заказа:
     * пакетный UPDATE вместо сохранения сотен сущностей по одной.
     */
    @Query("""
            select op
            from ProductSerialOperation op
            where op.productionOrder.id = :productionOrderId
              and op.actualDate is null
            """)
    List<ProductSerialOperation> findUnclosedByProductionOrderId(
            @Param("productionOrderId") Long productionOrderId
    );

    /*
     * ============================================================
     * Снятие плана цеховых операций при удалении заказа покупателя
     * ============================================================
     */

    /**
     * Удаляет ЗАПЛАНИРОВАННЫЕ операции изделий заказа покупателя.
     *
     * Заказ, снятый с работы, не должен оставлять в цехе работу, которой
     * не бывать: строка без факта — намерение, а не событие, и висеть
     * после удаления заказа она не вправе (исполнитель видел бы работу,
     * у которой нет основания).
     *
     * УДАЛЯЕТСЯ ТОЛЬКО ПЛАН (actual_date is null). Проведённая строка —
     * факт работы, он переживает заказ ровно так же, как строит отказ
     * весь заказ при попытке удаления (см.
     * CustomerOrderRepository#existsPerformedSerialOperation); условие
     * стоит и здесь, чтобы запрос нельзя было применить к заказу с
     * фактами в обход сервиса.
     *
     * Заказ относится к операции двумя путями, и проверяются оба — те
     * же две ветви, что у проверки перед удалением:
     *
     *   * операция поставлена в рамках заказа на производство, у
     *     которого это заказ покупателя основание (production_order_id,
     *     V20 — «в рамках какого заказа выполнена операция», а НЕ
     *     serial.issuedProductionOrder: один ЗНП комплектует датчики
     *     разных выпусков);
     *   * изделие зарезервировано позицией самого заказа покупателя
     *     (product_serials.customer_order_item_id, V45) — такие номера
     *     живут до всякого выпуска.
     *
     * Подзапросы ведут на ProductionOrder и ProductSerial, а не на свою
     * таблицу: MySQL отклоняет DELETE с подзапросом на удаляемую таблицу
     * (ERROR 1093), а по чужой таблице запрос проходит. Навигация идёт
     * по колонкам foreign key (op.productionOrder.id, op.serial.id), без
     * join — INNER join внутри OR отбросил бы строки, у которых
     * заполнена только одна из ветвей.
     *
     * Вызывать ДО освобождения резерва номеров: unlinkReleased...
     * обнуляет customer_order_item_id, и вторая ветвь перестала бы
     * что-либо находить.
     */
    @Modifying(
            flushAutomatically = true,
            clearAutomatically = true
    )
    @Query("""
            delete from ProductSerialOperation op
            where op.actualDate is null
              and (
                    op.productionOrder.id in (
                        select ord.id
                        from ProductionOrder ord
                        where ord.customerOrder.id = :customerOrderId
                    )
                 or op.serial.id in (
                        select serial.id
                        from ProductSerial serial
                        where serial.customerOrderItem
                                  .customerOrder.id = :customerOrderId
                    )
              )
            """)
    int deletePlannedByCustomerOrderId(
            @Param("customerOrderId") Long customerOrderId
    );

    /**
     * Проведённые фактом строки маршрута по заказу покупателя —
     * количество для предпросмотра жёсткого удаления.
     *
     * Считает обе ветви привязки, как и {@link #deletePlannedByCustomerOrderId}:
     * операция поставлена в рамках заказа на производство с этим
     * заказом покупателя основанием, либо изделие зарезервировано
     * позицией самого заказа.
     */
    @Query("""
            select count(op)
            from ProductSerialOperation op
            where op.actualDate is not null
              and (
                    op.productionOrder.id in (
                        select ord.id
                        from ProductionOrder ord
                        where ord.customerOrder.id = :customerOrderId
                    )
                 or op.serial.id in (
                        select serial.id
                        from ProductSerial serial
                        where serial.customerOrderItem
                                  .customerOrder.id = :customerOrderId
                    )
              )
            """)
    long countPerformedByCustomerOrderId(
            @Param("customerOrderId") Long customerOrderId
    );

    /*
     * ============================================================
     * Жёсткое удаление заказа (раздел «Очистка данных»)
     * ============================================================
     */

    /**
     * Плановые строки маршрута заказа — количество для предпросмотра.
     *
     * Считается отдельно от проведённых: на экране предпросмотра это
     * две разные группы с разной ценой удаления, и сведение их в одну
     * цифру лишило бы администратора возможности удалить план, оставив
     * отметки цеха о сделанной работе.
     */
    @Query("""
            select count(op)
            from ProductSerialOperation op
            where op.productionOrder.id = :productionOrderId
              and op.actualDate is null
            """)
    long countPlannedByProductionOrderId(
            @Param("productionOrderId") Long productionOrderId
    );

    /** Проведённые фактом строки маршрута заказа — количество. */
    @Query("""
            select count(op)
            from ProductSerialOperation op
            where op.productionOrder.id = :productionOrderId
              and op.actualDate is not null
            """)
    long countPerformedByProductionOrderId(
            @Param("productionOrderId") Long productionOrderId
    );

    /**
     * Наименования операций проведённых строк — подписка предупреждения.
     *
     * Отказ обязан назвать, какие именно работы уже закрыты фактом,
     * иначе «есть проведённые операции» выглядело бы как отказ без
     * причины. Distinct: одну операцию проходят десятки экземпляров.
     */
    @Query("""
            select distinct name.name
            from ProductSerialOperation op
            join op.operation operation
            join operation.operationName name
            where op.productionOrder.id = :productionOrderId
              and op.actualDate is not null
            order by name.name asc
            """)
    List<String> findPerformedOperationNamesByProductionOrderId(
            @Param("productionOrderId") Long productionOrderId
    );

    /**
     * Удаляет ВСЕ строки маршрута заказа, включая проведённые фактом.
     *
     * Отдельный запрос, а не снятие условия {@code actual_date is null}
     * из {@link #deletePlannedByProductionOrderId}: тот задуман как
     * безопасный — его можно применить к любому заказу, и факты он не
     * тронет даже по ошибке. Здесь же удаление фактов осознанное, и
     * проверка «администратор подтвердил удаление проведённых операций»
     * живёт в сервисе, а не в запросе.
     */
    @Modifying(
            flushAutomatically = true,
            clearAutomatically = true
    )
    @Query("""
            delete from ProductSerialOperation op
            where op.productionOrder.id = :productionOrderId
            """)
    int deleteAllByProductionOrderId(
            @Param("productionOrderId") Long productionOrderId
    );

    /**
     * Операций по удаляемым изделиям — количество для предупреждения.
     *
     * Нужна проверке отката прихода: строка маршрута на номере
     * означает, что изделие уже прошло хотя бы одну операцию цеха, и
     * убрать такой номер из реестра значит оставить операцию без
     * изделия (её ключ висит на реестре с ON DELETE CASCADE, V19).
     */
    @Query("""
            select count(op)
            from ProductSerialOperation op
            where op.serial.id in :serialIds
            """)
    long countBySerialIdIn(
            @Param("serialIds") java.util.Collection<Long> serialIds
    );

    /**
     * Плановые строки маршрута по номерам — количество.
     *
     * Нужен предпросмотр удаления заказа покупателя: его изделия
     * держат резерв номеров (V45), и удаление резерва снимает с
     * номеров и маршрут. План и факт разделены, потому что удаление
     * факта — отметка о выполненной работе цеха, и администратор
     * обязан видеть её отдельно (миграция V122).
     */
    @Query("""
            select count(op)
            from ProductSerialOperation op
            where op.actualDate is null
              and op.serial.id in :serialIds
            """)
    long countPlannedBySerialIdIn(
            @Param("serialIds") java.util.Collection<Long> serialIds
    );

    /** Проведённые фактом строки маршрута по номерам — количество. */
    @Query("""
            select count(op)
            from ProductSerialOperation op
            where op.actualDate is not null
              and op.serial.id in :serialIds
            """)
    long countPerformedBySerialIdIn(
            @Param("serialIds") java.util.Collection<Long> serialIds
    );

    /* ============================================================
       ФАКТИЧЕСКАЯ ПРОИЗВОДИТЕЛЬНОСТЬ (раздел «Мощности»)

       Источник — закрытые фактом строки маршрута (actual_date +
       статус DONE). Трудоёмкость в этих строках не хранится:
       норма живёт в tech_process_operations и привязана к паре
       «маршрут + операция», а не к факту цеха. Поэтому часы
       считаются через среднюю норму операции по всем маршрутам —
       это оценка выработки в нормо-часах, а не бухгалтерский учёт.

       Join с tech_process_operations в агрегатах запрещён
       осознанно: одна операция входит в несколько маршрутов, и
       join размножил бы строку факта столько раз, в скольких
       маршрутах она участвует, завысив все счётчики.
       ============================================================ */

    /** Закрытых фактом операций за период. */
    @Query("""
            select count(op)
            from ProductSerialOperation op
            where op.actualDate between :from and :to
              and op.status
                  = ru.company.production.entity
                      .ProductSerialOperationStatus.DONE
            """)
    long countDoneBetween(
            @Param("from") LocalDate from,
            @Param("to") LocalDate to
    );

    /** Уникальных изделий, прошедших через цеха за период. */
    @Query("""
            select count(distinct op.serial.id)
            from ProductSerialOperation op
            where op.actualDate between :from and :to
              and op.status
                  = ru.company.production.entity
                      .ProductSerialOperationStatus.DONE
            """)
    long countUniqueSerialsBetween(
            @Param("from") LocalDate from,
            @Param("to") LocalDate to
    );

    /** Операций, закрытых позже плановой даты. */
    @Query("""
            select count(op)
            from ProductSerialOperation op
            where op.actualDate between :from and :to
              and op.plannedDate is not null
              and op.actualDate > op.plannedDate
              and op.status
                  = ru.company.production.entity
                      .ProductSerialOperationStatus.DONE
            """)
    long countLateBetween(
            @Param("from") LocalDate from,
            @Param("to") LocalDate to
    );

    /** Повторных попыток (переделок) за период. */
    @Query("""
            select count(op)
            from ProductSerialOperation op
            where op.actualDate between :from and :to
              and op.attempt > 1
              and op.status
                  = ru.company.production.entity
                      .ProductSerialOperationStatus.DONE
            """)
    long countReworkBetween(
            @Param("from") LocalDate from,
            @Param("to") LocalDate to
    );

    /*
     * Выработка в нормо-часах: сумма средних норм закрытых операций.
     *
     * JPQL не поддерживает sum(select avg(...)), поэтому расчёт
     * выполняется в два шага в сервисе:
     *   1. findDistinctOperationIdsBetween — уникальные operation.id
     *   2. avgLaborHoursByOperationIds — среднее по всем маршрутам
     */

    /**
     * Факт по подразделениям: количество операций, изделий,
     * просрочек и переделок.
     *
     * Подразделение берётся от операции (left join): операции без
     * цеха не должны теряться из отчёта — их показывают отдельной
     * строкой с пустым названием.
     */
    @Query("""
            select unit.id                    as unitId,
                   unit.name                  as unitName,
                   service.code               as serviceCode,
                   service.name               as serviceName,
                   count(op)                  as doneOperations,
                   count(distinct op.serial.id) as uniqueSerials,
                   sum(case when op.plannedDate is not null
                             and op.actualDate > op.plannedDate
                            then 1 else 0 end) as lateOperations,
                   sum(case when op.attempt > 1
                            then 1 else 0 end) as reworkOperations
            from ProductSerialOperation op
            join op.operation operation
            left join operation.organizationUnit unit
            left join unit.service service
            where op.actualDate between :from and :to
              and op.status
                  = ru.company.production.entity
                      .ProductSerialOperationStatus.DONE
            group by unit.id, unit.name, service.code, service.name
            order by count(op) desc
            """)
    List<UnitActualRow> aggregateByUnit(
            @Param("from") LocalDate from,
            @Param("to") LocalDate to
    );

    /** «Подразделение → факт за период». */
    interface UnitActualRow {

        Long getUnitId();

        String getUnitName();

        String getServiceCode();

        String getServiceName();

        Long getDoneOperations();

        Long getUniqueSerials();

        Long getLateOperations();

        Long getReworkOperations();
    }

    /** Факт по дням — источник недельного тренда. */
    @Query("""
            select op.actualDate as day, count(op) as done
            from ProductSerialOperation op
            where op.actualDate between :from and :to
              and op.status
                  = ru.company.production.entity
                      .ProductSerialOperationStatus.DONE
            group by op.actualDate
            order by op.actualDate asc
            """)
    List<DayCountRow> actualCountByDay(
            @Param("from") LocalDate from,
            @Param("to") LocalDate to
    );

    /** План по дням — знаменатель для «факт к плану». */
    @Query("""
            select op.plannedDate as day, count(op) as planned
            from ProductSerialOperation op
            where op.plannedDate between :from and :to
            group by op.plannedDate
            order by op.plannedDate asc
            """)
    List<DayCountRow> plannedCountByDay(
            @Param("from") LocalDate from,
            @Param("to") LocalDate to
    );

    /** «День → количество». */
    interface DayCountRow {

        LocalDate getDay();

        Long getDone();
    }

    /** Выработка исполнителей, упорядоченная по количеству. */
    @Query("""
            select op.performedBy.id          as executorId,
                   u.fullName                 as executorName,
                   count(op)                  as doneOperations,
                   sum(case when op.plannedDate is not null
                             and op.actualDate > op.plannedDate
                            then 1 else 0 end) as lateOperations,
                   sum(case when op.attempt > 1
                            then 1 else 0 end) as reworkOperations
            from ProductSerialOperation op
            join op.performedBy u
            where op.actualDate between :from and :to
              and op.status
                  = ru.company.production.entity
                      .ProductSerialOperationStatus.DONE
            group by op.performedBy.id, u.fullName
            order by count(op) desc
            """)
    List<ExecutorRow> executorRanking(
            @Param("from") LocalDate from,
            @Param("to") LocalDate to
    );

    /** «Исполнитель → выработка». */
    interface ExecutorRow {

        Long getExecutorId();

        String getExecutorName();

        Long getDoneOperations();

        Long getLateOperations();

        Long getReworkOperations();
    }

    /**
     * Отставшие от плана операции.
     *
     * Разницу в днях считает сервис: вычитать даты в JPQL надёжнее
     * вне запроса, чем полагаться на cast, который диалект MySQL
     * переносит по-разному.
     */
    @Query("""
            select classifier.code            as classifierCode,
                   serial.serial              as serialNumber,
                   operationName.name         as operationName,
                   unit.name                  as unitName,
                   u.fullName                 as executorName,
                   op.plannedDate             as plannedDate,
                   op.actualDate              as actualDate
            from ProductSerialOperation op
            join op.serial serial
            left join serial.productClassifier classifier
            join op.operation operation
            join operation.operationName operationName
            left join operation.organizationUnit unit
            left join op.performedBy u
            where op.actualDate between :from and :to
              and op.plannedDate is not null
              and op.actualDate > op.plannedDate
              and op.status
                  = ru.company.production.entity
                      .ProductSerialOperationStatus.DONE
            order by op.actualDate - op.plannedDate desc
            """)
    List<LateOperationRowView> findLateOperations(
            @Param("from") LocalDate from,
            @Param("to") LocalDate to
    );

    /** «Отставшая операция». */
    interface LateOperationRowView {

        Integer getClassifierCode();

        Integer getSerialNumber();

        String getOperationName();

        String getUnitName();

        String getExecutorName();

        LocalDate getPlannedDate();

        LocalDate getActualDate();
    }

    /*
     * ============================================================
       ФАКТИЧЕСКАЯ ПРОИЗВОДИТЕЛЬНОСТЬ (раздел «Мощности»

       Источник — закрытые фактом строки маршрута (actual_date +
       статус DONE). Трудоёмкость в этих строках не хранится:
       норма живёт в tech_process_operations и привязана к паре
       «маршрут + операция», а не к факту цеха. Поэтому часы
       считаются через среднюю норму операции по всем маршрутам —
       это оценка выработки в нормо-часах, а не бухгалтерский учёт.

       Join с tech_process_operations в агрегатах запрещён
       осознанно: одна операция входит в несколько маршрутов, и
       join размножил бы строку факта столько раз, в скольких
       маршрутах она участвует, завышая все счётчики.

       Для расчёта суммы средних норм используется двухшаговый
       подход в сервисе:
         1. findDistinctOperationIdsBetween — уникальные operation.id
         2. avgLaborHoursByOperationIds — среднее по всем маршрутам
    */

    /** Уникальные operation.id, участвовавшие в факте за период. */
    @Query("""
            select distinct op.operation.id
            from ProductSerialOperation op
            where op.actualDate between :from and :to
              and op.status
                  = ru.company.production.entity
                      .ProductSerialOperationStatus.DONE
            """)
    List<Long> findDistinctOperationIdsBetween(
            @Param("from") LocalDate from,
            @Param("to") LocalDate to
    );

    /**
     * Средняя норма laborHours по всем маршрутам для заданных
     * operationIds. Используется сервисом для расчёта выработки
     * в нормо-часах (сумма средних = countDone * avgNorm).
     */
    @Query("""
            select coalesce(avg(tpo.laborHours), 0)
            from TechProcessOperation tpo
            where tpo.operation.id in :operationIds
            """)
    BigDecimal avgLaborHoursByOperationIds(
            @Param("operationIds") List<Long> operationIds
    );
}