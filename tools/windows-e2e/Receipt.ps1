# Read the single nonce-bound trace in place; never extract device-supplied paths.
function Read-MiraxTrace($Dir) {
    $nonce = (Get-Content -LiteralPath "$Dir/nonce.txt" -Raw).Trim()
    if ($nonce -cnotmatch '^[0-9a-f]{32}$') { throw 'Invalid run nonce' }
    $found = $null
    $tar = [System.Formats.Tar.TarReader]::new([IO.File]::OpenRead("$Dir/trace.tar"))
    try {
        while ($entry = $tar.GetNextEntry()) {
            if ($entry.Name -cnotmatch '^cache/mirax-windows-e2e/negotiation-[0-9]+-[0-9a-f-]{36}\.json$') { continue }
            if ($entry.Length -lt 1 -or $entry.Length -gt 65536 -or $entry.EntryType -notin 'RegularFile','V7RegularFile') { throw 'Invalid trace entry' }
            $text = [IO.StreamReader]::new($entry.DataStream)
            try { $item = $text.ReadToEnd() | ConvertFrom-Json -DateKind String } finally { $text.Dispose() }
            if ($item.nonce -cne $nonce) { continue }
            if ($found -or !$item.complete -or $entry.Name -cne "cache/mirax-windows-e2e/negotiation-$($item.sequence)-$($item.sessionId).json") {
                throw 'Missing or ambiguous socket identity'
            }
            $found = $item
        }
    } finally { $tar.Dispose() }
    if (!$found) { throw 'No complete receipt with the active nonce' }
    return $found
}

# The custom profile retains one standard CEA fallback. Neither request is a wire sample.
function Get-MiraxMedia($Trace, [switch]$CustomMode) {
    $mode = [ordered]@{width=1280;height=720;refreshHz=30}
    $run = [ordered]@{preferredMode=$mode;offer=@();streamMode=$null;m3Query=$null;m4Selection=$null}
    if ($CustomMode) {
        $run.customRequested = [ordered]@{width=1536;height=960;refreshHz=30}
        $run.customOffered = $null
    }
    if (!$Trace.complete -or $Trace.play.state -cne 'PLAYING' -or $Trace.end.bootNs -le $Trace.play.bootNs) { return $run }
    $sets = @($Trace.exchanges | Where-Object { $_.method -ceq 'SET_PARAMETER' })
    $run.lpcmNegotiated = @($sets | Where-Object { $_.audio.wfd2_audio_codecs -or $_.audio.wfd_audio_codecs }).Count -gt 0
    $m3 = $Trace.exchanges[0]
    if ($m3.method -cne 'GET_PARAMETER' -or 'wfd2_video_formats' -cnotin $m3.query) { return $run }
    $run.m3Query = $m3.query
    if ($m3.videoFormats.wfd2_video_formats -cne '00 01 04 0040 000000000020 000000000000 000000000000 00 0000 0000 00, 01 01 0040 000000000020 000000000000 000000000000 00 0000 0000 00 00') { return $run }
    $run.offer = @($mode)
    $selections = @($sets | Where-Object { $_.acceptedMode })
    if ($selections.Count -ne 1) { return $run }
    $m4 = $selections[0]
    $run.m4Selection = $m4.acceptedMode
    if ($CustomMode) {
        if ($m3.videoFormats.microsoft_custom_video_formats -cne '0600 03C0 001E' -or
            $m3.videoFormats.wfd_video_formats -cne '00 01 03 40 00000020 00000000 00000000 00 0000 0000 11 0600 03C0' -or
            'wfd_video_formats' -cnotin $m3.query -or $m3.order -ne 1 -or $m3.elapsedNs -le 0 -or
            $m4.order -le $m3.order -or $m4.elapsedNs -le $m3.elapsedNs -or $m4.elapsedNs -gt $Trace.play.elapsedNs) { return $run }
        $run.offer += $run.customRequested
        # Exclude a second capability exchange or an unparsed video selection, not UIBC settings.
        $video = @($Trace.exchanges | Where-Object {
            $_.videoFormats.wfd_video_formats -or $_.videoFormats.wfd2_video_formats -or $_.videoFormats.wfdx_video_formats -or
            $_.videoFormats.microsoft_video_formats -or $_.videoFormats.microsoft_custom_video_formats -or
            'microsoft_custom_video_formats' -cin $_.query
        })
        if ($video.Count -ne 2 -or $video[1].order -ne $m4.order) { return $run }
        # The receiver can collapse multiple M4 fields, bits or literals to one accepted mode.
        $wire = $m4.videoFormats
        $selected = $m4.acceptedMode
        $queried = 'microsoft_custom_video_formats' -cin $m3.query
        $bitmaps = @($wire.wfd_video_formats,$wire.wfd2_video_formats,$wire.wfdx_video_formats | Where-Object { $_ })
        if ($wire.microsoft_video_formats) { return $run }
        if ($wire.microsoft_custom_video_formats) {
            $literal = '{0:X4} {1:X4} {2:X4}' -f $selected.width,$selected.height,$selected.refreshHz
            if (!$queried -or $bitmaps.Count -or $wire.microsoft_custom_video_formats -ne $literal) { return $run }
        } else {
            if ($bitmaps.Count -ne 1 -or $bitmaps[0].Contains(',')) { return $run }
            $fields = $bitmaps[0] -split '\s+'
            if ($fields.Count -notin 12,13) { return $run }
            $bits = 0
            foreach ($mask in $fields[4..6]) {
                if ($mask -cnotmatch '^[0-9A-Fa-f]{8}(?:[0-9A-Fa-f]{2}){0,2}$') { return $run }
                $bits += [Numerics.BitOperations]::PopCount([Convert]::ToUInt64($mask,16))
            }
            if ($bits -ne 1) { return $run }
            # A wrong single selection is still evidence. Only the exact fallback can authorize a waiver.
            if (!$queried -and $wire.wfd2_video_formats -and $fields[4] -ceq '000000000020' -and
                $selected.width -eq $mode.width -and $selected.height -eq $mode.height -and
                $selected.refreshHz -eq $mode.refreshHz) { $run.customOffered = $false }
        }
        if ($queried) {
            $run.customOffered = $true
            $run.preferredMode = $run.customRequested
        }
    }
    if ($Trace.avcTruncated -ne $false -or $Trace.avcSamples.Count -ne 1 -or $m4.elapsedNs -gt $Trace.play.elapsedNs) { return $run }
    $sample = $Trace.avcSamples[0]
    if ($sample.selectionOrder -ne $m4.order -or $sample.elapsedNs -lt $Trace.play.elapsedNs -or
        $sample.elapsedNs -ge $Trace.end.elapsedNs -or $sample.lastElapsedNs -ge $Trace.end.elapsedNs -or
        !$sample.progressive -or !$sample.fixedFrameRate -or $sample.nominalHz -le 0 -or
        $sample.numUnitsInTick -le 0 -or $sample.timeScale -ne (2L * $sample.numUnitsInTick * $sample.nominalHz) -or
        ($sample.picStructPresent -ne $false -and $sample.picStruct -ne 0)) { return $run }
    $run.streamMode = [ordered]@{width=$sample.width;height=$sample.height;refreshHz=$sample.nominalHz}
    return $run
}

# Only a marker emitted on the bound screen before capture can identify a returned frame.
function Get-MiraxReturnedPattern($Nonce, $Marks, $Shots) {
    $emitted = @{}
    foreach ($line in $Marks) {
        if ($line -cmatch '^MARK tick=(\d+) utc=(\S+) color=\w+ tag=([0-9a-f]{16}) bounds=\S+ gdi=(\S+)$') {
            $tick,$time,$tag,$screen = $Matches[1],$Matches[2],$Matches[3],$Matches[4]
            if ($tag -ceq (Get-MiraxMarker $Nonce $tick)) {
                $emitted.Add($tag, @{Tick=[int]$tick;Utc=[DateTimeOffset]$time;Screen=$screen})
            }
        }
    }
    $bound = @(foreach ($shot in $Shots) {
        if (!$shot.MarkerHex) { continue }
        $mark = $emitted[$shot.MarkerHex]
        if ($mark -and $mark.Screen -ceq $shot.Screen -and $mark.Utc -le [DateTimeOffset]$shot.End) { $shot }
    })
    $corners = if ($bound.Count) {
        if ($false -in $bound.CornersIntact) { $false }
        elseif (!$bound.Where({ $null -eq $_.CornersIntact }, 'First').Count) { $true }
    }
    return [ordered]@{
        Advanced=(Test-MiraxProgress $Nonce @($emitted.Values | ForEach-Object { $_.Tick }) $bound.MarkerHex)
        CornersIntact=$corners
    }
}

function Measure-MiraxCaptures($Dir, $Nonce, [switch]$OverlaySafe) {
    $marks = Get-Content -LiteralPath "$Dir/pattern.log"
    $show = @($marks -cmatch '^SHOW result=START ')
    if ($show.Count -ne 1 -or $show[0] -cnotmatch 'gdi=(\S+) bounds=-?\d+,-?\d+,(\d+),(\d+) ') { return }
    $screen,$width,$height = $Matches[1],$Matches[2],$Matches[3]
    if (!($marks -cmatch ('^VERDICT result=CONFIRMED .* screen=' + [regex]::Escape($screen) + ' primary=false .* clone=no$'))) { return }
    $rows = @(Read-MiraxRows "$Dir/captures.jsonl")
    $dpi = 0
    # Require one consistent wm density response. An explicit override supersedes physical density.
    if ($rows.Count -and !$rows.Where({ $_.Density -isnot [string] -or $_.Density -cne $rows[0].Density }, 'First').Count -and
        $rows[0].Density -cmatch '\APhysical density: (?<dpi>[1-9][0-9]{2})(?:\nOverride density: (?<dpi>[1-9][0-9]{2}))?\z') {
        $dpi = [int]$Matches['dpi']
    }
    $shots = @(foreach ($row in $rows) {
        if ($row.Screen -cne $screen -or $row.Index -notin 1..5 -or [DateTimeOffset]$row.End -lt [DateTimeOffset]$row.Begin) {
            throw 'Unbound picture sample'
        }
        $pixels = Measure-MiraxPicture -Path "$Dir/phone-$($row.Index).png" -SourceWidth $width -SourceHeight $height -OverlaySafe:$OverlaySafe -Dpi $dpi
        [ordered]@{Index=$row.Index;End=$row.End;Screen=$screen;CornersIntact=$pixels.CornersIntact;
            MarkerHex=$pixels.MarkerHex;CenterColor=$pixels.CenterColor}
    })
    $shots | ConvertTo-Json -AsArray | Out-File -NoClobber "$Dir/pixels.json"
    Get-MiraxReturnedPattern $Nonce $marks $shots
}

# Only the two post-collapse frames are compared; the covered corners are not geometry samples.
function Get-MiraxOverlayObservation($Dir, $Trace, $Binding) {
    if (Test-Path -LiteralPath "$Dir/overlay-error.log") { return }
    $pane = Get-Content -Raw -LiteralPath "$Dir/connected-cast.json" | ConvertFrom-Json -DateKind String
    $marks = Get-Content -LiteralPath "$Dir/pattern.log"
    $show = @($marks -cmatch '^SHOW result=START ')
    if ($pane.UibcToggleState -cne 'Off' -or $show.Count -ne 1 -or
        $show[0] -cnotmatch 'gdi=(\S+) bounds=-?\d+,-?\d+,(\d+),(\d+) seconds=60 ') { return }
    $screen,$width,$height = $Matches[1],$Matches[2],$Matches[3]
    $rows = @(Read-MiraxRows "$Dir/overlay-captures.jsonl")
    $ui = @(Read-MiraxRows "$Dir/overlay-ui.jsonl")
    if ($rows.Count -ne 3 -or ($rows.Name -join ',') -cne 'panel-open,overlay-1,overlay-2' -or
        !$rows[0].Window -or $rows[0].Hwnd -eq 0 -or $rows[0].PatternPid -le 0 -or
        $ui.Count -ne 8 -or $ui[5].checked -isnot [bool] -or !$ui[5].checked) { return }
    $steps = 'open','settings','enable','collapse'
    for ($n = 0; $n -lt 8; $n++) {
        $key = if ($n % 2) { 'verified' } else { 'ready' }
        if ($ui[$n].$key -cne $steps[$n -shr 1] -or $ui[$n].pid -ne $Binding.appPid -or
            $ui[$n].window -cne $rows[0].Window) { return }
    }
    $last = $Trace.play.bootNs
    $stop = [DateTimeOffset]::MinValue
    foreach ($row in $rows) {
        if ($row.Window -cne $rows[0].Window -or $row.Hwnd -ne $rows[0].Hwnd -or $row.Dpi -ne $rows[0].Dpi -or
            $row.PatternPid -ne $rows[0].PatternPid -or $row.Screen -cne $screen -or
            $row.Before -cnotmatch '^\d{1,9}\.\d{2}$' -or $row.After -cnotmatch '^\d{1,9}\.\d{2}$' -or
            [DateTimeOffset]$row.Begin -le $stop -or [DateTimeOffset]$row.End -lt [DateTimeOffset]$row.Begin) { return }
        $before = [long]$row.Before.Replace('.','') * 10000000L
        $after = [long]$row.After.Replace('.','') * 10000000L
        if ($before -le $last -or $after -lt $before -or $after + 10000000L -ge $Trace.end.bootNs) { return }
        $last = $after
        $stop = [DateTimeOffset]$row.End
    }
    function Digest($file) { (Get-FileHash -LiteralPath "$Dir/$file" -Algorithm SHA256).Hash.ToLowerInvariant() }
    $frames = @()
    $shots = @()
    foreach ($n in 1,2) {
        $file = "overlay-$n.png"
        $ink = Measure-MiraxOverlayPixels "$Dir/$file" ($rows[$n].Dpi / 160.0)
        if (!$ink) { return }
        $ink.pngSha256 = Digest $file
        $frames += $ink
        $pixels = Measure-MiraxPicture "$Dir/$file" $width $height -OverlaySafe
        $shots += @{Screen=$screen;End=$rows[$n].End;MarkerHex=$pixels.MarkerHex;CornersIntact=$null}
    }
    $progress = Get-MiraxReturnedPattern $Trace.nonce $marks $shots
    [ordered]@{serial=$Binding.serial;sourceHost=$Binding.host;appPid=$Binding.appPid;sessionId=$Trace.sessionId;
        nonce=$Trace.nonce;traceSha256=Digest 'trace.tar';castSha256=Digest 'connected-cast.json';
        panelSha256=Digest 'panel-open.png';uiSha256=Digest 'overlay-ui.jsonl';
        capturesSha256=Digest 'overlay-captures.jsonl';patternSha256=Digest 'pattern.log';advanced=$progress.Advanced;frames=$frames}
}

function Read-MiraxRows($Path) {
    Get-Content -LiteralPath $Path | ForEach-Object { $_ | ConvertFrom-Json -DateKind String }
}

# Serialize exactly the v1 field names; the next PLAY will fill sinkReady on this same object.
function Set-MiraxEnd($Run, [ValidateSet('Windows','Panel')]$EndPath, $End) {
    $path = if ($EndPath -eq 'Panel') { 'panelEnd' } else { 'windowsEnd' }
    $Run[$path] = [ordered]@{projectionStopped=$End.ProjectionStopped;inputStopped=$End.InputStopped;sinkReady=$null}
    return $Run[$path]
}

function Confirm-MiraxNextPlay($Previous, $Trace) {
    if ($Trace.play.state -cne 'PLAYING' -or $Trace.sequence -ne ($Previous.Trace.sequence + 1) -or
        !$Trace.nonce -or $Trace.nonce -ceq $Previous.Trace.nonce -or !$Trace.sessionId -or
        $Trace.sessionId -ceq $Previous.Trace.sessionId -or $Trace.play.bootNs -le $Previous.Trace.end.bootNs) {
        throw 'Unbound follow-up playback'
    }
    $Previous.End.sinkReady = $true
}

function Test-MiraxControlRetired($Control, $Prior, $Later, [DateTimeOffset]$End) {
    if ($Control.LocalPort -ne 7236 -or $Control.RemoteAddress -cne $Prior.Peer -or !$Later.Count) { return $false }
    $null = Confirm-ProjectionFlow $Prior $Control.LocalAddress ([DateTimeOffset]$Control.CreationTimeUtc) $Control
    foreach ($sample in $Later) {
        if ($sample.Peer -cne $Prior.Peer -or $sample.Connections -isnot [array] -or
            [DateTimeOffset]$sample.StartedUtc -lt $End -or [DateTimeOffset]$sample.FinishedUtc -lt [DateTimeOffset]$sample.StartedUtc) { return $false }
        foreach ($row in $sample.Connections) {
            if ($row.RemoteAddress -cne $Prior.Peer -or !$row.LocalPort -or
                ($row.LocalPort -eq 7236 -and $row.State -notin 'Closed','TimeWait','DeleteTCB')) { return $false }
        }
    }
    return $true
}

# A missing TCP row alone is not a stop: check the P2P route, topology, lifecycle and both flows.
function Get-MiraxEnd($Dir, $Trace, [int]$AppPid) {
    $facts = [ordered]@{Order='Unknown';ProjectionStopped=$null;InputStopped=$null}
    if (Test-Path -LiteralPath "$Dir/confirm.jsonl") {
        $actions = @(Read-MiraxRows "$Dir/confirm.jsonl")
        if ($actions.Count -ne 2 -or $actions[0].pid -ne $AppPid -or $actions[0].step -cne 'confirm' -or
            $actions[1].dispatched -cne 'confirm') { return $facts }
        $begin = [DateTimeOffset]$actions[0].utc
        $end = [DateTimeOffset]$actions[1].utc
    } elseif (Test-Path -LiteralPath "$Dir/disconnect.json") {
        $action = Get-Content -LiteralPath "$Dir/disconnect.json" -Raw | ConvertFrom-Json -DateKind String
        if ($action.Action -cne 'Disconnect' -or $action.Status -cne 'Dispatched') { return $facts }
        $begin = [DateTimeOffset]$action.DispatchBeginUtc
        $end = [DateTimeOffset]$action.DispatchReturnUtc
    } else {
        if ((Test-Path -LiteralPath "$Dir/stop.log") -and !(Test-Path -LiteralPath "$Dir/end-attempt.txt") -and
            $Trace.complete -and $Trace.play.state -ceq 'PLAYING' -and $Trace.end.bootNs -gt $Trace.play.bootNs) {
            $facts.Order = 'Before'
        }
        return $facts
    }
    if ($begin -gt $end) { throw 'Reversed dispatch times' }
    if (!(Test-Path -LiteralPath "$Dir/clock.jsonl" -PathType Leaf)) { return $facts }
    $facts.Order = Get-MiraxTerminalOrder $Trace @(Read-MiraxRows "$Dir/clock.jsonl") $begin
    if ($facts.Order -ne 'After' -or $Trace.end.state -notin 'TEARDOWN','LOCAL_CLOSE','WORKER_EXIT','EOF','GROUP_DOWN') { return $facts }
    foreach ($file in 'sink.jsonl','after-end-topology.log','links.jsonl','control.json') {
        if (!(Test-Path -LiteralPath "$Dir/$file" -PathType Leaf)) { return $facts }
    }
    $last = @(Read-MiraxRows "$Dir/sink.jsonl")[-1]
    if ([DateTimeOffset]$last.Start -lt $end -or ($last.Device -split "`n")[0] -cne [string]$AppPid -or
        !$last.Device.Contains('mGroup null') -or !$last.Device.Contains('groupFormed: false') -or !$last.Device.Contains('MainActivity}')) { return $facts }
    $post = Get-Content -LiteralPath "$Dir/after-end-topology.log"
    if (!($post -match '^VERDICT result=FAIL reason=no-miracast-path ') -or ($post -match ' tech=15 ')) { return $facts }
    $links = @(Read-MiraxRows "$Dir/links.jsonl")
    $prior = @($links | Where-Object Step -eq 'before-end')[-1].Sample
    $later = @($links | Where-Object Step -in 'after-action','pre-cleanup' | ForEach-Object Sample)
    if (!$prior -or [DateTimeOffset]$prior.FinishedUtc -gt $begin -or $later.Count -lt 2) { return $facts }
    $control = Get-Content -LiteralPath "$Dir/control.json" -Raw | ConvertFrom-Json -DateKind String
    if (!(Test-MiraxControlRetired $control $prior $later $end)) { return $facts }
    $facts.ProjectionStopped = $true
    if (!(Test-Path -LiteralPath "$Dir/sink.log" -PathType Leaf)) { return $facts }
    # The diagnostic port is only a join key for the positive wire negotiation and Windows socket samples.
    $uibc = @($Trace.exchanges | Where-Object { $_.method -ceq 'SET_PARAMETER' -and $_.uibc.wfd_uibc_capability.portPresent })
    $ports = @(foreach ($line in Get-Content -LiteralPath "$Dir/sink.log") {
        if ($line -cmatch "\s$AppPid\s+\d+\s+I MiraxSink:\s+UIBC endpoint port=(\d+) hidType=\d+(?:\s|$)") { [int]$Matches[1] }
    })
    if ($uibc.Count -ne 1 -or $ports.Count -ne 1) { return $facts }
    $prior | Add-Member -NotePropertyName ActionUtc -NotePropertyValue $prior.StartedUtc
    $identity = Compare-MiraxLink $links[0].Sample $prior $ports[0]
    if ($identity.BindingIssue -or !$identity.Rtsp.SameFlowEstablished -or !$identity.Uibc.SameFlowEstablished) { return $facts }
    foreach ($sample in $later) {
        $sample | Add-Member -NotePropertyName ActionUtc -NotePropertyValue $end.ToString('o')
        $snapshot = Compare-MiraxLink $prior $sample $ports[0]
        if ($snapshot.BindingIssue) { return $facts }
        foreach ($flow in $snapshot.Rtsp,$snapshot.Uibc) {
            if (!$flow.PriorFlowBound -or $flow.PossibleReplacements.Count -or
                @($flow.SameSourceEndpoint | Where-Object StateClass -ne 'Terminal').Count) { return $facts }
        }
    }
    $facts.InputStopped = $true
    return $facts
}

# Compare only the first observed terminal to the beginning of actual dispatch, not the UI return.
function Get-MiraxTerminalOrder($Trace, $Clock, [DateTimeOffset]$Begin) {
    if (!$Trace.complete -or $Trace.play.bootNs -le 0 -or $Trace.end.bootNs -le $Trace.play.bootNs) { return 'Unknown' }
    $bounds = Get-MiraxClockBounds $Clock $Trace.end.bootNs $Begin $Begin @('before-confirm','before-disconnect') 'after-action'
    if (!$bounds) { return 'Unknown' }
    if ($bounds.Early -gt $Begin) { return 'After' }
    if ($bounds.Late -lt $Begin) { return 'Before' }
    return 'Unknown'
}

function Get-MiraxClockBounds($Clock, [long]$BootNs, [DateTimeOffset]$Begin, [DateTimeOffset]$End, $BeforeTags, $AfterTag) {
    $early = [DateTimeOffset]::MinValue
    $late = [DateTimeOffset]::MaxValue
    $before = $after = $false
    foreach ($c in $Clock) {
        if ($c.Tag -notin $BeforeTags -and $c.Tag -ne $AfterTag) { continue }
        $start = [DateTimeOffset]$c.Before
        $stop = [DateTimeOffset]$c.After
        if ($start -gt $stop -or $c.Uptime -notmatch '^\d+\.\d{2}$') { return }
        if ($c.Tag -eq $AfterTag -and $start -ge $End) { $after = $true }
        if ($c.Tag -in $BeforeTags -and $stop -lt $Begin) { $before = $true }
        # /proc/uptime truncates to 10 ms. Allow for clock drift and reject inconsistent brackets.
        $delta = $BootNs / 1e9 - [double]$c.Uptime
        $margin = 0.002 + [Math]::Abs($delta) * 0.001
        $first = $start.AddSeconds($delta - 0.010 - $margin)
        $last = $stop.AddSeconds($delta + $margin)
        if ($first -gt $early) { $early = $first }
        if ($last -lt $late) { $late = $last }
    }
    if ($before -and $after -and $early -le $late) { return @{Early=$early;Late=$late} }
}

# Only three attributable runs of accepted PCM can demonstrate the fixture; a gap is never silence.
function Get-MiraxAudioSequence($Trace, $Stimulus, $Clock) {
    $pcm = $Trace.pcm
    if (!$Trace.complete -or $Trace.play.state -cne 'PLAYING' -or !$pcm.valid -or $pcm.truncated -ne $false -or
        !$Stimulus.Succeeded -or !$Trace.nonce -or $Trace.nonce -cne $Stimulus.Nonce -or
        $Stimulus.AHz -ne 750 -or $Stimulus.BHz -ne 1250 -or $Stimulus.Rate -ne 48000 -or
        $Stimulus.ToneFrames -ne 48000 -or $Stimulus.QuietFrames -ne 48000 -or $Stimulus.RenderedFrames -ne 144000) { return }
    foreach ($key in 'MonitorSha256','EndpointSha256','ParentSha256') {
        if ($Stimulus.$key -cnotmatch '^[0-9a-f]{64}$') { return }
    }
    $audio = @($Trace.exchanges | Where-Object { $_.method -ceq 'SET_PARAMETER' -and
        ($null -ne $_.audio.wfd2_audio_codecs -or $null -ne $_.audio.wfd_audio_codecs) })
    if ($audio.Count -ne 1 -or !($audio[0].audio.wfd2_audio_codecs -or $audio[0].audio.wfd_audio_codecs)) { return }
    $begin = [DateTimeOffset]$Stimulus.StartUtc
    $end = [DateTimeOffset]$Stimulus.EndUtc
    if (($end - $begin).TotalSeconds -lt 2.8 -or ($end - $begin).TotalSeconds -gt 5) { return }
    $previous = $Trace.play.bootNs
    $runs = @(foreach ($r in $pcm.runs) {
        if ($r.firstBootNs -lt $previous -or $r.lastBootNs -lt $r.firstBootNs -or $r.lastBootNs -ge $Trace.end.bootNs -or
            $r.windows -lt 1 -or $r.kind -cnotin 'A','B','QUIET','OTHER') { return }
        $previous = $r.lastBootNs
        # Permit a few mixed 20 ms windows where a tone switches to or from silence.
        if ($r.kind -cne 'OTHER' -or $r.windows -gt 4) { $r }
    })
    $matched = @()
    for ($i=1; $i -lt $runs.Count-1; $i++) {
        $first,$quiet,$last = $runs[$i-1],$runs[$i],$runs[$i+1]
        if ($quiet.kind -cne 'QUIET' -or $first.kind -ceq 'QUIET' -or $last.kind -ceq 'QUIET') { continue }
        # The 120 ms playback queue cannot account for larger gaps between accepted windows.
        if (@($first,$quiet,$last | Where-Object {
            $_.windows -lt 35 -or $_.windows -gt 55 -or $null -eq $_.maxGapNs -or $_.maxGapNs -lt 0 -or
            $_.maxGapNs -gt 120000000 -or
            [Math]::Abs(($_.lastBootNs - $_.firstBootNs) - ($_.windows - 1) * 20000000L) -gt 120000000
        }).Count -or ($quiet.firstBootNs - $first.lastBootNs) -gt 120000000 -or
            ($last.firstBootNs - $quiet.lastBootNs) -gt 120000000) { continue }
        $from = Get-MiraxClockBounds $Clock $first.firstBootNs $begin $end 'before-audio' 'after-audio'
        $to = Get-MiraxClockBounds $Clock $last.lastBootNs $begin $end 'before-audio' 'after-audio'
        if (!$from -or !$to -or $from.Early -lt $begin -or $from.Late -gt $begin.AddSeconds(1.5) -or
            $to.Early -lt $end.AddMilliseconds(-300) -or $to.Late -gt $end.AddSeconds(1.5)) { continue }
        $matched += ($first.kind -ceq 'A' -and $last.kind -ceq 'B')
    }
    if ($matched.Count -eq 1) { return $matched[0] }
}
