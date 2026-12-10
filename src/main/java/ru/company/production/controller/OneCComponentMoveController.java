package ru.company.production.controller;

import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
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
import ru.company.production.entity.ComponentMoveDestination;
import ru.company.production.entity.InputControlComponent;
import ru.company.production.entity.OneCMoveTask;
import ru.company.production.repository.UserRepository;
import ru.company.production.service.InputControlComponentService;
import ru.company.production.service.OneCComponentMoveService;
import ru.company.production.service.OneCMoveSettingsService;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * Разбор позиции входного контроля и перенос перемещений в 1С.
 *
 * Отдельный контроллер, а не методы в {@code
 * InputControlComponentController}: тот раздел ведёт бумажный журнал
 * и его правку, а здесь — обмен с внешней системой, у которого
 * своя жизнь (задачи, статусы, текст для переноса). Смешали бы — и
 * перечню журнала пришлось бы знать про склады 1С.
 *
 * Адреса держат префикс {@code /input-control/components}, потому
 * что право на раздел уже выдано этой связке ролей (SecurityConfig),
 * и перемещением вправе заниматься тот же контролёр, что ведёт
 * журнал. Новый префикс потребовал бы второго правила доступа и
 * второго списка ролей, которые обязаны совпадать.
 */
@Controller
@RequestMapping("/input-control/components/onec")
@RequiredArgsConstructor
@Slf4j
public class OneCComponentMoveController {

    private final OneCComponentMoveService moveService;
    private final OneCMoveSettingsService settingsService;
    private final InputControlComponentService journalService;
    private final UserRepository userRepository;

    /**
     * Сохраняет разбор позиции по направлениям.
     *
     * Количество вводят четырьмя полями, а не таблицей строк:
     * направлений ровно четыре, и свободная таблица позволила бы
     * внести одно направление дважды — тогда сумма распределения
     * перестала бы сходиться с количеством по документу.
     */
    @PostMapping("/{id}/moves")
    public String saveMoves(
            @PathVariable("id") Long id,
            @RequestParam(name = "GOOD", required = false) String goodValue,
            @RequestParam(name = "ISOLATOR", required = false) String isolatorValue,
            @RequestParam(name = "SUPPLIER_RETURN", required = false) String returnValue,
            @RequestParam(name = "FINAL_SCRAP", required = false) String scrapValue,
            Authentication authentication,
            RedirectAttributes redirectAttributes
    ) {
        Map<ComponentMoveDestination, Integer> quantities = new EnumMap<>(
                ComponentMoveDestination.class
        );

        quantities.put(ComponentMoveDestination.GOOD, parseQuantity(goodValue));
        quantities.put(ComponentMoveDestination.ISOLATOR, parseQuantity(isolatorValue));
        quantities.put(ComponentMoveDestination.SUPPLIER_RETURN, parseQuantity(returnValue));
        quantities.put(ComponentMoveDestination.FINAL_SCRAP, parseQuantity(scrapValue));

        try {
            moveService.saveMoves(id, quantities, currentUser(authentication));

            redirectAttributes.addFlashAttribute(
                    "successMessage",
                    "Разбор позиции сохранён"
            );
        } catch (
                IllegalArgumentException
                | IllegalStateException exception
        ) {
            redirectAttributes.addFlashAttribute("errorMessage", exception.getMessage());
        }

        return "redirect:/input-control/components/edit/" + id;
    }

    /**
     * Проводит заявку и готовит документы перемещения.
     *
     * Одно нажатие закрывает обе руки работы: отметку о контроле и
     * формирование перемещений. Разделять их значило бы заставить
     * контролёра помнить, что он уже нажал, — а пропущенное
     * перемещение видно только при расхождении остатков.
     *
     * После формирования экран переноса открывается сам: текст нужно
     * перенести в 1С сразу, пока он не потерялся среди других
     * заявок.
     */
    @PostMapping("/{id}/form")
    public String form(
            @PathVariable("id") Long id,
            @RequestParam(name = "process", required = false, defaultValue = "false")
                    boolean processJournal,
            Authentication authentication,
            RedirectAttributes redirectAttributes
    ) {
        try {
            AppUser author = currentUser(authentication);

            if (processJournal) {
                journalService.markProcessed(id, author);
            }

            List<OneCMoveTask> tasks = moveService.formTasks(id, author);

            redirectAttributes.addFlashAttribute(
                    "successMessage",
                    "Подготовлено документов перемещения: " + tasks.size()
            );
        } catch (
                EntityNotFoundException
                | IllegalArgumentException
                | IllegalStateException exception
        ) {
            redirectAttributes.addFlashAttribute("errorMessage", exception.getMessage());

            return "redirect:/input-control/components/edit/" + id;
        }

        return "redirect:/input-control/components/onec/" + id + "/transfer";
    }

    /**
     * Экран переноса: реквизиты и строки, готовые к вставке в 1С.
     *
     * Здесь же — имя вошедшего в программу сотрудника. Поле
     * «Ответственный» на вкладке «Дополнительно» обязано показать
     * того же человека, что открыл 1С, а сравнить эти два имени
     * приложение не может: сеанс 1С ему не виден. Поэтому имя
     * показывают рядом с полем формы, расхождение контролёр замечает
     * сам.
     */
    @GetMapping("/{id}/transfer")
    public String transfer(
            @PathVariable("id") Long id,
            Model model,
            Authentication authentication,
            RedirectAttributes redirectAttributes
    ) {
        InputControlComponent component;

        try {
            component = journalService.findDetailed(id);
        } catch (EntityNotFoundException exception) {
            redirectAttributes.addFlashAttribute("errorMessage", exception.getMessage());

            return "redirect:/input-control/components";
        }

        AppUser author = currentUser(authentication);
        List<OneCMoveTask> tasks = moveService.findTasks(id);

        model.addAttribute("activePage", "components");
        model.addAttribute("component", component);
        model.addAttribute("tasks", tasks);

        /*
         * Имя вошедшего сотрудника — отдельным атрибутом, а не
         * currentUser: тот уже занят советом раздела (объект
         * пользователя для верхней панели), и строковое значение
         * перезаписало бы его.
         */
        model.addAttribute("moveResponsibleName", fullName(author));
        model.addAttribute("postDocument",
                settingsService.flag(OneCMoveSettingsService.POST_DOCUMENT));
        model.addAttribute("positionTexts", positionTexts(tasks));
        model.addAttribute("headers", headers(tasks, author));

        return "input-control/components/onec-transfer";
    }

    /** Отметка «текст перенесён в 1С»: история обязана вести за действиями. */
    @PostMapping("/task/{taskId}/copied")
    public String copied(
            @PathVariable("taskId") Long taskId,
            @RequestParam("componentId") Long componentId,
            RedirectAttributes redirectAttributes
    ) {
        try {
            moveService.markCopied(taskId);
        } catch (IllegalArgumentException exception) {
            redirectAttributes.addFlashAttribute("errorMessage", exception.getMessage());
        }

        return "redirect:/input-control/components/onec/" + componentId + "/transfer";
    }

    /** Подтверждение, что документ в 1С создан. */
    @PostMapping("/task/{taskId}/confirmed")
    public String confirmed(
            @PathVariable("taskId") Long taskId,
            @RequestParam("componentId") Long componentId,
            RedirectAttributes redirectAttributes
    ) {
        try {
            moveService.markConfirmed(taskId);

            redirectAttributes.addFlashAttribute(
                    "successMessage",
                    "Документ отмечен как оформленный в 1С"
            );
        } catch (IllegalArgumentException exception) {
            redirectAttributes.addFlashAttribute("errorMessage", exception.getMessage());
        }

        return "redirect:/input-control/components/onec/" + componentId + "/transfer";
    }

    /**
     * Текст строки табличной части по каждой задаче.
     *
     * Готовится здесь, а не в шаблоне: вставка обязана быть одним
     * целым с табуляцией внутри, а Thymeleaf экранировал бы
     * содержимое и потерял видимость разделителей.
     */
    private static Map<Long, String> positionTexts(List<OneCMoveTask> tasks) {
        Map<Long, String> texts = new java.util.LinkedHashMap<>();

        for (OneCMoveTask task : tasks) {
            texts.put(task.getId(), OneCComponentMoveService.positionsOf(task));
        }

        return texts;
    }

    /**
     * Реквизиты шапок по задачам.
     *
     * Готовит контроллер, а не шаблон: «Ответственный» зависит от
     * вошедшего сотрудника, и шаблон не обязан знать правило
     * «ФИО, а если пусто — учётная запись».
     */
    private Map<Long, Map<String, String>> headers(
            List<OneCMoveTask> tasks,
            AppUser author
    ) {
        Map<Long, Map<String, String>> headers = new java.util.LinkedHashMap<>();

        for (OneCMoveTask task : tasks) {
            headers.put(task.getId(), moveService.headerOf(task, author));
        }

        return headers;
    }

    /** Количество поля разбора: пусто или не число — ноль, направление не задано. */
    private static int parseQuantity(String value) {
        if (value == null || value.isBlank()) {
            return 0;
        }

        try {
            return Math.max(0, Integer.parseInt(value.trim()));
        } catch (NumberFormatException exception) {
            return 0;
        }
    }

    /** Сотрудник, который ведёт разбор: строка обязана остаться подписанной им. */
    private AppUser currentUser(Authentication authentication) {
        return userRepository
                .findByUsernameIgnoreCase(authentication.getName())
                .orElseThrow(() -> new IllegalStateException(
                        "Учётная запись контролёра не найдена"
                ));
    }

    /**
     * Имя сотрудника для показа рядом с полем «Ответственный».
     *
     * Полное имя, а если его нет в профиле — учётная запись: пустая
     * клетка выглядела бы как отсутствие данных, а не как неполный
     * профиль.
     */
    private static String fullName(AppUser user) {
        String fullName = user.getFullName();

        return fullName != null && !fullName.isBlank()
                ? fullName
                : user.getUsername();
    }
}
