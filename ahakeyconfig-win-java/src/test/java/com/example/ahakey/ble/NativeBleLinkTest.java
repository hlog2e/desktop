package com.example.ahakey.ble;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** NativeBleLink against a scripted stand-in for ahakey_ble.dll. */
class NativeBleLinkTest {
    private static final NativeBleLink.Timing FAST = new NativeBleLink.Timing(
        50, Duration.ofSeconds(2), Duration.ofSeconds(2), Duration.ofSeconds(2), 1000, 1000);
    private static final String ADAPTER_ON =
        "{\"type\":\"adapter\",\"present\":true,\"le_supported\":true,\"central_supported\":true,\"radio\":\"on\"}";
    private static final String OLD = "DC:7F:68:5E:CA:18";
    private static final String NEW = "DC:7F:66:5E:CA:18";

    private final List<NativeBleLink> links = new ArrayList<>();

    @AfterEach
    void closeLinks() {
        links.forEach(NativeBleLink::close);
    }

    private NativeBleLink link(FakeNativeApi api, SavedKeyboardStore store) {
        NativeBleLink link = new NativeBleLink(() -> api, store, FAST);
        links.add(link);
        return link;
    }

    private static String advert(String address, String name, int rssi) {
        return "{\"type\":\"device\",\"address\":\"" + address + "\",\"name\":\"" + name
            + "\",\"rssi\":" + rssi + ",\"connectable\":true,\"source\":\"advert\",\"has_config_service\":true}";
    }

    private static String pairedRecord(String address, String name) {
        return "{\"type\":\"device\",\"address\":\"" + address + "\",\"name\":\"" + name
            + "\",\"rssi\":null,\"connectable\":null,\"source\":\"paired\",\"has_config_service\":false}";
    }

    private static String scanDone() {
        return "{\"type\":\"scan_done\",\"advert_matches\":0,\"known_matches\":0,"
            + "\"watcher_error\":null,\"watcher_code\":null,\"elapsed_ms\":50}";
    }

    @Test
    void addressChangeConnectsToTheNewAddressAndRemembersIt() throws Exception {
        SavedKeyboardStore store = SavedKeyboardStore.inMemory();
        store.save(new SavedKeyboard(OLD, "AhaKey 685E", 1));
        FakeNativeApi api = new FakeNativeApi(request -> {
            if (request.contains("adapter_state")) return List.of(ADAPTER_ON);
            if (request.contains("\"scan\"")) {
                return List.of(pairedRecord(OLD, "AhaKey 685E"), advert(NEW, "AhaKey 665E", -58), scanDone());
            }
            if (request.contains("\"connect\"")) {
                return List.of("{\"type\":\"step\",\"attempt\":1,\"step\":\"services\",\"ok\":true,"
                        + "\"status\":null,\"protocol_error\":null,\"hresult\":null,\"elapsed_ms\":30,\"detail\":\"ok\"}",
                    "{\"type\":\"link_up\",\"attempt\":1,\"address\":\"" + NEW + "\",\"name\":\"AhaKey 665E\",\"elapsed_ms\":40}");
            }
            return List.of();
        });
        NativeBleLink link = link(api, store);

        var result = link.connect(BleLink.ConnectRequest.automatic());

        var connected = assertInstanceOf(BleLink.Connected.class, result);
        assertEquals(NEW, connected.keyboard().address());
        assertEquals(OLD, connected.previousAddress());
        assertTrue(link.isLinkUp());
        assertTrue(api.requests.stream().anyMatch(r -> r.contains("\"connect\"") && r.contains(NEW)));
        assertEquals(NEW, store.load().orElseThrow().address());
    }

    @Test
    void missingAdapterAndRadioOffAreReportedBeforeScanning() throws Exception {
        FakeNativeApi noAdapter = new FakeNativeApi(request -> request.contains("adapter_state")
            ? List.of("{\"type\":\"adapter\",\"present\":false,\"radio\":\"unknown\",\"detail\":\"no default adapter\"}")
            : List.of());
        var failed = assertInstanceOf(BleLink.Failed.class,
            link(noAdapter, SavedKeyboardStore.inMemory()).connect(BleLink.ConnectRequest.automatic()));
        assertEquals(ProblemCode.ADAPTER_MISSING, failed.problem().code());
        assertEquals("no default adapter", failed.problem().detail());
        assertFalse(noAdapter.requests.stream().anyMatch(r -> r.contains("scan")));

        FakeNativeApi radioOff = new FakeNativeApi(request -> request.contains("adapter_state")
            ? List.of("{\"type\":\"adapter\",\"present\":true,\"le_supported\":true,\"radio\":\"off\"}")
            : List.of());
        var off = assertInstanceOf(BleLink.Failed.class,
            link(radioOff, SavedKeyboardStore.inMemory()).connect(BleLink.ConnectRequest.automatic()));
        assertEquals(ProblemCode.RADIO_OFF, off.problem().code());
    }

    @Test
    void noKeyboardInRangeIsNotFoundWithoutConnecting() throws Exception {
        FakeNativeApi api = new FakeNativeApi(request -> {
            if (request.contains("adapter_state")) return List.of(ADAPTER_ON);
            if (request.contains("\"scan\"")) return List.of(scanDone());
            return List.of();
        });
        var failed = assertInstanceOf(BleLink.Failed.class,
            link(api, SavedKeyboardStore.inMemory()).connect(BleLink.ConnectRequest.automatic()));
        assertEquals(ProblemCode.NOT_FOUND, failed.problem().code());
        assertFalse(api.requests.stream().anyMatch(r -> r.contains("\"connect\"")));
    }

    @Test
    void nativeFailureKeepsStepStatusAndKeyboard() throws Exception {
        FakeNativeApi api = new FakeNativeApi(request -> {
            if (request.contains("adapter_state")) return List.of(ADAPTER_ON);
            if (request.contains("\"scan\"")) return List.of(advert(NEW, "AhaKey 665E", -60), scanDone());
            if (request.contains("\"connect\"")) {
                return List.of("{\"type\":\"failure\",\"attempt\":1,\"code\":\"UNREACHABLE\",\"step\":\"services\","
                    + "\"status\":\"Unreachable\",\"protocol_error\":null,\"hresult\":null,\"detail\":\"GetGattServicesForUuid(0x7340)\"}");
            }
            return List.of();
        });
        var failed = assertInstanceOf(BleLink.Failed.class,
            link(api, SavedKeyboardStore.inMemory()).connect(BleLink.ConnectRequest.automatic()));
        ConnectionProblem problem = failed.problem();
        assertEquals(ProblemCode.UNREACHABLE, problem.code());
        assertEquals("services", problem.step());
        assertEquals("Unreachable", problem.status());
        assertEquals(NEW, problem.address());
        assertEquals("AhaKey 665E", problem.name());
        assertTrue(problem.detailText().contains("gatt_status: Unreachable"));
    }

    @Test
    void lastTryOnAStaleWindowsRecordReportsNoSignal() throws Exception {
        SavedKeyboardStore store = SavedKeyboardStore.inMemory();
        store.save(new SavedKeyboard(OLD, "AhaKey 685E", 1));
        FakeNativeApi api = new FakeNativeApi(request -> {
            if (request.contains("adapter_state")) return List.of(ADAPTER_ON);
            if (request.contains("\"scan\"")) return List.of(pairedRecord(OLD, "AhaKey 685E"), scanDone());
            if (request.contains("\"connect\"")) {
                return List.of("{\"type\":\"failure\",\"attempt\":1,\"code\":\"UNREACHABLE\",\"step\":\"services\","
                    + "\"status\":\"Unreachable\",\"protocol_error\":null,\"hresult\":null,\"detail\":null}");
            }
            return List.of();
        });
        var failed = assertInstanceOf(BleLink.Failed.class,
            link(api, store).connect(BleLink.ConnectRequest.automatic()));
        assertEquals(ProblemCode.NOT_FOUND, failed.problem().code());
        assertEquals("Unreachable", failed.problem().status());
    }

    @Test
    void severalKeyboardsNeedAChoice() throws Exception {
        FakeNativeApi api = new FakeNativeApi(request -> {
            if (request.contains("adapter_state")) return List.of(ADAPTER_ON);
            if (request.contains("\"scan\"")) {
                return List.of(advert(OLD, "AhaKey 685E", -80), advert(NEW, "AhaKey 665E", -40), scanDone());
            }
            return List.of();
        });
        var choice = assertInstanceOf(BleLink.NeedsChoice.class,
            link(api, SavedKeyboardStore.inMemory()).connect(new BleLink.ConnectRequest(null, true)));
        assertEquals(NEW, choice.candidates().get(0).address());
        assertEquals(2, choice.candidates().size());
    }

    @Test
    void notificationsAndDropsReachTheListenerButOwnDisconnectsDoNot() throws Exception {
        FakeNativeApi api = connectingApi();
        NativeBleLink link = link(api, SavedKeyboardStore.inMemory());
        LinkedBlockingQueue<byte[]> frames = new LinkedBlockingQueue<>();
        LinkedBlockingQueue<String> drops = new LinkedBlockingQueue<>();
        link.setListener(new BleLink.Listener() {
            @Override public void onNotify(byte[] frame) { frames.add(frame); }
            @Override public void onLinkDown(String reason, String detail) { drops.add(reason); }
        });
        assertInstanceOf(BleLink.Connected.class, link.connect(BleLink.ConnectRequest.automatic()));

        api.events.add("{\"type\":\"notify\",\"channel\":\"7344\",\"hex\":\"aabb00ccdd\"}");
        assertArrayEquals(new byte[]{(byte) 0xAA, (byte) 0xBB, 0, (byte) 0xCC, (byte) 0xDD},
            frames.poll(2, TimeUnit.SECONDS));

        api.events.add("{\"type\":\"link_down\",\"attempt\":1,\"reason\":\"closed_by_app\",\"detail\":null}");
        api.events.add("{\"type\":\"link_down\",\"attempt\":1,\"reason\":\"device_disconnected\",\"detail\":\"gone\"}");
        assertEquals("device_disconnected", drops.poll(2, TimeUnit.SECONDS));
        assertFalse(link.isLinkUp());
        assertTrue(drops.isEmpty());
    }

    @Test
    void writesReturnPreciseErrors() throws Exception {
        FakeNativeApi api = connectingApi();
        NativeBleLink link = link(api, SavedKeyboardStore.inMemory());
        var notLinked = assertThrows(BleWriteException.class, () -> link.writeCommand(new byte[]{1}));
        assertEquals(ProblemCode.NOT_LINKED, notLinked.problem().code());

        assertInstanceOf(BleLink.Connected.class, link.connect(BleLink.ConnectRequest.automatic()));
        link.writeCommand(new byte[]{(byte) 0xAA, (byte) 0xBB, 0, (byte) 0xCC, (byte) 0xDD});
        assertEquals(0, api.writeChannels.get(0));

        api.writeOutcome = "{\"ok\":false,\"code\":\"PAIRING_REQUIRED\",\"status\":\"ProtocolError\","
            + "\"protocol_error\":15,\"hresult\":null,\"detail\":\"WriteValue\"}";
        var failed = assertThrows(BleWriteException.class, () -> link.writeData(new byte[200]));
        assertEquals(ProblemCode.PAIRING_REQUIRED, failed.problem().code());
        assertEquals(15, failed.problem().protocolError());
        assertEquals(1, api.writeChannels.get(1));
    }

    @Test
    void libraryThatCannotLoadIsReportedAsNativeUnavailable() throws Exception {
        FakeNativeApi api = new FakeNativeApi(request -> List.of());
        api.openOk = false;
        var failed = assertInstanceOf(BleLink.Failed.class,
            link(api, SavedKeyboardStore.inMemory()).connect(BleLink.ConnectRequest.automatic()));
        assertEquals(ProblemCode.NATIVE_UNAVAILABLE, failed.problem().code());
        assertEquals("UnsatisfiedLinkError: ahakey_ble", failed.problem().detail());
    }

    @Test
    void closeStopsTheWorkerAndFreesTheHandle() throws Exception {
        FakeNativeApi api = connectingApi();
        NativeBleLink link = new NativeBleLink(() -> api, SavedKeyboardStore.inMemory(), FAST);
        assertInstanceOf(BleLink.Connected.class, link.connect(BleLink.ConnectRequest.automatic()));
        link.close();
        assertTrue(api.closed);
        assertTrue(api.freed);
        assertFalse(link.isLinkUp());
        assertEquals(ProblemCode.NATIVE_UNAVAILABLE, assertInstanceOf(BleLink.Failed.class,
            link.connect(BleLink.ConnectRequest.automatic())).problem().code());
    }

    @Test
    void malformedEventsAreIgnored() throws Exception {
        FakeNativeApi api = connectingApi();
        NativeBleLink link = link(api, SavedKeyboardStore.inMemory());
        api.events.add("not json");
        api.events.add("{\"type\":\"mystery\"}");
        assertInstanceOf(BleLink.Connected.class, link.connect(BleLink.ConnectRequest.automatic()));
    }

    private static FakeNativeApi connectingApi() {
        return new FakeNativeApi(request -> {
            if (request.contains("adapter_state")) return List.of(ADAPTER_ON);
            if (request.contains("\"scan\"")) return List.of(advert(NEW, "AhaKey 665E", -60), scanDone());
            if (request.contains("\"connect\"")) {
                return List.of("{\"type\":\"link_up\",\"attempt\":1,\"address\":\"" + NEW
                    + "\",\"name\":\"AhaKey 665E\",\"elapsed_ms\":40}");
            }
            return List.of();
        });
    }

    /** Answers each request with scripted events, like the DLL's worker would. */
    static final class FakeNativeApi implements NativeBleApi {
        final LinkedBlockingQueue<String> events = new LinkedBlockingQueue<>();
        final List<String> requests = new CopyOnWriteArrayList<>();
        final List<Integer> writeChannels = new CopyOnWriteArrayList<>();
        private final Function<String, List<String>> script;
        volatile String writeOutcome = "{\"ok\":true}";
        volatile boolean openOk = true;
        volatile boolean closed;
        volatile boolean freed;

        FakeNativeApi(Function<String, List<String>> script) {
            this.script = script;
        }

        @Override public boolean open() { return openOk; }

        @Override public String loadError() { return openOk ? null : "UnsatisfiedLinkError: ahakey_ble"; }

        @Override public int request(String json) {
            requests.add(json);
            events.addAll(script.apply(json));
            return 0;
        }

        @Override public String write(int channel, byte[] data, int timeoutMs) {
            writeChannels.add(channel);
            return writeOutcome;
        }

        @Override public String nextEvent(int timeoutMs) {
            if (closed) return CLOSED;
            try {
                String event = events.poll(Math.min(timeoutMs, 100), TimeUnit.MILLISECONDS);
                return closed ? CLOSED : event;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return CLOSED;
            }
        }

        @Override public void close() { closed = true; }

        @Override public void free() { freed = true; }
    }

    @Test
    void savedKeyboardIsOnlyAHint() {
        assertTrue(new SavedKeyboard("dc:7f:66:5e:ca:18", "AhaKey", 0).isValid());
        assertFalse(new SavedKeyboard("nope", "AhaKey", 0).isValid());
        assertEquals(Optional.empty(), SavedKeyboardStore.inMemory().load());
    }
}
