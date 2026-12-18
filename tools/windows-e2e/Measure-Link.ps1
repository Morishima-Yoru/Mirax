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

function New-MiraxRetirementGuard($Leg, [string]$Peer) {
    $guard = $Leg.Clone()
    $guard.Peer = $Peer
    $guard.Observer = $null
    $guard.RetirementObservation = $true
    $guard.BeginUtc = [DateTimeOffset]::UtcNow
    # Get-MiraxInputWait subtracts the same 45 seconds from both limits for recovery.
    $latest = $guard.BeginUtc.AddSeconds(77)
    if ($guard.EndUtc -gt $latest) { $guard.EndUtc = $latest }
    $guard.BudgetMs = [Math]::Min($Leg.BudgetMs, $Leg.Clock.ElapsedMilliseconds + 77000L)
    return $guard
}

function Get-MiraxRetirementTopology([string[]]$Lines, [string]$Screen) {
    $topo = @($Lines -cmatch '^TOPO ')
    $paths = @($Lines -cmatch '^PATH ')
    $sources = @($Lines -cmatch '^SRC ')
    $screens = @($Lines -cmatch '^SCREEN ')
    $verdict = @($Lines -cmatch '^VERDICT ')
    $count = $paths.Count
    if (!$count -or $topo.Count -ne 1 -or $verdict.Count -ne 1 -or $sources.Count -ne $count -or $screens.Count -ne $count -or
        $topo[0] -cnotmatch "^TOPO utc=\S+ qdc=QDC_ONLY_ACTIVE_PATHS count=$count rawPc=\d+ rawMc=\d+ clone=no$") {
        throw 'Retirement: unclear topology'
    }
    $identities = @{}
    $gdis = @{}
    $wired = @{}
    $layout = @{}
    $binding = $null
    $expected = "VERDICT result=FAIL reason=no-miracast-path miracastIdx=none gdi=none screen=none primary=none count=$count clone=no"
    $pathPattern = '^PATH idx=(\d+) (srcLuid=\d+:-?\d+ srcId=\d+) srcModeIdx=\d+ srcStatus=\d+ ' +
        '(tgtLuid=\d+:-?\d+ tgtId=\d+) tgtModeIdx=\d+ tech=(\d+) techName=(\S+) avail=(true|false) rotation=\d+ scaling=\d+ flags=\d+ tgtStatus=\d+$'
    foreach ($path in $paths) {
        if ($path -cnotmatch $pathPattern -or $identities.ContainsKey($Matches[2]) -or $identities.ContainsKey($Matches[3])) {
            throw 'Retirement: unclear topology'
        }
        $index = $Matches[1]
        $identities[$Matches[2]] = $identities[$Matches[3]] = $true
        $tech = $Matches[4]
        $cast = $Matches[5] -ceq 'MIRACAST' -and $Matches[6] -ceq 'true'
        $source = @($sources -cmatch "^SRC idx=$index ")
        if ($source.Count -ne 1 -or $source[0] -cnotmatch '^SRC idx=\d+ gdi=(\S+) status=ok$') { throw 'Retirement: unclear topology' }
        $gdi = $Matches[1]
        $name = [regex]::Escape($gdi)
        $mapped = @($screens -cmatch "^SCREEN name=$name ")
        if ($gdis.ContainsKey($gdi) -or $mapped.Count -ne 1 -or
            $mapped[0] -cnotmatch "^SCREEN name=$name (primary=(true|false) bounds=-?\d+,-?\d+,[1-9]\d*,[1-9]\d*)(?= |$)") {
            throw 'Retirement: unclear topology'
        }
        $gdis[$gdi] = $true
        # QDC array and mode indices may shift when a path is removed; they are not identities.
        $stable = $path -creplace '^PATH idx=\d+ ' -creplace ' (srcModeIdx|tgtModeIdx|srcStatus|tgtStatus)=\d+'
        if ($tech -ceq '15') {
            if ($binding -or !$cast -or $count -lt 2 -or $gdi -cne $Screen -or $Matches[2] -cne 'false') { throw 'Retirement: unclear topology' }
            $binding = $stable
            $expected = "VERDICT result=CONFIRMED reason=ok miracastIdx=$index gdi=$Screen screen=$Screen primary=false count=$count clone=no"
        } else {
            $wired[$gdi] = "$gdi $stable"
            $layout[$gdi] = "$gdi $($Matches[1])"
        }
    }
    if ($verdict[0] -cne $expected -or (!$binding -and $gdis.ContainsKey($Screen))) { throw 'Retirement: unclear topology' }
    $names = @($wired.Keys | Sort-Object)
    return @{Path=$binding;Wired=($wired[$names] -join "`n");Layout=($layout[$names] -join "`n")}
}

# Only this read-only loop can promote a terminal pair. Every attempt is recorded by the caller.
function Wait-MiraxRetirement($Guard, $Before, $Assigned, [string]$Screen, [int]$AppPid, [string]$BeforeDevice) {
    $terminal = 'Closed','TimeWait','DeleteTCB'
    $closing = 'FinWait1','FinWait2','CloseWait','Closing','LastAck'
    $routePattern = '(?m)^\d+: p2p\S* +inet \S+'
    $routes = [regex]::Matches($BeforeDevice, $routePattern)
    $control = @($Before.Connections | Where-Object { $_.LocalPort -eq 7236 -and $_.State -ceq 'Established' })
    if ($Before.Connections -isnot [array] -or $Before.Peer -cne $Guard.Peer -or !(Test-MiraxLinkIpv4 $Guard.Peer) -or
        !$Assigned.Path -or $control.Count -ne 1 -or $routes.Count -ne 1 -or
        $routes[0].Value -cnotmatch (' inet ' + [regex]::Escape($Guard.Peer) + '/\d{1,2}$')) {
        throw 'Retirement: original projection is not bound'
    }
    $origin = $control[0].LocalAddress
    $previous = @{Link=$Guard.BeginUtc;Group=0;RouteGone=$false;Main=$false;PathGone=$false}
    $flows = @{}
    foreach ($row in $Before.Connections) {
        $port = [int]$row.LocalPort
        if ($flows.ContainsKey($port) -or $row.RemoteAddress -cne $Guard.Peer -or $row.LocalAddress -cne $origin -or
            !(Test-MiraxLinkIpv4 $origin) -or $port -lt 1 -or $port -gt 65535 -or
            $row.RemotePort -lt 1 -or $row.RemotePort -gt 65535 -or
            $row.OwningProcess -le 0 -or $row.OwningProcess -ne $control[0].OwningProcess -or
            !$row.CreationTimeUtc -or [DateTimeOffset]$row.CreationTimeUtc -lt [DateTimeOffset]$control[0].CreationTimeUtc -or
            [DateTimeOffset]$row.CreationTimeUtc -gt [DateTimeOffset]$Before.FinishedUtc -or
            ($row.State -cne 'Established' -and $row.State -cnotin $closing)) { throw 'Retirement: original flow identity is unclear' }
        $flows[$port] = @{Row=$row;Stage=[int]($row.State -cin $closing)}
    }
    if ($flows.Count -gt 2 -or [DateTimeOffset]$Before.FinishedUtc -gt $Guard.BeginUtc) { throw 'Retirement: original peer sample is ambiguous' }

    function Assert-RetirementTime {
        if (!(Get-MiraxInputWait $Guard)) { throw [TimeoutException]::new('Retirement: deadline expired') }
    }
    function Read-RetirementLink($Step) {
        Assert-RetirementTime
        $sample = Snapshot $Step $Guard
        Assert-RetirementTime
        $start = [DateTimeOffset]$sample.StartedUtc
        $finish = [DateTimeOffset]$sample.FinishedUtc
        if ($sample.Peer -cne $Guard.Peer -or $sample.Connections -isnot [array] -or
            $start -lt $previous.Link -or $finish -lt $start -or $finish -le $previous.Link -or
            $finish -ge $Guard.EndUtc.AddSeconds(-45)) { throw 'Retirement: peer sample identity or time is invalid' }
        $previous.Link = $finish
        $seen = @{}
        foreach ($row in $sample.Connections) {
            $port = [int]$row.LocalPort
            $flow = $flows[$port]
            $done = $row.State -in $terminal
            $owner = $row.OwningProcess
            # Windows can report this sentinel on a TimeWait row without changing its tuple.
            $timeWaitSentinel = $row.State -is [string] -and $row.State -ceq 'TimeWait' -and
                ($owner -is [uint32] -or $owner -is [long] -or $owner -is [int]) -and $owner -eq 0 -and
                $row.CreationTimeUtc -is [string] -and $row.CreationTimeUtc -ceq '1601-01-01T00:00:00.0000000Z'
            if (!$flow -or $seen.ContainsKey($port) -or $row.RemoteAddress -cne $Guard.Peer -or
                $row.LocalAddress -cne $flow.Row.LocalAddress -or $row.RemotePort -ne $flow.Row.RemotePort -or
                ((!$done -or $row.OwningProcess) -and $row.OwningProcess -ne $flow.Row.OwningProcess) -or
                ((!$done -or $row.CreationTimeUtc) -and !$timeWaitSentinel -and $row.CreationTimeUtc -cne $flow.Row.CreationTimeUtc) -or
                (!$done -and $row.State -cne 'Established' -and $row.State -cnotin $closing)) { throw 'Retirement: flow identity changed' }
            $stage = if ($done) { 2 } else { [int]($row.State -cin $closing) }
            if ($stage -lt $flow.Stage) { throw 'Retirement: flow returned' }
            $flow.Stage = $seen[$port] = $stage
        }
        foreach ($port in $flows.Keys) {
            if (!$seen.ContainsKey($port)) { $flows[$port].Stage = 3 }
        }
        return $sample
    }
    function Read-RetirementPhone {
        Assert-RetirementTime
        $raw = DeviceState $Guard
        Assert-RetirementTime
        $lines = $raw -split "`n"
        $display = Get-MiraxDisplay $raw
        if ($lines[0] -cne [string]$AppPid -or $display -cnotmatch '^0\s' -or
            $display -cnotmatch '(?m)^[ \t]*mCurrentFocus=Window\{[0-9a-f]+ u0 me\.trinitrix\.mirax/(?:me\.trinitrix\.mirax)?\.(MainActivity|ui\.home\.MainActivity|ui\.projection\.PictureActivity)\}$') {
            throw 'Retirement: phone ownership changed'
        }
        $main = $Matches[1] -clike '*MainActivity'
        $groups = @($lines -cmatch '^mWifiP2pInfo ')
        $states = @($lines -cmatch '^curState=')
        $nullGroups = @($lines -cmatch '^mGroup null')
        $stage = if ($groups.Count -eq 1 -and $states.Count -eq 1) {
            if ($groups[0] -ceq 'mWifiP2pInfo groupFormed: false isGroupOwner: false groupOwnerIpAddress: none' -and
                $states[0] -ceq 'curState=InactiveState' -and $nullGroups.Count -eq 1 -and $nullGroups[0] -ceq 'mGroup null') { 2 }
            elseif ($groups[0] -ceq "mWifiP2pInfo groupFormed: true isGroupOwner: false groupOwnerIpAddress: $origin" -and
                !$nullGroups.Count -and $states[0] -cin 'curState=GroupCreatedState','curState=OngoingGroupRemovalState') {
                [int]($states[0] -ceq 'curState=OngoingGroupRemovalState')
            }
        }
        if ($null -eq $stage) { throw 'Retirement: group changed or is unclear' }
        if ($stage -lt $previous.Group) { throw 'Retirement: group returned' }
        $previous.Group = $stage
        $addresses = [regex]::Matches($raw, $routePattern)
        if ($addresses.Count -and ($addresses.Count -ne 1 -or $addresses[0].Value -cne $routes[0].Value -or $previous.RouteGone)) {
            throw 'Retirement: group route changed or returned'
        }
        if (!$addresses.Count) { $previous.RouteGone = $true }
        if (!$main -and $previous.Main) { throw 'Retirement: projection foreground returned' }
        $previous.Main = $main
        return $main -and $stage -eq 2 -and $previous.RouteGone
    }
    function Read-RetirementTopology($Step) {
        Assert-RetirementTime
        $lines = @(Topology $Step $Guard)
        Assert-RetirementTime
        $current = Get-MiraxRetirementTopology $lines $Screen
        if ($current.Wired -cne $Assigned.Wired -or $current.Layout -cne $Assigned.Layout -or
            ($current.Path -and $current.Path -cne $Assigned.Path)) {
            throw 'Retirement: topology changed'
        }
        if ($current.Path -and $previous.PathGone) { throw 'Retirement: topology returned' }
        $previous.PathGone = !$current.Path
        return $lines
    }
    $observationFailure = $null
    try {
        for ($n = 1; ; $n++) {
            $null = Read-RetirementLink "settle-link-$n"
            $idle = Read-RetirementPhone
            $null = Read-RetirementTopology "settle-topology-$n"
            if ($idle -and $previous.PathGone -and !@($flows.Values | Where-Object Stage -lt 2).Count) { break }
            Start-Sleep -Milliseconds ([Math]::Min(400, (Get-MiraxInputWait $Guard)))
        }
        $first = Read-RetirementLink settle-after-action
        $final = @(Read-RetirementTopology settle-final)
        $second = Read-RetirementLink settle-pre-cleanup
        if (!(Read-RetirementPhone)) { throw 'Retirement: phone did not stay idle' }
    } catch {
        $observationFailure = $_.Exception
        throw
    } finally {
        try { Stop-MiraxInputObserver $Guard }
        catch {
            if (!$observationFailure) { throw }
            throw [AggregateException]::new('Retirement: observation and observer reap failed.', [Exception[]]@($observationFailure, $_.Exception))
        }
    }
    Assert-RetirementTime
    if ($Guard.Observer) { throw 'Retirement: observer reap unconfirmed' }
    return @{AfterAction=$first;PreCleanup=$second;Topology=$final}
}
