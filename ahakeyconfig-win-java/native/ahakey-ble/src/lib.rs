//! In-process Bluetooth LE link for the AhaKey Studio Windows client.
//!
//! The Java client loads `ahakey_ble.dll` through JNA. This library only owns
//! the radio side (find, connect, write, notifications, precise failure codes);
//! the keyboard protocol stays in Java. Design notes: one worker thread makes
//! every WinRT call, Java pulls events by blocking in `ahk_ble_next_event`
//! (no callbacks into the JVM), and every export catches panics.
//!
//! The Windows transport is based on the community Rust client in
//! `ahakey-studio-tauri/crates/ble/src/native_windows.rs` (Apache-2.0).

pub mod codes;
pub mod engine;
pub mod events;
pub mod queue;
pub mod util;

#[cfg(windows)]
mod winrt;

use codes::Code;
use engine::Engine;
use events::{Event, Request, WriteOutcome};
use queue::Pop;
use std::ffi::{c_char, CStr};
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::Arc;
use std::time::Duration;

/// Bumped when the exported functions or the JSON shapes change incompatibly.
pub const ABI_VERSION: u32 = 1;

pub const ERR_INVALID_HANDLE: i32 = -1;
pub const ERR_BAD_REQUEST: i32 = -2;
pub const ERR_CLOSED: i32 = -3;
pub const ERR_BUFFER_TOO_SMALL: i32 = -4;
pub const ERR_PANIC: i32 = -9;

pub mod platform {
    use crate::engine::{Backend, CancelToken};
    use crate::queue::EventQueue;
    use std::sync::Arc;

    #[cfg(windows)]
    pub fn init_worker_thread(queue: &EventQueue) {
        crate::winrt::init_worker_thread(queue);
    }

    #[cfg(windows)]
    pub fn new_backend(queue: Arc<EventQueue>, cancel: CancelToken) -> impl Backend {
        crate::winrt::WinRtBackend::new(queue, cancel)
    }

    #[cfg(not(windows))]
    pub fn init_worker_thread(_queue: &EventQueue) {}

    #[cfg(not(windows))]
    pub fn new_backend(queue: Arc<EventQueue>, _cancel: CancelToken) -> impl Backend {
        crate::stub::StubBackend { queue }
    }
}

/// Backend for hosts without WinRT: reports that no adapter exists, so the
/// Java side can exercise its error path on any machine.
#[cfg(not(windows))]
mod stub {
    use crate::codes::{Code, Step};
    use crate::engine::Backend;
    use crate::events::{Event, WriteOutcome};
    use crate::queue::EventQueue;
    use std::sync::Arc;
    use std::time::Duration;

    pub struct StubBackend {
        pub queue: Arc<EventQueue>,
    }

    impl Backend for StubBackend {
        fn adapter_state(&mut self) {
            self.queue.push(Event::Adapter {
                present: false,
                le_supported: None,
                central_supported: None,
                radio: "unknown".into(),
                address: None,
                detail: Some("Bluetooth LE through WinRT is only available on Windows".into()),
            });
        }
        fn scan(&mut self, _duration: Duration) {
            self.queue.push(Event::ScanDone {
                advert_matches: 0,
                known_matches: 0,
                watcher_error: Some("NotSupported".into()),
                watcher_code: Some(Code::AdapterMissing),
                elapsed_ms: 0,
            });
        }
        fn connect(&mut self, _address: u64, _name: String, attempt: u64) {
            self.queue.push(Event::Failure {
                attempt,
                code: Code::AdapterMissing,
                step: Step::Adapter,
                status: None,
                protocol_error: None,
                hresult: None,
                detail: Some("not Windows".into()),
            });
        }
        fn disconnect(&mut self, _reason: &str) {}
        fn write(&mut self, _channel: i32, _data: &[u8], _timeout: Duration) -> WriteOutcome {
            WriteOutcome::failed(Code::NotLinked, "not Windows")
        }
        fn shutdown(&mut self) {}
    }
}

/// Opaque handle given to Java. It stays valid until `ahk_ble_free`, so a
/// Java thread still blocked in `ahk_ble_next_event` during `ahk_ble_close`
/// never touches freed memory.
pub struct Handle {
    engine: Arc<Engine>,
}

fn guard<T>(fallback: T, body: impl FnOnce() -> T) -> T {
    catch_unwind(AssertUnwindSafe(body)).unwrap_or(fallback)
}

unsafe fn engine<'a>(handle: *mut Handle) -> Option<&'a Arc<Engine>> {
    handle.as_ref().map(|h| &h.engine)
}

#[no_mangle]
pub extern "C" fn ahk_ble_abi_version() -> u32 {
    ABI_VERSION
}

/// Starts the worker. Returns null only if the worker could not start.
#[no_mangle]
pub extern "C" fn ahk_ble_open() -> *mut Handle {
    guard(std::ptr::null_mut(), || {
        let engine = Engine::start(platform::new_backend);
        Box::into_raw(Box::new(Handle { engine }))
    })
}

/// Releases the link and stops the worker (waits up to `wait_ms`). Blocked
/// `ahk_ble_next_event` calls return `ERR_CLOSED`. The handle stays valid
/// until `ahk_ble_free`.
///
/// # Safety
/// `handle` must come from `ahk_ble_open` and not have been freed.
#[no_mangle]
pub unsafe extern "C" fn ahk_ble_close(handle: *mut Handle, wait_ms: u32) {
    guard((), || {
        if let Some(engine) = engine(handle) {
            engine.close(Duration::from_millis(wait_ms as u64));
        }
    })
}

/// Frees the handle. Call only after every thread stopped using it.
///
/// # Safety
/// `handle` must come from `ahk_ble_open` and must not be used afterwards.
#[no_mangle]
pub unsafe extern "C" fn ahk_ble_free(handle: *mut Handle) {
    guard((), || {
        if !handle.is_null() {
            let boxed = Box::from_raw(handle);
            boxed.engine.close(Duration::from_millis(0));
        }
    })
}

/// Queues a JSON request (see `events::Request`). Returns 0 when accepted.
///
/// # Safety
/// `handle` must be valid; `json` must be a NUL-terminated UTF-8 string.
#[no_mangle]
pub unsafe extern "C" fn ahk_ble_request(handle: *mut Handle, json: *const c_char) -> i32 {
    guard(ERR_PANIC, || {
        let Some(engine) = engine(handle) else {
            return ERR_INVALID_HANDLE;
        };
        if engine.is_closed() {
            return ERR_CLOSED;
        }
        if json.is_null() {
            return ERR_BAD_REQUEST;
        }
        let Ok(text) = CStr::from_ptr(json).to_str() else {
            return ERR_BAD_REQUEST;
        };
        let request: Request = match serde_json::from_str(text) {
            Ok(request) => request,
            Err(error) => {
                engine.queue.push(Event::log(
                    "warn",
                    format!("rejected request {text}: {error}"),
                ));
                return ERR_BAD_REQUEST;
            }
        };
        match engine.request(request) {
            Ok(()) => 0,
            Err(_) => ERR_CLOSED,
        }
    })
}

/// Writes `len` bytes with response to 0x7343 (`channel` 0, 20-byte chunks)
/// or 0x7341 (`channel` 1, 200-byte chunks). Writes the JSON outcome into
/// `out` and returns its length, or a negative error.
///
/// # Safety
/// `handle` must be valid; `data` must point to `len` bytes; `out` to `out_cap` bytes.
#[no_mangle]
pub unsafe extern "C" fn ahk_ble_write(
    handle: *mut Handle,
    channel: i32,
    data: *const u8,
    len: u32,
    timeout_ms: u32,
    out: *mut u8,
    out_cap: u32,
) -> i32 {
    guard(ERR_PANIC, || {
        let Some(engine) = engine(handle) else {
            return ERR_INVALID_HANDLE;
        };
        let bytes = if len == 0 || data.is_null() {
            Vec::new()
        } else {
            std::slice::from_raw_parts(data, len as usize).to_vec()
        };
        let outcome = if channel == 0 || channel == 1 {
            engine.write(
                channel,
                bytes,
                Duration::from_millis(timeout_ms.max(100) as u64),
            )
        } else {
            WriteOutcome::failed(Code::Internal, format!("unknown channel {channel}"))
        };
        copy_out(&outcome.to_json(), out, out_cap as usize)
    })
}

/// Waits up to `timeout_ms` for the next event and copies its JSON into
/// `buf`. Returns the length, 0 on timeout, `ERR_CLOSED` once closed.
///
/// # Safety
/// `handle` must be valid; `buf` must point to `cap` writable bytes.
#[no_mangle]
pub unsafe extern "C" fn ahk_ble_next_event(
    handle: *mut Handle,
    buf: *mut u8,
    cap: u32,
    timeout_ms: u32,
) -> i32 {
    guard(ERR_PANIC, || {
        let Some(engine) = engine(handle) else {
            return ERR_INVALID_HANDLE;
        };
        match engine.queue.pop(Duration::from_millis(timeout_ms as u64)) {
            Pop::Timeout => 0,
            Pop::Closed => ERR_CLOSED,
            Pop::Event(json) => {
                if json.len() > cap as usize {
                    engine.queue.push_front(json);
                    return ERR_BUFFER_TOO_SMALL;
                }
                copy_out(&json, buf, cap as usize)
            }
        }
    })
}

unsafe fn copy_out(text: &str, out: *mut u8, cap: usize) -> i32 {
    let bytes = text.as_bytes();
    if out.is_null() || bytes.len() > cap || bytes.len() > i32::MAX as usize {
        return ERR_BUFFER_TOO_SMALL;
    }
    std::ptr::copy_nonoverlapping(bytes.as_ptr(), out, bytes.len());
    bytes.len() as i32
}

#[cfg(all(test, not(windows)))]
mod tests {
    use super::*;
    use std::ffi::CString;

    fn next(handle: *mut Handle) -> String {
        let mut buf = vec![0u8; 65536];
        let n = unsafe { ahk_ble_next_event(handle, buf.as_mut_ptr(), buf.len() as u32, 2000) };
        assert!(n > 0, "next_event returned {n}");
        String::from_utf8(buf[..n as usize].to_vec()).unwrap()
    }

    #[test]
    fn ffi_round_trip_on_a_host_without_winrt() {
        assert_eq!(ahk_ble_abi_version(), ABI_VERSION);
        let handle = ahk_ble_open();
        assert!(!handle.is_null());
        let request = CString::new("{\"cmd\":\"adapter_state\"}").unwrap();
        assert_eq!(unsafe { ahk_ble_request(handle, request.as_ptr()) }, 0);
        let event = next(handle);
        assert!(
            event.contains("\"type\":\"adapter\"") && event.contains("\"present\":false"),
            "{event}"
        );

        let bad = CString::new("{\"cmd\":\"fly\"}").unwrap();
        assert_eq!(
            unsafe { ahk_ble_request(handle, bad.as_ptr()) },
            ERR_BAD_REQUEST
        );
        assert!(next(handle).contains("rejected request"));

        let mut out = vec![0u8; 1024];
        let frame = [0xAAu8, 0xBB, 0x00, 0xCC, 0xDD];
        let n = unsafe {
            ahk_ble_write(
                handle,
                0,
                frame.as_ptr(),
                frame.len() as u32,
                500,
                out.as_mut_ptr(),
                out.len() as u32,
            )
        };
        assert!(n > 0);
        let outcome = String::from_utf8(out[..n as usize].to_vec()).unwrap();
        assert!(
            outcome.contains("\"ok\":false") && outcome.contains("NOT_LINKED"),
            "{outcome}"
        );

        let mut tiny = [0u8; 4];
        let connect =
            CString::new("{\"cmd\":\"connect\",\"address\":\"DC:7F:66:5E:CA:18\",\"attempt\":1}")
                .unwrap();
        assert_eq!(unsafe { ahk_ble_request(handle, connect.as_ptr()) }, 0);
        std::thread::sleep(Duration::from_millis(100));
        assert_eq!(
            unsafe { ahk_ble_next_event(handle, tiny.as_mut_ptr(), tiny.len() as u32, 1000) },
            ERR_BUFFER_TOO_SMALL
        );
        assert!(next(handle).contains("ADAPTER_MISSING"));

        unsafe { ahk_ble_close(handle, 2000) };
        assert_eq!(
            unsafe { ahk_ble_next_event(handle, tiny.as_mut_ptr(), tiny.len() as u32, 10) },
            ERR_CLOSED
        );
        assert_eq!(
            unsafe { ahk_ble_request(handle, request.as_ptr()) },
            ERR_CLOSED
        );
        unsafe { ahk_ble_free(handle) };
    }

    #[test]
    fn null_handles_are_rejected() {
        let mut buf = [0u8; 8];
        assert_eq!(
            unsafe { ahk_ble_next_event(std::ptr::null_mut(), buf.as_mut_ptr(), 8, 1) },
            ERR_INVALID_HANDLE
        );
        unsafe { ahk_ble_close(std::ptr::null_mut(), 0) };
        unsafe { ahk_ble_free(std::ptr::null_mut()) };
    }
}
