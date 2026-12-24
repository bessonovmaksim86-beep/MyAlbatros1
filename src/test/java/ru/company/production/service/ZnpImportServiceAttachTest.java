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
import ru.company.production.entity.CustomerOrder;
import ru.company.production.entity.CustomerOrderItem;
import ru.company.production.entity.CustomerOrderStatus;
import ru.company.production.entity.Operation;
import ru.company.production.entity.ProductClassifier;
import ru.company.production.entity.ProductSerial;
import ru.company.production.entity.ProductType;
import ru.company.production.entity.ProductionOrder;
import ru.company.production.entity.ZnpImportKind;
import ru.company.production.entity.ZnpImportRow;
import ru.company.production.entity.ZnpImportStatus;
import ru.company.production.repository.CustomerOrderRepository;

import ru.company.production.repository.ProductionOrderRepository;
import ru.company.production.repository.ProductSerialRepository;
import ru.company.production.repository.SerialProductionOrderRepository;
import ru.company.production.repository.ZnpImportRowRepository;

import java.math.BigDecimal;
import java.time.LocalDate;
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
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Буфер ЗНП из выгрузки 1С: разбор в очередь и привязка к заказу
 * покупателя с его серийниками.
 *
 * <p>Главная проверка — привязка. Дерево заказов обязано влезть в
 * свободные комплектовочные операции датчика целиком, иначе часть
 * заказов повиснет без операции. Отказ должен случиться ДО первой
 * записи: частично созданное дерево диспетчер не увидит в интерфейсе,
 * а удалить его потом нельзя, не разобрав заказ.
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
    private CustomerOrderRepository customerOrderRepository;

    @Mock
    private ZnpImportProductMatcher productMatcher;

    @Mock
    private ZnpKittingGroupMatcher kittingGroupMatcher;

    private ZnpImportService service;

    /**
     * Группы комплектования маршрута датчика, которые видит тест.
     *
     * Хелперы дополняют список, а не подменяют его: тесту нужно и
     * число свободных мест, и группа с названием изделия для сверки.
     */
    private final List<ZnpKittingGroupMatcher.KittingGroup> stubbedGroups =
            new java.util.ArrayList<>();

    /**
     * Серийник датчика заказа покупателя: номера и наименования у
     * {@code ProductSerial} вычисляются из классификатора, поэтому
     * здесь только мок с готовыми строками.
     */
    @Mock
    private ProductSerial serial;

    /** Серийник системы того же заказа покупателя. */
    @Mock
    private ProductSerial systemSerial;

    @Mock
    private Operation operation1;

    @Mock
    private Operation operation2;

    @Mock
    private Operation operation3;

    /**
     * Заказ покупателя, позиции которого держат серийники системы и
     * датчика: головного заказа на производство у него нет.
     */
    private CustomerOrder customerOrder;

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
                customerOrderRepository,
                productMatcher,
                kittingGroupMatcher
        );

        customerOrder = new CustomerOrder();
        customerOrder.setId(35L);
        customerOrder.setNumber("ЗП-2026-478");
        customerOrder.setOrderDate(LocalDate.of(2026, 11, 24));
        customerOrder.setDueDate(LocalDate.of(2026, 12, 20));
        customerOrder.setActive(true);
        /*
         * Привязка ЗНП разрешена только заказу, поставленному в план:
         * заказ в статусе «Новый» отсекается на входе, иначе задания
         * склада не появились бы ни у кого. Тесты моделируют заказ уже
         * в работе.
         */
        customerOrder.setStatus(CustomerOrderStatus.IN_WORK);

        lenient().when(serial.getId()).thenReturn(288L);
        lenient().when(serial.getFullNumber()).thenReturn("121200022");
        lenient().when(serial.getDisplayName())
                .thenReturn("Блок комбинированный БУЭП-2");

        lenient().when(systemSerial.getId()).thenReturn(287L);
        lenient().when(systemSerial.getFullNumber()).thenReturn("300400001");
        lenient().when(systemSerial.getDisplayName())
                .thenReturn("ДТМ3 Исполнение 0");

        /*
         * Оба серийника лежат в позициях выбранного заказа: чужой
         * номер привязка не принимает.
         */
        lenient().when(serial.getCustomerOrderItem())
                .thenReturn(orderItem(2, 288L));
        lenient().when(systemSerial.getCustomerOrderItem())
                .thenReturn(orderItem(1, 287L));

        lenient().when(operation1.getId()).thenReturn(500L);
        lenient().when(operation2.getId()).thenReturn(501L);
        lenient().when(operation3.getId()).thenReturn(502L);

        /*
         * Изделие строк буфера найдено в номенклатуре: группы
         * комплектования берутся по классификатору найденного
         * изделия, и без подбора маршрута датчика не определить.
         */
        lenient().when(productMatcher.match(any(), any(), any()))
                .thenReturn(cellMatch());

        /*
         * Группы комплектования собирают хелперы теста: свободные
         * операции задают маршрут, а сверка названий подбирает группу
         * по изделию строки. Одна настройка на оба — иначе второй
         * хелпер затирал бы группы первого.
         */
        lenient().when(kittingGroupMatcher.groupsOf(any()))
                .thenAnswer(invocation -> stubbedGroups);
        lenient().when(kittingGroupMatcher.groupOf(any(), anyList()))
                .thenAnswer(invocation -> {
                    Long chosen = invocation.getArgument(0);

                    for (Object candidate
                            : (List<?>) invocation.getArgument(1)) {
                        ZnpKittingGroupMatcher.KittingGroup group =
                                (ZnpKittingGroupMatcher.KittingGroup)
                                        candidate;

                        if (group.operationIds().contains(chosen)) {
                            return group;
                        }
                    }

                    return null;
                });
        lenient().when(kittingGroupMatcher.match(any(), anyList()))
                .thenAnswer(invocation -> {
                    String label = invocation.getArgument(0);

                    for (Object candidate
                            : (List<?>) invocation.getArgument(1)) {
                        ZnpKittingGroupMatcher.KittingGroup group =
                                (ZnpKittingGroupMatcher.KittingGroup)
                                        candidate;

                        if (group.itemName() != null
                                && group.itemName().equals(label)) {
                            return group;
                        }
                    }

                    return null;
                });
    }

    /** Изделие строки буфера, найденное в номенклатуре. */
    private ZnpImportProductMatcher.ProductMatch cellMatch() {

        return new ZnpImportProductMatcher.ProductMatch(
                777L, 5116, "5116 — ЯТВ11Р",
                ProductType.CELL, 55L, "ЯТВ11Р",
                List.of(), null
        );
    }

    /** Позиция заказа покупателя, которой принадлежит серийник. */
    private CustomerOrderItem orderItem(int position, long serialId) {

        CustomerOrderItem item = new CustomerOrderItem();

        item.setId(serialId);
        item.setPosition(position);
        item.setCustomerOrder(customerOrder);

        return item;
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
     * Датчик с нужным числом свободных групп комплектования.
     *
     * Каждая операция даёт свою группу: номер ЗНП ведётся по группе,
     * поэтому свободных мест ровно столько, сколько операций.
     */
    private void serialHasFreeOperations(Operation... operations) {
        lenient()
                .when(productionOrderService
                        .findSerialKittingOperations(serial.getId()))
                .thenReturn(List.of(operations));

        /*
         * Привязка берёт операции маршрута у матчера групп
         * (groupRouteOperations): в маршрут входят и операции
         * групп, включая «Комплектование прибора для системы».
         */
        ProductClassifier classifier = new ProductClassifier();
        classifier.setId(1081L);

        lenient().when(serial.getProductClassifier())
                .thenReturn(classifier);
        lenient()
                .when(kittingGroupMatcher.groupRouteOperations(any()))
                .thenReturn(List.of(operations));
        when(serialLinkRepository.findCoveredOperationIdsBySerialId(serial.getId()))
                .thenReturn(java.util.Set.of());

        int slot = 1;

        for (Operation operation : operations) {
            stubbedGroups.add(new ZnpKittingGroupMatcher.KittingGroup(
                    slot++,
                    "Группа " + slot,
                    null,
                    operation.getId(),
                    "Операция " + slot,
                    List.of(operation.getId()),
                    List.of("Операция " + slot)
            ));
        }
    }

    /**
     * Группа комплектования маршрута изделия: изделие подбирается
     * как ячейка (не система и не датчик), а название изделия группы
     * совпадает с изделием строки и указывает на операцию.
     */
    private void stubKittingGroup(String itemName, long operationId) {
        ZnpKittingGroupMatcher.KittingGroup group =
                new ZnpKittingGroupMatcher.KittingGroup(
                        1, "Группа 1", itemName, operationId,
                        "Операция 2",
                        List.of(operationId),
                        List.of("Операция 2")
                );

        stubbedGroups.add(group);
    }

    /**
     * Заказ покупателя и оба серийника проходят проверки
     * принадлежности: заказ существует и не снят, серийники лежат в
     * его позициях и ничем не заняты.
     */
    private void orderAcceptsSerials() {
        lenient().when(customerOrderRepository.findById(customerOrder.getId()))
                .thenReturn(Optional.of(customerOrder));
        lenient().when(productSerialRepository.findById(serial.getId()))
                .thenReturn(Optional.of(serial));
        lenient().when(productSerialRepository.findById(systemSerial.getId()))
                .thenReturn(Optional.of(systemSerial));
    }

    /** Привязка выбранной пары серийников к заказу покупателя. */
    private String attach(Long rowId) {
        return attach(rowId, null);
    }

    private String attach(Long rowId, Map<Long, Long> operationsByRow) {
        return service.attachToOrder(
                rowId,
                customerOrder.getId(),
                systemSerial.getId(),
                serial.getId(),
                operationsByRow,
                null
        );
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
            orderAcceptsSerials();
            stubOrderSave();
        }

        @Test
        @DisplayName("головной заказ становится корневым заказом заказа покупателя")
        void makesHeadOrderRootOfCustomerOrder() {
            ZnpImportRow head = row(1L, "0000007989", BigDecimal.ONE);

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));
            when(importRowRepository.findByStatusOrdered(ZnpImportStatus.PENDING))
                    .thenReturn(List.of(head));
            serialHasFreeOperations(operation1);

            attach(1L);

            ArgumentCaptor<ProductionOrder> saved =
                    ArgumentCaptor.forClass(ProductionOrder.class);
            verify(productionOrderRepository).save(saved.capture());

            ProductionOrder order = saved.getValue();
            assertEquals(
                    "ЗНП-" + LocalDate.now().getYear() + "-0000007989",
                    order.getNumber()
            );
            assertNull(order.getParentProductionOrder(),
                    "головной заказ дерева — корень: у заказа покупателя "
                            + " головного заказа на производство нет");
            assertSame(customerOrder, order.getCustomerOrder(),
                    "дерево привязывается к заказу покупателя");
            assertEquals(LocalDate.of(2026, 12, 20), order.getDueDate(),
                    "срок берётся у заказа покупателя");
        }

        /**
         * Кейс ТП-014: система → датчик → три комплектующих, у
         * датчика четыре группы, и в двух из них по две
         * комплектовочные операции.
         *
         * Номеров ЗНП в датчике столько же, сколько групп (четыре
         * вместе с головным датчиком), а работа на склад уходит по
         * каждой операции: шесть. Число связей «серийник + операция
         * → заказ» и есть то, по чему склад строит разделы.
         */
        @Test
        @DisplayName("четыре группы датчика дают шесть работ на склад")
        void everyGroupOperationReachesWarehouse() {

            ZnpImportRow system = row(1L, "0000009213", BigDecimal.ONE);
            ZnpImportRow sensor = row(2L, "0000009214", BigDecimal.ONE);
            ZnpImportRow first = row(3L, "0000009215", BigDecimal.ONE);
            ZnpImportRow second = row(4L, "0000009216", BigDecimal.ONE);
            ZnpImportRow third = row(5L, "0000009217", BigDecimal.ONE);

            system.setProductLabel("Измеритель температуры многоканальный ДТМ3");
            sensor.setProductLabel(
                    "Измеритель температуры многоточечный ДТМ3-10"
            );
            first.setProductLabel("Элемент чувствительный в сборе");
            second.setProductLabel("Термоэлемент");
            third.setProductLabel("Пайка проводов к плате");

            sensor.setParentRow(system);
            first.setParentRow(sensor);
            second.setParentRow(first);
            third.setParentRow(second);

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(system));
            when(importRowRepository.findByStatusOrdered(ZnpImportStatus.PENDING))
                    .thenReturn(List.of(system, sensor, first, second, third));

            stubSensorRoute();

            attach(1L);

            List<Long> serialIds = List.of(serial.getId());
            ArgumentCaptor<Operation> used =
                    ArgumentCaptor.forClass(Operation.class);

            verify(serialKittingService, times(6)).attach(
                    any(ProductionOrder.class),
                    eq(serialIds),
                    used.capture(),
                    any()
            );

            List<Long> attached = used.getAllValues()
                    .stream()
                    .map(Operation::getId)
                    .toList();

            assertEquals(
                    List.of(500L, 501L, 502L, 503L, 504L, 505L),
                    attached,
                    "каждая операция своей группы обязана стать работой склада"
            );

            verify(productionOrderRepository, times(5))
                    .save(any(ProductionOrder.class));
        }

        /**
         * Маршрут датчика ТП-014: четыре группы, шесть
         * комплектовочных операций, отметка «Основной датчик» на
         * первой группе.
         */
        private void stubSensorRoute() {

            Operation head = operation(operationId(500L));
            Operation cells = operation(operationId(501L));
            Operation element = operation(operationId(502L));
            Operation thermocouple = operation(operationId(503L));
            Operation cells99 = operation(operationId(504L));
            Operation solder = operation(operationId(505L));

            lenient()
                    .when(productionOrderService
                            .findSerialKittingOperations(serial.getId()))
                    .thenReturn(List.of(
                            head, cells, element, thermocouple,
                            cells99, solder
                    ));

            ProductClassifier classifier = new ProductClassifier();
            classifier.setId(1081L);

            lenient().when(serial.getProductClassifier())
                    .thenReturn(classifier);
            lenient()
                    .when(kittingGroupMatcher.groupRouteOperations(any()))
                    .thenReturn(List.of(
                            head, cells, element, thermocouple,
                            cells99, solder
                    ));

            lenient().when(serialLinkRepository
                    .findCoveredOperationIdsBySerialId(serial.getId()))
                    .thenReturn(java.util.Set.of());

            stubbedGroups.add(new ZnpKittingGroupMatcher.KittingGroup(
                    1, null, "Измеритель температуры многоточечный ДТМ3-10",
                    head.getId(), "Комплектование ДТМ3-10",
                    List.of(head.getId(), cells.getId()),
                    List.of("Комплектование ДТМ3-10", "Комплектование ЯПР61")
            ));
            stubbedGroups.add(new ZnpKittingGroupMatcher.KittingGroup(
                    2, null, "Элемент чувствительный в сборе",
                    element.getId(), "Комплектование элемента",
                    List.of(element.getId()),
                    List.of("Комплектование элемента")
            ));
            stubbedGroups.add(new ZnpKittingGroupMatcher.KittingGroup(
                    3, null, "Термоэлемент",
                    thermocouple.getId(), "Комплектование термопары",
                    List.of(thermocouple.getId(), cells99.getId()),
                    List.of("Комплектование термопары",
                            "Комплектование ЯПР99")
            ));
            stubbedGroups.add(new ZnpKittingGroupMatcher.KittingGroup(
                    4, null, "Пайка проводов к плате",
                    solder.getId(), "Комплектование пайки",
                    List.of(solder.getId()),
                    List.of("Комплектование пайки")
            ));

            lenient().when(kittingGroupMatcher.mainSensorGroupSlot(any()))
                    .thenReturn(1);

            /*
             * Подбор изделий: система, датчик и комплектующие —
             * разные виды, и от вида зависит, какой серийник выдаётся
             * заказу и какие операции он занимает.
             */
            lenient().when(productMatcher.match(any(), any(), any()))
                    .thenAnswer(invocation -> {
                        String label = invocation.getArgument(0);

                        if (label.contains("многоканальный")) {
                            return match(ProductType.SYSTEM);
                        }

                        if (label.contains("многоточечный")) {
                            return match(ProductType.SENSOR);
                        }

                        return match(ProductType.CELL);
                    });
        }

        /** Найденное изделие заданного вида. */
        private ZnpImportProductMatcher.ProductMatch match(
                ProductType type
        ) {

            return new ZnpImportProductMatcher.ProductMatch(
                    777L, 5116, "5116 — ЯТВ11Р",
                    type, 55L, "ЯТВ11Р",
                    List.of(), null
            );
        }

        /** Операция с заданным идентификатором. */
        private Operation operation(Long id) {

            Operation operation = org.mockito.Mockito.mock(Operation.class);
            lenient().when(operation.getId()).thenReturn(id);

            return operation;
        }

        /** Идентификатор операции как Long. */
        private static Long operationId(long id) {
            return id;
        }

        /**
         * Кейс ТП-021: у маршрута датчика четыре группы, отметка
         * «Основной датчик» стоит на второй, «Система» — на первой.
         *
         * Заказ системы закрывает группу «Система» операцией
         * «Комплектование прибора для системы» (KITTING_DEVICE),
         * заказ датчика — основную группу, комплектующие — оставшиеся
         * две. Склад видит работу по каждой операции группы: у системы
         * связь идёт по серийнику системы, у датчика и комплектующих —
         * по серийнику датчика.
         */
        @Test
        @DisplayName("система получает группу «Система», датчик — основную")
        void systemGroupGoesToSystemOrder() {
            ZnpImportRow system = row(1L, "0000009364", BigDecimal.ONE);
            ZnpImportRow sensor = row(2L, "0000009365", BigDecimal.ONE);
            ZnpImportRow first = row(3L, "0000009366", BigDecimal.ONE);
            ZnpImportRow second = row(4L, "0000009367", BigDecimal.ONE);

            system.setProductLabel(
                    "Измеритель уровня многофункциональный ДУУ4МА");
            sensor.setProductLabel(
                    "Датчик уровня ультразвуковой ДУУ2М-12-1");
            first.setProductLabel("Элемент чувствительный в сборе");
            second.setProductLabel(
                    "Элемент чувствительный в сборе "
                            + "(Сборка законцовки 14мм)");

            sensor.setParentRow(system);
            first.setParentRow(sensor);
            second.setParentRow(sensor);

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(system));
            when(importRowRepository.findByStatusOrdered(
                    ZnpImportStatus.PENDING))
                    .thenReturn(List.of(system, sensor, first, second));

            Operation device = operation(360L);
            Operation cells21 = operation(144L);
            Operation material21 = operation(146L);
            Operation floats = operation(147L);
            Operation cells20 = operation(143L);
            Operation material20 = operation(145L);
            Operation ends = operation(361L);

            ProductClassifier classifier = new ProductClassifier();
            classifier.setId(1236L);

            lenient().when(serial.getProductClassifier())
                    .thenReturn(classifier);
            lenient().when(kittingGroupMatcher.groupRouteOperations(any()))
                    .thenReturn(List.of(
                            cells20, cells21, material20, material21,
                            floats, device, ends
                    ));
            lenient().when(serialLinkRepository
                    .findCoveredOperationIdsBySerialId(any()))
                    .thenReturn(java.util.Set.of());

            stubbedGroups.add(group(
                    1, "Система",
                    "Измеритель уровня многофункциональный ДУУ4МА",
                    device
            ));
            stubbedGroups.add(group(
                    2, "Датчик",
                    "Датчик уровня ультразвуковой ДУУ2М-12-1",
                    cells21, material21, floats
            ));
            stubbedGroups.add(group(
                    3, "Элемент",
                    "Элемент чувствительный в сборе",
                    cells20, material20
            ));
            stubbedGroups.add(group(
                    4, "Элемент с законцовкой",
                    "Элемент чувствительный в сборе "
                            + "(Сборка законцовки 14мм)",
                    ends
            ));

            lenient().when(kittingGroupMatcher.mainSensorGroupSlot(any()))
                    .thenReturn(2);
            lenient().when(kittingGroupMatcher.mainSystemGroupSlot(any()))
                    .thenReturn(1);

            lenient().when(productMatcher.match(any(), any(), any()))
                    .thenAnswer(invocation -> {
                        String label = invocation.getArgument(0);

                        if (label.contains("Измеритель уровня")) {
                            return match(ProductType.SYSTEM);
                        }

                        if (label.contains("Датчик уровня")) {
                            return match(ProductType.SENSOR);
                        }

                        return match(ProductType.CELL);
                    });

            attach(1L);

            ArgumentCaptor<ProductionOrder> orders =
                    ArgumentCaptor.forClass(ProductionOrder.class);

            verify(productionOrderRepository, times(4))
                    .save(orders.capture());

            List<ProductionOrder> saved = orders.getAllValues();

            assertSame(device, saved.get(0).getProductionOperation(),
                    "заказ системы закрывает группу «Система» "
                            + "комплектованием прибора");
            assertSame(cells21, saved.get(1).getProductionOperation(),
                    "заказ датчика закрывает основную группу");
            assertSame(cells20, saved.get(2).getProductionOperation(),
                    "первое комплектующее — группа слота 3");
            assertSame(ends, saved.get(3).getProductionOperation(),
                    "второе комплектующее — группа слота 4");

            List<Long> systemSerialIds = List.of(systemSerial.getId());
            List<Long> sensorSerialIds = List.of(serial.getId());

            verify(serialKittingService).attach(
                    eq(saved.get(0)), eq(systemSerialIds),
                    eq(device), any());
            verify(serialKittingService).attach(
                    eq(saved.get(1)), eq(sensorSerialIds),
                    eq(cells21), any());
            verify(serialKittingService).attach(
                    eq(saved.get(1)), eq(sensorSerialIds),
                    eq(material21), any());
            verify(serialKittingService).attach(
                    eq(saved.get(1)), eq(sensorSerialIds),
                    eq(floats), any());
            verify(serialKittingService).attach(
                    eq(saved.get(2)), eq(sensorSerialIds),
                    eq(cells20), any());
            verify(serialKittingService).attach(
                    eq(saved.get(2)), eq(sensorSerialIds),
                    eq(material20), any());
            verify(serialKittingService).attach(
                    eq(saved.get(3)), eq(sensorSerialIds),
                    eq(ends), any());
        }

        /** Группа маршрута с операциями в порядке маршрута. */
        private ZnpKittingGroupMatcher.KittingGroup group(
                int slot,
                String name,
                String itemName,
                Operation... operations
        ) {
            List<Long> ids = new java.util.ArrayList<>();
            List<String> labels = new java.util.ArrayList<>();

            for (Operation operation : operations) {
                ids.add(operation.getId());
                labels.add("Операция " + operation.getId());
            }

            return new ZnpKittingGroupMatcher.KittingGroup(
                    slot,
                    name,
                    itemName,
                    ids.isEmpty() ? null : ids.get(0),
                    labels.isEmpty() ? null : labels.get(0),
                    List.copyOf(ids),
                    List.copyOf(labels)
            );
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

            attach(1L);

            ArgumentCaptor<ProductionOrder> saved =
                    ArgumentCaptor.forClass(ProductionOrder.class);
            verify(productionOrderRepository, times(2)).save(saved.capture());

            List<ProductionOrder> orders = saved.getAllValues();

            assertNull(orders.get(0).getParentProductionOrder());
            assertSame(orders.get(0), orders.get(1).getParentProductionOrder(),
                    "входящий заказ обязан стать дочерним головному дерева");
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

            attach(1L);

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

            attach(1L);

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
                    attach(1L);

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
attach(1L);

            assertEquals(ZnpImportStatus.DONE, system.getStatus());

            ArgumentCaptor<ProductionOrder> orders =
                    ArgumentCaptor.forClass(ProductionOrder.class);

            verify(productionOrderRepository, times(5))
                    .save(orders.capture());

            List<ProductionOrder> saved = orders.getAllValues();

            String year = String.valueOf(LocalDate.now().getYear());

            assertEquals("ЗНП-" + year + "-0000009193",
                    saved.get(0).getNumber());
            assertNull(
                    saved.get(0).getProductionOperation(),
                    "система не берёт операцию из маршрута датчика"
            );
            assertEquals("ЗНП-" + year + "-0000009194",
                    saved.get(1).getNumber());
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

        @Test
        @DisplayName("под датчиком всё дерево сводится в одну ветку")
        void chainBelowSensor() {
            ZnpImportRow system = row(1L, "0000009193", BigDecimal.ONE);
            ZnpImportRow sensor = row(2L, "0000009194", BigDecimal.ONE);
            ZnpImportRow first = row(3L, "0000009195", BigDecimal.ONE);
            ZnpImportRow second = row(4L, "0000009196", BigDecimal.ONE);
            ZnpImportRow third = row(5L, "0000009197", BigDecimal.ONE);

            system.setProductLabel(
                    "Измеритель температуры многоканальный ДТМ3 Исполнение 0");
            sensor.setProductLabel(
                    "Измеритель температуры многоточечный ДТМ3-10");
            first.setProductLabel("Элемент чувствительный в сборе");
            second.setProductLabel("Элемент чувствительный в сборе");
            third.setProductLabel("Элемент чувствительный в сборе");

            sensor.setParentRow(system);
            // Выгрузка ветвит: три комплектующих лежат прямо под датчиком.
            first.setParentRow(sensor);
            second.setParentRow(sensor);
            third.setParentRow(sensor);

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(system));
            when(importRowRepository.findByStatusOrdered(ZnpImportStatus.PENDING))
                    .thenReturn(
                            List.of(system, sensor, first, second, third)
                    );

            stubKittingTarget();

            serialHasFreeOperations(operation1, operation2, operation3);

            attach(1L);

            ArgumentCaptor<ProductionOrder> orders =
                    ArgumentCaptor.forClass(ProductionOrder.class);

            verify(productionOrderRepository, times(5))
                    .save(orders.capture());

            List<ProductionOrder> saved = orders.getAllValues();

            assertSame(saved.get(0), saved.get(1).getParentProductionOrder(),
                    "датчик остаётся под системой");
            assertSame(saved.get(1), saved.get(2).getParentProductionOrder(),
                    "первое комплектующее встаёт под датчик");
            assertSame(saved.get(2), saved.get(3).getParentProductionOrder(),
                    "второе комплектующее идёт после первого, а не рядом");
            assertSame(saved.get(3), saved.get(4).getParentProductionOrder(),
                    "третье комплектующее замыкает цепочку");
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
            orderAcceptsSerials();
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
attach(1L, chosen);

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
attach(1L, chosen);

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
                    () -> attach(1L, chosen)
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
                    () -> attach(1L, chosen)
            );

            assertTrue(exception.getMessage().contains("не входит в свободные"),
                    exception.getMessage());
        }

        @Test
        @DisplayName("предложение операции идёт по группе комплектования")
        void suggestsOperationByKittingGroup() {
            ZnpImportRow head = row(1L, "0000007989", BigDecimal.ONE);
            head.setProductLabel("Элемент чувствительный");

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));
            when(importRowRepository.findByStatusOrdered(ZnpImportStatus.PENDING))
                    .thenReturn(List.of(head));
            serialHasFreeOperations(operation1, operation2);
            stubKittingGroup("Элемент чувствительный", 501L);

            Map<Long, Long> suggestions =
                    service.suggestedOperations(1L, serial.getId());

            assertEquals(501L, suggestions.get(1L),
                    "совпадение по названию изделия группы важнее первой свободной");
        }

        @Test
        @DisplayName("невыбранная позиция при ручном выборе ищет совпадение")
        void unchosenPositionMatchesKittingGroup() {
            stubOrderSave();
            ZnpImportRow head = row(1L, "0000007989", BigDecimal.ONE);
            ZnpImportRow child = row(2L, "0000007990", BigDecimal.ONE);
            child.setParentRow(head);
            child.setProductLabel("Элемент чувствительный");

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));
            when(importRowRepository.findByStatusOrdered(ZnpImportStatus.PENDING))
                    .thenReturn(List.of(head, child));
            serialHasFreeOperations(operation1, operation2);
            stubKittingGroup("Элемент чувствительный", 501L);

            Map<Long, Long> chosen = new LinkedHashMap<>();
            chosen.put(1L, 500L);
            attach(1L, chosen);

            List<Long> serialIds = List.of(serial.getId());
            ArgumentCaptor<Operation> used =
                    ArgumentCaptor.forClass(Operation.class);
            verify(serialKittingService, times(2)).attach(
                    any(ProductionOrder.class), eq(serialIds),
                    used.capture(), any()
            );

            assertSame(operation1, used.getAllValues().get(0));
            assertSame(operation2, used.getAllValues().get(1),
                    "невыбранная позиция получает операцию по znpItemName");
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

            orderAcceptsSerials();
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
                    () -> attach(1L)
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
        @DisplayName("заказ в статусе «Новый» не принимает привязку ЗНП")
        void refusesUnplannedCustomerOrder() {
            /*
             * Порядок жёсткий: заказ покупателя ставится в план, и
             * только потом к его позициям привязываются ЗНП. Привязка
             * к заказу в статусе «Новый» отклоняется — иначе задания
             * склада не появились бы ни у кого.
             */
            customerOrder.setStatus(CustomerOrderStatus.NEW);

            ZnpImportRow head = row(1L, "0000007989", BigDecimal.ONE);
            orderAcceptsSerials();
            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));

            IllegalStateException exception = assertThrows(
                    IllegalStateException.class,
                    () -> attach(1L)
            );

            assertTrue(
                    exception.getMessage().contains("не поставлен в план"),
                    exception.getMessage());

            // До записи дела не доходит: заказ-комплектующий не создан.
            verify(productionOrderRepository, never()).save(any());
            verify(importRowRepository, never()).saveAll(any());
            assertEquals(ZnpImportStatus.PENDING, head.getStatus());
        }

        @Test
        @DisplayName("неопределённый вид привязывается: дерево иерархии")
        void attachesRowWithoutKind() {
            stubOrderSave();
            orderAcceptsSerials();

            ZnpImportRow head = row(1L, "0000007989", BigDecimal.ONE);
            ZnpImportRow child = row(2L, "0000007990", BigDecimal.ONE);
            child.setParentRow(head);

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));
            when(importRowRepository.findByStatusOrdered(ZnpImportStatus.PENDING))
                    .thenReturn(List.of(head, child));
            serialHasFreeOperations(operation1, operation2);

            attach(1L);

            assertEquals(ZnpImportKind.PRODUCTION, head.getKind(),
                    "после привязки вид становится производственным");
            assertEquals(ZnpImportKind.PRODUCTION, child.getKind(),
                    "входящие дерева тоже становятся производственными");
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
                    () -> attach(1L)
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
                    () -> attach(1L)
            );

            assertTrue(exception.getMessage().contains("уже обработана"),
                    exception.getMessage());
            verifyNoInteractions(serialKittingService);
        }

        @Test
        @DisplayName("без выбранного заказа покупателя — отказ")
        void requiresCustomerOrder() {
            ZnpImportRow head = row(1L, "0000007989", BigDecimal.ONE);

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));

            IllegalArgumentException exception = assertThrows(
                    IllegalArgumentException.class,
                    () -> service.attachToOrder(
                            1L, null, systemSerial.getId(), serial.getId(),
                            null, null
                    )
            );

            assertTrue(exception.getMessage().contains("заказ покупателя"),
                    exception.getMessage());
        }

        /**
         * Серийник чужого заказа не принимается: номер обязан лежать
         * в позициях выбранного заказа покупателя.
         */
        @Test
        @DisplayName("серийник чужого заказа не принимается")
        void requiresSerialOfSameCustomerOrder() {
            ZnpImportRow head = row(1L, "0000007989", BigDecimal.ONE);

            when(customerOrderRepository.findById(customerOrder.getId()))
                    .thenReturn(Optional.of(customerOrder));
            when(productSerialRepository.findById(systemSerial.getId()))
                    .thenReturn(Optional.of(systemSerial));
            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));

            ProductSerial foreign = org.mockito.Mockito
                    .mock(ProductSerial.class);

            lenient().when(foreign.getId()).thenReturn(999L);
            lenient().when(foreign.getFullNumber()).thenReturn("999999999");
            lenient().when(foreign.getCustomerOrderItem()).thenReturn(null);

            when(productSerialRepository.findById(999L))
                    .thenReturn(Optional.of(foreign));

            IllegalArgumentException exception = assertThrows(
                    IllegalArgumentException.class,
                    () -> service.attachToOrder(
                            1L, customerOrder.getId(),
                            systemSerial.getId(), 999L, null, null
                    )
            );

            assertTrue(exception.getMessage().contains("не относится"),
                    exception.getMessage());
        }

        /**
         * Занятый номер второй раз не привязывается: одна операция
         * датчика впускает один заказ.
         */
        @Test
        @DisplayName("уже занятый серийник не принимается")
        void requiresFreeSerial() {
            ZnpImportRow head = row(1L, "0000007989", BigDecimal.ONE);

            orderAcceptsSerials();
            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));

            ProductionOrder taken = new ProductionOrder();

            taken.setId(120L);
            taken.setNumber("ЗП-2026-023");

            lenient().when(serial.getIssuedProductionOrder())
                    .thenReturn(taken);

            IllegalStateException exception = assertThrows(
                    IllegalStateException.class,
                    () -> attach(1L)
            );

            assertTrue(exception.getMessage().contains("уже привязан"),
                    exception.getMessage());
            verify(productionOrderRepository, never())
                    .save(any(ProductionOrder.class));
        }

        /**
         * Удалённый заказ номер не держит.
         *
         * Сценарий заказа 478: диспетчер снимает привязку, заказ уходит
         * в историю, и номер обязан вернуться в свободный резерв —
         * иначе счётчик свободных пар не восстановится, а следующая
         * привязка откажет «уже привязан».
         */
        @Test
        @DisplayName("номер удалённого заказа снова свободен")
        void acceptsSerialOfDeletedOrder() {
            ZnpImportRow head = row(1L, "0000007989", BigDecimal.ONE);

            orderAcceptsSerials();
            stubOrderSave();

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));
            when(importRowRepository.findByStatusOrdered(ZnpImportStatus.PENDING))
                    .thenReturn(List.of(head));
            serialHasFreeOperations(operation1);

            ProductionOrder deleted = new ProductionOrder();

            deleted.setId(120L);
            deleted.setNumber("ЗП-2026-023");
            deleted.setActive(false);

            lenient().when(serial.getIssuedProductionOrder())
                    .thenReturn(deleted);

            attach(1L);

            assertEquals(ZnpImportStatus.DONE, head.getStatus());
            verify(productionOrderRepository, times(1))
                    .save(any(ProductionOrder.class));
        }

        /** Отменённый, но ещё действующий заказ номер тоже не держит. */
        @Test
        @DisplayName("номер отменённого заказа снова свободен")
        void acceptsSerialOfCancelledOrder() {
            ZnpImportRow head = row(1L, "0000007989", BigDecimal.ONE);

            orderAcceptsSerials();
            stubOrderSave();

            when(importRowRepository.findById(1L))
                    .thenReturn(Optional.of(head));
            when(importRowRepository.findByStatusOrdered(ZnpImportStatus.PENDING))
                    .thenReturn(List.of(head));
            serialHasFreeOperations(operation1);

            ProductionOrder cancelled = new ProductionOrder();

            cancelled.setId(120L);
            cancelled.setNumber("ЗП-2026-023");
            cancelled.setStatus(
                    ru.company.production.entity.ProductionOrderStatus.CANCELLED
            );

            lenient().when(serial.getIssuedProductionOrder())
                    .thenReturn(cancelled);

            attach(1L);

            assertEquals(ZnpImportStatus.DONE, head.getStatus());
            verify(productionOrderRepository, times(1))
                    .save(any(ProductionOrder.class));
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

        @Test
        @DisplayName("уже заведённый в базе ЗНП не попадает в буфер")
        void skipsNumberAlreadyExisting() {
            when(importRowRepository.findByStatusOrdered(ZnpImportStatus.PENDING))
                    .thenReturn(List.of());
            when(productionOrderRepository.findExistingNumbers(
                    anyCollection()
            )).thenReturn(List.of("0000007711"));
            when(parser.parse(any())).thenReturn(
                    new OneCZnpImportParser.ParsedZnpImport("Заказы", List.of(
                            source("0000007711", null, "Датчик", BigDecimal.ONE),
                            source("0000007712", null, "Датчик", BigDecimal.ONE)
                    ))
            );
            when(importRowRepository.save(any(ZnpImportRow.class)))
                    .thenAnswer(invocation -> {
                        ZnpImportRow argument = invocation.getArgument(0);
                        argument.setId(20L);
                        return argument;
                    });

            ZnpImportService.ImportSummary summary =
                    service.importFile(file, null);

            assertEquals(2, summary.total());
            assertEquals(1, summary.added());
            assertEquals(1, summary.existing());
            assertEquals(0, summary.duplicates());
            verify(importRowRepository, times(1))
                    .save(any(ZnpImportRow.class));
            assertTrue(summary.message().contains("уже заведённых"),
                    summary.message());
        }

        @Test
        @DisplayName("обработанная строка буфера не возвращается в очередь")
        void skipsNumberAlreadyDone() {
            when(importRowRepository.findByStatusOrdered(ZnpImportStatus.PENDING))
                    .thenReturn(List.of());
            when(productionOrderRepository.findExistingNumbers(
                    anyCollection()
            )).thenReturn(List.of());
            when(importRowRepository.findByStatusAndOrderNumberIn(
                    eq(ZnpImportStatus.DONE), anyList()
            )).thenReturn(List.of(
                    row(30L, "0000007711", BigDecimal.ONE)
            ));
            when(parser.parse(any())).thenReturn(
                    new OneCZnpImportParser.ParsedZnpImport("Заказы", List.of(
                            source("0000007711", null, "Датчик", BigDecimal.ONE)
                    ))
            );

            ZnpImportService.ImportSummary summary =
                    service.importFile(file, null);

            assertEquals(0, summary.added());
            assertEquals(1, summary.existing());
            verify(importRowRepository, never()).save(any());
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
                    () -> attach(2L)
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
            orderAcceptsSerials();
            serialHasFreeOperations(operation1);
            stubOrderSave();
            when(importRowRepository.findByStatusOrdered(ZnpImportStatus.PENDING))
                    .thenReturn(List.of(child));
            when(importRowRepository.saveAll(anyList()))
                    .thenAnswer(invocation -> invocation.getArgument(0));

            attach(2L);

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
            orderAcceptsSerials();
            serialHasFreeOperations(operation1);
            stubOrderSave();
            when(importRowRepository.findByStatusOrdered(ZnpImportStatus.PENDING))
                    .thenReturn(List.of(child));
            when(importRowRepository.saveAll(anyList()))
                    .thenAnswer(invocation -> invocation.getArgument(0));

            attach(2L);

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
