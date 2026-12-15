package ru.company.production.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockMultipartFile;
import ru.company.production.dto.ControlParamValueForm;
import ru.company.production.entity.AppUser;
import ru.company.production.entity.ControlParam;
import ru.company.production.entity.ControlParamType;
import ru.company.production.entity.Operation;
import ru.company.production.entity.OperationControlParam;
import ru.company.production.entity.OrderScheduleRow;
import ru.company.production.entity.ProductClassifier;
import ru.company.production.entity.ProductSerial;
import ru.company.production.entity.SerialProductionOrder;
import ru.company.production.entity.TechProcess;
import ru.company.production.entity.TechProcessOperationControlParam;
import ru.company.production.repository.OperationControlParamRepository;
import ru.company.production.repository.OrderScheduleRowRepository;
import ru.company.production.repository.ProductionOrderItemRepository;
import ru.company.production.repository.ProductSerialRepository;
import ru.company.production.repository.SerialProductionOrderRepository;
import ru.company.production.repository.TechProcessOperationControlParamRepository;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Проведение операции с параметром «Файлы» (V124).
 *
 * Технолог задаёт в операции адрес папки и количество файлов,
 * поэтому проверка держит два условия: папка по адресу существует,
 * а файлов ровно столько, сколько требует техпроцесс. И меньше, и
 * больше — ошибка: неполный комплект документов контроль не закрывает.
 *
 * При повторном контроле того же изделия папка не перезаписывается:
 * рядом создаётся новая с суффиксом «_1», и по имени папки видно,
 * сколько раз параметры контролировали.
 */
@ExtendWith(MockitoExtension.class)
class OperationControlParamServiceFilesModeTest {

    @Mock private OrderScheduleRowRepository scheduleRowRepo;
    @Mock private TechProcessOperationControlParamRepository tpOcpRepo;
    @Mock private OperationControlParamRepository ocpRepo;
    @Mock private SerialProductionOrderRepository serialLinkRepo;
    @Mock private ProductionOrderItemRepository productionItemRepo;
    @Mock private ProductSerialRepository productSerialRepo;
    @Mock private WorkshopDistributionService distributionService;
    @Mock private DeviceCellBindingService deviceBindingService;
    @Mock private SystemBindingService systemBindingService;

    @TempDir
    private Path baseFolder;

    private OperationControlParamService service;

    @BeforeEach
    void setUp() {
        service = new OperationControlParamService(
                scheduleRowRepo,
                tpOcpRepo,
                ocpRepo,
                serialLinkRepo,
                productionItemRepo,
                productSerialRepo,
                distributionService,
                deviceBindingService,
                systemBindingService,
                /*
                 * Файловый сервис здесь настоящий: его работа —
                 * проверка папки и создание каталогов на диске, и
                 * мок ничего бы не проверил.
                 */
                new ControlParamFileService()
        );
    }

    @Test
    @DisplayName("Файлов меньше требуемого — проведение отклонено")
    void tooFewFilesRejectCompletion() {
        stubRow();
        TechProcessOperationControlParam link = fileLink(true);

        when(tpOcpRepo.findForOperationNode(anyLong(), anyLong()))
                .thenReturn(List.of(link));

        IllegalStateException error = assertThrows(
                IllegalStateException.class,
                () -> service.completeWithControlParams(
                        664L, new AppUser(),
                        List.of(form(link, files(1)))));

        assertTrue(error.getMessage().contains("ровно 2"),
                "отказ обязан назвать требуемое число файлов, было: "
                        + error.getMessage());

        verify(distributionService, never()).completeRow(anyLong(), any());
        verify(ocpRepo, never()).save(any());
    }

    @Test
    @DisplayName("Файлов больше требуемого — проведение отклонено")
    void tooManyFilesRejectCompletion() {
        stubRow();
        TechProcessOperationControlParam link = fileLink(true);

        when(tpOcpRepo.findForOperationNode(anyLong(), anyLong()))
                .thenReturn(List.of(link));

        IllegalStateException error = assertThrows(
                IllegalStateException.class,
                () -> service.completeWithControlParams(
                        664L, new AppUser(),
                        List.of(form(link, files(3)))));

        assertTrue(error.getMessage().contains("ровно 2"),
                "отказ обязан назвать требуемое число файлов, было: "
                        + error.getMessage());

        verify(distributionService, never()).completeRow(anyLong(), any());
    }

    @Test
    @DisplayName("Файлы ложатся в папку изделия, факт хранит путь и число")
    void filesStoredInInstanceFolder() {
        stubRow();
        TechProcessOperationControlParam link = fileLink(true);

        when(tpOcpRepo.findForOperationNode(anyLong(), anyLong()))
                .thenReturn(List.of(link));

        AppUser performer = new AppUser();

        assertDoesNotThrow(() -> service.completeWithControlParams(
                664L, performer, List.of(form(link, files(2)))));

        verify(distributionService).completeRow(664L, performer);

        OperationControlParam fact = capturedFact();

        assertEquals(2, fact.getFileCount());
        assertTrue(fact.getFileFolderPath().endsWith("121200022"),
                "факт хранит папку изделия, было: "
                        + fact.getFileFolderPath());

        Path folder = Path.of(fact.getFileFolderPath());

        assertTrue(Files.isDirectory(folder),
                "папка изделия обязана быть создана");

        assertEquals(2, countFiles(folder),
                "в папке изделия должно лежать ровно требуемое число файлов");
    }

    @Test
    @DisplayName("Повторный контроль создаёт новую папку с суффиксом _1")
    void repeatCompletionCreatesSuffixedFolder() {
        stubRow();
        TechProcessOperationControlParam link = fileLink(true);

        when(tpOcpRepo.findForOperationNode(anyLong(), anyLong()))
                .thenReturn(List.of(link));

        AppUser performer = new AppUser();

        service.completeWithControlParams(
                664L, performer, List.of(form(link, files(2))));

        service.completeWithControlParams(
                664L, performer, List.of(form(link, files(2))));

        ArgumentCaptor<OperationControlParam> captor =
                ArgumentCaptor.forClass(OperationControlParam.class);

        verify(ocpRepo, org.mockito.Mockito.times(2)).save(captor.capture());

        List<OperationControlParam> facts = captor.getAllValues();

        assertTrue(facts.get(0).getFileFolderPath().endsWith("121200022"),
                "первый контроль — папка с номером изделия");
        assertTrue(facts.get(1).getFileFolderPath().endsWith("121200022_1"),
                "повторный контроль — папка с суффиксом _1");

        assertEquals(2, countFiles(Path.of(facts.get(0).getFileFolderPath())),
                "прежняя папка не должна быть перезаписана");
    }

    @Test
    @DisplayName("Папки по адресу нет — проведение отклонено")
    void missingFolderRejectsCompletion() {
        stubRow();
        TechProcessOperationControlParam link = fileLink(true);
        link.setFileFolderPath(
                baseFolder.resolve("netachedka").toString());

        when(tpOcpRepo.findForOperationNode(anyLong(), anyLong()))
                .thenReturn(List.of(link));

        IllegalStateException error = assertThrows(
                IllegalStateException.class,
                () -> service.completeWithControlParams(
                        664L, new AppUser(),
                        List.of(form(link, files(2)))));

        assertTrue(error.getMessage().contains("не найдена"),
                "отказ обязан назвать проблему адреса, было: "
                        + error.getMessage());

        verify(distributionService, never()).completeRow(anyLong(), any());
    }

    @Test
    @DisplayName("Необязательный параметр без файлов проводится без факта")
    void optionalFilesParamWithoutFilesIsSkipped() {
        stubRow();
        TechProcessOperationControlParam link = fileLink(false);

        when(tpOcpRepo.findForOperationNode(anyLong(), anyLong()))
                .thenReturn(List.of(link));

        AppUser performer = new AppUser();

        assertDoesNotThrow(() -> service.completeWithControlParams(
                664L, performer, List.of(form(link, files(0)))));

        verify(distributionService).completeRow(664L, performer);
        verify(ocpRepo, never()).save(any());
    }

    /*
     * Строка графика серийного экземпляра: экземпляр берётся из
     * матрицы заказа по instanceIndex.
     */
    private void stubRow() {
        when(scheduleRowRepo.findById(664L)).thenReturn(Optional.of(row()));

        SerialProductionOrder matrixLink = new SerialProductionOrder();
        matrixLink.setSerial(serial());

        when(serialLinkRepo.findByProductionOrderId(31L))
                .thenReturn(List.of(matrixLink));
    }

    private OrderScheduleRow row() {
        TechProcess process = new TechProcess();
        process.setId(1L);

        Operation operation = new Operation();
        operation.setId(1L);

        ru.company.production.entity.ProductionOrder order =
                new ru.company.production.entity.ProductionOrder();
        order.setId(31L);

        OrderScheduleRow row = new OrderScheduleRow();
        row.setId(664L);
        row.setTechProcess(process);
        row.setOperation(operation);
        row.setProductionOrder(order);
        row.setInstanceIndex(0);

        return row;
    }

    /*
     * Изделие 121200022 — тот же номер, что даёт полный номер
     * классификатора 1212 и серии 22.
     */
    private ProductSerial serial() {
        ProductClassifier classifier = new ProductClassifier();
        classifier.setId(1212L);
        classifier.setCode(1212);

        ProductSerial serial = new ProductSerial();
        serial.setId(120L);
        serial.setProductClassifier(classifier);
        serial.setSerial(22);

        return serial;
    }

    private TechProcessOperationControlParam fileLink(boolean mandatory) {
        ControlParam param = new ControlParam();
        param.setId(7L);
        param.setName("Протокол испытаний");
        param.setType(ControlParamType.FILES);

        TechProcessOperationControlParam link =
                new TechProcessOperationControlParam();
        link.setId(41L);
        link.setControlParam(param);
        link.setMandatory(mandatory);
        link.setFileFolderPath(baseFolder.toString());
        link.setFileCount(2);

        return link;
    }

    private ControlParamValueForm form(
            TechProcessOperationControlParam link,
            List<MockMultipartFile> files
    ) {
        ControlParamValueForm form = new ControlParamValueForm();
        form.setParamId(link.getId());
        form.setFiles(new ArrayList<>(files));

        return form;
    }

    private List<MockMultipartFile> files(int count) {
        List<MockMultipartFile> files = new ArrayList<>();

        for (int index = 1; index <= count; index++) {
            files.add(new MockMultipartFile(
                    "files",
                    "protocol-" + index + ".pdf",
                    "application/pdf",
                    ("протокол " + index).getBytes()
            ));
        }

        return files;
    }

    private OperationControlParam capturedFact() {
        ArgumentCaptor<OperationControlParam> captor =
                ArgumentCaptor.forClass(OperationControlParam.class);

        verify(ocpRepo).save(captor.capture());

        return captor.getValue();
    }

    private static int countFiles(Path folder) throws IllegalStateException {
        try (var entries = Files.list(folder)) {
            return (int) entries.count();
        } catch (java.io.IOException ex) {
            throw new IllegalStateException(ex);
        }
    }
}