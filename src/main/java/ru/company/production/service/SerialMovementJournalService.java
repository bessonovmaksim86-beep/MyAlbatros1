package ru.company.production.service;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.company.production.entity.*;
import ru.company.production.repository.ProductSerialRepository;
import ru.company.production.repository.SerialMovementEventRepository;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Единая точка записи в журнал перемещений ячейки.
 *
 * Правило «какое событие и с какими реквизитами» живёт здесь, поэтому
 * точка вызова в сервисе-источнике — одна строка и не разъезжается по
 * модулям. Номер пишут строкой fullNumber (годен и для ячеек реестра,
 * и для номеров «всей партией»); serialId заполняют по возможности.
 *
 * Реквизиты состояния (статус реестра, разновидность, изделие) сервис
 * дописывает сам: иначе каждый вызывающий модуль обязан был бы знать,
 * что паспорт читает состояние НА МОМЕНТ события, а не текущие колонки
 * {@code product_serials}, — и обязательно бы где-то ошибся.
 */
@Service
@RequiredArgsConstructor
public class SerialMovementJournalService {

    private final SerialMovementEventRepository journalRepository;

    /*
     * Нужен, чтобы по номеру достать строку реестра: в журнал попадают и
     * номера вне реестра, и резолв обязан завершаться пустым результатом,
     * а не ошибкой.
     */
    private final ProductSerialRepository serialRepository;

    /**
     * Решение БВК по группе брака, проведённое поштучно.
     *
     * Одно попадание в изолятор — одно событие, даже если номер
     * забракован по двум причинам сразу (V64): число циклов брака считают
     * как COUNT(QUARANTINED), и раздувание состава событиями исказило бы
     * его. Поэтому пишут по решению группы, а все её причины складывают
     * в note.
     *
     * Идентификаторы реестра резолвят одной пачкой на всю группу: партия
     * — это сотни номеров, а запрос на каждую ячейку обернулся бы
     * медленным закрытием карточки.
     *
     * @param decision изолятор брака либо возврат поставщику
     * @param reason   причина группы для паспорта
     */
    @Transactional
    public void recordDefectDecision(List<String> fullNumbers,
                                     InputControlDecision decision,
                                     AppUser actor,
                                     LocalDateTime moment,
                                     InputControlDefectGroup defectGroup,
                                     CellReceivingBatch batch,
                                     String reason) {

        if (fullNumbers == null || fullNumbers.isEmpty()) {
            return;
        }

        SerialMovementType type =
                decision == InputControlDecision.RETURN_TO_SUPPLIER
                        ? SerialMovementType.RETURNED_TO_SUPPLIER
                        : SerialMovementType.QUARANTINED;

        Map<String, Long> knownIds = serialIdsOf(fullNumbers);

        for (String fullNumber : fullNumbers) {
            SerialMovementEvent event = newEvent(
                    fullNumber, knownIds.get(fullNumber), type,
                    moment, actor, null, null, defectGroup);

            applyBatchState(event, batch, reason);
            journalRepository.save(event);
        }
    }

    /**
     * Ячейки прошли входной контроль.
     *
     * Отметку ставят поштучно, а карточка закрывается по партии: без
     * этой строки в паспорте ячейки не было бы видно, что контроль она
     * проходила, — отметка живёт в колонках реестра, которые следующее
     * движение перечёркивает.
     */
    @Transactional
    public void recordInputControlPassed(List<ProductSerial> serials,
                                         InputControlType type,
                                         AppUser actor,
                                         LocalDateTime moment) {
        for (ProductSerial serial : serials) {
            SerialMovementEvent event = newEvent(
                    serial.getFullNumber(), serial.getId(),
                    SerialMovementType.INPUT_CONTROL_PASSED,
                    moment, actor, null, null, null);

            event.setInputControlType(type);
            applySerialState(event, serial);

            journalRepository.save(event);
        }
    }

    /**
     * Позиции приняты на склад после БВК.
     *
     * Разновидность ставят явно, а не выводят из колонки реестра:
     * событие пишут сразу после отметки приёмки, а её bulk-UPDATE
     * очищает контекст, и в загруженной строке колонка ещё старая.
     *
     * С V75 смысл события — «позиция легла на склад», и она остаётся
     * ПОДСБОРКОЙ: в ячейку её переводит отдельная отметка готовности
     * (см. {@link #recordCellReady}). Паспорт показывает оба шага
     * раздельно, иначе кладовщик не отличил бы «привезли» от «можно
     * брать в комплектование».
     */
    @Transactional
    public void recordAccepted(List<ProductSerial> serials,
                               AppUser actor,
                               LocalDateTime moment) {
        for (ProductSerial serial : serials) {
            SerialMovementEvent event = newEvent(
                    serial.getFullNumber(), serial.getId(),
                    SerialMovementType.ACCEPTED,
                    moment, actor, null, null, null);

            applySerialState(event, serial);
            event.setCellKind(QuarantineCellKind.SUBASSEMBLY);

            journalRepository.save(event);
        }
    }

    /**
     * Приборы приняты складом полуфабрикатов (раздел «Приборы»).
     *
     * Отличается от {@link #recordAccepted}: та отметка кладёт на
     * склад ячейку или подсборку, эта — готовый ПРИБОР, собранный
     * цехом из ячеек и принятый складом целиком. Разновидность у
     * события пустая: прибор не ячейка и не подсборка, и ставить ему
     * одну из них значило бы соврать в паспорте — колонку «Вид» читают
     * только ячейки.
     */
    @Transactional
    public void recordDeviceAccepted(List<ProductSerial> devices,
                                     AppUser actor,
                                     LocalDateTime moment) {
        for (ProductSerial device : devices) {
            SerialMovementEvent event = newEvent(
                    device.getFullNumber(), device.getId(),
                    SerialMovementType.ACCEPTED,
                    moment, actor, null, null, null);

            applySerialState(event, device);
            /*
             * Разновидность снимают: applySerialState вывел бы её по
             * отметке готовности ячейки, а у прибора её нет.
             */
            event.setCellKind(null);

            journalRepository.save(event);
        }
    }

    /**
     * Ячейки отмечены готовыми ячейками (V75).
     *
     * Отличие от ACCEPTED: та отметка кладёт позицию на склад, но
     * изделие остаётся подсборкой, пока кладовщик не подтвердит его
     * готовность. Без отдельного события паспорт не показывал бы,
     * когда именно подсборка стала ячейкой — а именно этот момент
     * открывает ей путь в комплектование.
     */
    @Transactional
    public void recordCellReady(List<ProductSerial> serials,
                                AppUser actor,
                                LocalDateTime moment) {
        for (ProductSerial serial : serials) {
            SerialMovementEvent event = newEvent(
                    serial.getFullNumber(), serial.getId(),
                    SerialMovementType.CELL_READY,
                    moment, actor, null, null, null);

            applySerialState(event, serial);
            /*
             * Разновидность ставят явно: bulk-UPDATE готовности уже
             * очищал контекст, и в загруженной строке колонка ещё
             * старая — applySerialState записал бы SUBASSEMBLY.
             */
            event.setCellKind(QuarantineCellKind.CELL);
            journalRepository.save(event);
        }
    }

    /**
     * Позиции приняты складом из изолятора брака.
     *
     * Отличается от {@link #recordAccepted}: приёмка из изолятора —
     * продолжение той же проводки перемещения, и паспорт обязан
     * показать оба шага одной цепочкой. Поэтому событие несёт ссылку
     * на строку перемещения, группу брака и причину, по которой ячейку
     * вынесли из изолятора: без них «Принята на склад» висела бы
     * отдельно от «Передана со склада изолятора», и читателю паспорта
     * нечем было бы связать их в один маршрут.
     *
     * Разновидность задаёт вызывающий код, а не реестр: bulk-UPDATE
     * приёмки уже очистил контекст, и в загруженной строке колонка
     * готовности ещё старая.
     *
     * @param serials      принятые серийные номера
     * @param transfers    строки перемещения каждого номера — источник
     *                     причины и группы брака
     * @param cellReady    принятые позиции стали готовыми ячейками
     * @param actor        кладовщик, проведший приёмку
     * @param moment       момент приёмки
     */
    @Transactional
    public void recordAcceptedFromQuarantine(List<ProductSerial> serials,
                                             Map<String, QuarantineTransfer> transfers,
                                             boolean cellReady,
                                             AppUser actor,
                                             LocalDateTime moment) {

        QuarantineCellKind kind = cellReady
                ? QuarantineCellKind.CELL
                : QuarantineCellKind.SUBASSEMBLY;

        for (ProductSerial serial : serials) {

            QuarantineTransfer transfer =
                    transfers.get(serial.getFullNumber());

            SerialMovementEvent event = newEvent(
                    serial.getFullNumber(), serial.getId(),
                    SerialMovementType.ACCEPTED,
                    moment, actor, null, null,
                    transfer == null ? null : transfer.getDefectGroup());

            applySerialState(event, serial);
            event.setCellKind(kind);
            event.setQuarantineTransfer(transfer);
            event.setNote(acceptanceNote(transfer));

            journalRepository.save(event);
        }
    }

    private static String acceptanceNote(QuarantineTransfer transfer) {

        if (transfer == null) {
            return null;
        }

        String reason = transfer.getReason();

        if (reason == null || reason.isBlank()) {
            return null;
        }

        return "Перемещена из изолятора брака: " + reason;
    }

    /** Ячейки оприходованы складом по приходному ордеру. */
    @Transactional
    public void recordReceived(List<ProductSerial> serials,
                               CellReceivingBatch batch,
                               AppUser actor,
                               LocalDateTime moment) {
        for (ProductSerial serial : serials) {
            SerialMovementEvent event = newEvent(
                    serial.getFullNumber(), serial.getId(),
                    SerialMovementType.RECEIVED,
                    moment, actor, null, null, null);

            applySerialState(event, serial);
            event.setReceivingBatch(batch);
            event.setCellKind(QuarantineCellKind.ofAccepted(false));

            journalRepository.save(event);
        }
    }

    /** Номер выдан выпуском производства. */
    @Transactional
    public void recordIssued(List<ProductSerial> serials,
                             ProductionOrder order,
                             AppUser actor,
                             LocalDateTime moment) {
        for (ProductSerial serial : serials) {
            SerialMovementEvent event = newEvent(
                    serial.getFullNumber(), serial.getId(),
                    SerialMovementType.ISSUED,
                    moment, actor, null, null, null);

            applySerialState(event, serial);
            event.setProductionOrder(order);
            event.setCellKind(QuarantineCellKind.CELL);

            journalRepository.save(event);
        }
    }

    /**
     * Выпуск, выдавший номера, отменён: номера освобождены.
     *
     * Без строки паспорт показал бы выпуск, которого больше нет, а
     * освобождение номера осталось бы необъяснённым.
     */
    @Transactional
    public void recordReleaseCancelled(List<ProductSerial> serials,
                                       ProductionOrder order,
                                       AppUser actor,
                                       LocalDateTime moment) {
        for (ProductSerial serial : serials) {
            SerialMovementEvent event = newEvent(
                    serial.getFullNumber(), serial.getId(),
                    SerialMovementType.RELEASE_CANCELLED,
                    moment, actor, null, null, null);

            applySerialState(event, serial);
            event.setProductionOrder(order);
            event.setSerialStatus(ProductSerialStatus.NEW);

            journalRepository.save(event);
        }
    }

    /**
     * Ячейки перемещены из изолятора брака на склад СПФ.
     *
     * Записывается контролёром БВК при перемещении: по журналу видно,
     * что ячейка покинула изолятор не в ремонт и не к поставщику, а
     * ушла на приёмку складу полуфабрикатов.
     *
     * Проводка несёт разновидность, изделие, партию и причину, которые
     * контролёр видел в изоляторе, и паспорт обязан показать именно их,
     * а не то, чем ячейка стала после приёмки складом.
     */
    @Transactional
    public void recordTransferredToWarehouse(List<QuarantineTransfer> transfers,
                                             AppUser actor,
                                             LocalDateTime moment) {
        for (QuarantineTransfer transfer : transfers) {
            SerialMovementEvent event = newEvent(
                    transfer.getFullNumber(),
                    serialIdOf(transfer.getFullNumber()),
                    SerialMovementType.TRANSFERRED_TO_WAREHOUSE,
                    moment, actor, null, null, transfer.getDefectGroup());

            event.setCellKind(transfer.getCellKind());
            event.setProductClassifier(transfer.getProductClassifier());
            event.setReceivingBatch(transfer.getReceivingBatch());
            event.setQuarantineTransfer(transfer);
            event.setNote(truncate(transfer.getReason(), 500));

            journalRepository.save(event);
        }
    }

    /**
     * Склад вернул ячейки в изолятор брака.
     *
     * Строку перемещения удаляют, и без этой отметки возврат выглядел бы
     * как исчезновение ячейки из изолятора: по журналу нельзя было бы
     * понять, что ячейка никуда не уходила.
     */
    @Transactional
    public void recordReturnedToQuarantine(List<QuarantineTransfer> transfers,
                                           AppUser actor,
                                           LocalDateTime moment) {
        for (QuarantineTransfer transfer : transfers) {
            SerialMovementEvent event = newEvent(
                    transfer.getFullNumber(),
                    serialIdOf(transfer.getFullNumber()),
                    SerialMovementType.RETURNED_TO_QUARANTINE,
                    moment, actor, null, null, transfer.getDefectGroup());

            event.setCellKind(transfer.getCellKind());
            event.setProductClassifier(transfer.getProductClassifier());
            event.setReceivingBatch(transfer.getReceivingBatch());
            event.setNote(truncate(transfer.getReason(), 500));

            journalRepository.save(event);
        }
    }

    /**
     * Брак по заявке на отбраковку не подтверждён: ячейку возвращают
     * со склада полуфабрикатов.
     *
     * Записывает событие перемещения на склад. Отличие от
     * {@link #recordQuarantinedByRequest} — тип события и направление
     * движения: ячейка не уходит в изолятор, а остаётся в производстве.
     */
    @Transactional
    public void recordRejectedDefect(String fullNumber,
                                     QuarantineCellKind cellKind,
                                     ProductSerialStatus serialStatus,
                                     ProductClassifier classifier,
                                     CellReceivingBatch batch,
                                     AppUser actor,
                                     LocalDateTime moment,
                                     String reason) {

        SerialMovementEvent event = newEvent(
                fullNumber, serialIdOf(fullNumber),
                SerialMovementType.TRANSFERRED_TO_WAREHOUSE,
                moment, actor, null, null, null);

        event.setCellKind(cellKind);
        event.setSerialStatus(serialStatus);
        event.setProductClassifier(classifier);
        event.setReceivingBatch(batch);
        event.setNote(truncate(reason, 500));

        journalRepository.save(event);
    }

    /**
     * Оформлена заявка на отбраковку (V89).
     *
     * Отличается от {@link #recordQuarantinedByRequest}: та строка —
     * итог решения бюро, эта — намерение заявителя. Между ними номер
     * числится там же, где лежал, и паспорт обязан показать оба шага
     * раздельно: иначе строка изолятора выглядела бы браком, который
     * контролёр выдумал сам, а не тем, что затребовал цех.
     *
     * Заказ передаётся параметром, а не вычисляется здесь: заявка цеха
     * знает ЗНП из матрицы комплектования, заявка бюро — не знает
     * ничего, и выдумывать основание журналу незачем.
     *
     * @param order заказ-комплектующий, из которого забраковали номер;
     *              для заявки бюро — {@code null}
     */
    @Transactional
    public void recordScrapRequested(String fullNumber,
                                     QuarantineCellKind cellKind,
                                     ProductSerialStatus serialStatus,
                                     ProductClassifier classifier,
                                     CellReceivingBatch batch,
                                     ProductionOrder order,
                                     AppUser actor,
                                     LocalDateTime moment,
                                     String reason) {

        SerialMovementEvent event = newEvent(
                fullNumber, serialIdOf(fullNumber),
                SerialMovementType.SCRAP_REQUESTED,
                moment, actor, null, order, null);

        event.setCellKind(cellKind);
        event.setSerialStatus(serialStatus);
        event.setProductClassifier(classifier);
        event.setReceivingBatch(batch);
        event.setNote(truncate(reason, 500));

        journalRepository.save(event);
    }

    /**
     * Ячейку отбраковали по заявке, которую согласовало бюро.
     *
     * Отличается от {@link #recordDefectDecision}: то событие — итог
     * входного контроля партии и обязано иметь группу брака, а здесь
     * ячейку бракуют поштучно прямо из цеха, и группы брака у неё нет.
     * Причина живёт в note, а разновидность и изделие берут из заявки —
     * паспорт обязан показать ту стадию, на которой номер забраковали.
     */
    @Transactional
    public void recordQuarantinedByRequest(String fullNumber,
                                           QuarantineCellKind cellKind,
                                           ProductSerialStatus serialStatus,
                                           ProductClassifier classifier,
                                           CellReceivingBatch batch,
                                           AppUser actor,
                                           LocalDateTime moment,
                                           String reason) {

        SerialMovementEvent event = newEvent(
                fullNumber, serialIdOf(fullNumber),
                SerialMovementType.QUARANTINED,
                moment, actor, null, null, null);

        event.setCellKind(cellKind);
        event.setSerialStatus(serialStatus);
        event.setProductClassifier(classifier);
        event.setReceivingBatch(batch);
        event.setNote(truncate(reason, 500));

        journalRepository.save(event);
    }

    /** Ячейки включены в ремонтный ЗНП (состав — из строк заказа). */
    @Transactional
    public void recordRepairOrdered(RepairOrder order) {
        LocalDateTime moment = LocalDateTime.now();

        for (RepairOrderItem item : order.getItems()) {
            SerialMovementEvent event = newEvent(
                    item.getFullNumber(), serialIdOf(item.getFullNumber()),
                    SerialMovementType.REPAIR_ORDERED,
                    moment, order.getCreatedBy(), order, null,
                    item.getDefectGroup());

            applyItemState(event, item);
            journalRepository.save(event);
        }
    }

    /** Ремонт принят (пара к REPAIR_ORDERED — срок ремонта). */
    @Transactional
    public void recordRepairDone(RepairOrder order) {
        LocalDateTime moment = LocalDateTime.now();

        for (RepairOrderItem item : order.getItems()) {
            SerialMovementEvent event = newEvent(
                    item.getFullNumber(), serialIdOf(item.getFullNumber()),
                    SerialMovementType.REPAIR_DONE,
                    moment, order.getCreatedBy(), order, null, null);

            applyItemState(event, item);
            journalRepository.save(event);
        }
    }

    /**
     * Ремонтный ЗНП отменён: ячейки вернулись в изолятор.
     *
     * Пара к REPAIR_ORDERED. Без неё номер навсегда числился бы «включён
     * в ЗНП», и по журналу нельзя было бы отличить отремонтированную
     * ячейку от той, чей заказ сняли.
     */
    @Transactional
    public void recordRepairCancelled(RepairOrder order) {
        LocalDateTime moment = LocalDateTime.now();

        for (RepairOrderItem item : order.getItems()) {
            SerialMovementEvent event = newEvent(
                    item.getFullNumber(), serialIdOf(item.getFullNumber()),
                    SerialMovementType.REPAIR_CANCELLED,
                    moment, order.getCreatedBy(), order, null,
                    item.getDefectGroup());

            applyItemState(event, item);
            journalRepository.save(event);
        }
    }

    /**
     * Ячейки взяты из изолятора в ремонтный заказ-комплектующий.
     *
     * Заказ кладётся в свободную колонку production_order_id (V42): у
     * события уже есть ремонтный заказ службы качества, и смешивать их
     * в одной колонке нельзя — «заказ на ремонт» и «заказ-комплектующий
     * на производство» разные документы, а по журналу нужно различать,
     * кто именно забрал ячейку.
     *
     * Момент передаётся параметром, а не берётся здесь: проводка
     * состава и журнала обязана нести одну и ту же дату, иначе в
     * карточке ячейки комплектование и её строка в заказе
     * разошлись бы по времени.
     */
    @Transactional
    public void recordKittedToRepairZnp(List<RepairKittingItem> items,
                                        ProductionOrder order,
                                        AppUser actor,
                                        LocalDateTime moment) {
        for (RepairKittingItem item : items) {
            SerialMovementEvent event = newEvent(
                    item.getFullNumber(), serialIdOf(item.getFullNumber()),
                    SerialMovementType.KITTED_TO_REPAIR_ZNP,
                    moment, actor, null, null, null);

            event.setProductionOrder(order);

            journalRepository.save(event);
        }
    }

    /**
     * Ячейки внесены в ЗНП (склад полуфабрикатов).
     *
     * Обратное к ACCEPTED: ячейка уходит со склада в производство.
     * Заказ-комплектующий (V20) кладётся в колонку production_order_id,
     * чтобы по журналу можно было понять, в какой именно заказ ушла
     * ячейка.
     */
    @Transactional
    public void recordInProduction(List<ProductSerial> serials,
                                   ProductionOrder order,
                                   AppUser actor) {
        for (ProductSerial serial : serials) {
            SerialMovementEvent event = newEvent(
                    serial.getFullNumber(), serial.getId(),
                    SerialMovementType.IN_PRODUCTION,
                    LocalDateTime.now(), actor, null, null, null);

            event.setProductionOrder(order);
            applySerialState(event, serial);

            journalRepository.save(event);
        }
    }

    /**
     * Ячейка привязана к конкретному прибору (V94).
     *
     * Пара к {@link #recordInProduction}: то событие ставит выпуск,
     * когда номер входит в заказ-комплектующий, это — цех, когда
     * исполнитель вложил ячейку в конкретное изделие. Без него паспорт
     * обрывался на выпуске: по хронологии нельзя было узнать, в какой
     * прибор вошла ячейка и когда её вложили.
     *
     * Прибор попадает в note, а заказ-комплектующий — в колонку
     * основания: документная колонка паспорта уже печатает заказ, и
     * прибору остаётся подпись в причине, где читатель и ищет ответ
     * на вопрос «куда именно вошла ячейка».
     */
    @Transactional
    public void recordEnteredInstrument(ProductSerial cell,
                                        ProductSerial device,
                                        ProductionOrder order,
                                        AppUser actor,
                                        LocalDateTime moment) {

        SerialMovementEvent event = newEvent(
                cell.getFullNumber(), cell.getId(),
                SerialMovementType.ENTERED_INSTRUMENT,
                moment, actor, null, order, null);

        applySerialState(event, cell);
        event.setNote(truncate(
                "Вошла в прибор «" + device.getFullNumber() + "»", 500));

        journalRepository.save(event);
    }

    /**
     * Система собрана на операции привязки (V106).
     *
     * Ставится на саму систему в момент рождения номера
     * (см. SystemBirthService): до привязки прибора системы в реестре
     * нет вовсе, и без этой строки паспорт начинался бы с первой
     * цеховой операции — по хронологии нельзя было бы узнать, кто и
     * когда собрал изделие.
     *
     * Донор серии попадает в note: читателю паспорта важно не только
     * «система появилась», но и «номер 300755555 — от прибора
     * 200155555».
     */
    @Transactional
    public void recordSystemCreated(ProductSerial system,
                                    ProductSerial device,
                                    ProductionOrder order,
                                    AppUser actor,
                                    LocalDateTime moment) {

        SerialMovementEvent event = newEvent(
                system.getFullNumber(), system.getId(),
                SerialMovementType.SYSTEM_CREATED,
                moment, actor, null, order, null);

        applySerialState(event, system);
        event.setNote(truncate(device == null
                ? "Собрана без прибора"
                : "Собрана с прибором «" + device.getFullNumber() + "»", 500));

        journalRepository.save(event);
    }

    /**
     * Датчик или прибор вошёл в систему (V106).
     *
     * Пара к {@link #recordEnteredInstrument}: тот тип пишет вход
     * ячейки в прибор, этот — вход составной части в систему. Раздельно
     * потому, что состав различается проверками: у прибора он задан
     * классификатором ячейки, у системы — родом датчика и количеством
     * из {@code system_components} (V11).
     *
     * Система называется номером, а не идентификатором: исполнитель
     * ищет в паспорте глазами ответ «куда делся датчик», и номер
     * читается быстрее, чем внутренняя ссылка.
     */
    @Transactional
    public void recordEnteredSystem(ProductSerial part,
                                    ProductSerial system,
                                    ProductionOrder order,
                                    AppUser actor,
                                    LocalDateTime moment) {

        SerialMovementEvent event = newEvent(
                part.getFullNumber(), part.getId(),
                SerialMovementType.ENTERED_SYSTEM,
                moment, actor, null, order, null);

        applySerialState(event, part);
        event.setNote(truncate(
                "Вошёл в систему «" + system.getFullNumber() + "»", 500));

        journalRepository.save(event);
    }

    /**
     * Позиции переданы со склада в другое подразделение (V81).
     *
     * Записывает склад в момент, когда вносит позицию в заказ чужого
     * подразделения. Разновидность и изделие берут из самой строки
     * передачи: они зафиксированы на момент перемещения и не должны
     * «плыть», когда позицию тем временем отметят готовой ячейкой.
     *
     * Ссылка на строку передачи обязательна: без неё паспортом нельзя
     * показать, кому именно ушла позиция и подтвердил ли её получатель.
     */
    @Transactional
    public void recordUnitTransferred(List<UnitHandover> handovers,
                                      AppUser actor,
                                      LocalDateTime moment) {
        for (UnitHandover handover : handovers) {
            SerialMovementEvent event = newEvent(
                    handover.getFullNumber(),
                    handover.getSerial() == null
                            ? serialIdOf(handover.getFullNumber())
                            : handover.getSerial().getId(),
                    SerialMovementType.UNIT_TRANSFERRED,
                    moment, actor, null, handover.getToOrder(), null);

            event.setCellKind(handover.getCellKind());
            event.setProductClassifier(handover.getClassifier());
            event.setUnitHandover(handover);
            event.setNote(truncate(
                    "Передана подразделению «" + unitNameOf(handover) + "»", 500));

            journalRepository.save(event);
        }
    }

    /**
     * Получатель подтвердил, что позиция у него (V81).
     *
     * Событие закрывает переход: с этой минуты позиция перестаёт
     * числиться на складе. Подпись держит руководитель цеха, а не
     * кладовщик, — отвечать за получение должен тот, кто принял.
     */
    @Transactional
    public void recordUnitAccepted(UnitHandover handover,
                                   AppUser actor,
                                   LocalDateTime moment) {

        SerialMovementEvent event = newEvent(
                handover.getFullNumber(),
                handover.getSerial() == null
                        ? serialIdOf(handover.getFullNumber())
                        : handover.getSerial().getId(),
                SerialMovementType.UNIT_ACCEPTED,
                moment, actor, null, handover.getToOrder(), null);

        event.setCellKind(handover.getCellKind());
        event.setProductClassifier(handover.getClassifier());
        event.setUnitHandover(handover);
        event.setNote(truncate(
                "Принята подразделением «" + unitNameOf(handover) + "»", 500));

        journalRepository.save(event);
    }

    /**
     * Цеховая операция проведена по экземпляру изделия (V87).
     *
     * Проведение живёт в строке графика ({@code completed_at}), а не в
     * журнале, и до этого события паспорт обрывался на последнем
     * ПЕРЕМЕЩЕНИИ: ячейку распределили, исполнитель провёл монтаж — а в
     * хронологии пусто, потому что номер физически никуда не переезжал.
     *
     * Подпись события собирает вызывающий код: только он знает, чем
     * была работа (наименование операции) и ради какого основания
     * (выпуск либо заказ покупателя). В журнале отдельной колонки под
     * справочник операций нет, а заводить её ради одной подписи
     * значило бы дублировать {@code operations}, который и так остаётся
     * единственным источником наименований.
     *
     * Номер передаётся разрешённым, а не вычисляется здесь: экземпляр
     * строки графика сопоставляется с серийником только в разделе
     * распределения (по составу выпуска либо по порядку внесения
     * ячейки), и перенос этого правила в журнал завёл бы второй
     * источник правды. Номера ещё нет (выпуск не создан, склад не внёс
     * ячейку) — вызывающий код не зовёт метод вовсе.
     */
    @Transactional
    public void recordOperationCompleted(String fullNumber,
                                         Long serialId,
                                         ProductionOrder order,
                                         String note,
                                         AppUser actor,
                                         LocalDateTime moment) {

        SerialMovementEvent event = newEvent(
                fullNumber, serialId,
                SerialMovementType.OPERATION_COMPLETED,
                moment, actor, null, order, null);

        /*
         * Состояние копируют по строке реестра: номер вне реестра здесь
         * невозможен (серийник уже разрезили), но удалённый параллельно
         * выпуск обязан провести событие, а не оборвать его.
         */
        if (serialId != null) {
            serialRepository.findById(serialId)
                    .ifPresent(serial -> applySerialState(event, serial));
        }

        event.setNote(truncate(note, 500));

        journalRepository.save(event);
    }

    /**
     * Получатель отказался от позиции: она вернулась на склад (V81).
     *
     * Причина попадает в note: без неё возврат выглядел бы как
     * двукратная выдача одной и той же позиции.
     */
    @Transactional
    public void recordUnitRejected(UnitHandover handover,
                                   AppUser actor,
                                   LocalDateTime moment,
                                   String reason) {

        SerialMovementEvent event = newEvent(
                handover.getFullNumber(),
                handover.getSerial() == null
                        ? serialIdOf(handover.getFullNumber())
                        : handover.getSerial().getId(),
                SerialMovementType.UNIT_REJECTED,
                moment, actor, null, handover.getToOrder(), null);

        event.setCellKind(handover.getCellKind());
        event.setProductClassifier(handover.getClassifier());
        event.setUnitHandover(handover);

        String note = "Возвращена складу: "
                + (reason == null || reason.isBlank() ? "без причины" : reason.trim());
        event.setNote(truncate(note, 500));

        journalRepository.save(event);
    }

    /**
     * Возврат с контроля БТК на доработку.
     *
     * БТК возвращает проведённую работу цеху — проведение остаётся,
     * но в паспорте обязана появиться строка: без неё многократная
     * переделка одного изделия выглядела бы сбоем проведения, а не
     * серией возвратов с разными причинами.
     *
     * Вызывается из {@link ru.company.production.service.ControlReturnService}
     * на каждую строку экземпляра, чтобы каждая работа цеха получила
     * свою запись — не только на контролёре.
     *
     * Повторный возврат пишется отдельной строкой: тип один, но
     * причина и момент свои, и паспортом различают первую переделку и
     * каждую последующую.
     *
     * @param fullNumber номер изделия
     * @param serialId   строка реестра (может быть null)
     * @param reason     причина возврата — читается в паспорте
     * @param actor      контролёр БТК
     * @param moment     момент возврата
     */
    @Transactional
    public void recordReturnedToRework(String fullNumber,
                                       Long serialId,
                                       String reason,
                                       AppUser actor,
                                       LocalDateTime moment) {

        SerialMovementEvent event = newEvent(
                fullNumber, serialId,
                SerialMovementType.RETURNED_TO_REWORK,
                moment, actor, null, null, null);

        /*
         * Состояние копируют по строке реестра: у возврата с контроля
         * номер всегда из реестра, но удалённый параллельно выпуск
         * обязан провести событие, а не оборвать его.
         */
        if (serialId != null) {
            serialRepository.findById(serialId)
                    .ifPresent(serial -> applySerialState(event, serial));
        }

        event.setNote(truncate(reason, 500));
        journalRepository.save(event);
    }

    /** Наименование подразделения-получателя: связь ленивая. */
    private static String unitNameOf(UnitHandover handover) {
        if (handover.getToUnit() == null || handover.getToUnit().getName() == null) {
            return "—";
        }

        return handover.getToUnit().getName();
    }

    /**
     * Позиции перемещены со склада полуфабрикатов на склад ГП.
     *
     * От {@link #recordAccepted} событие отличается тем, что позицию
     * перекладывают между складами, а не принимают из производства: без
     * этой строки паспорт изделия обрывался на приёмке склада
     * полуфабрикатов, и по журналу нельзя было узнать, что номер вообще
     * побывал на складе готовой продукции.
     *
     * Разновидность снимается: на СГП лежат приборы, ячейки, датчики и
     * системы, а колонку «Вид» читают только ячейки — ставить прибору
     * «ячейку» значило бы соврать в паспорте.
     */
    @Transactional
    public void recordMovedToSgp(List<ProductSerial> serials,
                                 AppUser actor,
                                 LocalDateTime moment) {
        for (ProductSerial serial : serials) {
            SerialMovementEvent event = newEvent(
                    serial.getFullNumber(), serial.getId(),
                    SerialMovementType.MOVED_TO_SGP,
                    moment, actor, null, null, null);

            applySerialState(event, serial);
            event.setCellKind(null);

            journalRepository.save(event);
        }
    }

    /**
     * Позиции выданы со склада ГП в состав заказ-наряда покупателя.
     *
     * Пара к {@link #recordMovedToSgp}: та строка говорит «лежит на СГП»,
     * эта — «ушла в заказ покупателя». Раздельно потому, что у ухода с СГП
     * два назначения с разными проверками, и паспортом обязан быть виден
     * конкретный.
     */
    @Transactional
    public void recordIssuedToOrder(List<ProductSerial> serials,
                                    AppUser actor,
                                    LocalDateTime moment) {
        for (ProductSerial serial : serials) {
            SerialMovementEvent event = newEvent(
                    serial.getFullNumber(), serial.getId(),
                    SerialMovementType.ISSUED_TO_ORDER,
                    moment, actor, null, null, null);

            applySerialState(event, serial);
            event.setCellKind(null);

            journalRepository.save(event);
        }
    }

    /**
     * Приборы выданы со склада ГП под систему (комплектование).
     *
     * От {@link #recordIssuedToOrder} отличается назначением: позицию берут
     * не для отгрузки, а для сборки системы, и дальше номер обязан
     * подтверждаться начальником цеха настройки.
     */
    @Transactional
    public void recordIssuedToSystem(List<ProductSerial> serials,
                                     AppUser actor,
                                     LocalDateTime moment) {
        for (ProductSerial serial : serials) {
            SerialMovementEvent event = newEvent(
                    serial.getFullNumber(), serial.getId(),
                    SerialMovementType.ISSUED_TO_SYSTEM,
                    moment, actor, null, null, null);

            applySerialState(event, serial);
            event.setCellKind(null);

            journalRepository.save(event);
        }
    }

    /**
     * Выдача со склада ГП отменена — позиция вернулась на склад.
     *
     * Писается и на возврат из состава заказ-наряда, и на отзыв выдачи под
     * систему: строку выдачи не переписывают, и без этого события паспорт
     * показал бы номер ушедшим в заказ (или выданным под систему), хотя склад
     * уже снял выдачу.
     */
    @Transactional
    public void recordSgpIssueCancelled(List<ProductSerial> serials,
                                        AppUser actor,
                                        LocalDateTime moment) {
        for (ProductSerial serial : serials) {
            SerialMovementEvent event = newEvent(
                    serial.getFullNumber(), serial.getId(),
                    SerialMovementType.SGP_ISSUE_CANCELLED,
                    moment, actor, null, null, null);

            applySerialState(event, serial);
            event.setCellKind(null);

            journalRepository.save(event);
        }
    }

    /**
     * Номера внесены при инвентаризации склада (V133).
     *
     * Номер выдан предыдущей версией программы и перенесён на полку
     * без прихода и приёмки: отдельный тип отличает такую позицию от
     * оприходованной по ордеру, и паспорт не показывает ей
     * несуществующий входной контроль.
     *
     * Разновидность «ячейка/подсборка» осмысленна только для ячеек:
     * у прибора её нет, и ставить ему «подсборку» значило бы соврать
     * в паспорте — тот же приём, что у перемещения на СГП.
     */
    @Transactional
    public void recordInventorized(List<ProductSerial> serials,
                                   AppUser actor,
                                   LocalDateTime moment) {
        for (ProductSerial serial : serials) {
            SerialMovementEvent event = newEvent(
                    serial.getFullNumber(), serial.getId(),
                    SerialMovementType.INVENTORIZED,
                    moment, actor, null, null, null);

            applySerialState(event, serial);

            if (serial.getProductType() != ProductType.CELL) {
                event.setCellKind(null);
            }

            journalRepository.save(event);
        }
    }

    /** Хронология номера (карточка/отчёт). */
    @Transactional(readOnly = true)
    public List<SerialMovementEvent> historyOf(String fullNumber) {
        return journalRepository.findByFullNumberOrderByOccurredAtAsc(fullNumber);
    }

    /** Сколько раз номер падал в изолятор брака — «циклы брака». */
    @Transactional(readOnly = true)
    public long quarantineCycles(String fullNumber) {
        return journalRepository.countByFullNumberAndEventType(
                fullNumber, SerialMovementType.QUARANTINED);
    }

    private static SerialMovementEvent newEvent(
            String fullNumber,
            Long serialId,
            SerialMovementType type,
            LocalDateTime moment,
            AppUser actor,
            RepairOrder repairOrder,
            ProductionOrder productionOrder,
            InputControlDefectGroup defectGroup) {

        SerialMovementEvent event = new SerialMovementEvent();
        event.setFullNumber(fullNumber);
        event.setSerialId(serialId);
        event.setEventType(type);
        event.setOccurredAt(moment);
        event.setActor(actor);
        event.setRepairOrder(repairOrder);
        event.setProductionOrder(productionOrder);
        event.setDefectGroup(defectGroup);

        return event;
    }

    /**
     * Состояние ячейки на момент события — по строке реестра.
     *
     * Статус и изделие копируют, а не читают по ссылке в паспорте:
     * {@code product_serials} перечёркивает следующее движение.
     * Разновидность выводят по отметке готовности ячейки (V75):
     * принятая партия — подсборка, пока не отмечена готовой ячейкой.
     */
    private static void applySerialState(SerialMovementEvent event,
                                         ProductSerial serial) {

        event.setSerialStatus(serial.getStatus());
        event.setProductClassifier(serial.getProductClassifier());
        event.setReceivingBatch(serial.getReceivingBatch());
        event.setCellKind(QuarantineCellKind.ofCellReady(serial.isCellReady()));
    }

    /**
     * Состояние ячейки по партии прихода — для номеров вне реестра.
     *
     * Строки реестра может не быть: в изолятор попадают номера «всей
     * партией» ещё до оприходования, и событие обязан сохранить и для
     * них. Статус реестра тогда остаётся пустым — его просто нет.
     */
    private static void applyBatchState(SerialMovementEvent event,
                                        CellReceivingBatch batch,
                                        String reason) {

        if (batch != null) {
            event.setProductClassifier(batch.getCellClassifier());
            event.setReceivingBatch(batch);
            event.setCellKind(
                    QuarantineCellKind.ofCellReady(batch.getCellReadyAt() != null));
        }

        event.setNote(truncate(reason, 500));
    }

    /**
     * Состояние ячейки по строке ремонтного заказа.
     *
     * Строка ЗНП держит изделие и разновидность, скопированные на момент
     * оформления заказа, — они и есть состояние ячейки на дату события.
     */
    private void applyItemState(SerialMovementEvent event,
                                RepairOrderItem item) {

        event.setProductClassifier(item.getProductClassifier());
        event.setCellKind(item.getCellKind());

        CellReceivingBatch batch = batchOf(item.getDefectGroup());

        if (batch != null) {
            event.setReceivingBatch(batch);
        }
    }

    /**
     * Строка реестра по полному номеру, если номер в него внесён.
     *
     * Отсутствие строки — обычный случай (номера «всей партией»), а не
     * ошибка, поэтому событие сохраняет и заполняет идентификатор по
     * возможности.
     */
    private Long serialIdOf(String fullNumber) {
        return serialRepository.findDetailsByFullNumbers(List.of(fullNumber))
                .stream()
                .map(ProductSerial::getId)
                .findFirst()
                .orElse(null);
    }

    /**
     * Идентификаторы реестра пачкой: номер → id строки.
     *
     * Номера вне реестра в отклик не попадают вовсе, и вызывающий код
     * пишет событие с пустым serialId — обычный случай для «всей партии»
     * из прихода, ещё не оприходованной поштучно.
     */
    private Map<String, Long> serialIdsOf(List<String> fullNumbers) {

        Map<String, Long> ids = new LinkedHashMap<>();

        serialRepository.findDetailsByFullNumbers(fullNumbers)
                .forEach(serial -> ids.put(serial.getFullNumber(), serial.getId()));

        return ids;
    }

    /** Партия группы брака: связь ленивая, читается внутри транзакции. */
    private static CellReceivingBatch batchOf(InputControlDefectGroup group) {
        if (group == null || group.getCard() == null) {
            return null;
        }

        return group.getCard().getBatch();
    }

    private static String truncate(String value, int maxLength) {
        if (value == null) {
            return null;
        }

        String trimmed = value.trim();

        return trimmed.length() <= maxLength
                ? trimmed
                : trimmed.substring(0, maxLength);
    }
}
