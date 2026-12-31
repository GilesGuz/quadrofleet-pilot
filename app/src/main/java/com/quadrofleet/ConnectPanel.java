package com.quadrofleet;

import com.quadrofleet.battery.BatteryService;
import com.quadrofleet.battery.Chemistry;
import com.quadrofleet.battery.DroneProfile;
import com.quadrofleet.battery.DroneStore;
import com.quadrofleet.battery.PackUse;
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
import javafx.util.StringConverter;

import java.util.function.Consumer;

/** The screen before connecting: pick a drone and connect. Its address and pack are behind EDIT. */
final class ConnectPanel extends VBox {

    private static final String AUTO = "auto";
    private static final String FIELD = "-fx-control-inner-background: #0d1a2a; -fx-text-fill: #ADD8E6; -fx-prompt-text-fill: #607d8b; "
            + "-fx-border-color: #00BFFF; -fx-border-width: 1; -fx-border-radius: 5; -fx-font-size: 14px; -fx-padding: 6px;";
    private static final String COMBO = "-fx-base: #0d1a2a; -fx-control-inner-background: #0d1a2a; -fx-text-fill: #ADD8E6; "
            + "-fx-border-color: #00BFFF; -fx-border-width: 1; -fx-border-radius: 5; -fx-font-size: 14px;";
    private static final String CAPTION = "-fx-text-fill: #ADD8E6; -fx-font-size: 12px;";

    private final BatteryService battery = BatteryService.getInstance();
    private final DroneStore store = battery.store();
    private final Consumer<String> onConnect;

    private final ComboBox<String> name = new ComboBox<>();
    private final TextField ip = new TextField();
    private final TextField packSize = new TextField();
    private final ComboBox<Chemistry> chemistry = new ComboBox<>();
    private final ComboBox<String> cells = new ComboBox<>();
    private final ComboBox<PackUse> packs = new ComboBox<>();
    private final TextField charged = new TextField();
    private final VBox chargeBox = new VBox(6);
    private final Label message = new Label();
    private final Label summary = new Label();
    private final VBox details = new VBox(10);
    private boolean shownSaved;
    private final Button edit = small("EDIT", "#ADD8E6");

    ConnectPanel(Consumer<String> onConnect) {
        super(10);
        this.onConnect = onConnect;
        setAlignment(Pos.TOP_CENTER);
        setPadding(new Insets(20, 32, 16, 32));
        setMaxSize(520, Region.USE_PREF_SIZE);
        setStyle("-fx-background-color: linear-gradient(to bottom right, #1a2a3a, #0d1a2a); -fx-background-radius: 15; "
                + "-fx-border-color: #00BFFF; -fx-border-width: 2; -fx-border-radius: 15; "
                + "-fx-effect: dropshadow(gaussian, rgba(0,191,255,0.4), 20, 0, 0, 0);");

        Label title = new Label("QUADROFLEET STATION - MODE 2 UDP");
        title.setStyle("-fx-text-fill: #00BFFF; -fx-font-size: 22px; -fx-font-weight: bold; "
                + "-fx-effect: dropshadow(gaussian, #00BFFF, 10, 0, 0, 0);");

        name.setEditable(true);
        name.setStyle(COMBO);
        name.setMaxWidth(Double.MAX_VALUE);
        name.getEditor().setPromptText("type a name for a new drone");
        name.setOnAction(e -> {
            DroneProfile d = store.find(typedName());
            if (d != null) {
                show(d);
                shownSaved = true;
            } else {                                       // a new drone: its details are needed once
                if (shownSaved) {                          // and it doesn't get the last one's pack
                    packSize.clear();
                    cells.setValue(AUTO);
                    message.setText("");
                }
                shownSaved = false;
                showDetails(true);
            }
        });
        edit.setOnAction(e -> showDetails(!details.isVisible()));
        Button remove = small("REMOVE THIS DRONE", "#ff8888");
        remove.setOnAction(e -> removeDrone());

        ip.setPromptText("e.g., 10.253.0.2");
        ip.setStyle(FIELD);
        packSize.setPromptText("e.g., 650");
        packSize.setStyle(FIELD);
        chemistry.getItems().setAll(Chemistry.values());
        chemistry.setStyle(COMBO);
        cells.getItems().add(AUTO);
        for (int i = 1; i <= 12; i++) cells.getItems().add(i + "S");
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

        HBox nameRow = row(captioned("DRONE", name), edit);
        summary.setStyle("-fx-text-fill: #8fb3c9; -fx-font-size: 12px;");
        HBox packRow = row(captioned("PACK SIZE (mAh)", packSize), captioned("BATTERY TYPE", chemistry), captioned("CELLS", cells));
        HBox.setHgrow(name, Priority.ALWAYS);
        details.setAlignment(Pos.CENTER);
        details.getChildren().addAll(captioned("DRONE IP ADDRESS", ip), packRow, video, remove);
        getChildren().addAll(title, nameRow, summary, details, connect, chargeBox, message);
        buildChargeBox();
        refresh();
    }

    private void buildChargeBox() {
        packs.setStyle(COMBO);
        packs.setMaxWidth(Double.MAX_VALUE);
        packs.setConverter(new StringConverter<>() {
            @Override
            public String toString(PackUse p) {
                if (p == null) return "";
                DroneProfile d = store.find(p.drone);
                return p.describe(d == null ? 1 : d.correction);
            }

            @Override
            public PackUse fromString(String s) {
                return null;
            }
        });
        charged.setPromptText("mAh the charger put back");
        charged.setStyle(FIELD);
        HBox.setHgrow(charged, Priority.ALWAYS);
        Button save = small("SAVE", "#44FF44");
        save.setOnAction(e -> saveCharge());
        HBox line = new HBox(8, charged, save);
        line.setAlignment(Pos.CENTER_LEFT);
        Label caption = new Label("AFTER CHARGING: which pack, and how much went back in? (makes the battery math more accurate)");
        caption.setStyle(CAPTION);
        caption.setWrapText(true);
        chargeBox.setStyle("-fx-border-color: #2c4a63 transparent transparent transparent; -fx-padding: 8 0 0 0;");
        chargeBox.getChildren().addAll(caption, packs, line);
    }

    /** Fill in from the saved profiles; also after a flight. */
    void refresh() {
        name.getItems().setAll(store.drones.stream().map(d -> d.name).toList());
        DroneProfile d = store.find(store.lastUsed);
        if (d == null && !store.drones.isEmpty()) d = store.drones.get(0);
        boolean firstRun = d == null;
        if (d == null) {                                   // first run
            d = new DroneProfile();
            String configured = ConfigLoader.getInstance().getProperty("controller.stream.target.ip");
            d.ip = configured != null ? configured : "10.253.0.2";
        }
        name.setValue(d.name);
        show(d);
        shownSaved = !firstRun;
        if (firstRun) showDetails(true);
        name.setDisable(battery.simulated());
        message.setText("");
    }

    private void show(DroneProfile d) {
        ip.setText(d.ip);
        packSize.setText(d.packMah > 0 ? "" + d.packMah : "");
        chemistry.setValue(d.chemistry);
        cells.setValue(d.cells > 0 ? d.cells + "S" : AUTO);
        summary.setText((d.packMah > 0 ? d.packMah + " mAh " : "pack size not set, ") + d.chemistry
                + (d.cells > 0 ? " " + d.cells + "S" : "") + "   |   " + d.ip);
        showDetails(false);
        showPacks(d.name);
    }

    private void showDetails(boolean open) {
        details.setVisible(open);
        details.setManaged(open);
        summary.setVisible(!open);
        summary.setManaged(!open);
        edit.setText(open ? "CLOSE" : "EDIT");
        if (open) {                                        // one thing at a time, and it all has to fit
            chargeBox.setVisible(false);
            chargeBox.setManaged(false);
        } else {
            showPacks(typedName());
        }
    }

    private void showPacks(String drone) {
        packs.getItems().setAll(store.packsOf(drone));
        if (!packs.getItems().isEmpty()) packs.getSelectionModel().select(0);
        boolean any = !packs.getItems().isEmpty();
        chargeBox.setVisible(any);
        chargeBox.setManaged(any);
    }

    private String typedName() {
        String s = name.isEditable() ? name.getEditor().getText() : name.getValue();
        return s == null ? "" : s.trim();
    }

    private void connect() {
        // trimmed: a stray space made the station filter out every telemetry packet from the drone
        String address = ip.getText() == null ? "" : ip.getText().trim();
        if (address.isEmpty()) {
            showDetails(true);
            message.setText("Enter the drone's IP address.");
            return;
        }
        String n = typedName().isEmpty() ? "My drone" : typedName();
        String digits = packSize.getText() == null ? "" : packSize.getText().replaceAll("(?i)\\s|,|mah", "");
        int mah = 0;
        if (!digits.isEmpty()) {
            try {
                mah = Integer.parseInt(digits);
            } catch (NumberFormatException e) {
                mah = -1;
            }
            if (mah < 50 || mah > 100_000) {
                showDetails(true);
                message.setText("Pack size should be a number of mAh, like 650. Leave it empty to see volts only.");
                return;
            }
        }
        DroneProfile d = store.find(n);
        if (d == null) {
            d = new DroneProfile();
            d.name = n;
            store.drones.add(d);
        }
        d.ip = address;
        d.packMah = mah;
        d.chemistry = chemistry.getValue();
        d.cells = AUTO.equals(cells.getValue()) ? 0 : Integer.parseInt(cells.getValue().replace("S", ""));
        message.setText("");
        battery.begin(d);
        onConnect.accept(address);
    }

    private void saveCharge() {
        PackUse p = packs.getValue();
        DroneProfile d = p == null ? null : store.find(p.drone);
        if (d == null) return;
        int mah;
        try {
            mah = Integer.parseInt(charged.getText().replaceAll("(?i)\\s|,|mah", ""));
        } catch (NumberFormatException | NullPointerException e) {
            message.setText("Type the mAh your charger shows, like 420.");
            return;
        }
        String problem = d.learn(p, mah);
        if (problem != null) {
            message.setText(problem);
            return;
        }
        store.packs.remove(p);
        battery.save();
        charged.clear();
        showPacks(d.name);
        message.setText(String.format(java.util.Locale.US, "Saved. %s now counts %.0f%% of what telemetry says (from %d charge%s).",
                d.name, d.correction * 100, d.charges, d.charges == 1 ? "" : "s"));
    }

    private void removeDrone() {
        DroneProfile d = store.find(typedName());
        if (d == null || battery.simulated()) return;
        var ask = new javafx.scene.control.Alert(javafx.scene.control.Alert.AlertType.CONFIRMATION,
                "Forget \"" + d.name + "\" and what was learned about its battery?");
        ask.setHeaderText(null);
        if (ask.showAndWait().orElse(null) != javafx.scene.control.ButtonType.OK) return;
        store.drones.remove(d);
        store.packs.removeIf(p -> p.drone.equals(d.name));
        battery.save();
        refresh();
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

    private static Button small(String text, String colour) {
        Button b = new Button(text);
        b.setStyle("-fx-background-color: rgba(0,0,0,0.35); -fx-text-fill: " + colour + "; -fx-border-color: " + colour
                + "; -fx-border-radius: 5; -fx-background-radius: 5; -fx-font-size: 12px; -fx-font-weight: bold; -fx-cursor: hand; -fx-padding: 8 12 8 12;");
        b.setMinWidth(Region.USE_PREF_SIZE);
        return b;
    }
}
