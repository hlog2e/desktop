package com.example.ahakey.ble;

import java.io.IOException;
import java.util.List;

/**
 * The Bluetooth LE link to one keyboard, used by {@code BleManager}. Finds
 * the keyboard, connects, writes frames and delivers notifications. The
 * keyboard protocol (status frames, ACKs, approvals) stays in BleManager.
 */
public interface BleLink {

    interface Listener {
        /** A 0x7344 notification (status frame, ACK, mode sync...). */
        void onNotify(byte[] frame);

        /** The link dropped after {@link ConnectResult.Connected}. Not called for {@link #disconnect()}. */
        void onLinkDown(String reason, String detail);
    }

    /**
     * @param preferredAddress address the user picked in the chooser, or null
     * @param userInitiated    true when the user pressed Connect
     */
    record ConnectRequest(String preferredAddress, boolean userInitiated) {
        public static ConnectRequest automatic() {
            return new ConnectRequest(null, false);
        }
    }

    sealed interface ConnectResult permits Connected, NeedsChoice, Failed {}

    /**
     * Linked: notifications are on. {@code previousAddress} is set when the
     * keyboard came back with a different address than the saved one.
     */
    record Connected(KeyboardCandidate keyboard, String previousAddress) implements ConnectResult {}

    /** Several keyboards are in range; the user has to pick one. */
    record NeedsChoice(List<KeyboardCandidate> candidates) implements ConnectResult {}

    record Failed(ConnectionProblem problem) implements ConnectResult {}

    void setListener(Listener listener);

    /** Finds the keyboard and connects. Blocks for at most about 45 seconds. */
    ConnectResult connect(ConnectRequest request) throws InterruptedException;

    /** Drops the link. Safe to call when not connected. */
    void disconnect();

    /** Writes an {@code AA BB ... CC DD} frame to 0x7343 and waits for the GATT write result. */
    void writeCommand(byte[] frame) throws IOException;

    /** Writes bulk data to 0x7341 and waits for the GATT write result. */
    void writeData(byte[] data) throws IOException;

    boolean isLinkUp();

    /** Releases the native module. The link cannot be used afterwards. */
    void close();
}
