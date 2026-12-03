//! Events sent to Java as one JSON object per call of `ahk_ble_next_event`.

use crate::codes::{Code, Step};
use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum Source {
    /// Seen in an advertisement during this scan.
    Advert,
    /// Paired in Windows; may not be in range.
    Paired,
    /// Windows reports the device connected (for example as a keyboard).
    Connected,
}

#[derive(Debug, Clone, PartialEq, Serialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum Event {
    Adapter {
        present: bool,
        le_supported: Option<bool>,
        central_supported: Option<bool>,
        radio: String,
        address: Option<String>,
        detail: Option<String>,
    },
    Device {
        address: String,
        name: String,
        rssi: Option<i16>,
        connectable: Option<bool>,
        source: Source,
        has_config_service: bool,
    },
    ScanDone {
        advert_matches: u32,
        known_matches: u32,
        watcher_error: Option<String>,
        watcher_code: Option<Code>,
        elapsed_ms: u64,
    },
    Step {
        attempt: u64,
        step: Step,
        ok: bool,
        status: Option<String>,
        protocol_error: Option<u8>,
        hresult: Option<String>,
        elapsed_ms: u64,
        detail: Option<String>,
    },
    LinkUp {
        attempt: u64,
        address: String,
        name: String,
        elapsed_ms: u64,
    },
    Notify {
        channel: String,
        hex: String,
    },
    LinkDown {
        attempt: u64,
        reason: String,
        detail: Option<String>,
    },
    Failure {
        attempt: u64,
        code: Code,
        step: Step,
        status: Option<String>,
        protocol_error: Option<u8>,
        hresult: Option<String>,
        detail: Option<String>,
    },
    Log {
        level: String,
        message: String,
    },
}

impl Event {
    pub fn log(level: &str, message: impl Into<String>) -> Self {
        Event::Log {
            level: level.to_string(),
            message: message.into(),
        }
    }

    pub fn to_json(&self) -> String {
        serde_json::to_string(self).unwrap_or_else(|error| {
            format!("{{\"type\":\"log\",\"level\":\"warn\",\"message\":\"event encode failed: {error}\"}}")
        })
    }
}

/// Requests accepted by `ahk_ble_request`.
#[derive(Debug, Clone, PartialEq, Deserialize)]
#[serde(tag = "cmd", rename_all = "snake_case")]
pub enum Request {
    AdapterState,
    Scan {
        ms: u32,
    },
    Connect {
        address: String,
        #[serde(default)]
        name: Option<String>,
        attempt: u64,
    },
    Disconnect,
}

/// Result of `ahk_ble_write`, written as JSON into the caller's buffer.
#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct WriteOutcome {
    pub ok: bool,
    pub code: Option<Code>,
    pub status: Option<String>,
    pub protocol_error: Option<u8>,
    pub hresult: Option<String>,
    pub detail: Option<String>,
}

impl WriteOutcome {
    pub fn ok() -> Self {
        WriteOutcome {
            ok: true,
            code: None,
            status: None,
            protocol_error: None,
            hresult: None,
            detail: None,
        }
    }

    pub fn failed(code: Code, detail: impl Into<String>) -> Self {
        WriteOutcome {
            ok: false,
            code: Some(code),
            status: None,
            protocol_error: None,
            hresult: None,
            detail: Some(detail.into()),
        }
    }

    pub fn to_json(&self) -> String {
        serde_json::to_string(self)
            .unwrap_or_else(|_| "{\"ok\":false,\"code\":\"INTERNAL\"}".into())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn events_use_a_type_tag() {
        let json = Event::LinkUp {
            attempt: 3,
            address: "DC:7F:66:5E:CA:18".into(),
            name: "AhaKey 665E".into(),
            elapsed_ms: 812,
        }
        .to_json();
        assert_eq!(
            json,
            "{\"type\":\"link_up\",\"attempt\":3,\"address\":\"DC:7F:66:5E:CA:18\",\"name\":\"AhaKey 665E\",\"elapsed_ms\":812}"
        );
        let failure = Event::Failure {
            attempt: 1,
            code: Code::Unreachable,
            step: Step::Services,
            status: Some("Unreachable".into()),
            protocol_error: None,
            hresult: None,
            detail: None,
        }
        .to_json();
        assert!(failure.starts_with(
            "{\"type\":\"failure\",\"attempt\":1,\"code\":\"UNREACHABLE\",\"step\":\"services\""
        ));
    }

    #[test]
    fn requests_parse_from_json() {
        assert_eq!(
            serde_json::from_str::<Request>("{\"cmd\":\"scan\",\"ms\":4000}").unwrap(),
            Request::Scan { ms: 4000 }
        );
        assert_eq!(
            serde_json::from_str::<Request>(
                "{\"cmd\":\"connect\",\"address\":\"DC:7F:66:5E:CA:18\",\"attempt\":7}"
            )
            .unwrap(),
            Request::Connect {
                address: "DC:7F:66:5E:CA:18".into(),
                name: None,
                attempt: 7
            }
        );
        assert_eq!(
            serde_json::from_str::<Request>("{\"cmd\":\"disconnect\"}").unwrap(),
            Request::Disconnect
        );
        assert!(serde_json::from_str::<Request>("{\"cmd\":\"reboot\"}").is_err());
    }

    #[test]
    fn write_outcome_serializes_both_shapes() {
        assert_eq!(
            WriteOutcome::ok().to_json(),
            "{\"ok\":true,\"code\":null,\"status\":null,\"protocol_error\":null,\"hresult\":null,\"detail\":null}"
        );
        let failed = WriteOutcome::failed(Code::NotLinked, "no link").to_json();
        assert!(failed.contains("\"code\":\"NOT_LINKED\""));
    }
}
