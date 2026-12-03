package com.example.ahakey.view;

import com.example.ahakey.app.StudioController;
import com.example.ahakey.ble.KeyboardCandidate;
import com.example.ahakey.util.LanguageManager;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ListCell;
import javafx.scene.control.ListView;
import javafx.scene.input.MouseButton;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.stage.Modality;
import javafx.stage.Stage;
import javafx.stage.Window;

import java.util.ArrayList;
import java.util.List;

/**
 * Several AhaKey keyboards are in range: the user picks the one to connect.
 * One instance is reused; a new list replaces the one on screen. JavaFX
 * thread only.
 */
public final class KeyboardChooserDialog {
    /** At or above this RSSI (dBm) the signal is strong. */
    static final int STRONG_RSSI = -60;
    /** At or above this RSSI (dBm) the signal is medium; below it, weak. */
    static final int MEDIUM_RSSI = -75;

    private final StudioController controller;
    private final Window owner;
    private final LanguageManager language = LanguageManager.getInstance();
    private final ObservableList<KeyboardCandidate> items = FXCollections.observableArrayList();

    private Stage stage;
    private final Label title = new Label();
    private final Label message = new Label();
    private final ListView<KeyboardCandidate> list = new ListView<>(items);
    private final Button connect = new Button();
    private final Button close = new Button();

    public KeyboardChooserDialog(StudioController controller, Window owner) {
        this.controller = controller;
        this.owner = owner;
    }

    public void show(List<KeyboardCandidate> candidates) {
        if (candidates == null || candidates.isEmpty()) return;
        if (stage == null) stage = build();
        String selected = list.getSelectionModel().getSelectedItem() == null ? null
            : list.getSelectionModel().getSelectedItem().address();
        items.setAll(new ArrayList<>(candidates));
        selectAddressOrFirst(selected);

        String heading = language.getString("keyboard-chooser.title");
        stage.setTitle(heading);
        title.setText(heading);
        message.setText(language.getString("keyboard-chooser.message"));
        connect.setText(language.getString("keyboard-chooser.connect"));
        close.setText(language.getString("connection-problem.button.close"));
        list.refresh();
        if (stage.isShowing()) {
            stage.toFront();
        } else {
            stage.show();
        }
    }

    public void close() {
        if (stage != null) stage.close();
    }

    private void selectAddressOrFirst(String address) {
        for (int i = 0; i < items.size(); i++) {
            if (KeyboardCandidate.sameAddress(items.get(i).address(), address)) {
                list.getSelectionModel().select(i);
                return;
            }
        }
        list.getSelectionModel().select(0);
    }

    private Stage build() {
        Stage dialog = new Stage();
        dialog.initModality(Modality.WINDOW_MODAL);
        if (owner != null) dialog.initOwner(owner);
        dialog.setWidth(460);
        dialog.setHeight(380);

        title.setMaxWidth(Double.MAX_VALUE);
        message.setMaxWidth(Double.MAX_VALUE);
        title.getStyleClass().add("dialog-card-title");
        title.setWrapText(true);
        message.getStyleClass().add("dialog-text");
        message.setWrapText(true);
        VBox card = new VBox(8, title, message);
        card.getStyleClass().add("dialog-card");
        card.setPadding(new Insets(14));

        list.setCellFactory(view -> new CandidateCell());
        list.setOnMouseClicked(event -> {
            if (event.getButton() == MouseButton.PRIMARY && event.getClickCount() == 2) {
                connectSelected();
            }
        });

        connect.getStyleClass().add("button-prominent");
        connect.setDefaultButton(true);
        connect.disableProperty().bind(list.getSelectionModel().selectedItemProperty().isNull());
        connect.setOnAction(event -> connectSelected());
        close.setCancelButton(true);
        close.setOnAction(event -> dialog.close());
        HBox buttons = new HBox(8, close, connect);
        buttons.setAlignment(Pos.CENTER_RIGHT);

        VBox root = new VBox(12, card, list, buttons);
        root.setPadding(new Insets(14));
        VBox.setVgrow(list, Priority.ALWAYS);
        Scene scene = new Scene(root);
        var css = KeyboardChooserDialog.class.getResource("/style.css");
        if (css != null) scene.getStylesheets().add(css.toExternalForm());
        dialog.setScene(scene);
        return dialog;
    }

    private void connectSelected() {
        KeyboardCandidate selected = list.getSelectionModel().getSelectedItem();
        if (selected == null) return;
        stage.close();
        controller.connectToKeyboard(selected.address());
    }

    /** Signal level from RSSI in dBm, or null when unknown. */
    static Signal signal(Integer rssi) {
        if (rssi == null || rssi >= 0) return null;
        if (rssi >= STRONG_RSSI) return Signal.STRONG;
        return rssi >= MEDIUM_RSSI ? Signal.MEDIUM : Signal.WEAK;
    }

    enum Signal {
        STRONG("keyboard-chooser.signal-strong"),
        MEDIUM("keyboard-chooser.signal-medium"),
        WEAK("keyboard-chooser.signal-weak");

        final String key;

        Signal(String key) {
            this.key = key;
        }
    }

    /** Second line of a row: address, signal, and whether Windows has it connected. */
    private String facts(KeyboardCandidate candidate) {
        List<String> parts = new ArrayList<>();
        parts.add(candidate.address());
        Signal signal = signal(candidate.rssi());
        if (signal != null) parts.add(language.getString(signal.key));
        if (candidate.systemConnected()) parts.add(language.getString("keyboard-chooser.windows-connected"));
        return String.join("  ·  ", parts);
    }

    private final class CandidateCell extends ListCell<KeyboardCandidate> {
        private final Label name = new Label();
        private final Label detail = new Label();
        private final VBox box = new VBox(2, name, detail);

        CandidateCell() {
            name.setStyle("-fx-font-weight: bold;");
            detail.getStyleClass().add("hint-text");
            box.setPadding(new Insets(4, 2, 4, 2));
        }

        @Override
        protected void updateItem(KeyboardCandidate item, boolean empty) {
            super.updateItem(item, empty);
            if (empty || item == null) {
                setGraphic(null);
                setText(null);
                return;
            }
            name.setText(item.displayName());
            detail.setText(facts(item));
            setText(null);
            setGraphic(box);
        }
    }
}
