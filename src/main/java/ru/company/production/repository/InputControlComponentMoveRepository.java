package ru.company.production.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import ru.company.production.entity.InputControlComponentMove;

import java.util.List;

/**
 * Распределение количеств заявок входного контроля по направлениям.
 *
 * Перечень читают задачами: open-in-view выключен, а форма заявки
 * опирается на суммы направлений из нескольких строк, поэтому
 * запросы здесь собирают все строки одним запросом, а не через
 * коллекцию сущности.
 */
public interface InputControlComponentMoveRepository
        extends JpaRepository<InputControlComponentMove, Long> {

    /**
     * Строки распределения одной заявки в порядке внесения.
     *
     * Порядок важен: контролёр вводит количество по мере разбора
     * позиции, и порядок в перечне обязан совпадать с этим ходом,
     * а не со случаем в индексе.
     */
    @Query("""
            SELECT m
            FROM InputControlComponentMove m
            JOIN FETCH m.component
            LEFT JOIN FETCH m.createdBy
            WHERE m.component.id = :componentId
            ORDER BY m.id ASC
            """)
    List<InputControlComponentMove> findByComponentIdOrderById(Long componentId);

    /** Суммы по направлениям одной заявки: [направление, количество]. */
    @Query("""
            SELECT m.destination, SUM(m.quantity)
            FROM InputControlComponentMove m
            WHERE m.component.id = :componentId
            GROUP BY m.destination
            """)
    List<Object[]> sumByDestination(Long componentId);
}
