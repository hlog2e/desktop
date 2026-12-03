package com.example.ahakey.view;

import com.example.ahakey.app.StudioController;
import com.example.ahakey.ble.ConnectionProblem;
import com.example.ahakey.ble.KeyboardCandidate;
import com.example.ahakey.ble.LegacyDriverCheck;
import javafx.application.Platform;
import javafx.stage.Window;

import java.util.List;

/**
 * The windows the controller opens when the keyboard cannot be connected.
 * Owns one problem window, one keyboard chooser and one old-driver question,
 * each reused so a new event updates the open window instead of stacking a
 * second one. Every call runs on the JavaFX thread.
 */
public final class ConnectionProblemPresenter implements StudioController.ConnectionUi {
    private final StudioController controller;
    private final ConnectionProblemDialog problemDialog;
    private final KeyboardChooserDialog chooserDialog;
    private final LegacyDriverDialog legacyDialog;

    public ConnectionProblemPresenter(StudioController controller, Window owner) {
        this.controller = controller;
        this.problemDialog = new ConnectionProblemDialog(controller, owner);
        this.chooserDialog = new KeyboardChooserDialog(controller, owner);
        this.legacyDialog = new LegacyDriverDialog(controller, owner);
        // The keyboard connected (on its own or after a retry): the explanation is stale.
        controller.connectionProblemProperty().addListener((obs, previous, current) -> {
            if (current == null) {
                onFx(() -> {
                    problemDialog.close();
                    chooserDialog.close();
                });
            }
        });
    }

    @Override
    public void showProblem(ConnectionProblem problem) {
        onFx(() -> problemDialog.show(problem));
    }

    @Override
    public void showKeyboardChooser(List<KeyboardCandidate> candidates) {
        onFx(() -> chooserDialog.show(candidates));
    }

    @Override
    public void showLegacyDriver(LegacyDriverCheck.Found found) {
        onFx(() -> legacyDialog.show(found));
    }

    /** Opens the window for the current problem; false when there is none. */
    public boolean showCurrentProblem() {
        ConnectionProblem problem = controller.connectionProblemProperty().get();
        if (problem == null) return false;
        showProblem(problem);
        return true;
    }

    private static void onFx(Runnable action) {
        if (Platform.isFxApplicationThread()) {
            action.run();
        } else {
            Platform.runLater(action);
        }
    }
}
