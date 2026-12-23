package ru.company.production.service;

import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.company.production.dto.TechProcessListItemDto;
import ru.company.production.dto.TechProcessForm;
import ru.company.production.dto.TechProcessGraphView;
import ru.company.production.dto.TechProcessOperationGroup;
import ru.company.production.entity.ControlParam;
import ru.company.production.entity.ControlParamType;
import ru.company.production.entity.ControlParamValue;
import ru.company.production.entity.Operation;
import ru.company.production.entity.OperationTypeCode;
import ru.company.production.entity.ProductClassifier;
import ru.company.production.entity.ProductType;
import ru.company.production.entity.TechProcess;
import ru.company.production.entity.TechProcessClassifier;
import ru.company.production.entity.TechProcessKittingGroup;
import ru.company.production.entity.TechProcessOperation;
import ru.company.production.entity.TechProcessOperationControlParam;
import ru.company.production.entity.WorkPlace;
import ru.company.production.repository.AppliedClassifierView;
import ru.company.production.repository.ClassifierOptionProjection;
import ru.company.production.repository.ClassifierRouteOptionView;
import ru.company.production.repository.ControlParamRepository;
import ru.company.production.repository.OperationRepository;
import ru.company.production.repository.OrderScheduleRowRepository;
import ru.company.production.repository.ProductClassifierRepository;
import ru.company.production.repository.ProductionOrderRepository;
import ru.company.production.repository.RepairOrderRepository;
import ru.company.production.repository.TechProcessClassifierRepository;
import ru.company.production.repository.TechProcessRepository;
import ru.company.production.repository.TechProcessListItemView;
import ru.company.production.repository.WorkPlaceRepository;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
@RequiredArgsConstructor
public class TechProcessService {

    /*
     * Продолжительность рабочего дня в часах — используется
     * для перевода длительности маршрута в рабочие дни.
     */
    private static final int WORKDAY_HOURS = 8;

    /*
     * Число слотов групп комплектования: 1..10. Ограничение
     * держат и в форме, и в проверках сервиса — слот вне диапазона
     * означал бы группу, которую не выбрать в выпадающем списке.
     */
    private static final int KITTING_GROUP_SLOTS = 10;

    private final TechProcessRepository techProcessRepository;
    private final TechProcessClassifierRepository linkRepository;
    private final ProductClassifierRepository classifierRepository;
    private final OperationRepository operationRepository;
    private final WorkPlaceRepository workPlaceRepository;
    private final ControlParamRepository controlParamRepository;

    /*
     * Дальность использования маршрута. Отдельные репозитории, а не
     * обход заказов через техпроцесс: маршрут могут назначить заказу,
     * заявке на ремонт и строке плана, и все три связи держат на него
     * внешний ключ без каскада.
     */
    private final ProductionOrderRepository productionOrderRepository;
    private final RepairOrderRepository repairOrderRepository;
    private final OrderScheduleRowRepository scheduleRowRepository;

    private final TechProcessCodeGenerator codeGenerator;

    @Transactional(readOnly = true)
    public List<TechProcess> findAll() {
        return techProcessRepository.findAllDetailed();
    }

    /*
     * Список для страницы техпроцессов: отдельной строкой на каждое
     * изделие, к которому применён маршрут.
     */
    @Transactional(readOnly = true)
    public List<TechProcessListItemView> findAllWithClassifiers() {
        return techProcessRepository.findAllWithAppliedClassifiers();
    }

    /**
     * Список для страницы техпроцессов: маршрут одной строкой,
     * привязанные к нему изделия — списком подписей.
     *
     * Группируют строки {@link #findAllWithClassifiers()}, а не новый
     * запрос: подписка изделия уже собрана в проекции, а дублировать
     * её во второй выборке значило бы разъезжаться с тем, что видит
     * технолог на других страницах.
     */
    @Transactional(readOnly = true)
    public List<TechProcessListItemDto> findAllGroupedByProcess() {
        Map<Long, Row> rowsById = new LinkedHashMap<>();

        for (TechProcessListItemView row
                : techProcessRepository.findAllWithAppliedClassifiers()) {

            Row grouped = rowsById.computeIfAbsent(
                    row.getId(),
                    id -> new Row(id, row.getCode(),
                            row.getOperationCount())
            );

            grouped.classifiers.add(classifierLabel(row));
            grouped.productTypes.add(row.getProductType());
            grouped.classifierIds.add(row.getClassifierId());

            if (row.getSensorClassId() != null) {
                grouped.sensorClassIds.add(row.getSensorClassId());
            }
        }

        /*
         * Строка = маршрут, поэтому порядок — по коду маршрута:
         * исходная выборка отсортирована по изделию, и без явной
         * сортировки «ТП-001» попал бы в середину списка.
         */
        return rowsById.values().stream()
                .sorted(Comparator.comparing(row -> row.code))
                .map(Row::toDto)
                .toList();
    }

    /* Накопление строк одного техпроцесса при группировке. */
    private static final class Row {

        private final Long id;
        private final String code;
        private final long operationCount;
        private final List<String> classifiers = new ArrayList<>();
        private final Set<ProductType> productTypes =
                new LinkedHashSet<>();
        private final Set<Long> classifierIds = new LinkedHashSet<>();
        private final Set<Long> sensorClassIds = new LinkedHashSet<>();

        private Row(Long id, String code, long operationCount) {
            this.id = id;
            this.code = code;
            this.operationCount = operationCount;
        }

        private TechProcessListItemDto toDto() {
            return new TechProcessListItemDto(
                    id,
                    code,
                    operationCount,
                    List.copyOf(classifiers),
                    Set.copyOf(productTypes),
                    Set.copyOf(classifierIds),
                    Set.copyOf(sensorClassIds)
            );
        }
    }

    /**
     * Подпись привязанного изделия: код, вид, род датчика и
     * наименование. Род датчика и наименование могут отсутствовать —
     * у изделия типа «Датчик» своего наименования нет, у ячейки нет
     * каталога датчиков.
     */
    private static String classifierLabel(TechProcessListItemView row) {
        StringBuilder label = new StringBuilder()
                .append("Код ")
                .append(row.getClassifierCode())
                .append(" — ")
                .append(row.getProductType().getDisplayName());

        if (row.getSensorClassName() != null
                && !row.getSensorClassName().isBlank()) {
            label.append(" — ").append(row.getSensorClassName());
        }

        if (row.getClassifierName() != null
                && !row.getClassifierName().isBlank()) {
            label.append(" — ").append(row.getClassifierName());
        }

        return label.toString();
    }

    /**
     * Полные данные техпроцесса для отображения 
     * (шапка, изделие, операции с нормами).
     */
    @Transactional(readOnly = true)
    public TechProcess getDetailed(Long id) {
        return getFull(id);
    }

    @Transactional(readOnly = true)
    public long countActive() {
        return techProcessRepository.countByActiveTrue();
    }

    @Transactional(readOnly = true)
    public List<Operation> findActiveOperations() {
        return operationRepository.findAllByOrderByOperationName_NameAsc();
    }

    /**
     * Операции для конструктора техпроцесса — сгруппированные по типу.
     *
     * Группировка нужна в шаблоне tp-fields.html: вместо плоского
     * списка пользователь видит <optgroup>, разделённый по типам
     * (производственная, контрольная, комплектовочная и т.д.).
     */
    @Transactional(readOnly = true)
    public List<TechProcessOperationGroup> findActiveOperationsGrouped() {
        return TechProcessOperationGroup.of(
                operationRepository.findAllByOrderByOperationName_NameAsc()
        );
    }

    @Transactional(readOnly = true)
    public List<ProductClassifier> findClassifiers() {
        return classifierRepository.findAllByOrderByCodeAsc();
    }

    /*
     * Справочник рабочих мест для конструктора маршрута.
     * Нужны только id и подпись (код + наименование) — оба не lazy.
     */
    @Transactional(readOnly = true)
    public List<WorkPlace> findActiveWorkPlaces() {
        return workPlaceRepository.findByActiveTrueOrderByCodeAsc();
    }

    public List<ClassifierOptionProjection> findClassifierOptions() {
        return classifierRepository.findAllOptions();
    }

    /*
     * Справочник контролируемых параметров для конструктора маршрута:
     * виды параметров вместе с их вариантами. Форма маршрута только
     * читает его — ведёт справочник технолог в разделе
     * «Контролируемые параметры».
     */
    @Transactional(readOnly = true)
    public List<ControlParam> findControlParams() {
        return controlParamRepository.findAllDetailed();
    }

    /**
     * Ячейки, входящие в изделие техпроцесса.
     *
     * Нужны форме техпроцесса как источник значений для параметра
     * «…ячейки…»: список строит шаблон, а open-in-view выключен,
     * поэтому состав читают здесь, а не из ленивой коллекции
     * классификатора.
     */
    @Transactional(readOnly = true)
    public List<ProductClassifier> findCellOptions(Long classifierId) {
        if (classifierId == null) {
            return List.of();
        }

        return classifierRepository.findCellOptionsByOwner(classifierId);
    }

    public String nextCode() {
        return codeGenerator.next(techProcessRepository.findAllCodes());
    }

    /**
     * Подпись техпроцесса-источника для шага выбора изделия:
     * «ТП-0005 — 5004 Ячейка — ПВВ1».
     *
     * Возвращают строку, а не сущность: open-in-view выключен, и
     * шаблон не смог бы прочитать ленивое изделие вне транзакции.
     */
    @Transactional(readOnly = true)
    public String describeSource(Long id) {
        TechProcess process = techProcessRepository
                .findHeaderById(id)
                .orElseThrow(() -> new EntityNotFoundException(
                        "Техпроцесс с идентификатором "
                                + id
                                + " не найден"
                ));

        ProductClassifier classifier = process.getProductClassifier();

        return process.getCode()
                + " — "
                + classifier.getCode()
                + " "
                + classifier.getDisplayName();
    }

    /**
     * Проверка сохранённого маршрута на операции вне маршрута.
     *
     * Нужна не только технологу при сохранении: маршрут могли
     * составить до появления правила, и назначать его заказу нельзя —
     * выпуск по нему идёт некомплектно. Правило одно для обеих
     * сторон, поэтому проверку держат здесь, а не в вызывающем
     * сервисе.
     */
    @Transactional(readOnly = true)
    public void requireConnectedRoute(Long processId) {
        TechProcess process = getFull(processId);

        List<TechProcessOperation> nodes = new ArrayList<>(
                new LinkedHashSet<>(process.getOperations())
        );

        List<String> detached = detachedOperationNames(nodes);

        if (!detached.isEmpty()) {
            throw new IllegalArgumentException(
                    detachedMessage(
                            "«" + process.getCode() + "»",
                            detached
                    )
            );
        }
    }

    /**
     * Форма нового техпроцесса, повторяющего состав указанного
     * маршрута.
     *
     * Копии подлежат операции, нормы, зависимости и рабочие места:
     * технологу проще поправить готовый маршрут, чем собирать его с
     * нуля. Не копируют:
     *   идентификатор, версию и код — это новый маршрут, а не
     *   правка прежнего; код выдают следующий по порядку;
     *   изделие — его выбирают на шаге выбора, иначе копия
     *   назначилась бы исходному изделию второй базовой записью;
     *   ячейки в контролируемых параметрах — значение «…ячейки…»
     *   берут из состава изделия, а у нового изделия состав свой,
     *   поэтому параметр оставляют без значения, а технолог вписывает
     *   ячейку своего изделия.
     */
    @Transactional(readOnly = true)
    public TechProcessForm createFormFrom(Long id) {
        TechProcessForm form = getForm(id);

        form.setId(null);
        form.setVersion(null);
        form.setCode(nextCode());
        form.setProductClassifierId(null);

        for (TechProcessForm.TechProcessOperationForm row
                : form.getOperations()) {
            for (TechProcessForm.ControlParamRow param
                    : row.getControlParams()) {
                param.setCellClassifierId(null);
            }
        }

        return form;
    }

    /**
     * Форма для создания или повторного отображения после ошибки.
     */
    @Transactional(readOnly = true)
    public TechProcessForm getForm(Long id) {
        TechProcess process = getFull(id);

        TechProcessForm form = new TechProcessForm();
        form.setId(process.getId());
        form.setCode(process.getCode());
        form.setNote(process.getNote());
        form.setVersion(process.getVersion());
        form.setProductClassifierId(
                process.getProductClassifier().getId()
        );
        form.setLayoutJson(process.getLayoutJson());

        for (TechProcessOperation node : process.getOperations()) {
            TechProcessForm.TechProcessOperationForm row =
                    new TechProcessForm.TechProcessOperationForm();

            row.setOperationId(node.getOperation().getId());
            row.setLaborHours(node.getLaborHours());
            row.setMachineHours(node.getMachineHours());
            row.setDailyLimit(node.getDailyLimit());
            row.setNote(node.getNote());
            row.setKittingGroupSlot(node.getKittingGroupSlot());

            /*
             * Операция может быть привязана к нескольким рабочим
             * местам — передаём в форму все выбранные.
             */
            List<Long> placeIds = new ArrayList<>();

            for (WorkPlace place : node.getWorkPlaces()) {
                placeIds.add(place.getId());
            }

            row.setWorkPlaceIds(placeIds);

            List<Long> predecessors = new ArrayList<>();

            for (TechProcessOperation predecessor
                    : node.getPredecessors()) {
                predecessors.add(predecessor.getOperation().getId());
            }

            row.setPredecessorOperationIds(predecessors);

            /*
             * Контролируемые параметры: в форму уходят идентификаторы
             * вида и значения из справочника плюс отметка
             * обязательности.
             *
             * У параметра типа TEXT_INPUT варианта в справочнике нет,
             * и в форму вместо него уходит вписанный текст — иначе
             * обращение к controlParamValue дало бы NPE.
             *
             * У режима CELL_LIST ячейка хранится в cellClassifier, и
             * её ID уходит в форму — сервер вернёт её же при повторном
             * открытии.
             */
            for (TechProcessOperationControlParam param
                    : node.getControlParams()) {
                TechProcessForm.ControlParamRow paramRow =
                        new TechProcessForm.ControlParamRow();

                paramRow.setControlParamId(
                        param.getControlParam().getId()
                );

                if (param.getControlParamValue() != null) {
                    paramRow.setControlParamValueId(
                            param.getControlParamValue().getId()
                    );
                } else if (param.getCellClassifier() != null) {
                    paramRow.setCellClassifierId(
                            param.getCellClassifier().getId()
                    );
                } else if (!param.getControlParam().isFileMode()) {
                    paramRow.setTextValue(param.getTextValue());
                }

                if (param.getControlParam().isFileMode()) {
                    paramRow.setFileFolderPath(param.getFileFolderPath());
                    paramRow.setFileCount(param.getFileCount());
                }

                paramRow.setMandatory(param.isMandatory());

                row.getControlParams().add(paramRow);
            }

            form.getOperations().add(row);
        }

        fillKittingGroups(form, process);

        return form;
    }

    /**
     * Группы комплектования в форму: по строке на каждый слот
     * 1..10, названия подставляются из сохранённых.
     *
     * Пустые слоты не выбрасывают: номер слота — это то, что
     * технолог выбирает в выпадающем списке операции, и список
     * обязан быть одинаковым и у операции, и у полей внизу формы.
     */
    private void fillKittingGroups(
            TechProcessForm form,
            TechProcess process
    ) {
        Map<Integer, TechProcessKittingGroup> saved = new HashMap<>();

        for (TechProcessKittingGroup group : process.getKittingGroups()) {
            saved.put(group.getSlot(), group);
        }

        List<TechProcessForm.KittingGroupForm> rows = new ArrayList<>();

        for (int slot = 1; slot <= KITTING_GROUP_SLOTS; slot++) {
            TechProcessForm.KittingGroupForm row =
                    new TechProcessForm.KittingGroupForm();

            row.setSlot(slot);

            TechProcessKittingGroup group = saved.get(slot);

            if (group != null) {
                row.setName(group.getName());
                row.setItemName(group.getItemName());
            }

            rows.add(row);
        }

        form.setKittingGroups(rows);
        form.setMainSensorGroupSlot(process.getMainSensorGroupSlot());
        form.setMainSystemGroupSlot(process.getMainSystemGroupSlot());
    }

    @Transactional
    public TechProcess create(TechProcessForm form) {
        if (techProcessRepository.existsByCode(normalizeCode(form))) {
            throw new IllegalArgumentException(
                    "Техпроцесс с таким кодом уже существует"
            );
        }

        TechProcess process = new TechProcess();
        apply(form, process);

        return save(process);
    }

    @Transactional
    public TechProcess update(Long id, TechProcessForm form) {
        TechProcess process = getFull(id);

        if (process.getVersion() != null
                && !process.getVersion().equals(form.getVersion())) {
            throw new IllegalStateException(
                    "Запись уже изменена другим пользователем. "
                            + "Обновите страницу и повторите операцию."
            );
        }

        if (techProcessRepository.existsByCodeAndIdNot(
                normalizeCode(form), id)) {
            throw new IllegalArgumentException(
                    "Техпроцесс с таким кодом уже существует"
            );
        }

        process.clearOperations();
        process.clearKittingGroups();

        /*
         * Запись сменяемых строк маршрута до сборки новых: иначе
         * уникальный ключ «маршрут — операция» сработал бы на
         * вставке повторной строки. Запись вынесена под обработку:
         * ограничение базы здесь вылетает до отправки формы
         * обратно, а не на коммите транзакции.
         */
        try {
            techProcessRepository.flush();
        } catch (DataIntegrityViolationException exception) {
            throw new IllegalArgumentException(
                    "Не удалось сохранить техпроцесс. "
                            + "Проверьте уникальность кода и состав маршрута.",
                    exception
            );
        }

        apply(form, process);

        return save(process);
    }

    /**
     * Удаляет техпроцесс, пока он нигде не задействован.
     *
     * Маршрут перестаёт быть справочным, как только назначен заказу,
     * заявке на ремонт или строке плана: все три связи держат на него
     * внешний ключ без каскада. Удаление либо оборвало бы у этих
     * документов план работ, либо упёрлось бы в ограничение базы,
     * поэтому занятый маршрут отклоняют до попытки удаления и называют
     * место, где он стоит.
     *
     * Изделия классификатора, к которым применён маршрут, остаются на
     * месте: их привязки удаляют вместе с маршрутом, изделие и его
     * состав не меняются.
     */
    @Transactional
    public void delete(Long id) {
        TechProcess process = getFull(id);

        String usage = describeUsage(id);

        if (usage != null) {
            throw new IllegalStateException(
                    "Техпроцесс нельзя удалить: " + usage
                            + ". Сначала уберите его оттуда."
            );
        }

        try {
            techProcessRepository.delete(process);
            techProcessRepository.flush();
        } catch (DataIntegrityViolationException exception) {
            throw new IllegalStateException(
                    "Невозможно удалить техпроцесс",
                    exception
            );
        }
    }

    /**
     * Где маршрут задействован как часть документа.
     *
     * Проверяют и неактивные заказы, и строки снятого с работы плана:
     * ссылка на маршрут в них сохраняется, и удаление всё равно
     * осталось бы невозможным. Называют первое найденное участие —
     * иначе технолог получил бы список мест, которые ему разом и не
     * разобрать.
     *
     * @return подпись участия либо {@code null}, если ссылок нет
     */
    @Transactional(readOnly = true)
    public String describeUsage(Long id) {
        if (id == null) {
            return null;
        }

        if (productionOrderRepository.existsByTechProcess_Id(id)) {
            return "назначен заказу производства (ЗП или ЗНП)";
        }

        if (repairOrderRepository.existsByTechProcess_Id(id)) {
            return "назначен заявке на ремонт";
        }

        if (scheduleRowRepository.existsByTechProcess_Id(id)) {
            return "стоит в плане производства строками операций";
        }

        return null;
    }

    /**
     * Визуальная правка схемы: меняются только координаты блоков,
     * маршруты и цвета стрелок. Состав операций, нормы и связи не
     * трогаются, поэтому такую правку можно применять и к маршруту,
     * занятому заказами: она ничего не меняет в том, что по нему
     * выпускали.
     */
    @Transactional
    public void updateLayout(Long id, String layoutJson) {
        TechProcess process = techProcessRepository
                .findById(id)
                .orElseThrow(() -> new EntityNotFoundException(
                        "Техпроцесс с идентификатором "
                                + id
                                + " не найден"
                ));

        process.setLayoutJson(layoutJson);
        techProcessRepository.save(process);
    }

    /**
     * Занятость маршрута документами, из-за которой его состав уже
     * нельзя менять: по нему выпускали или выпускают продукцию.
     *
     * В отличие от {@link #describeUsage(Long)} отменённые заказы и
     * заявки не считаются: они маршрут не используют. Завершённые
     * (выполненные) — считаются наравне с текущими: их история
     * ссылается на состав маршрута, и переписывать его задним числом
     * нельзя.
     *
     * @return подпись занятости либо {@code null}, если маршрут
     *         свободен и его состав можно править
     */
    @Transactional(readOnly = true)
    public String describeLiveUsage(Long id) {
        if (id == null) {
            return null;
        }

        if (productionOrderRepository.countLiveUsageByTechProcess(id) > 0) {
            return "назначен действующим или выполненным заказам "
                    + "производства (ЗП или ЗНП)";
        }

        if (repairOrderRepository.countLiveUsageByTechProcess(id) > 0) {
            return "назначен действующим или выполненным заявкам "
                    + "на ремонт";
        }

        if (scheduleRowRepository.countByTechProcessId(id) > 0) {
            return "стоит в плане производства строками операций";
        }

        return null;
    }

    /**
     * Применяет существующий техпроцесс к другому изделию:
     * маршрут (операции, нормы, зависимости, рабочие места) не
     * дублируется, к техпроцессу просто добавляется ещё одно изделие.
     */
    @Transactional
    public TechProcess applyToClassifier(
            Long processId,
            Long targetClassifierId,
            boolean asBasic
    ) {
        return applyToClassifier(
                processId,
                targetClassifierId,
                asBasic,
                false
        );
    }

    /**
     * Применяет маршрут к изделию с назначением роли.
     *
     * Базовый и «на систему» — разные роли одного изделия, и в одной
     * связке они не соседствуют: маршрут либо основной, либо
     * системный. Поэтому при назначении любой из ролей прежние
     * отметки изделия снимаются обе, а новая ставится на новую связку.
     */
    @Transactional
    public TechProcess applyToClassifier(
            Long processId,
            Long targetClassifierId,
            boolean asBasic,
            boolean asSystemPurpose
    ) {
        TechProcess process = techProcessRepository
                .findWithAppliedClassifiers(processId)
                .orElseThrow(() -> new EntityNotFoundException(
                        "Техпроцесс с идентификатором "
                                + processId
                                + " не найден"
                ));

        ProductClassifier target = classifierRepository
                .findById(targetClassifierId)
                .orElseThrow(() -> new EntityNotFoundException(
                        "Изделие классификатора не найдено"
                ));

        boolean alreadyApplied = process.getClassifierLinks()
                .stream()
                .anyMatch(
                        link -> link.getClassifier().getId()
                                .equals(target.getId())
                );

        if (alreadyApplied) {
            throw new IllegalArgumentException(
                    "Техпроцесс уже применён к выбранному изделию"
            );
        }

        /*
         * Роль маршрута у изделия единственная, поэтому прежние
         * отметки снимают до добавления новой. Иначе изделие
         * получило бы два «основных» маршрута, и порядок в списке
         * выбора стал бы зависеть от порядка строк в базе.
         */
        if (asBasic || asSystemPurpose) {
            linkRepository.clearRolesForClassifier(target.getId());
        }

        process.getClassifierLinks().add(
                new TechProcessClassifier(
                        process,
                        target,
                        asBasic,
                        asSystemPurpose
                )
        );

        try {
            return techProcessRepository.saveAndFlush(process);
        } catch (DataIntegrityViolationException exception) {
            throw new IllegalArgumentException(
                    "Не удалось применить техпроцесс к изделию",
                    exception
            );
        }
    }

    /**
     * Делает техпроцесс базовым для изделия.
     *
     * Отметку переносят: у изделия остаётся один основной маршрут.
     * Сам маршрут при этом не меняют — изделие просто начинает
     * выпускаться по выбранному маршруту по умолчанию.
     */
    @Transactional
    public TechProcess makeBasicForClassifier(
            Long processId,
            Long classifierId
    ) {
        TechProcessClassifier link = linkRepository
                .findByTechProcess_IdAndClassifier_Id(
                        processId,
                        classifierId
                )
                .orElseThrow(() -> new IllegalArgumentException(
                        "Техпроцесс не применён к выбранному изделию"
                ));

        if (link.isBasic()) {
            return link.getTechProcess();
        }

        /*
         * Роли не соседствуют в одной связке: маршрут, ставший
         * базовым, перестаёт быть «на систему», а прежние отметки
         * изделия снимаются обе.
         */
        linkRepository.clearRolesForClassifier(classifierId);

        link.setBasic(true);
        link.setSystemPurpose(false);
        linkRepository.saveAndFlush(link);

        return link.getTechProcess();
    }

    /**
     * Назначает техпроцесс маршрутом изделия «на систему».
     *
     * Это второй маршрут изделия: по нему изделие выпускают, когда
     * собирают внутрь системы (настройка датчика в составе системы
     * отличается от настройки одиночного датчика). Роль единственная
     * и не соседствует с базовой — прежние отметки изделия снимаются
     * обе, а с выбранной связки снимается базовость.
     */
    @Transactional
    public TechProcess makeSystemPurposeForClassifier(
            Long processId,
            Long classifierId
    ) {
        TechProcessClassifier link = linkRepository
                .findByTechProcess_IdAndClassifier_Id(
                        processId,
                        classifierId
                )
                .orElseThrow(() -> new IllegalArgumentException(
                        "Техпроцесс не применён к выбранному изделию"
                ));

        if (link.isSystemPurpose()) {
            return link.getTechProcess();
        }

        linkRepository.clearRolesForClassifier(classifierId);

        link.setSystemPurpose(true);
        link.setBasic(false);
        linkRepository.saveAndFlush(link);

        return link.getTechProcess();
    }

    /**
     * Техпроцессы изделия для выбора маршрута: базовый первым,
     * остальные — по коду.
     */
    @Transactional(readOnly = true)
    public List<ClassifierRouteOptionView> findRoutesForClassifier(
            Long classifierId
    ) {
        if (classifierId == null) {
            return List.of();
        }

        return techProcessRepository
                .findRoutesForClassifier(classifierId);
    }

    /**
     * Возвращает изделия, к которым применён техпроцесс
     * (для отображения в списке и на странице применения).
     */
    @Transactional(readOnly = true)
    public List<AppliedClassifierView> findAppliedOptions(Long id) {
        boolean exists = techProcessRepository
                .findWithAppliedClassifiers(id)
                .isPresent();

        if (!exists) {
            throw new EntityNotFoundException(
                    "Техпроцесс с идентификатором " + id + " не найден"
            );
        }

        return linkRepository.findAppliedClassifiers(id);
    }

    /**
     * Удаляет изделие из списка техпроцессов, к которым применён
     * маршрут: операции, нормы и зависимости не затрагиваются —
     * убирается только строка связки.
     *
     * Техпроцесс обязан иметь основное изделие (колонка NOT NULL и
     * инвариант «основное изделие всегда входит в связи», см. apply),
     * поэтому удаление основного маршрута передаёт основное изделие
     * одному из оставшихся. Если же изделие в списке последнее —
     * удаление запрещают: без изделий маршрут существовать не может,
     * для этого служит удаление самого техпроцесса.
     */
    @Transactional
    public void removeClassifierFromProcess(
            Long processId,
            Long classifierId
    ) {
        TechProcess process = techProcessRepository
                .findWithAppliedClassifiers(processId)
                .orElseThrow(() -> new EntityNotFoundException(
                        "Техпроцесс с идентификатором "
                                + processId
                                + " не найден"
                ));

        TechProcessClassifier link = process.getClassifierLinks()
                .stream()
                .filter(candidate -> candidate.getClassifier().getId()
                        .equals(classifierId))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException(
                        "Техпроцесс не применён к выбранному изделию"
                ));

        if (process.getClassifierLinks().size() == 1) {
            throw new IllegalStateException(
                    "Нельзя удалить единственное изделие техпроцесса: "
                            + "удалите техпроцесс целиком"
            );
        }

        process.getClassifierLinks().remove(link);

        /*
         * Удалённое изделие было основным — его место занимает
         * следующее по коду. Иначе product_classifier_id остался бы
         * указывать на удалённую связку, и техпроцесс пропал бы из
         * списков и поиска, которые строятся по основному изделию.
         */
        if (process.getProductClassifier().getId().equals(classifierId)) {
            ProductClassifier next = process.getClassifierLinks()
                    .stream()
                    .map(TechProcessClassifier::getClassifier)
                    .min(Comparator.comparing(ProductClassifier::getCode))
                    .orElseThrow(() -> new IllegalStateException(
                            "Не удалось выбрать основное изделие"
                    ));

            process.setProductClassifier(next);
        }

        try {
            techProcessRepository.saveAndFlush(process);
        } catch (DataIntegrityViolationException exception) {
            throw new IllegalStateException(
                    "Не удалось удалить изделие из техпроцесса",
                    exception
            );
        }
    }

    /**
     * Строит модель для визуализации маршрута:
     * узлы по уровням топологического порядка и рёбра зависимостей.
     */
    @Transactional(readOnly = true)
    public TechProcessGraphView buildGraph(Long id) {
        TechProcess process = getFull(id);

        /*
         * LinkedHashSet убирает возможные повторы одной и той же
         * операции: они возникают, когда запрос подгружает сразу
         * несколько коллекций. В графе операция показывается один раз.
         */
        List<TechProcessOperation> nodes = new ArrayList<>(
                new LinkedHashSet<>(process.getOperations())
        );

        List<List<Integer>> adjacency =
                buildAdjacency(nodes, new int[nodes.size()]);

        int[] level = levels(nodes, adjacency);

        /*
         * Порядок узлов внутри колонки подбирается так, чтобы
         * стрелки между операциями минимально пересекались.
         */
        Integer[] order = orderWithinLevels(nodes.size(), level, adjacency);

        TechProcessGraphView view = new TechProcessGraphView();
        view.setProcessId(process.getId());
        view.setCode(process.getCode());
        view.setNote(process.getNote());
        view.setProductDisplayName(
                process.getProductClassifier().getDisplayName()
        );

        BigDecimal totalLabor = BigDecimal.ZERO;
        BigDecimal totalMachine = BigDecimal.ZERO;

        /*
         * Длительность каждой операции в часах — нужна для расчёта
         * критического пути маршрута.
         */
        BigDecimal[] durations = new BigDecimal[nodes.size()];

        for (int rank = 0; rank < order.length; rank++) {
            int i = order[rank];

            TechProcessOperation node = nodes.get(i);
            Operation base = node.getOperation();

            TechProcessGraphView.Node viewNode =
                    new TechProcessGraphView.Node();

            viewNode.setId((long) i);
            viewNode.setLevel(level[i]);
            viewNode.setPosition(node.getPosition());
            viewNode.setName(base.getOperationName().getName());
            viewNode.setTypeName(base.getOperationType().getName());
            viewNode.setServiceName(base.getService().getName());
            viewNode.setOrganizationUnitName(
                    base.getOrganizationUnit() == null
                            ? null
                            : base.getOrganizationUnit().getName()
            );
            viewNode.setExecutorRoleName(
                    base.getExecutorRole().getDisplayName()
            );
            viewNode.setLaborHours(node.getLaborHours());
            viewNode.setMachineHours(node.getMachineHours());
            viewNode.setDailyLimit(node.getDailyLimit());
            viewNode.setNote(node.getNote());
            viewNode.setTypeCode(base.getOperationType().getCode());
            viewNode.setShape(nodeShape(
                    base.getOperationType().getCode()
            ));

            /*
             * Длительность операции: операция считается завершённой,
             * когда окончены и ручная работа, и машинное время,
             * поэтому берётся максимум из двух норм.
             */
            BigDecimal duration = node.getLaborHours().max(
                    node.getMachineHours()
            );

            viewNode.setDurationHours(duration);
            viewNode.setDurationDays(toWorkdays(duration));

            durations[i] = duration;

            for (WorkPlace workPlace : node.getWorkPlaces()) {
                viewNode.getWorkPlaces().add(
                        workPlace.getCode() + " · " + workPlace.getName()
                );
            }

            for (TechProcessOperation predecessor
                    : node.getPredecessors()) {
                viewNode.getDependsOn().add(
                        predecessor.getOperation()
                                .getOperationName()
                                .getName()
                );
            }

            /*
             * Контролируемые параметры в карточке узла: технолог
             * обязан видеть их не входя в маршрут — иначе, наводя
             * курсор на операцию графа, он не узнает, что там есть
             * что контролировать.
             */
            for (TechProcessOperationControlParam param
                    : node.getControlParams()) {
                TechProcessGraphView.Node.ControlParamInfo info =
                        new TechProcessGraphView.Node.ControlParamInfo();

                info.setParamName(
                        param.getControlParam().getName()
                );
                info.setParamValue(controlParamValueLabel(param));
                info.setMandatory(param.isMandatory());

                viewNode.getControlParams().add(info);
            }

            view.getNodes().add(viewNode);
            view.addNode(level[i], viewNode);

            totalLabor = totalLabor.add(node.getLaborHours());
            totalMachine = totalMachine.add(node.getMachineHours());
        }

        List<String> pairs = new ArrayList<>();

        for (int i = 0; i < adjacency.size(); i++) {
            for (int next : adjacency.get(i)) {
                view.getEdges().add(
                        new TechProcessGraphView.Edge((long) i, (long) next)
                );

                pairs.add(i + "-" + next);
            }
        }

        view.setEdgePairs(String.join(",", pairs));

        view.setTotalLaborHours(totalLabor);
        view.setTotalMachineHours(totalMachine);

        /*
         * Критический путь — самая длинная по длительности цепочка
         * операций. Уровень узла построен как длина самой длинной
         * цепочки предшественников, поэтому обход по возрастанию
         * уровня даёт корректный топологический порядок.
         */
        BigDecimal criticalPathHours = criticalPath(
                nodes.size(),
                level,
                durations,
                adjacency
        );

        view.setCriticalPathHours(criticalPathHours);
        view.setCriticalPathDays(toWorkdays(criticalPathHours));
        view.setWorkdayHours(WORKDAY_HOURS);

        return view;
    }

    /*
     * Порядок узлов внутри колонок графа.
     *
     * Узлы одного уровня расставляются по среднему (барицентр)
     * положению их соседей в соседних колонках: чем ближе связанные
     * операции друг к другу, тем меньше стрелок перекашивается и
     * пересекается. Проход делается несколько раз в обе стороны,
     * чтобы порядок уточнился по всему маршруту.
     */
    private static Integer[] orderWithinLevels(
            int size,
            int[] level,
            List<List<Integer>> adjacency
    ) {
        int[] rank = new int[size];

        /* Обратный список смежности: узел -> его предшественники. */
        List<List<Integer>> predecessors = new ArrayList<>();

        for (int i = 0; i < size; i++) {
            predecessors.add(new ArrayList<>());
        }

        for (int i = 0; i < size; i++) {
            for (int next : adjacency.get(i)) {
                predecessors.get(next).add(i);
            }
        }

        Integer[] order = new Integer[size];

        for (int i = 0; i < size; i++) {
            order[i] = i;
        }

        java.util.Arrays.sort(
                order,
                (left, right) -> Integer.compare(level[left], level[right])
        );

        /* Стартовый ранг: узлы идут друг за другом по колонкам. */
        int currentLevel = -1;
        int position = 0;

        for (int index : order) {
            if (level[index] != currentLevel) {
                currentLevel = level[index];
                position = 0;
            }

            rank[index] = position++;
        }

        for (int pass = 0; pass < 4; pass++) {
            boolean forward = pass % 2 == 0;

            List<Integer> sweep = new ArrayList<>();

            for (int index : order) {
                sweep.add(index);
            }

            if (!forward) {
                java.util.Collections.reverse(sweep);
            }

            for (int index : sweep) {
                List<Integer> neighbours = forward
                        ? predecessors.get(index)
                        : adjacency.get(index);

                if (neighbours.isEmpty()) {
                    continue;
                }

                double barycenter = 0;

                for (int neighbour : neighbours) {
                    barycenter += rank[neighbour];
                }

                rank[index] = (int) Math.round(
                        barycenter / neighbours.size()
                );
            }

            /*
             * Ранги внутри колонки не должны перескакивать друг
             * друга: упорядочиваем узлы по полученному барицентру и
             * нумеруем заново без разрывов.
             */
            final int[] rankSnapshot = rank.clone();

            java.util.Arrays.sort(
                    order,
                    (left, right) -> {
                        int byLevel = Integer.compare(
                                level[left],
                                level[right]
                        );

                        if (byLevel != 0) {
                            return byLevel;
                        }

                        int byBarycenter = Integer.compare(
                                rankSnapshot[left],
                                rankSnapshot[right]
                        );

                        return byBarycenter != 0
                                ? byBarycenter
                                : Integer.compare(left, right);
                    }
            );

            currentLevel = -1;
            position = 0;

            for (int index : order) {
                if (level[index] != currentLevel) {
                    currentLevel = level[index];
                    position = 0;
                }

                rank[index] = position++;
            }
        }

        return order;
    }

    /*
     * Форма узла графа по коду типа операции:
     * производство — прямоугольник, передача — параллелограмм,
     * возврат — шестиугольник, распределение работ — ромб,
     * получение комплектации — овал,
     * комплектовочная — пятиугольник,
     * контрольная — восьмиугольник,
     * приёмка на склад — капсула.
     */
    private static String nodeShape(String typeCode) {
        if (typeCode == null) {
            return "rect";
        }

        return switch (typeCode) {
            case "TRANSFER" -> "parallelogram";
            case "KIT_RECEIPT" -> "oval";
            case "KITTING", "KITTING_CELL", "KITTING_SUBASSEMBLY", "KITTING_ZNP", "KITTING_DEFECT_CELLS", "KITTING_DEFECT_UNITS", "KITTING_DEVICE" -> "pentagon";
            case "CONTROL" -> "octagon";
            case "RECEIVING" -> "stadium";
            case "DEVICE_RECEIPT" -> "hexagon";
            default -> "rect";
        };
    }

    /*
     * Подпись значения контролируемого параметра для карточки узла.
     *
     * У параметра три способа задать значение (см.
     * TechProcessOperationControlParam): вариант справочника, свободный
     * ввод или входящая ячейка — поэтому подпись собирается по тому же
     * приоритету, что и контрол в конструкторе маршрута. Пустое значение
     * оставляем пустым: технолог зафиксировал сам факт контроля, и
     * выдумывать за него значение граф не вправе.
     */
    private static String controlParamValueLabel(
            TechProcessOperationControlParam param
    ) {
        /*
         * Параметр «Файлы» (V124): значением служит требование
         * технолога — адрес папки и число файлов, которые должны в
         * ней оказаться.
         */
        if (param.getControlParam().isFileMode()) {
            if (param.getFileFolderPath() == null
                    || param.getFileFolderPath().isBlank()) {
                return null;
            }

            return param.getFileFolderPath()
                    + " — файлов: "
                    + (param.getFileCount() == null
                            ? "не задано"
                            : param.getFileCount());
        }

        if (param.getControlParamValue() != null) {
            return param.getControlParamValue().getValue();
        }

        if (param.getTextValue() != null
                && !param.getTextValue().isBlank()) {
            return param.getTextValue();
        }

        if (param.getCellClassifier() != null) {
            return param.getCellClassifier().getDisplayName();
        }

        return null;
    }

    /*
     * Перевод часов в рабочие дни с округлением вверх до десятых:
     * неполный день тоже занимает рабочий день.
     */
    private static BigDecimal toWorkdays(BigDecimal hours) {
        if (hours == null) {
            return BigDecimal.ZERO;
        }

        return hours.divide(
                BigDecimal.valueOf(WORKDAY_HOURS),
                4,
                RoundingMode.HALF_UP
        ).setScale(1, RoundingMode.CEILING);
    }

    /*
     * Часы для отображения: без лишних знаков
     * (2.50 → 2.5, 8.00 → 8).
     */
    private static BigDecimal plain(BigDecimal value) {
        if (value == null) {
            return BigDecimal.ZERO;
        }

        BigDecimal stripped = value.stripTrailingZeros();

        return stripped.scale() < 0
                ? stripped.setScale(0)
                : stripped;
    }

    /*
     * Длительность критического пути в часах: для каждого узла
     * earliestFinish = длительность + максимум earliestFinish
     * предшественников.
     */
    private static BigDecimal criticalPath(
            int size,
            int[] level,
            BigDecimal[] durations,
            List<List<Integer>> adjacency
    ) {
        if (size == 0) {
            return BigDecimal.ZERO;
        }

        Integer[] order = new Integer[size];

        for (int i = 0; i < size; i++) {
            order[i] = i;
        }

        java.util.Arrays.sort(
                order,
                (left, right) -> Integer.compare(
                        level[left],
                        level[right]
                )
        );

        BigDecimal[] earliestFinish = new BigDecimal[size];

        for (int index : order) {
            BigDecimal finish = durations[index] == null
                    ? BigDecimal.ZERO
                    : durations[index];

            for (int next : adjacency.get(index)) {
                earliestFinish[next] = earliestFinish[next] == null
                        ? finish
                        : earliestFinish[next].max(finish);
            }
        }

        BigDecimal critical = BigDecimal.ZERO;

        for (int i = 0; i < size; i++) {
            BigDecimal start = earliestFinish[i] == null
                    ? BigDecimal.ZERO
                    : earliestFinish[i];

            BigDecimal finish = start.add(
                    durations[i] == null
                            ? BigDecimal.ZERO
                            : durations[i]
            );

            if (finish.compareTo(critical) > 0) {
                critical = finish;
            }
        }

        return critical;
    }

    private TechProcess getFull(Long id) {
        if (id == null) {
            throw new IllegalArgumentException(
                    "Не указан идентификатор техпроцесса"
            );
        }

        return techProcessRepository
                .findFullById(id)
                .orElseThrow(() -> new EntityNotFoundException(
                        "Техпроцесс с идентификатором "
                                + id
                                + " не найден"
                ));
    }

    private void apply(
            TechProcessForm form,
            TechProcess process
    ) {
        ProductClassifier classifier = classifierRepository
                .findById(form.getProductClassifierId())
                .orElseThrow(() -> new EntityNotFoundException(
                        "Изделие классификатора не найдено"
                ));

        process.setCode(normalizeCode(form));
        process.setProductClassifier(classifier);
        process.setNote(trim(form.getNote()));
        process.setActive(true);

        /*
         * Схему редактора сохраняем, только когда она пришла:
         * старая форма конструктора маршрута поле не передаёт и
         * не должна затирать уже нарисованную схему.
         */
        if (form.getLayoutJson() != null) {
            process.setLayoutJson(form.getLayoutJson());
        }

        /*
         * Основное изделие всегда считается применённым.
         * Сравнение по идентификатору, так как в коллекции может
         * лежать ленивая прокладка того же изделия.
         */
        boolean mainApplied = process.getClassifierLinks()
                .stream()
                .anyMatch(link -> link.getClassifier().getId()
                        .equals(classifier.getId()));

        if (!mainApplied) {
            /*
             * Новый маршрут становится базовым для изделия только
             * когда базового у изделия ещё нет: если изделие уже
             * выпускают по другому маршруту, автоматически «перетягивать»
             * базовость на себя нельзя — выпуск в заказах сменился бы
             * молча. Базовым новый маршрут делает технолог отдельной
             * кнопкой в списке.
             */
            boolean hasBasic = linkRepository
                    .findBasicForClassifier(classifier.getId())
                    .isPresent();

            process.getClassifierLinks().add(
                    new TechProcessClassifier(process, classifier, !hasBasic)
            );
        }

        List<TechProcessForm.TechProcessOperationForm> rows =
                selectedRows(form);

        if (rows.isEmpty()) {
            throw new IllegalArgumentException(
                    "Добавьте в техпроцесс хотя бы одну операцию"
            );
        }

        Set<Long> operationIds = new HashSet<>();

        for (TechProcessForm.TechProcessOperationForm row : rows) {
            if (!operationIds.add(row.getOperationId())) {
                throw new IllegalArgumentException(
                        "Операция повторяется в маршруте"
                );
            }
        }

        Map<Long, Operation> operations = new HashMap<>();

        operationRepository
                .findAllById(operationIds)
                .forEach(operation ->
                        operations.put(operation.getId(), operation));

        if (operations.size() != operationIds.size()) {
            throw new EntityNotFoundException(
                    "Одна из операций не найдена в справочнике"
            );
        }

        Map<Long, TechProcessOperation> nodeByOperationId =
                new LinkedHashMap<>();

        /*
         * Все рабочие места маршрута загружаются одним запросом,
         * затем распределяются по строкам-операциям.
         */
        Map<Long, WorkPlace> workPlaces = loadWorkPlaces(rows);

        /*
         * Справочник контролируемых параметров — виды и их варианты.
         * Загружается один раз на весь маршрут.
         */
        List<ControlParam> controlParams =
                controlParamRepository.findAllDetailed();

        Map<Long, ControlParam> paramsById = new HashMap<>();
        for (ControlParam cp : controlParams) {
            paramsById.put(cp.getId(), cp);
        }

        /*
         * Ячейки, входящие в изделие: источник значений для параметра
         * «…ячейки…». Загружаются один раз на маршрут и только когда
         * такой параметр в форме действительно есть — иначе форма
         * маршрута без параметров платила бы лишним запросом.
         */
        Map<Long, ProductClassifier> cellOptions = new HashMap<>();

        if (needsCellOptions(controlParams, rows)) {
            for (ProductClassifier cell : classifierRepository
                    .findCellOptionsByOwner(classifier.getId())) {
                cellOptions.put(cell.getId(), cell);
            }
        }

        int position = 0;

        for (TechProcessForm.TechProcessOperationForm row : rows) {
            TechProcessOperation node = new TechProcessOperation();
            node.setOperation(operations.get(row.getOperationId()));
            node.setPosition(position++);
            node.setLaborHours(row.getLaborHours());
            node.setMachineHours(row.getMachineHours());
            node.setDailyLimit(row.getDailyLimit());
            node.setNote(trim(row.getNote()));
            node.setKittingGroupSlot(normalizeKittingSlot(row, node));

            applyWorkPlaces(
                    node,
                    row,
                    workPlaces,
                    operations.get(row.getOperationId())
            );

            applyControlParams(
                    node,
                    row,
                    paramsById,
                    cellOptions
            );

            process.addOperation(node);
            nodeByOperationId.put(row.getOperationId(), node);
        }

        applyDependencies(rows, nodeByOperationId);

        List<TechProcessOperation> nodes =
                new ArrayList<>(nodeByOperationId.values());

        validateAcyclic(nodes);

        /*
         * Маршрут из нескольких операций без единой стрелки — не
         * маршрут, а список: порядок выполнения из него не следует.
         * Отдельное сообщение нужно потому, что общая проверка
         * связности назвала бы оторванными все операции, кроме
         * первой, и технолог искал бы причину не там.
         */
        if (nodes.size() > 1 && nodes.stream().noneMatch(
                node -> !node.getPredecessors().isEmpty())) {
            throw new IllegalArgumentException(
                    "В техпроцессе не заданы зависимости между "
                            + "операциями: укажите, какая операция "
                            + "выполняется после какой."
            );
        }

        List<String> detached = detachedOperationNames(nodes);

        if (!detached.isEmpty()) {
            throw new IllegalArgumentException(
                    detachedMessage(null, detached)
            );
        }

        /*
         * Жёсткие проверки структуры маршрута.
         *
         * 1. Каждая комплектовочная операция должна иметь парную
         *    операцию «Получение комплектации». Количество должно
         *    совпадать.
         *
         * 2. Маршрут должен заканчиваться операцией «Приёмка на склад».
         *
         * 3. Для маршрутов, привязанных к датчику, который входит в
         *    состав системы, обязательна операция «Получение прибора
         *    для системы».
         */
        applyKittingGroups(form, process, nodes);

        validateKittingReceiptPairs(nodes);
        validateReceivingAtEnd(nodes);
        validateDeviceReceiptForSystem(nodes, classifier);
    }

    /**
     * Слот группы комплектования строки формы.
     *
     * Слот ставится операциям, которые занимают группу: всем
     * комплектовочным и «Комплектованию прибора для системы» —
     * последнему слот отдают под группу «Система». Прочим видам
     * операций (включая «Получение комплектации» и «Получение
     * прибора для системы») группы не нужны, и в маршрут слот не
     * записывается.
     */
    private Integer normalizeKittingSlot(
            TechProcessForm.TechProcessOperationForm row,
            TechProcessOperation node
    ) {
        Operation operation = node.getOperation();

        String typeCode = operation.getOperationType().getCode();

        if (!occupiesGroupSlot(typeCode)) {
            return null;
        }

        Integer slot = row.getKittingGroupSlot();

        if (slot == null) {
            throw new IllegalArgumentException(
                    "Выберите группу комплектования для операции «"
                            + operation.getOperationName().getName()
                            + "»."
            );
        }

        if (slot < 1 || slot > KITTING_GROUP_SLOTS) {
            throw new IllegalArgumentException(
                    "Номер группы комплектования — от 1 до "
                            + KITTING_GROUP_SLOTS
                            + " (операция «"
                            + operation.getOperationName().getName()
                            + "\")."
            );
        }

        return slot;
    }

    /**
     * Сохраняет группы комплектования маршрута.
     *
     * Группы нужны только комплектовочным операциям: группа
     * существует для слота, занятого такой операцией. Слоты без
     * комплектовочной операции не сохраняются.
     */
    private void applyKittingGroups(
            TechProcessForm form,
            TechProcess process,
            List<TechProcessOperation> nodes
    ) {
        Map<Integer, TechProcessForm.KittingGroupForm> submitted =
                new HashMap<>();

        if (form.getKittingGroups() != null) {
            for (TechProcessForm.KittingGroupForm row
                    : form.getKittingGroups()) {

                if (row == null || row.getSlot() == null) {
                    continue;
                }

                submitted.put(row.getSlot(), row);
            }
        }

        Set<Integer> used = new HashSet<>();

        for (TechProcessOperation node : nodes) {
            if (node.getKittingGroupSlot() != null) {
                used.add(node.getKittingGroupSlot());
            }
        }

        Map<Integer, TechProcessKittingGroup> saved = new HashMap<>();

        for (TechProcessKittingGroup group : process.getKittingGroups()) {
            saved.put(group.getSlot(), group);
        }

        List<TechProcessKittingGroup> result = new ArrayList<>();

        for (int slot = 1; slot <= KITTING_GROUP_SLOTS; slot++) {
            if (!used.contains(slot)) {
                continue;
            }

            TechProcessForm.KittingGroupForm row = submitted.get(slot);

            String name = row == null ? null : trim(row.getName());
            String itemName = row == null ? null : trim(row.getItemName());

            TechProcessKittingGroup group = saved.get(slot);

            if (group == null) {
                group = new TechProcessKittingGroup();
                group.setSlot(slot);
            }

            group.setName(notBlank(name) ? name : null);
            group.setItemName(notBlank(itemName) ? itemName : null);

            result.add(group);
        }

        process.clearKittingGroups();

        for (TechProcessKittingGroup group : result) {
            process.addKittingGroup(group);
        }

        Integer main = form.getMainSensorGroupSlot();

        /*
         * Без комплектовочных операций и групп нет: отметка
         * «основной датчик», оставшаяся от прошлой формы, не
         * ошибки ради сбрасывается.
         */
        if (used.isEmpty()) {
            main = null;
        } else if (main != null
                && (main < 1 || main > KITTING_GROUP_SLOTS
                    || !used.contains(main))) {
            throw new IllegalArgumentException(
                    "Основной датчик: выберите группу из занятых "
                            + "операциями (1.."
                            + KITTING_GROUP_SLOTS
                            + ")."
            );
        }

        process.setMainSensorGroupSlot(main);

        Integer system = form.getMainSystemGroupSlot();

        /*
         * Отметка «Система» подчиняется тому же правилу: без
         * занятых групп она сбрасывается, а выбранная вне занятых
         * слотов отклоняется с тем же текстом.
         */
        if (used.isEmpty()) {
            system = null;
        } else if (system != null
                && (system < 1 || system > KITTING_GROUP_SLOTS
                    || !used.contains(system))) {
            throw new IllegalArgumentException(
                    "Система: выберите группу из занятых операциями "
                            + "(1.."
                            + KITTING_GROUP_SLOTS
                            + ")."
            );
        }

        process.setMainSystemGroupSlot(system);
    }

    /**
     * Проверка: каждая комплектовочная операция имеет парную операцию
     * «Получение комплектации».
     */
    private void validateKittingReceiptPairs(
            List<TechProcessOperation> nodes
    ) {
        long kittingCount = nodes.stream()
                .filter(node -> isKittingOperation(node))
                .count();

        long receiptCount = nodes.stream()
                .filter(node -> isReceiptOperation(node))
                .count();

        if (kittingCount != receiptCount) {
            throw new IllegalArgumentException(
                    "Количество комплектовочных операций ("
                            + kittingCount
                            + ") не совпадает с количеством операций "
                            + "получения комплектации ("
                            + receiptCount
                            + "). Каждая комплектовочная операция "
                            + "должна иметь парную операцию получения."
            );
        }
    }

    /*
     * Проверка: маршрут заканчивается операцией «Приёмка на склад».
     */
    private void validateReceivingAtEnd(
            List<TechProcessOperation> nodes
    ) {
        if (nodes.isEmpty()) {
            return;
        }

        /*
         * Проверяем, что в маршруте есть хотя бы одна операция приёмки.
         */
        boolean hasReceiving = nodes.stream()
                .anyMatch(this::isReceivingOperation);

        if (!hasReceiving) {
            throw new IllegalArgumentException(
                    "Маршрут должен заканчиваться операцией "
                            + "«Приёмка на склад». Маршрут без приёмки "
                            + "считается незавершённым."
            );
        }
    }

    /*
     * Проверка: для маршрутов, привязанных к датчику, который входит
     * в состав системы, обязательна операция «Получение прибора для
     * системы».
     */
    private void validateDeviceReceiptForSystem(
            List<TechProcessOperation> nodes,
            ProductClassifier classifier
    ) {
        if (nodes.isEmpty() || classifier == null) {
            return;
        }

        /*
         * Проверяем, есть ли в составе изделия приборы (DEVICE).
         * Если есть — нужна операция получения прибора.
         */
        boolean hasDeviceComponents = classifier
                .getSystemComponents()
                .stream()
                .anyMatch(component -> component.getComponentClassifier() != null
                        && component.getComponentClassifier().getProductType()
                        == ProductType.DEVICE);

        if (!hasDeviceComponents) {
            return;
        }

        boolean hasDeviceReceipt = nodes.stream()
                .anyMatch(node -> isDeviceReceiptOperation(node));

        if (!hasDeviceReceipt) {
            throw new IllegalArgumentException(
                    "Для изделия, которое входит в состав системы, "
                            + "обязательна операция «Получение прибора "
                            + "для системы». Она вставляется на этапе "
                            + "настройки."
            );
        }
    }

    /*
     * Проверка: операция является комплектовочной.
     */
    private boolean isKittingOperation(TechProcessOperation node) {
        return isKittingType(node.getOperation()
                .getOperationType()
                .getCode());
    }

    /**
     * Вид операции — комплектовочный.
     *
     * Перечень берётся из OperationTypeCode.kittingCodes(), чтобы
     * проверка маршрута и склад комплектования не разъезжались.
     */
    private boolean isKittingType(String typeCode) {
        return typeCode != null
                && OperationTypeCode.kittingCodes().stream()
                .anyMatch(code -> code.name().equals(typeCode));
    }

    /**
     * Вид операции занимает слот группы комплектования.
     *
     * Включает «Комплектование прибора для системы»: его группу
     * отмечает технолог радиокнопкой «Система». От
     * {@link #isKittingType(String)} отличается именно этим —
     * проверка парности с «Получением комплектации» на прибор не
     * распространяется.
     */
    private boolean occupiesGroupSlot(String typeCode) {
        return typeCode != null
                && OperationTypeCode.groupSlotCodes().stream()
                .anyMatch(code -> code.name().equals(typeCode));
    }

    /** Строка заполнена, а не пуста или из одних пробелов. */
    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }

    /*
     * Проверка: операция является получением комплектации.
     */
    private boolean isReceiptOperation(TechProcessOperation node) {
        String typeCode = node.getOperation()
                .getOperationType()
                .getCode();

        return "KIT_RECEIPT".equals(typeCode);
    }

    /*
     * Проверка: операция является приёмкой на склад.
     */
    private boolean isReceivingOperation(TechProcessOperation node) {
        String typeCode = node.getOperation()
                .getOperationType()
                .getCode();

        return "RECEIVING".equals(typeCode);
    }

    /*
     * Проверка: операция является получением прибора для системы.
     */
    private boolean isDeviceReceiptOperation(TechProcessOperation node) {
        String typeCode = node.getOperation()
                .getOperationType()
                .getCode();

        return "DEVICE_RECEIPT".equals(typeCode);
    }

    /*
     * Собирает идентификаторы рабочих мест из всех строк и загружает
     * их одним запросом.
     */
    private Map<Long, WorkPlace> loadWorkPlaces(
            List<TechProcessForm.TechProcessOperationForm> rows
    ) {
        Set<Long> ids = new HashSet<>();

        for (TechProcessForm.TechProcessOperationForm row : rows) {
            if (row.getWorkPlaceIds() != null) {
                ids.addAll(row.getWorkPlaceIds());
            }
        }

        ids.remove(null);

        Map<Long, WorkPlace> loaded = new HashMap<>();

        if (!ids.isEmpty()) {
            workPlaceRepository
                    .findAllById(ids)
                    .forEach(place -> loaded.put(place.getId(), place));

            if (loaded.size() != ids.size()) {
                throw new EntityNotFoundException(
                        "Рабочее место не найдено в справочнике"
                );
            }
        }

        return loaded;
    }

    /*
     * Для каждой операции маршрута обязательна хотя бы одна
     * рабочая площадка: операция может быть распределена
     * между несколькими РМ.
     */
    private void applyWorkPlaces(
            TechProcessOperation node,
            TechProcessForm.TechProcessOperationForm row,
            Map<Long, WorkPlace> workPlaces,
            Operation operation
    ) {
        List<Long> selectedIds = row.getWorkPlaceIds();

        if (selectedIds == null || selectedIds.isEmpty()) {
            throw new IllegalArgumentException(
                    "Для операции «"
                            + operation.getOperationName().getName()
                            + "» выберите рабочее место"
            );
        }

        for (Long workPlaceId : selectedIds) {
            if (workPlaceId == null) {
                continue;
            }

            WorkPlace place = workPlaces.get(workPlaceId);

            if (place == null) {
                throw new EntityNotFoundException(
                        "Рабочее место не найдено в справочнике"
                );
            }

            node.getWorkPlaces().add(place);
        }

        if (node.getWorkPlaces().isEmpty()) {
            throw new IllegalArgumentException(
                    "Для операции «"
                            + operation.getOperationName().getName()
                            + "» выберите рабочее место"
            );
        }
    }

    /*
     * Нужен ли маршруту список входящих ячеек.
     *
     * Состав изделия читают только когда в форме есть параметр
     * «…ячейки…»: маршрут без таких параметров не должен платить
     * лишним запросом к классификатору.
     */
    private boolean needsCellOptions(
            List<ControlParam> controlParams,
            List<TechProcessForm.TechProcessOperationForm> rows
    ) {
        Set<Long> cellParamIds = new HashSet<>();

        for (ControlParam param : controlParams) {
            if (param.isCellMode()) {
                cellParamIds.add(param.getId());
            }
        }

        if (cellParamIds.isEmpty()) {
            return false;
        }

        for (TechProcessForm.TechProcessOperationForm row : rows) {
            List<TechProcessForm.ControlParamRow> paramRows =
                    row.getControlParams();

            if (paramRows == null) {
                continue;
            }

            for (TechProcessForm.ControlParamRow paramRow : paramRows) {
                if (paramRow != null
                        && cellParamIds.contains(
                                paramRow.getControlParamId())) {
                    return true;
                }
            }
        }

        return false;
    }

    /*
     * Контролируемые параметры операции.
     *
     * Строка параметра уходит в сохранение, когда выбран сам параметр:
     * маршруту важно, что параметр контролируется и обязателен ли он.
     * Значение зависит от того, как параметр его получает:
     *
     *   ячейка     — параметр, в названии которого есть слово
     *                «ячейка» (ControlParam#isCellMode): значение
     *                выбирают из состава изделия. Режим важнее типа,
     *                поэтому проверяется первым: параметр про ячейку
     *                выбирает ячейку даже если в справочнике его
     *                завели как «поле ввода». Значение необязательно —
     *                у изделия ячеек может и не быть;
     *   TEXT_INPUT — значение вписывают текстом, оно тоже
     *                необязательное: технолог фиксирует сам факт
     *                контроля;
     *   LIST       — второго поля нет: варианты справочника описывают
     *                сам параметр, а конкретное значение вносит
     *                исполнитель при выполнении операции.
     */
    private void applyControlParams(
            TechProcessOperation node,
            TechProcessForm.TechProcessOperationForm row,
            Map<Long, ControlParam> paramsById,
            Map<Long, ProductClassifier> cellOptions
    ) {
        List<TechProcessForm.ControlParamRow> rows =
                row.getControlParams();

        if (rows == null || rows.isEmpty()) {
            return;
        }

        String operationName =
                node.getOperation().getOperationName().getName();

        for (TechProcessForm.ControlParamRow paramRow : rows) {
            if (paramRow == null
                    || paramRow.getControlParamId() == null) {
                continue;
            }

            ControlParam param =
                    paramsById.get(paramRow.getControlParamId());

            if (param == null) {
                throw new EntityNotFoundException(
                        "Контролируемый параметр не найден в справочнике"
                );
            }

            TechProcessOperationControlParam controlParam =
                    new TechProcessOperationControlParam();

            controlParam.setControlParam(param);
            controlParam.setMandatory(paramRow.isMandatory());

            if (param.isCellMode()) {
                applyCellOption(controlParam, paramRow, cellOptions);
            } else if (param.isFileMode()) {
                applyFileOptions(controlParam, paramRow, operationName, param);
            } else if (param.getType() == ControlParamType.TEXT_INPUT) {
                String text = paramRow.getTextValue() == null
                        ? ""
                        : paramRow.getTextValue().trim();

                controlParam.setTextValue(text.isBlank() ? null : text);
            }

            node.addControlParam(controlParam);
        }

        /*
         * Повтор параметра в одной операции.
         *
         * Для TEXT/LIST повтором считается сам параметр, выбранный
         * дважды: у них нет различающего значения.
         *
         * Для ячеечного параметра повтором считается пара
         * «параметр + ячейка»: технолог вправе задать один параметр
         * «Ячейка №» несколько раз, указав разные ячейки (ЯДВ3, ЯПР39
         * и т. д.), и каждая строка — самостоятельное требование.
         * Одинаковая ячейка, указанная дважды, остаётся ошибкой.
         */
        Set<String> distinctKeys = new HashSet<>();

        for (TechProcessOperationControlParam controlParam
                : node.getControlParams()) {
            String key;

            if (controlParam.getControlParam().isCellMode()
                    && controlParam.getCellClassifier() != null) {
                key = controlParam.getControlParam().getId()
                        + ":" + controlParam.getCellClassifier().getId();
            } else {
                key = String.valueOf(
                        controlParam.getControlParam().getId());
            }

            if (!distinctKeys.add(key)) {
                throw new IllegalArgumentException(
                        "Операция «"
                                + operationName
                                + "» содержит повторяющийся "
                                + "контролируемый параметр"
                );
            }
        }
    }

    /*
     * Ячейка — значение «ячеечного» параметра.
     *
     * cellOptions содержит только ячейки, входящие в изделие
     * техпроцесса: отсутствие id в карте значит и «нет такой
     * ячейки», и «ячейка не входит в изделие». Разделять эти случаи
     * незачем — технологу важно только то, что выбрать её нельзя.
     */
    private void applyCellOption(
            TechProcessOperationControlParam controlParam,
            TechProcessForm.ControlParamRow paramRow,
            Map<Long, ProductClassifier> cellOptions
    ) {
        Long cellId = paramRow.getCellClassifierId();

        if (cellId == null) {
            return;
        }

        ProductClassifier cell = cellOptions.get(cellId);

        if (cell == null) {
            throw new IllegalArgumentException(
                    "Ячейка с идентификатором "
                            + cellId
                            + " не входит в изделие техпроцесса"
            );
        }

        controlParam.setCellClassifier(cell);
    }

    /*
     * Параметр «Файлы»: адрес папки и количество файлов (V124).
     *
     * Оба требования обязательны: без адреса приложение не знает,
     * куда положить файлы, а без числа не может проверить полноту
     * комплекта — «сколько положили, столько и хорошо» пропустило бы
     * и один файл вместо пяти.
     */
    private void applyFileOptions(
            TechProcessOperationControlParam controlParam,
            TechProcessForm.ControlParamRow paramRow,
            String operationName,
            ControlParam param
    ) {
        String folder = paramRow.getFileFolderPath() == null
                ? ""
                : paramRow.getFileFolderPath().trim();

        if (folder.isBlank()) {
            throw new IllegalArgumentException(
                    "Операция «" + operationName + "», параметр «"
                            + param.getName() + "»: укажите адрес папки "
                            + "для файлов"
            );
        }

        if (folder.length() > 1024) {
            throw new IllegalArgumentException(
                    "Операция «" + operationName + "», параметр «"
                            + param.getName() + "»: адрес папки не должен "
                            + "превышать 1024 символа"
            );
        }

        Integer count = paramRow.getFileCount();

        if (count == null || count <= 0) {
            throw new IllegalArgumentException(
                    "Операция «" + operationName + "», параметр «"
                            + param.getName() + "»: укажите количество "
                            + "файлов (не меньше одного)"
            );
        }

        controlParam.setFileFolderPath(folder);
        controlParam.setFileCount(count);
    }

    /*
     * Зависимости задаются идентификаторами операций-предшественников,
     * поэтому привязка устойчива к добавлению и удалению строк формы.
     */
    private void applyDependencies(
            List<TechProcessForm.TechProcessOperationForm> rows,
            Map<Long, TechProcessOperation> nodeByOperationId
    ) {
        for (TechProcessForm.TechProcessOperationForm row : rows) {
            List<Long> predecessorIds = row.getPredecessorOperationIds();

            if (predecessorIds == null || predecessorIds.isEmpty()) {
                continue;
            }

            TechProcessOperation successor =
                    nodeByOperationId.get(row.getOperationId());

            for (Long predecessorId : predecessorIds) {
                if (predecessorId == null) {
                    continue;
                }

                if (predecessorId.equals(row.getOperationId())) {
                    throw new IllegalArgumentException(
                            "Операция не может зависеть сама от себя"
                    );
                }

                TechProcessOperation predecessor =
                        nodeByOperationId.get(predecessorId);

                if (predecessor == null) {
                    throw new IllegalArgumentException(
                            "Операция-предшественник отсутствует "
                                    + "в списке операций маршрута"
                    );
                }

                successor.getPredecessors().add(predecessor);
            }
        }
    }

    /*
     * Проверка маршрута на отсутствие циклов
     * (алгоритм Кана, топологическая сортировка).
     */
    private void validateAcyclic(List<TechProcessOperation> nodes) {
        int visited = 0;

        Deque<Integer> queue = new ArrayDeque<>();
        int[] indegree = new int[nodes.size()];
        List<List<Integer>> adjacency = buildAdjacency(nodes, indegree);

        for (int i = 0; i < nodes.size(); i++) {
            if (indegree[i] == 0) {
                queue.add(i);
            }
        }

        while (!queue.isEmpty()) {
            int current = queue.poll();
            visited++;

            for (int next : adjacency.get(current)) {
                if (--indegree[next] == 0) {
                    queue.add(next);
                }
            }
        }

        if (visited != nodes.size()) {
            throw new IllegalArgumentException(
                    "Зависимости между операциями образуют цикл"
            );
        }
    }

    /*
     * Операции, висящие в стороне от маршрута.
     *
     * Стартовая операция без предшественников допустима — с неё
     * маршрут начинается, конечная без последователей — им заканчивается.
     * Недопустимо другое: узел, который ничем не связан с остальными
     * (или связан только с такими же оторванными узлами). Такая
     * операция не входит ни в один путь маршрута: расписание её не
     * догоняет, исполнитель получает работу без основания, а заказ по
     * маршруту выпускается некомплектным.
     *
     * Связность считают по неориентированным рёбрам — направление
     * стрелки здесь не важно, важно, что операция стоит внутри
     * маршрута, а не отдельным островом. Островов несколько — всем,
     * кроме самого большого, не хватает входа или выхода.
     *
     * Пакетная видимость — чтобы правило можно было проверить
     * unit-тестом без базы: оно целиком про структуру графа.
     */
    static List<String> detachedOperationNames(
            List<TechProcessOperation> nodes
    ) {
        if (nodes.size() < 2) {
            return List.of();
        }

        Map<TechProcessOperation, Integer> index = new LinkedHashMap<>();

        for (int i = 0; i < nodes.size(); i++) {
            index.put(nodes.get(i), i);
        }

        int[] parent = new int[nodes.size()];

        for (int i = 0; i < parent.length; i++) {
            parent[i] = i;
        }

        for (int i = 0; i < nodes.size(); i++) {
            for (TechProcessOperation predecessor
                    : nodes.get(i).getPredecessors()) {
                Integer from = index.get(predecessor);

                if (from != null) {
                    union(parent, from, i);
                }
            }
        }

        Map<Integer, List<Integer>> islands = new LinkedHashMap<>();

        for (int i = 0; i < nodes.size(); i++) {
            islands.computeIfAbsent(
                    root(parent, i),
                    key -> new ArrayList<>()
            ).add(i);
        }

        if (islands.size() < 2) {
            return List.of();
        }

        /* Основной маршрут — самая большая часть, прочее оторвано. */
        List<Integer> main = List.of();

        for (List<Integer> island : islands.values()) {
            if (island.size() > main.size()) {
                main = island;
            }
        }

        List<String> names = new ArrayList<>();

        for (int i = 0; i < nodes.size(); i++) {
            if (!main.contains(i)) {
                names.add(
                        "«"
                                + nodes.get(i)
                                .getOperation()
                                .getOperationName()
                                .getName()
                                + "»"
                );
            }
        }

        return names;
    }

    /*
     * Текст ошибки оторванных операций: один для сохранения
     * техпроцесса, второй — когда маршрут проверяют со стороны заказа
     * и технологу нужно назвать конкретный маршрут.
     */
    private static String detachedMessage(
            String processLabel,
            List<String> detached
    ) {
        String names = String.join(", ", detached);

        return processLabel == null
                ? "В техпроцессе есть операции вне маршрута: "
                        + names
                        + ". У них нет ни входа, ни выхода — свяжите их"
                        + " зависимостями с остальными операциями или"
                        + " уберите из техпроцесса."
                : "Техпроцесс "
                        + processLabel
                        + " содержит операции вне маршрута: "
                        + names
                        + ". У них нет ни входа, ни выхода — свяжите их"
                        + " зависимостями с остальными операциями или"
                        + " уберите их из техпроцесса.";
    }

    private static int root(int[] parent, int node) {
        while (parent[node] != node) {
            parent[node] = parent[parent[node]];
            node = parent[node];
        }

        return node;
    }

    private static void union(int[] parent, int left, int right) {
        int leftRoot = root(parent, left);
        int rightRoot = root(parent, right);

        if (leftRoot != rightRoot) {
            parent[rightRoot] = leftRoot;
        }
    }

    /*
     * Индексы узлов соответствуют порядку в списке nodes.
     * Ребро from -> to означает, что to выполняется после from.
     */
    private List<List<Integer>> buildAdjacency(
            List<TechProcessOperation> nodes,
            int[] indegree
    ) {
        Map<TechProcessOperation, Integer> index = new LinkedHashMap<>();

        for (int i = 0; i < nodes.size(); i++) {
            index.put(nodes.get(i), i);
        }

        List<List<Integer>> adjacency = new ArrayList<>();

        for (int i = 0; i < nodes.size(); i++) {
            adjacency.add(new ArrayList<>());
        }

        for (int i = 0; i < nodes.size(); i++) {
            for (TechProcessOperation predecessor
                    : nodes.get(i).getPredecessors()) {
                Integer from = index.get(predecessor);

                if (from != null) {
                    adjacency.get(from).add(i);
                    indegree[i]++;
                }
            }
        }

        return adjacency;
    }

    /*
     * Уровень узла = длина самого длинного пути от стартовых операций.
     * Нужен, чтобы нарисовать граф послойно.
     */
    private int[] levels(
            List<TechProcessOperation> nodes,
            List<List<Integer>> adjacency
    ) {
        int size = nodes.size();
        int[] indegree = new int[size];
        int[] level = new int[size];

        for (int i = 0; i < size; i++) {
            for (int next : adjacency.get(i)) {
                indegree[next]++;
            }
        }

        Deque<Integer> queue = new ArrayDeque<>();

        for (int i = 0; i < size; i++) {
            if (indegree[i] == 0) {
                queue.add(i);
            }
        }

        int visited = 0;

        while (!queue.isEmpty()) {
            int current = queue.poll();
            visited++;

            for (int next : adjacency.get(current)) {
                level[next] = Math.max(
                        level[next],
                        level[current] + 1
                );

                if (--indegree[next] == 0) {
                    queue.add(next);
                }
            }
        }

        if (visited != size) {
            throw new IllegalStateException(
                    "В маршруте обнаружен замкнутый цикл зависимостей"
            );
        }

        return level;
    }

    private List<TechProcessForm.TechProcessOperationForm> selectedRows(
            TechProcessForm form
    ) {
        if (form.getOperations() == null) {
            return List.of();
        }

        List<TechProcessForm.TechProcessOperationForm> rows =
                new ArrayList<>();

        for (TechProcessForm.TechProcessOperationForm row
                : form.getOperations()) {
            if (row != null && row.getOperationId() != null) {
                rows.add(row);
            }
        }

        return rows;
    }

    private TechProcess save(TechProcess process) {
        try {
            return techProcessRepository.saveAndFlush(process);
        } catch (DataIntegrityViolationException exception) {
            throw new IllegalArgumentException(
                    "Не удалось сохранить техпроцесс. "
                            + "Проверьте уникальность кода и состав маршрута.",
                    exception
            );
        } catch (ObjectOptimisticLockingFailureException exception) {
            /*
             * Проверка версии в update проходит до сборки маршрута,
             * поэтому параллельная правка того же техпроцесса
             * всплывает именно здесь.
             */
            throw new IllegalStateException(
                    "Запись уже изменена другим пользователем. "
                            + "Обновите страницу и повторите операцию.",
                    exception
            );
        }
    }

    private String normalizeCode(TechProcessForm form) {
        if (form.getCode() == null || form.getCode().isBlank()) {
            throw new IllegalArgumentException(
                    "Укажите код техпроцесса"
            );
        }

        return form.getCode().trim().toUpperCase();
    }

    private String trim(String value) {
        if (value == null) {
            return null;
        }

        String result = value.trim();
        return result.isEmpty() ? null : result;
    }
}