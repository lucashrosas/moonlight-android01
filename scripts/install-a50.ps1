<#
.SYNOPSIS
  Build the Sunshine01 lab build of Moonlight and install it on the phone with adb.

.DESCRIPTION
  One command for each new test build:
    1. Builds app-nonRoot-debug.apk with Gradle (package com.limelight.debug, shown as
       "Moonlight S01 (Debug)"). It installs next to the store Moonlight.
    2. Finds the phone over USB or Wi-Fi (wireless debugging) and checks it is authorized.
    3. Installs with "adb install -r", which keeps the app data, so the pairing with the
       PC and the settings stay from one build to the next.
    4. Keeps a copy of every APK and a detailed log in the work folder.

  The same APK must always be signed with the same key. Builds from the same Windows user
  use %USERPROFILE%\.android\debug.keystore automatically; see lab-signing.properties in
  the docs to use a fixed key from any computer.

.PARAMETER Mode
  Usb (default) or Wifi. Wifi needs -Device ip:port from the phone's Wireless debugging screen.

.PARAMETER Pair
  ip:port from "Pair device with pairing code" on the phone. Run once per phone (Wifi mode);
  adb asks for the six-digit code.

.EXAMPLE
  .\scripts\install-a50.ps1                                   # build and install over USB
.EXAMPLE
  .\scripts\install-a50.ps1 -Mode Wifi -Pair 192.168.1.50:37123 -Device 192.168.1.50:41234
.EXAMPLE
  .\scripts\install-a50.ps1 -Mode Wifi -Device 192.168.1.50:41234 -Launch
.EXAMPLE
  .\scripts\install-a50.ps1 -SkipBuild -PullLogs              # only copy the phone's latency logs to the PC
#>
[CmdletBinding()]
param(
  [ValidateSet("Usb", "Wifi")] [string]$Mode = "Usb",
  [string]$Device,
  [string]$Pair,
  [switch]$SkipBuild,
  [switch]$Clean,
  [switch]$Launch,
  [switch]$PullLogs,
  [switch]$Logcat,
  [switch]$UninstallOnSignatureMismatch,
  [string]$WorkDir = "C:\AI Environment\Moonlight01"
)

$ErrorActionPreference = "Stop"
$PackageName = "com.limelight.debug"
$RepoDir = Split-Path -Parent $PSScriptRoot
$stamp = Get-Date -Format "yyyyMMdd-HHmmss"
$logDir = Join-Path $WorkDir "logs"
$apkDir = Join-Path $WorkDir "apk"
New-Item -ItemType Directory -Force -Path $logDir, $apkDir | Out-Null
$logFile = Join-Path $logDir "install_$stamp.log"

function Write-Step([string]$message, [string]$level = "INFO") {
  $line = "{0} [{1}] {2}" -f (Get-Date -Format "HH:mm:ss.fff"), $level, $message
  $color = switch ($level) { "ERROR" { "Red" } "WARN" { "Yellow" } "OK" { "Green" } default { "Gray" } }
  Write-Host $line -ForegroundColor $color
  Add-Content -Path $logFile -Value $line
}

function Fail([string]$message, [string]$hint) {
  Write-Step $message "ERROR"
  if ($hint) { Write-Step "What to do: $hint" "ERROR" }
  Write-Step "Full log: $logFile" "ERROR"
  exit 1
}

function Invoke-Logged([string]$exe, [string[]]$arguments) {
  Write-Step ("> {0} {1}" -f $exe, ($arguments -join " "))
  $output = & $exe @arguments 2>&1 | ForEach-Object { "$_" }
  $code = $LASTEXITCODE
  foreach ($l in $output) { Add-Content -Path $logFile -Value "    $l" }
  return [pscustomobject]@{ Code = $code; Output = ($output -join "`n") }
}

function Find-Adb {
  $candidates = @()
  if ($env:ANDROID_HOME) { $candidates += Join-Path $env:ANDROID_HOME "platform-tools\adb.exe" }
  if ($env:ANDROID_SDK_ROOT) { $candidates += Join-Path $env:ANDROID_SDK_ROOT "platform-tools\adb.exe" }
  $candidates += Join-Path $env:LOCALAPPDATA "Android\Sdk\platform-tools\adb.exe"
  foreach ($c in $candidates) { if (Test-Path -LiteralPath $c) { return $c } }
  $onPath = Get-Command adb -ErrorAction SilentlyContinue
  if ($onPath) { return $onPath.Source }
  return $null
}

Write-Step "Sunshine01 Moonlight lab install, log: $logFile"
Write-Step "Repo: $RepoDir"

$adb = Find-Adb
if (-not $adb) {
  Fail "adb.exe not found." "Install Android SDK Platform-Tools (Android Studio > SDK Manager, or the platform-tools zip) and set ANDROID_HOME, then open a new PowerShell."
}
Write-Step "adb: $adb"
$ver = Invoke-Logged $adb @("version")
Write-Step (($ver.Output -split "`n")[0])

# 1. Build
$apk = $null
if (-not $SkipBuild) {
  $java = Get-Command java -ErrorAction SilentlyContinue
  if (-not $env:JAVA_HOME -and -not $java) {
    Fail "Java not found." "Install JDK 17 or newer (Android Studio ships one in 'Android Studio\jbr') and set JAVA_HOME."
  }
  if (-not (Test-Path (Join-Path $RepoDir "local.properties")) -and -not $env:ANDROID_HOME) {
    Fail "Gradle can't find the Android SDK." "Set ANDROID_HOME to the SDK folder (usually %LOCALAPPDATA%\Android\Sdk) or open the project once in Android Studio."
  }
  if (-not (Test-Path (Join-Path $RepoDir "app\src\main\jni\moonlight-core\moonlight-common-c\src\Limelight.h"))) {
    Fail "The moonlight-common-c submodule is missing." "Run: git submodule update --init --recursive"
  }
  $gradlew = Join-Path $RepoDir "gradlew.bat"
  $tasks = @()
  if ($Clean) { $tasks += "clean" }
  $tasks += ":app:assembleNonRootDebug"
  $buildLog = Join-Path $logDir "gradle_$stamp.log"
  Write-Step "Building ($($tasks -join ' ')); Gradle output goes to $buildLog. The first build downloads the NDK libraries and takes a while."
  Push-Location $RepoDir
  try {
    & $gradlew @tasks "--console=plain" 2>&1 | Tee-Object -FilePath $buildLog | ForEach-Object {
      if ($_ -match "FAILED|error:|BUILD SUCCESSFUL|BUILD FAILED|> Task :app:(assemble|package|buildNdk)") { Write-Host "    $_" }
    }
    $gradleCode = $LASTEXITCODE
  } finally { Pop-Location }
  if ($gradleCode -ne 0) {
    Fail "Gradle build failed (exit $gradleCode)." "Read the first 'error:' or 'What went wrong' in $buildLog."
  }
  $built = Join-Path $RepoDir "app\build\outputs\apk\nonRoot\debug\app-nonRoot-debug.apk"
  if (-not (Test-Path -LiteralPath $built)) { Fail "Build finished but $built is missing." "Check $buildLog." }
  $sha = (git -C $RepoDir rev-parse --short HEAD 2>$null)
  if (-not $sha) { $sha = "nogit" }
  $dirty = if (git -C $RepoDir status --porcelain 2>$null) { "-dirty" } else { "" }
  $apk = Join-Path $apkDir ("Moonlight-S01_{0}_{1}{2}.apk" -f $stamp, $sha, $dirty)
  Copy-Item -LiteralPath $built -Destination $apk
  Write-Step ("Built {0} ({1:N1} MB)" -f $apk, ((Get-Item $apk).Length / 1MB)) "OK"
} elseif (-not $PullLogs -and -not $Logcat) {
  $apk = Get-ChildItem -LiteralPath $apkDir -Filter "Moonlight-S01_*.apk" | Sort-Object LastWriteTime -Descending | Select-Object -First 1 -ExpandProperty FullName
  if (-not $apk) { Fail "No APK in $apkDir and -SkipBuild was given." "Run once without -SkipBuild." }
  Write-Step "Using the newest APK: $apk"
}

# 2. Device
if ($Mode -eq "Wifi") {
  if ($Pair) {
    Write-Step "Pairing with $Pair. Type the six-digit code shown on the phone when adb asks."
    & $adb pair $Pair
    if ($LASTEXITCODE -ne 0) { Fail "adb pair failed." "On the phone: Developer options > Wireless debugging > Pair device with pairing code, then use the IP:port and code from that dialog (the port changes each time)." }
  }
  if (-not $Device) { Fail "Wifi mode needs -Device ip:port." "Use the IP address & Port shown at the top of Wireless debugging (not the pairing port)." }
  $conn = Invoke-Logged $adb @("connect", $Device)
  Write-Step $conn.Output
  if ($conn.Output -notmatch "connected to") {
    Fail "Could not connect to $Device." "Check that the phone and the PC are on the same network, Wireless debugging is on, and the port is the current one (it changes when Wireless debugging is turned off and on)."
  }
}

$devices = Invoke-Logged $adb @("devices", "-l")
$lines = $devices.Output -split "`n" | Where-Object { $_ -match "^\S+\s+(device|unauthorized|offline|no permissions)" }
if ($Device) { $lines = $lines | Where-Object { $_ -like "$Device*" } }
elseif ($Mode -eq "Usb") { $lines = $lines | Where-Object { $_ -notmatch "^\S+:\d+\s" -and $_ -notmatch "_adb-tls-connect" } }
if (-not $lines) {
  if ($Mode -eq "Usb") {
    Fail "No phone found over USB." "Connect the A50 with a data USB cable, turn on Developer options > USB debugging, and accept the 'Allow USB debugging' prompt. If the GameSir G8 is using the USB-C port, use -Mode Wifi."
  }
  Fail "The phone at $Device is not in 'adb devices'." "Run adb connect again, or pair again with -Pair."
}
if (@($lines).Count -gt 1 -and -not $Device) {
  Fail "More than one device is connected: $(@($lines) -join '; ')" "Pass -Device with the serial or ip:port to use."
}
$line = @($lines)[0]
$serial = ($line -split "\s+")[0]
$state = ($line -split "\s+")[1]
if ($state -eq "unauthorized") {
  Fail "The phone $serial has not authorized this PC." "Unlock the phone and tap Allow on 'Allow USB debugging?' (tick 'Always allow from this computer'). If no prompt shows, revoke USB debugging authorizations in Developer options and reconnect."
}
if ($state -ne "device") { Fail "The phone $serial is '$state'." "Reconnect the cable or run adb kill-server and try again." }
$model = (Invoke-Logged $adb @("-s", $serial, "shell", "getprop", "ro.product.model")).Output.Trim()
$android = (Invoke-Logged $adb @("-s", $serial, "shell", "getprop", "ro.build.version.release")).Output.Trim()
Write-Step "Phone: $serial ($model, Android $android)" "OK"

# 3. Install
if ($apk) {
  Write-Step "Installing $apk with adb install -r (keeps the pairing and settings)"
  $inst = Invoke-Logged $adb @("-s", $serial, "install", "-r", $apk)
  Write-Step $inst.Output
  if ($inst.Output -match "INSTALL_FAILED_UPDATE_INCOMPATIBLE|signatures do not match") {
    if ($UninstallOnSignatureMismatch) {
      Write-Step "Signature differs from the installed build; uninstalling $PackageName (its pairing and settings are lost, pair once more)." "WARN"
      Invoke-Logged $adb @("-s", $serial, "uninstall", $PackageName) | Out-Null
      $inst = Invoke-Logged $adb @("-s", $serial, "install", $apk)
      Write-Step $inst.Output
    } else {
      Fail "The installed $PackageName was signed with another key." "Build with the same key as before (same Windows user, or lab-signing.properties). To replace it anyway, run again with -UninstallOnSignatureMismatch (you'll pair once more)."
    }
  }
  if ($inst.Output -match "INSTALL_FAILED_USER_RESTRICTED") {
    Fail "The phone refused the install." "Watch the phone screen and allow the install; on Samsung also check Developer options > Install via USB / Auto Blocker is off."
  }
  if ($inst.Output -match "INSTALL_FAILED_INSUFFICIENT_STORAGE") { Fail "Not enough free space on the phone." "Free some space and try again." }
  if ($inst.Output -notmatch "Success") { Fail "adb install did not report Success." "See the adb output above." }
  $installed = (Invoke-Logged $adb @("-s", $serial, "shell", "dumpsys", "package", $PackageName)).Output
  $versionLine = ($installed -split "`n" | Where-Object { $_ -match "versionName|lastUpdateTime" }) -join "; "
  Write-Step "Installed $PackageName ($($versionLine.Trim()))" "OK"
}

if ($Launch) {
  Write-Step "Opening Moonlight S01 on the phone"
  Invoke-Logged $adb @("-s", $serial, "shell", "monkey", "-p", $PackageName, "-c", "android.intent.category.LAUNCHER", "1") | Out-Null
}

# 4. Logs
if ($PullLogs) {
  $dest = Join-Path $WorkDir "latency_logs"
  New-Item -ItemType Directory -Force -Path $dest | Out-Null
  $remote = "/sdcard/Android/data/$PackageName/files/latency_logs"
  Write-Step "Copying $remote to $dest"
  $pull = Invoke-Logged $adb @("-s", $serial, "pull", $remote, $dest)
  Write-Step $pull.Output
  if ($pull.Code -ne 0) { Fail "adb pull failed." "Stream at least once with 'Sunshine01: write latency logs' turned on in Moonlight S01 settings." }
  Write-Step "Client logs are in $dest\latency_logs" "OK"
}
if ($Logcat) {
  $logcatFile = Join-Path $logDir "logcat_$stamp.txt"
  Write-Step "Saving the phone's log (last run) to $logcatFile"
  & $adb -s $serial logcat -d -v time 2>&1 | Out-File -FilePath $logcatFile -Encoding utf8
  Select-String -Path $logcatFile -Pattern "Latency log|Sunshine01" | Select-Object -Last 15 | ForEach-Object { Write-Host "    $($_.Line)" }
}

Write-Step "Done." "OK"
