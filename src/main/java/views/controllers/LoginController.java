package views.controllers;

import java.io.IOException;

import helpers.AlertaHelper;
import javafx.application.Platform;
import javafx.fxml.FXML;
import javafx.fxml.FXMLLoader;
import javafx.scene.Parent;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.TextField;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.StackPane;
import javafx.stage.Stage;
import javafx.stage.StageStyle;
import model.CajaCash;
import model.Empleado;
import services.navegador.login.KeyFacilLoginService;

import services.sql.EmpleadoService;
import services.text_vos.TextPeechService;
import views.icons.Icons;

public class LoginController {

        // =====================================================
        // IMÁGENES
        // =====================================================

        @FXML
        private ImageView iconUser;

        @FXML
        private ImageView btnCerrar;

        @FXML
        private ImageView btnMinimizar;

        // =====================================================
        // BOTONES DE VENTANA
        // =====================================================

        @FXML
        private StackPane btnCerrarBox;

        @FXML
        private StackPane btnMinimizarBox;

        @FXML
        private ImageView imgFondo;

        // =====================================================
        // DNI
        // =====================================================

        @FXML
        private TextField txtDni;

        // =====================================================
        // BOTÓN LOGIN
        // =====================================================

        @FXML
        private Button btnLogin;

        // =====================================================
        // SERVICIO EMPLEADO
        // =====================================================

        private final EmpleadoService empleadoService = new EmpleadoService();

        // =====================================================
        // EMPLEADO ACTUAL
        // =====================================================

        private Empleado empleadoActual;
        private CajaCash cajaCash;

        private String pinEmpleado;

        // =====================================================
        // SERVICIO DE OBSERVACIÓN DE LOGIN KEYFACIL
        // (independiente, no toca la lógica de ventas)
        // =====================================================

        private KeyFacilLoginService keyFacilLoginService;

        // =====================================================
        // LOGIN AUTOMÁTICO
        // =====================================================

        /** true cuando KeyFácil avisa "Su sesión aún está vigente". */
        private volatile boolean sesionVigenteDetectada = false;

        /** true cuando ya se disparó el login automático (evita duplicados). */
        private volatile boolean loginAutomaticoHecho = false;

        /** true cuando esta sesión se abrió por KeyFácil. */
        private volatile boolean loginPorKeyFacil = false;

        // =====================================================
        // INITIALIZE
        // =====================================================

        @FXML
        public void initialize() {

                // =========================================
                // CARGAR FONDO LOGIN
                // =========================================

                Image fondo = new Image(
                                getClass().getResourceAsStream(
                                                "/images/icons/devora_login.png"));

                imgFondo.setImage(fondo);

                // -------------------------------------------------
                // CARGAR ICONO USUARIO
                // -------------------------------------------------

                Icons.setImageIcons(
                                iconUser, "icons/",
                                "user_libro.jpg",
                                80);

                // -------------------------------------------------
                // CARGAR BOTÓN CERRAR
                // -------------------------------------------------

                Icons.setImageIcons(
                                btnCerrar, "icons/",
                                "cancel.png",
                                50);

                // -------------------------------------------------
                // CARGAR BOTÓN MINIMIZAR
                // -------------------------------------------------

                Icons.setImageIcons(
                                btnMinimizar,
                                "icons/",
                                "minimizar.png",
                                50);

                // =================================================
                // BOTÓN CERRAR
                // =================================================

                btnCerrarBox.setOnMouseClicked(e -> {

                        detenerServicioLoginKeyFacil();

                        Stage stage = (Stage) btnCerrar
                                        .getScene()
                                        .getWindow();

                        stage.close();
                });

                // =================================================
                // BOTÓN MINIMIZAR
                // =================================================

                btnMinimizarBox.setOnMouseClicked(e -> {

                        Stage stage = (Stage) btnMinimizar
                                        .getScene()
                                        .getWindow();

                        stage.setIconified(true);
                });

                // =================================================
                // SOLO NÚMEROS EN DNI (máx. 8)
                // =================================================

                txtDni.textProperty().addListener(
                                (observable, oldValue, newValue) -> {

                                        // Si contiene algo que no sea dígito → limpiar
                                        if (!newValue.matches("\\d*")) {
                                                txtDni.setText(
                                                                newValue.replaceAll("[^\\d]", ""));
                                                return;
                                        }

                                        // Máximo 8 dígitos
                                        if (newValue.length() > 8) {
                                                txtDni.setText(
                                                                newValue.substring(0, 8));
                                        }

                                        // Si el usuario ya escribió 8 dígitos manualmente
                                        // y la sesión vigente ya está detectada → login automático
                                        if (newValue.length() == 8) {
                                                intentarLoginAutomatico();
                                        }
                                });

                // =================================================
                // SERVICIO DE OBSERVACIÓN DE LOGIN KEYFACIL
                // =================================================

                iniciarServicioLoginKeyFacil();
        }

        // =====================================================
        // SERVICIO DE OBSERVACIÓN DE LOGIN KEYFACIL
        // =====================================================

        private void iniciarServicioLoginKeyFacil() {
                try {
                        keyFacilLoginService = new KeyFacilLoginService(
                                        // 1) DNI capturado
                                        dni -> Platform.runLater(() -> {
                                                System.out.println("📝 DNI capturado desde KeyFácil: " + dni);
                                                if (txtDni.getText() == null || txtDni.getText().isEmpty()) {
                                                        txtDni.setText(dni);
                                                }
                                                intentarLoginAutomatico();
                                        }),

                                        // 2) Sesión vigente
                                        () -> Platform.runLater(() -> {
                                                System.out.println("✨ KeyFácil: Su sesión aún está vigente.");
                                                sesionVigenteDetectada = true;
                                                if (!intentarLoginAutomatico()) {
                                                        AlertaHelper.mostrar("Sesión vigente",
                                                                        "✨ Su sesión aún está vigente.\nIngrese su DNI para continuar.",
                                                                        AlertaHelper.AlertType.WARNING);
                                                }
                                        }),

                                        // 3) Login exitoso
                                        () -> Platform.runLater(() -> {
                                                System.out.println("✅ KeyFácil reporta login exitoso (/#/bienvenido)");
                                                sesionVigenteDetectada = true;
                                                if (!intentarLoginAutomatico()) {
                                                        System.out.println("⚠️ Falta DNI para el login automático.");
                                                }
                                        }),

                                        // 4) Sesión cerrada
                                        () -> Platform.runLater(() -> {
                                                System.out.println("🚪 KeyFácil reporta que la sesión se ha cerrado.");

                                                // Buscamos la ventana actual del Home y la cerramos
                                                if (HomeController.instanciaActual != null) {
                                                        HomeController.instanciaActual.cerrarSesionForzado();
                                                } else {
                                                        System.out.println(
                                                                        "⚠️ No se encontró la ventana del Home para cerrar.");
                                                }
                                        }));

                        keyFacilLoginService.start();

                } catch (Exception e) {
                        System.err.println("⚠️ No se pudo iniciar el servicio de login KeyFácil: " + e.getMessage());
                        keyFacilLoginService = null;
                }
        }

        private void detenerServicioLoginKeyFacil() {

                if (keyFacilLoginService != null) {

                        try {
                                keyFacilLoginService.stop();
                        } catch (Exception ignored) {
                        }

                        keyFacilLoginService = null;
                }
        }

        // =====================================================
        // LOGIN AUTOMÁTICO
        // =====================================================

        /**
         * Hace login SOLO si se cumplen todas las condiciones:
         * - La sesión vigente de KeyFácil fue detectada.
         * - Hay un DNI válido (8 dígitos) en el campo.
         * - No se ha hecho antes el login automático.
         *
         * @return true si disparó el login automático, false si no pudo.
         */
        private boolean intentarLoginAutomatico() {

                // Ya se hizo antes → no duplicar
                if (loginAutomaticoHecho)
                        return true;

                // Aún no sabemos si la sesión está vigente → esperar
                if (!sesionVigenteDetectada)
                        return false;

                // Validar DNI del campo
                String dni = txtDni.getText();

                if (dni == null)
                        return false;

                dni = dni.trim();

                if (dni.length() != 8 || !dni.matches("\\d{8}"))
                        return false;

                // Marcar antes de disparar (evita doble ejecución por eventos concurrentes)
                loginAutomaticoHecho = true;

                loginPorKeyFacil = true;

                System.out.println(
                                "🚀 Login AUTOMÁTICO con DNI: " + dni
                                                + " (sesión KeyFácil vigente)");

                // Ejecutar en el hilo de UI (por si venimos de un callback externo)
                Platform.runLater(this::iniciarSesion);

                return true;
        }

        // =====================================================
        // INICIAR SESIÓN
        // =====================================================

        @FXML
        private void iniciarSesion() {

                // -------------------------------------------------
                // OBTENER DNI
                // -------------------------------------------------

                String dni = txtDni.getText().trim();

                // =================================================
                // VALIDAR DNI VACÍO
                // =================================================

                if (dni.isEmpty()) {

                        AlertaHelper.mostrar(
                                        "DNI requerido",
                                        "Por favor, ingrese su número de DNI.",
                                        AlertaHelper.AlertType.WARNING);

                        txtDni.requestFocus();

                        return;
                }

                // =================================================
                // VALIDAR 8 DÍGITOS
                // =================================================

                if (dni.length() != 8) {

                        AlertaHelper.mostrar(
                                        "DNI incorrecto",
                                        "El DNI debe tener exactamente 8 dígitos.",
                                        AlertaHelper.AlertType.WARNING);

                        txtDni.requestFocus();

                        return;
                }

                try {

                        // =================================================
                        // BUSCAR EMPLEADO EN POSTGRESQL
                        // =================================================

                        Empleado empleado = empleadoService.loginEmpleado(dni);

                        // =================================================
                        // EMPLEADO NO ENCONTRADO
                        // =================================================

                        if (empleado == null) {

                                AlertaHelper.mostrar(
                                                "Acceso denegado",
                                                "El DNI no está registrado o el empleado está inactivo.",
                                                AlertaHelper.AlertType.ERROR);

                                txtDni.clear();

                                txtDni.requestFocus();

                                return;
                        }

                        // =================================================
                        // GUARDAR EMPLEADO ACTUAL
                        // =================================================

                        empleadoActual = empleado;

                        // Cargar datos de caja_cash (incluye PIN si existe)
                        cajaCash = empleadoService.verEmpleado(empleado.getIdEmpleado());
                        pinEmpleado = (cajaCash != null) ? cajaCash.getPin() : null; // 👈 NUEVO

                        System.out.println("========================================");
                        System.out.println("LOGIN CORRECTO");
                        System.out.println("ID: " + empleado.getIdEmpleado());
                        System.out.println("Nombre: " + empleado.getNombre());
                        System.out.println("Apellido: " + empleado.getApellido());
                        System.out.println("DNI: " + empleado.getDni());

                        // pin puede ser null si aún no se ha creado
                        String pin = (cajaCash != null && cajaCash.getPin() != null)
                                        ? cajaCash.getPin()
                                        : "(no configurado)";
                        System.out.println("PIN: " + pin);
                        System.out.println("========================================");

                        // =================================================
                        // ABRIR HOME
                        // =================================================

                        cargarHome();

                        // =================================================
                        // REPRODUCIR BIENVENIDA CON PIPER
                        // =================================================

                        reproducirAudioBienvenida(empleado);

                } catch (Exception e) {

                        // Log técnico para el desarrollador
                        System.err.println("❌ Error en login: " + e.getMessage());
                        e.printStackTrace();

                        // Mensaje limpio para el usuario
                        AlertaHelper.mostrar(
                                        "Error de conexión",
                                        "No se pudo conectar con la base de datos.\n"
                                                        + "Verifica tu red o contacta al administrador.",
                                        AlertaHelper.AlertType.ERROR);
                }
        }

        // =====================================================
        // AUDIO DE BIENVENIDA
        // =====================================================

        private void reproducirAudioBienvenida(Empleado empleado) {

                try {

                        // =================================================
                        // OBTENER DATOS DEL EMPLEADO
                        // =================================================

                        Long idEmpleado = empleado.getIdEmpleado();

                        String nombre = empleado.getNombre();

                        // =================================================
                        // CONSTRUIR MENSAJE
                        // =================================================

                        String texto = "Bienvenido, "
                                        + nombre;

                        // =================================================
                        // EJECUTAR AUDIO EN SEGUNDO PLANO
                        // =================================================

                        Thread hiloAudio = new Thread(() -> {

                                try {

                                        // =============================================
                                        // INTENTAR REPRODUCIR AUDIO EXISTENTE
                                        // =============================================

                                        boolean audioExiste = TextPeechService.reproducirAudioEmpleado(
                                                        idEmpleado);

                                        // =============================================
                                        // SI NO EXISTE, GENERAR AUDIO
                                        // =============================================

                                        if (!audioExiste) {

                                                System.out.println(
                                                                "🎤 Generando audio por primera vez para empleado ID: "
                                                                                + idEmpleado);

                                                TextPeechService.generarAudioEmpleado(
                                                                idEmpleado,
                                                                texto);

                                                // =========================================
                                                // REPRODUCIR AUDIO RECIÉN GENERADO
                                                // =========================================

                                                TextPeechService.reproducirAudioEmpleado(
                                                                idEmpleado);
                                        }

                                } catch (Exception e) {

                                        System.out.println(
                                                        "❌ Error en hilo de audio:");

                                        e.printStackTrace();
                                }

                        });

                        // Evita que el hilo impida cerrar la aplicación
                        hiloAudio.setDaemon(true);

                        // Nombre del hilo
                        hiloAudio.setName(
                                        "Audio-Bienvenida-Empleado-" + idEmpleado);

                        // Iniciar hilo
                        hiloAudio.start();

                } catch (Exception e) {

                        System.out.println(
                                        "❌ Error al reproducir bienvenida:");

                        e.printStackTrace();
                }
        }

        // =====================================================
        // CARGAR HOME
        // =====================================================

        private void cargarHome() {
                try {

                        // =================================================
                        // CARGAR FXML
                        // =================================================
                        FXMLLoader loader = new FXMLLoader(
                                        getClass().getResource("/fx/home.fxml"));

                        Parent root = loader.load();

                        // =================================================
                        // OBTENER CONTROLLER DEL HOME
                        // =================================================
                        HomeController homeController = loader.getController();

                        // =================================================
                        // PASAR EMPLEADO ACTUAL Y DEPENDENCIAS AL HOME
                        // (loginPorKeyFacil ANTES de setPrimaryStage,
                        // porque setPrimaryStage dispara verificarPinEmpleado)
                        // =================================================
                        homeController.setEmpleadoActual(empleadoActual);
                        homeController.setKeyFacilLoginService(keyFacilLoginService);
                        homeController.setLoginPorKeyFacil(loginPorKeyFacil);
                        homeController.setPinEmpleado(pinEmpleado); // 👈 NUEVO

                        // =================================================
                        // CREAR STAGE + SCENE
                        // =================================================
                        Stage homeStage = new Stage();
                        Scene scene = new Scene(root);
                        homeStage.setScene(scene);

                        // VENTANA SIN DECORACIÓN
                        homeStage.initStyle(StageStyle.UNDECORATED);

                        // =================================================
                        // PASAR STAGE AL HOME
                        // (dispara iniciarListenerInstanciaUnica + verificarPinEmpleado)
                        // =================================================
                        homeController.setPrimaryStage(homeStage);

                        // =================================================
                        // MOSTRAR HOME
                        // =================================================
                        homeStage.show();

                        // =================================================
                        // CERRAR LOGIN
                        // =================================================
                        Stage loginStage = (Stage) btnLogin
                                        .getScene()
                                        .getWindow();

                        loginStage.close();

                } catch (IOException e) {
                        e.printStackTrace();

                        AlertaHelper.mostrar(
                                        "Error",
                                        "No se pudo cargar la ventana principal.\n"
                                                        + "Detalle: " + e.getMessage(),
                                        AlertaHelper.AlertType.ERROR);
                }
        }
}