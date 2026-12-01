param(
    [string]$ServerUrl = "",
    [switch]$UseAdbReverse
)

$ErrorActionPreference = "Stop"
$adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
$apk = Join-Path $PSScriptRoot "..\android\app\build\outputs\apk\debug\app-debug.apk"

if (-not (Test-Path $adb)) {
    Write-Error "ADB not found: $adb"
}
if (-not (Test-Path $apk)) {
    Write-Error "APK not found: $apk. Build the Android project with Gradle first."
}

Write-Host "`n[1/5] Checking USB-connected Android device..." -ForegroundColor Cyan
$devicesOut = & $adb devices
Write-Host $devicesOut

if ($devicesOut -match "unauthorized") {
    Write-Host "`nPlease accept the 'Allow USB debugging' prompt on your Android device!" -ForegroundColor Yellow
    exit 1
}
if (-not ($devicesOut -match "\tdevice")) {
    Write-Host "`nNo authorized Android device found." -ForegroundColor Red
    exit 1
}

Write-Host "`n[2/5] Installing oziDesk APK..." -ForegroundColor Cyan
& $adb install -r -g $apk

Write-Host "`n[3/5] Enabling Accessibility, Battery exemption, MediaProjection & PC Keyboard IME..." -ForegroundColor Cyan
$existing = (& $adb shell settings get secure enabled_accessibility_services).Trim()
$svcName = "com.ozidesk.agent/com.ozidesk.agent.RemoteControlService"
if ($existing -eq "null" -or [string]::IsNullOrWhiteSpace($existing)) {
    & $adb shell settings put secure enabled_accessibility_services $svcName
} elseif ($existing -notlike "*$svcName*") {
    & $adb shell settings put secure enabled_accessibility_services "$existing`:$svcName"
}
& $adb shell settings put secure accessibility_enabled 1

# Whitelist battery optimization
& $adb shell dumpsys deviceidle whitelist +com.ozidesk.agent | Out-Null

# Allow PROJECT_MEDIA for smooth screen capture
& $adb shell appops set com.ozidesk.agent PROJECT_MEDIA allow 2>$null

# Enable and select oziDesk PC Keyboard (IME) for Termux, terminals, games & all apps
& $adb shell ime enable com.ozidesk.agent/.OziDeskImeService 2>$null | Out-Null
& $adb shell ime set com.ozidesk.agent/.OziDeskImeService 2>$null | Out-Null

if ($UseAdbReverse) {
    Write-Host "`n[4/5] Configuring ADB reverse tcp:8787 -> tcp:8787..." -ForegroundColor Cyan
    & $adb reverse tcp:8787 tcp:8787
    if ([string]::IsNullOrWhiteSpace($ServerUrl)) {
        $ServerUrl = "ws://127.0.0.1:8787"
    }
}

Write-Host "`n[5/5] Launching oziDesk..." -ForegroundColor Cyan
if (-not [string]::IsNullOrWhiteSpace($ServerUrl)) {
    & $adb shell am start -n com.ozidesk.agent/.MainActivity --es server_url "$ServerUrl"
} else {
    & $adb shell am start -n com.ozidesk.agent/.MainActivity
}

Write-Host "`nSetup complete! Tap 'Start Automatic Remote Access' once on your Android device." -ForegroundColor Green
