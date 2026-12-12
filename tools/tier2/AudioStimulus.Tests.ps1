# Compile and exercise only the offline generator, format, queue, and guard fixtures.
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot/AudioStimulus.ps1"
Initialize-MiraxAudioStimulusNative

function Assert-Fact($Condition, [string]$Message) {
    if (-not $Condition) { throw $Message }
}

function Assert-Rejected([scriptblock]$Action, [string]$Message) {
    $rejection = $null
    try { $null = & $Action } catch { $rejection = $_.Exception.GetBaseException().Message }
    Assert-Fact ($rejection -ceq $Message) "Expected rejection: $Message"
}

$native = [MiraxTier2AudioStimulusNative]
$staticPrivate = [Reflection.BindingFlags]'NonPublic, Static'
$readFormat = $native.GetMethod('ReadFrameBytes', $staticPrivate)
$generate = $native.GetMethod('BuildSequence', $staticPrivate)
$planWrite = $native.GetMethod('PlanWrite', $staticPrivate)
$clockReached = $native.GetMethod('ClockReachedEnd', $staticPrivate)
$verifyDevice = $native.GetMethod('RequireExactRenderDevice', $staticPrivate)

function Read-FixtureFormat {
    param([int]$Tag = 0xFFFE, [int]$Bits = 16, [int]$Rate = 48000, [int]$Channels = 2,
        [int]$Align = ($Bits * $Channels / 8), [int]$Average = ($Rate * $Align),
        [int]$Extra = 22, [int]$ValidBits = $Bits, [int]$Mask = 3,
        [guid]$Subtype = '00000001-0000-0010-8000-00AA00389B71')

    $bytes = [byte[]]::new(40)
    [BitConverter]::GetBytes([uint16]$Tag).CopyTo($bytes, 0)
    [BitConverter]::GetBytes([uint16]$Channels).CopyTo($bytes, 2)
    [BitConverter]::GetBytes($Rate).CopyTo($bytes, 4)
    [BitConverter]::GetBytes($Average).CopyTo($bytes, 8)
    [BitConverter]::GetBytes([uint16]$Align).CopyTo($bytes, 12)
    [BitConverter]::GetBytes([uint16]$Bits).CopyTo($bytes, 14)
    [BitConverter]::GetBytes([uint16]$Extra).CopyTo($bytes, 16)
    [BitConverter]::GetBytes([uint16]$ValidBits).CopyTo($bytes, 18)
    [BitConverter]::GetBytes($Mask).CopyTo($bytes, 20)
    $Subtype.ToByteArray().CopyTo($bytes, 24)
    $pointer = [Runtime.InteropServices.Marshal]::AllocCoTaskMem($bytes.Length)
    try {
        [Runtime.InteropServices.Marshal]::Copy($bytes, 0, $pointer, $bytes.Length)
        $readFormat.Invoke($null, @($pointer))
    } finally {
        [Runtime.InteropServices.Marshal]::FreeCoTaskMem($pointer)
    }
}

Assert-Fact ((Read-FixtureFormat) -eq 4) 'Extensible stereo PCM16 must be accepted.'
Assert-Fact ((Read-FixtureFormat -Bits 32 -Subtype '00000003-0000-0010-8000-00AA00389B71') -eq 8) 'Extensible stereo float32 must be accepted.'
Assert-Fact ((Read-FixtureFormat -Tag 1 -Extra 0) -eq 4) 'Plain stereo PCM16 must be accepted.'
Assert-Fact ((Read-FixtureFormat -Tag 3 -Bits 32 -Extra 0) -eq 8) 'Plain stereo float32 must be accepted.'
$badFormat = 'The WASAPI mix format is not supported.'
Assert-Rejected { Read-FixtureFormat -Rate 44100 } $badFormat
Assert-Rejected { Read-FixtureFormat -Channels 1 } $badFormat
Assert-Rejected { Read-FixtureFormat -Bits 24 } $badFormat
Assert-Rejected { Read-FixtureFormat -Bits 32 } $badFormat
Assert-Rejected { Read-FixtureFormat -Tag 3 -Extra 0 } $badFormat
Assert-Rejected { Read-FixtureFormat -Align 8 } $badFormat
Assert-Rejected { Read-FixtureFormat -Average 192001 } $badFormat
Assert-Rejected { Read-FixtureFormat -ValidBits 15 } $badFormat
Assert-Rejected { Read-FixtureFormat -Mask 0 } $badFormat
Assert-Rejected { Read-FixtureFormat -Extra 21 } $badFormat
Assert-Rejected { Read-FixtureFormat -Extra 23 } $badFormat
Assert-Rejected { Read-FixtureFormat -Subtype ([guid]::Empty) } $badFormat
Assert-Rejected { $readFormat.Invoke($null, @([IntPtr]::Zero)) } $badFormat
Write-Host 'ok: exact mix formats and refusals'

foreach ($width in @(4, 8)) {
    [byte[]]$samples = $generate.Invoke($null, @($width))
    [byte[]]$repeat = $generate.Invoke($null, @($width))
    Assert-Fact ($samples.Length -eq 144000 * $width) 'The sequence must contain exactly 144000 stereo frames.'
    Assert-Fact ([Linq.Enumerable]::SequenceEqual[byte]($samples, $repeat)) 'Generation must be deterministic.'
    for ($frame = 0; $frame -lt 144000; $frame++) {
        $offset = $frame * $width
        if ($frame -ge 48000 -and $frame -lt 96000) {
            $bits = if ($width -eq 4) { [BitConverter]::ToInt32($samples, $offset) } else { [BitConverter]::ToInt64($samples, $offset) }
            if ($bits -ne 0) { throw "Quiet frame $frame is not exact zero in both channels." }
            continue
        }
        $hz = if ($frame -lt 48000) { 750 } else { 1250 }
        $expected = 0.034 * [Math]::Sin([Math]::Tau * $hz * (($frame % 48000) / 48000.0))
        if ($width -eq 4) {
            $left = [BitConverter]::ToInt16($samples, $offset) / 32768.0
            $right = [BitConverter]::ToInt16($samples, $offset + 2) / 32768.0
            $tolerance = 0.5 / 32768.0 + 1e-12
        } else {
            $left = [BitConverter]::ToSingle($samples, $offset)
            $right = [BitConverter]::ToSingle($samples, $offset + 4)
            $tolerance = 1e-8
        }
        if (-not ([Math]::Abs($left - $expected) -le $tolerance -and $left -eq $right -and [Math]::Abs($left) -le 0.035)) {
            throw "Incorrect $hz Hz stereo signal or peak at frame $frame."
        }
    }
}
Write-Host 'ok: deterministic 750 Hz / exact zero / 1250 Hz, 48000 frames each, stereo peak at most 0.035'

Assert-Fact ($planWrite.Invoke($null, @(0, [uint32]0, 4800)) -eq 4800) 'Initial queue must be capped at 100 ms.'
Assert-Fact ($planWrite.Invoke($null, @(4800, [uint32]3000, 4800)) -eq 1800) 'Only refill available queue space.'
Assert-Fact ($planWrite.Invoke($null, @(143950, [uint32]3000, 4800)) -eq 50) 'Do not pad the final write.'
Assert-Fact ($planWrite.Invoke($null, @(144000, [uint32]0, 4800)) -eq 0) 'Never append frames after the sequence.'
Assert-Rejected { $planWrite.Invoke($null, @(4800, [uint32]0, 4800)) } 'The WASAPI render queue underrun was observed.'
Assert-Rejected { $planWrite.Invoke($null, @(4800, [uint32]4801, 4800)) } 'The WASAPI render padding is invalid.'
Assert-Fact (-not $clockReached.Invoke($null, @(1, [uint64]144000, [uint64]144000))) 'S_FALSE does not prove consumption.'
Assert-Fact (-not $clockReached.Invoke($null, @(0, [uint64]143999, [uint64]144000))) 'An incomplete clock position does not prove consumption.'
Assert-Fact ($clockReached.Invoke($null, @(0, [uint64]144000, [uint64]144000))) 'A reliable clock must reach the complete sequence.'
Assert-Rejected { $clockReached.Invoke($null, @(-1, [uint64]144000, [uint64]144000)) } 'WASAPI IAudioClock.GetPosition failed (0xFFFFFFFF).'
Write-Host 'ok: bounded queue, underrun rejection, and clock evidence gate'

$fixtureId = '{0.0.0.00000000}.{12345678-1234-1234-1234-1234567890AB}'
$badDevice = 'The WASAPI endpoint is not the exact render device.'
$null = $verifyDevice.Invoke($null, @($fixtureId, $fixtureId, 0))
Assert-Rejected { $verifyDevice.Invoke($null, @($fixtureId, $fixtureId.ToLowerInvariant(), 0)) } $badDevice
Assert-Rejected { $verifyDevice.Invoke($null, @($fixtureId, $fixtureId, 1)) } $badDevice

# Exercise the real pipes, deadlines, and process ownership with harmless worker bodies.
function Invoke-MiraxAudioStimulusRender { throw 'In-process rendering is forbidden in offline tests.' }
$realStart = (Get-Command Start-MiraxAudioStimulusProcess).ScriptBlock
$script:events = [Collections.Generic.List[string]]::new()
$script:observer = $null
$script:body = $null
$hash = [Convert]::ToHexString([Security.Cryptography.SHA256]::HashData([Text.Encoding]::UTF8.GetBytes($fixtureId)))
$workerPrefix = @'
[Console]::WriteLine('READY')
$reader = [IO.StreamReader]::new([Console]::OpenStandardInput(), [Text.Encoding]::UTF8)
$deadline = [long]$reader.ReadLine()
$id = $reader.ReadLine()
if ([Threading.Thread]::CurrentThread.GetApartmentState() -ne 'STA' -or
    $deadline -le [Diagnostics.Stopwatch]::GetTimestamp() -or
    [Convert]::ToHexString([Security.Cryptography.SHA256]::HashData([Text.Encoding]::UTF8.GetBytes($id))) -cne '__HASH__') { exit 42 }
'@.Replace('__HASH__', $hash)
$successLine = "[Console]::WriteLine('OK 1970-01-01T00:00:01.0000000Z 1970-01-01T00:00:04.0000000Z 750 1250 48000 48000 48000 144000 True')"
$nativeFailure = 'WASAPI IAudioClient.Start failed (0x88890004).'
function Start-MiraxAudioStimulusProcess([string]$Command) {
    Assert-Fact (-not $Command.Contains($fixtureId, [StringComparison]::Ordinal)) 'The bootstrap must not contain the endpoint ID.'
    $script:events.Add('launch')
    # A null body uses the real bootstrap only in the guard-refusal case: no ID is sent.
    $worker = & $realStart $(if ($null -eq $script:body) { $Command } else { $script:body })
    $script:observer = [Diagnostics.Process]::GetProcessById($worker.Id)
    $null = $script:observer.Handle
    $worker
}

function Assert-WorkerExited([string]$Events) {
    try {
        Assert-Fact (($script:events -join ',') -ceq $Events) 'Unexpected guard count, launch count, or order.'
        Assert-Fact ($script:observer.HasExited) 'The owned worker must be reaped before returning.'
    } finally {
        $script:observer.Dispose()
        $script:observer = $null
        $script:events.Clear()
    }
}

$script:fixtureUtc = $null
function Get-MiraxAudioStimulusUtcNow {
    if ($null -eq $script:fixtureUtc) { return [DateTimeOffset]::UtcNow }
    $script:fixtureUtcAt = [Diagnostics.Stopwatch]::GetTimestamp()
    $script:fixtureUtc
}

$legEnd = [DateTimeOffset]::UnixEpoch.AddMinutes(1)
$tooLate = 'Audio stimulus requires at least three seconds before EndUtc.'
$script:body = "$workerPrefix`n$successLine`nexit 0"
foreach ($remainingSeconds in @(-1, 2)) {
    $script:fixtureUtc = $legEnd.AddSeconds(-20)
    $rejection = $null
    $records = @(try {
        Invoke-MiraxAudioStimulusProcess $fixtureId {
            $script:events.Add('guard')
            $script:fixtureUtc = $legEnd.AddSeconds($remainingSeconds)
        } '' -EndUtc $legEnd
    } catch { $rejection = $_.Exception.GetBaseException().Message })
    Assert-Fact ($records.Count -eq 0) "The fake worker received the ID with $remainingSeconds seconds left."
    Assert-Fact ($rejection -ceq $tooLate) 'A non-throwing check that leaves too little time must fail closed.'
    Assert-Fact ($script:observer.ExitCode -ne 0) 'The fake worker must not exit successfully after a late check.'
    Assert-WorkerExited 'launch,guard'
}

# Return the exact wire deadline in a fixture timestamp, not an estimate from the child's wake time.
$script:body = "$workerPrefix`n" + @'
$wire = [datetime]::UnixEpoch.AddTicks($deadline)
[Console]::WriteLine("OK $($wire.ToString('o')) $($wire.AddSeconds(3).ToString('o')) 750 1250 48000 48000 48000 144000 True")
exit 0
'@
$script:fixtureUtc = $legEnd.AddSeconds(-20)
$capped = Invoke-MiraxAudioStimulusProcess $fixtureId {
    $script:events.Add('guard')
    if (-not $script:observer.HasExited) {
        $script:fixtureUtc = $legEnd.AddSeconds(-4)
        $script:guardAt = [Diagnostics.Stopwatch]::GetTimestamp()
    }
} '' -EndUtc $legEnd
$wireDeadline = ([DateTimeOffset]::ParseExact($capped.StartUtc, 'o', [cultureinfo]::InvariantCulture) - [DateTimeOffset]::UnixEpoch).Ticks
$fourSeconds = 4 * [Diagnostics.Stopwatch]::Frequency
Assert-Fact ($wireDeadline -ge ($script:guardAt + $fourSeconds) -and
    $wireDeadline -le ($script:fixtureUtcAt + $fourSeconds)) 'The worker must receive the four-second UTC cap sampled after the check.'
Assert-WorkerExited 'launch,guard,guard'
$script:fixtureUtc = $script:body = $null
Write-Host 'ok: leg end blocks late stdin and caps the wire deadline after the check'

$validEnd = [DateTimeOffset]::UtcNow.AddMinutes(2)
$badId = 'An explicit WASAPI endpoint ID is required.'
foreach ($value in @($null, '', ' ', " $fixtureId", "$fixtureId`0tail", (, $fixtureId))) {
    Assert-Rejected { Invoke-MiraxAudioStimulus -EndpointId $value -EndUtc $validEnd -CheckLink { $script:events.Add('guard') } } $badId
}
Assert-Rejected { Invoke-MiraxAudioStimulus -EndpointId $fixtureId -EndUtc $validEnd } 'A trusted CheckLink scriptblock is required.'
Assert-Rejected { Invoke-MiraxAudioStimulus -EndpointId $fixtureId -EndUtc $validEnd -CheckLink 'not a scriptblock' } 'A trusted CheckLink scriptblock is required.'
$badEnd = 'Audio stimulus requires an explicit DateTimeOffset EndUtc.'
Assert-Rejected { Invoke-MiraxAudioStimulus -EndpointId $fixtureId -CheckLink { $script:events.Add('guard') } } $badEnd
Assert-Rejected { Invoke-MiraxAudioStimulus -EndpointId $fixtureId -EndUtc $validEnd.ToString('o') -CheckLink { $script:events.Add('guard') } } $badEnd
Assert-Fact ($script:events.Count -eq 0) 'Invalid arguments must not launch a worker or call a guard.'

Assert-Rejected { Invoke-MiraxAudioStimulus -EndpointId $fixtureId -EndUtc $validEnd -CheckLink {
    $script:events.Add('guard')
    throw $fixtureId
} } 'Audio stimulus link check failed before activation.'
Assert-WorkerExited 'launch,guard'

$script:body = "$workerPrefix`n$successLine`nexit 0"
$script:postRejection = $null
$partial = @(& {
    try {
        Invoke-MiraxAudioStimulus -EndpointId $fixtureId -EndUtc $validEnd -CheckLink {
            $script:events.Add('guard')
            Write-Warning $fixtureId
            $fixtureId
            if ($script:observer.HasExited) { throw $fixtureId }
        }
    } catch { $script:postRejection = $_.Exception.GetBaseException().Message }
} *>&1)
Assert-Fact ($script:postRejection -ceq 'Audio stimulus link check failed after playback.') 'The second guard must reject success and redact the ID.'
Assert-Fact ($partial.Count -eq 0) 'A failed post-check must not publish any record or guard output.'
Assert-WorkerExited 'launch,guard,guard'

$records = @(& {
    Invoke-MiraxAudioStimulus -EndpointId $fixtureId -EndUtc $validEnd -CheckLink {
        $script:events.Add('guard')
        Write-Warning $fixtureId
        $fixtureId
    }
} *>&1)
Assert-Fact ($records.Count -eq 1) 'Only one scalar result may be emitted.'
$result = $records[0]
Assert-Fact ($result.StartUtc -ceq '1970-01-01T00:00:01.0000000Z' -and $result.EndUtc -ceq '1970-01-01T00:00:04.0000000Z') 'Receipt timestamps must be UTC round-trip strings.'
Assert-Fact ($result.AHz -eq 750 -and $result.BHz -eq 1250 -and $result.Rate -eq 48000 -and
    $result.ToneFrames -eq 48000 -and $result.QuietFrames -eq 48000 -and $result.RenderedFrames -eq 144000 -and
    $result.Succeeded -eq $true) 'Unexpected numeric receipt fields.'
Assert-Fact (@($result.PSObject.Properties).Count -eq 9) 'Receipt must not include endpoint or other fields.'
Assert-WorkerExited 'launch,guard,guard'

$script:body = "$workerPrefix`n[Console]::WriteLine('FAIL $nativeFailure')`nexit 1"
Assert-Rejected { Invoke-MiraxAudioStimulus -EndpointId $fixtureId -EndUtc $validEnd -CheckLink { $script:events.Add('guard') } } "The audio stimulus worker failed. $nativeFailure"
Assert-WorkerExited 'launch,guard'

$script:body = "$workerPrefix`n" + @'
[Console]::WriteLine("FAIL WASAPI IAudioClient.Start failed (0x88890004). $id")
[Console]::Error.WriteLine($id)
exit 1
'@
Assert-Rejected { Invoke-MiraxAudioStimulus -EndpointId $fixtureId -EndUtc $validEnd -CheckLink { $script:events.Add('guard') } } 'The audio stimulus worker failed.'
Assert-WorkerExited 'launch,guard'

$script:body = "$workerPrefix`n$($successLine.Replace('144000', '143999'))`nexit 0"
Assert-Rejected { Invoke-MiraxAudioStimulus -EndpointId $fixtureId -EndUtc $validEnd -CheckLink { $script:events.Add('guard') } } 'The audio stimulus worker returned an invalid receipt.'
Assert-WorkerExited 'launch,guard'

$script:body = '[Threading.Thread]::Sleep(60000)'
Assert-Rejected { Invoke-MiraxAudioStimulusProcess $fixtureId { $script:events.Add('guard') } '' -EndUtc $validEnd -ReadyMs 250 } 'The audio stimulus worker did not become ready.'
Assert-WorkerExited 'launch'

$script:body = "$workerPrefix`n[Console]::WriteLine('FAIL $nativeFailure')`n[Threading.Thread]::Sleep(60000)"
$timer = [Diagnostics.Stopwatch]::StartNew()
Assert-Rejected { Invoke-MiraxAudioStimulusProcess $fixtureId { $script:events.Add('guard') } '' -EndUtc $validEnd -RenderMs 3500 } "The audio stimulus worker deadline expired. $nativeFailure"
Assert-WorkerExited 'launch,guard'
Assert-Fact ($timer.Elapsed.TotalSeconds -lt 18) 'Timeout must terminate the child without waiting for its sleep.'
Write-Host 'ok: real STA child handoff, exact stdin, receipt validation, redaction, guard cleanup, and bounded reap (no COM or audio)'
