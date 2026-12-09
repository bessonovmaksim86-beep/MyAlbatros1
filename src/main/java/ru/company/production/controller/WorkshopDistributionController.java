package ru.company.production.controller;

import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import ru.company.production.dto.ExecutorDayLoad;
import ru.company.production.dto.OperationDistributionView;
import ru.company.production.entity.AppUser;
import ru.company.production.repository.UserRepository;
import ru.company.production.service.WorkshopDistributionService;
import ru.company.production.service.WorkshopStaffService;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Руководитель подразделения: распределение работ по исполнителям.
 *
 * Раздел показывает операции заказов покупателя, запланированные
 * планировщиком на подразделение руководителя, но ещё не закреплённые
 * за людьми. Единица показа — изделие («заказ + позиция»), а внутри
 * изделия операции идут списком: мастер закрепляет работу над
 * конкретным датчиком и решает по каждой операции отдельно, поэтому
 * группового назначения на весь день или на всё изделие здесь нет.
 *
 * Структура экрана двухуровневая: список изделий, раскрытие изделия
 * показывает его операции, а в каждой операции — сотрудников
 * подразделения, способных её выполнить (с загрузкой за этот день), и
 * кнопку «Назначить». Операции получения комплектации здесь не
 * распределяются — это личные работы руководителя, они видны в
 * «Мои операции».
 *
 * Границы те же, что у остальных разделов модуля: подразделение
 * берётся из учётной записи руководителя, а не из параметров запроса,
 * поэтому мастер одного цеха не распределит работы чужого.
 *
 * Интервал дат: periodFrom / periodTo. Если оба пустые —
 * дефолт: от сегодня до последней плановой даты работ подразделения,
 * чтобы при открытии было видно ВСЕ работы, а не только успевающие за
 * две недели. Параметр weeks сохранён для совместимости: если
 * periodFrom / periodTo не заданы, вычисляем интервал из weeks.
 */
@Controller
@RequestMapping("/workshop/distribution")
@RequiredArgsConstructor
public class WorkshopDistributionController {

    /**
     * Минимальный срок по умолчанию, если у подразделения работ вовсе
     * нет: пустая страница обязана иметь осмысленный период в шапке.
     */
    private static final int DEFAULT_PERIOD_DAYS = 14;

    /*
     * Режимы переключателя раздела.
     *
     * Очередь и закреплённые работы живут на одном адресе с параметром,
     * а не на двух: это половины одного раздела, и переход между ними не
     * должен выглядеть как уход из него. Закреплённые дополнительно
     * разделяются по основанию строки — у обычного ЗНП датчик подписан
     * серийным номером выпуска, у группового номером ячейки.
     *
     * Выполненные работы — те же два основания, но разрез по ФАКТУ:
     * строка закрыта операцией исполнителя, и у неё есть дата
     * проведения. План и факт держатся раздельно, потому что вместе они
     * прячут и срыв срока, и досрочно освобождённый день.
     */
    private static final String QUEUE_MODE = "queue";

    /** Закреплённые работы обычного основания. */
    private static final String ASSIGNED_MODE = "assigned";

    /** Закреплённые работы группового основания. */
    private static final String ASSIGNED_GROUP_MODE = "assigned-group";

    /** Выполненные работы обычного основания. */
    private static final String COMPLETED_MODE = "completed";

    /** Выполненные работы группового основания. */
    private static final String COMPLETED_GROUP_MODE = "completed-group";

    private static final DateTimeFormatter RU_DATE =
            DateTimeFormatter.ofPattern("dd.MM.yyyy");

    private final WorkshopDistributionService distributionService;
    private final WorkshopStaffService staffService;
    private final UserRepository userRepository;

    /**
     * Очередь распределения и уже закреплённые работы подразделения —
     * оба списка сгруппированы по изделию (заказ + позиция).
     *
     * Режим задаётся параметром {@code mode}: пустой или «regular» —
     * очередь распределения, «assigned» и «assigned-group» — закреплённые
     * работы обычного и группового основания, «completed» и
     * «completed-group» — выполненные. Разделение сделано переключателем,
     * а не двумя блоками на одном экране: закреплённая работа мастеру уже
     * не интересна в очереди — он её распределил, и она только мешала
     * читать остаток.
     *
     * Период по умолчанию обязан показать все работы подразделения, а не
     * две недели: конец срока берётся от последней плановой даты. Раз
     * мастер открыл страницу без дат, он хочет увидеть картину целиком;
     * сузить срок он сможет сам — выбранное руками всегда сохраняется в
     * адресной строке и больше не пересчитывается.
     */
    @GetMapping({"", "/"})
    public String index(
            @RequestParam(name = "periodFrom", required = false) String periodFrom,
            @RequestParam(name = "periodTo", required = false) String periodTo,
            @RequestParam(name = "weeks", required = false) Integer weeks,
            @RequestParam(name = "mode", required = false) String mode,
            Authentication authentication,
            Model model
    ) {
        AppUser supervisor = currentUser(authentication);
        var scope = staffService.unitScope(supervisor);

        String view = viewMode(mode);
        boolean completedView = isCompletedView(view);

        LocalDate from = parseDate(periodFrom);
        LocalDate to = parseDate(periodTo);

        if (from == null && to == null) {
            /*
             * У выполненной половины своя дефолтная граница — текущий
             * месяц: факт читают отчётом за месяц, а не горизонтом
             * планирования.
             */
            if (completedView) {
                from = LocalDate.now().withDayOfMonth(1);
                to = LocalDate.now();
            } else {
                from = LocalDate.now();
                to = defaultPeriodEnd(scope, from);
            }
        } else if (from == null) {
            from = completedView
                    ? to.withDayOfMonth(1)
                    : to.minusDays(DEFAULT_PERIOD_DAYS);
        } else if (to == null) {
            to = completedView
                    ? LocalDate.now()
                    : from.plusDays(DEFAULT_PERIOD_DAYS);
        }

        fillIndexModel(supervisor, scope, model, from, to, view);

        model.addAttribute("activePage", "distribution");
        model.addAttribute("periodFrom", from.toString());
        model.addAttribute("periodTo", to.toString());

        return "workshop/distribution/index";
    }

    /*
     * Конец периода по умолчанию: последняя плановая дата работ
     * подразделения.
     *
     * Две недели обрезали очередь так, что работа на третью неделю для
     * мастера не существовала — пустой список вместо работы. Сегодняшняя
     * дата остаётся нижней границей, поэтому если последних плановых
     * дат нет, период не уедет в прошлое.
     */
    private LocalDate defaultPeriodEnd(java.util.Collection<Long> scope,
                                       LocalDate from) {
        LocalDate last = distributionService.lastPlannedDate(scope, from);

        return last == null || last.isBefore(from)
                ? from.plusDays(DEFAULT_PERIOD_DAYS)
                : last;
    }

    private static LocalDate parseDate(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(value);
        } catch (Exception e) {
            return null;
        }
    }

    /*
     * Период после изменения данных.
     *
     * Форма распределения всегда несёт обе даты, поэтому сюда они
     * приходят готовыми; запас «сегодня + две недели» нужен только
     * битой ссылке. Авто-расширение до последней плановой даты здесь не
     * применяется: мастер уже выбрал срок, и назначение не должно его
     * менять.
     */
    private static LocalDate[] periodOrDefault(String periodFrom,
                                               String periodTo) {
        LocalDate from = parseDate(periodFrom);
        LocalDate to = parseDate(periodTo);

        if (from == null && to == null) {
            from = LocalDate.now();
            to = from.plusDays(DEFAULT_PERIOD_DAYS);
        } else if (from == null) {
            from = to.minusDays(DEFAULT_PERIOD_DAYS);
        } else if (to == null) {
            to = from.plusDays(DEFAULT_PERIOD_DAYS);
        }

        return new LocalDate[]{from, to};
    }

    /** Выполненная ли половина переключателя открыта. */
    private static boolean isCompletedView(String view) {
        return COMPLETED_MODE.equals(view) || COMPLETED_GROUP_MODE.equals(view);
    }

    /**
     * Закрепление одного датчика за исполнителем.
     *
     * Очередь распределения работает без перезагрузки: мастер раскладывает
     * датчики сверху вниз, и переход после каждого «Назначить» отбрасывал бы
     * его к началу списка. Запрос с заголовком «X-Requested-With» получает
     * JSON вместо редиректа — карточка датчика уезжает в конец списка, а
     * раскрытая панель и прокрутка остаются на месте. Обычная отправка
     * формы (без JavaScript) идёт прежним путём, через редирект.
     */
    @PostMapping("/assign")
    public Object assign(
            @RequestParam("rowId") Long rowId,
            @RequestParam(name = "executorId", required = false) Long executorId,
            @RequestParam(name = "periodFrom", required = false) String periodFrom,
            @RequestParam(name = "periodTo", required = false) String periodTo,
            @RequestParam(name = "mode", required = false) String mode,
            @RequestHeader(name = "X-Requested-With", required = false)
            String requestedWith,
            Authentication authentication,
            RedirectAttributes redirectAttributes
    ) {
        LocalDate[] period = periodOrDefault(periodFrom, periodTo);
        LocalDate from = period[0];
        LocalDate to = period[1];

        String error = null;
        String executorLabel = null;
        AppUser supervisor = null;

        try {
            supervisor = currentUser(authentication);

            distributionService.assignRow(
                    rowId,
                    executorId,
                    supervisor
            );

            executorLabel = executorLabel(executorId);
        } catch (RuntimeException exception) {
            error = message(exception, "Не удалось назначить датчик");
        }

        if (DistributionQuietResult.isQuiet(requestedWith)) {
            return DistributionQuietResult.of(
                    error,
                    "Датчик назначен исполнителю",
                    executorLabel,
                    quietDayLoad(supervisor, rowId)
            );
        }

        if (error == null) {
            redirectAttributes.addFlashAttribute(
                    "successMessage",
                    "Датчик назначен исполнителю"
            );
        } else {
            redirectAttributes.addFlashAttribute(
                    "errorMessage",
                    error
            );
        }

        return redirect(from, to, mode);
    }

    /**
     * Снятие назначения с одного датчика или с отмеченных сразу.
     *
     * Параметр принимает и одно значение, и список: форма поштучного
     * снятия присылает одну строку, форма пакетного — отмеченные.
     * Разводить два адреса незачем, а правило «снимается ровно то, что
     * отмечено» сервер держит одинаковым для обеих.
     */
    @PostMapping("/unassign")
    public String unassign(
            @RequestParam("rowId") List<Long> rowIds,
            @RequestParam(name = "periodFrom", required = false) String periodFrom,
            @RequestParam(name = "periodTo", required = false) String periodTo,
            @RequestParam(name = "mode", required = false) String mode,
            Authentication authentication,
            RedirectAttributes redirectAttributes
    ) {
        LocalDate[] period = periodOrDefault(periodFrom, periodTo);
        LocalDate from = period[0];
        LocalDate to = period[1];

        try {
            int released = distributionService.unassignRows(
                    rowIds, currentUser(authentication)
            );

            redirectAttributes.addFlashAttribute(
                    "successMessage",
                    released == 1
                            ? "Назначение снято, датчик вернулся в очередь"
                            : "Снято назначений: " + released
                                    + ", работы вернулись в очередь"
            );
        } catch (RuntimeException exception) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage",
                    message(exception, "Не удалось снять назначение")
            );
        }

        return redirect(from, to, mode);
    }

    /**
     * Тот же заполнитель с режимом экрана.
     *
     * Режим выбирает, какой список стоит под переключателем: очередь
     * распределения, закреплённые или выполненные работы обычного и
     * группового основания. Основания разделяются намеренно — у обычного
     * ЗНП датчик подписан серийным номером выпуска, у группового номером
     * ячейки, внесённой складом, и в одной таблице эти подписи спорили
     * бы друг с другом.
     */
    private void fillIndexModel(
            AppUser supervisor,
            java.util.Collection<Long> scope,
            Model model,
            LocalDate from,
            LocalDate to,
            String view
    ) {
        /*
         * Список читается только тот, что открыт: остальные заведомо пусты
         * на этом экране, и запрос ради них стоил бы лишних выборок на
         * каждую загрузку.
         */
        boolean queueView = QUEUE_MODE.equals(view);
        boolean assignedView = ASSIGNED_MODE.equals(view)
                || ASSIGNED_GROUP_MODE.equals(view);
        boolean completedView = isCompletedView(view);

        model.addAttribute("operations", queueView
                ? distributionService.findDistributionOperations(
                        scope, supervisor, from, to
                )
                : List.<OperationDistributionView>of());

        model.addAttribute(
                "assignedOperations",
                ASSIGNED_GROUP_MODE.equals(view)
                        ? distributionService
                                .findAssignedGroupDistributionOperations(
                                        scope, from, to
                                )
                        : ASSIGNED_MODE.equals(view)
                        ? distributionService
                                .findAssignedRegularDistributionOperations(
                                        scope, from, to
                                )
                        : List.<OperationDistributionView>of()
        );

        /*
         * Выполненные работы — факт: у строк есть дата проведения, и
         * период здесь считается по ней. Разрез тот же, что у плана,
         * поэтому мастер переходит между половинами без смены языка
         * экрана.
         */
        model.addAttribute(
                "completedOperations",
                COMPLETED_GROUP_MODE.equals(view)
                        ? distributionService
                                .findCompletedGroupDistributionOperations(
                                        scope, from, to
                                )
                        : COMPLETED_MODE.equals(view)
                        ? distributionService
                                .findCompletedRegularDistributionOperations(
                                        scope, from, to
                                )
                        : List.<OperationDistributionView>of()
        );

        /*
         * Цифры всех кнопок считаются запросом по тому же интервалу:
         * кнопка обязана показать объём и того списка, который сейчас
         * не открыт, иначе переключатель не ответил бы на вопрос «есть
         * ли смысл переходить».
         */
        model.addAttribute(
                "assignedRegularCount",
                distributionService.countAssignedRegular(scope, from, to)
        );
        model.addAttribute(
                "assignedGroupCount",
                distributionService.countAssignedGroup(scope, from, to)
        );
        model.addAttribute(
                "completedRegularCount",
                distributionService.countCompletedRegular(scope, from, to)
        );
        model.addAttribute(
                "completedGroupCount",
                distributionService.countCompletedGroup(scope, from, to)
        );
        model.addAttribute("distributionMode", view);
        model.addAttribute("assignedView", assignedView);
        model.addAttribute("completedView", completedView);
        model.addAttribute("groupMode", ASSIGNED_GROUP_MODE.equals(view)
                || COMPLETED_GROUP_MODE.equals(view));

        /*
         * Счётчика экземпляров в шапке карточки больше нет: он считал
         * сумму строк графика и расходился с числом строк таблицы, где
         * изделие — одна строка независимо от тиража. Цифра, которая
         * не сходится с тем, что мастер видит под ней, хуже отсутствия
         * цифры.
         */
        model.addAttribute(
                "workshopName",
                staffService.scopeName(supervisor)
        );

        /* Панель периода. */
        model.addAttribute("periodLabel",
                "Период: " + from.format(RU_DATE)
                        + " — " + to.format(RU_DATE));
    }

    /**
     * Режим экрана из параметра адреса.
     *
     * Пустое или неизвестное значение — очередь распределения: та же
     * граница по умолчанию, что была у раздела до появления закреплённых
     * половин, поэтому старая закладка ведёт к очереди, а не к пустому
     * списку.
     */
    private static String viewMode(String mode) {
        String value = mode == null ? "" : mode.trim();

        if (ASSIGNED_MODE.equalsIgnoreCase(value)) {
            return ASSIGNED_MODE;
        }

        if (ASSIGNED_GROUP_MODE.equalsIgnoreCase(value)) {
            return ASSIGNED_GROUP_MODE;
        }

        if (COMPLETED_MODE.equalsIgnoreCase(value)) {
            return COMPLETED_MODE;
        }

        if (COMPLETED_GROUP_MODE.equalsIgnoreCase(value)) {
            return COMPLETED_GROUP_MODE;
        }

        return QUEUE_MODE;
    }

    /*
     * Срок и режим после изменения данных: фильтр не должен
     * сбрасываться. Снятый датчик уходит из закреплённых в очередь, и
     * возврат на прежнее место оставил бы мастера у пустого списка,
     * пока он сам снова выберет режим.
     */
    private static String redirect(LocalDate from, LocalDate to, String mode) {
        String view = mode == null || mode.isBlank() ? QUEUE_MODE : mode.trim();

        return "redirect:/workshop/distribution"
                + "?periodFrom=" + from
                + "&periodTo=" + to
                + "&mode=" + view;
    }

    /*
     * Подразделение руководителя определяет границу распределения,
     * поэтому связи учётной записи загружаются вместе с ней.
     */
    private AppUser currentUser(Authentication authentication) {
        return userRepository
                .findWithUnitsByUsernameIgnoreCase(authentication.getName())
                .orElseThrow(() -> new IllegalStateException(
                        "Учётная запись руководителя не найдена"
                ));
    }

    /**
     * Сообщение об ошибке: у проверок сервиса текст всегда есть, но
     * без него страница осталась бы с пустым алертом, и мастер не
     * понял бы, что ему исправить.
     */
    private static String message(
            RuntimeException exception,
            String fallback
    ) {
        return exception.getMessage() == null
                || exception.getMessage().isBlank()
                ? fallback
                : exception.getMessage();
    }

    /*
     * Цифры загрузки для ответа без перезагрузки: они только дополнение к
     * состоявшемуся назначению, и сбой пересчёта не отменяет решения —
     * мастер увидит прежние значения и обновит экран сам.
     */
    private List<ExecutorDayLoad> quietDayLoad(
            AppUser supervisor,
            Long rowId
    ) {
        if (supervisor == null || rowId == null) {
            return List.of();
        }

        try {
            return distributionService.dayLoadOfRows(
                    supervisor, List.of(rowId)
            );
        } catch (RuntimeException exception) {
            return List.of();
        }
    }

    /*
     * Подпись закреплённого исполнителя берётся с сервера: карточка
     * очереди обязана подписать человека так же, как это делает весь
     * остальной экран — кратким «Иванов И. И.», а не полным ФИО.
     */
    private String executorLabel(Long executorId) {
        return executorId == null
                ? null
                : userRepository
                        .findById(executorId)
                        .map(WorkshopStaffService::displayName)
                        .orElse(null);
    }
}
