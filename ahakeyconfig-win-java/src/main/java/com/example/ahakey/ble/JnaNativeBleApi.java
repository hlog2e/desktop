package com.example.ahakey.ble;

import com.sun.jna.Library;
import com.sun.jna.Native;
import com.sun.jna.NativeLibrary;
import com.sun.jna.Pointer;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Calls {@code ahakey_ble.dll} through JNA. One instance per link. */
public final class JnaNativeBleApi implements NativeBleApi {
    public static final String LIBRARY = "ahakey_ble";
    public static final String PATH_PROPERTY = "ahakey.ble.native.path";
    static final int EXPECTED_ABI = 1;
    private static final int ERR_INVALID_HANDLE = -1;
    private static final int ERR_CLOSED = -3;
    private static final int ERR_BUFFER_TOO_SMALL = -4;

    /** Signatures match {@code native/ahakey-ble/src/lib.rs}. */
    interface Lib extends Library {
        int ahk_ble_abi_version();
        Pointer ahk_ble_open();
        void ahk_ble_close(Pointer handle, int waitMs);
        void ahk_ble_free(Pointer handle);
        int ahk_ble_request(Pointer handle, String json);
        int ahk_ble_write(Pointer handle, int channel, byte[] data, int length, int timeoutMs,
                          byte[] out, int outCapacity);
        int ahk_ble_next_event(Pointer handle, byte[] buffer, int capacity, int timeoutMs);
    }

    private Lib lib;
    private volatile Pointer handle;
    private String loadError;
    /** Only the single event thread reads events, so one buffer is enough. */
    private final byte[] eventBuffer = new byte[256 * 1024];

    @Override
    public boolean open() {
        try {
            for (Path directory : searchDirectories()) {
                NativeLibrary.addSearchPath(LIBRARY, directory.toString());
            }
            lib = Native.load(LIBRARY, Lib.class,
                Map.of(Library.OPTION_STRING_ENCODING, StandardCharsets.UTF_8.name()));
            int abi = lib.ahk_ble_abi_version();
            if (abi != EXPECTED_ABI) {
                loadError = "ahakey_ble.dll ABI " + abi + ", expected " + EXPECTED_ABI;
                return false;
            }
            handle = lib.ahk_ble_open();
            if (handle == null) {
                loadError = "ahk_ble_open returned null";
                return false;
            }
            return true;
        } catch (Throwable failure) {
            loadError = failure.getClass().getSimpleName() + ": " + failure.getMessage();
            return false;
        }
    }

    @Override
    public String loadError() {
        return loadError;
    }

    @Override
    public int request(String json) {
        Pointer current = handle;
        return current == null ? ERR_CLOSED : lib.ahk_ble_request(current, json);
    }

    @Override
    public String write(int channel, byte[] data, int timeoutMs) {
        Pointer current = handle;
        if (current == null) {
            return "{\"ok\":false,\"code\":\"NOT_LINKED\",\"detail\":\"native link closed\"}";
        }
        byte[] out = new byte[4096];
        byte[] payload = data == null ? new byte[0] : data;
        int length = lib.ahk_ble_write(current, channel, payload, payload.length, timeoutMs, out, out.length);
        if (length < 0) {
            return "{\"ok\":false,\"code\":\"INTERNAL\",\"detail\":\"ahk_ble_write returned " + length + "\"}";
        }
        return new String(out, 0, length, StandardCharsets.UTF_8);
    }

    @Override
    public String nextEvent(int timeoutMs) {
        Pointer current = handle;
        if (current == null) {
            return CLOSED;
        }
        int length = lib.ahk_ble_next_event(current, eventBuffer, eventBuffer.length, timeoutMs);
        if (length > 0) {
            return new String(eventBuffer, 0, length, StandardCharsets.UTF_8);
        }
        if (length == ERR_CLOSED || length == ERR_INVALID_HANDLE) {
            return CLOSED;
        }
        if (length == ERR_BUFFER_TOO_SMALL) {
            return "{\"type\":\"log\",\"level\":\"warn\",\"message\":\"an event larger than 256 KB was skipped\"}";
        }
        return null;
    }

    @Override
    public void close() {
        Pointer current = handle;
        if (current != null) {
            lib.ahk_ble_close(current, 5000);
        }
    }

    @Override
    public void free() {
        Pointer current = handle;
        handle = null;
        if (current != null) {
            lib.ahk_ble_free(current);
        }
    }

    /**
     * Where {@code ahakey_ble.dll} may be: an explicit path, the installed app
     * ({@code app/native/win-x64}), or a development build of the Rust crate.
     */
    static List<Path> searchDirectories() {
        Set<Path> candidates = new LinkedHashSet<>();
        addConfigured(candidates, System.getProperty(PATH_PROPERTY));
        addConfigured(candidates, System.getenv("AHAKEY_BLE_NATIVE_PATH"));
        Path codeDir = codeDirectory();
        if (codeDir != null) {
            candidates.add(codeDir.resolve("native").resolve("win-x64"));
            candidates.add(codeDir);
            Path parent = codeDir.getParent();
            if (parent != null) {
                candidates.add(parent.resolve("native").resolve("win-x64"));
                candidates.add(parent.resolve("app").resolve("native").resolve("win-x64"));
            }
        }
        Path workingDir = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath();
        candidates.add(workingDir.resolve("native").resolve("win-x64"));
        candidates.add(workingDir.resolve("native").resolve("ahakey-ble").resolve("target").resolve("release"));
        candidates.add(workingDir.resolve("ahakeyconfig-win-java").resolve("native")
            .resolve("ahakey-ble").resolve("target").resolve("release"));
        List<Path> existing = new ArrayList<>();
        for (Path candidate : candidates) {
            if (Files.isDirectory(candidate)) {
                existing.add(candidate.normalize());
            }
        }
        return existing;
    }

    private static void addConfigured(Set<Path> candidates, String value) {
        if (value != null && !value.isBlank()) {
            candidates.add(Path.of(value.trim()));
        }
    }

    private static Path codeDirectory() {
        try {
            Path location = Path.of(JnaNativeBleApi.class.getProtectionDomain().getCodeSource()
                .getLocation().toURI());
            return Files.isDirectory(location) ? location : location.getParent();
        } catch (Exception unknown) {
            return null;
        }
    }
}
