using System;

namespace BLE_tcp_driver
{
    /// <summary>
    /// Allows one keyboard connection attempt at a time and numbers every attempt.
    /// Before this existed, the saved-keyboard auto path and the window's connect
    /// button could start overlapping attempts that shared one discovery counter,
    /// so one attempt finished another attempt's discovery early and dropped it.
    /// No WinRT types here, so tests can compile this file on its own.
    /// </summary>
    sealed class ConnectionAttempts
    {
        /// <summary>An attempt older than this no longer blocks a new one.</summary>
        public static readonly TimeSpan Timeout = TimeSpan.FromSeconds(30);

        public enum Decision
        {
            /// <summary>No attempt was running; a new one starts.</summary>
            Start,
            /// <summary>An attempt is still running; the request is skipped.</summary>
            Busy,
            /// <summary>The running attempt passed <see cref="Timeout"/>; it is abandoned and a new one starts.</summary>
            RestartAfterTimeout,
        }

        public struct Result
        {
            public Decision Decision;
            /// <summary>Number of the new attempt, or of the running one when busy.</summary>
            public int Attempt;
            /// <summary>The attempt that was running when this request came, 0 when none.</summary>
            public int Previous;
            /// <summary>How long the previous attempt had been running.</summary>
            public long PreviousElapsedMs;
            /// <summary>Who started the previous attempt.</summary>
            public string PreviousOrigin;
        }

        private readonly object _sync = new object();
        private int _last;
        private int _active;
        private DateTime _startedAt;
        private string _origin;

        /// <summary>Number of the most recent attempt (running or finished), 0 before the first.</summary>
        public int Last
        {
            get { lock (_sync) return _last; }
        }

        public bool IsRunning(DateTime now)
        {
            lock (_sync) return _active != 0 && now - _startedAt < Timeout;
        }

        public Result TryBegin(string origin, DateTime now)
        {
            lock (_sync)
            {
                var result = new Result
                {
                    Previous = _active,
                    PreviousElapsedMs = _active == 0 ? 0 : (long)(now - _startedAt).TotalMilliseconds,
                    PreviousOrigin = _active == 0 ? null : _origin,
                };
                if (_active != 0 && now - _startedAt < Timeout)
                {
                    result.Decision = Decision.Busy;
                    result.Attempt = _active;
                    return result;
                }
                result.Decision = _active == 0 ? Decision.Start : Decision.RestartAfterTimeout;
                _last++;
                _active = _last;
                _startedAt = now;
                _origin = origin;
                result.Attempt = _active;
                return result;
            }
        }

        /// <summary>
        /// Ends <paramref name="attempt"/>. Returns false (and changes nothing) when that
        /// attempt is no longer the running one, e.g. a late result of an abandoned attempt.
        /// </summary>
        public bool Finish(int attempt, DateTime now, out long elapsedMs)
        {
            lock (_sync)
            {
                elapsedMs = 0;
                if (attempt == 0 || attempt != _active) return false;
                elapsedMs = (long)(now - _startedAt).TotalMilliseconds;
                _active = 0;
                return true;
            }
        }

        /// <summary>Forgets the running attempt (the connection was released).</summary>
        public void Cancel()
        {
            lock (_sync) _active = 0;
        }
    }
}
