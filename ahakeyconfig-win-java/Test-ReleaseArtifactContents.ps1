param(
    [Parameter(Mandatory = $true)]
    [string]$JarPath,
    [string]$ReleaseInputDir = "",
    [string]$AppImageDir = "",
    [switch]$RequireWchIsp
)

$ErrorActionPreference = "Stop"
Set-StrictMode -Version Latest

$resolvedJar = [IO.Path]::GetFullPath($JarPath)
if (-not (Test-Path -LiteralPath $resolvedJar -PathType Leaf)) {
    throw "Release JAR does not exist: $resolvedJar"
}

Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
$requiredEntries = @(
    "com/example/ahakey/protocol/AhaKeyProtocol.class",
    "com/example/ahakey/protocol/AhaKeyResponseParser.class",
    "com/example/ahakey/app/WorkModeSynchronizer.class",
    "com/example/ahakey/app/ManualApprovalGate.class",
    "com/example/ahakey/service/ApprovalService.class",
    "com/example/ahakey/service/ApprovalSnapshot.class",
    "com/example/ahakey/service/ApprovalState.class",
    "com/example/ahakey/service/PhysicalStatusFreshness.class",
    "com/example/ahakey/service/BleManager.class",
    "com/example/ahakey/service/KimiAhaKeyBridge.class",
    "com/example/ahakey/service/UsbHidTransport.class",
    "com/example/ahakey/service/GifUploadRules.class",
    "com/example/ahakey/service/LightOperationCoordinator.class",
    "com/example/ahakey/service/ScreenAnimationAssetStore.class",
    "com/example/ahakey/ble/BleLink.class",
    "com/example/ahakey/ble/NativeBleLink.class",
    "com/example/ahakey/ble/NativeBleApi.class",
    "com/example/ahakey/ble/JnaNativeBleApi.class",
    "com/example/ahakey/ble/KeyboardPicker.class",
    "com/example/ahakey/ble/KeyboardCandidate.class",
    "com/example/ahakey/ble/SavedKeyboard.class",
    "com/example/ahakey/ble/SavedKeyboardStore.class",
    "com/example/ahakey/ble/ConnectionProblem.class",
    "com/example/ahakey/ble/ConnectionProblemPolicy.class",
    "com/example/ahakey/ble/ProblemCode.class",
    "com/example/ahakey/ble/BleWriteException.class",
    "com/example/ahakey/ble/UnavailableBleLink.class",
    "com/example/ahakey/ble/LegacyDriverCheck.class",
    "com/example/ahakey/app/ApplicationLifecycle.class",
    "com/example/ahakey/SingleInstanceChecker.class",
    "com/example/ahakey/firmware/IntelHexValidator.class",
    "com/example/ahakey/firmware/FirmwareUpdateService.class",
    "com/example/ahakey/firmware/FirmwareUpdateState.class",
    "com/example/ahakey/firmware/FirmwareUpdateError.class",
    "com/example/ahakey/firmware/FirmwareOperationHandle.class",
    "com/example/ahakey/firmware/FirmwareUpdateRequest.class",
    "com/example/ahakey/firmware/FirmwareUpdateResult.class",
    "com/example/ahakey/firmware/FirmwareUpdateStatus.class",
    "com/example/ahakey/firmware/RuntimeBundle.class",
    "com/example/ahakey/firmware/RuntimeIdentity.class",
    "com/example/ahakey/firmware/RuntimeProvider.class",
    "com/example/ahakey/firmware/WchIspRuntimeProvider.class",
    "com/example/ahakey/firmware/WchIspWorkspace.class",
    "com/example/ahakey/firmware/WchIspRunner.class",
    "com/example/ahakey/firmware/WchIspResultParser.class",
    "com/example/ahakey/firmware/IspDeviceProbe.class",
    "com/example/ahakey/firmware/ChipMatched.class",
    "com/example/ahakey/firmware/FirmwareUpdateDiagnostics.class",
    "com/example/ahakey/firmware/FirmwarePostVerifier.class",
    "com/example/ahakey/firmware/WchIspConfigLayout.class",
    "com/example/ahakey/firmware/OfficialWchIspAdapter.class",
    "com/example/ahakey/firmware/DefaultOfficialWchIspAdapter.class",
    "com/example/ahakey/firmware/PreparedFlashSession.class",
    "com/example/ahakey/firmware/PreparedLaunchContext.class",
    "com/example/ahakey/firmware/PreparationGeneration.class",
    "com/example/ahakey/firmware/RuntimeLocator.class",
    "com/example/ahakey/firmware/InstalledRuntimeLocator.class",
    "com/example/ahakey/firmware/WchIspRuntimeContract.class",
    "com/example/ahakey/update/WindowsUpdateInstaller.class",
    "com/example/ahakey/platform/windows/VoiceKeyPressState.class",
    "com/example/ahakey/platform/voice/VoiceAction.class",
    "com/example/ahakey/platform/voice/VoiceActionRouter.class",
    "com/example/ahakey/platform/voice/VoiceButtonEvent.class",
    "com/example/ahakey/platform/voice/VoiceButtonStateMachine.class",
    "com/example/ahakey/service/SpeechService.class",
    "com/example/ahakey/service/AhaTypeConfig.class",
    "com/example/ahakey/service/AhaTypeService.class",
    "com/example/ahakey/service/CloudAccountManager.class",
    "com/example/ahakey/view/CloudAccountDialog.class",
    "com/example/ahakey/service/VoiceInputManager.class",
    "com/example/ahakey/sherpa/LibraryLoader.class",
    "com/example/ahakey/localvoice/LocalVoiceFeature.class",
    "com/example/ahakey/localvoice/LocalVoiceInstaller.class",
    "com/example/ahakey/localvoice/LocalVoiceManifest.class",
    "com/example/ahakey/view/LocalVoicePane.class",
    "firmware-capabilities.properties",
    "model_config.properties",
    "messages_ru.properties",
    "legacy_ru.properties",
    "wchisp/CONFIG_CH57X59X-sanitized.WCH",
    "wchisp/baseline.properties",
    "wchisp/wchisp-runtime.json"
)

# The C# BLE driver (BLE_tcp_driver.exe over TCP 9000) was replaced by the
# in-process ahakey_ble.dll; its Java owner classes must not come back.
$forbiddenEntries = @(
    "com/example/ahakey/service/BleBridgeProcessOwner.class",
    "com/example/ahakey/service/BleDriverLocator.class",
    "com/example/ahakey/diagnostics/BridgeLogTailer.class"
)

# Native Bluetooth module inside a release input (the future app\ folder)
# or an app image: present, a 64-bit Windows DLL, and no old driver beside it.
function Assert-NativeBleLayout {
    param(
        [Parameter(Mandatory = $true)][string]$Root,
        [Parameter(Mandatory = $true)][string]$DllRelativePath,
        [Parameter(Mandatory = $true)][string]$Label
    )
    $dll = Join-Path $Root $DllRelativePath
    if (-not (Test-Path -LiteralPath $dll -PathType Leaf)) {
        throw "$Label is missing the native Bluetooth module: $dll"
    }
    $bytes = [IO.File]::ReadAllBytes($dll)
    $isPe64 = $false
    if ($bytes.Length -ge 64 -and $bytes[0] -eq 0x4D -and $bytes[1] -eq 0x5A) {
        $peOffset = [BitConverter]::ToInt32($bytes, 0x3C)
        if ($peOffset -gt 0 -and $peOffset + 6 -le $bytes.Length -and
            $bytes[$peOffset] -eq 0x50 -and $bytes[$peOffset + 1] -eq 0x45 -and
            $bytes[$peOffset + 2] -eq 0 -and $bytes[$peOffset + 3] -eq 0) {
            $isPe64 = [BitConverter]::ToUInt16($bytes, $peOffset + 4) -eq 0x8664
        }
    }
    if (-not $isPe64) {
        throw "$Label native Bluetooth module is not a 64-bit Windows DLL: $dll"
    }
    $legacy = @(Get-ChildItem -LiteralPath $Root -Recurse -Force |
        Where-Object {
            ($_.PSIsContainer -and $_.Name -ieq "ble-driver") -or
            (-not $_.PSIsContainer -and $_.Name -like "BLE_tcp_driver*")
        } | ForEach-Object { $_.FullName })
    if ($legacy.Count -gt 0) {
        throw "$Label must not contain the old BLE driver: $($legacy -join ', ')"
    }
    Write-Output "NATIVE_BLE_PACKAGED=OK"
    Write-Output "NATIVE_BLE_DLL=$dll"
    Write-Output "LEGACY_BLE_DRIVER_ABSENT=OK"
}

$archive = [IO.Compression.ZipFile]::OpenRead($resolvedJar)
try {
    $missing = @($requiredEntries | Where-Object { $null -eq $archive.GetEntry($_) })
    if ($missing.Count -gt 0) {
        throw "Release JAR is missing required P0 entries: $($missing -join ', ')"
    }
    $stale = @($forbiddenEntries | Where-Object { $null -ne $archive.GetEntry($_) })
    if ($stale.Count -gt 0) {
        throw "Release JAR still contains removed BLE driver classes: $($stale -join ', ')"
    }
    $modelConfigEntry = $archive.GetEntry("model_config.properties")
    $modelConfigReader = New-Object System.IO.StreamReader($modelConfigEntry.Open())
    try { $modelConfigText = $modelConfigReader.ReadToEnd() }
    finally { $modelConfigReader.Dispose() }
    # model.enabled is only a developer kill switch now: local voice stays
    # off until the user turns it on, and the JAR must not force it off.
    if ($modelConfigText -match '(?m)^model\.enabled=false\s*$' -or
        $modelConfigText -notmatch '(?m)^model\.type=STREAMING_PARAFORMER\s*$' -or
        $modelConfigText -notmatch '(?m)^model\.path=models\s*$') {
        throw "Release JAR model_config.properties does not declare the Sherpa deployment contract."
    }
} finally {
    $archive.Dispose()
}

Write-Output "RELEASE_ARTIFACT_CONTENTS=OK"
Write-Output "JAR=$resolvedJar"
$requiredEntries | ForEach-Object { Write-Output "  $_" }

if (-not [string]::IsNullOrWhiteSpace($ReleaseInputDir)) {
    $resolvedInput = [IO.Path]::GetFullPath($ReleaseInputDir)
    if (-not (Test-Path -LiteralPath $resolvedInput -PathType Container)) {
        throw "Release input directory does not exist: $resolvedInput"
    }
    # The installer is the light client: models and Sherpa DLLs are
    # downloaded on demand from settings and must not be bundled.
    foreach ($bundled in @(
        (Join-Path $resolvedInput "models"),
        (Join-Path $resolvedInput "lib\sherpa-onnx")
    )) {
        if (Test-Path -LiteralPath $bundled) {
            throw "Release input must not bundle local voice files: $bundled"
        }
    }
    $apiJar = Join-Path $resolvedInput "lib\sherpa-onnx-java-api-1.13.3.jar"
    if (-not (Test-Path -LiteralPath $apiJar -PathType Leaf) -or
        (Get-Item -LiteralPath $apiJar).Length -eq 0) {
        throw "Release input is missing Sherpa Java API: $apiJar"
    }
    $chipDatabase = Join-Path $resolvedInput `
        "tools\wchisp\ChipType\chiplist_CH57x_CH59x.wcfg"
    if ($RequireWchIsp -and (-not (Test-Path -LiteralPath $chipDatabase -PathType Leaf) -or
        (Get-Item -LiteralPath $chipDatabase).Length -eq 0)) {
        throw "Release input is missing WCHISP chip database: $chipDatabase"
    }
    Write-Output "LOCAL_VOICE_NOT_BUNDLED=OK"
    if ($RequireWchIsp) { Write-Output "WCHISP_CHIP_DATABASE_RELEASE_INPUT=OK" }
    # jpackage copies the input folder to app\, so this becomes
    # app\native\win-x64\ahakey_ble.dll where JnaNativeBleApi looks for it.
    Assert-NativeBleLayout -Root $resolvedInput `
        -DllRelativePath "native\win-x64\ahakey_ble.dll" -Label "Release input"
}

if (-not [string]::IsNullOrWhiteSpace($AppImageDir)) {
    $resolvedImage = [IO.Path]::GetFullPath($AppImageDir)
    if (-not (Test-Path -LiteralPath $resolvedImage -PathType Container)) {
        throw "App image directory does not exist: $resolvedImage"
    }
    Assert-NativeBleLayout -Root $resolvedImage `
        -DllRelativePath "app\native\win-x64\ahakey_ble.dll" -Label "App image"
}
