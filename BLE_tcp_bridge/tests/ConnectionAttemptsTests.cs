// Tests the gate that allows one keyboard connection attempt at a time.
// No WinRT or Bluetooth types are involved.
using System;
using BLE_tcp_driver;

static class ConnectionAttemptsTests
{
    static void True(bool condition, string message)
    {
        if (!condition) throw new Exception(message);
    }

    public static int Main()
    {
        try
        {
            var attempts = new ConnectionAttempts();
            var t0 = new DateTime(2026, 12, 1, 11, 41, 50);
            long elapsed;

            True(attempts.Last == 0 && !attempts.IsRunning(t0), "starts with no attempt");

            var first = attempts.TryBegin("auto", t0);
            True(first.Decision == ConnectionAttempts.Decision.Start && first.Attempt == 1 && first.Previous == 0,
                "first request starts attempt #1");
            True(attempts.IsRunning(t0.AddSeconds(1)), "#1 runs until it finishes");

            // The window's connect button (or a keyboard key that sends Enter) while #1 runs
            // must not start a second, overlapping attempt.
            var button = attempts.TryBegin("button-keyboard", t0.AddMilliseconds(400));
            True(button.Decision == ConnectionAttempts.Decision.Busy && button.Attempt == 1,
                "a request during #1 is skipped");
            True(button.PreviousOrigin == "auto" && button.PreviousElapsedMs == 400,
                "a skipped request reports who started the running attempt and for how long");
            True(attempts.Last == 1, "a skipped request does not take a number");

            True(attempts.Finish(1, t0.AddMilliseconds(1500), out elapsed) && elapsed == 1500,
                "finishing #1 reports its duration");
            True(!attempts.IsRunning(t0.AddMilliseconds(1500)), "nothing runs after #1 finished");
            True(!attempts.Finish(1, t0.AddSeconds(2), out elapsed), "finishing #1 twice is ignored");

            var second = attempts.TryBegin("auto", t0.AddSeconds(9.5));
            True(second.Decision == ConnectionAttempts.Decision.Start && second.Attempt == 2, "the next request is #2");

            // #2 never finishes. After the timeout a new request replaces it,
            // and #2's late result can no longer end #3.
            DateTime late = t0.AddSeconds(9.5) + ConnectionAttempts.Timeout;
            True(!attempts.IsRunning(late), "an attempt older than the timeout stops blocking");
            var third = attempts.TryBegin("auto", late);
            True(third.Decision == ConnectionAttempts.Decision.RestartAfterTimeout && third.Attempt == 3 && third.Previous == 2,
                "after the timeout a new attempt #3 replaces #2");
            True(!attempts.Finish(2, late.AddSeconds(1), out elapsed), "the late result of #2 is ignored");
            True(attempts.IsRunning(late.AddSeconds(1)), "#3 keeps running after #2's late result");

            attempts.Cancel();
            True(!attempts.IsRunning(late.AddSeconds(2)), "releasing the connection clears the running attempt");
            True(!attempts.Finish(3, late.AddSeconds(2), out elapsed), "a cancelled attempt cannot finish");
            True(attempts.TryBegin("auto", late.AddSeconds(3)).Attempt == 4 && attempts.Last == 4, "numbers keep counting");

            Console.WriteLine("BLE_CONNECTION_ATTEMPT_TESTS=PASS (one attempt at a time, skip while running, timeout, late results)");
            return 0;
        }
        catch (Exception exception)
        {
            Console.Error.WriteLine(exception);
            return 1;
        }
    }
}
