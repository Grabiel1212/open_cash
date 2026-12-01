package services.navegador.apertura;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

/**
 * Sesión CDP de UNA pestaña de KeyFácil (apertura de caja).
 *
 * v5:
 *  - NO se usa Runtime.enable ni Target.setDiscoverTargets (USAR_PUSH=false): el polling
 *    no los necesita y solo saturaban el puente con cada console.log del ERP.
 *  - NO se hace Target.detachFromTarget al cerrar: cerrar el WS ya desvincula, y el detach
 *    explícito podía tumbar la sesión del servicio de impresión en la misma pestaña.
 *  - Un evento de desvinculación solo cierra la sesión si es de SU sessionId.
 *  - Si el poll recibe "sesión inexistente" se cierra al instante; los timeouts se toleran más.
 *  - ACK en la página, auto-reparación del hook y EDAD MÁXIMA de venta (como v4).
 */
class KeyFacilSession {

    static final Gson GSON = new GsonBuilder().create();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private static final int  ATTACH_MAX_INTENTOS = 15;
    private static final long ATTACH_RETRY_MS     = 400;

    private static final long POLL_MS             = 400;
    private static final int  POLL_TIMEOUT_MS     = 4000;
    private static final int  POLL_MAX_FALLOS     = 8;
    private static final long SLOW_POLL_MS        = 1500;

    /** Una venta más vieja que esto NO abre la caja: "al instante o no". */
    private static final long MAX_EDAD_VENTA_MS   = 10_000;

    private static final int  OBSOLETAS_PARA_REINICIAR = 2;
    private static final int  MAX_REINICIOS = 2;

    /** false = solo polling (recomendado). true = también escucha eventos de consola por push. */
    private static final boolean USAR_PUSH = false;

    private static final boolean ANTI_THROTTLE    = true;
    private static final long ANTI_THROTTLE_CADA_MS = 15_000;

    static final ExecutorService VENTA_EXECUTOR = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "VentaProc");
        t.setDaemon(true);
        return t;
    });

    private final String tabId;
    private final WebSocket ws;
    private final KeyFacilConsoleProcessor processor;
    private final AtomicInteger idGen = new AtomicInteger(0);
    private final Map<Integer, CompletableFuture<Map<String, Object>>> futures = new ConcurrentHashMap<>();
    private final AtomicBoolean alive = new AtomicBoolean(true);

    private final Object cierreLock = new Object();
    private boolean cerrada = false;
    private volatile boolean cerrando = false;

    private volatile String sessionId = null;
    private volatile String hookScriptId = null;
    private Thread worker;

    // Estado del polling (solo lo toca el hilo de la sesión)
    private String ultimoBoot = null;
    private long ultimoSeq = 0;
    private String ultimaVisibilidad = null;
    private long ultimoAntiThrottle = 0;
    private boolean primerPoll = true;
    private int obsoletasSeguidas = 0;
    private int reinicios = 0;

    KeyFacilSession(String tabId, String wsUrl, VentaListenerService ventaListener) throws Exception {
        this.tabId = tabId;
        this.processor = new KeyFacilConsoleProcessor(this, ventaListener);
        this.ws = HTTP.newWebSocketBuilder()
                .buildAsync(URI.create(wsUrl), new WsListener())
                .get(5000, TimeUnit.MILLISECONDS);
    }

    boolean isAlive()  { return alive.get() && !cerrando; }
    String  getTabId() { return tabId; }
    String  shortId()  { return tabId.substring(0, Math.min(8, tabId.length())); }

    void start() {
        worker = new Thread(this::loop, "Cdp-" + shortId());
        worker.setDaemon(true);
        worker.start();
    }

    private class WsListener implements WebSocket.Listener {
        private final StringBuilder buffer = new StringBuilder();

        @Override
        public void onOpen(WebSocket webSocket) {
            System.out.println("🔌 [" + shortId() + "] WS abierto");
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            buffer.append(data);
            if (last) {
                String msg = buffer.toString();
                buffer.setLength(0);
                try {
                    handleMessage(msg);
                } catch (Exception e) {
                    System.err.println("⚠️ [" + shortId() + "] " + e.getMessage());
                }
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int code, String reason) {
            alive.set(false);
            System.out.println("🔴 [" + shortId() + "] WS cerrado: " + code + " " + reason);
            failAll(new RuntimeException("WS closed"));
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            alive.set(false);
            System.err.println("🔴 [" + shortId() + "] WS error: " + error);
            failAll(error);
        }
    }

    private void failAll(Throwable err) {
        for (CompletableFuture<Map<String, Object>> f : futures.values())
            f.completeExceptionally(err);
        futures.clear();
    }

    @SuppressWarnings("unchecked")
    private void handleMessage(String msg) {
        Map<String, Object> parsed;
        try {
            parsed = GSON.fromJson(msg, Map.class);
        } catch (Exception e) {
            return;
        }
        if (parsed == null)
            return;

        Object idObj = parsed.get("id");
        if (idObj instanceof Number) {
            int id = ((Number) idObj).intValue();
            CompletableFuture<Map<String, Object>> f = futures.remove(id);
            if (f != null)
                f.complete(parsed);
            return;
        }

        Object methodObj = parsed.get("method");
        if (!(methodObj instanceof String method))
            return;

        if (cerrando)
            return;

        if ("Target.detachedFromTarget".equals(method)) {
            Object p = parsed.get("params");
            String sidEvt = (p instanceof Map<?, ?> pm && pm.get("sessionId") instanceof String s) ? s : null;
            String mia = sessionId;
            // Solo nos importa la desvinculación de NUESTRA sesión
            if (sidEvt == null || mia == null || !sidEvt.equals(mia))
                return;
            System.out.println("🔴 [" + shortId() + "] CDP desvinculado. Forzando reconexión...");
            alive.set(false);
            failAll(new RuntimeException("Target detached"));
            return;
        }

        if (USAR_PUSH && "Runtime.consoleAPICalled".equals(method)) {
            Object p = parsed.get("params");
            if (p instanceof Map<?, ?> params) {
                processor.handleConsoleEvent((Map<String, Object>) params);
            }
        }
    }

    // =====================================================
    // Ciclo de vida: attach → init → polling (todo en el mismo hilo)
    // =====================================================
    @SuppressWarnings("unchecked")
    private void loop() {
        String sid = null;
        for (int intento = 1; intento <= ATTACH_MAX_INTENTOS && alive.get() && !cerrando; intento++) {
            try {
                sid = forzarAdjuntarTarget();
                if (sid != null) break;
            } catch (Exception ignored) { }
            try {
                Thread.sleep(ATTACH_RETRY_MS);
            } catch (InterruptedException ie) {
                return;
            }
        }

        if (cerrando)
            return;

        if (sid == null) {
            System.err.println("❌ [" + shortId() + "] attach falló tras " + ATTACH_MAX_INTENTOS + " intentos");
            alive.set(false);
            return;
        }
        this.sessionId = sid;

        try {
            if (USAR_PUSH) {
                Map<String, Object> resp = enviar("Runtime.enable", new LinkedHashMap<>(), 3000);
                if (resp.get("error") != null) {
                    System.err.println("❌ [" + shortId() + "] Runtime.enable falló");
                    alive.set(false);
                    return;
                }
            }

            try {
                enviar("Page.enable", new LinkedHashMap<>(), 2000);
                Map<String, Object> sp = new LinkedHashMap<>();
                sp.put("source", KeyFacilScripts.CONSOLE_HOOK);
                Map<String, Object> r = enviar("Page.addScriptToEvaluateOnNewDocument", sp, 3000);
                Object res = r.get("result");
                if (res instanceof Map<?, ?> m && m.get("identifier") instanceof String s)
                    hookScriptId = s;
            } catch (Exception ignored) { }

            evitarThrottling();
            System.out.println("✅ [" + shortId() + "] Sesión lista");
        } catch (Exception e) {
            System.err.println("❌ [" + shortId() + "] init: " + e.getMessage());
            alive.set(false);
            return;
        }

        if (cerrando)
            return;

        inyectarHookAhora();
        loopPolling();
    }

    @SuppressWarnings("unchecked")
    private String forzarAdjuntarTarget() {
        try {
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("targetId", tabId);
            params.put("flatten", true);
            Map<String, Object> resp = enviar("Target.attachToTarget", params, 3000);
            if (resp.get("error") != null)
                return null;
            Map<String, Object> result = (Map<String, Object>) resp.get("result");
            if (result != null && result.get("sessionId") instanceof String sid)
                return sid;
        } catch (Exception e) {
            System.err.println("❌ [" + shortId() + "] attach ex: " + e.getMessage());
        }
        return null;
    }

    private void evitarThrottling() {
        if (!ANTI_THROTTLE)
            return;
        ultimoAntiThrottle = System.currentTimeMillis();
        try {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("enabled", true);
            enviar("Emulation.setFocusEmulationEnabled", p, 1500);
        } catch (Exception ignored) { }
        try {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("state", "active");
            enviar("Page.setWebLifecycleState", p, 1500);
        } catch (Exception ignored) { }
    }

    private void inyectarHookAhora() {
        if (cerrando)
            return;
        try {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("expression", KeyFacilScripts.CONSOLE_HOOK);
            p.put("returnByValue", true);
            Map<String, Object> r = enviar("Runtime.evaluate", p, 2500);
            if (r.get("error") == null)
                System.out.println("💉 [" + shortId() + "] Hook (re)inyectado ✅");
        } catch (Exception e) {
            System.err.println("⚠️ [" + shortId() + "] no se pudo inyectar hook: " + e.getMessage());
        }
    }

    private void reiniciarHook() {
        if (cerrando)
            return;
        System.out.println("🔧 [" + shortId() + "] reiniciando hook de la pestaña (intento " + reinicios + ")");
        try {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("expression", "(function(){window.__keyfacilDisabled=false;window.__keyfacilQueue=[];})()");
            p.put("returnByValue", true);
            enviar("Runtime.evaluate", p, 2000);
        } catch (Exception ignored) { }
        inyectarHookAhora();
        evitarThrottling();
        ultimoBoot = null;
        ultimoSeq = 0;
        primerPoll = true;
    }

    // =====================================================
    // Polling por cola
    // =====================================================
    private String construirExpresionPolling() {
        String bootJs = ultimoBoot == null ? "null" : GSON.toJson(ultimoBoot);
        return "(function(){"
                + "try{if(window.__keyfacilEnsure)window.__keyfacilEnsure();}catch(e){}"
                + "var boot=window.__keyfacilBoot||null;"
                + "var since=(boot!==null&&boot===" + bootJs + ")?" + ultimoSeq + ":0;"
                + "var q=window.__keyfacilQueue||[];"
                + "if(since>0){var k=0;while(k<q.length&&q[k].s<=since)k++;if(k>0)q.splice(0,k);}"
                + "var items=[];"
                + "for(var i=0;i<q.length;i++){var e=q[i];if(e&&e.s>since)items.push({s:e.s,t:e.t,a:e.a});}"
                + "return JSON.stringify({"
                + "hook:typeof window.__keyfacilEnsure==='function',"
                + "dis:!!window.__keyfacilDisabled,"
                + "v:window.__keyfacilV||0,"
                + "boot:boot,"
                + "now:Date.now(),"
                + "vis:document.visibilityState,"
                + "items:items});"
                + "})()";
    }

    private static boolean esErrorDeSesionPerdida(Object error) {
        String low = String.valueOf(error).toLowerCase();
        return low.contains("no session") || low.contains("session with given id")
                || low.contains("target closed") || low.contains("detached");
    }

    @SuppressWarnings("unchecked")
    private void loopPolling() {
        System.out.println("📡 [" + shortId() + "] Polling de ventas iniciado");
        int fallos = 0;

        while (alive.get() && !cerrando && !Thread.currentThread().isInterrupted()) {
            long t0 = System.currentTimeMillis();
            try {
                Map<String, Object> params = new LinkedHashMap<>();
                params.put("expression", construirExpresionPolling());
                params.put("returnByValue", true);

                Map<String, Object> resp = enviar("Runtime.evaluate", params, POLL_TIMEOUT_MS);

                if (cerrando)
                    break;

                if (resp.get("error") != null) {
                    if (esErrorDeSesionPerdida(resp.get("error"))) {
                        System.err.println("🔴 [" + shortId() + "] sesión perdida en el navegador → recreando");
                        alive.set(false);
                        break;
                    }
                    throw new RuntimeException("CDP error: " + resp.get("error"));
                }

                Map<String, Object> result = (Map<String, Object>) resp.get("result");
                Map<String, Object> inner = result != null ? (Map<String, Object>) result.get("result") : null;
                Object val = inner != null ? inner.get("value") : null;
                if (!(val instanceof String json))
                    throw new RuntimeException("sin valor (¿la página está cargando?)");

                fallos = 0;

                long dur = System.currentTimeMillis() - t0;
                if (dur > SLOW_POLL_MS)
                    System.out.println("⏱️ [" + shortId() + "] poll lento: " + dur + " ms (¿pestaña ralentizada?)");

                Map<String, Object> st = GSON.fromJson(json, Map.class);
                if (st != null)
                    procesarEstado(st);

            } catch (Exception e) {
                if (cerrando)
                    break;
                fallos++;
                System.err.println("⚠️ [" + shortId() + "] poll falló (" + fallos + "/" + POLL_MAX_FALLOS + "): "
                        + e.getMessage());
                if (fallos >= POLL_MAX_FALLOS) {
                    System.err.println("🔴 [" + shortId() + "] sin respuesta de la pestaña → cerrando sesión para recrearla");
                    alive.set(false);
                    break;
                }
            }

            try {
                Thread.sleep(POLL_MS);
            } catch (InterruptedException ie) {
                return;
            }
        }
    }

    private void procesarEstado(Map<String, Object> st) {
        // 1) Health-check del hook: ausente, de otra versión o APAGADO
        boolean hookOk = Boolean.TRUE.equals(st.get("hook"))
                && !Boolean.TRUE.equals(st.get("dis"))
                && st.get("v") instanceof Number vn
                && vn.intValue() == KeyFacilScripts.VERSION;
        if (!hookOk) {
            System.out.println("♻️ [" + shortId() + "] hook ausente/apagado/desactualizado → reinyectando");
            inyectarHookAhora();
        }

        // 2) Visibilidad
        String vis = String.valueOf(st.get("vis"));
        if (!vis.equals(ultimaVisibilidad)) {
            System.out.println("👁️ [" + shortId() + "] pestaña " + vis);
            ultimaVisibilidad = vis;
        }
        if ("hidden".equals(vis)
                && System.currentTimeMillis() - ultimoAntiThrottle > ANTI_THROTTLE_CADA_MS) {
            evitarThrottling();
        }

        // 3) Documento nuevo (recarga)
        String boot = st.get("boot") instanceof String bs ? bs : null;
        if (boot != null && !boot.equals(ultimoBoot)) {
            ultimoBoot = boot;
            ultimoSeq = 0;
        }

        // 4) Eventos de venta
        Object itemsObj = st.get("items");
        boolean eraPrimero = primerPoll;
        primerPoll = false;
        if (!(itemsObj instanceof List<?> items) || items.isEmpty())
            return;

        long now = st.get("now") instanceof Number nn ? nn.longValue() : System.currentTimeMillis();
        int viejosSilenciosos = 0;

        for (Object o : items) {
            if (cerrando)
                return;
            if (!(o instanceof Map<?, ?> item))
                continue;

            long seq = item.get("s") instanceof Number sn ? sn.longValue() : 0;
            if (seq <= ultimoSeq)
                continue;
            ultimoSeq = seq;

            long t = item.get("t") instanceof Number tn ? tn.longValue() : 0;
            long edad = now - t;
            if (t > 0 && edad > MAX_EDAD_VENTA_MS) {
                if (eraPrimero) {
                    viejosSilenciosos++;
                } else {
                    obsoletasSeguidas++;
                    System.out.println("⏳ [" + shortId() + "] venta DESCARTADA por antigua ("
                            + (edad / 1000) + " s). No se abre la caja.");
                }
                continue;
            }

            Object arr = item.get("a");
            if (arr instanceof List<?> l) {
                List<String> strs = new ArrayList<>();
                for (Object x : l)
                    strs.add(x != null ? x.toString() : "");
                if (!strs.isEmpty()) {
                    obsoletasSeguidas = 0;
                    reinicios = 0;
                    System.out.println("📡 [" + shortId() + "] evento de venta");
                    processor.procesarDesdePolling(strs);
                }
            }
        }

        if (viejosSilenciosos > 0)
            System.out.println("🧹 [" + shortId() + "] " + viejosSilenciosos
                    + " evento(s) viejos previos a la conexión ignorados");

        // 5) Auto-reparación
        if (obsoletasSeguidas >= OBSOLETAS_PARA_REINICIAR) {
            obsoletasSeguidas = 0;
            if (++reinicios > MAX_REINICIOS) {
                System.out.println("🔴 [" + shortId() + "] no se recupera → cerrando sesión para recrearla");
                alive.set(false);
            } else {
                reiniciarHook();
            }
        }
    }

    // =====================================================
    // CDP
    // =====================================================
    Map<String, Object> enviar(String method, Map<String, Object> params, int timeoutMs)
            throws Exception {
        if (!alive.get())
            throw new RuntimeException("Session dead");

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

        try {
            ws.sendText(GSON.toJson(cmd), true).whenComplete((w, err) -> {
                if (err != null) {
                    alive.set(false);
                    CompletableFuture<Map<String, Object>> f = futures.remove(id);
                    if (f != null)
                        f.completeExceptionally(err);
                }
            });
        } catch (Exception e) {
            alive.set(false);
            futures.remove(id);
            throw e;
        }

        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            futures.remove(id);
            throw e;
        }
    }

    @SuppressWarnings("unchecked")
    void fetchObjectAsJson(String objectId, java.util.function.Consumer<String> callback) {
        VENTA_EXECUTOR.submit(() -> {
            try {
                if (cerrando) { callback.accept(null); return; }
                Map<String, Object> params = new LinkedHashMap<>();
                params.put("objectId", objectId);
                params.put("functionDeclaration",
                        "function(){ try { return JSON.stringify(this); } catch(e) { return null; } }");
                params.put("returnByValue", true);

                Map<String, Object> resp = enviar("Runtime.callFunctionOn", params, 3000);
                Map<String, Object> result = (Map<String, Object>) resp.get("result");
                if (result == null) { callback.accept(null); return; }
                Map<String, Object> inner = (Map<String, Object>) result.get("result");
                if (inner == null) { callback.accept(null); return; }
                Object value = inner.get("value");
                callback.accept(value != null ? value.toString() : null);
            } catch (Exception e) {
                callback.accept(null);
            }
        });
    }

    /**
     * Cierre idempotente. Limpia la página SOLO si la sesión sigue viva (apagado ordenado);
     * si ya estaba caída no hay nada que limpiar. NO hace detach explícito: cerrar el WS
     * desvincula la sesión sin afectar a otras sesiones de la misma pestaña.
     */
    void close() {
        synchronized (cierreLock) {
            if (cerrada)
                return;
            cerrada = true;
            cerrando = true;

            if (worker != null)
                worker.interrupt();

            if (alive.get() && sessionId != null)
                limpiarNavegador();

            alive.set(false);
            failAll(new RuntimeException("Session closed"));
            try {
                ws.sendClose(WebSocket.NORMAL_CLOSURE, "done");
            } catch (Exception ignored) { }
        }
    }

    private void limpiarNavegador() {
        try {
            if (hookScriptId != null) {
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("identifier", hookScriptId);
                enviar("Page.removeScriptToEvaluateOnNewDocument", p, 1500);
            }
        } catch (Exception ignored) { }

        try {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("expression", "(function(){window.__keyfacilDisabled=true;window.__keyfacilQueue=[];})()");
            p.put("returnByValue", true);
            enviar("Runtime.evaluate", p, 2000);
            System.out.println("🧹 [" + shortId() + "] Hook de apertura DESINSTALADO");
        } catch (Exception e) {
            System.err.println("⚠️ [" + shortId() + "] no se pudo limpiar hook: " + e.getMessage());
        }

        if (ANTI_THROTTLE) {
            try {
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("enabled", false);
                enviar("Emulation.setFocusEmulationEnabled", p, 1000);
            } catch (Exception ignored) { }
        }
    }
}