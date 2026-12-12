# Offline measurements only. Kotlin owns the verdicts.
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot/Receipt.ps1"
$trace = @{
    complete=$true; avcTruncated=$false; play=@{state='PLAYING';elapsedNs=200;bootNs=2000000000}
    end=@{state='TEARDOWN';elapsedNs=800;bootNs=2600000000}
    exchanges=@(
        @{method='GET_PARAMETER';order=1;cseq=2;query=@('wfd2_video_formats');videoFormats=@{
            wfd2_video_formats='0000 01 0003 0040 0000000020 0000000000 00000000 00 0000 0000 11 0500 02D0'
        }},
        @{method='SET_PARAMETER';order=2;cseq=3;elapsedNs=100;acceptedMode=@{width=1280;height=720;refreshHz=30};audio=@{wfd2_audio_codecs=$true}}
    )
    avcSamples=@(@{selectionOrder=2;elapsedNs=220;lastElapsedNs=500;width=1280;height=720;progressive=$true;
        fixedFrameRate=$true;numUnitsInTick=1;timeScale=60;picStructPresent=$true;picStruct=0;nominalHz=30})
}
$observed = Get-MiraxMedia $trace
if ($observed.streamMode.refreshHz -ne 30 -or $observed.offer.Count -ne 1 -or !$observed.lpcmNegotiated) { throw 'Attributed evidence missing' }
$sample = $trace.avcSamples[0]
$sample.width = 1920
if ((Get-MiraxMedia $trace).streamMode.width -ne 1920) { throw 'Mode contradiction hidden' }
$sample.picStruct = $null
if ($null -ne (Get-MiraxMedia $trace).streamMode) { throw 'Ambiguous pic_struct' }
$sample.picStruct = 0
$sample.selectionOrder = 1
if ($null -ne (Get-MiraxMedia $trace).streamMode) { throw 'Stale selection' }
$sample.selectionOrder = 2
$trace.avcTruncated = $true
if ($null -ne (Get-MiraxMedia $trace).streamMode) { throw 'Truncated observations' }
$trace.avcTruncated = $false
$trace.exchanges[0].query = @()
if ($null -ne (Get-MiraxMedia $trace).streamMode) { throw 'No complete host query' }
'6/6 negotiation observation controls'

$clock = @(
    @{Tag='before-confirm';Before='2026-12-12T14:00:00.001Z';After='2026-12-12T14:00:00.005Z';Uptime='2.00'},
    @{Tag='after-action';Before='2026-12-12T14:00:01.000Z';After='2026-12-12T14:00:01.008Z';Uptime='3.00'}
)
$action = [DateTimeOffset]'2026-12-12T14:00:00.500Z'
if ((Get-MiraxTerminalOrder $trace $clock $action) -ne 'After') { throw 'Expected intentional end ordering' }
if ((Get-MiraxTerminalOrder $trace $clock $action.AddSeconds(0.2)) -ne 'Before') { throw 'Early drop must remain visible' }
if ((Get-MiraxTerminalOrder $trace $clock $action.AddSeconds(0.1)) -ne 'Unknown') { throw 'Overlapping bounds' }
$clock[0].Uptime='3.00'
if ((Get-MiraxTerminalOrder $trace $clock $action) -ne 'Unknown') { throw 'Conflicting clocks' }
'4/4 terminal timing controls'

. "$PSScriptRoot/Retained.ps1"
$nonce = '2c59320e60b94716921deaa57e256fc6'
$marks = @(
    'MARK tick=3 utc=2026-12-12T14:00:03Z color=Cyan tag=b0a93d84f0670a0f bounds=0,0,1280,720 gdi=screen',
    'MARK tick=10 utc=2026-12-12T14:00:10Z color=Magenta tag=af11ce219d2433c7 bounds=0,0,1280,720 gdi=screen'
)
$shots = @(
    @{End='2026-12-12T14:00:04Z';Screen='screen';MarkerHex='b0a93d84f0670a0f';CornersIntact=$true},
    @{End='2026-12-12T14:00:11Z';Screen='screen';MarkerHex='af11ce219d2433c7';CornersIntact=$false}
)
$seen = Get-MiraxReturnedPattern $nonce $marks $shots
if ($seen.Advanced -ne $true -or $seen.CornersIntact -ne $false) { throw 'Picture outcomes must be independent' }
$shots[1].End = '2026-12-12T14:00:09Z'
if ($null -ne (Get-MiraxReturnedPattern $nonce $marks $shots).Advanced) { throw 'Credited a future marker' }
$shots[1].End = '2026-12-12T14:00:11Z'
$shots[1].Screen = 'other'
if ($null -ne (Get-MiraxReturnedPattern $nonce $marks $shots).Advanced) { throw 'Credited the wrong screen' }
if ($null -ne (Get-MiraxReturnedPattern ('1' * 32) $marks $shots).CornersIntact) { throw 'Foreign marks credited' }
'4/4 source binding controls'

# The worker ended before either controller could even start dispatch.
$temp = [IO.Directory]::CreateTempSubdirectory('mirax-lost-')
try {
    'before-end' > "$($temp.FullName)/stop.log"
    if ((Get-MiraxEnd $temp.FullName $trace 42).Order -cne 'Before') { throw 'Lost projection hidden' }
    'attempt' > "$($temp.FullName)/end-attempt.txt"
    if ((Get-MiraxEnd $temp.FullName $trace 42).Order -cne 'Unknown') { throw 'Ambiguous dispatch guessed' }
} finally { $temp.Delete($true) }
'2/2 interrupted leg controls'
foreach ($kind in 'Panel','Windows') {
    $record = [ordered]@{}
    $end = Set-MiraxEnd $record $kind @{ProjectionStopped=$true;InputStopped=$true}
    $end.sinkReady = $true
    $wire = $record | ConvertTo-Json -Compress
    $field = if ($kind -eq 'Panel') { 'panelEnd' } else { 'windowsEnd' }
    if ($wire -cne ('{"' + $field + '":{"projectionStopped":true,"inputStopped":true,"sinkReady":true}}')) { throw "Unexpected wire shape: $wire" }
}
'2/2 v1 end keys'
$previous = @{Trace=@{sequence=1;nonce='first';sessionId='one';end=@{bootNs=100}};End=@{sinkReady=$null}}
$next = @{sequence=2;nonce='next';sessionId='two';play=@{state='PLAYING';bootNs=200}}
Confirm-MiraxNextPlay $previous $next
if ($previous.End.sinkReady -ne $true) { throw 'Next PLAY, not its later shutdown, is the readiness proof' }
$previous.End.sinkReady = $null
$next.nonce = 'first'
$rejected = try { Confirm-MiraxNextPlay $previous $next; $false } catch { $_.Exception.Message -eq 'Unbound follow-up playback' }
if (!$rejected -or $null -ne $previous.End.sinkReady) { throw 'Accepted stale follow-up' }
'2/2 readiness controls'

$origin = '192.0.2.1'
$peer = '192.0.2.5'
$control = [pscustomobject]@{LocalAddress=$origin;LocalPort=7236;RemoteAddress=$peer;RemotePort=48521;
    OwningProcess=32;CreationTimeUtc='2026-12-12T13:59:58Z';State='Established'}
$prior = @{Peer=$peer;StartedUtc='2026-12-12T13:59:59Z';FinishedUtc='2026-12-12T14:00:00Z';Connections=@($control)}
$post = @{Peer=$peer;StartedUtc='2026-12-12T14:00:01Z';FinishedUtc='2026-12-12T14:00:02Z';Connections=@()}
if (!(Test-MiraxControlRetired $control $prior @($post) $action)) { throw 'Stopped RTSP requires no UIBC port' }
$post.Connections = @($control.PSObject.Copy())
if (Test-MiraxControlRetired $control $prior @($post) $action) { throw 'Same control still established' }
$post.Connections[0].RemotePort++
if (Test-MiraxControlRetired $control $prior @($post) $action) { throw 'Live replacement' }
$post.Connections[0].State='CloseWait'
if (Test-MiraxControlRetired $control $prior @($post) $action) { throw 'Half-closed control' }
'4/4 RTSP retirement controls'

# An issued disconnect must stay observable when the post-action sampler stops early.
$temp = [IO.Directory]::CreateTempSubdirectory('mirax-incomplete-')
try {
    $dir = $temp.FullName
    @{Action='Disconnect';Status='Dispatched';DispatchBeginUtc=$action.ToString('o');
        DispatchReturnUtc=$action.AddMilliseconds(5).ToString('o')} | ConvertTo-Json > "$dir/disconnect.json"
    $clock[0].Uptime='2.00'
    $clock[0].Tag='before-disconnect'
    $clock | ForEach-Object { $_ | ConvertTo-Json -Compress } > "$dir/clock.jsonl"
    @{Start=$action.AddSeconds(3).ToString('o');Device="42`nmGroup null`ngroupFormed: false`nMainActivity}"} |
        ConvertTo-Json -Compress > "$dir/sink.jsonl"
    $run = [ordered]@{markerAdvanced=$true}
    $facts = Get-MiraxEnd $dir $trace 42
    $end = Set-MiraxEnd $run Windows $facts
    if ($facts.Order -cne 'After' -or !$run.markerAdvanced -or !$run.Contains('windowsEnd') -or
        $null -ne $end.projectionStopped -or $null -ne $end.inputStopped) { throw 'Missing topology hid dispatch or proved retirement' }
    'VERDICT result=FAIL reason=no-miracast-path count=2' > "$dir/after-end-topology.log"
    if ($null -ne (Get-MiraxEnd $dir $trace 42).ProjectionStopped) { throw 'Missing link samples credited' }
} finally { $temp.Delete($true) }
'2/2 incomplete post-action controls'
