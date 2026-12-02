package ru.company.production.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import ru.company.production.entity.OrderImportRow;

import java.util.List;
import java.util.Optional;

/**
 * Буфер необработанных строк импорта приходных ордеров из 1С.
 *
 * open-in-view выключен, поэтому запросы, отдающие данные для шаблона,
 * подтягивают связи {@code join fetch}: очередь печатает подобранное
 * изделие в каждой строке.
 */
@Repository
public interface OrderImportRowRepository extends JpaRepository<OrderImportRow, Long> {

    /**
     * Необработанные строки — очередь раздела, новые сверху.
     *
     * Порядок «свежие первыми» обязателен: диспетчер проводит очередь
     * с начала, и последняя загрузка должна попадать ему под руку
     * первой, а не отыскиваться в конце списка.
     */
    @Query("""
            select row
            from OrderImportRow row
            left join fetch row.classifier classifier
            where row.status = ru.company.production.entity.OrderImportStatus.PENDING
            order by row.id desc
            """)
    List<OrderImportRow> findPendingQueue();

    /**
     * Одна строка с классификатором — для проведения и правки.
     *
     * Классификатор нужен и для проверки назначения перед проведением
     * (CELL без изделия провести нельзя), и для сообщения об ошибке:
     * диспетчер обязан видеть, на какое изделие строка уже повязана.
     */
    @Query("""
            select row
            from OrderImportRow row
            left join fetch row.classifier classifier
            where row.id = :id
            """)
    Optional<OrderImportRow> findDetailedById(@Param("id") Long id);

    /** Необработанных строк — цифра у пункта меню. */
    @Query("""
            select count(row)
            from OrderImportRow row
            where row.status = ru.company.production.entity.OrderImportStatus.PENDING
            """)
    long countPending();

    /**
     * Пропущенные строки — их возвращают в очередь кнопкой.
     *
     * Список отдельный, а не одна очередь с колонкой «статус»:
     * пропуск — решение диспетчера, и в очереди проведения такие
     * строки только мешают, а «Вернуть в очередь» под ними обязано
     * оставаться доступным.
     */
    @Query("""
            select row
            from OrderImportRow row
            left join fetch row.classifier classifier
            where row.status = ru.company.production.entity.OrderImportStatus.SKIPPED
            order by row.id desc
            """)
    List<OrderImportRow> findSkippedQueue();

    /**
     * Позиции под вопросом — приход без товарной накладной, который
     * справочник не назвал ячейкой.
     *
     * Список отдельный, а не строки в общей очереди: такие позиции
     * диспетчер решает не по одной, а сразу все — либо проводит, либо
     * признаёт заведомо лишними. В очереди проведения они только
     * мешали бы, а кнопка «Провести загрузку целиком» проглотила бы их
     * без решения.
     */
    @Query("""
            select row
            from OrderImportRow row
            left join fetch row.classifier classifier
            where row.status = ru.company.production.entity.OrderImportStatus.QUESTIONABLE
            order by row.id desc
            """)
    List<OrderImportRow> findQuestionableQueue();

    /**
     * Строки одной партии загрузки — для проведения очереди целиком.
     *
     * Партия (batchKey) — это имя файла и дата загрузки: строки одного
     * файла проводятся вместе, иначе кнопка «Провести все» зацепила бы
     * чужую недоделанную выгрузку.
     */
    List<OrderImportRow> findByBatchKeyOrderByLineNoAsc(String batchKey);

    /**
     * Удаляет необработанные, под вопросом и пропущенные строки —
     * «очистить буфер».
     *
     * Проведённые строки остаются: под ними создан документ, а запись
     * журнала ссылается на строку буфера, и удаление оборвало бы эту
     * связь и оставило бы партию или заявку без источника.
     *
     * Позиции под вопросом удаляются наравне с очередью: их тоже ещё
     * не провели, и чистка обязана убирать весь недоделанный разбор, а
     * не оставлять его «невидимым хвостом» в буфере.
     *
     * Пустые ссылки на партию и журнал проверяются вместе со статусом:
     * они страхуют от удаления строки, на которую уже ссылается
     * документ, даже если статус по какой-то причине не проставился.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            delete from OrderImportRow row
            where row.status in (
                ru.company.production.entity.OrderImportStatus.PENDING,
                ru.company.production.entity.OrderImportStatus.QUESTIONABLE,
                ru.company.production.entity.OrderImportStatus.SKIPPED
            )
              and row.receivingBatch is null
              and row.journal is null
            """)
    int deleteUnprocessed();

    /**
     * Реквизиты ВСЕХ строк буфера — номенклатура, документ и дата.
     *
     * Нужны идемпотентности повторной загрузки: тот же файл,
     * выгруженный из 1С дважды, не должен удвоить очередь. Сверяются
     * строки любого статуса, а не только необработанные: позиция,
     * проведённая вчера (под ней черновик прихода или заявка БВК),
     * имеет ровно тот же набор признаков, и вторая её загрузка
     * означала бы задвоенный приход. Пропущенные строки тоже входят —
     * диспетчер уже решил их не оформлять, а вернуть их можно кнопкой.
     *
     * Номер сравнивается по цифрам, поэтому признаки отдаются как есть,
     * а нормализует их сервис.
     */
    @Query("""
            select row.productName, row.docNumber, row.docDate
            from OrderImportRow row
            """)
    List<Object[]> findAllMatchFields();
}
