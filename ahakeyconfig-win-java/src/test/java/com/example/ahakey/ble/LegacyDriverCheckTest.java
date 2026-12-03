package com.example.ahakey.ble;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LegacyDriverCheckTest {
    @Test
    void recognizesOnlyTheOldDriverExecutable() {
        assertTrue(LegacyDriverCheck.isLegacyExecutable(Path.of("C:", "AhaKey", "ble-driver", "BLE_tcp_driver.exe")));
        assertTrue(LegacyDriverCheck.isLegacyExecutable(Path.of("ble_tcp_driver.EXE")));
        assertFalse(LegacyDriverCheck.isLegacyExecutable(Path.of("AhaKeyStudioKR.exe")));
        assertFalse(LegacyDriverCheck.isLegacyExecutable(Path.of("BLE_tcp_driver.exe.config")));
    }

    @Test
    void readsTheKeyboardTheOldDriverRemembered(@TempDir Path dir) throws Exception {
        Path exe = dir.resolve("BLE_tcp_driver.exe");
        Files.writeString(dir.resolve("config_server.json"),
            "{\"BleName\":\"AhaKey 685E\",\"BleMac\":\"DC:7F:68:5E:CA:18\",\"ServerPort\":9000}");
        var found = new LegacyDriverCheck.Found(List.of(), false, Optional.of(exe));
        SavedKeyboard keyboard = LegacyDriverCheck.savedKeyboard(found).orElseThrow();
        assertEquals("DC:7F:68:5E:CA:18", keyboard.address());
        assertEquals("AhaKey 685E", keyboard.name());
    }

    @Test
    void unreadableOrMissingConfigIsIgnored(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("config_server.json"), "{broken");
        assertTrue(SavedKeyboardStore.readLegacyDriverConfig(dir.resolve("config_server.json")).isEmpty());
        assertTrue(SavedKeyboardStore.readLegacyDriverConfig(dir.resolve("missing.json")).isEmpty());
        assertFalse(new LegacyDriverCheck.Found(List.of(), false, Optional.empty()).any());
        assertTrue(new LegacyDriverCheck.Found(List.of(), true, Optional.empty()).any());
    }
}
