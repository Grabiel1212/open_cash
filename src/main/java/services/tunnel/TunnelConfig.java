
package services.tunnel;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

public final class TunnelConfig {

    // Puerto predeterminado.
    public static volatile int CDP_PROXY_PORT = 9220;

    // Se actualizan automáticamente al detectar otro puerto.
    public static volatile String CDP_BASE = base(9220);

    public static final String KEYFACIL_HOST =
            "keyfacil-erp.vitekey.com";

    public static final String URL_NUEVA_VENTA =
            "https://" + KEYFACIL_HOST + "/#/ventas/nuevo";

    private static final int PUERTO_INICIAL = 9220;
    private static final int PUERTO_FINAL = 9240;

    private static final int[] PUERTOS_PRIORITARIOS = {
        9220, 9221, 9222, 9223, 9224, 9225
    };

    public static final HttpClient HTTP = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(2))
            .build();

    public static final Gson GSON = new GsonBuilder().create();

    private TunnelConfig() {
    }

    private static String base(int puerto) {
        return "http://127.0.0.1:" + puerto;
    }

    // =====================================================
    // DETECCION AUTOMATICA DE PUERTO
    // =====================================================

    public static synchronized int detectarPuerto() {

        // 1. Primero comprobar el puerto actualmente seleccionado.
        if (esPuertoCDPValido(CDP_PROXY_PORT)) {
            return CDP_PROXY_PORT;
        }

        // 2. Buscar primero los puertos prioritarios.
        for (int puerto : PUERTOS_PRIORITARIOS) {
            if (esPuertoCDPValido(puerto)) {
                actualizarPuerto(puerto);
                return puerto;
            }
        }

        // 3. Buscar otros puertos dentro del rango.
        for (int puerto = PUERTO_INICIAL;
                puerto <= PUERTO_FINAL;
                puerto++) {

            if (esPuertoCDPValido(puerto)) {
                actualizarPuerto(puerto);
                return puerto;
            }
        }

        System.err.println(
                "[CDP] No se encontró ningún servidor CDP activo.");

        return -1;
    }

    private static void actualizarPuerto(int puerto) {

        if (CDP_PROXY_PORT != puerto) {

            System.out.println(
                    "[CDP] Puerto cambiado: "
                    + CDP_PROXY_PORT + " -> " + puerto);
        }

        CDP_PROXY_PORT = puerto;
        CDP_BASE = base(puerto);
    }

    public static int obtenerPuertoActivo() {
        return detectarPuerto();
    }

    public static String obtenerBaseActiva() {

        int puerto = detectarPuerto();

        if (puerto < 0) {
            return null;
        }

        return base(puerto);
    }

    // =====================================================
    // VALIDACION REAL DEL SERVIDOR CDP
    // =====================================================

    @SuppressWarnings("unchecked")
    private static boolean esPuertoCDPValido(int puerto) {

        try {

            String url = base(puerto) + "/json/version";

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(2))
                    .GET()
                    .build();

            HttpResponse<String> response = HTTP.send(
                    request,
                    HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() != 200) {
                return false;
            }

            Map<String, Object> info =
                    GSON.fromJson(response.body(), Map.class);

            if (info == null) {
                return false;
            }

            Object ws = info.get("webSocketDebuggerUrl");

            // Debe ser una respuesta real de Chrome DevTools.
            if (ws == null) {
                return false;
            }

            String wsUrl = ws.toString();

            return wsUrl.startsWith("ws://")
                    || wsUrl.startsWith("wss://");

        } catch (Exception e) {
            return false;
        }
    }

    // =====================================================
    // DISPONIBILIDAD
    // =====================================================

    public static boolean disponible() {
        return detectarPuerto() > 0;
    }

    // =====================================================
    // PETICIONES HTTP CDP
    // =====================================================

    private static HttpResponse<String> get(String path)
            throws Exception {

        int puerto = detectarPuerto();

        if (puerto < 0) {
            throw new IllegalStateException(
                    "No hay ningún servidor CDP disponible.");
        }

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(base(puerto) + path))
                .timeout(Duration.ofSeconds(3))
                .GET()
                .build();

        return HTTP.send(
                request,
                HttpResponse.BodyHandlers.ofString());
    }

    // =====================================================
    // TARGETS
    // =====================================================

    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> obtenerTargets() {

        String[] rutas = {
            "/json/list",
            "/json"
        };

        for (String ruta : rutas) {

            try {

                HttpResponse<String> response = get(ruta);

                if (response.statusCode() != 200) {
                    continue;
                }

                List<Map<String, Object>> targets =
                        GSON.fromJson(response.body(), List.class);

                if (targets != null) {
                    return targets;
                }

            } catch (Exception ignored) {
            }
        }

        return Collections.emptyList();
    }

    // =====================================================
    // PESTAÑAS KEYFACIL
    // =====================================================

    public static List<Map<String, Object>> pestanasKeyFacil() {

        List<Map<String, Object>> resultado = new ArrayList<>();

        for (Map<String, Object> target : obtenerTargets()) {

            Object type = target.get("type");
            Object url = target.get("url");
            Object id = target.get("id");
            Object ws = target.get("webSocketDebuggerUrl");

            if (type == null || url == null
                    || id == null || ws == null) {
                continue;
            }

            if (!"page".equals(type.toString())) {
                continue;
            }

            if (!url.toString().contains(KEYFACIL_HOST)) {
                continue;
            }

            resultado.add(target);
        }

        return resultado;
    }

    // =====================================================
    // BUSCAR WEBSOCKET DE PESTAÑA
    // =====================================================

    public static String buscarWsUrlDePestana(String tabId) {

        if (tabId == null) {
            return null;
        }

        for (Map<String, Object> target : obtenerTargets()) {

            Object id = target.get("id");

            if (id == null || !tabId.equals(id.toString())) {
                continue;
            }

            Object ws = target.get("webSocketDebuggerUrl");

            return ws != null ? ws.toString() : null;
        }

        return null;
    }

    // =====================================================
    // WEBSOCKET DEL NAVEGADOR
    // =====================================================

    @SuppressWarnings("unchecked")
    public static String obtenerBrowserWsUrl() throws Exception {

        HttpResponse<String> response = get("/json/version");

        if (response.statusCode() != 200) {
            throw new IllegalStateException(
                    "Respuesta CDP inválida: " + response.statusCode());
        }

        Map<String, Object> info =
                GSON.fromJson(response.body(), Map.class);

        if (info == null) {
            throw new IllegalStateException(
                    "No se pudo interpretar la respuesta CDP.");
        }

        Object ws = info.get("webSocketDebuggerUrl");

        if (ws == null) {
            throw new IllegalStateException(
                    "Túnel sin WebSocket del navegador.");
        }

        return ws.toString();
    }
}
