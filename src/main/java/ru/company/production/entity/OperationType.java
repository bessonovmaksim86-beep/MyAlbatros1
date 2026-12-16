package ru.company.production.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Entity
@Table(
        name = "operation_types",
        uniqueConstraints = {
                @UniqueConstraint(
                        name = "uk_operation_type_code",
                        columnNames = "code"
                ),
                @UniqueConstraint(
                        name = "uk_operation_type_name",
                        columnNames = "name"
                )
        }
)
@Getter
@Setter
@NoArgsConstructor
public class OperationType {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 40)
    private String code;

    @Column(nullable = false, length = 255)
    private String name;

    /*
     * Описание типа операции для отображения в подсказках.
     */
    @Column(length = 2000)
    private String description;

    @Column(nullable = false)
    private boolean active = true;

    public String getDisplayName() {
        return name;
    }
}