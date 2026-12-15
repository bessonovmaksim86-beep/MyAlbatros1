package ru.company.production.controller;

import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import ru.company.production.entity.AppUser;
import ru.company.production.repository.UserRepository;
import ru.company.production.service.SgpAcceptanceService;

import java.util.List;

/**
 * Приёмка на склад готовой продукции (СГП).
 *
 * Раздел показывает строки графика подразделения СГП с операцией типа
 * RECEIVING — это финальная операция маршрута, которой выпуск изделия
 * завершается на складе готовой продукции. Склад принимает готовые
 * датчики и системы, дошедшие до конца маршрута.
 *
 * Адрес живёт внутри {@code /warehouse/sgp/**}: право на него даёт
 * правило модуля склада ГП ({@code AccessRoles.SGP_STAFF}), отдельное
 * правило в конфигурации безопасности не требуется.
 *
 * Проведение идёт redirect'ом: повторный F5 не должен провести строку
 * приёмки второй раз (тот же приём, что у перемещения на СГП).
 */
@Controller
@RequestMapping("/warehouse/sgp/acceptance")
@RequiredArgsConstructor
public class WarehouseSgpAcceptanceController {

    private final SgpAcceptanceService acceptanceService;
    private final UserRepository userRepository;

    /** Непроведённые строки приёмки на склад СГП. */
    @GetMapping({"", "/"})
    public String index(Model model) {
        model.addAttribute("activePage", "sgp-acceptance");

        List<SgpAcceptanceService.SgpAcceptanceRow> rows =
                acceptanceService.findAcceptanceRows();

        model.addAttribute("rows", rows);

        return "warehouse/sgp/acceptance";
    }

    /**
     * Проведение строки приёмки: склад принимает готовое изделие.
     */
    @PostMapping("/{rowId}")
    public String accept(
            @PathVariable("rowId") Long rowId,
            Authentication authentication,
            RedirectAttributes redirectAttributes
    ) {
        try {
            AppUser user = userRepository
                    .findByUsernameIgnoreCase(authentication.getName())
                    .orElseThrow(() -> new IllegalStateException(
                            "Учётная запись сотрудника склада не найдена"
                    ));

            acceptanceService.acceptRow(rowId, user);

            redirectAttributes.addFlashAttribute(
                    "successMessage",
                    "Изделие принято на склад ГП"
            );
        } catch (RuntimeException exception) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage",
                    exception.getMessage() == null
                            ? "Не удалось провести приёмку"
                            : exception.getMessage()
            );
        }

        return "redirect:/warehouse/sgp/acceptance";
    }
}