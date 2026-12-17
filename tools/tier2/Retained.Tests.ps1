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

# Production call shape regression: Get-MiraxCaptureDisplayIds returns a bare string[],
# so callers must not wrap it in @() (which would collapse it to one wrapper element).
$rawIds = Get-MiraxCaptureDisplayIds @(
    'Display 4630947175568309891 (HWC display 0): port=131 pnpId=QCM screenPartStatus=UNSUPPORTED displayName=""'
    'Display 4630946481096930692 (HWC display 3): port=132 pnpId=QCM screenPartStatus=UNSUPPORTED displayName=""'
)
if ($rawIds.Count -ne 2 -or $rawIds[0] -cne '4630947175568309891' -or $rawIds[1] -cne '4630946481096930692') { throw 'Bare Fold id list must keep both ids in order' }
$rawSingle = Get-MiraxCaptureDisplayIds @('Display 0 (HWC display 0): no identification data')
if ($rawSingle.Count -ne 1 -or $rawSingle[0] -cne '0') { throw 'Bare HA1 id list must contain the single id' }
'2/2 bare capture-id list controls'

# The two observed single-display formats need no display pin.
$ha1Line = 'Display 0 (HWC display 0): no identification data'
$tclLine = 'Display 0 (HWC display 0): no display identification data'
if ($null -ne (Get-MiraxCaptureDisplayId @($ha1Line) 1812 2176 { throw 'probe must not run for single display' })) { throw 'HA1 single display must return null' }
if ($null -ne (Get-MiraxCaptureDisplayId @($tclLine) 1812 2176 { throw 'probe must not run for single display' })) { throw 'TCL single display must return null' }
'2/2 single-display capture-id controls'

# Fold has two SurfaceFlinger ids. The inner and cover sizes independently pin their ids.
$foldLines = @(
    'Display 4630947175568309891 (HWC display 0): port=131 pnpId=QCM screenPartStatus=UNSUPPORTED displayName=""'
    'Display 4630946481096930692 (HWC display 3): port=132 pnpId=QCM screenPartStatus=UNSUPPORTED displayName=""'
)
$foldId = '4630947175568309891'
$probeInner = {
    param($id)
    if ($id -ceq $foldId) { return @{Width=1812;Height=2176} }
    return @{Width=904;Height=2316}
}
if ((Get-MiraxCaptureDisplayId $foldLines 1812 2176 $probeInner) -cne $foldId -or
    (Get-MiraxCaptureDisplayId $foldLines 904 2316 $probeInner) -cne '4630946481096930692') {
    throw 'Fold resolver picked the wrong display'
}
'2/2 fold capture-id controls'

$ambiguous = try { Get-MiraxCaptureDisplayId $foldLines 1812 2176 { return @{Width=1812;Height=2176} }; 'no-throw' } catch { $_.Exception.Message }
if ($ambiguous -cne 'Capture display ambiguous or missing') { throw "Ambiguous fold displays must throw exactly: $ambiguous" }
$missingProbe = try { Get-MiraxCaptureDisplayId $foldLines 1812 2176 { return $null }; 'no-throw' } catch { $_.Exception.Message }
if ($missingProbe -cne 'Capture display ambiguous or missing') { throw "Missing fold probe must throw exactly: $missingProbe" }
Assert-Rejected { Get-MiraxCaptureDisplayId @() 1812 2176 { return $null } } 'Capture display'
Assert-Rejected { Get-MiraxCaptureDisplayId @('  garbage line') 1812 2176 { return $null } } 'Capture display'
Assert-Rejected { Get-MiraxCaptureDisplayId @($foldLines + 'garbage') 1812 2176 { return $null } } 'Capture display'
'5/5 rejected capture-id controls'

# Report each independent regression in one focused run.
$captureFailures = [Collections.Generic.List[string]]::new()
foreach ($fault in 'null','throw','invalid','coerced') {
    $reason = try {
        $resolved = Get-MiraxCaptureDisplayId $foldLines 1812 2176 {
            param($id)
            if ($id -ceq $foldId) { return @{Width=1812;Height=2176} }
            switch ($fault) {
                'null' { return $null }
                'throw' { throw 'probe boom' }
                'invalid' { return @{Width=0;Height=2316} }
                'coerced' { return @{Width='904';Height=2316} }
            }
        }
        "accepted pin $resolved"
    } catch { $_.Exception.Message }
    $expected = if ($fault -ceq 'throw') { 'probe boom' } else { 'Capture display ambiguous or missing' }
    if ($reason -cne $expected) { $captureFailures.Add("Match plus ${fault}: $reason") }
}

# A repeated id fails closed; it must never collapse to the legacy single-display path.
$dupMsg = try { Get-MiraxCaptureDisplayId @($foldLines[0], $foldLines[0]) 1812 2176 { return @{Width=1812;Height=2176} }; 'no-throw' } catch { $_.Exception.Message }
if ($dupMsg -cne 'Capture display: duplicate display id') { throw "Duplicate id must throw: $dupMsg" }
'1/1 duplicate-id control'

# Exercise only the caller's capture selection and density expressions with fake reads.
& {
    $tokens = $parseErrors = $null
    $leg = [Management.Automation.Language.Parser]::ParseFile("$PSScriptRoot/Invoke-Leg.ps1", [ref]$tokens, [ref]$parseErrors)
    if ($parseErrors) { throw $parseErrors[0] }
    $assignments = $leg.FindAll({ param($node) $node -is [Management.Automation.Language.AssignmentStatementAst] }, $true)
    $idRead = $assignments | Where-Object { $_.Left.Extent.Text -ceq '$displayIdLines' }
    $select = $leg.Find({ param($node)
        $node -is [Management.Automation.Language.IfStatementAst] -and $node.Clauses[0].Item1.Extent.Text -ceq '$captureIds.Count -gt 1'
    }, $true)
    $calls = [Collections.Generic.List[string]]::new()
    $rotationBudget = @{}; $Serial = 'FIXTURE'
    $display = $fold
    function Sink { $calls.Add('unbounded-ids'); $foldLines }
    function DeviceState($budget) {
        $calls.Add($(if ([object]::ReferenceEquals($budget, $rotationBudget)) { 'bounded-state' } else { 'unbounded-state' }))
        $display
    }
    function Invoke-MiraxInputRead($budget, $tool, $argv) {
        if (![object]::ReferenceEquals($budget, $rotationBudget) -or $tool -cne 'adb' -or ($argv[0..2] -join ',') -cne '-s,FIXTURE,shell') { throw 'Unbound capture query' }
        switch ($argv[3]) {
            'dumpsys SurfaceFlinger --display-id' { $calls.Add('bounded-ids'); $foldLines }
            'wm density -d 0' { $calls.Add('bounded-density'); 'Physical density: 420'; 'Override density: 480' }
            default { throw 'Unexpected capture query' }
        }
    }
    function Invoke-MiraxCaptureProbe($budget, $serial, $id) { & $probeInner $id }
    . ([scriptblock]::Create($idRead.Extent.Text))
    $captureIds = Get-MiraxCaptureDisplayIds $displayIdLines
    $pin = [scriptblock]::Create($select.Extent.Text)
    . $pin
    if ($captureDisplayId -cne $foldId) { throw 'Unique active size did not pin the inner display' }
    $display = $display.Replace('cur=1812x2176', 'cur=1812x2176 cur=904x2316')
    $reason = try { & $pin; 'duplicate cur= accepted' } catch { $_.Exception.Message }
    if ($reason -cne 'Capture display: no unique bound size') { $captureFailures.Add("Active display size: $reason") }
    if (($calls -join ',') -cne 'bounded-ids,bounded-state,bounded-state') { $captureFailures.Add("Capture selection reads: $($calls -join ',')") }
    $densityRead = @($assignments | Where-Object { $_.Left.Extent.Text -ceq '$captureDensity' })
    if ($densityRead.Count -ne 1 -or (& ([scriptblock]::Create($densityRead[0].Right.Extent.Text))) -cne "Physical density: 420`nOverride density: 480" -or
        @($calls -ceq 'bounded-density').Count -ne 1) { $captureFailures.Add('Missing single bounded raw capture density read') }
}

$png = [Convert]::FromHexString('89504E470D0A1A0A0000000D49484452000000010000000108060000001F15C48900000010494441547801010500FAFF000000000000050001647895380000000049454E44AE426082')
$warningBytes = [Text.Encoding]::ASCII.GetBytes('Display 4630947175568309891 (HWC display 0): port=131 pnpId=QCM screenPartStatus=UNSUPPORTED displayName=""')
if (!(Test-MiraxPngBytes $png) -or (Test-MiraxPngBytes $null)) { throw 'PNG byte gate positive or null control failed' }
$badHeaders = [ordered]@{'Warning text'=$warningBytes; 'PNG signature only'=$png[0..7]; 'Truncated IHDR'=$png[0..31]}
$badHeaders['IHDR size'] = $png.Clone(); $badHeaders['IHDR size'][11] = 12
$badHeaders['IHDR type'] = $png.Clone(); $badHeaders['IHDR type'][15] = 0x41
$badHeaders['Zero width'] = $png.Clone(); $badHeaders['Zero width'][19] = 0
$badHeaders['Out-of-range height'] = $png.Clone(); $badHeaders['Out-of-range height'][20] = 0x80
$badHeaders['Changed width with stale CRC'] = $png.Clone(); $badHeaders['Changed width with stale CRC'][19] = 2
# The field vectors carry correct CRCs so the checksum alone cannot reject them.
$prefix = [Convert]::ToHexString($png, 0, 24)
$badHeaders['Reserved color type'] = [Convert]::FromHexString($prefix + '08050000000DA06B67')
$badHeaders['Bit depth invalid for RGBA'] = [Convert]::FromHexString($prefix + '0406000000DAE52988')
$badHeaders['Unknown compression method'] = [Convert]::FromHexString($prefix + '08060100001ED7AEBE')
$badHeaders['Unknown filter method'] = [Convert]::FromHexString($prefix + '0806000100060EF5C8')
$badHeaders['Unknown interlace method'] = [Convert]::FromHexString($prefix + '0806000002F11BA5A5')
if (!(Test-MiraxPngBytes ([Convert]::FromHexString($prefix + '04030000019A3CE92C')))) { throw 'Valid indexed, interlaced IHDR rejected' }

& {
    $tmp = Join-Path ([IO.Path]::GetTempPath()) ("mirax-pngfile-" + [Guid]::NewGuid().ToString('N'))
    New-Item -ItemType Directory -Path $tmp | Out-Null
    try {
        $file = Join-Path $tmp 'fixture.png'
        if (Test-MiraxPngFile $file) { throw 'Missing file must fail the PNG file gate' }
        [IO.File]::WriteAllBytes($file, $png)
        if (!(Test-MiraxPngFile $file)) { throw 'Valid PNG header file must pass the PNG file gate' }
        foreach ($name in $badHeaders.Keys) {
            $raw = [byte[]]$badHeaders[$name]
            if (Test-MiraxPngBytes $raw) { $captureFailures.Add("$name passed the PNG byte gate") }
            [IO.File]::WriteAllBytes($file, $raw)
            if (Test-MiraxPngFile $file) { $captureFailures.Add("$name passed the PNG file gate") }
        }

        $budget = @{Restoring=$true;EndUtc=[DateTimeOffset]::UtcNow.AddSeconds(30);Clock=@{ElapsedMilliseconds=0};BudgetMs=3200}
        foreach ($fault in 'ok','drain','reap') {
            $source = [pscustomobject]@{Bytes=$png; Pending=$null}
            if ($fault -ceq 'drain') { $source.Pending = [Threading.Tasks.TaskCompletionSource[bool]]::new() }
            $source | Add-Member ScriptMethod CopyToAsync {
                param($destination)
                # A valid IHDR prefix appears before EOF, even though stdout is still pending.
                $destination.Write($this.Bytes, 0, $(if ($this.Pending) { 33 } else { $this.Bytes.Length }))
                if ($this.Pending) { return $this.Pending.Task }
                [Threading.Tasks.Task]::CompletedTask
            }
            $source | Add-Member ScriptMethod Dispose { if ($this.Pending) { $null = $this.Pending.TrySetCanceled() } }
            $reader = [pscustomobject]@{HasExited=($fault -cne 'reap');ExitCode=0;Kills=0;Disposed=$false;
                Waits=[Collections.Generic.List[int]]::new();StandardOutput=@{BaseStream=$source};StandardError=[IO.StringReader]::new('')}
            $reader | Add-Member ScriptMethod WaitForExit { param($ms) $this.Waits.Add($ms); $this.HasExited }
            $reader | Add-Member ScriptMethod Kill { $this.Kills++ }
            $reader | Add-Member ScriptMethod Dispose { $this.Disposed=$true }
            function Start-MiraxInputRead {
                param($tool,$argv)
                if ($tool -cne 'adb' -or ($argv -join ',') -cne "-s,FIXTURE,exec-out,screencap,-p,-d,$foldId") { throw 'Unpinned probe dispatch' }
                $reader
            }
            $log = Join-Path $tmp "probe-$fault.log"
            $dims = $null; $reason = ''
            try { $dims = Invoke-MiraxCaptureProbe $budget FIXTURE $foldId $log } catch { $reason = $_.Exception.Message }
            if (!$reader.Disposed -or !$reader.Waits.Count) { throw "Probe fixture did not reach its wait ($fault): $reason" }
            $detail = (Get-Content -LiteralPath $log -Raw).Trim()
            switch ($fault) {
                'ok' {
                    if ($dims.Width -ne 1 -or $dims.Height -ne 1 -or $detail -notmatch 'result=ok width=1 height=1') { throw "Valid pinned probe failed: $reason $detail" }
                }
                'drain' {
                    if ($null -ne $dims -or $reason -notmatch 'stream.*(did not drain|retirement unconfirmed)' -or
                        $detail -notmatch 'result=error' -or !$source.Pending.Task.IsCompleted) {
                        $captureFailures.Add("Stalled stdout not rejected and closed: $reason $detail")
                    }
                }
                'reap' {
                    if ($null -ne $dims -or $reason -notmatch 'worker retirement unconfirmed' -or $detail -notmatch 'result=error' -or
                        $reader.Kills -ne 1 -or $reader.Waits.Count -ne 2 -or $reader.Waits[0] -notin 1..1200 -or
                        $reader.Waits[1] -notin 0..2000 -or ($reader.Waits[0] + $reader.Waits[1]) -gt $budget.BudgetMs) {
                        $captureFailures.Add("Unreaped worker not rejected within budget: waits=$($reader.Waits -join ',') $reason $detail")
                    }
                }
            }
        }
    } finally {
        Remove-Item -Recurse -Force -LiteralPath $tmp
    }
}
if ($captureFailures.Count) {
    $captureFailures | ForEach-Object { "FAIL: $_" }
    throw "$($captureFailures.Count) capture-probe regressions"
}
'4/4 match-plus-unknown controls'
'4/4 capture caller controls'
'31/31 PNG header byte/file controls'
'3/3 bounded pinned probe controls'

# Replace only the process launch; exercise the actual clock batch with a fixture pipe and lease.
& {
    $definition = (Get-Command Measure-MiraxClock).ScriptBlock.Ast.Parent.Extent.Text
    $launch = '[Diagnostics.Process]::Start($info)'
    if (!$definition.Contains($launch)) { throw 'Missing offline clock fixture boundary' }
    . ([scriptblock]::Create($definition.Replace($launch, '(Start-FixtureClock $info)')))
    function Start-FixtureClock($Info) {
        if ($Info.FileName -cne 'adb' -or ($Info.ArgumentList[0..3] -join ' ') -cne '-s FIXTURE shell -T' -or
            !$Info.ArgumentList[4].StartsWith('for i in 1 2 3 4 5; do read -r query')) { throw 'Unexpected clock worker' }
        $spawns.Add($Info)
        $worker
    }
    function New-ClockFixtureTask([string]$Phase) {
        $task = [pscustomobject]@{Phase=$Phase}
        $task | Add-Member ScriptMethod WaitAsync {
            param([TimeSpan]$timeout)
            $waits[$this.Phase].Add([int]$timeout.TotalMilliseconds)
            if (($this.Phase -ceq 'read' -and $case -cin 'mono-read','unreaped','kill-error') -or
                ($this.Phase -ceq 'write' -and $case -ceq 'late-write')) { $budget.Clock.ElapsedMilliseconds = 1000L }
            if ($this.Phase -ceq 'read') { return [Threading.Tasks.Task]::FromResult('123.45') }
            [Threading.Tasks.Task]::CompletedTask
        }
        $task
    }
    $identityFailures = [Collections.Generic.List[string]]::new()
    $started = [DateTime]::new(2026,12,12,10,20,0,[DateTimeKind]::Utc)
    foreach ($case in 'mono-read','utc-exit','no-mono','no-utc','late-write','unreaped','kill-error','guarded','unguarded') {
        $budget = @{Restoring=$false;EndUtc=[DateTimeOffset]::UtcNow.AddMinutes(3);Clock=@{ElapsedMilliseconds=0L};BudgetMs=180000L}
        if ($case -cin 'mono-read','late-write','unreaped','kill-error') { $budget.BudgetMs = 48000L }
        if ($case -ceq 'no-mono') { $budget.BudgetMs = 47000L }
        if ($case -ceq 'no-utc') { $budget.EndUtc = [DateTimeOffset]::UtcNow.AddSeconds(46) }
        if ($case -ceq 'utc-exit') { $budget.EndUtc = [DateTimeOffset]::UtcNow.AddSeconds(49) }
        if ($case -ceq 'unguarded') { $budget = $null }
        $waits = @{}
        foreach ($phase in 'write','flush','read','exit','reap') { $waits[$phase] = [Collections.Generic.List[int]]::new() }
        $spawns = [Collections.Generic.List[object]]::new()
        $rows = [Collections.Generic.List[object]]::new()
        $stdin = [pscustomobject]@{BaseStream=[IO.MemoryStream]::new();Sync=0;Writes=[Collections.Generic.List[string]]::new()}
        $stdin | Add-Member ScriptMethod WriteLine { param($text) $this.Sync++; $this.Writes.Add($text) }
        $stdin | Add-Member ScriptMethod Flush { $this.Sync++ }
        $stdin | Add-Member ScriptMethod Close { $this.Sync++; $this.BaseStream.Dispose() }
        $stdin | Add-Member ScriptMethod WriteLineAsync { param($text) $this.Writes.Add($text); New-ClockFixtureTask write }
        $stdin | Add-Member ScriptMethod FlushAsync { New-ClockFixtureTask flush }
        $stdout = [pscustomobject]@{Disposed=$false}
        $stdout | Add-Member ScriptMethod ReadLineAsync { New-ClockFixtureTask read }
        $stdout | Add-Member ScriptMethod Dispose { $this.Disposed=$true }
        $worker = [pscustomobject]@{StandardInput=$stdin;StandardOutput=$stdout;HasExited=$false;ExitCode=0;Kills=0;Disposed=$false;
            Id=4321;StartTime=$started}
        if ($case -ceq 'kill-error') {
            $worker | Add-Member ScriptProperty StartTime { throw 'fixture clock creation time unavailable' } -Force
        }
        $worker | Add-Member ScriptMethod Kill {
            $this.Kills++
            if ($case -ceq 'kill-error') { throw 'fixture clock kill failed' }
        }
        $worker | Add-Member ScriptMethod WaitForExit {
            param($ms)
            if ($this.Kills) { $waits.reap.Add($ms); $this.HasExited = $case -cne 'unreaped' }
            else {
                $waits.exit.Add($ms)
                if ($case -ceq 'utc-exit') { $budget.EndUtc = [DateTimeOffset]::UtcNow.AddSeconds(46) }
                $this.HasExited = $true
            }
            $this.HasExited
        }
        $worker | Add-Member ScriptMethod Dispose { $this.Disposed=$true; $this.Id=0 }
        $failure = $null
        try { Measure-MiraxClock FIXTURE fixture $budget | ForEach-Object { $rows.Add($_) } }
        catch { $failure = $_.Exception }
        if ($null -ne $budget -and $case -cnotin 'unreaped','kill-error' -and $budget.ContainsKey('UnreapedClock')) {
            throw "Unexpected unreaped clock signal: $case"
        }
        if ($case -cin 'no-mono','no-utc') {
            if ($failure -isnot [TimeoutException] -or $spawns.Count -or $rows.Count) { throw "Clock $case started without reap reserve" }
            continue
        }
        if ($case -cin 'guarded','unguarded') {
            if ($failure -or $rows.Count -ne 5 -or @($rows | Where-Object { $_.Tag -cne 'fixture' -or $_.Uptime -cne '123.45' }).Count -or
                ($stdin.Writes -join ',') -cne 'sample,sample,sample,sample,sample') { throw "Clock $case did not return a five-sample batch: $failure" }
        } elseif (!$failure -or $rows.Count) { throw "Clock $case accepted $($rows.Count) samples; read waits=$($waits.read -join ',')" }
        if ($spawns.Count -ne 1 -or !$worker.Disposed -or @($waits.Values | ForEach-Object { $_ } | Where-Object { $_ -notin 0..4000 }).Count) {
            throw "Unbounded clock worker: $case"
        }
        $sync = if ($case -ceq 'unguarded') { 11 } else { 0 }
        if ($stdin.Sync -ne $sync) { throw "Unexpected blocking stdin on $case" }
        if ($case -cin 'mono-read','late-write','unreaped','kill-error') {
            if ($waits.write.Count -ne 1 -or $waits.write[0] -notin 1..1000 -or $worker.Kills -ne 1) { throw "Monotonic clock budget lost: $case" }
            if ($case -ceq 'late-write') {
                if ($waits.flush.Count -or $waits.read.Count) { throw 'Continued I/O after write expiry' }
            } elseif ($waits.read.Count -ne 1 -or $waits.read[0] -notin 1..1000) { throw "Monotonic clock read budget lost: $case" }
            if ($case -cne 'kill-error' -and ($waits.reap.Count -ne 1 -or $waits.reap[0] -notin 1..2000)) { throw "Unbounded clock reap: $case" }
        }
        if ($case -ceq 'utc-exit' -and ($waits.exit.Count -ne 1 -or $waits.exit[0] -notin 1..2000 -or !$stdout.Disposed)) { throw 'UTC clock exit bound lost' }
        if ($case -ceq 'unguarded' -and ($waits.exit[0] -ne 4000 -or ($waits.read -join ',') -cne '4000,4000,4000,4000,4000')) { throw 'Legacy clock waits changed' }
        if ($case -cin 'unreaped','kill-error') {
            if ($failure -isnot [AggregateException] -or $failure.InnerExceptions[0].GetBaseException() -isnot [TimeoutException] -or
                $failure.InnerExceptions[1].GetBaseException().Message -notmatch 'retirement unconfirmed|fixture clock kill failed') {
                throw "Clock retirement masked the read failure: $case $failure"
            }
            $identity = $budget['UnreapedClock']
            $expectedStart = if ($case -ceq 'unreaped') { $started.ToString('o') } else { $null }
            if ($identity -isnot [hashtable] -or $identity.Pid -ne 4321 -or $identity.StartUtc -cne $expectedStart -or
                !$identity.ContainsKey('StartUtc') -or $identity.Count -ne 2) {
                $identityFailures.Add("Clock ${case}: missing or invalid unreaped worker identity")
            }
            if ($failure.Message -cnotlike 'ADB clock worker retirement unconfirmed*') {
                $identityFailures.Add("Clock ${case}: unconfirmed exit not distinguished")
            }
        }
    }
    if ($identityFailures.Count) { throw ($identityFailures -join '; ') }
}
'9/9 clock-batch controls, including unreaped and kill-error identities'
