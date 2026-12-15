import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Агент 1С для рабочего места диспетчера.
 *
 * Зачем он нужен. Сервер приложения работает на другой машине, и 1С на
 * нём не установлена — открыть отчёт и нажать Ctrl+C сервер не может.
 * Браузер тоже не даёт странице управлять чужими окнами. Поэтому на
 * компьютере, где стоит 1С, запускают этот агент: сервер обращается к
 * нему по сети, агент поднимает окно отчёта на передний план, копирует
 * табличный документ в буфер и возвращает текст.
 *
 * Что делает /copy:
 *
 *   1. находит окно 1С (процесс 1cv8*) по части заголовка;
 *   2. поднимает его и ставит фокус в таблицу (щелчок по центру окна);
 *   3. отправляет Ctrl+A и Ctrl+C;
 *   4. читает буфер обмена и отдаёт текст серверу.
 *
 * Буфер очищается перед копированием. Иначе при промахе Ctrl+C агент
 * вернул бы старое содержимое буфера, и сервер разобрал бы чужие
 * данные как отчёт.
 *
 * Два режима доступа (ключ bind):
 *
 *   loopback — только этот компьютер (127.0.0.1);
 *   all      — все сетевые интерфейсы, вызов идёт с сервера. Требует
 *              token: без него любой в сети читал бы отчёты 1С.
 *
 * Сборка и запуск — см. README.md рядом с этим файлом.
 */
public final class OneCAgent {

    /** Порт по умолчанию; меняется строкой port= в agent.properties. */
    private static final int DEFAULT_PORT = 7790;

    /** Сколько секунд ждать PowerShell со скриптом копирования. */
    private static final int DEFAULT_TIMEOUT_SECONDS = 40;

    /** Пауза после Ctrl+C, чтобы 1С успела положить данные в буфер. */
    private static final int DEFAULT_WAIT_MS = 1200;

    private static final DateTimeFormatter LOG_TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private static final String CONFIG_NAME = "agent.properties";

    private static final String SCRIPT_NAME = "onec-copy.ps1";

    private static final Set<String> KNOWN_KEYS = new LinkedHashSet<>(List.of(
            "port",
            "bind",
            "token",
            "powershell.path",
            "script.path",
            "title",
            "wait.ms",
            "timeout.seconds"
    ));

    /** Настройки, прочитанные из agent.properties. */
    private record Config(
            int port,
            boolean bindAll,
            String token,
            String powershellPath,
            String scriptPath,
            String defaultTitle,
            int waitMs,
            int timeoutSeconds
    ) {
    }

    private static Path logFile;

    private static String configFile = "";

    private static boolean configFound;

    public static void main(String[] args) throws Exception {

        Path baseDir = baseDirectory();

        logFile = baseDir.resolve("onec-agent.log");

        Config config = readConfig(baseDir);

        /*
         * Сетевой доступ без токена запрещён: агент читает отчёты 1С,
         * а это данные заказа. Проверка идёт до открытия порта, чтобы
         * агент не успел поработать в небезопасном режиме.
         */
        if (config.bindAll() && config.token().isBlank()) {
            log("Отказ запуска: bind=all открывает агент всей локальной "
                    + "сети, поэтому нужен token. Впишите в " + configFile
                    + " строку token= и длинный пароль, например "
                    + "token=K7m2Qp9x, затем запустите run-agent.bat заново. "
                    + "Тот же токен укажите на сервере: "
                    + "application.onec-agent.token.");
            return;
        }

        HttpServer server;

        try {
            server = HttpServer.create(
                    config.bindAll()
                            ? new InetSocketAddress(config.port())
                            : new InetSocketAddress(
                                    InetAddress.getLoopbackAddress(),
                                    config.port()
                            ),
                    0
            );
        } catch (java.net.BindException exception) {
            log("Порт " + config.port() + " уже занят: агент 1С "
                    + "уже запущен в другом окне. Закройте прежнее окно "
                    + "run-agent.bat и запустите это заново. Если окна нет — "
                    + "найдите процесс java в Диспетчере задач и завершите его.");
            return;
        }

        server.createContext("/health", exchange -> {
            try {
                handleHealth(exchange, config);
            } catch (RuntimeException exception) {
                log("Ошибка /health: " + exception);
                respond(exchange, 500, "application/json; charset=UTF-8",
                        "{\"ok\":false,\"message\":\""
                                + escape(exception.toString()) + "\"}");
            }
        });

        server.createContext("/copy", exchange -> {
            try {
                handleCopy(exchange, config);
            } catch (RuntimeException exception) {
                log("Ошибка /copy: " + exception);
                respond(exchange, 500, "application/json; charset=UTF-8",
                        "{\"ok\":false,\"message\":\""
                                + escape(exception.toString()) + "\"}");
            }
        });

        server.createContext("/open", exchange -> {
            try {
                handleOpen(exchange, config);
            } catch (RuntimeException exception) {
                log("Ошибка /open: " + exception);
                respond(exchange, 500, "application/json; charset=UTF-8",
                        "{\"ok\":false,\"message\":\""
                                + escape(exception.toString()) + "\"}");
            }
        });

        server.createContext("/ui", exchange -> {
            try {
                handleUi(exchange, config);
            } catch (RuntimeException exception) {
                log("Ошибка /ui: " + exception);
                respond(exchange, 500, "application/json; charset=UTF-8",
                        "{\"ok\":false,\"message\":\""
                                + escape(exception.toString()) + "\"}");
            }
        });

        server.setExecutor(Executors.newFixedThreadPool(4));
        server.start();

        log("Агент 1С запущен на порту " + config.port()
                + (config.bindAll()
                ? " — доступ из локальной сети (проверка по токену)"
                : " — доступ только с этого компьютера (127.0.0.1)"));
        log("Настройки: " + (configFound ? configFile
                : "файл не найден — " + configFile));
        log("PowerShell: " + describe(config.powershellPath()));
        log("Скрипт: " + config.scriptPath()
                + (Files.isRegularFile(Paths.get(config.scriptPath()))
                ? "" : " (файл не найден!)"));
        log("Заголовок окна по умолчанию: "
                + describe(config.defaultTitle()));

        String windows = listWindows(config);

        log("Окна 1С сейчас: " + windows);
    }

    /* ================================================================
     * Обработчики
     * ================================================================ */

    /**
     * Состояние агента: версия, настройки и открытые окна 1С.
     *
     * Окна важны для настройки: если заголовок в каталоге отчётов не
     * совпадает с заголовком окна 1С, копирование не найдёт отчёт, и
     * эта страница показывает, какие заголовки есть на самом деле.
     */
    private static void handleHealth(HttpExchange exchange, Config config)
            throws IOException {

        if (!authorized(exchange, config)) {
            respond(exchange, 401, "application/json; charset=UTF-8",
                    "{\"ok\":false,\"message\":\"bad token\"}");
            return;
        }

        String windows = listWindows(config);

        StringBuilder body = new StringBuilder();

        body.append("{\"ok\":true")
                .append(",\"port\":").append(config.port())
                .append(",\"title\":\"").append(escape(config.defaultTitle()))
                .append("\",\"script\":\"")
                .append(escape(config.scriptPath())).append("\"")
                .append(",\"scriptFound\":")
                .append(Files.isRegularFile(
                        Paths.get(config.scriptPath())))
                .append(",\"windows\":\"").append(escape(windows))
                .append("\"}");

        respond(exchange, 200, "application/json; charset=UTF-8",
                body.toString());
    }

    /**
     * Копирование отчёта: сервер присылает название отчёта, а при
     * необходимости ещё и путь в меню 1С и подпись кнопки
     * формирования; агент возвращает текст табличного документа.
     *
     * Параметры приходят в query, а не в теле: кириллица в URL
     * кодируется процентами, и это единственный способ передать её без
     * зависимости от кодировки тела запроса.
     */
    private static void handleCopy(HttpExchange exchange, Config config)
            throws IOException {
        handleReport(exchange, config, "copy");
    }

    /**
     * Проверка каталога: агент проходит шаги отчёта и оставляет его
     * открытым в 1С. Данные не копируются — ответом приходит заголовок
     * окна отчёта.
     *
     * <p>Кнопка «Проверить» в админке нужна потому, что путь в меню,
     * название настройки и правило периода нельзя проверить на сервере:
     * 1С стоит на другой машине. Ошибка в них обнаруживалась бы только
     * при загрузке данных, когда диспетчер уже ждёт список позиций.
     */
    private static void handleOpen(HttpExchange exchange, Config config)
            throws IOException {
        handleReport(exchange, config, "open");
    }

    /**
     * Общий разбор запроса отчёта: проверка токена и метода, чтение
     * параметров, запуск скрипта в нужном режиме.
     *
     * @param mode {@code copy} или {@code open}
     */
    private static void handleReport(
            HttpExchange exchange,
            Config config,
            String mode
    ) throws IOException {

        if (!authorized(exchange, config)) {
            respond(exchange, 401, "text/plain; charset=UTF-8",
                    "Неверный токен агента 1С");
            return;
        }

        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            respond(exchange, 405, "text/plain; charset=UTF-8",
                    "Метод не поддерживается: нужен POST");
            return;
        }

        String title = queryParameter(exchange, "title");

        if (title == null || title.isBlank()) {
            title = config.defaultTitle();
        }

        String menu = queryParameter(exchange, "menu");
        String action = queryParameter(exchange, "action");
        String setup = queryParameter(exchange, "setup");
        String periodFrom = queryParameter(exchange, "periodFrom");
        String periodTo = queryParameter(exchange, "periodTo");

        Result result = runReport(
                config, mode, title, menu, action, setup,
                periodFrom, periodTo);

        if (result.error() != null) {
            respond(exchange, 502, "text/plain; charset=UTF-8",
                    result.error());
            return;
        }

        respond(exchange, 200, "text/plain; charset=UTF-8", result.text());
    }

    /**
     * Диагностика: дерево элементов окна 1С.
     *
     * Нужна, чтобы настроить путь в меню. Названия пунктов меню в
     * разных базах 1С отличаются, и угадывать их бессмысленно — этот
     * режим печатает то, что видит UI Automation, а администратор
     * переносит названия в каталог отчётов.
     */
    private static void handleUi(HttpExchange exchange, Config config)
            throws IOException {

        if (!authorized(exchange, config)) {
            respond(exchange, 401, "text/plain; charset=UTF-8",
                    "Неверный токен агента 1С");
            return;
        }

        String title = queryParameter(exchange, "title");

        if (title == null || title.isBlank()) {
            title = config.defaultTitle();
        }

        List<String> command = new ArrayList<>();

        command.add(config.powershellPath());
        command.add("-NoProfile");
        command.add("-NonInteractive");
        command.add("-ExecutionPolicy");
        command.add("Bypass");
        command.add("-File");
        command.add(config.scriptPath());
        command.add("-Mode");
        command.add("dump");

        if (title != null && !title.isBlank()) {
            command.add("-TitleContains");
            command.add(title);
        }

        Result result = runScript(command, config.timeoutSeconds(), true);

        if (result.error() != null) {
            respond(exchange, 502, "text/plain; charset=UTF-8",
                    result.error());
            return;
        }

        respond(exchange, 200, "text/plain; charset=UTF-8", result.text());
    }

    /* ================================================================
     * Копирование
     * ================================================================ */

    /** Текст отчёта или причина отказа — ровно одно из двух. */
    private record Result(String text, String error) {

        static Result ok(String text) {
            return new Result(text, null);
        }

        static Result fail(String error) {
            return new Result(null, error);
        }
    }

    /**
     * Запуск скрипта 1С и разбор его ответа.
     *
     * Скрипт печатает одну строку: {@code OK:<base64>} или
     * {@code ERR:<причина>}. Base64 выбран потому, что текст отчёта
     * содержит табуляции, переводы строк и кириллицу, а вывод
     * дочернего процесса в Windows легко портится кодировкой консоли.
     *
     * <p>Режим задаётся строкой, а не отдельным методом: обход меню,
     * ввод периода, выбор настройки и кнопка формирования одинаковы
     * для копирования и для проверки каталога, различается только
     * последний шаг — забрать буфер или оставить отчёт открытым.
     */
    private static Result runReport(
            Config config,
            String mode,
            String title,
            String menu,
            String action,
            String setup,
            String periodFrom,
            String periodTo
    ) {

        List<String> command = new ArrayList<>();

        command.add(config.powershellPath());
        command.add("-NoProfile");
        command.add("-NonInteractive");
        command.add("-ExecutionPolicy");
        command.add("Bypass");
        command.add("-File");
        command.add(config.scriptPath());
        command.add("-Mode");
        command.add(mode);
        command.add("-WaitMs");
        command.add(String.valueOf(config.waitMs()));

        if (title != null && !title.isBlank()) {
            command.add("-TitleContains");
            command.add(title);
        }

        /*
         * Путь в меню, кнопка формирования, выбор настройки и период
         * необязательны: без них агент копирует уже открытый отчёт,
         * как раньше. С ними он проходит шаги сам.
         */
        if (menu != null && !menu.isBlank()) {
            command.add("-Menu");
            command.add(menu);
        }

        if (action != null && !action.isBlank()) {
            command.add("-Action");
            command.add(action);
        }

        if (setup != null && !setup.isBlank()) {
            command.add("-Setup");
            command.add(setup);
        }

        /*
         * Даты приходят уже готовыми (ДД.ММ.ГГГГ): правило периода
         * считает сервер, потому что у него есть тесты, а у скрипта
         * нет. Скрипту остаётся вписать две строки в поля периода.
         */
        if (periodFrom != null && !periodFrom.isBlank()) {
            command.add("-PeriodFrom");
            command.add(periodFrom);
        }

        if (periodTo != null && !periodTo.isBlank()) {
            command.add("-PeriodTo");
            command.add(periodTo);
        }

        return runScript(command, config.timeoutSeconds(), true);
    }

    /** Копирование: обход шагов и чтение буфера обмена. */
    private static Result copyReport(
            Config config,
            String title,
            String menu,
            String action,
            String setup,
            String periodFrom,
            String periodTo
    ) {
        return runReport(config, "copy", title, menu, action, setup,
                periodFrom, periodTo);
    }

    /**
     * Проверка строки каталога: те же шаги, но без копирования.
     *
     * <p>Отчёт остаётся открытым в 1С, а ответом приходит заголовок
     * его окна. Администратор видит результат на экране машины с 1С,
     * а заголовок показывает, что попадёт в поле «название отчёта»:
     * ошибка в нём обнаружилась бы только при загрузке данных.
     */
    private static Result openReport(
            Config config,
            String title,
            String menu,
            String action,
            String setup,
            String periodFrom,
            String periodTo
    ) {
        return runReport(config, "open", title, menu, action, setup,
                periodFrom, periodTo);
    }

    /** Список окон 1С для /health и журнала. */
    private static String listWindows(Config config) {

        List<String> command = new ArrayList<>();

        command.add(config.powershellPath());
        command.add("-NoProfile");
        command.add("-NonInteractive");
        command.add("-ExecutionPolicy");
        command.add("Bypass");
        command.add("-File");
        command.add(config.scriptPath());
        command.add("-Mode");
        command.add("list");

        Result result = runScript(command, config.timeoutSeconds(), false);

        if (result.error() != null) {
            return "ошибка: " + result.error();
        }

        if (result.text() == null || result.text().isBlank()) {
            return "нет";
        }

        List<String> titles = new ArrayList<>();

        for (String line : result.text().split("\\R")) {
            if (line.startsWith("WIN:")) {
                int separator = line.indexOf('|');

                titles.add(separator > 0
                        ? line.substring(separator + 1)
                        : line.substring(4));
            }
        }

        return titles.isEmpty() ? "нет" : String.join(" | ", titles);
    }

    /**
     * Общий запуск PowerShell-скрипта.
     *
     * Вывод читается как UTF-8: скрипт сам выставляет
     * {@code [Console]::OutputEncoding = UTF8}, и заголовки окон с
     * кириллицей приходят в правильной кодировке.
     */
    private static Result runScript(
            List<String> command,
            int timeoutSeconds,
            boolean decodeBase64
    ) {

        Process process;

        try {
            ProcessBuilder builder = new ProcessBuilder(command);

            builder.redirectErrorStream(true);

            process = builder.start();
        } catch (IOException exception) {
            return Result.fail("Не удалось запустить PowerShell: "
                    + exception.getMessage()
                    + ". Проверьте powershell.path в " + CONFIG_NAME + ".");
        }

        String output;

        try (InputStream stream = process.getInputStream()) {
            output = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException exception) {
            process.destroyForcibly();
            return Result.fail("Не удалось прочитать ответ PowerShell: "
                    + exception.getMessage());
        }

        boolean finished;

        try {
            finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            return Result.fail("Ожидание PowerShell прервано");
        }

        if (!finished) {
            process.destroyForcibly();
            return Result.fail("1С не ответила за " + timeoutSeconds
                    + " с. Окно отчёта могло быть занято другим окном "
                    + "или зависло.");
        }

        String line = firstResultLine(output);

        if (line == null) {
            return Result.fail("Скрипт ничего не вернул. Вывод: "
                    + abbreviate(output));
        }

        if (line.startsWith("ERR:")) {
            return Result.fail(translate(line.substring(4).trim()));
        }

        /*
         * Список окон печатается несколькими строками WIN:, поэтому его
         * нельзя искать как одну строку результата.
         */
        List<String> windows = windowLines(output);

        if (!windows.isEmpty()) {
            return Result.ok(String.join("\n", windows));
        }

        boolean payload = line.startsWith("OK:") || line.startsWith("UI:");

        if (!payload) {
            return Result.fail("Неожиданный ответ скрипта: "
                    + abbreviate(line));
        }

        String value = line.substring(3).trim();

        /*
         * Дерево элементов (UI:) раскодывается всегда: оно нужно
         * диагностике как текст. Данные отчёта (OK:) раскодываются,
         * только если вызывающий ждёт именно текст.
         */
        if (!decodeBase64 && line.startsWith("OK:")) {
            return Result.ok(value);
        }

        try {
            byte[] decoded = Base64.getDecoder().decode(value);

            return Result.ok(new String(decoded, StandardCharsets.UTF_8));
        } catch (IllegalArgumentException exception) {
            return Result.fail("Скрипт вернул испорченные данные: "
                    + exception.getMessage());
        }
    }

    /**
     * Первая строка ответа, которая несёт результат или отказ.
     *
     * PowerShell при загрузке профиля или модулей может напечатать
     * предупреждения, поэтому ищется именно строка результата, а не
     * первая непустая. Отказ важнее данных: скрипт может напечатать
     * ERR: после служебного вывода.
     */
    private static String firstResultLine(String output) {

        String fallback = null;

        for (String raw : output.split("\\R")) {
            String line = raw.trim();

            if (line.startsWith("ERR:")) {
                return line;
            }

            if (fallback == null
                    && (line.startsWith("OK:") || line.startsWith("UI:"))) {
                fallback = line;
            }
        }

        if (fallback != null) {
            return fallback;
        }

        for (String raw : output.split("\\R")) {
            String line = raw.trim();

            if (line.startsWith("WIN:")) {
                return line;
            }
        }

        return null;
    }

    /** Все строки WIN: — список окон 1С. */
    private static List<String> windowLines(String output) {

        List<String> lines = new ArrayList<>();

        for (String raw : output.split("\\R")) {
            String line = raw.trim();

            if (line.startsWith("WIN:")) {
                lines.add(line);
            }
        }

        return lines;
    }

    /**
     * Перевод служебных сообщений скрипта на русский.
     *
     * Скрипт намеренно написан в ASCII: Windows PowerShell 5.1 читает
     * .ps1 без BOM как ANSI, и кириллица в нём превратилась бы в
     * мусор. Код ошибки стабилен, понятный текст собирается здесь.
     */
    private static String translate(String message) {

        String code = message;
        String detail = "";

        int separator = message.indexOf(':');

        if (separator > 0) {
            code = message.substring(0, separator).trim();
            detail = message.substring(separator + 1).trim();
        }

        switch (code) {

            case "no_window":
                return "Окно 1С не найдено. Запустите 1С и войдите в базу, "
                        + "затем повторите.";

            case "no_titled_window":
                return "Окно 1С найдено, но ни одно не подходит по "
                        + "названию. Открытые окна: "
                        + (detail.isEmpty() ? "без названий" : detail)
                        + ". Сверьте название отчёта в каталоге "
                        + "«Администрирование → Отчёты 1С» с заголовком "
                        + "окна или задайте путь в меню, чтобы агент "
                        + "открыл отчёт сам.";

            case "several_windows":
                return "Открыто несколько окон 1С, и агент не угадывает, "
                        + "какое из них отчёт: "
                        + (detail.isEmpty() ? "без названий" : detail)
                        + ". Укажите название отчёта в каталоге.";

            case "no_uia_root":
                return "Окно 1С не отвечает на запросы элементов "
                        + "интерфейса. Возможно, 1С занята (идёт отчёт или "
                        + "проводка) — дождитесь окончания и повторите.";

            case "focus_not_acquired":
                return "Windows не передала фокус окну 1С (процесс "
                        + (detail.isEmpty() ? "1С" : "PID " + detail)
                        + "): окно мигает на панели задач, но активным "
                        + "остаётся другое. Клавиши в таком случае уходят "
                        + "в чужое окно, поэтому агент их не отправляет. "
                        + "Сверните все окна, оставьте 1С одну и повторите; "
                        + "если не поможет — отключите на время экран "
                        + "блокировки или сторонние утилиты, перехватывающие "
                        + "фокус.";

            case "form_not_opened":
                return "Пункт меню «" + detail + "» найден и нажат, но окно "
                        + "отчёта не появилось: на форме нет кнопки "
                        + "формирования. Откройте отчёт в 1С вручную и "
                        + "проверьте, что путь меню ведёт к нужному "
                        + "отчёту; если отчёт уже открыт вкладкой, закройте "
                        + "лишние вкладки и повторите.";

            case "menu_keyboard_failed":
                return "Обойти меню 1С клавишами не удалось: путь «"
                        + detail + "» не открылся. Проверьте вручную, что "
                        + "в этой базе Alt показывает верхнее меню, и что "
                        + "путь меню записан по реальным подписям, "
                        + "разделённым вертикальной чертой.";

            case "menu_item_missing":
                return describeMissingMenuItem(detail);

            case "menu_item_stuck":
                return "Пункт меню «" + detail + "» найден, но не "
                        + "открывается: у элемента нет действия, а "
                        + "координаты для щелчка недоступны. Откройте "
                        + "пункт вручную и повторите.";

            case "form_button_missing":
                return "В окне отчёта нет кнопки «" + detail + "». "
                        + "Впишите в каталоге отчётов ту подпись, которая "
                        + "есть в 1С (например, «Сформировать»), либо "
                        + "очистите поле — агент нажмёт «Сформировать» по "
                        + "умолчанию.";

            case "setup_button_missing":
                return "В окне отчёта нет кнопки выбора настройки «"
                        + detail + "». Универсальный отчёт 1С открывается "
                        + "пустым: впишите в каталоге кнопку, которая "
                        + "открывает список настроек (обычно "
                        + "«Восстановить настройку…»).";

            case "setup_value_missing":
                return "В списке настроек нет строки «" + detail + "». "
                        + "Сверьте название настройки с тем, что видно в "
                        + "окне «Восстановление настройки», и поправьте "
                        + "поле «Выбор настройки отчёта» в каталоге.";

            case "period_fields_missing":
                return "В окне отчёта не найдены поля периода. Период "
                        + "задаётся в каталоге отчётов, но вписать его "
                        + "некуда: откройте отчёт вручную и проверьте, "
                        + "что поля «Период с:» и «по:» видны на форме, "
                        + "либо очистите поле периода в каталоге.";

            case "period_fill_failed":
                return "Не удалось вписать период «" + detail + "» в поле "
                        + "отчёта. Откройте форму вручную и проверьте, что "
                        + "поле периода доступно для ввода.";

            case "window_lost":
                return "Окно 1С закрылось во время работы агента. "
                        + "Откройте 1С и повторите.";

            case "clipboard_empty":
                return "После Ctrl+A и Ctrl+C буфер пуст: данные отчёта "
                        + "не скопировались. Сформируйте отчёт так, чтобы "
                        + "таблица была на переднем плане, и повторите."
                        + (detail.isEmpty() ? "" : " (" + detail + ")");

            case "dump_failed":
                return "Не удалось снять дерево элементов окна 1С: "
                        + detail;

            case "unexpected":
                return "Сбой агента при работе с окном 1С: "
                        + describeStep(detail);

            default:
                break;
        }

        // Старый формат скрипта: свободный текст без кода.
        if (message.startsWith("no 1C window found")) {
            return "Окно 1С не найдено. Откройте отчёт в 1С и оставьте "
                    + "окно открытым, затем повторите.";
        }

        if (message.startsWith("clipboard is empty")) {
            return "После Ctrl+A и Ctrl+C буфер пуст: фокус попал не в "
                    + "таблицу отчёта. Откройте отчёт так, чтобы таблица "
                    + "была на переднем плане, и повторите.";
        }

        return message;
    }

    /**
     * Пункт меню не найден.
     *
     * <p>Вместе с именем скрипт присылает подписи, которые видит на
     * экране: без них администратор угадывает, как пункт называется в
     * этой базе 1С, и правит каталог наугад. Список отделён от имени
     * разделителем {@code >>>}, потому что подписи могут содержать
     * двоеточия и черты.
     */
    private static String describeMissingMenuItem(String detail) {

        String name = detail == null ? "" : detail;
        String visible = "";

        int separator = name.indexOf(">>>");

        if (separator >= 0) {
            visible = name.substring(separator + 3).trim();
            name = name.substring(0, separator).trim();
        }

        StringBuilder message = new StringBuilder();

        message.append("В меню 1С не найден пункт «").append(name).append("». ");

        if (!visible.isBlank()) {
            message.append("На экране видны подписи: ").append(visible)
                    .append(". Впишите в путь меню ту, которая открывает ")
                    .append("отчёты, — регистр и «ё» значения не имеют.");
        }
        else {
            message.append("Видимых подписей меню нет: 1С не отдаёт меню ")
                    .append("через UI Automation. Тогда откройте отчёт ")
                    .append("вручную и очистите путь в меню в каталоге.");
        }

        return message.toString();
    }

    /**
     * Ошибка из обхода окна приходит с меткой шага: «period input:
     * …». Метка переводится, потому что она показывает, на каком
     * действии сорвался агент, а без этого каталог не поправить.
     *
     * <p>Пустое сообщение .NET дополняется объяснением: у
     * ElementNotAvailableException текст пуст, и одна лишь метка
     * шага не объясняет пользователю ничего.
     */
    private static String describeStep(String detail) {

        if (detail == null || detail.isBlank()) {
            return "неизвестная ошибка";
        }

        String step = detail;
        String text = "";

        int separator = detail.indexOf(':');

        if (separator > 0) {
            step = detail.substring(0, separator).trim();
            text = detail.substring(separator + 1).trim();
        }

        String named = translateStep(step);

        if (text.isBlank()) {
            return "окно 1С перестроилось во время действия («"
                    + named + "»). Повторите нажатие кнопки: обычно "
                    + "второе нажатие проходит, потому что форма уже "
                    + "достроена.";
        }

        return "на шаге «" + named + "»: " + text;
    }

    /** Метка шага из скрипта на русский. */
    private static String translateStep(String step) {

        switch (step) {
            case "window search":
                return "поиск окон";
            case "menu walk":
                return "проход по меню";
            case "setup choice":
                return "выбор настройки";
            case "period input":
                return "ввод периода";
            case "period recheck":
                return "проверка периода после настройки";
            case "form button":
                return "кнопка формирования";
            case "copy":
                return "копирование";
            default:
                return step;
        }
    }

    /* ================================================================
     * HTTP
     * ================================================================ */

    private static boolean authorized(HttpExchange exchange, Config config) {

        if (config.token().isBlank()) {
            return true;
        }

        String provided = exchange.getRequestHeaders()
                .getFirst("X-Onec-Token");

        return config.token().equals(provided);
    }

    private static String queryParameter(HttpExchange exchange, String name) {

        String query = exchange.getRequestURI().getRawQuery();

        if (query == null || query.isBlank()) {
            return null;
        }

        for (String pair : query.split("&")) {
            int separator = pair.indexOf('=');

            if (separator <= 0) {
                continue;
            }

            if (!name.equals(pair.substring(0, separator))) {
                continue;
            }

            return URLDecoder.decode(
                    pair.substring(separator + 1), StandardCharsets.UTF_8);
        }

        return null;
    }

    private static void respond(
            HttpExchange exchange,
            int status,
            String contentType,
            String body
    ) throws IOException {

        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);

        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, bytes.length);

        try (OutputStream output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }

    /* ================================================================
     * Настройки и журнал
     * ================================================================ */

    /**
     * Читает agent.properties: UTF-8, BOM срезается, строки с # и ;
     * считаются комментариями. Ключи приводятся к нижнему регистру,
     * чтобы Port и port были одним ключом.
     */
    private static Config readConfig(Path directory) throws IOException {

        Path file = locateConfig(directory);

        Map<String, String> values = new LinkedHashMap<>();

        if (file == null) {
            configFile = directory.resolve(CONFIG_NAME).toString();
            configFound = false;
        } else {
            configFile = file.toString();
            configFound = true;

            for (String raw : Files.readAllLines(
                    file, StandardCharsets.UTF_8)) {

                String line = stripBom(raw).trim();

                if (line.isEmpty()
                        || line.startsWith("#")
                        || line.startsWith(";")) {
                    continue;
                }

                int separator = line.indexOf('=');

                if (separator <= 0) {
                    continue;
                }

                String key = line.substring(0, separator).trim()
                        .toLowerCase(Locale.ROOT);

                values.put(key, line.substring(separator + 1).trim());
            }
        }

        String powershell = value(values, "powershell.path");

        if (powershell.isBlank()) {
            /*
             * powershell.exe может отсутствовать в PATH (служба, урезанное
             * окружение). Берём системный путь, он есть на любой Windows.
             * Разрядность здесь не важна: агент не создаёт COM-объекты 1С,
             * а управляет окном, поэтому 64-битный PowerShell подходит и
             * для 32-битной платформы 1С.
             */
            String systemRoot = System.getenv("SystemRoot");

            if (systemRoot != null && !systemRoot.isBlank()) {
                Path candidate = Paths.get(systemRoot, "System32",
                        "WindowsPowerShell", "v1.0", "powershell.exe");

                if (Files.isRegularFile(candidate)) {
                    powershell = candidate.toString();
                }
            }

            if (powershell.isBlank()) {
                powershell = "powershell.exe";
            }
        }

        String script = value(values, "script.path");

        if (script.isBlank()) {
            script = directory.resolve(SCRIPT_NAME).toString();
        }

        return new Config(
                intValue(values, "port", DEFAULT_PORT),
                "all".equalsIgnoreCase(value(values, "bind")),
                value(values, "token"),
                powershell,
                script,
                value(values, "title"),
                intValue(values, "wait.ms", DEFAULT_WAIT_MS),
                intValue(values, "timeout.seconds",
                        DEFAULT_TIMEOUT_SECONDS)
        );
    }

    private static Path locateConfig(Path directory) {

        Path direct = directory.resolve(CONFIG_NAME);

        if (Files.isRegularFile(direct)) {
            return direct;
        }

        return null;
    }

    private static String value(Map<String, String> values, String key) {

        String value = values.get(key);

        return value == null ? "" : value;
    }

    private static int intValue(
            Map<String, String> values,
            String key,
            int fallback
    ) {

        String value = values.get(key);

        if (value == null || value.isBlank()) {
            return fallback;
        }

        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException exception) {
            log("Ключ " + key + " = «" + value
                    + "» не число — взято значение " + fallback);
            return fallback;
        }
    }

    private static String stripBom(String line) {

        return line.startsWith("\uFEFF") ? line.substring(1) : line;
    }

    /**
     * Папка агента: рядом с jar или с классом.
     *
     * run-agent.bat делает cd в свою папку, поэтому рабочий каталог —
     * надёжный ориентир. Запасной вариант — папка самого jar.
     */
    private static Path baseDirectory() {

        try {
            Path location = Paths.get(
                    OneCAgent.class.getProtectionDomain()
                            .getCodeSource().getLocation().toURI());

            if (Files.isRegularFile(location)) {
                Path parent = location.getParent();

                if (parent != null) {
                    return parent;
                }
            }
        } catch (Exception ignored) {
            // Ниже берётся рабочий каталог.
        }

        return Paths.get("").toAbsolutePath();
    }

    private static String describe(String value) {

        return value == null || value.isBlank() ? "не задано" : value;
    }

    private static String abbreviate(String value) {

        if (value == null) {
            return "пусто";
        }

        String single = value.replaceAll("\\s+", " ").trim();

        return single.length() <= 300
                ? single
                : single.substring(0, 300) + "…";
    }

    private static String escape(String value) {

        if (value == null) {
            return "";
        }

        return value
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t");
    }

    private static void log(String message) {

        String line = LocalDateTime.now().format(LOG_TIME)
                + "  " + message;

        /*
         * Консоль пишется явным UTF-8: run-agent.bat делает chcp 65001,
         * поэтому окно и перенаправленный в файл вывод читаются
         * одинаково. Без этого Java берёт кодировку ANSI (cp866) и
         * русский текст в журнале превращается в мусор.
         */
        CONSOLE.println(line);
        CONSOLE.flush();

        if (logFile == null) {
            return;
        }

        try {
            Files.writeString(
                    logFile,
                    line + System.lineSeparator(),
                    StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND
            );
        } catch (IOException ignored) {
            // Журнал не должен ронять агента.
        }
    }

    /** Консоль агента в UTF-8 независимо от кодовой страницы Windows. */
    private static final java.io.PrintStream CONSOLE =
            new java.io.PrintStream(
                    new java.io.FileOutputStream(java.io.FileDescriptor.out),
                    true,
                    StandardCharsets.UTF_8
            );

    private OneCAgent() {
    }
}
