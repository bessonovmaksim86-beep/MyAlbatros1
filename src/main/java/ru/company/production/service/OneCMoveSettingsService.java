package ru.company.production.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.company.production.entity.OneCSetting;
import ru.company.production.repository.OneCSettingRepository;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Настройки реквизитов документа «Перемещение товаров» в 1С.
 *
 * Значения лежат в таблице {@code onec_settings} и меняются из
 * админки: склады, счета учёта и подразделение подбирают при первом
 * пробном проведении, и правка не должна требовать пересборки
 * приложения. Заводские значения задаёт миграция V115.
 *
 * Ключи собраны константами, потому что их читает и форма админки,
 * и построение документа: рассыпавшиеся по строкам литералы давали
 * бы «настройка есть, а документ не видит».
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class OneCMoveSettingsService {

    /* --- Ключи настроек --- */
    public static final String ORGANIZATION = "move.organization";
    public static final String WAREHOUSE_FROM = "move.warehouse.from";
    public static final String WAREHOUSE_GOOD = "move.warehouse.good";
    public static final String WAREHOUSE_ISOLATOR = "move.warehouse.isolator";
    public static final String DIVISION = "move.division";
    public static final String ACCOUNT_FROM = "move.account.from";
    public static final String ACCOUNT_TO = "move.account.to";
    public static final String QUALITY = "move.quality";
    public static final String POST_DOCUMENT = "move.post_document";
    public static final String REFLECT_ACCOUNTING = "move.reflect.accounting";
    public static final String REFLECT_TAX = "move.reflect.tax";

    /** Порядок ключей на экране админки: по логике документа. */
    public static final List<String> KEYS = List.of(
            ORGANIZATION,
            WAREHOUSE_FROM,
            WAREHOUSE_GOOD,
            WAREHOUSE_ISOLATOR,
            DIVISION,
            ACCOUNT_FROM,
            ACCOUNT_TO,
            QUALITY,
            POST_DOCUMENT,
            REFLECT_ACCOUNTING,
            REFLECT_TAX
    );

    /**
     * Подписи ключей для экрана настроек.
     *
     * Держатся рядом с ключами: подпись и ключ расходятся молча, а
     * следствие видно только в документе 1С, где вместо склада
     * отправителя оказалась дата.
     */
    public static final Map<String, String> LABELS = Map.ofEntries(
            Map.entry(ORGANIZATION, "Организация"),
            Map.entry(WAREHOUSE_FROM, "Склад отправитель (откуда)"),
            Map.entry(WAREHOUSE_GOOD, "Склад получатель для годного"),
            Map.entry(WAREHOUSE_ISOLATOR, "Склад получатель для брака"),
            Map.entry(DIVISION, "Подразделение (вкладка «Дополнительно»)"),
            Map.entry(ACCOUNT_FROM, "Счёт учёта отправителя"),
            Map.entry(ACCOUNT_TO, "Счёт учёта получателя"),
            Map.entry(QUALITY, "Качество позиции"),
            Map.entry(POST_DOCUMENT, "Проводить документ перемещения"),
            Map.entry(REFLECT_ACCOUNTING, "Отразить в упр. и бух. учёте"),
            Map.entry(REFLECT_TAX, "Отразить в нал. учёте")
    );

    /**
     * Ключи-признаки: на экране они чекбоксы, а не поля ввода.
     *
     * Чекбокс неотправленного поля приходит вообще без параметра, и
     * отсутствие означает «снято». Без этого списка признак нельзя
     * отличить от текстовой настройки.
     */
    public static final List<String> FLAGS = List.of(
            POST_DOCUMENT,
            REFLECT_ACCOUNTING,
            REFLECT_TAX
    );

    private final OneCSettingRepository settingRepository;

    /** Все настройки в фиксированном порядке ключей. */
    @Transactional(readOnly = true)
    public Map<String, String> loadAll() {
        Map<String, String> stored = new LinkedHashMap<>();

        for (OneCSetting setting : settingRepository.findAllOrdered()) {
            stored.put(setting.getKey(), setting.getValue());
        }

        Map<String, String> ordered = new LinkedHashMap<>();

        /* Порядок задаёт KEYS, а не база: ключи, которых не было,
           всё равно попадут в результат с пустым значением, и
           форма покажет свой индикатор «не заполнено». */
        for (String key : KEYS) {
            ordered.put(key, stored.getOrDefault(key, ""));
        }

        /* Незнакомые ключи (внесли позже) не теряются: они едут
           в конце, чтобы правка формы их не затирала. */
        stored.forEach(ordered::putIfAbsent);

        return ordered;
    }

    /** Значение ключа целиком: пустая строка, если не задано. */
    @Transactional(readOnly = true)
    public String value(String key) {
        return settingRepository.findByKey(key)
                .map(OneCSetting::getValue)
                .map(value -> value == null ? "" : value.trim())
                .orElse("");
    }

    /** Признак «да/нет»; пустое или непонятное значение — {@code false}. */
    @Transactional(readOnly = true)
    public boolean flag(String key) {
        return "true".equalsIgnoreCase(value(key));
    }

    /**
     * Сохранить значения формы пачкой.
     *
     * Ключи, которых нет в таблице, заводятся: набор пополняется при
     * обновлении, и форма админки не должна зависеть от того, что
     * миграция завела все ключи заранее.
     */
    @Transactional
    public void saveAll(Map<String, String> values) {
        for (Map.Entry<String, String> entry : values.entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue() == null ? "" : entry.getValue().trim();

            if (key == null || key.isBlank()) {
                continue;
            }

            if (settingRepository.updateValue(key, value) == 0) {
                OneCSetting setting = new OneCSetting();
                setting.setKey(key);
                setting.setValue(value);
                settingRepository.save(setting);
            }
        }
    }
}
