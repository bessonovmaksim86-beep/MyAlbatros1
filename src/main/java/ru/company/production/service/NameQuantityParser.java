package ru.company.production.service;

import java.util.regex.Pattern;

/**
 * Количество изделий из наименования позиции заказа.
 *
 * У многоточечных датчиков число ячеек не задано справочником: оно
 * перечислено в тексте заказа —
 * «Измеритель температуры многоточечный ДТМ3-10-1-16,00-… (расстояние
 * до точек измерения: 0,8; 1,8; …; 15,8)». Технолог указывает в составе
 * изделия фразу, после которой идёт перечисление, и разделитель
 * элементов (V130); метод считает элементы этого перечисления.
 *
 * Ноль означает «посчитать не удалось»: фразы в наименовании нет,
 * настройки нет или перечисление пусто. Вызывающий код трактует ноль
 * как «граница не задана» и работает по привычной границе состава, —
 * раздел не имеет права отказать складу из-за неточного текста.
 */
public final class NameQuantityParser {

    private NameQuantityParser() {
    }

    /**
     * Число элементов перечисления после фразы.
     *
     * Фраза ищется без учёта регистра: технолог набивает её по памяти
     * и регистр слов в наименовании не совпадает. Перечисление
     * ограничивается закрывающей скобкой — после неё в наименовании
     * идут другие параметры изделия, и считать их ячееками значило бы
     * завысить количество.
     *
     * Элементом считается непустой фрагмент с цифрой: в перечислении
     * живут расстояния («0,8»), а пустые фрагменты и прочий мусор
     * после последнего разделителя число ячеек не увеличивают.
     */
    public static long count(String fullName, String phrase, String separator) {

        if (fullName == null || fullName.isBlank()
                || phrase == null || phrase.isBlank()
                || separator == null || separator.isBlank()) {
            return 0L;
        }

        String lowerName = fullName.toLowerCase();
        String lowerPhrase = phrase.trim().toLowerCase();

        int at = lowerName.indexOf(lowerPhrase);

        if (at < 0) {
            return 0L;
        }

        String tail = fullName.substring(at + phrase.trim().length());

        /*
         * Перечисление закрывается скобкой: «(расстояние до точек
         * измерения: 0,8; 1,8)». Всё, что после неё, — параметры
         * изделия, а не ячейки.
         */
        int closing = tail.indexOf(')');

        if (closing >= 0) {
            tail = tail.substring(0, closing);
        }

        long count = 0L;

        for (String part : tail.split(Pattern.quote(separator.trim()))) {

            String item = part.trim();

            if (!item.isEmpty() && item.chars().anyMatch(Character::isDigit)) {
                count++;
            }
        }

        return count;
    }
}