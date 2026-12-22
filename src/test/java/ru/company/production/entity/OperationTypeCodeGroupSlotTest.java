package ru.company.production.entity;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Перечни видов операций и «Комплектование прибора для системы».
 *
 * Вид занимает слот группы комплектования — под группу «Система», —
 * но не является комплектовочным: номер ЗНП ведётся по группам
 * маршрута датчика, а парная операция прибора — «Получение прибора
 * для системы». Разные перечни держатся в enum, и разъезд перечней
 * означал бы либо незаполняемую группу «Система», либо лишний заказ
 * на тот же прибор.
 */
class OperationTypeCodeGroupSlotTest {

    @Test
    @DisplayName("комплектование прибора занимает слот группы")
    void deviceKittingOccupiesGroupSlot() {
        assertTrue(OperationTypeCode.groupSlotCodes()
                .contains(OperationTypeCode.KITTING_DEVICE));
    }

    @Test
    @DisplayName("комплектование прибора не комплектовочный вид")
    void deviceKittingIsNotKittingCode() {
        assertFalse(OperationTypeCode.kittingCodes()
                .contains(OperationTypeCode.KITTING_DEVICE));
    }

    @Test
    @DisplayName("комплектование прибора не поднимает второй заказ")
    void deviceKittingIsNotSerialBound() {
        assertFalse(OperationTypeCode.serialBoundCodes()
                .contains(OperationTypeCode.KITTING_DEVICE));
    }

    @Test
    @DisplayName("получение прибора не занимает слот группы")
    void deviceReceiptHasNoGroupSlot() {
        assertFalse(OperationTypeCode.groupSlotCodes()
                .contains(OperationTypeCode.DEVICE_RECEIPT));
    }

    @Test
    @DisplayName("все комплектовочные виды сохраняют слот группы")
    void everyKittingCodeKeepsGroupSlot() {
        assertTrue(OperationTypeCode.groupSlotCodes()
                .containsAll(OperationTypeCode.kittingCodes()));
    }
}