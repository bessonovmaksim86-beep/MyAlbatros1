package ru.company.production.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockMultipartFile;
import ru.company.production.dto.OneCZnpImportRow;
import ru.company.production.dto.ZnpImportRowView;
import ru.company.production.entity.Operation;
import ru.company.production.entity.ProductSerial;
import ru.company.production.entity.ProductType;
import ru.company.production.entity.ProductionOrder;
import ru.company.production.entity.ZnpImportKind;
import ru.company.production.entity.ZnpImportRow;
import ru.company.production.entity.ZnpImportStatus;
import ru.company.production.repository.ProductionOrderRepository;
import ru.company.production.repository.ProductSerialRepository;
import ru.company.production.repository.SerialProductionOrderRepository;
import ru.company.production.repository.ZnpImportRowRepository;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Буфер ЗНП из выгрузки 1С: разбор в очередь и привязка к датчику.
 *
 * <p>Главная проверка — привязка. Дерево заказов обязано влезть в
 * свободные комплектовочные операции датчика целиком, иначе часть
 * заказов повиснет без операции. Отказ должен случиться ДО первой
 * записи: частично созданное дерево диспетчер не увидит в интерфейсе,
 * а удалить его потом нельзя, не разобрав выпуск.
 *
 * <p>Второй смысл — схлопывание повторов. Один заказ встречается в
 * отчёте несколько раз, и если каждое вхождение ляжет отдельной
 * строкой, диспетчер разнесёт один заказ дважды.
 */
@ExtendWith(MockitoExtension.class)
class ZnpImportServiceAttachTest {

    @Mock
    private ZnpImportRowRepository importRowRepository;

    @Mock
    private OneCZnpImportParser parser;

    @Mock
    private ProductionOrderRepository productionOrderRepository;

    @Mock
    private SerialProductionOrderRepository serialLinkRepository;

    @Mock
    private SerialKittingService serialKittingService;

    @Mock
    private ProductionOrderService productionOrderService;

    /*
     * Новые зависимости буфера: подбор изделия по тексту выгрузки и
     * сверка выпуска с этим изделием. В тестах привязки они не
     * участвуют — здесь проверяется влезание дерева в операции
     * датчика, а не расшифровка выгрузки, поэтому моки молчат
     * (lenient-настройка ниже не нужна: эти методы привязка не
     * вызывает).
     */
    @Mock
    private ProductSerialRepository productSerialRepository;

    @Mock
    private ZnpImportProductMatcher productMatcher;

    /**
     * Датчик выпуска: номера и наименования у {@code ProductSerial}
     * вычисляются из классификатора, поэтому здесь только мок с
     * готовыми строками.
     */
    @Mock
    private ProductSerial serial;

    @Mock
    private Operation operation1;

    @Mock
    private Operation operation2;

    @Mock
    private Operation operation3;

    private ZnpImportService service;

    /** Выпуск (ЗП) верхнего уровня, в который вставляют заказы. */
    private ProductionOrder release;

    @BeforeEach
    void setUp() {
        service = new ZnpImportService(
                importRowRepository,
                parser,
                productionOrderRepository,
                serialLinkRepository,
                serialKittingService,
                productionOrderService,
                productSerialRepository,
                productMatcher
        );

        release = new ProductionOrder();
        release.setId(119L);
        release.setNumber("ЗП-2026-022");
        release.setActive(true);

        lenient().when(serial.getId()).thenReturn(288L);
        lenient().when(serial.getFullNumber()).thenReturn("121200022");
        lenient().when(serial.getDisplayName())
                .thenReturn("Блок комбинированный БУЭП-2");

        lenient().when(operation1.getId()).thenReturn(500L);
        lenient().when(operation2.getId()).thenReturn(501L);
        lenient().when(operation3.getId()).thenReturn(502L);
    }

    /* ================================================================
     * Строки буфера и операции датчика
     * ================================================================ */

    /** Строка буфера: заказ из файла, уже размеченный как производственный. */
    private ZnpImportRow row(long id, String number, BigDecimal quantity) {
        ZnpImportRow row = new ZnpImportRow();

        row.setId(id);
        row.setBatchKey("выгрузка.xlsx");
        row.setLineNo((int) id);
        row.setOrderNumber(number);
        row.setProductLabel("Подсборка ЯК10 468347.009");
        row.setQuantity(quantity);
        row.setStatus(ZnpImportStatus.PENDING);
        row.setKind(ZnpImportKind.PRODUCTION);

        return row;
    }


    /**
     * Датчик с нужным числом свободных комплектовочных операций.
     *
     * Маршрут отдаётся весь, покрытым считается ничего — значит
     * свободных ровно столько, сколько в списке.
     */
    private void serialHasFreeOperations(Operation... operations) {
        when(serialKittingService.findAvailableSerials(release.getId()))
                .thenReturn(List.of(serial));
        when(productionOrderService.findSerialKittingOperations(serial.getId()))
                .thenReturn(List.of(operations));
        when(serialLinkRepository.findCoveredOperationIdsBySerialId(serial.getId()))
                .thenReturn(java.util.Set.of());
    }

    /** Выпуск и датчик проходят проверки принадлежности. */
    private void releaseAcceptsSerial() {
        when(productionOrderRepository.findDetailedById(release.getId()))
                .thenReturn(Optional.of(release));
    }

    /** Сохранение заказа возвращает тот же объект с тем же номером. */
    private void stubOrderSave() {
        when(productionOrderRepository.existsByNumber(any()))
                .thenReturn(false);
        when(productionOrderRepository.save(any(ProductionOrder.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
    }

    /* ================================================================
     * Привязка
     * ================================================================ */

    @Nested
    @DisplayName("привязка производственного заказа")
    class Attach {

        @BeforeEach
        void prepareHead() {
            releaseAcceptsSerial();
            stubOrderSave();
        }

        @Test
        @DisplayName("головной заказ встаёт внутрь выпуска")
        void putsHeadOrderInsideRelease() {
            ZnpImportRow head = row(1L, "0000007989", BigDecimal.ONE);

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));
            when(importRowRepository.findByStatusOrdered(ZnpImportStatus.PENDING))
                    .thenReturn(List.of(head));
            serialHasFreeOperations(operation1);

            service.attachToRelease(1L, release.getId(), serial.getId(), null);

            ArgumentCaptor<ProductionOrder> saved =
                    ArgumentCaptor.forClass(ProductionOrder.class);
            verify(productionOrderRepository).save(saved.capture());

            ProductionOrder order = saved.getValue();
            assertEquals("0000007989", order.getNumber());
            assertSame(release, order.getParentProductionOrder(),
                    "головной заказ дерева встраивается в выпуск");
        }

        @Test
        @DisplayName("входящий заказ встаёт внутрь только что созданного родительского")
        void nestsIncomingOrderUnderCreatedHead() {
            ZnpImportRow head = row(1L, "0000007989", BigDecimal.ONE);
            ZnpImportRow child = row(2L, "0000007990", BigDecimal.ONE);

            head.setParentRow(null);
            child.setParentRow(head);

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));
            when(importRowRepository.findByStatusOrdered(ZnpImportStatus.PENDING))
                    .thenReturn(List.of(head, child));
            serialHasFreeOperations(
                    operation1,
                    operation2
            );

            service.attachToRelease(1L, release.getId(), serial.getId(), null);

            ArgumentCaptor<ProductionOrder> saved =
                    ArgumentCaptor.forClass(ProductionOrder.class);
            verify(productionOrderRepository, times(2)).save(saved.capture());

            List<ProductionOrder> orders = saved.getAllValues();

            assertSame(release, orders.get(0).getParentProductionOrder());
            assertSame(orders.get(0), orders.get(1).getParentProductionOrder(),
                    "входящий заказ обязан стать дочерним головному, а не выпуску");
        }

        @Test
        @DisplayName("каждый заказ дерева получает свою операцию")
        void givesEveryOrderItsOwnOperation() {
            ZnpImportRow head = row(1L, "0000007989", BigDecimal.ONE);
            ZnpImportRow child = row(2L, "0000007990", BigDecimal.ONE);

            child.setParentRow(head);

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));
            when(importRowRepository.findByStatusOrdered(ZnpImportStatus.PENDING))
                    .thenReturn(List.of(head, child));
            serialHasFreeOperations(
                    operation1,
                    operation2
            );

            service.attachToRelease(1L, release.getId(), serial.getId(), null);

            // Датчик один на всё дерево — список вызывается заранее,
            // чтобы не звать мок внутри матчера.
            List<Long> serialIds = List.of(serial.getId());

            ArgumentCaptor<Operation> used =
                    ArgumentCaptor.forClass(Operation.class);
            verify(serialKittingService, times(2)).attach(
                    any(ProductionOrder.class),
                    eq(serialIds),
                    used.capture(),
                    any()
            );

            List<Operation> operations = used.getAllValues();

            assertEquals(500L, operations.get(0).getId());
            assertEquals(501L, operations.get(1).getId(),
                    "в один датчик два заказа входят разными операциями");
        }

        @Test
        @DisplayName("строки дерева помечаются обработанными с созданным заказом")
        void marksWholeTreeDone() {
            ZnpImportRow head = row(1L, "0000007989", BigDecimal.ONE);
            ZnpImportRow child = row(2L, "0000007990", BigDecimal.ONE);

            child.setParentRow(head);

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));
            when(importRowRepository.findByStatusOrdered(ZnpImportStatus.PENDING))
                    .thenReturn(List.of(head, child));
            serialHasFreeOperations(
                    operation1,
                    operation2
            );

            service.attachToRelease(1L, release.getId(), serial.getId(), null);

            assertEquals(ZnpImportStatus.DONE, head.getStatus());
            assertEquals(ZnpImportStatus.DONE, child.getStatus(),
                    "обработанная строка обязана исчезнуть из очереди");
            assertNotNull(head.getProcessedAt());
        }

        @Test
        @DisplayName("сообщение показывает остаток свободных операций")
        void reportsRemainingOperations() {
            ZnpImportRow head = row(1L, "0000007989", BigDecimal.ONE);

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));
            when(importRowRepository.findByStatusOrdered(ZnpImportStatus.PENDING))
                    .thenReturn(List.of(head));
            serialHasFreeOperations(
                    operation1,
                    operation2,
                    operation3
            );

            String message =
                    service.attachToRelease(1L, release.getId(), serial.getId(), null);

            assertTrue(message.contains("121200022"), message);
            assertTrue(message.contains("осталось 2"),
                    "диспетчер должен видеть, сколько операций ещё свободно: "
                            + message);
        }

        /**
         * Операции маршрута датчика занимают только комплектующие:
         * система и сам датчик операций не берут.
         *
         * Система комплектуется приборами своей отдельной операцией, а
         * маршрут датчика и есть список его операций — датчик в нём
         * потребитель, а не работа. Отсюда правило «ЗНП = операции ТП
         * датчика + 2»: пять заказов дерева ложатся в три операции.
         *
         * Пока датчик считался ещё и операцией, привязка отказывала на
         * верном дереве.
         */
        @Test
        @DisplayName("система и датчик не занимают операций датчика")
        void systemAndSensorDoNotTakeKittingOperations() {
            ZnpImportRow system = row(1L, "0000009193", BigDecimal.ONE);
            ZnpImportRow sensor = row(2L, "0000009194", BigDecimal.ONE);
            ZnpImportRow element = row(3L, "0000009195", BigDecimal.ONE);
            ZnpImportRow second = row(4L, "0000009196", BigDecimal.ONE);
            ZnpImportRow third = row(5L, "0000009197", BigDecimal.ONE);

            system.setProductLabel(
                    "Измеритель температуры многоканальный ДТМ3 Исполнение 0");
            sensor.setProductLabel(
                    "Измеритель температуры многоточечный ДТМ3-10");
            element.setProductLabel("Элемент чувствительный в сборе");
            second.setProductLabel("Элемент чувствительный в сборе");
            third.setProductLabel("Элемент чувствительный в сборе");

            sensor.setParentRow(system);
            element.setParentRow(sensor);
            second.setParentRow(sensor);
            third.setParentRow(sensor);

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(system));
            when(importRowRepository.findByStatusOrdered(ZnpImportStatus.PENDING))
                    .thenReturn(
                            List.of(system, sensor, element, second, third)
                    );

            stubKittingTarget();

            serialHasFreeOperations(operation1, operation2, operation3);

            service.attachToRelease(
                    1L, release.getId(), serial.getId(), null
            );

            assertEquals(ZnpImportStatus.DONE, system.getStatus());

            ArgumentCaptor<ProductionOrder> orders =
                    ArgumentCaptor.forClass(ProductionOrder.class);

            verify(productionOrderRepository, times(5))
                    .save(orders.capture());

            List<ProductionOrder> saved = orders.getAllValues();

            assertEquals("0000009193", saved.get(0).getNumber());
            assertNull(
                    saved.get(0).getProductionOperation(),
                    "система не берёт операцию из маршрута датчика"
            );
            assertEquals("0000009194", saved.get(1).getNumber());
            assertNull(
                    saved.get(1).getProductionOperation(),
                    "датчик — потребитель операций, а не операция"
            );

            for (int index = 2; index < saved.size(); index++) {
                assertNotNull(
                        saved.get(index).getProductionOperation(),
                        "комплектующее занимает операцию датчика"
                );
            }
        }

        /**
         * Подбор изделий дерева: система, датчик и состав.
         *
         * Разбор идёт по наименованию, поэтому мок отвечает по нему —
         * так же, как настоящий матчер отвечает по классификатору.
         */
        private void stubKittingTarget() {

            when(productMatcher.match(any(), any(), any()))
                    .thenAnswer(invocation -> {
                        String label = invocation.getArgument(0);

                        if (label.contains("многоканальный")) {
                            return productMatch(ProductType.SYSTEM);
                        }

                        if (label.contains("многоточечный")) {
                            return productMatch(ProductType.SENSOR);
                        }

                        return ZnpImportProductMatcher.ProductMatch
                                .none("в наименовании нет обозначения изделия");
                    });
        }

        private ZnpImportProductMatcher.ProductMatch productMatch(
                ProductType type) {
            return new ZnpImportProductMatcher.ProductMatch(
                    1L, 1081, "1081 — изделие", type, null, "ДТМ3",
                    List.of(), null
            );
        }
    }

    /* ================================================================
     * Явный выбор комплектовочной операции
     * ================================================================ */

    @Nested
    @DisplayName("выбор операции диспетчером")
    class OperationChoice {

        @BeforeEach
        void prepare() {
            releaseAcceptsSerial();
        }

        /**
         * Диспетчер назвал операцию каждой позиции — она и достаётся
         * заказу, а не первая свободная по маршруту.
         */
        @Test
        @DisplayName("позиция получает названную операцию")
        void assignsChosenOperation() {
            stubOrderSave();
            ZnpImportRow head = row(1L, "0000007989", BigDecimal.ONE);
            ZnpImportRow child = row(2L, "0000007990", BigDecimal.ONE);
            child.setParentRow(head);

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));
            when(importRowRepository.findByStatusOrdered(ZnpImportStatus.PENDING))
                    .thenReturn(List.of(head, child));
            serialHasFreeOperations(operation1, operation2);

            // Головной → вторая операция, входящий → первая.
            Map<Long, Long> chosen = new LinkedHashMap<>();
            chosen.put(1L, 501L);
            chosen.put(2L, 500L);

            service.attachToRelease(
                    1L, release.getId(), serial.getId(), chosen, null
            );

            List<Long> serialIds = List.of(serial.getId());
            ArgumentCaptor<Operation> used =
                    ArgumentCaptor.forClass(Operation.class);
            verify(serialKittingService, times(2)).attach(
                    any(ProductionOrder.class), eq(serialIds),
                    used.capture(), any()
            );

            assertSame(operation2, used.getAllValues().get(0),
                    "головной заказ обязан получить названную операцию");
            assertSame(operation1, used.getAllValues().get(1),
                    "входящий заказ обязан получить названную операцию");
        }

        /**
         * Позиция без выбора добирает первую неиспользованную свободную:
         * разметка не обязана покрывать всё дерево.
         */
        @Test
        @DisplayName("невыбранная позиция добирает свободную по порядку")
        void fillsUnchosenFromFree() {
            stubOrderSave();
            ZnpImportRow head = row(1L, "0000007989", BigDecimal.ONE);
            ZnpImportRow child = row(2L, "0000007990", BigDecimal.ONE);
            child.setParentRow(head);

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));
            when(importRowRepository.findByStatusOrdered(ZnpImportStatus.PENDING))
                    .thenReturn(List.of(head, child));
            serialHasFreeOperations(operation1, operation2);

            Map<Long, Long> chosen = new LinkedHashMap<>();
            chosen.put(1L, 501L); // только головной → вторая

            service.attachToRelease(
                    1L, release.getId(), serial.getId(), chosen, null
            );

            List<Long> serialIds = List.of(serial.getId());
            ArgumentCaptor<Operation> used =
                    ArgumentCaptor.forClass(Operation.class);
            verify(serialKittingService, times(2)).attach(
                    any(ProductionOrder.class), eq(serialIds),
                    used.capture(), any()
            );

            assertSame(operation2, used.getAllValues().get(0));
            assertSame(operation1, used.getAllValues().get(1),
                    "входящий без выбора берёт первую свободную — вторая занята");
        }

        /**
         * Одна операция не может достаться двум заказам одного датчика.
         */
        @Test
        @DisplayName("повтор операции на два заказа — отказ")
        void rejectsRepeatedOperation() {
            ZnpImportRow head = row(1L, "0000007989", BigDecimal.ONE);
            ZnpImportRow child = row(2L, "0000007990", BigDecimal.ONE);
            child.setParentRow(head);

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));
            when(importRowRepository.findByStatusOrdered(ZnpImportStatus.PENDING))
                    .thenReturn(List.of(head, child));
            serialHasFreeOperations(operation1, operation2);

            Map<Long, Long> chosen = new LinkedHashMap<>();
            chosen.put(1L, 500L);
            chosen.put(2L, 500L); // та же операция

            IllegalStateException exception = assertThrows(
                    IllegalStateException.class,
                    () -> service.attachToRelease(
                            1L, release.getId(), serial.getId(), chosen, null
                    )
            );

            assertTrue(exception.getMessage().contains("нескольким заказам"),
                    exception.getMessage());
            verify(productionOrderRepository, never())
                    .save(any(ProductionOrder.class));
        }

        /**
         * Операция чужого датчика не принимается: она не из свободных
         * этого серийника.
         */
        @Test
        @DisplayName("операция вне свободных датчика — отказ")
        void rejectsForeignOperation() {
            ZnpImportRow head = row(1L, "0000007989", BigDecimal.ONE);

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));
            when(importRowRepository.findByStatusOrdered(ZnpImportStatus.PENDING))
                    .thenReturn(List.of(head));
            serialHasFreeOperations(operation1);

            Map<Long, Long> chosen = new LinkedHashMap<>();
            chosen.put(1L, 999L); // нет среди свободных

            IllegalStateException exception = assertThrows(
                    IllegalStateException.class,
                    () -> service.attachToRelease(
                            1L, release.getId(), serial.getId(), chosen, null
                    )
            );

            assertTrue(exception.getMessage().contains("не входит в свободные"),
                    exception.getMessage());
        }
    }

    /* ================================================================
     * Отказы
     * ================================================================ */

    @Nested
    @DisplayName("отказ привязки")
    class Refusal {

        @Test
        @DisplayName("несовпадение количества отказывает до первой записи")
        void refusesBeforeAnyWrite() {
            ZnpImportRow head = row(1L, "0000007989", BigDecimal.ONE);
            ZnpImportRow child = row(2L, "0000007990", BigDecimal.ONE);
            ZnpImportRow grand = row(3L, "0000007992", BigDecimal.ONE);

            child.setParentRow(head);
            grand.setParentRow(child);

            releaseAcceptsSerial();
            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));
            when(importRowRepository.findByStatusOrdered(ZnpImportStatus.PENDING))
                    .thenReturn(List.of(head, child, grand));
            // Свободных две, а заказов три.
            serialHasFreeOperations(
                    operation1,
                    operation2
            );

            IllegalStateException exception = assertThrows(
                    IllegalStateException.class,
                    () -> service.attachToRelease(
                            1L, release.getId(), serial.getId(), null
                    )
            );

            assertTrue(exception.getMessage().contains("Количество не совпадает"),
                    exception.getMessage());
            assertTrue(exception.getMessage().contains("3"),
                    "в сообщении обязаны быть обе цифры: " + exception.getMessage());
            assertTrue(exception.getMessage().contains("2"),
                    "в сообщении обязаны быть обе цифры: " + exception.getMessage());

            // Ни одной записи: полудерева в выпуске быть не должно.
            verify(productionOrderRepository, never()).save(any());
            verify(serialKittingService, never())
                    .attach(any(), anyList(), any(), any());
            verify(importRowRepository, never()).saveAll(any());
            assertEquals(ZnpImportStatus.PENDING, head.getStatus());
        }

        @Test
        @DisplayName("групповой заказ к выпуску не привязывается")
        void rejectsGroupRow() {
            ZnpImportRow group = row(1L, "0000007712", new BigDecimal("5"));

            group.setKind(ZnpImportKind.GROUP);

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(group));

            IllegalStateException exception = assertThrows(
                    IllegalStateException.class,
                    () -> service.attachToRelease(
                            1L, release.getId(), serial.getId(), null
                    )
            );

            assertTrue(exception.getMessage().contains("рупповой"),
                    exception.getMessage());
            verifyNoInteractions(productionOrderRepository);
            verifyNoInteractions(serialKittingService);
        }

        @Test
        @DisplayName("обработанная строка повторно не привязывается")
        void rejectsProcessedRow() {
            ZnpImportRow done = row(1L, "0000007989", BigDecimal.ONE);

            done.setStatus(ZnpImportStatus.DONE);

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(done));

            IllegalStateException exception = assertThrows(
                    IllegalStateException.class,
                    () -> service.attachToRelease(
                            1L, release.getId(), serial.getId(), null
                    )
            );

            assertTrue(exception.getMessage().contains("уже обработана"),
                    exception.getMessage());
            verifyNoInteractions(serialKittingService);
        }

        @Test
        @DisplayName("без выбранного выпуска — отказ, а не полома страницы")
        void requiresRelease() {
            ZnpImportRow head = row(1L, "0000007989", BigDecimal.ONE);

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));

            assertThrows(IllegalArgumentException.class,
                    () -> service.attachToRelease(
                            1L, null, serial.getId(), null
                    ));
        }

        @Test
        @DisplayName("датчик чужого выпуска не принимается")
        void requiresSerialOfSameRelease() {
            ZnpImportRow head = row(1L, "0000007989", BigDecimal.ONE);

            releaseAcceptsSerial();
            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));
            when(serialKittingService.findAvailableSerials(release.getId()))
                    .thenReturn(List.of());

            IllegalArgumentException exception = assertThrows(
                    IllegalArgumentException.class,
                    () -> service.attachToRelease(
                            1L, release.getId(), 999L, null
                    )
            );

            assertTrue(exception.getMessage().contains("не относится"),
                    exception.getMessage());
        }
    }

    /* ================================================================
     * Загрузка файла в буфер
     * ================================================================ */

    @Nested
    @DisplayName("загрузка выгрузки")
    class Import {

        private MockMultipartFile file;

        @BeforeEach
        void prepare() {
            file = new MockMultipartFile(
                    "file", "выгрузка.xlsx",
                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                    new byte[]{1}
            );
        }

        @Test
        @DisplayName("повтор номера в файле не удваивает очередь")
        void collapsesRepeatedNumber() {
            when(importRowRepository.findByStatusOrdered(ZnpImportStatus.PENDING))
                    .thenReturn(List.of());
            when(parser.parse(any())).thenReturn(
                    new OneCZnpImportParser.ParsedZnpImport("Заказы", List.of(
                            source("0000007711", null, "Датчик", BigDecimal.ONE),
                            source("0000007711", null, "Датчик", BigDecimal.ONE)
                    ))
            );
            when(importRowRepository.save(any(ZnpImportRow.class)))
                    .thenAnswer(invocation -> {
                        ZnpImportRow argument = invocation.getArgument(0);
                        argument.setId(10L);
                        return argument;
                    });

            ZnpImportService.ImportSummary summary =
                    service.importFile(file, null);

            assertEquals(2, summary.total());
            assertEquals(1, summary.added());
            assertEquals(1, summary.duplicates());
            verify(importRowRepository, times(1))
                    .save(any(ZnpImportRow.class));
        }

        @Test
        @DisplayName("номер из уже лежащей в буфере строки не добавляется")
        void skipsNumberAlreadyPending() {
            ZnpImportRow pending = row(9L, "0000007711", BigDecimal.ONE);

            when(importRowRepository.findByStatusOrdered(ZnpImportStatus.PENDING))
                    .thenReturn(List.of(pending));
            when(parser.parse(any())).thenReturn(
                    new OneCZnpImportParser.ParsedZnpImport("Заказы", List.of(
                            source("0000007711", null, "Датчик", BigDecimal.ONE)
                    ))
            );

            ZnpImportService.ImportSummary summary =
                    service.importFile(file, null);

            assertEquals(0, summary.added());
            assertEquals(1, summary.duplicates());
            verify(importRowRepository, never()).save(any());
        }

        @Test
        @DisplayName("групповым помечает только подсборка, не количество")
        void marksGroupSuggestion() {
            when(importRowRepository.findByStatusOrdered(ZnpImportStatus.PENDING))
                    .thenReturn(List.of());
            when(parser.parse(any())).thenReturn(
                    new OneCZnpImportParser.ParsedZnpImport("Заказы", List.of(
                            source("0000007712", null, "Ячейка", new BigDecimal("350")),
                            source("0000007713", null, "Подсборка ЯК10", BigDecimal.ONE)
                    ))
            );
            when(importRowRepository.save(any(ZnpImportRow.class)))
                    .thenAnswer(invocation -> {
                        ZnpImportRow argument = invocation.getArgument(0);
                        argument.setId(11L);
                        return argument;
                    });

            service.importFile(file, null);

            ArgumentCaptor<ZnpImportRow> saved =
                    ArgumentCaptor.forClass(ZnpImportRow.class);
            verify(importRowRepository, times(2)).save(saved.capture());

            // Множкий выпуск датчика внутри системы остаётся
            // производственным: количество заказывает число штук, а не
            // способ выпуска.
            assertFalse(rowByNumber(saved.getAllValues(), "0000007712")
                            .isGroupSuggested(),
                    "количество 350 само по себе не делает заказ групповым");
            assertTrue(rowByNumber(saved.getAllValues(), "0000007713")
                            .isGroupSuggested(),
                    "подсборка — единственный явный признак группового");
        }

        /** Строка из сохранённых по номеру заказа. */
        private ZnpImportRow rowByNumber(List<ZnpImportRow> rows, String number) {
            return rows.stream()
                    .filter(row -> number.equals(row.getOrderNumber()))
                    .findFirst()
                    .orElseThrow();
        }

        @Test
        @DisplayName("родитель связывается даже если его блок стоял ниже")
        void linksParentFromAnyOrder() {
            when(importRowRepository.findByStatusOrdered(ZnpImportStatus.PENDING))
                    .thenReturn(List.of());
            when(parser.parse(any())).thenReturn(
                    new OneCZnpImportParser.ParsedZnpImport("Заказы", List.of(
                            source("0000007990", "0000007989",
                                    "Подсборка ЯК10", BigDecimal.ONE),
                            source("0000007989", null,
                                    "Блок комбинированный", BigDecimal.ONE)
                    ))
            );

            long[] nextId = {20L};
            when(importRowRepository.save(any(ZnpImportRow.class)))
                    .thenAnswer(invocation -> {
                        ZnpImportRow argument = invocation.getArgument(0);
                        argument.setId(nextId[0]++);
                        return argument;
                    });

            service.importFile(file, null);

            ArgumentCaptor<ZnpImportRow> saved =
                    ArgumentCaptor.forClass(ZnpImportRow.class);
            verify(importRowRepository, times(2)).save(saved.capture());

            List<ZnpImportRow> savedRows = saved.getAllValues();

            // Первый сохранённый — child (он идёт раньше в файле)
            ZnpImportRow child = savedRows.get(0);
            ZnpImportRow parent = savedRows.get(1);

            assertEquals("0000007990", child.getOrderNumber());
            assertEquals("0000007989", child.getParentNumber());
            assertEquals(parent, child.getParentRow(),
                    "подчинённость восстанавливается по номеру, а не по порядку строк");
        }

        @Test
        @DisplayName("пустой файл — отказ с объяснением")
        void rejectsEmptyFile() {
            MockMultipartFile empty = new MockMultipartFile(
                    "file", "пустой.xlsx", "text/plain", new byte[0]
            );

            IllegalArgumentException exception = assertThrows(
                    IllegalArgumentException.class,
                    () -> service.importFile(empty, null)
            );

            assertTrue(exception.getMessage().contains("Выберите файл"),
                    exception.getMessage());
        }

        private OneCZnpImportRow source(String number,
                                        String parent,
                                        String product,
                                        BigDecimal quantity) {
            return new OneCZnpImportRow(
                    number, parent, product, null, null, quantity, 1
            );
        }
    }

    /* ================================================================
     * Размер дерева и очередь
     * ================================================================ */

    @Nested
    @DisplayName("размер дерева")
    class TreeSize {

        @Test
        @DisplayName("считает головной заказ и всех потомков")
        void countsWholeTree() {
            ZnpImportRow head = row(1L, "0000007989", BigDecimal.ONE);
            ZnpImportRow child = row(2L, "0000007990", BigDecimal.ONE);
            ZnpImportRow grand = row(3L, "0000007992", BigDecimal.ONE);
            ZnpImportRow stranger = row(4L, "0000007000", BigDecimal.ONE);

            child.setParentRow(head);
            grand.setParentRow(child);

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));
            when(importRowRepository.findByStatusOrdered(ZnpImportStatus.PENDING))
                    .thenReturn(List.of(head, child, grand, stranger));

            assertEquals(3, service.treeSize(1L),
                    "чужой заказ в дерево не входит");
        }

        @Test
        @DisplayName("цикл в подчинённости дерево не зацикливает")
        void survivesCycle() {
            ZnpImportRow head = row(1L, "0000007989", BigDecimal.ONE);
            ZnpImportRow child = row(2L, "0000007990", BigDecimal.ONE);

            child.setParentRow(head);
            // Битые данные выгрузки: головной указывает на своего ребёнка.
            head.setParentRow(child);

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));
            when(importRowRepository.findByStatusOrdered(ZnpImportStatus.PENDING))
                    .thenReturn(List.of(head, child));

            assertEquals(2, service.treeSize(1L));
        }
    }

    /* ================================================================
     * Представление строки очереди
     * ================================================================ */

    @Nested
    @DisplayName("представление строки")
    class RowView {

        /*
         * Отдельная проверка, потому что подсказка обозначения строит
         * регулярное выражение: ошибочный диапазон символов в нём не
         * виден до первой загрузки файла, а роняет всю очередь —
         * страница отдаётся обрезанной.
         */

        private ZnpImportRowView view(String product, String extra,
                                      BigDecimal quantity) {
            ZnpImportRow row = row(1L, "0000007990", quantity);

            row.setProductLabel(product);
            row.setExtraLabel(extra);
            row.setChangeLabel("Изм.7");

            return ZnpImportRowView.of(
                    row, ZnpImportKind.PRODUCTION, "количество 1",
                    List.of(), 0, List.of("0000007989")
            );
        }

        @Test
        @DisplayName("обозначение вырезается из спецификации")
        void extractsDesignation() {
            assertEquals("468347.009",
                    view("Подсборка ЯК10 468347.009", null, BigDecimal.ONE)
                            .designationHint());
            assertEquals("468369.012-01-КС",
                    view("Блок комбинированный БУЭП-2 468369.012-01-КС",
                            null, BigDecimal.ONE).designationHint(),
                    "кириллица в суффиксе обозначения обязана читаться");
        }

        @Test
        @DisplayName("без обозначения подсказка пустая")
        void emptyWithoutDesignation() {
            assertEquals("", view("Датчик", null, BigDecimal.ONE)
                    .designationHint());
        }

        @Test
        @DisplayName("изделие показывается с изменением, как в 1С")
        void joinsProductAndChange() {
            assertEquals("Подсборка ЯК10 468347.009 · Изм.7",
                    view("Подсборка ЯК10 468347.009", null, BigDecimal.ONE)
                            .productDisplay());
        }

        @Test
        @DisplayName("форма группового заказа открывается с видом по подсказке и строкой буфера")
        void pointsToGroupFormKind() {
            assertEquals(
                    "/dispatcher/production-order/create?group=true&kind=GROUP_CELL&znpRow=1",
                    view("Ячейка 468369.001", null, new BigDecimal("5"))
                            .groupFormUrl());
            assertEquals(
                    "/dispatcher/production-order/create?group=true&kind=GROUP_SUBASSEMBLY&znpRow=1",
                    view("Подсборка ЯК10 468347.009", null, BigDecimal.ONE)
                            .groupFormUrl(),
                    "подсборка в файле — сборка ячеек из подсборок");
        }
    }

    /* ================================================================
     * Дерево очереди и порядок привязки
     * ================================================================ */

    @Nested
    @DisplayName("дерево очереди")
    class Tree {

        private ZnpImportRow childRow(
                long id, String number, ZnpImportRow parent
        ) {
            ZnpImportRow row = row(id, number, BigDecimal.ONE);

            row.setParentNumber(parent.getOrderNumber());
            row.setParentRow(parent);

            return row;
        }

        @Test
        @DisplayName("дочерний заказ не привязывается, пока головной в очереди")
        void blocksChildWhileHeadPending() {

            ZnpImportRow head = row(1L, "0000007989", BigDecimal.ONE);
            ZnpImportRow child = childRow(2L, "0000007990", head);

            when(importRowRepository.findById(2L))
                    .thenReturn(Optional.of(child));

            IllegalStateException exception = assertThrows(
                    IllegalStateException.class,
                    () -> service.attachToRelease(
                            2L, release.getId(), serial.getId(), null
                    )
            );

            assertTrue(exception.getMessage().contains("головной"),
                    exception.getMessage());
            assertTrue(exception.getMessage().contains("0000007989"),
                    "в отказе обязан быть номер головного заказа");
            verifyNoInteractions(serialKittingService);
        }

        @Test
        @DisplayName("привязка разрешена, когда головной уже привязан")
        void allowsAttachWhenHeadDone() {

            ZnpImportRow head = row(1L, "0000007989", BigDecimal.ONE);
            head.setStatus(ZnpImportStatus.DONE);

            ZnpImportRow child = childRow(2L, "0000007990", head);
            child.setKind(ZnpImportKind.PRODUCTION);

            when(importRowRepository.findById(2L))
                    .thenReturn(Optional.of(child));
            releaseAcceptsSerial();
            serialHasFreeOperations(operation1);
            stubOrderSave();
            when(importRowRepository.findByStatusOrdered(ZnpImportStatus.PENDING))
                    .thenReturn(List.of(child));
            when(importRowRepository.saveAll(anyList()))
                    .thenAnswer(invocation -> invocation.getArgument(0));

            service.attachToRelease(2L, release.getId(), serial.getId(), null);

            assertEquals(ZnpImportStatus.DONE, child.getStatus());
        }

        @Test
        @DisplayName("привязка разрешена, когда головной пропущен")
        void allowsAttachWhenHeadSkipped() {

            ZnpImportRow head = row(1L, "0000007989", BigDecimal.ONE);
            head.setStatus(ZnpImportStatus.SKIPPED);

            ZnpImportRow child = childRow(2L, "0000007990", head);
            child.setKind(ZnpImportKind.PRODUCTION);

            when(importRowRepository.findById(2L))
                    .thenReturn(Optional.of(child));
            releaseAcceptsSerial();
            serialHasFreeOperations(operation1);
            stubOrderSave();
            when(importRowRepository.findByStatusOrdered(ZnpImportStatus.PENDING))
                    .thenReturn(List.of(child));
            when(importRowRepository.saveAll(anyList()))
                    .thenAnswer(invocation -> invocation.getArgument(0));

            service.attachToRelease(2L, release.getId(), serial.getId(), null);

            assertEquals(ZnpImportStatus.DONE, child.getStatus());
        }

        @Test
        @DisplayName("очередь идёт в DFS-порядке с правильными глубинами")
        void queueWalksDepthFirst() {

            ZnpImportRow head = row(1L, "0000007989", BigDecimal.ONE);
            ZnpImportRow child = childRow(2L, "0000007990", head);
            ZnpImportRow grandchild = childRow(3L, "0000007991", child);

            when(importRowRepository.findByStatusOrdered(ZnpImportStatus.PENDING))
                    .thenReturn(List.of(head, child, grandchild));

            List<ZnpImportService.QueueNode> queue = service.pendingQueue();

            assertEquals(3, queue.size());
            assertEquals("0000007989", queue.get(0).view().orderNumber());
            assertEquals(0, queue.get(0).depth());

            assertEquals("0000007990", queue.get(1).view().orderNumber());
            assertEquals(1, queue.get(1).depth());

            assertEquals("0000007991", queue.get(2).view().orderNumber());
            assertEquals(2, queue.get(2).depth());
        }

        @Test
        @DisplayName("дочерняя строка помечается attachBlocked")
        void queueMarksChildBlocked() {

            ZnpImportRow head = row(1L, "0000007989", BigDecimal.ONE);
            ZnpImportRow child = childRow(2L, "0000007990", head);

            when(importRowRepository.findByStatusOrdered(ZnpImportStatus.PENDING))
                    .thenReturn(List.of(head, child));

            List<ZnpImportService.QueueNode> queue = service.pendingQueue();

            assertTrue(queue.get(1).view().attachBlocked(),
                    "дочерняя строка должна быть заблокирована");
        }

        @Test
        @DisplayName("ребёнок DONE-родителя становится корнем")
        void orphanOfDoneParentBecomesRoot() {

            ZnpImportRow head = row(1L, "0000007989", BigDecimal.ONE);
            head.setStatus(ZnpImportStatus.DONE);
            ZnpImportRow child = childRow(2L, "0000007990", head);

            when(importRowRepository.findByStatusOrdered(ZnpImportStatus.PENDING))
                    .thenReturn(List.of(head, child));

            List<ZnpImportService.QueueNode> queue = service.pendingQueue();

            assertEquals(2, queue.size());
            assertEquals(0, queue.get(1).depth());
        }
    }
}
