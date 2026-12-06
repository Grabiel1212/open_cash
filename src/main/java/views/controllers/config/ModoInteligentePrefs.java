package views.controllers.config;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.prefs.Preferences;

public class ModoInteligentePrefs {

    private static final Preferences prefs = Preferences.userRoot().node("utilmarket/open_cash");

    private static final String KEY_MODO_INTELIGENTE = "modo_inteligente_activo";
    private static final String KEY_IMPRESION_INTELIGENTE = "impresion_inteligente_activo";
    private static final String KEY_MODULO_PAPEL_BOND = "moduloPapelBondActivo";

    private static final String KEY_FLOTANTE = "ventana_flotante_activa";
    private static final String KEY_FLOTANTE_ESQUINA = "ventana_flotante_esquina";
    private static final String KEY_MAIN_X = "main_window_x";
    private static final String KEY_MAIN_Y = "main_window_y";

    // =====================================================
    // LISTENERS (sincronización en tiempo real entre pantallas)
    // =====================================================
    private static final List<Runnable> listeners = new CopyOnWriteArrayList<>();

    public static void addListener(Runnable r) {
        if (r != null && !listeners.contains(r))
            listeners.add(r);
    }

    public static void removeListener(Runnable r) {
        listeners.remove(r);
    }

    private static void notificar() {
        for (Runnable r : listeners) {
            try {
                r.run();
            } catch (Exception e) {
                System.err.println("Listener de prefs falló: " + e.getMessage());
            }
        }
    }

    // =====================================================
    // MODOS
    // =====================================================
    public static boolean isModoInteligenteActivo() {
        return prefs.getBoolean(KEY_MODO_INTELIGENTE, false);
    }

    public static void setModoInteligenteActivo(boolean activo) {
        prefs.putBoolean(KEY_MODO_INTELIGENTE, activo);
        notificar();
    }

    public static boolean isImpresionInteligenteActiva() {
        return prefs.getBoolean(KEY_IMPRESION_INTELIGENTE, false);
    }

    public static void setImpresionInteligenteActiva(boolean activo) {
        prefs.putBoolean(KEY_IMPRESION_INTELIGENTE, activo);
        notificar();
    }

    // Papel Bond
    public static boolean isModuloPapelBondActivo() {
        return prefs.getBoolean(KEY_MODULO_PAPEL_BOND, false);
    }

    public static void setModuloPapelBondActivo(boolean v) {
        prefs.putBoolean(KEY_MODULO_PAPEL_BOND, v);
    }

    // Ventana flotante
    public static boolean isVentanaFlotanteActiva() {
        return prefs.getBoolean(KEY_FLOTANTE, false);
    }

    public static void setVentanaFlotanteActiva(boolean v) {
        prefs.putBoolean(KEY_FLOTANTE, v);
    }

    // "TL", "TR", "BL", "BR" (por defecto TR = arriba derecha)
    public static String getEsquinaFlotante() {
        return prefs.get(KEY_FLOTANTE_ESQUINA, "TR");
    }

    public static void setEsquinaFlotante(String esquina) {
        prefs.put(KEY_FLOTANTE_ESQUINA, esquina);
    }

    // Posición de la ventana principal
    public static void guardarPosicionMain(double x, double y) {
        prefs.putDouble(KEY_MAIN_X, x);
        prefs.putDouble(KEY_MAIN_Y, y);
    }

    public static double getMainX() {
        return prefs.getDouble(KEY_MAIN_X, Double.NaN);
    }

    public static double getMainY() {
        return prefs.getDouble(KEY_MAIN_Y, Double.NaN);
    }
}