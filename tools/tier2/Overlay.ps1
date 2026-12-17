# Compare physical DWM bounds to the fresh QDC source, not a cached monitor index.
function Initialize-MiraxOverlayWindow {
    if ('MiraxPatternCover' -as [type]) { return }
    Add-Type @'
using System;
using System.Runtime.InteropServices;
public static class MiraxPatternCover {
    [StructLayout(LayoutKind.Sequential)] struct Rect { public int L,T,R,B; }
    [DllImport("dwmapi.dll")] static extern int DwmGetWindowAttribute(IntPtr h, int attr, out Rect rect, int size);
    [DllImport("dwmapi.dll")] static extern int DwmGetWindowAttribute(IntPtr h, int attr, out int value, int size);
    [DllImport("user32.dll")] static extern bool IsWindowVisible(IntPtr h);
    [DllImport("user32.dll")] static extern bool IsIconic(IntPtr h);
    [DllImport("user32.dll")] static extern IntPtr GetWindow(IntPtr h, uint cmd);
    public static bool Covers(IntPtr window, int x, int y, int width, int height) {
        if (!IsWindowVisible(window) || IsIconic(window) ||
            DwmGetWindowAttribute(window, 14, out int hidden, 4) != 0 || hidden != 0 ||
            DwmGetWindowAttribute(window, 9, out Rect r, 16) != 0 ||
            r.L != x || r.T != y || r.R != x + width || r.B != y + height) return false;
        int remaining = 512;
        for (IntPtr h = GetWindow(window, 3); h != IntPtr.Zero; h = GetWindow(h, 3)) { // GW_HWNDPREV
            if (--remaining == 0) return false;
            if (!IsWindowVisible(h) || IsIconic(h)) continue;
            if (DwmGetWindowAttribute(h, 14, out int cloaked, 4) != 0) return false;
            if (cloaked != 0) continue;
            if (DwmGetWindowAttribute(h, 9, out Rect b, 16) != 0) return false;
            if (b.L < r.R && b.T < r.B && b.R > r.L && b.B > r.T && b.R > b.L && b.B > b.T) return false;
        }
        return true;
    }
}
'@
}

function Assert-MiraxOverlayWindow($Guard) {
    $target = $Guard.Target
    $h = $Guard.Hwnd
    if ($Guard.Lost -or $Guard.Pattern.HasExited -or $h -eq [IntPtr]::Zero -or
        $h -ne [MiraxCastShortcut]::PatternWindow() -or $Guard.Pattern.Id -ne [MiraxCastWindows]::OwnerId($h) -or
        $Guard.Pattern.SessionId -ne [MiraxCastShortcut]::WTSGetActiveConsoleSessionId() -or
        ![MiraxPatternCover]::Covers($h,$target.Left,$target.Top,$target.Width,$target.Height) -or
        !(Get-MiraxInputWait $Guard)) { throw 'Overlay: unverified full-screen pattern' }
}

# Charge each UI exchange or screenshot, including startup and reap, to one observation window.
function Get-MiraxOverlayWait($Guard, $Cycle, [int]$Reserve = 2000, [ValidateSet('8000','14000','18000')][int]$CapMs = 8000) {
    $left = [Math]::Min([long](Get-MiraxInputWait $Guard -CapMs $CapMs), [long]$CapMs - $Cycle.ElapsedMilliseconds)
    return [int][Math]::Max(0L, $left - $Reserve)
}

function Close-MiraxOverlayWorker($Guard, $Cycle, $Worker, [Threading.Tasks.Task[]]$Drains, [switch]$Tree, [ValidateSet('8000','14000','18000')][int]$CapMs = 8000) {
    $reap = [Diagnostics.Stopwatch]::StartNew()
    function ReapTime {
        return [int][Math]::Max(0L, [Math]::Min(2000L - $reap.ElapsedMilliseconds, [long](Get-MiraxOverlayWait $Guard $Cycle 0 -CapMs $CapMs)))
    }
    try {
        if (!$Worker.HasExited) {
            try { $Worker.Kill([bool]$Tree) } catch { if (!$Worker.HasExited) { throw } }
        }
        if (!$Worker.WaitForExit((ReapTime)) -or ($Drains -and ![Threading.Tasks.Task]::WaitAll($Drains,(ReapTime)))) {
            throw 'Overlay: worker retirement not confirmed'
        }
    } catch { $Guard.Lost = $true; throw }
    finally { $Worker.Dispose() }
}

function Stop-MiraxOverlayObserver($Guard, [Exception]$Failure) {
    # A failed request already attempted retirement, even if the reap was unconfirmed.
    if ($null -eq $Guard.Observer -or $Guard.Observer.Retiring) { return }
    try { Stop-MiraxInputObserver $Guard }
    catch {
        if (!$Failure) { throw }
        throw [AggregateException]::new('Overlay: operation and observer reap failed.', [Exception[]]@($Failure, $_.Exception))
    }
}

# The phone must wait for a new link check after each potentially slow UI lookup.
function Invoke-MiraxOverlayPanel($Guard, [int]$AppPid, [scriptblock]$Read, [scriptblock]$Send,
    [scriptblock]$VerifyLive, [scriptblock]$CapturePanel) {
    foreach ($action in 'open','settings','enable','collapse') {
        foreach ($event in 'ready','verified') {
            $row = & $Read | ConvertFrom-Json -DateKind String
            if (!$Guard.Window -or $row.window -cne $Guard.Window -or $row.pid -ne $AppPid -or $row.$event -cne $action) {
                throw 'Overlay: unbound phone step'
            }
            if ($event -eq 'ready') {
                if ($action -eq 'settings') { & $CapturePanel }
                & $VerifyLive
                if ((Get-MiraxInputWait $Guard) -lt 5000) { throw 'Overlay: insufficient time to dispatch' }
                & $Send "GO $action $([DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds() + 4000)"
            } elseif ($action -eq 'enable' -and ($row.checked -isnot [bool] -or !$row.checked)) {
                throw 'Overlay: debug switch not confirmed'
            }
        }
    }
}

function Invoke-MiraxOverlayUi($Guard, [string]$Serial, [int]$AppPid, [string]$SinkName, $Dir,
    [scriptblock]$VerifyLive, [scriptblock]$CapturePanel) {
    $info = [Diagnostics.ProcessStartInfo]::new('uv')
    $info.CreateNoWindow = $true
    $info.UseShellExecute = $false
    $info.RedirectStandardInput = $info.RedirectStandardOutput = $info.RedirectStandardError = $true
    $info.StandardInputEncoding = [Text.Encoding]::ASCII
    foreach ($arg in 'run','--offline','--no-project','--python','3.14','--with','uiautomator2==3.10.2','python','-B',
        "$PSScriptRoot/sink_ui.py",$Serial,$AppPid,$SinkName,'observe-overlay') { $info.ArgumentList.Add($arg) }
    $cycle = [Diagnostics.Stopwatch]::StartNew()
    $wait = { Get-MiraxOverlayWait $Guard $cycle }
    if (!(& $wait)) { throw 'Overlay: no worker time' }
    $errors = $null
    $ui = [Diagnostics.Process]::Start($info)
    try {
        $ui.StandardInput.NewLine = "`n"
        $errors = $ui.StandardError.ReadToEndAsync()
        Invoke-MiraxOverlayPanel $Guard $AppPid -VerifyLive $VerifyLive -CapturePanel $CapturePanel -Read {
            $line = Wait-MiraxInputObserverTask ($ui.StandardOutput.ReadLineAsync()) $wait
            if (!$line -or $line.Length -gt 4096) { throw 'Overlay: unavailable phone observation' }
            $line >> "$Dir/overlay-ui.jsonl"
            $cycle.Restart()
            $line
        } -Send {
            param($command)
            $cycle.Restart()
            if ((& $wait) -lt 4000) { throw 'Overlay: no time for the phone reply' }
            $null = Wait-MiraxInputObserverTask ($ui.StandardInput.WriteLineAsync($command)) $wait
        }
        $ui.StandardInput.Close()
        if (!$ui.WaitForExit((& $wait)) -or $ui.ExitCode -ne 0) { throw 'Overlay: incomplete phone steps' }
    } finally {
        Close-MiraxOverlayWorker $Guard $cycle $ui $errors -Tree
        if ($errors -and $errors.Result) { $errors.Result > "$Dir/overlay-ui.err" }
    }
}

# Keep PNG bytes in memory until both the phone and the pattern are revalidated.
function Save-MiraxOverlayFrame($Guard, [string]$Serial, $Dir, $Name, [scriptblock]$VerifyLive, [string]$CaptureDisplayId = $null) {
    function ReadBootSeconds {
        $value = Invoke-MiraxInputRead $Guard adb @('-s',$Serial,'shell','read -r up rest < /proc/uptime && echo "$up"')
        if ($value -isnot [string] -or $value -cnotmatch '^\d{1,9}\.\d{2}$') { throw 'Overlay: missing phone clock' }
        return $value
    }
    $before = ReadBootSeconds
    & $VerifyLive
    $startUtc = [DateTimeOffset]::UtcNow
    $cycle = [Diagnostics.Stopwatch]::StartNew()
    if (!(Get-MiraxOverlayWait $Guard $cycle)) { throw 'Overlay: no capture time' }
    $bytes = [IO.MemoryStream]::new()
    try {
        $drains = @()
        # Fold devices need the pinned SurfaceFlinger display, otherwise screencap writes a warning instead of a PNG.
        $captureArgs = @('-s',$Serial,'exec-out','screencap','-p')
        if (-not [string]::IsNullOrEmpty($CaptureDisplayId)) { $captureArgs += '-d', $CaptureDisplayId }
        $reader = Start-MiraxInputRead adb $captureArgs
        try {
            $drains += $reader.StandardOutput.BaseStream.CopyToAsync($bytes)
            $drains += $reader.StandardError.ReadToEndAsync()
            if (!$reader.WaitForExit((Get-MiraxOverlayWait $Guard $cycle)) -or $reader.ExitCode -ne 0 -or
                ![Threading.Tasks.Task]::WaitAll($drains,(Get-MiraxOverlayWait $Guard $cycle)) -or $drains[1].Result -or
                !(Get-MiraxOverlayWait $Guard $cycle) -or $bytes.Length -gt 16MB) { throw 'Overlay: screen capture failed' }
            $endUtc = [DateTimeOffset]::UtcNow
        } finally { Close-MiraxOverlayWorker $Guard $cycle $reader $drains }
        & $VerifyLive
        $after = ReadBootSeconds
        if ($bytes.Length -lt 33 -or !(Test-MiraxPngBytes $bytes.GetBuffer())) {
            throw 'Overlay: missing PNG'
        }
        $file = [IO.File]::Open("$Dir/$Name.png",'CreateNew')
        try { $bytes.WriteTo($file) } finally { $file.Dispose() }
        [ordered]@{Name=$Name;Begin=$startUtc.ToString('o');End=$endUtc.ToString('o');Screen=$Guard.Target.Screen;
            Before=$before;After=$after;Dpi=$Guard.Dpi;
            Hwnd=$Guard.Hwnd.ToInt64();PatternPid=$Guard.Pattern.Id;Window=$Guard.Window} | ConvertTo-Json -Compress >> "$Dir/overlay-captures.jsonl"
    } finally { $bytes.Dispose() }
}
