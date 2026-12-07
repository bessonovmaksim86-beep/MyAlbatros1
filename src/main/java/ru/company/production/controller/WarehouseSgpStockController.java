package ru.company.production.controller;

import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import ru.company.production.entity.AppUser;
import ru.company.production.entity.SgpStockStatus;
import ru.company.production.repository.UserRepository;
import ru.company.production.service.SgpStockService;

import java.util.List;

/**
 * Позиции на складе ГП: реестр того, что числится на СГП.
 *
 * Раздел отвечает на вопрос, на который реестр наличия склада полуфабрикатов
 * ответа не даёт: что уже лежит на складе готовой продукции и ещё не вошло в
 * заказ покупателя. Отсюда позицию переносят в состав ЗП (следующая операция
 * раздела), а склад ГП выдаёт её под систему.
 *
 * Адрес живёт внутри {@code /warehouse/**}: право на него даёт правило модуля
 * склада, отдельного правила в конфигурации безопасности раздел не требует.
 * Подписи модуля кладёт {@link WarehouseViewAdvice}, к которому контроллер
 * подключён.
 *
 * Отбор живёт в адресной строке, а не в сессии: ссылку на «свободные позиции»
 * передают коллеге, и выбор не должен сбрасываться от перехода по прочим
 * пунктам меню (тот же приём, что у реестра наличия).
 */
@Controller
@RequestMapping("/warehouse/sgp/stock")
@RequiredArgsConstructor
public class WarehouseSgpStockController {

    private final SgpStockService sgpStockService;
    private final UserRepository userRepository;

    @GetMapping({"", "/"})
    public String index(
            @RequestParam(name = "status", required = false) String status,
            Model model
    ) {
        SgpStockStatus filter = parseStatus(status);

        model.addAttribute("activePage", "sgp-stock");

        List<SgpStockService.SgpStockRow> rows =
                sgpStockService.findStockRows(filter);

        model.addAttribute("rows", rows);
        model.addAttribute("summary", sgpStockService.summarize(rows));

        model.addAttribute("filterStatus", filter);
        model.addAttribute("statuses", SgpStockStatus.values());

        return "warehouse/sgp/stock";
    }

    /**
     * Откат выдачи позиции: она возвращается на склад ГП.
     *
     * Проведение идёт redirect'ом с сохранением отбора: повторный F5 не должен
     * снять выдачу второй раз, а кладовщик обязан остаться в том же срезе
     * перечня, где работал.
     */
    @PostMapping("/{stockItemId}/cancel")
    public String cancel(
            @PathVariable("stockItemId") Long stockItemId,
            @RequestParam(name = "status", required = false) String status,
            Authentication authentication,
            RedirectAttributes redirectAttributes
    ) {
        try {
            AppUser user = userRepository
                    .findByUsernameIgnoreCase(authentication.getName())
                    .orElseThrow(() -> new IllegalStateException(
                            "Учётная запись сотрудника склада не найдена"
                    ));

            SgpStockService.CancelResult result =
                    sgpStockService.cancelIssue(stockItemId, user);

            if (result.completed()) {
                redirectAttributes.addFlashAttribute(
                        "successMessage", result.message());
            } else {
                redirectAttributes.addFlashAttribute(
                        "errorMessage", result.message());
            }
        } catch (IllegalStateException exception) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", exception.getMessage());
        }

        String back = "redirect:/warehouse/sgp/stock";

        return status == null || status.isBlank()
                ? back
                : back + "?status=" + status.trim();
    }

    /** Состояние позиции: неизвестное значение означает «не выбран», а не ошибку. */
    private static SgpStockStatus parseStatus(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }

        try {
            return SgpStockStatus.valueOf(value.trim());
        } catch (IllegalArgumentException exception) {
            return null;
        }
    }
}
