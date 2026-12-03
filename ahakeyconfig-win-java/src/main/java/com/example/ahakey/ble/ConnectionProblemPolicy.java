package com.example.ahakey.ble;

/**
 * Decides when a connection problem opens the problem window instead of only
 * changing the status pill. The window must appear when it helps (the user
 * pressed Connect, or something only the user can fix) and must not keep
 * popping up while the app retries in the background.
 */
public final class ConnectionProblemPolicy {
    /** Automatic retries after a lost link before the window explains why. */
    public static final int FAILURES_BEFORE_DIALOG = 3;

    private ProblemCode shownCode;
    private boolean linkLost;
    private boolean outageShown;

    /** Returns true when {@code problem} should open the window now. */
    public synchronized boolean shouldShow(ConnectionProblem problem, boolean userInitiated,
                                           int consecutiveFailures) {
        ProblemCode code = problem.code();
        if (code == ProblemCode.LINK_LOST) {
            linkLost = true;
            return false;
        }
        if (code == ProblemCode.CANCELLED || code == ProblemCode.MULTIPLE_KEYBOARDS
            || code == ProblemCode.PORT_9000_BUSY) {
            // Cancelled is our own doing; several keyboards opens the chooser;
            // the Kimi port only affects Kimi and is shown under the pill.
            return false;
        }
        if (userInitiated) {
            shownCode = code;
            return true;
        }
        if (code == shownCode) {
            return false;
        }
        if (code.needsUserAction()) {
            shownCode = code;
            return true;
        }
        if (linkLost && !outageShown && consecutiveFailures >= FAILURES_BEFORE_DIALOG) {
            outageShown = true;
            shownCode = code;
            return true;
        }
        return false;
    }

    /** The keyboard is connected again. */
    public synchronized void resolved() {
        shownCode = null;
        linkLost = false;
        outageShown = false;
    }

    /** The user asked to try again; the next failure may be shown. */
    public synchronized void userRetried() {
        shownCode = null;
    }
}
