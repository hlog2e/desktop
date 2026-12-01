using System;
using System.Collections.Generic;
using System.Drawing;
using System.Linq;
using System.Text;
using System.Windows.Forms;
using Microsoft.Win32;
using Windows.Devices.Bluetooth;
using Windows.Devices.Bluetooth.GenericAttributeProfile;
using Windows.Devices.Enumeration;

namespace BLE_tcp_driver
{
    public partial class Form1 : Form
    {
        private static BleCore bleCore = new BleCore();
        private TcpServer tcpServer;
        private AppConfig config;
        private Timer retryTimer;
        private bool autoConnecting = false;
        private bool targetConfirmed = false;
        private bool _suppressInitialShow;
        private bool _loaded;
        List<DeviceInformation> devicesList = null;

        public Form1()
        {
            InitializeComponent();
            config = AppConfig.Load();
            bool launchMinimized = Environment.GetCommandLineArgs()
                .Any(arg => string.Equals(arg, "--minimized", StringComparison.OrdinalIgnoreCase));
            _suppressInitialShow = config.StartMinimized || launchMinimized;
        }

        protected override void SetVisibleCore(bool value)
        {
            if (_suppressInitialShow)
            {
                _suppressInitialShow = false;
                if (!IsHandleCreated) CreateHandle();
                if (!_loaded) Form1_Load(this, EventArgs.Empty);
                base.SetVisibleCore(false);
                return;
            }
            base.SetVisibleCore(value);
        }

        private void log(Color c, string message)
        {
            log(c, message, DriverLog.Info);
        }

        private void log(Color c, string message, string level)
        {
            DriverLog.Write(level, message);
            if (!IsHandleCreated || IsDisposed) return;
            BeginInvoke(new Action(() =>
            {
                rtbMsg.SelectionColor = c;
                rtbMsg.AppendText(DateTime.Now.ToString("HH:mm:ss.fff") + "> ");
                rtbMsg.AppendText(message);
                rtbMsg.AppendText("\n");
                rtbMsg.SelectionStart = rtbMsg.Text.Length;
                rtbMsg.ScrollToCaret();
            }));
        }

        private void Form1_Load(object sender, EventArgs e)
        {
            if (_loaded) return;
            _loaded = true;

            this.Opacity = 0.8;

            // 同步checkbox
            checkBox_start_mode.Checked = config.StartMinimized;
            checkBox_start_mode.CheckedChanged += CheckBox_start_mode_CheckedChanged;

            // 同步开机自启动 checkbox（先摘除 Designer 绑定的事件，避免初始化时误写注册表）
            checkBox_follow_system.CheckedChanged -= checkBox_follow_system_CheckedChanged;
            checkBox_follow_system.Checked = IsAutoStartEnabled();
            checkBox_follow_system.CheckedChanged += checkBox_follow_system_CheckedChanged;

            // BLE事件
            bleCore.DeviceAdded += DeviceAdded;
            bleCore.ConnectDeviceSuccess += DeviceConnected;
            bleCore.DeviceDisconnected += DeviceDisconnected;
            bleCore.ReceiveNotifyData += ReceiveNotifyData;
            //bleCore.WriteDataSuccess += WriteDataSuccess;
            bleCore.Diagnostic += (level, message) => log(DiagnosticColor(level), message, level);
            bleCore.ConnectionAttemptFinished += OnConnectionAttemptFinished;
            BindRichTextBoxContextMenu(rtbMsg);

            // 启动TCP服务器
            tcpServer = new TcpServer(bleCore, config.ServerPort);
            tcpServer.OnLog += (msg) => log(Color.DarkCyan, "[TCP] " + msg, TcpLogLevel(msg));
            tcpServer.OnClientCountChanged += (count) =>
            {
                BeginInvoke(new Action(() =>
                {
                    label_ip_port.Text = $"TCP 서버: {TcpServer.GetLocalIPAddress()}:{config.ServerPort} (클라이언트: {count})";
                }));
            };
            tcpServer.Start();
            label_ip_port.Text = $"TCP 서버: {TcpServer.GetLocalIPAddress()}:{config.ServerPort} (클라이언트: 0)";

            // 重试定时器 (UI线程Timer)
            retryTimer = new Timer();
            retryTimer.Interval = 8000;
            retryTimer.Tick += RetryTimer_Tick;

            // 自动开始扫描
            devicesList = new List<DeviceInformation>();
            bleCore.StartBleDeviceWatcher();
            log(Color.Blue, "블루투스 기기를 찾는 중...");

            if (config.HasSavedDevice)
            {
                log(Color.Blue, $"저장된 키보드: {config.BleName} [{config.BleMac}]");
                retryTimer.Start();
            }
        }

        private void RetryTimer_Tick(object sender, EventArgs e)
        {
            // 已连接 (필요한 특성까지 모두 찾음) 则跳过
            if (bleCore.HasCompleteTargetCharacteristics && bleCore.CurrentDevice != null &&
                bleCore.CurrentDevice.ConnectionStatus == BluetoothConnectionStatus.Connected)
                return;

            // 연결 시도가 끝나기 전에 기기 찾기를 다시 시작하면 시도가 겹쳐요
            if (bleCore.IsConnecting)
            {
                log(Color.Gray, $"[연결 #{bleCore.LastAttempt}] 아직 연결하는 중이라 이번에는 다시 찾지 않아요", DriverLog.Debug);
                return;
            }

            autoConnecting = false;
            devicesList = new List<DeviceInformation>();
            DeviceSelect.Items.Clear();

            try { bleCore.StopBleDeviceWatcher(); } catch { }
            bleCore.StartBleDeviceWatcher();
            log(Color.Gray, "블루투스 기기를 다시 찾는 중...");
        }

        private void WriteDataSuccess(GattCharacteristic sender, byte[] data)
        {
            UTF8Encoding utf8 = new UTF8Encoding();
            log(Color.FromArgb(0x00ff00FF), Utilities.ConvertUuidToShortId(sender.Uuid).ToString() + " 보냄: " + utf8.GetString(data), DriverLog.Debug);
        }

        private void ReceiveNotifyData(GattCharacteristic sender, byte[] data)
        {
            if (ProtocolHelper.IsDeviceStatusNotification(data))
            {
                var info = ProtocolHelper.ParseDeviceStatusFromNotification(data);
                log(Color.DarkGreen, $"키보드 상태: 배터리={info.BatteryLevel} 신호={info.SignalStrength} " +
                    $"펌웨어={info.FirmwareVersionMain}.{info.FirmwareVersionSub} " +
                    $"모드={info.WorkMode} 조명={info.LightMode} 스위치={info.SwitchState}");
            }
            else
            {
                log(Color.FromArgb(0x00ff0000), Utilities.ConvertUuidToShortId(sender.Uuid).ToString() +
                    " 받음: " + BitConverter.ToString(data), DriverLog.Debug);
            }
        }

        private void DeviceAdded(DeviceInformation deviceInformation)
        {
            BeginInvoke(new Action(() =>
            {
                if (string.IsNullOrEmpty(deviceInformation.Name)) return;

                DeviceSelect.Items.Add(deviceInformation.Name);
                devicesList.Add(deviceInformation);
                if (DeviceSelect.SelectedIndex == -1)
                    DeviceSelect.SelectedIndex = DeviceSelect.Items.Count - 1;

                // 自动连接: 匹配已保存的设备名称+MAC
                if (config.HasSavedDevice && !autoConnecting)
                {
                    string mac = BleCore.GetMacFromDeviceInfo(deviceInformation);
                    if (deviceInformation.Name == config.BleName &&
                        string.Equals(mac, config.BleMac, StringComparison.OrdinalIgnoreCase))
                    {
                        autoConnecting = true;
                        log(Color.Blue, "저장된 키보드를 찾았어요. 자동으로 연결해요...");
                        try { bleCore.StopBleDeviceWatcher(); } catch { }
                        bleCore.ConnectDeviceByInfo(deviceInformation, "자동 연결");
                    }
                }
            }));
        }

        private void DeviceConnected(BluetoothLEDevice bluetoothLEDevice)
        {
            BeginInvoke(new Action(() =>
            {
                log(Color.FromArgb(0x00ff00FF), "키보드를 열었어요. 필요한 특성을 찾는 중이에요: " + bluetoothLEDevice.Name);
                label_connected_devices.Text = "연결된 키보드: " + bluetoothLEDevice.Name;
                // 다시 찾기 타이머는 연결이 끝까지 성공했을 때 멈춰요. 시도가 끝나지 않고 멈춰 버리면
                // 타이머가 30초 뒤 그 시도를 버리고 다시 연결하게 해요.
                autoConnecting = false;
                targetConfirmed = false;
            }));
        }

        private void DeviceDisconnected(BluetoothLEDevice bluetoothLEDevice)
        {
            BeginInvoke(new Action(() =>
            {
                log(Color.Red, "키보드 연결이 끊겼어요: " + (bluetoothLEDevice?.Name ?? ""), DriverLog.Warn);
                label_connected_devices.Text = "연결된 키보드: 없음";
                autoConnecting = false;

                if (config.HasSavedDevice)
                {
                    log(Color.Gray, "잠시 후 다시 연결해요...");
                    retryTimer.Start();
                }
            }));
        }

        private static Color DiagnosticColor(string level)
        {
            if (level == DriverLog.Error) return Color.Red;
            if (level == DriverLog.Warn) return Color.OrangeRed;
            if (level == DriverLog.Debug) return Color.Gray;
            return Color.DarkBlue;
        }

        /// <summary>
        /// 연결 시도 하나가 끝났어요. 필요한 특성을 모두 찾았으면 키보드를 저장하고,
        /// 못 찾았으면 연결을 정리하고 잠시 뒤 다시 찾아요.
        /// </summary>
        private void OnConnectionAttemptFinished(int attempt, bool complete, string detail)
        {
            if (!IsHandleCreated || IsDisposed) return;
            BeginInvoke(new Action(() =>
            {
                // 이 결과가 창에 오기 전에 새 시도가 시작됐으면, 그 시도를 끊지 않아요
                if (attempt != bleCore.LastAttempt)
                {
                    log(Color.Gray, $"[연결 #{attempt}] 새 시도(#{bleCore.LastAttempt})가 이미 시작돼서 이 결과는 넘겨요", DriverLog.Debug);
                    return;
                }

                if (complete)
                {
                    retryTimer.Stop();
                    if (targetConfirmed) return;
                    targetConfirmed = true;
                    log(Color.Blue, "키보드를 확인했어요. 모든 특성이 준비됐어요");
                    SaveCurrentDeviceToConfig();
                    return;
                }

                string devName = bleCore.CurrentDevice?.Name ?? config.BleName ?? "알 수 없음";
                log(Color.OrangeRed, $"기기 [{devName}]에 연결하지 못해 연결을 끊어요: {detail}", DriverLog.Warn);
                bleCore.Dispose();
                label_connected_devices.Text = "연결된 키보드: 없음";
                autoConnecting = false;

                if (config.HasSavedDevice)
                {
                    log(Color.Gray, "저장된 키보드를 계속 찾아요...");
                    retryTimer.Start();
                }
            }));
        }

        /// <summary>
        /// 保存当前连接的蓝牙设备信息到配置文件
        /// </summary>
        private void SaveCurrentDeviceToConfig()
        {
            if (bleCore.CurrentDevice == null) return;

            string mac = BleCore.FormatMac(bleCore.CurrentDevice.BluetoothAddress);

            config.BleName = bleCore.CurrentDevice.Name;
            config.BleMac = mac;
            config.Save();
            log(Color.Blue, $"키보드를 저장했어요: {config.BleName} [{config.BleMac}]");
        }

        private void BtnConnect_Click(object sender, EventArgs e)
        {
            // 마우스로 누르면 MouseEventArgs가 오고, 버튼에 포커스가 있을 때 Enter·Space로 누르면 EventArgs.Empty가 와요.
            // 키보드의 키가 Enter를 보내도록 설정돼 있으면 이 창이 앞에 있을 때 연결 버튼이 눌릴 수 있어서 구분해 남겨요.
            string origin = e is MouseEventArgs ? "연결 버튼(마우스)" : "연결 버튼(키보드)";
            if (DeviceSelect.SelectedIndex < 0 || DeviceSelect.SelectedIndex >= devicesList.Count)
            {
                log(Color.Gray, origin + "이 눌렸지만 선택한 기기가 없어요");
                return;
            }
            DeviceInformation device = devicesList[DeviceSelect.SelectedIndex];
            log(Color.Blue, origin + "이 눌렸어요: " + device.Name);
            bleCore.ConnectDeviceByInfo(device, origin);
        }

        private void CheckBox_start_mode_CheckedChanged(object sender, EventArgs e)
        {
            config.StartMinimized = checkBox_start_mode.Checked;
            config.Save();
        }

        private void BindRichTextBoxContextMenu(RichTextBox textBox)
        {
            ContextMenu contextMenu = new ContextMenu();

            System.Windows.Forms.MenuItem cutItem = new System.Windows.Forms.MenuItem("잘라내기");
            cutItem.Click += (sender, eventArgs) => textBox.Cut();

            System.Windows.Forms.MenuItem copyItem = new System.Windows.Forms.MenuItem("복사");
            copyItem.Click += (sender, eventArgs) => textBox.Copy();

            System.Windows.Forms.MenuItem pasteItem = new System.Windows.Forms.MenuItem("붙여넣기");
            pasteItem.Click += (sender, eventArgs) => textBox.Paste();

            contextMenu.MenuItems.Add(cutItem);
            contextMenu.MenuItems.Add(copyItem);
            contextMenu.MenuItems.Add(pasteItem);
            textBox.ContextMenu = contextMenu;
        }

        private void rtbMsg_KeyDown(object sender, KeyEventArgs e)
        {
            if (e.KeyValue > 0)
            {
                rtbMsg.Copy();
            }
        }

        /// <summary>
        /// 最小化时隐藏到系统托盘
        /// </summary>
        private void Form1_Resize(object sender, EventArgs e)
        {
            if (this.WindowState == FormWindowState.Minimized)
            {
                this.Hide();
            }
        }

        /// <summary>
        /// 点击托盘图标恢复窗口
        /// </summary>
        private void notifyIcon1_MouseClick(object sender, MouseEventArgs e)
        {
            if (e.Button == MouseButtons.Left)
            {
                this.Show();
                this.WindowState = FormWindowState.Normal;
                this.Activate();
            }
        }

        /// <summary>
        /// 托盘右键菜单 - 退出程序
        /// </summary>
        private void tsmiExit_Click(object sender, EventArgs e)
        {
            notifyIcon1.Visible = false;
            Application.Exit();
        }

        /// <summary>
        /// 关闭窗口时最小化到托盘而不是退出
        /// </summary>
        private void Form1_FormClosing(object sender, FormClosingEventArgs e)
        {
            if (e.CloseReason == CloseReason.UserClosing)
            {
                e.Cancel = true;
                this.WindowState = FormWindowState.Minimized;
            }
        }

        private void button1_Click(object sender, EventArgs e)
        {
            Application.Exit();
        }

        private void checkBox_follow_system_CheckedChanged(object sender, EventArgs e)
        {
            try
            {
                SetAutoStart(checkBox_follow_system.Checked);
            }
            catch (Exception ex)
            {
                DriverLog.LogError("Windows 시작 시 실행 설정 실패: " + ex.Message);
                MessageBox.Show("Windows 시작 시 실행을 설정하지 못했어요: " + ex.Message, "오류", MessageBoxButtons.OK, MessageBoxIcon.Error);
                // 还原 checkbox 状态
                checkBox_follow_system.CheckedChanged -= checkBox_follow_system_CheckedChanged;
                checkBox_follow_system.Checked = !checkBox_follow_system.Checked;
                checkBox_follow_system.CheckedChanged += checkBox_follow_system_CheckedChanged;
            }
        }

        /// <summary>
        /// TCP 日志级别 (异常 → ERROR, 未就绪/断开 → WARN, 数据转发 → DEBUG)
        /// </summary>
        private static string TcpLogLevel(string msg)
        {
            if (string.IsNullOrEmpty(msg)) return DriverLog.Info;
            if (msg.IndexOf("오류", StringComparison.Ordinal) >= 0) return DriverLog.Error;
            if (msg.IndexOf("준비되지 않았어요", StringComparison.Ordinal) >= 0
                || msg.IndexOf("알 수 없는", StringComparison.Ordinal) >= 0
                || msg.IndexOf("끊겼어요", StringComparison.Ordinal) >= 0) return DriverLog.Warn;
            if (msg.StartsWith("→BLE", StringComparison.Ordinal)
                || msg.StartsWith("BLE 상태 조회에 응답", StringComparison.Ordinal)
                || msg.StartsWith("기기 정보 조회에 응답", StringComparison.Ordinal))
                return DriverLog.Debug;
            return DriverLog.Info;
        }

        private const string AutoStartKeyName = "BLE_tcp_driver";

        private bool IsAutoStartEnabled()
        {
            using (var key = Registry.CurrentUser.OpenSubKey(
                @"Software\Microsoft\Windows\CurrentVersion\Run", false))
            {
                return key?.GetValue(AutoStartKeyName) != null;
            }
        }

        private void SetAutoStart(bool enable)
        {
            using (var key = Registry.CurrentUser.OpenSubKey(
                @"Software\Microsoft\Windows\CurrentVersion\Run", true))
            {
                if (enable)
                    key.SetValue(AutoStartKeyName, Application.ExecutablePath);
                else
                    key.DeleteValue(AutoStartKeyName, false);
            }
        }
    }
}
