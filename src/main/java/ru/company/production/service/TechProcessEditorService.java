package ru.company.production.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.company.production.dto.TechProcessEditorPayload;
import ru.company.production.dto.TechProcessForm;
import ru.company.production.entity.ControlParam;
import ru.company.production.entity.ControlParamValue;
import ru.company.production.entity.Operation;
import ru.company.production.entity.OperationType;
import ru.company.production.entity.OrganizationUnit;
import ru.company.production.entity.ProductClassifier;
import ru.company.production.entity.ProductionService;
import ru.company.production.entity.TechProcess;
import ru.company.production.entity.TechProcessKittingGroup;
import ru.company.production.entity.TechProcessOperation;
import ru.company.production.entity.TechProcessOperationControlParam;
import ru.company.production.entity.UserRole;
import ru.company.production.entity.WorkPlace;
import ru.company.production.repository.ClassifierOptionProjection;
import ru.company.production.repository.ControlParamRepository;
import ru.company.production.repository.OperationRepository;
import ru.company.production.repository.OperationTypeRepository;
import ru.company.production.repository.OrganizationUnitRepository;
import ru.company.production.repository.ProductClassifierRepository;
import ru.company.production.repository.ProductionServiceRepository;
import ru.company.production.repository.TechProcessRepository;
import ru.company.production.repository.UserRoleRepository;
import ru.company.production.repository.WorkPlaceRepository;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Данные и сборка визуального редактора схемы техпроцесса.
 *
 * Редактор рисует маршрут на полотне: блоки операций, стрелки
 * между ними, координаты и цвета. Сервис отдаёт полотну готовый
 * снимок ({@link #forProcess}) и собирает обратно форму техпроцесса
 * из того, что технолог нарисовал ({@link #toForm}).
 *
 * Слой полотна (координаты, маршруты стрелок, цвета) хранится в
 * {@code tech_processes.layout_json} и в проверку маршрута не
 * входит: проверяется только состав операций и их связи.
 */
@Service
@RequiredArgsConstructor
public class TechProcessEditorService {

    private final TechProcessRepository techProcessRepository;
    private final OperationRepository operationRepository;
    private final WorkPlaceRepository workPlaceRepository;
    private final ControlParamRepository controlParamRepository;
    private final ProductClassifierRepository classifierRepository;
    private final OperationTypeRepository operationTypeRepository;
    private final UserRoleRepository roleUserRepository;
    private final ProductionServiceRepository productionServiceRepository;
    private final OrganizationUnitRepository organizationUnitRepository;
    private final TechProcessService techProcessService;
    private final ObjectMapper objectMapper;

    /**
     * Снимок существующего техпроцесса для полотна.
     *
     * @param id идентификатор техпроцесса
     * @return данные редактора (JSON-совместимая карта)
     */
    @Transactional(readOnly = true)
    public Map<String, Object> forProcess(Long id) {
        TechProcess process = techProcessRepository
                .findFullById(id)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Техпроцесс не найден"
                ));

        Map<String, Object> data = baseData("update");

        data.put("processId", process.getId());
        data.put("code", process.getCode());
        data.put("note", process.getNote());
        data.put("version", process.getVersion());
        data.put("layoutJson", process.getLayoutJson());
        data.put(
                "productClassifierId",
                process.getProductClassifier().getId()
        );
        data.put(
                "productLabel",
                classifierLabel(process.getProductClassifier())
        );
        data.put(
                "mainSensorGroupSlot",
                process.getMainSensorGroupSlot()
        );
        data.put(
                "mainSystemGroupSlot",
                process.getMainSystemGroupSlot()
        );

        String liveUsage = techProcessService.describeLiveUsage(id);

        data.put("liveUsage", liveUsage);
        data.put(
                "usageNotice",
                liveUsage == null
                        ? null
                        : "Техпроцесс " + liveUsage + ". "
                        + "Изменять состав операций и связи нельзя — "
                        + "можно только переставлять блоки и стрелки. "
                        + "Изменение состава можно сохранить как "
                        + "новый техпроцесс."
        );

        List<Map<String, Object>> operations = new ArrayList<>();

        for (TechProcessOperation node : process.getOperations()) {
            operations.add(operationRow(node));
        }

        data.put("operations", operations);
        data.put("kittingGroups", kittingGroupRows(process));

        fillCatalog(data, process.getProductClassifier().getId());

        return data;
    }

    /**
     * Пустое полотно для нового техпроцесса.
     *
     * @param classifierId изделие классификатора, выбранное на
     *                     шаге выбора изделия
     * @param code         код будущего техпроцесса
     * @return данные редактора (JSON-совместимая карта)
     */
    @Transactional(readOnly = true)
    public Map<String, Object> forCreate(Long classifierId, String code) {
        Map<String, Object> data = baseData("create");

        data.put("code", code);
        data.put("productClassifierId", classifierId);

        ProductClassifier classifier = classifierId == null
                ? null
                : classifierRepository.findById(classifierId).orElse(null);

        data.put(
                "productLabel",
                classifier == null ? null : classifierLabel(classifier)
        );
        data.put("operations", new ArrayList<>());
        data.put("kittingGroups", kittingGroupRows(null));
        data.put("classifiers", classifierOptions());

        fillCatalog(data, classifierId);

        return data;
    }

    /**
     * Варианты изделия классификатора для выбора на полотне нового
     * техпроцесса.
     */
    private List<Map<String, Object>> classifierOptions() {
        List<Map<String, Object>> result = new ArrayList<>();

        for (ClassifierOptionProjection option
                : classifierRepository.findAllOptions()) {
            Map<String, Object> row = new LinkedHashMap<>();

            row.put("id", option.getId());
            row.put("code", option.getCode());
            row.put("name", option.getName());
            row.put(
                    "label",
                    "Код " + option.getCode()
                            + (option.getName() == null
                                ? ""
                                : " — " + option.getName())
            );

            result.add(row);
        }

        return result;
    }

    /**
     * Ячейки изделия для параметров операции на полотне.
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> cellOptions(Long classifierId) {
        List<Map<String, Object>> result = new ArrayList<>();

        if (classifierId == null) {
            return result;
        }

        for (ProductClassifier cell
                : classifierRepository.findCellOptionsByOwner(classifierId)) {
            Map<String, Object> row = new LinkedHashMap<>();

            row.put("id", cell.getId());
            row.put("label", cell.getFullDisplayName());

            result.add(row);
        }

        return result;
    }

    /**
     * Отличается ли присланная схема от сохранённого техпроцесса
     * только визуально: расположением блоков, маршрутом и цветом
     * стрелок.
     *
     * Состав операций (их набор, нормы, рабочие места, параметры,
     * группы комплектования) и связи между ними (предшественники)
     * сравниваются полностью: любое их изменение — это уже другая
     * суть маршрута, а не визуальная поправка.
     *
     * @param processId идентификатор техпроцесса
     * @param incoming  форма, собранная с полотна
     * @return {@code true}, если изменилась только картинка
     */
    @Transactional(readOnly = true)
    public boolean isVisualOnlyChange(
            Long processId,
            TechProcessForm incoming
    ) {
        TechProcessForm current = techProcessService.getForm(processId);

        return sameText(current.getCode(), incoming.getCode())
                && sameText(current.getNote(), incoming.getNote())
                && Objects.equals(
                        current.getProductClassifierId(),
                        incoming.getProductClassifierId()
                )
                && Objects.equals(
                        current.getMainSensorGroupSlot(),
                        incoming.getMainSensorGroupSlot()
                )
                && Objects.equals(
                        current.getMainSystemGroupSlot(),
                        incoming.getMainSystemGroupSlot()
                )
                && sameKittingGroups(current, incoming)
                && sameOperations(current, incoming);
    }

    private boolean sameKittingGroups(
            TechProcessForm left,
            TechProcessForm right
    ) {
        Map<Integer, String> leftMap = kittingSignature(left);
        Map<Integer, String> rightMap = kittingSignature(right);

        return leftMap.equals(rightMap);
    }

    private Map<Integer, String> kittingSignature(TechProcessForm form) {
        Map<Integer, String> result = new LinkedHashMap<>();

        if (form.getKittingGroups() == null) {
            return result;
        }

        for (TechProcessForm.KittingGroupForm group
                : form.getKittingGroups()) {
            if (group == null || group.getSlot() == null) {
                continue;
            }

            String name = normalize(group.getName());
            String item = normalize(group.getItemName());

            if (name == null && item == null) {
                continue;
            }

            result.put(
                    group.getSlot(),
                    (name == null ? "" : name)
                            + "|"
                            + (item == null ? "" : item)
            );
        }

        return result;
    }

    private boolean sameOperations(
            TechProcessForm left,
            TechProcessForm right
    ) {
        Map<Long, String> leftMap = operationsSignature(left);
        Map<Long, String> rightMap = operationsSignature(right);

        return leftMap.equals(rightMap);
    }

    /**
     * Подпись каждой операции маршрута для сравнения: все поля,
     * влияющие на планирование и выполнение, кроме картинки.
     */
    private Map<Long, String> operationsSignature(TechProcessForm form) {
        Map<Long, String> result = new LinkedHashMap<>();

        if (form.getOperations() == null) {
            return result;
        }

        for (TechProcessForm.TechProcessOperationForm row
                : form.getOperations()) {
            if (row == null || row.getOperationId() == null) {
                continue;
            }

            StringBuilder text = new StringBuilder();

            text.append(row.getOperationId()).append(';');
            text.append(number(row.getLaborHours())).append(';');
            text.append(number(row.getMachineHours())).append(';');
            text.append(row.getDailyLimit()).append(';');
            text.append(nullToEmpty(normalize(row.getNote()))).append(';');
            text.append(row.getKittingGroupSlot()).append(';');
            text.append(sorted(row.getWorkPlaceIds())).append(';');
            text.append(sorted(row.getPredecessorOperationIds()))
                    .append(';');

            List<String> params = new ArrayList<>();

            if (row.getControlParams() != null) {
                for (TechProcessForm.ControlParamRow param
                        : row.getControlParams()) {
                    if (param == null || param.getControlParamId() == null) {
                        continue;
                    }

                    params.add(
                            param.getControlParamId()
                                    + "/" + param.getControlParamValueId()
                                    + "/" + nullToEmpty(
                                            normalize(param.getTextValue()))
                                    + "/" + param.getCellClassifierId()
                                    + "/" + nullToEmpty(
                                            normalize(
                                                    param.getFileFolderPath()))
                                    + "/" + param.getFileCount()
                                    + "/" + param.isMandatory()
                    );
                }
            }

            Collections.sort(params);
            text.append(String.join(",", params));

            result.put(row.getOperationId(), text.toString());
        }

        return result;
    }

    private static String sorted(List<Long> values) {
        if (values == null) {
            return "";
        }

        List<Long> copy = new ArrayList<>();

        for (Long value : values) {
            if (value != null) {
                copy.add(value);
            }
        }

        Collections.sort(copy);

        return copy.toString();
    }

    private static String number(BigDecimal value) {
        return value == null
                ? ""
                : value.stripTrailingZeros().toPlainString();
    }

    private static String normalize(String value) {
        if (value == null) {
            return null;
        }

        String trimmed = value.trim();

        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static boolean sameText(String left, String right) {
        return Objects.equals(normalize(left), normalize(right));
    }

    /**
     * Сборка формы техпроцесса из данных полотна.
     *
     * Операции и их связи превращаются в строки
     * {@link TechProcessForm}, слои полотна — в JSON схемы.
     *
     * @param payload данные, отправленные редактором
     * @return форма техпроцесса
     */
    public TechProcessForm toForm(TechProcessEditorPayload payload) {
        TechProcessForm form = new TechProcessForm();

        form.setId(payload.getProcessId());
        form.setCode(payload.getCode());
        form.setNote(payload.getNote());
        form.setVersion(payload.getVersion());
        form.setProductClassifierId(payload.getProductClassifierId());
        form.setMainSensorGroupSlot(payload.getMainSensorGroupSlot());
        form.setMainSystemGroupSlot(payload.getMainSystemGroupSlot());

        for (TechProcessEditorPayload.OperationRow row
                : payload.getOperations()) {
            TechProcessForm.TechProcessOperationForm target =
                    new TechProcessForm.TechProcessOperationForm();

            target.setOperationId(row.getOperationId());
            target.setLaborHours(row.getLaborHours());
            target.setMachineHours(row.getMachineHours());
            target.setDailyLimit(row.getDailyLimit());
            target.setNote(row.getNote());
            target.setKittingGroupSlot(row.getKittingGroupSlot());
            target.setWorkPlaceIds(
                    nullSafe(row.getWorkPlaceIds())
            );
            target.setPredecessorOperationIds(
                    nullSafe(row.getPredecessorOperationIds())
            );

            for (TechProcessEditorPayload.ControlParamRow param
                    : nullSafe(row.getControlParams())) {
                TechProcessForm.ControlParamRow paramRow =
                        new TechProcessForm.ControlParamRow();

                paramRow.setControlParamId(param.getControlParamId());
                paramRow.setControlParamValueId(
                        param.getControlParamValueId()
                );
                paramRow.setTextValue(param.getTextValue());
                paramRow.setCellClassifierId(param.getCellClassifierId());
                paramRow.setFileFolderPath(param.getFileFolderPath());
                paramRow.setFileCount(param.getFileCount());
                paramRow.setMandatory(param.isMandatory());

                target.getControlParams().add(paramRow);
            }

            form.getOperations().add(target);
        }

        for (TechProcessEditorPayload.KittingGroupRow group
                : nullSafe(payload.getKittingGroups())) {
            TechProcessForm.KittingGroupForm target =
                    new TechProcessForm.KittingGroupForm();

            target.setSlot(group.getSlot());
            target.setName(group.getName());
            target.setItemName(group.getItemName());

            /*
             * В форме по умолчанию уже десять пустых слотов:
             * заменяем их отправленными, иначе слоты задвоились бы.
             */
            form.getKittingGroups().clear();
            form.getKittingGroups().add(target);
        }

        form.setLayoutJson(writeLayout(payload.getLayout()));

        return form;
    }

    /**
     * Слой полотна в JSON-строку для {@code layout_json}.
     */
    private String writeLayout(TechProcessEditorPayload.Layout layout) {
        try {
            return objectMapper.writeValueAsString(
                    layout == null ? new TechProcessEditorPayload.Layout()
                            : layout
            );
        } catch (JsonProcessingException exception) {
            throw new IllegalArgumentException(
                    "Не удалось сохранить схему маршрута",
                    exception
            );
        }
    }

    /**
     * Данные полотна в JSON-строку для страницы редактора.
     *
     * Разделитель «</» экранируется, чтобы закрывающий тег
     * случайно не появился внутри строки данных.
     */
    public String toJson(Map<String, Object> data) {
        try {
            return objectMapper.writeValueAsString(data)
                    .replace("</", "<\\/");
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException(
                    "Не удалось подготовить данные редактора",
                    exception
            );
        }
    }

    private Map<String, Object> baseData(String mode) {
        Map<String, Object> data = new LinkedHashMap<>();

        data.put("mode", mode);
        data.put("kittingGroupSlots", 10);

        return data;
    }

    /**
     * Строка операции маршрута для полотна.
     */
    private Map<String, Object> operationRow(TechProcessOperation node) {
        Operation base = node.getOperation();

        Map<String, Object> row = new LinkedHashMap<>();

        row.put("operationId", base.getId());
        row.put(
                "name",
                base.getOperationName() == null
                        ? null
                        : base.getOperationName().getName()
        );
        row.put(
                "typeCode",
                base.getOperationType() == null
                        ? null
                        : base.getOperationType().getCode()
        );
        row.put(
                "typeName",
                base.getOperationType() == null
                        ? null
                        : base.getOperationType().getName()
        );
        row.put(
                "unitName",
                base.getOrganizationUnit() == null
                        ? null
                        : base.getOrganizationUnit().getName()
        );
        row.put("laborHours", node.getLaborHours());
        row.put("machineHours", node.getMachineHours());
        row.put("dailyLimit", node.getDailyLimit());
        row.put("note", node.getNote());
        row.put("kittingGroupSlot", node.getKittingGroupSlot());

        List<Long> places = new ArrayList<>();

        for (WorkPlace place : node.getWorkPlaces()) {
            places.add(place.getId());
        }

        row.put("workPlaceIds", places);

        List<Long> predecessors = new ArrayList<>();

        for (TechProcessOperation predecessor : node.getPredecessors()) {
            predecessors.add(predecessor.getOperation().getId());
        }

        row.put("predecessorOperationIds", predecessors);

        List<Map<String, Object>> params = new ArrayList<>();

        for (TechProcessOperationControlParam param
                : node.getControlParams()) {
            Map<String, Object> paramRow = new LinkedHashMap<>();

            paramRow.put(
                    "controlParamId",
                    param.getControlParam().getId()
            );

            if (param.getControlParamValue() != null) {
                paramRow.put(
                        "controlParamValueId",
                        param.getControlParamValue().getId()
                );
            }

            if (param.getCellClassifier() != null) {
                paramRow.put(
                        "cellClassifierId",
                        param.getCellClassifier().getId()
                );
            }

            paramRow.put("textValue", param.getTextValue());
            paramRow.put("fileFolderPath", param.getFileFolderPath());
            paramRow.put("fileCount", param.getFileCount());
            paramRow.put("mandatory", param.isMandatory());

            params.add(paramRow);
        }

        row.put("controlParams", params);

        return row;
    }

    /**
     * Группы комплектования маршрута: по строке на каждый слот
     * 1..10, названия подставляются из сохранённых.
     */
    private List<Map<String, Object>> kittingGroupRows(
            TechProcess process
    ) {
        Map<Integer, TechProcessKittingGroup> saved = new LinkedHashMap<>();

        if (process != null) {
            for (TechProcessKittingGroup group : process.getKittingGroups()) {
                saved.put(group.getSlot(), group);
            }
        }

        List<Map<String, Object>> rows = new ArrayList<>();

        for (int slot = 1; slot <= 10; slot++) {
            Map<String, Object> row = new LinkedHashMap<>();

            row.put("slot", slot);

            TechProcessKittingGroup group = saved.get(slot);

            row.put(
                    "name",
                    group == null ? null : group.getName()
            );
            row.put(
                    "itemName",
                    group == null ? null : group.getItemName()
            );

            rows.add(row);
        }

        return rows;
    }

    /**
     * Справочники полотна: операции, рабочие места, контролируемые
     * параметры, ячейки изделия и справочники для создания новой
     * операции.
     */
    private void fillCatalog(
            Map<String, Object> data,
            Long classifierId
    ) {
        List<Map<String, Object>> operations = new ArrayList<>();

        for (Operation operation
                : operationRepository.findAllByOrderByOperationName_NameAsc()) {
            Map<String, Object> row = new LinkedHashMap<>();

            row.put("id", operation.getId());
            row.put(
                    "name",
                    operation.getOperationName() == null
                            ? null
                            : operation.getOperationName().getName()
            );
            row.put(
                    "typeId",
                    operation.getOperationType() == null
                            ? null
                            : operation.getOperationType().getId()
            );
            row.put(
                    "typeName",
                    operation.getOperationType() == null
                            ? null
                            : operation.getOperationType().getName()
            );
            row.put(
                    "typeCode",
                    operation.getOperationType() == null
                            ? null
                            : operation.getOperationType().getCode()
            );
            row.put(
                    "unitId",
                    operation.getOrganizationUnit() == null
                            ? null
                            : operation.getOrganizationUnit().getId()
            );
            row.put(
                    "unitName",
                    operation.getOrganizationUnit() == null
                            ? null
                            : operation.getOrganizationUnit().getName()
            );

            operations.add(row);
        }

        data.put("catalogOperations", operations);

        List<Map<String, Object>> units = new ArrayList<>();

        for (OrganizationUnit unit
                : organizationUnitRepository.findAllByOrderByNameAsc()) {
            Map<String, Object> row = new LinkedHashMap<>();

            row.put("id", unit.getId());
            row.put("name", unit.getName());

            units.add(row);
        }

        data.put("units", units);

        List<Map<String, Object>> types = new ArrayList<>();

        for (OperationType type
                : operationTypeRepository.findAll(
                        Sort.by(Sort.Direction.ASC, "name"))) {
            Map<String, Object> row = new LinkedHashMap<>();

            row.put("id", type.getId());
            row.put("name", type.getName());
            row.put("code", type.getCode());

            types.add(row);
        }

        data.put("operationTypes", types);

        List<Map<String, Object>> workPlaces = new ArrayList<>();

        for (WorkPlace place
                : workPlaceRepository.findByActiveTrueOrderByCodeAsc()) {
            Map<String, Object> row = new LinkedHashMap<>();

            row.put("id", place.getId());
            row.put("code", place.getCode());
            row.put("name", place.getName());

            workPlaces.add(row);
        }

        data.put("workPlaces", workPlaces);

        List<Map<String, Object>> controlParams = new ArrayList<>();

        for (ControlParam param : controlParamRepository.findAllDetailed()) {
            Map<String, Object> row = new LinkedHashMap<>();

            row.put("id", param.getId());
            row.put("name", param.getName());
            row.put("type", param.getType().name());
            row.put("cellMode", param.isCellMode());
            row.put("fileMode", param.isFileMode());

            List<Map<String, Object>> values = new ArrayList<>();

            for (ControlParamValue value : param.getValues()) {
                Map<String, Object> valueRow = new LinkedHashMap<>();

                valueRow.put("id", value.getId());
                valueRow.put("name", value.getValue());

                values.add(valueRow);
            }

            row.put("values", values);

            controlParams.add(row);
        }

        data.put("controlParams", controlParams);

        List<Map<String, Object>> cellOptions = new ArrayList<>();

        if (classifierId != null) {
            for (ProductClassifier cell
                    : classifierRepository.findCellOptionsByOwner(classifierId)) {
                Map<String, Object> row = new LinkedHashMap<>();

                row.put("id", cell.getId());
                row.put("label", cell.getFullDisplayName());

                cellOptions.add(row);
            }
        }

        data.put("cellOptions", cellOptions);

        List<Map<String, Object>> executorRoles = new ArrayList<>();

        for (UserRole role : roleUserRepository.findAll(
                Sort.by(Sort.Direction.ASC, "displayName"))) {
            Map<String, Object> row = new LinkedHashMap<>();

            row.put("id", role.getId());
            row.put("name", role.getDisplayName());

            executorRoles.add(row);
        }

        data.put("executorRoles", executorRoles);

        List<Map<String, Object>> services = new ArrayList<>();

        for (ProductionService service : productionServiceRepository.findAll(
                Sort.by(Sort.Direction.ASC, "name"))) {
            Map<String, Object> row = new LinkedHashMap<>();

            row.put("id", service.getId());
            row.put("name", service.getName());

            services.add(row);
        }

        data.put("services", services);

        List<Map<String, Object>> organizationUnits = new ArrayList<>();

        for (OrganizationUnit unit
                : organizationUnitRepository.findAllByOrderByNameAsc()) {
            Map<String, Object> row = new LinkedHashMap<>();

            row.put("id", unit.getId());
            row.put("name", unit.getName());
            row.put(
                    "serviceId",
                    unit.getService() == null
                            ? null
                            : unit.getService().getId()
            );

            organizationUnits.add(row);
        }

        data.put("organizationUnits", organizationUnits);
    }

    private String classifierLabel(ProductClassifier classifier) {
        if (classifier == null) {
            return null;
        }

        StringBuilder label = new StringBuilder();

        if (classifier.getCode() != null) {
            label.append("Код ").append(classifier.getCode());
        }

        if (classifier.getDisplayName() != null) {
            if (!label.isEmpty()) {
                label.append(" — ");
            }

            label.append(classifier.getDisplayName());
        }

        return label.isEmpty() ? null : label.toString();
    }

    private static <T> List<T> nullSafe(List<T> source) {
        return source == null ? new ArrayList<>() : source;
    }
}