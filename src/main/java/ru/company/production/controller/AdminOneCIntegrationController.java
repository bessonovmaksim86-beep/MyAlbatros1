package ru.company.production.controller;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import ru.company.production.service.OneCIntegrationService;
import ru.company.production.service.OneCIntegrationService.OneCQueryResult;
import ru.company.production.service.OneCMoveSettingsService;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Раздел «Интеграция с 1С» в модуле администрирования.
 *
 * Первая операция — выборка заказов на производство (ЗП) за период по
 * признаку «закрытые / оформленные». Интерфейс готов к обмену: когда
 * станет известен способ подключения 1С, рядом с выборкой появится
 * реальная отправка вместо текущей заглушки в
 * {@link OneCIntegrationService#sendTo1C}.
 *
 * Выборка идёт GET-формой: период и режим — это фильтр, который
 * администратор вправе повторить кнопкой «назад» или ссылкой с
 * параметрами, как в разделе распределения работ цеха.
 */
@Controller
@RequestMapping("/admin/1c")
@RequiredArgsConstructor
public class AdminOneCIntegrationController {

    private final OneCIntegrationService oneCService;

    /**
     * Реквизиты документа «Перемещение товаров».
     *
     * Настраиваются здесь, а не в {@code application.yml}: склады,
     * счета и режим проведения подбирают при первом пробном
     * оформлении, и менять их должен администратор интерфейсом, а не
     * правкой файла на сервере с перезапуском.
     */
    private final OneCMoveSettingsService moveSettings;

    /**
     * Форма выборки и таблица результатов.
     *
     * Список строк заполняется только когда задан хотя бы один край
     * периода: пустой экран при первом входе не должен выглядеть как
     * «заказов нет» — иначе администратор решит, что база пуста.
     */
    @GetMapping({"", "/"})
    public String index(
            @RequestParam(name = "periodFrom", required = false) String periodFrom,
            @RequestParam(name = "periodTo", required = false) String periodTo,
            @RequestParam(name = "mode", required = false) String mode,
            Model model
    ) {
        model.addAttribute("activePage", "oneCIntegration");

        LocalDate from = parseDate(periodFrom);
        LocalDate to = parseDate(periodTo);
        String selectedMode = normalizeMode(mode);

        model.addAttribute("periodFrom", periodFrom == null ? "" : periodFrom);
        model.addAttribute("periodTo", periodTo == null ? "" : periodTo);
        model.addAttribute("mode", selectedMode);
        model.addAttribute("closedMode", OneCIntegrationService.MODE_CLOSED);
        model.addAttribute("issuedMode", OneCIntegrationService.MODE_ISSUED);

        boolean requested = !isBlank(periodFrom) || !isBlank(periodTo);

        if (requested) {
            OneCQueryResult result = oneCService.loadZp(from, to, selectedMode);

            model.addAttribute("rows", result.rows());
            model.addAttribute("rowCount", result.rows().size());
            model.addAttribute("source", result.source().name());
            model.addAttribute("fromOneC", result.fromOneC());
            model.addAttribute("comStatus", result.comStatus());
        }

        return "admin/1c-integration";
    }

    /**
     * Пробная отправка выбранной выборки в 1С.
     *
     * Сейчас вызывает заглушку: протокол обмена ещё не выбран. Форма
     * POST, потому что операция меняет состояние внешней системы и её
     * нельзя повторять кнопкой «назад» или ссылкой из письма.
     */
    @PostMapping("/send")
    public String send(
            @RequestParam(name = "periodFrom", required = false) String periodFrom,
            @RequestParam(name = "periodTo", required = false) String periodTo,
            @RequestParam(name = "mode", required = false) String mode,
            RedirectAttributes redirectAttributes
    ) {
        LocalDate from = parseDate(periodFrom);
        LocalDate to = parseDate(periodTo);

        if (from == null && to == null) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage",
                    "Укажите хотя бы одну границу периода"
            );

            return "redirect:/admin/1c";
        }

        String selectedMode = normalizeMode(mode);
        OneCQueryResult result = oneCService.loadZp(from, to, selectedMode);

        boolean sent = oneCService.sendTo1C(result.rows());

        redirectAttributes.addFlashAttribute(
                sent ? "successMessage" : "errorMessage",
                sent
                        ? "Отправка в 1С выполнена (записей: " + result.rows().size()
                                + "). Реальная проводка включим после сверки имён метаданных."
                        : "1С недоступна: проверьте, что COM-канал включён и 1С отвечает."
        );

        return redirectWithPeriod(from, to, selectedMode);
    }

    /**
     * Настройки документа «Перемещение товаров»: склады, счета, режим.
     *
     * Отдельная страница внутри раздела, а не блок на странице
     * выборки: выборка читает базу 1С, эти настройки её заполняют, и
     * смешивать просмотр с правкой реквизитов незачем.
     */
    @GetMapping("/move-settings")
    public String moveSettings(Model model) {
        model.addAttribute("activePage", "oneCMoveSettings");
        model.addAttribute("keys", OneCMoveSettingsService.KEYS);
        model.addAttribute("labels", OneCMoveSettingsService.LABELS);
        model.addAttribute("flags", OneCMoveSettingsService.FLAGS);
        model.addAttribute("values", moveSettings.loadAll());

        return "admin/1c-move-settings";
    }

    /**
     * Сохраняет настройки перемещения.
     *
     * Значения собирают по списку ключей, а не берут все параметры
     * запроса: в них попадает и токен защиты, а неизвестный ключ в
     * таблице настроек означал бы молчаливое сохранение мусора.
     *
     * Признаки читают по наличию параметра, а не по его тексту:
     * неотмеченный чекбокс не отправляется вообще, и «снято»
     * отличают от «включено» именно по отсутствию.
     */
    @PostMapping("/move-settings")
    public String saveMoveSettings(
            @RequestParam Map<String, String> parameters,
            RedirectAttributes redirectAttributes
    ) {
        Map<String, String> values = new LinkedHashMap<>();

        for (String key : OneCMoveSettingsService.KEYS) {
            values.put(key, OneCMoveSettingsService.FLAGS.contains(key)
                    ? String.valueOf(parameters.containsKey(key))
                    : parameters.getOrDefault(key, "").trim());
        }

        moveSettings.saveAll(values);

        redirectAttributes.addFlashAttribute(
                "successMessage",
                "Реквизиты перемещения сохранены"
        );

        return "redirect:/admin/1c/move-settings";
    }

    /**
     * Возврат на страницу с теми же параметрами выборки: после POST
     * администратор обязан увидеть тот же список, который отправлял.
     */
    private static String redirectWithPeriod(LocalDate from, LocalDate to, String mode) {
        StringBuilder target = new StringBuilder("redirect:/admin/1c?mode=").append(mode);

        if (from != null) {
            target.append("&periodFrom=").append(from);
        }

        if (to != null) {
            target.append("&periodTo=").append(to);
        }

        return target.toString();
    }

    /** Дата из поля {@code type="date"}: пусто или сбой формата — {@code null}. */
    private static LocalDate parseDate(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }

        try {
            return LocalDate.parse(value.trim());
        } catch (Exception exception) {
            return null;
        }
    }

    /** Режим: закрытые либо оформленные; любое иное значение — оформленные. */
    private static String normalizeMode(String mode) {
        return OneCIntegrationService.MODE_CLOSED.equalsIgnoreCase(
                mode == null ? "" : mode.trim()
        )
                ? OneCIntegrationService.MODE_CLOSED
                : OneCIntegrationService.MODE_ISSUED;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
