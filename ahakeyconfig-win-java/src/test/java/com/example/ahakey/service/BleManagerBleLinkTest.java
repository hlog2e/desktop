package com.example.ahakey.service;

import com.example.ahakey.ble.BleLink;
import com.example.ahakey.ble.BleWriteException;
import com.example.ahakey.ble.ConnectionProblem;
import com.example.ahakey.ble.KeyboardCandidate;
import com.example.ahakey.ble.ProblemCode;
import com.example.ahakey.model.DeviceStatus;
import com.example.ahakey.protocol.AhaKeyProtocol;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** BleManager over the in-process Bluetooth link (no TCP driver). */
class BleManagerBleLinkTest {

    @Test
    void connectBecomesConnectedOnlyAfterTheFirstStatusFrame() throws Exception {
        FakeBleLink link = new FakeBleLink();
        Recorder callback = new Recorder();
        BleManager manager = manager(link, callback);
        try {
            manager.connect();
            assertTrue(waitUntil(() -> manager.getCachedStatus().isConnected()));
            assertEquals("BLE", manager.getCachedStatus().getTransport());
            assertEquals("AhaKey BLE", manager.getCachedStatus().getDeviceName());
            assertTrue(manager.isBleSessionActive());
            assertTrue(callback.connected.get() >= 1);
            assertTrue(link.lastRequest.userInitiated());
            assertTrue(link.countCommands(AhaKeyProtocol.CMD_QUERY_STATUS) >= 1,
                "a new link is asked for its status right away");
            assertTrue(manager.queryStatus());
        } finally {
            manager.shutdown();
        }
    }

    @Test
    void failedConnectReportsTheReasonAndStopsShowingSearching() throws Exception {
        FakeBleLink link = new FakeBleLink();
        link.queuedResults.add(failed(ProblemCode.NOT_FOUND));
        Recorder callback = new Recorder();
        BleManager manager = manager(link, callback);
        try {
            manager.connect();
            assertTrue(waitUntil(() -> !callback.problems.isEmpty()));
            Reported reported = callback.problems.get(0);
            assertEquals(ProblemCode.NOT_FOUND, reported.problem().code());
            assertTrue(reported.userInitiated());
            assertEquals(1, reported.failures());
            assertTrue(waitUntil(() -> !manager.isScanning()), "the pill must not stay on '찾는 중'");
            assertFalse(manager.getCachedStatus().isConnected());
            assertEquals(ProblemCode.NOT_FOUND, manager.getLastProblem().code());
            assertTrue(manager.isRecoveryPending() || manager.isRecoveryInFlight(),
                "a failed connect keeps retrying in the background");
        } finally {
            manager.shutdown();
        }
    }

    @Test
    void userConnectDuringTheRetryPauseRetriesAtOnceAndResolvesTheProblem() throws Exception {
        FakeBleLink link = new FakeBleLink();
        link.queuedResults.add(failed(ProblemCode.UNREACHABLE));
        Recorder callback = new Recorder();
        BleManager manager = manager(link, callback);
        try {
            manager.connectAutomatically();
            assertTrue(waitUntil(() -> !callback.problems.isEmpty()));
            assertFalse(callback.problems.get(0).userInitiated());
            long pressed = System.nanoTime();
            manager.connect();
            assertTrue(waitUntil(() -> link.connectCount.get() == 2));
            assertTrue(System.nanoTime() - pressed < TimeUnit.MILLISECONDS.toNanos(1500),
                "Connect must not wait for the 2 s retry pause");
            assertTrue(link.lastRequest.userInitiated());
            assertTrue(waitUntil(() -> manager.getCachedStatus().isConnected()));
            assertTrue(waitUntil(() -> callback.resolved.get() == 1));
            assertNull(manager.getLastProblem());
        } finally {
            manager.shutdown();
        }
    }

    @Test
    void droppedLinkIsReportedAndReconnectedWithTheStatusPollRunningAgain() throws Exception {
        FakeBleLink link = new FakeBleLink();
        Recorder callback = new Recorder();
        BleManager manager = manager(link, callback);
        try {
            manager.connect();
            assertTrue(waitUntil(() -> manager.getCachedStatus().isConnected()));
            int connectedBefore = callback.connected.get();

            link.dropLink("device_disconnected");
            assertTrue(waitUntil(() -> callback.problems.stream()
                .anyMatch(r -> r.problem().code() == ProblemCode.LINK_LOST)));
            assertTrue(callback.disconnected.get() >= 1);
            assertFalse(manager.getCachedStatus().isConnected());

            // Recovery reconnects after the 2 s pause; onConnected fires again so
            // StudioController restarts its status poll.
            assertTrue(waitUntil(() -> link.connectCount.get() == 2, 6));
            assertTrue(waitUntil(() -> manager.getCachedStatus().isConnected(), 6));
            assertTrue(callback.connected.get() > connectedBefore);
            assertFalse(link.lastRequest.userInitiated());
            assertTrue(manager.queryStatus());
        } finally {
            manager.shutdown();
        }
    }

    @Test
    void lastAiStateIsSentAgainAfterReconnecting() throws Exception {
        FakeBleLink link = new FakeBleLink();
        BleManager manager = manager(link, new Recorder());
        try {
            manager.connect();
            assertTrue(waitUntil(() -> manager.getCachedStatus().isConnected()));
            manager.sendCommand(AhaKeyProtocol.updateState((byte) 3));
            assertEquals(1, link.countCommands(AhaKeyProtocol.CMD_UPDATE_STATE));

            link.dropLink("device_disconnected");
            assertTrue(waitUntil(() -> link.connectCount.get() == 2, 6));
            assertTrue(waitUntil(() -> link.countCommands(AhaKeyProtocol.CMD_UPDATE_STATE) == 2, 6));
        } finally {
            manager.shutdown();
        }
    }

    @Test
    void bluetoothWriteErrorsFailTheCommandAtOnce() throws Exception {
        FakeBleLink link = new FakeBleLink();
        BleManager manager = manager(link, new Recorder());
        try {
            manager.connect();
            assertTrue(waitUntil(() -> manager.getCachedStatus().isConnected()));
            link.writeFailure = new BleWriteException(
                ConnectionProblem.of(ProblemCode.PAIRING_REQUIRED, "ATT 0x0F"));
            long started = System.nanoTime();
            IOException failure = assertThrows(IOException.class,
                () -> manager.sendCommandExpecting(AhaKeyProtocol.updateState((byte) 1),
                    AhaKeyProtocol.CMD_UPDATE_STATE));
            assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(2),
                "a write error must not wait for the 15 s response timeout");
            BleWriteException bluetooth = assertInstanceOf(BleWriteException.class, failure);
            assertEquals(ProblemCode.PAIRING_REQUIRED, bluetooth.problem().code());
        } finally {
            manager.shutdown();
        }
    }

    @Test
    void silentKeyboardAfterLinkUpIsReportedAsNoStatusResponse() throws Exception {
        FakeBleLink link = new FakeBleLink();
        link.answerStatus.set(false);
        Recorder callback = new Recorder();
        BleManager manager = manager(link, callback);
        try {
            manager.connect();
            assertTrue(waitUntil(() -> callback.problems.stream()
                .anyMatch(r -> r.problem().code() == ProblemCode.NO_STATUS_RESPONSE), 6));
            assertFalse(manager.getCachedStatus().isConnected());
            assertTrue(link.countCommands(AhaKeyProtocol.CMD_QUERY_STATUS) >= 2,
                "the status query is sent twice before giving up");
        } finally {
            manager.shutdown();
        }
    }

    @Test
    void addressChangeAndKeyboardChoiceReachTheCallback() throws Exception {
        FakeBleLink link = new FakeBleLink();
        KeyboardCandidate other = new KeyboardCandidate(
            "DC:7F:68:5E:CA:18", "AhaKey 685E", -70, true, false, false, true);
        link.queuedResults.add(new BleLink.NeedsChoice(List.of(FakeBleLink.KEYBOARD, other)));
        link.queuedResults.add(new BleLink.Connected(FakeBleLink.KEYBOARD, "DC:7F:68:5E:CA:18"));
        Recorder callback = new Recorder();
        BleManager manager = manager(link, callback);
        try {
            manager.connect();
            assertTrue(waitUntil(() -> callback.choice.get() != null));
            assertEquals(2, callback.choice.get().size());
            assertTrue(callback.choiceUserInitiated);
            assertEquals(ProblemCode.MULTIPLE_KEYBOARDS, callback.problems.get(0).problem().code());

            manager.connectTo(FakeBleLink.KEYBOARD.address());
            assertTrue(waitUntil(() -> manager.getCachedStatus().isConnected()));
            assertEquals(FakeBleLink.KEYBOARD.address(), link.lastRequest.preferredAddress());
            assertEquals("DC:7F:68:5E:CA:18", callback.previousAddress.get());
        } finally {
            manager.shutdown();
        }
    }

    @Test
    void userDisconnectStopsReconnecting() throws Exception {
        FakeBleLink link = new FakeBleLink();
        BleManager manager = manager(link, new Recorder());
        try {
            manager.connect();
            assertTrue(waitUntil(() -> manager.getCachedStatus().isConnected()));
            manager.disconnect();
            assertFalse(link.isLinkUp());
            link.dropLink("device_disconnected");
            Thread.sleep(2600);
            assertEquals(1, link.connectCount.get(), "no reconnect after the user disconnected");
        } finally {
            manager.shutdown();
        }
    }

    private static BleLink.Failed failed(ProblemCode code) {
        return new BleLink.Failed(ConnectionProblem.of(code, "test"));
    }

    private static BleManager manager(FakeBleLink link, Recorder callback) {
        UsbHidTransport noUsb = new UsbHidTransport() {
            @Override public boolean isOpen() { return false; }
        };
        return new BleManager(link, callback, noUsb, () -> false, 100);
    }

    private static boolean waitUntil(BooleanSupplier condition) throws InterruptedException {
        return waitUntil(condition, 3);
    }

    private static boolean waitUntil(BooleanSupplier condition, int seconds) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        return condition.getAsBoolean();
    }

    private record Reported(ConnectionProblem problem, boolean userInitiated, int failures) {}

    private static final class Recorder implements BleManager.BleCallback {
        final AtomicInteger connected = new AtomicInteger();
        final AtomicInteger disconnected = new AtomicInteger();
        final AtomicInteger resolved = new AtomicInteger();
        final List<Reported> problems = new CopyOnWriteArrayList<>();
        final AtomicReference<List<KeyboardCandidate>> choice = new AtomicReference<>();
        final AtomicReference<String> previousAddress = new AtomicReference<>();
        volatile boolean choiceUserInitiated;

        @Override public void onConnected() { connected.incrementAndGet(); }
        @Override public void onDisconnected() { disconnected.incrementAndGet(); }
        @Override public void onStatusReceived(DeviceStatus status) { assertNotNull(status); }
        @Override public void onError(String message) {}

        @Override public void onConnectionProblem(ConnectionProblem problem, boolean userInitiated,
                                                  int consecutiveFailures) {
            problems.add(new Reported(problem, userInitiated, consecutiveFailures));
        }

        @Override public void onConnectionProblemResolved() { resolved.incrementAndGet(); }

        @Override public void onKeyboardChoiceNeeded(List<KeyboardCandidate> candidates, boolean userInitiated) {
            choiceUserInitiated = userInitiated;
            choice.set(candidates);
        }

        @Override public void onKeyboardAddressChanged(String previous, KeyboardCandidate keyboard) {
            previousAddress.set(previous);
        }
    }
}
