$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
. "$PSScriptRoot/Retained.ps1"
. "$PSScriptRoot/PointerMarker.ps1"

$nonce = '2c59320e60b94716921deaa57e256fc6'
$eventId = '9f2a4bd3e701482982650fbc6ca50f18'
$expected = '21138537ff33099b'
$marker = Get-MiraxInputMarker $nonce $eventId @()
if ($marker -isnot [string] -or $marker -cne $expected) {
    throw "Fixed input marker: expected '$expected', got '$marker'."
}
$ordinaryTags = @(foreach ($tick in 1..60) { Get-MiraxMarker $nonce $tick })
if ($ordinaryTags -ccontains $marker) { throw 'The fixed marker overlaps an ordinary tick.' }
if ((Get-MiraxInputMarker $nonce $eventId @('0123456789abcdef')) -cne $expected) {
    throw 'An unrelated prior tag changed the marker.'
}

function Assert-MarkerRejected([scriptblock]$Action, [string]$Message) {
    try { $null = & $Action }
    catch { if ($_.Exception.Message -ceq $Message) { return }; throw }
    throw "Expected rejection: $Message"
}

foreach ($bad in @($null, '', $eventId.ToUpperInvariant(), "$eventId`n", ('g' * 32),
        $eventId.Substring(1), "$([char]0xff11)$($eventId.Substring(1))",
        [bigint]::Parse('12345678901234567890123456789012'))) {
    Assert-MarkerRejected { Get-MiraxInputMarker $bad $eventId @() } 'Input marker: invalid nonce.'
    Assert-MarkerRejected { Get-MiraxInputMarker $nonce $bad @() } 'Input marker: invalid event ID.'
}
Assert-MarkerRejected { Get-MiraxInputMarker $nonce $nonce @() } 'Input marker: invalid event ID.'
Assert-MarkerRejected { Get-MiraxInputMarker $nonce $eventId } 'Input marker: expected a prior tag collection.'
Assert-MarkerRejected { Get-MiraxInputMarker $nonce $eventId $null } 'Input marker: expected a prior tag collection.'
foreach ($badTag in @($null, $expected.ToUpperInvariant(), "$expected`n", $expected.Substring(1), 1234567890123456L)) {
    Assert-MarkerRejected { Get-MiraxInputMarker $nonce $eventId @('0123456789abcdef', $badTag) } 'Input marker: invalid prior tag.'
}
Assert-MarkerRejected { Get-MiraxInputMarker $nonce $eventId @('0123456789abcdef', $expected) } 'Input marker: prior tag collision.'

& {
    function Get-MiraxMarker($RunNonce, $Tick) {
        if ($Tick -eq 60) { return $script:expected }
        $script:ordinaryTags[$Tick - 1]
    }
    Assert-MarkerRejected { Get-MiraxInputMarker $nonce $eventId @() } 'Input marker: ordinary tick collision.'
}
'Offline input marker assertions passed.'
