package ru.company.production.dto;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

/**
 * Данные визуального редактора схемы техпроцесса.
 *
 * Приходит с полотна редактора и разбирается в
 * {@code TechProcessEditorService#toForm}: операции маршрута
 * превращаются в строки {@link TechProcessForm}, а координаты
 * блоков и маршруты стрелок — в JSON схемы ({@code layoutJson}).
 *
 * Связи между операциями (предшественники) редактор ведёт сам:
 * стрелка «от операции к операции» превращается в идентификатор
 * операции-предшественника у той операции, куда стрелка входит.
 * Отдельного поля «связи» в форме нет.
 */
@Getter
@Setter
@NoArgsConstructor
public class TechProcessEditorPayload {

    private Long processId;

    private String code;

    private Long productClassifierId;

    private String note;

    private Long version;

    /*
     * Сохранить изменения как новый техпроцесс, а не править
     * существующий. Редактор выставляет флаг, когда технолог
     * согласился с предложением: маршрут занят заказами, а состав
     * или связи изменены.
     */
    private boolean createNew;

    private List<OperationRow> operations = new ArrayList<>();

    private Layout layout = new Layout();

    private List<KittingGroupRow> kittingGroups = new ArrayList<>();

    private Integer mainSensorGroupSlot;

    private Integer mainSystemGroupSlot;

    /**
     * Блок операции на полотне.
     */
    @Getter
    @Setter
    @NoArgsConstructor
    public static class OperationRow {

        private Long operationId;

        private BigDecimal laborHours;

        private BigDecimal machineHours;

        private Integer dailyLimit;

        private String note;

        private Integer kittingGroupSlot;

        private List<Long> workPlaceIds = new ArrayList<>();

        /*
         * Операции, которые должны быть выполнены раньше данной:
         * им соответствуют входящие в блок стрелки.
         */
        private List<Long> predecessorOperationIds = new ArrayList<>();

        private List<ControlParamRow> controlParams = new ArrayList<>();
    }

    /**
     * Контролируемый параметр операции.
     */
    @Getter
    @Setter
    @NoArgsConstructor
    public static class ControlParamRow {

        private Long controlParamId;

        private Long controlParamValueId;

        private String textValue;

        private Long cellClassifierId;

        private String fileFolderPath;

        private Integer fileCount;

        private boolean mandatory;
    }

    /**
     * Слой полотна: координаты блоков и маршруты стрелок.
     */
    @Getter
    @Setter
    @NoArgsConstructor
    public static class Layout {

        /*
         * «operationId → {x, y}». Редактор кладёт сюда позицию
         * каждого блока; блоки без записи расставляются самими.
         */
        private List<NodePosition> nodes = new ArrayList<>();

        private List<Edge> edges = new ArrayList<>();
    }

    @Getter
    @Setter
    @NoArgsConstructor
    public static class NodePosition {

        private Long operationId;

        private Double x;

        private Double y;
    }

    /**
     * Стрелка от одной операции к другой.
     *
     * {@code points} — ортогональный маршрут: стартовая точка на
     * грани источника, изломы и точка на грани приёмника. Точки
     * тянутся технологом вручную, поэтому сохраняются как есть.
     */
    @Getter
    @Setter
    @NoArgsConstructor
    public static class Edge {

        private Long from;

        private Long to;

        private String color;

        private List<List<Double>> points = new ArrayList<>();
    }

    /**
     * Группа комплектования: слот, название группы и название
     * изделия для привязки к ЗНП.
     */
    @Getter
    @Setter
    @NoArgsConstructor
    public static class KittingGroupRow {

        private Integer slot;

        private String name;

        private String itemName;
    }
}