package ru.company.production.controller;

import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import ru.company.production.config.OneCAgentProperties;
import ru.company.production.entity.AppUser;
import ru.company.production.entity.OneCReport;
import ru.company.production.entity.OneCReportKind;
import ru.company.production.entity.ProductType;
import ru.company.production.entity.ZnpImportKind;
import ru.company.production.repository.UserRepository;
import ru.company.production.service.OneCAgentService;
import ru.company.production.service.OneCReportPeriod;
import ru.company.production.service.OneCReportService;
import ru.company.production.service.ZnpImportService;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Раздел диспетчера «Импорт ЗНП из 1С».
 *
 * Раздел двухстадийный, и это отражено в адресах:
 *
 *   {@code /dispatcher/znp-import} — выгрузка: загрузка файла отчёта
 *       «Заказы на производство» и разбор его в буфер;
 *   {@code /dispatcher/znp-import/buffer} — очередь необработанных
 *       заказов, где диспетчер выбирает вид каждого ЗНП;
 *   {@code /dispatcher/znp-import/buffer/{id}/link} — привязка
 *       производственного заказа к заказу покупателя и его серийникам.
 *
 * Разделение намеренное: импорт обязан пережить повторную загрузку
 * того же файла, а решение о виде заказа принимает человек, сверяя
 * файл с планами цеха. Смешать их в одной форме значило бы заставлять
 * диспетчера размечать десятки строк до того, как он увидел всю
 * выгрузку.
 *
 * Импорт выполняется POST-ом: он меняет состояние буфера, и повтор
 * операции кнопкой «назад» удвоил бы очередь. Разметка вида, пропуск и
 * привязка — тоже POST по той же причине.
 */
@Controller
@RequestMapping("/dispatcher/znp-import")
@RequiredArgsConstructor
public class DispatcherZnpImportController {

    private final ZnpImportService importService;
    private final UserRepository userRepository;

    /** Каталог отчётов 1С: названия выбора и подписи партий. */
    private final OneCReportService reportService;

    /** Агент 1С на рабочем месте: копирует отчёт без участия человека. */
    private final OneCAgentService agentService;

    /** Настройки агента: кнопка показывается только когда он включён. */
    private final OneCAgentProperties agentProperties;

    /**
     * Страница загрузки выгрузки.
     *
     * Счётчик необработанных строк берётся из {@code DispatcherViewAdvice}:
     * он нужен и боковому меню, и этой странице, и просить его дважды
     * значило бы расходиться в цифре при первой же правке отбора.
     *
     * Список отчётов — из каталога админки: оператор копирует данные из
     * сохранённого отчёта 1С и выбирает именно его название, поэтому
     * названия не зашиты в страницу.
     */
    @GetMapping({"", "/"})
    public String upload(Model model) {

        model.addAttribute("activePage", "znpImport");
        model.addAttribute("reports",
                reportService.enabledOf(OneCReportKind.ZNP));
        model.addAttribute("oneCAgentEnabled", agentProperties.isReady());

        return "dispatcher/znp-import/upload";
    }

    /**
     * Загрузка отчёта через агент 1С: без копирования и вставки.
     *
     * Агент на компьютере диспетчера сам находит окно отчёта, копирует
     * табличный документ и возвращает текст. Разбор, восстановление
     * подчинённости и занесение в очередь — те же, что у вставки.
     *
     * Название обязательно: агент ищет окно 1С по заголовку, и без
     * названия он не знает, какую из открытых таблиц копировать.
     *
     * Если у отчёта задан путь в меню, агент сначала открывает отчёт
     * сам: проходит пункты меню, нажимает кнопку формирования и только
     * потом копирует таблицу. Путь и кнопка живут в каталоге отчётов,
     * поэтому новый отчёт 1С подключается без пересборки программы.
     */
    @PostMapping("/paste-from-1c")
    public String pasteFromOneC(
            @RequestParam(name = "reportId", required = false) Long reportId,
            RedirectAttributes redirectAttributes
    ) {
        OneCReport report = reportService.reportOf(reportId);

        if (report == null
                || report.getTitle() == null
                || report.getTitle().isBlank()) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage",
                    "Выберите отчёт в списке: агент ищет окно 1С по его "
                            + "названию. Названия задаёт администратор в "
                            + "разделе «Отчёты 1С»."
            );

            return "redirect:/dispatcher/znp-import";
        }

        String reportTitle = report.getTitle().trim();

        try {
            /*
             * Период считается здесь, а не хранится в каталоге: даты
             * устарели бы на следующий день, и отчёт строился бы за
             * дату, записанную в настройку 1С.
             */
            String[] period = OneCReportPeriod.resolve(
                    report.getPeriodRule(), LocalDate.now());

            String text = agentService.fetchReport(
                    reportTitle,
                    report.getMenuPath(),
                    report.getFormAction(),
                    report.getSetupChoice(),
                    period == null ? null : period[0],
                    period == null ? null : period[1]
            );

            ZnpImportService.ImportSummary summary =
                    importService.importText(text, reportTitle);

            redirectAttributes.addFlashAttribute(
                    "successMessage", summary.message()
            );
        } catch (
                IllegalArgumentException
                | IllegalStateException exception
        ) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", exception.getMessage()
            );

            return "redirect:/dispatcher/znp-import";
        }

        return "redirect:/dispatcher/znp-import/buffer";
    }

    /**
     * Вставка данных из буфера обмена и разбор их в буфер очереди.
     *
     * Тот же разбор и то же занесение, что у файла: оператор берёт
     * данные из отчёта 1С копированием, когда сохранять книгу некуда.
     * Причина отказа возвращает на страницу загрузки с сохранённой
     * вставкой — переписывать десятки строк после ошибки в названии
     * отчёта никто не будет, и вставка пропала бы зря.
     */
    @PostMapping("/paste")
    public String paste(
            @RequestParam(name = "text", required = false) String text,
            @RequestParam(name = "reportId", required = false) Long reportId,
            RedirectAttributes redirectAttributes
    ) {
        String reportTitle = reportService.titleOf(reportId);

        try {
            ZnpImportService.ImportSummary summary =
                    importService.importText(text, reportTitle);

            redirectAttributes.addFlashAttribute(
                    "successMessage", summary.message()
            );
        } catch (
                IllegalArgumentException
                | IllegalStateException exception
        ) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", exception.getMessage()
            );
            redirectAttributes.addFlashAttribute("pastedText", text);

            return "redirect:/dispatcher/znp-import";
        }

        return "redirect:/dispatcher/znp-import/buffer";
    }

    /**
     * Загрузка файла и разбор его в буфер.
     *
     * Ошибка возврата на страницу загрузки: причина относится к файлу,
     * а не к очереди, и диспетчер обязан иметь возможность выбрать
     * другой файл тем же выбором.
     */
    @PostMapping("/upload")
    public String upload(
            @RequestParam("file") MultipartFile file,
            Authentication authentication,
            RedirectAttributes redirectAttributes
    ) {
        try {
            ZnpImportService.ImportSummary summary =
                    importService.importFile(file, author(authentication));

            redirectAttributes.addFlashAttribute(
                    "successMessage", summary.message()
            );
        } catch (
                IllegalArgumentException
                | IllegalStateException exception
        ) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", exception.getMessage()
            );

            return "redirect:/dispatcher/znp-import";
        }

        return "redirect:/dispatcher/znp-import/buffer";
    }

    /**
     * Очередь необработанных ЗНП.
     *
     * Строки разложены на четыре блока: иерархия, подсборки, приборы
     * и не отсортированное. Подсказка с количеством в буфере берётся
     * из {@code DispatcherViewAdvice}.
     */
    @GetMapping("/buffer")
    public String buffer(Model model) {

        model.addAttribute("activePage", "znpImport");

        model.addAttribute("kinds", ZnpImportKind.values());
        model.addAttribute("sections", importService.sections());

        return "dispatcher/znp-import/buffer";
    }

    /**
     * Выбор вида заказа: производственный или групповой.
     *
     * Сохранение возвращает в очередь: разметка идёт построчно, и
     * диспетчер продолжает с того места списка, где остановился.
     */
    @PostMapping("/buffer/{id}/kind")
    public String setKind(
            @PathVariable("id") Long id,
            @RequestParam(name = "kind", required = false) String kind,
            RedirectAttributes redirectAttributes
    ) {
        try {
            importService.setKind(id, ZnpImportKind.ofNullable(kind));
        } catch (
                IllegalArgumentException
                | IllegalStateException exception
        ) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", exception.getMessage()
            );
        }

        return "redirect:/dispatcher/znp-import/buffer";
    }

    /**
     * Пропуск строки: заказ уже заведён или блок лишний.
     */
    @PostMapping("/buffer/{id}/skip")
    public String skip(
            @PathVariable("id") Long id,
            @RequestParam(name = "note", required = false) String note,
            RedirectAttributes redirectAttributes
    ) {
        try {
            importService.skip(id, note);
        } catch (
                IllegalArgumentException
                | IllegalStateException exception
        ) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", exception.getMessage()
            );
        }

        return "redirect:/dispatcher/znp-import/buffer";
    }

    /**
     * Отметка «оформлен» для строки, чей групповой заказ заведён
     * кнопкой перехода.
     *
     * Переход к форме сам ничего не меняет в буфере: диспетчер мог
     * открыть форму и не сохранить её, поэтому отметка — отдельный
     * осознанный шаг после сохранения заказа.
     */
    @PostMapping("/buffer/{id}/group-done")
    public String groupDone(
            @PathVariable("id") Long id,
            RedirectAttributes redirectAttributes
    ) {
        try {
            importService.markGroupHandled(id);
        } catch (
                IllegalArgumentException
                | IllegalStateException exception
        ) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", exception.getMessage()
            );
        }

        return "redirect:/dispatcher/znp-import/buffer";
    }

    /**
     * Возврат строки в очередь после пропуска или ошибочной отметки.
     */
    @PostMapping("/buffer/{id}/reopen")
    public String reopen(
            @PathVariable("id") Long id,
            RedirectAttributes redirectAttributes
    ) {
        try {
            importService.reopen(id);
        } catch (
                IllegalArgumentException
                | IllegalStateException exception
        ) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", exception.getMessage()
            );
        }

        return "redirect:/dispatcher/znp-import/buffer";
    }

    /**
     * Очистка буфера: убрать из очереди всё, что ещё не стало заказом.
     *
     * Нужна, когда выгруженный файл оказался неверным (не тот лист,
     * не тот период) и очередь проще занести заново, чем разбирать её
     * построчно. Обработанные строки не затрагиваются: под ними уже
     * производственные заказы.
     */
    @PostMapping("/buffer/clear")
    public String clearBuffer(RedirectAttributes redirectAttributes) {

        try {
            int removed = importService.clearBuffer();

            redirectAttributes.addFlashAttribute(
                    "successMessage",
                    removed == 0
                            ? "Буфер уже пуст: необработанных строк нет"
                            : "Из буфера удалено строк: " + removed
                                    + ". Обработанные заказы остались."
            );
        } catch (IllegalArgumentException | IllegalStateException exception) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", exception.getMessage()
            );
        }

        return "redirect:/dispatcher/znp-import/buffer";
    }

    /**
     * Страница привязки производственного ЗНП.
     *
     * Выбор разбит на три шага одними GET-ами: список пар серийников
     * зависит от выбранного заказа покупателя, а список
     * комплектовочных операций — от выбранного датчика. Держать эти
     * зависимости на странице без перезапроса значило бы иметь второй
     * источник истины о заказах покупателя.
     *
     * Параметры {@code co} и {@code pair} и есть эти выборы: без
     * {@code co} страница показывает только заказы покупателя, с ним —
     * свободные пары «система + датчик», с {@code pair} — операции
     * выбранного датчика.
     *
     * Разбор дерева показывается всегда, а не по кнопке: диспетчер
     * привязывает головной заказ, а входящие распределяются
     * автоматически, и он обязан видеть заранее, чем система считает
     * каждый входящий и что из этого не расшифровалось.
     *
     * Параметр {@code all} снимает фильтр заказов: когда подходящих
     * не нашлось, диспетчер должен иметь возможность увидеть весь
     * список и понять причину своими глазами, а не остаться перед
     * пустым селектом.
     */
    @GetMapping("/buffer/{id}/link")
    public String link(
            @PathVariable("id") Long id,
            @RequestParam(name = "co", required = false) Long customerOrderId,
            @RequestParam(name = "pair", required = false) String pair,
            @RequestParam(name = "all", required = false,
                    defaultValue = "false") boolean showAllOrders,
            Model model,
            RedirectAttributes redirectAttributes
    ) {
        model.addAttribute("activePage", "znpImport");

        int demand;

        SerialSelection selection = parsePair(pair);

        try {
            /*
             * Проверка порядка привязки стоит до рендера: страница
             * выбора заказа бессмысленна для входящего заказа, пока
             * не привязан его головной, а прямой заход по ссылке
             * ничего бы не остановил.
             */
            importService.requireAttachable(id);

            model.addAttribute("row", importService.pendingView(id));

            demand = importService.kittingDemand(id);

            List<ZnpImportService.TreeRow> tree =
                    importService.treeBreakdown(id);

            model.addAttribute("tree", tree);

            /*
             * Группы комплектования маршрута датчика: технолог задаёт
             * их названиями изделий, и привязка распределяет позиции
             * дерева по группам. Диспетчер обязан видеть группы и
             * отметку «Основной датчик» до выбора операции.
             */
            model.addAttribute(
                    "kittingGroups",
                    importService.kittingGroupViews(id)
            );

            /*
             * Строки системы и датчика дерева: с ними сопоставляются
             * выбранные серийники, и диспетчер обязан видеть, к какому
             * ЗНП дерева он привязывает номер, — иначе номер заказа и
             * номер ЗНП выглядят как одно и то же.
             */
            model.addAttribute(
                    "sensorRow",
                    tree.stream()
                            .filter(line -> line.matched()
                                    && line.productType() == ProductType.SENSOR)
                            .findFirst()
                            .orElse(null)
            );

            model.addAttribute(
                    "systemRow",
                    tree.stream()
                            .filter(line -> line.matched()
                                    && line.productType() == ProductType.SYSTEM)
                            .findFirst()
                            .orElse(null)
            );
        } catch (
                IllegalArgumentException
                | IllegalStateException exception
        ) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", exception.getMessage()
            );

            return "redirect:/dispatcher/znp-import/buffer";
        }

        /*
         * Дерево и операции считаются по-разному: система занимает
         * заказ, но не занимает операцию датчика. Странице нужны обе
         * цифры — сколько заказов заведётся и сколько из них лягут в
         * маршрут, иначе несовпадение выглядит как ошибка файла.
         */
        model.addAttribute("treeSize", importService.treeSize(id));
        model.addAttribute("kittingDemand", demand);

        ZnpImportService.CustomerOrderFilter filter =
                importService.filterCustomerOrders(id, showAllOrders);

        model.addAttribute("orders", filter.orders());
        model.addAttribute("hiddenOrders", filter.hidden());
        model.addAttribute("allOrders", showAllOrders);

        if (customerOrderId != null) {
            model.addAttribute("selectedOrderId", customerOrderId);

            model.addAttribute(
                    "pairs",
                    importService.pairOptions(id, customerOrderId, demand)
            );
        }

        /*
         * Операции показываются только у выбранного датчика: свободный
         * набор принадлежит конкретному серийнику, и другой датчик того
         * же заказа имеет другой маршрут.
         */
        if (selection != null
                && selection.sensorSerialId() != null) {
            model.addAttribute(
                    "selectedSystemSerialId",
                    selection.systemSerialId()
            );
            model.addAttribute(
                    "selectedSensorSerialId",
                    selection.sensorSerialId()
            );
            model.addAttribute(
                    "operations",
                    importService.kittingOperationOptions(
                            selection.sensorSerialId()
                    )
            );

            /*
             * Предложение операции каждой позиции: по совпадению
             * изделия ЗНП с полем «Изделие для ЗНП» операции, иначе
             * первая свободная по маршруту. Предложение показывается
             * предвыбранным списком, а привязка перепроверяет его.
             */
            model.addAttribute(
                    "suggestedOperations",
                    importService.suggestedOperations(
                            id, selection.sensorSerialId()
                    )
            );

            /*
             * Группы комплектования для каждой строки дерева:
             * для системы — пусто, для остальных — все группы
             * с флагом сопоставления с изделием выгрузки.
             */
            model.addAttribute(
                    "treeLineGroups",
                    importService.treeLineGroups(
                            id, selection.sensorSerialId()
                    )
            );
        }

        return "dispatcher/znp-import/link";
    }

    /**
     * Занесение: создаёт заказы дерева и привязывает их к серийникам
     * заказа покупателя.
     *
     * Отказ возвращает на ту же страницу с тем же заказом и той же
     * парой серийников: сообщение о несовпадении количества относится
     * к выбранному датчику, и диспетчер обязан видеть список пар,
     * чтобы выбрать другую.
     *
     * Комплектовочные операции приходят парами {@code op_<строка>} →
     * идентификатор операции: диспетчер называет операцию каждой
     * позиции дерева, а не полагается на порядок строк файла.
     */
    @PostMapping("/buffer/{id}/attach")
    public String attach(
            @PathVariable("id") Long id,
            @RequestParam(name = "customerOrderId", required = false)
            Long customerOrderId,
            @RequestParam(name = "systemSerialId", required = false)
            Long systemSerialId,
            @RequestParam(name = "sensorSerialId", required = false)
            Long sensorSerialId,
            @RequestParam(name = "all", required = false,
                    defaultValue = "false") boolean showAllOrders,
            @RequestParam Map<String, String> parameters,
            Authentication authentication,
            RedirectAttributes redirectAttributes
    ) {
        try {
            String message = importService.attachToOrder(
                    id, customerOrderId, systemSerialId,
                    sensorSerialId,
                    operationsByRow(parameters), author(authentication)
            );

            redirectAttributes.addFlashAttribute("successMessage", message);

            return "redirect:/dispatcher/znp-import/buffer";
        } catch (
                IllegalArgumentException
                | IllegalStateException exception
        ) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", exception.getMessage()
            );

            String target = "redirect:/dispatcher/znp-import/buffer/"
                    + id + "/link";

            /*
             * Отказ возвращает на ту же страницу в том же режиме
             * просмотра заказов: диспетчер отфильтровал список,
             * получил ошибку по количеству и обязан увидеть тот же
             * список, а не отброшенный фильтром.
             */
            StringBuilder query = new StringBuilder();

            if (customerOrderId != null) {
                query.append("?co=").append(customerOrderId);
            }

            if (sensorSerialId != null) {
                query.append(query.isEmpty() ? "?pair=" : "&pair=")
                        .append(systemSerialId == null
                                ? "" : systemSerialId)
                        .append(":").append(sensorSerialId);
            }

            if (showAllOrders) {
                query.append(query.isEmpty() ? "?all=true" : "&all=true");
            }

            return target + query;
        }
    }

    /* ================================================================
     * Служебное
     * ================================================================ */

    /** Префикс поля выбора операции: {@code op_<идентификатор строки>}. */
    private static final String OPERATION_FIELD = "op_";

    /**
     * Выбор пары серийников на шаге 2: система (может отсутствовать)
     * и датчик.
     */
    private record SerialSelection(
            Long systemSerialId,
            Long sensorSerialId
    ) {
    }

    /**
     * Разбор параметра {@code pair}: «система:датчик».
     *
     * Система в дереве может отсутствовать — тогда строка начинается
     * с двоеточия, и выбирается один датчик. Испорченное значение
     * читается как «ничего не выбрано»: страница просто останется на
     * шаге 2.
     */
    private static SerialSelection parsePair(String pair) {

        if (pair == null || pair.isBlank()) {
            return null;
        }

        int separator = pair.indexOf(':');

        if (separator < 0) {
            return null;
        }

        try {
            String systemPart = pair.substring(0, separator).trim();
            String sensorPart = pair.substring(separator + 1).trim();

            if (sensorPart.isEmpty()) {
                return null;
            }

            Long systemId = systemPart.isEmpty()
                    ? null
                    : Long.valueOf(systemPart);

            return new SerialSelection(
                    systemId,
                    Long.valueOf(sensorPart)
            );
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    /**
     * Выбор операций из формы: строка буфера → операция.
     *
     * Пустые значения отбрасываются: незаполненная позиция означает
     * «операцию не выбирали», и сервис доберёт её сам, а не получит
     * ноль вместо идентификатора.
     */
    private Map<Long, Long> operationsByRow(Map<String, String> parameters) {

        Map<Long, Long> chosen = new LinkedHashMap<>();

        for (Map.Entry<String, String> field : parameters.entrySet()) {

            String name = field.getKey();

            if (!name.startsWith(OPERATION_FIELD)) {
                continue;
            }

            String value = field.getValue();

            if (value == null || value.isBlank()) {
                continue;
            }

            try {
                chosen.put(
                        Long.valueOf(name.substring(OPERATION_FIELD.length())),
                        Long.valueOf(value.trim())
                );
            } catch (NumberFormatException ignored) {
                // Чужое поле с похожим именем или испорченное значение:
                // позиция остаётся без выбора, сервис разберётся.
            }
        }

        return chosen;
    }

    /**
     * Учётная запись диспетчера — автора создаваемых заказов.
     *
     * Берётся запись, а не логин: заказ хранит ФИО автора на момент
     * заведения, и журнал должен показывать человека, а не обезличенный
     * вход.
     */
    private AppUser author(Authentication authentication) {

        if (authentication == null || authentication.getName() == null) {
            return null;
        }

        return userRepository
                .findByUsernameIgnoreCase(authentication.getName())
                .orElse(null);
    }
}
