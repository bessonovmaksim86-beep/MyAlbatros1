package ru.company.production.controller;

import jakarta.persistence.EntityNotFoundException;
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
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import ru.company.production.dto.OrderImportManualForm;
import ru.company.production.config.OneCAgentProperties;
import ru.company.production.entity.AppUser;
import ru.company.production.entity.OneCReport;
import ru.company.production.entity.OneCReportKind;
import ru.company.production.entity.OrderImportDestination;
import ru.company.production.entity.OrderImportRow;
import ru.company.production.repository.UserRepository;
import ru.company.production.service.OneCAgentService;
import ru.company.production.service.OneCReportPeriod;
import ru.company.production.service.OneCReportService;
import ru.company.production.service.OrderImportService;

import java.time.LocalDate;
import java.util.List;

/**
 * Раздел диспетчера «Импорт ордеров из 1С».
 *
 * Раздел двухстадийный, как соседний импорт ЗНП, и это отражено в
 * адресах:
 *
 *   {@code /dispatcher/order-import} — выгрузка: загрузка файла
 *       «Поступление товаров и услуг» и разбор его в буфер;
 *   {@code /dispatcher/order-import/buffer} — очередь необработанных
 *       позиций, где диспетчер назначает изделие и проводит строку.
 *
 * Разделение намеренное: проведение черновика прихода резервирует за
 * складом диапазон серийных номеров, и снять его задним числом нельзя
 * без следа в реестре. Поэтому разбор файла документов не создаёт — их
 * порождает только явное проведение строки человеком, который увидел,
 * чем система посчитала каждую позицию.
 *
 * Импорт выполняется POST-ом: он меняет состояние буфера, и повтор
 * операции кнопкой «назад» удвоил бы очередь. Проведение, пропуск и
 * возврат — тоже POST по той же причине.
 */
@Controller
@RequestMapping("/dispatcher/order-import")
@RequiredArgsConstructor
public class DispatcherOrderImportController {

    private final OrderImportService importService;
    private final UserRepository userRepository;

    /** Каталог отчётов 1С: названия выбора и подписи партий. */
    private final OneCReportService reportService;

    /** Агент 1С на рабочем месте: копирует отчёт без участия человека. */
    private final OneCAgentService agentService;

    /** Настройки агента: кнопка показывается только когда он включён. */
    private final OneCAgentProperties agentProperties;

    /**
     * Ручная позиция: показать пустую форму.
     *
     * Выгрузка — основной путь, но диспетчер не обязан ждать файл:
     * телефонный звонок поставщика, бумага без 1С-документа,
     * исправление строки, которую парсер не узнал — всё это
     * оформляется этой формой, а не правкой таблицы буфера.
     */
    @GetMapping("/manual")
    public String manual(Model model) {

        model.addAttribute("activePage", "orderImport");
        model.addAttribute("manualForm",
                new OrderImportManualForm());
        model.addAttribute("reports",
                reportService.enabledOf(OneCReportKind.ORDER));
        model.addAttribute("oneCAgentEnabled", agentProperties.isReady());

        return "dispatcher/order-import/upload";
    }

    /**
     * Ручная позиция: сохранить и положить в очередь.
     *
     * Тот же путь, что POST-загрузка файла: строка проходит проверку
     * на повтор, получает направление и уходит в ту же очередь.
     */
    @PostMapping("/manual")
    public String manual(
            @ModelAttribute("manualForm") OrderImportManualForm form,
            Authentication authentication,
            RedirectAttributes redirectAttributes
    ) {
        try {
            OrderImportRow row = importService.addManualRow(form);

            redirectAttributes.addFlashAttribute(
                    "successMessage",
                    "Позиция «" + row.getProductName() + "» добавлена в "
                            + "очередь"
            );
        } catch (
                IllegalArgumentException
                | IllegalStateException exception
        ) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", exception.getMessage()
            );
        }

        return "redirect:/dispatcher/order-import/buffer";
    }

    /**
     * Страница загрузки выгрузки.
     *
     * Счётчик необработанных позиций берётся из
     * {@code DispatcherViewAdvice}: он нужен и боковому меню, и этой
     * странице, и просить его дважды значило бы расходиться в цифре.
     */
    @GetMapping({"", "/"})
    public String upload(Model model) {

        model.addAttribute("activePage", "orderImport");
        model.addAttribute("reports",
                reportService.enabledOf(OneCReportKind.ORDER));
        model.addAttribute("oneCAgentEnabled", agentProperties.isReady());

        return "dispatcher/order-import/upload";
    }

    /**
     * Вставка данных из буфера обмена и разбор их в буфер очереди.
     *
     * Путь равноправный файлу: оператор копирует табличный документ
     * отчёта прямо из окна 1С, когда сохранять книгу некуда. Разбор,
     * сверка со справочником и деление на приход склада и заявку БВК —
     * те же, что у файла.
     *
     * Причина отказа возвращает на страницу загрузки с сохранённой
     * вставкой: набранное или скопированное не должно пропасть из-за
     * невыбранного отчёта.
     */
    @PostMapping("/paste")
    public String paste(
            @RequestParam(name = "text", required = false) String text,
            @RequestParam(name = "reportId", required = false) Long reportId,
            RedirectAttributes redirectAttributes
    ) {
        String reportTitle = reportService.titleOf(reportId);

        try {
            OrderImportService.ImportSummary summary =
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

            return "redirect:/dispatcher/order-import";
        }

        return "redirect:/dispatcher/order-import/buffer";
    }

    /**
     * Загрузка отчёта через агент 1С: без копирования и вставки.
     *
     * Агент на компьютере диспетчера сам находит окно отчёта, копирует
     * табличный документ и возвращает текст. Диспетчеру остаётся
     * выбрать отчёт в списке и нажать одну кнопку.
     *
     * Название отчёта обязательно: агент ищет окно 1С по заголовку, и
     * без названия он не знает, какую из открытых таблиц копировать.
     * Пустой выбор — отказ с подсказкой, а не догадка.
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

            return "redirect:/dispatcher/order-import";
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

            OrderImportService.ImportSummary summary =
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

            return "redirect:/dispatcher/order-import";
        }

        return "redirect:/dispatcher/order-import/buffer";
    }
    @PostMapping("/upload")
    public String upload(
            @RequestParam("file") MultipartFile file,
            Authentication authentication,
            RedirectAttributes redirectAttributes
    ) {
        try {
            OrderImportService.ImportSummary summary =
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

            return "redirect:/dispatcher/order-import";
        }

        return "redirect:/dispatcher/order-import/buffer";
    }

    /**
     * Очередь необработанных позиций.
     *
     * Список ячеек кладётся здесь, а не в {@code DispatcherViewAdvice}:
     * селектор изделия есть только на этой странице, и меню его не
     * использует.
     */
    @GetMapping("/buffer")
    public String buffer(Model model) {

        model.addAttribute("activePage", "orderImport");

        /*
         * Подсборки идут отдельным списком, и очередь их не содержит.
         * Строка «Подсборка ЯПР56М» — не комплектующая и не ячейка из
         * справочника в том же смысле: её сдают на склад как узел, и
         * диспетчеру нужно видеть такие позиции собрал вместе, а не
         * искать их среди строк комплектации.
         */
        List<OrderImportRow> pending = importService.pendingQueue();

        model.addAttribute("queue", pending.stream()
                .filter(row -> !row.isSubassembly())
                .toList());
        model.addAttribute("subassemblies", pending.stream()
                .filter(OrderImportRow::isSubassembly)
                .toList());

        model.addAttribute("skipped", importService.skippedQueue());
        model.addAttribute("questionable",
                importService.questionableQueue());
        model.addAttribute("batches", importService.pendingBatches());
        model.addAttribute("cells", importService.cellOptions());

        return "dispatcher/order-import/buffer";
    }

    /**
     * Назначение позиции: диспетчер выбирает ячейку или снимает её,
     * возвращая строку в комплектующие.
     */
    @PostMapping("/buffer/{id}/assign")
    public String assign(
            @PathVariable("id") Long id,
            @RequestParam(name = "classifierId", required = false)
            Long classifierId,
            RedirectAttributes redirectAttributes
    ) {
        try {
            importService.assignClassifier(id, classifierId);
        } catch (
                IllegalArgumentException
                | IllegalStateException
                | EntityNotFoundException exception
        ) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", exception.getMessage()
            );
        }

        return "redirect:/dispatcher/order-import/buffer";
    }

    /**
     * Провести позицию: склад получает черновик прихода, БВК — заявку.
     *
     * Возврат всегда в очередь: позиции проводят по одной, и диспетчер
     * продолжает с того места списка, где остановился.
     */
    @PostMapping("/buffer/{id}/process")
    public String process(
            @PathVariable("id") Long id,
            Authentication authentication,
            RedirectAttributes redirectAttributes
    ) {
        try {
            OrderImportRow row = importService.process(id,
                    author(authentication));

            redirectAttributes.addFlashAttribute(
                    "successMessage",
                    row.getDestination() == OrderImportDestination.CELL
                            ? "Складу передан черновик оприходования: «"
                                    + row.getProductName() + "»"
                            : "Заявка входного контроля создана: «"
                                    + row.getProductName() + "»"
            );
        } catch (
                IllegalArgumentException
                | IllegalStateException
                | EntityNotFoundException exception
        ) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", exception.getMessage()
            );
        }

        return "redirect:/dispatcher/order-import/buffer";
    }

    /**
     * Провести загрузку целиком.
     *
     * Отказ по одной строке не откатывает остальные: диспетчер видит
     * список неудач в общем сообщении и правит их построчно.
     */
    @PostMapping("/buffer/process-all")
    public String processAll(
            @RequestParam(name = "batchKey", required = false) String batchKey,
            Authentication authentication,
            RedirectAttributes redirectAttributes
    ) {
        try {
            OrderImportService.ProcessSummary summary =
                    importService.processBatch(batchKey,
                            author(authentication));

            if (summary.clean()) {
                redirectAttributes.addFlashAttribute(
                        "successMessage", summary.message()
                );
            } else {
                redirectAttributes.addFlashAttribute(
                        "errorMessage", summary.message()
                );
            }
        } catch (
                IllegalArgumentException
                | IllegalStateException exception
        ) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", exception.getMessage()
            );
        }

        return "redirect:/dispatcher/order-import/buffer";
    }

    /**
     * Провести все позиции под вопросом.
     *
     * Позиции без товарной накладной, которые справочник не назвал
     * ячейкой, в общей очереди не проводятся: диспетчер решает их
     * разом, и кнопка одна на весь блок. Отказ по одной строке
     * называется в сообщении, остальные проводятся.
     */
    @PostMapping("/buffer/process-questionable")
    public String processQuestionable(
            Authentication authentication,
            RedirectAttributes redirectAttributes
    ) {
        try {
            OrderImportService.ProcessSummary summary =
                    importService.processQuestionable(
                            author(authentication));

            if (summary.clean()) {
                redirectAttributes.addFlashAttribute(
                        "successMessage",
                        "Позиции под вопросом проведены: "
                                + summary.processed()
                );
            } else {
                redirectAttributes.addFlashAttribute(
                        "errorMessage", summary.message()
                );
            }
        } catch (
                IllegalArgumentException
                | IllegalStateException exception
        ) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", exception.getMessage()
            );
        }

        return "redirect:/dispatcher/order-import/buffer";
    }

    /**
     * Пропуск позиции: она есть в выгрузке, но документ не нужен.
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
                | IllegalStateException
                | EntityNotFoundException exception
        ) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", exception.getMessage()
            );
        }

        return "redirect:/dispatcher/order-import/buffer";
    }

    /**
     * Возврат пропущенной позиции в очередь.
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
                | IllegalStateException
                | EntityNotFoundException exception
        ) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", exception.getMessage()
            );
        }

        return "redirect:/dispatcher/order-import/buffer";
    }

    /**
     * Очистка буфера: убрать из очереди всё, что ещё не проведено.
     *
     * Нужна, когда выгрузка оказалась не той (не тот лист, не тот
     * период) и очередь проще занести заново, чем разбирать её по
     * строчно. Проведённые строки остаются: под ними создан черновик
     * прихода или заявка БВК.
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
                                    + ". Проведённые позиции остались."
            );
        } catch (
                IllegalArgumentException
                | IllegalStateException exception
        ) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", exception.getMessage()
            );
        }

        return "redirect:/dispatcher/order-import/buffer";
    }

    /* ================================================================
     * Служебное
     * ================================================================ */

    /**
     * Учётная запись диспетчера — автора создаваемых документов.
     *
     * Берётся запись, а не логин: и партия прихода, и заявка журнала
     * подписывают человеком, и журнал обязан показывать его фамилию.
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
