package com.example.ahakey.ble;

import java.io.IOException;

/** A link that never connects. Used where Bluetooth is not available, such as unit tests. */
public final class UnavailableBleLink implements BleLink {
    @Override public void setListener(Listener listener) {}

    @Override public ConnectResult connect(ConnectRequest request) {
        return new Failed(ConnectionProblem.of(ProblemCode.NATIVE_UNAVAILABLE,
            "Bluetooth is not available in this build"));
    }

    @Override public void disconnect() {}

    @Override public void writeCommand(byte[] frame) throws IOException {
        throw new BleWriteException(ConnectionProblem.of(ProblemCode.NOT_LINKED, "no Bluetooth link"));
    }

    @Override public void writeData(byte[] data) throws IOException {
        writeCommand(data);
    }

    @Override public boolean isLinkUp() { return false; }

    @Override public void close() {}
}
