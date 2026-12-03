package com.example.ahakey.view;

import com.example.ahakey.app.StudioController;
import com.example.ahakey.ble.LegacyDriverCheck;
import com.example.ahakey.util.LanguageManager;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.layout.HBox;
import javafx.scene.layout.VBox;
import javafx.stage.Modality;
import javafx.stage.Stage;
import javafx.stage.Window;

/**
 * The old {@code BLE_tcp_driver.exe} is running or starts at sign-in and
 * would hold the keyboard. Asks whether to stop it and remove its sign-in
 * entry. Closing the window counts as keeping it, so the app still tries to
 * connect. JavaFX thread only.
 */
public final class LegacyDriverDialog {
    private final StudioController controller;
    private final Window owner;
    private final LanguageManager language = LanguageManager.getInstance();

    private Stage stage;
    private final Label title = new Label();
    private final Label message = new Label();
    private final Button stop = new Button();
    private final Button keep = new Button();

    private LegacyDriverCheck.Found found;
    /** True once the user answered for the current {@link #found}; a second answer is ignored. */
    private boolean answered;

    public LegacyDriverDialog(StudioController controller, Window owner) {
        this.controller = controller;
        this.owner = owner;
    }

    public void show(LegacyDriverCheck.Found newFound) {
        if (newFound == null) return;
        if (stage == null) stage = build();
        found = newFound;
        answered = false;
        String heading = language.getString("legacy-driver.title");
        stage.setTitle(heading);
        title.setText(heading);
        message.setText(language.getString("legacy-driver.message"));
        stop.setText(language.getString("legacy-driver.stop"));
        keep.setText(language.getString("legacy-driver.keep"));
        stage.sizeToScene();
        if (stage.isShowing()) {
            stage.toFront();
        } else {
            stage.show();
        }
    }

    private Stage build() {
        Stage dialog = new Stage();
        dialog.initModality(Modality.WINDOW_MODAL);
        if (owner != null) dialog.initOwner(owner);

        title.setMaxWidth(Double.MAX_VALUE);
        message.setMaxWidth(Double.MAX_VALUE);
        title.getStyleClass().add("dialog-card-title");
        title.setWrapText(true);
        message.getStyleClass().add("dialog-text");
        message.setWrapText(true);
        VBox card = new VBox(8, title, message);
        card.getStyleClass().add("dialog-card");
        card.setPadding(new Insets(14));

        stop.getStyleClass().add("button-prominent");
        stop.setDefaultButton(true);
        stop.setOnAction(event -> answer(true));
        keep.setCancelButton(true);
        keep.setOnAction(event -> answer(false));
        // Closing with the window's X: keep the driver and still try to connect.
        dialog.setOnHidden(event -> answer(false));
        HBox buttons = new HBox(8, keep, stop);
        buttons.setAlignment(Pos.CENTER_RIGHT);

        VBox root = new VBox(12, card, buttons);
        root.setPadding(new Insets(14));
        root.setPrefWidth(500);
        Scene scene = new Scene(root);
        var css = LegacyDriverDialog.class.getResource("/style.css");
        if (css != null) scene.getStylesheets().add(css.toExternalForm());
        dialog.setScene(scene);
        return dialog;
    }

    private void answer(boolean stopDriver) {
        if (answered || found == null) return;
        answered = true;
        LegacyDriverCheck.Found decided = found;
        if (stage.isShowing()) stage.close();
        if (stopDriver) {
            controller.stopLegacyDriverAndConnect(decided);
        } else {
            controller.connectKeepingLegacyDriver();
        }
    }
}
