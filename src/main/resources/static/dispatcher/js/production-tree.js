/**
 * Раскрытие древовидного списка заказов на производство.
 *
 * Все строки рендерит сервер и порядок их задаёт тоже сервер (обход в
 * глубину), поэтому скрипту остаётся одно — скрывать и показывать
 * ветви. Сортировкой и сборкой иерархии он не занимается: дублировать
 * на клиенте то, что уже посчитано в ProductionOrderListInterceptor,
 * значило бы иметь два источника правды о дереве.
 *
 * Связь «родитель → ребёнок» читается из data-атрибутов строки по
 * ИДЕНТИФИКАТОРУ заказа: номер вводит диспетчер, и два заказа могут
 * получить одинаковый номер, а идентификатор уникален всегда.
 */
(() => {
    'use strict';

    /* Строка заказа в таблице дерева. */
    const ROW = '.tree-row[data-node]';

    /*
     * Начальное состояние: свёрнуто.
     *
     * Разметка приходит с сервера без классов скрытия — иначе пустой
     * список и список без вложенных заказов выглядели бы сломанными.
     * Поэтому сразу после загрузки прячутся все строки, у которых есть
     * родитель: остаются только вершины.
     */
    function collapseAll(rows) {
        rows.forEach((row) => {
            if (row.getAttribute('data-parent')) {
                row.classList.add('row-hidden');
            }
        });
    }

    /*
     * Строки, входящие в заказ с указанным идентификатором
     * (непосредственные дети, без рекурсии).
     */
    function childrenOf(rows, nodeId) {
        return rows.filter(
            (row) => row.getAttribute('data-parent') === nodeId
        );
    }

    /*
     * Скрытие ветви целиком.
     *
     * Обход итеративный: вложенность заказов ограничена двумя-тремя
     * уровнями, но рекурсия на произвольных данных из базы читалась бы
     * как потенциальный stack overflow.
     */
    function hideBranch(rows, nodeId) {
        const pending = childrenOf(rows, nodeId);

        while (pending.length > 0) {

            const row = pending.pop();

            row.classList.add('row-hidden');

            /* Свёрнутая ветвь обязана закрыть и свои стрелки. */
            const toggle = row.querySelector('.tree-toggle');

            if (toggle) {
                toggle.classList.remove('expanded');
            }

            pending.push(...childrenOf(rows, row.getAttribute('data-node')));
        }
    }

    /*
     * Раскрытие одной ветви: показываются только непосредственные
     * дети, их собственные ветви остаются свёрнутыми — так стрелка
     * работает ступенчато и диспетчер не теряет ориентировку.
     */
    function expandBranch(rows, nodeId, toggle) {
        childrenOf(rows, nodeId).forEach((row) => {
            row.classList.remove('row-hidden');
        });

        if (toggle) {
            toggle.classList.add('expanded');
        }
    }

    /*
     * Раскрытие дерева до последней глубины.
     *
     * Глубина здесь не нужна: достаточно показать каждую строку, у
     * которой родитель есть в списке, — а это все строки кроме
     * вершин. Оставлять «свёрнутый уровень» нельзя: родитель, показанный
     * с раскрытой стрелкой, но со скрытыми детьми, читается как ошибка.
     */
    function expandEverything(rows) {
        rows.forEach((row) => {
            row.classList.remove('row-hidden');
        });

        document.querySelectorAll('.tree-toggle').forEach((toggle) => {
            toggle.classList.add('expanded');
        });
    }

    /*
     * Все строки-потомки узла (рекурсивно), включая сам узел не нужно.
     * Используется каскадом отметки: отметил ЗНП — отмечаются все
     * входящие в него заказы, и они уходят в работу вместе с ним.
     */
    function branchOf(rows, nodeId) {

        const result = [];
        const pending = childrenOf(rows, nodeId);

        while (pending.length > 0) {

            const row = pending.pop();

            result.push(row);
            pending.push(...childrenOf(rows, row.getAttribute('data-node')));
        }

        return result;
    }

    function checkboxOf(row) {
        return row.querySelector('.order-check');
    }

    /*
     * Отметка узла переносится на всю его ветку. Снимается так же:
     * иначе снятый родитель оставил бы детей отмеченными, и в работу
     * ушла бы часть дерева, которую диспетчер уже отменил.
     */
    function cascadeCheck(rows, source) {

        const checked = source.checked;
        const nodeId = source.getAttribute('data-node');

        branchOf(rows, nodeId).forEach((row) => {

            const checkbox = checkboxOf(row);

            if (checkbox && !checkbox.disabled) {
                checkbox.checked = checked;
            }
        });
    }

    function isPlanAllowed(checkbox) {
        return checkbox.getAttribute('data-plan-allowed') === 'true';
    }

    function checkedBoxes() {
        return Array.prototype.filter.call(
            document.querySelectorAll('.order-check'),
            (checkbox) => checkbox.checked && !checkbox.disabled
        );
    }

    /*
     * Две кнопки над списком делят одну отметку, но условия у них
     * разные: в работу берут только разрешённые заказы, а удалить
     * можно любой незакрытый — в том числе с незаполненными ЗНП.
     */
    function updateSelectionButtons() {

        const checked = checkedBoxes();

        const planButton = document.getElementById('planSelectedBtn');

        if (planButton) {
            planButton.disabled = !checked.some(isPlanAllowed);
        }

        const deleteButton = document.getElementById('deleteSelectedBtn');

        if (deleteButton) {
            deleteButton.disabled = checked.length === 0;
        }
    }

    function init() {
        const rows = Array.prototype.slice.call(
            document.querySelectorAll(ROW)
        );

        if (rows.length === 0) {
            return;
        }

        const toggleAll = document.getElementById('depthToggle');

        /*
         * Свёрнутое состояние — значение по умолчанию: список выпусков
         * с десятками вложенных ЗНП целиком нечитаем, а раскрыть его
         * одним нажатием дешевле, чем пролистывать.
         */
        collapseAll(rows);

        if (toggleAll) {
            let expanded = false;

            toggleAll.addEventListener('click', () => {

                expanded = !expanded;

                if (expanded) {
                    expandEverything(rows);
                    toggleAll.textContent = '▸ Свернуть все входящие';
                } else {
                    collapseAll(rows);
                    document.querySelectorAll('.tree-toggle').forEach(
                        (toggle) => toggle.classList.remove('expanded')
                    );
                    toggleAll.textContent = '▾ Раскрыть все входящие';
                }
            });
        }

        /*
         * Отметка заказа: переносится на всю ветку. Слушатель один на
         * документ — чекбоксов может быть сотня, и отдельный
         * обработчик на каждый лишний.
         */
        document.addEventListener('change', (event) => {

            const checkbox = event.target.closest('.order-check');

            if (!checkbox) {
                return;
            }

            cascadeCheck(rows, checkbox);
            updateSelectionButtons();
        });

        updateSelectionButtons();

        /*
         * Взятие в работу: заказ с незаполненными ЗНП отметить можно
         * (его можно удалить), но взять — нельзя. Перед отправкой
         * снимаем такие галочки, иначе сервис вернёт по ним ошибку.
         */
        const planForm = document.getElementById('planSelectedForm');

        if (planForm) {
            planForm.addEventListener('submit', (event) => {

                /*
                 * Галочки по умолчанию принадлежат этой форме, но
                 * отправка удаления перепривязывает их к себе;
                 * возвращаем на место, иначе взятие в работу уйдёт
                 * без отмеченных заказов.
                 */
                document.querySelectorAll('.order-check').forEach(
                    (checkbox) => {
                        if (checkbox.checked) {
                            checkbox.setAttribute('form', 'planSelectedForm');
                        }
                    }
                );

                let any = false;

                checkedBoxes().forEach((checkbox) => {
                    if (isPlanAllowed(checkbox)) {
                        any = true;
                    } else {
                        checkbox.checked = false;
                    }
                });

                if (!any) {
                    event.preventDefault();
                    return;
                }

                if (!confirm('Взять отмеченные заказы в работу? Входящие в отмеченные ЗНП также будут переведены в работу.')) {
                    event.preventDefault();
                }
            });
        }

        /*
         * Удаление отмеченного: вышестоящий ЗНП уносит поддерево, а
         * строки выгрузки удалённых заказов возвращаются в буфер.
         *
         * Чекбоксы принадлежат форме «Взять в работу» (атрибут form в
         * разметке), поэтому на время отправки формы удаления
         * перепривязываем отмеченные к ней — иначе сервер получил бы
         * пустой список и ответил «Не отмечено ни одного заказа».
         */
        const deleteForm = document.getElementById('deleteSelectedForm');

        if (deleteForm) {
            deleteForm.addEventListener('submit', (event) => {

                const checked = checkedBoxes();

                checked.forEach((checkbox) => {
                    checkbox.setAttribute('form', 'deleteSelectedForm');
                });

                if (!confirm(
                    'Удалить отмеченные заказы (' + checked.length + ')? '
                    + 'Входящие в отмеченные ЗНП также будут удалены, '
                    + 'а их строки выгрузки вернутся в буфер необработанных.'
                )) {
                    event.preventDefault();
                    checked.forEach((checkbox) => {
                        checkbox.setAttribute('form', 'planSelectedForm');
                    });
                }
            });
        }

        /*
         * Стрелки в строках: делегирование на таблицу, а не слушатель
         * на каждой кнопке — строк десятки, и вешать на каждую лишний
         * обработчик незачем.
         */
        document.addEventListener('click', (event) => {

            const toggle = event.target.closest('.tree-toggle');

            if (!toggle) {
                return;
            }

            const nodeId = toggle.getAttribute('data-node');

            if (toggle.classList.contains('expanded')) {
                hideBranch(rows, nodeId);
                toggle.classList.remove('expanded');
            } else {
                expandBranch(rows, nodeId, toggle);
            }
        });
    }

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', init);
    } else {
        init();
    }
})();
