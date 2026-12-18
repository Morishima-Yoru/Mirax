# Exercise the observed packet boundary without creating a window or sending input.
param([switch]$FixturesOnly)
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
. "$PSScriptRoot/PointerWindow.ps1"
Import-MiraxPointerWindowTypes

. "$PSScriptRoot/Retained.ps1"
. "$PSScriptRoot/PointerMarker.ps1"
$nonce = '2c59320e60b94716921deaa57e256fc6'
$tags = [Collections.Generic.List[string]]::new()
$script:arm = [DateTimeOffset]::Parse('2026-12-12T13:00:00Z', [cultureinfo]::InvariantCulture)
$script:start = [long]1000000
$script:one = 'a' * 64
$script:two = 'b' * 64
$script:third = 'c' * 64
function New-Sequence([string]$Kind = 'Touch', [string[]]$Allowed = @($script:one, $script:two)) {
    [MiraxPointerContact+Sequence]::new(-1500, -600, 1000, 800, $Kind, $Allowed, $script:arm, $script:start, 1000)
}
function New-Packet([string]$Event, [string]$Kind = 'Touch') {
    $packet = [MiraxPointerContact+Packet]::new()
    $packet.Event = $Event
    $packet.MessageId = $packet.Id = 10
    $packet.Type = if ($Kind -ceq 'Touch') { [MultiTouchProbe]::PT_TOUCH } else { [MultiTouchProbe]::PT_PEN }
    $packet.Flags = switch ($Event) {
        Down { [MultiTouchProbe]::POINTER_FLAG_DOWN -bor [MultiTouchProbe]::POINTER_FLAG_INCONTACT }
        Up { [MultiTouchProbe]::POINTER_FLAG_UP }
        Update { [MultiTouchProbe]::POINTER_FLAG_UPDATE -bor [MultiTouchProbe]::POINTER_FLAG_INCONTACT }
        default { 0 }
    }
    $packet.X = if ($Kind -ceq 'Touch') { -1250 } else { -750 }
    $packet.Y = -200
    $packet.PredictedX = $packet.X + 1
    $packet.PredictedY = $packet.Y - 1
    $packet.HistoryCount = 1
    $packet.ReadOk = $packet.TargetMatches = $true
    $packet.DownVerified = $Event -ceq 'Down'
    $packet.DeviceSha256 = $script:one
    $packet.PerformanceCount = [ulong]($script:start + $(if ($Event -eq 'Down') { 10 } elseif ($Event -eq 'Update') { 15 } else { 20 }))
    return $packet
}
function Observe($Sequence, $Packet) {
    $Sequence.Observe($Packet, $script:arm.AddMilliseconds(10), ([long]$Packet.PerformanceCount + 1))
}
function Assert-Reason($Sequence, [string]$Reason) {
    $Sequence.Finish($script:arm.AddMilliseconds(30), $script:start + 60)
    if (Get-MiraxContactMarker $Sequence $nonce ($script:start + 1) $tags) { throw "Marker on failure: $Reason" }
    if ($Sequence.Complete -or $Sequence.Failure -cne $Reason -or $Sequence.Error.Utc -lt $script:arm) {
        throw "Expected '$Reason'; received '$($Sequence.Failure)' complete=$($Sequence.Complete)."
    }
}
if ($FixturesOnly) { return }

function Assert-Sample($Sample, $Packet) {
    foreach ($field in [MiraxPointerContact+Packet].GetFields().Name) {
        $expected = if ($field -ceq 'Event') { $Packet.Event.ToString() } else { $Packet.$field }
        if ($Sample.$field -cne $expected) { throw "Changed observed $field for $($Packet.Event)." }
    }
    if ($Sample.Event -isnot [string] -or $Sample.Utc -ne $script:arm.AddMilliseconds(10) -or
        $Sample.ObservedQpc -ne ([long]$Packet.PerformanceCount + 1)) { throw 'Changed sample clocks or event type.' }
}

foreach ($kind in 'Touch', 'Pen') {
    [string[]]$allowed = $script:two, $script:one
    $sequence = New-Sequence $kind $allowed
    $allowed[1] = $script:third
    $down = New-Packet Down $kind
    $update = New-Packet Update $kind
    $up = New-Packet Up $kind
    $sequence.Check($script:arm.AddMilliseconds(5), $script:start + 2)
    Observe $sequence $down
    $hover = New-Packet Update $kind
    $hover.MessageId = $hover.Id = 11
    $hover.Flags = [MultiTouchProbe]::POINTER_FLAG_UPDATE
    $hover.DeviceSha256 = $script:third
    $hover.PerformanceCount = [ulong]($script:start + 12)
    Observe $sequence $hover
    Observe $sequence $update
    Observe $sequence $up
    Assert-Sample $sequence.Down $down
    Assert-Sample $sequence.Up $up
    if ($sequence.Complete -or $sequence.Seal) { throw 'An UP alone must not seal a contact.' }
    if (Get-MiraxContactMarker $sequence $nonce ($script:start + 1) $tags) { throw 'Premature marker.' }
    $sequence.Observe((New-Packet CaptureLost $kind), $script:arm.AddMilliseconds(11), $script:start + 22)
    $sequence.Finish($script:arm.AddMilliseconds(20), $script:start + 30)
    $readOnly = [Collections.IList].GetProperty('IsReadOnly')
    if (!$readOnly.GetValue($sequence.Events) -or !$readOnly.GetValue($sequence.Arm.Devices)) {
        throw 'Writable evidence collection.'
    }
    if (!$sequence.Complete -or $sequence.Arm.Utc -ne $script:arm -or $sequence.Arm.Kind -cne $kind -or
        $sequence.Arm.Left -ne -1500 -or $sequence.Arm.Top -ne -600 -or
        $sequence.Arm.Width -ne 1000 -or $sequence.Arm.Height -ne 800 -or
        $sequence.Arm.QpcFrequency -ne [Diagnostics.Stopwatch]::Frequency -or
        ($sequence.Arm.Devices -join ',') -cne "$script:two,$script:one") { throw "Changed $kind arm inputs." }
    if (($sequence.Events.Event -join ',') -cne 'Check,Down,Check,Update,Up,Check' -or
        ($sequence.Events.ObservedQpc -join ',') -cne '1000002,1000011,1000013,1000016,1000021,1000022' -or
        $sequence.Events[0].Utc -ne $script:arm.AddMilliseconds(5) -or
        $sequence.Events[2].Utc -ne $script:arm.AddMilliseconds(10) -or
        $sequence.Events[5].Utc -ne $script:arm.AddMilliseconds(11) -or
        ![object]::ReferenceEquals($sequence.Down, $sequence.Events[1]) -or
        ![object]::ReferenceEquals($sequence.Up, $sequence.Events[4])) { throw 'Changed observer order or clocks.' }
    Assert-Sample $sequence.Events[3] $update
    if ($sequence.Seal.Event -cne 'Finish' -or $sequence.Seal.Utc -ne $script:arm.AddMilliseconds(20) -or
        $sequence.Seal.ObservedQpc -ne $script:start + 30) { throw 'Lost finish clocks.' }
    $bytes = $sequence | ConvertTo-Json -Depth 5 -Compress
    $record = $bytes | ConvertFrom-Json -AsHashtable -DateKind String
    foreach ($clock in $record.Events[0],$record.Events[2],$record.Events[5],$record.Seal) {
        if ((($clock.Keys | Sort-Object) -join ',') -cne 'Event,ObservedQpc,Utc') {
            throw 'Checkpoint retained unrelated packet data.'
        }
    }
    if ($bytes.Contains($script:third)) { throw 'Leaked a foreign hover device.' }
    $down.X = 999
    Observe $sequence $down
    $sequence.Check($script:arm.AddSeconds(2), $script:start + 60)
    $sequence.Finish($script:arm.AddMilliseconds(30), $script:start + 20)
    if (($sequence | ConvertTo-Json -Depth 5 -Compress) -cne $bytes) { throw 'Sealed bytes changed.' }
    $tag = Get-MiraxContactMarker $sequence $nonce ($script:start + 1) $tags
    if ($sequence.Arm.EventId -cnotmatch '\A[a-f0-9]{32}\z' -or
        $tag -cne (Get-MiraxInputMarker $nonce $sequence.Arm.EventId $tags)) { throw 'Wrong event tag.' }
    if (Get-MiraxContactMarker $sequence $nonce ($script:start + 1) $tags) { throw 'Duplicate marker.' }
    $tags.Add($tag)
}

$sequence = New-Sequence
Observe $sequence (New-Packet Down)
Observe $sequence (New-Packet Up)
Observe $sequence (New-Packet WindowLost)
$sequence.Finish($script:arm.AddMilliseconds(20), $script:start + 30)
Assert-Reason $sequence 'window-lost'

$sequence = New-Sequence
Observe $sequence (New-Packet Down)
Observe $sequence (New-Packet Up)
$sequence.Finish($script:arm.AddSeconds(1), $script:start + 30)
Assert-Reason $sequence 'expired'

$sequence = New-Sequence
$up = New-Packet Up
Observe $sequence $up
Assert-Reason $sequence 'up-without-down'
foreach ($entry in ([ordered]@{
    ReadOk=@($false,'read-failed'); TargetMatches=@($false,'wrong-target'); Type=@([uint32]3,'wrong-tool');
    Id=@([uint32]11,'wrong-id'); DeviceSha256=@($script:third,'wrong-source');
    Flags=@([uint32]4,'down-flags'); DownVerified=@($false,'down-flags');
    X=@(-1219,'wrong-position'); PredictedY=@(-225,'wrong-position'); PerformanceCount=@([ulong]$script:start,'stale')
}).GetEnumerator()) {
    $sequence = New-Sequence
    $down = New-Packet Down
    $down.($entry.Key) = $entry.Value[0]
    Observe $sequence $down
    Assert-Reason $sequence $entry.Value[1]
    if ($sequence.Down -or $sequence.Events.Count) { throw 'Rejected DOWN produced a record.' }
}

foreach ($entry in ([ordered]@{
    ReadOk=@($false,'read-failed'); MessageId=@([uint32]11,'wrong-id'); TargetMatches=@($false,'wrong-target');
    DeviceSha256=@($script:two,'changed-source'); Type=@([uint32]3,'wrong-tool');
    Flags=@([uint32]0x40004,'up-flags'); Y=@(-175,'wrong-position');
    PerformanceCount=@([ulong]($script:start + 10),'stale')
}).GetEnumerator()) {
    $sequence = New-Sequence
    Observe $sequence (New-Packet Down)
    $up = New-Packet Up
    $up.($entry.Key) = $entry.Value[0]
    Observe $sequence $up
    Assert-Reason $sequence $entry.Value[1]
    if ($sequence.Up) { throw 'Rejected UP produced a record.' }
}

foreach ($event in 'Down','Update','Up') {
    foreach ($count in 0,2) {
        $sequence = New-Sequence
        foreach ($name in 'Down','Update','Up') {
            $packet = New-Packet $name
            if ($name -ceq $event) { $packet.HistoryCount = $count }
            Observe $sequence $packet
        }
        Assert-Reason $sequence 'history-unobserved'
    }
}

$sequence = New-Sequence
Observe $sequence (New-Packet Down)
$hover = New-Packet Update
$hover.MessageId = 11
$hover.Flags = [MultiTouchProbe]::POINTER_FLAG_UPDATE
Observe $sequence $hover
Observe $sequence (New-Packet Up)
Assert-Reason $sequence 'wrong-id'

foreach ($kind in 'CaptureLost', 'Update', 'WindowLost') {
    $sequence = New-Sequence
    Observe $sequence (New-Packet Down)
    $packet = New-Packet $kind
    $packet.Flags = $packet.Flags -bor [MultiTouchProbe]::POINTER_FLAG_CANCELED
    Observe $sequence $packet
    Observe $sequence (New-Packet Up)
    Assert-Reason $sequence (@{CaptureLost='capture-lost';Update='canceled';WindowLost='window-lost'}[$kind])
}
foreach ($id in 10, 11) {
    $sequence = New-Sequence
    Observe $sequence (New-Packet Down)
    $down = New-Packet Down
    $down.MessageId = $down.Id = $id
    Observe $sequence $down
    Assert-Reason $sequence $(if ($id -eq 10) { 'duplicate-down' } else { 'overlap' })
}
$sequence = New-Sequence
Observe $sequence (New-Packet Down)
Observe $sequence (New-Packet Up)
Observe $sequence (New-Packet Up)
Assert-Reason $sequence 'duplicate-up'

# Both regressions are inside the arm window and have an increasing native PerformanceCount.
$sequence = New-Sequence
Observe $sequence (New-Packet Down)
$sequence.Observe((New-Packet Up), $script:arm.AddMilliseconds(9), $script:start + 21)
Assert-Reason $sequence 'clock'
if ($sequence.Up) { throw 'Backwards callback UTC produced an UP record.' }

$sequence = New-Sequence
Observe $sequence (New-Packet Down)
$sequence.Observe((New-Packet Update), $script:arm.AddMilliseconds(20), $script:start + 40)
$sequence.Observe((New-Packet Up), $script:arm.AddMilliseconds(30), $script:start + 30)
Assert-Reason $sequence 'clock'
if ($sequence.Up) { throw 'Backwards callback QPC after an UPDATE produced an UP record.' }

foreach ($clock in 'utc','qpc') {
    $sequence = New-Sequence
    Observe $sequence (New-Packet Down)
    $sequence.Check($script:arm.AddMilliseconds(20), $script:start + 40)
    $ms = if ($clock -ceq 'utc') { 15 } else { 25 }
    $qpc = if ($clock -ceq 'qpc') { 30 } else { 50 }
    $sequence.Observe((New-Packet Up), $script:arm.AddMilliseconds($ms), $script:start + $qpc)
    Assert-Reason $sequence 'clock'
    if ($sequence.Up) { throw "UP predates the last $clock check." }
}

$sequence = New-Sequence
Observe $sequence (New-Packet Down)
$sequence.Check($script:arm.AddMilliseconds(10), $script:start + [Diagnostics.Stopwatch]::Frequency)
Assert-Reason $sequence 'expired'
$sequence = New-Sequence
$sequence.Check($script:arm.AddSeconds(1), $script:start + 1)
Assert-Reason $sequence 'expired'
$sequence = New-Sequence
Observe $sequence (New-Packet Down)
$sequence.Finish($script:arm.AddMilliseconds(20), $script:start + 30)
Observe $sequence (New-Packet Up)
Assert-Reason $sequence 'incomplete'

# Host QPC only: a pre-arm dispatch or a DOWN at or before dispatch cannot identify this stimulus.
foreach ($offset in -1,0,10,11) {
    $sequence = New-Sequence
    Observe $sequence (New-Packet Down)
    Observe $sequence (New-Packet Up)
    $sequence.Finish($script:arm.AddMilliseconds(20), $script:start + 30)
    if (Get-MiraxContactMarker $sequence $nonce ($script:start + $offset) $tags) { throw "Misordered dispatch: $offset" }
    if (Get-MiraxContactMarker $sequence $nonce ($script:start + 1) $tags) { throw 'Changed dispatch after refusal.' }
}

# Replay uses the recorded host frequency, not the local Stopwatch frequency.
$sequence = [MiraxPointerContact+Sequence]::new(-1500, -600, 1000, 800, 'Touch', [string[]]@($script:one),
    $script:arm, $script:start, 1000, 50L)
Observe $sequence (New-Packet Down)
Observe $sequence (New-Packet Up)
$sequence.Check($script:arm.AddMilliseconds(20), $script:start + 49)
if ($sequence.Arm.QpcFrequency -ne 50 -or $sequence.Error) { throw 'Recorded frequency expired early or was lost.' }
$sequence.Check($script:arm.AddMilliseconds(20), $script:start + 50)
Assert-Reason $sequence 'expired'
foreach ($frequency in -1L, 0L, [long]::MaxValue) {
    try {
        $null = [MiraxPointerContact+Sequence]::new(-1500, -600, 1000, 800, 'Touch', [string[]]@($script:one),
            $script:arm, $script:start, 1000, $frequency)
        throw "Accepted invalid QPC frequency: $frequency"
    } catch { if ($_.Exception.InnerException -isnot [ArgumentException]) { throw } }
}

foreach ($recordType in [MiraxPointerContact+ArmRecord], [MiraxPointerContact+Sample], [MiraxPointerContact+FailureRecord],
    $sequence.Events[2].GetType(), $sequence.Seal.GetType()) {
    if ($recordType.GetProperties().Where({ $_.CanWrite }).Count) { throw "Writable record: $recordType" }
}

Write-Host 'PASS: pinned single compilation, observed tool and coordinates, callback clock order, stale time, terminal flags, overlap and cleanup; no HWND or native input calls'

$handle = [IntPtr]51
$otherNonce = 'f' * 32
$touchDevices = @($script:one) + @(1..9 | ForEach-Object { $_.ToString('x64') })
$qpc = $script:start + 1

foreach ($overflow in $false, $true) {
    $sequence = New-Sequence
    Observe $sequence (New-Packet Down)
    Observe $sequence (New-Packet Up)
    foreach ($offset in 22..51) { $sequence.Check($script:arm.AddMilliseconds(11), $script:start + $offset) }
    if ($sequence.Events.Count -ne 32 -or $sequence.Error) { throw 'Rejected evidence within capacity.' }
    if ($overflow) {
        $sequence.Check($script:arm.AddMilliseconds(12), $script:start + 52)
        Observe $sequence (New-Packet WindowLost)
        $sequence.Check($script:arm.AddSeconds(2), $script:start + 53)
    }
    $sequence.Finish($script:arm.AddMilliseconds(20), $script:start + 60)
    $result = Complete-MiraxArm $sequence $nonce $handle "DISPATCH $nonce $($sequence.Arm.EventId) $qpc"
    if ($result.Events.Count -ne 32) { throw 'Evidence cap changed during retirement.' }
    if ($overflow) {
        if ($result.Tag -or $result.Failure -cne 'evidence-overflow' -or $result.Error.Reason -cne 'evidence-overflow' -or
            $result.Error.Utc -ne $script:arm.AddMilliseconds(12) -or $result.Error.ObservedQpc -ne $script:start + 52) {
            throw 'The 33rd event did not fail closed at its observation clocks.'
        }
    } elseif (!$result.Tag -or $result.Failure) { throw 'The evidence cap prevented a valid seal.' }
}

foreach ($kind in 'Touch', 'Pen') {
    $devices = @($script:one)
    $ms = 1
    if ($kind -ceq 'Touch') { $devices = $touchDevices; $ms = 8000 }
    $request = ConvertFrom-MiraxArmRequest "ARM $nonce $kind $ms $($devices -join ',')" $nonce
    if (($request.Keys -join ',') -cne 'Kind,TimeoutMs,Devices' -or $request.Kind -cne $kind -or
        $request.TimeoutMs -isnot [int] -or $request.TimeoutMs -ne $ms -or $request.Devices -isnot [string[]] -or
        ($request.Devices -join ',') -cne ($devices -join ',')) { throw "Changed $kind ARM request." }

    $sequence = New-Sequence $request.Kind $request.Devices
    $armed = New-MiraxArmReceipt $sequence $nonce $handle
    if (($armed.Keys -join ',') -cne 'Nonce,Pid,Hwnd,Arm' -or $armed.Nonce -cne $nonce -or $armed.Pid -ne $PID -or
        $armed.Hwnd -isnot [long] -or $armed.Hwnd -ne $handle.ToInt64() -or
        ![object]::ReferenceEquals($armed.Arm, $sequence.Arm)) { throw "Unbound $kind ARMED receipt." }

    Observe $sequence (New-Packet Down $kind)
    Observe $sequence (New-Packet Up $kind)
    $sequence.Finish($script:arm.AddMilliseconds(20), $script:start + 30)
    $dispatch = "DISPATCH $nonce $($armed.Arm.EventId) $qpc"
    $result = Complete-MiraxArm $sequence $nonce $handle $dispatch
    if (($result.Keys -join ',') -cne 'Nonce,Pid,Hwnd,Arm,Down,Up,Events,Seal,Error,DispatchQpc,Tag,Failure' -or
        $result.Nonce -cne $nonce -or $result.Pid -ne $armed.Pid -or $result.Hwnd -ne $armed.Hwnd -or
        ![object]::ReferenceEquals($result.Arm, $armed.Arm) -or ![object]::ReferenceEquals($result.Down, $sequence.Down) -or
        ![object]::ReferenceEquals($result.Up, $sequence.Up) -or ![object]::ReferenceEquals($result.Seal, $sequence.Seal) -or
        ![object]::ReferenceEquals($result.Events, $sequence.Events) -or $result.Error -or $result.Failure -or
        $result.DispatchQpc -isnot [long] -or $result.DispatchQpc -ne $qpc -or
        $result.Tag -cne (Get-MiraxInputMarker $nonce $armed.Arm.EventId @())) { throw "Unbound $kind CONTACT receipt." }
    $replay = Complete-MiraxArm $sequence $nonce $handle $dispatch
    if ($replay.Tag -or !$replay.Failure) { throw "Accepted repeated $kind dispatch." }
}

$penArm = "ARM $nonce Pen 1 $script:one"
foreach ($bad in @(
    $null, "ARM $otherNonce Pen 1 $script:one", "ARM $($nonce.ToUpperInvariant()) Pen 1 $script:one",
    "ARM $nonce pen 1 $script:one", "ARM $nonce Pen 01 $script:one", "ARM $nonce Pen 0 $script:one",
    "ARM $nonce Pen 8001 $script:one", "ARM $nonce Pen $([char]0xff11) $script:one",
    "ARM $nonce Pen 1 $($script:one.ToUpperInvariant())", "ARM $nonce Pen 1 $($script:one.Substring(1))",
    "ARM $nonce Pen 1 $script:one,$script:two", "ARM $nonce Touch 1 $script:one",
    "ARM $nonce Touch 1 $(($touchDevices[0..8] + $script:one) -join ',')",
    " $penArm", "$penArm`n", "$penArm private-fixture-payload"
)) {
    try { $null = ConvertFrom-MiraxArmRequest $bad $nonce; throw 'Accepted invalid ARM.' }
    catch { if ($_.Exception.Message -cnotlike 'Input: *' -or $_.Exception.Message.Contains('private-fixture-payload')) { throw } }
}

$untouched = New-Sequence
$partial = New-Sequence
Observe $partial (New-Packet Down)
foreach ($invalid in @(
    { New-MiraxArmReceipt $untouched $nonce ([IntPtr]::Zero) },
    { New-MiraxArmReceipt $untouched ($nonce.ToUpperInvariant()) $handle },
    { New-MiraxArmReceipt @{Arm=$untouched.Arm} $nonce $handle },
    { New-MiraxArmReceipt $partial $nonce $handle },
    { New-MiraxArmReceipt $sequence $nonce $handle }
)) {
    try { $null = & $invalid; throw 'Armed without an untouched live observer.' }
    catch { if ($_.Exception.Message -cnotlike 'Input: *') { throw } }
}

foreach ($case in 'stale', 'wrong-id', 'wrong-nonce', 'extra', 'newline', 'leading-zero', 'overflow',
    'eof', 'at-arm', 'at-down', 'unsealed', 'window-lost') {
    $sequence = New-Sequence
    $armed = New-MiraxArmReceipt $sequence $nonce $handle
    Observe $sequence (New-Packet Down)
    Observe $sequence (New-Packet Up)
    if ($case -ceq 'window-lost') {
        $lost = New-Packet WindowLost
        $lost.DeviceSha256 = $script:third
        Observe $sequence $lost
        $sequence.Check($script:arm.AddMilliseconds(12), $script:start + 22)
    }
    if ($case -cne 'unsealed') { $sequence.Finish($script:arm.AddMilliseconds(20), $script:start + 30) }
    $eventId = $armed.Arm.EventId
    $good = "DISPATCH $nonce $eventId $qpc"
    $line = switch ($case) {
        'stale' { $dispatch }
        'wrong-id' { "DISPATCH $nonce $('0' * 32) $qpc" }
        'wrong-nonce' { "DISPATCH $otherNonce $eventId $qpc" }
        'extra' { "$good private-fixture-payload" }
        'newline' { "$good`n" }
        'leading-zero' { "DISPATCH $nonce $eventId 0$qpc" }
        'overflow' { "DISPATCH $nonce $eventId 9223372036854775808" }
        'eof' { $null }
        'at-arm' { "DISPATCH $nonce $eventId $($sequence.Arm.Qpc)" }
        'at-down' { "DISPATCH $nonce $eventId $($sequence.Down.PerformanceCount)" }
        default { $good }
    }
    $result = Complete-MiraxArm $sequence $nonce $handle $line
    if ($result.Tag -or !$result.Failure -or $result.Failure.Contains('private-fixture-payload')) {
        throw "Unsafe terminal receipt for $case."
    }
    if ($case -ceq 'window-lost') {
        $bytes = $result | ConvertTo-Json -Depth 5 -Compress
        $record = $bytes | ConvertFrom-Json -AsHashtable -DateKind String
        if ($result.Failure -cne 'window-lost' -or ![object]::ReferenceEquals($result.Error, $sequence.Error) -or
            $result.Error.Utc -ne $script:arm.AddMilliseconds(10) -or $result.Error.ObservedQpc -ne $script:start + 21 -or
            ($result.Events.Event -join ',') -cne 'Down,Up' -or $bytes.Contains($script:third) -or
            ((($record.Error.Keys | Sort-Object) -join ',') -cne 'ObservedQpc,Reason,Utc')) {
            throw 'Changed or leaked window failure evidence.'
        }
    }
    if ($case -cne 'unsealed' -and (Complete-MiraxArm $sequence $nonce $handle $good).Tag) {
        throw "Credited replacement dispatch after $case."
    }
}
Write-Host 'PASS: Touch and Pen ARM and CONTACT evidence, exact framing, replay refusal and sealed-result consumption'
