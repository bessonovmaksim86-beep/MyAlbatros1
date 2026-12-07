package ru.company.production.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import ru.company.production.entity.ProductType;
import ru.company.production.entity.SgpStockItem;
import ru.company.production.entity.SgpStockStatus;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface SgpStockItemRepository extends JpaRepository<SgpStockItem, Long> {

    /** Активная (неснятая) позиция по номеру. */
    Optional<SgpStockItem> findFirstBySerialIdAndRemovedAtIsNull(Long serialId);

    /** Активная позиция по строке реестра — для отмены выдачи. */
    Optional<SgpStockItem> findByIdAndRemovedAtIsNull(Long id);

    /** Реестр «Позиции на складе»: всё, что числится на СГП и не снято. */
    List<SgpStockItem> findAllByRemovedAtIsNullOrderByArrivedAtAsc();

    /** Свободные позиции СГП (можно перенести в состав ЗП или выдать под систему). */
    List<SgpStockItem> findAllByRemovedAtIsNullAndStatusOrderByArrivedAtAsc(SgpStockStatus status);

    /** Номера, уже лежащие на СГП (для фильтра «не дублировать» при перемещении). */
    List<SgpStockItem> findBySerialIdInAndRemovedAtIsNull(Collection<Long> serialIds);

    /**
     * Строки реестра СГП с подписями: наименование изделия и ФИО того, кто
     * переместил позицию.
     *
     * Наименование и ФИО выбирают join'ами в одном запросе, а не с ленивых
     * связей: транзакция к моменту отрисовки закрыта, а выборка подписей на
     * каждую строку дала бы по обращению к базе на позицию — реестр СГП
     * перечисляет сотни номеров.
     *
     * Отбор по статусу делает сервис в памяти по уже выбранному перечню (тот
     * же приём, что у фильтров реестра наличия): параметр-перечисление в
     * условии {@code is null} JPQL развязывается по-разному на разных
     * диалектах, а строк в перечне ровно столько, сколько покажут.
     */
    @Query("""
            select
                item.id             as id,
                item.serialId       as serialId,
                item.fullNumber     as fullNumber,
                item.productType    as productType,
                item.status         as status,
                item.orderItemId    as orderItemId,
                item.systemSerialId as systemSerialId,
                item.arrivedAt      as arrivedAt,
                classifier.id       as classifierId,
                classifier.code     as classifierCode,
                classifier.name     as classifierName,
                arrivedBy.fullName  as arrivedByName
            from SgpStockItem item
            left join item.classifier classifier
            left join item.arrivedBy arrivedBy
            where item.removedAt is null
            order by item.arrivedAt asc, item.id asc
            """)
    List<SgpStockRowProjection> findStockRows();

    /**
     * Сколько свободных позиций лежит на СГП по каждому изделию.
     *
     * Очередь выдачи считает по этой карте, сколько кладовщик может отдать
     * в заказ: запрос на каждый заказ дал бы столько же обращений к базе,
     * сколько заказов в очереди, а изделие — то же слагаемое, что и в
     * строках заказа, поэтому карта строится один раз на весь экран.
     */
    @Query("""
            select
                classifier.id        as classifierId,
                count(item.id)       as freeCount
            from SgpStockItem item
            join item.classifier classifier
            where item.removedAt is null
              and item.status = ru.company.production.entity.SgpStockStatus.ON_STOCK
            group by classifier.id
            """)
    List<SgpFreeCountProjection> findFreeCountsByClassifier();

    /**
     * Строка реестра «Позиции на складе»: позиция СГП и подписи для колонок.
     *
     * Типы держатся перечислениями, как в {@code WarehouseStockProjection}:
     * Spring Data проецирует алиасы JPQL на геттеры по имени.
     */
    interface SgpStockRowProjection {

        Long getId();

        Long getSerialId();

        String getFullNumber();

        ProductType getProductType();

        SgpStockStatus getStatus();

        /** Позиция заказа покупателя, куда вошла позиция (NULL если не вошла). */
        Long getOrderItemId();

        /** Серийник системы, под которую выдали позицию (NULL пока не подтверждена). */
        Long getSystemSerialId();

        LocalDateTime getArrivedAt();

        Long getClassifierId();

        Integer getClassifierCode();

        String getClassifierName();

        String getArrivedByName();
    }

    /**
     * Свободные позиции СГП по изделию: классификатор и счётчик.
     *
     * Используется для подсчёта очереди выдачи: заказ из очереди получает
     * число доступных позиций как сумму по строкам (изделие → счётчик).
     */
    interface SgpFreeCountProjection {

        Long getClassifierId();

        Long getFreeCount();
    }
}

