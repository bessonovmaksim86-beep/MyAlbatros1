package ru.company.production.repository;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import ru.company.production.entity.AppUser;
import ru.company.production.entity.InputControlType;
import ru.company.production.entity.ProductSerial;
import ru.company.production.entity.ProductSerialStatus;
import ru.company.production.entity.ProductType;
import ru.company.production.entity.ProductionOrder;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface ProductSerialRepository
        extends JpaRepository<ProductSerial, Long> {

    /**
     * Последний выданный порядковый номер в пределах области нумерации.
     *
     * Область задаёт столбец numbering_key: для прибора, ячейки и
     * системы это сам классификатор, для датчика — его род (миграция
     * V27). Следующий серийник — максимум по области плюс единица.
     *
     * null — если по области номеров ещё не выдавали.
     */
    @Query("""
            select max(serial.serial)
            from ProductSerial serial
            where serial.numberingKey = :numberingKey
            """)
    Integer findMaxSerialByNumberingKey(
            @Param("numberingKey") String numberingKey
    );

    /**
     * Занятые максимумы сразу по перечню областей нумерации.
     *
     * Раздел стартовых номеров показывает все классификаторы разом, и
     * запрос на каждый дал бы столько же обращений к базе, сколько
     * изделий в справочнике (их сотни).
     *
     * Пара «ключ → максимум» отдаётся проекцией: области, по которым
     * номеров ещё нет, в выдачу не попадают, и вызывающий читает это
     * как отсутствие ключа.
     */
    @Query("""
            select serial.numberingKey as numberingKey,
                   max(serial.serial)  as maxSerial
            from ProductSerial serial
            where serial.numberingKey in :numberingKeys
            group by serial.numberingKey
            """)
    List<NumberingMaxView> findMaxSerialsByNumberingKeys(
            @Param("numberingKeys") Collection<String> numberingKeys
    );

    /** Максимум занятой серии одной области нумерации. */
    interface NumberingMaxView {

        String getNumberingKey();

        Integer getMaxSerial();
    }

    /**
     * Серийники, выданные в рамках заказа на производство,
     * в порядке позиций выпуска.
     */
    @Query("""
            select serial
            from ProductSerial serial
            where serial.issuedProductionOrder.id = :productionOrderId
            order by serial.productType asc, serial.serial asc
            """)
    List<ProductSerial> findByProductionOrderId(
            @Param("productionOrderId") Long productionOrderId
    );

    /**
     * Серийники, выданные заказом, — для списка заказов на производство.
     *
     * Третий источник колонки «Серийник(и)»: у головного ЗНП (на
     * систему) серийник выдаётся заказу, но в состав выпуска не входит
     * (состав — у выпуска верхнего уровня), и в связи serial_production_orders
     * не попадает (у системы нет операций комплектования). Без этого
     * источника серийник системы у головного ЗНП не показывался бы.
     */
    @Query("""
            select
                serial.issuedProductionOrder.id as orderId,
                classifier.code as classifierCode,
                serial.serial as serial,
                serial.productType as productType
            from ProductSerial serial
            join serial.productClassifier classifier
            where serial.issuedProductionOrder.id in :orderIds
            order by serial.issuedProductionOrder.id,
                     serial.productType, serial.serial
            """)
    List<ProductionOrderSerialRowView> findSerialsIssuedByOrderIds(
            @Param("orderIds") Collection<Long> orderIds
    );

    /**
     * Принято ли какое-либо изделие из перечня на склад
     * ({@code accepted_at}).
     *
     * Отметку приёмки ставит склад (BvkAcceptanceService,
     * ZnpAcceptanceService) — это событие склада на самом изделии,
     * независимое от того, каким заказом шла операция. Нужна проверке
     * удаления выпуска (ЗП): выпуск сам приёмку не проводит, но его
     * номера принимает склад, и освободить принятый номер — значит
     * вернуть в резерв изделие, уже побывавшее на складе.
     *
     * Пустой перечень вызывающий не передаёт (проверка обёрнута в
     * сервисе), поэтому {@code in :ids} здесь всегда непустой.
     */
    @Query("""
            select count(serial) > 0
            from ProductSerial serial
            where serial.id in :serialIds
              and serial.acceptedAt is not null
            """)
    boolean existsAcceptedByIdIn(
            @Param("serialIds") Collection<Long> serialIds
    );

    /**
     * Серийники, выпущенные заказом, со связями для вывода строкой.
     *
     * Отличие от findByProductionOrderId: здесь есть fetch join
     * классификатора и справочника датчиков. Нужен он для карточки
     * заказа-комплектующего, где список изделий рисуется в шаблоне, а
     * open-in-view выключен — без fetch обращение к наименованию
     * упало бы на ленивой связи вне транзакции.
     */
    @Query("""
            select serial
            from ProductSerial serial
            left join fetch serial.productClassifier classifier
            left join fetch classifier.sensorCatalog
            where serial.issuedProductionOrder.id = :productionOrderId
            order by serial.productType asc, serial.serial asc
            """)
    List<ProductSerial> findDetailsByProductionOrderId(
            @Param("productionOrderId") Long productionOrderId
    );

    /**
     * Ячейки оприходованной партии вместе с классификатором: карточка
     * партии выводит полные номера и наименования, а open-in-view
     * выключен.
     */
    @Query("""
            select serial
            from ProductSerial serial
            left join fetch serial.productClassifier classifier
            left join fetch classifier.sensorCatalog
            where serial.receivingBatch.id = :batchId
            order by serial.serial asc
            """)
    List<ProductSerial> findDetailsByReceivingBatchId(
            @Param("batchId") Long batchId
    );

    boolean existsByNumberingKeyAndSerial(
            String numberingKey,
            int serial
    );

    /**
     * Свободные серийники позиции заказа покупателя: заведённые
     * заранее, но ещё не подхваченные выпуском
     * (issued_production_order_id IS null).
     *
     * Нужны выпуску, чтобы переиспользовать заранее выданные номера
     * вместо новых: ряд датчика остаётся сквозным, а диспетчер видит
     * те же серийники и в заказе, и в заказе на производство.
     * Классификатор подтягивается fetch-join'ом: выпуск читает полный
     * номер (getFullNumber()), а open-in-view выключен.
     */
    @Query("""
            select serial
            from ProductSerial serial
            left join fetch serial.productClassifier classifier
            left join fetch classifier.sensorCatalog
            where serial.customerOrderItem.id = :customerOrderItemId
              and serial.issuedProductionOrder is null
            order by serial.serial asc
            """)
    List<ProductSerial> findFreeDetailsByCustomerOrderItemId(
            @Param("customerOrderItemId") Long customerOrderItemId
    );

    /**
     * Серийники позиции, которые ЕЩЁ можно присвоить выпуску.
     *
     * От {@link #findFreeDetailsByCustomerOrderItemId} отличается вторым
     * условием: номер не должен входить ни в один заказ-комплектующий
     * (serial_production_orders, миграция V20).
     *
     * Свободный по выпуску номер уже может быть укомплектован ЗНП: выпуск
     * и комплектование — разные связи (issued_production_order — «кем
     * выпущен», serial_production_orders — «чем укомплектован»). Без второй
     * проверки форма выпуска предлагала бы диспетчеру датчик, уже собранный
     * в ячейку, — выпуск задним числом переменил бы хозяина номера, а
     * операции ЗНП повисли бы на чужом выпуске.
     *
     * Подчинённый запрос, а не join: строка обязана остаться одной на
     * номер, иначе связь «многие к одному» продублировала бы серийник
     * столько раз, сколько ЗНП в него входит.
     */
    @Query("""
            select serial
            from ProductSerial serial
            left join fetch serial.productClassifier classifier
            left join fetch classifier.sensorCatalog
            where serial.customerOrderItem.id = :customerOrderItemId
              and not exists (
                      select holder.id
                      from ProductionOrder holder
                      where holder.id = serial.issuedProductionOrder.id
                        and holder.active = true
                  )
              and not exists (
                      select link.id
                      from SerialProductionOrder link
                      where link.serial.id = serial.id
                        and link.productionOrder.active = true
                  )
            order by serial.serial asc
            """)
    List<ProductSerial> findAssignableDetailsByCustomerOrderItemId(
            @Param("customerOrderItemId") Long customerOrderItemId
    );

    /**
     * Сколько серийников уже закреплено за позицией заказа покупателя.
     *
     * Считает по {@code customer_order_item_id} — то есть включает и номера,
     * привязанные выпуском, и те, что перенёс на СГП кладовщик: лимит строки
     * заказа обязан учитывать и тех, и других, иначе выдача с СГП
     * добавила бы к заказу лишние изделия поверх заказанного количества.
     */
    long countByCustomerOrderItem_Id(Long customerOrderItemId);

    /**
     * Присваиваемые серийники всего заказа покупателя — по позициям.
     *
     * Тот же фильтр, что у
     * {@link #findAssignableDetailsByCustomerOrderItemId}, но срез по
     * заказу: перечню состава выпуска нужны все позиции сразу, иначе на
     * каждую из них шло бы отдельное обращение к базе.
     *
     * Позиция подтянута fetch-join'ом: предпросмотр группирует строки по
     * номеру позиции, а open-in-view выключен.
     */
    @Query("""
            select serial
            from ProductSerial serial
            left join fetch serial.productClassifier classifier
            left join fetch classifier.sensorCatalog
            left join fetch serial.customerOrderItem customerItem
            where customerItem.customerOrder.id = :customerOrderId
              and not exists (
                      select holder.id
                      from ProductionOrder holder
                      where holder.id = serial.issuedProductionOrder.id
                        and holder.active = true
                  )
              and not exists (
                      select link.id
                      from SerialProductionOrder link
                      where link.serial.id = serial.id
                        and link.productionOrder.active = true
                  )
            order by customerItem.position asc, serial.serial asc
            """)
    List<ProductSerial> findAssignableDetailsByCustomerOrderId(
            @Param("customerOrderId") Long customerOrderId
    );

    /**
     * Присваиваемые выпуску номера заказа: только датчики и системы.
     *
     * Выпуск выпускает именно эти типы; приборы и ячейки — предмет
     * других заказов, и в перечне выпуска они только мешали бы
     * диспетчеру отметить чужой номер.
     *
     * Типы приходят параметром, а не вшиты в запрос: перечень живёт
     * в форме, и список типов может измениться вместе с формой.
     */
    @Query("""
            select serial
            from ProductSerial serial
            left join fetch serial.productClassifier classifier
            left join fetch classifier.sensorCatalog
            left join fetch serial.customerOrderItem customerItem
            where customerItem.customerOrder.id = :customerOrderId
              and serial.productType in :productTypes
              and not exists (
                      select holder.id
                      from ProductionOrder holder
                      where holder.id = serial.issuedProductionOrder.id
                        and holder.active = true
                  )
              and not exists (
                      select link.id
                      from SerialProductionOrder link
                      where link.serial.id = serial.id
                        and link.productionOrder.active = true
                  )
            order by customerItem.position asc, serial.serial asc
            """)
    List<ProductSerial> findAssignableReleaseDetailsByCustomerOrderId(
            @Param("customerOrderId") Long customerOrderId,
            @Param("productTypes") Collection<ProductType> productTypes
    );

    /**
     * Свободные серийники всего заказа покупателя — по позициям.
     *
     * Нужен предпросмотру состава выпуска: форма создания заказа
     * показывает диспетчеру, какие номера уже зарезервированы заказом и
     * будут переиспользованы, а какие придётся выдать заново. Номера
     * отдаются детальным запросом (open-in-view выключен, строка списка
     * печатает полный номер).
     */
    @Query("""
            select serial
            from ProductSerial serial
            left join fetch serial.productClassifier classifier
            left join fetch classifier.sensorCatalog
            where serial.customerOrderItem.customerOrder.id = :customerOrderId
              and not exists (
                      select holder.id
                      from ProductionOrder holder
                      where holder.id = serial.issuedProductionOrder.id
                        and holder.active = true
                  )
            order by serial.productClassifier.id asc, serial.serial asc
            """)
    List<ProductSerial> findFreeDetailsByCustomerOrderId(
            @Param("customerOrderId") Long customerOrderId
    );

    /**
     * Все серийники заказа покупателя — сгруппированы по позициям.
     *
     * Нужен карточке заказа: диспетчер видит, какие номера относятся
     * к каждой позиции состава. Возвращаются и резервы (номер выдан
     * заказом, выпуск ещё не создан), и подхваченные выпуском:
     * claimForRelease сохраняет customer_order_item, поэтому привязка
     * к позиции не теряется и один запрос закрывает обе стадии.
     *
     * Классификатор и позиция подтянуты fetch-join: строка карточки
     * печатает полный номер (getFullNumber() берёт код классификатора),
     * а контроллер группирует по позиции (open-in-view выключен).
     */
    @Query("""
            select serial
            from ProductSerial serial
            left join fetch serial.productClassifier classifier
            left join fetch serial.customerOrderItem customerItem
            where customerItem.customerOrder.id = :customerOrderId
            order by customerItem.position asc, serial.serial asc
            """)
    List<ProductSerial> findDetailsByCustomerOrderId(
            @Param("customerOrderId") Long customerOrderId
    );

    /**
     * Удаляет свободные серийники всех позиций заказа покупателя.
     *
     * Нужен правке заказа: состав пересоздаётся целиком, старые позиции
     * удаляются, а переиспользовать их номера нельзя — резерв привязан
     * к строке, которой больше нет. Поэтому свободные (не подхваченные
     * выпуском) номера снимаются, а под новый состав выдаются новые.
     *
     * Ряд от этого не рвётся: следующий номер считается максимумом по
     * области, а снятые резервы область отдаёт обратно.
     *
     * flushAutomatically обязателен: UPDATE/DELETE исполняются напрямую,
     * и только что сохранённые позиции обязаны попасть в БД до запроса.
     *
     * Пустой issuedProductionOrder ещё не значит «номер свободен»:
     * удаление выпуска (ProductionOrderService#delete) обнуляет эту
     * ссылку, а строку состава выпуска оставляет. Реестр поэтому
     * защищён двумя внешними ключами без ON DELETE CASCADE —
     * production_order_items.serial_id (V17) и
     * serial_movement_events.serial_id (V42), — и номер, попавший под
     * любой из них, остаётся в реестре как изделие. Условие удаления
     * обязано быть точным дополнением к
     * {@link #unlinkReleasedByCustomerOrderId}: иначе оставшаяся ссылка
     * на позицию сорвёт удаление состава тем же нарушением целостности.
     */
    @Modifying(
            flushAutomatically = true,
            clearAutomatically = true
    )
    @Query("""
            delete from ProductSerial serial
            where serial.issuedProductionOrder is null
              and serial.customerOrderItem.customerOrder.id = :customerOrderId
              and not exists (
                      select item.id
                      from ProductionOrderItem item
                      where item.serial.id = serial.id
                  )
              and not exists (
                      select event.id
                      from SerialMovementEvent event
                      where event.serialId = serial.id
                  )
            """)
    int deleteFreeByCustomerOrderId(
            @Param("customerOrderId") Long customerOrderId
    );

    /**
     * Отвязывает от позиций заказа номера, которыми уже пользуется
     * выпуск.
     *
     * Такой номер — уже не резерв диспетчера, а изделие: он стоит в
     * составе выпуска, и удалять его нельзя. Но старую позицию заказа
     * при пересоздании состава удалить нужно, а на неё ссылается
     * внешний ключ product_serials.customer_order_item_id. Связь
     * снимается: дальнейшую прослеживаемость держит строка выпуска
     * (production_order_items.customer_order_item_id), а не резерв.
     *
     * Условие обязано быть точным дополнением к
     * {@link #deleteFreeByCustomerOrderId}: номер либо удаляется вместе
     * с резервом, либо отвязывается и остаётся в реестре. Третьего
     * быть не может, иначе оставшаяся ссылка на позицию сорвёт
     * удаление состава тем же нарушением целостности.
     *
     * Вторая ветвь (есть строка выпуска) нужна из-за удаления выпуска:
     * ProductionOrderService#delete обнуляет issuedProductionOrder, но
     * строку состава оставляет, и по одному только признаку выпуска
     * такой номер выглядел бы свободным резервом. Третья ветвь —
     * отметка журнала перемещений (fk_sme_serial, V42): номер уже жил
     * своей жизнью (изолятор, ремонт), и удалять его нельзя, даже если
     * выпуск к нему больше не привязан.
     */
    @Modifying(
            flushAutomatically = true,
            clearAutomatically = true
    )
    @Query("""
            update ProductSerial serial
            set serial.customerOrderItem = null
            where serial.customerOrderItem.customerOrder.id = :customerOrderId
              and (
                      serial.issuedProductionOrder is not null
                   or exists (
                           select item.id
                           from ProductionOrderItem item
                           where item.serial.id = serial.id
                       )
                   or exists (
                           select event.id
                           from SerialMovementEvent event
                           where event.serialId = serial.id
                       )
                  )
            """)
    int unlinkReleasedByCustomerOrderId(
            @Param("customerOrderId") Long customerOrderId
    );

    /** Ячеек, оприходованных складом: номера, выпущенные приходом. */
    long countByReceivingBatchIsNotNull();

    /**
     * Сколько приборов выпущено заказом (product_type=DEVICE).
     *
     * Нужен взятию группового ЗНП на приборы в работу: серийники
     * изделия заводятся по заказанному количеству, и повторное взятие
     * обязано довыпустить только недостающие, а не удвоить ряд.
     */
    long countByIssuedProductionOrder_IdAndProductType(
            Long productionOrderId,
            ProductType productType
    );

    /**
     * Занятые серии области в диапазоне, который партия хочет занять.
     *
     * Проверка нужна при подтверждении прихода: диапазон резервируется
     * на этапе формирования партии, и если за время печати и
     * сканирования номер всё-таки попал в реестр (например, выпуск
     * создавали в другой сессии), приход нельзя закрывать молча.
     */
    @Query("""
            select serial.serial
            from ProductSerial serial
            where serial.numberingKey = :numberingKey
              and serial.serial between :firstSerial and :lastSerial
            order by serial.serial asc
            """)
    List<Integer> findSerialsInRange(
            @Param("numberingKey") String numberingKey,
            @Param("firstSerial") int firstSerial,
            @Param("lastSerial") int lastSerial
    );

    /**
     * Номер по коду классификатора и серии — то, что читается из
     * отсканированного QR: «121200022» → код 1212, серия 22.
     */
    @Query("""
            select serial
            from ProductSerial serial
            where serial.numberingKey = :numberingKey
              and serial.serial = :serial
            """)
    Optional<ProductSerial> findByNumberingKeyAndSerial(
            @Param("numberingKey") String numberingKey,
            @Param("serial") int serial
    );

    /**
     * Ячейка по коду классификатора и серии.
     *
     * Нужен комплектованию ремонтных ЗНП: изолятор отдаёт ячейку полным
     * номером (код + серия), а провести операцию можно только по
     * экземпляру из реестра — и не всякий номер изолятора в реестре
     * есть (в брак попадают номера партий прихода, ещё не внесённые в
     * product_serials), поэтому результат опциональный по смыслу.
     *
     * Отдельный запрос, а не {@link #findByNumberingKeyAndSerial}:
     * numbering_key — GENERATED-колонка, и для ячейки она равна
     * «C<классификатор>», но вычислять её в приложении значило бы
     * второй раз продублировать формулу из V27.
     */
    @Query("""
            select serial
            from ProductSerial serial
            join fetch serial.productClassifier classifier
            where classifier.code = :code
              and serial.serial = :serial
            """)
    Optional<ProductSerial> findCellByClassifierCodeAndSerial(
            @Param("code") int code,
            @Param("serial") int serial
    );

    /**
     * Статус всех серийников заказа одним запросом.
     *
     * Заказ на производство содержит по строке на каждый экземпляр
     * изделия, поэтому статус меняется пакетным UPDATE: сохранение
     * сотен сущностей по одной неоправданно.
     *
     * Реестр и позиции живут одной жизнью: позиция взята в работу —
     * номер «В работе», позиция собрана — номер «Собран».
     *
     * flushAutomatically обязателен: серийники только что созданного
     * заказа ещё могут не быть записаны, а UPDATE должен их увидеть.
     */
    @Modifying(
            flushAutomatically = true,
            clearAutomatically = true
    )
    @Query("""
            update ProductSerial serial
            set serial.status = :status
            where serial.issuedProductionOrder.id = :productionOrderId
            """)
    int updateStatusByOrderId(
            @Param("productionOrderId") Long productionOrderId,
            @Param("status") ProductSerialStatus status
    );

    /**
     * Ячейки партии вместе с контролёром, отметившим входной контроль.
     *
     * Отдельный от {@code findDetailsByReceivingBatchId}: карточке
     * входного контроля, помимо номера, нужны вид контроля, дата и
     * фамилия контролёра, а {@code open-in-view} выключен — без
     * {@code fetch} обращение к ФИО прервало бы рендеринг страницы.
     */
    @Query("""
            select serial
            from ProductSerial serial
            left join fetch serial.productClassifier classifier
            left join fetch serial.inputControlBy checker
            where serial.receivingBatch.id = :batchId
            order by serial.serial asc
            """)
    List<ProductSerial> findControlDetailsByReceivingBatchId(
            @Param("batchId") Long batchId
    );

    /**
     * Отметка входного контроля сразу для перечня ячеек.
     *
     * Прошедшими контроль помечают разом все незабракованные ячейки
     * партии: событие одно (контролёр провёл контроль), и писать его
     * каждой строкой отдельно дороже, чем одним обновлением.
     *
     * status при этом не трогается: он принадлежит производству.
     */
    @Modifying(
            flushAutomatically = true,
            clearAutomatically = true
    )
    @Query("""
            update ProductSerial serial
            set serial.inputControlType = :type,
                serial.inputControlAt = :moment,
                serial.inputControlBy = :checker
            where serial.id in :ids
            """)
    int markInputControlByIds(
            @Param("ids") java.util.Collection<Long> ids,
            @Param("type") InputControlType type,
            @Param("moment") java.time.LocalDateTime moment,
            @Param("checker") AppUser checker
    );

    /**
     * Ячейки партии для экрана приёмки на склад.
     *
     * Отличие от {@code findControlDetailsByReceivingBatchId}: кладовщику
     * нужны обе отметки маршрута — входного контроля (что ячейку
     * действительно проверяли) и приёмки (что её уже приняли), — а
     * {@code open-in-view} выключен, поэтому обе подписи читаются тем же
     * запросом.
     */
    @Query("""
            select serial
            from ProductSerial serial
            left join fetch serial.productClassifier classifier
            left join fetch serial.inputControlBy checker
            left join fetch serial.acceptedBy receiver
            where serial.receivingBatch.id = :batchId
            order by serial.serial asc
            """)
    List<ProductSerial> findAcceptanceDetailsByReceivingBatchId(
            @Param("batchId") Long batchId
    );

    /**
     * Свободный остаток склада полуфабрикатов — список для
     * комплектования подсборок.
     *
     * Ячейка считается лежащей на складе и готовой к использованию,
     * когда отмечена приёмкой (acceptedAt IS NOT NULL) И готовой
     * ячейкой (cellReadyAt IS NOT NULL) — миграция V75 разделяет
     * «лежит на складе» и «готовая ячейка». Без cellReadyAt позиция
     * остаётся подсборкой, и её нельзя использовать в комплектовании.
     *
     * NOT EXISTS по матрице комплектования (V20) обязателен: внесённая
     * в ЗНП ячейка проведена в производство и с полок снята, поэтому
     * второй раз она выдана быть не может. Без этого условия кладовщик
     * видел бы в доступных те же номера, что уже оформлены в другом
     * заказе, и провёл бы одну подсборку дважды.
     *
     * Связь считается только по активным заказам: снятый с работы или
     * отменённый заказ деактивируется и обязан вернуть ячейку на склад,
     * иначе заказ, которого больше нет, держал бы номер занятым.
     *
     * Закрытый заказ (status = DONE) тоже не держит номер: групповой ЗНП,
     * состав которого принят на склад, завершил работу, и ячейка должна
     * мочь войти в следующий ЗНП на комплектование.
     *
     * Внесённые в конкретный ЗНП ячейки читаются не отсюда, а прямо из
     * матрицы этого заказа (см. SerialProductionOrderRepository
     * .findByProductionOrderId): перечню склада они уже не принадлежат.
     *
     * Классификатор подтянут fetch-join'ом: шаблон печатает полный
     * номер и наименование изделия, а open-in-view выключен — без
     * fetch обращение к наименованию упало бы на ленивой связи.
     */
    @Query("""
            select serial
            from ProductSerial serial
            left join fetch serial.productClassifier classifier
            left join fetch classifier.sensorCatalog
            where serial.acceptedAt is not null
              and serial.cellReadyAt is not null
              and not exists (
                    select 1
                    from SerialProductionOrder link
                    join link.productionOrder ord
                    where link.serial.id = serial.id
                      and ord.active = true
                      and ord.status <>
                          ru.company.production.entity.ProductionOrderStatus.DONE
              )
            order by serial.productClassifier.code asc,
                     serial.serial asc
            """)
    List<ProductSerial> findFreeOnWarehouse();

    /**
     * Подсборки, дошедшие до склада и ещё не ставшие ячейками:
     * перечень для приёмки группового ЗНП «из подсборок» (V72).
     *
     * Граница V75 — отметка готовности (cellReadyAt IS NULL): позиция
     * остаётся подсборкой, пока склад не отметил её готовой ячейкой,
     * и приёмка по заказу — тот самый шаг, который переводит её в
     * статус ячейки. В перечень попадают и непринятые после БВК
     * (acceptedAt пуст), и принятые без галочки готовности.
     *
     * До склада позиция дошла, если её принял склад или хотя бы
     * проверило бюро входного контроля ({@code inputControlAt}).
     * Оприходованную, но не проверенную и не принятую позицию в
     * перечень брать нельзя: она ещё на этапе входного контроля,
     * на полке не лежит и в реестре наличия
     * ({@link #findWarehouseStock}) не числится. Пустить её в
     * комплектование значило бы вложить в заказ изделие, которое
     * никто не проверял, и развести два экрана склада: реестр её не
     * показывает, а ЗНП её принимает.
     *
     * NOT EXISTS по матрице комплектования (V20) обязателен: подсборку,
     * внесённую в другой заказ, принять вторично нельзя, иначе один
     * номер попал бы в два заказа.
     *
     * Закрытый заказ (status = DONE) тоже не держит номер: групповой ЗНП
     * завершил работу, и подсборка должна мочь войти в следующий ЗНП.
     *
     * Классификатор подтянут fetch-join'ом: строка перечня печатает
     * полный номер и наименование, а open-in-view выключен.
     */
    @Query("""
            select serial
            from ProductSerial serial
            left join fetch serial.productClassifier classifier
            left join fetch serial.receivingBatch
            where serial.productType =
                  ru.company.production.entity.ProductType.CELL
              and serial.cellReadyAt is null
              and (serial.acceptedAt is not null
                   or serial.inputControlAt is not null)
              and not exists (
                    select 1
                    from SerialProductionOrder link
                    join link.productionOrder ord
                    where link.serial.id = serial.id
                      and ord.active = true
                      and ord.status <>
                          ru.company.production.entity.ProductionOrderStatus.DONE
              )
            order by classifier.code asc, serial.serial asc
            """)
    List<ProductSerial> findUnacceptedCells();

    /**
     * Позиции, прошедшие входной контроль, но не принятые складом:
     * перечень экрана возврата в изолятор брака.
     *
     * Это «зависший» участок маршрута: бюро проверку закрыло и ячейку
     * не забраковало, а склад её так и не принял — на полке она не
     * лежит, в реестре наличия
     * ({@link #findWarehouseStock}) не числится и в комплектование не
     * попадает. Бюро обязано видеть такие позиции и иметь возможность
     * вернуть их в изолятор, иначе номер висел бы между двумя
     * разделами, и ни один из них за него не отвечал.
     *
     * Отбор {@code inputControlAt is not null} обязателен: оприходованную,
     * но не проверенную позицию возвращать в изолятор нельзя — она ещё
     * на этапе входного контроля, и решение по ней даёт карточка
     * проверки, а не этот экран.
     *
     * Фильтры дают подстроку приходного ордера, подстроку поставщика и
     * изделие: позиций за квартал сотни, и без отбора по поступлению
     * список читался бы как поиск вслепую. Пустое значение снимает
     * условие — экран открывают и без отбора.
     *
     * Классификатор и партию подтягивают fetch-join'ом: строка перечня
     * печатает полный номер, изделие, поставщика и приходный ордер, а
     * open-in-view выключен.
     */
    @Query("""
            select serial
            from ProductSerial serial
            left join fetch serial.productClassifier classifier
            left join fetch serial.receivingBatch batch
            where serial.productType =
                  ru.company.production.entity.ProductType.CELL
              and serial.inputControlAt is not null
              and serial.acceptedAt is null
              and (:incomingOrder is null
                   or lower(batch.incomingOrderNumber)
                           like concat('%', :incomingOrder, '%'))
              and (:supplier is null
                   or lower(batch.supplierName)
                           like concat('%', :supplier, '%'))
              and (:classifierId is null or classifier.id = :classifierId)
            order by classifier.code asc, serial.serial asc
            """)
    List<ProductSerial> findCheckedNotAccepted(
            @Param("incomingOrder") String incomingOrder,
            @Param("supplier") String supplier,
            @Param("classifierId") Long classifierId
    );

    /**
     * Сколько позиций прошло контроль, но не принято складом —
     * счётчик пункта «Возврат в изолятор» в меню бюро.
     *
     * Считается тем же условием, что перечень
     * ({@link #findCheckedNotAccepted}): цифра обязана равняться
     * числу строк экрана, иначе контролёр шёл бы по счётчику туда,
     * где отбирать уже нечего.
     */
    @Query("""
            select count(serial.id)
            from ProductSerial serial
            where serial.productType =
                  ru.company.production.entity.ProductType.CELL
              and serial.inputControlAt is not null
              and serial.acceptedAt is null
            """)
    long countCheckedNotAccepted();

    /**
     * Приёмка на склад сразу для перечня ячеек.
     *
     * Событие одно — кладовщик принял партию, — поэтому отметку ставят
     * одним обновлением. Статусы контроля и производства при этом не
     * трогают: у каждого свой хозяин.
     */
    @Modifying(
            flushAutomatically = true,
            clearAutomatically = true
    )
    @Query("""
            update ProductSerial serial
            set serial.acceptedAt = :moment,
                serial.acceptedBy = :receiver
            where serial.id in :ids
            """)
    int markAcceptedByIds(
            @Param("ids") java.util.Collection<Long> ids,
            @Param("moment") java.time.LocalDateTime moment,
            @Param("receiver") AppUser receiver
    );

    /**
     * Отметить позиции готовыми ячейками (V75).
     *
     * Принятые позиции (accepted_at) остаются подсборками, пока
     * кладовщик не подтвердит их готовность. Эта отметка ставит
     * cell_ready_at и cell_ready_by, переводя позицию в статус
     * «готовая ячейка» — выход в комплектование, изолятор и отчёты.
     */
    @Modifying(
            flushAutomatically = true,
            clearAutomatically = true
    )
    @Query("""
            update ProductSerial serial
            set serial.cellReadyAt = :moment,
                serial.cellReadyBy = :receiver
            where serial.id in :ids
            """)
    int markCellReadyByIds(
            @Param("ids") java.util.Collection<Long> ids,
            @Param("moment") java.time.LocalDateTime moment,
            @Param("receiver") AppUser receiver
    );

    /**
     * Свободные серийники изделия в позициях заказов покупателя.
     *
     * Отбор кандидатов на привязку дерева ЗНП идёт от заказа
     * покупателя, а не от выпуска: заказ покупателя не имеет
     * головного заказа на производство, а его серийники выдаются
     * позициям сразу на этапе заказа (issued_production_order_id
     * пуст), поэтому искать их надо по позиции заказа.
     *
     * Свободен тот серийник, который не выпущен и не вошёл ни в один
     * ЗНП: одна комплектовочная операция впускает один заказ.
     * Отбор идёт по классификатору изделия, по роду датчика и —
     * если в дереве есть система — по классификатору системы.
     *
     * Номер не держат и снятые с работы, и отменённые заказы: их
     * удаление обязано вернуть номер в резерв, иначе отвязанная пара
     * оставалась бы занятой навсегда, а счётчик свободных пар не
     * возвращался бы к прежнему числу.
     *
     * Держатель номера ищется подчинённым запросом, а не через
     * «issuedProductionOrder is null or issuedProductionOrder.active
     * = false»: путь к связи внутри {@code or} Hibernate разворачивает
     * в соединение, и проверка «не выпущен» перестаёт находить
     * свободные номера — отбор отдавал бы пустой список.
     *
     * Классификатор, позиция и заказ подтянуты fetch-join'ами:
     * страница привязки печатает полный номер изделия
     * (getFullNumber()), а open-in-view выключен.
     */
    @Query("""
            select serial
            from ProductSerial serial
            left join fetch serial.productClassifier classifier
            left join fetch classifier.sensorCatalog
            left join fetch serial.customerOrderItem item
            left join fetch item.customerOrder customerOrder
            where serial.customerOrderItem is not null
              and not exists (
                    select holder.id
                    from ProductionOrder holder
                    where holder.id = serial.issuedProductionOrder.id
                      and holder.active = true
                      and holder.status <>
                          ru.company.production.entity.ProductionOrderStatus.CANCELLED
                  )
              and not exists (
                    select link.id
                    from SerialProductionOrder link
                    join link.productionOrder linkOrder
                    where link.serial = serial
                      and linkOrder.active = true
                      and linkOrder.status <>
                          ru.company.production.entity.ProductionOrderStatus.CANCELLED
                  )
              and (
                    serial.productClassifier.id = :classifierId
                 or (:sensorClassId is not null
                     and serial.sensorCatalog.id = :sensorClassId)
                 or (:systemClassId is not null
                     and serial.productClassifier.id = :systemClassId)
                  )
            order by customerOrder.number asc,
                     item.position asc,
                     serial.serial asc
            """)
    List<ProductSerial> findFreeSerialsOfProductInCustomerOrders(
            @Param("classifierId") Long classifierId,
            @Param("sensorClassId") Long sensorClassId,
            @Param("systemClassId") Long systemClassId
    );

    /**
     * Свободные серийники типа SENSOR в заказах покупателя.
     *
     * Используется при разборе дерева выгрузки: если конкретный
     * классификатор датчика не найден среди свободных серийников,
     * но есть другие свободные датчики того же типа — их нужно
     * найти для привязки. Это позволяет привязывать ЗНП к любым
     * свободным датчикам, а не только к конкретному классификатору.
     */
    @Query("""
            select serial
            from ProductSerial serial
            left join fetch serial.productClassifier classifier
            left join fetch classifier.sensorCatalog
            left join fetch serial.customerOrderItem item
            left join fetch item.customerOrder customerOrder
            where serial.customerOrderItem is not null
              and serial.productType = ru.company.production.entity.ProductType.SENSOR
              and not exists (
                    select holder.id
                    from ProductionOrder holder
                    where holder.id = serial.issuedProductionOrder.id
                      and holder.active = true
                      and holder.status <>
                          ru.company.production.entity.ProductionOrderStatus.CANCELLED
                  )
              and not exists (
                    select link.id
                    from SerialProductionOrder link
                    join link.productionOrder linkOrder
                    where link.serial = serial
                      and linkOrder.active = true
                      and linkOrder.status <>
                          ru.company.production.entity.ProductionOrderStatus.CANCELLED
                  )
            order by customerOrder.number asc,
                     item.position asc,
                     serial.serial asc
            """)
    List<ProductSerial> findFreeSensorSerialsInCustomerOrders();

    /**
     * Свободные серийники типа SYSTEM в заказах покупателя.
     *
     * Используется при разборе дерева выгрузки: если конкретная
     * система не найдена среди свободных серийников заказа (например,
     * из-за отличия productType), но в заказе она есть — добираем её
     * из всех свободных систем.
     */
    @Query("""
            select serial
            from ProductSerial serial
            left join fetch serial.productClassifier classifier
            left join fetch serial.customerOrderItem item
            left join fetch item.customerOrder customerOrder
            where serial.customerOrderItem is not null
              and serial.productType = ru.company.production.entity.ProductType.SYSTEM
              and not exists (
                    select holder.id
                    from ProductionOrder holder
                    where holder.id = serial.issuedProductionOrder.id
                      and holder.active = true
                      and holder.status <>
                          ru.company.production.entity.ProductionOrderStatus.CANCELLED
                  )
              and not exists (
                    select link.id
                    from SerialProductionOrder link
                    join link.productionOrder linkOrder
                    where link.serial = serial
                      and linkOrder.active = true
                      and linkOrder.status <>
                          ru.company.production.entity.ProductionOrderStatus.CANCELLED
                  )
            order by customerOrder.number asc,
                     item.position asc,
                     serial.serial asc
            """)
    List<ProductSerial> findFreeSystemSerialsInCustomerOrders();

    /**
     * Заказы покупателя, где есть свободная система И свободный датчик.
     *
     * Возвращает ID заказов. Дедупликация и сортировка — на стороне
     * вызывающего кода (DISTINCT + ORDER BY по не-SELECT колонке
     * несовместимы в MySQL).
     */
    @Query("""
            select customerOrder.id
            from ProductSerial serial
            join serial.customerOrderItem item
            join item.customerOrder customerOrder
            where serial.customerOrderItem is not null
              and exists (
                    select 1
                    from ProductSerial sys
                    join sys.customerOrderItem sysItem
                    join sysItem.customerOrder sysOrder
                    where sysOrder.id = customerOrder.id
                      and sys.productClassifier.id = :systemClassId
                      and not exists (
                          select holder.id
                          from ProductionOrder holder
                          where holder.id = sys.issuedProductionOrder.id
                            and holder.active = true
                            and holder.status <>
                                ru.company.production.entity.ProductionOrderStatus.CANCELLED
                      )
                      and not exists (
                          select link.id
                          from SerialProductionOrder link
                          join link.productionOrder linkOrder
                          where link.serial = sys
                            and linkOrder.active = true
                            and linkOrder.status <>
                                ru.company.production.entity.ProductionOrderStatus.CANCELLED
                      )
                  )
              and exists (
                    select 1
                    from ProductSerial sensor
                    join sensor.customerOrderItem sensorItem
                    join sensorItem.customerOrder sensorOrder
                    where sensorOrder.id = customerOrder.id
                      and (
                            sensor.productClassifier.id = :sensorClassId
                         or (:sensorClassId is not null
                             and sensor.sensorCatalog.id = :sensorClassId)
                          )
                      and not exists (
                          select holder.id
                          from ProductionOrder holder
                          where holder.id = sensor.issuedProductionOrder.id
                            and holder.active = true
                            and holder.status <>
                                ru.company.production.entity.ProductionOrderStatus.CANCELLED
                      )
                      and not exists (
                          select link.id
                          from SerialProductionOrder link
                          join link.productionOrder linkOrder
                          where link.serial = sensor
                            and linkOrder.active = true
                            and linkOrder.status <>
                                ru.company.production.entity.ProductionOrderStatus.CANCELLED
                      )
                  )
            """)
    List<Long> findCustomerOrdersWithFreeSystemAndSensor(
            @Param("systemClassId") Long systemClassId,
            @Param("sensorClassId") Long sensorClassId
    );

    /**
     * Строка глобального поиска среди серийных номеров.
     *
     * Тип и статус отдаются перечислениями, как в
     * {@link ClassifierSearchView}: строку читает JPQL-проекция, и
     * конвертировать строку БД в enum вручную незачем.
     *
     * Приходный ордер и ЗНП приходят вместе с номером: по ним строку
     * выдачи и находят, и она обязана показать, чем именно нашёлся
     * экземпляр.
     */
    interface SerialSearchView {

        Long getId();

        Integer getClassifierCode();

        String getClassifierName();

        String getSensorClassName();

        ProductType getProductType();

        Integer getSerial();

        String getZnpNumber();

        String getIncomingOrderNumber();

        ProductSerialStatus getStatus();
    }

    /**
     * Поиск серийных номеров по полному номеру, ЗНП или приходному
     * ордеру партии.
     *
     * Полный номер в базе не хранится: он складывается из кода
     * классификатора и пятизначной серии (V17), поэтому собирается
     * арифметически — code * 100000 + serial. Для кода 1212 и серии 22
     * это 121200022, то есть ровно то, что печатает
     * ProductSerial#getFullNumber(): пять знаков серии уже «зашиты» в
     * множителе, и дополнять номер нулями в запросе не нужно.
     *
     * Ордер берётся левым join: у номеров выпуска связи с партией нет,
     * и внутренний join отбросил бы их из выдачи.
     */
    @Query("""
            select
                serial.id            as id,
                classifier.code      as classifierCode,
                classifier.name      as classifierName,
                sensor.name          as sensorClassName,
                serial.productType   as productType,
                serial.serial        as serial,
                serial.znpNumber     as znpNumber,
                batch.incomingOrderNumber as incomingOrderNumber,
                serial.status        as status
            from ProductSerial serial
            join serial.productClassifier classifier
            left join classifier.sensorCatalog sensor
            left join serial.receivingBatch batch
            where cast(classifier.code * 100000 + serial.serial as string)
                      like concat('%', :term, '%')
               or lower(serial.znpNumber)
                      like lower(concat('%', :term, '%'))
               or lower(batch.incomingOrderNumber)
                      like lower(concat('%', :term, '%'))
            order by classifier.code asc, serial.serial asc
            """)
    List<SerialSearchView> search(
            @Param("term") String term,
            Pageable pageable
    );

    /**
     * Серийный номер со всеми связями для сводки поиска.
     *
     * Сводка печатает заказ, позицию заказа покупателя, приходный
     * ордер и обе отметки маршрута (контроль, приёмка), а
     * open-in-view выключен: без fetch-join'ов каждая из этих ссылок
     * оборвалась бы на ленивой загрузке.
     */
    @Query("""
            select serial
            from ProductSerial serial
            left join fetch serial.productClassifier classifier
            left join fetch classifier.sensorCatalog
            left join fetch serial.issuedProductionOrder
            left join fetch serial.customerOrderItem customerItem
            left join fetch customerItem.customerOrder
            left join fetch serial.receivingBatch
            left join fetch serial.inputControlBy
            left join fetch serial.acceptedBy
            where serial.id = :id
            """)
    Optional<ProductSerial> findDetailedById(@Param("id") Long id);

    /**
     * Серийники по полным номерам: для приёмки склада.
     *
     * Полный номер разбивается на код (первые 4 символа) и серию
     * (остальные 5), затем ищется по арифметике — тот же метод, что
     * и в глобальном поиске (V17).
     */
    @Query("""
            select serial
            from ProductSerial serial
            join fetch serial.productClassifier classifier
            where cast(classifier.code * 100000 + serial.serial as string)
                   in :fullNumbers
            """)
    List<ProductSerial> findDetailsByFullNumbers(
            @Param("fullNumbers") Collection<String> fullNumbers
    );

    /*
     * ============================================================
     * Наличие на складе полуфабрикатов
     * ============================================================
     *
     * Реестр склада — это номера рода «Ячейка»: склад получает их
     * приходом (cell_receiving_batches), и именно они лежат на полках.
     * Принятая складом позиция — ячейка, непринятая — подсборка
     * (см. QuarantineCellKind), поэтому различие видов выводят из
     * accepted_at, а не заводят второй признак.
     *
     * Скалярная проекция, а не сущности: экран перечисляет сотни
     * позиций и печатает номер, изделие, контрагента и даты, — fetch
     * join ради этого тянул бы за собой классификатор, справочник
     * датчиков, партию и двоих сотрудников.
     */

    /**
     * Позиции склада полуфабрикатов — реестр наличия.
     *
     * Отбор целиком задан параметрами, а не набором методов: экран
     * фильтруют по виду, изделию, контрагенту и интервалу дат, и
     * отдельный запрос на каждую комбинацию означал бы, что эти
     * комбинации разъедутся по правилам отбора.
     *
     * Дата поступления считается одной формулой на весь запрос —
     * приёмка склада, иначе подтверждение прихода, иначе дата партии,
     * иначе выдача номера. И фильтр интервала, и сортировка по ней
     * обязаны опираться на одно и то же выражение: иначе отсортированные
     * «по поступлению» строки не совпали бы с отобранными по датам.
     *
     * Написание контрагента сравнивается по нормализованной строке
     * (тот же приём, что у сводки поставщиков): поставщик в партии —
     * свободный текст, и «Компонент » с пробелом — тот же контрагент.
     *
     * Граница «лежит на складе» держится по отметке приёмки позиции
     * ({@code serial.acceptedAt}), а не по факту прихода: приходную
     * позицию, которую склад ещё не принял, на полке нет — она либо
     * ещё не вернулась от БВК (этап входного контроля), либо осталась
     * в изоляторе брака и возвращена поставщику. Такие номера из
     * реестра исключены: кладовщик считает на нём остаток, и позиция,
     * которой физически нет на складе, удваивала бы ему картину.
     *
     * Порядок по умолчанию — изделие, затем номер: реестр читают как
     * перечень полок, и он обязан оставаться предсказуемым от
     * открытия к открытию, пока пользователь не выбрал сортировку.
     */
    @Query("""
            select
                serial.id                  as id,
                classifier.id              as classifierId,
                classifier.code            as classifierCode,
                classifier.name            as classifierName,
                sensor.name                as sensorClassName,
                serial.productType         as productType,
                serial.serial              as serial,
                serial.status              as status,
                serial.znpNumber           as znpNumber,
                batch.id                   as batchId,
                batch.supplierName         as supplierName,
                batch.incomingOrderNumber  as incomingOrderNumber,
                batch.changeNumber         as changeNumber,
                batch.quantity             as batchQuantity,
                batch.confirmedAt          as confirmedAt,
                batch.acceptedAt           as batchAcceptedAt,
                batch.cellReadyAt          as batchCellReadyAt,
                serial.acceptedAt          as acceptedAt,
                serial.cellReadyAt         as cellReadyAt,
                serial.issuedAt            as issuedAt,
                coalesce(
                    serial.acceptedAt,
                    batch.confirmedAt,
                    batch.createdAt,
                    serial.issuedAt
                )                          as receivedAt
            from ProductSerial serial
            join serial.productClassifier classifier
            left join classifier.sensorCatalog sensor
            left join serial.receivingBatch batch
            where serial.productType =
                  ru.company.production.entity.ProductType.CELL
              and (serial.acceptedAt is not null
                   or serial.receivingBatch is null)
              and (:kind is null
                   or (:kind = 'CELL' and serial.cellReadyAt is not null)
                   or (:kind = 'SUBASSEMBLY' and serial.cellReadyAt is null))
              and (:classifierId is null or classifier.id = :classifierId)
              and (:supplierKey is null
                   or lower(trim(batch.supplierName)) = :supplierKey)
              and (:from is null
                   or coalesce(
                          serial.acceptedAt,
                          batch.confirmedAt,
                          batch.createdAt,
                          serial.issuedAt
                      ) >= :from)
              and (:to is null
                   or coalesce(
                          serial.acceptedAt,
                          batch.confirmedAt,
                          batch.createdAt,
                          serial.issuedAt
                      ) < :to)
            order by classifier.code asc, serial.serial asc
            """)
    List<WarehouseStockProjection> findWarehouseStock(
            @Param("kind") String kind,
            @Param("classifierId") Long classifierId,
            @Param("supplierKey") String supplierKey,
            @Param("from") java.time.LocalDateTime from,
            @Param("to") java.time.LocalDateTime to
    );

    /*
     * ============================================================
     * Инвентаризация склада: позиции, внесённые предыдущей версией
     * ============================================================
     *
     * Перечень вносителен по виду изделия и, необязательно, по
     * классификатору: экран инвентаризации открывают и по всему
     * складу, и по конкретному изделию, а фильтр по дате и автору
     * не нужен — перечень и так короткий.
     *
     * Классификатор и автор подтягиваются fetch-join'ом: строка
     * перечня печатает номер и подпись, а open-in-view выключен.
     */

    /**
     * Позиции, внесённые при инвентаризации склада (V133).
     *
     * {@code cellReady}: true — только готовые ячейки, false — только
     * подсборки, null — без различия (приборы). Границу между ячейкой
     * и подсборкой задаёт отметка готовности cell_ready_at (V75), как
     * и в реестре наличия.
     */
    @Query("""
            select serial
            from ProductSerial serial
            join fetch serial.productClassifier classifier
            left join fetch serial.inventoryBy
            where serial.inventoryAt is not null
              and serial.productType = :productType
              and (:classifierId is null or classifier.id = :classifierId)
              and (:cellReady is null
                   or (:cellReady = true and serial.cellReadyAt is not null)
                   or (:cellReady = false and serial.cellReadyAt is null))
            order by classifier.code asc, serial.serial asc
            """)
    List<ProductSerial> findInventorized(
            @Param("productType") ru.company.production.entity.ProductType productType,
            @Param("classifierId") Long classifierId,
            @Param("cellReady") Boolean cellReady
    );

    /** Сколько позиций уже внесено при инвентаризации по изделию. */
    @Query("""
            select count(serial.id)
            from ProductSerial serial
            where serial.inventoryAt is not null
              and serial.productType = :productType
              and serial.productClassifier.id = :classifierId
              and (:cellReady is null
                   or (:cellReady = true and serial.cellReadyAt is not null)
                   or (:cellReady = false and serial.cellReadyAt is null))
            """)
    long countInventorized(
            @Param("productType") ru.company.production.entity.ProductType productType,
            @Param("classifierId") Long classifierId,
            @Param("cellReady") Boolean cellReady
    );

    /**
     * Изделия, позиции которых лежат на складе, — опции фильтра.
     *
     * Список берут из реестра склада, а не из справочника классификаторов
     * целиком: тот же приём, что у фильтра изолятора, — иначе выпадающий
     * список на сотни наименований читался бы как поиск вслепую.
     */
    @Query("""
            select distinct
                   classifier.id       as id,
                   classifier.code     as code,
                   classifier.name     as name,
                   sensor.name         as sensorName
            from ProductSerial serial
            join serial.productClassifier classifier
            left join classifier.sensorCatalog sensor
            where serial.productType =
                  ru.company.production.entity.ProductType.CELL
            order by classifier.code asc
            """)
    List<WarehouseStockClassifierOption> findWarehouseStockClassifiers();

    /**
     * Написания контрагентов складских приходов — опции фильтра.
     *
     * Группировка по нормализованному написанию, показ — любым из
     * встреченных написаний в исходном регистре: тот же приём, что у
     * сводки поставщиков. Порядок задаёт вызывающий сервис по-русски:
     * сортировка по агрегатной функции в JPQL зависит от диалекта, а
     * порядок списка поставщик обязан видеть привычный.
     */
    @Query("""
            select
                lower(trim(batch.supplierName)) as supplierKey,
                min(batch.supplierName)         as displayName
            from CellReceivingBatch batch
            group by lower(trim(batch.supplierName))
            """)
    List<WarehouseStockSupplierOption> findWarehouseStockSuppliers();

    /**
     * Строка реестра наличия: изделие, приход и даты одной позиции.
     *
     * Тип держится перечислением, как в {@link SerialSearchView}:
     * Spring Data проецирует алиасы JPQL на геттеры по имени, и
     * конвертировать строку БД в enum вручную незачем.
     */
    interface WarehouseStockProjection {

        Long getId();

        Long getClassifierId();

        Integer getClassifierCode();

        String getClassifierName();

        String getSensorClassName();

        ProductType getProductType();

        Integer getSerial();

        ProductSerialStatus getStatus();

        String getZnpNumber();

        Long getBatchId();

        String getSupplierName();

        String getIncomingOrderNumber();

        String getChangeNumber();

        Integer getBatchQuantity();

        java.time.LocalDateTime getConfirmedAt();

        java.time.LocalDateTime getBatchAcceptedAt();

        java.time.LocalDateTime getBatchCellReadyAt();

        java.time.LocalDateTime getAcceptedAt();

        java.time.LocalDateTime getCellReadyAt();

        java.time.LocalDateTime getIssuedAt();

        java.time.LocalDateTime getReceivedAt();
    }

    /** Опция фильтра «изделие»: классификатор позиции склада. */
    interface WarehouseStockClassifierOption {

        Long getId();

        Integer getCode();

        String getName();

        String getSensorName();
    }

    /** Опции фильтра «контрагент»: нормализованное написание и подпись. */
    interface WarehouseStockSupplierOption {

        String getSupplierKey();

        String getDisplayName();
    }

    /*
     * ============================================================
     * Перемещение ячеек и приборов на склад ГП (СГП)
     * ============================================================
     */

    /**
     * Свободные позиции склада полуфабрикатов, которые можно переместить
     * на СГП: готовые принятые ячейки и принятые приборы, ещё не вошедшие
     * в заказ покупателя и уже не лежащие на СГП.
     *
     * Ячейка обязана быть принятой складом И готовой (cellReadyAt):
     * подсборка, ещё не ставшая ячейкой, отдельной единицей отгрузки не
     * является. Прибор достаточно принять (acceptedAt) — он готовая
     * единица с момента приёмки. Отдельная отгрузка ячейки — тот случай,
     * когда она идёт наряду с приборами и датчиками, а не вкладывается в
     * них (см. SgpStockService).
     *
     * Позиции, уже оформленные в заказ покупателя (customerOrderItem), с
     * перечня сняты: они ушли в состав ЗП минуя СГП. Уже лежащие на СГП
     * (активная строка sgp_stock_items) не дублируются — перемещение
     * повторное не требуется.
     */
    @Query("""
            select
                serial.id            as id,
                serial.productType   as productType,
                serial.serial        as serial,
                classifier.id        as classifierId,
                classifier.code      as classifierCode,
                classifier.name      as classifierName
            from ProductSerial serial
            join serial.productClassifier classifier
            where serial.customerOrderItem is null
              and (
                    (serial.productType =
                          ru.company.production.entity.ProductType.CELL
                     and serial.acceptedAt is not null
                     and serial.cellReadyAt is not null)
                 or (serial.productType =
                          ru.company.production.entity.ProductType.DEVICE
                     and serial.acceptedAt is not null)
              )
              and not exists (
                    select sgp.id
                    from SgpStockItem sgp
                    where sgp.serialId = serial.id
                      and sgp.removedAt is null
              )
            order by classifier.code asc, serial.serial asc
            """)
    List<SgpTransferProjection> findSgpTransferCandidates();

    /**
     * Строка перечня «Перемещение на СГП»: позиция склада, годная к
     * перемещению. Полный номер собирает сервис (код классификатора и
     * серия), поэтому здесь только слагаемые номера.
     */
    interface SgpTransferProjection {

        Long getId();

        ProductType getProductType();

        Integer getSerial();

        Long getClassifierId();

        Integer getClassifierCode();

        String getClassifierName();
    }

    /*
     * ============================================================
     * Жёсткое удаление заказа и откат прихода
     * (раздел «Очистка данных»)
     * ============================================================
     */

    /**
     * Серийники сразу нескольких заказов — состав вложенных ЗНП за
     * один запрос.
     *
     * Выпуск удаляется вместе со всеми вложенными заказами, и номера
     * каждого из них входят в тот же перечень; запрос на заказ дал бы
     * N обращений к базе на экране предпросмотра.
     */
    @Query("""
            select serial
            from ProductSerial serial
            where serial.issuedProductionOrder.id in :productionOrderIds
            order by serial.productType asc, serial.serial asc
            """)
    List<ProductSerial> findByProductionOrderIds(
            @Param("productionOrderIds") java.util.Collection<Long> productionOrderIds
    );

    /**
     * Приборы заказов — те же строки, что и состав ячеек, но из
     * выпущенных серийников DEVICE.
     *
     * Единица плана «Группового ЗНП на приборы» — прибор, а не ячейка:
     * цех подписывает экземпляр маршрута номером изделия, поэтому там,
     * где групповой заказ на ячейки читает матрицу комплектования, заказ
     * на приборы читает этот перечень. Форма проекции совпадает с
     * {@link AttachedCellView} намеренно: сборщик перечня подставляет
     * номер и наименование одним и тем же кодом, различая лишь источник.
     *
     * Порядок — по заказу, затем серии: экземпляр плана с номером i
     * получает i-й выпущенный прибор, тот же принцип сопоставления, что
     * у ячеек по моменту внесения.
     */
    @Query("""
            select
                ord.id as orderId,
                serialRow.id as serialId,
                classifier.code as classifierCode,
                serialRow.serial as serial,
                classifier.name as classifierName,
                sensor.name as sensorName
            from ProductSerial serialRow
            join serialRow.issuedProductionOrder ord
            join serialRow.productClassifier classifier
            left join classifier.sensorCatalog sensor
            where ord.id in :orderIds
              and ord.active = true
              and serialRow.productType =
                  ru.company.production.entity.ProductType.DEVICE
            order by ord.id asc, serialRow.serial asc
            """)
    List<AttachedCellView> findDevicesByOrderIds(
            @Param("orderIds") java.util.Collection<Long> orderIds
    );

    /**
     * Снимает ссылку на удаляемый заказ, оставляя номера в реестре.
     *
     * Второй из двух возможных исходов: раздел умеет и удалить номер
     * (ряд нумерации освобождается), и оставить изделие, отвязав его
     * от заказа. Выбор делает администратор, и оба варианта обязаны
     * быть выполнимы — иначе «удалить заказ, не трогая реестр»
     * упиралось бы во внешний ключ.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update ProductSerial serial
            set serial.issuedProductionOrder = null
            where serial.issuedProductionOrder.id = :productionOrderId
            """)
    int detachProductionOrder(
            @Param("productionOrderId") Long productionOrderId
    );

    /** Снимает номера откатываемой партии с прихода, реестр сохраняя. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update ProductSerial serial
            set serial.receivingBatch = null
            where serial.receivingBatch.id = :receivingBatchId
            """)
    int detachReceivingBatch(
            @Param("receivingBatchId") Long receivingBatchId
    );

    /** Удаляет номера партии из реестра — ряд нумерации освобождается. */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            delete from ProductSerial serial
            where serial.receivingBatch.id = :receivingBatchId
            """)
    int deleteAllByReceivingBatchId(
            @Param("receivingBatchId") Long receivingBatchId
    );

    /*
     * ============================================================
     * Поиск серийного номера по наводкам (повреждённая этикетка)
     * ============================================================
     *
     * Раздел отвечает на вопрос «какой это номер?», когда QR-этикетку
     * на ячейке или подсборке прочесть нельзя. Условия отбора — не
     * реквизиты позиции, а наводки человека: что помнят о изделии, на
     * какой операции его нашли и что он успел пройти.
     *
     * Скалярная проекция, как у реестра наличия: экран печатает номер,
     * изделие, статус и отметки маршрута, — fetch join ради этого тянул
     * бы классификатор, справочник датчиков, партию, заказ и троих
     * сотрудников.
     *
     * Пройдённые операции в этот запрос НЕ входят: их перечень
     * динамический, а JPQL не умеет «номер обязан иметь все N пар»
     * параметром-списком. Операцию, на которой позицию нашли, запрос
     * проверяет через exists — условие одиночное;多选 же считает сервис
     * по пакетной выборке маршрута (см. findSerialOperations).
     */

    /**
     * Номера по текстовым наводкам и одиночному условию операции.
     *
     * Все параметры необязательны: пустой снимает условие, а не
     * отбрасывает строки, — экран открывают с одним известным
     * признаком и добавляют наводки по мере надобности.
     *
     * Текст ищется по подстроке: человек помнит номер и наименование
     * частично, а не целиком. Полный номер при этом собирается
     * арифметически (код * 100000 + серия) — тем же приёмом, что
     * глобальный поиск (V17).
     *
     * Граница «позиция ещё на складе» здесь НЕ ставится: повреждённую
     * этикетку читают и на позиции, уехавшей в цех, и в orders, и в
     * изоляторе, — иначе поиск молчал бы ровно там, где его ищут.
     */
    @Query("""
            select
                serial.id                  as id,
                classifier.id              as classifierId,
                classifier.code            as classifierCode,
                classifier.name            as classifierName,
                sensor.name                as sensorClassName,
                serial.productType         as productType,
                serial.serial              as serial,
                serial.status              as status,
                serial.znpNumber           as znpNumber,
                serial.inputControlType    as inputControlType,
                serial.inputControlAt      as inputControlAt,
                serial.acceptedAt          as acceptedAt,
                serial.cellReadyAt         as cellReadyAt,
                serial.inventoryAt         as inventoryAt,
                serial.issuedAt            as issuedAt,
                batch.incomingOrderNumber  as incomingOrderNumber,
                batch.changeNumber         as changeNumber,
                batch.supplierName         as supplierName,
                ord.number                 as productionOrderNumber,
                icb.fullName               as inputControlByName,
                acb.fullName               as acceptedByName,
                crb.fullName               as cellReadyByName,
                invb.fullName              as inventoryByName
            from ProductSerial serial
            join serial.productClassifier classifier
            left join classifier.sensorCatalog sensor
            left join serial.receivingBatch batch
            left join serial.issuedProductionOrder ord
            left join serial.inputControlBy icb
            left join serial.acceptedBy acb
            left join serial.cellReadyBy crb
            left join serial.inventoryBy invb
            where (:classifierId is null or classifier.id = :classifierId)
              and (:productName is null
                   or lower(classifier.name)
                          like lower(concat('%', :productName, '%'))
                   or lower(sensor.name)
                          like lower(concat('%', :productName, '%')))
              and (:numberHint is null
                   or cast(classifier.code * 100000 + serial.serial as string)
                          like concat('%', :numberHint, '%'))
              and (:status is null or serial.status = :status)
              and (:productType is null or serial.productType = :productType)
              and (:inputControlType is null
                   or serial.inputControlType = :inputControlType)
              and (:from is null or serial.issuedAt >= :from)
              and (:to is null or serial.issuedAt < :to)
              and (:supplierKey is null
                   or lower(trim(batch.supplierName))
                          like concat('%', :supplierKey, '%'))
              and (:incomingOrderNumber is null
                   or lower(batch.incomingOrderNumber)
                          like lower(concat('%', :incomingOrderNumber, '%')))
              and (:znpNumber is null
                   or lower(serial.znpNumber)
                          like lower(concat('%', :znpNumber, '%')))
              and (:productionOrderNumber is null
                   or lower(ord.number)
                          like lower(concat('%', :productionOrderNumber, '%')))
              and (:operationNameId is null
                   or exists (
                           select 1
                           from ProductSerialOperation found
                           join found.operation foundOperation
                           where found.serial.id = serial.id
                             and foundOperation.operationName.id
                                    = :operationNameId
                       ))
            order by classifier.code asc, serial.serial asc
            """)
    List<SerialHintSearchView> findSerialsByHints(
            @Param("classifierId") Long classifierId,
            @Param("productName") String productName,
            @Param("numberHint") String numberHint,
            @Param("status") ProductSerialStatus status,
            @Param("productType") ProductType productType,
            @Param("inputControlType") InputControlType inputControlType,
            @Param("from") java.time.LocalDateTime from,
            @Param("to") java.time.LocalDateTime to,
            @Param("supplierKey") String supplierKey,
            @Param("incomingOrderNumber") String incomingOrderNumber,
            @Param("znpNumber") String znpNumber,
            @Param("productionOrderNumber") String productionOrderNumber,
            @Param("operationNameId") Long operationNameId
    );

    /** Строка перечня предполагаемых номеров. */
    interface SerialHintSearchView {

        Long getId();

        Long getClassifierId();

        Integer getClassifierCode();

        String getClassifierName();

        String getSensorClassName();

        ProductType getProductType();

        Integer getSerial();

        ProductSerialStatus getStatus();

        String getZnpNumber();

        InputControlType getInputControlType();

        java.time.LocalDateTime getInputControlAt();

        java.time.LocalDateTime getAcceptedAt();

        java.time.LocalDateTime getCellReadyAt();

        /** Внесение при инвентаризации: номер предыдущей версии. */
        java.time.LocalDateTime getInventoryAt();

        java.time.LocalDateTime getIssuedAt();

        String getIncomingOrderNumber();

        String getChangeNumber();

        String getSupplierName();

        String getProductionOrderNumber();

        String getInputControlByName();

        String getAcceptedByName();

        String getCellReadyByName();

        /** Кто внёс позицию при инвентаризации. */
        String getInventoryByName();
    }

    /**
     * Маршрут номеров — строка «номер → операция» за один запрос.
     *
     * Нужен и для фильтра «прошёл все выбранные операции» (сервис
     * сверяет наборы), и для колонки маршрута в перечне. Берутся
     * закрытые попытки: отправка на доработку — не пройденная
     * операция, а её незакрытый повтор, и показывать её как пройденную
     * значило бы соврать о стадии изделия.
     *
     * Порядок — по позиции в матрице, затем по номеру попытки: строка
     * читается человеком как маршрут, а не как набор записей.
     */
    @Query("""
            select
                pso.serial.id       as serialId,
                opName.id           as operationNameId,
                opName.name         as operationName
            from ProductSerialOperation pso
            join pso.operation operation
            join operation.operationName opName
            where pso.serial.id in :serialIds
              and pso.status =
                  ru.company.production.entity.ProductSerialOperationStatus.DONE
            order by pso.serial.id asc, pso.seq asc, pso.attempt asc
            """)
    List<SerialOperationView> findSerialOperations(
            @Param("serialIds") java.util.Collection<Long> serialIds
    );

    /** Пара «номер → выполненная операция». */
    interface SerialOperationView {

        Long getSerialId();

        Long getOperationNameId();

        String getOperationName();
    }

    /**
     * Наименования операций, встречающиеся в маршрутах изделий.
     *
     * Справочник для выпадающего списка наводок: предлагают только те
     * операции, по которым реально есть выполнения, — иначе кладовщик
     * фильтровал бы по операции, которая не встречается ни у одного
     * номера. Идентификатор — {@code operation_names.id}, а не id
     * строки operations: одно наименование живёт в матрицах разных
     * подразделений, и искать нужно по нему.
     */
    @Query("""
            select distinct
                opName.id   as id,
                opName.name as name
            from ProductSerialOperation pso
            join pso.operation operation
            join operation.operationName opName
            order by opName.name asc
            """)
    List<OperationNameOption> findOperationNamesInUse();

    /** Опция фильтра «операция». */
    interface OperationNameOption {

        Long getId();

        String getName();
    }

    /**
     * Изделия, номера которых есть в реестре, — опции фильтра.
     *
     * Список берут из реестра, а не из справочника классификаторов
     * целиком: тот же приём, что у реестра наличия, — иначе выпадающий
     * список на сотни наименований предлагал бы искать изделие, ни
     * одного номера которого не выпускали.
     */
    @Query("""
            select distinct
                   classifier.id       as id,
                   classifier.code     as code,
                   classifier.name     as name,
                   sensor.name         as sensorName
            from ProductSerial serial
            join serial.productClassifier classifier
            left join classifier.sensorCatalog sensor
            order by classifier.code asc
            """)
    List<WarehouseStockClassifierOption> findSerialClassifierOptions();

    /* ============================================================
       ФАКТИЧЕСКАЯ ПРОИЗВОДИТЕЛЬНОСТЬ (раздел «Мощности»)

       Готовность ячейки — момент cell_ready_at (V75), а не статус:
       статус принадлежит производству, а момент ставит склад или
       комплектование. Границы периода — LocalDateTime, нижняя
       включительно, верхняя исключительно: так сутки не считаются
       дважды на стыках периодов.
       ============================================================ */

    /** Ячеек, ставших готовыми за период. */
    @Query("""
            select count(serial)
            from ProductSerial serial
            where serial.cellReadyAt is not null
              and serial.cellReadyAt >= :from
              and serial.cellReadyAt < :to
            """)
    long countCellReadyBetween(
            @Param("from") java.time.LocalDateTime from,
            @Param("to") java.time.LocalDateTime to
    );

    /** Выпуск ячеек по классификаторам за период. */
    @Query("""
            select classifier.id          as classifierId,
                   classifier.code        as code,
                   classifier.productType as productType,
                   classifier.name        as name,
                   sensor.name            as sensorName,
                   count(serial)          as produced
            from ProductSerial serial
            join serial.productClassifier classifier
            left join classifier.sensorCatalog sensor
            where serial.cellReadyAt is not null
              and serial.cellReadyAt >= :from
              and serial.cellReadyAt < :to
            group by classifier.id, classifier.code,
                     classifier.productType, classifier.name,
                     sensor.name
            order by count(serial) desc
            """)
    List<SerialOutputRow> countCellReadyByClassifier(
            @Param("from") java.time.LocalDateTime from,
            @Param("to") java.time.LocalDateTime to
    );

    /** «Классификатор → выпуск за период». */
    interface SerialOutputRow {

        Long getClassifierId();

        Integer getCode();

        ProductType getProductType();

        String getName();

        String getSensorName();

        Long getProduced();
    }

    /* ============================================================
       СТАРТОВЫЕ НОМЕРА СЕРИЙ (раздел администратора, V86)
       ============================================================ */

    /**
     * Номера диапазона, взятые в работу.
     *
     * Нужны проверке сброса стартового номера вниз (кнопка
     * «Скинуть до»): админ обязан увидеть, что в диапазоне от
     * нового старта до занятого максимума не осталось номеров,
     * которыми пользуется живое производство, — иначе сброс
     * вернул бы в ряд номер, задвоенный уже выданным изделием.
     *
     * Номер считается взятым в работу, если у него есть серийник
     * реестра и хотя бы один живой признак:
     *
     *   * проведена цеховая операция (actual_date, V19) — факт
     *     работы, который переживает любой заказ;
     *   * номер зарезервирован позицией ДЕЙСТВУЮЩЕГО заказа
     *     покупателя (V45): заказ не удалён, номер имеет хозяина;
     *   * номер выдан ДЕЙСТВУЮЩИМ заказом на производство;
     *   * номер внесён в матрицу ДЕЙСТВУЮЩИХ заказов (V20) —
     *     изделие собрано в чужое ЗНП/ЗП;
     *   * номер оприходован складом (receiving_batch) — изделие
     *     лежит на складе и не может быть выдано заново.
     *
     * Серийники, снятые вместе с удалённым заказом, в выборку не
     * попадают: заказ удалён (active = false) либо записи уже нет.
     * Путь {@code serial.customerOrderItem.id} — прямая колонка
     * внешнего ключа, а не join: подзапрос обязан остаётся
     * скалярным сравнением и не находить серийник без позиции.
     */
    @Query("""
            select serial.serial
            from ProductSerial serial
            where serial.numberingKey = :numberingKey
              and serial.serial between :fromSerial and :toSerial
              and (
                    exists (
                        select op.id
                        from ProductSerialOperation op
                        where op.serial.id = serial.id
                          and op.actualDate is not null
                    )
                 or exists (
                        select item.id
                        from CustomerOrderItem item
                        where item.id = serial.customerOrderItem.id
                          and item.customerOrder.active = true
                    )
                 or exists (
                        select po.id
                        from ProductionOrder po
                        where po.id = serial.issuedProductionOrder.id
                          and po.active = true
                    )
                 or exists (
                        select link.id
                        from SerialProductionOrder link
                        where link.serial.id = serial.id
                          and link.productionOrder.active = true
                    )
                 or serial.receivingBatch is not null
                  )
            order by serial.serial asc
            """)
    List<Integer> findBusySerialsInRange(
            @Param("numberingKey") String numberingKey,
            @Param("fromSerial") int fromSerial,
            @Param("toSerial") int toSerial
    );

    /* ============================================================
       УДАЛЕНИЕ ЗАКАЗА ПОКУПАТЕЛЯ: РЕЕСТР СЕРИЙНИКОВ
       ============================================================ */

    /**
     * Снимает ссылку систем на удаляемых доноров серии (V107).
     *
     * Прибор, ставший донором, связан с системой колонкой
     * device_serial_id с ограничением без каскада: удаление
     * прибора-резерва упёрлось бы в ключ, а система обязана жить —
     * она принадлежит другому заказу. Ссылка снимается: система
     * теряет донора серии, но остаётся в реестре.
     *
     * Вызывать ДО пакетного удаления серийников.
     */
    @Modifying(
            flushAutomatically = true,
            clearAutomatically = true
    )
    @Query("""
            update ProductSerial serial
            set serial.deviceSerial = null
            where serial.deviceSerial.id in :serialIds
            """)
    int detachDeviceSerial(
            @Param("serialIds") Collection<Long> serialIds
    );
}
