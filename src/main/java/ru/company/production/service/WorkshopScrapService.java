package ru.company.production.service;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.company.production.dto.CellScrapPreview;
import ru.company.production.entity.AppUser;
import ru.company.production.entity.InputControlDefectReason;
import ru.company.production.entity.Operation;
import ru.company.production.entity.OperationControlParam;
import ru.company.production.entity.OperationTypeCode;
import ru.company.production.entity.OrderScheduleRow;
import ru.company.production.entity.PendingDefect;
import ru.company.production.entity.ProductionOrder;
import ru.company.production.entity.ProductSerial;
import ru.company.production.entity.ProductSerialOperation;
import ru.company.production.entity.ProductSerialOperationStatus;
import ru.company.production.entity.QuarantineCellKind;
import ru.company.production.entity.ScrappedScheduleInstance;
import ru.company.production.entity.SerialProductionOrder;
import ru.company.production.repository.AttachedCellView;
import ru.company.production.repository.InputControlDefectReasonRepository;
import ru.company.production.repository.OperationControlParamRepository;
import ru.company.production.repository.OrderScheduleRowRepository;
import ru.company.production.repository.PendingDefectRepository;
import ru.company.production.repository.ProductSerialOperationRepository;
import ru.company.production.repository.ProductSerialRepository;
import ru.company.production.repository.ProductionOrderItemRepository;
import ru.company.production.repository.ScrappedScheduleInstanceRepository;
import ru.company.production.repository.SerialProductionOrderRepository;

import java.util.ArrayList;
import java.util.List;

/**
 * Браковка ячейки/подсборки из производственного цеха.
 *
 * Руководитель цеха создаёт заявку: она попадает в раздел
 * «Отбраковка», где её решает бюро. Решение по заявке живёт НЕ здесь,
 * а в {@link PendingDefectService} — заявка одна и у обоих разделов,
 * и две точки принятия решения разминулись бы по журналу. Здесь остаются
 * три цеховых дела: посмотреть ячейку, проверить и оформить заявку, а
 * когда брак подтверждён — снять ячейку с комплектования ЗНП.
 *
 * Проверки («ячейку вообще можно браковать») отдаёт один метод
 * {@link #problemsOf}: их показывает и предпросмотр формы, и проведение
 * заявки. Экран и проводка обязаны совпадать, иначе форма обещала бы
 * проводку, которую сервер отклонил бы.
 *
 *   1. Ячейка в цеху — есть активная связь {@link SerialProductionOrder}
 *      с действующим заказом. Матрица комплектования и есть ответ
 *      «цех получил эту ячейку от склада»; {@code issuedProductionOrder}
 *      для этого не годится — она отвечает, КЕМ ВЫПУЩЕН номер.
 *
 *   2. Изделие, в которое установлена ячейка, не перемещено из цеха.
 *
 *   3. По ячейке не проведена операция с контролируемым параметром —
 *      отметка {@link OperationControlParam} с номером ячейки в значении
 *      осталась бы висеть над изделием, которого в цеху больше нет.
 *
 * Снятие ЗНП делает заказ незакрытым для комплектовщика: строка связи
 * удаляется, а проведённые операции переводятся в {@code REWORKED} —
 * факт снят, событие в истории осталось. Заказ сразу попадает в
 * счётчик недоукомплектованных, которым склад пользуется для
 * полуфабрикатов, поэтому отдельного признака «нужно доукомплектовать»
 * заводиться не должно.
 */
@Service
@RequiredArgsConstructor
public class WorkshopScrapService {

    /* Минимальная длина номера: 4 цифры кода + 5 цифр серии. */
    private static final int FULL_NUMBER_LENGTH = 9;

    /*
     * Типы работ, которые закрывает внесённая ячейка.
     *
     * Те же коды, что держат раздел комплектования склада и его
     * счётчик в меню: проведение ставится этими типами, и снятие обязано
     * опознавать ту же работу, иначе закрытая строка осталась бы для
     * снятия невидимой.
     */
    private static final List<String> KITTING_TYPE_CODES = List.of(
            OperationTypeCode.KIT_RECEIPT.name(),
            OperationTypeCode.KITTING.name()
    );

    private final ProductSerialRepository serialRepository;
    private final SerialProductionOrderRepository spoRepository;
    private final ProductSerialOperationRepository serialOpRepository;
    private final OperationControlParamRepository ocpRepository;
    private final PendingDefectRepository defectRepository;
    private final InputControlDefectReasonRepository reasonRepository;
    private final OrderScheduleRowRepository scheduleRowRepository;
    private final ProductionOrderItemRepository itemRepository;
    /*
     * Где позиция на самом деле (V81): матрица комплектования указывает операцию, под которую
     * заказ заведён, а у заказов со складской приёмкой это приёмка склада. Без передачи цех
     * читал в заявке «Цех: Склад полуфабрикатов» там, где ячейку уже увезли в сборку.
     */
    private final UnitHandoverService handoverService;

    /*
     * Журнал перемещений (V89): заявка цеха обязана появиться в
     * паспорте ячейки своим событием, а не только строкой изолятора,
     * которую бюро пишет своим решением. Иначе хронология обрывалась бы
     * между принятием ячейки цехом и её попаданием в брак, и по
     * паспорту нельзя было бы узнать, кто именно затребовал брак.
     */
    private final SerialMovementJournalService journal;

    /*
     * Журнал забракованных экземпляров (V90): снятие ячейки удаляет
     * строку матрицы, и сопоставление «i-я по внесению ячейка ↔
     * экземпляр i» съезжает — экземпляр остаётся без номера (пустая
     * строка перечня с рабочей кнопкой), а шедшие за удалённой ячейки
     * переезжают на чужие экземпляры. Запись фиксирует потерянную
     * позицию ДО удаления строки, пока индекс ещё читается из матрицы.
     */
    private final ScrappedScheduleInstanceRepository scrappedRepository;

    /**
     * Причины брака из справочника БВК — подсказки формы.
     *
     * Цех бракует теми же причинами, что и входной контроль: по ним
     * считают рекламации и статистику брака, и свободный ввод разнёс бы
     * «царапина», «Царапина» и «царапина на корпусе» на три разные
     * строки отчёта. Своя формулировка не запрещена — подсказки лишь
     * помогают выбрать принятое написание.
     */
    @Transactional(readOnly = true)
    public List<InputControlDefectReason> findDefectReasons() {
        return reasonRepository.findAllActiveWithParent();
    }

    /**
     * Очередь заявок, ожидающих решения бюро.
     *
     * Цех обязан видеть список — иначе мастер оформит второй раз,
     * получит отказ и не поймёт причину.
     */
    @Transactional(readOnly = true)
    public List<PendingDefect> findPending() {
        return defectRepository.findPending();
    }

    /**
     * Решённые заявки: контролёр видит историю, а мастер — статус.
     *
     * Список не исчезает, а становится доступным по фильтру, чтобы
     * можно было отследить, куда делась заявка.
     */
    @Transactional(readOnly = true)
    public List<PendingDefect> findResolved() {
        return defectRepository.findResolved();
    }

    /**
     * Предпросмотр ячейки при вводе номера.
     *
     * Отделяет «номер неверный» от «с этим номером всё в порядке, но
     * браковать его сейчас нельзя»: мастер видит изделие, ЗНП и
     * разновидность, поэтому понимает, что взял чужую ячейку, ещё до
     * отправки.
     *
     * Изделие здесь не проверяется: мастер вводит его следующим полем,
     * и придираться к пустому номеру форма не вправе.
     */
    @Transactional(readOnly = true)
    public CellScrapPreview preview(String fullNumber) {

        String number = normalize(fullNumber);

        if (number == null || number.length() < FULL_NUMBER_LENGTH) {
            return CellScrapPreview.incomplete(number == null ? "" : number);
        }

        ProductSerial serial = resolve(number);

        if (serial == null) {
            return CellScrapPreview.notFound(number);
        }

        SerialProductionOrder link = activeLink(serial);

        if (link == null) {
            return CellScrapPreview.notInWorkshop(
                    number,
                    List.of(notInWorkshopMessage(number, serial))
            );
        }

        return CellScrapPreview.of(
                number,
                serial.getDisplayLabel(),
                QuarantineCellKind.ofCellReady(serial.isCellReady())
                        .getDisplayName(),
                link.getProductionOrder().getNumber(),
                locationOf(link, number),
                problemsOf(serial, number, null)
        );
    }

    /**
     * Создать заявку на браковку ячейки или подсборки.
     *
     * Заявка — намерение, а не перемещение: до решения бюро номер
     * обязан числиться там же, где числился. Поэтому проводка матрицы
     * и снятие операций здесь не идут, но событие в журнал пишется
     * (V89): паспорт ячейки обязан показывать, кто и когда затребовал
     * брак и по какой причине, — иначе строка изолятора выглядела бы
     * решением контролёра, принятым без заявителя.
     *
     * @param fullNumber   номер ячейки/подсборки
     * @param deviceNumber номер изделия, в которое она установлена
     * @param defectReason причина брака — обязательна
     * @param defectStage  этап, на котором брак выявлен
     * @param user         руководитель цеха
     */
    @Transactional
    public PendingDefect createScrapRequest(String fullNumber,
                                           String deviceNumber,
                                           String defectReason,
                                           String defectStage,
                                           AppUser user) {

        String number = normalize(fullNumber);

        if (number == null || number.length() < FULL_NUMBER_LENGTH) {
            throw new IllegalStateException(
                    "Укажите номер ячейки: 9 цифр, код изделия и серия"
            );
        }

        if (defectReason == null || defectReason.isBlank()) {
            throw new IllegalStateException("Укажите причину брака");
        }

        ProductSerial serial = resolve(number);

        if (serial == null) {
            throw new IllegalStateException(
                    "Ячейка " + number + " не найдена в реестре"
            );
        }

        SerialProductionOrder link = activeLink(serial);

        if (link == null) {
            throw new IllegalStateException(
                    notInWorkshopMessage(number, serial)
            );
        }

        List<String> problems = problemsOf(serial, number, deviceNumber);

        if (!problems.isEmpty()) {
            throw new IllegalStateException(problems.get(0));
        }

        PendingDefect defect = new PendingDefect();
        defect.setFullNumber(number);
        defect.setSerial(serial);
        defect.setCellKind(QuarantineCellKind.ofCellReady(serial.isCellReady()));
        defect.setSerialStatus(serial.getStatus());
        defect.setProductClassifier(serial.getProductClassifier());
        defect.setReceivingBatch(serial.getReceivingBatch());
        defect.setCurrentLocation(locationOf(link, number));
        defect.setDefectReason(defectReason.trim());
        defect.setDefectStage(stageLabel(defectStage));
        defect.setRequestedBy(user);
        defect.setDeviceNumber(normalize(deviceNumber));
        defect.setZnpNumber(link.getProductionOrder().getNumber());

        trainReason(defectReason.trim(), user);

        PendingDefect saved = defectRepository.save(defect);

        /*
         * Событие заявки (V89) пишется после сохранения: отказ базы не
         * должен оставить в паспорте строку про заявку, которой нет.
         * Причина подписывается так же, как её читает перечень цеха, —
         * паспорт и заявка обязаны называть брак одинаково.
         */
        journal.recordScrapRequested(
                saved.getFullNumber(),
                saved.getCellKind(),
                saved.getSerialStatus(),
                saved.getProductClassifier(),
                saved.getReceivingBatch(),
                link.getProductionOrder(),
                user,
                saved.getRequestedAt(),
                scrapReasonLabel(saved)
        );

        return saved;
    }

    /**
     * Причина брака для паспорта и изолятора: дефект, этап и заявитель.
     *
     * Строка обязана отвечать на тот же вопрос, что задают разбору
     * брака: не только «что случилось», но и «где» и «кто сказал».
     * Этап в заявке обязателен, поэтому отдельная проверка ему не нужна.
     */
    private static String scrapReasonLabel(PendingDefect defect) {
        return defect.getDefectReason()
                + " · этап: " + defect.getDefectStage();
    }

    /**
     * Тренирует причину: заносит в справочник то написание, которого
     * в нём ещё нет.
     *
     * Требование «причина тренируется с каждой записью»: справочник
     * пополняется по мере работы цеха, и вторая браковка по тому же
     * дефекту выбирает его из подсказок, а не выводит словами заново.
     * Так статистика брака сходится в одну строку, а не рассыпается на
     * синонимы.
     *
     * Причина ищется среди записей верхнего уровня: цех описывает дефект
     * одним оборотом, и заводить его уточнением к чужой группе было бы
     * выдумкой — технологи упорядочивают дерево сами.
     */
    private void trainReason(String reason, AppUser author) {

        if (reasonRepository.findByLevelAndName(null, reason).isPresent()) {
            return;
        }

        InputControlDefectReason trained = new InputControlDefectReason();
        trained.setName(reason);
        trained.setActive(true);
        trained.setCreatedBy(author);

        reasonRepository.save(trained);
    }

    /**
     * Снять ячейку с комплектования ЗНП.
     *
     * Вызывает {@link PendingDefectService}, когда бюро вынесло решение.
     * Делает три вещи:
     *
     *   * снимает факт со всех операций ячейки, проведённых в рамках
     *     этого ЗНП, — строка остаётся в паспорте со статусом
     *     {@code REWORKED} и примечанием, но перестаёт считаться
     *     выполненной;
     *   * снимает проведение с тех строк графика, которые закрывались
     *     именно этой ячейкой (см. {@link #releaseScheduleRows});
     *   * удаляет строку матрицы — заказ снова требует эту ячейку,
     *     и склад видит его в счётчике недоукомплектованных.
     *
     * Порядок обратный удалению не случаен: репозиторий матрицы хранит
     * проверку «нельзя снять связь, пока на неё ссылается история
     * выполнения», и факты обязаны быть сняты раньше.
     *
     * Заявки вне реестра (номер прихода) и номера без активной связи
     * пропускаются молча: снимать нечего, а блокировать решение бюро
     * это не вправе.
     */
    @Transactional
    public void releaseZnpQuota(PendingDefect defect, AppUser actor) {

        ProductSerial serial = defect.getSerial();

        if (serial == null) {
            return;
        }

        ProductionOrder order = orderOfLink(serial, defect.getZnpNumber());

        if (order == null) {
            return;
        }

        unwriteOperations(serial, order, actor);

        releaseScheduleRows(order, defect.getFullNumber());

        /*
         * Индекс экземпляра фиксируется ДО удаления строки матрицы:
         * позиция ячейки в порядке внесения (заказ, момент внесения,
         * номер — то же правило, что у findAttachedCellsByOrderIds) и
         * есть номер её экземпляра. После удаления строки порядок
         * съедает, и восстановить, какой экземпляр остался без изделия,
         * было бы нечем.
         */
        recordScrappedInstance(order, serial, defect, actor);

        /*
         * Связей может быть несколько: заказ закрывает группу
         * комплектования, а операций в группе бывает больше одной
         * (V129). Забракованная ячейка снимается со всех операций
         * заказа сразу — иначе заказ держал бы её одной из них.
         */
        for (SerialProductionOrder spo
                : spoRepository.findAllBySerial_IdAndProductionOrder_Id(
                        serial.getId(), order.getId())) {
            spoRepository.delete(spo);
        }
    }

    /**
     * Записать потерянную позицию плана до снятия ячейки с комплектования.
     *
     * Без этой записи перечень работ не узнаёт, что экземпляр остался
     * без изделия: матрица сжимается, i-й ячейки становится меньше,
     * и последний экземпляр выходит в перечень пустой строкой с рабочей
     * кнопкой, а ячейки, шедшие за удалённой, подписывают чужие
     * экземпляры. Запись обязана пережить и отмену заявки, и удаление
     * самой заявки, поэтому номер и причину копируют текстом.
     *
     * Повторная браковка того же экземпляра (сначала вернули, снова
     * забраковали) обновляет прежнюю запись: в перечне экземпляр
     * один, и две подписи под ним читались бы как сбой.
     */
    private void recordScrappedInstance(ProductionOrder order,
                                        ProductSerial serial,
                                        PendingDefect defect,
                                        AppUser actor) {

        int index = instanceIndexOf(order, serial.getId());

        if (index < 0) {
            return;
        }

        ScrappedScheduleInstance scrapped = scrappedRepository
                .findByProductionOrderIdAndInstanceIndex(order.getId(), index)
                .orElseGet(ScrappedScheduleInstance::new);

        scrapped.setProductionOrder(order);
        scrapped.setInstanceIndex(index);
        scrapped.setFullNumber(defect.getFullNumber());
        scrapped.setReason(scrapReasonLabel(defect));
        scrapped.setDefect(defect);
        scrapped.setCreatedBy(actor);

        scrappedRepository.save(scrapped);
    }

    /**
     * Позиция ячейки в порядке внесения заказа — номер её экземпляра.
     *
     * Порядок берётся тем же запросом, что подписывает работы цеху
     * (см. {@code SerialProductionOrderRepository#findAttachedCellsByOrderIds}),
     * иначе запись считала бы позицию по одному правилу, а перечень —
     * по другому и разъехался бы на заказах, где склад вносил номера
     * не по возрастанию.
     *
     * −1 — ячейки в матрице заказа нет: снимать нечего и подписывать
     * экземпляр нечем.
     */
    private int instanceIndexOf(ProductionOrder order, Long serialId) {

        List<AttachedCellView> cells =
                spoRepository.findAttachedCellsByOrderIds(List.of(order.getId()));

        for (int i = 0; i < cells.size(); i++) {
            if (serialId.equals(cells.get(i).getSerialId())) {
                return i;
            }
        }

        return -1;
    }

    /**
     * Снимает проведение с работ, закрытых внесённой ячейкой.
     *
     * Проведение строки графика (V44) — единственный ответ плана
     * «эта работа сделана». Пока он стоит, цех считает экземпляр
     * укомплектованным: «Комплектование ЯПР20» и «Получение ЯПР20»
     * числятся закрытыми, следующая по маршруту работа разблокирована,
     * а заказ при этом уже снова ждёт ячейку. Такой план расходится с
     * матрицей, и расходку замечают только на сборке.
     *
     * Снимаются НЕ все строки экземпляра, а только комплектовочные и
     * получение комплектации: остальные работы экземпляра относятся к
     * самому изделию (гравировка, сборка кабеля), ячейка на них
     * влияет ровно как деталь, и снимать их — значило бы обнулить
     * честно сделанную работу цеха.
     *
     * Экземпляр находится через изделие, в которое вошёл заказ:
     * серийный номер ячейки строка графика не хранит, а состав
     * заказ-комплектующего хранит и ячейки, и носителя — выпущенное
     * изделие, чья позиция выпуска и есть номер экземпляра (см.
     * {@code ProductionOrderItemRepository#findScheduleInstancesOfZnp}).
     *
     * У групповых ЗНП выпуска нет, поэтому строк не находится и
     * ничего не снимается: их план привязан к самому заказу, и там
     * снятие состава — отдельная задача, а не молчаливая утрата факта.
     */
    private void releaseScheduleRows(ProductionOrder order, String cellNumber) {

        for (ProductionOrderItemRepository.ScheduleInstanceView instance
                : itemRepository.findScheduleInstancesOfZnp(order.getId())) {

            if (instance.getCustomerOrderId() == null
                    || instance.getItemPosition() == null
                    || instance.getInstanceIndex() == null) {
                continue;
            }

            List<OrderScheduleRow> rows =
                    scheduleRowRepository.findCompletedRowsOfInstance(
                            instance.getCustomerOrderId(),
                            instance.getItemPosition(),
                            instance.getInstanceIndex());

            List<OrderScheduleRow> kitting = rows.stream()
                    .filter(this::isKittingRow)
                    .toList();

            if (kitting.isEmpty()) {
                continue;
            }

            for (OrderScheduleRow row : kitting) {
                row.setCompletedAt(null);
                row.setCompletedBy(null);
                row.setNote(withNote(row.getNote(),
                        "Проведение снято: ячейка " + cellNumber
                                + " забракована в цеху"));
            }

            scheduleRowRepository.saveAll(kitting);
        }
    }

    /**
     * Относится ли строка плана к комплектованию, а не к работе над
     * изделием.
     *
     * Те же два типа, что держат раздел комплектования и его счётчик:
     * закрытие и снятие обязаны опознавать работу одинаково, иначе
     * проведённая строка оказалась бы невидимой для одного из них.
     */
    private boolean isKittingRow(OrderScheduleRow row) {

        Operation operation = row.getOperation();

        if (operation == null || operation.getOperationType() == null
                || operation.getOperationType().getCode() == null) {
            return false;
        }

        return KITTING_TYPE_CODES.contains(
                operation.getOperationType().getCode().trim().toUpperCase());
    }

    /* ============================================================
       ПРОВЕРКИ
       ============================================================
       Каждой отказ обязан назвать причину и что с ней делать:
       «не в цеху» без пояснения заставило бы руководителя искать
       глазами по всем разделам, где сейчас лежит его ячейка.
       ============================================================ */

    /**
     * Что мешает браковать эту ячейку прямо сейчас.
     *
     * Список, а не исключение: предпросмотр обязан показать все
     * помехи разом, а проведение — отказаться по первой из них.
     * Пустой список значит, что заявку примет сервер.
     */
    private List<String> problemsOf(ProductSerial serial,
                                    String number,
                                    String deviceNumber) {

        List<String> problems = new ArrayList<>();

        if (defectRepository.findPendingByFullNumber(number).isPresent()) {
            problems.add("На номер " + number
                    + " уже есть заявка, ожидающая решения бюро");
        }

        String device = normalize(deviceNumber);

        if (device != null) {
            ProductSerial deviceSerial = resolve(device);

            if (deviceSerial == null) {
                problems.add("Изделие " + deviceNumber
                        + " не найдено в реестре");
            } else if (deviceSerial.isAccepted()) {
                problems.add("Изделие " + device
                        + " уже принято на склад — его переместили из цеха. "
                        + "Браковать ячейку можно, пока изделие в цеху");
            }
        }

        for (OperationControlParam fact :
                ocpRepository.findCompletedByCellNumber(number)) {

            if (fact.getControlParam() == null
                    || !fact.getControlParam().isCellMode()) {
                continue;
            }

            problems.add("По ячейке " + number + " проведена операция «"
                    + fact.getControlParam().getName()
                    + "» с контролируемым параметром. "
                    + "Сначала отмените проведение операции");
            break;
        }

        return problems;
    }

    /**
     * Активная связь ячейки с заказом — доказательство, что ячейку
     * этому цеху выдал склад.
     */
    private SerialProductionOrder activeLink(ProductSerial serial) {

        for (SerialProductionOrder link
                : spoRepository.findDetailsBySerialId(serial.getId())) {

            if (link.getProductionOrder() != null
                    && link.getProductionOrder().isActive()) {
                return link;
            }
        }

        return null;
    }

    /**
     * Снимает факт с операций ячейки, проведённых этим заказом.
     *
     * Закрытая попытка превращается в переделку: {@code REWORKED}
     * обязывает {@code actual_date} быть пустым
     * (chk_pso_reworked_has_no_actual), поэтому дата убирается вместе
     * со статусом. Строка не удаляется: цех эту работу выполнял, и в
     * паспорте она обязана читаться.
     */
    private void unwriteOperations(ProductSerial serial,
                                   ProductionOrder order,
                                   AppUser actor) {

        List<ProductSerialOperation> performed = serialOpRepository
                .findBySerialId(serial.getId()).stream()
                .filter(operation -> operation.getActualDate() != null)
                .filter(operation -> operation.getProductionOrder() != null
                        && operation.getProductionOrder().getId()
                                .equals(order.getId()))
                .toList();

        for (ProductSerialOperation operation : performed) {
            operation.setStatus(ProductSerialOperationStatus.REWORKED);
            operation.setActualDate(null);
            operation.setNote(withNote(operation.getNote(),
                    "Операция снята: ячейка забракована в цеху"));
        }

        if (!performed.isEmpty()) {
            serialOpRepository.saveAll(performed);
        }
    }

    /* ============================================================
       СЛУЖЕБНОЕ
       ============================================================ */

    /**
     * Заказ активной связи ячейки.
     *
     * Если заявка несёт номер ЗНП, ищется именно он: за время между
     * заявкой и решением ячейку успели бы перенести в другой заказ,
     * и снимать надо тот, из которого её забраковали. Без номера
     * либо при исчезнувшем заказе берётся первая активная связь.
     */
    private ProductionOrder orderOfLink(ProductSerial serial,
                                        String znpNumber) {

        List<SerialProductionOrder> links =
                spoRepository.findDetailsBySerialId(serial.getId());

        if (znpNumber != null && !znpNumber.isBlank()) {
            for (SerialProductionOrder link : links) {
                ProductionOrder order = link.getProductionOrder();

                if (order != null && znpNumber.equals(order.getNumber())) {
                    return order;
                }
            }

            return null;
        }

        for (SerialProductionOrder link : links) {
            if (link.getProductionOrder() != null
                    && link.getProductionOrder().isActive()) {
                return link.getProductionOrder();
            }
        }

        return null;
    }

    private ProductSerial resolve(String number) {
        return serialRepository
                .findDetailsByFullNumbers(List.of(number)).stream()
                .findFirst()
                .orElse(null);
    }

    /**
     * Местоположение ячейки для заявки: где её искать бюро и кладовщику.
     *
     * Сначала — подтверждённая или ожидающая приёмки передача (V81), только потом операция
     * заказа: у заказов со складской приёмкой эта операция — приёмка склада, и старая подпись
     * звала «Цех: Склад полуфабрикатов» там, где ячейку уже увезли в цех.
     */
    private String locationOf(SerialProductionOrder link, String fullNumber) {

        String location = handoverService.locationLabel(
                link.getProductionOrder(), fullNumber);

        if (location != null) {
            return location;
        }

        /*
         * Подразделения передачи нет (позиция внесена до V81): подписываем operation заказа, но
         * род берём из кода подразделения — склад обязан читаться складом, а не «цехом».
         */
        if (link.getOperation() != null) {
            location = UnitHandoverService.unitLocationLabel(
                    link.getOperation().getOrganizationUnit());
        }

        return location != null ? location : unitNameOf(link);
    }

    /**
     * Подразделение, которому выдан заказ: цех обязан узнать свою ячейку по подписи местоположения.
     */
    private static String unitNameOf(SerialProductionOrder link) {

        Operation operation = link.getOperation();

        if (operation != null
                && operation.getOrganizationUnit() != null
                && operation.getOrganizationUnit().getName() != null) {
            return operation.getOrganizationUnit().getName();
        }

        return link.getProductionOrder().getNumber();
    }

    /**
     * Почему ячейка не в цеху.
     *
     * Отказ обязан подсказать, где её искать: принятая на склад ячейка
     * и невнесённая в заказ — это два разных действия мастера.
     */
    private static String notInWorkshopMessage(String number,
                                               ProductSerial serial) {
        return "Ячейка " + number + " не находится в цеху: "
                + (serial.isAccepted()
                        ? "она принята на склад полуфабрикатов"
                        : "она не внесена ни в один действующий заказ")
                + ". Браковать можно только ячейку, выданную цеху";
    }

    /**
     * Этап отбраковки: цех часто не заполняет его, а колонка обязана
     * быть заполнена — заявка без ответа «где именно» бесполезна
     * для бюро.
     */
    private static String stageLabel(String defectStage) {
        return defectStage == null || defectStage.isBlank()
                ? "Браковка в цеху"
                : defectStage.trim();
    }

    private static String withNote(String existing, String addition) {
        return existing == null || existing.isBlank()
                ? addition
                : existing + " | " + addition;
    }

    /** Номер к поиску: только цифры, по которым он и хранится. */
    private static String normalize(String value) {
        if (value == null) {
            return null;
        }

        String digits = value.replaceAll("\\D", "");

        return digits.isEmpty() ? null : digits;
    }
}
