package ru.company.production.dto;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * Элемент сохранённого меню, приходящий из конструктора (JSON).
 */
@Getter
@Setter
@NoArgsConstructor
public class MenuSaveItem {

    private String key;

    private String group;
}
