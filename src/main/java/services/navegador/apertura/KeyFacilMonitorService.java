package services.navegador.apertura;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import com.google.gson.Gson;

import helpers.MensajeHelper;
import services.tunnel.TunnelConfig;

public class KeyFacilMonitorService {

    static final Gson GSON = TunnelConfig.GSON;
    private static final long APP_START_TIME = System.currentTimeMillis();

    static long appStartTime() {
        return APP_START_TIME;
    }

    private final VentaListenerService ventaListener;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private Thread worker;

    private final Map<String, KeyFacilSession> sessions = new ConcurrentHashMap<>();
    private final Set<String> conectando = ConcurrentHashMap.newKeySet();
    
    // 🔧 FIX: Tiempo de espera para no saturar Chrome si el usuario rechaza la conexión
    private final Map<String, Long> ultimoIntento = new ConcurrentHashMap<>();

    public KeyFacilMonitorService(VentaListenerService ventaListener) {
        this.ventaListener = ventaListener;
    }

    public boolean isRunning() {
        return running.get();
    }

    public void start() {
        if (!running.compareAndSet(false, true))
            return;
        worker = new Thread(this::buclePrincipal, "KeyFacilMonitor");
        worker.setDaemon(true);
        worker.start();
        MensajeHelper.info("🟢 Monitor KeyFacil iniciado (page-level, puerto " + TunnelConfig.CDP_PROXY_PORT + ")");
    }

    public void stop() {
        if (!running.compareAndSet(true, false))
            return;
        if (worker != null)
            worker.interrupt();
        for (KeyFacilSession s : sessions.values())
            s.close();
        sessions.clear();
        conectando.clear();
        ultimoIntento.clear();
        MensajeHelper.info("🛑 Monitor KeyFacil detenido");
    }

    private void buclePrincipal() {
        try {
            if (!TunnelConfig.disponible()) {
                MensajeHelper.error("El puente CDP no responde en " + TunnelConfig.CDP_BASE, null);
                running.set(false);
                return;
            }

            System.out.println("🟢 Conectado a cdp-tunnel → " + TunnelConfig.CDP_BASE + " (page-level)");

            boolean avisoVacio = false;

            while (running.get()) {
                List<Map<String, Object>> targets = TunnelConfig.obtenerTargets();

                if (targets.isEmpty()) {
                    if (!avisoVacio) {
                        MensajeHelper.advertencia(
                                "El túnel responde pero no hay pestañas de KeyFacil.\n" +
                                        "Abre " + TunnelConfig.URL_NUEVA_VENTA + " en Chrome.");
                        avisoVacio = true;
                    }
                } else {
                    avisoVacio = false;
                }

                Set<String> idsActuales = new HashSet<>();
                for (Map<String, Object> t : targets) {
                    Object id = t.get("id");
                    if (id != null)
                        idsActuales.add(id.toString());
                }

                // Limpiar sesiones muertas
                Iterator<Map.Entry<String, KeyFacilSession>> it = sessions.entrySet().iterator();
                while (it.hasNext()) {
                    Map.Entry<String, KeyFacilSession> e = it.next();
                    if (!idsActuales.contains(e.getKey()) || !e.getValue().isAlive()) {
                        try { e.getValue().close(); } catch (Exception ignored) { }
                        it.remove();
                        System.out.println("🔴 Sesión cerrada: " + e.getKey());
                    }
                }

                // Limpiar mapa de intentos de pestañas que ya se cerraron
                ultimoIntento.keySet().removeIf(id -> !idsActuales.contains(id));

                // Crear sesión para pestañas nuevas o recuperar caídas
                for (Map<String, Object> t : targets) {
                    Object type = t.get("type");
                    Object urlObj = t.get("url");
                    Object idObj = t.get("id");
                    Object wsObj = t.get("webSocketDebuggerUrl");

                    if (type == null || urlObj == null || idObj == null)
                        continue;
                    if (!"page".equals(type.toString()))
                        continue;
                    if (!urlObj.toString().contains(TunnelConfig.KEYFACIL_HOST))
                        continue;

                    final String id = idObj.toString();

                    // 🔧 FIX: Si Chrome cerró la depuración, el wsObj será null.
                    // Avisamos en consola y esperamos a que el usuario recargue la página.
                    if (wsObj == null) {
                        Long last = ultimoIntento.get(id);
                        long now = System.currentTimeMillis();
                        if (last == null || now - last > 15000) {
                            System.out.println("⚠️ La pestaña " + id.substring(0, 8) + " no tiene WebSocket. Recarga la página de KeyFacil.");
                            ultimoIntento.put(id, now);
                        }
                        continue;
                    }

                    if (sessions.containsKey(id)) continue;
                    if (conectando.contains(id))  continue; 

                    // 🔧 FIX: Backoff de 5 segundos si falló el intento anterior
                    long now = System.currentTimeMillis();
                    Long lastTry = ultimoIntento.get(id);
                    if (lastTry != null && now - lastTry < 5000) continue; 
                    ultimoIntento.put(id, now);

                    conectando.add(id);
                    final String fws  = wsObj.toString();
                    final String furl = urlObj.toString();

                    Thread connector = new Thread(() -> {
                        try {
                            String wsActual = fws;
                            try {
                                List<Map<String, Object>> fresh = TunnelConfig.obtenerTargets();
                                for (Map<String, Object> ft : fresh) {
                                    if (id.equals(String.valueOf(ft.get("id")))) {
                                        Object nw = ft.get("webSocketDebuggerUrl");
                                        if (nw != null) wsActual = nw.toString();
                                        break;
                                    }
                                }
                            } catch (Exception ignored) { }

                            KeyFacilSession session = new KeyFacilSession(id, wsActual, ventaListener);
                            sessions.put(id, session);
                            try {
                                session.start();
                            } catch (Exception se) {
                                sessions.remove(id);
                                try { session.close(); } catch (Exception ignored) { }
                                throw se;
                            }
                            System.out.println("🆕 Sesión creada: " + id.substring(0, 8) + " → " + furl);
                        } catch (Exception ex) {
                            System.err.println("❌ No se pudo crear sesión " + id.substring(0, 8) + ": " + ex.getMessage());
                        } finally {
                            conectando.remove(id);
                        }
                    }, "Conn-" + id.substring(0, 8));
                    connector.setDaemon(true);
                    connector.start();
                }

                Thread.sleep(1000);
            }

        } catch (InterruptedException ie) {
            // cierre limpio
        } catch (Exception e) {
            MensajeHelper.error("Error en monitor: " + e.getMessage(), e);
        } finally {
            running.set(false);
            for (KeyFacilSession s : sessions.values())
                s.close();
            sessions.clear();
            conectando.clear();
            ultimoIntento.clear();
        }
    }

    public void abrirNavegadorKeyFacil() {
        MensajeHelper.info(
                "Abre esta URL en tu Chrome:\n" +
                        TunnelConfig.URL_NUEVA_VENTA + "\n\n" +
                        "El monitor se enganchará automáticamente.\n\n" +
                        "⚠️ IMPORTANTE: Si sale el aviso 'CDP Bridge comenzó a depurar', por favor IGNÓRALO o dale ACEPTAR. Si le das a 'Cancelar', deberás recargar la página.");
    }
}