package ru.company.production.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import ru.company.production.entity.InputControlComponent;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * Журнал входного контроля несерийных комплектующих.
 *
 * open-in-view выключен, поэтому запросы, отдающие данные для
 * шаблона, подтягивают связи {@code join fetch}.
 */
@Repository
public interface InputControlComponentRepository
        extends JpaRepository<InputControlComponent, Long> {

    /**
     * Перечень записей с подтяжкой поставщика и контролёра.
     *
     * Новые записи — сверху. Связи берутся fetch'ом, потому что
     * open-in-view отключён, а шаблоны читают {@code checkerName}
     * и {@code supplierName} прямо из строки.
     */
    @Query("""
            select j
            from InputControlComponent j
            left join fetch j.checkedBy
            left join fetch j.supplier
            order by j.controlDate desc, j.id desc
            """)
    List<InputControlComponent> findAllDetailed();

    /**
     * Неотработанные заявки — перечень раздела при его открытии.
     *
     * Сортировка обратная общей: первой показывается самая старая
     * заявка, потому что она ждёт контроля дольше остальных. В
     * архивной сортировке «новые сверху» очередь начала бы
     * обрабатываться с хвоста, и первая поступившая заявка лежала бы
     * незамеченной до конца смены.
     */
    @Query("""
            select j
            from InputControlComponent j
            left join fetch j.checkedBy
            left join fetch j.supplier
            where j.processedAt is null
            order by j.controlDate asc, j.id asc
            """)
    List<InputControlComponent> findAllUnprocessed();

    /**
     * Одна запись вместе с поставщиком и контролёром.
     *
     * Поставщик нужен форме правки: из детальной записи берут его
     * идентификатор, чтобы выпадающий список открылся с уже
     * выбранным написанием.
     */
    @Query("""
            select j
            from InputControlComponent j
            left join fetch j.checkedBy checker
            left join fetch j.supplier supplier
            where j.id = :id
            """)
    Optional<InputControlComponent> findDetailedById(
            @Param("id") Long id
    );

    /**
     * Отбор записей по периоду, поставщику, наименованию и признаку
     * неотработанности.
     *
     * Границы периода приходят меткой времени, а не датой: колонка
     * {@code control_date} хранит {@code DATETIME}, и сравнение даты
     * с меткой времени в JPQL разобрались бы по-разному на разных
     * драйверах. Сервис превращает «по» в начало следующих суток,
     * поэтому последний день периода попадает в выборку целиком.
     *
     * Null-параметр означает «условие не задано»: пустой пункт
     * выпадающего списка отдаёт пустую строку, и страница обязана
     * вернуть весь перечень, а не бросить исключение на разборе
     * запроса.
     *
     * Граница «{@code processedAt is null}» при {@code unprocessedOnly}
     * отрезает проведённые заявки: отбор по неотработанным — тот же
     * срез, что печатает цифра у пункта меню, и расходиться они не
     * должны.
     */
    @Query("""
            select j
            from InputControlComponent j
            left join fetch j.checkedBy checker
            left join fetch j.supplier supplier
            where (:dateFrom is null or j.controlDate >= :dateFrom)
              and (:dateTo is null or j.controlDate < :dateTo)
              and (:supplierId is null or j.supplier.id = :supplierId)
              and (:productName is null
                   or lower(j.productName) like lower(:productName)
                   or lower(coalesce(j.article, '')) like lower(:productName))
              and (:unprocessedOnly = false or j.processedAt is null)
            order by j.controlDate desc, j.id desc
            """)
    List<InputControlComponent> findFiltered(
            @Param("dateFrom") LocalDateTime dateFrom,
            @Param("dateTo") LocalDateTime dateTo,
            @Param("supplierId") Long supplierId,
            @Param("productName") String productName,
            @Param("unprocessedOnly") boolean unprocessedOnly
    );

    /**
     * Неотработанных заявок из выгрузки 1С — цифра у пункта меню.
     *
     * Считаются только заявки, занесённые диспетчером
     * ({@code source = ONEC_IMPORT}): строку, вписанную контролёром
     * вручную, он провёл в момент внесения, и она не работа.
     *
     * Условие {@code processedAt is null} — та же граница, что у
     * {@link #findAllUnprocessed()} и у перечня раздела: цифра обязана
     * равняться числу кнопок «Провести», которые контролёр увидит,
     * открыв пункт.
     */
    @Query("""
            select count(j)
            from InputControlComponent j
            where j.processedAt is null
              and j.source = ru.company.production.entity.JournalSource.ONEC_IMPORT
            """)
    long countUnprocessedImported();

    /** Записей в журнале — цифра у пункта меню. */
    long count();
}
