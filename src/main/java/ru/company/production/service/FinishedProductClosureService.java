package ru.company.production.service;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.company.production.entity.CustomerOrder;
import ru.company.production.entity.OrderScheduleRow;
import ru.company.production.entity.OperationTypeCode;
import ru.company.production.entity.ProductSerial;
import ru.company.production.entity.ProductSerialStatus;
import ru.company.production.entity.ProductionItemLink;
import ru.company.production.entity.ProductionOrder;
import ru.company.production.entity.ProductionOrderStatus;
import ru.company.production.entity.SerialProductionOrder;
import ru.company.production.repository.OrderScheduleRowRepository;
import ru.company.production.repository.ProductSerialRepository;
import ru.company.production.repository.ProductionItemLinkRepository;
import ru.company.production.repository.ProductionOrderRepository;
import ru.company.production.repository.ProductionOrderSerialProjection;
import ru.company.production.repository.SerialProductionOrderRepository;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Закрытие заказов-комплектующих (ЗНП) по проведению на СГП.
 *
 * Правило: ЗНП закрывается тогда, когда ВСЕ входящие в него датчики
 * проведены складом готовой продукции. СГП — всегда последний этап
 * маршрута, поэтому его проведение и есть факт «датчик закончен», и
 * другого основания для закрытия у комплектующего нет.
 *
 * Правило одинаково работает для обоих уровней ЗНП:
 *
 *   * верхний (привязан к датчику/номеру) комплектует группу датчиков —
 *     ждёт, пока дойдут все;
 *   * нижний (привязан к операции комплектования датчика) работает над
 *     одним датчиком — для него «все датчики» это один, и он
 *     закрывается тем же вызовом.
 *
 * Дерево вниз отсюда не обходится: у каждого узла свой перечень
 * датчиков и своё основание закрытия, и связь с серийником есть у
 * обоих уровней, поэтому каждый закрывается сам. Каскад остаётся
 * инструментом диспетчера (закрыть выпуск — закрыть всё внутри).
 *
 * Класс вынесен из ProductionOrderService намеренно: тот отвечает за
 * заголовок заказа и выпуск номеров, а здесь — закрытие по внешнему
 * событию цеха. Оба сервиса не зависят друг от друга, поэтому
 * циклической связи нет.
 */
@Service
@RequiredArgsConstructor
public class FinishedProductClosureService {

    /**
     * Код подразделения «склад готовой продукции» (V2).
     *
     * В справочнике он записан без финальной «E» — сверять строго с
     * данными V2. СГП отличается от прочих складов подразделением, а
     * не типом операции, поэтому признак читается именно отсюда.
     */
    public static final String SGP_UNIT_CODE = "FINISHED_PRODUCT_WAREHOUS";

    /**
     * Типы операций, которые считаются комплектованием склада.
     *
     * Тот же перечень, что у разделов склада комплектования: заказ
     * закрывается, когда проведены все строки этих типов, а операции
     * получения комплектации в него не входят — их проводит цех.
     */
    private static final List<String> KITTING_TYPE_CODES = java.util.stream.Stream
            .concat(
                    OperationTypeCode.kittingCodes().stream(),
                    java.util.stream.Stream.of(OperationTypeCode.KIT_RECEIPT)
            )
            .map(Enum::name)
            .toList();

    private final OrderScheduleRowRepository scheduleRowRepository;
    private final ProductionOrderRepository productionOrderRepository;
    private final SerialProductionOrderRepository serialProductionOrderRepository;
    private final WorkshopDistributionSerialService distributionSerialService;

    /*
     * Состав системы (V104/V17): склад проводит изделие, а его датчики
     * и прибор заканчивают путь внутри него — отдельного проведения
     * складом у них больше нет, и без этого их комплектующие повисли
     * бы открытыми навсегда.
     */
    private final ProductionItemLinkRepository itemLinkRepository;
    private final ProductSerialRepository serialRepository;

    /**
     * Проведение экземпляра: если его провёл СГП — закрывает ЗНП,
     * дождавшиеся всех своих датчиков.
     *
     * Вызывается сразу после того, как строка графика получила дату
     * факта. Строка читается заново: закрытие опирается на записанный
     * факт, а не на состояние, известное вызывающему коду. Проверка
     * зависимостей маршрута выполнена до проведения, так что СГП-строка
     * действительно последняя у своего экземпляра.
     *
     * Для любого другого подразделения метод ничего не делает — признак
     * СГП проверяется первым и дешёвым.
     */
    @Transactional
    public void onRowCompleted(Long rowId) {

        if (rowId == null) {
            return;
        }

        OrderScheduleRow row =
                scheduleRowRepository.findById(rowId).orElse(null);

        if (!isSgpRow(row)) {
            return;
        }

        CustomerOrder customerOrder = row.getCustomerOrder();

        if (customerOrder == null || customerOrder.getId() == null) {
            return;
        }

        Long serialId = instanceIdOf(row);

        /*
         * Серийника нет — выпуска ещё нет, а без номера нельзя ни найти
         * комплектующие этого датчика, ни опознать его среди прочих
         * датчиков группы. Закрыть нечего, выходим молча: ситуация
         * штатная для заказа, который планируется до выпуска.
         */
        if (serialId == null) {
            return;
        }

        Set<Long> sgpDone = sgpCompletedSerialIds(customerOrder.getId());

        /*
         * Состав изделий, проведённых складом (V104): у датчика и
         * прибора, вошедших в систему, своего проведения складом
         * больше нет — их путь закончился внутри изделия. Без этого
         * их комплектующие остались бы открытыми, а кладовщик видел бы
         * номер на полке рядом с изделием, которое его поглотило.
         */
        Set<Long> composition = closeCompositionOf(sgpDone);

        /*
         * Дошедшими считаются и сами изделия, и их состав: комплектующий
         * закрывается по факту «все его датчики закончены», а закончить
         * датчик могла именно система.
         */
        Set<Long> reached = new HashSet<>(sgpDone);
        reached.addAll(composition);

        Set<Long> targets = new LinkedHashSet<>();
        targets.add(serialId);
        targets.addAll(composition);

        for (Long member : targets) {
            closeComponentOrders(member, reached);
        }
    }

    /**
     * Проведение комплектования склада: закрывает заказ-комплектующий,
     * у которого проведены ВСЕ входящие комплектования.
     *
     * Правило новое: ЗНП, разбитый на несколько комплектований
     * («комплектование ячеек» и «комплектование материалов»),
     * считается выполненным только когда закрыт каждый его раздел.
     * Операции при этом считаются выполненными независимо: начальник
     * цеха может получить готовые части по отдельности, а заказ
     * закрывается по последнему из них.
     *
     * Основание закрытия здесь — факт проведения строк графика, а не
     * СГП: склад комплектования завершает работу раньше, и держать
     * заказ «в работе» после последнего комплектования незачем.
     */
    @Transactional
    public void onKittingRowCompleted(Long rowId) {

        if (rowId == null) {
            return;
        }

        OrderScheduleRow row =
                scheduleRowRepository.findById(rowId).orElse(null);

        if (row == null || row.getProductionOrder() == null) {
            return;
        }

        ProductionOrder order = row.getProductionOrder();

        if (order.getId() == null || isClosed(order.getStatus())) {
            return;
        }

        if (scheduleRowRepository.countOpenKittingRows(
                order.getId(), KITTING_TYPE_CODES) > 0) {
            return;
        }

        order.setStatus(ProductionOrderStatus.DONE);

        productionOrderRepository.save(order);
    }

    /**
     * Закрыть комплектующие, дождавшиеся своих изделий.
     *
     * Тот же критерий, что держал метод до выделения: заказ закрывается,
     * когда каждый входящий в него номер провёл СГП.
     */
    private void closeComponentOrders(Long serialId, Set<Long> reached) {

        List<SerialProductionOrder> entered =
                serialProductionOrderRepository
                        .findDetailsBySerialId(serialId);

        for (SerialProductionOrder link : entered) {

            ProductionOrder component = link.getProductionOrder();

            if (component == null || isClosed(component.getStatus())) {
                continue;
            }

            if (allSerialsReachedSgp(component.getId(), reached)) {
                component.setStatus(ProductionOrderStatus.DONE);
                productionOrderRepository.save(component);
            }
        }
    }

    /**
     * Закрыть состав проведённых складом систем.
     *
     * Составной части выставляется тот же статус «собран», что и
     * изделию: её маршрут кончился входом в изделие, и держать её
     * «в работе» означало бы вечный хвост в реестре и на складе.
     *
     * @param systemIds экземпляры, проведённые складом готовой
     *                  продукции; не-системы просто не дадут состава
     * @return идентификаторы составных частей — они считаются
     *         дошедшими наравне с изделиями
     */
    private Set<Long> closeCompositionOf(Set<Long> systemIds) {

        if (systemIds.isEmpty()) {
            return Set.of();
        }

        Set<Long> members = new HashSet<>();

        for (ProductionItemLink link
                : itemLinkRepository.findCompositionsOfParents(systemIds)) {

            ProductSerial child = link.getChildSerial();

            if (child == null || child.getId() == null) {
                continue;
            }

            members.add(child.getId());

            if (child.getStatus() == ProductSerialStatus.DONE) {
                continue;
            }

            child.setStatus(ProductSerialStatus.DONE);
            serialRepository.save(child);
        }

        return members;
    }

    /** Экземпляр проводится складом готовой продукции. */
    private boolean isSgpRow(OrderScheduleRow row) {
        return row != null
                && row.getOrganizationUnit() != null
                && SGP_UNIT_CODE.equals(row.getOrganizationUnit().getCode());
    }

    /**
     * Датчик, к которому относится строка графика.
     *
     * Строка плана серийного номера не хранит (V43), поэтому номер
     * достаётся тем же сопоставлением «заказ + позиция + индекс
     * экземпляра → позиция выпуска», что и экран распределения.
     */
    private Long instanceIdOf(OrderScheduleRow row) {

        /*
         * Экземпляр может быть подписан системой (V104): после
         * привязки изделием строки считается она, а не i-й номер
         * выпуска. Резолвинг выпуска про подпись не знает — он
         * обслуживает экраны распределения, — поэтому подпись
         * читается здесь первой.
         */
        if (row.getInstanceSerial() != null) {
            return row.getInstanceSerial().getId();
        }

        Map<Long, ProductionOrderSerialProjection> resolved =
                distributionSerialService.resolve(List.of(row));

        ProductionOrderSerialProjection projection =
                resolved.get(row.getId());

        return projection == null ? null : projection.getSerialId();
    }

    /**
     * Датчики заказа покупателя, проведённые складом готовой продукции.
     *
     * Факт берётся из проведённых СГП-строк заказа, а серийник к ним
     * подвязывает тот же резолвинг выпуска. Пакетно: один запрос строк
     * и один запрос серийников на заказ, а не по обращению на датчик.
     *
     * Строки, подписанные системой, дают её номер: изделие провёл
     * склад, и именно оно дошло до финала, а не датчик, вошедший в
     * него (V104).
     *
     * Датчик без серийника (выпуск не создан) в множество не попадает,
     * поэтому закрытие откладывается, а не наступает раньше времени:
     * консервативная сторона ошибки предпочтительна — закрытый заказ
     * пришлось бы «открывать» обратно.
     */
    private Set<Long> sgpCompletedSerialIds(Long customerOrderId) {

        List<OrderScheduleRow> rows =
                scheduleRowRepository.findCompletedSgpByCustomerOrder(
                        customerOrderId, SGP_UNIT_CODE);

        if (rows.isEmpty()) {
            return Set.of();
        }

        Set<Long> serialIds = new HashSet<>();
        List<OrderScheduleRow> unsigned = new ArrayList<>();

        for (OrderScheduleRow row : rows) {

            if (row.getInstanceSerial() != null
                    && row.getInstanceSerial().getId() != null) {
                serialIds.add(row.getInstanceSerial().getId());
                continue;
            }

            unsigned.add(row);
        }

        if (unsigned.isEmpty()) {
            return serialIds;
        }

        for (ProductionOrderSerialProjection projection
                : distributionSerialService.resolve(unsigned).values()) {

            if (projection.getSerialId() != null) {
                serialIds.add(projection.getSerialId());
            }
        }

        return serialIds;
    }

    /**
     * Все ли датчики заказа проведены на СГП.
     *
     * Датчики читаются из связи «заказ ⇄ изделие»: она и есть состав
     * группы. Пустая связь означает, что заказ ни к одному датчику не
     * привязан, — закрывать по СГП такой не за что.
     */
    private boolean allSerialsReachedSgp(
            Long productionOrderId,
            Set<Long> sgpDone
    ) {
        List<SerialProductionOrder> members =
                serialProductionOrderRepository
                        .findByProductionOrderId(productionOrderId);

        if (members.isEmpty()) {
            return false;
        }

        for (SerialProductionOrder member : members) {

            ProductSerial serial = member.getSerial();

            if (serial == null
                    || serial.getId() == null
                    || !sgpDone.contains(serial.getId())) {
                return false;
            }
        }

        return true;
    }

    /** Закрытый статус: его не перезаписывать — это уже запись истории. */
    private static boolean isClosed(ProductionOrderStatus status) {
        return status == ProductionOrderStatus.DONE
                || status == ProductionOrderStatus.CANCELLED;
    }
}
