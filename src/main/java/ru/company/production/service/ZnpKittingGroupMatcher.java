package ru.company.production.service;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.company.production.entity.OperationName;
import ru.company.production.entity.OperationTypeCode;
import ru.company.production.entity.TechProcessKittingGroup;
import ru.company.production.entity.TechProcessOperation;
import ru.company.production.repository.TechProcessClassifierRepository;
import ru.company.production.repository.TechProcessKittingGroupRepository;
import ru.company.production.repository.TechProcessOperationRepository;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Группы комплектования маршрута изделия и их сопоставление
 * с изделиями выгрузки 1С.
 *
 * Методика сопоставления ЗНП изменилась: раньше операция хранила
 * название изделия сама, теперь его носит группа комплектования
 * маршрута. Операция комплектования ссылается на слот группы, а
 * слот — это то, что технолог выбирает в выпадающем списке.
 *
 * Разбор при парсинге идёт сверху вниз:
 *
 *   1. система;
 *   2. датчики, которые могут входить в систему по классификатору;
 *   3. классификатор датчика и его базовый маршрут;
 *   4. группы комплектования маршрута — их названия сверяются
 *      с наименованием ЗНП в выгрузке.
 *
 * Сервис только читает маршрут и сравнивает тексты: привязка
 * остаётся в {@link ZnpImportService}, где есть серийники и заказы.
 */
@Service
@RequiredArgsConstructor
public class ZnpKittingGroupMatcher {

    private final TechProcessKittingGroupRepository groupRepository;
    private final TechProcessOperationRepository nodeRepository;
    private final TechProcessClassifierRepository classifierLinkRepository;

    /**
     * Группа комплектования маршрута вместе с её операцией.
     *
     * @param slot          номер слота (1..10)
     * @param name          название группы
     * @param itemName      название изделия для привязки к ЗНП
     * @param operationId   операция комплектования группы; null,
     *                      если маршрут ещё не сохранён
     * @param operationLabel подпись операции для страницы привязки
     */
    public record KittingGroup(
            int slot,
            String name,
            String itemName,
            Long operationId,
            String operationLabel,
            List<Long> operationIds,
            List<String> operationLabels
    ) {

        /** Название, по которому группу сверяют с выгрузкой. */
        public String matchTitle() {
            return itemName == null || itemName.isBlank()
                    ? name
                    : itemName;
        }

        /**
         * Все операции группы.
         *
         * Заказ-комплектующий закрывает группу целиком: в маршруте на
         * одну группу может стоять несколько комплектовочных операций
         * (например, комплектование изделия и комплектование ячеек
         * под него), и склад обязан увидеть каждую из них, а не только
         * первую.
         */
        public List<Long> operations() {
            return operationIds;
        }
    }

    /**
     * Группы базового маршрута изделия с их операциями.
     *
     * Порядок — по слоту. У группы все её комплектовочные операции,
     * по порядку маршрута: первая идёт подписью группы, остальные —
     * составом, который закрывает заказ-комплектующий группы.
     */
    @Transactional(readOnly = true)
    public List<KittingGroup> groupsOf(Long classifierId) {

        if (classifierId == null) {
            return List.of();
        }

        List<TechProcessKittingGroup> groups =
                groupRepository.findBasicByClassifier(classifierId);

        Map<Integer, List<TechProcessOperation>> bySlot =
                new LinkedHashMap<>();

        for (TechProcessOperation node : nodeRepository
                .findBasicProcessKittingByClassifier(
                        classifierId,
                        OperationTypeCode.kittingCodes()
                                .stream()
                                .map(Enum::name)
                                .toList()
                )) {

            Integer slot = node.getKittingGroupSlot();

            if (slot == null) {
                continue;
            }

            bySlot
                    .computeIfAbsent(slot, key -> new ArrayList<>())
                    .add(node);
        }

        List<KittingGroup> result = new ArrayList<>();

        for (TechProcessKittingGroup group : groups) {

            List<TechProcessOperation> nodes = bySlot.getOrDefault(
                    group.getSlot(), List.of()
            );

            TechProcessOperation first = nodes.isEmpty()
                    ? null
                    : nodes.get(0);

            List<Long> ids = new ArrayList<>();
            List<String> labels = new ArrayList<>();

            for (TechProcessOperation node : nodes) {
                ids.add(node.getOperation().getId());
                labels.add(operationLabel(node));
            }

            result.add(new KittingGroup(
                    group.getSlot(),
                    group.getName(),
                    group.getItemName(),
                    first == null ? null : first.getOperation().getId(),
                    first == null ? null : operationLabel(first),
                    List.copyOf(ids),
                    List.copyOf(labels)
            ));
        }

        return result;
    }

    /**
     * Группа, которой принадлежит операция маршрута; null, если
     * операция не стоит ни в одном слоте.
     *
     * Нужна при ручном выборе: диспетчер называет операцию позиции,
     * а закрывать заказ-комплектующий обязан группу целиком.
     */
    public KittingGroup groupOf(Long operationId,
                                List<KittingGroup> groups) {

        if (operationId == null || groups.isEmpty()) {
            return null;
        }

        for (KittingGroup group : groups) {
            if (group.operationIds().contains(operationId)) {
                return group;
            }
        }

        return null;
    }

    /**
     * Слот группы, отмеченной «Основной датчик», у базового
     * маршрута изделия; null, если отметки нет.
     *
     * Отметка одна на весь маршрут: ЗНП этой группы включает
     * головной датчик, поэтому его серийник привязывается к заказу
     * именно этой группы операций.
     */
    @Transactional(readOnly = true)
    public Integer mainSensorGroupSlot(Long classifierId) {

        if (classifierId == null) {
            return null;
        }

        return classifierLinkRepository
                .findBasicForClassifier(classifierId)
                .map(link -> link.getTechProcess().getMainSensorGroupSlot())
                .orElse(null);
    }

    /**
     * Группа, название которой соответствует изделию строки выгрузки.
     *
     * Сверяют именно название изделия группы: это то, что технолог
     * вписывает по наименованию ЗНП из выгрузки. Название группы
     * (без изделия) служит запасным вариантом — старым маршрутам его
     * заполнили первыми.
     *
     * Сравнение по вхождению: выгрузка печатает изделие с параметрами
     * («Датчик ДТМ3-10 термоэлемент»), а группа описывает его коротко
     * («термоэлемент»).
     */
    public KittingGroup match(String productLabel, List<KittingGroup> groups) {

        if (productLabel == null || productLabel.isBlank() || groups.isEmpty()) {
            return null;
        }

        String source = normalize(productLabel);

        KittingGroup fallback = null;

        for (KittingGroup group : groups) {
            String title = normalize(group.matchTitle());

            if (title.isEmpty()) {
                continue;
            }

            if (source.equals(title)) {
                return group;
            }

            if (source.contains(title) || title.contains(source)) {
                return group;
            }

            if (fallback == null) {
                fallback = group;
            }
        }

        return null;
    }

    /**
     * Подпись операции для страницы привязки: код и наименование.
     */
    private static String operationLabel(TechProcessOperation node) {

        OperationName name = node.getOperation().getOperationName();

        if (name == null) {
            return "Операция №" + node.getOperation().getId();
        }

        return name.getCode() == null || name.getCode().isBlank()
                ? name.getName()
                : name.getCode() + " · " + name.getName();
    }

    /**
     * Текст к сравнению: регистр и повторы пробелов не значат,
     * ё и е в выгрузке и в справочнике встречаются по-разному.
     */
    private static String normalize(String value) {
        return value
                .toLowerCase()
                .replace('ё', 'е')
                .replaceAll("\\s+", " ")
                .trim();
    }
}
