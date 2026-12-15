package ru.company.production.dto;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.mock.web.MockMultipartHttpServletRequest;
import org.springframework.web.bind.ServletRequestDataBinder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Сборка формы проведения из multipart-запроса.
 *
 * Форма отправки файлов (V124) делает форму проведения multipart:
 * исполнитель выбирает файлы в строке параметра «Файлы», и Spring
 * обязан собрать их в {@code values[i].files}. Привязка идёт по
 * имени поля с индексом строки, поэтому проверяется ровно то, что
 * отправляет шаблон complete.html: имена {@code values[0].paramId}
 * и {@code values[0].files}.
 */
class ControlParamCompletionFormBindingTest {

    @Test
    @DisplayName("Файлы строки параметра попадают в форму проведения")
    void filesAreBoundToTheRowOfTheForm() {

        MockMultipartHttpServletRequest request =
                new MockMultipartHttpServletRequest();

        request.setParameter("values[0].paramId", "41");

        request.addFile(new MockMultipartFile(
                "values[0].files", "protocol-1.pdf",
                "application/pdf", "один".getBytes()));

        request.addFile(new MockMultipartFile(
                "values[0].files", "protocol-2.pdf",
                "application/pdf", "два".getBytes()));

        ControlParamCompletionForm form = new ControlParamCompletionForm();

        ServletRequestDataBinder binder =
                new ServletRequestDataBinder(form);
        binder.bind(request);

        assertEquals(1, form.getValues().size());
        assertEquals(41L, form.getValues().get(0).getParamId());

        assertNotNull(form.getValues().get(0).getFiles());
        assertEquals(2, form.getValues().get(0).getFiles().size(),
                "оба выбранных файла обязаны дойти до сервиса");
    }

    @Test
    @DisplayName("Без файлов список остаётся пустым")
    void emptyFilesStayEmpty() {

        MockMultipartHttpServletRequest request =
                new MockMultipartHttpServletRequest();

        request.setParameter("values[0].paramId", "41");
        request.setParameter("values[0].text", "121200022");

        ControlParamCompletionForm form = new ControlParamCompletionForm();

        new ServletRequestDataBinder(form).bind(request);

        assertEquals(1, form.getValues().size());
        assertEquals("121200022", form.getValues().get(0).getText());
        assertEquals(0, form.getValues().get(0).getFiles().size());
    }
}