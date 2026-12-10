package ru.company.production.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import ru.company.production.entity.OneCSetting;

import java.util.List;

/**
 * Настройки документа перемещения в 1С.
 *
 * Значения хранятся парами ключ-значение, поэтому набор читается
 * целиком и разбирается в сервисе: экрану нужны все реквизиты
 * сразу, и по одному ключу ходить незачем.
 */
public interface OneCSettingRepository extends JpaRepository<OneCSetting, String> {

    /** Все настройки в порядке, в котором их внесли. */
    @Query("SELECT s FROM OneCSetting s ORDER BY s.key ASC")
    List<OneCSetting> findAllOrdered();

    /** Одна настройка по ключу; пусто — ключа в таблице нет. */
    java.util.Optional<OneCSetting> findByKey(String key);

    /**
     * Записать значение ключа без проверки существования строки.
     *
     * Настройки формы сохраняются пачкой, и часть из них может
     * отсутствовать в таблице (новый ключ). UPDATE «по ключу» не
     * найдёт строку, поэтому новую заводит сервис через
     * {@code save}, а этот запрос обновляет уже существующую.
     */
    @Modifying
    @Query("""
            UPDATE OneCSetting s
            SET s.value = :value, s.updatedAt = CURRENT_TIMESTAMP
            WHERE s.key = :key
            """)
    int updateValue(String key, String value);
}
