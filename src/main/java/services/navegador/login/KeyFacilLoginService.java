package services.navegador.login;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import services.tunnel.TunnelConfig;

public class KeyFacilLoginService {

    private static final Gson GSON = new GsonBuilder().create();

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private static final int POLL_TIMEOUT_MS = 3000;
    private static final long POLL_INTERVAL_MS = 500;

    /** Lecturas consecutivas iguales necesarias para dar el valor por "terminado de escribir". */
    private static final int LECTURAS_ESTABLES = 2;

    private final Consumer<String> onUsuarioCapturado;
    private final Runnable onSesionVigente;
    private final Runnable onLoginExitoso;
    private final Runnable onSesionCerrada;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private Thread worker;

    // UN SOLO WebSocket para todas las pestañas
    private volatile WebSocket ws;
    private volatile String wsUrlActual;
    private final AtomicInteger idGen = new AtomicInteger(0);
    private final Map<Integer, CompletableFuture<Map<String, Object>>> futures = new ConcurrentHashMap<>();

    // sessionId -> info de la pestaña
    private final Map<String, PestanaInfo> pestanas = new ConcurrentHashMap<>();

    // Control de notificaciones
    private volatile boolean vigenteNotificado = false;
    private volatile boolean loginExitosoNotificado = false;
    private volatile String ultimoUsuario = null;

    public KeyFacilLoginService(Consumer<String> onUsuarioCapturado,
            Runnable onSesionVigente,
            Runnable onLoginExitoso,
            Runnable onSesionCerrada) {
        this.onUsuarioCapturado = onUsuarioCapturado;
        this.onSesionVigente = onSesionVigente;
        this.onLoginExitoso = onLoginExitoso;
        this.onSesionCerrada = onSesionCerrada;
    }

    public boolean isRunning() {
        return running.get();
    }

    public void start() {
        if (!running.compareAndSet(false, true))
            return;
        worker = new Thread(this::bucle, "KeyFacilLogin");
        worker.setDaemon(true);
        worker.start();
        System.out.println("🟢 [Login] Servicio multi-pestaña iniciado");
    }

    public void stop() {
        if (!running.compareAndSet(true, false))
            return;
        cerrarConexion();
        if (worker != null)
            worker.interrupt();
        System.out.println("🛑 [Login] Servicio detenido");
    }

    private void bucle() {
        while (running.get()) {
            try {
                sincronizarYAdjuntar();
                if (ws != null && !pestanas.isEmpty()) {
                    pollTodas();
                }
            } catch (Exception e) {
                System.err.println("⚠️ [Login] " + e.getMessage());
                cerrarConexion();
            }
            try {
                Thread.sleep(POLL_INTERVAL_MS);
            } catch (InterruptedException ie) {
                return;
            }
        }
    }

    /**
     * Busca todas las pestañas de KeyFácil, conecta el WebSocket a la primera
     * y se adjunta (attach) a cada una de ellas.
     */
    private void sincronizarYAdjuntar() {
        if (!TunnelConfig.disponible())
            return;

        Map<String, String> targets = new LinkedHashMap<>(); // tabId -> wsUrl
        String primerWsUrl = null;

        for (Map<String, Object> t : TunnelConfig.obtenerTargets()) {
            Object type = t.get("type");
            Object url = t.get("url");
            Object id = t.get("id");
            Object wsUrl = t.get("webSocketDebuggerUrl");

            if (type == null || url == null || id == null || wsUrl == null)
                continue;
            if (!"page".equals(type.toString()))
                continue;

            String u = url.toString();
            if (!u.contains("vitekey.com"))
                continue;

            String tabId = id.toString();
            String wsU = wsUrl.toString();
            targets.put(tabId, wsU);
            if (primerWsUrl == null)
                primerWsUrl = wsU;
        }

        if (targets.isEmpty()) {
            // No hay pestañas de KeyFácil → cerrar conexión
            if (ws != null)
                cerrarConexion();
            return;
        }

        // Reconectar si cambió la pestaña principal o no hay conexión
        if (ws == null || !primerWsUrl.equals(wsUrlActual)) {
            conectarWebSocket(primerWsUrl);
        }
        if (ws == null)
            return;

        // Adjuntarse a nuevas pestañas
        for (String tabId : targets.keySet()) {
            if (!pestanas.containsKey(tabId)) {
                try {
                    String sessionId = adjuntar(tabId);
                    if (sessionId != null) {
                        pestanas.put(tabId, new PestanaInfo(tabId, sessionId));
                        inyectarHook(sessionId);
                        System.out.println("🔌 [Login] Adjuntado a pestaña " + tabId.substring(0, 8));
                    }
                } catch (Exception e) {
                    System.err.println("⚠️ [Login] Error adjuntando " + tabId.substring(0, 8) + ": " + e.getMessage());
                }
            }
        }

        // Eliminar pestañas cerradas
        pestanas.entrySet().removeIf(e -> !targets.containsKey(e.getKey()));
    }

    private void conectarWebSocket(String url) {
        cerrarConexion();
        try {
            this.ws = HTTP.newWebSocketBuilder()
                    .buildAsync(URI.create(url), new Listener())
                    .get(5000, TimeUnit.MILLISECONDS);
            this.wsUrlActual = url;
            System.out.println("🔌 [Login] WebSocket principal conectado");
        } catch (Exception e) {
            System.err.println("⚠️ [Login] Error conectando WebSocket: " + e.getMessage());
            this.ws = null;
        }
    }

    private String adjuntar(String targetId) throws Exception {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("targetId", targetId);
        params.put("flatten", true);
        Map<String, Object> resp = enviar("Target.attachToTarget", params, 3000, null);
        if (resp.get("error") != null)
            return null;
        Object result = resp.get("result");
        if (result instanceof Map<?, ?> m && m.get("sessionId") instanceof String sid)
            return sid;
        return null;
    }

    private void inyectarHook(String sessionId) {
        String script = """
                (function() {
                    if (window.__kfLoginInit2) return;
                    window.__kfLoginInit2 = true;
                    window.__kfLoginVigente = false;
                    window.__kfSesionCerrada = false;

                    // Si el usuario escribe en el input de usuario, cualquier "vigente" anterior ya no vale
                    document.addEventListener('input', function(e) {
                        try {
                            var t = e.target;
                            if (t && t.getAttribute && t.getAttribute('formcontrolname') === 'username') {
                                window.__kfLoginVigente = false;
                            }
                        } catch (x) {}
                    }, true);

                    var _log = console.log;
                    console.log = function() {
                        try {
                            var m = '';
                            for (var i = 0; i < arguments.length; i++) {
                                var a = arguments[i];
                                if (typeof a === 'string') m += ' ' + a;
                                else if (a && typeof a === 'object') m += ' ' + JSON.stringify(a);
                                else m += ' ' + String(a);
                            }
                            if (/sesi[oó]n a[uú]n est[aá] vigente/i.test(m)) window.__kfLoginVigente = true;
                            if (/Su sesi[oó]n se ha cerrado/i.test(m)) window.__kfSesionCerrada = true;
                        } catch(e) {}
                        return _log.apply(console, arguments);
                    };
                })();
                """;
        try {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("expression", script);
            p.put("returnByValue", true);
            enviar("Runtime.evaluate", p, 2000, sessionId);
        } catch (Exception ignored) {
        }
    }

    private void pollTodas() {
        for (PestanaInfo info : pestanas.values()) {
            try {
                pollPestana(info);
            } catch (Exception ignored) {
            }
        }
    }

    private void pollPestana(PestanaInfo info) throws Exception {
        String script = """
                (function() {
                    try {
                        var input = document.querySelector('input[formcontrolname="username"]');
                        return JSON.stringify({
                            url: location.href,
                            userVal: input ? input.value : null,
                            vigente: !!window.__kfLoginVigente,
                            sesionCerrada: !!window.__kfSesionCerrada,
                            hookOk: !!window.__kfLoginInit2
                        });
                    } catch (e) {
                        return JSON.stringify({ error: String(e) });
                    }
                })();
                """;
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("expression", script);
        p.put("returnByValue", true);
        Map<String, Object> resp = enviar("Runtime.evaluate", p, POLL_TIMEOUT_MS, info.sessionId);

        if (resp.get("error") != null)
            return;

        @SuppressWarnings("unchecked")
        Map<String, Object> result = (Map<String, Object>) resp.get("result");
        if (result == null)
            return;
        @SuppressWarnings("unchecked")
        Map<String, Object> inner = (Map<String, Object>) result.get("result");
        if (inner == null)
            return;
        Object val = inner.get("value");
        if (!(val instanceof String json))
            return;

        @SuppressWarnings("unchecked")
        Map<String, Object> st = GSON.fromJson(json, Map.class);
        if (st != null)
            procesarEstado(st, info);
    }

    /** DNI (8 dígitos) o RUC (11 dígitos). */
    private static boolean esDocumentoValido(String v) {
        return v != null && (v.matches("\\d{8}") || v.matches("\\d{11}"));
    }

    private void capturarDocumento(String userVal) {
        if (userVal.equals(ultimoUsuario))
            return;
        ultimoUsuario = userVal;
        System.out.println("📝 [Login] Documento capturado: " + userVal);
        if (onUsuarioCapturado != null) {
            try {
                onUsuarioCapturado.accept(userVal);
            } catch (Exception ignored) {
            }
        }
    }

    private void limpiarVigente(String sessionId) {
        try {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("expression", "window.__kfLoginVigente = false;");
            p.put("returnByValue", true);
            enviar("Runtime.evaluate", p, 2000, sessionId);
        } catch (Exception ignored) {
        }
    }

    private void procesarEstado(Map<String, Object> st, PestanaInfo info) {
        String url = (String) st.get("url");
        String userVal = st.get("userVal") instanceof String s ? s.trim() : null;
        boolean vigente = Boolean.TRUE.equals(st.get("vigente"));
        boolean sesionCerrada = Boolean.TRUE.equals(st.get("sesionCerrada"));
        boolean hookOk = Boolean.TRUE.equals(st.get("hookOk"));

        if (url == null)
            return;
        if (!hookOk) {
            inyectarHook(info.sessionId);
            return;
        }

        // CIERRE DE SESIÓN EN CUALQUIER PESTAÑA
        if (sesionCerrada) {
            System.out.println("🚪 [Login] Sesión cerrada en pestaña " + info.tabId.substring(0, 8));
            limpiarFlag(info.sessionId);
            ultimoUsuario = null;
            vigenteNotificado = false;
            loginExitosoNotificado = false;
            if (onSesionCerrada != null) {
                try {
                    onSesionCerrada.run();
                } catch (Exception ignored) {
                }
            }
            return;
        }

        boolean enLogin = url.contains("/auth/iniciar-sesion");
        boolean enBienvenido = url.contains("/bienvenido");

        if (enLogin) {
            // De vuelta en el login: permitir nuevas notificaciones
            vigenteNotificado = false;
            loginExitosoNotificado = false;

            if (userVal == null || userVal.isEmpty()) {
                info.ultimoValor = null;
                info.lecturasIguales = 0;
                ultimoUsuario = null;
                if (vigente)
                    limpiarVigente(info.sessionId); // mensaje viejo sin usuario: ignorar
            } else {
                if (userVal.equals(info.ultimoValor)) {
                    info.lecturasIguales++;
                } else {
                    info.ultimoValor = userVal;
                    info.lecturasIguales = 1;
                }

                // Valor estable y completo → capturar (solo rellena el campo, NO entra)
                if (info.lecturasIguales >= LECTURAS_ESTABLES && esDocumentoValido(userVal)) {
                    capturarDocumento(userVal);
                }

                // KeyFácil validó el usuario (mensaje posterior a tu último cambio)
                if (vigente) {
                    if (esDocumentoValido(userVal)) {
                        capturarDocumento(userVal); // por si diste Entrar muy rápido
                        limpiarVigente(info.sessionId);
                        if (!vigenteNotificado) {
                            vigenteNotificado = true;
                            System.out.println("✨ [Login] Sesión vigente: KeyFácil validó " + userVal);
                            if (onSesionVigente != null) {
                                try {
                                    onSesionVigente.run();
                                } catch (Exception ignored) {
                                }
                            }
                        }
                    } else {
                        limpiarVigente(info.sessionId); // documento incompleto: no es válido
                    }
                }
            }
        }

        if (enBienvenido) {
            if (!vigenteNotificado) {
                vigenteNotificado = true;
                if (onSesionVigente != null) {
                    try {
                        onSesionVigente.run();
                    } catch (Exception ignored) {
                    }
                }
            }
            if (!loginExitosoNotificado) {
                loginExitosoNotificado = true;
                System.out.println("✅ [Login] Login exitoso.");
                if (onLoginExitoso != null) {
                    try {
                        onLoginExitoso.run();
                    } catch (Exception ignored) {
                    }
                }
            }
        }
    }

    private void limpiarFlag(String sessionId) {
        try {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("expression", "window.__kfSesionCerrada = false;");
            p.put("returnByValue", true);
            enviar("Runtime.evaluate", p, 2000, sessionId);
        } catch (Exception ignored) {
        }
    }

    private Map<String, Object> enviar(String method, Map<String, Object> params, int timeoutMs, String sessionId)
            throws Exception {
        WebSocket s = ws;
        if (s == null || !running.get())
            throw new RuntimeException("Sin conexión");

        int id = idGen.incrementAndGet();
        CompletableFuture<Map<String, Object>> future = new CompletableFuture<>();
        futures.put(id, future);

        Map<String, Object> cmd = new LinkedHashMap<>();
        cmd.put("id", id);
        cmd.put("method", method);
        cmd.put("params", params);
        if (sessionId != null && !method.startsWith("Target.")) {
            cmd.put("sessionId", sessionId);
        }

        s.sendText(GSON.toJson(cmd), true).whenComplete((w, err) -> {
            if (err != null) {
                CompletableFuture<Map<String, Object>> f = futures.remove(id);
                if (f != null)
                    f.completeExceptionally(err);
            }
        });

        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            futures.remove(id);
            throw e;
        }
    }

    private void cerrarConexion() {
        WebSocket s = ws;
        ws = null;
        wsUrlActual = null;
        pestanas.clear();
        futures.values().forEach(f -> f.completeExceptionally(new RuntimeException("closed")));
        futures.clear();
        if (s != null) {
            try {
                s.sendClose(WebSocket.NORMAL_CLOSURE, "done");
            } catch (Exception ignored) {
            }
        }
    }

    private static class PestanaInfo {
        final String tabId;
        final String sessionId;

        // Para detectar que el usuario terminó de escribir
        String ultimoValor = null;
        int lecturasIguales = 0;

        PestanaInfo(String tabId, String sessionId) {
            this.tabId = tabId;
            this.sessionId = sessionId;
        }
    }

    private class Listener implements WebSocket.Listener {
        private final StringBuilder buf = new StringBuilder();

        @Override
        public void onOpen(WebSocket webSocket) {
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            buf.append(data);
            if (last) {
                String msg = buf.toString();
                buf.setLength(0);
                try {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> parsed = GSON.fromJson(msg, Map.class);
                    if (parsed != null) {
                        Object idObj = parsed.get("id");
                        if (idObj instanceof Number n) {
                            CompletableFuture<Map<String, Object>> f = futures.remove(n.intValue());
                            if (f != null)
                                f.complete(parsed);
                        }
                    }
                } catch (Exception ignored) {
                }
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int code, String reason) {
            ws = null;
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            ws = null;
        }
    }
}