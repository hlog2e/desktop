package com.example.ahakey.ble;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.prefs.Preferences;

/** Where the last connected keyboard is remembered. */
public interface SavedKeyboardStore {
    Optional<SavedKeyboard> load();

    void save(SavedKeyboard keyboard);

    /** Keeps the keyboard in memory only (tests and previews). */
    static SavedKeyboardStore inMemory() {
        AtomicReference<SavedKeyboard> slot = new AtomicReference<>();
        return new SavedKeyboardStore() {
            @Override public Optional<SavedKeyboard> load() { return Optional.ofNullable(slot.get()); }
            @Override public void save(SavedKeyboard keyboard) { slot.set(keyboard); }
        };
    }

    /** Stores the keyboard in the user's Java preferences ({@code com/example/ahakey/ble}). */
    static SavedKeyboardStore preferences() {
        return new SavedKeyboardStore() {
            private Preferences node() {
                return Preferences.userRoot().node("com/example/ahakey/ble");
            }

            @Override public Optional<SavedKeyboard> load() {
                Preferences node = node();
                SavedKeyboard keyboard = new SavedKeyboard(node.get("address", ""),
                    node.get("name", ""), node.getLong("lastConnected", 0));
                return keyboard.isValid() ? Optional.of(keyboard) : Optional.empty();
            }

            @Override public void save(SavedKeyboard keyboard) {
                if (keyboard == null || !keyboard.isValid()) return;
                Preferences node = node();
                node.put("address", keyboard.address());
                node.put("name", keyboard.name());
                node.putLong("lastConnected", keyboard.lastConnectedMillis());
                try {
                    node.flush();
                } catch (Exception ignored) {
                    // Losing the hint only costs one scan on the next start.
                }
            }
        };
    }

    /**
     * Reads the keyboard the old TCP driver remembered
     * ({@code config_server.json} next to {@code BLE_tcp_driver.exe}).
     */
    static Optional<SavedKeyboard> readLegacyDriverConfig(Path configFile) {
        try {
            if (configFile == null || !Files.isRegularFile(configFile)) return Optional.empty();
            JsonNode root = new ObjectMapper().readTree(Files.readString(configFile));
            SavedKeyboard keyboard = new SavedKeyboard(root.path("BleMac").asText(""),
                root.path("BleName").asText(""), 0);
            return keyboard.isValid() ? Optional.of(keyboard) : Optional.empty();
        } catch (Exception unreadable) {
            return Optional.empty();
        }
    }
}
