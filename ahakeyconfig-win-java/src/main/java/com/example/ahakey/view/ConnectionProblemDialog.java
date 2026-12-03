package com.example.ahakey.view;

import com.example.ahakey.app.StudioController;
import com.example.ahakey.ble.ConnectionProblem;
import com.example.ahakey.diagnostics.ConnectionLog;
import com.example.ahakey.update.AppVersion;
import com.example.ahakey.util.LanguageManager;
import javafx.animation.PauseTransition;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.TextArea;
import javafx.scene.control.TitledPane;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.VBox;
import javafx.stage.Modality;
import javafx.stage.Stage;
import javafx.stage.Window;
import javafx.util.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

/**
 * Explains one {@link ConnectionProblem}: what happened, what to check, and
 * the technical facts a tester can copy into a message. One instance is
 * reused; {@link #show(ConnectionProblem)} replaces the content when it is
 * already open instead of opening a second window. JavaFX thread only.
 */
public final class ConnectionProblemDialog {
    private static final Logger logger = LoggerFactory.getLogger(ConnectionProblemDialog.class);
    private static final int LOG_LINES = 30;

    private final StudioController controller;
    private final Window owner;
    private final LanguageManager language = LanguageManager.getInstance();

    private Stage stage;
    private final Label title = new Label();
    private final Label cause = new Label();
    private final Label stepsHeading = new Label();
    private final VBox steps = new VBox(4);
    private final TitledPane detailsPane = new TitledPane();
    private final TextArea details = new TextArea();
    private final Label copied = new Label();
    private final Button retry = new Button();
    private final Button bluetoothSettings = new Button();
    private final Button openLog = new Button();
    private final Button close = new Button();
    private final Button copy = new Button();
    private final PauseTransition hideCopied = new PauseTransition(Duration.seconds(2));

    private ConnectionProblem problem;

    public ConnectionProblemDialog(StudioController controller, Window owner) {
        this.controller = controller;
        this.owner = owner;
    }

    /** Shows the problem, or replaces the one already on screen. */
    public void show(ConnectionProblem newProblem) {
        if (newProblem == null) return;
        if (stage == null) stage = build();
        problem = newProblem;
        fill();
        if (stage.isShowing()) {
            stage.toFront();
        } else {
            stage.show();
        }
    }

    public boolean isShowing() {
        return stage != null && stage.isShowing();
    }

    public void close() {
        if (stage != null) stage.close();
    }

    private Stage build() {
        Stage dialog = new Stage();
        dialog.initModality(Modality.WINDOW_MODAL);
        if (owner != null) dialog.initOwner(owner);
        dialog.setMinWidth(480);

        for (Label label : List.of(title, cause, stepsHeading)) label.setMaxWidth(Double.MAX_VALUE);
        title.getStyleClass().add("dialog-card-title");
        title.setWrapText(true);
        cause.getStyleClass().add("dialog-text");
        cause.setWrapText(true);
        stepsHeading.getStyleClass().add("dialog-text");
        stepsHeading.setStyle("-fx-font-weight: bold;");
        VBox.setMargin(stepsHeading, new Insets(6, 0, 0, 0));

        VBox card = new VBox(8, title, cause, stepsHeading, steps);
        card.getStyleClass().add("dialog-card");
        card.setPadding(new Insets(14));

        details.setEditable(false);
        details.setWrapText(false);
        details.setPrefRowCount(12);
        details.setStyle("-fx-font-family: 'Consolas', 'Menlo', monospace; -fx-font-size: 11px;");
        copy.setOnAction(event -> copyDetails());
        copied.getStyleClass().add("hint-text");
        copied.setVisible(false);
        hideCopied.setOnFinished(event -> copied.setVisible(false));
        HBox copyRow = new HBox(8, copy, copied);
        copyRow.setAlignment(Pos.CENTER_LEFT);
        VBox detailsBox = new VBox(8, details, copyRow);
        VBox.setVgrow(details, Priority.ALWAYS);
        detailsPane.setContent(detailsBox);
        detailsPane.setExpanded(false);
        detailsPane.setAnimated(false);
        // The log keeps growing while the window is open: refresh on expand.
        detailsPane.expandedProperty().addListener((obs, was, expanded) -> {
            if (expanded) details.setText(detailsText());
            dialog.sizeToScene();
        });

        retry.getStyleClass().add("button-prominent");
        retry.setDefaultButton(true);
        retry.setOnAction(event -> {
            dialog.close();
            controller.userConnect();
        });
        bluetoothSettings.setOnAction(event -> openBluetoothSettings());
        openLog.setOnAction(event -> {
            // The problem window blocks the main window; close it first so the
            // log window (owned by the main window) can take input. The pill
            // reopens the problem.
            dialog.close();
            ConnectionLogWindow.show(owner);
        });
        close.setCancelButton(true);
        close.setOnAction(event -> dialog.close());
        Region spacer = new Region();
        HBox.setHgrow(spacer, Priority.ALWAYS);
        HBox buttons = new HBox(8, openLog, spacer, bluetoothSettings, close, retry);
        buttons.setAlignment(Pos.CENTER_RIGHT);

        VBox root = new VBox(12, card, detailsPane, buttons);
        root.setPadding(new Insets(14));
        // A fixed width lets the wrapped text decide the height in sizeToScene().
        root.setPrefWidth(560);
        Scene scene = new Scene(root);
        var css = ConnectionProblemDialog.class.getResource("/style.css");
        if (css != null) scene.getStylesheets().add(css.toExternalForm());
        dialog.setScene(scene);
        return dialog;
    }

    private void fill() {
        String key = "connection-problem." + problem.code().key();
        String heading = language.getString(key + ".title");
        stage.setTitle(heading);
        title.setText(heading);
        cause.setText(language.getString(key + ".cause"));
        stepsHeading.setText(language.getString("connection-problem.steps-heading"));
        steps.getChildren().clear();
        List<String> lines = steps(language.getString(key + ".steps"));
        for (int i = 0; i < lines.size(); i++) {
            Label step = new Label((i + 1) + ". " + lines.get(i));
            step.getStyleClass().add("dialog-text");
            step.setWrapText(true);
            step.setMaxWidth(Double.MAX_VALUE);
            steps.getChildren().add(step);
        }
        stepsHeading.setVisible(!lines.isEmpty());
        stepsHeading.setManaged(!lines.isEmpty());

        detailsPane.setText(language.getString("connection-problem.details"));
        details.setText(detailsText());
        copy.setText(language.getString("connection-problem.button.copy"));
        copied.setText(language.getString("connection-problem.copied"));
        copied.setVisible(false);

        retry.setText(language.getString("connection-problem.button.retry"));
        bluetoothSettings.setText(language.getString("connection-problem.button.bluetooth-settings"));
        boolean settings = problem.code().offersBluetoothSettings() && isWindows();
        bluetoothSettings.setVisible(settings);
        bluetoothSettings.setManaged(settings);
        openLog.setText(language.getString("connection-problem.button.open-log"));
        close.setText(language.getString("connection-problem.button.close"));
        stage.sizeToScene();
    }

    /** Steps from a catalog value: one per line, blank lines dropped. */
    static List<String> steps(String value) {
        List<String> result = new ArrayList<>();
        if (value == null) return result;
        for (String line : value.split("\\R")) {
            String trimmed = line.strip();
            if (!trimmed.isEmpty()) result.add(trimmed);
        }
        return result;
    }

    /** Everything a tester pastes into a message: explanation, facts, system and recent log. */
    private String detailsText() {
        String key = "connection-problem." + problem.code().key();
        StringBuilder text = new StringBuilder();
        text.append("AhaKey Studio ").append(AppVersion.current()).append('\n');
        text.append(language.getString(key + ".title")).append('\n');
        text.append(language.getString(key + ".cause")).append("\n\n");
        text.append("[problem]\n").append(problem.detailText());
        text.append("summary: ").append(problem.summary()).append('\n');
        text.append('\n').append("[system]\n");
        text.append("app_version: ").append(AppVersion.current()).append('\n');
        text.append("os: ").append(System.getProperty("os.name", "?"))
            .append(' ').append(System.getProperty("os.version", "?"))
            .append(" (").append(System.getProperty("os.arch", "?")).append(")\n");
        text.append("java: ").append(System.getProperty("java.version", "?")).append('\n');
        text.append("language: ").append(language.getCurrentLanguage()).append('\n');
        String status = ConnectionLog.statusSummary();
        if (status != null && !status.isBlank()) {
            text.append("status: ").append(status.replace("\r", "").replace("\n", " | ")).append('\n');
        }
        text.append('\n').append("[recent log]\n");
        List<ConnectionLog.Entry> recent = ConnectionLog.get().recent(LOG_LINES);
        if (recent.isEmpty()) {
            text.append("(empty)\n");
        } else {
            for (ConnectionLog.Entry entry : recent) {
                text.append(ConnectionLog.format(entry)).append('\n');
            }
        }
        return text.toString();
    }

    private void copyDetails() {
        String text = detailsText();
        details.setText(text);
        ClipboardContent content = new ClipboardContent();
        content.putString(text);
        Clipboard.getSystemClipboard().setContent(content);
        copied.setVisible(true);
        hideCopied.playFromStart();
    }

    private static void openBluetoothSettings() {
        if (!isWindows()) return;
        try {
            new ProcessBuilder("explorer.exe", "ms-settings:bluetooth").start();
        } catch (Exception failed) {
            logger.warn("Could not open Windows Bluetooth settings: {}", failed.getMessage());
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").startsWith("Windows");
    }
}
