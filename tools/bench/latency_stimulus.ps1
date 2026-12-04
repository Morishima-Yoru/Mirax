# Latency stimulus: fullscreen black/noise flasher with Win QPC timestamps.
# Requires -STA for WinForms. Read-only topology; never changes display mode.
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)][string]$OutJson,
    [Parameter(Mandatory = $true)][string]$ReadyFile,
    [double]$UibcWindowSeconds = 24.0,
    [int]$SelfPulses = 15,
    [int]$SelfIntervalMs = 1200,
    [int]$HoldMs = 220,
    [switch]$RequireSecondary,
    [string]$ExpectedDeviceName = '',
    [string]$MixedReadyFile = '',
    [ValidateRange(1, 120)][int]$MixedTailSeconds = 16
)

$ErrorActionPreference = 'Stop'
Add-Type -TypeDefinition @'
using System;
using System.Runtime.InteropServices;
public static class DwmApi {
    [DllImport("dwmapi.dll")]
    public static extern int DwmFlush();
}
public static class DpiApi {
    [DllImport("user32.dll")] private static extern bool SetProcessDpiAwarenessContext(IntPtr context);
    [DllImport("shcore.dll")] private static extern int SetProcessDpiAwareness(int awareness);
    [DllImport("user32.dll")] private static extern bool SetProcessDPIAware();

    public static string TrySetProcessAwareness() {
        // The shcore API only supports per-monitor v1.
        try {
            if (SetProcessDpiAwarenessContext(new IntPtr(-4))) return "per-monitor-v2";
        } catch (EntryPointNotFoundException) { }
        try {
            if (SetProcessDpiAwareness(2) == 0) return "per-monitor";
        } catch (DllNotFoundException) { }
        catch (EntryPointNotFoundException) { }
        return SetProcessDPIAware() ? "system" : "unchanged";
    }
}
'@ -ErrorAction Stop

# Set DPI awareness before WinForms first enumerates monitors.
$dpiAwarenessSet = [DpiApi]::TrySetProcessAwareness()
Add-Type -AssemblyName System.Windows.Forms
Add-Type -AssemblyName System.Drawing

Add-Type -TypeDefinition @'
using System;
using System.Drawing;
using System.Runtime.InteropServices;
using System.Text;
using System.Windows.Forms;
public class LatencyForm : Form {
    [DllImport("user32.dll")] public static extern IntPtr GetForegroundWindow();
    [DllImport("user32.dll")] public static extern bool BringWindowToTop(IntPtr window);
    [DllImport("user32.dll")] public static extern bool SetForegroundWindow(IntPtr window);
    [DllImport("user32.dll")] public static extern uint GetWindowThreadProcessId(IntPtr window, IntPtr processId);
    [DllImport("kernel32.dll")] public static extern uint GetCurrentThreadId();
    [DllImport("user32.dll")] public static extern bool AttachThreadInput(uint thread, uint attachTo, bool attach);
    [DllImport("user32.dll", CharSet = CharSet.Unicode, ExactSpelling = true)]
    public static extern int GetClassNameW(IntPtr window, StringBuilder className, int maxCount);
    [DllImport("user32.dll", CharSet = CharSet.Unicode, ExactSpelling = true)]
    public static extern int GetWindowTextW(IntPtr window, StringBuilder text, int maxCount);
    [DllImport("user32.dll")] private static extern IntPtr WindowFromPoint(Point point);
    [DllImport("user32.dll")] private static extern bool GetPointerType(uint id, out uint type);

    public Action<int, int, Point> InputCallback;
    public Bitmap CurrentBitmap;
    public bool OwnsPoint(Point point) { return WindowFromPoint(point) == Handle; }
    public LatencyForm() {
        this.DoubleBuffered = true;
        this.SetStyle(ControlStyles.AllPaintingInWmPaint | ControlStyles.UserPaint | ControlStyles.OptimizedDoubleBuffer, true);
    }
    protected override void OnPaint(PaintEventArgs e) {
        if (CurrentBitmap != null) e.Graphics.DrawImageUnscaled(CurrentBitmap, 0, 0);
        base.OnPaint(e);
    }
    protected override void WndProc(ref Message m) {
        var cb = InputCallback;
        if (cb != null) {
            switch (m.Msg) {
                case 0x0246: // WM_POINTERDOWN, PT_TOUCH only
                    uint type;
                    if (GetPointerType((uint)(m.WParam.ToInt64() & 0xffff), out type) && type == 2) {
                        long packed = m.LParam.ToInt64();
                        // Virtual-screen coordinates may be negative on Extend.
                        var point = new Point(unchecked((short)packed), unchecked((short)(packed >> 16)));
                        cb(m.Msg, (int)type, point);
                    }
                    break;
                case 0x0204: // WM_RBUTTONDOWN
                    if (OwnsPoint(System.Windows.Forms.Cursor.Position)) cb(m.Msg, 0, Point.Empty);
                    break;
                case 0x020A: // WM_MOUSEWHEEL, signed high word
                    int delta = unchecked((short)(m.WParam.ToInt64() >> 16));
                    if (delta != 0 && OwnsPoint(System.Windows.Forms.Cursor.Position)) cb(m.Msg, delta, Point.Empty);
                    break;
                case 0x0100: // WM_KEYDOWN, VK_J, no autorepeat
                    if (m.HWnd == GetForegroundWindow() && m.WParam.ToInt64() == 0x4A &&
                        (m.LParam.ToInt64() & (1L << 30)) == 0)
                        cb(m.Msg, 0x4A, Point.Empty);
                    break;
            }
        }
        base.WndProc(ref m);
    }
}
'@ -ReferencedAssemblies System.Windows.Forms, System.Drawing -ErrorAction Stop

$screens = [System.Windows.Forms.Screen]::AllScreens
$screenCount = $screens.Count
$targetIndex = 0
if ($RequireSecondary) {
    $targetIndex = -1
    for ($i = 0; $i -lt $screens.Count; $i++) {
        if (-not $screens[$i].Primary) {
            if ($ExpectedDeviceName -ne '' -and $screens[$i].DeviceName -ne $ExpectedDeviceName) { continue }
            $targetIndex = $i; break
        }
    }
    if ($targetIndex -lt 0 -or $screenCount -lt 2) {
        throw "RequireSecondary: non-primary Miracast display not found (screens=$screenCount, expected=$ExpectedDeviceName)"
    }
} else {
    for ($i = 0; $i -lt $screens.Count; $i++) {
        if (-not $screens[$i].Primary) { $targetIndex = $i; break }
    }
}
$target = $screens[$targetIndex]
$bounds = $target.Bounds
$w = $bounds.Width
$h = $bounds.Height
$freq = [System.Diagnostics.Stopwatch]::Frequency

$blackBmp = New-Object System.Drawing.Bitmap($w, $h, [System.Drawing.Imaging.PixelFormat]::Format24bppRgb)
$g = [System.Drawing.Graphics]::FromImage($blackBmp)
try { $g.Clear([System.Drawing.Color]::FromArgb(0, 0, 0)) } finally { $g.Dispose() }

$noiseBmp = New-Object System.Drawing.Bitmap($w, $h, [System.Drawing.Imaging.PixelFormat]::Format24bppRgb)
$nrect = New-Object System.Drawing.Rectangle(0, 0, $w, $h)
$nlock = $noiseBmp.LockBits($nrect, [System.Drawing.Imaging.ImageLockMode]::WriteOnly, [System.Drawing.Imaging.PixelFormat]::Format24bppRgb)
try {
    $stride = $nlock.Stride
    $count = $stride * $h
    $bytes = New-Object byte[] $count
    $rand = New-Object System.Random(0x51A7C0DE)
    $rand.NextBytes($bytes)
    [System.Runtime.InteropServices.Marshal]::Copy($bytes, 0, $nlock.Scan0, $count)
} finally {
    $noiseBmp.UnlockBits($nlock)
}

$script:freq = $freq
$script:phase = 'A'
$script:uibcEvents = @()
$script:selfEvents = @()
$script:uibcIndex = 0
$script:selfIndex = 0
$script:lastRxTicks = [long]0
$script:wroteJson = $false
$script:holdMs = $HoldMs
$script:selfPulses = $SelfPulses
$script:targetWindowVerified = $false

[System.Windows.Forms.Application]::SetUnhandledExceptionMode([System.Windows.Forms.UnhandledExceptionMode]::ThrowException)
$script:form = New-Object LatencyForm
$script:form.FormBorderStyle = [System.Windows.Forms.FormBorderStyle]::None
$script:form.TopMost = $true
$script:form.StartPosition = [System.Windows.Forms.FormStartPosition]::Manual
$script:form.Bounds = $bounds
$script:form.ShowInTaskbar = $false
$script:form.BackColor = [System.Drawing.Color]::Black

$script:form.CurrentBitmap = $blackBmp

$script:revertTimer = New-Object System.Windows.Forms.Timer
$script:revertTimer.Interval = $HoldMs
$script:revertTimer.Add_Tick({
    $script:form.CurrentBitmap = $blackBmp
    $script:form.Refresh()
    $script:revertTimer.Stop()
})

function Assert-TargetWindow([switch]$RequireForeground) {
    $script:targetWindowVerified = $false
    $elapsed = [System.Diagnostics.Stopwatch]::StartNew()
    do {
        $formHandle = $script:form.Handle
        $attachResult = $null
        $lastSetForegroundWindowResult = $null
        if ($RequireForeground) {
            # Share the foreground input queue only while activating for keyboard input.
            $currentThread = [LatencyForm]::GetCurrentThreadId()
            $foregroundThread = [LatencyForm]::GetWindowThreadProcessId(
                [LatencyForm]::GetForegroundWindow(), [IntPtr]::Zero)
            try {
                if ($foregroundThread -ne 0 -and $foregroundThread -ne $currentThread) {
                    $attachResult = [LatencyForm]::AttachThreadInput($currentThread, $foregroundThread, $true)
                }
                [void][LatencyForm]::BringWindowToTop($formHandle)
                $lastSetForegroundWindowResult = [LatencyForm]::SetForegroundWindow($formHandle)
            } finally {
                if ($attachResult) {
                    [void][LatencyForm]::AttachThreadInput($currentThread, $foregroundThread, $false)
                }
            }
        }
        $script:form.Refresh()
        [DwmApi]::DwmFlush() | Out-Null
        $actual = [System.Windows.Forms.Screen]::FromHandle($formHandle)
        $formBounds = $script:form.Bounds
        $center = $script:form.PointToScreen([System.Drawing.Point]::new(($w -shr 1), ($h -shr 1)))
        $ownsPoint = $script:form.OwnsPoint($center)
        $foregroundHandle = [LatencyForm]::GetForegroundWindow()
        $isForeground = $foregroundHandle -eq $formHandle
        $failed = @(
            if ($actual.DeviceName -ne $target.DeviceName) { 'DeviceName' }
            if ($RequireSecondary -and $actual.Primary) { 'Primary' }
            if (-not $formBounds.Equals($bounds)) { 'Bounds' }
            if (-not $ownsPoint) { 'OwnsPoint' }
            if ($RequireForeground -and -not $isForeground) { 'IsForeground' }
        )
        if ($failed.Count -eq 0) {
            $script:targetWindowVerified = $true
            $script:targetWindowProof = "$($formHandle.ToInt64()) $($center.X) $($center.Y)`n"
            return
        }
        $remainingMs = 5000 - $elapsed.ElapsedMilliseconds
        if ($remainingMs -le 0) { break }
        Start-Sleep -Milliseconds ([Math]::Min(250L, $remainingMs))
    } while ($true)

    $failure = "Stimulus window guard for $($target.DeviceName) failed: $($failed -join ', ')"
    try {
        $foregroundClass = [System.Text.StringBuilder]::new(256)
        $foregroundTitle = [System.Text.StringBuilder]::new(121)
        if ($foregroundHandle -ne [IntPtr]::Zero) {
            [void][LatencyForm]::GetClassNameW($foregroundHandle, $foregroundClass, $foregroundClass.Capacity)
            [void][LatencyForm]::GetWindowTextW($foregroundHandle, $foregroundTitle, $foregroundTitle.Capacity)
        }
        $diag = [ordered]@{
            phase = $script:phase
            dpi_awareness_set = $dpiAwarenessSet
            require_secondary = [bool]$RequireSecondary
            failed_conditions = $failed
            expected = @{
                device_name = $target.DeviceName
                primary = $target.Primary
                bounds = @{ x = $bounds.X; y = $bounds.Y; width = $w; height = $h }
                center = @{ x = $bounds.X + ($w -shr 1); y = $bounds.Y + ($h -shr 1) }
                owns_point = $true
                is_foreground = if ($RequireForeground) { $true } else { $null }
            }
            actual = @{
                device_name = $actual.DeviceName
                primary = $actual.Primary
                bounds = @{ x = $formBounds.X; y = $formBounds.Y; width = $formBounds.Width; height = $formBounds.Height }
                center = @{ x = $center.X; y = $center.Y }
                owns_point = $ownsPoint
                is_foreground = $isForeground
                foreground = @{
                    handle = '0x{0:X}' -f $foregroundHandle.ToInt64()
                    class_name = $foregroundClass.ToString()
                    title = $foregroundTitle.ToString()
                    last_set_foreground_window_result = $lastSetForegroundWindowResult
                    attach_result = $attachResult
                }
            }
            screens = @(foreach ($screen in [System.Windows.Forms.Screen]::AllScreens) {
                $area = $screen.Bounds
                @{
                    device_name = $screen.DeviceName
                    primary = $screen.Primary
                    bounds = @{ x = $area.X; y = $area.Y; width = $area.Width; height = $area.Height }
                }
            })
        }
        $diagPath = [System.IO.Path]::ChangeExtension($OutJson, 'window_diag.json')
        [System.IO.File]::WriteAllText($diagPath, (ConvertTo-Json -InputObject $diag -Depth 5))
    } catch {
        $failure += "; unable to write window diagnostics: $($_.Exception.Message)"
    }
    throw $failure
}

function Write-LatencyJson {
    if ($script:wroteJson) { return }
    $script:wroteJson = $true
    $report = [ordered]@{
        qpc_frequency = $script:freq
        screen_count = $screenCount
        target_screen_index = $targetIndex
        target_device_name = $target.DeviceName
        target_is_primary = [bool]$target.Primary
        target_window_verified = $script:targetWindowVerified
        target_bounds = [ordered]@{ x = $bounds.X; y = $bounds.Y; width = $w; height = $h }
        mixed_input_required = ($MixedReadyFile -ne '')
        uibc_events = $script:uibcEvents
        self_events = $script:selfEvents
    }
    $json = ConvertTo-Json -InputObject $report -Depth 6
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
    [System.IO.File]::WriteAllText($OutJson, $json, $utf8NoBom)
}

function Invoke-UibcFlash([int]$msg, [int]$pointerType, [System.Drawing.Point]$point) {
    if ($script:phase -ne 'A') { return }
    $now = [System.Diagnostics.Stopwatch]::GetTimestamp()
    if ($script:lastRxTicks -ne 0) {
        $gapMs = ([double]($now - $script:lastRxTicks) * 1000.0 / [double]$script:freq)
        if ($gapMs -lt 600) { return }
    }
    $script:lastRxTicks = $now
    $rxTicks = $now
    $rxNs = [long]([decimal]$rxTicks * [decimal]1000000000 / [decimal]$script:freq)
    $script:form.CurrentBitmap = $noiseBmp
    $script:form.Refresh()
    [DwmApi]::DwmFlush() | Out-Null
    $pt = [System.Diagnostics.Stopwatch]::GetTimestamp()
    $pn = [long]([decimal]$pt * [decimal]1000000000 / [decimal]$script:freq)
    $wm = ([double]($pt - $rxTicks) * 1000.0 / [double]$script:freq)
    $ev = [ordered]@{ index = $script:uibcIndex; phase = 'A'; msg = $msg; pointer_type = $pointerType; rx_qpc_ticks = $rxTicks; present_qpc_ticks = $pt; rx_qpc_ns = $rxNs; present_qpc_ns = $pn; win_render_ms = $wm }
    $ev['pointer_screen'] = @{ x = $point.X; y = $point.Y }
    $script:uibcEvents += $ev
    $script:uibcIndex++
    $script:revertTimer.Stop()
    $script:revertTimer.Interval = $script:holdMs
    $script:revertTimer.Start()
}

function Invoke-SelfFlash {
    $tt = [System.Diagnostics.Stopwatch]::GetTimestamp()
    $tn = [long]([decimal]$tt * [decimal]1000000000 / [decimal]$script:freq)
    $script:form.CurrentBitmap = $noiseBmp
    $script:form.Refresh()
    [DwmApi]::DwmFlush() | Out-Null
    $pt = [System.Diagnostics.Stopwatch]::GetTimestamp()
    $pn = [long]([decimal]$pt * [decimal]1000000000 / [decimal]$script:freq)
    $wm = ([double]($pt - $tt) * 1000.0 / [double]$script:freq)
    $ev = [ordered]@{ index = $script:selfIndex; trigger_qpc_ticks = $tt; present_qpc_ticks = $pt; trigger_qpc_ns = $tn; present_qpc_ns = $pn; win_render_ms = $wm }
    $script:selfEvents += $ev
    $script:selfIndex++
    $script:revertTimer.Stop()
    $script:revertTimer.Interval = $script:holdMs
    $script:revertTimer.Start()
}

$script:form.InputCallback = [System.Action[int, int, System.Drawing.Point]] {
    param($msg, $detail, $point)
    if ($script:phase -eq 'A' -and $msg -eq 0x0246) {
        Invoke-UibcFlash $msg $detail $point
    } elseif ($script:phase -eq 'Mixed' -and $msg -ne 0x0246) {
        # Mixed input only logs receipts; it must not trigger RTT flashes.
        $ticks = [System.Diagnostics.Stopwatch]::GetTimestamp()
        $ns = [long]([decimal]$ticks * [decimal]1000000000 / [decimal]$script:freq)
        $ev = [ordered]@{ index = $script:uibcIndex; phase = 'Mixed'; msg = $msg; rx_qpc_ticks = $ticks; rx_qpc_ns = $ns }
        if ($msg -eq 0x020A) { $ev['wheel_delta'] = $detail }
        if ($msg -eq 0x0100) { $ev['virtual_key'] = $detail }
        $script:uibcEvents += $ev
        $script:uibcIndex++
    }
}

$tailTimer = New-Object System.Windows.Forms.Timer
$tailTimer.Interval = 800
$tailTimer.Add_Tick({
    $tailTimer.Stop()
    if ($script:phase -eq 'B' -and $MixedReadyFile -ne '') {
        Assert-TargetWindow -RequireForeground
        $script:phase = 'Mixed'
        [System.IO.File]::WriteAllText($MixedReadyFile, $script:targetWindowProof)
        $tailTimer.Interval = [int]($MixedTailSeconds * 1000)
        $tailTimer.Start()
        return
    }
    Write-LatencyJson
    $script:form.Close()
})

$selfTimer = New-Object System.Windows.Forms.Timer
$selfTimer.Interval = $SelfIntervalMs
$selfTimer.Add_Tick({
    if ($script:selfIndex -ge $script:selfPulses) {
        $selfTimer.Stop()
        $tailTimer.Start()
        return
    }
    Invoke-SelfFlash
    if ($script:selfIndex -ge $script:selfPulses) {
        $selfTimer.Stop()
        $tailTimer.Start()
    }
})

$gapTimer = New-Object System.Windows.Forms.Timer
$gapTimer.Interval = 1200
$gapTimer.Add_Tick({
    $gapTimer.Stop()
    $script:phase = 'B'
    $script:form.CurrentBitmap = $blackBmp
    $script:form.Refresh()
    if ($script:selfPulses -le 0) {
        $tailTimer.Start()
        return
    }
    Invoke-SelfFlash
    if ($script:selfIndex -ge $script:selfPulses) {
        $tailTimer.Start()
    } else {
        $selfTimer.Start()
    }
})

$phaseATimer = New-Object System.Windows.Forms.Timer
$phaseATimer.Interval = [int]($UibcWindowSeconds * 1000.0)
$phaseATimer.Add_Tick({
    $phaseATimer.Stop()
    if ($MixedReadyFile -ne '' -and -not [System.IO.File]::Exists(
            (Join-Path (Split-Path -Parent $OutJson) 'tap_dispatch.json'))) {
        throw 'Tap dispatch did not finish before the next stimulus phase'
    }
    $script:phase = 'Gap'
    $script:form.CurrentBitmap = $blackBmp
    $script:form.Refresh()
    $gapTimer.Start()
})

$script:form.Add_FormClosing({ Write-LatencyJson })

$script:form.Show()
Assert-TargetWindow
[System.IO.File]::WriteAllText($ReadyFile, $script:targetWindowProof)
$phaseATimer.Start()
[System.Windows.Forms.Application]::Run($script:form)
