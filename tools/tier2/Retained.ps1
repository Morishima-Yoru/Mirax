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
    if ($seen.Count -ge 2) { return $seen[-1] -gt $seen[0] }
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
function Get-MiraxInputWait($Guard) {
    $wall = ($Guard.EndUtc - [DateTimeOffset]::UtcNow).TotalMilliseconds
    $remaining = [Math]::Min($wall, [double]($Guard.BudgetMs - $Guard.Clock.ElapsedMilliseconds))
    if (!$Guard.Restoring) { $remaining -= 45000 }
    if ($null -ne $Guard['HandoffUntilMs']) {
        # The preview still needs its own reap after a nested observer timeout.
        $remaining = [Math]::Min($remaining - 2000, $Guard.HandoffUntilMs - $Guard.Clock.ElapsedMilliseconds)
    }
    if ($Guard['Overlay']) { $remaining = [Math]::Min($remaining, 54000.0 - $Guard.Watch.ElapsedMilliseconds) }
    return [int][Math]::Floor([Math]::Clamp($remaining, 0.0, 8000.0))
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

# Only run read-only sensor queries here, never the picker, a toggle or the shared ADB server.
function Invoke-MiraxInputRead($Guard, [string]$Tool, [string[]]$Arguments, [int[]]$Accepted = @(0)) {
    # Charge startup, both waits and worker retirement to one observation window.
    $watch = [Diagnostics.Stopwatch]::StartNew()
    $limit = Get-MiraxInputWait $Guard
    function Remaining([int]$Reserve = 2000) {
        $left = [Math]::Min([long](Get-MiraxInputWait $Guard), $limit - $watch.ElapsedMilliseconds)
        return [int][Math]::Max(0L, $left - $Reserve)
    }
    if (!(Remaining)) { throw [TimeoutException]::new('Input: no observation time') }
    $worker = Start-MiraxInputRead $Tool $Arguments
    try {
        $output = $worker.StandardOutput.ReadToEndAsync()
        $errors = $worker.StandardError.ReadToEndAsync()
        if (!$worker.WaitForExit((Remaining)) -or
            ![Threading.Tasks.Task]::WaitAll(@($output,$errors), (Remaining)) -or
            !(Remaining)) { throw [TimeoutException]::new("Input: $Tool observation timed out") }
        if ($worker.ExitCode -notin $Accepted -or $errors.Result -or !$output.Result.Trim()) {
            throw [IO.IOException]::new("Input: $Tool observation unavailable (exit $($worker.ExitCode))")
        }
        return $output.Result.TrimEnd() -split '\r?\n'
    } finally {
        try {
            if (!$worker.HasExited) {
                try { $worker.Kill() } catch { if (!$worker.HasExited) { throw } }
                if (!$worker.WaitForExit([Math]::Min(2000, (Remaining 0)))) { throw 'Input: observation did not retire' }
            }
        } finally { $worker.Dispose() }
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
function Measure-MiraxClock([ValidatePattern('^[A-Za-z0-9]+$')][string]$Serial, [string]$Tag) {
    $info = [Diagnostics.ProcessStartInfo]::new('adb')
    $info.UseShellExecute = $false
    $info.RedirectStandardInput = $true
    $info.RedirectStandardOutput = $true
    $info.StandardInputEncoding = [Text.Encoding]::ASCII
    # Exit on the fifth reply without depending on adb forwarding stdin EOF during teardown.
    foreach ($arg in '-s',$Serial,'shell','-T','for i in 1 2 3 4 5; do read -r query || exit 1; read -r up rest < /proc/uptime || exit 1; echo "$up"; done') {
        $info.ArgumentList.Add($arg)
    }
    $reader = [Diagnostics.Process]::Start($info)
    try {
        for ($n = 0; $n -lt 5; $n++) {
            $start = [DateTimeOffset]::UtcNow
            $reader.StandardInput.WriteLine('sample')
            $reader.StandardInput.Flush()
            $line = $reader.StandardOutput.ReadLineAsync().WaitAsync([TimeSpan]::FromSeconds(4)).GetAwaiter().GetResult()
            $stop = [DateTimeOffset]::UtcNow
            if ($line -notmatch '^\d+\.\d{2}$') { throw 'Invalid sink clock' }
            [ordered]@{Tag=$Tag;Before=$start.ToString('o');Uptime=$line;After=$stop.ToString('o')}
        }
        $reader.StandardInput.Close()
        if (!$reader.WaitForExit(4000) -or $reader.ExitCode) { throw 'ADB clock query did not complete' }
    } finally {
        if (!$reader.HasExited) { $reader.Kill() }
        $reader.Dispose()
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
    public static IntPtr PatternWindow() { return FindWindow(null, "Tier2Pattern"); }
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
    $limit = [DateTimeOffset]::UtcNow.AddSeconds(8)
    do {
        $pane = [MiraxCastWindows]::VisibleWindows([IntPtr]::Zero,'ControlCenterWindow')
        if ($pane.Length -eq 1 -and $pane[0] -eq [MiraxCastWindows]::GetForegroundWindow()) {
            Start-Sleep -Milliseconds 650
            return
        }
        Start-Sleep -Milliseconds 100
    } while ([DateTimeOffset]::UtcNow -lt $limit)
    throw 'Cast pane did not become foreground'
}
