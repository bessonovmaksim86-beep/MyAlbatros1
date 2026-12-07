package ru.company.production.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.company.production.dto.SystemCompositionRow;
import ru.company.production.entity.AppUser;
import ru.company.production.entity.ItemLinkType;
import ru.company.production.entity.OrderScheduleRow;
import ru.company.production.entity.ProductClassifier;
import ru.company.production.entity.ProductSerial;
import ru.company.production.entity.ProductType;
import ru.company.production.entity.ProductionItemLink;
import ru.company.production.entity.SystemComponent;
import ru.company.production.repository.ProductSerialRepository;
import ru.company.production.repository.ProductionItemLinkRepository;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Привязка состава к системе на операции настройки.
 *
 * Система — изделие, которого до привязки не существует: номер
 * рождается ровно в момент, когда исполнитель назвал прибор (V107),
 * а состав — датчики и сам прибор — записывается в
 * production_item_links (V17, служебные колонки V104). Рождением
 * номера занимается {@link SystemBirthService}, здесь — перечни,
 * разбор ведёных номеров и проверки, которые обязана выдержать
 * привязка.
 *
 * Почему проверки держит отдельный сервис, а не {@code birth}:
 * классификатор системы задает СОСТАВ (system_components, V11), и
 * исполнитель не вправе ни добавить в изделие деталь, которой в нём
 * по классификатору нет, ни пропустить обязательную. Форма показывает
 * тот же перечень, что проверяется, — матрицей {@link #matrix}, —
 * поэтому отказ формы и отказ проведения говорят одно и то же.
 *
 * Форма привязки открывается несколько раз: исполнитель вносит
 * датчики, правит опечатку в номере, меняет прибор. Поэтому
 * {@link #bind} принимает ПОЛНЫЙ перечень номеров состава, а не
 * приращение: уже внесённые связи {@code birth} пропустит, новые
 * добавит, а снятые связь теряет (см. {@link #unlink}). Границы
 * количества считаются от полного перечня — иначе правка обошла бы
 * max_quantity.
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class SystemBindingService {

    private final ProductSerialRepository serialRepository;
    private final ProductionItemLinkRepository linkRepository;
    private final SystemBirthService birthService;

    /*
     * Склад ГП участвует в привязке лишь одним фактом: прибор, выданный
     * складом под систему, при сборке изделия подтверждается цехом настройки —
     * позиция СГП закрепляется за номером системы. Зависимость односторонняя
     * (склад о привязке не знает), цикла в графе бинов нет.
     */
    private final SgpStockService sgpStockService;

    /* ============================================================
       КЛАССИФИКАТОР И МАТРИЦА СОСТАВА
       ============================================================ */

    /**
     * Изделие строки графика — классификатор выпускаемого заказа.
     *
     * Строка классификатора не хранит (V43): он один на весь заказ, и
     * брать его откуда-то ещё означало бы разъехать с выпуском и
     * нумерацией.
     */
    @Transactional(readOnly = true)
    public ProductClassifier classifierOf(OrderScheduleRow row) {

        if (row == null || row.getProductionOrder() == null) {
            throw new IllegalStateException(
                    "Строка не относится к производственному заказу: "
                            + "привязать состав не к чему"
            );
        }

        ProductClassifier classifier =
                row.getProductionOrder().getProductClassifier();

        if (classifier == null) {
            throw new IllegalStateException(
                    "У заказа «" + row.getProductionOrder().getNumber()
                            + "» не указан классификатор изделия"
            );
        }

        return classifier;
    }

    /**
     * Матрица состава системы: что должно войти и что уже внесено.
     *
     * Строки идут в порядке {@code position} классификатора — технолог
     * задал перечень осмысленным порядком, и форма обязана его
     * сохранить. Пустой состав у классификатора означает, что
     * привязывать нечего: система собирается без датчиков и прибора,
     * и форма в этом случае блок привязки не показывает.
     *
     * @param system уже рождённая система экземпляра; null — состава
     *               ещё нет, строки показываются пустыми
     */
    @Transactional(readOnly = true)
    public List<SystemCompositionRow> matrix(ProductClassifier classifier,
                                             ProductSerial system) {

        Map<String, List<String>> bound = boundNumbersOf(system);

        List<SystemCompositionRow> rows = new ArrayList<>();

        for (SystemComponent component : componentsOf(classifier)) {

            if (component.getSensorCatalog() != null) {

                Long kindId = component.getSensorCatalog().getId();

                rows.add(new SystemCompositionRow(
                        SystemCompositionRow.Kind.SENSOR,
                        kindId,
                        null,
                        component.getSensorCatalog().getName(),
                        component.getInclusionMode(),
                        component.getQuantity(),
                        component.getMaxQuantity(),
                        bound.getOrDefault(sensorKey(kindId), List.of())
                ));

                continue;
            }

            ProductClassifier child = component.getComponentClassifier();

            if (child == null) {
                continue;
            }

            rows.add(new SystemCompositionRow(
                    SystemCompositionRow.Kind.DEVICE,
                    child.getId(),
                    child.getCode(),
                    child.getDisplayName(),
                    component.getInclusionMode(),
                    component.getQuantity(),
                    component.getMaxQuantity(),
                    bound.getOrDefault(deviceKey(child.getId()), List.of())
            ));
        }

        return rows;
    }

    /**
     * Состав системы, уже внесённый, — строкой на связь.
     *
     * Нужен форме и паспорту: исполнитель обязан видеть внесённое, а
     * не сверять по чужим перечням.
     */
    @Transactional(readOnly = true)
    public List<ProductionItemLink> boundOf(ProductSerial system) {

        return system == null
                ? List.of()
                : linkRepository.findCompositionOf(system.getId());
    }

    /* ============================================================
       ПРИВЯЗКА
       ============================================================ */

    /**
     * Привязать (править) состав системы экземпляра.
     *
     * Номера принимаются полным перечнем состава — см. заголовок
     * класса. Пустой номер прибора допустим: система без прибора
     * живёт на обычном ряду своего классификатора, и право не вписывать
     * прибор есть у изделия, у которого прибор в составе помечен
     * «может входить» (проверяется при проведении,
     * {@link #requireAllBound}).
     *
     * @return экземпляр системы — его номер нужен строке графика и
     *         сообщению об успехе.
     */
    @Transactional
    public ProductSerial bind(OrderScheduleRow row,
                              String deviceNumber,
                              List<String> sensorNumbers,
                              AppUser user) {

        ProductClassifier classifier = classifierOf(row);
        ProductSerial current = birthService.systemOf(row);

        List<SystemCompositionRow> matrix = matrix(classifier, current);

        ProductSerial device = requireDevice(deviceNumber, matrix, current);
        List<ProductSerial> sensors = requireSensors(sensorNumbers, matrix,
                current);

        ProductSerial system = birthService.birth(
                row, classifier, device, sensors, user);

        /*
         * Прибор, выданный складом ГП под систему, получен цехом настройки:
         * позиция закрепляется за номером собранной системы. Прибор, пришедший
         * не со СГП, метод пропускает (см. SgpStockService).
         */
        if (device != null) {
            sgpStockService.confirmDeviceIntoSystem(device.getId(), system.getId());
        }

        log.info("Состав системы {} привязан строкой {}: прибор {}, "
                + "датчиков {}", system.getFullNumber(), row.getId(),
                device == null ? "нет" : device.getFullNumber(),
                sensors.size());

        return system;
    }

    /**
     * Привязать ОДИН номер состава — так работает форма.
     *
     * Исполнитель вносит детали по одной и видит результат сразу,
     * поэтому форма отправляет один номер, а не весь перечень. Тип
     * изделия при этом определяет сам номер: исполнитель не выбирает
     * «это датчик» или «это прибор» — поле одно, и ошибка родом
     * исключена.
     *
     * Внутри вызов разворачивается в полный перечень состава (см.
     * заголовок класса): уже внесённые номера берутся из связей
     * системы, новый добавляется. Границы количества считаются от
     * полного перечня, иначе поштучный ввод обошёл бы max_quantity.
     */
    @Transactional
    public ProductSerial bindOne(OrderScheduleRow row,
                                 String number,
                                 AppUser user) {

        ProductClassifier classifier = classifierOf(row);
        ProductSerial current = birthService.systemOf(row);

        ProductSerial part = requireNumber(number);

        if (part.getProductType() != ProductType.DEVICE
                && part.getProductType() != ProductType.SENSOR) {

            throw new IllegalStateException(
                    "Номер «" + part.getFullNumber() + "» — "
                            + part.getTypeName()
                            + ", в состав системы вписывают датчик или "
                            + "прибор"
            );
        }

        /*
         * Прежний состав читается как есть: правка одного номера не
         * имеет права отменять внесённое (тот же приём, что
         * unlinkPrevious у прибора с ячейкой, V91). Проверяемый номер
         * из перечня исключается — иначе он попал бы в счётчик twice.
         */
        ProductSerial device = null;
        List<ProductSerial> sensors = new ArrayList<>();

        for (ProductionItemLink link : boundOf(current)) {

            ProductSerial child = link.getChildSerial();

            if (child == null || child.getId().equals(part.getId())) {
                continue;
            }

            if (link.getLinkType() == ItemLinkType.SYSTEM_TO_DEVICE) {
                device = child;
            } else {
                sensors.add(child);
            }
        }

        if (part.getProductType() == ProductType.DEVICE) {
            /*
             * Прибор в систему берут со склада ГП: не выданный под систему
             * номер отклоняется, иначе операция получения прибором цехом
             * настройки теряется (см. SgpStockService).
             */
            sgpStockService.requireDeviceIssuedFromSgp(part);
            device = part;
        } else {
            sensors.add(part);
        }

        List<SystemCompositionRow> matrix = matrix(classifier, current);

        ProductSerial checkedDevice = requireDeviceOf(device, matrix,
                current);
        List<ProductSerial> checkedSensors = requireSensorsOf(sensors,
                matrix, current);

        ProductSerial system = birthService.birth(
                row, classifier, checkedDevice, checkedSensors, user);

        /*
         * Привязка прибора = получение его цехом настройки с склада ГП:
         * позиция, выданная под систему, закрепляется за номером системы.
         * Номер здесь и рождается (номер системы наследуется от прибора, V107),
         * поэтому подтверждение ставится именно на этом шаге.
         */
        if (checkedDevice != null) {
            sgpStockService.confirmDeviceIntoSystem(
                    checkedDevice.getId(), system.getId());
        }

        log.info("Номер {} вошёл в систему {} (строка {})",
                part.getFullNumber(), system.getFullNumber(), row.getId());

        return system;
    }

    /**
     * Отвязать номер от системы.
     *
     * Правка ошибочного номера: прежняя связь обязана исчезнуть,
     * иначе датчик останется числиться в изделии и не вернётся на
     * полку склада (см. isPartOfAnyProduct).
     *
     * Снятие привязки отдельным событием журнала не пишется — тот же
     * шаг с новой записью, вторая строка удвоила бы хронологию
     * (обоснование в V106).
     */
    @Transactional
    public void unlink(ProductSerial system, String number) {

        if (system == null || system.getId() == null) {
            throw new IllegalStateException(
                    "Система ещё не собрана: отвязывать нечего"
            );
        }

        ProductSerial part = requireNumber(number);

        int removed = linkRepository.deleteBinding(system.getId(),
                part.getId());

        if (removed == 0) {
            throw new IllegalStateException(
                    "Номер «" + part.getFullNumber()
                            + "» в систему «" + system.getFullNumber()
                            + "» не входит"
            );
        }

        log.info("Номер {} отвязан от системы {}",
                part.getFullNumber(), system.getFullNumber());
    }

    /**
     * Обязан ли экземпляр быть собран — есть ли в классификаторе
     * состав.
     *
     * Пустой состав привязывать нечего, и требовать блок привязки на
     * форме нельзя: исполнитель увидел бы пустую матрицу без единого
     * поля.
     */
    @Transactional(readOnly = true)
    public boolean isBindingRequired(OrderScheduleRow row) {
        return !matrix(classifierOf(row), birthService.systemOf(row))
                .isEmpty();
    }

    /* ============================================================
       ПОЛНОТА СОСТАВА (ПРОВЕДЕНИЕ)
       ============================================================ */

    /**
     * Все ли обязательные компоненты внесены — отказ для проведения.
     *
     * Проверка держится отдельно от {@link #bind}: привязку снимают
     * и правят несколько раз, и полноту обязан требовать ровно
     * момент проведения операции, а не каждое нажатие «Привязать».
     * Иначе исполнитель не мог бы вносить номера по одному.
     */
    @Transactional(readOnly = true)
    public void requireAllBound(OrderScheduleRow row) {

        ProductClassifier classifier = classifierOf(row);
        ProductSerial system = birthService.systemOf(row);

        List<SystemCompositionRow> rows = matrix(classifier, system);

        List<SystemCompositionRow> missing = rows.stream()
                .filter(item -> !item.completed())
                .toList();

        if (system == null) {
            /*
             * Параметр привязки означает, что изделием строки обязана 
             * стать система. Даже если классификатор не требует ни    
             * одной обязательной строки, пустой пропуск оставил бы    
             * работу подписанную датчиком выпуска: последующие        
             * операции читали бы не то изделие (V104).
             */
            throw new IllegalStateException(
                    rows.isEmpty()
                            ? "Классификатор «" + classifier.getCode()
                                    + "» не задал состав системы — "
                                    + "привязать изделие невозможно, "
                                    + "обратитесь к технологу"
                            : "Система не собрана: внесите состав — "
                                    + namesOf(rows)
                                    + " — и нажмите «Привязать»; пока "
                                    + "состав не внесён, операцию "
                                    + "проводить нельзя"
            );
        }

        if (missing.isEmpty()) {
            return;
        }

        throw new IllegalStateException(
                "Состав системы «" + system.getFullNumber()
                        + "» не полон: " + namesOf(missing)
        );
    }

    /* ============================================================
       РАЗБОР И ПРОВЕРКА ВЕДЁНЫХ НОМЕРОВ
       ============================================================ */

    /**
     * Прибор, прошедший проверки привязки; null — прибор не вписан.
     */
    private ProductSerial requireDevice(String deviceNumber,
                                        List<SystemCompositionRow> matrix,
                                        ProductSerial own) {

        String number = trimToNull(deviceNumber);

        if (number == null) {
            return null;
        }

        ProductSerial device = requireNumber(number);
        device = requireDeviceOf(device, matrix, own);

        /*
         * Новый прибор обязан быть выдан со склада ГП под систему (см.
         * bindOne): правило проверяется только для вводимого номера.
         */
        sgpStockService.requireDeviceIssuedFromSgp(device);

        return device;
    }

    /**
     * Прибор, прошедший проверки состава и занятости.
     */
    private ProductSerial requireDeviceOf(ProductSerial device,
                                          List<SystemCompositionRow> matrix,
                                          ProductSerial own) {

        if (device == null) {
            return null;
        }

        if (device.getProductType() != ProductType.DEVICE) {
            throw new IllegalStateException(
                    "Номер «" + device.getFullNumber() + "» — "
                            + device.getTypeName()
                            + ", в поле прибора вписывают прибор"
            );
        }

        Long classifierId = classifierIdOf(device);

        SystemCompositionRow row = matrix.stream()
                .filter(SystemCompositionRow::isDevice)
                .filter(item -> Objects.equals(item.refId(), classifierId))
                .findFirst()
                .orElse(null);

        if (row == null) {
            throw new IllegalStateException(
                    "Прибор «" + device.getFullNumber() + "» ("
                            + nameOf(device) + ") в состав системы не "
                            + "входит: состав задаёт классификатор, "
                            + "допустимы " + deviceNamesOf(matrix)
            );
        }

        requireFree(device, own);

        return device;
    }

    /**
     * Датчики состава, прошедшие проверки.
     *
     * Порядок ввода сохраняется: исполнитель вносит номера в порядке
     * матрицы, и журнал обязан показать ту же хронологию.
     */
    private List<ProductSerial> requireSensors(List<String> sensorNumbers,
                                               List<SystemCompositionRow> matrix,
                                               ProductSerial own) {

        if (sensorNumbers == null || sensorNumbers.isEmpty()) {
            return List.of();
        }

        List<ProductSerial> found = new ArrayList<>();

        for (String number : sensorNumbers) {

            String value = trimToNull(number);

            if (value != null) {
                found.add(requireNumber(value));
            }
        }

        return requireSensorsOf(found, matrix, own);
    }

    /**
     * Датчики состава, прошедшие проверки.
     *
     * Порядок ввода сохраняется: исполнитель вносит номера в порядке
     * матрицы, и журнал обязан показать ту же хронологию.
     */
    private List<ProductSerial> requireSensorsOf(
            List<ProductSerial> sensors,
            List<SystemCompositionRow> matrix,
            ProductSerial own) {

        if (sensors == null || sensors.isEmpty()) {
            return List.of();
        }

        List<ProductSerial> checked = new ArrayList<>();
        Set<Long> seen = new LinkedHashSet<>();
        Map<Long, Integer> counted = new LinkedHashMap<>();

        for (ProductSerial sensor : sensors) {

            if (sensor.getProductType() != ProductType.SENSOR) {
                throw new IllegalStateException(
                        "Номер «" + sensor.getFullNumber() + "» — "
                                + sensor.getTypeName()
                                + ", в состав системы вписывают датчик"
                );
            }

            if (!seen.add(sensor.getId())) {
                throw new IllegalStateException(
                        "Номер «" + sensor.getFullNumber()
                                + "» указан дважды — один номер входит в "
                                + "изделие один раз"
                );
            }

            Long kindId = kindIdOf(sensor);

            SystemCompositionRow row = matrix.stream()
                    .filter(item -> !item.isDevice())
                    .filter(item -> Objects.equals(item.refId(), kindId))
                    .findFirst()
                    .orElse(null);

            if (row == null) {
                throw new IllegalStateException(
                        "Датчик «" + sensor.getFullNumber() + "» рода «"
                                + kindNameOf(sensor) + "» в состав системы "
                                + "не входит: допустимы "
                                + sensorNamesOf(matrix)
                );
            }

            int total = counted.merge(kindId, 1, Integer::sum);

            if (total > row.limit()) {
                throw new IllegalStateException(
                        "Датчиков рода «" + row.name() + "» в системе не "
                                + "больше " + row.limit()
                                + " — классификатор допускает "
                                + row.readinessLabel()
                );
            }

            requireFree(sensor, own);

            checked.add(sensor);
        }

        return checked;
    }

    /**
     * Номер, найденный в реестре серийных номеров.
     *
     * Отказ называет номер, а не «введите корректный номер»:
     * исполнитель ищет глазами опечатку именно в нём.
     */
    private ProductSerial requireNumber(String number) {

        String value = trimToNull(number);

        if (value == null) {
            throw new IllegalArgumentException(
                    "Укажите серийный номер изделия"
            );
        }

        List<ProductSerial> found =
                serialRepository.findDetailsByFullNumbers(List.of(value));

        if (found.isEmpty()) {
            throw new IllegalStateException(
                    "Номер «" + value
                            + "» не найден в реестре серийных номеров"
            );
        }

        return found.get(0);
    }

    /**
     * Номер не должен входить в другое изделие.
     *
     * Уникальный ключ uk_production_item_link запрещает повтор только
     * внутри пары, — одна деталь вошла бы в два изделия без всякого
     * нарушения целостности. Поэтому отказ обязан назвать изделие
     * -конкурента (тот же приём, что deviceOwningCell у прибора с
     * ячейкой, V91).
     *
     * @param own система, состав которой правят: её собственные связи
     *            занятостью не считаются, иначе повторная привязка
     *            отвергла бы уже внесённые номера
     */
    private void requireFree(ProductSerial part, ProductSerial own) {

        if (part.getId() == null) {
            return;
        }

        for (ProductSerial parent
                : linkRepository.findParentsOf(part.getId())) {

            if (own != null && own.getId().equals(parent.getId())) {
                continue;
            }

            throw new IllegalStateException(
                    "Номер «" + part.getFullNumber()
                            + "» уже входит в изделие «"
                            + parent.getFullNumber()
                            + "» — одна деталь собирает одно изделие"
            );
        }
    }

    /* ============================================================
       КЛЮЧИ СТРОК СОСТАВА
       ============================================================ */

    /*
     * Строка состава датчика привязана к РОДУ (sensor_catalog), а не к
     * классификатору: номер датчика живёт в ряду рода (V27), и один
     * род покрывает несколько классификаторов. Род экземпляра берётся
     * из самого номера, а при его отсутствии — из классификатора,
     * ровно как считает область нумерации SerialNumbering#keyFor.
     */
    private static String sensorKey(Long kindId) {
        return "S:" + kindId;
    }

    private static String deviceKey(Long classifierId) {
        return "D:" + classifierId;
    }

    private Map<String, List<String>> boundNumbersOf(ProductSerial system) {

        Map<String, List<String>> bound = new LinkedHashMap<>();

        if (system == null || system.getId() == null) {
            return bound;
        }

        for (ProductionItemLink link
                : linkRepository.findCompositionOf(system.getId())) {

            ProductSerial child = link.getChildSerial();

            if (child == null) {
                continue;
            }

            String key = child.getProductType() == ProductType.DEVICE
                    ? deviceKey(classifierIdOf(child))
                    : sensorKey(kindIdOf(child));

            bound.computeIfAbsent(key, unused -> new ArrayList<>())
                    .add(child.getFullNumber());
        }

        return bound;
    }

    private static Long kindIdOf(ProductSerial sensor) {

        if (sensor.getSensorCatalog() != null) {
            return sensor.getSensorCatalog().getId();
        }

        ProductClassifier classifier = sensor.getProductClassifier();

        return classifier == null || classifier.getSensorCatalog() == null
                ? null
                : classifier.getSensorCatalog().getId();
    }

    private static Long classifierIdOf(ProductSerial serial) {

        return serial.getProductClassifier() == null
                ? null
                : serial.getProductClassifier().getId();
    }

    private static String kindNameOf(ProductSerial sensor) {

        if (sensor.getSensorCatalog() != null) {
            return sensor.getSensorCatalog().getName();
        }

        return nameOf(sensor);
    }

    private static String nameOf(ProductSerial serial) {

        return serial.getProductClassifier() == null
                ? serial.getTypeName()
                : serial.getProductClassifier().getDisplayName();
    }

    /* ============================================================
       МЕЛКИЕ ПОМОЩНИКИ СООБЩЕНИЙ
       ============================================================ */

    private static List<SystemComponent> componentsOf(
            ProductClassifier classifier) {

        if (classifier == null
                || classifier.getSystemComponents() == null) {
            return List.of();
        }

        return classifier.getSystemComponents();
    }

    private static String namesOf(List<SystemCompositionRow> rows) {
        return rows.stream()
                .map(SystemCompositionRow::label)
                .reduce((left, right) -> left + ", " + right)
                .orElse("");
    }

    private static String sensorNamesOf(List<SystemCompositionRow> matrix) {
        return namesOf(matrix.stream()
                .filter(item -> !item.isDevice())
                .toList());
    }

    private static String deviceNamesOf(List<SystemCompositionRow> matrix) {
        return namesOf(matrix.stream()
                .filter(SystemCompositionRow::isDevice)
                .toList());
    }

    private static String trimToNull(String value) {

        if (value == null) {
            return null;
        }

        String trimmed = value.trim();

        return trimmed.isEmpty() ? null : trimmed;
    }
}
