package ru.company.production.controller;

import lombok.RequiredArgsConstructor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import ru.company.production.dto.StockInventoryForm;
import ru.company.production.dto.StockInventoryRange;
import ru.company.production.entity.AppUser;
import ru.company.production.entity.ProductClassifier;
import ru.company.production.entity.Role;
import ru.company.production.repository.UserRepository;
import ru.company.production.service.StockInventoryService;
import ru.company.production.service.StockInventoryService.InventoryKind;

import java.util.ArrayList;
import java.util.List;

/**
 * Инвентаризация склада: внесение позиций, выданных предыдущей
 * версией программы.
 *
 * Подменю «Инвентаризация склада» в боковом меню склада открывает три
 * раздела — «Ячейки», «Подсборки» и «Приборы». Адрес один на все три:
 * сегмент {cells|subassemblies|devices} задаёт вид вносимых позиций.
 *
 * Склад готовой продукции видит только «Приборы»: ячейки и подсборки
 * на СГП не вносятся инвентаризацией — их путь лежит через склад
 * полуфабрикатов и перемещение. Доступ СГП к разделу «Приборы» открыт
 * правилом безопасности, а попытка открыть «Ячейки» или «Подсборки»
 * отклоняется и здесь — на случай, если правило изменится.
 *
 * Признак СГП берётся из роли текущего сотрудника, а не из параметра
 * запроса: иначе кладовщик подставил бы ?sgpOnly=true и положил
 * позиции на склад ГП в обход перемещения.
 *
 * Внесение идёт POST'ом с redirect'ом: F5 после внесения не должен
 * вносить ту же партию номеров второй раз (второй раз её отклонила
 * бы проверка занятости, но сообщение об успехе уже было бы ложным).
 */
@Controller
@RequestMapping("/warehouse/inventory")
@RequiredArgsConstructor
public class WarehouseInventoryController {

    private final StockInventoryService inventoryService;
    private final UserRepository userRepository;

    /**
     * Корень подменю: ведёт в первый доступный раздел.
     *
     * Исполнителю СГП доступны только приборы, и отсылка в «Ячейки»
     * привела бы его в 403.
     */
    @GetMapping({"", "/"})
    public String index(Authentication authentication) {
        return "redirect:/warehouse/inventory/"
                + (isSgpOnly(currentUser(authentication))
                        ? InventoryKind.DEVICE.getSegment()
                        : InventoryKind.CELL.getSegment());
    }

    /** Страница раздела: выбор изделия, граница ряда и внесённые позиции. */
    @GetMapping("/{kind:cells|subassemblies|devices}")
    public String page(
            @PathVariable("kind") String kindSegment,
            @RequestParam(name = "classifierId", required = false) Long classifierId,
            Authentication authentication,
            Model model
    ) {
        InventoryKind kind = requireKind(kindSegment);

        boolean sgpOnly = isSgpOnly(currentUser(authentication));

        assertSectionAllowed(kind, sgpOnly);

        List<ProductClassifier> classifiers =
                inventoryService.findClassifiers(kind.getProductType());

        ProductClassifier selected = classifiers.stream()
                .filter(item -> item.getId().equals(classifierId))
                .findFirst()
                .orElse(null);

        StockInventoryRange range = selected == null
                ? null
                : inventoryService.findRange(selected.getId(), kind);

        model.addAttribute("activePage", "inventory-" + kindSegment);
        model.addAttribute("inventoryKind", kind);
        model.addAttribute("inventoryKindSegment", kindSegment);
        model.addAttribute(
                "inventoryToSgp",
                sgpOnly && kind == InventoryKind.DEVICE
        );

        model.addAttribute("classifiers", classifiers);
        model.addAttribute(
                "selectedClassifierId",
                selected == null ? null : selected.getId()
        );
        model.addAttribute("selectedClassifier", selected);
        model.addAttribute("range", range);

        model.addAttribute(
                "rows",
                inventoryService.findRows(
                        kind,
                        selected == null ? null : selected.getId()
                )
        );

        /*
         * Буфер формы: после отклонённого внесения набранные номера
         * возвращаются во флеше, чтобы диспетчер поправил ошибочный
         * номер, а не набирал список заново.
         */
        Object draft = model.getAttribute("draftNumbers");

        List<String> draftNumbers = draft instanceof List<?> list
                ? list.stream()
                        .filter(item -> item != null)
                        .map(String::valueOf)
                        .toList()
                : List.of();

        StockInventoryForm form = new StockInventoryForm();

        form.setClassifierId(selected == null ? null : selected.getId());
        form.setNumbers(new ArrayList<>(draftNumbers));

        model.addAttribute("inventoryForm", form);

        return "warehouse/inventory/index";
    }

    /**
     * Внесение накопленных в буфере номеров на склад.
     *
     * Вид позиций и признак «сразу на склад ГП» берутся из адреса и
     * роли, а не из формы: иначе кладовщик мог бы подставить в запрос
     * чужой вид или положить позицию на СГП в обход перемещения.
     */
    @PostMapping("/{kind:cells|subassemblies|devices}/register")
    public String register(
            @PathVariable("kind") String kindSegment,
            @ModelAttribute StockInventoryForm form,
            Authentication authentication,
            RedirectAttributes redirectAttributes
    ) {
        InventoryKind kind = requireKind(kindSegment);

        AppUser actor = currentUser(authentication);

        boolean sgpOnly = isSgpOnly(actor);

        assertSectionAllowed(kind, sgpOnly);

        String target = "redirect:/warehouse/inventory/" + kindSegment
                + (form.getClassifierId() == null
                        ? ""
                        : "?classifierId=" + form.getClassifierId());

        try {
            String message = inventoryService.register(
                    form,
                    kind,
                    sgpOnly && kind == InventoryKind.DEVICE,
                    actor
            );

            redirectAttributes.addFlashAttribute(
                    "successMessage", message
            );
        } catch (
                IllegalArgumentException
                | IllegalStateException exception
        ) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", exception.getMessage()
            );

            /*
             * Буфер переживает ошибку: список возвращается в форму,
             * чтобы диспетчер убрал один неверный номер, а не набирал
             * весь перечень заново.
             */
            redirectAttributes.addFlashAttribute(
                    "draftNumbers", form.getNumbers()
            );
        }

        return target;
    }

    /**
     * Раздел «Ячейки» и «Подсборки» складу ГП закрыт: на СГП
     * инвентаризацией вносятся только приборы.
     */
    private static void assertSectionAllowed(
            InventoryKind kind,
            boolean sgpOnly
    ) {
        if (sgpOnly && kind != InventoryKind.DEVICE) {
            throw new AccessDeniedException(
                    "На складе ГП инвентаризацией вносятся только приборы"
            );
        }
    }

    /** Признак «меню и права только Склада ГП». */
    private static boolean isSgpOnly(AppUser user) {
        return user.getRole() == Role.SGP_EXECUTOR
                || user.getRole() == Role.SGP_MASTER;
    }

    /** Вид по сегменту адреса: неизвестный — ошибка, а не тихий выбор. */
    private static InventoryKind requireKind(String segment) {
        InventoryKind kind = InventoryKind.ofSegment(segment);

        if (kind == null) {
            throw new IllegalArgumentException(
                    "Неизвестный раздел инвентаризации: " + segment
            );
        }

        return kind;
    }

    private AppUser currentUser(Authentication authentication) {
        if (authentication == null
                || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            throw new AccessDeniedException(
                    "Инвентаризация склада доступна сотрудникам склада"
            );
        }

        return userRepository
                .findByUsernameIgnoreCase(authentication.getName())
                .orElseThrow(() -> new IllegalStateException(
                        "Учётная запись сотрудника склада не найдена"
                ));
    }
}
