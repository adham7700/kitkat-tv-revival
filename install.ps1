<#
.SYNOPSIS
    Interactive builder & ADB installer for the KitKat TV Revival Suite.
.DESCRIPTION
    Checks for adb and Java, connects to an Android TV/box over USB or Wi-Fi (IP:5555),
    lets you pick which standalone module(s) to build with Gradle, and installs them
    via adb (automatically adding --bypass-low-target-sdk-block on Android 14+ / API 34+).
#>

$ErrorActionPreference = 'Stop'
$RepoRoot = Split-Path -Parent $MyInvocation.MyCommand.Path

Write-Host ''
Write-Host '=== KitKat TV Revival Suite - Interactive Installer ===' -ForegroundColor Cyan
Write-Host ''

# 1. Check prerequisites
if (-not (Get-Command 'adb' -ErrorAction SilentlyContinue)) {
    Write-Host '[ERROR] adb was not found on PATH.' -ForegroundColor Red
    Write-Host 'Install Android Platform Tools and add the folder containing adb.exe to your PATH.'
    exit 1
}

if (-not (Get-Command 'java' -ErrorAction SilentlyContinue)) {
    Write-Host '[ERROR] java was not found on PATH.' -ForegroundColor Red
    Write-Host 'Install JDK 8+ (or set JAVA_HOME and add bin\ to PATH) before building with Gradle.'
    exit 1
}

# 2. Prompt for ADB target
Write-Host 'Enter your TV ADB target:'
Write-Host '  - Network (Wi-Fi/LAN): e.g. 192.168.1.50:5555 (or just 192.168.1.50)'
Write-Host '  - USB: leave blank to use the connected USB device'
$rawTarget = (Read-Host 'ADB target').Trim()

$adbTarget = $null
if ([string]::IsNullOrWhiteSpace($rawTarget)) {
    $usbDevices = @(adb devices | Select-String -Pattern '^(\S+)\s+device$' | ForEach-Object { $_.Matches[0].Groups[1].Value })
    if ($usbDevices.Count -eq 0) {
        Write-Host '[ERROR] No authorized ADB device found over USB.' -ForegroundColor Red
        Write-Host 'Enable USB debugging on your TV/box, accept the prompt, or enter its IP:5555.'
        exit 1
    }
    $adbTarget = $usbDevices[0]
    Write-Host "Using connected device: $adbTarget" -ForegroundColor Green
} else {
    $adbTarget = if ($rawTarget -match ':\d+$') { $rawTarget } else { "${rawTarget}:5555" }
    Write-Host "Connecting to $adbTarget ..." -ForegroundColor Yellow
    $connectOut = adb connect $adbTarget
    Write-Host $connectOut
    $state = (adb -s $adbTarget get-state 2>$null)
    if ($LASTEXITCODE -ne 0 -or $state -notmatch 'device') {
        Write-Host "[ERROR] Could not verify active ADB connection to $adbTarget." -ForegroundColor Red
        exit 1
    }
}

# 3. Detect Android API level
$sdkRaw = (adb -s $adbTarget shell getprop ro.build.version.sdk 2>$null) -join ''
$sdkInt = 0
[void][int]::TryParse($sdkRaw.Trim(), [ref]$sdkInt)
$releaseRaw = ((adb -s $adbTarget shell getprop ro.build.version.release 2>$null) -join '').Trim()

if ($sdkInt -gt 0) {
    Write-Host "Connected device: Android $releaseRaw (API $sdkInt)" -ForegroundColor Green
} else {
    Write-Host 'Connected device: (could not read API level, proceeding with standard install flags)' -ForegroundColor Yellow
}

$installFlags = @('-r')
if ($sdkInt -ge 34) {
    Write-Host 'Android 14+ detected: automatically adding --bypass-low-target-sdk-block' -ForegroundColor Yellow
    $installFlags += '--bypass-low-target-sdk-block'
}

# 4. Module menu
Write-Host ''
Write-Host 'Select module(s) to build and install:'
Write-Host '  [1] TV Launcher UI (jac_smart_hub)'
Write-Host '  [2] Lite Browser & Video Player (jac_lite_browser)'
Write-Host '  [3] Cast / DLNA / Miracast Receiver (jac_cast)'
Write-Host '  [4] Install All Three'
Write-Host ''
$choice = (Read-Host 'Choice [1-4]').Trim()

$modules = switch ($choice) {
    '1' { @('jac_smart_hub') }
    '2' { @('jac_lite_browser') }
    '3' { @('jac_cast') }
    '4' { @('jac_smart_hub', 'jac_lite_browser', 'jac_cast') }
    default {
        Write-Host "[ERROR] Invalid choice: '$choice'. Please run again and enter 1, 2, 3, or 4." -ForegroundColor Red
        exit 1
    }
}

# 5. Build and install selected module(s)
foreach ($mod in $modules) {
    $modDir = Join-Path $RepoRoot $mod
    $gradlew = Join-Path $modDir 'gradlew.bat'
    if (-not (Test-Path $gradlew)) {
        Write-Host "[ERROR] Gradle wrapper not found: $gradlew" -ForegroundColor Red
        exit 1
    }

    Write-Host ''
    Write-Host "=== Building $mod ===" -ForegroundColor Cyan
    Push-Location $modDir
    try {
        & .\gradlew.bat assembleDebug
        if ($LASTEXITCODE -ne 0) {
            throw "Gradle build failed for $mod (exit code $LASTEXITCODE)."
        }
    } finally {
        Pop-Location
    }

    $apk = Join-Path $modDir 'app\build\outputs\apk\debug\app-debug.apk'
    if (-not (Test-Path $apk)) {
        Write-Host "[ERROR] Expected APK not found: $apk" -ForegroundColor Red
        exit 1
    }

    Write-Host "=== Installing $mod to $adbTarget ===" -ForegroundColor Cyan
    $adbArgs = @('-s', $adbTarget, 'install') + $installFlags + @($apk)
    & adb @adbArgs
    if ($LASTEXITCODE -ne 0) {
        Write-Host "[ERROR] adb install failed for $mod (exit code $LASTEXITCODE)." -ForegroundColor Red
        exit 1
    }
    Write-Host "[OK] $mod installed successfully." -ForegroundColor Green
}

Write-Host ''
Write-Host 'Done! All selected module(s) have been built and installed.' -ForegroundColor Green
