package ru.company.production.service;

import ru.company.production.entity.ProductClassifier;
import ru.company.production.entity.ProductSerial;
import ru.company.production.entity.ProductType;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * Область нумерации серийных номеров.
 *
 * Ряд номеров привязан не к типу изделия:
 *
 *   прибор, ячейка — ряд своего классификатора,
 *       888800122 → 888800123;
 *   датчик — ряд рода (sensor_catalog), сквозный между классификаторами
 *       рода: 119200111 (код 1192) → 119400112 (код 1194);
 *   система с прибором — ряд прибора (V107): серия системы есть
 *       серия прибора, поэтому областью служит сам прибор и две
 *       системы на один прибор невозможны уже в уникальном ключе;
 *   система без прибора — ряд своего классификатора, как прибор и
 *       ячейка: донора серии нет, и счётчик max+1 корректен.
 *
 * То же правило в БД реализовано сгенерированным столбцом
 * product_serials.numbering_key (миграции V27, V107), поэтому формула
 * здесь обязана совпадать с формулой в SQL. Держим её в одном месте:
 * и выдача номера заказом, и приход склада считают область отсюда.
 */
public final class SerialNumbering {

    /** Префикс области «классификатор». */
    private static final String CLASSIFIER_PREFIX = "C";

    /** Префикс области «род датчика». */
    private static final String SENSOR_KIND_PREFIX = "S";

    /** Префикс области «прибор — донор серии системы» (V107). */
    private static final String DEVICE_PREFIX = "D";

    /** Верхняя граница пятизначной серии (chk_product_serial_range). */
    public static final int MAX_SERIAL = 99999;

    private SerialNumbering() {
    }

    /**
     * Ключ области нумерации классификатора.
     *
     * Для датчика без заполненного рода род нечем отличить один ряд от
     * другого, поэтому область откатывается к классификатору — ровно
     * как делает CASE в определении столбца.
     *
     * Систему с прибором этот метод не описывает: её область задаёт
     * экземпляр прибора, а не классификатор, — для неё служит
     * {@link #systemKeyOf}.
     */
    public static String keyFor(ProductClassifier classifier) {
        if (classifier == null) {
            return null;
        }

        if (classifier.getProductType() == ProductType.SENSOR
                && classifier.getSensorCatalog() != null
                && classifier.getSensorCatalog().getId() != null) {

            return SENSOR_KIND_PREFIX + classifier.getSensorCatalog().getId();
        }

        return CLASSIFIER_PREFIX + classifier.getId();
    }

    /**
     * Ключ области системы, собранной с прибором (V107).
     *
     * Область «D<прибор>» содержит ровно одну серию — серию прибора,
     * — поэтому уникальный ключ (numbering_key, serial) отклоняет
     * вторую систему на тот же прибор нарушением целостности, а не
     * текстом ошибки на форме.
     *
     * null — система без прибора: её ряд остаётся рядом
     * классификатора.
     */
    public static String systemKeyOf(ProductSerial device) {
        if (device == null || device.getId() == null) {
            return null;
        }

        return DEVICE_PREFIX + device.getId();
    }

    /**
     * Выдаётся ли номер изделия заранее — на позиции заказа
     * покупателя (V45).
     *
     * Системе номер не резервируют: он складывается из серии прибора,
     * который станет известен только на операции привязки. Резерв же
     * выдал бы первый свободный ряд и занял бы серию, под которую
     * система не попадёт, — номер висел бы мёртвым (см. V107).
     *
     * Признак держится здесь, а не проверяется в каждом создателе
     * номеров: предвыдачу считают три места (резерв позиции, выпуск
     * заказа, стартовый экран), и расхождение в одном из них вернуло
     * бы системе лишний серийник.
     */
    public static boolean isPreIssued(ProductType type) {
        return type != ProductType.SYSTEM;
    }

    /**
     * Сколько экземпляров изделия даёт заявленное количество.
     *
     * Количество в заказе покупателя дробное (единицы измерения
     * различаются), а экземпляр — он же серийный номер — всегда целый:
     * дробное значение округляется вверх, минимум один экземпляр.
     *
     * Расчёт живёт здесь, а не в сервисе заказов, потому что число
     * строк выпуска и число заранее выданных серийников обязаны
     * считаться одинаково: иначе у позиции появится номер без строки
     * выпуска либо строка без номера.
     */
    public static int instancesOf(BigDecimal quantity) {
        if (quantity == null || quantity.signum() <= 0) {
            return 1;
        }

        return quantity.setScale(0, RoundingMode.CEILING).intValueExact();
    }
}