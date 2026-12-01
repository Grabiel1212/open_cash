package services.navegador.apertura;

final class KeyFacilScripts {

    private KeyFacilScripts() {
    }

    /** Sube cuando cambia el hook, para que las pestañas abiertas lo reinyecten solas. */
    static final int VERSION = 4;

    /**
     * Hook v4.
     *
     * - Revisión BARATA antes de procesar: solo si algún argumento es un string con
     *   "procesando"/"lista_metodos_pago" o un objeto con esa propiedad se convierte a texto.
     *   El resto de logs del ERP pasan sin costo.
     * - A la consola original se le pasan los argumentos ORIGINALES (no se alteran los logs).
     * - Guarda solo eventos relevantes en window.__keyfacilQueue (secuencia s, hora t).
     *   Java confirma (ACK) en cada poll y la página borra lo ya procesado.
     * - window.__keyfacilEnsure() re-envuelve console.* si el ERP lo sobrescribió.
     */
    static final String CONSOLE_HOOK = """
            (function() {
                try {
                    window.__keyfacilV = __V__;
                    window.__keyfacilDisabled = false;
                    if (!window.__keyfacilBoot) {
                        window.__keyfacilBoot = Date.now() + '-' + Math.random().toString(36).slice(2, 8);
                    }
                    if (!Array.isArray(window.__keyfacilQueue)) window.__keyfacilQueue = [];
                    if (typeof window.__keyfacilSeq !== 'number') window.__keyfacilSeq = 0;
                    if (!window.__keyfacilLast) window.__keyfacilLast = {};

                    var REL = /procesando/i;
                    var CLAVE = 'lista_metodos_pago';

                    function stringifySeguro(a) {
                        if (a === null || a === undefined) return String(a);
                        var t = typeof a;
                        if (t === 'string') return a;
                        if (t === 'number' || t === 'boolean') return String(a);
                        if (t === 'bigint') return a.toString() + 'n';
                        if (t === 'function') return '[Function]';
                        if (t === 'symbol') return a.toString();
                        if (a instanceof Error) {
                            return JSON.stringify({ name: a.name, message: a.message, stack: a.stack });
                        }
                        var seen = new WeakSet();
                        try {
                            return JSON.stringify(a, function(k, v) {
                                if (typeof v === 'bigint') return v.toString();
                                if (typeof v === 'function') return undefined;
                                if (typeof v === 'symbol') return v.toString();
                                if (typeof v === 'object' && v !== null) {
                                    if (seen.has(v)) return '[Circular]';
                                    seen.add(v);
                                }
                                return v;
                            });
                        } catch (e) {
                            return '[Unserializable:' + (e && e.message) + ']';
                        }
                    }

                    // Revisión barata: NO serializa nada.
                    function esRelevante(args) {
                        for (var i = 0; i < args.length; i++) {
                            var x = args[i];
                            if (typeof x === 'string') {
                                if (REL.test(x) || x.indexOf(CLAVE) >= 0) return true;
                            } else if (x && typeof x === 'object') {
                                try { if (CLAVE in x) return true; } catch (e) {}
                            }
                        }
                        return false;
                    }

                    function encolar(str) {
                        var q = window.__keyfacilQueue;
                        var now = Date.now();
                        var k = '';
                        try {
                            k = str.join(' | ');
                            k = k.length + ':' + k.slice(0, 60) + k.slice(-60);
                        } catch (e) {}
                        var last = q.length ? q[q.length - 1] : null;
                        // doble wrapper en el mismo instante → una sola entrada
                        if (last && last.k === k && (now - last.t) < 40) return;
                        window.__keyfacilSeq += 1;
                        q.push({ s: window.__keyfacilSeq, t: now, a: str, k: k });
                        if (q.length > 60) q.splice(0, q.length - 60);
                    }

                    var METODOS = ['log', 'info', 'warn', 'error', 'debug'];

                    function envolver(nombre) {
                        var actual = console[nombre];
                        if (!actual || actual.__kfWrap4 || actual === window.__keyfacilLast[nombre]) return;
                        var original = actual;
                        var wrapper = function() {
                            if (!window.__keyfacilDisabled) {
                                try {
                                    if (esRelevante(arguments)) {
                                        var str = [];
                                        for (var i = 0; i < arguments.length; i++) {
                                            str.push(stringifySeguro(arguments[i]));
                                        }
                                        encolar(str);
                                    }
                                } catch (e) {}
                            }
                            try { return original.apply(console, arguments); } catch (e) {}
                        };
                        // Hereda flags de otros wrappers (ej. __kfPrintWrapped) para no apilar duplicados.
                        try { Object.assign(wrapper, actual); } catch (e) {}
                        wrapper.__kfWrap4 = true;
                        window.__keyfacilLast[nombre] = wrapper;
                        console[nombre] = wrapper;
                    }

                    window.__keyfacilEnsure = function() {
                        for (var i = 0; i < METODOS.length; i++) envolver(METODOS[i]);
                    };
                    window.__keyfacilEnsure();
                } catch (err) {}
            })();
            """.replace("__V__", String.valueOf(VERSION));
}