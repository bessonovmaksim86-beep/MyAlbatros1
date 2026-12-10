package ru.company.production.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import ru.company.production.dto.OneCReportForm;
import ru.company.production.entity.OneCReport;
import ru.company.production.entity.OneCReportKind;
import ru.company.production.repository.OneCReportRepository;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Каталог отчётов 1С: названия, разбор и видимость.
 *
 * <p>Смысл теста в том, что название — текст из 1С, а разбор — выбор
 * из двух. Если разрешить строку каталога без разбора, вставка данных
 * такого отчёта ушла бы в неизвестный документ, и заметено это было бы
 * только в очереди, где вместо заказов стоят поступления. Поэтому
 * неизвестный разбор отклоняется, а не подменяется первым попавшимся.
 *
 * <p>Второй смысл — метка. Она переживает переименование отчёта, и две
 * строки с одной меткой означали бы два разных разбора для одного
 * имени в подписи партии.
 *
 * <p>Третий — период. В каталоге хранится правило, а не даты: даты
 * устарели бы на следующий день. Поэтому правило проверяется при
 * сохранении, а не в момент нажатия кнопки диспетчером.
 */
@ExtendWith(MockitoExtension.class)
class OneCReportServiceTest {

    @Mock
    private OneCReportRepository reportRepository;

    private OneCReportService service;

    @BeforeEach
    void setUp() {
        service = new OneCReportService(reportRepository);
    }

    /** Строка каталога, как её заводит миграция. */
    private static OneCReport stored(long id, String code, String title) {

        OneCReport report = new OneCReport();

        report.setId(id);
        report.setCode(code);
        report.setTitle(title);
        report.setParserKind(OneCReportKind.ZNP);
        report.setSortNo(10);
        report.setEnabled(true);

        return report;
    }

    /** Форма с заполненными только нужными полями. */
    private static OneCReportForm form(
            String code,
            String title,
            String kind,
            String hint,
            String menu,
            String action,
            String setup,
            String period,
            String sort,
            boolean enabled
    ) {
        return new OneCReportForm(code, title, kind, hint, menu, action,
                setup, period, sort, enabled);
    }

    @Test
    @DisplayName("Новый отчёт берёт название и разбор из формы")
    void createsReportWithTitleAndKind() {

        when(reportRepository.existsByCodeIgnoreCase(anyString()))
                .thenReturn(false);

        service.create(form("znp-month", "1 znp", "znp", "заказы цеха",
                "Отчеты|1 znp", "Сформировать", "Выбрать|ZNP", null,
                "5", true));

        ArgumentCaptor<OneCReport> saved =
                ArgumentCaptor.forClass(OneCReport.class);

        verify(reportRepository).save(saved.capture());

        assertEquals("1 znp", saved.getValue().getTitle());
        assertEquals(OneCReportKind.ZNP, saved.getValue().getParserKind());
        assertEquals("заказы цеха", saved.getValue().getHint());
        assertEquals("Отчеты|1 znp", saved.getValue().getMenuPath());
        assertEquals("Сформировать", saved.getValue().getFormAction());
        assertEquals("Выбрать|ZNP", saved.getValue().getSetupChoice());
        assertEquals(5, saved.getValue().getSortNo());
        assertTrue(saved.getValue().isEnabled());
    }

    @Test
    @DisplayName("Путь в меню приводится к одному разделителю")
    void normalizesMenuPath() {

        when(reportRepository.existsByCodeIgnoreCase(anyString()))
                .thenReturn(false);

        service.create(form("znp", "1 znp", "ZNP", null,
                "  Отчеты →  1 znp  ", "   ", null, null, null, true));

        ArgumentCaptor<OneCReport> saved =
                ArgumentCaptor.forClass(OneCReport.class);

        verify(reportRepository).save(saved.capture());

        assertEquals("Отчеты|1 znp", saved.getValue().getMenuPath());
        assertNull(saved.getValue().getFormAction(),
                "пустая кнопка — не текст, а «по умолчанию»");
    }

    @Test
    @DisplayName("Метка приводится к стабильному виду")
    void normalizesCode() {

        when(reportRepository.existsByCodeIgnoreCase("1-znp")).thenReturn(false);

        service.create(form("  1 ZNP ", "1 znp", "ZNP", null,
                null, null, null, null, null, true));

        ArgumentCaptor<OneCReport> saved =
                ArgumentCaptor.forClass(OneCReport.class);

        verify(reportRepository).save(saved.capture());

        assertEquals("1-znp", saved.getValue().getCode());
    }

    @Test
    @DisplayName("Без метки она берётся автоматом и не повторяется")
    void generatesFreeCode() {

        when(reportRepository.count()).thenReturn(2L);
        when(reportRepository.existsByCodeIgnoreCase("report-3"))
                .thenReturn(true);
        when(reportRepository.existsByCodeIgnoreCase("report-4"))
                .thenReturn(false);

        service.create(form(null, "приход", "ORDER", null,
                null, null, null, null, null, true));

        ArgumentCaptor<OneCReport> saved =
                ArgumentCaptor.forClass(OneCReport.class);

        verify(reportRepository).save(saved.capture());

        assertEquals("report-4", saved.getValue().getCode());
    }

    @Test
    @DisplayName("Два отчёта с одной меткой не заводятся")
    void refusesDuplicatedCode() {

        when(reportRepository.existsByCodeIgnoreCase("znp")).thenReturn(true);

        IllegalArgumentException exception = assertThrows(
                IllegalArgumentException.class,
                () -> service.create(form("znp", "другой отчёт", "ZNP",
                        null, null, null, null, null, null, true))
        );

        assertTrue(exception.getMessage().contains("уже есть"),
                "отказ обязан предлагать править существующую строку: "
                        + exception.getMessage());

        verify(reportRepository, never()).save(any());
    }

    @Test
    @DisplayName("Отчёт без названия не заводится")
    void refusesReportWithoutTitle() {

        assertThrows(IllegalArgumentException.class,
                () -> service.create(form("x", "   ", "ZNP", null,
                        null, null, null, null, null, true)));

        verify(reportRepository, never()).save(any());
    }

    @Test
    @DisplayName("Неизвестный разбор отклоняется, а не подменяется")
    void refusesUnknownKind() {

        assertThrows(IllegalArgumentException.class,
                () -> service.create(form("x", "отчёт", "СОВЕРШЕННО_ДРУГОЙ",
                        null, null, null, null, null, null, true)));

        verify(reportRepository, never()).save(any());
    }

    @Test
    @DisplayName("Правка меняет название и порядок, метку не трогает")
    void updatesTitleButKeepsCode() {

        OneCReport report = stored(1L, "znp", "1 znp");

        when(reportRepository.findById(1L)).thenReturn(Optional.of(report));

        service.update(1L, form(null, "ЗНП за месяц", "ZNP", null,
                "Отчеты|Универсальные|Универсальный отчет", "Сформировать",
                "Выбрать|ZNP", null, "30", true));

        assertEquals("ЗНП за месяц", report.getTitle());
        assertEquals(30, report.getSortNo());
        assertEquals("znp", report.getCode());
        assertEquals("Выбрать|ZNP", report.getSetupChoice());
    }

    @Test
    @DisplayName("Скрытие снимает отчёт из выбора, строку оставляет")
    void toggleHidesInsteadOfDeleting() {

        OneCReport report = stored(2L, "receipt", "приход");

        when(reportRepository.findById(2L)).thenReturn(Optional.of(report));

        service.toggle(2L);

        assertFalse(report.isEnabled());
        verify(reportRepository).save(report);
        verify(reportRepository, never()).delete(any());
    }

    @Test
    @DisplayName("Правка несуществующей строки отклоняется")
    void refusesMissingRow() {

        when(reportRepository.findById(99L)).thenReturn(Optional.empty());

        assertThrows(IllegalArgumentException.class,
                () -> service.update(99L, form(null, "название", "ZNP",
                        null, null, null, null, null, null, true)));
    }

    @Test
    @DisplayName("Выбор настройки без значения не превращается в шаг")
    void dropsIncompleteSetupChoice() {

        when(reportRepository.existsByCodeIgnoreCase(anyString()))
                .thenReturn(false);

        service.create(form("znp", "1 znp", "ZNP", null,
                "Отчеты|Универсальные|Универсальный отчет", "Сформировать",
                "  Выбрать|   ", null, null, true));

        ArgumentCaptor<OneCReport> saved =
                ArgumentCaptor.forClass(OneCReport.class);

        verify(reportRepository).save(saved.capture());

        assertNull(saved.getValue().getSetupChoice(),
                "половина пары «кнопка|значение» — это не шаг, а опечатка");
    }

    @Test
    @DisplayName("Выбор настройки приводится к «кнопка|значение»")
    void normalizesSetupChoice() {

        when(reportRepository.existsByCodeIgnoreCase(anyString()))
                .thenReturn(false);

        service.create(form("znp", "1 znp", "ZNP", null, null, null,
                "  Выбрать |  ZNP  ", null, null, true));

        ArgumentCaptor<OneCReport> saved =
                ArgumentCaptor.forClass(OneCReport.class);

        verify(reportRepository).save(saved.capture());

        assertEquals("Выбрать|ZNP", saved.getValue().getSetupChoice());
    }

    @Test
    @DisplayName("Правило периода сохраняется как введено")
    void keepsPeriodRule() {

        when(reportRepository.existsByCodeIgnoreCase(anyString()))
                .thenReturn(false);

        service.create(form("znp", "1 znp", "ZNP", null, null, null, null,
                "  прошлый месяц  ", null, true));

        ArgumentCaptor<OneCReport> saved =
                ArgumentCaptor.forClass(OneCReport.class);

        verify(reportRepository).save(saved.capture());

        assertEquals("прошлый месяц", saved.getValue().getPeriodRule());
    }

    @Test
    @DisplayName("Пустой период — это «не трогать», а не пустая строка")
    void dropsBlankPeriodRule() {

        when(reportRepository.existsByCodeIgnoreCase(anyString()))
                .thenReturn(false);

        service.create(form("znp", "1 znp", "ZNP", null, null, null, null,
                "   ", null, true));

        ArgumentCaptor<OneCReport> saved =
                ArgumentCaptor.forClass(OneCReport.class);

        verify(reportRepository).save(saved.capture());

        assertNull(saved.getValue().getPeriodRule());
    }

    @Test
    @DisplayName("Непонятное правило периода отклоняется при сохранении")
    void refusesUnknownPeriodRule() {

        IllegalArgumentException exception = assertThrows(
                IllegalArgumentException.class,
                () -> service.create(form("znp", "1 znp", "ZNP", null,
                        null, null, null, "позавчера", null, true))
        );

        assertTrue(exception.getMessage().contains("Можно"),
                "отказ обязан перечислять допустимые правила: "
                        + exception.getMessage());

        verify(reportRepository, never()).save(any());
    }

    @Test
    @DisplayName("Перевёрнутый период отклоняется при сохранении")
    void refusesReversedPeriod() {

        assertThrows(IllegalArgumentException.class,
                () -> service.create(form("znp", "1 znp", "ZNP", null,
                        null, null, null, "10.12.2026|01.12.2026",
                        null, true)));

        verify(reportRepository, never()).save(any());
    }

    @Test
    @DisplayName("Строка каталога для агента отдаётся целиком")
    void reportOfReturnsMenuPath() {

        OneCReport report = stored(3L, "znp", "1 znp");

        report.setMenuPath("Отчеты|1 znp");
        report.setSetupChoice("Выбрать|ZNP");
        report.setPeriodRule("месяц");

        when(reportRepository.findById(3L)).thenReturn(Optional.of(report));

        assertEquals("Отчеты|1 znp", service.reportOf(3L).getMenuPath());
        assertEquals("Выбрать|ZNP", service.reportOf(3L).getSetupChoice());
        assertEquals("месяц", service.reportOf(3L).getPeriodRule());
        assertNull(service.reportOf(null), "без выбора нет и строки");
    }
}
