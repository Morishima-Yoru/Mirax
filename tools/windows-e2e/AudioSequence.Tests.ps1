# Offline receipt boundary: accepted 20 ms windows in device boot time, not sound inferred from elapsed time.
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot/Receipt.ps1"
$nonce = '0123456789abcdef0123456789abcdef'
$clock = @(
    @{Tag='before-audio';Before='2026-12-12T14:00:00.001Z';After='2026-12-12T14:00:00.005Z';Uptime='100.00'},
    @{Tag='after-audio';Before='2026-12-12T14:00:09.000Z';After='2026-12-12T14:00:09.008Z';Uptime='109.00'}
)
$stimulus = @{StartUtc='2026-12-12T14:00:02.000Z';EndUtc='2026-12-12T14:00:05.010Z';AHz=750;BHz=1250;
    Rate=48000;ToneFrames=48000;QuietFrames=48000;RenderedFrames=144000;Succeeded=$true;Nonce=$nonce;
    EndpointSha256='a'*64;MonitorSha256='b'*64;ParentSha256='c'*64}
$first = @{kind='A';firstBootNs=102220000000L;lastBootNs=103160000000L;windows=48;maxGapNs=20000000L}
$quiet = @{kind='QUIET';firstBootNs=103220000000L;lastBootNs=104160000000L;windows=48;maxGapNs=20000000L}
$last = @{kind='B';firstBootNs=104220000000L;lastBootNs=105160000000L;windows=48;maxGapNs=20000000L}
$trace = @{complete=$true;nonce=$nonce;play=@{state='PLAYING';bootNs=95000000000L};end=@{bootNs=111000000000L};
    exchanges=@(@{method='SET_PARAMETER';audio=@{wfd2_audio_codecs=$true}});
    pcm=@{valid=$true;truncated=$false;runs=@($first,$quiet,$last)}}
function Check($Expected, $Reason) {
    $actual = Get-MiraxAudioSequence $trace $stimulus $clock
    if ($Expected -ne $actual -or ($null -eq $Expected) -ne ($null -eq $actual)) { throw "$Reason returned '$actual'" }
}
Check $true 'Known sequence'
$first.kind='B'; $last.kind='A'
Check $false 'Reversed tones'
$first.kind='A'; $last.kind='B'
$trace.pcm.runs=@($first,$last)
Check $null 'Gap instead of accepted quiet frames'
$trace.pcm.runs=@($first,$quiet,$last)
$quiet.windows=2
Check $null 'Insufficient quiet frames'
$quiet.windows=48
$quiet.firstBootNs=104100000000L; $quiet.lastBootNs=105040000000L
$last.firstBootNs=105060000000L; $last.lastBootNs=106000000000L
Check $null '940 ms gap before a complete quiet run'
$quiet.firstBootNs=103220000000L; $quiet.lastBootNs=104160000000L
$last.firstBootNs=104220000000L; $last.lastBootNs=105160000000L
$first.maxGapNs=300000000L
Check $null 'Internal gap in a tone run'
$first.maxGapNs=20000000L
$trace.pcm.valid=$false
Check $null 'Unattributed sender'
$trace.pcm.valid=$true
$trace.pcm.truncated=$true
Check $null 'Partial coverage'
$trace.pcm.truncated=$false
$stimulus.RenderedFrames--
Check $null 'Incomplete playback'
$stimulus.RenderedFrames++
$stimulus.Nonce='1'*32
Check $null 'Different session'
$stimulus.Nonce=$nonce
$clock[0].Uptime='101.00'
Check $null 'Inconsistent clocks'
$clock[0].Uptime='100.00'
$stimulus.StartUtc='2026-12-12T14:00:05Z'; $stimulus.EndUtc='2026-12-12T14:00:08Z'
Check $null 'Old audio'
'12/12 audio attribution controls'

. "$PSScriptRoot/Retained.ps1"
$wire = '12-12 23:54:05.844  2807  2807 I MiraxSink: RTSP << SET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0 | CSeq: 3 |  | wfd2_audio_codecs: LPCM 00000002 00 | more'
if (!(Test-MiraxLpcmSelection @($wire) 2807)) { throw 'Missing LPCM selection' }
foreach ($bad in $wire.Replace(' 2807  2807', ' 2808  2807'), $wire.Replace('<< SET_PARAMETER','>> SET_PARAMETER'),
    $wire.Replace('00000002','00000001'), $wire.Replace('00 | more','00, AAC 00000001 00 | more')) {
    if (Test-MiraxLpcmSelection @($bad) 2807) { throw 'Not one current 48 kHz LPCM selection' }
}
if (Test-MiraxLpcmSelection @($wire,$wire) 2807) { throw 'Ambiguous LPCM selection' }
'6/6 live precondition controls'

$binding = @{EndpointId='fixture';MonitorSha256='b'*64;ParentSha256='c'*64;EndpointSha256='a'*64}
if (!(Test-MiraxAudioBinding $binding $binding.Clone())) { throw 'Stable endpoint rejected' }
foreach ($field in $binding.Keys) {
    $changed = $binding.Clone()
    $changed[$field] = 'different'
    if (Test-MiraxAudioBinding $binding $changed) { throw "Unverified $field changed" }
}
if (Test-MiraxAudioBinding $binding $null) { throw 'Missing endpoint accepted' }
'6/6 endpoint recheck controls'

# A missing post-playback time bracket must not erase the successful renderer observation.
$dir = [IO.Directory]::CreateTempSubdirectory('mirax-audio-').FullName
try {
    $stimulus.StartUtc='2026-12-12T14:00:02.000Z'; $stimulus.EndUtc='2026-12-12T14:00:05.010Z'
    $stimulus.EndpointId = $binding.EndpointId
    $clockFailure = $null
    try {
        Save-MiraxAudioReceipt $dir ([pscustomobject]$stimulus) $binding $nonce { throw 'Clock unavailable' }
    } catch { $clockFailure = $_.Exception.Message }
    if ($clockFailure -cne 'Clock unavailable') { throw "Wrong post-playback failure: $clockFailure" }
    $saved = Get-Content -LiteralPath "$dir/audio.json" -Raw | ConvertFrom-Json -DateKind String
    if ($saved.EndpointId -or $saved.Nonce -cne $nonce -or $saved.RenderedFrames -ne 144000 -or
        $saved.StartUtc -cne $stimulus.StartUtc -or $saved.EndUtc -cne $stimulus.EndUtc) { throw 'Missing or unsafe receipt' }
    if ($null -ne (Get-MiraxAudioSequence $trace $saved @($clock[0]))) { throw 'Missing clock got credit' }
    if ($true -ne (Get-MiraxAudioSequence $trace $saved $clock)) { throw 'Saved receipt did not round trip' }
} finally {
    [IO.File]::Delete("$dir/audio.json")
    [IO.Directory]::Delete($dir)
}
'Post-clock failure preserves redacted evidence without credit'
