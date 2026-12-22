package ru.company.production.entity;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.util.List;

@Getter
@RequiredArgsConstructor
public enum OperationTypeCode {

    PRODUCTION("Производственная"),
    TRANSFER("Передаточная"),
    KIT_RECEIPT("Получение комплектации"),
    KITTING("Комплектование деталей и материалов"),
    KITTING_CELL("Комплектование ячеек в групповые ЗНП на изготовление приборов"),
    KITTING_SUBASSEMBLY("Комплектование под сборки в групповые ЗНП"),
    KITTING_ZNP("Комплектование ячеек по ЗНП"),
    KITTING_DEFECT_CELLS("Комплектование бракованных ячеек"),
    KITTING_DEFECT_UNITS("Комплектование бракованных единиц"),
    CONTROL("Контрольная"),
    RECEIVING("Приёмка на склад"),
    DEVICE_RECEIPT("Получение прибора для системы"),
    KITTING_DEVICE("Комплектование прибора для системы");

    private final String displayName;

    /**
     * Виды операций, которые закрываются заказом-комплектующим (ЗНП).
     *
     * Диспетчер оформляет ЗНП на каждую комплектовочную операцию
     * изделия. Включает все виды комплектования: деталей и материалов,
     * ячеек в групповые ЗНП, под сборки в групповые ЗНП, ячеек по ЗНП,
     * а также комплектование бракованных ячеек и единиц.
     *
     * Список держится в enum, а не в запросе: им пользуются и список
     * операций датчика (страница привязки и карточка заказа), и
     * проверка «все операции закрыты ЗНП» при взятии в работу. Два
     * разных перечня разошлись бы, и половина операций молча
     * осталась бы без заказа.
     */
    public static List<OperationTypeCode> kittingCodes() {
        return List.of(
            KITTING,
            KITTING_CELL,
            KITTING_SUBASSEMBLY,
            KITTING_ZNP,
            KITTING_DEFECT_CELLS,
            KITTING_DEFECT_UNITS
        );
    }

    /**
     * Виды операций, под которые диспетчер поднимает заказ-комплектующий
     * у серийника изделия.
     *
     * От {@link #kittingCodes()} отличается одним
     * {@link #DEVICE_RECEIPT}: прибор для системы получает склад
     * готовой продукции, и работа этого склада — тоже задание, под
     * которое нужен документ комплектования. В проверку групп
     * комплектования вид не входит: номер ЗНП ведётся по группам
     * маршрута датчика, а получение прибора группы не имеет.
     */
    public static List<OperationTypeCode> serialBoundCodes() {
        return java.util.stream.Stream
                .concat(
                        kittingCodes().stream(),
                        java.util.stream.Stream.of(DEVICE_RECEIPT)
                )
                .toList();
    }

    /**
     * Виды операций, которые занимают слот группы комплектования.
     *
     * От {@link #kittingCodes()} отличается одним
     * {@link #KITTING_DEVICE}: комплектование прибора под систему
     * привязано к группе «Система» маршрута, и без слота группу
     * негде отметить. В {@link #kittingCodes()} вид не входит:
     * номер ЗНП ведётся по группам маршрута датчика, а парная
     * операция у прибора — «Получение прибора для системы», а не
     * «Получение комплектации».
     */
    public static List<OperationTypeCode> groupSlotCodes() {
        return java.util.stream.Stream
                .concat(
                        kittingCodes().stream(),
                        java.util.stream.Stream.of(KITTING_DEVICE)
                )
                .toList();
    }
}