package ru.company.production.service;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.company.production.entity.ProductClassifier;
import ru.company.production.repository.ProductClassifierRepository;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Подбор действующей ячейки по наименованию позиции приходного ордера.
 *
 * Нужен импорту ордеров из 1С и решает ровно один вопрос: является ли
 * поступившая позиция ячейкой или подсборкой из справочника
 * классификаторов. Ответ определяет назначение строки: у ячейки есть
 * код изделия и префикс серийного номера, поэтому склад может завести
 * на неё черновик оприходования; у остального их нет, и позиция идёт
 * заявкой на входной контроль БВК.
 *
 * Перебираются только ячейки ({@code ProductType.CELL}): приход
 * датчика, прибора или системы черновиком оприходования не оформляют,
 * и подобрать их здесь значило бы увести позицию в складской реестр,
 * где ей не место.
 *
 * Обозначение обязано совпасть с границей слова: «ЯПР2» — подстрока
 * «ЯПР20М», и без проверки границы позиция на ЯПР2 получила бы черновик
 * чужой ячейки. Границу считает {@link
 * WarehouseKittingService#designationIn} — то же правило, что у
 * комплектования склада и у подбора ЗНП, поэтому оно не дублируется.
 *
 * Совпадений несколько — подбор не угадывает: варианты возвращаются
 * диспетчеру списком, и он выбирает изделие сам либо оставляет строку
 * комплектующим.
 */
@Service
@RequiredArgsConstructor
public class OrderProductMatcher {

    /**
     * Обозначение изделия: слово с буквой в начале и цифрой внутри.
     *
     * Голая цифра и обозначение конструкторского документа
     * («468347.009») в выборку не попадают — они начинаются с цифры,
     * а в наименовании ячейки таких токенов нет. Дефис разрешён внутри
     * слова: «ЯПР61-2» выгружается именно так.
     */
    private static final Pattern DESIGNATION =
            Pattern.compile("[А-Яа-яA-Za-z][А-Яа-яA-Za-z0-9-]*\\d+"
                    + "[А-Яа-яA-Za-z0-9-]*");

    /**
     * Служебные слова, которые выглядят как обозначение, но изделием
     * не являются: «Изм.7», «Лит.2», «поз.45».
     */
    private static final Pattern DESIGNATION_STOP =
            Pattern.compile("(?i)^(изм|лит|поз|poz|pos)[.)\\-_]?");

    /**
     * Слово «подсборка» в любой форме: «Подсборка», «подсборки»,
     * «подсборку».
     */
    private static final Pattern SUBASSEMBLY_WORD =
            Pattern.compile("(?i)подсборк");

    private final ProductClassifierRepository classifierRepository;

    /**
     * Результат подбора ячейки.
     *
     * @param classifier найденная ячейка; null — не подобрана
     * @param label      готовая подпись «5004 — ПВБ1»
     * @param token      обозначение, по которому нашли ячейку
     * @param variants   подписи кандидатов, если совпадений несколько
     * @param problem    почему подбор не удался — видно диспетчеру
     */
    public record CellMatch(
            ProductClassifier classifier,
            String label,
            String token,
            List<String> variants,
            String problem
    ) {

        /** Подобрана ли ячейка — единственный признак успеха. */
        public boolean matched() {
            return classifier != null;
        }

        /** Совпадений несколько: диспетчер выбирает сам. */
        public boolean ambiguous() {
            return !matched() && variants != null && !variants.isEmpty();
        }

        static CellMatch none(String problem) {
            return new CellMatch(null, null, null, List.of(), problem);
        }
    }

    /**
     * Подбирает ячейку по наименованию позиции.
     *
     * Исключений наружу метод не бросает: неподобранная позиция —
     * штатный результат (в приходных ордерах встречаются материалы,
     * работы и позиции, которых нет в классификаторе), и очередь
     * обязана показать причину, а не упасть.
     */
    @Transactional(readOnly = true)
    public CellMatch matchCell(String productName) {

        if (productName == null || productName.isBlank()) {
            return CellMatch.none("в позиции нет наименования");
        }

        List<String> tokens = designations(productName);

        if (tokens.isEmpty()) {
            return CellMatch.none(
                    "в наименовании «" + productName
                            + "» нет обозначения ячейки"
            );
        }

        for (String token : tokens) {

            for (String probe : probes(token)) {

                CellMatch found = findByToken(probe);

                if (found != null) {
                    return found;
                }
            }
        }

        return CellMatch.none(
                "обозначение «" + tokens.get(0)
                        + "» не найдено среди действующих ячеек"
        );
    }

    /**
     * Ячейка по обозначению: единственное совпадение — успех,
     * несколько — список кандидатов.
     */
    private CellMatch findByToken(String token) {

        List<ProductClassifier> candidates = classifierRepository
                .findCellsByNameContaining(token)
                .stream()
                .filter(classifier -> WarehouseKittingService.designationIn(
                        classifier.getDisplayName(), token
                ))
                .toList();

        if (candidates.isEmpty()) {
            return null;
        }

        if (candidates.size() == 1) {
            ProductClassifier classifier = candidates.get(0);

            return new CellMatch(
                    classifier,
                    label(classifier),
                    token,
                    List.of(),
                    null
            );
        }

        return new CellMatch(
                null,
                null,
                token,
                candidates.stream().map(OrderProductMatcher::label).toList(),
                "обозначению «" + token + "» соответствует "
                        + candidates.size() + " ячейки: выберите изделие"
        );
    }

    /** Подпись ячейки для таблицы очереди: «5004 — ПВБ1». */
    public static String label(ProductClassifier classifier) {

        String name = classifier.getDisplayName();

        return classifier.getCode() + " — "
                + (name == null || name.isBlank()
                    ? "ячейка без наименования" : name.trim());
    }

    /**
     * Есть ли в тексте слово «подсборка».
     *
     * Признак берётся из исходного наименования, а не из подобранной
     * ячейки: 1С печатает «Подсборка ЯПР56», и слово стоит рядом с
     * обозначением, тогда как в классификаторе за ЯПР56 стоит просто
     * наименование изделия.
     */
    public static boolean mentionsSubassembly(String productName) {
        return productName != null
                && SUBASSEMBLY_WORD.matcher(productName).find();
    }

    /**
     * Обозначения из наименования — длинные вперёд.
     *
     * Порядок важен: в «ЯПР61-2» паттерн отдаёт одно слово, а
     * служебные токены («Изм.3», «Лит.2») отсекаются — цифра в них
     * есть, ячейки в них нет.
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

        found.sort(Comparator.comparingInt(String::length).reversed());

        return found;
    }

    /**
     * Варианты поиска по обозначению: целиком, затем база до дефиса.
     *
     * Выгрузка печатает позицию с параметром («ЯПР61-2»), а
     * классификатор описывает изделие базовым наименованием («ЯПР61»),
     * поэтому сначала ищется весь токен, а иначе его первая часть.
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
}
