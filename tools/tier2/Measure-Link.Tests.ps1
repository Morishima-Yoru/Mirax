# Offline socket fixtures. This function shadows the Windows cmdlet before loading the helper.
$ErrorActionPreference = 'Stop'
$script:queryCalls = 0
$script:queryRows = @()
$script:queryFails = $false
$script:failures = 0

function Get-NetTCPConnection { throw 'Global TCP inventory is not a bounded peer observation' }
function Get-CimInstance {
    [CmdletBinding()]
    param($Namespace,$ClassName,$Filter,$OperationTimeoutSec)
    if ($Namespace -cne 'root/StandardCimv2' -or $ClassName -cne 'MSFT_NetTCPConnection' -or
        $Filter -cne "RemoteAddress = '$peer'" -or $OperationTimeoutSec -ne 3) { throw 'Unscoped TCP read' }
    $script:queryCalls++
    if ($PSBoundParameters['ErrorAction'] -ne 'Stop') { throw 'Expected an explicit -ErrorAction Stop.' }
    $script:queryRows
    if ($script:queryFails) { Write-Error 'offline inventory failure' }
}

. "$PSScriptRoot/Measure-Link.ps1"
. "$PSScriptRoot/Retained.ps1"

function Assert-Fact($Condition, [string]$Message) {
    if (-not $Condition) { throw $Message }
}

function Test-Fixture([string]$Name, [scriptblock]$Check) {
    try {
        & $Check
        Write-Host "ok: $Name"
    } catch {
        $script:failures++
        Write-Host "not ok: ${Name}: $($_.Exception.Message)"
    }
}

$peer = '192.0.2.37'
$uibcPort = 50010
$actionUtc = '2026-12-12T13:00:01.0000000Z'

function New-SocketRow {
    param($LocalPort, $RemotePort, $State = 'Established', $Owner = 1600,
        $Created = '2026-12-12T12:59:30.0000000Z', $LocalAddress = '192.0.2.1')
    [pscustomobject]@{
        LocalAddress = $LocalAddress; LocalPort = $LocalPort; RemoteAddress = $peer; RemotePort = $RemotePort
        State = $State; CreationTimeUtc = $Created; OwningProcess = $Owner
    }
}

$rtsp = New-SocketRow 7236 59931
$uibc = New-SocketRow $uibcPort 54439
$before = [pscustomobject]@{
    Peer = $peer; StartedUtc = '2026-12-12T13:00:00.0000000Z'; FinishedUtc = '2026-12-12T13:00:00.0100000Z'
    Connections = @($rtsp, $uibc)
}

function New-Sample([object[]]$Rows = @()) {
    [pscustomobject]@{
        Peer = $peer; StartedUtc = '2026-12-12T13:00:01.0100000Z'; FinishedUtc = '2026-12-12T13:00:01.0200000Z'
        ActionUtc = $actionUtc; Connections = $Rows
    }
}

function Compare-Fixture([object[]]$Rows = @(), $Baseline = $before) {
    Compare-MiraxLink -Before $Baseline -After (New-Sample $Rows) -UibcPort $uibcPort
}

Test-Fixture 'one all-states inventory, exact peer scope, array shape and UTC creation time' {
    $matched = [pscustomobject]@{
        LocalAddress = '192.0.2.1'; LocalPort = 7236; RemoteAddress = $peer; RemotePort = 59931
        State = [byte]7; CreationTime = [datetimeoffset]'2026-12-12T20:59:30+08:00'; OwningProcess = 1600
    }
    $terminal = $matched.PSObject.Copy()
    $terminal.State = [byte]11
    $terminal.CreationTime = $null
    $unrelated = $matched.PSObject.Copy()
    $unrelated.RemoteAddress = '192.0.2.3'
    $script:queryRows = @($matched, $terminal, $unrelated)
    $calls = $script:queryCalls
    $output = @(Get-MiraxLink -Peer $peer)
    Assert-Fact ($script:queryCalls -eq ($calls + 1)) 'Capture must issue exactly one query.'
    Assert-Fact ($output.Count -eq 1) 'Capture must emit exactly one object.'
    $snapshot = $output[0]
    Assert-Fact ($snapshot.Peer -ceq $peer) 'The snapshot must name its explicit peer.'
    Assert-Fact ($snapshot.Connections -is [array] -and $snapshot.Connections.Count -eq 2) 'Wrong scoped connections.'
    Assert-Fact (($snapshot.Connections.State -join ',') -ceq 'FinWait2,TimeWait') 'Raw closing states must survive.'
    Assert-Fact ($snapshot.Connections[0].CreationTimeUtc -ceq '2026-12-12T12:59:30.0000000Z') 'Creation time was not converted to UTC.'
    Assert-Fact ($null -eq $snapshot.Connections[1].CreationTimeUtc) 'An absent creation time was invented.'
    Assert-Fact ([datetimeoffset]$snapshot.StartedUtc -le [datetimeoffset]$snapshot.FinishedUtc) 'Capture times are invalid.'
    $script:queryRows = @($matched)
    $one = Get-MiraxLink -Peer $peer
    Assert-Fact ($one.Connections -is [array] -and $one.Connections.Count -eq 1) 'A singleton must remain an array.'
    $script:queryRows = @($unrelated)
    $empty = Get-MiraxLink -Peer $peer
    Assert-Fact ($empty.Connections -is [array] -and $empty.Connections.Count -eq 0) 'An empty peer scope must remain an array.'
}

Test-Fixture 'query failure propagates even after a partial result' {
    $script:queryRows = @([pscustomobject]@{ RemoteAddress = $peer })
    $script:queryFails = $true
    $failure = $null
    $output = @()
    try { $output = @(Get-MiraxLink -Peer $peer) }
    catch { $failure = $_.Exception.Message }
    finally { $script:queryFails = $false; $script:queryRows = @() }
    Assert-Fact ($failure -ceq 'offline inventory failure') 'The original error should reach the caller.'
    Assert-Fact ($output.Count -eq 0) 'A failed inventory must not emit a snapshot.'
}

Test-Fixture 'closed and time-wait rows bind to the prior flows' {
    $result = Compare-Fixture @((New-SocketRow 7236 59931 Closed), (New-SocketRow $uibcPort 54439 TimeWait))
    Assert-Fact ($null -eq $result.BindingIssue) 'The fixture should bind.'
    Assert-Fact ($result.Rtsp.PriorEstablished.Count -eq 1 -and $result.Uibc.PriorEstablished.Count -eq 1) 'Expected one prior Established row per leg.'
    Assert-Fact ($result.Rtsp.SameFlow[0].Connection.State -ceq 'Closed' -and
        $result.Uibc.SameFlow[0].Connection.State -ceq 'TimeWait') 'The original terminal states must survive.'
    foreach ($leg in @($result.Rtsp, $result.Uibc)) {
        Assert-Fact ($leg.SameFlow[0].StateClass -eq 'Terminal' -and $leg.SameFlowEstablished -eq $false) 'Terminal must not be Established.'
        Assert-Fact ($leg.SameSourceEndpointNonterminal.Count -eq 0 -and $leg.PossibleReplacements.Count -eq 0) 'Terminal rows cannot be live replacements.'
    }
}

Test-Fixture 'missing rows are not observed terminal rows' {
    $result = Compare-Fixture
    foreach ($leg in @($result.Rtsp, $result.Uibc)) {
        Assert-Fact ($leg.PriorFlowBound -and $leg.SameFlow.Count -eq 0 -and $leg.SameSourceEndpoint.Count -eq 0) 'Missing is distinct from a terminal observation.'
    }
}

Test-Fixture 'an unchanged flow stays Established and is not a possible replacement' {
    $result = Compare-Fixture @($rtsp, $uibc)
    foreach ($leg in @($result.Rtsp, $result.Uibc)) {
        Assert-Fact ($leg.SameFlowEstablished -and $leg.SameFlow.Count -eq 1) 'The unchanged flow was not found.'
        Assert-Fact ($leg.SameSourceEndpointNonterminal.Count -eq 1 -and $leg.PossibleReplacements.Count -eq 0) 'Known originals are not replacements.'
    }
}

Test-Fixture 'ambiguous baseline cannot identify a flow; the other leg can still bind' {
    $baseline = $before.PSObject.Copy()
    $baseline.Connections += New-SocketRow 7236 59932
    $result = Compare-Fixture -Rows @($rtsp, $uibc) -Baseline $baseline
    Assert-Fact ($result.Rtsp.PriorEstablished.Count -eq 2 -and -not $result.Rtsp.PriorFlowBound -and
        $null -eq $result.Rtsp.SameFlowEstablished) 'Two prior Established rows must not be resolved arbitrarily.'
    Assert-Fact ($result.Uibc.SameFlowEstablished) 'A known independent leg was lost.'
    Assert-Fact ($result.Rtsp.PossibleReplacements.Count -eq 1 -and
        $result.Rtsp.PossibleReplacements[0].Connection.LocalPort -eq 7236) 'Only the unbound row should remain a possible replacement.'
}

Test-Fixture 'half-closing flows are not terminal' {
    $result = Compare-Fixture @((New-SocketRow 7236 59931 FinWait2), (New-SocketRow $uibcPort 54439 CloseWait))
    foreach ($leg in @($result.Rtsp, $result.Uibc)) {
        Assert-Fact ($leg.SameFlow[0].StateClass -eq 'HalfClosed' -and $leg.SameFlowEstablished -eq $false) 'Half-closed must be distinct from terminal and Established.'
        Assert-Fact ($leg.SameSourceEndpointNonterminal.Count -eq 1) 'A half-closed endpoint is still nonterminal.'
    }
}

Test-Fixture 'same endpoint with a different owner or creation is a possible replacement' {
    $result = Compare-Fixture @(
        (New-SocketRow 7236 59931 -Owner 1700),
        (New-SocketRow $uibcPort 54439 -Created $actionUtc)
    )
    foreach ($leg in @($result.Rtsp, $result.Uibc)) {
        Assert-Fact ($leg.SameFlow.Count -eq 0 -and $leg.SameSourceEndpointNonterminal.Count -eq 1) 'Endpoint alone is not flow identity.'
        Assert-Fact ($leg.PossibleReplacements.Count -eq 2) 'Unbound nonterminal rows must remain possible replacements.'
    }
}

Test-Fixture 'same-peer changes of local or remote port or local address remain possible replacements' {
    $result = Compare-Fixture @(
        (New-SocketRow 50020 54439 SynSent), (New-SocketRow 7236 59932),
        (New-SocketRow 7236 59931 -LocalAddress '192.0.2.2')
    )
    Assert-Fact ($result.Rtsp.SameFlow.Count -eq 0 -and $result.Rtsp.SameSourceEndpointNonterminal.Count -eq 1) 'A tuple change must not bind to the old flow.'
    Assert-Fact ($result.Uibc.SameFlow.Count -eq 0 -and $result.Uibc.SameSourceEndpointNonterminal.Count -eq 0) 'A different local port is not the original source endpoint.'
    Assert-Fact ($result.Rtsp.PossibleReplacements.Count -eq 3 -and $result.Uibc.PossibleReplacements.Count -eq 3) 'All same-peer unbound rows must remain possible replacements.'
}

Test-Fixture 'unknown state or missing identity cannot prove terminal' {
    $result = Compare-Fixture @(
        (New-SocketRow 7236 59931 ProviderSpecific), (New-SocketRow $uibcPort 54439 TimeWait -Owner 0 -Created $null)
    )
    Assert-Fact ($result.Rtsp.SameFlow[0].StateClass -eq 'Unknown' -and
        $result.Rtsp.SameFlow[0].Connection.State -eq 'ProviderSpecific') 'Unknown state must remain raw and distinct.'
    Assert-Fact ($result.Uibc.SameSourceEndpoint[0].StateClass -eq 'Terminal' -and
        $result.Uibc.SameFlow.Count -eq 0) 'Terminal endpoint observation without identity is not the original flow.'
    $baseline = $before.PSObject.Copy()
    $baseline.Connections = @((New-SocketRow 7236 59931 -Created $null))
    $result = Compare-Fixture -Rows @($rtsp) -Baseline $baseline
    Assert-Fact ($result.Rtsp.PriorEstablished.Count -eq 1 -and -not $result.Rtsp.PriorFlowBound -and
        $null -eq $result.Rtsp.SameFlowEstablished) 'A prior row without creation time cannot bind.'
}

Test-Fixture 'peer and action-window binding are required' {
    $after = New-Sample @($rtsp)
    $after.Peer = '192.0.2.38'
    $result = Compare-MiraxLink -Before $before -After $after -UibcPort $uibcPort
    Assert-Fact ($result.BindingIssue -eq 'PeerMismatch' -and $null -eq $result.Rtsp) 'Cross-peer comparisons cannot bind.'
    $after = New-Sample @($rtsp)
    $after.ActionUtc = '2026-12-12T13:00:01.0150000Z'
    $result = Compare-MiraxLink -Before $before -After $after -UibcPort $uibcPort
    Assert-Fact ($result.BindingIssue -eq 'NotActionOrdered' -and $null -eq $result.Rtsp) 'An observation starting before the action cannot bind.'
    $after.PSObject.Properties.Remove('ActionUtc')
    $result = Compare-MiraxLink -Before $before -After $after -UibcPort $uibcPort
    Assert-Fact ($result.BindingIssue -eq 'InvalidTimestamps' -and $null -eq $result.Uibc) 'Missing action time cannot bind.'
}

Test-Fixture 'UIBC is selected only by the supplied negotiation port' {
    $baseline = $before.PSObject.Copy()
    $baseline.Connections = @($uibc)
    $result = Compare-MiraxLink -Before $baseline -After (New-Sample @($uibc)) -UibcPort 50020
    Assert-Fact ($result.Uibc.PriorEstablished.Count -eq 0 -and -not $result.Uibc.PriorFlowBound) 'A sole same-peer TCP flow does not imply the UIBC port.'
}

# Reduced frames from proj-80212254-{tcl-overlay,ha1-media}/real/panel. Keep the
# two original TCP rows, the TCL QDC lag and the HA1 no-path reply independent.
$screen = '\\.\DISPLAY31'
$physical = @(
    'PATH idx=0 srcLuid=45468:0 srcId=0 srcModeIdx=1 srcStatus=1 tgtLuid=45468:0 tgtId=206371 tgtModeIdx=0 tech=5 techName=HDMI avail=true rotation=1 scaling=1 flags=1 tgtStatus=1'
    'SRC idx=0 gdi=\\.\DISPLAY1 status=ok'
    'SCREEN name=\\.\DISPLAY1 primary=true bounds=0,0,2560,1080 work=0,0,2560,1032 bits=32'
)
$tcl = @('TOPO utc=2026-12-15T23:16:37.9246460Z qdc=QDC_ONLY_ACTIVE_PATHS count=2 rawPc=2 rawMc=4 clone=no') + $physical + @(
    'PATH idx=1 srcLuid=427283317:0 srcId=0 srcModeIdx=3 srcStatus=1 tgtLuid=427283317:0 tgtId=256 tgtModeIdx=2 tech=15 techName=MIRACAST avail=true rotation=1 scaling=1 flags=1 tgtStatus=1'
    "SRC idx=1 gdi=$screen status=ok"
    "SCREEN name=$screen primary=false bounds=4480,0,1280,720 work=4480,0,1280,672 bits=32"
    "VERDICT result=CONFIRMED reason=ok miracastIdx=1 gdi=$screen screen=$screen primary=false count=2 clone=no"
)
$gone = @('TOPO utc=2026-12-15T23:16:44.7103280Z qdc=QDC_ONLY_ACTIVE_PATHS count=1 rawPc=1 rawMc=2 clone=no') + $physical +
    'VERDICT result=FAIL reason=no-miracast-path miracastIdx=none gdi=none screen=none primary=none count=1 clone=no'
$idle = @'
20373
  Display: mDisplayId=0 (organized)
  mCurrentFocus=Window{422a729 u0 me.trinitrix.mirax/me.trinitrix.mirax.MainActivity}
curState=InactiveState
mWifiP2pInfo groupFormed: false isGroupOwner: false groupOwnerIpAddress: none
mGroup null
'@
$releasing = @"
20373
  Display: mDisplayId=0 (organized)
  mCurrentFocus=Window{1718f1d u0 me.trinitrix.mirax/me.trinitrix.mirax.ui.projection.PictureActivity}
curState=OngoingGroupRemovalState
mWifiP2pInfo groupFormed: true isGroupOwner: false groupOwnerIpAddress: 192.0.2.1
17: p2p0    inet $peer/24
"@
$liveLink = New-Sample @($rtsp,$uibc)
$quietLink = New-Sample

function Invoke-RetirementFixture($Links, $Topologies, $Phones, [string]$ExpireOn = '', [switch]$CannotReap) {
    $fixture = @{Links=$Links;Topologies=$Topologies;Phones=$Phones;Reads=0;Top=0;Phone=0;Stops=0;
        Tags=[Collections.Generic.List[string]]::new();ExpireOn=$ExpireOn;CannotReap=$CannotReap}
    $retirementGuard = New-MiraxRetirementGuard @{
        Clock=@{ElapsedMilliseconds=5000L};BudgetMs=360000L;EndUtc=[DateTimeOffset]::UtcNow.AddMinutes(5);Restoring=$false
    } $peer
    function Start-Sleep { param($Milliseconds) }
    function Snapshot($Tag, $Budget) {
        Assert-Fact ([object]::ReferenceEquals($Budget,$retirementGuard) -and $Budget.Peer -ceq $peer) 'Link guard changed.'
        Assert-Fact ($fixture.Reads -lt $fixture.Links.Count) 'Unexpected link read.'
        $Budget.Observer = 'fixture worker'
        $fixture.Tags.Add($Tag)
        $sample = $fixture.Links[$fixture.Reads++].PSObject.Copy()
        $sample.StartedUtc = $Budget.BeginUtc.AddMilliseconds(10 * $fixture.Reads).ToString('o')
        $sample.FinishedUtc = $Budget.BeginUtc.AddMilliseconds(10 * $fixture.Reads + 1).ToString('o')
        if ($fixture.ExpireOn -ceq $Tag) { $Budget.Clock.ElapsedMilliseconds = $Budget.BudgetMs - 45000 }
        $sample
    }
    function DeviceState($Budget) {
        Assert-Fact ([object]::ReferenceEquals($Budget,$retirementGuard) -and $fixture.Phone -lt $fixture.Phones.Count) 'Unexpected phone read.'
        $fixture.Phones[$fixture.Phone++] -replace '\r\n', "`n"
    }
    function Topology($Step, $Budget) {
        Assert-Fact ([object]::ReferenceEquals($Budget,$retirementGuard) -and $fixture.Top -lt $fixture.Topologies.Count) 'Unexpected topology read.'
        $fixture.Tags.Add($Step)
        $fixture.Topologies[$fixture.Top++]
    }
    function Stop-MiraxInputObserver($Budget) {
        Assert-Fact ([object]::ReferenceEquals($Budget,$retirementGuard)) 'The wrong worker was stopped.'
        $fixture.Stops++
        if ($fixture.CannotReap) { throw [InvalidOperationException]::new('Input: observer final reap was not confirmed.') }
        $Budget.Observer = $null
    }
    $result = $failure = $null
    try {
        $assigned = Get-MiraxRetirementTopology $tcl $screen
        $result = Wait-MiraxRetirement $retirementGuard $before $assigned $screen 20373 $releasing
    } catch { $failure = $_.Exception }
    [pscustomobject]@{Result=$result;Failure=$failure.Message;Exception=$failure;Fixture=$fixture;Guard=$retirementGuard}
}

foreach ($scenario in 'TCL','HA1','in-flight group') {
    Test-Fixture "${scenario}: original release is diagnostic; only a distinct terminal pair is returned" {
        $firstTopology = if ($scenario -ceq 'HA1') { ,$gone } else { ,$tcl }
        $firstPhone = if ($scenario -ceq 'in-flight group') { $releasing } else { $idle }
        $run = Invoke-RetirementFixture @($liveLink,$quietLink,$quietLink,$quietLink) @($firstTopology,$gone,$gone) @($firstPhone,$idle,$idle)
        Assert-Fact ($null -eq $run.Failure) $run.Failure
        Assert-Fact ($run.Result.AfterAction.Connections.Count -eq 0 -and $run.Result.PreCleanup.Connections.Count -eq 0 -and
            [DateTimeOffset]$run.Result.AfterAction.FinishedUtc -lt [DateTimeOffset]$run.Result.PreCleanup.StartedUtc) 'The terminal pair is stale or not terminal.'
        Assert-Fact (($run.Result.Topology -join "`n") -ceq ($gone -join "`n")) 'The final topology is not the no-path reply.'
        Assert-Fact (($run.Fixture.Tags -join ',') -ceq 'settle-link-1,settle-topology-1,settle-link-2,settle-topology-2,settle-after-action,settle-final,settle-pre-cleanup') 'Lost, reordered or mislabeled diagnostic evidence.'
        Assert-Fact ($run.Fixture.Stops -eq 1 -and $null -eq $run.Guard.Observer) 'The worker must be reaped before the pair is returned.'
    }
}

Test-Fixture 'a changed or returning flow cannot be discarded' {
    $replacement = New-Sample @($rtsp, (New-SocketRow $uibcPort 54439 -Owner 1700))
    $changed = Invoke-RetirementFixture @( $replacement ) @() @()
    Assert-Fact (!$changed.Result -and $changed.Failure -like '*flow identity*' -and !$changed.Guard.Observer) 'Accepted a replacement UIBC flow or leaked the worker.'
    $returning = Invoke-RetirementFixture @($quietLink,$liveLink) @(,$tcl) @($idle)
    Assert-Fact (!$returning.Result -and $returning.Failure -like '*flow returned*' -and !$returning.Guard.Observer) 'Accepted a returning original flow or leaked the worker.'
}

Test-Fixture 'native DeleteTcb is terminal and survives in the evidence' {
    $raw = [Net.NetworkInformation.TcpState]::DeleteTcb.ToString()
    $nativeTerminal = New-Sample @((New-SocketRow 7236 59931 $raw))
    $run = Invoke-RetirementFixture @($nativeTerminal,$nativeTerminal,$quietLink) @($gone,$gone) @($idle,$idle)
    Assert-Fact ($null -eq $run.Failure) "Native terminal state was rejected: $($run.Failure)"
    Assert-Fact ($run.Result.AfterAction.Connections[0].State -ceq $raw) 'The native terminal spelling was rewritten.'
}

Test-Fixture 'a terminal TCP row cannot return after absence' {
    $terminalLink = New-Sample @((New-SocketRow 7236 59931 TimeWait))
    $run = Invoke-RetirementFixture @($quietLink,$terminalLink,$quietLink,$quietLink) @($tcl,$gone,$gone) @($idle,$idle,$idle)
    Assert-Fact (!$run.Result -and $run.Failure -like '*flow returned*' -and $run.Fixture.Reads -eq 2 -and
        !$run.Guard.Observer) 'Accepted or retried a terminal row that returned after absence.'
}

# Both Windows legs reported this sentinel on their already-bound UIBC tuple.
$timeWaitSentinel = New-SocketRow $uibcPort $uibc.RemotePort TimeWait ([uint32]0) '1601-01-01T00:00:00.0000000Z'

Test-Fixture 'the exact TimeWait sentinel survives two independent terminal readings' {
    $script:queryRows = @([pscustomobject]@{
        LocalAddress=$timeWaitSentinel.LocalAddress; LocalPort=$timeWaitSentinel.LocalPort
        RemoteAddress=$timeWaitSentinel.RemoteAddress; RemotePort=$timeWaitSentinel.RemotePort
        State=[byte]11; OwningProcess=$timeWaitSentinel.OwningProcess
        CreationTime=[DateTimeOffset]$timeWaitSentinel.CreationTimeUtc
    })
    try { $native = Get-MiraxLink -Peer $peer } finally { $script:queryRows = @() }
    $decoded = $native | ConvertTo-Json -Depth 5 -Compress | ConvertFrom-Json -DateKind String
    $run = Invoke-RetirementFixture @($decoded,$native,$decoded) @($gone,$gone) @($idle,$idle)
    Assert-Fact ($null -eq $run.Failure) $run.Failure
    $first = $run.Result.AfterAction
    $second = $run.Result.PreCleanup
    Assert-Fact ($run.Fixture.Reads -eq 3 -and [DateTimeOffset]$first.FinishedUtc -lt [DateTimeOffset]$second.StartedUtc) 'Terminal samples must be independent.'
    Assert-Fact ($first.Connections[0].OwningProcess -is [uint32] -and $second.Connections[0].OwningProcess -is [long]) 'The CIM or JSON owner type changed.'
    $raw = $timeWaitSentinel | ConvertTo-Json -Compress
    foreach ($sample in $first,$second) {
        Assert-Fact ($sample.Connections.Count -eq 1 -and ($sample.Connections[0] | ConvertTo-Json -Compress) -ceq $raw) 'The terminal row was rewritten.'
    }
}

Test-Fixture 'only the exact sentinel on the bound tuple is exempt from the creation-time check' {
    foreach ($change in @(
        @{State='Closed'}, @{State='timewait'}, @{State=[Net.NetworkInformation.TcpState]::TimeWait},
        @{OwningProcess='0'}, @{OwningProcess=[double]0}, @{OwningProcess=$false}, @{OwningProcess=$null}, @{OwningProcess=$uibc.OwningProcess},
        @{CreationTimeUtc='1601-01-01T00:00:00.0000000+00:00'}, @{CreationTimeUtc=[DateTimeOffset]$timeWaitSentinel.CreationTimeUtc},
        @{LocalPort=50011}, @{RemotePort=54440}, @{LocalAddress='192.0.2.2'}, @{RemoteAddress='192.0.2.38'}
    )) {
        $row = $timeWaitSentinel.PSObject.Copy()
        foreach ($field in $change.Keys) { $row.$field = $change[$field] }
        $run = Invoke-RetirementFixture @((New-Sample @($row))) @() @()
        Assert-Fact (!$run.Result -and $run.Failure -ceq 'Retirement: flow identity changed' -and $run.Fixture.Reads -eq 1 -and
            !$run.Guard.Observer) "Accepted a TimeWait sentinel near miss in $field."
    }
}

Test-Fixture 'the exact TimeWait sentinel cannot return after absence' {
    $sentinel = New-Sample @($timeWaitSentinel)
    $run = Invoke-RetirementFixture @($quietLink,$sentinel) @(,$tcl) @($idle)
    Assert-Fact (!$run.Result -and $run.Failure -ceq 'Retirement: flow returned' -and $run.Fixture.Reads -eq 2 -and
        !$run.Guard.Observer) 'Accepted or retried a TimeWait sentinel that returned after absence.'
}

Test-Fixture 'a changed Miracast path or a returning path fails closed' {
    $other = $tcl -creplace 'tgtLuid=427283317:0', 'tgtLuid=427283318:0'
    $wrong = Invoke-RetirementFixture @($liveLink) @(,$other) @($idle)
    Assert-Fact (!$wrong.Result -and $wrong.Failure -like '*topology changed*' -and !$wrong.Guard.Observer) 'Accepted a path with a different target LUID.'
    $returning = Invoke-RetirementFixture @($liveLink,$quietLink) @($gone,$tcl) @($idle,$idle)
    Assert-Fact (!$returning.Result -and $returning.Failure -like '*topology returned*' -and !$returning.Guard.Observer) 'Accepted a returning QDC path.'
}

Test-Fixture 'wired GDI, bounds and primary cannot change behind the same QDC PATH' {
    $renamed = $gone -creplace '\bDISPLAY1\b', 'DISPLAY2'
    $moved = $gone -creplace 'bounds=0,0,2560,1080', 'bounds=0,0,1920,1080'
    $primary = $gone -creplace 'primary=true', 'primary=false'
    foreach ($changed in @($renamed,$moved,$primary)) {
        $run = Invoke-RetirementFixture @($liveLink,$quietLink,$quietLink,$quietLink) @($tcl,$changed,$gone) @($idle,$idle,$idle)
        Assert-Fact (!$run.Result -and $run.Failure -like '*topology changed*' -and $run.Fixture.Top -eq 2 -and
            !$run.Guard.Observer) 'Accepted or retried a changed wired display.'
    }
    $work = $gone -creplace 'work=0,0,2560,1032', 'work=0,0,2560,1024'
    $run = Invoke-RetirementFixture @($quietLink,$quietLink,$quietLink) @($work,$gone) @($idle,$idle)
    Assert-Fact ($null -eq $run.Failure) 'A work-area change must not change wired layout identity.'
}

Test-Fixture 'two active paths cannot map to the same screen' {
    $duplicate = $tcl -creplace '^SRC idx=0 .+$', "SRC idx=0 gdi=$screen status=ok"
    $run = Invoke-RetirementFixture @($liveLink) @(,$duplicate) @($idle)
    Assert-Fact (!$run.Result -and $run.Failure -like '*unclear topology*' -and $run.Fixture.Top -eq 1 -and
        !$run.Guard.Observer) 'Accepted or retried an ambiguous source-to-screen mapping.'
}

Test-Fixture 'a cached WinForms screen on QDC removal blocks retirement without retry' {
    $stale = $gone[0..($gone.Count - 2)] + @($tcl -cmatch '^SCREEN .* primary=false ') +
        $gone[-1].Replace('reason=no-miracast-path', 'reason=source-layout-changed')
    $run = Invoke-RetirementFixture @($liveLink,$quietLink) @($tcl,$stale,$gone) @($idle,$idle)
    Assert-Fact (!$run.Result -and $run.Failure -like '*unclear topology*' -and $run.Fixture.Top -eq 2 -and
        $run.Fixture.Stops -eq 1 -and !$run.Guard.Observer) 'Accepted or retried a cached screen mismatch.'
}

Test-Fixture 'the assigned phone foreground and one-way P2P release are required' {
    foreach ($wrong in ($idle -replace '^20373','20374'), ($idle -replace 'me\.trinitrix\.mirax/','another.app/')) {
        $run = Invoke-RetirementFixture @($liveLink) @() @($wrong)
        Assert-Fact (!$run.Result -and $run.Failure -like '*phone ownership*' -and !$run.Guard.Observer) 'Accepted a foreign process or foreground.'
    }
    $changed = Invoke-RetirementFixture @($liveLink) @() @($releasing.Replace('192.0.2.1', '192.0.2.2'))
    Assert-Fact (!$changed.Result -and $changed.Failure -like '*group changed*' -and !$changed.Guard.Observer) 'Accepted a different group.'
    $returning = Invoke-RetirementFixture @($liveLink,$quietLink) @(,$tcl) @($idle,$releasing)
    Assert-Fact (!$returning.Result -and $returning.Failure -like '*group returned*' -and !$returning.Guard.Observer) 'Accepted a group that returned after idle.'
}

Test-Fixture 'the total deadline is clamped on both clocks, leaving recovery time' {
    $leg = @{Clock=@{ElapsedMilliseconds=5000L};BudgetMs=360000L;EndUtc=[DateTimeOffset]::UtcNow.AddMinutes(5);Restoring=$false}
    $budget = New-MiraxRetirementGuard $leg $peer
    Assert-Fact ($budget.BudgetMs -eq 82000L -and $budget.EndUtc -eq $budget.BeginUtc.AddSeconds(77)) 'Did not cap the single window at 32 seconds plus the existing reserve.'
    $leg.BudgetMs = 50700L
    $leg.EndUtc = [DateTimeOffset]::UtcNow.AddSeconds(46)
    $budget = New-MiraxRetirementGuard $leg $peer
    Assert-Fact ($budget.BudgetMs -eq $leg.BudgetMs -and $budget.EndUtc -eq $leg.EndUtc -and (Get-MiraxInputWait $budget) -le 700) 'Used the leg recovery reserve or extended its UTC deadline.'
    $budget.EndUtc = [DateTimeOffset]::UtcNow.AddSeconds(44)
    Assert-Fact (!(Get-MiraxInputWait $budget)) 'UTC expiry was ignored.'
    $budget.Clock.ElapsedMilliseconds = 5700L
    Assert-Fact (!(Get-MiraxInputWait (New-MiraxRetirementGuard $leg $peer))) 'Monotonic expiry was ignored.'
}

Test-Fixture 'late terminal samples and unreaped workers do not return evidence' {
    $links = @($quietLink,$quietLink,$quietLink)
    $topologies = @($gone,$gone)
    $run = Invoke-RetirementFixture $links $topologies @($idle) -ExpireOn settle-pre-cleanup
    Assert-Fact (!$run.Result -and $run.Failure -like '*deadline*' -and $run.Fixture.Stops -eq 1 -and !$run.Guard.Observer) 'Credited a late sample or leaked the worker.'
    $run = Invoke-RetirementFixture $links $topologies @($idle,$idle) -CannotReap
    Assert-Fact (!$run.Result -and $run.Failure -like '*reap*' -and $run.Fixture.Stops -eq 1 -and $run.Guard.Observer) 'An unreaped worker must block credit without losing its identity.'
}

Test-Fixture 'an observation error remains visible alongside an unreaped worker' {
    $replacement = New-Sample @((New-SocketRow 7236 59931 -Owner 1700))
    $run = Invoke-RetirementFixture @($replacement) @() @() -CannotReap
    Assert-Fact (!$run.Result -and $run.Failure -like '*flow identity changed*' -and
        $run.Failure -like '*reap was not confirmed*' -and $run.Fixture.Stops -eq 1 -and $run.Guard.Observer) `
        "The original observation diagnosis was lost: $($run.Failure)"
    Assert-Fact ($run.Exception -is [AggregateException] -and $run.Exception.InnerExceptions.Count -eq 2 -and
        $run.Exception.InnerExceptions[0].Message -ceq 'Retirement: flow identity changed' -and
        $run.Exception.InnerExceptions[1] -is [InvalidOperationException]) 'The original errors were not chained.'
}

if ($script:failures) { exit 1 }
exit 0
