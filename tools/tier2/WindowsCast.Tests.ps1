# Tests for Cast dispatch and wait behavior. No Settings/UIA/ADB calls.
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot/WindowsCast.ps1"

$driver = (Get-Command Invoke-MiraxCastTarget).ScriptBlock
$waitDefinition = $driver.Ast.Find({
  param($node)
  $node -is [System.Management.Automation.Language.FunctionDefinitionAst] -and $node.Name -ceq 'Wait-MiraxCastState'
}, $true)
. ([scriptblock]::Create($waitDefinition.Extent.Text))

function Invoke-MiraxCastTarget { throw 'Live Cast is forbidden in the offline tests.' }
function Start-Sleep { throw 'Sleeping is forbidden in the offline tests.' }

if (-not (Get-Command Invoke-UniqueCastTarget -ErrorAction SilentlyContinue)) {
  Write-Host 'FAIL: missing entry Invoke-UniqueCastTarget in WindowsCast.ps1'
  exit 1
}

$script:failures = 0
$script:invokeCount = 0
$script:invokedRows = @()
$now = [DateTimeOffset]::UtcNow
$reservation = @{
  Host = [Environment]::MachineName
  Serial = 'fixture-serial'
  SinkName = 'Reserved Sink'
  Start = $now.AddMinutes(-2)
  End = $now.AddMinutes(5)
}

function Assert-Equal {
  param($Actual, $Expected, $Message)
  if ($Actual -cne $Expected) {
    Write-Host "FAIL: $Message expected <$Expected> got <$Actual>"
    $script:failures++
  } else {
    Write-Host "PASS: $Message"
  }
}

function Reset-InvokeState {
  $script:invokeCount = 0
  $script:invokedRows = @()
}

function New-CastRow {
  param($Name, $RuntimeKey, $Status)
  [pscustomobject]@{ Name = $Name; RuntimeKey = $RuntimeKey; Status = $Status }
}

$callback = { param($row) $script:invokeCount++; $script:invokedRows += $row }

function Invoke-CastFixture {
  param($Rows, $Booking = $reservation, $ActualSerial = $reservation.Serial, $TargetName = $reservation.SinkName,
    $ExpectedRuntimeKey = 'id-exact')
  Invoke-UniqueCastTarget -Reservation $Booking -ActualSerial $ActualSerial -TargetName $TargetName -ExpectedRuntimeKey $ExpectedRuntimeKey -Rows $Rows -InvokeRow $callback
}

function Assert-CastRejected {
  param($Case, $ExpectedError, $Booking = $reservation, $ActualSerial = $reservation.Serial, $TargetName = $reservation.SinkName)
  Reset-InvokeState
  $rowName = if ($TargetName -is [string]) { $TargetName } else { $reservation.SinkName }
  $rows = @(New-CastRow -Name $rowName -RuntimeKey 'id-exact' -Status 'Enabled')
  $result = try {
    Invoke-CastFixture -Rows $rows -Booking $Booking -ActualSerial $ActualSerial -TargetName $TargetName
  } catch {
    $_.Exception.Message
  }
  Assert-Equal $result $ExpectedError "$Case is rejected"
  Assert-Equal $script:invokeCount 0 "$Case dispatches zero times"
}

Reset-InvokeState
$rows = @(
  (New-CastRow -Name 'Reserved Sink' -RuntimeKey 'id-1' -Status 'Enabled')
  (New-CastRow -Name 'Reserved Sink' -RuntimeKey 'id-2' -Status 'Disabled')
)
$result = Invoke-CastFixture -Rows $rows
Assert-Equal $result 'Ambiguous' 'duplicate exact names return Ambiguous'
Assert-Equal $script:invokeCount 0 'duplicate exact names dispatch zero times'

Reset-InvokeState
$rows = @(
  (New-CastRow -Name 'Unreserved Sink' -RuntimeKey 'id-near-1' -Status 'Enabled')
  (New-CastRow -Name 'reserved sink' -RuntimeKey 'id-near-2' -Status 'Enabled')
  (New-CastRow -Name 'Reserved Sink ' -RuntimeKey 'id-near-3' -Status 'Enabled')
)
$result = Invoke-CastFixture -Rows $rows
Assert-Equal $result 'NotFound' 'near matches without ordinal exact return NotFound'
Assert-Equal $script:invokeCount 0 'near matches dispatch zero times'

Reset-InvokeState
$result = Invoke-CastFixture -Rows @()
Assert-Equal $result 'NotFound' 'empty inventory returns NotFound'
Assert-Equal $script:invokeCount 0 'empty inventory dispatches zero times'

Reset-InvokeState
$rows = @(
  (New-CastRow -Name 'Unreserved Sink' -RuntimeKey 'id-near-1' -Status 'Enabled')
  (New-CastRow -Name 'Reserved Sink' -RuntimeKey 'id-exact' -Status 'Enabled')
  (New-CastRow -Name 'reserved sink' -RuntimeKey 'id-near-2' -Status 'Enabled')
)
$result = Invoke-CastFixture -Rows $rows
Assert-Equal $result 'Dispatched' 'unique ordinal exact returns Dispatched'
Assert-Equal $script:invokeCount 1 'unique ordinal exact dispatches once'
if ($script:invokeCount -eq 1) {
  Assert-Equal $script:invokedRows[0].RuntimeKey 'id-exact' 'unique ordinal exact dispatches correct row'
} else {
  Write-Host 'FAIL: unique ordinal exact row identity not checkable'
  $script:failures++
}

Reset-InvokeState
$discovered = New-CastRow -Name 'Reserved Sink' -RuntimeKey '42:11' -Status 'Enabled'
$replacement = New-CastRow -Name $discovered.Name -RuntimeKey '42:12' -Status 'Enabled'
$result = Invoke-CastFixture -Rows @($replacement) -ExpectedRuntimeKey $discovered.RuntimeKey
Assert-Equal $result 'Changed' 'a same-name replacement is rejected'
Assert-Equal $script:invokeCount 0 'a same-name replacement dispatches zero times'

$badSink = 'The requested Cast target is not the reserved sink.'
$badSerial = 'The actual serial is not the reserved serial.'
Assert-CastRejected 'unique unreserved sink' $badSink -TargetName 'Unreserved Sink'
Assert-CastRejected 'case-mismatched requested sink' $badSink -TargetName 'reserved sink'
Assert-CastRejected 'array requested sink' $badSink -TargetName @($reservation.SinkName)
Assert-CastRejected 'case-mismatched actual serial' $badSerial -ActualSerial 'Fixture-serial'
Assert-CastRejected 'array actual serial' $badSerial -ActualSerial @($reservation.Serial)

Assert-CastRejected 'array of bookings' 'A single trusted Cast booking hashtable is required.' -Booking @($reservation)
$malformed = 'The Cast booking requires nonblank Host, Serial, and SinkName strings and Start and End DateTimeOffset values.'
foreach ($field in @('Host', 'Serial', 'SinkName', 'Start', 'End')) {
  $invalid = $reservation.Clone()
  $invalid[$field] = @($reservation[$field])
  Assert-CastRejected "array booking $field" $malformed -Booking $invalid
}
$otherHost = $reservation.Clone()
$otherHost.Host += '-other'
Assert-CastRejected 'different booking host' 'The Cast booking is not for this Windows host.' -Booking $otherHost
$expired = $reservation.Clone()
$expired.End = $now.AddMinutes(-1)
Assert-CastRejected 'expired booking' 'The Cast booking is not current.' -Booking $expired

# The alternate opener cannot run before the real driver's admission checks.
$opened = [System.Collections.Generic.List[string]]::new()
$rejection = try {
  & $driver -Reservation $expired -ActualSerial $expired.Serial -TargetName $expired.SinkName -OpenPicker {
    $opened.Add('opened')
    throw 'The expired opener ran.'
  }
} catch { $_.Exception.Message }
Assert-Equal $rejection 'The Cast booking is not current.' 'expired external opener is rejected'
Assert-Equal $opened.Count 0 'expired booking never calls the external opener'

function Assert-CastWait {
  param([scriptblock] $Observe, $Expected, $Message)
  $booking = $reservation.Clone()
  $result = try { Wait-MiraxCastState 30 'The observation timed out.' $Observe } catch { $_.Exception.Message }
  Assert-Equal $result $Expected $Message
}

Assert-CastWait { 'Observed' } 'Observed' 'an on-time observation is accepted'
Assert-CastWait {
  $booking.End = [DateTimeOffset]::UtcNow.AddSeconds(-1)
  'Observed'
} 'The Cast booking is not current.' 'a result after booking expiry is rejected'
Assert-CastWait {
  # Move the wait's deadline into the past without sleeping.
  Set-Variable -Scope 1 -Name deadline -Value ([DateTimeOffset]::UtcNow.AddSeconds(-1))
  'Observed'
} 'The observation timed out.' 'a result after the step deadline is rejected'

if ($script:failures -gt 0) {
  Write-Host "FAIL: $script:failures assertion(s) failed"
  exit 1
}
Write-Host 'PASS: all Invoke-UniqueCastTarget cases passed'
exit 0
