package com.quadrofleet.service;

import com.quadrofleet.helper.GamepadHelper;
import com.quadrofleet.helper.HealthMonitor;
import com.quadrofleet.helper.HomeTracker;
import com.quadrofleet.model.FlightStatus;
import javafx.application.Platform;
import javafx.scene.control.Label;
import javafx.scene.effect.ColorAdjust;
import javafx.scene.image.ImageView;
import javafx.scene.layout.AnchorPane;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.StackPane;
import javafx.scene.text.Font;

import java.io.IOException;
import java.io.InputStream;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.Locale;
import java.util.logging.Logger;
import java.util.stream.Collectors;

public class OSDService {

    private final Logger logger = Logger.getLogger(OSDService.class.getName());
    private final Thread THREAD;
    private ImageView view;
    private BorderPane pane;
    private AnchorPane overlayPane; 

    private volatile boolean running = false;

    private Label dateTimeLabel;
    private Label armedStatusLabel;
    private Label flightModeLabel;
    private Label telemetryAgeLabel;
    private Label videoStaleLabel;
    private Label modeBannerLabel;
    private javafx.scene.layout.HBox signalBox;
    private final javafx.scene.shape.Rectangle[] signalBars = new javafx.scene.shape.Rectangle[4];
    private Label signalLabel, signalDetailLabel, signalPromptLabel;
    private long promptBlink;
    private Label rescueLabel, rescueMessageLabel;
    private javafx.scene.layout.HBox modeBannerBox;
    private boolean videoDimmed;
    private final ColorAdjust staleVideoEffect = new ColorAdjust(0, -1.0, -0.35, 0);   // grey and darker

    /** After this long without a new video frame the picture is greyed out and marked stale. */
    private static final long VIDEO_STALE_MS = 1000;
    private Label pitchLabel;
    private Label groundSpeedLabel;
    private Label altitudeLabel;
    private Label gpsLabel;
    private Label distanceLabel;
    private Label distanceIcon;
    private Label compassDirectionLabel;
    private Label compassTargetIcon;
    private Label homeLabel;
    private Label batteryLabel;
    private Label cellLabel;
    private Label chargeLabel;
    private static final String CHARGE_STYLE = "-fx-font-family: 'Monospaced'; -fx-font-weight: bold; -fx-font-size: 20px; "
            + "-fx-padding: 0 10 0 10; -fx-effect: dropshadow(gaussian, black, 3, 0.8, 1, 1); -fx-text-fill: ";
    private static final String CELL_STYLE = "-fx-font-family: 'Monospaced'; -fx-font-weight: bold; -fx-font-size: 28px; -fx-padding: 6 10 0 10; "
            + "-fx-effect: dropshadow(gaussian, black, 3, 0.8, 1, 1); -fx-text-fill: ";

    public OSDService() {
        THREAD = new Thread(this::refreshOSD);
    }

    private static String generateBatteryGSMInfo(com.quadrofleet.battery.BatteryMonitor battery) {
        String voltage = String.format(Locale.US, "%,.1fV", FlightConfigService.getInstance().getFlightStatus().getVoltage());
        String current = String.format(Locale.US, "%,.1fA", FlightConfigService.getInstance().getFlightStatus().getCurrent());
        String used = battery.usedMah() + " mAh used";
        String boardTemperature = "Temp: " + String.format(Locale.US, "%d°C", FlightConfigService.getInstance().getFlightStatus().getBoardTemperature());
        String rx = "Rx: " + FlightConfigService.getInstance().getFlightStatus().getRxSpeed() + " KB/s";
        String tx = "Tx: " + FlightConfigService.getInstance().getFlightStatus().getTxSpeed() + " KB/s";
        String rssi = "RSSI: " + FlightConfigService.getInstance().getFlightStatus().getRssi();
        String snr = "SNR: " + FlightConfigService.getInstance().getFlightStatus().getSnr();
        // INAV's own percentage is not used: with a full pack it goes by an mAh count that misses the camera and modem
        return (battery.cell().cells() > 0 ? battery.cell().cells() + "S " : "") + voltage + " " + current + "\n" + used + "\n\n" + boardTemperature + "\n" + rx + "\n" + tx + "\n" + rssi + "\n" + snr + "\n";
    }

    private static String generateCompassTargetIcons() {
        return "\n\n" + GamepadHelper.drawTarget((int) FlightConfigService.getInstance().getFlightStatus().getYaw(), "H", "˄");
    }

    private static String generateCompassDirectionLabel() {
        return "\n" + GamepadHelper.generateCompassDirections(FlightConfigService.getInstance().getFlightStatus().getYaw());
    }

    private static final String ARM_STYLE = "-fx-font-weight: bold; -fx-font-size: 18px; "
            + "-fx-effect: dropshadow(gaussian, black, 2, 1.0, 1, 1); -fx-text-fill: ";

    /** Text and colour for the aircraft's armed state, from its own telemetry. */
    private static String[] generateArmedLabel() {
        FlightStatus status = FlightConfigService.getInstance().getFlightStatus();
        return switch (status.getArmState()) {
            case ARMED -> new String[]{"ARMED", "#44FF44"};
            case DISARMED -> new String[]{"DISARMED", "#FF4444"};
            case ARMING_BLOCKED -> new String[]{"DISARMED - ARMING BLOCKED", "#FF8C00"};
            case UNKNOWN -> {
                FlightStatus.ArmState last = status.getLastReportedArmState();
                yield new String[]{status.getFlightModeAgeMs() < 0 ? "ARM STATE ?"
                        : "ARM STATE ? (last: " + last.name().replace('_', ' ') + ")", "#FFD700"};
            }
        };
    }

    private static String generateFlightModeLabel() {
        FlightStatus status = FlightConfigService.getInstance().getFlightStatus();
        String mode = status.getFlightMode();
        if (mode == null) return "WAITING...";
        return status.getFlightModeAgeMs() > FlightStatus.MODE_STALE_MS ? mode + " (old)" : mode;
    }

    private static final String BANNER_STYLE = "-fx-font-weight: bold; -fx-font-size: 26px; -fx-padding: 4 18 4 18; "
            + "-fx-background-radius: 6; -fx-text-fill: ";

    /**
     * Big banner for the modes where the aircraft is flying itself (RTH, holds, failsafe), so they cannot be
     * missed: text, text colour, background colour; null for no banner. Marked "(old)" when the mode is stale.
     */
    private static String[] generateModeBanner() {
        FlightStatus status = FlightConfigService.getInstance().getFlightStatus();
        String mode = status.getFlightMode();
        if (mode == null) return null;
        // A disarmed aircraft isn't returning home or holding anything, whatever the mode text says (Betaflight
        // can show "RTH!" from the switch alone): no banner unless armed or last seen armed (audit H2).
        FlightStatus.ArmState arm = status.getArmState();
        if (arm == FlightStatus.ArmState.DISARMED || arm == FlightStatus.ArmState.ARMING_BLOCKED) return null;
        if (arm == FlightStatus.ArmState.UNKNOWN && status.getLastReportedArmState() != FlightStatus.ArmState.ARMED
                && !"FAILSAFE".equals(mode)) return null;
        boolean old = status.getFlightModeAgeMs() > FlightStatus.MODE_STALE_MS;
        String[] b = switch (mode) {
            case "FAILSAFE" -> new String[]{"FAILSAFE", "white", "#D01C1C"};
            case "RTH" -> new String[]{"RTH - RETURNING HOME", "black", "#FF9800"};
            case "LANDING" -> new String[]{"LANDING", "black", "#FF9800"};
            case "HOME RESET" -> new String[]{"HOME RESET", "black", "#FF9800"};
            case "POS HOLD" -> new String[]{"POS HOLD", "black", "#29D3F0"};
            case "POS HOLD FAIL" -> new String[]{"POS HOLD FAILED", "white", "#D01C1C"};
            case "ALT HOLD" -> new String[]{"ALT HOLD", "white", "#2F6FE0"};
            case "WAYPOINT" -> new String[]{"WAYPOINT MISSION", "black", "#C9A0FF"};
            case "CRUISE", "COURSE HOLD" -> new String[]{mode, "white", "#2F6FE0"};
            default -> null;
        };
        if (b != null && old) {
            b[0] = b[0] + " (old)";
            b[1] = "#DDDDDD";
            b[2] = "#555555";
        }
        return b;
    }

    private static final String[] HOLD_LIKE = {"POS HOLD", "RTH", "FAILSAFE", "LANDING", "WAYPOINT", "HOME RESET"};

    /** The prompt to get into a hold before the link gets worse, or null. Only while armed in a hand-flown mode. */
    private static String generateSignalPrompt(com.quadrofleet.helper.LinkQuality.Reading r) {
        FlightStatus status = FlightConfigService.getInstance().getFlightStatus();
        boolean armed = status.getArmState() == FlightStatus.ArmState.ARMED
                || (status.getArmState() == FlightStatus.ArmState.UNKNOWN
                && status.getLastReportedArmState() == FlightStatus.ArmState.ARMED);
        if (!armed || r.bars() > 1) return null;
        String mode = status.getFlightMode();
        if (mode != null) for (String m : HOLD_LIKE) if (mode.equals(m)) return null;
        return r.linkLost() ? "LINK LOST - FLIP TO POS HOLD NOW" : "SIGNAL POOR - SWITCH TO POS HOLD";
    }

    private static final String AGE_STYLE = "-fx-font-weight: bold; -fx-font-size: 14px; "
            + "-fx-effect: dropshadow(gaussian, black, 2, 1.0, 1, 1); -fx-text-fill: ";

    /** Text and colour for how old the telemetry on screen is. */
    private static String[] generateTelemetryAgeLabel() {
        long age = FlightConfigService.getInstance().getFlightStatus().getTelemetryAgeMs();
        if (age < 0) return new String[]{"NO TELEMETRY YET", "#FFD700"};
        if (age > FlightStatus.TELEMETRY_STALE_MS) {
            return new String[]{String.format(Locale.US, "TELEMETRY LOST %.1fs - values below are old", age / 1000.0), "#FF4444"};
        }
        return new String[]{"TLM " + age + "ms", age > 500 ? "#FFD700" : "#DDDDDD"};
    }

    /** The centre warning for stale or missing video, or "" when video is fresh. */
    private static String generateVideoStaleLabel() {
        long age = HealthMonitor.getVideoFrameAgeMs();
        if (age < 0) return "NO VIDEO YET";
        if (age > VIDEO_STALE_MS) return String.format(Locale.US, "VIDEO STALE %.1fs", age / 1000.0);
        return "";
    }

    private static String generateGPSLabel() {
        return "    " + FlightConfigService.getInstance().getFlightStatus().getSatellites() + "\n" +
                "Lat " + String.format(Locale.US, "%,.8f", FlightConfigService.getInstance().getFlightStatus().getLatitude()) + "\n" +
                "Lon " + String.format(Locale.US, "%,.8f", FlightConfigService.getInstance().getFlightStatus().getLongitude());
    }

    private static String generateAltitudeLabel() {
        return "Alt: " + FlightConfigService.getInstance().getFlightStatus().getAltitude() + "m";
    }

    private static String generateGroundSpeedLabel() {
        double ms = FlightConfigService.getInstance().getFlightStatus().getGroundSpeed();
        double kmh = ms * 3.6;
        return "Speed: " + String.format(Locale.US, "%,.2fm/s  (%,.0fkm/h)", ms, kmh);
    }

    private static String generateHomeLabel() {
        // Home = where the aircraft armed (HomeTracker), else a map point of type "H". The direction is the
        // "H" on the compass tape above; this line is the distance only.
        HomeTracker.update();
        boolean known = HomeTracker.hasHome() || GamepadHelper.getHomePoint().isPresent();
        FlightStatus st = FlightConfigService.getInstance().getFlightStatus();
        if (!known) return "HOME: --";
        if (st.getLatitude() == 0 && st.getLongitude() == 0) return "HOME: -- (no GPS)";
        long distM = GamepadHelper.getHomeDistanceMeters();
        String d = distM >= 1000 ? String.format(Locale.US, "%.2f km", distM / 1000.0) : distM + " m";
        return "HOME: " + d + (HomeTracker.headingTrusted() ? "" : "  (no heading yet)");
    }

    private static String generatePitchRollLabel() {
        return String.format(Locale.US, "Pitch %,.2f°", FlightConfigService.getInstance().getFlightStatus().getPitch()) + "\n" +
                String.format(Locale.US, "Roll  %,.2f°", FlightConfigService.getInstance().getFlightStatus().getRoll()) + "\n" +
                String.format(Locale.US, "Yaw   %,.2f°", FlightConfigService.getInstance().getFlightStatus().getYaw());
    }

    private static String generateDateTimeLabel() {
        return LocalDateTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss"));
    }

    private static String generateDistanceIcons() {
        return FlightConfigService.getInstance().getFlightConfig().getMapPoints().stream()
                .sorted(Comparator.comparing(GamepadHelper::getPointDistance))
                .map(point -> (point.isHome()) ? "\uE88A\n" : "\uE55D\n")
                .collect(Collectors.joining());
    }

    private static String generateDistanceLabel() {
        return FlightConfigService.getInstance().getFlightConfig().getMapPoints().stream()
                .sorted(Comparator.comparing(GamepadHelper::getPointDistance))
                .map(point -> String.format(Locale.US, "   %dm\n", GamepadHelper.getPointDistance(point)))
                .collect(Collectors.joining());
    }

    private void init(ImageView view, BorderPane pane) {
        overlayPane = new AnchorPane();
        overlayPane.setPickOnBounds(false);

        dateTimeLabel = createLabel("16px");
        AnchorPane.setTopAnchor(dateTimeLabel, 10.0);
        AnchorPane.setLeftAnchor(dateTimeLabel, 10.0);

        armedStatusLabel = createLabel("-fx-font-weight: bold; -fx-font-size: 18px; -fx-text-fill: #FF4444;");
        AnchorPane.setTopAnchor(armedStatusLabel, 35.0);
        AnchorPane.setLeftAnchor(armedStatusLabel, 10.0);

        flightModeLabel = createLabel("18px");
        AnchorPane.setTopAnchor(flightModeLabel, 60.0);
        AnchorPane.setLeftAnchor(flightModeLabel, 10.0);

        telemetryAgeLabel = createLabel(AGE_STYLE + "#DDDDDD;");
        AnchorPane.setTopAnchor(telemetryAgeLabel, 85.0);
        AnchorPane.setLeftAnchor(telemetryAgeLabel, 10.0);

        videoStaleLabel = createLabel("-fx-font-weight: bold; -fx-font-size: 34px; -fx-text-fill: #FF4444; "
                + "-fx-effect: dropshadow(gaussian, black, 3, 1.0, 1, 1);");
        AnchorPane.setTopAnchor(videoStaleLabel, 0.0);
        AnchorPane.setBottomAnchor(videoStaleLabel, 0.0);
        AnchorPane.setLeftAnchor(videoStaleLabel, 0.0);
        AnchorPane.setRightAnchor(videoStaleLabel, 0.0);
        videoStaleLabel.setAlignment(javafx.geometry.Pos.CENTER);
        videoStaleLabel.setMouseTransparent(true);

        modeBannerLabel = new Label();
        modeBannerBox = new javafx.scene.layout.HBox(modeBannerLabel);
        modeBannerBox.setAlignment(javafx.geometry.Pos.CENTER);
        modeBannerBox.setMouseTransparent(true);
        AnchorPane.setTopAnchor(modeBannerBox, 90.0);
        AnchorPane.setLeftAnchor(modeBannerBox, 0.0);
        AnchorPane.setRightAnchor(modeBannerBox, 0.0);

        signalBox = new javafx.scene.layout.HBox(3);
        signalBox.setAlignment(javafx.geometry.Pos.BOTTOM_LEFT);
        signalBox.setMouseTransparent(true);
        for (int i = 0; i < 4; i++) {
            signalBars[i] = new javafx.scene.shape.Rectangle(7, 6 + 5 * i);
            signalBars[i].setStroke(javafx.scene.paint.Color.BLACK);
            signalBars[i].setStrokeWidth(1);
            signalBox.getChildren().add(signalBars[i]);
        }
        signalLabel = createLabel(AGE_STYLE + "#DDDDDD;");
        signalLabel.setPadding(new javafx.geometry.Insets(0, 0, 0, 6));
        signalBox.getChildren().add(signalLabel);
        AnchorPane.setTopAnchor(signalBox, 108.0);
        AnchorPane.setLeftAnchor(signalBox, 10.0);
        signalDetailLabel = createLabel("-fx-font-size: 11px; -fx-text-fill: #EEEEEE; "
                + "-fx-effect: dropshadow(gaussian, black, 2, 1.0, 1, 1);");
        AnchorPane.setTopAnchor(signalDetailLabel, 136.0);
        AnchorPane.setLeftAnchor(signalDetailLabel, 10.0);
        signalPromptLabel = new Label();
        javafx.scene.layout.HBox promptBox = new javafx.scene.layout.HBox(signalPromptLabel);
        promptBox.setAlignment(javafx.geometry.Pos.CENTER);
        promptBox.setMouseTransparent(true);
        AnchorPane.setTopAnchor(promptBox, 140.0);
        AnchorPane.setLeftAnchor(promptBox, 0.0);
        AnchorPane.setRightAnchor(promptBox, 0.0);
        rescueLabel = new Label();
        rescueMessageLabel = createLabel("-fx-font-size: 14px; -fx-font-weight: bold; -fx-text-fill: #FFD700; "
                + "-fx-effect: dropshadow(gaussian, black, 2, 1.0, 1, 1);");
        javafx.scene.layout.VBox rescueBox = new javafx.scene.layout.VBox(4, rescueLabel, rescueMessageLabel);
        rescueBox.setAlignment(javafx.geometry.Pos.CENTER);
        rescueBox.setMouseTransparent(true);
        AnchorPane.setTopAnchor(rescueBox, 190.0);
        AnchorPane.setLeftAnchor(rescueBox, 0.0);
        AnchorPane.setRightAnchor(rescueBox, 0.0);
        overlayPane.getChildren().addAll(signalBox, signalDetailLabel, promptBox, rescueBox);

        pitchLabel = createLabel("");
        AnchorPane.setBottomAnchor(pitchLabel, 10.0);
        AnchorPane.setLeftAnchor(pitchLabel, 10.0);

        batteryLabel = createLabel("-fx-font-family: 'Monospaced'; -fx-font-weight: bold; -fx-font-size: 16px; -fx-padding: 4 10 10 10; -fx-text-fill: white;");
        cellLabel = createLabel(CELL_STYLE + "white;");
        chargeLabel = createLabel(CHARGE_STYLE + "white;");
        javafx.scene.layout.VBox batteryBox = new javafx.scene.layout.VBox(cellLabel, chargeLabel, batteryLabel);
        batteryBox.setMouseTransparent(true);
        AnchorPane.setTopAnchor(batteryBox, 6.0);
        AnchorPane.setRightAnchor(batteryBox, 10.0);

        gpsLabel = createLabel("");
        AnchorPane.setBottomAnchor(gpsLabel, 10.0);
        AnchorPane.setRightAnchor(gpsLabel, 10.0);
        
        Label gpsIcon = new Label("\uEB3A                 \n\n\n\n\n");
        gpsIcon.getStyleClass().add("icon");
        AnchorPane.setBottomAnchor(gpsIcon, 10.0);
        AnchorPane.setRightAnchor(gpsIcon, 10.0);

        compassDirectionLabel = createLabel("");
        compassTargetIcon = createLabel("");
        
        AnchorPane.setTopAnchor(compassDirectionLabel, 10.0);
        AnchorPane.setLeftAnchor(compassDirectionLabel, 0.0);
        AnchorPane.setRightAnchor(compassDirectionLabel, 0.0);
        compassDirectionLabel.setAlignment(javafx.geometry.Pos.CENTER);
        
        AnchorPane.setTopAnchor(compassTargetIcon, 10.0);
        AnchorPane.setLeftAnchor(compassTargetIcon, 0.0);
        AnchorPane.setRightAnchor(compassTargetIcon, 0.0);
        compassTargetIcon.setAlignment(javafx.geometry.Pos.CENTER);

        // Home distance + bearing arrow (relative to current yaw)
        homeLabel = createLabel("18px");
        AnchorPane.setTopAnchor(homeLabel, 55.0);
        AnchorPane.setLeftAnchor(homeLabel, 0.0);
        AnchorPane.setRightAnchor(homeLabel, 0.0);
        homeLabel.setAlignment(javafx.geometry.Pos.CENTER);

        groundSpeedLabel = createLabel("");
        AnchorPane.setBottomAnchor(groundSpeedLabel, 10.0);
        AnchorPane.setLeftAnchor(groundSpeedLabel, 0.0);
        AnchorPane.setRightAnchor(groundSpeedLabel, 0.0);
        groundSpeedLabel.setAlignment(javafx.geometry.Pos.CENTER);

        altitudeLabel = createLabel("");
        AnchorPane.setRightAnchor(altitudeLabel, 10.0);
        AnchorPane.setTopAnchor(altitudeLabel, 0.0);
        AnchorPane.setBottomAnchor(altitudeLabel, 0.0);
        altitudeLabel.setAlignment(javafx.geometry.Pos.CENTER_RIGHT);

        distanceLabel = createLabel("");
        AnchorPane.setLeftAnchor(distanceLabel, 10.0);
        AnchorPane.setTopAnchor(distanceLabel, 0.0);
        AnchorPane.setBottomAnchor(distanceLabel, 0.0);
        distanceLabel.setAlignment(javafx.geometry.Pos.CENTER_LEFT);
        
        distanceIcon = new Label(""); distanceIcon.getStyleClass().add("icon");
        AnchorPane.setLeftAnchor(distanceIcon, 10.0);
        AnchorPane.setTopAnchor(distanceIcon, 0.0);
        AnchorPane.setBottomAnchor(distanceIcon, 0.0);
        distanceIcon.setAlignment(javafx.geometry.Pos.CENTER_LEFT);

        overlayPane.getChildren().addAll(
                videoStaleLabel, modeBannerBox, dateTimeLabel, armedStatusLabel, flightModeLabel, telemetryAgeLabel,
                pitchLabel, batteryBox, gpsLabel, gpsIcon,
                compassDirectionLabel, compassTargetIcon, groundSpeedLabel,
                homeLabel, altitudeLabel, distanceLabel, distanceIcon
        );

        StackPane rootStack = new StackPane();
        
        rootStack.getChildren().addAll(view, overlayPane);
    
        view.fitWidthProperty().bind(pane.widthProperty());
        view.fitHeightProperty().bind(pane.heightProperty());
        
        overlayPane.prefWidthProperty().bind(pane.widthProperty());
        overlayPane.prefHeightProperty().bind(pane.heightProperty());

        pane.setCenter(rootStack);
    }
    
    private Label createLabel(String style) {
        Label l = new Label();
        l.getStyleClass().add("label");
        if (style.contains(":")) {
            l.setStyle(style);
        } else if (!style.isEmpty()){
            l.setStyle("-fx-font-size: " + style + ";");
        }
        return l;
    }

    private void refreshOSD() {
        while (running) {
            Platform.runLater(() -> {
                if (!running) return;

                dateTimeLabel.setText(generateDateTimeLabel());

                String[] armed = generateArmedLabel();
                armedStatusLabel.setText(armed[0]);
                armedStatusLabel.setStyle(ARM_STYLE + armed[1] + ";");

                flightModeLabel.setText(generateFlightModeLabel());

                String[] banner = generateModeBanner();
                modeBannerBox.setVisible(banner != null);
                if (banner != null) {
                    modeBannerLabel.setText(banner[0]);
                    modeBannerLabel.setStyle(BANNER_STYLE + banner[1] + "; -fx-background-color: " + banner[2] + ";");
                }

                String videoWarning = generateVideoStaleLabel();
                videoStaleLabel.setText(videoWarning);
                boolean dim = !videoWarning.isEmpty();
                if (dim != videoDimmed && view != null) {
                    view.setEffect(dim ? staleVideoEffect : null);
                    videoDimmed = dim;
                }

                com.quadrofleet.helper.LinkQuality.Reading sig = com.quadrofleet.helper.LinkQuality.read();
                javafx.scene.paint.Color on = javafx.scene.paint.Color.web(sig.colour());
                javafx.scene.paint.Color off = javafx.scene.paint.Color.rgb(255, 255, 255, 0.25);
                for (int i = 0; i < 4; i++) signalBars[i].setFill(i < sig.bars() ? on : off);
                signalLabel.setText(sig.label());
                signalLabel.setStyle(AGE_STYLE + sig.colour() + ";");
                signalDetailLabel.setText(sig.detail());
                String prompt = generateSignalPrompt(sig);
                signalPromptLabel.setVisible(prompt != null);
                if (prompt != null) {
                    boolean bright = (promptBlink++ / 6) % 2 == 0;     // blinks at about 1.7 Hz
                    signalPromptLabel.setText(prompt);
                    signalPromptLabel.setStyle(BANNER_STYLE + "white; -fx-background-color: "
                            + (bright ? "#D01C1C" : "#7A0E0E") + ";");
                }

                RescueService rescue = RescueService.getInstance();
                String rb = rescue.banner();
                rescueLabel.setVisible(rb != null);
                if (rb != null) {
                    rescueLabel.setText(rb);
                    rescueLabel.setStyle("-fx-font-weight: bold; -fx-font-size: 18px; -fx-padding: 4 14 4 14; "
                            + "-fx-background-radius: 6; -fx-text-fill: black; -fx-background-color: #FFB300;");
                }
                rescueMessageLabel.setText(rescue.recentMessage());

                String[] tlm = generateTelemetryAgeLabel();
                telemetryAgeLabel.setText(tlm[0]);
                telemetryAgeLabel.setStyle(AGE_STYLE + tlm[1] + ";");
                pitchLabel.setText(generatePitchRollLabel());
                groundSpeedLabel.setText(generateGroundSpeedLabel());
                altitudeLabel.setText(generateAltitudeLabel());
                gpsLabel.setText(generateGPSLabel());
                distanceLabel.setText(generateDistanceLabel());
                distanceIcon.setText(generateDistanceIcons());
                compassDirectionLabel.setText(generateCompassDirectionLabel());
                compassTargetIcon.setText(generateCompassTargetIcons());
                homeLabel.setText(generateHomeLabel());
                com.quadrofleet.battery.BatteryMonitor battery = com.quadrofleet.battery.BatteryService.getInstance()
                        .poll(FlightConfigService.getInstance().getFlightStatus());
                cellLabel.setText(battery.cell().text());
                cellLabel.setStyle(CELL_STYLE + battery.cell().colour() + ";");
                String charge = battery.text();
                chargeLabel.setText(charge);
                chargeLabel.setVisible(!charge.isEmpty());
                chargeLabel.setManaged(!charge.isEmpty());
                chargeLabel.setStyle(CHARGE_STYLE + battery.colour() + ";");
                batteryLabel.setText(generateBatteryGSMInfo(battery));
            });

            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                running = false;
            }
        }
    }

    public void start() {
        if (running) return;
        fontInit();
        init(view, pane);
        running = true;
        THREAD.start();
    }

    public void stop() {
        running = false;
        THREAD.interrupt();
        if (view != null) Platform.runLater(() -> view.setEffect(null));
        
        Platform.runLater(() -> {
            if (overlayPane != null) {
                overlayPane.getChildren().clear();
            }
            if (pane != null && pane.getCenter() instanceof StackPane) {
                 StackPane rootStack = (StackPane) pane.getCenter();
                 rootStack.getChildren().remove(overlayPane);
            }
        });
    }

    public ImageView getView() { return view; }
    public OSDService setView(ImageView view) { this.view = view; return this; }
    public BorderPane getPane() { return pane; }
    public OSDService setPane(BorderPane pane) { this.pane = pane; return this; }

    private void fontInit() {
        try (InputStream inputStream = getClass().getClassLoader().getResourceAsStream("MaterialIcons-Regular.ttf")) {
            if (inputStream != null) {
                Font font = Font.loadFont(inputStream, 20);
            }
        } catch (IOException e) {
            logger.warning("Error loading font.");
        }
    }
}