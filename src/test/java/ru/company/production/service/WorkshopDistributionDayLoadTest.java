package ru.company.production.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import ru.company.production.dto.AssignableExecutor;
import ru.company.production.dto.ExecutorDayLoad;
import ru.company.production.entity.AppUser;
import ru.company.production.entity.OrderScheduleRow;
import ru.company.production.entity.ScheduleRowStatus;
import ru.company.production.repository.EmployeeAbsenceRepository;
import ru.company.production.repository.ExecutorDayLoadView;
import ru.company.production.repository.OrderScheduleRowRepository;
import ru.company.production.repository.ProductionOrderRepository;
import ru.company.production.repository.ScrappedScheduleInstanceRepository;
import ru.company.production.repository.TechProcessOperationControlParamRepository;
import ru.company.production.repository.TechProcessOperationRepository;
import ru.company.production.repository.TechProcessRepository;
import ru.company.production.repository.UserRepository;
import ru.company.production.repository.WorkshopStaffBindingRepository;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Пересчёт загрузки после закрепления работы без перезагрузки экрана.
 *
 * Очередь распределения закладывает работу запросом, и мастер обязан
 * увидеть свежие часы под следующими выборами. Правило, которое держит
 * этот тест: цифры считаются по дате плана назначенной строки и ровно за
 * этот день — не за весь срок показа. Иначе под работой на 19 октября
 * мастеру показали бы часы за две недели, и выбор стал бы ошибочным.
 */
@ExtendWith(MockitoExtension.class)
class WorkshopDistributionDayLoadTest {

    private static final LocalDate PLANNED = LocalDate.of(2026, 10, 19);

    @Mock
    private OrderScheduleRowRepository scheduleRowRepo;
    @Mock
    private WorkshopStaffBindingRepository bindingRepo;
    @Mock
    private TechProcessRepository techProcessRepo;
    @Mock
    private EmployeeAbsenceRepository absenceRepo;
    @Mock
    private UserRepository userRepository;
    @Mock
    private WorkshopStaffService staffService;
    @Mock
    private WorkshopDistributionSerialService serialService;
    @Mock
    private TechProcessOperationRepository routeNodeRepo;
    @Mock
    private ProductionOrderRepository productionOrderRepo;
    @Mock
    private ScrappedScheduleInstanceRepository scrappedRepository;
    @Mock
    private TechProcessOperationControlParamRepository controlParamLinkRepo;
    @Mock
    private ControlReturnService controlReturnService;
    @Mock
    private ReworkReturnService reworkReturnService;
    @Mock
    private InstanceReworkService instanceReworkService;
    @Mock
    private UnitHandoverService handoverService;
    @Mock
    private WorkingDaysCalculator workingDays;
    @Mock
    private SerialMovementJournalService journal;

    @InjectMocks
    private WorkshopDistributionService service;

    @Test
    @DisplayName("Загрузка пересчитывается по дате плана строки и только за неё")
    void dayLoadFollowsPlannedDateOfRow() {
        AppUser supervisor = new AppUser();
        AppUser executor = employee(11L, "Иванов И. И.");

        when(staffService.unitScope(supervisor)).thenReturn(List.of(7L));
        when(staffService.findEmployees(List.of(7L)))
                .thenReturn(List.of(executor));
        when(scheduleRowRepo.findAllById(List.of(500L)))
                .thenReturn(List.of(row(500L, PLANNED)));
        when(scheduleRowRepo.findExecutorLoad(
                ScheduleRowStatus.CONFIRMED, List.of(11L), PLANNED, PLANNED))
                .thenReturn(List.of(load(11L, PLANNED, "3")));
        when(absenceRepo.findAbsentEmployeeIds(PLANNED, List.of(11L)))
                .thenReturn(List.of());
        when(userRepository.findAllById(List.of(11L)))
                .thenReturn(List.of(executor));

        List<ExecutorDayLoad> loads = service.dayLoadOfRows(
                supervisor, List.of(500L));

        assertEquals(1, loads.size());
        assertEquals(PLANNED, loads.get(0).plannedDate());

        AssignableExecutor shown = loads.get(0).executors().get(0);

        /* Занято 3 ч. из смены 8 ч. — остаток видит следующий выбор. */
        assertEquals("3", shown.busyLabel());
        assertEquals("5", shown.freeLabel());
        assertFalse(shown.overloaded());

        verify(scheduleRowRepo).findExecutorLoad(
                ScheduleRowStatus.CONFIRMED, List.of(11L), PLANNED, PLANNED);
    }

    @Test
    @DisplayName("Пакетное назначение отдаёт загрузку по каждой дате плана")
    void dayLoadCoversEveryPlannedDateOfBatch() {
        AppUser supervisor = new AppUser();
        AppUser executor = employee(11L, "Иванов И. И.");
        LocalDate next = PLANNED.plusDays(1);

        when(staffService.unitScope(supervisor)).thenReturn(List.of(7L));
        when(staffService.findEmployees(List.of(7L)))
                .thenReturn(List.of(executor));
        when(scheduleRowRepo.findAllById(List.of(500L, 501L)))
                .thenReturn(List.of(row(500L, PLANNED), row(501L, next)));
        when(scheduleRowRepo.findExecutorLoad(
                ScheduleRowStatus.CONFIRMED, List.of(11L), PLANNED, PLANNED))
                .thenReturn(List.of());
        when(scheduleRowRepo.findExecutorLoad(
                ScheduleRowStatus.CONFIRMED, List.of(11L), next, next))
                .thenReturn(List.of());
        when(absenceRepo.findAbsentEmployeeIds(PLANNED, List.of(11L)))
                .thenReturn(List.of());
        when(absenceRepo.findAbsentEmployeeIds(next, List.of(11L)))
                .thenReturn(List.of());
        when(userRepository.findAllById(List.of(11L)))
                .thenReturn(List.of(executor));

        List<ExecutorDayLoad> loads = service.dayLoadOfRows(
                supervisor, List.of(500L, 501L));

        assertEquals(2, loads.size());
        assertEquals(PLANNED, loads.get(0).plannedDate());
        assertEquals(next, loads.get(1).plannedDate());
    }

    @Test
    @DisplayName("Без строк пересчёта нет: экран остаётся с прежними цифрами")
    void dayLoadStaysEmptyWithoutRows() {
        assertTrue(service.dayLoadOfRows(new AppUser(), List.of()).isEmpty());
    }

    private static AppUser employee(Long id, String fullName) {
        AppUser user = new AppUser();

        user.setId(id);
        user.setFullName(fullName);

        return user;
    }

    private static OrderScheduleRow row(Long id, LocalDate plannedDate) {
        OrderScheduleRow row = new OrderScheduleRow();

        row.setId(id);
        row.setPlannedDate(plannedDate);

        return row;
    }

    private static ExecutorDayLoadView load(
            Long executorId,
            LocalDate plannedDate,
            String hours
    ) {
        return new ExecutorDayLoadView() {

            @Override
            public Long getExecutorId() {
                return executorId;
            }

            @Override
            public LocalDate getPlannedDate() {
                return plannedDate;
            }

            @Override
            public BigDecimal getHours() {
                return new BigDecimal(hours);
            }
        };
    }
}
