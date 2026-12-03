package com.example.ahakey.ble;

/**
 * One AhaKey keyboard seen during a scan, merged across sources.
 *
 * @param address          Bluetooth address, {@code AA:BB:CC:DD:EE:FF}
 * @param name             advertised or Windows name, may be empty
 * @param rssi             signal strength in dBm from the latest advertisement, or null
 * @param advertising      seen in an advertisement during this scan
 * @param paired           paired in Windows
 * @param systemConnected  Windows reports it connected (for example as a keyboard)
 * @param hasConfigService the advertisement listed service 0x7340
 */
public record KeyboardCandidate(
    String address,
    String name,
    Integer rssi,
    boolean advertising,
    boolean paired,
    boolean systemConnected,
    boolean hasConfigService
) {
    public KeyboardCandidate {
        address = address == null ? "" : address.trim().toUpperCase(java.util.Locale.ROOT);
        name = name == null ? "" : name.trim();
    }

    /** True when the keyboard answered the radio just now, not only from Windows records. */
    public boolean live() {
        return advertising || systemConnected;
    }

    public String displayName() {
        return name.isEmpty() ? "AhaKey [" + address + "]" : name;
    }

    /** Merges what another source said about the same address. */
    public KeyboardCandidate merge(KeyboardCandidate other) {
        if (other == null || !address.equals(other.address)) return this;
        return new KeyboardCandidate(
            address,
            !other.name.isEmpty() && (name.isEmpty() || other.advertising) ? other.name : name,
            other.rssi != null ? other.rssi : rssi,
            advertising || other.advertising,
            paired || other.paired,
            systemConnected || other.systemConnected,
            hasConfigService || other.hasConfigService);
    }

    public static boolean sameAddress(String a, String b) {
        return a != null && b != null && a.trim().equalsIgnoreCase(b.trim());
    }
}
