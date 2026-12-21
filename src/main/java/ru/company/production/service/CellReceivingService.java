package ru.company.production.service;

import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.company.production.dto.CellReceivingForm;
import ru.company.production.dto.CellScanningResult;
import ru.company.production.entity.AppUser;
import ru.company.production.entity.CellReceivingBatch;
import ru.company.production.entity.ProductClassifier;
import ru.company.production.entity.ProductSerial;
import ru.company.production.entity.ProductSerialStatus;
import ru.company.production.entity.ProductType;
import ru.company.production.entity.ProductionOrder;
import ru.company.production.entity.WarehouseSupplier;
import ru.company.production.repository.CellReceivingBatchRepository;
import ru.company.production.repository.ProductClassifierRepository;
import ru.company.production.repository.ProductSerialRepository;
import ru.company.production.repository.WarehouseSupplierRepository;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Оприходование ячеек на складе полуфабрикатов.
 *
 * Процесс состоит из шагов, и каждый заканчивается записью: оператор
 * не может «вернуться» к уже напечатанным номерам, не оставив следа.
 *
 *   1. приход (поставщик, ордер, количество, ячейка, изменение) —
 *      под него резервируется непрерывный диапазон серий;
 *   2. печать QR — партия помечается напечатанной;
 *   3. подтверждение и сканирование — каждая ячейка вводится с
 *      считывателя;
 *   4. только при полностью совпавшей партии номера попадают в реестр.
 *
 * Резерв диапазона отделён от записи в реестр намеренно: между
 * печатью и сканированием проходит время, и номера нельзя держать
 * свободными, иначе их займёт заказ на производство.
 *
 * Нумерация — по классификатору ячейки (см. {@link SerialNumbering}):
 * последний номер этого классификатора плюс единица.
 */
@Service
@RequiredArgsConstructor
public class CellReceivingService {

    /* Верхняя граница пятизначной серии (chk_product_serial_range). */
    private static final int MAX_SERIAL = 99999;

    /* Длина полного номера: 4 цифры кода + 5 цифры серии. */
    private static final int FULL_NUMBER_LENGTH = 9;

    /*
     * Поставщик автосозданной партии заказа «на изготовление
     * подсборок».
     *
     * Подсборки выпускает сам заказ, но оприходование оформляется как
     * приход от АО «Альбатрос» — так номера попадают в привычный складу
     * реестр приходов и проходят стандартный путь партии (БВК, приёмка
     * с БВК). Написание берётся из справочника (V78 переносит его из
     * legacy-контрагентов); если записи нет, партия всё равно ведётся
     * со свободной строкой наименования, иначе заказ завис бы без
     * номеров из-за отсутствия строки в справочнике.
     */
    private static final String AUTO_RECEIVING_SUPPLIER = "АО \"Альбатрос\"";

    private final CellReceivingBatchRepository batchRepository;
    private final ProductSerialRepository productSerialRepository;
    private final ProductClassifierRepository classifierRepository;
    private final WarehouseSupplierRepository supplierRepository;

    /* Журнал перемещений: приход — начало истории каждого номера. */
    private final SerialMovementJournalService journal;

    /** Все партии, новые сверху. */
    @Transactional(readOnly = true)
    public List<CellReceivingBatch> findAll() {
        return batchRepository.findAllDetailed();
    }

    /** Партии, не доведённые до сканирования, — счётчик в меню. */
    @Transactional(readOnly = true)
    public long countPending() {
        return batchRepository.countByConfirmedAtIsNullAndDeletedFalse();
    }

    /** Ячеек, уже внесённых приходом склада в реестр. */
    @Transactional(readOnly = true)
    public long countReceivedCells() {
        return productSerialRepository.countByReceivingBatchIsNotNull();
    }

    @Transactional(readOnly = true)
    public CellReceivingBatch get(Long id) {
        return batchRepository.findDetailedById(id)
                .orElseThrow(() -> new EntityNotFoundException(
                        "Партия оприходования не найдена"
                ));
    }

    /**
     * Ячейки для выбора в форме прихода.
     *
     * Ограничение типом обязательно: номер складывается из кода
     * классификатора, и приход ячейки на ряд прибора исказил бы оба
     * ряда номеров.
     */
    /**
     * Ячейки для выбора в форме прихода.
     *
     * Ограничение типом обязательно: номер складывается из кода
     * классификатора, и приход ячейки на ряд прибора исказил бы оба
     * ряда номеров.
     */
    @Transactional(readOnly = true)
    public List<ProductClassifier> findCellClassifiers() {
        return classifierRepository.findAllByOrderByCodeAsc().stream()
                .filter(item -> item.getProductType() == ProductType.CELL)
                .toList();
    }

    /**
     * Формирует партию и резервирует под неё номера.
     *
     * Первый номер — следующий после последнего номера ряда этого
     * классификатора. Предел берётся из двух мест: реестр (номера уже
     * выпущенных изделий) и ранее зарезервированные диапазоны партий,
     * которые в реестр ещё не попали.
     */
    @Transactional
    public CellReceivingBatch create(CellReceivingForm form, AppUser author) {

        ProductClassifier classifier = requireCellClassifier(
                form.getCellClassifierId()
        );

        int quantity = form.getQuantity();

        int first = nextSerial(classifier);
        int last = first + quantity - 1;

        if (last > MAX_SERIAL) {
            throw new IllegalStateException(
                    "Нумерации классификатора «" + classifier.getCode()
                            + "» не хватает: после " + format(classifier, last)
                            + " ряд пятизначных серий закончился"
            );
        }

        CellReceivingBatch batch = new CellReceivingBatch();

        WarehouseSupplier supplier = requireSupplier(form.getSupplierId());

        batch.setSupplier(supplier);
        batch.setSupplierName(supplier.getName());
        batch.setIncomingOrderNumber(form.getIncomingOrderNumber().trim());
        batch.setChangeNumber(form.getChangeNumber().trim());
        batch.setQuantity(quantity);
        batch.setCellClassifier(classifier);
        batch.setFirstSerial(first);
        batch.setLastSerial(last);
        batch.setNote(trimToNull(form.getNote()));
        batch.setCreatedBy(author);

        return batchRepository.save(batch);
    }

    /**
     * Автоматически создаёт подтверждённую партию под заказ «на
     * изготовление подсборок» и привязывает номера к заказу.
     *
     * От ручного прихода отличается тем, что не ждёт сканирования:
     * номера рождает сама система по правилу оприходования, и они
     * заведомо верны, поэтому партия подтверждается сразу (номера
     * попадают в реестр тем же {@link #writeSerials}, что и обычный
     * приход, но со связью {@code issued_production_order}).
     *
     * Диапазон берётся по {@link #nextSerial} — тот же предел, что у
     * прихода склада (максимум реестра и зарезервированных диапазонов
     * плюс единица, с учётом стартового номера ряда), поэтому
     * автосозданная партия не пересечётся ни с новым приходом, ни с
     * выпуском.
     *
     * Реквизиты фиксированы договорённостью: поставщик АО «Альбатрос»,
     * ордер — номер заказа (внешнего приходного документа нет, а
     * отчёт поиска должен видеть источник), дата — сегодня, количество
     * — из заказа.
     *
     * Идемпотентен: если номера этого заказа уже в реестре (второй
     * клик по комплектованию), повторный диапазон не резервируется —
     * возвращается партия первых выпущенных номеров.
     */
    @Transactional
    public CellReceivingBatch createAutoForOrder(ProductionOrder order,
                                                 AppUser author) {

        ProductClassifier orderClassifier = order.getProductClassifier();

        if (orderClassifier == null) {
            throw new IllegalStateException(
                    "В заказе «" + order.getNumber()
                            + "» не задано изделие — номера создать нечем"
            );
        }

        ProductClassifier classifier = requireCellClassifier(
                orderClassifier.getId()
        );

        /*
         * Повторная генерация отклоняется выбором существующей партии:
         * заказ обязан получить ровно один диапазон, иначе второй клик
         * удвоил бы номера и заказ ушёл в производство с лишними
         * изделиями.
         */
        List<ProductSerial> already = productSerialRepository
                .findDetailsByProductionOrderId(order.getId());

        if (!already.isEmpty()) {
            CellReceivingBatch existing = already.get(0).getReceivingBatch();

            if (existing != null) {
                return existing;
            }
        }

        int quantity = SerialNumbering.instancesOf(order.getQuantity());

        int first = nextSerial(classifier);
        int last = first + quantity - 1;

        if (last > MAX_SERIAL) {
            throw new IllegalStateException(
                    "Нумерации классификатора «" + classifier.getCode()
                            + "» не хватает: после " + format(classifier, last)
                            + " ряд пятизначных серий закончился"
            );
        }

        CellReceivingBatch batch = new CellReceivingBatch();

        WarehouseSupplier supplier = supplierRepository
                .findByNormalizedName(AUTO_RECEIVING_SUPPLIER)
                .orElse(null);

        batch.setSupplier(supplier);
        batch.setSupplierName(
                supplier != null ? supplier.getName() : AUTO_RECEIVING_SUPPLIER
        );

        /*
         * Ордером служит номер заказа: внешнего приходного документа у
         * автосозданной партии нет, а отчёт поиска по приходам обязан
         * видеть, ради какого ЗНП выпущены номера.
         */
        batch.setIncomingOrderNumber(order.getNumber());
        batch.setChangeNumber("0");
        batch.setQuantity(quantity);
        batch.setCellClassifier(classifier);
        batch.setFirstSerial(first);
        batch.setLastSerial(last);
        batch.setNote("Автоматическое оприходование по заказу «"
                + order.getNumber() + "»");
        batch.setCreatedBy(author);

        CellReceivingBatch saved = batchRepository.save(batch);

        saved.setConfirmedAt(LocalDateTime.now());
        batchRepository.save(saved);

        writeSerials(saved, order);

        /*
         * Начало пути номера: приход — точка, где подсборка появляется
         * как изделие. Без неё паспорт начинался бы с первой проверки
         * или изоляции, а «кем и когда выпущена» осталось бы
         * неизвестным.
         */
        journal.recordReceived(
                productSerialRepository
                        .findDetailsByFullNumbers(saved.fullNumbers()),
                saved,
                author,
                saved.getConfirmedAt()
        );

        return saved;
    }

    /**
     * Оприходованы ли номера этого заказа ранее (партия уже создана).
     *
     * Нужен разделу комплектования, чтобы второй клик по заказу не
     * резервировал новый диапазон, а открыл уже сгенерированные номера.
     */
    @Transactional(readOnly = true)
    public boolean isAutoReceived(Long orderId) {
        return orderId != null
                && !productSerialRepository
                        .findDetailsByProductionOrderId(orderId).isEmpty();
    }

    /**
     * Отмечает, что номера партии переданы в программу печати.
     *
     * Сама печать — вне системы: программа рассылки этикеток будет
     * подключена позже, поэтому шаг фиксирует только факт, что
     * оператор перешёл к нему.
     */
    @Transactional
    public CellReceivingBatch markQrPrinted(Long id) {

        CellReceivingBatch batch = get(id);

        requireNotDeleted(batch);

        if (batch.getQrPrintedAt() == null) {
            batch.setQrPrintedAt(LocalDateTime.now());

            return batchRepository.save(batch);
        }

        return batch;
    }

    /**
     * Проверяет отсканированную партию и, если она совпала целиком,
     * вносит ячейки в реестр.
     *
     * Проверка строгая и не частичная: не полностью введённая партия,
     * задвоенный или чужой номер означают, что на складе лежит не то,
     * что оформлено приходом. Молча принять половину — значит
     * оставить реестр расходящимся с фактом, поэтому при любой
     * нестыковке в реестр не записывается ни одна ячейка, а оператор
     * получает перечень проблем.
     */
    @Transactional
    public CellScanningResult confirm(Long id, List<String> scannedLines) {

        CellReceivingBatch batch = get(id);

        if (batch.isDeleted()) {
            return new CellScanningResult(
                    false,
                    List.of(),
                    List.of(),
                    List.of(),
                    List.of(),
                    "Партия удалена — оприходование по ней невозможно"
            );
        }

        if (!batch.isPending()) {
            return new CellScanningResult(
                    false,
                    List.of(),
                    List.of(),
                    List.of(),
                    List.of(),
                    "Партия уже оприходована — повторное сканирование не требуется"
            );
        }

        Map<String, Integer> scanned = countScanned(batch, scannedLines);

        List<String> duplicates = scanned.entrySet().stream()
                .filter(entry -> entry.getValue() > 1)
                .map(Map.Entry::getKey)
                .toList();

        Set<String> expected = new LinkedHashSet<>(batch.fullNumbers());

        List<String> foreign = scanned.keySet().stream()
                .filter(number -> !expected.contains(number))
                .toList();

        List<String> malformed = scannedLines == null
                ? List.of()
                : scannedLines.stream()
                .map(CellReceivingService::normalize)
                .filter(value -> !value.isEmpty())
                .filter(value -> !value.matches("\\d{" + FULL_NUMBER_LENGTH + "}"))
                .distinct()
                .toList();

        List<String> missing = expected.stream()
                .filter(number -> !scanned.containsKey(number))
                .toList();

        if (!missing.isEmpty()
                || !duplicates.isEmpty()
                || !foreign.isEmpty()
                || !malformed.isEmpty()) {

            return new CellScanningResult(
                    false,
                    missing,
                    duplicates,
                    foreign,
                    malformed,
                    describeProblem(missing, duplicates, foreign, malformed)
            );
        }

        /*
         * Резерв мог пересечься с выпуском: заказ на производство
         * создаётся в другом окне, и его номера в реестре появились
         * уже после того, как партия сформирована.
         */
        List<Integer> occupied = productSerialRepository.findSerialsInRange(
                SerialNumbering.keyFor(batch.getCellClassifier()),
                batch.getFirstSerial(),
                batch.getLastSerial()
        );

        if (!occupied.isEmpty()) {
            List<String> numbers = occupied.stream()
                    .map(batch::fullNumber)
                    .toList();

            return new CellScanningResult(
                    false,
                    numbers,
                    List.of(),
                    List.of(),
                    List.of(),
                    "Номера «" + String.join(", ", numbers)
                            + "» уже числятся в реестре — партию сформировать "
                            + "не удалось, оформите приход заново"
            );
        }

        writeSerials(batch, null);

        batch.setConfirmedAt(LocalDateTime.now());
        batchRepository.save(batch);

        /*
         * Начало пути номера: приход — та точка, где ячейка появляется
         * как изделие. Без неё паспорт начинался бы с первой проверки
         * или изоляции, а «сколько ячеек оприходовано и когда» осталось
         * бы неизвестным.
         */
        journal.recordReceived(
                productSerialRepository
                        .findDetailsByFullNumbers(batch.fullNumbers()),
                batch,
                batch.getCreatedBy(),
                batch.getConfirmedAt()
        );

        return CellScanningResult.acceptedResult();
    }

    /**
     * Номера прихода в общем реестре.
     *
     * Ячейки получают статус «Выпущен»: на складе они лежат, но ни в
     * один выпуск и ни в одну сборку ещё не включены.
     *
     * Параметр {@code order} связывает номера с заказом «на изготовление
     * подсборок»: у обычного прихода склада его нет (null), и номера
     * остаются бесхозными до комплектования. Для сгенерированных ЗНП
     * номеров заказ — их хозяин с момента рождения, иначе ни карточка
     * заказа, ни поиск по нему эти номера не увидят.
     */
    private void writeSerials(CellReceivingBatch batch,
                              ProductionOrder order) {

        ProductClassifier classifier = batch.getCellClassifier();
        ProductType productType = classifier.getProductType();

        List<ProductSerial> serials = new ArrayList<>(batch.getQuantity());

        for (int serial = batch.getFirstSerial();
             serial <= batch.getLastSerial();
             serial++) {

            ProductSerial item = new ProductSerial();

            item.setProductType(productType);
            item.setSerial(serial);
            item.setProductClassifier(classifier);

            /* Область нумерации датчика — род: без него numbering_key
             * посчитался бы по классификатору. */
            item.setSensorCatalog(
                    productType == ProductType.SENSOR
                            ? classifier.getSensorCatalog()
                            : null
            );

            item.setReceivingBatch(batch);

            /*
             * Хозяин-заказ ставится только сгенерированным ЗНП номерам:
             * обычный приход его не имеет, и setIssuedProductionOrder(
             * null) для него — норма, а не сброс уже занятого номера.
             */
            item.setIssuedProductionOrder(order);
            item.setStatus(ProductSerialStatus.NEW);
            item.setNote("Приход: " + batch.getSupplierName()
                    + ", ордер " + batch.getIncomingOrderNumber()
                    + ", изм. " + batch.getChangeNumber());

            serials.add(item);
        }

        productSerialRepository.saveAll(serials);
    }

    /**
     * Подсчёт сканов: номер → сколько раз он встретился.
     *
     * Порядок сохранения — порядок сканирования, чтобы перечни
     * проблем оператор видел в том же виде, что и на этикетках.
     */
    private Map<String, Integer> countScanned(CellReceivingBatch batch,
                                              List<String> scannedLines) {

        Map<String, Integer> scanned = new LinkedHashMap<>();

        if (scannedLines == null) {
            return scanned;
        }

        for (String line : scannedLines) {

            String value = normalize(line);

            /*
             * Сканер добавляет пробелы и суффикс Enter, а QR иногда
             * приходит в виде «CELL:121200022»: оставляем только цифры.
             */
            String digits = value.replaceAll("\\D", "");

            if (digits.length() != FULL_NUMBER_LENGTH) {
                /* Нераспознанная строка учитывается отдельным списком. */
                if (!value.isEmpty()) {
                    scanned.merge(value, 1, Integer::sum);
                }

                continue;
            }

            scanned.merge(digits, 1, Integer::sum);
        }

        return scanned;
    }

    /**
     * Готовая надпись о причинах отказа — с перечислением номеров,
     * иначе оператор не найдёт, какую ячейку пересканировать.
     */
    private static String describeProblem(List<String> missing,
                                          List<String> duplicates,
                                          List<String> foreign,
                                          List<String> malformed) {

        StringBuilder message = new StringBuilder(
                "Партия не оприходована: ячейки в реестр не внесены."
        );

        if (!missing.isEmpty()) {
            message.append(" Не отсканировано ")
                    .append(missing.size())
                    .append(" шт.: ")
                    .append(join(missing));
        }

        if (!duplicates.isEmpty()) {
            message.append(" Задвоены: ")
                    .append(join(duplicates));
        }

        if (!foreign.isEmpty()) {
            message.append(" Посторонние номера: ")
                    .append(join(foreign));
        }

        if (!malformed.isEmpty()) {
            message.append(" Не распознано: ")
                    .append(join(malformed));
        }

        return message.toString();
    }

    /**
     * Перечень номеров в сообщении: длинный список обрезаем, иначе
     * плашка растянулась бы на весь экран, а первые позиции видны и
     * в таблице партии.
     */
    private static String join(List<String> numbers) {
        int limit = 12;

        return numbers.size() <= limit
                ? String.join(", ", numbers)
                : String.join(", ", numbers.subList(0, limit))
                + " …";
    }

    /**
     * Следующая свободная серия ряда классификатора.
     *
     * Ряд начинается со стартового номера (миграция V86) и идёт вверх,
     * пропуская занятые номера реестра и диапазоны, зарезервированные
     * неудалёнными партиями: приход склада выдаёт номера того же ряда,
     * что и заказ на производство, и обязан считаться с ним одинаково.
     *
     * Пропуск занятых номеров нужен после сброса старта («Скинуть до»):
     * ряд возвращается к освобождённым номерам, не задваивая занятые.
     */
    private int nextSerial(ProductClassifier classifier) {

        String numberingKey = SerialNumbering.keyFor(classifier);

        Integer registryMax = productSerialRepository
                .findMaxSerialByNumberingKey(numberingKey);

        Integer reservedMax = classifier.getProductType() == ProductType.CELL
                ? batchRepository.findMaxReservedSerial(classifier.getId())
                : null;

        int max = Math.max(
                registryMax == null ? 0 : registryMax,
                reservedMax == null ? 0 : reservedMax
        );

        int start = StartSerialService.resolve(
                classifier, classifierRepository
        );

        if (start > max) {
            return start;
        }

        Set<Integer> used = new LinkedHashSet<>(
                productSerialRepository.findSerialsInRange(
                        numberingKey, start, max
                )
        );

        List<CellReceivingBatchRepository.SerialRangeView> ranges =
                classifier.getProductType() == ProductType.CELL
                        ? batchRepository.findReservedRanges(
                                classifier.getId()
                        )
                        : List.of();

        int candidate = start;

        while (candidate <= max
                && (used.contains(candidate)
                || inReservedRanges(candidate, ranges))) {
            candidate++;
        }

        return candidate;
    }

    /**
     * Номер попадает в диапазон, зарезервированный партией прихода.
     */
    private static boolean inReservedRanges(
            int serial,
            List<CellReceivingBatchRepository.SerialRangeView> ranges
    ) {

        for (CellReceivingBatchRepository.SerialRangeView range : ranges) {
            Integer first = range.getFirstSerial();
            Integer last = range.getLastSerial();

            if (first != null && last != null
                    && serial >= first && serial <= last) {
                return true;
            }
        }

        return false;
    }

    /**
     * Классификатор из формы обязан существовать и быть ячейкой:
     * идентификатор приходит из запроса и может быть передан вручную.
     */
    private ProductClassifier requireCellClassifier(Long id) {

        ProductClassifier classifier = classifierRepository
                .findDetailedById(id)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Название ячейки не выбрано или классификатор не найден"
                ));

        if (classifier.getProductType() != ProductType.CELL) {
            throw new IllegalArgumentException(
                    "Оприходовать можно только ячейку: «"
                            + classifier.getCode()
                            + "» относится к типу «"
                            + classifier.getProductType().getDisplayName()
                            + "»"
            );
        }

        return classifier;
    }

    private static String format(ProductClassifier classifier, int serial) {
        return classifier.getCode() + String.format("%05d", serial);
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim();
    }

    private static String trimToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }

        return value.trim();
    }

    /**
     * Поставщик из формы обязан существовать в справочнике:
     * идентификатор приходит из запроса и может быть передан вручную.
     */
    private WarehouseSupplier requireSupplier(Long id) {
        return supplierRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Поставщик не найден"
                ));
    }

    /**
     * Удалённую партию нельзя ни печатать, ни оприходовать: её резерв
     * снят, и номера ряда уже может занять следующая партия или заказ
     * на производство.
     */
    private static void requireNotDeleted(CellReceivingBatch batch) {
        if (batch.isDeleted()) {
            throw new IllegalStateException(
                    "Партия «" + batch.getIncomingOrderNumber()
                            + "» удалена: продолжение по ней невозможно"
            );
        }
    }
    /** Номера партии в порядке печати — список для шага QR. */
    @Transactional(readOnly = true)
    public List<String> fullNumbersOf(Long id) {
        return get(id).fullNumbers();
    }

    /**
     * Отмена партии прихода.
     *
     * Разрешено только для черновиков — партия, которую оператор
     * сформировал, но ещё не оприходовал. Если сканирование уже
     * прошло (confirmedAt не null), номера внесены в реестр и
     * трогать их нельзя: они могли уйти на входной контроль, в сборку
     * или на БВК.
     *
     * Операция снимает резерв диапазона: nextSerial больше не будет
     * учитывать эту партию при поиске следующего свободного номера.
     * product_serials за такие партии не записываются (подтверждения
     * сканированием не было), поэтому освобождать больше нечего.
     *
     * @return true если партия отменена, false если оприходована
     */
    @Transactional
    public boolean delete(Long id) {
        CellReceivingBatch batch = get(id);

        if (batch.getConfirmedAt() != null) {
            return false;
        }

        batch.setDeleted(true);
        batchRepository.save(batch);
        return true;
    }
}