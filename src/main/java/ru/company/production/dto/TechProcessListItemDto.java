package ru.company.production.dto;

import ru.company.production.entity.ProductType;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Строка списка техпроцессов на главной странице раздела.
 *
 * В отличие от {@link ru.company.production.repository.TechProcessListItemView},
 * где строка — это пара «техпроцесс — изделие», маршрут показан один
 * раз, а все привязанные к нему изделия перечислены подписями.
 * Технолог видит сначала номер маршрута и его объём (число операций),
 * и только затем — для каких изделий он годится.
 *
 * Наборы идентификаторов изделий и классов датчиков держат отдельно
 * от подписей: фильтру «вид → класс → классификатор» нужны значения
 * для сравнения, а подписи — только для показа в строке.
 *
 * @param id             идентификатор техпроцесса
 * @param code           код маршрута (ТП-NNN)
 * @param operationCount число операций в маршруте
 * @param classifiers    подписки привязанных изделий в порядке кода
 * @param productTypes   виды изделий маршрута: один маршрут может
 *                       выпускать и ячейку, и датчик, поэтому типов
 *                       несколько. Нужны для фильтра по типу
 * @param classifierIds  идентификаторы привязанных изделий
 * @param sensorClassIds классы датчиков привязанных изделий
 */
public record TechProcessListItemDto(
        Long id,
        String code,
        long operationCount,
        List<String> classifiers,
        Set<ProductType> productTypes,
        Set<Long> classifierIds,
        Set<Long> sensorClassIds
) {

    /**
     * Попадает ли маршрут в выборку указанных фильтров.
     *
     * Фильтры накопительные: пустое значение поля не сужает выборку.
     * Изделие считается подходящим, если совпали все заданные
     * признаки, — поэтому выбор класса не показывает маршруты
     * ячеек и приборов, а выбор изделия оставляет только его.
     */
    public boolean matches(
            ProductType type,
            Long sensorClassId,
            Long classifierId
    ) {
        if (type != null && !productTypes.contains(type)) {
            return false;
        }

        if (sensorClassId != null
                && !sensorClassIds.contains(sensorClassId)) {
            return false;
        }

        return classifierId == null || classifierIds.contains(classifierId);
    }

    /**
     * Попадает ли маршрут в выборку указанного типа.
     */
    public boolean hasType(ProductType type) {
        return type != null && productTypes.contains(type);
    }
}
