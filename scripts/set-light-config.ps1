param(
    [Parameter(Mandatory = $true)]
    [string]$Token,

    [Parameter(Mandatory = $true)]
    [string]$Secret,

    [string]$DeviceId = "",

    [string]$AdbPath
)

$ErrorActionPreference = 'Stop'
$trimmedToken = $Token.Trim()
$trimmedSecret = $Secret.Trim()
$trimmedDeviceId = $DeviceId.Trim()

if (-not $trimmedToken -or -not $trimmedSecret) {
    throw "Both -Token and -Secret are required."
}

$adb = $null
if ($AdbPath) {
    if (-not (Test-Path -LiteralPath $AdbPath)) {
        throw "The specified adb was not found: $AdbPath"
    }
    $adb = (Resolve-Path -LiteralPath $AdbPath).Path
} else {
    $adbCmd = Get-Command adb -ErrorAction SilentlyContinue
    if ($adbCmd) {
        $adb = $adbCmd.Source
    } else {
        $candidates = @(
            'C:\echo-unlock\platform-tools\adb.exe',
            $(if ($env:ANDROID_HOME) { Join-Path $env:ANDROID_HOME 'platform-tools\adb.exe' }),
            $(if ($env:ANDROID_SDK_ROOT) { Join-Path $env:ANDROID_SDK_ROOT 'platform-tools\adb.exe' }),
            $(if ($env:LOCALAPPDATA) { Join-Path $env:LOCALAPPDATA 'Android\Sdk\platform-tools\adb.exe' }),
            'C:\android-sdk\platform-tools\adb.exe'
        ) | Where-Object { $_ -and (Test-Path -LiteralPath $_) }
        $adb = $candidates | Select-Object -First 1
    }
}
if (-not $adb) {
    throw "adb.exe was not found. Specify its path with -AdbPath."
}

Write-Host "Sending SwitchBot config to Echo Muse on Echo Show 5..."
$cmd = "am broadcast --include-stopped-packages -a jp.nuits.echomuse.ACTION_SET_SWITCHBOT_CONFIG -n jp.nuits.echomuse/.service.AdminCommandReceiver --es token '$trimmedToken' --es secret '$trimmedSecret'"
if ($trimmedDeviceId) {
    $cmd += " --es device_id '$trimmedDeviceId'"
}
$out = (& $adb shell $cmd) -join "`n"
Write-Host $out
if ($out -notmatch 'result=0' -or $out -notmatch 'data="OK:') {
    throw "Failed to set SwitchBot config. Make sure Echo Muse is installed: $out"
}
