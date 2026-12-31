package com.quadrofleet;

import com.quadrofleet.battery.BatteryService;
import com.quadrofleet.battery.BatterySetup;
import com.quadrofleet.battery.Chemistry;
import com.quadrofleet.service.VideoRelayService;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Label;
import javafx.scene.control.TextField;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;

import java.util.function.Consumer;

/** The screen before connecting: the drone's address and what battery is on it. The last values are filled in. */
final class ConnectPanel extends VBox {

    private static final String AUTO = "auto";
    private static final String FIELD = "-fx-control-inner-background: #0d1a2a; -fx-text-fill: #ADD8E6; -fx-prompt-text-fill: #607d8b; "
            + "-fx-border-color: #00BFFF; -fx-border-width: 1; -fx-border-radius: 5; -fx-font-size: 14px; -fx-padding: 6px;";
    private static final String COMBO = "-fx-base: #0d1a2a; -fx-control-inner-background: #0d1a2a; -fx-text-fill: #ADD8E6; "
            + "-fx-border-color: #00BFFF; -fx-border-width: 1; -fx-border-radius: 5; -fx-font-size: 14px;";
    private static final String CAPTION = "-fx-text-fill: #ADD8E6; -fx-font-size: 12px;";

    private final BatteryService battery = BatteryService.getInstance();
    private final BatterySetup setup = battery.setup();
    private final Consumer<String> onConnect;

    private final TextField ip = new TextField();
    private final TextField packSize = new TextField();
    private final ComboBox<Chemistry> chemistry = new ComboBox<>();
    private final ComboBox<String> cells = new ComboBox<>();
    private final Label lastPack = new Label();
    private final Label message = new Label();

    ConnectPanel(Consumer<String> onConnect) {
        super(12);
        this.onConnect = onConnect;
        setAlignment(Pos.TOP_CENTER);
        setPadding(new Insets(24, 32, 20, 32));
        setMaxSize(520, Region.USE_PREF_SIZE);
        setStyle("-fx-background-color: linear-gradient(to bottom right, #1a2a3a, #0d1a2a); -fx-background-radius: 15; "
                + "-fx-border-color: #00BFFF; -fx-border-width: 2; -fx-border-radius: 15; "
                + "-fx-effect: dropshadow(gaussian, rgba(0,191,255,0.4), 20, 0, 0, 0);");

        Label title = new Label("QUADROFLEET STATION - MODE 2 UDP");
        title.setStyle("-fx-text-fill: #00BFFF; -fx-font-size: 22px; -fx-font-weight: bold; "
                + "-fx-effect: dropshadow(gaussian, #00BFFF, 10, 0, 0, 0);");

        ip.setPromptText("e.g., 10.253.0.2");
        ip.setStyle(FIELD);
        packSize.setPromptText("e.g., 650");
        packSize.setStyle(FIELD);
        packSize.setOnAction(e -> connect());
        chemistry.getItems().setAll(Chemistry.values());
        chemistry.setStyle(COMBO);
        cells.getItems().add(AUTO);
        for (int i = 1; i <= 14; i++) cells.getItems().add(i + "S");
        cells.setStyle(COMBO);

        Button connect = new Button("CONNECT");
        connect.setStyle("-fx-background-color: linear-gradient(to right, #00BFFF, #007ACC); -fx-text-fill: white; "
                + "-fx-font-size: 16px; -fx-font-weight: bold; -fx-background-radius: 8; -fx-padding: 9px 30px; -fx-cursor: hand; "
                + "-fx-effect: dropshadow(gaussian, rgba(0,191,255,0.5), 15, 0, 0, 0);");
        connect.setPrefWidth(220);
        connect.setOnAction(e -> connect());

        message.setStyle("-fx-text-fill: #FFD54F; -fx-font-size: 12px;");
        message.setWrapText(true);

        Label video = new Label("VIDEO: UDP port " + VideoRelayService.INTERNAL_PORT + " (fixed)");
        video.setStyle("-fx-text-fill: #607d8b; -fx-font-size: 12px;");

        lastPack.setStyle("-fx-text-fill: #8fb3c9; -fx-font-size: 12px;");

        HBox packRow = row(captioned("RATED mAh", packSize), captioned("BATTERY TYPE", chemistry), captioned("CELLS", cells));
        getChildren().addAll(title, captioned("DRONE IP ADDRESS", ip), packRow, video, connect, lastPack, message);
        refresh();
    }

    /** Fill in the last values; also after a flight. */
    void refresh() {
        String address = setup.ip;
        if (address.isEmpty()) {
            String configured = ConfigLoader.getInstance().getProperty("controller.stream.target.ip");
            address = configured != null ? configured : "10.253.0.2";
        }
        ip.setText(address);
        packSize.setText(setup.packMah > 0 ? "" + setup.packMah : "");
        chemistry.setValue(setup.chemistry);
        cells.setValue(setup.cells > 0 ? setup.cells + "S" : AUTO);
        lastPack.setText("Last battery: " + setup.lastPack);
        show(lastPack, !setup.lastPack.isEmpty());
        say("");
    }

    private void say(String text) {
        message.setText(text);
        show(message, !text.isEmpty());
    }

    private static void show(Node n, boolean visible) {
        n.setVisible(visible);
        n.setManaged(visible);
    }

    private void connect() {
        // trimmed: a stray space made the station filter out every telemetry packet from the drone
        String address = ip.getText() == null ? "" : ip.getText().trim();
        if (address.isEmpty()) {
            say("Enter the drone's IP address.");
            return;
        }
        String digits = packSize.getText() == null ? "" : packSize.getText().replaceAll("(?i)\\s|,|mah", "");
        int mah = 0;
        if (!digits.isEmpty()) {
            try {
                mah = Integer.parseInt(digits);
            } catch (NumberFormatException e) {
                mah = -1;
            }
            if (mah < 50 || mah > 100_000) {
                say("Rated mAh should be a number like 650. Leave it empty to see volts only.");
                return;
            }
        }
        int count = AUTO.equals(cells.getValue()) ? 0 : Integer.parseInt(cells.getValue().replace("S", ""));
        if (count == 0 && chemistry.getValue() == Chemistry.LIION) {
            say("Pick the number of cells for Li-ion: a low 6S pack has the same voltage as a full 5S.");
            return;
        }
        setup.ip = address;
        setup.packMah = mah;
        setup.chemistry = chemistry.getValue();
        setup.cells = count;
        say("");
        battery.begin();
        onConnect.accept(address);
    }

    private static VBox captioned(String text, Region field) {
        Label l = new Label(text);
        l.setStyle(CAPTION);
        field.setMaxWidth(Double.MAX_VALUE);
        VBox v = new VBox(4, l, field);
        HBox.setHgrow(v, Priority.ALWAYS);
        return v;
    }

    private static HBox row(Node... nodes) {
        HBox h = new HBox(10, nodes);
        h.setAlignment(Pos.BOTTOM_LEFT);
        return h;
    }
}
