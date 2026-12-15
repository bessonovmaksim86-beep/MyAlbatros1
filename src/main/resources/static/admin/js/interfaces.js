(function () {
    "use strict";

    var catalog = document.getElementById("menuCatalog");
    var menuList = document.getElementById("menuList");
    var menuEmpty = document.getElementById("menuEmpty");
    var payloadInput = document.getElementById("menuPayload");
    var form = document.getElementById("menuForm");
    var preview = document.getElementById("menuPreview");
    var previewNav = document.getElementById("previewNav");
    var previewButton = document.getElementById("previewButton");
    var previewClose = document.getElementById("previewClose");

    if (!catalog || !menuList || !payloadInput || !form) {
        return;
    }

    var draggedCatalogItem = null;
    var draggedMenuItem = null;

    function updateEmpty() {
        if (!menuEmpty) {
            return;
        }
        var hasItems = menuList.querySelectorAll(".menu-builder__item").length > 0;
        menuEmpty.hidden = hasItems;
    }

    function createMenuItem(data) {
        var li = document.createElement("li");
        li.className = "menu-builder__item";
        li.draggable = true;
        li.dataset.key = data.key;
        li.dataset.label = data.label;
        li.dataset.displayLabel = data.label + " (" + data.moduleTitle + ")";
        li.dataset.url = data.url;
        li.dataset.icon = data.icon;
        li.dataset.module = data.module;
        li.dataset.moduleTitle = data.moduleTitle;
        li.dataset.section = data.section || "";

        var handle = document.createElement("span");
        handle.className = "menu-builder__handle";
        handle.setAttribute("aria-hidden", "true");
        handle.textContent = "⋮⋮";

        var icon = document.createElement("span");
        icon.className = "menu-builder__icon";
        icon.innerHTML = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="'
            + (data.icon || "") + '"/></svg>';

        var text = document.createElement("span");
        text.className = "menu-builder__text";

        var strong = document.createElement("strong");
        strong.textContent = data.label;

        var small = document.createElement("small");
        small.textContent = data.moduleTitle;

        text.appendChild(strong);
        text.appendChild(small);

        var remove = document.createElement("button");
        remove.type = "button";
        remove.className = "menu-builder__remove";
        remove.title = "Убрать пункт";
        remove.textContent = "×";

        li.appendChild(handle);
        li.appendChild(icon);
        li.appendChild(text);
        li.appendChild(remove);

        bindMenuItem(li);
        return li;
    }

    function bindMenuItem(li) {
        li.addEventListener("dragstart", function (event) {
            draggedMenuItem = li;
            draggedCatalogItem = null;
            li.classList.add("is-dragging");
            event.dataTransfer.effectAllowed = "move";
            event.dataTransfer.setData("text/plain", "menu:" + li.dataset.key);
        });

        li.addEventListener("dragend", function () {
            li.classList.remove("is-dragging");
            draggedMenuItem = null;
            menuList.classList.remove("is-drag-over");
        });
    }

    function bindCatalogItem(item) {
        item.addEventListener("dragstart", function (event) {
            draggedCatalogItem = item;
            draggedMenuItem = null;
            item.classList.add("is-dragging");
            event.dataTransfer.effectAllowed = "copy";
            event.dataTransfer.setData("text/plain", "catalog:" + item.dataset.key);
        });

        item.addEventListener("dragend", function () {
            item.classList.remove("is-dragging");
            draggedCatalogItem = null;
            catalog.classList.remove("is-drag-over");
        });
    }

    function itemFromElement(element) {
        return {
            key: element.dataset.key,
            label: element.dataset.label,
            url: element.dataset.url,
            icon: element.dataset.icon,
            module: element.dataset.module,
            moduleTitle: element.dataset.moduleTitle,
            section: element.dataset.section || ""
        };
    }

    function getInsertBefore(list, y) {
        var items = Array.prototype.slice.call(
            list.querySelectorAll(".menu-builder__item:not(.is-dragging)")
        );

        for (var i = 0; i < items.length; i++) {
            var box = items[i].getBoundingClientRect();
            if (y < box.top + box.height / 2) {
                return items[i];
            }
        }
        return null;
    }

    function insertIntoMenu(element, y) {
        var before = getInsertBefore(menuList, y);
        if (before) {
            menuList.insertBefore(element, before);
        } else {
            menuList.appendChild(element);
        }
        updateEmpty();
    }

    catalog.querySelectorAll(".menu-catalog__item").forEach(bindCatalogItem);
    menuList.querySelectorAll(".menu-builder__item").forEach(bindMenuItem);

    menuList.addEventListener("dragover", function (event) {
        if (!draggedCatalogItem && !draggedMenuItem) {
            return;
        }
        event.preventDefault();
        event.dataTransfer.dropEffect = draggedCatalogItem ? "copy" : "move";
        menuList.classList.add("is-drag-over");
    });

    menuList.addEventListener("dragleave", function (event) {
        if (!menuList.contains(event.relatedTarget)) {
            menuList.classList.remove("is-drag-over");
        }
    });

    menuList.addEventListener("drop", function (event) {
        event.preventDefault();
        menuList.classList.remove("is-drag-over");

        if (draggedCatalogItem) {
            var newItem = createMenuItem(itemFromElement(draggedCatalogItem));
            insertIntoMenu(newItem, event.clientY);
            draggedCatalogItem.classList.remove("is-dragging");
            draggedCatalogItem = null;
            return;
        }

        if (draggedMenuItem) {
            insertIntoMenu(draggedMenuItem, event.clientY);
            draggedMenuItem.classList.remove("is-dragging");
            draggedMenuItem = null;
        }
    });

    catalog.addEventListener("dragover", function (event) {
        if (!draggedMenuItem) {
            return;
        }
        event.preventDefault();
        event.dataTransfer.dropEffect = "move";
        catalog.classList.add("is-drag-over");
    });

    catalog.addEventListener("dragleave", function (event) {
        if (!catalog.contains(event.relatedTarget)) {
            catalog.classList.remove("is-drag-over");
        }
    });

    catalog.addEventListener("drop", function (event) {
        event.preventDefault();
        catalog.classList.remove("is-drag-over");

        if (draggedMenuItem) {
            draggedMenuItem.remove();
            draggedMenuItem = null;
            updateEmpty();
        }
    });

    menuList.addEventListener("click", function (event) {
        var button = event.target.closest(".menu-builder__remove");
        if (!button) {
            return;
        }
        var li = button.closest(".menu-builder__item");
        if (li) {
            li.remove();
            updateEmpty();
        }
    });

    function serializeMenu() {
        return Array.prototype.slice
            .call(menuList.querySelectorAll(".menu-builder__item"))
            .map(function (li) {
                return {
                    key: li.dataset.key,
                    group: null
                };
            });
    }

    form.addEventListener("submit", function () {
        payloadInput.value = JSON.stringify(serializeMenu());
    });

    function buildPreview() {
        if (!previewNav) {
            return;
        }

        previewNav.innerHTML = "";

        var items = serializeMenu();

        if (items.length === 0) {
            var empty = document.createElement("div");
            empty.className = "menu-preview__empty";
            empty.textContent = "Меню пустое";
            previewNav.appendChild(empty);
            return;
        }

        menuList.querySelectorAll(".menu-builder__item").forEach(function (li) {
            var link = document.createElement("a");
            link.className = "menu-preview__item";
            link.href = li.dataset.url || "#";
            link.title = li.dataset.label || "";
            link.innerHTML = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="'
                + (li.dataset.icon || "") + '"/></svg>';

            var label = document.createElement("span");
            label.textContent = li.dataset.label
                + " (" + li.dataset.moduleTitle + ")";

            link.appendChild(label);
            previewNav.appendChild(link);
        });
    }

    if (previewButton && preview) {
        previewButton.addEventListener("click", function () {
            buildPreview();
            preview.hidden = !preview.hidden;
            if (!preview.hidden) {
                preview.scrollIntoView({ behavior: "smooth", block: "nearest" });
            }
        });
    }

    if (previewClose && preview) {
        previewClose.addEventListener("click", function () {
            preview.hidden = true;
        });
    }

    updateEmpty();
})();
