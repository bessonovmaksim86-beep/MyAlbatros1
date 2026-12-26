package ru.company.production.controller;

import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import ru.company.production.dto.AssignedOperationView;
import ru.company.production.dto.KittingZnpOperationRow;
import ru.company.production.entity.AppUser;
import ru.company.production.repository.UserRepository;
import ru.company.production.service.CustomerOrderSuspensionService;
import ru.company.production.service.FinishedProductClosureService;
import ru.company.production.service.WarehouseKittingService;
import ru.company.production.service.OperationControlParamService;
import ru.company.production.service.WorkshopDistributionService;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Комплектование склада: два раздела вместо прежнего пункта
 * «Мои операции».
 *
 * Адреса живут внутри {@code /warehouse/**} намеренно: право на них
 * даёт уже настроенное правило модуля склада, и отдельного правила в
 * конфигурации безопасности разделы не требуют. Подписи модуля — род
 * склада, счётчики приёма и приёмки — кладёт {@link WarehouseViewAdvice},
 * к которому контроллер подключён, поэтому раздел не повторяет чужую
 * работу.
 *
 * Оба раздела открыты обеим ролям склада, а список строится по
 * подразделению самого раздела. Так кладовщик видит работу того
 * склада, на который смотрит: склад комплектования собирает
 * заказы-комплектующие, склад полуфабрикатов выдаёт полуфабрикаты, и
 * один экран не смешивает два маршрута.
 *
 * Граница задаётся самим адресом, а не параметром, выбирающим
 * подразделение: запросить чужой склад нельзя, потому что
 * подразделение жёстко связано с разделом в коде.
 */
@Controller
@RequestMapping("/warehouse")
@RequiredArgsConstructor
public class WarehouseKittingController {

    private final WarehouseKittingService kittingService;
    private final WorkshopDistributionService distributionService;
    private final CustomerOrderSuspensionService suspensionService;
    private final UserRepository userRepository;

    /*
     * СГП тоже проводит свою работу здесь: последний этап маршрута
     * закреплён за складом готовой продукции, и закрытие
     * заказов-комплектующих обязано наступать и с этого экрана, и с
     * «Мои операции» одинаково.
     */
    private final FinishedProductClosureService closureService;

    /*
     * Проведение склада идёт теми же строками графика, что и
     * «Мои операции», поэтому операция с контролируемыми параметрами
     * обязана вестить на форму отметки и отсюда: иначе кладовщик
     * закрыл бы работу, не внеся ни одного значения, — а граница
     * «Мои операции» для этого пути не сработала бы вовсе.
     */
    private final OperationControlParamService controlParamService;

    /**
     * Комплектование ЗНП — работы склада комплектования.
     *
     * Плоский список операций, как у «Комплектования деталей и
     * материалов»: строка таблицы — одно проведение, первая колонка —
     * номер заказа-комплектующего (ЗНП), далее операция, заказ
     * покупателя, состав ЗНП с полем внесения ячейки, план и
     * проведение. Операции без поднятого заказа-комплектующего в
     * список не попадают — проводить их не под что.
     */
    @GetMapping({"/kitting-znp", "/kitting-znp/"})
    public String znp(Model model) {
        WarehouseKittingService.Section section =
                WarehouseKittingService.Section.ZNP;

        List<KittingZnpOperationRow> operations =
                kittingService.findZnpOperations(section);

        addSectionAttributes(section, model);

        /*
         * Проведённые операции — отдельная половина списка: строка
         * уходит вниз страницы, когда факт внесён, и кладовщик видит
         * в основном списке только живую работу.
         */
        List<KittingZnpOperationRow> pending = operations.stream()
                .filter(operation -> !operation.completed())
                .toList();

        List<KittingZnpOperationRow> completed = operations.stream()
                .filter(KittingZnpOperationRow::completed)
                .toList();

        model.addAttribute("operations", pending);
        model.addAttribute("completedOperations", completed);
        model.addAttribute("completedCount", completed.size());

        return section.getView();
    }

    /**
     * Комплектование без заказ-комплектующего — работы склада, под
     * которые диспетчер ещё не поднимал заказ.
     *
     * Плоский список операций его подразделения, без ЗНП и без
     * проверки состава: работа закрывается одним фактом проведения.
     * Раздел использует тот же шаблон-фрагмент znp-list.html, но
     * без колонок состава и поля ввода — логика показа этих полей
     * уже в шаблоне (namesCell).
     */
    @GetMapping({"/kitting-plain", "/kitting-plain/"})
    public String plain(Model model) {
        WarehouseKittingService.Section section =
                WarehouseKittingService.Section.PLAIN;

        List<AssignedOperationView> operations =
                kittingService.findPlainOperations(section);

        addSectionAttributes(section, model);
        addCompletedSection(operations, model);

        return section.getView();
    }

    /**
     * Комплектование приборов — работы склада готовой продукции.
     *
     * Раздел показывает операцию получения прибора для системы, если
     * технолог поставил её в маршрут: строка графика появляется вместе
     * с планированием, и без операции на складе просто нечего
     * комплектовать. Список плоский: прибор выдают по строке плана, а
     * не набирают из состава по номерам.
     */
    @GetMapping({"/kitting-device", "/kitting-device/"})
    public String device(Model model) {
        WarehouseKittingService.Section section =
                WarehouseKittingService.Section.DEVICE;

        List<AssignedOperationView> operations =
                kittingService.findOperations(section);

        addSectionAttributes(section, model);
        addCompletedSection(operations, model);

        return section.getView();
    }

    /**
     * Проведение экземпляра операции комплектования.
     *
     * Проводится экземпляр, а не группа: позиция на десять изделий
     * закрывается десятью фактами. Право проводить проверяет сервис
     * распределения — он требует, чтобы строка была закреплена именно
     * за проводящим, поэтому параметр запроса не даёт закрыть чужую
     * работу.
     *
     * Раздел возвращается в редиректе параметром {@code section}:
     * после проведения кладовщик обязан остаться в том же списке, а не
     * попасть на другой склад. Значение разбирается в сервис, где
     * неизвестное значение означает первый раздел, — подделать адрес
     * нельзя, потому что раздел выбирает и границу выборки, и шаблон.
     */
    @PostMapping("/kitting/complete")
    public String complete(
            @RequestParam("rowId") Long rowId,
            @RequestParam(name = "section", required = false) String section,
            Authentication authentication,
            RedirectAttributes redirectAttributes
    ) {
        WarehouseKittingService.Section target =
                WarehouseKittingService.ofNullable(section);

        AppUser user = userRepository
                .findWithUnitsByUsernameIgnoreCase(
                        authentication.getName()
                )
                .orElseThrow(() -> new IllegalStateException(
                        "Учётная запись пользователя не найдена"
                ));

        /*
         * Операция с контролируемыми параметрами проводится только
         * через форму отметки — тот же запрет, что и в «Мои операции».
         * Раздел возвращается параметром section: кладовщик обязан
         * попасть в свой список, а не в цеховой.
         */
        if (controlParamService.hasControlParams(rowId)) {
            return "redirect:/my-operations/complete/" + rowId;
        }

        try {
            suspensionService.assertRowOperable(rowId);

            /*
             * Состав заказа проверяется ДО закрытия строки: та же
             * граница, что у «Внести». Кнопка обязана отличаться от
             * привязки только результатом — «Внести» проверяет номер и
             * пополняет состав, «Провести» проверяет весь состав и
             * проводит операцию. Без проверки кладовщик мог бы закрыть
             * работу заказом, в который попала чужая ячейка.
             */
            String compositionError =
                    kittingService.validateAttachedCells(rowId);

            if (compositionError != null) {
                redirectAttributes.addFlashAttribute(
                        "errorMessage", compositionError);
                redirectAttributes.addFlashAttribute("errorRowId", rowId);

                return "redirect:/warehouse/kitting-" + target.param();
            }

            distributionService.completeRow(rowId, user);

            /*
             * Проведение на СГП закрывает дождавшиеся всех датчиков
             * заказы-комплектующие. Для склада комплектования и склада
             * полуфабрикатов вызов ничего не делает: признак
             * подразделения проверяется внутри сервиса.
             */
            closureService.onRowCompleted(rowId);

            /*
             * Закрытие ЗНП по комплектованиям: заказ закрывается,
             * когда проведены все входящие в него комплектования, а
             * не первое из них. Вызов безопасен для любой проведённой
             * строки — внутри проверяются заказ и остаток работ.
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
            redirectAttributes.addFlashAttribute("errorRowId", rowId);
        }

        return "redirect:/warehouse/kitting-" + target.param();
    }

    /**
     * Массовое проведение всех экземпляров одной строки списка.
     *
     * Кладовщик закрывает операцию целиком: позиция на десять
     * изделий закрывается десятью фактами, и провести их по одному —
     * лишняя работа там, где спорить не о чем.
     *
     * Состав группы берётся из своего же списка раздела, а не из
     * формы: ключ пары «операция + дата плана» тот же, которым группу
     * собирает сервис распределения, поэтому чужая, закрытая или
     * заблокированная работа в запрос просто не попадает.
     *
     * Экземпляры операции с контролируемыми параметрами обходятся: их
     * закрывает только форма отметки, и закрытие без значений
     * исказило бы данные техпроцесса. Каждое проведение идёт своими
     * проверками права, повторности, зависности маршрута,
     * приостановки заказа и состава заказа, поэтому частичный успех
     * возможен: сколько закрылось — столько и подписывается.
     */
    @PostMapping("/kitting/complete-group")
    public String completeGroup(
            @RequestParam("operationId") Long operationId,
            @RequestParam(name = "plannedDate", required = false) String plannedDate,
            @RequestParam(name = "section", required = false) String section,
            Authentication authentication,
            RedirectAttributes redirectAttributes
    ) {
        WarehouseKittingService.Section target =
                WarehouseKittingService.ofNullable(section);

        LocalDate date = parseDateOrNull(plannedDate);

        if (operationId == null || date == null) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage",
                    "Не удалось определить группу работ для проведения"
            );

            return "redirect:/warehouse/kitting-" + target.param();
        }

        AppUser user = userRepository
                .findWithUnitsByUsernameIgnoreCase(
                        authentication.getName()
                )
                .orElseThrow(() -> new IllegalStateException(
                        "Учётная запись пользователя не найдена"
                ));

        AssignedOperationView group = operationsOf(target).stream()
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

            return "redirect:/warehouse/kitting-" + target.param();
        }

        int completed = 0;
        String failure = null;

        for (Long rowId : rowIds) {
            try {
                suspensionService.assertRowOperable(rowId);

                /*
                 * Состав заказа проверяется до закрытия строки — та же
                 * граница, что и при единичном проведении: кнопка не
                 * имеет права закрывать работу заказом, в который не
                 * внесён весь состав.
                 */
                String compositionError =
                        kittingService.validateAttachedCells(rowId);

                if (compositionError != null) {
                    failure = compositionError;
                    continue;
                }

                distributionService.completeRow(rowId, user);

                /*
                 * Хуки закрытия — как при единичном проведении:
                 * completeRow уже записал дату факта, и закрытие видит
                 * актуальное состояние графика.
                 */
                closureService.onRowCompleted(rowId);
                closureService.onKittingRowCompleted(rowId);

                completed++;
            } catch (RuntimeException ex) {
                /*
                 * Строки неравноценны: часть могла закрыться раньше или
                 * ждать предшественника. Первая же ошибка не имеет
                 * права обрывать проведение остальных — иначе человек
                 * увидел бы частично закрытую группу без шанса закрыть
                 * её повторно тем же нажатием.
                 */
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

        return "redirect:/warehouse/kitting-" + target.param();
    }

    /**
     * Список операций раздела — источник состава группы.
     *
     * Раздел «Комплектование деталей и материалов» отбирает строки
     * сам, без поднятого заказ-комплектующего, остальные — общим
     * отбором. Источник обязан совпадать с тем, что нарисовано на
     * странице, иначе группа не нашлась бы по ключу и кнопка
     * отчиталась бы «проводить нечего» при работе на экране.
     */
    private List<AssignedOperationView> operationsOf(
            WarehouseKittingService.Section section
    ) {
        return section == WarehouseKittingService.Section.PLAIN
                ? kittingService.findPlainOperations(section)
                : kittingService.findOperations(section);
    }

    /** Дата плана из формы: пустая или неверная — null. */
    private static LocalDate parseDateOrNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }

        try {
            return LocalDate.parse(value.trim());
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /**
     * Привязка ячейки к заказу-комплектующему.
     *
     * Кладовщик вводит номер в поле под раскрытием операции —
     * сервис проверяет, что номер лежит на складе, не вошёл в
     * другой заказ и не превышает состав — и вносит запись в матрицу.
     * Раздел возвращается параметром section: после привязки
     * кладовщик обязан остаться в том же списке, а не попасть на
     * другой склад.
     */
    @PostMapping("/kitting/attach-cell")
    public String attachCell(
            @RequestParam("rowId") Long rowId,
            @RequestParam("cellNumber") String cellNumber,
            @RequestParam(name = "section", required = false) String section,
            Authentication authentication,
            RedirectAttributes redirectAttributes
    ) {
        WarehouseKittingService.Section target =
                WarehouseKittingService.ofNullable(section);

        AppUser user = userRepository
                .findWithUnitsByUsernameIgnoreCase(
                        authentication.getName()
                )
                .orElseThrow(() -> new IllegalStateException(
                        "Учётная запись пользователя не найдена"
                ));

        try {
            WarehouseKittingService.KittingResult result =
                    kittingService.attachCellToZnp(
                            rowId, cellNumber, user);

            if (result.completed()) {
                redirectAttributes.addFlashAttribute(
                        "successMessage", result.message());
            } else {
                redirectAttributes.addFlashAttribute(
                        "errorMessage", result.message());
                /*
                 * Строка, на которой кладовщик споткнулся: окно отказа
                 * разворачивает её панель, чтобы причину не пришлось
                 * искать по свёрнутому списку.
                 */
                redirectAttributes.addFlashAttribute("errorRowId", rowId);
            }
        } catch (RuntimeException ex) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage",
                    ex.getMessage() == null
                            ? "Не удалось привязать ячейку"
                            : ex.getMessage()
            );
            redirectAttributes.addFlashAttribute("errorRowId", rowId);
        }

        return "redirect:/warehouse/kitting-" + target.param();
    }

    /**
     * Внесение ячейки без перезагрузки страницы.
     *
     * Тот же {@link WarehouseKittingService#attachCellToZnp}, что и у
     * обычной формы, но ответ — JSON: раздел обновляет строку на
     * месте, кладовщик остаётся в том же окне и может вписать
     * следующую ячейку, не теряя место в списке. Успешный ответ несёт
     * состав заказа после внесения — из него строка пересчитывает
     * подсказку «внесено/осталось» и номера состава. Отказ несёт
     * причину, которую раздел показывает окном.
     */
    @PostMapping("/kitting/attach-cell-json")
    @ResponseBody
    public Map<String, Object> attachCellJson(
            @RequestParam("rowId") Long rowId,
            @RequestParam("cellNumber") String cellNumber,
            Authentication authentication
    ) {
        AppUser user = userRepository
                .findWithUnitsByUsernameIgnoreCase(
                        authentication.getName()
                )
                .orElseThrow(() -> new IllegalStateException(
                        "Учётная запись пользователя не найдена"
                ));

        Map<String, Object> body = new LinkedHashMap<>();

        try {
            WarehouseKittingService.KittingResult result =
                    kittingService.attachCellToZnp(
                            rowId, cellNumber, user);

            body.put("ok", result.completed());
            body.put("message", result.message());

            if (result.completed()) {
                body.put("attachedNumbers", result.attachedNumbers());
                body.put("attachedCount", result.attachedCount());
            }
        } catch (RuntimeException ex) {
            body.put("ok", false);
            body.put(
                    "message",
                    ex.getMessage() == null
                            ? "Не удалось привязать ячейку"
                            : ex.getMessage()
            );
        }

        return body;
    }

    /**
     * Подписи раздела: заголовок, описание и ключ активной страницы.
     *
     * Общие для обоих разрезов — плоского и «изделие → операции»:
     * различается только содержимое таблицы, а шапка обязана оставаться
     * одинаковой, иначе два склада одного маршрута выглядели бы разными
     * экранами.
     */
    private void addSectionAttributes(
            WarehouseKittingService.Section section,
            Model model
    ) {
        model.addAttribute("sectionTitle", section.getTitle());
        model.addAttribute(
                "sectionDescription",
                section.getDescription()
        );
        model.addAttribute("sectionParam", section.param());
        model.addAttribute("activePage", section.getActivePage());
    }

    /** Сколько изделий в списке — строка таблицы равна одному изделию. */
    private long countInstances(List<AssignedOperationView> operations) {
        return operations.stream()
                .map(AssignedOperationView::instances)
                .filter(Objects::nonNull)
                .mapToLong(List::size)
                .sum();
    }

    /**
     * Проведённые работы — отдельная половина списка раздела.
     *
     * Группа уходит в «Проведённые», когда закрыты ВСЕ её
     * экземпляры (тот же порог, что в «Мои операции»): строка
     * списка — это «операция + дата плана», и разрезать группу
     * между половинами означало бы показать кладовщику строку без
     * части её экземпляров. Группа, где закрыт хотя бы один
     * экземпляр, остаётся в основном списке — там виден и прогресс,
     * и то, что ещё осталось.
     *
     * Половины собираются разрезом одного и того же списка, поэтому
     * сумма цифр сходится с тем, что кладовщик видит на экране.
     */
    private void addCompletedSection(
            List<AssignedOperationView> operations,
            Model model
    ) {
        List<AssignedOperationView> completed = operations.stream()
                .filter(AssignedOperationView::allCompleted)
                .toList();

        List<AssignedOperationView> pending = operations.stream()
                .filter(op -> !op.allCompleted())
                .toList();

        model.addAttribute("completedOperations", completed);
        model.addAttribute("completedCount", countInstances(completed));
        model.addAttribute("pendingOperations", pending);
    }
}
