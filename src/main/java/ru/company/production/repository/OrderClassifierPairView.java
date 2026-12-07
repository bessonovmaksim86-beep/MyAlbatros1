package ru.company.production.repository;

/**
 * Пара «заказ покупателя → изделие его строки».
 *
 * Нужна очередью выдачи со СГП: по этой карте заказ получает число
 * доступных позиций как сумму свободных позиций по своим изделиям.
 */
public interface OrderClassifierPairView {

    Long getOrderId();

    Long getClassifierId();
}
