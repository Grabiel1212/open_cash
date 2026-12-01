package services.navegador.apertura;

import java.util.ArrayList;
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

    /** Lecturas seguidas sin ver la pestaña antes de darla por cerrada. */
    private static final int  AUSENCIAS_PARA_CERRAR = 3;
    /** Una sesión que vive menos que esto cuenta como "muerte rápida" (sube el backoff). */
    private static final long VIDA_SANA_MS = 20_000;
    private static final long ESPERA_MIN_MS = 3_000;
    private static final long ESPERA_MAX_MS = 15_000;

    private final VentaListenerService ventaListener;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private Thread worker;

    private final Map<String, KeyFacilSession> sessions = new ConcurrentHashMap<>();
    private final Set<String> conectando = ConcurrentHashMap.newKeySet();
    private final Map<String, Long> ultimoIntento = new ConcurrentHashMap<>();
    private final Map<String, Integer> ausencias = new ConcurrentHashMap<>();
    private final Map<String, Integer> muertesRapidas = new ConcurrentHashMap<>();
    private final Map<String, Long> nacio = new ConcurrentHashMap<>();

    private volatile boolean avisoVacio = false;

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

    /** Apaga el monitor Y limpia las pestañas. Bloquea hasta terminar la limpieza. */
    public void stop() {
        boolean estabaCorriendo = running.compareAndSet(true, false);
        if (worker != null)
            worker.interrupt();
        cerrarTodasLasSesiones();
        limpiarEstado();
        if (estabaCorriendo)
            MensajeHelper.info("🛑 Monitor KeyFacil detenido");
    }

    private void limpiarEstado() {
        conectando.clear();
        ultimoIntento.clear();
        ausencias.clear();
        muertesRapidas.clear();
        nacio.clear();
    }

    private void cerrarTodasLasSesiones() {
        for (KeyFacilSession s : sessions.values()) {
            try {
                s.close();
            } catch (Exception ignored) {
            }
        }
        sessions.clear();
    }

    private long esperaPara(String id) {
        int m = muertesRapidas.getOrDefault(id, 0);
        long e = ESPERA_MIN_MS * (1L << Math.min(m, 3));
        return Math.min(ESPERA_MAX_MS, e);
    }

    private void buclePrincipal() {
        try {
            if (!TunnelConfig.disponible()) {
                MensajeHelper.error("El puente CDP no responde en " + TunnelConfig.CDP_BASE, null);
                running.set(false);
                return;
            }

            System.out.println("🟢 Conectado a cdp-tunnel → " + TunnelConfig.CDP_BASE + " (page-level)");

            // El monitor NUNCA muere por un error puntual: cada vuelta está protegida.
            while (running.get()) {
                try {
                    iterar();
                } catch (InterruptedException ie) {
                    break;
                } catch (Exception e) {
                    System.err.println("⚠️ Monitor KeyFacil (se reintenta): " + e.getMessage());
                }
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException ie) {
                    break;
                }
            }

        } catch (Exception e) {
            MensajeHelper.error("Error en monitor: " + e.getMessage(), e);
        } finally {
            running.set(false);
            cerrarTodasLasSesiones();
            limpiarEstado();
        }
    }

    private void iterar() throws Exception {
        List<Map<String, Object>> targets = TunnelConfig.obtenerTargets();
        if (targets == null)
            targets = new ArrayList<>();
        if (!running.get())
            return;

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

        // Limpiar sesiones: caídas, o de pestañas ausentes VARIAS lecturas seguidas
        long ahora = System.currentTimeMillis();
        Iterator<Map.Entry<String, KeyFacilSession>> it = sessions.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, KeyFacilSession> e = it.next();
            String key = e.getKey();
            KeyFacilSession s = e.getValue();

            boolean presente = idsActuales.contains(key);
            int aus = 0;
            if (presente)
                ausencias.remove(key);
            else
                aus = ausencias.merge(key, 1, Integer::sum);

            boolean ausenteDefinitivo = !presente && aus >= AUSENCIAS_PARA_CERRAR;
            if (ausenteDefinitivo || !s.isAlive()) {
                try { s.close(); } catch (Exception ignored) { }
                it.remove();

                Long n = nacio.remove(key);
                if (ausenteDefinitivo) {
                    muertesRapidas.remove(key);
                    ausencias.remove(key);
                } else if (n != null && ahora - n < VIDA_SANA_MS) {
                    muertesRapidas.merge(key, 1, Integer::sum);
                } else {
                    muertesRapidas.remove(key);
                }
                System.out.println("🔴 Sesión cerrada: " + key
                        + (ausenteDefinitivo ? " (pestaña ya no existe)" : " (sesión caída)"));
            }
        }

        ultimoIntento.keySet().removeIf(id -> !idsActuales.contains(id));
        ausencias.keySet().removeIf(id -> !sessions.containsKey(id));
        muertesRapidas.keySet().removeIf(id -> !idsActuales.contains(id) && !sessions.containsKey(id));

        // Crear sesión para pestañas nuevas o recuperar caídas
        for (Map<String, Object> t : targets) {
            if (!running.get())
                break;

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

            long now = System.currentTimeMillis();
            Long lastTry = ultimoIntento.get(id);
            if (lastTry != null && now - lastTry < esperaPara(id)) continue;
            ultimoIntento.put(id, now);

            conectando.add(id);
            final String fws  = wsObj.toString();
            final String furl = urlObj.toString();

            Thread connector = new Thread(() -> {
                KeyFacilSession session = null;
                try {
                    String wsActual = fws;
                    try {
                        List<Map<String, Object>> fresh = TunnelConfig.obtenerTargets();
                        if (fresh != null) {
                            for (Map<String, Object> ft : fresh) {
                                if (id.equals(String.valueOf(ft.get("id")))) {
                                    Object nw = ft.get("webSocketDebuggerUrl");
                                    if (nw != null) wsActual = nw.toString();
                                    break;
                                }
                            }
                        }
                    } catch (Exception ignored) { }

                    if (!running.get())
                        return;

                    session = new KeyFacilSession(id, wsActual, ventaListener);

                    if (!running.get()) {
                        session.close();
                        return;
                    }

                    sessions.put(id, session);

                    if (!running.get()) {
                        sessions.remove(id);
                        session.close();
                        return;
                    }

                    try {
                        session.start();
                    } catch (Exception se) {
                        sessions.remove(id);
                        try { session.close(); } catch (Exception ignored) { }
                        throw se;
                    }

                    if (!running.get()) {
                        sessions.remove(id);
                        session.close();
                        return;
                    }
                    nacio.put(id, System.currentTimeMillis());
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
    }

    public void abrirNavegadorKeyFacil() {
        MensajeHelper.info(
                "Abre esta URL en tu Chrome:\n" +
                        TunnelConfig.URL_NUEVA_VENTA + "\n\n" +
                        "El monitor se enganchará automáticamente.\n\n" +
                        "⚠️ IMPORTANTE: Si sale el aviso 'CDP Bridge comenzó a depurar', por favor IGNÓRALO o dale ACEPTAR. Si le das a 'Cancelar', deberás recargar la página.");
    }
}