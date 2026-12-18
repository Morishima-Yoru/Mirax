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
$lease.Job.HasExited = $false
$lease.Dashboard = @{Window='ab12'}
$lease.Off = $false
try { Send-MiraxReceiverMarker $lease release; throw 'Accepted unverified Off' }
catch { if ($_.Exception.Message -cne 'Receiver: dashboard withdrawal unconfirmed') { throw } }
Write-Host 'Receiver: ACK and RELEASE deadlines, retired worker and unverified Off guarded'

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
    . "$PSScriptRoot/Retained.ps1"
    $calls = [Collections.Generic.List[string]]::new()
    $guard = @{Serial='Fixture123';Frame=@{AppPid=42;ReadyNs=10135000000L};DeadlineMs=190010L;
        Clock=@{ElapsedMilliseconds=25000};BudgetMs=180000L;
        Job=@{HasExited=$false};Stderr=@{Length=0};Stdout=@{Length=700};AckBytes=700;Restoring=$false;
        EndUtc=[DateTimeOffset]::UtcNow.AddMinutes(3);Dir='fixture';Awake="test awake`n"}
    $binding = [ordered]@{serial='Fixture123';appPid=42;sinkName='Fake Mirax'}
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
    function Invoke-MiraxInputRead($Lease, $Tool, $Arguments) {
        if ($Fault -eq 'busy' -and $calls.Contains('start')) { throw 'Receiver: busy' }
        if ($Arguments[4].Contains('/proc/uptime')) { 'idle 10.13' } else { 'idle' }
    }
    function Invoke-MiraxDashboardStep($Lease, $Name, $Step) {
        if ($Name -cne 'Fake Mirax') { throw 'Name drift' }
        $calls.Add($Step)
        if ($Step -ceq 'start') {
            if ($Fault -eq 'unconfirmed') { throw 'Receiver: unconfirmed' }
            if ($Fault -eq 'lost') { $Lease.Job.HasExited = $true }
            if ($Fault -eq 'terminal') { $Lease.Stdout.Length++ }
            switch ($Fault) {
                'reserve-elapsed-52s' { $Lease.Clock.ElapsedMilliseconds = $Lease.BudgetMs - 52000L }
                'reserve-wall-52s' { $Lease.EndUtc = [DateTimeOffset]::UtcNow.AddSeconds(52) }
                'expired-elapsed' { $Lease.Clock.ElapsedMilliseconds = $Lease.BudgetMs }
                'short-wall' { $Lease.EndUtc = [DateTimeOffset]::UtcNow.AddSeconds(7) }
            }
        }
        if ($Step -ceq 'stop') {
            if (!$Lease.Restoring) { throw 'Stop did not use the withdrawal reserve' }
            if ($Fault -eq 'not-off') { throw 'Receiver: still on' }
            return $Fault -ne 'not-listening'
        }
    }
    $failure = ''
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
        $failure = $_.Exception.Message
    }
    $expected = switch ($Fault) {
        { $_ -cin '','reserve-elapsed-52s','reserve-wall-52s' } { 'prepare,start,stop,release' }
        'not-listening' { 'prepare,start,stop,release,incomplete' }
        'operator' { 'prepare' }
        'drift' { 'prepare' }
        'not-off' { 'prepare,start,stop' }
        default { 'prepare,start' }
    }
    if (($calls -join ',') -cne $expected -or [bool]$failure -ne ($expected -cnotlike '*,release*') -or
        ($Fault -cin 'expired-elapsed','short-wall' -and $failure -cne 'Receiver: lost lease or withdrawal reserve')) {
        throw "Unexpected dashboard actions: $Fault -> $calls ($failure)"
    }
}
foreach ($fault in '','operator','drift','unconfirmed','lost','terminal','not-listening','not-off','busy',
    'Session','Window','Record','Mode','Angle','Activity') { Test-Dashboard $fault }
Write-Host 'Receiver: 15 dashboard ownership, dispatch and withdrawal controls'

# Each clock limits the stop independently while the other still has ample time.
$reserveFailures = @(foreach ($fault in 'reserve-elapsed-52s','reserve-wall-52s','expired-elapsed','short-wall') {
    try {
        Test-Dashboard $fault
        Write-Host "Receiver: $fault matched the withdrawal guard"
    } catch { $_.Exception.Message }
})
if ($reserveFailures.Count) { throw ($reserveFailures -join "`n") }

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
        $replacement = if ($setup.StartsWith('$ui ')) { '$observed[$Step].Arguments = @($info.ArgumentList)' } else { '' }
        $body = $body.Replace($setup, $replacement)
    }
    $protocol = [scriptblock]::Create($body)
    function New-StepRow([hashtable]$Data, [int]$Delay) {
        $row = [pscustomobject]@{Text=($Data | ConvertTo-Json -Compress);Delay=$Delay;WaitMs=-1;WaitCalls=0;IsCompleted=$false}
        $row | Add-Member ScriptProperty IsCompletedSuccessfully { $this.IsCompleted }
        $row | Add-Member ScriptMethod Wait {
            param($ms)
            $this.WaitCalls++
            $this.WaitMs = $ms
            $elapsed = [Math]::Min($ms,$this.Delay)
            $cycle.ElapsedMilliseconds += $elapsed
            if ($lease.Clock -is [hashtable]) { $lease.Clock.ElapsedMilliseconds += $elapsed }
            if ($case -ceq 'expired') { $lease.EndUtc = [DateTimeOffset]::UtcNow }
            $this.IsCompleted = $this.Delay -le $ms
            if ($null -eq $this.Text -and ($case -ceq 'worker-exited' -or ($this.IsCompleted -and $case -ceq 'owner-eof'))) {
                $ui.HasExited = $true
                $ui.ExitCode = 1
            }
            return $this.IsCompleted
        }
        $row | Add-Member ScriptMethod GetAwaiter { [Threading.Tasks.Task]::FromResult[object]($this.Text).GetAwaiter() }
        $row
    }
    $dashboard = @{Activity='Main';Session='a1';Window='ab12';Record='abc:t12';Mode='free';Angle='1'}
    function Get-MiraxRotationSample {
        $fresh = $dashboard.Clone()
        if ($case -ceq 'owner-changed' -or ($case -ceq 'owner-drift' -and $calls.Contains('start'))) { $fresh.Window = 'cd34' }
        $fresh
    }
    function Invoke-MiraxInputRead($Guard, $Tool, $Arguments, $Accepted, $Label = '') {
        if ($Tool -cne 'adb' -or ($Arguments[0..1] -join ' ') -cne '-s Fixture123') { throw 'Unexpected fixture device query' }
        switch -CaseSensitive ($Label) {
            '' { '10.01' }
            ' dashboard-idle' {
                $Guard.OwnerCheckedAt = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
                $uptime = $Guard['FixtureUptime'] ?? '20.00'
                if ($Arguments[4].Contains('/proc/uptime')) { "idle $uptime" } else { 'idle' }
            }
            ' pid-retirement' {
                if (!$Guard.Job.Disposed -or !$Arguments[4].Contains('echo retired')) { throw 'PID queried before runner retirement' }
                $calls.Add('pid')
                'retired'
            }
            default { throw "Unexpected fixture query: $Label" }
        }
    }
    function Invoke-FixtureDashboardStep($lease, $name, $step, $case, $observed) {
        $cycle = [pscustomobject]@{ElapsedMilliseconds=0L;Restarts=0}
        $cycle | Add-Member ScriptMethod Restart {
            $this.ElapsedMilliseconds = 0L
            if (++$this.Restarts -eq 2 -and $case -ceq 'short-grant') { $lease.Clock.ElapsedMilliseconds = 130000L }
        }
        $window = 'mCurrentFocus=Window{ab12 u0 me.trinitrix.mirax/.MainActivity}'
        $first = @{step=$step;pid=42;window=$window;
            node=@{packageName='me.trinitrix.mirax';className='android.widget.Switch';checked=($step -ceq 'stop')}}
        if ($step -ceq 'stop') {
            $first += @{serial=$lease.Serial;sinkName=$name;listening=$true;waiting=$true;winK=$true}
        }
        switch ($case) {
            'stop-no-cues' { $first.waiting = $false; $first.winK = $false; $first.listening = $false }
            'stop-missing-cue' { $first.Remove('winK') }
            'stop-nonboolean-cue' { $first.waiting = 'true' }
            'stop-serial' { $first.serial = 'Other123' }
            'stop-name' { $first.sinkName = 'Other Mirax' }
            'stop-pid' { $first.pid = 43 }
            'stop-window' { $first.window = $window.Replace('ab12','cd34') }
        }
        $firstDelay = switch ($case) {
            'late-first' { 16001 }
            'stop-late-first' { 12001 }
            default { if ($step -ceq 'start') { 13000 } else { 11000 } }
        }
        $dispatch = if ($case -ceq 'bad-dispatch') { @($step,$step) } else { $step }
        $verifiedWindow = if ($case -cin 'verified-window-drift','late-row-drift') { $window.Replace('ab12','cd34') } else { $window }
        $verified = @{verified=$step;window=$verifiedWindow;checked=($step -ceq 'start' -or $case -ceq 'stop-not-off')}
        if ($case -cin 'malformed-verified','late-row-malformed') { $verified.checked = 'true' }
        $verifyDelay = switch ($case) {
            'eof-at-deadline' { 12000 }
            'late-row-after-reap' { 14001; break }
            { $_ -clike 'late-row*' -or $_ -clike 'post-snapshot-eof-*' } { 12001 }
            { $_ -cin 'late-verified','unreaped','stderr-race','worker-exited','pending-no-row','forced-eof' } { 13000 }
            default { 125 }
        }
        $rows = @(
            New-StepRow $first $firstDelay
            New-StepRow @{dispatched=$dispatch} $(if ($case -ceq 'late-dispatch') { 6001 } else { 0 })
            New-StepRow $verified $verifyDelay
        )
        if ($case -cin 'owner-eof','eof-at-deadline','worker-exited','pending-no-row','forced-eof' -or
            $case -clike 'post-snapshot-eof-*') { $rows[2].Text = $null }
        $stdin = [pscustomobject]@{NewLine='';Closed=$false;Grants=[Collections.Generic.List[string]]::new();GrantAt=0L}
        $stdin | Add-Member ScriptMethod WriteLineAsync {
            param($line)
            $this.GrantAt = [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
            $this.Grants.Add($line)
            [Threading.Tasks.Task]::CompletedTask
        }
        $stdin | Add-Member ScriptMethod Close { $this.Closed=$true }
        $stdout = [pscustomobject]@{Index=0;Tail=$(if ($case -ceq 'late-row-tail') { "extra row`n" } else { '' })}
        $stdout | Add-Member ScriptMethod ReadLineAsync { $rows[$this.Index++] }
        $stdout | Add-Member ScriptMethod ReadToEndAsync { [Threading.Tasks.Task]::FromResult($this.Tail) }
        $workerTiming = "owner1 0.076`r`nu2-attach 0.125`r`nwait+probe 2.200`r`nowner2 3.045`r`n"
        $ownerLoss = "No owned dashboard window`r`n"
        $stderr = [IO.StringReader]::new($workerTiming + $(if ($case -cin 'owner-eof','late-row-owner') { $ownerLoss }))
        $racingStderr = $null
        if ($case -ceq 'stderr-race') {
            $racingStderr = [Threading.Tasks.TaskCompletionSource[string]]::new()
            $stderr = [pscustomobject]@{Drain=$racingStderr.Task}
            $stderr | Add-Member ScriptMethod ReadToEndAsync { $this.Drain }
        }
        $ui = [pscustomobject]@{StandardInput=$stdin;StandardOutput=$stdout;StandardError=$stderr;
            Exited=$false;Exit=[int]($case -cin 'post-snapshot-eof-1','late-row-exit1');NaturalExit=$false;
            Case=$case;Cycle=$cycle;Verification=$rows[2];Killed=$false;Disposed=$false;ReapMs=-1;ExitMs=-1}
        $ui | Add-Member ScriptProperty HasExited {
            if (!$this.Exited -and $this.Verification.WaitMs -eq 12000 -and
                ($this.Case -clike 'late-row*' -or $this.Case -clike 'post-snapshot-eof-*')) {
                $callers = (Get-PSCallStack).FunctionName
                # Silent EOF arrives at shared reap, while the late row arrives just before reap.
                if (($this.Case -clike 'late-row*' -and 'Read-Step' -cnotin $callers) -or
                    ($this.Case -clike 'post-snapshot-eof-*' -and 'Close-MiraxOverlayWorker' -cin $callers)) {
                    $this.Verification.IsCompleted = $true
                    $this.Cycle.ElapsedMilliseconds = $this.Verification.Delay + 1
                    $this.Exited = $this.NaturalExit = $true
                }
            }
            $this.Exited
        } { $this.Exited = $args[0] }
        $ui | Add-Member ScriptProperty ExitCode {
            if ($this.Disposed) { throw 'Fixture read exit code after disposal' }
            $this.Exit
        } { $this.Exit = $args[0] }
        $ui | Add-Member ScriptMethod Kill {
            param($tree)
            $this.Killed = $tree
            $this.HasExited = $tree -and $case -cne 'unreaped'
            if ($case -ceq 'forced-eof') { $this.Verification.IsCompleted = $true }
            if ($racingStderr) { $racingStderr.SetResult($workerTiming + $ownerLoss) }
        }
        $ui | Add-Member ScriptMethod WaitForExit {
            param($ms)
            if ($this.HasExited) { $this.ReapMs=$ms } else { $this.ExitMs=$ms; $this.HasExited=$this.StandardInput.Closed }
            $this.HasExited
        }
        $ui | Add-Member ScriptMethod Dispose { $this.Disposed=$true }
        $observed[$step] = @{Rows=$rows;Ui=$ui;Stdin=$stdin;FirstDelay=$firstDelay}
        & $protocol $lease $name $step
    }
    $dir = [IO.Directory]::CreateTempSubdirectory('mirax-dashboard-')
    try {
        foreach ($case in 'start','late-first','short-grant','late-dispatch','late-verified','stop','stop-late-first',
            'stop-no-cues','stop-missing-cue','stop-nonboolean-cue','stop-serial','stop-name','stop-pid','stop-window',
            'stop-not-off','expired','owner-changed') {
            $step = if ($case -clike 'stop*' -or $case -cin 'expired','owner-changed') { 'stop' } else { 'start' }
            $name = 'Fake Mirax'
            $lease = @{Serial='Fixture123';Frame=@{AppPid=42;ReadyNs=10135000000L};DeadlineMs=190010L;
                Clock=@{ElapsedMilliseconds=40000L};BudgetMs=180000L;
                Job=@{HasExited=$false};Stderr=@{Length=0};Stdout=@{Length=700};AckBytes=700;Restoring=($step -ceq 'stop');
                EndUtc=[DateTimeOffset]::UtcNow.AddMinutes(3);Dir=$dir.CreateSubdirectory($case).FullName;Lost=$false;
                Dashboard=$dashboard.Clone();DashboardIdle='test idle';OwnerCheckedAt=0L}
            $observed = @{}
            $expected = switch ($case) {
                'expired' { 'Receiver: dashboard stop first read timed out after 11000ms' }
                'late-first' { 'Receiver: dashboard start first read timed out after 16000ms' }
                'stop-late-first' { 'Receiver: dashboard stop first read timed out after 12000ms' }
                'short-grant' { 'Receiver: no switch time' }
                'owner-changed' { 'Receiver: dashboard Window changed' }
                'late-dispatch' { 'Receiver: dashboard start step read timed out after 6000ms' }
                'late-verified' { 'Receiver: dashboard start verified read timed out after 12000ms' }
                'stop-serial' { 'Receiver: wrong listening identity' }
                'stop-name' { 'Receiver: wrong listening identity' }
                'stop-pid' { 'Receiver: wrong dashboard step' }
                'stop-window' { 'Receiver: wrong dashboard step' }
                'stop-not-off' { 'Receiver: switch not confirmed' }
                default { '' }
            }
            $result = $null
            $failure = ''
            try { $result = Invoke-FixtureDashboardStep $lease $name $step $case $observed }
            catch { $failure = $_.Exception.Message; if ($failure -cne $expected) { throw } }
            $rows = $observed[$step].Rows
            $stdin = $observed[$step].Stdin
            $ui = $observed[$step].Ui
            $firstDelay = $observed[$step].FirstDelay
            if ($failure -cne $expected) { throw "Dashboard $case did not fail closed: $expected" }
            if (!$expected -and $step -ceq 'stop' -and ($result -isnot [bool] -or $result -ne ($case -ceq 'stop'))) {
                throw "Dashboard $case credited incomplete listening evidence"
            }
            $granted = !$expected -or $case -cin 'late-dispatch','late-verified','stop-not-off'
            if ($stdin.Grants.Count -ne [int]$granted) { throw "Dashboard $case unexpected GO count" }
            if ($granted -and ($stdin.Grants[0] -cnotmatch "\AGO $step ([0-9]+)\z" -or !$lease.OwnerCheckedAt -or
                ([long]$Matches[1] - 4000L) -lt $lease.OwnerCheckedAt -or
                ([long]$Matches[1] - 4000L) -gt $stdin.GrantAt)) { throw 'Unbound four-second dashboard grant' }
            if ($rows[0].WaitMs -ne $(if ($step -ceq 'start') { 16000 } else { 12000 }) -or
                $rows[1].WaitMs -ne $(if ($granted) { 6000 } else { -1 }) -or
                $rows[2].WaitMs -ne $(if ($granted -and $case -cne 'late-dispatch') { 12000 } else { -1 }) -or
                (!$expected -and $ui.ExitMs -ne 6000)) { throw "Unexpected dashboard work budget: $case" }
            if (!$expected) {
                $timing = Get-Content -LiteralPath "$($lease.Dir)/dashboard-$step-timing.log"
                if ("first-row-ms=$firstDelay" -cnotin $timing -or 'verified-row-ms=125' -cnotin $timing) {
                    throw "Dashboard $case recorded read latency after resetting its clock"
                }
            }
            if (!$ui.Disposed -or !$ui.HasExited -or $lease.Lost -or $ui.Killed -ne [bool]$expected -or
                ($case -ceq 'expired' -and $ui.ReapMs -ne 0) -or
                ($case -cne 'expired' -and $ui.ReapMs -notin 1..2000)) { throw "Unsafe dashboard worker retirement: $case" }
        }
        Write-Host 'Receiver: only start first gets 16s work + 2s reap; fresh owner gets one 4s GO; other caps unchanged'

        # Run the same fake dashboard workers through the real READY/ACK/RELEASE and retirement path.
        function Confirm-MiraxCandidate([switch]$Cold, [int]$AppPid) {
            if (!$Cold -and $AppPid -ne 42) { throw 'Wrong fixture candidate PID' }
            if ($calls.Contains('start')) {
                if (!$observed.start.Ui.HasExited -or !$observed.start.Ui.Disposed) { throw 'Rebind before Start retirement' }
                $calls.Add('rebind')
            }
            [ordered]@{serial='Fixture123';appPid=$(if (!$Cold) { $AppPid });
                sinkName=$(if ($case -ceq 'candidate-drift' -and $calls.Contains('rebind')) { 'Other Mirax' } else { 'Fake Mirax' });
                observerSha256=@{'tools/windows-e2e/standard.xml'=('a' * 64)}}
        }
        function Start-MiraxInputRead($Tool, $Arguments) {
            if ($Tool -cne 'adb' -or ($Arguments[0..3] -join ' ') -cne '-s Fixture123 shell -n' -or
                !$Arguments[4].Contains('#holdRetainedReceiver')) { throw 'Unexpected fixture runner launch' }
            $identity = "$($lease.Nonce):42:0:10130000000:$($lease.DeadlineMs)"
            $out = [pscustomobject]@{Bytes=[Text.Encoding]::UTF8.GetBytes($ready.Replace($id,$identity))}
            $err = [pscustomobject]@{Bytes=[byte[]]@()}
            foreach ($pipe in $out,$err) {
                $pipe | Add-Member ScriptMethod CopyToAsync {
                    param($stream)
                    $stream.Write($this.Bytes,0,$this.Bytes.Length)
                    [Threading.Tasks.Task]::CompletedTask
                }
            }
            $run.Job = [pscustomobject]@{HasExited=$false;ExitCode=1;Disposed=$false;
                StandardOutput=@{BaseStream=$out};StandardError=@{BaseStream=$err}}
            $run.Job | Add-Member ScriptMethod WaitForExit { param($ms) $this.HasExited=$true; $true }
            $run.Job | Add-Member ScriptMethod Dispose { $this.Disposed=$true }
            $run.Job
        }
        function Invoke-MiraxBoundedTool($Guard, $Tool, $Arguments, $Accepted, $Label) {
            if ($Tool -cne 'adb' -or ($Arguments[0..3] -join ' ') -cne '-s Fixture123 shell -n' -or
                $Label -cnotmatch '\A marker-(ack|release)\z') { throw 'Unexpected fixture marker' }
            $kind = $Matches[1]
            $reply = "$($Guard.Frame.Stem).$kind"
            if (!$Arguments[4].Contains(": > $reply'")) { throw 'Wrong fixture marker identity' }
            $calls.Add($kind)
            $text = if ($kind -ceq 'ack') {
                $acked.Substring($ready.Length).Replace($id,$Guard.Frame.Identity)
            } else {
                $run.Job.ExitCode = 0
                if ($case -ceq 'bad-terminal') { 'invalid terminal' } else { $terminal.Replace("`r`n","`n") + "`n" }
            }
            $bytes = [Text.Encoding]::UTF8.GetBytes($text)
            $Guard.Stdout.Write($bytes,0,$bytes.Length)
            $reply
        }
        function Invoke-MiraxDashboardStep($Lease, $Name, $Step) {
            if ($Name -cne 'Fake Mirax') { throw 'Fixture dashboard name changed' }
            $calls.Add($Step)
            if ($Step -ceq 'stop') {
                if ($cases[$case]['Uptime']) { $Lease.FixtureUptime = $cases[$case].Uptime }
                $stepCase = if ($case -cin 'failed-stop','normal-stop-failure') { 'stop-not-off' } else { 'stop' }
                Invoke-FixtureDashboardStep $Lease $Name $Step $stepCase $observed
            } else {
                $stepCase = switch -CaseSensitive ($case) {
                    'pre-dispatch' { 'late-first' }
                    { $_ -cin 'bad-dispatch','verified-window-drift','malformed-verified','owner-eof','stderr-race',
                        'eof-at-deadline','worker-exited','pending-no-row','forced-eof' -or $_ -clike 'post-snapshot-eof-*' -or
                        $_ -clike 'late-row-*' } { $_ }
                    'lost-worker' { 'unreaped' }
                    'normal-stop-failure' { 'start' }
                    default { 'late-row' }
                }
                try { Invoke-FixtureDashboardStep $Lease $Name $Step $stepCase $observed }
                finally {
                    if ($case -ceq 'expired-lease') { $Lease.EndUtc = [DateTimeOffset]::UtcNow }
                    if ($case -ceq 'lost-runner') { $Lease.Job.HasExited = $true }
                }
            }
        }
        $cases = [ordered]@{
            'withdrawn' = @{Tail=',rebind,stop,release,pid'}
            'failed-stop' = @{Tail=',rebind,stop';Secondary='Receiver: switch not confirmed'}
            'bad-terminal' = @{Tail=',rebind,stop,release';Secondary='Receiver: expected one successful named terminal'}
            'lost-worker' = @{Tail=''}
            'pre-dispatch' = @{Tail='';Primary='Receiver: dashboard start first read timed out after 16000ms'}
            'bad-dispatch' = @{Tail='';Primary='Receiver: missing dispatch'}
            'expired-lease' = @{Tail='';Secondary='Receiver: lost lease or withdrawal reserve'}
            'lost-runner' = @{Tail='';Secondary='Receiver: lost lease or withdrawal reserve'}
            'candidate-drift' = @{Tail=',rebind';Secondary='Receiver: dashboard candidate changed'}
            'owner-drift' = @{Tail=',rebind';Secondary='Receiver: dashboard Window changed'}
            'verified-window-drift' = @{Tail='';Primary='Receiver: switch not confirmed'}
            'malformed-verified' = @{Tail='';Primary='Receiver: switch not confirmed'}
            'owner-eof' = @{Tail='';Primary='Receiver: no dashboard observation';WorkerError='No owned dashboard window'}
            'stderr-race' = @{Tail='';WorkerError='No owned dashboard window'}
            'eof-at-deadline' = @{Tail=''}
            'worker-exited' = @{Tail=''}
            'post-snapshot-eof-1' = @{Tail=''}
            'post-snapshot-eof-0' = @{Tail=''}
            'pending-no-row' = @{Tail=''}
            'forced-eof' = @{Tail=''}
            'late-row-exit1' = @{Tail=''}
            'late-row-tail' = @{Tail=''}
            'late-row-owner' = @{Tail='';WorkerError='No owned dashboard window'}
            'late-row-malformed' = @{Tail=''}
            'late-row-drift' = @{Tail=''}
            'late-row-after-reap' = @{Tail=''}
            'device-expired' = @{Tail=',rebind,stop';Uptime='190.01';Secondary='Receiver: stale or expired dashboard lease'}
            'device-regressed' = @{Tail=',rebind,stop';Uptime='19.99';Secondary='Receiver: stale or expired dashboard lease'}
            'device-invalid' = @{Tail=',rebind,stop';Uptime='20.0';Secondary='Receiver: ambiguous dashboard state'}
            'normal-stop-failure' = @{Tail=',stop';Primary='Receiver: switch not confirmed'}
        }
        $regressions = [Collections.Generic.List[string]]::new()
        foreach ($case in $cases.Keys) {
            $calls = [Collections.Generic.List[string]]::new()
            $observed = @{}
            $run = @{Job=$null}
            $runDir = $dir.CreateSubdirectory("lease-$case").FullName
            $failure = try {
                Invoke-MiraxReceiverCheck @{} $runDir {
                    param($Serial, $AppPid)
                    if ($Serial -cne 'Fixture123' -or $AppPid -ne 42) { throw 'Wrong fixture operator identity' }
                    $calls.Add('prepare')
                    $true
                } | Out-Null
                'unexpected success'
            } catch { $_.Exception.Message }
            $expected = $cases[$case]
            $primary = $expected['Primary'] ?? 'Receiver: dashboard start verified read timed out after 12000ms'
            $worker = $observed.start.Ui
            if ($worker.Case -clike 'late-row*' -or $worker.Case -clike 'post-snapshot-eof-*') {
                if (!$worker.NaturalExit -or $worker.Killed -or !$worker.Verification.IsCompleted -or
                    $worker.Verification.WaitCalls -ne 1 -or $worker.Cycle.Restarts -ne 4) {
                    throw "Lease ${case}: fixture did not reach natural exit without another verification wait or reset"
                }
            }
            if ($case -cin 'pending-no-row','forced-eof' -and
                (!$worker.Killed -or $worker.Verification.IsCompleted -ne ($case -ceq 'forced-eof'))) {
                throw "Lease ${case}: fixture did not reach the expected forced retirement state"
            }
            $flow = $calls -join ','
            if ($failure -cne $primary -or $flow -cne "ack,prepare,start$($expected.Tail)" -or !$run.Job.Disposed) {
                $regressions.Add("Lease ${case}: expected ack,prepare,start$($expected.Tail) with '$primary'; got $flow with '$failure'")
                continue
            }
            if ($observed.start.Stdin.Grants.Count -ne [int]($case -cne 'pre-dispatch') -or
                ($observed.ContainsKey('stop') -and $observed.stop.Stdin.Grants.Count -ne [int](!$expected['Uptime'])) -or
                (Test-Path -LiteralPath "$runDir/retired.log") -ne ($case -ceq 'withdrawn')) {
                throw "Lease ${case}: unexpected GO or retirement proof"
            }
            if ($case -ceq 'withdrawn' -and
                (Get-Content -LiteralPath "$runDir/dashboard-start.jsonl" -Tail 1) -cne $worker.Verification.Text) {
                throw 'Lease withdrawn: missing the original late verification row'
            }
            if ($expected['WorkerError'] -and
                !(Get-Content -LiteralPath "$runDir/dashboard-start.err" -Raw).Contains($expected.WorkerError)) {
                throw "Lease ${case}: worker owner loss was not preserved"
            }
            $secondary = $expected['Secondary']
            $recoveryLog = "$runDir/withdrawal-error.log"
            if ($case -ceq 'lost-worker') {
                $secondary = 'Overlay: worker retirement not confirmed'
                $recoveryLog = "$runDir/dashboard-start-retirement-error.log"
            }
            if ($secondary) {
                if (!(Test-Path -LiteralPath $recoveryLog) -or
                    !(Get-Content -LiteralPath $recoveryLog -Raw).Contains($secondary)) {
                    $regressions.Add("Lease ${case}: missing separate recovery failure '$secondary'")
                    continue
                }
            } elseif (Test-Path -LiteralPath $recoveryLog) { throw "Lease ${case}: unexpected recovery error" }
            $exitProof = if ($worker.NaturalExit) { "; natural Start exit=$($worker.Exit)" }
            Write-Host "Receiver: $case -> $flow$exitProof; original: $failure$(if ($secondary) { "; secondary: $secondary" })"
        }
        foreach ($step in 'start','stop') {
            $arguments = $observed[$step].Arguments[-4..-1] -join ' '
            if ($arguments -cne '--dashboard-window ab12 --dashboard-deadline-ms 190010') {
                $regressions.Add("Dashboard $step lacked original READY deadline in worker arguments: $arguments")
            }
        }
        if ($regressions.Count) { throw ($regressions -join "`n") }
        Write-Host 'Receiver: both dashboard workers received the original 190010ms READY deadline'
    } finally { $dir.Delete($true) }
}
