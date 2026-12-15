# Fixture-only checks. No host action, device transport, file capture or networking.
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot/Retained.ps1"
$now = [DateTimeOffset]::UtcNow
$peer = '192.0.2.5'
$origin = '192.0.2.1'
$row = [pscustomobject]@{LocalAddress=$origin;LocalPort=7236;RemoteAddress=$peer;RemotePort=46000;OwningProcess=999;State='Established';CreationTimeUtc=$now.AddSeconds(-1).ToString('o')}
$sample = [pscustomobject]@{Connections=@($row);Peer=$peer;FinishedUtc=$now.ToString('o')}
$before = $now.AddSeconds(-3)
$baseline = Confirm-ProjectionFlow $sample $origin $before
if ($baseline.RemotePort -ne 46000) { throw 'Positive control' }
function Assert-Rejected([scriptblock] $Case, [string]$Reason = 'RTSP') {
    try { & $Case } catch { if ($_.Exception.Message -like "${Reason}:*") { return }; throw }
    throw 'Unsafe acceptance'
}
Assert-Rejected { Confirm-ProjectionFlow $sample '192.0.2.2' $before }
Assert-Rejected { Confirm-ProjectionFlow $sample $origin $now }
$sample.Connections = @($row,$row)
Assert-Rejected { Confirm-ProjectionFlow $sample $origin $before }
$sample.Connections = @($row.PSObject.Copy())
$sample.Connections[0].RemotePort++
Assert-Rejected { Confirm-ProjectionFlow $sample $origin $before $baseline }
$sample.Connections[0].RemotePort--
$sample.Connections[0].CreationTimeUtc=$now.ToString('o')
Assert-Rejected { Confirm-ProjectionFlow $sample $origin $before $baseline }
$sample.Connections[0].State='CloseWait'
Assert-Rejected { Confirm-ProjectionFlow $sample $origin $before }
'7/7 flow controls'

$nonce = '2c59320e60b94716921deaa57e256fc6'
if ((Get-MiraxMarker $nonce 3) -cne 'b0a93d84f0670a0f' -or (Get-MiraxMarker $nonce 10) -cne 'af11ce219d2433c7') {
    throw 'Pattern identity does not match the SHA-256 vectors.'
}
$phone = @('b0a93d84f0670a0f','af11ce219d2433c7')
if ((Test-MiraxProgress $nonce @(3,10) $phone) -ne $true) { throw 'Expected two advancing marks' }
if ((Test-MiraxProgress $nonce @(3,10) @($phone[0],$phone[0])) -ne $false) { throw 'Frozen picture' }
if ($null -ne (Test-MiraxProgress $nonce @(3,10) @($phone[1],$null))) { throw 'One capture is insufficient' }
if ($null -ne (Test-MiraxProgress ('0' * 32) @(3,10) $phone)) { throw 'Foreign nonce' }
if ($null -ne (Test-MiraxProgress $nonce @(1,2) $phone)) { throw 'Missing source marker' }
if ((Test-MiraxProgress $nonce @(3,10) @($phone[0],$phone[0],$phone[1])) -ne $true) { throw 'Repeated sample before advance' }
if ((Test-MiraxProgress $nonce @(3,10) @($phone[0],$phone[1],$phone[0],$phone[1])) -ne $false) { throw 'Replayed frames credited as progress' }
'8/8 marker controls'

if ((Get-MiraxLandscape ' init=800x1280 240dpi cur=1280x800' 'free') -ne 'lock 1' -or
    (Get-MiraxLandscape ' init=2176x1812 480dpi cur=2176x1812' 'lock 0') -ne 'lock 0' -or
    (Get-MiraxLandscape ' init=800x1280 240dpi cur=1280x800' 'lock 3') -ne 'lock 3') { throw 'Landscape axis mismatch' }
Assert-Rejected { Get-MiraxLandscape ' init=800x1280 240dpi' 'wrong' } Rotation
Assert-Rejected { Get-MiraxLandscape ' init=800x1280 240dpi init=720x400 160dpi' 'free' } Rotation
'5/5 rotation controls'
$fold = "Display: mDisplayId=1 (organized)`n init=904x2316 420dpi cur=904x2316`n mCurrentFocus=null`nDisplay: mDisplayId=0 (organized)`n init=1812x2176 420dpi cur=1812x2176`n mCurrentFocus=Window{test u0 me.trinitrix.mirax/.MainActivity}"
if ((Get-MiraxLandscape $fold 'lock 0') -ne 'lock 1') { throw 'Do not bind the inactive cover display' }
Assert-Rejected { Get-MiraxLandscape ($fold.Replace('mCurrentFocus=null','mCurrentFocus=Window{other}')) 'lock 0' } Rotation
'2/2 foldable display controls'

# Free preserves the last locked angle, not the value from before projection.
& {
    $main = @{Activity='Main';Record='a t7';Window='a1';Session='abc';Mode='free';Angle='2'}
    $picture = @{Activity='Picture';Record='b t8';Window='b1';Session='abc';Mode='free';Angle='2'}
    $phone = $picture.Clone()
    $writes = [Collections.Generic.List[string]]::new()
    $turn = @{
        Original=$main;Picture=$picture;Landscape='lock 1';Turned=$false
        Read={ $phone.Clone() }
        Write={ param($mode)
            $writes.Add($mode)
            $phone.Mode = $mode
            if ($mode -cne 'free') { $phone.Angle = $mode.Substring(5) }
        }
    }
    Set-MiraxLegRotation $turn
    $phone.Activity='Main'; $phone.Record='a t7'; $phone.Window='a2'
    Set-MiraxLegRotation $turn -Restore
    if (($writes -join ',') -cne 'lock 1,lock 2,free' -or $phone.Mode -cne 'free' -or $phone.Angle -cne '2') {
        throw 'Expected free/2 after restoring lock 1 on the original dashboard'
    }
    foreach ($case in @(
        @('lock 0','0','lock 1,lock 0'),
        @('free','1','lock 1,free'),
        @('lock 1','1','')
    )) {
        $writes.Clear()
        $turn.Original = $main.Clone()
        $turn.Original.Mode,$turn.Original.Angle,$expected = $case
        $phone = $picture.Clone()
        $phone.Mode = $turn.Original.Mode; $phone.Angle = $turn.Original.Angle
        $turn.Picture = $phone.Clone()
        Set-MiraxLegRotation $turn
        Set-MiraxLegRotation $turn -Restore
        if ($turn.Turned -or ($writes -join ',') -cne $expected) { throw "Wrong restoration for $case" }
    }
    $turn.Original = $main; $turn.Picture = $picture
    foreach ($fault in 'session','picture','window','unowned','raw','dashboard','mid-record','mid-angle','stale-free') {
        $writes.Clear()
        $turn.Turned = $false
        $phone = $picture.Clone()
        $restore = $false
        $turn.Read = {
            if ($writes.Count -eq 1) {
                if ($fault -eq 'mid-record') { $phone.Record = 'c t7' }
                if ($fault -eq 'mid-angle') { $phone.Angle = '0' }
            }
            if ($writes.Count -eq 2 -and $fault -eq 'stale-free') { $phone.Angle = '1' }
            $phone.Clone()
        }
        switch ($fault) {
            'session' { $phone.Session = 'cde' }
            'picture' { $phone.Record = 'b t9' }
            'window' { $phone.Window = 'b2' }
            'raw' { $phone.Angle = '0' }
            default {
                $restore = $true
                $turn.Turned = $fault -cne 'unowned'
                $phone = $main.Clone()
                $phone.Mode = 'lock 1'; $phone.Angle = '1'
                if ($fault -eq 'dashboard') { $phone.Record = 'c t7' }
            }
        }
        Assert-Rejected { Set-MiraxLegRotation $turn -Restore:$restore } Rotation
        $expected = switch -Wildcard ($fault) { 'mid-*' { 'lock 2' } 'stale-free' { 'lock 2,free' } default { '' } }
        if (($writes -join ',') -cne $expected) { throw "Unexpected writes on $fault" }
    }
}
'13/13 saved angle and ownership controls'

# A lock followed by free needs two dispatches and two independent readbacks.
& {
    $budget = @{Restoring=$true;EndUtc=[DateTimeOffset]::UtcNow.AddMinutes(2);Clock=@{ElapsedMilliseconds=0};BudgetMs=31999}
    $prior = @{Mode='lock 1';Angle='1';Window='ab1'}
    $calls = [Collections.Generic.List[string]]::new()
    function Invoke-MiraxBoundedTool($guard,$tool,$argv) {
        if ($tool -cne 'adb' -or ($argv[0..2] -join ',') -cne '-s,FIXTURE,shell') { throw 'Unbound dispatch' }
        $calls.Add($argv[3])
        'applied'
    }
    Assert-Rejected { Invoke-MiraxRotationWrite $budget FIXTURE 42 $prior 'lock 2' 2 } Rotation
    $budget.BudgetMs = 45000
    Assert-Rejected { Invoke-MiraxRotationWrite $budget FIXTURE 42 $prior 'lock 2; exit' 2 } Rotation
    $invalid = $prior.Clone(); $invalid.Window = 'ab1;'
    Assert-Rejected { Invoke-MiraxRotationWrite $budget FIXTURE 42 $invalid 'lock 2' 2 } Rotation
    if ($calls.Count) { throw 'Invalid or insufficiently bounded write dispatched' }
    Invoke-MiraxRotationWrite $budget FIXTURE 42 $prior 'lock 2' 2
    if ($calls.Count -ne 1 -or !$calls[0].Contains('timeout 4 ') -or !$calls[0].Contains('wm user-rotation -d 0 lock 2')) {
        throw 'Expected exactly one bounded rotation write'
    }
}
'4/4 rotation dispatch controls'

# Permission belongs to the original connection; never flip it on cleanup without a dispatch.
$events = [Collections.Generic.List[string]]::new()
$inspection = [pscustomobject]@{UibcToggleState='Off';SelectedMode='延伸'}
$probe = @{
    Connection=$inspection; EndUtc=[DateTimeOffset]::UtcNow.AddMinutes(3)
    SetConsent={ param($action,$dispatch) $events.Add($action); & $dispatch }
    Observe={ param($step) $events.Add($step) }
}
Invoke-MiraxInputProbe @probe
if (($events -join ',') -cne 'initial,InputOn,enabled,InputOff,restored') { throw 'Consent was not restored' }
$events.Clear()
$inspection.UibcToggleState='On'
Invoke-MiraxInputProbe @probe
if (($events -join ',') -cne 'initial,enabled') { throw 'Existing permission was changed' }
$events.Clear()
$inspection.UibcToggleState='Indeterminate'
Assert-Rejected { Invoke-MiraxInputProbe @probe } Input
$inspection.UibcToggleState='Off'
$probe.EndUtc=[DateTimeOffset]::UtcNow.AddSeconds(1)
Assert-Rejected { Invoke-MiraxInputProbe @probe } Input
if ($events.Count) { throw 'No time for restoration' }
$probe.EndUtc=[DateTimeOffset]::UtcNow.AddMinutes(3)
$probe.Observe={ param($step) $events.Add($step); if ($step -eq 'enabled') { throw 'Input: measurement failed' } }
Assert-Rejected { Invoke-MiraxInputProbe @probe } Input
if (($events -join ',') -cne 'initial,InputOn,enabled,InputOff') { throw 'Measurement failure skipped restoration' }
$events.Clear()
$probe.SetConsent={ param($action,$dispatch) $events.Add($action); throw 'Input: pre-dispatch refusal' }
Assert-Rejected { Invoke-MiraxInputProbe @probe } Input
if (($events -join ',') -cne 'initial,InputOn') { throw 'Refusal must not change consent' }
$events.Clear()
$probe.SetConsent={ param($action,$dispatch) $events.Add($action); & $dispatch; if ($action -eq 'InputOn') { throw 'Input: readback failed' } }
Assert-Rejected { Invoke-MiraxInputProbe @probe } Input
if (($events -join ',') -cne 'initial,InputOn,InputOff') { throw 'Lost dispatch after failed readback' }
'7/7 consent ownership controls'

$gdi = '\\.\DISPLAY4'
$top = @(
    'SCREEN name=\\.\DISPLAY1 primary=true bounds=0,0,1920,1080 work=0,0,1920,1040 bits=32',
    'SCREEN name=\\.\DISPLAY4 primary=false bounds=-1280,-20,1280,720 work=-1280,-20,1280,680 bits=32',
    ('AUDIO_TARGET monitorSha256=' + ('a' * 64)),
    'VERDICT result=CONFIRMED reason=ok miracastIdx=1 gdi=\\.\DISPLAY4 screen=\\.\DISPLAY4 primary=false count=2 clone=no'
)
$target = Get-MiraxInputScreen $top $gdi
if ($target.Screen -cne $gdi -or $target.Left -ne -1280 -or $target.Top -ne -20 -or
    $target.Width -ne 1280 -or $target.Height -ne 720 -or $target.MonitorSha256 -cne ('a' * 64)) { throw 'Lost output identity' }
Assert-Rejected { Get-MiraxInputScreen ($top -replace '-1280,-20','-1279,-20') $gdi } Input
Assert-Rejected { Get-MiraxInputScreen ($top + $top[1]) $gdi } Input
Assert-Rejected { Get-MiraxInputScreen ($top -notmatch '^AUDIO_TARGET') $gdi } Input
Assert-Rejected { Get-MiraxInputScreen ($top -replace 'primary=false','primary=true') $gdi } Input
Assert-Rejected { Get-MiraxInputScreen ($top -replace 'clone=no','clone=yes') $gdi } Input
Assert-Rejected { Get-MiraxInputScreen ($top -replace 'a{64}',('b' * 64)) $gdi $target } Input
Assert-Rejected { Get-MiraxInputScreen ($top -replace '-1280,-20','-1280,0') $gdi $target } Input
'8/8 input screen controls'

# Recovery is a fresh check for the original binding, not a retry of the measurement.
function Test-Recovery([string]$Fault) {
    $guard = @{Lost=$false;Restoring=$false;Failure=$null;Clock=@{ElapsedMilliseconds=0};
        EndUtc=[DateTimeOffset]::UtcNow.AddMinutes(3);BudgetMs=48000}
    $events.Clear()
    $restore = {
        param($action,$mark)
        $guard.Restoring = $action -ceq 'InputOff'
        Invoke-MiraxInputCheck $guard {
            $events.Add("check-$action")
            $null = Get-MiraxInputScreen $top $gdi $target
            if ($guard.Restoring -and $Fault -ceq 'replace') { throw 'RTSP: replaced' }
        }
        & $mark
        $events.Add($action)
    }
    $measure = {
        param($step)
        if ($step -cne 'enabled') { return }
        Invoke-MiraxInputCheck $guard {
            if ($Fault -ceq 'timeout') { Invoke-MiraxInputRead $guard pwsh @('fixture'); return }
            $sample = $top -cnotmatch '^AUDIO_TARGET'
            if ($Fault -ceq 'changed') { $sample = $sample -replace '-1280,-20','-1280,0' }
            if ($Fault -ceq 'different') { $sample = $top -replace 'a{64}',('b' * 64) }
            $null = Get-MiraxInputScreen $sample $gdi $target
        }
    }
    try { Invoke-MiraxInputProbe $inspection $guard.EndUtc $restore $measure; throw 'Unexpected success' }
    catch { if (!$guard.Failure) { throw } }
    $events -join ','
}
if ((Test-Recovery 'missing') -cne 'check-InputOn,InputOn,check-InputOff,InputOff') { throw 'Missing topology prevented a fresh restore' }
if ((Test-Recovery 'changed') -cne 'check-InputOn,InputOn') { throw 'A known replacement was trusted' }
if ((Test-Recovery 'replace') -cne 'check-InputOn,InputOn,check-InputOff') { throw 'Restored without original flow' }
if ((Test-Recovery 'different') -cne 'check-InputOn,InputOn') { throw 'A different monitor was trusted' }
'4/4 revalidation controls'

# A stalled read after On must return control to the same consent owner for Off.
& {
    $reader = [pscustomobject]@{Waits=[Collections.Generic.List[int]]::new();HasExited=$false;Disposed=$false;
        StandardOutput=[IO.StringReader]::new('');StandardError=[IO.StringReader]::new('')}
    $reader | Add-Member ScriptMethod WaitForExit { param($ms) $this.Waits.Add($ms); $this.HasExited }
    $reader | Add-Member ScriptMethod Kill { $this.HasExited=$true }
    $reader | Add-Member ScriptMethod Dispose { $this.Disposed=$true }
    function Start-MiraxInputRead { $reader }
    if ((Test-Recovery 'timeout') -cne 'check-InputOn,InputOn,check-InputOff,InputOff' -or
        !$reader.Disposed -or !$reader.HasExited -or $reader.Waits.Count -ne 2 -or
        $reader.Waits[0] -notin 1..1000 -or $reader.Waits[1] -notin 1..2000 -or
        $reader.Waits[0] + $reader.Waits[1] -gt 3000) { throw 'Read plus reap consumed the 45s restoration reserve' }
    $budget = @{Restoring=$false;EndUtc=[DateTimeOffset]::UtcNow.AddSeconds(90);Clock=@{ElapsedMilliseconds=0};BudgetMs=45500}
    function Start-MiraxInputRead { throw 'Started a reader without enough retirement time' }
    Assert-Rejected { Invoke-MiraxInputRead $budget pwsh @('fixture') } Input
    $budget = @{Restoring=$false;EndUtc=[DateTimeOffset]::UtcNow.AddSeconds(44);Clock=@{ElapsedMilliseconds=0};BudgetMs=180000}
    if ((Get-MiraxInputWait $budget) -ne 0) { throw 'Wall clock reserve lost' }
    $budget.Restoring = $true
    if ((Get-MiraxInputWait $budget) -le 0) { throw 'Recovery could not use the reserve' }
    $budget.Clock.ElapsedMilliseconds = 180001
    if ((Get-MiraxInputWait $budget) -ne 0) { throw 'Monotonic guard lost' }
}
'5/5 bounded observation controls'

# A nested check must still call the link observer, not a same-named parameter in the caller.
& {
    if (('MiraxCastWindows' -as [type]) -or ('MiraxCastShortcut' -as [type])) { throw 'Run fixtures in a clean process' }
    function Initialize-CastShortcut {}
    Add-Type 'public static class MiraxCastWindows { public static System.IntPtr[] VisibleWindows(System.IntPtr parent, string name) { return new System.IntPtr[0]; } }'
    $events.Clear()
    $check = { $events.Add('tcp'); throw 'Input: stop before shortcut' }
    $inputCheck = { if ($events.Count) { throw 'Recursive picker check' }; $events.Add('screen'); & $check }
    Assert-Rejected { Open-ConnectedPane -Booking @{} -RequireNew -Check { & $inputCheck } } Input
    if (($events -join ',') -cne 'screen,tcp') { throw 'Skipped link guard' }
}
'1/1 nested reopen control'

# A failed observation must name its exit plus a bounded stderr hint.
& {
    $reader = [pscustomobject]@{HasExited=$true; ExitCode=1;
        StandardOutput=[IO.StringReader]::new('');StandardError=[IO.StringReader]::new("sh: test: x: unexpected operator`n")}
    $reader | Add-Member ScriptMethod WaitForExit { param($ms) $true }
    $reader | Add-Member ScriptMethod Dispose {}
    function Start-MiraxInputRead { $reader }
    $budget = @{Restoring=$true;EndUtc=[DateTimeOffset]::UtcNow.AddSeconds(90);Clock=@{ElapsedMilliseconds=0};BudgetMs=180000}
    $message = try { Invoke-MiraxInputRead $budget adb @('fixture'); throw 'Unexpected success' } catch { $_.Exception.Message }
    if ($message -cnotmatch '\AInput: adb observation unavailable \(exit 1\) sh: ') { throw "No bounded hint: $message" }
    if ($message.Length -gt 120) { throw "Hint not bounded: $message" }
    $reader.StandardError = [IO.StringReader]::new('')
    $message = try { Invoke-MiraxInputRead $budget adb @('fixture'); throw 'Unexpected success' } catch { $_.Exception.Message }
    if ($message -cne 'Input: adb observation unavailable (exit 1) ') { throw "Empty hint changed: $message" }
}
'2/2 failure-hint controls'

# A labelled observation must name its gate; a bad label is rejected before dispatch.
& {
    $reader = [pscustomobject]@{HasExited=$true; ExitCode=1;
        StandardOutput=[IO.StringReader]::new('');StandardError=[IO.StringReader]::new('')}
    $reader | Add-Member ScriptMethod WaitForExit { param($ms) $true }
    $reader | Add-Member ScriptMethod Dispose {}
    function Start-MiraxInputRead { $reader }
    $budget = @{Restoring=$true;EndUtc=[DateTimeOffset]::UtcNow.AddSeconds(90);Clock=@{ElapsedMilliseconds=0};BudgetMs=180000}
    $message = try { Invoke-MiraxInputRead $budget adb @('fixture') @(0) ' dashboard-idle'; throw 'Unexpected success' } catch { $_.Exception.Message }
    if ($message -cne 'Input: adb observation unavailable (exit 1) dashboard-idle ') { throw "No gate label: $message" }
    try { Invoke-MiraxInputRead $budget adb @('fixture') @(0) 'BAD LABEL!'; throw 'Unexpected success' } catch { if ($_.Exception.Message -cne 'Input: invalid observation label') { throw } }
}
'2/2 gate-label controls'
