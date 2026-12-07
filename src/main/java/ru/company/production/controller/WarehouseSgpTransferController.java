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
import ru.company.production.entity.AppUser;
import ru.company.production.repository.UserRepository;
import ru.company.production.service.SgpStockService;

import java.util.List;

/**
 * Перемещение ячеек и приборов со склада полуфабрикатов на склад ГП (СГП).
 *
 * Пункт живёт в боковом меню склада полуфабрикатов: склад — тот, кто
 * перемещает готовую единицу на СГП. Раздел отвечает на вопрос «что уже
 * готово к перемещению», который реестр наличия не выделяет: там лежат и
 * подсборки, и занятые заказами позиции, а переносить на СГП можно только
 * свободные готовые ячейки и приборы.
 *
 * Адрес под {@code /warehouse/**}: право на него даёт правило модуля склада,
 * отдельного правила в конфигурации безопасности раздел не требует.
 *
 * Перемещение идёт redirect'ом: повторный F5 не должен переложить позицию
 * на СГП второй раз (тот же приём, что у приёмки приборов).
 */
@Controller
@RequestMapping("/warehouse/sgp")
@RequiredArgsConstructor
public class WarehouseSgpTransferController {

    private final SgpStockService sgpStockService;
    private final UserRepository userRepository;

    /** Перечень позиций, доступных к перемещению на СГП. */
    @GetMapping("/transfer")
    public String transfer(Model model) {
        model.addAttribute("activePage", "sgp-transfer");
        model.addAttribute("rows", sgpStockService.findTransferCandidates());

        return "warehouse/sgp/transfer";
    }

    /**
     * Проведение перемещения: выбранные позиции ложатся на СГП.
     */
    @PostMapping("/transfer")
    public String move(
            @RequestParam(name = "serialIds", required = false) List<Long> serialIds,
            Authentication authentication,
            RedirectAttributes redirectAttributes
    ) {
        if (serialIds == null || serialIds.isEmpty()) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage",
                    "Не выбрано ни одной позиции для перемещения"
            );

            return "redirect:/warehouse/sgp/transfer";
        }

        try {
            AppUser user = userRepository
                    .findByUsernameIgnoreCase(authentication.getName())
                    .orElseThrow(() -> new IllegalStateException(
                            "Учётная запись сотрудника склада не найдена"
                    ));

            int moved = sgpStockService.transferToSgp(serialIds, user);

            if (moved > 0) {
                redirectAttributes.addFlashAttribute(
                        "successMessage",
                        "Перемещено на склад ГП: " + moved
                );
            } else {
                redirectAttributes.addFlashAttribute(
                        "errorMessage",
                        "Переместить нечего: выбранные позиции уже в заказе или уже на СГП"
                );
            }
        } catch (IllegalStateException exception) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", exception.getMessage());
        }

        return "redirect:/warehouse/sgp/transfer";
    }
}
