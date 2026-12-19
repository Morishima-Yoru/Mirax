# Offline measurements only. Kotlin owns the verdicts.
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot/Receipt.ps1"
$trace = @{
    complete=$true; avcTruncated=$false; play=@{state='PLAYING';elapsedNs=200;bootNs=2000000000}
    end=@{state='TEARDOWN';elapsedNs=800;bootNs=2600000000}
    exchanges=@(
        @{method='GET_PARAMETER';order=1;cseq=2;query=@('wfd_video_formats','wfd2_video_formats','microsoft_video_formats');videoFormats=@{
            wfd_video_formats='00 01 03 40 00000020 00000000 00000000 00 0000 0000 11 0500 02D0'
            wfd2_video_formats='00 01 04 0040 000000000020 000000000000 000000000000 00 0000 0000 00, 01 01 0040 000000000020 000000000000 000000000000 00 0000 0000 00 00'
            microsoft_video_formats='000000000000'
            microsoft_custom_video_formats='none'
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

# A complete host query and subsequent standard choice, not our appended literal, establish the fallback.
$sample.width = 1280
$m3,$m4 = $trace.exchanges
$m3.elapsedNs = 50
$m3.query = @('wfd_video_formats','wfd2_video_formats','microsoft_video_formats')
$m3.videoFormats.wfd2_video_formats = '00 01 04 0040 000000000020 000000000000 000000000000 00 0000 0000 00, 01 01 0040 000000000020 000000000000 000000000000 00 0000 0000 00 00'
$m3.videoFormats.wfd_video_formats = '00 01 03 40 00000020 00000000 00000000 00 0000 0000 11 0600 03C0'
$m3.videoFormats.microsoft_custom_video_formats = '0600 03C0 001E'
$m4.videoFormats = @{wfd2_video_formats='00 01 04 0040 000000000020 000000000000 000000000000 00 0000 0000 00 00'}
$custom = Get-MiraxMedia $trace -CustomMode
if ($custom.customRequested.width -ne 1536 -or $custom.customRequested.height -ne 960 -or
    $custom.customRequested.refreshHz -ne 30 -or $custom.customOffered -ne $false -or $custom.offer.Count -ne 2 -or
    $custom.preferredMode.width -ne 1280 -or $custom.m4Selection.width -ne 1280 -or $custom.streamMode.width -ne 1280 -or
    'microsoft_custom_video_formats' -in $custom.m3Query) { throw 'Sink literal was mistaken for host support or lost the fallback' }
$m3.query += 'microsoft_custom_video_formats'
$declined = Get-MiraxMedia $trace -CustomMode
if (!$declined.customOffered -or $declined.preferredMode.width -ne 1536 -or $declined.m4Selection.width -ne 1280) {
    throw 'Host requested the extension but chose the fallback'
}
$fallback = $m4.acceptedMode
$m4.videoFormats = @{microsoft_custom_video_formats='0600 03C0 001E'}
$m4.acceptedMode = @{width=1536;height=960;refreshHz=30}
$chosen = Get-MiraxMedia $trace -CustomMode
if (!$chosen.customOffered -or $chosen.m4Selection.width -ne 1536 -or $chosen.streamMode.width -ne 1280) {
    throw 'Actual AVC contradiction hidden by requested dimensions'
}
$sample.width=1536; $sample.height=960
$chosen = Get-MiraxMedia $trace -CustomMode
if ($chosen.streamMode.width -ne 1536 -or $chosen.streamMode.height -ne 960) { throw 'Custom AVC sample missing' }
$m3.query = $m3.query[0..2]
if ($null -ne (Get-MiraxMedia $trace -CustomMode).customOffered) { throw 'Contradictory M4 cannot authorize a waiver' }
$m4.acceptedMode = $fallback
$m4.videoFormats = @{}
if ($null -ne (Get-MiraxMedia $trace -CustomMode).customOffered) { throw 'Missing M4 wire evidence' }
$m4.videoFormats = @{wfd2_video_formats='00 01 04 0040 000000000020 000000000000 000000000000 00 0000 0000 00 00'}
$trace.exchanges += @{method='GET_PARAMETER';query=@('microsoft_custom_video_formats')}
if ($null -ne (Get-MiraxMedia $trace -CustomMode).customOffered) { throw 'Later host query hidden' }
$trace.exchanges = @($m3,$m4)
$m4.videoFormats.microsoft_video_formats = '000000000001'
if ($null -ne (Get-MiraxMedia $trace -CustomMode).customOffered) { throw 'Conflicting fixed-format selection got a waiver' }
$m4.videoFormats.Remove('microsoft_video_formats')
$bitmap = $m4.videoFormats.wfd2_video_formats
$m4.videoFormats.wfd2_video_formats = $bitmap.Replace('000000000020','000000000021')
if ($null -ne (Get-MiraxMedia $trace -CustomMode).customOffered) { throw 'Multiple bitmap choices got a waiver' }
$sample.width=1280; $sample.height=720
$m4.videoFormats.wfd2_video_formats = $bitmap.Replace('000000000020','000000000040')
$m4.acceptedMode = @{width=1280;height=720;refreshHz=60}
$wrong = Get-MiraxMedia $trace -CustomMode
if ($null -ne $wrong.customOffered -or $wrong.m4Selection.refreshHz -ne 60 -or $wrong.streamMode.refreshHz -ne 30) {
    throw 'Unadvertised single mode lost the actual stream or got a waiver'
}
$m3.query += 'microsoft_custom_video_formats'
$wrong = Get-MiraxMedia $trace -CustomMode
if (!$wrong.customOffered -or $wrong.preferredMode.width -ne 1536 -or $wrong.m4Selection.refreshHz -ne 60 -or
    $wrong.streamMode.refreshHz -ne 30) { throw 'Single bit 6 choice must preserve the AVC contradiction' }
$m4.videoFormats = @{microsoft_custom_video_formats='0600 03C0 001E, 0500 02D0 001E'}
$m4.acceptedMode = $chosen.m4Selection
if ($null -ne (Get-MiraxMedia $trace -CustomMode).customOffered) { throw 'Two literal selections got credit' }
$m4.videoFormats = @{wfd2_video_formats=$bitmap}
$m4.acceptedMode = $fallback
$m3.query = $m3.query[0..2]
$m3.videoFormats.microsoft_custom_video_formats='none'
if ($null -ne (Get-MiraxMedia $trace -CustomMode).customOffered) { throw 'Missing custom offer' }
$m3.videoFormats.microsoft_custom_video_formats='0600 03C0 001E'
$m3.query = @()
$missing = Get-MiraxMedia $trace -CustomMode
if ($null -ne $missing.customOffered -or !$missing.customRequested) { throw 'No complete custom query' }
'14/14 custom observation controls'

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
$shots[1].CornersIntact = $null
if ($null -ne (Get-MiraxReturnedPattern $nonce $marks $shots).CornersIntact) { throw 'Incomplete geometry credited' }
$shots[1].End = '2026-12-12T14:00:09Z'
if ($null -ne (Get-MiraxReturnedPattern $nonce $marks $shots).Advanced) { throw 'Credited a future marker' }
$shots[1].End = '2026-12-12T14:00:11Z'
$shots[1].Screen = 'other'
if ($null -ne (Get-MiraxReturnedPattern $nonce $marks $shots).Advanced) { throw 'Credited the wrong screen' }
if ($null -ne (Get-MiraxReturnedPattern ('1' * 32) $marks $shots).CornersIntact) { throw 'Foreign marks credited' }
'5/5 source binding controls'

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

# Exercise the leg's clock boundary without loading the live driver or starting adb.
& {
    $tokens = $errors = $null
    $leg = [Management.Automation.Language.Parser]::ParseFile("$PSScriptRoot/Invoke-Leg.ps1", [ref]$tokens, [ref]$errors)
    $clock = $leg.Find({ param($node) $node -is [Management.Automation.Language.FunctionDefinitionAst] -and $node.Name -ceq 'MarkClock' }, $true)
    if ($errors -or !$clock) { throw 'Missing leg clock boundary' }
    . ([scriptblock]::Create($clock.Extent.Text))
    $body = $leg.Extent.Text
    $begin = $body.IndexOf('MarkClock after-action', [StringComparison]::Ordinal)
    $end = $body.IndexOf('if (Test-Path -LiteralPath "$dir/clock-error.log")', $begin, [StringComparison]::Ordinal)
    $retire = [scriptblock]::Create($body.Substring($begin, $end - $begin))
    function Measure-MiraxClock($Serial, $Tag, $Budget) {
        $calls.Add($Tag)
        if ($Tag -cne $step) { return }
        $Budget.UnreapedClock = @{Pid=42}
        throw 'Fixture lost clock worker'
    }
    function Wait-MiraxRetirement { $calls.Add('wait'); @{Topology='fixture'} }
    function Assert-MiraxReturnedMain { $calls.Add('main') }
    function Write-MiraxLegLink { $calls.Add('publish') }
    function Close-MiraxIdlePicker { $calls.Add('picker') }
    function Get-MiraxInputWait { 8000 }
    $turn = @{Read={}}
    $castArgs = @{}
    foreach ($step in 'after-action','after-end') {
        $temp = [IO.Directory]::CreateTempSubdirectory('mirax-clock-')
        try {
            $dir = $temp.FullName
            $calls = [Collections.Generic.List[string]]::new()
            $retirementGuard = @{}
            try { & $retire; throw 'Retirement continued with a lost worker' }
            catch { if ($_.Exception.Message -cne 'Fixture lost clock worker') { throw } }
            $expected = if ($step -ceq 'after-action') { 'after-action' } else { 'after-action,wait,after-end' }
            if (($calls -join ',') -cne $expected -or (Test-Path "$dir/after-end-topology.log")) { throw "Retirement continued at $step" }
            if (!(Test-Path "$dir/clock-unreaped.json") -or (Get-Content "$dir/clock-unreaped.json" -Raw | ConvertFrom-Json).Pid -ne 42) {
                throw "Lost clock identity at $step"
            }
        } finally { $temp.Delete($true) }
    }
}
'2/2 unconfirmed clock workers retained and stopped dispatch'
