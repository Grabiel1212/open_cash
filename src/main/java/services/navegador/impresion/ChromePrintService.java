package services.navegador.impresion;

import java.io.File;
import java.net.URI;
import java.net.http.WebSocket;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import helpers.MensajeHelper;
import services.cash.ConfigManagerDB;
import services.tunnel.TunnelConfig;

/**
 * ChromePrintService multi-pestaña (v5).
 *
 * - NO usa Runtime.enable (el polling no lo necesita; evitaba saturar el puente con los logs del ERP).
 * - NO hace Target.detachFromTarget al apagar: cerrar el WS ya desvincula, sin afectar
 *   a la sesión de apertura de caja en la misma pestaña.
 * - Un evento de desvinculación solo cierra la sesión si es de SU sessionId.
 * - Una pestaña se considera cerrada tras varias lecturas seguidas sin verla (no por un fallo puntual).
 * - Si el poll recibe "sesión inexistente" se cierra para recrearla; los timeouts se toleran más.
 */
public class ChromePrintService {

    private static final String POLL_EXPR = "(function(){"
            + "var q=window.__kfPrintQueue||[];window.__kfPrintQueue=[];"
            + "return JSON.stringify({ok:window.__kfDetectorV===" + ChromePrintDetectorScript.VERSION + ",n:q.length});"
            + "})()";

    private static final long POLL_MS = 400;
    private static final int POLL_MAX_FALLOS = 8;
    private static final long BACKOFF_MS = 3000;
    private static final int AUSENCIAS_PARA_CERRAR = 3;

    private final ConfigManagerDB configManager;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Map<String, PrintSession> sessions = new ConcurrentHashMap<>();
    private final Set<String> conectando = ConcurrentHashMap.newKeySet();
    private final Map<String, Long> ultimoIntento = new ConcurrentHashMap<>();
    private final Map<String, Integer> ausencias = new ConcurrentHashMap<>();

    private Thread worker;
    private volatile long lastPreviewPrintTs = 0;

    public ChromePrintService(ConfigManagerDB configManager) {
        this.configManager = configManager;
    }

    public boolean isRunning() {
        return running.get();
    }

    public void start() {
        if (!running.compareAndSet(false, true))
            return;
        worker = new Thread(this::bucle, "ChromePrintService");
        worker.setDaemon(true);
        worker.start();
        MensajeHelper.info("🖨️ ChromePrintService iniciado (túnel CDP " + TunnelConfig.CDP_BASE + ")");
    }

    /** Apaga el servicio Y limpia las pestañas. Bloquea hasta terminar la limpieza. */
    public void stop() {
        boolean estabaCorriendo = running.compareAndSet(true, false);
        if (worker != null)
            worker.interrupt();
        cerrarTodasLasSesiones();
        conectando.clear();
        ultimoIntento.clear();
        ausencias.clear();
        if (estabaCorriendo)
            MensajeHelper.info("🛑 ChromePrintService detenido");
    }

    private void cerrarTodasLasSesiones() {
        for (PrintSession s : sessions.values()) {
            try {
                s.cerrar();
            } catch (Exception ignored) {
            }
        }
        sessions.clear();
    }

    public void abrirNavegador() {
        new Thread(() -> {
            try {
                if (!TunnelConfig.disponible()) {
                    MensajeHelper.error("El puente CDP no responde en " + TunnelConfig.CDP_BASE, null);
                    return;
                }
                MensajeHelper.info("Abre esta URL en tu Chrome:\n" + TunnelConfig.URL_NUEVA_VENTA);
            } catch (Exception e) {
                MensajeHelper.error("No se pudo abrir la pestaña: " + e.getMessage(), e);
            }
        }, "AbrirPestanaPrint").start();
    }

    // =====================================================
    // Loop principal
    // =====================================================
    private void bucle() {
        try {
            if (!TunnelConfig.disponible()) {
                MensajeHelper.error("El puente CDP no responde en " + TunnelConfig.CDP_BASE, null);
                running.set(false);
                return;
            }
            System.out.println("🖨️ ChromePrintService conectado al túnel → " + TunnelConfig.CDP_BASE);
            System.out.println("👉 Esperando pestañas KeyFácil con botón IMPRIMIR...");

            aplicarImpresoraComoDefault();

            while (running.get()) {
                try {
                    List<Map<String, Object>> pestanas = TunnelConfig.pestanasKeyFacil();
                    if (!running.get())
                        break;

                    Set<String> idsActuales = new HashSet<>();
                    if (pestanas != null) {
                        for (Map<String, Object> t : pestanas) {
                            Object id = t.get("id");
                            if (id != null)
                                idsActuales.add(id.toString());
                        }
                    }

                    // 1) Limpiar sesiones caídas o de pestañas ausentes VARIAS lecturas seguidas
                    Iterator<Map.Entry<String, PrintSession>> it = sessions.entrySet().iterator();
                    while (it.hasNext()) {
                        Map.Entry<String, PrintSession> e = it.next();
                        String key = e.getKey();
                        PrintSession ps = e.getValue();

                        boolean presente = idsActuales.contains(key);
                        int aus = 0;
                        if (presente)
                            ausencias.remove(key);
                        else
                            aus = ausencias.merge(key, 1, Integer::sum);

                        if ((!presente && aus >= AUSENCIAS_PARA_CERRAR) || !ps.wsAlive) {
                            ps.cerrarWs();
                            it.remove();
                            ausencias.remove(key);
                            System.out.println("🔴 Print session cerrada: " + ps.shortId());
                        }
                    }

                    ultimoIntento.keySet().removeIf(id -> !idsActuales.contains(id));
                    ausencias.keySet().removeIf(id -> !sessions.containsKey(id));

                    // 2) Conectar pestañas nuevas / recuperar caídas (hilo aparte)
                    if (pestanas != null) {
                        for (Map<String, Object> t : pestanas) {
                            if (!running.get())
                                break;
                            Object type = t.get("type");
                            Object urlObj = t.get("url");
                            Object idObj = t.get("id");
                            if (type == null || urlObj == null || idObj == null)
                                continue;
                            if (!"page".equals(type.toString()))
                                continue;
                            if (!urlObj.toString().contains(TunnelConfig.KEYFACIL_HOST))
                                continue;

                            final String id = idObj.toString();
                            if (sessions.containsKey(id))
                                continue;
                            if (conectando.contains(id))
                                continue;

                            long ahora = System.currentTimeMillis();
                            Long prev = ultimoIntento.get(id);
                            if (prev != null && ahora - prev < BACKOFF_MS)
                                continue;
                            ultimoIntento.put(id, ahora);

                            conectando.add(id);
                            final String furl = urlObj.toString();
                            Thread connector = new Thread(() -> {
                                PrintSession ps = null;
                                try {
                                    ps = new PrintSession(id);
                                    ps.conectar();

                                    if (!running.get()) {
                                        ps.cerrar();
                                        return;
                                    }
                                    sessions.put(id, ps);
                                    if (!running.get()) {
                                        sessions.remove(id);
                                        ps.cerrar();
                                        return;
                                    }

                                    ps.iniciar();

                                    if (!running.get()) {
                                        sessions.remove(id);
                                        ps.cerrar();
                                        return;
                                    }
                                    System.out.println("🖨️ Print session creada: "
                                            + ps.shortId() + " → " + furl);
                                } catch (Exception ex) {
                                    System.err.println("❌ No se pudo conectar print session "
                                            + id.substring(0, 8) + ": " + ex.getMessage());
                                } finally {
                                    conectando.remove(id);
                                }
                            }, "PrintConn-" + id.substring(0, 8));
                            connector.setDaemon(true);
                            connector.start();
                        }
                    }

                    // 3) Fallback Ctrl+P manual
                    detectarYForzarImpresionTicket();

                    Thread.sleep(1000);
                } catch (InterruptedException ie) {
                    break;
                } catch (Exception e) {
                    System.err.println("⚠️ ChromePrintService: " + e.getMessage());
                    try {
                        Thread.sleep(1500);
                    } catch (InterruptedException ignored) {
                        break;
                    }
                }
            }
        } catch (Exception e) {
            MensajeHelper.error("Error en ChromePrintService: " + e.getMessage(), e);
        } finally {
            running.set(false);
            cerrarTodasLasSesiones();
            conectando.clear();
            ultimoIntento.clear();
            ausencias.clear();
        }
    }

    private void aplicarImpresoraComoDefault() {
        if (configManager == null)
            return;
        String impresora = null;
        try {
            impresora = configManager.getImpresoraSeleccionada();
        } catch (Exception ignored) {
        }

        if (impresora == null || impresora.isBlank()) {
            System.out.println("⚠️ ChromePrintService: no hay impresora seleccionada en Home.");
            return;
        }
        try {
            String nombreEscapado = impresora.replace("'", "''");
            String ps = "(New-Object -ComObject WScript.Network).SetDefaultPrinter('" + nombreEscapado + "')";
            ProcessBuilder pb = new ProcessBuilder("powershell", "-NoProfile", "-Command", ps);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            p.waitFor(5, TimeUnit.SECONDS);
            System.out.println("🖨️ Impresora default → " + impresora);
        } catch (Exception e) {
            System.err.println("⚠️ No se pudo setear la impresora default: " + e.getMessage());
        }
    }

    // =====================================================
    // Fallback Ctrl+P manual
    // =====================================================
    private void detectarYForzarImpresionTicket() {
        try {
            List<Map<String, Object>> targets = TunnelConfig.obtenerTargets();
            if (targets == null)
                return;
            boolean hayPreview = false;
            for (Map<String, Object> t : targets) {
                Object url = t.get("url");
                Object type = t.get("type");
                if (url == null || type == null)
                    continue;
                if (!"page".equals(type.toString()))
                    continue;
                if (url.toString().startsWith("chrome://print")) {
                    hayPreview = true;
                    break;
                }
            }
            if (!hayPreview)
                return;
            if (!running.get())
                return;

            long now = System.currentTimeMillis();
            if (now - lastPreviewPrintTs < 5000)
                return;
            lastPreviewPrintTs = now;

            System.out.println("⚠️ Preview nativo detectado (Ctrl+P) → imprimiendo ticket 80mm...");

            PrintSession elegida = null;
            for (PrintSession ps : sessions.values()) {
                if (ps.wsAlive) {
                    elegida = ps;
                    break;
                }
            }
            if (elegida != null) {
                final PrintSession fe = elegida;
                new Thread(fe::imprimirTicket80mm, "PrintPreview-" + fe.shortId()).start();
            } else {
                System.err.println("⚠️ No hay sesión viva para imprimir preview.");
            }
            cerrarPestanasPreview();
        } catch (Exception e) {
            System.err.println("detectarYForzarImpresionTicket: " + e.getMessage());
        }
    }

    private void cerrarPestanasPreview() {
        try {
            List<Map<String, Object>> targets = TunnelConfig.obtenerTargets();
            if (targets == null)
                return;
            for (Map<String, Object> t : targets) {
                Object url = t.get("url");
                Object id = t.get("id");
                Object type = t.get("type");
                if (url == null || id == null || type == null)
                    continue;
                if (!"page".equals(type.toString()))
                    continue;
                if (!url.toString().startsWith("chrome://print"))
                    continue;
                try {
                    cerrarTarget(id.toString());
                } catch (Exception ignored) {
                }
            }
        } catch (Exception e) {
            System.err.println("cerrarPestanasPreview: " + e.getMessage());
        }
    }

    private void cerrarTarget(String targetId) throws Exception {
        final WebSocket[] wsRef = new WebSocket[1];
        String browserWs = TunnelConfig.obtenerBrowserWsUrl();

        wsRef[0] = TunnelConfig.HTTP.newWebSocketBuilder()
                .buildAsync(URI.create(browserWs), new WebSocket.Listener() {
                    @Override
                    public void onOpen(WebSocket w) {
                        w.request(1);
                    }

                    @Override
                    public CompletionStage<?> onText(WebSocket w, CharSequence d, boolean last) {
                        w.request(1);
                        return null;
                    }
                }).get(3000, TimeUnit.MILLISECONDS);

        Map<String, Object> params = new LinkedHashMap<>();
        params.put("targetId", targetId);

        Map<String, Object> cmd = new LinkedHashMap<>();
        cmd.put("id", 1);
        cmd.put("method", "Target.closeTarget");
        cmd.put("params", params);

        wsRef[0].sendText(TunnelConfig.GSON.toJson(cmd), true);
        Thread.sleep(150);
        try {
            wsRef[0].sendClose(WebSocket.NORMAL_CLOSURE, "bye");
        } catch (Exception ignored) {
        }
    }

    // =====================================================
    // Impresión en impresora térmica (compartido)
    // =====================================================
    private void enviarPDFAImpresoraTermica(File pdfFile) {
        try {
            javax.print.PrintService impresora = null;
            String nombreImpresora = null;
            if (configManager != null) {
                try {
                    nombreImpresora = configManager.getImpresoraSeleccionada();
                } catch (Exception ignored) {
                }
            }

            javax.print.PrintService[] todos = javax.print.PrintServiceLookup.lookupPrintServices(null, null);
            if (nombreImpresora != null && !nombreImpresora.isBlank()) {
                for (javax.print.PrintService ps : todos) {
                    if (ps.getName().equalsIgnoreCase(nombreImpresora)) {
                        impresora = ps;
                        break;
                    }
                }
            }
            if (impresora == null)
                impresora = javax.print.PrintServiceLookup.lookupDefaultPrintService();
            if (impresora == null) {
                System.err.println("⚠️ No se encontró impresora para el ticket.");
                return;
            }

            javax.print.attribute.PrintRequestAttributeSet attrs = new javax.print.attribute.HashPrintRequestAttributeSet();
            javax.print.attribute.standard.MediaSizeName mediaName = javax.print.attribute.standard.MediaSize.findMedia(
                    80, 297, javax.print.attribute.standard.MediaSize.MM);
            if (mediaName != null)
                attrs.add(mediaName);

            attrs.add(new javax.print.attribute.standard.MediaPrintableArea(
                    0f, 0f, 80f, 297f, javax.print.attribute.standard.MediaPrintableArea.MM));
            attrs.add(javax.print.attribute.standard.OrientationRequested.PORTRAIT);
            attrs.add(javax.print.attribute.standard.PrintQuality.NORMAL);

            javax.print.DocPrintJob job = impresora.createPrintJob();
            javax.print.DocFlavor flavor = javax.print.DocFlavor.INPUT_STREAM.AUTOSENSE;
            try (java.io.FileInputStream fis = new java.io.FileInputStream(pdfFile)) {
                javax.print.SimpleDoc doc = new javax.print.SimpleDoc(fis, flavor, null);
                job.print(doc, attrs);
            }
            System.out.println("✅ Ticket 80mm enviado a: " + impresora.getName());

        } catch (Exception e) {
            System.err.println("❌ Error enviando ticket a impresora: " + e.getMessage());
            e.printStackTrace();
        }
    }

    // =====================================================
    // PrintSession: una por pestaña
    // =====================================================
    private class PrintSession {
        final String tabId;
        volatile WebSocket ws;
        volatile boolean wsAlive = false;
        volatile boolean detenida = false;
        volatile String sessionId = null;
        volatile String scriptId = null;
        volatile long lastPrintTs = 0;
        final AtomicInteger idGen = new AtomicInteger(0);
        final Map<Integer, CompletableFuture<Map<String, Object>>> futures = new ConcurrentHashMap<>();

        private final Object injLock = new Object();
        private final Object cierreLock = new Object();
        private boolean cerrada = false;

        PrintSession(String tabId) {
            this.tabId = tabId;
        }

        String shortId() {
            return tabId.substring(0, Math.min(8, tabId.length()));
        }

        void conectar() throws Exception {
            try {
                String wsUrl = TunnelConfig.buscarWsUrlDePestana(tabId);
                if (wsUrl == null)
                    throw new RuntimeException("No hay wsUrl para " + shortId());

                WebSocket socket = TunnelConfig.HTTP.newWebSocketBuilder()
                        .buildAsync(URI.create(wsUrl), new WsListener(this))
                        .get(5000, TimeUnit.MILLISECONDS);

                this.ws = socket;
                this.wsAlive = true;

                Map<String, Object> attach = new LinkedHashMap<>();
                attach.put("targetId", tabId);
                attach.put("flatten", true);
                Map<String, Object> attachResp = enviar("Target.attachToTarget", attach, 3000);

                @SuppressWarnings("unchecked")
                Map<String, Object> attachResult = (Map<String, Object>) attachResp.get("result");
                if (attachResult == null || !(attachResult.get("sessionId") instanceof String sid)) {
                    throw new RuntimeException("Target.attachToTarget no devolvió sessionId");
                }
                this.sessionId = sid;

                // Sin Runtime.enable: el polling usa Runtime.evaluate, que no lo necesita.
                try {
                    enviar("Page.enable", new LinkedHashMap<>(), 3000);
                } catch (Exception ignored) {
                }

                System.out.println("✅ Print session lista: " + shortId()
                        + " (session " + sid.substring(0, Math.min(8, sid.length())) + ")");
            } catch (Exception e) {
                cerrarWs();
                throw e;
            }
        }

        /** Instala el detector en documentos nuevos, lo inyecta ahora y arranca el polling. */
        @SuppressWarnings("unchecked")
        void iniciar() {
            try {
                Map<String, Object> sp = new LinkedHashMap<>();
                sp.put("source", ChromePrintDetectorScript.SCRIPT);
                Map<String, Object> r = enviar("Page.addScriptToEvaluateOnNewDocument", sp, 3000);
                Object res = r.get("result");
                if (res instanceof Map<?, ?> m && m.get("identifier") instanceof String s)
                    scriptId = s;
            } catch (Exception ignored) {
            }
            inyectarDetector();

            if (detenida)
                return;
            Thread t = new Thread(this::loopPolling, "PrintPoll-" + shortId());
            t.setDaemon(true);
            t.start();
            System.out.println("📡 [" + shortId() + "] Polling de impresión iniciado");
        }

        /** Cierre COMPLETO: desinstala el detector del navegador y luego cierra el WS. Idempotente. */
        void cerrar() {
            synchronized (cierreLock) {
                if (cerrada)
                    return;
                cerrada = true;
                detenida = true;
                if (wsAlive && sessionId != null)
                    desinstalar();
                cerrarWs();
            }
        }

        /** Best-effort: deja la pestaña como si el servicio nunca hubiera existido. Sin detach explícito. */
        private void desinstalar() {
            synchronized (injLock) {
                try {
                    if (scriptId != null) {
                        Map<String, Object> p = new LinkedHashMap<>();
                        p.put("identifier", scriptId);
                        enviar("Page.removeScriptToEvaluateOnNewDocument", p, 1500);
                    }
                } catch (Exception ignored) {
                }
                try {
                    Map<String, Object> p = new LinkedHashMap<>();
                    p.put("expression", ChromePrintDetectorScript.UNINSTALL);
                    p.put("returnByValue", true);
                    enviar("Runtime.evaluate", p, 2000);
                    System.out.println("🧹 [" + shortId() + "] Detector de impresión DESINSTALADO");
                } catch (Exception e) {
                    System.err.println("⚠️ [" + shortId() + "] no se pudo desinstalar detector: " + e.getMessage());
                }
            }
        }

        void cerrarWs() {
            detenida = true;
            wsAlive = false;
            WebSocket w = ws;
            ws = null;
            if (w != null) {
                try {
                    w.sendClose(WebSocket.NORMAL_CLOSURE, "bye");
                } catch (Exception ignored) {
                }
            }
            failAll(new RuntimeException("Sesión cerrada"));
        }

        void failAll(Throwable err) {
            for (CompletableFuture<Map<String, Object>> f : futures.values())
                f.completeExceptionally(err);
            futures.clear();
        }

        Map<String, Object> enviar(String metodo, Map<String, Object> params, int timeoutMs) throws Exception {
            WebSocket socket = ws;
            if (!wsAlive || socket == null)
                throw new RuntimeException("WS no conectado");

            int id = idGen.incrementAndGet();
            CompletableFuture<Map<String, Object>> future = new CompletableFuture<>();
            futures.put(id, future);

            Map<String, Object> cmd = new LinkedHashMap<>();
            cmd.put("id", id);
            cmd.put("method", metodo);
            cmd.put("params", params);

            if (sessionId != null && !metodo.startsWith("Target.")) {
                cmd.put("sessionId", sessionId);
            }

            socket.sendText(TunnelConfig.GSON.toJson(cmd), true).whenComplete((w, err) -> {
                if (err != null) {
                    wsAlive = false;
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

        @SuppressWarnings("unchecked")
        void inyectarDetector() {
            synchronized (injLock) {
                if (detenida)
                    return;
                try {
                    Map<String, Object> params = new LinkedHashMap<>();
                    params.put("expression", ChromePrintDetectorScript.SCRIPT);
                    params.put("awaitPromise", false);
                    Map<String, Object> resp = enviar("Runtime.evaluate", params, 3000);

                    Map<String, Object> result = (Map<String, Object>) resp.get("result");
                    if (result != null) {
                        Object exc = result.get("exceptionDetails");
                        if (exc != null)
                            System.err.println("⚠️ Detector JS exception [" + shortId() + "]: " + exc);
                    }
                } catch (Exception e) {
                    System.err.println("⚠️ No se pudo inyectar detector en " + shortId() + ": " + e.getMessage());
                }
            }
        }

        private boolean esErrorDeSesionPerdida(Object error) {
            String low = String.valueOf(error).toLowerCase();
            return low.contains("no session") || low.contains("session with given id")
                    || low.contains("target closed") || low.contains("detached");
        }

        @SuppressWarnings("unchecked")
        private void loopPolling() {
            int fallos = 0;
            while (wsAlive && !detenida && running.get() && !Thread.currentThread().isInterrupted()) {
                try {
                    Map<String, Object> p = new LinkedHashMap<>();
                    p.put("expression", POLL_EXPR);
                    p.put("returnByValue", true);
                    Map<String, Object> resp = enviar("Runtime.evaluate", p, 4000);

                    if (detenida || !running.get())
                        return;

                    if (resp.get("error") != null) {
                        if (esErrorDeSesionPerdida(resp.get("error"))) {
                            System.err.println("🔴 [" + shortId() + "] sesión de impresión perdida → recreando");
                            wsAlive = false;
                            return;
                        }
                        throw new RuntimeException("CDP error: " + resp.get("error"));
                    }

                    Map<String, Object> res = (Map<String, Object>) resp.get("result");
                    Map<String, Object> inner = res != null ? (Map<String, Object>) res.get("result") : null;
                    Object val = inner != null ? inner.get("value") : null;
                    if (!(val instanceof String json))
                        throw new RuntimeException("Respuesta de polling inválida");

                    Map<String, Object> st = TunnelConfig.GSON.fromJson(json, Map.class);
                    fallos = 0;

                    if (!Boolean.TRUE.equals(st.get("ok"))) {
                        System.out.println("♻️ [" + shortId() + "] Detector ausente → reinyectando");
                        inyectarDetector();
                    }

                    Object n = st.get("n");
                    if (n instanceof Number num && num.intValue() > 0) {
                        System.out.println("🚀 [" + shortId() + "] window.print interceptado → imprimiendo...");
                        new Thread(this::imprimirTicket80mm, "PrintJob-" + shortId()).start();
                    }

                    Thread.sleep(POLL_MS);
                } catch (InterruptedException ie) {
                    return;
                } catch (Exception e) {
                    if (detenida || !running.get())
                        return;
                    if (++fallos >= POLL_MAX_FALLOS) {
                        System.err.println("⚠️ [" + shortId() + "] polling falló " + POLL_MAX_FALLOS
                                + " veces (" + e.getMessage() + ") → cerrando sesión");
                        wsAlive = false;
                        return;
                    }
                    try {
                        Thread.sleep(500);
                    } catch (InterruptedException ie) {
                        return;
                    }
                }
            }
        }

        @SuppressWarnings("unchecked")
        synchronized void imprimirTicket80mm() {
            if (detenida || !running.get()) {
                return;
            }
            if (!wsAlive || ws == null) {
                System.err.println("❌ [" + shortId() + "] WS no conectado, no puedo imprimir.");
                return;
            }

            long now = System.currentTimeMillis();
            if (now - lastPrintTs < 5000)
                return;
            lastPrintTs = now;

            try {
                Map<String, Object> params = new LinkedHashMap<>();
                params.put("landscape", false);
                params.put("displayHeaderFooter", false);
                params.put("printBackground", true);
                params.put("preferCSSPageSize", true);
                params.put("paperWidth", 3.15);
                params.put("paperHeight", 11.69);
                params.put("marginTop", 0.0);
                params.put("marginBottom", 0.0);
                params.put("marginLeft", 0.0);
                params.put("marginRight", 0.0);
                params.put("scale", 1.0);

                Map<String, Object> resultado = enviar("Page.printToPDF", params, 12000);
                Map<String, Object> result = (Map<String, Object>) resultado.get("result");
                if (result == null) {
                    System.err.println("❌ [" + shortId() + "] printToPDF sin resultado.");
                    return;
                }
                String base64Pdf = (String) result.get("data");
                if (base64Pdf == null || base64Pdf.isEmpty()) {
                    System.err.println("⚠️ [" + shortId() + "] No se generó PDF.");
                    return;
                }
                if (detenida || !running.get())
                    return;

                byte[] pdfBytes = java.util.Base64.getDecoder().decode(base64Pdf);
                File archivoTemporal = File.createTempFile("ticket_keyfacil_", ".pdf");
                archivoTemporal.deleteOnExit();
                try (java.io.FileOutputStream fos = new java.io.FileOutputStream(archivoTemporal)) {
                    fos.write(pdfBytes);
                }
                System.out.println("📄 [" + shortId() + "] PDF ticket 80mm (" + pdfBytes.length + " bytes)");
                enviarPDFAImpresoraTermica(archivoTemporal);
            } catch (Exception e) {
                System.err.println("❌ [" + shortId() + "] Error imprimiendo ticket: " + e.getMessage());
            }
        }
    }

    // =====================================================
    // WsListener: uno por sesión
    // =====================================================
    private class WsListener implements WebSocket.Listener {
        private final PrintSession session;
        private final StringBuilder buf = new StringBuilder();

        WsListener(PrintSession session) {
            this.session = session;
        }

        @Override
        public void onOpen(WebSocket w) {
            w.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket w, CharSequence data, boolean last) {
            buf.append(data);
            if (last) {
                String msg = buf.toString();
                buf.setLength(0);
                try {
                    handleMessage(session, msg);
                } catch (Exception ignored) {
                }
            }
            w.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket w, int code, String reason) {
            session.wsAlive = false;
            session.failAll(new RuntimeException("WS closed"));
            System.out.println("🔴 Print WS cerrado [" + session.shortId() + "]: " + code);
            return null;
        }

        @Override
        public void onError(WebSocket w, Throwable error) {
            session.wsAlive = false;
            session.failAll(error);
            System.err.println("🔴 Print WS error [" + session.shortId() + "]: " + error);
        }
    }

    @SuppressWarnings("unchecked")
    private void handleMessage(PrintSession session, String msg) {
        Map<String, Object> parsed;
        try {
            parsed = TunnelConfig.GSON.fromJson(msg, Map.class);
        } catch (Exception e) {
            return;
        }
        if (parsed == null)
            return;

        Object idObj = parsed.get("id");
        if (idObj instanceof Number) {
            int id = ((Number) idObj).intValue();
            CompletableFuture<Map<String, Object>> f = session.futures.remove(id);
            if (f != null)
                f.complete(parsed);
            return;
        }

        Object methodObj = parsed.get("method");
        if (!(methodObj instanceof String method))
            return;

        if ("Target.detachedFromTarget".equals(method)) {
            Object p = parsed.get("params");
            String sidEvt = (p instanceof Map<?, ?> pm && pm.get("sessionId") instanceof String s) ? s : null;
            String mia = session.sessionId;
            // Solo nos importa la desvinculación de NUESTRA sesión
            if (sidEvt == null || mia == null || !sidEvt.equals(mia))
                return;
            if (!session.detenida) {
                System.out.println("🔴 [" + session.shortId() + "] CDP desvinculado → forzando reconexión");
                session.wsAlive = false;
                session.failAll(new RuntimeException("Target detached"));
            }
        }
    }
}