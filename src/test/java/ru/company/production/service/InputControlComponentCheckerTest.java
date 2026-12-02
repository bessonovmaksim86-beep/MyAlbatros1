package ru.company.production.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import ru.company.production.dto.InputControlComponentForm;
import ru.company.production.entity.AppUser;
import ru.company.production.entity.InputControlComponent;
import ru.company.production.entity.JournalSource;
import ru.company.production.entity.WarehouseSupplier;
import ru.company.production.repository.InputControlComponentRepository;
import ru.company.production.repository.OrderImportRowRepository;
import ru.company.production.repository.UserRepository;
import ru.company.production.repository.WarehouseSupplierRepository;

import java.time.LocalDate;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Подпись контролёра в журнале входного контроля.
 *
 * <p>Журнал сверяют с бумажным документом по колонке «Контролёр»,
 * поэтому в ней обязана стоять фамилия того, кто контроль вёл. Заявку,
 * занесённую выгрузкой 1С, принёс диспетчер: подписать её его
 * фамилией — значит предложить контролёру подпись, под которой никто
 * ничего не проверял, и пустая клетка честнее такого подписанта.
 *
 * <p>Второй смысл — проведение через форму. Заявку открывают и
 * сохраняют, и сохранение обязано провести строку, НЕ сменив её
 * источник: «из 1С» — единственная отметка, по которой позицию ищут в
 * выгрузке, и смена её на «вручную» выбросила бы строку из очереди,
 * ничего не проведя.
 */
@ExtendWith(MockitoExtension.class)
class InputControlComponentCheckerTest {

    @Mock
    private InputControlComponentRepository journalRepository;

    @Mock
    private WarehouseSupplierRepository supplierRepository;

    @Mock
    private UserRepository userRepository;

    @Mock
    private OrderImportRowRepository importRowRepository;

    private InputControlComponentService service;

    private AppUser dispatcher;
    private AppUser checker;
    private WarehouseSupplier supplier;

    @BeforeEach
    void setUp() {

        service = new InputControlComponentService(
                journalRepository, supplierRepository, userRepository,
                importRowRepository
        );

        dispatcher = new AppUser();
        dispatcher.setId(1L);
        dispatcher.setUsername("dispatcher");

        checker = new AppUser();
        checker.setId(2L);
        checker.setUsername("ppan");

        supplier = new WarehouseSupplier();
        supplier.setId(7L);
        supplier.setName("ТД \"Суперболт\"");
    }

    // === Вспомогательное =============================================

    /** Позиция, которую диспетчер провёл строкой выгрузки. */
    private static InputControlComponent arrivalRequest() {

        InputControlComponent component = new InputControlComponent();

        component.setProductName("Винт М4х12 А4");
        component.setDocNumber("Т15167");
        component.setDocDate(LocalDate.of(2017, 11, 1));
        component.setTotalQuantity(4);

        return component;
    }

    private static InputControlComponent storedRequest(Long id) {

        InputControlComponent component = arrivalRequest();

        component.setId(id);
        component.setSource(JournalSource.ONEC_IMPORT);

        return component;
    }

    /** Форма журнала, заполненная контролёром поверх заявки. */
    private static InputControlComponentForm filledForm(Long id) {

        InputControlComponentForm form = new InputControlComponentForm();

        form.setId(String.valueOf(id));
        form.setProductName("Винт М4х12 А4");
        form.setSupplierId("7");
        form.setDocNumber("Т15167");
        form.setDocDate(LocalDate.of(2017, 11, 1));
        form.setTotalQuantity(4);
        form.setCheckedQuantity(4);

        return form;
    }

    private InputControlComponent saved() {

        ArgumentCaptor<InputControlComponent> saved =
                ArgumentCaptor.forClass(InputControlComponent.class);

        verify(journalRepository).save(saved.capture());

        return saved.getValue();
    }

    // === Заявка из выгрузки ===========================================

    @Test
    @DisplayName("Заявка из выгрузки создаётся без контролёра и без отметки о проведении")
    void arrivalRequestHasNoChecker() {

        when(journalRepository.save(any())).thenAnswer(call -> call.getArgument(0));

        InputControlComponent component =
                service.createFromOrderImport(arrivalRequest());

        /*
         * Фамилия диспетчера в колонке «Контролёр» означала бы, что
         * контроль вёл он: строку сверяют с документом по этой подписи.
         */
        assertNull(component.getCheckedBy());
        assertNull(component.getProcessedAt());
        assertNull(component.getProcessedBy());

        assertEquals(JournalSource.ONEC_IMPORT, component.getSource());

        /* Датой контроля служит дата накладной, а не момент загрузки. */
        assertNotNull(component.getControlDate());
        assertEquals(2017, component.getControlDate().getYear());
    }

    // === Проведение через форму =======================================

    @Test
    @DisplayName("Сохранение формы проводит заявку и подписывает её сохранившим")
    void savingFormProcessesRequestAndSignsIt() {

        InputControlComponent stored = storedRequest(41L);

        when(journalRepository.findDetailedById(41L))
                .thenReturn(Optional.of(stored));
        when(supplierRepository.findById(7L))
                .thenReturn(Optional.of(supplier));
        when(journalRepository.save(any())).thenAnswer(call -> call.getArgument(0));

        service.save(filledForm(41L), checker);

        InputControlComponent saved = saved();

        assertNotNull(saved.getProcessedAt(),
                "сохранение формы и есть проведение заявки");
        assertEquals(checker, saved.getProcessedBy());
        assertEquals(checker, saved.getCheckedBy());
    }

    @Test
    @DisplayName("Проведение заявки источник не меняет: строка остаётся «из 1С»")
    void processingKeepsOnecSource() {

        InputControlComponent stored = storedRequest(41L);

        when(journalRepository.findDetailedById(41L))
                .thenReturn(Optional.of(stored));
        when(supplierRepository.findById(7L))
                .thenReturn(Optional.of(supplier));
        when(journalRepository.save(any())).thenAnswer(call -> call.getArgument(0));

        service.save(filledForm(41L), checker);

        /*
         * Источник — единственная отметка, по которой позицию ищут в
         * выгрузке и по которой она считается в цифре у пункта меню.
         */
        assertEquals(JournalSource.ONEC_IMPORT, saved().getSource());
    }

    @Test
    @DisplayName("Правка проведённой строки контролёра не перезаписывает")
    void editingProcessedRowKeepsOriginalChecker() {

        InputControlComponent stored = storedRequest(41L);

        stored.setCheckedBy(checker);
        stored.setProcessedBy(checker);
        stored.setProcessedAt(java.time.LocalDateTime.now());

        InputControlComponentForm form = filledForm(41L);

        form.setCheckedQuantity(3);

        when(journalRepository.findDetailedById(41L))
                .thenReturn(Optional.of(stored));
        when(supplierRepository.findById(7L))
                .thenReturn(Optional.of(supplier));
        when(journalRepository.save(any())).thenAnswer(call -> call.getArgument(0));

        service.save(form, dispatcher);

        /*
         * Диспетчер, поправивший опечатку в количестве, не становится
         * контролёром строки: подпись обязана оставаться за тем, кто
         * проверку вёл.
         */
        assertEquals(checker, saved().getCheckedBy());
    }

    // === Ручная запись ================================================

    @Test
    @DisplayName("Внесённая вручную запись проведена сразу и помечена «вручную»")
    void manualEntryIsProcessedAtOnce() {

        InputControlComponentForm form = filledForm(null);

        form.setId(null);

        when(supplierRepository.findById(7L))
                .thenReturn(Optional.of(supplier));
        when(journalRepository.save(any())).thenAnswer(call -> call.getArgument(0));

        service.save(form, checker);

        InputControlComponent saved = saved();

        assertNotNull(saved.getProcessedAt());
        assertEquals(checker, saved.getCheckedBy());
        assertEquals(JournalSource.MANUAL, saved.getSource());
    }
}
