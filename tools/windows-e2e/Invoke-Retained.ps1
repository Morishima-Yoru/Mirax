#requires -Version 7.5
<#
.SYNOPSIS
    Run a retained-pair projection against one prepared, advertising debug sink.
.DESCRIPTION
    Use the exclusive authorized console. The operator owns installation, radio and final removal.
    Never start the next leg without an attributable requested stop. A later PLAY establishes readiness.
    Use standard.xml by default, or custom.xml with -CustomMode for 1536x960@30 plus a 720p fallback.
    -AudioProbe opts the first leg into a short two-tone fixture on its verified Wi-Fi Direct endpoint.
    -InspectInput checks Windows consent and digitizer mappings on the standard first leg, without sending contacts.
    -ObserveGroup compares the first PLAY with saved client groups on an initially empty app history.
    -ObserveOverlay captures the panel and visible debug statistics on the final standard projection.
    -CheckReceiver replaces -AppPid for the cold lease check. Alone it never opens an activity or Cast.
    -PrepareDashboard supplies a trusted operator block to check broadcast start and stop without Cast.
#>
[CmdletBinding(DefaultParameterSetName='Projection')]
param(
    [Parameter(Mandatory)][ValidatePattern('^[A-Za-z0-9]+$')][string]$Serial,
    [Parameter(Mandatory)][string]$SinkName,
    [Parameter(Mandatory,ParameterSetName='Projection')][int]$AppPid,
    [Parameter(Mandatory,ParameterSetName='Cold')][switch]$CheckReceiver,
    [Parameter(ParameterSetName='Cold')][ValidateNotNull()][scriptblock]$PrepareDashboard,
    [Parameter(Mandatory)][string]$SourceHost,
    [Parameter(Mandatory)][ValidatePattern('^[0-9a-f]{40}$')][string]$ExpectedTree,
    [Parameter(Mandatory)][string]$ArtifactManifest,
    [Parameter(ParameterSetName='Projection')][switch]$AudioProbe,
    [Parameter(ParameterSetName='Projection')][switch]$CustomMode,
    [Parameter(ParameterSetName='Projection')][switch]$InspectInput,
    [Parameter(ParameterSetName='Projection')][switch]$ObserveGroup,
    [Parameter(ParameterSetName='Projection')][switch]$ObserveOverlay,
    [Parameter(ParameterSetName='Projection')][switch]$DeferSeal,
    [Parameter(Mandatory)][string]$RunDir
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
. "$PSScriptRoot/Candidate.ps1"
. "$PSScriptRoot/Retained.ps1"
. "$PSScriptRoot/Receipt.ps1"
. "$PSScriptRoot/Evidence.ps1"
. "$PSScriptRoot/Measure-Link.ps1"
. "$PSScriptRoot/Measure-Picture.ps1"
$root = (Resolve-Path "$PSScriptRoot/../..").Path
$dest = if (Test-Path -LiteralPath $RunDir -PathType Container) {
    (Resolve-Path -LiteralPath $RunDir).Path
} else {
    (New-Item -ItemType Directory -Path $RunDir).FullName
}
$manifest = "$dest/artifacts.sha256"
Copy-Item -LiteralPath $ArtifactManifest -Destination $manifest -ErrorAction Stop
$identity = @{Root=$root;Serial=$Serial;SinkName=$SinkName;ExpectedTree=$ExpectedTree;ArtifactManifest=$manifest}
if ($PSCmdlet.ParameterSetName -ceq 'Cold') {
    if (!$CheckReceiver) { throw 'Cold receiver check not requested' }
    . "$PSScriptRoot/ReceiverLease.ps1"
    if ($PrepareDashboard) {
        . "$PSScriptRoot/RotationOwner.ps1"
        . "$PSScriptRoot/InputObserver.ps1"
        . "$PSScriptRoot/Overlay.ps1"
        . "$PSScriptRoot/ReceiverDashboard.ps1"
    }
    Invoke-MiraxReceiverCheck $identity $dest $PrepareDashboard
    return
}
$identity.AppPid = $AppPid
$identity.CustomMode = $CustomMode
function Get-ProfileBinding {
    $result = Confirm-MiraxCandidate @identity
    $result.host = $SourceHost
    $result.profile = if ($CustomMode) { 'custom' } else { 'standard' }
    if ($InspectInput) { $result.inspectInput = $true }
    if ($InspectInput -or $ObserveOverlay) {
        $probe = 'tools/pointer-probe/MultiTouchProbe.cs'
        $hash = (Get-FileHash -LiteralPath "$root/$probe").Hash.ToLowerInvariant()
        if ($hash -cne '1fbe529b6c2288e0b1f105e8063dacdbf641b1f86c9fd6de78d25111d00da5f5') { throw 'Unexpected pointer observer' }
        $result.observerSha256[$probe] = $hash
    }
    return $result
}
$binding = Get-ProfileBinding
$binding | ConvertTo-Json -Depth 6 > "$dest/candidate.json"
$legs = [ordered]@{}
$previous = $null
$failure = $null
foreach ($name in 'panel','windows','readiness') {
    $endPath = if ($name -eq 'panel') { 'Panel' } else { 'Windows' }
    $dir = "$dest/$name"
    try {
        if ($legs.Count) {
            $current = Get-ProfileBinding
            if (($current | ConvertTo-Json -Depth 6) -cne ($binding | ConvertTo-Json -Depth 6)) { throw 'Candidate changed' }
        }
        $overlayLeg = $ObserveOverlay -and $name -eq 'readiness'
        $options = @(if ($overlayLeg) { '-ObserveOverlay' } elseif ($name -eq 'panel') {
            if ($AudioProbe) { '-AudioProbe' }
            if ($InspectInput) { '-InspectInput' }
            if ($ObserveGroup) { '-ObserveGroup' }
        })
        pwsh -NoProfile -NonInteractive -STA -File "$PSScriptRoot/Invoke-Leg.ps1" -Serial $Serial -SinkName $SinkName `
            -AppPid $AppPid -SourceHost $SourceHost -EndPath $endPath -RunDir $dir @options > "$dest/$name.log" 2>&1
        $rc = $LASTEXITCODE
        $rc > "$dest/$name.exit"
        if ($rc -ne 0 -and (Test-Path -LiteralPath "$dir/discovery.json" -PathType Leaf)) {
            # No Cast row was invoked. Keep the attempt nonce, not a fabricated RTSP session.
            $legs[$name] = @{DiscoveryNonce=(Get-Content -LiteralPath "$dir/nonce.txt" -Raw).Trim();Exit=$rc}
            throw 'Discovery stopped before dispatch; no further legs'
        }
        $trace = Read-MiraxTrace $dir
        $run = Get-MiraxMedia $trace -CustomMode:$CustomMode
        $run.dropObserved = $false
        $run.unexpectedDrop = $false
        $legs[$name] = @{Trace=$trace;Run=$run;Exit=$rc}
        if ($trace.play.state -cne 'PLAYING' -or $trace.play.bootNs -le 0) { throw 'Missing playback start' }
        if ($previous) { Confirm-MiraxNextPlay $previous $trace }
        $end = $null
        try {
            if (!$trace.end) { throw 'Missing playback end' }
            $end = Get-MiraxEnd $dir $trace $AppPid
            $run.unexpectedDrop = $end.Order -eq 'Before'
            $run.dropObserved = $run.unexpectedDrop -or ($rc -eq 0 -and $end.ProjectionStopped -eq $true)
            $end | ConvertTo-Json > "$dir/retirement.json"
        } finally {
            if (Test-Path -LiteralPath "$dir/end-attempt.txt") {
                $legs[$name].End = Set-MiraxEnd $run $endPath $end
            }
            if (Test-Path -LiteralPath "$dir/captures.jsonl") {
                $frame = Measure-MiraxCaptures $dir $trace.nonce -OverlaySafe:$overlayLeg
                $run.markerAdvanced = $frame.Advanced
                $run.cornersIntact = $frame.CornersIntact
            }
            if ($overlayLeg -and $rc -eq 0 -and !(Test-Path -LiteralPath "$dir/overlay-error.log")) {
                try {
                    $observation = Get-MiraxOverlayObservation $dir $trace $binding
                    if (!$observation) { throw 'Missing overlay observation' }
                    $observation | ConvertTo-Json -Depth 4 | Out-File -NoClobber "$dir/overlay.json"
                } catch {
                    "Incomplete overlay measurement: $($_.Exception.GetType().Name)" > "$dir/overlay-error.log"
                }
            }
            if ('-AudioProbe' -cin $options -and (Test-Path -LiteralPath "$dir/audio.json")) {
                try {
                    $stimulus = Get-Content -LiteralPath "$dir/audio.json" -Raw | ConvertFrom-Json -DateKind String
                    $run.audioSequence = Get-MiraxAudioSequence $trace $stimulus @(Read-MiraxRows "$dir/clock.jsonl")
                } catch {
                    Write-Warning "Incomplete audio observations: $($_.Exception.GetType().Name)"
                    $run.audioSequence = $null
                }
            }
        }
        if ($run.unexpectedDrop) { throw 'GLOBAL FAIL: projection ended before the requested action' }
        if ($rc -ne 0 -or !$end.ProjectionStopped) { throw 'Stop not attributable; no further dispatch' }
        $previous = $legs[$name]
        "$name session=$($trace.sessionId) observed-return; input retirement=$($end.InputStopped)"
    } catch {
        $failure = $_
        $_ | Out-String > "$dest/hold.log"
        break
    }
}

# A later PLAY proves the previous leg retired cleanly; the final readiness leg observes the sink back on its dashboard.
if ($legs.Contains('readiness') -and $legs['readiness'].ContainsKey('Run') -and $legs['readiness'].ContainsKey('End') -and
    $legs['readiness'].End.projectionStopped -eq $true) {
    $probeDir = "$dest/readiness"
    $probePath = "$probeDir/ready-after-end.jsonl"
    try {
        & uv run --offline --no-project --python 3.14 --with uiautomator2==3.10.2 python "$PSScriptRoot/sink_ui.py" $Serial $AppPid $SinkName ready > $probePath 2> "$probeDir/ready-after-end.err"
        $probeExit = $LASTEXITCODE
        if ($probeExit -ne 0) { throw "Readiness probe failed (exit $probeExit)" }
        $rows = @(Get-Content -LiteralPath $probePath | Where-Object { $_.Trim().Length -gt 0 } | ForEach-Object { $_ | ConvertFrom-Json -DateKind String })
        if ($rows.Count -ne 1 -or $rows[0].step -cne 'ready' -or $rows[0].listening -ne $true -or
            $rows[0].pid -ne $AppPid -or $rows[0].serial -cne $Serial -or $rows[0].sinkName -cne $SinkName -or
            $rows[0].node.checked -ne $true -or $rows[0].node.className -cne 'android.widget.Switch' -or
            $rows[0].window -cnotmatch 'mCurrentFocus=Window\{[0-9a-f]+ u0 me\.trinitrix\.mirax/(?:me\.trinitrix\.mirax)?(?:\.ui\.home)?\.MainActivity\}') {
            throw 'Readiness observation did not show the listening dashboard'
        }
        $legs['readiness'].End.sinkReady = $true
    } catch {
        Write-Warning "Final readiness observation incomplete: $($_.Exception.Message)"
    }
}

# Seal the entire run directory and recompute the aggregate with the offline verifier.
$pendingLegs = [ordered]@{}
foreach ($name in $legs.Keys) {
    $leg = $legs[$name]
    if ($leg.ContainsKey('DiscoveryNonce')) {
        $pendingLegs[$name] = [ordered]@{ kind = 'discovery'; nonce = [string]$leg.DiscoveryNonce; driverExit = [int]$leg.Exit }
    } else {
        $pendingLegs[$name] = [ordered]@{ kind = 'retained'; sessionId = [string]$leg.Trace.sessionId;
            nonce = [string]$leg.Trace.nonce; driverExit = [int]$leg.Exit; run = $leg.Run }
    }
}
$pending = [ordered]@{
    binding = $binding
    options = [ordered]@{ customMode = [bool]$CustomMode; audioProbe = [bool]$AudioProbe; inspectInput = [bool]$InspectInput;
        observeGroup = [bool]$ObserveGroup; observeOverlay = [bool]$ObserveOverlay }
    legs = $pendingLegs
}
$pendingPath = "$dest/retained-pending.json"
[IO.File]::WriteAllText($pendingPath, (($pending | ConvertTo-Json -Depth 20).Replace("`r`n", "`n")), [Text.UTF8Encoding]::new($false))
if (-not $DeferSeal) {
    $null = Seal-MiraxRunEvidence -Root $root -RunDir $dest -Kind 'windows-retained'
    Write-Host 'Sealed run manifest and verdict.json via tools/windows-e2e/verify_evidence.py'
}
if ($failure) { throw $failure }
