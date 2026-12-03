//! WinRT backend. Runs only on the engine's worker thread (MTA). WinRT event
//! handlers run on the WinRT thread pool and only push events to the queue.
//!
//! Connection steps follow the old C# driver where it worked on real
//! keyboards (uncached discovery, notification handler attached before the
//! CCCD write, five CCCD retries on Unreachable) and fix what it got wrong:
//! the GATT session keeps the link (`MaintainConnection`), only service
//! 0x7340 is used, and the link is reported up only after notifications are
//! confirmed on. Every wait has a time limit and stops when cancelled.

use crate::codes::{self, Code, Step};
use crate::engine::{Backend, CancelToken};
use crate::events::{Event, Source, WriteOutcome};
use crate::queue::EventQueue;
use crate::util;
use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{self, RecvTimeoutError};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use windows::core::{Interface, Ref, RuntimeType, GUID};
use windows::Devices::Bluetooth::Advertisement::{
    BluetoothLEAdvertisementReceivedEventArgs, BluetoothLEAdvertisementWatcher,
    BluetoothLEAdvertisementWatcherStoppedEventArgs, BluetoothLEScanningMode,
};
use windows::Devices::Bluetooth::GenericAttributeProfile::{
    GattCharacteristic, GattClientCharacteristicConfigurationDescriptorValue,
    GattCommunicationStatus, GattDeviceService, GattProtectionLevel, GattSession,
    GattSessionStatus, GattSessionStatusChangedEventArgs, GattValueChangedEventArgs,
    GattWriteOption,
};
use windows::Devices::Bluetooth::{
    BluetoothAdapter, BluetoothCacheMode, BluetoothConnectionStatus, BluetoothLEDevice,
};
use windows::Devices::Enumeration::DeviceInformation;
use windows::Foundation::{IReference, TypedEventHandler};
use windows::Storage::Streams::{DataReader, DataWriter};
use windows_future::{IAsyncInfo, IAsyncOperation};

const CONNECT_BUDGET: Duration = Duration::from_secs(25);
const OPEN_TIMEOUT: Duration = Duration::from_secs(10);
const SESSION_TIMEOUT: Duration = Duration::from_secs(5);
const SERVICES_TIMEOUT: Duration = Duration::from_secs(15);
const CHARACTERISTICS_TIMEOUT: Duration = Duration::from_secs(10);
const CCCD_TIMEOUT: Duration = Duration::from_secs(5);
const CCCD_TRIES: u32 = 5;
const CCCD_RETRY_DELAY: Duration = Duration::from_millis(500);
const KNOWN_DEVICES_TIMEOUT: Duration = Duration::from_secs(5);
const MAX_ADVERT_ADDRESSES: usize = 512;

pub fn init_worker_thread(queue: &EventQueue) {
    use windows::Win32::System::Com::{CoInitializeEx, COINIT_MULTITHREADED};
    let result = unsafe { CoInitializeEx(None, COINIT_MULTITHREADED) };
    if result.is_err() {
        queue.push(Event::log(
            "warn",
            format!(
                "CoInitializeEx(MTA) returned {}",
                codes::hresult_text(result.0 as u32)
            ),
        ));
    }
}

enum Wait {
    Timeout,
    Cancelled,
    Win(windows::core::Error),
}

/// Waits for a WinRT operation with a time limit, checking for cancellation
/// every 100 ms. A timed out or cancelled operation is cancelled in WinRT too.
fn wait<T>(
    op: IAsyncOperation<T>,
    timeout: Duration,
    cancel: &CancelToken,
    since: u64,
) -> Result<T, Wait>
where
    T: RuntimeType + Send + 'static,
{
    let (sender, receiver) = mpsc::channel();
    op.when(move |result| {
        let _ = sender.send(result);
    })
    .map_err(Wait::Win)?;
    let deadline = Instant::now() + timeout;
    loop {
        let now = Instant::now();
        let slice = deadline
            .saturating_duration_since(now)
            .min(Duration::from_millis(100));
        match receiver.recv_timeout(slice) {
            Ok(Ok(value)) => return Ok(value),
            Ok(Err(error)) => return Err(Wait::Win(error)),
            Err(RecvTimeoutError::Timeout) => {
                if cancel.is_cancelled(since) {
                    cancel_op(&op);
                    return Err(Wait::Cancelled);
                }
                if Instant::now() >= deadline {
                    cancel_op(&op);
                    return Err(Wait::Timeout);
                }
            }
            Err(RecvTimeoutError::Disconnected) => return Err(Wait::Timeout),
        }
    }
}

fn cancel_op<T: RuntimeType + 'static>(op: &IAsyncOperation<T>) {
    if let Ok(info) = op.cast::<IAsyncInfo>() {
        let _ = info.Cancel();
    }
}

fn sleep_unless_cancelled(duration: Duration, cancel: &CancelToken, since: u64) -> bool {
    let deadline = Instant::now() + duration;
    while Instant::now() < deadline {
        if cancel.is_cancelled(since) {
            return false;
        }
        std::thread::sleep(
            Duration::from_millis(50).min(deadline.saturating_duration_since(Instant::now())),
        );
    }
    !cancel.is_cancelled(since)
}

fn guid(short: u16) -> GUID {
    GUID::from_u128(util::uuid16_to_u128(short))
}

fn short_of(uuid: GUID) -> Option<u16> {
    util::short_uuid(uuid.to_u128())
}

fn protocol_error(value: windows::core::Result<IReference<u8>>) -> Option<u8> {
    value.ok().and_then(|reference| reference.Value().ok())
}

fn hresult_of(error: &windows::core::Error) -> u32 {
    error.code().0 as u32
}

fn elapsed_ms(start: Instant) -> u64 {
    start.elapsed().as_millis() as u64
}

/// Details of one failed step, before it becomes a `failure` event.
struct StepError {
    step: Step,
    code: Code,
    status: Option<String>,
    protocol_error: Option<u8>,
    hresult: Option<String>,
    detail: Option<String>,
}

impl StepError {
    fn new(step: Step, code: Code, detail: impl Into<String>) -> Self {
        StepError {
            step,
            code,
            status: None,
            protocol_error: None,
            hresult: None,
            detail: Some(detail.into()),
        }
    }

    fn from_wait(step: Step, wait: Wait, what: &str) -> Self {
        match wait {
            Wait::Timeout => StepError::new(
                step,
                Code::Timeout,
                format!("{what} did not finish in time"),
            ),
            Wait::Cancelled => {
                StepError::new(step, Code::Cancelled, format!("{what} was cancelled"))
            }
            Wait::Win(error) => StepError::from_error(step, &error, what),
        }
    }

    fn from_error(step: Step, error: &windows::core::Error, what: &str) -> Self {
        let hresult = hresult_of(error);
        StepError {
            step,
            code: codes::classify_hresult(hresult, step),
            status: None,
            protocol_error: None,
            hresult: Some(codes::hresult_text(hresult)),
            detail: Some(format!("{what}: {}", error.message())),
        }
    }

    fn from_gatt(
        step: Step,
        status: GattCommunicationStatus,
        protocol_error: Option<u8>,
        what: &str,
    ) -> Self {
        StepError {
            step,
            code: codes::classify_gatt(status.0, protocol_error, step),
            status: Some(codes::gatt_status_name(status.0).into()),
            protocol_error,
            hresult: None,
            detail: Some(what.into()),
        }
    }

    fn is_security(&self) -> bool {
        self.code == Code::PairingRequired
    }

    fn into_write_outcome(self) -> WriteOutcome {
        WriteOutcome {
            ok: false,
            code: Some(self.code),
            status: self.status,
            protocol_error: self.protocol_error,
            hresult: self.hresult,
            detail: self.detail,
        }
    }
}

/// Everything opened for one connection. Dropping it removes every handler
/// and closes every WinRT object, so a failed or replaced attempt never leaks.
struct Link {
    attempt: u64,
    address: u64,
    name: String,
    device: BluetoothLEDevice,
    status_token: Option<i64>,
    session: Option<GattSession>,
    session_token: Option<i64>,
    service: Option<GattDeviceService>,
    data: Option<GattCharacteristic>,
    command: Option<GattCharacteristic>,
    notify: Option<GattCharacteristic>,
    notify_token: Option<i64>,
    /// True between `link_up` and the first `link_down`. Whoever flips it to
    /// false reports the drop, so it is reported exactly once.
    up: Arc<AtomicBool>,
    protection_raised: bool,
}

impl Drop for Link {
    fn drop(&mut self) {
        if let (Some(notify), Some(token)) = (&self.notify, self.notify_token.take()) {
            let _ = notify.RemoveValueChanged(token);
        }
        if let (Some(session), Some(token)) = (&self.session, self.session_token.take()) {
            let _ = session.RemoveSessionStatusChanged(token);
        }
        if let Some(token) = self.status_token.take() {
            let _ = self.device.RemoveConnectionStatusChanged(token);
        }
        self.data = None;
        self.command = None;
        self.notify = None;
        if let Some(service) = self.service.take() {
            let _ = service.Close();
        }
        if let Some(session) = self.session.take() {
            let _ = session.Close();
        }
        let _ = self.device.Close();
    }
}

pub struct WinRtBackend {
    queue: Arc<EventQueue>,
    cancel: CancelToken,
    link: Option<Link>,
}

impl WinRtBackend {
    pub fn new(queue: Arc<EventQueue>, cancel: CancelToken) -> Self {
        WinRtBackend {
            queue,
            cancel,
            link: None,
        }
    }

    fn step_ok(&self, attempt: u64, step: Step, start: Instant, detail: impl Into<String>) {
        self.queue.push(Event::Step {
            attempt,
            step,
            ok: true,
            status: None,
            protocol_error: None,
            hresult: None,
            elapsed_ms: elapsed_ms(start),
            detail: Some(detail.into()),
        });
    }

    fn report_failure(&self, attempt: u64, start: Instant, error: StepError) {
        self.queue.push(Event::Step {
            attempt,
            step: error.step,
            ok: false,
            status: error.status.clone(),
            protocol_error: error.protocol_error,
            hresult: error.hresult.clone(),
            elapsed_ms: elapsed_ms(start),
            detail: error.detail.clone(),
        });
        self.queue.push(Event::Failure {
            attempt,
            code: error.code,
            step: error.step,
            status: error.status,
            protocol_error: error.protocol_error,
            hresult: error.hresult,
            detail: error.detail,
        });
    }

    fn remaining(deadline: Instant, cap: Duration) -> Duration {
        deadline
            .saturating_duration_since(Instant::now())
            .min(cap)
            .max(Duration::from_millis(1))
    }

    fn open_link(
        &self,
        address: u64,
        name: String,
        attempt: u64,
        since: u64,
        start: Instant,
    ) -> Result<Link, StepError> {
        let deadline = start + CONNECT_BUDGET;

        // 1. Device object. This does not connect yet; the first GATT call does.
        let op = BluetoothLEDevice::FromBluetoothAddressAsync(address).map_err(|e| {
            StepError::from_error(Step::OpenDevice, &e, "FromBluetoothAddressAsync")
        })?;
        let device = wait(
            op,
            Self::remaining(deadline, OPEN_TIMEOUT),
            &self.cancel,
            since,
        )
        .map_err(|w| StepError::from_wait(Step::OpenDevice, w, "FromBluetoothAddressAsync"))?;
        let device_name = device.Name().map(|n| n.to_string()).unwrap_or_default();
        let status = device
            .ConnectionStatus()
            .map(|s| {
                if s == BluetoothConnectionStatus::Connected {
                    "Connected"
                } else {
                    "Disconnected"
                }
            })
            .unwrap_or("?");
        self.step_ok(
            attempt,
            Step::OpenDevice,
            start,
            format!("name={device_name} windows_status={status}"),
        );
        let up = Arc::new(AtomicBool::new(false));
        let mut link = Link {
            attempt,
            address,
            name: if name.is_empty() { device_name } else { name },
            device,
            status_token: None,
            session: None,
            session_token: None,
            service: None,
            data: None,
            command: None,
            notify: None,
            notify_token: None,
            up: up.clone(),
            protection_raised: false,
        };
        {
            let queue = self.queue.clone();
            let up = up.clone();
            let handler = TypedEventHandler::new(
                move |sender: Ref<BluetoothLEDevice>, _: Ref<windows::core::IInspectable>| {
                    let disconnected = sender
                        .ok()
                        .and_then(|d| d.ConnectionStatus())
                        .map(|s| s == BluetoothConnectionStatus::Disconnected)
                        .unwrap_or(false);
                    if disconnected && up.swap(false, Ordering::SeqCst) {
                        queue.push(Event::LinkDown {
                            attempt,
                            reason: "device_disconnected".into(),
                            detail: Some("Windows reported the keyboard disconnected".into()),
                        });
                    }
                    Ok(())
                },
            );
            link.status_token = link.device.ConnectionStatusChanged(&handler).ok();
        }

        // 2. GATT session that keeps the link up. Not fatal when unavailable.
        let session_start = Instant::now();
        let session = link
            .device
            .BluetoothDeviceId()
            .and_then(|id| GattSession::FromDeviceIdAsync(&id));
        match session {
            Ok(op) => {
                match wait(
                    op,
                    Self::remaining(deadline, SESSION_TIMEOUT),
                    &self.cancel,
                    since,
                ) {
                    Ok(session) => {
                        let can_maintain = session.CanMaintainConnection().unwrap_or(false);
                        let maintained =
                            can_maintain && session.SetMaintainConnection(true).is_ok();
                        let queue = self.queue.clone();
                        let up = up.clone();
                        let handler = TypedEventHandler::new(
                        move |_: Ref<GattSession>, args: Ref<GattSessionStatusChangedEventArgs>| {
                            if let Ok(args) = args.ok() {
                                let closed = args.Status().map(|s| s == GattSessionStatus::Closed).unwrap_or(false);
                                if closed && up.swap(false, Ordering::SeqCst) {
                                    let error = args.Error().map(|e| codes::bluetooth_error_name(e.0)).unwrap_or("?");
                                    queue.push(Event::LinkDown {
                                        attempt,
                                        reason: "session_closed".into(),
                                        detail: Some(format!("GATT session closed: {error}")),
                                    });
                                }
                            }
                            Ok(())
                        },
                    );
                        link.session_token = session.SessionStatusChanged(&handler).ok();
                        link.session = Some(session);
                        self.step_ok(
                            attempt,
                            Step::Session,
                            session_start,
                            format!("maintain_connection={maintained}"),
                        );
                    }
                    Err(Wait::Cancelled) => {
                        return Err(StepError::new(
                            Step::Session,
                            Code::Cancelled,
                            "GattSession was cancelled",
                        ))
                    }
                    Err(other) => {
                        let error = StepError::from_wait(
                            Step::Session,
                            other,
                            "GattSession.FromDeviceIdAsync",
                        );
                        self.queue.push(Event::log(
                            "warn",
                            format!(
                                "GATT session unavailable, continuing without it: {:?}",
                                error.detail
                            ),
                        ));
                    }
                }
            }
            Err(error) => self.queue.push(Event::log(
                "warn",
                format!(
                    "GATT session unavailable, continuing without it: {}",
                    error.message()
                ),
            )),
        }

        // 3. Configuration service 0x7340, uncached so Windows asks the keyboard.
        let services_start = Instant::now();
        let op = link
            .device
            .GetGattServicesForUuidWithCacheModeAsync(
                guid(util::CONFIG_SERVICE),
                BluetoothCacheMode::Uncached,
            )
            .map_err(|e| StepError::from_error(Step::Services, &e, "GetGattServicesForUuid"))?;
        let result = wait(
            op,
            Self::remaining(deadline, SERVICES_TIMEOUT),
            &self.cancel,
            since,
        )
        .map_err(|w| StepError::from_wait(Step::Services, w, "GetGattServicesForUuid(0x7340)"))?;
        let status = result
            .Status()
            .map_err(|e| StepError::from_error(Step::Services, &e, "services status"))?;
        if status != GattCommunicationStatus::Success {
            return Err(StepError::from_gatt(
                Step::Services,
                status,
                protocol_error(result.ProtocolError()),
                "GetGattServicesForUuid(0x7340)",
            ));
        }
        let services: Vec<GattDeviceService> = match result.Services() {
            Ok(list) => (0..list.Size().unwrap_or(0))
                .filter_map(|i| list.GetAt(i).ok())
                .collect(),
            Err(_) => Vec::new(),
        };
        let mut services = services.into_iter();
        let Some(service) = services.next() else {
            let listing = self.list_services(&link.device, deadline, since);
            return Err(StepError::new(
                Step::Services,
                Code::ConfigServiceMissing,
                format!("service 0x7340 not found; services on the device: {listing}"),
            ));
        };
        for extra in services {
            let _ = extra.Close();
        }
        link.service = Some(service.clone());
        self.step_ok(
            attempt,
            Step::Services,
            services_start,
            "service 0x7340 found",
        );

        // 4. Characteristics inside 0x7340 only.
        let chars_start = Instant::now();
        let op = service
            .GetCharacteristicsWithCacheModeAsync(BluetoothCacheMode::Uncached)
            .map_err(|e| StepError::from_error(Step::Characteristics, &e, "GetCharacteristics"))?;
        let result = wait(
            op,
            Self::remaining(deadline, CHARACTERISTICS_TIMEOUT),
            &self.cancel,
            since,
        )
        .map_err(|w| {
            StepError::from_wait(Step::Characteristics, w, "GetCharacteristics(0x7340)")
        })?;
        let status = result.Status().map_err(|e| {
            StepError::from_error(Step::Characteristics, &e, "characteristics status")
        })?;
        if status != GattCommunicationStatus::Success {
            return Err(StepError::from_gatt(
                Step::Characteristics,
                status,
                protocol_error(result.ProtocolError()),
                "GetCharacteristics(0x7340)",
            ));
        }
        let mut found: Vec<String> = Vec::new();
        if let Ok(list) = result.Characteristics() {
            for i in 0..list.Size().unwrap_or(0) {
                let Ok(characteristic) = list.GetAt(i) else {
                    continue;
                };
                let Some(short) = characteristic.Uuid().ok().and_then(short_of) else {
                    continue;
                };
                found.push(format!("{short:04X}"));
                match short {
                    util::DATA_CHAR if link.data.is_none() => link.data = Some(characteristic),
                    util::COMMAND_CHAR if link.command.is_none() => {
                        link.command = Some(characteristic)
                    }
                    util::NOTIFY_CHAR if link.notify.is_none() => {
                        link.notify = Some(characteristic)
                    }
                    _ => {}
                }
            }
        }
        let missing: Vec<&str> = [
            ("7341", link.data.is_none()),
            ("7343", link.command.is_none()),
            ("7344", link.notify.is_none()),
        ]
        .iter()
        .filter(|(_, absent)| *absent)
        .map(|(name, _)| *name)
        .collect();
        if !missing.is_empty() {
            return Err(StepError::new(
                Step::Characteristics,
                Code::CharacteristicMissing,
                format!("missing {}; found {}", missing.join(","), found.join(",")),
            ));
        }
        self.step_ok(
            attempt,
            Step::Characteristics,
            chars_start,
            format!("found {}", found.join(",")),
        );

        // 5. Notifications on 0x7344. The handler goes on before the CCCD
        //    write so the first notification is never missed.
        let subscribe_start = Instant::now();
        let notify = link.notify.clone().expect("checked above");
        {
            let queue = self.queue.clone();
            let handler = TypedEventHandler::new(
                move |_: Ref<GattCharacteristic>, args: Ref<GattValueChangedEventArgs>| {
                    if let Ok(args) = args.ok() {
                        let buffer = args.CharacteristicValue()?;
                        let length = buffer.Length()? as usize;
                        if length > util::MAX_NOTIFY_BYTES {
                            return Ok(());
                        }
                        let reader = DataReader::FromBuffer(&buffer)?;
                        let mut value = vec![0u8; length];
                        reader.ReadBytes(&mut value)?;
                        queue.push(Event::Notify {
                            channel: "7344".into(),
                            hex: util::to_hex(&value),
                        });
                    }
                    Ok(())
                },
            );
            link.notify_token = Some(
                notify
                    .ValueChanged(&handler)
                    .map_err(|e| StepError::from_error(Step::Subscribe, &e, "ValueChanged"))?,
            );
        }
        let properties = notify.CharacteristicProperties().map(|p| p.0).unwrap_or(0);
        let value = if properties & 0x10 != 0 {
            GattClientCharacteristicConfigurationDescriptorValue::Notify
        } else if properties & 0x20 != 0 {
            GattClientCharacteristicConfigurationDescriptorValue::Indicate
        } else {
            return Err(StepError::new(
                Step::Subscribe,
                Code::NotifyFailed,
                format!(
                    "0x7344 supports neither notify nor indicate (properties 0x{properties:X})"
                ),
            ));
        };
        let mut last_error: Option<StepError> = None;
        let mut tries = 0;
        while tries < CCCD_TRIES {
            tries += 1;
            let outcome = notify
                .WriteClientCharacteristicConfigurationDescriptorWithResultAsync(value)
                .map_err(Wait::Win)
                .and_then(|op| {
                    wait(
                        op,
                        Self::remaining(deadline, CCCD_TIMEOUT),
                        &self.cancel,
                        since,
                    )
                });
            let error = match outcome {
                Ok(result) => {
                    let status = result
                        .Status()
                        .unwrap_or(GattCommunicationStatus::Unreachable);
                    if status == GattCommunicationStatus::Success {
                        last_error = None;
                        break;
                    }
                    StepError::from_gatt(
                        Step::Subscribe,
                        status,
                        protocol_error(result.ProtocolError()),
                        "CCCD write",
                    )
                }
                Err(Wait::Cancelled) => {
                    return Err(StepError::new(
                        Step::Subscribe,
                        Code::Cancelled,
                        "CCCD write was cancelled",
                    ))
                }
                Err(other) => StepError::from_wait(Step::Subscribe, other, "CCCD write"),
            };
            if error.is_security() && !link.protection_raised {
                // The keyboard asks for an encrypted link: request it once.
                link.protection_raised = true;
                let _ = notify.SetProtectionLevel(GattProtectionLevel::EncryptionRequired);
                self.queue.push(Event::log(
                    "info",
                    "keyboard asked for encryption; retrying with EncryptionRequired",
                ));
                last_error = Some(error);
                continue;
            }
            let retry = error.code == Code::Unreachable || error.code == Code::Timeout;
            last_error = Some(error);
            if !retry || !sleep_unless_cancelled(CCCD_RETRY_DELAY, &self.cancel, since) {
                break;
            }
        }
        if let Some(error) = last_error {
            return Err(error);
        }
        self.step_ok(
            attempt,
            Step::Subscribe,
            subscribe_start,
            format!("notifications on after {tries} tries"),
        );
        Ok(link)
    }

    /// Lists the services the device exposes, for the failure detail only.
    fn list_services(&self, device: &BluetoothLEDevice, deadline: Instant, since: u64) -> String {
        let Ok(op) = device.GetGattServicesWithCacheModeAsync(BluetoothCacheMode::Uncached) else {
            return "unknown".into();
        };
        let Ok(result) = wait(
            op,
            Self::remaining(deadline, Duration::from_secs(8)),
            &self.cancel,
            since,
        ) else {
            return "unknown".into();
        };
        let mut names = Vec::new();
        if let Ok(list) = result.Services() {
            for i in 0..list.Size().unwrap_or(0) {
                if let Ok(service) = list.GetAt(i) {
                    if let Ok(uuid) = service.Uuid() {
                        names.push(match short_of(uuid) {
                            Some(short) => format!("{short:04X}"),
                            None => format!("{uuid:?}"),
                        });
                    }
                    let _ = service.Close();
                }
            }
        }
        if names.is_empty() {
            "none".into()
        } else {
            names.join(",")
        }
    }

    fn known_devices(&self, since: u64) -> Vec<(u64, String, Source)> {
        let mut found: Vec<(u64, String, Source)> = Vec::new();
        let selectors = [
            (
                BluetoothLEDevice::GetDeviceSelectorFromConnectionStatus(
                    BluetoothConnectionStatus::Connected,
                ),
                Source::Connected,
            ),
            (
                BluetoothLEDevice::GetDeviceSelectorFromPairingState(true),
                Source::Paired,
            ),
        ];
        for (selector, source) in selectors {
            let Ok(selector) = selector else { continue };
            let Ok(op) = DeviceInformation::FindAllAsyncAqsFilter(&selector) else {
                continue;
            };
            let Ok(list) = wait(op, KNOWN_DEVICES_TIMEOUT, &self.cancel, since) else {
                continue;
            };
            for i in 0..list.Size().unwrap_or(0) {
                let Ok(info) = list.GetAt(i) else { continue };
                let name = info.Name().map(|n| n.to_string()).unwrap_or_default();
                if !util::candidate_name(&name) {
                    continue;
                }
                let Some(address) = info
                    .Id()
                    .ok()
                    .and_then(|id| util::address_from_device_id(&id.to_string()))
                else {
                    continue;
                };
                if !found.iter().any(|(a, _, _)| *a == address) {
                    found.push((address, name, source));
                }
            }
        }
        found
    }

    fn write_chunk(
        &self,
        characteristic: &GattCharacteristic,
        chunk: &[u8],
        deadline: Instant,
        since: u64,
    ) -> Result<(), StepError> {
        let writer =
            DataWriter::new().map_err(|e| StepError::from_error(Step::Write, &e, "DataWriter"))?;
        writer
            .WriteBytes(chunk)
            .map_err(|e| StepError::from_error(Step::Write, &e, "WriteBytes"))?;
        let buffer = writer
            .DetachBuffer()
            .map_err(|e| StepError::from_error(Step::Write, &e, "DetachBuffer"))?;
        let op = characteristic
            .WriteValueWithResultAndOptionAsync(&buffer, GattWriteOption::WriteWithResponse)
            .map_err(|e| StepError::from_error(Step::Write, &e, "WriteValue"))?;
        let result = wait(
            op,
            Self::remaining(deadline, Duration::from_secs(5)),
            &self.cancel,
            since,
        )
        .map_err(|w| StepError::from_wait(Step::Write, w, "WriteValue"))?;
        let status = result
            .Status()
            .unwrap_or(GattCommunicationStatus::Unreachable);
        if status == GattCommunicationStatus::Success {
            Ok(())
        } else {
            Err(StepError::from_gatt(
                Step::Write,
                status,
                protocol_error(result.ProtocolError()),
                "WriteValue",
            ))
        }
    }
}

#[derive(Default)]
struct Seen {
    name: String,
    rssi: Option<i16>,
    connectable: Option<bool>,
    has_config_service: bool,
}

impl Backend for WinRtBackend {
    fn adapter_state(&mut self) {
        let since = self.cancel.current();
        let adapter = BluetoothAdapter::GetDefaultAsync()
            .map_err(Wait::Win)
            .and_then(|op| wait(op, Duration::from_secs(3), &self.cancel, since));
        let event = match adapter {
            Ok(adapter) => {
                let radio = adapter
                    .GetRadioAsync()
                    .map_err(Wait::Win)
                    .and_then(|op| wait(op, Duration::from_secs(3), &self.cancel, since))
                    .ok()
                    .and_then(|radio| radio.State().ok())
                    .map(|state| codes::radio_state_name(state.0))
                    .unwrap_or("unknown");
                Event::Adapter {
                    present: true,
                    le_supported: adapter.IsLowEnergySupported().ok(),
                    central_supported: adapter.IsCentralRoleSupported().ok(),
                    radio: radio.into(),
                    address: adapter.BluetoothAddress().ok().map(util::format_address),
                    detail: None,
                }
            }
            Err(wait_error) => {
                let detail = match wait_error {
                    Wait::Win(error) => format!(
                        "no default Bluetooth adapter ({}: {})",
                        codes::hresult_text(hresult_of(&error)),
                        error.message()
                    ),
                    Wait::Timeout => "BluetoothAdapter.GetDefaultAsync did not answer".into(),
                    Wait::Cancelled => "cancelled".into(),
                };
                Event::Adapter {
                    present: false,
                    le_supported: None,
                    central_supported: None,
                    radio: "unknown".into(),
                    address: None,
                    detail: Some(detail),
                }
            }
        };
        self.queue.push(event);
    }

    fn scan(&mut self, duration: Duration) {
        let since = self.cancel.current();
        let start = Instant::now();
        let known = self.known_devices(since);
        for (address, name, source) in &known {
            self.queue.push(Event::Device {
                address: util::format_address(*address),
                name: name.clone(),
                rssi: None,
                connectable: None,
                source: *source,
                has_config_service: false,
            });
        }

        let seen: Arc<Mutex<HashMap<u64, Seen>>> = Arc::new(Mutex::new(HashMap::new()));
        let stopped: Arc<Mutex<Option<i32>>> = Arc::new(Mutex::new(None));
        let mut watcher_error: Option<String> = None;
        let mut watcher_code: Option<Code> = None;
        match BluetoothLEAdvertisementWatcher::new() {
            Ok(watcher) => {
                let _ = watcher.SetScanningMode(BluetoothLEScanningMode::Active);
                let config_uuid = guid(util::CONFIG_SERVICE);
                let received = {
                    let seen = seen.clone();
                    TypedEventHandler::new(
                        move |_: Ref<BluetoothLEAdvertisementWatcher>, args: Ref<BluetoothLEAdvertisementReceivedEventArgs>| {
                            let Ok(args) = args.ok() else { return Ok(()) };
                            let address = args.BluetoothAddress()?;
                            let advertisement = args.Advertisement()?;
                            let name = advertisement.LocalName().map(|n| n.to_string()).unwrap_or_default();
                            let has_config = advertisement
                                .ServiceUuids()
                                .map(|list| (0..list.Size().unwrap_or(0)).any(|i| list.GetAt(i).map(|u| u == config_uuid).unwrap_or(false)))
                                .unwrap_or(false);
                            let rssi = args.RawSignalStrengthInDBm().ok();
                            let connectable = args.IsConnectable().ok();
                            if let Ok(mut map) = seen.lock() {
                                if map.len() >= MAX_ADVERT_ADDRESSES && !map.contains_key(&address) {
                                    return Ok(());
                                }
                                let entry = map.entry(address).or_default();
                                if !name.is_empty() {
                                    entry.name = name;
                                }
                                if rssi.is_some() {
                                    entry.rssi = rssi;
                                }
                                if connectable == Some(true) || entry.connectable.is_none() {
                                    entry.connectable = connectable;
                                }
                                entry.has_config_service |= has_config;
                            }
                            Ok(())
                        },
                    )
                };
                let on_stopped = {
                    let stopped = stopped.clone();
                    TypedEventHandler::new(
                        move |_: Ref<BluetoothLEAdvertisementWatcher>, args: Ref<BluetoothLEAdvertisementWatcherStoppedEventArgs>| {
                            let code = args.ok().and_then(|a| a.Error()).map(|e| e.0).unwrap_or(4);
                            if let Ok(mut slot) = stopped.lock() {
                                *slot = Some(code);
                            }
                            Ok(())
                        },
                    )
                };
                let received_token = watcher.Received(&received).ok();
                let stopped_token = watcher.Stopped(&on_stopped).ok();
                match watcher.Start() {
                    Ok(()) => {
                        sleep_unless_cancelled(duration, &self.cancel, since);
                        let _ = watcher.Stop();
                        let stop_deadline = Instant::now() + Duration::from_secs(1);
                        while Instant::now() < stop_deadline
                            && stopped.lock().map(|s| s.is_none()).unwrap_or(false)
                        {
                            std::thread::sleep(Duration::from_millis(20));
                        }
                    }
                    Err(error) => {
                        watcher_error = Some(format!(
                            "watcher did not start ({}: {})",
                            codes::hresult_text(hresult_of(&error)),
                            error.message()
                        ));
                        watcher_code = Some(Code::RadioOff);
                    }
                }
                if let Some(token) = received_token {
                    let _ = watcher.RemoveReceived(token);
                }
                if let Some(token) = stopped_token {
                    let _ = watcher.RemoveStopped(token);
                }
            }
            Err(error) => {
                watcher_error = Some(format!("watcher unavailable: {}", error.message()));
                watcher_code = Some(Code::AdapterMissing);
            }
        }
        if let Some(code) = stopped.lock().ok().and_then(|s| *s) {
            if code != 0 {
                watcher_error = Some(codes::bluetooth_error_name(code).into());
                watcher_code = codes::classify_watcher_error(code);
            }
        }

        let mut advert_matches = 0u32;
        if let Ok(map) = seen.lock() {
            for (address, entry) in map.iter() {
                if !(util::candidate_name(&entry.name) || entry.has_config_service) {
                    continue;
                }
                advert_matches += 1;
                self.queue.push(Event::Device {
                    address: util::format_address(*address),
                    name: entry.name.clone(),
                    rssi: entry.rssi,
                    connectable: entry.connectable,
                    source: Source::Advert,
                    has_config_service: entry.has_config_service,
                });
            }
        }
        self.queue.push(Event::ScanDone {
            advert_matches,
            known_matches: known.len() as u32,
            watcher_error,
            watcher_code,
            elapsed_ms: elapsed_ms(start),
        });
    }

    fn connect(&mut self, address: u64, name: String, attempt: u64) {
        self.disconnect("replaced");
        let since = self.cancel.current();
        let start = Instant::now();
        match self.open_link(address, name, attempt, since, start) {
            Ok(link) => {
                if self.cancel.is_cancelled(since) {
                    drop(link);
                    self.report_failure(
                        attempt,
                        start,
                        StepError::new(
                            Step::Subscribe,
                            Code::Cancelled,
                            "cancelled after connecting",
                        ),
                    );
                    return;
                }
                link.up.store(true, Ordering::SeqCst);
                self.queue.push(Event::LinkUp {
                    attempt,
                    address: util::format_address(link.address),
                    name: link.name.clone(),
                    elapsed_ms: elapsed_ms(start),
                });
                self.link = Some(link);
            }
            Err(error) => self.report_failure(attempt, start, error),
        }
    }

    fn disconnect(&mut self, reason: &str) {
        if let Some(link) = self.link.take() {
            let attempt = link.attempt;
            let was_up = link.up.swap(false, Ordering::SeqCst);
            drop(link);
            if was_up {
                self.queue.push(Event::LinkDown {
                    attempt,
                    reason: reason.into(),
                    detail: None,
                });
            }
        }
    }

    fn write(&mut self, channel: i32, data: &[u8], timeout: Duration) -> WriteOutcome {
        let since = self.cancel.current();
        let deadline = Instant::now() + timeout;
        let Some(link) = self.link.as_mut() else {
            return WriteOutcome::failed(Code::NotLinked, "no keyboard link");
        };
        if !link.up.load(Ordering::SeqCst) {
            return WriteOutcome::failed(Code::NotLinked, "the keyboard link is down");
        }
        let (characteristic, size) = if channel == 0 {
            (link.command.clone(), util::COMMAND_CHUNK)
        } else {
            (link.data.clone(), util::DATA_CHUNK)
        };
        let Some(characteristic) = characteristic else {
            return WriteOutcome::failed(
                Code::CharacteristicMissing,
                "write characteristic missing",
            );
        };
        let queue = self.queue.clone();
        for chunk in util::chunks(data, size) {
            let mut result = self.write_chunk(&characteristic, chunk, deadline, since);
            let link = self.link.as_mut().expect("link checked above");
            if matches!(&result, Err(error) if error.is_security()) && !link.protection_raised {
                link.protection_raised = true;
                for target in [&link.command, &link.data, &link.notify]
                    .into_iter()
                    .flatten()
                {
                    let _ = target.SetProtectionLevel(GattProtectionLevel::EncryptionRequired);
                }
                queue.push(Event::log(
                    "info",
                    "keyboard asked for encryption; retrying the write with EncryptionRequired",
                ));
                result = self.write_chunk(&characteristic, chunk, deadline, since);
            }
            if let Err(error) = result {
                return error.into_write_outcome();
            }
        }
        WriteOutcome::ok()
    }

    fn shutdown(&mut self) {
        self.disconnect("closed_by_app");
    }
}
