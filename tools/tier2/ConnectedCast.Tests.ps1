param([string] $WindowsCastPath = "$PSScriptRoot/WindowsCast.ps1")

$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
. "$PSScriptRoot/ConnectedCast.ps1"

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
