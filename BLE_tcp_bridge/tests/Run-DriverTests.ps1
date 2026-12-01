# Compiles parts of the BLE driver with test doubles and runs them.
# No Bluetooth hardware is used. Needs the Visual Studio C# compiler (csc.exe).
param([string]$CscPath)
$ErrorActionPreference = 'Stop'
if (-not $CscPath) {
    $vswhere = Join-Path ${env:ProgramFiles(x86)} 'Microsoft Visual Studio\Installer\vswhere.exe'
    $CscPath = & $vswhere -latest -products '*' -requires Microsoft.Component.MSBuild -find 'MSBuild\**\Bin\Roslyn\csc.exe' | Select-Object -First 1
}
if (-not $CscPath -or -not (Test-Path -LiteralPath $CscPath)) {
    throw 'Visual Studio C# compiler not found; pass -CscPath.'
}
$bridge = Split-Path $PSScriptRoot -Parent
$out = Join-Path $bridge 'bin\tests'
New-Item -ItemType Directory -Force -Path $out | Out-Null

function Invoke-DriverTest([string]$Name, [string[]]$Sources) {
    $exe = Join-Path $out "$Name.exe"
    & $CscPath /nologo /target:exe /warnaserror+ /codepage:65001 "/out:$exe" @Sources
    if ($LASTEXITCODE -ne 0) { throw "$Name did not compile." }
    & $exe
    if ($LASTEXITCODE -ne 0) { throw "$Name failed." }
}

Invoke-DriverTest 'PhysicalStatusTests' @(
    (Join-Path $bridge 'Protocol.cs'),
    (Join-Path $bridge 'TcpServer.cs'),
    (Join-Path $bridge 'DriverLog.cs'),
    (Join-Path $PSScriptRoot 'PhysicalStatusTests.cs'))
Invoke-DriverTest 'ConnectionAttemptsTests' @(
    (Join-Path $bridge 'ConnectionAttempts.cs'),
    (Join-Path $PSScriptRoot 'ConnectionAttemptsTests.cs'))
