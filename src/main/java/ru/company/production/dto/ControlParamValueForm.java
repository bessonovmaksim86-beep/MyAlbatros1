package ru.company.production.dto;

import lombok.Getter;
import lombok.Setter;
import org.springframework.web.multipart.MultipartFile;

import java.util.ArrayList;
import java.util.List;

/**
 * Значение контролируемого параметра, отправленное исполнителем.
 *
 * Идентификатор — строка КП в маршруте
 * ({@code TechProcessOperationControlParam.id}): по нему сервис
 * находит вид, обязательность и режим. Из полей заполняется ровно
 * то, которое соответствует режиму параметра:
 *
 *   LIST — valueId (идентификатор варианта справочника),
 *   TEXT — text (свободный ввод),
 *   CELL — confirmed (подтверждение соответствия классификатора),
 *   FILES — files (выбранные исполнителем файлы, ровно столько,
 *           сколько требует технолог).
 */
@Getter
@Setter
public class ControlParamValueForm {

    private Long paramId;
    private Long valueId;
    private String text;

    /*
     * Файлы параметра типа FILES (V124). Список пополняется
     * шаблоном через поле с multiple; у остальных режимов пуст.
     */
    private List<MultipartFile> files = new ArrayList<>();
}
