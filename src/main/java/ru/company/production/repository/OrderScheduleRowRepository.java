package ru.company.production.repository;

import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import ru.company.production.entity.OrderScheduleRow;
import ru.company.production.entity.ScheduleRowStatus;
import ru.company.production.entity.ZnpKind;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * Строки графика заказов покупателя.
 *
 * Запросы построены вокруг двух задач: показать диспетчеру расчёт по
 * заказу и посчитать загрузку подразделений по уже внесённым в план
 * строкам (CONFIRMED). Предварительные строки (DRAFT) в загрузку не
 * входят — иначе черновик, который так и не подтвердили, занял бы
 * людей и отклонил бы следующий заказ.
 *
 * СОБЛЮДЕНИЕ ПО ЗАКАЗУ, СНЯТОМУ С РАБОТЫ.
 * Все запросы цеха и загрузки держат условие по active основания
 * строки. Заказ снимается с работы без удаления строки (status =
 * DELETED, active = false), и снятый заказ обязан забрать с собой свой
 * план: иначе руководитель видел бы работу без основания, а
 * планировщик считал бы её занятой.
 *
 * Оснований у строки два (V56): заказ покупателя и заказ на
 * производство. Условие записано парой EXISTS, а не навигацией
 * row.customerOrder.active — навигация порождает неявный inner join и
 * отбросила бы строки группового ЗНП, у которых заказа покупателя нет
 * вовсе; та же навигация внутри OR отбросила бы и строки плана, для
 * которых не задано второе основание. EXISTS join не строит, а
 * «ровно одно основание» гарантирует chk_osr_base_exactly_one, поэтому
 * пара EXISTS и читается, и работает как «основание активно».
 *
 * Разовую чистку накопленного делает V47; фильтр нужен, чтобы план не
 * возвращался.
 *
 * Исключения осознанны: findByOrderId, findByCustomerOrderIdAndStatus и
 * deleteByOrderIdAndStatus работают по конкретному заказу — фильтр там
 * только помешал бы снять план с уже снятого заказа, а
 * findRouteRowsOfOrders обслуживает проверку зависимостей перед
 * проведением, где нужны все строки заказа целиком.
 */
@Repository
public interface OrderScheduleRowRepository
        extends JpaRepository<OrderScheduleRow, Long> {

    /**
     * Строки заказа в порядке расчёта: позиция → экземпляр → операция.
     */
    @Query("""
            select row
            from OrderScheduleRow row
            where row.customerOrder.id = :orderId
            order by row.itemPosition asc,
                     row.instanceIndex asc,
                     row.seq asc
            """)
    List<OrderScheduleRow> findByOrderId(@Param("orderId") Long orderId);

    /**
     * Строки плана заказа для диаграммы Ганта: операции с подразделением
     * и наименованием, в порядке маршрута.
     *
     * Fetch обязателен: карточка заказа строится вне транзакции, а
     * диаграмма читает операцию и подразделение строки.
     */
    @EntityGraph(attributePaths = {
            "operation",
            "operation.operationName",
            "organizationUnit"
    })
    @Query("""
            select row
            from OrderScheduleRow row
            where row.customerOrder.id = :orderId
              and row.status = :status
            order by row.itemPosition asc,
                     row.instanceIndex asc,
                     row.seq asc
            """)
    List<OrderScheduleRow> findPlanRowsByOrderId(
            @Param("orderId") Long orderId,
            @Param("status") ScheduleRowStatus status
    );

    /**
     * Внесённые в план строки заказа по конкретной операции.
     *
     * Нужен проверке при взятии ЗНП в работу: «заказ поставлен в
     * планирование» означает, что по его основанию (заказу покупателя)
     * расчёт внесён в план, то есть строки этой операции есть в статусе
     * CONFIRMED. Строка DRAFT планом не считается — она ничего не занимает
     * и цеху не видна (см. комментарий класса).
     *
     * Навигация по идентификаторам, а не по сущностям: проверка вызывается
     * в момент смены статуса, и разыменовывать lazy-связи незачем.
     */
    @Query("""
            select count(row.id)
            from OrderScheduleRow row
            where row.customerOrder.id = :orderId
              and row.operation.id = :operationId
              and row.status = :status
            """)
    long countConfirmedByOrderAndOperation(
            @Param("orderId") Long orderId,
            @Param("operationId") Long operationId,
            @Param("status") ScheduleRowStatus status
    );

    /**
     * Есть ли по операции в плане заказа покупателя хоть одна строка —
     * в любом статусе, включая черновик.
     *
     * Нужен проверке планирования ЗНП: маршрут выгрузки и маршрут
     * планирования могут разойтись (V112), и операция, к которой
     * привязан ЗНП, в план заказа покупателя не входит вовсе. Ноль
     * здесь значит «эту операцию этот план не планирует», а не
     * «черновик ещё не подтверждён» — это различает
     * {@link #countConfirmedByOrderAndOperation}.
     */
    @Query("""
            select count(row.id)
            from OrderScheduleRow row
            where row.customerOrder.id = :orderId
              and row.operation.id = :operationId
            """)
    long countByOrderAndOperation(
            @Param("orderId") Long orderId,
            @Param("operationId") Long operationId
    );

    /**
     * Внесённые в план строки заказа покупателя в указанном статусе —
     * «заказ поставлен в план» целиком, без привязки к операции.
     *
     * Нужен проверке планирования ЗНП: по нему видно, что заказ
     * покупателя вообще планировался, и отличие нуля от
     * {@link #countByOrderAndOperation} значит «операция вне плана»,
     * а не «плана нет вовсе».
     */
    @Query("""
            select count(row.id)
            from OrderScheduleRow row
            where row.customerOrder.id = :orderId
              and row.status = :status
            """)
    long countConfirmedByOrder(
            @Param("orderId") Long orderId,
            @Param("status") ScheduleRowStatus status
    );

    /**
     * Последняя плановая дата строк указанной позиции заказа.
     *
     * Нужен достраиванию недостающего задания на комплектование при
     * взятии ЗНП в работу: новая строка встаёт в тот же день, что и
     * остальные работы позиции, а не в произвольную дату.
     */
    @Query("""
            select max(row.plannedDate)
            from OrderScheduleRow row
            where row.customerOrder.id = :orderId
              and row.itemPosition = :itemPosition
              and row.status = :status
            """)
    LocalDate findMaxPlannedDateByOrderAndPosition(
            @Param("orderId") Long orderId,
            @Param("itemPosition") Integer itemPosition,
            @Param("status") ScheduleRowStatus status
    );

    /**
     * Последняя плановая дата строк всего заказа покупателя — резервный
     * ориентир, когда у позиции ещё нет ни одной строки плана.
     */
    @Query("""
            select max(row.plannedDate)
            from OrderScheduleRow row
            where row.customerOrder.id = :orderId
              and row.status = :status
            """)
    LocalDate findMaxPlannedDateByOrder(
            @Param("orderId") Long orderId,
            @Param("status") ScheduleRowStatus status
    );

    List<OrderScheduleRow> findByCustomerOrderIdAndStatus(
            Long orderId,
            ScheduleRowStatus status
    );

    /**
     * Внесённые в план строки за период — источник занятого времени
     * для расчёта загрузки. Ограничение диапазоном дат держит выборку
     * в пределах горизонта планирования, а не по всей истории.
     */
    @Query("""
            select row
            from OrderScheduleRow row
            where row.status = :status
              and (exists (select 1 from CustomerOrder co
                           where co.id = row.customerOrder.id
                             and co.active = true)
                or exists (select 1 from ProductionOrder po
                           where po.id = row.productionOrder.id
                             and po.active = true))
              and row.plannedDate between :from and :to
            """)
    List<OrderScheduleRow> findConfirmedInRange(
            @Param("status") ScheduleRowStatus status,
            @Param("from") LocalDate from,
            @Param("to") LocalDate to
    );

    /*
     * Занятость этапов чужими заказами: строки перепланируемого заказа
     * исключаются, иначе его же прошлый план удвоил бы загрузку и
     * следующий расчёт уехал бы в бесконечный сдвиг дат.
     *
     * Исключение пишется через «is null или не совпало» (V56): для строки
     * группового ЗНП наивное «row.customerOrder.id <> :excludeOrderId»
     * даёт NULL, а не «истина», и чужой план ЗНП исчез бы из загрузки —
     * реальный этап оказался бы свободнее, чем он есть на самом деле.
     */
    @Query("""
            select row
            from OrderScheduleRow row
            where row.status = :status
              and (exists (select 1 from CustomerOrder co
                           where co.id = row.customerOrder.id
                             and co.active = true)
                or exists (select 1 from ProductionOrder po
                           where po.id = row.productionOrder.id
                             and po.active = true))
              and (row.customerOrder.id is null
                   or row.customerOrder.id <> :excludeOrderId)
              and row.plannedDate between :from and :to
            """)
    List<OrderScheduleRow> findConfirmedExcludingOrder(
            @Param("status") ScheduleRowStatus status,
            @Param("from") LocalDate from,
            @Param("to") LocalDate to,
            @Param("excludeOrderId") Long excludeOrderId
    );

    /*
     * Тот же снимок занятого времени для расчёта плана заказа на
     * производство (V56): исключаются его собственные строки, а план
     * заказов покупателя и прочих групповых заказов остаётся в загрузке.
     *
     * Метод отдельный, а не второй параметр в предыдущем: JPQL-сравнение
     * с пустым параметром вернуло бы NULL и молча выбросило из загрузки
     * все строки другой ветви.
     */
    @Query("""
            select row
            from OrderScheduleRow row
            where row.status = :status
              and (exists (select 1 from CustomerOrder co
                           where co.id = row.customerOrder.id
                             and co.active = true)
                or exists (select 1 from ProductionOrder po
                           where po.id = row.productionOrder.id
                             and po.active = true))
              and (row.productionOrder.id is null
                   or row.productionOrder.id <> :excludeProductionOrderId)
              and row.plannedDate between :from and :to
            """)
    List<OrderScheduleRow> findConfirmedExcludingProductionOrder(
            @Param("status") ScheduleRowStatus status,
            @Param("from") LocalDate from,
            @Param("to") LocalDate to,
            @Param("excludeProductionOrderId") Long excludeProductionOrderId
    );

    /*
     * Снимает предварительный расчёт перед новым: повторное
     * «Планировать заказ» должно пересобирать черновик, а не копить
     * его поверх старого.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            delete from OrderScheduleRow row
            where row.customerOrder.id = :orderId
              and row.status = :status
            """)
    int deleteByOrderIdAndStatus(
            @Param("orderId") Long orderId,
            @Param("status") ScheduleRowStatus status
    );

    /*
     * Внесённые в план строки заказа на производство — тот же признак
     * «поставлен в планирование», что и для плана заказа покупателя,
     * но по второй ветви основания (V56).
     *
     * Нужен стражу при взятии в работу: у группового ЗНП заказа
     * покупателя нет, и по старой ветви он остался бы «не спланирован»
     * навсегда, заблокировав взятие в работу родителя. Работа по такому
     * заказу ведётся техпроцессом, поэтому требуется не конкретная
     * операция, а любой внесённый в план маршрут.
     */
    long countByProductionOrder_IdAndStatus(
            Long productionOrderId,
            ScheduleRowStatus status
    );

    /*
     * Внесённые в план строки заказа на производство по конкретной
     * операции — для заказов, привязанных к выпуску.
     */
    @Query("""
            select count(row.id)
            from OrderScheduleRow row
            where row.productionOrder.id = :productionOrderId
              and row.operation.id = :operationId
              and row.status = :status
            """)
    long countConfirmedByProductionOrderAndOperation(
            @Param("productionOrderId") Long productionOrderId,
            @Param("operationId") Long operationId,
            @Param("status") ScheduleRowStatus status
    );

    /*
     * Незакрытые комплектовочные строки заказа на производство.
     *
     * Нужны складу: заказ-комплектующий закрывается, когда проведены
     * ВСЕ входящие в него комплектования, а не первое из них.
     * Заказы, у которых ЗНП разбит на несколько комплектований
     * (ячейки и материалы), считаются отдельно по каждому, и
     * закрытие всего заказа наступает только по последнему.
     *
     * Типы операций передаются параметром: перечень комплектовочных
     * типов держит справочник операций, а не запрос.
     */
    @Query("""
            select count(row.id)
            from OrderScheduleRow row
            where row.productionOrder.id = :productionOrderId
              and row.completedAt is null
              and upper(trim(row.operation.operationType.code))
                  in :typeCodes
            """)
    long countOpenKittingRows(
            @Param("productionOrderId") Long productionOrderId,
            @Param("typeCodes") List<String> typeCodes
    );

    /** План заказа на производство в порядке расчёта. */
    @Query("""
            select row
            from OrderScheduleRow row
            where row.productionOrder.id = :productionOrderId
            order by row.instanceIndex asc,
                     row.seq asc
            """)
    List<OrderScheduleRow> findByProductionOrderId(
            @Param("productionOrderId") Long productionOrderId
    );

    /*
     * Сводка строк плана заказа на производство по операциям.
     *
     * Нужна предпросмотру смены техпроцесса: чтобы подписать судьбу
     * каждой операции, разделу нужно по ней ДВЕ цифры — сколько строк
     * заведено планом и сколько из них цех уже провёл. «Проведено 3 из
     * 24» и «проведено 24 из 24» читаются по-разному: первая операция
     * ещё в работе, вторая закрыта целиком, и снимать её нельзя.
     *
     * Скалярная проекция, а не сущности: операция одна на весь маршрут,
     * а разыменование lazy-связей ради двух счётчиков при выключенном
     * open-in-view дало бы лишний обход справочника.
     */
    @Query("""
            select row.operation.id                                       as operationId,
                   count(row.id)                                          as rowCount,
                   sum(case when row.completedAt is not null then 1 else 0 end) as doneCount
            from OrderScheduleRow row
            where row.productionOrder.id = :productionOrderId
            group by row.operation.id
            """)
    List<PlanOperationStatView> findPlanStatsOfProductionOrder(
            @Param("productionOrderId") Long productionOrderId
    );

    /** Строка сводки плана: операция, её строки и проведённые из них. */
    interface PlanOperationStatView {

        Long getOperationId();

        Long getRowCount();

        Long getDoneCount();
    }

    List<OrderScheduleRow> findByProductionOrderIdAndStatus(
            Long productionOrderId,
            ScheduleRowStatus status
    );

    /*
     * Дата окончания плана заказа на производство — максимум плановой
     * даты его строк.
     *
     * Нужна складу: срок комплектования подсборок кладовщик читает не из
     * карточки заказа (групповой ЗНП заводят без внешнего срока), а из
     * расчёта, который план уже содержит. Пакетный запрос на страницу
     * списков держит выборку одним обращением к базе.
     *
     * Статус передают параметром: черновик плана ничего не занимает и
     * цеху не виден, поэтому сроком считать его нельзя.
     */
    @Query("""
            select row.productionOrder.id as orderId,
                   max(row.plannedDate)   as endDate
            from OrderScheduleRow row
            where row.status = :status
              and row.productionOrder.id in :orderIds
            group by row.productionOrder.id
            """)
    List<PlanEndDateView> findPlanEndDatesOfProductionOrders(
            @Param("status") ScheduleRowStatus status,
            @Param("orderIds") Collection<Long> orderIds
    );

    /**
     * Дата окончания плана всего заказа покупателя — максимум плановой
     * даты его строк.
     *
     * Нужна списку заказов на производство: у выпуска верхнего уровня
     * собственной комплектовочной операции нет, и его срок — конец
     * плана заказа покупателя целиком (последняя операция маршрута).
     * Черновик (DRAFT) планом не считается, как и в остальных
     * запросах планирования.
     */
    @Query("""
            select row.customerOrder.id as orderId,
                   max(row.plannedDate) as endDate
            from OrderScheduleRow row
            where row.status = :status
              and row.customerOrder.id in :customerOrderIds
            group by row.customerOrder.id
            """)
    List<PlanEndDateView> findPlanEndDatesOfCustomerOrders(
            @Param("status") ScheduleRowStatus status,
            @Param("customerOrderIds") Collection<Long> customerOrderIds
    );

    /**
     * Дата окончания плана вложенного ЗНП: строки его комплектовочной
     * операции в графике заказа покупателя.
     *
     * Заказ-комплектующий, вложенный в выпуск, собственной ветви плана
     * не имеет (V56) — его работу планирует заказ покупателя, и ключом
     * служат пара «заказ покупателя + операция».
     */
    @Query("""
            select row.customerOrder.id as orderId,
                   row.operation.id     as operationId,
                   max(row.plannedDate) as endDate
            from OrderScheduleRow row
            where row.status = :status
              and row.customerOrder.id in :customerOrderIds
              and row.operation.id in :operationIds
            group by row.customerOrder.id, row.operation.id
            """)
    List<PlanOperationEndDateView> findPlanEndDatesOfOrderOperations(
            @Param("status") ScheduleRowStatus status,
            @Param("customerOrderIds") Collection<Long> customerOrderIds,
            @Param("operationIds") Collection<Long> operationIds
    );

    /*
     * Незакрытые строки плана набора заказов — «где сейчас позиции».
     *
     * Список групповых ЗНП показывает операцию, на которой заказ стоит
     * незакрытыми позициями. Скалярная проекция, а не сущности: список
     * читает десятки заказов разом, а разыменование lazy-связей ради
     * двух колонок при выключенном open-in-view дало бы или N+1, или
     * LazyInitializationException.
     *
     * Порядок — заказ, экземпляр, шаг маршрута: вызывающий код берёт
     * ПЕРВУЮ открытую строку экземпляра как его текущую работу, и без
     * сортировки по seq первой оказалась бы произвольная работа.
     *
     * Строки снятого с работы заказа не нужны: список фильтрует
     * активные заказы, а закрытые строки (completedAt) исключены —
     * проведённая работа позицию не держит.
     */
    @Query("""
            select row.productionOrder.id    as orderId,
                   row.instanceIndex         as instanceIndex,
                   row.seq                   as seq,
                   operationName.name        as operationName,
                   rowUnit.name              as unitName,
                   operationUnit.name        as operationUnitName
            from OrderScheduleRow row
            join row.operation operation
            join operation.operationName operationName
            left join row.organizationUnit rowUnit
            left join operation.organizationUnit operationUnit
            where row.productionOrder.id in :orderIds
              and row.completedAt is null
            order by row.productionOrder.id asc,
                     row.instanceIndex asc,
                     row.seq asc
            """)
    List<OpenPlanRowView> findOpenPlanRowsOfProductionOrders(
            @Param("orderIds") Collection<Long> orderIds
    );

    /*
     * Строки графика для анализа мощностей: CONFIRMED и DRAFT
     * в диапазоне дат. CONFIRMED — внесённый план, он занимает
     * людей; DRAFT — предварительный расчёт, показывается отдельно.
     *
     * Подразделение взято явным left join: у строки плана адреса
     * может не быть (план построен до назначения цеха), и такая
     * строка обязана попасть в выборку — анализ как раз и показывает
     * загрузку, которую некуда отнести. Неявный join по имени
     * подразделения отбросил бы эти строки inner join'ом.
     */
    @Query("""
            select row.plannedDate              as plannedDate,
                   row.laborHours               as laborHours,
                   unit.id                      as unitId,
                   unit.name                    as unitName,
                   op.id                        as operationId,
                   operationName.name           as operationName,
                   row.status                   as status
            from OrderScheduleRow row
            left join row.organizationUnit unit
            join row.operation op
            join op.operationName operationName
            where row.plannedDate between :from and :to
              and row.status in :statuses
              and (
                  exists (select 1 from CustomerOrder co
                          where co.id = row.customerOrder.id
                            and co.active = true)
                  or exists (select 1 from ProductionOrder po
                             where po.id = row.productionOrder.id
                               and po.active = true)
              )
            """)
    List<CapacityRowView> findRowsForCapacityAnalysis(
            @Param("from") LocalDate from,
            @Param("to") LocalDate to,
            @Param("statuses") List<ScheduleRowStatus> statuses
    );

    /** «Строка плана для анализа мощностей». */
    interface CapacityRowView {

        LocalDate getPlannedDate();

        BigDecimal getLaborHours();

        /** Подразделение-адрес строки; пусто, если адрес не назначен. */
        Long getUnitId();

        String getUnitName();

        Long getOperationId();

        String getOperationName();

        ScheduleRowStatus getStatus();
    }

    /*
     * План по подразделениям: сумма labor_hours по CONFIRMED строкам
     * графика, сгруппированная по цехам. Нужна для расчёта
     * utilizationPercent в UnitOperationStats — отношение факта к плану.
     */
    @Query("""
            select unit.id                      as unitId,
                   unit.name                    as unitName,
                   coalesce(sum(row.laborHours), 0) as totalLaborHours
            from OrderScheduleRow row
            left join row.organizationUnit unit
            where row.plannedDate between :from and :to
              and row.status
                  = ru.company.production.entity.ScheduleRowStatus.CONFIRMED
              and (
                  exists (select 1 from CustomerOrder co
                          where co.id = row.customerOrder.id
                            and co.active = true)
                  or exists (select 1 from ProductionOrder po
                             where po.id = row.productionOrder.id
                               and po.active = true)
              )
            group by unit.id, unit.name
            order by sum(row.laborHours) desc
            """)
    List<UnitPlannedRow> aggregatePlannedByUnit(
            @Param("from") LocalDate from,
            @Param("to") LocalDate to
    );

    /** «Подразделение → плановые часы». */
    interface UnitPlannedRow {

        Long getUnitId();

        String getUnitName();

        BigDecimal getTotalLaborHours();
    }

    /** «Основа плана → дата его окончания». */
    interface PlanEndDateView {

        Long getOrderId();

        java.time.LocalDate getEndDate();
    }

    /** Незакрытая строка плана: «заказ + экземпляр + его текущая работа». */
    interface OpenPlanRowView {

        Long getOrderId();

        Integer getInstanceIndex();

        Integer getSeq();

        String getOperationName();

        /** Подразделение строки плана; пустое — у строки без адреса. */
        String getUnitName();

        /** Подразделение самой операции — запасной адрес, если строка его не задала. */
        String getOperationUnitName();
    }

    /** «Заказ покупателя + операция → дата окончания их плана». */
    interface PlanOperationEndDateView {

        Long getOrderId();

        Long getOperationId();

        java.time.LocalDate getEndDate();
    }

    /*
     * Строки плана списком заказов — ССУЩНОСТЯМИ, а не проекцией.
     *
     * Нужны тем, кто проверяет очередь операции: правило
     * «дошла ли операция до своего шага» живёт в одном месте
     * ({@code WorkshopDistributionService#blockerLabelsOf}) и работает
     * с сущностью строки, а не с её проекцией. Держать второй вариант
     * того же правила для проекции значило бы разъехаться двум экранам
     * во мнении, можно ли проводить работу.
     *
     * Fetch обязателен: проверка читает техпроцесс, основание и
     * операцию строки, а open-in-view выключен. Номер основания
     * ({@code getNumber()}) — часть ключа экземпляра, поэтому связь
     * основания зафетчена целиком, а не по идентификатору.
     *
     * Запрос один на ветвь основания (V56): `in` с пустой коллекцией
     * Hibernate отвергает, а пустая ветвь — обычное дело.
     */
    @EntityGraph(attributePaths = {
            "operation",
            "techProcess",
            "customerOrder",
            "productionOrder"
    })
    @Query("""
            select row
            from OrderScheduleRow row
            where row.productionOrder.id in :productionOrderIds
            """)
    List<OrderScheduleRow> findRouteRowEntitiesOfProductionOrders(
            @Param("productionOrderIds") Collection<Long> productionOrderIds
    );

    /** Строки плана списка заказов покупателя — сущностями (см. выше). */
    @EntityGraph(attributePaths = {
            "operation",
            "techProcess",
            "customerOrder",
            "productionOrder"
    })
    @Query("""
            select row
            from OrderScheduleRow row
            where row.customerOrder.id in :orderIds
            """)
    List<OrderScheduleRow> findRouteRowEntitiesOfOrders(
            @Param("orderIds") Collection<Long> orderIds
    );

    /*
     * Первая непроведённая строка операции заказа на производство —
     * тот экземпляр, который склад закрывает очередной внесённой ячейкой.
     *
     * Порядок по номеру экземпляра важен: ячейки вносятся последовательно,
     * и проведение всегда идёт по ближайшему незакрытому, иначе строки
     * проводились бы вразнобой и «следующая операция» разблокировалась бы
     * не для того изделия.
     *
     * Строк может не оказаться вовсе (заказ взят в работу до V56 либо
     * техпроцесс пуст) — вызывающий код считает это нормой и ничего не
     * проводит.
     */
    @Query("""
            select row
            from OrderScheduleRow row
            where row.productionOrder.id = :productionOrderId
              and row.operation.id = :operationId
              and row.completedAt is null
            order by row.instanceIndex asc, row.id asc
            """)
    List<OrderScheduleRow> findOpenRowsOfProductionOrder(
            @Param("productionOrderId") Long productionOrderId,
            @Param("operationId") Long operationId
    );

    /*
     * Пересборка плана заказа на производство: старый расчёт снимается
     * целиком, иначе уникальный индекс uk_osr_prod_order_instance_operation
     * отклонил бы вставку второй строки той же операции того же изделия.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            delete from OrderScheduleRow row
            where row.productionOrder.id = :productionOrderId
              and row.status = :status
            """)
    int deleteByProductionOrderIdAndStatus(
            @Param("productionOrderId") Long productionOrderId,
            @Param("status") ScheduleRowStatus status
    );

    /*
     * Снятие плана с отменённого заказа на производство.
     *
     * Проведённые строки остаются: completed_at — единственный факт,
     * что экземпляр операции действительно закрыт, и потерять его при
     * отмене заказа значит лишить цех истории выполненной работы.
     * Непроведённые строки, наоборот, обязаны уйти — иначе снятый заказ
     * держал бы занятое время этапа.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            delete from OrderScheduleRow row
            where row.productionOrder.id = :productionOrderId
              and row.completedAt is null
            """)
    int deleteUncompletedByProductionOrderId(
            @Param("productionOrderId") Long productionOrderId
    );

    /**
     * Сколько экземпляров заложено планом в операцию позиции заказа
     * покупателя — потолок состава для серийного заказ-комплектующего.
     *
     * Отличие от {@link #countRowsOfProductionOrderAndOperation}: у
     * строк, спланированных планировщиком заказа покупателя,
     * {@code productionOrder} пуст (основание строки — заказ
     * покупателя, V43), и подсчёт по заказу-комплектующему даёт ноль.
     * Ноль вызывающий код читает как «размер планом не задан», поэтому
     * потолок на серийных ЗНП не применялся вовсе и склад вносил в
     * заказ вторую ячейку при заказанной одной.
     */
    @Query("""
            select count(row.id)
            from OrderScheduleRow row
            where row.customerOrder.id = :customerOrderId
              and row.itemPosition = :itemPosition
              and row.operation.id = :operationId
            """)
    long countRowsOfCustomerOrderItemAndOperation(
            @Param("customerOrderId") Long customerOrderId,
            @Param("itemPosition") Integer itemPosition,
            @Param("operationId") Long operationId
    );

    /**
     * Все строки графика, спланированные по заказу покупателя.
     *
     * Нужен предпросмотр удаления заказа в разделе «Очистка данных»:
     * ключ графика стоит с ON DELETE CASCADE (V43), и строки уйдут
     * вместе с заказом в любом случае — цифра показывает администратору
     * размер этой потери, а не предлагает выбор.
     */
    @Query("""
            select count(row)
            from OrderScheduleRow row
            where row.customerOrder.id = :customerOrderId
            """)
    long countByCustomerOrderId(
            @Param("customerOrderId") Long customerOrderId
    );

    /**
     * Удаляет все строки графика заказа покупателя.
     *
     * Нужен жёсткому удалению заказа вместе с входящими ЗНП: ключ
     * {@code instance_serial_id} стоит с RESTRICT (V104), поэтому
     * строки графика снимаются до удаления серийных номеров.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            delete from OrderScheduleRow row
            where row.customerOrder.id = :customerOrderId
            """)
    int deleteAllByCustomerOrderId(
            @Param("customerOrderId") Long customerOrderId
    );

    /**
     * Проведённые строки одного экземпляра позиции заказа покупателя.
     *
     * Нужен браковке ячейки: экземпляр, для которого склад внёс
     * ячейку, обязан вернуть свои проведённые работы обратно в план —
     * иначе цех видел бы «Комплектование ЯПР20» закрытым для изделия,
     * состав которого снова неполон, и следующая по маршруту работа
     * осталась бы разблокированной.
     *
     * Ключ — тройка «заказ покупателя + позиция + номер экземпляра»,
     * тот же, что связывает строку плана с выпускаемым изделием
     * (см. {@code WorkshopDistributionSerialService#resolve}).
     *
     * Непроведённые строки в выдачу не входят: снимать факт с
     * незакрытой работы нечего, а её возвращение в «Мои операции»
     * ничего бы не изменило.
     */
    @EntityGraph(attributePaths = {
            "operation",
            "operation.operationName",
            "operation.operationType",
            "customerOrder"
    })
    @Query("""
            select row
            from OrderScheduleRow row
            where row.customerOrder.id = :customerOrderId
              and row.itemPosition = :itemPosition
              and row.instanceIndex = :instanceIndex
              and row.completedAt is not null
            order by row.seq asc, row.id asc
            """)
    List<OrderScheduleRow> findCompletedRowsOfInstance(
            @Param("customerOrderId") Long customerOrderId,
            @Param("itemPosition") Integer itemPosition,
            @Param("instanceIndex") Integer instanceIndex
    );

    /**
     * Все строки одного экземпляра позиции, закреплённые за указанными
     * подразделениями.
     *
     * Нужен разделу «Возврат на доработку»: строка контроля принадлежит
     * бюро, а не цеху, поэтому карточку изделия цех собирает по своему
     * подразделению — только те операции маршрута, которые выполняет сам.
     *
     * В отличие от {@link #findCompletedRowsOfInstance} сюда попадают и
     * незакрытые строки: переделку надо видеть на фоне всего маршрута
     * цеха, а не только его закрытой части.
     */
    @EntityGraph(attributePaths = {
            "operation",
            "operation.operationName",
            "operation.operationType",
            "organizationUnit",
            "customerOrder"
    })
    @Query("""
            select row
            from OrderScheduleRow row
            where row.customerOrder.id = :customerOrderId
              and row.itemPosition = :itemPosition
              and row.instanceIndex = :instanceIndex
              and row.organizationUnit.id in :unitIds
            order by row.seq asc, row.id asc
            """)
    List<OrderScheduleRow> findRowsOfInstanceInUnits(
            @Param("customerOrderId") Long customerOrderId,
            @Param("itemPosition") Integer itemPosition,
            @Param("instanceIndex") Integer instanceIndex,
            @Param("unitIds") java.util.Collection<Long> unitIds
    );

    /**
     * ВСЕ строки одного экземпляра позиции — весь маршрут изделия.
     *
     * Отличается от {@link #findCompletedRowsOfInstance} отсутствием
     * фильтра по completedAt, а от {@link #findRowsOfInstanceInUnits}
     * отсутствием фильтра по подразделению.
     *
     * Нужен рождению системы (SystemBirthService, V104): после
     * привязки прибора на систему переводят ВСЕ непроведённые строки
     * экземпляра, независимо от того, чьё это подразделение —
     * испытания и СГП принадлежат другим службам, и фильтр по
     * цеху оборвал бы маршрут на середине.
     */
    @EntityGraph(attributePaths = {
            "operation",
            "operation.operationName",
            "operation.operationType",
            "customerOrder"
    })
    @Query("""
            select row
            from OrderScheduleRow row
            where row.customerOrder.id = :customerOrderId
              and row.itemPosition = :itemPosition
              and row.instanceIndex = :instanceIndex
            order by row.seq asc, row.id asc
            """)
    List<OrderScheduleRow> findAllRowsOfInstance(
            @Param("customerOrderId") Long customerOrderId,
            @Param("itemPosition") Integer itemPosition,
            @Param("instanceIndex") Integer instanceIndex
    );

    /**
     * Строки того же экземпляра группового ЗНП — см.
     * {@link #findAllRowsOfInstance}.
     */
    @EntityGraph(attributePaths = {
            "operation",
            "operation.operationName",
            "operation.operationType",
            "productionOrder"
    })
    @Query("""
            select row
            from OrderScheduleRow row
            where row.productionOrder.id = :productionOrderId
              and row.itemPosition = :itemPosition
              and row.instanceIndex = :instanceIndex
            order by row.seq asc, row.id asc
            """)
    List<OrderScheduleRow> findAllRowsOfProductionOrderInstance(
            @Param("productionOrderId") Long productionOrderId,
            @Param("itemPosition") Integer itemPosition,
            @Param("instanceIndex") Integer instanceIndex
    );

    /**
     * Строки того же экземпляра группового ЗНП — см.
     * {@link #findRowsOfInstanceInUnits}.
     */
    @EntityGraph(attributePaths = {
            "operation",
            "operation.operationName",
            "operation.operationType",
            "organizationUnit",
            "productionOrder"
    })
    @Query("""
            select row
            from OrderScheduleRow row
            where row.productionOrder.id = :productionOrderId
              and row.itemPosition = :itemPosition
              and row.instanceIndex = :instanceIndex
              and row.organizationUnit.id in :unitIds
            order by row.seq asc, row.id asc
            """)
    List<OrderScheduleRow> findRowsOfProductionOrderInstanceInUnits(
            @Param("productionOrderId") Long productionOrderId,
            @Param("itemPosition") Integer itemPosition,
            @Param("instanceIndex") Integer instanceIndex,
            @Param("unitIds") java.util.Collection<Long> unitIds
    );

    /*
     * Полный маршрут одного экземпляра — все его строки, без фильтра
     * по подразделениям.
     *
     * Нужен разделу «Возврат на доработку»: карточку получает не тот
     * цех, у которого вообще есть открытый сигнал БТК, а тот, чей
     * участок маршрута идёт последним перед точкой возврата. Вынести
     * этот участок можно, только увидев маршрут целиком: фильтр по
     * подразделениям самого цеха скрыл бы соседние блоки, и граница
     * участка оказалась бы неверной.
     */
    @EntityGraph(attributePaths = {
            "operation",
            "operation.operationName",
            "operation.operationType",
            "organizationUnit",
            "customerOrder"
    })
    @Query("""
            select row
            from OrderScheduleRow row
            where row.customerOrder.id = :customerOrderId
              and row.itemPosition = :itemPosition
              and row.instanceIndex = :instanceIndex
            order by row.seq asc, row.id asc
            """)
    List<OrderScheduleRow> findFullRouteOfInstance(
            @Param("customerOrderId") Long customerOrderId,
            @Param("itemPosition") Integer itemPosition,
            @Param("instanceIndex") Integer instanceIndex
    );

    /**
     * Полный маршрут экземпляра группового ЗНП — см.
     * {@link #findFullRouteOfInstance}.
     */
    @EntityGraph(attributePaths = {
            "operation",
            "operation.operationName",
            "operation.operationType",
            "organizationUnit",
            "productionOrder"
    })
    @Query("""
            select row
            from OrderScheduleRow row
            where row.productionOrder.id = :productionOrderId
              and row.itemPosition = :itemPosition
              and row.instanceIndex = :instanceIndex
            order by row.seq asc, row.id asc
            """)
    List<OrderScheduleRow> findFullRouteOfProductionOrderInstance(
            @Param("productionOrderId") Long productionOrderId,
            @Param("itemPosition") Integer itemPosition,
            @Param("instanceIndex") Integer instanceIndex
    );

    /**
     * Проведённые строки одного экземпляра группового ЗНП.
     *
     * Нужен возврату с контроля БТК: у группового заказа основание
     * строки — сам заказ (V56), заказа покупателя у него нет, и
     * запрос по {@code customerOrder} вернулся бы пустым для целого
     * вида заказов.
     *
     * Ключ экземпляра тот же по составу, что у выпуска, только
     * основание другое: «заказ на производство + позиция + номер
     * экземпляра».
     */
    @EntityGraph(attributePaths = {
            "operation",
            "operation.operationName",
            "operation.operationType",
            "productionOrder"
    })
    @Query("""
            select row
            from OrderScheduleRow row
            where row.productionOrder.id = :productionOrderId
              and row.itemPosition = :itemPosition
              and row.instanceIndex = :instanceIndex
              and row.completedAt is not null
            order by row.seq asc, row.id asc
            """)
    List<OrderScheduleRow> findCompletedRowsOfProductionOrderInstance(
            @Param("productionOrderId") Long productionOrderId,
            @Param("itemPosition") Integer itemPosition,
            @Param("instanceIndex") Integer instanceIndex
    );

    /*
     * Непроведённые строки операции того же экземпляра.
     *
     * Нужен переносу даты преемника на факт передачи: цех закрыл
     * передаточную операцию сегодня, а работа приёмщика (контроль БТК,
     * приёмка складом) стоит в плане позже — на неё приёмщик смотрит
     * только со своей даты и до неё работу не видит. Выборка обязана
     * держать тот же ключ экземпляра, что и снятие факта возврата,
     * иначе перенос задел бы чужое изделие той же операции.
     *
     * Проведённые строки отсекаются: у закрытой работы дата плана —
     * уже история, и двигать её нельзя, факт привязан к ней.
     *
     * Техпроцесс в условии обязателен: одна операция входит в несколько
     * маршрутов, а заказ.plan строки обязан принадлежать маршруту,
     * по которому её планировали.
     */
    @EntityGraph(attributePaths = {
            "operation",
            "operation.operationName",
            "operation.operationType",
            "organizationUnit",
            "productionOrder"
    })
    @Query("""
            select row
            from OrderScheduleRow row
            where row.productionOrder.id = :productionOrderId
              and row.itemPosition = :itemPosition
              and row.instanceIndex = :instanceIndex
              and row.techProcess.id = :techProcessId
              and row.operation.id = :operationId
              and row.completedAt is null
            order by row.plannedDate asc, row.id asc
            """)
    List<OrderScheduleRow> findOpenRowsOfProductionOrderInstanceOperation(
            @Param("productionOrderId") Long productionOrderId,
            @Param("itemPosition") Integer itemPosition,
            @Param("instanceIndex") Integer instanceIndex,
            @Param("techProcessId") Long techProcessId,
            @Param("operationId") Long operationId
    );

    /*
     * То же для экземпляра позиции заказа покупателя — пара к строкам
     * группового ЗНП. Ветви раздельны, потому что у плана выпуска
     * основание строки — заказ покупателя, а у группового ЗНП его нет
     * вовсе (V56): единый запрос с OR отбросил бы одну из половин.
     */
    @EntityGraph(attributePaths = {
            "operation",
            "operation.operationName",
            "operation.operationType",
            "organizationUnit",
            "customerOrder"
    })
    @Query("""
            select row
            from OrderScheduleRow row
            where row.customerOrder.id = :customerOrderId
              and row.itemPosition = :itemPosition
              and row.instanceIndex = :instanceIndex
              and row.techProcess.id = :techProcessId
              and row.operation.id = :operationId
              and row.completedAt is null
            order by row.plannedDate asc, row.id asc
            """)
    List<OrderScheduleRow> findOpenRowsOfCustomerOrderInstanceOperation(
            @Param("customerOrderId") Long customerOrderId,
            @Param("itemPosition") Integer itemPosition,
            @Param("instanceIndex") Integer instanceIndex,
            @Param("techProcessId") Long techProcessId,
            @Param("operationId") Long operationId
    );

    /**
     * Нераспределённые операции подразделения мастера — по датам.
     *
     * Фильтр по work_place/executor пустым: мастер видит только то,
     * что ещё не разложено по рабочим местам.
     */
    @Query("""
            select row
            from OrderScheduleRow row
            where row.status = :status
              and (exists (select 1 from CustomerOrder co
                           where co.id = row.customerOrder.id
                             and co.active = true)
                or exists (select 1 from ProductionOrder po
                           where po.id = row.productionOrder.id
                             and po.active = true))
              and row.organizationUnit.id = :unitId
              and row.workPlace is null
              and row.executor is null
              and row.plannedDate between :from and :to
            order by row.plannedDate asc, row.itemPosition asc,
                     row.instanceIndex asc, row.seq asc
            """)
    List<OrderScheduleRow> findUnassignedForUnit(
            @Param("status") ScheduleRowStatus status,
            @Param("unitId") Long unitId,
            @Param("from") LocalDate from,
            @Param("to") LocalDate to
    );

    /**
     * Все распределённые и нераспределённые операции подразделения
     * за период — для полной картины загрузки цеха у мастера.
     */
    @Query("""
            select row
            from OrderScheduleRow row
            where row.status = :status
              and (exists (select 1 from CustomerOrder co
                           where co.id = row.customerOrder.id
                             and co.active = true)
                or exists (select 1 from ProductionOrder po
                           where po.id = row.productionOrder.id
                             and po.active = true))
              and row.organizationUnit.id = :unitId
              and row.plannedDate between :from and :to
            order by row.plannedDate asc, row.itemPosition asc,
                     row.instanceIndex asc, row.seq asc
            """)
    List<OrderScheduleRow> findAllForUnit(
            @Param("status") ScheduleRowStatus status,
            @Param("unitId") Long unitId,
            @Param("from") LocalDate from,
            @Param("to") LocalDate to
    );

    @Query("""
            select count(row.id)
            from OrderScheduleRow row
            where row.status = :status
              and (exists (select 1 from CustomerOrder co
                           where co.id = row.customerOrder.id
                             and co.active = true)
                or exists (select 1 from ProductionOrder po
                           where po.id = row.productionOrder.id
                             and po.active = true))
              and row.organizationUnit.id = :unitId
              and row.workPlace is null
              and row.executor is null
            """)
    long countUnassignedForUnit(
            @Param("status") ScheduleRowStatus status,
            @Param("unitId") Long unitId
    );

    /*
     * ============================================================
     * Распределение работ силами подразделения (меню руководителя)
     * ============================================================
     *
     * Планировщик считает даты, но людей не выбирает: колонки
     * executor_id и work_place_id остаются пустыми до решения
     * руководителя. Запросы ниже — его сторона той же схемы V43.
     *
     * Единица распределения — пара «операция + дата плана»: позиция
     * на десять изделий даёт десять строк одной операции в один день,
     * и раскладывать их по людям мастер должен одним решением.
     *
     * ГРУППОВЫЕ ЗНП ИЗ ЭТИХ ЗАПРОСОВ ИСКЛЮЧЕНЫ. У группового заказа
     * заказа покупателя нет, изделие ему задают количеством, а
     * серийники появляются только когда склад вносит в заказ ячейки
     * (матрица комплектования, V20). В общем списке такие строки
     * печатали бы «серийный номер не выпущен» и теряли номера заказов,
     * поэтому у групповых ЗНП свой разрез — «Групповые ЗНП»
     * (см. GroupZnpDistributionRepository), куда ведёт переключатель
     * над таблицей. Отбор держится одного признака — вид основания не
     * KITTING (см. ZnpKind#isGroupKind), — чтобы новый групповой вид
     * ушёл из общего списка сам.
     *
     * Форма — условие внутри EXISTS по основанию, а не навигация
     * row.productionOrder.znpKind: навигация внутри OR порождает join и
     * отбросила бы строки плана, у которых заказа на производство нет.
     * Плановая ветвь (основание — заказ покупателя) условием не
     * задевается: она закрывается первой ветвью пары EXISTS, куда
     * групповые заказы физически попасть не могут.
     *
     * В «Моих операциях» и в расчёте загрузки фильтр не ставится:
     * работа группового заказа от того, что у неё свой экран
     * распределения, чужой не становится — исполнитель обязан видеть
     * свою работу там же, где и всю остальную.
     */

    @EntityGraph(attributePaths = {
            "operation",
            "operation.operationName",
            "operation.operationType",
            "customerOrder",
            "productionOrder",
            "techProcess"
    })
    @Query("""
            select row
            from OrderScheduleRow row
            where row.status = :status
              and (exists (select 1 from CustomerOrder co
                           where co.id = row.customerOrder.id
                             and co.active = true)
                or exists (select 1 from ProductionOrder po
                           where po.id = row.productionOrder.id
                             and po.active = true
                             and po.znpKind
                                     = ru.company.production.entity.ZnpKind.KITTING))
              and row.organizationUnit.id = :unitId
              and row.executor is null
              and row.completedAt is null
              and row.operation.operationType.code
                      not in :excludedTypeCodes
              and row.operation.executorRole.code
                      not in :supervisorRoleCodes
              and row.plannedDate between :from and :to
            order by row.plannedDate asc,
                     row.operation.operationName.name asc,
                     row.itemPosition asc, row.instanceIndex asc
            """)
    List<OrderScheduleRow> findAssignableForUnit(
            @Param("status") ScheduleRowStatus status,
            @Param("unitId") Long unitId,
            @Param("excludedTypeCodes") java.util.Collection<String> excludedTypeCodes,
            @Param("supervisorRoleCodes") java.util.Collection<String> supervisorRoleCodes,
            @Param("from") LocalDate from,
            @Param("to") LocalDate to
    );

    /*
     * Очередь распределения по списку подразделений.
     *
     * Нужна руководителю службы качества: в его карточке учётной
     * записи подразделение не указано (он отвечает сразу за БТК и БВК),
     * и запрос одного подразделения не вернул бы ему ничего — раздел
     * выглядел бы сломанным. Границу задаёт
     * WorkshopStaffService#unitScope.
     */
    @EntityGraph(attributePaths = {
            "operation",
            "operation.operationName",
            "operation.operationType",
            "customerOrder",
            "productionOrder",
            "techProcess"
    })
    @Query("""
            select row
            from OrderScheduleRow row
            where row.status = :status
              and (exists (select 1 from CustomerOrder co
                           where co.id = row.customerOrder.id
                             and co.active = true)
                or exists (select 1 from ProductionOrder po
                           where po.id = row.productionOrder.id
                             and po.active = true
                             and po.znpKind
                                     = ru.company.production.entity.ZnpKind.KITTING))
              and row.organizationUnit.id in :unitIds
              and row.executor is null
              and row.completedAt is null
              and row.operation.operationType.code
                      not in :excludedTypeCodes
              and row.operation.executorRole.code
                      not in :supervisorRoleCodes
              and row.plannedDate between :from and :to
            order by row.plannedDate asc,
                     row.operation.operationName.name asc,
                     row.itemPosition asc, row.instanceIndex asc
            """)
    List<OrderScheduleRow> findAssignableForUnitIds(
            @Param("status") ScheduleRowStatus status,
            @Param("unitIds") java.util.Collection<Long> unitIds,
            @Param("excludedTypeCodes") java.util.Collection<String> excludedTypeCodes,
            @Param("supervisorRoleCodes") java.util.Collection<String> supervisorRoleCodes,
            @Param("from") LocalDate from,
            @Param("to") LocalDate to
    );

    /*
     * Операции получения комплектации подразделения: они же личные
     * работы руководителя. В очередь распределения не попадают —
     * такую операцию нельзя переложить на исполнителя.
     *
     * Личной считается и операция, чья роль исполнителя в справочнике —
     * руководящая («Начальник цеха/отдела», «Руководитель службы»): она
     * по смыслу действие руководителя, а не работа участка, и
     * распределять её некому. Признак читается через EXISTS по роли, а
     * не через две отдельные выборки, чтобы один экран не показал одну
     * работу дважды.
     */
    @EntityGraph(attributePaths = {
            "operation",
            "operation.operationName",
            "operation.operationType",
            "customerOrder",
            "productionOrder",
            "techProcess"
    })
    @Query("""
            select row
            from OrderScheduleRow row
            where row.status = :status
              and (exists (select 1 from CustomerOrder co
                           where co.id = row.customerOrder.id
                             and co.active = true)
                or exists (select 1 from ProductionOrder po
                           where po.id = row.productionOrder.id
                             and po.active = true))
              and row.organizationUnit.id = :unitId
              and (row.operation.operationType.code in :typeCodes
                   or row.operation.executorRole.code in :supervisorRoleCodes)
              and row.plannedDate between :from and :to
            order by row.plannedDate asc, row.itemPosition asc,
                     row.instanceIndex asc
            """)
    List<OrderScheduleRow> findKitReceiptForUnit(
            @Param("status") ScheduleRowStatus status,
            @Param("unitId") Long unitId,
            @Param("typeCodes") java.util.Collection<String> typeCodes,
            @Param("supervisorRoleCodes") java.util.Collection<String> supervisorRoleCodes,
            @Param("from") LocalDate from,
            @Param("to") LocalDate to
    );

    /*
     * Строки одной группы распределения — те, что меняют исполнителя
     * разом. Назначение и снятие идут через сущности, а не через
     * bulk-update: у строки есть created_at/updated_at, и обход
     * @PreUpdate оставил бы в истории след, не отвечающий на вопрос
     * «кто и когда закрепил работу».
     */
    @EntityGraph(attributePaths = {
            "operation",
            "operation.operationName",
            "customerOrder",
            "productionOrder"
    })
    @Query("""
            select row
            from OrderScheduleRow row
            where row.status = :status
              and (exists (select 1 from CustomerOrder co
                           where co.id = row.customerOrder.id
                             and co.active = true)
                or exists (select 1 from ProductionOrder po
                           where po.id = row.productionOrder.id
                             and po.active = true))
              and row.organizationUnit.id = :unitId
              and row.operation.id = :operationId
              and row.plannedDate = :plannedDate
            order by row.itemPosition asc, row.instanceIndex asc
            """)
    List<OrderScheduleRow> findGroupRows(
            @Param("status") ScheduleRowStatus status,
            @Param("unitId") Long unitId,
            @Param("operationId") Long operationId,
            @Param("plannedDate") LocalDate plannedDate
    );

    /*
     * Строки группы по списку подразделений — та же граница службы.
     */
    @EntityGraph(attributePaths = {
            "operation",
            "operation.operationName",
            "customerOrder",
            "productionOrder"
    })
    @Query("""
            select row
            from OrderScheduleRow row
            where row.status = :status
              and (exists (select 1 from CustomerOrder co
                           where co.id = row.customerOrder.id
                             and co.active = true)
                or exists (select 1 from ProductionOrder po
                           where po.id = row.productionOrder.id
                             and po.active = true
                             and po.znpKind
                                     = ru.company.production.entity.ZnpKind.KITTING))
              and row.organizationUnit.id in :unitIds
              and row.operation.id = :operationId
              and row.plannedDate = :plannedDate
            order by row.itemPosition asc, row.instanceIndex asc
            """)
    List<OrderScheduleRow> findGroupRowsForUnitIds(
            @Param("status") ScheduleRowStatus status,
            @Param("unitIds") java.util.Collection<Long> unitIds,
            @Param("operationId") Long operationId,
            @Param("plannedDate") LocalDate plannedDate
    );

    /*
     * Строки одной операции одного изделия — карточка операции внутри
     * раскрытой строки-изделия.
     *
     * От {@link #findGroupRows} запрос отличается позицией: мастер
     * назначает работу над конкретным датчиком, а не над всей операцией
     * дня. Позиция обязательна и в очередь, и при снятии — иначе
     * назначением одного изделия мастер перезаписал бы исполнителей
     * соседних.
     */
    @EntityGraph(attributePaths = {
            "operation",
            "operation.operationName",
            "customerOrder",
            "productionOrder"
    })
    @Query("""
            select row
            from OrderScheduleRow row
            where row.status = :status
              and (exists (select 1 from CustomerOrder co
                           where co.id = row.customerOrder.id
                             and co.active = true)
                or exists (select 1 from ProductionOrder po
                           where po.id = row.productionOrder.id
                             and po.active = true))
              and row.organizationUnit.id = :unitId
              and row.operation.id = :operationId
              and row.plannedDate = :plannedDate
              and row.customerOrder.id = :orderId
              and row.itemPosition = :itemPosition
            order by row.instanceIndex asc
            """)
    List<OrderScheduleRow> findProductOperationRows(
            @Param("status") ScheduleRowStatus status,
            @Param("unitId") Long unitId,
            @Param("operationId") Long operationId,
            @Param("plannedDate") LocalDate plannedDate,
            @Param("orderId") Long orderId,
            @Param("itemPosition") Integer itemPosition
    );

    /*
     * Строки операции изделия по списку подразделений — та же
     * граница службы.
     */
    @EntityGraph(attributePaths = {
            "operation",
            "operation.operationName",
            "customerOrder",
            "productionOrder"
    })
    @Query("""
            select row
            from OrderScheduleRow row
            where row.status = :status
              and (exists (select 1 from CustomerOrder co
                           where co.id = row.customerOrder.id
                             and co.active = true)
                or exists (select 1 from ProductionOrder po
                           where po.id = row.productionOrder.id
                             and po.active = true))
              and row.organizationUnit.id in :unitIds
              and row.operation.id = :operationId
              and row.plannedDate = :plannedDate
              and row.customerOrder.id = :orderId
              and row.itemPosition = :itemPosition
            order by row.instanceIndex asc
            """)
    List<OrderScheduleRow> findProductOperationRowsForUnitIds(
            @Param("status") ScheduleRowStatus status,
            @Param("unitIds") java.util.Collection<Long> unitIds,
            @Param("operationId") Long operationId,
            @Param("plannedDate") LocalDate plannedDate,
            @Param("orderId") Long orderId,
            @Param("itemPosition") Integer itemPosition
    );

    /*
     * То же для строк, основанием которых служит заказ на производство
     * (V56).
     *
     * Позиция здесь не участвует: у заказа на производство позиций нет,
     * и она у всех его строк нулевая. Изделием для этой ветви выступает
     * сам заказ — заказанные пять ячеек одного наименования, поэтому
     * карточка операции в распределении одна на заказ, а экземпляры
     * (instanceIndex) живут внутри неё.
     */
    @EntityGraph(attributePaths = {
            "operation",
            "operation.operationName",
            "customerOrder",
            "productionOrder"
    })
    @Query("""
            select row
            from OrderScheduleRow row
            where row.status = :status
              and (exists (select 1 from CustomerOrder co
                           where co.id = row.customerOrder.id
                             and co.active = true)
                or exists (select 1 from ProductionOrder po
                           where po.id = row.productionOrder.id
                             and po.active = true))
              and row.organizationUnit.id in :unitIds
              and row.operation.id = :operationId
              and row.plannedDate = :plannedDate
              and row.productionOrder.id = :productionOrderId
            order by row.instanceIndex asc
            """)
    List<OrderScheduleRow> findProductOperationRowsOfProductionOrders(
            @Param("status") ScheduleRowStatus status,
            @Param("unitIds") java.util.Collection<Long> unitIds,
            @Param("operationId") Long operationId,
            @Param("plannedDate") LocalDate plannedDate,
            @Param("productionOrderId") Long productionOrderId
    );

    /*
     * Работы, закреплённые за сотрудником — меню «Мои операции».
     *
     * Статус не фильтруется: исполнителю нужны и плановые строки, и
     * уже взятые в работу, иначе начало смены исчезает из вида, а
     * именно по нему человек и идёт в цех.
     *
     * Групповые ЗНП здесь отсечены тем же признаком, что и в очереди
     * распределения: у них другой разрез показа (номер ячейки вместо
     * серийного номера выпуска), и в этой таблице они показаны быть не
     * могут. Для них есть второй список — {@link #findGroupForExecutor},
     * который рисует та же страница под переключателем режима. Работа от
     * этого не теряется: она видна целиком, только в своей половине.
     */
    @EntityGraph(attributePaths = {
            "operation",
            "operation.operationName",
            "operation.operationType",
            "customerOrder",
            "productionOrder",
            "techProcess",
            "workPlace"
    })
    @Query("""
            select row
            from OrderScheduleRow row
            where row.executor.id = :executorId
              and (exists (select 1 from CustomerOrder co
                           where co.id = row.customerOrder.id
                             and co.active = true)
                or exists (select 1 from ProductionOrder po
                           where po.id = row.productionOrder.id
                             and po.active = true
                             and po.znpKind
                                     = ru.company.production.entity.ZnpKind.KITTING))
              and row.plannedDate between :from and :to
            order by row.plannedDate asc, row.itemPosition asc,
                     row.instanceIndex asc, row.seq asc
            """)
    List<OrderScheduleRow> findForExecutor(
            @Param("executorId") Long executorId,
            @Param("from") LocalDate from,
            @Param("to") LocalDate to
    );

    /*
     * Работы групповых ЗНП, закреплённые за сотрудником — вторая
     * половина того же меню «Мои операции».
     *
     * Отличие от {@link #findForExecutor} ровно одно: вид основания —
     * групповой. Всё остальное (горизонт, порядок, отсутствие фильтра по
     * статусу) совпадает намеренно: переключатель обязан показывать ту же
     * работу в том же порядке, иначе две половины списка читались бы как
     * два разных раздела, а не как один.
     */
    @EntityGraph(attributePaths = {
            "operation",
            "operation.operationName",
            "operation.operationType",
            "customerOrder",
            "productionOrder",
            "techProcess",
            "workPlace"
    })
    @Query("""
            select row
            from OrderScheduleRow row
            where row.executor.id = :executorId
              and exists (select 1 from ProductionOrder po
                          where po.id = row.productionOrder.id
                            and po.active = true
                            and po.znpKind in :groupKinds)
              and row.plannedDate between :from and :to
            order by row.plannedDate asc, row.itemPosition asc,
                     row.instanceIndex asc, row.seq asc
            """)
    List<OrderScheduleRow> findGroupForExecutor(
            @Param("executorId") Long executorId,
            @Param("groupKinds") java.util.Collection<ZnpKind> groupKinds,
            @Param("from") LocalDate from,
            @Param("to") LocalDate to
    );

    /*
     * Строки личных операций руководителя (получение комплектации его
     * подразделения и операции с руководящей ролью исполнителя) —
     * вторая половина того же меню «Мои операции».
     *
     * Отбор совпадает с findKitReceiptForUnit: очередь распределения и
     * личный список обязаны расходиться ровно на этот набор, иначе
     * работа либо пропала бы, либо показалась бы дважды.
     *
     * Вид основания отсекается так же, как в findForExecutor: в обычной
     * половине остаются строки заказа покупателя и выпуска (KITTING), а
     * получение подсборок группового ЗНП уходит в групповую половину —
     * у той работы есть номер ячейки, и в обычном списке он затерялся
     * бы без подписи.
     */
    @EntityGraph(attributePaths = {
            "operation",
            "operation.operationName",
            "operation.operationType",
            "customerOrder",
            "productionOrder",
            "techProcess"
    })
    @Query("""
            select row
            from OrderScheduleRow row
            where row.status = :status
              and (exists (select 1 from CustomerOrder co
                           where co.id = row.customerOrder.id
                             and co.active = true)
                or exists (select 1 from ProductionOrder po
                           where po.id = row.productionOrder.id
                             and po.active = true
                             and po.znpKind
                                     = ru.company.production.entity.ZnpKind.KITTING))
              and row.organizationUnit.id in :unitIds
              and (row.operation.operationType.code in :typeCodes
                   or row.operation.executorRole.code in :supervisorRoleCodes)
              and row.plannedDate between :from and :to
            order by row.plannedDate asc, row.itemPosition asc,
                     row.instanceIndex asc
            """)
    List<OrderScheduleRow> findOwnKitReceipt(
            @Param("status") ScheduleRowStatus status,
            @Param("unitIds") java.util.Collection<Long> unitIds,
            @Param("typeCodes") java.util.Collection<String> typeCodes,
            @Param("supervisorRoleCodes") java.util.Collection<String> supervisorRoleCodes,
            @Param("from") LocalDate from,
            @Param("to") LocalDate to
    );

    /*
     * Личные работы руководителя по групповым ЗНП — та же природа
     * строки (тип операции либо руководящая роль исполнителя), но
     * основание группового вида.
     *
     * Основание у строки ровно одно (chk_osr_base_exactly_one), поэтому
     * здесь достаточно одного EXISTS по производственному заказу: заказ
     * покупателя групповому ЗНП не принадлежит, а значит пересечения с
     * {@link #findOwnKitReceipt} нет по построению.
     */
    @EntityGraph(attributePaths = {
            "operation",
            "operation.operationName",
            "operation.operationType",
            "customerOrder",
            "productionOrder",
            "techProcess"
    })
    @Query("""
            select row
            from OrderScheduleRow row
            where row.status = :status
              and exists (select 1 from ProductionOrder po
                          where po.id = row.productionOrder.id
                            and po.active = true
                            and po.znpKind in :groupKinds)
              and row.organizationUnit.id in :unitIds
              and (row.operation.operationType.code in :typeCodes
                   or row.operation.executorRole.code in :supervisorRoleCodes)
              and row.plannedDate between :from and :to
            order by row.plannedDate asc, row.itemPosition asc,
                     row.instanceIndex asc
            """)
    List<OrderScheduleRow> findOwnGroupKitReceipt(
            @Param("status") ScheduleRowStatus status,
            @Param("unitIds") java.util.Collection<Long> unitIds,
            @Param("typeCodes") java.util.Collection<String> typeCodes,
            @Param("supervisorRoleCodes") java.util.Collection<String> supervisorRoleCodes,
            @Param("groupKinds") java.util.Collection<ZnpKind> groupKinds,
            @Param("from") LocalDate from,
            @Param("to") LocalDate to
    );

    /*
     * Операции комплектования подразделения за период — основа
     * разделов «Комплектование ЗНП» и «Комплектование
     * полуфабрикатов».
     *
     * Подразделение здесь задаётся списком, а не одним идентификатором:
     * у склада их бывает несколько (например, склад комплектования
     * ведёт и собственное подразделение, и смежное), и раздел обязан
     * показать работу всего склада, а не одного из его подразделений.
     *
     * Тип операции берётся списком: к комплектованию относятся и
     * комплектовочная операция, и получение комплектации. Остальные
     * этапы маршрута складу не принадлежат, и показывать их в разделе
     * комплектования значило бы смешать разные работы.
     *
     * И назначенные, и неназначенные строки выводятся вместе:
     * кладовщику нужен весь объём комплектования склада, иначе
     * неотобранная работа исчезла бы из вида.
     *
     * Основание строки обязано быть запущено диспетчером: план
     * планировщик создаёт раньше, чем заказ берут в работу, и до этого
     * момента задания склада не существует. Поэтому отбор требует,
     * чтобы заказ покупателя или заказ на производство стоял не в
     * начальном состоянии — иначе планирование показывало бы складу
     * работу, которую диспетчер ещё не выдал. Завершённые и частично
     * исполненные заказы остаются: работа по ним ещё не закрыта, и
     * прятать её значило бы оставить кладовщика без хвостов.
     */
    @EntityGraph(attributePaths = {
            "operation",
            "operation.operationName",
            "operation.operationType",
            "customerOrder",
            "productionOrder",
            "techProcess",
            "workPlace"
    })
    @Query("""
            select row
            from OrderScheduleRow row
            where row.status = :status
              and (exists (select 1 from CustomerOrder co
                           where co.id = row.customerOrder.id
                             and co.active = true
                             and co.status not in (
                                 ru.company.production.entity.CustomerOrderStatus.NEW,
                                 ru.company.production.entity.CustomerOrderStatus.DELETED,
                                 ru.company.production.entity.CustomerOrderStatus.CANCELLED))
                or exists (select 1 from ProductionOrder po
                           where po.id = row.productionOrder.id
                             and po.active = true
                             and po.status not in (
                                 ru.company.production.entity.ProductionOrderStatus.NEW,
                                 ru.company.production.entity.ProductionOrderStatus.CANCELLED)))
              and row.organizationUnit.id in :unitIds
              and row.operation.operationType.code in :typeCodes
              and row.plannedDate between :from and :to
            order by row.plannedDate asc,
                     row.operation.operationName.name asc,
                     row.itemPosition asc, row.instanceIndex asc
            """)
    List<OrderScheduleRow> findKittingForUnits(
            @Param("status") ScheduleRowStatus status,
            @Param("unitIds") java.util.Collection<Long> unitIds,
            @Param("typeCodes") java.util.Collection<String> typeCodes,
            @Param("from") LocalDate from,
            @Param("to") LocalDate to
    );

    /**
     * Строки комплектования подразделения — счётчик в боковом меню.
     *
     * Граница отбора та же, что у {@link #findKittingForUnits}, и
     * отклоняться от неё нельзя: цифра меню обязана совпадать с тем,
     * что кладовщик увидит в разделе.
     */
    @Query("""
            select count(row.id)
            from OrderScheduleRow row
            where row.status = :status
              and (exists (select 1 from CustomerOrder co
                           where co.id = row.customerOrder.id
                             and co.active = true
                             and co.status not in (
                                 ru.company.production.entity.CustomerOrderStatus.NEW,
                                 ru.company.production.entity.CustomerOrderStatus.DELETED,
                                 ru.company.production.entity.CustomerOrderStatus.CANCELLED))
                or exists (select 1 from ProductionOrder po
                           where po.id = row.productionOrder.id
                             and po.active = true
                             and po.status not in (
                                 ru.company.production.entity.ProductionOrderStatus.NEW,
                                 ru.company.production.entity.ProductionOrderStatus.CANCELLED)))
              and row.organizationUnit.id in :unitIds
              and row.operation.operationType.code in :typeCodes
              and row.plannedDate between :from and :to
            """)
    long countKittingForUnits(
            @Param("status") ScheduleRowStatus status,
            @Param("unitIds") java.util.Collection<Long> unitIds,
            @Param("typeCodes") java.util.Collection<String> typeCodes,
            @Param("from") LocalDate from,
            @Param("to") LocalDate to
    );

    /*
     * Занятость сотрудников по дням — цифры загрузки в списке
     * кандидатов на операцию.
     *
     * Только CONFIRMED: черновик планировщика человеку работу ещё не
     * обещает, и показывать его занятым нельзя. Группировка по паре
     * «сотрудник + день» ровно та же, по какой планировщик считает
     * мощность этапа, — иначе мастер и расчёт видели бы разные цифры.
     *
     * Проведённая работа день ОСВОБОЖДАЕТ. План и факт — разные вещи:
     * сотрудник, сделавший работу раньше плановой даты, уже потратил на
     * неё время, и второй раз то же время занимать нельзя — иначе
     * мастер видел бы человека занятым в день, в котором тот свободен,
     * и не клад бы ему новую работу. Факт при этом живёт своей датой
     * (completed_at) и считается в разделе «Выполненные работы».
     */
    @Query("""
            select row.executor.id as executorId,
                   row.plannedDate as plannedDate,
                   sum(row.laborHours) as hours
            from OrderScheduleRow row
            where row.status = :status
              and (exists (select 1 from CustomerOrder co
                           where co.id = row.customerOrder.id
                             and co.active = true)
                or exists (select 1 from ProductionOrder po
                           where po.id = row.productionOrder.id
                             and po.active = true))
              and row.executor.id in :executorIds
              and row.completedAt is null
              and row.plannedDate between :from and :to
            group by row.executor.id, row.plannedDate
            """)
    List<ExecutorDayLoadView> findExecutorLoad(
            @Param("status") ScheduleRowStatus status,
            @Param("executorIds") java.util.Collection<Long> executorIds,
            @Param("from") LocalDate from,
            @Param("to") LocalDate to
    );

    /*
     * Уже распределённые строки подразделения — блок «Распределено»
     * того же раздела: снятие назначения нужно там же, где и
     * назначение, иначе мастер искал бы кнопку в другом месте.
     */
    @EntityGraph(attributePaths = {
            "operation",
            "operation.operationName",
            "operation.operationType",
            "customerOrder",
            "productionOrder",
            "executor"
    })
    @Query("""
            select row
            from OrderScheduleRow row
            where row.status = :status
              and (exists (select 1 from CustomerOrder co
                           where co.id = row.customerOrder.id
                             and co.active = true)
                or exists (select 1 from ProductionOrder po
                           where po.id = row.productionOrder.id
                             and po.active = true
                             and po.znpKind
                                     = ru.company.production.entity.ZnpKind.KITTING))
              and row.organizationUnit.id = :unitId
              and row.executor is not null
              and row.plannedDate between :from and :to
            order by row.plannedDate asc,
                     row.operation.operationName.name asc,
                     row.itemPosition asc, row.instanceIndex asc
            """)
    List<OrderScheduleRow> findAssignedForUnit(
            @Param("status") ScheduleRowStatus status,
            @Param("unitId") Long unitId,
            @Param("from") LocalDate from,
            @Param("to") LocalDate to
    );

    /*
     * Уже распределённые строки по списку подразделений — та же
     * граница службы, что у очереди распределения.
     */
    @EntityGraph(attributePaths = {
            "operation",
            "operation.operationName",
            "operation.operationType",
            "customerOrder",
            "productionOrder",
            "executor"
    })
    @Query("""
            select row
            from OrderScheduleRow row
            where row.status = :status
              and (exists (select 1 from CustomerOrder co
                           where co.id = row.customerOrder.id
                             and co.active = true)
                or exists (select 1 from ProductionOrder po
                           where po.id = row.productionOrder.id
                             and po.active = true
                             and po.znpKind
                                     = ru.company.production.entity.ZnpKind.KITTING))
              and row.organizationUnit.id in :unitIds
              and row.executor is not null
              and row.plannedDate between :from and :to
            order by row.plannedDate asc,
                     row.operation.operationName.name asc,
                     row.itemPosition asc, row.instanceIndex asc
            """)
    List<OrderScheduleRow> findAssignedForUnitIds(
            @Param("status") ScheduleRowStatus status,
            @Param("unitIds") java.util.Collection<Long> unitIds,
            @Param("from") LocalDate from,
            @Param("to") LocalDate to
    );

    /*
     * Уже распределённые строки обычного основания — для раздела
     * «Распределённые работы» переключателя режимов.
     *
     * Обычное основание — заказ покупателя или выпуск (KITTING): именно
     * эти строки подписываются серийным номером выпуска и группируются
     * по изделию. У группового ЗНП подписью служит номер ячейки, и
     * обычные изделия, нельзя — колонка серийного номера врёт либо там,
     * либо там.
     *
     * Проведённые строки сюда не входят: работа с фактом выполнения уже
     * не «распределена», а выполнена, и у неё своя половина переключателя.
     * Иначе одна и та же работа стояла бы в двух вкладках сразу, и мастер
     * не понял бы, закрыта она или ещё ждёт исполнителя.
     */
    @EntityGraph(attributePaths = {
            "operation",
            "operation.operationName",
            "operation.operationType",
            "customerOrder",
            "productionOrder",
            "executor"
    })
    @Query("""
            select row
            from OrderScheduleRow row
            where row.status = :status
              and (exists (select 1 from CustomerOrder co
                           where co.id = row.customerOrder.id
                             and co.active = true)
                or exists (select 1 from ProductionOrder po
                           where po.id = row.productionOrder.id
                             and po.active = true
                             and po.znpKind
                                     = ru.company.production.entity.ZnpKind.KITTING))
              and row.organizationUnit.id in :unitIds
              and row.executor is not null
              and row.completedAt is null
              and row.plannedDate between :from and :to
            order by row.plannedDate asc,
                     row.operation.operationName.name asc,
                     row.itemPosition asc, row.instanceIndex asc
            """)
    List<OrderScheduleRow> findAssignedRegularForUnitIds(
            @Param("status") ScheduleRowStatus status,
            @Param("unitIds") java.util.Collection<Long> unitIds,
            @Param("from") LocalDate from,
            @Param("to") LocalDate to
    );

    /*
     * Уже распределённые строки группового основания — вторая половина
     * переключателя «Распределённые работы».
     *
     * Групповое основание — производственный заказ группового вида: у
     * него нет заказа покупателя, и изделие подписывается номером
     * ячейки, внесённой складом. Показывать их в одной таблице с
     * обычными изделиями нельзя — разная структура подписи датчика.
     *
     * Проведённые строки исключены тем же признаком, что и в обычной
     * половине: у выполненной работы своя вкладка.
     */
    @EntityGraph(attributePaths = {
            "operation",
            "operation.operationName",
            "operation.operationType",
            "productionOrder",
            "executor"
    })
    @Query("""
            select row
            from OrderScheduleRow row
            where row.status = :status
              and exists (select 1 from ProductionOrder po
                          where po.id = row.productionOrder.id
                            and po.active = true
                            and po.znpKind in :groupKinds)
              and row.organizationUnit.id in :unitIds
              and row.executor is not null
              and row.completedAt is null
              and row.plannedDate between :from and :to
            order by row.plannedDate asc,
                     row.operation.operationName.name asc,
                     row.itemPosition asc, row.instanceIndex asc
            """)
    List<OrderScheduleRow> findAssignedGroupForUnitIds(
            @Param("status") ScheduleRowStatus status,
            @Param("unitIds") java.util.Collection<Long> unitIds,
            @Param("groupKinds") java.util.Collection<ru.company.production.entity.ZnpKind> groupKinds,
            @Param("from") LocalDate from,
            @Param("to") LocalDate to
    );

    /*
     * Цифры половин переключателя «Распределённые работы».
     *
     * Считаются запросом, а не размером списка: кнопка видна и в том
     * режиме, чей список сейчас не открыт, — мастер обязан видеть
     * объём второй половины, чтобы понимать, есть ли смысл в неё
     * переходить. Проведённые строки отсекаются тем же условием, что и
     * в выборках, — иначе цифра не сошлась бы со списком под ней.
     */
    @Query("""
            select count(row.id)
            from OrderScheduleRow row
            where row.status = :status
              and (exists (select 1 from CustomerOrder co
                           where co.id = row.customerOrder.id
                             and co.active = true)
                or exists (select 1 from ProductionOrder po
                           where po.id = row.productionOrder.id
                             and po.active = true
                             and po.znpKind
                                     = ru.company.production.entity.ZnpKind.KITTING))
              and row.organizationUnit.id in :unitIds
              and row.executor is not null
              and row.completedAt is null
              and row.plannedDate between :from and :to
            """)
    long countAssignedRegularForUnitIds(
            @Param("status") ScheduleRowStatus status,
            @Param("unitIds") java.util.Collection<Long> unitIds,
            @Param("from") LocalDate from,
            @Param("to") LocalDate to
    );

    @Query("""
            select count(row.id)
            from OrderScheduleRow row
            where row.status = :status
              and exists (select 1 from ProductionOrder po
                          where po.id = row.productionOrder.id
                            and po.active = true
                            and po.znpKind in :groupKinds)
              and row.organizationUnit.id in :unitIds
              and row.executor is not null
              and row.completedAt is null
              and row.plannedDate between :from and :to
            """)
    long countAssignedGroupForUnitIds(
            @Param("status") ScheduleRowStatus status,
            @Param("unitIds") java.util.Collection<Long> unitIds,
            @Param("groupKinds") java.util.Collection<ru.company.production.entity.ZnpKind> groupKinds,
            @Param("from") LocalDate from,
            @Param("to") LocalDate to
    );

    /*
     * ============================================================
     * Выполненные работы — факт, отделённый от плана
     * ============================================================
     *
     * План и факт отвечают на разные вопросы. План («Распределённые
     * работы») — что должно быть сделано к дате, назначенной
     * планировщиком. Факт (эти выборки) — что сотрудник реально провёл
     * и когда. Раздельно они дают то, что мастер обязан видеть:
     * работу, закрытую раньше срока (день освободился), и работу,
     * проведённую позже срока (срыв плана). Смешанные в одну цифру,
     * они скрывали и то и другое.
     *
     * Граница — дата ПРОВЕДЕНИЯ (completed_at), а не дата плана:
     * отчёт за месяц обязан показывать то, что сделали в этом месяце,
     * даже если план приходился на прошлый. Сравнение идёт по
     * [от) меткам времени, а не по функции усечения даты: запрос
     * обязан работать и на MySQL, и на движке тестов, а date_trunc есть
     * не везде.
     */

    @EntityGraph(attributePaths = {
            "operation",
            "operation.operationName",
            "operation.operationType",
            "customerOrder",
            "productionOrder",
            "executor",
            "completedBy"
    })
    @Query("""
            select row
            from OrderScheduleRow row
            where row.status = :status
              and (exists (select 1 from CustomerOrder co
                           where co.id = row.customerOrder.id
                             and co.active = true)
                or exists (select 1 from ProductionOrder po
                           where po.id = row.productionOrder.id
                             and po.active = true
                             and po.znpKind
                                     = ru.company.production.entity.ZnpKind.KITTING))
              and row.organizationUnit.id in :unitIds
              and row.completedAt >= :fromTime
              and row.completedAt < :toTime
            order by row.completedAt desc,
                     row.operation.operationName.name asc,
                     row.itemPosition asc, row.instanceIndex asc
            """)
    List<OrderScheduleRow> findCompletedRegularForUnitIds(
            @Param("status") ScheduleRowStatus status,
            @Param("unitIds") java.util.Collection<Long> unitIds,
            @Param("fromTime") java.time.LocalDateTime fromTime,
            @Param("toTime") java.time.LocalDateTime toTime
    );

    @EntityGraph(attributePaths = {
            "operation",
            "operation.operationName",
            "operation.operationType",
            "productionOrder",
            "executor",
            "completedBy"
    })
    @Query("""
            select row
            from OrderScheduleRow row
            where row.status = :status
              and exists (select 1 from ProductionOrder po
                          where po.id = row.productionOrder.id
                            and po.active = true
                            and po.znpKind in :groupKinds)
              and row.organizationUnit.id in :unitIds
              and row.completedAt >= :fromTime
              and row.completedAt < :toTime
            order by row.completedAt desc,
                     row.operation.operationName.name asc,
                     row.itemPosition asc, row.instanceIndex asc
            """)
    List<OrderScheduleRow> findCompletedGroupForUnitIds(
            @Param("status") ScheduleRowStatus status,
            @Param("unitIds") java.util.Collection<Long> unitIds,
            @Param("groupKinds") java.util.Collection<ru.company.production.entity.ZnpKind> groupKinds,
            @Param("fromTime") java.time.LocalDateTime fromTime,
            @Param("toTime") java.time.LocalDateTime toTime
    );

    @Query("""
            select count(row.id)
            from OrderScheduleRow row
            where row.status = :status
              and (exists (select 1 from CustomerOrder co
                           where co.id = row.customerOrder.id
                             and co.active = true)
                or exists (select 1 from ProductionOrder po
                           where po.id = row.productionOrder.id
                             and po.active = true
                             and po.znpKind
                                     = ru.company.production.entity.ZnpKind.KITTING))
              and row.organizationUnit.id in :unitIds
              and row.completedAt >= :fromTime
              and row.completedAt < :toTime
            """)
    long countCompletedRegularForUnitIds(
            @Param("status") ScheduleRowStatus status,
            @Param("unitIds") java.util.Collection<Long> unitIds,
            @Param("fromTime") java.time.LocalDateTime fromTime,
            @Param("toTime") java.time.LocalDateTime toTime
    );

    @Query("""
            select count(row.id)
            from OrderScheduleRow row
            where row.status = :status
              and exists (select 1 from ProductionOrder po
                          where po.id = row.productionOrder.id
                            and po.active = true
                            and po.znpKind in :groupKinds)
              and row.organizationUnit.id in :unitIds
              and row.completedAt >= :fromTime
              and row.completedAt < :toTime
            """)
    long countCompletedGroupForUnitIds(
            @Param("status") ScheduleRowStatus status,
            @Param("unitIds") java.util.Collection<Long> unitIds,
            @Param("groupKinds") java.util.Collection<ru.company.production.entity.ZnpKind> groupKinds,
            @Param("fromTime") java.time.LocalDateTime fromTime,
            @Param("toTime") java.time.LocalDateTime toTime
    );

    /*
     * Самая поздняя плановая дата работ подразделения — горизонт
     * страницы по умолчанию.
     *
     * Срок «сегодня + две недели» обрезал очередь: работа, запланированная
     * на третью неделю, просто не существовала для мастера, и он
     * считал, что работы нет. При первом открытии страница обязана
     * показать ВСЕ работы, поэтому конец периода берётся от последней
     * плановой даты. Дальше мастер волен сузить срок руками — авто-
     * расширение работает только пока период не задан явно.
     *
     * Считается по всем основаниям сразу (обычные и групповые заказы):
     * переключатель один, и горизонт у его половин обязан совпадать.
     */
    @Query("""
            select max(row.plannedDate)
            from OrderScheduleRow row
            where row.status = :status
              and (exists (select 1 from CustomerOrder co
                           where co.id = row.customerOrder.id
                             and co.active = true)
                or exists (select 1 from ProductionOrder po
                           where po.id = row.productionOrder.id
                             and po.active = true))
              and row.organizationUnit.id in :unitIds
              and row.plannedDate >= :from
            """)
    LocalDate findMaxPlannedDateForUnitIds(
            @Param("status") ScheduleRowStatus status,
            @Param("unitIds") java.util.Collection<Long> unitIds,
            @Param("from") LocalDate from
    );

    /** Уже распределённые строки подразделения — счётчик в меню. */
    @Query("""
            select count(row.id)
            from OrderScheduleRow row
            where row.status = :status
              and (exists (select 1 from CustomerOrder co
                           where co.id = row.customerOrder.id
                             and co.active = true)
                or exists (select 1 from ProductionOrder po
                           where po.id = row.productionOrder.id
                             and po.active = true
                             and po.znpKind
                                     = ru.company.production.entity.ZnpKind.KITTING))
              and row.organizationUnit.id = :unitId
              and row.executor is not null
              and row.plannedDate between :from and :to
            """)
    long countAssignedForUnit(
            @Param("status") ScheduleRowStatus status,
            @Param("unitId") Long unitId,
            @Param("from") LocalDate from,
            @Param("to") LocalDate to
    );

    /** Уже распределённые по списку подразделений — счётчик меню службы. */
    @Query("""
            select count(row.id)
            from OrderScheduleRow row
            where row.status = :status
              and (exists (select 1 from CustomerOrder co
                           where co.id = row.customerOrder.id
                             and co.active = true)
                or exists (select 1 from ProductionOrder po
                           where po.id = row.productionOrder.id
                             and po.active = true
                             and po.znpKind
                                     = ru.company.production.entity.ZnpKind.KITTING))
              and row.organizationUnit.id in :unitIds
              and row.executor is not null
              and row.plannedDate between :from and :to
            """)
    long countAssignedForUnitIds(
            @Param("status") ScheduleRowStatus status,
            @Param("unitIds") java.util.Collection<Long> unitIds,
            @Param("from") LocalDate from,
            @Param("to") LocalDate to
    );

    /** Нераспределённое без руководящих типов — счётчик в меню. */
    @Query("""
            select count(row.id)
            from OrderScheduleRow row
            where row.status = :status
              and (exists (select 1 from CustomerOrder co
                           where co.id = row.customerOrder.id
                             and co.active = true)
                or exists (select 1 from ProductionOrder po
                           where po.id = row.productionOrder.id
                             and po.active = true
                             and po.znpKind
                                     = ru.company.production.entity.ZnpKind.KITTING))
              and row.organizationUnit.id = :unitId
              and row.executor is null
              and row.completedAt is null
              and row.operation.operationType.code
                      not in :excludedTypeCodes
              and row.operation.executorRole.code
                      not in :supervisorRoleCodes
              and row.plannedDate between :from and :to
            """)
    long countAssignableForUnit(
            @Param("status") ScheduleRowStatus status,
            @Param("unitId") Long unitId,
            @Param("excludedTypeCodes") java.util.Collection<String> excludedTypeCodes,
            @Param("supervisorRoleCodes") java.util.Collection<String> supervisorRoleCodes,
            @Param("from") LocalDate from,
            @Param("to") LocalDate to
    );

    /** Нераспределённое по списку подразделений — счётчик меню службы. */
    @Query("""
            select count(row.id)
            from OrderScheduleRow row
            where row.status = :status
              and (exists (select 1 from CustomerOrder co
                           where co.id = row.customerOrder.id
                             and co.active = true)
                or exists (select 1 from ProductionOrder po
                           where po.id = row.productionOrder.id
                             and po.active = true
                             and po.znpKind
                                     = ru.company.production.entity.ZnpKind.KITTING))
              and row.organizationUnit.id in :unitIds
              and row.executor is null
              and row.completedAt is null
              and row.operation.operationType.code
                      not in :excludedTypeCodes
              and row.operation.executorRole.code
                      not in :supervisorRoleCodes
              and row.plannedDate between :from and :to
            """)
    long countAssignableForUnitIds(
            @Param("status") ScheduleRowStatus status,
            @Param("unitIds") java.util.Collection<Long> unitIds,
            @Param("excludedTypeCodes") java.util.Collection<String> excludedTypeCodes,
            @Param("supervisorRoleCodes") java.util.Collection<String> supervisorRoleCodes,
            @Param("from") LocalDate from,
            @Param("to") LocalDate to
    );

    /*
     * Счётчики бокового меню. Считаются запросом, а не размером
     * списка: меню рисуется на каждой странице модуля, и собирать
     * ради цифры полный график с исполнителями и экземплярами —
     * платить двумя десятками запросов за каждую загрузку экрана.
     */

    /**
     * Невыполненные работы, закреплённые за сотрудником — счётчик
     * «Мои операции».
     *
     * Вид основания отсекается тем же условием, что у
     * {@link #findForExecutor}; сверх списка добавляется отсечка
     * проведённых строк: цифра в меню отвечает на вопрос «сколько
     * ещё сделать», и закрытая работа в ней не участвует, хотя и
     * остаётся видимой в списке до конца дня. Работы групповых
     * заказов считает {@link #countGroupForExecutor} — под своей
     * кнопкой переключателя.
     */
    @Query("""
            select count(row.id)
            from OrderScheduleRow row
            where row.executor.id = :executorId
              and (exists (select 1 from CustomerOrder co
                           where co.id = row.customerOrder.id
                             and co.active = true)
                or exists (select 1 from ProductionOrder po
                           where po.id = row.productionOrder.id
                             and po.active = true
                             and po.znpKind
                                     = ru.company.production.entity.ZnpKind.KITTING))
              and row.completedAt is null
              and row.plannedDate between :from and :to
            """)
    long countForExecutor(
            @Param("executorId") Long executorId,
            @Param("from") LocalDate from,
            @Param("to") LocalDate to
    );

    /**
     * Невыполненные работы групповых ЗНП сотрудника — счётчик его
     * половины списка (проведённые не считаются — см.
     * {@link #countForExecutor}).
     */
    @Query("""
            select count(row.id)
            from OrderScheduleRow row
            where row.executor.id = :executorId
              and exists (select 1 from ProductionOrder po
                          where po.id = row.productionOrder.id
                            and po.active = true
                            and po.znpKind in :groupKinds)
              and row.completedAt is null
              and row.plannedDate between :from and :to
            """)
    long countGroupForExecutor(
            @Param("executorId") Long executorId,
            @Param("groupKinds") java.util.Collection<ZnpKind> groupKinds,
            @Param("from") LocalDate from,
            @Param("to") LocalDate to
    );

    /**
     * Невыполненные личные работы руководителя — вторая половина того
     * же счётчика (проведённые не считаются — см.
     * {@link #countForExecutor}).
     */
    @Query("""
            select count(row.id)
            from OrderScheduleRow row
            where row.status = :status
              and (exists (select 1 from CustomerOrder co
                           where co.id = row.customerOrder.id
                             and co.active = true)
                or exists (select 1 from ProductionOrder po
                           where po.id = row.productionOrder.id
                             and po.active = true
                             and po.znpKind
                                     = ru.company.production.entity.ZnpKind.KITTING))
              and row.organizationUnit.id in :unitIds
              and (row.operation.operationType.code in :typeCodes
                   or row.operation.executorRole.code in :supervisorRoleCodes)
              and row.completedAt is null
              and row.plannedDate between :from and :to
            """)
    long countOwnKitReceipt(
            @Param("status") ScheduleRowStatus status,
            @Param("unitIds") java.util.Collection<Long> unitIds,
            @Param("typeCodes") java.util.Collection<String> typeCodes,
            @Param("supervisorRoleCodes") java.util.Collection<String> supervisorRoleCodes,
            @Param("from") LocalDate from,
            @Param("to") LocalDate to
    );

    /**
     * Невыполненные личные работы руководителя по групповым ЗНП —
     * цифра групповой половины счётчика. Граница повторяет
     * {@link #findOwnGroupKitReceipt}.
     */
    @Query("""
            select count(row.id)
            from OrderScheduleRow row
            where row.status = :status
              and exists (select 1 from ProductionOrder po
                          where po.id = row.productionOrder.id
                            and po.active = true
                            and po.znpKind in :groupKinds)
              and row.organizationUnit.id in :unitIds
              and (row.operation.operationType.code in :typeCodes
                   or row.operation.executorRole.code in :supervisorRoleCodes)
              and row.completedAt is null
              and row.plannedDate between :from and :to
            """)
    long countOwnGroupKitReceipt(
            @Param("status") ScheduleRowStatus status,
            @Param("unitIds") java.util.Collection<Long> unitIds,
            @Param("typeCodes") java.util.Collection<String> typeCodes,
            @Param("supervisorRoleCodes") java.util.Collection<String> supervisorRoleCodes,
            @Param("groupKinds") java.util.Collection<ZnpKind> groupKinds,
            @Param("from") LocalDate from,
            @Param("to") LocalDate to
    );

    /*
     * Все строки плана подразделения — «Мои операции» бюро входного
     * контроля.
     *
     * В бюро работы не распределяются: контролёр берёт любую работу из
     * перечня бюро, поэтому его меню строится не по executor_id, а по
     * подразделению. Статус не фильтруется по исполнителю — как и в
     * findForExecutor, плановые строки нужны, по ним человек видит
     * начало смены.
     *
     * Групповые ЗНП отсечены тем же признаком, что и в
     * {@link #findForExecutor}: у бюро они есть (приёмка и контроль
     * ячеек идут по групповым заказам), и в этой таблице им не место —
     * серийного номера изделия там нет. Своя половина — у
     * {@link #findGroupAllForUnits}.
     */
    @EntityGraph(attributePaths = {
            "operation",
            "operation.operationName",
            "operation.operationType",
            "customerOrder",
            "productionOrder",
            "techProcess",
            "workPlace",
            "executor"
    })
    @Query("""
            select row
            from OrderScheduleRow row
            where row.status = :status
              and (exists (select 1 from CustomerOrder co
                           where co.id = row.customerOrder.id
                             and co.active = true)
                or exists (select 1 from ProductionOrder po
                           where po.id = row.productionOrder.id
                             and po.active = true
                             and po.znpKind
                                     = ru.company.production.entity.ZnpKind.KITTING))
              and row.organizationUnit.id in :unitIds
              and row.plannedDate between :from and :to
            order by row.plannedDate asc,
                     row.operation.operationName.name asc,
                     row.itemPosition asc, row.instanceIndex asc
            """)
    List<OrderScheduleRow> findAllForUnits(
            @Param("status") ScheduleRowStatus status,
            @Param("unitIds") java.util.Collection<Long> unitIds,
            @Param("from") LocalDate from,
            @Param("to") LocalDate to
    );

    /*
     * Строки плана подразделения по групповым ЗНП — вторая половина
     * перечня бюро. Пара к {@link #findAllForUnits} с точностью до вида
     * основания.
     */
    @EntityGraph(attributePaths = {
            "operation",
            "operation.operationName",
            "operation.operationType",
            "customerOrder",
            "productionOrder",
            "techProcess",
            "workPlace",
            "executor"
    })
    @Query("""
            select row
            from OrderScheduleRow row
            where row.status = :status
              and exists (select 1 from ProductionOrder po
                          where po.id = row.productionOrder.id
                            and po.active = true
                            and po.znpKind in :groupKinds)
              and row.organizationUnit.id in :unitIds
              and row.plannedDate between :from and :to
            order by row.plannedDate asc,
                     row.operation.operationName.name asc,
                     row.itemPosition asc, row.instanceIndex asc
            """)
    List<OrderScheduleRow> findGroupAllForUnits(
            @Param("status") ScheduleRowStatus status,
            @Param("unitIds") java.util.Collection<Long> unitIds,
            @Param("groupKinds") java.util.Collection<ZnpKind> groupKinds,
            @Param("from") LocalDate from,
            @Param("to") LocalDate to
    );

    /**
     * Счётчик того же перечня — цифра пункта «Мои операции» в меню.
     * Проведённые строки не считаются: цифра отвечает на вопрос
     * «сколько ещё сделать» (см. {@link #countForExecutor}).
     */
    @Query("""
            select count(row.id)
            from OrderScheduleRow row
            where row.status = :status
              and (exists (select 1 from CustomerOrder co
                           where co.id = row.customerOrder.id
                             and co.active = true)
                or exists (select 1 from ProductionOrder po
                           where po.id = row.productionOrder.id
                             and po.active = true
                             and po.znpKind
                                     = ru.company.production.entity.ZnpKind.KITTING))
              and row.organizationUnit.id in :unitIds
              and row.completedAt is null
              and row.plannedDate between :from and :to
            """)
    long countAllForUnits(
            @Param("status") ScheduleRowStatus status,
            @Param("unitIds") java.util.Collection<Long> unitIds,
            @Param("from") LocalDate from,
            @Param("to") LocalDate to
    );

    /**
     * Счётчик групповой половины того же перечня (проведённые строки
     * не считаются — см. {@link #countAllForUnits}).
     */
    @Query("""
            select count(row.id)
            from OrderScheduleRow row
            where row.status = :status
              and exists (select 1 from ProductionOrder po
                          where po.id = row.productionOrder.id
                            and po.active = true
                            and po.znpKind in :groupKinds)
              and row.organizationUnit.id in :unitIds
              and row.completedAt is null
              and row.plannedDate between :from and :to
            """)
    long countGroupAllForUnits(
            @Param("status") ScheduleRowStatus status,
            @Param("unitIds") java.util.Collection<Long> unitIds,
            @Param("groupKinds") java.util.Collection<ZnpKind> groupKinds,
            @Param("from") LocalDate from,
            @Param("to") LocalDate to
    );

    /*
     * ============================================================
     * Проверка зависимостей перед проведением операции
     * ============================================================
     *
     * Проводить операцию можно только после предшествующих (V7 —
     * tech_process_operation_deps). Чтобы понять, закрыта ли
     * предшествующая, нужны ВСЕ строки того же заказа по всем его
     * датам: горизонт выборки здесь не работает, иначе работа,
     * запланированная на прошлую неделю и до сих пор не закрытая,
     * выглядела бы выполненной.
     *
     * Пара «техпроцесс + операция» возвращается не одна, а вместе с
     * экземпляром: заказ мог быть перепланирован, и по одной паре
     * висят и закрытая строка плана, и незакрытая строка черновика.
     * Решение принимает сервис. Предшественник считается закрытым для
     * своего экземпляра: строка на поз. 3 · экз. 2 разблокирует
     * именно это изделие, а не всю позицию, иначе закрытие одного
     * изделия открыло бы работу над остальными.
     *
     * Условие по active заказа здесь сознательно НЕ ставится: запрос
     * вызывается по заказу, который проводят прямо сейчас, а фильтр по
     * датам или признаку заказа исказил бы ответ о предшественнике.
     */
    @Query("""
            select row.techProcess.id       as techProcessId,
                   row.operation.id         as operationId,
                   row.customerOrder.number as orderNumber,
                   'CO'                     as baseKind,
                   row.itemPosition         as itemPosition,
                   row.instanceIndex        as instanceIndex,
                   row.completedAt          as completedAt
            from OrderScheduleRow row
            where row.customerOrder.id in :orderIds
            """)
    List<OpenInstanceRowView> findRouteRowsOfOrders(
            @Param("orderIds") java.util.Collection<Long> orderIds
    );

    /*
     * То же для строк, основанием которых служит заказ на производство
     * (V56).
     *
     * Отдельный запрос, а не OR внутри одного: `in :collection` с
     * пустой коллекцией Hibernate отвергает, а у списка работ цеха
     * одна из ветвей пуста почти всегда — в цехе план заказа покупателя
     * и в цехе план группового ЗНП редко пересекаются. Два вызова
     * стоят дешевле, чем подстановка заведомо пустого идентификатора
     * ради одного SQL.
     *
     * Номер основания берётся из заказа на производство: у группового
     * ЗНП заказа покупателя нет, и без номера ключ экземпляра
     * схлопнул бы все заказы в одну работу.
     */
    @Query("""
            select row.techProcess.id            as techProcessId,
                   row.operation.id              as operationId,
                   row.productionOrder.number    as orderNumber,
                   'PO'                          as baseKind,
                   row.itemPosition              as itemPosition,
                   row.instanceIndex             as instanceIndex,
                   row.completedAt               as completedAt
            from OrderScheduleRow row
            where row.productionOrder.id in :productionOrderIds
            """)
    List<OpenInstanceRowView> findRouteRowsOfProductionOrders(
            @Param("productionOrderIds") java.util.Collection<Long> productionOrderIds
    );

    /*
     * ============================================================
     * Закрытие ЗНП по проведению на СГП
     * ============================================================
     */

    /*
     * Проведённые работы склада готовой продукции по заказу покупателя.
     *
     * СГП — всегда последний этап маршрута, поэтому проведённая строка
     * этого подразделения и есть факт «датчик дошёл до конца». Даты не
     * ограничиваются: закрытию мешает не горизонт плана, а отсутствие
     * факта, и строка прошлого месяца обязана учитываться так же, как
     * сегодняшняя. Подразделение опознаётся по коду справочника (V2), а
     * не по типу операции: СГП отличается от прочего склада именно
     * подразделением.
     *
     * Активный заказ фильтруется наравне с прочими запросами: снятый с
     * работы заказ не должен своим прошлым планом влиять на закрытие.
     *
     * Здесь ветвь основания задана самим параметром (row.customerOrder
     * = :customerOrderId), поэтому пару EXISTS из общего правила
     * ставить не для чего: вторая ветвь при невыполненном первом
     * условии заведомо пуста, а лишний подзапрос только удорожал бы
     * запрос.
     */
    @Query("""
            select row
            from OrderScheduleRow row
            where row.customerOrder.id = :customerOrderId
              and row.customerOrder.active = true
              and row.organizationUnit.code = :sgpUnitCode
              and row.completedAt is not null
            """)
    List<OrderScheduleRow> findCompletedSgpByCustomerOrder(
            @Param("customerOrderId") Long customerOrderId,
            @Param("sgpUnitCode") String sgpUnitCode
    );

    /*
     * ============================================================
     * Распределение работ по групповым ЗНП
     * ============================================================
     */

    /**
     * Нераспределённые работы групповых заказов — счётчик пункта меню.
     *
     * Отбор совпадает с разделом (см. GroupZnpDistributionRepository
     * .findGroupZnpOfUnits): вид основания — групповой, работы внесены
     * в план и ещё не закреплены. EXISTS по матрице комплектования
     * здесь не ставится сознательно: у заказа есть работы маршрута до
     * того, как склад внесёт номера, и счётчик, который их не считает,
     * расходился бы с тем, что мастер увидит в разделе.
     */
    @Query("""
            select count(row.id)
            from OrderScheduleRow row
            where row.status = :status
              and row.executor is null
              and row.completedAt is null
              and row.organizationUnit.id in :unitIds
              and row.productionOrder.id is not null
              and row.productionOrder.active = true
              and row.productionOrder.znpKind in :groupKinds
              and row.operation.operationType.code
                      not in :excludedTypeCodes
              and row.operation.executorRole.code
                      not in :supervisorRoleCodes
              and row.plannedDate between :from and :to
            """)
    long countGroupZnpUnassigned(
            @Param("status") ScheduleRowStatus status,
            @Param("unitIds") java.util.Collection<Long> unitIds,
            @Param("groupKinds") java.util.Collection<ru.company.production.entity.ZnpKind> groupKinds,
            @Param("excludedTypeCodes") java.util.Collection<String> excludedTypeCodes,
            @Param("supervisorRoleCodes") java.util.Collection<String> supervisorRoleCodes,
            @Param("from") LocalDate from,
            @Param("to") LocalDate to
    );

    /*
     * ============================================================
     * Перенос непроведённых работ с прошедших дат
     * ============================================================
     *
     * Строка с пустой completed_at — работа, которую исполнитель не
     * закрыл. Если её плановая дата уже прошла, она навсегда остаётся
     * за левым краем любого интервала: фильтр «сегодня — +2 недели»
     * её не покажет, и мастер о ней не вспомнит, хотя работа не
     * сделана. Такие строки сдвигают на ближайший свободный день, а
     * прежнюю дату оставляют в original_planned_date.
     *
     * Статус и живость основания те же, что у очереди распределения:
     * черновик планировщика и строка удалённого заказа переносить
     * нельзя — их вообще в плане нет.
     *
     * Проведённые строки исключены обязательно: у закрытой работы
     * дата плана — часть истории, и сдвиг её исказил бы отчёт о
     * сроках.
     */
    @EntityGraph(attributePaths = {
            "operation",
            "operation.operationName",
            "customerOrder",
            "productionOrder",
            "executor"
    })
    @Query("""
            select row
            from OrderScheduleRow row
            where row.status = :status
              and (exists (select 1 from CustomerOrder co
                           where co.id = row.customerOrder.id
                             and co.active = true)
                or exists (select 1 from ProductionOrder po
                           where po.id = row.productionOrder.id
                             and po.active = true))
              and row.completedAt is null
              and row.plannedDate < :today
              and row.organizationUnit.id in :unitIds
            order by row.plannedDate asc, row.executor.id asc,
                     row.laborHours desc, row.id asc
            """)
    List<OrderScheduleRow> findOverdueUncompleted(
            @Param("status") ScheduleRowStatus status,
            @Param("today") LocalDate today,
            @Param("unitIds") java.util.Collection<Long> unitIds
    );

    /*
     * ============================================================
     * Жёсткое удаление заказа (раздел «Очистка данных»)
     * ============================================================
     */

    /**
     * Все строки графика заказа, включая закрытые — количество и
     * состав для предпросмотра.
     *
     * Закрытая строка (completed_at) — факт, и при отмене заказа её
     * не трогают; здесь же удаляется заказ целиком, а ключ
     * production_order_id стоит с ON DELETE CASCADE (V56): строки
     * уйдут за заказом в любом случае, и предпросмотр обязан показать
     * их честно, включая закрытые.
     */
    long countByProductionOrder_Id(Long productionOrderId);

    /** Удаляет все строки графика заказа, включая закрытые. */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            delete from OrderScheduleRow row
            where row.productionOrder.id = :productionOrderId
            """)
    int deleteAllByProductionOrderId(
            @Param("productionOrderId") Long productionOrderId
    );

    /**
     * Одна строка графика со связями для записи — привязка ячейки к
     * заказу-комплектующему в разделе комплектования.
     *
     * FETCH, а не {@code findById}: запись читает операцию (её тип и
     * наименование нужны для отказа) и заказ-комплектующий, а
     * open-in-view выключен — без fetch первая же навигация упала бы на
     * ленивой связи вне транзакции.
     *
     * Запрос написан явно, а не именем метода: производное имя вида
     * «findWithOperationAndOrderById» Spring Data разобрал бы как
     * обращение к свойствам {@code operation} и {@code order}, и падал
     * бы не экран, а старт контекста — то есть весь сервис.
     *
     * Фильтр по активному основанию здесь сознательно не нужен:
     * проверка сама обязана назвать причину отказа («заказ снят с
     * работы»), а не выдать пустой результат из-за скрытого условия.
     */
    @Query("""
            select row
            from OrderScheduleRow row
            left join fetch row.operation operation
            left join fetch operation.operationName
            left join fetch operation.operationType
            left join fetch row.productionOrder productionOrder
            left join fetch row.customerOrder customerOrder
            where row.id = :rowId
            """)
    Optional<OrderScheduleRow> findRowForAttachById(
            @Param("rowId") Long rowId
    );

    /**
     * Сколько экземпляров заложено планом в операцию заказа — потолок
     * состава при точечной привязке ячейки комплектованием ЗНП.
     *
     * Считаются ВСЕ строки операции заказа, а не только незакрытые:
     * размер комплектования не меняется от того, что склад половину
     * работы уже провёл, иначе кладовщик довнёс бы ячейки сверх
     * заказанного, прикрывшись закрытыми экземплярами.
     *
     * Статусом строки не фильтруются: отдельного статуса «удалено» у
     * строки графика нет (ScheduleRowStatus знает только DRAFT и
     * CONFIRMED, и он же закреплён chk_osr_status из V43) — план
     * снятого или удалённого заказа снимается запросами delete выше,
     * а живой заказ держит строки ровно в том объёме, в котором он
     * заказан.
     *
     * Ноль означает «планом размер не задан» (заказ без строк этой
     * операции), и вызывающий код тогда потолка не применяет — тот же
     * смысл, что у пустого количества в разделе комплектования
     * подсборок.
     */
    @Query("""
            select count(row.id)
            from OrderScheduleRow row
            where row.productionOrder.id = :productionOrderId
              and row.operation.id = :operationId
            """)
    long countRowsOfProductionOrderAndOperation(
            @Param("productionOrderId") Long productionOrderId,
            @Param("operationId") Long operationId
    );

    /** Ð£ÐºÑ€Ñ‹Ñ‚Ñ‹Ðµ ÑÑ‚Ñ€Ð¾ÐºÐ¸ Ð·Ð°ÐºÐ°Ð·Ð° â€” ÐºÐ¾Ð»Ð¸Ñ‡ÐµÑÑ‚Ð²Ð¾ Ð´Ð»Ñ Ð¿Ñ€ÐµÐ´ÑƒÐ¿Ñ€ÐµÐ¶Ð´ÐµÐ½Ð¸Ñ. */
    @Query("""
            select count(row)
            from OrderScheduleRow row
            where row.productionOrder.id = :productionOrderId
              and row.completedAt is not null
            """)
    long countCompletedByProductionOrderId(
            @Param("productionOrderId") Long productionOrderId
    );

    /*
     * ============================================================
     * Прохождение техпроцесса заказом — сводка поиска
     * ============================================================
     *
     * Сводка поиска обязана показать не только свойства заказа, но и
     * где заказ сейчас идёт: найденный по номеру групповой ЗНП ищут
     * именно затем, чтобы понять, на какой работе стоит группа ячеек
     * и кто за неё отвечает.
     *
     * Скалярная проекция, а не сущности: строка печатает наименование
     * операции, дату и фамилию исполнителя, а open-in-view выключен —
     * fetch join ради четырёх колонок потянул бы техпроцесс, основание
     * и рабочее место.
     *
     * Порядок — шаг маршрута, затем экземпляр: сервис идёт по строкам
     * сверху вниз, сворачивая их в операции, и первой встречает раннюю
     * работу. Без сортировки по seq операцией заказа оказалась бы
     * произвольная работа маршрута.
     *
     * Ограничение по статусу строки не ставится: сводка показывает
     * заказ так, как его видит цех, а черновик плана для заказа,
     * взятого в работу, уже проведён в CONFIRMED.
     */
    @Query("""
            select row.seq                  as seq,
                   row.instanceIndex        as instanceIndex,
                   row.plannedDate          as plannedDate,
                   row.completedAt          as completedAt,
                   operation.id             as operationId,
                   operationName.name       as operationName,
                   executor.fullName        as executorName,
                   executor.username        as executorLogin,
                   rowUnit.name             as unitName,
                   operationUnit.name       as operationUnitName
            from OrderScheduleRow row
            join row.operation operation
            join operation.operationName operationName
            left join row.organizationUnit rowUnit
            left join operation.organizationUnit operationUnit
            left join row.executor executor
            where row.productionOrder.id = :productionOrderId
            order by row.seq asc, row.instanceIndex asc
            """)
    List<RouteStepRow> findRouteStepsOfProductionOrder(
            @Param("productionOrderId") Long productionOrderId
    );

    /**
     * Одна строка маршрута заказа: шаг, экземпляр, работа и её адрес.
     *
     * Экземпляр нужен, чтобы посчитать прогресс: сколько ячеек закрыло
     * шаг и сколько их запланировано.
     */
    interface RouteStepRow {

        Integer getSeq();

        Integer getInstanceIndex();

        LocalDate getPlannedDate();

        java.time.LocalDateTime getCompletedAt();

        Long getOperationId();

        String getOperationName();

        /** Фамилия исполнителя; пустая, если работа никем не занята. */
        String getExecutorName();

        /** Логин — запасная подпись, если ФИО в справочнике пустое. */
        String getExecutorLogin();

        /** Подразделение строки плана — адрес, назначенный распределением. */
        String getUnitName();

        /** Подразделение самой операции — запасной адрес. */
        String getOperationUnitName();
    }

    /* ============================================================
     * СТАТИСТИКА ПРОИЗВОДИТЕЛЬНОСТИ СОТРУДНИКОВ ЦЕХА
     *
     * Два разреза одного и того же объёма работ:
     *   «назначенные» — строки, закреплённые за исполнителем по дате
     * плана (объём порученной работы);
     *   «закрытые»    — строки, проведённые этим исполнителем по дате
     * проведения (фактическая выработка).
     *
     * Дата у двух разрезов разная по смыслу: план смотрит на
     * planned_date, факт — на completed_at. Склеивать их в один запрос
     * нельзя: строка, запланированная в марте и закрытая в апреле,
     * попала бы в разные периоды, и процент выработки перестал бы
     * относиться к выбранному месяцу.
     *
     * Основание строки фильтруется тем же парным EXISTS, что и очередь
     * распределения: заказ, снятый с работы, обязан забрать свой план и
     * свою выработку (см. комментарий класса).
     * ============================================================ */

    /**
     * Назначенные часы по каждому исполнителю за период по дате плана.
     */
    @Query("""
            select row.executor.id    as employeeId,
                   sum(row.laborHours) as totalHours,
                   count(row.id)       as rowCount
            from OrderScheduleRow row
            where row.executor.id in :employeeIds
              and row.plannedDate between :from and :to
              and (exists (select 1 from CustomerOrder co
                           where co.id = row.customerOrder.id
                             and co.active = true)
                or exists (select 1 from ProductionOrder po
                           where po.id = row.productionOrder.id
                             and po.active = true))
            group by row.executor.id
            """)
    List<HoursByEmployee> sumAssignedHoursByEmployees(
            @Param("employeeIds") Collection<Long> employeeIds,
            @Param("from") LocalDate from,
            @Param("to") LocalDate to
    );

    /**
     * Закрытые часы по каждому исполнителю за период по дате проведения.
     */
    @Query("""
            select row.completedBy.id  as employeeId,
                   sum(row.laborHours) as totalHours,
                   count(row.id)       as rowCount
            from OrderScheduleRow row
            where row.completedBy.id in :employeeIds
              and row.completedAt between :fromTime and :toTime
              and (exists (select 1 from CustomerOrder co
                           where co.id = row.customerOrder.id
                             and co.active = true)
                or exists (select 1 from ProductionOrder po
                           where po.id = row.productionOrder.id
                             and po.active = true))
            group by row.completedBy.id
            """)
    List<HoursByEmployee> sumClosedHoursByEmployees(
            @Param("employeeIds") Collection<Long> employeeIds,
            @Param("fromTime") java.time.LocalDateTime fromTime,
            @Param("toTime") java.time.LocalDateTime toTime
    );

    /**
     * Закрытые часы по паре «сотрудник и операция» за период.
     *
     * Имя операции берётся из справочника, поэтому строки «работы без
     * плана» сюда не попадают: они живут отдельной таблицей и
     * добавляются сервисом второй строкой того же разреза.
     */
    @Query("""
            select row.completedBy.id     as employeeId,
                   operationName.name     as operationName,
                   count(row.id)          as rowCount,
                   sum(row.laborHours)    as totalHours
            from OrderScheduleRow row
            join row.operation operation
            join operation.operationName operationName
            where row.completedBy.id in :employeeIds
              and row.completedAt between :fromTime and :toTime
              and (exists (select 1 from CustomerOrder co
                           where co.id = row.customerOrder.id
                             and co.active = true)
                or exists (select 1 from ProductionOrder po
                           where po.id = row.productionOrder.id
                             and po.active = true))
            group by row.completedBy.id, operationName.name
            order by row.completedBy.id asc, sum(row.laborHours) desc
            """)
    List<HoursByEmployeeOperation> sumClosedHoursByEmployeeOperation(
            @Param("employeeIds") Collection<Long> employeeIds,
            @Param("fromTime") java.time.LocalDateTime fromTime,
            @Param("toTime") java.time.LocalDateTime toTime
    );

    /**
     * Часы и число строк, собранные по одному сотруднику.
     */
    interface HoursByEmployee {

        Long getEmployeeId();

        BigDecimal getTotalHours();

        Long getRowCount();
    }

    /**
     * Часы и число строк по одной операции одного сотрудника.
     */
    interface HoursByEmployeeOperation {

        Long getEmployeeId();

        String getOperationName();

        Long getRowCount();

        BigDecimal getTotalHours();
    }

    /**
     * Сумма закрытых часов одним сотрудником за конкретный день.
     *
     * День задан парой границ момента, а не {@code function('date',
     * completed_at)}: функция от колонки ли оптимизатор индекса и
     * по-разному ведёт себя в диалектах, тогда как диапазон сравним
     * с обычным индексом по {@code completed_at}.
     */
    @Query("""
            select coalesce(sum(row.laborHours), 0)
            from OrderScheduleRow row
            where row.completedBy.id = :employeeId
              and row.completedAt >= :fromTime
              and row.completedAt < :toTime
              and (exists (select 1 from CustomerOrder co
                           where co.id = row.customerOrder.id
                             and co.active = true)
                or exists (select 1 from ProductionOrder po
                           where po.id = row.productionOrder.id
                             and po.active = true))
            """)
    BigDecimal sumClosedHoursByEmployee(
            @Param("employeeId") Long employeeId,
            @Param("fromTime") java.time.LocalDateTime fromTime,
            @Param("toTime") java.time.LocalDateTime toTime
    );

    /**
     * В плане есть строки, рассчитанные по техпроцессу.
     *
     * Проверяют перед удалением маршрута: строки плана держат ссылку
     * на маршрут, а снятый с работы заказ сохраняет и строки, и
     * ссылку — поэтому занятым считают маршрут и с неактивным
     * основанием.
     */
    boolean existsByTechProcess_Id(Long techProcessId);

    /**
     * Сколько строк плана производства ссылается на маршрут.
     * Строки остаются и после снятия заказа с работы, поэтому
     * маршрут считается занятым, пока они есть.
     */
    @Query("""
            select count(row)
            from OrderScheduleRow row
            where row.techProcess.id = :techProcessId
            """)
    long countByTechProcessId(
            @Param("techProcessId") Long techProcessId
    );

    /*
     * Непроведённые строки приёмки на склад подразделения СГП.
     *
     * Раздел «Приёмка на склад» склада готовой продукции: склад
     * принимает готовые изделия (датчики и системы), дошедшие до конца
     * маршрута. Операция приёмки в маршруте имеет тип RECEIVING и
     * принадлежит подразделению FINISHED_PRODUCT_WAREHOUS — отбор идёт
     * по паре «тип операции + подразделение», как и у приёмки склада
     * полуфабрикатов (ZnpAcceptanceService).
     *
     * Берутся только строки в плане (CONFIRMED) с активным основанием:
     * черновик расчёта диспетчер ещё не внёс в план, а снятый с работы
     * заказ склад принимать не должен.
     */
    @EntityGraph(attributePaths = {
            "operation",
            "operation.operationName",
            "operation.operationType",
            "customerOrder",
            "productionOrder",
            "techProcess",
            "workPlace",
            "executor",
            "organizationUnit"
    })
    @Query("""
            select row
            from OrderScheduleRow row
            join row.operation operation
            join operation.operationType operationType
            join row.organizationUnit organizationUnit
            where row.status = ru.company.production.entity.ScheduleRowStatus.CONFIRMED
              and row.completedAt is null
              and operationType.code = 'RECEIVING'
              and organizationUnit.code = 'FINISHED_PRODUCT_WAREHOUS'
              and (exists (select 1 from CustomerOrder co
                           where co.id = row.customerOrder.id
                             and co.active = true)
                or exists (select 1 from ProductionOrder po
                           where po.id = row.productionOrder.id
                             and po.active = true))
            order by row.plannedDate asc,
                     row.itemPosition asc, row.instanceIndex asc
            """)
    List<OrderScheduleRow> findSgpReceivingRows();

    /**
     * Отвязывает строки графика от удаляемых серийных номеров.
     *
     * Ключ instance_serial_id стоит с RESTRICT (V104). Строки графика
     * заказа покупателя к моменту удаления серийников уже сняты, но
     * проведённые строки неактивных заказов на производство переживают
     * свои заказы и могут ссылаться на удаляемый номер. Снимается
     * ссылка, а не строка: проведённая строка — факт работы, и терять
     * его из-за удаления заказа покупателя нельзя.
     *
     * Вызывать ДО удаления серийников.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update OrderScheduleRow row
            set row.instanceSerial = null
            where row.instanceSerial.id in :serialIds
            """)
    int detachInstanceSerial(
            @Param("serialIds") java.util.Collection<Long> serialIds
    );
}
