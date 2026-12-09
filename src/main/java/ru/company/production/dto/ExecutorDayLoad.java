package ru.company.production.dto;

import java.time.LocalDate;
import java.util.List;

/**
 * Загрузка подразделения на одну дату плана.
 *
 * Дата принадлежит строке графика, а не запросу: мастер закрепляет работу,
 * и пересчитанные часы относятся ровно к тому дню, на который эта работа
 * запланирована. Ответ держит дату вместе с цифрами, чтобы на экране не
 * случилось пары «свежие часы под старой датой».
 *
 * @param plannedDate дата плана
 * @param executors   загрузка сотрудников подразделения на этот день
 */
public record ExecutorDayLoad(
        LocalDate plannedDate,
        List<AssignableExecutor> executors
) {
}
