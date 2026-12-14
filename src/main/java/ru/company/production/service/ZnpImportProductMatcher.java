package ru.company.production.service;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.company.production.entity.ProductClassifier;
import ru.company.production.entity.ProductType;
import ru.company.production.entity.SensorCatalog;
import ru.company.production.repository.ProductClassifierRepository;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Подбор изделия классификатора по тексту выгрузки 1С.
 *
 * Нужен трём местам раздела импорта, и все три обязаны думать
 * одинаково:
 *
 *   * предзаполнение формы группового ЗНП — строка «Подсборка
 *       ЯТВ11Р 469155.037» должна привести форму к ячейке ЯТВ11Р,
 *       а не оставить диспетчера сверять обозначение с файлом;
 *   * разбор дерева на странице привязки — диспетчер видит, чем
 *       каждый заказ выгрузки является в их номенклатуре;
 *   * отбор выпусков — в список попадают только те ЗП, чьи датчики
 *       или системы соответствуют распаршенному изделию.
 *
 * Порядок разбора сверху вниз, как и читает выгрузку человек:
 *
 *   1. Датчик. Полное обозначение датчика разбирает
 *      {@link SensorClassifierMatcher} — род ищет по началу
 *      наименования, исполнение по значимым параметрам. Это самый
 *      точный признак, поэтому он пробуется первым.
 *   2. Система ДТМ3 по исполнению. У этого обозначения в
 *      классификаторе пять систем (3004–3008), и различает их
 *      исполнение, записанное прямо в наименовании выгрузки
 *      («ДТМ3 Исполнение 0») — см. {@link #matchSystemExecution}.
 *   3. Обозначение изделия. Остальные виды (ячейка, прибор, система)
 *      в выгрузке названы коротким обозначением — «ЯТВ11Р», «ДУУ4МА»,
 *      «БУЭП-2». Такое обозначение ищется в наименованиях
 *      классификаторов, причём сначала берётся токен целиком, а затем
 *      его база до первого дефиса: в классификаторе «ДУУ2М-01-1» и
 *      «ДУУ2М» — одно и то же изделие на разных стадиях описания.
 *
 * Обозначение обязано совпасть с границей слова: «ЯПР2» — подстрока
 * «ЯПР20М», и без проверки границы строка выгрузки на ЯПР2 подобрала
 * бы чужую ячейку. Тот же признак, что у комплектования склада
 * (WarehouseKittingService), поэтому правило не дублируется.
 *
 * Совпадений несколько — подбор не угадывает: варианты возвращаются
 * диспетчеру списком, и он выбирает изделие сам.
 */
@Service
@RequiredArgsConstructor
public class ZnpImportProductMatcher {

    private final ProductClassifierRepository classifierRepository;
    private final SensorClassifierMatcher sensorClassifierMatcher;

    /**
     * Обозначение изделия: слово с буквой в начале и цифрой внутри.
     *
     * Голая цифра и обозначение конструкторского документа
     * («469155.037») в выборку не попадают — они начинаются с цифры.
     * Дефис разрешён внутри слова: модель «БУЭП-2» и исполнение
     * «ДУУ2М-01-1» выгружаются именно так, а без дефиса в первом
     * классе паттерн разрезал бы их на бессмысленные куски.
     */
    private static final Pattern DESIGNATION =
            Pattern.compile("[А-Яа-яA-Za-z][А-Яа-яA-Za-z0-9-]*\\d+"
                    + "[А-Яа-яA-Za-z0-9-]*");

    /**
     * Служебные слова выгрузки, которые выглядят как обозначение, но
     * изделием не являются: «Изм.7», «Лит.2», «поз.45».
     */
    private static final Pattern DESIGNATION_STOP =
            Pattern.compile("(?i)^(изм|лит|поз|poz|pos)[.)\\-_]?");

    /**
     * Исполнение системы сразу за обозначением: «ДТМ3 Исполнение 0»,
     * «ДТМ3 исп. 1».
     *
     * Разделитель между обозначением и словом «исполнение» в выгрузке
     * разный: пробел у «ДТМ3 Исполнение 0» и дефис у «ДТМ3-Исполнение
     * 0», поэтому он здесь, а не в слове.
     */
    private static final Pattern DTM3_EXECUTION =
            Pattern.compile("(?iu)ДТМ3[\\s-]*(?:исполнение|исп)\\.?\\s*(\\d+)");

    /**
     * Код системы ДТМ3 по исполнению из выгрузки.
     *
     * Обозначение «ДТМ3» носят пять систем (3004–3008, миграция V68),
     * и по одному обозначению подбор неоднозначен. Выгрузка различает
     * их исполнением: «Исполнение 0» — система ДТМ3 (3004),
     * «Исполнение 1» — система ДТМ3-01 (3005), и так до 3008.
     *
     * Код задаёт администратор, поэтому правило держится на коде, а не
     * на наименовании: переименование системы не должно ломать подбор.
     */
    private static final Map<Integer, Integer> DTM3_SYSTEM_CODES = Map.of(
            0, 3004,
            1, 3005,
            2, 3006,
            3, 3007,
            4, 3008
    );

    /** Обозначение системы, по которому она ищется в классификаторе. */
    private static final String DTM3_TOKEN = "ДТМ3";

    /**
     * Виды, перебираемые после датчика, от самого массового к
     * самому общему.
     *
     * Датчик здесь не проходит: его разбирает матчер по роду, и
     * подстрока вроде «ДУУ2М» в наименовании рода уловила бы
     * произвольное исполнение.
     */
    private static final ProductType[] FALLBACK_TYPES = {
            ProductType.CELL,
            ProductType.DEVICE,
            ProductType.SYSTEM
    };

    /**
     * Результат подбора.
     *
     * @param classifierId    найденное изделие; null — не подобрано
     * @param code            код классификатора для подписи
     * @param label           готовая подпись «5116 — ЯТВ11Р»
     * @param productType     вид найденного изделия
     * @param sensorCatalogId род найденного датчика — для сверки
     *                        с выпуском по роду, а не по исполнению
     * @param token           обозначение, по которому нашли изделие
     * @param variants        коды-кандидаты, если совпадений несколько
     * @param problem         почему подбор не удался — видно диспетчеру
     */
    public record ProductMatch(
            Long classifierId,
            Integer code,
            String label,
            ProductType productType,
            Long sensorCatalogId,
            String token,
            List<String> variants,
            String problem
    ) {

        /** Подобрано ли изделие — единственный признак успеха. */
        public boolean matched() {
            return classifierId != null;
        }

        /** Совпадений несколько: диспетчер выбирает сам. */
        public boolean ambiguous() {
            return !matched()
                    && variants != null
                    && !variants.isEmpty();
        }

        static ProductMatch none(String problem) {
            return new ProductMatch(
                    null, null, null, null, null, null, List.of(), problem
            );
        }
    }

    /**
     * Подбирает изделие по тексту строки выгрузки.
     *
     * Текст собирается из спецификации и дополнительного описания:
     * 1С печатает наименование изделия в разных уровнях блока, и
     * «Подсборка …» иной раз стоит только в дополнительном описании.
     *
     * Исключений наружу метод не бросает: неподобранное изделие —
     * штатный результат (в выгрузке встречаются позиции, которых нет
     * в классификаторе), и страница обязана показать причину, а не
     * упасть.
     */
    @Transactional(readOnly = true)
    public ProductMatch match(String... texts) {

        String source = join(texts);

        if (source.isEmpty()) {
            return ProductMatch.none("в выгрузке нет наименования изделия");
        }

        ProductMatch sensor = matchSensor(source);

        if (sensor != null) {
            return sensor;
        }

        ProductMatch system = matchSystemExecution(source);

        if (system != null) {
            return system;
        }

        List<String> tokens = designations(source);

        if (tokens.isEmpty()) {
            return ProductMatch.none(
                    "в наименовании «" + source + "» нет обозначения изделия"
            );
        }

        for (String token : tokens) {

            for (String probe : probes(token)) {

                ProductMatch found = findByToken(probe);

                if (found != null) {
                    return found;
                }
            }
        }

        return ProductMatch.none(
                "обозначение «" + tokens.get(0)
                        + "» не найдено в классификаторе"
        );
    }

    /**
     * Датчик: разбор полным обозначением через матчер номенклатуры.
     *
     * Матчер бросает исключение на любом неуспехе — от отсутствия
     * рода до нескольких подходящих исполнений. Здесь это штатный
     * путь: строка выгрузки обязана сначала попробоваться как датчик,
     * а не как изделие.
     */
    private ProductMatch matchSensor(String source) {

        try {
            SensorClassifierMatcher.Match match =
                    sensorClassifierMatcher.match(source);

            return of(
                    match.classifier(),
                    match.sensorClass(),
                    lastToken(source)
            );
        } catch (IllegalArgumentException exception) {
            return null;
        }
    }

    /**
     * Система ДТМ3 по исполнению из наименования выгрузки.
     *
     * Правило срабатывает там, где исполнение записано прямо:
     * «Измеритель температуры многоканальный ДТМ3 Исполнение 0» —
     * система ДТМ3 (3004), «…Исполнение 1» — система ДТМ3-01 (3005),
     * и до 3008. Без слова «исполнение» или с исполнением за пределами
     * справочника систем ДТМ3 метод возвращает null, и подбор идёт
     * прежним путём — по обозначению, с вариантами.
     *
     * Система ищется по обозначению и фильтруется по коду, а не
     * берётся по коду напрямую: код задаёт администратор, и классификатор
     * мог не завестся — тогда подбор обязан остаться неоднозначным, а не
     * падать.
     */
    private ProductMatch matchSystemExecution(String source) {

        Matcher matcher = DTM3_EXECUTION.matcher(source);

        if (!matcher.find()) {
            return null;
        }

        Integer code = DTM3_SYSTEM_CODES.get(execution(matcher.group(1)));

        if (code == null) {
            return null;
        }

        for (ProductClassifier classifier :
                classifierRepository.findByNameContaining(
                        ProductType.SYSTEM, DTM3_TOKEN
                )) {

            if (code.equals(classifier.getCode())) {
                return of(classifier, null, DTM3_TOKEN);
            }
        }

        return null;
    }

    /**
     * Номер исполнения из наименования выгрузки.
     *
     * Число в файле может быть любым, и переполнение означало бы
     * падение страницы привязки из-за опечатки в выгрузке: номер
     * нужен только как ключ правила, и «лишнее» значение в нём
     * просто не найдёт системы.
     */
    private static Integer execution(String group) {

        try {
            return Integer.valueOf(group);
        } catch (NumberFormatException exception) {
            return null;
        }
    }

    /**
     * Изделие по обозначению среди ячеек, приборов и систем.
     *
     * Обозначение ищется как подстрока наименования, но с проверкой
     * границы: «ЯПР2» не должно найти «ЯПР20М».
     */
    private ProductMatch findByToken(String token) {

        for (ProductType type : FALLBACK_TYPES) {

            List<ProductClassifier> candidates = classifierRepository
                    .findByNameContaining(type, token)
                    .stream()
                    .filter(classifier ->
                            WarehouseKittingService.designationIn(
                                    classifier.getDisplayName(), token
                            )
                    )
                    .toList();

            if (candidates.isEmpty()) {
                continue;
            }

            if (candidates.size() == 1) {
                return of(candidates.get(0), null, token);
            }

            return new ProductMatch(
                    null,
                    null,
                    null,
                    type,
                    null,
                    token,
                    candidates.stream()
                            .map(classifier -> classifier.getCode()
                                    + " — "
                                    + classifier.getDisplayName())
                            .toList(),
                    "обозначению «" + token + "» соответствует "
                            + candidates.size() + " изделия"
            );
        }

        return null;
    }

    /**
     * Готовая подпись найденного изделия для формы и таблицы.
     */
    private static ProductMatch of(
            ProductClassifier classifier,
            SensorCatalog sensorClass,
            String token
    ) {
        String name = classifier.getDisplayName();

        String label = sensorClass == null
                ? classifier.getCode() + " — " + (name == null
                    ? "изделие без наименования" : name)
                : classifier.getCode() + " — " + sensorClass.getName()
                    + (name == null || name.isBlank()
                        || sensorClass.getName().contains(name.trim())
                        ? "" : " " + name.trim());

        return new ProductMatch(
                classifier.getId(),
                classifier.getCode(),
                label,
                classifier.getProductType(),
                sensorClass == null ? null : sensorClass.getId(),
                token,
                List.of(),
                null
        );
    }

    /**
     * Обозначения из текста — длинные вперёд.
     *
     * Порядок важен: в «ДУУ2М-01-1» паттерн отдаёт одно слово, а в
     * «Подсборка ЯТВ11Р» — «ЯТВ11Р». Служебные слова («Изм.7»,
     * «Лит.2») отсекаются: цифра в них есть, изделия в них нет.
     */
    private static List<String> designations(String source) {

        List<String> found = new ArrayList<>();

        Matcher matcher = DESIGNATION.matcher(source);

        while (matcher.find()) {

            String token = matcher.group();

            if (DESIGNATION_STOP.matcher(token).find()) {
                continue;
            }

            if (!found.contains(token)) {
                found.add(token);
            }
        }

        found.sort(
                java.util.Comparator.comparingInt(String::length).reversed()
        );

        return found;
    }

    /**
     * Варианты поиска по обозначению: целиком, затем база до дефиса.
     *
     * Выгрузка печатает изделие с параметрами («ДУУ2М-01-1»), а
     * классификатор описывает его родом («Датчик уровня
     * ультразвуковой ДУУ2М») или кратким наименованием («ЯТВ11Р»),
     * поэтому полное совпадение ищет сначала весь токен, а потом его
     * первая часть.
     */
    private static List<String> probes(String token) {

        List<String> probes = new ArrayList<>();

        probes.add(token);

        int dash = token.indexOf('-');

        if (dash > 1) {
            String base = token.substring(0, dash);

            if (!probes.contains(base)) {
                probes.add(base);
            }
        }

        return probes;
    }

    /** Склеивает непустые тексты блока в одну строку поиска. */
    private static String join(String... texts) {

        StringBuilder merged = new StringBuilder();

        for (String text : texts) {
            if (text == null || text.isBlank()) {
                continue;
            }

            if (merged.length() > 0) {
                merged.append(' ');
            }

            merged.append(text.trim());
        }

        return merged.toString().replaceAll("\\s+", " ").trim();
    }

    /** Последнее обозначение текста — для подписи удачного подбора. */
    private static String lastToken(String source) {

        List<String> tokens = designations(source);

        return tokens.isEmpty() ? source : tokens.get(0);
    }
}
