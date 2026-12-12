function Test-MiraxLinkIpv4 {
    param([string]$Address)
    [ipaddress]$parsed = $null
    [ipaddress]::TryParse($Address, [ref]$parsed) -and
        $parsed.AddressFamily -eq 'InterNetwork' -and $parsed.ToString() -ceq $Address
}

function Get-MiraxLink {
    [CmdletBinding()]
    param([Parameter(Mandatory)][string]$Peer)

    if (-not (Test-MiraxLinkIpv4 $Peer)) { throw 'Peer must be a canonical IPv4 address.' }
    $started = [datetime]::UtcNow
    # Filter at the provider so a short-lived worker need not materialize the entire TCP table.
    $rows = @(Get-CimInstance -Namespace root/StandardCimv2 -ClassName MSFT_NetTCPConnection `
        -Filter "RemoteAddress = '$Peer'" -OperationTimeoutSec 3 -ErrorAction Stop)
    $finished = [datetime]::UtcNow
    [pscustomobject]@{
        Peer = $Peer
        StartedUtc = $started.ToString('o')
        FinishedUtc = $finished.ToString('o')
        Connections = @(foreach ($row in $rows) {
            if ($row.RemoteAddress -cne $Peer) { continue }
            [pscustomobject]@{
                LocalAddress = $row.LocalAddress
                LocalPort = $row.LocalPort
                RemoteAddress = $row.RemoteAddress
                RemotePort = $row.RemotePort
                State = ([Net.NetworkInformation.TcpState]$row.State).ToString()
                CreationTimeUtc = if ($null -ne $row.CreationTime) {
                    ([datetimeoffset]$row.CreationTime).UtcDateTime.ToString('o')
                }
                OwningProcess = $row.OwningProcess
            }
        })
    }
}

# The caller records the actual action instant in After.ActionUtc.
function Compare-MiraxLink {
    [CmdletBinding()]
    param(
        [Parameter(Mandatory)][pscustomobject]$Before,
        [Parameter(Mandatory)][pscustomobject]$After,
        [Parameter(Mandatory)][ValidateRange(1, 65535)][int]$UibcPort
    )

    function Read-LinkInstant($Value) {
        if ($Value -is [datetimeoffset]) { return $Value }
        if ($Value -is [datetime] -and $Value.Kind -eq 'Utc') { return [datetimeoffset]$Value }
        $instant = [datetimeoffset]::MinValue
        if ($Value -is [string] -and $Value -cmatch '^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(\.\d{1,7})?(Z|[+-]\d{2}:\d{2})\z' -and
            [datetimeoffset]::TryParse($Value, [cultureinfo]::InvariantCulture, 'None', [ref]$instant)) {
            $instant
        }
    }

    function Get-LinkIdentity($Row, [datetimeoffset]$Finished) {
        $created = Read-LinkInstant $Row.CreationTimeUtc
        [uint16]$localPort = 0
        [uint16]$remotePort = 0
        [uint32]$owner = 0
        if ($null -eq $created -or $created -gt $Finished -or -not (Test-MiraxLinkIpv4 $Row.LocalAddress) -or
            -not [uint16]::TryParse([string]$Row.LocalPort, [ref]$localPort) -or $localPort -eq 0 -or
            -not [uint16]::TryParse([string]$Row.RemotePort, [ref]$remotePort) -or $remotePort -eq 0 -or
            -not [uint32]::TryParse([string]$Row.OwningProcess, [ref]$owner) -or $owner -eq 0) { return }
        @($Row.LocalAddress, $localPort, $Row.RemoteAddress, $remotePort, $owner, $created.UtcDateTime.Ticks) -join '|'
    }

    if ($UibcPort -eq 7236) { throw 'UibcPort must differ from the RTSP source port (7236).' }
    $result = [pscustomobject]@{
        Peer = $Before.Peer
        BeforeStartedUtc = $Before.StartedUtc
        BeforeFinishedUtc = $Before.FinishedUtc
        ActionUtc = if ($After.PSObject.Properties['ActionUtc']) { $After.ActionUtc }
        AfterStartedUtc = $After.StartedUtc
        AfterFinishedUtc = $After.FinishedUtc
        BindingIssue = $null
        Rtsp = $null
        Uibc = $null
    }
    if ($Before.Peer -isnot [string] -or $After.Peer -isnot [string] -or
        $Before.Peer -cne $After.Peer -or -not (Test-MiraxLinkIpv4 $Before.Peer)) {
        $result.BindingIssue = 'PeerMismatch'
        return $result
    }
    $beforeStart = Read-LinkInstant $result.BeforeStartedUtc
    $beforeFinish = Read-LinkInstant $result.BeforeFinishedUtc
    $action = Read-LinkInstant $result.ActionUtc
    $afterStart = Read-LinkInstant $result.AfterStartedUtc
    $afterFinish = Read-LinkInstant $result.AfterFinishedUtc
    if ($null -in @($beforeStart, $beforeFinish, $action, $afterStart, $afterFinish)) {
        $result.BindingIssue = 'InvalidTimestamps'
        return $result
    }
    if ($beforeStart -gt $beforeFinish -or $beforeFinish -gt $action -or $action -gt $afterStart -or $afterStart -gt $afterFinish) {
        $result.BindingIssue = 'NotActionOrdered'
        return $result
    }
    if ($Before.Connections -isnot [array] -or $After.Connections -isnot [array] -or
        @($Before.Connections + $After.Connections | Where-Object {
            $null -eq $_ -or $_.RemoteAddress -isnot [string] -or $_.RemoteAddress -cne $result.Peer
        }).Count) {
        $result.BindingIssue = 'InvalidConnections'
        return $result
    }

    $ports = @{ Rtsp = 7236; Uibc = $UibcPort }
    $priorByRole = @{}
    $keys = @{}
    foreach ($role in $ports.Keys) {
        $port = $ports[$role]
        $prior = @($Before.Connections | Where-Object { $port -eq $_.LocalPort -and $_.State -eq 'Established' })
        $priorByRole[$role] = $prior
        if ($prior.Count -eq 1) { $keys[$role] = Get-LinkIdentity $prior[0] $beforeFinish }
    }
    $observed = @(foreach ($row in $After.Connections) {
        $stateClass = if ($row.State -in 'Closed', 'TimeWait', 'DeleteTCB') { 'Terminal' }
        elseif ($row.State -in 'FinWait1', 'FinWait2', 'CloseWait', 'Closing', 'LastAck') { 'HalfClosed' }
        elseif ($row.State -in 'Established', 'SynSent', 'SynReceived', 'Listen', 'Bound') { 'Nonterminal' }
        else { 'Unknown' }
        [pscustomobject]@{
            Identity = Get-LinkIdentity $row $afterFinish
            Observation = [pscustomobject]@{ Connection = $row; StateClass = $stateClass }
        }
    })
    # An unbound same-peer row may be a replacement even when its ports differ.
    $possibleReplacements = @(foreach ($row in $observed) {
        if ($row.Observation.StateClass -ne 'Terminal' -and (-not $row.Identity -or $row.Identity -cnotin $keys.Values)) {
            $row.Observation
        }
    })
    foreach ($role in $ports.Keys) {
        $port = $ports[$role]
        $prior = $priorByRole[$role]
        $key = $keys[$role]
        $sameFlow = @(foreach ($row in $observed) {
            if ($key -and $key -ceq $row.Identity) { $row.Observation }
        })
        $sameSource = @(if ($prior.Count -eq 1 -and (Test-MiraxLinkIpv4 $prior[0].LocalAddress)) {
            foreach ($row in $observed) {
                $connection = $row.Observation.Connection
                if ($prior[0].LocalAddress -ceq $connection.LocalAddress -and $port -eq $connection.LocalPort) {
                    $row.Observation
                }
            }
        })
        $result.$role = [pscustomobject]@{
            SourcePort = $port
            PriorEstablished = $prior
            PriorFlowBound = [bool]$key
            SameFlow = $sameFlow
            # False means Established was not observed, not that the old flow was observed closed.
            SameFlowEstablished = if ($key) { @($sameFlow | Where-Object { $_.Connection.State -eq 'Established' }).Count -gt 0 }
            SameSourceEndpoint = $sameSource
            SameSourceEndpointNonterminal = @($sameSource | Where-Object { $_.StateClass -in 'Nonterminal', 'HalfClosed' })
            PossibleReplacements = $possibleReplacements
        }
    }
    $result
}
