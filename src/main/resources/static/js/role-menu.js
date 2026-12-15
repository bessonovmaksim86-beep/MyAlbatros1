(function () {
    "use strict";

    var configElement = document.getElementById("role-menu-config");

    if (!configElement) {
        return;
    }

    var config;

    try {
        config = JSON.parse(configElement.textContent);
    } catch (error) {
        return;
    }

    if (!config || !config.custom || !Array.isArray(config.items)) {
        return;
    }

    function normalize(url) {
        try {
            var parsed = new URL(url, window.location.origin);
            var path = parsed.pathname.replace(/\/+$/, "");
            return path || "/";
        } catch (error) {
            return url;
        }
    }

    function applyMenu() {
        var sidebar = document.querySelector("aside.sidebar");

        if (!sidebar) {
            return;
        }

        var nav = sidebar.querySelector("nav");

        if (!nav) {
            return;
        }

        var sample = nav.querySelector('a[class*="navigation__item"]')
            || nav.querySelector('a[class*="__item"]')
            || nav.querySelector("a");

        var itemClass = "role-menu__item";

        if (sample) {
            var classes = sample.className.split(/\s+/);

            for (var i = 0; i < classes.length; i++) {
                if (/__item$/.test(classes[i])) {
                    itemClass = classes[i];
                    break;
                }
            }
        }

        var prefix = itemClass.replace(/__item$/, "");

        if (prefix === itemClass) {
            prefix = "role-menu";
        }

        var existing = {};

        nav.querySelectorAll("a[href]").forEach(function (link) {
            var href = link.getAttribute("href");

            if (!href || href === "#" || href.indexOf("javascript:") === 0) {
                return;
            }

            var key = normalize(href);

            if (!existing[key]) {
                existing[key] = link;
            }
        });

        var built = [];

        config.items.forEach(function (item) {
            var link = existing[normalize(item.url)];

            if (!link) {
                link = document.createElement("a");
                link.className = itemClass;
                link.href = item.url;
                link.title = item.label || "";
                link.setAttribute("data-menu-key", item.key || "");

                var icon = document.createElement("span");
                icon.className = prefix + "__icon";
                icon.innerHTML = '<svg viewBox="0 0 24 24" aria-hidden="true">'
                    + '<path d="' + (item.icon || "") + '"/></svg>';

                var text = document.createElement("span");
                text.className = prefix + "__text";
                text.textContent = item.label || item.url;

                link.appendChild(icon);
                link.appendChild(text);

                if (normalize(item.url) === normalize(window.location.pathname)) {
                    link.classList.add("is-active");
                }
            } else {
                link.style.display = "";
            }

            built.push(link);
        });

        while (nav.firstChild) {
            nav.removeChild(nav.firstChild);
        }

        built.forEach(function (link) {
            nav.appendChild(link);
        });
    }

    if (document.readyState === "loading") {
        document.addEventListener("DOMContentLoaded", applyMenu);
    } else {
        applyMenu();
    }
})();
