(() => {
    'use strict';

    /*
     * Буфер ввода номеров при инвентаризации склада.
     *
     * Сканер штрих-кодов работает как клавиатура: печатает номер и
     * отправляет Enter, поэтому поле ввода перехватывает Enter и само
     * переносит номер в буфер — иначе первый же скан отправил бы форму.
     *
     * Номера копятся в списке скрытыми полями numbers: на сервер уходит
     * весь буфер одной кнопкой «Внести на склад». Ошибочный номер
     * убирается крестиком до сохранения.
     */
    function initializeInventoryBuffer() {
        const form = document.getElementById('inventoryForm');
        const field = document.getElementById('inventoryNumberField');
        const list = document.getElementById('inventoryBuffer');
        const empty = document.getElementById('inventoryBufferEmpty');
        const count = document.getElementById('inventoryBufferCount');
        const clearButton = document.getElementById('inventoryBufferClear');
        const addButton = document.getElementById('inventoryBufferAdd');

        if (!form || !field || !list) {
            return;
        }

        function normalize(value) {
            return (value || '').replace(/\s+/g, '').trim();
        }

        function items() {
            return Array.from(
                list.querySelectorAll('.warehouse-scan-list__item')
            );
        }

        function valueOf(item) {
            const input = item.querySelector('input[name="numbers"]');

            return normalize(input ? input.value : item.textContent);
        }

        function refresh() {
            const all = items();
            const counts = new Map();

            all.forEach((item) => {
                const value = valueOf(item);

                counts.set(value, (counts.get(value) || 0) + 1);
            });

            all.forEach((item) => {
                item.classList.toggle(
                    'is-duplicate',
                    (counts.get(valueOf(item)) || 0) > 1
                );
            });

            if (count) {
                count.textContent = String(all.length);
            }

            if (empty) {
                empty.hidden = all.length > 0;
            }
        }

        function add(value) {
            const parsed = normalize(value);

            if (!parsed) {
                return;
            }

            const existing = items().find(
                (item) => valueOf(item) === parsed
            );

            if (existing) {
                existing.classList.add('is-duplicate');
                field.value = '';
                field.focus();
                return;
            }

            const item = document.createElement('li');

            item.className = 'warehouse-scan-list__item';

            const input = document.createElement('input');

            input.type = 'hidden';
            input.name = 'numbers';
            input.value = parsed;

            const label = document.createElement('span');

            label.textContent = parsed;

            const remove = document.createElement('button');

            remove.type = 'button';
            remove.className = 'warehouse-scan-list__remove';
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

        field.addEventListener('keydown', (event) => {
            if (event.key === 'Enter') {
                event.preventDefault();
                add(field.value);
            }
        });

        list.addEventListener('click', (event) => {
            const button = event.target.closest(
                '.warehouse-scan-list__remove'
            );

            if (button) {
                removeItem(button.closest('.warehouse-scan-list__item'));
            }
        });

        if (addButton) {
            addButton.addEventListener('click', () => add(field.value));
        }

        if (clearButton) {
            clearButton.addEventListener('click', () => {
                items().forEach((item) => item.remove());
                refresh();
                field.focus();
            });
        }

        refresh();
        field.focus();
    }

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', initializeInventoryBuffer);
    } else {
        initializeInventoryBuffer();
    }
})();
