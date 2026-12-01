package services.navegador.apertura;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

import helpers.MensajeHelper;

/**
 * Servicio que recibe un resumen de venta YA PROCESADO por el navegador.
 *
 * Reglas:
 * - Abre caja si la venta tiene AL MENOS UN pago en EFECTIVO.
 * - Si la venta es solo CULQUI / YAPE / PLIN / OPENPAY → NO abre.
 * - Cada venta se procesa UNA sola vez (dedup por claveUnica).
 * - Las claves FB: solo cuentan como duplicado durante FB_TTL_MS.
 *
 * v5: la apertura de caja ya NO usa un único hilo. Si una apertura se cuelga
 * (impresora/driver ocupado), las siguientes ventas siguen abriendo la caja:
 * se serializan con un lock con timeout y, pasado el timeout, se abre igualmente.
 */
public class VentaListenerService {

    private static final int MAX_HISTORIAL = 500;

    /** Ventana en la que una clave fallback repetida se considera la MISMA venta. */
    private static final long FB_TTL_MS = 6_000;

    /** Espera máxima por el turno de apertura antes de abrir igualmente. */
    private static final long CAJA_LOCK_MS = 4_000;

    private static final ExecutorService CAJA_EXECUTOR = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "AbrirCaja");
        t.setDaemon(true);
        return t;
    });

    private final ReentrantLock cajaLock = new ReentrantLock();

    private final Runnable abrirCajaCallback;
    private final AtomicInteger contadorVentas = new AtomicInteger(0);

    /** clave → momento en que se procesó. */
    private final Map<String, Long> ventasProcesadas = Collections.synchronizedMap(
            new LinkedHashMap<String, Long>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) {
                    return size() > MAX_HISTORIAL;
                }
            });

    private final Object lock = new Object();

    public VentaListenerService(Runnable abrirCajaCallback) {
        this.abrirCajaCallback = abrirCajaCallback;
    }

    /**
     * @return true si se abrió la caja (había al menos un pago efectivo).
     */
    public boolean procesarVenta(Map<?, ?> resumen) {

        if (resumen == null || resumen.isEmpty())
            return false;

        String clave = extraerClaveUnica(resumen);
        if (clave == null) {
            MensajeHelper.advertencia("Resumen sin claveUnica. Claves: " + resumen.keySet());
            return false;
        }

        synchronized (lock) {
            long ahora = System.currentTimeMillis();
            Long previa = ventasProcesadas.get(clave);
            if (previa != null) {
                boolean esFallback = clave.startsWith("FB:");
                boolean sigueSiendoLaMisma = !esFallback || (ahora - previa) < FB_TTL_MS;
                if (sigueSiendoLaMisma) {
                    System.out.println("⏭️ Venta descartada por dedup: " + clave);
                    return false;
                }
                System.out.println("🔁 Clave fallback repetida hace " + ((ahora - previa) / 1000)
                        + " s → se trata como venta NUEVA: " + clave);
            }
            ventasProcesadas.put(clave, ahora);
        }

        int numero = contadorVentas.incrementAndGet();

        String serie = str(resumen.get("serie"));
        String idNumero = str(resumen.get("numero"));
        String total = str(resumen.get("total"));
        String cliente = str(resumen.get("cliente"));
        String responsable = str(resumen.get("responsable"));
        String pago = str(resumen.get("pago"));
        boolean esEfectivo = toBool(resumen.get("esEfectivo"));

        imprimirBloque(numero, clave, serie, idNumero, total,
                cliente, responsable, pago, esEfectivo, resumen);

        if (esEfectivo) {
            dispararAperturaCaja(numero, clave);
            return true;
        } else {
            MensajeHelper.info("Venta #" + numero + " (" + pago
                    + ") → NO contiene efectivo. No se abre caja.");
            return false;
        }
    }

    public void reset() {
        synchronized (lock) {
            ventasProcesadas.clear();
            contadorVentas.set(0);
        }
    }

    // =====================================================
    // CLAVE ÚNICA
    // =====================================================
    private String extraerClaveUnica(Map<?, ?> r) {

        Object clave = r.get("claveUnica");
        if (clave != null && !clave.toString().isBlank()
                && !"null".equals(clave.toString())) {
            return clave.toString();
        }

        Object uuid = r.get("uuid");
        if (uuid != null && !uuid.toString().isBlank()
                && !"null".equals(uuid.toString())) {
            return "UUID:" + uuid;
        }

        Object id = r.get("id");
        if (id != null && !"null".equals(id.toString())) {
            return "ID:" + id;
        }

        return null;
    }

    // =====================================================
    // IMPRIMIR BLOQUE
    // =====================================================
    private void imprimirBloque(int numero, String clave,
            String serie, String idNumero,
            String total, String cliente,
            String responsable, String pago,
            boolean esEfectivo,
            Map<?, ?> resumen) {

        System.out.println();
        System.out.println("╔═══════════════════════════════════════════════════════════╗");
        System.out.printf("║  VENTA #%03d PROCESADA%n", numero);
        System.out.println("╠═══════════════════════════════════════════════════════════╣");
        System.out.printf("║  Comprobante : %s-%s%n", serie, idNumero);
        System.out.printf("║  Cliente     : %s%n", recortar(cliente, 40));
        System.out.printf("║  Total       : S/ %s%n", total);
        System.out.printf("║  Pago        : %s%n", recortar(pago, 40));

        Object detalleObj = resumen.get("detallePagos");
        if (detalleObj instanceof List<?> lista && !lista.isEmpty()) {
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < lista.size(); i++) {
                if (i > 0)
                    sb.append(", ");
                sb.append(lista.get(i));
            }
            sb.append("]");
            System.out.printf("║  Detalle     : %s%n", recortar(sb.toString(), 40));
        }

        Object montosObj = resumen.get("montosPago");
        if (montosObj instanceof List<?> montos && !montos.isEmpty()) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < montos.size(); i++) {
                if (i > 0)
                    sb.append(" + ");
                sb.append("S/ ").append(montos.get(i));
            }
            System.out.printf("║  Montos      : %s%n", recortar(sb.toString(), 40));
        }

        System.out.printf("║  Responsable : %s%n", recortar(responsable, 40));
        System.out.printf("║  ¿Efectivo?  : %s%n",
                esEfectivo ? "SÍ ✅  → ABRIR CAJA" : "NO ❌  → NO abrir");
        System.out.printf("║  Clave única : %s%n", recortar(clave, 40));
        System.out.println("╚═══════════════════════════════════════════════════════════╝");
        System.out.flush();
    }

    // =====================================================
    // ABRIR CAJA (nunca bloquea a las demás ventas)
    // =====================================================
    private void dispararAperturaCaja(int numero, String clave) {
        System.out.println("💵 Venta #" + numero + " EFECTIVO → abriendo caja [" + clave + "]");

        if (abrirCajaCallback == null) {
            System.out.println("⚠️ abrirCajaCallback es null. No se puede abrir caja.");
            return;
        }

        CAJA_EXECUTOR.submit(() -> {
            boolean tengoLock = false;
            try {
                tengoLock = cajaLock.tryLock(CAJA_LOCK_MS, TimeUnit.MILLISECONDS);
                if (!tengoLock)
                    System.out.println("⚠️ Caja ocupada >" + (CAJA_LOCK_MS / 1000)
                            + " s (venta #" + numero + ") → se abre igualmente");
                abrirCajaCallback.run();
                System.out.println("✅ Caja abierta correctamente (venta #" + numero + ")");
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            } catch (Throwable e) {
                System.err.println("❌ Error abriendo caja venta #" + numero + ": " + e.getMessage());
                e.printStackTrace();
            } finally {
                if (tengoLock)
                    cajaLock.unlock();
            }
        });
    }

    // =====================================================
    // HELPERS
    // =====================================================
    private String str(Object o) {
        return o == null ? "?" : o.toString();
    }

    private boolean toBool(Object o) {
        if (o == null)
            return false;
        if (o instanceof Boolean b)
            return b;
        return Boolean.parseBoolean(o.toString());
    }

    private String recortar(String s, int max) {
        if (s == null)
            return "";
        return s.length() > max ? s.substring(0, max - 1) + "…" : s;
    }
}