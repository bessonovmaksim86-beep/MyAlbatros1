package ru.company.production.service;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.company.production.entity.ProductionOrder;
import ru.company.production.entity.ProductType;
import ru.company.production.entity.ProductionOrderStatus;
import ru.company.production.entity.ScheduleRowStatus;
import ru.company.production.entity.ZnpKind;
import ru.company.production.entity.ZnpImportRow;
import ru.company.production.repository.OrderScheduleRowRepository;
import ru.company.production.repository.ProductionOrderItemRepository;
import ru.company.production.repository.ProductionOrderListItemView;
import ru.company.production.repository.ProductionOrderSerialRowView;
import ru.company.production.repository.ProductSerialRepository;
import ru.company.production.repository.SerialProductionOrderRepository;
import ru.company.production.repository.ZnpImportRowRepository;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Колонки списка заказов на производство и его фильтры.
 *
 * Колонка «Серийник(и)» больше не строится: её место заняли «Изделие
 * по выгрузке» и «Назначение» из строки выгрузки 1С (znp_import_rows),
 * из которой заказ и был заведён. Серийники заказа приходят из двух
 * разных мест, и это не дубли, а два разных факта
 * (см. SerialProductionOrder):
 *
 *   * выпуск (ЗП) — номера выпускаемых экземпляров из состава заказа
 *       (production_order_items.serial);
 *   * заказ-комплектующий (ЗНП) — датчики, в которые заказ вошёл
 *       (serial_production_orders): состава выпуска у него нет, его
 *       «серийники» — то, под что он комплектует.
 *
 * Источники читаются одним вызовом на всю страницу: список показывает
 * десятки заказов, и запрос на строку дал бы N+1.
 */
@Service
@RequiredArgsConstructor
public class ProductionOrderListEnrichmentService {

    private final ProductionOrderItemRepository productionOrderItemRepository;
    private final SerialProductionOrderRepository serialProductionOrderRepository;
    private final ProductSerialRepository productSerialRepository;
    private final ZnpImportRowRepository znpImportRowRepository;
    private final ZnpImportProductMatcher znpImportProductMatcher;
    private final OrderScheduleRowRepository orderScheduleRowRepository;

    /**
     * Готовые данные списка: строки после фильтров, перечень серийников
     * по идентификатору заказа, выпуски для селекта «Заказ на
     * производство», изделие и назначение заказа по его строке выгрузки
     * и дата окончания плана по идентификатору заказа.
     */
    public record Enriched(
            List<ProductionOrderListItemView> rows,
            Map<Long, String> serialsByOrder,
            List<ProductionOrderListItemView> releases,
            Map<Long, String> productDisplaysByOrder,
            Map<Long, String> rolesByOrder,
            Map<Long, String> znpNumbersByOrder,
            Map<Long, LocalDate> planEndDatesByOrder,
            Map<Long, List<String>> operationNamesByOrder
    ) {

        /**
         * Данные без колонок выгрузки и планирования — для кодов,
         * которым достаточно строк и серийников.
         */
        public Enriched(
                List<ProductionOrderListItemView> rows,
                Map<Long, String> serialsByOrder,
                List<ProductionOrderListItemView> releases) {

            this(rows, serialsByOrder, releases,
                    Map.of(), Map.of(), Map.of(), Map.of(), Map.of());
        }
    }

    /**
     * Собирает список по параметрам фильтра.
     *
     * Фильтры сужают список, а не уходят в drill-down: выпуск, статус и
     * тип изделия можно применить одновременно, пустой выбор оставляет
     * список без изменений.
     *
     * Тип изделия берётся из самих серийников: у выпуска это тип
     * выпускаемого экземпляра, у ЗНП — тип датчика, под который он
     * комплектует. Заказ без серийников под фильтр по типу не попадает
     * — показать его «датчиком» или «системой» нечем.
     *
     * Фильтр по выпуску работает по номеру родителя: проекция строки
     * (ProductionOrderListItemView) отдаёт parentOrderNumber, но не id
     * родителя, а раздувать проекцию ради одного селекта незачем.
     */
    @Transactional(readOnly = true)
    public Enriched enrich(
            List<ProductionOrderListItemView> rows,
            ProductType productType,
            ProductionOrderStatus status,
            Long releaseOrderId
    ) {

        List<ProductionOrderListItemView> releases = releasesOf(rows);

        if (rows == null || rows.isEmpty()) {
            return new Enriched(List.of(), Map.of(), releases);
        }

        /*
         * Номера читаются до фильтрации: фильтр по выпуску выбирает
         * номер выпуска по его id, а сам выпуск может не пройти
         * остальные условия — тогда строки остались бы без номера.
         */
        Map<Long, List<ProductionOrderSerialRowView>> serialRows =
                loadSerials(rows);

        String releaseNumber = releaseNumber(releases, releaseOrderId);

        List<ProductionOrderListItemView> filtered = new ArrayList<>();
        Map<Long, String> serialsByOrder = new LinkedHashMap<>();

        for (ProductionOrderListItemView row : rows) {

            if (status != null && row.getStatus() != status) {
                continue;
            }

            List<ProductionOrderSerialRowView> numbers =
                    serialRows.getOrDefault(row.getId(), List.of());

            if (productType != null
                    && !hasType(numbers, productType)) {
                continue;
            }

            if (releaseNumber != null
                    && !belongsToRelease(row, releaseNumber)) {
                continue;
            }

            filtered.add(row);
            serialsByOrder.put(row.getId(), join(numbers));
        }

        Map<Long, String> productDisplaysByOrder = new LinkedHashMap<>();
        Map<Long, String> rolesByOrder = new LinkedHashMap<>();
        Map<Long, String> znpNumbersByOrder = new LinkedHashMap<>();

        importViews(
                filtered,
                productDisplaysByOrder,
                rolesByOrder,
                znpNumbersByOrder
        );

        /*
         * Операции заказа из матрицы связок: заказ закрывает группу
         * комплектования, а в группе может стоять несколько операций
         * (V129). Колонка списка показывает все они — иначе заказ
         * комплектования ячеек терялся бы, когда на заказе стоит
         * только первая операция группы.
         */
        Map<Long, List<String>> operationNamesByOrder =
                operationNames(filtered);

        return new Enriched(
                filtered,
                serialsByOrder,
                releases,
                productDisplaysByOrder,
                rolesByOrder,
                znpNumbersByOrder,
                planEndDates(filtered),
                operationNamesByOrder
        );
    }

    /*
     * Изделие и назначение заказа по его строке выгрузки 1С.
     *
     * Заказ, заведённый из выгрузки, хранит ссылку на строку буфера
     * (znp_import_rows.production_order_id), а изделие и его
     * наименование остаются в самой строке: product_label, change_label
     * и extra_label. Назначение считается тем же правилом, что и на
     * странице привязки (ZnpImportService#role), — иначе список
     * показывал бы диспетчеру другое слово для одного и того же
     * заказа.
     *
     * Заказ без строки выгрузки (создан вручную) в карту не попадает:
     * колонки у него остаются прочерками.
     */
    private void importViews(
            List<ProductionOrderListItemView> rows,
            Map<Long, String> productDisplaysByOrder,
            Map<Long, String> rolesByOrder,
            Map<Long, String> znpNumbersByOrder) {

        Set<Long> orderIds = new LinkedHashSet<>();

        for (ProductionOrderListItemView row : rows) {

            if (row.getId() != null) {
                orderIds.add(row.getId());
            }
        }

        if (orderIds.isEmpty()) {
            return;
        }

        for (ZnpImportRow node : znpImportRowRepository
                .findByProductionOrderIdIn(orderIds)) {

            ProductionOrder order = node.getProductionOrder();

            if (order == null || order.getId() == null) {
                continue;
            }

            productDisplaysByOrder.put(
                    order.getId(),
                    ZnpImportService.productDisplay(node)
            );

            /*
             * Номер ЗНП из выгрузки 1С: дерево показывает его рядом
             * с номером заказа на производство, чтобы диспетчер видел
             * оба обозначения.
             */
            if (node.getOrderNumber() != null
                    && !node.getOrderNumber().isBlank()) {
                znpNumbersByOrder.put(
                        order.getId(), node.getOrderNumber()
                );
            }

            ZnpImportProductMatcher.ProductMatch match =
                    znpImportProductMatcher.match(
                            node.getProductLabel(),
                            node.getChangeLabel(),
                            node.getExtraLabel()
                    );

            rolesByOrder.put(
                    order.getId(),
                    ZnpImportService.role(
                            node,
                            node.getParentRow() == null ? 0 : 1,
                            match
                    )
            );
        }
    }

    /*
     * Дата окончания плана заказа на производство — «Срок» списка.
     *
     * План строится при взятии заказа в работу, и срок обязан читать
     * именно его, а не поле due_date карточки: диспетчер ставит заказ
     * в план, и дата, которую показывает планирование, и есть срок.
     *
     * Источников два (V43, V56):
     *
     *   * групповой и ремонтный заказ (зnpKind.requiresTechProcess)
     *       планирует работу по СВОЕМУ техпроцессу — строки графика
     *       привязаны к production_order_id;
     *   * заказ-комплектующий (комплектование) собственной ветви не
     *       имеет — его работу планирует заказ покупателя, и срок его
     *       операции ищется парой «customer_order_id + operation_id»;
     *   * выпуск верхнего уровня операции не имеет вовсе — его срок
     *       это конец плана всего заказа покупателя.
     *
     * Черновик (DRAFT) планом не считается: он ничего не занимает и
     * цеху не виден. Если плана нет, картой строка не покрывается, и
     * список оставляет заказу срок из карточки.
     */
    private Map<Long, LocalDate> planEndDates(
            List<ProductionOrderListItemView> rows) {

        Map<Long, LocalDate> byOrder = new LinkedHashMap<>();

        Set<Long> ownRouteIds = new LinkedHashSet<>();
        Set<Long> operationIds = new LinkedHashSet<>();

        Map<Long, List<Long>> wholeIdsByCustomer = new LinkedHashMap<>();
        Map<String, List<Long>> nestedIdsByKey = new LinkedHashMap<>();

        for (ProductionOrderListItemView row : rows) {

            ZnpKind kind = row.getZnpKind();

            if (kind != null && kind.requiresTechProcess()) {

                if (row.getId() != null) {
                    ownRouteIds.add(row.getId());
                }

                continue;
            }

            Long customerOrderId = row.getCustomerOrderId();

            if (customerOrderId == null || row.getId() == null) {
                continue;
            }

            Long operationId = row.getProductionOperationId();

            if (operationId == null) {
                wholeIdsByCustomer
                        .computeIfAbsent(
                                customerOrderId,
                                key -> new ArrayList<>())
                        .add(row.getId());
                continue;
            }

            operationIds.add(operationId);

            nestedIdsByKey
                    .computeIfAbsent(
                            customerOrderId + ":" + operationId,
                            key -> new ArrayList<>())
                    .add(row.getId());
        }

        if (!ownRouteIds.isEmpty()) {
            for (OrderScheduleRowRepository.PlanEndDateView row
                    : orderScheduleRowRepository
                    .findPlanEndDatesOfProductionOrders(
                            ScheduleRowStatus.CONFIRMED, ownRouteIds)) {

                byOrder.put(row.getOrderId(), row.getEndDate());
            }
        }

        if (!wholeIdsByCustomer.isEmpty()) {
            for (OrderScheduleRowRepository.PlanEndDateView row
                    : orderScheduleRowRepository
                    .findPlanEndDatesOfCustomerOrders(
                            ScheduleRowStatus.CONFIRMED,
                            wholeIdsByCustomer.keySet())) {

                for (Long orderId : wholeIdsByCustomer.getOrDefault(
                        row.getOrderId(), List.of())) {

                    byOrder.put(orderId, row.getEndDate());
                }
            }
        }

        if (operationIds.isEmpty()) {
            return byOrder;
        }

        Set<Long> customerOrderIds = new LinkedHashSet<>();

        for (String key : nestedIdsByKey.keySet()) {
            customerOrderIds.add(Long.valueOf(
                    key.substring(0, key.indexOf(':'))));
        }

        for (OrderScheduleRowRepository.PlanOperationEndDateView row
                : orderScheduleRowRepository
                .findPlanEndDatesOfOrderOperations(
                        ScheduleRowStatus.CONFIRMED,
                        customerOrderIds,
                        operationIds)) {

            /*
             * Ключ ветви — пара «заказ покупателя + операция», и одна
             * пара плана относится ко всем вложенным заказам того же
             * изделия: график их не различает. Дата у пары одна,
             * поэтому её пишут всем заказам ключа.
             */
            for (Long orderId : nestedIdsByKey.getOrDefault(
                    row.getOrderId() + ":" + row.getOperationId(),
                    List.of())) {

                byOrder.put(orderId, row.getEndDate());
            }
        }

        return byOrder;
    }

    /*
     * Выпуски (ЗП) того же списка — источник варианта для селекта
     * «Заказ на производство». Отдельный запрос не нужен: раздел и так
     * читает верхние уровни, а групповые заказы в этот набор не входят
     * (их строки помечены как комплектующие).
     */
    private List<ProductionOrderListItemView> releasesOf(
            List<ProductionOrderListItemView> rows) {

        if (rows == null) {
            return List.of();
        }

        return rows.stream()
                .filter(row -> !row.isComponent())
                .toList();
    }

    /*
     * Серийники всех строк страницы двумя запросами — по выпускам и по
     * заказам-комплектующим. Заказ может оказаться в обоих: выпуск,
     * который сам вошёл в чужое изделие, перечисляет и свои номера, и
     * датчики — объединение держит это в одной клетке без повторов.
     */
    private Map<Long, List<ProductionOrderSerialRowView>> loadSerials(
            List<ProductionOrderListItemView> rows) {

        List<Long> orderIds = rows.stream()
                .map(ProductionOrderListItemView::getId)
                .filter(Objects::nonNull)
                .toList();

        if (orderIds.isEmpty()) {
            return Map.of();
        }

        Map<Long, List<ProductionOrderSerialRowView>> grouped =
                new LinkedHashMap<>();

        append(
                grouped,
                productionOrderItemRepository
                        .findSerialsByOrderIds(orderIds)
        );

        append(
                grouped,
                serialProductionOrderRepository
                        .findSerialsByOrderIds(orderIds)
        );

        /*
         * Серийник системы головного ЗНП: он выпущен этим заказом
         * (issued_production_order_id), но в состав выпуска не входит и
         * в связях serial_production_orders его нет (у системы нет
         * операций комплектования). Без этого источника у головного
         * ЗНП колонка оставалась бы прочерком.
         */
        append(
                grouped,
                productSerialRepository
                        .findSerialsIssuedByOrderIds(orderIds)
        );

        return grouped;
    }

    /*
     * Операции набора заказов из матрицы связок «серийник + операция
     * → заказ» (SerialProductionOrder, V20/V129). Один пакетный
     * запрос на всю страницу; без него список показывал бы только
     * первую операцию заказа (productionOperation), и остальные
     * операции группы комплектования терялись бы из вида.
     */
    private Map<Long, List<String>> operationNames(
            List<ProductionOrderListItemView> rows) {

        List<Long> orderIds = rows.stream()
                .map(ProductionOrderListItemView::getId)
                .filter(Objects::nonNull)
                .toList();

        if (orderIds.isEmpty()) {
            return Map.of();
        }

        Map<Long, List<String>> grouped = new LinkedHashMap<>();

        for (SerialProductionOrderRepository.OrderOperationRowView row
                : serialProductionOrderRepository
                        .findOperationNamesByOrderIds(orderIds)) {

            if (row.getOrderId() == null
                    || row.getOperationName() == null
                    || row.getOperationName().isBlank()) {
                continue;
            }

            List<String> names = grouped.computeIfAbsent(
                    row.getOrderId(),
                    key -> new ArrayList<>()
            );

            if (!names.contains(row.getOperationName())) {
                names.add(row.getOperationName());
            }
        }

        return grouped;
    }

    private void append(
            Map<Long, List<ProductionOrderSerialRowView>> grouped,
            List<ProductionOrderSerialRowView> rows) {

        for (ProductionOrderSerialRowView row : rows) {

            if (row.getOrderId() == null) {
                continue;
            }

            grouped
                    .computeIfAbsent(
                            row.getOrderId(),
                            key -> new ArrayList<>())
                    .add(row);
        }
    }

    private boolean hasType(
            List<ProductionOrderSerialRowView> numbers,
            ProductType productType) {

        for (ProductionOrderSerialRowView number : numbers) {

            if (number.getProductType() == productType) {
                return true;
            }
        }

        return false;
    }

    /*
     * Номер выпуска по его идентификатору. null — фильтр не выбран;
     * пустая строка — выпуск выбран, но в текущем наборе строк его нет
     * (заказ снят с активности): условие заведомо невыполнимо, и список
     * обязан опустеть, а не показать всё подряд.
     */
    private String releaseNumber(
            List<ProductionOrderListItemView> releases,
            Long releaseOrderId) {

        if (releaseOrderId == null) {
            return null;
        }

        for (ProductionOrderListItemView release : releases) {

            if (releaseOrderId.equals(release.getId())) {
                return release.getNumber();
            }
        }

        return "";
    }

    /*
     * Заказ относится к выбранному выпуску: сам выпуск либо вложенный
     * в него заказ. Сравнение по номеру — см. комментарий enrich().
     */
    private boolean belongsToRelease(
            ProductionOrderListItemView row,
            String releaseNumber) {

        if (releaseNumber.isEmpty()) {
            return false;
        }

        if (releaseNumber.equals(row.getNumber())) {
            return true;
        }

        String parent = row.getParentOrderNumber();

        return parent != null && releaseNumber.equals(parent);
    }

    /*
     * Перечень через запятую без повторов: один и тот же датчик мог
     * попасть в выборку из обоих источников.
     */
    private String join(List<ProductionOrderSerialRowView> numbers) {

        if (numbers.isEmpty()) {
            return "—";
        }

        Set<String> distinct = new LinkedHashSet<>();

        for (ProductionOrderSerialRowView number : numbers) {

            String full = number.getFullNumber();

            if (full != null) {
                distinct.add(full);
            }
        }

        return distinct.isEmpty() ? "—" : String.join(", ", distinct);
    }
}