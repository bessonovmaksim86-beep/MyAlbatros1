package ru.company.production.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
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

    @Test
    @DisplayName("Новый отчёт берёт название и разбор из формы")
    void createsReportWithTitleAndKind() {

        when(reportRepository.existsByCodeIgnoreCase(anyString()))
                .thenReturn(false);

        service.create("znp-month", "1 znp", "znp", "заказы цеха",
                "Отчеты|1 znp", "Сформировать", "5", true);

        ArgumentCaptor<OneCReport> saved =
                ArgumentCaptor.forClass(OneCReport.class);

        verify(reportRepository).save(saved.capture());

        assertEquals("1 znp", saved.getValue().getTitle());
        assertEquals(OneCReportKind.ZNP, saved.getValue().getParserKind());
        assertEquals("заказы цеха", saved.getValue().getHint());
        assertEquals("Отчеты|1 znp", saved.getValue().getMenuPath());
        assertEquals("Сформировать", saved.getValue().getFormAction());
        assertEquals(5, saved.getValue().getSortNo());
        assertTrue(saved.getValue().isEnabled());
    }

    @Test
    @DisplayName("Путь в меню приводится к одному разделителю")
    void normalizesMenuPath() {

        when(reportRepository.existsByCodeIgnoreCase(anyString()))
                .thenReturn(false);

        service.create("znp", "1 znp", "ZNP", null,
                "  Отчеты →  1 znp  ", "   ", null, true);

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

        service.create("  1 ZNP ", "1 znp", "ZNP", null, null, null, null, true);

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

        service.create(null, "приход", "ORDER", null, null, null, null, true);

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
                () -> service.create("znp", "другой отчёт", "ZNP",
                        null, null, null, null, true)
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
                () -> service.create("x", "   ", "ZNP", null, null, null,
                        null, true));

        verify(reportRepository, never()).save(any());
    }

    @Test
    @DisplayName("Неизвестный разбор отклоняется, а не подменяется")
    void refusesUnknownKind() {

        assertThrows(IllegalArgumentException.class,
                () -> service.create("x", "отчёт", "СОВЕРШЕННО_ДРУГОЙ",
                        null, null, null, null, true));

        verify(reportRepository, never()).save(any());
    }

    @Test
    @DisplayName("Правка меняет название и порядок, метку не трогает")
    void updatesTitleButKeepsCode() {

        OneCReport report = stored(1L, "znp", "1 znp");

        when(reportRepository.findById(1L)).thenReturn(Optional.of(report));

        service.update(1L, "ЗНП за месяц", "ZNP", null, null, null, "30", true);

        assertEquals("ЗНП за месяц", report.getTitle());
        assertEquals(30, report.getSortNo());
        assertEquals("znp", report.getCode());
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
                () -> service.update(99L, "название", "ZNP",
                        null, null, null, null, true));
    }

    @Test
    @DisplayName("Строка каталога для агента отдаётся целиком")
    void reportOfReturnsMenuPath() {

        OneCReport report = stored(3L, "znp", "1 znp");

        report.setMenuPath("Отчеты|1 znp");

        when(reportRepository.findById(3L)).thenReturn(Optional.of(report));

        assertEquals("Отчеты|1 znp", service.reportOf(3L).getMenuPath());
        assertNull(service.reportOf(null), "без выбора нет и строки");
    }
}
