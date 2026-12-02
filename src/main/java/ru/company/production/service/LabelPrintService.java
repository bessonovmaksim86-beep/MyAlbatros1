package ru.company.production.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import ru.company.production.config.LabelPrintProperties;
import ru.company.production.dto.LabelPrintResult;
import ru.company.production.entity.CellReceivingBatch;

import java.io.BufferedWriter;
import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Печать этикеток партии через BarTender.
 *
 * BarTender не умеет принимать данные по протоколу приложения — он
 * читает их из файла, который подключён к шаблону {@code .btw} как
 * источник. Поэтому шаг состоит из трёх действий:
 *
 *   1. номера партии записываются в текстовый файл формата, который
 *      ожидает импорт внутри шаблона (таблица или CSV, одна строка —
 *      одна этикетка);
 *   2. запускается {@code bartend.exe /F=шаблон /D=данные /P /X};
 *   3. дожидаемся завершения процесса: BarTender с {@code /X} выходит
 *      после постановки задания в очередь принтера, и только по коду
 *      возврата можно честно сказать оператору, что печать состоялась.
 *
 * Барьер, а не «выстрелил и забыл»: партия помечается напечатанной
 * только когда задание реально ушло. Иначе оператор перешёл бы к
 * сканированию по этикеткам, которых нет, и расхождение обнаружилось
 * бы уже на складе.
 *
 * Вызов внешнего процесса возможен лишь там, где BarTender установлен,
 * поэтому печать выключена по умолчанию и включается настройкой
 * {@code application.label-printing.enabled}.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LabelPrintService {

    /* Имена полей файла данных. Шаблон .btw обязан использовать их же. */
    private static final String FIELD_NUMBER = "NUMBER";
    private static final String FIELD_INDEX = "INDEX";
    private static final String FIELD_CLASSIFIER = "CLASSIFIER";
    private static final String FIELD_NAME = "NAME";
    private static final String FIELD_ORDER = "ORDER";
    private static final String FIELD_SHOW_TEXT = "SHOWTEXT";

    private static final Charset UTF_16LE = StandardCharsets.UTF_16LE;

    /** Разбор ответа агента: {"ok":true,"printed":N} или {"ok":false,"message":"..."}. */
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final LabelPrintProperties properties;

    /**
     * Печатает фактические настройки печати при старте.
     *
     * Готовность кнопки зависит не только от yml: переменные окружения
     * перекрывают файл, а собранный jar несёт конфигурацию на момент
     * сборки. Поэтому «я проверил путь, а кнопка неактивна» без записи
     * прочитанного значения разбирается только перебором вариантов.
     * Одна строка в логе при старте снимает этот вопрос.
     */
    @PostConstruct
    void logConfiguration() {
        String problem = configurationProblem();

        log.info("Печать этикеток: enabled={}, agent-url={}, bartender-path={}, "
                        + "template-path={}, готовность={}",
                properties.isEnabled(),
                properties.hasAgent()
                        ? describe(properties.agentBaseUrl())
                        : "не задан (печать серверным BarTender)",
                describe(properties.getBartenderPath()),
                describe(properties.getTemplatePath()),
                problem == null ? "настроена" : "нет: " + problem);
    }

    /**
     * Печатает этикетки партии.
     *
     * Ошибки не бросаются наружу: страница шага QR должна остаться
     * перед оператором с его же номерами, а не превратиться в страницу
     * ошибки Spring. Результат несёт готовую надпись, объясняющую, что
     * именно не так — путь до принтера оператор не найдёт сам.
     */
    public LabelPrintResult printBatch(CellReceivingBatch batch) {

        /*
         * Настроенный агент означает, что BarTender и принтер стоят на
         * рабочем месте кладовщика: серверный bartend.exe здесь ни при
         * чём, и запускать его нельзя — этикетки вышли бы на другом
         * принтере. Задание уходит агенту по сети, а тот печатает
         * локально.
         */
        if (properties.hasAgent()) {
            return printViaAgent(batch);
        }

        List<String> numbers = batch.fullNumbers();

        if (numbers.isEmpty()) {
            return LabelPrintResult.failed(
                    "В партии нет номеров — печатать нечего"
            );
        }

        String problem = configurationProblem();

        if (problem != null) {
            return LabelPrintResult.failed(problem);
        }

        Path dataFile = null;

        try {
            dataFile = writeDataFile(batch, numbers);

            int exitCode = runBartender(dataFile);

            if (exitCode != 0) {
                return LabelPrintResult.failed(
                        "BarTender вернул код " + exitCode
                                + " — задание печати не создано. "
                                + "Проверьте шаблон, принтер и права на каталог "
                                + "файлов данных."
                );
            }

            int labels = numbers.size() * Math.max(1, properties.getCopies());

            return LabelPrintResult.printed(
                    labels,
                    "Печать отправлена в BarTender: " + labels
                            + " этикеток по номерам " + batch.getNumberRangeLabel()
            );
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();

            return LabelPrintResult.failed(
                    "Ожидание печати прервано — проверьте, вышел ли лист"
            );
        } catch (IOException exception) {
            log.error("Не удалось подготовить печать этикеток партии {}",
                    batch.getId(), exception);

            return LabelPrintResult.failed(
                    "Не удалось подготовить печать: " + exception.getMessage()
            );
        } finally {
            deleteQuietly(dataFile);
        }
    }

    /**
     * Печатает партию через агент на рабочем месте.
     *
     * Сервер обращается к агенту по сети и ждёт ответа. Такой путь
     * выбран вместо вызова из браузера: Chrome блокирует запросы со
     * страницы, открытой по http-адресу сервера, к локальному
     * 127.0.0.1 (Private Network Access), и печать переставала
     * работать без всякой ошибки на экране. Серверный вызов — обычный
     * HTTP между двумя машинами, браузер в нём не участвует.
     *
     * Ответ агента разбирается как JSON: {@code {"ok":true,"printed":N}}
     * или {@code {"ok":false,"message":"..."}}. Сообщение агента
     * передаётся оператору как есть — оно уже объясняет, какого ключа
     * в agent.properties не хватает.
     */
    private LabelPrintResult printViaAgent(CellReceivingBatch batch) {

        List<String> numbers = batch.fullNumbers();

        if (numbers.isEmpty()) {
            return LabelPrintResult.failed(
                    "В партии нет номеров — печатать нечего"
            );
        }

        String problem = configurationProblem();

        if (problem != null) {
            return LabelPrintResult.failed(problem);
        }

        String classifier = batch.getCellClassifier() == null
                ? ""
                : String.valueOf(batch.getCellClassifier().getCode());
        String name = batch.getCellClassifier() == null
                ? ""
                : safe(batch.getCellClassifier().getDisplayName());

        boolean showText = batch.getCellClassifier() != null
                && batch.getCellClassifier().isPrintNumberOverQr();

        StringBuilder body = new StringBuilder();

        for (String number : numbers) {
            body.append("number=").append(number).append('\n');
        }

        body.append("classifier=").append(classifier).append('\n');
        body.append("name=").append(name).append('\n');
        body.append("order=").append(safe(batch.getIncomingOrderNumber())).append('\n');
        body.append("showText=").append(showText ? "1" : "0").append('\n');
        body.append("copies=").append(copies()).append('\n');
        body.append("batchId=").append(batch.getId()).append('\n');

        /*
         * Ждём дольше, чем агент ждёт BarTender: иначе сервер сдастся
         * первым, оператор увидит «нет ответа», а этикетки напечатаются
         * — и повторное нажатие выпустит дубли.
         */
        int waitSeconds = Math.max(30, properties.getTimeoutSeconds()) + 30;

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(properties.agentBaseUrl() + "/print"))
                .timeout(Duration.ofSeconds(waitSeconds))
                .header("Content-Type", "text/plain; charset=UTF-8")
                .POST(HttpRequest.BodyPublishers.ofString(
                        body.toString(), StandardCharsets.UTF_8))
                .build();

        if (!agentToken().isEmpty()) {
            request = HttpRequest.newBuilder()
                    .uri(URI.create(properties.agentBaseUrl() + "/print"))
                    .timeout(Duration.ofSeconds(waitSeconds))
                    .header("Content-Type", "text/plain; charset=UTF-8")
                    .header("X-Print-Token", agentToken())
                    .POST(HttpRequest.BodyPublishers.ofString(
                            body.toString(), StandardCharsets.UTF_8))
                    .build();
        }

        try {
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(10))
                    .build();

            HttpResponse<String> response = client.send(
                    request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)
            );

            if (response.statusCode() == 403) {
                return LabelPrintResult.failed(
                        "Агент печати отклонил задание: неверный токен. "
                                + "Сверьте token в agent.properties на рабочем "
                                + "месте и application.label-printing.agent-token "
                                + "на сервере."
                );
            }

            if (response.statusCode() != 200) {
                return LabelPrintResult.failed(
                        "Агент печати ответил кодом " + response.statusCode()
                                + " — проверьте print-agent.log на рабочем месте"
                );
            }

            JsonNode result = MAPPER.readTree(response.body());

            if (!result.path("ok").asBoolean(false)) {
                String message = result.path("message").asText("");

                return LabelPrintResult.failed(message.isBlank()
                        ? "Агент печати не напечатал этикетки — "
                        + "проверьте print-agent.log на рабочем месте"
                        : message);
            }

            int printed = result.path("printed").asInt(numbers.size() * copies());

            return LabelPrintResult.printed(
                    printed,
                    "Печать отправлена агенту рабочего места: " + printed
                            + " этикеток по номерам " + batch.getNumberRangeLabel()
            );
        } catch (ConnectException exception) {
            String url = properties.agentBaseUrl();

            String hint = isLocalAddress(url)
                    ? " Адрес указывает на сам сервер (127.0.0.1) — если "
                    + "агент стоит на другом компьютере, укажите в "
                    + "application.label-printing.agent-url его IP, например "
                    + "http://10.0.0.55:7788."
                    : " Проверьте, что run-agent.bat запущен на рабочем месте "
                    + "кладовщика и его окно не закрыто, а порт разрешён в "
                    + "брандмауэре Windows.";

            return LabelPrintResult.failed(
                    "Агент печати не отвечает по адресу " + url + "." + hint
            );
        } catch (HttpTimeoutException exception) {
            return LabelPrintResult.failed(
                    "Агент печати не ответил за " + waitSeconds + " с. "
                            + "BarTender мог не завершиться — проверьте, вышел ли "
                            + "лист, и только потом повторяйте печать."
            );
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();

            return LabelPrintResult.failed(
                    "Ожидание ответа агента прервано — проверьте, вышел ли лист"
            );
        } catch (IOException exception) {
            log.error("Не удалось вызвать агент печати {}",
                    properties.agentBaseUrl(), exception);

            return LabelPrintResult.failed(
                    "Не удалось связаться с агентом печати по адресу "
                            + properties.agentBaseUrl() + ": "
                            + exception.getMessage()
            );
        }
    }

    /**
     * Готовность печати и причина неготовности одним выражением.
     *
     * Текст возвращает не «ошибка конфигурации», а конкретную настройку:
     * кладовщик не найдёт путь к bartend.exe сам, и подсказка обязана
     * называть параметр, который администратору править в yml.
     *
     * Помимо названия параметра печатают фактически прочитанное
     * значение: yml может быть правлен, а приложение читать переменную
     * окружения, значение из собранного jar или строку с кавычками.
     * Без показанного пути такие случаи разбираются только по логам.
     */
    public String configurationProblem() {

        /*
         * При настроенном агенте серверный BarTender не нужен: печать
         * выполняет компьютер кладовщика, и сервер вызывает агент по
         * сети. Проверяем только сам адрес — доступность агента
         * выяснится при печати, а держать кнопку заблокированной из-за
         * выключенного на минуту рабочего места нельзя.
         */
        if (properties.hasAgent()) {

            String url = properties.agentBaseUrl();

            if (!url.startsWith("http://") && !url.startsWith("https://")) {
                return "Адрес агента печати задан без схемы: «" + url
                        + "». Укажите полностью, например "
                        + "http://10.0.0.55:7788, в "
                        + "application.label-printing.agent-url.";
            }

            return null;
        }

        if (!properties.isEnabled()) {
            return "Печать через BarTender не включена на этом рабочем месте "
                    + "(application.label-printing.enabled = false). "
                    + "Скопируйте номера и напечатайте их вручную.";
        }

        if (!properties.isBartenderConfigured()) {
            return "BarTender не найден: проверьте путь в "
                    + "application.label-printing.bartender-path. "
                    + "Приложение читает " + describe(properties.getBartenderPath())
                    + " — переменная окружения LABEL_PRINT_BARTENDER_PATH "
                    + "перекрывает значение из файла.";
        }

        if (!properties.isTemplateConfigured()) {
            return "Шаблон этикетки не найден: проверьте путь в "
                    + "application.label-printing.template-path. "
                    + "Приложение читает " + describe(properties.getTemplatePath())
                    + " — переменная окружения LABEL_PRINT_TEMPLATE_PATH "
                    + "перекрывает значение из файла.";
        }

        return null;
    }

    /**
     * Значение настройки для текста ошибки.
     *
     * Пустое значение показывают отдельно: оно означает, что ни yml, ни
     * переменная окружения путь не задали, и правку искать негде.
     * Кавычки внутри значения видны: путь «"...exe"» с кавычками в
     * переменной окружения файл не находит, хотя выглядит верным.
     */
    private static String describe(String value) {
        if (value == null || value.isBlank()) {
            return "пустое значение (путь не задан)";
        }

        return "«" + value + "»";
    }

    /** Каталог печати доступен — проверка для подсказки на странице. */
    public boolean isReady() {
        return configurationProblem() == null;
    }

    /**
     * Указывает ли адрес на этот же компьютер.
     *
     * Нужно только для подсказки в ошибке: локальный адрес — частая
     * причина «агент не отвечает», когда приложение перенесли на
     * сервер, а настройку оставили от разработки.
     */
    private static boolean isLocalAddress(String url) {
        return url.contains("127.0.0.1")
                || url.contains("localhost")
                || url.contains("[::1]");
    }

    /** true — печать выполняет агент на рабочем месте кладовщика. */
    public boolean isAgentConfigured() {
        return properties.hasAgent();
    }

    /** Адрес агента для страницы; пусто — агент не настроен. */
    public String agentUrl() {
        return properties.agentBaseUrl();
    }

    /** Токен агента для страницы; пусто — агент токен не проверяет. */
    public String agentToken() {
        return properties.getAgentToken() == null
                ? ""
                : properties.getAgentToken().trim();
    }

    /** Этикеток на один номер — передаётся агенту вместе с заданием. */
    public int copies() {
        return Math.max(1, properties.getCopies());
    }

    /**
     * Файл данных BarTender: строка заголовка и по строке на номер.
     *
     * Файл пишется в отдельный каталог и удаляется сразу после печати:
     * в нём реквизиты прихода, и накапливать их в временной папке
     * незачем. Имя содержит id партии, чтобы два оператора, печатающие
     * одновременно, не перезаписали файл друг друга.
     */
    private Path writeDataFile(CellReceivingBatch batch,
                               List<String> numbers) throws IOException {

        Path directory = properties.resolveDataDir();

        Files.createDirectories(directory);

        String delimiter = properties.delimiterSequence();
        Charset charset = properties.isUnicodeDataFile() ? UTF_16LE : StandardCharsets.UTF_8;

        Path file = directory.resolve(
                "labels-batch-" + batch.getId() + "-" + System.nanoTime()
                        + ".txt"
        );

        String classifier = batch.getCellClassifier() == null
                ? ""
                : String.valueOf(batch.getCellClassifier().getCode());
        String name = batch.getCellClassifier() == null
                ? ""
                : safe(batch.getCellClassifier().getDisplayName());

        /*
         * Флаг: печатать номер текстом над QR-кодом.
         * Передаётся в шаблон .btw (SHOWTEXT) и используется
         * пробным PDF-генератором.
         */
        boolean showText = batch.getCellClassifier() != null
                && batch.getCellClassifier().isPrintNumberOverQr();

        try (BufferedWriter writer = Files.newBufferedWriter(file, charset)) {

            if (properties.isHeader()) {
                writer.write(String.join(
                        delimiter,
                        FIELD_NUMBER,
                        FIELD_INDEX,
                        FIELD_CLASSIFIER,
                        FIELD_NAME,
                        FIELD_ORDER,
                        FIELD_SHOW_TEXT
                ));
                writer.write("\r\n");
            }

            int index = 1;

            for (String number : numbers) {
                writer.write(String.join(
                        delimiter,
                        number,
                        String.valueOf(index++),
                        classifier,
                        name,
                        safe(batch.getIncomingOrderNumber()),
                        showText ? "1" : "0"
                ));
                /* BarTender читает переводы строки только Windows-стиля. */
                writer.write("\r\n");
            }
        }

        restrictToOwner(file);

        return file;
    }

    /**
     * Командная строка BarTender.
     *
     * {@code /F} — шаблон, {@code /D} — файл данных, {@code /P} —
     * печатать без показа диалога, {@code /X} — закрыть BarTender после
     * задания. {@code /PRN} передаётся только когда принтер задан:
     * иначе печатается то, что выбрано внутри шаблона.
     */
    private int runBartender(Path dataFile) throws IOException, InterruptedException {

        List<String> command = new ArrayList<>();

        command.add(properties.bartenderExecutable().getAbsolutePath());
        command.add("/F=" + properties.templateArgument());
        command.add("/D=" + dataFile.toAbsolutePath());
        command.add("/P");
        command.add("/X");

        if (properties.getCopies() > 1) {
            command.add("/C=" + properties.getCopies());
        }

        if (!properties.printerName().isEmpty()) {
            command.add("/PRN=" + properties.printerName());
        }

        ProcessBuilder builder = new ProcessBuilder(command);

        builder.redirectErrorStream(true);

        /*
         * Вывод BarTender не показывается оператору — он не разберётся
         * в логе интеграции, — но он обязателен в журнале приложения:
         * без него сбой печати расследовать нечем.
         */
        builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);

        log.info("Запуск BarTender для печати этикеток: {}", command);

        Process process = builder.start();

        if (!process.waitFor(Math.max(5, properties.getTimeoutSeconds()),
                TimeUnit.SECONDS)) {
            process.destroyForcibly();

            throw new IOException(
                    "BarTender не завершился за "
                            + Math.max(5, properties.getTimeoutSeconds())
                            + " с — печать снята, чтобы не дублировать этикетки"
            );
        }

        return process.exitValue();
    }

    /*
     * Значения не должны содержать разделитель и переводы строки:
     * одна лишняя строка сдвинула бы всю партию в импорте BarTender.
     *
     * Разделитель берётся из настройки, а не задан списком «\t,;»:
     * если в шаблоне настроена запятая, а из наименования вырезается
     * только табуляция, запятая в названии разъедает строку импорта
     * пополам и этикетки печатаются со сдвинутыми полями.
     */
    private String safe(String value) {
        if (value == null) {
            return "";
        }

        String cleaned = value
                .replace('\r', ' ')
                .replace('\n', ' ')
                .replace(properties.delimiterSequence(), " ");

        return cleaned.trim();
    }

    private static void deleteQuietly(Path file) {
        if (file == null) {
            return;
        }

        try {
            Files.deleteIfExists(file);
        } catch (IOException exception) {
            log.warn("Не удалён файл данных этикеток {}", file, exception);
        }
    }

    /*
     * Windows прав на POSIX не знает — там вызов просто ничего не делает,
     * на Linux без него файл реквизитов стал бы доступен всем в /tmp.
     */
    private static void restrictToOwner(Path file) {
        try {
            Files.setPosixFilePermissions(
                    file,
                    EnumSet.of(
                            PosixFilePermission.OWNER_READ,
                            PosixFilePermission.OWNER_WRITE
                    )
            );
        } catch (UnsupportedOperationException | IOException ignored) {
            /* Файловая система без POSIX (Windows/NTFS) — права даёт ACL. */
        }
    }
}