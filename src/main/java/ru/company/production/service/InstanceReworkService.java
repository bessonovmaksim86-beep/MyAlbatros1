package ru.company.production.service;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.company.production.entity.OrderScheduleRow;
import ru.company.production.entity.ReworkReturn;
import ru.company.production.repository.ControlReturnRepository;
import ru.company.production.repository.ReworkReturnRepository;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Состояние доработки экземпляра — единый признак блокировки.
 *
 * Возврат с контроля запускает цикл, у которого четыре ступени: БТК
 *Signal вернула изделие, начальник цеха отметил операции переделки,
 * мастер их распределил, исполнитель провёл. До последней ступени
 * позиция не имеет ни своего результата, ни закрытого брака, поэтому
 * проводить её, отправлять в изолятор или возвращать на доработку
 * второй раз нельзя — любое из этих действий переписало бы маршрут
 * изделия, по которому решение ещё не принято.
 *
 * Признак держится в одном сервисе намеренно. Список работ считает
 * право проведения, панель контроля решает по нему, какие чекбоксы
 * рисовать, а проверка возврата обязана отвергнуть то же самое на
 * сервере. Держи его в трёх местах — и первое же изменение порядка
 * показало бы кнопку там, где сервер отвечает отказом, или наоборот:
 * работу нельзя было бы провести, хотя препятствие уже снято.
 *
 * Основание блокировки — незакрытый возврат ЛЮБОЙ строки экземпляра,
 * а не только самой строки: БТК возвращает изделие целиком, и
 * переделка монтажа касается контроля того же изделия. Ключ
 * экземпляра тот же, что у {@code ControlReturnService} и
 * {@code ReworkReturnService}: «основание плана + позиция + номер
 * внутри позиции».
 *
 * Исключение — строки, которые цех сам отметил на переделку: их
 * повторное проведение и есть закрытие доработки. Заблокировать их
 * означало бы запереть цикл намертво.
 */
@Service
@RequiredArgsConstructor
public class InstanceReworkService {

    private final ControlReturnRepository controlReturnRepository;
    private final ReworkReturnRepository reworkReturnRepository;

    /**
     * Строки, чья переделка не завершена: проводить и перемещать
     * нельзя.
     *
     * Считается одним пакетом на весь список, а не построчно: панель
     * экземпляров раскрывается на десятки строк графика, и три
     * запроса на каждую превратили бы один экран в сотни обращений
     * к базе.
     *
     * Сигналы барьерных подразделений в основании не участвуют (см.
     * {@link ReworkReturnOwnerService#BARRIER_SERVICES}): переделку
     * закрывает повторное проведение работы цеха, а склад и контроль
     * свою строку так не закрывают. Открытый сигнал на строке контроля
     * блокировал бы проведение именно той операции, которая его и
     * закрывает, — экземпляр зависал бы навсегда.
     */
    @Transactional(readOnly = true)
    public Set<Long> incompleteRowIds(Collection<Long> rowIds) {

        if (rowIds == null || rowIds.isEmpty()) {
            return Set.of();
        }

        List<Long> ids = List.copyOf(new LinkedHashSet<>(rowIds));

        Set<Long> blocked = new LinkedHashSet<>(
                controlReturnRepository.findRowIdsOfSignaledInstances(
                        ids, ReworkReturnOwnerService.BARRIER_SERVICES));

        blocked.addAll(
                reworkReturnRepository.findRowIdsOfReworkInstances(ids));

        /*
         * Отмеченные цехом операции из блокировки выпадают: без этого
         * переделку нельзя было бы закрыть, а возврат повис бы над
         * сделанной работой.
         */
        blocked.removeAll(
                reworkReturnRepository.findRowIdsWithOpenReturn(ids));

        return blocked;
    }

    /**
     * Ближайшая непроведённая операция экземпляра, снятая на доработку
     * раньше указанной строки, — подпись причины блокировки.
     *
     * <p>Отправка изделия в предшествующий цех снимает проведение с его
     * операций, и до их повторного проведения маршрут изделия не пройден.
     * Свои операции, идущие после снятой чужой работы, проводить нельзя:
     * иначе цех закрыл бы этап над изделием, которое никто не переделал,
     * и передал бы его в БТК по прежнему факту — ровно та ошибка, из-за
     * которой маршрут расходится с отчётом.
     *
     * <p>Порядок задаётся маршрутом ({@code seq}), а не зависимостями
     * техпроцесса: возврат назад касается участка маршрута, и между
     * операциями разных цехов зависимость может быть не задана.
     *
     * <p>Правило читается и списком, и проведением: подпись «ждёт: ...»
     * в «Моих операциях» и отказ сервера обязаны совпадать.
     *
     * @return строка → наименование блокирующей операции; свободных
     *         строк в карте нет
     */
    @Transactional(readOnly = true)
    public Map<Long, String> reworkPredecessorLabels(
            List<OrderScheduleRow> rows
    ) {
        if (rows == null || rows.isEmpty()) {
            return Map.of();
        }

        List<Long> ids = new ArrayList<>();

        for (OrderScheduleRow row : rows) {
            if (row != null && row.getId() != null) {
                ids.add(row.getId());
            }
        }

        if (ids.isEmpty()) {
            return Map.of();
        }

        List<ReworkReturn> open =
                reworkReturnRepository.findOpenOfInstancesOfRows(ids);

        if (open.isEmpty()) {
            return Map.of();
        }

        /*
         * Самая ранняя снятая и ещё не проведённая строка экземпляра
         * держит всё, что идёт после неё. Проведённые строки в расчёт
         * не входят: их возврат уже закрыт повторным проведением, и
         * следующая по маршруту работа разблокирована.
         */
        Map<String, Integer> earliestSeq = new LinkedHashMap<>();
        Map<String, String> earliestLabel = new LinkedHashMap<>();

        for (ReworkReturn ret : open) {

            OrderScheduleRow other = ret.getScheduleRow();

            if (other == null || other.getCompletedAt() != null) {
                continue;
            }

            String key = instanceKeyOf(other);
            int seq = seqOf(other);

            Integer current = earliestSeq.get(key);

            if (current == null || seq < current) {
                earliestSeq.put(key, seq);
                earliestLabel.put(key, operationLabelOf(other));
            }
        }

        if (earliestSeq.isEmpty()) {
            return Map.of();
        }

        Map<Long, String> result = new LinkedHashMap<>();

        for (OrderScheduleRow row : rows) {

            if (row == null || row.getId() == null
                    || row.getCompletedAt() != null) {
                continue;
            }

            Integer earliest = earliestSeq.get(instanceKeyOf(row));

            if (earliest == null || seqOf(row) <= earliest) {
                continue;
            }

            result.put(row.getId(), earliestLabel.get(instanceKeyOf(row)));
        }

        return result;
    }

    /*
     * Ключ экземпляра: основание плана, позиция и номер внутри позиции.
     * Тот же, что у карточек доработки и блокировки проведения.
     */
    private static String instanceKeyOf(OrderScheduleRow row) {

        if (row.getCustomerOrder() != null
                && row.getCustomerOrder().getId() != null) {
            return "co:" + row.getCustomerOrder().getId()
                    + ":" + positionOf(row)
                    + ":" + indexOf(row);
        }

        if (row.getProductionOrder() != null
                && row.getProductionOrder().getId() != null) {
            return "po:" + row.getProductionOrder().getId()
                    + ":" + positionOf(row)
                    + ":" + indexOf(row);
        }

        return "row:" + row.getId();
    }

    private static int positionOf(OrderScheduleRow row) {
        return row.getItemPosition() == null ? 0 : row.getItemPosition();
    }

    private static int indexOf(OrderScheduleRow row) {
        return row.getInstanceIndex() == null ? 0 : row.getInstanceIndex();
    }

    private static int seqOf(OrderScheduleRow row) {
        return row.getSeq() == null ? 0 : row.getSeq();
    }

    private static String operationLabelOf(OrderScheduleRow row) {

        if (row.getOperation() == null
                || row.getOperation().getOperationName() == null) {
            return null;
        }

        return row.getOperation().getOperationName().getName();
    }
}
