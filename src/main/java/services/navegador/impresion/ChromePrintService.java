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
 * ChromePrintService multi-pestaña.
 *
 * Mantiene UNA PrintSession por cada pestaña de KeyFácil abierta.
 * Cada sesión tiene su propio WebSocket, sessionId, detector inyectado
 * y debounce de impresión. Así funciona con 1, 3, 5 o N pestañas.
 */
public class ChromePrintService {

    private static final long REINJECT_MS = 20_000;

    private final ConfigManagerDB configManager;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Map<String, PrintSession> sessions = new ConcurrentHashMap<>();
    private final Set<String> conectando = ConcurrentHashMap.newKeySet();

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

    public void stop() {
        if (!running.compareAndSet(true, false))
            return;
        if (worker != null)
            worker.interrupt();
        for (PrintSession s : sessions.values())
            s.cerrarWs();
        sessions.clear();
        conectando.clear();
        MensajeHelper.info("🛑 ChromePrintService detenido");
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

                    Set<String> idsActuales = new HashSet<>();
                    for (Map<String, Object> t : pestanas) {
                        Object id = t.get("id");
                        if (id != null)
                            idsActuales.add(id.toString());
                    }

                    // 1) Limpiar sesiones muertas o de pestañas que ya no existen
                    Iterator<Map.Entry<String, PrintSession>> it = sessions.entrySet().iterator();
                    while (it.hasNext()) {
                        Map.Entry<String, PrintSession> e = it.next();
                        PrintSession ps = e.getValue();
                        if (!idsActuales.contains(e.getKey()) || !ps.wsAlive) {
                            ps.cerrarWs();
                            it.remove();
                            System.out.println("🔴 Print session cerrada: " + ps.shortId());
                        }
                    }

                    // 2) Conectar pestañas nuevas (en hilo aparte, no bloquea el loop)
                    for (Map<String, Object> t : pestanas) {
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

                        conectando.add(id);
                        final String furl = urlObj.toString();
                        Thread connector = new Thread(() -> {
                            try {
                                PrintSession ps = new PrintSession(id);
                                ps.conectar();
                                sessions.put(id, ps);
                                ps.inyectarDetector();
                                ps.lastInject = System.currentTimeMillis();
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

                    // 3) Re-inyectar detector periódicamente en cada sesión viva
                    long now = System.currentTimeMillis();
                    for (PrintSession ps : sessions.values()) {
                        if (ps.wsAlive && now - ps.lastInject > REINJECT_MS) {
                            ps.inyectarDetector();
                            ps.lastInject = now;
                        }
                    }

                    // 4) Fallback Ctrl+P manual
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
            for (PrintSession s : sessions.values())
                s.cerrarWs();
            sessions.clear();
            conectando.clear();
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
                elegida.imprimirTicket80mm();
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
            for (Map<String, Object> t : TunnelConfig.obtenerTargets()) {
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
        volatile String sessionId = null;
        volatile long lastInject = 0;
        volatile long lastPrintTs = 0;
        final AtomicInteger idGen = new AtomicInteger(0);
        final Map<Integer, CompletableFuture<Map<String, Object>>> futures = new ConcurrentHashMap<>();

        PrintSession(String tabId) {
            this.tabId = tabId;
        }

        String shortId() {
            return tabId.substring(0, Math.min(8, tabId.length()));
        }

        void conectar() throws Exception {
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

            enviar("Runtime.enable", new LinkedHashMap<>(), 3000);
            try {
                enviar("Page.enable", new LinkedHashMap<>(), 3000);
            } catch (Exception ignored) {
            }

            System.out.println("✅ Print session lista: " + shortId()
                    + " (session " + sid.substring(0, Math.min(8, sid.length())) + ")");
        }

        void cerrarWs() {
            wsAlive = false;
            WebSocket w = ws;
            ws = null;
            if (w != null) {
                try {
                    w.sendClose(WebSocket.NORMAL_CLOSURE, "bye");
                } catch (Exception ignored) {
                }
            }
            futures.clear();
        }

        Map<String, Object> enviar(String metodo, Map<String, Object> params, int timeoutMs) throws Exception {
            if (!wsAlive || ws == null)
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

            ws.sendText(TunnelConfig.GSON.toJson(cmd), true).whenComplete((w, err) -> {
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
            String script = """
                    (function() {
                        try {
                            var HOST_OK = 'keyfacil-erp.vitekey.com';
                            var HASH_OK = '/ventas/nuevo';
                            var MARK    = 'data-kf-print-clicked';
                            var VENTA_WINDOW_MS = 60000;

                            if (window.__kfPrintObserver) {
                                try { window.__kfPrintObserver.disconnect(); } catch (e) {}
                                window.__kfPrintObserver = null;
                            }
                            if (window.__kfPrintHashHandler) {
                                try { window.removeEventListener('hashchange', window.__kfPrintHashHandler); } catch (e) {}
                                window.__kfPrintHashHandler = null;
                            }

                            var metodos = ['log','info','warn','error','debug'];
                            for (var k = 0; k < metodos.length; k++) {
                                (function(nombre) {
                                    var actual = console[nombre];
                                    if (!actual) return;
                                    if (actual.__kfPrintWrapped) return;
                                    var wrapper = function() {
                                        try {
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
                                        } catch (e) {}
                                        return actual.apply(this, arguments);
                                    };
                                    wrapper.__kfPrintWrapped = true;
                                    console[nombre] = wrapper;
                                })(metodos[k]);
                            }

                            if (!window.__kfPrintOverridden) {
                                window.__kfPrintOverridden = true;
                                window.print = function() {
                                    console.log('KF_PRINT_INTERCEPTED');
                                };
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

                            var obs = new MutationObserver(function() { intentarImprimir(); });
                            window.__kfPrintObserver = obs;
                            obs.observe(document.documentElement, { childList: true, subtree: true });

                            var hh = function() { setTimeout(intentarImprimir, 120); };
                            window.__kfPrintHashHandler = hh;
                            window.addEventListener('hashchange', hh);

                            setTimeout(intentarImprimir, 200);
                            console.log('KF_PRINT_DETECTOR_ACTIVO');
                        } catch (err) {
                            try { console.log('KF_PRINT_SCRIPT_ERROR:' + (err && err.message)); } catch (e) {}
                        }
                    })();
                    """;

            try {
                Map<String, Object> params = new LinkedHashMap<>();
                params.put("expression", script);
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
                wsAlive = false;
            }
        }

        @SuppressWarnings("unchecked")
        synchronized void imprimirTicket80mm() {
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
    // WsListener: uno por sesión, sabe a qué PrintSession pertenece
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
            System.out.println("🔴 Print WS cerrado [" + session.shortId() + "]: " + code);
            return null;
        }

        @Override
        public void onError(WebSocket w, Throwable error) {
            session.wsAlive = false;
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

        // Re-inyectar cuando la pestaña navega (SPA) o recarga
        if ("Runtime.executionContextCreated".equals(method)) {
            long now = System.currentTimeMillis();
            if (session.wsAlive && now - session.lastInject > 1500) {
                session.inyectarDetector();
                session.lastInject = now;
            }
            return;
        }

        if ("Runtime.consoleAPICalled".equals(method)) {
            Object p = parsed.get("params");
            if (p instanceof Map<?, ?> params) {
                Object args = params.get("args");
                if (args instanceof List<?> list) {
                    for (Object a : list) {
                        if (a instanceof Map<?, ?> m) {
                            Object v = m.get("value");
                            if (v instanceof String s && s.startsWith("KF_PRINT_")) {
                                System.out.println("🖨️ [" + session.shortId() + "] " + s);

                                if ("KF_PRINT_INTERCEPTED".equals(s)) {
                                    System.out.println("🚀 [" + session.shortId() + "] Imprimiendo por CDP...");
                                    final PrintSession ps = session;
                                    new Thread(ps::imprimirTicket80mm).start();
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}