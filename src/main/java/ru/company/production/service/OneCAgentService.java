package ru.company.production.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import ru.company.production.config.OneCAgentProperties;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * Вызов агента 1С на рабочем месте диспетчера.
 *
 * Агент открывает окно отчёта, копирует табличный документ и отдаёт
 * текст обычным HTTP-ответом. Здесь только транспорт: что делать с
 * текстом, решает сервис импорта, поэтому разбор не дублируется.
 *
 * Ошибки агента — это не ошибки программы: 1С могла быть закрыта,
 * отчёт не открыт, окно свёрнуто. Поэтому причины передаются
 * человеку текстом, а не превращаются в 500.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OneCAgentService {

    private final OneCAgentProperties properties;

    /**
     * Просит агента скопировать отчёт и возвращает его текст.
     *
     * @param title часть заголовка окна 1С; пусто — агент берёт окно
     *              по умолчанию или единственное открытое
     * @throws IllegalStateException если агент не настроен, недоступен
     *                               или вернул отказ
     */
    public String fetchReport(String title) {

        if (!properties.isReady()) {
            throw new IllegalStateException(
                    "Агент 1С не настроен: задайте application.onec-agent.url "
                            + "и включите application.onec-agent.enabled."
            );
        }

        String address = properties.baseUrl() + "/copy?title="
                + URLEncoder.encode(title == null ? "" : title,
                        StandardCharsets.UTF_8);

        HttpRequest.Builder request = HttpRequest.newBuilder()
                .uri(URI.create(address))
                .timeout(Duration.ofSeconds(properties.getTimeoutSeconds()))
                .POST(HttpRequest.BodyPublishers.noBody());

        if (properties.getToken() != null
                && !properties.getToken().isBlank()) {
            request.header("X-Onec-Token", properties.getToken().trim());
        }

        HttpResponse<String> response;

        try {
            response = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(
                            Math.min(10, properties.getTimeoutSeconds())))
                    .build()
                    .send(request.build(),
                            HttpResponse.BodyHandlers.ofString(
                                    StandardCharsets.UTF_8));
        } catch (IOException exception) {
            log.warn("Агент 1С недоступен по адресу {}: {}",
                    properties.baseUrl(), exception.toString());

            throw new IllegalStateException(
                    "Не удалось связаться с агентом 1С по адресу "
                            + properties.baseUrl() + ". Проверьте, что "
                            + "run-agent.bat запущен на компьютере с 1С "
                            + "и что адрес в application.onec-agent.url "
                            + "указывает на этот компьютер."
            );
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();

            throw new IllegalStateException(
                    "Ожидание ответа агента 1С прервано. Повторите загрузку."
            );
        }

        if (response.statusCode() == 200) {
            String body = response.body();

            if (body == null || body.isBlank()) {
                throw new IllegalStateException(
                        "Агент 1С вернул пустой отчёт: окно 1С открыто, "
                                + "но данные не скопировались. Откройте "
                                + "таблицу отчёта и повторите."
                );
            }

            return body;
        }

        if (response.statusCode() == 401) {
            throw new IllegalStateException(
                    "Агент 1С отклонил токен: значение "
                            + "application.onec-agent.token не совпадает "
                            + "с token в agent.properties на компьютере с 1С."
            );
        }

        String reason = response.body();

        throw new IllegalStateException(
                reason == null || reason.isBlank()
                        ? "Агент 1С ответил кодом " + response.statusCode()
                        : reason.trim()
        );
    }
}
