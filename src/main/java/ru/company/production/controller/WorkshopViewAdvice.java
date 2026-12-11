package ru.company.production.controller;

import lombok.RequiredArgsConstructor;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ModelAttribute;
import ru.company.production.entity.AppUser;
import ru.company.production.entity.Role;
import ru.company.production.repository.UserRepository;
import ru.company.production.service.InputControlComponentService;
import ru.company.production.service.InputControlService;
import ru.company.production.service.PendingDefectService;
import ru.company.production.service.RepairKittingService;
import ru.company.production.service.ReworkReturnService;
import ru.company.production.service.WorkshopStaffService;
import ru.company.production.service.WorkshopUnitOperationsService;

import java.util.List;

/**
 * Данные текущего руководителя подразделения для всех страниц модуля:
 * верхняя панель, боковое меню и граница подразделения
 * (workshopUnitId).
 *
 * Модуль общий для цехов, складов и бюро входного контроля, поэтому
 * вместе с названием подразделения в модель попадают {@code unitWord} и
 * {@code moduleTitle} — подписи страниц без них говорили бы «цех» над
 * списком склада.
 */
@ControllerAdvice(
        assignableTypes = {
                WorkshopStaffController.class,
                WorkshopCalendarController.class,
                WorkshopUnitOperationsController.class,
                WorkshopDistributionController.class,
                /*
                 * Форма браковки рисуется внутри цехового модуля: у неё
                 * то же боковое меню и та же верхняя панель, поэтому
                 * подписи рода подразделения и его граница нужны и здесь.
                 */
                WorkshopScrapController.class,
                /*
                 * Раздел распределения групповых заказов рисует то же
                 * боковое меню и ту же верхнюю панель, поэтому ему
                 * нужны те же подписи рода подразделения и граница
                 * подразделения: без них страница потеряла бы и
                 * наименование цеха в шапке, и workshopUnitId, по
                 * которому панель срока вообще показывается.
                 */
                GroupZnpDistributionController.class,
                /*
                 * Интерфейс исполнителя цеха рисует то же боковое меню
                 * подразделения, поэтому ему нужны те же подписи рода
                 * подразделения и признак полного модуля: без них
                 * fullModule остался бы неопределён, и меню показало бы
                 * исполнителю пункты (сотрудники, операции, календарь),
                 * закрытые перед его ролью в SecurityConfig.
                 *
                 * Контроллер бюро входного контроля сюда не включён
                 * намеренно: у него собственный InputControlViewAdvice,
                 * и два совета на одном контроллере перезаписывали бы
                 * currentUser в непредсказуемом порядке. Контекст
                 * руководителя бюро доносит сам InputControlViewAdvice.
                 *
                 * Контроллер службы качества сюда не включён намеренно:
                 * у него собственный QualityViewAdvice, и два совета на
                 * одном контроллере перезаписывали бы currentUser и
                 * счётчики в непредсказуемом порядке.
                 */
                WorkshopExecutorController.class,
                /*
                 * Раздел «Возврат на доработку» рисует то же боковое
                 * меню и ту же верхнюю панель, что и остальные экраны
                 * модуля: подписи рода подразделения и его граница
                 * нужны и здесь.
                 */
                ReworkReturnController.class,
                /*
                 * Статистика производительности и работа без плана
                 * рисуют то же боковое меню и ту же верхнюю панель:
                 * подписи рода подразделения и его граница нужны
                 * и здесь.
                 */
                WorkshopProductivityController.class,
                WorkWithoutPlanController.class
        }
)
@RequiredArgsConstructor
public class WorkshopViewAdvice {

    private final UserRepository userRepository;
    private final WorkshopStaffService staffService;
    private final InputControlService inputControlService;
    private final InputControlComponentService componentJournalService;
    private final PendingDefectService pendingDefectService;
    private final ReworkReturnService reworkReturnService;
    private final RepairKittingService repairKittingService;
    private final WorkshopUnitOperationsService unitOperationsService;

    @ModelAttribute
    public void addWorkshopContext(
            Authentication authentication,
            Model model
    ) {
        model.addAttribute("userDisplayName", "Пользователь");
        model.addAttribute("userPosition", "Должность не указана");

        /*
         * Подпись рода подразделения задаётся до проверки аутентификации:
         * шаблоны берут её в заголовках бокового меню, и отсутствие
         * атрибута оборвалось бы ошибкой Thymeleaf на анонимном запросе.
         */
        model.addAttribute(
                "unitWord",
                WorkshopStaffService.UnitKind.WORKSHOP.getWord()
        );
        model.addAttribute(
                "unitGenitive",
                WorkshopStaffService.UnitKind.WORKSHOP.getGenitive()
        );
        model.addAttribute(
                "moduleTitle",
                WorkshopStaffService.UnitKind.WORKSHOP.getModuleTitle()
        );

        /*
         * Признак и счётчик возврата на доработку проставляются до
         * проверки аутентификации: пункт меню обращается к ним в th:if,
         * и отсутствие атрибута на анонимном запросе обернулось бы
         * ошибкой Thymeleaf.
         */
        model.addAttribute("canRework", false);
        model.addAttribute("reworkReturnCount", 0L);

        /*
         * Счётчик комплектования на ремонт проставляется до проверки
         * аутентификации по той же причине: пункт меню БТК обращается к
         * нему в th:if.
         */
        model.addAttribute("btkRepairKittingCount", 0L);

        /*
         * Признак мастера бюро: по нему шаблоны этого модуля (сотрудники,
         * календарь) выбирают панель бюро вместо цеховой. Значение
         * проставляется и до проверки аутентификации — шаблоны обращаются
         * к нему в th:if.
         */
        model.addAttribute("isBvkMaster", false);

        /*
         * Пункты склада готовой продукции в цеховом меню. Значение
         * задаётся до проверки аутентификации: меню обращается к нему
         * в th:if.
         */
        model.addAttribute("sgpModule", false);

        if (authentication == null
                || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            return;
        }

        /*
         * Подразделение и служба читаются у руководителя сразу после
         * запроса: open-in-view отключён, и без EntityGraph обращение к
         * lazy-связи у detached-объекта заканчивалось бы
         * LazyInitializationException на каждой странице модуля.
         */
        AppUser supervisor = userRepository
                .findWithUnitsByUsernameIgnoreCase(authentication.getName())
                .orElse(null);

        if (supervisor == null) {
            return;
        }

        model.addAttribute("currentUser", supervisor);

        model.addAttribute(
                "userDisplayName",
                WorkshopStaffService.displayName(supervisor)
        );

        String specialty = supervisor.getSpecialty();

        model.addAttribute(
                "userPosition",
                specialty == null || specialty.isBlank()
                        ? "Должность не указана"
                        : specialty
        );

        Long unitId = staffService.workshopUnitId(supervisor);

        WorkshopStaffService.UnitKind unitKind =
                staffService.unitKind(supervisor);

        model.addAttribute("workshopUnitId", unitId);
        /*
         * Подпись границы: для мастера цеха это его подразделение, для
         * руководителя службы — наименование службы. Разница заметна
         * только у службы: её карточка учётной записи подразделение не
         * указывает, и обычное имя подразделения дало бы в заголовке
         * «Подразделение не назначено».
         */
        model.addAttribute(
                "workshopName",
                staffService.scopeName(supervisor)
        );
        model.addAttribute("unitWord", unitKind.getWord());
        model.addAttribute("unitGenitive", unitKind.getGenitive());
        model.addAttribute("moduleTitle", unitKind.getModuleTitle());
        /*
         * Полный ли это цеховой модуль: технолог, диспетчер и служба
         * качества заходят в это же меню ради распределения работ, но
         * сотрудники, операции подразделения и календарь перед их ролью
         * закрыты, и пункт в меню был бы приглашением на 403.
         */
        model.addAttribute("fullModule", staffService.hasFullModule(supervisor));
        model.addAttribute("canViewUnit", staffService.canViewUnit(supervisor));

        /*
         * Признак интерфейса службы качества: для СК цеховая обёртка
         * «ломает» визуал — бордовая палитра и шрифты конфликтуют с
         * цеховыми стилями. Когда пользователь — СК, шаблоны
         * (статьи, операции, календарь) должны рисовать quality-обёртку
         * вместо workshop-обёртки.
         */
        model.addAttribute("isSKGeneral",
                supervisor.getRole() == ru.company.production.entity.Role.SK_GENERAL
        );

        /*
         * Модуль руководителя бюро входного контроля рисует поверх
         * цехового меню пункты самого бюро (обзор, входной контроль,
         * возврат, изолятор): его подчинённые работают в /input-control,
         * и без этих ссылок руководителю пришлось бы искать работу
         * бюро в чужом адресе. Счётчики читаются только для бюро —
         * цеху они не видны, а меню рисуется на каждом экране.
         */
        boolean bvkModule =
                supervisor.getRole()
                        == ru.company.production.entity.Role.BVK_MASTER;

        /*
         * Пункт «Отбраковка» нужен и руководителю БТК, и контролёру:
         * заявку цеха решает тот, кто проводит её по журналу, а это
         * исполнитель бюро. Руководитель читает очередь, чтобы видеть
         * работу подчинённого, поэтому признак общий для обеих ролей.
         */
        boolean btkModule =
                supervisor.getRole()
                        == ru.company.production.entity.Role.BTK_MASTER
                        || supervisor.getRole()
                        == ru.company.production.entity.Role.BTK_EXECUTOR;

        model.addAttribute("bvkModule", bvkModule);
        model.addAttribute("btkModule", btkModule);

        /*
         * Склад готовой продукции ведёт подразделение в цеховом
         * модуле, но его работа — позиции СГП, выдача в состав ЗП и
         * выдача прибора под систему. Без этих пунктов руководителю
         * пришлось бы искать складской раздел в чужом адресе; ссылки
         * ведут в тот же /warehouse/sgp/**, что и меню исполнителя.
         */
        model.addAttribute(
                "sgpModule",
                supervisor.getRole() == Role.SGP_MASTER
        );

        /*
         * Право браковать ячейку — у руководителя цеха: заявку
         * оформляет тот, у кого ячейка лежит на столе, то есть мастер
         * производственного цеха. Склад и бюро ячейку не получают в
         * работу, и пункт привёл бы их к форме, которая всегда
         * отказывает: ячейка склада в цеху не числится. Исполнителям
         * цеха пункт не показывается — у них нет права на браковку.
         */
        boolean isExecutor = supervisor.getRole() != null
                && supervisor.getRole().name().endsWith("_EXECUTOR");
        boolean canScrap = !isExecutor
                && staffService.unitKind(supervisor)
                == WorkshopStaffService.UnitKind.WORKSHOP;

        model.addAttribute("canScrap", canScrap);

        if (bvkModule) {
            /*
             * Мастер бюро работает в двух адресах: его люди, календарь и
             * очередь работ живут здесь, а партии — в /input-control.
             * Цеховая панель ему не нужна ни там, ни здесь: меню бюро
             * уже содержит и руководящие пункты, и реестры, поэтому
             * страницы сотрудников и календаря рисуют панель бюро (по
             * признаку isBvkMaster в самих шаблонах).
             *
             * Счётчики бюро при этом считает этот совет: меню бюро
             * рисуется на цеховом адресе, а InputControlViewAdvice к
             * цеховым контроллерам не подключён — два совета на одном
             * контроллере перезаписывали бы currentUser.
             */
            model.addAttribute("isBvkMaster", true);

            model.addAttribute(
                    "awaitingControlCount",
                    inputControlService.countAwaiting()
            );
            model.addAttribute(
                    "inWorkCount", inputControlService.countInWork()
            );
            model.addAttribute(
                    "returnCount", inputControlService.countReturns()
            );
            model.addAttribute(
                    "componentJournalCount",
                    componentJournalService.countUnprocessedImported()
            );
            model.addAttribute(
                    "repairKittingCount",
                    repairKittingService.countRepairKittingOrders()
            );
        }

        /*
         * Очередь отбраковки общая для двух бюро: цех присылает заявку,
         * а решает её тот, кто отвечает за качество, — и БВК, и БТК.
         * Счётчик поэтому читается для обоих, иначе бюро не увидело бы
         * присланных заявок до перехода в раздел.
         */
        if (bvkModule || btkModule) {
            model.addAttribute(
                    "pendingDefectCount", pendingDefectService.countPending()
            );
        }

        /*
         * Счётчик комплектования на ремонт нужен только БТК: у бюро
         * технического контроля своя очередь ремонтных ЗНП (узел
         * техпроцесса относится к БТК), и цифра обязана совпадать с
         * реестром по адресу /technical-control/repair-kitting. Заказы
         * бюро входного контроля в неё не входят.
         */
        if (btkModule) {
            model.addAttribute(
                    "btkRepairKittingCount",
                    repairKittingService.countBtkRepairKittingOrders()
            );
        }

        /*
         * Раздел «Возврат на доработку» открыт руководителям
         * подразделений: переделку назначает тот, кто распределяет
         * работу, — исполнитель выбирает операции только у себя.
         * Тот же признак держит и право на адрес (см. SecurityConfig),
         * поэтому меню и доступ не расходятся.
         */
        boolean canRework = supervisor.getRole() != null
                && supervisor.getRole().name().endsWith("_MASTER");

        model.addAttribute("canRework", canRework);

        /*
         * Счётчик открытых возвратов на доработку — изделия, возвращённые
         * с контроля, которые этот цех вообще выполняет. Лёгкий запрос:
         * пункт меню рисуется на каждом экране модуля.
         */
        if (canRework) {
            model.addAttribute(
                    "reworkReturnCount",
                    reworkReturnService.countOpenReturns(supervisor)
            );
        }

        /*
         * Счётчики нужны только пунктам полного модуля. Руководителю
         * вне цеха эти пункты не показываются, и два запроса ради них
         * были бы потерянными, поэтому считать их будем только там,
         * где они попадут в меню.
         *
         * Считаются по границе подразделений, а не по одному: у
         * руководителя службы качества сотрудники и операции лежат в
         * двух подразделениях, и цифра по одному выглядела бы неверной.
         */
        boolean canViewUnit = staffService.canViewUnit(supervisor);
        List<Long> scope = canViewUnit
                ? staffService.unitScope(supervisor)
                : List.of();

        /*
         * Цифра у пункта «Сотрудники» — те, за кем не закреплено ни
         * операции, ни рабочего места: это работа руководителя, а не
         * штатная численность. Посаженный на операцию сотрудник цифрой
         * не светится, и ноль у пункта означает «всё закреплено».
         */
        model.addAttribute("staffCount",
                canViewUnit ? staffService.countUnboundEmployees(scope) : 0L
        );
        model.addAttribute(
                "unitOperationCount",
                canViewUnit ? staffService.countUnitOperations(scope) : 0L
        );

        /*
         * Операции действующих маршрутов подразделения, закреплённые ни
         * за одним сотрудником, — предупреждение в шапке модуля.
         *
         * Такую работу не увидит ни один исполнитель: в «Мои операции»
         * она не попадает, пока руководитель не закрепит человека, и
         * без напоминания простоит в плане до срыва срока.
         *
         * Считается не для всех ролей модуля. Бюро входного контроля и
         * склады берут работу из общего перечня подразделения, а не из
         * личного закрепления, и для них «операция без исполнителя» —
         * рабочий порядок, а не нарушение (см.
         * WorkshopUnitOperationsService#warnsOnUnassigned).
         */
        boolean warnUnassigned = canViewUnit
                && WorkshopUnitOperationsService
                        .warnsOnUnassigned(supervisor.getRole());

        model.addAttribute(
                "unassignedOperationCount",
                warnUnassigned
                        ? unitOperationsService
                                .countUnassignedOperations(supervisor)
                        : 0L
        );
    }
}