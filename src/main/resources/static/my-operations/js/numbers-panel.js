/*
 * Панель «Ввести номера» в «Моих операциях».
 *
 * Скрипт отвечает только за перечень: добавление номера, его удаление и
 * подсветку номера, которого нет среди закреплённых за человеком работ.
 * Вердикт по номеру считает сервер — право проведения и зависимость
 * маршрута держит сервис, и клиентская проверка разошлась бы с ним при
 * первой же правке маршрута.
 *
 * Сканер работает как клавиатура — печатает номер и отправляет Enter,
 * поэтому Enter перехватывается здесь: отправка формы на каждом номере
 * закрывала бы весь перечень вместо одной строки.
 */
(() => {
    'use strict';

    /*
     * Длина полного номера изделия: код классификатора и пятизначная
     * серия. Столько же цифр сервер выделяет из строки, поэтому разбор
     * здесь и там совпадает.
     */
    const FULL_NUMBER_LENGTH = 9;

    function initialize() {
        const toggle = document.getElementById('numbersPanelToggle');
        const panel = document.getElementById('numbersPanel');
        const form = document.getElementById('numbersForm');
        const field = document.getElementById('numbersField');
        const addButton = document.getElementById('numbersAdd');
        const list = document.getElementById('numbersList');
        const empty = document.getElementById('numbersEmpty');
        const counter = document.getElementById('numbersCount');
        const clearButton = document.getElementById('numbersClear');

        if (!form || !field || !list) {
            return;
        }

        /*
         * Номера, закреплённые за этим человеком: приходят строкой из
         * модели вместе с собранной половиной списка.
         */
        const known = new Set(
            (list.dataset.known || '')
                .split(',')
                .map((value) => value.trim())
                .filter(Boolean)
        );

        function normalize(value) {
            const cleaned = (value || '').trim();
            const digits = cleaned.replace(/\D/g, '');

            return digits.length === FULL_NUMBER_LENGTH ? digits : cleaned;
        }

        function items() {
            return Array.from(
                list.querySelectorAll('.numbers-panel__item')
            );
        }

        function valueOf(item) {
            const input = item.querySelector('input[name="numbers"]');

            return (input ? input.value : item.textContent).trim();
        }

        /*
         * Подсветка только тому, что ещё не проверено: строки с
         * вердиктом сервера красить заново нельзя — зелёная работа
         * покрасилась бы в красный по чужому признаку.
         */
        function refresh() {
            items().forEach((item) => {
                if (item.classList.contains('is-ok')
                        || item.classList.contains('is-error')) {
                    return;
                }

                item.classList.toggle(
                    'is-unassigned',
                    !known.has(valueOf(item))
                );
            });

            if (counter) {
                counter.textContent =
                    'Введено номеров: ' + items().length;
            }

            if (empty) {
                empty.hidden = items().length > 0;
            }
        }

        function add(value) {
            const parsed = normalize(value);

            if (!parsed) {
                return;
            }

            const item = document.createElement('li');

            item.className = 'numbers-panel__item';

            const input = document.createElement('input');

            input.type = 'hidden';
            input.name = 'numbers';
            input.value = parsed;

            const label = document.createElement('span');

            label.className = 'numbers-panel__number';
            label.textContent = parsed;

            const remove = document.createElement('button');

            remove.type = 'button';
            remove.className = 'numbers-panel__remove';
            remove.setAttribute('aria-label', 'Убрать номер');
            remove.innerHTML = '&times;';

            item.appendChild(input);
            item.appendChild(label);
            item.appendChild(remove);

            list.appendChild(item);

            field.value = '';
            refresh();
            field.focus();
        }

        function removeItem(item) {
            item.remove();
            refresh();
            field.focus();
        }

        /*
         * Кнопка в шапке страницы открывает и закрывает панель.
         *
         * Открытая сервером панель (её состояние держит адрес) остаётся
         * открытой: сворачивание по той же кнопке — обычное поведение,
         * а не смена режима.
         */
        if (toggle && panel) {
            toggle.addEventListener('click', () => {
                panel.hidden = !panel.hidden;

                if (!panel.hidden) {
                    field.focus();
                }
            });
        }

        field.addEventListener('keydown', (event) => {
            if (event.key === 'Enter') {
                /*
                 * Без preventDefault первый же Enter отправил бы форму:
                 * проверялся бы один номер вместо всего перечня.
                 */
                event.preventDefault();
                add(field.value);
            }
        });

        if (addButton) {
            addButton.addEventListener('click', () => add(field.value));
        }

        list.addEventListener('click', (event) => {
            const button = event.target.closest('.numbers-panel__remove');

            if (button) {
                removeItem(button.closest('.numbers-panel__item'));
            }
        });

        if (clearButton) {
            clearButton.addEventListener('click', () => {
                items().forEach((item) => item.remove());
                refresh();
                field.focus();
            });
        }

        /*
         * Номера, вернувшиеся с сервером, уже в разметке: их надо
         * посчитать и подсветить, иначе счётчик молчал бы о перечне,
         * который человек внёс до нажатия «Проверить».
         */
        refresh();
    }

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', initialize);
    } else {
        initialize();
    }
})();