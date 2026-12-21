package ru.company.production.service;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.company.production.dto.StartSerialRowView;
import ru.company.production.entity.ProductClassifier;
import ru.company.production.entity.ProductType;
import ru.company.production.repository.ProductClassifierRepository;
import ru.company.production.repository.ProductSerialRepository;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Раздел администратора «Стартовые номера серий» (миграция V86).
 *
 * Серийные номера в пред-БД уже были выданы, и новая база не имеет права
 * их задваивать. Ряд нумерации привязан к классификатору, а у датчиков —
 * к роду (V27), поэтому стартовый номер задают вручную и именно по
 * каждому классификатору; без задания ряд начинается с единицы.
 *
 * ПОЧЕМУ ЭФФЕКТИВНЫЙ СТАРТ СЧИТАЕТСЯ ПО РОДУ. Классификаторы одного рода
 * датчиков выдают номера из одной последовательности: если соседу по роду
 * поставить старт ниже, он получит номер, который другой классификатор
 * того же рода уже считает пройденным. Поэтому для SENSOR действует
 * наибольший из заданных по роду стартов, и раздел показывает это
 * отдельно (поле effectiveStart), чтобы администратор видел, какое
 * значение действительно определит выдачу.
 *
 * ПОЧЕМУ РЯД МОЖНО СКИНУТЬ. Стартовый номер — начало ряда, а не просто
 * нижняя граница: выдача берёт первый свободный номер от старта вверх,
 * пропуская занятые номера реестра. Поэтому сброс старта вниз («Скинуть
 * до») возвращает в оборот номера, освобождённые удалением заказов, и
 * ряд действительно начинается с нового значения. Сброс ниже текущего
 * старта проверяет промежуток: номера, взятые в работу (проведены
 * операции или заказ по ним не удалён), сбросить не дают.
 */
@Service
@RequiredArgsConstructor
public class StartSerialService {

    /** Верхняя граница пятизначной серии (chk_product_serial_range). */
    private static final int MAX_SERIAL = SerialNumbering.MAX_SERIAL;

    private final ProductClassifierRepository classifierRepository;
    private final ProductSerialRepository serialRepository;

    /**
     * Стартовый номер, с которого реально начнётся выдача ряда.
     *
     * Нужен всем трём местам выдачи номера (SerialIssueService,
     * ProductionOrderService, CellReceivingService), иначе каждое
     * считало бы старт по-своему и ряд получил бы задвоенный номер
     * именно там, где этого не поймает уникальный ключ: он запрещает
     * повтор, а не возвращает ленту назад.
     *
     * Для датчика берётся наибольший из заданных по роду — ряд у
     * классификаторов одного рода сквозной (V27), и старт ниже чужого
     * не сработал бы: сосед по роду считает этот номер пройденным.
     */
    public static int resolve(
            ProductClassifier classifier,
            ProductClassifierRepository repository
    ) {

        if (classifier == null) {
            return 1;
        }

        if (classifier.getProductType() == ProductType.SENSOR
                && classifier.getSensorCatalog() != null
                && classifier.getSensorCatalog().getId() != null) {

            Integer kindMax = repository.findMaxStartSerialBySensorCatalog(
                    classifier.getSensorCatalog().getId()
            );

            return kindMax == null || kindMax < 1
                    ? 1
                    : kindMax;
        }

        return classifier.getStartSerialOrOne();
    }

    /**
     * Перечень раздела: все классификаторы с заданным стартом, занятым
     * максимумом ряда и номером, который выдаст система сейчас.
     */
    @Transactional(readOnly = true)
    public List<StartSerialRowView> findRows() {

        List<ProductClassifier> classifiers =
                classifierRepository.findAllForStartSerials();

        Map<String, Integer> maxByNumberingKey = maxSerialsOf(classifiers);

        Map<Long, Integer> startBySensorCatalog =
                sensorStarts(classifiers);

        /*
         * Следующий номер считается один раз на область нумерации:
         * у датчиков ряд общий на род, и запрос на каждый классификатор
         * рода дал бы сотни одинаковых выборок.
         */
        Map<String, Integer> nextByNumberingKey = new LinkedHashMap<>();

        return classifiers.stream()
                .map(classifier -> {
                    String numberingKey =
                            SerialNumbering.keyFor(classifier);

                    int effective = effectiveStart(
                            classifier, startBySensorCatalog
                    );

                    int maxUsed = maxByNumberingKey
                            .getOrDefault(numberingKey, 0);

                    int next = nextByNumberingKey.computeIfAbsent(
                            numberingKey,
                            key -> firstFreeSerial(
                                    key, effective, maxUsed
                            )
                    );

                    return StartSerialRowView.of(
                            classifier,
                            effective,
                            maxUsed,
                            next
                    );
                })
                .toList();
    }

    /**
     * Первый свободный номер ряда, начиная со старта.
     *
     * Ряд начинается со стартового номера и идёт вверх, пропуская
     * занятые номера реестра: так сброс старта возвращает в оборот
     * номера, освобождённые удалением заказов, не задваивая
     * существующие.
     *
     * Выше занятого максимума номеров нет по определению — выборка
     * реестра нужна только когда старт ниже максимума.
     */
    private int firstFreeSerial(
            String numberingKey,
            int start,
            int maxUsed
    ) {

        if (start > maxUsed) {
            return start;
        }

        Set<Integer> used = new HashSet<>(
                serialRepository.findSerialsInRange(
                        numberingKey, start, maxUsed
                )
        );

        int candidate = start;

        while (candidate <= maxUsed && used.contains(candidate)) {
            candidate++;
        }

        return candidate;
    }

    /**
     * Ставит стартовый номер классификатора.
     *
     * Пустое значение снимает ограничение — ряд снова начинается с
     * единицы (или с наибольшего старта по роду для датчика).
     */
    @Transactional
    public ProductClassifier save(Long classifierId, Integer startSerial) {

        ProductClassifier classifier = classifierRepository
                .findById(classifierId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Классификатор не найден"
                ));

        Integer value = normalize(startSerial);

        if (value != null && value > MAX_SERIAL) {
            throw new IllegalArgumentException(
                    "Стартовый номер «" + value + "» больше допустимого "
                            + MAX_SERIAL + ": серия пятизначная"
            );
        }

        classifierRepository.updateStartSerial(classifierId, value);

        return classifier;
    }

    /**
     * Сбрасывает стартовый номер к указанному значению («Скинуть
     * до»).
     *
     * Отлично от {@link #save} двумя правилами:
     *
     *   * сброс проверяет промежуток от нового старта до текущего:
     *     номера, взятые в работу (проведены операции или заказ по ним
     *     не удалён), делают сброс невозможным — иначе ряд начал бы
     *     заново там, где работа уже ведётся;
     *   * у датчика ряд сквозной на весь род (V27), и старт ряда —
     *     наибольший из заданных: сброс обязан снизить старты всех
     *     классификаторов рода выше нового значения, иначе соседний
     *     классификатор удержал бы ряд на прежнем старте.
     *
     * Пустое значение не принимается: «скинуть» — это действие к
     * конкретному числу, а не снятие старта (для этого есть
     * пустое поле формы сохранения).
     */
    @Transactional
    public ProductClassifier resetTo(Long classifierId, Integer startSerial) {

        ProductClassifier classifier = classifierRepository
                .findById(classifierId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Классификатор не найден"
                ));

        if (startSerial == null || startSerial < 1) {
            throw new IllegalArgumentException(
                    "Укажите номер, до которого сбрасывать стартовый"
            );
        }

        if (startSerial > MAX_SERIAL) {
            throw new IllegalArgumentException(
                    "Стартовый номер «" + startSerial + "» больше "
                            + "допустимого " + MAX_SERIAL
                            + ": серия пятизначная"
            );
        }

        assertRangeFree(classifier, startSerial);

        /*
         * Род датчиков: старт ряда — наибольший из заданных. Снижаем
         * все старты рода выше нового значения, иначе ряд остался бы
         * на прежнем старте из-за соседнего классификатора.
         */
        if (classifier.getProductType() == ProductType.SENSOR
                && classifier.getSensorCatalog() != null
                && classifier.getSensorCatalog().getId() != null) {

            classifierRepository.reduceStartSerialBySensorCatalog(
                    classifier.getSensorCatalog().getId(),
                    startSerial
            );
        }

        classifierRepository.updateStartSerial(classifierId, startSerial);

        return classifier;
    }

    /**
     * Проверка «номера между новым и текущим стартом свободны».
     *
     * Промежуток — от нового старта до ТЕКУЩЕГО старта ряда (а не до
     * занятого максимума): номера выше текущего старта ряд и так не
     * трогает, их занятость сбросу не мешает. В самом промежутке
     * могут остаться серийники, взятые в работу, — сброс через них
     * вернул бы ряд в место, где работа уже ведётся.
     *
     * Выше текущего старта проверка не нужна: это не сброс вниз.
     */
    private void assertRangeFree(
            ProductClassifier classifier,
            int startSerial
    ) {

        int currentStart = resolve(classifier, classifierRepository);

        if (startSerial >= currentStart) {
            return;
        }

        String numberingKey = SerialNumbering.keyFor(classifier);

        List<Integer> busy = serialRepository
                .findBusySerialsInRange(
                        numberingKey,
                        startSerial,
                        currentStart - 1
                );

        if (!busy.isEmpty()) {
            throw new IllegalArgumentException(
                    "Сброс до " + startSerial + " невозможен: номера "
                            + busy.stream().map(String::valueOf)
                                  .reduce((a, b) -> a + ", " + b)
                                  .orElse("")
                            + " взяты в работу — проведены операции "
                            + "или заказ по ним не удалён"
            );
        }
    }

    /**
     * Заданный старт, который реально определит выдачу.
     *
     * Для датчика это наибольший из заданных по роду (общий ряд), для
     * остальных типов — старт самого классификатора.
     */
    private static int effectiveStart(
            ProductClassifier classifier,
            Map<Long, Integer> startBySensorCatalog
    ) {

        if (classifier.getProductType() == ProductType.SENSOR
                && classifier.getSensorCatalog() != null
                && classifier.getSensorCatalog().getId() != null) {

            return startBySensorCatalog
                    .getOrDefault(
                            classifier.getSensorCatalog().getId(), 1
                    );
        }

        return classifier.getStartSerialOrOne();
    }

    /**
     * Наибольший заданный старт по каждому роду датчиков — одним
     * обращением к справочнику.
     *
     * Отдельный запрос на род означал бы столько же обращений, сколько
     * родов в справочнике, тогда как весь перечень читается одной
     * выборкой классификаторов.
     */
    private Map<Long, Integer> sensorStarts(
            List<ProductClassifier> classifiers
    ) {

        Set<Long> sensorCatalogIds = new LinkedHashSet<>();

        for (ProductClassifier classifier : classifiers) {
            if (classifier.getProductType() == ProductType.SENSOR
                    && classifier.getSensorCatalog() != null
                    && classifier.getSensorCatalog().getId() != null) {

                sensorCatalogIds.add(
                        classifier.getSensorCatalog().getId()
                );
            }
        }

        Map<Long, Integer> result = new LinkedHashMap<>();

        for (Long sensorCatalogId : sensorCatalogIds) {
            Integer max = classifierRepository
                    .findMaxStartSerialBySensorCatalog(sensorCatalogId);

            result.put(
                    sensorCatalogId,
                    max == null || max < 1 ? 1 : max
            );
        }

        return result;
    }

    /**
     * Занятые максимумы по всем областям нумерации перечня — одним
     * запросом.
     *
     * Классификаторов в справочнике сотни, и запрос на каждый превратил
     * бы страницу в сотни обращений к базе.
     */
    private Map<String, Integer> maxSerialsOf(
            List<ProductClassifier> classifiers
    ) {

        Set<String> keys = new LinkedHashSet<>();

        for (ProductClassifier classifier : classifiers) {
            keys.add(SerialNumbering.keyFor(classifier));
        }

        Map<String, Integer> result = new LinkedHashMap<>();

        if (keys.isEmpty()) {
            return result;
        }

        for (ProductSerialRepository.NumberingMaxView view
                : serialRepository.findMaxSerialsByNumberingKeys(keys)) {

            result.put(
                    view.getNumberingKey(),
                    view.getMaxSerial() == null ? 0 : view.getMaxSerial()
            );
        }

        return result;
    }

    /**
     * Разбор введённого значения: пустое и нулевое читаются как «не
     * задан», поэтому ряд стартует с единицы.
     */
    private static Integer normalize(Integer startSerial) {
        if (startSerial == null || startSerial < 1) {
            return null;
        }

        return startSerial;
    }
}
