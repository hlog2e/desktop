package com.example.ahakey.service;

import static com.example.ahakey.util.LanguageManager.localize;

import com.example.ahakey.ble.BleLink;
import com.example.ahakey.ble.ConnectionProblem;
import com.example.ahakey.ble.KeyboardCandidate;
import com.example.ahakey.ble.NativeBleLink;
import com.example.ahakey.ble.ProblemCode;
import com.example.ahakey.diagnostics.ConnectionLog;
import com.example.ahakey.firmware.FirmwareCapabilities;
import com.example.ahakey.model.DeviceStatus;
import com.example.ahakey.protocol.AhaKeyProtocol;
import com.example.ahakey.protocol.AhaKeyResponseParser;
import com.example.ahakey.protocol.BleTcpPacket;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

public class BleManager {
    private static final Logger logger = LoggerFactory.getLogger(BleManager.class);
    private static final long RESPONSE_TIMEOUT_MS = 15000;
    /** Tests only: shortens response waits; 0 means the normal timeout. */
    private static volatile long responseTimeoutOverrideMs;

    static void setResponseTimeoutForTesting(long millis) {
        responseTimeoutOverrideMs = millis;
    }
    private static final long STATUS_POLL_TIMEOUT_MS = 750;
    private static final long USB_READY_TIMEOUT_MS = 1500;
    private static final long RECOVERY_BACKOFF_MS = 2_000;
    private static final long MAX_RECOVERY_BACKOFF_MS = 30_000;
    /** A new Bluetooth link must deliver a status frame within this time. */
    private static final long FIRST_STATUS_TIMEOUT_MS = 3_000;

    private final BleLink bleLink;
    private final BleCallback callback;

    /** Receiver id of the open Bluetooth session, 0 when none. */
    private volatile long bleReceiver;
    /** True from a successful {@link BleLink#connect} until the link drops or is closed. */
    private volatile boolean bleSessionOpen;
    /** Last AI state frame (0x90), sent again after a reconnect like the old driver did. */
    private volatile byte[] lastAiStateFrame;
    private final AtomicBoolean userRequestedConnect = new AtomicBoolean();
    private volatile String preferredKeyboardAddress;
    private final AtomicInteger consecutiveConnectFailures = new AtomicInteger();
    private volatile ConnectionProblem lastProblem;
    private final Object recoveryWake = new Object();
    private volatile boolean recoveryWakeRequested;
    private final UsbHidTransport usbTransport;
    private final BooleanSupplier usbPresent;
    private final long usbReadyTimeoutMillis;
    private final AtomicBoolean usbCandidateInFlight = new AtomicBoolean();

    /**
     * Held for the complete request/response transaction. This must be
     * separate from responseLock because Condition.await releases its lock.
     */
    private final ReentrantLock requestLock = new ReentrantLock(true);
    private final ReentrantLock responseLock = new ReentrantLock();
    private final Condition responseReady = responseLock.newCondition();
    enum TransportKind { USB, BLE, NONE }
    record TransportSessionToken(TransportKind transport, long epoch, long receiver) {}
    private record PendingResponse(byte[] frame, TransportSessionToken token) {}

    /** Immutable transport fact used by ordinary waits and post-flash checks. */
    public record TransportStatusSnapshot(
        long sessionEpoch,
        long receiverIdentity,
        long statusSequence,
        long lastStatusAtNanos,
        boolean connected
    ) {}

    private volatile PendingResponse pendingNotifyFrame;
    private final ThreadLocal<TransportSessionToken> requestTransportToken =
        new ThreadLocal<>();
    private volatile java.util.function.IntConsumer modeChangeListener;
    private volatile Runnable transportSessionInvalidationListener;
    private volatile Runnable receiveEntryHookForTest;

    private volatile boolean isConnected;
    private volatile boolean isScanning;
    private volatile boolean userDisconnecting;
    private volatile boolean recoveringTransport;
    private volatile boolean shuttingDown;
    private volatile boolean bleLinkConnected;
    private volatile String bleDeviceName = "";
    private DeviceStatus cachedStatus = new DeviceStatus();
    private volatile long lastStatusUpdateTime = 0;  // 最后一次状态更新时间
    /** Monotonic generation of accepted physical status frames. */
    private final AtomicLong statusUpdateSequence = new AtomicLong();
    private final PhysicalStatusFreshness physicalStatusFreshness =
        new PhysicalStatusFreshness();
    private volatile DeviceStatus acceptedPhysicalStatus;
    private final ThreadLocal<DeviceStatus> approvalQueryStatus = new ThreadLocal<>();
    private final PhysicalStatusFreshness.QuerySender statusQuerySender;
    private final Runnable recoveryAction;
    private final Executor recoveryExecutor;
    private final AtomicBoolean recoveryInFlight = new AtomicBoolean();
    private final AtomicBoolean recoveryPending = new AtomicBoolean();
    private final AtomicLong lastRecoveryStartedNanos = new AtomicLong();
    private final AtomicLong sessionSequence = new AtomicLong(1);
    private final AtomicLong receiverSequence = new AtomicLong(1);
    private volatile long activeSession = 1;
    private volatile long activeReceiver = 1;
    private volatile TransportStatusSnapshot transportStatusSnapshot =
        new TransportStatusSnapshot(1, 1, 0, 0, false);
    private volatile long stabilizedContractSession = -1;
    /** Session in which 0x9F was answered (or tried) and its generation recorded. */
    private volatile long protocolCheckedSession = -1;
    /** Session in which 0x9F returned a firmware catalog key (newer firmware). */
    private volatile long catalogFirmwareSession = -1;
    /** Session in which 0x9F went unanswered; the firmware will not start answering later. */
    private volatile long capabilityTimeoutSession = -1;
    private volatile AhaKeyResponseParser.DeviceCapabilities stabilizedCapabilities;
    private volatile long lastStatusUpdateNanos;
    private volatile boolean usbReady;

    public interface BleCallback {
        void onConnected();
        void onDisconnected();
        void onStatusReceived(DeviceStatus status);
        void onError(String message);

        /**
         * The keyboard could not be connected, or the link dropped.
         *
         * @param userInitiated       true when the user pressed Connect for this attempt
         * @param consecutiveFailures failed attempts in a row, including this one
         */
        default void onConnectionProblem(ConnectionProblem problem, boolean userInitiated,
                                         int consecutiveFailures) {}

        /** The keyboard is connected again; any earlier problem is resolved. */
        default void onConnectionProblemResolved() {}

        /** Several keyboards are in range and none is the saved one. */
        default void onKeyboardChoiceNeeded(List<KeyboardCandidate> candidates, boolean userInitiated) {}

        /** Connected to the saved keyboard under a new Bluetooth address. */
        default void onKeyboardAddressChanged(String previousAddress, KeyboardCandidate keyboard) {}
    }

    public void setModeChangeListener(java.util.function.IntConsumer listener) {
        this.modeChangeListener = listener;
    }

    @FunctionalInterface
    public interface DeviceTransaction<T> {
        T execute() throws Exception;
    }

    public void setTransportSessionInvalidationListener(Runnable listener) {
        this.transportSessionInvalidationListener = listener;
    }

    public BleManager(BleCallback callback) {
        this(NativeBleLink.createDefault(), callback);
    }

    public BleManager(BleLink bleLink, BleCallback callback) {
        this(bleLink, callback, new UsbHidTransport(),
            UsbHidTransport::isPresent, USB_READY_TIMEOUT_MS);
    }

    BleManager(BleLink bleLink, BleCallback callback,
               UsbHidTransport usbTransport, BooleanSupplier usbPresent,
               long usbReadyTimeoutMillis) {
        this.bleLink = bleLink;
        this.callback = callback;
        this.usbTransport = usbTransport;
        this.usbPresent = usbPresent;
        this.usbReadyTimeoutMillis = usbReadyTimeoutMillis;
        this.statusQuerySender = this::sendPhysicalStatusQuery;
        this.recoveryAction = this::rebuildTransportSession;
        this.recoveryExecutor = newRecoveryExecutor();
        bleLink.setListener(new BleLink.Listener() {
            @Override public void onNotify(byte[] frame) {
                long receiver = bleReceiver;
                if (receiver > 0 && bleSessionOpen) {
                    handlePacketFromReceiver(BleTcpPacket.BLE_NOTIFY, frame, receiver);
                }
            }

            @Override public void onLinkDown(String reason, String detail) {
                handleBleLinkDown(reason, detail);
            }
        });
        if (System.getProperty("os.name", "").startsWith("Windows")) {
            ConnectionLog.start();
            ConnectionLog.setStatusProvider(this::connectionSummary);
        }
    }

    /** One-line state for the connection log window. */
    public String connectionSummary() {
        String transport = isUsbConnected() ? "USB" : isBleSessionActive() ? "블루투스" : "없음";
        StringBuilder text = new StringBuilder("연결 방식: ").append(transport);
        text.append("  ·  블루투스: ").append(bleLink.isLinkUp() ? "연결됨" : "연결 안 됨");
        text.append("  ·  키보드: ").append(cachedStatus.isConnected() ? "연결됨" : "연결 안 됨");
        if (bleDeviceName != null && !bleDeviceName.isBlank()) text.append(" (").append(bleDeviceName).append(')');
        ConnectionProblem problem = lastProblem;
        if (problem != null && !cachedStatus.isConnected()) text.append("  ·  마지막 문제: ").append(problem.summary());
        if (cachedStatus.getBatteryLevel() >= 0) text.append("  ·  배터리: ").append(cachedStatus.getBatteryLevel()).append('%');
        long last = getLastStatusUpdateTime();
        if (last > 0) text.append("  ·  마지막 상태 응답: ").append((System.currentTimeMillis() - last) / 1000).append("초 전");
        return text.toString();
    }

    BleManager(
        BleCallback callback,
        PhysicalStatusFreshness.QuerySender statusQuerySender
    ) {
        this(callback, statusQuerySender, () -> {}, newRecoveryExecutor());
    }

    BleManager(
        BleCallback callback,
        PhysicalStatusFreshness.QuerySender statusQuerySender,
        Runnable recoveryAction,
        Executor recoveryExecutor
    ) {
        this.bleLink = new com.example.ahakey.ble.UnavailableBleLink();
        this.callback = callback;
        this.usbTransport = new UsbHidTransport();
        this.usbPresent = UsbHidTransport::isPresent;
        this.usbReadyTimeoutMillis = USB_READY_TIMEOUT_MS;
        this.statusQuerySender = statusQuerySender;
        this.recoveryAction = recoveryAction;
        this.recoveryExecutor = recoveryExecutor;
    }

    private static Executor newRecoveryExecutor() {
        return Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, "transport-recovery");
            thread.setDaemon(true);
            return thread;
        });
    }

    /** Connect pressed by the user: failures are shown right away. */
    public void connect() {
        connect(null, true);
    }

    /** Connects to the keyboard the user picked in the chooser. */
    public void connectTo(String address) {
        connect(address, true);
    }

    /** Connects without user action (app start); only problems needing the user are shown. */
    public void connectAutomatically() {
        connect(null, false);
    }

    private void connect(String address, boolean userInitiated) {
        if (shuttingDown) {
            return;
        }
        userDisconnecting = false;
        if (address != null) {
            preferredKeyboardAddress = address;
        }
        if (userInitiated) {
            userRequestedConnect.set(true);
        }
        if (recoveryInFlight.get() || recoveryPending.get()) {
            // A reconnect is already scheduled; run it now instead of starting
            // a second, overlapping attempt.
            wakeRecovery();
            return;
        }
        // Reusing an active transport avoids dropping the link while the
        // status poller is still using it. A repeated Connect click therefore
        // refreshes the current session instead of creating a disconnect gap.
        if (isTransportSessionActive()) {
            logger.info("[BLE] Transport session already active; refreshing status");
            userRequestedConnect.set(false);
            preferredKeyboardAddress = null;
            Thread refresh = new Thread(this::queryStatus, "connect-status-refresh");
            refresh.setDaemon(true);
            refresh.start();
            return;
        }
        connectInternal();
    }

    private void connectInternal() {
        if (userDisconnecting) {
            return;
        }
        long startTime = System.currentTimeMillis();
        logger.info("[BLE] === 开始连接 (第{}次尝试) ===", ++connectAttemptCount);
        
        if (isScanning) {
            logger.warn("[BLE] 正在扫描中，忽略连接请求");
            return;
        }
        isScanning = true;
        
        new Thread(() -> {
            if (!openPreferredTransport(startTime) && !userDisconnecting && !shuttingDown) {
                // Keep trying in the background with growing pauses, like the
                // macOS app: the keyboard may simply be off or out of range.
                recoveryPending.set(true);
                scheduleTransportRecoveryIfRequired();
            }
        }, "device-connect").start();
    }

    private boolean openPreferredTransport(long startTime) {
        logger.info("[BLE] 连接线程启动，耗时={}ms", System.currentTimeMillis() - startTime);
        if (userDisconnecting || shuttingDown) {
            isScanning = false;
            return false;
        }
        closeBleOnly();
        if (tryConnectUsb()) {
            logger.info("[BLE] USB连接成功，总耗时={}ms", System.currentTimeMillis() - startTime);
            ConnectionLog.event(ConnectionLog.Level.INFO, "USB로 키보드에 연결했어요.");
            onConnectSucceeded();
            return true;
        }
        boolean userInitiated = userRequestedConnect.getAndSet(false);
        String preferred = preferredKeyboardAddress;
        preferredKeyboardAddress = null;
        isScanning = true;
        BleLink.ConnectResult result;
        try {
            result = bleLink.connect(new BleLink.ConnectRequest(preferred, userInitiated));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            isScanning = false;
            return false;
        } catch (RuntimeException unexpected) {
            logger.warn("[BLE] Bluetooth connect failed unexpectedly", unexpected);
            result = new BleLink.Failed(ConnectionProblem.of(ProblemCode.INTERNAL,
                unexpected.getClass().getSimpleName() + ": " + unexpected.getMessage()));
        }
        if (userDisconnecting || shuttingDown) {
            bleLink.disconnect();
            isScanning = false;
            return false;
        }
        if (result instanceof BleLink.Connected connected) {
            isConnected = true;
            isScanning = false;
            cachedStatus.setConnected(false);
            cachedStatus.setDeviceName("");
            cachedStatus.setBatteryLevel(-1);
            cachedStatus.setTransport("NONE");
            long receiver = beginTransportSession();
            bleReceiver = receiver;
            bleSessionOpen = true;
            onBleLinkUp(connected.keyboard().displayName());
            logger.info("[BLE] Bluetooth link up: {} [{}], 总耗时={}ms", connected.keyboard().displayName(),
                connected.keyboard().address(), System.currentTimeMillis() - startTime);
            ConnectionLog.event(ConnectionLog.Level.INFO, "블루투스로 키보드에 연결했어요: "
                + connected.keyboard().displayName() + " [" + connected.keyboard().address() + "]");
            if (connected.previousAddress() != null) {
                callback.onKeyboardAddressChanged(connected.previousAddress(), connected.keyboard());
            }
            awaitFirstBleStatus(receiver);
            return true;
        }
        isScanning = false;
        isConnected = false;
        cachedStatus.setConnected(false);
        invalidateApprovalState();
        int failures = consecutiveConnectFailures.incrementAndGet();
        if (result instanceof BleLink.NeedsChoice choice) {
            ConnectionProblem problem = ConnectionProblem.of(ProblemCode.MULTIPLE_KEYBOARDS,
                choice.candidates().size() + " keyboards in range");
            lastProblem = problem;
            callback.onKeyboardChoiceNeeded(choice.candidates(), userInitiated);
            callback.onConnectionProblem(problem, userInitiated, failures);
        } else if (result instanceof BleLink.Failed failed) {
            lastProblem = failed.problem();
            logger.warn("[BLE] Bluetooth connect failed: {}", failed.problem().summary());
            callback.onConnectionProblem(failed.problem(), userInitiated, failures);
        }
        callback.onStatusReceived(cachedStatus);
        return false;
    }

    private void onConnectSucceeded() {
        consecutiveConnectFailures.set(0);
        if (lastProblem != null) {
            lastProblem = null;
            callback.onConnectionProblemResolved();
        }
    }

    /**
     * Asks a new Bluetooth link for its status, like the old driver did right
     * after connecting, and replays the last AI state. Without a status frame
     * in {@link #FIRST_STATUS_TIMEOUT_MS} the link is useless: report it and
     * rebuild through the normal recovery path.
     */
    private void awaitFirstBleStatus(long receiver) {
        Thread probe = new Thread(() -> {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(FIRST_STATUS_TIMEOUT_MS);
            int queries = 0;
            while (System.nanoTime() < deadline && receiver == activeReceiver
                && bleSessionOpen && !userDisconnecting && !shuttingDown) {
                if (lastStatusUpdateTime > 0 && cachedStatus.isConnected()) {
                    onConnectSucceeded();
                    byte[] aiState = lastAiStateFrame;
                    if (aiState != null) {
                        try {
                            writeBle(aiState, false);
                        } catch (IOException replayFailed) {
                            logger.debug("AI state replay failed: {}", replayFailed.getMessage());
                        }
                    }
                    return;
                }
                if (queries == 0 || (queries == 1
                    && deadline - System.nanoTime() < TimeUnit.MILLISECONDS.toNanos(FIRST_STATUS_TIMEOUT_MS / 2))) {
                    queries++;
                    try {
                        writeBle(AhaKeyProtocol.queryDeviceStatus(), false);
                    } catch (IOException writeFailed) {
                        logger.warn("[BLE] First status query failed: {}", writeFailed.getMessage());
                    }
                }
                try {
                    Thread.sleep(50);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
            if (receiver != activeReceiver || !bleSessionOpen || userDisconnecting || shuttingDown
                || (lastStatusUpdateTime > 0 && cachedStatus.isConnected())) {
                return;
            }
            ConnectionProblem problem = ConnectionProblem.of(ProblemCode.NO_STATUS_RESPONSE,
                "no status frame within " + FIRST_STATUS_TIMEOUT_MS + " ms after connecting")
                .withKeyboard(null, bleDeviceName);
            lastProblem = problem;
            ConnectionLog.event(ConnectionLog.Level.WARN,
                "키보드가 연결 뒤 3초 안에 상태를 보내지 않아 다시 연결해요.");
            callback.onConnectionProblem(problem, false, consecutiveConnectFailures.incrementAndGet());
            recoveryPending.set(true);
            scheduleTransportRecoveryIfRequired();
        }, "ble-first-status");
        probe.setDaemon(true);
        probe.start();
    }

    private int connectAttemptCount = 0;
    public void shutdown() {
        shuttingDown = true;
        disconnect();
        wakeRecovery();
        bleLink.close();
    }

    public void disconnect() {
        userDisconnecting = true;
        recoveryPending.set(false);
        long startTime = System.currentTimeMillis();
        logger.info("[BLE] === 开始断开连接 ===");
        ConnectionLog.event(ConnectionLog.Level.INFO, "앱에서 연결을 끊었어요.");
        
        // 第一步：立即标记断开状态，阻止新操作
        long phaseStart = System.currentTimeMillis();
        isConnected = false;
        isScanning = false;
        usbReady = false;
        cachedStatus.setConnected(false);
        cachedStatus.setTransport("NONE");
        cachedStatus.setDeviceName("");
        cachedStatus.setBatteryLevel(-1);
        invalidateReceivers();
        invalidateApprovalState();
        logger.info("[BLE] 步骤1: 设置断开状态，耗时={}ms", System.currentTimeMillis() - phaseStart);
        
        // 第二步：唤醒等待响应的线程
        phaseStart = System.currentTimeMillis();
        responseLock.lock();
        try {
            responseReady.signalAll();
        } finally {
            responseLock.unlock();
        }
        logger.info("[BLE] 步骤2: 唤醒等待响应的线程，耗时={}ms", System.currentTimeMillis() - phaseStart);
        
        // 第三步：关闭 USB（会停止其内部 readerThread）
        phaseStart = System.currentTimeMillis();
        try {
            usbTransport.close();
            logger.info("[BLE] 步骤3: USB 传输已关闭，耗时={}ms", System.currentTimeMillis() - phaseStart);
        } catch (Exception e) {
            logger.error("[BLE] 步骤3失败: USB 关闭异常 - {}，耗时={}ms", e.getMessage(), System.currentTimeMillis() - phaseStart, e);
        }
        
        // 第四步：断开蓝牙
        phaseStart = System.currentTimeMillis();
        try {
            closeBleOnly();
            logger.info("[BLE] 步骤4: 蓝牙已断开，耗时={}ms", System.currentTimeMillis() - phaseStart);
        } catch (Exception e) {
            logger.error("[BLE] 步骤4失败: 蓝牙断开异常 - {}，耗时={}ms", e.getMessage(), System.currentTimeMillis() - phaseStart, e);
        }
        
        // 第五步：通知回调（最后执行，避免回调中访问正在清理的资源）
        phaseStart = System.currentTimeMillis();
        try {
            callback.onDisconnected();
            logger.info("[BLE] 步骤5: 回调通知成功，耗时={}ms", System.currentTimeMillis() - phaseStart);
        } catch (Exception e) {
            logger.error("[BLE] 步骤5失败: 回调异常 - {}，耗时={}ms", e.getMessage(), System.currentTimeMillis() - phaseStart, e);
        }
        
        logger.info("[BLE] === 断开连接完成，总耗时={}ms ===", System.currentTimeMillis() - startTime);
    }

    /** Drops the Bluetooth session without touching USB. Never blocks. */
    private void closeBleOnly() {
        boolean wasOpen = bleSessionOpen;
        bleSessionOpen = false;
        bleReceiver = 0;
        bleLinkConnected = false;
        bleDeviceName = "";
        if (wasOpen || bleLink.isLinkUp()) {
            bleLink.disconnect();
        }
    }

    public void sendCommand(byte[] command) throws IOException {
        logger.debug("发送命令: {}", bytesToHex(command, Math.min(20, command.length)));
        if (command.length > 2 && command[2] == AhaKeyProtocol.CMD_UPDATE_STATE) {
            lastAiStateFrame = command.clone();
        }
        if (ensureUsbConnected()) {
            sendOnCurrentSession(TransportKind.USB,
                () -> usbTransport.sendCommand(command));
        } else {
            sendOnCurrentSession(TransportKind.BLE, () -> writeBle(command, false));
        }
    }

    @FunctionalInterface
    private interface CheckedIoWrite { void write() throws IOException; }

    private void sendOnCurrentSession(TransportKind kind, CheckedIoWrite write)
            throws IOException {
        TransportSessionToken token = currentTransportToken(kind);
        requestTransportToken.set(token);
        try {
            write.write();
        } catch (IOException failure) {
            requestTransportToken.remove();
            throw failure;
        }
        if (!token.equals(currentTransportToken(kind))) {
            requestTransportToken.remove();
            throw new IOException("Transport session changed while sending device request");
        }
    }

    private TransportSessionToken currentTransportToken(TransportKind expected)
            throws IOException {
        TransportKind actual = isUsbConnected() ? TransportKind.USB
            : isBleSessionActive() ? TransportKind.BLE : TransportKind.NONE;
        if (actual != expected) {
            throw new IOException("Expected " + expected + " transport but active transport is " + actual);
        }
        return new TransportSessionToken(actual, activeSession, activeReceiver);
    }

    public void sendCommandExpecting(byte[] command, byte expectedCmd) throws Exception {
        lockDeviceTransaction();
        try {
            pendingNotifyFrame = null;
            sendCommand(command);
            waitForResponse(expectedCmd);
        } finally {
            requestLock.unlock();
        }
    }

    public void writeData(byte[] chunk) throws IOException {
        logger.debug("发送数据块: {} 字节", chunk.length);
        if (ensureUsbConnected()) {
            usbTransport.sendData(chunk);
        } else {
            writeBle(chunk, true);
        }
    }

    public void writeLargeData(long address, byte[] data) throws Exception {
        if (address % AhaKeyProtocol.OLED_CHUNK_SIZE != 0) {
            throw new IllegalArgumentException(localize("地址必须 4K 对齐: ") + address);
        }
        lockDeviceTransaction();
        try {
            int offset = 0;
            int totalChunks = (int) Math.ceil((double) data.length / AhaKeyProtocol.OLED_CHUNK_SIZE);
            logger.info("开始写入大数据: 地址={}, 总长度={}, 分块数={}", address, data.length, totalChunks);
            while (offset < data.length) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new InterruptedException(localize("设备大数据写入已取消"));
                }
                int chunkLen = Math.min(AhaKeyProtocol.OLED_CHUNK_SIZE, data.length - offset);
                long chunkAddr = address + offset;
                byte[] chunk = new byte[chunkLen];
                System.arraycopy(data, offset, chunk, 0, chunkLen);

                logger.debug("写入分块 {}/{}: 地址={}, 长度={}", (offset / AhaKeyProtocol.OLED_CHUNK_SIZE) + 1, totalChunks, chunkAddr, chunkLen);

                writeFlashBlockWithRetry(chunkAddr, chunk);

                offset += chunkLen;
            }
            logger.info("大数据写入完成: 地址={}, 总长度={}", address, data.length);
        } finally {
            requestLock.unlock();
        }
    }

    private void writeFlashBlockWithRetry(long address, byte[] block) throws Exception {
        Exception lastFailure = null;
        for (int attempt = 1; attempt <= AhaKeyProtocol.OLED_BLOCK_MAX_ATTEMPTS; attempt++) {
            try {
                pendingNotifyFrame = null;
                sendCommand(AhaKeyProtocol.prepareWrite(block.length, address));
                waitForResponse(AhaKeyProtocol.CMD_PREPARE_WRITE);

                pendingNotifyFrame = null;
                for (int offset = 0; offset < block.length;
                     offset += AhaKeyProtocol.OLED_TRANSFER_BATCH_SIZE) {
                    int length = Math.min(
                        AhaKeyProtocol.OLED_TRANSFER_BATCH_SIZE,
                        block.length - offset
                    );
                    byte[] batch = new byte[length];
                    System.arraycopy(block, offset, batch, 0, length);
                    writeData(batch);
                    if (offset + length < block.length) {
                        Thread.sleep(AhaKeyProtocol.OLED_TRANSFER_BATCH_DELAY_MS);
                    }
                }
                waitForResponse(AhaKeyProtocol.CMD_WRITE_RESULT);
                return;
            } catch (Exception failure) {
                lastFailure = failure;
                logger.warn(
                    "OLED flash block failed at address {} (attempt {}/{}): {}",
                    address,
                    attempt,
                    AhaKeyProtocol.OLED_BLOCK_MAX_ATTEMPTS,
                    failure.getMessage()
                );
                if (attempt < AhaKeyProtocol.OLED_BLOCK_MAX_ATTEMPTS) {
                    Thread.sleep(120L * attempt);
                }
            }
        }
        throw new IOException(
            "OLED flash block failed after "
                + AhaKeyProtocol.OLED_BLOCK_MAX_ATTEMPTS
                + " attempts at address " + address,
            lastFailure
        );
    }

    public AhaKeyResponseParser.PictureState readPictureState(int mode) throws Exception {
        lockDeviceTransaction();
        try {
            pendingNotifyFrame = null;
            sendCommand(AhaKeyProtocol.readPicState(mode));
            byte[] frame = waitForResponse(AhaKeyProtocol.CMD_READ_PIC_STATE);
            AhaKeyResponseParser.CommandResponse parsed = AhaKeyResponseParser.parseCommandResponse(frame);
            if (parsed == null || parsed.status() != 0) {
                return null;
            }
            return AhaKeyResponseParser.parsePictureState(parsed.payload());
        } finally {
            requestLock.unlock();
        }
    }

    public AhaKeyResponseParser.DeviceCapabilities queryDeviceCapabilities() throws Exception {
        if (capabilityTimeoutSession == activeSession) {
            // Older firmware (e.g. official v1.1.0) has no 0x9F; do not wait
            // another 15 s on every settings page for the same connection.
            return null;
        }
        lockDeviceTransaction();
        try {
            if (capabilityTimeoutSession == activeSession) {
                // Another caller timed out while this one waited for the channel.
                return null;
            }
            pendingNotifyFrame = null;
            sendCommand(AhaKeyProtocol.queryCapabilities());
            long session = activeSession;
            byte[] frame;
            try {
                frame = waitForResponse(AhaKeyProtocol.CMD_QUERY_CAPABILITIES);
            } catch (Exception e) {
                // Older firmware (e.g. official v1.1.0) does not answer 0x9F;
                // newer firmware always does. Remember the outcome so later
                // guarded commands do not wait for another timeout.
                if (activeSession == session) {
                    protocolCheckedSession = session;
                    if (!(e instanceof DeviceCommandException)) capabilityTimeoutSession = session;
                }
                throw e;
            }
            if (activeSession == session) {
                if (AhaKeyResponseParser.isFirmwareCatalogKeyResponse(frame)) {
                    if (catalogFirmwareSession != session) {
                        logger.warn("Keyboard runs newer catalog-key firmware; "
                            + "0x93-0x9D commands of this client are disabled for this connection");
                    }
                    catalogFirmwareSession = session;
                }
                protocolCheckedSession = session;
            }
            if (AhaKeyResponseParser.isFirmwareCatalogKeyResponse(frame)) {
                // Not a capability record; parsing it would yield a bogus version.
                return null;
            }
            AhaKeyResponseParser.CommandResponse parsed = AhaKeyResponseParser.parseCommandResponse(frame);
            return parsed == null || parsed.status() != 0
                ? null
                : AhaKeyResponseParser.parseDeviceCapabilities(parsed.payload());
        } finally {
            requestLock.unlock();
        }
    }

    public int readStandbyTimeoutMinutes() throws Exception {
        lockDeviceTransaction();
        try {
            pendingNotifyFrame = null;
            sendCommand(AhaKeyProtocol.queryStandbyTimeout());
            byte[] frame = waitForResponse(AhaKeyProtocol.CMD_STANDBY_TIMEOUT);
            AhaKeyResponseParser.CommandResponse parsed = AhaKeyResponseParser.parseCommandResponse(frame);
            Integer minutes = parsed == null
                ? null
                : AhaKeyResponseParser.parseStandbyTimeoutMinutes(parsed.payload());
            if (minutes == null) {
                throw new IOException(localize("待机时间响应格式无效"));
            }
            return minutes;
        } finally {
            requestLock.unlock();
        }
    }

    public AhaKeyResponseParser.VoiceKeyConfig readVoiceKeyConfig() throws Exception {
        requireLegacyCommandSet("voice key config (0x97)");
        lockDeviceTransaction();
        try {
            pendingNotifyFrame = null;
            sendCommand(AhaKeyProtocol.queryVoiceKeyConfig());
            // The set-config ACK and the query response share command 0x97.
            // BLE may deliver a delayed empty ACK after this query was sent;
            // ignore it and wait for the response that carries the config.
            byte[] frame = waitForResponse(AhaKeyProtocol.CMD_VOICE_KEY_CONFIG, 4);
            AhaKeyResponseParser.CommandResponse parsed =
                AhaKeyResponseParser.parseCommandResponse(frame);
            if (parsed == null || parsed.status() != 0) {
                throw new IOException(localize("设备未返回有效的语音键配置"));
            }
            AhaKeyResponseParser.VoiceKeyConfig config =
                AhaKeyResponseParser.parseVoiceKeyConfig(parsed.payload());
            if (config == null) {
                throw new IOException(localize("语音键配置回读格式无效，请重新连接 BLE 后重试"));
            }
            return config;
        } finally {
            requestLock.unlock();
        }
    }

    public void setStandbyTimeoutMinutes(int minutes) throws Exception {
        sendCommandExpecting(
            AhaKeyProtocol.setStandbyTimeoutMinutes(minutes),
            AhaKeyProtocol.CMD_STANDBY_TIMEOUT
        );
    }

    /**
     * 原子执行待机时间设置、Flash 保存和回读校验。
     * 整个事务持有 requestLock，防止状态轮询或其他命令插入三个步骤之间。
     */
    public int setSaveAndVerifyStandbyTimeoutMinutes(int minutes) throws Exception {
        lockDeviceTransaction();
        try {
            pendingNotifyFrame = null;
            sendCommand(AhaKeyProtocol.setStandbyTimeoutMinutes(minutes));
            waitForResponse(AhaKeyProtocol.CMD_STANDBY_TIMEOUT);

            pendingNotifyFrame = null;
            sendCommand(AhaKeyProtocol.saveConfig());
            waitForResponse(AhaKeyProtocol.CMD_SAVE_CONFIG);

            pendingNotifyFrame = null;
            sendCommand(AhaKeyProtocol.queryStandbyTimeout());
            byte[] frame = waitForResponse(AhaKeyProtocol.CMD_STANDBY_TIMEOUT);
            AhaKeyResponseParser.CommandResponse parsed = AhaKeyResponseParser.parseCommandResponse(frame);
            Integer verifiedMinutes = parsed == null
                ? null
                : AhaKeyResponseParser.parseStandbyTimeoutMinutes(parsed.payload());
            if (verifiedMinutes == null) {
                throw new IOException(localize("保存后的待机时间响应格式无效"));
            }
            if (verifiedMinutes != minutes) {
                throw new IOException(
                    localize("待机时间回读校验失败，期望 ") + minutes + localize("，实际 ") + verifiedMinutes
                );
            }
            return verifiedMinutes;
        } finally {
            requestLock.unlock();
        }
    }

    /**
     * Requests the USB-only factory reset. After the acknowledgement, the
     * device reboots and callers must wait for disconnect and reconnect.
     */
    public void factoryReset() throws Exception {
        requireLegacyCommandSet("factory reset (0x96)");
        if (!isUsbConnected()) {
            throw new IOException("Factory reset requires a USB connection");
        }
        sendCommandExpecting(
            AhaKeyProtocol.factoryReset(),
            AhaKeyProtocol.CMD_FACTORY_RESET
        );
    }

    /**
     * Sends a physical CMD_QUERY_STATUS request. Returns false when the
     * request transaction cannot start; callers must not wait for freshness
     * in that case.
     */
    public boolean queryStatus() {
        if (recoveryPending.get() || recoveryInFlight.get()
            || userDisconnecting || shuttingDown) {
            clearApprovalCache();
            scheduleTransportRecoveryIfRequired();
            return false;
        }
        if (!tryLockDeviceTransaction(STATUS_POLL_TIMEOUT_MS)) {
            return false;
        }
        boolean fresh;
        try {
            fresh = physicalStatusFreshness.queryAndWait(
                STATUS_POLL_TIMEOUT_MS,
                statusQuerySender,
                () -> lastStatusUpdateTime > 0 && cachedStatus.isConnected(),
                () -> {}
            );
            if (!fresh && physicalStatusFreshness.requiresRecovery()) {
                recoveryPending.set(true);
            }
        } finally {
            requestLock.unlock();
        }
        if (!fresh) {
            clearApprovalCache();
            scheduleTransportRecoveryIfRequired();
        }
        return fresh;
    }

    /**
     * Verifies the complete software/firmware contract for the current transport
     * session. A firmware version by itself is intentionally insufficient.
     */
    /**
     * True when the connected keyboard answered 0x9F with a firmware catalog key.
     * That firmware uses 0x97-0x9D for different features, so this client's
     * commands in that range must not be sent to it.
     */
    /** The keyboard answered a command with a non-zero status (it received and rejected it). */
    public static final class DeviceCommandException extends IOException {
        private final byte command;
        private final int status;

        DeviceCommandException(byte command, int status, String message) {
            super(message);
            this.command = command;
            this.status = status;
        }

        public byte command() { return command; }
        public int status() { return status; }
    }

    /** True when this connection's firmware did not answer 0x9F (older firmware). */
    public boolean lacksCapabilityQuery() {
        return capabilityTimeoutSession == activeSession;
    }

    public boolean isCatalogKeyFirmware() {
        return catalogFirmwareSession == activeSession;
    }

    /**
     * Blocks commands 0x93-0x9D on newer firmware. Older firmware, including
     * versions that do not answer 0x9F at all, keeps working as before.
     */
    private void requireLegacyCommandSet(String feature) throws IOException {
        long session = activeSession;
        if (protocolCheckedSession != session) {
            // Another thread may be probing right now; wait for the channel and
            // check again so the probe (and its timeout) happens only once.
            lockDeviceTransaction();
            try {
                if (protocolCheckedSession != session) {
                    try {
                        queryDeviceCapabilities();
                    } catch (Exception e) {
                        logger.debug("0x9F not answered before {}: {}", feature, e.getMessage());
                    }
                    if (activeSession == session) protocolCheckedSession = session;
                }
            } finally {
                requestLock.unlock();
            }
        }
        if (catalogFirmwareSession == session) {
            throw new IOException("This keyboard runs newer firmware that this client version "
                + "does not support for " + feature + "; nothing was sent");
        }
    }

    public AhaKeyResponseParser.DeviceCapabilities requireStabilizedDeviceContract()
            throws Exception {
        long session = activeSession;
        AhaKeyResponseParser.DeviceCapabilities cached = stabilizedCapabilities;
        if (stabilizedContractSession == session && cached != null) {
            return cached;
        }
        AhaKeyResponseParser.DeviceCapabilities capabilities = queryDeviceCapabilities();
        FirmwareCapabilities.requireStabilizedContract(capabilities);
        if (activeSession != session) {
            throw new IOException("Transport session changed while validating device capabilities");
        }
        stabilizedCapabilities = capabilities;
        stabilizedContractSession = session;
        return capabilities;
    }

    private boolean sendPhysicalStatusQuery(java.util.function.LongConsumer markPhysicalWrite) {
        try {
            // Mark the time the write starts, not when it returns: a USB HID
            // write can return after the keyboard has already answered, and
            // that answer must still count as fresh.
            if (ensureUsbConnected()) {
                long writeStartedAt = System.nanoTime();
                usbTransport.sendCommand(AhaKeyProtocol.queryDeviceStatus());
                markPhysicalWrite.accept(writeStartedAt);
                return true;
            }
            long writeStartedAt = System.nanoTime();
            writeBle(AhaKeyProtocol.queryDeviceStatus(), false);
            markPhysicalWrite.accept(writeStartedAt);
            return true;
        } catch (IOException e) {
            callback.onError(localize("查询设备状态失败: ") + e.getMessage());
            return false;
        }
    }

    /**
     * 查询设备实时状态并等待响应刷新缓存，最多等待 {@code timeoutMs} 毫秒。
     * 用于在读取 switchState 之前确保缓存是最新的。
     */
    public boolean queryStatusAndWait(long timeoutMs) {
        approvalQueryStatus.remove();
        if (recoveryPending.get() || recoveryInFlight.get()
            || userDisconnecting || shuttingDown) {
            clearApprovalCache();
            scheduleTransportRecoveryIfRequired();
            return false;
        }
        if (!tryLockDeviceTransaction(timeoutMs)) {
            clearApprovalCache();
            return false;
        }
        boolean fresh;
        try {
            fresh = physicalStatusFreshness.queryAndWait(
                timeoutMs,
                statusQuerySender,
                () -> lastStatusUpdateTime > 0 && cachedStatus.isConnected(),
                () -> approvalQueryStatus.set(copyApprovalStatus(acceptedPhysicalStatus))
            );
            if (!fresh && physicalStatusFreshness.requiresRecovery()) {
                recoveryPending.set(true);
            }
        } finally {
            requestLock.unlock();
        }
        if (!fresh) {
            clearApprovalCache();
            scheduleTransportRecoveryIfRequired();
            logger.warn("queryStatusAndWait: {}ms 内未收到已连接设备的新状态", timeoutMs);
            return false;
        }
        logger.debug("queryStatusAndWait: 状态已刷新 switchState={}", cachedStatus.getSwitchState());
        return true;
    }

    public void updateState(byte state) {
        try {
            updateStateOrThrow(state);
        } catch (Exception e) {
            callback.onError(localize("发送状态更新失败: ") + e.getMessage());
        }
    }

    public void updateStateOrThrow(byte state) throws Exception {
        sendCommandExpecting(AhaKeyProtocol.updateState(state), AhaKeyProtocol.CMD_UPDATE_STATE);
    }

    public void setLightEffect(byte effectCode) throws Exception {
        sendCommandExpecting(AhaKeyProtocol.setLightEffect(effectCode), AhaKeyProtocol.CMD_SET_LIGHT_EFFECT);
    }

    public void setLightBrightness(int brightness) throws Exception {
        sendCommandExpecting(AhaKeyProtocol.setLightBrightness(brightness), AhaKeyProtocol.CMD_SET_LIGHT_BRIGHTNESS);
    }

    public void setAiLightConfig(int mode, byte[] effectCodes) throws Exception {
        sendCommandExpecting(AhaKeyProtocol.setAiLightConfig(mode, effectCodes), AhaKeyProtocol.CMD_SET_AI_LIGHT_CONFIG);
    }

    public boolean setWorkMode(int mode) {
        try {
            sendCommandExpecting(AhaKeyProtocol.setWorkMode(mode), AhaKeyProtocol.CMD_SET_WORK_MODE);
            return true;
        } catch (Exception e) {
            callback.onError(localize("切换键盘模式失败: ") + e.getMessage());
            return false;
        }
    }

    public AhaKeyResponseParser.AiOledState readAiOledState(int mode, int asset) throws Exception {
        requireLegacyCommandSet("AI OLED state (0x94)");
        lockDeviceTransaction();
        try {
            pendingNotifyFrame = null;
            sendCommand(AhaKeyProtocol.readAiOledPicture(mode, asset));
            byte[] frame = waitForResponse(AhaKeyProtocol.CMD_READ_AI_OLED_CONFIG, 10);
            AhaKeyResponseParser.CommandResponse parsed = AhaKeyResponseParser.parseCommandResponse(frame);
            return parsed == null ? null : AhaKeyResponseParser.parseAiOledState(parsed.payload());
        } finally {
            requestLock.unlock();
        }
    }

    public int queryWorkMode() throws Exception {
        requireLegacyCommandSet("mode sync (0x9B)");
        lockDeviceTransaction();
        try {
            pendingNotifyFrame = null;
            sendCommand(AhaKeyProtocol.queryModeSync());
            byte[] frame = waitForResponse(AhaKeyProtocol.CMD_MODE_SYNC, 2);
            var parsed = AhaKeyResponseParser.parseCommandResponse(frame);
            var mode = parsed == null ? null : AhaKeyResponseParser.parseModeSync(parsed.payload());
            if (mode == null || mode.mode() < 0 || mode.mode() > 3) {
                throw new IOException(localize("设备模式响应无效"));
            }
            return mode.mode();
        } finally {
            requestLock.unlock();
        }
    }

    public int queryTaskDisplayMode() throws Exception {
        requireLegacyCommandSet("task display mode (0x98)");
        lockDeviceTransaction();
        try {
            pendingNotifyFrame = null;
            sendCommand(AhaKeyProtocol.queryTaskDisplayMode());
            byte[] frame = waitForResponse(AhaKeyProtocol.CMD_TASK_LIGHT_MODE, 1);
            var parsed = AhaKeyResponseParser.parseCommandResponse(frame);
            if (parsed == null || parsed.payload().length < 1) throw new IOException(localize("任务灯效响应无效"));
            return parsed.payload()[0] & 0xFF;
        } finally {
            requestLock.unlock();
        }
    }

    public void setTaskDisplayMode(int mode) throws Exception {
        requireLegacyCommandSet("task display mode (0x98)");
        sendCommandExpecting(AhaKeyProtocol.setTaskDisplayMode(mode), AhaKeyProtocol.CMD_TASK_LIGHT_MODE);
        sendCommandExpecting(AhaKeyProtocol.saveConfig(), AhaKeyProtocol.CMD_SAVE_CONFIG);
    }

    public void updateTaskSlot(int slot, int profile, int state, boolean foreground) throws Exception {
        requireLegacyCommandSet("task slot update (0x99)");
        sendCommandExpecting(AhaKeyProtocol.updateTaskSlot(slot, profile, state, foreground),
            AhaKeyProtocol.CMD_TASK_SLOT_UPDATE);
    }

    public void sendTaskHeartbeat() throws Exception {
        requireLegacyCommandSet("task heartbeat (0x9A)");
        sendCommandExpecting(AhaKeyProtocol.taskHeartbeat(), AhaKeyProtocol.CMD_TASK_HEARTBEAT);
    }

    public AhaKeyResponseParser.GifLayout queryGifLayout() throws Exception {
        requireLegacyCommandSet("GIF layout (0x9C)");
        lockDeviceTransaction();
        try {
            pendingNotifyFrame = null;
            sendCommand(AhaKeyProtocol.queryGifLayout());
            byte[] frame = waitForResponse(AhaKeyProtocol.CMD_GIF_LAYOUT, 8);
            var parsed = AhaKeyResponseParser.parseCommandResponse(frame);
            return parsed == null ? null : AhaKeyResponseParser.parseGifLayout(parsed.payload());
        } finally {
            requestLock.unlock();
        }
    }

    public boolean isConnected() {
        return isConnected;
    }

    public boolean isScanning() {
        return isScanning;
    }

    public DeviceStatus getCachedStatus() {
        return cachedStatus;
    }

    void reportDeviceError(String message) {
        callback.onError(message);
    }

    public boolean isUsbConnected() {
        return usbTransport.isOpen() && usbReady;
    }

    /** True while a Bluetooth session is open and its link is up. */
    public boolean isBleSessionActive() {
        return isConnected && bleSessionOpen && bleReceiver > 0 && bleLink.isLinkUp();
    }

    /** The last reason the keyboard could not be connected, or null when connected. */
    public ConnectionProblem getLastProblem() {
        return lastProblem;
    }

    /** True while either transport can still be polled for device changes. */
    public boolean isTransportSessionActive() {
        return isUsbConnected()
            || isBleSessionActive();
    }

    /**
     * Post-flash readiness requires a status frame from the currently active
     * transport, not merely an open USB handle or TCP bridge socket. The
     * status timestamp is reset whenever a transport session changes.
     */
    public boolean isReadyForPostFlashVerification() {
        TransportStatusSnapshot snapshot = transportStatusSnapshot;
        return isTransportSessionActive()
            && snapshot.connected()
            && snapshot.statusSequence() > 0
            && snapshot.lastStatusAtNanos() > 0;
    }

    public String selectPreferredTransport() throws IOException {
        if (ensureUsbConnected()) {
            return "USB";
        }
        if (isBleSessionActive()) {
            return "BLE";
        }
        throw new IOException("Device is not connected");
    }

    public long getLastStatusUpdateTime() {
        return lastStatusUpdateTime;
    }

    /**
     * Returns a session-local sequence for accepted physical status frames.
     * Unlike wall-clock milliseconds this cannot collapse two updates that
     * happen in the same millisecond.
     */
    public long getStatusUpdateSequence() {
        return statusUpdateSequence.get();
    }

    /** Returns one atomic view of the current transport/session status. */
    public TransportStatusSnapshot getTransportStatusSnapshot() {
        return transportStatusSnapshot;
    }

    DeviceStatus getApprovalQueryStatus() {
        return approvalQueryStatus.get();
    }

    boolean isRecoveryInFlight() {
        return recoveryInFlight.get();
    }

    boolean isRecoveryPending() {
        return recoveryPending.get();
    }

    public <T> T executeDeviceTransaction(DeviceTransaction<T> operation)
        throws Exception {
        lockDeviceTransaction();
        try {
            return operation.execute();
        } finally {
            requestLock.unlock();
        }
    }

    private void lockDeviceTransaction() throws IOException {
        if (!tryLockDeviceTransaction(RESPONSE_TIMEOUT_MS)) {
            throw new IOException(recoveryPending.get() || recoveryInFlight.get()
                ? localize("设备连接正在恢复，本次操作未开始")
                : localize("设备事务繁忙，本次操作未开始"));
        }
    }

    private boolean tryLockDeviceTransaction(long timeoutMillis) {
        if (timeoutMillis <= 0 || recoveryPending.get() || recoveryInFlight.get()
            || userDisconnecting || shuttingDown) {
            return false;
        }
        boolean locked = false;
        try {
            locked = requestLock.tryLock(timeoutMillis, TimeUnit.MILLISECONDS);
            if (!locked) {
                return false;
            }
            if (recoveryPending.get() || recoveryInFlight.get()
                || userDisconnecting || shuttingDown) {
                requestLock.unlock();
                return false;
            }
            return true;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            if (locked) {
                requestLock.unlock();
            }
            return false;
        }
    }

    private long beginTransportSession() {
        long receiver = receiverSequence.incrementAndGet();
        activateTransportSession(receiver);
        return receiver;
    }

    private void activateTransportSession(long receiver) {
        activeReceiver = receiver;
        invalidateApprovalState();
    }

    private void invalidateReceivers() {
        activeReceiver = receiverSequence.incrementAndGet();
    }

    private void invalidateApprovalState() {
        activeSession = sessionSequence.incrementAndGet();
        stabilizedCapabilities = null;
        stabilizedContractSession = -1;
        protocolCheckedSession = -1;
        catalogFirmwareSession = -1;
        capabilityTimeoutSession = -1;
        physicalStatusFreshness.invalidateSession(activeSession);
        clearApprovalCache();
        lastStatusUpdateNanos = 0;
        transportStatusSnapshot = new TransportStatusSnapshot(
            activeSession, activeReceiver, 0, 0, false);
        responseLock.lock();
        try {
            pendingNotifyFrame = null;
            responseReady.signalAll();
        } finally {
            responseLock.unlock();
        }
        Runnable listener = transportSessionInvalidationListener;
        if (listener != null) {
            listener.run();
        }
    }

    private void clearApprovalCache() {
        acceptedPhysicalStatus = null;
        approvalQueryStatus.remove();
        lastStatusUpdateTime = 0;
        lastStatusUpdateNanos = 0;
        statusUpdateSequence.set(0);
        cachedStatus.setSwitchState(-1);
    }

    private void scheduleTransportRecoveryIfRequired() {
        long now = System.nanoTime();
        long lastStarted = lastRecoveryStartedNanos.get();
        if (!(recoveryPending.get() || physicalStatusFreshness.requiresRecovery())
            || userDisconnecting || shuttingDown
            || !recoveryInFlight.compareAndSet(false, true)) {
            return;
        }
        recoveryPending.set(true);
        logger.warn("Scheduling transport recovery: session={}, receiver={}, bleLink={}, "
                + "lastStatusUpdateTime={}, failures={}, freshness={}",
            activeSession, activeReceiver, bleLinkConnected, lastStatusUpdateTime,
            consecutiveConnectFailures.get(), physicalStatusFreshness.diagnostics());
        invalidateReceivers();
        invalidateApprovalState();
        recoveringTransport = true;
        cachedStatus.setConnected(false);
        cachedStatus.setTransport("NONE");
        cachedStatus.setDeviceName("");
        cachedStatus.setBatteryLevel(-1);
        callback.onStatusReceived(cachedStatus);
        callback.onDisconnected();
        long backoffMillis = recoveryBackoffMillis(consecutiveConnectFailures.get());
        recoveryExecutor.execute(() -> {
            boolean recovered = false;
            try {
                long elapsed = lastStarted == 0 ? Long.MAX_VALUE : now - lastStarted;
                long backoffNanos = TimeUnit.MILLISECONDS.toNanos(backoffMillis);
                long delayNanos = elapsed >= backoffNanos ? 100_000_000L
                    : backoffNanos - elapsed;
                sleepUntilWoken(delayNanos);
                if (!userDisconnecting && !shuttingDown) {
                    if (!requestLock.tryLock(RESPONSE_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                        throw new IllegalStateException(
                            "Timed out waiting for the active device transaction to finish");
                    }
                    try {
                        lastRecoveryStartedNanos.set(System.nanoTime());
                        recoveryAction.run();
                        recovered = true;
                    } finally {
                        requestLock.unlock();
                    }
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException exception) {
                logger.warn("Transport recovery failed: {}", exception.getMessage());
            } finally {
                if (recovered) {
                    recoveryPending.set(false);
                }
                recoveringTransport = false;
                recoveryInFlight.set(false);
                if (!recovered && recoveryPending.get()
                    && !userDisconnecting && !shuttingDown) {
                    scheduleTransportRecoveryIfRequired();
                }
            }
        });
    }

    /** 2, 4, 8, 16 and then 30 seconds between reconnect attempts. */
    static long recoveryBackoffMillis(int consecutiveFailures) {
        int doublings = Math.min(5, Math.max(0, consecutiveFailures - 1));
        return Math.min(MAX_RECOVERY_BACKOFF_MS, RECOVERY_BACKOFF_MS << doublings);
    }

    private void sleepUntilWoken(long delayNanos) throws InterruptedException {
        long deadline = System.nanoTime() + delayNanos;
        synchronized (recoveryWake) {
            while (!recoveryWakeRequested) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) break;
                TimeUnit.NANOSECONDS.timedWait(recoveryWake, remaining);
            }
            recoveryWakeRequested = false;
        }
    }

    /** Ends the wait before a scheduled reconnect (user pressed Connect, or shutdown). */
    private void wakeRecovery() {
        synchronized (recoveryWake) {
            recoveryWakeRequested = true;
            recoveryWake.notifyAll();
        }
    }

    private void rebuildTransportSession() {
        if (userDisconnecting || shuttingDown) {
            return;
        }
        logger.warn("Rebuilding transport session");
        ConnectionLog.event(ConnectionLog.Level.WARN, "키보드에 다시 연결해요.");
        isConnected = false;
        isScanning = true;
        usbTransport.close();
        closeBleOnly();
        if (!userDisconnecting && !shuttingDown) {
            if (!openPreferredTransport(System.currentTimeMillis())) {
                throw new IllegalStateException("No USB or BLE transport could be rebuilt");
            }
        } else {
            isScanning = false;
        }
    }

    static boolean isDeviceReadyForUi(boolean usbConnected, DeviceStatus status) {
        if (usbConnected) {
            return status == null || !status.isConnectionReadinessKnown()
                || status.isUsbConfigReady();
        }
        if (status == null) {
            return false;
        }
        // A fresh protocol status through the BLE bridge proves that the
        // configuration channel is usable. HID readiness is kept as a
        // diagnostic signal but does not block configuration or the main UI.
        // Legacy firmware has no readiness flags, so its fresh status frame is
        // sufficient as well.
        return !status.isConnectionReadinessKnown()
            || status.isBleLinkConnected();
    }

    /** After USB is unplugged, asks the kept Bluetooth session for a fresh status. */
    private void refreshBleStatusAsync() {
        Thread refresh = new Thread(this::queryStatus, "ble-status-after-usb");
        refresh.setDaemon(true);
        refresh.start();
    }

    private boolean tryConnectUsb() {
        try {
            if (!usbPresent.getAsBoolean()) {
                return false;
            }
            return openAndVerifyUsb("USB连接成功");
        } catch (Exception e) {
            logger.warn("USB HID connect failed: {}", e.getMessage());
            closeUsbCandidate();
            return false;
        }
    }

    private boolean ensureUsbConnected() {
        if (isUsbConnected()) {
            return true;
        }
        if (usbTransport.isOpen() || userDisconnecting || shuttingDown
            || !usbCandidateInFlight.compareAndSet(false, true)) {
            return false;
        }
        try {
            if (!usbPresent.getAsBoolean()) {
                return false;
            }
            return openAndVerifyUsb("USB HID reconnect succeeded");
        } catch (Exception e) {
            logger.warn("USB HID reconnect failed: {}", e.getMessage());
            closeUsbCandidate();
            return false;
        } finally {
            usbCandidateInFlight.set(false);
        }
    }

    /**
     * Opens one immutable USB candidate and proves readiness before promoting it.
     * A live BLE session remains active throughout candidate verification.
     */
    private boolean openAndVerifyUsb(String logMessage) throws Exception {
        usbReady = false;
        TransportSessionToken fallback = isBleSessionActive()
            ? new TransportSessionToken(TransportKind.BLE, activeSession, activeReceiver)
            : null;
        long receiver = receiverSequence.incrementAndGet();
        AtomicReference<UsbCandidateStatus> candidateStatus = new AtomicReference<>();
        usbTransport.open(
            (frame, receivedAtNanos) -> {
                if (usbReady && receiver == activeReceiver) {
                    acceptUsbFrame(frame, receivedAtNanos, receiver);
                    return;
                }
                DeviceStatus status = AhaKeyProtocol.isValidFrame(frame)
                    ? AhaKeyProtocol.parseDeviceStatus(frame) : null;
                if (status != null && isDeviceReadyForUi(true, status)) {
                    candidateStatus.compareAndSet(null,
                        new UsbCandidateStatus(status, receivedAtNanos));
                }
            },
            () -> handleUsbDisconnected(receiver)
        );
        isScanning = true;
        usbTransport.sendCommand(AhaKeyProtocol.queryDeviceStatus());
        long deadline = System.nanoTime()
            + TimeUnit.MILLISECONDS.toNanos(usbReadyTimeoutMillis);
        while (System.nanoTime() < deadline) {
            UsbCandidateStatus ready = candidateStatus.get();
            if (ready != null) {
                if (userDisconnecting || shuttingDown) {
                    throw new IOException("USB HID candidate was cancelled");
                }
                if (fallback != null && !tokenMatchesBleFallback(fallback)) {
                    throw new IOException("BLE fallback changed while verifying USB HID");
                }
                promoteUsbCandidate(receiver, ready, logMessage);
                return true;
            }
            Thread.sleep(20);
        }
        throw new IOException("USB HID status readiness timeout");
    }

    private boolean tokenMatchesBleFallback(TransportSessionToken token) {
        return token != null && token.transport() == TransportKind.BLE
            && token.epoch() == activeSession && token.receiver() == activeReceiver
            && isBleSessionActive() && !usbReady;
    }

    private void promoteUsbCandidate(long receiver, UsbCandidateStatus ready,
                                     String logMessage) {
        int bleBattery = cachedStatus.getBatteryLevel();
        activateTransportSession(receiver);
        long session = activeSession;
        usbReady = true;
        isConnected = true;
        isScanning = false;
        DeviceStatus status = ready.status();
        status.setConnected(true);
        status.setDeviceName("AhaKey USB");
        status.setTransport("USB");
        status.setBatteryLevel(bleBattery);
        cachedStatus = status;
        lastStatusUpdateTime = System.currentTimeMillis();
        lastStatusUpdateNanos = ready.receivedAtNanos();
        long acceptedSequence = statusUpdateSequence.incrementAndGet();
        transportStatusSnapshot = new TransportStatusSnapshot(
            session, receiver, acceptedSequence, ready.receivedAtNanos(), true);
        physicalStatusFreshness.recordPhysicalStatus(
            ready.receivedAtNanos(), session, true,
            () -> acceptedPhysicalStatus = copyApprovalStatus(status));
        callback.onConnected();
        callback.onStatusReceived(status);
        logger.info("{}", logMessage);
    }

    private record UsbCandidateStatus(DeviceStatus status, long receivedAtNanos) {}

    private void closeUsbCandidate() {
        usbReady = false;
        usbTransport.close();
        isScanning = false;
    }

    private void handleUsbDisconnected(long receiver) {
        if (receiver != activeReceiver) {
            return;
        }
        usbReady = false;
        logger.info("USB HID disconnected; preparing BLE fallback");
        ConnectionLog.event(ConnectionLog.Level.WARN, "USB 연결이 끊겼어요. 블루투스로 바꿔 연결해요.");
        cachedStatus.setConnected(false);
        cachedStatus.setTransport("NONE");
        cachedStatus.setDeviceName("");
        // Keep the BLE bridge alive while USB is preferred.  When USB is
        // removed, ask that existing session for its current device state
        // instead of tearing it down and creating a visible disconnect gap.
        if (bleSessionOpen && bleReceiver > 0 && bleLink.isLinkUp()) {
            activateTransportSession(bleReceiver);
            callback.onStatusReceived(cachedStatus);
            refreshBleStatusAsync();
            return;
        }

        invalidateReceivers();
        invalidateApprovalState();

        isConnected = false;
        isScanning = false;
        callback.onDisconnected();

        if (userDisconnecting || recoveringTransport) {
            return;
        }
        recoveringTransport = true;
        Thread fallbackThread = new Thread(() -> {
            try {
                Thread.sleep(250);
                if (!userDisconnecting && !usbPresent.getAsBoolean()) {
                    connectInternal();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                recoveringTransport = false;
            }
        }, "usb-to-ble-fallback");
        fallbackThread.setDaemon(true);
        fallbackThread.start();
    }
    /** Writes one frame over Bluetooth: 0x7343 for commands, 0x7341 for data. */
    private void writeBle(byte[] data, boolean bulk) throws IOException {
        if (!bleSessionOpen) {
            throw new IOException(localize("BLE 桥未连接"));
        }
        ConnectionLog.tx("BLE", bulk ? BleTcpPacket.WRITE_DATA : BleTcpPacket.WRITE_COMMAND, data);
        if (bulk) {
            bleLink.writeData(data);
        } else {
            bleLink.writeCommand(data);
        }
    }

    private byte[] waitForResponse(byte expectedCmd) throws Exception {
        return waitForResponse(expectedCmd, 0, requiredRequestToken());
    }

    private byte[] waitForResponse(byte expectedCmd, int minimumPayloadBytes)
        throws Exception {
        return waitForResponse(expectedCmd, minimumPayloadBytes,
            requiredRequestToken());
    }

    private TransportSessionToken requiredRequestToken() throws IOException {
        TransportSessionToken token = requestTransportToken.get();
        if (token == null) {
            throw new IOException("Device response wait has no transport session token");
        }
        return token;
    }

    private byte[] waitForResponse(
        byte expectedCmd,
        int minimumPayloadBytes,
        TransportSessionToken token
    ) throws Exception {
        logger.debug("开始等待响应 0x{}", Integer.toHexString(expectedCmd & 0xFF));
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(
            responseTimeoutOverrideMs > 0 ? responseTimeoutOverrideMs : RESPONSE_TIMEOUT_MS);

        responseLock.lock();
        try {
            while (true) {
                if (!tokenMatchesActiveSession(token)) {
                    throw new IOException(
                        "Transport session changed while waiting for device response");
                }

                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    throw new IOException(
                        localize("等待设备响应 0x")
                            + Integer.toHexString(expectedCmd & 0xFF)
                            + localize(" 超时")
                    );
                }
                if (pendingNotifyFrame != null) {
                    PendingResponse pending = pendingNotifyFrame;
                    pendingNotifyFrame = null;
                    if (!token.equals(pending.token())) {
                        logger.debug("Ignoring device response from another transport session");
                        continue;
                    }
                    byte[] frame = pending.frame();
                    AhaKeyResponseParser.CommandResponse parsed =
                        AhaKeyResponseParser.parseCommandResponse(frame);
                    if (parsed == null) {
                        throw new IOException(localize("无法解析设备响应帧"));
                    }
                    if (parsed.cmd() == expectedCmd) {
                        logger.debug(
                            "收到期望的响应 0x{}",
                            Integer.toHexString(expectedCmd & 0xFF)
                        );
                        if (parsed.status() != 0) {
                            int status = parsed.status() & 0xFF;
                            throw new DeviceCommandException(expectedCmd, status,
                                String.format(localize("命令 0x%02X 失败：%s（错误码 %d）"),
                                    expectedCmd & 0xFF, deviceStatusText(status), status)
                            );
                        }
                        if (!responseHasMinimumPayload(
                            parsed, expectedCmd, minimumPayloadBytes
                        )) {
                            logger.debug(
                                "收到 0x{} 空 ACK，继续等待完整回读数据",
                                Integer.toHexString(expectedCmd & 0xFF)
                            );
                            continue;
                        }
                        return frame;
                    }
                    logger.debug(
                        "收到不匹配的响应 0x{}，期望 0x{}，继续等待",
                        Integer.toHexString(parsed.cmd() & 0xFF),
                        Integer.toHexString(expectedCmd & 0xFF)
                    );
                }
                responseReady.awaitNanos(remaining);
            }
        } finally {
            responseLock.unlock();
        }
    }

    static boolean responseHasMinimumPayload(
        AhaKeyResponseParser.CommandResponse parsed,
        byte expectedCmd,
        int minimumPayloadBytes
    ) {
        return parsed != null
            && parsed.cmd() == expectedCmd
            && parsed.payload() != null
            && parsed.payload().length >= minimumPayloadBytes;
    }

    static String deviceStatusText(int status) {
        return switch (status) {
            case 1 -> localize("参数或数据格式无效");
            case 2 -> localize("地址、分区或范围无效");
            case 3 -> localize("当前固件不支持此命令");
            case 4 -> localize("此操作仅支持 USB");
            case 5 -> localize("外部 Flash 未识别或尚未就绪");
            case 6 -> localize("写入超出实际 Flash 容量");
            case 7 -> localize("Flash 正忙，请稍后重试");
            case 8 -> localize("Flash 写入地址未按 4K 对齐");
            default -> localize("设备返回未知错误");
        };
    }

    /** Called when the link was up and the keyboard dropped it. Same path as a lost transport. */
    private void handleBleLinkDown(String reason, String detail) {
        long receiver = bleReceiver;
        boolean wasOpen = bleSessionOpen;
        bleSessionOpen = false;
        bleReceiver = 0;
        bleLinkConnected = false;
        bleDeviceName = "";
        if (!wasOpen) {
            return;
        }
        logger.warn("[BLE] Bluetooth link dropped: {} {}", reason, detail == null ? "" : detail);
        ConnectionLog.event(ConnectionLog.Level.WARN, "블루투스 연결이 끊겼어요. 다시 연결해요.");
        if (isUsbConnected() || receiver != activeReceiver || userDisconnecting || shuttingDown) {
            return;
        }
        isConnected = false;
        cachedStatus.setConnected(false);
        cachedStatus.setTransport("NONE");
        cachedStatus.setDeviceName("");
        cachedStatus.setBatteryLevel(-1);
        ConnectionProblem problem = ConnectionProblem.of(ProblemCode.LINK_LOST,
            reason + (detail == null ? "" : ": " + detail));
        lastProblem = problem;
        callback.onConnectionProblem(problem, false, consecutiveConnectFailures.get());
        recoveryPending.set(true);
        scheduleTransportRecoveryIfRequired();
    }

    /** Tests only: behaves as if a Bluetooth link to {@code deviceName} just came up. */
    void simulateBleLinkUpForTest(String deviceName) {
        onBleLinkUp(deviceName);
    }

    /**
     * A new Bluetooth link must prove readiness again with a fresh status
     * frame; the previous session's firmware flags are never reused.
     */
    private void onBleLinkUp(String deviceName) {
        boolean wasConnected = bleLinkConnected;
        bleLinkConnected = true;
        bleDeviceName = deviceName == null ? "" : deviceName;
        if (!wasConnected) {
            invalidateApprovalState();
            cachedStatus.setConnectionReadinessKnown(false);
            cachedStatus.setBleLinkConnected(false);
            cachedStatus.setHidInputReady(false);
        }
    }

    void handlePacket(byte type, byte[] data) {
        long receivedAtNanos = System.nanoTime();
        long receiver = activeReceiver;
        long frameSession = activeSession;
        runReceiveEntryHook();
        dispatchPacket(type, data, receivedAtNanos, receiver, frameSession,
            isUsbConnected() ? TransportKind.USB : TransportKind.BLE);
    }

    private boolean tokenMatchesActiveSession(TransportSessionToken token) {
        if (token == null || token.epoch() != activeSession
            || token.receiver() != activeReceiver) {
            return false;
        }
        return switch (token.transport()) {
            case USB -> isUsbConnected();
            case BLE -> isBleSessionActive() && !isUsbConnected();
            case NONE -> false;
        };
    }

    private void handlePacketFromReceiver(byte type, byte[] data, long receiver) {
        long receivedAtNanos = System.nanoTime();
        long frameSession = activeSession;
        runReceiveEntryHook();
        dispatchPacket(type, data, receivedAtNanos, receiver, frameSession,
            TransportKind.BLE);
    }

    private void acceptUsbFrame(
        byte[] data, long receivedAtNanos, long receiver
    ) {
        long frameSession = activeSession;
        runReceiveEntryHook();
        dispatchPacket(
            BleTcpPacket.BLE_NOTIFY, data, receivedAtNanos, receiver, frameSession,
            TransportKind.USB);
    }

    private void runReceiveEntryHook() {
        Runnable hook = receiveEntryHookForTest;
        if (hook != null) {
            hook.run();
        }
    }

    void setReceiveEntryHookForTest(Runnable hook) {
        receiveEntryHookForTest = hook;
    }

    private void dispatchPacket(
        byte type,
        byte[] data,
        long receivedAtNanos,
        long receiver,
        long frameSession,
        TransportKind transportKind
    ) {
        ConnectionLog.rx(transportKind == TransportKind.USB ? "USB" : "BLE", type, data);
        if (receiver != activeReceiver) {
            logger.debug("Ignoring frame from stale transport receiver {}", receiver);
            return;
        }
        if (logger.isDebugEnabled()) {
            byte[] packet = BleTcpPacket.encode(type, data);
            logger.debug("Received {} packet: type=0x{}, length={}, raw={}, payload={}, "
                    + "receivedAtNanos={}, session={}, receiver={}",
                transportKind, Integer.toHexString(type & 0xFF), data == null ? 0 : data.length,
                bytesToHex(packet, packet.length), data == null ? "" : bytesToHex(data, data.length),
                receivedAtNanos, frameSession, receiver);
        }
        switch (type) {
            case BleTcpPacket.BLE_NOTIFY ->
                onBleNotify(data, receivedAtNanos, frameSession, receiver,
                    transportKind);
            default -> {
            }
        }
    }

    private void onBleNotify(
        byte[] data,
        long receivedAtNanos,
        long frameSession,
        long receiver,
        TransportKind transportKind
    ) {
        if (receiver != activeReceiver || frameSession != activeSession) {
            return;
        }
        logger.debug("收到 BLE NOTIFY 通知，数据长度: {}", data.length);
        
        // 打印前16字节的十六进制数据
        StringBuilder hex = new StringBuilder();
        for (int i = 0; i < Math.min(data.length, 16); i++) {
            hex.append(String.format("%02X ", data[i]));
        }
        logger.debug("数据内容(前16字节): {}", hex);
        
        if (!AhaKeyProtocol.isValidFrame(data)) {
            logger.warn("无效的帧格式 - isValidFrame 返回 false");
            // 检查帧头帧尾
            if (data.length >= 4) {
                logger.debug("帧头: {}, 帧尾: {}", 
                    String.format("%02X%02X", data[0], data[1]),
                    String.format("%02X%02X", data[data.length-2], data[data.length-1]));
            }
            return;
        }
        DeviceStatus status = AhaKeyProtocol.parseDeviceStatus(data);
        if (status != null) {
            if (receiver != activeReceiver || frameSession != activeSession) {
                return;
            }
            boolean wasConnected = cachedStatus.isConnected();
            logger.info(
                "Device readiness - bleLink={}, hidInput={}, usbConfig={}, known={}",
                status.isBleLinkConnected(),
                status.isHidInputReady(),
                status.isUsbConfigReady(),
                status.isConnectionReadinessKnown()
            );
            logger.info("解析到设备状态 - 电量: {}, 工作模式: {}, 拨杆状态: {}", 
                status.getBatteryLevel(), 
                status.getWorkMode(), 
                status.getSwitchState());
            if (isUsbConnected()) {
                status.setDeviceName("AhaKey USB");
                status.setTransport("USB");
                // Charging voltage is not a reliable state-of-charge value.
                // Keep the most recent battery percentage learned over BLE.
                status.setBatteryLevel(cachedStatus.getBatteryLevel());
            } else {
                boolean ready = bleLinkConnected && isDeviceReadyForUi(false, status);
                status.setTransport(ready ? "BLE" : "NONE");
                status.setDeviceName(ready
                    ? (bleDeviceName.isBlank() ? "AhaKey BLE" : bleDeviceName)
                    : "");
            }
            status.setConnected(isDeviceReadyForUi(isUsbConnected(), status)
                && (isUsbConnected() || bleLinkConnected));
            cachedStatus = status;
            lastStatusUpdateTime = System.currentTimeMillis();
            lastStatusUpdateNanos = receivedAtNanos;
            long acceptedSequence = statusUpdateSequence.incrementAndGet();
            transportStatusSnapshot = new TransportStatusSnapshot(
                frameSession, receiver, acceptedSequence, receivedAtNanos,
                status.isConnected());
            logger.debug("Physical status parsed: battery={}, signal={}, firmware={}.{}, "
                    + "mode={}, light={}, switch={}, connected={}, lastStatusUpdateTime={}, "
                    + "sequence={}, receivedAtNanos={}, session={}",
                status.getBatteryLevel(), status.getSignal(), status.getFirmwareMain(),
                status.getFirmwareSub(), status.getWorkMode(), status.getLightMode(),
                status.getSwitchState(), status.isConnected(), lastStatusUpdateTime,
                acceptedSequence, receivedAtNanos, frameSession);
            physicalStatusFreshness.recordPhysicalStatus(
                receivedAtNanos,
                frameSession,
                status.isConnected(),
                () -> acceptedPhysicalStatus = copyApprovalStatus(status));
            boolean suppressUsbUi = transportKind == TransportKind.USB && !usbReady;
            if (status.isConnected() && !wasConnected && !suppressUsbUi) {
                callback.onConnected();
            }
            if (!suppressUsbUi) {
                callback.onStatusReceived(status);
            }
            return;
        }
        logger.debug("parseDeviceStatus 返回 null");

        AhaKeyResponseParser.CommandResponse unsolicited =
            AhaKeyResponseParser.parseCommandResponse(data);
        if (unsolicited != null && unsolicited.cmd() == AhaKeyProtocol.CMD_MODE_SYNC
            && unsolicited.payload().length >= 2) {
            AhaKeyResponseParser.ModeSync mode =
                AhaKeyResponseParser.parseModeSync(unsolicited.payload());
            if (mode != null && mode.mode() >= 0 && mode.mode() <= 3) {
                cachedStatus.setWorkMode(mode.mode());
                java.util.function.IntConsumer listener = modeChangeListener;
                if (listener != null) listener.accept(mode.mode());
                callback.onStatusReceived(cachedStatus);
            }
            // A query response still has to wake a pending caller; keyboard-originated
            // events use source=1 and are fully consumed here.
            if (mode != null && mode.source() == 1) return;
        }

        responseLock.lock();
        try {
            pendingNotifyFrame = new PendingResponse(data,
                new TransportSessionToken(transportKind, frameSession, receiver));
            responseReady.signalAll();
            byte receivedCmd = data[2];
            logger.debug("收到响应 0x{}，唤醒等待线程", Integer.toHexString(receivedCmd & 0xFF));
        } finally {
            responseLock.unlock();
        }
    }

    private static DeviceStatus copyApprovalStatus(DeviceStatus source) {
        if (source == null) {
            return null;
        }
        DeviceStatus copy = new DeviceStatus();
        copy.setConnected(source.isConnected());
        copy.setSwitchState(source.getSwitchState());
        copy.setTransport(source.getTransport());
        return copy;
    }

    private static String bytesToHex(byte[] bytes, int len) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < len; i++) {
            sb.append(String.format("%02X", bytes[i]));
        }
        return sb.toString();
    }

}
