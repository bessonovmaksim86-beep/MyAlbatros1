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
 *       производственного заказа к выпуску и датчику.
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
     * Выбор разбит на три шага одними GET-ами: список датчиков зависит
     * от выбранного выпуска, а список комплектовочных операций — от
     * выбранного датчика. Держать эти зависимости на странице без
     * перезапроса значило бы иметь второй источник истины о выпусках.
     * Параметры {@code zp} и {@code serial} и есть эти выборы: без
     * {@code zp} страница показывает только выпуски, с ним — датчики,
     * с {@code serial} — операции выбранного датчика.
     *
     * Разбор дерева показывается всегда, а не по кнопке: диспетчер
     * привязывает головной заказ, а входящие распределяются
     * автоматически, и он обязан видеть заранее, чем система считает
     * каждый входящий и что из этого не расшифровалось.
     *
     * Параметр {@code all} снимает фильтр выпусков: когда подходящих
     * не нашлось, диспетчер должен иметь возможность увидеть весь
     * список и понять причину своими глазами, а не остаться перед
     * пустым селектом.
     */
    @GetMapping("/buffer/{id}/link")
    public String link(
            @PathVariable("id") Long id,
            @RequestParam(name = "zp", required = false) Long releaseId,
            @RequestParam(name = "serial", required = false) Long serialId,
            @RequestParam(name = "all", required = false,
                    defaultValue = "false") boolean showAllReleases,
            Model model,
            RedirectAttributes redirectAttributes
    ) {
        model.addAttribute("activePage", "znpImport");

        int demand;

        try {
            /*
             * Проверка порядка привязки стоит до рендера: страница
             * выбора выпуска бессмысленна для входящего заказа, пока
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
             * Строка датчика дерева: с ней сопоставляется выбранный
             * номер изделия, и диспетчер обязан видеть, к какому ЗНП
             * дерева он привязывает номер, — иначе номер выпуска и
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

        ZnpImportService.ReleaseFilter filter =
                importService.filterReleases(id, showAllReleases);

        model.addAttribute("releases", filter.releases());
        model.addAttribute("hiddenReleases", filter.hidden());
        model.addAttribute("allReleases", showAllReleases);

        if (releaseId != null) {
            model.addAttribute("selectedReleaseId", releaseId);

            model.addAttribute(
                    "serials",
                    importService.serialOptions(releaseId, demand)
            );
        }

        /*
         * Операции показываются только у выбранного датчика: свободный
         * набор принадлежит конкретному серийнику, и другой датчик того
         * же выпуска имеет другой маршрут.
         */
        if (serialId != null) {
            model.addAttribute("selectedSerialId", serialId);
            model.addAttribute(
                    "operations",
                    importService.kittingOperationOptions(serialId)
            );
        }

        return "dispatcher/znp-import/link";
    }

    /**
     * Занесение: создаёт заказы дерева и вкладывает их в датчик.
     *
     * Отказ возвращает на ту же страницу с тем же выпуском и датчиком:
     * сообщение о несовпадении количества относится к выбранному
     * датчику, и диспетчер обязан видеть список датчиков, чтобы выбрать
     * другой.
     *
     * Комплектовочные операции приходят парами {@code op_<строка>} →
     * идентификатор операции: диспетчер называет операцию каждой
     * позиции дерева, а не полагается на порядок строк файла.
     */
    @PostMapping("/buffer/{id}/attach")
    public String attach(
            @PathVariable("id") Long id,
            @RequestParam(name = "releaseId", required = false) Long releaseId,
            @RequestParam(name = "serialId", required = false) Long serialId,
            @RequestParam(name = "all", required = false,
                    defaultValue = "false") boolean showAllReleases,
            @RequestParam Map<String, String> parameters,
            Authentication authentication,
            RedirectAttributes redirectAttributes
    ) {
        try {
            String message = importService.attachToRelease(
                    id, releaseId, serialId,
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
             * просмотра выпусков: диспетчер отфильтровал список,
             * получил ошибку по количеству и обязан увидеть тот же
             * список, а не отброшенный фильтром.
             */
            String query = releaseId == null ? "" : "?zp=" + releaseId;

            if (serialId != null) {
                query += query.isEmpty() ? "?serial=" + serialId
                        : "&serial=" + serialId;
            }

            if (showAllReleases) {
                query += query.isEmpty() ? "?all=true" : "&all=true";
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
