package ru.company.production.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

@Getter
@Setter
@NoArgsConstructor
public class TechProcessForm {

    private Long id;

    @NotBlank(message = "Укажите код техпроцесса")
    @Size(max = 50, message = "Не более 50 символов")
    private String code;

    @NotNull(message = "Выберите изделие классификатора")
    private Long productClassifierId;

    @Size(max = 2000, message = "Не более 2000 символов")
    private String note;

    @Valid
    private List<TechProcessOperationForm> operations =
            new ArrayList<>();

    /*
     * Группы комплектования маршрута: слот (1..10), название
     * группы и название изделия для автоматической привязки ЗНП.
     * Форму несут все десять слотов, но при сохранении учитываются
     * только те, что заняты операциями.
     */
    @Valid
    private List<KittingGroupForm> kittingGroups =
            defaultKittingGroups();

    /*
     * Слот группы, чей ЗНП включает головной датчик
     * (радиокнопка «Основной датчик», одна на весь маршрут).
     */
    private Integer mainSensorGroupSlot;

    /*
     * Слот группы, отмеченной «Система» (радиокнопка «Система»,
     * одна на весь маршрут). По названию изделия этой группы
     * сверяют головное название ЗНП, в который входит прибор.
     */
    private Integer mainSystemGroupSlot;

    private Long version;

    /*
     * Визуальная схема маршрута (JSON редактора блок-схемы):
     * координаты блоков, маршруты и цвета стрелок. Необязательна:
     * у маршрутов без схемы остаётся пустой.
     */
    private String layoutJson;

    /*
     * Десять слотов групп комплектования — столько, сколько
     * позволяет выпадающий список операции. Строки есть всегда,
     * чтобы форма и её проверка не зависели от того, какие слоты
     * заняты операциями.
     */
    private static List<KittingGroupForm> defaultKittingGroups() {
        List<KittingGroupForm> groups = new ArrayList<>();
        for (int slot = 1; slot <= 10; slot++) {
            KittingGroupForm group = new KittingGroupForm();
            group.setSlot(slot);
            groups.add(group);
        }
        return groups;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    public static class TechProcessOperationForm {

        @NotNull(message = "Выберите операцию")
        private Long operationId;

        @NotNull(message = "Укажите трудоёмкость")
        @DecimalMin(
                value = "0.001",
                message = "Трудоёмкость должна быть больше нуля"
        )
        @Digits(
                integer = 7,
                fraction = 3,
                message = "Трудоёмкость: не более 7 цифр и 3 после запятой"
        )
        private BigDecimal laborHours;

        @NotNull(message = "Укажите машиновремя")
        @DecimalMin(
                value = "0.001",
                message = "Машиновремя должно быть больше нуля"
        )
        @Digits(
                integer = 7,
                fraction = 3,
                message = "Машиновремя: не более 7 цифр и 3 после запятой"
        )
        private BigDecimal machineHours;

        @NotNull(message = "Укажите ограничение в день")
        @Min(value = 1, message = "Ограничение должно быть не меньше 1")
        private Integer dailyLimit;

        /*
         * Описание выполнения операции в данном маршруте.
         */
        @Size(max = 2000, message = "Не более 2000 символов")
        private String note;

        /*
         * Слот группы комплектования (1..10). Обязателен у
         * операций комплектования и у парных им операций
         * получения комплектации; проверяет сервис, потому что
         * для прочих видов операций слот не заполняется.
         */
        @Min(value = 1, message = "Номер группы — от 1 до 10")
        private Integer kittingGroupSlot;

        /*
         * Рабочие места, на которых выполняется операция.
         * Операция может быть распределена между несколькими РМ.
         */
        @NotEmpty(message = "Выберите хотя бы одно рабочее место")
        private List<Long> workPlaceIds = new ArrayList<>();

        /*
         * Идентификаторы операций, которые должны быть выполнены
         * раньше данной (предшественники в графе зависимостей).
         */
        private List<Long> predecessorOperationIds =
                new ArrayList<>();

        /*
         * Контролируемые параметры операции. Вид и значение выбирают
         * из справочника технолога «Контролируемые параметры».
         */
        @Valid
        private List<ControlParamRow> controlParams =
                new ArrayList<>();
    }

    @Getter
    @Setter
    @NoArgsConstructor
    public static class KittingGroupForm {

        /*
         * Номер слота группы (1..10). Слот — это то, что видит
         * технолог в выпадающем списке операции комплектования;
         * цифра не является названием.
         */
        @NotNull(message = "Не указан номер группы")
        @Min(value = 1, message = "Номер группы — от 1 до 10")
        private Integer slot;

        /*
         * Название группы комплектования, вводит технолог.
         * Может оставаться пустым — тогда группа пока не
         * участвует в сопоставлении при парсинге выгрузки.
         */
        @Size(max = 255, message = "Не более 255 символов")
        private String name;

        /*
         * Название изделия для автоматической привязки к ЗНП:
         * сверяется с наименованием ЗНП в выгрузке 1С.
         */
        @Size(max = 255, message = "Не более 255 символов")
        private String itemName;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    public static class ControlParamRow {

        /*
         * Вид параметра («Внесение типа трубки»).
         */
        @NotNull(message = "Выберите контролируемый параметр")
        private Long controlParamId;

        /*
         * Значение параметра («1 слойная 14мм»).
         *
         * Заполнено только у параметра типа LIST. У TEXT_INPUT
         * варианта в справочнике нет, и значение приходит в textValue,
         * поэтому поле обязательным быть не может — это проверяет
         * сервис по типу параметра.
         */
        private Long controlParamValueId;

        /*
         * Значение параметра со свободным вводом («А-15»).
         *
         * Заполнено только у параметра типа TEXT_INPUT.
         */
        @Size(
                max = 255,
                message = "Значение параметра не должно превышать "
                        + "255 символов"
        )
        private String textValue;

        /*
         * Идентификатор ячейки — для режима «входящие ячейки»:
         * когда в названии параметра есть слово «ячейка», значение
         * выбирают из классификатора входящих ячеек датчика.
         */
        private Long cellClassifierId;

        /*
         * Адрес папки — для параметра типа FILES (V124). Технолог
         * указывает, куда исполнитель скидывает файлы; приложение
         * создаёт в этой папке подпапку с номером изделия.
         */
        @Size(
                max = 1024,
                message = "Адрес папки не должен превышать 1024 символа"
        )
        private String fileFolderPath;

        /*
         * Количество файлов — для параметра типа FILES (V124):
         * сколько файлов должно лежать в папке изделия.
         */
        private Integer fileCount;

        /*
         * Отметка «обязательное поле».
         */
        private boolean mandatory;
    }
}