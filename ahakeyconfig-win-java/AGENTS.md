# ahakeyconfig-win-java

## 必读的长期工程文档

修改 Windows 客户端前，必须阅读 `../docs/windows-stabilization-plan.md`。

如果修改了 Windows 架构、运行流程、审批语义、Hook 格式、设备协议假设、
固件能力、已支持功能、已知限制或验证状态，必须在同一次变更中更新该文档。

## 项目结构

Java 17 Maven 单模块项目，基于 **JavaFX 17** 构建的桌面应用程序，用于键盘设备配置和语音输入功能。

项目采用经典的分层架构：

```
src/main/java/com/example/ahakey/
├── app/              # 应用控制器层（MVC 的 Controller）
├── ble/              # 蓝牙 LE 链路（JNA 调用进程内 ahakey_ble.dll）
├── config/           # 配置类（ModelConfig）
├── model/            # 数据模型（状态、配置、协议等）
├── platform/         # 平台相关代码（语音、键盘钩子）
│   └── windows/      # Windows 平台特定实现
├── protocol/         # 协议处理层（键盘帧协议、帧类型常量）
├── service/          # 核心服务层（业务逻辑）
├── sherpa/           # Sherpa-ONNX 语音识别集成
├── util/             # 工具类
└── view/             # UI 视图组件
```

## 可部署应用

| 应用 | 入口类 | 用途 |
|------|--------|------|
| AhaKeyStudio | `com.example.ahakey.App` | 键盘配置 Studio（设备管理、宏编程、语音输入） |

**应用启动方式：**
- IDE 运行：`mvn javafx:run`
- 打包后运行：`java -jar target/ahakey-studio-1.6.0.jar`
- 安装包运行：`AhaKeyStudio-xxx.exe`（通过 jpackage 生成）

## 配置

- 应用配置：`src/main/resources/model_config.properties` — 语音模型路径、流式模式开关等
- 日志配置：`src/main/resources/logback.xml` — Logback 日志配置
- 本地语音是可选功能：安装包不带模型和 Sherpa DLL。用户在“更多 → 设备信息 · 设置”中开启后，
  从 `https://ahakey.com/local-voice/manifest.json` 下载到 `%LOCALAPPDATA%\AhaKeyStudio\local-voice`
  （见 `localvoice` 包、`New-LocalVoicePack.ps1` 和 `../docs/windows-stabilization-plan.md` 第 42 节）

## 构建

```bash
# 编译项目
mvn clean compile

# 运行应用（需 JavaFX 环境）
mvn javafx:run

# 打包为可执行 JAR
mvn clean package

# 仅准备发布输入；允许暂缺真实固件，不能视为正式发布产物
powershell -ExecutionPolicy Bypass -File .\build-installer.ps1 `
  -AppVersion 1.6.0 `
  -FirmwareVersion 1.4.8 `
  -BaselineInstallDir 'C:\Program Files\AhaKeyStudio' `
  -PrepareOnly

# 正式 Windows 安装包（需真实 CH582 HEX、jpackage、WiX 和发布基线）
powershell -ExecutionPolicy Bypass -File .\build-installer.ps1 `
  -AppVersion 1.6.0 `
  -FirmwareVersion 1.4.8 `
  -FirmwareHex 'C:\release\AhaKey-X1-firmware-1.4.8-ch582.hex' `
  -BaselineInstallDir 'C:\Program Files\AhaKeyStudio' `
  -WchIspBundleDir 'C:\release\authorized-wchisp' `
  -WixBin 'C:\release\wix\bin' `
  -IncludeLicensedWchIsp
```

**构建脚本：**
- `build-exe.bat` — Windows 批处理构建脚本
- `build-exe.ps1` — legacy/non-release 提示入口；不会生成旧 class overlay
- `build-installer.ps1` — 生成 Windows 安装包（.exe）
- `build-release-installer.ps1` — 正式完整 Maven JAR 发布入口

当前发布规则：先由 `mvn clean package` 生成完整 Maven JAR，正式安装器只使用该 JAR
作为 Java 生产代码来源。授权安装基线只能提供 runtime、模型、图标、WCHISP 和其他
非 Java 二进制资产。`preview-part3-release-overlay.ps1` 仅保留用于历史排查，属于
legacy/non-release/unsupported 路径，不是当前构建或发布成功条件。

## 技术栈要点

- **JavaFX 17.0.10** — 桌面 UI 框架（Controls + FXML + Graphics）
- **Jackson 2.16.0** — JSON 序列化/反序列化
- **JNA 5.14.0** — Java Native Access（调用 Windows API）
- **SLF4J 2.0.9 + Logback 1.4.11** — 日志框架
- **Sherpa-ONNX 1.13.3** — 离线语音识别（支持中英文双语）
- **Lombok 1.18.30** — 代码简化（可选）

## 模块职责

### app 层（控制器）

负责 UI 交互和业务协调：

- `StudioController.java` — 主界面控制器，管理设备连接、宏编辑等
- `VoiceInputController.java` — 语音输入面板控制器

### service 层（核心服务）

封装所有业务逻辑：

| 服务类 | 职责 |
|--------|------|
| `SpeechService.java` | 语音识别核心服务（Sherpa-ONNX 集成） |
| `VoiceInputManager.java` | 语音输入管理（录音、识别、输出） |
| `BleManager.java` | 键盘协议与连接管理（USB 与蓝牙；蓝牙链路由 `ble.NativeBleLink` 提供） |
| `AgentManager.java` | 蓝牙代理管理 |
| `DeviceSyncService.java` | 设备配置同步 |
| `KeyboardInjector.java` | 键盘事件注入 |
| `HookClient.java` / `HookDispatchServer.java` | 低级别键盘钩子 |
| `UsbHidTransport.java` | USB HID 通信 |
| `SocketServer.java` | TCP Socket 服务端（历史代码，蓝牙不再经过 TCP） |
| `KimiAhaKeyBridge.java` | Kimi 审批脚本的 127.0.0.1:9000 兼容服务（USB 与蓝牙下都由 Studio 提供，fail-closed） |

### platform/windows 层

Windows 平台特定实现：

- `WindowsVoiceRelayService.java` — 语音输入路由（本地模型 / Win+H）
- `WindowsVoiceTyping.java` — Windows 语音输入 API 封装

### protocol 层

通信协议处理：

- `AhaKeyProtocol.java` — 键盘设备协议
- `AhaKeyResponseParser.java` — 响应解析器
- `BleTcpPacket.java` — 帧类型常量与 `[type][len LE][data]` 编码（沿用旧 TCP 桥的类型码，用于连接日志和 Kimi 9000 兼容协议）

### model 层

数据模型：

- `DeviceStatus.java` — 设备状态
- `KeyConfig.java` — 按键配置
- `StudioState.java` — Studio 应用状态
- `VoicePreset.java` — 语音预设
- `ModeSlot.java` — 模式插槽

### view 层

UI 组件：

- `CanvasController.java` — 键盘画布控制器
- `CanvasPane.java` — 键盘画布面板
- `TopBar.java` — 顶部工具栏（连接状态块显示 USB/蓝牙连接状态和当前连接问题）
- `StatusBar.java` — 状态栏
- `InspectorPane.java` — 属性检查面板
- `FloatingVoiceNotification.java` — 语音输入浮动通知

## 编码规范

### 命名规范

- 类名：大驼峰（PascalCase）
- 方法名：小驼峰（camelCase）
- 变量名：小驼峰（camelCase）
- 常量名：全大写，下划线分隔（UPPER_CASE）

### 依赖注入

使用构造器注入或字段注入，优先使用 `@Resource` 或直接声明字段。

### 异常处理

- 语音识别错误：捕获并记录日志，显示用户友好提示
- JNI 调用错误：捕获 `UnsatisfiedLinkError`，提示原生库加载失败
- 网络/蓝牙错误：优雅降级，保持应用可用

### 资源管理

- 原生库（JNI）通过 `LibraryLoader.java` 加载；安装包布局为
  `app/lib/sherpa-onnx/native/win-x64/`
- 语音模型文件在 `SpeechService.initialize()` 中初始化
- 关闭应用时调用 `dispose()` 释放资源

## 语音识别核心流程

```
用户按下录音键（F18）
  → WindowsVoiceRelayService 路由判断
    → 语音输入已激活 → SpeechService 本地识别
    → 语音输入未激活 → Win+H 系统语音
  → SpeechService.startRecording() 开始录音
  → VoiceInputManager 管理录音状态
  → SpeechService.stopRecording() 停止录音
  → SpeechService.recognize() 识别音频
  → 识别结果 → KeyboardInjector 注入按键
```

### 本地识别模式

使用 Sherpa-ONNX 离线模型进行语音识别：

- 模型文件：`models/encoder.int8.onnx`, `models/decoder.int8.onnx`, `models/tokens.txt`
  （由发布输入 staging 提供，不能用不存在的 `model_q8.onnx` 替代）
- VAD 模型：`models/silero_vad.onnx`
- 标点符号模型：`models/punct_model.onnx`（可选，需配置 `punct.enabled=true`）
- 流式/非流式模式：通过 `model_config.properties` 中的 `model.type` 配置

### 系统语音模式

调用 Windows 自带语音输入（Win+H），通过 JNA 调用 Windows API。

## 蓝牙连接（原生模块）

从 1.6.0 起不再使用 C# `BLE_tcp_driver.exe` 和 TCP 9000 桥接。结构为：
Studio（`ble.NativeBleLink`）→ JNA（`ble.JnaNativeBleApi`）→ `ahakey_ble.dll`（Rust，
源码在 `native/ahakey-ble/`）→ Windows WinRT 蓝牙 API。仓库里的 `BLE_tcp_bridge/` 只保留
源码，方便合并上游，不再构建、测试或打包。

### DLL 位置

- 安装包与便携版：`app/native/win-x64/ahakey_ble.dll`（jpackage 输入目录里的
  `native/win-x64/ahakey_ble.dll`）。三个打包脚本都从
  `native/ahakey-ble/target/release/ahakey_ble.dll` 复制，缺少时直接失败。
- 查找顺序：系统属性 `ahakey.ble.native.path`、环境变量 `AHAKEY_BLE_NATIVE_PATH`、
  JAR 所在目录的 `native/win-x64`、JAR 所在目录、上级目录的 `native/win-x64` 和
  `app/native/win-x64`、工作目录的 `native/win-x64` 和 `native/ahakey-ble/target/release`。
- 开发构建：在 `native/ahakey-ble` 运行 `cargo build --release --locked`。
- 加载失败时连接结果为 `NATIVE_UNAVAILABLE`，并显示连接问题窗口。

### 键盘选择

- 按名称和配置服务 0x7340 识别 AhaKey 键盘，不只依赖保存的地址（`ble.KeyboardPicker`）。
- 保存的键盘不在附近而只看到一把键盘时，直接连接它并记录地址变化；看到多把时让用户选择。
- 只有 Windows 配对记录、没有广播信号时，只对保存的或唯一配对的键盘做最后一次尝试。

### 连接问题

- 每次失败都有一个 `ble.ProblemCode`（如 `ADAPTER_MISSING`、`RADIO_OFF`、`NOT_FOUND`、
  `UNREACHABLE`、`PAIRING_REQUIRED`、`NATIVE_UNAVAILABLE`、`LEGACY_DRIVER_RUNNING`），
  `ble.ConnectionProblem.detailText()` 给出可复制的技术细节。
- `ble.ConnectionProblemPolicy` 决定何时弹出问题窗口：用户点击连接时、需要用户处理时，
  或断线后自动重试连续失败 3 次时；后台重试不会反复弹窗。

### 旧驱动检测

- 应用启动时由 `ble.LegacyDriverCheck` 查找仍在运行的旧 `BLE_tcp_driver.exe` 和开机自启项
  `HKCU\Software\Microsoft\Windows\CurrentVersion\Run\BLE_tcp_driver`。旧驱动会占用键盘
  蓝牙链路和 9000 端口，所以先询问用户：同意后停止进程、删除自启项再连接；也可以保留旧驱动直接尝试。
- 本机还没有保存的键盘时，沿用旧驱动保存的键盘地址作为第一次扫描的提示。

### Kimi 9000

- `KimiAhaKeyBridge` 始终由 Studio 在 127.0.0.1:9000 提供（USB 与蓝牙都一样），审批 fail-closed。
  端口被其他程序占用时报告 `PORT_9000_BUSY`，只影响 Kimi。

## 构建产物

```
target/
├── classes/          # 编译后的 class 文件
├── lib/              # 依赖 JAR（jackson, jna, logback, javafx 等）
├── jpackage-resources/ # jpackage 资源
├── ahakey-studio-1.6.0.jar # 可执行 JAR
└── installer/        # Windows 安装包（.exe, .zip）
```

## 常见问题

### JVM 崩溃（hs_err_pidxxx.log）

通常是 Sherpa-ONNX 原生库加载失败或模型文件损坏：

1. 检查 `sherpa-onnx/native/win-x64/` 目录下的 DLL 文件是否完整
2. 检查模型文件是否为空
3. 确保模型文件已正确放置在 `models/` 目录下

### 语音输入无响应

1. 检查 `model_config.properties` 中模型路径配置正确
2. 检查语音输入是否已激活（UI 上点击"启动语音输入"）
3. 检查录音键是否正确映射（默认 F18）

### BLE 连接失败

1. 先看连接问题窗口里的问题代码和“详细信息”（也写入“更多 → 连接记录”）
2. 检查蓝牙适配器是否存在并已打开（`ADAPTER_MISSING` / `RADIO_OFF`）
3. 检查键盘是否已在 Windows 设置中配对并在附近（`NOT_FOUND` / `PAIRING_REQUIRED`）
4. `NATIVE_UNAVAILABLE`：确认 `app/native/win-x64/ahakey_ble.dll` 存在且为 x64
5. `LEGACY_DRIVER_RUNNING`：旧版 `BLE_tcp_driver.exe` 仍在运行，按提示停止并取消自启
