//! Stable failure codes shared with the Java client, and the pure mappings
//! from WinRT status values to those codes. Everything here is platform
//! independent so it can be unit-tested on any host.

use serde::Serialize;

/// Why a link operation failed. The Java side turns each code into a
/// user-facing explanation, so the set must stay stable.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum Code {
    /// No Bluetooth adapter, or it cannot do Bluetooth LE central role.
    AdapterMissing,
    /// The adapter exists but its radio is off or disabled.
    RadioOff,
    /// Windows could not open a device for the address.
    NotFound,
    /// The keyboard did not answer the connection (out of range, asleep,
    /// connected to another host, or a stale address).
    Unreachable,
    /// The keyboard requires an encrypted or authenticated link that the
    /// current Windows pairing cannot provide.
    PairingRequired,
    /// The device has no AhaKey configuration service 0x7340.
    ConfigServiceMissing,
    /// Service 0x7340 lacks 0x7341, 0x7343 or 0x7344.
    CharacteristicMissing,
    /// Notifications on 0x7344 could not be enabled.
    NotifyFailed,
    /// The keyboard rejected a GATT request with an ATT error.
    GattRejected,
    /// A write was requested while no link is up.
    NotLinked,
    /// A WinRT operation did not finish in time.
    Timeout,
    /// The operation was cancelled by a newer request or by closing.
    Cancelled,
    /// Unexpected internal error.
    Internal,
}

/// Connection and write stages, reported with every step and failure.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum Step {
    Adapter,
    Scan,
    OpenDevice,
    Session,
    Services,
    Characteristics,
    Subscribe,
    Write,
}

/// `GattCommunicationStatus` values.
pub const GATT_SUCCESS: i32 = 0;
pub const GATT_UNREACHABLE: i32 = 1;
pub const GATT_PROTOCOL_ERROR: i32 = 2;
pub const GATT_ACCESS_DENIED: i32 = 3;

pub fn gatt_status_name(value: i32) -> &'static str {
    match value {
        GATT_SUCCESS => "Success",
        GATT_UNREACHABLE => "Unreachable",
        GATT_PROTOCOL_ERROR => "ProtocolError",
        GATT_ACCESS_DENIED => "AccessDenied",
        _ => "Unknown",
    }
}

/// `BluetoothError` values reported by the advertisement watcher.
pub fn bluetooth_error_name(value: i32) -> &'static str {
    match value {
        0 => "Success",
        1 => "RadioNotAvailable",
        2 => "ResourceInUse",
        3 => "DeviceNotConnected",
        4 => "OtherError",
        5 => "DisabledByPolicy",
        6 => "NotSupported",
        7 => "DisabledByUser",
        8 => "ConsentRequired",
        9 => "TransportNotSupported",
        _ => "Unknown",
    }
}

/// `Windows.Devices.Radios.RadioState` values.
pub fn radio_state_name(value: i32) -> &'static str {
    match value {
        1 => "on",
        2 => "off",
        3 => "disabled",
        _ => "unknown",
    }
}

/// ATT errors that mean the link lacks the security the keyboard asks for
/// (insufficient authentication, authorization, encryption key size, encryption).
pub fn is_security_att_error(protocol_error: u8) -> bool {
    matches!(protocol_error, 0x05 | 0x08 | 0x0C | 0x0F)
}

/// HRESULTs Windows returns for the same security failures
/// (E_BLUETOOTH_ATT_INSUFFICIENT_*), plus E_ACCESSDENIED.
pub fn is_security_hresult(hresult: u32) -> bool {
    matches!(
        hresult,
        0x8065_0005 | 0x8065_0008 | 0x8065_000C | 0x8065_000F | 0x8007_0005
    )
}

/// Maps a non-success GATT result to a failure code for the given step.
pub fn classify_gatt(status: i32, protocol_error: Option<u8>, step: Step) -> Code {
    match status {
        GATT_SUCCESS => Code::Internal,
        GATT_UNREACHABLE => Code::Unreachable,
        GATT_ACCESS_DENIED => Code::PairingRequired,
        GATT_PROTOCOL_ERROR => match protocol_error {
            Some(error) if is_security_att_error(error) => Code::PairingRequired,
            _ if step == Step::Subscribe => Code::NotifyFailed,
            _ => Code::GattRejected,
        },
        _ => Code::Internal,
    }
}

/// Maps an HRESULT thrown by a WinRT call to a failure code.
pub fn classify_hresult(hresult: u32, step: Step) -> Code {
    if is_security_hresult(hresult) {
        return Code::PairingRequired;
    }
    match hresult {
        // ERROR_CANCELLED, E_ABORT
        0x8007_04C7 | 0x8000_4004 => Code::Cancelled,
        // ERROR_DEVICE_NOT_CONNECTED, ERROR_SEM_TIMEOUT, E_BLUETOOTH_ATT_* timeouts
        0x8007_048F | 0x8007_0079 => Code::Unreachable,
        // ERROR_NOT_FOUND, ERROR_FILE_NOT_FOUND
        0x8007_0490 | 0x8007_0002 => Code::NotFound,
        _ => match step {
            Step::OpenDevice => Code::NotFound,
            Step::Subscribe => Code::NotifyFailed,
            Step::Adapter => Code::AdapterMissing,
            _ => Code::Unreachable,
        },
    }
}

/// Maps a watcher stop error to the adapter problem it implies, if any.
pub fn classify_watcher_error(value: i32) -> Option<Code> {
    match value {
        0 => None,
        1 | 7 => Some(Code::RadioOff),
        5 | 6 | 8 | 9 => Some(Code::AdapterMissing),
        _ => None,
    }
}

pub fn hresult_text(hresult: u32) -> String {
    format!("0x{hresult:08X}")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn unreachable_status_is_unreachable_at_every_step() {
        for step in [
            Step::Services,
            Step::Characteristics,
            Step::Subscribe,
            Step::Write,
        ] {
            assert_eq!(
                classify_gatt(GATT_UNREACHABLE, None, step),
                Code::Unreachable
            );
        }
    }

    #[test]
    fn security_att_errors_ask_for_pairing() {
        for error in [0x05u8, 0x08, 0x0C, 0x0F] {
            assert_eq!(
                classify_gatt(GATT_PROTOCOL_ERROR, Some(error), Step::Write),
                Code::PairingRequired
            );
        }
        assert_eq!(
            classify_gatt(GATT_ACCESS_DENIED, None, Step::Services),
            Code::PairingRequired
        );
    }

    #[test]
    fn other_protocol_errors_depend_on_step() {
        assert_eq!(
            classify_gatt(GATT_PROTOCOL_ERROR, Some(0x03), Step::Subscribe),
            Code::NotifyFailed
        );
        assert_eq!(
            classify_gatt(GATT_PROTOCOL_ERROR, Some(0x03), Step::Write),
            Code::GattRejected
        );
        assert_eq!(
            classify_gatt(GATT_PROTOCOL_ERROR, None, Step::Services),
            Code::GattRejected
        );
    }

    #[test]
    fn hresults_map_to_codes() {
        assert_eq!(
            classify_hresult(0x8065_000F, Step::Write),
            Code::PairingRequired
        );
        assert_eq!(
            classify_hresult(0x8065_0005, Step::Subscribe),
            Code::PairingRequired
        );
        assert_eq!(
            classify_hresult(0x8007_04C7, Step::Services),
            Code::Cancelled
        );
        assert_eq!(
            classify_hresult(0x8007_048F, Step::Write),
            Code::Unreachable
        );
        assert_eq!(
            classify_hresult(0x8007_0490, Step::Services),
            Code::NotFound
        );
        assert_eq!(
            classify_hresult(0x8000_FFFF, Step::OpenDevice),
            Code::NotFound
        );
        assert_eq!(
            classify_hresult(0x8000_FFFF, Step::Subscribe),
            Code::NotifyFailed
        );
        assert_eq!(
            classify_hresult(0x8000_FFFF, Step::Services),
            Code::Unreachable
        );
    }

    #[test]
    fn watcher_errors_point_at_the_radio_or_adapter() {
        assert_eq!(classify_watcher_error(0), None);
        assert_eq!(classify_watcher_error(1), Some(Code::RadioOff));
        assert_eq!(classify_watcher_error(7), Some(Code::RadioOff));
        assert_eq!(classify_watcher_error(6), Some(Code::AdapterMissing));
        assert_eq!(classify_watcher_error(2), None);
    }

    #[test]
    fn names_and_serialization_are_stable() {
        assert_eq!(gatt_status_name(1), "Unreachable");
        assert_eq!(bluetooth_error_name(7), "DisabledByUser");
        assert_eq!(radio_state_name(2), "off");
        assert_eq!(
            serde_json::to_string(&Code::PairingRequired).unwrap(),
            "\"PAIRING_REQUIRED\""
        );
        assert_eq!(
            serde_json::to_string(&Step::OpenDevice).unwrap(),
            "\"open_device\""
        );
        assert_eq!(hresult_text(0x8065_000F), "0x8065000F");
    }
}
