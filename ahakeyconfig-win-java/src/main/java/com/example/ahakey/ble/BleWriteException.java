package com.example.ahakey.ble;

import java.io.IOException;

/** A Bluetooth write failed; {@link #problem()} says why. */
public final class BleWriteException extends IOException {
    private final transient ConnectionProblem problem;

    public BleWriteException(ConnectionProblem problem) {
        super("Bluetooth write failed: " + problem.summary()
            + (problem.detail() == null ? "" : " - " + problem.detail()));
        this.problem = problem;
    }

    public ConnectionProblem problem() {
        return problem;
    }
}
