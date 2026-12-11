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
        return fetchReport(title, null, null, null, null, null);
    }

    /**
     * Просит агента открыть отчёт по меню 1С, нажать кнопку
     * формирования и вернуть текст.
     *
     * Путь в меню, подпись кнопки и выбор настройки живут в каталоге
     * отчётов, а не в коде: в разных базах 1С отчёты лежат в разных
     * группах, а универсальный отчёт открывается пустым, пока не
     * выбрана сохранённая настройка.
     *
     * @param title  часть заголовка окна 1С
     * @param menu   пункты меню через {@code |}; пусто — открывать не
     *               нужно, копируется уже открытый отчёт
     * @param action подпись кнопки формирования; пусто — «Сформировать»
     * @param setup  кнопка выбора настройки и значение через {@code |};
     *               пусто — шага нет
     * @throws IllegalStateException если агент не настроен, недоступен
     *                               или вернул отказ
     */
    public String fetchReport(String title, String menu, String action) {
        return fetchReport(title, menu, action, null, null, null);
    }

    /**
     * Полный вызов: заголовок, путь меню, кнопка формирования, выбор
     * настройки и период отчёта.
     *
     * @param title      часть заголовка окна 1С
     * @param menu       пункты меню через {@code |}
     * @param action     подпись кнопки формирования
     * @param setup      кнопка выбора настройки и значение через {@code |}
     * @param periodFrom начало периода в формате 1С {@code ДД.ММ.ГГГГ}
     * @param periodTo   конец периода в формате 1С
     */
    public String fetchReport(
            String title,
            String menu,
            String action,
            String setup,
            String periodFrom,
            String periodTo
    ) {

        requireReady();

        return request(reportAddress("/copy", title, menu, action, setup,
                periodFrom, periodTo), "отчёт");
    }

    /**
     * Проверка строки каталога на машине с 1С.
     *
     * Агент проходит тот же путь, что и при загрузке: меню, период,
     * восстановление настройки, кнопка формирования. Данные при этом не
     * копируются — отчёт остаётся открытым в 1С, а обратно приходит
     * заголовок его окна.
     *
     * Проверить каталог иначе нельзя: 1С стоит на другой машине, и
     * ошибка в пути меню или названии настройки иначе всплыла бы только
     * при загрузке, когда диспетчер уже ждёт список позиций.
     *
     * @param title      часть заголовка окна 1С
     * @param menu       пункты меню через {@code |}
     * @param action     подпись кнопки формирования
     * @param setup      кнопка выбора настройки и значение через {@code |}
     * @param periodFrom начало периода в формате 1С {@code ДД.ММ.ГГГГ}
     * @param periodTo   конец периода в формате 1С
     * @return заголовок окна отчёта, который открылся в 1С
     * @throws IllegalStateException если агент не настроен, недоступен
     *                               или вернул отказ
     */
    public String openReport(
            String title,
            String menu,
            String action,
            String setup,
            String periodFrom,
            String periodTo
    ) {

        requireReady();

        return request(reportAddress("/open", title, menu, action, setup,
                periodFrom, periodTo), "открытие отчёта");
    }

    /**
     * Адрес запроса к агенту с параметрами отчёта.
     *
     * @param path {@code /copy} или {@code /open}
     */
    private String reportAddress(
            String path,
            String title,
            String menu,
            String action,
            String setup,
            String periodFrom,
            String periodTo
    ) {

        StringBuilder address = new StringBuilder(properties.baseUrl())
                .append(path)
                .append("?title=")
                .append(URLEncoder.encode(title == null ? "" : title,
                        StandardCharsets.UTF_8));

        appendParameter(address, "menu", menu);
        appendParameter(address, "action", action);
        appendParameter(address, "setup", setup);
        appendParameter(address, "periodFrom", periodFrom);
        appendParameter(address, "periodTo", periodTo);

        return address.toString();
    }

    /** Добавляет параметр запроса, только если он задан. */
    private static void appendParameter(
            StringBuilder address,
            String name,
            String value
    ) {

        if (value == null || value.isBlank()) {
            return;
        }

        address.append('&')
                .append(name)
                .append('=')
                .append(URLEncoder.encode(value.trim(),
                        StandardCharsets.UTF_8));
    }

    /**
     * Дерево элементов окна 1С для настройки пути в меню.
     *
     * Администратор снимает дерево на машине с 1С и переносит названия
     * пунктов в каталог отчётов. Без этого путь пришлось бы угадывать.
     *
     * @param title часть заголовка окна 1С; пусто — первое окно
     * @throws IllegalStateException если агент не настроен или недоступен
     */
    public String fetchTree(String title) {

        requireReady();

        String address = properties.baseUrl() + "/ui?title="
                + URLEncoder.encode(title == null ? "" : title,
                        StandardCharsets.UTF_8);

        return request(address, "дерево элементов");
    }

    /**
     * Агент обязан быть настроен до сборки адреса: пустой url дал бы
     * относительный адрес и ошибку разбора URI вместо понятной
     * причины.
     */
    private void requireReady() {

        if (!properties.isReady()) {
            throw new IllegalStateException(
                    "Агент 1С не настроен: задайте application.onec-agent.url "
                            + "и включите application.onec-agent.enabled."
            );
        }
    }

    /**
     * Общий вызов агента: проверка настроек, токен, разбор отказа.
     *
     * @param address полный адрес запроса вместе с параметрами
     * @param what    что просили — для текста ошибки
     */
    private String request(String address, String what) {

        requireReady();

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
                        "Агент 1С вернул пустой " + what + ": окно 1С "
                                + "открыто, но данные не скопировались. "
                                + "Откройте таблицу отчёта и повторите."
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
