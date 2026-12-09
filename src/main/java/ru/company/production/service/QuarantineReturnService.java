package ru.company.production.service;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.company.production.dto.InputControlResult;
import ru.company.production.entity.AppUser;
import ru.company.production.entity.ProductSerial;
import ru.company.production.entity.QuarantineCellKind;
import ru.company.production.entity.QuarantineTransfer;
import ru.company.production.repository.ProductSerialRepository;
import ru.company.production.repository.QuarantineTransferRepository;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Возврат позиции в изолятор брака с экрана бюро входного контроля.
 *
 * Речь о «зависшем» участке маршрута: партию оприходовали, бюро
 * провело входной контроль и ячейку не забраковало, а склад её так и
 * не принял. На полке такая позиция не лежит (приёмки не было), в
 * реестре наличия не числится и в комплектование не попадает —
 * получается, что номер висит между разделами, и ни один из них за
 * него не отвечает. Бюро обязано видеть такие позиции и вернуть
 * их в изолятор брака, чтобы разбор не потерял номер.
 *
 * Перечень строят по реестру, а не по форме: ячейку могли тем
 * временем принять на склад, и вернуть её в изолятор задним числом
 * нельзя. Поэтому проведение сверяет отмеченное с актуальным списком
 * прошедших контроль, но не принятых складом, — так же, как это
 * делает перемещение из изолятора.
 *
 * Возврат — строка перемещения без группы брака: она попадает в
 * изолятор как «решение бюро по номеру», а не как группа карточки
 * проверки. Причина обязательна: без неё исчезновение позиции со
 * склада нечем объяснить.
 */
@Service
@RequiredArgsConstructor
public class QuarantineReturnService {

    /** Длина полного номера: 4 цифры кода + 5 цифр серии. */
    private static final int FULL_NUMBER_LENGTH = 9;

    /** Максимальная длина причины перемещения (колонка transfer.reason). */
    private static final int REASON_MAX_LENGTH = 500;

    /** Номеров в сообщении об ошибке: длинный список не читаем. */
    private static final int MESSAGE_NUMBER_LIMIT = 12;

    private final ProductSerialRepository serialRepository;
    private final QuarantineTransferRepository transferRepository;
    private final SerialMovementJournalService journal;

    /**
     * Позиции, прошедшие входной контроль, но не принятые складом.
     *
     * Отбор — подстрокой приходного ордера и поставщика плюс изделие:
     * список за квартал перечисляет сотни номеров, и без отбора по
     * поступлению его читали бы как поиск вслепую. Пустое значение
     * снимает условие.
     */
    @Transactional(readOnly = true)
    public List<ReturnRow> findCandidates(String incomingOrder,
                                          String supplier,
                                          Long classifierId) {

        return serialRepository.findCheckedNotAccepted(
                        normalizeFilter(incomingOrder),
                        normalizeFilter(supplier),
                        classifierId
                ).stream()
                .map(ReturnRow::new)
                .toList();
    }

    /**
     * Позиций, прошедших контроль и не принятых складом, — счётчик
     * пункта меню бюро.
     */
    @Transactional(readOnly = true)
    public long countCandidates() {
        return serialRepository.countCheckedNotAccepted();
    }

    /**
     * Вернуть отмеченные позиции в изолятор брака.
     *
     * Проводится весь отмеченный состав либо ни одной позиции:
     * частичный возврат оставил бы перечень бюро расходящимся с тем,
     * что контролёр видел на экране.
     *
     * Уже лежащие в изоляторе номера отклоняют всю пачку: повторная
     * строка перемещения означала бы двойной учёт одного номера, а
     * разбирательству брака — два разных основания.
     *
     * @param numbers номера, отмеченные контролёром
     * @param reason  причина возврата, обязательна
     * @param actor   контролёр бюро
     */
    @Transactional
    public InputControlResult returnToQuarantine(List<String> numbers,
                                                 String reason,
                                                 AppUser actor) {

        String reasonText = trimToNull(reason);

        if (reasonText == null) {
            return InputControlResult.rejected(
                    "Укажите причину возврата: без неё исчезновение "
                            + "позиции со склада нечем объяснить"
            );
        }

        if (reasonText.length() > REASON_MAX_LENGTH) {
            return InputControlResult.rejected(
                    "Причина длиннее " + REASON_MAX_LENGTH
                            + " символов — сократите её"
            );
        }

        List<String> picked = parseNumbers(numbers);

        if (picked.isEmpty()) {
            return InputControlResult.rejected(
                    "Отметьте хотя бы одну позицию, которую возвращаете "
                            + "в изолятор брака"
            );
        }

        Map<String, ProductSerial> candidates = new LinkedHashMap<>();

        findCandidates(null, null, null)
                .forEach(row -> candidates.putIfAbsent(
                        row.getFullNumber(), row.serial()));

        List<String> missing = picked.stream()
                .filter(number -> !candidates.containsKey(number))
                .toList();

        if (!missing.isEmpty()) {
            return InputControlResult.rejected(
                    "Этих позиций нет среди прошедших контроль и не "
                            + "принятых складом: " + join(missing)
                            + ". Обновите перечень — возможно, их уже "
                            + "приняли на склад или вернули в изолятор"
            );
        }

        LocalDateTime moment = LocalDateTime.now();

        List<QuarantineTransfer> saved = new ArrayList<>();

        for (String number : picked) {

            ProductSerial serial = candidates.get(number);

            QuarantineTransfer transfer = new QuarantineTransfer();
            transfer.setFullNumber(number);
            transfer.setCellKind(QuarantineCellKind.ofCellReady(
                    serial.isCellReady()));
            transfer.setProductClassifier(serial.getProductClassifier());
            transfer.setReceivingBatch(serial.getReceivingBatch());
            transfer.setReason(reasonText);
            transfer.setTransferredBy(actor);
            transfer.setTransferredAt(moment);
            transfer.setAccepted(false);

            saved.add(transfer);
        }

        transferRepository.saveAll(saved);

        /*
         * Событие паспорта пишется после сохранения: отказ базы не
         * должен оставить в журнале строку про возврат, которого нет.
         */
        for (QuarantineTransfer transfer : saved) {
            ProductSerial serial = candidates.get(transfer.getFullNumber());

            journal.recordQuarantinedByRequest(
                    transfer.getFullNumber(),
                    transfer.getCellKind(),
                    serial.getStatus(),
                    transfer.getProductClassifier(),
                    transfer.getReceivingBatch(),
                    actor,
                    moment,
                    reasonText
            );
        }

        return InputControlResult.accepted(
                "Возвращено в изолятор брака: " + saved.size() + " поз. "
                        + "(" + join(picked) + "). Причина: «"
                        + reasonText + "»"
        );
    }

    /* ============================================================
       ВСПОМОГАТЕЛЬНОЕ
       ============================================================ */

    private static String normalizeFilter(String value) {
        String trimmed = trimToNull(value);

        return trimmed == null ? null : trimmed.toLowerCase();
    }

    /**
     * Разбор отмеченных номеров: разделители — перевод строки, запятая
     * и точка с запятой, сканер добавляет префиксы вида «CELL:».
     */
    private static List<String> parseNumbers(Collection<String> lines) {

        if (lines == null) {
            return List.of();
        }

        Set<String> numbers = new LinkedHashSet<>();

        for (String line : lines) {

            if (line == null) {
                continue;
            }

            for (String part : line.split("[,;\\r\\n]+")) {

                String digits = part.replaceAll("\\D", "");

                if (digits.length() == FULL_NUMBER_LENGTH) {
                    numbers.add(digits);
                }
            }
        }

        return List.copyOf(numbers);
    }

    private static String join(List<String> numbers) {
        return numbers.size() <= MESSAGE_NUMBER_LIMIT
                ? String.join(", ", numbers)
                : String.join(", ", numbers.subList(0, MESSAGE_NUMBER_LIMIT))
                + " …";
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }

        String trimmed = value.trim();

        return trimmed.isEmpty() ? null : trimmed;
    }

    /**
     * Строка перечня возврата: позиция с подписями для экрана.
     *
     * Ссылку на сущность держим только внутри сервиса: шаблону нужны
     * готовые подписи, потому что open-in-view выключен, а связи
     * ленивые.
     */
    public record ReturnRow(ProductSerial serial) {

        public String getFullNumber() {
            return serial.getFullNumber();
        }

        public String getCellLabel() {
            if (serial.getProductClassifier() == null) {
                return serial.getDisplayName();
            }

            String name = serial.getDisplayName();

            return name == null || name.isBlank()
                    ? String.valueOf(serial.getProductClassifier().getCode())
                    : serial.getProductClassifier().getCode() + " — " + name;
        }

        public String getKindLabel() {
            return QuarantineCellKind.ofCellReady(serial.isCellReady())
                    .getDisplayName();
        }

        public String getSupplierLabel() {
            return serial.getReceivingBatch() == null
                    ? "—"
                    : serial.getReceivingBatch().getSupplierName();
        }

        public String getIncomingOrderLabel() {
            return serial.getReceivingBatch() == null
                    ? "—"
                    : serial.getReceivingBatch().getIncomingOrderNumber();
        }

        public String getControlLabel() {
            return serial.getFormattedInputControlAt();
        }
    }
}
