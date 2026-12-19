# Offline host reset controls. Uses pure states, mock callbacks and temp ledgers only.
Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$PSStyle.OutputRendering = 'PlainText'
. "$PSScriptRoot/HostReset.ps1"

$script:checks = 0
function Assert-True([bool]$Condition, [string]$Message) {
    if (-not $Condition) { throw $Message }
    $script:checks++
}

function New-ResetState {
    param(
        [string]$HostName = 'MIRAX-HOST',
        [bool]$WindowsHost = $true,
        [bool]$UserInteractive = $true,
        [int]$SessionId = 1,
        [int]$ActiveConsoleSessionId = 1,
        [int]$LogonUiCount = 0,
        [bool]$TopologyActive = $false
    )
    return [pscustomobject]@{
        Host = $HostName
        IsWindows = $WindowsHost
        UserInteractive = $UserInteractive
        SessionId = $SessionId
        ActiveConsoleSessionId = $ActiveConsoleSessionId
        LogonUiCount = $LogonUiCount
        Settings = @()
        ControlCenter = [long[]]@()
        Pattern = [long[]]@()
        TopologyActive = $TopologyActive
    }
}

function New-ResetPlanState {
    $state = New-ResetState
    $state.Settings = @(
        [pscustomobject]@{ Id = 41; SessionId = 1; Path = 'C:\Windows\ImmersiveControlPanel\SystemSettings.exe' },
        [pscustomobject]@{ Id = 99; SessionId = 2; Path = 'C:\Windows\ImmersiveControlPanel\SystemSettings.exe' },
        [pscustomobject]@{ Id = 42; SessionId = 1; Path = 'C:\Windows\ImmersiveControlPanel\SystemSettings.exe' }
    )
    $state.ControlCenter = [long[]]@(513, 514)
    $state.Pattern = [long[]]@(769)
    $state.TopologyActive = $false
    return $state
}

function Read-JsonlRows([string]$Path) {
    $rows = [Collections.Generic.List[object]]::new()
    $lines = @(Get-Content -LiteralPath $Path)
    foreach ($line in $lines) {
        if ([string]::IsNullOrWhiteSpace($line)) { throw "Blank JSONL line in $Path" }
        try {
            $rows.Add(($line | ConvertFrom-Json -DateKind String))
        } catch {
            throw "Invalid JSONL line in ${Path}: $($_.Exception.Message)"
        }
    }
    return $rows.ToArray()
}

function Assert-LedgerRowShape($Row) {
    Assert-True ((@($Row.PSObject.Properties.Name) -join ',') -ceq 'utc,action,target,outcome,detail') 'Ledger row must contain utc,action,target,outcome,detail.'
    $parsedUtc = [DateTimeOffset]::MinValue
    Assert-True ([DateTimeOffset]::TryParse([string]$Row.utc, [ref]$parsedUtc) -and
        $parsedUtc -gt [DateTimeOffset]::UtcNow.AddMinutes(-5)) 'Ledger utc must be a recent ISO timestamp.'
}

$expectedKinds = 'StopSystemSettings,StopSystemSettings,CloseControlCenterWindow,CloseControlCenterWindow,ClosePatternWindow'
$expectedTargets = '41,42,513,514,769'

$clean = New-ResetState
$cleanPlan = @(Get-MiraxHostResetPlan -State $clean -SourceHost 'mirax-host' -SessionId 1)
Assert-True ($cleanPlan.Count -eq 0) 'Clean host reset plan must be empty.'

$planState = New-ResetPlanState
$plan = @(Get-MiraxHostResetPlan -State $planState -SourceHost 'MIRAX-HOST' -SessionId 1)
Assert-True ((($plan | ForEach-Object { $_.Kind }) -join ',') -ceq $expectedKinds) 'Reset plan order must be settings, control center, pattern.'
Assert-True ((@($plan | ForEach-Object { [string]$_.Target }) -join ',') -ceq $expectedTargets) 'Reset plan targets must be ordered and filtered to the assigned session.'
Assert-True ($plan[0].Target -is [int] -and $plan[2].Target -is [long] -and $plan[4].Target -is [long]) 'Plan targets must preserve process IDs and handles.'
Assert-True (@($plan | Where-Object { $_.Target -eq 99 }).Count -eq 0) 'Foreign-session SystemSettings must be ignored.'

$temp = [IO.Directory]::CreateTempSubdirectory('mirax-host-reset-')
try {
    $invokeState = New-ResetPlanState
    $calls = [Collections.Generic.List[string]]::new()
    $ledger = Join-Path $temp.FullName 'invoke/nested/ledger.jsonl'
    Assert-True (-not (Test-Path -LiteralPath (Split-Path -Path $ledger -Parent))) 'Ledger directory must start absent.'
    $summary = Invoke-MiraxHostReset -SourceHost 'mirax-host' -LedgerPath $ledger -SessionId 1 -GetState { $invokeState } `
        -StopProcess {
            param($target)
            if ($target -isnot [int]) { throw "Unexpected process target: $target" }
            $calls.Add("stop:$target")
            $invokeState.Settings = @($invokeState.Settings | Where-Object { $_.Id -ne $target })
        } -CloseWindow {
            param($target)
            if ($target -isnot [long]) { throw "Unexpected handle target: $target" }
            $calls.Add("close:$target")
            $invokeState.ControlCenter = [long[]]@($invokeState.ControlCenter | Where-Object { $_ -ne $target })
            $invokeState.Pattern = [long[]]@($invokeState.Pattern | Where-Object { $_ -ne $target })
        } -RestoreTopology {
            param($target)
            $calls.Add("restore:$target")
            $invokeState.TopologyActive = $false
        }
    Assert-True (($calls -join ',') -ceq 'stop:41,stop:42,close:513,close:514,close:769') 'Callbacks must follow the ordered reset plan.'
    Assert-True ($summary.Host -ceq 'mirax-host' -and $summary.SessionId -eq 1) 'Summary must identify the reset host and session.'
    Assert-True ((@($summary.Actions | ForEach-Object { $_.Kind }) -join ',') -ceq $expectedKinds) 'Summary must list executed actions in plan order.'
    Assert-True ((@($summary.Actions | ForEach-Object { [string]$_.Target }) -join ',') -ceq $expectedTargets) 'Summary must list executed action targets.'
    Assert-True ($null -ne $summary.FinalState -and
        @($summary.FinalState.Settings | Where-Object { $_.SessionId -eq 1 }).Count -eq 0 -and
        @($summary.FinalState.ControlCenter).Count -eq 0 -and @($summary.FinalState.Pattern).Count -eq 0 -and
        -not $summary.FinalState.TopologyActive) 'Summary FinalState must expose the verified post-reset state.'
    Assert-True ($summary.Residual -is [object[]] -and $summary.Residual.Count -eq 0) 'Clean summary must have an empty Residual list.'
    Assert-True (Test-Path -LiteralPath $ledger -PathType Leaf) 'Invoke must create the ledger directory and JSONL file.'
    $rows = @(Read-JsonlRows $ledger)
    Assert-True ($rows.Count -eq 6) 'Ledger must contain one row per action plus the final state row.'
    Assert-True ((($rows[0..4] | ForEach-Object { $_.action }) -join ',') -ceq $expectedKinds) 'Ledger actions must follow plan order.'
    Assert-True (((@($rows[0..4] | ForEach-Object { [string]$_.target })) -join ',') -ceq $expectedTargets) 'Ledger targets must match actions.'
    foreach ($row in $rows[0..4]) {
        Assert-LedgerRowShape $row
        Assert-True ($row.outcome -ceq 'Succeeded' -and $row.detail -ceq '') 'Successful ledger rows must record Succeeded with empty detail.'
    }
    Assert-LedgerRowShape $rows[5]
    Assert-True ($rows[5].action -ceq 'FinalState' -and $null -eq $rows[5].target -and
        $rows[5].outcome -ceq 'Clean' -and $rows[5].detail -ceq '') 'Final ledger row must record a clean FinalState.'

    $refusalCases = @(
        @{ Name = 'wrong host'; Pattern = '^Host '; Change = { param($state) $state.Host = 'OTHER-HOST' } },
        @{ Name = 'inactive console'; Pattern = '^ActiveConsoleSessionId '; Change = { param($state) $state.ActiveConsoleSessionId = 2 } },
        @{ Name = 'LogonUI'; Pattern = '^LogonUiCount '; Change = { param($state) $state.LogonUiCount = 1 } },
        @{ Name = 'noninteractive'; Pattern = '^UserInteractive '; Change = { param($state) $state.UserInteractive = $false } },
        @{ Name = 'non-Windows'; Pattern = '^IsWindows '; Change = { param($state) $state.IsWindows = $false } }
    )
    $index = 0
    foreach ($refusal in $refusalCases) {
        $index++
        $state = New-ResetState
        & $refusal.Change $state
        $refusalCalls = [Collections.Generic.List[string]]::new()
        $refusalLedger = Join-Path $temp.FullName "refusals/$index.jsonl"
        $caught = $null
        try {
            $null = Invoke-MiraxHostReset -SourceHost 'MIRAX-HOST' -LedgerPath $refusalLedger -SessionId 1 `
                -GetState { $state } `
                -StopProcess { param($target) $refusalCalls.Add("stop:$target") } `
                -CloseWindow { param($target) $refusalCalls.Add("close:$target") } `
                -RestoreTopology { param($target) $refusalCalls.Add("restore:$target") }
        } catch {
            $caught = $_
        }
        Assert-True ($null -ne $caught) "Reset must refuse $($refusal.Name)."
        $message = $caught.Exception.Message
        $prefix = 'Host reset refused: '
        Assert-True ($message.StartsWith($prefix, [StringComparison]::Ordinal)) "Refusal message must use the stable prefix: $($refusal.Name)."
        $detail = $message.Substring($prefix.Length)
        Assert-True ($detail -cmatch $refusal.Pattern) "Unexpected refusal detail for $($refusal.Name): $detail"
        Assert-True ($refusalCalls.Count -eq 0) "Refused reset must not invoke callbacks: $($refusal.Name)."
        Assert-True (Test-Path -LiteralPath $refusalLedger -PathType Leaf) "Refusal must write a ledger: $($refusal.Name)."
        $refusalRows = @(Read-JsonlRows $refusalLedger)
        Assert-True ($refusalRows.Count -eq 1) "Refusal ledger must contain one row: $($refusal.Name)."
        $refusalRow = $refusalRows[0]
        Assert-LedgerRowShape $refusalRow
        Assert-True ($refusalRow.action -ceq 'Guard' -and $refusalRow.outcome -ceq 'Refused' -and
            $refusalRow.detail -ceq $message) "Refusal ledger must preserve action, outcome and detail: $($refusal.Name)."
    }

    $topologyState = New-ResetPlanState
    $topologyState.TopologyActive = $true
    $topologyPlan = @(Get-MiraxHostResetPlan -State $topologyState -SourceHost 'MIRAX-HOST' -SessionId 1)
    Assert-True ($topologyPlan.Count -eq 6 -and $topologyPlan[5].Kind -ceq 'RestoreTopology' -and
        $null -eq $topologyPlan[5].Target) 'Active topology must append one RestoreTopology action.'
    $topologyCalls = [Collections.Generic.List[string]]::new()
    $topologyLedger = Join-Path $temp.FullName 'topology/restored.jsonl'
    $topologySummary = Invoke-MiraxHostReset -SourceHost 'MIRAX-HOST' -LedgerPath $topologyLedger -SessionId 1 -GetState { $topologyState } `
        -StopProcess {
            param($target)
            $topologyCalls.Add("stop:$target")
            $topologyState.Settings = @($topologyState.Settings | Where-Object { $_.Id -ne $target })
        } `
        -CloseWindow {
            param($target)
            $topologyCalls.Add("close:$target")
            $topologyState.ControlCenter = [long[]]@($topologyState.ControlCenter | Where-Object { $_ -ne $target })
            $topologyState.Pattern = [long[]]@($topologyState.Pattern | Where-Object { $_ -ne $target })
        } `
        -RestoreTopology {
            param($target)
            if ($null -ne $target) { throw "Unexpected topology target: $target" }
            $topologyCalls.Add('restore:')
            $topologyState.TopologyActive = $false
        }
    Assert-True (($topologyCalls -join ',') -ceq 'stop:41,stop:42,close:513,close:514,close:769,restore:') 'Topology restore must run last.'
    Assert-True ($topologySummary.Residual.Count -eq 0 -and $null -ne $topologySummary.FinalState -and
        -not $topologySummary.FinalState.TopologyActive) 'Topology restore summary must verify a clean final state.'
    $topologyRows = @(Read-JsonlRows $topologyLedger)
    Assert-True ($topologyRows.Count -eq 7 -and $topologyRows[5].action -ceq 'RestoreTopology' -and
        $topologyRows[5].outcome -ceq 'Succeeded' -and $null -eq $topologyRows[5].target) 'Topology ledger must record the restore.'
    Assert-LedgerRowShape $topologyRows[6]
    Assert-True ($topologyRows[6].action -ceq 'FinalState' -and $null -eq $topologyRows[6].target -and
        $topologyRows[6].outcome -ceq 'Clean' -and $topologyRows[6].detail -ceq '') 'Topology ledger must end with a clean FinalState row.'

    $residualState = New-ResetPlanState
    $residualCalls = [Collections.Generic.List[string]]::new()
    $residualLedger = Join-Path $temp.FullName 'residual/left.jsonl'
    $residualCaught = $null
    try {
        $null = Invoke-MiraxHostReset -SourceHost 'MIRAX-HOST' -LedgerPath $residualLedger -SessionId 1 -GetState { $residualState } `
            -StopProcess { param($target) $residualCalls.Add("stop:$target") } `
            -CloseWindow { param($target) $residualCalls.Add("close:$target") } `
            -RestoreTopology { param($target) $residualCalls.Add("restore:$target") }
    } catch {
        $residualCaught = $_
    }
    $residualDetail = 'StopSystemSettings:41,StopSystemSettings:42,CloseControlCenterWindow:513,CloseControlCenterWindow:514,ClosePatternWindow:769'
    Assert-True ($null -ne $residualCaught) 'Residual state must fail reset verification.'
    Assert-True ($residualCaught.Exception.Message -ceq "Host reset left residual state: $residualDetail") 'Residual failure must use the stable message.'
    Assert-True (($residualCalls -join ',') -ceq 'stop:41,stop:42,close:513,close:514,close:769') 'Residual callbacks must still have run.'
    $residualRows = @(Read-JsonlRows $residualLedger)
    Assert-True ($residualRows.Count -eq 6) 'Residual ledger must contain action rows plus one FinalState row.'
    Assert-LedgerRowShape $residualRows[5]
    Assert-True ($residualRows[5].action -ceq 'FinalState' -and $null -eq $residualRows[5].target -and
        $residualRows[5].outcome -ceq 'Residual' -and $residualRows[5].detail -ceq $residualDetail) 'Residual ledger must record the remaining plan.'

    $unverifiedState = New-ResetPlanState
    $unverifiedReads = @{ Count = 0 }
    $unverifiedLedger = Join-Path $temp.FullName 'residual/unverified.jsonl'
    $unverifiedCaught = $null
    try {
        $null = Invoke-MiraxHostReset -SourceHost 'MIRAX-HOST' -LedgerPath $unverifiedLedger -SessionId 1 -GetState {
            $unverifiedReads.Count++
            if ($unverifiedReads.Count -gt 1) { throw 'Final state read failed.' }
            $unverifiedState
        } -StopProcess { param($target) $null = $target } `
            -CloseWindow { param($target) $null = $target } `
            -RestoreTopology { param($target) $null = $target }
    } catch {
        $unverifiedCaught = $_
    }
    Assert-True ($null -ne $unverifiedCaught -and
        $unverifiedCaught.Exception.Message -ceq 'Host reset verification failed: Final state read failed.') 'Unreadable final state must fail verification with the stable prefix.'
    $unverifiedRows = @(Read-JsonlRows $unverifiedLedger)
    Assert-True ($unverifiedRows.Count -eq 6) 'Unverified ledger must contain action rows plus one FinalState row.'
    Assert-LedgerRowShape $unverifiedRows[5]
    Assert-True ($unverifiedRows[5].action -ceq 'FinalState' -and $null -eq $unverifiedRows[5].target -and
        $unverifiedRows[5].outcome -ceq 'Unverified' -and $unverifiedRows[5].detail -ceq 'Final state read failed.') 'Unverified ledger must record the verification error.'

    $blockedState = New-ResetPlanState
    $blockedState.TopologyActive = $true
    $blockedCalls = [Collections.Generic.List[string]]::new()
    $blockedLedger = Join-Path $temp.FullName 'topology/refused.jsonl'
    $blocked = $null
    try {
        $null = Invoke-MiraxHostReset -SourceHost 'MIRAX-HOST' -LedgerPath $blockedLedger -SessionId 1 -GetState { $blockedState } `
            -StopProcess { param($target) $blockedCalls.Add("stop:$target") } `
            -CloseWindow { param($target) $blockedCalls.Add("close:$target") }
    } catch {
        $blocked = $_
    }
    Assert-True ($null -ne $blocked) 'Active topology without a restorer must fail closed.'
    $expectedBlocked = 'Host reset refused: active topology restore is unavailable'
    Assert-True ($blocked.Exception.Message -ceq $expectedBlocked) 'Missing topology restorer must use the stable refusal message.'
    Assert-True ($blockedCalls.Count -eq 0) 'Missing topology restorer must run no earlier action.'
    Assert-True (Test-Path -LiteralPath $blockedLedger -PathType Leaf) 'Missing topology restorer must record a refusal ledger.'
    $blockedRows = @(Read-JsonlRows $blockedLedger)
    Assert-True ($blockedRows.Count -eq 1) 'Topology refusal ledger must contain one row.'
    Assert-LedgerRowShape $blockedRows[0]
    Assert-True ($blockedRows[0].action -ceq 'RestoreTopology' -and $blockedRows[0].outcome -ceq 'Refused' -and
        $blockedRows[0].detail -ceq $expectedBlocked -and $null -eq $blockedRows[0].target) 'Topology refusal ledger must preserve the refusal.'
} finally {
    $temp.Delete($true)
}

"Host reset: $script:checks checks passed"
