package ru.company.production.service;

import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import ru.company.production.dto.CellReceivingForm;
import ru.company.production.dto.OneCOrderRow;
import ru.company.production.dto.OrderImportManualForm;
import ru.company.production.entity.AppUser;
import ru.company.production.entity.CellReceivingBatch;
import ru.company.production.entity.InputControlComponent;
import ru.company.production.entity.OrderImportDestination;
import ru.company.production.entity.OrderImportRow;
import ru.company.production.entity.OrderImportStatus;
import ru.company.production.entity.ProductClassifier;
import ru.company.production.entity.WarehouseSupplier;
import ru.company.production.repository.OrderImportRowRepository;
import ru.company.production.repository.WarehouseSupplierRepository;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Импорт приходных ордеров из выгрузки 1С «Поступление товаров и услуг».
 *
 * Выгрузка не превращается в документы сразу: позиции попадают в буфер
 * {@code order_import_rows}, где каждой назначено направление, и только
 * проведение строки диспетчером создаёт документ. Причина одна: черновик
 * прихода резервирует за складом диапазон серийных номеров, и снять его
 * задним числом нельзя, не оставив следа в реестре.
 *
 * Направление ({@link OrderImportDestination}) считается при импорте по
 * сверке с справочником классификаторов:
 *
 *   CELL — позиция названа действующей ячейкой или подсборкой. При
 *          проведении склад получает черновик оприходования
 *          ({@link CellReceivingBatch} без {@code confirmedAt}): номера
 *          зарезервированы, а в реестр ещё не внесены, и кладовщик
 *          доводит партию обычным путём — QR, сканирование,
 *          подтверждение. Номер изменения из выгрузки уходит в черновик,
 *          потому что именно по нему склад различает партии одного
 *          изделия.
 *   COMPONENT — всё остальное: у позиции нет кода изделия, и
 *          оприходовать её по номерам нельзя. При проведении создаётся
 *          заявка во «Входной контроль комплектующих» БВК, и она
 *          остаётся неотработанной, пока контролёр не проведёт её сам.
 *
 * Слово «подсборка» в наименовании сохраняется отдельным признаком
 * ({@code subassembly}): подсборка — та же позиция прихода, но ещё не
 * принятая складом как готовая ячейка, и перепутать их на экране нельзя.
 *
 * Идемпотентность: повторная загрузка той же выгрузки не удваивает
 * очередь — позиция сверяется по номенклатуре, номеру документа и дате
 * со всеми строками буфера, включая уже проведённые. Повтор отсекается
 * на загрузке, потому что задвоенный черновик прихода, уже
 * зарезервировавший серийные номера, задним числом не снимается.
 */
@Service
@RequiredArgsConstructor
public class OrderImportService {

    /*
     * Количество одной партией прихода не может превышать предел
     * склада: то же ограничение, что у формы ручного прихода
     * (CellReceivingForm), иначе импорт заводил бы партии, которые
     * склад не сможет оприходовать.
     */
    private static final int MAX_BATCH_QUANTITY = 500;

    private final OrderImportRowRepository rowRepository;
    private final WarehouseSupplierRepository supplierRepository;
    private final CellReceivingService receivingService;
    private final InputControlComponentService componentService;
    private final OneCOrderImportParser parser;
    private final OrderProductMatcher matcher;

    /**
     * Разбирает файл и кладёт позиции в буфер.
     *
     * Отказывается только когда файл не читается или в нём нет ни
     * одной позиции: частичный разбор ценнее отказа, а непонятные
     * строки диспетчер увидит в очереди и направит сам.
     *
     * Блок без товарной накладной (приход из переработки) годен в
     * очередь только как ячейка или подсборка и только когда в блоке
     * напечатана строка контрагента: склад принимает такую позицию по
     * самому факту прихода, а комплектующую без сопроводительного
     * документа на входной контроль не оформляют — Заявку БВК нечем
     * сверять с бумагой. Отброшенное называется в итоге загрузки
     * раздельно по назначению блоков, чтобы диспетчер видел и сколько
     * ячеек занесено, и сколько позиций файл не принёс.
     *
     * Повторы отсекаются здесь, а не в очереди: вторая загрузка той же
     * выгрузки удвоила бы черновики прихода и заявки БВК, а снять
     * задвоенный черновик, уже зарезервировавший номера, нельзя.
     */
    @Transactional
    public ImportSummary importFile(MultipartFile file, AppUser author) {

        OneCOrderImportParser.ParsedOrderImport parsed =
                parser.parse(openStream(file));

        return store(
                parsed,
                batchKey(file.getOriginalFilename()),
                "Лист «" + parsed.sheetName() + "»",
                file.getOriginalFilename()
        );
    }

    /**
     * Разбирает данные, вставленные из буфера обмена, и кладёт позиции в
     * очередь.
     *
     * Путь тот же, что у файла: та же сверка со справочником ячеек, те
     * же отсечки повторов и то же деление на приход склада и заявку БВК.
     * Разбор отличается способом получить строки, а не смыслом, — два
     * похожих разбора разъезжаются при первой же правке.
     *
     * @param text        содержимое вставки (строки, колонки через табуляцию)
     * @param reportTitle название отчёта так, как оно сохранено в 1С;
     *                    подписывает партию в очереди
     */
    @Transactional
    public ImportSummary importText(String text, String reportTitle) {

        OneCOrderImportParser.ParsedOrderImport parsed =
                parser.parseText(text);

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
     * Занесение разобранных позиций в очередь (см. {@link #importFile}
     * о правилах отсечения).
     */
    private ImportSummary store(
            OneCOrderImportParser.ParsedOrderImport parsed,
            String batchKey,
            String sourceLabel,
            String sourceFile
    ) {

        Set<String> known = importedKeys();

        int saved = 0;
        int repeated = 0;
        int cells = 0;
        int components = 0;
        int noDocCells = 0;
        int questionable = 0;
        int noDocNoSupplier = 0;

        for (OneCOrderRow row : parsed.rows()) {

            String key = key(row.productName(), row.docNumber(),
                    row.docDate());

            if (known.contains(key)) {
                repeated++;
                continue;
            }

            known.add(key);

            OrderImportRow entity = toEntity(batchKey, sourceFile, row);

            boolean cell =
                    entity.getDestination() == OrderImportDestination.CELL;

            /*
             * Приход без накладной: склад принимает ячейку и по факту
             * прихода, если в блоке назван контрагент, — без него
             * приход не на кого оформлять даже на складе. Комплектующую
             * без сопроводительного документа в общую очередь не
             * кладут: заявку БВК по ней нечем сверять с бумагой, и
             * решение о такой позиции принимает диспетчер — для неё
             * отдельный блок «под вопросом».
             */
            if (row.noDocument()) {

                if (trimToNull(row.supplier()) == null) {
                    noDocNoSupplier++;
                    continue;
                }

                if (cell) {
                    noDocCells++;
                } else {
                    entity.setStatus(OrderImportStatus.QUESTIONABLE);
                    questionable++;
                }
            }

            if (cell) {
                cells++;
            } else if (entity.getStatus() == OrderImportStatus.PENDING) {
                components++;
            }

            rowRepository.save(entity);
            saved++;
        }

        return new ImportSummary(
                sourceLabel, saved, repeated, cells, components,
                noDocCells, questionable, noDocNoSupplier
        );
    }

    /** Очередь необработанных позиций. */
    @Transactional(readOnly = true)
    public List<OrderImportRow> pendingQueue() {
        return rowRepository.findPendingQueue();
    }

    /**
     * Пропущенные позиции: их видно и возвращают в очередь кнопкой.
     *
     * Держать их в общей очереди нельзя — диспетчер уже решил их не
     * оформлять, а кнопка «Провести загрузку целиком» проглотила бы
     * решение обратно.
     */
    @Transactional(readOnly = true)
    public List<OrderImportRow> skippedQueue() {
        return rowRepository.findSkippedQueue();
    }

    /**
     * Позиции под вопросом: приход без товарной накладной, который
     * справочник не назвал ячейкой.
     *
     * Они занесены в буфер, но в общей очереди их нет: оформлять их
     * или нет — решение диспетчера, и принимается оно сразу по всем
     * таким строкам (см. {@link #processQuestionable}).
     */
    @Transactional(readOnly = true)
    public List<OrderImportRow> questionableQueue() {
        return rowRepository.findQuestionableQueue();
    }

    /**
     * Загрузки, в которых ещё есть непроведённые позиции.
     *
     * Нужны кнопке «Провести загрузку целиком»: она проводится по
     * одной партии, а не по всей очереди, иначе свежая выгрузка
     * захватила бы чужую недоделанную. Порядок — как в очереди:
     * последняя загрузка первой.
     */
    @Transactional(readOnly = true)
    public List<BatchOption> pendingBatches() {

        Map<String, List<OrderImportRow>> grouped = new LinkedHashMap<>();

        for (OrderImportRow row : rowRepository.findPendingQueue()) {
            grouped.computeIfAbsent(row.getBatchKey(), key ->
                    new ArrayList<>()).add(row);
        }

        List<BatchOption> options = new ArrayList<>();

        grouped.forEach((key, rows) -> options.add(new BatchOption(
                key,
                rows.get(0).getSourceFile(),
                rows.size(),
                rows.stream()
                        .filter(row ->
                                row.getDestination() == OrderImportDestination.CELL)
                        .count()
        )));

        return options;
    }

    /** Ячейки справочника — для выбора изделия в строке очереди. */
    @Transactional(readOnly = true)
    public List<ProductClassifier> cellOptions() {
        return receivingService.findCellClassifiers();
    }

    /** Необработанных позиций — цифра у пункта меню. */
    @Transactional(readOnly = true)
    public long pendingCount() {
        return rowRepository.countPending();
    }

    /**
     * Назначает строке изделие из справочника.
     *
     * Выбор изделия меняет и направление: строка становится черновиком
     * прихода. Разворот возможен только до проведения — после неё под
     * строкой уже стоит документ.
     */
    @Transactional
    public void assignClassifier(Long rowId, Long classifierId) {

        OrderImportRow row = requirePending(rowId);

        ProductClassifier classifier = classifierId == null
                ? null
                : receivingService.findCellClassifiers().stream()
                        .filter(item -> item.getId().equals(classifierId))
                        .findFirst()
                        .orElseThrow(() -> new IllegalArgumentException(
                                "Ячейка не найдена в справочнике"
                        ));

        if (classifier == null) {
            /*
             * Снятие изделия возвращает строку в комплектующие: без
             * кода ячейки черновик прихода создать нечем, и держать
             * строку направленной на склад значило бы оставить её
             * непроводимой.
             */
            row.setClassifier(null);
            row.setDestination(OrderImportDestination.COMPONENT);
            rowRepository.save(row);

            return;
        }

        row.setClassifier(classifier);
        row.setDestination(OrderImportDestination.CELL);
        rowRepository.save(row);
    }

    /**
     * Проводит строку: создаёт черновик прихода склада либо заявку
     * входного контроля БВК.
     *
     * Проведение идемпотентно по результату: повторный вызов по уже
     * проведённой строке отказывает, а не заводит второй документ —
     * второй черновик удвоил бы диапазон номеров того же изделия.
     */
    @Transactional
    public OrderImportRow process(Long rowId, AppUser author) {

        OrderImportRow row = rowRepository
                .findDetailedById(rowId)
                .orElseThrow(() -> new EntityNotFoundException(
                        "Строка импорта не найдена"
                ));

        if (row.getStatus() == OrderImportStatus.PROCESSED) {
            throw new IllegalStateException(
                    "Позиция «" + row.getProductName()
                            + "» уже проведена"
            );
        }

        if (row.getStatus() == OrderImportStatus.SKIPPED) {
            throw new IllegalStateException(
                    "Пропущенную позицию нельзя провести — верните её в очередь"
            );
        }

        if (row.getDestination() == OrderImportDestination.CELL) {
            row.setReceivingBatch(createBatch(row, author));
        } else {
            row.setJournal(createRequest(row, author));
        }

        row.setStatus(OrderImportStatus.PROCESSED);
        row.setProcessedAt(LocalDateTime.now());

        return rowRepository.save(row);
    }

    /**
     * Проводит очередь выбранной загрузки целиком.
     *
     * Отказ по одной строке не откатывает остальные: строка импорта —
     * самостоятельная позиция, и из-за одного непроведённого черновика
     * диспетчер не обязан перепроверять весь файл. Невдавшиеся строки
     * собираются в перечень, и их видно в очереди.
     */
    @Transactional
    public ProcessSummary processBatch(String batchKey, AppUser author) {

        List<OrderImportRow> rows =
                rowRepository.findByBatchKeyOrderByLineNoAsc(batchKey);

        if (rows.isEmpty()) {
            throw new IllegalStateException(
                    "Загрузка не найдена: строки уже проведены или удалены"
            );
        }

        int processed = 0;
        List<String> failures = new ArrayList<>();

        for (OrderImportRow row : rows) {

            if (row.getStatus() != OrderImportStatus.PENDING) {
                continue;
            }

            try {
                process(row.getId(), author);
                processed++;
            } catch (
                    IllegalArgumentException
                    | IllegalStateException
                    | EntityNotFoundException exception
            ) {
                failures.add("строка " + row.getLineNo()
                        + ": " + exception.getMessage());
            }
        }

        return new ProcessSummary(processed, failures);
    }

    /**
     * Провести все позиции под вопросом.
     *
     * Кнопка одна на весь блок, а не по строке: приход из переработки
     * без накладной — это не ошибка разбора, а партия однотипных
     * позиций, и диспетчер решает про них сразу всё. Отказ по одной
     * строке остальные не откатывает: позиции под вопросом заводят
     * документы разного назначения, и сбой у одной (например, нет
     * поставщика в справочнике) не должен останавливать прочие.
     */
    @Transactional
    public ProcessSummary processQuestionable(AppUser author) {

        List<OrderImportRow> rows = rowRepository.findQuestionableQueue();

        if (rows.isEmpty()) {
            throw new IllegalStateException(
                    "Позиций под вопросом нет: блок пуст"
            );
        }

        int processed = 0;
        List<String> failures = new ArrayList<>();

        for (OrderImportRow row : rows) {

            try {
                process(row.getId(), author);
                processed++;
            } catch (
                    IllegalArgumentException
                    | IllegalStateException
                    | EntityNotFoundException exception
            ) {
                failures.add("Строка " + row.getLineNo()
                        + ": " + exception.getMessage());
            }
        }

        return new ProcessSummary(processed, failures);
    }

    /**
     * Убирает строку из очереди, не создавая документа.
     */
    @Transactional
    public void skip(Long rowId, String note) {

        OrderImportRow row = requireOpen(rowId);

        row.setStatus(OrderImportStatus.SKIPPED);
        row.setNote(trimToNull(note));
        row.setProcessedAt(LocalDateTime.now());
        rowRepository.save(row);
    }

    /**
     * Возвращает пропущенную строку в очередь.
     *
     * Проведённую строку не возвращают: под ней создан документ, и
     * возврат оставил бы сиротскую партию или заявку.
     */
    @Transactional
    public void reopen(Long rowId) {

        OrderImportRow row = rowRepository
                .findDetailedById(rowId)
                .orElseThrow(() -> new EntityNotFoundException(
                        "Строка импорта не найдена"
                ));

        if (row.getStatus() == OrderImportStatus.PROCESSED) {
            throw new IllegalStateException(
                    "Проведённую позицию нельзя вернуть: под ней уже документ"
            );
        }

        row.setStatus(OrderImportStatus.PENDING);
        row.setNote(null);
        row.setProcessedAt(null);
        rowRepository.save(row);
    }

    /**
     * Очистка буфера: убрать из очереди всё, что ещё не проведено.
     *
     * Нужна, когда выгрузка оказалась не той (не тот лист, не тот
     * период) и очередь проще занести заново, чем разбирать её по
     * строчно. Проведённые строки остаются: под ними создан черновик
     * прихода или заявка БВК.
     */
    @Transactional
    public int clearBuffer() {
        return rowRepository.deleteUnprocessed();
    }

    /**
     * Ручная позиция в буфере — когда выгрузки нет, а приход есть.
     *
     * Телефонный звонок поставщика, бумага без 1С-документа,
     * исправление строки, которую парсер не узнал: все эти случаи
     * диспетчер оформляет этой формой, а не правкой таблицы. Строка
     * проходит тот же путь, что и позиция из файла: сверяется со
     * справочником ячеек, получает направление и проверяется на
     * повтор по тем же полям — наименование, номер и дата документа.
     *
     * Пустой номер накладной не отказ: такая позиция идёт в блок «под
     * вопросом» и ждёт решения диспетчера — так же, как блок выгрузки
     * без накладной.
     */
    @Transactional
    public OrderImportRow addManualRow(OrderImportManualForm entry) {

        String productName = trimToNull(entry.getProductName());

        if (productName == null) {
            throw new IllegalArgumentException(
                    "Наименование позиции обязательно: по нему строка "
                            + "сверяется со справочником"
            );
        }

        String supplier = trimToNull(entry.getSupplier());

        if (supplier == null) {
            throw new IllegalArgumentException(
                    "Поставщик обязателен: приход оформляют на конкретную "
                            + "фирму, и без неё строку не провести"
            );
        }

        BigDecimal quantity = decimal(entry.getQuantity());

        if (quantity == null) {
            throw new IllegalArgumentException(
                    "Укажите количество — больше нуля"
            );
        }

        String docNumber = trimToNull(entry.getDocNumber());
        LocalDate docDate = date(entry.getDocDate());

        String key = key(productName, docNumber, docDate);

        if (importedKeys().contains(key)) {
            throw new IllegalArgumentException(
                    "Такая позиция уже в буфере: «" + productName
                            + "» того же документа. Повтор не заносим — "
                            + "задвоенный черновик не снимается"
            );
        }

        /*
         * Позиция ведётся как разобранный блок: тот же toEntity, то же
         * сравнение со справочником. Строка листа нулевая — позиции не
         * из файла ссылаться не на что, и по этому нулю её отличают от
         * разобранной выгрузки.
         */
        OneCOrderRow parsed = new OneCOrderRow(
                0,
                trimToLength(entry.getDocumentTitle(), 500),
                productName,
                trimToLength(entry.getArticle(), 100),
                quantity,
                supplier,
                docNumber,
                docDate,
                trimToNull(entry.getChangeNumber()),
                docNumber == null
        );

        OrderImportRow entity = toEntity(
                "ручной ввод", "Ручной ввод", parsed
        );

        if (parsed.noDocument() && trimToNull(parsed.supplier()) != null
                && entity.getDestination()
                != OrderImportDestination.CELL) {
            entity.setStatus(OrderImportStatus.QUESTIONABLE);
        }

        return rowRepository.save(entity);
    }

    /**
     * Дата ручной строки: русский формат или ISO, что введут.
     */
    private static LocalDate date(String value) {

        String text = trimToNull(value);

        if (text == null) {
            return null;
        }

        java.util.regex.Matcher matcher = RU_DATE.matcher(text);

        if (matcher.matches()) {
            return LocalDate.of(
                    Integer.parseInt(matcher.group(3)),
                    Integer.parseInt(matcher.group(2)),
                    Integer.parseInt(matcher.group(1))
            );
        }

        try {
            return LocalDate.parse(text);
        } catch (RuntimeException exception) {
            throw new IllegalArgumentException(
                    "Дата документа читается как «дд.мм.гггг»"
            );
        }
    }

    /**
     * Число ручной строки: запятая допустима, как в выгрузке.
     */
    private static BigDecimal decimal(String value) {

        String text = trimToNull(value);

        if (text == null) {
            return null;
        }

        try {
            BigDecimal parsed = new BigDecimal(
                    text.replace(',', '.').replace(" ", "")
            );

            return parsed.signum() > 0 ? parsed : null;
        } catch (NumberFormatException exception) {
            return null;
        }
    }

    private static final Pattern RU_DATE = Pattern.compile(
            "(\\d{1,2})\\.(\\d{1,2})\\.(\\d{4})"
    );

    /* ================================================================
     * Создание документов
     * ================================================================ */

    /**
     * Черновик оприходования под позицию-ячейку.
     *
     * Партия создаётся тем же сервисом склада, что и ручной приход:
     * диапазон резервируется по тому же правилу, и черновик из импорта
     * не может пересечься с приходом, который кладовщик оформил руками.
     *
     * Поставщик берётся из справочника склада; написания, которого там
     * ещё нет, заводятся — иначе импорт отклонял бы каждую новую
     * фирму, а диспетчер не обязан вести справочник склада.
     */
    private CellReceivingBatch createBatch(OrderImportRow row, AppUser author) {

        if (row.getClassifier() == null) {
            throw new IllegalStateException(
                    "Для позиции «" + row.getProductName()
                            + "» не выбрана ячейка — черновик прихода не создать"
            );
        }

        WarehouseSupplier supplier = requireSupplier(row, author);

        int quantity = quantityOf(row);

        CellReceivingForm form = new CellReceivingForm();

        form.setSupplierId(supplier.getId());
        form.setCellClassifierId(row.getClassifier().getId());
        form.setQuantity(quantity);

        /*
         * Ордером служит номер документа поступления: внешнего
         * приходного ордера у позиции из 1С нет, а отчёт поиска обязан
         * видеть, по какому документу пришли номера.
         */
        form.setIncomingOrderNumber(
                row.getDocNumber() != null ? row.getDocNumber() : "1С " + row.getLineNo()
        );

        /*
         * Номер изменения уходит в черновик как есть: склад различает
         * партии одного изделия именно по нему. Пустое значение — «0»,
         * то есть изделие без изменения, так же его печатает и форма
         * ручного прихода.
         */
        form.setChangeNumber(
                row.getChangeNumber() != null ? row.getChangeNumber() : "0"
        );

        form.setNote(importNote(row));

        return receivingService.create(form, author);
    }

    /**
     * Заявка входного контроля под позицию без кода изделия.
     *
     * Строка журнала остаётся неотработанной: контроль по ней ещё не
     * вёлся, и отметку о проведении ставит контролёр своим «Провести».
     */
    private InputControlComponent createRequest(OrderImportRow row, AppUser author) {

        WarehouseSupplier supplier = requireSupplier(row, author);

        InputControlComponent component = new InputControlComponent();

        component.setProductName(row.getProductName());
        component.setArticle(row.getArticle());
        component.setSupplier(supplier);
        component.setDocNumber(row.getDocNumber());
        component.setDocDate(row.getDocDate());
        component.setTotalQuantity(quantityOrNull(row));
        component.setImportRow(row);
        component.setNote(importNote(row));

        return componentService.createFromOrderImport(component);
    }

    /**
     * Примечание создаваемого документа: строка выгрузки, по которой
     * позицию находят в 1С.
     *
     * Фраза заголовка блока («Поступление товаров и услуг 00000002262
     * от 01.11.2017 16:16:26») печатается в документе полностью: когда
     * номер товарной накладной в системе уже ничего не объясняет,
     * только этот заголовок связывает партию с документом поставщика.
     */
    private static String importNote(OrderImportRow row) {

        StringBuilder text = new StringBuilder("Импорт из 1С");

        if (row.getSourceFile() != null) {
            text.append(": ").append(row.getSourceFile());
        }

        if (row.isSubassembly()) {
            text.append(". Подсборка");
        }

        if (row.getChangeNumber() != null) {
            text.append(", изм. ").append(row.getChangeNumber());
        }

        if (row.getDocumentTitle() != null) {
            text.append(". Строка выгрузки: ").append(row.getDocumentTitle());
        }

        /*
         * Сумма строки документа из выгрузки («Сумма: 1158»): в
         * приход она не идёт — это не количество, — но БВК сверяет с
         * ней итог накладной, и терять её при переносе нельзя.
         */
        if (row.getNote() != null && !row.getNote().isBlank()) {
            text.append(". ").append(row.getNote().trim());
        }

        return text.toString();
    }

    /* ================================================================
     * Служебное
     * ================================================================ */

    /** Строка обязана ждать обработки: иначе её правят задним числом. */
    private OrderImportRow requirePending(Long rowId) {

        OrderImportRow row = rowRepository
                .findDetailedById(rowId)
                .orElseThrow(() -> new EntityNotFoundException(
                        "Строка импорта не найдена"
                ));

        if (row.getStatus() != OrderImportStatus.PENDING) {
            throw new IllegalStateException(
                    "Позиция уже обработана: изменение закрыто"
            );
        }

        return row;
    }

    /**
     * Строка ещё не решена: обычная очередь либо позиция под вопросом.
     *
     * Пропустить можно и позицию под вопросом: «не оформлять» — ровно
     * то же решение диспетчера, какое он принимает по строке очереди.
     */
    private OrderImportRow requireOpen(Long rowId) {

        OrderImportRow row = rowRepository
                .findDetailedById(rowId)
                .orElseThrow(() -> new EntityNotFoundException(
                        "Строка импорта не найдена"
                ));

        if (row.getStatus() != OrderImportStatus.PENDING
                && row.getStatus() != OrderImportStatus.QUESTIONABLE) {
            throw new IllegalStateException(
                    "Позиция уже обработана: изменение закрыто"
            );
        }

        return row;
    }

    /**
     * Поставщик строки: запись справочника либо новая по написанию 1С.
     *
     * Пустое написание — отказ: партия и заявка без поставщика не
     * сверяются с документом и не отдаются в рекламацию.
     */
    private WarehouseSupplier requireSupplier(OrderImportRow row, AppUser author) {

        String name = trimToNull(row.getSupplierName());

        if (name == null) {
            throw new IllegalStateException(
                    "У позиции «" + row.getProductName()
                            + "» нет поставщика: проведите её после правки выгрузки"
            );
        }

        return supplierRepository.findByNormalizedName(name)
                .orElseGet(() -> {
                    WarehouseSupplier created = new WarehouseSupplier();

                    created.setName(name);
                    created.setCreatedBy(author);

                    return supplierRepository.save(created);
                });
    }

    /**
     * Количество позиции для черновика прихода.
     *
     * Дробное округляется вверх: ячейку нельзя принять половиной, и
     * меньше одной партии не бывает. Предел склада проверяется здесь,
     * а не в сервисе прихода, чтобы сообщение относилось к строке
     * выгрузки, а не к форме, которой диспетчер не касался.
     */
    private static int quantityOf(OrderImportRow row) {

        int quantity = quantityOrNull(row) == null ? 0 : quantityOrNull(row);

        if (quantity < 1) {
            throw new IllegalStateException(
                    "У позиции «" + row.getProductName()
                            + "» нет количества — черновик прихода не создать"
            );
        }

        if (quantity > MAX_BATCH_QUANTITY) {
            throw new IllegalStateException(
                    "Позиция «" + row.getProductName() + "»: " + quantity
                            + " шт. одной партией — склад принимает не больше "
                            + MAX_BATCH_QUANTITY
            );
        }

        return quantity;
    }

    /** Целое количество; пусто или ноль — null. */
    private static Integer quantityOrNull(OrderImportRow row) {

        BigDecimal value = row.getQuantity();

        if (value == null) {
            return null;
        }

        int rounded = value.setScale(0, java.math.RoundingMode.CEILING)
                .intValueExact();

        return rounded == 0 ? null : rounded;
    }

    /**
     * Позиция выгрузки → строка буфера с направленiem.
     *
     * Направление считается матчером, а не берётся из флага 1С: в
     * выгрузке нет колонки «ячейка», и единственным признаком остаётся
     * наименование, сверенное со справочником.
     */
    private OrderImportRow toEntity(
            String batchKey,
            String sourceFile,
            OneCOrderRow row
    ) {
        OrderImportRow entity = new OrderImportRow();

        entity.setBatchKey(batchKey);
        entity.setSourceFile(sourceFile);
        entity.setLineNo(row.lineNo());
        entity.setDocumentTitle(trimToLength(row.documentTitle(), 500));
        entity.setProductName(row.productName());
        entity.setArticle(trimToLength(row.article(), 100));
        entity.setSupplierName(trimToNull(row.supplier()));
        entity.setDocNumber(trimToNull(row.docNumber()));
        entity.setDocDate(row.docDate());
        entity.setQuantity(row.quantity());
        entity.setChangeNumber(trimToNull(row.changeNumber()));
        entity.setSubassembly(row.subassemblyHint());

        /*
         * Сумма, напечатанная в строке документа, — не количество
         * позиции, и в приход она не идёт: диспетчер сверяет её с
         * суммой накладной глазами, поэтому она остаётся в примечании
         * строки.
         */
        entity.setNote(trimToLength(row.note(), 2000));

        OrderProductMatcher.CellMatch match =
                matcher.matchCell(row.productName());

        if (match.matched()) {
            entity.setClassifier(match.classifier());
            entity.setDestination(OrderImportDestination.CELL);
        } else {
            /*
             * Неоднозначный подбор тоже уходит в комплектующие: черновик
             * нагаданное изделие резервировал бы номера не того
             * классификатора, а кандидаты диспетчер видит в очереди и
             * назначает изделие сам.
             */
            entity.setDestination(OrderImportDestination.COMPONENT);
        }

        return entity;
    }

    /** Ключ загрузки: имя файла и момент импорта. */
    private static String batchKey(String fileName) {

        String name = trimToNull(fileName);

        return (name == null ? "выгрузка" : name)
                + "#" + LocalDateTime.now();
    }

    /**
     * Партия вставки из буфера: название отчёта + время.
     *
     * Колонка партии ограничена 100 символами, а название отчёта
     * задаёт администратор формой: без обрезки длинное имя роняло бы
     * вставку на ошибке БД.
     */
    private static String pasteBatchKey(String reportTitle) {

        String key = "буфер#" + reportTitle + "#" + LocalDateTime.now();

        return key.length() <= 100 ? key : key.substring(0, 100);
    }

    /**
     * Ключи всех строк буфера по признакам позиции.
     *
     * Считаются заранее, до разбора: файл даёт сотни блоков, и ходить
     * в базу на каждый блок значило бы грузить её впустую.
     */
    private Set<String> importedKeys() {

        Set<String> keys = new HashSet<>();

        for (Object[] fields : rowRepository.findAllMatchFields()) {

            keys.add(key((String) fields[0],
                    (String) fields[1],
                    (LocalDate) fields[2]));
        }

        return keys;
    }

    /**
     * Ключ позиции для сверки повторных загрузок: номенклатура,
     * документ и дата.
     *
     * Три признака, а не два: одну и ту же позицию поставщик приносит
     * по одному и тому же номеру накладной несколько раз в разные дни,
     * и сверка без даты отбросила бы второй законный приход.
     *
     * Номер участвует цифрами: «Т15167» и «15167» — один документ,
     * напечатанный разными выгрузками, и различить их значило бы
     * занести приход дважды.
     */
    private static String key(String productName,
                              String docNumber,
                              LocalDate docDate) {

        String name = trimToNull(productName);

        return (name == null ? "" : name.toLowerCase())
                + "|" + documentDigits(docNumber)
                + "|" + (docDate == null ? "" : docDate);
    }

    /** Цифры номера документа: «ТН № 15167» → «15167». */
    private static String documentDigits(String value) {

        String text = trimToNull(value);

        return text == null ? "" : text.replaceAll("[^0-9]", "");
    }

    private static java.io.InputStream openStream(MultipartFile file) {
        try {
            return file.getInputStream();
        } catch (java.io.IOException exception) {
            throw new IllegalArgumentException(
                    "Не удалось прочитать файл: " + exception.getMessage()
            );
        }
    }

    private static String trimToNull(String value) {

        if (value == null || value.isBlank()) {
            return null;
        }

        return value.trim();
    }

    /**
     * То же, что {@link #trimToNull}, но с обрезкой по длине колонки.
     *
     * Строка-заголовок блока печатается 1С целиком, а колонка буфера
     * ограничена: без обрезки длинный заголовок ронял бы импорт ошибкой
     * вставки, хотя позиция годная.
     */
    private static String trimToLength(String value, int maxLength) {

        String text = trimToNull(value);

        if (text == null || text.length() <= maxLength) {
            return text;
        }

        return text.substring(0, maxLength);
    }

    /**
     * Партия загрузки с непроведёнными позициями.
     *
     * @param batchKey   ключ партии, его же несёт кнопка проведения
     * @param sourceFile имя файла как его принёс диспетчер
     * @param rows       непроведённых позиций в партии
     * @param cells      из них опознано ячейками или подсборками
     */
    public record BatchOption(
            String batchKey,
            String sourceFile,
            long rows,
            long cells
    ) {

        /** Подпись партии для кнопки: файл и сколько в нём строк. */
        public String label() {

            String name = sourceFile == null || sourceFile.isBlank()
                    ? batchKey
                    : sourceFile;

            return name + " — " + rows + " строк, ячеек " + cells;
        }
    }

    /**
     * Итог разбора файла.
     *
     * @param sourceLabel      источник, подписанный готовой фразой: для
     *                         файла это лист книги, для вставки —
     *                         название отчёта 1С
     * @param saved            строк положено в буфер
     * @param repeated         позиций, уже лежащих в очереди, — не удвоено
     * @param cells            направлено на склад (черновики прихода)
     * @param components       направлено в БВК (заявки входного контроля)
     * @param noDocCells       из них принято без товарной накладной —
     *                         приход из переработки ячейки или подсборки
     * @param questionable     блоков без накладной, положенных в буфер
     *                         под вопросом: справочник не назвал их
     *                         ячейками, и проводит их диспетчер сам,
     *                         отдельной кнопкой
     * @param noDocNoSupplier  блоков без накладной и без контрагента —
     *                         в блоке нет сведений, на которых приход
     *                         стоит, поэтому он не занесён никуда
     */
    public record ImportSummary(
            String sourceLabel,
            int saved,
            int repeated,
            int cells,
            int components,
            int noDocCells,
            int questionable,
            int noDocNoSupplier
    ) {

        /** Готовая фраза для flash-сообщения. */
        public String message() {

            StringBuilder text = new StringBuilder(
                    sourceLabel + ": в очередь положено строк "
                            + saved
            );

            if (repeated > 0) {
                text.append(", уже занесено ранее — не повторено ")
                        .append(repeated);
            }

            text.append(". Ячеек/подсборок ").append(cells)
                    .append(", комплектующих ").append(components);

            /*
             * Блоки без накладной называются раздельно: одних занесли
             * на склад, других занесли под вопросом и они ждут
             * отдельного решения, третьих не занесли вовсе. Молча
             * потерянная позиция выглядела бы как обрезанный файл.
             */
            List<String> noDocument = new ArrayList<>();

            if (noDocCells > 0) {
                noDocument.add("ячеек/подсборок " + noDocCells
                        + " — занесено");
            }

            if (questionable > 0) {
                noDocument.add("под вопросом " + questionable
                        + " — ждут решения внизу страницы");
            }

            if (noDocNoSupplier > 0) {
                noDocument.add("без контрагента " + noDocNoSupplier
                        + " — не занесено");
            }

            if (!noDocument.isEmpty()) {
                text.append(". Без товарной накладной: ")
                        .append(String.join(", ", noDocument));
            }

            return text.toString();
        }
    }

    /**
     * Итог проведения загрузки целиком.
     *
     * @param processed проведено строк
     * @param failures  причины отказа построчно
     */
    public record ProcessSummary(int processed, List<String> failures) {

        public boolean clean() {
            return failures.isEmpty();
        }

        public String message() {

            if (failures.isEmpty()) {
                return "Проведено строк: " + processed;
            }

            return "Проведено строк: " + processed
                    + ", отклонено: " + failures.size()
                    + " (" + String.join("; ", failures) + ")";
        }
    }
}
