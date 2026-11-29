# Inspect the Win+K Cast pane; connect only to one exact, bounded OCR match.
param(
    [switch]$Connect,
    [string]$ExpectedName = 'TrebleDroid vanilla',
    [string]$CastReference,
    [switch]$SelfTest
)

$ErrorActionPreference = 'Stop'

function Get-WinRTAsTaskMethod {
    Add-Type -AssemblyName System.Runtime.WindowsRuntime
    $methods = @([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object {
        $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and
        $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1'
    })
    if ($methods.Count -ne 1 -or $methods[0] -isnot [System.Reflection.MethodInfo] -or
        -not $methods[0].IsGenericMethodDefinition) {
        throw 'Exactly one generic WinRT AsTask method is required'
    }
    return $methods[0]
}

function Get-ExactTarget($lines, [string]$name) {
    if ([string]::IsNullOrWhiteSpace($name)) { throw 'ExpectedName must not be blank' }
    $matches = @($lines | Where-Object {
        [string]::Equals(([string]$_.Text).Trim(), $name.Trim(),
            [System.StringComparison]::OrdinalIgnoreCase)
    })
    if ($matches.Count -ne 1) { return $null }
    return $matches[0]
}

function Assert-ConnectPath([bool]$connect, [bool]$shellHostFallback) {
    if ($connect -and -not $shellHostFallback) {
        throw 'Connection requires the guarded ShellHost fallback'
    }
}

function Test-Bounds([int]$x, [int]$y, [int]$w, [int]$h,
                     [int]$left, [int]$top, [int]$width, [int]$height) {
    return ($w -gt 0 -and $h -gt 0 -and $width -gt 0 -and $height -gt 0 -and
        [long]$x -ge $left -and [long]$y -ge $top -and
        ([long]$x + $w) -le ([long]$left + $width) -and
        ([long]$y + $h) -le ([long]$top + $height))
}

function Assert-FallbackCrop($crop,
                             [int]$left, [int]$top, [int]$width, [int]$height) {
    if (-not (Test-Bounds $crop.X $crop.Y $crop.W $crop.H $left $top $width $height)) {
        throw 'ShellHost window does not contain the crop'
    }
}

function Test-Finite([double]$value) {
    return (-not [double]::IsNaN($value) -and -not [double]::IsInfinity($value))
}

function Assert-PixelGate($reference, $first, $fresh, $crop) {
    $title = @{ X = 18; Y = 398; W = 210; H = 42 }
    $row = @{ X = 28; Y = 480; W = 250; H = 70 }
    if ($reference.Width -ne $crop.W -or $reference.Height -ne $crop.H -or
        $first.Width -ne $crop.W -or $first.Height -ne $crop.H -or
        $fresh.Width -ne $crop.W -or $fresh.Height -ne $crop.H -or
        -not (Test-Bounds $title.X $title.Y $title.W $title.H 0 0 $crop.W $crop.H) -or
        -not (Test-Bounds $row.X $row.Y $row.W $row.H 0 0 $crop.W $crop.H)) {
        throw 'Reference or Cast crop dimensions/ROI invalid'
    }
    for ($y = $title.Y; $y -lt $title.Y + $title.H; $y++) {
        for ($x = $title.X; $x -lt $title.X + $title.W; $x++) {
            if ($reference.GetPixel($x, $y).ToArgb() -ne $first.GetPixel($x, $y).ToArgb() -or
                $reference.GetPixel($x, $y).ToArgb() -ne $fresh.GetPixel($x, $y).ToArgb()) {
                throw 'Cast title differs from OFF reference'
            }
        }
    }
    $changed = 0
    for ($y = $row.Y; $y -lt $row.Y + $row.H; $y++) {
        for ($x = $row.X; $x -lt $row.X + $row.W; $x++) {
            if ($first.GetPixel($x, $y).ToArgb() -ne $fresh.GetPixel($x, $y).ToArgb()) {
                throw 'Cast target row changed before click'
            }
            if ($reference.GetPixel($x, $y).ToArgb() -ne $first.GetPixel($x, $y).ToArgb()) {
                $changed++
            }
        }
    }
    if ($changed -eq 0) { throw 'Cast target row matches OFF reference' }
}

function Assert-OcrBounds($target, $crop, $rect, [bool]$requireRow,
                          [int]$ocrX = 0, [int]$ocrY = 0) {
    $words = @($target.Words)
    if ($words.Count -eq 0) { throw 'OCR match has no word bounds' }
    $x1 = [double]::MaxValue; $y1 = [double]::MaxValue
    $x2 = [double]::MinValue; $y2 = [double]::MinValue
    foreach ($word in $words) {
        $b = $word.BoundingRect
        if (-not (Test-Finite $b.X) -or -not (Test-Finite $b.Y) -or
            -not (Test-Finite $b.Width) -or -not (Test-Finite $b.Height) -or
            $b.Width -le 0 -or $b.Height -le 0 -or
            -not (Test-Finite ($b.X + $b.Width)) -or
            -not (Test-Finite ($b.Y + $b.Height))) { throw 'Invalid OCR word rectangle' }
        $x1 = [math]::Min($x1, $ocrX + $b.X); $y1 = [math]::Min($y1, $ocrY + $b.Y)
        $x2 = [math]::Max($x2, $ocrX + $b.X + $b.Width)
        $y2 = [math]::Max($y2, $ocrY + $b.Y + $b.Height)
    }
    if ($requireRow -and ($x1 -lt 28 -or $y1 -lt 480 -or $x2 -gt 278 -or $y2 -gt 550)) {
        throw 'OCR match is outside approved target row'
    }
    $left = [int][math]::Floor($x1); $top = [int][math]::Floor($y1)
    $right = [int][math]::Ceiling($x2); $bottom = [int][math]::Ceiling($y2)
    if (-not (Test-Bounds $left $top ($right - $left) ($bottom - $top) 0 0 $crop.W $crop.H) -or
        -not (Test-Bounds ($crop.X + $left) ($crop.Y + $top) ($right - $left) ($bottom - $top) `
            $rect.L $rect.T ($rect.R - $rect.L) ($rect.B - $rect.T))) {
        throw 'OCR match is outside Cast pane or crop'
    }
    return @($x1, $y1, $x2, $y2)
}

function Assert-ReferencePath([string]$path) {
    $approved = 'C:/Users/User/AppData/Local/Temp/opencode/mirax/click-phh-evidence-20261023-094740-466/cast-crop.png'
    if ([string]::IsNullOrWhiteSpace($path) -or
        -not [string]::Equals([System.IO.Path]::GetFullPath($path),
            [System.IO.Path]::GetFullPath($approved), [System.StringComparison]::OrdinalIgnoreCase) -or
        -not [System.IO.File]::Exists($path)) {
        throw 'Explicit approved OFF CastReference is required for connection'
    }
}

function Get-Crop([int]$screenX, [int]$screenY, [int]$screenW, [int]$screenH,
                  [int]$castX, [int]$castY, [int]$castW, [int]$castH) {
    if (-not (Test-Bounds $castX $castY $castW $castH $screenX $screenY $screenW $screenH)) {
        throw 'Cast window rectangle is invalid or offscreen'
    }
    $maxW = [math]::Min(640, [math]::Floor($screenW / 4))
    $maxH = [math]::Min(900, [math]::Floor($screenH * 3 / 4))
    if ($maxW -lt 1 -or $maxH -lt 1) { throw 'Screen is too small to inspect safely' }
    if ($castW -le $maxW -and $castH -le $maxH) {
        return [pscustomobject]@{ X = $castX; Y = $castY; W = $castW; H = $castH }
    }
    $width = [int][math]::Min($maxW, $castW)
    $height = [int][math]::Min($maxH, $castH)
    return [pscustomobject]@{
        X = $castX + $castW - $width
        Y = $castY + $castH - $height
        W = $width
        H = $height
    }
}

if ($SelfTest) {
    if ($PSVersionTable.PSEdition -eq 'Desktop' -and $PSVersionTable.PSVersion.Major -eq 5) {
        $asTaskMethod = Get-WinRTAsTaskMethod
        $null = [Windows.Storage.StorageFile, Windows.Foundation, ContentType = WindowsRuntime]
        $closedMethod = $asTaskMethod.MakeGenericMethod([Windows.Storage.StorageFile])
        if ($closedMethod.GetParameters().Count -ne 1 -or
            $closedMethod.GetParameters()[0].ParameterType.GetGenericTypeDefinition().Name -ne 'IAsyncOperation`1') {
            throw 'WinRT AsTask reflection self-test failed'
        }
        Write-Host 'PASS: Windows PowerShell 5.1 WinRT AsTask generic method'
    }
    $one = @([pscustomobject]@{ Text = ' trebleDroid VANILLA ' })
    if (-not (Get-ExactTarget $one 'TrebleDroid vanilla') -or
        (Get-ExactTarget @($one[0], $one[0]) 'TrebleDroid vanilla') -or
        (Get-ExactTarget @([pscustomobject]@{ Text = 'TrebleDroid vanilla extra' }) 'TrebleDroid vanilla') -or
        (Get-ExactTarget @([pscustomobject]@{ Text = 'vanilla' }) 'TrebleDroid vanilla')) {
        throw 'Exact identity self-test failed'
    }
    $blankRejected = $false
    try { Get-ExactTarget $one ' ' | Out-Null } catch { $blankRejected = $true }
    $unguardedRejected = $false
    try { Assert-ConnectPath $true $false } catch { $unguardedRejected = $true }
    Assert-ConnectPath $true $true
    if (-not $unguardedRejected) { throw 'Unguarded Cast connection self-test failed' }
    $crop = Get-Crop 0 0 1600 1200 1100 200 500 950
    $small = Get-Crop 0 0 1600 1200 1250 200 300 600
    $shellCrop = Get-Crop 0 0 1600 1200 0 0 1600 1100
    Assert-FallbackCrop $crop 1100 200 500 950
    $outsideRejected = $false
    try { Assert-FallbackCrop $crop 1250 200 300 600 } catch { $outsideRejected = $true }
    $offscreenRejected = $false
    try { Get-Crop 0 0 1600 1200 1500 0 200 300 | Out-Null } catch { $offscreenRejected = $true }
    if (-not $blankRejected -or -not $offscreenRejected -or
        -not $outsideRejected -or
        $crop.X -ne 1200 -or $crop.Y -ne 250 -or $crop.W -ne 400 -or $crop.H -ne 900 -or
        $shellCrop.X -ne 1200 -or $shellCrop.Y -ne 200 -or
        $small.X -ne 1250 -or $small.W -ne 300 -or
        -not (Test-Bounds 1200 300 400 900 0 0 1600 1200) -or
        (Test-Bounds 1590 1100 20 20 0 0 1600 1200) -or
        (Test-Bounds 0 0 0 1 0 0 1600 1200)) {
        throw 'Crop geometry self-test failed'
    }
    $missingRejected = $false
    try { Assert-ReferencePath '' } catch { $missingRejected = $true }
    $wrongReferenceRejected = $false
    try { Assert-ReferencePath $PSCommandPath } catch { $wrongReferenceRejected = $true }
    if (-not $missingRejected -or -not $wrongReferenceRejected -or (Test-Finite ([double]::NaN)) -or
        (Test-Finite ([double]::PositiveInfinity)) -or -not (Test-Finite 2.5)) {
        throw 'Reference/finite self-test failed'
    }
    $testRect = [pscustomobject]@{ L = 1200; T = 200; R = 1600; B = 1100 }
    $testCrop = [pscustomobject]@{ X = 1200; Y = 200; W = 384; H = 810 }
    $testWord = [pscustomobject]@{ BoundingRect = [pscustomobject]@{ X = 40; Y = 490; Width = 120; Height = 20 } }
    $testLine = [pscustomobject]@{ Words = @($testWord) }
    if ((Assert-OcrBounds $testLine $testCrop $testRect $true).Count -ne 4 -or
        (Assert-OcrBounds ([pscustomobject]@{ Words = @([pscustomobject]@{
            BoundingRect = [pscustomobject]@{ X = 40; Y = 300; Width = 120; Height = 20 }
        }) }) $testCrop $testRect $false).Count -ne 4) {
        throw 'OCR row/control center self-test failed'
    }
    $rowWord = [pscustomobject]@{ BoundingRect = [pscustomobject]@{
        X = 33; Y = 18; Width = 114; Height = 14
    } }
    $rowBox = Assert-OcrBounds ([pscustomobject]@{ Words = @($rowWord) }) `
        $testCrop $testRect $true 32 480
    if (($rowBox -join ',') -ne '65,498,179,512') { throw 'OCR row offset self-test failed' }
    $outsideRowRejected = $false
    try {
        Assert-OcrBounds ([pscustomobject]@{ Words = @([pscustomobject]@{
            BoundingRect = [pscustomobject]@{ X = 247; Y = 18; Width = 10; Height = 14 }
        }) }) $testCrop $testRect $true 32 480 | Out-Null
    } catch { $outsideRowRejected = $true }
    if (-not $outsideRowRejected) { throw 'Offset OCR ROI self-test failed' }
    foreach ($bad in @(
        [pscustomobject]@{ X = 27; Y = 490; Width = 120; Height = 20 },
        [pscustomobject]@{ X = 40; Y = 490; Width = 240; Height = 20 },
        [pscustomobject]@{ X = 40; Y = 490; Width = [double]::NaN; Height = 20 },
        [pscustomobject]@{ X = 40; Y = 490; Width = 0; Height = 20 }
    )) {
        $rejected = $false
        try { Assert-OcrBounds ([pscustomobject]@{ Words = @([pscustomobject]@{ BoundingRect = $bad }) }) `
            $testCrop $testRect $true | Out-Null } catch { $rejected = $true }
        if (-not $rejected) { throw 'Invalid OCR ROI self-test failed' }
    }
    Add-Type -AssemblyName System.Drawing
    $off = New-Object System.Drawing.Bitmap 384, 810
    $on = New-Object System.Drawing.Bitmap 384, 810
    $fresh = New-Object System.Drawing.Bitmap 384, 810
    try {
        $on.SetPixel(40, 490, [System.Drawing.Color]::White)
        $fresh.SetPixel(40, 490, [System.Drawing.Color]::White)
        Assert-PixelGate $off $on $fresh $testCrop
        $fresh.SetPixel(40, 490, [System.Drawing.Color]::Transparent)
        $rejected = $false
        try { Assert-PixelGate $off $on $fresh $testCrop } catch { $rejected = $true }
        if (-not $rejected) { throw 'Changed row self-test failed' }
        $fresh.SetPixel(40, 490, [System.Drawing.Color]::White)
        $on.SetPixel(20, 410, [System.Drawing.Color]::White)
        $rejected = $false
        try { Assert-PixelGate $off $on $fresh $testCrop } catch { $rejected = $true }
        if (-not $rejected) { throw 'Changed title self-test failed' }
        $on.SetPixel(20, 410, [System.Drawing.Color]::Transparent)
        $fresh.SetPixel(20, 410, [System.Drawing.Color]::White)
        $rejected = $false
        try { Assert-PixelGate $off $on $fresh $testCrop } catch { $rejected = $true }
        if (-not $rejected) { throw 'Changed recapture title self-test failed' }
        $fresh.SetPixel(20, 410, [System.Drawing.Color]::Transparent)
        $on.SetPixel(40, 490, [System.Drawing.Color]::Transparent)
        $fresh.SetPixel(40, 490, [System.Drawing.Color]::Transparent)
        $rejected = $false
        try { Assert-PixelGate $off $on $fresh $testCrop } catch { $rejected = $true }
        if (-not $rejected) { throw 'OFF target row self-test failed' }
        $rejected = $false
        try { Assert-PixelGate $off $on $fresh ([pscustomobject]@{ W = 200; H = 810 }) } catch { $rejected = $true }
        if (-not $rejected) { throw 'Invalid dimension/ROI self-test failed' }
    } finally { $off.Dispose(); $on.Dispose(); $fresh.Dispose() }
    Write-Host 'PASS: identity, reference policy, finite, bounds, OCR ROI, title and target pixels'
    return
}

if ([string]::IsNullOrWhiteSpace($ExpectedName)) { throw 'ExpectedName must not be blank' }
if ($Connect -and -not $PSBoundParameters.ContainsKey('ExpectedName')) {
    throw 'Provide -ExpectedName explicitly when connecting'
}
if ($Connect) {
    if ($PSVersionTable.PSEdition -ne 'Desktop' -or $PSVersionTable.PSVersion.Major -ne 5) {
        throw 'Connection requires Windows PowerShell 5.1 Desktop for WinRT OCR'
    }
}
Add-Type -AssemblyName System.Drawing
Add-Type -AssemblyName System.Windows.Forms
Add-Type @'
using System;
using System.Runtime.InteropServices;
using System.Text;
public class PhhClick {
    [DllImport("user32.dll")] public static extern bool SetProcessDpiAwarenessContext(IntPtr v);
    [DllImport("user32.dll")] public static extern int GetSystemMetrics(int i);
    [DllImport("user32.dll")] public static extern uint SendInput(uint n, INPUT[] inputs, int cb);
    [DllImport("user32.dll")] public static extern bool GetWindowRect(IntPtr h, out RECT r);
    [DllImport("user32.dll")] public static extern bool EnumWindows(EnumProc cb, IntPtr l);
    [DllImport("user32.dll")] public static extern int GetClassName(IntPtr h, StringBuilder s, int n);
    [DllImport("user32.dll")] public static extern bool IsWindowVisible(IntPtr h);
    [DllImport("user32.dll")] public static extern void keybd_event(byte vk, byte scan, uint flags, UIntPtr extra);
    [DllImport("user32.dll")] public static extern IntPtr FindWindow(string cls, string title);
    [DllImport("user32.dll")] public static extern bool SetForegroundWindow(IntPtr h);
    [DllImport("user32.dll")] public static extern IntPtr GetForegroundWindow();
    [DllImport("user32.dll")] public static extern uint GetWindowThreadProcessId(IntPtr h, out uint pid);
    [DllImport("user32.dll")] public static extern uint GetWindowThreadProcessId(IntPtr h, IntPtr unused);
    [DllImport("kernel32.dll")] public static extern uint GetCurrentThreadId();
    [DllImport("user32.dll")] public static extern bool AttachThreadInput(uint a, uint b, bool attach);
    [DllImport("user32.dll")] public static extern bool GetLastInputInfo(ref LASTINPUTINFO info);
    [DllImport("kernel32.dll")] public static extern uint GetTickCount();
    public delegate bool EnumProc(IntPtr h, IntPtr l);
    public struct RECT { public int L, T, R, B; }
    public struct LASTINPUTINFO { public uint cbSize, dwTime; }
    [StructLayout(LayoutKind.Sequential)]
    public struct MOUSEINPUT {
        public int dx, dy; public uint mouseData, dwFlags, time; public UIntPtr dwExtraInfo;
    }
    [StructLayout(LayoutKind.Sequential)]
    public struct INPUT { public uint type; public MOUSEINPUT mi; }
    public static IntPtr CastHwnd;
    public static int CastCount;
    public static uint LastInputTick() {
        var info = new LASTINPUTINFO { cbSize = (uint)Marshal.SizeOf(typeof(LASTINPUTINFO)) };
        if (!GetLastInputInfo(ref info)) throw new InvalidOperationException("Cannot read last input tick");
        return info.dwTime;
    }
    public static uint IdleMilliseconds() {
        return unchecked(GetTickCount() - LastInputTick());
    }
    public static void Chord() {
        IntPtr tray = FindWindow("Shell_TrayWnd", null);
        IntPtr fg = GetForegroundWindow();
        if (tray == IntPtr.Zero || fg == IntPtr.Zero) throw new InvalidOperationException("No desktop taskbar");
        uint trayPid;
        GetWindowThreadProcessId(tray, out trayPid);
        if (trayPid == 0 || System.Diagnostics.Process.GetProcessById((int)trayPid).ProcessName != "explorer")
            throw new InvalidOperationException("Taskbar owner is not explorer");
        uint fgThread = GetWindowThreadProcessId(fg, IntPtr.Zero);
        uint me = GetCurrentThreadId();
        bool attached = fgThread != 0 && AttachThreadInput(me, fgThread, true);
        try {
            SetForegroundWindow(tray);
            keybd_event(0x5B, 0, 0, UIntPtr.Zero);
            try {
                keybd_event(0x4B, 0, 0, UIntPtr.Zero);
                System.Threading.Thread.Sleep(80);
            } finally {
                keybd_event(0x4B, 0, 2, UIntPtr.Zero);
                keybd_event(0x5B, 0, 2, UIntPtr.Zero);
            }
        } finally {
            if (attached) AttachThreadInput(me, fgThread, false);
        }
    }
    public static void FindCast() {
        CastHwnd = IntPtr.Zero;
        CastCount = 0;
        EnumWindows((h, l) => {
            var sb = new StringBuilder(256);
            GetClassName(h, sb, 256);
            if (sb.ToString() == "ControlCenterWindow" && IsWindowVisible(h)) {
                CastHwnd = h;
                CastCount++;
            }
            return true;
        }, IntPtr.Zero);
    }
    public static void Click(int x, int y) {
        int vx = GetSystemMetrics(76), vy = GetSystemMetrics(77);
        int vw = GetSystemMetrics(78), vh = GetSystemMetrics(79);
        int ax = (int)Math.Round((x - vx) * 65535.0 / Math.Max(vw - 1, 1));
        int ay = (int)Math.Round((y - vy) * 65535.0 / Math.Max(vh - 1, 1));
        INPUT[] one = new INPUT[1];
        one[0].type = 0;
        one[0].mi.dx = ax; one[0].mi.dy = ay;
        one[0].mi.dwFlags = 0x0001 | 0x8000 | 0x4000;
        if (SendInput(1, one, Marshal.SizeOf(typeof(INPUT))) != 1) throw new InvalidOperationException("Mouse move failed");
        System.Threading.Thread.Sleep(40);
        one[0].mi.dwFlags = 0x0002 | 0x8000 | 0x4000;
        if (SendInput(1, one, Marshal.SizeOf(typeof(INPUT))) != 1) throw new InvalidOperationException("Mouse down failed");
        try { System.Threading.Thread.Sleep(30); }
        finally {
            one[0].mi.dwFlags = 0x0004 | 0x8000 | 0x4000;
            if (SendInput(1, one, Marshal.SizeOf(typeof(INPUT))) != 1) throw new InvalidOperationException("Mouse up failed");
        }
    }
}
'@

function Get-Topology {
    $screens = [System.Windows.Forms.Screen]::AllScreens
    if ($screens.Count -ne 1 -or [PhhClick]::GetSystemMetrics(80) -ne 1) {
        throw 'One interactive Windows screen is required'
    }
    $b = $screens[0].Bounds
    if ($b.Width -lt 1 -or $b.Height -lt 1 -or
        $b.X -ne [PhhClick]::GetSystemMetrics(76) -or
        $b.Y -ne [PhhClick]::GetSystemMetrics(77) -or
        $b.Width -ne [PhhClick]::GetSystemMetrics(78) -or
        $b.Height -ne [PhhClick]::GetSystemMetrics(79)) { throw 'Display topology is inconsistent' }
    return "$($b.X),$($b.Y),$($b.Width),$($b.Height)"
}

function Assert-ShellForeground([IntPtr]$cast) {
    $foreground = [PhhClick]::GetForegroundWindow()
    if ($foreground -eq [IntPtr]::Zero -or -not [PhhClick]::IsWindowVisible($cast)) {
        throw 'Cast pane is not visible and foreground'
    }
    [uint32]$foregroundPid = 0
    [void][PhhClick]::GetWindowThreadProcessId($foreground, [ref]$foregroundPid)
    [uint32]$castPid = 0
    [void][PhhClick]::GetWindowThreadProcessId($cast, [ref]$castPid)
    if ($foregroundPid -eq 0 -or $foregroundPid -ne $castPid -or
        (Get-Process -Id $foregroundPid -ErrorAction Stop).ProcessName -notin @('ShellExperienceHost', 'ShellHost')) {
        throw 'Foreground window is not the Cast ShellHost process'
    }
}

function Get-ShellHostForeground {
    $window = [PhhClick]::GetForegroundWindow()
    if ($window -eq [IntPtr]::Zero -or -not [PhhClick]::IsWindowVisible($window)) {
        throw 'No visible foreground ShellHost window'
    }
    [uint32]$shellPid = 0
    if ([PhhClick]::GetWindowThreadProcessId($window, [ref]$shellPid) -eq 0 -or
        $shellPid -eq 0 -or
        (Get-Process -Id $shellPid -ErrorAction Stop).ProcessName -ne 'ShellHost') {
        throw 'Foreground window is not verified ShellHost'
    }
    return $window
}

function Wait-ShellHostForeground([uint32]$expectedTick, [string]$expectedTopology) {
    for ($i = 0; $i -lt 20; $i++) {
        if ((Get-Topology) -ne $expectedTopology -or
            [PhhClick]::LastInputTick() -ne $expectedTick) {
            throw 'Input or topology changed while waiting for ShellHost'
        }
        [PhhClick]::FindCast()
        if ([PhhClick]::CastCount -ne 0) {
            throw 'Cast pane enumeration changed while waiting for ShellHost'
        }
        try {
            return Get-ShellHostForeground
        } catch {
            if ($_.Exception.Message -notin @(
                'No visible foreground ShellHost window',
                'Foreground window is not verified ShellHost')) { throw }
        }
        Start-Sleep -Milliseconds 200
    }
    throw 'ShellHost did not become foreground after Win+K'
}

[void][PhhClick]::SetProcessDpiAwarenessContext([IntPtr]::new(-4))
$topology = Get-Topology
if ([PhhClick]::IdleMilliseconds() -lt 120000) { throw 'Recent workstation input; aborting' }
$opened = $false
$clicked = $false
$shellHostFallback = $false
$attemptedFallback = $false
$openedShellHost = [IntPtr]::Zero
$beforeChordForeground = [IntPtr]::Zero
$chordInputTick = [uint32]0
try {
    [PhhClick]::FindCast()
    if ([PhhClick]::CastCount -eq 0) {
        if ($Connect) { Assert-ReferencePath $CastReference }
        if ((Get-Topology) -ne $topology -or [PhhClick]::IdleMilliseconds() -lt 120000) {
            throw 'Idle or topology changed before input'
        }
        $beforeChordForeground = [PhhClick]::GetForegroundWindow()
        $opened = $true
        [PhhClick]::Chord()
        $chordInputTick = [PhhClick]::LastInputTick()
        for ($i = 0; $i -lt 30; $i++) {
            Start-Sleep -Milliseconds 200
            [PhhClick]::FindCast()
            if ([PhhClick]::CastCount -ne 0) { break }
        }
    }
    if ([PhhClick]::CastCount -gt 1) { throw 'Exactly one visible Cast pane is required' }
    if ([PhhClick]::CastCount -eq 0) {
        $attemptedFallback = $true
        $cast = Wait-ShellHostForeground $chordInputTick $topology
        if (-not $opened -or $cast -eq $beforeChordForeground) {
            throw 'Cannot prove the ShellHost window was opened by this script'
        }
        $openedShellHost = $cast
        $shellHostFallback = $true
    } else {
        $cast = [PhhClick]::CastHwnd
        Assert-ShellForeground $cast
    }
    Assert-ConnectPath $Connect.IsPresent $shellHostFallback
    if ((Get-Topology) -ne $topology) { throw 'Display topology changed before capture' }
    $rect = New-Object PhhClick+RECT
    if (-not [PhhClick]::GetWindowRect($cast, [ref]$rect)) { throw 'Cannot read Cast pane rectangle' }
    $bounds = [System.Windows.Forms.Screen]::AllScreens[0].Bounds
    $crop = Get-Crop $bounds.X $bounds.Y $bounds.Width $bounds.Height `
        $rect.L $rect.T ($rect.R - $rect.L) ($rect.B - $rect.T)
    if ($shellHostFallback) {
        Assert-FallbackCrop $crop $rect.L $rect.T ($rect.R - $rect.L) ($rect.B - $rect.T)
    }
    if ((Get-Topology) -ne $topology) { throw 'Display topology changed before capture' }
    if ($shellHostFallback) {
        [PhhClick]::FindCast()
        if ([PhhClick]::CastCount -ne 0 -or (Get-ShellHostForeground) -ne $cast) {
            throw 'ShellHost Cast window became ambiguous before capture'
        }
    } else {
        Assert-ShellForeground $cast
    }
    $captureRect = New-Object PhhClick+RECT
    if (-not [PhhClick]::GetWindowRect($cast, [ref]$captureRect) -or
        $captureRect.L -ne $rect.L -or $captureRect.T -ne $rect.T -or
        $captureRect.R -ne $rect.R -or $captureRect.B -ne $rect.B) {
        throw 'Cast pane moved before capture'
    }
    $runDir = Join-Path 'C:/Users/User/AppData/Local/Temp/opencode/mirax' `
        ('click-phh-evidence-' + (Get-Date -Format 'yyyyMMdd-HHmmss-fff'))
    [void][System.IO.Directory]::CreateDirectory($runDir)
    $path = Join-Path $runDir 'cast-crop.png'
    $bmp = New-Object System.Drawing.Bitmap $crop.W, $crop.H
    $g = [System.Drawing.Graphics]::FromImage($bmp)
    try {
        $g.CopyFromScreen($crop.X, $crop.Y, 0, 0,
            (New-Object System.Drawing.Size $crop.W, $crop.H))
        $bmp.Save($path, [System.Drawing.Imaging.ImageFormat]::Png)
    } finally {
        $g.Dispose()
        $bmp.Dispose()
    }
    if ($shellHostFallback -and -not $Connect) {
        Write-Host "Inspect-only ShellHost crop: $path; no connection attempted"
        return
    }

    $asTaskGeneric = Get-WinRTAsTaskMethod
    function Await-WinRT($op, $t) {
        $task = $asTaskGeneric.MakeGenericMethod($t).Invoke($null, @($op))
        $task.Wait(-1) | Out-Null
        return $task.Result
    }
    $null = [Windows.Storage.StorageFile, Windows.Foundation, ContentType = WindowsRuntime]
    $null = [Windows.Graphics.Imaging.BitmapDecoder, Windows.Foundation, ContentType = WindowsRuntime]
    $null = [Windows.Media.Ocr.OcrEngine, Windows.Foundation, ContentType = WindowsRuntime]
    $ocrPath = $path
    $ocrX = 0; $ocrY = 0
    if ($shellHostFallback) {
        # Exclude the cast icon, which zh-Hant-TW OCR joins to the device-name line.
        $ocrX = 32; $ocrY = 480
        if (-not (Test-Bounds $ocrX $ocrY 246 70 0 0 $crop.W $crop.H)) {
            throw 'Approved OCR row is outside Cast crop'
        }
        $ocrPath = Join-Path $runDir 'ocr-row.png'
        $source = [System.Drawing.Image]::FromFile($path)
        try {
            $rowBitmap = New-Object System.Drawing.Bitmap 246, 70
            try {
                $graphics = [System.Drawing.Graphics]::FromImage($rowBitmap)
                try {
                    $graphics.DrawImage($source, (New-Object System.Drawing.Rectangle 0, 0, 246, 70),
                        (New-Object System.Drawing.Rectangle $ocrX, $ocrY, 246, 70),
                        [System.Drawing.GraphicsUnit]::Pixel)
                } finally { $graphics.Dispose() }
                $rowBitmap.Save($ocrPath, [System.Drawing.Imaging.ImageFormat]::Png)
            } finally { $rowBitmap.Dispose() }
        } finally { $source.Dispose() }
    }
    try {
        $file = Await-WinRT ([Windows.Storage.StorageFile]::GetFileFromPathAsync((Resolve-Path -LiteralPath $ocrPath).ProviderPath)) ([Windows.Storage.StorageFile])
        $stream = Await-WinRT ($file.OpenAsync([Windows.Storage.FileAccessMode]::Read)) ([Windows.Storage.Streams.IRandomAccessStream])
        try {
            $decoder = Await-WinRT ([Windows.Graphics.Imaging.BitmapDecoder]::CreateAsync($stream)) ([Windows.Graphics.Imaging.BitmapDecoder])
            $bitmap = Await-WinRT ($decoder.GetSoftwareBitmapAsync()) ([Windows.Graphics.Imaging.SoftwareBitmap])
            try {
                $engine = [Windows.Media.Ocr.OcrEngine]::TryCreateFromUserProfileLanguages()
                if ($null -eq $engine) { throw 'OCR engine unavailable' }
                $result = Await-WinRT ($engine.RecognizeAsync($bitmap)) ([Windows.Media.Ocr.OcrResult])
            } finally { $bitmap.Dispose() }
        } finally { $stream.Dispose() }
    } finally {
        if ($ocrPath -ne $path -and (Test-Path -LiteralPath $ocrPath)) {
            Remove-Item -LiteralPath $ocrPath -Force
        }
    }
    $target = Get-ExactTarget $result.Lines $ExpectedName
    if ($null -eq $target) { throw 'No unique exact OCR match; no connection attempted' }
    $ocrBox = Assert-OcrBounds $target $crop $rect $shellHostFallback $ocrX $ocrY
    if (-not $Connect) { Write-Host "Unique exact match within Cast pane; crop: $path"; Write-Host 'Inspect-only: no connection attempted'; return }
    if ($shellHostFallback) {
        if ([PhhClick]::LastInputTick() -ne $chordInputTick) {
            throw 'Input changed since script opened Cast pane'
        }
        $reference = $null
        $first = $null
        $fresh = $null
        try {
            if ((Get-Topology) -ne $topology) { throw 'Display topology changed before recapture' }
            [PhhClick]::FindCast()
            if ([PhhClick]::CastCount -ne 0 -or (Get-ShellHostForeground) -ne $openedShellHost) {
                throw 'Script-opened ShellHost changed before recapture'
            }
            $current = New-Object PhhClick+RECT
            if (-not [PhhClick]::GetWindowRect($cast, [ref]$current) -or
                $current.L -ne $rect.L -or $current.T -ne $rect.T -or
                $current.R -ne $rect.R -or $current.B -ne $rect.B) {
                throw 'Cast pane moved before recapture'
            }
            $fresh = New-Object System.Drawing.Bitmap $crop.W, $crop.H
            $graphics = [System.Drawing.Graphics]::FromImage($fresh)
            try {
                $graphics.CopyFromScreen($crop.X, $crop.Y, 0, 0,
                    (New-Object System.Drawing.Size $crop.W, $crop.H))
            } finally { $graphics.Dispose() }
            $reference = [System.Drawing.Bitmap]::FromFile((Resolve-Path -LiteralPath $CastReference).ProviderPath)
            $first = [System.Drawing.Bitmap]::FromFile((Resolve-Path -LiteralPath $path).ProviderPath)
            Assert-PixelGate $reference $first $fresh $crop
            if ((Get-Topology) -ne $topology -or
                [PhhClick]::LastInputTick() -ne $chordInputTick) {
                throw 'Display topology or user input changed before click'
            }
            [PhhClick]::FindCast()
            if ([PhhClick]::CastCount -ne 0 -or (Get-ShellHostForeground) -ne $openedShellHost) {
                throw 'Script-opened ShellHost changed before click'
            }
            $current = New-Object PhhClick+RECT
            if (-not [PhhClick]::GetWindowRect($cast, [ref]$current) -or
                $current.L -ne $rect.L -or $current.T -ne $rect.T -or
                $current.R -ne $rect.R -or $current.B -ne $rect.B) {
                throw 'Cast pane moved before click'
            }
        } finally {
            if ($null -ne $reference) { $reference.Dispose() }
            if ($null -ne $first) { $first.Dispose() }
            if ($null -ne $fresh) { $fresh.Dispose() }
        }
    } else {
        if ((Get-Topology) -ne $topology) { throw 'Display topology changed before click' }
        [PhhClick]::FindCast()
        if ([PhhClick]::CastCount -ne 1 -or [PhhClick]::CastHwnd -ne $cast) {
            throw 'Cast pane changed before click'
        }
        Assert-ShellForeground $cast
        $current = New-Object PhhClick+RECT
        if (-not [PhhClick]::GetWindowRect($cast, [ref]$current) -or
            $current.L -ne $rect.L -or $current.T -ne $rect.T -or
            $current.R -ne $rect.R -or $current.B -ne $rect.B) {
            throw 'Cast pane moved before click'
        }
    }
    if ($shellHostFallback) {
        if ((Get-Topology) -ne $topology -or [PhhClick]::LastInputTick() -ne $chordInputTick) {
            throw 'Display topology or input changed immediately before click'
        }
        [PhhClick]::FindCast()
        if ([PhhClick]::CastCount -ne 0 -or (Get-ShellHostForeground) -ne $openedShellHost) {
            throw 'Script-opened ShellHost changed immediately before click'
        }
        $current = New-Object PhhClick+RECT
        if (-not [PhhClick]::GetWindowRect($cast, [ref]$current) -or
            $current.L -ne $rect.L -or $current.T -ne $rect.T -or
            $current.R -ne $rect.R -or $current.B -ne $rect.B) {
            throw 'Cast pane moved immediately before click'
        }
        if ([PhhClick]::LastInputTick() -ne $chordInputTick) {
            throw 'Input changed immediately before SendInput'
        }
    }
    $clicked = $true
    [PhhClick]::Click(($crop.X + [int][math]::Floor(($ocrBox[0] + $ocrBox[2]) / 2)),
        ($crop.Y + [int][math]::Floor(($ocrBox[1] + $ocrBox[3]) / 2)))
    Start-Sleep -Seconds 10
    [PhhClick]::FindCast()
    Write-Host 'Connection state check: Cast pane visible=' ([PhhClick]::CastCount -gt 0) '; success not verified'
} finally {
    if ($opened -and -not $clicked) {
        try {
            [PhhClick]::FindCast()
            if ($openedShellHost -ne [IntPtr]::Zero) {
                if ((Get-ShellHostForeground) -ne $openedShellHost) {
                    throw 'Script-opened ShellHost is no longer foreground'
                }
                [PhhClick]::keybd_event(0x1B, 0, 0, [UIntPtr]::Zero)
                [PhhClick]::keybd_event(0x1B, 0, 2, [UIntPtr]::Zero)
            } elseif (-not $attemptedFallback -and [PhhClick]::CastCount -eq 1) {
                Assert-ShellForeground ([PhhClick]::CastHwnd)
                [PhhClick]::keybd_event(0x1B, 0, 0, [UIntPtr]::Zero)
                [PhhClick]::keybd_event(0x1B, 0, 2, [UIntPtr]::Zero)
            }
        } catch { Write-Warning 'Could not safely close the script-opened Cast pane' }
    }
}
