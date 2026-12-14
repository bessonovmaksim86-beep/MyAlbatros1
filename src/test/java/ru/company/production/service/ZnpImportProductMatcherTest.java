package ru.company.production.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import ru.company.production.entity.ProductClassifier;
import ru.company.production.entity.ProductType;
import ru.company.production.entity.SensorCatalog;
import ru.company.production.repository.ProductClassifierRepository;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

/**
 * Сопоставление строк выгрузки 1С с номенклатурой классификатора.
 *
 * <p>Три правила, каждое из которых видно диспетчеру на странице
 * привязки и в предзаполнении формы:
 *
 * <ul>
 *   <li>полное обозначение датчика разбирается матчером номенклатуры,
 *       и род датчика едет в результат — по нему сверяется выпуск;</li>
 *   <li>ячейка, прибор и система ищутся по обозначению, причём
 *       сначала берётся токен целиком, а затем его база до дефиса:
 *       выгрузка печатает «ЯК10-09», классификатор знает «ЯК10»;</li>
 *   <li>обозначение обязано совпасть с границей слова — «ЯПР2» не
 *       имеет права находить «ЯПР20М», иначе диспетчер привяжет
 *       чужое изделие и не заметит.</li>
 * </ul>
 *
 * <p>Репозиторий мокается одной настройкой с таблицей ожидаемых
 * ответов: сервис перебирает виды изделия, и точечные стабы под
 * каждый вид заставили бы тест повторять обход сервиса, а не
 * проверять его результат.
 */
@ExtendWith(MockitoExtension.class)
class ZnpImportProductMatcherTest {

    @Mock
    private ProductClassifierRepository classifierRepository;

    @Mock
    private SensorClassifierMatcher sensorClassifierMatcher;

    private ZnpImportProductMatcher matcher;

    /** Ожидаемая выдача классификатора: «тип|обозначение» → изделия. */
    private final Map<String, List<ProductClassifier>> table =
            new HashMap<>();

    @BeforeEach
    void setUp() {
        matcher = new ZnpImportProductMatcher(
                classifierRepository, sensorClassifierMatcher
        );

        /*
         * Датчик по умолчанию не разбирается: строка выгрузки
         * обязана сначала попробоваться как датчик, а в этих тестах
         * датчиком являются только позиции с полным обозначением,
         * где настройка переопределяется явно.
         */
        lenient().when(sensorClassifierMatcher.match(any()))
                .thenThrow(new IllegalArgumentException("род не найден"));

        lenient().when(classifierRepository.findByNameContaining(
                any(ProductType.class), any()
        )).thenAnswer(invocation -> {
            ProductType type = invocation.getArgument(0);
            String token = invocation.getArgument(1);

            return table.getOrDefault(type + "|" + token, List.of());
        });
    }

    /** Кладёт в «базу данных» изделие этого вида с этим обозначением. */
    private ProductClassifier classifier(
            long id, int code, ProductType type, String name
    ) {
        ProductClassifier classifier = new ProductClassifier();

        classifier.setId(id);
        classifier.setCode(code);
        classifier.setProductType(type);
        classifier.setName(name);

        return classifier;
    }

    private void expect(ProductType type, String token,
                        ProductClassifier... found) {
        table.put(type + "|" + token, List.of(found));
    }

    /* ================================================================
     * Датчик
     * ================================================================ */

    @Test
    @DisplayName("полное обозначение датчика разбирается матчером номенклатуры")
    void sensorByFullDesignation() {

        SensorCatalog catalog = new SensorCatalog();

        catalog.setId(100L);
        catalog.setName("Датчик уровня ультразвуковой ДУУ2М");

        ProductClassifier sensor = classifier(
                7L, 1212, ProductType.SENSOR, "01-1"
        );

        sensor.setSensorCatalog(catalog);

        /*
         * doReturn, а не when: матчер датчика уже настроен бросать
         * исключение, и ordinary when(...) реально вызвал бы match
         * на моке — исключение прилетело бы в сам тест.
         */
        doReturn(new SensorClassifierMatcher.Match(sensor, catalog, "01-1"))
                .when(sensorClassifierMatcher)
                .match("Датчик уровня ультразвуковой ДУУ2М-01-1");

        var result = matcher.match(
                "Датчик уровня ультразвуковой ДУУ2М-01-1", null
        );

        assertTrue(result.matched());
        assertEquals(7L, result.classifierId());
        assertEquals(ProductType.SENSOR, result.productType());

        /*
         * Род обязано вернуть: страница привязки сверяет с ним
         * выпуски, и без него остался бы только один классификатор
         * конкретного исполнения.
         */
        assertEquals(100L, result.sensorCatalogId());
    }

    @Test
    @DisplayName("датчик не разобрался — ищется изделие по обозначению")
    void sensorFailureFallsBackToDesignation() {

        expect(ProductType.CELL, "ЯТВ11Р",
                classifier(5116L, 5116, ProductType.CELL, "ЯТВ11Р"));

        var result = matcher.match("Подсборка ЯТВ11Р 469155.037", null);

        assertTrue(result.matched());
        assertEquals(5116L, result.classifierId());
        assertEquals(ProductType.CELL, result.productType());
    }

    /* ================================================================
     * Обозначение
     * ================================================================ */

    @Test
    @DisplayName("обозначение с дефисом: ищется токен целиком, затем база")
    void designationBaseAfterDash() {

        expect(ProductType.CELL, "ЯК10",
                classifier(4683L, 4683, ProductType.CELL, "ЯК10"));

        var result = matcher.match("Подсборка ЯК10-09 468347.009", null);

        assertTrue(result.matched(),
                "выгрузка печатает исполнение, классификатор — базу");
        assertEquals(4683L, result.classifierId());
    }

    @Test
    @DisplayName("обозначение с дефисом находится целиком")
    void designationWithDashMatchesWholeToken() {

        expect(ProductType.SYSTEM, "БУЭП-2",
                classifier(9001L, 9001, ProductType.SYSTEM, "БУЭП-2"));

        var result = matcher.match(
                "Блок комбинированный БУЭП-2 468369.012-01-КС", "Изм.7"
        );

        assertTrue(result.matched());
        assertEquals(9001L, result.classifierId());
    }

    @Test
    @DisplayName("обозначение не найдено — причина видна диспетчеру")
    void nothingFoundExplainsWhy() {

        var result = matcher.match("Заглушка 469999.001", null);

        assertFalse(result.matched());
        assertNull(result.classifierId());
        assertTrue(result.problem() != null && !result.problem().isBlank(),
                "пустой результат без причины бесполезен на экране");
    }

    @Test
    @DisplayName("несколько изделий — выбор остаётся за диспетчером")
    void ambiguousKeepsVariants() {

        table.put(ProductType.CELL + "|ЯПР54", List.of(
                classifier(10L, 10, ProductType.CELL, "ЯПР54"),
                classifier(11L, 11, ProductType.CELL, "ЯПР54М")
        ));

        var result = matcher.match("Подсборка ЯПР54 468157.114", null);

        assertFalse(result.matched(),
                "угадывать изделие нельзя: у двух ячеек разные маршруты");
        assertEquals(2, result.variants().size());
        assertTrue(result.ambiguous());
    }

    /* ================================================================
     * Система ДТМ3 по исполнению
     * ================================================================ */

    /** Пять систем ДТМ3, как в классификаторе (миграция V68). */
    private void expectSystemDtm3() {

        table.put(ProductType.SYSTEM + "|ДТМ3", List.of(
                classifier(3004L, 3004, ProductType.SYSTEM, "Система ДТМ3"),
                classifier(3005L, 3005, ProductType.SYSTEM, "Система ДТМ3-01"),
                classifier(3006L, 3006, ProductType.SYSTEM, "Система ДТМ3-02"),
                classifier(3007L, 3007, ProductType.SYSTEM, "Система ДТМ3-03"),
                classifier(3008L, 3008, ProductType.SYSTEM, "Система ДТМ3-04")
        ));
    }

    @Test
    @DisplayName("ДТМ3 Исполнение 0 — система ДТМ3 (3004)")
    void dtm3ExecutionZero() {

        expectSystemDtm3();

        var result = matcher.match(
                "Измеритель температуры многоканальный ДТМ3 Исполнение 0",
                null
        );

        assertTrue(result.matched(),
                "исполнение однозначно называет систему: «не расшифровано» "
                        + "оставляло бы диспетчера угадывать код из пяти");
        assertEquals(3004, result.code());
        assertEquals(ProductType.SYSTEM, result.productType());
    }

    @Test
    @DisplayName("ДТМ3 Исполнение 1 — система ДТМ3-01 (3005)")
    void dtm3ExecutionOne() {

        expectSystemDtm3();

        var result = matcher.match(
                "Измеритель температуры многоканальный ДТМ3 Исполнение 1",
                null
        );

        assertTrue(result.matched());
        assertEquals(3005, result.code());
        assertEquals(ProductType.SYSTEM, result.productType());
    }

    @Test
    @DisplayName("все исполнения до 4: система ДТМ3…ДТМ3-04 (3004–3008)")
    void dtm3EveryExecution() {

        expectSystemDtm3();

        int[] codes = {3004, 3005, 3006, 3007, 3008};

        for (int execution = 0; execution < codes.length; execution++) {

            var result = matcher.match(
                    "Измеритель температуры многоканальный ДТМ3 "
                            + "Исполнение " + execution,
                    null
            );

            assertTrue(result.matched(),
                    "исполнение " + execution + " обязано разбираться");
            assertEquals(codes[execution], result.code());
            assertEquals(ProductType.SYSTEM, result.productType());
        }
    }

    @Test
    @DisplayName("исполнение вне справочника систем — подбор прежний")
    void dtm3UnknownExecution() {

        expectSystemDtm3();

        var result = matcher.match(
                "Измеритель температуры многоточечный ДТМ3 Исполнение 9",
                null
        );

        assertFalse(result.matched(),
                "системы ДТМ3-05 в классификаторе нет: код угадывать нельзя");
        assertEquals(5, result.variants().size());
    }

    @Test
    @DisplayName("ДТМ3 без исполнения — варианты остаются за диспетчером")
    void dtm3WithoutExecutionKeepsVariants() {

        expectSystemDtm3();

        var result = matcher.match(
                "Измеритель температуры многоточечный ДТМ3-10 · 1-16,00-I",
                null
        );

        assertFalse(result.matched(),
                "без исполнения правило не действует: код системы угадывать нельзя");
        assertEquals(5, result.variants().size());
        assertTrue(result.ambiguous());
    }

    /* ================================================================
     * Граница совпадения
     * ================================================================ */

    @Test
    @DisplayName("короткое обозначение не находит продолжённое цифрой")
    void boundaryRejectsLongerDesignation() {

        /*
         * Репозиторий ищет подстрокой и вернул «ЯПР20М» на запрос
         * «ЯПР2»: границу обязан проверить сервис, иначе выгрузка на
         * ЯПР2 привязалась бы к чужой ячейке.
         */
        expect(ProductType.CELL, "ЯПР2",
                classifier(20L, 20, ProductType.CELL, "ЯПР20М"));
        expect(ProductType.CELL, "ЯПР",
                classifier(20L, 20, ProductType.CELL, "ЯПР20М"));

        var result = matcher.match("Элемент ЯПР2", null);

        assertFalse(result.matched());
    }

    @Test
    @DisplayName("пустой текст блока не разбирается")
    void emptyText() {

        var result = matcher.match(null, "  ");

        assertFalse(result.matched());
        assertTrue(result.problem() != null);
    }
}
