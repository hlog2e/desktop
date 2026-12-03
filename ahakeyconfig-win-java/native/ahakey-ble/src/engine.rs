//! Owns the worker thread. Every WinRT call happens on that one thread
//! (initialized as MTA), so Java threads never touch WinRT directly. Requests
//! are queued; writes wait for their result with a time limit.

use crate::codes::Code;
use crate::events::{Event, Request, WriteOutcome};
use crate::queue::EventQueue;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::mpsc::{self, Receiver, Sender, SyncSender};
use std::sync::Arc;
use std::thread::{self, JoinHandle};
use std::time::Duration;

/// Bumped whenever a newer request supersedes running work (disconnect,
/// connect, close). Long waits check it and stop early.
#[derive(Clone, Default)]
pub struct CancelToken {
    generation: Arc<AtomicU64>,
}

impl CancelToken {
    pub fn current(&self) -> u64 {
        self.generation.load(Ordering::SeqCst)
    }

    pub fn bump(&self) -> u64 {
        self.generation.fetch_add(1, Ordering::SeqCst) + 1
    }

    pub fn is_cancelled(&self, since: u64) -> bool {
        self.current() != since
    }
}

pub enum Command {
    Request(Request),
    Write {
        channel: i32,
        data: Vec<u8>,
        timeout: Duration,
        reply: SyncSender<WriteOutcome>,
    },
    Shutdown,
}

/// Platform side of the engine. Runs only on the worker thread.
pub trait Backend {
    fn adapter_state(&mut self);
    fn scan(&mut self, duration: Duration);
    fn connect(&mut self, address: u64, name: String, attempt: u64);
    fn disconnect(&mut self, reason: &str);
    fn write(&mut self, channel: i32, data: &[u8], timeout: Duration) -> WriteOutcome;
    fn shutdown(&mut self);
}

pub struct Engine {
    commands: Sender<Command>,
    pub queue: Arc<EventQueue>,
    pub cancel: CancelToken,
    closed: AtomicBool,
    worker: std::sync::Mutex<Option<JoinHandle<()>>>,
}

impl Engine {
    pub fn start<F, B>(make_backend: F) -> Arc<Engine>
    where
        F: FnOnce(Arc<EventQueue>, CancelToken) -> B + Send + 'static,
        B: Backend,
    {
        let queue = Arc::new(EventQueue::new());
        let cancel = CancelToken::default();
        let (commands, inbox) = mpsc::channel::<Command>();
        let worker = {
            let queue = queue.clone();
            let cancel = cancel.clone();
            thread::Builder::new()
                .name("ahakey-ble-worker".into())
                .spawn(move || {
                    crate::platform::init_worker_thread(&queue);
                    let backend = make_backend(queue.clone(), cancel);
                    run_worker(backend, inbox, &queue);
                })
                .expect("spawn ahakey-ble worker")
        };
        Arc::new(Engine {
            commands,
            queue,
            cancel,
            closed: AtomicBool::new(false),
            worker: std::sync::Mutex::new(Some(worker)),
        })
    }

    pub fn is_closed(&self) -> bool {
        self.closed.load(Ordering::SeqCst)
    }

    pub fn request(&self, request: Request) -> Result<(), Code> {
        if self.is_closed() {
            return Err(Code::Cancelled);
        }
        if matches!(request, Request::Disconnect | Request::Connect { .. }) {
            // Stop a running connect or scan before queueing the new request.
            self.cancel.bump();
        }
        self.commands
            .send(Command::Request(request))
            .map_err(|_| Code::Internal)
    }

    pub fn write(&self, channel: i32, data: Vec<u8>, timeout: Duration) -> WriteOutcome {
        if self.is_closed() {
            return WriteOutcome::failed(Code::Cancelled, "link closed");
        }
        let (reply, result) = mpsc::sync_channel(1);
        if self
            .commands
            .send(Command::Write {
                channel,
                data,
                timeout,
                reply,
            })
            .is_err()
        {
            return WriteOutcome::failed(Code::Internal, "worker stopped");
        }
        // The worker enforces `timeout` per write; allow it time to report
        // its own timeout before giving up here.
        match result.recv_timeout(timeout + Duration::from_secs(2)) {
            Ok(outcome) => outcome,
            Err(_) => {
                WriteOutcome::failed(Code::Timeout, "worker did not answer the write in time")
            }
        }
    }

    /// Stops the worker. Waits up to `wait` for it to release the link.
    pub fn close(&self, wait: Duration) {
        if self.closed.swap(true, Ordering::SeqCst) {
            return;
        }
        self.cancel.bump();
        let _ = self.commands.send(Command::Shutdown);
        let handle = self.worker.lock().ok().and_then(|mut slot| slot.take());
        if let Some(handle) = handle {
            let (done, finished) = mpsc::channel::<()>();
            thread::spawn(move || {
                let _ = handle.join();
                let _ = done.send(());
            });
            let _ = finished.recv_timeout(wait);
        }
        self.queue.close();
    }
}

fn run_worker<B: Backend>(mut backend: B, inbox: Receiver<Command>, queue: &EventQueue) {
    while let Ok(command) = inbox.recv() {
        let outcome = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| match command {
            Command::Request(Request::AdapterState) => {
                backend.adapter_state();
                true
            }
            Command::Request(Request::Scan { ms }) => {
                backend.scan(Duration::from_millis(ms.clamp(500, 15_000) as u64));
                true
            }
            Command::Request(Request::Connect {
                address,
                name,
                attempt,
            }) => {
                match crate::util::parse_address(&address) {
                    Some(value) => backend.connect(value, name.unwrap_or_default(), attempt),
                    None => queue.push(Event::Failure {
                        attempt,
                        code: Code::NotFound,
                        step: crate::codes::Step::OpenDevice,
                        status: None,
                        protocol_error: None,
                        hresult: None,
                        detail: Some(format!("invalid address {address}")),
                    }),
                }
                true
            }
            Command::Request(Request::Disconnect) => {
                backend.disconnect("closed_by_app");
                true
            }
            Command::Write {
                channel,
                data,
                timeout,
                reply,
            } => {
                let outcome = backend.write(channel, &data, timeout);
                let _ = reply.send(outcome);
                true
            }
            Command::Shutdown => {
                backend.shutdown();
                false
            }
        }));
        match outcome {
            Ok(true) => {}
            Ok(false) => break,
            Err(_) => queue.push(Event::log("error", "worker recovered from a panic")),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::queue::Pop;
    use std::sync::Mutex;

    #[derive(Default)]
    struct Calls(Mutex<Vec<String>>);

    struct FakeBackend {
        calls: Arc<Calls>,
        queue: Arc<EventQueue>,
    }

    impl Backend for FakeBackend {
        fn adapter_state(&mut self) {
            self.calls.0.lock().unwrap().push("adapter".into());
        }
        fn scan(&mut self, duration: Duration) {
            self.calls
                .0
                .lock()
                .unwrap()
                .push(format!("scan {}", duration.as_millis()));
        }
        fn connect(&mut self, address: u64, _name: String, attempt: u64) {
            self.calls
                .0
                .lock()
                .unwrap()
                .push(format!("connect {address:X} {attempt}"));
            if attempt == 99 {
                panic!("boom");
            }
        }
        fn disconnect(&mut self, reason: &str) {
            self.calls
                .0
                .lock()
                .unwrap()
                .push(format!("disconnect {reason}"));
        }
        fn write(&mut self, channel: i32, data: &[u8], _timeout: Duration) -> WriteOutcome {
            self.calls
                .0
                .lock()
                .unwrap()
                .push(format!("write {channel} {}", data.len()));
            self.queue.push(Event::log("info", "wrote"));
            WriteOutcome::ok()
        }
        fn shutdown(&mut self) {
            self.calls.0.lock().unwrap().push("shutdown".into());
        }
    }

    fn engine(calls: Arc<Calls>) -> Arc<Engine> {
        Engine::start(move |queue, _cancel| FakeBackend { calls, queue })
    }

    #[test]
    fn requests_run_in_order_on_the_worker() {
        let calls = Arc::new(Calls::default());
        let engine = engine(calls.clone());
        engine.request(Request::AdapterState).unwrap();
        engine.request(Request::Scan { ms: 100 }).unwrap();
        engine
            .request(Request::Connect {
                address: "DC:7F:66:5E:CA:18".into(),
                name: None,
                attempt: 4,
            })
            .unwrap();
        assert!(engine.write(0, vec![1, 2, 3], Duration::from_secs(1)).ok);
        engine.request(Request::Disconnect).unwrap();
        engine.close(Duration::from_secs(2));
        assert_eq!(
            *calls.0.lock().unwrap(),
            vec![
                "adapter",
                "scan 500",
                "connect DC7F665ECA18 4",
                "write 0 3",
                "disconnect closed_by_app",
                "shutdown"
            ]
        );
        assert!(engine.request(Request::AdapterState).is_err());
        assert!(matches!(
            engine.queue.pop(Duration::from_millis(1)),
            Pop::Closed
        ));
    }

    #[test]
    fn a_bad_address_becomes_a_failure_event() {
        let calls = Arc::new(Calls::default());
        let engine = engine(calls);
        engine
            .request(Request::Connect {
                address: "nope".into(),
                name: None,
                attempt: 2,
            })
            .unwrap();
        let Pop::Event(json) = engine.queue.pop(Duration::from_secs(2)) else {
            panic!()
        };
        assert!(
            json.contains("\"type\":\"failure\"") && json.contains("NOT_FOUND"),
            "{json}"
        );
        engine.close(Duration::from_secs(2));
    }

    #[test]
    fn a_panicking_request_does_not_stop_the_worker() {
        let calls = Arc::new(Calls::default());
        let engine = engine(calls.clone());
        engine
            .request(Request::Connect {
                address: "DC:7F:66:5E:CA:18".into(),
                name: None,
                attempt: 99,
            })
            .unwrap();
        assert!(engine.write(1, vec![0; 10], Duration::from_secs(1)).ok);
        engine.close(Duration::from_secs(2));
        assert!(calls.0.lock().unwrap().contains(&"write 1 10".to_string()));
    }

    #[test]
    fn connect_and_disconnect_cancel_running_work() {
        let calls = Arc::new(Calls::default());
        let engine = engine(calls);
        let before = engine.cancel.current();
        engine.request(Request::Disconnect).unwrap();
        assert!(engine.cancel.is_cancelled(before));
        engine.close(Duration::from_secs(2));
    }
}
