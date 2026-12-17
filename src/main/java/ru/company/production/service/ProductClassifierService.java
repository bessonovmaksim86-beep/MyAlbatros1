package ru.company.production.service;

import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.company.production.dto.ClassifierForm;
import ru.company.production.dto.ClassifierInclusionForm;
import ru.company.production.dto.SystemComponentForm;
import ru.company.production.entity.*;
import ru.company.production.repository.ProductClassifierRepository;
import ru.company.production.repository.SensorCatalogRepository;

import java.math.BigDecimal;
import java.util.*;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class ProductClassifierService {
    private static final BigDecimal MIN_QUANTITY = new BigDecimal("0.001");
    private final ProductClassifierRepository classifiers;
    private final SensorCatalogRepository sensors;

    @Transactional(readOnly = true)
    public List<ProductClassifier> findAll() { return classifiers.findAllDetailed(); }

    @Transactional(readOnly = true)
    public Map<ProductType, Long> countByProductType() {
        EnumMap<ProductType, Long> result = new EnumMap<>(ProductType.class);
        Arrays.stream(ProductType.values()).forEach(type -> result.put(type, 0L));
        classifiers.countGroupedByProductType().forEach(row ->
                result.put(row.getProductType(), row.getTotal()));
        return Collections.unmodifiableMap(result);
    }

    @Transactional(readOnly = true)
    public ProductClassifier findOne(Long id) { return get(id); }

    @Transactional(readOnly = true)
    public List<SensorCatalog> findSensors() { return sensors.findAllByOrderByNameAsc(); }

    @Transactional(readOnly = true)
    public List<ProductClassifier> inclusionOptions(Long excludedClassifierId) {
        return classifiers.findInclusionOptionsDetailed(excludedClassifierId);
    }

    @Transactional(readOnly = true)
    public List<ProductClassifier> deviceOptions(Long excludedClassifierId) {
        return classifiers.findDeviceOptions(excludedClassifierId);
    }

    @Transactional(readOnly = true)
    public ClassifierForm getForm(Long id) {
        ProductClassifier classifier = get(id);
        ClassifierForm form = new ClassifierForm();
        form.setId(classifier.getId());
        form.setCode(classifier.getCode());
        form.setProductType(classifier.getProductType());
        form.setName(classifier.getName());
        form.setNote(classifier.getNote());
        form.setVersion(classifier.getVersion());
        form.setPrintNumberOverQr(classifier.isPrintNumberOverQr());
        if (classifier.getSensorCatalog() != null) {
            form.setSensorCatalogId(classifier.getSensorCatalog().getId());
        }
        List<ClassifierInclusionForm> rows = new ArrayList<>();
        for (ClassifierInclusion inclusion : classifier.getInclusions()) {
            ClassifierInclusionForm row = new ClassifierInclusionForm();
            row.setTargetId(inclusion.getTarget().getId());
            row.setQuantity(inclusion.getQuantity());
            row.setMaxQuantity(inclusion.getMaxQuantity());
            row.setQuantityFromName(inclusion.isQuantityFromName());
            row.setNamePhrase(inclusion.getNamePhrase());
            row.setNameSeparator(inclusion.getNameSeparator());
            row.setUnit(inclusion.getUnit());
            row.setInclusionMode(inclusion.getInclusionMode());
            rows.add(row);
        }
        form.setInclusions(rows);
        List<SystemComponentForm> componentRows = new ArrayList<>();
        for (SystemComponent component : classifier.getSystemComponents()) {
            SystemComponentForm row = new SystemComponentForm();
            if (component.getSensorCatalog() != null) {
                row.setSensorCatalogId(component.getSensorCatalog().getId());
            }
            if (component.getComponentClassifier() != null) {
                row.setComponentClassifierId(component.getComponentClassifier().getId());
            }
            row.setQuantity(component.getQuantity());
            row.setMaxQuantity(component.getMaxQuantity());
            row.setUnit(component.getUnit());
            row.setInclusionMode(component.getInclusionMode());
            componentRows.add(row);
        }
        form.setSystemComponents(componentRows);
        return form;
    }

    @Transactional
    public void create(ClassifierForm form) {
        validate(form, null);
        if (classifiers.existsByCode(form.getCode())) {
            throw new IllegalArgumentException("Код уже используется");
        }
        ProductClassifier classifier = new ProductClassifier();
        copy(form, classifier);
        replaceRows(form, classifier);
        replaceSystemRows(form, classifier);
        save(classifier);
    }

    @Transactional
    public void update(Long id, ClassifierForm form) {
        ProductClassifier classifier = get(id);
        validate(form, id);
        if (!Objects.equals(classifier.getVersion(), form.getVersion())) {
            throw new IllegalStateException("Запись уже изменена другим пользователем. Обновите страницу и повторите операцию.");
        }
        if (classifiers.existsByCodeAndIdNot(form.getCode(), id)) {
            throw new IllegalArgumentException("Код уже используется");
        }
        copy(form, classifier);
        classifier.clearInclusions();
        classifier.clearSystemComponents();
        classifiers.flush();
        replaceRows(form, classifier);
        replaceSystemRows(form, classifier);
        save(classifier);
    }

    @Transactional
    public void delete(Long id) {
        ProductClassifier classifier = get(id);
        try {
            classifiers.delete(classifier);
            classifiers.flush();
        } catch (DataIntegrityViolationException exception) {
            throw new IllegalStateException("Невозможно удалить классификатор. Он используется в составе другого классификатора.", exception);
        }
    }

    private ProductClassifier get(Long id) {
        return classifiers.findDetailedById(id).orElseThrow(() ->
                new EntityNotFoundException("Классификатор с идентификатором " + id + " не найден"));
    }

    private void copy(ClassifierForm form, ProductClassifier classifier) {
        classifier.setCode(form.getCode());
        classifier.setProductType(form.getProductType());
        classifier.setNote(trim(form.getNote()));
        classifier.setPrintNumberOverQr(form.isPrintNumberOverQr());

        /*
         * Наименование пишут изделия всех типов: у датчика это не повтор
         * рода из справочника, а исполнение («12-1», «01А-1») — по нему
         * SensorClassifierMatcher различает датчики одного рода, а список
         * классификаторов показывает род вместе с исполнением. Обнуление
         * поля для датчика стирало бы исполнение из БД при каждой правке
         * классификатора.
         */
        classifier.setName(trim(form.getName()));
        if (form.getProductType() == ProductType.SENSOR) {
            SensorCatalog sensor = sensors.findById(form.getSensorCatalogId()).orElseThrow(() ->
                    new EntityNotFoundException("Выбранный датчик не найден"));
            classifier.setSensorCatalog(sensor);
        } else {
            classifier.setSensorCatalog(null);
        }
    }

    private void replaceRows(ClassifierForm form, ProductClassifier owner) {
        List<ClassifierInclusionForm> rows = selectedRows(form);
        if (rows.isEmpty()) return;
        if (owner.getProductType() == ProductType.CELL) {
            throw new IllegalArgumentException("Для ячейки нельзя указывать состав изделия");
        }
        Set<Long> targetIds = new HashSet<>();
        for (ClassifierInclusionForm row : rows) {
            validateInclusionRow(row);
            if (!targetIds.add(row.getTargetId())) {
                throw new IllegalArgumentException("Входящее изделие повторяется");
            }
            if (Objects.equals(owner.getId(), row.getTargetId())) {
                throw new IllegalArgumentException("Классификатор не может входить сам в себя");
            }
        }
        Map<Long, ProductClassifier> targets = new HashMap<>();
        classifiers.findAllById(targetIds).forEach(target -> targets.put(target.getId(), target));
        if (targets.size() != targetIds.size()) {
            throw new EntityNotFoundException("Одно из входящих изделий не найдено");
        }
        for (ClassifierInclusionForm row : rows) {
            validateAllowedTargetType(owner.getProductType(), targets.get(row.getTargetId()).getProductType());
        }
        int position = 0;
        for (ClassifierInclusionForm row : rows) {
            ClassifierInclusion inclusion = new ClassifierInclusion();
            inclusion.setTarget(targets.get(row.getTargetId()));
            inclusion.setQuantity(row.getQuantity());
            inclusion.setMaxQuantity(row.getMaxQuantity());
            inclusion.setQuantityFromName(row.isQuantityFromName());
            inclusion.setNamePhrase(row.isQuantityFromName() ? trim(row.getNamePhrase()) : null);
            inclusion.setNameSeparator(row.isQuantityFromName() ? trim(row.getNameSeparator()) : null);
            inclusion.setUnit(row.getUnit());
            inclusion.setInclusionMode(row.getInclusionMode());
            inclusion.setPosition(position++);
            owner.addInclusion(inclusion);
        }
    }

    private void replaceSystemRows(ClassifierForm form, ProductClassifier system) {
        List<SystemComponentForm> rows = selectedSystemRows(form);
        if (rows.isEmpty()) return;
        if (system.getProductType() != ProductType.SYSTEM) {
            throw new IllegalArgumentException("Состав системы задаётся только для системы");
        }
        Set<Long> sensorIds = new HashSet<>();
        Set<Long> deviceIds = new HashSet<>();
        for (SystemComponentForm row : rows) {
            validateSystemRow(row);
            if (row.getSensorCatalogId() != null) {
                if (!sensorIds.add(row.getSensorCatalogId())) {
                    throw new IllegalArgumentException("Род датчика повторяется в составе системы");
                }
            } else {
                if (Objects.equals(system.getId(), row.getComponentClassifierId())) {
                    throw new IllegalArgumentException("Система не может входить сама в себя");
                }
                if (!deviceIds.add(row.getComponentClassifierId())) {
                    throw new IllegalArgumentException("Прибор повторяется в составе системы");
                }
            }
        }
        Map<Long, SensorCatalog> sensorRefs = new HashMap<>();
        if (!sensorIds.isEmpty()) {
            sensors.findAllById(sensorIds).forEach(s -> sensorRefs.put(s.getId(), s));
            if (sensorRefs.size() != sensorIds.size()) {
                throw new EntityNotFoundException("Один из родов датчиков не найден");
            }
        }
        Map<Long, ProductClassifier> deviceRefs = new HashMap<>();
        if (!deviceIds.isEmpty()) {
            classifiers.findAllById(deviceIds).forEach(d -> deviceRefs.put(d.getId(), d));
            if (deviceRefs.size() != deviceIds.size()) {
                throw new EntityNotFoundException("Один из приборов не найден");
            }
            for (ProductClassifier device : deviceRefs.values()) {
                if (device.getProductType() != ProductType.DEVICE) {
                    throw new IllegalArgumentException("В состав системы входят только роды датчиков и приборы");
                }
            }
        }
        int position = 0;
        for (SystemComponentForm row : rows) {
            SystemComponent component = new SystemComponent();
            if (row.getSensorCatalogId() != null) {
                component.setSensorCatalog(sensorRefs.get(row.getSensorCatalogId()));
            } else {
                component.setComponentClassifier(deviceRefs.get(row.getComponentClassifierId()));
            }
            component.setQuantity(row.getQuantity());
            component.setMaxQuantity(row.getMaxQuantity());
            component.setUnit(row.getUnit());
            component.setInclusionMode(row.getInclusionMode());
            component.setPosition(position++);
            system.addSystemComponent(component);
        }
    }

    private List<SystemComponentForm> selectedSystemRows(ClassifierForm form) {
        if (form.getSystemComponents() == null) return List.of();
        return form.getSystemComponents().stream().filter(Objects::nonNull)
                .filter(row -> row.getSensorCatalogId() != null
                        || row.getComponentClassifierId() != null)
                .toList();
    }

    private void validateSystemRows(ClassifierForm form, Long currentClassifierId) {
        List<SystemComponentForm> rows = selectedSystemRows(form);
        if (rows.isEmpty()) return;
        if (form.getProductType() != ProductType.SYSTEM) {
            throw new IllegalArgumentException("Состав системы задаётся только для системы");
        }
        Set<Long> sensorIds = new HashSet<>();
        Set<Long> deviceIds = new HashSet<>();
        for (SystemComponentForm row : rows) {
            validateSystemRow(row);
            if (row.getSensorCatalogId() != null) {
                if (!sensorIds.add(row.getSensorCatalogId())) {
                    throw new IllegalArgumentException("Род датчика повторяется в составе системы");
                }
            } else {
                if (Objects.equals(currentClassifierId, row.getComponentClassifierId())) {
                    throw new IllegalArgumentException("Система не может входить сама в себя");
                }
                if (!deviceIds.add(row.getComponentClassifierId())) {
                    throw new IllegalArgumentException("Прибор повторяется в составе системы");
                }
            }
        }
    }

    private void validateSystemRow(SystemComponentForm row) {
        if (row.getSensorCatalogId() != null && row.getComponentClassifierId() != null) {
            throw new IllegalArgumentException("Компонент системы: выберите род датчика или прибор");
        }
        if (row.getSensorCatalogId() == null && row.getComponentClassifierId() == null) {
            throw new IllegalArgumentException("Выберите компонент состава системы");
        }
        if (row.getQuantity() == null || row.getQuantity().compareTo(MIN_QUANTITY) < 0) {
            throw new IllegalArgumentException("Количество должно быть не меньше 0.001");
        }
        if (row.getMaxQuantity() != null
                && row.getMaxQuantity().compareTo(row.getQuantity()) < 0) {
            throw new IllegalArgumentException(
                    "Максимальное количество не может быть меньше фактического");
        }
        if (row.getInclusionMode() == null) throw new IllegalArgumentException("Выберите режим включения компонента");
        if (row.getUnit() == null) throw new IllegalArgumentException("Выберите единицу измерения");
    }

    private void validateAllowedTargetType(ProductType ownerType, ProductType targetType) {
        boolean allowed = switch (ownerType) {
            case SENSOR, DEVICE -> targetType == ProductType.CELL;
            /* Состав системы хранится отдельно в system_components. */
            case SYSTEM, CELL -> false;
        };
        if (!allowed) throw new IllegalArgumentException("Недопустимый тип изделия в составе");
    }

    private void validateInclusionRow(ClassifierInclusionForm row) {
        if (row.getQuantity() == null || row.getQuantity().compareTo(MIN_QUANTITY) < 0) {
            throw new IllegalArgumentException("Количество должно быть не меньше 0.001");
        }
        if (row.getMaxQuantity() != null
                && row.getMaxQuantity().compareTo(row.getQuantity()) < 0) {
            throw new IllegalArgumentException(
                    "Максимальное количество не может быть меньше фактического");
        }
        if (row.getInclusionMode() == null) throw new IllegalArgumentException("Выберите режим включения изделия");
        if (row.getUnit() == null) throw new IllegalArgumentException("Выберите единицу измерения");
        /*
         * Количество из наименования (V130) без фразы и разделителя
         * не имеет источника: перечисление негде искать, и предел
         * получился бы нулевым для всех изделий позиции.
         */
        if (row.isQuantityFromName()) {
            if (trim(row.getNamePhrase()) == null) {
                throw new IllegalArgumentException("Укажите фразу, после которой в наименовании идёт перечисление");
            }
            if (trim(row.getNameSeparator()) == null) {
                throw new IllegalArgumentException("Укажите разделитель элементов перечисления");
            }
        }
    }

    /**
     * Исполнение датчика обязано быть уникальным в рамках рода.
     *
     * Полное обозначение датчика складывается из наименования рода и
     * его исполнения, поэтому два классификатора одного рода с одним
     * product_name неразличимы: подбор по полному обозначению в позиции
     * заказа (SensorClassifierMatcher) возвращал бы сразу несколько
     * изделий и отказывал диспетчеру.
     *
     * Пустое исполнение не проверяют: род без значимых параметров
     * поиска может не иметь маски, и такие записи различаются кодом.
     */
    private void validateSensorExecution(ClassifierForm form, Long currentClassifierId) {
        if (form.getProductType() != ProductType.SENSOR) return;
        String execution = trim(form.getName());
        if (execution == null) return;
        List<Integer> taken = classifiers.findSensorCodesByExecution(
                form.getSensorCatalogId(), execution, currentClassifierId);
        if (taken.isEmpty()) return;
        String sensorClass = sensors.findById(form.getSensorCatalogId())
                .map(SensorCatalog::getName)
                .map(this::trim)
                .orElse("выбранного рода");
        throw new IllegalArgumentException("Наименование «" + execution
                + "» уже использует датчик рода «" + sensorClass + "» (код "
                + taken.stream().map(String::valueOf).collect(Collectors.joining(", "))
                + "). В рамках одного рода датчиков наименования не должны повторяться.");
    }

    private void validate(ClassifierForm form, Long currentClassifierId) {
        if (form.getCode() == null || form.getCode() < 1000 || form.getCode() > 9999) {
            throw new IllegalArgumentException("Код классификатора должен быть в диапазоне от 1000 до 9999");
        }
        if (form.getProductType() == null) throw new IllegalArgumentException("Выберите тип изделия");
        if (form.getProductType() == ProductType.SENSOR) {
            if (form.getSensorCatalogId() == null) throw new IllegalArgumentException("Выберите датчик");
            validateSensorExecution(form, currentClassifierId);
        } else if (trim(form.getName()) == null) {
            throw new IllegalArgumentException("Укажите наименование");
        }
        List<ClassifierInclusionForm> rows = selectedRows(form);
        if (form.getProductType() == ProductType.CELL && !rows.isEmpty()) {
            throw new IllegalArgumentException("Для ячейки нельзя указывать состав изделия");
        }
        Set<Long> ids = new HashSet<>();
        for (ClassifierInclusionForm row : rows) {
            validateInclusionRow(row);
            if (Objects.equals(currentClassifierId, row.getTargetId())) {
                throw new IllegalArgumentException("Классификатор не может входить сам в себя");
            }
            if (!ids.add(row.getTargetId())) throw new IllegalArgumentException("Входящее изделие повторяется");
        }
        validateSystemRows(form, currentClassifierId);
    }

    private List<ClassifierInclusionForm> selectedRows(ClassifierForm form) {
        if (form.getInclusions() == null) return List.of();
        return form.getInclusions().stream().filter(Objects::nonNull)
                .filter(row -> row.getTargetId() != null).toList();
    }

    private void save(ProductClassifier classifier) {
        try {
            classifiers.saveAndFlush(classifier);
        } catch (DataIntegrityViolationException exception) {
            throw new IllegalArgumentException("Не удалось сохранить классификатор. Проверьте уникальность кода и связанные изделия.", exception);
        }
    }

    private String trim(String value) {
        if (value == null) return null;
        String result = value.trim();
        return result.isEmpty() ? null : result;
    }
}
