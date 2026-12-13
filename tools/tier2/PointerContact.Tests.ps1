# Exercise the observed packet boundary without creating a window or sending input.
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
    $packet.ReadOk = $packet.TargetMatches = $packet.DownVerified = $true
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

foreach ($kind in 'Touch', 'Pen') {
    $sequence = New-Sequence $kind
    $down = New-Packet Down $kind
    $up = New-Packet Up $kind
    Observe $sequence $down
    Observe $sequence (New-Packet Update $kind)
    Observe $sequence $up
    if ($sequence.Complete) { throw 'An UP alone must not authorize a marker before retirement.' }
    if (Get-MiraxContactMarker $sequence $nonce ($script:start + 1) $tags) { throw 'Premature marker.' }
    Observe $sequence (New-Packet CaptureLost $kind)
    $sequence.Finish($script:arm.AddMilliseconds(20), $script:start + 30)
    Observe $sequence $down
    if (!$sequence.Complete -or $sequence.Arm.Utc -ne $script:arm -or $sequence.Arm.Kind -cne $kind -or
        $sequence.Down.DeviceSha256 -cne $script:one -or $sequence.Down.X -ne $down.X -or
        $sequence.Up.Id -ne $sequence.Down.Id -or $sequence.Up.PerformanceCount -le $sequence.Down.PerformanceCount) {
        throw "Clean $kind sequence or immutable records failed."
    }
    $tag = Get-MiraxContactMarker $sequence $nonce ($script:start + 1) $tags
    if ($sequence.Arm.EventId -cnotmatch '\A[a-f0-9]{32}\z' -or
        $tag -cne (Get-MiraxInputMarker $nonce $sequence.Arm.EventId $tags)) { throw 'Wrong event tag.' }
    if (Get-MiraxContactMarker $sequence $nonce ($script:start + 1) $tags) { throw 'Duplicate marker.' }
    $tags.Add($tag)
    foreach ($field in 'Type','X','Y','PredictedX','PredictedY') {
        if ($sequence.Down.$field -ne $down.$field -or $sequence.Up.$field -ne $up.$field) {
            throw "The $kind samples changed observed $field."
        }
    }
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
    if ($sequence.Down) { throw 'Rejected DOWN produced a record.' }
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

foreach ($recordType in [MiraxPointerContact+ArmRecord], [MiraxPointerContact+Sample], [MiraxPointerContact+FailureRecord]) {
    if ($recordType.GetProperties().Where({ $_.CanWrite }).Count) { throw "Writable record: $recordType" }
}

Write-Host 'PASS: pinned single compilation, observed tool and coordinates, callback clock order, stale time, terminal flags, overlap and cleanup; no HWND or native input calls'
