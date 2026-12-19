# The nonce and tick must both come back from the phone, not just a recurring color.
function Get-MiraxMarker([ValidatePattern('^[a-f0-9]{32}$')][string]$Nonce, [int]$Tick) {
    $digest = [Security.Cryptography.SHA256]::HashData([Text.Encoding]::ASCII.GetBytes("${Nonce}:$Tick"))
    [Convert]::ToHexString($digest, 0, 8).ToLowerInvariant()
}

# Inputs are emitted ticks and ordered captures spanning multiple source changes.
function Test-MiraxProgress([string]$Nonce, [int[]]$Ticks, $Captures) {
    if ($Ticks.Count -lt 2) { return }
    $emitted = @{}
    foreach ($tick in $Ticks) { $emitted[(Get-MiraxMarker $Nonce $tick)] = $tick }
    $seen = @(foreach ($tag in $Captures) { if ($tag -and $emitted.ContainsKey($tag)) { $emitted[$tag] } })
    if ($seen.Count -lt 2) { return }
    for ($i = 1; $i -lt $seen.Count; $i++) {
        if ($seen[$i] -lt $seen[$i - 1]) { return $false }
    }
    return $seen[-1] -gt $seen[0]
}

# A folded display can remain in dumpsys with null focus. Input is limited to display zero.
function Get-MiraxDisplay([string]$Display) {
    $panels = $Display -split 'Display: mDisplayId='
    if ($panels.Count -eq 1) { return $Display }
    $active = @($panels -match 'mCurrentFocus=Window\{')
    if ($active.Count -ne 1 -or $active[0] -notmatch '^0\s' -or
        [regex]::Matches($Display, 'mCurrentFocus=Window\{').Count -ne 1) { throw 'Rotation: no unique active default display' }
    return $active[0]
}

# Require the signature and a complete first chunk with the PNG IHDR type and length (13).
function Get-MiraxPngDimensions([byte[]]$Bytes) {
    if ($null -eq $Bytes -or $Bytes.Length -lt 33 -or
        [Convert]::ToHexString($Bytes, 0, 16) -cne '89504E470D0A1A0A0000000D49484452') { return }
    $width = [Net.IPAddress]::NetworkToHostOrder([BitConverter]::ToInt32($Bytes, 16))
    $height = [Net.IPAddress]::NetworkToHostOrder([BitConverter]::ToInt32($Bytes, 20))
    if ($width -le 0 -or $height -le 0) { return }
    $depths = switch ($Bytes[25]) {
        0 { 1,2,4,8,16 }
        3 { 1,2,4,8 }
        { $_ -in 2,4,6 } { 8,16 }
    }
    if ($Bytes[24] -notin $depths -or $Bytes[26] -ne 0 -or $Bytes[27] -ne 0 -or $Bytes[28] -gt 1) { return }
    # CRC32 covers the 4-byte chunk type and 13-byte payload, not the length.
    [uint32]$crc = [uint32]::MaxValue
    for ($i = 12; $i -lt 29; $i++) {
        $crc = $crc -bxor $Bytes[$i]
        for ($bit = 0; $bit -lt 8; $bit++) {
            $crc = if ($crc -band 1) { ($crc -shr 1) -bxor 0xEDB88320u } else { $crc -shr 1 }
        }
    }
    if (($crc -bxor [uint32]::MaxValue).ToString('X8') -cne [Convert]::ToHexString($Bytes, 29, 4)) { return }
    return @{Width=$width;Height=$height}
}

function Test-MiraxPngBytes([byte[]]$Bytes) {
    return $null -ne (Get-MiraxPngDimensions $Bytes)
}

# File form of the header gate. Open/read failures propagate with their path and reason.
function Test-MiraxPngFile([string]$Path) {
    if (-not (Test-Path -LiteralPath $Path)) { return $false }
    $stream = [IO.FileStream]::new($Path, [IO.FileMode]::Open, [IO.FileAccess]::Read, [IO.FileShare]::Read)
    try {
        $header = [byte[]]::new(33)
        if ($stream.Length -lt $header.Length) { return $false }
        $stream.ReadExactly($header, 0, $header.Length)
        return (Test-MiraxPngBytes $header)
    } finally { $stream.Dispose() }
}

# Strict-parse dumpsys --display-id lines into SurfaceFlinger ids. Duplicates fail closed.
function Get-MiraxCaptureDisplayIds([string[]]$DisplayIdLines) {
    $ids = [Collections.Generic.List[string]]::new()
    foreach ($rawLine in $DisplayIdLines) {
        $line = "$rawLine".TrimEnd("`r")
        if ($line -eq '') { continue }
        if ($line -cnotmatch '^Display (\d{1,20}) \(HWC display \d+\): .*$') {
            throw "Capture display: unparsable display-id line: $line"
        }
        if ($Matches[1] -in $ids) { throw 'Capture display: duplicate display id' }
        $ids.Add($Matches[1])
    }
    if ($ids.Count -eq 0) { throw 'Capture display: no display ids' }
    # WriteObject forces a single array output; plain return would enumerate the ids.
    Write-Output -NoEnumerate $ids.ToArray()
}

# A single display needs no pin. Multiple ids require definite dimensions for every display.
function Get-MiraxCaptureDisplayId([string[]]$DisplayIdLines, [int]$BoundWidth, [int]$BoundHeight, [scriptblock]$Probe) {
    $ids = Get-MiraxCaptureDisplayIds $DisplayIdLines
    if ($ids.Count -eq 1) { return $null }
    $matches = @()
    foreach ($id in $ids) {
        $dims = & $Probe $id
        if ($null -eq $dims -or $dims.Width -isnot [int] -or $dims.Height -isnot [int] -or
            $dims.Width -le 0 -or $dims.Height -le 0) { throw 'Capture display ambiguous or missing' }
        if ($dims.Width -eq $BoundWidth -and $dims.Height -eq $BoundHeight) { $matches += $id }
    }
    if ($matches.Count -ne 1) { throw 'Capture display ambiguous or missing' }
    return $matches[0]
}

# User rotation is relative to each device's natural display, not a portrait assumption.
function Get-MiraxLandscape([string]$Display, [string]$Original) {
    $natural = [regex]::Matches((Get-MiraxDisplay $Display), '\binit=(\d+)x(\d+)\s')
    if ($natural.Count -ne 1 -or $Original -cnotmatch '^(free|lock [0-3])$') { throw 'Rotation: unknown display or prior setting' }
    $width = [int]$natural[0].Groups[1].Value
    $height = [int]$natural[0].Groups[2].Value
    if ($width -eq $height -or [Math]::Min($width, $height) -le 0) { throw 'Rotation: no landscape axis' }
    $axis = [int]($width -lt $height)
    if ($Original -match '^lock (\d)$' -and ([int]$Matches[1] % 2) -eq $axis) { return $Original }
    return "lock $axis"
}

# Free thaws to WM's cached angle. Confirm the saved lock before asking WM to thaw it.
function Set-MiraxLegRotation($Turn, [switch]$Restore) {
    $original = $Turn.Original
    $current = & $Turn.Read
    if ($Restore -and !$Turn.Turned) {
        if ($current.Mode -cne $original.Mode -or $current.Angle -cne $original.Angle) {
            throw 'Rotation: unowned change; not overwriting'
        }
        return
    }
    # Android may recreate the dashboard window on rotation. Its ActivityRecord and task must survive.
    $owner = if ($Restore -and $current.Activity -ceq 'Main') { $original } else { $Turn.Picture }
    function Assert-Owner {
        if ($original.Activity -cne 'Main' -or $Turn.Picture.Activity -cne 'Picture' -or
            $Turn.Picture.Session -cne $original.Session -or $current.Session -cne $original.Session -or
            $current.Activity -cne $owner.Activity -or $current.Record -cne $owner.Record -or
            ($owner.Activity -ceq 'Picture' -and $current.Window -cne $owner.Window)) {
            throw 'Rotation: original activity no longer owns the foreground'
        }
    }
    Assert-Owner
    $mode = $original.Mode
    $angle = $original.Angle
    $steps = @()
    if ($Restore) {
        $mode = $Turn.Landscape
        $angle = $mode.Substring(5)
        if ($original.Mode -ceq 'free' -and $angle -cne $original.Angle) { $steps += "lock $($original.Angle)" }
        $steps += $original.Mode
    } elseif ($original.Mode -cne $Turn.Landscape) {
        $steps += $Turn.Landscape
    }
    if ($current.Mode -cne $mode -or $current.Angle -cne $angle) { throw 'Rotation: unexpected setting; not overwriting' }
    $pending = $steps.Count
    foreach ($step in $steps) {
        & $Turn.Write $step $current $pending
        $pending--
        if ($step -cne 'free') { $angle = $step.Substring(5) }
        $current = & $Turn.Read
        Assert-Owner
        if ($current.Mode -cne $step -or $current.Angle -cne $angle) { throw 'Rotation: write not confirmed' }
    }
    $Turn.Turned = !$Restore -and $steps.Count -gt 0
}

# Recheck the foreground and saved settings on the sink after transport delay. Never retry a write.
function Invoke-MiraxRotationWrite($Guard, [string]$Serial, [int]$AppPid, $Prior, [string]$Mode, [int]$Pending) {
    $valid = '\A(?:free|lock [0-3])\z'
    if ($Serial -cnotmatch '\A[A-Za-z0-9]+\z' -or $AppPid -le 0 -or $Mode -cnotmatch $valid -or
        $Prior.Window -cnotmatch '\A[0-9a-f]+\z' -or $Prior.Angle -cnotmatch '\A[0-3]\z' -or
        $Prior.Mode -cnotmatch $valid -or $Pending -notin 1,2) { throw 'Rotation: invalid dispatch' }
    # Reserve an 8s worker window for each remaining write and each readback, including retirement.
    $reserve = (2 * $Pending - 1) * 8000
    $budget = $Guard.Clone()
    $budget.EndUtc = $Guard.EndUtc.AddMilliseconds(-$reserve)
    $budget.BudgetMs -= $reserve
    if ((Get-MiraxInputWait $budget) -lt 8000) { throw 'Rotation: insufficient time for readback' }
    $command = @'
timeout 4 sh -ec '
set -f -o pipefail
test "$(am get-current-user)" = 0
test "$(pidof me.trinitrix.mirax)" = "{0}"
test "$(wm user-rotation -d 0)" = "{1}"
test "$(settings --user 0 get system user_rotation)" = "{2}"
test "$(settings --user 0 get system accelerometer_rotation)" = "{3}"
power=$(dumpsys power | grep -E "^[[:blank:]]*mWakefulness=")
set -- $power
test "$*" = mWakefulness=Awake || test "$*" = "mWakefulness=Awake mWakefulness=1"
policy=$(dumpsys window policy | grep -E "^[[:blank:]]*(showing|inputRestricted)=")
set -- $policy
test "$*" = "showing=false inputRestricted=false"
focus=$(dumpsys window displays | grep mCurrentFocus=Window | cut -d"{{" -f2 | cut -d" " -f1)
test "$focus" = "{4}"
wm user-rotation -d 0 {5}
echo applied'
'@
    $command = $command.Replace("`r`n","`n") -f $AppPid,$Prior.Mode,$Prior.Angle,[int]($Prior.Mode -ceq 'free'),$Prior.Window,$Mode
    $reply = Invoke-MiraxBoundedTool $budget adb @('-s',$Serial,'shell',$command)
    if ($reply -isnot [string] -or $reply -cne 'applied') { throw 'Rotation: dispatch not acknowledged' }
}

# Diagnostic precondition for sending sound. Final credit requires the sealed socket receipt and accepted PCM.
function Test-MiraxLpcmSelection($Lines, [int]$AppPid) {
    $sets = @($Lines | Where-Object { $_ -cmatch "\s$AppPid\s+\d+\s+I MiraxSink:\s+RTSP << SET_PARAMETER .+\| wfd2?_audio_codecs:" })
    if ($sets.Count -ne 1) { return $false }
    $fields = [regex]::Matches($sets[0], '\| wfd2?_audio_codecs: ([^|]+)')
    return $fields.Count -eq 1 -and $fields[0].Groups[1].Value.Trim() -ceq 'LPCM 00000002 00'
}

function Test-MiraxAudioBinding($Initial, $Current) {
    foreach ($field in 'MonitorSha256','ParentSha256','EndpointSha256','EndpointId') {
        if (!$Initial.$field -or $Initial.$field -cne $Current.$field) { return $false }
    }
    return $true
}

function Save-MiraxAudioReceipt($Dir, $Stimulus, $Target, $Nonce, [scriptblock]$AfterAudio) {
    if (!$Stimulus.Succeeded) { throw 'Audio stimulus not confirmed' }
    # Keep the redacted renderer receipt even if the closing clock batch fails.
    $Stimulus | Select-Object StartUtc,EndUtc,AHz,BHz,Rate,ToneFrames,QuietFrames,RenderedFrames,Succeeded,
        @{n='Nonce';e={$Nonce}},@{n='MonitorSha256';e={$Target.MonitorSha256}},
        @{n='ParentSha256';e={$Target.ParentSha256}},@{n='EndpointSha256';e={$Target.EndpointSha256}} |
        ConvertTo-Json | Out-File -NoClobber -LiteralPath "$Dir/audio.json"
    & $AfterAudio
}

# Preserve the signed desktop origin. A matching resolution alone is not a display binding.
function Get-MiraxInputScreen([string[]]$Topology, [string]$Screen, $Previous = $null) {
    $verdict = @($Topology -cmatch '^VERDICT ')
    $monitor = @($Topology -cmatch '^AUDIO_TARGET monitorSha256=[0-9a-f]{64}$')
    $screens = @($Topology -cmatch '^SCREEN ')
    if ($verdict.Count -ne 1 -or $monitor.Count -gt 1 -or $screens.Count -lt 2 -or
        $verdict[0] -cnotmatch '^VERDICT result=CONFIRMED reason=ok miracastIdx=\d+ gdi=(\S+) screen=(\S+) primary=false count=(\d+) clone=no$' -or
        $Matches[1] -cne $Screen -or $Matches[2] -cne $Screen -or [int]$Matches[3] -ne $screens.Count) {
        throw 'Input: no unique extended monitor'
    }
    $rects = @{}
    foreach ($line in $screens) {
        if ($line -cnotmatch '^SCREEN name=(\S+) primary=(true|false) bounds=(-?\d+),(-?\d+),([1-9]\d*),([1-9]\d*) ' -or
            $rects.ContainsKey($Matches[1]) -or ($Matches[1] -ceq $Screen -and $Matches[2] -ne 'false')) {
            throw 'Input: ambiguous screen bounds'
        }
        $rects[$Matches[1]] = [Drawing.Rectangle]::new($Matches[3],$Matches[4],$Matches[5],$Matches[6])
    }
    $rect = $rects[$Screen]
    if (!$rect) { throw 'Input: screen missing' }
    foreach ($key in $rects.Keys) {
        if ($key -cne $Screen -and $rect.IntersectsWith($rects[$key])) { throw 'Input: overlapping screen' }
    }
    $target = [ordered]@{Screen=$Screen;Left=$rect.Left;Top=$rect.Top;Width=$rect.Width;Height=$rect.Height}
    if ($monitor.Count) { $target.MonitorSha256 = $monitor[0].Split('=')[1] }
    if ($Previous) {
        foreach ($key in $target.Keys) {
            if ($target[$key] -cne $Previous[$key]) { throw 'Input: extended output changed' }
        }
    }
    if (!$monitor.Count) { throw [IO.IOException]::new('Input: monitor identity unavailable') }
    return $target
}

# Only the original Off repair may spend the last 45 seconds of the leg.
function Get-MiraxInputWait($Guard, [ValidateSet('8000','14000','18000')][int]$CapMs = 8000) {
    $wall = ($Guard.EndUtc - [DateTimeOffset]::UtcNow).TotalMilliseconds
    $remaining = [Math]::Min($wall, [double]($Guard.BudgetMs - $Guard.Clock.ElapsedMilliseconds))
    if (!$Guard.Restoring) { $remaining -= 45000 }
    if ($null -ne $Guard['HandoffUntilMs']) {
        # The preview still needs its own reap after a nested observer timeout.
        $remaining = [Math]::Min($remaining - 2000, $Guard.HandoffUntilMs - $Guard.Clock.ElapsedMilliseconds)
    }
    if ($Guard['Overlay']) { $remaining = [Math]::Min($remaining, 54000.0 - $Guard.Watch.ElapsedMilliseconds) }
    return [int][Math]::Floor([Math]::Clamp($remaining, 0.0, [double]$CapMs))
}

function Start-MiraxInputRead([ValidateSet('pwsh','adb')]$Tool, [string[]]$Arguments) {
    $exe = if ($Tool -eq 'pwsh') { "$PSHOME/pwsh.exe" } else { (Get-Command adb.exe -CommandType Application -TotalCount 1).Source }
    $info = [Diagnostics.ProcessStartInfo]::new($exe)
    $info.CreateNoWindow = $true
    $info.RedirectStandardOutput = $info.RedirectStandardError = $true
    $info.StandardOutputEncoding = [Text.Encoding]::UTF8
    foreach ($arg in $Arguments) { $info.ArgumentList.Add($arg) }
    [Diagnostics.Process]::Start($info)
}

# Startup, process exit, pipe drains and retirement share the observation budget.
function Invoke-MiraxCaptureProbe($Guard, [string]$Serial, [string]$Id, [string]$LogPath) {
    $watch = [Diagnostics.Stopwatch]::StartNew()
    $limit = Get-MiraxInputWait $Guard
    function CaptureTime([int]$Reserve = 2000) {
        $left = [Math]::Min([long](Get-MiraxInputWait $Guard), $limit - $watch.ElapsedMilliseconds)
        return [int][Math]::Max(0L, $left - $Reserve)
    }
    $bytes = [IO.MemoryStream]::new()
    $worker = $stdout = $stderr = $null
    $drains = @()
    try {
        try {
            if (!(CaptureTime)) { throw [TimeoutException]::new('Capture display: no probe time') }
            $worker = Start-MiraxInputRead adb @('-s',$Serial,'exec-out','screencap','-p','-d',$Id)
            $stdout = $worker.StandardOutput.BaseStream
            $stderr = $worker.StandardError
            $drains += $stdout.CopyToAsync($bytes)
            $stderrTask = $stderr.ReadToEndAsync()
            $drains += $stderrTask
            if (!$worker.WaitForExit((CaptureTime))) { throw [TimeoutException]::new('Capture display: probe exit timed out') }
            if (![Threading.Tasks.Task]::WaitAll($drains, (CaptureTime)) -or !(CaptureTime)) {
                throw [TimeoutException]::new('Capture display: probe streams did not drain in time')
            }
            if ($worker.ExitCode -ne 0 -or $stderrTask.Result) {
                $detail = ($stderrTask.Result -replace '\s+', ' ').Trim()
                $detail = $detail.Substring(0, [Math]::Min(300, $detail.Length))
                throw [IO.IOException]::new("Capture display: probe unavailable (exit $($worker.ExitCode)) $detail")
            }
            $count = $bytes.Length
            $dims = if ($count -ge 33) { Get-MiraxPngDimensions ($bytes.GetBuffer()) }
            if (!$dims) { throw 'Capture display: probe did not return a valid PNG IHDR' }
        } finally {
            try {
                $limit = [Math]::Min([long]$limit, $watch.ElapsedMilliseconds + 2000L)
                if ($null -ne $worker -and !$worker.HasExited) {
                    # Retire this host client, never the shared ADB server.
                    try { $worker.Kill() } catch { if (!$worker.HasExited) { throw } }
                    if (!$worker.WaitForExit((CaptureTime 0))) { throw 'Capture display: probe worker retirement unconfirmed' }
                }
                if (($drains | Where-Object { !$_.IsCompleted }) -and
                    ![Threading.Tasks.Task]::WaitAll($drains, (CaptureTime 0))) { throw 'Capture display: probe stream retirement unconfirmed' }
            } finally {
                try {
                    if ($null -ne $stdout) { $stdout.Dispose() }
                    if ($null -ne $stderr) { $stderr.Dispose() }
                } finally {
                    if ($null -ne $worker) { $worker.Dispose() }
                    $bytes.Dispose()
                }
            }
        }
    } catch {
        $detail = ($_.Exception.Message -replace '\s+', ' ').Trim()
        $detail = $detail.Substring(0, [Math]::Min(300, $detail.Length))
        "utc=$([DateTimeOffset]::UtcNow.ToString('o')) id=$Id result=error error=$detail" >> $LogPath
        throw
    }
    "utc=$([DateTimeOffset]::UtcNow.ToString('o')) id=$Id result=ok width=$($dims.Width) height=$($dims.Height) bytes=$count" >> $LogPath
    return $dims
}

# Only run read-only sensor queries here, never the picker, a toggle or the shared ADB server.
function Invoke-MiraxInputRead($Guard, [string]$Tool, [string[]]$Arguments, [int[]]$Accepted = @(0), [string]$Label = '') {
    Invoke-MiraxBoundedTool $Guard $Tool $Arguments $Accepted $Label
}

function Invoke-MiraxBoundedTool($Guard, [string]$Tool, [string[]]$Arguments, [int[]]$Accepted = @(0), [string]$Label = '') {
    if ($Label -cnotmatch '\A(| [a-z0-9][a-z0-9-]{0,31})\z') { throw 'Input: invalid observation label' }
    # Charge startup, both waits and worker retirement to one observation window.
    $watch = [Diagnostics.Stopwatch]::StartNew()
    $limit = Get-MiraxInputWait $Guard
    function Remaining([int]$Reserve = 2000) {
        $left = [Math]::Min([long](Get-MiraxInputWait $Guard), $limit - $watch.ElapsedMilliseconds)
        return [int][Math]::Max(0L, $left - $Reserve)
    }
    if (!(Remaining)) { throw [TimeoutException]::new("Input: no observation time$Label") }
    $overlay = $Guard['Overlay']
    $failure = $identity = $null
    $worker = Start-MiraxInputRead $Tool $Arguments
    try {
        if ($overlay) {
            $startUtc = try { $worker.StartTime.ToUniversalTime().ToString('o') } catch { 'unavailable' }
            $identity = "pid=$($worker.Id) startUtc=$startUtc"
        }
        $output = $worker.StandardOutput.ReadToEndAsync()
        $errors = $worker.StandardError.ReadToEndAsync()
        if (!$worker.WaitForExit((Remaining)) -or
            ![Threading.Tasks.Task]::WaitAll(@($output,$errors), (Remaining)) -or
            !(Remaining)) { throw [TimeoutException]::new("Input: $Tool observation timed out$Label") }
        if ($worker.ExitCode -notin $Accepted -or $errors.Result -or !$output.Result.Trim()) {
            $detail = @($output.Result, $errors.Result | Where-Object { $_ } |
                ForEach-Object { ($_ -replace '\s+', ' ').Trim() } |
                Where-Object { $_ } | Select-Object -First 2) -join ' | '
            if ($detail.Length -gt 300) { $detail = $detail.Substring(0, 300) }
            throw [IO.IOException]::new("Input: $Tool observation unavailable (exit $($worker.ExitCode))$Label $detail")
        }
        return $output.Result.TrimEnd() -split '\r?\n'
    } catch {
        $failure = $_.Exception
        throw
    } finally {
        $cleanup = @()
        $exitConfirmed = $false
        try {
            if (!$worker.HasExited) {
                try { $worker.Kill() } catch { if (!$worker.HasExited) { throw } }
                if (!$worker.WaitForExit([Math]::Min(2000, (Remaining 0)))) { throw 'Input: observation did not retire' }
            }
            $exitConfirmed = $true
        } catch {
            if (!$overlay) { throw }
            $Guard.Lost = $true
            $cleanup += $_.Exception
        } finally {
            try { $worker.Dispose() }
            catch { if (!$overlay) { throw }; $cleanup += $_.Exception }
        }
        if ($cleanup.Count) {
            if ($failure) { $cleanup = @($failure) + $cleanup }
            $message = if ($exitConfirmed) { "Input: $Tool observation cleanup failed$Label" }
                else { "Input: $Tool observation retirement unconfirmed$Label ($identity)" }
            $errorWithCleanup = [AggregateException]::new($message, [Exception[]]$cleanup)
            if (!$exitConfirmed) { $Guard.UnreapedRead = $errorWithCleanup }
            throw $errorWithCleanup
        }
    }
}

# A missing sample allows one fresh check for restoration. A contradictory sample never does.
function Invoke-MiraxInputCheck($Guard, [scriptblock]$Validate) {
    if ($Guard.Lost -or ($Guard.Failure -and !$Guard.Restoring)) { throw 'Input: projection not verified' }
    try { & $Validate }
    catch {
        if (!$Guard.Failure) { $Guard.Failure = $_.Exception.Message }
        if ($_.Exception -isnot [IO.IOException] -and $_.Exception -isnot [TimeoutException]) { $Guard.Lost = $true }
        throw
    }
}

# Observe the consent change on the same pane; only reverse an action we actually attempted.
function Invoke-MiraxInputProbe($Connection, [DateTimeOffset]$EndUtc, [scriptblock]$SetConsent, [scriptblock]$Observe) {
    $original = $Connection.UibcToggleState
    if ($original -cnotin 'On','Off' -or $Connection.SelectedMode -cne '延伸' -or
        $EndUtc -lt [DateTimeOffset]::UtcNow.AddSeconds(45)) { throw 'Input: no extended consent window' }
    & $Observe initial
    $owned = @{Changed=$false}
    try {
        if ($original -ceq 'Off') {
            & $SetConsent InputOn {
                if ($EndUtc -lt [DateTimeOffset]::UtcNow.AddSeconds(45)) { throw 'Input: insufficient restoration time' }
                $owned.Changed = $true
            }
            if (!$owned.Changed) { throw 'Input: no attributable dispatch' }
        }
        & $Observe enabled
    } finally {
        if ($owned.Changed) { & $SetConsent InputOff {} }
    }
    if ($owned.Changed) { & $Observe restored }
}

# Access only the assigned live projection; do not reconnect on loss.
function Confirm-ProjectionFlow($Sample, $Origin, [DateTimeOffset]$Start, $Bound = $null) {
    $rtsp = @($Sample.Connections | Where-Object { $_.LocalPort -eq 7236 -and $_.State -eq 'Established' })
    if ($rtsp.Count -ne 1) { throw 'RTSP: lost or ambiguous control channel' }
    $row = $rtsp[0]
    if ($row.LocalAddress -cne $Origin -or $row.RemoteAddress -cne $Sample.Peer -or
        $row.OwningProcess -le 0 -or $row.RemotePort -le 0 -or !$row.CreationTimeUtc -or
        [DateTimeOffset]$row.CreationTimeUtc -lt $Start -or [DateTimeOffset]$row.CreationTimeUtc -gt [DateTimeOffset]$Sample.FinishedUtc) {
        throw 'RTSP: connection not attributable to this projection'
    }
    if ($null -ne $Bound) {
        foreach ($k in 'RemotePort','LocalAddress','RemoteAddress','OwningProcess','CreationTimeUtc') {
            if ($row.$k -cne $Bound.$k) { throw "RTSP: $k changed" }
        }
    }
    return $row
}

# Reuse one read-only ADB transport per batch so process startup is not part of every clock bound.
function Measure-MiraxClock([ValidatePattern('^[A-Za-z0-9]+$')][string]$Serial, [string]$Tag, $Guard = $null) {
    $info = [Diagnostics.ProcessStartInfo]::new('adb')
    $info.UseShellExecute = $false
    $info.RedirectStandardInput = $true
    $info.RedirectStandardOutput = $true
    $info.StandardInputEncoding = [Text.Encoding]::ASCII
    # Exit on the fifth reply without depending on adb forwarding stdin EOF during teardown.
    foreach ($arg in '-s',$Serial,'shell','-T','for i in 1 2 3 4 5; do read -r query || exit 1; read -r up rest < /proc/uptime || exit 1; echo "$up"; done') {
        $info.ArgumentList.Add($arg)
    }
    function ClockWork($Window = $null) {
        $left = [long](Get-MiraxInputWait $Guard) - 2000L
        if ($null -ne $Window) { $left = [Math]::Min($left, 4000L - $Window.ElapsedMilliseconds) }
        if ($left -le 0) { throw [TimeoutException]::new('ADB clock query exceeded its work budget') }
        return [int][Math]::Min(4000L, $left)
    }
    function Wait-ClockPipe([scriptblock]$Begin) {
        $null = ClockWork $window
        $task = & $Begin
        $task.WaitAsync([TimeSpan]::FromMilliseconds((ClockWork $window))).GetAwaiter().GetResult()
    }
    $stdin = $stdout = $failure = $workerIdentity = $null
    $exitConfirmed = $false
    if ($null -ne $Guard) {
        $samples = [Collections.Generic.List[object]]::new()
        $null = ClockWork
    }
    $reader = [Diagnostics.Process]::Start($info)
    try {
        if ($null -ne $Guard) {
            $workerIdentity = @{Pid=$reader.Id;StartUtc=$null}
            try { $workerIdentity.StartUtc = $reader.StartTime.ToUniversalTime().ToString('o') }
            catch { Write-Warning 'ADB clock worker creation time unavailable; retaining only the PID.' -WarningAction Continue }
            $stdin = $reader.StandardInput
            $stdout = $reader.StandardOutput
        }
        for ($n = 0; $n -lt 5; $n++) {
            $start = [DateTimeOffset]::UtcNow
            if ($null -eq $Guard) {
                $reader.StandardInput.WriteLine('sample')
                $reader.StandardInput.Flush()
                $line = $reader.StandardOutput.ReadLineAsync().WaitAsync([TimeSpan]::FromSeconds(4)).GetAwaiter().GetResult()
            } else {
                # The send, flush and read share the original four-second sample window.
                $window = [Diagnostics.Stopwatch]::StartNew()
                $null = Wait-ClockPipe { $stdin.WriteLineAsync('sample') }
                $null = Wait-ClockPipe { $stdin.FlushAsync() }
                $line = Wait-ClockPipe { $stdout.ReadLineAsync() }
            }
            $stop = [DateTimeOffset]::UtcNow
            if ($null -ne $Guard) { $null = ClockWork $window }
            if ($line -notmatch '^\d+\.\d{2}$') { throw 'Invalid sink clock' }
            $sample = [ordered]@{Tag=$Tag;Before=$start.ToString('o');Uptime=$line;After=$stop.ToString('o')}
            if ($null -eq $Guard) { $sample } else { $samples.Add($sample) }
        }
        if ($null -eq $Guard) {
            $reader.StandardInput.Close()
            if (!$reader.WaitForExit(4000) -or $reader.ExitCode) { throw 'ADB clock query did not complete' }
        } else {
            $window = [Diagnostics.Stopwatch]::StartNew()
            $exitConfirmed = $reader.WaitForExit((ClockWork $window))
            $null = ClockWork $window
            if (!$exitConfirmed -or $reader.ExitCode) { throw 'ADB clock query did not complete' }
        }
    } catch {
        $failure = $_.Exception
        throw
    } finally {
        if ($null -eq $Guard) {
            if (!$reader.HasExited) { $reader.Kill() }
            $reader.Dispose()
        } else {
            try {
                try {
                    if (!$exitConfirmed -and !$reader.HasExited) {
                        $reap = [Diagnostics.Stopwatch]::StartNew()
                        try { $reader.Kill() } catch { if (!$reader.HasExited) { throw } }
                        $ms = [int][Math]::Max(0L, [Math]::Min(2000L - $reap.ElapsedMilliseconds, [long](Get-MiraxInputWait $Guard)))
                        if (!$reader.WaitForExit($ms)) { throw 'ADB clock worker retirement unconfirmed' }
                    }
                    $exitConfirmed = $true
                    # Close the pipes only after exit, without flushing the StreamWriter.
                    try { if ($null -ne $stdin) { $stdin.BaseStream.Dispose() } }
                    finally { if ($null -ne $stdout) { $stdout.Dispose() } }
                } finally {
                    if (!$exitConfirmed) { $Guard['UnreapedClock'] = $workerIdentity }
                    $reader.Dispose()
                }
            } catch {
                if ($null -eq $failure) { throw }
                $message = if ($exitConfirmed) { 'ADB clock query and worker cleanup failed' } else { 'ADB clock worker retirement unconfirmed' }
                throw [AggregateException]::new($message, [Exception[]]@($failure,$_.Exception))
            }
        }
    }
    if ($null -ne $Guard) {
        $null = ClockWork
        $samples
    }
}

# Only the Windows Cast system shortcut, never a device name, selection or desktop click.
function Initialize-CastShortcut {
    if ('MiraxCastShortcut' -as [type]) { return }
    Add-Type @'
using System;
using System.Runtime.InteropServices;
public static class MiraxCastShortcut {
    [StructLayout(LayoutKind.Explicit, Size=40)]
    struct Input {
        [FieldOffset(0)] public uint type;
        [FieldOffset(8)] public Keys keys;
    }
    [StructLayout(LayoutKind.Explicit, Size=32)]
    struct Keys {
        [FieldOffset(0)] public ushort vk;
        [FieldOffset(4)] public uint flags;
    }
    [DllImport("user32.dll")] static extern short GetAsyncKeyState(int vk);
    [DllImport("user32.dll", SetLastError=true)] static extern uint SendInput(uint n, Input[] data, int size);
    [DllImport("kernel32.dll")] public static extern uint WTSGetActiveConsoleSessionId();
    [DllImport("user32.dll")] static extern bool AllowSetForegroundWindow(uint pid);
    public static bool AllowPreview(int pid) => pid > 0 && AllowSetForegroundWindow((uint)pid);
    [DllImport("user32.dll",CharSet=CharSet.Unicode)] static extern IntPtr FindWindow(string cls, string name);
    public static IntPtr PatternWindow() { return FindWindow(null, "WindowsPattern"); }
    static Input Key(ushort vk, bool up) {
        return new Input { type=1, keys=new Keys {vk=vk, flags=(up?2u:0u)|(vk==91?1u:0u)} };
    }
    public static void Open() {
        // The explicit union is for the 64-bit Windows console only.
        if (IntPtr.Size!=8 || Marshal.SizeOf<Input>()!=40) throw new InvalidOperationException("Wrong INPUT layout");
        foreach (int k in new[]{16,17,18,75,91,92}) if (GetAsyncKeyState(k)<0) throw new InvalidOperationException("Keyboard busy");
        var keys=new[]{Key(91,false), Key(75,false), Key(75,true), Key(91,true)};
        uint sent=SendInput(4,keys,40);
        if (sent==4) return;
        if (sent>0) {
            var up=sent==2 ? new[]{keys[2],keys[3]} : new[]{keys[3]};
            if (SendInput((uint)up.Length,up,40)!=up.Length) throw new InvalidOperationException("Partial system shortcut, key release unconfirmed");
        }
        throw new InvalidOperationException("System shortcut not dispatched");
    }
}
'@
}

# Test seam: the WinForms type resolves at call time, so offline fixtures can stub this lookup.
function Get-MiraxPatternScreen([IntPtr]$Handle) { [Windows.Forms.Screen]::FromHandle($Handle) }

function Open-ConnectedPane($Booking, [Alias('Check')][scriptblock]$BeforeOpen, [switch]$RequireNew) {
    Initialize-CastShortcut
    $session = (Get-Process -Id $PID).SessionId
    $pane = [MiraxCastWindows]::VisibleWindows([IntPtr]::Zero,'ControlCenterWindow')
    if ($pane.Length -gt 0) {
        if ($RequireNew) { throw 'Competing Control Center' }
        return
    }
    & $BeforeOpen | Out-Null
    if (!$IsWindows -or ![Environment]::UserInteractive -or [MiraxCastShortcut]::WTSGetActiveConsoleSessionId() -ne $session -or
        (Get-Process LogonUI -ErrorAction SilentlyContinue | Where-Object SessionId -eq $session) -or
        [MiraxCastWindows]::GetForegroundWindow() -eq [IntPtr]::Zero -or
        [MiraxCastWindows]::VisibleWindows([IntPtr]::Zero,'ControlCenterWindow').Length -gt 0) { throw 'No idle unlocked console' }
    Assert-MiraxCastBookingCurrent $Booking
    [MiraxCastShortcut]::Open()
    $watch = [Diagnostics.Stopwatch]::StartNew()
    $stable = 0
    do {
        $pane = [MiraxCastWindows]::VisibleWindows([IntPtr]::Zero,'ControlCenterWindow')
        if ($pane.Length -eq 1 -and $pane[0] -eq [MiraxCastWindows]::GetForegroundWindow()) {
            $stable++
            if ($stable -ge 3) { return }
        } else {
            $stable = 0
        }
        Start-Sleep -Milliseconds 50
    } while ($watch.Elapsed.TotalSeconds -lt 8)
    throw 'Cast pane did not become foreground'
}
