package ru.company.production.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import ru.company.production.entity.AppUser;
import ru.company.production.entity.DefectConfirmed;
import ru.company.production.entity.PendingDefect;
import ru.company.production.entity.QuarantineCellKind;
import ru.company.production.entity.QuarantineTransfer;
import ru.company.production.repository.PendingDefectRepository;
import ru.company.production.repository.ProductSerialRepository;
import ru.company.production.repository.QuarantineTransferRepository;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Вердикт по заявке на отбраковку обязан нести место хранения (V117).
 *
 * <p>Заявка не имеет группы брака входного контроля, и до этой правки её
 * позиция попадала в изолятор без адреса: колонка «Место» в перечне
 * изолятора стояла прочерком у всех заявок, а позицию искали обходом по
 * полкам. Вердикт — тот единственный момент, когда адрес известен,
 * поэтому проверяют, что он доходит и до строки перемещения, и до
 * паспорта номера.
 *
 * <p>Автоматический вердикт (возврат с контроля) места не знает: для
 * него оставлен прежний вызов без адреса, и он не имеет права падать.
 */
@ExtendWith(MockitoExtension.class)
class PendingDefectDecisionPlaceTest {

    private static final String NUMBER = "500500007";

    @Mock private PendingDefectRepository pendingDefectRepository;
    @Mock private ProductSerialRepository serialRepository;
    @Mock private QuarantineTransferRepository transferRepository;
    @Mock private SerialMovementJournalService journal;
    @Mock private WorkshopScrapService scrapService;

    private PendingDefectService service;
    private AppUser controller;

    @BeforeEach
    void setUp() {

        service = new PendingDefectService(
                pendingDefectRepository,
                serialRepository,
                transferRepository,
                journal,
                scrapService
        );

        controller = new AppUser();
        controller.setUsername("bvk01");
    }

    /** Незакрытая заявка бюро: решение по ней ещё не вынесено. */
    private PendingDefect pendingRequest() {

        PendingDefect defect = new PendingDefect();

        defect.setId(7L);
        defect.setFullNumber(NUMBER);
        defect.setCellKind(QuarantineCellKind.CELL);
        defect.setDefectReason("Несоответствие чертежу");
        defect.setDefectStage("Входной контроль");

        return defect;
    }

    @Test
    @DisplayName("Место из вердикта ложится на строку перемещения")
    void placeReachesTransferRow() {

        PendingDefect defect = pendingRequest();

        when(pendingDefectRepository.findById(7L))
                .thenReturn(Optional.of(defect));
        when(pendingDefectRepository.save(any(PendingDefect.class)))
                .thenAnswer(call -> call.getArgument(0));

        service.applyDefectDecision(
                7L, DefectConfirmed.CONFIRMED, "Скол корпуса", "А-3/2", controller);

        ArgumentCaptor<QuarantineTransfer> saved =
                ArgumentCaptor.forClass(QuarantineTransfer.class);

        verify(transferRepository).save(saved.capture());

        assertTrue("А-3/2".equals(saved.getValue().getPlace()),
                "перемещение по заявке осталось без места: "
                        + saved.getValue().getPlace());
    }

    @Test
    @DisplayName("Паспорт номера получает причину вместе с местом")
    void placeReachesSerialPassport() {

        PendingDefect defect = pendingRequest();

        when(pendingDefectRepository.findById(7L))
                .thenReturn(Optional.of(defect));
        when(pendingDefectRepository.save(any(PendingDefect.class)))
                .thenAnswer(call -> call.getArgument(0));

        service.applyDefectDecision(
                7L, DefectConfirmed.CONFIRMED, null, "Б-1/4", controller);

        verify(journal).recordQuarantinedByRequest(
                eq(NUMBER),
                any(QuarantineCellKind.class),
                any(),
                any(),
                any(),
                eq(controller),
                any(),
                contains("место: Б-1/4")
        );
    }

    @Test
    @DisplayName("Автоматический вердикт проходит без адреса")
    void automaticDecisionToleratesMissingPlace() {

        PendingDefect defect = pendingRequest();

        when(pendingDefectRepository.findById(7L))
                .thenReturn(Optional.of(defect));
        when(pendingDefectRepository.save(any(PendingDefect.class)))
                .thenAnswer(call -> call.getArgument(0));

        service.applyDefectDecision(
                7L, DefectConfirmed.CONFIRMED, "Возврат с контроля", controller);

        ArgumentCaptor<QuarantineTransfer> saved =
                ArgumentCaptor.forClass(QuarantineTransfer.class);

        verify(transferRepository).save(saved.capture());
        verify(journal).recordQuarantinedByRequest(
                eq(NUMBER), any(QuarantineCellKind.class), any(), any(),
                any(), eq(controller), any(), anyString());

        assertTrue(saved.getValue().getPlace() == null,
                "автоматическому вердикту неоткуда знать адрес полки");
    }

    @Test
    @DisplayName("Слишком длинное место не проводит заявку")
    void overlongPlaceIsRejected() {

        PendingDefect defect = pendingRequest();

        when(pendingDefectRepository.findById(7L))
                .thenReturn(Optional.of(defect));

        IllegalStateException failure = assertThrows(
                IllegalStateException.class,
                () -> service.applyDefectDecision(
                        7L,
                        DefectConfirmed.CONFIRMED,
                        null,
                        "А".repeat(51),
                        controller
                )
        );

        assertTrue(failure.getMessage().contains("Место"),
                failure.getMessage());
    }
}
