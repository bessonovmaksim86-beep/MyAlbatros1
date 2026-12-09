package ru.company.production.service;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.company.production.dto.InputControlResult;
import ru.company.production.dto.PendingDefectForm;
import ru.company.production.dto.WarehouseStockFilter;
import ru.company.production.dto.WarehouseStockRow;
import ru.company.production.entity.AppUser;
import ru.company.production.entity.InputControlDefectReason;
import ru.company.production.entity.PendingDefect;
import ru.company.production.entity.Role;
import ru.company.production.repository.InputControlDefectReasonRepository;
import ru.company.production.repository.PendingDefectRepository;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Отбраковка позиции склада полуфабрикатов: заявка в изолятор брака.
 *
 * Кладовщик берёт позицию прямо из наличия склада и оформляет заявку;
 * в изолятор она попадает только после вердикта бюро (см.
 * {@link PendingDefectService}) — до решения номер обязан числиться на
 * полке, иначе склад снял бы с учёта то, что ещё не признано браком.
 * Раздел склада поэтому повторяет цеховой «Забраковать»: форма заявки,
 * очередь и вердикт бюро, но источник позиции — реестр наличия, а не
 * матрица комплектования цеха.
 *
 * Состав отмечают, а не вводят: наличие склада уже знает, что лежит на
 * полках, и перечень снимает с глаз то, чего там нет. Номер полем всё
 * равно принимается — так работает ссылка «отбраковать» из карточки
 * позиции, и сверка с перечнем для неё обязательна.
 *
 * Проверки («позицию вообще можно отбраковать») отдаёт один перечень
 * {@link #findScrapableRows}: их показывает и экран, и проводка.
 * Экран и проводка обязаны совпадать, иначе форма обещала бы заявку,
 * которую сервер отклонил бы. Позицию снимают с перечня, если она
 * оформлена в действующий заказ (её на полке нет), передана
 * подразделению, лежит в изоляторе брака или уже ждёт вердикта бюро.
 */
@Service
@RequiredArgsConstructor
public class WarehouseScrapService {

    /* Минимальная длина номера: 4 цифры кода + 5 цифр серии. */
    private static final int FULL_NUMBER_LENGTH = 9;

    /* Номеров в сообщении об ошибке: длинный список не читаем. */
    private static final int MESSAGE_NUMBER_LIMIT = 12;

    /* Длина причины: колонка pending_defects.defect_reason. */
    private static final int REASON_MAX_LENGTH = 500;

    /* Длина этапа: колонка pending_defects.defect_stage. */
    private static final int STAGE_MAX_LENGTH = 100;

    /*
     * Этап по умолчанию: поле обязательно (заявка без ответа «где
     * именно» для бюро бесполезна), а кладовщик чаще указывает брак,
     * чем этап, и требовать от него формулировку значило бы получать
     * «на складе» в свободном написании.
     */
    private static final String DEFAULT_STAGE =
            "Отбраковка со склада полуфабрикатов";

    /*
     * Роли склада, чьи заявки показывает раздел.
     *
     * Источник заявки отдельным полем не заведён: он читается по роли
     * заявителя — цеховую оформляет мастер или руководитель цеха,
     * складскую кладовщик или руководитель склада. Руководителя склада
     * включаем наравне с исполнителем: право вести отбраковку у них
     * общее, а вердикт по-прежнему остаётся за бюро.
     */
    private static final List<Role> WAREHOUSE_ROLES = List.of(
            Role.OMTSIK_EXECUTOR,
            Role.OMTSIK_С_EXECUTOR,
            Role.OMTSIK_MASTER,
            Role.OMTSIK_С_MASTER
    );

    private final WarehouseStockService stockService;
    private final PendingDefectRepository defectRepository;
    private final PendingDefectService defectService;
    private final InputControlDefectReasonRepository reasonRepository;

    /**
     * Причины брака из справочника БВК — подсказки формы.
     *
     * Склад бракует теми же причинами, что входной контроль и цех: по
     * ним считают рекламации поставщику, и свободный ввод разнёс бы
     * одно написание на три строки отчёта.
     */
    @Transactional(readOnly = true)
    public List<InputControlDefectReason> findDefectReasons() {
        return reasonRepository.findAllActiveWithParent();
    }

    /**
     * Позиции склада, которые можно отбраковать.
     *
     * Границу задаёт реестр наличия ({@link WarehouseStockService}): он
     * уже вычитает изолятор брака и позиции, уехавшие в подразделения.
     * Дополнительно снимаются занятые действующим заказом — их на полке
     * нет, и кладовщик оформил бы заявку на ячейку, которая лежит в
     * сборке, — и позиции с заявкой, которая ещё ждёт вердикта.
     */
    @Transactional(readOnly = true)
    public List<WarehouseStockRow> findScrapableRows(
            WarehouseStockFilter filter) {

        Set<String> awaiting =
                defectRepository.findAwaitingDecisionFullNumbers();

        return stockService.findRows(filter).stream()
                .filter(WarehouseStockRow::isFree)
                .filter(row -> !row.isHandedOver())
                .filter(row -> !awaiting.contains(row.getFullNumber()))
                .toList();
    }

    /**
     * Очередь заявок склада, ожидающих вердикта бюро.
     *
     * Раздел показывает заявки склада, а не общую очередь: цех ведёт
     * свою, и общий перечень заставил бы кладовщика искать свои строки
     * среди чужих.
     */
    @Transactional(readOnly = true)
    public List<PendingDefect> findPending() {
        return defectRepository.findPendingByRequesterRoles(WAREHOUSE_ROLES);
    }

    /** Решённые заявки склада: кладовщик видит, чем закончилась браковка. */
    @Transactional(readOnly = true)
    public List<PendingDefect> findResolved() {
        return defectRepository.findResolvedByRequesterRoles(WAREHOUSE_ROLES);
    }

    /** Ожидающих вердикта заявок склада — счётчик в боковом меню. */
    @Transactional(readOnly = true)
    public long countPending() {
        return defectRepository.countPendingByRequesterRoles(WAREHOUSE_ROLES);
    }

    /**
     * Оформить заявку на отбраковку отмеченных позиций.
     *
     * Проводится весь отмеченный состав либо ни одной позиции:
     * частичная заявка оставила бы перечень склада расходящимся с тем,
     * что кладовщик видел на экране.
     *
     * Реквизиты заявки (разновидность, изделие, партию,
     * местоположение) берёт {@link PendingDefectService} из реестра и
     * журнала: заявка обязана фиксировать то, что числится по складу, а
     * не то, что вписал человек.
     */
    @Transactional
    public InputControlResult createRequests(List<String> numbers,
                                            String reason,
                                            String stage,
                                            AppUser user) {

        String reasonText = trimToNull(reason);

        if (reasonText == null) {
            return InputControlResult.rejected(
                    "Укажите причину отбраковки: по ней бюро решает, "
                            + "верить ли браку"
            );
        }

        if (reasonText.length() > REASON_MAX_LENGTH) {
            return InputControlResult.rejected(
                    "Причина длиннее " + REASON_MAX_LENGTH
                            + " символов — сократите её"
            );
        }

        String stageText = trimToNull(stage);

        if (stageText == null) {
            stageText = DEFAULT_STAGE;
        }

        if (stageText.length() > STAGE_MAX_LENGTH) {
            return InputControlResult.rejected(
                    "Этап длиннее " + STAGE_MAX_LENGTH
                            + " символов — сократите его"
            );
        }

        List<String> picked = parseNumbers(numbers);

        if (picked.isEmpty()) {
            return InputControlResult.rejected(
                    "Отметьте на складе хотя бы одну позицию"
            );
        }

        /*
         * Состав сверяют с актуальным перечнем, а не с тем, что
         * страница отдала раньше: чекбоксы пользователь не редактирует,
         * но форму можно отправить вручную, и тогда её содержимое —
         * недоверенные данные.
         */
        Map<String, WarehouseStockRow> stock = stockOf();

        List<String> missing = picked.stream()
                .filter(number -> !stock.containsKey(number))
                .toList();

        if (!missing.isEmpty()) {
            return InputControlResult.rejected(
                    "Этих позиций нет среди свободных на складе: "
                            + join(missing)
                            + ". Обновите перечень — возможно, позицию "
                            + "уже оформили в заказ, передали в "
                            + "подразделение или отбраковали"
            );
        }

        Set<String> awaiting =
                defectRepository.findAwaitingDecisionFullNumbers();

        List<String> waiting = picked.stream()
                .filter(awaiting::contains)
                .toList();

        if (!waiting.isEmpty()) {
            return InputControlResult.rejected(
                    "На эти позиции уже есть заявка, ожидающая решения "
                            + "бюро: " + join(waiting)
            );
        }

        List<String> created = new ArrayList<>();

        for (String number : picked) {

            PendingDefectForm form = new PendingDefectForm();
            form.setFullNumber(number);
            form.setDefectReason(reasonText);
            form.setDefectStage(stageText);

            defectService.create(form, user);

            created.add(number);
        }

        return InputControlResult.accepted(
                "Заявка на отбраковку отправлена в бюро: "
                        + created.size() + " поз. "
                        + "(" + join(created) + "). Причина: «"
                        + reasonText + "»"
        );
    }

    /* ============================================================
       ВСПОМОГАТЕЛЬНОЕ
       ============================================================ */

    /**
     * Свободные позиции склада полным номером как ключом.
     *
     * Перечень читают без отбора: проводка обязана сверяться со всем
     * складом, а не с той страницей, которую видел кладовщик.
     */
    private Map<String, WarehouseStockRow> stockOf() {

        Map<String, WarehouseStockRow> result = new LinkedHashMap<>();

        findScrapableRows(WarehouseStockFilter.empty())
                .forEach(row -> result.putIfAbsent(
                        row.getFullNumber(), row));

        return result;
    }

    /**
     * Разбор отмеченных номеров.
     *
     * Поле принимают и чекбоксом, и вводом с клавиатуры: разделители —
     * перевод строки, запятая и точка с запятой, сканер добавляет
     * префиксы вида «CELL:». Оставляют только цифры годной длины.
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
}
