package ru.company.production.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * Группа комплектования техпроцесса (слот 1..10).
 *
 * Операции комплектования ссылаются на слот группы через
 * {@code TechProcessOperation.kittingGroupSlot}. Название группы и
 * название изделия используются при парсинге выгрузки 1С: система
 * сверяет их с наименованием ЗНП и подбирает изделие для привязки.
 */
@Entity
@Table(
        name = "tech_process_kitting_groups",
        uniqueConstraints = @UniqueConstraint(
                name = "uk_tech_process_kitting_group_slot",
                columnNames = {"tech_process_id", "slot"}
        )
)
@Getter
@Setter
@NoArgsConstructor
public class TechProcessKittingGroup {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(
            fetch = FetchType.LAZY,
            optional = false
    )
    @JoinColumn(
            name = "tech_process_id",
            nullable = false,
            foreignKey = @ForeignKey(
                    name = "fk_tech_process_kitting_group_process"
            )
    )
    private TechProcess techProcess;

    /*
     * Номер слота группы: 1..10.
     */
    @Column(nullable = false)
    private Integer slot;

    /*
     * Название группы комплектования, вводит технолог.
     */
    @Column(length = 255)
    private String name;

    /*
     * Название изделия для автоматической привязки к ЗНП.
     */
    @Column(name = "item_name", length = 255)
    private String itemName;
}