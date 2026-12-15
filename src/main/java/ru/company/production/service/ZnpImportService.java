package ru.company.production.service;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import ru.company.production.dto.OneCZnpImportRow;
import ru.company.production.dto.ZnpImportRowView;
import ru.company.production.entity.AppUser;
import ru.company.production.entity.Operation;
import ru.company.production.entity.OperationName;
import ru.company.production.entity.ProductSerial;
import ru.company.production.entity.ProductType;
import ru.company.production.entity.ProductionOrder;
import ru.company.production.entity.ProductionOrderStatus;
import ru.company.production.entity.ZnpImportKind;
import ru.company.production.entity.ZnpImportRow;
import ru.company.production.entity.ZnpImportStatus;
import ru.company.production.entity.ZnpKind;
import ru.company.production.repository.ProductionOrderRepository;
import ru.company.production.repository.ProductSerialRepository;
import ru.company.production.repository.SerialProductionOrderRepository;
import ru.company.production.repository.ZnpImportRowRepository;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Импорт ЗНП из выгрузки 1С и их распределение.
 *
 * Раздел состоит из двух стадий, и порядок здесь не случайный: файл
 * разбирается и кладётся в буфер без единой привязки к базе, а
 * решения «групповой или производственный» и «в какой выпуск» принимает
 * диспетчер уже по строкам буфера.
 *
 * Первая стадия — {@link #importFile}. Отчёт 1С даёт блоки заказов,
 * у каждого из которых есть номер, родитель (может отсутствовать),
 * изделие, изменение и количество. Блоки складываются в
 * {@code znp_import_rows}, а подчинённость восстанавливается ссылкой
 * parent_row_id: строка родителя ищется по номеру, и если родителя в
 * файле нет, ссылка остаётся пустой — заказ верхнего уровня.
 *
 * Вторая стадия — {@link #attachToRelease}. Диспетчер привязывает
 * головной ЗНП к действующему выпуску (ЗП) и к датчику этого выпуска.
 * Вместе с головным распределяется всё его дерево: у каждого заказа
 * появляется собственный ProductionOrder, родителем становится
 * только что созданный заказ того же дерева, а в датчик заказы входят
 * разными комплектовочными операциями — тем же механизмом, что и
 * ручное комплектование (SerialKittingService).
 *
 * Проверка количества — обязательная часть привязки: дерево из файла
 * обязано уместиться в свободные комплектовочные операции датчика.
 * Если заказов в дереве больше, чем свободных операций, распределить
 * их некуда, и диспетчер получает ошибку с обеими цифрами, а не
 * частично созданное дерево.
 */
@Service
@RequiredArgsConstructor
public class ZnpImportService {

    private final ZnpImportRowRepository importRowRepository;
    private final OneCZnpImportParser parser;
    private final ProductionOrderRepository productionOrderRepository;
    private final SerialProductionOrderRepository serialLinkRepository;
    private final SerialKittingService serialKittingService;
    private final ProductionOrderService productionOrderService;
    private final ProductSerialRepository productSerialRepository;
    private final ZnpImportProductMatcher productMatcher;

    /* ================================================================
     * Стадия 1: загрузка и разбор файла
     * ================================================================ */

    /**
     * Результат импорта файла: сколько строк принято и сколько
     * объединилось с уже загруженными дубликатами.
     *
     * @param sourceLabel источник подписан готовой фразой («Лист
     *                    «приход»», «Отчёт «1 znp» из буфера»): для
     *                    файла это лист книги, для вставки — название
     *                    отчёта, и называть вставку листом значило бы
     *                    путать диспетчера в отчёте об импорте
     */
    public record ImportSummary(
            String sourceLabel,
            int total,
            int added,
            int duplicates,
            boolean groupHintsFound
    ) {

        public String message() {
            StringBuilder text = new StringBuilder(
                    sourceLabel + ": блоков " + total
                            + ", добавлено в буфер " + added
            );

            if (duplicates > 0) {
                text.append(", пропущено повторов ").append(duplicates);
            }

            if (groupHintsFound) {
                text.append(". Часть заказов определена как групповая"
                        + " — проверьте предложения в буфере");
            }

            return text.toString();
        }
    }

    /**
     * Разбирает файл и кладёт заказы в буфер.
     *
     * Правила занесения (повторы по номеру, восстановление иерархии)
     * общие для файла и вставки из буфера — они описаны в
     * {@link #store}.
     */
    @Transactional
    public ImportSummary importFile(MultipartFile file, AppUser author) {

        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException(
                    "Выберите файл выгрузки 1С (.xls или .xlsx)"
            );
        }

        OneCZnpImportParser.ParsedZnpImport parsed;

        try (var in = file.getInputStream()) {
            parsed = parser.parse(in);
        } catch (IllegalArgumentException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new IllegalArgumentException(
                    "Не удалось прочитать файл: " + exception.getMessage()
            );
        }

        return store(
                parsed,
                buildBatchKey(file.getOriginalFilename()),
                "Лист «" + parsed.sheetName() + "»",
                file.getOriginalFilename()
        );
    }

    /**
     * Разбирает данные, вставленные из буфера обмена, и кладёт заказы в
     * очередь.
     *
     * Путь тот же, что у файла: те же номера, та же проверка повторов и
     * то же восстановление иерархии. Разбор отличается способом достать
     * колонки, а не смыслом — иначе вставка и файл разъехались бы при
     * первой правке одного из них.
     *
     * @param text        содержимое вставки (строки, колонки через табуляцию)
     * @param reportTitle название отчёта так, как оно сохранено в 1С;
     *                    подписывает партию, чтобы в очереди было видно,
     *                    из какого отчёта выросли заказы
     */
    @Transactional
    public ImportSummary importText(String text, String reportTitle) {

        OneCZnpImportParser.ParsedZnpImport parsed = parser.parseText(text);

        String title = reportTitle == null || reportTitle.isBlank()
                ? "отчёт 1С"
                : reportTitle.trim();

        return store(
                parsed,
                pasteBatchKey(title),
                "Отчёт «" + title + "» из буфера",
                "буфер обмена · " + title
        );
    }

    /**
     * Занесение разобранных заказов в очередь.
     *
     * Дубликаты схлопываются по номеру: один и тот же заказ встречается
     * в отчёте несколько раз (разные позиции или изменения), и
     * заводить на каждое вхождение отдельную строку очереди нельзя —
     * диспетчер разнёс бы один заказ дважды. Повтор того же номера
     * внутри одной загрузки тоже не добавляется.
     *
     * Иерархия восстанавливается после чтения всех строк: родитель
     * мог стоять в листе и выше, и ниже дочернего блока, поэтому
     * ссылки проставляются отдельным проходом по номерам.
     */
    private ImportSummary store(
            OneCZnpImportParser.ParsedZnpImport parsed,
            String batchKey,
            String sourceLabel,
            String sourceFile
    ) {

        /*
         * Номера, уже лежащие в необработанной части буфера: повторная
         * загрузка того же файла не должна удваивать очередь.
         */
        Set<String> pendingNumbers = importRowRepository
                .findByStatusOrdered(ZnpImportStatus.PENDING).stream()
                .map(ZnpImportRow::getOrderNumber)
                .collect(Collectors.toCollection(LinkedHashSet::new));

        Map<String, ZnpImportRow> savedByNumber = new LinkedHashMap<>();
        int added = 0;
        int duplicates = 0;

        for (OneCZnpImportRow source : parsed.rows()) {
            String number = source.orderNumber();

            if (number == null || number.isBlank()) {
                continue;
            }

            if (pendingNumbers.contains(number)
                    || savedByNumber.containsKey(number)) {
                duplicates++;
                continue;
            }

            ZnpImportRow row = new ZnpImportRow();

            row.setBatchKey(batchKey);
            row.setSourceFile(sourceFile);
            row.setLineNo(source.lineNo());
            row.setOrderNumber(number);
            row.setParentNumber(blankToNull(source.parentNumber()));
            row.setProductLabel(blankToNull(source.productLabel()));
            row.setChangeLabel(blankToNull(source.changeLabel()));
            row.setExtraLabel(blankToNull(source.extraLabel()));
            row.setQuantity(source.quantity());
            row.setStatus(ZnpImportStatus.PENDING);
            row.setKind(ZnpImportKind.UNKNOWN);

            row.setGroupSuggested(source.subassemblyHint());

            ZnpImportRow saved = importRowRepository.save(row);

            savedByNumber.put(number, saved);
            pendingNumbers.add(number);
            added++;
        }

        linkParents(savedByNumber);

        return new ImportSummary(
                sourceLabel,
                parsed.rows().size(),
                added,
                duplicates,
                parsed.hasGroupHints()
        );
    }

    /**
     * Проставляет ссылки на строки родителей.
     *
     * Отдельный проход обязателен: родительский блок в отчёте стоит
     * ниже дочернего (сортировка «Дата По возрастанию» даёт именно
     * такой порядок), поэтому во время чтения строка родителя ещё не
     * создана.
     *
     * Если родителя в буфере нет (его номер не попал в файл или заказ
     * уже обработан ранее), ссылка остаётся пустой — строка
     * трактуется как верхний уровень. Молча придумывать родителя по
     * похожему номеру нельзя: подчинённость определяет, какие заказы
     * распределяются вместе.
     */
    private void linkParents(Map<String, ZnpImportRow> savedByNumber) {

        for (ZnpImportRow row : savedByNumber.values()) {
            if (row.getParentNumber() == null) {
                continue;
            }

            ZnpImportRow parent = savedByNumber.get(row.getParentNumber());

            if (parent == null || parent.getId().equals(row.getId())) {
                continue;
            }

            row.setParentRow(parent);
        }

        importRowRepository.saveAll(savedByNumber.values());
    }

    /**
     * Узел очереди: строка и её глубина в дереве (0 = верхний уровень).
     *
     * Нужен, чтобы страница очереди рендерилась плоской таблицей с
     * отступами — вместо рекурсивного Thymeleaf, который ломает
     * HTML-структуру при рендере всего шаблона.
     */
    public record QueueNode(
            ZnpImportRowView view,
            int depth
    ) {

        public QueueNode {
            depth = Math.max(0, depth);
        }
    }

    /**
     * Очередь, собранная в DFS-порядке с уровнем вложенности.
     *
     * Корнем считается строка без родителя ИЛИ строка, чей родитель
     * уже обработан (DONE / SKIPPED). Строки с непривязанным родителем
     * — дочерние узлы, и привязка для них заблокирована через
     * attachBlocked.
     */
    @Transactional(readOnly = true)
    public List<QueueNode> pendingQueue() {

        List<ZnpImportRowView> flat = flatViews();

        if (flat.isEmpty()) {
            return List.of();
        }

        Map<Long, ZnpImportRowView> byId = new HashMap<>();
        for (ZnpImportRowView view : flat) {
            byId.put(view.id(), view);
        }

        /*
         * Собираем детей по ID строки, но только под PENDING-родителем:
         * строка с привязанным или пропущенным родителем — самостоя-
         * тельная верхушка, а не чей-то внучатый узел.
         */
        Map<Long, List<ZnpImportRowView>> children = new LinkedHashMap<>();

        for (ZnpImportRowView view : flat) {

            Long parentId = view.parentRowId();

            if (parentId == null) {
                continue;
            }

            ZnpImportRowView parent = byId.get(parentId);

            if (parent == null
                    || parent.status() != ZnpImportStatus.PENDING) {
                continue;
            }

            children.computeIfAbsent(parentId, key -> new ArrayList<>())
                    .add(view);
        }

        List<ZnpImportRowView> roots = new ArrayList<>();
        Set<Long> claimed = new HashSet<>();

        /*
         * Корни: строки без родителя или чей родитель уже вне очереди.
         * claimed нужен только чтобы отличить корень от дочерней
         * строки — обход пользуется собственным множеством посещённых.
         */
        for (ZnpImportRowView view : flat) {

            if (view.parentRowId() == null) {
                roots.add(view);
                claimed.add(view.id());
                continue;
            }

            ZnpImportRowView parent = byId.get(view.parentRowId());

            if (parent == null
                    || parent.status() != ZnpImportStatus.PENDING) {
                roots.add(view);
                claimed.add(view.id());
            }
        }

        /*
         * Строки, чья цепочка родителей замкнута внутри очереди,
         * корнем быть не могут по смыслу, но иначе исчезли бы из
         * очереди совсем — дописываем их верхним уровнем.
         */
        for (ZnpImportRowView view : flat) {

            if (claimed.contains(view.id())) {
                continue;
            }

            roots.add(view);
            claimed.add(view.id());
        }

        /*
         * DFS-обход от корней: root → children → grandchildren.
         * Дети идут в порядке загрузки (lineNo), порядок flat
         * сохранён при сборке children.
         */
        List<QueueNode> result = new ArrayList<>();
        Set<Long> visited = new HashSet<>();

        for (ZnpImportRowView root : roots) {
            dfs(root, children, 0, visited, result);
        }

        return result;
    }

    /**
     * Рекурсивный обход дочерних узлов.
     */
    private void dfs(
            ZnpImportRowView view,
            Map<Long, List<ZnpImportRowView>> children,
            int depth,
            Set<Long> visited,
            List<QueueNode> result
    ) {

        if (visited.contains(view.id())) {
            return;
        }

        visited.add(view.id());
        result.add(new QueueNode(view, depth));

        List<ZnpImportRowView> kids = children.get(view.id());

        if (kids == null) {
            return;
        }

        for (ZnpImportRowView child : kids) {
            dfs(child, children, depth + 1, visited, result);
        }
    }

    /**
     * Очередь, разложенная на четыре блока обработки.
     *
     * Диспетчер работает с выгрузкой не построчно, а по родам заказов:
     * дерево головного изделия привязывается к выпуску целиком,
     * подсборки оформляются групповым заказом, приборы сверяются с
     * классификатором, а всё прочее остаётся на ручное решение. Смешать
     * это в одном списке значило бы заставлять его каждый раз искать
     * глазами строки одного рода среди сотен других.
     *
     * Род строки определяется его местом в подчинённости, а не видом,
     * который выбрал диспетчер: вид — следствие рода, а не наоборот.
     *
     * @param hierarchy    деревья: головной заказ и его входящие,
     *                     порядок — DFS, уровень в {@code depth}
     * @param subassemblies одиночные заказы изделия из подсборок —
     *                     оформляются групповым ЗНП
     * @param devices      одиночные заказы, чьё изделие нашлось среди
     *                     действующих приборов классификатора
     * @param unsorted     прочее: род не выводятся из наименования,
     *                     решение остаётся за диспетчером
     */
    public record ImportSections(
            List<QueueNode> hierarchy,
            List<ZnpImportRowView> subassemblies,
            List<DeviceRow> devices,
            List<ZnpImportRowView> unsorted
    ) {

        /** Есть ли что показывать хотя бы в одном блоке. */
        public boolean isEmpty() {
            return hierarchy.isEmpty()
                    && subassemblies.isEmpty()
                    && devices.isEmpty()
                    && unsorted.isEmpty();
        }

        /** Всего строк в очереди — сверка с счётчиком меню. */
        public int total() {
            return hierarchy.size()
                    + subassemblies.size()
                    + devices.size()
                    + unsorted.size();
        }

        /** Количество деревьев, а не строк в них. */
        public long treeCount() {
            return hierarchy.stream().filter(node -> node.depth() == 0).count();
        }
    }

    /**
     * Прибор очереди: строка плюс результат сверки с классификатором.
     *
     * Блок приборов существует ровно потому, что наименование из
     * выгрузки обязано совпасть с действующим названием прибора: заказ
     * на изделие, которого в классификаторе нет, оформить нечем.
     * Диспетчер обязан видеть итог сверки, а не гадать, почему кнопка
     * оформления не подставляет изделие.
     *
     * @param view       строка буфера
     * @param matched    прибор найден в действующем классификаторе
     * @param matchLabel найденное изделие — что подставится в заказ
     * @param problem    почему не найден, если не найден
     * @param variants   возможные приборы, если обозначение неоднозначно
     */
    public record DeviceRow(
            ZnpImportRowView view,
            boolean matched,
            String matchLabel,
            String problem,
            List<String> variants
    ) {

        /** Есть ли что показать в колонке «сверка с классификатором». */
        public boolean hasProblem() {
            return !matched;
        }
    }

    /**
     * Очередь, разложенная на блоки иерархии, подсборок, приборов и
     * непрояснённого.
     *
     * Правила разложения, в порядке проверки:
     *
     *   1. Строка стоит в подчинённости — сама имеет входящие или
     *      сама входит в другой заказ выгрузки. Весь такой блок уходит
     *      в иерархию: его привязывают головным заказом, и разрывать
     *      дерево по блокам нельзя.
     *   2. Наименование несёт «Подсборка». Это групповой заказ на
     *      изготовление подсборок, он оформляется кнопкой.
     *   3. Одиночный заказ, чьё изделие оказалось прибором
     *      классификатора.
     *   4. Прочее — род из наименования не выводится.
     *
     * Подсборка с входящими остаётся в иерархии: правило 1 стоит
     * раньше, и дерево подсборки привязывается так же, как дерево
     * датчика.
     */
    @Transactional(readOnly = true)
    public ImportSections sections() {

        List<QueueNode> hierarchy = new ArrayList<>();
        List<ZnpImportRowView> subassemblies = new ArrayList<>();
        List<DeviceRow> devices = new ArrayList<>();
        List<ZnpImportRowView> unsorted = new ArrayList<>();

        /*
         * Наименования в выгрузке повторяются десятки раз, а подбор
         * изделия — запрос к классификатору. Кеш держит один запрос на
         * уникальное наименование, иначе страница очереди ходила бы в
         * базу на каждую строку списка.
         */
        Map<String, ZnpImportProductMatcher.ProductMatch> matches =
                new HashMap<>();

        for (QueueNode node : pendingQueue()) {

            ZnpImportRowView view = node.view();

            if (node.depth() > 0 || view.hasChildren()) {
                hierarchy.add(node);
                continue;
            }

            if (view.hasSubassemblyHint()) {
                subassemblies.add(view);
                continue;
            }

            ZnpImportProductMatcher.ProductMatch match =
                    matches.computeIfAbsent(
                            matchKey(view),
                            key -> productMatcher.match(
                                    view.productLabel(),
                                    view.changeLabel(),
                                    view.extraLabel()
                            )
                    );

            if (match.matched()
                    && match.productType() == ProductType.DEVICE) {
                devices.add(new DeviceRow(
                        view, true, match.label(), null, match.variants()
                ));
                continue;
            }

            unsorted.add(view);
        }

        return new ImportSections(hierarchy, subassemblies, devices, unsorted);
    }

    /**
     * Ключ кеша подбора: наименование вместе с характеристикой и
     * дописанием.
     *
     * Характеристика в ключе обязательна: одно наименование («ДТМ3-10»)
     * выпускают в нескольких исполнениях, и подбор у них разный. Без
     * неё кеш отдал бы результат первого исполнения всем остальным.
     */
    private static String matchKey(ZnpImportRowView view) {
        return view.productLabel() + "\u0000" + view.changeLabel()
                + "\u0000" + view.extraLabel();
    }

    /* ================================================================
     * Выбор комплектовочных операций
     * ================================================================ */

    /**
     * Вариант комплектовочной операции.
     *
     * @param operationId идентификатор операции
     * @param name        наименование (код, тип) — для подписи диспетчера
     */
    public record OperationOption(
            Long operationId,
            String name
    ) {
    }

    /**
     * Свободные комплектовочные операции датчика.
     *
     * Операции берутся из маршрута изделия датчика и исключают
     * уже покрытые действующими заказами. Порядок — по маршруту,
     * чтобы при повторной загрузке того же файла распределение
     * было предсказуемым.
     */
    @Transactional(readOnly = true)
    public List<OperationOption> kittingOperationOptions(Long serialId) {

        return freeKittingOperations(serialId).stream()
                .map(op -> new OperationOption(op.getId(), operationLabel(op)))
                .toList();
    }

    /**
     * Подпись операции для выбора диспетчером: код и наименование.
     *
     * Наименование лежит в связанном справочнике, а не у самой операции,
     * и вызов обязан звучать внутри транзакции метода — связь ленивая.
     */
    private static String operationLabel(Operation operation) {

        OperationName name = operation.getOperationName();

        if (name == null) {
            return "Операция №" + operation.getId();
        }

        return name.getCode() == null || name.getCode().isBlank()
                ? name.getName()
                : name.getCode() + " · " + name.getName();
    }

    /* ================================================================
     * Служебное
     * ================================================================ */

    /**
     * Очередь плоским списком в порядке загрузки.
     */
    private List<ZnpImportRowView> flatViews() {

        List<ZnpImportRow> rows = importRowRepository.findByStatusOrdered(
                ZnpImportStatus.PENDING
        );

        if (rows.isEmpty()) {
            return List.of();
        }

        Map<Long, List<String>> childrenByParent = new HashMap<>();
        Map<Long, Long> pendingByParent = new HashMap<>();

        for (ZnpImportRow row : rows) {

            if (row.getParentRow() == null) {
                continue;
            }

            Long parentId = row.getParentRow().getId();

            childrenByParent
                    .computeIfAbsent(parentId, key -> new ArrayList<>())
                    .add(row.getOrderNumber());
            pendingByParent.merge(parentId, 1L, Long::sum);
        }

        Map<Long, ZnpImportRow> byId = new HashMap<>();
        for (ZnpImportRow row : rows) {
            byId.put(row.getId(), row);
        }

        return rows.stream()
                .map(row -> ZnpImportRowView.of(
                        row,
                        row.getKind() == null
                                ? ZnpImportKind.UNKNOWN
                                : row.getKind(),
                        suggestReason(row),
                        childrenByParent.getOrDefault(
                                row.getId(), List.of()
                        ),
                        pendingByParent.getOrDefault(row.getId(), 0L),
                        rootChain(row, byId)
                ))
                .toList();
    }

    /**
     * Неразобранная очередь для страницы буфера — плоский список
     * в порядке загрузки.
     */
    @Transactional(readOnly = true)
    public List<ZnpImportRowView> pendingRows() {
        return flatViews();
    }

    /**
     * Сколько строк ждёт обработки — счётчик пункта меню.
     */
    @Transactional(readOnly = true)
    public long pendingCount() {
        return importRowRepository.countByStatus(ZnpImportStatus.PENDING);
    }

    /**
     * Удаляет из буфера всё, что ещё не стало заказом.
     *
     * Обработанные строки остаются: под ними создан производственный
     * заказ, и запись буфера — единственное, что помнит, из какой
     * выгрузки заказ появился.
     *
     * Подчинённость в буфере хранится ссылкой на строку-родителя, а
     * среди удаляемых строк родитель и потомок лежат рядом, поэтому
     * перед удалением ссылки разрываются у всех потомков удаляемых
     * строк. Номер родителя ({@code parentNumber}) при этом сохраняется
     * в самой строке, так что иерархию обработанных заказов разрыв
     * ссылки не теряет.
     *
     * @return число удалённых строк — его диспетчер и видит в итоге
     */
    @Transactional
    public int clearBuffer() {

        List<ZnpImportRow> doomed = importRowRepository.findUnprocessed();

        if (doomed.isEmpty()) {
            return 0;
        }

        List<Long> doomedIds = doomed.stream()
                .map(ZnpImportRow::getId)
                .toList();

        List<ZnpImportRow> children =
                importRowRepository.findByParentRowIdIn(doomedIds);

        if (!children.isEmpty()) {

            children.forEach(child -> child.setParentRow(null));

            importRowRepository.saveAll(children);

            /*
             * Ссылки обязаны уйти в базу до удалений: Hibernate пишет
             * обновления раньше удалений, но полагаться на порядок
             * внутри одной очистки — значит оставить в нём место для
             * срыва по внешнему ключу.
             */
            importRowRepository.flush();
        }

        importRowRepository.deleteAll(doomed);

        return doomed.size();
    }

    /**
     * Одна необработанная строка в виде, готовом для шаблона.
     *
     * Страница привязки показывает реквизиты заказа и его место в
     * подчинённости; отдавать сущность в шаблон нельзя — связи ленивые,
     * а раздел работает при open-in-view: false.
     */
    @Transactional(readOnly = true)
    public ZnpImportRowView pendingView(Long rowId) {

        List<ZnpImportRowView> rows = pendingRows();

        return rows.stream()
                .filter(row -> row.id().equals(rowId))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException(
                        "Строка не найдена в необработанных: она уже"
                                + " обработана или пропущена"
                ));
    }

    /**
     * Действующие выпуски (ЗП), к которым ещё не привязан этот заказ.
     *
     * Список берётся из findActiveRoots(): он отдаёт только заказы
     * верхнего уровня с прочитанным заказчиком, поэтому карточка
     * строки показывает номер заказа покупателя без дополнительного
     * обращения к базе.
     */
    @Transactional(readOnly = true)
    public List<ProductionOrder> availableReleases() {
        return productionOrderRepository.findActiveRoots();
    }

    /**
     * Результат отбора выпусков: список и число отсеянных.
     *
     * Число нужно странице привязки обязательно: сокращённый список
     * без подписи читается как «выпусков нет», и диспетчер идёт
     * заводить выпуск вместо того, чтобы посмотреть, почему
     * существующий не подошёл.
     */
    public record ReleaseFilter(
            List<ProductionOrder> releases,
            int hidden
    ) {

        /** Показывать ли подпись об отсеянных выпусках. */
        public boolean filtered() {
            return hidden > 0;
        }
    }

    /**
     * Отбор выпусков для строки: один проход по действующим заказам.
     *
     * Список и счётчик считаются вместе: два отдельных обращения
     * дали бы две разные картины, если между ними кто-то заведёт
     * выпуск или привяжет к нему заказ.
     */
    @Transactional(readOnly = true)
    public ReleaseFilter filterReleases(Long rowId, boolean all) {

        if (all) {
            return new ReleaseFilter(
                    sortedReleases(productSerialRepository
                            .findAllActiveForReleaseSelection()),
                    0
            );
        }

        List<ProductionOrder> roots =
                productionOrderRepository.findActiveRoots();

        ZnpImportRow root = requirePending(rowId);

        ZnpImportProductMatcher.ProductMatch match =
                kittingTarget(collectTree(root));

        /*
         * Изделие не расшифровано — сужать список нечем, отдаём все
         * корни, как и раньше: пробел в классификаторе не имеет права
         * лишать диспетчера работы.
         */
        if (match == null || !match.matched()) {
            return new ReleaseFilter(roots, 0);
        }

        /*
         * Иерархия заказов здесь не участвует: берутся все активные
         * заказы, где есть свободный датчик этого изделия. Выпуск, у
         * которого уже заведены вложенные ЗНП, тоже остаётся —
         * комплектовать его дальше можно, и именно так дерево и
         * привязывается.
         */
        List<ProductionOrder> fitting = sortedReleases(
                productSerialRepository.findOrdersWithFreeSerialOfProduct(
                        match.classifierId(),
                        match.sensorCatalogId()
                )
        );

        Set<Long> fittingIds = new HashSet<>();

        for (ProductionOrder release : fitting) {
            fittingIds.add(release.getId());
        }

        int hidden = 0;

        for (ProductionOrder release : roots) {
            if (!fittingIds.contains(release.getId())) {
                hidden++;
            }
        }

        return new ReleaseFilter(fitting, hidden);
    }

    /** Свежие заказы сверху: по дате, затем по номеру. */
    private static List<ProductionOrder> sortedReleases(
            List<ProductionOrder> releases) {

        List<ProductionOrder> sorted = new ArrayList<>(releases);

        sorted.sort((left, right) -> {

            Comparator<LocalDate> dates = Comparator.nullsLast(
                    Comparator.reverseOrder()
            );

            int byDate = dates.compare(
                    left.getOrderDate(), right.getOrderDate()
            );

            if (byDate != 0) {
                return byDate;
            }

            return Comparator.nullsLast(Comparator.<String>reverseOrder())
                    .compare(left.getNumber(), right.getNumber());
        });

        return sorted;
    }

    /**
     * Изделие, по которому ищется выпуск: датчик дерева.
     *
     * Головной заказ дерева — система («Измеритель температуры
     * многоканальный ДТМ3 Исполнение 0»), и выпуск ищется по её
     * классификатору — тогда список пуст, потому что выпускают
     * датчик, а не систему. Выпуск определяет то изделие, которое
     * датчиком является: в дереве оно одно и находится по виду
     * подобранного изделия.
     *
     * Датчика в дереве нет — берётся головное изделие: дерево без
     * системы комплектует само себя, и выпуск обязан искать по нему.
     */
    private ZnpImportProductMatcher.ProductMatch kittingTarget(
            List<ZnpImportRow> tree) {

        for (ZnpImportRow node : tree) {

            ZnpImportProductMatcher.ProductMatch match = matchOf(node);

            if (match != null
                    && match.matched()
                    && match.productType()
                        == ru.company.production.entity.ProductType.SENSOR) {
                return match;
            }
        }

        return matchOf(tree.get(0));
    }

    /**
     * Выпуски, подходящие для привязки этого дерева.
     *
     * Полный список действующих корней на странице привязки
     * бесполезен: диспетчеру нужно не выбирать из сотен ЗП, а
     * увидеть те немногие, куда это дерево действительно может войти.
     * Отсюда два отсева:
     *
     *   1. Выпуск, в котором уже начали комплектовать, из списка
     *      убирается. Дерево обязано лечь целиком, а у начатого
     *      выпуска часть операций занята чужим деревом, и
     *      остаток привязки никогда не сойдётся.
     *   2. Выпуск остаётся, только если он выпускает то же изделие,
     *      что называет головной заказ выгрузки — тот же датчик или
     *      та же система. Сверка идёт по роду датчика, а не по
     *      полному обозначению: выпуск может закрывать другое
     *      исполнение того же рода, и это правильный кандидат.
     *
     * Когда изделие головной строки не удалось расшифровать, второй
     * отсев не применяется: показывать пустой список из-за пробела в
     * классификаторе — значит лишать диспетчера работы, тогда как
     * первый отсев (не начатые выпуски) остаётся полезным.
     *
     * @param rowId строка буфера, для которой ищется выпуск
     * @param all   true — вернуть все действующие выпуски, как до
     *              фильтрации: ссылка «показать все» на странице
     */
    @Transactional(readOnly = true)
    public List<ProductionOrder> availableReleases(Long rowId, boolean all) {
        return filterReleases(rowId, all).releases();
    }

    /**
     * Датчики выпуска, к которому можно привязать дерево заказов.
     *
     * Это все комплектовочные операции, из списка
     * маршрута изделия, ещё не занятые привязанными заказ-комплектующими.
     */
    @Transactional(readOnly = true)
    public List<ProductSerial> availableSerials(Long releaseId, int needed) {

        List<ProductSerial> serials =
                serialKittingService.findAvailableSerials(releaseId);

        List<ProductSerial> fitting = new ArrayList<>();

        for (ProductSerial serial : serials) {
            if (freeKittingOperations(serial.getId()).size() >= needed) {
                fitting.add(serial);
            }
        }

        return fitting;
    }

    /**
     * Размер дерева строки: она сама и все потомки в буфере.
     *
     * Нужен странице привязки: по этому числу диспетчер видит, сколько
     * комплектовочных операций датчика займёт привязка, и несовпадение
     * заметно до нажатия кнопки, а не после отказа.
     */
    @Transactional(readOnly = true)
    public int treeSize(Long rowId) {
        return collectTree(requirePending(rowId)).size();
    }

    /**
     * Сколько комплектовочных операций датчика займёт дерево.
     *
     * Не то же самое, что размер дерева: система и сам датчик операции
     * маршрута не занимают — система комплектуется приборами своей
     * операцией, а маршрут датчика и есть список его операций. Поэтому
     * у дерева «система → датчик → комплектующие» заказов всегда на
     * два больше, чем операций:
     *
     *     ЗНП в дереве = операции ТП датчика + 2
     *
     * Число нужно и сверке привязки, и странице: подпись «Будет
     * привязано» обязана показывать заказы, а рядом — сколько из них
     * лягут в операции, иначе несовпадение выглядит как ошибка файла.
     */
    @Transactional(readOnly = true)
    public int kittingDemand(Long rowId) {
        return kittingDemand(collectTree(requirePending(rowId)));
    }

    /** То же по уже собранному дереву. */
    private int kittingDemand(List<ZnpImportRow> tree) {

        Map<Long, ZnpImportProductMatcher.ProductMatch> matches =
                matchesOf(tree);

        Long sensorId = sensorRowId(tree, matches);

        int demand = 0;

        for (ZnpImportRow node : tree) {
            if (occupiesKitting(
                    node.getId(), matches.get(node.getId()), sensorId
            )) {
                demand++;
            }
        }

        return demand;
    }

    /** Изделия всех строк дерева в номенклатуре. */
    private Map<Long, ZnpImportProductMatcher.ProductMatch> matchesOf(
            List<ZnpImportRow> tree) {

        Map<Long, ZnpImportProductMatcher.ProductMatch> matches =
                new LinkedHashMap<>();

        for (ZnpImportRow node : tree) {
            matches.put(node.getId(), matchOf(node));
        }

        return matches;
    }

    /** Изделие строки в номенклатуре. */
    private ZnpImportProductMatcher.ProductMatch matchOf(
            ZnpImportRow node) {
        return productMatcher.match(
                node.getProductLabel(),
                node.getChangeLabel(),
                node.getExtraLabel()
        );
    }

    /**
     * Вариант датчика для страницы привязки.
     *
     * @param serialId      идентификатор серийника
     * @param fullNumber    полный номер изделия
     * @param displayName   наименование без номера
     * @param freeOperations сколько комплектовочных операций датчика
     *                       свободно действующими заказами
     * @param needed        сколько операций займёт это дерево
     */
    public record SerialOption(
            Long serialId,
            String fullNumber,
            String displayName,
            long freeOperations,
            int needed
    ) {

        /** Хватает ли датчику свободных операций для всей привязки. */
        public boolean fits() {
            return freeOperations >= needed;
        }

        /** Краткая подпись несовпадения для колонки «операции». */
        public String capacityLabel() {
            return needed + " / " + freeOperations;
        }
    }

    /**
     * Датчики выпуска с остатком свободных операций.
     *
     * В отличие от {@link #availableSerials} здесь показаны ВСЕ номера
     * выпуска, включая те, куда дерево не влезает: диспетчер обязан
     * видеть причину, по которой датчик не подходит, а не молча
     * сокращающийся список.
     */
    @Transactional(readOnly = true)
    public List<SerialOption> serialOptions(Long releaseId, int needed) {

        List<SerialOption> options = new ArrayList<>();

        for (ProductSerial serial
                : serialKittingService.findAvailableSerials(releaseId)) {

            /*
             * Датчик, уже вошедший в какой-то ЗНП, второй раз не
             * предлагается: одна операция датчика впускает один заказ,
             * и повторная привязка того же номера означала бы, что
             * изделие комплектуют дважды.
             */
            if (serialLinkRepository.countBySerial_Id(serial.getId()) > 0) {
                continue;
            }

            options.add(
                    new SerialOption(
                            serial.getId(),
                            serial.getFullNumber(),
                            serial.getDisplayName(),
                            freeKittingOperations(serial.getId()).size(),
                            needed
                    )
            );
        }

        return options;
    }

    /* ================================================================
     * Разбор дерева и сопоставление с номенклатурой
     * ================================================================ */

    /**
     * Узел разбора: строка дерева, её изделие в номенклатуре и
     * предполагаемое назначение ЗНП.
     *
     * Диспетчер привязывает головной заказ, а входящие распределяются
     * автоматически — и именно поэтому страница привязки обязана
     * показать всё дерево заранее: что за изделие называет каждый
     * заказ выгрузки, нашлось ли оно в классификаторе и какую работу
     * заказ, по мнению системы, выполняет. Без этого привязка
     * вслепую доверяла бы файлу там, где нужно видеть расхождение.
     *
     * @param rowId         строка буфера
     * @param orderNumber   номер в 1С
     * @param depth         уровень (0 — головной заказ)
     * @param productDisplay изделие, как его напечатала выгрузка
     * @param quantity      количество из файла
     * @param matched       изделие найдено в классификаторе
     * @param matchLabel    подпись найденного изделия
     * @param productType   вид найденного изделия
     * @param role          предполагаемое назначение заказа
     * @param problem       чем объясняется неуспех подбора
     * @param variants      варианты, если обозначению соответствует
     *                      несколько изделий
     */
    public record TreeRow(
            Long rowId,
            String orderNumber,
            int depth,
            String productDisplay,
            String quantity,
            boolean matched,
            String matchLabel,
            ru.company.production.entity.ProductType productType,
            String role,
            String problem,
            List<String> variants,
            boolean kitting
    ) {

        /** Есть ли что показать в колонке «не расшифровано». */
        public boolean hasProblem() {
            return !matched
                    && (problem != null || variants != null);
        }
    }

    /**
     * Разбор дерева строки сверху вниз — от головного заказа к
     * входящим, с сопоставлением каждого изделия с номенклатурой.
     *
     * Обход идёт по уровням, а не по строкам листа: в выгрузке
     * дочерний блок напечатан выше родительского, и «сверху вниз» для
     * диспетчера означает именно подчинённость заказов, а не
     * порядок строк в Excel.
     */
    @Transactional(readOnly = true)
    public List<TreeRow> treeBreakdown(Long rowId) {

        List<ZnpImportRow> tree = collectTree(requirePending(rowId));

        Map<Long, ZnpImportProductMatcher.ProductMatch> matches =
                new LinkedHashMap<>();

        for (ZnpImportRow node : tree) {
            matches.put(node.getId(), matchOf(node));
        }

        Long sensorId = sensorRowId(tree, matches);

        Map<Long, Integer> depths = new HashMap<>();
        List<TreeRow> rows = new ArrayList<>();

        for (int index = 0; index < tree.size(); index++) {

            ZnpImportRow node = tree.get(index);

            ZnpImportRow parent = node.getParentRow();

            int depth = parent == null || !depths.containsKey(parent.getId())
                    ? 0
                    : depths.get(parent.getId()) + 1;

            depths.put(node.getId(), depth);

            ZnpImportProductMatcher.ProductMatch match =
                    matches.get(node.getId());

            rows.add(new TreeRow(
                    node.getId(),
                    node.getOrderNumber(),
                    depth,
                    productDisplay(node),
                    quantityLabel(node),
                    match.matched(),
                    match.label(),
                    match.productType(),
                    role(node, depth, match),
                    match.problem(),
                    match.variants(),
                    occupiesKitting(node.getId(), match, sensorId)
            ));
        }

        return rows;
    }

    /**
     * Занимает ли заказ комплектовочную операцию датчика.
     *
     * Операции маршрута датчика достаются тем заказам, которые в него
     * входят, — комплектующим. Сами изделия верхнего уровня операций
     * не занимают:
     *
     *   * система комплектуется приборами своей отдельной операцией,
     *     и эта операция есть в маршруте всегда, даже когда приборов в
     *     системе нет;
     *   * датчик — тот самый экземпляр, к которому привязывают дерево:
     *     его маршрут и есть список операций, а не его потребитель.
     *
     * Поэтому у дерева «система → датчик → комплектующие» заказов
     * всегда на два больше, чем операций датчика:
     *
     *     ЗНП в дереве = операции ТП датчика + 2
     *
     * Без этого правила сверка отказывала привязке там, где всё
     * сходится: четыре операции датчика и пять заказов дерева —
     * правильная пара (двое верхнего уровня и трое комплектующих).
     *
     * @param rowId    строка дерева
     * @param match    подобранное изделие строки
     * @param sensorId строка датчика привязки; null — датчика в дереве нет
     */
    private static boolean occupiesKitting(
            Long rowId,
            ZnpImportProductMatcher.ProductMatch match,
            Long sensorId
    ) {

        if (sensorId != null && sensorId.equals(rowId)) {
            return false;
        }

        return match == null
                || match.productType()
                    != ru.company.production.entity.ProductType.SYSTEM;
    }

    /**
     * Строка дерева, которая является датчиком привязки: первая
     * подобранная как датчик.
     *
     * По ней ищется выпуск и считаются комплектовочные операции, и
     * она же не занимает собственную операцию.
     */
    private static Long sensorRowId(
            List<ZnpImportRow> tree,
            Map<Long, ZnpImportProductMatcher.ProductMatch> matches
    ) {

        for (ZnpImportRow node : tree) {

            ZnpImportProductMatcher.ProductMatch match =
                    matches.get(node.getId());

            if (match != null
                    && match.matched()
                    && match.productType()
                        == ru.company.production.entity.ProductType.SENSOR) {
                return node.getId();
            }
        }

        return null;
    }

    /**
     * Назначение заказа, которое система видит в его изделии.
     *
     * Правило читает выгрузку так же, как диспетчер: головной заказ
     * дерева комплектует датчик или систему выпуска, а входящие
     * называют свою работу своим изделием — чувствительный элемент
     * собирается в сборку, штанга комплектуется отдельно.
     *
     * Подпись совпадает с видом подобранного изделия, а не с типом
     * строки буфера: вид (производственный или групповой) выбирает
     * диспетчер, и подсказка не имеет права его опережать.
     */
    private static String role(
            ZnpImportRow node,
            int depth,
            ZnpImportProductMatcher.ProductMatch match
    ) {

        String text = joinTexts(
                node.getProductLabel(), node.getChangeLabel(),
                node.getExtraLabel()
        ).toLowerCase();

        if (text.contains("штанг")) {
            return "комплектование штанг";
        }

        if (text.contains("элемент чувствительный")
                || text.contains("в сборке")) {
            return "комплектование сборки";
        }

        if (depth == 0) {
            return match.productType()
                    == ru.company.production.entity.ProductType.SYSTEM
                    ? "ЗНП на систему (головной)"
                    : "ЗНП на датчик (головной)";
        }

        if (text.contains("подсборка")) {
            return "изготовление подсборок";
        }

        return switch (match.productType()) {
            case SENSOR -> "ЗНП на датчик";
            case CELL -> "ЗНП на ячейку";
            case DEVICE -> "ЗНП на прибор";
            case SYSTEM -> "ЗНП на систему";
            case null -> "составной заказ";
        };
    }

    /** Изделие строки так, как его печатает выгрузка. */
    private static String productDisplay(ZnpImportRow node) {

        String label = node.getProductLabel();

        if (label == null || label.isBlank()) {
            return node.getExtraLabel() == null
                    ? "—"
                    : node.getExtraLabel();
        }

        return node.getChangeLabel() == null
                || node.getChangeLabel().isBlank()
                ? label
                : label + " · " + node.getChangeLabel();
    }

    /** Количество без хвостовых нулей. */
    private static String quantityLabel(ZnpImportRow node) {

        return node.getQuantity() == null
                ? "—"
                : node.getQuantity().stripTrailingZeros().toPlainString();
    }

    private static String joinTexts(String... texts) {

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

        return merged.toString();
    }

    /* ================================================================
     * Предзаполнение формы группового ЗНП
     * ================================================================ */

    /**
     * Данные строки буфера для формы группового заказа.
     *
     * Кнопка «Оформить групповой ЗНП» уводит диспетчера в форму, где
     * те же реквизиты пришлось бы вписывать руками: номер внешнего
     * учёта, количество и изделие. Пустая форма при этом не
     * «безопаснее» — диспетчер переносит значения из той же строки
     * очереди глазами и ошибается именно в них.
     *
     * Изделие подставляется только когда подбор однозначен: несколько
     * подходящих ячеек — выбор человека, а не системы.
     *
     * @param orderNumber    номер заказа из 1С — данные внешнего учёта
     * @param quantity       количество выгрузки
     * @param classifierId   найденное изделие; null — не подбрано
     * @param classifierLabel подпись изделия для подсказки формы
     * @param productType    вид найденного изделия — сверяется с
     *                       видом заказа: ячейку нельзя подставить в
     *                       заказ на приборы
     * @param problem        почему изделие не подставляется
     * @param variants       возможные изделия, если совпадений
     *                       несколько
     */
    public record GroupPrefill(
            String orderNumber,
            java.math.BigDecimal quantity,
            Long classifierId,
            String classifierLabel,
            ru.company.production.entity.ProductType productType,
            String problem,
            List<String> variants
    ) {

        public boolean hasClassifier() {
            return classifierId != null;
        }

        /**
         * Можно ли подставлять изделие в заказ выбранного вида.
         *
         * Справочник формы ограничен типом, который требует вид
         * (ZnpKind#requiredProductType), и значение другого типа
         * select просто не показал бы: диспетчер увидел бы пустое
         * поле вместо предупреждения о несовпадении.
         */
        public boolean fitsKind(ZnpKind kind) {

            return classifierId != null
                    && (kind == null
                        || kind.requiredProductType() == null
                        || kind.requiredProductType() == productType);
        }
    }

    /**
     * Собирает предзаполнение формы группового ЗНП по строке буфера.
     *
     * Метод не меняет буфер: переход к форме — только переход, и
     * отметка «оформлен» остаётся отдельным шагом диспетчера.
     */
    @Transactional(readOnly = true)
    public GroupPrefill groupPrefill(Long rowId) {

        ZnpImportRow row = requirePending(rowId);

        ZnpImportProductMatcher.ProductMatch match = productMatcher.match(
                row.getProductLabel(),
                row.getChangeLabel(),
                row.getExtraLabel()
        );

        return new GroupPrefill(
                row.getOrderNumber(),
                row.getQuantity(),
                match.classifierId(),
                match.label(),
                match.productType(),
                match.problem(),
                match.variants()
        );
    }

    /* ================================================================
     * Выбор вида и отвязка
     * ================================================================ */

    /**
     * Сохраняет выбор вида: производственный или групповой.
     *
     * Отдельная операция, а не часть привязки: диспетчер вправе
     * разметить очередь целиком, а привязку делать позже. Кроме того,
     * только после выбора вида строка получает нужные ей элементы
     * управления — селектор выпуска либо кнопку оформления.
     */
    @Transactional
    public ZnpImportRow setKind(Long rowId, ZnpImportKind kind) {

        ZnpImportRow row = requirePending(rowId);

        if (kind == null || kind == ZnpImportKind.UNKNOWN) {
            throw new IllegalArgumentException(
                    "Выберите вид заказа: производственный или групповой"
            );
        }

        row.setKind(kind);

        return importRowRepository.save(row);
    }

    /**
     * Убирает строку из очереди, ничего не создавая.
     *
     * Нужен для заведомо лишних блоков: заказ уже заведён вручную,
     * строка дублирует другой выпуск или относится к периоду, который
     * диспетчер не разбирает.
     */
    @Transactional
    public ZnpImportRow skip(Long rowId, String note) {

        ZnpImportRow row = requirePending(rowId);

        row.setStatus(ZnpImportStatus.SKIPPED);
        row.setNote(blankToNull(note));
        row.setProcessedAt(LocalDateTime.now());

        return importRowRepository.save(row);
    }

    /**
     * Отмечает обработанной строку группового заказа.
     *
     * Групповой ЗНП оформляется отдельной страницей, и пока диспетчер
     * не нажал «Сохранить» в форме, буфер не знает, что заказ создан.
     * Поэтому отметка ставится вручную — после того, как заказ
     * заведён.
     */
    @Transactional
    public ZnpImportRow markGroupHandled(Long rowId) {

        ZnpImportRow row = requirePending(rowId);

        if (row.getKind() != ZnpImportKind.GROUP) {
            throw new IllegalStateException(
                    "Отметка доступна только групповому заказу"
            );
        }

        row.setStatus(ZnpImportStatus.DONE);
        row.setProcessedAt(LocalDateTime.now());

        return importRowRepository.save(row);
    }

    /**
     * Возвращает строку в очередь: пропуск или ошибочная отметка.
     */
    @Transactional
    public ZnpImportRow reopen(Long rowId) {

        ZnpImportRow row = importRowRepository.findById(rowId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Строка буфера не найдена"
                ));

        if (row.getStatus() == ZnpImportStatus.PENDING) {
            return row;
        }

        row.setStatus(ZnpImportStatus.PENDING);
        row.setProcessedAt(null);

        return importRowRepository.save(row);
    }

    /* ================================================================
     * Привязка производственного ЗНП
     * ================================================================ */

    /**
     * Разрешена ли строке самостоятельная привязка к выпуску.
     *
     * Привязка идёт сверху вниз: дочерний заказ встаёт на следующий
     * уровень дерева того головного ЗНП, к которому привязан его
     * родитель. Пока родитель ждёт обработки, выбираемый диспетчером
     * выпуск никакого «следующего уровня» не даёт, и заказ ушёл бы
     * в чужое дерево отдельной верхушкой — подчинённость файла
     * потерялась бы. Поэтому строка с непривязанным родителем
     * приводится к привязке через голову.
     */
    @Transactional(readOnly = true)
    public void requireAttachable(Long rowId) {

        assertAttachable(requirePending(rowId));
    }

    /** Тот же запрет для уже загруженной строки. */
    private static void assertAttachable(ZnpImportRow row) {

        ZnpImportRow parent = row.getParentRow();

        /*
         * Родитель вне очереди (привязан или пропущен) больше не может
         * стать точкой входа, поэтому блокировать строку бессмысленно:
         * пропуск головного заказа не должен запирать его входящие.
         */
        if (parent == null
                || parent.getStatus() != ZnpImportStatus.PENDING) {
            return;
        }

        throw new IllegalStateException(
                "Заказ «" + row.getOrderNumber() + "» — входящий в «"
                        + parent.getOrderNumber() + "». Сначала привяжите"
                        + " головной заказ: тогда этот встанет на"
                        + " следующий уровень его дерева."
        );
    }

    /**
     * Привязывает головной ЗНП к выпуску и датчику, распределяя всё
     * его дерево.
     *
     * Дерево берётся целиком (сама строка и все потомки): диспетчер
     * привязывает головной заказ, а входящие в него размещаются
     * автоматически — ровно так же, как при ручном заведении
     * комплектующих в карточке выпуска.
     *
     * Порядок обхода — от родителя к детям: дочерний заказ ссылается
     * на уже созданный родительский, поэтому родич обязан быть записан
     * раньше. Каждому заказу дерева даётся своя свободная
     * комплектовочная операция датчика: в один датчик один и тот же
     * заказ войти не может, а разные заказы входят разными операциями.
     *
     * Проверка количества стоит до первого сохранения. Если заказов в
     * дереве больше, чем свободных операций у датчика, часть заказов
     * некуда разместить, и диспетчер получает ошибку с обеими цифрами,
     * а не частично созданное дерево.
     */
    @Transactional
    public String attachToRelease(
            Long rowId,
            Long releaseId,
            Long serialId,
            AppUser author
    ) {
        return attachToRelease(rowId, releaseId, serialId, null, author);
    }

    /**
     * Привязка с явным выбором операции на каждую позицию дерева.
     *
     * Диспетчер вправе сам сказать, какая комплектовочная операция
     * датчика достаётся каждому заказу выгрузки: порядок строк файла
     * порядку маршрута изделия не соответствует, и автоматическое
     * распределение putting заказ на чувствительный элемент в операцию
     * сборки — ошибка, которую видно только позже, в цеху.
     *
     * @param operationsByRow выбор диспетчера: строка буфера → операция;
     *                        пусто или без пары на позицию — операция
     *                        берётся из свободных по порядку маршрута
     */
    @Transactional
    public String attachToRelease(
            Long rowId,
            Long releaseId,
            Long serialId,
            Map<Long, Long> operationsByRow,
            AppUser author
    ) {

        ZnpImportRow row = requirePending(rowId);

        if (row.getKind() != ZnpImportKind.PRODUCTION) {
            throw new IllegalStateException(
                    "Привязка к выпуску доступна производственному заказу. "
                            + "Групповой заказ оформляется отдельной кнопкой."
            );
        }

        assertAttachable(row);

        ProductionOrder release = requireRelease(releaseId);
        ProductSerial serial = requireSerial(release, serialId);

        List<ZnpImportRow> tree = collectTree(row);

        List<Operation> free = freeKittingOperations(serial.getId());

        int demand = kittingDemand(tree);

        if (demand > free.size()) {
            throw new IllegalStateException(
                    "Количество не совпадает: по заказу «"
                            + row.getOrderNumber() + "» в дереве "
                            + tree.size() + " ЗНП, из них " + demand
                            + " занимают комплектовочные операции (система "
                            + "операцию датчика не занимает), а у датчика «"
                            + serial.getFullNumber() + "» свободно всего "
                            + free.size()
                            + ". Проверьте состав файла или выберите другой датчик."
            );
        }

        Map<Long, Operation> assigned = resolveOperations(
                tree, free, operationsByRow
        );

        Map<Long, ProductionOrder> created = new LinkedHashMap<>();

        for (ZnpImportRow node : tree) {
            ProductionOrder parentNode = resolveParent(
                    node, release, created
            );

            /*
             * Система занимает операцию датчика, но не операцию из его
             * маршрута: она комплектуется приборами своей операцией.
             * Связь с номером ей нужна (дерево привязывается целиком),
             * операции — нет, и она остаётся пустой.
             */
            Operation operation = assigned.get(node.getId());

            ProductionOrder order = created.get(node.getId());

            if (order == null) {
                order = createOrder(node, parentNode, operation, author);
                created.put(node.getId(), order);
            }

            /*
             * Датчик один на всё дерево: комплектующие входят в тот же
             * экземпляр изделия, к которому привязан головной заказ.
             */
            serialKittingService.attach(
                    order,
                    List.of(serial.getId()),
                    operation,
                    author
            );
        }

        LocalDateTime now = LocalDateTime.now();

        for (ZnpImportRow node : tree) {
            ProductionOrder order = created.get(node.getId());

            node.setKind(ZnpImportKind.PRODUCTION);
            node.setStatus(ZnpImportStatus.DONE);
            node.setProductionOrder(order);
            node.setProcessedAt(now);
            node.setNote("Привязан к датчику " + serial.getFullNumber()
                    + " выпуска " + release.getNumber());
        }

        importRowRepository.saveAll(tree);

        String message = "Заказ «" + row.getOrderNumber()
                + "» и входящие (" + tree.size() + " шт., из них "
                + demand + " в комплектовочных операциях) привязаны к датчику "
                + serial.getFullNumber() + " выпуска " + release.getNumber();

        long left = free.size() - demand;

        if (left > 0) {
            message += ". У датчика осталось " + left
                    + " свободных комплектовочных операций";
        }

        return message;
    }

    /**
     * Заказ-родитель для узла дерева.
     *
     * Верхний уровень дерева (тот, что привязывает диспетчер) встаёт
     * внутрь выпуска. Остальные — внутрь только что созданного заказа
     * своего родителя, сохраняя подчинённость файла.
     */
    private ProductionOrder resolveParent(
            ZnpImportRow node,
            ProductionOrder release,
            Map<Long, ProductionOrder> created
    ) {
        if (node.getParentRow() == null) {
            return release;
        }

        ProductionOrder parent = created.get(node.getParentRow().getId());

        if (parent != null) {
            return parent;
        }

        /*
         * Родитель уже обработан раньше: тогда его заказ берётся из
         * строки буфера, и дочерний встраивается в него.
         */
        ZnpImportRow parentRow = node.getParentRow();

        if (parentRow.getProductionOrder() != null) {
            return parentRow.getProductionOrder();
        }

        return release;
    }

    /**
     * Операции, назначенные позициям дерева.
     *
     * Без выбора диспетчера операции берутся из свободных по порядку
     * маршрута — прежнее поведение. С выбором — каждая позиция получает
     * названную операцию, а не первую найденную свободную.
     *
     * Две проверки держат смысл комплектования: операция обязана быть
     * среди свободных этого датчика (чужая или уже занятая разрушила бы
     * связь заказа с изделием) и обязана доставаться одному заказу
     * дерева (в один датчик одна операция впускает один заказ).
     *
     * Позиция без выбора добирается первой неиспользованной свободной:
     * диспетчер вправе разметить не всё дерево целиком.
     *
     * Возвращается картой «строка буфера → операция»: система в ней
     * отсутствует, потому что операцию датчика она не берёт, и вызывающий
     * обязан привязать её без операции, а не первой попавшейся.
     */
    private Map<Long, Operation> resolveOperations(
            List<ZnpImportRow> tree,
            List<Operation> free,
            Map<Long, Long> operationsByRow
    ) {

        /*
         * Система в карте отсутствует: операцию датчика она не берёт.
         * Порядок обхода тот же, поэтому «автоматически» по-прежнему
         * значит операции маршрута по порядку.
         */
        List<ZnpImportRow> kitting = kittingRows(tree);

        if (operationsByRow == null || operationsByRow.isEmpty()) {
            Map<Long, Operation> automatic = new LinkedHashMap<>();

            for (int index = 0; index < kitting.size(); index++) {
                automatic.put(
                        kitting.get(index).getId(),
                        free.get(index)
                );
            }

            return automatic;
        }

        Map<Long, Operation> available = new LinkedHashMap<>();

        for (Operation operation : free) {
            available.put(operation.getId(), operation);
        }

        Map<Long, Operation> assigned = new LinkedHashMap<>();
        Set<Long> used = new HashSet<>();
        int cursor = 0;

        for (ZnpImportRow node : kitting) {

            Long chosen = operationsByRow.get(node.getId());
            Operation operation;

            if (chosen == null) {

                while (cursor < free.size()
                        && used.contains(free.get(cursor).getId())) {
                    cursor++;
                }

                if (cursor >= free.size()) {
                    throw new IllegalStateException(
                            "Свободных комплектовочных операций датчика не "
                                    + "хватает на заказ «" + node.getOrderNumber()
                                    + "»: выберите операции для всех позиций дерева."
                    );
                }

                operation = free.get(cursor++);
            } else {
                operation = available.get(chosen);

                if (operation == null) {
                    throw new IllegalStateException(
                            "Комплектовочная операция для заказа «"
                                    + node.getOrderNumber()
                                    + "» не входит в свободные операции этого "
                                    + "датчика — выберите другую."
                    );
                }
            }

            if (!used.add(operation.getId())) {
                throw new IllegalStateException(
                        "Операция «" + operationLabel(operation)
                                + "» назначена нескольким заказам: одна операция "
                                + "датчика принимает один заказ."
                );
            }

            assigned.put(node.getId(), operation);
        }

        return assigned;
    }

    /** Позиции дерева, занимающие комплектовочную операцию датчика. */
    private List<ZnpImportRow> kittingRows(List<ZnpImportRow> tree) {

        Map<Long, ZnpImportProductMatcher.ProductMatch> matches =
                matchesOf(tree);

        Long sensorId = sensorRowId(tree, matches);

        List<ZnpImportRow> rows = new ArrayList<>();

        for (ZnpImportRow node : tree) {
            if (occupiesKitting(
                    node.getId(), matches.get(node.getId()), sensorId
            )) {
                rows.add(node);
            }
        }

        return rows;
    }

    /* ================================================================
     * Переход к оформлению группового заказа
     * ================================================================
     *
     * Адрес формы отдаёт само представление строки
     * ({@link ZnpImportRowView#groupFormUrl()}): выбор вида определяется
     * реквизитами блока, и держать это правило в сервисе значило бы
     * расходиться с шаблоном при первом же новом групповом виде.
     */

    /* ================================================================
     * Служебное
     * ================================================================ */

    /**
     * Дерево строки: она сама и все потомки, родитель раньше детей.
     *
     * Обход в ширину с явной очередью: в отчёте дочерний блок может
     * стоять выше родительского, поэтому порядок строк листа для
     * построения дерева не годится.
     */
    private List<ZnpImportRow> collectTree(ZnpImportRow root) {

        List<ZnpImportRow> pending = importRowRepository
                .findByStatusOrdered(ZnpImportStatus.PENDING);

        Map<Long, List<ZnpImportRow>> childrenByParent = new HashMap<>();

        for (ZnpImportRow row : pending) {
            if (row.getParentRow() != null) {
                childrenByParent
                        .computeIfAbsent(
                                row.getParentRow().getId(),
                                key -> new ArrayList<>()
                        )
                        .add(row);
            }
        }

        List<ZnpImportRow> tree = new ArrayList<>();
        Deque<ZnpImportRow> queue = new ArrayDeque<>();
        Set<Long> seen = new HashSet<>();

        queue.add(root);

        while (!queue.isEmpty()) {
            ZnpImportRow current = queue.poll();

            if (!seen.add(current.getId())) {
                continue;
            }

            tree.add(current);
            queue.addAll(childrenByParent.getOrDefault(
                    current.getId(), List.of()
            ));
        }

        return tree;
    }

    /**
     * Свободные комплектовочные операции датчика.
     *
     * Берутся из базового маршрута изделия датчика (тот же источник,
     * что у выбора операции в форме ЗНП), и из них вычитаются
     * операции, которыми датчик уже укомплектован действующими
     * заказами. Порядок — за маршрутом, чтобы распределение было
     * предсказуемым при повторной загрузке того же файла.
     */
    private List<Operation> freeKittingOperations(Long serialId) {

        List<Operation> route =
                productionOrderService.findSerialKittingOperations(serialId);

        if (route.isEmpty()) {
            return List.of();
        }

        Set<Long> covered =
                serialLinkRepository.findCoveredOperationIdsBySerialId(
                        serialId
                );

        List<Operation> free = new ArrayList<>();

        for (Operation operation : route) {
            if (operation.getId() != null
                    && !covered.contains(operation.getId())) {
                free.add(operation);
            }
        }

        return free;
    }

    /**
     * Создаёт заказ-комплектующий по строке буфера.
     *
     * Заказ заводится напрямую, а не через форму
     * {@code ProductionOrderService#create}: форме нужны выбор датчиков
     * и операции в составе, а здесь состав задаёт привязка
     * {@link SerialKittingService#attach}, вызываемая сразу после
     * создания. Проверка номера при этом остаётся: повтор из
     * внешнего учёта диспетчер обязан увидеть, а не получить дубль.
     */
    private ProductionOrder createOrder(
            ZnpImportRow node,
            ProductionOrder parent,
            Operation operation,
            AppUser author
    ) {
        String number = node.getOrderNumber().trim();

        if (productionOrderRepository.existsByNumber(number)) {
            Optional<ProductionOrder> existing =
                    productionOrderRepository.findByNumber(number);

            if (existing.isPresent()) {
                return existing.get();
            }
        }

        ProductionOrder order = new ProductionOrder();

        order.setNumber(number);
        order.setParentProductionOrder(parent);
        order.setZnpKind(ZnpKind.KITTING);
        order.setCustomerOrder(parent.getCustomerOrder());
        order.setProductionOperation(operation);
        order.setOrderDate(LocalDate.now());
        order.setDueDate(parent.getDueDate());
        order.setStatus(ProductionOrderStatus.NEW);
        order.setActive(true);
        order.setCreatedBy(author);
        order.setNote("Занесён из выгрузки 1С, партия "
                + node.getBatchKey());

        return productionOrderRepository.save(order);
    }

    private ZnpImportRow requirePending(Long rowId) {
        ZnpImportRow row = importRowRepository.findById(rowId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Строка буфера не найдена"
                ));

        if (row.getStatus() != ZnpImportStatus.PENDING) {
            throw new IllegalStateException(
                    "Строка «" + row.getOrderNumber()
                            + "» уже обработана"
            );
        }

        return row;
    }

    private ProductionOrder requireRelease(Long releaseId) {

        if (releaseId == null) {
            throw new IllegalArgumentException(
                    "Выберите заказ на производство (ЗП)"
            );
        }

        ProductionOrder release = productionOrderRepository
                .findDetailedById(releaseId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Заказ на производство не найден"
                ));

        if (!release.isActive()) {
            throw new IllegalStateException(
                    "Заказ «" + release.getNumber()
                            + "» снят с работы — комплектующий"
                            + " в него не вносят"
            );
        }

        /*
         * Иерархия не важна: датчик может быть выпущен как корневым
         * заказом, так и вложенным ЗНП — привязка идёт туда, где
         * серийник этого датчика действительно есть (это проверяет
         * requireSerial).
         */

        return release;
    }

    /**
     * Датчик обязан быть выпущен выбранным заказом.
     *
     * Проверка та же, что у ручного комплектования: комплектующий
     * входит внутрь конкретного экземпляра, и номер чужого выпуска
     * приписал бы операцию не тому изделию.
     */
    private ProductSerial requireSerial(
            ProductionOrder release,
            Long serialId
    ) {
        if (serialId == null) {
            throw new IllegalArgumentException(
                    "Выберите датчик выпуска, в который входит заказ"
            );
        }

        return serialKittingService
                .findAvailableSerials(release.getId())
                .stream()
                .filter(serial -> serialId.equals(serial.getId()))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException(
                        "Датчик не относится к выпуску «"
                                + release.getNumber() + "»"
                ));
    }

    /**
     * Вид, который система предлагает по данным файла.
     *
     * Предложение — только подсказка: окончательный выбор делает
     * диспетчер, и сохранённый вид (если он уже выбран) не
     * перезаписывается.
     */
    private static ZnpImportKind suggestKind(ZnpImportRow row) {

        if (row.getKind() != null && row.getKind() != ZnpImportKind.UNKNOWN) {
            return row.getKind();
        }

        return row.isGroupSuggested()
                ? ZnpImportKind.GROUP
                : ZnpImportKind.PRODUCTION;
    }

    /**
     * Несёт ли текст подсказку «Подсборка».
     *
     * Тот же признак, что в {@link OneCZnpImportRow#subassemblyHint()}:
     * блок с подсборкой — заказ на изготовление ячеек, то есть
     * групповой, и предложение вида строит и парсер, и буфер.
     */
    private static boolean containsSubassembly(String value) {
        return value != null && value.toLowerCase().contains("подсборка");
    }

    /** Пояснение предложения — видно в подсказке строки. */
    private static String suggestReason(ZnpImportRow row) {
        if (row.getKind() != null && row.getKind() != ZnpImportKind.UNKNOWN) {
            return "вид выбран диспетчером";
        }

        if (containsSubassembly(row.getProductLabel())
                || containsSubassembly(row.getChangeLabel())
                || containsSubassembly(row.getExtraLabel())) {
            return "в файле есть подсказка «Подсборка»";
        }

        if (row.getQuantity() != null
                && row.getQuantity().signum() > 0
                && row.getQuantity().compareTo(java.math.BigDecimal.ONE) > 0) {
            return "количество " + row.getQuantity().stripTrailingZeros()
                    .toPlainString() + " больше 1";
        }

        return "количество 1 — заказ входит в датчик";
    }

    /**
     * Цепочка родителей вверх: от ближайшего к верхнему уровню.
     *
     * Нужна колонке «подчинённость»: диспетчер видит, в какой заказ
     * входит этот и кто стоит над ним, не раскрывая файл.
     */
    private static List<String> rootChain(
            ZnpImportRow row,
            Map<Long, ZnpImportRow> byId
    ) {
        List<String> chain = new ArrayList<>();
        Set<Long> seen = new HashSet<>();

        ZnpImportRow current = row.getParentRow();

        while (current != null && seen.add(current.getId())) {
            chain.add(current.getOrderNumber());

            ZnpImportRow resolved = byId.get(current.getId());

            current = resolved == null ? null : resolved.getParentRow();
        }

        return chain;
    }

    private static String buildBatchKey(String fileName) {
        String base = fileName == null || fileName.isBlank()
                ? "выгрузка"
                : fileName.replaceAll("[\\\\/:*?\"<>|]", "_");

        return base + " · " + LocalDateTime.now()
                .format(java.time.format.DateTimeFormatter
                        .ofPattern("dd.MM.yyyy HH:mm"));
    }

    /**
     * Партия вставки из буфера: название отчёта + время.
     *
     * Буфер ограничен 100 символами, а название отчёта задаёт
     * администратор и оно бывает длинным: без обрезки вставка падала бы
     * на ошибке БД, и диспетчер видел бы «что-то не сохранилось» вместо
     * разобранной очереди.
     */
    private static String pasteBatchKey(String reportTitle) {
        String base = ("буфер · " + reportTitle)
                .replaceAll("[\\\\/:*?\"<>|]", "_");

        String key = base + " · " + LocalDateTime.now()
                .format(java.time.format.DateTimeFormatter
                        .ofPattern("dd.MM.yyyy HH:mm"));

        return key.length() <= 100 ? key : key.substring(0, 100);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
