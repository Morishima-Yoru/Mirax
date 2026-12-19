#requires -Version 7.5
<#
.SYNOPSIS
    Single unattended host entry for the assigned Windows host and device.
.DESCRIPTION
    Starts with host reset and preflight, then clean-installs the candidate APKs, seeds the
    selected preference profile, launches the receiver, starts the adb-shell helper and starts
    advertising. It invokes Invoke-Retained.ps1 with deferred sealing for the retained
    projection legs, records its exit status, then stops advertising, stops the helper, stops
    the receiver, uninstalls the exact Mirax packages and resets the host again. Finally it
    writes run-actions.json, seals the entire run evidence into manifest.json, and recomputes
    the aggregate verdict with the standalone offline verifier.
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidatePattern('^[A-Za-z0-9]+$')][string]$Serial,
    [Parameter(Mandatory)][string]$SinkName,
    [Parameter(Mandatory)][string]$SourceHost,
    [Parameter(Mandatory)][ValidatePattern('^[0-9a-f]{40}$')][string]$ExpectedTree,
    [Parameter(Mandatory)][string]$ArtifactManifest,
    [Parameter(Mandatory)][string]$RunDir,
    [switch]$CustomMode,
    [switch]$AudioProbe,
    [switch]$InspectInput,
    [switch]$ObserveGroup,
    [switch]$ObserveOverlay
)
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $false
[Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
if (!$IsWindows -or $SourceHost -cne [Environment]::MachineName) { throw 'Wrong Windows host' }
if ($InspectInput -and ($CustomMode -or $AudioProbe)) { throw 'InspectInput requires the standard profile without audio' }
if ($ObserveGroup -and $InspectInput) { throw 'ObserveGroup cannot be combined with InspectInput' }
if ($ObserveOverlay -and ($CustomMode -or $InspectInput -or $AudioProbe -or $ObserveGroup)) {
    throw 'ObserveOverlay requires the standard profile alone'
}
. "$PSScriptRoot/HostPreflight.ps1"
. "$PSScriptRoot/HostReset.ps1"
. "$PSScriptRoot/HostPipeline.ps1"
. "$PSScriptRoot/Evidence.ps1"
$root = (Resolve-Path "$PSScriptRoot/../..").Path
$dest = (New-Item -ItemType Directory -Path $RunDir).FullName
$resetLedger = "$dest/host-reset.jsonl"
$installAttempted = $false
$installResult = $null
$prefsProfile = $null
$receiver = $null
$helperAttempted = $false
$helperStarted = $false
$helperStartExit = $null
$helperStopExit = $null
$advertiseAttempted = $false
$advertiseStartExit = $null
$advertiseStopExit = $null
$retainedExit = $null
$cleanupErrors = [Collections.Generic.List[string]]::new()
$receiverStopped = $false
$packagesRemoved = [string[]]@()
$hostReset = $false
$hostFailure = $null
$sealFailure = $null

function Add-HostCleanupFailure([string]$Message) {
    $cleanupErrors.Add($Message)
    Write-Warning $Message
}

try {
    try {
        try {
            $null = Invoke-MiraxHostReset -SourceHost $SourceHost -LedgerPath $resetLedger
            $null = Assert-MiraxHostPreflight -State (Get-MiraxHostPreflightState) -ExpectedHost $SourceHost -ArtifactDir $dest -Root $root
            $null = Assert-MiraxPhonePreflight -Serial $Serial -ArtifactDir $dest
            $installAttempted = $true
            $installResult = Ensure-MiraxCandidateInstalled -Root $root -Serial $Serial
            $prefsProfile = Set-MiraxCandidatePrefs -Root $root -Serial $Serial -CustomMode:$CustomMode
            $receiver = Start-MiraxReceiver -Serial $Serial -RunDir $dest
            [ordered]@{
                pid = $receiver.Pid
                serial = $receiver.Serial
                utc = $receiver.StartedUtc
            } | ConvertTo-Json -Depth 4 | Set-Content -LiteralPath "$dest/receiver.json" -Encoding utf8

            $helperScript = "$root/tools/adb-helper/mirax-adb-helper.ps1"
            $helperAttempted = $true
            $helperStaging = "$dest.adb-helper"
            $null = New-Item -ItemType Directory -Path $helperStaging -Force
            # cmd.exe waits only for the helper script; the detached adb shell process keeps the helper alive.
            # Live helper logs stay outside the hashed run tree until cleanup stops the helper and closes handles.
            & cmd.exe /d /c "pwsh -NoProfile -NonInteractive -File `"$helperScript`" -Action start -Serial $Serial -LogDir `"$helperStaging`" > `"$helperStaging/start.log`" 2>&1"
            $helperStartExit = $LASTEXITCODE
            if ($helperStartExit -ne 0) { throw "ADB helper start failed (exit $helperStartExit)" }
            $helperStarted = $true
            # First privileged probe can surface an out-of-scope root prompt; wait until Mirax is foreground again.
            $null = Wait-MiraxReceiverForeground -Serial $Serial -TimeoutSeconds 20

            $advertiseAttempted = $true
            & uv run --offline --no-project --python 3.14 --with uiautomator2==3.10.2 python "$root/tools/windows-e2e/sink_ui.py" $Serial $receiver.Pid $SinkName start > "$dest/advertise-start.log" 2>&1
            $advertiseStartExit = $LASTEXITCODE
            if ($advertiseStartExit -ne 0) { throw "Advertising start failed (exit $advertiseStartExit)" }
            $null = Assert-MiraxReceiverPid -Serial $Serial -ExpectedPid $receiver.Pid

            $options = @(
                if ($CustomMode) { '-CustomMode' }
                if ($AudioProbe) { '-AudioProbe' }
                if ($InspectInput) { '-InspectInput' }
                if ($ObserveGroup) { '-ObserveGroup' }
                if ($ObserveOverlay) { '-ObserveOverlay' }
            )
            pwsh -NoProfile -NonInteractive -STA -File "$PSScriptRoot/Invoke-Retained.ps1" -Serial $Serial -AppPid $receiver.Pid -SinkName $SinkName -SourceHost $SourceHost -ExpectedTree $ExpectedTree -ArtifactManifest $ArtifactManifest -RunDir $dest -DeferSeal @options
            $retainedExit = $LASTEXITCODE
            Set-Content -LiteralPath "$dest/retained.exit" -Value $retainedExit -Encoding utf8
            if ($retainedExit -ne 0) { throw "Retained run failed (exit $retainedExit)" }
        } catch {
            $hostFailure = $_.Exception.Message
            throw
        } finally {
            if ($advertiseAttempted -and $null -ne $receiver) {
                try {
                    & uv run --offline --no-project --python 3.14 --with uiautomator2==3.10.2 python "$root/tools/windows-e2e/sink_ui.py" $Serial $receiver.Pid $SinkName stop > "$dest/advertise-stop.log" 2>&1
                    $advertiseStopExit = $LASTEXITCODE
                    if ($advertiseStopExit -ne 0) {
                        Add-HostCleanupFailure "Advertising stop failed (exit $advertiseStopExit)"
                    }
                } catch {
                    Add-HostCleanupFailure "Advertising stop failed: $($_.Exception.Message)"
                }
            }
            if ($installAttempted) {
                if ($helperAttempted) {
                    try {
                        & cmd.exe /d /c "pwsh -NoProfile -NonInteractive -File `"$helperScript`" -Action stop -Serial $Serial -LogDir `"$helperStaging`" > `"$helperStaging/stop.log`" 2>&1"
                        $helperStopExit = $LASTEXITCODE
                        if ($helperStopExit -ne 0) {
                            Add-HostCleanupFailure "ADB helper stop failed (exit $helperStopExit)"
                        } else {
                            $helperStopped = $true
                        }
                    } catch {
                        Add-HostCleanupFailure "ADB helper stop failed: $($_.Exception.Message)"
                    }
                    if ($helperStopped -and (Test-Path -LiteralPath $helperStaging -PathType Container)) {
                        try {
                            $helperArchive = "$dest/adb-helper"
                            $null = New-Item -ItemType Directory -Path $helperArchive -Force
                            foreach ($helperFile in @(Get-ChildItem -LiteralPath $helperStaging -File)) {
                                Move-Item -LiteralPath $helperFile.FullName -Destination "$helperArchive/$($helperFile.Name)" -Force
                            }
                            Remove-Item -LiteralPath $helperStaging -Recurse -Force -ErrorAction SilentlyContinue
                        } catch {
                            Add-HostCleanupFailure "Helper log archive failed: $($_.Exception.Message)"
                        }
                    }
                }
                try {
                    Stop-MiraxReceiver -Serial $Serial
                    $receiverStopped = $true
                } catch {
                    Add-HostCleanupFailure "Receiver stop failed: $($_.Exception.Message)"
                }
                try {
                    $removed = @(Uninstall-MiraxPackages -Serial $Serial)
                    $packagesRemoved = [string[]]$removed
                } catch {
                    Add-HostCleanupFailure "Package uninstall failed: $($_.Exception.Message)"
                }
            } else {
                $receiverStopped = $true
            }
            try {
                $null = Invoke-MiraxHostReset -SourceHost $SourceHost -LedgerPath $resetLedger
                $hostReset = $true
            } catch {
                Add-HostCleanupFailure "Host reset failed: $($_.Exception.Message)"
            }
            $cleanupSummary = [ordered]@{
                receiverPid = if ($null -ne $receiver) { [int]$receiver.Pid } else { $null }
                helperAttempted = [bool]$helperAttempted
                helperStarted = [bool]$helperStarted
                helperStopped = [bool]$helperStopped
                advertiseStopExit = $advertiseStopExit
                receiverStopped = [bool]$receiverStopped
                packagesRemoved = [string[]]$packagesRemoved
                hostReset = [bool]$hostReset
                utc = [DateTimeOffset]::UtcNow.ToString('o')
            }
            try {
                $cleanupSummary | ConvertTo-Json -Depth 4 | Set-Content -LiteralPath "$dest/cleanup.json" -Encoding utf8
            } catch {
                Add-HostCleanupFailure "Failed to write cleanup.json: $($_.Exception.Message)"
            }
            $actions = [ordered]@{
                utc = [DateTimeOffset]::UtcNow.ToString('o')
                failure = if ($null -ne $hostFailure) { $hostFailure } else { $null }
                freshInstall = if ($null -ne $installResult) {
                    [ordered]@{ uninstalled = [string[]]$installResult.Uninstalled }
                } else { $null }
                prefsSeed = if ($null -ne $prefsProfile) {
                    [ordered]@{ relative = [string]$prefsProfile.Relative; sha256 = [string]$prefsProfile.Sha256 }
                } else { $null }
                helper = [ordered]@{
                    attempted = [bool]$helperAttempted
                    started = [bool]$helperStarted
                    startExit = $helperStartExit
                    stopExit = $helperStopExit
                    stopped = [bool]$helperStopped
                }
                receiver = if ($null -ne $receiver) {
                    [ordered]@{ pid = [int]$receiver.Pid; serial = [string]$receiver.Serial }
                } else { $null }
                advertise = [ordered]@{
                    attempted = [bool]$advertiseAttempted
                    startExit = $advertiseStartExit
                    stopExit = $advertiseStopExit
                }
                retained = [ordered]@{ exit = $retainedExit }
            }
            try {
                $actions | ConvertTo-Json -Depth 6 | Set-Content -LiteralPath "$dest/run-actions.json" -Encoding utf8
            } catch {
                Add-HostCleanupFailure "Failed to write run-actions.json: $($_.Exception.Message)"
            }
            if ($null -ne $hostFailure -or $cleanupErrors.Count -gt 0) {
                $message = if ($null -ne $hostFailure) { $hostFailure } else { "Cleanup failed: $($cleanupErrors -join '; ')" }
                try {
                    Set-Content -LiteralPath "$dest/host-error.log" -Value $message -Encoding utf8
                } catch {
                    Write-Warning "Failed to write host-error.log: $($_.Exception.Message)"
                }
            }
            if (Test-Path -LiteralPath "$dest/retained-pending.json" -PathType Leaf) {
                try {
                    $sealed = Seal-MiraxRunEvidence -Root $root -RunDir $dest -Kind 'windows-host-retained'
                    Write-Host "Sealed evidence manifest=$($sealed.Manifest) verdict=$($sealed.Verdict)"
                } catch {
                    $sealFailure = "Evidence sealing failed: $($_.Exception.Message)"
                    Add-HostCleanupFailure $sealFailure
                }
            }
        }
    } catch {
        if ($null -eq $hostFailure) { $hostFailure = $_.Exception.Message }
    }
} catch {
    if ($null -eq $hostFailure) { $hostFailure = $_.Exception.Message }
}
if ($cleanupErrors.Count -gt 0) {
    $message = if ($null -ne $hostFailure -and $hostFailure -notlike 'Cleanup failed:*') {
        "$hostFailure; Cleanup failed: $($cleanupErrors -join '; ')"
    } elseif ($null -ne $hostFailure) {
        $hostFailure
    } else {
        "Cleanup failed: $($cleanupErrors -join '; ')"
    }
    throw $message
}
if ($null -ne $hostFailure) { throw $hostFailure }
if ($null -ne $sealFailure) { throw $sealFailure }
