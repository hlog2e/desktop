package com.example.ahakey.ble;

/**
 * The C functions exported by {@code ahakey_ble.dll}, one Java method each.
 * {@link JnaNativeBleApi} calls the real library; tests use a fake.
 */
public interface NativeBleApi {
    /** Returned by {@link #nextEvent} after {@link #close}. */
    String CLOSED = "\u0000closed";

    /** Loads the library and starts its worker. Returns false with {@link #loadError()} set on failure. */
    boolean open();

    /** Why {@link #open()} failed, or null. */
    String loadError();

    /** Queues a JSON request. Returns 0 when accepted, a negative error otherwise. */
    int request(String json);

    /** Writes and waits; returns the JSON outcome ({@code {"ok":true,...}}). */
    String write(int channel, byte[] data, int timeoutMs);

    /** Waits up to {@code timeoutMs} for the next event JSON; null on timeout, {@link #CLOSED} once closed. */
    String nextEvent(int timeoutMs);

    /** Stops the worker (releasing the link). Blocked {@link #nextEvent} calls return {@link #CLOSED}. */
    void close();

    /** Frees native memory. Call after the event thread has stopped. */
    void free();
}
