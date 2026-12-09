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
import ru.company.production.entity.AppUser;
import ru.company.production.repository.UserRepository;
import ru.company.production.service.QuarantineReturnService;

import java.util.List;

/**
 * Возврат позиции в изолятор брака: экран бюро входного контроля.
 *
 * Раздел отвечает на «зависший» участок маршрута: партию оприходовали,
 * бюро провело контроль и ячейку не забраковало, а склад её так и не
 * принял. На полке такой номер не лежит — приёмки не было, — в реестре
 * наличия он не числится и в комплектование не попадает. Бюро видит
 * такие позиции и возвращает их в изолятор, чтобы разбор не потерял
 * номер и он не висел между двумя разделами.
 *
 * Отбор живёт в адресной строке: перечень за квартал перечисляет
 * сотни номеров, и без отбора по приходному ордеру или поставщику его
 * читали бы как поиск вслепую. Ссылку на отобранный перечень передают
 * коллеге, поэтому выбор не должен сбрасываться от перехода по прочим
 * пунктам меню.
 *
 * Проведение идёт redirect'ом: повторный F5 не должен вернуть позицию
 * второй раз и задвоить строку перемещения.
 */
@Controller
@RequestMapping("/input-control/quarantine-return")
@RequiredArgsConstructor
public class QuarantineReturnController {

    private final QuarantineReturnService returnService;
    private final UserRepository userRepository;

    /**
     * Перечень прошедших контроль, но не принятых складом позиций.
     *
     * Параметр {@code number} подставляет номер — так работает ссылка
     * из карточки проверки или из реестра партий.
     */
    @GetMapping({"", "/"})
    public String index(
            @RequestParam(name = "incomingOrder", required = false) String incomingOrder,
            @RequestParam(name = "supplier", required = false) String supplier,
            @RequestParam(name = "number", required = false) String number,
            Model model
    ) {

        model.addAttribute("activePage", "quarantine-return");

        List<QuarantineReturnService.ReturnRow> rows =
                returnService.findCandidates(incomingOrder, supplier, null);

        /*
         * Номер ищут по вхождению цифр: ссылка из карточки проверки
         * несёт полный номер, а кладовщик в поле может набрать часть.
         * Отбор в памяти — перечень уже сужен ордером и поставщиком, и
         * отдельный запрос ради подстроки номера стоил бы дороже.
         */
        String digits = number == null
                ? ""
                : number.replaceAll("\\D", "");

        if (!digits.isEmpty()) {
            rows = rows.stream()
                    .filter(row -> row.getFullNumber().contains(digits))
                    .toList();
        }

        model.addAttribute("rows", rows);

        model.addAttribute("filterIncomingOrder", blankToNull(incomingOrder));
        model.addAttribute("filterSupplier", blankToNull(supplier));
        model.addAttribute("filterNumber", blankToNull(number));

        return "input-control/quarantine-return/index";
    }

    /**
     * Вернуть отмеченные позиции в изолятор брака.
     *
     * Номера приходят чекбоксами перечня, а необязательное поле ввода
     * принимает номер, вписанный или отсканированный вручную: оба
     * источника складываются и сверяются с актуальным перечнем в
     * сервисе — позицию могли тем временем принять на склад, и вернуть
     * её в изолятор задним числом нельзя.
     */
    @PostMapping("/return")
    public String returnToQuarantine(
            @RequestParam(name = "numbers", required = false) List<String> numbers,
            @RequestParam(name = "number", required = false) String number,
            @RequestParam(name = "reason", required = false) String reason,
            Authentication authentication,
            RedirectAttributes redirectAttributes
    ) {

        List<String> picked = new java.util.ArrayList<>();

        if (numbers != null) {
            picked.addAll(numbers);
        }

        if (number != null && !number.isBlank()) {
            picked.add(number);
        }

        InputControlResult result = returnService.returnToQuarantine(
                picked,
                reason,
                currentUser(authentication)
        );

        redirectAttributes.addFlashAttribute(
                result.completed() ? "successMessage" : "errorMessage",
                result.message()
        );

        return "redirect:/input-control/quarantine-return";
    }

    private AppUser currentUser(Authentication authentication) {
        return userRepository
                .findByUsernameIgnoreCase(authentication.getName())
                .orElseThrow(() -> new IllegalStateException(
                        "Учётная запись контролёра не найдена"
                ));
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
