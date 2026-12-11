package ru.company.production.service;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import ru.company.production.config.OneCAgentProperties;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Клиент агента 1С: что сервер делает с ответами агента.
 *
 * <p>Смысл теста в том, что агент — чужой процесс на чужой машине, и
 * его ответы бывают какими угодно: отчёт есть, отчёта нет, токен не
 * тот, порт закрыт. Все эти случаи обязаны доходить до диспетчера
 * понятной фразой: человек нажимает кнопку перед открытым отчётом и
 * должен понимать, почему данные не пришли.
 *
 * <p>Заглушка поднимается настоящим {@link HttpServer} на свободном
 * порту loopback: так проверяется и путь запроса (метод, заголовок
 * токена, кодирование названия), а не только разбор строки.
 */
class OneCAgentServiceTest {

    private HttpServer server;

    private OneCAgentProperties properties;

    /** Что вернёт заглушка: код и тело. */
    private final AtomicReference<Integer> responseCode =
            new AtomicReference<>(200);

    private final AtomicReference<String> responseBody =
            new AtomicReference<>("Номер\tКоличество");

    /** Последний полученный заголовок токена. */
    private final AtomicReference<String> receivedToken =
            new AtomicReference<>();

    /** Последний полученный путь с параметрами. */
    private final AtomicReference<String> receivedUri =
            new AtomicReference<>();

    /** Последний полученный метод. */
    private final AtomicReference<String> receivedMethod =
            new AtomicReference<>();

    @BeforeEach
    void startStub() throws IOException {

        server = HttpServer.create(
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 0),
                0
        );

        server.createContext("/copy", exchange -> {

            receivedToken.set(
                    exchange.getRequestHeaders().getFirst("X-Onec-Token"));
            receivedUri.set(exchange.getRequestURI().toString());
            receivedMethod.set(exchange.getRequestMethod());

            byte[] bytes = responseBody.get()
                    .getBytes(StandardCharsets.UTF_8);

            exchange.sendResponseHeaders(
                    responseCode.get(), bytes.length);

            try (OutputStream output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        });

        server.createContext("/open", exchange -> {

            receivedToken.set(
                    exchange.getRequestHeaders().getFirst("X-Onec-Token"));
            receivedUri.set(exchange.getRequestURI().toString());
            receivedMethod.set(exchange.getRequestMethod());

            byte[] bytes = responseBody.get()
                    .getBytes(StandardCharsets.UTF_8);

            exchange.sendResponseHeaders(
                    responseCode.get(), bytes.length);

            try (OutputStream output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        });

        server.createContext("/ui", exchange -> {

            receivedToken.set(
                    exchange.getRequestHeaders().getFirst("X-Onec-Token"));
            receivedUri.set(exchange.getRequestURI().toString());
            receivedMethod.set(exchange.getRequestMethod());

            byte[] bytes = responseBody.get()
                    .getBytes(StandardCharsets.UTF_8);

            exchange.sendResponseHeaders(
                    responseCode.get(), bytes.length);

            try (OutputStream output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        });

        server.start();

        properties = new OneCAgentProperties();
        properties.setEnabled(true);
        properties.setUrl("http://127.0.0.1:" + server.getAddress().getPort());
        properties.setTimeoutSeconds(5);
    }

    @AfterEach
    void stopStub() {

        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("успешный ответ агента возвращается как текст отчёта")
    void returnsReportText() {

        responseBody.set("Номер\tКоличество\n0000007710\t2");

        String text = new OneCAgentService(properties)
                .fetchReport("1 znp");

        assertEquals("Номер\tКоличество\n0000007710\t2", text);
    }

    @Test
    @DisplayName("название отчёта уходит в адресе и кодируется")
    void sendsTitleInQuery() {

        new OneCAgentService(properties).fetchReport("приход за месяц");

        assertTrue(receivedUri.get().contains("title="),
                "в адресе нет параметра title: " + receivedUri.get());

        /*
         * Кириллица обязана быть percent-encoded: сырые байты в URI
         * недопустимы, и агент получил бы мусор вместо названия.
         */
        assertTrue(receivedUri.get().matches(".*title=%[0-9A-F]{2}.*"),
                "название не закодировано: " + receivedUri.get());
    }

    @Test
    @DisplayName("запрос идёт методом POST с токеном агента")
    void sendsPostWithToken() {

        properties.setToken("K7m2Qp9x");

        new OneCAgentService(properties).fetchReport("1 znp");

        assertEquals("POST", receivedMethod.get());
        assertEquals("K7m2Qp9x", receivedToken.get());
    }

    @Test
    @DisplayName("без токена заголовок не отправляется")
    void omitsTokenWhenEmpty() {

        properties.setToken("");

        new OneCAgentService(properties).fetchReport("1 znp");

        assertEquals(null, receivedToken.get());
    }

    @Test
    @DisplayName("неверный токен объясняется парой настроек")
    void explainsRejectedToken() {

        responseCode.set(401);
        responseBody.set("Неверный токен агента 1С");

        IllegalStateException exception = assertThrows(
                IllegalStateException.class,
                () -> new OneCAgentService(properties).fetchReport("1 znp")
        );

        assertTrue(exception.getMessage().contains(
                        "application.onec-agent.token"),
                "нет подсказки про настройку токена: "
                        + exception.getMessage());
    }

    @Test
    @DisplayName("отказ агента передаётся человеку его текстом")
    void passesAgentReasonThrough() {

        responseCode.set(502);
        responseBody.set("Окно 1С не найдено. Откройте отчёт в 1С.");

        IllegalStateException exception = assertThrows(
                IllegalStateException.class,
                () -> new OneCAgentService(properties).fetchReport("1 znp")
        );

        assertEquals("Окно 1С не найдено. Откройте отчёт в 1С.",
                exception.getMessage());
    }

    @Test
    @DisplayName("пустой ответ агента не выдаётся за пустой отчёт")
    void rejectsEmptyBody() {

        responseBody.set("   ");

        IllegalStateException exception = assertThrows(
                IllegalStateException.class,
                () -> new OneCAgentService(properties).fetchReport("1 znp")
        );

        assertTrue(exception.getMessage().contains("пустой"),
                "нет объяснения про пустой отчёт: "
                        + exception.getMessage());
    }

    @Test
    @DisplayName("недоступный агент объясняется запуском на машине с 1С")
    void explainsUnreachableAgent() {

        /*
         * Порт закрыт: заглушку останавливаем до вызова. Адрес при этом
         * остаётся корректным — проверяется именно недоступность.
         */
        server.stop(0);
        server = null;

        IllegalStateException exception = assertThrows(
                IllegalStateException.class,
                () -> new OneCAgentService(properties).fetchReport("1 znp")
        );

        assertTrue(exception.getMessage().contains("run-agent.bat"),
                "нет подсказки запустить агент: "
                        + exception.getMessage());
    }

    @Test
    @DisplayName("выключенный агент не ходит в сеть")
    void rejectsWhenDisabled() {

        properties.setEnabled(false);

        IllegalStateException exception = assertThrows(
                IllegalStateException.class,
                () -> new OneCAgentService(properties).fetchReport("1 znp")
        );

        assertTrue(exception.getMessage().contains("не настроен"),
                "нет объяснения про настройку агента: "
                        + exception.getMessage());

        assertEquals(null, receivedMethod.get(),
                "запрос ушёл при выключенном агенте");
    }

    @Test
    @DisplayName("путь в меню и кнопка уходят агенту в запросе")
    void sendsMenuPathAndFormAction() {

        new OneCAgentService(properties)
                .fetchReport("1 znp", "Отчеты|1 znp", "Сформировать");

        String uri = receivedUri.get();

        assertTrue(uri.contains("menu="), "нет пути в меню: " + uri);
        assertTrue(uri.contains("action="), "нет кнопки: " + uri);
        assertTrue(uri.contains("%7C"), "разделитель пути не закодирован: " + uri);
        assertTrue(uri.contains("%D0%9E"),
                "кириллица должна идти процентами: " + uri);
    }

    @Test
    @DisplayName("без пути в меню агент не получает пустых параметров")
    void omitsEmptyMenuAndAction() {

        new OneCAgentService(properties).fetchReport("1 znp", "  ", null);

        String uri = receivedUri.get();

        assertTrue(!uri.contains("menu="), "пустой путь всё же ушёл: " + uri);
        assertTrue(!uri.contains("action="), "пустая кнопка всё же ушла: " + uri);
        assertTrue(!uri.contains("setup="), "пустая настройка всё же ушла: " + uri);
    }

    @Test
    @DisplayName("выбор настройки отчёта уходит агенту")
    void sendsSetupChoice() {

        new OneCAgentService(properties).fetchReport(
                "Заказы на производство",
                "Отчеты|Универсальные|Универсальный отчет",
                "Сформировать",
                "Выбрать|ZNP",
                null,
                null
        );

        String uri = receivedUri.get();

        assertTrue(uri.contains("setup="), "нет выбора настройки: " + uri);
        assertTrue(uri.contains("%7C"), "пара не закодирована: " + uri);
        assertTrue(uri.contains("%D0%97"),
                "значение настройки потерялось: " + uri);
    }

    @Test
    @DisplayName("период отчёта уходит агенту готовыми датами")
    void sendsPeriodDates() {

        new OneCAgentService(properties).fetchReport(
                "Заказы на производство",
                "Отчеты|Универсальные|Универсальный отчет",
                "Сформировать",
                "Выбрать|ZNP",
                "01.12.2026",
                "10.12.2026"
        );

        String uri = receivedUri.get();

        assertTrue(uri.contains("periodFrom=01.12.2026"),
                "начало периода потерялось: " + uri);
        assertTrue(uri.contains("periodTo=10.12.2026"),
                "конец периода потерялся: " + uri);
    }

    @Test
    @DisplayName("без правила периода даты агенту не отправляются")
    void skipsEmptyPeriod() {

        new OneCAgentService(properties).fetchReport(
                "Заказы на производство",
                null,
                null,
                null,
                null,
                null
        );

        String uri = receivedUri.get();

        assertTrue(!uri.contains("periodFrom="),
                "пустой период всё же ушёл: " + uri);
        assertTrue(!uri.contains("periodTo="),
                "пустой период всё же ушёл: " + uri);
    }

    @Test
    @DisplayName("проверка каталога открывает отчёт отдельным адресом")
    void opensReportWithoutCopying() {

        responseBody.set("Заказы на производство");

        String opened = new OneCAgentService(properties).openReport(
                "Заказы на производство",
                "Отчеты|Универсальные|Универсальный отчет",
                "Сформировать",
                "Восстановить настройку|ZNP",
                "01.12.2026",
                "10.12.2026"
        );

        String uri = receivedUri.get();

        assertTrue(uri.startsWith("/open"),
                "проверка ушла не на /open: " + uri);
        assertTrue(uri.contains("menu="), "нет пути в меню: " + uri);
        assertTrue(uri.contains("setup="), "нет выбора настройки: " + uri);
        assertTrue(uri.contains("periodFrom=01.12.2026"),
                "нет периода: " + uri);
        assertEquals("Заказы на производство", opened);
    }

    @Test
    @DisplayName("дерево элементов окна 1С запрашивается отдельным адресом")
    void fetchesElementTree() {

        responseBody.set("0|Window|1 znp|\n1|MenuItem|Отчеты|");

        String tree = new OneCAgentService(properties).fetchTree("1 znp");

        assertTrue(receivedUri.get().startsWith("/ui"),
                "дерево запрошено не с /ui: " + receivedUri.get());
        assertTrue(tree.contains("MenuItem"),
                "дерево потерялось: " + tree);
    }
}
