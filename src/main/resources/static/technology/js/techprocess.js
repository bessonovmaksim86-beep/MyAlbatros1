(() => {
    'use strict';

    /*
     * Модуль страниц техпроцессов:
     *  1) конструктор маршрута (строки операций, нормы, зависимости);
     *  2) каскадный выбор изделия классификатора;
     *  3) подтверждение удаления.
     *
     * ВАЖНО: весь человекочитаемый текст (кириллица) берётся из
     * data-атрибутов HTML, а не из литералов этого файла.
     * Статика отдаётся без charset, поэтому кириллица прямо в JS
     * отображалась бы «кракозябрами».
     */

    const form = document.querySelector('[data-tp-form]');
    const rowsBox = document.querySelector('[data-tp-rows]');
    const rowTemplate = document.querySelector('[data-tp-row-template]');
    const addButton = document.querySelector('[data-tp-add-row]');
    const dependencyTemplate =
        document.querySelector('[data-tp-dep-template]');
    const workplaceRequiredTemplate =
        document.querySelector('[data-tp-workplace-required-message]');
    const workplaceTemplate =
        document.querySelector('[data-tp-workplace-template]');
    const paramTemplate =
        document.querySelector('[data-tp-param-template]');
    const collapseAllButton =
        document.querySelector('[data-tp-collapse-all]');

    const operationNames = new Map();

    function collectOperationNames() {
        document
            .querySelectorAll('[data-operation-catalog] option')
            .forEach(option => {
                if (option.value) {
                    operationNames.set(
                        option.value,
                        option.dataset.name || option.textContent.trim()
                    );
                }
            });
    }

    const rows = () =>
        [...rowsBox.children].filter(element =>
            element.classList.contains('tp-row')
        );

    function operationSelect(row) {
        return row.querySelector('[data-tp-operation]');
    }

    /*
     * Каскад «подразделение -> тип -> операцию» внутри строки.
     *
     * Фильтры не переставляют и не удаляют пункты, а только скрывают
     * неподходящие: значение строки живёт в самом select, поэтому
     * фильтрация не способна потерять уже выбранную операцию и не
     * добавляет в форму ничего лишнего (у фильтров имени нет).
     *
     * Выбранный пункт остаётся видимым всегда, иначе на странице
     * изменения маршрута технолог видел бы пустой список вместо
     * назначенной операции.
     */
    function applyOperationFilters(row) {
        const select = operationSelect(row);

        if (!select) {
            return;
        }

        const unit =
            row.querySelector('[data-tp-unit-filter]')?.value || '';
        const type =
            row.querySelector('[data-tp-type-filter]')?.value || '';
        const chosen = select.options[select.selectedIndex];

        [...select.options].forEach(option => {
            if (!option.value || option === chosen) {
                option.hidden = false;
                return;
            }

            option.hidden =
                Boolean(unit && option.dataset.unit !== unit)
                || Boolean(type && option.dataset.type !== type);
        });
    }

    function normFields(row) {
        return [
            row.querySelector('[data-tp-labor]'),
            row.querySelector('[data-tp-machine]'),
            row.querySelector('[data-tp-limit]')
        ].filter(Boolean);
    }

    /*
     * Виды операций, для которых нужна группа комплектования:
     * сами комплектования и «Комплектование прибора для системы»
     * (его группу отмечает радиокнопка «Система»). Прочим видам,
     * включая парное «Получение комплектации», группы не нужны —
     * слот у них не спрашивают и не сохраняют.
     */
    const KITTING_TYPE_CODES = new Set([
        'KITTING',
        'KITTING_CELL',
        'KITTING_SUBASSEMBLY',
        'KITTING_ZNP',
        'KITTING_DEFECT_CELLS',
        'KITTING_DEFECT_UNITS',
        'KITTING_DEVICE'
    ]);

    function kittingSlotSelect(row) {
        return row.querySelector('[data-tp-kitting-slot]');
    }

    function kittingSlotBox(row) {
        return row.querySelector('[data-tp-kitting-slot-box]');
    }

    /*
     * Группа нужна только комплектовочной операции: остальным
     * видам поле не показывают и из формы не отправляют.
     */
    function rowNeedsKittingSlot(row) {
        const select = operationSelect(row);
        const option = select.options[select.selectedIndex];

        return Boolean(select.value)
            && KITTING_TYPE_CODES.has(option?.dataset.typeCode || '');
    }

    function syncKittingSlot(row) {
        const box = kittingSlotBox(row);
        const select = kittingSlotSelect(row);
        const shown = rowNeedsKittingSlot(row);

        box?.toggleAttribute('hidden', !shown);

        if (select) {
            select.disabled = !shown;

            if (!shown) {
                select.value = '';
            }
        }
    }

    /*
     * Слоты, занятые операциями маршрута.
     */
    function usedKittingSlots() {
        const used = new Set();

        rows().forEach(row => {
            const select = kittingSlotSelect(row);

            if (select && select.value && rowNeedsKittingSlot(row)) {
                used.add(select.value);
            }
        });

        return used;
    }

    /*
     * Блок групп: строка видна, пока её слот занят операцией,
     * а сам блок — пока нет ни одной занятой группы. Иначе
     * технолог видел бы десять пустых полей у маршрута без
     * комплектований.
     */
    function syncKittingGroups() {
        const box = document.querySelector('[data-tp-groups-box]');

        if (!box) {
            return;
        }

        const used = usedKittingSlots();
        let visible = 0;

        box.querySelectorAll('[data-tp-group-row]').forEach(row => {
            const shown = used.has(row.dataset.tpGroupSlot);

            row.hidden = !shown;

            if (shown) {
                visible++;
            }
        });

        document
            .querySelector('[data-tp-groups-card]')
            ?.toggleAttribute('hidden', visible === 0);
    }

    function syncRow(row) {
        const select = operationSelect(row);
        const enabled = Boolean(select.value);

        /*
         * Сам select операции остаётся активным всегда, иначе
         * пустую строку нельзя было бы заполнить. Отключаем
         * только поля норм.
         */
        normFields(row).forEach(field => {
            field.disabled = !enabled;
            field.required = enabled;
        });

        row.querySelector('[data-tp-deps]')?.toggleAttribute(
            'hidden',
            !enabled
        );

        /*
         * Рабочее место и описание относятся к конкретной операции,
         * поэтому скрыты, пока операция не выбрана.
         */
        row.querySelector('.tp-row-places')?.toggleAttribute(
            'hidden',
            !enabled
        );

        /*
         * Контролируемые параметры относятся к конкретной операции,
         * поэтому блок скрыт, пока операция не выбрана.
         */
        row.querySelector('.tp-row-params')?.toggleAttribute(
            'hidden',
            !enabled
        );

        row.querySelector('.tp-row-note')?.toggleAttribute(
            'hidden',
            !enabled
        );

        /*
         * Группа комплектования: видна только комплектовочной
         * операции и её парному получению.
         */
        syncKittingSlot(row);

        /*
         * Кнопки строки (свернуть / удалить) нужны только
         * заполненной операции: пустую строку сворачивать нечего.
         */
        (row.querySelector('.tp-row-actions')
            || row.querySelector('[data-tp-remove]'))
            ?.toggleAttribute('hidden', !enabled);

        /*
         * Пустая строка всегда развёрнута, иначе её нельзя заполнить.
         */
        setCollapsed(row, isCollapsed(row) && enabled);

        row.classList.toggle('is-empty', !enabled);
    }

    function depsEmptyText() {
        /*
         * Текст берётся из <template data-tp-dep-template> —
         * он лежит в HTML и декодируется корректно.
         */
        return dependencyTemplate
            ? dependencyTemplate.textContent.trim()
            : '';
    }

    function rebuildDependencies() {
        const current = rows();
        const selected = new Map();

        current.forEach(row => {
            const value = operationSelect(row).value;

            if (value) {
                selected.set(row, value);
            }
        });

        current.forEach(row => {
            const box = row.querySelector('[data-tp-deps]');

            if (!box) {
                return;
            }

            const own = selected.get(row);

            const checked = new Set(
                [...box.querySelectorAll('input:checked')]
                    .map(input => input.value)
            );

            box.replaceChildren();

            const candidates = [...selected.entries()]
                .filter(([, value]) => value !== own);

            if (candidates.length === 0) {
                const hint = document.createElement('span');

                hint.className = 'tp-deps-empty';
                hint.textContent = depsEmptyText();

                box.append(hint);
                return;
            }

            candidates.forEach(([, value]) => {
                const label = document.createElement('label');

                label.className = 'tp-dep-check';

                const input = document.createElement('input');

                input.type = 'checkbox';
                input.value = value;
                input.checked = checked.has(value);
                input.dataset.dep = '1';

                label.append(
                    input,
                    document.createTextNode(
                        operationNames.get(value) || value
                    )
                );

                box.append(label);
            });
        });
    }

    function cleanupDependencies() {
        const alive = new Set(
            rows()
                .map(row => operationSelect(row).value)
                .filter(Boolean)
        );

        rows().forEach(row => {
            row.querySelectorAll('[data-tp-deps] input').forEach(input => {
                if (!alive.has(input.value)) {
                    input.checked = false;
                }
            });
        });
    }

    function renumber() {
        let index = 0;

        rows().forEach(row => {
            const select = operationSelect(row);

            const slotSelect = kittingSlotSelect(row);

            [...[operationSelect(row)], ...normFields(row), slotSelect]
                .flat()
                .forEach(field => {
                    if (!select.value) {
                        field.removeAttribute('name');
                        return;
                    }

                    const property = field.dataset.tpField;

                    field.name = `operations[${index}].${property}`;
                });

            /*
             * Слот уходит в форму только у операций, которым он
             * нужен: у прочих видов значение скрыто и очищено.
             */
            if (slotSelect && !rowNeedsKittingSlot(row)) {
                slotSelect.removeAttribute('name');
            }

            /*
             * Поле описания операции в маршруте.
             */
            const noteField = row.querySelector(
                '.tp-row-note [data-tp-field="note"]'
            );

            if (noteField) {
                noteField.name = select.value
                    ? `operations[${index}].note`
                    : '';

                if (!select.value) {
                    noteField.removeAttribute('name');
                }
            }

            /*
             * Work places: every filled select is submitted as a
             * separate value of the same list property. The trailing
             * empty select has no name, so it is not submitted.
             */
            row.querySelectorAll('[data-tp-workplace]')
                .forEach(placeSelect => {
                    if (!select.value || !placeSelect.value) {
                        placeSelect.removeAttribute('name');
                    } else {
                        placeSelect.name =
                            `operations[${index}].workPlaceIds`;
                    }
                });

            row.querySelectorAll('[data-tp-deps] input').forEach(input => {
                if (!select.value) {
                    input.removeAttribute('name');
                    return;
                }

                input.name =
                    `operations[${index}].predecessorOperationIds`;
            });

            numberControlParams(row, index, select.value);

            const badge = row.querySelector('[data-tp-row-number]');

            if (badge) {
                badge.textContent = String(index + 1);
            }

            if (select.value) {
                index++;
            }
        });
    }

    /*
     * Сворачивание строки операции.
     *
     * В свёрнутом состоянии остаётся только верхняя строка: номер,
     * выбранная операция и нормы времени. Блоки зависимостей, рабочих
     * мест и описания скрыты стилями, но поля остаются в DOM и в
     * names, поэтому значения сохраняются и уходят в форму.
     */
    function collapseButton(row) {
        return row.querySelector('[data-tp-collapse]');
    }

    function isCollapsed(row) {
        return row.classList.contains('is-collapsed');
    }

    function setCollapsed(row, collapsed) {
        row.classList.toggle('is-collapsed', collapsed);

        const button = collapseButton(row);

        if (!button) {
            return;
        }

        /*
         * Подписи берутся из data-атрибутов кнопки: человекочитаемый
         * текст живёт в HTML, а не в этом файле.
         */
        button.textContent = collapsed
            ? (button.dataset.expandLabel || '')
            : (button.dataset.collapseLabel || '');

        button.setAttribute('aria-expanded', collapsed ? 'false' : 'true');
    }

    /*
     * Сводка свёрнутой операции в подсказку строки: наименование,
     * нормы и рабочие места, чтобы при сворачивании не терять контроль
     * над уже заполненными значениями.
     */
    function summarize(row) {
        const select = operationSelect(row);
        const chosen = select.options[select.selectedIndex];

        const name = chosen && chosen.value
            ? chosen.textContent.trim()
            : '';

        const norms = normFields(row)
            .map(field => field.value)
            .filter(Boolean)
            .join(' / ');

        const places = workplaceSelects(row)
            .filter(place => place.value)
            .map(place => place.options[place.selectedIndex].textContent.trim())
            .join(', ');

        return [name, norms, places].filter(Boolean).join('  |  ');
    }

    function syncSummaries() {
        rows().forEach(row => {
            if (isCollapsed(row)) {
                row.title = summarize(row);
            } else {
                row.removeAttribute('title');
            }
        });
    }

    function syncCollapseAll() {
        if (!collapseAllButton) {
            return;
        }

        const filled = rows().filter(row => operationSelect(row).value);

        const everyCollapsed = filled.length > 0
            && filled.every(isCollapsed);

        collapseAllButton.textContent = everyCollapsed
            ? (collapseAllButton.dataset.expandAllLabel || '')
            : (collapseAllButton.dataset.collapseAllLabel || '');
    }

    function collapseAll(collapsed) {
        rows()
            .filter(row => operationSelect(row).value)
            .forEach(row => setCollapsed(row, collapsed));

        syncCollapseAll();
        syncSummaries();
    }

    function bindRow(row) {
        if (row.dataset.bound === '1') {
            return;
        }

        row.dataset.bound = '1';

        operationSelect(row).addEventListener('change', normalize);

        /*
         * Смена группы меняет и набор занятых слотов, поэтому
         * блок групп пересобирается по тому же событию.
         */
        kittingSlotSelect(row)?.addEventListener(
            'change',
            syncKittingGroups
        );

        row.querySelector('[data-tp-remove]').addEventListener(
            'click',
            () => {
                row.remove();
                normalize();
            }
        );

        collapseButton(row)?.addEventListener('click', () => {
            setCollapsed(row, !isCollapsed(row));
            syncCollapseAll();
            syncSummaries();
        });

        row.querySelectorAll('[data-tp-deps]').forEach(box => {
            box.addEventListener('change', renumber);
        });

        /*
         * Фильтры относятся к одной строке: выбранное подразделение
         * и тип сужают список операций только в этой строке.
         */
        row.querySelectorAll('[data-tp-unit-filter], [data-tp-type-filter]')
            .forEach(filter => {
                filter.addEventListener(
                    'change',
                    () => applyOperationFilters(row)
                );
            });
    }

    /*
     * Work places are added one row at a time: as soon as the last
     * select gets a value, an empty row appears below it, so the
     * next place can be chosen right away.
     */
    function workplaceSelects(row) {
        return [...row.querySelectorAll('[data-tp-workplace]')];
    }

    function ensureWorkplaceRow(row) {
        const box = row.querySelector('[data-tp-workplaces]');

        if (!box || !workplaceTemplate || workplaceSelects(row).length === 0) {
            return;
        }

        const selects = workplaceSelects(row);
        const last = selects[selects.length - 1];

        if (last.value) {
            box.append(workplaceTemplate.content.cloneNode(true));
        }
    }

    function handleWorkplaceChange(row) {
        ensureWorkplaceRow(row);
        renumber();
    }

    function handleWorkplaceRemove(row, button) {
        const placeRow = button.closest('.tp-workplace-row');

        if (!placeRow) {
            return;
        }

        placeRow.remove();

        /* An operation always needs at least one place to pick. */
        if (workplaceSelects(row).length === 0 && workplaceTemplate) {
            row.querySelector('[data-tp-workplaces]')
                ?.append(workplaceTemplate.content.cloneNode(true));
        }

        renumber();
    }

    /*
     * Контролируемые параметры операции.
     *
     * Строка параметра устроена как строка рабочего места: вид
     * параметра, его значение и отметка обязательности. Значения
     * в списке отдают полным составом справочника, а фильтр по
     * выбранному виду делает data-param-id у каждой опции — так
     * заготовка строки не зависит от того, какой вид выберут.
     */
    function paramRows(row) {
        return [...row.querySelectorAll('.tp-param-row')];
    }

    function paramKindSelect(paramRow) {
        return paramRow.querySelector('[data-tp-param-kind]');
    }

    function paramTextInput(paramRow) {
        return paramRow.querySelector('[data-tp-param-text]');
    }

    function paramCellSelect(paramRow) {
        return paramRow.querySelector('[data-tp-param-cell]');
    }

    function paramFolderInput(paramRow) {
        return paramRow.querySelector('[data-tp-param-folder]');
    }

    function paramFileCountInput(paramRow) {
        return paramRow.querySelector('[data-tp-param-file-count]');
    }

    /*
     * Режим значения строки параметра: 'list', 'cell' или 'text'.
     *
     * Оба признака читаются с выбранной опции вида (data-param-type,
     * data-param-cell-mode), а не хранятся отдельно: источник истины
     * один — справочник, и после правки параметра форма подхватит
     * новый режим без пересохранения.
     *
     * Режим ячеек важнее типа: параметр про ячейку выбирает значение
     * из состава изделия даже тогда, когда в справочнике его завели
     * как «поле ввода».
     */
    function paramModeOf(paramRow) {
        const kind = paramKindSelect(paramRow);

        if (!kind) {
            return 'list';
        }

        const option = kind.options[kind.selectedIndex];

        if (option?.dataset.paramCellMode === 'true') {
            return 'cell';
        }

        const type = (option && option.dataset.paramType) || 'LIST';

        if (type === 'FILES') {
            return 'files';
        }

        return type === 'TEXT_INPUT' ? 'text' : 'list';
    }

    /*
     * Режим значения строки параметра.
     *
     * У параметра со списком вариантов второго поля нет вообще:
     * варианты описывают сам параметр, а конкретное значение вписывает
     * исполнитель при выполнении операции. Технолог фиксирует в
     * маршруте лишь то, что параметр контролируется, и его
     * обязательность.
     *
     * Поэтому показан бывает не более одного контрола (список ячеек
     * либо поле ввода), а при режиме 'list' скрыты все. Скрытый
     * контрол ещё и очищается: иначе в сохранение ушло бы значение,
     * которое технолог не видел.
     */
    function syncParamMode(paramRow) {
        const mode = paramModeOf(paramRow);

        const controls = {
            cell: [paramCellSelect(paramRow)],
            text: [paramTextInput(paramRow)],
            files: [paramFolderInput(paramRow), paramFileCountInput(paramRow)]
        };

        Object.entries(controls).forEach(([name, group]) => {
            group.forEach(control => {
                if (!control) {
                    return;
                }

                const shown = name === mode;

                control.hidden = !shown;

                /*
                 * Скрытый контрол очищают: иначе в сохранение ушло бы
                 * значение, которое технолог не видел и не выбирал.
                 */
                if (!shown) {
                    control.value = '';
                }
            });
        });
    }

    /*
     * Строка параметра заполнена, если выбран вид параметра.
     *
     * Значение к заполненности не относится: у параметра со списком
     * второго поля нет, а у ячейки и текстового режима значение
     * необязательно — технолог вправе зафиксировать контролируемый
     * параметр, не выбирая конкретную ячейку.
     */
    function paramRowIsFilled(paramRow) {
        return Boolean(paramKindSelect(paramRow)?.value);
    }

    function ensureParamRow(row) {
        const box = row.querySelector('[data-tp-params]');

        if (!box || !paramTemplate || paramRows(row).length === 0) {
            return;
        }

        const last = paramRows(row)[paramRows(row).length - 1];

        if (paramRowIsFilled(last)) {
            box.append(paramTemplate.content.cloneNode(true));
        }
    }

    function handleParamRemove(row, button) {
        const paramRow = button.closest('.tp-param-row');

        if (!paramRow) {
            return;
        }

        paramRow.remove();

        /* Строка для выбора параметра должна остаться. */
        if (paramRows(row).length === 0 && paramTemplate) {
            row.querySelector('[data-tp-params]')
                ?.append(paramTemplate.content.cloneNode(true));
        }

        renumber();
    }

    /*
     * Именование полей параметра.
     *
     * В сохранение уходит только строка со значением: пустая
     * строка — это место для следующего выбора, а не данные.
     * Индексы дают без пропусков, иначе Spring MVC собрал бы список
     * controlParams с дырой на пропущенном индексе.
     *
     * Отметка обязательности — чекбокс, а неотмеченный чекбокс
     * запрос не покидает. Перед ним стоит скрытое поле с false,
     * поэтому снятое значение приходит явно, а отмеченное даёт пару
     * «false, true», которую Spring читает как true.
     */
    function numberControlParams(row, operationIndex, operationChosen) {
        let paramIndex = 0;

        paramRows(row).forEach(paramRow => {
            const kind = paramKindSelect(paramRow);
            const cell = paramCellSelect(paramRow);
            const text = paramTextInput(paramRow);
            const folder = paramFolderInput(paramRow);
            const fileCount = paramFileCountInput(paramRow);
            const mandatory =
                paramRow.querySelector('[data-tp-param-mandatory]');
            const mandatoryFlag =
                paramRow.querySelector('[data-tp-param-mandatory-flag]');

            const fields =
                [kind, cell, text, folder, fileCount,
                    mandatory, mandatoryFlag]
                    .filter(Boolean);

            if (
                !operationChosen
                || !paramRowIsFilled(paramRow)
            ) {
                fields.forEach(field => field.removeAttribute('name'));

                return;
            }

            const prefix =
                `operations[${operationIndex}]`
                + `.controlParams[${paramIndex}]`;

            if (kind) {
                kind.name = `${prefix}.controlParamId`;
            }

            /*
             * Имя получает только тот контрол значения, который
             * относится к режиму параметра: у списка вариантов
             * второго поля нет вообще, и ни один контрол имени не
             * получает.
             */
            const mode = paramModeOf(paramRow);

            [
                [cell, 'cell', `${prefix}.cellClassifierId`],
                [text, 'text', `${prefix}.textValue`],
                [folder, 'files', `${prefix}.fileFolderPath`],
                [fileCount, 'files', `${prefix}.fileCount`]
            ].forEach(([control, ownMode, fieldName]) => {
                if (!control) {
                    return;
                }

                if (mode !== ownMode) {
                    control.removeAttribute('name');

                    return;
                }

                control.name = fieldName;
            });

            if (mandatory) {
                mandatory.name = `${prefix}.mandatory`;
            }

            if (mandatoryFlag) {
                mandatoryFlag.name = `${prefix}.mandatory`;
            }

            paramIndex++;
        });
    }

    /*
     * Строки параметров появляются на лету, поэтому их обработчики
     * вешают на поле операции, а не на сами строки.
     */
    function handleParamChange(row, target) {
        const paramRow = target.closest('.tp-param-row');

        if (!paramRow) {
            return;
        }

        if (target.matches('[data-tp-param-kind]')) {
            syncParamMode(paramRow);
        }

        ensureParamRow(row);
        paramRows(row).forEach(syncParamMode);
        renumber();
    }

    /*
     * Текст значения вводят посимвольно, поэтому следующую пустую
     * строку добавляют по событию input, а не change: иначе
     * технолог увидел бы её только после потери фокуса.
     */
    function handleParamInput(row) {
        ensureParamRow(row);
        renumber();
    }

    /*
     * Строка выбора параметра обязана быть видна сразу, как только
     * выбрана операция: у серверной строки параметров может не быть
     * вовсе (операция датчика заполняется впервые), и тогда блок
     * выглядел бы пустым — технолог не понял бы, что там можно
     * что-то выбрать. Пустая строка здесь работает как у рабочих
     * мест: она не уходит в форму, пока не выбрано значение.
     */
    function initParamRows(row) {
        const box = row.querySelector('[data-tp-params]');

        if (!box || !paramTemplate) {
            return;
        }

        if (
            paramRows(row).length === 0
            && operationSelect(row).value
        ) {
            box.append(paramTemplate.content.cloneNode(true));
        }

        paramRows(row).forEach(syncParamMode);
    }

    function addRow() {
        rowsBox.append(rowTemplate.content.cloneNode(true));

        const row = rowsBox.lastElementChild;

        bindRow(row);
        syncRow(row);

        return row;
    }

    function normalize() {
        rows().forEach(bindRow);
        rows().forEach(syncRow);
        rows().forEach(applyOperationFilters);
        cleanupDependencies();

        rows()
            .filter(row => !operationSelect(row).value)
            .slice(1)
            .forEach(row => row.remove());

        if (!rows().some(row => !operationSelect(row).value)) {
            addRow();
        }

        /*
         * Rows loaded from the server already have places chosen,
         * so an empty row is appended right away for the next one.
         */
        rows().forEach(ensureWorkplaceRow);

        /*
         * Rows loaded from the server already have params chosen,
         * so init filters and append an empty row for the next one.
         */
        rows().forEach(initParamRows);
        rows().forEach(ensureParamRow);

        rebuildDependencies();
        renumber();
        syncKittingGroups();
        syncCollapseAll();
        syncSummaries();
    }

    /*
     * Проверка перед отправкой: у каждой заполненной операции
     * должно быть выбрано рабочее место.
     * Текст сообщения берётся из <template> в HTML.
     */
    function validateWorkPlaces() {
        const missing = rows().find(row => {
            if (!operationSelect(row).value) {
                return false;
            }

            return !workplaceSelects(row).some(select => select.value);
        });

        if (!missing) {
            return true;
        }

        /*
         * Свёрнутую операцию с незаполненным рабочим местом
         * разворачиваем, чтобы было видно, где именно ошибка.
         */
        setCollapsed(missing, false);
        syncCollapseAll();
        syncSummaries();
        missing.querySelector('[data-tp-workplace]')?.focus();

        window.alert(
            workplaceRequiredTemplate
                ? workplaceRequiredTemplate.textContent.trim()
                : ''
        );

        return false;
    }

    function initBuilder() {
        if (!form || !rowsBox || !rowTemplate) {
            return;
        }

        collectOperationNames();
        normalize();

        /*
         * Work place selects are created on the fly, so their
         * events are handled through delegation on the rows box.
         */
        rowsBox.addEventListener('change', event => {
            const select = event.target.closest('[data-tp-workplace]');

            if (select) {
                const row = select.closest('.tp-row');

                if (row) {
                    handleWorkplaceChange(row);
                }

                return;
            }

            /*
             * Строки контролируемых параметров создают на лету,
             * поэтому их события ведут себя так же, как у рабочих
             * мест: обработчик один на всё поле операций.
             */
            const paramField = event.target.closest(
                '[data-tp-param-kind], [data-tp-param-cell], '
                + '[data-tp-param-folder], [data-tp-param-file-count]'
            );

            if (paramField) {
                const row = paramField.closest('.tp-row');

                if (row) {
                    handleParamChange(row, paramField);
                }
            }
        });

        /*
         * Текст значения текстового параметра вводят посимвольно,
         * поэтому следующую пустую строку добавляют по input: по
         * change она появилась бы только после потери фокуса.
         */
        rowsBox.addEventListener('input', event => {
            const text = event.target.closest('[data-tp-param-text]');

            if (!text) {
                return;
            }

            const row = text.closest('.tp-row');

            if (row) {
                handleParamInput(row);
            }
        });

        rowsBox.addEventListener('click', event => {
            const button = event.target.closest(
                '[data-tp-workplace-remove]'
            );

            if (button) {
                const row = button.closest('.tp-row');

                if (row) {
                    handleWorkplaceRemove(row, button);
                }

                return;
            }

            const paramButton = event.target.closest(
                '[data-tp-param-remove]'
            );

            if (paramButton) {
                const row = paramButton.closest('.tp-row');

                if (row) {
                    handleParamRemove(row, paramButton);
                }
            }
        });

        addButton?.addEventListener('click', () => {
            addRow();
            normalize();
        });

        /*
         * Одна кнопка на два действия: свёрнуты не все заполненные
         * операции — сворачиваем их, иначе — разворачиваем обратно.
         */
        collapseAllButton?.addEventListener('click', () => {
            const filled = rows().filter(
                row => operationSelect(row).value
            );

            collapseAll(!filled.every(isCollapsed));
        });

        form.addEventListener('submit', event => {
            renumber();

            if (!validateWorkPlaces()) {
                event.preventDefault();
            }
        });
    }

    /*
     * Каскадный выбор изделия классификатора:
     * вид изделия -> класс датчика -> конкретное изделие.
     * Подписи пунктов берутся из data-атрибутов источника.
     */
    function initProductPicker() {
        const dataSource =
            document.querySelector('[data-tp-classifier-data]');
        const typePicker =
            document.querySelector('[data-tp-type-picker]');
        const sensorField =
            document.querySelector('[data-tp-sensor-field]');
        const sensorPicker =
            document.querySelector('[data-tp-sensor-picker]');
        const classifierPicker =
            document.querySelector('[data-tp-classifier-picker]');

        if (!dataSource || !typePicker || !classifierPicker) {
            return;
        }

        const texts = dataSource.dataset || {};

        const items = [...dataSource.querySelectorAll('li')].map(item => ({
            id: item.dataset.id,
            code: item.dataset.code,
            type: item.dataset.type,
            sensorClassId: item.dataset.sensorClassId || '',
            sensorClassName: item.dataset.sensorClassName || '',
            name: item.dataset.name || ''
        }));

        const targetInput =
            document.querySelector('[data-tp-target-input]');
        const continueButton =
            document.querySelector('[data-tp-continue]');

        const option = (value, text) => {
            const element = document.createElement('option');

            element.value = value;
            element.textContent = text;

            return element;
        };

        const separator = ' ' + (texts.separator || '') + ' ';

        const label = item => {
            const parts = [];

            if (texts.codePrefix) {
                parts.push(texts.codePrefix + ' ' + item.code);
            } else {
                parts.push(String(item.code));
            }

            if (item.sensorClassName) {
                parts.push(item.sensorClassName);
            }

            if (item.name) {
                parts.push(item.name);
            }

            return parts.join(separator);
        };

        const matches = item => {
            if (typePicker.value && item.type !== typePicker.value) {
                return false;
            }

            if (sensorPicker
                && sensorPicker.value
                && item.sensorClassId !== sensorPicker.value) {
                return false;
            }

            return true;
        };

        const isSensorType = () => typePicker.value === 'SENSOR';

        const syncSensorVisibility = () => {
            if (!sensorField || !sensorPicker) {
                return;
            }

            sensorField.hidden = !isSensorType();

            if (!isSensorType()) {
                sensorPicker.value = '';
            }
        };

        const rebuildSensors = () => {
            if (!sensorPicker) {
                return;
            }

            const previous = sensorPicker.value;

            sensorPicker.replaceChildren(
                option('', texts.sensorClassLabel || '')
            );

            const seen = new Set();

            items
                .filter(item =>
                    item.type === 'SENSOR'
                    && item.sensorClassId
                    && (!typePicker.value
                        || typePicker.value === 'SENSOR'))
                .forEach(item => {
                    if (seen.has(item.sensorClassId)) {
                        return;
                    }

                    seen.add(item.sensorClassId);
                    sensorPicker.append(
                        option(item.sensorClassId, item.sensorClassName)
                    );
                });

            if ([...sensorPicker.options]
                    .some(o => o.value === previous)) {
                sensorPicker.value = previous;
            }
        };

        const rebuildClassifiers = () => {
            const previous = classifierPicker.value;

            classifierPicker.replaceChildren(
                option('', texts.classifierLabel || '')
            );

            items.filter(matches).forEach(item => {
                classifierPicker.append(option(item.id, label(item)));
            });

            if ([...classifierPicker.options]
                    .some(o => o.value === previous)) {
                classifierPicker.value = previous;
            }
        };

        const syncContinue = () => {
            if (targetInput) {
                targetInput.value = classifierPicker.value;
            }

            if (continueButton) {
                continueButton.disabled = !classifierPicker.value;
            }
        };

        const refresh = () => {
            syncSensorVisibility();
            rebuildSensors();
            rebuildClassifiers();
            syncContinue();
        };

        typePicker.addEventListener('change', refresh);
        sensorPicker?.addEventListener('change', () => {
            rebuildClassifiers();
            syncContinue();
        });
        classifierPicker.addEventListener('change', syncContinue);

        continueButton?.addEventListener('click', event => {
            if (!classifierPicker.value) {
                return;
            }

            /*
             * Страница копирования: скрытое поле уже содержит изделие,
             * кнопка — submit формы, редирект не требуется.
             */
            if (targetInput) {
                return;
            }

            event.preventDefault();

            /*
             * Новый техпроцесс собирается на визуальной схеме:
             * после выбора изделия открывается редактор блок-схемы.
             * Создание «на основе» существующего маршрута пока идёт
             * через прежнюю форму со списком операций.
             */
            if (window.TP_CREATE_EDITOR_URL && !window.TP_SOURCE_ID) {
                location.assign(
                    window.TP_CREATE_EDITOR_URL
                    + '?classifierId='
                    + encodeURIComponent(classifierPicker.value)
                );

                return;
            }

            const base = window.TP_CREATE_NEW_URL
                || '/technology/techprocess/create/new';

            const url = base + '?classifierId='
                + encodeURIComponent(classifierPicker.value);

            if (window.TP_SOURCE_ID) {
                location.assign(url + '&sourceId=' + window.TP_SOURCE_ID);
            } else {
                location.assign(url);
            }
        });

        refresh();
    }

    function initDelete() {
        const deleteForm =
            document.querySelector('[data-tp-delete-form]');

        deleteForm?.addEventListener('submit', event => {
            const message = deleteForm.dataset.confirm || '';

            if (!window.confirm(message)) {
                event.preventDefault();
            }
        });
    }

    /*
     * Удаление изделия из списка применённых: форма отправляется
     * сразу, поэтому подтверждение берут из data-confirm самой формы —
     * в нём уже назван код изделия, и технолог видит, что именно
     * убирает из маршрута.
     */
    function initAppliedRemoval() {
        document
            .querySelectorAll('.tp-remove-form')
            .forEach(form => {
                form.addEventListener('submit', event => {
                    const message = form.dataset.confirm || '';

                    if (!window.confirm(message)) {
                        event.preventDefault();
                    }
                });
            });
    }

    /*
     * Graph arrows of the route.
     *
     * Размер блоков унифицирован: каждый узел получает габариты
     * самого большого блока (шаг 0), поэтому схема выглядит ровно.
     *
     * Маршрутизация стрелок:
     * - связи между соседними колонками рисуются прямыми линиями
     *   (горизонталь или диагональ) без изломов;
     * - дальние связи идут ортогонально по свободным коридорам
     *   между колонками (vert. часть строго в gap), а её
     *   горизонтальная часть ставится в ближайший свободный
     *   коридор между строками (freeY), чтобы не резать блоки;
     * - якоря входа/выхода на гранях блока упорядочены по высоте
     *   противоположного конца, поэтому стрелки сходятся в блок
     *   без пересечений у его граней;
     * - при >4 связях (SIDE_MAX) часть входов уходит на верхнюю
     *   и нижнюю грань блока;
     * - рёбра в одном коридоре между колонками разводятся
     *   параллельными каналами (CHANNEL_STEP), чтобы линии не
     *   совпадали.
     *
     * Edges come from data-edges ("0-1,1-2"), node rectangles are
     * measured from the rendered DOM.
     */
    function initGraphLinks() {
        const graph = document.querySelector('[data-tp-graph]');
        const svg = document.querySelector('[data-tp-graph-links]');

        if (!graph || !svg) {
            return;
        }

        const SVG_NS = 'http://www.w3.org/2000/svg';
        const SLOT_STEP = 12;
        const CHANNEL_STEP = 7;
        const GAP_MARGIN = 12;
        const STUB = 14;

        const draw = () => {
            /*
             * A previous pass may have shifted the chain tail: reset
             * the shift so that a redraw is idempotent. The shift
             * lives on .tp-node-border (the colored wrapper), not on
             * .tp-node — a transform on .tp-node would make it the
             * containing block of the position:fixed detail card.
             */
            graph.querySelectorAll('.tp-node.tp-chain-shift')
                .forEach(node => {
                    node.classList.remove('tp-chain-shift');

                    const border =
                        node.querySelector('.tp-node-border');

                    if (border) {
                        border.style.transform = '';
                    }
                });

            graph.style.paddingBottom = '';

            let box = graph.getBoundingClientRect();

            svg.setAttribute('viewBox',
                '0 0 ' + box.width + ' ' + box.height);

            svg.querySelectorAll('path.tp-link')
                .forEach(path => path.remove());

            const edges = (svg.dataset.edges || '')
                .split(',')
                .filter(Boolean)
                .map(pair => pair.split('-').map(Number))
                .filter(pair => pair.length === 2);

            /*
             * 0. Единый размер узлов: каждый блок получает
             * габариты самого большого, чтобы схема выглядела
             * ровно. Размер задаётся на .tp-node-border
             * (внешний контур фигуры), внутренняя
             * .tp-node-shape растягивается на 100%.
             */
            const nodeBorders = Array.from(
                graph.querySelectorAll('.tp-node-border')
            );

            nodeBorders.forEach(border => {
                border.style.width = '';
                border.style.height = '';
            });

            let uniformWidth = 0;
            let uniformHeight = 0;

            nodeBorders.forEach(border => {
                const rect = border.getBoundingClientRect();

                uniformWidth = Math.max(
                    uniformWidth, Math.ceil(rect.width)
                );
                uniformHeight = Math.max(
                    uniformHeight, Math.ceil(rect.height)
                );
            });

            if (uniformWidth > 0 && uniformHeight > 0) {
                nodeBorders.forEach(border => {
                    border.style.width = uniformWidth + 'px';
                    border.style.height = uniformHeight + 'px';
                });

                /*
                 * Блоки изменили габариты — пересчитываем
                 * размеры графа и viewBox, иначе координаты
                 * стрелок не совпадут с новым расположением.
                 */
                box = graph.getBoundingClientRect();

                svg.setAttribute('viewBox',
                    '0 0 ' + box.width + ' ' + box.height);
            }

            /*
             * 1. Rectangles of all nodes in graph coordinates.
             */
            const nodes = new Map();
            const items = [];
            const elements = new Map();

            graph.querySelectorAll('.tp-node').forEach(node => {
                const shape = node.querySelector('.tp-node-shape');

                if (!shape) {
                    return;
                }

                const rect = shape.getBoundingClientRect();
                const item = {
                    id: node.dataset.nodeId,
                    left: rect.left - box.left,
                    right: rect.right - box.left,
                    top: rect.top - box.top,
                    bottom: rect.bottom - box.top,
                    width: rect.width,
                    height: rect.height,
                    middle: rect.top + rect.height / 2 - box.top
                };

                nodes.set(item.id, item);
                items.push(item);
                elements.set(item.id, node);
            });

            const overlapsColumn = (a, b) =>
                a.left < b.right - 1 && a.right > b.left + 1;

            /*
             * 1b. Row alignment of straight chains: an edge with a
             * single outgoing and a single incoming connection joins
             * two nodes into one row; align their vertical centers
             * so the arrow between them is a straight line. The
             * shift goes on .tp-node-border, like the tail shift.
             */
            const outCount = new Map();
            const inCount = new Map();

            edges.forEach(pair => {
                const from = String(pair[0]);
                const to = String(pair[1]);

                if (!nodes.has(from) || !nodes.has(to)) {
                    return;
                }

                outCount.set(from, (outCount.get(from) || 0) + 1);
                inCount.set(to, (inCount.get(to) || 0) + 1);
            });

            const alignShift = new Map();

            edges.forEach(pair => {
                const from = String(pair[0]);
                const to = String(pair[1]);

                if ((outCount.get(from) || 0) !== 1
                    || (inCount.get(to) || 0) !== 1) {
                    return;
                }

                const delta = Math.round(
                    nodes.get(to).middle - nodes.get(from).middle
                );

                if (Math.abs(delta) < 2) {
                    return;
                }

                /*
                 * Both nodes move to the midpoint of the pair, so
                 * their centers match and the arrow is horizontal.
                 */
                const half = Math.round(delta / 2);

                alignShift.set(from, half);
                alignShift.set(to, -half);
            });

            alignShift.forEach((dy, id) => {
                const item = nodes.get(id);
                const element = elements.get(id);

                if (!element || !dy) {
                    return;
                }

                const collides = items.some(other =>
                    other.id !== id
                    && overlapsColumn(item, other)
                    && item.top + dy < other.bottom + 6
                    && item.bottom + dy > other.top - 6
                );

                if (collides) {
                    return;
                }

                const border = element.querySelector('.tp-node-border')
                    || element.querySelector('.tp-node-shape');

                element.classList.add('tp-chain-shift');
                border.style.transform = 'translateY(' + dy + 'px)';

                item.top += dy;
                item.bottom += dy;
                item.middle += dy;
            });

            /*
             * 1c. Vertical centering of the final chain tail.
             *
             * When the route ends in a consecutive line of operations
             * (each following the previous one) and that line sits
             * alone in its columns, it is dropped to the vertical
             * center of the graph: the arrows between them become
             * straight, and the arrows from the branching part
             * converge to the center. The shift is applied to
             * .tp-node-border (not .tp-node), because a transform on
             * .tp-node would make it the containing block of the
             * position:fixed detail card and break its placement.
             */
            const successors = new Map();
            const predecessors = new Map();

            edges.forEach(pair => {
                const from = String(pair[0]);
                const to = String(pair[1]);

                if (!nodes.has(from) || !nodes.has(to)) {
                    return;
                }

                if (!successors.has(from)) {
                    successors.set(from, []);
                }

                successors.get(from).push(to);

                if (!predecessors.has(to)) {
                    predecessors.set(to, []);
                }

                predecessors.get(to).push(from);
            });

            /*
             * Chain that ends at a sink: walk backwards from the sink
             * through the first predecessor until a root (an operation
             * with no predecessors). The result is ordered root → sink.
             */
            const chainTo = (sink) => {
                const chain = [];
                const seen = new Set();
                let current = sink;

                while (current && !seen.has(current)) {
                    seen.add(current);
                    chain.unshift(current);

                    const before = predecessors.get(current) || [];
                    current = before.length ? before[0] : null;
                }

                return chain;
            };

            let chain = [];

            nodes.forEach((item, id) => {
                if ((successors.get(id) || []).length) {
                    return;
                }

                const candidate = chainTo(id);

                if (candidate.length > chain.length) {
                    chain = candidate;
                }
            });

            /*
             * Tail of the chain: the operations after the last one
             * that sits in a dense column (more than one node). The
             * tail is shifted only when it spans several columns —
             * otherwise centering would collapse a vertical line
             * into a single point.
             */
            const columnSize = (id) => items.reduce(
                (count, other) => overlapsColumn(
                    nodes.get(id), other
                ) ? count + 1 : count,
                0
            );

            let tailStart = 0;

            for (let i = chain.length - 1; i >= 0; i--) {
                if (columnSize(chain[i]) > 1) {
                    tailStart = i + 1;
                    break;
                }
            }

            const tail = chain.slice(tailStart);
            const tailColumns = new Set(
                tail.map(id => Math.round(nodes.get(id).left))
            );

            if (tail.length && tailColumns.size > 1) {
                const centerY = box.height / 2;
                let overflow = 0;

                tail.forEach(id => {
                    const item = nodes.get(id);
                    const element = elements.get(id);

                    if (!element) {
                        return;
                    }

                    const shift = Math.round(centerY - item.middle);

                    if (shift <= 2) {
                        return;
                    }

                    /*
                     * No shift when it would overlap another node of
                     * the same column.
                     */
                    const collides = items.some(other =>
                        other.id !== id
                        && overlapsColumn(item, other)
                        && item.top + shift < other.bottom + 6
                        && item.bottom + shift > other.top - 6
                    );

                    if (collides) {
                        return;
                    }

                    /*
                     * The shift goes on the colored wrapper, so that
                     * the border and the inner shape move together;
                     * otherwise the wrapper would stay at the old
                     * place and look like a floating colored block.
                     */
                    const border = element.querySelector('.tp-node-border')
                        || element.querySelector('.tp-node-shape');

                    element.classList.add('tp-chain-shift');
                    border.style.transform = 'translateY(' + shift + 'px)';

                    overflow = Math.max(
                        overflow,
                        item.bottom + shift - (box.height - 10)
                    );
                });

                /*
                 * The shifted tail may stick out below the graph:
                 * grow the bottom padding so the wrapper does not
                 * clip it, then refresh the viewBox so the SVG layer
                 * matches the new graph size.
                 */
                if (overflow > 0) {
                    const current = parseFloat(
                        window.getComputedStyle(graph).paddingBottom
                    ) || 0;

                    graph.style.paddingBottom =
                        (current + overflow + 18) + 'px';
                }

                const finalBox = graph.getBoundingClientRect();

                svg.setAttribute('viewBox',
                    '0 0 ' + finalBox.width + ' ' + finalBox.height);

                /*
                 * Re-measure the shifted nodes so the arrows start
                 * from their new position.
                 */
                tail.forEach(id => {
                    const element = elements.get(id);

                    if (!element
                        || !element.classList.contains('tp-chain-shift')) {
                        return;
                    }

                    const shape = element.querySelector('.tp-node-shape');
                    const rect = shape.getBoundingClientRect();
                    const item = nodes.get(id);

                    item.top = rect.top - box.top;
                    item.bottom = rect.bottom - box.top;
                    item.middle = rect.top + rect.height / 2 - box.top;
                });
            }

            /*
             * 2. Column borders. A column is the set of nodes whose
             * horizontal ranges overlap; the vertical channel of a
             * link is placed in the gap between two neighboring
             * columns, so its exact borders matter.
             */
            const inSameColumn = (a, b) =>
                a.left < b.right - 1 && a.right > b.left + 1;

            const columnRight = (rect) => items.reduce(
                (max, other) => inSameColumn(rect, other)
                    ? Math.max(max, other.right)
                    : max,
                rect.right
            );

            const columnLeft = (rect) => items.reduce(
                (min, other) => inSameColumn(rect, other)
                    ? Math.min(min, other.left)
                    : min,
                rect.left
            );

            const nextColumnLeft = (rect) => items.reduce(
                (min, other) => other.left > rect.right + 1
                    ? Math.min(min, other.left)
                    : min,
                Infinity
            );

            const prevColumnRight = (rect) => items.reduce(
                (max, other) => other.right < rect.left - 1
                    ? Math.max(max, other.right)
                    : max,
                -Infinity
            );

            /*
             * 3. Helpers for horizontal segments: which y is free of
             * nodes between two x values.
             */
            const blocked = (xa, xb, y) => items.some(item =>
                item.left < xb - 2
                && item.right > xa + 2
                && y > item.top - 4
                && y < item.bottom + 4
            );

            const freeY = (xa, xb, y) => {
                if (!blocked(xa, xb, y)) {
                    return y;
                }

                let best = y;
                let bestDistance = Infinity;

                items.forEach(item => {
                    if (item.left >= xb - 2 || item.right <= xa + 2) {
                        return;
                    }

                    [item.top - 10, item.bottom + 10].forEach(candidate => {
                        const distance = Math.abs(candidate - y);

                        if (distance < bestDistance
                            && !blocked(xa, xb, candidate)) {
                            bestDistance = distance;
                            best = candidate;
                        }
                    });
                });

                return best;
            };

            /*
             * 4. Якоря входа и выхода на гранях узлов.
             *
             * Выходы ставятся на правую грань, входы — на
             * левую. Если у узла больше SIDE_MAX связей, часть
             * слотов уходит на верхнюю и нижнюю грань: линии
             * сходятся к блоку с разных сторон и не наезжают
             * друг на друга у одной кромки.
             */
            const SIDE_MAX = 4;

            const outgoing = new Map();
            const incoming = new Map();

            const push = (map, id, link) => {
                if (!map.has(id)) {
                    map.set(id, []);
                }

                map.get(id).push(link);
            };

            const edgeKey = (pair) => pair[0] + '-' + pair[1];

            edges.forEach(pair => {
                const from = nodes.get(String(pair[0]));
                const to = nodes.get(String(pair[1]));

                if (!from || !to) {
                    return;
                }

                push(outgoing, String(pair[0]),
                    { edge: edgeKey(pair), opposite: to });
                push(incoming, String(pair[1]),
                    { edge: edgeKey(pair), opposite: from });
            });

            /*
             * Якоря одного узла. links отсортированы по высоте
             * противоположного конца, чтобы линии сходились к
             * блоку без пересечений у его граней.
             */
            const buildAnchors = (rect, links, side) => {
                const total = links.length;
                const anchors = [];

                if (total <= SIDE_MAX) {
                    for (let i = 0; i < total; i++) {
                        anchors.push({
                            x: side === 'left'
                                ? rect.left : rect.right,
                            y: rect.middle
                                + (i - (total - 1) / 2) * SLOT_STEP,
                            side: 'edge'
                        });
                    }

                    return anchors;
                }

                /*
                 * Много связей: верхняя и нижняя грани получают
                 * хотя бы по одному слоту, остальные (до SIDE_MAX)
                 * остаются на боковой грани. Ссылки отсортированы
                 * по высоте цели: верхние цели идут через верх,
                 * нижние — через низ, средние — через бок.
                 */
                const edgeCount = Math.min(SIDE_MAX, total - 2);
                const rest = total - edgeCount;
                const topCount = Math.ceil(rest / 2);
                const bottomCount = rest - topCount;

                for (let i = 0; i < topCount; i++) {
                    anchors.push({
                        x: rect.left
                            + rect.width * (i + 1) / (topCount + 1),
                        y: rect.top,
                        side: 'top'
                    });
                }

                for (let i = 0; i < edgeCount; i++) {
                    anchors.push({
                        x: side === 'left'
                            ? rect.left : rect.right,
                        y: rect.middle
                            + (i - (edgeCount - 1) / 2) * SLOT_STEP,
                        side: 'edge'
                    });
                }

                for (let i = 0; i < bottomCount; i++) {
                    anchors.push({
                        x: rect.left
                            + rect.width * (i + 1) / (bottomCount + 1),
                        y: rect.bottom,
                        side: 'bottom'
                    });
                }

                return anchors;
            };

            const outAnchors = new Map();
            const inAnchors = new Map();

            nodes.forEach((item, id) => {
                const outLinks = (outgoing.get(id) || []).slice().sort(
                    (a, b) => a.opposite.middle - b.opposite.middle
                );

                outAnchors.set(id, {
                    links: outLinks,
                    anchors: buildAnchors(item, outLinks, 'right')
                });

                const inLinks = (incoming.get(id) || []).slice().sort(
                    (a, b) => a.opposite.middle - b.opposite.middle
                );

                inAnchors.set(id, {
                    links: inLinks,
                    anchors: buildAnchors(item, inLinks, 'left')
                });
            });

            const anchorFor = (store, id, edge) => {
                const entry = store.get(id);

                if (!entry || !entry.anchors.length) {
                    return null;
                }

                let index = entry.links.findIndex(
                    link => link.edge === edge
                );

                if (index < 0) {
                    index = 0;
                }

                return entry.anchors[index];
            };

            /*
             * 5. Маршрут каждого ребра.
             *
             * Приоритет — прямая линия без изломов: сначала
             * горизонталь, когда концам равна высота, затем
             * диагональ, если она не идёт по телам блоков.
             * Только когда прямая занята, включается
             * ортогональный обход через свободный коридор.
             */
            const segmentClear = (x1, y1, x2, y2) => {
                const steps = 24;

                for (let i = 2; i < steps - 1; i++) {
                    const t = i / steps;
                    const x = x1 + (x2 - x1) * t;
                    const y = y1 + (y2 - y1) * t;

                    if (blocked(x - 1, x + 1, y)) {
                        return false;
                    }
                }

                return true;
            };

            /*
             * Соседние колонки: между блоками нет промежуточной
             * колонки, поэтому обходу хватает одного канала.
             */
            const isNeighboring = (from, to) => {
                if (to.left <= from.right + 2) {
                    return false;
                }

                return !items.some(item =>
                    item.left > from.right + 2
                    && item.right < to.left - 2
                );
            };

            /*
             * Пересечение двух отрезков: знаковое тестирование
             * через векторное произведение. Нужно только для
             * прямых линий (ортогональные обходы идут по своим
             * коридорам и не пересекаются).
             */
            const cross = (ox, oy, ax, ay, bx, by) =>
                (ax - ox) * (by - oy) - (ay - oy) * (bx - ox);

            const segmentsIntersect = (a, b) => {
                const d1 = cross(b.x1, b.y1, b.x2, b.y2, a.x1, a.y1);
                const d2 = cross(b.x1, b.y1, b.x2, b.y2, a.x2, a.y2);
                const d3 = cross(a.x1, a.y1, a.x2, a.y2, b.x1, b.y1);
                const d4 = cross(a.x1, a.y1, a.x2, a.y2, b.x2, b.y2);

                return ((d1 > 0 && d2 < 0) || (d1 < 0 && d2 > 0))
                    && ((d3 > 0 && d4 < 0) || (d3 < 0 && d4 > 0));
            };

            const plans = [];

            edges.forEach(pair => {
                const from = nodes.get(String(pair[0]));
                const to = nodes.get(String(pair[1]));

                if (!from || !to) {
                    return;
                }

                const key = edgeKey(pair);
                const a = anchorFor(outAnchors, String(pair[0]), key);
                const b = anchorFor(inAnchors, String(pair[1]), key);

                if (!a || !b) {
                    return;
                }

                const x1 = a.x;
                const y1 = a.y;
                const x2 = b.x;
                const y2 = b.y;

                const plan = {
                    x1: x1,
                    x2: x2,
                    y1: y1,
                    y2: y2,
                    mode: 'diagonal'
                };

                /*
                 * Прямая линия без изломов: одна прямая от
                 * выхода к входу, если она не пересекает
                 * тела блоков. Так связи между соседними
                 * колонками и короткие связи через одну
                 * колонку остаются прямыми.
                 */
                if (x2 > x1 + 2
                    && segmentClear(x1, y1, x2, y2)) {
                    plan.mode = Math.abs(y1 - y2) < 2
                        ? 'horizontal' : 'diagonal';

                    plans.push(plan);
                    return;
                }

                /*
                 * Дальние колонки: прямая через несколько
                 * колонок пересекала бы линии и шла через
                 * пол-схемы, поэтому обход строится по
                 * свободным коридорам между колонками.
                 */
                const gapLeft = columnRight(from);
                const gapRight = nextColumnLeft(from);

                if (!Number.isFinite(gapRight)) {
                    plans.push(plan);
                    return;
                }

                const secondGapLeft = prevColumnRight(to);
                const secondGapRight = columnLeft(to);

                if (!Number.isFinite(secondGapLeft)) {
                    plans.push(plan);
                    return;
                }

                plan.mode = 'orthogonal';

                /*
                 * Выход с верхней/нижней грани сначала
                 * отводится наружу по вертикали, вход на
                 * верхнюю/нижнюю грань — так же снаружи.
                 */
                plan.sy = a.side === 'top' ? y1 - STUB
                    : a.side === 'bottom' ? y1 + STUB
                        : y1;
                plan.ty = b.side === 'top' ? y2 - STUB
                    : b.side === 'bottom' ? y2 + STUB
                        : y2;
                plan.tx = b.side === 'edge' ? x2 - 1 : x2;

                plan.channels = [
                    {
                        key: 'a' + Math.round(gapLeft),
                        base: (gapLeft + gapRight) / 2,
                        lo: gapLeft + GAP_MARGIN,
                        hi: gapRight - GAP_MARGIN,
                        x: (gapLeft + gapRight) / 2
                    }
                ];

                if (!isNeighboring(from, to)) {
                    plan.channels.push({
                        key: 'b' + Math.round(secondGapRight),
                        base: (secondGapLeft + secondGapRight) / 2,
                        lo: secondGapLeft + GAP_MARGIN,
                        hi: secondGapRight - GAP_MARGIN,
                        x: (secondGapLeft + secondGapRight) / 2
                    });
                }

                plans.push(plan);
            });

            /*
             * 6. Разведение каналов: вертикальные части рёбер,
             * попавшие в один и тот же промежуток между
             * колонками, ставятся параллельно со смещением,
             * чтобы их линии не совпадали.
             */
            const byKey = new Map();

            plans.forEach(plan => {
                if (!plan.channels) {
                    return;
                }

                plan.channels.forEach(channel => {
                    if (!byKey.has(channel.key)) {
                        byKey.set(channel.key, []);
                    }

                    byKey.get(channel.key).push(channel);
                });
            });

            byKey.forEach(channels => {
                const total = channels.length;

                channels.forEach((channel, index) => {
                    const offset = (index - (total - 1) / 2) * CHANNEL_STEP;

                    channel.x = Math.min(
                        Math.max(channel.base + offset, channel.lo),
                        channel.hi
                    );
                });
            });

            /*
             * 7. Разкраска пересечений.
             *
             * Прямые линии (horizontal/diagonal) пересекаются
             * между собой в свободном пространстве. Каждое
             * пересечение добавляет обоим рёбрам цвет из
             * палитры; цвет = сумма оттенков пересекающихся
             * линий, поэтому пересечение читается как отдельный
             * цвет, а не как «просто ещё одна линия».
             */
            const CROSS_COLORS = [
                '#e11d48', '#2563eb', '#059669', '#d97706',
                '#7c3aed', '#0891b2', '#db2777', '#65a30d'
            ];

            const lineSegments = [];

            plans.forEach((plan, index) => {
                if (plan.mode === 'horizontal'
                    || plan.mode === 'diagonal') {
                    lineSegments.push({
                        index: index,
                        x1: plan.x1,
                        y1: plan.y1,
                        x2: plan.x2 - 1,
                        y2: plan.y2
                    });
                }
            });

            const crossCount = new Map();

            for (let i = 0; i < lineSegments.length; i++) {
                for (let j = i + 1; j < lineSegments.length; j++) {
                    const a = lineSegments[i];
                    const b = lineSegments[j];

                    if (!segmentsIntersect(a, b)) {
                        continue;
                    }

                    crossCount.set(a.index,
                        (crossCount.get(a.index) || 0) + 1);
                    crossCount.set(b.index,
                        (crossCount.get(b.index) || 0) + 1);
                }
            }

            const crossColor = (index) => {
                const count = crossCount.get(index) || 0;

                if (!count) {
                    return null;
                }

                return CROSS_COLORS[(count - 1) % CROSS_COLORS.length];
            };

            /*
             * 8. Отрисовка.
             */
            plans.forEach((plan, planIndex) => {
                const path = document.createElementNS(SVG_NS, 'path');
                let d;

                if (plan.mode === 'horizontal') {
                    d = 'M ' + plan.x1 + ' ' + plan.y1
                        + ' H ' + (plan.x2 - 1);
                } else if (plan.mode === 'orthogonal') {
                    const firstX = plan.channels[0].x;
                    const secondX = plan.channels.length > 1
                        ? plan.channels[1].x : firstX;
                    const midY = freeY(
                        Math.min(firstX, secondX),
                        Math.max(firstX, secondX),
                        (plan.sy + plan.ty) / 2
                    );

                    d = 'M ' + plan.x1 + ' ' + plan.y1;

                    if (plan.sy !== plan.y1) {
                        d += ' V ' + plan.sy;
                    }

                    d += ' H ' + firstX
                        + ' V ' + midY;

                    if (secondX !== firstX) {
                        d += ' H ' + secondX;
                    }

                    d += ' V ' + plan.ty
                        + ' H ' + plan.tx;

                    if (plan.ty !== plan.y2) {
                        d += ' V ' + plan.y2;
                    }
                } else {
                    d = 'M ' + plan.x1 + ' ' + plan.y1
                        + ' L ' + (plan.x2 - 1) + ' ' + plan.y2;
                }

                path.setAttribute('class', 'tp-link');
                path.setAttribute('d', d);
                path.setAttribute('marker-end', 'url(#tp-arrow-head)');

                const color = crossColor(planIndex);

                if (color) {
                    path.style.stroke = color;
                    path.style.markerEnd =
                        'url(#tp-arrow-head-' + planIndex + ')';

                    /*
                     * Своя стрелка под цвет пересечения:
                     * marker наследует цвет path, поэтому
                     * дублируется в defs с тем же fill.
                     */
                    let defs = svg.querySelector('defs');

                    if (!defs) {
                        defs = document.createElementNS(SVG_NS, 'defs');
                        svg.prepend(defs);
                    }

                    const marker = document.createElementNS(SVG_NS, 'marker');

                    marker.setAttribute('id',
                        'tp-arrow-head-' + planIndex);
                    marker.setAttribute('viewBox', '0 0 10 10');
                    marker.setAttribute('refX', '9');
                    marker.setAttribute('refY', '5');
                    marker.setAttribute('markerWidth', '7');
                    marker.setAttribute('markerHeight', '7');
                    marker.setAttribute('orient',
                        'auto-start-reverse');

                    const head =
                        document.createElementNS(SVG_NS, 'path');

                    head.setAttribute('d', 'M 0 0 L 10 5 L 0 10 z');
                    head.setAttribute('fill', color);

                    marker.append(head);
                    defs.append(marker);
                }

                svg.append(path);
            });
        };

        const redrawLater = () => {
            window.requestAnimationFrame(draw);
        };

        redrawLater();

        if (document.fonts && document.fonts.ready) {
            document.fonts.ready.then(draw);
        }

        window.addEventListener('resize', redrawLater);
    }

    /*
     * Вынос карточки из прокручиваемого контейнера в fixed.
     *
     * .tp-graph-wrap имеет overflow-x: auto, а браузер при этом обрезает
     * содержимое и по вертикали — карточки верхнего ряда обрезаются.
     * position: fixed не пересекает overflow предков, поэтому при
     * наведении карточка получает fixed-позицию, рассчитанную по
     * координатам узла. При скролле и ресайзе позиция пересчитывается.
     */
    function initGraphTooltips() {
        var nodes = document.querySelectorAll('.tp-node');

        nodes.forEach(function (node) {
            var card = node.querySelector('.tp-node-card');

            if (!card) {
                return;
            }

            /*
             * Карточка скрыта opacity, а не display: она обязана
             * сохранять размеры, чтобы скрипт мог измерить её высоту
             * ДО показа и решить, ставить над узлом или под него.
             */
            var shown = false;

            function position() {
                var shape = node.querySelector('.tp-node-shape');
                if (!shape) return;

                var rect = shape.getBoundingClientRect();
                var cardH = card.offsetHeight;

                /*
                 * Пробуем поставить над узлом. Если не помещается —
                 * под узлом.
                 */
                var top = rect.top - 10 - cardH;

                if (top < 10) {
                    top = rect.bottom + 10;
                }

                var left = rect.left + rect.width / 2;

                card.style.top = top + 'px';
                card.style.left = left + 'px';
                card.style.transform = 'translateX(-50%)';
            }

            function show() {
                if (shown) return;
                shown = true;

                /*
                 * Даем браузеру отрисовать карточку (opacity: 1),
                 * чтобы offsetHeight был корректным.
                 */
                card.style.opacity = '1';
                position();
            }

            function hide() {
                if (!shown) return;
                shown = false;
                card.style.opacity = '';
                card.style.top = '';
                card.style.left = '';
                card.style.transform = '';
            }

            node.addEventListener('mouseenter', function () {
                card.style.position = 'fixed';
                show();
            });

            node.addEventListener('mouseleave', hide);

            window.addEventListener('scroll', position, true);
            window.addEventListener('resize', position);
        });
    }

    /*
     * Each builder module is independent: a failure in one (for
     * example a page without a picker) must not stop the graph 
     * arrows from being drawn.
     */
    function runSafely(init) {
        try {
            init();
        } catch (error) {
            if (window.console) {
                window.console.error(error);
            }
        }
    }

    /*
     * Cascading list filters on the tech-process list page:
     * product type → sensor class → classifier.
     * Only the type select is always visible; sensor class is shown
     * only when type = SENSOR; classifier options are narrowed by both.
     */
    function initIndexFilters() {
        const form = document.querySelector('[data-tp-filter-form]');
        if (!form) return;

        const typeSel    = form.querySelector('[data-tp-filter-type]');
        const sensorSel  = form.querySelector('[data-tp-filter-sensor-class]');
        const clfSel     = form.querySelector('[data-tp-filter-classifier]');

        if (!typeSel || !clfSel) return;

        function sync() {
            const typeVal = typeSel.value;

            /* Show sensor-class select only for SENSOR type */
            if (sensorSel) {
                sensorSel.hidden = typeVal !== 'SENSOR';
                if (typeVal !== 'SENSOR') sensorSel.value = '';
            }

            /* Narrow classifier options */
            const sensorVal = sensorSel ? sensorSel.value : '';
            Array.from(clfSel.options).forEach(opt => {
                if (!opt.value) { opt.hidden = false; return; }
                const pType  = opt.dataset.parentType || '';
                const pClass = opt.dataset.parentSensorClass || '';
                const matchType  = !typeVal  || pType === typeVal;
                const matchClass = !sensorVal || pClass === sensorVal;
                opt.hidden = !(matchType && matchClass);
            });
        }

        typeSel.addEventListener('change', sync);
        if (sensorSel) sensorSel.addEventListener('change', sync);

        /* Run once on page load to honour server-rendered selection */
        sync();
    }

    function init() {
        runSafely(initBuilder);
        runSafely(initProductPicker);
        runSafely(initDelete);
        runSafely(initAppliedRemoval);
        runSafely(initGraphLinks);
        runSafely(initGraphTooltips);
        runSafely(initIndexFilters);
    }

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', init, { once: true });
    } else {
        init();
    }
})();