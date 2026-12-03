//! Bounded event queue between the worker (and WinRT callback threads) and
//! the Java thread that blocks in `ahk_ble_next_event`.

use crate::events::Event;
use std::collections::VecDeque;
use std::sync::{Condvar, Mutex};
use std::time::{Duration, Instant};

pub const CAPACITY: usize = 4096;

pub enum Pop {
    Event(String),
    Timeout,
    Closed,
}

struct State {
    items: VecDeque<String>,
    closed: bool,
    dropped: u64,
}

pub struct EventQueue {
    state: Mutex<State>,
    ready: Condvar,
}

impl Default for EventQueue {
    fn default() -> Self {
        Self::new()
    }
}

impl EventQueue {
    pub fn new() -> Self {
        EventQueue {
            state: Mutex::new(State {
                items: VecDeque::new(),
                closed: false,
                dropped: 0,
            }),
            ready: Condvar::new(),
        }
    }

    pub fn push(&self, event: Event) {
        self.push_json(event.to_json());
    }

    pub fn push_json(&self, json: String) {
        let Ok(mut state) = self.state.lock() else {
            return;
        };
        if state.closed {
            return;
        }
        if state.items.len() >= CAPACITY {
            // Java stopped reading for a long time. Keep the newest events;
            // the next delivered event reports how many were lost.
            state.items.pop_front();
            state.dropped += 1;
        }
        state.items.push_back(json);
        self.ready.notify_one();
    }

    /// Waits up to `timeout` for the next event.
    pub fn pop(&self, timeout: Duration) -> Pop {
        let deadline = Instant::now() + timeout;
        let Ok(mut state) = self.state.lock() else {
            return Pop::Closed;
        };
        loop {
            if state.dropped > 0 {
                let dropped = std::mem::take(&mut state.dropped);
                return Pop::Event(
                    Event::log(
                        "warn",
                        format!("{dropped} events were dropped because nobody read them"),
                    )
                    .to_json(),
                );
            }
            if let Some(item) = state.items.pop_front() {
                return Pop::Event(item);
            }
            if state.closed {
                return Pop::Closed;
            }
            let now = Instant::now();
            if now >= deadline {
                return Pop::Timeout;
            }
            state = match self.ready.wait_timeout(state, deadline - now) {
                Ok((guard, _)) => guard,
                Err(_) => return Pop::Closed,
            };
        }
    }

    /// Puts an event back at the front (used when the caller's buffer was too small).
    pub fn push_front(&self, json: String) {
        if let Ok(mut state) = self.state.lock() {
            state.items.push_front(json);
            self.ready.notify_one();
        }
    }

    pub fn close(&self) {
        if let Ok(mut state) = self.state.lock() {
            state.closed = true;
            state.items.clear();
        }
        self.ready.notify_all();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Arc;
    use std::thread;

    #[test]
    fn delivers_in_order_then_times_out() {
        let queue = EventQueue::new();
        queue.push(Event::log("info", "one"));
        queue.push(Event::log("info", "two"));
        let Pop::Event(first) = queue.pop(Duration::from_millis(10)) else {
            panic!()
        };
        assert!(first.contains("one"));
        let Pop::Event(second) = queue.pop(Duration::from_millis(10)) else {
            panic!()
        };
        assert!(second.contains("two"));
        assert!(matches!(queue.pop(Duration::from_millis(10)), Pop::Timeout));
    }

    #[test]
    fn close_wakes_a_blocked_reader() {
        let queue = Arc::new(EventQueue::new());
        let reader = {
            let queue = queue.clone();
            thread::spawn(move || matches!(queue.pop(Duration::from_secs(10)), Pop::Closed))
        };
        thread::sleep(Duration::from_millis(50));
        queue.close();
        assert!(reader.join().unwrap());
        queue.push(Event::log("info", "ignored after close"));
        assert!(matches!(queue.pop(Duration::from_millis(1)), Pop::Closed));
    }

    #[test]
    fn overflow_keeps_newest_and_reports_the_loss() {
        let queue = EventQueue::new();
        for i in 0..(CAPACITY + 5) {
            queue.push(Event::log("info", format!("event {i}")));
        }
        let Pop::Event(notice) = queue.pop(Duration::from_millis(1)) else {
            panic!()
        };
        assert!(notice.contains("5 events were dropped"));
        let Pop::Event(oldest_kept) = queue.pop(Duration::from_millis(1)) else {
            panic!()
        };
        assert!(oldest_kept.contains("event 5\""));
    }
}
