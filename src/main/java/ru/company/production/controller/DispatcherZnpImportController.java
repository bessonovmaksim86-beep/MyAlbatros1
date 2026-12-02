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
import ru.company.production.entity.AppUser;
import ru.company.production.entity.ZnpImportKind;
import ru.company.production.repository.UserRepository;
import ru.company.production.service.ZnpImportService;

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

    /**
     * Страница загрузки выгрузки.
     *
     * Счётчик необработанных строк берётся из {@code DispatcherViewAdvice}:
     * он нужен и боковому меню, и этой странице, и просить его дважды
     * значило бы расходиться в цифре при первой же правке отбора.
     */
    @GetMapping({"", "/"})
    public String upload(Model model) {

        model.addAttribute("activePage", "znpImport");

        return "dispatcher/znp-import/upload";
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
     * Перечень видов кладётся здесь, а не в {@code DispatcherViewAdvice}:
     * селектор вида есть только на этой странице, и меню его не
     * использует.
     */
    @GetMapping("/buffer")
    public String buffer(Model model) {

        model.addAttribute("activePage", "znpImport");

        model.addAttribute(
                "queue", importService.pendingQueue()
        );
        model.addAttribute("kinds", ZnpImportKind.values());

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
     * Выбор разбит на два шага одним GET-ом: список датчиков зависит от
     * выбранного выпуска, а обновлять его без перезапроса страницы
     * значит держать на странице второй источник истины о выпусках.
     * Параметр {@code zp} и есть этот выбор: без него страница показывает
     * только выпуски, с ним — датчики выбранного выпуска.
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
            @RequestParam(name = "all", required = false,
                    defaultValue = "false") boolean showAllReleases,
            Model model,
            RedirectAttributes redirectAttributes
    ) {
        model.addAttribute("activePage", "znpImport");

        int needed;

        try {
            /*
             * Проверка порядка привязки стоит до рендера: страница
             * выбора выпуска бессмысленна для входящего заказа, пока
             * не привязан его головной, а прямой заход по ссылке
             * ничего бы не остановил.
             */
            importService.requireAttachable(id);

            model.addAttribute("row", importService.pendingView(id));

            needed = importService.treeSize(id);

            model.addAttribute("tree", importService.treeBreakdown(id));
        } catch (
                IllegalArgumentException
                | IllegalStateException exception
        ) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage", exception.getMessage()
            );

            return "redirect:/dispatcher/znp-import/buffer";
        }

        model.addAttribute("treeSize", needed);

        ZnpImportService.ReleaseFilter filter =
                importService.filterReleases(id, showAllReleases);

        model.addAttribute("releases", filter.releases());
        model.addAttribute("hiddenReleases", filter.hidden());
        model.addAttribute("allReleases", showAllReleases);

        if (releaseId != null) {
            model.addAttribute("selectedReleaseId", releaseId);

            model.addAttribute(
                    "serials",
                    importService.serialOptions(releaseId, needed)
            );
        }

        return "dispatcher/znp-import/link";
    }

    /**
     * Привязка: создаёт заказы дерева и вкладывает их в датчик.
     *
     * Отказ возвращает на ту же страницу с тем же выпуском: сообщение
     * о несовпадении количества относится к выбранному датчику, и
     * диспетчер обязан видеть список датчиков, чтобы выбрать другой.
     */
    @PostMapping("/buffer/{id}/attach")
    public String attach(
            @PathVariable("id") Long id,
            @RequestParam(name = "releaseId", required = false) Long releaseId,
            @RequestParam(name = "serialId", required = false) Long serialId,
            @RequestParam(name = "all", required = false,
                    defaultValue = "false") boolean showAllReleases,
            Authentication authentication,
            RedirectAttributes redirectAttributes
    ) {
        try {
            String message = importService.attachToRelease(
                    id, releaseId, serialId, author(authentication)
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

            if (showAllReleases) {
                query += query.isEmpty() ? "?all=true" : "&all=true";
            }

            return target + query;
        }
    }

    /* ================================================================
     * Служебное
     * ================================================================ */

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
