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
    [string]$ExpectedDeviceName = ''
)

$ErrorActionPreference = 'Stop'
Add-Type -AssemblyName System.Windows.Forms
Add-Type -AssemblyName System.Drawing

Add-Type -TypeDefinition @'
using System.Runtime.InteropServices;
public static class DwmApi {
    [DllImport("dwmapi.dll")]
    public static extern int DwmFlush();
}
'@ -ErrorAction Stop

Add-Type -TypeDefinition @'
using System;
using System.Windows.Forms;
public class LatencyForm : Form {
    public Action<int> PointerDownCallback;
    public System.Drawing.Bitmap CurrentBitmap;
    public LatencyForm() {
        this.DoubleBuffered = true;
        this.SetStyle(ControlStyles.AllPaintingInWmPaint | ControlStyles.UserPaint | ControlStyles.OptimizedDoubleBuffer, true);
    }
    protected override void OnPaint(PaintEventArgs e) {
        if (CurrentBitmap != null) e.Graphics.DrawImageUnscaled(CurrentBitmap, 0, 0);
        base.OnPaint(e);
    }
    protected override void WndProc(ref Message m) {
        if (m.Msg == 0x0201 || m.Msg == 0x0246) {
            var cb = PointerDownCallback;
            if (cb != null) { try { cb(m.Msg); } catch { } }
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

function Write-LatencyJson {
    if ($script:wroteJson) { return }
    $script:wroteJson = $true
    $report = [ordered]@{
        qpc_frequency = $script:freq
        screen_count = $screenCount
        target_screen_index = $targetIndex
        target_device_name = $target.DeviceName
        target_is_primary = [bool]$target.Primary
        target_bounds = [ordered]@{ x = $bounds.X; y = $bounds.Y; width = $w; height = $h }
        uibc_events = $script:uibcEvents
        self_events = $script:selfEvents
    }
    $json = ConvertTo-Json -InputObject $report -Depth 6
    $utf8NoBom = New-Object System.Text.UTF8Encoding($false)
    [System.IO.File]::WriteAllText($OutJson, $json, $utf8NoBom)
}

function Invoke-UibcFlash([int]$msg) {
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
    $ev = [ordered]@{ index = $script:uibcIndex; msg = $msg; rx_qpc_ticks = $rxTicks; present_qpc_ticks = $pt; rx_qpc_ns = $rxNs; present_qpc_ns = $pn; win_render_ms = $wm }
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

$script:form.PointerDownCallback = [System.Action[int]] { param($m) Invoke-UibcFlash $m }

$tailTimer = New-Object System.Windows.Forms.Timer
$tailTimer.Interval = 800
$tailTimer.Add_Tick({
    $tailTimer.Stop()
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
    $script:phase = 'Gap'
    $script:form.CurrentBitmap = $blackBmp
    $script:form.Refresh()
    $gapTimer.Start()
})

$script:form.Add_FormClosing({ Write-LatencyJson })

$script:form.Show()
$script:form.Activate()
$script:form.Refresh()
[DwmApi]::DwmFlush() | Out-Null
[System.IO.File]::WriteAllText($ReadyFile, 'ready', [System.Text.Encoding]::UTF8)
$phaseATimer.Start()
[System.Windows.Forms.Application]::Run($script:form)
