package ru.company.production.repository;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import ru.company.production.entity.ProductClassifier;

import java.util.List;
import java.util.Optional;

@Repository
public interface ProductClassifierRepository extends JpaRepository<ProductClassifier, Long> {

    @Query("""
            select distinct classifier
            from ProductClassifier classifier
            left join fetch classifier.sensorCatalog
            left join fetch classifier.inclusions inclusion
            left join fetch inclusion.target target
            left join fetch target.sensorCatalog
            order by classifier.code
            """)
    List<ProductClassifier> findAllDetailed();

    @Query("""
            select distinct classifier
            from ProductClassifier classifier
            left join fetch classifier.sensorCatalog
            left join fetch classifier.inclusions inclusion
            left join fetch inclusion.target target
            left join fetch target.sensorCatalog
            where classifier.id = :id
            """)
    Optional<ProductClassifier> findDetailedById(@Param("id") Long id);

    @Query("""
            select distinct classifier
            from ProductClassifier classifier
            left join fetch classifier.sensorCatalog
            where (:excludedId is null or classifier.id <> :excludedId)
            order by classifier.code
            """)
    List<ProductClassifier> findInclusionOptionsDetailed(@Param("excludedId") Long excludedId);

    /**
     * Ячейки, входящие в изделие (датчик) как составные части.
     *
     * Нужен блоку «Контролируемые параметры» формы техпроцесса: для
     * параметра «…ячейки…» значение выбирают не из справочника
     * вариантов, а из состава изделия — тех же ячеек, что перечислены
     * в его классификаторе (classifier_inclusion, миграция V1).
     *
     * Тип CELL задан в запросе, а не берётся на стороне сервиса:
     * в состав датчика могут входить и детали других видов, а
     * контролируемый параметр обязан называть именно ячейку.
     *
     * Порядок — по коду, как во всех списках классификатора, чтобы
     * технологу не пришлось искать нужную ячейку в произвольной
     * последовательности.
     */
    @Query("""
            select distinct target
            from ClassifierInclusion inclusion
            join inclusion.target target
            where inclusion.owner.id = :ownerId
              and target.productType =
                  ru.company.production.entity.ProductType.CELL
            order by target.code asc
            """)
    List<ProductClassifier> findCellOptionsByOwner(
            @Param("ownerId") Long ownerId
    );

    /**
     * Приборы (DEVICE) для выбора в составе системы.
     */
    @Query("""
            select distinct classifier
            from ProductClassifier classifier
            left join fetch classifier.sensorCatalog
            where classifier.productType = ru.company.production.entity.ProductType.DEVICE
              and (:excludedId is null or classifier.id <> :excludedId)
            order by classifier.code
            """)
    List<ProductClassifier> findDeviceOptions(@Param("excludedId") Long excludedId);

    /**
     * Изделия указанного типа для выбора в групповом или ремонтном
     * заказе-комплектующем (миграция V37).
     *
     * Выбор ограничен типом сознательно: групповой заказ на ячейки
     * обязан называть ячейку, а заказ на приборы — прибор, иначе
     * количество повиснет на изделии другого назначения. Тип передаётся
     * параметром, а не отдельными запросами, потому что справочников
     * видов в форме несколько, и заводить запрос на каждый — значит
     * дублировать один и тот же текст.
     */
    @Query("""
            select distinct classifier
            from ProductClassifier classifier
            left join fetch classifier.sensorCatalog
            where classifier.productType = :productType
            order by classifier.code
            """)
    List<ProductClassifier> findByProductTypeOptions(
            @Param("productType") ru.company.production.entity.ProductType productType
    );

    @Query("""
            select classifier.productType as productType,
                   count(classifier.id) as total
            from ProductClassifier classifier
            group by classifier.productType
            """)
    List<ProductTypeCountProjection> countGroupedByProductType();

    List<ProductClassifier> findAllByOrderByCodeAsc();

    /**
     * Датчики-классификаторы одного рода (одной записи
     * sensor_catalog) — область поиска при подборе изделия
     * по полному наименованию, введённому в позицию заказа.
     */
    List<ProductClassifier> findByProductTypeAndSensorCatalog_IdOrderByCodeAsc(
            ru.company.production.entity.ProductType productType,
            Long sensorCatalogId
    );

    /**
     * Коды датчиков одного рода, уже занятых таким исполнением.
     *
     * Нужен проверкой уникальности наименования при записи: два
     * классификатора одного рода с одним product_name неразличимы,
     * и подбор по полному обозначению (SensorClassifierMatcher)
     * отказался бы на такой паре ошибкой «несколько изделий».
     *
     * Сравнение регистронезависимое и с обрезкой пробелов — ровно
     * так же исполнение сравнивает матчинг.
     *
     * Пустое исполнение не проверяется: у рода без значимых
     * параметров поиска исполнения может не быть, и несколько таких
     * записей различаются самим фактом отсутствия маски.
     */
    @Query("""
            select classifier.code
            from ProductClassifier classifier
            where classifier.productType =
                    ru.company.production.entity.ProductType.SENSOR
              and classifier.sensorCatalog.id = :sensorClassId
              and classifier.name is not null
              and lower(trim(classifier.name)) = lower(trim(:execution))
              and (:excludedId is null or classifier.id <> :excludedId)
            order by classifier.code
            """)
    List<Integer> findSensorCodesByExecution(
            @Param("sensorClassId") Long sensorClassId,
            @Param("execution") String execution,
            @Param("excludedId") Long excludedId
    );

    /**
     * Изделия для каскадного выбора изделия техпроцесса.
     */
    @Query("""
            select classifier.id as id,
                   classifier.code as code,
                   classifier.productType as productType,
                   classifier.name as name,
                   sensor.id as sensorClassId,
                   sensor.name as sensorClassName
            from ProductClassifier classifier
            left join classifier.sensorCatalog sensor
            order by classifier.code
            """)
    List<ClassifierOptionProjection> findAllOptions();

    /**
     * Состав системы для раскрытия полей выбора датчиков и приборов:
     * род датчика (sensorCatalog) либо прибор-классификатор.
     * Используется в форме заказа покупателя при выборе типа «Система».
     */
    @Query("""
            select component.sensorCatalog.id as sensorCatalogId,
                   sensor.name as sensorCatalogName,
                   component.componentClassifier.id as componentClassifierId,
                   componentClassifier.code as componentCode,
                   componentClassifier.name as componentName
            from SystemComponent component
            left join component.sensorCatalog sensor
            left join component.componentClassifier componentClassifier
            where component.system.id = :systemId
            order by component.position
            """)
    List<SystemComponentProjection> findSystemComponents(
            @Param("systemId") Long systemId
    );

    boolean existsByCode(Integer code);
    boolean existsByCodeAndIdNot(Integer code, Long id);

    /**
     * Ставит (или снимает) стартовый номер ряда классификатора
     * (миграция V86).
     *
     * Точечный UPDATE, а не сохранение сущности: поле служебное, и
     * запись всей сущности зацепила бы состав и состав системы, которые
     * администратор этого раздела не видит и менять не вправе.
     *
     * Null допустим и означает «ряд начинается с единицы» — так же
     * читает пустое значение {@code ProductClassifier#getStartSerialOrOne}.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update ProductClassifier classifier
            set classifier.startSerial = :startSerial
            where classifier.id = :id
            """)
    int updateStartSerial(
            @Param("id") Long id,
            @Param("startSerial") Integer startSerial
    );

    /**
     * Снижает стартовые номера классификаторов одного рода датчиков
     * (миграция V86).
     *
     * Ряд датчиков сквозной на весь род (V27), и старт ряда — наибольший
     * из заданных у классификаторов рода. Кнопка «Скинуть до» обязана
     * сбросить ряд целиком: если у соседнего классификатора рода остался
     * прежний (более высокий) старт, сброс выбранного классификатора
     * оставил бы ряд на старом значении — ряд не «начался бы» с нового
     * числа.
     *
     * Меняются только классификаторы с стартом выше нового значения:
     * меньшие старты ряд всё равно не поднимают (ряд начинается с
     * наибольшего), а трогать их — значит переписать чужие значения.
     */
    @Modifying(flushAutomatically = true, clearAutomatically = true)
    @Query("""
            update ProductClassifier classifier
            set classifier.startSerial = :startSerial
            where classifier.sensorCatalog.id = :sensorCatalogId
              and classifier.startSerial > :startSerial
            """)
    int reduceStartSerialBySensorCatalog(
            @Param("sensorCatalogId") Long sensorCatalogId,
            @Param("startSerial") Integer startSerial
    );

    /**
     * Классификаторы для раздела «Стартовые номера серий» (миграция
     * V86).
     *
     * Род датчика подтянут fetch-join'ом: строка таблицы подписывает
     * область нумерации наименованием рода, а open-in-view выключен —
     * без fetch шаблон упал бы на ленивой ссылке.
     *
     * Порядок — тип, затем код: раздел перечисляет сотни изделий, и
     * сгруппированные по виду изделия читаются быстрее, чем перемешанный
     * по коду список.
     */
    @Query("""
            select classifier
            from ProductClassifier classifier
            left join fetch classifier.sensorCatalog
            order by classifier.productType asc, classifier.code asc
            """)
    List<ProductClassifier> findAllForStartSerials();

    /**
     * Наибольший стартовый номер среди классификаторов одного рода
     * датчиков (миграция V86).
     *
     * У датчиков ряд сквозной на весь род (V27): несколько
     * классификаторов выдают номера из одной последовательности, и старт
     * обязан быть общий — наибольший из заданных. Иначе классификатор с
     * меньшим стартом выдал бы номер, который сосед по роду уже считает
     * пройденным, и задвоенного номера не поймал бы даже уникальный ключ
     * (он запрещает повтор, а не возвращает ленту назад).
     *
     * null — старт не задан ни у одного классификатора рода, то есть
     * ряд начинается с единицы.
     */
    @Query("""
            select max(classifier.startSerial)
            from ProductClassifier classifier
            where classifier.sensorCatalog.id = :sensorCatalogId
            """)
    Integer findMaxStartSerialBySensorCatalog(
            @Param("sensorCatalogId") Long sensorCatalogId
    );

    /**
     * Классификаторы указанного типа, в наименовании которых
     * содержится обозначение (без учёта регистра).
     *
     * Нужен сопоставлению выгрузки 1С с номенклатурой: в тексте
     * «Подсборка ЯТВ11Р 469155.037» обозначение «ЯТВ11Р» ищется среди
     * ячеек, приборов и систем. Поиск по датчикам не идёт: датчик
     * разбирается матчером номенклатуры по полному обозначению, где
     * важна позиция параметров, а не просто вхождение подстроки.
     *
     * Граница вхождения (за обозначением не должна идти цифра)
     * проверяется вызывающей стороной — тот же признак, что у
     * комплектования склада: «ЯПР2» — подстрока «ЯПР20М».
     */
    @Query("""
            select classifier
            from ProductClassifier classifier
            left join fetch classifier.sensorCatalog
            where classifier.productType = :productType
              and lower(classifier.name)
                  like lower(concat('%', :token, '%'))
            order by classifier.code asc
            """)
    List<ProductClassifier> findByNameContaining(
            @Param("productType") ru.company.production.entity.ProductType productType,
            @Param("token") String token
    );

    /**
     * Ячейки классификатора, в наименовании которых встречается
     * обозначение из наименования операции.
     *
     * Нужен разделу комплектования: операция склада называется
     * «Комплектование ЯПР20», и по этому обозначению склад обязан
     * понять, какие ячейки к ней подходят, — в классификаторе за
     * «ЯПР20» стоят «ЯПР20М» и «ЯПР20МД».
     *
     * Тип CELL задан в запросе, а не берётся на стороне сервиса:
     * обозначение операции обязано называть ячейку, а попадание в
     * выдачу датчика или системы смысла бы не имело — привязать их к
     * заказ-комплектующему нельзя и раньше.
     *
     * Границу вхождения (после обозначения не должно стоять цифры)
     * доводит сервис: «ЯПР2» — подстрока «ЯПР20», и без границы
     * операция на ЯПР2 приняла бы ячейки ЯПР20.
     */
    @Query("""
            select classifier
            from ProductClassifier classifier
            where classifier.productType =
                    ru.company.production.entity.ProductType.CELL
              and lower(classifier.name)
                  like lower(concat('%', :token, '%'))
            order by classifier.code asc
            """)
    List<ProductClassifier> findCellsByNameContaining(
            @Param("token") String token
    );

    /*
     * Глобальный поиск изделий классификатора.
     *
     * Ищем по коду изделия (число приводят к строке), его
     * наименованию и роду датчика: у изделия типа «Датчик» своего
     * наименования нет, и искать нужно по справочнику родов.
     */
    @Query("""
            select classifier.id as id,
                   classifier.code as code,
                   classifier.productType as productType,
                   classifier.name as name,
                   sensor.name as sensorClassName
            from ProductClassifier classifier
            left join classifier.sensorCatalog sensor
            where cast(classifier.code as string)
                        like concat('%', :term, '%')
               or lower(classifier.name)
                        like lower(concat('%', :term, '%'))
               or lower(sensor.name)
                        like lower(concat('%', :term, '%'))
            order by classifier.code
            """)
    List<ClassifierSearchView> search(
            @Param("term") String term,
            Pageable pageable
    );
}