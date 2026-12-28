package ru.company.production.service;

import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.company.production.dto.DeletionGroup;
import ru.company.production.dto.DeletionGroupKind;
import ru.company.production.dto.DeletionPreview;
import ru.company.production.dto.DeletionWarning;
import ru.company.production.dto.DeletionWarningLevel;
import ru.company.production.entity.AdminDeletion;
import ru.company.production.entity.AppUser;
import ru.company.production.entity.CellReceivingBatch;
import ru.company.production.entity.CustomerOrder;
import ru.company.production.entity.DeletionAction;
import ru.company.production.entity.DeletionTargetKind;
import ru.company.production.entity.ProductSerial;
import ru.company.production.entity.ProductionOrder;
import ru.company.production.entity.ProductionOrderStatus;
import ru.company.production.entity.ZnpImportRow;
import ru.company.production.repository.AdminDeletionRepository;
import ru.company.production.repository.CellInstrumentBindingRepository;
import ru.company.production.repository.CellReceivingBatchRepository;
import ru.company.production.repository.CustomerOrderItemRepository;
import ru.company.production.repository.CustomerOrderRepository;
import ru.company.production.repository.InputControlCardCellRepository;
import ru.company.production.repository.InputControlCardReasonRepository;
import ru.company.production.repository.InputControlCardRepository;
import ru.company.production.repository.InputControlDefectGroupRepository;
import ru.company.production.repository.OrderScheduleRowRepository;
import ru.company.production.repository.PendingDefectRepository;
import ru.company.production.repository.ProductSerialOperationRepository;
import ru.company.production.repository.ProductSerialRepository;
import ru.company.production.repository.ProductionItemLinkRepository;
import ru.company.production.repository.ProductionOrderItemRepository;
import ru.company.production.repository.ProductionOrderRepository;
import ru.company.production.repository.QuarantineTransferRepository;
import ru.company.production.repository.RepairKittingItemRepository;
import ru.company.production.repository.RepairOrderItemRepository;
import ru.company.production.repository.ScrappedScheduleInstanceRepository;
import ru.company.production.repository.SerialMovementEventRepository;
import ru.company.production.repository.SerialProductionOrderRepository;
import ru.company.production.repository.ZnpImportRowRepository;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * Раздел «Очистка данных»: жёсткое удаление заказов и откат прихода.
 *
 * Диспетчер удаляет заказ мягко ({@code active = false}), и этого
 * достаточно, пока запись ошибочна. Раздел нужен для другого случая:
 * запись заведена неверно настолько, что её следы в матрице
 * комплектования, графике и реестре мешают работе, — либо удаление
 * уже произошло в обход системы и его последствия надо собрать в
 * порядок. Здесь строки исчезают физически.
 *
 * ПОЧЕМУ ДВА ШАГА, А НЕ ОДНА КНОПКА. Заказ связан с семью таблицами,
 * часть строк в которых создавали другие роли: цех закрывал операции,
 * склад принимал ячейки, БВК проводило контроль. Одно действие,
 * затрагивающее чужие отметки, обязано быть показанным до выполнения,
 * иначе администратор узнаёт о последствиях тогда, когда отменить их
 * уже нельзя. Первый шаг читает и перечисляет, второй выполняет ровно
 * перечисленное — и сверяет состав по подписи, чтобы изменённая в
 * браузере форма не удалила лишнее.
 *
 * ПОЧЕМУ УДАЛЕНИЕ ИДЁТ ЗАПРОСАМИ, А НЕ КАСКАДОМ СХЕМЫ. Внешние ключи
 * разбросаны по миграциям V16–V65 unevenly: часть с CASCADE, часть с
 * RESTRICT, часть с SET NULL. Предоставить удаление каскадам означало
 * бы, что исход зависит от того, где остановился MySQL, и часть
 * связанных строк осталась бы висеть. Поэтому порядок обхода задан
 * здесь явно — от зависимых строк к записи, — а запросы на отвязку
 * там, где строку нужно сохранить (журнал перемещений переживает
 * удалённый заказ, позиция ремонта переживает удалённую группу брака).
 *
 * Каждый проход записывается в {@link AdminDeletion}: физическое
 * удаление не оставляет следа в самих таблицах, и без журнала нельзя
 * ответить, кто вернул базу в это состояние.
 */
@Service
@RequiredArgsConstructor
public class AdminDataCleanupService {

    private final ProductionOrderRepository productionOrderRepository;
    private final CustomerOrderRepository customerOrderRepository;
    private final CustomerOrderItemRepository customerOrderItemRepository;
    private final ProductionOrderItemRepository productionOrderItemRepository;
    private final ProductSerialRepository productSerialRepository;
    private final ProductSerialOperationRepository serialOperationRepository;
    private final SerialProductionOrderRepository kittingLinkRepository;
    private final ProductionItemLinkRepository itemLinkRepository;
    private final OrderScheduleRowRepository scheduleRowRepository;
    private final RepairKittingItemRepository repairKittingItemRepository;
    private final RepairOrderItemRepository repairOrderItemRepository;
    private final SerialMovementEventRepository movementEventRepository;
    private final CellInstrumentBindingRepository cellInstrumentBindingRepository;
    private final ScrappedScheduleInstanceRepository scrappedScheduleInstanceRepository;
    private final ZnpImportRowRepository importRowRepository;
    private final PendingDefectRepository pendingDefectRepository;
    private final CellReceivingBatchRepository batchRepository;
    private final InputControlCardRepository inputControlCardRepository;
    private final InputControlCardCellRepository inputControlCardCellRepository;
    private final InputControlCardReasonRepository inputControlCardReasonRepository;
    private final InputControlDefectGroupRepository defectGroupRepository;
    private final QuarantineTransferRepository quarantineTransferRepository;
    private final AdminDeletionRepository deletionRepository;

    /* ================================================================
     * Предпросмотр: заказ на производство
     * ================================================================ */

    /**
     * Что уйдёт вместе с заказом и чем это грозит.
     *
     * Считается по всему поддереву: выпуск удаляется вместе со
     * вложенными ЗНП (ключ parent_production_order_id с RESTRICT, и
     * оставить их нельзя), поэтому цифры предпросмотра обязаны
     * относиться ко всему составу, а не к одной строке заказа.
     */
    @Transactional(readOnly = true)
    public DeletionPreview previewOrder(Long orderId) {

        ProductionOrder order = requireOrder(orderId);

        List<ProductionOrder> subtree = orderSubtree(orderId);
        List<Long> orderIds = subtree.stream().map(ProductionOrder::getId).toList();

        List<DeletionGroup> groups = new ArrayList<>();
        List<DeletionWarning> warnings = new ArrayList<>();

        /* --- Вложенные заказы-комплектующие. --- */

        List<ProductionOrder> children = subtree.stream()
                .filter(candidate -> !candidate.getId().equals(orderId))
                .toList();

        groups.add(new DeletionGroup(
                DeletionGroupKind.NESTED_ZNP,
                children.size(),
                children.stream().map(ProductionOrder::getNumber).toList()
        ));

        /* --- Позиции выпуска. --- */

        groups.add(new DeletionGroup(
                DeletionGroupKind.ORDER_ITEMS,
                orderIds.stream()
                        .mapToLong(productionOrderItemRepository::countByOrderId)
                        .sum(),
                List.of()
        ));

        /* --- Серийные номера выпуска. --- */

        List<ProductSerial> serials = orderIds.isEmpty()
                ? List.of()
                : productSerialRepository.findByProductionOrderIds(orderIds);

        List<Long> serialIds = serials.stream()
                .map(ProductSerial::getId)
                .filter(Objects::nonNull)
                .toList();

        groups.add(new DeletionGroup(
                DeletionGroupKind.RELEASE_SERIALS,
                serials.size(),
                serials.stream().map(ProductSerial::getFullNumber).toList()
        ));

        /* --- Операции по изделиям: план и факт отдельными группами. --- */

        long planned = orderIds.stream()
                .mapToLong(serialOperationRepository::countPlannedByProductionOrderId)
                .sum();

        long performed = orderIds.stream()
                .mapToLong(serialOperationRepository::countPerformedByProductionOrderId)
                .sum();

        groups.add(new DeletionGroup(
                DeletionGroupKind.PLANNED_OPERATIONS, planned, List.of()
        ));

        groups.add(new DeletionGroup(
                DeletionGroupKind.PERFORMED_OPERATIONS, performed, List.of()
        ));

        if (performed > 0) {
            warnings.add(new DeletionWarning(
                    DeletionWarningLevel.ATTENTION,
                    "По заказу проведены фактические работы: " + performed + " стр.",
                    "Закрытые операции"
                            + namesSuffix(serialOperationRepository
                                    .findPerformedOperationNamesByProductionOrderId(orderId))
                            + " — отметки цеха о выполненной работе. Их удаление "
                            + "неотменимо: восстановит их только повторная "
                            + "отметка исполнителя."
            ));
        }

        /* --- График работ. --- */

        long scheduleRows = orderIds.stream()
                .mapToLong(scheduleRowRepository::countByProductionOrder_Id)
                .sum();

        long completedRows = orderIds.stream()
                .mapToLong(scheduleRowRepository::countCompletedByProductionOrderId)
                .sum();

        groups.add(new DeletionGroup(
                DeletionGroupKind.SCHEDULE_ROWS, scheduleRows, List.of()
        ));

        if (completedRows > 0) {
            warnings.add(new DeletionWarning(
                    DeletionWarningLevel.ATTENTION,
                    "В графике есть закрытые строки: " + completedRows + " шт.",
                    "Закрытая строка графика — отметка, что этап пройден. "
                            + "Ключ графика удалится вместе с заказом каскадом "
                            + "(V56), и вернуть её будет нечем."
            ));
        }

        /* --- Состав комплектования и возврат ячеек на склад. --- */

        long kittingLinks = orderIds.stream()
                .mapToLong(kittingLinkRepository::countByProductionOrder_Id)
                .sum();

        List<Long> kittedSerialIds = orderIds.stream()
                .flatMap(id -> kittingLinkRepository.findSerialIdsByProductionOrderId(id).stream())
                .distinct()
                .toList();

        groups.add(new DeletionGroup(
                DeletionGroupKind.KITTING_LINKS,
                kittingLinks,
                kittedSerialIds.isEmpty()
                        ? List.of()
                        : productSerialRepository
                                .findAllById(kittedSerialIds).stream()
                                .map(ProductSerial::getFullNumber)
                                .toList()
        ));

        if (!kittedSerialIds.isEmpty()) {
            long onWarehouse = productSerialRepository
                    .findAllById(kittedSerialIds).stream()
                    .filter(ProductSerial::isAccepted)
                    .count();

            warnings.add(new DeletionWarning(
                    DeletionWarningLevel.INFO,
                    "Ячейки состава вернутся на склад: " + kittedSerialIds.size() + " шт.",
                    onWarehouse == 0
                            ? "Связь комплектования снимется, изделия снова попадут "
                              + "в перечень свободных на складе полуфабрикатов."
                            : "Принятых складом ячеек — " + onWarehouse
                              + "; отметка приёмки сохраняется, именно она означает "
                              + "«лежит на складе»."
            ));
        }

        /* --- Комплектование ремонтных заказов. --- */

        groups.add(new DeletionGroup(
                DeletionGroupKind.REPAIR_KITTING_ITEMS,
                orderIds.stream()
                        .mapToLong(id -> repairKittingItemRepository
                                .findByOrderId(id).size())
                        .sum(),
                List.of()
        ));

        /* --- Журнал перемещений. --- */

        long journalByOrder = orderIds.stream()
                .mapToLong(movementEventRepository::countByProductionOrderId)
                .sum();

        long journalBySerials = serialIds.isEmpty()
                ? 0
                : movementEventRepository.countBySerialIdIn(serialIds);

        groups.add(new DeletionGroup(
                DeletionGroupKind.MOVEMENT_JOURNAL,
                journalByOrder + journalBySerials,
                List.of()
        ));

        /* --- Что удерживает удаление. --- */

        warnings.addAll(orderBlockers(subtree, serials, serialIds));

        return preview(
                DeletionTargetKind.PRODUCTION_ORDER,
                orderId,
                order.getNumber(),
                orderSubtitle(order),
                groups,
                warnings,
                DeletionAction.HARD_DELETE
        );
    }

    /**
     * Причина, по которой заказ удалять нельзя.
     *
     * Единственный случай, где подтверждение не помогает, — серийник
     * удаляемого выпуска стоит в связи экземпляров
     * ({@code production_item_links}): он вставлен в собранное изделие,
     * у которого свой заказ и своя прослеживаемость. Ключ связи
     * висит на реестре с ON DELETE CASCADE (V17), поэтому удаление
     * номера молча вынешь датчик из чужого прибора. Такое лечится только
     * порядком удаления — сначала выпуск, внутри которого стоит изделие,
     * — а не отметкой «удалять всё».
     */
    private List<DeletionWarning> orderBlockers(
            List<ProductionOrder> subtree,
            List<ProductSerial> serials,
            List<Long> serialIds) {

        List<DeletionWarning> blockers = new ArrayList<>();

        if (!serialIds.isEmpty()) {
            var links = itemLinkRepository.findBySerialIdIn(serialIds);

            if (!links.isEmpty()) {

                /*
                 * Номера собираются из уже прочитанных связей: второй
                 * запрос на каждый номер дал бы N обращений к базе ради
                 * текста предупреждения.
                 */
                Set<Long> linkedIds = links.stream()
                        .flatMap(link -> java.util.stream.Stream.of(
                                link.getParentSerial().getId(),
                                link.getChildSerial().getId()))
                        .filter(serialIds::contains)
                        .collect(Collectors.toSet());

                List<String> assembled = serials.stream()
                        .filter(serial -> linkedIds.contains(serial.getId()))
                        .map(ProductSerial::getFullNumber)
                        .toList();

                blockers.add(DeletionWarning.ofGroup(
                        DeletionGroupKind.RELEASE_SERIALS,
                        "Номера выпущенного изделия вставлены в сборку: "
                                + links.size() + " связ.",
                        "Номера " + join(assembled) + " входят в состав других "
                                + "изделий. Удаление этих номеров вынет их оттуда "
                                + "каскадом и оставит собранное изделие без "
                                + "состава — снимите отметку с серийных номеров "
                                + "либо сначала удалите заказ того изделия, в "
                                + "которое они установлены."
                ));
            }
        }

        boolean anyDone = subtree.stream()
                .anyMatch(candidate -> candidate.getStatus()
                        == ProductionOrderStatus.DONE
                        || candidate.getStatus()
                        == ProductionOrderStatus.CANCELLED);

        if (anyDone) {
            blockers.add(new DeletionWarning(
                    DeletionWarningLevel.ATTENTION,
                    "В поддереве есть закрытые заказы",
                    "Заказ в статусе «Выполнен» или «Отменён» — запись истории: "
                            + "его удаляют, только когда выпуск проводили по ошибке "
                            + "и его строки мешают работе остальных разделов."
            ));
        }

        return blockers;
    }

    /* ================================================================
     * Предпросмотр: партия оприходования
     * ================================================================ */

    /**
     * Что даст откат оприходования.
     *
     * Откат — не удаление прихода по умолчанию: партия возвращается в
     * черновик, и приход можно провести заново, например после ошибки
     * сканирования. Сама заявка прихода удаляет только отмеченная
     * группа {@link DeletionGroupKind#BATCH_HEADER}, и по умолчанию
     * она снята ровно поэтому.
     */
    @Transactional(readOnly = true)
    public DeletionPreview previewBatch(Long batchId) {

        CellReceivingBatch batch = requireBatch(batchId);

        List<ProductSerial> serials =
                productSerialRepository.findDetailsByReceivingBatchId(batchId);

        List<Long> serialIds = serials.stream()
                .map(ProductSerial::getId)
                .filter(Objects::nonNull)
                .toList();

        List<DeletionGroup> groups = new ArrayList<>();
        List<DeletionWarning> warnings = new ArrayList<>();

        groups.add(new DeletionGroup(
                DeletionGroupKind.BATCH_SERIALS,
                serials.size(),
                serials.stream().map(ProductSerial::getFullNumber).toList()
        ));

        groups.add(new DeletionGroup(
                DeletionGroupKind.MOVEMENT_JOURNAL,
                movementEventRepository.countByReceivingBatchId(batchId)
                        + (serialIds.isEmpty()
                                ? 0
                                : movementEventRepository.countBySerialIdIn(serialIds)),
                List.of()
        ));

        long cards = inputControlCardRepository.countByBatch_Id(batchId);

        groups.add(new DeletionGroup(
                DeletionGroupKind.INPUT_CONTROL_CARDS, cards, List.of()
        ));

        long transfers = quarantineTransferRepository.countByReceivingBatch_Id(batchId);

        groups.add(new DeletionGroup(
                DeletionGroupKind.QUARANTINE_TRANSFERS, transfers, List.of()
        ));

        groups.add(new DeletionGroup(
                DeletionGroupKind.BATCH_HEADER, 1, List.of()
        ));

        /* --- Напечатанные этикетки: серия станет свободной. --- */

        if (batch.isQrPrinted()) {
            warnings.add(new DeletionWarning(
                    DeletionWarningLevel.ATTENTION,
                    "Этикетки партии переданы в печать "
                            + batch.getFormattedQrPrintedAt(),
                    "После отката ряд нумерации " + batch.getCellLabel()
                            + " освобождается: следующий приход получит те же "
                            + "номера " + batch.getNumberRangeLabel() + ". Если "
                            + "часть этикеток уже наклеена, на складе останутся "
                            + "изделия с номерами, которых в реестре нет."
            ));
        }

        if (cards > 0) {
            warnings.add(new DeletionWarning(
                    DeletionWarningLevel.ATTENTION,
                    "Партию проверяло БВК: карточек — " + cards,
                    "Карточки входного контроля, перечень ячеек и причины брака "
                            + "удалются вместе с партией; бюро потеряет результат "
                            + "проверки."
            ));
        }

        if (transfers > 0) {
            warnings.add(new DeletionWarning(
                    DeletionWarningLevel.ATTENTION,
                    "Ячейки партии передавали с склада в изолятор: " + transfers,
                    "Строки перемещения удаляются — изолятор потеряет, откуда "
                            + "взялись эти номера."
            ));
        }

        warnings.addAll(batchBlockers(serials, serialIds));

        return preview(
                DeletionTargetKind.RECEIVING_BATCH,
                batchId,
                batchLabel(batch),
                batchSubtitle(batch),
                groups,
                warnings,
                DeletionAction.RECEIVING_ROLLBACK
        );
    }

    /**
     * Почему номера партии нельзя убрать из реестра.
     *
     * Номер перестал быть «просто внесённым приходом», как только
     * попал в комплектование, в сборку или на склад: с этого момента
     * о нём знают другие разделы. Откат прихода оставляет такие
     * номера в реестре (партию при этом можно вернуть в черновик,
     * отвязав номера) — но удалять их нельзя, иначе матрица
     * комплектования и паспорт номера потеряют изделие.
     */
    private List<DeletionWarning> batchBlockers(
            List<ProductSerial> serials,
            List<Long> serialIds) {

        List<DeletionWarning> blockers = new ArrayList<>();

        if (serialIds.isEmpty()) {
            return blockers;
        }

        long kitted = serialIds.stream()
                .mapToLong(kittingLinkRepository::countBySerial_Id)
                .sum();

        long links = itemLinkRepository.countBySerialIdIn(serialIds);

        long accepted = serials.stream().filter(ProductSerial::isAccepted).count();

        long operations = serialOperationRepository.countBySerialIdIn(serialIds);

        if (kitted > 0 || links > 0 || accepted > 0 || operations > 0) {
            blockers.add(DeletionWarning.ofGroup(
                    DeletionGroupKind.BATCH_SERIALS,
                    "Номера партии уже задействованы",
                    "Внесено в заказы-комплектующие: " + kitted
                            + "; связей сборки: " + links
                            + "; принято на склад: " + accepted
                            + "; операций по изделиям: " + operations
                            + ". Удалить реестр этих номеров нельзя — сначала "
                            + "удалите заказы, куда они вошли, и верните изделия "
                            + "на склад. Откат прихода без удаления номеров "
                            + "доступен: он отвязывает партию, оставив реестр."
            ));
        }

        return blockers;
    }

    /* ================================================================
     * Предпросмотр: заказ покупателя
     * ================================================================ */

    /**
     * Что уйдёт вместе с заказом покупателя.
     *
     * Диспетчер снимает заказ с работы мягко (active = false), и номер
     * при этом остаётся занятым: уникальный ключ не даёт завести новый
     * заказ с тем же номером. Раздел нужен для случая, когда заказ
     * заведён ошибочно (не тот чек-лист, не те позиции) и его обязаны
     * стереть целиком — с позициями, резервом номеров и планом, —
     * чтобы номер освободился и заказ можно было завести заново.
     *
     * Позиции и строки графика уходят каскадом схемы (V12, V43), и
     * перечень показывает их как обязательные: выбора там нет. Входящие
     * заказы на производство (выпуск и вложенные ЗНП) показываются
     * отдельной обязательной группой: ключ основания стоит с
     * ограничением (V16), и оставить их при удалении заказа нельзя.
     * Резерв номеров снимается отдельной отметкой — номера можно
     * оставить в реестре, отвязав их от заказа.
     */
    @Transactional(readOnly = true)
    public DeletionPreview previewCustomerOrder(Long orderId) {

        CustomerOrder order = requireCustomerOrder(orderId);

        List<ProductionOrder> productionOrders = customerOrderSubtree(orderId);

        List<Long> productionOrderIds = productionOrders.stream()
                .map(ProductionOrder::getId)
                .filter(Objects::nonNull)
                .toList();

        long items = customerOrderItemRepository.countByOrderId(orderId);

        List<ProductSerial> serials =
                customerOrderSerials(orderId, productionOrderIds);

        List<Long> serialIds = serials.stream()
                .map(ProductSerial::getId)
                .filter(Objects::nonNull)
                .toList();

        List<DeletionGroup> groups = new ArrayList<>();
        List<DeletionWarning> warnings = new ArrayList<>();

        groups.add(new DeletionGroup(
                DeletionGroupKind.CUSTOMER_ORDER_ITEMS, items, List.of()
        ));

        groups.add(new DeletionGroup(
                DeletionGroupKind.CUSTOMER_ORDER_PRODUCTION_ORDERS,
                productionOrders.size(),
                productionOrders.stream()
                        .map(ProductionOrder::getNumber)
                        .toList()
        ));

        groups.add(new DeletionGroup(
                DeletionGroupKind.CUSTOMER_ORDER_SERIALS,
                serials.size(),
                serials.stream().map(ProductSerial::getFullNumber).toList()
        ));

        long scheduleRows = scheduleRowRepository.countByCustomerOrderId(orderId)
                + productionOrderIds.stream()
                        .mapToLong(scheduleRowRepository::countByProductionOrder_Id)
                        .sum();

        groups.add(new DeletionGroup(
                DeletionGroupKind.CUSTOMER_ORDER_SCHEDULE,
                scheduleRows,
                List.of()
        ));

        long journal = serialIds.isEmpty()
                ? 0
                : movementEventRepository.countBySerialIdIn(serialIds);

        if (journal > 0) {
            warnings.add(new DeletionWarning(
                    DeletionWarningLevel.INFO,
                    "Вместе с номерами уйдёт журнал перемещений: "
                            + journal + " стр.",
                    "Строки журнала принадлежат удаляемым номерам и уходят "
                            + "вместе с ними. Если снять отметку «Серийные "
                            + "номера заказа», номера останутся в реестре и "
                            + "журнал сохранится."
            ));
        }

        /*
         * Маршрут изделий заказа удаляется вместе с номерами каскадом
         * реестра (V19), а операции входящих заказов на производство —
         * своим ключом на заказ (V20): факт работ цеха — событие чужой
         * работы, и администратор обязан подтвердить его удаление
         * осознанно.
         */
        long performed =
                serialOperationRepository.countPerformedByCustomerOrderId(orderId);

        if (performed > 0) {
            if (productionOrders.isEmpty()) {
                warnings.add(new DeletionWarning(
                        DeletionWarningLevel.ATTENTION,
                        "По изделиям заказа проведены работы: "
                                + performed + " стр.",
                        "Маршрут изделий удаляется вместе с номерами: "
                                + "отметки цеха о выполненной работе не "
                                + "переживают удаление резерва. Снимите "
                                + "отметку «Серийные номера заказа», чтобы "
                                + "оставить реестр и историю."
                ));
            } else {
                warnings.add(new DeletionWarning(
                        DeletionWarningLevel.ATTENTION,
                        "По изделиям и заказам на производство проведены "
                                + "работы: " + performed + " стр.",
                        "Отметки цеха о выполненной работе по входящим "
                                + "заказам на производство удаляются вместе "
                                + "с ними; восстановит их только повторная "
                                + "отметка исполнителя."
                ));
            }
        }

        long completedRows = productionOrderIds.stream()
                .mapToLong(scheduleRowRepository::countCompletedByProductionOrderId)
                .sum();

        if (completedRows > 0) {
            warnings.add(new DeletionWarning(
                    DeletionWarningLevel.ATTENTION,
                    "В графике входящих заказов есть закрытые строки: "
                            + completedRows + " шт.",
                    "Закрытая строка графика — отметка, что этап пройден. "
                            + "Ключ графика удалится вместе с заказом "
                            + "каскадом (V56), и вернуть её будет нечем."
            ));
        }

        boolean anyClosed = productionOrders.stream()
                .anyMatch(candidate -> candidate.getStatus()
                        == ProductionOrderStatus.DONE
                        || candidate.getStatus()
                        == ProductionOrderStatus.CANCELLED);

        if (anyClosed) {
            warnings.add(new DeletionWarning(
                    DeletionWarningLevel.ATTENTION,
                    "Среди входящих заказов на производство есть закрытые",
                    "Заказ в статусе «Выполнен» или «Отменён» — запись "
                            + "истории: его удаление означает, что выпуск "
                            + "проводили по ошибке и его строки мешают "
                            + "работе остальных разделов."
            ));
        }

        return preview(
                DeletionTargetKind.CUSTOMER_ORDER,
                orderId,
                order.getNumber(),
                customerOrderSubtitle(order),
                groups,
                warnings,
                DeletionAction.HARD_DELETE
        );
    }

    /* ================================================================
     * Выполнение
     * ================================================================ */

    /**
     * Удаляет заказ на производство со всем отмеченным составом.
     *
     * Состав сверяется с подписью предпросмотра: форма возвращает
     * набор групп строками, и выполнить удаление с набором, которого
     * администратор не видел, — значит удалить лишнее. Отдельная
     * отметка подтверждения обязательна, если предпросмотр показал
     * предупреждение уровня ATTENTION.
     */
    @Transactional
    public String deleteOrder(Long orderId,
                              Set<DeletionGroupKind> groups,
                              boolean confirmed,
                              String token,
                              String note,
                              AppUser actor,
                              String impersonatedBy) {

        DeletionPreview preview = previewOrder(orderId);

        requireConfirmed(preview, groups, token, confirmed);

        ProductionOrder order = requireOrder(orderId);
        String number = order.getNumber();

        List<ProductionOrder> subtree = orderSubtree(orderId);
        List<Long> orderIds = subtree.stream().map(ProductionOrder::getId).toList();

        boolean deleteSerials = groups.contains(DeletionGroupKind.RELEASE_SERIALS);

        List<Long> serialIds = productSerialRepository
                .findByProductionOrderIds(orderIds).stream()
                .map(ProductSerial::getId)
                .filter(Objects::nonNull)
                .toList();

        /*
         * Журнал отвязывается первым: его ключи на заказ и на номера
         * висят с RESTRICT (V42), и любое удаление ниже упёрлось бы в
         * них. Строки остаются — событие о пройденном номером пути
         * правдиво и без заказа.
         */
        for (Long id : orderIds) {
            movementEventRepository.detachProductionOrder(id);
        }

        /*
         * Связи сборки и строки выгрузки 1С отвязываются от заказов:
         * их ключи на заказ стоят с RESTRICT (V104, V100), а сами
         * записи переживают удаляемый заказ. Строки выгрузки при этом
         * возвращаются в очередь необработанных — удалённый ЗНП снова
         * виден диспетчеру в буфере импорта.
         */
        itemLinkRepository.detachProductionOrders(orderIds);

        importRowRepository.returnToPending(orderIds);

        orderIds.forEach(
                cellInstrumentBindingRepository::deleteByProductionOrderId);

        orderIds.forEach(
                scrappedScheduleInstanceRepository::deleteAllByProductionOrderId);

        if (deleteSerials && !serialIds.isEmpty()) {
            movementEventRepository.deleteBySerialIdIn(serialIds);
            itemLinkRepository.deleteAll(
                    itemLinkRepository.findBySerialIdIn(serialIds));
            productionOrderItemRepository.detachSerials(serialIds);
            kittingLinkRepository.deleteBySerialIdIn(serialIds);
        }

        if (groups.contains(DeletionGroupKind.REPAIR_KITTING_ITEMS)) {
            repairKittingItemRepository.deleteAllByOrderId(orderId);

            orderIds.forEach(id ->
                    repairKittingItemRepository.deleteAllByOrderId(id));
        }

        if (groups.contains(DeletionGroupKind.SCHEDULE_ROWS)) {
            orderIds.forEach(scheduleRowRepository::deleteAllByProductionOrderId);
        }

        if (groups.contains(DeletionGroupKind.PLANNED_OPERATIONS)
                || groups.contains(DeletionGroupKind.PERFORMED_OPERATIONS)) {

            orderIds.forEach(id -> {
                if (groups.contains(DeletionGroupKind.PERFORMED_OPERATIONS)) {
                    serialOperationRepository.deleteAllByProductionOrderId(id);
                } else {
                    serialOperationRepository.deletePlannedByProductionOrderId(id);
                }
            });
        }

        if (groups.contains(DeletionGroupKind.KITTING_LINKS)) {
            orderIds.forEach(kittingLinkRepository::deleteByProductionOrderId);
        }

        if (deleteSerials && !serialIds.isEmpty()) {
            productSerialRepository.deleteAllByIdInBatch(serialIds);
        } else {
            orderIds.forEach(productSerialRepository::detachProductionOrder);
        }

        orderIds.forEach(productionOrderItemRepository::deleteAllByOrderId);

        /*
         * Связь «родитель» снимается до удаления: ключ
         * parent_production_order_id висит на заказе с RESTRICT (V21),
         * а MySQL не гарантирует порядок строк внутри одного DELETE,
         * поэтому дерево сначала становится плоским, а уходит потом
         * одним запросом.
         */
        productionOrderRepository.detachParents(orderIds);

        productionOrderRepository.deleteAllByIdInBatch(orderIds);

        record(preview, note, actor, impersonatedBy);

        return number;
    }

    /**
     * Удаляет заказ покупателя вместе с отмеченным составом и входящими
     * в него заказами на производство.
     *
     * Номер освобождается: после удаления заказ можно завести заново
     * тем же номером — ради этого раздел и существует, потому что
     * мягкое удаление диспетчера номер не отпускает.
     *
     * Порядок обхода задан вручную, а не каскадом схемы: ключи
     * разбросаны по миграциям с разными правилами (V12 — CASCADE на
     * позициях, V43 — CASCADE на графике, V45 — ограничение на
     * резерве номеров, V16/V21 — RESTRICT на заказах на производство).
     * Сначала снимаются ограничивающие строки, потом дерево заказов на
     * производство (с потомков к корню), потом запись.
     */
    @Transactional
    public String deleteCustomerOrder(Long orderId,
                                      Set<DeletionGroupKind> groups,
                                      boolean confirmed,
                                      String token,
                                      String note,
                                      AppUser actor,
                                      String impersonatedBy) {

        DeletionPreview preview = previewCustomerOrder(orderId);

        requireConfirmed(preview, groups, token, confirmed);

        CustomerOrder order = requireCustomerOrder(orderId);
        String number = order.getNumber();

        List<ProductionOrder> productionOrders = customerOrderSubtree(orderId);

        List<Long> orderIds = productionOrders.stream()
                .map(ProductionOrder::getId)
                .filter(Objects::nonNull)
                .toList();

        List<ProductSerial> serials =
                customerOrderSerials(orderId, orderIds);

        List<Long> serialIds = serials.stream()
                .map(ProductSerial::getId)
                .filter(Objects::nonNull)
                .toList();

        boolean deleteSerials =
                groups.contains(DeletionGroupKind.CUSTOMER_ORDER_SERIALS);

        /*
         * Строки графика снимаются до номеров: у строки есть ключ на
         * номер экземпляра (instance_serial_id, V104) с ограничением.
         * Сам график заказа покупателя уходит каскадом (V43), но явный
         * запрос не даёт порядку каскадов MySQL влиять на исход.
         */
        scheduleRowRepository.deleteAllByCustomerOrderId(orderId);

        /*
         * План по изделиям снимается до позиций и до отвязки номеров:
         * у операции две ветви привязки — заказ на производство и
         * позиция заказа покупателя, — и после удаления позиций вторая
         * перестала бы находиться. Факт работ по входящим заказам на
         * производство уходит ниже своим ключом на заказ (V20), о чём
         * предупреждает предпросмотр.
         */
        serialOperationRepository.deletePlannedByCustomerOrderId(orderId);

        if (deleteSerials && !serialIds.isEmpty()) {
            /*
             * Журнал, сборка, комплектование и заявки на отбраковку
             * снимаются первыми: их ключи висят на реестре с
             * ограничением, и удаление номера упёрлось бы в них.
             */
            movementEventRepository.deleteBySerialIdIn(serialIds);

            itemLinkRepository.deleteAll(
                    itemLinkRepository.findBySerialIdIn(serialIds));

            kittingLinkRepository.deleteBySerialIdIn(serialIds);

            pendingDefectRepository.detachSerialBySerialIds(serialIds);
        } else {
            /*
             * Номера остаются в реестре: свободный резерв удаляется,
             * выпущенный — только теряет привязку к заказу (те же
             * вызовы, что при мягком удалении заказа). Делается до
             * удаления заказов на производство, пока номера ещё
             * привязаны к ним и не приняли их за свободные.
             */
            productSerialRepository.deleteFreeByCustomerOrderId(orderId);
            productSerialRepository.unlinkReleasedByCustomerOrderId(orderId);
        }

        if (!orderIds.isEmpty()) {
            /*
             * Журнал, связи сборки и строки выгрузки 1С отвязываются от
             * заказов: их ключи на заказ стоят с RESTRICT (V42, V104,
             * V100), а сами записи переживают удаляемый заказ.
             */
            orderIds.forEach(movementEventRepository::detachProductionOrder);

            itemLinkRepository.detachProductionOrders(orderIds);

            /*
             * Строки выгрузки удалённых заказов возвращаются в очередь
             * необработанных: заказ покупателя снимает с работы весь
             * список ЗНП, и диспетчер обязан увидеть их снова в буфере
             * импорта, а не потерять вместе с заказом.
             */
            importRowRepository.returnToPending(orderIds);

            /*
             * Все строки маршрута входящих заказов удаляются: ключ
             * product_serial_operations.production_order_id стоит с
             * RESTRICT (V20), и оставленный факт работы удержал бы
             * заказ от удаления.
             */
            orderIds.forEach(
                    serialOperationRepository::deleteAllByProductionOrderId);

            orderIds.forEach(scheduleRowRepository::deleteAllByProductionOrderId);

            orderIds.forEach(repairKittingItemRepository::deleteAllByOrderId);

            orderIds.forEach(kittingLinkRepository::deleteByProductionOrderId);

            orderIds.forEach(
                    cellInstrumentBindingRepository::deleteByProductionOrderId);

            orderIds.forEach(
                    scrappedScheduleInstanceRepository::deleteAllByProductionOrderId);

            if (deleteSerials && !serialIds.isEmpty()) {
                productionOrderItemRepository.detachSerials(serialIds);

                productSerialRepository.deleteAllByIdInBatch(serialIds);
            } else {
                orderIds.forEach(productSerialRepository::detachProductionOrder);
            }

            orderIds.forEach(productionOrderItemRepository::deleteAllByOrderId);

            /*
             * Связь «родитель» снимается до удаления: ключ
             * parent_production_order_id висит на заказе с RESTRICT
             * (V21), а MySQL не гарантирует порядок строк внутри
             * одного DELETE, поэтому дерево сначала становится
             * плоским, а уходит потом одним запросом.
             */
            productionOrderRepository.detachParents(orderIds);

            productionOrderRepository.deleteAllByIdInBatch(orderIds);
        } else if (deleteSerials && !serialIds.isEmpty()) {
            productionOrderItemRepository.detachSerials(serialIds);

            productSerialRepository.deleteAllByIdInBatch(serialIds);
        }

        /*
         * Позиции заказа уходят каскадом схемы (V12).
         */
        customerOrderRepository.delete(order);

        record(preview, note, actor, impersonatedBy);

        return number;
    }

    /**
     * Откатывает оприходование партии.
     *
     * Без {@link DeletionGroupKind#BATCH_HEADER} приход возвращается в
     * черновик: заявка, напечатанные этикетки и диапазон номеров
     * остаются, а реестр и отметки склада очищаются — так проводят
     * пересканирование после ошибки оператора. С отмеченной группой
     * удаляется и сама заявка прихода.
     */
    @Transactional
    public String rollbackBatch(Long batchId,
                                Set<DeletionGroupKind> groups,
                                boolean confirmed,
                                String token,
                                String note,
                                AppUser actor,
                                String impersonatedBy) {

        DeletionPreview preview = previewBatch(batchId);

        requireConfirmed(preview, groups, token, confirmed);

        CellReceivingBatch batch = requireBatch(batchId);
        String label = batchLabel(batch);

        boolean removeHeader = groups.contains(DeletionGroupKind.BATCH_HEADER);
        boolean removeSerials = groups.contains(DeletionGroupKind.BATCH_SERIALS);

        List<Long> serialIds = productSerialRepository
                .findDetailsByReceivingBatchId(batchId).stream()
                .map(ProductSerial::getId)
                .filter(Objects::nonNull)
                .toList();

        if (removeSerials && !serialIds.isEmpty()) {
            movementEventRepository.deleteBySerialIdIn(serialIds);
            productSerialRepository.deleteAllByIdInBatch(serialIds);
        } else {
            productSerialRepository.detachReceivingBatch(batchId);
            movementEventRepository.detachReceivingBatch(batchId);
        }

        if (groups.contains(DeletionGroupKind.INPUT_CONTROL_CARDS)) {
            deleteInputControlCards(batchId);
        }

        if (groups.contains(DeletionGroupKind.QUARANTINE_TRANSFERS)) {
            quarantineTransferRepository.deleteByBatchId(batchId);
        }

        if (removeHeader) {
            /*
             * Оставшиеся ссылки на партию снимаются перед удалением
             * шапки: ключи карточек ВК и перемещений с RESTRICT, и
             * снять их надо даже если соответствующие группы не
             * отмечены — иначе удаление шапки откатит всю транзакцию.
             */
            List<Long> cardIds = inputControlCardRepository
                    .findAllByBatchId(batchId).stream()
                    .map(card -> card.getId())
                    .toList();

            if (!cardIds.isEmpty()) {
                deleteInputControlCards(batchId);
            }

            quarantineTransferRepository.detachBatch(batchId);
            batchRepository.deleteById(batchId);
        } else {
            CellReceivingBatch fresh = requireBatch(batchId);

            fresh.setConfirmedAt(null);
            fresh.setAcceptedAt(null);
            fresh.setAcceptedBy(null);
            fresh.setAcceptedQuantity(null);

            batchRepository.save(fresh);
        }

        record(preview, note, actor, impersonatedBy);

        return label;
    }

    /**
     * Удаляет карточки входного контроля партии вместе с составом.
     *
     * Порядок жёсткий: причины и ячейки ссылаются на карточку с
     * RESTRICT (V29/V31), группы брака — на карточку тоже, а на группы
     * уже смотрят позиции ремонтных заказов (V34). Поэтому сначала
     * отвязываются позиции ремонта, затем уходят причины, ячейки и
     * группы, и только потом — карточки.
     */
    private void deleteInputControlCards(Long batchId) {

        List<Long> cardIds = inputControlCardRepository.findAllByBatchId(batchId)
                .stream()
                .map(card -> card.getId())
                .toList();

        if (cardIds.isEmpty()) {
            return;
        }

        List<Long> groupIds = defectGroupRepository.findAllByCardIds(cardIds)
                .stream()
                .map(group -> group.getId())
                .toList();

        if (!groupIds.isEmpty()) {
            repairOrderItemRepository.detachDefectGroups(groupIds);
        }

        inputControlCardReasonRepository.deleteAllByCardIds(cardIds);
        inputControlCardCellRepository.deleteAllByCardIds(cardIds);

        if (!groupIds.isEmpty()) {
            defectGroupRepository.deleteAllByCardIds(cardIds);
        }

        inputControlCardRepository.deleteAllByIdInBatch(cardIds);
    }

    /* ================================================================
     * Журнал и проверка подтверждения
     * ================================================================ */

    /** Лента удалений — свежие сверху. */
    @Transactional(readOnly = true)
    public List<AdminDeletion> history() {
        return deletionRepository.findAllByOrderByPerformedAtDescIdDesc();
    }

    public long historyCount() {
        return deletionRepository.count();
    }

    /**
     * Проверяет, что удаляют ровно то, что показали, и что с этим
     * согласились.
     *
     * Подпись считается от типа, идентификатора и ВСЕХ показанных
     * групп, а не от отмечаемых: выбор состава — то, ради чего экран
     * предпросмотра существует, и подпись, которая ломается от снятого
     * чекбокса, заставила бы администратора удалять всегда всё. Поэтому
     * подпись отвечает на вопрос «ту ли запись и тот ли перечень
     * показывали», а проверка на включение — на вопрос «не проскочило ли
     * то, чего не показывали вовсе».
     */
    private void requireConfirmed(DeletionPreview preview,
                                  Set<DeletionGroupKind> groups,
                                  String token,
                                  boolean confirmed) {

        if (preview.isBlocked()) {
            DeletionWarning blocker = preview.warningsOf(
                            DeletionWarningLevel.BLOCKING).stream()
                    .filter(DeletionWarning::isGlobalBlock)
                    .findFirst()
                    .orElseThrow();

            throw new IllegalStateException(blocker.title() + ": " + blocker.detail());
        }

        if (groups == null || groups.isEmpty()) {
            throw new IllegalArgumentException(
                    "Не отмечено ни одной группы — удалять нечего"
            );
        }

        if (!signature(preview.kind(), preview.id(), shownGroups(preview))
                .equals(token)) {
            throw new IllegalArgumentException(
                    "Предпросмотр устарел или относится к другой записи — "
                            + "откройте перечень заново"
            );
        }

        List<DeletionGroupKind> unknown = groups.stream()
                .filter(kind -> !shownGroups(preview).contains(kind))
                .toList();

        if (!unknown.isEmpty()) {
            throw new IllegalArgumentException(
                    "В перечень попали группы, которых не было в предпросмотре: "
                            + unknown.stream().map(DeletionGroupKind::getTitle)
                                    .collect(Collectors.joining(", "))
            );
        }

        /*
         * Запрет отдельной группы проверяется здесь, а не на экране:
         * форма позволяет снять отметку с недоступного чекбокса только
         * правкой запроса, и молча проигнорировать такую отметку
         * означало бы удалить то, о чём администратора предупредили.
         */
        Set<DeletionGroupKind> blocked = preview.blockedGroups();

        groups.stream()
                .filter(blocked::contains)
                .findFirst()
                .ifPresent(kind -> {
                    throw new IllegalStateException(
                            "Группу «" + kind.getTitle() + "» удалить нельзя: "
                                    + preview.blockerFor(kind).detail()
                    );
                });

        if (preview.requiresConfirmation() && !confirmed) {
            throw new IllegalArgumentException(
                    "Удаление затронет отметки других подразделений: "
                            + "отметьте подтверждение"
            );
        }

        /* Обязательные группы не снимаются — проверка формы их не вернёт. */
        preview.mandatoryGroups().forEach(group -> {
            if (!groups.contains(group.kind())) {
                throw new IllegalArgumentException(
                        "Группу «" + group.kind().getTitle()
                                + "» нельзя снять: без неё удаление упрётся "
                                + "во внешний ключ"
                );
            }
        });
    }

    /** Группы, которые реально показаны на экране предпросмотра. */
    private static Set<DeletionGroupKind> shownGroups(DeletionPreview preview) {

        Set<DeletionGroupKind> shown =
                EnumSet.noneOf(DeletionGroupKind.class);

        preview.groups().stream()
                .filter(group -> !group.isEmpty())
                .forEach(group -> shown.add(group.kind()));

        return shown;
    }

    private void record(DeletionPreview preview,
                        String note,
                        AppUser actor,
                        String impersonatedBy) {

        AdminDeletion deletion = new AdminDeletion();

        deletion.setTargetKind(preview.kind());
        deletion.setTargetId(preview.id());
        deletion.setTargetLabel(shorten(preview.label(), 200));
        deletion.setAction(preview.action());
        deletion.setAffectedCounts(shorten(preview.affectedCountsLabel(), 2000));
        deletion.setNote(shorten(trimToNull(note), 2000));
        deletion.setImpersonatedBy(shorten(impersonatedBy, 255));
        deletion.setActorId(actor == null ? null : actor.getId());
        deletion.setActorName(actor == null
                ? "Система"
                : shorten(actor.getFullName() == null
                        ? actor.getUsername()
                        : actor.getFullName(), 255));
        deletion.setPerformedAt(LocalDateTime.now());

        deletionRepository.save(deletion);
    }

    /** Подпись показанного состава. */
    public String signature(DeletionTargetKind kind,
                            Long id,
                            Set<DeletionGroupKind> groups) {

        String names = new TreeSet<>(groups).stream()
                .map(Enum::name)
                .reduce((left, right) -> left + "," + right)
                .orElse("");

        /*
         * Тип и набор групп возвращаются в форму скрытыми полями, и
         * подпись обязана быть непрогнозируемой: без неё достаточно
         * поменять id в адресной строке, чтобы удалить другую запись с
         * чужого предпросмотра.
         */
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");

            return HexFormat.of().formatHex(digest.digest(
                    (kind.name() + "|" + id + "|" + names)
                            .getBytes(StandardCharsets.UTF_8)
            ));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    /**
     * Набор групп, отмечаемых по умолчанию, — для формы предпросмотра.
     *
     * Заблокированные группы в набор не попадают: чекбокс такой группы
     * на экране недоступен, и отмеченный по умолчанию он отправил бы на
     * сервер то, что удаление отказалось бы выполнять.
     */
    public Set<DeletionGroupKind> defaultGroups(DeletionPreview preview) {

        Set<DeletionGroupKind> selected = EnumSet.noneOf(DeletionGroupKind.class);

        Set<DeletionGroupKind> blocked = preview.blockedGroups();

        preview.groups().stream()
                .filter(group -> !group.isEmpty())
                .filter(group -> group.kind().isDefaultSelected())
                .filter(group -> !blocked.contains(group.kind()))
                .forEach(group -> selected.add(group.kind()));

        return selected;
    }

    /** Разрешённые для типа записи группы — форма не должна предлагать лишнего. */
    public Set<DeletionGroupKind> allowedGroups(DeletionTargetKind kind) {
        return switch (kind) {
            case PRODUCTION_ORDER -> EnumSet.of(
                    DeletionGroupKind.NESTED_ZNP,
                    DeletionGroupKind.ORDER_ITEMS,
                    DeletionGroupKind.RELEASE_SERIALS,
                    DeletionGroupKind.SCHEDULE_ROWS,
                    DeletionGroupKind.PLANNED_OPERATIONS,
                    DeletionGroupKind.PERFORMED_OPERATIONS,
                    DeletionGroupKind.KITTING_LINKS,
                    DeletionGroupKind.REPAIR_KITTING_ITEMS,
                    DeletionGroupKind.MOVEMENT_JOURNAL
            );
            case CUSTOMER_ORDER -> EnumSet.of(
                    DeletionGroupKind.CUSTOMER_ORDER_ITEMS,
                    DeletionGroupKind.CUSTOMER_ORDER_PRODUCTION_ORDERS,
                    DeletionGroupKind.CUSTOMER_ORDER_SERIALS,
                    DeletionGroupKind.CUSTOMER_ORDER_SCHEDULE
            );
            case RECEIVING_BATCH -> EnumSet.of(
                    DeletionGroupKind.BATCH_SERIALS,
                    DeletionGroupKind.MOVEMENT_JOURNAL,
                    DeletionGroupKind.INPUT_CONTROL_CARDS,
                    DeletionGroupKind.QUARANTINE_TRANSFERS,
                    DeletionGroupKind.BATCH_HEADER
            );

            /* Строка выгрузки групп состава не имеет — удаляется целиком. */
            case ZNP_IMPORT_ROW -> EnumSet.noneOf(DeletionGroupKind.class);
        };
    }

    /* ================================================================
     * Поиск записей для удаления
     * ================================================================ */

    /**
     * Заказы на производство по номеру — список выбора, включая
     * снятые с работы.
     *
     * Диспетчерский поиск ({@code search}) фильтрует {@code active =
     * true}, и мягко удалённый заказ в нём не находится — а именно
     * такие записи чаще всего и стирают физически. Поэтому выборка
     * идёт без фильтра «действующий».
     */
    @Transactional(readOnly = true)
    public List<ProductionOrder> findOrders(String term) {

        String pattern = "%" + (term == null ? "" : term.trim()) + "%";

        return productionOrderRepository.searchForCleanup(
                pattern,
                org.springframework.data.domain.PageRequest.of(0, 30)
        );
    }

    /**
     * Действующие заказы покупателя по номеру — список выбора.
     *
     * Нужен разделу «Очистка данных»: номер заказа уникален, и
     * ошибочно заведённый заказ удаляется целиком, чтобы номер
     * освободился под новый.
     */
    @Transactional(readOnly = true)
    public List<CustomerOrder> findCustomerOrders(String term) {

        String pattern = "%" + (term == null ? "" : term.trim()) + "%";

        return customerOrderRepository.searchForCleanup(
                pattern,
                org.springframework.data.domain.PageRequest.of(0, 30)
        );
    }

    /** Партии прихода по ордеру или поставщику — список выбора. */
    @Transactional(readOnly = true)
    public List<CellReceivingBatch> findBatches(String term) {

        String needle = term == null ? "" : term.trim().toLowerCase();

        return batchRepository.findAllDetailed().stream()
                .filter(batch -> needle.isEmpty()
                        || batch.getIncomingOrderNumber().toLowerCase()
                               .contains(needle)
                        || batch.getSupplierName().toLowerCase().contains(needle))
                .limit(30)
                .toList();
    }

    /**
     * Строки выгрузки 1С по номеру заказа — все статусы.
     *
     * Нужны для строк, чей заказ уже удалён: они остаются в буфере со
     * статусом DONE и пустой ссылкой на заказ, в списках их не видно,
     * и повторный импорт того же номера они блокируют. Администратор
     * должен найти и стереть такую строку, чтобы номер разнесли заново.
     */
    @Transactional(readOnly = true)
    public List<ZnpImportRow> findZnpImportRows(String term) {

        String pattern = "%" + (term == null ? "" : term.trim()) + "%";

        return importRowRepository.searchForCleanup(
                pattern,
                org.springframework.data.domain.PageRequest.of(0, 30)
        );
    }

    /**
     * Удаляет строку выгрузки 1С.
     *
     * Строка уходит только если её заказ уже удалён: пока строка
     * привязана к действующему заказу, она — свидетельство того, из
     * какой выгрузки заказ появился, и удаляется вместе с ним
     * (см. {@code deleteOrder}).
     *
     * Подчинённость хранится ссылкой на строку-родителя
     * ({@code parent_row_id}), поэтому ссылки потомков разрываются
     * до удаления — иначе внешний ключ не отдал бы строку (V100).
     * Номер родителя ({@code parent_number}) в самой строке
     * сохраняется, и иерархию разрыв не теряет.
     */
    @Transactional
    public String deleteZnpImportRow(Long rowId,
                                     String note,
                                     AppUser actor,
                                     String impersonatedBy) {

        ZnpImportRow row = importRowRepository.findById(rowId)
                .orElseThrow(() -> new EntityNotFoundException(
                        "Строка выгрузки ЗНП не найдена"
                ));

        if (row.getProductionOrder() != null) {
            throw new IllegalStateException(
                    "Строка привязана к заказу «"
                            + row.getProductionOrder().getNumber()
                            + "» — сначала удалите этот заказ"
            );
        }

        List<ZnpImportRow> children =
                importRowRepository.findByParentRowIdIn(List.of(rowId));

        if (!children.isEmpty()) {
            children.forEach(child -> child.setParentRow(null));
            importRowRepository.saveAll(children);
            importRowRepository.flush();
        }

        importRowRepository.delete(row);

        recordImportRow(row, note, actor, impersonatedBy);

        return row.getOrderNumber();
    }

    /**
     * Запись удаления строки выгрузки в журнал.
     *
     * Отдельный метод, а не {@link #record}: строка не проходит
     * предпросмотр и не имеет групп состава, а журнал обязан
     * ответить, кто и когда стёр номер ЗНП из буфера.
     */
    private void recordImportRow(ZnpImportRow row,
                                 String note,
                                 AppUser actor,
                                 String impersonatedBy) {

        AdminDeletion deletion = new AdminDeletion();

        deletion.setTargetKind(DeletionTargetKind.ZNP_IMPORT_ROW);
        deletion.setTargetId(row.getId());
        deletion.setTargetLabel(shorten(row.getOrderNumber(), 200));
        deletion.setAction(DeletionAction.HARD_DELETE);
        deletion.setAffectedCounts("Статус: "
                + row.getStatus().getDisplayName());
        deletion.setNote(shorten(trimToNull(note), 2000));
        deletion.setImpersonatedBy(shorten(impersonatedBy, 255));
        deletion.setActorId(actor == null ? null : actor.getId());
        deletion.setActorName(actor == null
                ? "Система"
                : shorten(actor.getFullName() == null
                        ? actor.getUsername()
                        : actor.getFullName(), 255));
        deletion.setPerformedAt(LocalDateTime.now());

        deletionRepository.save(deletion);
    }

    /* ================================================================
     * Служебное
     * ================================================================ */

    private DeletionPreview preview(DeletionTargetKind kind,
                                    Long id,
                                    String label,
                                    String subtitle,
                                    List<DeletionGroup> groups,
                                    List<DeletionWarning> warnings,
                                    DeletionAction action) {

        List<DeletionGroup> nonEmpty = groups.stream()
                .filter(group -> !group.isEmpty())
                .toList();

        List<DeletionWarning> sorted = new ArrayList<>(warnings);

        sorted.sort(java.util.Comparator
                .comparingInt((DeletionWarning warning) ->
                        warning.level().ordinal())
                .reversed());

        Set<DeletionGroupKind> defaultSelection =
                EnumSet.noneOf(DeletionGroupKind.class);

        nonEmpty.stream()
                .filter(group -> group.kind().isDefaultSelected())
                .forEach(group -> defaultSelection.add(group.kind()));

        return new DeletionPreview(
                kind,
                id,
                label,
                subtitle,
                nonEmpty,
                sorted,
                action,
                signature(kind, id, defaultSelection)
        );
    }

    /**
     * Заказ и все вложенные в него ЗНП, родитель первым.
     *
     * Берутся все дети, включая снятых с работы: ключ родителя стоит с
     * RESTRICT (V21), и мягко удалённый ЗНП всё равно удерживает
     * жёсткое удаление от завершения.
     *
     * Обход в ширину с защитой от цикла: колонка родителя формально
     * допускает кольцо (CHECK не выражает рекурсию, см. V21), и
     * зациклиться на нём значит уйти в бесконечный обход до таймаута
     * транзакции.
     */
    private List<ProductionOrder> orderSubtree(Long orderId) {

        List<ProductionOrder> subtree = new ArrayList<>();
        List<Long> visited = new ArrayList<>();

        visited.add(orderId);
        subtree.add(requireOrder(orderId));

        for (int index = 0; index < subtree.size(); index++) {

            Long current = subtree.get(index).getId();

            for (ProductionOrder child
                    : productionOrderRepository.findAllChildren(current)) {

                if (visited.contains(child.getId())) {
                    continue;
                }

                visited.add(child.getId());
                subtree.add(child);
            }
        }

        return subtree;
    }

    /**
     * Все заказы на производство, привязанные к заказу покупателя, —
     * выпуск и вложенные ЗНП, родитель первым.
     *
     * Заказы ищутся по основанию (V16), а обход идёт по колонке
     * родителя (V21): мягко удалённые записи остаются в дереве и
     * удерживают внешний ключ, поэтому фильтр «active» здесь не нужен.
     */
    private List<ProductionOrder> customerOrderSubtree(Long customerOrderId) {

        List<ProductionOrder> linked =
                productionOrderRepository.findAllByCustomerOrderId(customerOrderId);

        if (linked.isEmpty()) {
            return List.of();
        }

        Set<Long> linkedIds = linked.stream()
                .map(ProductionOrder::getId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());

        List<ProductionOrder> subtree = new ArrayList<>();
        List<Long> visited = new ArrayList<>();

        for (ProductionOrder candidate : linked) {
            boolean root = candidate.getParentProductionOrder() == null
                    || !linkedIds.contains(
                            candidate.getParentProductionOrder().getId());

            if (!root || candidate.getId() == null
                    || visited.contains(candidate.getId())) {
                continue;
            }

            visited.add(candidate.getId());
            subtree.add(candidate);
        }

        int index = 0;

        while (true) {

            while (index < subtree.size()) {

                Long current = subtree.get(index++).getId();

                if (current == null) {
                    continue;
                }

                for (ProductionOrder child
                        : productionOrderRepository.findAllChildren(current)) {

                    if (visited.contains(child.getId())) {
                        continue;
                    }

                    visited.add(child.getId());
                    subtree.add(child);
                }
            }

            /*
             * Защита от повреждённой колонки родителя: заказ, привязанный
             * к заказу покупателя, но не дошедший от корня, всё равно
             * обязан уйти вместе с ним.
             */
            ProductionOrder seed = linked.stream()
                    .filter(candidate -> candidate.getId() != null
                            && !visited.contains(candidate.getId()))
                    .findFirst()
                    .orElse(null);

            if (seed == null) {
                break;
            }

            visited.add(seed.getId());
            subtree.add(seed);
        }

        return subtree;
    }

    /**
     * Серийные номера заказа покупателя и номера, выданные его
     * заказам на производство.
     *
     * Выпущенный заказом номер может не иметь привязки к позиции заказа
     * (V45): номер создан непосредственно выпуском, и только жёсткое
     * удаление вместе с ЗНП забирает его из реестра.
     */
    private List<ProductSerial> customerOrderSerials(Long customerOrderId,
                                                     List<Long> productionOrderIds) {

        List<ProductSerial> serials = new ArrayList<>(
                productSerialRepository.findDetailsByCustomerOrderId(customerOrderId)
        );

        Set<Long> seen = serials.stream()
                .map(ProductSerial::getId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());

        if (!productionOrderIds.isEmpty()) {
            for (ProductSerial serial
                    : productSerialRepository.findByProductionOrderIds(productionOrderIds)) {

                if (serial.getId() == null || seen.add(serial.getId())) {
                    serials.add(serial);
                }
            }
        }

        return serials;
    }

    private ProductionOrder requireOrder(Long id) {
        return productionOrderRepository.findDetailedById(id)
                .orElseThrow(() -> new EntityNotFoundException(
                        "Заказ на производство не найден"
                ));
    }

    /**
     * Заказ покупателя, удалённый из базы.
     *
     * Берётся без фильтра «действующий»: мягко снятый заказ — как раз
     * то, что чаще всего и стирают, чтобы освободить номер.
     */
    private CustomerOrder requireCustomerOrder(Long id) {
        return customerOrderRepository.findAnyById(id)
                .orElseThrow(() -> new EntityNotFoundException(
                        "Заказ покупателя не найден"
                ));
    }

    private CellReceivingBatch requireBatch(Long id) {
        return batchRepository.findDetailedById(id)
                .orElseThrow(() -> new EntityNotFoundException(
                        "Партия оприходования не найдена"
                ));
    }

    /** Реквизиты заказа покупателя для строки предпросмотра. */
    private static String customerOrderSubtitle(CustomerOrder order) {

        StringBuilder subtitle = new StringBuilder(
                order.getStatus() == null
                        ? "Статус не задан"
                        : order.getStatus().getDisplayName());

        subtitle.append(" · ").append(order.getFormattedOrderDate());

        if (order.getCustomer() != null) {
            subtitle.append(" · ").append(order.getCustomer().getName());
        }

        return subtitle.toString();
    }

    private static String orderSubtitle(ProductionOrder order) {        StringBuilder subtitle = new StringBuilder(order.getLevelDisplayName());

        if (!order.isActive()) {
            subtitle.append(" · снят с работы");
        }

        subtitle.append(" · ").append(order.getStatusDisplayName());

        if (!"—".equals(order.getCustomerOrderNumber())) {
            subtitle.append(" · заказ покупателя ")
                    .append(order.getCustomerOrderNumber());
        }

        if (order.getParentProductionOrder() != null) {
            subtitle.append(" · внутри ").append(order.getParentOrderNumber());
        }

        return subtitle.toString();
    }

    private static String batchLabel(CellReceivingBatch batch) {
        return "ордер " + batch.getIncomingOrderNumber()
                + ", " + batch.getSupplierName();
    }

    private static String batchSubtitle(CellReceivingBatch batch) {
        return batch.getCellLabel()
                + " · " + batch.getNumberRangeLabel()
                + " · " + batch.getQuantity() + " шт."
                + " · " + batch.getStatusLabel();
    }

    private static String namesSuffix(List<String> names) {
        return names.isEmpty() ? "" : " (" + join(names) + ")";
    }

    private static String join(List<String> values) {
        return values.size() <= 6
                ? String.join(", ", values)
                : String.join(", ", values.subList(0, 6)) + " …";
    }

    private static String shorten(String value, int limit) {
        if (value == null) {
            return null;
        }

        return value.length() <= limit ? value : value.substring(0, limit);
    }

    private static String trimToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
