package ru.company.production.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import ru.company.production.entity.OneCMoveTask;

import java.util.List;

/**
 * История формирования перемещений в 1С.
 *
 * Читается по заявке: экран входного контроля показывает, что уже
 * оформляли и в каком статусе осталось, вместо того чтобы заново
 * собирать распределение.
 */
public interface OneCMoveTaskRepository
        extends JpaRepository<OneCMoveTask, Long> {

    /** Задачи одной заявки, свежие сверху. */
    @Query("""
            SELECT t
            FROM OneCMoveTask t
            JOIN FETCH t.component
            WHERE t.component.id = :componentId
            ORDER BY t.id DESC
            """)
    List<OneCMoveTask> findByComponentId(Long componentId);

    /** Задачи в статусе формулировки, ждут подтверждения и ещё не скрыты. */
    @Query("""
            SELECT t
            FROM OneCMoveTask t
            JOIN FETCH t.component
            WHERE t.status IN ('FORMED', 'COPIED')
            ORDER BY t.id DESC
            """)
    List<OneCMoveTask> findPending();

    /** Одна задача со всеми связанными сущностями для перечня. */
    @Query("""
            SELECT t
            FROM OneCMoveTask t
            JOIN FETCH t.component
            LEFT JOIN FETCH t.createdBy
            WHERE t.id = :id
            """)
    java.util.Optional<OneCMoveTask> findDetailed(Long id);
}
