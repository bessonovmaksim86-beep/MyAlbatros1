package ru.company.production.dto;

import java.util.List;

/**
 * Итог проверки одного введённого номера изделия.
 *
 * Панель «Ввести номера» в «Моих операциях» принимает номера изделий и
 * возвращает их обратно с вердиктом: напротив номера, который можно
 * провести, стоит название операции и кнопка проведения, напротив
 * остальных — перечень причин отказа. Отдельный DTO нужен потому, что
 * строка результата не сводится к «да/нет»: причины перечисляются
 * списком, и человек обязан видеть, чего именно не хватает, иначе
 * красная строка читается как сбой проверки.
 *
 * Номер возвращается тем же, каким его ввёл человек: панель перерисовывает
 * список по результату, и подмена номера подписью изделия заставила бы
 * искать в перечне чужую строку.
 *
 * @param number              номер, как его ввёл человек
 * @param ok                  можно ли проводить работу по этому номеру
 * @param errors              причины отказа — пусто у проводимого номера
 * @param operationTitle      название операции — только у проводимого номера
 * @param plannedDateLabel    дата плана операции — подпись рядом с названием
 * @param rowId               строка графика, которую закрывает кнопка
 *                            «Провести»; null у номера без доступной работы
 * @param needsControlParams  у операции есть контролируемые параметры:
 *                            изделие проводится только по одному через
 *                            форму отметки, а не сразу из панели
 */
public record NumberCheckResult(
        String number,
        boolean ok,
        List<String> errors,
        String operationTitle,
        String plannedDateLabel,
        Long rowId,
        boolean needsControlParams
) {

    /**
     * Номер не прошёл проверку.
     *
     * Причин может быть несколько: один номер часто принадлежит
     * нескольким работам одного исполнителя, и отказ по каждой
     * объясняет, почему её нельзя закрыть.
     */
    public static NumberCheckResult rejected(String number, List<String> errors) {
        return new NumberCheckResult(
                number,
                false,
                errors == null ? List.of() : List.copyOf(errors),
                null,
                null,
                null,
                false
        );
    }

    /** Номер прошёл проверку: напротив него стоят операция и кнопка. */
    public static NumberCheckResult ready(
            String number,
            String operationTitle,
            String plannedDateLabel,
            Long rowId,
            boolean needsControlParams
    ) {
        return new NumberCheckResult(
                number,
                true,
                List.of(),
                operationTitle,
                plannedDateLabel,
                rowId,
                needsControlParams
        );
    }

    /**
     * Первая причина отказа — подпись строки таблицы.
     *
     * Полный перечень рисуется списком, а короткая подпись нужна там,
     * где строка результата подписывается одним предложением.
     */
    public String firstError() {
        return errors == null || errors.isEmpty() ? "" : errors.get(0);
    }
}