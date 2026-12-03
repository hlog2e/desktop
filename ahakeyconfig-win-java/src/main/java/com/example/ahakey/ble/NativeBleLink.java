package com.example.ahakey.ble;

import com.example.ahakey.diagnostics.ConnectionLog;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * {@link BleLink} backed by {@code ahakey_ble.dll}. One thread pulls events
 * from the library: notifications and link drops go to the listener, the
 * rest feed the {@link #connect} call that is waiting for them, and every
 * event is written to the connection log.
 */
public final class NativeBleLink implements BleLink {
    private static final Logger logger = LoggerFactory.getLogger(NativeBleLink.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HexFormat HEX = HexFormat.of();

    /** Time limits, shortened in tests. */
    public record Timing(int scanMillis, Duration adapterWait, Duration scanSlack,
                         Duration connectWait, int commandWriteMillis, int dataWriteMillis) {
        public static final Timing DEFAULT = new Timing(4000, Duration.ofSeconds(8),
            Duration.ofSeconds(10), Duration.ofSeconds(45), 5000, 15000);
    }

    private final Supplier<NativeBleApi> apiFactory;
    private final SavedKeyboardStore savedKeyboards;
    private final Timing timing;
    private final Object connectLock = new Object();
    private final LinkedBlockingQueue<JsonNode> syncEvents = new LinkedBlockingQueue<>();
    private final AtomicLong attempts = new AtomicLong();
    private volatile NativeBleApi api;
    private volatile String openError;
    private volatile Thread eventThread;
    private volatile Listener listener;
    private volatile boolean linkUp;
    private volatile long linkAttempt;
    private volatile boolean closed;

    public NativeBleLink(Supplier<NativeBleApi> apiFactory, SavedKeyboardStore savedKeyboards,
                         Timing timing) {
        this.apiFactory = apiFactory;
        this.savedKeyboards = savedKeyboards;
        this.timing = timing;
    }

    public static NativeBleLink createDefault() {
        return new NativeBleLink(JnaNativeBleApi::new, SavedKeyboardStore.preferences(), Timing.DEFAULT);
    }

    @Override
    public void setListener(Listener listener) {
        this.listener = listener;
    }

    @Override
    public boolean isLinkUp() {
        return linkUp;
    }

    public Optional<SavedKeyboard> savedKeyboard() {
        return savedKeyboards.load();
    }

    @Override
    public ConnectResult connect(ConnectRequest request) throws InterruptedException {
        synchronized (connectLock) {
            NativeBleApi native_ = ensureOpen();
            if (native_ == null) {
                return fail(ConnectionProblem.of(ProblemCode.NATIVE_UNAVAILABLE, openError));
            }
            if (linkUp) {
                linkUp = false;
                native_.request("{\"cmd\":\"disconnect\"}");
            }
            syncEvents.clear();

            // 1. Adapter and radio.
            native_.request("{\"cmd\":\"adapter_state\"}");
            JsonNode adapter = awaitType("adapter", timing.adapterWait());
            if (adapter == null) {
                return fail(ConnectionProblem.of(ProblemCode.ADAPTER_MISSING,
                    "the Bluetooth adapter did not answer"));
            }
            if (!adapter.path("present").asBoolean(false)) {
                return fail(ConnectionProblem.of(ProblemCode.ADAPTER_MISSING, text(adapter, "detail")));
            }
            if (adapter.path("le_supported").isBoolean() && !adapter.path("le_supported").asBoolean()
                || adapter.path("central_supported").isBoolean()
                && !adapter.path("central_supported").asBoolean()) {
                return fail(ConnectionProblem.of(ProblemCode.ADAPTER_MISSING,
                    "the adapter cannot connect to Bluetooth LE devices"));
            }
            String radio = adapter.path("radio").asText("unknown");
            if ("off".equals(radio) || "disabled".equals(radio)) {
                return fail(ConnectionProblem.of(ProblemCode.RADIO_OFF, "radio " + radio));
            }

            // 2. Scan: Windows records plus advertisements.
            native_.request("{\"cmd\":\"scan\",\"ms\":" + timing.scanMillis() + "}");
            List<KeyboardCandidate> reports = new ArrayList<>();
            JsonNode scanDone = collectScan(reports);
            List<KeyboardCandidate> candidates = KeyboardPicker.merge(reports);
            boolean anyLive = candidates.stream().anyMatch(KeyboardCandidate::live);
            if (scanDone != null && !anyLive && scanDone.hasNonNull("watcher_code")) {
                ProblemCode code = ProblemCode.fromNative(scanDone.path("watcher_code").asText());
                if (code == ProblemCode.RADIO_OFF || code == ProblemCode.ADAPTER_MISSING) {
                    return fail(ConnectionProblem.of(code, text(scanDone, "watcher_error")));
                }
            }

            // 3. Pick.
            KeyboardPicker.Decision decision = KeyboardPicker.pick(
                savedKeyboards.load(), candidates, request.preferredAddress());
            if (decision instanceof KeyboardPicker.Choose choose) {
                ConnectionLog.bluetooth(ConnectionLog.Level.INFO,
                    "키보드가 " + choose.candidates().size() + "대 보여서 고를 수 있게 해요.");
                return new NeedsChoice(choose.candidates());
            }
            if (decision instanceof KeyboardPicker.NotFound notFound) {
                String records = notFound.pairedRecords().isEmpty() ? "none"
                    : String.join(", ", notFound.pairedRecords().stream()
                        .map(KeyboardCandidate::displayName).toList());
                return fail(ConnectionProblem.of(ProblemCode.NOT_FOUND,
                    "no AhaKey signal during " + timing.scanMillis() + " ms; Windows records: " + records));
            }
            KeyboardPicker.Connect target = (KeyboardPicker.Connect) decision;
            if (target.addressChanged()) {
                ConnectionLog.bluetooth(ConnectionLog.Level.INFO, "저장된 키보드 주소("
                    + target.previousAddress() + ")가 보이지 않아 " + target.target().displayName()
                    + " [" + target.target().address() + "]에 연결해요.");
            }

            // 4. Connect.
            long attempt = attempts.incrementAndGet();
            ObjectNode connect = JSON.createObjectNode()
                .put("cmd", "connect")
                .put("address", target.target().address())
                .put("name", target.target().name())
                .put("attempt", attempt);
            native_.request(connect.toString());
            JsonNode outcome = awaitAttempt(attempt, timing.connectWait());
            if (outcome == null) {
                native_.request("{\"cmd\":\"disconnect\"}");
                return fail(ConnectionProblem.of(ProblemCode.TIMEOUT,
                    "no connection result within " + timing.connectWait().toSeconds() + " s")
                    .withKeyboard(target.target().address(), target.target().name()));
            }
            if ("failure".equals(outcome.path("type").asText())) {
                ConnectionProblem problem = fromNative(outcome)
                    .withKeyboard(target.target().address(), target.target().name());
                if (target.pairedOnly() && (problem.code() == ProblemCode.UNREACHABLE
                    || problem.code() == ProblemCode.TIMEOUT || problem.code() == ProblemCode.NOT_FOUND)) {
                    problem = problem.withCode(ProblemCode.NOT_FOUND,
                        "no AhaKey signal; the last try used the Windows record");
                }
                return fail(problem);
            }
            String name = outcome.path("name").asText(target.target().name());
            linkAttempt = attempt;
            linkUp = true;
            savedKeyboards.save(new SavedKeyboard(target.target().address(), name, System.currentTimeMillis()));
            KeyboardCandidate keyboard = new KeyboardCandidate(target.target().address(), name,
                target.target().rssi(), target.target().advertising(), target.target().paired(),
                target.target().systemConnected(), target.target().hasConfigService());
            return new Connected(keyboard, target.previousAddress());
        }
    }

    @Override
    public void disconnect() {
        NativeBleApi native_ = api;
        linkUp = false;
        if (native_ != null) {
            native_.request("{\"cmd\":\"disconnect\"}");
        }
    }

    @Override
    public void writeCommand(byte[] frame) throws IOException {
        write(0, frame, timing.commandWriteMillis());
    }

    @Override
    public void writeData(byte[] data) throws IOException {
        write(1, data, timing.dataWriteMillis());
    }

    private void write(int channel, byte[] data, int timeoutMillis) throws IOException {
        NativeBleApi native_ = api;
        if (native_ == null || !linkUp) {
            throw new BleWriteException(ConnectionProblem.of(ProblemCode.NOT_LINKED,
                "the keyboard is not connected over Bluetooth"));
        }
        String json = native_.write(channel, data, timeoutMillis);
        JsonNode outcome;
        try {
            outcome = JSON.readTree(json);
        } catch (IOException malformed) {
            throw new BleWriteException(ConnectionProblem.of(ProblemCode.INTERNAL,
                "unreadable write result: " + json));
        }
        if (outcome.path("ok").asBoolean(false)) {
            return;
        }
        ConnectionProblem problem = fromNative(outcome);
        ConnectionLog.bluetooth(ConnectionLog.Level.WARN, "보내지 못했어요: " + problem.summary()
            + (problem.detail() == null ? "" : " · " + problem.detail()));
        throw new BleWriteException(problem);
    }

    @Override
    public void close() {
        closed = true;
        linkUp = false;
        NativeBleApi native_ = api;
        if (native_ == null) return;
        native_.close();
        Thread thread = eventThread;
        if (thread != null) {
            try {
                thread.join(6000);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        if (thread == null || !thread.isAlive()) {
            native_.free();
        }
        api = null;
    }

    private synchronized NativeBleApi ensureOpen() {
        if (api != null) return api;
        if (closed) {
            openError = "the Bluetooth link was closed";
            return null;
        }
        NativeBleApi candidate = apiFactory.get();
        if (!candidate.open()) {
            openError = candidate.loadError();
            logger.warn("ahakey_ble native library unavailable: {}", openError);
            return null;
        }
        api = candidate;
        Thread thread = new Thread(() -> pumpEvents(candidate), "ble-native-events");
        thread.setDaemon(true);
        eventThread = thread;
        thread.start();
        return candidate;
    }

    private void pumpEvents(NativeBleApi source) {
        while (!closed) {
            String json;
            try {
                json = source.nextEvent(500);
            } catch (RuntimeException failure) {
                logger.warn("Bluetooth event read failed: {}", failure.getMessage());
                continue;
            }
            if (json == null) continue;
            if (NativeBleApi.CLOSED.equals(json)) break;
            try {
                handleEvent(JSON.readTree(json));
            } catch (Exception failure) {
                logger.warn("Bluetooth event ignored ({}): {}", failure.getMessage(), json);
            }
        }
    }

    private void handleEvent(JsonNode event) {
        String type = event.path("type").asText("");
        switch (type) {
            case "notify" -> {
                Listener target = listener;
                byte[] frame = HEX.parseHex(event.path("hex").asText(""));
                if (target != null && linkUp) target.onNotify(frame);
            }
            case "link_down" -> {
                long attempt = event.path("attempt").asLong();
                String reason = event.path("reason").asText("");
                ConnectionLog.bluetooth(ConnectionLog.Level.WARN, "[연결 #" + attempt + "] 연결이 끊겼어요: "
                    + reason + optional(" · ", text(event, "detail")));
                if (attempt == linkAttempt && linkUp && !"closed_by_app".equals(reason)
                    && !"replaced".equals(reason)) {
                    linkUp = false;
                    Listener target = listener;
                    if (target != null) target.onLinkDown(reason, text(event, "detail"));
                }
            }
            case "log" -> ConnectionLog.bluetooth(level(event.path("level").asText("info")),
                event.path("message").asText(""));
            default -> {
                if ("link_up".equals(type) && event.path("attempt").asLong() == attempts.get()) {
                    // Mark the link up before connect() returns so the first
                    // notification after the CCCD write is not dropped.
                    linkAttempt = event.path("attempt").asLong();
                    linkUp = true;
                }
                logEvent(type, event);
                syncEvents.offer(event);
            }
        }
    }

    private JsonNode awaitType(String type, Duration wait) throws InterruptedException {
        long deadline = System.nanoTime() + wait.toNanos();
        while (true) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) return null;
            JsonNode event = syncEvents.poll(remaining, TimeUnit.NANOSECONDS);
            if (event != null && type.equals(event.path("type").asText())) return event;
        }
    }

    private JsonNode collectScan(List<KeyboardCandidate> reports) throws InterruptedException {
        long deadline = System.nanoTime()
            + TimeUnit.MILLISECONDS.toNanos(timing.scanMillis()) + timing.scanSlack().toNanos();
        while (true) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) return null;
            JsonNode event = syncEvents.poll(remaining, TimeUnit.NANOSECONDS);
            if (event == null) continue;
            String type = event.path("type").asText();
            if ("device".equals(type)) {
                String source = event.path("source").asText();
                reports.add(new KeyboardCandidate(
                    event.path("address").asText(),
                    event.path("name").asText(""),
                    event.hasNonNull("rssi") ? event.path("rssi").asInt() : null,
                    "advert".equals(source),
                    "paired".equals(source),
                    "connected".equals(source),
                    event.path("has_config_service").asBoolean(false)));
            } else if ("scan_done".equals(type)) {
                return event;
            }
        }
    }

    private JsonNode awaitAttempt(long attempt, Duration wait) throws InterruptedException {
        long deadline = System.nanoTime() + wait.toNanos();
        while (true) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) return null;
            JsonNode event = syncEvents.poll(remaining, TimeUnit.NANOSECONDS);
            if (event == null) continue;
            String type = event.path("type").asText();
            if (("link_up".equals(type) || "failure".equals(type))
                && event.path("attempt").asLong() == attempt) {
                return event;
            }
        }
    }

    private Failed fail(ConnectionProblem problem) {
        ConnectionLog.bluetooth(ConnectionLog.Level.WARN, "연결하지 못했어요: " + problem.summary()
            + optional(" · ", problem.detail()));
        return new Failed(problem);
    }

    static ConnectionProblem fromNative(JsonNode event) {
        return new ConnectionProblem(
            ProblemCode.fromNative(event.path("code").asText(null)),
            event.path("step").asText(""),
            text(event, "status"),
            event.hasNonNull("protocol_error") ? event.path("protocol_error").asInt() : null,
            text(event, "hresult"),
            text(event, "detail"),
            null, null, null);
    }

    private static void logEvent(String type, JsonNode event) {
        switch (type) {
            case "adapter" -> ConnectionLog.bluetooth(ConnectionLog.Level.INFO,
                event.path("present").asBoolean(false)
                    ? "블루투스 어댑터: 있음, 라디오 " + event.path("radio").asText("unknown")
                        + optional(", LE ", text(event, "le_supported"))
                        + optional(", 주소 ", text(event, "address"))
                    : "블루투스 어댑터를 찾지 못했어요" + optional(": ", text(event, "detail")));
            case "device" -> ConnectionLog.bluetooth(ConnectionLog.Level.INFO, "키보드 발견: "
                + event.path("name").asText("(이름 없음)") + " [" + event.path("address").asText() + "]"
                + optional(" 신호 ", text(event, "rssi")) + (event.hasNonNull("rssi") ? "dBm" : "")
                + " (" + sourceLabel(event.path("source").asText()) + ")");
            case "scan_done" -> ConnectionLog.bluetooth(ConnectionLog.Level.INFO, "블루투스 검색 끝: 신호를 낸 AhaKey "
                + event.path("advert_matches").asInt() + "대, Windows 기록 "
                + event.path("known_matches").asInt() + "개"
                + optional(", 검색 오류 ", text(event, "watcher_error")));
            case "step" -> ConnectionLog.bluetooth(
                event.path("ok").asBoolean(false) ? ConnectionLog.Level.INFO : ConnectionLog.Level.WARN,
                "[연결 #" + event.path("attempt").asLong() + "] " + stepLabel(event.path("step").asText())
                    + (event.path("ok").asBoolean(false) ? " 성공" : " 실패")
                    + " (" + event.path("elapsed_ms").asLong() + "ms)"
                    + optional(" · ", text(event, "status"))
                    + optional(" · ATT ", text(event, "protocol_error"))
                    + optional(" · ", text(event, "hresult"))
                    + optional(" · ", text(event, "detail")));
            case "link_up" -> ConnectionLog.bluetooth(ConnectionLog.Level.INFO,
                "[연결 #" + event.path("attempt").asLong() + "] 연결 완료: " + event.path("name").asText()
                    + " [" + event.path("address").asText() + "] (" + event.path("elapsed_ms").asLong() + "ms)");
            case "failure" -> ConnectionLog.bluetooth(ConnectionLog.Level.WARN,
                "[연결 #" + event.path("attempt").asLong() + "] 실패: " + fromNative(event).summary()
                    + optional(" · ", text(event, "detail")));
            default -> ConnectionLog.bluetooth(ConnectionLog.Level.DEBUG, event.toString());
        }
    }

    private static String stepLabel(String step) {
        return switch (step) {
            case "adapter" -> "어댑터 확인";
            case "scan" -> "검색";
            case "open_device" -> "기기 열기";
            case "session" -> "GATT 세션";
            case "services" -> "서비스 확인";
            case "characteristics" -> "특성 확인";
            case "subscribe" -> "알림 켜기";
            case "write" -> "쓰기";
            default -> step;
        };
    }

    private static String sourceLabel(String source) {
        return switch (source) {
            case "advert" -> "신호";
            case "paired" -> "Windows 페어링 기록";
            case "connected" -> "Windows에 연결됨";
            default -> source;
        };
    }

    private static ConnectionLog.Level level(String level) {
        return switch (level) {
            case "warn" -> ConnectionLog.Level.WARN;
            case "error" -> ConnectionLog.Level.ERROR;
            case "debug" -> ConnectionLog.Level.DEBUG;
            default -> ConnectionLog.Level.INFO;
        };
    }

    private static String text(JsonNode event, String field) {
        JsonNode value = event.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    private static String optional(String prefix, String value) {
        return value == null || value.isBlank() ? "" : prefix + value;
    }
}
