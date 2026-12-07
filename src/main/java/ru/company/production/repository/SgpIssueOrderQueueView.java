package ru.company.production.repository;

import ru.company.production.entity.CustomerOrderStatus;

import java.time.LocalDate;

/**
 * Заказ покупателя из очереди выдачи со склада ГП.
 *
 * В очередь попадает только заказ, в строках которого есть изделие,
 * лежащее на СГП свободной позицией: показывать заказ, куда выдать
 * нечего, значило бы заставлять кладовщика открывать пустой экран.
 */
public interface SgpIssueOrderQueueView {

    Long getId();

    String getNumber();

    LocalDate getDueDate();

    String getCustomerName();

    CustomerOrderStatus getStatus();
}
