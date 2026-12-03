package com.example.ahakey.ble;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConnectionProblemPolicyTest {
    private static ConnectionProblem problem(ProblemCode code) {
        return ConnectionProblem.of(code, "test");
    }

    @Test
    void connectPressedByTheUserAlwaysExplainsTheFailure() {
        ConnectionProblemPolicy policy = new ConnectionProblemPolicy();
        assertTrue(policy.shouldShow(problem(ProblemCode.NOT_FOUND), true, 1));
        assertTrue(policy.shouldShow(problem(ProblemCode.NOT_FOUND), true, 2));
    }

    @Test
    void backgroundRetriesStayQuietUnlessOnlyTheUserCanFixIt() {
        ConnectionProblemPolicy policy = new ConnectionProblemPolicy();
        assertFalse(policy.shouldShow(problem(ProblemCode.NOT_FOUND), false, 1));
        assertFalse(policy.shouldShow(problem(ProblemCode.UNREACHABLE), false, 2));
        assertTrue(policy.shouldShow(problem(ProblemCode.RADIO_OFF), false, 3));
        assertFalse(policy.shouldShow(problem(ProblemCode.RADIO_OFF), false, 4), "shown once");
        assertTrue(policy.shouldShow(problem(ProblemCode.PAIRING_REQUIRED), false, 5));
    }

    @Test
    void lostLinkIsExplainedAfterThreeFailedReconnects() {
        ConnectionProblemPolicy policy = new ConnectionProblemPolicy();
        assertFalse(policy.shouldShow(problem(ProblemCode.LINK_LOST), false, 0));
        assertFalse(policy.shouldShow(problem(ProblemCode.NOT_FOUND), false, 1));
        assertFalse(policy.shouldShow(problem(ProblemCode.NOT_FOUND), false, 2));
        assertTrue(policy.shouldShow(problem(ProblemCode.UNREACHABLE), false, 3));
        assertFalse(policy.shouldShow(problem(ProblemCode.NOT_FOUND), false, 4), "once per outage");
    }

    @Test
    void resolvingOrRetryingAllowsTheSameProblemAgain() {
        ConnectionProblemPolicy policy = new ConnectionProblemPolicy();
        assertTrue(policy.shouldShow(problem(ProblemCode.RADIO_OFF), false, 1));
        policy.resolved();
        assertTrue(policy.shouldShow(problem(ProblemCode.RADIO_OFF), false, 1));
        policy.userRetried();
        assertTrue(policy.shouldShow(problem(ProblemCode.RADIO_OFF), false, 1));
    }

    @Test
    void ownCancellationsChoicesAndKimiPortNeverOpenTheWindow() {
        ConnectionProblemPolicy policy = new ConnectionProblemPolicy();
        assertFalse(policy.shouldShow(problem(ProblemCode.CANCELLED), true, 1));
        assertFalse(policy.shouldShow(problem(ProblemCode.MULTIPLE_KEYBOARDS), true, 1));
        assertFalse(policy.shouldShow(problem(ProblemCode.PORT_9000_BUSY), true, 1));
    }
}
