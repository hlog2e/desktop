//! Small pure helpers: addresses, hex, chunking, device filters.

/// AhaKey configuration service and characteristics (16-bit SIG-style UUIDs).
pub const CONFIG_SERVICE: u16 = 0x7340;
pub const DATA_CHAR: u16 = 0x7341;
pub const COMMAND_CHAR: u16 = 0x7343;
pub const NOTIFY_CHAR: u16 = 0x7344;

/// Same chunk sizes the old TCP driver used for 0x7343 and 0x7341 writes.
pub const COMMAND_CHUNK: usize = 20;
pub const DATA_CHUNK: usize = 200;

/// Notifications larger than this are dropped (the firmware never sends them).
pub const MAX_NOTIFY_BYTES: usize = 4096;

const BASE_UUID_LOW: u128 = 0x0000_0000_0000_1000_8000_0080_5F9B_34FB;

pub fn uuid16_to_u128(short: u16) -> u128 {
    BASE_UUID_LOW | ((short as u128) << 96)
}

/// Returns the 16-bit id when `uuid` is built on the Bluetooth base UUID.
pub fn short_uuid(uuid: u128) -> Option<u16> {
    let mask = !(0xFFFF_FFFFu128 << 96);
    if uuid & mask == BASE_UUID_LOW && (uuid >> 112) == 0 {
        Some(((uuid >> 96) & 0xFFFF) as u16)
    } else {
        None
    }
}

pub fn format_address(address: u64) -> String {
    let bytes = address.to_be_bytes();
    format!(
        "{:02X}:{:02X}:{:02X}:{:02X}:{:02X}:{:02X}",
        bytes[2], bytes[3], bytes[4], bytes[5], bytes[6], bytes[7]
    )
}

pub fn parse_address(text: &str) -> Option<u64> {
    let parts: Vec<&str> = text.trim().split([':', '-']).collect();
    if parts.len() != 6 {
        return None;
    }
    let mut value = 0u64;
    for part in parts {
        if part.len() != 2 {
            return None;
        }
        value = (value << 8) | u64::from_str_radix(part, 16).ok()?;
    }
    Some(value)
}

/// Reads the remote address from a Windows BLE interface id such as
/// `BluetoothLE#BluetoothLE00:11:22:33:44:55-aa:bb:cc:dd:ee:ff`.
pub fn address_from_device_id(id: &str) -> Option<u64> {
    if !id.starts_with("BluetoothLE#BluetoothLE") {
        return None;
    }
    parse_address(id.rsplit_once('-')?.1)
}

pub fn to_hex(bytes: &[u8]) -> String {
    let mut text = String::with_capacity(bytes.len() * 2);
    for byte in bytes {
        text.push_str(&format!("{byte:02x}"));
    }
    text
}

/// Splits a write into the chunk size of its characteristic. An empty write
/// still produces one empty chunk so the caller sees a result.
pub fn chunks(bytes: &[u8], size: usize) -> Vec<&[u8]> {
    if bytes.is_empty() {
        return vec![bytes];
    }
    bytes.chunks(size.max(1)).collect()
}

/// Same prefixes as the macOS app: "AhaKey …" and the older "vibe code …".
pub fn candidate_name(name: &str) -> bool {
    let lower = name.trim().to_ascii_lowercase();
    lower.starts_with("ahakey") || lower.starts_with("vibe code")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn uuid_round_trip() {
        let uuid = uuid16_to_u128(0x7340);
        assert_eq!(uuid, 0x0000_7340_0000_1000_8000_0080_5F9B_34FB);
        assert_eq!(short_uuid(uuid), Some(0x7340));
        assert_eq!(short_uuid(0x1234_5678_0000_1000_8000_0080_5F9B_34FB), None);
        assert_eq!(short_uuid(0x0000_7340_0000_1000_8000_0080_5F9B_34FC), None);
    }

    #[test]
    fn address_round_trip() {
        let address = parse_address("DC:7F:66:5E:CA:18").unwrap();
        assert_eq!(address, 0xDC7F_665E_CA18);
        assert_eq!(format_address(address), "DC:7F:66:5E:CA:18");
        assert_eq!(parse_address("dc-7f-68-5e-ca-18"), Some(0xDC7F_685E_CA18));
        assert_eq!(parse_address("DC:7F:66:5E:CA"), None);
        assert_eq!(parse_address("DC:7F:66:5E:CA:1G"), None);
    }

    #[test]
    fn reads_address_from_interface_id() {
        assert_eq!(
            address_from_device_id("BluetoothLE#BluetoothLEf4:4e:fc:f6:f4:ce-dc:7f:66:5e:ca:18"),
            Some(0xDC7F_665E_CA18)
        );
        assert_eq!(
            address_from_device_id("BluetoothLE#BluetoothLEf4:4e:fc:f6:f4:ce-bad"),
            None
        );
        assert_eq!(address_from_device_id("other-dc:7f:66:5e:ca:18"), None);
    }

    #[test]
    fn chunking_matches_the_old_driver() {
        let frame = [0u8; 45];
        let parts = chunks(&frame, COMMAND_CHUNK);
        assert_eq!(
            parts.iter().map(|p| p.len()).collect::<Vec<_>>(),
            vec![20, 20, 5]
        );
        assert_eq!(chunks(&[], COMMAND_CHUNK).len(), 1);
        assert_eq!(chunks(&[1u8; 1024], DATA_CHUNK).len(), 6);
    }

    #[test]
    fn hex_and_names() {
        assert_eq!(to_hex(&[0xAA, 0xBB, 0x00, 0xCC, 0xDD]), "aabb00ccdd");
        assert!(candidate_name("AhaKey 665E"));
        assert!(candidate_name("  ahakey"));
        assert!(candidate_name("vibe code keyboard"));
        assert!(!candidate_name("Alto Keys K98M"));
        assert!(!candidate_name(""));
    }
}
