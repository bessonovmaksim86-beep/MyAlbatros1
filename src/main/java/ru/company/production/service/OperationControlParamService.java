package ru.company.production.service;

import jakarta.persistence.EntityNotFoundException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;
import ru.company.production.dto.ControlParamView;
import ru.company.production.dto.ControlParamValueForm;
import ru.company.production.dto.SystemCompositionRow;
import ru.company.production.dto.SystemBindingView;
import ru.company.production.entity.AppUser;
import ru.company.production.entity.ControlParam;
import ru.company.production.entity.ControlParamType;
import ru.company.production.entity.ControlParamValue;
import ru.company.production.entity.OperationControlParam;
import ru.company.production.entity.OrderScheduleRow;
import ru.company.production.entity.ProductClassifier;
import ru.company.production.entity.ProductSerial;
import ru.company.production.entity.SerialProductionOrder;
import ru.company.production.entity.TechProcessOperationControlParam;
import ru.company.production.repository.OperationControlParamRepository;
import ru.company.production.repository.OrderScheduleRowRepository;
import ru.company.production.repository.ProductionOrderItemRepository;
import ru.company.production.repository.ProductionOrderSerialProjection;
import ru.company.production.repository.ProductSerialRepository;
import ru.company.production.repository.SerialProductionOrderRepository;
import ru.company.production.repository.TechProcessOperationControlParamRepository;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Контролируемые параметры при проведении операции.
 *
 * Технолог задаёт в маршруте набор контролируемых параметров операции
 * и их обязательность, а значение вносит исполнитель: вариант из
 * справочника, текст по условию техпроцесса или подтверждение того,
 * что фактическая ячейка экземпляра относится к требуемому
 * классификатору. Поэтому перед проведением исполнитель обязан
 * отметить каждый параметр операции, а обязательный не может остаться
 * пустым.
 *
 * Завершение строки графика не дублируется: проведение выполняет
 * {@link WorkshopDistributionService#completeRow}, который проверяет
 * право исполнителя, повторность и незакрытых предшественников
 * маршрута. Снятие этих проверок ради отдельной формы оставило бы
 * возможность закрыть чужую или преждевременную работу.
 */
@Service
@RequiredArgsConstructor
public class OperationControlParamService {

    private static final DateTimeFormatter RU_DATE_TIME =
            DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm");

    private final OrderScheduleRowRepository scheduleRowRepo;
    private final TechProcessOperationControlParamRepository tpOcpRepo;
    private final OperationControlParamRepository ocpRepo;
    private final SerialProductionOrderRepository serialLinkRepo;
    private final ProductionOrderItemRepository productionItemRepo;
    private final ProductSerialRepository productSerialRepo;
    private final WorkshopDistributionService distributionService;
    private final DeviceCellBindingService deviceBindingService;
    private final SystemBindingService systemBindingService;
    private final ControlParamFileService fileService;

    /**
     * Есть ли у операции строки графика контролируемые параметры.
     *
     * Нужен обычному проведению без формы: у операции с параметрами
     * кнопка «Провести» обязана вести на форму, иначе исполнитель
     * закрыл бы работу, ничего не отметив.
     */
    @Transactional(readOnly = true)
    public boolean hasControlParams(Long rowId) {
        return !findNodeParams(requireRow(rowId)).isEmpty();
    }

    /**
     * Контролируемые параметры строки графика для формы проведения.
     */
    @Transactional(readOnly = true)
    public List<ControlParamView> loadForRow(Long rowId) {
        OrderScheduleRow row = requireRow(rowId);

        List<TechProcessOperationControlParam> links =
                findNodeParams(row);

        if (links.isEmpty()) {
            return List.of();
        }

        /*
         * Работа над прибором (GROUP_DEVICE) подписывается иначе, чем
         * выпуск и заказ на ячейки: экземпляр здесь — прибор, а
         * ячеек у него несколько, по числу видов, заданных
         * технологом. Поэтому вместо «ячейки экземпляра» форма
         * получает привязки этого прибора (V91): они и отвечают на
         * вопрос, что вошло в изделие.
         */
        if (deviceBindingService.isDeviceRow(row)) {
            return deviceViews(row, links);
        }

        ProductSerial serial = effectiveInstance(row);
        ProductClassifier actualClassifier = classifierOf(serial);
        String actualNumber = serial == null ? null : serial.getFullNumber();

        List<ControlParamView> result = new ArrayList<>();

        for (TechProcessOperationControlParam link : links) {
            result.add(toView(link, actualNumber, actualClassifier));
        }

        return result;
    }

    /*
     * Параметры работы над прибором — с привязанными ячейками.
     *
     * Прибор подписывает экземпляр вместо ячейки: строка «Ячейка
     * экземпляра» показывает изделие, а привязка вида — ту ячейку,
     * которую в него вставили. Пустая привязка остаётся пустой:
     * исполнитель обязан внести номер сам, и выдумать его за него
     * сервис не вправе.
     */
    private List<ControlParamView> deviceViews(
            OrderScheduleRow row,
            List<TechProcessOperationControlParam> links
    ) {
        ProductSerial device = deviceBindingService.deviceOf(row);
        String deviceNumber = device == null ? null : device.getFullNumber();

        Map<Long, ProductSerial> bound =
                deviceBindingService.boundCellsByParam(row, links);

        List<ControlParamView> result = new ArrayList<>();

        for (TechProcessOperationControlParam link : links) {
            ControlParamView view = toView(link, deviceNumber, null);

            if (modeOf(link.getControlParam())
                    != ControlParamView.Mode.CELL) {
                result.add(view);
                continue;
            }

            ProductSerial cell = bound.get(link.getId());

            result.add(withBoundCell(view, cell));
        }

        return result;
    }

    /*
     * Привязанная ячейка — поверх обычного представления параметра.
     *
     * Классификатор привязки подставляется фактическим: сверка с
     * требованием технолога остаётся одним сравнением, а шаблон не
     * различает, откуда взялся номер — из матрицы заказа или из
     * привязки к прибору.
     */
    private static ControlParamView withBoundCell(
            ControlParamView view,
            ProductSerial cell
    ) {
        if (cell == null) {
            return view;
        }

        ProductClassifier classifier = cell.getProductClassifier();

        return new ControlParamView(
                view.id(),
                view.name(),
                view.mode(),
                view.mandatory(),
                view.options(),
                view.hint(),
                view.requiredClassifierId(),
                view.requiredClassifierLabel(),
                view.actualCellNumber(),
                idOf(classifier),
                labelOf(classifier),
                cell.getFullNumber(),
                labelOf(classifier),
                view.bindingTypeName(),
                view.fileFolderPath(),
                view.fileCount(),
                view.fileTargetFolder()
        );
    }

    /**
     * Является ли строка работой над прибором (GROUP_DEVICE).
     *
     * Нужен контроллеру, чтобы включить на форме поле ввода номера и
     * кнопку «Привязать» только там, где привязка имеет смысл: у
     * выпуска и заказа на ячейки экземпляр подписан своей ячейкой
     * напрямую, и поле ввода было бы лишним.
     */
    @Transactional(readOnly = true)
    public boolean isDeviceRow(Long rowId) {
        return deviceBindingService.isDeviceRow(requireRow(rowId));
    }

    /**
     * Привязать (или заменить) ячейку прибора по параметру формы.
     *
     * Точка входа кнопки «Привязать»: исполнитель вводит номер
     * напротив вида ячейки, сервис сверяет его с составом заказа,
     * классификатором требования и занятости у других приборов, и
     * только после этого записывает привязку. Все проверки держится в
     * {@link DeviceCellBindingService} — здесь лишь находится сам
     * параметр по идентификатору строки маршрута.
     *
     * Возвращается подписанный номер для сообщения об успехе.
     */
    @Transactional
    public String bindCell(
            Long rowId,
            Long linkId,
            String cellNumber,
            AppUser user
    ) {
        OrderScheduleRow row = requireRow(rowId);

        TechProcessOperationControlParam link = findNodeParams(row).stream()
                .filter(candidate -> candidate.getId().equals(linkId))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException(
                        "Параметр не найден в маршруте операции"
                ));

        if (modeOf(link.getControlParam()) != ControlParamView.Mode.CELL) {
            throw new IllegalStateException(
                    "Этот параметр не является ячейкой — привязать его нельзя"
            );
        }

        ProductSerial cell = deviceBindingService.bind(
                row, link, cellNumber, user);

        return cell.getFullNumber();
    }

    /* ============================================================
       ПРИВЯЗКА СОСТАВА СИСТЕМЫ (V104–V107)
       ============================================================ */

    /**
     * Требует ли строка блока привязки — есть ли в операции параметр
     * «Привязка номера изделия».
     *
     * Нужен форме так же, как isDeviceRow полю ввода ячейки: блок
     * привязки у обычной работы был бы пустой матрицей без единого
     * поля, и исполнитель не понял бы, что от него хотят.
     */
    @Transactional(readOnly = true)
    public boolean isBindingRow(Long rowId) {
        return hasBindingLinks(findNodeParams(requireRow(rowId)));
    }

    /**
     * Блок привязки для формы: матрица состава и номер системы.
     *
     * Снимок собирается одним вызовом и в одной транзакции: матрица
     * и номер обязаны сойтись в один момент, иначе исполнитель правил
     * бы состав вчерашнего изделия, видя рядом свежий номер.
     */
    @Transactional(readOnly = true)
    public SystemBindingView bindingView(Long rowId) {

        OrderScheduleRow row = requireRow(rowId);
        ProductSerial system = row.getInstanceSerial();

        List<SystemCompositionRow> rows = systemBindingService.matrix(
                systemBindingService.classifierOf(row), system);

        return new SystemBindingView(rows,
                system == null ? null : system.getFullNumber());
    }

    /**
     * Привязать один номер к системе экземпляра — кнопка «Привязать».
     *
     * Точка входа блока привязки: тип изделия определяет сам номер
     * (датчик это или прибор), поэтому у формы одно поле и исполнитель
     * не может ошибиться родом. Проверки состава держит
     * {@link SystemBindingService}; контроллеру остаётся передать
     * причину отказа.
     *
     * @return номер системы — он нужен сообщению, потому что с этим
     *         номером экземпляр и пойдёт по остальным операциям.
     */
    @Transactional
    public String bindSystem(Long rowId, String number, AppUser user) {

        ProductSerial system = systemBindingService.bindOne(
                requireRow(rowId), number, user);

        return system.getFullNumber();
    }

    /**
     * Отвязать номер от системы экземпляра — кнопка «Отвязать».
     *
     * Нужна ошибке ввода: без неё датчик остался бы числиться в
     * изделии и не вернулся бы на полку склада.
     */
    @Transactional
    public void unbindSystemPart(Long rowId, String number) {

        OrderScheduleRow row = requireRow(rowId);
        ProductSerial system = row.getInstanceSerial();

        if (system == null) {
            throw new IllegalStateException(
                    "Система ещё не собрана: отвязывать нечего"
            );
        }

        systemBindingService.unlink(system, number);
    }

    /**
     * Проведение экземпляра с отметкой контролируемых параметров.
     *
     * Проверяются все параметры операции, а не только пришедшие в
     * форме: пустой отметке необязательного параметра всё равно дают
     * пройти. Пустое значение и несоответствие ячейки классификатору,
     * заданному технологом, блокируют проведение только у обязательного
     * параметра: технолог отметкой обязательности и определяет, что для
     * него условие техпроцесса, а что — пожелание.
     *
     * Факты сохраняются только после того, как проведение прошло все
     * свои проверки: иначе отказ оставил бы в базе отмеченные значения
     * у незакрытой работы, и повторная попытка добавила бы второй набор.
     */
    @Transactional
    public void completeWithControlParams(
            Long rowId,
            AppUser user,
            List<ControlParamValueForm> values
    ) {
        OrderScheduleRow row = requireRow(rowId);

        List<TechProcessOperationControlParam> links =
                findNodeParams(row);

        if (links.isEmpty()) {
            distributionService.completeRow(rowId, user);
            return;
        }

        ProductSerial serial = effectiveInstance(row);
        ProductClassifier actualClassifier = classifierOf(serial);

        /*
         * Операция привязки обязана закрыть состав ДО проверок
         * параметров: строка без прибора и обязательных датчиков — не
         * изделие, а обещание. Проверка держится здесь, а не в
         * validate, — полноту требует маршрутная роль операции, и
         * отказ обязан назвать весь недостающий перечень разом, а не
         * по одному за отметку.
         */
        if (hasBindingLinks(links)) {
            systemBindingService.requireAllBound(row);
        }

        /*
         * Работа над прибором: фактической ячейкой параметра считается
         * не позиция матрицы, а номер, привязанный исполнителем к
         * этому изделию (V91). Пока хоть один вид не привязан,
         * изделие собрано не полностью, и проведение запрещено —
         * цех закрыл бы работу прибором без детали, которую требует
         * техпроцесс.
         */
        Map<Long, ProductSerial> boundByParam =
                deviceBindingService.isDeviceRow(row)
                        ? deviceBindingService.boundCellsByParam(row, links)
                        : Map.of();

        if (deviceBindingService.isDeviceRow(row)) {
            deviceBindingService.requireAllBound(cellLinks(links),
                    boundByParam);
        }

        Map<Long, ControlParamValueForm> submitted = indexByParam(values);

        for (TechProcessOperationControlParam link : links) {
            ProductSerial effective = effectiveSerial(
                    link, serial, boundByParam);

            validate(link, submitted.get(link.getId()),
                    classifierOf(effective), effective);
        }

        distributionService.completeRow(rowId, user);

        LocalDateTime moment = LocalDateTime.now();

        /*
         * Файловые папки создаются после успешного проведения, но до
         * фиксации транзакции: если запись оборвётся, папки будут
         * убраны, а работа останется непроведённой.
         */
        List<Path> createdFolders = new ArrayList<>();

        try {
            for (TechProcessOperationControlParam link : links) {
                ControlParamValueForm form = submitted.get(link.getId());
                ProductSerial effective = effectiveSerial(
                        link, serial, boundByParam);

                if (!isMarked(link, form, effective)) {
                    /*
                     * Пустая отметка необязательного параметра — не факт
                     * контроля: в журнале остаётся только то, что
                     * исполнитель действительно внёс или подтвердил.
                     */
                    continue;
                }

                OperationControlParam fact = toFact(link, form, row,
                        classifierOf(effective), effective, moment);

                if (modeOf(link.getControlParam())
                        == ControlParamView.Mode.FILES) {
                    int required = link.getFileCount() == null
                            ? 0
                            : link.getFileCount();

                    Path folder = fileService.storeFiles(
                            link.getFileFolderPath(),
                            effective == null
                                    ? null
                                    : effective.getFullNumber(),
                            filesOf(form),
                            required
                    );

                    createdFolders.add(folder);

                    fact.setFileFolderPath(folder.toString());
                    fact.setFileCount(required);
                }

                ocpRepo.save(fact);
            }
        } catch (RuntimeException ex) {
            for (Path folder : createdFolders) {
                fileService.deleteQuietly(folder);
            }

            throw ex;
        }
    }

    /*
     * Ячейка, которой сверяется параметр: привязанная либо из матрицы.
     *
     * Для прибора привязка первична: она отвечает, какая именно
     * ячейка вошла в это изделие, тогда как матрица заказа знает
     * только состав на весь ЗНП разом.
     */
    private ProductSerial effectiveSerial(
            TechProcessOperationControlParam link,
            ProductSerial serial,
            Map<Long, ProductSerial> boundByParam
    ) {
        /*
         * Привязка ячейки есть только у самих ячеечных параметров:
         * для остальных (текст, список, файлы) изделием строки
         * остаётся экземпляр — прибор или система.
         */
        if (boundByParam.isEmpty()
                || modeOf(link.getControlParam())
                        != ControlParamView.Mode.CELL) {
            return serial;
        }

        return boundByParam.get(link.getId());
    }

    /* Параметры режима CELL — те, что требуют привязки к прибору. */
    private List<TechProcessOperationControlParam> cellLinks(
            List<TechProcessOperationControlParam> links
    ) {
        List<TechProcessOperationControlParam> result = new ArrayList<>();

        for (TechProcessOperationControlParam link : links) {
            if (modeOf(link.getControlParam())
                    == ControlParamView.Mode.CELL) {
                result.add(link);
            }
        }

        return result;
    }

    /*
     * Строка графика по идентификатору.
     *
     * Идентификатор приходит из формы, поэтому отсутствие строки —
     * не исключение контроллера, а обычная ошибка запроса.
     */
    private OrderScheduleRow requireRow(Long rowId) {
        if (rowId == null) {
            throw new IllegalArgumentException("Экземпляр не указан");
        }

        return scheduleRowRepo.findById(rowId)
                .orElseThrow(() -> new EntityNotFoundException(
                        "Строка графика не найдена"
                ));
    }

    /*
     * Параметры маршрута для операции строки графика.
     *
     * Строка хранит пару «техпроцесс + операция», а не ссылку на узел
     * маршрута, поэтому узел ищется по этой паре.
     */
    private List<TechProcessOperationControlParam> findNodeParams(
            OrderScheduleRow row
    ) {
        if (row.getTechProcess() == null || row.getOperation() == null) {
            return List.of();
        }

        return tpOcpRepo.findForOperationNode(
                row.getTechProcess().getId(),
                row.getOperation().getId()
        );
    }

    /*
     * Проверка отметки одного параметра.
     */
    private void validate(
            TechProcessOperationControlParam link,
            ControlParamValueForm form,
            ProductClassifier actualClassifier,
            ProductSerial serial
    ) {
        ControlParam param = link.getControlParam();
        ControlParamView.Mode mode = modeOf(param);

        /*
         * У параметра привязки значения нет: ответ формы — собранный
         * состав, и его полноту проверяет requireAllBound до
         * проведения. Здесь остаётся одно: без системы отметку ставить
         * не на что, и пропускать такую работу нельзя.
         */
        if (mode == ControlParamView.Mode.BINDING) {
            if (serial == null) {
                throw new IllegalArgumentException(
                        "Параметр «" + param.getName() + "»: система ещё "
                                + "не собрана — внесите прибор и датчики "
                                + "и привяжите состав к строке"
                );
            }

            return;
        }

        if (form == null) {
            if (link.isMandatory()) {
                throw new IllegalStateException(
                        "Не отмечен обязательный контролируемый параметр «"
                                + param.getName() + "»"
                );
            }

            return;
        }

        /*
         * Файлы (V124): технолог требует ровно заданное число файлов,
         * а приложение кладёт их в подпапку изделия. Проверка папки
         * и количества — здесь, до проведения работы: иначе цех
         * закрыл бы операцию, не сверив документы.
         */
        if (mode == ControlParamView.Mode.FILES) {
            validateFiles(link, param, form, serial);
            return;
        }

        /*
         * Соответствие ячейки проверяет сервер, а не подтверждает
         * исполнитель: галка «ячейка подходит» при несовпадении была
         * бы либо ложью, либо блокированной кнопкой без объяснения
         * причины. Поэтому здесь остаётся одно условие техпроцесса —
         * фактический классификатор обязан оказаться требуемым.
         *
         * Незнакомая ячейка (её ещё не внёс склад) снимается с
         * необязательного параметра: сверять нечего, а блокировать
         * работу из-за справочной задержки незачем. Обязательный
         * параметр такой случай держит — без номера ячейки контроль
         * не выполнен вовсе.
         *
         * То же различие держит и несовпадение классификатора.
         * Необязательный параметр не имеет права срывать проведение:
         * в режиме ячейки исполнитель не вносит ничего — у него нет
         * поля, — и отказ оставил бы работу закрытой наглухо, без
         * единственного доступного действия. Технолог, не отметивший
         * обязательность, именно это и имел в виду: контроль
         * желателен, а не невозможен. Факт при этом записывается с
         * обеими ссылками на классификатор, и несоответствие видно в
         * журнале.
         */
        if (mode == ControlParamView.Mode.CELL) {
            if (serial == null) {
                if (link.isMandatory()) {
                    throw new IllegalStateException(
                            "Параметр «" + param.getName()
                                    + "» требует номер ячейки, а у экземпляра "
                                    + "он ещё не внесён"
                    );
                }

                return;
            }

            if (link.isMandatory()) {
                requireClassifierMatches(param, link, actualClassifier);
            }

            return;
        }

        boolean filled = mode == ControlParamView.Mode.LIST
                ? form.getValueId() != null
                : form.getText() != null && !form.getText().isBlank();

        if (link.isMandatory() && !filled) {
            throw new IllegalStateException(
                    "Не заполнен обязательный параметр «"
                            + param.getName() + "»"
            );
        }

        /*
         * Выбранный вариант обязан принадлежать этому параметру:
         * идентификатор приходит из формы, и без проверки исполнитель
         * отметил бы значение другого параметра.
         */
        if (mode == ControlParamView.Mode.LIST
                && form.getValueId() != null
                && !ownsValue(param, form.getValueId())) {

            throw new IllegalStateException(
                    "Выбранное значение не относится к параметру «"
                            + param.getName() + "»"
            );
        }
    }

    /*
     * Проверка файлового параметра перед проведением.
     *
     * Обязательный параметр требует ровно заданное технологом число
     * файлов; необязательный молчит, пока файлов нет, но если
     * исполнитель что-то приложил — количество всё равно обязано
     * совпасть: иначе в папке изделия лежал бы неполный комплект.
     */
    private void validateFiles(
            TechProcessOperationControlParam link,
            ControlParam param,
            ControlParamValueForm form,
            ProductSerial serial
    ) {
        int required = link.getFileCount() == null
                ? 0
                : link.getFileCount();

        if (required <= 0) {
            throw new IllegalStateException(
                    "Параметр «" + param.getName() + "»: технолог не указал "
                            + "количество файлов"
            );
        }

        long actual = filesOf(form).size();

        if (!link.isMandatory() && actual == 0) {
            return;
        }

        if (serial == null) {
            throw new IllegalStateException(
                    "Параметр «" + param.getName() + "»: у изделия ещё нет "
                            + "номера — папку для файлов не создать"
            );
        }

        if (actual != required) {
            throw new IllegalStateException(
                    "Параметр «" + param.getName() + "»: файлов должно быть "
                            + "ровно " + required + ", выбрано " + actual
            );
        }

        /*
         * Папка проверяется на диске до проведения: если адрес
         * технолога недоступен, исполнитель должен узнать об этом
         * сразу, а не после закрытия операции.
         */
        fileService.requireBase(link.getFileFolderPath());
    }

    private static List<MultipartFile>
            filesOf(ControlParamValueForm form) {
        if (form == null || form.getFiles() == null) {
            return List.of();
        }

        return form.getFiles().stream()
                .filter(file -> file != null && !file.isEmpty())
                .toList();
    }

    private void requireClassifierMatches(
            ControlParam param,
            TechProcessOperationControlParam link,
            ProductClassifier actualClassifier
    ) {
        ProductClassifier required = link.getCellClassifier();

        if (required == null) {
            /*
             * Технолог не задал требуемый классификатор — сверять
             * не с чем, и отметка исполнительского соответствия
             * принимается как есть.
             */
            return;
        }

        Long actualId = actualClassifier == null
                ? null
                : actualClassifier.getId();

        if (!required.getId().equals(actualId)) {
            throw new IllegalStateException(
                    "Параметр «" + param.getName()
                            + "»: ячейка относится к классификатору «"
                            + labelOf(actualClassifier)
                            + "», а техпроцесс требует «"
                            + labelOf(required)
                            + "»"
            );
        }
    }

    /*
     * Факт параметра проведённого экземпляра.
     */
    private OperationControlParam toFact(
            TechProcessOperationControlParam link,
            ControlParamValueForm form,
            OrderScheduleRow row,
            ProductClassifier actualClassifier,
            ProductSerial serial,
            LocalDateTime moment
    ) {
        ControlParam param = link.getControlParam();
        ControlParamView.Mode mode = modeOf(param);

        OperationControlParam fact = new OperationControlParam();

        fact.setScheduleRow(row);
        fact.setControlParam(param);
        fact.setMandatory(link.isMandatory());
        fact.setCompletedAt(moment);

        if (mode == ControlParamView.Mode.LIST
                && form.getValueId() != null) {
            fact.setControlParamValue(valueOf(param, form.getValueId()));
        } else if (mode == ControlParamView.Mode.TEXT) {
            fact.setTextValue(form.getText());
        } else if (mode == ControlParamView.Mode.CELL) {
            /*
             * Вносится и требуемый, и фактический классификатор:
             * факт обязан пережить правку маршрута, иначе по журналу
             * нельзя было бы восстановить, что именно сверяли.
             */
            fact.setCellClassifier(link.getCellClassifier());
            fact.setActualClassifier(actualClassifier);
        } else if (mode == ControlParamView.Mode.BINDING) {
            /*
             * Значением привязки служит сама система: её классификатор
             * и есть ответ на вопрос «что привязали». Значение
             * записывается классификатором, а не номером, — номер
             * виден в составе (production_item_links) и в журнале
             * номера, а факту контроля нужно подтверждение, что
             * изделие этого класса на этой операции собрали.
             */
            fact.setActualClassifier(actualClassifier);
        }
        /* FILES: путь папки и число файлов проставляет вызывающий. */

        return fact;
    }

    private ControlParamView toView(
            TechProcessOperationControlParam link,
            String actualNumber,
            ProductClassifier actualClassifier
    ) {
        ControlParam param = link.getControlParam();
        ControlParamView.Mode mode = modeOf(param);

        return new ControlParamView(
                link.getId(),
                param.getName(),
                mode,
                link.isMandatory(),
                mode == ControlParamView.Mode.LIST
                        ? optionsOf(param)
                        : List.of(),
                link.getTextValue(),
                mode == ControlParamView.Mode.CELL
                        ? idOf(link.getCellClassifier())
                        : null,
                mode == ControlParamView.Mode.CELL
                        ? labelOf(link.getCellClassifier())
                        : null,
                actualNumber,
                mode == ControlParamView.Mode.CELL
                        ? idOf(actualClassifier)
                        : null,
                mode == ControlParamView.Mode.CELL
                        ? labelOf(actualClassifier)
                        : null,
                /*
                 * Привязка к прибору заполняется только device-ветвью
                 * (withBoundCell): здесь её взять неоткуда.
                 */
                null,
                null,
                param.getBindingTypeName(),
                mode == ControlParamView.Mode.FILES
                        ? link.getFileFolderPath()
                        : null,
                mode == ControlParamView.Mode.FILES
                        ? link.getFileCount()
                        : null,
                mode == ControlParamView.Mode.FILES
                        ? fileService.targetFolderName(
                                link.getFileFolderPath(), actualNumber)
                        : null
        );
    }

    /*
     * Режим заполнения параметра.
     *
     * Привязка первична: она задана ЯВНЫМ типом (V105), тогда как
     * режим ячейки выводится из слова в наименовании. Параметр
     * «Внесение номера ячейки системы», заведённый привязкой, обязан
     * отдать поле ввода серийника, а не подтверждение классификатора,
     * — иначе исполнитель подтверждал бы то, чего не вносил.
     *
     * Ячейка важнее типа: параметр про ячейку выбирается из состава
     * изделия, даже если в справочнике его завели полем ввода — то же
     * правило держит технология маршрута (ControlParam#isCellMode).
     */
    private ControlParamView.Mode modeOf(ControlParam param) {
        if (param.isBindingMode()) {
            return ControlParamView.Mode.BINDING;
        }

        /*
         * «Файлы» — явный тип (V124), он важнее эвристики по слову в
         * наименовании: даже если параметр назвали «Файлы ячейки»,
         * исполнитель выбирает файлы, а не получает отметку ячейки.
         */
        if (param.isFileMode()) {
            return ControlParamView.Mode.FILES;
        }

        if (param.isCellMode()) {
            return ControlParamView.Mode.CELL;
        }

        return param.getType() == ControlParamType.TEXT_INPUT
                ? ControlParamView.Mode.TEXT
                : ControlParamView.Mode.LIST;
    }

    /*
     * Отмечен ли параметр: обязателен — отмечен всегда (пустоту
     * не пропускает валидация), необязателен — только если
     * исполнитель внёс значение.
     *
     * Пустая отметка необязательного параметра — не факт контроля:
     * в журнале остаётся только то, что исполнитель действительно
     * внёс.
     */
    private boolean isMarked(
            TechProcessOperationControlParam link,
            ControlParamValueForm form,
            ProductSerial serial
    ) {
        if (form == null) {
            return false;
        }

        if (link.isMandatory()) {
            return true;
        }

        ControlParamView.Mode mode = modeOf(link.getControlParam());

        if (mode == ControlParamView.Mode.CELL) {
            return serial != null;
        }

        /*
         * Привязка отмечена фактом сборки: у неё нет поля ввода,
         * которое исполнитель мог бы заполнить или оставить пустым,
         * поэтому отметкой служит собранная система.
         */
        if (mode == ControlParamView.Mode.BINDING) {
            return serial != null;
        }

        /*
         * Файлы отмечены, когда исполнитель приложил хотя бы один:
         * необязательный параметр без файлов не попадает в журнал
         * фактов, а обязательный с пустым набором не пройдёт
         * проверку количества.
         */
        if (mode == ControlParamView.Mode.FILES) {
            return !filesOf(form).isEmpty();
        }

        return mode == ControlParamView.Mode.LIST
                ? form.getValueId() != null
                : form.getText() != null && !form.getText().isBlank();
    }

    private List<ControlParamView.Option> optionsOf(ControlParam param) {
        List<ControlParamView.Option> options = new ArrayList<>();

        for (ControlParamValue value : param.getValues()) {
            options.add(new ControlParamView.Option(
                    value.getId(), value.getValue()));
        }

        return options;
    }

    private boolean ownsValue(ControlParam param, Long valueId) {
        return valueOf(param, valueId) != null;
    }

    private ControlParamValue valueOf(ControlParam param, Long valueId) {
        if (valueId == null) {
            return null;
        }

        for (ControlParamValue value : param.getValues()) {
            if (valueId.equals(value.getId())) {
                return value;
            }
        }

        return null;
    }

    private static Map<Long, ControlParamValueForm> indexByParam(
            List<ControlParamValueForm> values
    ) {
        Map<Long, ControlParamValueForm> byParam = new HashMap<>();

        if (values != null) {
            for (ControlParamValueForm form : values) {
                if (form != null && form.getParamId() != null) {
                    byParam.putIfAbsent(form.getParamId(), form);
                }
            }
        }

        return byParam;
    }

    /*
     * Изделие экземпляра операции.
     *
     * У строки плана серийного номера нет (V43): он появляется в
     * составе выпуска. Для выпуска экземпляр — строка выпуска той же
     * позиции заказа в том же порядке, для группового ЗНП — ячейка,
     * внесённая складом, в порядке внесения. Тот же порядок
     * сопоставления держит read-модель распределения, и проведение
     * обязано подписывать работу тем же номером, что показывает
     * список, иначе исполнитель отмечал бы не то изделие.
     */
    /*
     * Изделие строки: система, если экземпляр на неё подписан, иначе
     * серийник выпуска по instance_index.
     *
     * Различие обязано жить в одном месте. После операции привязки
     * i-й номер выпуска — это ДАТЧИК, а изделием строки считается
     * система (V104/V107): форма, проведение и журнал обязаны видеть
     * один номер, иначе исполнитель отмечал бы параметры датчика,
     * проводя работу над системой.
     *
     * Подпись читается из instance_serial_id, а не выводится из
     * состава: это единственный признак того, что экземпляр перешёл
     * на систему (см. SystemBirthService#systemOf).
     */
    private ProductSerial effectiveInstance(OrderScheduleRow row) {

        ProductSerial system = row == null ? null : row.getInstanceSerial();

        return system != null ? system : findSerial(row);
    }

    /*
     * Есть ли среди параметров операции привязка состава.
     *
     * Признак нужен проведению: требовать полноту состава следует
     * ровно на той операции, где технолог поставил параметр
     * «Привязка номера изделия», и ни на какой другой.
     */
    private boolean hasBindingLinks(
            List<TechProcessOperationControlParam> links
    ) {
        for (TechProcessOperationControlParam link : links) {
            if (modeOf(link.getControlParam())
                    == ControlParamView.Mode.BINDING) {
                return true;
            }
        }

        return false;
    }

    private ProductSerial findSerial(OrderScheduleRow row) {
        Integer index = row.getInstanceIndex();

        if (index == null || index < 0) {
            return null;
        }

        if (row.getProductionOrder() != null
                && row.getProductionOrder().getId() != null) {

            List<SerialProductionOrder> links = serialLinkRepo
                    .findByProductionOrderId(
                            row.getProductionOrder().getId());

            return index < links.size()
                    ? links.get(index).getSerial()
                    : null;
        }

        if (row.getCustomerOrder() == null
                || row.getCustomerOrder().getId() == null
                || row.getItemPosition() == null) {
            return null;
        }

        List<ProductionOrderSerialProjection> serials =
                productionItemRepo.findSerialsByCustomerOrderIds(
                        Set.of(row.getCustomerOrder().getId()));

        int seen = 0;

        for (ProductionOrderSerialProjection projection : serials) {
            if (!row.getItemPosition().equals(projection.getItemPosition())
                    || projection.getSerialId() == null) {
                continue;
            }

            if (seen == index) {
                Long serialId = projection.getSerialId();

                return productSerialRepo.findById(serialId).orElse(null);
            }

            seen++;
        }

        return null;
    }

    private static ProductClassifier classifierOf(ProductSerial serial) {
        return serial == null ? null : serial.getProductClassifier();
    }

    private static Long idOf(ProductClassifier classifier) {
        return classifier == null ? null : classifier.getId();
    }

    private static String labelOf(ProductClassifier classifier) {
        return classifier == null
                ? "не определён"
                : classifier.getCode() + " — "
                  + classifier.getDisplayName();
    }
}
