package com.example.ahakey.service;

import com.example.ahakey.ble.BleLink;
import com.example.ahakey.ble.BleWriteException;
import com.example.ahakey.ble.ConnectionProblem;
import com.example.ahakey.ble.KeyboardCandidate;
import com.example.ahakey.ble.ProblemCode;
import com.example.ahakey.protocol.AhaKeyProtocol;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * In-memory {@link BleLink} for BleManager tests. Connects at once (or returns
 * queued results), answers status queries with a status frame a few
 * milliseconds later like a keyboard would, and can drop the link.
 */
final class FakeBleLink implements BleLink {
    static final KeyboardCandidate KEYBOARD = new KeyboardCandidate(
        "DC:7F:66:5E:CA:18", "AhaKey BLE", -60, true, false, false, true);

    final AtomicInteger connectCount = new AtomicInteger();
    final AtomicBoolean answerStatus = new AtomicBoolean(true);
    final List<byte[]> commands = new CopyOnWriteArrayList<>();
    final ConcurrentLinkedQueue<ConnectResult> queuedResults = new ConcurrentLinkedQueue<>();
    volatile ConnectRequest lastRequest;
    volatile IOException writeFailure;
    private volatile Listener listener;
    private volatile boolean linkUp;

    @Override public void setListener(Listener listener) { this.listener = listener; }

    @Override public ConnectResult connect(ConnectRequest request) {
        connectCount.incrementAndGet();
        lastRequest = request;
        ConnectResult result = queuedResults.poll();
        if (result == null) result = new Connected(KEYBOARD, null);
        linkUp = result instanceof Connected;
        return result;
    }

    @Override public void disconnect() { linkUp = false; }

    @Override public void writeCommand(byte[] frame) throws IOException {
        IOException failure = writeFailure;
        if (failure != null) throw failure;
        if (!linkUp) {
            throw new BleWriteException(ConnectionProblem.of(ProblemCode.NOT_LINKED, "fake link down"));
        }
        commands.add(frame.clone());
        if (frame.length > 2 && frame[2] == AhaKeyProtocol.CMD_QUERY_STATUS && answerStatus.get()) {
            notifySoon(statusFrame());
        }
    }

    @Override public void writeData(byte[] data) throws IOException { writeCommand(data); }

    @Override public boolean isLinkUp() { return linkUp; }

    @Override public void close() { linkUp = false; }

    /** Delivers a notification now, as the native event thread would. */
    void sendNotify(byte[] frame) {
        Listener target = listener;
        if (target != null && linkUp) target.onNotify(frame);
    }

    void notifySoon(byte[] frame) {
        Thread delivery = new Thread(() -> {
            try {
                Thread.sleep(3);
                sendNotify(frame);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }, "fake-ble-delivery");
        delivery.setDaemon(true);
        delivery.start();
    }

    /** The keyboard went away (out of range, switched off). */
    void dropLink(String reason) {
        linkUp = false;
        Listener target = listener;
        if (target != null) target.onLinkDown(reason, "fake drop");
    }

    long countCommands(byte command) {
        return commands.stream().filter(frame -> frame.length > 2 && frame[2] == command).count();
    }

    static byte[] statusFrame() {
        return new byte[]{
            (byte) 0xAA, (byte) 0xBB, 0,
            94, 50, 1, 3, 2, 1, 0, 35, 7,
            (byte) 0xCC, (byte) 0xDD
        };
    }
}
