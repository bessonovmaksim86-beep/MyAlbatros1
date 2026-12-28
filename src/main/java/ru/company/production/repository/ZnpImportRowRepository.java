package ru.company.production.repository;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import ru.company.production.entity.ZnpImportRow;
import ru.company.production.entity.ZnpImportStatus;

import java.util.Collection;
import java.util.List;

/**
 * Буфер необработанных ЗНП из выгрузки 1С.
 *
 * Основной список раздела — строки в статусе PENDING в порядке
 * импорта; строки родителя читаются разом (fetch join), иначе
 * открытая страница перечня ходила бы в базу на каждую вложенную
 * строку.
 */
@Repository
public interface ZnpImportRowRepository extends JpaRepository<ZnpImportRow, Long> {

    @Query("""
            select row
            from ZnpImportRow row
            left join fetch row.parentRow parent
            left join fetch row.productionOrder created
            where row.status = :status
            order by row.batchKey asc, row.lineNo asc
            """)
    List<ZnpImportRow> findByStatusOrdered(
            @Param("status") ZnpImportStatus status
    );

    List<ZnpImportRow> findByStatusAndOrderNumberIn(
            ZnpImportStatus status,
            List<String> orderNumbers
    );

    /**
     * Есть ли в буфере необработанная строка с таким номером заказа.
     *
     * Нужна проверка при импорте: повторная загрузка того же файла
     * не должна удваивать очередь, а дубль в обработанных строках
     * безвреден — его диспетчер уже разнёс.
     */
    boolean existsByStatusAndOrderNumber(
            ZnpImportStatus status,
            String orderNumber
    );

    long countByStatus(ZnpImportStatus status);

    /**
     * Строки указанной партии: отмена загрузки убирает из буфера
     * ровно те строки, которые она же и добавила.
     */
    List<ZnpImportRow> findByBatchKey(String batchKey);

    /**
     * Всё, что ещё не стало заказом — «очистить буфер».
     *
     * Обработанные строки в выборку не входят: под ними создан
     * производственный заказ, и запись буфера остаётся единственным
     * свидетельством того, из какой выгрузки заказ появился. Пустая
     * ссылка на заказ проверяется вместе со статусом и страхует от
     * удаления строки, которая уже к заказу привязана.
     */
    @Query("""
            select row
            from ZnpImportRow row
            where row.status in (
                ru.company.production.entity.ZnpImportStatus.PENDING,
                ru.company.production.entity.ZnpImportStatus.SKIPPED
            )
              and row.productionOrder is null
            order by row.id asc
            """)
    List<ZnpImportRow> findUnprocessed();

    /**
     * Строки импорта, ставшие заказами на производство, — набором
     * идентификаторов заказов.
     *
     * Нужны списку заказов на производство: колонки «Изделие по
     * выгрузке» и «Назначение» показывают изделие строки выгрузки
     * 1С, а хранится оно только в буфере ({@code product_label},
     * {@code change_label}, {@code extra_label}) и связывается с
     * заказом {@code production_order_id}. Заказ, заведённый вручную,
     * в этот перечень не попадает — у него нет строки выгрузки.
     *
     * Fetch join обязателен по обеим связям: {@code parent_row} нужен
     * для определения головной строки (у неё родителя нет), а
     * {@code production_order} — чтобы сопоставить строку с заказом
     * без повторного чтения; open-in-view выключен.
     */
    @Query("""
            select row
            from ZnpImportRow row
            left join fetch row.parentRow parent
            left join fetch row.productionOrder created
            where row.productionOrder.id in :orderIds
            order by row.id asc
            """)
    List<ZnpImportRow> findByProductionOrderIdIn(
            @Param("orderIds") Collection<Long> orderIds
    );

    /**
     * Строки, подчинённые строкам из перечня — потомки удаляемых.
     *
     * Подчинённость хранится ссылкой на строку буфера
     * ({@code parent_row_id}), поэтому перед удалением родителей
     * потомков обязаны отцепить: иначе внешний ключ не отдаст удалить
     * строку, под которой висит пропущенная строка или уже оформленный
     * заказ.
     */
    List<ZnpImportRow> findByParentRowIdIn(Collection<Long> parentIds);

    /**
     * Снимает связь строки выгрузки с удаляемым заказом.
     *
     * Ключ {@code production_order_id} стоит с RESTRICT (V100), поэтому
     * жёсткое удаление заказа покупателя вместе с входящими ЗНП обязано
     * освободить его раньше: строка выгрузки остаётся в буфере как
     * свидетельство, из какой выгрузки заказ появился.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update ZnpImportRow row
            set row.productionOrder = null
            where row.productionOrder.id in :orderIds
            """)
    int detachProductionOrders(
            @Param("orderIds") Collection<Long> orderIds
    );

    /**
     * Возвращает строки выгрузки удалённых заказов в очередь
     * необработанных.
     *
     * Жёсткое удаление заказа (очистка данных) снимает связь строки с
     * заказом, но строка обязана снова стать доступной диспетчеру:
     * статус — «Необработанная», отметки обработки очищены. Иначе
     * выгрузка, из которой заказ появился, навсегда выпала бы из
     * буфера, и привязать заказ заново было бы нечем.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update ZnpImportRow row
            set row.productionOrder = null,
                row.status = ru.company.production.entity.ZnpImportStatus.PENDING,
                row.processedAt = null,
                row.note = null
            where row.productionOrder.id in :orderIds
            """)
    int returnToPending(
            @Param("orderIds") Collection<Long> orderIds
    );

    /**
     * Поиск строк выгрузки для раздела «Очистка данных» — все статусы.
     *
     * Нужен администратору, чтобы найти строку, чей заказ уже удалён:
     * такая строка остаётся в буфере со статусом DONE и пустой
     * ссылкой на заказ, в списках её не видно, и повторный импорт
     * того же номера она блокирует. Поэтому выборка идёт без фильтра
     * статуса и без фильтра «привязана к заказу».
     *
     * Fetch join по созданному заказу обязателен: по нему проверяют,
     * можно ли удалять строку, а при open-in-view: false ленивая
     * связь вне сессии дала бы LazyInitializationException.
     */
    @Query("""
            select row
            from ZnpImportRow row
            left join fetch row.productionOrder created
            where lower(row.orderNumber) like lower(:pattern)
               or lower(row.parentNumber) like lower(:pattern)
            order by row.orderNumber desc, row.id desc
            """)
    List<ZnpImportRow> searchForCleanup(
            @Param("pattern") String pattern,
            Pageable pageable
    );
}
