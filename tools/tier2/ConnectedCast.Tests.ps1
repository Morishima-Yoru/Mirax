param([string] $WindowsCastPath = "$PSScriptRoot/WindowsCast.ps1")

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
. "$PSScriptRoot/ConnectedCast.ps1"
. "$PSScriptRoot/Retained.ps1"

function Assert-Fixture($Condition, [string] $Message) {
    if (-not $Condition) { throw $Message }
}

function Assert-Rejected([scriptblock] $Probe, [string] $Reason) {
    try { $null = & $Probe } catch {
        if ($_.Exception.Message.StartsWith($Reason, [StringComparison]::Ordinal)) { return }
        throw
    }
    throw "Expected rejection: $Reason"
}

# Model the retained zh-TW control names without touching UI Automation.
$clone = [pscustomobject] @{ Name = '同步顯示'; RuntimeId = 'fixture-clone'; Enabled = $true }
$extend = [pscustomobject] @{ Name = '延伸'; RuntimeId = 'fixture-extend'; Enabled = $true }
$second = [pscustomobject] @{ Name = '僅第二個螢幕'; RuntimeId = 'fixture-second'; Enabled = $true }
$disconnect = [pscustomobject] @{ Name = '中斷連線'; RuntimeId = 'fixture-disconnect'; Enabled = $true }
$disabledExtend = [pscustomobject] @{ Name = '延伸'; RuntimeId = 'fixture-disabled'; Enabled = $false }

function Resolve-Fixture([string] $Action = 'Extend', [string] $Label = '已連線到 Fixture Sink',
    [string[]] $Selection = @($clone.RuntimeId), [object[]] $Modes = @($clone, $extend, $second),
    [object[]] $Buttons = @($disconnect)) {
    Resolve-MiraxConnectedCastAction -Action $Action -TargetName 'Fixture Sink' -ConnectedLabel $Label `
        -Selection $Selection -Modes $Modes -DisconnectButtons $Buttons
}

$plan = Resolve-Fixture
Assert-Fixture ($plan.Status -eq 'Ready' -and $plan.Mode -eq $clone -and $plan.Control -eq $extend) 'Extend must bind the exact Extend row from clone.'
$plan = Resolve-Fixture -Selection @($extend.RuntimeId)
Assert-Fixture ($plan.Status -eq 'AlreadyExtended' -and $null -eq $plan.Control) 'An already extended desktop must be left alone.'
$plan = Resolve-Fixture -Action Inspect -Selection @($second.RuntimeId)
Assert-Fixture ($plan.Status -eq 'Inspected' -and $plan.Mode -eq $second -and $null -eq $plan.Control) 'Inspect must report one selected row without input.'
$plan = Resolve-Fixture -Action Disconnect -Selection @($second.RuntimeId)
Assert-Fixture ($plan.Status -eq 'Ready' -and $plan.Control -eq $disconnect) 'Disconnect must bind the exact button without changing mode.'

Assert-Rejected { Resolve-Fixture -Label '已連線到 fixture Sink' } 'The connected Cast target does not match'
Assert-Rejected { Resolve-Fixture -Label '已連線到 Fixture Sink ' } 'The connected Cast target does not match'
Assert-Rejected { Resolve-Fixture -Selection @() } 'The Cast mode selection is not unique'
Assert-Rejected { Resolve-Fixture -Selection @($clone.RuntimeId, $second.RuntimeId) } 'The Cast mode selection is not unique'
Assert-Rejected { Resolve-Fixture -Selection @('fixture-not-visible') } 'The selected Cast mode is not a unique visible row'
Assert-Rejected { Resolve-Fixture -Selection @($second.RuntimeId) } 'Extend requires the selected mode'
Assert-Rejected { Resolve-Fixture -Modes @($clone, $disabledExtend) } 'No unique enabled visible'
Assert-Rejected { Resolve-Fixture -Modes @($clone, $extend, $disabledExtend) } 'No unique enabled visible'
Assert-Rejected { Resolve-Fixture -Action Disconnect -Buttons @() } 'No unique enabled visible'
Assert-Rejected { Resolve-Fixture -Action Disconnect -Buttons @($disconnect, $disconnect) } 'No unique enabled visible'
Write-Host 'PASS: 14 offline connected Cast decisions'

$booking = @{ Host = 'fixture-host'; Serial = 'fixture-serial'; SinkName = 'Fixture Sink' }
$native = @{ Handle = [IntPtr] 10; Site = [IntPtr] 20; OwnerId = 30 }
$owner = @{ Path = 'C:/Windows/System32/ShellHost.exe'; StartUtc = [datetime]::UnixEpoch }
$connection = [pscustomobject] @{
    Action = 'Inspect'; Status = 'Inspected'; Host = $booking.Host; Serial = $booking.Serial
    TargetName = $booking.SinkName; ConnectedDeviceName = '已連線到 Fixture Sink'; SessionId = 3
    ControlCenterHandle = $native.Handle.ToInt64(); InputSiteHandle = $native.Site.ToInt64()
    OwnerId = $native.OwnerId; OwnerPath = $owner.Path; OwnerStartUtc = $owner.StartUtc
}
Assert-MiraxIdlePickerBinding $booking $connection 3
Assert-MiraxIdlePickerBinding $booking $connection 3 $native $owner
foreach ($change in @{ Action = 'Disconnect'; Status = 'Dispatched'; Host = 'other-host'; Serial = 'other-serial'
        TargetName = 'fixture Sink'; ConnectedDeviceName = '已連線到 Other Sink'; SessionId = 4 }.GetEnumerator()) {
    $wrong = $connection.PSObject.Copy()
    $wrong.($change.Key) = $change.Value
    Assert-Rejected { Assert-MiraxIdlePickerBinding $booking $wrong 3 $native $owner } 'The Cast inspection is not bound'
}
foreach ($change in @{ ControlCenterHandle = [long] 11; InputSiteHandle = [long] 21; OwnerId = 31
        OwnerPath = 'C:/Other/ShellHost.exe'; OwnerStartUtc = $owner.StartUtc.AddSeconds(1) }.GetEnumerator()) {
    $wrong = $connection.PSObject.Copy()
    $wrong.($change.Key) = $change.Value
    Assert-Rejected { Assert-MiraxIdlePickerBinding $booking $wrong 3 $native $owner } 'The foreground Cast pane does not match'
}
Write-Host 'PASS: 14 offline idle picker binding decisions'

# Exercise the final pre-dispatch block without loading the native shortcut.
& {
    $body = (Get-Command Close-MiraxIdlePicker).ScriptBlock.ToString()
    $end = $body.IndexOf('[MiraxCastShortcut]::Open()', [StringComparison]::Ordinal)
    $begin = $body.LastIndexOf('Assert-MiraxCastBookingCurrent $booking', $end, [StringComparison]::Ordinal)
    $dispatch = [scriptblock]::Create($body.Substring($begin, $end - $begin) + '$result.Sent++')
    function Assert-MiraxCastBookingCurrent {
        if ($delay -eq 'monotonic') { $RetirementGuard.Clock.ElapsedMilliseconds = 32000L }
        if ($delay -eq 'utc') { $RetirementGuard.EndUtc = [DateTimeOffset]::UtcNow.AddSeconds(45) }
    }
    foreach ($delay in 'monotonic','utc','none') {
        $result = @{Sent=0;DispatchBeginUtc=$null}
        $RetirementGuard = @{Clock=@{ElapsedMilliseconds=0L};EndUtc=[DateTimeOffset]::UtcNow.AddSeconds(77);
            BudgetMs=77000L;Restoring=$false;RetirementObservation=$true}
        if ($delay -eq 'none') { & $dispatch }
        else { Assert-Rejected $dispatch 'Retirement: no picker time' }
        Assert-Fixture ($result.Sent -eq [int]($delay -eq 'none')) 'Expired picker shortcut dispatched.'
    }
}
Write-Host 'PASS: delayed idle picker dispatch checks both clocks before Win+K'

$consentBooking = $booking + @{ Start = [DateTimeOffset]::UnixEpoch; End = [DateTimeOffset]::UnixEpoch.AddMinutes(1) }
$consentInspection = & {
    $inspection = $connection.PSObject.Copy()
    $inspection | Add-Member -NotePropertyMembers @{
        PageRuntimeId = 'fixture-page'; ConnectedRuntimeId = 'fixture-label'; ModeListRuntimeId = 'fixture-list'
        SelectedMode = '延伸'; SelectedModeRuntimeId = $extend.RuntimeId
        UibcRuntimeId = 'fixture-uibc'; UibcToggleState = 'Off'
        DispatchBeginUtc = $null; DispatchReturnUtc = $null
    }
    Register-MiraxConnectedCastInspection $consentBooking $inspection
    return $inspection
}
$copy = $consentInspection.PSObject.Copy()
$transported = [System.Management.Automation.PSSerializer]::Deserialize([System.Management.Automation.PSSerializer]::Serialize($consentInspection))
Assert-Rejected { Get-MiraxOriginalCastInspection $consentBooking $null 3 } 'Cast consent requires the original in-process Inspect'
Assert-Rejected { Get-MiraxOriginalCastInspection $consentBooking $copy 3 } 'Cast consent requires the original in-process Inspect'
Assert-Rejected { Get-MiraxOriginalCastInspection $consentBooking $transported 3 } 'Cast consent requires the original in-process Inspect'
$otherBooking = $consentBooking.Clone()
$otherBooking.End = $otherBooking.End.AddSeconds(1)
Assert-Rejected { Get-MiraxOriginalCastInspection $otherBooking $consentInspection 3 } 'Cast consent requires the original in-process Inspect'
$consentInspection.UibcToggleState = 'On'
Assert-Fixture ((Get-MiraxOriginalCastInspection $consentBooking $consentInspection 3).UibcToggleState -ceq 'Off') 'Changing the caller object must not rewrite the original observations.'
$consentInspection.UibcToggleState = 'Off'

$fixtureBudget = @{ Lost = $false; Restoring = $false; Failure = $null; Clock = @{ ElapsedMilliseconds = 0 }
    EndUtc = [DateTimeOffset]::UtcNow.AddMinutes(5); BudgetMs = 60000 }

function Invoke-FixtureConsent([string] $FixtureAction, [string[]] $States, [hashtable] $Change = @{},
    [int] $ChangeAt = 1, [int] $RejectLinkAt = 0, [switch] $ThrowToggle, [switch] $ThrowHook,
    [hashtable] $Guard = $fixtureBudget.Clone(), [switch] $TimeOut) {
    $script:consentEvents = [Collections.Generic.List[string]]::new()
    $cursor = @{ Read = 0; Link = 0 }
    $fixtureToggle = [pscustomobject] @{ Fail = [bool] $ThrowToggle }
    $fixtureToggle | Add-Member -MemberType ScriptMethod -Name Toggle -Value {
        $script:consentEvents.Add('toggle')
        if ($this.Fail) { throw 'fixture-private-toggle-error' }
    }
    function Assert-MiraxCastBookingCurrent($FixtureBooking) {
        Assert-Fixture ([object]::ReferenceEquals($FixtureBooking, $consentBooking)) 'The consent guard must receive the original booking.'
    }
    function Get-FixtureConsentSnapshot {
        $snapshot = $consentInspection.PSObject.Copy()
        $snapshot.UibcToggleState = $States[$cursor.Read]
        $cursor.Read++
        if ($cursor.Read -eq $ChangeAt) {
            foreach ($entry in $Change.GetEnumerator()) { $snapshot.($entry.Key) = $entry.Value }
        }
        return $snapshot
    }
    function Invoke-MiraxInputRead($ReaderGuard, [string] $Tool, [string[]] $Arguments) {
        $script:consentEvents.Add('worker')
        Assert-Fixture ([object]::ReferenceEquals($ReaderGuard, $Guard) -and $Tool -ceq 'pwsh' -and
            ($Arguments[0..3] -join ' ') -ceq '-NoProfile -NonInteractive -STA -CommandWithArgs' -and
            $Arguments.Count -eq 11 -and $Arguments[8] -ceq $consentBooking.SinkName -and
            $Arguments[4] -cnotmatch 'Invoke-MiraxConnectedCast|\.Toggle\(') 'The worker must receive booking data, not dispatch authority.'
        if ($TimeOut) { throw [TimeoutException]::new('Input: pwsh observation timed out') }
        [System.Management.Automation.PSSerializer]::Serialize((Get-FixtureConsentSnapshot)) -split '\r?\n'
    }
    $original = Get-MiraxOriginalCastInspection $consentBooking $consentInspection 3
    Invoke-MiraxConnectedCastConsent -Action $FixtureAction -Booking $consentBooking -Inspection $original -InputBudget $Guard -ReadState {
        $script:consentEvents.Add('read')
        @{ Summary = Get-FixtureConsentSnapshot; Toggle = $fixtureToggle }
    } -CheckLink {
        Invoke-MiraxInputCheck $Guard {
            $script:consentEvents.Add('link')
            $cursor.Link++
            if ($cursor.Link -eq $RejectLinkAt) { throw 'Fixture link lost' }
        }
    } -OnDispatch {
        $script:consentEvents.Add('hook')
        if ($ThrowHook) { throw 'fixture-private-hook-error' }
        'discard this output'
    }
}

$result = Invoke-FixtureConsent InputOff @('Off', 'Off')
Assert-Fixture ($result.Status -ceq 'AlreadySet' -and $result.UibcToggleState -ceq 'Off' -and
    $result.ObservedUibcState -ceq 'Off' -and $null -eq $result.DispatchBeginUtc -and $null -eq $result.DispatchReturnUtc -and
    ($script:consentEvents -join ',') -ceq 'read,link,read') 'No-op still rebinds and never calls the hook or Toggle.'
foreach ($action in 'InputOn', 'InputOff') {
    $states = if ($action -ceq 'InputOn') { 'Off', 'Off', 'On' } else { 'On', 'On', 'Off' }
    $result = Invoke-FixtureConsent $action $states
    $readback = if ($action -ceq 'InputOn') { 'worker' } else { 'read' }
    Assert-Fixture (($script:consentEvents -join ',') -ceq "read,link,read,hook,toggle,link,$readback") 'Only post-On readback may use the worker; both toggles belong to the original owner.'
    Assert-Fixture ($result.Action -ceq $action -and $result.Status -ceq 'Verified' -and
        $result.UibcToggleState -ceq $states[0] -and $result.ObservedUibcState -ceq $states[2] -and
        $null -ne $result.DispatchBeginUtc -and $null -ne $result.DispatchReturnUtc -and
        $result.DispatchReturnUtc -ge $result.DispatchBeginUtc) 'An equivalent typed observation must verify the dispatch.'
}

Assert-Rejected { Invoke-FixtureConsent InputOn @('On') } 'Cast consent changed since the original inspection'
Assert-Rejected { Invoke-FixtureConsent InputOff @('Indeterminate') } 'Cast consent state is not On or Off'
Assert-Rejected { Invoke-FixtureConsent InputOn @('Off') @{ SelectedMode = '同步顯示' } } 'Cast consent requires the original extended mode'
Assert-Rejected { Invoke-FixtureConsent InputOn @('Off') -RejectLinkAt 1 } 'Fixture link lost'
Assert-Rejected { Invoke-FixtureConsent InputOn @('Off', 'On') } 'Cast consent state changed before dispatch'
foreach ($change in @(@{ ControlCenterHandle = [long] 11 }, @{ InputSiteHandle = [long] 21 }, @{ OwnerId = 31 },
        @{ OwnerPath = 'C:/Other/ShellHost.exe' }, @{ OwnerStartUtc = $owner.StartUtc.AddSeconds(1) },
        @{ PageRuntimeId = 'other-page' }, @{ ConnectedDeviceName = '已連線到 Other Sink' }, @{ ConnectedRuntimeId = 'other-label' },
        @{ ModeListRuntimeId = 'other-list' }, @{ SelectedModeRuntimeId = 'other-selection' }, @{ UibcRuntimeId = 'other-checkbox' })) {
    Assert-Rejected { Invoke-FixtureConsent InputOn @('Off', 'Off') $change -ChangeAt 2 } 'The original Cast consent binding changed'
    Assert-Fixture (($script:consentEvents -join ',') -ceq 'read,link,read') 'Binding refusal must not call the hook or Toggle.'
}

foreach ($failure in @(@{ ThrowToggle = $true }, @{ ThrowHook = $true }, @{ RejectLinkAt = 2 }, @{ Change = @{ UibcRuntimeId = 'other-checkbox' }; ChangeAt = 3 }, @{})) {
    $diagnostic = & {
        Assert-Rejected { Invoke-FixtureConsent InputOn @('Off', 'Off', 'Off') @failure } 'Cast consent dispatch is unconfirmed'
    } 6>&1
    $line = [string] $diagnostic
    Assert-Fixture ($line.StartsWith('MiraxConnectedCastDispatch ', [StringComparison]::Ordinal) -and
        $line -cnotmatch 'fixture|ShellHost|RuntimeId|Handle|Owner|Serial|Host|Name') 'Ambiguous dispatch must emit only redacted evidence.'
    $receipt = $line.Substring('MiraxConnectedCastDispatch '.Length) | ConvertFrom-Json
    $attempts = if ($failure.ContainsKey('ThrowHook')) { 0 } else { 1 }
    Assert-Fixture ($receipt.Status -ceq 'DispatchUnconfirmed' -and $receipt.UibcToggleState -ceq 'Off' -and
        $receipt.DispatchBeginUtc -and $receipt.DispatchReturnUtc -and
        @($script:consentEvents | Where-Object { $_ -ceq 'hook' }).Count -eq 1 -and
        @($script:consentEvents | Where-Object { $_ -ceq 'toggle' }).Count -eq $attempts) 'An ambiguous attempt must keep times and never retry.'
}
$recovery = $fixtureBudget.Clone()
$recovery.BudgetMs = 45500
$diagnostic = & {
    Assert-Rejected { Invoke-FixtureConsent InputOn @('Off', 'Off') -Guard $recovery -TimeOut } 'Cast consent dispatch is unconfirmed'
} 6>&1
Assert-Fixture (($script:consentEvents -join ',') -ceq 'read,link,read,hook,toggle,link,worker' -and
    $recovery.Failure -ceq 'Input: pwsh observation timed out' -and -not $recovery.Lost -and
    [string]$diagnostic -clike 'MiraxConnectedCastDispatch *"Status":"DispatchUnconfirmed"*"DispatchBeginUtc":"*') 'A timeout must preserve the first failure and end the attempt without retry.'
$recovery.Restoring = $true
$replaced = $recovery.Clone()
Assert-Rejected { Invoke-FixtureConsent InputOff @('On') @{ InputSiteHandle = [long] 21 } -Guard $replaced } 'The original Cast consent binding changed'
Assert-Fixture (($script:consentEvents -join ',') -ceq 'read') 'An unavailable observation does not authorize Off on a replacement surface.'
$result = Invoke-FixtureConsent InputOff @('On', 'On', 'Off') -Guard $recovery
Assert-Fixture ($result.ObservedUibcState -ceq 'Off' -and
    ($script:consentEvents -join ',') -ceq 'read,link,read,hook,toggle,link,read' -and
    $recovery.Failure -ceq 'Input: pwsh observation timed out') 'Only the revalidated original owner may restore once after timeout.'

foreach ($change in @(@{ UibcRuntimeId = 'other-checkbox' }, @{ OwnerStartUtc = $owner.StartUtc.AddSeconds(1) })) {
    $mismatch = $fixtureBudget.Clone()
    $null = & {
        Assert-Rejected { Invoke-FixtureConsent InputOn @('Off', 'Off', 'On') $change -ChangeAt 3 -Guard $mismatch } 'Cast consent dispatch is unconfirmed'
    } 6>&1
    Assert-Fixture ($mismatch.Lost -and $mismatch.Failure.StartsWith('The original Cast consent binding changed') -and
        ($script:consentEvents -join ',') -ceq 'read,link,read,hook,toggle,link,worker') 'An attributable read of a different identity must bar further input.'
    $mismatch.Restoring = $true
    Assert-Rejected { Invoke-FixtureConsent InputOff @('On') -Guard $mismatch } 'Input: projection not verified'
    Assert-Fixture ($script:consentEvents.Count -eq 0) 'A contradictory observation must not attempt restoration.'
}
Write-Host 'PASS: offline consent provenance, bounded On readback, timeout recovery, identity refusals, and redaction'

# Compile only the existing native declaration; never dot-source or invoke the driver here.
$tokens = $parseErrors = $null
$ast = [System.Management.Automation.Language.Parser]::ParseFile($WindowsCastPath, [ref] $tokens, [ref] $parseErrors)
Assert-Fixture ($parseErrors.Count -eq 0) 'The committed WindowsCast.ps1 has parse errors.'
$native = @($ast.FindAll({
    param($node)
    $node -is [System.Management.Automation.Language.StringConstantExpressionAst] -and
        $node.Value.Contains('public static class MiraxCastWindows', [StringComparison]::Ordinal)
}, $true))
Assert-Fixture ($native.Count -eq 1) 'Expected one committed MiraxCastWindows declaration.'
Add-Type -TypeDefinition $native[0].Value
Write-Host 'PASS: script syntax and committed native declaration compile; no native calls'
