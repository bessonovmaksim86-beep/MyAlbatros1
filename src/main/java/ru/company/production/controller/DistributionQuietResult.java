package ru.company.production.controller;

import org.springframework.http.ResponseEntity;
import ru.company.production.dto.AssignableExecutor;
import ru.company.production.dto.ExecutorDayLoad;
import ru.company.production.dto.ExecutorLoadMark;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Ответ раздела распределения на закрепление работы без перезагрузки.
 *
 * Очередь раскладывается сверху вниз, и переход после каждого
 * «Назначить» отбрасывал бы мастера к началу списка. Закрепление уходит
 * запросом, и ответ обязан сказать три вещи: состоялось ли решение, кем
 * подписана работа и какой стала загрузка сотрудников на даты плана —
 * иначе мастер клал бы следующую работу по устаревшим часам.
 *
 * Цифры группируются по датам: на экране блоки сотрудников стоят под
 * работами разных дней, и обновление обязана получить именно та дата,
 * которой коснулось назначение.
 *
 * Код ответа остаётся 200 и при отказе: причину формулирует сервис, и
 * браузер обязан прочесть её, а не показать пустую сетевую ошибку.
 */
final class DistributionQuietResult {

    private DistributionQuietResult() {
    }

    /**
     * Запрос без перезагрузки страницы: его присылает очередь, когда
     * закрепляет работу, не уводя мастера от нераспределённых строк.
     * Обычная отправка формы (без JavaScript) идёт прежним путём.
     */
    static boolean isQuiet(String requestedWith) {
        return "XMLHttpRequest".equalsIgnoreCase(requestedWith);
    }

    static ResponseEntity<Map<String, Object>> of(
            String error,
            String successMessage,
            String executorLabel,
            List<ExecutorDayLoad> dayLoads
    ) {
        Map<String, Object> body = new LinkedHashMap<>();

        body.put("ok", error == null);
        body.put("message", error == null ? successMessage : error);
        body.put("executorLabel", executorLabel);
        body.put("dayLoads", dayLoads(error, dayLoads));

        return ResponseEntity.ok(body);
    }

    /*
     * Цифры отдаются только состоявшимся назначением: отказ ничего не
     * менял в плане, и показывать «обновлённую» загрузку под ним незачем.
     */
    private static List<Map<String, Object>> dayLoads(
            String error,
            List<ExecutorDayLoad> dayLoads
    ) {
        if (error != null || dayLoads == null) {
            return List.of();
        }

        List<Map<String, Object>> dates = new ArrayList<>();

        for (ExecutorDayLoad dayLoad : dayLoads) {
            Map<String, Object> entry = new LinkedHashMap<>();
            LocalDate plannedDate = dayLoad.plannedDate();

            entry.put(
                    "plannedDate",
                    plannedDate == null ? null : plannedDate.toString()
            );
            entry.put("loads", marks(dayLoad.executors()));

            dates.add(entry);
        }

        return dates;
    }

    private static List<ExecutorLoadMark> marks(
            List<AssignableExecutor> executors
    ) {
        if (executors == null) {
            return List.of();
        }

        List<ExecutorLoadMark> marks = new ArrayList<>();

        for (AssignableExecutor executor : executors) {
            marks.add(ExecutorLoadMark.of(executor));
        }

        return marks;
    }
}
