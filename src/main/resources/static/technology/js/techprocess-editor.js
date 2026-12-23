(() => {
    'use strict';

    /*
     * Визуальный редактор схемы техпроцесса.
     *
     * Полотно хранит блоки операций (координаты) и стрелки между
     * ними (ортогональный маршрут и цвет). Операции и их поля
     * правятся в модальном окне: там же можно завести новую
     * операцию справочника.
     *
     * ВАЖНО: кириллица в этом файле не пишется — статика отдаётся
     * без charset. Все подписи и сообщения берутся из data-атрибутов
     * разметки и JSON, который сервер кладёт в #tp-editor-data.
     */

    const root = document.querySelector('[data-tp-editor]');
    const dataEl = document.getElementById('tp-editor-data');

    if (!root || !dataEl) {
        return;
    }

    let data;

    try {
        data = JSON.parse(dataEl.textContent);
    } catch (error) {
        return;
    }

    const T = root.dataset;
    const BASE = T.baseUrl || '';
    const SVG_NS = 'http://www.w3.org/2000/svg';
    const W = 196;
    const H = 84;
    const DEFAULT_COLOR = '#2563eb';

    const KITTING_TYPES = new Set([
        'KITTING',
        'KITTING_CELL',
        'KITTING_SUBASSEMBLY',
        'KITTING_ZNP',
        'KITTING_DEFECT_CELLS',
        'KITTING_DEFECT_UNITS',
        'KITTING_DEVICE'
    ]);

    const canvas = root.querySelector('[data-tpe-canvas]');
    const svg = root.querySelector('[data-tpe-svg]');
    const edgesLayer = root.querySelector('[data-tpe-edges]');
    const handlesLayer = root.querySelector('[data-tpe-handles]');
    const emptyHint = root.querySelector('[data-tpe-empty]');
    const hint = root.querySelector('[data-tpe-hint]');
    const messageBox = root.querySelector('[data-tpe-message]');
    const subtitle = root.querySelector('[data-tpe-subtitle]');
    const wrap = root.querySelector('.tp-editor-canvas-wrap');

    const addButton = root.querySelector('[data-tpe-add]');
    const linkButton = root.querySelector('[data-tpe-link]');
    const deleteButton = root.querySelector('[data-tpe-delete]');
    const saveButton = root.querySelector('[data-tpe-save]');

    const modal = root.querySelector('[data-tpe-modal]');
    const modalTitle = root.querySelector('[data-tpe-modal-title]');
    const modalSubmit = root.querySelector('[data-tpe-modal-submit]');
    const modalError = root.querySelector('[data-tpe-modal-error]');
    const tabs = root.querySelector('[data-tpe-tabs]');

    const tabExisting = root.querySelector('[data-tpe-tab="existing"]');
    const tabNew = root.querySelector('[data-tpe-tab="new"]');
    const paneExisting = root.querySelector('[data-tpe-pane="existing"]');
    const paneNew = root.querySelector('[data-tpe-pane="new"]');

    const filterUnit = root.querySelector('[data-tpe-filter-unit]');
    const filterType = root.querySelector('[data-tpe-filter-type]');
    const operationSelect = root.querySelector('[data-tpe-operation]');

    const newName = root.querySelector('[data-tpe-new-name]');
    const newType = root.querySelector('[data-tpe-new-type]');
    const newRole = root.querySelector('[data-tpe-new-role]');
    const newService = root.querySelector('[data-tpe-new-service]');
    const newUnit = root.querySelector('[data-tpe-new-unit]');
    const newNote = root.querySelector('[data-tpe-new-note]');

    const laborInput = root.querySelector('[data-tpe-labor]');
    const machineInput = root.querySelector('[data-tpe-machine]');
    const limitInput = root.querySelector('[data-tpe-limit]');
    const opNoteInput = root.querySelector('[data-tpe-op-note]');
    const workplacesBox = root.querySelector('[data-tpe-workplaces]');
    const paramsBox = root.querySelector('[data-tpe-params]');
    const addParamButton = root.querySelector('[data-tpe-add-param]');
    const paramTemplate = root.querySelector('[data-tpe-param-template]');
    const kittingBoxes = [...root.querySelectorAll('[data-tpe-kitting-box]')];
    const kittingSlotSelect = root.querySelector('[data-tpe-kitting-slot]');
    const kittingNameInput = root.querySelector('[data-tpe-kitting-name]');
    const kittingItemInput = root.querySelector('[data-tpe-kitting-item]');

    const nodes = new Map();
    const edges = [];
    const catalogById = new Map();
    const controlParamById = new Map();

    let kittingGroups = (data.kittingGroups || []).map(group => ({
        slot: group.slot,
        name: group.name || '',
        itemName: group.itemName || ''
    }));

    let selectedNodeId = null;
    let selectedEdgeIndex = -1;
    let currentColor = DEFAULT_COLOR;
    let linkMode = false;
    let linkFrom = null;
    let editingId = null;
    let activeTab = 'existing';

    /* ---------- Вспомогательные ---------- */

    function catalogOperation(operationId) {
        return catalogById.get(Number(operationId)) || null;
    }

    function shapeFor(typeCode) {
        switch (typeCode) {
            case 'TRANSFER':
                return 'parallelogram';
            case 'KIT_RECEIPT':
                return 'oval';
            case 'KITTING':
            case 'KITTING_CELL':
            case 'KITTING_SUBASSEMBLY':
            case 'KITTING_ZNP':
            case 'KITTING_DEFECT_CELLS':
            case 'KITTING_DEFECT_UNITS':
            case 'KITTING_DEVICE':
                return 'pentagon';
            case 'CONTROL':
                return 'octagon';
            case 'RECEIVING':
                return 'stadium';
            case 'DEVICE_RECEIPT':
                return 'hexagon';
            default:
                return 'rect';
        }
    }

    function showMessage(text, isError) {
        if (!messageBox) {
            return;
        }

        messageBox.textContent = text || '';
        messageBox.hidden = !text;
        messageBox.classList.toggle('success', !isError);
        messageBox.classList.toggle('danger', Boolean(isError));

        if (text) {
            messageBox.scrollIntoView({ block: 'nearest' });
        }
    }

    function showModalError(text) {
        if (!modalError) {
            return;
        }

        modalError.textContent = text || '';
        modalError.hidden = !text;
    }

    function updateSubtitle() {
        if (!subtitle) {
            return;
        }

        const parts = [];

        if (data.code) {
            parts.push(data.code);
        }

        if (data.productLabel) {
            parts.push(data.productLabel);
        }

        subtitle.textContent = parts.join(' · ');
    }

    function updateEmpty() {
        if (emptyHint) {
            emptyHint.hidden = nodes.size > 0;
        }
    }

    function resizeCanvas() {
        let maxX = 1600;
        let maxY = 1000;

        nodes.forEach(node => {
            maxX = Math.max(maxX, node.x + W + 200);
            maxY = Math.max(maxY, node.y + H + 200);
        });

        canvas.style.width = maxX + 'px';
        canvas.style.height = maxY + 'px';
    }

    /* ---------- Слои схемы ---------- */

    function parseLayout(raw) {
        if (!raw) {
            return { nodes: [], edges: [] };
        }

        try {
            const parsed = JSON.parse(raw);

            return {
                nodes: Array.isArray(parsed.nodes) ? parsed.nodes : [],
                edges: Array.isArray(parsed.edges) ? parsed.edges : []
            };
        } catch (error) {
            return { nodes: [], edges: [] };
        }
    }

    function createNode(op, x, y) {
        const catalog = catalogOperation(op.operationId);

        if (catalog) {
            op.name = op.name || catalog.name;
            op.typeCode = op.typeCode || catalog.typeCode;
            op.typeName = op.typeName || catalog.typeName;
            op.unitName = op.unitName || catalog.unitName;
        }

        op.workPlaceIds = (op.workPlaceIds || []).map(Number);
        op.controlParams = op.controlParams || [];

        const node = {
            op,
            x: Number(x) || 0,
            y: Number(y) || 0,
            el: null
        };

        node.el = buildNodeElement(node);
        canvas.append(node.el);
        nodes.set(Number(op.operationId), node);
        positionNode(node);
        resizeCanvas();
        updateEmpty();

        return node;
    }

    function positionNode(node) {
        node.el.style.left = node.x + 'px';
        node.el.style.top = node.y + 'px';
    }

    function formatMeta(op) {
        const parts = [];

        if (op.typeName) {
            parts.push(op.typeName);
        }

        if (op.laborHours != null) {
            parts.push(op.laborHours + ' ' + (T.textHours || ''));
        }

        if (op.dailyLimit != null) {
            parts.push(op.dailyLimit + ' ' + (T.textDay || ''));
        }

        return parts.join(' · ');
    }

    function buildNodeElement(node) {
        const op = node.op;
        const el = document.createElement('div');

        el.className = 'tpe-node tpe-shape-'
            + shapeFor(op.typeCode)
            + ' tpe-type-' + (op.typeCode || 'PRODUCTION');
        el.dataset.operationId = String(op.operationId);
        el.title = op.name || '';

        const border = document.createElement('div');
        border.className = 'tpe-node-border';

        const shape = document.createElement('div');
        shape.className = 'tpe-node-shape';

        const name = document.createElement('span');
        name.className = 'tpe-node-name';
        name.textContent = op.name || '';

        const meta = document.createElement('span');
        meta.className = 'tpe-node-meta';
        meta.textContent = formatMeta(op);

        shape.append(name, meta);
        border.append(shape);

        const remove = document.createElement('button');
        remove.type = 'button';
        remove.className = 'tpe-node-remove';
        remove.textContent = '×';
        remove.title = T.textNodeRemove || '';

        remove.addEventListener('pointerdown', event => {
            event.stopPropagation();
        });

        remove.addEventListener('click', event => {
            event.stopPropagation();
            removeNode(op.operationId);
        });

        el.append(border, remove);

        el.addEventListener('pointerdown', event => {
            if (event.button !== 0) {
                return;
            }

            if (linkMode) {
                event.preventDefault();
                handleLinkPick(op.operationId);
                return;
            }

            startNodeDrag(event, node);
        });

        el.addEventListener('dblclick', event => {
            if (linkMode) {
                return;
            }

            event.preventDefault();
            openModal(op.operationId);
        });

        return el;
    }

    function refreshNode(node) {
        const op = node.op;
        const el = node.el;

        el.className = 'tpe-node tpe-shape-'
            + shapeFor(op.typeCode)
            + ' tpe-type-' + (op.typeCode || 'PRODUCTION');
        el.title = op.name || '';
        el.querySelector('.tpe-node-name').textContent = op.name || '';
        el.querySelector('.tpe-node-meta').textContent = formatMeta(op);
    }

    /* ---------- Перетаскивание блока ---------- */

    function startNodeDrag(event, node) {
        const el = node.el;

        selectNode(node.op.operationId);

        const startX = event.clientX;
        const startY = event.clientY;
        const originX = node.x;
        const originY = node.y;

        el.setPointerCapture(event.pointerId);
        el.classList.add('is-dragging');

        const onMove = moveEvent => {
            node.x = Math.max(0, originX + moveEvent.clientX - startX);
            node.y = Math.max(0, originY + moveEvent.clientY - startY);

            positionNode(node);
            updateEdgesForNode(node.op.operationId);
        };

        const onUp = upEvent => {
            el.removeEventListener('pointermove', onMove);
            el.removeEventListener('pointerup', onUp);
            el.removeEventListener('pointercancel', onUp);
            el.classList.remove('is-dragging');

            try {
                el.releasePointerCapture(upEvent.pointerId);
            } catch (error) {
                /* захват уже снят */
            }

            resizeCanvas();
        };

        el.addEventListener('pointermove', onMove);
        el.addEventListener('pointerup', onUp);
        el.addEventListener('pointercancel', onUp);
    }

    /* ---------- Связи ---------- */

    function centerOf(node) {
        return [node.x + W / 2, node.y + H / 2];
    }

    function sidePoint(node, side) {
        switch (side) {
            case 'left':
                return [node.x, node.y + H / 2];
            case 'right':
                return [node.x + W, node.y + H / 2];
            case 'top':
                return [node.x + W / 2, node.y];
            default:
                return [node.x + W / 2, node.y + H];
        }
    }

    function closestSide(node, target, sides) {
        let best = null;
        let bestDistance = Infinity;

        sides.forEach(side => {
            const point = sidePoint(node, side);
            const distance = Math.hypot(
                point[0] - target[0],
                point[1] - target[1]
            );

            if (distance < bestDistance) {
                bestDistance = distance;
                best = point;
            }
        });

        return best;
    }

    function route(fromNode, toNode) {
        const from = centerOf(fromNode);
        const to = centerOf(toNode);

        let start;
        let end;
        let horizontal;

        if (to[0] - from[0] > W * 0.6) {
            start = sidePoint(fromNode, 'right');
            end = sidePoint(toNode, 'left');
            horizontal = true;
        } else if (to[1] - from[1] > H * 0.5) {
            start = sidePoint(fromNode, 'bottom');
            end = sidePoint(toNode, 'top');
            horizontal = false;
        } else if (from[1] - to[1] > H * 0.5) {
            start = sidePoint(fromNode, 'top');
            end = sidePoint(toNode, 'bottom');
            horizontal = false;
        } else {
            start = sidePoint(fromNode, 'right');
            end = sidePoint(toNode, 'left');
            horizontal = true;
        }

        if (horizontal) {
            const midX = (start[0] + end[0]) / 2;

            return [
                [start[0], start[1]],
                [midX, start[1]],
                [midX, end[1]],
                [end[0], end[1]]
            ];
        }

        const midY = (start[1] + end[1]) / 2;

        return [
            [start[0], start[1]],
            [start[0], midY],
            [end[0], midY],
            [end[0], end[1]]
        ];
    }

    function addEdge(from, to, color, points) {
        const fromNode = nodes.get(Number(from));
        const toNode = nodes.get(Number(to));

        if (!fromNode || !toNode || Number(from) === Number(to)) {
            return;
        }

        const routePoints = points && points.length >= 2
            ? points.map(point => [Number(point[0]), Number(point[1])])
            : route(fromNode, toNode);

        edges.push({
            from: Number(from),
            to: Number(to),
            color: color || DEFAULT_COLOR,
            points: routePoints
        });

        drawEdges();
    }

    function updateEdgesForNode(operationId) {
        let changed = false;

        edges.forEach(edge => {
            if (edge.from === operationId) {
                const fromNode = nodes.get(operationId);
                const reference = edge.points[1] || centerOf(nodes.get(edge.to));
                const point = closestSide(
                    fromNode,
                    reference,
                    ['right', 'bottom', 'top']
                );

                edge.points[0] = point;
                changed = true;
            }

            if (edge.to === operationId) {
                const toNode = nodes.get(operationId);
                const reference = edge.points[edge.points.length - 2]
                    || centerOf(nodes.get(edge.from));
                const point = closestSide(
                    toNode,
                    reference,
                    ['left', 'top', 'bottom']
                );

                edge.points[edge.points.length - 1] = point;
                changed = true;
            }

            if (changed && edge.points.length === 4) {
                orthogonalize(edge.points);
            }
        });

        if (changed) {
            drawEdges();
        }
    }

    /*
     * Средний отрезок маршрута всегда остаётся ортогональным:
     * при сдвиге концов подтягиваем к ним углы излома.
     */
    function orthogonalize(points) {
        const p0 = points[0];
        const p1 = points[1];
        const p2 = points[2];
        const p3 = points[3];

        if (Math.abs(p1[0] - p2[0]) < 1) {
            p1[1] = p0[1];
            p2[1] = p3[1];
        } else if (Math.abs(p1[1] - p2[1]) < 1) {
            p1[0] = p0[0];
            p2[0] = p3[0];
        }
    }

    function arrowHead(points) {
        const size = 10;
        const half = 5;
        const last = points[points.length - 1];
        const previous = points[points.length - 2];
        const dx = last[0] - previous[0];
        const dy = last[1] - previous[1];
        const length = Math.hypot(dx, dy) || 1;
        const ux = dx / length;
        const uy = dy / length;
        const baseX = last[0] - ux * size;
        const baseY = last[1] - uy * size;

        return [
            last[0] + ',' + last[1],
            (baseX - uy * half) + ',' + (baseY + ux * half),
            (baseX + uy * half) + ',' + (baseY - ux * half)
        ].join(' ');
    }

    function drawEdges() {
        edgesLayer.replaceChildren();

        edges.forEach((edge, index) => {
            const pointString = edge.points
                .map(point => point[0] + ',' + point[1])
                .join(' ');

            const group = document.createElementNS(SVG_NS, 'g');
            group.setAttribute(
                'class',
                'tpe-link' + (index === selectedEdgeIndex ? ' is-selected' : '')
            );

            const hit = document.createElementNS(SVG_NS, 'polyline');
            hit.setAttribute('points', pointString);
            hit.setAttribute('class', 'tpe-link-hit');
            hit.addEventListener('pointerdown', event => {
                event.stopPropagation();
                selectEdge(index);
            });

            const line = document.createElementNS(SVG_NS, 'polyline');
            line.setAttribute('points', pointString);
            line.setAttribute('class', 'tpe-link-line');
            line.setAttribute('stroke', edge.color || DEFAULT_COLOR);

            const head = document.createElementNS(SVG_NS, 'polygon');
            head.setAttribute('points', arrowHead(edge.points));
            head.setAttribute('class', 'tpe-link-head');
            head.setAttribute('fill', edge.color || DEFAULT_COLOR);

            group.append(hit, line, head);
            edgesLayer.append(group);
        });

        drawHandles();
    }

    function drawHandles() {
        handlesLayer.replaceChildren();

        if (selectedEdgeIndex < 0) {
            return;
        }

        const edge = edges[selectedEdgeIndex];

        if (!edge || edge.points.length < 3) {
            return;
        }

        for (let index = 1; index < edge.points.length - 1; index++) {
            const point = edge.points[index];
            const circle = document.createElementNS(SVG_NS, 'circle');

            circle.setAttribute('cx', point[0]);
            circle.setAttribute('cy', point[1]);
            circle.setAttribute('r', 6);
            circle.setAttribute('class', 'tpe-handle');

            circle.addEventListener('pointerdown', event => {
                startHandleDrag(event, edge);
            });

            handlesLayer.append(circle);
        }
    }

    function startHandleDrag(event, edge) {
        event.stopPropagation();
        event.preventDefault();

        if (edge.points.length !== 4) {
            return;
        }

        const startX = event.clientX;
        const startY = event.clientY;
        const p1 = edge.points[1];
        const p2 = edge.points[2];
        const verticalSegment = Math.abs(p1[0] - p2[0]) < 1;
        const originX = p1[0];
        const originY = p1[1];

        const onMove = moveEvent => {
            const dx = moveEvent.clientX - startX;
            const dy = moveEvent.clientY - startY;

            if (verticalSegment) {
                p1[0] = originX + dx;
                p2[0] = originX + dx;
            } else {
                p1[1] = originY + dy;
                p2[1] = originY + dy;
            }

            drawEdges();
        };

        const onUp = () => {
            window.removeEventListener('pointermove', onMove);
            window.removeEventListener('pointerup', onUp);
            window.removeEventListener('pointercancel', onUp);
        };

        window.addEventListener('pointermove', onMove);
        window.addEventListener('pointerup', onUp);
        window.addEventListener('pointercancel', onUp);
    }

    /* ---------- Выделение ---------- */

    function clearSelection() {
        selectedNodeId = null;
        selectedEdgeIndex = -1;

        nodes.forEach(node => {
            node.el.classList.remove('is-selected');
        });

        drawEdges();
    }

    function selectNode(operationId) {
        selectedEdgeIndex = -1;
        selectedNodeId = operationId;

        nodes.forEach(node => {
            node.el.classList.toggle(
                'is-selected',
                Number(node.op.operationId) === Number(operationId)
            );
        });

        drawEdges();
    }

    function selectEdge(index) {
        selectedNodeId = null;
        selectedEdgeIndex = index;

        nodes.forEach(node => {
            node.el.classList.remove('is-selected');
        });

        drawEdges();
    }

    function removeNode(operationId) {
        if (nodes.size > 0 && !window.confirm(T.textConfirmNode || '')) {
            return;
        }

        for (let index = edges.length - 1; index >= 0; index--) {
            if (edges[index].from === operationId
                || edges[index].to === operationId) {
                edges.splice(index, 1);
            }
        }

        const node = nodes.get(operationId);

        if (node) {
            node.el.remove();
            nodes.delete(operationId);
        }

        if (selectedNodeId === operationId) {
            selectedNodeId = null;
        }

        selectedEdgeIndex = -1;
        updateEmpty();
        resizeCanvas();
        drawEdges();
    }

    function removeSelected() {
        if (selectedEdgeIndex >= 0) {
            if (!window.confirm(T.textConfirmEdge || '')) {
                return;
            }

            edges.splice(selectedEdgeIndex, 1);
            selectedEdgeIndex = -1;
            drawEdges();
            return;
        }

        if (selectedNodeId != null) {
            removeNode(selectedNodeId);
        }
    }

    /* ---------- Режим добавления связи ---------- */

    function toggleLinkMode(force) {
        linkMode = typeof force === 'boolean' ? force : !linkMode;
        linkFrom = null;

        canvas.classList.toggle('is-linking', linkMode);
        linkButton.classList.toggle('is-active', linkMode);

        hint.textContent = linkMode ? (T.textLinkMode || '') : '';
    }

    function handleLinkPick(operationId) {
        if (!linkFrom) {
            linkFrom = operationId;
            selectNode(operationId);
            hint.textContent = T.textLinkTarget || '';
            return;
        }

        if (linkFrom !== operationId
            && !edges.some(edge =>
                edge.from === linkFrom && edge.to === operationId)) {
            addEdge(linkFrom, operationId, currentColor, null);
        }

        toggleLinkMode(false);
        clearSelection();
    }

    /* ---------- Модальное окно ---------- */

    function emptyOptionOf(select) {
        const first = select.options[0];

        if (!first) {
            return new Option('', '');
        }

        return first.cloneNode(true);
    }

    function initCatalogSelects() {
        data.units.forEach(unit => {
            filterUnit.append(new Option(unit.name, String(unit.id)));
        });

        data.operationTypes.forEach(type => {
            filterType.append(new Option(type.name, String(type.id)));
        });

        data.operationTypes.forEach(type => {
            newType.append(new Option(type.name, String(type.id)));
        });

        data.executorRoles.forEach(role => {
            newRole.append(new Option(role.name, String(role.id)));
        });

        data.services.forEach(service => {
            newService.append(new Option(service.name, String(service.id)));
        });

        data.organizationUnits.forEach(unit => {
            const option = new Option(unit.name, String(unit.id));

            option.dataset.serviceId = unit.serviceId == null
                ? ''
                : String(unit.serviceId);

            newUnit.append(option);
        });

        for (let slot = 1; slot <= 10; slot++) {
            kittingSlotSelect.append(
                new Option(
                    (T.textGroup || '') + ' ' + slot,
                    String(slot)
                )
            );
        }
    }

    function fillOperationSelect() {
        const current = operationSelect.value;
        const unitValue = filterUnit.value;
        const typeValue = filterType.value;

        operationSelect.replaceChildren(emptyOptionOf(operationSelect));

        data.catalogOperations.forEach(op => {
            if (unitValue && String(op.unitId) !== unitValue) {
                return;
            }

            if (typeValue && String(op.typeId) !== typeValue) {
                return;
            }

            const label = op.name
                + (op.unitName ? ' - ' + op.unitName : '');

            operationSelect.append(new Option(label, String(op.id)));
        });

        if ([...operationSelect.options].some(o => o.value === current)) {
            operationSelect.value = current;
        }
    }

    function syncNewUnitOptions() {
        const serviceValue = newService.value;

        [...newUnit.options].forEach(option => {
            if (!option.value) {
                option.hidden = false;
                return;
            }

            option.hidden = Boolean(serviceValue)
                && option.dataset.serviceId !== serviceValue;
        });

        const chosen = newUnit.options[newUnit.selectedIndex];

        if (chosen && chosen.hidden) {
            newUnit.value = '';
        }
    }

    function fillWorkplaces(selectedIds) {
        const selected = new Set((selectedIds || []).map(Number));

        workplacesBox.replaceChildren();

        data.workPlaces.forEach(place => {
            const label = document.createElement('label');
            const input = document.createElement('input');

            input.type = 'checkbox';
            input.value = String(place.id);
            input.checked = selected.has(Number(place.id));
            input.dataset.tpeWorkplace = '1';

            label.append(
                input,
                document.createTextNode(
                    place.code + ' - ' + place.name
                )
            );

            workplacesBox.append(label);
        });
    }

    function configureParamRow(row) {
        const kindSelect = row.querySelector('[data-tpe-param-kind]');
        const valueSelect = row.querySelector('[data-tpe-param-value]');
        const textInput = row.querySelector('[data-tpe-param-text]');
        const folderInput = row.querySelector('[data-tpe-param-folder]');
        const countInput = row.querySelector('[data-tpe-param-count]');

        const param = controlParamById.get(Number(kindSelect.value));

        const showValue = Boolean(param)
            && (param.cellMode || param.type === 'LIST');
        const showText = Boolean(param)
            && !param.cellMode
            && !param.fileMode
            && param.type !== 'LIST';
        const showFiles = Boolean(param) && param.fileMode;

        valueSelect.hidden = !showValue;
        textInput.hidden = !showText;
        folderInput.hidden = !showFiles;
        countInput.hidden = !showFiles;

        if (!param) {
            valueSelect.replaceChildren(emptyOptionOf(valueSelect));
            return;
        }

        if (showValue) {
            const current = valueSelect.value;

            valueSelect.replaceChildren(emptyOptionOf(valueSelect));

            const options = param.cellMode
                ? data.cellOptions.map(cell => ({
                    id: cell.id,
                    name: cell.label
                }))
                : (param.values || []);

            options.forEach(option => {
                valueSelect.append(
                    new Option(option.name, String(option.id))
                );
            });

            if ([...valueSelect.options].some(o => o.value === current)) {
                valueSelect.value = current;
            }
        }
    }

    function addParamRow(paramItem) {
        const fragment = paramTemplate.content.cloneNode(true);
        const row = fragment.querySelector('[data-tpe-param-row]');
        const kindSelect = row.querySelector('[data-tpe-param-kind]');

        data.controlParams.forEach(param => {
            kindSelect.append(new Option(param.name, String(param.id)));
        });

        if (paramItem && paramItem.controlParamId) {
            kindSelect.value = String(paramItem.controlParamId);
        }

        configureParamRow(row);

        if (paramItem) {
            const param = controlParamById.get(
                Number(paramItem.controlParamId)
            );

            const valueSelect = row.querySelector('[data-tpe-param-value]');
            const textInput = row.querySelector('[data-tpe-param-text]');
            const folderInput = row.querySelector('[data-tpe-param-folder]');
            const countInput = row.querySelector('[data-tpe-param-count]');
            const mandatory = row.querySelector('[data-tpe-param-mandatory]');

            if (param && param.cellMode && paramItem.cellClassifierId) {
                valueSelect.value = String(paramItem.cellClassifierId);
            } else if (param && param.type === 'LIST'
                && paramItem.controlParamValueId) {
                valueSelect.value = String(paramItem.controlParamValueId);
            }

            if (paramItem.textValue) {
                textInput.value = paramItem.textValue;
            }

            if (paramItem.fileFolderPath) {
                folderInput.value = paramItem.fileFolderPath;
            }

            if (paramItem.fileCount) {
                countInput.value = paramItem.fileCount;
            }

            mandatory.checked = Boolean(paramItem.mandatory);
        }

        kindSelect.addEventListener('change', () => {
            const valueSelect = row.querySelector('[data-tpe-param-value]');

            valueSelect.value = '';
            configureParamRow(row);
        });

        row.querySelector('[data-tpe-param-remove]')
            .addEventListener('click', () => row.remove());

        paramsBox.append(row);
    }

    function collectParams() {
        const result = [];

        [...paramsBox.querySelectorAll('[data-tpe-param-row]')]
            .forEach(row => {
                const kindValue = row.querySelector('[data-tpe-param-kind]').value;

                if (!kindValue) {
                    return;
                }

                const param = controlParamById.get(Number(kindValue));

                if (!param) {
                    return;
                }

                const item = {
                    controlParamId: Number(kindValue),
                    mandatory: row.querySelector(
                        '[data-tpe-param-mandatory]'
                    ).checked
                };

                const valueSelect = row.querySelector('[data-tpe-param-value]');
                const textInput = row.querySelector('[data-tpe-param-text]');
                const folderInput = row.querySelector('[data-tpe-param-folder]');
                const countInput = row.querySelector('[data-tpe-param-count]');

                if (param.cellMode) {
                    item.cellClassifierId = valueSelect.value
                        ? Number(valueSelect.value)
                        : null;
                } else if (param.fileMode) {
                    item.fileFolderPath = folderInput.value.trim();
                    item.fileCount = countInput.value
                        ? Number(countInput.value)
                        : null;
                } else if (param.type === 'LIST') {
                    item.controlParamValueId = valueSelect.value
                        ? Number(valueSelect.value)
                        : null;
                } else {
                    item.textValue = textInput.value.trim();
                }

                result.push(item);
            });

        return result;
    }

    function syncKittingBox() {
        const typeCode = selectedTypeCode();
        const visible = KITTING_TYPES.has(typeCode || '');

        kittingBoxes.forEach(box => {
            box.hidden = !visible;
        });

        if (visible && !kittingSlotSelect.value) {
            kittingSlotSelect.value = '1';
            syncKittingFieldsFromSlot();
        }
    }

    function syncKittingFieldsFromSlot() {
        const slot = Number(kittingSlotSelect.value);
        const group = kittingGroups.find(item => item.slot === slot);

        kittingNameInput.value = group ? (group.name || '') : '';
        kittingItemInput.value = group ? (group.itemName || '') : '';
    }

    function storeKittingGroup() {
        if (!kittingSlotSelect.value) {
            return;
        }

        const slot = Number(kittingSlotSelect.value);
        const group = kittingGroups.find(item => item.slot === slot);

        if (group) {
            group.name = kittingNameInput.value.trim();
            group.itemName = kittingItemInput.value.trim();
        }
    }

    function selectedTypeCode() {
        if (editingId != null) {
            const node = nodes.get(Number(editingId));

            return node ? node.op.typeCode : null;
        }

        if (activeTab === 'new') {
            const typeId = Number(newType.value);
            const type = (data.operationTypes || [])
                .find(item => Number(item.id) === typeId);

            return type ? type.code : null;
        }

        const catalog = catalogOperation(operationSelect.value);

        return catalog ? catalog.typeCode : null;
    }

    function setActiveTab(tab) {
        activeTab = tab;

        tabExisting.classList.toggle('is-active', tab === 'existing');
        tabNew.classList.toggle('is-active', tab === 'new');
        paneExisting.hidden = tab !== 'existing';
        paneNew.hidden = tab !== 'new';

        syncKittingBox();
    }

    function resetModal() {
        editingId = null;
        showModalError('');
        modalTitle.textContent = T.textAddTitle || '';
        modalSubmit.textContent = T.textAddSubmit || '';

        tabs.hidden = false;
        operationSelect.disabled = false;

        filterUnit.value = '';
        filterType.value = '';
        operationSelect.value = '';
        newName.value = '';
        newType.value = '';
        newRole.value = '';
        newService.value = '';
        newUnit.value = '';
        newNote.value = '';

        laborInput.value = '1';
        machineInput.value = '1';
        limitInput.value = '8';
        opNoteInput.value = '';

        fillOperationSelect();
        syncNewUnitOptions();
        fillWorkplaces([]);
        paramsBox.replaceChildren();
        kittingSlotSelect.value = '';
        kittingNameInput.value = '';
        kittingItemInput.value = '';

        setActiveTab('existing');
        syncKittingBox();
    }

    function openModal(operationId) {
        resetModal();

        if (operationId == null) {
            modal.hidden = false;
            return;
        }

        const node = nodes.get(Number(operationId));

        if (!node) {
            return;
        }

        editingId = Number(operationId);

        modalTitle.textContent = T.textEditTitle || '';
        modalSubmit.textContent = T.textEditSubmit || '';
        tabs.hidden = true;

        filterUnit.value = '';
        filterType.value = '';
        fillOperationSelect();
        operationSelect.value = String(operationId);
        operationSelect.disabled = true;

        paneExisting.hidden = false;
        paneNew.hidden = true;
        activeTab = 'existing';

        const op = node.op;

        laborInput.value = op.laborHours != null ? op.laborHours : '1';
        machineInput.value = op.machineHours != null ? op.machineHours : '1';
        limitInput.value = op.dailyLimit != null ? op.dailyLimit : '8';
        opNoteInput.value = op.note || '';

        fillWorkplaces(op.workPlaceIds || []);

        paramsBox.replaceChildren();
        (op.controlParams || []).forEach(param => addParamRow(param));

        kittingSlotSelect.value = op.kittingGroupSlot
            ? String(op.kittingGroupSlot)
            : '1';
        syncKittingFieldsFromSlot();
        syncKittingBox();

        modal.hidden = false;
    }

    function closeModal() {
        modal.hidden = true;
        editingId = null;
    }

    function modalWorkplaceIds() {
        return [...workplacesBox.querySelectorAll('[data-tpe-workplace]')]
            .filter(input => input.checked)
            .map(input => Number(input.value));
    }

    function createOperationFromModal() {
        const form = {
            operationName: newName.value.trim(),
            operationTypeId: newType.value ? Number(newType.value) : null,
            executorRoleId: newRole.value ? Number(newRole.value) : null,
            serviceId: newService.value ? Number(newService.value) : null,
            organizationUnitId: newUnit.value ? Number(newUnit.value) : null,
            note: newNote.value.trim() || null
        };

        if (!form.operationName) {
            return Promise.reject(new Error(T.textNameRequired || ''));
        }

        if (!form.operationTypeId) {
            return Promise.reject(new Error(T.textTypeRequired || ''));
        }

        if (!form.executorRoleId) {
            return Promise.reject(new Error(T.textRoleRequired || ''));
        }

        if (!form.serviceId) {
            return Promise.reject(new Error(T.textServiceRequired || ''));
        }

        return apiPost(T.operationUrl, form).then(body => {
            if (!body.ok) {
                throw new Error(body.message || T.textErrorSave || '');
            }

            const created = {
                id: body.id,
                name: body.name,
                typeCode: body.typeCode,
                typeName: body.typeName,
                unitName: body.unitName
            };

            catalogById.set(Number(created.id), {
                id: created.id,
                name: created.name,
                typeCode: created.typeCode,
                typeName: created.typeName,
                unitName: created.unitName
            });
            data.catalogOperations.push(catalogById.get(Number(created.id)));

            return created;
        });
    }

    function submitModal() {
        showModalError('');

        const labor = Number(laborInput.value);
        const machine = Number(machineInput.value);
        const limit = Number(limitInput.value);

        if (!(labor > 0) || !(machine > 0) || !(limit >= 1)) {
            showModalError(T.textInvalid || '');
            return;
        }

        const workplaceIds = modalWorkplaceIds();

        if (workplaceIds.length === 0) {
            showModalError(T.textWorkplaceRequired || '');
            return;
        }

        const needKitting = KITTING_TYPES.has(selectedTypeCode() || '');
        const kittingSlot = needKitting && kittingSlotSelect.value
            ? Number(kittingSlotSelect.value)
            : null;

        if (needKitting && !kittingSlot) {
            showModalError(T.textKittingRequired || '');
            return;
        }

        if (needKitting) {
            storeKittingGroup();
        }

        const resolveOperation = () => {
            if (editingId != null) {
                const node = nodes.get(editingId);

                return Promise.resolve(node.op);
            }

            if (activeTab === 'new') {
                return createOperationFromModal().then(created => ({
                    operationId: created.id,
                    name: created.name,
                    typeCode: created.typeCode,
                    typeName: created.typeName,
                    unitName: created.unitName
                }));
            }

            const catalog = catalogOperation(operationSelect.value);

            if (!catalog) {
                return Promise.reject(new Error(T.textOperationRequired || ''));
            }

            return Promise.resolve({
                operationId: catalog.id,
                name: catalog.name,
                typeCode: catalog.typeCode,
                typeName: catalog.typeName,
                unitName: catalog.unitName
            });
        };

        resolveOperation()
            .then(base => {
                const op = {
                    operationId: Number(base.operationId),
                    name: base.name,
                    typeCode: base.typeCode,
                    typeName: base.typeName,
                    unitName: base.unitName,
                    laborHours: labor,
                    machineHours: machine,
                    dailyLimit: limit,
                    note: opNoteInput.value.trim(),
                    kittingGroupSlot: kittingSlot,
                    workPlaceIds: workplaceIds,
                    predecessorOperationIds: editingId != null
                        ? (base.predecessorOperationIds || [])
                        : [],
                    controlParams: collectParams()
                };

                if (editingId != null) {
                    const node = nodes.get(editingId);

                    node.op = op;
                    refreshNode(node);
                } else {
                    if (nodes.has(op.operationId)) {
                        throw new Error(T.textOperationRequired || '');
                    }

                    const wrapRect = wrap.getBoundingClientRect();
                    const columns = Math.max(1, Math.floor(wrapRect.width / 240));
                    const index = nodes.size;
                    const x = wrap.scrollLeft + 60
                        + (index % columns) * 230;
                    const y = wrap.scrollTop + 60
                        + Math.floor(index / columns) * 150;

                    createNode(op, x, y);
                }

                closeModal();
            })
            .catch(error => {
                showModalError(error.message || T.textErrorSave || '');
            });
    }

    function apiPost(url, body) {
        const headers = {
            'Content-Type': 'application/json',
            'Accept': 'application/json'
        };

        if (T.csrfHeader && T.csrfToken) {
            headers[T.csrfHeader] = T.csrfToken;
        }

        return fetch(url, {
            method: 'POST',
            headers: headers,
            body: JSON.stringify(body)
        }).then(response => {
            if (!response.ok) {
                throw new Error(T.textErrorSave || '');
            }

            return response.json();
        });
    }

    /* ---------- Сохранение схемы ---------- */

    function buildPayload() {
        const operations = [];

        nodes.forEach(node => {
            const op = node.op;

            operations.push({
                operationId: op.operationId,
                laborHours: op.laborHours,
                machineHours: op.machineHours,
                dailyLimit: op.dailyLimit,
                note: op.note || '',
                kittingGroupSlot: op.kittingGroupSlot || null,
                workPlaceIds: op.workPlaceIds || [],
                predecessorOperationIds: edges
                    .filter(edge => edge.to === op.operationId)
                    .map(edge => edge.from),
                controlParams: op.controlParams || []
            });
        });

        return {
            processId: data.processId || null,
            code: data.code,
            productClassifierId: data.productClassifierId,
            note: data.note || '',
            version: data.version || null,
            operations: operations,
            layout: {
                nodes: [...nodes.values()].map(node => ({
                    operationId: node.op.operationId,
                    x: Math.round(node.x),
                    y: Math.round(node.y)
                })),
                edges: edges.map(edge => ({
                    from: edge.from,
                    to: edge.to,
                    color: edge.color,
                    points: edge.points.map(point => [
                        Math.round(point[0]),
                        Math.round(point[1])
                    ])
                }))
            },
            kittingGroups: kittingGroups.map(group => ({
                slot: group.slot,
                name: group.name || null,
                itemName: group.itemName || null
            })),
            mainSensorGroupSlot: data.mainSensorGroupSlot || null,
            mainSystemGroupSlot: data.mainSystemGroupSlot || null
        };
    }

    function saveSchema(createNew) {
        showMessage('', false);

        if (nodes.size === 0) {
            showMessage(T.textInvalid || '', true);
            return;
        }

        const payload = buildPayload();
        payload.createNew = Boolean(createNew);

        const url = data.mode === 'create'
            ? T.createUrl
            : BASE + '/' + data.processId + '/editor/save';

        saveButton.disabled = true;
        const previousLabel = saveButton.textContent;
        saveButton.textContent = T.textSaving || previousLabel;

        apiPost(url, payload)
            .then(body => {
                /*
                 * Маршрут занят заказами, а состав или связи изменены:
                 * сервер предлагает сохранить изменения как новый
                 * техпроцесс. Спрашиваем технолога и при согласии
                 * повторяем отправку с флагом createNew.
                 */
                if (body.needNewProcess && !payload.createNew) {
                    saveButton.disabled = false;
                    saveButton.textContent = previousLabel;

                    const question = body.message
                        || T.textNeedNewProcess
                        || '';

                    if (window.confirm(question)) {
                        saveSchema(true);
                    }

                    return;
                }

                if (!body.ok) {
                    throw new Error(body.message || T.textErrorSave || '');
                }

                if (data.mode === 'create') {
                    const created = body.data || {};

                    if (created.processId) {
                        window.location.assign(
                            BASE + '/' + created.processId + '/view'
                        );
                    } else {
                        window.location.assign(BASE);
                    }

                    return;
                }

                const info = body.data || {};

                if (info.stayOnPage) {
                    /*
                     * Визуальная правка: остаёмся на схеме и
                     * показываем подтверждение — перерисовывать
                     * страницу незачем.
                     */
                    showMessage(body.message || T.textSaved || '', false);
                    return;
                }

                /*
                 * Изменение по сути или сохранение нового ТП:
                 * переходим на страницу маршрута. Если создан новый —
                 * его номер пришёл в body.data.processId.
                 */
                window.location.assign(
                    BASE + '/' + (info.processId || data.processId) + '/view'
                );
            })
            .catch(error => {
                showMessage(error.message || T.textErrorSave || '', true);
            })
            .finally(() => {
                saveButton.disabled = false;
                saveButton.textContent = previousLabel;
            });
    }

    /* ---------- Инициализация ---------- */

    function init() {
        (data.catalogOperations || []).forEach(op => {
            catalogById.set(Number(op.id), op);
        });

        (data.controlParams || []).forEach(param => {
            controlParamById.set(Number(param.id), param);
        });

        updateSubtitle();
        initCatalogSelects();
        fillOperationSelect();

        const layout = parseLayout(data.layoutJson);
        const positions = new Map();

        layout.nodes.forEach(item => {
            positions.set(Number(item.operationId), item);
        });

        let autoIndex = 0;

        (data.operations || []).forEach(op => {
            const position = positions.get(Number(op.operationId));
            const x = position ? Number(position.x) : 60 + (autoIndex % 3) * 280;
            const y = position ? Number(position.y)
                : 60 + Math.floor(autoIndex / 3) * 160;

            autoIndex++;
            createNode({ ...op }, x, y);
        });

        if (layout.edges && layout.edges.length > 0) {
            layout.edges.forEach(edge => {
                addEdge(edge.from, edge.to, edge.color, edge.points);
            });
        } else {
            /*
             * Схемы ещё нет (маршрут собран старым конструктором):
             * стрелки строятся по сохранённым зависимостям.
             */
            (data.operations || []).forEach(op => {
                (op.predecessorOperationIds || []).forEach(predecessor => {
                    if (nodes.has(Number(predecessor))
                        && nodes.has(Number(op.operationId))) {
                        addEdge(
                            predecessor,
                            op.operationId,
                            currentColor,
                            null
                        );
                    }
                });
            });
        }

        drawEdges();
        resizeCanvas();
        updateEmpty();

        addButton.addEventListener('click', () => {
            resetModal();
            modal.hidden = false;
        });

        /*
         * Маршрут занят действующим или выполненным заказом: сразу
         * показываем, что по существу его менять нельзя, но
         * переставлять блоки и стрелки можно.
         */
        if (data.usageNotice) {
            showMessage(data.usageNotice, true);
        }

        linkButton.addEventListener('click', () => toggleLinkMode());

        deleteButton.addEventListener('click', removeSelected);

        saveButton.addEventListener('click', saveSchema);

        root.querySelectorAll('[data-tpe-color]').forEach(button => {
            button.addEventListener('click', () => {
                currentColor = button.dataset.tpeColor;

                root.querySelectorAll('[data-tpe-color]').forEach(other => {
                    other.classList.toggle('is-active', other === button);
                });

                if (selectedEdgeIndex >= 0 && edges[selectedEdgeIndex]) {
                    edges[selectedEdgeIndex].color = currentColor;
                    drawEdges();
                }
            });
        });

        canvas.addEventListener('pointerdown', event => {
            if (event.target === canvas || event.target === svg) {
                if (linkMode) {
                    linkFrom = null;
                    hint.textContent = T.textLinkMode || '';
                }

                clearSelection();
            }
        });

        root.querySelector('[data-tpe-modal-close]')
            .addEventListener('click', closeModal);
        root.querySelector('[data-tpe-modal-cancel]')
            .addEventListener('click', closeModal);
        modalSubmit.addEventListener('click', submitModal);

        modal.addEventListener('pointerdown', event => {
            if (event.target === modal) {
                closeModal();
            }
        });

        tabExisting.addEventListener('click', () => setActiveTab('existing'));
        tabNew.addEventListener('click', () => setActiveTab('new'));

        filterUnit.addEventListener('change', fillOperationSelect);
        filterType.addEventListener('change', fillOperationSelect);
        operationSelect.addEventListener('change', syncKittingBox);

        newService.addEventListener('change', syncNewUnitOptions);
        newType.addEventListener('change', syncKittingBox);

        addParamButton.addEventListener('click', () => addParamRow(null));

        kittingSlotSelect.addEventListener(
            'change',
            syncKittingFieldsFromSlot
        );

        document.addEventListener('keydown', event => {
            if (event.key === 'Escape' && !modal.hidden) {
                closeModal();
                return;
            }

            if (event.key === 'Delete'
                && !event.target.closest('input, textarea, select')) {
                removeSelected();
            }
        });
    }

    init();
})();