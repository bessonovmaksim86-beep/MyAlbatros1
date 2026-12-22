package ru.company.production.controller;

import jakarta.persistence.EntityNotFoundException;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.validation.BindingResult;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import ru.company.production.dto.TechProcessForm;
import ru.company.production.dto.TechProcessListItemDto;
import ru.company.production.entity.Operation;
import ru.company.production.entity.ProductType;
import ru.company.production.repository.ClassifierOptionProjection;
import ru.company.production.service.TechProcessService;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Controller
@RequestMapping("/technology/techprocess")
@RequiredArgsConstructor
public class TechProcessController {

    private final TechProcessService techProcessService;

    /**
     * Список техпроцессов.
     *
     * Строка — техпроцесс, а не пара «маршрут — изделие»: изделия
     * показывают внутри строки. Фильтр каскадный — вид изделия,
     * класс датчика и конкретное изделие классификатора: маршрут
     * остаётся в выборке, если хоть одно его привязанное изделие
     * подходит под все заданные признаки.
     */
    @GetMapping
    public String index(
            @RequestParam(
                    name = "type",
                    required = false
            )
            String type,
            @RequestParam(
                    name = "sensorClass",
                    required = false
            )
            String sensorClass,
            @RequestParam(
                    name = "classifier",
                    required = false
            )
            String classifier,
            Model model
    ) {
        List<TechProcessListItemDto> all =
                techProcessService.findAllGroupedByProcess();

        ProductType activeType = parseType(type);
        Long activeSensorClass = parseId(sensorClass);
        Long activeClassifier = parseId(classifier);

        model.addAttribute("activePage", "techprocess");
        model.addAttribute(
                "techProcesses",
                all.stream()
                        .filter(row -> row.matches(
                                activeType,
                                activeSensorClass,
                                activeClassifier
                        ))
                        .toList()
        );
        model.addAttribute("totalCount", all.size());
        model.addAttribute("activeType",
                activeType == null ? null : activeType.name());
        model.addAttribute("activeTypeName",
                activeType == null
                        ? null
                        : activeType.getDisplayName());

        /*
         * Данные для каскада «вид → класс → изделие»: каждое изделие
         * знает свой вид, класс датчика и наименование, поэтому
         * списки фильтров строит скрипт без обращения к серверу.
         * Классы датчиков дают отдельным уникальным списком: в
         * классификаторе на один род приходится много изделий, и
         * без уникализации фильтр показал бы повторы.
         */
        List<ClassifierOptionProjection> classifierOptions =
                techProcessService.findClassifierOptions();

        model.addAttribute("classifierOptions", classifierOptions);
        model.addAttribute(
                "sensorClasses",
                distinctSensorClasses(classifierOptions)
        );
        model.addAttribute(
                "productTypes",
                ProductType.values()
        );
        model.addAttribute("activeSensorClass", activeSensorClass);
        model.addAttribute("activeClassifier", activeClassifier);

        return "technology/techprocess/index";
    }

    /**
     * Уникальные классы датчиков из состава классификатора.
     *
     * @return «id → наименование», отсортировано по наименованию
     */
    private static Map<Long, String> distinctSensorClasses(
            List<ClassifierOptionProjection> options
    ) {
        Map<Long, String> classes = new LinkedHashMap<>();

        for (ClassifierOptionProjection option : options) {
            if (option.getSensorClassId() != null
                    && option.getSensorClassName() != null) {
                classes.put(
                        option.getSensorClassId(),
                        option.getSensorClassName()
                );
            }
        }

        return classes.entrySet().stream()
                .sorted(Map.Entry.comparingByValue())
                .collect(Collectors.toMap(
                        Map.Entry::getKey,
                        Map.Entry::getValue,
                        (first, second) -> first,
                        LinkedHashMap::new
                ));
    }

    private ProductType parseType(String type) {
        if (type == null || type.isBlank()) {
            return null;
        }

        try {
            return ProductType.valueOf(type.trim().toUpperCase());
        } catch (IllegalArgumentException exception) {
            return null;
        }
    }

    /* Пустое или непонятное значение фильтра читается как «не выбрано». */
    private Long parseId(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }

        try {
            return Long.valueOf(value.trim());
        } catch (NumberFormatException exception) {
            return null;
        }
    }

    /**
     * Создание начинается с выбора изделия,
     * поэтому сразу переводим пользователя на страницу выбора.
     */
    @GetMapping("/create")
    public String createRedirect() {
        return "redirect:/technology/techprocess/create/select";
    }

    /**
     * Выбор изделия классификатора для нового техпроцесса:
     * вид изделия, класс датчика и само изделие.
     */
    @GetMapping("/create/select")
    public String createSelectionPage(Model model) {
        fillSelectionModel(model);

        return "technology/techprocess/create-select";
    }

    /**
     * Форма нового техпроцесса для выбранного изделия.
     * Код выдаётся автоматически.
     */
    @GetMapping("/create/new")
    public String createPage(
            @RequestParam(name = "classifierId", required = false) Long classifierId,
            @RequestParam(name = "sourceId", required = false) Long sourceId,
            Model model,
            RedirectAttributes redirectAttributes
    ) {
        if (classifierId == null) {
            return "redirect:/technology/techprocess/create/select";
        }

        if (!model.containsAttribute("techProcessForm")) {
            TechProcessForm form;

            if (sourceId != null) {
                form = techProcessService.createFormFrom(sourceId);
                form.setProductClassifierId(classifierId);
            } else {
                form = new TechProcessForm();
                form.setProductClassifierId(classifierId);
                form.setCode(techProcessService.nextCode());
            }

            model.addAttribute("techProcessForm", form);
            model.addAttribute("sourceId", sourceId);
        }

        fillCommonModel(model);
        fillClassifierSummary(model, classifierId);

        return "technology/techprocess/create";
    }

    /**
     * Создание техпроцесса на основе существующего начинается с
     * выбора изделия — как и обычное создание. Источник передаётся
     * параметром, чтобы шаг выбора и форма не потеряли его друг
     * от друга.
     */
    @GetMapping("/{id}/create-from")
    public String createFromSelectionPage(
            @PathVariable("id") Long id,
            Model model,
            RedirectAttributes redirectAttributes
    ) {
        try {
            model.addAttribute(
                    "sourceLabel",
                    techProcessService.describeSource(id)
            );
        } catch (
                EntityNotFoundException |
                IllegalArgumentException exception
        ) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage",
                    exception.getMessage()
            );

            return "redirect:/technology/techprocess";
        }

        model.addAttribute("sourceId", id);
        fillSelectionModel(model);

        return "technology/techprocess/create-select";
    }

    /**
     * Сохранение нового техпроцесса.
     */
    @PostMapping("/create")
    public String create(
            @Valid
            @ModelAttribute("techProcessForm")
            TechProcessForm form,
            BindingResult errors,
            Model model,
            RedirectAttributes redirectAttributes
    ) {
        if (form.getCode() == null || form.getCode().isBlank()) {
            form.setCode(techProcessService.nextCode());
        }

        if (!errors.hasErrors()) {
            try {
                techProcessService.create(form);
            } catch (
                    EntityNotFoundException |
                    IllegalArgumentException |
                    IllegalStateException exception
            ) {
                errors.reject(
                        "techprocess.save",
                        exception.getMessage()
                );
            } catch (DataIntegrityViolationException exception) {
                /*
                 * Ограничение базы на записи: параллельное сохранение
                 * не должно доводить технолога до страницы ошибки.
                 */
                errors.reject(
                        "techprocess.save",
                        "Не удалось сохранить техпроцесс. "
                                + "Проверьте уникальность кода и состав маршрута."
                );
            }
        }

        if (errors.hasErrors()) {
            fillCommonModel(model);
            fillClassifierSummary(
                    model,
                    form.getProductClassifierId()
            );

            return "technology/techprocess/create";
        }

        redirectAttributes.addFlashAttribute(
                "successMessage",
                "Техпроцесс успешно создан"
        );

        return "redirect:/technology/techprocess";
    }

    /**
     * Страница выбора техпроцесса для изменения.
     */
    @GetMapping("/update")
    public String updateSelectionPage(Model model) {
        model.addAttribute("activePage", "techprocess");
        model.addAttribute(
                "techProcesses",
                techProcessService.findAll()
        );

        return "technology/techprocess/update-select";
    }

    /**
     * Страница изменения выбранного техпроцесса.
     */
    @GetMapping("/update/{id}")
    public String updatePage(
            @PathVariable("id") Long id,
            Model model,
            RedirectAttributes redirectAttributes
    ) {
        try {
            TechProcessForm form =
                    techProcessService.getForm(id);

            model.addAttribute("techProcessForm", form);

            fillCommonModel(model);
            fillClassifierSummary(
                    model,
                    form.getProductClassifierId()
            );

            return "technology/techprocess/update";
        } catch (
                EntityNotFoundException |
                IllegalArgumentException exception
        ) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage",
                    exception.getMessage()
            );

            return "redirect:/technology/techprocess/update";
        }
    }

    /**
     * Сохранение изменений техпроцесса.
     */
    @PostMapping("/update/{id}")
    public String update(
            @PathVariable("id") Long id,
            @Valid
            @ModelAttribute("techProcessForm")
            TechProcessForm form,
            BindingResult errors,
            Model model,
            RedirectAttributes redirectAttributes
    ) {
        form.setId(id);

        if (!errors.hasErrors()) {
            try {
                techProcessService.update(id, form);
            } catch (
                    EntityNotFoundException |
                    IllegalArgumentException |
                    IllegalStateException exception
            ) {
                errors.reject(
                        "techprocess.save",
                        exception.getMessage()
                );
            } catch (DataIntegrityViolationException exception) {
                errors.reject(
                        "techprocess.save",
                        "Не удалось сохранить техпроцесс. "
                                + "Проверьте уникальность кода и состав маршрута."
                );
            }
        }

        if (errors.hasErrors()) {
            fillCommonModel(model);
            fillClassifierSummary(
                    model,
                    form.getProductClassifierId()
            );

            return "technology/techprocess/update";
        }

        redirectAttributes.addFlashAttribute(
                "successMessage",
                "Техпроцесс успешно изменён"
        );

        return "redirect:/technology/techprocess";
    }

    /**
     * Страница выбора техпроцесса для удаления.
     */
    @GetMapping("/delete")
    public String deleteSelectionPage(Model model) {
        model.addAttribute("activePage", "techprocess");
        model.addAttribute(
                "techProcesses",
                techProcessService.findAll()
        );

        return "technology/techprocess/delete-select";
    }

    /**
     * Страница подтверждения удаления.
     *
     * Занятый маршрут показывают, но удалять не дают: причину пишут
     * прямо на странице, чтобы технолог не искал заказ, в котором
     * стоит маршрут, вслепую.
     */
    @GetMapping("/delete/{id}")
    public String deletePage(
            @PathVariable("id") Long id,
            Model model,
            RedirectAttributes redirectAttributes
    ) {
        try {
            model.addAttribute(
                    "techProcess",
                    techProcessService.getDetailed(id)
            );

            model.addAttribute(
                    "usage",
                    techProcessService.describeUsage(id)
            );

            model.addAttribute("activePage", "techprocess");

            return "technology/techprocess/delete";
        } catch (
                EntityNotFoundException |
                IllegalArgumentException exception
        ) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage",
                    exception.getMessage()
            );

            return "redirect:/technology/techprocess/delete";
        }
    }

    /**
     * Удаление техпроцесса.
     */
    @PostMapping("/delete/{id}")
    public String delete(
            @PathVariable("id") Long id,
            RedirectAttributes redirectAttributes
    ) {
        try {
            techProcessService.delete(id);

            redirectAttributes.addFlashAttribute(
                    "successMessage",
                    "Техпроцесс успешно удалён"
            );
        } catch (
                EntityNotFoundException |
                IllegalArgumentException |
                IllegalStateException exception
        ) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage",
                    exception.getMessage()
            );
        }

        return "redirect:/technology/techprocess";
    }

    /**
     * Визуализация маршрута техпроцесса (граф зависимостей).
     */
    @GetMapping("/{id}/view")
    public String view(
            @PathVariable("id") Long id,
            Model model,
            RedirectAttributes redirectAttributes
    ) {
        try {
            model.addAttribute(
                    "graph",
                    techProcessService.buildGraph(id)
            );

            model.addAttribute("activePage", "techprocess");

            return "technology/techprocess/view";
        } catch (
                EntityNotFoundException |
                IllegalArgumentException |
                IllegalStateException exception
        ) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage",
                    exception.getMessage()
            );

            return "redirect:/technology/techprocess";
        }
    }

    /**
     * Страница применения техпроцесса к другому изделию.
     * Маршрут не копируется: изделие добавляется к существующему
     * техпроцессу.
     */
    @GetMapping("/{id}/copy")
    public String applyPage(
            @PathVariable("id") Long id,
            Model model,
            RedirectAttributes redirectAttributes
    ) {
        try {
            model.addAttribute(
                    "source",
                    techProcessService.getDetailed(id)
            );

            model.addAttribute(
                    "applied",
                    techProcessService.findAppliedOptions(id)
            );

            fillSelectionModel(model);

            return "technology/techprocess/copy";
        } catch (
                EntityNotFoundException |
                IllegalArgumentException exception
        ) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage",
                    exception.getMessage()
            );

            return "redirect:/technology/techprocess";
        }
    }

    /**
     * Применение маршрута к выбранному изделию.
     *
     * Флаг «базовый» здесь не запрашивается: применённый маршрут
     * становится базовым только отдельным действием техника-технолога
     * (TechProcessService#makeBasicForClassifier), иначе выпуск
     * изделия молча переключался бы на последний применённый маршрут.
     */
    @PostMapping("/{id}/copy")
    public String apply(
            @PathVariable("id") Long id,
            @RequestParam("targetClassifierId") Long targetClassifierId,
            RedirectAttributes redirectAttributes
    ) {
        try {
            techProcessService.applyToClassifier(
                    id,
                    targetClassifierId,
                    false
            );

            redirectAttributes.addFlashAttribute(
                    "successMessage",
                    "Техпроцесс применён к выбранному изделию"
            );
        } catch (
                EntityNotFoundException |
                IllegalArgumentException |
                IllegalStateException exception
        ) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage",
                    exception.getMessage()
            );

            return "redirect:/technology/techprocess/" + id + "/copy";
        }

        return "redirect:/technology/techprocess";
    }

    /**
     * Удаление изделия из списка применённых техпроцесса.
     */
    @PostMapping("/{id}/remove-classifier")
    public String removeClassifier(
            @PathVariable("id") Long id,
            @RequestParam("classifierId") Long classifierId,
            RedirectAttributes redirectAttributes
    ) {
        try {
            techProcessService.removeClassifierFromProcess(
                    id,
                    classifierId
            );

            redirectAttributes.addFlashAttribute(
                    "successMessage",
                    "Изделие удалено из списка применённых"
            );
        } catch (
                EntityNotFoundException |
                IllegalArgumentException |
                IllegalStateException exception
        ) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage",
                    exception.getMessage()
            );
        }

        return "redirect:/technology/techprocess/" + id + "/copy";
    }

    /**
     * Общие данные для страниц создания и изменения.
     */
    private void fillCommonModel(Model model) {
        model.addAttribute("activePage", "techprocess");

        List<Operation> operations =
                techProcessService.findActiveOperations();

        model.addAttribute("operations", operations);

        /*
         * Списки для каскада «подразделение → тип → операция»
         * в конструкторе маршрута. Считаются по тем же операциям,
         * что и список операций, поэтому в фильтры не попадает
         * подразделение или тип, под который нет ни одной операции.
         */
        model.addAttribute(
                "operationUnits",
                distinctOperationRefs(operations, true)
        );
        model.addAttribute(
                "operationTypes",
                distinctOperationRefs(operations, false)
        );

        model.addAttribute(
                "classifiers",
                techProcessService.findClassifiers()
        );

        model.addAttribute(
                "workPlaces",
                techProcessService.findActiveWorkPlaces()
        );

        model.addAttribute(
                "classifierOptions",
                techProcessService.findClassifierOptions()
        );

        model.addAttribute(
                "controlParams",
                techProcessService.findControlParams()
        );

        model.addAttribute(
                "productTypes",
                ProductType.values()
        );
    }

    /**
     * Уникальные справочники операций для выпадающих фильтров.
     *
     * @param byUnit {@code true} — подразделения, {@code false} —
     *               типы операций
     * @return «id → наименование», отсортировано по наименованию
     */
    private static Map<Long, String> distinctOperationRefs(
            List<Operation> operations,
            boolean byUnit
    ) {
        Map<Long, String> refs = new LinkedHashMap<>();

        for (Operation operation : operations) {
            if (byUnit) {
                if (operation.getOrganizationUnit() != null) {
                    refs.put(
                            operation.getOrganizationUnit().getId(),
                            operation.getOrganizationUnit().getName()
                    );
                }
            } else if (operation.getOperationType() != null) {
                refs.put(
                        operation.getOperationType().getId(),
                        operation.getOperationType().getName()
                );
            }
        }

        return refs.entrySet().stream()
                .sorted(Map.Entry.comparingByValue())
                .collect(Collectors.toMap(
                        Map.Entry::getKey,
                        Map.Entry::getValue,
                        (first, second) -> first,
                        LinkedHashMap::new
                ));
    }

    /**
     * Данные для каскадного выбора изделия.
     */
    private void fillSelectionModel(Model model) {
        model.addAttribute("activePage", "techprocess");

        model.addAttribute(
                "classifierOptions",
                techProcessService.findClassifierOptions()
        );

        model.addAttribute(
                "productTypes",
                ProductType.values()
        );
    }

    /**
     * Краткие данные выбранного изделия для шапки формы.
     *
     * Вместе с изделием в модель кладут входящие в него ячейки:
     * блоку «Контролируемые параметры» они нужны как список значений
     * для параметра «…ячейки…». Источник — состав изделия, а не
     * справочник вариантов, поэтому список зависит от выбранного
     * изделия и загружается здесь, где идентификатор уже известен.
     */
    private void fillClassifierSummary(Model model, Long classifierId) {
        if (classifierId == null) {
            model.addAttribute("cellOptions", List.of());

            return;
        }

        model.addAttribute(
                "selectedClassifier",
                techProcessService.findClassifierOptions().stream()
                        .filter(option ->
                                classifierId.equals(option.getId()))
                        .findFirst()
                        .orElse(null)
        );

        model.addAttribute(
                "cellOptions",
                techProcessService.findCellOptions(classifierId)
        );
    }
}