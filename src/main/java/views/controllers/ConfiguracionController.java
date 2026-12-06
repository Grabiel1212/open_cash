package views.controllers;

import javafx.application.Platform;
import javafx.fxml.FXML;
import javafx.scene.control.Button;
import javafx.scene.control.ToggleButton;
import javafx.scene.image.ImageView;
import javafx.scene.layout.AnchorPane;
import javafx.scene.layout.HBox;
import javafx.stage.Stage;
import views.controllers.config.ModoInteligentePrefs;
import views.icons.Icons;

public class ConfiguracionController {

    @FXML
    private AnchorPane root;
    @FXML
    private HBox header;
    @FXML
    private Button btnCerrarX, btnCancelar, btnGuardar, btnVolver;

    @FXML
    private ToggleButton switchModoInteligente;
    @FXML
    private ToggleButton switchImpresionInteligente;
    @FXML
    private ToggleButton switchModuloPapelBond;
    @FXML
    private ToggleButton switchVentanaFlotante;

    @FXML
    private ImageView imgSettingHeader;
    @FXML
    private ImageView imgModoInteligente;
    @FXML
    private ImageView imgImpresionInteligente;
    @FXML
    private ImageView imgModuloPapelBond;
    @FXML
    private ImageView imgVentanaFlotante;

    private Stage stage;
    private double xOffset, yOffset;

    private Runnable onGuardado;
    private Runnable onCerrar;

    // Evita reaccionar a los cambios que hace el propio guardar()
    private boolean guardando = false;

    // Se registra solo mientras esta pantalla está visible
    private final Runnable syncListener = this::sincronizarDesdePrefs;

    public void setOnGuardado(Runnable r) {
        this.onGuardado = r;
    }

    public void setOnCerrar(Runnable r) {
        this.onCerrar = r;
    }

    @FXML
    public void initialize() {
        // Iconos
        Icons.setImageIcons(imgSettingHeader, "icons/", "engranaje.png", 20);
        Icons.setImageIcons(imgModoInteligente, "icons/", "chrome.png", 22);
        Icons.setImageIcons(imgImpresionInteligente, "icons/", "boleto.png", 22);
        Icons.setImageIcons(imgModuloPapelBond, "icons/", "boleto.png", 24);
        Icons.setImageIcons(imgVentanaFlotante, "icons/", "engranaje.png", 22);

        // Leer estado real desde prefs SIN exclusión mutua
        boolean modoActivo = ModoInteligentePrefs.isModoInteligenteActivo();
        boolean printActivo = ModoInteligentePrefs.isImpresionInteligenteActiva();
        boolean papelActivo = ModoInteligentePrefs.isModuloPapelBondActivo();
        boolean flotanteActivo = ModoInteligentePrefs.isVentanaFlotanteActiva();

        switchModoInteligente.setSelected(modoActivo);
        actualizarTexto(switchModoInteligente);

        switchImpresionInteligente.setSelected(printActivo);
        actualizarTexto(switchImpresionInteligente);

        switchModuloPapelBond.setSelected(papelActivo);
        actualizarTexto(switchModuloPapelBond);

        switchVentanaFlotante.setSelected(flotanteActivo);
        actualizarTexto(switchVentanaFlotante);

        // Sincronización en vivo: se activa al mostrarse y se quita al salir de
        // pantalla
        root.sceneProperty().addListener((obs, antes, ahora) -> {
            if (ahora != null) {
                ModoInteligentePrefs.addListener(syncListener);
            } else {
                ModoInteligentePrefs.removeListener(syncListener);
            }
        });
    }

    /** Refleja en tiempo real los cambios hechos desde el panel flotante. */
    private void sincronizarDesdePrefs() {
        if (guardando)
            return;
        Runnable accion = () -> {
            switchModoInteligente.setSelected(ModoInteligentePrefs.isModoInteligenteActivo());
            actualizarTexto(switchModoInteligente);

            switchImpresionInteligente.setSelected(ModoInteligentePrefs.isImpresionInteligenteActiva());
            actualizarTexto(switchImpresionInteligente);
        };
        if (Platform.isFxApplicationThread())
            accion.run();
        else
            Platform.runLater(accion);
    }

    public void setStage(Stage stage) {
        this.stage = stage;
    }

    public void setModoInteligenteActivo(boolean activo) {
        switchModoInteligente.setSelected(activo);
        actualizarTexto(switchModoInteligente);
    }

    public boolean isModoInteligenteActivo() {
        return switchModoInteligente.isSelected();
    }

    // =====================================================
    // TOGGLES — independientes entre sí
    // =====================================================
    @FXML
    private void toggleModoInteligente() {
        actualizarTexto(switchModoInteligente);
        System.out.println("🔧 [UI] Modo Inteligente → " + switchModoInteligente.isSelected());
    }

    @FXML
    private void toggleImpresionInteligente() {
        actualizarTexto(switchImpresionInteligente);
        System.out.println("🔧 [UI] Impresión Inteligente → " + switchImpresionInteligente.isSelected());
    }

    @FXML
    private void toggleModuloPapelBond() {
        actualizarTexto(switchModuloPapelBond);
        System.out.println("🔧 [UI] Módulo Papel Bond → " + switchModuloPapelBond.isSelected());
    }

    @FXML
    private void toggleVentanaFlotante() {
        actualizarTexto(switchVentanaFlotante);
        System.out.println("🔧 [UI] Ventana Flotante → " + switchVentanaFlotante.isSelected());
    }

    private void actualizarTexto(ToggleButton tb) {
        tb.setText(tb.isSelected() ? "ON" : "OFF");
    }

    // =====================================================
    // GUARDAR
    // =====================================================
    @FXML
    private void guardar() {

        boolean modo = switchModoInteligente.isSelected();
        boolean print = switchImpresionInteligente.isSelected();
        boolean papel = switchModuloPapelBond.isSelected();
        boolean flotante = switchVentanaFlotante.isSelected();

        // 1) Guardar preferencias (sin exclusión mutua)
        guardando = true;
        try {
            ModoInteligentePrefs.setModoInteligenteActivo(modo);
            ModoInteligentePrefs.setImpresionInteligenteActiva(print);
            ModoInteligentePrefs.setModuloPapelBondActivo(papel);
            ModoInteligentePrefs.setVentanaFlotanteActiva(flotante);
        } finally {
            guardando = false;
        }

        // 2) El túnel y los servicios los gestiona SOLO HomeController (onGuardado).

        System.out.println("Guardado:");
        System.out.println("Modo Inteligente = " + modo);
        System.out.println("Impresión Inteligente = " + print);
        System.out.println("Módulo Papel Bond = " + papel);
        System.out.println("Ventana Flotante = " + flotante);

        // 3) Callbacks
        if (onGuardado != null) {
            onGuardado.run();
        }

        if (stage != null) {
            stage.close();
        }
    }

    @FXML
    private void cerrar() {
        if (stage != null) {
            stage.close();
        } else if (onCerrar != null) {
            onCerrar.run();
        }
    }
}