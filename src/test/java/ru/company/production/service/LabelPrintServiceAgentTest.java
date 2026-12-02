package ru.company.production.service;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import ru.company.production.config.LabelPrintProperties;
import ru.company.production.dto.LabelPrintResult;
import ru.company.production.entity.CellReceivingBatch;
import ru.company.production.entity.ProductClassifier;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Проверка серверного вызова агента печати.
 *
 * Агент эмулируется локальным HTTP-сервером: тест проверяет именно
 * контракт между сервером приложения и агентом — тело запроса с
 * номерами, заголовок X-Print-Token, разбор успешного ответа и
 * сообщений об ошибках. BarTender и реальный агент не нужны.
 */
class LabelPrintServiceAgentTest {

    private HttpServer server;
    private int port;

    private final AtomicReference<String> lastBody = new AtomicReference<>();
    private final AtomicReference<String> lastToken = new AtomicReference<>();

    private volatile int responseStatus = 200;
    private volatile String responseBody = "{\"ok\":true,\"printed\":2}";

    @BeforeEach
    void startAgent() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);

        server.createContext("/print", exchange -> {
            lastToken.set(exchange.getRequestHeaders().getFirst("X-Print-Token"));
            lastBody.set(new String(
                    exchange.getRequestBody().readAllBytes(),
                    StandardCharsets.UTF_8
            ));

            byte[] bytes = responseBody.getBytes(StandardCharsets.UTF_8);

            exchange.getResponseHeaders().add(
                    "Content-Type", "application/json; charset=UTF-8"
            );
            exchange.sendResponseHeaders(responseStatus, bytes.length);

            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });

        server.start();
        port = server.getAddress().getPort();
    }

    @AfterEach
    void stopAgent() {
        server.stop(0);
    }

    private LabelPrintService service(String url, String token) {
        LabelPrintProperties properties = new LabelPrintProperties();

        properties.setAgentUrl(url);
        properties.setAgentToken(token);

        return new LabelPrintService(properties);
    }

    private CellReceivingBatch batch() {
        ProductClassifier classifier = new ProductClassifier();

        classifier.setCode(5001);
        classifier.setName("Подсборка ЯПР56");

        CellReceivingBatch batch = new CellReceivingBatch();

        batch.setId(7L);
        batch.setCellClassifier(classifier);
        batch.setFirstSerial(1);
        batch.setLastSerial(2);
        batch.setQuantity(2);
        batch.setIncomingOrderNumber("2026-0101");

        return batch;
    }

    @Test
    @DisplayName("Сервер вызывает агент по HTTP и передаёт токен и номера")
    void printBatchCallsAgent() {
        LabelPrintService service = service("http://127.0.0.1:" + port, "secret");

        LabelPrintResult result = service.printBatch(batch());

        assertTrue(result.printed(), result.message());
        assertEquals("secret", lastToken.get());

        String body = lastBody.get();

        assertTrue(body.contains("number=500100001"), body);
        assertTrue(body.contains("number=500100002"), body);
        assertTrue(body.contains("classifier=5001"), body);
        assertTrue(body.contains("name=Подсборка ЯПР56"), body);
        assertTrue(body.contains("order=2026-0101"), body);
        assertTrue(body.contains("batchId=7"), body);
    }

    @Test
    @DisplayName("Без токена заголовок X-Print-Token не отправляется")
    void noTokenNoHeader() {
        LabelPrintService service = service("http://127.0.0.1:" + port, "");

        LabelPrintResult result = service.printBatch(batch());

        assertTrue(result.printed(), result.message());
        assertEquals(null, lastToken.get());
    }

    @Test
    @DisplayName("Ошибка агента передаётся оператору как есть")
    void agentFailureMessageIsShown() {
        responseBody = "{\"ok\":false,\"message\":\"Не задан путь к шаблону\"}";

        LabelPrintService service = service("http://127.0.0.1:" + port, "");

        LabelPrintResult result = service.printBatch(batch());

        assertFalse(result.printed());
        assertEquals("Не задан путь к шаблону", result.message());
    }

    @Test
    @DisplayName("403 объясняет несовпадение токена")
    void wrongTokenExplained() {
        responseStatus = 403;
        responseBody = "{\"ok\":false,\"message\":\"forbidden\"}";

        LabelPrintService service = service("http://127.0.0.1:" + port, "bad");

        LabelPrintResult result = service.printBatch(batch());

        assertFalse(result.printed());
        assertTrue(result.message().contains("неверный токен"), result.message());
    }

    @Test
    @DisplayName("Недоступный агент на 127.0.0.1 — подсказка указать IP рабочего места")
    void unreachableAgentHints() throws Exception {
        int freePort;

        try (ServerSocket socket = new ServerSocket(0)) {
            freePort = socket.getLocalPort();
        }

        LabelPrintService service = service("http://127.0.0.1:" + freePort, "");

        LabelPrintResult result = service.printBatch(batch());

        assertFalse(result.printed());
        assertTrue(result.message().contains("не отвечает"), result.message());
        assertTrue(result.message().contains("IP"), result.message());
    }

    @Test
    @DisplayName("Адрес без схемы объясняется в ошибке конфигурации")
    void urlWithoutSchemeExplained() {
        LabelPrintService service = service("10.0.0.55:7788", "");

        LabelPrintResult result = service.printBatch(batch());

        assertFalse(result.printed());
        assertTrue(result.message().contains("без схемы"), result.message());
    }
}
