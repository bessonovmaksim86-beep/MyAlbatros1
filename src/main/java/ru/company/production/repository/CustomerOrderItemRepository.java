package ru.company.production.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import ru.company.production.entity.CustomerOrderItem;
import ru.company.production.entity.CustomerOrderItemStatus;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;

@Repository
public interface CustomerOrderItemRepository
        extends JpaRepository<CustomerOrderItem, Long> {

    /*
     * Наименования изделий позиций набора заказов — одним пакетным
     * запросом.
     *
     * Разделу распределения нужна подпись строки «какое изделие», а
     * выпуск с серийным номером мог ещё не существовать: тогда
     * наименование остаётся единственной подсказкой, над чем работа.
     * Пакетность обязательна — иначе таблица порождала бы запрос на
     * каждую строку (ср. findSerialsByCustomerOrderIds).
     */
    @Query("""
            select
                ord.id as customerOrderId,
                item.position as itemPosition,
                item.fullName as fullName,
                sensor.name as sensorName,
                classifier.name as classifierName
            from CustomerOrderItem item
            join item.productClassifier classifier
            join item.customerOrder ord
            left join classifier.sensorCatalog sensor
            where ord.id in :customerOrderIds
            order by ord.id, item.position
            """)
    List<OrderItemNameView> findItemNamesByOrderIds(
            @Param("customerOrderIds") Collection<Long> customerOrderIds
    );

    @Query("""
            select
                item.id as id,
                item.position as itemPosition,
                classifier.id as classifierId,
                classifier.code as classifierCode,
                classifier.name as classifierName,
                sensor.name as sensorClassName,
                item.fullName as fullName,
                item.quantity as quantity,
                item.doneQuantity as doneQuantity,
                item.unit as unit,
                item.dueDate as dueDate,
                item.status as status,
                item.note as note
            from CustomerOrderItem item
            join item.productClassifier classifier
            left join classifier.sensorCatalog sensor
            where item.customerOrder.id = :orderId
            order by item.position
            """)
    List<CustomerOrderItemView> findItemsByOrderId(
            @Param("orderId") Long orderId
    );

    @Query("""
            select count(item.id)
            from CustomerOrderItem item
            where item.customerOrder.id = :orderId
            """)
    long countByOrderId(@Param("orderId") Long orderId);

    List<CustomerOrderItem> findByCustomerOrder_IdOrderByPositionAsc(
            Long orderId
    );

    /**
     * Пары «заказ → изделие строки» для перечня заказов.
     *
     * Очередь выдачи со СГП по этой карте решает, сколько позиций доступно
     * заказу: свободный склад известен одной картой по изделиям, и связка
     * «заказ → его изделия» нужна ровно один раз на весь экран, а не на
     * каждый заказ очереди.
     */
    @Query("""
            select
                item.customerOrder.id as orderId,
                classifier.id         as classifierId
            from CustomerOrderItem item
            join item.productClassifier classifier
            where item.customerOrder.id in :orderIds
            """)
    List<OrderClassifierPairView> findOrderClassifierPairs(
            @Param("orderIds") java.util.Collection<Long> orderIds
    );

    /**
     * Назначение позиций СГП по строкам заказа: номер заказ-наряда и позиция
     * строки.
     *
     * Реестр склада ГП обязан показать, в какой заказ ушла позиция, — иначе
     * откат выдачи кладовщик делал бы вслепую. Один запрос на весь перечень
     * строк, как у прочих реестров склада.
     */
    @Query("""
            select
                item.id      as itemId,
                co.number    as orderNumber,
                item.position as itemPosition
            from CustomerOrderItem item
            join item.customerOrder co
            where item.id in :itemIds
            """)
    List<SgpIssueDestinationView> findIssueDestinations(
            @Param("itemIds") java.util.Collection<Long> itemIds
    );

    /*
     * Количество позиций заказа в заданном статусе —
     * используется для счётчиков статуса самого заказа.
     */
    @Query("""
            select count(item.id)
            from CustomerOrderItem item
            where item.customerOrder.id = :orderId
              and item.status = :status
            """)
    long countByOrderIdAndStatus(
            @Param("orderId") Long orderId,
            @Param("status") CustomerOrderItemStatus status
    );

    /**
     * Суммарное заказанное количество продукции по типам изделий
     * (карточки обзора диспетчерского отдела).
     *
     * Учитываются позиции только активных заказов.
     * Тип изделия берётся из классификатора продукции.
     *
     * Без записей возвращается пустой список.
     */
    @Query("""
            select
                classifier.productType as productType,
                sum(item.quantity) as totalQuantity
            from CustomerOrderItem item
            join item.productClassifier classifier
            join item.customerOrder ord
            where ord.active = true
            group by classifier.productType
            """)
    List<ProductTypeQuantityProjection> sumQuantityGroupedByProductType();

    /**
     * Общее заказанное количество продукции по всем позициям
     * активных заказов (карточка «всего внесённой продукции»).
     *
     * null — если позиций ещё нет.
     */
    @Query("""
            select sum(item.quantity)
            from CustomerOrderItem item
            join item.customerOrder ord
            where ord.active = true
            """)
    BigDecimal sumActivePlannedQuantity();
}
