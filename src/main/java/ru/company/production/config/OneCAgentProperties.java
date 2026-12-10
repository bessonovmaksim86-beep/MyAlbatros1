package ru.company.production.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Настройки агента 1С на рабочем месте диспетчера.
 *
 * Сервер приложения и 1С стоят на разных машинах: 1С на компьютере
 * диспетчера, приложение — на сервере. Открыть отчёт и нажать Ctrl+C
 * сервер не может, браузер тоже не даёт странице управлять чужими
 * окнами. Поэтому на машине с 1С запускают агент (каталог
 * {@code onec-agent}), а сервер обращается к нему по сети.
 *
 * По умолчанию вызов выключен: без агента страница предлагает прежний
 * путь — вставить скопированные строки вручную.
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "application.onec-agent")
public class OneCAgentProperties {

    /** Разрешает кнопку «Загрузить из 1С» через агент. */
    private boolean enabled = false;

    /**
     * Адрес агента, например {@code http://10.0.0.55:7790}.
     *
     * Нужен сетевой адрес, а не 127.0.0.1: запрос идёт с сервера, и
     * loopback указывал бы на сам сервер, где 1С нет.
     */
    private String url = "";

    /** Токен агента; пусто — агент не проверяет заголовок X-Onec-Token. */
    private String token = "";

    /** Сколько секунд ждать ответа агента. */
    private int timeoutSeconds = 45;

    /** true — агент настроен и кнопка имеет смысл. */
    public boolean isReady() {
        return enabled && url != null && !url.isBlank();
    }

    /** Адрес агента без завершающей косой черты. */
    public String baseUrl() {
        if (url == null || url.isBlank()) {
            return "";
        }

        String trimmed = url.trim();

        return trimmed.endsWith("/")
                ? trimmed.substring(0, trimmed.length() - 1)
                : trimmed;
    }
}
