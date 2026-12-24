package ru.company.production.service;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.company.production.dto.StockInventoryForm;
import ru.company.production.dto.StockInventoryRange;
import ru.company.production.dto.StockInventoryRow;
import ru.company.production.entity.AppUser;
import ru.company.production.entity.ProductClassifier;
import ru.company.production.entity.ProductSerial;
import ru.company.production.entity.ProductSerialStatus;
import ru.company.production.entity.ProductType;
import ru.company.production.entity.SgpStockItem;
import ru.company.production.entity.SgpStockStatus;
import ru.company.production.repository.CellReceivingBatchRepository;
import ru.company.production.repository.ProductClassifierRepository;
import ru.company.production.repository.ProductSerialRepository;
import ru.company.production.repository.SgpStockItemRepository;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Инвентаризация склада: перенос позиций, выданных предыдущей версией
 * программы.
 *
 * Номера, выданные до перехода на текущую программу, в реестре
 * отсутствуют, а ряд нумерации новой программы уже идёт от стартового
 * номера классификатора вверх (миграция V86). Значит всё, что ниже
 * стартового номера, занято прежним учётом, и его можно внести на
 * склад напрямую: без прихода по ордеру, без входного контроля и без
 * приёмки — позиция просто появляется на полке с момента внесения.
 *
 * Граница вносимого ряда — тот же стартовый номер, что задаёт
 * администратор в разделе «Стартовые номера серий»: экран показывает
 * «ряд новой программы начинается с N, вносить можно до N-1», и сервис
 * отклоняет номер, заходящий на стартовый номер и выше. Иначе
 * инвентаризация заняла бы номера, которые программа уже выдаёт, и
 * ряд разошёлся бы с прежним учётом.
 *
 * Занятые номера проверяются по реестру и зарезервированным партиям
 * прихода (для ячеек): номер, уже существующий в реестре, вторично не
 * вносится, даже если он ниже стартового.
 *
 * Диспетчер вводит номера по одному: они копятся в буфере формы и
 * уходят на сервер одним списком по кнопке «Внести на склад».
 */
@Service
@RequiredArgsConstructor
public class StockInventoryService {

    /** Верхняя граница пятизначной серии (chk_product_serial_range). */
    private static final int MAX_SERIAL = SerialNumbering.MAX_SERIAL;

    private final ProductSerialRepository serialRepository;
    private final ProductClassifierRepository classifierRepository;
    private final CellReceivingBatchRepository batchRepository;
    private final SgpStockItemRepository sgpRepository;
    private final SerialMovementJournalService journal;

    /**
     * Виды позиций, которые вносит инвентаризация.
     *
     * «Ячейки» и «Подсборки» — один вид изделия (CELL): границу задаёт
     * отметка готовности cell_ready_at (V75). Ячейка вносится готовой
     * (cellReady = true), подсборка — без отметки готовности
     * (cellReady = false). Приборы — отдельный вид DEVICE.
     *
     * Датчики и системы прежним учётом не переносятся: их ряд ведётся
     * по роду или по прибору, и отдельного пункта у них нет.
     */
    public enum InventoryKind {

        CELL("Ячейки", ProductType.CELL, Boolean.TRUE, "cells"),
        SUBASSEMBLY("Подсборки", ProductType.CELL, Boolean.FALSE, "subassemblies"),
        DEVICE("Приборы", ProductType.DEVICE, null, "devices");

        private final String title;
        private final ProductType productType;

        /**
         * Отметка готовности: true — ячейка, false — подсборка,
         * null — вид не делится на ячейку и подсборку (приборы).
         */
        private final Boolean cellReady;

        private final String segment;

        InventoryKind(
                String title,
                ProductType productType,
                Boolean cellReady,
                String segment
        ) {
            this.title = title;
            this.productType = productType;
            this.cellReady = cellReady;
            this.segment = segment;
        }

        public String getTitle() {
            return title;
        }

        public ProductType getProductType() {
            return productType;
        }

        public Boolean getCellReady() {
            return cellReady;
        }

        public String getSegment() {
            return segment;
        }

        /** Вносится ли позиция готовой (ячейка) или без готовности. */
        public boolean isReadyCell() {
            return Boolean.TRUE.equals(cellReady);
        }

        /** Вид по сегменту адреса: «cells» / «subassemblies» / «devices». */
        public static InventoryKind ofSegment(String segment) {
            for (InventoryKind kind : values()) {
                if (kind.segment.equalsIgnoreCase(segment)) {
                    return kind;
                }
            }
            return null;
        }
    }

    /**
     * Изделия вида для выпадающего списка формы.
     *
     * Порядок — по коду классификатора: список читают как перечень
     * изделий, и поиск по коду в нём естественен.
     */
    @Transactional(readOnly = true)
    public List<ProductClassifier> findClassifiers(ProductType productType) {
        return classifierRepository.findAllByOrderByCodeAsc().stream()
                .filter(item -> item.getProductType() == productType)
                .toList();
    }

    /**
     * Граница ряда выбранного изделия: с какого номера начинается ряд
     * новой программы и до какого можно вносить.
     *
     * Стартовый номер берётся тем же расчётом, что и при выдаче
     * (StartSerialService.resolve), чтобы экран и выдача не разошлись:
     * иначе программа сказала бы «вносить можно до N», а выдала бы
     * номер ниже N.
     */
    @Transactional(readOnly = true)
    public StockInventoryRange findRange(
            Long classifierId,
            InventoryKind kind
    ) {
        ProductClassifier classifier = requireClassifier(
                classifierId, kind
        );

        int start = StartSerialService.resolve(
                classifier, classifierRepository
        );

        int maxSerial = start - 1;

        long already = serialRepository.countInventorized(
                kind.getProductType(),
                classifierId,
                kind.getCellReady()
        );

        return new StockInventoryRange(
                classifier.getId(),
                classifier.getCode(),
                classifier.getDisplayName(),
                start,
                maxSerial,
                (int) already
        );
    }

    /**
     * Позиции, уже внесённые при инвентаризации по виду (и, если задан,
     * по изделию).
     *
     * Перечень читается внутри транзакции целиком: строка держит
     * готовые подписи классификатора и сотрудника, а open-in-view
     * выключен.
     */
    @Transactional(readOnly = true)
    public List<StockInventoryRow> findRows(
            InventoryKind kind,
            Long classifierId
    ) {
        return serialRepository
                .findInventorized(
                        kind.getProductType(),
                        classifierId,
                        kind.getCellReady()
                )
                .stream()
                .map(StockInventoryRow::of)
                .toList();
    }

    /**
     * Вносит накопленные в буфере номера на склад.
     *
     * Номер принимается в двух видах: полный (код классификатора +
     * пять цифр серии, как на этикетке) или только серия из пяти цифр.
     * Каждый номер проверяется отдельно: он обязан быть ниже стартового
     * номера ряда, не занят в реестре и не зарезервирован партией
     * прихода. Повтор номера в буфере отклоняется.
     *
     * @param toSgp для приборов у СГП — класть позицию сразу в склад ГП
     * @return сообщение о внесённых номерах
     */
    @Transactional
    public String register(
            StockInventoryForm form,
            InventoryKind kind,
            boolean toSgp,
            AppUser actor
    ) {
        ProductClassifier classifier = requireClassifier(
                form.getClassifierId(), kind
        );

        List<String> rawNumbers = form.getNumbers() == null
                ? List.of()
                : form.getNumbers();

        List<String> trimmed = rawNumbers.stream()
                .filter(item -> item != null && !item.isBlank())
                .map(String::trim)
                .toList();

        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException(
                    "Внесите хотя бы один номер: буфер пуст"
            );
        }

        int start = StartSerialService.resolve(
                classifier, classifierRepository
        );

        int maxSerial = start - 1;

        if (maxSerial < 1) {
            throw new IllegalStateException(
                    "Вносить нечего: у изделия «" + classifier.getCode()
                            + " — " + classifier.getDisplayName()
                            + "» не задан стартовый номер ряда. "
                            + "Задайте его в разделе «Стартовые номера "
                            + "серий» — вносить можно будет до него"
            );
        }

        /*
         * Разбор всех номеров до записи: одно ошибочное значение в
         * буфере отменяет весь список, чтобы диспетчер поправил его
         * целиком, а не гадал, что уже легло на склад.
         */
        Map<Integer, String> parsed = new LinkedHashMap<>();

        for (String raw : trimmed) {
            int serial = parseSerial(raw, classifier);

            if (serial > MAX_SERIAL) {
                throw new IllegalArgumentException(
                        "Номер «" + raw + "» больше допустимого: "
                                + "серия пятизначная"
                );
            }

            if (serial >= start) {
                throw new IllegalArgumentException(
                        "Номер " + format(classifier, serial)
                                + " принадлежит новой программе: ряд "
                                + "начинается со стартового номера "
                                + format(classifier, start)
                                + ", вносить можно только номера до "
                                + format(classifier, maxSerial)
                );
            }

            if (parsed.containsKey(serial)) {
                throw new IllegalArgumentException(
                        "Номер " + format(classifier, serial)
                                + " указан в буфере дважды"
                );
            }

            parsed.put(serial, raw);
        }

        List<Integer> numbers = new ArrayList<>(parsed.keySet());
        numbers.sort(Integer::compareTo);

        assertNumbersFree(classifier, numbers);

        LocalDateTime moment = LocalDateTime.now();
        String baseNote = "Инвентаризация склада: номер предыдущей версии "
                + "программы";

        String extraNote = form.getNote() == null
                || form.getNote().isBlank()
                ? null
                : form.getNote().trim();

        List<ProductSerial> serials = new ArrayList<>(numbers.size());

        for (Integer serial : numbers) {
            ProductSerial item = new ProductSerial();

            item.setProductType(kind.getProductType());
            item.setSerial(serial);
            item.setProductClassifier(classifier);
            item.setStatus(ProductSerialStatus.NEW);
            item.setNote(extraNote == null
                    ? baseNote
                    : baseNote + ". " + extraNote);

            /*
             * Позиция сразу лежит на складе: без отметки приёмки она
             * не попала бы в реестр наличия и комплектование. Ячейка
             * к тому же вносится готовой; подсборка остаётся без
             * отметки готовности — по ней и отличают её от ячейки.
             */
            item.setInventoryAt(moment);
            item.setInventoryBy(actor);
            item.setAcceptedAt(moment);
            item.setAcceptedBy(actor);

            if (kind.isReadyCell()) {
                item.setCellReadyAt(moment);
                item.setCellReadyBy(actor);
            }

            serials.add(item);
        }

        List<ProductSerial> saved = serialRepository.saveAll(serials);

        if (toSgp) {
            for (ProductSerial serial : saved) {
                SgpStockItem item = new SgpStockItem();

                item.setSerialId(serial.getId());
                item.setFullNumber(serial.getFullNumber());
                item.setProductType(serial.getProductType());
                item.setClassifier(classifier);
                item.setStatus(SgpStockStatus.ON_STOCK);
                item.setArrivedAt(moment);
                item.setArrivedBy(actor);

                sgpRepository.save(item);
            }
        }

        journal.recordInventorized(saved, actor, moment);

        String numbersLabel = saved.size() <= 6
                ? saved.stream()
                        .map(ProductSerial::getFullNumber)
                        .reduce((a, b) -> a + ", " + b)
                        .orElse("")
                : format(classifier, numbers.get(0))
                        + " … "
                        + format(classifier, numbers.get(numbers.size() - 1));

        return "Внесено на склад: " + saved.size() + " поз. ("
                + numbersLabel + ")"
                + (toSgp ? ", позиции числятся на складе ГП" : "");
    }

    /**
     * Проверка, что ни один номер буфера ещё не занят.
     *
     * Реестр — главная проверка: внесённый или выпущенный номер
     * повторно не вносится. У ячеек и подсборок дополнительно смотрятся
     * зарезервированные диапазоны партий прихода: номер под печатью
     * ещё не лежит в реестре, но уже занят, и инвентаризация не имеет
     * права его перехватить.
     */
    private void assertNumbersFree(
            ProductClassifier classifier,
            List<Integer> numbers
    ) {
        if (numbers.isEmpty()) {
            return;
        }

        int first = numbers.get(0);
        int last = numbers.get(numbers.size() - 1);

        String numberingKey = SerialNumbering.keyFor(classifier);

        Set<Integer> registryBusy = new LinkedHashSet<>(
                serialRepository.findSerialsInRange(
                        numberingKey, first, last
                )
        );

        Set<Integer> reserved = new LinkedHashSet<>();

        if (classifier.getProductType() == ProductType.CELL) {
            for (CellReceivingBatchRepository.SerialRangeView range
                    : batchRepository.findReservedRanges(
                            classifier.getId())) {

                Integer rangeFirst = range.getFirstSerial();
                Integer rangeLast = range.getLastSerial();

                if (rangeFirst == null || rangeLast == null) {
                    continue;
                }

                for (Integer serial : numbers) {
                    if (serial >= rangeFirst && serial <= rangeLast) {
                        reserved.add(serial);
                    }
                }
            }
        }

        Set<Integer> busy = new LinkedHashSet<>();

        for (Integer serial : numbers) {
            if (registryBusy.contains(serial)) {
                busy.add(serial);
            }
        }

        busy.addAll(reserved);

        if (!busy.isEmpty()) {
            List<Integer> sorted = new ArrayList<>(busy);
            sorted.sort(Integer::compareTo);

            String list = sorted.stream()
                    .limit(12)
                    .map(serial -> format(classifier, serial))
                    .reduce((a, b) -> a + ", " + b)
                    .orElse("");

            if (sorted.size() > 12) {
                list = list + " …";
            }

            throw new IllegalArgumentException(
                    "Номера уже заняты в реестре или зарезервированы "
                            + "партией прихода: " + list
                            + ". Уберите их из буфера"
            );
        }
    }

    /**
     * Классификатор из формы обязан существовать и быть изделием
     * нужного вида: идентификатор приходит из запроса и может быть
     * передан вручную.
     */
    private ProductClassifier requireClassifier(
            Long classifierId,
            InventoryKind kind
    ) {
        if (classifierId == null) {
            throw new IllegalArgumentException(
                    "Изделие не выбрано"
            );
        }

        ProductClassifier classifier = classifierRepository
                .findDetailedById(classifierId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Изделие не найдено"
                ));

        if (classifier.getProductType() != kind.getProductType()) {
            throw new IllegalArgumentException(
                    "Изделие «" + classifier.getCode()
                            + "» не подходит для этого раздела: "
                            + "ожидался вид «"
                            + kind.getProductType().getDisplayName()
                            + "»"
            );
        }

        return classifier;
    }

    /**
     * Разбор введённого номера: полный номер (код классификатора +
     * пять цифр серии) или только серия.
     *
     * Полный номер сверяется с кодом выбранного изделия: внести
     * ячейку другого изделия в форме этого нельзя — иначе номер лёг бы
     * не под тем классификатором.
     */
    private static int parseSerial(String raw, ProductClassifier classifier) {
        String cleaned = raw.replace(" ", "").trim();

        if (cleaned.isEmpty()) {
            throw new IllegalArgumentException(
                    "Пустой номер в буфере"
            );
        }

        String code = classifier.getCode() == null
                ? ""
                : String.valueOf(classifier.getCode()).trim();

        String digits;

        if (cleaned.length() <= 5) {
            digits = cleaned;
        } else if (!code.isEmpty()
                && cleaned.startsWith(code)
                && cleaned.length() == code.length() + 5) {
            digits = cleaned.substring(code.length());
        } else {
            throw new IllegalArgumentException(
                    "Номер «" + raw + "» не подходит: введите серию из "
                            + "пяти цифр или полный номер изделия «"
                            + code + "»"
            );
        }

        for (int i = 0; i < digits.length(); i++) {
            if (!Character.isDigit(digits.charAt(i))) {
                throw new IllegalArgumentException(
                        "Номер «" + raw + "» содержит не цифры"
                );
            }
        }

        int serial = Integer.parseInt(digits);

        if (serial < 1) {
            throw new IllegalArgumentException(
                    "Номер «" + raw + "» должен быть больше нуля"
            );
        }

        return serial;
    }

    private static String format(ProductClassifier classifier, int serial) {
        return (classifier.getCode() == null
                ? "" : String.valueOf(classifier.getCode()))
                + String.format("%05d", serial);
    }
}
