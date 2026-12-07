package ru.company.production.repository;

/**
 * Назначение позиции склада ГП: в какой заказ-наряд и в какую строку она
 * вошла.
 *
 * Реестр СГП обязан показать назначение, иначе откат выдачи кладовщик делал бы
 * вслепую: «Вошла в состав ЗП» без номера заказа не отвечает на вопрос, откуда
 * именно позицию возвращать.
 */
public interface SgpIssueDestinationView {

    Long getItemId();

    String getOrderNumber();

    Integer getItemPosition();
}
