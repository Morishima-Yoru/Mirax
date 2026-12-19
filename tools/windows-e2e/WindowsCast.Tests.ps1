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

# Discovery observation uses the real inventory seam with in-memory fixtures.
$discoveryParams = @($driver.Ast.Body.ParamBlock.Parameters | Where-Object { $_.Name.VariablePath.UserPath -ceq 'Discovery' })
Assert-Equal $discoveryParams.Count 1 'real driver exposes Discovery parameter'
if ($discoveryParams.Count -eq 1) {
  Assert-Equal $discoveryParams[0].StaticType.Name 'Hashtable' 'Discovery parameter is Hashtable'
}
$search = @{}
$rejection = try {
  & $driver -Reservation $expired -ActualSerial $expired.Serial -TargetName $expired.SinkName -Discovery $search -OpenPicker { throw 'The expired opener ran.' }
} catch { $_.Exception.Message }
Assert-Equal $rejection 'The Cast booking is not current.' 'expired booking with Discovery is rejected'
Assert-Equal $search.Count 0 'expired booking never populates Discovery'

# Boundary uses the real collector with inert stubs.
$stepDefinition = $driver.Ast.Find({
  param($node)
  $node -is [System.Management.Automation.Language.FunctionDefinitionAst] -and $node.Name -ceq 'Get-MiraxCastSearchStep'
}, $true)
$confirmDefinition = $driver.Ast.Find({
  param($node)
  $node -is [System.Management.Automation.Language.FunctionDefinitionAst] -and $node.Name -ceq 'Confirm-MiraxCastSearchWindow'
}, $true)
Assert-Equal ($null -ne $stepDefinition) $true 'real driver exposes search step collector'
Assert-Equal ($null -ne $confirmDefinition) $true 'real driver exposes search window confirm'
if ($null -eq $stepDefinition -or $null -eq $confirmDefinition) {
  Write-Host 'FAIL: behavioral collector missing'
  $script:failures++
} else {
  . ([scriptblock]::Create($stepDefinition.Extent.Text))
  . ([scriptblock]::Create($confirmDefinition.Extent.Text))
  $script:pickerMode = 'ok'
  $script:rowsFixture = @()
  $script:rowsError = $null
  $script:capturedWarnings = @()
  function Get-MiraxOwnedCastPicker {
    switch ($script:pickerMode) {
      'ok' { return [pscustomobject]@{ Handle = 1 } }
      'null' { return $null }
      'lost' { throw 'The original foreground Cast picker or list can no longer be verified.' }
      'sensitive' { throw 'lost Reserved Sink id-exact handle-99' }
      default { throw 'Unexpected picker stub mode.' }
    }
  }
  function Get-MiraxCastRows($Surface) {
    if ($null -ne $script:rowsError) { throw $script:rowsError }
    return $script:rowsFixture
  }
  function Write-Warning {
    param([Parameter(Position=0)] $Message, [Parameter(ValueFromRemainingArguments=$true)] $Rest)
    $script:capturedWarnings += [string]$Message
  }
  function New-SearchObservation {
    param([int]$AvailableMs = 45000)
    $watch = [Diagnostics.Stopwatch]::StartNew()
    $observed = [pscustomobject]@{
      Budget = $AvailableMs
      Watch = $watch
      Samples = [Collections.Generic.List[object]]::new()
      Expired = $false
      InFlight = $false
    }
    $state = @{ state='Incomplete'; availableMs=$AvailableMs; elapsedMs=0; samples=@() }
    return @{ Observed=$observed; Discovery=$state }
  }
  function Assert-SampleSanitized {
    param($Samples, $Message)
    foreach ($s in $Samples) {
      Assert-Equal (($s.PSObject.Properties.Name | Sort-Object) -join ',') 'exact,ms,total' "$Message exposes only ms,total,exact"
      Assert-Equal ($s.ms -is [int]) $true "$Message ms is int"
      Assert-Equal ($s.total -is [int]) $true "$Message total is int"
      Assert-Equal ($s.exact -is [int]) $true "$Message exact is int"
    }
    $json = $Samples | ConvertTo-Json -Compress
    Assert-Equal ($json.Contains('Reserved Sink')) $false "$Message JSON omits row names"
    Assert-Equal ($json.Contains('id-')) $false "$Message JSON omits runtime keys"
    Assert-Equal ($json.Contains('handle-')) $false "$Message JSON omits handles"
  }
  $ctx = New-SearchObservation
  $script:pickerMode='ok'
  $script:rowsFixture=@((New-CastRow -Name 'Other Sink' -RuntimeKey 'id-other' -Status 'Enabled'), (New-CastRow -Name 'Another' -RuntimeKey 'id-another' -Status 'Enabled'))
  $script:rowsError=$null
  $stepResult = Get-MiraxCastSearchStep $ctx.Observed $ctx.Discovery $reservation.SinkName
  Assert-Equal $stepResult $null 'complete inventory returns null'
  Assert-Equal $ctx.Discovery['state'] 'Incomplete' 'complete inventory keeps Incomplete'
  Assert-Equal $ctx.Observed.InFlight $false 'complete inventory clears InFlight'
  Assert-Equal $ctx.Observed.Samples.Count 1 'complete inventory records one sample'
  Assert-Equal $ctx.Observed.Samples[0].total 2 'complete sample keeps total'
  Assert-Equal $ctx.Observed.Samples[0].exact 0 'complete sample keeps exact zero'
  Assert-SampleSanitized $ctx.Observed.Samples.ToArray() 'complete sample'
  $ctxUnique = New-SearchObservation
  $script:rowsFixture=@((New-CastRow -Name 'Other Sink' -RuntimeKey 'id-other' -Status 'Enabled'), (New-CastRow -Name $reservation.SinkName -RuntimeKey 'id-exact' -Status 'Enabled'))
  $stepResult = Get-MiraxCastSearchStep $ctxUnique.Observed $ctxUnique.Discovery $reservation.SinkName
  Assert-Equal $stepResult 'id-exact' 'unique inventory returns runtime key'
  Assert-Equal $ctxUnique.Discovery['state'] 'Seen' 'unique inventory latches Seen'
  Assert-Equal $ctxUnique.Observed.Samples[0].exact 1 'unique sample keeps exact one'
  Assert-SampleSanitized $ctxUnique.Observed.Samples.ToArray() 'unique sample'
  $ctxAmb = New-SearchObservation
  $script:rowsFixture=@((New-CastRow -Name $reservation.SinkName -RuntimeKey 'id-1' -Status 'Enabled'), (New-CastRow -Name $reservation.SinkName -RuntimeKey 'id-2' -Status 'Enabled'))
  $stepResult = try { Get-MiraxCastSearchStep $ctxAmb.Observed $ctxAmb.Discovery $reservation.SinkName } catch { $_.Exception.Message }
  Assert-Equal $stepResult 'More than one Cast row matches the reserved sink.' 'ambiguous inventory throws'
  Assert-Equal $ctxAmb.Discovery['state'] 'Ambiguous' 'ambiguous inventory latches Ambiguous'
  Assert-Equal $ctxAmb.Observed.Samples[0].exact 2 'ambiguous sample keeps exact two'
  Assert-SampleSanitized $ctxAmb.Observed.Samples.ToArray() 'ambiguous sample'
  $ctxLost = New-SearchObservation
  $script:pickerMode='lost'
  $script:rowsFixture=@()
  $stepResult = try { Get-MiraxCastSearchStep $ctxLost.Observed $ctxLost.Discovery $reservation.SinkName } catch { $_.Exception.Message }
  Assert-Equal $stepResult 'The original foreground Cast picker or list can no longer be verified.' 'lost picker throws'
  Assert-Equal $ctxLost.Observed.Samples.Count 0 'lost picker records zero samples'
  Assert-Equal $ctxLost.Observed.InFlight $true 'lost picker leaves InFlight'
  Assert-Equal $ctxLost.Discovery['state'] 'Incomplete' 'lost picker keeps Incomplete'
  $ctxIncomplete = New-SearchObservation
  $script:pickerMode='ok'
  $script:rowsError='The Cast list returned an unknown or incomplete peer inventory.'
  $script:capturedWarnings=@()
  $stepResult = Get-MiraxCastSearchStep $ctxIncomplete.Observed $ctxIncomplete.Discovery $reservation.SinkName
  Assert-Equal $stepResult $null 'incomplete read waits for a complete inventory'
  Assert-Equal $ctxIncomplete.Observed.Samples.Count 0 'incomplete read records zero samples'
  Assert-Equal $ctxIncomplete.Observed.InFlight $false 'incomplete read clears InFlight for bounded retry'
  Assert-Equal $ctxIncomplete.Discovery['state'] 'Incomplete' 'incomplete read keeps Incomplete'
  Assert-Equal $script:capturedWarnings.Count 1 'incomplete read warns once'
  Assert-Equal ($script:capturedWarnings[0].Contains($reservation.SinkName)) $false 'incomplete warning omits peer names'
  $ctxInterrupt = New-SearchObservation
  $script:rowsError='The reserved sink did not appear in the Cast picker.'
  $stepResult = try { Get-MiraxCastSearchStep $ctxInterrupt.Observed $ctxInterrupt.Discovery $reservation.SinkName } catch { $_.Exception.Message }
  Assert-Equal $stepResult 'The reserved sink did not appear in the Cast picker.' 'interrupted inventory throws timeout text'
  Assert-Equal $ctxInterrupt.Observed.Samples.Count 0 'interrupted inventory records zero samples'
  Assert-Equal $ctxInterrupt.Observed.InFlight $true 'interrupted inventory leaves InFlight'
  $script:rowsError=$null
  $booking = $reservation.Clone()
  $ctxWait = New-SearchObservation
  $observed = $ctxWait.Observed
  $waitResult = try {
    Wait-MiraxCastState 30 'The observation timed out.' {
      Set-Variable -Scope 1 -Name deadline -Value ([DateTimeOffset]::UtcNow.AddSeconds(-1))
      $null
    } $observed
  } catch { $_.Exception.Message }
  Assert-Equal $waitResult 'The observation timed out.' 'natural expiry throws timeout'
  Assert-Equal $observed.Expired $true 'natural expiry sets Expired'
  $ctxWait2 = New-SearchObservation
  $observed = $ctxWait2.Observed
  $waitResult = try { Wait-MiraxCastState 30 'The observation timed out.' { throw 'The reserved sink did not appear in the Cast picker.' } $observed } catch { $_.Exception.Message }
  Assert-Equal $waitResult 'The reserved sink did not appear in the Cast picker.' 'interrupted wait propagates Observe error'
  Assert-Equal $observed.Expired $false 'interrupted wait leaves Expired false'
  $ctxFull = New-SearchObservation -AvailableMs 45000
  $ctxFull.Observed.Expired=$true
  $ctxFull.Observed.InFlight=$false
  $ctxFull.Discovery['elapsedMs']=22005
  $script:pickerMode='ok'
  $script:capturedWarnings=@()
  $confirmResult = Confirm-MiraxCastSearchWindow $ctxFull.Observed $ctxFull.Discovery $reservation
  Assert-Equal $confirmResult $true 'complete window confirms'
  Assert-Equal $ctxFull.Discovery['state'] 'WindowEnded' 'complete window sets WindowEnded'
  Assert-Equal $script:capturedWarnings.Count 0 'complete window emits zero warnings'
  $ctxRefuse = New-SearchObservation
  $ctxRefuse.Observed.Expired=$false
  $ctxRefuse.Observed.InFlight=$true
  $ctxRefuse.Discovery['elapsedMs']=22005
  Assert-Equal (Confirm-MiraxCastSearchWindow $ctxRefuse.Observed $ctxRefuse.Discovery $reservation) $false 'interrupted window refuses'
  Assert-Equal $ctxRefuse.Discovery['state'] 'Incomplete' 'interrupted window keeps Incomplete'
  $ctxRefuse2 = New-SearchObservation
  $ctxRefuse2.Observed.Expired=$true
  $ctxRefuse2.Observed.InFlight=$false
  $ctxRefuse2.Discovery['state']='Seen'
  $ctxRefuse2.Discovery['elapsedMs']=22005
  Assert-Equal (Confirm-MiraxCastSearchWindow $ctxRefuse2.Observed $ctxRefuse2.Discovery $reservation) $false 'seen target refuses'
  $ctxRefuse2.Discovery['state']='Ambiguous'
  Assert-Equal (Confirm-MiraxCastSearchWindow $ctxRefuse2.Observed $ctxRefuse2.Discovery $reservation) $false 'ambiguous target refuses'
  $ctxShort = New-SearchObservation
  $ctxShort.Observed.Expired=$true
  $ctxShort.Observed.InFlight=$false
  $ctxShort.Discovery['elapsedMs']=21999
  Assert-Equal (Confirm-MiraxCastSearchWindow $ctxShort.Observed $ctxShort.Discovery $reservation) $false 'short window refuses'
  $ctxOver = New-SearchObservation -AvailableMs 45000
  $ctxOver.Observed.Expired=$true
  $ctxOver.Observed.InFlight=$false
  $ctxOver.Discovery['elapsedMs']=45001
  Assert-Equal (Confirm-MiraxCastSearchWindow $ctxOver.Observed $ctxOver.Discovery $reservation) $false 'over-budget window refuses'
  $ctxExp = New-SearchObservation
  $ctxExp.Observed.Expired=$true
  $ctxExp.Observed.InFlight=$false
  $ctxExp.Discovery['elapsedMs']=22005
  Assert-Equal (Confirm-MiraxCastSearchWindow $ctxExp.Observed $ctxExp.Discovery $expired) $false 'expired booking refuses'
  $ctxNull = New-SearchObservation
  $ctxNull.Observed.Expired=$true
  $ctxNull.Observed.InFlight=$false
  $ctxNull.Discovery['elapsedMs']=22005
  $script:pickerMode='null'
  $script:capturedWarnings=@()
  Assert-Equal (Confirm-MiraxCastSearchWindow $ctxNull.Observed $ctxNull.Discovery $reservation) $false 'null picker refuses'
  Assert-Equal $script:capturedWarnings.Count 0 'null picker emits zero warnings'
  $ctxLostConfirm = New-SearchObservation
  $ctxLostConfirm.Observed.Expired=$true
  $ctxLostConfirm.Observed.InFlight=$false
  $ctxLostConfirm.Discovery['elapsedMs']=22005
  $script:pickerMode='lost'
  $script:capturedWarnings=@()
  Assert-Equal (Confirm-MiraxCastSearchWindow $ctxLostConfirm.Observed $ctxLostConfirm.Discovery $reservation) $false 'lost picker refuses'
  Assert-Equal $ctxLostConfirm.Discovery['state'] 'Incomplete' 'lost picker keeps Incomplete'
  Assert-Equal $script:capturedWarnings.Count 1 'lost picker emits one warning'
  Assert-Equal ($script:capturedWarnings[0].Contains('Reserved Sink')) $false 'lost warning omits sink name'
  $ctxOrig = New-SearchObservation
  $ctxOrig.Observed.Expired=$true
  $ctxOrig.Observed.InFlight=$false
  $ctxOrig.Discovery['elapsedMs']=22005
  $script:pickerMode='sensitive'
  $script:capturedWarnings=@()
  $originalMessage='The reserved sink did not appear in the Cast picker.'
  $thrown = try {
    try { throw $originalMessage }
    catch {
      $ctxOrig.Discovery['samples']=$ctxOrig.Observed.Samples.ToArray()
      $null = Confirm-MiraxCastSearchWindow $ctxOrig.Observed $ctxOrig.Discovery $reservation
      throw
    }
  } catch { $_.Exception.Message }
  Assert-Equal $thrown $originalMessage 'original error preserved'
  Assert-Equal $ctxOrig.Discovery['state'] 'Incomplete' 'failed recheck keeps Incomplete'
  Assert-Equal $script:capturedWarnings.Count 1 'failed recheck emits one warning'
  Assert-Equal ($script:capturedWarnings[0].Contains('Reserved Sink')) $false 'failed warning omits sink name'
  Assert-Equal ($script:capturedWarnings[0].Contains('id-exact')) $false 'failed warning omits runtime key'
  Assert-Equal ($script:capturedWarnings[0].Contains('handle-99')) $false 'failed warning omits handle'
}

if ($script:failures -gt 0) {
  Write-Host "FAIL: $script:failures assertion(s) failed"
  exit 1
}
Write-Host 'PASS: all Invoke-UniqueCastTarget cases passed'
exit 0
