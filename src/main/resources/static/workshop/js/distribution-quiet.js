/**
 * Распределение работ без перезагрузки страницы.
 *
 * Очередь раскладывается сверху вниз, работа за работой. Переход после
 * каждого «Назначить» сворачивал раскрытую панель и отбрасывал прокрутку
 * к началу, и мастер каждый раз спускался к тому же месту заново. Здесь
 * решение уходит запросом, страница остаётся на месте, а ответ сервера
 * обязан обновить то, что назначение изменило: подпись исполнителя и
 * часы загрузки под следующими выборами. Иначе мастер клал бы следующую
 * работу по устаревшим цифрам.
 *
 * Общее поведение живёт в одном файле, потому что очередей две — обычные
 * работы подразделения и групповые ЗНП, — и расхождение в правилах
 * ответа мастер прочитал бы как два разных смысла одного нажатия.
 *
 * Формы без JavaScript отправляются по-старому, через редирект: этот код
 * только улучшает отправку, но не является обязательным для неё.
 */
var DistributionQuiet = (function () {
    'use strict';

    /**
     * Закрепление работы запросом.
     *
     * Возвращает Promise с телом ответа; отказ сервера превращается в
     * Error с его текстом, чтобы вызывающая сторона показала причину, а
     * не молчала. Кнопка блокируется на время запроса: двойное нажатие
     * прислало бы вторую строку на того же человека.
     */
    function send(form) {
        var button = form.querySelector('button[type="submit"]');

        if (form.dataset.busy) {
            return Promise.reject(new Error(''));
        }

        form.dataset.busy = '1';

        if (button) {
            button.disabled = true;
        }

        return fetch(form.action, {
            method: 'post',
            body: new FormData(form),
            credentials: 'same-origin',
            headers: { 'X-Requested-With': 'XMLHttpRequest' }
        })
            .then(function (response) {
                if (!response.ok) {
                    throw new Error(
                        'Сервер отверг запрос: обновите страницу и повторите'
                    );
                }

                /*
                 * Ответ не JSON — значит запрос ушёл на страницу входа:
                 * сессия истекла, и просроченный экран нельзя оставлять с
                 * зеленой карточкой, которой в базе нет.
                 */
                var type = response.headers.get('content-type') || '';

                if (type.indexOf('application/json') === -1) {
                    throw new Error(
                        'Сеанс работы истёк: обновите страницу и войдите снова'
                    );
                }

                return response.json();
            })
            .then(function (data) {
                if (!data.ok) {
                    throw new Error(data.message || 'Не удалось назначить работу');
                }

                applyDayLoads(data);

                return data;
            })
            .catch(function (error) {
                if (error.message) {
                    showAlert(error.message);
                }

                throw error;
            })
            .finally(function () {
                delete form.dataset.busy;

                if (button) {
                    button.disabled = false;
                }
            });
    }

    /*
     * Отказ показывается тем же блоком, что и остальные сообщения экрана:
     * причину искать в консоли мастер не должен. Если блок вышел за верх
     * экрана — подтягиваем его: прокрутка трогается только ради ошибки.
     */
    function showAlert(message) {
        var page = document.querySelector('.workshop-page');

        if (!page) {
            alert(message);

            return;
        }

        var box = page.querySelector('.alert.danger');

        if (!box) {
            box = document.createElement('div');
            box.className = 'alert danger';

            var head = page.querySelector('.page-head');
            page.insertBefore(box, head ? head.nextSibling : page.firstChild);
        }

        box.textContent = message;

        if (box.getBoundingClientRect().bottom < 0) {
            box.scrollIntoView({ block: 'start' });
        }
    }

    /**
     * Пересчёт загрузки по датам плана из ответа сервера.
     *
     * Ответ несёт часы, подписанные на сервере: правило «свободно = смена
     * минус занято» и показ перегруза живут в одном месте, и второй копии
     * в браузере здесь не место. Даты в ответе может быть несколько —
     * пакетное назначение цепляет строки разных дней.
     */
    function applyDayLoads(data) {
        if (!data || !data.dayLoads) {
            return;
        }

        for (var i = 0; i < data.dayLoads.length; i++) {
            var day = data.dayLoads[i];

            if (day && day.plannedDate) {
                applyDayLoad(day.plannedDate, day.loads || []);
            }
        }
    }

    /*
     * Цифры обновляются во всех блоках этого дня, а не только там, где
     * мастер нажал кнопку: загрузка человека видна под каждой работой
     * даты, и один обновлённый блок выглядел бы как вранье соседних.
     */
    function applyDayLoad(plannedDate, loads) {
        var marks = {};

        for (var i = 0; i < loads.length; i++) {
            if (loads[i] && loads[i].id !== null && loads[i].id !== undefined) {
                marks[String(loads[i].id)] = loads[i];
            }
        }

        var options = document.querySelectorAll(
            '.executor-option[data-executor-id]');

        for (var j = 0; j < options.length; j++) {
            var option = options[j];
            var mark = marks[option.getAttribute('data-executor-id')];

            if (!mark) {
                continue;
            }

            var form = option.closest('form');

            if (form && form.dataset.plannedDate
                    && form.dataset.plannedDate !== plannedDate) {
                continue;
            }

            paintLoad(option.querySelector('.executor-option__load'), mark);
        }
    }

    /*
     * Блок загрузки перестраивается целиком: набор подписей у перегруженного
     * и свободного сотрудника разный, и латать его на месте означало бы
     * оставить старую подпись рядом с новой цифрой.
     */
    function paintLoad(box, mark) {
        if (!box) {
            return;
        }

        box.textContent = '';
        box.appendChild(text('занято ' + mark.busy + ' ч.'));

        if (mark.overloaded) {
            var badge = text('перегруз');
            badge.className = 'badge badge--attention';
            box.appendChild(badge);
        } else {
            box.appendChild(text('свободно ' + mark.free + ' ч.'));
        }
    }

    function text(value) {
        var span = document.createElement('span');
        span.textContent = value;

        return span;
    }

    return {
        send: send,
        applyDayLoads: applyDayLoads
    };
})();
