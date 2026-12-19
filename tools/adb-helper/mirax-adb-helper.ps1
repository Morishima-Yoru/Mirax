#Requires -Version 7.0
<#
.SYNOPSIS
Starts, stops, and verifies the Mirax shell-UID helper over adb for debug builds.

.DESCRIPTION
Starts the helper embedded in the installed Mirax APK as shell UID 2000,
captures the host adb session output, verifies the helper process UID, the
127.0.0.1:24638 wake listener and the app's observed owner, and prints the
relevant logcat tags. Stop the helper before replacing the APK and start it
again from the newly installed APK. Transport, owner priority and RootHelper
behavior are not changed by this script.
#>
[CmdletBinding()]
param(
    [Parameter(Position = 0)]
    [ValidateSet('start', 'stop', 'verify', 'restart', 'logs')]
    [string]$Action = 'verify',

    [string]$Serial = $env:ANDROID_SERIAL,

    [string]$LogDir
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'

$packageName = 'me.trinitrix.mirax'
$helperClass = 'me.trinitrix.mirax.helper.Helper'
$helperPortHex = '603E' # 24638 in /proc/net/tcp
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..' '..')).Path

function Resolve-AdbSerial {
    if (-not $Serial) {
        $devices = @(adb devices | Select-Object -Skip 1 | ForEach-Object {
                $parts = $_ -split "`t"
                if ($parts.Count -ge 2 -and $parts[1] -eq 'device') { $parts[0] }
            })
        if ($devices.Count -ne 1) {
            throw 'Pass -Serial <serial> (or set ANDROID_SERIAL); online devices: ' + ($devices -join ', ')
        }
        $script:Serial = $devices[0]
    }
    $state = (adb -s $Serial get-state 2>&1 | Out-String).Trim()
    if ($LASTEXITCODE -ne 0 -or $state -ne 'device') {
        throw "Device $Serial is not online: $state"
    }
}

function Resolve-LogDir {
    if (-not $LogDir) {
        $script:LogDir = Join-Path $repoRoot '.scratch' 'adb-helper' $Serial
    }
    New-Item -ItemType Directory -Path $script:LogDir -Force | Out-Null
}

function Invoke-Adb {
    param([string[]]$AdbArgs)
    $output = & adb -s $Serial @AdbArgs 2>&1
    $code = $LASTEXITCODE
    $lines = @($output | ForEach-Object { "$_" })
    return @{ Code = $code; Output = $lines }
}

function Get-InstalledApkPath {
    $result = Invoke-Adb @('shell', 'pm', 'path', $packageName)
    if ($result.Code -ne 0) { throw "pm path failed: $($result.Output -join ' ')" }
    $line = $result.Output | Where-Object { $_ -like 'package:*' } | Select-Object -First 1
    if (-not $line) { throw "$packageName is not installed on $Serial" }
    return ($line -replace '^package:', '').Trim()
}

function Get-HelperProcess {
    $result = Invoke-Adb @('shell', 'ps', '-A', '-o', 'USER,PID,NAME,ARGS')
    if ($result.Code -ne 0) { throw "ps failed: $($result.Output -join ' ')" }
    foreach ($line in $result.Output) {
        $trimmed = $line.Trim()
        if ($trimmed -notmatch [regex]::Escape($helperClass)) { continue }
        # Require the app_process NAME column so the `sh -c` wrapper is not reported.
        if ($trimmed -match '^(\S+)\s+(\d+)\s+app_process\S*\s+.*app_process') {
            return @{ User = $Matches[1]; HelperPid = [int]$Matches[2] }
        }
    }
    return $null
}

function Get-ProcessUid {
    param([int]$TargetPid)
    $result = Invoke-Adb @('shell', 'cat', "/proc/$TargetPid/status")
    if ($result.Code -ne 0) { return $null }
    foreach ($line in $result.Output) {
        if ($line -match '^Uid:\s+(\d+)') { return [int]$Matches[1] }
    }
    return $null
}

function Test-HelperPort {
    # Java binds the loopback listener as an IPv4-mapped IPv6 socket, so check both tables.
    $result = Invoke-Adb @('shell', 'cat', '/proc/net/tcp', '/proc/net/tcp6')
    if ($result.Code -ne 0) { return $false }
    foreach ($line in $result.Output) {
        if ($line -match "0100007F:$helperPortHex\s+\S+\s+0A\s") { return $true }
    }
    return $false
}

function Get-DeviceEpochMs {
    $result = Invoke-Adb @('shell', 'date', '+%s%3N')
    if ($result.Code -ne 0) { return 0L }
    $value = ($result.Output | Select-Object -First 1).Trim()
    $parsed = 0L
    if ([long]::TryParse($value, [ref]$parsed)) { return $parsed }
    return 0L
}

function Get-DebugStatusLine {
    $startMs = Get-DeviceEpochMs
    $broadcast = Invoke-Adb @(
        'shell', 'am', 'broadcast', '-p', $packageName,
        '-a', 'me.trinitrix.mirax.debug.COMMAND', '--es', 'command', 'status'
    )
    if ($broadcast.Code -ne 0) { return "status broadcast failed: $($broadcast.Output -join ' ')" }
    $deadline = (Get-Date).AddSeconds(5)
    do {
        Start-Sleep -Milliseconds 200
        $logs = Invoke-Adb @('logcat', '-d', '-v', 'epoch', '-s', 'MiraxDebugCmd:I')
        foreach ($line in $logs.Output) {
            if ($line -notmatch 'result command=status ') { continue }
            $match = [regex]::Match($line, '^\s*(\d+(?:\.\d+)?)\s')
            if (-not $match.Success) { continue }
            $lineMs = [long]([double]$match.Groups[1].Value * 1000.0)
            if ($startMs -eq 0L -or $lineMs -ge $startMs) { return $line.Trim() }
        }
    } while ((Get-Date) -lt $deadline)
    return 'status result line not found in MiraxDebugCmd logcat'
}

function Show-Logs {
    Write-Host '--- logcat helper/privilege/debug tags (last 120 lines) ---'
    $logs = Invoke-Adb @(
        'logcat', '-d',
        '-s', 'MiraxHelper:V', 'MiraxHelperAuth:V', 'MiraxHelperClient:V',
        'MiraxHelperRendezvous:V', 'MiraxPrivilege:V', 'MiraxRoot:V', 'MiraxDebugCmd:V'
    )
    $tail = @($logs.Output | Select-Object -Last 120)
    $logFile = Join-Path $LogDir 'helper-logcat.log'
    $timestamp = (Get-Date).ToString('o')
    Set-Content -Path $logFile -Value (@("--- $timestamp ---") + $tail)
    Write-Host "Captured logcat to $logFile"
    $tail | ForEach-Object { Write-Host $_ }
}

function Show-Status {
    $problem = $false
    try {
        $apk = Get-InstalledApkPath
        Write-Host "APK: $apk"
    } catch {
        Write-Host "APK: MISSING ($($_.Exception.Message))"
        $problem = $true
    }

    $process = Get-HelperProcess
    if ($process) {
        $uid = Get-ProcessUid -TargetPid $process.HelperPid
        Write-Host "Helper process: pid=$($process.HelperPid) user=$($process.User) uid=$uid"
        if ($uid -ne 2000) {
            Write-Host 'Expected shell UID 2000'
            $problem = $true
        }
    } else {
        Write-Host 'Helper process: absent'
        $problem = $true
    }

    $port = Test-HelperPort
    Write-Host "Wake listener 127.0.0.1:24638: $(if ($port) { 'LISTEN' } else { 'absent' })"
    if (-not $port) { $problem = $true }

    $status = Get-DebugStatusLine
    Write-Host "App status: $status"
    if ($status -notmatch 'owner=HELPER') { $problem = $true }
    return -not $problem
}

function Stop-HelperProcess {
    $process = Get-HelperProcess
    if ($process) {
        if ($process.User -ne 'shell') {
            throw "Refusing to stop non-shell helper pid=$($process.HelperPid) user=$($process.User)"
        }
        Write-Host "Stopping helper pid=$($process.HelperPid)"
        $kill = Invoke-Adb @('shell', 'kill', "$($process.HelperPid)")
        if ($kill.Code -ne 0) {
            $fallback = Invoke-Adb @('shell', 'pkill', '-f', $helperClass)
            if ($fallback.Code -ne 0) {
                throw "Failed to stop helper: $($kill.Output -join ' ') / $($fallback.Output -join ' ')"
            }
        }
        $deadline = (Get-Date).AddSeconds(5)
        while ((Get-Date) -lt $deadline) {
            if (-not (Get-HelperProcess)) { break }
            Start-Sleep -Milliseconds 150
        }
    } else {
        Write-Host 'No helper process to stop'
    }
    $pidFile = Join-Path $LogDir 'helper.pid'
    if (Test-Path $pidFile) {
        Remove-Item -Path $pidFile -Force -ErrorAction SilentlyContinue
    }
    if (Test-HelperPort) { throw 'Port 127.0.0.1:24638 is still listening after stop' }
    Write-Host 'Helper stopped; wake listener closed'
}

function Start-HelperProcess {
    if (Get-HelperProcess) { throw 'A helper process is already running; use -Action stop or restart first' }
    $apk = Get-InstalledApkPath
    $remote = "CLASSPATH=$apk app_process /system/bin $helperClass"
    $stdout = Join-Path $LogDir 'helper-stdout.log'
    $stderr = Join-Path $LogDir 'helper-stderr.log'
    Remove-Item -Path $stdout, $stderr -Force -ErrorAction SilentlyContinue
    $adbPath = (Get-Command adb).Source
    $argumentLine = "-s $Serial shell `"$remote`""
    $hostProcess = Start-Process -FilePath $adbPath -ArgumentList $argumentLine `
        -RedirectStandardOutput $stdout -RedirectStandardError $stderr -WindowStyle Hidden -PassThru
    Set-Content -Path (Join-Path $LogDir 'helper.pid') -Value $hostProcess.Id

    $deadline = (Get-Date).AddSeconds(8)
    $ready = $false
    while ((Get-Date) -lt $deadline) {
        $process = Get-HelperProcess
        if ($process -and (Test-HelperPort)) {
            $ready = $true
            break
        }
        Start-Sleep -Milliseconds 250
    }
    if (-not $ready) {
        Write-Host "Helper did not become ready; host log: $stdout / $stderr"
        Show-Logs
        throw 'Helper start timed out'
    }
    Write-Host "Started helper from $apk (host adb pid=$($hostProcess.Id))"
}

if ($Action -in @('verify', 'logs', 'start', 'stop', 'restart')) {
    Resolve-AdbSerial
    Resolve-LogDir
}

switch ($Action) {
    'start' {
        Start-HelperProcess
        if (-not (Show-Status)) { throw 'Helper verification failed after start' }
        Show-Logs
    }
    'stop' {
        Stop-HelperProcess
    }
    'verify' {
        if (-not (Show-Status)) {
            Show-Logs
            throw 'Helper verification failed'
        }
    }
    'restart' {
        Stop-HelperProcess
        Start-Sleep -Milliseconds 500
        Start-HelperProcess
        if (-not (Show-Status)) { throw 'Helper verification failed after restart' }
        Show-Logs
    }
    'logs' {
        Show-Logs
    }
}
