package com.quadrofleet;

import com.quadrofleet.helper.Utils;
import com.quadrofleet.helper.HealthMonitor;
import com.quadrofleet.service.*;
import com.quadrofleet.web.WebServerService;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.TextField;
import javafx.scene.image.ImageView;
import javafx.scene.image.PixelFormat;
import javafx.scene.image.PixelWriter;
import javafx.scene.image.WritableImage;
import javafx.scene.layout.*;
import javafx.scene.paint.Color;
import javafx.stage.Stage;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.freedesktop.gstreamer.*;
import org.freedesktop.gstreamer.elements.AppSink;

public class App extends Application {

    private Pipeline pipeline;
    private StackPane rootLayout;
    private VBox connectionLayer;
    private BorderPane videoLayer;
    private Button disconnectBtn;
    private VBox rescuePanel;
    
    private Stage primaryStage;
    private ImageView videoView;
    
    private WritableImage currentImage;

    /**
     * GStreamer callbacks do not run on the JavaFX Application Thread.
     * We push the *latest* frame into an AtomicReference and render it on the FX thread.
     * This avoids thread-safety issues and prevents runLater() queue explosions at high FPS.
     */
    private final AtomicReference<FrameData> latestFrame = new AtomicReference<>();
    private final AtomicBoolean frameUpdateScheduled = new AtomicBoolean(false);

    private static final class FrameData {
        final int width;
        final int height;
        final byte[] bgra;

        FrameData(int width, int height, byte[] bgra) {
            this.width = width;
            this.height = height;
            this.bgra = bgra;
        }
    }

    private volatile boolean connected = false;
    private Thread healthThread;

    // Ссылки на сервисы
    private GamepadService gamepadService;
    private WebServerService webServerService;
    private FrameSenderService frameSenderService;
    private FrameReceiverService frameReceiverService;
    private OIPCReceiverService oipcReceiverService;
    private OSDService osdService;
    private VideoRelayService videoRelayService;

    public static void main(String[] args) {
        TrayIconService.initTrayIcon();
        launch(args);
    }

    @Override
    public void init() {
        Utils.configurePaths();
        Gst.init(Version.BASELINE, "QuadroFleet");
    }

    @Override
    public void start(Stage stage) {
        instance = this;
        this.primaryStage = stage;
        String appName = ConfigLoader.getInstance().getProperty("app.name");

        // Веб-сервер запускаем один раз и навсегда
        webServerService = new WebServerService();
        webServerService.start();

        // Инициализация управления (Gamepad) тоже можно один раз, 
        // но если хотите перезапускать при коннекте - оставьте в startServicesAndVideo.
        // Здесь я оставлю его запуск при коннекте для надежности.

        videoLayer = new BorderPane();
        videoLayer.setBackground(new Background(new BackgroundFill(Color.BLACK, CornerRadii.EMPTY, Insets.EMPTY)));
        
        videoView = new ImageView();
        videoView.setPreserveRatio(true); 
        videoView.setSmooth(true);
        videoLayer.setCenter(videoView);

        createConnectionLayer();
        createDisconnectButton();

        rootLayout = new StackPane();
        rootLayout.getChildren().addAll(videoLayer, connectionLayer);

        stage.setTitle(appName != null ? appName : "QuadroFleet Station");
        
        Scene scene = new Scene(rootLayout, 1024, 600);
        scene.addEventFilter(javafx.scene.input.KeyEvent.KEY_PRESSED, this::handleRescueKey);
        stage.setScene(scene);
        stage.setMinWidth(800);
        stage.setMinHeight(600);
        
        stage.show();

        startHealthLoggingThread();
        
        stage.setOnCloseRequest(event -> {
            event.consume();
            requestQuit();
        });
    }

    private void createConnectionLayer() {
        connectionLayer = new VBox(20); 
        connectionLayer.setAlignment(Pos.CENTER);
        connectionLayer.setPadding(new Insets(40)); 

        connectionLayer.setStyle(
                "-fx-background-color: linear-gradient(to bottom right, #1a2a3a, #0d1a2a);" + 
                "-fx-background-radius: 15;" + 
                "-fx-border-color: #00BFFF;" + 
                "-fx-border-width: 2;" +
                "-fx-border-radius: 15;" +
                "-fx-effect: dropshadow(gaussian, rgba(0,191,255,0.4), 20, 0, 0, 0);"
        );
        connectionLayer.setMaxSize(450, 350);

        Label titleLabel = new Label("QUADROFLEET STATION - MODE 2 UDP");
        titleLabel.setStyle("-fx-text-fill: #00BFFF; -fx-font-size: 24px; -fx-font-weight: bold; -fx-effect: dropshadow(gaussian, #00BFFF, 10, 0, 0, 0);");

        Label ipLabel = new Label("DRONE IP ADDRESS");
        ipLabel.setStyle("-fx-text-fill: #ADD8E6; -fx-font-size: 13px;");
        TextField ipField = new TextField();
        String currentIp = ConfigLoader.getInstance().getProperty("controller.stream.target.ip");
        ipField.setText(currentIp != null ? currentIp : "10.253.0.2");
        ipField.setPromptText("e.g., 10.253.0.2");
        ipField.setStyle(
                "-fx-control-inner-background: #0d1a2a;" +
                "-fx-text-fill: #ADD8E6;" +
                "-fx-prompt-text-fill: #607d8b;" + 
                "-fx-border-color: #00BFFF; -fx-border-width: 1; -fx-border-radius: 5;" + 
                "-fx-font-size: 14px;" +
                "-fx-padding: 8px;"
        );

        Label portLabel = new Label("VIDEO: UDP (fixed)");
        portLabel.setStyle("-fx-text-fill: #ADD8E6; -fx-font-size: 13px;"); 
        TextField portField = new TextField();
        portField.setText(String.valueOf(VideoRelayService.INTERNAL_PORT));
        portField.setDisable(true); 
        portField.setStyle(
                "-fx-control-inner-background: #0d1a2a;" +
                "-fx-text-fill: #888888;" +
                "-fx-border-color: #444444; -fx-border-width: 1; -fx-border-radius: 5;" +
                "-fx-font-size: 14px;" +
                "-fx-padding: 8px;"
        );

        Button connectBtn = new Button("CONNECT");
        connectBtn.setStyle(
                "-fx-background-color: linear-gradient(to right, #00BFFF, #007ACC);" + 
                "-fx-text-fill: white;" +
                "-fx-font-size: 16px;" +
                "-fx-font-weight: bold;" +
                "-fx-border-radius: 8;" +
                "-fx-background-radius: 8;" +
                "-fx-padding: 10px 30px;" +
                "-fx-cursor: hand;" +
                "-fx-effect: dropshadow(gaussian, rgba(0,191,255,0.5), 15, 0, 0, 0);" 
        );
        connectBtn.setPrefWidth(220);
        
        connectBtn.setOnMouseEntered(e -> connectBtn.setStyle(connectBtn.getStyle() + "-fx-scale-y: 1.05; -fx-scale-x: 1.05;"));
        connectBtn.setOnMouseExited(e -> connectBtn.setStyle(connectBtn.getStyle().replace("-fx-scale-y: 1.05; -fx-scale-x: 1.05;", "")));

        // trimmed: a stray space made the station filter out every telemetry packet from the drone
        connectBtn.setOnAction(e -> handleConnect(ipField.getText().trim()));

        connectionLayer.getChildren().addAll(titleLabel, ipLabel, ipField, portLabel, portField, connectBtn);
    }

    private void createDisconnectButton() {
        disconnectBtn = new Button("DISCONNECT");
        disconnectBtn.setStyle(
                "-fx-background-color: rgba(255, 50, 50, 0.2);" +
                "-fx-text-fill: #ffcccc;" +
                "-fx-font-size: 12px;" +
                "-fx-font-weight: bold;" +
                "-fx-border-color: #ff3333;" +
                "-fx-border-width: 1;" +
                "-fx-border-radius: 5;" +
                "-fx-background-radius: 5;" +
                "-fx-cursor: hand;"
        );
        disconnectBtn.setPadding(new Insets(8, 15, 8, 15));
        
        disconnectBtn.setOnMouseEntered(e -> disconnectBtn.setStyle(disconnectBtn.getStyle().replace("rgba(255, 50, 50, 0.2)", "rgba(255, 50, 50, 0.6)")));
        disconnectBtn.setOnMouseExited(e -> disconnectBtn.setStyle(disconnectBtn.getStyle().replace("rgba(255, 50, 50, 0.6)", "rgba(255, 50, 50, 0.2)")));

        StackPane.setAlignment(disconnectBtn, Pos.CENTER_RIGHT);
        StackPane.setMargin(disconnectBtn, new Insets(0, 20, 0, 0));
        disconnectBtn.setTranslateY(40);
        
        disconnectBtn.setOnAction(e -> {
            if (confirmStopWhileArmed("Disconnect")) handleDisconnect();
        });
        createRescuePanel();
    }

    /** RTH / HOLD / TAKE CONTROL (also F9 / F10 / F12): work with or without a controller (RescueService). */
    private void createRescuePanel() {
        Button rth = rescueButton("RTH  (F9)", "#FF9800");
        Button hold = rescueButton("HOLD  (F10)", "#29D3F0");
        Button take = rescueButton("TAKE CONTROL  (F12)", "#44FF44");
        rth.setOnAction(e -> com.quadrofleet.service.RescueService.getInstance()
                .requestFromStation(com.quadrofleet.service.RescueService.Request.RTH, "RTH clicked"));
        hold.setOnAction(e -> com.quadrofleet.service.RescueService.getInstance()
                .requestFromStation(com.quadrofleet.service.RescueService.Request.HOLD, "HOLD clicked"));
        take.setOnAction(e -> com.quadrofleet.service.RescueService.getInstance().takeControl());
        rescuePanel = new VBox(8, rth, hold, take);
        rescuePanel.setAlignment(Pos.CENTER_LEFT);
        rescuePanel.setPickOnBounds(false);
        rescuePanel.setMaxSize(Region.USE_PREF_SIZE, Region.USE_PREF_SIZE);
        // left middle: the right side holds the battery/link text and DISCONNECT
        StackPane.setAlignment(rescuePanel, Pos.CENTER_LEFT);
        StackPane.setMargin(rescuePanel, new Insets(0, 0, 0, 20));
        rescuePanel.setTranslateY(20);
    }

    private static Button rescueButton(String text, String colour) {
        Button b = new Button(text);
        String base = "-fx-background-color: rgba(0, 0, 0, 0.45); -fx-text-fill: " + colour + "; -fx-font-size: 13px; "
                + "-fx-font-weight: bold; -fx-border-color: " + colour + "; -fx-border-width: 1; -fx-border-radius: 5; "
                + "-fx-background-radius: 5; -fx-cursor: hand;";
        b.setStyle(base);
        b.setMinWidth(170);
        b.setPadding(new Insets(8, 15, 8, 15));
        b.setFocusTraversable(false);       // so Space/Enter can't press a rescue button by accident
        b.setOnMouseEntered(e -> b.setStyle(base.replace("rgba(0, 0, 0, 0.45)", "rgba(60, 60, 60, 0.8)")));
        b.setOnMouseExited(e -> b.setStyle(base));
        return b;
    }

    private void handleRescueKey(javafx.scene.input.KeyEvent e) {
        if (!connected) return;
        var rescue = com.quadrofleet.service.RescueService.getInstance();
        switch (e.getCode()) {
            case F9 -> rescue.requestFromStation(com.quadrofleet.service.RescueService.Request.RTH, "F9 pressed");
            case F10 -> rescue.requestFromStation(com.quadrofleet.service.RescueService.Request.HOLD, "F10 pressed");
            case F12 -> rescue.takeControl();
            default -> {
                return;
            }
        }
        e.consume();
    }

    private void handleDisconnect() {
        stopAllServices(); // !!! ВОТ ЗДЕСЬ ВАЖНО !!!
        connected = false;
        
        videoView.setImage(null);
        currentImage = null; 
        
        rootLayout.getChildren().remove(disconnectBtn);
        rootLayout.getChildren().remove(rescuePanel);
        if (!rootLayout.getChildren().contains(connectionLayer)) {
            rootLayout.getChildren().add(connectionLayer);
        }
    }

   private void handleConnect(String ip) {
    // Remember target drone IP for all services (telemetry, video relay, etc.)
    ConfigLoader.getInstance().setProperty("controller.stream.target.ip", ip);

    // Build a GStreamer pipeline that reads from LOCAL UDP (relayed video)
    // buffer-size: Windows gives a UDP socket 64 KB by default. The decoder runs on the thread that empties it, so
    // the burst of a large keyframe overflowed it and the picture went grey until the next keyframe (1 s).
    String newPipeline =
        "udpsrc port=" + VideoRelayService.INTERNAL_PORT + " buffer-size=524288 ! " +
        "application/x-rtp, encoding-name=H265, payload=96 ! " +
        "rtph265depay ! h265parse ! avdec_h265 ! " +
        "videoconvert ! " +
        "video/x-raw,format=BGRA ! appsink name=sink emit-signals=true sync=false";

    System.out.println("Pipeline created: " + newPipeline);

    ConfigLoader.getInstance().setProperty("gstreamer.pipeline", newPipeline);

    try {
        startServicesAndVideo();
    } catch (RuntimeException | Error ex) {
        // Don't leave a control sender running behind the connection screen (review F5 / GPT): undo the
        // half-started session and stay disconnected.
        System.err.println("[CONNECT] failed, rolling back: " + ex);
        stopAllServices();
        connected = false;
        showError("Connect failed", "The station could not start the video pipeline:\n" + ex.getMessage()
                + "\n\nNothing is being sent to the drone. Check GStreamer and try again.");
        return;
    }

    connected = true;

    rootLayout.getChildren().remove(connectionLayer);
    if (!rootLayout.getChildren().contains(disconnectBtn)) {
        rootLayout.getChildren().add(disconnectBtn);
    }
    if (rescuePanel != null && !rootLayout.getChildren().contains(rescuePanel)) {
        rootLayout.getChildren().add(rescuePanel);
    }
}


    private void startServicesAndVideo() {
        String gstreamerPipeline = ConfigLoader.getInstance().getProperty("gstreamer.pipeline");
        if (gstreamerPipeline == null || gstreamerPipeline.isEmpty()) {
            throw new IllegalStateException("no gstreamer.pipeline configured");
        }
        // a previous failed attempt must not leave a second sender behind
        if (frameSenderService != null || frameReceiverService != null || oipcReceiverService != null) stopAllServices();

        // Start every session from "nothing received yet", not the last session's values
        FlightConfigService.getInstance().flush();
        HealthMonitor.resetVideoFrameAge();
        com.quadrofleet.service.RescueService.getInstance().resetSession();

        // Геймпад
        if (gamepadService == null) {
             gamepadService = new GamepadService();
             gamepadService.start();
        } else {
             // Если сервис жив, просто убеждаемся что он работает (или перезапускаем, если нужно)
             gamepadService.start(); 
        }
	
// NEW: start video relay
    if (videoRelayService == null) {
        videoRelayService = new VideoRelayService();
        videoRelayService.start();
    }

        // --- ВАЖНО: Запускаем новые сервисы связи ---
        // Они берут новый IP из конфига при создании
        frameSenderService = new FrameSenderService();
        frameSenderService.start();

        frameReceiverService = new FrameReceiverService();
        frameReceiverService.start();

        oipcReceiverService = new OIPCReceiverService();
        oipcReceiverService.start();

        // --- Видео ---
        pipeline = createPipeline(gstreamerPipeline);
        if (pipeline == null) throw new IllegalStateException("GStreamer returned no pipeline");
        AppSink sink = (AppSink) pipeline.getElementByName("sink");
        
        sink.set("emit-signals", true);
        sink.set("sync", false);
        sink.set("max-buffers", 1); 
        sink.set("drop", true);

        sink.connect(new AppSink.NEW_SAMPLE() {
            @Override
            public FlowReturn newSample(AppSink elem) {
                Sample sample = elem.pullSample();
                if (sample == null) return FlowReturn.OK;

                Buffer buffer = sample.getBuffer();
                int width = sample.getCaps().getStructure(0).getInteger("width");
                int height = sample.getCaps().getStructure(0).getInteger("height");

                ByteBuffer bb = buffer.map(false);
                if (bb != null) {
                    // Copy frame bytes off the GStreamer thread.
                    byte[] bgra = new byte[width * height * 4];
                    bb.get(bgra);
                    latestFrame.set(new FrameData(width, height, bgra));
                    buffer.unmap();

                    // Render only the newest frame on the FX thread.
                    if (frameUpdateScheduled.compareAndSet(false, true)) {
                        Platform.runLater(() -> {
                            try {
                                FrameData frame = latestFrame.getAndSet(null);
                                if (frame == null) return;

                                if (currentImage == null
                                        || currentImage.getWidth() != frame.width
                                        || currentImage.getHeight() != frame.height) {
                                    currentImage = new WritableImage(frame.width, frame.height);
                                    videoView.setImage(currentImage);
                                }

                                PixelWriter writer = currentImage.getPixelWriter();
                                writer.setPixels(
                                        0, 0, frame.width, frame.height,
                                        PixelFormat.getByteBgraInstance(),
                                        frame.bgra, 0, frame.width * 4
                                );
                                HealthMonitor.markVideoFrame();
                            } finally {
                                frameUpdateScheduled.set(false);
                            }
                        });
                    }
                }
                sample.dispose();
                return FlowReturn.OK;
            }
        });

        videoView.fitWidthProperty().bind(videoLayer.widthProperty());
        videoView.fitHeightProperty().bind(videoLayer.heightProperty());

        try {
            videoLayer.getStylesheets().add(getClass().getResource("/css/styles.css").toExternalForm());
        } catch (Exception e) {
            System.out.println("CSS not found");
        }

        // OSD
        osdService = new OSDService();
        osdService.setView(videoView).setPane(videoLayer).start();

        pipeline.play();
    }


    private void startHealthLoggingThread() {
        if (healthThread != null) return;
        healthThread = new Thread(() -> {
            while (true) {
                try {
                    Thread.sleep(10_000);
                } catch (InterruptedException e) {
                    return;
                }
                if (!connected) continue;

                long now = System.currentTimeMillis();
                long vFrame = HealthMonitor.getLastVideoFrameMs();
                long vUdp = HealthMonitor.getLastVideoRelayPacketMs();
                long tel = HealthMonitor.getLastTelemetryPacketMs();
                long oipc = HealthMonitor.getLastOipcPacketMs();
                long ctl = HealthMonitor.getLastControlSendMs();

                // Only log if we have ever seen a signal (timestamp != 0) and it's stale.
                if (vFrame != 0 && now - vFrame > 3000) {
                    System.err.println("[HEALTH] Video frames stale: " + (now - vFrame) + "ms since last frame");
                }
                if (vUdp != 0 && now - vUdp > 3000) {
                    System.err.println("[HEALTH] Video UDP stale: " + (now - vUdp) + "ms since last relay packet");
                }
                if (tel != 0 && now - tel > 2000) {
                    System.err.println("[HEALTH] Telemetry stale: " + (now - tel) + "ms since last packet");
                }
                if (oipc != 0 && now - oipc > 5000) {
                    System.err.println("[HEALTH] OIPC stale: " + (now - oipc) + "ms since last packet");
                }
                if (ctl != 0 && now - ctl > 1000) {
                    System.err.println("[HEALTH] Control TX stale: " + (now - ctl) + "ms since last send");
                }
            }
        }, "quadrofleet-health");
        healthThread.setDaemon(true);
        healthThread.start();
    }

    /** The video pipeline (its own method so a failing GStreamer can be tested). */
    protected Pipeline createPipeline(String description) {
        return (Pipeline) Gst.parseLaunch(description);
    }

    private static App instance;

    /** Tray Quit and window close both come here: confirm first if the aircraft is armed (review F11). */
    public static void requestQuitFromTray() {
        if (instance == null) {
            System.exit(0);
            return;
        }
        Platform.runLater(instance::requestQuit);
    }

    private void requestQuit() {
        if (!confirmStopWhileArmed("Quit")) return;
        com.quadrofleet.service.ConfigService.getInstance().setRunSDLEventLoop(false);
        stopAllServices();
        connected = false;
        if (webServerService != null) {
            webServerService.stop();
        }
        Platform.exit();
        System.exit(0);
    }

    /**
     * DISCONNECT / Quit stop this station's control frames. With the aircraft armed the camera then takes over
     * with its own frames (throttle 1500 after 250 ms), so ask first; Cancel is the default button.
     * Returns true to go ahead.
     */
    private boolean confirmStopWhileArmed(String action) {
        if (!connected) return true;
        // the aircraft's own report (or its last one); not the rescue code, so this works without it
        com.quadrofleet.model.FlightStatus st = FlightConfigService.getInstance().getFlightStatus();
        com.quadrofleet.model.FlightStatus.ArmState arm = st.getArmState();
        if (arm == com.quadrofleet.model.FlightStatus.ArmState.UNKNOWN) arm = st.getLastReportedArmState();
        if (arm != com.quadrofleet.model.FlightStatus.ArmState.ARMED) return true;
        javafx.scene.control.ButtonType go = new javafx.scene.control.ButtonType(action + " anyway",
                javafx.scene.control.ButtonBar.ButtonData.OK_DONE);
        javafx.scene.control.ButtonType cancel = javafx.scene.control.ButtonType.CANCEL;
        javafx.scene.control.Alert alert = new javafx.scene.control.Alert(javafx.scene.control.Alert.AlertType.WARNING,
                "This stops control from the station. The camera then sends its own frames: after 250 ms sticks"
                        + " centred and throttle 1500 (the quad climbs), later AUX4 high.\n\nOnly do this if the"
                        + " aircraft is on the ground or you accept that.", go, cancel);
        alert.setTitle(action + " while ARMED");
        alert.setHeaderText("The aircraft is ARMED");
        ((Button) alert.getDialogPane().lookupButton(go)).setDefaultButton(false);
        ((Button) alert.getDialogPane().lookupButton(cancel)).setDefaultButton(true);
        return alert.showAndWait().filter(b -> b == go).isPresent();
    }

    private static void showError(String title, String text) {
        javafx.scene.control.Alert a = new javafx.scene.control.Alert(javafx.scene.control.Alert.AlertType.ERROR, text);
        a.setTitle(title);
        a.setHeaderText(title);
        a.show();
    }

    private void stopAllServices() {
        // 1. Останавливаем видео
        if (pipeline != null) {
            pipeline.setState(State.NULL);
            pipeline = null;
        }
	
// NEW: stop video relay
    if (videoRelayService != null) {
        videoRelayService.stop();
        videoRelayService = null;
    }

        // 2. Останавливаем управление (Sender) - САМОЕ ВАЖНОЕ
        if (frameSenderService != null) {
            frameSenderService.stop();
            frameSenderService = null; 
            // Теперь старый поток умрет, порт освободится.
            // При новом коннекте создастся новый sender.
        }

        // 3. Останавливаем телеметрию
        if (frameReceiverService != null) {
            frameReceiverService.stop();
            frameReceiverService = null;
        }
        
        if (oipcReceiverService != null) {
            oipcReceiverService.stop();
            oipcReceiverService = null;
        }
        
        // 4. Останавливаем OSD
        if (osdService != null) { 
            osdService.stop(); 
            osdService = null; 
        }
        
        // Геймпад можно не останавливать полностью, если он один на всю жизнь приложения
        // Но если хотите - раскомментируйте:
        /*
        if (gamepadService != null) {
             gamepadService.stop();
             gamepadService = null;
        }
        */

        // Don't leave the last session's telemetry behind
        FlightConfigService.getInstance().flush();
        HealthMonitor.resetVideoFrameAge();
        com.quadrofleet.service.RescueService.getInstance().resetSession();

        System.out.println("All services stopped cleanly.");
    }
}