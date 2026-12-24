package ru.company.production.service;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import ru.company.production.dto.OneCZnpImportRow;
import ru.company.production.dto.ZnpImportRowView;
import ru.company.production.entity.AppUser;
import ru.company.production.entity.CustomerOrder;
import ru.company.production.entity.CustomerOrderStatus;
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
import ru.company.production.repository.CustomerOrderRepository;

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
 * Вторая стадия — {@link #attachToOrder}. Диспетчер привязывает
 * головной заказ к заказу покупателю и его серийникам: заказ
 * покупателя не имеет головного заказа на производство, поэтому
 * дерево заводится своим корневым заказом. Вместе с головным
 * распределяется всё его дерево: у каждого заказа появляется
 * собственный ProductionOrder, родителем становится только что
 * созданный заказ того же дерева, а комплектующие входят в серийник
 * датчика разными комплектовочными операциями — тем же механизмом,
 * что и ручное комплектование (SerialKittingService).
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
    private final CustomerOrderRepository customerOrderRepository;
    private final ZnpImportProductMatcher productMatcher;
    private final ZnpKittingGroupMatcher kittingGroupMatcher;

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
            int existing,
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

            if (existing > 0) {
                text.append(", пропущено уже заведённых ")
                        .append(existing);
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

        /*
         * Номера, которые уже заведены и привязаны: заказ с таким
         * номером есть в базе либо строка буфера уже обработана
         * (DONE). Такие блоки повторно в очередь не попадают — иначе
         * диспетчер разбирал бы уже привязанный ЗНП второй раз.
         */
        List<String> numbers = parsed.rows().stream()
                .map(OneCZnpImportRow::orderNumber)
                .filter(number -> number != null && !number.isBlank())
                .distinct()
                .toList();

        /*
         * Заказы из выгрузки заводятся в учётном виде
         * «ЗНП-<год>-<номер>» (см. #znpOrderNumber), поэтому в базе
         * номер лежит с префиксом. Проверяем оба написания: голое
         * (старые записи и сам буфер) и учётное.
         */
        Set<String> candidateNumbers = new LinkedHashSet<>();

        for (String number : numbers) {
            candidateNumbers.add(number);
            candidateNumbers.add(znpOrderNumber(number));
        }

        Set<String> existingNumbers = new HashSet<>();

        if (!candidateNumbers.isEmpty()) {

            List<String> foundInOrders =
                    productionOrderRepository.findExistingNumbers(
                            candidateNumbers
                    );

            if (foundInOrders != null) {
                existingNumbers.addAll(foundInOrders);
            }

            List<ZnpImportRow> doneRows = importRowRepository
                    .findByStatusAndOrderNumberIn(
                            ZnpImportStatus.DONE, numbers
                    );

            if (doneRows != null) {
                for (ZnpImportRow done : doneRows) {
                    existingNumbers.add(done.getOrderNumber());
                }
            }
        }

        Map<String, ZnpImportRow> savedByNumber = new LinkedHashMap<>();
        int added = 0;
        int duplicates = 0;
        int existing = 0;

        for (OneCZnpImportRow source : parsed.rows()) {
            String number = source.orderNumber();

            if (number == null || number.isBlank()) {
                continue;
            }

            if (existingNumbers.contains(number)
                    || existingNumbers.contains(znpOrderNumber(number))) {
                existing++;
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
                existing,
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
     * Строка блока иерархии вместе с итогом сверки блока с ТП.
     *
     * Диспетчеру важно видеть не только дерево, но и то, нашёлся ли
     * под него техпроцесс с подходящими группами комплектования:
     * строка без ТП привязывается вслепую, а строка с точно
     * совпавшим ТП — уже размечена и её блок можно выделить.
     *
     * Итог считается на блок целиком (головной заказ со всеми
     * входящими) и повторяется в каждой его строке: таблица плоская,
     * и при прокрутке длинного дерева значение не должно теряться.
     *
     * @param view           строка буфера
     * @param depth          глубина в дереве (0 — головной заказ)
     * @param processMatched найден ТП, чьи группы совпали хотя бы с
     *                       одной строкой блока
     * @param exactMatch     совпали все строки блока, включая верхнюю
     * @param processCode    код точно совпавшего ТП; null, если
     *                       точного совпадения нет
     */
    public record HierarchyNode(
            ZnpImportRowView view,
            int depth,
            boolean processMatched,
            boolean exactMatch,
            String processCode
    ) {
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
     *                     порядок — DFS, уровень в {@code depth},
     *                     плюс итог сверки блока с ТП
     * @param subassemblies одиночные заказы изделия из подсборок —
     *                     оформляются групповым ЗНП
     * @param devices      одиночные заказы, чьё изделие нашлось среди
     *                     действующих приборов классификатора
     * @param unsorted     прочее: род не выводятся из наименования,
     *                     решение остаётся за диспетчером
     */
    public record ImportSections(
            List<HierarchyNode> hierarchy,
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

        List<HierarchyNode> hierarchy = new ArrayList<>();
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

        /*
         * Группы комплектования тоже читаются из базы: блок на каждый
         * классификатор один, поэтому кеш по классификатору держит
         * один запрос на дерево, а не на каждую строку.
         */
        Map<Long, List<ZnpKittingGroupMatcher.KittingGroup>> groupsCache =
                new HashMap<>();
        Map<Long, String> processCodes = new HashMap<>();

        /*
         * Блок иерархии накапливается по дереву: очередь приходит
         * DFS-порядком, и следующий головной заказ (depth == 0)
         * закрывает предыдущий блок.
         */
        List<QueueNode> block = new ArrayList<>();

        for (QueueNode node : pendingQueue()) {

            ZnpImportRowView view = node.view();

            boolean treeRow = node.depth() > 0 || view.hasChildren();

            if (node.depth() == 0 && !block.isEmpty()) {
                fillHierarchyBlock(
                        block, hierarchy, matches, groupsCache, processCodes
                );
                block = new ArrayList<>();
            }

            if (treeRow) {
                block.add(node);
                continue;
            }

            if (view.hasSubassemblyHint()) {
                subassemblies.add(view);
                continue;
            }

            ZnpImportProductMatcher.ProductMatch match =
                    matchOf(view, matches);

            if (match.matched()
                    && match.productType() == ProductType.DEVICE) {
                devices.add(new DeviceRow(
                        view, true, match.label(), null, match.variants()
                ));
                continue;
            }

            unsorted.add(view);
        }

        if (!block.isEmpty()) {
            fillHierarchyBlock(
                    block, hierarchy, matches, groupsCache, processCodes
            );
        }

        return new ImportSections(hierarchy, subassemblies, devices, unsorted);
    }

    /**
     * Итог сверки одного дерева: ТП, чьи группы комплектования
     * совпадают с изделиями и характеристиками строк блока.
     *
     * ТП ищется так же, как при привязке: по датчику дерева, а если
     * датчика нет — по головному изделию; у датчика без групп —
     * по классификатору системы. Строчки блока:
     *
     *   * верхняя строка считается совпавшей, если её изделие
     *     распознано в классификаторе (система групп не берёт);
     *   * система ниже верха — тоже совпавшая по распознанию;
     *   * прочие строки — совпали, если их изделие с характеристикой
     *     подошло к названию или изделию для ЗНП какой-то группы.
     *
     * «Есть» ставится, когда группы нашлись и совпала хотя бы одна
     * строка; код ТП показывается только когда совпали все строки
     * блока вместе с верхней — такой блок уже можно заносить без
     * ручной разметки групп.
     */
    private record TreeMatch(
            boolean processMatched,
            boolean exactMatch,
            String processCode
    ) {
    }

    /** Считает итог сверки блока и раздаёт его строкам иерархии. */
    private void fillHierarchyBlock(
            List<QueueNode> block,
            List<HierarchyNode> hierarchy,
            Map<String, ZnpImportProductMatcher.ProductMatch> matches,
            Map<Long, List<ZnpKittingGroupMatcher.KittingGroup>> groupsCache,
            Map<Long, String> processCodes
    ) {

        TreeMatch treeMatch = treeMatch(block, matches, groupsCache,
                processCodes);

        for (QueueNode node : block) {
            hierarchy.add(new HierarchyNode(
                    node.view(),
                    node.depth(),
                    treeMatch.processMatched(),
                    treeMatch.exactMatch(),
                    treeMatch.processCode()
            ));
        }
    }

    /**
     * Сверяет блок с ТП: группы комплектования и признак точного
     * совпадения всех строк.
     */
    private TreeMatch treeMatch(
            List<QueueNode> block,
            Map<String, ZnpImportProductMatcher.ProductMatch> matches,
            Map<Long, List<ZnpKittingGroupMatcher.KittingGroup>> groupsCache,
            Map<Long, String> processCodes
    ) {

        List<ZnpImportProductMatcher.ProductMatch> blockMatches =
                new ArrayList<>(block.size());

        for (QueueNode node : block) {
            blockMatches.add(matchOf(node.view(), matches));
        }

        ZnpImportProductMatcher.ProductMatch target =
                kittingTargetMatch(blockMatches);

        if (target == null || !target.matched()) {
            return new TreeMatch(false, false, null);
        }

        Long classifierId = target.classifierId();

        List<ZnpKittingGroupMatcher.KittingGroup> groups =
                groupsCache.computeIfAbsent(
                        classifierId,
                        key -> kittingGroupMatcher.groupsOf(key)
                );

        if (groups.isEmpty()) {
            Long systemClassId = systemClassifierIdMatch(blockMatches, target);

            if (systemClassId != null) {
                classifierId = systemClassId;

                groups = groupsCache.computeIfAbsent(
                        systemClassId,
                        key -> kittingGroupMatcher.groupsOf(key)
                );
            }
        }

        if (groups.isEmpty()) {
            return new TreeMatch(false, false, null);
        }

        String processCode = processCodes.computeIfAbsent(
                classifierId,
                key -> kittingGroupMatcher.processCodeOf(key)
        );

        boolean anyGroupMatched = false;
        boolean allMatched = true;

        for (int index = 0; index < block.size(); index++) {

            QueueNode node = block.get(index);
            ZnpImportProductMatcher.ProductMatch match =
                    blockMatches.get(index);

            boolean groupMatched = matchesAnyGroup(node.view(), groups);

            if (groupMatched) {
                anyGroupMatched = true;
            }

            boolean rowMatched;

            if (node.depth() == 0
                    || (match != null
                        && match.matched()
                        && match.productType() == ProductType.SYSTEM)) {

                /*
                 * Верхнюю строку и системы сверяют с классификатором:
                 * система групп комплектования не берёт, поэтому её
                 * совпадением считается распознанное изделие.
                 */
                rowMatched = (match != null && match.matched())
                        || groupMatched;
            } else {
                rowMatched = groupMatched;
            }

            allMatched &= rowMatched;
        }

        boolean processMatched = anyGroupMatched;
        boolean exactMatch = processMatched && allMatched
                && processCode != null;

        return new TreeMatch(
                processMatched,
                exactMatch,
                exactMatch ? processCode : null
        );
    }

    /**
     * Совпало ли изделие строки с какой-либо группой комплектования.
     *
     * Сверяют подпись «изделие · характеристика» с названием группы и
     * её изделием для ЗНП: технолог описывает группу по наименованию
     * ЗНП из выгрузки.
     */
    private boolean matchesAnyGroup(
            ZnpImportRowView view,
            List<ZnpKittingGroupMatcher.KittingGroup> groups
    ) {

        if (groups.isEmpty()) {
            return false;
        }

        String display = view.productDisplay();

        for (ZnpKittingGroupMatcher.KittingGroup group : groups) {

            String title = group.matchTitle();

            if (title == null || title.isBlank()) {
                continue;
            }

            if (kittingGroupMatcher.matchTitle(display, title)) {
                return true;
            }
        }

        return false;
    }

    /** Изделие строки по кешу блока. */
    private ZnpImportProductMatcher.ProductMatch matchOf(
            ZnpImportRowView view,
            Map<String, ZnpImportProductMatcher.ProductMatch> matches
    ) {
        return matches.computeIfAbsent(
                matchKey(view),
                key -> productMatcher.match(
                        view.productLabel(),
                        view.changeLabel(),
                        view.extraLabel()
                )
        );
    }

    /**
     * Целевое изделие дерева: первая распознанная строка-датчик, а
     * если датчика нет — головная строка.
     */
    private static ZnpImportProductMatcher.ProductMatch kittingTargetMatch(
            List<ZnpImportProductMatcher.ProductMatch> matches
    ) {

        for (ZnpImportProductMatcher.ProductMatch match : matches) {

            if (match != null
                    && match.matched()
                    && match.productType() == ProductType.SENSOR) {
                return match;
            }
        }

        return matches.isEmpty() ? null : matches.get(0);
    }

    /**
     * Классификатор системы блока, если у целевого изделия нет групп.
     *
     * ТП может быть привязан к системе, а не к датчику, поэтому
     * группы ищут и там. Система с тем же классификатором, что и
     * целевое изделие, не считается отдельной системой.
     */
    private static Long systemClassifierIdMatch(
            List<ZnpImportProductMatcher.ProductMatch> matches,
            ZnpImportProductMatcher.ProductMatch target
    ) {

        for (ZnpImportProductMatcher.ProductMatch match : matches) {

            if (match != null
                    && match.matched()
                    && match.productType() == ProductType.SYSTEM
                    && !match.classifierId().equals(target.classifierId())) {
                return match.classifierId();
            }
        }

        return null;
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
     * Группы комплектования маршрута для страницы привязки.
     *
     * Диспетчер видит, как технолог разбил маршрут датчика на группы:
     * слот, название группы, название изделия для привязки к ней, и
     * отметка «Основной датчик» подсказывает, какая группа забирает
     * серийник головного датчика.
     *
     * Операций в группе может быть несколько: номер ЗНП один на группу,
     * а комплектовать группа обязана каждой своей операцией.
     */
    public record KittingGroupView(
            int slot,
            String name,
            String itemName,
            String operationLabel,
            java.util.List<String> operationLabels,
            boolean mainSensor
    ) {
    }

    /**
     * Строка дерева с сопоставленными группами комплектования.
     *
     * Для каждой строки дерева (кроме системы) показываем все группы
     * комплектования датчика и флаг: сопоставлена ли группа с изделием
     * выгрузки этой строки.
     *
     * @param rowId        идентификатор строки дерева
     * @param orderNumber  номер заказа в 1С
     * @param productLabel изделие по выгрузке
     * @param role         назначение (система / датчик / комплектующее)
     * @param depth        глубина вложенности (для отступа)
     * @param isSystem     признак системы (у системы групп нет)
     * @param groups       группы комплектования с флагом сопоставления
     */
    public record TreeLineGroups(
            Long rowId,
            String orderNumber,
            String productLabel,
            String role,
            int depth,
            boolean isSystem,
            List<GroupSlotMatch> groups
    ) {
    }

    /**
     * Группа комплектования и флаг сопоставления с изделием выгрузки.
     *
     * @param slot       слот группы
     * @param groupName  название группы
     * @param matched    сопоставлена ли группа с изделием выгрузки
     * @param operations названия комплектовочных операций группы
     */
    public record GroupSlotMatch(
            int slot,
            String groupName,
            boolean matched,
            List<String> operations
    ) {
    }

    /**
     * Группы комплектования для каждой строки дерева.
     *
     * Для системы — группа «Система» (если отметка есть): её
     * изделие сверяется с головным названием ЗНП, в который входит
     * прибор. Для остальных строк — все группы комплектования
     * датчика, с флагом: сопоставлена ли группа с изделием выгрузки
     * этой строки.
     */
    @Transactional(readOnly = true)
    public List<TreeLineGroups> treeLineGroups(
            Long rowId,
            Long sensorSerialId
    ) {

        List<ZnpImportRow> tree = collectTree(requirePending(rowId));

        ProductSerial sensor = sensorSerialId == null
                ? null
                : productSerialRepository.findById(sensorSerialId).orElse(null);

        if (sensor == null || sensor.getProductClassifier() == null) {
            return List.of();
        }

        /* Группы комплектования датчика */
        List<ZnpKittingGroupMatcher.KittingGroup> groups =
                kittingGroupMatcher.groupsOf(
                        sensor.getProductClassifier().getId()
                );

        /*
         * Отметка «Система»: слот группы, чьё изделие — система
         * дерева. Ищется у датчика, а если отметки у него нет —
         * у классификатора системы: маршрут «на систему» может
         * быть привязан к самому классу системы.
         */
        Integer systemSlot = systemGroupSlot(tree, sensor);

        /*
         * Группы для сверки системы: если отметка найдена у
         * датчика, но самой группы в его маршруте нет, пробуем
         * маршруты классификатора системы.
         */
        List<ZnpKittingGroupMatcher.KittingGroup> systemGroups = groups;

        if (systemSlot != null
                && systemGroups.stream()
                        .noneMatch(group -> group.slot() == systemSlot)) {

            ZnpImportProductMatcher.ProductMatch target =
                    kittingTarget(tree);

            Long systemClassId = target == null
                    ? null
                    : systemClassifierId(tree, target);

            if (systemClassId != null) {
                systemGroups = kittingGroupMatcher.groupsOf(systemClassId);
            }
        }

        /* Разбор дерева — для получения depth, role, productDisplay */
        List<TreeRow> treeRows = treeBreakdown(rowId);

        List<TreeLineGroups> result = new ArrayList<>();

        for (TreeRow row : treeRows) {
            boolean isSystem = row.productType()
                    == ru.company.production.entity.ProductType.SYSTEM;

            List<GroupSlotMatch> groupMatches = new ArrayList<>();

            if (isSystem) {

                /*
                 * Система берёт только группу «Система»: её
                 * изделие сверяется с головным названием ЗНП,
                 * в который входит прибор. Прочие группы датчика
                 * системе не принадлежат.
                 */
                if (systemSlot != null) {
                    for (ZnpKittingGroupMatcher.KittingGroup group
                            : systemGroups) {

                        if (group.slot() != systemSlot) {
                            continue;
                        }

                        boolean matched = row.productDisplay() != null
                                && kittingGroupMatcher.matchTitle(
                                        row.productDisplay(),
                                        group.matchTitle()
                                );

                        groupMatches.add(new GroupSlotMatch(
                                group.slot(),
                                group.name(),
                                matched,
                                group.operationLabels()
                        ));
                    }
                }

            } else {
                String productLabel = row.productDisplay();

                for (ZnpKittingGroupMatcher.KittingGroup group : groups) {
                    String groupName = group.name();
                    String groupItemName = group.itemName();

                    boolean matched = false;

                    if (productLabel != null) {
                        if (groupName != null && !groupName.isBlank()
                                && kittingGroupMatcher.matchTitle(
                                        productLabel, groupName)) {
                            matched = true;
                        }
                        if (!matched
                                && groupItemName != null
                                && !groupItemName.isBlank()
                                && kittingGroupMatcher.matchTitle(
                                        productLabel, groupItemName)) {
                            matched = true;
                        }
                    }

                    /*
                     * Показываем только сопоставленные группы:
                     * нерелевантные позиции дерева диспетчеру не нужны —
                     * ему видно, к какой группе привязано каждое изделие
                     * и какие комплектовочные операции она закрывает.
                     */
                    if (matched) {
                        groupMatches.add(new GroupSlotMatch(
                                group.slot(),
                                groupName,
                                matched,
                                group.operationLabels()
                        ));
                    }
                }
            }

            result.add(new TreeLineGroups(
                    row.rowId(),
                    row.orderNumber(),
                    row.productDisplay(),
                    row.role(),
                    row.depth(),
                    isSystem,
                    groupMatches
            ));
        }

        return result;
    }

    /**
     * Сопоставление группы комплектования с изделием из выгрузки.
     *
     * @param slot          слот группы
     * @param name          название группы
     * @param itemName      изделие для ЗНП
     * @param operationLabel подпись операции
     * @param mainSensor    признак основного датчика
     * @param matchedItem   изделие из выгрузки, совпавшее с группой
     */
    public record KittingGroupMatchView(
            int slot,
            String name,
            String itemName,
            String operationLabel,
            boolean mainSensor,
            String matchedItem
    ) {
    }

    /**
     * Группы комплектования маршрута изделия, к которому привязано
     * дерево, — в порядке слотов.
     */
    @Transactional(readOnly = true)
    public List<KittingGroupView> kittingGroupViews(Long rowId) {

        List<ZnpImportRow> tree = collectTree(requirePending(rowId));

        List<ZnpKittingGroupMatcher.KittingGroup> groups =
                kittingGroups(tree);

        Integer mainSlot = mainSensorGroupSlot(tree);

        List<KittingGroupView> views = new ArrayList<>();

        for (ZnpKittingGroupMatcher.KittingGroup group : groups) {
            views.add(new KittingGroupView(
                    group.slot(),
                    group.name(),
                    group.itemName(),
                    group.operationLabel(),
                    group.operationLabels(),
                    mainSlot != null && mainSlot == group.slot()
            ));
        }

        return views;
    }

    /**
     * Сопоставление групп комплектования с изделиями из выгрузки.
     *
     * Для каждой группы комплектования датчика находим изделие из
     * дерева выгрузки, которое совпадает с названием группы или
     * изделием для ЗНП. Основная группа (отмечена "Основной датчик")
     * сопоставляется с головным датчиком дерева.
     */
    @Transactional(readOnly = true)
    public List<KittingGroupMatchView> kittingGroupMatches(
            Long rowId,
            Long sensorSerialId
    ) {

        List<ZnpImportRow> tree = collectTree(requirePending(rowId));

        ProductSerial sensor = sensorSerialId == null
                ? null
                : productSerialRepository.findById(sensorSerialId).orElse(null);

        if (sensor == null || sensor.getProductClassifier() == null) {
            return List.of();
        }

        /* Группы комплектования датчика */
        List<ZnpKittingGroupMatcher.KittingGroup> groups =
                kittingGroupMatcher.groupsOf(
                        sensor.getProductClassifier().getId()
                );

        Integer mainSlot = kittingGroupMatcher.mainSensorGroupSlot(
                sensor.getProductClassifier().getId()
        );

        /* Изделия из дерева выгрузки (кроме системы и головного датчика) */
        List<ZnpImportRow> items = new ArrayList<>();
        for (ZnpImportRow node : tree) {
            if (!isSystemRow(node) && !isMainSensorRow(node, tree)) {
                items.add(node);
            }
        }

        List<KittingGroupMatchView> result = new ArrayList<>();

        for (ZnpKittingGroupMatcher.KittingGroup group : groups) {
            boolean isMain = mainSlot != null && mainSlot == group.slot();

            /* Ищем изделие из выгрузки, которое совпадает с группой */
            String matchedItem = findMatchedItem(group, items);

            result.add(new KittingGroupMatchView(
                    group.slot(),
                    group.name(),
                    group.itemName(),
                    group.operationLabel(),
                    isMain,
                    matchedItem
            ));
        }

        return result;
    }

    /** Проверяет, является ли строка системой. */
    private boolean isSystemRow(ZnpImportRow row) {
        ZnpImportProductMatcher.ProductMatch match = matchOf(row);
        return match != null
                && match.matched()
                && match.productType() == ProductType.SYSTEM;
    }

    /** Проверяет, является ли строка головным датчиком. */
    private boolean isMainSensorRow(ZnpImportRow row, List<ZnpImportRow> tree) {
        ZnpImportProductMatcher.ProductMatch target = kittingTarget(tree);
        if (target == null || !target.matched()) {
            return false;
        }

        ZnpImportProductMatcher.ProductMatch match = matchOf(row);
        return match != null
                && match.matched()
                && match.productType() == ProductType.SENSOR
                && match.classifierId().equals(target.classifierId());
    }

    /** Ищет изделие из выгрузки, которое совпадает с группой. */
    private String findMatchedItem(
            ZnpKittingGroupMatcher.KittingGroup group,
            List<ZnpImportRow> items
    ) {
        String groupName = group.name();
        String groupItemName = group.itemName();

        for (ZnpImportRow item : items) {
            String productLabel = item.getProductLabel();
            if (productLabel == null) {
                continue;
            }

            /* Сравниваем с названием группы */
            if (groupName != null
                    && !groupName.isBlank()
                    && kittingGroupMatcher.matchTitle(productLabel, groupName)) {
                return productLabel;
            }

            /* Сравниваем с изделием для ЗНП */
            if (groupItemName != null
                    && !groupItemName.isBlank()
                    && kittingGroupMatcher.matchTitle(productLabel, groupItemName)) {
                return productLabel;
            }
        }

        return null;
    }

    /**
     * Свободные группы комплектования датчика для выбора диспетчером.
     *
     * В списке одна строка на группу — её первая операция по маршруту:
     * выбранная операция однозначно называет группу, и заказ закроет
     * все её операции. Показывать каждую операцию отдельно значило бы
     * предлагать диспетчеру одну группу несколько раз.
     */
    @Transactional(readOnly = true)
    public List<OperationOption> kittingOperationOptions(Long serialId) {

        ProductSerial serial = serialId == null
                ? null
                : productSerialRepository.findById(serialId).orElse(null);

        if (serial == null || serial.getProductClassifier() == null) {
            return List.of();
        }

        List<ZnpKittingGroupMatcher.KittingGroup> groups =
                kittingGroupMatcher.groupsOf(
                        serial.getProductClassifier().getId()
                );

        Integer mainSlot = kittingGroupMatcher.mainSensorGroupSlot(
                serial.getProductClassifier().getId()
        );

        List<ZnpKittingGroupMatcher.KittingGroup> available =
                withoutMainGroup(
                        freeKittingGroups(groups, serialId),
                        effectiveMainSlot(groups, mainSlot)
                );

        List<OperationOption> options = new ArrayList<>();

        for (ZnpKittingGroupMatcher.KittingGroup group : available) {
            if (group.operationId() != null) {
                options.add(new OperationOption(
                        group.operationId(), group.operationLabel()
                ));
            }
        }

        return options;
    }

    /**
     * Наименование операции без кода — подпись в списке выбора.
     *
     * Диспетчеру в выпадающем списке нужен смысл операции, а не её
     * внутренний код: код только удлиняет строку и путает выбор.
     */
    private static String operationNameOnly(Operation operation) {

        OperationName name = operation.getOperationName();

        if (name == null) {
            return "Операция №" + operation.getId();
        }

        return name.getName() == null || name.getName().isBlank()
                ? "Операция №" + operation.getId()
                : name.getName();
    }

    /**
     * Предлагаемая группа для каждой позиции дерева у выбранного
     * датчика: строка буфера → идентификатор первой операции группы.
     *
     * Распределение то же, что при автоматической привязке: сначала
     * совпадение изделия ЗНП с полем «Изделие для ЗНП» группы, затем
     * первая свободная группа по маршруту. Группа предлагается только
     * один раз — две позиции дерева не могут получить одну группу.
     * Страница показывает предложение предвыбранным в списке, а
     * привязка повторно проверяет уникальность.
     */
    @Transactional(readOnly = true)
    public Map<Long, Long> suggestedOperations(
            Long rowId,
            Long sensorSerialId
    ) {

        if (sensorSerialId == null) {
            return Map.of();
        }

        List<ZnpImportRow> tree = collectTree(requirePending(rowId));

        List<ZnpKittingGroupMatcher.KittingGroup> groups =
                kittingGroups(tree);

        if (groups.isEmpty()) {
            return Map.of();
        }

        Integer mainSlot = distributionMainSlot(tree, groups);

        List<ZnpKittingGroupMatcher.KittingGroup> available =
                withoutMainGroup(
                        freeKittingGroups(groups, sensorSerialId),
                        mainSlot
                );

        if (available.isEmpty()) {
            return Map.of();
        }

        Map<Long, Long> suggestions = new LinkedHashMap<>();
        Set<Integer> used = new HashSet<>();

        for (ZnpImportRow node : kittingRows(tree)) {

            ZnpKittingGroupMatcher.KittingGroup group =
                    kittingGroupMatcher.match(
                            node.getProductLabel(), available
                    );

            if (group != null && used.contains(group.slot())) {
                group = null;
            }

            if (group == null) {
                for (ZnpKittingGroupMatcher.KittingGroup candidate
                        : available) {
                    if (!used.contains(candidate.slot())) {
                        group = candidate;
                        break;
                    }
                }
            }

            if (group == null || group.operationId() == null) {
                break;
            }

            used.add(group.slot());
            suggestions.put(node.getId(), group.operationId());
        }

        return suggestions;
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
     * Все действующие заказы покупателя — режим «Показать все заказы».
     *
     * Список отдаётся, когда отбор по изделию не сработал: диспетчер
     * обязан иметь возможность посмотреть весь список и понять
     * причину своими глазами, а не остаться перед пустым селектом.
     */
    @Transactional(readOnly = true)
    public List<CustomerOrderOption> availableCustomerOrders() {
        return customerOrderOptions(customerOrderRepository.findAll());
    }

    /** Активные заказы покупателя, свежие сверху: по дате, затем по номеру. */
    private static List<CustomerOrderOption> customerOrderOptions(
            List<CustomerOrder> orders) {

        List<CustomerOrder> sorted = new ArrayList<>();

        for (CustomerOrder order : orders) {
            if (order.isActive()) {
                sorted.add(order);
            }
        }

        sorted.sort(Comparator
                .comparing(CustomerOrder::getOrderDate,
                        Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(CustomerOrder::getNumber,
                        Comparator.nullsLast(Comparator.reverseOrder())));

        List<CustomerOrderOption> options = new ArrayList<>();

        for (CustomerOrder order : sorted) {
            options.add(new CustomerOrderOption(
                    order.getId(),
                    order.getNumber(),
                    order.getFormattedOrderDate(),
                    0
            ));
        }

        return options;
    }

    /**
     * Кандидат на привязку: заказ покупателя и число свободных пар.
     *
     * @param customerOrderId идентификатор заказа покупателя
     * @param number          номер заказа покупателя
     * @param orderDateLabel  дата заказа в подписи
     * @param freePairs       сколько свободных пар «система + датчик»
     *                        нашлось в этом заказе
     */
    public record CustomerOrderOption(
            Long customerOrderId,
            String number,
            String orderDateLabel,
            int freePairs
    ) {

        /** Подпись строки выбора. */
        public String label() {
            return number + " · " + orderDateLabel
                    + (freePairs > 0
                    ? " · свободных пар: " + freePairs
                    : "");
        }
    }

    /**
     * Результат отбора заказов покупателя: список и число отсеянных.
     *
     * Число нужно странице привязки обязательно: сокращённый список
     * без подписи читается как «заказов нет», и диспетчер идёт
     * заводить заказ вместо того, чтобы посмотреть, почему
     * существующий не подошёл.
     */
    public record CustomerOrderFilter(
            List<CustomerOrderOption> orders,
            int hidden
    ) {

        /** Показывать ли подпись об отсеянных заказах. */
        public boolean filtered() {
            return hidden > 0;
        }
    }

    /**
     * Отбор заказов покупателя для строки буфера.
     *
     * Отбор идёт от заказа покупателя, а не от выпуска: заказ
     * покупателя не имеет головного заказа на производство, а его
     * серийники выдаются позициям сразу на этапе заказа. Поэтому
     * кандидат — тот заказ, где есть изделие этого дерева:
     * позиция-система и позиция-датчик с тем же классификатором, у
     * которых ещё нет привязанных ЗНП.
     *
     * Изделие не расшифровано — сужать список нечем, отдаём все
     * заказы: пробел в классификаторе не имеет права лишать
     * диспетчера работы.
     */
    @Transactional(readOnly = true)
    public CustomerOrderFilter filterCustomerOrders(Long rowId, boolean all) {

        ZnpImportRow root = requirePending(rowId);

        List<ZnpImportRow> tree = collectTree(root);

        ZnpImportProductMatcher.ProductMatch match = kittingTarget(tree);

        if (all || match == null || !match.matched()) {
            return new CustomerOrderFilter(availableCustomerOrders(), 0);
        }

        Long systemClassId = systemClassifierId(tree, match);

        /*
         * Если система есть в дереве — ищем заказы, где есть и система,
         * и датчик. Это основной сценарий: дерево "система → датчик →
         * комплектующие" ищется в заказе покупателя.
         */
        if (systemClassId != null) {
            List<Long> orderIds = productSerialRepository
                    .findCustomerOrdersWithFreeSystemAndSensor(
                            systemClassId,
                            match.classifierId()
                    );

            /* Дедупликация: один заказ может появиться несколько раз,
             * если у него несколько серийников-систем или датчиков. */
            Set<Long> uniqueIds = new LinkedHashSet<>(orderIds);

            if (!uniqueIds.isEmpty()) {
                List<CustomerOrder> orders = customerOrderRepository
                        .findAllById(uniqueIds);

                List<CustomerOrderOption> fitting =
                        customerOrderOptions(orders);

                List<CustomerOrderOption> withPairs = new ArrayList<>();

                for (CustomerOrderOption option : fitting) {
                    withPairs.add(new CustomerOrderOption(
                            option.customerOrderId(),
                            option.number(),
                            option.orderDateLabel(),
                            0  // количество пар не важно для фильтра
                    ));
                }

                Set<Long> fittingIds = new HashSet<>();

                for (CustomerOrderOption option : withPairs) {
                    fittingIds.add(option.customerOrderId());
                }

                int hidden = 0;

                for (CustomerOrderOption option : availableCustomerOrders()) {
                    if (!fittingIds.contains(option.customerOrderId())) {
                        hidden++;
                    }
                }

                return new CustomerOrderFilter(withPairs, hidden);
            }
        }

        /*
         * Если системы нет в дереве — ищем заказы, где есть только
         * свободный датчик. Это сценарий "датчик комплектует сам себя".
         */
        List<ProductSerial> free = productSerialRepository
                .findFreeSerialsOfProductInCustomerOrders(
                        match.classifierId(),
                        match.sensorCatalogId(),
                        null  // система не требуется
                );

        if (free.isEmpty() && match.productType()
                == ru.company.production.entity.ProductType.SENSOR) {
            free = productSerialRepository
                    .findFreeSensorSerialsInCustomerOrders();
        }

        Map<Long, CustomerOrder> ordersById = new LinkedHashMap<>();
        Map<Long, List<ProductSerial>> freeByOrder = new LinkedHashMap<>();

        for (ProductSerial serial : free) {

            CustomerOrder order = serial.getCustomerOrderItem()
                    .getCustomerOrder();

            ordersById.put(order.getId(), order);

            freeByOrder
                    .computeIfAbsent(order.getId(), key -> new ArrayList<>())
                    .add(serial);
        }

        List<CustomerOrder> fittingOrders = new ArrayList<>();
        Map<Long, Integer> pairsByOrder = new HashMap<>();

        for (Map.Entry<Long, List<ProductSerial>> entry
                : freeByOrder.entrySet()) {

            int pairs = serialPairs(
                    entry.getValue(),
                    match.classifierId(),
                    match.sensorCatalogId(),
                    systemClassId
            ).size();

            if (pairs == 0) {
                continue;
            }

            fittingOrders.add(ordersById.get(entry.getKey()));
            pairsByOrder.put(entry.getKey(), pairs);
        }

        List<CustomerOrderOption> fitting =
                customerOrderOptions(fittingOrders);

        List<CustomerOrderOption> withPairs = new ArrayList<>();

        for (CustomerOrderOption option : fitting) {
            withPairs.add(new CustomerOrderOption(
                    option.customerOrderId(),
                    option.number(),
                    option.orderDateLabel(),
                    pairsByOrder.getOrDefault(
                            option.customerOrderId(), 0
                    )
            ));
        }

        Set<Long> fittingIds = new HashSet<>();

        for (CustomerOrderOption option : withPairs) {
            fittingIds.add(option.customerOrderId());
        }

        int hidden = 0;

        for (CustomerOrderOption option : availableCustomerOrders()) {
            if (!fittingIds.contains(option.customerOrderId())) {
                hidden++;
            }
        }

        return new CustomerOrderFilter(withPairs, hidden);
    }

    /**
     * Классификатор системы дерева.
     *
     * Дерево «система → датчик → комплектующие» ищет в заказе
     * покупателя обе позиции: систему и датчик. Классификатор системы
     * берётся из той же строки, что и её изделие; если система в
     * дереве не распознана (или сама система — целевое изделие), отбор
     * идёт только по датчику.
     */
    private Long systemClassifierId(
            List<ZnpImportRow> tree,
            ZnpImportProductMatcher.ProductMatch target
    ) {

        for (ZnpImportRow node : tree) {

            ZnpImportProductMatcher.ProductMatch match = matchOf(node);

            if (match != null
                    && match.matched()
                    && match.productType() == ProductType.SYSTEM
                    && !match.classifierId().equals(target.classifierId())) {
                return match.classifierId();
            }
        }

        return null;
    }

    /** Пара серийников «система + датчик» одного заказа покупателя. */
    private record SerialPair(
            ProductSerial system,
            ProductSerial sensor
    ) {
    }

    /**
     * Пары «система + датчик» из свободных серийников одного заказа.
     *
     * В заказе покупателя система и её датчики идут последовательно
     * по позициям: сначала система, затем её датчики (1-10 штук),
     * потом следующая система и так далее. Группируем по позициям:
     * каждая система "забирает" датчики, которые идут после неё до
     * следующей системы.
     *
     * Системы в дереве нет — пара состоит из одного датчика.
     *
     * Если система есть в дереве, но её нет среди свободных серийников
     * (она уже привязана или отсутствует в заказе) — система не
     * требуется для пары: датчик принимается одиночно.
     */
    private static List<SerialPair> serialPairs(
            List<ProductSerial> free,
            Long classifierId,
            Long sensorClassId,
            Long systemClassId
    ) {

        /* Сортируем по позиции в заказе */
        List<ProductSerial> sorted = new ArrayList<>(free);
        sorted.sort((a, b) -> {
            Integer posA = a.getCustomerOrderItem() != null
                    ? a.getCustomerOrderItem().getPosition() : 0;
            Integer posB = b.getCustomerOrderItem() != null
                    ? b.getCustomerOrderItem().getPosition() : 0;
            return Integer.compare(posA, posB);
        });

        /* Группируем: система → её датчики */
        List<SerialPair> pairs = new ArrayList<>();
        ProductSerial currentSystem = null;

        for (ProductSerial serial : sorted) {
            if (isSystemSerial(serial, systemClassId)) {
                /* Новая система — начинаем новую группу */
                currentSystem = serial;
            } else if (isTargetSerial(serial, classifierId, sensorClassId)) {
                /* Датчик — привязываем к текущей системе */
                pairs.add(new SerialPair(currentSystem, serial));
            }
        }

        return pairs;
    }

    private static boolean isSystemSerial(
            ProductSerial serial,
            Long systemClassId
    ) {
        return systemClassId != null
                && serial.getProductClassifier() != null
                && systemClassId.equals(
                        serial.getProductClassifier().getId()
                );
    }

    private static boolean isTargetSerial(
            ProductSerial serial,
            Long classifierId,
            Long sensorClassId
    ) {
        if (serial.getProductClassifier() != null
                && serial.getProductClassifier().getId()
                        .equals(classifierId)) {
            return true;
        }

        return sensorClassId != null
                && serial.getSensorCatalog() != null
                && sensorClassId.equals(
                        serial.getSensorCatalog().getId()
                );
    }

    /**
     * Изделие, по которому ищется заказ покупателя: датчик дерева.
     *
     * Головной заказ дерева — система («Измеритель температуры
     * многоканальный ДТМ3 Исполнение 0»), и заказ покупателя
     * ищется по её классификатору — тогда список пуст, потому что
     * комплектуют датчик, а не систему. Кандидатом определяет то
     * изделие, которое датчиком является: в дереве оно одно и
     * находится по виду подобранного изделия.
     *
     * Датчика в дереве нет — берётся головное изделие: дерево без
     * системы комплектует само себя, и заказ покупателя обязан
     * искать по нему.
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
     * Вариант привязки: пара серийников заказа покупателя.
     *
     * @param systemSerialId    серийник системы; null, если в дереве
     *                          системы нет
     * @param systemFullNumber  полный номер системы
     * @param systemDisplayName наименование системы
     * @param sensorSerialId    серийник датчика
     * @param sensorFullNumber  полный номер датчика
     * @param sensorDisplayName наименование датчика
     * @param freeGroups        Сколько групп комплектования датчика
     *                          свободно действующими заказами
     * @param needed            Сколько групп занимает это дерево
     */
    public record SerialPairOption(
            Long systemSerialId,
            String systemFullNumber,
            String systemDisplayName,
            Long sensorSerialId,
            String sensorFullNumber,
            String sensorDisplayName,
            long freeGroups,
            int needed
    ) {

        /** Хватает ли датчику свободных групп для всей привязки. */
        public boolean fits() {
            return freeGroups >= needed;
        }

        /** Краткая подпись несовпадения для колонки «группы». */
        public String capacityLabel() {
            return needed + " / " + freeGroups;
        }

        /** Ключ выбора на странице: «система:датчик». */
        public String key() {
            return (systemSerialId == null ? "" : systemSerialId)
                    + ":" + sensorSerialId;
        }
    }

    /**
     * Пары серийников заказа покупателя с остатком свободных операций.
     *
     * В отличие от отбора здесь показаны ВСЕ свободные пары заказа,
     * включая те, куда дерево не влезает: диспетчер обязан видеть
     * причину, по которой пара не подходит, а не молча сокращающийся
     * список.
     */
    @Transactional(readOnly = true)
    public List<SerialPairOption> pairOptions(
            Long rowId,
            Long customerOrderId,
            int needed
    ) {

        List<ZnpImportRow> tree = collectTree(requirePending(rowId));

        ZnpImportProductMatcher.ProductMatch match = kittingTarget(tree);

        if (match == null || !match.matched() || customerOrderId == null) {
            return List.of();
        }

        Long systemClassId = systemClassifierId(tree, match);

        /*
         * Считаются группы, а не операции: номер ЗНП один на группу, и
         * в группе может стоять несколько комплектовочных операций.
         */
        List<ZnpKittingGroupMatcher.KittingGroup> groups =
                kittingGroups(tree);

        Integer mainSlot = effectiveMainSlot(
                groups, mainSensorGroupSlot(tree)
        );

        /*
         * Загружаем ВСЕ свободные серийники заказа с позициями.
         * Система и её датчики идут последовательно по позициям:
         * сначала система, затем её датчики (1-10 штук), потом
         * следующая система. Группировка происходит в serialPairs.
         */
        List<ProductSerial> free = new ArrayList<>(
                productSerialRepository
                        .findAssignableDetailsByCustomerOrderId(customerOrderId)
        );

        List<SerialPairOption> options = new ArrayList<>();

        /*
         * Показываем пары "система + датчик".
         * Если система есть в дереве — ищем пару.
         * Если системы нет — показываем одиночные датчики.
         */
        for (SerialPair pair : serialPairs(
                free,
                match.classifierId(),
                match.sensorCatalogId(),
                systemClassId
        )) {
            ProductSerial sensor = pair.sensor();

            List<ZnpKittingGroupMatcher.KittingGroup> sensorGroups =
                    kittingGroupMatcher.groupsOf(
                            sensorClassifierId(sensor)
                    );

            options.add(new SerialPairOption(
                    pair.system() == null
                            ? null
                            : pair.system().getId(),
                    pair.system() == null
                            ? null
                            : pair.system().getFullNumber(),
                    pair.system() == null
                            ? null
                            : pair.system().getDisplayName(),
                    sensor.getId(),
                    sensor.getFullNumber(),
                    sensor.getDisplayName(),
                    withoutMainGroup(
                            freeKittingGroups(sensorGroups, sensor.getId()),
                            effectiveMainSlot(
                                    sensorGroups,
                                    kittingGroupMatcher
                                            .mainSensorGroupSlot(
                                                    sensorClassifierId(sensor)
                                            )
                            )
                    ).size(),
                    needed
            ));
        }

        return options;
    }

    /** Классификатор изделия серийника; null, если он не задан. */
    private static Long sensorClassifierId(ProductSerial serial) {
        return serial == null || serial.getProductClassifier() == null
                ? null
                : serial.getProductClassifier().getId();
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
     * @param znpOperations операции комплектования, у которых поле
     *                      «Изделие для ЗНП» совпало с изделием строки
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
            boolean kitting,
            List<String> znpOperations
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

        List<ZnpKittingGroupMatcher.KittingGroup> groups =
                kittingGroups(tree);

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
                    occupiesKitting(node.getId(), match, sensorId),
                    znpOperationLabels(node, groups)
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
    /*
     * Назначение строки импорта. Метод открыт пакету: список заказов
     * на производство показывает те же подписи, что и страница
     * привязки, и дублировать правило было бы расхождением.
     */
    static String role(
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

    /*
     * Изделие строки так, как его печатает выгрузка. Метод открыт
     * пакету по той же причине, что и role(): список заказов
     * на производство показывает эту подпись без дублирования.
     */
    static String productDisplay(ZnpImportRow node) {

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
     * Привязывает дерево заказов к заказу покупателя и его серийникам.
     *
     * Заказ покупателя не имеет головного заказа на производство:
     * дерево заводится своим корневым заказом (система), датчик
     * встаёт внутрь него, комплектующие — внутрь датчика и входят в
     * его серийник разными комплектовочными операциями.
     *
     * Дерево берётся целиком (сама строка и все потомки): диспетчер
     * привязывает головной заказ, а входящие размещаются
     * автоматически. Порядок обхода — от родителя к детям: дочерний
     * заказ ссылается на уже созданный родительский, поэтому родитель
     * обязан быть записан раньше.
     *
     * Проверка количества стоит до первого сохранения. Если заказов в
     * дереве больше, чем свободных операций у датчика, часть заказов
     * некуда разместить, и диспетчер получает ошибку с обеими цифрами,
     * а не частично созданное дерево.
     *
     * @param rowId           строка буфера — головной заказ дерева
     * @param customerOrderId заказ покупателя, в позициях которого
     *                        лежат серийники системы и датчика
     * @param systemSerialId  серийник системы; null, если в дереве
     *                        системы нет
     * @param sensorSerialId  серийник датчика, в который входят
     *                        комплектующие дерева
     * @param operationsByRow выбор диспетчера: строка буфера → операция;
     *                        пусто или без пары на позицию — операция
     *                        берётся из свободных по порядку маршрута
     */
    @Transactional
    public String attachToOrder(
            Long rowId,
            Long customerOrderId,
            Long systemSerialId,
            Long sensorSerialId,
            Map<Long, Long> operationsByRow,
            AppUser author
    ) {

        ZnpImportRow row = requirePending(rowId);

        /*
         * Блокируется только групповой заказ: он оформляется формой
         * создания заказа, а не привязкой к серийникам. Неопределённый
         * вид разрешён: дерево иерархии диспетчер привязывает сразу,
         * и по успеху строки становятся производственным видом.
         */
        if (row.getKind() == ZnpImportKind.GROUP) {
            throw new IllegalStateException(
                    "Групповой заказ оформляется отдельной кнопкой —"
                            + " привязка к заказу покупателя доступна"
                            + " производственному заказу."
            );
        }

        assertAttachable(row);

        CustomerOrder customerOrder =
                requireCustomerOrder(customerOrderId);

        /*
         * Порядок жёсткий: сначала заказ покупателя ставится в план, и
         * только потом к его позициям привязываются ЗНП. Привязка к
         * заказу в статусе «Новый» оставила бы склад пустым: строки
         * графика есть, но отбор заданий склада отсекает заказы в
         * статусе NEW, и работа не появилась бы ни у кого.
         */
        if (customerOrder.getStatus() == CustomerOrderStatus.NEW) {
            throw new IllegalStateException(
                    "Заказ покупателя «" + customerOrder.getNumber()
                            + "» не поставлен в план: сначала поставьте его "
                            + "в план (кнопка «Планировать заказ»), и только "
                            + "после этого привязывайте ЗНП"
            );
        }

        ProductSerial systemSerial = requireFreeSerial(
                customerOrder, systemSerialId
        );

        ProductSerial sensorSerial = requireFreeSerial(
                customerOrder, sensorSerialId
        );

        if (systemSerial == null && sensorSerial == null) {
            throw new IllegalArgumentException(
                    "Выберите серийные номера системы и датчика"
            );
        }

        List<ZnpImportRow> tree = collectTree(row);

        /*
         * Комплектующие входят в серийник датчика: датчик — то
         * изделие, операции маршрута которого и есть список
         * комплектовочных операций. Датчика в дереве нет —
         * комплектующие входят в систему.
         */
        ProductSerial targetSerial = sensorSerial == null
                ? systemSerial
                : sensorSerial;

        /*
         * Дерево выгрузки может ветвиться и иметь несколько ярусов, а
         * маршрут датчика — последовательность комплектовочных
         * операций: комплектующие идут одна за другой, а не
         * параллельными ветками. Поэтому всё, что лежит ниже датчика,
         * сводится в одну ветку: цепочка «датчик → ЗНП1 → ЗНП2 → …».
         * Дерево без распознанного датчика сворачивается от головного
         * заказа — правило то же.
         */
        Long anchorId = sensorRowId(tree, matchesOf(tree));

        tree = chainBelow(
                tree,
                anchorId == null ? row.getId() : anchorId,
                row.getId()
        );

        /*
         * Группы комплектования и отметка «Основной датчик»:
         * заказ основной группы включает головной датчик, поэтому
         * его серийник выдаётся именно этому заказу.
         *
         * ЗНП в датчике столько же, сколько групп, а комплектовочных
         * операций в группах может быть больше: заказ закрывает группу
         * целиком, и склад видит каждую её операцию отдельной работой.
         */
        List<ZnpKittingGroupMatcher.KittingGroup> groups =
                kittingGroups(tree);

        Integer mainSlot = distributionMainSlot(tree, groups);

        /*
         * Группа «Система»: её занимает строка системы, а не
         * комплектующие. Операция этой группы — «Комплектование
         * прибора для системы» — и есть работа заказа системы.
         */
        Integer systemSlot = systemGroupSlot(tree, sensorSerial);

        List<Operation> free = kittingOperations(
                groups, targetSerial
        );

        List<ZnpKittingGroupMatcher.KittingGroup> freeGroups =
                freeKittingGroups(groups, targetSerial.getId());

        List<ZnpKittingGroupMatcher.KittingGroup> available =
                withoutGroup(
                        withoutMainGroup(freeGroups, mainSlot),
                        systemSlot
                );

        int demand = kittingDemand(tree);

        if (demand > available.size()) {
            throw new IllegalStateException(
                    "Количество не совпадает: по заказу «"
                            + row.getOrderNumber() + "» в дереве "
                            + tree.size() + " ЗНП, из них " + demand
                            + " занимают группы комплектования (головной "
                            + "датчик и система занимают свои группы), а у датчика «"
                            + targetSerial.getFullNumber() + "» свободно групп: "
                            + available.size()
                            + ". Проверьте состав файла или выберите другой датчик."
            );
        }

        Map<Long, ZnpKittingGroupMatcher.KittingGroup> assigned =
                resolveGroups(tree, available, groups, operationsByRow);

        Map<Long, ProductionOrder> created = new LinkedHashMap<>();

        for (ZnpImportRow node : tree) {
            ProductionOrder parentNode = resolveParent(node, created);

            ZnpKittingGroupMatcher.KittingGroup group =
                    groupOfRow(node, assigned, groups, mainSlot, systemSlot);

            List<Operation> operations = groupOperations(group, free);

            Operation operation = operations.isEmpty()
                    ? null
                    : operations.get(0);

            ProductionOrder order = created.get(node.getId());

            if (order == null) {
                order = createOrder(
                        node, parentNode, customerOrder,
                        operation, author
                );
                created.put(node.getId(), order);
            }

            attachSerial(
                    order, node, systemSerial, sensorSerial,
                    targetSerial, operations, author,
                    isMainSensorRow(node, groups, mainSlot)
            );
        }

        /*
         * Выбранные серийники обязаны быть помечены выпущенными
         * заказами дерева — иначе они остались бы в перечне свободных
         * пар и следующий ЗНП мог бы привязаться к уже занятому
         * номеру. Основной путь помечает их в attachSerial по типу
         * строки; здесь страховка на случай, когда в дереве нет
         * распознанной строки системы или датчика.
         */
        markChosenSerial(
                systemSerial, ProductType.SYSTEM, tree, created
        );
        markChosenSerial(
                sensorSerial, ProductType.SENSOR, tree, created
        );

        LocalDateTime now = LocalDateTime.now();

        String attachment = "Привязан к заказу "
                + customerOrder.getNumber();

        if (systemSerial != null) {
            attachment += ", системе " + systemSerial.getFullNumber();
        }

        if (sensorSerial != null) {
            attachment += ", датчику " + sensorSerial.getFullNumber();
        }

        for (ZnpImportRow node : tree) {
            ProductionOrder order = created.get(node.getId());

            node.setKind(ZnpImportKind.PRODUCTION);
            node.setStatus(ZnpImportStatus.DONE);
            node.setProductionOrder(order);
            node.setProcessedAt(now);
            node.setNote(attachment);
        }

        importRowRepository.saveAll(tree);

        String message = "Заказ «" + row.getOrderNumber()
                + "» и входящие (" + tree.size() + " шт., из них "
                + demand + " в комплектовочных операциях) привязаны к заказу "
                + customerOrder.getNumber();

        if (sensorSerial != null) {
            message += ", датчику " + sensorSerial.getFullNumber();
        }

        if (systemSerial != null) {
            message += ", системе " + systemSerial.getFullNumber();
        }

        long left = available.size() - demand;

        if (left > 0) {
            message += ". У датчика осталось " + left
                    + " свободных групп комплектования";
        }

        return message;
    }

    /**
     * Заказ-родитель для узла дерева.
     *
     * Верхний уровень дерева (тот, что привязывает диспетчер) —
     * корневой заказ на производство заказа покупателя: родителя у
     * него нет. Остальные встают внутрь только что созданного заказа
     * своего родителя, сохраняя подчинённость файла.
     */
    private ProductionOrder resolveParent(
            ZnpImportRow node,
            Map<Long, ProductionOrder> created
    ) {
        if (node.getParentRow() == null) {
            return null;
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

        return null;
    }

    /**
     * Привязка заказа дерева к серийнику.
     *
     * Система и датчик — изделия, которые заказ и выпускает: их
     * серийники помечаются выпущенными этим заказом. Комплектующие
     * входят внутрь серийника датчика — тем же механизмом, что и
     * ручное комплектование (SerialKittingService).
     *
     * Заказ закрывает группу комплектования, а операций в ней может
     * быть несколько: склад видит работу по каждой, поэтому заказ
     * связывается со ВСЕМИ операциями своей группы. Головной датчик
     * дополнительно связывается с операциями своей группы — они и есть
     * его комплектование, — а номер выпускается тем же заказом.
     */
    private void attachSerial(
            ProductionOrder order,
            ZnpImportRow node,
            ProductSerial systemSerial,
            ProductSerial sensorSerial,
            ProductSerial targetSerial,
            List<Operation> operations,
            AppUser author,
            boolean mainSensor
    ) {

        ZnpImportProductMatcher.ProductMatch match = matchOf(node);

        ProductType type = match == null ? null : match.productType();

        if (type == ProductType.SYSTEM) {
            if (systemSerial != null) {
                issueSerial(systemSerial, order);
                /*
                 * Заказ системы закрывает группу «Система» своей
                 * операцией — «Комплектование прибора для системы»
                 * (вид KITTING_DEVICE). Связь «серийник + операция →
                 * заказ» создаётся с серийником системы: склад видит
                 * работу по ней и подписывает строку графика номером
                 * ЗНП системы.
                 */
                attachOperations(order, systemSerial, operations, author);
            }
            return;
        }

        if (type == ProductType.SENSOR && sensorSerial != null) {
            issueSerial(sensorSerial, order);
            attachOperations(order, targetSerial, operations, author);
            return;
        }

        /*
         * Основной датчик: ЗНП этой группы включает головной датчик,
         * поэтому его серийник выдаётся заказу этой группы, а не
         * привязывается как комплектующий. Операции группы при этом
         * остаются за ним: склад комплектует по ним сам датчик.
         */
        if (mainSensor && sensorSerial != null) {
            issueSerial(sensorSerial, order);
            attachOperations(order, targetSerial, operations, author);
            return;
        }

        attachOperations(order, targetSerial, operations, author);
    }

    /** Связи заказа с операциями группы — по одной строке на операцию. */
    private void attachOperations(
            ProductionOrder order,
            ProductSerial targetSerial,
            List<Operation> operations,
            AppUser author
    ) {

        if (targetSerial == null
                || targetSerial.getId() == null
                || operations == null
                || operations.isEmpty()) {
            return;
        }

        for (Operation operation : operations) {
            if (operation == null || operation.getId() == null) {
                continue;
            }

            serialKittingService.attach(
                    order,
                    List.of(targetSerial.getId()),
                    operation,
                    author
            );
        }
    }

    /**
     * Слот основной группы маршрута изделия; null, если отметки нет.
     */
    private Integer mainSensorGroupSlot(List<ZnpImportRow> tree) {

        ZnpImportProductMatcher.ProductMatch target = kittingTarget(tree);

        if (target == null || !target.matched()) {
            return null;
        }

        return kittingGroupMatcher.mainSensorGroupSlot(
                target.classifierId()
        );
    }

    /**
     * Слот группы «Система» для дерева строк.
     *
     * Отметка ищется у базового маршрута изделия, к которому
     * привязано дерево (датчик), а если её там нет — у
     * классификатора системы: маршрут «на систему» может быть
     * привязан к самому классу системы.
     *
     * @return слот группы «Система» или null, если отметки нет
     */
    private Integer systemGroupSlot(
            List<ZnpImportRow> tree,
            ProductSerial sensor
    ) {

        if (sensor == null || sensor.getProductClassifier() == null) {
            return null;
        }

        Integer slot = kittingGroupMatcher.mainSystemGroupSlot(
                sensor.getProductClassifier().getId()
        );

        if (slot != null) {
            return slot;
        }

        ZnpImportProductMatcher.ProductMatch target = kittingTarget(tree);

        if (target == null || !target.matched()) {
            return null;
        }

        Long systemClassId = systemClassifierId(tree, target);

        return systemClassId == null
                ? null
                : kittingGroupMatcher.mainSystemGroupSlot(systemClassId);
    }

    /**
     * Слот основной группы: отметка технолога, а без неё — первая
     * группа маршрута.
     *
     * Отметка необязательна, но математика «групп столько же, сколько
     * ЗНП» держится именно на ней: головной датчик занимает ровно одну
     * группу. Старые маршруты отметки не имеют, и без правила «первая
     * группа» их датчик не закрыл бы ни одной группы — заказ не
     * взялся бы в работу.
     */
    private static Integer effectiveMainSlot(
            List<ZnpKittingGroupMatcher.KittingGroup> groups,
            Integer markedSlot
    ) {

        if (markedSlot != null) {
            return markedSlot;
        }

        return groups.isEmpty() ? null : groups.get(0).slot();
    }

    /**
     * Слот основной группы при распределении заказов по группам.
     *
     * Основную группу из распределения исключают, потому что её номер
     * ЗНП — сам головной датчик, а не заказ-комплектующий. Но
     * исключать есть смысл только когда головной датчик в дереве
     * действительно есть: без него первую группу занимает обычный
     * заказ, и вырезанная она была бы зря — датчику не хватило бы
     * мест на те же заказы, что и без отметки технолога.
     */
    private Integer distributionMainSlot(
            List<ZnpImportRow> tree,
            List<ZnpKittingGroupMatcher.KittingGroup> groups
    ) {

        if (groups.isEmpty()) {
            return null;
        }

        for (ZnpImportRow node : tree) {

            ZnpImportProductMatcher.ProductMatch match = matchOf(node);

            if (match != null
                    && match.matched()
                    && match.productType() == ProductType.SENSOR) {
                return effectiveMainSlot(
                        groups, mainSensorGroupSlot(tree)
                );
            }
        }

        return null;
    }

    /** Строка дерева — головной датчик, занимающий основную группу. */
    private boolean isMainSensorRow(
            ZnpImportRow node,
            List<ZnpKittingGroupMatcher.KittingGroup> groups,
            Integer mainSlot
    ) {

        if (mainSlot == null) {
            return false;
        }

        ZnpImportProductMatcher.ProductMatch match = matchOf(node);

        if (match != null
                && match.matched()
                && match.productType() == ProductType.SENSOR) {
            return true;
        }

        return false;
    }

    /**
     * Серийник помечается выпущенным заказом на производство.
     *
     * Прежний хозяин не мешает, если он номер не держит (снят с работы
     * или отменён): иначе номер остался бы приписан к удалённому заказу,
     * а новый заказ его не показал бы — и следующая привязка взяла бы
     * этот же номер повторно.
     */
    private void issueSerial(
            ProductSerial serial,
            ProductionOrder order
    ) {
        if (holdsNumber(serial.getIssuedProductionOrder())) {
            return;
        }

        serial.setIssuedProductionOrder(order);

        productSerialRepository.save(serial);
    }

    /**
     * Страховочная пометка выбранного серийника заказом дерева.
     *
     * Нужна, когда строка нужного вида в дереве не распознана (или
     * отсутствует): без пометки номер остался бы в перечне свободных
     * пар, хотя фактически к нему уже привязан ЗНП. Заказ ищется по
     * распознанной строке того же вида, а если её нет — берётся
     * корневой заказ дерева.
     */
    private void markChosenSerial(
            ProductSerial serial,
            ProductType type,
            List<ZnpImportRow> tree,
            Map<Long, ProductionOrder> created
    ) {
        if (serial == null
                || holdsNumber(serial.getIssuedProductionOrder())) {
            return;
        }

        Map<Long, ZnpImportProductMatcher.ProductMatch> matches =
                matchesOf(tree);

        ProductionOrder target = null;

        for (ZnpImportRow node : tree) {

            ZnpImportProductMatcher.ProductMatch match =
                    matches.get(node.getId());

            if (match != null
                    && match.matched()
                    && match.productType() == type) {

                target = created.get(node.getId());
                break;
            }
        }

        if (target == null && !tree.isEmpty()) {
            target = created.get(tree.get(0).getId());
        }

        if (target == null) {
            target = created.values().stream().findFirst().orElse(null);
        }

        if (target != null) {
            issueSerial(serial, target);
        }
    }

    /**
     * Группы комплектования, назначенные позициям дерева.
     *
     * Единица распределения — группа, а не операция: номер ЗНП один на
     * группу, и операций в ней может быть несколько. Две позиции не
     * могут получить одну группу, иначе в один датчик дважды вошёл бы
     * один номер ЗНП.
     *
     * Без выбора диспетчера группа подбирается по совпадению названия
     * изделия ЗНП с полем «Изделие для ЗНП» группы, иначе берётся
     * первая свободная. С выбором — позиция получает группу названной
     * операции; операция обязана принадлежать свободной группе этого
     * датчика.
     *
     * Позиция без выбора добирается первой неиспользованной свободной
     * группой: диспетчер вправе разметить не всё дерево целиком.
     *
     * Возвращается картой «строка буфера → группа»: система в ней
     * отсутствует, потому что группу датчика она не берёт, и вызывающий
     * обязан привязать её без операции, а не первой попавшейся.
     */
    private Map<Long, ZnpKittingGroupMatcher.KittingGroup> resolveGroups(
            List<ZnpImportRow> tree,
            List<ZnpKittingGroupMatcher.KittingGroup> available,
            List<ZnpKittingGroupMatcher.KittingGroup> allGroups,
            Map<Long, Long> operationsByRow
    ) {

        List<ZnpImportRow> kitting = kittingRows(tree);

        Map<Long, ZnpKittingGroupMatcher.KittingGroup> assigned =
                new LinkedHashMap<>();

        Set<Integer> usedSlots = new HashSet<>();

        boolean manual = operationsByRow != null
                && !operationsByRow.isEmpty();

        for (ZnpImportRow node : kitting) {

            ZnpKittingGroupMatcher.KittingGroup group = null;

            if (manual) {

                Long chosen = operationsByRow.get(node.getId());

                if (chosen != null) {

                    group = kittingGroupMatcher.groupOf(chosen, allGroups);

                    if (group == null || !available.contains(group)) {
                        throw new IllegalStateException(
                                "Комплектовочная операция для заказа «"
                                        + node.getOrderNumber()
                                        + "» не входит в свободные группы этого "
                                        + "датчика — выберите другую."
                        );
                    }
                }
            }

            if (group == null) {

                group = kittingGroupMatcher.match(
                        node.getProductLabel(), available
                );

                if (group != null && usedSlots.contains(group.slot())) {
                    group = null;
                }
            }

            if (group == null) {
                for (ZnpKittingGroupMatcher.KittingGroup candidate
                        : available) {
                    if (!usedSlots.contains(candidate.slot())) {
                        group = candidate;
                        break;
                    }
                }
            }

            if (group == null) {
                throw new IllegalStateException(
                        "Свободных групп комплектования датчика не хватает "
                                + "на заказ «" + node.getOrderNumber()
                                + "»: выберите группы для всех позиций дерева."
                );
            }

            if (!usedSlots.add(group.slot())) {
                throw new IllegalStateException(
                        "Группа «" + groupTitle(group)
                                + "» назначена нескольким заказам: одна группа "
                                + "датчика принимает один номер ЗНП."
                );
            }

            assigned.put(node.getId(), group);
        }

        return assigned;
    }

    /** Подпись группы: название изделия, имя группы или её слот. */
    private static String groupTitle(
            ZnpKittingGroupMatcher.KittingGroup group
    ) {

        String title = group.matchTitle();

        return title == null || title.isBlank()
                ? "№" + group.slot()
                : title;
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
     * Сводит всё, что лежит ниже узла-якоря (датчика), в одну ветку.
     *
     * Выгрузка 1С печатает дерево так, как его разбил технолог: под
     * датчиком могут оказаться несколько параллельных ветвей и
     * несколько ярусов. Маршрут датчика так не устроен — его
     * комплектовочные операции идут последовательно, и каждый
     * комплектующий занимает одну операцию. Поэтому потомки якоря
     * переподчиняются цепочкой в порядке обхода файла: первый
     * становится ребёнком якоря, второй — ребёнком первого и так
     * далее. Уровни, которые были ниже, сохраняются только как
     * порядок следования.
     *
     * Связи переписываются в памяти до создания заказов: строки
     * буфера при этом не меняются, а в базе заказы получают уже
     * линейную иерархию.
     *
     * @param tree   дерево строк, как его собрал {@link #collectTree}
     * @param anchorId идентификатор узла-якоря (датчика)
     * @param rootId идентификатор строки, с которой идёт привязка
     * @return узлы в порядке «родитель раньше детей» по новым связям
     */
    private List<ZnpImportRow> chainBelow(
            List<ZnpImportRow> tree,
            Long anchorId,
            Long rootId
    ) {

        if (tree == null || tree.size() < 2) {
            return tree == null ? List.of() : tree;
        }

        Map<Long, ZnpImportRow> byId = new HashMap<>();
        Map<Long, List<ZnpImportRow>> childrenByParent = new HashMap<>();

        for (ZnpImportRow node : tree) {
            byId.put(node.getId(), node);

            if (node.getParentRow() != null) {
                childrenByParent
                        .computeIfAbsent(
                                node.getParentRow().getId(),
                                key -> new ArrayList<>()
                        )
                        .add(node);
            }
        }

        ZnpImportRow anchor = anchorId == null ? null : byId.get(anchorId);

        if (anchor != null) {
            ZnpImportRow previous = anchor;

            for (ZnpImportRow node : depthFirstFrom(
                    anchor.getId(), byId, childrenByParent
            )) {
                if (node == anchor) {
                    continue;
                }

                node.setParentRow(previous);
                previous = node;
            }
        }

        List<ZnpImportRow> ordered = depthFirstFrom(
                rootId, byId, childrenByParent
        );

        /*
         * Узлы, не достигнутые от строки привязки (замкнутый цикл
         * ссылок или чужая ветвь), дописываются в конце: список не
         * имеет права потерять заказ.
         */
        Set<Long> reached = new HashSet<>();

        for (ZnpImportRow node : ordered) {
            reached.add(node.getId());
        }

        for (ZnpImportRow node : tree) {
            if (reached.add(node.getId())) {
                ordered.add(node);
            }
        }

        return ordered;
    }

    /**
     * Обход в глубину от узла: родитель идёт раньше своих детей.
     *
     * Порядок детей сохраняется тем, что в стек они кладутся в
     * обратном порядке.
     */
    private List<ZnpImportRow> depthFirstFrom(
            Long startId,
            Map<Long, ZnpImportRow> byId,
            Map<Long, List<ZnpImportRow>> childrenByParent
    ) {

        List<ZnpImportRow> ordered = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        Deque<ZnpImportRow> stack = new ArrayDeque<>();

        ZnpImportRow start = startId == null ? null : byId.get(startId);

        if (start != null) {
            stack.push(start);
        }

        while (!stack.isEmpty()) {
            ZnpImportRow node = stack.pop();

            if (!seen.add(node.getId())) {
                continue;
            }

            ordered.add(node);

            List<ZnpImportRow> children = childrenByParent.getOrDefault(
                    node.getId(), List.of()
            );

            for (int i = children.size() - 1; i >= 0; i--) {
                stack.push(children.get(i));
            }
        }

        return ordered;
    }

    /**
     * Свободные группы комплектования датчика.
     *
     * Группа считается занятой, если хотя бы одна её операция уже
     * связана с действующим заказом: заказ закрывает группу целиком,
     * поэтому частично закрытая группа — это уже закрытая группа.
     *
     * Порядок — за маршрутом, чтобы распределение было предсказуемым
     * при повторной загрузке того же файла.
     */
    private List<ZnpKittingGroupMatcher.KittingGroup> freeKittingGroups(
            List<ZnpKittingGroupMatcher.KittingGroup> groups,
            Long serialId
    ) {

        if (groups.isEmpty() || serialId == null) {
            return List.of();
        }

        Set<Long> covered =
                serialLinkRepository.findCoveredOperationIdsBySerialId(
                        serialId
                );

        List<ZnpKittingGroupMatcher.KittingGroup> free = new ArrayList<>();

        for (ZnpKittingGroupMatcher.KittingGroup group : groups) {

            boolean closed = group.operationIds()
                    .stream()
                    .anyMatch(covered::contains);

            if (!closed) {
                free.add(group);
            }
        }

        return free;
    }

    /**
     * Операции всех групп маршрута, свободные у датчика.
     *
     * Нужны как справочник объектов операций: распределение работает
     * слотами, а заказ связывается с операциями группы по их
     * идентификаторам. Берутся операции, которые могут стоять в
     * слотах групп, — включая «Комплектование прибора для системы»
     * (вид KITTING_DEVICE) группы «Система»: без него заказ системы
     * остался бы без операции.
     */
    private List<Operation> kittingOperations(
            List<ZnpKittingGroupMatcher.KittingGroup> groups,
            ProductSerial targetSerial
    ) {

        if (groups.isEmpty()
                || targetSerial == null
                || targetSerial.getId() == null
                || targetSerial.getProductClassifier() == null) {
            return List.of();
        }

        List<Operation> route = kittingGroupMatcher.groupRouteOperations(
                targetSerial.getProductClassifier().getId()
        );

        if (route.isEmpty()) {
            return List.of();
        }

        Set<Long> covered =
                serialLinkRepository.findCoveredOperationIdsBySerialId(
                        targetSerial.getId()
                );

        Set<Long> groupOperationIds = new LinkedHashSet<>();

        for (ZnpKittingGroupMatcher.KittingGroup group : groups) {
            groupOperationIds.addAll(group.operationIds());
        }

        List<Operation> free = new ArrayList<>();

        for (Operation operation : route) {
            if (operation.getId() != null
                    && groupOperationIds.contains(operation.getId())
                    && !covered.contains(operation.getId())) {
                free.add(operation);
            }
        }

        return free;
    }

    /** Свободные группы без группы головного датчика. */
    private static List<ZnpKittingGroupMatcher.KittingGroup> withoutMainGroup(
            List<ZnpKittingGroupMatcher.KittingGroup> groups,
            Integer mainSlot
    ) {

        return withoutGroup(groups, mainSlot);
    }

    /**
     * Свободные группы без группы указанного слота; null — без
     * исключений.
     *
     * Нужна, чтобы группа «Основной датчик» и группа «Система» не
     * достались комплектующим: их занимают строки датчика и системы.
     */
    private static List<ZnpKittingGroupMatcher.KittingGroup> withoutGroup(
            List<ZnpKittingGroupMatcher.KittingGroup> groups,
            Integer slot
    ) {

        if (slot == null) {
            return groups;
        }

        List<ZnpKittingGroupMatcher.KittingGroup> result =
                new ArrayList<>();

        for (ZnpKittingGroupMatcher.KittingGroup group : groups) {
            if (group.slot() != slot) {
                result.add(group);
            }
        }

        return result;
    }

    /** Операции группы из свободного справочника маршрута. */
    private static List<Operation> groupOperations(
            ZnpKittingGroupMatcher.KittingGroup group,
            List<Operation> free
    ) {

        if (group == null || group.operationIds().isEmpty()) {
            return List.of();
        }

        List<Operation> operations = new ArrayList<>();

        for (Operation operation : free) {
            if (operation.getId() != null
                    && group.operationIds().contains(operation.getId())) {
                operations.add(operation);
            }
        }

        return operations;
    }

    /**
     * Группа строки дерева.
     *
     * Комплектующая строка получает назначенную группу; строка
     * головного датчика — основную группу: её операциями комплектуют
     * сам датчик; строка системы — группу «Система» с операцией
     * «Комплектование прибора для системы» (вид KITTING_DEVICE).
     * Обе группы — одни на маршрут и занимаются своими строками, а не
     * распределяются между комплектующими.
     */
    private ZnpKittingGroupMatcher.KittingGroup groupOfRow(
            ZnpImportRow node,
            Map<Long, ZnpKittingGroupMatcher.KittingGroup> assigned,
            List<ZnpKittingGroupMatcher.KittingGroup> groups,
            Integer mainSlot,
            Integer systemSlot
    ) {

        ZnpKittingGroupMatcher.KittingGroup group =
                assigned.get(node.getId());

        if (group != null) {
            return group;
        }

        ZnpImportProductMatcher.ProductMatch match = matchOf(node);

        if (match == null || !match.matched()) {
            return null;
        }

        if (match.productType() == ProductType.SYSTEM) {
            return slotGroup(groups, systemSlot);
        }

        if (match.productType() == ProductType.SENSOR) {
            return slotGroup(groups, mainSlot);
        }

        return null;
    }

    /** Группа маршрута с указанным слотом; null, если слота нет. */
    private static ZnpKittingGroupMatcher.KittingGroup slotGroup(
            List<ZnpKittingGroupMatcher.KittingGroup> groups,
            Integer slot
    ) {

        if (slot == null) {
            return null;
        }

        for (ZnpKittingGroupMatcher.KittingGroup candidate : groups) {
            if (candidate.slot() == slot) {
                return candidate;
            }
        }

        return null;
    }

    /**
     * Группы комплектования маршрута изделия, к которому привязано
     * дерево.
     *
     * Группы читаются у датчика, а если датчика в дереве нет — у
     * головного изделия: именно его маршрут и его операции
     * комплектования будут заняты привязкой.
     *
     * Если у датчика нет групп — пробуем загрузить группы у
     * классификатора системы: ТП может быть привязан к системе,
     * а не к датчику directly.
     */
    private List<ZnpKittingGroupMatcher.KittingGroup> kittingGroups(
            List<ZnpImportRow> tree
    ) {

        ZnpImportProductMatcher.ProductMatch target = kittingTarget(tree);

        if (target == null || !target.matched()) {
            return List.of();
        }

        /*
         * Сначала пробуем загрузить группы у целевого изделия (датчика).
         */
        List<ZnpKittingGroupMatcher.KittingGroup> groups =
                kittingGroupMatcher.groupsOf(target.classifierId());

        /*
         * Если у датчика нет групп — пробуем загрузить группы у
         * классификатора системы. Это нужно, когда ТП привязан к
         * системе, а не к датчику directly.
         */
        if (groups.isEmpty()) {
            Long systemClassId = systemClassifierId(tree, target);

            if (systemClassId != null) {
                groups = kittingGroupMatcher.groupsOf(systemClassId);
            }
        }

        return groups;
    }

    /**
     * Подписи операций группы, соответствующей изделию строки.
     *
     * Нужны разбору дерева: диспетчер видит, какие операции
     * комплектования маршрута закрывает заказ этой позиции. Группа
     * может содержать несколько операций — заказ закрывает их все.
     */
    private List<String> znpOperationLabels(
            ZnpImportRow row,
            List<ZnpKittingGroupMatcher.KittingGroup> groups
    ) {

        ZnpKittingGroupMatcher.KittingGroup group =
                kittingGroupMatcher.match(
                        row.getProductLabel(), groups
                );

        if (group == null || group.operationLabels().isEmpty()) {
            return List.of();
        }

        return group.operationLabels();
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
            CustomerOrder customerOrder,
            Operation operation,
            AppUser author
    ) {
        String number = znpOrderNumber(node.getOrderNumber());     

        if (productionOrderRepository.existsByNumber(number)) {    
            Optional<ProductionOrder> existing =
                    productionOrderRepository.findByNumber(number);

            if (existing.isPresent()) {
                ProductionOrder found = existing.get();

                /*
                 * Снятый с работы заказ возвращается в работу: удаление
                 * мягкое (active = false), а строка выгрузки после него
                 * снова лежит в буфере необработанной. Заводить второй
                 * заказ с тем же номером нельзя — номер уникален по
                 * смыслу, поэтому тот же заказ оживает с новой
                 * привязкой.
                 */
                if (!found.isActive()) {
                    found.setActive(true);
                    found.setStatus(ProductionOrderStatus.NEW);
                    found.setParentProductionOrder(parent);
                    found.setCustomerOrder(customerOrder);
                    found.setProductionOperation(operation);
                    found.setDueDate(parent != null
                            ? parent.getDueDate()
                            : customerOrder.getDueDate());
                    found.setNote("Занесён из выгрузки 1С, партия "
                            + node.getBatchKey());

                    return productionOrderRepository.save(found);
                }

                return found;
            }
        }

        ProductionOrder order = new ProductionOrder();

        order.setNumber(number);
        order.setParentProductionOrder(parent);
        order.setZnpKind(ZnpKind.KITTING);
        order.setCustomerOrder(customerOrder);
        order.setProductionOperation(operation);
        order.setOrderDate(LocalDate.now());
        order.setDueDate(parent != null
                ? parent.getDueDate()
                : customerOrder.getDueDate());
        order.setStatus(ProductionOrderStatus.NEW);
        order.setActive(true);
        order.setCreatedBy(author);
        order.setNote("Занесён из выгрузки 1С, партия "
                + node.getBatchKey());

        return productionOrderRepository.save(order);
    }

    /**
     * Номер заказа-комплектующего в учётном виде: «ЗНП-<год>-<номер>».
     *
     * 1С печатает голый номер ЗНП (например, 00000009193) — без
     * префикса и года, и в списке заказов он не отличался бы от
     * серийного номера изделия. Год берётся текущий, как у номеров,
     * которые генерирует система (см. ProductionOrderService#nextNumber).
     * Номер, уже приведённый к учётному виду, остаётся как есть.
     */
    private static String znpOrderNumber(String sourceNumber) {

        String trimmed = sourceNumber == null
                ? ""
                : sourceNumber.trim();

        if (trimmed.isEmpty()) {
            return trimmed;
        }

        if (trimmed.toUpperCase().startsWith("ЗНП-")) {
            return trimmed;
        }

        return "ЗНП-" + LocalDate.now().getYear() + "-" + trimmed;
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

    private CustomerOrder requireCustomerOrder(Long customerOrderId) {

        if (customerOrderId == null) {
            throw new IllegalArgumentException(
                    "Выберите заказ покупателя"
            );
        }

        CustomerOrder order = customerOrderRepository
                .findById(customerOrderId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Заказ покупателя не найден"
                ));

        if (!order.isActive()) {
            throw new IllegalStateException(
                    "Заказ покупателя «" + order.getNumber()
                            + "» снят — привязка к нему не выполняется"
            );
        }

        return order;
    }

    /**
     * Серийный номер заказа покупателя, свободный для привязки.
     *
     * Номер обязан принадлежать позиции выбранного заказа: чужой номер
     * приписал бы заказ не тому изделию. Занятый номер (уже выпущенный
     * или вошедший в ЗНП) второй раз не привязывается: одна операция
     * датчика впускает один заказ.
     *
     * @return null, если номер не выбран: система или датчик могут
     *         отсутствовать в дереве
     */
    private ProductSerial requireFreeSerial(
            CustomerOrder customerOrder,
            Long serialId
    ) {
        if (serialId == null) {
            return null;
        }

        ProductSerial serial = productSerialRepository.findById(serialId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Серийный номер не найден"
                ));

        if (serial.getCustomerOrderItem() == null
                || serial.getCustomerOrderItem().getCustomerOrder() == null
                || !customerOrder.getId().equals(
                        serial.getCustomerOrderItem()
                                .getCustomerOrder().getId())) {
            throw new IllegalArgumentException(
                    "Номер «" + serial.getFullNumber()
                            + "» не относится к заказу покупателя «"
                            + customerOrder.getNumber() + "»"
            );
        }

        /*
         * Занятым номер считает только действующий заказ: снятый с
         * работы или отменённый заказ номер не держит — тот же признак
         * отбора свободных пар. Иначе пара попала бы в перечень, но
         * отказала бы при выборе, а диспетчер не понял бы, чем номер
         * занят.
         */
        ProductionOrder holder = serial.getIssuedProductionOrder();

        if (holdsNumber(holder)) {
            throw new IllegalStateException(
                    "Номер «" + serial.getFullNumber()
                            + "» уже привязан к заказу на производство «"
                            + holder.getNumber() + "»"
            );
        }

        if (serialLinkRepository.countHoldingBySerial_Id(
                serial.getId()) > 0) {
            throw new IllegalStateException(
                    "Номер «" + serial.getFullNumber()
                            + "» уже вошёл в заказ на производство"
            );
        }

        return serial;
    }

    /**
     * Держит ли заказ номер: снятый с работы и отменённый заказы номер
     * не держат — работа по ним не продолжается, а вернуть номер в
     * резерв обязано именно удаление привязки.
     */
    private static boolean holdsNumber(ProductionOrder order) {
        return order != null
                && order.isActive()
                && order.getStatus() != ProductionOrderStatus.CANCELLED;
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
