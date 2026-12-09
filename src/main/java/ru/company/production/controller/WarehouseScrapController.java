package ru.company.production.controller;

import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import ru.company.production.dto.InputControlResult;
import ru.company.production.dto.WarehouseStockFilter;
import ru.company.production.entity.AppUser;
import ru.company.production.entity.QuarantineCellKind;
import ru.company.production.repository.UserRepository;
import ru.company.production.service.WarehouseScrapService;
import ru.company.production.service.WarehouseStockService;

import java.util.ArrayList;
import java.util.List;

/**
 * Отбраковка позиции склада полуфабрикатов.
 *
 * Пункт «Отбраковка» ведёт в складском меню: кладовщик или
 * руководитель склада отмечает свободные позиции из наличия,
 * указывает причину и оформляет заявку. Судьбу позиции решает бюро —
 * подтверждённый брак уходит в изолятор, поэтому до вердикта номер
 * остаётся на складе, а заявка ждёт в разделе «Заявки на
 * отбраковку» бюро входного и технического контроля.
 *
 * Проводка идёт redirect'ом: повторный F5 не должен оформить вторую
 * заявку на тот же номер. Отказ возвращает страницу тем же методом, а
 * сообщение кладётся в flash-атрибут — введённую причину при этом не
 * теряем, потому что после отказа форма перечитывается с пустыми
 * полями только у подтверждённой ошибки; причина повторно вводится
 * кладовщиком, но перечень и состав остаются на экране.
 *
 * Отбор и фильтр живут в адресной строке, а не в сессии: ссылку на
 * «свободные подсборки изделия 5127» передают коллеге, и выбор не
 * должен сбрасываться от перехода по прочим пунктам меню. Тот же
 * приём, что у реестра наличия.
 */
@Controller
@RequestMapping("/warehouse/scrap")
@RequiredArgsConstructor
public class WarehouseScrapController {

    /* Режим реестра: заявки, ожидающие вердикта бюро. */
    private static final String FILTER_PENDING = "pending";

    /* Режим реестра: решённые заявки — история склада. */
    private static final String FILTER_RESOLVED = "resolved";

    private final WarehouseScrapService scrapService;
    private final WarehouseStockService stockService;
    private final UserRepository userRepository;

    /**
     * Форма отбраковки и очередь заявок склада.
     *
     * Перечень позиций отдаётся свободным составом склада: занятые
     * действующим заказом, переданные подразделению и уже лежащие в
     * изоляторе позиции на полке не лежат, и отбраковать их нельзя.
     *
     * Параметр {@code number} подставляет номер — так работает ссылка
     * «отбраковать» из карточки позиции; строка перечня подсвечивается
     * и остаётся в списке, чтобы кладовщик видел её среди прочих.
     */
    @GetMapping({"", "/"})
    public String index(
            @RequestParam(name = "kind", required = false) String kind,
            @RequestParam(name = "classifierId", required = false) Long classifierId,
            @RequestParam(name = "number", required = false) String number,
            @RequestParam(name = "filter", required = false) String filter,
            Model model
    ) {

        WarehouseStockFilter stockFilter = new WarehouseStockFilter(
                parseKind(kind),
                classifierId,
                null,
                null,
                null,
                WarehouseStockFilter.Sorting.NUMBER
        );

        List<WarehouseStockRowView> rows = scrapService
                .findScrapableRows(stockFilter)
                .stream()
                .filter(row -> matchesNumber(row.getFullNumber(), number))
                .map(row -> new WarehouseStockRowView(
                        row.getFullNumber(),
                        row.getCellLabel(),
                        row.getKindLabel(),
                        row.getKindBadgeClass(),
                        row.getSupplierLabel(),
                        row.getIncomingOrderLabel(),
                        row.getAcceptedLabel()
                ))
                .toList();

        String chosen = FILTER_RESOLVED.equals(filter)
                ? FILTER_RESOLVED
                : FILTER_PENDING;

        model.addAttribute("activePage", "scrap");
        model.addAttribute("rows", rows);
        model.addAttribute("pending", scrapService.findPending());
        model.addAttribute("resolved", scrapService.findResolved());
        model.addAttribute("filter", chosen);

        model.addAttribute("filterKind", stockFilter.kind());
        model.addAttribute("filterClassifierId", classifierId);
        model.addAttribute("filterNumber", number == null ? null : number.trim());
        model.addAttribute("kinds", QuarantineCellKind.values());
        model.addAttribute("productOptions", stockService.findProductOptions());

        model.addAttribute("defectReasons", scrapService.findDefectReasons());

        return "warehouse/scrap/index";
    }

    /**
     * Оформить заявку на отбраковку отмеченных позиций.
     *
     * Номера приходят чекбоксами перечня, а необязательное поле ввода
     * принимает номер, вписанный или отсканированный вручную, — так
     * работает ссылка «отбраковать» из карточки позиции. Оба источника
     * складываются и сверяются с наличием в сервисе: чекбоксы
     * пользователь не редактирует, но форму можно отправить вручную, и
     * её содержимое — недоверенные данные.
     */
    @PostMapping("/create")
    public String create(
            @RequestParam(name = "numbers", required = false)
            List<String> numbers,
            @RequestParam(name = "number", required = false)
            String number,
            @RequestParam(name = "reason", required = false)
            String reason,
            @RequestParam(name = "stage", required = false)
            String stage,
            Authentication authentication,
            RedirectAttributes redirectAttributes
    ) {

        List<String> picked = new ArrayList<>();

        if (numbers != null) {
            picked.addAll(numbers);
        }

        if (number != null && !number.isBlank()) {
            picked.add(number);
        }

        InputControlResult result = scrapService.createRequests(
                picked,
                reason,
                stage,
                currentUser(authentication)
        );

        redirectAttributes.addFlashAttribute(
                result.completed() ? "successMessage" : "errorMessage",
                result.message()
        );

        return "redirect:/warehouse/scrap";
    }

    /* ============================================================
       СЛУЖЕБНОЕ
       ============================================================ */

    /**
     * Строка перечня отбраковки: только то, что нужно экрану.
     *
     * Ссылки на сущности не держим: {@code open-in-view} выключен, и
     * шаблон обязан читать готовые подписи.
     */
    public record WarehouseStockRowView(
            String fullNumber,
            String cellLabel,
            String kindLabel,
            String kindBadgeClass,
            String supplierLabel,
            String incomingOrderLabel,
            String acceptedLabel
    ) {

        public String getFullNumber() {
            return fullNumber;
        }

        public String getCellLabel() {
            return cellLabel;
        }

        public String getKindLabel() {
            return kindLabel;
        }

        public String getKindBadgeClass() {
            return kindBadgeClass;
        }

        public String getSupplierLabel() {
            return supplierLabel;
        }

        public String getIncomingOrderLabel() {
            return incomingOrderLabel;
        }

        public String getAcceptedLabel() {
            return acceptedLabel;
        }
    }

    /**
     * Подходит ли номер под ввод поиска: пустое значение пропускает всё,
     * иначе сверяют вхождение цифр.
     */
    private static boolean matchesNumber(String fullNumber, String query) {

        if (query == null || query.isBlank()) {
            return true;
        }

        String digits = query.replaceAll("\\D", "");

        return digits.isEmpty() || fullNumber.contains(digits);
    }

    /** Вид позиции: неизвестное значение означает «не выбран». */
    private static QuarantineCellKind parseKind(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }

        try {
            return QuarantineCellKind.valueOf(value.trim());
        } catch (IllegalArgumentException exception) {
            return null;
        }
    }

    /** Кладовщик, оформивший заявку: по нему её и ищут в реестре. */
    private AppUser currentUser(Authentication authentication) {
        return userRepository
                .findByUsernameIgnoreCase(authentication.getName())
                .orElseThrow(() -> new IllegalStateException(
                        "Учётная запись сотрудника склада не найдена"
                ));
    }
}
