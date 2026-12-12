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

if ($script:failures) { exit 1 }
exit 0
