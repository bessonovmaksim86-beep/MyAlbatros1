package ru.company.production.service;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.company.production.entity.AppUser;
import ru.company.production.entity.CustomerOrder;
import ru.company.production.entity.Operation;
import ru.company.production.entity.OperationName;
import ru.company.production.entity.OrderScheduleRow;
import ru.company.production.entity.ProductionOrder;
import ru.company.production.entity.ProductSerial;
import ru.company.production.repository.OrderScheduleRowRepository;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Приёмка на склад готовой продукции (СГП).
 *
 * Раздел показывает строки графика подразделения СГП с операцией типа
 * RECEIVING — это финальная операция маршрута, которой выпуск изделия
 * завершается на складе готовой продукции. Склад принимает готовые
 * датчики и системы, дошедшие до конца маршрута.
 *
 * Отбор идёт по паре «тип операции + подразделение» (RECEIVING +
 * FINISHED_PRODUCT_WAREHOUS), как и у приёмки склада полуфабрикатов
 * ({@link ZnpAcceptanceService}). Берутся только строки в плане
 * (CONFIRMED) с активным основанием и без даты факта.
 *
 * Проведение строки использует тот же механизм, что и «Мои операции»:
 * {@link WorkshopDistributionService#completeRow} записывает дату
 * факта, а {@link FinishedProductClosureService#onRowCompleted}
 * закрывает ЗНП, дождавшиеся всех своих датчиков.
 */
@Service
@RequiredArgsConstructor
public class SgpAcceptanceService {

    private static final DateTimeFormatter DATE_FORMAT =
            DateTimeFormatter.ofPattern("dd.MM.yyyy");

    private final OrderScheduleRowRepository scheduleRowRepository;
    private final WorkshopDistributionService distributionService;
    private final FinishedProductClosureService closureService;
    private final CustomerOrderSuspensionService suspensionService;

    /**
     * Непроведённые строки приёмки на склад СГП — список раздела.
     */
    public List<SgpAcceptanceRow> findAcceptanceRows() {
        List<OrderScheduleRow> rows = scheduleRowRepository.findSgpReceivingRows();

        List<SgpAcceptanceRow> result = new ArrayList<>();

        for (OrderScheduleRow row : rows) {
            result.add(toView(row));
        }

        return result;
    }

    /**
     * Проведение строки приёмки: склад принимает готовое изделие.
     *
     * Проверка возможности проведения выполняется до обращения к
     * сервису распределения: отменённая или приостановленная строка
     * не должна проводиться. После проведения вызывается хук СГП,
     * который закрывает ЗНП, дождавшиеся всех своих датчиков.
     *
     * @param rowId идентификатор строки графика
     * @param user сотрудник, проводящий приёмку
     */
    @Transactional
    public void acceptRow(Long rowId, AppUser user) {
        if (rowId == null) {
            throw new IllegalArgumentException("Не указана строка приёмки");
        }

        suspensionService.assertRowOperable(rowId);
        distributionService.completeRow(rowId, user);
        closureService.onRowCompleted(rowId);
    }

    /**
     * Представление строки приёмки для шаблона.
     */
    public record SgpAcceptanceRow(
            Long rowId,
            String operationName,
            String customerOrderNumber,
            String productionOrderNumber,
            String productName,
            String serialNumber,
            LocalDate plannedDate,
            String plannedDateLabel
    ) {
        public static SgpAcceptanceRow of(OrderScheduleRow row) {
            return new SgpAcceptanceRow(
                    row.getId(),
                    operationName(row),
                    customerOrderNumber(row),
                    productionOrderNumber(row),
                    productName(row),
                    serialNumber(row),
                    row.getPlannedDate(),
                    row.getPlannedDate() == null ? "" : row.getPlannedDate().format(DATE_FORMAT)
            );
        }

        private static String operationName(OrderScheduleRow row) {
            Operation operation = row.getOperation();
            if (operation == null) {
                return "";
            }
            OperationName name = operation.getOperationName();
            return name == null ? "" : Objects.toString(name.getName(), "");
        }

        private static String customerOrderNumber(OrderScheduleRow row) {
            CustomerOrder order = row.getCustomerOrder();
            return order == null ? "" : Objects.toString(order.getNumber(), "");
        }

        private static String productionOrderNumber(OrderScheduleRow row) {
            ProductionOrder order = row.getProductionOrder();
            if (order == null) {
                return "";
            }
            // У заказа на производство номер может быть пуст, тогда берём номер заказа покупателя
            String number = order.getNumber();
            if (number != null && !number.isBlank()) {
                return number;
            }
            return Objects.toString(order.getCustomerOrderNumber(), "");
        }

        private static String productName(OrderScheduleRow row) {
            ProductSerial serial = row.getInstanceSerial();
            if (serial == null) {
                return "";
            }
            return Objects.toString(serial.getDisplayName(), "");
        }

        private static String serialNumber(OrderScheduleRow row) {
            ProductSerial serial = row.getInstanceSerial();
            return serial == null ? "" : Objects.toString(serial.getFullNumber(), "");
        }
    }

    private SgpAcceptanceRow toView(OrderScheduleRow row) {
        return SgpAcceptanceRow.of(row);
    }
}