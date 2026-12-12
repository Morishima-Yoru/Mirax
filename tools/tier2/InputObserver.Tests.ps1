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
        Requests=[Collections.Generic.List[string]]::new();Waits=[Collections.Generic.List[int]]::new();Reader=$null;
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
        $this.Child.Reader.ReadAsync($Buffer,$Index,$Count)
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
Write-Host 'PASS: fake worker framing, raw parity, isolation, budgets and retirement; no process launched and no native queries'
