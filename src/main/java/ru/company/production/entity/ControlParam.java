package ru.company.production.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.util.ArrayList;
import java.util.List;

/**
 * Справочник контролируемых параметров.
 * Пример: «Трубка», «Проволока», «Номер ячейки».
 */
@Entity
@Table(
        name = "control_params",
        uniqueConstraints = @UniqueConstraint(
                name = "uk_control_params_name",
                columnNames = "name"
        )
)
@Getter
@Setter
@NoArgsConstructor
public class ControlParam {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 255)
    private String name;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private ControlParamType type = ControlParamType.LIST;

    /*
     * Тип изделия, которое параметр привязывает к экземпляру
     * (миграция V105).
     *
     * Заполнено только у параметра типа SERIAL_BINDING и отвечает на
     * вопрос «ЧТО вносит исполнитель»: датчик, прибор или ячейку.
     * Сверка введённого номера идёт именно с этим типом, поэтому
     * колонка держится отдельно от type: тип говорит о режиме
     * заполнения, а тип изделия — о содержательной стороне
     * требования.
     *
     * Значение выбирает технолог в справочнике, а не выводит сервис
     * из наименования: привязка меняет состав изделия, и неверно
     * определённый тип привязал бы в систему ячейку вместо датчика.
     */
    @Enumerated(EnumType.STRING)
    @Column(name = "binding_product_type", length = 20)
    private ProductType bindingProductType;

    @OneToMany(
            mappedBy = "controlParam",
            fetch = FetchType.LAZY,
            orphanRemoval = true,
            cascade = CascadeType.ALL
    )
    private List<ControlParamValue> values = new ArrayList<>();

    /*
     * Параметр «про ячейку» — значение берут не из вариантов
     * справочника, а из состава изделия: список входящих в датчик
     * ячеек. Признак — слово «ячейка» в наименовании, поэтому
     * отдельного типа в справочнике нет: технолог получает нужный
     * режим, просто назвав параметр «Внесение номера ячейки».
     *
     * Режим ячейки важнее типа: параметр мог быть создан и как
     * «поле ввода», но раз он про ячейку — значение выбирают из
     * состава изделия, а не вписывают наугад.
     *
     * Проверка по подстроке, а не по полному совпадению: параметры
     * называют «Внесение номера ячейки», «Проверка ячейки» и т. п.,
     * и все они значат одно и то же.
     */
    @Transient
    public boolean isCellMode() {
        return name != null
                && name.toLowerCase().contains("ячейк");
    }

    /**
     * Параметр привязки — исполнитель вводит серийный номер, и номер
     * входит в изделие (тип SERIAL_BINDING, V105).
     *
     * Режим определён ЯВНО типом, а не словом в наименовании, как у
     * режима ячейки выше: привязка переписывает состав изделия, и
     * здесь цена эвристики — чужой серийник внутри изделия.
     *
     * Признак держит и обязательность сверки с составом классификатора
     * (system_components): без типа привязки сервис не знал бы, что
     * требовать от введённого номера.
     */
    @Transient
    public boolean isBindingMode() {
        return type == ControlParamType.SERIAL_BINDING;
    }

    /**
     * Параметр «Файлы» (V124): исполнитель вносит файлы, а не
     * значение. Требование задаётся в операции — адрес папки и
     * количество файлов
     * ({@link TechProcessOperationControlParam#getFileFolderPath()},
     * {@link TechProcessOperationControlParam#getFileCount()}),
     * потому что у разных операций и разные папки с разным числом
     * документов.
     */
    @Transient
    public boolean isFileMode() {
        return type == ControlParamType.FILES;
    }

    /**
     * Требуемый тип привязываемого изделия; null — параметр не
     * привязка.
     *
     * Нужен форме, чтобы подписать поле («Номер прибора» / «Номер
     * датчика») и отсечь номер чужого типа до записи в состав.
     */
    @Transient
    public String getBindingTypeName() {
        return bindingProductType == null
                ? null
                : bindingProductType.getDisplayName();
    }

    public void addValue(ControlParamValue value) {
        values.add(value);
        value.setControlParam(this);
    }

    public void removeValue(ControlParamValue value) {
        values.remove(value);
        value.setControlParam(null);
    }
}
