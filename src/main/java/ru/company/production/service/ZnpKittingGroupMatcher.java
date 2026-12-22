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

        /**
         * Название, по которому группу сверяют с выгрузкой.
         *
         * Пустая строка, если оба поля пусты: сравнение пустого
         * с пустым не даст совпадения, но и не упадёт.
         */
        public String matchTitle() {
            if (itemName != null && !itemName.isBlank()) {
                return itemName;
            }

            return name == null ? "" : name;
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

        /*
         * Загружаем группы из любого активного маршрута изделия,
         * а не только базового: если технолог создал ТП с группами,
         * но не назначил его базовым, группы всё равно должны
         * находиться при разборе дерева выгрузки.
         */
        List<TechProcessKittingGroup> groups =
                groupRepository.findAnyActiveByClassifier(classifierId);

        Map<Integer, List<TechProcessOperation>> bySlot =
                new LinkedHashMap<>();

        /*
         * Загружаем операции из любого активного маршрута, а не только
         * базового: если технолог создал ТП с операциями, но не
         * назначил его базовым, операции всё равно должны находиться
         * при разборе дерева выгрузки.
         *
         * Перечень — groupSlotCodes(): в группу «Система» входит
         * «Комплектование прибора для системы», и без него группа
         * осталась бы без операций.
         */
        for (TechProcessOperation node : nodeRepository
                .findAnyActiveProcessKittingByClassifier(
                        classifierId,
                        OperationTypeCode.groupSlotCodes()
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
     * Код техпроцесса, чьи группы комплектования найдены для изделия.
     *
     * Нужен очереди буфера ЗНП: диспетчер видит, какой ТП точно
     * совпал с блоком выгрузки. Запрос упорядочен «базовый маршрут
     * вперёд, затем по слоту», поэтому первая группа принадлежит
     * тому же маршруту, что и группы из {@link #groupsOf}.
     *
     * @param classifierId изделие классификатора
     * @return код ТП или null, если у изделия нет активного маршрута
     *         с группами
     */
    @Transactional(readOnly = true)
    public String processCodeOf(Long classifierId) {

        if (classifierId == null) {
            return null;
        }

        List<TechProcessKittingGroup> groups =
                groupRepository.findAnyActiveByClassifier(classifierId);

        if (groups.isEmpty()) {
            return null;
        }

        return groups.get(0).getTechProcess() == null
                ? null
                : groups.get(0).getTechProcess().getCode();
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
     * Слот группы, отмеченной «Система», у базового маршрута
     * изделия; null, если отметки нет.
     *
     * Отметка одна на весь маршрут. Группа хранит название
     * изделия системы, и по нему сверяют головное название ЗНП,
     * в который входит прибор: система берётся из строки дерева
     * выгрузки, а не из групп комплектования датчика.
     */
    @Transactional(readOnly = true)
    public Integer mainSystemGroupSlot(Long classifierId) {

        if (classifierId == null) {
            return null;
        }

        return classifierLinkRepository
                .findBasicForClassifier(classifierId)
                .map(link -> link.getTechProcess().getMainSystemGroupSlot())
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
     * Сравнивает две строки: возвращает true, если они совпадают
     * или одна содержит другую (после нормализации).
     *
     * Используется для сопоставления изделия из выгрузки с названием
     * группы комплектования.
     */
    public boolean matchTitle(String productLabel, String groupTitle) {
        if (productLabel == null || groupTitle == null) {
            return false;
        }

        String source = normalize(productLabel);
        String title = normalize(groupTitle);

        if (source.isEmpty() || title.isEmpty()) {
            return false;
        }

        return source.equals(title)
                || source.contains(title)
                || title.contains(source);
    }

    /**
     * Подпись операции для страницы привязки: только наименование.
     */
    private static String operationLabel(TechProcessOperation node) {

        OperationName name = node.getOperation().getOperationName();

        if (name == null) {
            return "Операция №" + node.getOperation().getId();
        }

        return name.getName();
    }

    /**
     * Текст к сравнению: регистр и повторы пробелов не значат,
     * ё и е в выгрузке и в справочнике встречаются по-разному.
     *
     * Пустое значение нормализуется в пустую строку: сравнение
     * пустого с пустым не даст совпадения, но и не упадёт.
     */
    private static String normalize(String value) {
        if (value == null) {
            return "";
        }

        return value
                .toLowerCase()
                .replace('ё', 'е')
                .replaceAll("\\s+", " ")
                .trim();
    }
}
