using System;
using System.Collections.Generic;
using System.Linq;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;
using Windows.Devices.Bluetooth;
using Windows.Devices.Bluetooth.Advertisement;
using Windows.Devices.Bluetooth.GenericAttributeProfile;
using Windows.Devices.Enumeration;
using Windows.Foundation;
using Windows.Security.Cryptography;
using Windows.Storage.Streams;
namespace BLE_tcp_driver
{
    class BleCore
    {
        // "Magic" string for all BLE devices
        static string _aqsAllBLEDevices = "(System.Devices.Aep.ProtocolId:=\"{bb7bb05e-5972-42b5-94fc-76eaa7084d49}\")";
        static string[] _requestedBLEProperties = { "System.Devices.Aep.DeviceAddress", "System.Devices.Aep.Bluetooth.Le.IsConnectable", };
        static List<DeviceInformation> _deviceList = new List<DeviceInformation>();
        static DeviceWatcher watcher;

        /// <summary>알림 켜기가 Unreachable로 끝났을 때 다시 해 보는 최대 횟수</summary>
        private const int NotifyEnableTries = 5;

        // 지금 연결 시도의 GATT 검색 상태. WinRT 콜백 스레드에서도 바뀌어서 _discoverySync로 묶어요.
        private readonly object _discoverySync = new object();
        private int _pendingServiceCount = 0;
        private bool _discoveryFinalized = true;
        private readonly List<GattDeviceService> _services = new List<GattDeviceService>();
        private GattCharacteristic _subscribedNotifyCharacteristic;

        /// <summary>
        /// 콜백이 상태를 바꿀 수 있는 연결 시도 번호예요. 연결을 정리하면 0이 되고,
        /// 다른 번호의 콜백(늦게 온 이전 시도의 결과)은 무시해요.
        /// </summary>
        private int _liveAttempt;
        private readonly ConnectionAttempts _attempts = new ConnectionAttempts();

        /// <summary>
        /// 当前连接的服务 (目标特征所在的服务)
        /// </summary>
        public GattDeviceService CurrentService { get; private set; }

        /// <summary>
        /// 当前连接的蓝牙设备
        /// </summary>
        public BluetoothLEDevice CurrentDevice { get; private set; }

        /// <summary>
        /// 写特征对象 (命令 0x7343)
        /// </summary>
        public GattCharacteristic CurrentWriteCharacteristic { get; private set; }

        /// <summary>
        /// 数据写特征对象 (数据 0x7341)
        /// </summary>
        public GattCharacteristic CurrentDataCharacteristic { get; private set; }

        /// <summary>
        /// 通知特征对象 (通知 0x7344)
        /// </summary>
        public GattCharacteristic CurrentNotifyCharacteristic { get; private set; }

        public bool HasCompleteTargetCharacteristics
        {
            get
            {
                lock (_discoverySync)
                {
                    return CurrentDataCharacteristic != null
                        && CurrentWriteCharacteristic != null
                        && CurrentNotifyCharacteristic != null;
                }
            }
        }

        /// <summary>가장 최근 연결 시도의 번호 (끝났어도 그대로예요)</summary>
        public int LastAttempt { get { return _attempts.Last; } }

        /// <summary>연결 시도가 아직 끝나지 않았는지</summary>
        public bool IsConnecting { get { return _attempts.IsRunning(DateTime.Now); } }

        /// <summary>
        /// 存储检测到的特征
        /// </summary>
        public List<GattCharacteristic> CharacteristicList { get; private set; }

        /// <summary>
        /// 特性通知类型通知启用
        /// </summary>
        private const GattClientCharacteristicConfigurationDescriptorValue CHARACTERISTIC_NOTIFICATION_TYPE = GattClientCharacteristicConfigurationDescriptorValue.Notify;


        /// <summary>
        /// 获取服务及特征完成事件
        /// </summary>
        public event CharacteristicFinishEvent CharacteristicFinish;
        public delegate void CharacteristicFinishEvent(int size);

        /// <summary>
        /// 发现特征事件
        /// </summary>
        public event CharacteristicAddedEvent CharacteristicAdded;
        public delegate void CharacteristicAddedEvent(GattCharacteristic gattCharacteristic);

        /// <summary>
        /// 发现设备事件
        /// </summary>
        public event DeviceAddedEvent DeviceAdded;
        public delegate void DeviceAddedEvent(DeviceInformation deviceInformation);

        /// <summary>
        /// 设备连接成功事件 (FromIdAsync 返回设备, 还没有检查 GATT)
        /// </summary>
        public event ConnectDeviceSuccessEvent ConnectDeviceSuccess;
        public delegate void ConnectDeviceSuccessEvent(BluetoothLEDevice bluetoothLEDevice);

        /// <summary>
        /// 向特征写事件成功事件
        /// </summary>
        public event WriteDataSuccessEvent WriteDataSuccess;
        public delegate void WriteDataSuccessEvent(GattCharacteristic sendrt, byte[] data);

        /// <summary>
        /// 向特征读取事件成功事件
        /// </summary>
        public event ReadDataSuccessEvent ReadDataSuccess;
        public delegate void ReadDataSuccessEvent(GattCharacteristic sendrt, byte[] data);


        /// <summary>
        /// 收到特征发送的通知事件
        /// </summary>
        public event ReceiveNotifyDataEvent ReceiveNotifyData;
        public delegate void ReceiveNotifyDataEvent(GattCharacteristic sender, byte[] data);

        /// <summary>
        /// 设备断开连接事件
        /// </summary>
        public event Action<BluetoothLEDevice> DeviceDisconnected;

        /// <summary>
        /// 연결 시도가 끝났을 때 (시도 번호, 필요한 특성을 모두 찾았는지, 설명).
        /// WinRT 스레드에서 올 수 있어서 화면은 BeginInvoke로 바꿔야 해요.
        /// </summary>
        public event Action<int, bool, string> ConnectionAttemptFinished;

        /// <summary>
        /// 연결 진단 기록 (수준, 내용). 받는 쪽이 있으면 그쪽이 파일과 창에 남기고,
        /// 없으면 파일에만 남겨요. WinRT 스레드에서 올 수 있어요.
        /// </summary>
        public event Action<string, string> Diagnostic;

        /// <summary>
        /// 当前连接的蓝牙Mac
        /// </summary>
        private string CurrentDeviceMAC { get; set; }

        /// <summary>
        /// 最近一次连接时间 (诊断用)
        /// </summary>
        private DateTime? _lastConnectTime;

        /// <summary>
        /// GATT 会话 (仅用于记录诊断日志, 不改变连接行为)
        /// </summary>
        private GattSession _gattSession;
        private readonly object _sessionLock = new object();


        public BleCore()
        {
            CharacteristicList = new List<GattCharacteristic>();
        }

        private void Diag(string level, string message)
        {
            var sink = Diagnostic;
            if (sink == null)
            {
                DriverLog.Write(level, message);
                return;
            }
            try
            {
                sink(level, message);
            }
            catch (Exception ex)
            {
                DriverLog.Write(level, message);
                DriverLog.LogWarn("[연결] 진단 기록을 창에 보내지 못했어요: " + ex.Message);
            }
        }

        private static string Tag(int attempt)
        {
            return attempt > 0 ? "[연결 #" + attempt + "] " : "[연결] ";
        }

        private bool IsLive(int attempt)
        {
            return attempt != 0 && Volatile.Read(ref _liveAttempt) == attempt;
        }

        private static ushort ShortId(Guid uuid)
        {
            return Utilities.ConvertUuidToShortId(uuid);
        }

        private static string FormatProtocolError(object protocolError)
        {
            if (protocolError == null) return "없음";
            try { return "0x" + Convert.ToByte(protocolError).ToString("X2"); }
            catch { return protocolError.ToString(); }
        }

        private static string ErrorDetail(Func<Exception> read)
        {
            try
            {
                Exception error = read();
                if (error == null) return "";
                return " 오류=0x" + error.HResult.ToString("X8") + " " + error.Message;
            }
            catch { return ""; }
        }

        private static string YesNo(bool value)
        {
            return value ? "있음" : "없음";
        }

        /// <summary>
        /// 蓝牙地址 → "AA:BB:CC:DD:EE:FF"
        /// </summary>
        public static string FormatMac(ulong address)
        {
            byte[] bytes = BitConverter.GetBytes(address);
            Array.Reverse(bytes);
            return BitConverter.ToString(bytes, 2, 6).Replace('-', ':');
        }

        /// <summary>
        /// 从DeviceInformation中提取蓝牙MAC地址
        /// </summary>
        public static string GetMacFromDeviceInfo(DeviceInformation devInfo)
        {
            try
            {
                if (devInfo.Properties.ContainsKey("System.Devices.Aep.DeviceAddress"))
                {
                    var value = devInfo.Properties["System.Devices.Aep.DeviceAddress"];
                    if (value != null)
                    {
                        string addr = value.ToString().ToUpper().Replace("-", "");
                        // 无冒号的12位hex → 插入冒号
                        if (addr.Length == 12 && !addr.Contains(":"))
                            addr = string.Join(":", Enumerable.Range(0, 6).Select(i => addr.Substring(i * 2, 2)));
                        return addr;
                    }
                }
            }
            catch { }
            return "";
        }

        private static bool IsSameDevice(BluetoothLEDevice device, DeviceInformation info)
        {
            try
            {
                if (string.Equals(device.DeviceId, info.Id, StringComparison.OrdinalIgnoreCase)) return true;
                string mac = GetMacFromDeviceInfo(info);
                return mac.Length > 0
                    && string.Equals(mac, FormatMac(device.BluetoothAddress), StringComparison.OrdinalIgnoreCase);
            }
            catch { return false; }
        }

        /// <summary>
        /// 获取发现的蓝牙设备
        /// </summary>
        /// <param name="sender"></param>
        /// <param name="args"></param>
        private void DeviceWatcher_Added(DeviceWatcher sender, DeviceInformation args)
        {
            Console.WriteLine("기기 발견: " + args.Id + " 이름: " + args.Name);
            _deviceList.Add(args);
            DeviceAdded?.Invoke(args);
        }

        /// <summary>
        /// 키보드에 연결해요. 한 번에 한 시도만 하고, 시작하기 전에 이전 연결의 기기와
        /// GATT 서비스를 모두 닫아요. 시작했으면 true, 건너뛰었으면 false예요.
        /// </summary>
        /// <param name="args">연결할 기기</param>
        /// <param name="origin">누가 연결을 요청했는지 (기록용)</param>
        public bool ConnectDeviceByInfo(DeviceInformation args, string origin)
        {
            if (args == null) return false;

            BluetoothLEDevice current = CurrentDevice;
            if (current != null && !IsConnecting && HasCompleteTargetCharacteristics && IsSameDevice(current, args))
            {
                bool connected = false;
                try { connected = current.ConnectionStatus == BluetoothConnectionStatus.Connected; } catch { }
                if (connected)
                {
                    Diag(DriverLog.Info, Tag(Volatile.Read(ref _liveAttempt)) + "이미 [" + args.Name + "]에 연결돼 있어서 "
                        + origin + " 요청은 건너뛰어요");
                    return false;
                }
            }

            ConnectionAttempts.Result begin = _attempts.TryBegin(origin, DateTime.Now);
            if (begin.Decision == ConnectionAttempts.Decision.Busy)
            {
                Diag(DriverLog.Info, Tag(begin.Attempt) + "아직 연결하는 중이라 " + origin + " 요청은 건너뛰어요 (이 시도는 "
                    + begin.PreviousOrigin + " 요청, " + begin.PreviousElapsedMs + "ms 지남)");
                return false;
            }
            int attempt = begin.Attempt;
            if (begin.Decision == ConnectionAttempts.Decision.RestartAfterTimeout)
            {
                Diag(DriverLog.Warn, Tag(begin.Previous) + (long)ConnectionAttempts.Timeout.TotalSeconds
                    + "초 안에 끝나지 않아 이 시도를 버리고 새로 연결해요 (" + begin.PreviousElapsedMs + "ms 지남)");
            }

            ReleaseConnection("연결 #" + attempt + " 시작 전");
            lock (_discoverySync) Volatile.Write(ref _liveAttempt, attempt);
            Diag(DriverLog.Info, Tag(attempt) + "시작: 요청=" + origin + " 이름=" + args.Name + " Id=" + args.Id);

            try
            {
                BluetoothLEDevice.FromIdAsync(args.Id).Completed = (asyncInfo, asyncStatus) =>
                {
                    BluetoothLEDevice device = null;
                    string failure = null;
                    try
                    {
                        if (asyncStatus == AsyncStatus.Completed)
                        {
                            device = asyncInfo.GetResults();
                            if (device == null) failure = "BluetoothLEDevice.FromIdAsync 결과가 없어요";
                        }
                        else
                        {
                            failure = "BluetoothLEDevice.FromIdAsync AsyncStatus=" + asyncStatus
                                + ErrorDetail(() => asyncInfo.ErrorCode);
                        }
                    }
                    catch (Exception ex)
                    {
                        failure = "BluetoothLEDevice.FromIdAsync 결과를 읽지 못했어요: " + ex.GetType().Name + ": " + ex.Message;
                    }

                    if (!IsLive(attempt))
                    {
                        if (device != null) { try { device.Dispose(); } catch { } }
                        Diag(DriverLog.Debug, Tag(attempt) + "이미 정리한 시도라 FromIdAsync 결과를 버려요");
                        return;
                    }
                    if (failure != null)
                    {
                        FinishAttempt(attempt, false, failure);
                        return;
                    }
                    ConnectDevice(device, attempt);
                };
            }
            catch (Exception ex)
            {
                FinishAttempt(attempt, false, "BluetoothLEDevice.FromIdAsync를 시작하지 못했어요: "
                    + ex.GetType().Name + ": " + ex.Message);
            }
            return true;
        }

        private void ConnectDevice(BluetoothLEDevice device, int attempt)
        {
            lock (_discoverySync)
            {
                if (!IsLive(attempt))
                {
                    try { device.Dispose(); } catch { }
                    return;
                }
                CurrentDevice = device;
            }
            device.ConnectionStatusChanged += CurrentDevice_ConnectionStatusChanged;
            _lastConnectTime = DateTime.Now;
            LogDeviceDetails(device, attempt);
            OpenGattSession(device);
            ConnectDeviceSuccess?.Invoke(device);
            FindService(device, attempt);
        }

        /// <summary>
        /// 연결 시도를 끝내고 알려요. 이미 끝났거나 버린 시도면 아무것도 하지 않아요.
        /// </summary>
        private void FinishAttempt(int attempt, bool complete, string detail)
        {
            long elapsedMs;
            if (!_attempts.Finish(attempt, DateTime.Now, out elapsedMs))
            {
                Diag(DriverLog.Debug, Tag(attempt) + "이미 끝난 시도라 결과를 버려요: " + detail);
                return;
            }
            Diag(complete ? DriverLog.Info : DriverLog.Warn,
                Tag(attempt) + (complete ? "연결 완료" : "연결 실패") + " (" + elapsedMs + "ms): " + detail);
            ConnectionAttemptFinished?.Invoke(attempt, complete, detail);
        }

        /// <summary>
        /// 지금 연결의 기기, GATT 서비스, 알림 구독, 세션을 모두 닫아요.
        /// 끝나지 않은 콜백은 이 뒤로 아무것도 바꾸지 못해요.
        /// </summary>
        private void ReleaseConnection(string reason)
        {
            BluetoothLEDevice device;
            List<GattDeviceService> services;
            GattCharacteristic notify;
            int attempt;
            lock (_discoverySync)
            {
                attempt = _liveAttempt;
                Volatile.Write(ref _liveAttempt, 0);
                device = CurrentDevice;
                CurrentDevice = null;
                services = new List<GattDeviceService>(_services);
                _services.Clear();
                notify = _subscribedNotifyCharacteristic;
                _subscribedNotifyCharacteristic = null;
                CurrentService = null;
                CurrentWriteCharacteristic = null;
                CurrentDataCharacteristic = null;
                CurrentNotifyCharacteristic = null;
                CharacteristicList.Clear();
                _pendingServiceCount = 0;
                _discoveryFinalized = true;
            }

            if (notify != null)
            {
                try { notify.ValueChanged -= Characteristic_ValueChanged; } catch { }
            }
            if (device != null)
            {
                try { device.ConnectionStatusChanged -= CurrentDevice_ConnectionStatusChanged; } catch { }
            }
            CloseGattSession();
            foreach (GattDeviceService service in services)
            {
                try { service.Dispose(); } catch { }
            }
            if (device != null)
            {
                try { device.Dispose(); } catch { }
            }
            if (device != null || services.Count > 0)
            {
                Diag(DriverLog.Info, Tag(attempt) + "연결을 정리했어요 (" + reason + "): 기기 "
                    + (device != null ? "닫음" : "없음") + ", GATT 서비스 " + services.Count + "개 닫음");
            }
        }

        /// <summary>
        /// 搜索蓝牙设备
        /// </summary>
        public void StartBleDeviceWatcher()
        {
            _deviceList = new List<DeviceInformation>();
            // Start endless BLE device watcher
            watcher = DeviceInformation.CreateWatcher(_aqsAllBLEDevices, _requestedBLEProperties, DeviceInformationKind.AssociationEndpoint);
            watcher.Added += (DeviceWatcher sender, DeviceInformation devInfo) =>
            {
                if (_deviceList.FirstOrDefault(d => d.Id.Equals(devInfo.Id) || d.Name.Equals(devInfo.Name)) == null) _deviceList.Add(devInfo);
            };
            watcher.Updated += (_, __) => { }; // We need handler for this event, even an empty!
            //Watch for a device being removed by the watcher
            //watcher.Removed += (DeviceWatcher sender, DeviceInformationUpdate devInfo) =>
            //{
            //    _deviceList.Remove(FindKnownDevice(devInfo.Id));
            //};
            watcher.EnumerationCompleted += (DeviceWatcher sender, object arg) => { sender.Stop(); };
            //watcher.Stopped += (DeviceWatcher sender, object arg) => { _deviceList.Clear(); sender.Start(); };
            watcher.Stopped += (DeviceWatcher sender, object arg) => { };
            watcher.Added += DeviceWatcher_Added;
            watcher.Start();
            Console.WriteLine("기기를 찾는 중...");
        }

        /// <summary>
        /// 停止搜索蓝牙
        /// </summary>
        public void StopBleDeviceWatcher()
        {
            watcher?.Stop();
        }

        /// <summary>
        /// 主动断开连接
        /// </summary>
        /// <returns></returns>
        public void Dispose()
        {
            CurrentDeviceMAC = null;
            _attempts.Cancel();
            ReleaseConnection("직접 끊기");
            Console.WriteLine("키보드 연결을 직접 끊었어요");
        }

        /// <summary>
        /// 匹配
        /// </summary>
        /// <param name="Device"></param>
        public void StartMatching(BluetoothLEDevice Device)
        {
            this.CurrentDevice = Device;
        }

        /// <summary>
        /// 发送数据接口
        /// </summary>
        /// <returns></returns>
        public void Write(byte[] data)
        {
            if (CurrentWriteCharacteristic != null)
            {
                CurrentWriteCharacteristic.WriteValueAsync(CryptographicBuffer.CreateFromByteArray(data), GattWriteOption.WriteWithResponse).Completed = (asyncInfo, asyncStatus) =>
                {
                    if (asyncStatus == AsyncStatus.Completed)
                    {
                        GattCommunicationStatus a = asyncInfo.GetResults();
                        Console.WriteLine("데이터 보냄: " + BitConverter.ToString(data) + " 결과: " + a);
                        WriteDataSuccess?.Invoke(CurrentWriteCharacteristic, data);
                    }
                    else
                    {
                        Console.WriteLine("데이터를 보내지 못했어요 (" + asyncStatus + ")");
                    }
                };
            }
            else
            {
                Console.WriteLine("쓰기 특성이 없어요");
            }

        }
        /// <summary>
        /// 发送数据接口
        /// </summary>
        /// <returns></returns>
        public void WriteDataToCharacterstuc(GattCharacteristic c, byte[] data)
        {
            if (c != null)
            {
                c.WriteValueAsync(CryptographicBuffer.CreateFromByteArray(data), GattWriteOption.WriteWithResponse).Completed = (asyncInfo, asyncStatus) =>
                {
                    if (asyncStatus == AsyncStatus.Completed)
                    {
                        GattCommunicationStatus a = asyncInfo.GetResults();
                        Console.WriteLine("데이터 보냄: " + BitConverter.ToString(data) + " 결과: " + a);
                        WriteDataSuccess?.Invoke(c, data);
                    }
                    else
                    {
                        Console.WriteLine("데이터를 보내지 못했어요 (" + asyncStatus + ")");
                    }
                };
            }
            else
            {
                Console.WriteLine("쓰기 특성이 없어요");
            }

        }
        public void ReadDataFromCharacterstuc(GattCharacteristic c)
        {
            if (c != null)
            {
                c.ReadValueAsync(BluetoothCacheMode.Uncached).Completed = (asyncInfo, asyncStatus) =>
                {
                    if (asyncStatus == AsyncStatus.Completed)
                    {
                        //var a = asyncInfo.GetResults();
                        var test = asyncInfo.GetResults().Value;
                        byte[] data;
                        CryptographicBuffer.CopyToByteArray(test, out data);
                        Console.WriteLine("데이터 읽음: " + BitConverter.ToString(data) + " 결과: " + asyncInfo.GetResults().Status);
                        ReadDataSuccess?.Invoke(c, data);
                    }
                };
            }
            else
            {
                Console.WriteLine("쓰기 특성이 없어요");
            }

        }
        /// <summary>
        /// 获取蓝牙服务. 이 시도(attempt)의 결과만 받고, 늦게 온 이전 시도의 결과는 버려요.
        /// </summary>
        private void FindService(BluetoothLEDevice dev, int attempt)
        {
            lock (_discoverySync)
            {
                if (!IsLive(attempt)) return;
                _pendingServiceCount = 0;
                _discoveryFinalized = false;
                CharacteristicList.Clear();
                CurrentService = null;
                CurrentWriteCharacteristic = null;
                CurrentDataCharacteristic = null;
                CurrentNotifyCharacteristic = null;
            }

            try
            {
                dev.GetGattServicesAsync(BluetoothCacheMode.Uncached).Completed = (asyncInfo, asyncStatus) =>
                {
                    if (!IsLive(attempt))
                    {
                        DisposeServices(asyncInfo, asyncStatus);
                        Diag(DriverLog.Debug, Tag(attempt) + "이미 정리한 시도라 GATT 서비스 검색 결과를 버려요");
                        return;
                    }
                    if (asyncStatus != AsyncStatus.Completed)
                    {
                        FailDiscovery(attempt, "GATT 서비스 검색 AsyncStatus=" + asyncStatus
                            + ErrorDetail(() => asyncInfo.ErrorCode));
                        return;
                    }

                    GattDeviceServicesResult result;
                    try
                    {
                        result = asyncInfo.GetResults();
                    }
                    catch (Exception ex)
                    {
                        FailDiscovery(attempt, "GATT 서비스 검색 결과를 읽지 못했어요: " + ex.GetType().Name + ": " + ex.Message);
                        return;
                    }

                    var services = result.Services;
                    int count = services == null ? 0 : services.Count;
                    bool live;
                    lock (_discoverySync)
                    {
                        live = IsLive(attempt);
                        if (live && services != null) _services.AddRange(services);
                    }
                    if (!live)
                    {
                        if (services != null)
                            foreach (GattDeviceService service in services) { try { service.Dispose(); } catch { } }
                        return;
                    }

                    bool targetService = false;
                    if (services != null)
                        foreach (GattDeviceService service in services)
                            targetService |= ShortId(service.Uuid) == 0x7340;
                    Diag(result.Status == GattCommunicationStatus.Success ? DriverLog.Info : DriverLog.Warn,
                        Tag(attempt) + "GATT 서비스 검색: Status=" + result.Status
                        + " ProtocolError=" + FormatProtocolError(result.ProtocolError)
                        + " 개수=" + count + " 서비스0x7340=" + YesNo(targetService));
                    for (int i = 0; i < count; i++)
                    {
                        Diag(DriverLog.Debug, Tag(attempt) + "서비스 #" + i.ToString("00") + ": " + services[i].Uuid
                            + " (0x" + ShortId(services[i].Uuid).ToString("X4") + ")");
                    }

                    if (result.Status != GattCommunicationStatus.Success)
                    {
                        FailDiscovery(attempt, "GATT 서비스 검색 Status=" + result.Status
                            + " ProtocolError=" + FormatProtocolError(result.ProtocolError));
                        return;
                    }
                    if (count == 0)
                    {
                        FinishDiscoveryIfReady(attempt);
                        return;
                    }
                    lock (_discoverySync)
                    {
                        if (!IsLive(attempt)) return;
                        _pendingServiceCount = count;
                    }
                    foreach (GattDeviceService service in services)
                    {
                        FindCharacteristic(service, attempt);
                    }
                    CharacteristicFinish?.Invoke(count);
                };
            }
            catch (Exception ex)
            {
                FailDiscovery(attempt, "GATT 서비스 검색을 시작하지 못했어요: " + ex.GetType().Name + ": " + ex.Message);
            }
        }

        private static void DisposeServices(IAsyncOperation<GattDeviceServicesResult> asyncInfo, AsyncStatus asyncStatus)
        {
            if (asyncStatus != AsyncStatus.Completed) return;
            try
            {
                var services = asyncInfo.GetResults().Services;
                if (services == null) return;
                foreach (GattDeviceService service in services) { try { service.Dispose(); } catch { } }
            }
            catch { }
        }

        /// <summary>
        /// 특성 검색 하나가 끝났어요. 마지막이면 결과를 정리해요.
        /// </summary>
        private void ServiceDone(int attempt)
        {
            bool last;
            lock (_discoverySync)
            {
                if (!IsLive(attempt) || _discoveryFinalized) return;
                _pendingServiceCount--;
                last = _pendingServiceCount <= 0;
            }
            if (last) FinishDiscoveryIfReady(attempt);
        }

        private void FailDiscovery(int attempt, string detail)
        {
            lock (_discoverySync)
            {
                if (!IsLive(attempt) || _discoveryFinalized) return;
                _discoveryFinalized = true;
                _pendingServiceCount = 0;
            }
            FinishAttempt(attempt, false, detail);
        }

        /// <summary>
        /// 모든 서비스의 특성 검색이 끝났을 때 한 번만 결과를 정해요.
        /// </summary>
        private void FinishDiscoveryIfReady(int attempt)
        {
            bool dataFound;
            bool writeFound;
            bool notifyFound;
            GattCharacteristic writeCharacteristic;
            lock (_discoverySync)
            {
                if (!IsLive(attempt) || _discoveryFinalized || _pendingServiceCount > 0) return;
                _discoveryFinalized = true;
                dataFound = CurrentDataCharacteristic != null;
                writeFound = CurrentWriteCharacteristic != null;
                notifyFound = CurrentNotifyCharacteristic != null;
                writeCharacteristic = CurrentWriteCharacteristic;
            }

            string summary = "0x7341=" + YesNo(dataFound) + " 0x7343=" + YesNo(writeFound) + " 0x7344=" + YesNo(notifyFound);
            if (!(dataFound && writeFound && notifyFound))
            {
                FinishAttempt(attempt, false, "필요한 UUID를 모두 찾지 못했어요 (" + summary + ")");
                return;
            }

            WriteDataToCharacterstuc(writeCharacteristic, ProtocolHelper.DeviceStatusQueryCommand);
            Diag(DriverLog.Info, Tag(attempt) + "키보드 상태 조회 명령을 보냈어요");
            if (ProtocolHelper.LastClaudeState != null)
            {
                WriteDataToCharacterstuc(writeCharacteristic, ProtocolHelper.LastClaudeState);
                Diag(DriverLog.Info, Tag(attempt) + "Claude 상태 설정 명령을 보냈어요");
            }
            FinishAttempt(attempt, true, "모든 특성이 준비됐어요 (" + summary + ")");
        }

        /// <summary>
        /// 按MAC地址直接组装设备ID查找设备
        /// </summary>
        public void SelectDeviceFromIdAsync(string MAC)
        {
            CurrentDeviceMAC = MAC;
            CurrentDevice = null;
            BluetoothAdapter.GetDefaultAsync().Completed = (asyncInfo, asyncStatus) =>
            {
                if (asyncStatus == AsyncStatus.Completed)
                {
                    BluetoothAdapter mBluetoothAdapter = asyncInfo.GetResults();
                    byte[] _Bytes1 = BitConverter.GetBytes(mBluetoothAdapter.BluetoothAddress);//ulong转换为byte数组
                    Array.Reverse(_Bytes1);
                    string macAddress = BitConverter.ToString(_Bytes1, 2, 6).Replace('-', ':').ToLower();
                    string Id = "BluetoothLE#BluetoothLE" + macAddress + "-" + MAC;
                    Matching(Id);
                }
            };
        }

        /// <summary>
        /// 获取操作
        /// </summary>
        /// <returns></returns>
        public void SetOpteron(GattCharacteristic gattCharacteristic)
        {
            byte[] _Bytes1 = BitConverter.GetBytes(this.CurrentDevice.BluetoothAddress);
            Array.Reverse(_Bytes1);
            this.CurrentDeviceMAC = BitConverter.ToString(_Bytes1, 2, 6).Replace('-', ':').ToLower();

            string msg = "키보드에 연결하는 중 <" + this.CurrentDeviceMAC + ">...";
            Console.WriteLine(msg);

            if (gattCharacteristic.CharacteristicProperties == GattCharacteristicProperties.Write)
            {
                this.CurrentWriteCharacteristic = gattCharacteristic;
            }
            if (gattCharacteristic.CharacteristicProperties == GattCharacteristicProperties.Notify)
            {
                this.CurrentNotifyCharacteristic = gattCharacteristic;
            }
            if ((uint)gattCharacteristic.CharacteristicProperties == 26)
            {

            }

            if (gattCharacteristic.CharacteristicProperties == (GattCharacteristicProperties.Write | GattCharacteristicProperties.Notify))
            {
                this.CurrentWriteCharacteristic = gattCharacteristic;
                this.CurrentNotifyCharacteristic = gattCharacteristic;
                this.CurrentNotifyCharacteristic.ProtectionLevel = GattProtectionLevel.Plain;
                this.CurrentNotifyCharacteristic.ValueChanged += Characteristic_ValueChanged;
                this.CurrentDevice.ConnectionStatusChanged += this.CurrentDevice_ConnectionStatusChanged;
                this.EnableNotifications(CurrentNotifyCharacteristic);
            }

        }

        //private void OnAdvertisementReceived(BluetoothLEAdvertisementWatcher watcher, BluetoothLEAdvertisementReceivedEventArgs eventArgs)
        //{
        //    BluetoothLEDevice.FromBluetoothAddressAsync(eventArgs.BluetoothAddress).Completed = (asyncInfo, asyncStatus) =>
        //    {
        //        if (asyncStatus == AsyncStatus.Completed)
        //        {
        //            if (asyncInfo.GetResults() == null)
        //            {
        //                //Console.WriteLine("没有得到结果集");
        //            }
        //            else
        //            {
        //                BluetoothLEDevice currentDevice = asyncInfo.GetResults();

        //                if (DeviceList.FindIndex((x) => { return x.Name.Equals(currentDevice.Name); }) < 0)
        //                {
        //                    this.DeviceList.Add(currentDevice);
        //                    DeviceWatcherChanged?.Invoke(currentDevice);
        //                }

        //            }

        //        }
        //    };
        //}

        /// <summary>
        /// 获取特性
        /// </summary>
        private void FindCharacteristic(GattDeviceService gattDeviceService, int attempt)
        {
            string serviceText = "서비스 0x" + ShortId(gattDeviceService.Uuid).ToString("X4");
            try
            {
                // 각 콜백은 자기 서비스만 써요. 예전처럼 공용 CurrentService를 차례로 덮어쓰지 않아요.
                gattDeviceService.GetCharacteristicsAsync(BluetoothCacheMode.Uncached).Completed = (asyncInfo, asyncStatus) =>
                {
                    try
                    {
                        if (!IsLive(attempt)) return;
                        if (asyncStatus != AsyncStatus.Completed)
                        {
                            Diag(DriverLog.Warn, Tag(attempt) + "특성 검색: " + serviceText + " AsyncStatus=" + asyncStatus
                                + ErrorDetail(() => asyncInfo.ErrorCode));
                            return;
                        }
                        var result = asyncInfo.GetResults();
                        var characteristics = result.Characteristics;
                        int count = characteristics == null ? 0 : characteristics.Count;
                        // Unreachable·AccessDenied·ProtocolError를 빈 결과로 넘기지 않고 그대로 남겨요.
                        Diag(result.Status == GattCommunicationStatus.Success ? DriverLog.Info : DriverLog.Warn,
                            Tag(attempt) + "특성 검색: " + serviceText + " Status=" + result.Status
                            + " ProtocolError=" + FormatProtocolError(result.ProtocolError) + " 개수=" + count);
                        if (characteristics != null)
                        {
                            foreach (GattCharacteristic characteristic in characteristics)
                            {
                                RecordCharacteristic(gattDeviceService, characteristic, attempt);
                            }
                        }
                    }
                    catch (Exception ex)
                    {
                        Diag(DriverLog.Warn, Tag(attempt) + "특성 검색 결과를 읽지 못했어요: " + serviceText + " "
                            + ex.GetType().Name + ": " + ex.Message);
                    }
                    finally
                    {
                        ServiceDone(attempt);
                    }
                };
            }
            catch (Exception ex)
            {
                Diag(DriverLog.Warn, Tag(attempt) + "특성 검색을 시작하지 못했어요: " + serviceText + " "
                    + ex.GetType().Name + ": " + ex.Message);
                ServiceDone(attempt);
            }
        }

        /// <summary>
        /// 찾은 특성을 이 시도의 결과에 바로 넣어요. 예전에는 창(UI 스레드)이 분류해서,
        /// 분류가 끝나기 전에 "모두 찾았나" 검사가 먼저 돌 수 있었어요.
        /// </summary>
        private void RecordCharacteristic(GattDeviceService service, GattCharacteristic characteristic, int attempt)
        {
            ushort serviceId = ShortId(service.Uuid);
            ushort shortId = ShortId(characteristic.Uuid);
            string role = null;
            bool enableNotifications = false;
            lock (_discoverySync)
            {
                if (!IsLive(attempt) || _discoveryFinalized) return;
                CharacteristicList.Add(characteristic);
                switch (shortId)
                {
                    case 0x7341:
                        if (CurrentDataCharacteristic == null) { CurrentDataCharacteristic = characteristic; role = "데이터"; }
                        break;
                    case 0x7343:
                        if (CurrentWriteCharacteristic == null) { CurrentWriteCharacteristic = characteristic; role = "명령"; }
                        break;
                    case 0x7344:
                        if (CurrentNotifyCharacteristic == null)
                        {
                            CurrentNotifyCharacteristic = characteristic;
                            role = "알림";
                            enableNotifications = true;
                        }
                        break;
                }
                if (role != null) CurrentService = service;
            }

            Diag(DriverLog.Debug, Tag(attempt) + "특성: 0x" + shortId.ToString("X4") + " (서비스 0x" + serviceId.ToString("X4")
                + ") 속성=" + characteristic.CharacteristicProperties);
            if (role != null)
            {
                Diag(DriverLog.Info, Tag(attempt) + "  → " + role + " 특성(0x" + shortId.ToString("X4") + ") 준비됨");
            }
            if (enableNotifications)
            {
                EnableNotifications(characteristic, attempt, 1);
            }
            CharacteristicAdded?.Invoke(characteristic);
        }

        /// <summary>
        /// 搜索到的蓝牙设备
        /// </summary>
        /// <returns></returns>
        private void Matching(string Id)
        {
            try
            {
                BluetoothLEDevice.FromIdAsync(Id).Completed = (asyncInfo, asyncStatus) =>
                {
                    if (asyncStatus == AsyncStatus.Completed)
                    {
                        BluetoothLEDevice bleDevice = asyncInfo.GetResults();
                        //this.DeviceList.Add(bleDevice);
                        Console.WriteLine(bleDevice);
                    }

                    if (asyncStatus == AsyncStatus.Started)
                    {
                        Console.WriteLine(asyncStatus.ToString());
                    }
                    if (asyncStatus == AsyncStatus.Canceled)
                    {
                        Console.WriteLine(asyncStatus.ToString());
                    }
                    if (asyncStatus == AsyncStatus.Error)
                    {
                        Console.WriteLine(asyncStatus.ToString());
                    }
                };
            }
            catch (Exception e)
            {
                string msg = "키보드를 찾지 못했어요: " + e.ToString();
                Console.WriteLine(msg);
                this.StartBleDeviceWatcher();
            }
        }


        private static string FormatAddress(BluetoothLEDevice device)
        {
            try
            {
                if (device == null) return "";
                return "0x" + device.BluetoothAddress.ToString("X12");
            }
            catch { return ""; }
        }

        /// <summary>
        /// 记录连接设备的底层信息 (诊断用)
        /// </summary>
        private void LogDeviceDetails(BluetoothLEDevice device, int attempt)
        {
            try
            {
                if (device == null) return;
                DriverLog.LogInfo(Tag(attempt) + "기기를 열었어요: 이름: " + device.Name
                    + " 주소: " + FormatAddress(device)
                    + " DeviceId: " + device.DeviceId
                    + " ConnectionStatus: " + device.ConnectionStatus);
            }
            catch (Exception ex)
            {
                DriverLog.LogWarn("[BLE] 기기 정보를 읽지 못했어요: " + ex.Message);
            }
        }

        /// <summary>
        /// 获取 GattSession 并订阅事件, 只记录日志, 不设置 MaintainConnection
        /// </summary>
        private void OpenGattSession(BluetoothLEDevice device)
        {
            CloseGattSession();
            try
            {
                if (device == null) return;
                GattSession.FromDeviceIdAsync(device.BluetoothDeviceId).Completed = (asyncInfo, asyncStatus) =>
                {
                    try
                    {
                        if (asyncStatus != AsyncStatus.Completed)
                        {
                            DriverLog.LogWarn("[BLE] GattSession을 열지 못했어요 (" + asyncStatus + ")");
                            return;
                        }
                        GattSession session = asyncInfo.GetResults();
                        if (session == null)
                        {
                            DriverLog.LogWarn("[BLE] GattSession 결과가 없어요");
                            return;
                        }
                        if (!object.ReferenceEquals(CurrentDevice, device))
                        {
                            // 设备已切换, 丢弃旧会话
                            try { session.Dispose(); } catch { }
                            return;
                        }
                        session.SessionStatusChanged += GattSession_SessionStatusChanged;
                        session.MaxPduSizeChanged += GattSession_MaxPduSizeChanged;
                        lock (_sessionLock)
                        {
                            _gattSession = session;
                        }
                        DriverLog.LogInfo("[BLE] GattSession: SessionStatus: " + session.SessionStatus
                            + " MaxPduSize: " + session.MaxPduSize
                            + " MaintainConnection: " + session.MaintainConnection
                            + " CanMaintainConnection: " + session.CanMaintainConnection);
                    }
                    catch (Exception ex)
                    {
                        DriverLog.LogWarn("[BLE] GattSession 처리 중 오류: " + ex.Message);
                    }
                };
            }
            catch (Exception ex)
            {
                DriverLog.LogWarn("[BLE] GattSession을 열지 못했어요: " + ex.Message);
            }
        }

        private void CloseGattSession()
        {
            try
            {
                GattSession old;
                lock (_sessionLock)
                {
                    old = _gattSession;
                    _gattSession = null;
                }
                if (old != null)
                {
                    old.SessionStatusChanged -= GattSession_SessionStatusChanged;
                    old.MaxPduSizeChanged -= GattSession_MaxPduSizeChanged;
                    old.Dispose();
                }
            }
            catch (Exception ex)
            {
                DriverLog.LogWarn("[BLE] GattSession을 닫지 못했어요: " + ex.Message);
            }
        }

        private void GattSession_SessionStatusChanged(GattSession sender, GattSessionStatusChangedEventArgs args)
        {
            try
            {
                string elapsed = "알 수 없음";
                if (_lastConnectTime.HasValue)
                    elapsed = ((long)(DateTime.Now - _lastConnectTime.Value).TotalMilliseconds) + "ms";
                DriverLog.Write(args.Status == GattSessionStatus.Closed ? DriverLog.Warn : DriverLog.Info,
                    Tag(Volatile.Read(ref _liveAttempt)) + "SessionStatus 변경: " + args.Status + " Error: " + args.Error
                    + " (연결 후 " + elapsed + ")");
            }
            catch { }
        }

        private void GattSession_MaxPduSizeChanged(GattSession sender, object args)
        {
            try
            {
                DriverLog.LogInfo("[BLE] MaxPduSize 변경: " + sender.MaxPduSize);
            }
            catch { }
        }

        private void CurrentDevice_ConnectionStatusChanged(BluetoothLEDevice sender, object args)
        {
            BluetoothConnectionStatus status;
            try
            {
                status = sender.ConnectionStatus;
            }
            catch (Exception ex)
            {
                DriverLog.LogDebug("[연결] 닫은 기기의 ConnectionStatus 변경이라 무시해요: " + ex.GetType().Name);
                return;
            }
            bool current = ReferenceEquals(sender, CurrentDevice);
            string elapsed = "알 수 없음";
            try
            {
                if (_lastConnectTime.HasValue)
                    elapsed = ((long)(DateTime.Now - _lastConnectTime.Value).TotalMilliseconds) + "ms";
            }
            catch { }
            DriverLog.Write(status == BluetoothConnectionStatus.Disconnected && current ? DriverLog.Warn : DriverLog.Info,
                Tag(Volatile.Read(ref _liveAttempt)) + "ConnectionStatus 변경: " + status + " (연결 후 " + elapsed + ") 주소: "
                + FormatAddress(sender) + (current ? "" : " (이전 기기라 무시해요)"));
            if (!current) return;

            if (status == BluetoothConnectionStatus.Disconnected)
            {
                Console.WriteLine("키보드 연결이 끊겼어요");
                DeviceDisconnected?.Invoke(sender);
            }
            else
            {
                Console.WriteLine("키보드에 연결했어요");
            }
        }

        /// <summary>
        /// 设置特征对象为接收通知对象
        /// </summary>
        /// <param name="characteristic"></param>
        /// <returns></returns>
        public void EnableNotifications(GattCharacteristic characteristic)
        {
            EnableNotifications(characteristic, Volatile.Read(ref _liveAttempt), 1);
        }

        /// <summary>
        /// 알림을 켜요. 받는 함수는 한 특성에 한 번만 걸고, 첫 알림을 놓치지 않게 CCCD를 쓰기 전에 걸어요.
        /// Unreachable이면 0.5초 뒤 다시 해 보고, 정리한 시도의 재시도는 멈춰요.
        /// (예전에는 Unreachable이면 쉬지 않고 끝없이 다시 했고, 성공할 때마다 받는 함수를 또 걸었어요.)
        /// </summary>
        private void EnableNotifications(GattCharacteristic characteristic, int attempt, int tryNumber)
        {
            if (characteristic == null || !IsLive(attempt)) return;
            lock (_discoverySync)
            {
                if (!IsLive(attempt)) return;
                if (!ReferenceEquals(_subscribedNotifyCharacteristic, characteristic))
                {
                    if (_subscribedNotifyCharacteristic != null)
                    {
                        try { _subscribedNotifyCharacteristic.ValueChanged -= Characteristic_ValueChanged; } catch { }
                    }
                    characteristic.ValueChanged += Characteristic_ValueChanged;
                    _subscribedNotifyCharacteristic = characteristic;
                }
            }

            try
            {
                characteristic.WriteClientCharacteristicConfigurationDescriptorAsync(CHARACTERISTIC_NOTIFICATION_TYPE).Completed = (asyncInfo, asyncStatus) =>
                {
                    if (!IsLive(attempt)) return;
                    if (asyncStatus != AsyncStatus.Completed)
                    {
                        Diag(DriverLog.Warn, Tag(attempt) + "알림 켜기 AsyncStatus=" + asyncStatus
                            + ErrorDetail(() => asyncInfo.ErrorCode) + " (" + tryNumber + "번째)");
                        return;
                    }
                    GattCommunicationStatus status;
                    try
                    {
                        status = asyncInfo.GetResults();
                    }
                    catch (Exception ex)
                    {
                        Diag(DriverLog.Warn, Tag(attempt) + "알림 켜기 결과를 읽지 못했어요: " + ex.GetType().Name + ": " + ex.Message);
                        return;
                    }
                    if (status == GattCommunicationStatus.Success)
                    {
                        Diag(DriverLog.Info, Tag(attempt) + "알림 켜기 결과: Success (" + tryNumber + "번째)");
                        return;
                    }
                    Diag(DriverLog.Warn, Tag(attempt) + "알림 켜기 결과: " + status + " (" + tryNumber + "번째)");
                    if (status == GattCommunicationStatus.Unreachable && tryNumber < NotifyEnableTries)
                    {
                        Task.Delay(500).ContinueWith(_ => EnableNotifications(characteristic, attempt, tryNumber + 1));
                    }
                };
            }
            catch (Exception ex)
            {
                Diag(DriverLog.Warn, Tag(attempt) + "알림 켜기를 시작하지 못했어요: " + ex.GetType().Name + ": " + ex.Message);
            }
        }

        /// <summary>
        /// 接受到蓝牙数据
        /// </summary>
        private void Characteristic_ValueChanged(GattCharacteristic sender, GattValueChangedEventArgs args)
        {
            byte[] data;
            CryptographicBuffer.CopyToByteArray(args.CharacteristicValue, out data);
            ReceiveNotifyData?.Invoke(sender, data);
        }

    }

    class Utilities
    {
        /// <summary>
        ///     Converts from standard 128bit UUID to the assigned 32bit UUIDs. Makes it easy to compare services
        ///     that devices expose to the standard list.
        /// </summary>
        /// <param name="uuid">UUID to convert to 32 bit</param>
        /// <returns></returns>
        public static ushort ConvertUuidToShortId(Guid uuid)
        {
            // Get the short Uuid
            var bytes = uuid.ToByteArray();
            var shortUuid = (ushort)(bytes[0] | (bytes[1] << 8));
            return shortUuid;
        }

        /// <summary>
        ///     Converts from a buffer to a properly sized byte array
        /// </summary>
        /// <param name="buffer"></param>
        /// <returns></returns>
        public static byte[] ReadBufferToBytes(IBuffer buffer)
        {
            var dataLength = buffer.Length;
            var data = new byte[dataLength];
            using (var reader = DataReader.FromBuffer(buffer))
            {
                reader.ReadBytes(data);
            }
            return data;
        }

    }

    internal static class Program
    {

        /// <summary>
        /// 应用程序的主入口点。
        /// </summary>
        /// <summary>
        /// 기록 파일에서 어느 빌드인지 알아보는 표시예요. 드라이버의 연결 방식을 바꿀 때 함께 바꿔요.
        /// </summary>
        internal const string BuildNote = "2026-12-01 연결 시도 정리";

        [STAThread]
        static void Main()
        {
            DriverLog.RedirectConsole();
            DriverLog.LogInfo("BLE 드라이버 시작 (" + BuildNote + ")");
            Application.EnableVisualStyles();
            Application.SetCompatibleTextRenderingDefault(false);
            Application.Run(new Form1());
        }
    }
}
