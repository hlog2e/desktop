package com.example.ahakey.service;

import com.example.ahakey.model.DeviceStatus;
import com.example.ahakey.protocol.AhaKeyProtocol;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BleManagerTransportMigrationTest {
    @Test
    void initialConnectionPrefersUsbWhenBothTransportsExist() throws Exception {
        {
            FakeBleLink bridge = new FakeBleLink();
            FakeUsbTransport usb = new FakeUsbTransport();
            usb.present.set(true);
            Callback callback = new Callback();
            BleManager manager = manager(bridge, usb, callback);
            try {
                manager.connect();
                assertTrue(waitUntil(manager::isUsbConnected));
                assertEquals("USB", manager.getCachedStatus().getTransport());
                assertEquals(1, usb.openCount.get());
                assertEquals(0, bridge.connectCount.get());
            } finally {
                manager.shutdown();
            }
        }
    }

    @Test
    void activeBleMigratesOnlyAfterFreshUsbStatus() throws Exception {
        {
            FakeBleLink bridge = new FakeBleLink();
            FakeUsbTransport usb = new FakeUsbTransport();
            Callback callback = new Callback();
            BleManager manager = manager(bridge, usb, callback);
            try {
                connectBle(manager);
                int disconnects = callback.disconnected.get();
                usb.present.set(true);

                manager.queryStatus();
                assertTrue(waitUntil(manager::isUsbConnected));
                assertTrue(manager.queryStatus());
                assertEquals("USB", manager.getCachedStatus().getTransport());
                assertEquals(disconnects, callback.disconnected.get());
                assertTrue(bridge.isLinkUp(), "BLE fallback must remain open");
            } finally {
                manager.shutdown();
            }
        }
    }

    @Test
    void failedUsbCandidatePreservesBleStateAndDoesNotReportDisconnect() throws Exception {
        {
            FakeBleLink bridge = new FakeBleLink();
            FakeUsbTransport usb = new FakeUsbTransport();
            Callback callback = new Callback();
            BleManager manager = manager(bridge, usb, callback);
            try {
                connectBle(manager);
                int disconnects = callback.disconnected.get();
                usb.present.set(true);
                usb.answerStatus.set(false);

                assertTrue(manager.queryStatus(), "the preserved BLE query should still succeed");
                assertFalse(manager.isUsbConnected());
                assertEquals("BLE", manager.getCachedStatus().getTransport());
                assertTrue(manager.getCachedStatus().isConnected());
                assertEquals(disconnects, callback.disconnected.get());
                assertTrue(bridge.isLinkUp());
            } finally {
                manager.shutdown();
            }
        }
    }

    @Test
    void usbRemovalRestoresPreservedBleAndStaleBleCannotCompleteUsbRequest() throws Exception {
        {
            FakeBleLink bridge = new FakeBleLink();
            FakeUsbTransport usb = new FakeUsbTransport();
            Callback callback = new Callback();
            BleManager manager = manager(bridge, usb, callback);
            try {
                connectBle(manager);
                usb.present.set(true);
                manager.queryStatus();
                assertTrue(waitUntil(manager::isUsbConnected));
                assertTrue(manager.queryStatus());

                usb.answerMode.set(false);
                FutureTask<Integer> query = new FutureTask<>(manager::queryWorkMode);
                Thread queryThread = new Thread(query, "usb-mode-query-test");
                queryThread.start();
                assertTrue(usb.modeQuery.await(1, TimeUnit.SECONDS));
                bridge.sendNotify(modeFrame(1));
                Thread.sleep(80);
                assertFalse(query.isDone(), "old BLE receiver must not satisfy the USB request");
                usb.emit(modeFrame(2));
                assertEquals(2, query.get(2, TimeUnit.SECONDS));

                usb.simulateRemoval();
                assertTrue(waitUntil(() -> "BLE".equals(manager.getCachedStatus().getTransport())));
                assertTrue(manager.getCachedStatus().isConnected());
                assertFalse(manager.isUsbConnected());
            } finally {
                manager.shutdown();
            }
        }
    }

    @Test
    void explicitDisconnectAndShutdownDoNotStartUsbMigration() throws Exception {
        {
            FakeBleLink bridge = new FakeBleLink();
            FakeUsbTransport usb = new FakeUsbTransport();
            Callback callback = new Callback();
            BleManager manager = manager(bridge, usb, callback);
            connectBle(manager);
            usb.present.set(true);
            manager.disconnect();
            assertFalse(manager.queryStatus());
            assertEquals(0, usb.openCount.get());
            manager.shutdown();
            assertFalse(manager.queryStatus());
            assertEquals(0, usb.openCount.get());
        }
    }

    private static BleManager manager(FakeBleLink bridge, FakeUsbTransport usb,
                                      Callback callback) {
        return new BleManager(bridge, callback, usb, usb.present::get, 120);
    }

    private static void connectBle(BleManager manager) throws Exception {
        manager.connect();
        assertTrue(waitUntil(() -> "BLE".equals(manager.getCachedStatus().getTransport())));
        assertTrue(manager.getCachedStatus().isConnected());
    }

    private static boolean waitUntil(java.util.function.BooleanSupplier condition)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        return condition.getAsBoolean();
    }

    private static byte[] statusFrame() {
        return new byte[]{
            (byte) 0xAA, (byte) 0xBB, 0,
            94, 50, 1, 3, 2, 1, 0, 35, 7,
            (byte) 0xCC, (byte) 0xDD
        };
    }

    private static byte[] modeFrame(int mode) {
        return new byte[]{(byte) 0xAA, (byte) 0xBB, AhaKeyProtocol.CMD_MODE_SYNC,
            0, (byte) mode, 0, (byte) 0xCC, (byte) 0xDD};
    }

    private static final class Callback implements BleManager.BleCallback {
        final AtomicInteger disconnected = new AtomicInteger();
        @Override public void onConnected() {}
        @Override public void onDisconnected() { disconnected.incrementAndGet(); }
        @Override public void onStatusReceived(DeviceStatus status) {}
        @Override public void onError(String message) {}
    }

    private static final class FakeUsbTransport extends UsbHidTransport {
        final AtomicBoolean present = new AtomicBoolean();
        final AtomicBoolean answerStatus = new AtomicBoolean(true);
        final AtomicBoolean answerMode = new AtomicBoolean(true);
        final AtomicInteger openCount = new AtomicInteger();
        final CountDownLatch modeQuery = new CountDownLatch(1);
        private volatile boolean open;
        private volatile FrameConsumer consumer;
        private volatile Runnable disconnected;

        @Override public void open(FrameConsumer onFrame, Runnable onDisconnected) {
            if (!present.get()) throw new IllegalStateException("not present");
            openCount.incrementAndGet();
            open = true;
            consumer = onFrame;
            disconnected = onDisconnected;
        }

        @Override public boolean isOpen() { return open; }

        @Override public void sendCommand(byte[] frame) {
            if (!open) throw new IllegalStateException("closed");
            if (frame[2] == AhaKeyProtocol.CMD_QUERY_STATUS && answerStatus.get()) {
                emitSoon(statusFrame());
            } else if (frame[2] == AhaKeyProtocol.CMD_QUERY_CAPABILITIES) {
                // Older firmware: binary capability record, so legacy commands stay allowed.
                emitSoon(BleManagerFirmwareGenerationTest.legacyCapabilityFrame());
            } else if (frame[2] == AhaKeyProtocol.CMD_MODE_SYNC) {
                modeQuery.countDown();
                if (answerMode.get()) emitSoon(modeFrame(2));
            }
        }

        @Override public void close() { open = false; }

        void emit(byte[] frame) {
            FrameConsumer target = consumer;
            if (open && target != null) target.accept(frame, System.nanoTime());
        }

        void emitSoon(byte[] frame) {
            Thread delivery = new Thread(() -> {
                try {
                    Thread.sleep(3);
                    emit(frame);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                }
            }, "fake-usb-delivery");
            delivery.setDaemon(true);
            delivery.start();
        }

        void simulateRemoval() {
            present.set(false);
            open = false;
            Runnable target = disconnected;
            if (target != null) target.run();
        }
    }
}
