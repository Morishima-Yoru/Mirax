# Offline only; every query and process is replaced before the observer is used.
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
. "$PSScriptRoot/Retained.ps1"
. "$PSScriptRoot/Measure-Link.ps1"
. "$PSScriptRoot/InputObserver.ps1"

function Assert-Observer($Condition, [string]$Message) {
    if (!$Condition) { throw $Message }
}

function Assert-ObserverFailure([type]$Type, [string]$Phase, [scriptblock]$Action) {
    try { & $Action; throw 'Observation was accepted' }
    catch {
        if ($_.Exception -isnot $Type -or $_.Exception.Message -cnotlike "*$Phase*") { throw }
    }
}

function New-ObserverGuard([long]$Budget = 90000) {
    @{Peer='192.0.2.5';Observer=$null;Restoring=$false;Lost=$false;Failure=$null;
        EndUtc=[DateTimeOffset]::UtcNow.AddMinutes(2);Clock=@{ElapsedMilliseconds=0L};BudgetMs=$Budget}
}

$script:queries = [Collections.Generic.List[string]]::new()
$script:children = [Collections.Generic.List[object]]::new()
$script:mode = 'normal'
function Get-MiraxInputObserverTopology {
    $script:queries.Add('Topology')
    "TOPO frame=$($script:queries.Count)"
    'SRC label=延伸'
    'VERDICT result=FAIL reason=no-miracast-path'
}
function Get-MiraxLink([string]$Peer) {
    $script:queries.Add('Link')
    [pscustomobject]@{Peer=$Peer;StartedUtc='2026-12-12T10:20:00.0010000Z';FinishedUtc='2026-12-12T10:20:00.0020000Z';Connections=@()}
}
function Get-MiraxPointerRoutes {
    $script:queries.Add('Routes')
    if ($script:mode -ceq 'unavailable') { throw 'private fixture error' }
}

function Start-MiraxInputObserverProcess([string]$Peer) {
    $child = [pscustomobject]@{Peer=$Peer;HasExited=$false;Disposed=$false;KillCount=0;CanReap=$true;
        Requests=[Collections.Generic.List[string]]::new();Waits=[Collections.Generic.List[int]]::new();Reader=$null;ReplyWait=0;
        StandardError=[pscustomobject]@{BaseStream=[IO.MemoryStream]::new([byte[]]@(1, 2, 3))}}
    $child.StandardError | Add-Member ScriptMethod Dispose { $this.BaseStream.Dispose() }
    $child | Add-Member ScriptMethod Kill { $this.KillCount++; $this.HasExited = $this.CanReap }
    $child | Add-Member ScriptMethod WaitForExit { param($Ms) $this.Waits.Add($Ms); return $this.HasExited }
    $child | Add-Member ScriptMethod Dispose { $this.Disposed = $true }
    $child | Add-Member NoteProperty StandardInput ([pscustomobject]@{Child=$child})
    $child.StandardInput | Add-Member ScriptMethod Dispose {}
    $child.StandardInput | Add-Member ScriptMethod FlushAsync { [Threading.Tasks.Task]::CompletedTask }
    $child.StandardInput | Add-Member ScriptMethod WriteLineAsync {
        param($Request)
        $this.Child.Requests.Add($Request)
        $reply = Get-MiraxInputObserverReply $this.Child.Peer $Request
        switch -CaseSensitive ($script:mode) {
            'wrong-id' { $reply = ('0' * 32) + $reply.Substring(32) }
            'wrong-sensor' { $reply = $reply.Replace(' Routes ', ' Link ') }
            'wrong-peer' { $reply = $reply.Replace(' 192.0.2.5 ', ' 192.0.2.6 ') }
            'bad-frame' { $reply = $reply.Substring(0, $reply.LastIndexOf(' ')) + ' [42]' }
            'too-long' { $reply = 'x' * (257KB) }
            'partial' { $this.Child.Reader = [IO.StringReader]::new($reply); return [Threading.Tasks.Task]::CompletedTask }
        }
        $this.Child.Reader = [IO.StringReader]::new($reply + "`r`n")
        [Threading.Tasks.Task]::CompletedTask
    }
    $child | Add-Member NoteProperty StandardOutput ([pscustomobject]@{Child=$child})
    $child.StandardOutput | Add-Member ScriptMethod Dispose { if ($null -ne $this.Child.Reader) { $this.Child.Reader.Dispose() } }
    $child.StandardOutput | Add-Member ScriptMethod ReadAsync {
        param($Buffer,$Index,$Count)
        if ($script:mode -ceq 'timeout') { $script:guard.Clock.ElapsedMilliseconds += 1001L }
        $task = $this.Child.Reader.ReadAsync($Buffer,$Index,$Count)
        if ($script:mode -cnotin 'metered','late-monotonic','late-utc') { return $task }
        $reply = [pscustomobject]@{Task=$task;Child=$this.Child}
        $reply | Add-Member ScriptMethod Wait {
            param($Ms)
            $this.Child.ReplyWait = $Ms
            if ($Ms -lt 7616) { return $false }
            if ($script:mode -ceq 'late-monotonic') { $script:guard.Clock.ElapsedMilliseconds = $script:guard.BudgetMs - 45000L }
            if ($script:mode -ceq 'late-utc') { $script:guard.EndUtc = [DateTimeOffset]::UtcNow.AddSeconds(45) }
            $this.Task.Wait(0)
        }
        $reply | Add-Member ScriptMethod GetAwaiter { $this.Task.GetAwaiter() }
        $reply
    }
    $script:children.Add($child)
    return $child
}

$script:guard = New-ObserverGuard
Stop-MiraxInputObserver $guard
Assert-Observer ($children.Count -eq 0) 'Stop started a worker.'
Assert-Observer ((@(Invoke-MiraxInputObservation $guard Topology) -join '|') -ceq
    'TOPO frame=1|SRC label=延伸|VERDICT result=FAIL reason=no-miracast-path') 'Topology raw lines changed.'
$link = @(Invoke-MiraxInputObservation $guard Link)
Assert-Observer ($link.Count -eq 1 -and $link[0] -ceq '{"Peer":"192.0.2.5","StartedUtc":"2026-12-12T10:20:00.0010000Z","FinishedUtc":"2026-12-12T10:20:00.0020000Z","Connections":[]}') 'Link bytes or date text changed.'
$routes = @(Invoke-MiraxInputObservation $guard Routes)
Assert-Observer ($routes.Count -eq 1 -and $routes[0] -ceq '[]') 'Empty route array did not survive transport.'
Assert-Observer ((@(Invoke-MiraxInputObservation $guard Topology)[0]) -ceq 'TOPO frame=4') 'Repeated sensor returned a stale observation.'
Assert-Observer ($children.Count -eq 1 -and ($queries -join ',') -ceq 'Topology,Link,Routes,Topology' -and
    @($children[0].Requests | Sort-Object -Unique).Count -eq 4) 'Sequential requests did not reuse one bound child with fresh IDs.'
Stop-MiraxInputObserver $guard
Stop-MiraxInputObserver $guard
Assert-Observer ($null -eq $guard.Observer -and $children[0].KillCount -eq 1 -and $children[0].Disposed) 'Stop did not confirm retirement exactly once.'
Assert-ObserverFailure ([ArgumentException]) 'sensor' { Invoke-MiraxInputObservation $guard Ping }
Assert-ObserverFailure ([InvalidOperationException]) 'binding' { Invoke-MiraxInputObservation (New-ObserverGuard | ForEach-Object { $_.Peer='192.0.02.5'; $_ }) Routes }
Assert-ObserverFailure ([InvalidOperationException]) 'request' { Get-MiraxInputObserverReply $guard.Peer ('a' * 32 + ' Get-Process') }
Assert-Observer ($children.Count -eq 1 -and $queries.Count -eq 4) 'Rejected tokens reached the worker or a query.'

foreach ($script:mode in 'wrong-id','wrong-sensor','wrong-peer','bad-frame','too-long','partial','unavailable') {
    $script:guard = New-ObserverGuard
    $permanent = $script:mode.StartsWith('wrong-')
    $type = if ($permanent) { [InvalidOperationException] } else { [IO.IOException] }
    $phase = if ($permanent) { 'identity' } elseif ($script:mode -ceq 'unavailable') { 'query' } else { 'reply' }
    $priorStarts = $children.Count
    Assert-ObserverFailure $type "Routes*$phase" { Invoke-MiraxInputCheck $guard { Invoke-MiraxInputObservation $guard Routes } }
    Assert-Observer (($guard.Lost -eq $permanent) -and $guard.Failure -and $null -eq $guard.Observer -and
        $children.Count -eq $priorStarts + 1 -and $children[-1].KillCount -eq 1 -and $children[-1].Disposed) "Bad $script:mode reply was not retired and classified."
}

$script:mode = 'normal'
$script:guard = New-ObserverGuard
$null = Invoke-MiraxInputObservation $guard Routes
$guard.Peer = '192.0.2.6'
Assert-ObserverFailure ([InvalidOperationException]) 'Routes*binding' { Invoke-MiraxInputCheck $guard { Invoke-MiraxInputObservation $guard Routes } }
Assert-Observer ($guard.Lost -and $null -eq $guard.Observer -and $children[-1].Requests.Count -eq 1) 'A reused guard sent a request after peer change.'

$script:mode = 'timeout'
$script:guard = New-ObserverGuard 48000
$priorStarts = $children.Count
Assert-ObserverFailure ([TimeoutException]) 'Routes*reply' { Invoke-MiraxInputCheck $guard { Invoke-MiraxInputObservation $guard Routes } }
Assert-Observer (!$guard.Lost -and $guard.Failure -and $null -eq $guard.Observer -and $children.Count -eq $priorStarts + 1 -and
    $children[-1].Waits.Count -eq 1 -and $children[-1].Waits[0] -in 0..1999) 'Timeout did not use the shared deadline and retire without retry.'
$script:mode = 'normal'
$guard.Restoring = $true
Assert-Observer ((Invoke-MiraxInputCheck $guard { Invoke-MiraxInputObservation $guard Routes }) -ceq '[]' -and
    $children.Count -eq $priorStarts + 2) 'Independent restore could not make a fresh observation.'
Stop-MiraxInputObserver $guard

$script:guard = New-ObserverGuard 47000
$priorStarts = $children.Count
Assert-ObserverFailure ([TimeoutException]) 'Topology*budget' { Invoke-MiraxInputObservation $guard Topology }
Assert-Observer ($children.Count -eq $priorStarts -and $null -eq $guard.Observer) 'A reader started without time reserved for its retirement.'

$script:guard = New-ObserverGuard
$null = Invoke-MiraxInputObservation $guard Routes
$children[-1].CanReap = $false
$script:mode = 'bad-frame'
Assert-ObserverFailure ([InvalidOperationException]) 'Routes*reap' { Invoke-MiraxInputCheck $guard { Invoke-MiraxInputObservation $guard Routes } }
Assert-Observer ($guard.Lost -and $null -ne $guard.Observer -and !$children[-1].Disposed) 'Unconfirmed retirement was discarded.'
$children[-1].HasExited = $true
Stop-MiraxInputObserver $guard
Assert-Observer ($null -eq $guard.Observer -and $children[-1].Disposed) 'Final stop did not clear the confirmed worker.'

# The simulated 7616 ms reply exceeds the shortened retirement work budget.
$script:mode = 'normal'
$leg = New-ObserverGuard 54000
$script:guard = New-MiraxRetirementGuard $leg $leg.Peer
$priorStarts = $children.Count
$null = Invoke-MiraxInputObservation $guard Link
$observer = $guard.Observer
$child = $observer.Process
$child.CanReap = $false
$script:mode = 'metered'
$failure = try {
    $null = Invoke-MiraxInputObservation $guard Topology
    throw 'Observation was accepted'
} catch {
    if ($_.Exception -isnot [InvalidOperationException] -or
        $_.Exception.Message -cne 'Input: Topology observation failed during reply; worker reap unconfirmed.') { throw }
    $_.Exception
}
$causes = $failure.InnerException
Assert-Observer ($causes -is [AggregateException] -and $causes.InnerExceptions.Count -eq 2 -and
    $causes.InnerExceptions[0] -is [TimeoutException] -and
    $causes.InnerExceptions[1].Message -ceq 'Observer process did not exit.') 'Original reply timeout and reap failure were not both preserved.'
Assert-Observer ($child.ReplyWait -in 1..7000 -and $child.Waits.Count -eq 1 -and $child.Waits[0] -in 1..2000 -and
    $child.Requests.Count -eq 2 -and $child.KillCount -eq 1 -and $children.Count -eq $priorStarts + 1 -and
    [object]::ReferenceEquals($guard.Observer, $observer) -and $observer.Retiring -and !$child.Disposed) 'The observer was discarded or retried after the timeout and failed reap.'
$child.HasExited = $true
Stop-MiraxInputObserver $guard
Assert-Observer ($null -eq $guard.Observer -and $child.Disposed) 'Final stop did not clear the confirmed worker.'

# Final reap uses the smaller of its ordinary 2 s cap and the retirement deadline.
$script:mode = 'normal'
foreach ($limit in 'monotonic','utc','ordinary') {
    $script:guard = New-ObserverGuard
    if ($limit -cne 'ordinary') { $script:guard = New-MiraxRetirementGuard $guard $guard.Peer }
    $null = Invoke-MiraxInputObservation $guard Link
    if ($limit -ceq 'monotonic') { $guard.Clock.ElapsedMilliseconds = 31500L }
    else { $guard.EndUtc = [DateTimeOffset]::UtcNow.AddSeconds(44) }
    Stop-MiraxInputObserver $guard
    $wait = $children[-1].Waits[0]
    $bounded = switch ($limit) {
        'monotonic' { $wait -in 1..500 }
        'utc' { $wait -eq 0 }
        'ordinary' { $wait -in 1..2000 }
    }
    Assert-Observer ($bounded -and !$guard.Observer -and $children[-1].Disposed) "Final reap exceeded the $limit limit or was not confirmed (wait=${wait} ms)."
}

# Model the reported 7616 ms cold topology read without sleeping or starting a process.
$script:mode = 'metered'
$leg = New-ObserverGuard 360000
$script:guard = New-MiraxRetirementGuard $leg $leg.Peer
$priorStarts = $children.Count
foreach ($sensor in 'Link','Topology') {
    $null = Invoke-MiraxInputObservation $guard $sensor
    Assert-Observer ($children[-1].ReplyWait -in 7616..12000) "$sensor did not retain a 2 s reap allowance within 14 s."
}
Assert-Observer ($children.Count -eq $priorStarts + 1 -and $children[-1].Requests.Count -eq 2) 'Slow retirement reads restarted or retried the worker.'
Assert-ObserverFailure ([TimeoutException]) 'Routes*reply' { Invoke-MiraxInputObservation $guard Routes }
Assert-Observer ($children[-1].ReplyWait -le 6000 -and $children[-1].Requests.Count -eq 3 -and !$guard.Observer) 'The retirement guard extended Routes or retried it.'

foreach ($sensor in 'Link','Topology','Routes') {
    $script:guard = New-ObserverGuard
    $priorStarts = $children.Count
    Assert-ObserverFailure ([TimeoutException]) "$sensor*reply" { Invoke-MiraxInputObservation $guard $sensor }
    Assert-Observer ($children[-1].ReplyWait -le 6000 -and $children[-1].Requests.Count -eq 1 -and
        $children.Count -eq $priorStarts + 1 -and !$guard.Observer) "A fresh input guard extended $sensor or retried it."
}

foreach ($script:mode in 'late-monotonic','late-utc') {
    $script:guard = New-MiraxRetirementGuard $leg $leg.Peer
    if ($script:mode -ceq 'late-monotonic') { $guard.Clock.ElapsedMilliseconds = 21000L }
    else { $guard.EndUtc = [DateTimeOffset]::UtcNow.AddSeconds(56) }
    $priorStarts = $children.Count
    Assert-ObserverFailure ([TimeoutException]) 'Topology*reply' { Invoke-MiraxInputObservation $guard Topology }
    Assert-Observer ($children[-1].ReplyWait -in 7616..9000 -and !$guard.Observer -and
        $children.Count -eq $priorStarts + 1 -and $children[-1].Requests.Count -eq 1 -and
        $children[-1].Disposed -and $children[-1].Waits[0] -eq 0) "${script:mode}: late reply was credited, retried or reaped outside its deadline."
    $guard.Clock.ElapsedMilliseconds = 0L
}
Write-Host 'PASS: fake worker framing, raw parity, isolation, budgets and retirement; no process launched and no native queries'
