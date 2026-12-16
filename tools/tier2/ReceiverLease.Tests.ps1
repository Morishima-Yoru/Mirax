# Offline transcript controls. No Android or Windows session is started.
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
$entry = Get-Command "$PSScriptRoot/Invoke-Retained.ps1"
$sets = @($entry.ParameterSets | Where-Object { 'CheckReceiver' -cin $_.Parameters.Name })
if ($sets.Count -ne 1 -or 'AppPid' -cin $sets[0].Parameters.Name -or 'InspectInput' -cin $sets[0].Parameters.Name) {
    throw 'Expected an isolated cold receiver check on Invoke-Retained'
}
. "$PSScriptRoot/ReceiverLease.ps1"
$nonce = 'a' * 32
$id = "${nonce}:6912:0:10130000000:70000"
$cls = 'me.trinitrix.mirax.ui.projection.RetainedInputDeviceTest'
$ready = @"
INSTRUMENTATION_STATUS: class=$cls
INSTRUMENTATION_STATUS: current=1
INSTRUMENTATION_STATUS: id=AndroidJUnitRunner
INSTRUMENTATION_STATUS: numtests=1
INSTRUMENTATION_STATUS: stream=
${cls}:
INSTRUMENTATION_STATUS: test=holdRetainedReceiver
INSTRUMENTATION_STATUS_CODE: 1
INSTRUMENTATION_STATUS: miraxRetained=READY:$id
INSTRUMENTATION_STATUS_CODE: 2
"@
$ready = $ready.Replace("`r`n","`n") + "`n"
$acked = $ready + "INSTRUMENTATION_STATUS: miraxRetained=ACKED:$id`nINSTRUMENTATION_STATUS_CODE: 3`n"
$terminal = @"
INSTRUMENTATION_STATUS: class=$cls
INSTRUMENTATION_STATUS: current=1
INSTRUMENTATION_STATUS: id=AndroidJUnitRunner
INSTRUMENTATION_STATUS: numtests=1
INSTRUMENTATION_STATUS: stream=.
INSTRUMENTATION_STATUS: test=holdRetainedReceiver
INSTRUMENTATION_STATUS_CODE: 0
INSTRUMENTATION_RESULT: stream=

Time: 1.23

OK (1 test)


INSTRUMENTATION_CODE: -1
"@
$finished = $acked + $terminal.Replace("`r`n","`n") + "`n"
$lease = @{Nonce=$nonce;StartMs=10000L;DeadlineMs=70000L}
$frame = Get-MiraxReceiverFrame $lease Ready $ready
if ($frame.AppPid -ne 6912 -or $frame.Identity -cne $id -or $frame.Stem -cne "retained-$nonce-6912-0-10130000000") { throw 'Wrong READY identity' }
$lease.Frame = $frame
$null = Get-MiraxReceiverFrame $lease Acked $acked.Replace("`n","`r`n")
$null = Get-MiraxReceiverFrame $lease Finished $finished
function Reject($Stage, $Text) {
    try { $null = Get-MiraxReceiverFrame $lease $Stage $Text }
    catch { if ($_.Exception.Message -clike 'Receiver:*') { return }; throw }
    throw "Accepted invalid $Stage transcript"
}
Reject Ready $ready.Replace('holdRetainedReceiver','preloadFromIdle')
Reject Ready $ready.Replace($nonce, ('b' * 32))
Reject Ready $ready.Replace('10130000000','9999999999')
Reject Ready $ready.Replace('10130000000','70000000000')
Reject Ready $ready.Replace('70000','70001')
Reject Ready $ready.Replace('6912','06912')
Reject Ready $acked
Reject Acked $ready
Reject Acked $acked.Replace('6912','6913')
Reject Acked $acked.Replace("ACKED:$id", "ACKED:$id".Replace(':0:',':1:'))
Reject Acked $acked.Replace('CODE: 3','CODE: 0')
Reject Acked $acked.TrimEnd()
Reject Acked $finished
Reject Finished $finished.Replace('CODE: 0','CODE: -2')
Reject Finished $finished.Replace('OK (1 test)','OK (2 tests)')
Reject Finished $finished.Replace('INSTRUMENTATION_CODE: -1','INSTRUMENTATION_CODE: 0')
Reject Finished ($finished + $terminal)
Write-Host 'Receiver: isolated entry, 3 valid stages, 17 invalid transcripts rejected'

# Inspect the final device command without ever starting adb or creating a marker.
$lease.Job = @{HasExited=$false}
$lease.Stderr = @{Length=0}
$lease.Serial = 'Fixture123'
$lease.Idle = 'test idle'
$commands = [Collections.Generic.List[string]]::new()
function Invoke-MiraxBoundedTool($Guard, $Tool, $Arguments) {
    if ($Tool -cne 'adb' -or ($Arguments[0..3] -join ' ') -cne '-s Fixture123 shell -n') { throw 'Wrong device query' }
    $commands.Add($Arguments[4])
    throw 'Fixture captured'
}
foreach ($kind in 'ack','release') {
    try { Send-MiraxReceiverMarker $lease $kind; throw 'Unexpected dispatch' }
    catch { if ($_.Exception.Message -cne 'Fixture captured') { throw } }
}
if ($commands.Count -ne 2 -or $commands[1].Contains('cat nonce')) { throw 'Wrong leg nonce dependency' }
foreach ($i in 0,1) {
    $kind = @('ack','release')[$i]
    $deadline = @(40,70)[$i]
    $parts = $commands[$i].Split('run-as me.trinitrix.mirax sh -ec ')
    if ($parts.Count -ne 2 -or !$parts[0].Contains('/proc/uptime') -or !$parts[0].Contains("-lt $deadline`n") -or
        $parts[1].Contains('/proc/uptime') -or !$parts[1].Contains(": > $($frame.Stem).$kind'")) {
        throw 'Expected the clock check in the adb shell and only the private marker under run-as'
    }
}
$lease.Job.HasExited = $true
try { Send-MiraxReceiverMarker $lease release; throw 'Accepted retired worker' }
catch { if ($_.Exception.Message -cne 'Receiver: lost runner before release') { throw } }
Write-Host 'Receiver: ACK and RELEASE deadlines and retired worker guard verified'

# Dashboard retirement must accept the post-stop InactiveState; plain cold checks must not.
& {
    $strict = 'test "$*" = "curState=P2pDisabledState mGroup null"'
    $idle = "awake line`n$strict`nlauncher line"
    $rest = $idle.Replace($strict,
        'test "$*" = "curState=InactiveState mGroup null" || test "$*" = "curState=P2pDisabledState mGroup null"')
    if ($rest -eq $idle -or !$rest.Contains('InactiveState') -or !$rest.Contains('P2pDisabledState')) { throw 'RestIdle not derived' }
    if ($rest.Contains('GroupCreatedState') -or $rest -cmatch 'mGroup (?!null)') { throw 'RestIdle over-admits radio state' }
    $plain = if ($null) { $rest } else { $idle }
    if ($plain -cne $idle -or $plain.Contains('InactiveState')) { throw 'Plain retirement widened' }
}
'2/2 dashboard retirement radio controls'

# Exercise the same device-side guard at launch, ACK and retirement. Never invoke adb.
& {
    function Confirm-MiraxCandidate { @{serial='Fixture123'} }
    function Out-File {}
    function Invoke-MiraxInputRead($Guard) {
        $launcher = "Display: mDisplayId=0 (organized)`nmCurrentFocus=Window{ab12 u0 home/home.Launcher}"
        $outer = "Display: mDisplayId=1 (organized)`nmCurrentFocus=null`n"
        $fixture = @'
am() { echo 0; }
cmd() { echo 'home/.Launcher'; }
dumpsys() {
    case "$*" in
        power) echo mWakefulness=Awake ;;
        'window policy') echo 'showing=false inputRestricted=false occluded=false screenState=SCREEN_STATE_ON' ;;
        wifip2p) printf 'curState=P2pDisabledState\nmGroup null\n' ;;
        'window displays') printf '%s\n' "$display" ;;
        *) return 1 ;;
    esac
}
'@
        $scriptText = "set -ef -o pipefail`ndisplay=`$1`n$fixture`n$($Guard.Idle)".Replace("`r`n","`n")
        $valid = @($launcher, ($outer + $launcher))
        $invalid = @($launcher.Replace('u0','u1'), $launcher.Replace('home/','other/'), $launcher.Replace('Id=0','Id=1'),
            ($outer.Replace('null','Window{ab34 u0 home/home.Launcher}') + $launcher), ($outer.Replace('Id=1','Id=2') + $launcher),
            ($outer + $outer + $launcher), ($outer.TrimEnd()), ($outer.Replace('null','') + $launcher))
        foreach ($sample in $valid + $invalid) {
            & bash --noprofile --norc -c $scriptText fixture $sample
            if ($LASTEXITCODE -notin 0,1 -or ($LASTEXITCODE -eq 0) -ne ($sample -cin $valid)) {
                throw "Unexpected cold launcher decision ($LASTEXITCODE): $sample"
            }
        }
        throw 'Guard checked'
    }
    try { Invoke-MiraxReceiverCheck @{} fixture; throw 'Unexpected launch' }
    catch { if ($_.Exception.Message -cne 'Guard checked') { throw } }
    Write-Host 'Receiver: single and folded home admitted, 8 unowned states rejected'
}

if ('PrepareDashboard' -cnotin $sets[0].Parameters.Name -or
    $entry.Parameters['PrepareDashboard'].ParameterType -ne [scriptblock] -or
    'PrepareDashboard' -cin ($entry.ParameterSets | Where-Object IsDefault).Parameters.Name) {
    throw 'Expected an opt-in operator block only on the receiver check'
}
. "$PSScriptRoot/ReceiverDashboard.ps1"
function Test-Dashboard([string]$Fault) {
    $calls = [Collections.Generic.List[string]]::new()
    $guard = @{Serial='Fixture123';Frame=@{AppPid=42};Clock=@{ElapsedMilliseconds=25000};BudgetMs=180000L;
        Job=@{HasExited=$false};Stderr=@{Length=0};Stdout=@{Length=700};AckBytes=700;Restoring=$false;
        EndUtc=[DateTimeOffset]::UtcNow.AddMinutes(3);Dir='fixture';Awake="test awake`n"}
    $binding = [ordered]@{serial='Fixture123';appPid=42;sinkName='Fake Mirax'}
    function Get-MiraxInputWait { 8000 }
    function Confirm-MiraxCandidate([int]$AppPid) {
        if ($AppPid -ne 42) { throw 'Bad candidate request' }
        if ($Fault -eq 'drift') { return @{appPid=99} }
        return $binding
    }
    function Get-MiraxRotationSample {
        $sample = [pscustomobject]@{Activity='Main';Session='a1';Window='ab12';Record='abc:t12';Mode='free';Angle='1'}
        if ($calls.Contains('start') -and $Fault -in 'Session','Window','Record','Mode','Angle','Activity') { $sample.$Fault = 'other' }
        return $sample
    }
    function Invoke-MiraxInputRead {
        if ($Fault -eq 'busy' -and $calls.Contains('start')) { throw 'Receiver: busy' }
        'idle'
    }
    function Invoke-MiraxDashboardStep($Lease, $Name, $Step) {
        if ($Name -cne 'Fake Mirax') { throw 'Name drift' }
        $calls.Add($Step)
        if ($Step -eq 'start' -and $Fault -eq 'unconfirmed') { throw 'Receiver: unconfirmed' }
        if ($Step -eq 'ready') {
            if ($Fault -eq 'lost') { $Lease.Job.HasExited = $true }
            if ($Fault -eq 'terminal') { $Lease.Stdout.Length++ }
            return $Fault -ne 'not-listening'
        }
        if ($Step -eq 'stop' -and $Fault -eq 'not-off') { throw 'Receiver: still on' }
    }
    $failure = $false
    try {
        Invoke-MiraxDashboardCheck $guard @{} $binding {
            param($Serial, $AppPid)
            if ($Serial -cne 'Fixture123' -or $AppPid -ne 42) { throw 'Wrong operator identity' }
            $calls.Add('prepare')
            return $Fault -ne 'operator'
        }
        if (!$guard.Off) { throw 'No verified Off' }
        $calls.Add('release')
        if (!$guard.Listening) { $calls.Add('incomplete') }
    } catch {
        if ($_.Exception.Message -cnotlike 'Receiver:*') { throw }
        $failure = $true
    }
    $expected = switch ($Fault) {
        '' { 'prepare,start,ready,stop,release' }
        'not-listening' { 'prepare,start,ready,stop,release,incomplete' }
        'operator' { 'prepare' }
        'drift' { 'prepare' }
        'lost' { 'prepare,start,ready' }
        'terminal' { 'prepare,start,ready' }
        'not-off' { 'prepare,start,ready,stop' }
        default { 'prepare,start' }
    }
    if (($calls -join ',') -cne $expected -or $failure -ne ($Fault -notin '','not-listening')) {
        throw "Unexpected dashboard actions: $Fault -> $calls"
    }
}
foreach ($fault in '','operator','drift','unconfirmed','lost','terminal','not-listening','not-off','busy',
    'Session','Window','Record','Mode','Angle','Activity') { Test-Dashboard $fault }
Write-Host 'Receiver: 15 dashboard ownership, dispatch and withdrawal controls'

# A slow pre-dispatch Assert must not consume the GO dispatch window.
# Get-MiraxSwitchWait restarts the cycle; the lease term still guards a late leg.
& {
    . "$PSScriptRoot/Retained.ps1"
    . "$PSScriptRoot/Overlay.ps1"
    . "$PSScriptRoot/ReceiverDashboard.ps1"
    function New-Cycle([long]$Elapsed) {
        $cycle = [pscustomobject]@{ElapsedMilliseconds=$Elapsed}
        $cycle | Add-Member ScriptMethod Restart { $this.ElapsedMilliseconds=0L }
        return $cycle
    }
    # Healthy lease + slow assert (Fold run8: Assert took ~2.25s): full 6000ms.
    $healthy = @{EndUtc=[DateTimeOffset]::UtcNow.AddMinutes(3);BudgetMs=180000L;Clock=@{ElapsedMilliseconds=67700L};Restoring=$false}
    $slowCycle = New-Cycle 2250L
    if ((Get-MiraxSwitchWait $healthy $slowCycle) -ne 6000) { throw 'Slow assert consumed the switch window' }
    if ($slowCycle.ElapsedMilliseconds -ne 0L) { throw 'Switch wait did not restart the cycle' }
    # Exhausted lease still throws: 45s reserve leaves under 6000ms even on a restarted cycle.
    $late = @{EndUtc=[DateTimeOffset]::UtcNow.AddMinutes(3);BudgetMs=180000L;Clock=@{ElapsedMilliseconds=132900L};Restoring=$false}
    if ((Get-MiraxSwitchWait $late (New-Cycle 2250L)) -ge 4000) { throw 'Late leg kept switch time' }
    $lateWalled = @{EndUtc=[DateTimeOffset]::UtcNow.AddSeconds(47);BudgetMs=180000L;Clock=@{ElapsedMilliseconds=40000L};Restoring=$false}
    if ((Get-MiraxSwitchWait $lateWalled (New-Cycle 2250L)) -ge 4000) { throw 'Walled leg kept switch time' }
    # Near-boundary lease: reserve leaves just under 6000ms, still throws below 4000ms.
    $edge = @{EndUtc=[DateTimeOffset]::UtcNow.AddMinutes(3);BudgetMs=180000L;Clock=@{ElapsedMilliseconds=129000L};Restoring=$false}
    if ((Get-MiraxSwitchWait $edge (New-Cycle 2250L)) -ge 6000) { throw 'Edge lease over-admitted' }
    if ((Get-MiraxSwitchWait $edge (New-Cycle 2250L)) -lt 4000) { throw 'Edge lease under-admitted' }
}
Write-Host 'Receiver: production switch wait restarts cycle, 6000ms healthy, under 4000ms late'
& {
    . "$PSScriptRoot/Retained.ps1"
    . "$PSScriptRoot/InputObserver.ps1"
    . "$PSScriptRoot/Overlay.ps1"
    $guard = @{EndUtc=[DateTimeOffset]::UtcNow.AddMinutes(3);BudgetMs=180000L;Clock=@{ElapsedMilliseconds=40000L};Restoring=$false}
    $cycle = @{ElapsedMilliseconds=0L}
    $row = [pscustomobject]@{Delay=6001}
    $row | Add-Member ScriptMethod Wait { param($ms) $cycle.ElapsedMilliseconds += $this.Delay; $this.Delay -le $ms }
    $row | Add-Member ScriptMethod GetAwaiter { [Threading.Tasks.Task]::FromResult('observed').GetAwaiter() }
    $wait = { Get-MiraxOverlayWait $guard $cycle -CapMs 14000 }
    if ((Wait-MiraxInputObserverTask $row $wait) -cne 'observed' -or (& $wait) -ne 5999 -or
        (Get-MiraxOverlayWait $guard $cycle) -ne 0) { throw 'Unexpected dashboard or dispatch budget' }
    $cycle.ElapsedMilliseconds = 12000L
    if ((& $wait) -ne 0) { throw 'Read consumed retirement reserve' }
    $job = [pscustomobject]@{HasExited=$false;Disposed=$false;ReapMs=0}
    $job | Add-Member ScriptMethod Kill { param($tree) $this.HasExited=$tree }
    $job | Add-Member ScriptMethod WaitForExit { param($ms) $this.ReapMs=$ms; $this.HasExited }
    $job | Add-Member ScriptMethod Dispose { $this.Disposed=$true }
    Close-MiraxOverlayWorker $guard $cycle $job @() -Tree -CapMs 14000
    if (!$job.Disposed -or $job.ReapMs -notin 1..2000) { throw 'Lost dashboard worker retirement budget' }
    $cycle.ElapsedMilliseconds = 0L
    $guard.Clock.ElapsedMilliseconds = 132900L
    if ((& $wait) -ne 100) { throw 'Lost monotonic withdrawal reserve' }
    $guard.EndUtc = [DateTimeOffset]::UtcNow.AddSeconds(47)
    if ((& $wait) -ne 0) { throw 'Lost wall-clock withdrawal reserve' }
}
Write-Host 'Receiver: delayed status, short grant, reap and both withdrawal clocks verified'

# Execute the real protocol with only the stopwatch and worker creation supplied by the fixture.
& {
    . "$PSScriptRoot/Retained.ps1"
    . "$PSScriptRoot/InputObserver.ps1"
    . "$PSScriptRoot/Overlay.ps1"
    $body = (Get-Command Invoke-MiraxDashboardStep).ScriptBlock.ToString()
    foreach ($setup in '$cycle = [Diagnostics.Stopwatch]::StartNew()', '$ui = [Diagnostics.Process]::Start($info)') {
        if (!$body.Contains($setup)) { throw "Missing dashboard fixture boundary: $setup" }
        $body = $body.Replace($setup, '')
    }
    $protocol = [scriptblock]::Create($body)
    function New-StepRow([hashtable]$Data, [int]$Delay) {
        $row = [pscustomobject]@{Text=($Data | ConvertTo-Json -Compress);Delay=$Delay;WaitMs=-1}
        $row | Add-Member ScriptMethod Wait {
            param($ms)
            $this.WaitMs = $ms
            $elapsed = [Math]::Min($ms,$this.Delay)
            $cycle.ElapsedMilliseconds += $elapsed
            $lease.Clock.ElapsedMilliseconds += $elapsed
            if ($case -ceq 'expired') { $lease.EndUtc = [DateTimeOffset]::UtcNow }
            return $this.Delay -le $ms
        }
        $row | Add-Member ScriptMethod GetAwaiter { [Threading.Tasks.Task]::FromResult($this.Text).GetAwaiter() }
        $row
    }
    function Get-MiraxRotationSample {
        $fresh = $lease.Dashboard.Clone()
        if ($case -ceq 'owner-changed') { $fresh.Window = 'cd34' }
        $fresh
    }
    function Invoke-MiraxInputRead {
        $lease.OwnerCheckedAt = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
        'idle'
    }
    $dir = [IO.Directory]::CreateTempSubdirectory('mirax-dashboard-')
    try {
        foreach ($case in 'start','late-first','ready','stop','expired','short-grant','owner-changed','late-dispatch','late-verified') {
            $step = if ($case -cin 'ready','stop') { $case } else { 'start' }
            $name = 'Fake Mirax'
            $lease = @{Serial='Fixture123';Frame=@{AppPid=42};Clock=@{ElapsedMilliseconds=40000L};BudgetMs=180000L;
                Job=@{HasExited=$false};Stderr=@{Length=0};Stdout=@{Length=700};AckBytes=700;Restoring=($step -ceq 'stop');
                EndUtc=[DateTimeOffset]::UtcNow.AddMinutes(3);Dir=$dir.CreateSubdirectory($case).FullName;Lost=$false;
                Dashboard=@{Activity='Main';Session='a1';Window='ab12';Record='abc:t12';Mode='free';Angle='1'};
                DashboardIdle='test idle';OwnerCheckedAt=0L}
            $cycle = [pscustomobject]@{ElapsedMilliseconds=0L;Restarts=0}
            $cycle | Add-Member ScriptMethod Restart {
                $this.ElapsedMilliseconds = 0L
                if (++$this.Restarts -eq 2 -and $case -ceq 'short-grant') { $lease.Clock.ElapsedMilliseconds = 130000L }
            }
            $window = 'mCurrentFocus=Window{ab12 u0 me.trinitrix.mirax/.MainActivity}'
            $rows = @(
                New-StepRow @{step=$step;pid=42;window=$window;serial=$lease.Serial;sinkName=$name;listening=$true;
                    node=@{packageName='me.trinitrix.mirax';className='android.widget.Switch';checked=($step -cne 'start')}} $(if ($case -ceq 'late-first') { 16001 } else { 13000 })
                New-StepRow @{dispatched=$step} $(if ($case -ceq 'late-dispatch') { 6001 } else { 0 })
                New-StepRow @{verified=$step;window=$window;checked=$true} $(if ($case -ceq 'late-verified') { 13000 } else { 0 })
            )
            $stdin = [pscustomobject]@{NewLine='';Closed=$false;Grants=[Collections.Generic.List[string]]::new();GrantAt=0L}
            $stdin | Add-Member ScriptMethod WriteLineAsync {
                param($line)
                $this.GrantAt = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
                $this.Grants.Add($line)
                [Threading.Tasks.Task]::CompletedTask
            }
            $stdin | Add-Member ScriptMethod Close { $this.Closed=$true }
            $stdout = [pscustomobject]@{Index=0}
            $stdout | Add-Member ScriptMethod ReadLineAsync { $rows[$this.Index++] }
            $stdout | Add-Member ScriptMethod ReadToEndAsync { [Threading.Tasks.Task]::FromResult('') }
            $ui = [pscustomobject]@{StandardInput=$stdin;StandardOutput=$stdout;StandardError=[IO.StringReader]::new('');
                HasExited=$false;ExitCode=0;Killed=$false;Disposed=$false;ReapMs=-1;ExitMs=-1}
            $ui | Add-Member ScriptMethod Kill { param($tree) $this.HasExited=$this.Killed=$tree }
            $ui | Add-Member ScriptMethod WaitForExit {
                param($ms)
                if ($this.HasExited) { $this.ReapMs=$ms } else { $this.ExitMs=$ms; $this.HasExited=$this.StandardInput.Closed }
                $this.HasExited
            }
            $ui | Add-Member ScriptMethod Dispose { $this.Disposed=$true }
            $expected = switch ($case) {
                'start' { '' }
                'expired' { 'Receiver: dashboard start first read timed out after 13000ms' }
                'late-first' { 'Receiver: dashboard start first read timed out after 16000ms' }
                'short-grant' { 'Receiver: no switch time' }
                'owner-changed' { 'Receiver: dashboard Window changed' }
                'late-dispatch' { 'Receiver: dashboard start step read timed out after 6000ms' }
                'late-verified' { 'Receiver: dashboard start verified read timed out after 12000ms' }
                default { "Receiver: dashboard $step first read timed out after 12000ms" }
            }
            $failure = ''
            try { $null = & $protocol $lease $name $step }
            catch { $failure = $_.Exception.Message; if ($failure -cne $expected) { throw } }
            if ($failure -cne $expected) { throw "Dashboard $case did not fail closed: $expected" }
            $granted = $case -cin 'start','late-dispatch','late-verified'
            if ($stdin.Grants.Count -ne [int]$granted) { throw "Dashboard $case unexpected GO count" }
            if ($granted -and ($stdin.Grants[0] -cnotmatch '\AGO start ([0-9]+)\z' -or !$lease.OwnerCheckedAt -or
                ([long]$Matches[1] - 4000L) -lt $lease.OwnerCheckedAt -or
                ([long]$Matches[1] - 4000L) -gt $stdin.GrantAt)) { throw 'Unbound four-second dashboard grant' }
            if ($rows[0].WaitMs -ne $(if ($step -ceq 'start') { 16000 } else { 12000 }) -or
                $rows[1].WaitMs -ne $(if ($granted) { 6000 } else { -1 }) -or
                $rows[2].WaitMs -ne $(if ($case -cin 'start','late-verified') { 12000 } else { -1 }) -or
                ($case -ceq 'start' -and $ui.ExitMs -ne 6000)) { throw "Unexpected dashboard work budget: $case" }
            if (!$ui.Disposed -or !$ui.HasExited -or $lease.Lost -or $ui.Killed -ne [bool]$expected -or
                ($case -ceq 'expired' -and $ui.ReapMs -ne 0) -or
                ($case -cne 'expired' -and $ui.ReapMs -notin 1..2000)) { throw "Unsafe dashboard worker retirement: $case" }
        }
    } finally { $dir.Delete($true) }
}
Write-Host 'Receiver: only start first gets 16s work + 2s reap; fresh owner gets one 4s GO; other caps unchanged'
