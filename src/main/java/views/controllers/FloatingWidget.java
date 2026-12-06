package views.controllers;

import javafx.animation.AnimationTimer;
import javafx.animation.PauseTransition;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.geometry.Rectangle2D;
import javafx.scene.CacheHint;
import javafx.scene.Cursor;
import javafx.scene.Scene;
import javafx.scene.control.Label;
import javafx.scene.control.ToggleButton;
import javafx.scene.effect.DropShadow;
import javafx.scene.image.ImageView;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import javafx.scene.paint.Color;
import javafx.stage.Screen;
import javafx.stage.Stage;
import javafx.stage.StageStyle;
import javafx.util.Duration;
import views.controllers.config.ModoInteligentePrefs;
import views.icons.Icons;

public class FloatingWidget {

    private enum Esquina {
        TL, TR, BL, BR
    }

    private static final double BTN = 52, PANEL_W = 272, PANEL_H = 150;
    private static final double GAP = 8, PAD = 10, MARGIN = 14;
    private static final double UMBRAL_ARRASTRE = 4;

    // Qué tan rápido la ventana alcanza su objetivo (mayor = más pegado al cursor)
    private static final double RATE_ARRASTRE = 30;
    private static final double RATE_SNAP = 18;

    private final Runnable onCambio;

    private Stage stage, owner;
    private HBox root;
    private StackPane bubble;
    private VBox panel;
    private ToggleButton tgModo, tgPrint;

    private Esquina esquina;
    private Esquina destinoSnap;
    private Screen pantalla = Screen.getPrimary();
    private boolean expandido, fijado, arrastrando, animando;

    // Estado del arrastre
    private double pressX, pressY;      // mouse al presionar (pantalla)
    private double bubbleX0, bubbleY0;  // botón al presionar (pantalla)
    private double origenX, origenY;    // stage al iniciar el arrastre
    private double objX, objY;          // posición objetivo de la ventana

    private final PauseTransition cierre = new PauseTransition(Duration.millis(500));

    /**
     * Motor de movimiento: una sola actualización de la ventana por frame, con
     * suavizado exponencial. Sirve tanto para seguir al cursor como para
     * deslizarse a la esquina.
     */
    private final AnimationTimer motor = new AnimationTimer() {
        private long ultimo = 0;

        @Override
        public void start() {
            ultimo = 0;
            super.start();
        }

        @Override
        public void handle(long now) {
            if (ultimo == 0) {
                ultimo = now;
                return;
            }
            double dt = Math.min((now - ultimo) / 1e9, 0.05);
            ultimo = now;

            double rate = animando ? RATE_SNAP : RATE_ARRASTRE;
            double a = 1 - Math.exp(-rate * dt);

            double x = stage.getX(), y = stage.getY();
            double nx = x + (objX - x) * a;
            double ny = y + (objY - y) * a;

            boolean llego = Math.abs(objX - nx) < 0.4 && Math.abs(objY - ny) < 0.4;
            if (llego) {
                nx = objX;
                ny = objY;
            }
            stage.setX(nx);
            stage.setY(ny);

            if (animando && llego) {
                stop();
                terminarSnap();
            }
        }
    };

    public FloatingWidget(Runnable onCambio) {
        this.onCambio = onCambio;
        try {
            esquina = Esquina.valueOf(ModoInteligentePrefs.getEsquinaFlotante());
        } catch (Exception e) {
            esquina = Esquina.TR;
        }
        construir();
    }

    // ---------------------------------------------------
    private void construir() {
        // Owner invisible: evita que aparezca otro icono en la barra de tareas
        owner = new Stage(StageStyle.UTILITY);
        owner.setOpacity(0);
        owner.setWidth(1);
        owner.setHeight(1);
        owner.setX(-10000);
        owner.setY(-10000);
        owner.show();

        // Botón circular (en caché: la sombra no se recalcula al mover la ventana)
        ImageView icon = new ImageView();
        Icons.setImageIcons(icon, "icons/", "engranaje.png", 24);
        bubble = new StackPane(icon);
        bubble.setPrefSize(BTN, BTN);
        bubble.setMinSize(BTN, BTN);
        bubble.setMaxSize(BTN, BTN);
        bubble.setCursor(Cursor.HAND);
        bubble.setStyle("-fx-background-color: #2563eb; -fx-background-radius: 26;");
        bubble.setEffect(new DropShadow(10, Color.rgb(0, 0, 0, 0.35)));
        bubble.setCache(true);
        bubble.setCacheHint(CacheHint.SPEED);

        // Panel
        Label titulo = new Label("ACCESO RÁPIDO");
        titulo.setStyle("-fx-font-size: 11px; -fx-font-weight: 800; -fx-text-fill: #64748b;");

        tgModo = new ToggleButton();
        tgPrint = new ToggleButton();
        refrescar();

        tgModo.setOnAction(e -> {
            ModoInteligentePrefs.setModoInteligenteActivo(tgModo.isSelected());
            estiloSwitch(tgModo);
            onCambio.run();
        });
        tgPrint.setOnAction(e -> {
            ModoInteligentePrefs.setImpresionInteligenteActiva(tgPrint.isSelected());
            estiloSwitch(tgPrint);
            onCambio.run();
        });

        panel = new VBox(10, titulo,
                fila("Modo Inteligente", tgModo),
                fila("Impresión Inteligente", tgPrint));
        panel.setPadding(new Insets(14));
        panel.setPrefSize(PANEL_W, PANEL_H);
        panel.setMinSize(PANEL_W, PANEL_H);
        panel.setMaxSize(PANEL_W, PANEL_H);
        panel.setStyle("-fx-background-color: white; -fx-background-radius: 14;");
        panel.setEffect(new DropShadow(12, Color.rgb(0, 0, 0, 0.25)));

        root = new HBox(GAP);
        root.setPadding(new Insets(PAD));
        root.setStyle("-fx-background-color: transparent;");

        Scene scene = new Scene(root);
        scene.setFill(Color.TRANSPARENT);

        stage = new Stage();
        stage.initOwner(owner);
        stage.initStyle(StageStyle.TRANSPARENT);
        stage.setAlwaysOnTop(true);
        stage.setScene(scene);

        // Clic afuera (la ventana pierde el foco) → cerrar el panel aunque esté fijado
        stage.focusedProperty().addListener((obs, tenia, tiene) -> {
            if (!tiene && expandido && !arrastrando && !animando) {
                cierre.stop();
                fijado = false;
                expandir(false);
            }
        });

        // Hover: abre al pasar el mouse, cierra al salir (si no está fijado)
        cierre.setOnFinished(e -> {
            if (!fijado && !arrastrando && !animando)
                expandir(false);
        });
        root.setOnMouseEntered(e -> {
            cierre.stop();
            if (!arrastrando && !animando)
                expandir(true);
        });
        root.setOnMouseExited(e -> {
            if (!fijado && !arrastrando && !animando)
                cierre.playFromStart();
        });

        // Arrastrar libremente / clic en el botón
        bubble.setOnMousePressed(e -> {
            if (animando) {
                // Agarró el botón mientras se deslizaba: asentarlo en su esquina
                motor.stop();
                terminarSnap();
            }
            stage.requestFocus();
            pressX = e.getScreenX();
            pressY = e.getScreenY();
            var p = bubble.localToScreen(0, 0);
            bubbleX0 = p.getX();
            bubbleY0 = p.getY();
            arrastrando = false;
        });

        bubble.setOnMouseDragged(e -> {
            double dx = e.getScreenX() - pressX;
            double dy = e.getScreenY() - pressY;

            if (!arrastrando && Math.hypot(dx, dy) > UMBRAL_ARRASTRE) {
                iniciarArrastre();
            }
            if (arrastrando) {
                objX = origenX + dx;
                objY = origenY + dy;
            }
        });

        bubble.setOnMouseReleased(e -> {
            if (arrastrando) {
                arrastrando = false;
                iniciarSnap();
            } else {
                fijado = !fijado;
                expandir(fijado);
            }
        });

        reordenar();
        actualizarGeometria();
    }

    private HBox fila(String texto, ToggleButton tb) {
        Label l = new Label(texto);
        l.setStyle("-fx-font-size: 13px; -fx-font-weight: 600; -fx-text-fill: #1e293b;");
        l.setMaxWidth(Double.MAX_VALUE);
        HBox.setHgrow(l, Priority.ALWAYS);
        tb.setPrefSize(62, 30);
        HBox h = new HBox(10, l, tb);
        h.setAlignment(Pos.CENTER_LEFT);
        return h;
    }

    private void estiloSwitch(ToggleButton tb) {
        tb.setText(tb.isSelected() ? "ON" : "OFF");
        tb.setStyle(tb.isSelected()
                ? "-fx-background-color:#22c55e; -fx-text-fill:white; -fx-font-weight:800; -fx-background-radius:15; -fx-cursor:hand;"
                : "-fx-background-color:#cbd5e1; -fx-text-fill:#475569; -fx-font-weight:800; -fx-background-radius:15; -fx-cursor:hand;");
    }

    /**
     * Sincroniza los switches con las preferencias (por si se cambiaron en
     * Configuración).
     */
    public void refrescar() {
        tgModo.setSelected(ModoInteligentePrefs.isModoInteligenteActivo());
        tgPrint.setSelected(ModoInteligentePrefs.isImpresionInteligenteActiva());
        estiloSwitch(tgModo);
        estiloSwitch(tgPrint);
    }

    // ---------------------------------------------------
    // Arrastre libre + deslizamiento a la esquina
    // ---------------------------------------------------
    private void iniciarArrastre() {
        arrastrando = true;
        fijado = false;
        cierre.stop();

        // Colapsar el panel y dejar el botón EXACTAMENTE bajo el cursor (sin salto)
        expandido = false;
        reordenar();
        stage.setWidth(BTN + 2 * PAD);
        stage.setHeight(BTN + 2 * PAD);
        stage.setX(bubbleX0 - PAD);
        stage.setY(bubbleY0 - PAD);

        origenX = stage.getX();
        origenY = stage.getY();
        objX = origenX;
        objY = origenY;

        motor.start();
    }

    private void iniciarSnap() {
        double w = BTN + 2 * PAD, h = BTN + 2 * PAD;

        // La esquina se decide por hacia dónde apunta el cursor (objetivo), no por el rezago
        double cx = objX + w / 2;
        double cy = objY + h / 2;

        var pantallas = Screen.getScreensForRectangle(cx, cy, 1, 1);
        pantalla = pantallas.isEmpty() ? Screen.getPrimary() : pantallas.get(0);
        Rectangle2D b = pantalla.getVisualBounds();

        boolean derecha = cx > b.getMinX() + b.getWidth() / 2;
        boolean abajo = cy > b.getMinY() + b.getHeight() / 2;

        destinoSnap = abajo ? (derecha ? Esquina.BR : Esquina.BL)
                : (derecha ? Esquina.TR : Esquina.TL);

        objX = posX(destinoSnap, w);
        objY = posY(destinoSnap, h);

        animando = true; // el motor sigue corriendo, ahora hacia la esquina
    }

    private void terminarSnap() {
        animando = false;
        if (destinoSnap != null) {
            esquina = destinoSnap;
            ModoInteligentePrefs.setEsquinaFlotante(esquina.name());
        }
        reordenar();
        actualizarGeometria();
    }

    // ---------------------------------------------------
    // Geometría
    // ---------------------------------------------------
    private boolean esDerecha() {
        return esquina == Esquina.TR || esquina == Esquina.BR;
    }

    private boolean esAbajo() {
        return esquina == Esquina.BL || esquina == Esquina.BR;
    }

    private double posX(Esquina e, double w) {
        Rectangle2D b = pantalla.getVisualBounds();
        boolean der = e == Esquina.TR || e == Esquina.BR;
        return der ? b.getMaxX() - w - MARGIN + PAD : b.getMinX() + MARGIN - PAD;
    }

    private double posY(Esquina e, double h) {
        Rectangle2D b = pantalla.getVisualBounds();
        boolean abajo = e == Esquina.BL || e == Esquina.BR;
        return abajo ? b.getMaxY() - h - MARGIN + PAD : b.getMinY() + MARGIN - PAD;
    }

    private void expandir(boolean v) {
        if (expandido == v)
            return;
        expandido = v;
        reordenar();
        actualizarGeometria();
    }

    private void reordenar() {
        root.getChildren().clear();
        if (expandido) {
            if (esDerecha())
                root.getChildren().addAll(panel, bubble);
            else
                root.getChildren().addAll(bubble, panel);
        } else {
            root.getChildren().add(bubble);
        }
        root.setAlignment(esAbajo()
                ? (esDerecha() ? Pos.BOTTOM_RIGHT : Pos.BOTTOM_LEFT)
                : (esDerecha() ? Pos.TOP_RIGHT : Pos.TOP_LEFT));
    }

    private void actualizarGeometria() {
        double w = BTN + 2 * PAD + (expandido ? PANEL_W + GAP : 0);
        double h = Math.max(BTN, expandido ? PANEL_H : BTN) + 2 * PAD;

        stage.setWidth(w);
        stage.setHeight(h);
        stage.setX(posX(esquina, w));
        stage.setY(posY(esquina, h));
    }

    // ---------------------------------------------------
    public void show() {
        stage.show();
    }

    public void close() {
        cierre.stop();
        motor.stop();
        stage.close();
        owner.close();
    }
}