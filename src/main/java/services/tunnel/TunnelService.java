
package services.tunnel;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

public final class TunnelService {

    private static volatile Process proceso;
    private static volatile Thread hiloSalida;

    private static volatile boolean iniciadoDesdeJava = false;

    private static final Object LOCK = new Object();

    private static final int TIEMPO_ESPERA_SEGUNDOS = 20;

    private TunnelService() {
    }

    // =====================================================
    // INICIAR TUNNEL
    // =====================================================

    public static void iniciar() {

        synchronized (LOCK) {

            // 1. Buscar primero un túnel que ya esté funcionando.
            int puerto = TunnelConfig.detectarPuerto();

            if (puerto > 0) {

                System.out.println(
                        "[CDP] Túnel existente detectado en puerto "
                        + puerto);

                return;
            }

            // 2. Evitar iniciar varias instancias desde Java.
            if (proceso != null && proceso.isAlive()) {

                System.out.println(
                        "[CDP] El proceso de inicio ya está ejecutándose.");

                return;
            }

            try {

                System.out.println(
                        "[CDP] No hay túnel activo. Iniciando servicio...");

                ProcessBuilder builder = new ProcessBuilder(
                        "cmd.exe",
                        "/c",
                        "cdp-tunnel start --auto-restart");

                builder.redirectErrorStream(true);

                proceso = builder.start();

                iniciadoDesdeJava = true;

                iniciarCapturaSalida(proceso);

            } catch (Exception e) {

                proceso = null;

                iniciadoDesdeJava = false;

                System.err.println(
                        "[CDP] Error iniciando túnel: "
                        + e.getMessage());

                return;
            }
        }

        // 3. Esperar a que el servidor responda.
        esperarDisponibilidad();
    }

    // =====================================================
    // CAPTURAR SALIDA DEL PROCESO
    // =====================================================

    private static void iniciarCapturaSalida(Process actual) {

        hiloSalida = new Thread(() -> {

            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(
                            actual.getInputStream(),
                            StandardCharsets.UTF_8))) {

                String linea;

                while ((linea = reader.readLine()) != null) {

                    System.out.println("[CDP TUNNEL] " + linea);
                }

            } catch (Exception e) {

                if (actual.isAlive()) {
                    System.err.println(
                            "[CDP] Error leyendo salida: "
                            + e.getMessage());
                }
            }

        }, "cdp-tunnel-output");

        hiloSalida.setDaemon(true);
        hiloSalida.start();
    }

    // =====================================================
    // ESPERAR DISPONIBILIDAD
    // =====================================================

    private static boolean esperarDisponibilidad() {

        System.out.println("[CDP] Esperando conexión...");

        long limite = System.currentTimeMillis()
                + TimeUnit.SECONDS.toMillis(
                        TIEMPO_ESPERA_SEGUNDOS);

        while (System.currentTimeMillis() < limite) {

            int puerto = TunnelConfig.detectarPuerto();

            if (puerto > 0) {

                System.out.println(
                        "[CDP] Conexión establecida correctamente.");

                System.out.println(
                        "[CDP] Puerto detectado: " + puerto);

                System.out.println(
                        "[CDP] Dirección: "
                        + TunnelConfig.CDP_BASE);

                return true;
            }

            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }

        System.err.println(
                "[CDP] No se encontró un servidor CDP después de "
                + TIEMPO_ESPERA_SEGUNDOS + " segundos.");

        return false;
    }

    // =====================================================
    // DETENER TUNNEL
    // =====================================================

    public static void detener() {

        synchronized (LOCK) {

            System.out.println("[CDP] Solicitando detención...");

            // Solo detener el proceso lanzador propiedad de esta clase.
            // Nunca matar todos los procesos Node.js del sistema.

            if (proceso != null && proceso.isAlive()
                    && iniciadoDesdeJava) {

                proceso.destroy();

                try {

                    if (!proceso.waitFor(3, TimeUnit.SECONDS)) {
                        proceso.destroyForcibly();
                    }

                } catch (InterruptedException e) {

                    Thread.currentThread().interrupt();
                }
            }

            proceso = null;
            iniciadoDesdeJava = false;

            if (hiloSalida != null) {
                hiloSalida.interrupt();
                hiloSalida = null;
            }

            System.out.println(
                    "[CDP] Proceso lanzador de Java detenido.");

            System.out.println(
                    "[CDP] Los servidores externos no fueron modificados.");
        }
    }

    // =====================================================
    // ESTADO REAL DEL TUNNEL
    // =====================================================

    public static boolean estaActivo() {

        return TunnelConfig.disponible();
    }

    // =====================================================
    // PUERTO ACTUAL
    // =====================================================

    public static int obtenerPuerto() {

        return TunnelConfig.obtenerPuertoActivo();
    }

    // =====================================================
    // DIAGNOSTICO
    // =====================================================

    public static void diagnostico() {

        int puerto = TunnelConfig.detectarPuerto();

        System.out.println("================================");
        System.out.println("       CDP TUNNEL STATUS");
        System.out.println("================================");

        System.out.println(
                "Estado: " + (puerto > 0 ? "ACTIVO" : "INACTIVO"));

        System.out.println(
                "Puerto: " + (puerto > 0 ? puerto : "NO DETECTADO"));

        System.out.println(
                "Dirección: "
                + (puerto > 0
                        ? TunnelConfig.CDP_BASE
                        : "NO DISPONIBLE"));

        System.out.println(
                "Proceso Java: "
                + (proceso != null && proceso.isAlive()
                        ? "ACTIVO"
                        : "NO ADMINISTRADO"));

        System.out.println("================================");
    }
}
