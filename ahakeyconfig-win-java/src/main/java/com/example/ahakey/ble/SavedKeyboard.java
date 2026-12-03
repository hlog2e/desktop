package com.example.ahakey.ble;

/**
 * The keyboard this PC connected to last. Only a hint: the picker still
 * connects to the single AhaKey in range when the address changed.
 */
public record SavedKeyboard(String address, String name, long lastConnectedMillis) {
    public SavedKeyboard {
        address = address == null ? "" : address.trim().toUpperCase(java.util.Locale.ROOT);
        name = name == null ? "" : name.trim();
    }

    public boolean isValid() {
        return address.matches("[0-9A-F]{2}(:[0-9A-F]{2}){5}");
    }
}
