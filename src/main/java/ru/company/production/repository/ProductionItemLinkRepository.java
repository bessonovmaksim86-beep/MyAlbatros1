package ru.company.production.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import ru.company.production.entity.ProductSerial;
import ru.company.production.entity.ProductionItemLink;

import java.util.Collection;
import java.util.List;

/**
 * Связи конкретных экземпляров: ячейка ⇄ прибор, система ⇄ состав.
 *
 * Репозиторий нужен разделу «Очистка данных»: ключи таблицы висят на
 * {@code product_serials} с ON DELETE CASCADE (V17), и удаление номера
 * из реестра молча забрало бы с собой чужую сборку. Поэтому перед
 * удалением раздел обязан спросить, стоит ли номер в такой связи.
 */
@Repository
public interface ProductionItemLinkRepository
        extends JpaRepository<ProductionItemLink, Long> {

    /**
     * Связи, где удаляемый номер — родитель или ребёнок.
     *
     * Проверяются обе стороны: ячейка фигурирует в таблице и как
     * родитель (собрана с прибором), и как ребёнок (вошла в систему),
     * и пропуск любой из ветвей означал бы, что номер удалили посреди
     * собранного изделия.
     */
    @Query("""
            select link
            from ProductionItemLink link
            where link.parentSerial.id in :serialIds
               or link.childSerial.id in :serialIds
            """)
    List<ProductionItemLink> findBySerialIdIn(
            @Param("serialIds") Collection<Long> serialIds
    );

    @Query("""
            select count(link)
            from ProductionItemLink link
            where link.parentSerial.id in :serialIds
               or link.childSerial.id in :serialIds
            """)
    long countBySerialIdIn(
            @Param("serialIds") Collection<Long> serialIds
    );

    /**
     * Состав системы — все её children с экземплярами и классификаторами.
     *
     * Нужен форме привязки и паспорту: исполнитель обязан видеть, что
     * уже вошло в изделие, а не сверять по чужим спискам. Классификатор
     * вычитывается fetch-join'ом, потому что open-in-view выключен, и
     * подпись «Датчик ДУУ2М · 119200111» без него не соберётся.
     *
     * Порядок — по типу связи и дате: сначала датчики, потом прибор,
     * внутри — хронология внесения, как её видит исполнитель.
     */
    @Query("""
            select distinct link
            from ProductionItemLink link
            join fetch link.childSerial child
            join fetch child.productClassifier
            where link.parentSerial.id = :systemId
            order by link.linkType asc, link.createdAt asc
            """)
    List<ProductionItemLink> findCompositionOf(
            @Param("systemId") Long systemId
    );

    /**
     * Состав нескольких систем одним списком.
     *
     * Нужен закрытию на СГП: склад проводит изделие, а его датчики и
     * прибор заканчивают путь внутри него, и перечислять состав по
     * одному номеру означало бы запрос на каждое изделие (V104).
     *
     * Классификатор вычитывается fetch-join'ом: open-in-view выключен,
     * а закрывающему сервису нужен тип и статус составной части.
     */
    @Query("""
            select distinct link
            from ProductionItemLink link
            join fetch link.childSerial child
            join fetch child.productClassifier
            where link.parentSerial.id in :parentIds
            """)
    List<ProductionItemLink> findCompositionsOfParents(
            @Param("parentIds") Collection<Long> parentIds
    );

    /**
     * Вошёл ли номер в состав любого изделия.
     *
     * Нужен складу: датчик, привязанный к системе, не должен лежать на
     * полке рядом с ней (V104). Без проверки кладовщик видел бы один
     * номер дважды — как свободный и как часть изделия.
     */
    @Query("""
            select count(link) > 0
            from ProductionItemLink link
            where link.childSerial.id = :serialId
            """)
    boolean isPartOfAnyProduct(
            @Param("serialId") Long serialId
    );

    /**
     * Внесён ли номер в состав конкретной системы.
     *
     * Нужен повторной привязке: форма открывается несколько раз
     * (исполнитель правит один номер, вносит другой), и уже
     * внесённая связь не должна ни откатываться, ни удваиваться —
     * второй вставкой она уперлась бы в uk_production_item_link.
     */
    @Query("""
            select count(link) > 0
            from ProductionItemLink link
            where link.parentSerial.id = :systemId
              and link.childSerial.id = :childId
            """)
    boolean isBound(
            @Param("systemId") Long systemId,
            @Param("childId") Long childId
    );

    /**
     * Собрана ли система именно на этой операции.
     *
     * Нужен снятию проведения (V104/V88): переделка обязана различать
     * возврат СТРОКИ ПРИВЯЗКИ — когда цех переделывает саму сборку и
     * последующие строки возвращаются на датчик — и возврат операции
     * ПОСЛЕ привязки (испытания), где система остаётся подписью
     * экземпляра, потому что факт выносился именно по ней.
     *
     * Основание — колонка operation_id (V104): она фиксирует операцию,
     * на которой номер вошёл в изделие, и больше ничего не отвечает на
     * вопрос «где родился экземпляр».
     */
    @Query("""
            select count(link) > 0
            from ProductionItemLink link
            where link.parentSerial.id = :systemId
              and link.operation.id = :operationId
            """)
    boolean isBirthOperation(
            @Param("systemId") Long systemId,
            @Param("operationId") Long operationId
    );

    /**
     * Удалить связь номера с конкретной системой.
     *
     * Нужен правке состава: исполнитель ошибся в номере датчика и
     * вводит другой, — прежняя связь обязана исчезнуть, иначе датчик
     * останется числиться в изделии и не попадёт на полку склада.
     *
     * Удаляется ровно одна пара: правка номера трубки не имеет права
     * отвязать от изделия остальные детали (тот же приём, что
     * unlinkPrevious у прибора с ячейкой, V91).
     */
    @Modifying
    @Query("""
            delete from ProductionItemLink link
            where link.parentSerial.id = :systemId
              and link.childSerial.id = :childId
            """)
    int deleteBinding(
            @Param("systemId") Long systemId,
            @Param("childId") Long childId
    );

    /**
     * Родитель, которому номер уже принадлежит.
     *
     * Выдаётся первый из найденных: вход в два изделия отклоняется на
     * второй попытке (см. SystemBindingService), поэтому конкурент
     * обязан быть один, а порядок не значим.
     *
     * Отдельный запрос нужен потому, что уникальный ключ
     * uk_production_item_link запрещает повтор только внутри одной
     * пары: одна и та же деталь может войти в два разных изделия без
     * всякого нарушения целостности, и ловить это обязан сервис,
     * назвав изделие-конкурента (тот же приём, что deviceOwningCell у
     * прибора с ячейкой, V91).
     */
    @Query("""
            select link.parentSerial
            from ProductionItemLink link
            where link.childSerial.id = :childId
            """)
    List<ProductSerial> findParentsOf(
            @Param("childId") Long childId
    );

    /**
     * Номера, которые цех настройки уже привязал к изделию-системе.
     *
     * Склад ГП снимает свою выдачу только пока привязки нет: после
     * подтверждения цеха изделие существует, и снимать его обязан цех
     * своей отвязкой.
     *
     * Учитывается роль «ребёнок»: принятый прибор сам является родителем
     * своих ячеек (V91), поэтому по связи «родитель» он ложно попал бы в
     * привязанные (тот же приём, что findParentsOf у сервиса привязки).
     */
    @Query("""
            select distinct link.childSerial.id
            from ProductionItemLink link
            where link.childSerial.id in :childIds
              and link.parentSerial.productType =
                  ru.company.production.entity.ProductType.SYSTEM
            """)
    List<Long> findChildIdsBoundToSystem(
            @Param("childIds") java.util.Collection<Long> childIds
    );

    /**
     * Снимает привязку сборки к удаляемым заказам.
     *
     * Ключ {@code production_order_id} стоит с RESTRICT (V104), поэтому
     * жёсткое удаление заказа покупателя вместе с входящими ЗНП обязано
     * освободить его раньше: сами связи между номерами переживают заказ.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update ProductionItemLink link
            set link.productionOrder = null
            where link.productionOrder.id in :orderIds
            """)
    int detachProductionOrders(
            @Param("orderIds") Collection<Long> orderIds
    );
}
