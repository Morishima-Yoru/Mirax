# Fixture only. No host or phone interaction.
param([switch]$ContactChild, [switch]$LoseWindow)
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
. "$PSScriptRoot/Measure-Link.ps1"
. "$PSScriptRoot/Retained.ps1"
. "$PSScriptRoot/PointerSession.ps1"

# Exercise the preview's command pipe without creating a window or synthesizing Windows input.
if ($ContactChild) {
    . "$PSScriptRoot/PointerContact.Tests.ps1" -FixturesOnly
    $until = [DateTimeOffset]::UtcNow.AddSeconds(15)
    $pipe = [Console]::OpenStandardInput()
    try {
        [Console]::WriteLine('READY')
        $channel = Open-MiraxPreviewChannel $pipe $nonce 28
        [Console]::WriteLine('TICKS 2')
        $attach = {
            param($request)
            $sequence = New-Sequence $request.Kind $request.Devices
            $sequence | Add-Member ScriptMethod Check {} -Force
            $sequence | Add-Member ScriptMethod Dispose { $this.Finish($script:arm.AddMilliseconds(20), $script:start + 30) }
            $sequence
        }
        do {
            try { $reply = Update-MiraxContact $channel ([IntPtr]51) 2 $until $attach -CheckResponse { !$LoseWindow } }
            catch {
                if (!$LoseWindow -or $_.Exception.Message -cne 'Input: response target lost') { throw }
                [Console]::WriteLine('RESPONSE DENIED')
                return
            }
            if ($channel.Contact -and !$channel.Done -and $channel.Pending.IsCompleted -and !$channel.Contact.Down) {
                Observe $channel.Contact (New-Packet Down $channel.Contact.Arm.Kind)
                $hover = New-Packet Update $channel.Contact.Arm.Kind
                $hover.Id = $hover.MessageId = 11
                $hover.Flags = [MultiTouchProbe]::POINTER_FLAG_UPDATE
                $hover.DeviceSha256 = $third
                Observe $channel.Contact $hover
                Observe $channel.Contact (New-Packet Update $channel.Contact.Arm.Kind)
                Observe $channel.Contact (New-Packet Up $channel.Contact.Arm.Kind)
            }
            if (!$channel.Done) { Start-Sleep -Milliseconds 10 }
        } until ($channel.Done)
        if ($reply.Tag) { [Console]::WriteLine("RESPONSE $($reply.Tag)") }
        if (Update-MiraxContact $channel ([IntPtr]51) 3 $until $attach) { throw 'Duplicate response' }
    } finally { $pipe.Dispose() }
    return
}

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
    $guard.Nonce = 'a' * 32
    $guard.EnabledRoutes = @(Routes 11)
    $guard.EnabledRoutes | ForEach-Object { $_.Gdi = $target.Screen }
    $saved = @{}
    if ('MiraxCastShortcut' -as [type]) { throw 'Run fixtures in a clean process' }
    Add-Type 'public static class MiraxCastShortcut { public static System.IntPtr Other; public static System.IntPtr PatternWindow() => Other; }'
    function Invoke-MiraxInputObservation($Budget, $Sensor) {
        if ($Sensor -cne 'Routes' -or !$checks.Contains($case) -or $grants.Contains($case)) { throw 'Unexpected route check' }
        $current = @(Routes 11)
        $current | ForEach-Object { $_.Gdi = $target.Screen }
        switch ($case) {
            'replaced' { $current[5].DeviceSha256 = 'f' * 64 }
            'swapped' { $current[0].Kind = 'Pen'; $current[10].Kind = 'Touch' }
            'partial' { $current = $current[1..10] }
            'primary' { $current[0].IsPrimary = $true }
            'contacts' { $current[0].MaxContacts = 2 }
            'expired' { $Budget.Clock.ElapsedMilliseconds += 8001 }
            { $_ -in 'tight','leg-tight' } {
                $remaining = Get-MiraxInputWait $Budget
                if ($remaining -ne 2100) { throw "Route query had $remaining ms for $case" }
                $Budget.Clock.ElapsedMilliseconds += 2100
                throw [TimeoutException]::new('Input: route timeout')
            }
            'unavailable' { throw [IO.IOException]::new('Input: unavailable') }
            'malformed' { return '[invalid' }
            'competing' { [MiraxCastShortcut]::Other = [IntPtr]42 }
            'started' { [array]::Reverse($current) }
        }
        ConvertTo-Json -InputObject $current -Compress
    }
    function Out-File([string]$FilePath, [switch]$NoClobber) {
        if (!$NoClobber -or $FilePath -cne 'fixture/input-handoff.json' -or $grants.Contains($case)) { throw 'Unsafe receipt' }
        $sample = $input | ConvertFrom-Json -DateKind String
        if ($sample.Nonce -cne $guard.Nonce -or $sample.Target.MonitorSha256 -cne $target.MonitorSha256 -or !$sample.Utc) {
            throw 'Unbound handoff receipt'
        }
        $saved.Add($case, $sample)
    }
    function Start-Process { throw 'Preview started before handshake' }
    function Start-MiraxPreview {
        if ($case -ceq 'leg-tight') { $guard.Clock.ElapsedMilliseconds += 4900 }
        $worker
    }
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
    $cases = 'lost','late','blocked','replaced','swapped','partial','primary','contacts','expired','unavailable','tight','leg-tight','malformed','competing','started'
    foreach ($case in @('bad-ready','ready-timeout','short-ready','wall-ready') + $cases) {
        [MiraxCastShortcut]::Other = [IntPtr]::Zero
        $guard.WindowStarted=$guard.WindowRetired=$false
        $guard.Failure=$null
        $guard.Clock.ElapsedMilliseconds=0
        $guard.BudgetMs = if ($case -ceq 'leg-tight') { 54000 } else { 90000 }
        $ready = if ($case -ceq 'bad-ready') { 'not-ready' } else { 'READY' }
        $worker = [pscustomobject]@{HasExited=$false;Disposed=$false;Waits=[Collections.Generic.List[int]]::new();
            StandardInput=[IO.StringWriter]::new();StandardOutput=[IO.StringReader]::new($ready);
            StandardError=[IO.StringReader]::new('')}
        $guard.EndUtc = [DateTimeOffset]::UtcNow.AddSeconds(90)
        if ($case -in 'started','ready-timeout','short-ready','wall-ready') {
            if ($case -eq 'short-ready') { $guard.BudgetMs = 54000 }
            if ($case -eq 'wall-ready') { $guard.EndUtc = [DateTimeOffset]::UtcNow.AddSeconds(54) }
            $startup = [pscustomobject]@{Result='READY';Delay=if ($case -eq 'ready-timeout') { 12001 } else { 9633 }}
            $startup | Add-Member ScriptMethod Wait {
                param($ms)
                if ($ms -gt 12000 -or ($case -in 'short-ready','wall-ready' -and $ms -gt 7000)) { throw "Unsafe READY budget: $ms" }
                $guard.Clock.ElapsedMilliseconds += [Math]::Min($ms,$this.Delay)
                if ($case -eq 'started' -and $ms -lt $this.Delay) { throw "Cold READY rejected at $ms ms" }
                return $ms -ge $this.Delay
            }
            $worker.StandardOutput | Add-Member ScriptMethod ReadLineAsync { $startup } -Force
        }
        $worker | Add-Member ScriptMethod WaitForExit { param($ms) $this.Waits.Add($ms); $this.HasExited }
        $worker | Add-Member ScriptMethod Kill { $this.HasExited=$true }
        $worker | Add-Member ScriptMethod Dispose { $this.Disposed=$true }
        Reject { Invoke-MiraxPointerPreview $guard $target 'fixture' {
            $checks.Add($case)
            if ($case -ceq 'lost') { throw 'Input: binding lost' }
            if ($case -ceq 'late') { $guard.BudgetMs=51000 }
            if ($case -ceq 'blocked') { throw 'Input: competing window' }
            if ($case -ceq 'tight') { $guard.Clock.ElapsedMilliseconds += 3900 }
        } }
        if ($case -ceq 'malformed' -and $guard.Failure -cnotlike 'Input: invalid route observation*') {
            throw 'Malformed inventory lost its diagnosis'
        }
        if ($case -in 'tight','leg-tight') {
            $after = if ($case -ceq 'leg-tight') { 2000 } else { 8000 }
            if ($guard.Failure -cne 'Input: route timeout' -or $worker.Waits[-1] -ne 2000 -or (Get-MiraxInputWait $guard) -ne $after) {
                throw 'Handoff timeout consumed preview retirement or leaked into consent recovery'
            }
        }
        $armed = $case -ceq 'started'
        if (!$guard.WindowRetired -or !$worker.Disposed -or !$worker.HasExited -or $guard.Lost -or
            $guard.WindowStarted -ne $armed -or ($worker.StandardInput.ToString().Trim() -ceq 'SHOW') -ne $armed -or
            ($worker.Waits | Measure-Object -Sum).Sum -gt 8000) { throw "Unsafe preview $case" }
    }
    if (($checks -join ',') -cne ($cases -join ',')) { throw 'Preview handoff did not revalidate' }
    if ($saved.Count -ne 9 -or $saved.replaced.Routes[5].DeviceSha256 -cne ('f'*64) -or $saved.primary.Mapped -or
        !$saved.started.Mapped -or $saved.started.Routes[0].Kind -cne 'Pen') { throw "Missing handoff evidence: $($saved.Keys -join ',')" }
    if (($grants -join ',') -cne 'started') { throw 'Only the live validated child can receive foreground permission' }
    function Start-MiraxPreview { throw 'Unexpected dispatch' }
    Reject { Invoke-MiraxPointerPreview $guard $target 'fixture' {} }
    $guard.WindowStarted=$false
    $guard.BudgetMs=49000
    Reject { Invoke-MiraxPointerPreview $guard $target 'fixture' {} }
}
'21/21 bounded preview and digitizer handoff controls'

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

& {
    . "$PSScriptRoot/PointerWindow.ps1"
    Import-MiraxPointerWindowTypes
    function Handshake([string]$Text, [int]$Seconds = 28) {
        $pipe = [IO.MemoryStream]::new([Text.Encoding]::ASCII.GetBytes($Text))
        try { Open-MiraxPreviewChannel $pipe ('b'*32) $Seconds } finally { $pipe.Dispose() }
    }
    if ($null -ne (Handshake "SHOW`r`n" 3)) { throw 'Passive preview acquired a contact channel' }
    Reject { Handshake "WATCH $('b'*32)`n" 3 }
    Reject { Handshake "WATCH $('a'*32)`n" }
    Reject { Handshake "WATCH $('b'*32)" }
    Reject { Handshake "WATCH $('b'*32)`nARM`n" }
    Reject { Handshake "$('X'*800)`n" }
    Reject { Handshake "SH`0OW`n" 3 }
    '7/7 exclusive preview pipe controls'
    foreach ($ticks in 1,2) {
        $command = "ARM $('b'*32) Pen 8000 $('c'*64)"
        $watch = @{Pending=[Threading.Tasks.Task]::FromResult($command);Nonce='b'*32;Contact=$null;Done=$false}
        $until = [DateTimeOffset]::UtcNow.AddSeconds($(if ($ticks -eq 1) { 15 } else { 4 }))
        Reject { Update-MiraxContact $watch ([IntPtr]51) $ticks $until { throw 'Unsafe attach' } }
        if (!$watch.Done) { throw 'Reused early or expired command' }
    }
    '2/2 insufficient ticks and deadline controls'
}

. "$PSScriptRoot/PointerMarker.ps1"
. "$PSScriptRoot/PointerContact.ps1"
$token = '2c59320e60b94716921deaa57e256fc6'
# Replay the pipe bytes through the same sequence rules, without a live observer or a new response.
function Test-ContactReplay($Record) {
    $a = $Record.Arm
    $sequence = [MiraxPointerContact+Sequence]::new($a.Left, $a.Top, $a.Width, $a.Height, $a.Kind,
        [string[]]$a.Devices, [DateTimeOffset]$a.Utc, $a.Qpc, $a.TimeoutMs, $a.QpcFrequency)
    foreach ($sample in $Record.Events) {
        if ($sample.Event -ceq 'Check') {
            $sequence.Check([DateTimeOffset]$sample.Utc, $sample.ObservedQpc)
        } else {
            $packet = [MiraxPointerContact+Packet]::new()
            foreach ($key in [MiraxPointerContact+Packet].GetFields().Name) { $packet.$key = $sample.$key }
            $sequence.Observe($packet, [DateTimeOffset]$sample.Utc, $sample.ObservedQpc)
        }
    }
    $sequence.Finish([DateTimeOffset]$Record.Seal.Utc, $Record.Seal.ObservedQpc)
    return $sequence.TakeEventId($Record.DispatchQpc) -ceq $sequence.Arm.EventId
}
function Check-Child([string]$Kind, [string]$Eof = '', [switch]$LoseWindow) {
    $info = [Diagnostics.ProcessStartInfo]::new("$PSHOME/pwsh.exe")
    $info.UseShellExecute = $false
    $info.CreateNoWindow = $true
    $info.RedirectStandardInput = $info.RedirectStandardOutput = $info.RedirectStandardError = $true
    $info.StandardInputEncoding = [Text.Encoding]::ASCII
    foreach ($arg in '-NoProfile','-NonInteractive','-STA','-File',$PSCommandPath,'-ContactChild') { $info.ArgumentList.Add($arg) }
    if ($LoseWindow) { $info.ArgumentList.Add('-LoseWindow') }
    $child = [Diagnostics.Process]::Start($info)
    try {
        $errors = $child.StandardError.ReadToEndAsync()
        function Reply {
            $line = $child.StandardOutput.ReadLineAsync().WaitAsync([TimeSpan]::FromSeconds(12)).GetAwaiter().GetResult()
            if (!$line) { throw "Child ended early: $($errors.GetAwaiter().GetResult())" }
            $line
        }
        if ((Reply) -cne 'READY') { throw 'Missing ready' }
        $child.StandardInput.WriteLine("WATCH $token")
        if ((Reply) -cne 'TICKS 2') { throw 'Watch failed' }
        $devices = @('a'*64)
        if ($Kind -ceq 'Touch') { $devices += @(1..9 | ForEach-Object { $_.ToString('x64') }) }
        $command = "ARM $token $Kind 1000 $($devices -join ',')"
        $child.StandardInput.WriteLine($command)
        $line = Reply
        # Bracket the fixture's fixed clocks, not the current desktop clock.
        $at = [DateTimeOffset]'2026-12-12T13:00:00Z'
        $frequency = [Diagnostics.Stopwatch]::Frequency
        $timing = @{SentUtc=$at.AddMilliseconds(-1);ReadUtc=$at.AddMilliseconds(1);EndUtc=$at.AddSeconds(2);
            SentQpc=999999L;ReadQpc=1000001L;EndQpc=(1000000L + 2*$frequency)}
        $binding = @{Command=$command;Nonce=$token;Child=$child;Handle=[IntPtr]51;Timing=$timing;
            Bounds=[Drawing.Rectangle]::new(-1500,-600,1000,800);Seen=[Collections.Generic.HashSet[string]]::new()}
        if ($LoseWindow) {
            $eventId = ($line.Substring(6) | ConvertFrom-Json -DateKind String).Arm.EventId
            $pair = $devices[0,1] -join '","'
            $changes = @(
                $line.Replace('"Left":-1500','"Left":-1499'), $line.Replace($pair,($devices[1,0] -join '","')),
                $line.Replace('"Touch"','"Pen"'), $line.Replace('"TimeoutMs":1000','"TimeoutMs":999'),
                $line.Replace('"Hwnd":51','"Hwnd":52'), $line.Replace('"Hwnd":51','"Hwnd":"51"'),
                $line.Replace('"Hwnd":51','"Hwnd":52,"Hwnd":51'), $line.Replace('"Hwnd":51,',''),
                $line.Replace('"Hwnd":51','"Extra":0,"Hwnd":51'), $line.Replace($token,('b'*32)),
                $line.Replace($eventId,$token), $line.Replace($eventId,('G'*32)),
                $line.Replace(('"Pid":'+$child.Id),'"Pid":0'), $line.Replace(('"QpcFrequency":'+$frequency),'"QpcFrequency":1'),
                $line.Replace('"Qpc":1000000','"Qpc":1000000.0'), $line.Replace('"Qpc":1000000','"Qpc":9223372036854775807'),
                $line.Replace('+00:00','+01:00'), "${line}`n", 'ARMED {', ('X'*2049)
            )
            foreach ($bad in $changes) {
                if ($bad -ceq $line) { throw 'Ineffective ARMED mutation' }
                Reject { $null = Confirm-MiraxArmReceipt @binding -Line $bad }
            }
            $outside = @{SentUtc=$at.AddTicks(1);ReadUtc=$at.AddSeconds(1);EndUtc=$at.AddSeconds(1);
                SentQpc=1000001L;ReadQpc=(1000000L+$frequency);EndQpc=(1000000L+$frequency)}
            foreach ($key in $outside.Keys) {
                $binding.Timing = $timing.Clone()
                $binding.Timing[$key] = $outside[$key]
                Reject { $null = Confirm-MiraxArmReceipt @binding -Line $line }
            }
            $binding.Timing = $timing
            if ($binding.Seen.Count) { throw 'Invalid reply claimed the event ID' }
            "PASS: $($changes.Count) changed ARMED frames and $($outside.Count) clock boundaries rejected"
        }
        $armed = Confirm-MiraxArmReceipt @binding -Line $line
        $id = $armed.Arm.EventId
        if (!$binding.Seen.Contains($id) -or $binding.Seen.Count -ne 1) { throw 'Unclaimed arm' }
        Reject { $null = Confirm-MiraxArmReceipt @binding -Line $line }
        if ($Eof -cne 'before') { $child.StandardInput.WriteLine("DISPATCH $token $id 1000001") }
        if ($Eof) { $child.StandardInput.Close() }
        if ((Reply) -cnotmatch '^CONTACT (\{.*\})$') { throw 'Missing contact receipt' }
        $record = $Matches[1] | ConvertFrom-Json -DateKind String
        $drain = $child.StandardOutput.ReadToEndAsync()
        if (!$child.WaitForExit(4000) -or $child.ExitCode -or $errors.Result -or $record.Arm.EventId -cne $id -or
            $record.Hwnd -ne 51 -or $record.Pid -ne $child.Id -or $record.Nonce -cne $token) { throw 'Lost child identity' }
        $binding.Seen.Clear()
        Reject { $null = Confirm-MiraxArmReceipt @binding -Line $line }
        if ($Eof) {
            if ($drain.Result -or !$record.Failure -or $record.Tag) { throw "EOF $Eof DISPATCH credited a marker" }
        } elseif ($LoseWindow) {
            if (!$record.Tag -or $drain.Result.TrimEnd() -cne 'RESPONSE DENIED') { throw 'Painted after foreground loss' }
        } else {
            $tag = Get-MiraxInputMarker $token $id @()
            if ($record.DispatchQpc -ne 1000001 -or $record.Failure -or $record.Down.Id -ne 10 -or $record.Up.Id -ne 10 -or
                $record.Tag -cne $tag -or $drain.Result.TrimEnd() -cne "RESPONSE $tag") { throw 'Unbound or repeated marker' }
            if (($record.Arm | ConvertTo-Json -Compress) -cne ($armed.Arm | ConvertTo-Json -Compress) -or
                ($record.Arm.Devices -join ',') -cne ($devices -join ',') -or
                $record.Arm.QpcFrequency -ne [Diagnostics.Stopwatch]::Frequency -or
                ($record.Events.Event -join ',') -cne 'Down,Check,Update,Up' -or
                $record.Events[1].PSObject.Properties.Name.Count -ne 3 -or $record.Events[1].ObservedQpc -ne 1000016 -or
                $record.Seal.Event -cne 'Finish' -or $record.Seal.ObservedQpc -ne 1000030) { throw 'Lost observer timeline' }
            foreach ($sample in $record.Down,$record.Up) {
                if ($sample.HistoryCount -ne 1 -or $sample.MessageId -ne 10 -or !$sample.ReadOk -or !$sample.TargetMatches) {
                    throw 'Lost native packet evidence'
                }
            }
            if (!$record.Down.DownVerified -or $record.Up.DownVerified -or !(Test-ContactReplay $record)) {
                throw 'Could not replay the sealed contact'
            }
            $record.Events[2].HistoryCount = 2
            if (Test-ContactReplay $record) { throw 'Replay accepted an unobserved update' }
        }
        "PASS: $Kind child=$($child.Id) exit=$($child.ExitCode) EOF=$Eof lostWindow=$LoseWindow sealedTag=$($record.Tag)"
    } finally {
        try {
            if (!$child.HasExited) { $child.Kill(); if (!$child.WaitForExit(2000)) { throw 'Fixture retirement failed' } }
        } finally { $child.Dispose() }
    }
}
Check-Child Touch -LoseWindow
Check-Child Pen -Eof after
Check-Child Pen -Eof before
Check-Child Pen
Check-Child Touch
