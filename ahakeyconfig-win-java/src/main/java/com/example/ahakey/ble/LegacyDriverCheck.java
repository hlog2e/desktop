package com.example.ahakey.ble;

import com.sun.jna.platform.win32.Advapi32Util;
import com.sun.jna.platform.win32.WinReg;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * Finds the old {@code BLE_tcp_driver.exe} from earlier versions. While it
 * runs it holds the keyboard's Bluetooth link and port 9000, so the app
 * cannot connect directly. It may also start itself at sign-in through
 * {@code HKCU\Software\Microsoft\Windows\CurrentVersion\Run\BLE_tcp_driver}.
 */
public final class LegacyDriverCheck {
    private static final Logger logger = LoggerFactory.getLogger(LegacyDriverCheck.class);
    static final String EXECUTABLE = "ble_tcp_driver.exe";
    static final String RUN_KEY = "Software\\Microsoft\\Windows\\CurrentVersion\\Run";
    static final String RUN_VALUE = "BLE_tcp_driver";

    /** What was found: running processes and whether it starts at sign-in. */
    public record Found(List<ProcessHandle> processes, boolean autoStart, Optional<Path> executable) {
        public boolean any() {
            return !processes.isEmpty() || autoStart;
        }
    }

    private LegacyDriverCheck() {}

    public static Found find() {
        if (!isWindows()) {
            return new Found(List.of(), false, Optional.empty());
        }
        List<ProcessHandle> running = ProcessHandle.allProcesses()
            .filter(process -> process.info().command()
                .map(command -> isLegacyExecutable(Path.of(command)))
                .orElse(false))
            .toList();
        boolean autoStart = false;
        try {
            autoStart = Advapi32Util.registryValueExists(WinReg.HKEY_CURRENT_USER, RUN_KEY, RUN_VALUE);
        } catch (RuntimeException unreadable) {
            logger.debug("Run key not readable: {}", unreadable.getMessage());
        }
        Optional<Path> executable = running.stream()
            .map(process -> process.info().command().map(Path::of))
            .flatMap(Optional::stream)
            .findFirst();
        return new Found(running, autoStart, executable);
    }

    /**
     * Stops every running old driver and removes its sign-in entry. Returns
     * true when nothing of it is left.
     */
    public static boolean stopAndDisable(Found found) {
        boolean clean = true;
        for (ProcessHandle process : found.processes()) {
            process.destroy();
            try {
                process.onExit().get(3, TimeUnit.SECONDS);
            } catch (Exception notYet) {
                process.destroyForcibly();
                try {
                    process.onExit().get(2, TimeUnit.SECONDS);
                } catch (Exception stillRunning) {
                    clean = false;
                }
            }
        }
        if (found.autoStart()) {
            try {
                Advapi32Util.registryDeleteValue(WinReg.HKEY_CURRENT_USER, RUN_KEY, RUN_VALUE);
            } catch (RuntimeException failed) {
                logger.warn("Could not remove the old driver's sign-in entry: {}", failed.getMessage());
                clean = false;
            }
        }
        return clean;
    }

    /** The keyboard the old driver remembered, read from its config next to the exe. */
    public static Optional<SavedKeyboard> savedKeyboard(Found found) {
        return found.executable()
            .map(exe -> exe.resolveSibling("config_server.json"))
            .flatMap(SavedKeyboardStore::readLegacyDriverConfig);
    }

    static boolean isLegacyExecutable(Path command) {
        Path file = command.getFileName();
        return file != null && file.toString().toLowerCase(Locale.ROOT).equals(EXECUTABLE);
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").startsWith("Windows");
    }
}
