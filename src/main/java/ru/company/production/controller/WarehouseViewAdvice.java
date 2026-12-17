package ru.company.production.controller;

import lombok.RequiredArgsConstructor;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ModelAttribute;
import ru.company.production.entity.AppUser;
import ru.company.production.entity.Role;
import ru.company.production.repository.UserRepository;
import ru.company.production.service.BvkAcceptanceService;
import ru.company.production.service.CellReceivingService;
import ru.company.production.service.DeviceZnpAcceptanceService;
import ru.company.production.service.InstrumentKittingService;
import ru.company.production.service.ModuleRoutes;
import ru.company.production.service.QuarantineTransferService;
import ru.company.production.service.QuarantineTransferService.Section;
import ru.company.production.service.SubassemblyKittingService;
import ru.company.production.service.WarehouseKittingService;
import ru.company.production.service.WarehouseScrapService;
import ru.company.production.service.ZnpAcceptanceService;

import java.util.Locale;

/**
 * Данные текущего сотрудника склада для всех страниц модуля:
 * верхняя панель, счётчик незакрытых приходов и счётчик партий,
 * ожидающих приёмки с БВК, в боковом меню.
 *
 * Счётчики нужны на каждой странице: партия, по которой номера
 * напечатаны, но ещё не отсканированы, оставляет в реестре резерв, а
 * партия, вернувшаяся от БВК, ждёт кладовщика — и увидеть это нужно,
 * не заходя в сам раздел.
 */
@ControllerAdvice(assignableTypes = {
        WarehouseController.class,
        WarehouseReceivingController.class,
        WarehouseAcceptanceController.class,
        WarehouseZnpAcceptanceController.class,
        WarehouseQuarantineController.class,
        WarehouseSupplierController.class,
        WarehouseKittingController.class,
        SubassemblyKittingController.class,
        WarehouseStockController.class,
        WarehouseSerialSearchController.class,
        WarehouseScrapController.class,
        InstrumentKittingController.class,
        WarehouseDeviceZnpAcceptanceController.class,
        WarehouseSgpTransferController.class,
        WarehouseSgpStockController.class,
        WarehouseSgpIssueController.class
})
@RequiredArgsConstructor
public class WarehouseViewAdvice {

    private final UserRepository userRepository;
    private final CellReceivingService receivingService;
    private final BvkAcceptanceService acceptanceService;
    private final ZnpAcceptanceService znpAcceptanceService;
    private final QuarantineTransferService quarantineTransferService;
    private final WarehouseKittingService kittingService;
    private final SubassemblyKittingService subassemblyKittingService;
    private final InstrumentKittingService instrumentKittingService;
    private final DeviceZnpAcceptanceService deviceAcceptanceService;
    private final WarehouseScrapService warehouseScrapService;

    @ModelAttribute
    public void addWarehouseContext(
            Authentication authentication,
            Model model
    ) {
        model.addAttribute("userDisplayName", "Пользователь");
        model.addAttribute("userPosition", "Должность не указана");

        /*
         * Признак «в меню только Склад ГП»: работа с позициями готовой
         * продукции и их выдачей. Приёмка ячеек, комплектование и
         * отбраковка — работа других складов, и ссылки на них вели бы
         * в 403: общее правило /warehouse/** пускает лишь кладовщиков
         * полуфабрикатов и комплектации. Признак общий для исполнителя
         * и руководителя СГП — руководитель попадает сюда из цехового
         * модуля, и складское меню должно совпадать с его правами.
         * Значение задаётся до проверки аутентификации: шаблон меню
         * обращается к нему в th:if.
         */
        model.addAttribute("sgpOnly", false);

        /*
         * Признак руководителя СГП: он ведёт подразделение в цеховом
         * модуле, и из складского раздела ему нужен возврат к
         * сотрудникам и распределению работ. Исполнителю СГП этот
         * пункт не рисуется — раздел /workshop перед ним закрыт.
         */
        model.addAttribute("sgpHead", false);

        model.addAttribute(
                "pendingReceivingCount",
                receivingService.countPending()
        );

        model.addAttribute(
                "awaitingAcceptanceCount",
                acceptanceService.countAwaiting()
        );

        /*
         * Серийные ЗНП с непринятыми ячейками: приёмка ячеек стоит рядом
         * с приёмкой с БВК и тоже ждёт кладовщика — счётчик держат на
         * любой странице модуля, чтобы объём приёмки был виден сразу.
         */
        model.addAttribute(
                "znpCellAcceptanceCount",
                znpAcceptanceService.countPending()
        );

        /*
         * Ячейки, перемещённые из изолятора брака: их тоже ждёт
         * приёмка, и счётчик держат рядом со счётчиками прочей приёмки,
         * чтобы кладовщик видел объём, не заходя в раздел.
         *
         * V75: раздел «Подсборки» и раздел «Ячейки» — разные пункты
         * меню с отдельными счётчиками. Общие для обоих не держу:
         * кладовщик видит работу только своего раздела.
         */
        model.addAttribute(
                "quarantineSubassemblyCount",
                quarantineTransferService.countPending(
                        Section.SUBASSEMBLY)
        );

        model.addAttribute(
                "quarantineCellCount",
                quarantineTransferService.countPending(
                        Section.CELL)
        );

        /*
         * Счётчики комплектования: незакрытые работы склада видно из
         * любого раздела модуля, иначе кладовщик узнавал бы об объёме
         * комплектования, только открыв сам раздел.
         *
         * Считаются одним отбором с самими разделами: цифра «ячеек по
         * ЗНП» показывает только работу с поднятым заказом-
         * комплектующим, а «деталей и материалов» — остальное.
         */
        WarehouseKittingService.KittingCounts kittingCounts =
                kittingService.countSections();

        model.addAttribute("kittingZnpCount", kittingCounts.znp());

        model.addAttribute(
                "kittingSemiCount", kittingCounts.semiFinished()
        );

        model.addAttribute(
                "kittingPlainCount", kittingCounts.plain()
        );

        /*
         * Склад готовой продукции: прибор под систему. Счётчик
         * нулевой, если в маршрутах нет операции получения прибора, —
         * задание на склад тогда просто не появляется.
         */
        model.addAttribute(
                "kittingDeviceCount", kittingCounts.device()
        );

        /*
         * Заказы-комплектующие с операцией приёмки на склад
         * полуфабрикатов: кладовщик обязан видеть объём комплектования,
         * не заходя в сам раздел, — иначе счётчик терялся бы за
         * переходом.
         */
        model.addAttribute(
                "subassemblyKittingCount",
                subassemblyKittingService.countPending()
        );

        /*
         * Групповые ЗНП на приборы, укомплектованные не полностью:
         * кладовщик обязан видеть объём комплектации, не заходя в сам
         * раздел, — иначе счётчик терялся бы за переходом.
         */
        model.addAttribute(
                "instrumentKittingCount",
                instrumentKittingService.countPending()
        );

        /*
         * Групповые ЗНП на приборы, собранные и ожидающие приёмки:
         * склад обязан видеть объём приёмки, не заходя в раздел, —
         * иначе счётчик терялся бы за переходом.
         */
        model.addAttribute(
                "deviceAcceptanceCount",
                deviceAcceptanceService.countPending()
        );

        /*
         * Заявки склада на отбраковку, ожидающие вердикта бюро:
         * кладовщик обязан видеть, что оформленный брак ещё не решён,
         * не заходя в сам раздел.
         */
        model.addAttribute(
                "scrapPendingCount",
                warehouseScrapService.countPending()
        );

        if (authentication == null
                || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            return;
        }

        AppUser user = userRepository
                .findByUsernameIgnoreCase(authentication.getName())
                .orElse(null);

        if (user == null) {
            return;
        }

        model.addAttribute("currentUser", user);

        model.addAttribute(
                "userDisplayName",
                abbreviatedName(user.getFullName(), user.getUsername())
        );

        String specialty = user.getSpecialty();

        model.addAttribute(
                "userPosition",
                specialty == null || specialty.isBlank()
                        ? "Должность не указана"
                        : specialty
        );

        model.addAttribute(
                "warehouseKind",
                ModuleRoutes.warehouseKind(user.getRole())
        );

        model.addAttribute(
                "sgpOnly",
                user.getRole() == Role.SGP_EXECUTOR
                        || user.getRole() == Role.SGP_MASTER
        );

        model.addAttribute(
                "sgpHead",
                user.getRole() == Role.SGP_MASTER
        );
    }

    /**
     * Преобразует "Иванов Иван Иванович" в "Иванов И.".
     */
    private String abbreviatedName(String fullName, String username) {
        if (fullName == null || fullName.isBlank()) {
            return username == null || username.isBlank()
                    ? "Пользователь"
                    : username;
        }

        String[] parts = fullName.trim().split("\\s+");

        if (parts.length == 1) {
            return parts[0];
        }

        return parts[0]
                + " "
                + parts[1].substring(0, 1)
                .toUpperCase(Locale.forLanguageTag("ru"))
                + ".";
    }
}
