package services.navegador.impresion;

/**
 * Scripts JS de la pestaña de KeyFácil.
 *
 * SCRIPT     : instala el detector (auto-click en el botón IMPRIMIR del ERP).
 *              Si INTERCEPTAR_PRINT = true, además intercepta window.print()
 *              y lo encola en window.__kfPrintQueue (Java imprime en silencio por CDP).
 *              Si INTERCEPTAR_PRINT = false, window.print() NO se toca y Chrome
 *              muestra su PANEL DE IMPRESIÓN normal.
 * UNINSTALL  : lo APAGA de verdad en la página (observer, hashchange, window.print
 *              original y wrappers de console inertes).
 */
final class ChromePrintDetectorScript {

    private ChromePrintDetectorScript() {
    }

    /**
     * false → se muestra el panel de impresión del navegador (comportamiento clásico).
     * true  → impresión silenciosa por CDP (no aparece el panel).
     */
    static final boolean INTERCEPTAR_PRINT = false;

    /** Sube cuando cambia el script, para que las pestañas abiertas lo reinyecten. */
    static final int VERSION = 5;

    private static final String RAW = """
            (function() {
                try {
                    var HOST_OK = 'keyfacil-erp.vitekey.com';
                    var HASH_OK = '/ventas/nuevo';
                    var MARK    = 'data-kf-print-clicked';
                    var VENTA_WINDOW_MS = 60000;
                    var INTERCEPT = __INTERCEPT__;

                    window.__kfPrintDisabled = false;
                    window.__kfDetectorV = __VERSION__;

                    // --- limpiar instalación previa ---
                    if (window.__kfPrintObserver) {
                        try { window.__kfPrintObserver.disconnect(); } catch (e) {}
                        window.__kfPrintObserver = null;
                    }
                    if (window.__kfPrintHashHandler) {
                        try { window.removeEventListener('hashchange', window.__kfPrintHashHandler); } catch (e) {}
                        window.__kfPrintHashHandler = null;
                    }

                    // --- wrappers de console (inertes si __kfPrintDisabled) ---
                    var metodos = ['log','info','warn','error','debug'];
                    for (var k = 0; k < metodos.length; k++) {
                        (function(nombre) {
                            var actual = console[nombre];
                            if (!actual || actual.__kfPrintWrapped) return;
                            var wrapper = function() {
                                try {
                                    if (!window.__kfPrintDisabled) {
                                        for (var i = 0; i < arguments.length; i++) {
                                            var a = arguments[i];
                                            if (typeof a === 'string'
                                                    && a.toUpperCase().indexOf('PROCESANDO') !== -1) {
                                                window.__kfVentaPendienteTs = Date.now();
                                                var marcados = document.querySelectorAll('[' + MARK + ']');
                                                for (var j = 0; j < marcados.length; j++) {
                                                    marcados[j].removeAttribute(MARK);
                                                }
                                                break;
                                            }
                                        }
                                    }
                                } catch (e) {}
                                return actual.apply(this, arguments);
                            };
                            try { Object.assign(wrapper, actual); } catch (e) {}
                            wrapper.__kfPrintWrapped = true;
                            console[nombre] = wrapper;
                        })(metodos[k]);
                    }

                    // --- window.print ---
                    if (INTERCEPT) {
                        // Modo silencioso: guardar original y encolar
                        if (!(window.print && window.print.__kfOverride)) {
                            window.__kfOrigPrint = window.print;
                        }
                        var ov = function() {
                            (window.__kfPrintQueue = window.__kfPrintQueue || []).push(Date.now());
                        };
                        ov.__kfOverride = true;
                        window.print = ov;
                    } else {
                        // Modo panel: dejar window.print ORIGINAL (si una versión previa lo reemplazó, restaurarlo)
                        if (window.print && window.print.__kfOverride && window.__kfOrigPrint) {
                            window.print = window.__kfOrigPrint;
                        }
                    }

                    function enUrlCorrecta() {
                        return location.hostname === HOST_OK
                            && location.hash.indexOf(HASH_OK) !== -1;
                    }

                    function hayVentaPendiente() {
                        var ts = window.__kfVentaPendienteTs || 0;
                        return ts > 0 && (Date.now() - ts) < VENTA_WINDOW_MS;
                    }

                    function intentarImprimir() {
                        if (window.__kfPrintDisabled) return;
                        if (!enUrlCorrecta()) return;
                        if (!hayVentaPendiente()) return;

                        var botones = document.querySelectorAll('button.button-option');
                        for (var i = 0; i < botones.length; i++) {
                            var btn = botones[i];
                            var texto = (btn.textContent || '').trim().toUpperCase();
                            if (texto !== 'IMPRIMIR') continue;
                            if (btn.getAttribute(MARK) === '1') return;

                            btn.setAttribute(MARK, '1');
                            window.__kfVentaPendienteTs = 0;
                            try {
                                console.log('KF_PRINT_AUTO_CLICK');
                                btn.click();
                                console.log('KF_PRINT_CLICK_OK');
                            } catch (e) {
                                console.log('KF_PRINT_ERROR:' + (e && e.message));
                            }
                            return;
                        }
                    }

                    function arrancar() {
                        if (window.__kfPrintDisabled) return;
                        try {
                            var obs = new MutationObserver(function() { intentarImprimir(); });
                            window.__kfPrintObserver = obs;
                            obs.observe(document.documentElement, { childList: true, subtree: true });
                        } catch (e) {}
                        setTimeout(intentarImprimir, 200);
                    }

                    if (document.documentElement) {
                        arrancar();
                    } else {
                        document.addEventListener('DOMContentLoaded', arrancar);
                    }

                    var hh = function() { setTimeout(intentarImprimir, 120); };
                    window.__kfPrintHashHandler = hh;
                    window.addEventListener('hashchange', hh);

                    console.log('KF_PRINT_DETECTOR_ACTIVO');
                } catch (err) {
                    try { console.log('KF_PRINT_SCRIPT_ERROR:' + (err && err.message)); } catch (e) {}
                }
            })();
            """;

    static final String SCRIPT = RAW
            .replace("__INTERCEPT__", String.valueOf(INTERCEPTAR_PRINT))
            .replace("__VERSION__", String.valueOf(VERSION));

    static final String UNINSTALL = """
            (function() {
                try {
                    window.__kfPrintDisabled = true;

                    if (window.__kfPrintObserver) {
                        try { window.__kfPrintObserver.disconnect(); } catch (e) {}
                        window.__kfPrintObserver = null;
                    }
                    if (window.__kfPrintHashHandler) {
                        try { window.removeEventListener('hashchange', window.__kfPrintHashHandler); } catch (e) {}
                        window.__kfPrintHashHandler = null;
                    }

                    if (window.print && window.print.__kfOverride && window.__kfOrigPrint) {
                        window.print = window.__kfOrigPrint;
                    }
                    window.__kfOrigPrint = null;

                    window.__kfPrintQueue = [];
                    window.__kfVentaPendienteTs = 0;
                    try { delete window.__kfDetectorV; } catch (e) { window.__kfDetectorV = undefined; }

                    var marcados = document.querySelectorAll('[data-kf-print-clicked]');
                    for (var j = 0; j < marcados.length; j++) {
                        marcados[j].removeAttribute('data-kf-print-clicked');
                    }
                } catch (err) {}
            })();
            """;
}