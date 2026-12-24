package ru.company.production.service;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.company.production.entity.Operation;
import ru.company.production.entity.OperationName;
import ru.company.production.entity.OperationTypeCode;
import ru.company.production.entity.TechProcess;
import ru.company.production.entity.TechProcessClassifier;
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
     * Маршрут изделия, по которому идут комплектование и разбор
     * выгрузки.
     *
     * Базовый маршрут — первый в очереди, но не единственный
     * возможный: роль «на систему» и базовость снимают вместе
     * (V112), и изделие, выпускаемое в составе системы, остаётся
     * без базового маршрута. Тогда маршрут выбирают по настройке:
     * первым идёт тот, где технолог заполнил названия групп
     * комплектования (по ним выгрузка сверяется с изделиями), затем
     * любой с группами, затем первый активный.
     *
     * Группы, операции и отметки обязаны читаться из ОДНОГО маршрута:
     * слот — номер внутри маршрута, и у двух маршрутов одного
     * изделия слоты значат разное.
     *
     * @param classifierId изделие классификатора
     * @return маршрут или null, если активных маршрутов нет
     */
    @Transactional(readOnly = true)
    public TechProcess routeOf(Long classifierId) {

        if (classifierId == null) {
            return null;
        }

        List<TechProcessClassifier> links =
                classifierLinkRepository.findActiveForClassifier(classifierId);

        if (links.isEmpty()) {
            return null;
        }

        List<Long> processIds = new ArrayList<>();

        for (TechProcessClassifier link : links) {
            TechProcess process = link.getTechProcess();

            if (process != null && process.getId() != null) {
                processIds.add(process.getId());
            }
        }

        Map<Long, List<TechProcessKittingGroup>> groupsByProcess =
                new LinkedHashMap<>();

        if (!processIds.isEmpty()) {
            for (TechProcessKittingGroup group
                    : groupRepository.findByProcesses(processIds)) {

                if (group.getTechProcess() == null
                        || group.getTechProcess().getId() == null) {
                    continue;
                }

                groupsByProcess
                        .computeIfAbsent(
                                group.getTechProcess().getId(),
                                key -> new ArrayList<>()
                        )
                        .add(group);
            }
        }

        TechProcess withGroups = null;
        TechProcess first = null;

        for (TechProcessClassifier link : links) {

            TechProcess process = link.getTechProcess();

            if (process == null || process.getId() == null) {
                continue;
            }

            if (first == null) {
                first = process;
            }

            List<TechProcessKittingGroup> groups =
                    groupsByProcess.getOrDefault(process.getId(), List.of());

            if (groups.isEmpty()) {
                continue;
            }

            if (withGroups == null) {
                withGroups = process;
            }

            for (TechProcessKittingGroup group : groups) {
                if (isFilled(group)) {
                    return process;
                }
            }
        }

        return withGroups != null ? withGroups : first;
    }

    /** Заполнено ли у группы название или изделие для ЗНП. */
    private static boolean isFilled(TechProcessKittingGroup group) {

        return notBlank(group.getItemName()) || notBlank(group.getName());
    }

    private static boolean notBlank(String value) {

        return value != null && !value.isBlank();
    }

    /**
     * Группы маршрута изделия с их операциями.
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

        TechProcess route = routeOf(classifierId);

        if (route == null || route.getId() == null) {
            return List.of();
        }

        List<TechProcessKittingGroup> groups =
                groupRepository.findByProcess(route.getId());

        if (groups.isEmpty()) {
            return List.of();
        }

        Map<Integer, List<TechProcessOperation>> bySlot =
                new LinkedHashMap<>();

        /*
         * Операции читаются из того же маршрута, что и группы:
         * слот — номер внутри маршрута, и у двух маршрутов одного
         * изделия слоты значат разное.
         *
         * Перечень — groupSlotCodes(): в группу «Система» входит
         * «Комплектование прибора для системы», и без него группа
         * осталась бы без операций.
         */
        for (TechProcessOperation node : nodeRepository
                .findKittingByProcess(
                        route.getId(),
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
     * совпал с блоком выгрузки. Маршрут тот же, что у
     * {@link #groupsOf}: один выбор на изделие.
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

        TechProcess route = routeOf(classifierId);

        if (route == null || route.getId() == null) {
            return null;
        }

        return groupRepository.findByProcess(route.getId()).isEmpty()
                ? null
                : route.getCode();
    }

    /**
     * Операции маршрута изделия, которые могут стоять в слотах групп
     * комплектования, — в порядке маршрута.
     *
     * Перечень — {@link OperationTypeCode#groupSlotCodes()}: все
     * комплектовочные виды и «Комплектование прибора для системы»
     * ({@link OperationTypeCode#KITTING_DEVICE}), который занимает
     * слот группы «Система». Нужен разбору выгрузки: заказ строки
     * системы закрывает группу «Система» своей операцией, и без
     * этого вида группа осталась бы без операции.
     */
    @Transactional(readOnly = true)
    public List<Operation> groupRouteOperations(Long classifierId) {

        if (classifierId == null) {
            return List.of();
        }

        TechProcess route = routeOf(classifierId);

        if (route == null || route.getId() == null) {
            return List.of();
        }

        List<Operation> operations = new ArrayList<>();

        for (TechProcessOperation node : nodeRepository.findKittingByProcess(
                route.getId(),
                OperationTypeCode.groupSlotCodes()
                        .stream()
                        .map(Enum::name)
                        .toList()
        )) {
            if (node.getOperation() != null) {
                operations.add(node.getOperation());
            }
        }

        return operations;
    }

    /**
     * Комплектовочные операции маршрута изделия в порядке маршрута.
     *
     * По ним диспетчер поднимает заказы-комплектующие
     * ({@link OperationTypeCode#serialBoundCodes()} — комплектование
     * и получение прибора для системы). Маршрут тот же, что у
     * {@link #groupsOf}: операция, назначенная заказу, обязана
     * принадлежать тому же маршруту, что и закрываемая ею группа.
     */
    @Transactional(readOnly = true)
    public List<Operation> operationsOf(Long classifierId) {

        if (classifierId == null) {
            return List.of();
        }

        TechProcess route = routeOf(classifierId);

        if (route == null || route.getId() == null) {
            return List.of();
        }

        List<Operation> operations = new ArrayList<>();

        for (TechProcessOperation node : nodeRepository.findKittingByProcess(
                route.getId(),
                OperationTypeCode.serialBoundCodes()
                        .stream()
                        .map(Enum::name)
                        .toList()
        )) {
            if (node.getOperation() != null) {
                operations.add(node.getOperation());
            }
        }

        return operations;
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
     * Слот группы, отмеченной «Основной датчик», у маршрута
     * изделия; null, если отметки нет.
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

        TechProcess route = routeOf(classifierId);

        return route == null ? null : route.getMainSensorGroupSlot();
    }

    /**
     * Слот группы, отмеченной «Система», у маршрута изделия;
     * null, если отметки нет.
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

        TechProcess route = routeOf(classifierId);

        return route == null ? null : route.getMainSystemGroupSlot();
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
