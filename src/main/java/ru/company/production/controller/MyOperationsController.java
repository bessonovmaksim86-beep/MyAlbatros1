package ru.company.production.controller;

import lombok.RequiredArgsConstructor;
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
import ru.company.production.entity.AppUser;
import ru.company.production.entity.ControlReturn;
import ru.company.production.entity.ReworkReturn;
import ru.company.production.dto.AssignedOperationView;
import ru.company.production.dto.ControlParamCompletionForm;
import ru.company.production.dto.ControlParamView;
import ru.company.production.dto.ControlParamValueForm;
import ru.company.production.dto.SystemBindingView;
import ru.company.production.dto.QuarantineFilter;
import ru.company.production.dto.RepairKittingGroup;
import ru.company.production.entity.QuarantineCellKind;
import ru.company.production.repository.UserRepository;
import ru.company.production.service.BvkAcceptanceService;
import ru.company.production.service.CellReceivingService;
import ru.company.production.service.CustomerOrderSuspensionService;
import ru.company.production.service.FinishedProductClosureService;
import ru.company.production.service.InputControlService;
import ru.company.production.service.ModuleRoutes;
import ru.company.production.service.OperationControlParamService;
import ru.company.production.service.PendingDefectService;
import ru.company.production.service.RepairKittingOperationService;
import ru.company.production.service.WorkshopDistributionService;
import ru.company.production.service.WorkshopStaffService;
import ru.company.production.service.ControlReturnService;
import ru.company.production.service.ReworkReturnService;
import ru.company.production.dto.ControlReturnView;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Работы, закреплённые за текущим пользователем.
 *
 * Адрес вынесен за пределы {@code /workshop/**} намеренно: тот путь
 * закрыт перед исполнителями, а «Мои операции» — раздел именно
 * исполнителя. Оставлять его внутри цехового модуля означало бы
 * открыть весь модуль роли, которой он не принадлежит.
 *
 * Руководителю подразделения к его собственным работам добавляются
 * операции получения комплектации: их планировщик закрепляет за
 * подразделением, а не за человеком, и в очереди распределения они
 * не участвуют — переложить их не на кого.
 *
 * Граница определяется учётной записью, а не параметром запроса:
 * пользователь видит только то, что закреплено за ним.
 */
@Controller
@RequestMapping("/my-operations")
@RequiredArgsConstructor
public class MyOperationsController {

    /*
     * Значение параметра режима, включающее половину групповых ЗНП.
     *
     * Имя совпадает с именем кнопки в переключателе распределения, чтобы
     * два раздела одного руководителя читались одинаково.
     */
    private static final String GROUP_MODE = "group";

    /** Режим обычной половины — значение по умолчанию и для пустого параметра. */
    private static final String REGULAR_MODE = "regular";

    /*
     * Проведённая половина обычной половины — четвёртая кнопка
     * переключателя.
     *
     * Основание то же, что разделило обычные работы и групповые ЗНП:
     * строка списка остаётся строкой, но смысл у неё противоположный.
     * Пока проведённая работа лежала в одном списке с незакрытой,
     * исполнителю приходилось прокручивать сделанное, чтобы найти
     * оставшееся, а счётчик шапки считал вместе закрытое и открытое.
     */
    private static final String COMPLETED_MODE = "completed";

    /** Проведённая половина групповых ЗНП. */
    private static final String GROUP_COMPLETED_MODE = "group-completed";

    /**
     * Подпись срока в панели: тот же русский формат, что в подписи
     * периода распределения работ.
     */
    private static final DateTimeFormatter RU_DATE =
            DateTimeFormatter.ofPattern("dd.MM.yyyy");

    /**
     * Горизонт показа работ: количество дней от сегодняшнего.
     *
     * Значение совпадает с {@link WorkshopDistributionService#HORIZON_DAYS},
     * но вынесено сюда: контроллер и сервис в разных пакетах, а
     * ссылаться на package-private поле нельзя.
     */
    private static final int HORIZON_DAYS = 14;

    private final WorkshopDistributionService distributionService;
    private final WorkshopStaffService staffService;
    private final UserRepository userRepository;
    private final CustomerOrderSuspensionService suspensionService;
    private final CellReceivingService receivingService;
    private final BvkAcceptanceService acceptanceService;

    /*
     * Проведение на СГП закрывает заказы-комплектующие, все датчики
     * которых дошли до склада готовой продукции. Хук стоит здесь, а не
     * внутри сервиса распределения: проведение — событие цеха, а
     * закрытие ЗНП — событие производства, и смешивать их в одном
     * сервисе незачем.
     */
    private final FinishedProductClosureService closureService;

    /*
     * Комплектование ремонтных ЗНП. Сервис спрашивает право по
     * привязкам сотрудника и ролям бюро, поэтому контроллер не
     * различает «исполнитель» и «руководитель»: граница одна на список
     * и на проведение, и держать её в двух местах значило бы
     * рассинхронизировать её при первой правке.
     */
    private final RepairKittingOperationService repairKittingService;

    /*
     * Счётчики пунктов модуля бюро в меню его руководителя: тот же
     * перечень партий, что видит исполнитель бюро.
     */
    private final InputControlService inputControlService;

    private final OperationControlParamService controlParamService;

    /*
     * Очередь отбраковки: счётчик пункта бюро в меню его сотрудников.
     */
    private final PendingDefectService pendingDefectService;

    /*
     * Возвраты с контроля БТК: действия «в изолятор брака» и «на
     * доработку» вызываются прямо из панели экземпляра, а открытые
     * возвраты подсвечивают переделку в том же списке. Право на адрес
     * и подсветка читаются из одного сервиса — иначе кнопка появилась
     * там, где сервер её отверг.
     */
    private final ControlReturnService controlReturnService;

    /*
     * Возврат на доработку: счётчик и признак пункта меню.
     */
    private final ReworkReturnService reworkReturnService;

    /**
     * Список работ текущего пользователя.
     *
     * Режим задаётся адресом, а не сессией: {@code ?mode=group} отдаёт
     * половину групповых ЗНП, пустой параметр — обычную. Работы обеих
     * половин закреплены за одним человеком и проводятся одной кнопкой,
     * но подписываются разными номерами: у обычного ЗНП это серийник
     * выпуска, у группового — номер ячейки, внесённый складом. Держать
     * их в одной таблице нельзя — колонка номера врёт либо там, либо
     * там, — поэтому вверху стоит переключатель, а адрес каждого режима
     * остаётся закладкой.
     *
     * Каждое основание имеет и проведённую половину: группа, у которой
     * закрыты все экземпляры, уходит из закреплённых работ в список
     * сделанного. Пока она лежала в одном списке, закрытая работа
     * оставалась перед глазами и размывала остаток смены — а вырезать её
     * из подборa совсем было нельзя, проведённый экземпляр обязан
     * проведённые половины.
     */
    @GetMapping({"", "/"})
    public String index(
            @RequestParam(name = "mode", required = false) String mode,
            @RequestParam(name = "expanded", required = false) String expanded,
            @RequestParam(name = "periodFrom", required = false) String periodFrom,
            @RequestParam(name = "periodTo", required = false) String periodTo,
            Authentication authentication,
            Model model
    ) {
        AppUser user = currentUser(authentication);
        String view = viewMode(mode);

        Period period = resolvePeriod(periodFrom, periodTo);

        /*
         * Основание строки — одно на пару кнопок «закреплённые +
         * проведённые»: разрез по виду заказа не зависит от того,
         * закрыта работа или нет.
         */
        boolean groupBase = GROUP_MODE.equals(view)
                || GROUP_COMPLETED_MODE.equals(view);
        boolean completedView = COMPLETED_MODE.equals(view)
                || GROUP_COMPLETED_MODE.equals(view);

        List<AssignedOperationView> assigned = groupBase
                ? distributionService.findMyGroupOperations(
                        user, period.from(), period.to())
                : distributionService.findMyOperations(
                        user, period.from(), period.to());

        /*
         * Цифры кнопок пересчитываются тем же сроком, что и список —
         * по образцу распределения работ, где кнопка и таблица всегда
         * показывают один интервал. Иначе, сузив список до недели,
         * человек увидел бы на кнопке прежние две недели и счёл бы
         * работы потерявшимися.
         *
         * Обе незакрытые цифры считаются всегда, а не только у
         * открытого основания: счётчик — отдельный запрос по тому же
         * сроку, он не зависит от подобранного списка и стоит дешевле,
         * чем второй подбор. Ноль здесь означал бы «работ этого вида
         * нет», а не «этот разрез вы сейчас не смотрите», и контролёр
         * с групповыми ЗНП в работе видел бы на их кнопке пустоту ровно
         * тогда, когда открыл обычные работы.
         *
         * Проведённые цифры так не считаются: «закрыта вся группа» —
         * свойство собранного подборa, а не строки плана, и вторая
         * половина остаётся без подписи (см. mode-switch.html).
         *
         * Перезапись атрибутов бокового меню на этой странице
         * намеренна: цифра пункта «Мои операции» означает объём работ,
         * открытых перед глазами, а на прочих страницах раздела её
         * готовит Advice по горизонту по умолчанию.
         */
        model.addAttribute(
                "myRegularOperationsCount",
                distributionService.countMyOperations(
                        user, period.from(), period.to())
        );
        model.addAttribute(
                "myGroupOperationsCount",
                distributionService.countMyGroupOperations(
                        user, period.from(), period.to())
        );

        model.addAttribute("periodFrom", period.from().toString());
        model.addAttribute("periodTo", period.to().toString());
        model.addAttribute("periodLabel",
                "Период: " + period.from().format(RU_DATE)
                        + " — " + period.to().format(RU_DATE));
        /*
         * Признак заданного вручную срока: панель показывает его как
         * отфильтрованный и даёт кнопку сброса, а пустой адрес (горизонт
         * по умолчанию) обязан выглядеть как обычный список.
         */
        model.addAttribute("periodFiltered",
                blankToEmpty(periodFrom).isEmpty()
                        && blankToEmpty(periodTo).isEmpty() ? null : "1");


        /*
         * Перенос делается разрезом собранного подборa, а не записью в
         * строке плана: у переноса нет собственного состояния —
         * проведённая группа остаётся теми же строками графика, просто
         * закрытыми. Собственное поле пришлось бы синхронизировать с
         * completed_at при каждом проведении и снятии отметки, и оно
         * расходилось бы с фактом при первой правке.
         */
        List<AssignedOperationView> pending = new ArrayList<>();
        List<AssignedOperationView> completed = new ArrayList<>();

        /*
         * Перенос считается группой, а не экземпляром: строка списка —
         * это «операция + дата плана», и разрезать её между двумя
         * половинами означало бы показать исполнителю строку без части
         * её экземпляров и потерять суммарную трудоёмкость.
         *
         * Порог — «закрыты ВСЕ экземпляры» (allCompleted), а не «закрыт
         * хотя бы один»: в группе из десяти изделий, где проведены
         * девять, остаток обязан оставаться перед глазами. Прежний порог
         * прятал такую группу в «Проведённых», и счётчик «Групповые ЗНП»
         * показывал незакрытые строки, которых человек не находил ни в
         * одной половине списка.
         */
        for (AssignedOperationView group : assigned) {
            (group.allCompleted() ? completed : pending).add(group);
        }

        model.addAttribute("groupMode", groupBase);
        /*
         * Режим для переключателя отдельным атрибутом: фрагмент ждёт
         * готовую строку режимов, и выбирать её в шаблоне тернарником
         * значило бы держать условие режима в двух местах.
         */
        model.addAttribute("operationMode", view);
        model.addAttribute("completedView", completedView);

        /*
         * Ключ раскрытой группы приходит параметром адреса после
         * проведения (см. #redirectToList(mode, expanded, periodFrom, periodTo)) и попадает в
         * шаблон как есть: панель обязана остаться открытой у той же
         * работы, а не у строки, занявшей её место в перестроенном
         * списке.
         */
        String expandedKey = expanded == null || expanded.isBlank()
                ? null
                : expanded.trim();

        model.addAttribute("expandedKey", expandedKey);
        model.addAttribute(
                "operations",
                completedView ? completed : pending
        );

        /*
         * Обогащение списка открытыми возвратами: собираю все rowId
         * из всех групп, загружаю открытые ControlReturn и возвраты,
         * заведённые самим цехом, и передаю Map<rowId, ControlReturnView>
         * в модель — шаблон рисует подсветку и причину прямо в панели
         * экземпляра.
         *
         * Оба источника нужны: сигнал БТК цех закрывает в момент снятия
         * проведения (карточка уходит из «Возврата на доработку»), и
         * если бы читался только он, исполнитель увидел бы снятую работу
         * без единого объяснения.
         */
        List<Long> allRowIds = new ArrayList<>();

        for (AssignedOperationView group : assigned) {
            if (group.instances() != null) {
                for (var inst : group.instances()) {
                    if (inst.rowId() != null) {
                        allRowIds.add(inst.rowId());
                    }
                }
            }
        }

        Map<Long, ControlReturnView> returnMap = new LinkedHashMap<>();

        /*
         * Возврат цеха приоритетнее сигнала БТК: он указывает ровно те
         * операции, которые решено переделывать, тогда как БТК
         * помечает изделие целиком.
         */
        for (ControlReturn ret : controlReturnService.findOpenReturns(allRowIds)) {
            if (ret.getScheduleRow() != null && ret.getScheduleRow().getId() != null) {
                returnMap.put(ret.getScheduleRow().getId(), ControlReturnView.from(ret));
            }
        }

        for (ReworkReturn ret : reworkReturnService.findOpenReturns(allRowIds)) {
            if (ret.getScheduleRow() != null && ret.getScheduleRow().getId() != null) {
                returnMap.put(ret.getScheduleRow().getId(), ControlReturnView.from(ret));
            }
        }

        model.addAttribute("returnMap", returnMap);

        /*
         * Строки, на которые доработку возвращали хотя бы раз.
         *
         * Один и тот же признак, что и серверная проверка в
         * ControlReturnService#assertMovable: проведённую позицию
         * перемещать нельзя, кроме той, что уже была в доработке.
         * Интерфейс и сервер обязаны смотреть в один признак.
         */
        model.addAttribute(
                "rowsWithReturnHistory",
                controlReturnService.rowsWithReturnHistory(allRowIds)
        );

        /*
         * Цифра проведённой половины считается по уже собранному списку,
         * а не запросом: «закрыта вся группа» — свойство группы, а не
         * строки плана, и запрос считал бы её группировкой по всем
         * шести границам подборa (исполнитель, подразделение, личная
         * работа руководителя — для каждого основания). Поэтому цифра
         * стоит у той половины, чей список собран на этой странице.
         */
        model.addAttribute(
                groupBase ? "myGroupCompletedCount" : "myRegularCompletedCount",
                (long) completed.size()
        );

        /*
         * Цифры обеих кнопок готовит ModuleMenuCountersViewAdvice: тот же
         * расчёт держит пункт меню, и две цифры из одного запроса не
         * расходятся — переключатель и меню всегда показывают один итог.
         */

        /*
         * Ремонтные ЗНП в работе, сгруппированные по комплектовочной
         * операции бюро. Раздел живёт в «Мои операции» намеренно: заказ
         * ведёт исполнитель бюро, а его рабочий адрес — именно этот, и
         * пересылать человека за составом в /input-control/** значило бы
         * вернуть его в кабинет, закрытый перед его ролью.
         *
         * Пустой список для всех прочих ролей — норма: подбор держится
         * на привязках и ролях бюро, а не на пустом фильтре здесь.
         */
        List<RepairKittingGroup> kittingGroups =
                repairKittingService.findMyKittingGroups(user);

        model.addAttribute("kittingGroups", kittingGroups);
        model.addAttribute(
                "kittingOrderCount",
                kittingGroups.stream()
                        .mapToLong(RepairKittingGroup::orderCount)
                        .sum()
        );
        return decorate(user, "my-operations/index", model);
    }

    /**
     * Подписи бокового меню и верхней панели.
     *
     * Общие для списка работ и формы комплектования: обе страницы
     * рисуют то же меню своего модуля, и готовить его в двух местах
     * означало бы потерять пункт меню на одной из страниц при первой же
     * правке другой.
     */
    private String decorate(AppUser user, String view, Model model) {
        model.addAttribute("userDisplayName", displayName(user));
        model.addAttribute(
                "userPosition",
                user.getSpecialty() == null || user.getSpecialty().isBlank()
                        ? "Должность не указана"
                        : user.getSpecialty()
        );
        model.addAttribute(
                "supervisor",
                distributionService.isSupervisor(user)
        );
        boolean supervisor = distributionService.isSupervisor(user);
        String ownModule =
                ModuleRoutes.destinationFor(user.getRole()).name();

        model.addAttribute("workspaceName", ownModule);
        model.addAttribute(
                "workshopName",
                supervisor
                        ? staffService.scopeName(user)
                        : ownModule
        );

        /*
         * Раздел живёт вне /workshop/**, но рисует то же боковое меню,
         * что и модуль руководителя, поэтому подписи рода подразделения
         * готовятся здесь: для руководителя — по его подразделению,
         * для исполнителя — по модулю его роли, иначе в меню появилось
         * бы «Руководитель цеха» над списком кладовщика.
         */
        WorkshopStaffService.UnitKind unitKind =
                staffService.unitKind(user);

        model.addAttribute("unitWord", unitKind.getWord());
        model.addAttribute("unitGenitive", unitKind.getGenitive());
        model.addAttribute(
                "moduleTitle",
                supervisor ? unitKind.getModuleTitle() : ownModule
        );
        model.addAttribute(
                "fullModule",
                staffService.hasFullModule(user)
        );

        /*
         * Право видеть своё подразделение и счётчики его пунктов.
         *
         * Меню «Моих операций» берётся у цехового (или бордового) модуля,
         * а его пункты «Сотрудники», «Операции и рабочие места» и
         * «Производственный календарь» закрыты условием canViewUnit.
         * Проставляет его WorkshopViewAdvice — но тот подключён только к
         * контроллерам /workshop/**, а этот раздел живёт отдельно, и без
         * собственных признаков меню здесь сжималось до «Распределения
         * работ» и «Моих операций»: th:if над неопределённым атрибутом
         * просто не рисует пункт.
         */
        boolean canViewUnit = staffService.canViewUnit(user);
        List<Long> scope = canViewUnit
                ? staffService.unitScope(user)
                : List.of();

        model.addAttribute("canViewUnit", canViewUnit);
        /*
         * Цифра у пункта «Сотрудники» — те, за кем не закреплено ни
         * операции, ни рабочего места (тот же смысл, что в цеховом
         * меню и в меню бюро).
         */
        model.addAttribute(
                "staffCount",
                canViewUnit ? staffService.countUnboundEmployees(scope) : 0L
        );
        model.addAttribute(
                "unitOperationCount",
                canViewUnit ? staffService.countUnitOperations(scope) : 0L
        );

        /*
         * Пункт «Забраковать» в цеховом меню.
         *
         * Граница та же, что у WorkshopViewAdvice: заявку оформляет тот,
         * у кого позиция числится в цеху, — руководитель цеха. Исполнителям
         * пункт не показывается — у них нет права на браковку. Совет
         * подключён только к /workshop/**, а этот раздел живёт отдельно,
         * поэтому без собственного признака меню на «Мои операции»
         * теряло браковку, и руководитель, переключившись с
         * «Сотрудников» сюда, не находил привычный пункт.
         */
        boolean isExecutor = user.getRole() != null
                && user.getRole().name().endsWith("_EXECUTOR");
        model.addAttribute(
                "canScrap",
                !isExecutor
                && staffService.unitKind(user)
                == WorkshopStaffService.UnitKind.WORKSHOP
        );

        /*
         * Пункт «Возврат на доработку» в цеховом меню.
         *
         * Граница та же, что у WorkshopViewAdvice: раздел открыт
         * руководителям подразделений. Иначе пункт меню скрывался
         * на «Мои операции», потому что WorkshopViewAdvice не
         * подключён к этому контроллеру.
         */
        boolean canRework = user.getRole() != null
                && user.getRole().name().endsWith("_MASTER");
        model.addAttribute("canRework", canRework);

        if (canRework) {
            model.addAttribute(
                    "reworkReturnCount",
                    reworkReturnService.countOpenReturns(user)
            );
        }

        model.addAttribute(
                "isSKGeneral",
                user.getRole() == ru.company.production.entity.Role.SK_GENERAL
        );

        /*
         * Пункты модуля бюро в меню его сотрудников: раздел рисует то же
         * боковое меню, что и модуль руководителя, и признак готовится
         * здесь — иначе и мастер, и контролёр бюро теряли бы на «Мои
         * операции» ссылки на партии своего бюро.
         *
         * Признак ставится обеим ролям бюро, а не только руководителю:
         * контролёр приходит в раздел из меню /input-control, где у него
         * «Обзор бюро», «Входной контроль», «Возврат» и «Изолятор», и без
         * тех же пунктов здесь его обратный путь обрывался — назад он
         * возвращался бы через чужое администрирование.
         */
        boolean bvkModule =
                user.getRole()
                        == ru.company.production.entity.Role.BVK_MASTER
                        || user.getRole()
                        == ru.company.production.entity.Role.BVK_EXECUTOR;

        model.addAttribute("bvkModule", bvkModule);

        if (bvkModule) {
            model.addAttribute(
                    "inWorkCount", inputControlService.countInWork()
            );
            model.addAttribute(
                    "returnCount", inputControlService.countReturns()
            );
        }

        /*
         * Пункты модуля БТК в меню его сотрудников: БТК не имеет
         * собственных реестров (аналогично /input-control для БВК),
         * но контролёры работают в том же интерфейсе «Мои операции»,
         * и признак нужен для корректного отображения бокового меню.
         */
        boolean btkModule =
                user.getRole()
                        == ru.company.production.entity.Role.BTK_MASTER
                        || user.getRole()
                        == ru.company.production.entity.Role.BTK_EXECUTOR;

        model.addAttribute("btkModule", btkModule);

        /*
         * Счётчик очереди отбраковки общий для двух бюро: цех присылает
         * заявку, а решает её тот, кто отвечает за качество. Без него
         * пункт «Отбраковка» на «Моих операциях» молчал бы о присланных
         * заявках, хотя в меню модуля они подписаны цифрой.
         */
        if (bvkModule || btkModule) {
            model.addAttribute(
                    "pendingDefectCount",
                    pendingDefectService.countPending()
            );
        }
        /*
         * Верхняя панель общего модуля подписывает пользователя по
         * карточке (ФИО и специальность), а не по логину, поэтому
         * учётная запись передаётся в модель — иначе в шапке вместо
         * «Иванов И.» оказался бы логин учётной записи.
         */
        model.addAttribute("currentUser", user);
        model.addAttribute("activePage", "my-operations");
        /*
         * Срок пробрасывается decorate, чтобы боковое меню и верхняя
         * панель видели periodFrom / periodTo и могли использовать их
         * (пока что только для сквозной видимости): шаблон layout
         * уже читает эти атрибуты из модели.
         */
        if (!model.containsAttribute("periodFrom")) {
            model.addAttribute("periodFrom", "");
            model.addAttribute("periodTo", "");
        }

        /*
         * Боковое меню раздел берёт у того модуля, в который роль входит
         * по входу в систему: у кладовщика это склад, и без складских
         * подписей и счётчиков он потерял бы свой модуль — меню показалось
         * бы цеховым, а ссылка «Обзор склада» осталась бы в меню цеха.
         *
         * Счётчики читаются только для складской роли: меню рисуется на
         * каждом экране, и два запроса ради цифр, которые исполнитель
         * цеха не увидит, стоили бы замедления ему.
         */
        if (ModuleRoutes.isWarehouse(user.getRole())) {
            model.addAttribute("warehouseModule", true);
            model.addAttribute(
                    "warehouseKind",
                    ModuleRoutes.warehouseKind(user.getRole())
            );
            model.addAttribute(
                    "pendingReceivingCount",
                    receivingService.countPending()
            );
            model.addAttribute(
                    "awaitingAcceptanceCount",
                    acceptanceService.countAwaiting()
            );
        } else {
            model.addAttribute("warehouseModule", false);
        }

        return view;
    }

    /**
     * Проведение экземпляра операции исполнителем.
     *
     * Форма отправляет {@code rowId} — идентификатор строки графика,
     * а не группы: позиция на десять изделий закрывается десятью
     * отдельными фактами. Кто именно проводит, берётся из учётной
     * записи — параметр пользователя в запросе открыл бы возможность
     * закрыть чужую работу.
     *
     * Проведение невозможно, если заказ покупателя приостановлен
     * (миграция V46): проверка выполняется до обращения к сервису, а
     * её текст возвращается в этот же список — исполнитель видит,
     * какой заказ стоит на паузе, а не безличную ошибку.
     *
     * Ошибка возвращается тем же списком с сообщением: страница одна,
     * и уходить с неё после неудачи незачем.
     */
    /**
     * Форма проведения экземпляра с отметкой контролируемых параметров.
     *
     * Открывается, когда у операции техпроцесса есть контролируемые
     * параметры: исполнитель обязан внести значение каждого, а
     * обязательное не может остаться пустым.
     */
    @GetMapping("/complete/{rowId}")
    public String completeForm(
            @PathVariable("rowId") Long rowId,
            @RequestParam(name = "mode", required = false) String mode,        
            @RequestParam(name = "expanded", required = false) String expanded,
            @RequestParam(name = "periodFrom", required = false) String periodFrom,
            @RequestParam(name = "periodTo", required = false) String periodTo,
            Authentication authentication,
            Model model,
            RedirectAttributes redirectAttributes
    ) {
        AppUser user = currentUser(authentication);
        List<ControlParamView> params;

        try {
            params = controlParamService.loadForRow(rowId);
        } catch (RuntimeException ex) {
            redirectError(redirectAttributes, ex);
            return redirectToList(mode, expanded, periodFrom, periodTo);
        }

        if (params.isEmpty()) {
            return redirectToList(mode, expanded, periodFrom, periodTo);
        }

        model.addAttribute("controlParams", params);
        model.addAttribute("rowId", rowId);
        model.addAttribute("completionForm", new ControlParamCompletionForm());

        /*
         * Режим прибора включает на форме поле ввода номера и кнопку
         * «Привязать»: у выпуска и заказа на ячейки экземпляр уже
         * подписан своей ячейкой из матрицы, и поле было бы лишним.
         */
        boolean deviceMode = controlParamService.isDeviceRow(rowId);

        model.addAttribute("deviceMode", deviceMode);

        /*
         * Сколько видов ещё не привязано — по этой цифре кнопка
         * проведения неактивна: прибор считают собранным только когда
         * в него вошёл номер каждого вида, заданного технологом.
         */
        model.addAttribute("pendingCellCount", deviceMode
                ? params.stream()
                        .filter(ControlParamView::isCellMode)
                        .filter(param -> !param.isCellBound())
                        .count()
                : 0L);

        /*
         * Блок привязки состава (V104–V107): у операции настройки
         * исполнитель вносит номера датчиков и прибора, и система
         * получает свой номер. Пустой блок — классификатор не задал
         * состав, и показывать нечего.
         */
        SystemBindingView binding = controlParamService.isBindingRow(rowId)
                ? controlParamService.bindingView(rowId)
                : new SystemBindingView(List.of(), null);

        model.addAttribute("binding", binding);

        /*
         * Привязка держит проведение так же, как ячейки прибора: пока
         * обязательный состав не внесён, изделием строки остаётся
         * датчик выпуска, и работу над ним закрывать нельзя.
         */
        model.addAttribute("pendingBindingCount", binding.pendingCount());

        /*
         * Режим возвращается на форму и обратно: закрытие последнего
         * экземпляра переносит группу в проведённую половину, и человек,
         * пришедший из групповых ЗНП, обязан попасть обратно в них, а не
         * в обычную половину, где его работы нет.
         */
        model.addAttribute("operationMode", viewMode(mode));
        model.addAttribute("expanded", expanded);
        /*
         * Срок возвращается на форму вместе с режимом: отказ обязан
         * вернуть человека в ту же неделю, из которой он открыл отметку.
         */
        model.addAttribute("periodFrom", blankToEmpty(periodFrom));
        model.addAttribute("periodTo", blankToEmpty(periodTo));

        return decorate(user, "my-operations/complete", model);
    }

    /**
     * Проведение экземпляра с отмеченными контролируемыми параметрами.
     *
     * Отметки приходят списком по индексу строки формы, поэтому
     * порядок может содержать пропуски: сервис сопоставляет значение
     * с параметром по его идентификатору, а не по позиции.
     */
    @PostMapping("/complete/{rowId}")
    public String completeWithControlParams(
            @PathVariable("rowId") Long rowId,
            @RequestParam(name = "mode", required = false) String mode,
            @RequestParam(name = "expanded", required = false) String expanded,
            @RequestParam(name = "periodFrom", required = false) String periodFrom,
            @RequestParam(name = "periodTo", required = false) String periodTo,
            @ModelAttribute("completionForm") ControlParamCompletionForm completionForm,
            Authentication authentication,
            RedirectAttributes redirectAttributes
    ) {
        AppUser user = currentUser(authentication);

        try {
            suspensionService.assertRowOperable(rowId);

            List<ControlParamValueForm> values = completionForm == null
                    ? List.of()
                    : completionForm.getValues();

            controlParamService.completeWithControlParams(rowId, user, values);
            closureService.onRowCompleted(rowId);
            closureService.onKittingRowCompleted(rowId);

            redirectAttributes.addFlashAttribute(
                    "successMessage",
                    "Экземпляр проведён"
            );
        } catch (RuntimeException ex) {
            redirectError(redirectAttributes, ex);
            return "redirect:" + completeFormUrl(rowId, mode, expanded, periodFrom, periodTo);
        }

        return redirectToList(mode, expanded, periodFrom, periodTo);
    }

    /**
     * Привязать ячейку к прибору экземпляра — кнопка «Привязать».
     *
     * Отдельный POST, а не часть проведения: исполнитель вносит номер
     * по одному виду и видит результат сразу, а проведение обязано
     * остаться закрытым, пока хоть один вид не привязан. Возврат —
     * та же форма, чтобы исполнитель не потерял остальные отметки.
     *
     * Проверки (номер в реестре, ячейка, состав этого ЗНП, совпадение
     * классификатора и занятость у других приборов заказа) держит
     * сервис; контроллер лишь передаёт причину отказа.
     */
    @PostMapping("/complete/{rowId}/bind-cell")
    public String bindCell(
            @PathVariable("rowId") Long rowId,
            @RequestParam(name = "linkId") Long linkId,
            @RequestParam(name = "cellNumber", required = false)
                    String cellNumber,
            @RequestParam(name = "mode", required = false) String mode,
            @RequestParam(name = "expanded", required = false) String expanded,
            @RequestParam(name = "periodFrom", required = false) String periodFrom,
            @RequestParam(name = "periodTo", required = false) String periodTo,
            Authentication authentication,
            RedirectAttributes redirectAttributes
    ) {
        AppUser user = currentUser(authentication);

        String formUrl = "redirect:"
                + completeFormUrl(rowId, mode, expanded, periodFrom, periodTo);

        try {
            suspensionService.assertRowOperable(rowId);

            String number = controlParamService.bindCell(
                    rowId, linkId, cellNumber, user);

            redirectAttributes.addFlashAttribute(
                    "successMessage",
                    "Ячейка " + number + " привязана к прибору"
            );
        } catch (RuntimeException ex) {
            redirectError(redirectAttributes, ex);
            return formUrl;
        }

        return formUrl;
    }

    /**
     * Привязать номер к системе экземпляра — кнопка «Привязать» блока
     * состава (V104–V107).
     *
     * Отдельный POST по той же причине, что и привязка ячейки: номер
     * вносится по одному, а проведение обязано остаться закрытым, пока
     * обязательный состав не внесён. Тип изделия определяет сам номер
     * — датчик это или прибор, — поэтому у формы одно поле и
     * исполнитель не может ошибиться родом.
     *
     * Проверки (номер в реестре, состав по классификатору, границы
     * количества, занятость в другом изделии) держит
     * {@link SystemBindingService}; контроллер передаёт причину отказа.
     */
    @PostMapping("/complete/{rowId}/bind-system")
    public String bindSystem(
            @PathVariable("rowId") Long rowId,
            @RequestParam(name = "number", required = false) String number,
            @RequestParam(name = "mode", required = false) String mode,
            @RequestParam(name = "expanded", required = false) String expanded,
            @RequestParam(name = "periodFrom", required = false) String periodFrom,
            @RequestParam(name = "periodTo", required = false) String periodTo,
            Authentication authentication,
            RedirectAttributes redirectAttributes
    ) {
        AppUser user = currentUser(authentication);

        String formUrl = "redirect:"
                + completeFormUrl(rowId, mode, expanded, periodFrom, periodTo);

        try {
            suspensionService.assertRowOperable(rowId);

            String systemNumber = controlParamService.bindSystem(
                    rowId, number, user);

            redirectAttributes.addFlashAttribute(
                    "successMessage",
                    "Система " + systemNumber + " собрана, номер внесён в состав"
            );
        } catch (RuntimeException ex) {
            redirectError(redirectAttributes, ex);
            return formUrl;
        }

        return formUrl;
    }

    /**
     * Отвязать номер от системы — кнопка «Отвязать» строки состава.
     *
     * Нужна ошибке ввода: без неё датчик остался бы числиться в
     * изделии и не вернулся бы на полку склада.
     */
    @PostMapping("/complete/{rowId}/unbind-system")
    public String unbindSystem(
            @PathVariable("rowId") Long rowId,
            @RequestParam(name = "number", required = false) String number,
            @RequestParam(name = "mode", required = false) String mode,
            @RequestParam(name = "expanded", required = false) String expanded,
            @RequestParam(name = "periodFrom", required = false) String periodFrom,
            @RequestParam(name = "periodTo", required = false) String periodTo,
            Authentication authentication,
            RedirectAttributes redirectAttributes
    ) {
        currentUser(authentication);

        String formUrl = "redirect:"
                + completeFormUrl(rowId, mode, expanded, periodFrom, periodTo);

        try {
            suspensionService.assertRowOperable(rowId);

            controlParamService.unbindSystemPart(rowId, number);

            redirectAttributes.addFlashAttribute(
                    "successMessage",
                    "Номер " + number + " отвязан от системы"
            );
        } catch (RuntimeException ex) {
            redirectError(redirectAttributes, ex);
            return formUrl;
        }

        return formUrl;
    }

    /* Сообщение об отказе проведения — тем же списком, откуда
     * исполнитель пришёл в форму. */
    private static void redirectError(
            RedirectAttributes redirectAttributes,
            RuntimeException ex
    ) {
        redirectAttributes.addFlashAttribute(
                "errorMessage",
                ex.getMessage() == null
                        ? "Не удалось провести экземпляр"
                        : ex.getMessage()
        );
    }

    /*
     * Адрес формы отметки с сохранённым режимом и сроком: отказ не
     * должен вырывать человека из его половины списка и из своей
     * недели, иначе после ошибки он увидел бы чужую половину и
     * потерял незакрытую работу из виду.
     */
    private static String completeFormUrl(
            Long rowId, String mode, String expanded,
            String periodFrom, String periodTo) {
        String view = viewMode(mode);

        StringBuilder url = new StringBuilder("/my-operations/complete/")
                .append(rowId);

        if (view != null && !REGULAR_MODE.equals(view)) {
            url.append("?mode=").append(view);
        }

        if (expanded != null && !expanded.isBlank()) {
            if (!url.toString().contains("?")) {
                url.append('?');
            } else {
                url.append('&');
            }

            url.append("expanded=").append(expanded.trim());
        }

        appendPeriod(url, periodFrom, periodTo);

        return url.toString();
    }

    @PostMapping("/complete")
    public String complete(
            @RequestParam("rowId") Long rowId,
            @RequestParam(name = "mode", required = false) String mode,
            @RequestParam(name = "expanded", required = false) String expanded,
            @RequestParam(name = "periodFrom", required = false) String periodFrom,
            @RequestParam(name = "periodTo", required = false) String periodTo,
            Authentication authentication,
            RedirectAttributes redirectAttributes
    ) {        AppUser user = currentUser(authentication);

        /*
         * Операция с контролируемыми параметрами проводится только
         * через форму отметки: прямая отправка из списка закрыла бы
         * работу, не зафиксировав ни одного значения, — а именно
         * значения и требует техпроцесс. Проверка держится на
         * сервере, потому что ссылка формы известна и без кнопки.
         */
        if (controlParamService.hasControlParams(rowId)) {
            return "redirect:" + completeFormUrl(rowId, mode, expanded, periodFrom, periodTo);
        }

        try {
            suspensionService.assertRowOperable(rowId);
            distributionService.completeRow(rowId, user);

            /*
             * Хук СГП выполняется после проведения: completeRow уже
             * записал дату факта, и закрытие видит актуальное состояние
             * графика. Для всех прочих подразделений вызов ничего не
             * делает.
             */
            closureService.onRowCompleted(rowId);

            /*
             * Закрытие ЗНП по комплектованиям: цех получает
             * комплектацию отдельно от склада, и заказ закрывается
             * только когда проведены все его комплектовочные строки.
             */
            closureService.onKittingRowCompleted(rowId);

            redirectAttributes.addFlashAttribute(
                    "successMessage",
                    "Экземпляр проведён"
            );
        } catch (RuntimeException ex) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage",
                    ex.getMessage() == null
                            ? "Не удалось провести экземпляр"
                            : ex.getMessage()
            );
        }

        /*
         * Возврат — в тот же режим: закрытие последнего экземпляра
         * переносит группу в проведённую половину, и исполнитель,
         * закрывавший работу из неё, обязан остаться там же.
         */
        return redirectToList(mode, expanded, periodFrom, periodTo);
    }

    /**
     * Массовое проведение всех экземпляров одной строки списка.
     *
     * Работает парой «операция + дата плана» — тем же ключом, которым
     * сервис собирает группу (см.
     * {@link WorkshopDistributionService#findMyGroupOperations}), и
     * состав экземпляров берёт из своего же списка, а не из формы:
     * проводиться могут только строки этого пользователя, поэтому
     * чужая или уже закрытая работа в запросе не появляется вовсе.
     *
     * Экземпляры операции с контролируемыми параметрами здесь
     * обходятся: их закрывает только форма отметки, и закрытие без
     * значений исказило бы данные техпроцесса. Их число возвращается
     * сообщением, чтобы неполный результат не выглядел отказом кнопки.
     *
     * Каждое проведение идёт своими проверками права, повторности,
     * зависности маршрута и приостановки заказа, поэтому частичный
     * успех возможен: сколько закрылось — столько и подписывается.
     */
    @PostMapping("/complete-group")
    public String completeGroup(
            @RequestParam("operationId") Long operationId,
            @RequestParam(name = "plannedDate", required = false) String plannedDate,
            @RequestParam(name = "mode", required = false) String mode,
            @RequestParam(name = "expanded", required = false) String expanded,
            @RequestParam(name = "periodFrom", required = false) String periodFrom,
            @RequestParam(name = "periodTo", required = false) String periodTo,
            Authentication authentication,
            RedirectAttributes redirectAttributes
    ) {
        AppUser user = currentUser(authentication);
        LocalDate date = parseDate(plannedDate);

        if (operationId == null || date == null) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage",
                    "Не удалось определить группу работ для проведения"
            );
            return redirectToList(mode, expanded, periodFrom, periodTo);
        }

        /*
         * Список берётся тем же сроком, что нарисован на странице:
         * состав экземпляров берут из подборa, и с горизонтом по
         * умолчанию группа, найденная человеком в своей неделе, сюда бы
         * не пришла — кнопка отчиталась бы «проводить нечего», хотя
         * работа на экране есть.
         */
        Period period = resolvePeriod(periodFrom, periodTo);
        boolean groupMode = GROUP_MODE.equals(viewMode(mode))
                || GROUP_COMPLETED_MODE.equals(viewMode(mode));
        List<AssignedOperationView> operations = groupMode
                ? distributionService.findMyGroupOperations(
                        user, period.from(), period.to())
                : distributionService.findMyOperations(
                        user, period.from(), period.to());

        AssignedOperationView group = operations.stream()
                .filter(op -> operationId.equals(op.operationId()))
                .filter(op -> date.equals(op.plannedDate()))
                .findFirst()
                .orElse(null);

        List<Long> rowIds = group == null
                ? List.of()
                : group.bulkCompletableRowIds();

        if (rowIds.isEmpty()) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage",
                    group != null && group.controlParamCount() > 0
                            ? "Провести сразу всю группу нельзя: операция требует "
                              + "отметки контролируемых параметров, проведите "
                              + "экземпляры по одному"
                            : "Проводить нечего: все экземпляры уже закрыты либо "
                              + "ждут предшествующую операцию"
            );
            return redirectToList(mode, expanded, periodFrom, periodTo);
        }

        int completed = 0;
        String failure = null;

        for (Long rowId : rowIds) {
            try {
                suspensionService.assertRowOperable(rowId);
                distributionService.completeRow(rowId, user);

                /*
                 * Хук СГП — как при единичном проведении: закрытие
                 * заказа-комплектующего смотрит актуальное состояние
                 * графика, поэтому вызывается после записи факта.
                 */
                closureService.onRowCompleted(rowId);
                closureService.onKittingRowCompleted(rowId);
                completed++;
            } catch (RuntimeException ex) {
                failure = ex.getMessage();
            }
        }

        if (completed > 0) {
            redirectAttributes.addFlashAttribute(
                    "successMessage",
                    "Проведено экземпляров: " + completed
                            + " из " + rowIds.size()
            );
        }

        if (completed < rowIds.size()) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage",
                    failure == null || failure.isBlank()
                            ? "Не все экземпляры проведены: часть ждёт "
                              + "предшествующую операцию или закрыта ранее"
                            : failure
            );
        }

        return redirectToList(mode, expanded, periodFrom, periodTo);
    }

    /**
     * Действие контроля БТК по выбранным экземплярам.
     *
     * Контролёр БТК отмечает чекбоксы нужных экземпляров и выбирает
     * действие: «В изолятор брака» или «Отправить на доработку».
     * Причина обязательна. Результат редиректит на тот же список
     * с сохранением режима и раскрытой группы.
     */
    @PostMapping("/control-action")
    public String controlAction(
            @RequestParam(name = "rowIds", required = false) List<Long> rowIds,
            @RequestParam(name = "action") String action,
            @RequestParam(name = "reason") String reason,
            @RequestParam(name = "mode", required = false) String mode,
            @RequestParam(name = "expanded", required = false) String expanded,
            @RequestParam(name = "periodFrom", required = false) String periodFrom,
            @RequestParam(name = "periodTo", required = false) String periodTo,
            Authentication authentication,
            RedirectAttributes redirectAttributes
    ) {
        AppUser user = currentUser(authentication);

        if (!controlReturnService.isControlStaff(user)) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage",
                    "Действие контроля доступно только сотрудникам БТК"
            );
            return redirectToList(mode, expanded, periodFrom, periodTo);
        }

        try {
            String message = switch (action) {
                case "REWORK" -> controlReturnService.sendToRework(rowIds, reason, user);
                case "QUARANTINE" -> controlReturnService.sendToQuarantine(rowIds, reason, user);
                /*
                 * Проведение отмеченных экземпляров. Причина здесь не
                 * требуется, поэтому ветка идёт до проверки причины, а
                 * сама форма различает действия названием кнопки.
                 *
                 * Экземпляры операции с контролируемыми параметрами
                 * обходятся: их закрывает только форма отметки, и
                 * закрытие без значений исказило бы данные техпроцесса.
                 * Их число возвращается сообщением, чтобы неполный
                 * результат не выглядел отказом кнопки.
                 *
                 * Каждое проведение идёт своими проверками права,
                 * повторности, зависности маршрута и приостановки
                 * заказа, поэтому частичный успех возможен.
                 */
                case "COMPLETE" -> {
                    List<Long> distinctIds = rowIds == null
                            ? List.of()
                            : rowIds.stream().distinct().toList();

                    if (distinctIds.isEmpty()) {
                        throw new IllegalArgumentException(
                                "Отметьте экземпляры, которые нужно провести");
                    }

                    int completedCount = 0;
                    int skipped = 0;
                    String failure = null;

                    for (Long id : distinctIds) {
                        if (controlParamService.hasControlParams(id)) {
                            skipped++;
                            continue;
                        }

                        try {
                            suspensionService.assertRowOperable(id);
                            distributionService.completeRow(id, user);

                            /*
                             * Хук СГП после проведения: completeRow уже
                             * записал дату факта, и закрытие видит
                             * актуальное состояние графика.
                             */
                            closureService.onRowCompleted(id);
                            closureService.onKittingRowCompleted(id);
                            completedCount++;
                        } catch (RuntimeException ex) {
                            /*
                             * Отмеченные строки неравноценны: часть
                             * могла закрыться раньше или ждать
                             * предшественника. Первая же ошибка не
                             * имеет права обрывать проведение
                             * остальных — иначе человек увидел бы
                             * частично закрытую группу без шанса
                             * закрыть её повторно тем же нажатием.
                             */
                            failure = ex.getMessage();
                        }
                    }

                    if (completedCount == 0 && skipped == 0) {
                        /*
                         * Ни одного проведения — это отказ кнопки, а
                         * не её частичный успех: зелёное сообщение
                         * «проведено 0 из 3» прочитывается как
                         * сработавшее действие, и контролёр не
                         * заметит, что работа осталась открытой.
                         */
                        throw new IllegalArgumentException(
                                failure == null || failure.isBlank()
                                        ? "Не удалось провести ни один экземпляр"
                                        : failure);
                    }

                    yield "Проведено: " + completedCount + " из "
                            + distinctIds.size()
                            + (skipped > 0 ? "; пропущено с контролируемыми "
                            + "параметрами: " + skipped : "")
                            + (completedCount < distinctIds.size() - skipped
                            ? "; не проведено: "
                            + (distinctIds.size() - skipped - completedCount)
                            + (failure == null || failure.isBlank()
                            ? "" : " — " + failure) : "");
                }
                default -> throw new IllegalArgumentException(
                        "Неизвестное действие: " + action);
            };

            redirectAttributes.addFlashAttribute("successMessage", message);
        } catch (RuntimeException ex) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage",
                    ex.getMessage() == null
                            ? "Не удалось выполнить действие"
                            : ex.getMessage()
            );
        }

        return redirectToList(mode, expanded, periodFrom, periodTo);
    }

    /**
     * Адрес списка с сохранёнными режимом, раскрытой группой и сроком.
     *
     * Ключ группы кладётся в запрос только непустым: пустой параметр
     * вернул бы на страницу `expanded=`, и адрес закрывавшей группу
     * группы отличался бы от адреса той же группы, свёрнутой вручную,
     * — при закладках и «назад» это заметная мелочь, а при сравнении
     * адресов в тестах — источник ложных отличий.
     *
     * Срок возвращается тем же текстом, что пришёл в форму: человек,
     * сузивший список до недели, после проведения обязан остаться в
     * своей неделе, а не получить снова горизонт на две.
     */
    private static String redirectToList(
            String mode, String expanded, String periodFrom, String periodTo) {
        String view = viewMode(mode);
        String key = expanded == null ? "" : expanded.trim();

        StringBuilder url = new StringBuilder("redirect:/my-operations?");
        boolean plain = REGULAR_MODE.equals(view);

        if (!plain) {
            url.append("mode=").append(view);
        }

        if (!key.isEmpty()) {
            if (!plain) {
                url.append('&');
            }

            url.append("expanded=").append(key);
        }

        appendPeriod(url, periodFrom, periodTo);

        /*
         * Обычная половина без раскрытой группы и без фильтра — тот же
         * адрес, что и до появления признака: пустой «?mode=regular»
         * ломал бы закладки и сравнение редиректов.
         */
        return plain && key.isEmpty() && url.indexOf("?") == url.length() - 1
                ? "redirect:/my-operations"
                : url.toString();
    }

    /**
     * Режим из параметра адреса.
     *
     * Пустое или неизвестное значение — обычная половина закреплённых
     * работ: та же граница по умолчанию, что была у раздела до появления
     * проведённых половин, поэтому старая закладка не ведёт в пустой
     * список.
     */
    private static String viewMode(String mode) {
        String value = safeMode(mode);

        if (GROUP_MODE.equalsIgnoreCase(value)) {
            return GROUP_MODE;
        }

        if (COMPLETED_MODE.equalsIgnoreCase(value)) {
            return COMPLETED_MODE;
        }

        if (GROUP_COMPLETED_MODE.equalsIgnoreCase(value)) {
            return GROUP_COMPLETED_MODE;
        }

        return REGULAR_MODE;
    }

    /** Дата плана из параметра формы; пустое или нечитаемое значение — null. */
    private static LocalDate parseDate(String value) {

        if (value == null || value.isBlank()) {
            return null;
        }

        try {
            return LocalDate.parse(value.trim());
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    /**
     * Срок показа работ: границы, которыми пользовались на странице.
     *
     * Панель срока задается двумя датами, и любую из них можно оставить
     * пустой: тогда вторую дополняет горизонт по умолчанию. Нормализация
     * нужна обоим получателям — подбору работ и массовому проведению,
     * которое ищет группу в том же списке, что человек видит на
     * экране.
     */
    private record Period(LocalDate from, LocalDate to) {
    }

    /**
     * Срок из параметров адреса; пустой адрес — привычный горизонт от
     * сегодняшнего дня.
     */
    private static Period resolvePeriod(String periodFrom, String periodTo) {

        LocalDate from = parseDate(periodFrom);
        LocalDate to = parseDate(periodTo);

        if (from == null && to == null) {
            LocalDate today = LocalDate.now();
            return new Period(today, today.plusDays(HORIZON_DAYS));
        }

        if (from == null) {
            from = to.minusDays(HORIZON_DAYS);
        }

        if (to == null) {
            to = from.plusDays(HORIZON_DAYS);
        }

        return new Period(from, to);
    }

    /**
     * Дописывает в адрес заданный пользователем срок.
     *
     * Параметры кладутся как пришли и только непустыми: адрес без
     * фильтра обязан остаться прежним «/my-operations», иначе закладки и
     * сравнение редиректов разошлись бы, а дополнять пустую границу
     * здесь нечем — это делает {@link #resolvePeriod} при подборе.
     */
    private static void appendPeriod(StringBuilder url, String periodFrom,
            String periodTo) {

        for (String pair : new String[] {"periodFrom=" + blankToEmpty(periodFrom),
                "periodTo=" + blankToEmpty(periodTo)}) {

            if (pair.endsWith("=")) {
                continue;
            }

            url.append(url.indexOf("?") < 0 ? '?' : '&').append(pair);
        }
    }

    private static String blankToEmpty(String value) {
        return value == null || value.isBlank() ? "" : value.trim();
    }

    /**
     * Форма комплектования ремонтного ЗНП.
     *
     * Открывается строкой ЗНП из меню «Моих операций»: вид заказа
     * определяет, что именно покажется — перечень ячеек или перечень
     * подсборок, и фильтр подставляется по нему (см.
     * {@link RepairKittingOperationService#findCandidateCells}).
     *
     * Фильтр тот же, что на странице «Изолятор брака» (разновидность,
     * классификатор, причина), и принимается теми же именами
     * параметров: человек, привыкший искать ячейку в изоляторе, должен
     * уметь сделать то же здесь, не разбираясь в новых параметрах.
     *
     * Граница — в сервисе: заказ обязан быть ремонтным и в работе, а
     * право проводить проверяется по привязке операции, потому что
     * /my-operations/** открыт всем аутентифицированным и адрес сам по
     * себе бюро от цеха не отличает.
     */
    @GetMapping("/repair-kitting/{znpId}")
    public String repairKitting(
            @PathVariable("znpId") Long znpId,
            @RequestParam(name = "kind", required = false) String kind,
            @RequestParam(name = "classifierId", required = false) Long classifierId,
            @RequestParam(name = "reasonId", required = false) Long reasonId,
            Authentication authentication,
            Model model
    ) {
        AppUser user = currentUser(authentication);
        QuarantineFilter filter = new QuarantineFilter(
                parseKind(kind), classifierId, reasonId
        );

        model.addAttribute("znp", repairKittingService.findOrderView(znpId));
        model.addAttribute(
                "cells",
                repairKittingService.findCandidateCells(znpId, filter)
        );
        model.addAttribute("items", repairKittingService.findItems(znpId));
        model.addAttribute(
                "classifierOptions",
                repairKittingService.findClassifierOptions()
        );
        model.addAttribute(
                "reasonGroups",
                repairKittingService.findReasonGroups()
        );
        model.addAttribute("kinds", QuarantineCellKind.values());
        model.addAttribute("filterKind", filter.kind());
        model.addAttribute("filterClassifierId", filter.classifierId());
        model.addAttribute("filterReasonId", filter.reasonId());
        model.addAttribute("searchApplied", filter.isFiltered());
        model.addAttribute("znpId", znpId);

        return decorate(user, "my-operations/repair-kitting", model);
    }

    /**
     * Проведение отмеченных ячеек по комплектовочной операции заказа.
     *
     * Форма присылает полный номер ячейки, а не её идентификатор:
     * изолятор оперирует номерами (у части из них экземпляра в реестре
     * нет), и номер — единственное, что одинаково описывает ячейку в
     * изоляторе, в составе заказа и в журнале перемещений.
     *
     * Успех и отказ возвращаются на ту же страницу сообщением: человек
     * должен увидеть обновлённый состав и остаток «Готово X из Y», а не
     * уходить в пустой список.
     */
    @PostMapping("/repair-kitting/{znpId}/kit")
    public String kit(
            @PathVariable("znpId") Long znpId,
            @RequestParam(name = "cell", required = false) List<String> cells,
            @RequestParam(name = "kind", required = false) String kind,
            @RequestParam(name = "classifierId", required = false) Long classifierId,
            @RequestParam(name = "reasonId", required = false) Long reasonId,
            Authentication authentication,
            RedirectAttributes redirectAttributes
    ) {
        AppUser user = currentUser(authentication);
        /*
         * Адрес возврата: по умолчанию — та же форма с сохранённым
         * отбором, чтобы частичная проводка не роняла человека из
         * работы. Набор заказа целиком меняет цель перехода — проводить
         * больше нечего, и человек обязан попасть в перечень бюро, где
         * заказ остался видимым как «Скомплектовано».
         */
        String redirectTo = null;

        try {
            RepairKittingOperationService.KittingResult result =
                    repairKittingService.kit(znpId, cells, user);

            redirectAttributes.addFlashAttribute("successMessage", result.message());

            if (result.completed() && result.listUrl() != null) {
                redirectTo = result.listUrl();
            }
        } catch (RuntimeException ex) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage",
                    ex.getMessage() == null
                            ? "Не удалось провести комплектование"
                            : ex.getMessage()
            );
        }

        if (redirectTo != null) {
            return "redirect:" + redirectTo;
        }

        return "redirect:" + repairKittingUrl(znpId, new QuarantineFilter(
                parseKind(kind), classifierId, reasonId
        ));
    }

    /**
     * Адрес формы с сохранённым отбором.
     *
     * После проведения фильтр обязан остаться заданным: иначе
     * исполнитель, искавший ячейки по причине брака, потерял бы отбор
     * ровно в тот момент, когда хочет провести следующие.
     */
    private static String repairKittingUrl(Long znpId, QuarantineFilter filter) {

        StringBuilder url = new StringBuilder("/my-operations/repair-kitting/")
                .append(znpId);
        char glue = '?';

        if (filter.kind() != null) {
            url.append(glue).append("kind=").append(filter.kind().name());
            glue = '&';
        }

        if (filter.classifierId() != null) {
            url.append(glue).append("classifierId=").append(filter.classifierId());
            glue = '&';
        }

        if (filter.reasonId() != null) {
            url.append(glue).append("reasonId=").append(filter.reasonId());
        }

        return url.toString();
    }

    /** Разновидность из параметра; пустое или неизвестное значение — «все». */
    private static QuarantineCellKind parseKind(String value) {

        if (value == null || value.isBlank()) {
            return null;
        }

        try {
            return QuarantineCellKind.valueOf(value.trim().toUpperCase());
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    /** Режим из параметра; пустое или неизвестное значение — обычная половина. */
    private static String safeMode(String mode) {
        return mode == null ? "" : mode.trim();
    }

    /**
     * Фамилия и инициалы: подписывает и руководителя, и исполнителя
     * одинаково — тот же формат, что в списках подразделения.
     */
    private static String displayName(AppUser user) {
        String name = WorkshopStaffService.displayName(user);

        return name == null || name.isBlank() ? "Пользователь" : name;
    }

    /*
     * Подразделение и роль нужны для границы списка, поэтому связи
     * учётной записи загружаются вместе с ней.
     */
    private AppUser currentUser(Authentication authentication) {
        return userRepository
                .findWithUnitsByUsernameIgnoreCase(authentication.getName())
                .orElseThrow(() -> new IllegalStateException(
                        "Учётная запись пользователя не найдена"
                ));
    }
}