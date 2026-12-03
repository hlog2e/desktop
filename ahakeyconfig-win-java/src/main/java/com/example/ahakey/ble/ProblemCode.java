package com.example.ahakey.ble;

/**
 * Why the keyboard is not connected. The first group comes from the native
 * Bluetooth module ({@code ahakey_ble.dll}, see {@code codes.rs}); the second
 * group is decided in Java. Each code has a user-facing explanation in
 * {@code messages_*.properties} under {@code connection-problem.<key>.*}.
 */
public enum ProblemCode {
    ADAPTER_MISSING("adapter-missing", true),
    RADIO_OFF("radio-off", true),
    NOT_FOUND("not-found", false),
    UNREACHABLE("unreachable", false),
    PAIRING_REQUIRED("pairing-required", true),
    CONFIG_SERVICE_MISSING("config-service-missing", false),
    CHARACTERISTIC_MISSING("characteristic-missing", false),
    NOTIFY_FAILED("notify-failed", false),
    GATT_REJECTED("gatt-rejected", false),
    NOT_LINKED("not-linked", false),
    TIMEOUT("timeout", false),
    CANCELLED("cancelled", false),
    INTERNAL("internal", false),

    NO_STATUS_RESPONSE("no-status-response", false),
    LINK_LOST("link-lost", false),
    MULTIPLE_KEYBOARDS("multiple-keyboards", false),
    LEGACY_DRIVER_RUNNING("legacy-driver-running", true),
    NATIVE_UNAVAILABLE("native-unavailable", true),
    PORT_9000_BUSY("port-9000-busy", false);

    private final String key;
    private final boolean needsUserAction;

    ProblemCode(String key, boolean needsUserAction) {
        this.key = key;
        this.needsUserAction = needsUserAction;
    }

    /** Message key fragment, e.g. {@code connection-problem.radio-off.title}. */
    public String key() {
        return key;
    }

    /**
     * True when nothing gets better until the user changes something outside
     * the app (turns Bluetooth on, re-pairs, closes the old driver). These are
     * shown even when nobody pressed Connect.
     */
    public boolean needsUserAction() {
        return needsUserAction;
    }

    /** True when the Windows Bluetooth settings page helps with this problem. */
    public boolean offersBluetoothSettings() {
        return this == RADIO_OFF || this == PAIRING_REQUIRED || this == CONFIG_SERVICE_MISSING
            || this == CHARACTERISTIC_MISSING || this == ADAPTER_MISSING;
    }

    /** Parses a code sent by the native module; unknown names become {@link #INTERNAL}. */
    public static ProblemCode fromNative(String name) {
        if (name == null) {
            return INTERNAL;
        }
        try {
            return ProblemCode.valueOf(name);
        } catch (IllegalArgumentException unknown) {
            return INTERNAL;
        }
    }
}
