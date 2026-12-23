package ru.company.production.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import ru.company.production.entity.Operation;
import ru.company.production.entity.TechProcess;
import ru.company.production.entity.TechProcessClassifier;
import ru.company.production.entity.TechProcessKittingGroup;
import ru.company.production.entity.TechProcessOperation;
import ru.company.production.repository.TechProcessClassifierRepository;
import ru.company.production.repository.TechProcessKittingGroupRepository;
import ru.company.production.repository.TechProcessOperationRepository;
import ru.company.production.service.ZnpKittingGroupMatcher.KittingGroup;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Выбор маршрута изделия для комплектования.
 *
 * <p>Проверяет, что при отсутствии базового маршрута (роль «на систему»
 * снимает базовость) группы, операции и отметки читаются из одного
 * активного маршрута с заполненными группами, а не смешиваются с
 * пустым маршрутом изделия.
 */
@ExtendWith(MockitoExtension.class)
class ZnpKittingGroupMatcherRouteTest {

    @Mock private TechProcessKittingGroupRepository groupRepository;
    @Mock private TechProcessOperationRepository nodeRepository;
    @Mock private TechProcessClassifierRepository classifierLinkRepository;

    private ZnpKittingGroupMatcher matcher() {
        return new ZnpKittingGroupMatcher(
                groupRepository,
                nodeRepository,
                classifierLinkRepository
        );
    }

    @Test
    @DisplayName("без базового маршрута выбирается маршрут с заполненными группами")
    void picksFilledRouteWhenNoBasic() {

        TechProcess empty = route(39L, "ТП-039");
        TechProcess filled = route(21L, "ТП-021");
        filled.setMainSystemGroupSlot(1);

        when(classifierLinkRepository.findActiveForClassifier(1236L))
                .thenReturn(List.of(link(empty), link(filled)));

        when(groupRepository.findByProcesses(List.of(39L, 21L)))
                .thenReturn(List.of(
                        group(empty, 1, null),
                        group(empty, 2, null),
                        group(filled, 1,
                                "Измеритель уровня многофункциональный ДУУ4МА")
                ));

        assertSame(filled, matcher().routeOf(1236L));
    }

    @Test
    @DisplayName("группы и операции читаются из выбранного маршрута, а не из пустого")
    void groupsAndOperationsComeFromSameRoute() {

        TechProcess empty = route(39L, "ТП-039");
        TechProcess filled = route(21L, "ТП-021");

        when(classifierLinkRepository.findActiveForClassifier(1236L))
                .thenReturn(List.of(link(empty), link(filled)));

        when(groupRepository.findByProcesses(List.of(39L, 21L)))
                .thenReturn(List.of(
                        group(empty, 1, null),
                        group(filled, 1,
                                "Измеритель уровня многофункциональный ДУУ4МА")
                ));

        when(groupRepository.findByProcess(21L))
                .thenReturn(List.of(group(filled, 1,
                        "Измеритель уровня многофункциональный ДУУ4МА")));

        when(nodeRepository.findKittingByProcess(eq(21L), anyList()))
                .thenReturn(List.of(node(filled, 700L, 1)));

        List<KittingGroup> groups = matcher().groupsOf(1236L);

        assertEquals(1, groups.size());
        assertEquals(1, groups.get(0).slot());
        assertEquals(List.of(700L), groups.get(0).operations());

        verify(nodeRepository, never())
                .findKittingByProcess(eq(39L), anyList());
    }

    @Test
    @DisplayName("отметки «Основной датчик» и «Система» берутся из выбранного маршрута")
    void marksComeFromChosenRoute() {

        TechProcess empty = route(39L, "ТП-039");
        TechProcess filled = route(21L, "ТП-021");
        filled.setMainSensorGroupSlot(2);
        filled.setMainSystemGroupSlot(1);

        when(classifierLinkRepository.findActiveForClassifier(1236L))
                .thenReturn(List.of(link(empty), link(filled)));

        when(groupRepository.findByProcesses(List.of(39L, 21L)))
                .thenReturn(List.of(
                        group(empty, 1, null),
                        group(filled, 1,
                                "Измеритель уровня многофункциональный ДУУ4МА")
                ));

        ZnpKittingGroupMatcher matcher = matcher();

        assertEquals(1, matcher.mainSystemGroupSlot(1236L));
        assertEquals(2, matcher.mainSensorGroupSlot(1236L));
    }

    @Test
    @DisplayName("код ТП и операции комплектования — из выбранного маршрута")
    void processCodeAndOperationsComeFromChosenRoute() {

        TechProcess empty = route(39L, "ТП-039");
        TechProcess filled = route(21L, "ТП-021");

        when(classifierLinkRepository.findActiveForClassifier(1236L))
                .thenReturn(List.of(link(empty), link(filled)));

        when(groupRepository.findByProcesses(List.of(39L, 21L)))
                .thenReturn(List.of(
                        group(empty, 1, null),
                        group(filled, 1,
                                "Измеритель уровня многофункциональный ДУУ4МА")
                ));

        when(groupRepository.findByProcess(21L))
                .thenReturn(List.of(group(filled, 1,
                        "Измеритель уровня многофункциональный ДУУ4МА")));

        when(nodeRepository.findKittingByProcess(eq(21L), anyList()))
                .thenReturn(List.of(
                        node(filled, 700L, 1),
                        node(filled, 701L, 1)
                ));

        ZnpKittingGroupMatcher matcher = matcher();

        assertEquals("ТП-021", matcher.processCodeOf(1236L));

        List<Operation> operations = matcher.operationsOf(1236L);

        assertEquals(2, operations.size());
        assertEquals(700L, operations.get(0).getId());
        assertEquals(701L, operations.get(1).getId());
    }

    @Test
    @DisplayName("без активных маршрутов изделие остаётся без групп и операций")
    void noActiveRoutesGivesEmptyResult() {

        when(classifierLinkRepository.findActiveForClassifier(1236L))
                .thenReturn(List.of());

        ZnpKittingGroupMatcher matcher = matcher();

        assertNull(matcher.routeOf(1236L));
        assertTrue(matcher.groupsOf(1236L).isEmpty());
        assertTrue(matcher.operationsOf(1236L).isEmpty());
        assertNull(matcher.mainSystemGroupSlot(1236L));
        assertNull(matcher.processCodeOf(1236L));
    }

    private TechProcess route(Long id, String code) {

        TechProcess process = new TechProcess();
        process.setId(id);
        process.setCode(code);

        return process;
    }

    private TechProcessClassifier link(TechProcess process) {

        TechProcessClassifier link = new TechProcessClassifier();
        link.setTechProcess(process);

        return link;
    }

    private TechProcessKittingGroup group(
            TechProcess process,
            int slot,
            String itemName
    ) {

        TechProcessKittingGroup group = new TechProcessKittingGroup();
        group.setTechProcess(process);
        group.setSlot(slot);
        group.setItemName(itemName);

        return group;
    }

    private TechProcessOperation node(
            TechProcess process,
            Long operationId,
            Integer groupSlot
    ) {

        Operation operation = new Operation();
        operation.setId(operationId);

        TechProcessOperation node = new TechProcessOperation();
        node.setTechProcess(process);
        node.setOperation(operation);
        node.setKittingGroupSlot(groupSlot);

        return node;
    }
}
