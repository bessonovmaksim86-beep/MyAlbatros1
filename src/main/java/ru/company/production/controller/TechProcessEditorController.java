package ru.company.production.controller;

import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import ru.company.production.dto.OperationForm;
import ru.company.production.dto.TechProcessEditorPayload;
import ru.company.production.dto.TechProcessForm;
import ru.company.production.entity.Operation;
import ru.company.production.entity.TechProcess;
import ru.company.production.service.OperationService;
import ru.company.production.service.TechProcessEditorService;
import ru.company.production.service.TechProcessService;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Визуальный редактор схемы техпроцесса.
 *
 * Маршрут собирается на полотне: блоки операций расставляются
 * технологом вручную, между ними проводятся стрелки. Страница
 * редактора одна на два режима — создание нового техпроцесса и
 * изменение существующего; режим задан адресом.
 *
 * Полотно работает с JSON: снимок отдаётся сервером при открытии,
 * результат возвращается тем же форматом при сохранении.
 */
@Controller
@RequestMapping("/technology/techprocess")
@RequiredArgsConstructor
public class TechProcessEditorController {

    private final TechProcessService techProcessService;
    private final TechProcessEditorService editorService;
    private final OperationService operationService;

    /**
     * Редактор схемы существующего техпроцесса.
     */
    @GetMapping("/{id}/editor")
    public String editorPage(
            @PathVariable("id") Long id,
            Model model,
            RedirectAttributes redirectAttributes
    ) {
        try {
            return renderEditor(model, editorService.forProcess(id));
        } catch (RuntimeException exception) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage",
                    message(exception)
            );

            return "redirect:/technology/techprocess";
        }
    }

    /**
     * Редактор схемы нового техпроцесса: вызывается после выбора
     * изделия на шаге выбора изделия классификатора.
     */
    @GetMapping("/create/editor")
    public String createEditorPage(
            @RequestParam(name = "classifierId", required = false)
            Long classifierId,
            Model model
    ) {
        if (classifierId == null) {
            return "redirect:/technology/techprocess/create/select";
        }

        return renderEditor(
                model,
                editorService.forCreate(
                        classifierId,
                        techProcessService.nextCode()
                )
        );
    }

    /**
     * Сохранение схемы существующего техпроцесса.
     *
     * Если маршрут занят действующим или выполненным заказом
     * (ЗП, ЗНП, ЗР) либо стоит в плане, состав и связи менять
     * нельзя — историю не переписывают. Но визуальная правка
     * (положение блоков, маршруты и цвет стрелок) разрешена
     * всегда: она ничего не меняет в производстве.
     *
     * Когда занятый маршрут пытаются изменить по сути, сервер
     * отвечает {@code needNewProcess} — редактор спрашивает
     * технолога, сохранить ли изменения как новый техпроцесс.
     */
    @PostMapping("/{id}/editor/save")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> save(
            @PathVariable("id") Long id,
            @RequestBody TechProcessEditorPayload payload
    ) {
        payload.setProcessId(id);

        TechProcessForm form;
        String usage;

        try {
            form = editorService.toForm(payload);
            usage = techProcessService.describeLiveUsage(id);
        } catch (RuntimeException exception) {
            return ResponseEntity.ok(
                    result(false, message(exception), null)
            );
        }

        try {
            if (usage != null) {
                if (editorService.isVisualOnlyChange(id, form)) {
                    techProcessService.updateLayout(
                            id,
                            form.getLayoutJson()
                    );

                    Map<String, Object> stay = new LinkedHashMap<>();

                    stay.put("stayOnPage", true);

                    return ResponseEntity.ok(
                            result(
                                    true,
                                    "Положение блоков и стрелок сохранено",
                                    stay
                            )
                    );
                }

                if (!payload.isCreateNew()) {
                    Map<String, Object> body = result(
                            false,
                            "Техпроцесс нельзя изменить по существу: он "
                                    + usage + ". Сохранить изменения "
                                    + "как новый техпроцесс?",
                            null
                    );

                    body.put("needNewProcess", true);
                    body.put("usage", usage);

                    return ResponseEntity.ok(body);
                }

                form.setId(null);
                form.setVersion(null);
                form.setCode(techProcessService.nextCode());

                TechProcess created = techProcessService.create(form);

                Map<String, Object> data = new LinkedHashMap<>();

                data.put("processId", created.getId());
                data.put("code", created.getCode());

                return ResponseEntity.ok(
                        result(
                                true,
                                "Создан новый техпроцесс "
                                        + created.getCode(),
                                data
                        )
                );
            }

            techProcessService.update(id, form);

            return ResponseEntity.ok(result(true, "Схема сохранена", null));
        } catch (RuntimeException exception) {
            return ResponseEntity.ok(
                    result(false, message(exception), null)
            );
        }
    }

    /**
     * Создание техпроцесса по схеме с полотна.
     */
    @PostMapping("/create/editor/save")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> create(
            @RequestBody TechProcessEditorPayload payload
    ) {
        TechProcessForm form = editorService.toForm(payload);

        try {
            TechProcess created = techProcessService.create(form);

            Map<String, Object> data = new LinkedHashMap<>();

            data.put("processId", created.getId());
            data.put("code", created.getCode());

            return ResponseEntity.ok(
                    result(
                            true,
                            "Техпроцесс " + created.getCode() + " создан",
                            data
                    )
            );
        } catch (RuntimeException exception) {
            return ResponseEntity.ok(
                    result(false, message(exception), null)
            );
        }
    }

    /**
     * Создание операции справочника прямо из редактора: блок
     * появляется на полотне сразу, как операция заведена.
     */
    @PostMapping("/editor/operation")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> createOperation(
            @RequestBody OperationForm form
    ) {
        try {
            Operation operation = operationService.create(form);

            Map<String, Object> body = new LinkedHashMap<>();

            body.put("ok", true);
            body.put("id", operation.getId());
            body.put(
                    "name",
                    operation.getOperationName() == null
                            ? null
                            : operation.getOperationName().getName()
            );
            body.put(
                    "typeCode",
                    operation.getOperationType() == null
                            ? null
                            : operation.getOperationType().getCode()
            );
            body.put(
                    "typeName",
                    operation.getOperationType() == null
                            ? null
                            : operation.getOperationType().getName()
            );
            body.put(
                    "unitName",
                    operation.getOrganizationUnit() == null
                            ? null
                            : operation.getOrganizationUnit().getName()
            );

            return ResponseEntity.ok(body);
        } catch (RuntimeException exception) {
            return ResponseEntity.ok(
                    result(false, message(exception), null)
            );
        }
    }

    private String renderEditor(
            Model model,
            Map<String, Object> data
    ) {
        model.addAttribute("activePage", "techprocess");
        model.addAttribute(
                "editorMode",
                data.get("mode")
        );
        model.addAttribute(
                "editorData",
                editorService.toJson(data)
        );

        return "technology/techprocess/editor";
    }

    private static Map<String, Object> result(
            boolean ok,
            String message,
            Object data
    ) {
        Map<String, Object> body = new LinkedHashMap<>();

        body.put("ok", ok);
        body.put("message", message);

        if (data != null) {
            body.put("data", data);
        }

        return body;
    }

    private static String message(RuntimeException exception) {
        String message = exception.getMessage();

        return message == null || message.isBlank()
                ? "Не удалось сохранить изменения"
                : message;
    }
}