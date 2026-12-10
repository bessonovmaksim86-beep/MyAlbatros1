package ru.company.production.service;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.company.production.dto.OneCReportForm;
import ru.company.production.entity.OneCReport;
import ru.company.production.entity.OneCReportKind;
import ru.company.production.repository.OneCReportRepository;   

import java.time.LocalDate;
import java.util.List;

/**
 * Каталог отчётов 1С: какие отчёты есть и как они называются.
 *
 * Названия отчётов держат в 1С и меняют там: отчёт переименовывают,
 * заводят второй вариант на другой период. Чтобы каждое такое изменение
 * не кончало правкой кода, список живёт в таблице, а страница диспетчера
 * берёт названия отсюда. Разбор при этом выбирается по {@code
 * parserKind}, а не по названию: название — текст, и полагаться на него
 * в выборе парсера значило бы потерять заказы при опечатке.
 */
@Service
@RequiredArgsConstructor
public class OneCReportService {

    private final OneCReportRepository reportRepository;

    /** Все отчёты — экран администратора (и скрытые тоже). */
    @Transactional(readOnly = true)
    public List<OneCReport> all() {
        return reportRepository.findAllOrdered();
    }

    /** Включённые отчёты выбора диспетчера. */
    @Transactional(readOnly = true)
    public List<OneCReport> enabled() {
        return reportRepository.findEnabledOrdered();
    }

    /** Включённые отчёты конкретного разбора — выбор на странице импорта. */
    @Transactional(readOnly = true)
    public List<OneCReport> enabledOf(OneCReportKind kind) {
        return reportRepository.findEnabledOfKind(kind);
    }

    /**
     * Название отчёта по идентификатору выбора; {@code null}, если
     * строки нет или выбор не пришёл.
     *
     * Отсутствующая строка не отказ: партию в буфере подписывает то, что
     * удалось узнать, а вставка не обязана падать из-за удалённого после
     * загрузки отчёта.
     */
    @Transactional(readOnly = true)
    public String titleOf(Long id) {

        if (id == null) {
            return null;
        }

        return reportRepository.findById(id)
                .map(OneCReport::getTitle)
                .orElse(null);
    }

    /**
     * Строка каталога по идентификатору выбора; {@code null}, если её
     * нет.
     *
     * Нужна страницам импорта: из одной строки берутся и название для
     * подписи партии, и путь в меню 1С, и кнопка формирования, чтобы
     * агент открыл отчёт сам.
     */
    @Transactional(readOnly = true)
    public OneCReport reportOf(Long id) {

        if (id == null) {
            return null;
        }

        return reportRepository.findById(id).orElse(null);
    }

    /**
     * Завести отчёт.
     *
     * Метку (code) можно не задавать: тогда она берётся автоматически.
     * Нужна она тогда, когда партию в 1С сверяют с отчётом по стабильной
     * метке, а название к тому времени уже менялось.
     */
    @Transactional
    public OneCReport create(OneCReportForm form) {

        String name = requireTitle(form.title());
        OneCReportKind parserKind = OneCReportKind.of(form.parserKind());
        String stableCode = normalizeCode(form.code());

        if (reportRepository.existsByCodeIgnoreCase(stableCode)) {
            throw new IllegalArgumentException(
                    "Отчёт с меткой «" + stableCode + "» уже есть: выберите "
                            + "другую метку или правьте существующую строку"
            );
        }

        OneCReport report = new OneCReport();

        report.setCode(stableCode);
        report.setTitle(name);
        report.setParserKind(parserKind);
        report.setHint(trimToNull(form.hint()));
        report.setMenuPath(normalizeMenuPath(form.menuPath()));
        report.setFormAction(normalizeFormAction(form.formAction()));
        report.setSetupChoice(normalizeSetupChoice(form.setupChoice()));
        report.setPeriodRule(normalizePeriodRule(form.periodRule()));
        report.setEnabled(form.enabled());
        report.setSortNo(parseSort(form.sortNo()));

        return reportRepository.save(report);
    }

    /**
     * Правка отчёта: название, разбор, пояснение, шаги открытия,
     * период, порядок и видимость.
     *
     * Метку не меняют: по ней партии связываются с отчётом, и правка
     * метки разорвала бы уже оформленные загрузки.
     */
    @Transactional
    public OneCReport update(Long id, OneCReportForm form) {

        OneCReport report = require(id);

        report.setTitle(requireTitle(form.title()));
        report.setParserKind(OneCReportKind.of(form.parserKind()));
        report.setHint(trimToNull(form.hint()));
        report.setMenuPath(normalizeMenuPath(form.menuPath()));
        report.setFormAction(normalizeFormAction(form.formAction()));
        report.setSetupChoice(normalizeSetupChoice(form.setupChoice()));
        report.setPeriodRule(normalizePeriodRule(form.periodRule()));
        report.setSortNo(parseSort(form.sortNo()));
        report.setEnabled(form.enabled());

        return reportRepository.save(report);
    }

    /** Показать или скрыть отчёт у диспетчера, не удаляя строку. */
    @Transactional
    public void toggle(Long id) {
        OneCReport report = require(id);

        report.setEnabled(!report.isEnabled());

        reportRepository.save(report);
    }

    /**
     * Удалить строку каталога.
     *
     * Партии в буфере отчёта не теряются: они подписаны названием, а не
     * ссылкой на строку. Скрывают чаще — отчёт остаётся в истории.
     */
    @Transactional
    public void delete(Long id) {
        reportRepository.delete(require(id));
    }

    /* ================================================================
     * Служебное
     * ================================================================ */

    private OneCReport require(Long id) {
        return reportRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Строка каталога отчётов не найдена"
                ));
    }

    /** Название обязательно: без него выбор диспетчера пуст по смыслу. */
    private static String requireTitle(String title) {

        String name = trimToNull(title);

        if (name == null) {
            throw new IllegalArgumentException(
                    "Укажите название отчёта так, как оно сохранено в 1С"
            );
        }

        return name.length() <= 200 ? name : name.substring(0, 200);
    }

    /**
     * Метка: нижний регистр, без пробелов; пустая — автоматная.
     *
     * Автоматная метка собирается по счётчику строк: администратор не
     * обязан выдумывать техническое имя, когда ему нужно просто добавить
     * отчёт в список.
     */
    private String normalizeCode(String code) {

        String value = trimToNull(code);

        if (value == null) {
            return nextAutoCode();
        }

        String normalized = value.toLowerCase()
                .replaceAll("\\s+", "-")
                .replaceAll("[^0-9a-zа-я._-]", "");

        if (normalized.isBlank()) {
            throw new IllegalArgumentException(
                    "Метка отчёта должна состоять из букв, цифр, точки или "
                            + "дефиса"
            );
        }

        return normalized.length() <= 40 ? normalized : normalized.substring(0, 40);
    }

    /** Первая свободная автоматная метка: {@code report-1}, {@code report-2}. */
    private String nextAutoCode() {

        long taken = reportRepository.count();

        String candidate;

        do {
            candidate = "report-" + (++taken);
        } while (reportRepository.existsByCodeIgnoreCase(candidate));

        return candidate;
    }

    /** Порядок вывода; непонятное значение — в конец (0). */
    private static int parseSort(String sortNo) {

        String value = trimToNull(sortNo);

        if (value == null) {
            return 0;
        }

        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    /**
     * Путь меню: пункты через вертикальную черту.
     *
     * Администратор может набрать путь стрелками («Отчеты → 1 znp») или
     * в стиле проводника — разделители приводятся к одному виду, чтобы
     * агент получал стабильный формат и не зависел от того, как человек
     * привык записывать путь.
     */
    private static String normalizeMenuPath(String menuPath) {

        String value = trimToNull(menuPath);

        if (value == null) {
            return null;
        }

        String[] segments = value
                .replace("→", "|")
                .replace("->", "|")
                .split("\\|");

        StringBuilder normalized = new StringBuilder();

        for (String segment : segments) {

            String trimmed = segment.trim();

            if (trimmed.isEmpty()) {
                continue;
            }

            if (normalized.length() > 0) {
                normalized.append('|');
            }

            normalized.append(trimmed);
        }

        if (normalized.length() == 0) {
            return null;
        }

        return normalized.length() <= 500
                ? normalized.toString()
                : normalized.substring(0, 500);
    }

    /** Кнопка формирования: пусто — агент возьмёт «Сформировать». */
    private static String normalizeFormAction(String formAction) {

        String value = trimToNull(formAction);

        if (value == null) {
            return null;
        }

        return value.length() <= 100 ? value : value.substring(0, 100);
    }

    /**
     * Выбор сохранённой настройки: «кнопка|значение».
     *
     * Пустая строка, одно слово или пустое значение после черты
     * означают «шага нет»: без пары шаг выполнить нечем, и лучше не
     * обещать его агенту, чем отправить его нажимать кнопку в пустоту.
     */
    private static String normalizeSetupChoice(String setupChoice) {

        String value = trimToNull(setupChoice);

        if (value == null) {
            return null;
        }

        String[] parts = value.split("\\|", 2);

        String button = parts[0].trim();
        String choice = parts.length > 1 ? parts[1].trim() : "";

        if (button.isEmpty() || choice.isEmpty()) {
            return null;
        }

        String normalized = button + "|" + choice;

        return normalized.length() <= 200
                ? normalized
                : normalized.substring(0, 200);
    }

    /**
     * Правило периода: проверяется сразу при сохранении.
     *
     * Опечатка в слове («мест») иначе всплыла бы только тогда, когда
     * диспетчер нажал кнопку, — то есть не у того человека и не в тот
     * момент, когда её легко исправить.
     */
    private static String normalizePeriodRule(String periodRule) {

        String value = trimToNull(periodRule);

        if (value == null) {
            return null;
        }

        OneCReportPeriod.validate(value, LocalDate.now());

        return value.length() <= 200 ? value : value.substring(0, 200);
    }

    private static String trimToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
