# Fixture only. No host or phone interaction.
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
. "$PSScriptRoot/Measure-Link.ps1"
. "$PSScriptRoot/Retained.ps1"
. "$PSScriptRoot/PointerSession.ps1"

function Reject([scriptblock]$Check) {
    try { & $Check } catch { if ($_.Exception.Message -like 'Input:*') { return }; throw }
    throw 'Unsafe session accepted'
}

$start = [DateTimeOffset]'2026-12-12T18:30:00Z'
function Sample([int]$Seconds) {
    [pscustomobject]@{
        StartedUtc=$start.AddSeconds($Seconds).ToString('o'); FinishedUtc=$start.AddSeconds($Seconds+1).ToString('o')
        Peer='192.0.2.5'; Connections=@(foreach ($localPort in 7236,50000) {
            [pscustomobject]@{LocalAddress='192.0.2.1';LocalPort=$localPort;RemoteAddress='192.0.2.5';RemotePort=($localPort+10);
                OwningProcess=135;State='Established';CreationTimeUtc=$start.AddSeconds(1).ToString('o')}
        })
    }
}
$first = Sample 3
$next = Sample 7
Assert-MiraxInputFlows $first $next 50000 $start
Reject { Assert-MiraxInputFlows $first $next 50001 $start }
Reject { Assert-MiraxInputFlows $first $next 50000 $start.AddSeconds(2) }
foreach ($index in 0,1) {
    $changed = Sample 7
    $changed.Connections[$index].CreationTimeUtc = $start.AddSeconds(5).ToString('o')
    Reject { Assert-MiraxInputFlows $first $changed 50000 $start }
    $changed = Sample 7
    $changed.Connections[$index].State = 'CloseWait'
    Reject { Assert-MiraxInputFlows $first $changed 50000 $start }
    $changed = Sample 7
    $changed.Connections += $next.Connections[$index]
    Reject { Assert-MiraxInputFlows $first $changed 50000 $start }
}
$first.Connections[1].OwningProcess++
$next.Connections[1].OwningProcess++
Reject { Assert-MiraxInputFlows $first $next 50000 $start }
'10/10 original flow controls'

. "$PSScriptRoot/ConnectedCast.ps1"
$sessionId = 1
$booking = @{Start=$start;End=$start.AddMinutes(6);Serial='Test1';Host='HOST';SinkName='sink'}
$original = [pscustomobject]@{Host='HOST';Serial='Test1';TargetName='sink';SessionId=1;SelectedMode='延伸';
    ConnectedDeviceName='已連線到 sink';UibcToggleState='Off';Action='Inspect';Status='Inspected';OwnerId=17;
    OwnerPath='ShellHost.exe';OwnerStartUtc=$start.UtcDateTime;ControlCenterHandle=1L;InputSiteHandle=2L;
    PageRuntimeId='1';ConnectedRuntimeId='2';ModeListRuntimeId='3';SelectedModeRuntimeId='4';UibcRuntimeId='5'}
Register-MiraxConnectedCastInspection $booking $original
function Reopen([string]$Field='', $Value=$null, [bool]$New=$true) {
    $fresh = $original.PSObject.Copy()
    $fresh.UibcToggleState = 'On'
    if ($New) { $fresh.ControlCenterHandle=3L; $fresh.InputSiteHandle=4L; $fresh.UibcRuntimeId='19' }
    if ($Field) { $fresh.$Field = $Value }
    Register-MiraxConnectedCastInspection $booking $fresh
    return $fresh
}
$newPane = Reopen
Assert-MiraxRestorePane $booking $sessionId $original $newPane -Reopened
Assert-MiraxRestorePane $booking $sessionId $original (Reopen -New $false)
Reject { Assert-MiraxRestorePane $booking $sessionId $original $newPane }
Reject { Assert-MiraxRestorePane $booking $sessionId $original (Reopen OwnerId 18) -Reopened }
Reject { Assert-MiraxRestorePane $booking $sessionId $original (Reopen OwnerStartUtc $start.UtcDateTime.AddSeconds(1)) -Reopened }
Reject { Assert-MiraxRestorePane $booking $sessionId $original (Reopen SelectedMode other) -Reopened }
Reject { Assert-MiraxRestorePane $booking $sessionId $original $newPane.PSObject.Copy() -Reopened }
Reject { Assert-MiraxRestorePane $booking $sessionId $newPane $original -Reopened }
if ($original.UibcToggleState -cne 'Off' -or $newPane.UibcToggleState -cne 'On') { throw 'Original intent was lost' }
'8/8 reinspection controls'

& {
    $pane = ConvertFrom-MiraxPreviewPane ($original | ConvertTo-Json -Compress)
    Assert-MiraxIdlePickerBinding $booking $pane $sessionId
    Reject { Assert-MiraxRestorePane $booking $sessionId $pane $newPane -Reopened }
    $now = Reopen -New $false
    function Get-MiraxConnectedState { @{Summary=$now} }
    Assert-MiraxPreviewPane $booking $pane $sessionId
    foreach ($field in 'OwnerId','OwnerStartUtc','OwnerPath','ControlCenterHandle','UibcRuntimeId','UibcToggleState','SelectedMode') {
        $now = Reopen -New $false
        $now.$field = 'different'
        Reject { Assert-MiraxPreviewPane $booking $pane $sessionId }
    }
}
'9/9 preview pane identity controls'

& {
    $owner = @{Path=$original.OwnerPath;StartUtc=$original.OwnerStartUtc}
    function Get-MiraxCastSurfaceOwner($Reservation,$Native,$Id) {
        if ($Native.OwnerId -ne 17 -or $Id -ne 1) { throw 'Wrong ShellHost process' }
        return $owner
    }
    Assert-MiraxRestoreOwner $booking $sessionId $original
    $owner.StartUtc = $owner.StartUtc.AddSeconds(1)
    Reject { Assert-MiraxRestoreOwner $booking $sessionId $original }
    $owner.StartUtc = $original.OwnerStartUtc
    $owner.Path = 'other.exe'
    Reject { Assert-MiraxRestoreOwner $booking $sessionId $original }
}
'3/3 pre-shortcut owner controls'

. "$PSScriptRoot/PointerRoute.ps1"
$target = @{Screen='DISPLAY2';Left=-1280;Top=0;Width=1280;Height=720}
function Routes([int]$Offset) {
    foreach ($i in 1..11) {
        [pscustomobject]@{Kind=$(if ($i -eq 11) { 'Pen' } else { 'Touch' });Gdi='DISPLAY2';IsPrimary=$false;
            Left=-1280;Top=0;Width=1280;Height=720;DisplayWidth=1280;DisplayHeight=720;
            DeviceSha256=($Offset+$i).ToString('x64');MaxContacts=1}
    }
}
$initial = @(Routes 0)
$enabled = @(Routes 11)
Assert-MiraxInputRoutes $target @() $initial $enabled
Assert-MiraxInputRoutes $target @() @() $enabled
Reject { Assert-MiraxInputRoutes $target $initial @() $enabled }
Reject { Assert-MiraxInputRoutes $target @() $initial @(Routes 10) }
Reject { Assert-MiraxInputRoutes $target @() $initial $enabled[1..10] }
$enabled[0].IsPrimary=$true
Reject { Assert-MiraxInputRoutes $target @() $initial $enabled }
$enabled[0].IsPrimary=$false
$enabled[1].Kind='Pen'
Reject { Assert-MiraxInputRoutes $target @() $initial $enabled }
'7/7 dedicated console mapping controls'

& {
    $guard = @{Clock=@{ElapsedMilliseconds=0};EndUtc=[DateTimeOffset]::UtcNow.AddMinutes(3);BudgetMs=60000;
        WindowStarted=$false;WindowRetired=$false;Restoring=$false;Attempted=$true;Lost=$false;Failure=$null}
    $target.MonitorSha256 = 'a'*64
    $target.Screen = '\\.\DISPLAY2'
    function Start-Process { throw 'Preview started before handshake' }
    function Start-MiraxPreview { $worker }
    function Save-MiraxPreviewOutput {}
    $grants = [Collections.Generic.List[string]]::new()
    function Grant-MiraxPreviewForeground($Job, $Connection) {
        if (![object]::ReferenceEquals($Job, $worker) -or $Job.HasExited -or $guard.WindowStarted -or
            ![object]::ReferenceEquals($Connection,$original)) { throw 'Unexpected grant target' }
        $grants.Add($case)
        return $false
    }
    $guard.Connection = $original
    $checks = [Collections.Generic.List[string]]::new()
    foreach ($case in 'bad-ready','lost','late','started') {
        $guard.WindowStarted=$guard.WindowRetired=$false
        $guard.BudgetMs=60000
        $ready = if ($case -ceq 'bad-ready') { 'not-ready' } else { 'READY' }
        $worker = [pscustomobject]@{HasExited=$false;Disposed=$false;Waits=[Collections.Generic.List[int]]::new();
            StandardInput=[IO.StringWriter]::new();StandardOutput=[IO.StringReader]::new($ready);
            StandardError=[IO.StringReader]::new('')}
        $worker | Add-Member ScriptMethod WaitForExit { param($ms) $this.Waits.Add($ms); $this.HasExited }
        $worker | Add-Member ScriptMethod Kill { $this.HasExited=$true }
        $worker | Add-Member ScriptMethod Dispose { $this.Disposed=$true }
        Reject { Invoke-MiraxPointerPreview $guard $target 'fixture' {
            $checks.Add($case)
            if ($case -ceq 'lost') { throw 'Input: binding lost' }
            if ($case -ceq 'late') { $guard.BudgetMs=51000 }
        } }
        $armed = $case -ceq 'started'
        if (!$guard.WindowRetired -or !$worker.Disposed -or !$worker.HasExited -or
            $guard.WindowStarted -ne $armed -or ($worker.StandardInput.ToString().Trim() -ceq 'SHOW') -ne $armed -or
            ($worker.Waits | Measure-Object -Sum).Sum -gt 8000) { throw "Unsafe preview $case" }
    }
    if (($checks -join ',') -cne 'lost,late,started') { throw 'Preview handoff did not revalidate' }
    if (($grants -join ',') -cne 'started') { throw 'Only the live validated child can receive foreground permission' }
    function Start-MiraxPreview { throw 'Unexpected dispatch' }
    Reject { Invoke-MiraxPointerPreview $guard $target 'fixture' {} }
    $guard.WindowStarted=$false
    $guard.BudgetMs=49000
    Reject { Invoke-MiraxPointerPreview $guard $target 'fixture' {} }
}
'6/6 bounded preview controls'

$rect = [Drawing.Rectangle]::new(-1280,-20,1280,720)
$screen = [pscustomobject]@{Primary=$false;DeviceName='DISPLAY2';Bounds=$rect}
$inputBounds = 'px:-1280,-20,1280,720'
Assert-MiraxPreviewPlacement 'DISPLAY2' $inputBounds $screen $rect
Reject { Assert-MiraxPreviewPlacement 'DISPLAY2' 'px:-1280,0,1280,720' $screen $rect }
Reject { Assert-MiraxPreviewPlacement 'DISPLAY2' $inputBounds $screen ([Drawing.Rectangle]::new(0,0,1280,720)) }
Reject { Assert-MiraxPreviewPlacement 'DISPLAY1' $inputBounds $screen $rect }
$screen.Primary=$true
Reject { Assert-MiraxPreviewPlacement 'DISPLAY2' $inputBounds $screen $rect }
'5/5 hidden window placement controls'
