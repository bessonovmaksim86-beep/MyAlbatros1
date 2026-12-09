(() => {
    'use strict';

    /*
     * Прокрутка бокового меню внутри самого меню.
     *
     * Меню всех интерфейсов (склад, цех, диспетчерская, БВК, СК,
     * технологический отдел, администрирование) прокручивается
     * независимо от страницы. Когда открытая группа или активный
     * пункт оказываются ниже видимой области — на невысоком экране
     * или при системном масштабе 125–150 % — прокрутка подводится к
     * ним сама: иначе подраздел оставался невидимым, и его принимали
     * за отсутствующий.
     *
     * Скрипт общий: контейнер прокрутки ищется по computed overflow,
     * поэтому не зависит от имён классов конкретного модуля.
     */

    function findScroller(sidebar, element) {
        let node = element.parentElement;

        while (node && sidebar.contains(node)) {
            const overflowY = window.getComputedStyle(node).overflowY;

            if (
                (overflowY === 'auto' || overflowY === 'scroll') &&
                node.scrollHeight > node.clientHeight
            ) {
                return node;
            }

            node = node.parentElement;
        }

        return null;
    }

    /*
     * В свёрнутом меню подменю скрыто (max-height: 0), и у активного
     * подпункта нулевые размеры. Тогда ориентируемся на ближайшего
     * видимого предка — прокрутка к нему безопасна: если он занимает
     * весь контейнер, меню просто не сдвинется.
     */
    function measurableRect(element) {
        let node = element;

        while (node && node !== document.body) {
            const rect = node.getBoundingClientRect();

            if (rect.height > 0) {
                return rect;
            }

            node = node.parentElement;
        }

        return null;
    }

    function reveal(sidebar, element) {
        if (!element) {
            return;
        }

        const scroller = findScroller(sidebar, element);

        if (!scroller) {
            return;
        }

        const elementRect = measurableRect(element);

        if (!elementRect) {
            return;
        }

        const scrollerBox = scroller.getBoundingClientRect();

        if (elementRect.bottom > scrollerBox.bottom) {
            scroller.scrollTop += elementRect.bottom - scrollerBox.bottom;
        } else if (elementRect.top < scrollerBox.top) {
            scroller.scrollTop -= scrollerBox.top - elementRect.top;
        }
    }

    /* Самый глубокий активный пункт: у раздела их два — сам раздел и подраздел. */
    function activeItem(sidebar) {
        const items = sidebar.querySelectorAll('.is-active');

        return items.length ? items[items.length - 1] : null;
    }

    function revealActive(sidebar) {
        const target = activeItem(sidebar);

        if (target) {
            reveal(sidebar, target);
        }
    }

    function initializeSidebar(sidebar) {
        /*
         * Раскрытие подменю — в следующем кадре: модульный скрипт
         * снимает max-height в своём обработчике, и высоты элемента
         * в момент клика ещё нет.
         */
        window.requestAnimationFrame(() => revealActive(sidebar));

        /*
         * Меню раскрывается по наведению и занимает больше высоты:
         * после этого активный пункт снова проверяем.
         */
        sidebar.addEventListener('mouseenter', () => {
            window.requestAnimationFrame(() => revealActive(sidebar));
        });

        sidebar.addEventListener('click', (event) => {
            const trigger = event.target.closest('[class*="dropdown-trigger"]');

            if (!trigger) {
                return;
            }

            window.requestAnimationFrame(() => reveal(sidebar, trigger));
        });

        /* Клавиатурная навигация не должна уводить пункт за край меню. */
        sidebar.addEventListener('focusin', (event) => {
            if (sidebar.contains(event.target)) {
                reveal(sidebar, event.target);
            }
        });
    }

    function initialize() {
        document
            .querySelectorAll('.sidebar')
            .forEach(initializeSidebar);
    }

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', initialize);
    } else {
        initialize();
    }
})();
