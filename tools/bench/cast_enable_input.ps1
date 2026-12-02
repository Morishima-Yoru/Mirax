param(
    [switch]$SelfTest,
    [switch]$InspectOnly,
    [int]$TimeoutSeconds = 12,
    [string]$DebugPngPath = ''
)

# Ticket #87: enable "Allow input from this device" checkbox in Cast pane via UIA.
# Win11 24H2: pane is CoreWindow/ControlCenterWindow with XAML Island (DevicesFlowFrameRepaint).
# UIA FindAll misses island nodes, so also walk RawViewWalker + OCR fallback. PS 5.1 -STA compatible.

$ErrorActionPreference = 'Stop'
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8

Add-Type -AssemblyName UIAutomationClient, UIAutomationTypes

Add-Type @'
using System;
using System.Runtime.InteropServices;
using System.Text;
public static class CastWin {
    [StructLayout(LayoutKind.Sequential)] public struct RECT { public int L, T, R, B; }
    [DllImport("user32.dll")] public static extern void keybd_event(byte bVk, byte bScan, uint dwFlags, UIntPtr dwExtraInfo);
    [DllImport("user32.dll")] public static extern IntPtr GetForegroundWindow();
    [DllImport("user32.dll")] public static extern bool GetWindowRect(IntPtr h, out RECT r);
    [DllImport("user32.dll")] public static extern int GetClassName(IntPtr h, StringBuilder sb, int max);
    [DllImport("user32.dll")] public static extern bool SetCursorPos(int X, int Y);
    [DllImport("user32.dll")] public static extern void mouse_event(uint dwFlags, int dx, int dy, uint dwData, UIntPtr dwExtraInfo);
    public const uint KEYEVENTF_KEYUP = 0x0002;
    public const uint MOUSEEVENTF_LEFTDOWN = 0x0002;
    public const uint MOUSEEVENTF_LEFTUP = 0x0004;
    public static void SendWinK() {
        keybd_event(0x5B, 0, 0, UIntPtr.Zero);
        keybd_event(0x4B, 0, 0, UIntPtr.Zero);
        System.Threading.Thread.Sleep(40);
        keybd_event(0x4B, 0, KEYEVENTF_KEYUP, UIntPtr.Zero);
        keybd_event(0x5B, 0, KEYEVENTF_KEYUP, UIntPtr.Zero);
    }
    public static void SendEsc() {
        keybd_event(0x1B, 0, 0, UIntPtr.Zero);
        System.Threading.Thread.Sleep(30);
        keybd_event(0x1B, 0, KEYEVENTF_KEYUP, UIntPtr.Zero);
    }
    public static void ClickAt(int x, int y) {
        SetCursorPos(x, y);
        System.Threading.Thread.Sleep(60);
        mouse_event(MOUSEEVENTF_LEFTDOWN, 0, 0, 0, UIntPtr.Zero);
        System.Threading.Thread.Sleep(50);
        mouse_event(MOUSEEVENTF_LEFTUP, 0, 0, 0, UIntPtr.Zero);
    }
}
'@

# Priority 1 keyword match for the Cast input-permission control.
function Match-CastInputControl($name, $automationId, $controlType, $className = '') {
    $isToggleClass = ("$className" -match 'ToggleSwitch|CheckBox')
    if ($controlType -ne 'CheckBox' -and $controlType -ne 'Button' -and -not $isToggleClass) { return $false }
    $t = "$name $automationId"
    return ($t -match 'input|mouse|keyboard|allow|uibc|touch|pen|輸入|滑鼠|鍵盤|觸控|手寫筆|允許')
}

# OCR line matcher: same keywords, minus chrome and notification toast lines.
function Test-OcrInputLine([string]$text) {
    if ([string]::IsNullOrWhiteSpace($text)) { return $false }
    $compact = $text -replace '\s+', ''
    if ($compact -match 'Windows|尋找其他裝置|中斷連線|Disconnect|中斷線|點選這裡|以啟用|建議|通知|Parsec|不要執行此動作') { return $false }
    if ($compact -match '允許|Allow') {
        return ($compact -match 'input|mouse|keyboard|touch|pen|輸入|滑鼠|鍵盤|觸控|手寫筆|裝置')
    }
    return ($compact -match 'input|mouse|keyboard|touch|pen|滑鼠|鍵盤|觸控|手寫筆')
}

function Test-RectOverlap($a, $b) {
    if ($null -eq $a -or $null -eq $b) { return $false }
    return ($a.X -lt ($b.X + $b.W) -and ($a.X + $a.W) -gt $b.X -and $a.Y -lt ($b.Y + $b.H) -and ($a.Y + $a.H) -gt $b.Y)
}

function Test-NotificationToastWindow([string]$className, [string]$name) {
    if ($className -ne 'Windows.UI.Core.CoreWindow') { return $false }
    return ($name -match '新通知|New notification')
}

# Dismiss Windows notification toast popups overlapping the Cast flyout without changing OS settings.
function Dismiss-OverlappingToasts($ocrRect, $paneHandle) {
    if ($null -eq $ocrRect) { return 0 }
    $dismissed = 0
    for ($round = 0; $round -lt 4; $round++) {
        $didOne = $false
        try {
            $top = [System.Windows.Automation.AutomationElement]::RootElement.FindAll(
                [System.Windows.Automation.TreeScope]::Children,
                [System.Windows.Automation.Condition]::TrueCondition)
            foreach ($el in $top) {
                try {
                    $c = $el.Current
                    if (-not (Test-NotificationToastWindow ([string]$c.ClassName) ([string]$c.Name))) { continue }
                    if ($null -ne $paneHandle -and $c.NativeWindowHandle -eq [int]$paneHandle) { continue }
                    $r = $c.BoundingRectangle
                    if (-not (Test-FiniteRect $r)) { continue }
                    $tr = @{ X = [int]$r.X; Y = [int]$r.Y; W = [int]$r.Width; H = [int]$r.Height }
                    if (-not (Test-RectOverlap $tr $ocrRect)) { continue }
                    $clicked = $false
                    $nodes = @(Get-CastControls $el 80) + @(Get-RawViewControls $el 120)
                    foreach ($it in $nodes) {
                        if ($it.controlType -ne 'Button') { continue }
                        $isDismiss = ($it.automationId -match 'Dismiss|Close') -or ($it.name -match '關閉通知|關閉這則通知|略過|忽略|Dismiss|Close notification')
                        if (-not $isDismiss) { continue }
                        try {
                            $ip = $null
                            if ($it.Element.TryGetCurrentPattern([System.Windows.Automation.InvokePattern]::Pattern, [ref]$ip)) {
                                ([System.Windows.Automation.InvokePattern]$ip).Invoke()
                                $clicked = $true
                                break
                            }
                        } catch {}
                    }
                    if (-not $clicked) {
                        # Fallback to the top-right dismiss 'X' icon of the toast card (never the bottom action buttons).
                        $dx = [int]($tr.X + $tr.W - [Math]::Min(44, [Math]::Max(20, [int]($tr.W * 0.08))))
                        $dy = [int]($tr.Y + [Math]::Min(36, [Math]::Max(18, [int]($tr.H * 0.14))))
                        [CastWin]::ClickAt($dx, $dy)
                    }
                    $dismissed++
                    $didOne = $true
                    Start-Sleep -Milliseconds 300
                    break
                } catch {}
            }
        } catch { break }
        if (-not $didOne) { break }
    }
    return $dismissed
}

function Get-ToggleState($el) {
    try {
        $p = $null
        if ($el.TryGetCurrentPattern([System.Windows.Automation.TogglePattern]::Pattern, [ref]$p)) {
            return ([System.Windows.Automation.TogglePattern]$p).Current.ToggleState.ToString()
        }
    } catch {}
    return 'unknown'
}

function Test-FiniteRect($r) {
    if ($null -eq $r -or $r.IsEmpty) { return $false }
    foreach ($v in @($r.X, $r.Y, $r.Width, $r.Height)) {
        if ([double]::IsNaN($v) -or [double]::IsInfinity($v)) { return $false }
    }
    return ($r.Width -gt 0 -and $r.Height -gt 0)
}

function Get-ForegroundClass() {
    $fg = [CastWin]::GetForegroundWindow()
    $sb = New-Object System.Text.StringBuilder 256
    [void][CastWin]::GetClassName($fg, $sb, 256)
    return @{ Handle = $fg; Class = $sb.ToString() }
}

function Convert-CastElement($el) {
    try {
        $c = $el.Current
        $ct = $c.ControlType.ProgrammaticName -replace '^ControlType\.', ''
        $ts = Get-ToggleState $el
        $bounds = ''
        try {
            $r = $c.BoundingRectangle
            if (Test-FiniteRect $r) {
                $bounds = '{0},{1},{2}x{3}' -f [int]$r.X, [int]$r.Y, [int]$r.Width, [int]$r.Height
            }
        } catch {}
        return [pscustomobject]@{
            Element      = $el
            name         = [string]$c.Name
            automationId = [string]$c.AutomationId
            controlType  = [string]$ct
            className    = [string]$c.ClassName
            toggleState  = [string]$ts
            bounds       = [string]$bounds
        }
    } catch { return $null }
}

function Get-ElementKey($el, $item) {
    try {
        $rid = $el.GetRuntimeId()
        if ($null -ne $rid -and $rid.Length -gt 0) { return ('rid:' + ($rid -join '.')) }
    } catch {}
    return ('n:' + $item.name + '|' + $item.automationId + '|' + $item.controlType + '|' + $item.className + '|' + $item.bounds)
}

# Enumerate UIA descendants; returns live refs + JSON-safe summaries.
function Get-CastControls($root, $max) {
    $items = @()
    try {
        $found = $root.FindAll(
            [System.Windows.Automation.TreeScope]::Descendants,
            [System.Windows.Automation.Condition]::TrueCondition)
    } catch { return @() }
    $n = 0
    foreach ($el in $found) {
        if ($n -ge $max) { break }
        $n++
        $it = Convert-CastElement $el
        if ($null -ne $it) { $items += $it }
    }
    return $items
}

# RawView BFS walk for XAML Island nodes missed by FindAll. Bounded to $max nodes visited.
function Get-RawViewControls($root, $max) {
    $items = @()
    try { $walker = [System.Windows.Automation.TreeWalker]::RawViewWalker } catch { return @() }
    $q = New-Object System.Collections.Queue
    $q.Enqueue($root)
    $visited = 0
    while ($q.Count -gt 0 -and $visited -lt $max) {
        $node = $q.Dequeue()
        $visited++
        if ($node -ne $root) {
            $it = Convert-CastElement $node
            if ($null -ne $it) { $items += $it }
        }
        try {
            $child = $walker.GetFirstChild($node)
            while ($null -ne $child) {
                if (($visited + $q.Count) -ge $max) { break }
                $q.Enqueue($child)
                $child = $walker.GetNextSibling($child)
            }
        } catch {}
    }
    return $items
}

# Foreground pane plus any top-level Cast flyout windows.
function Get-CastRoots($primaryRoot) {
    $roots = @()
    if ($null -ne $primaryRoot) { $roots += $primaryRoot }
    try {
        $top = [System.Windows.Automation.AutomationElement]::RootElement.FindAll(
            [System.Windows.Automation.TreeScope]::Children,
            [System.Windows.Automation.Condition]::TrueCondition)
        foreach ($el in $top) {
            try {
                $cn = [string]$el.Current.ClassName
                if ($cn -eq 'ControlCenterWindow' -or $cn -eq 'Windows.UI.Core.CoreWindow' -or $cn -eq 'Shell_TrayWnd') {
                    $dup = $false
                    try {
                        $h = $el.Current.NativeWindowHandle
                        foreach ($r in $roots) {
                            try { if ($h -ne 0 -and $h -eq $r.Current.NativeWindowHandle) { $dup = $true; break } } catch {}
                        }
                    } catch {}
                    if (-not $dup) { $roots += $el }
                }
            } catch {}
        }
    } catch {}
    return $roots
}

# Combined FindAll + RawView across all Cast roots, deduped.
function Get-AllCastControls($primaryRoot, $maxFind) {
    $all = @()
    $seen = @{}
    $roots = Get-CastRoots $primaryRoot
    foreach ($rt in $roots) {
        $a = Get-CastControls $rt $maxFind
        foreach ($it in $a) {
            $k = Get-ElementKey $it.Element $it
            if (-not $seen.ContainsKey($k)) { $seen[$k] = $true; $all += $it }
        }
        $b = Get-RawViewControls $rt 400
        foreach ($it in $b) {
            $k = Get-ElementKey $it.Element $it
            if (-not $seen.ContainsKey($k)) { $seen[$k] = $true; $all += $it }
        }
    }
    return $all
}

function Test-HasMatch($root) {
    $items = Get-AllCastControls $root 300
    $boxes = 0
    foreach ($it in $items) {
        if ($it.controlType -eq 'CheckBox') { $boxes++ }
        if (Match-CastInputControl $it.name $it.automationId $it.controlType $it.className) {
            if ($it.controlType -eq 'CheckBox') { return $true }
            if ($it.toggleState -ne 'unknown') { return $true } # Button/ToggleSwitch must support TogglePattern
            if ($it.className -match 'ToggleSwitch|CheckBox') { return $true }
        }
    }
    return ($boxes -eq 1)
}

function Wait-CastPane($secs, [switch]$needMatch) {
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    $lastPane = $null
    while ($sw.Elapsed.TotalSeconds -lt $secs) {
        $fg = Get-ForegroundClass
        if ($fg.Class -eq 'ControlCenterWindow' -or $fg.Class -eq 'Windows.UI.Core.CoreWindow') {
            $root = $null
            try { $root = [System.Windows.Automation.AutomationElement]::FromHandle($fg.Handle) } catch {}
            if ($null -ne $root) {
                $lastPane = @{ Class = $fg.Class; Root = $root; Handle = $fg.Handle }
                if (-not $needMatch) { return $lastPane }
                if (Test-HasMatch $root) { return $lastPane }
            }
            Start-Sleep -Milliseconds 500
        } else {
            try { Start-Process 'ms-settings-connectabledevices:devicediscovery' } catch { [CastWin]::SendWinK() }
            Start-Sleep -Milliseconds 1200
        }
    }
    return $lastPane
}

function Open-CastPane($secs, [switch]$needMatch) {
    $fg0 = Get-ForegroundClass
    if ($fg0.Class -eq 'ControlCenterWindow') {
        [CastWin]::SendEsc()
        Start-Sleep -Milliseconds 300
    }
    try { Start-Process 'ms-settings-connectabledevices:devicediscovery' } catch { [CastWin]::SendWinK() }
    Start-Sleep -Milliseconds 1200
    return (Wait-CastPane $secs -needMatch:$needMatch)
}

function Close-CastPane() {
    try { [CastWin]::SendEsc() } catch {}
    Start-Sleep -Milliseconds 200
}

# Lazy WinRT OCR init. Prefer UserProfileLanguages (covers zh-Hant), fallback to en-US.
$script:CastOcrEngine = $null
$script:CastOcrInitTried = $false
$script:CastAsTaskGeneric = $null
function Get-CastOcrEngine() {
    if ($script:CastOcrInitTried) { return $script:CastOcrEngine }
    $script:CastOcrInitTried = $true
    try {
        Add-Type -AssemblyName System.Drawing
        Add-Type -AssemblyName System.Runtime.WindowsRuntime
        [void][Windows.Media.Ocr.OcrEngine, Windows.Foundation, ContentType = WindowsRuntime]
        [void][Windows.Graphics.Imaging.SoftwareBitmap, Windows.Foundation, ContentType = WindowsRuntime]
        [void][Windows.Graphics.Imaging.BitmapDecoder, Windows.Foundation, ContentType = WindowsRuntime]
        [void][Windows.Storage.Streams.InMemoryRandomAccessStream, Windows.Foundation, ContentType = WindowsRuntime]
        [void][Windows.Storage.Streams.DataWriter, Windows.Foundation, ContentType = WindowsRuntime]
        $m = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object {
            $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and
            $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1'
        })[0]
        $script:CastAsTaskGeneric = $m
        try { $script:CastOcrEngine = [Windows.Media.Ocr.OcrEngine]::TryCreateFromUserProfileLanguages() } catch {}
        if ($null -eq $script:CastOcrEngine) {
            try {
                $lang = New-Object Windows.Globalization.Language('en-US')
                if ([Windows.Media.Ocr.OcrEngine]::IsLanguageSupported($lang)) {
                    $script:CastOcrEngine = [Windows.Media.Ocr.OcrEngine]::TryCreateFromLanguage($lang)
                }
            } catch {}
        }
    } catch {}
    return $script:CastOcrEngine
}

function Await-CastOp($op, [type]$resultType) {
    $t = $script:CastAsTaskGeneric.MakeGenericMethod($resultType).Invoke($null, @($op))
    $t.Wait()
    return $t.Result
}

function Save-CastPanePng($x, $y, $w, $h, $path) {
    if ([string]::IsNullOrEmpty($path)) { return }
    try { Add-Type -AssemblyName System.Drawing } catch {}
    $dir = [System.IO.Path]::GetDirectoryName($path)
    try { if ($dir -and -not (Test-Path -LiteralPath $dir)) { New-Item -ItemType Directory -Path $dir -Force | Out-Null } } catch {}
    $bmp = New-Object System.Drawing.Bitmap $w, $h
    try {
        $g = [System.Drawing.Graphics]::FromImage($bmp)
        try { $g.CopyFromScreen($x, $y, 0, 0, $bmp.Size) } finally { $g.Dispose() }
        $bmp.Save($path, [System.Drawing.Imaging.ImageFormat]::Png)
    } finally { $bmp.Dispose() }
}

# CopyFromScreen 2x upscale + OcrEngine.RecognizeAsync (from live-bench cast_connect.ps1).
function Invoke-OcrRect($x, $y, $w, $h, $savePath = '') {
    $ocr = Get-CastOcrEngine
    if ($null -eq $ocr) { throw 'WinRT OcrEngine unavailable' }
    $scale = 2
    $bmp = New-Object System.Drawing.Bitmap ($w * $scale), ($h * $scale)
    $raw = New-Object System.Drawing.Bitmap $w, $h
    try {
        $g0 = [System.Drawing.Graphics]::FromImage($raw)
        try { $g0.CopyFromScreen($x, $y, 0, 0, $raw.Size) } finally { $g0.Dispose() }
        if ($savePath -ne '') {
            try {
                $dir = [System.IO.Path]::GetDirectoryName($savePath)
                if ($dir -and -not (Test-Path -LiteralPath $dir)) { New-Item -ItemType Directory -Path $dir -Force | Out-Null }
                $raw.Save($savePath, [System.Drawing.Imaging.ImageFormat]::Png)
            } catch {}
        }
        $g1 = [System.Drawing.Graphics]::FromImage($bmp)
        try {
            $g1.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic
            $g1.DrawImage($raw, 0, 0, $bmp.Width, $bmp.Height)
        } finally { $g1.Dispose() }

        $ms = New-Object System.IO.MemoryStream
        try {
            $bmp.Save($ms, [System.Drawing.Imaging.ImageFormat]::Png)
            $bytes = $ms.ToArray()
        } finally { $ms.Dispose() }

        $ras = New-Object Windows.Storage.Streams.InMemoryRandomAccessStream
        $dw = New-Object Windows.Storage.Streams.DataWriter ($ras.GetOutputStreamAt(0))
        $dw.WriteBytes($bytes)
        $storeTask = [System.WindowsRuntimeSystemExtensions]::AsTask($dw.StoreAsync())
        $storeTask.Wait()
        $dw.DetachStream() | Out-Null
        $dw.Dispose()
        $ras.Seek(0)

        $dec = Await-CastOp ([Windows.Graphics.Imaging.BitmapDecoder]::CreateAsync($ras)) ([Windows.Graphics.Imaging.BitmapDecoder])
        $sbmp = Await-CastOp ($dec.GetSoftwareBitmapAsync()) ([Windows.Graphics.Imaging.SoftwareBitmap])
        $res = Await-CastOp ($ocr.RecognizeAsync($sbmp)) ([Windows.Media.Ocr.OcrResult])
        $ras.Dispose()
        return $res
    } finally {
        $raw.Dispose()
        $bmp.Dispose()
    }
}

# Pane rect: GetWindowRect, or narrower DevicesFlowFrameRepaint bounds when valid.
function Get-CastOcrRect($paneHandle, $items) {
    $rx = 0; $ry = 0; $rw = 0; $rh = 0
    try {
        $rect = New-Object CastWin+RECT
        if ([CastWin]::GetWindowRect($paneHandle, [ref]$rect)) {
            $rx = $rect.L; $ry = $rect.T; $rw = $rect.R - $rect.L; $rh = $rect.B - $rect.T
        }
    } catch {}
    if ($rw -le 50 -or $rh -le 50) { return $null }
    try {
        foreach ($it in $items) {
            if ($it.className -ne 'DevicesFlowFrameRepaint') { continue }
            if ([string]::IsNullOrEmpty($it.bounds)) { continue }
            if ($it.bounds -match '^(\d+),(\d+),(\d+)x(\d+)$') {
                $bw = [int]$Matches[3]; $bh = [int]$Matches[4]
                if ($bw -gt 50 -and $bh -gt 50 -and $bw -le $rw -and $bh -le $rh) {
                    $rx = [int]$Matches[1]; $ry = [int]$Matches[2]; $rw = $bw; $rh = $bh
                    break
                }
            }
        }
    } catch {}
    return @{ X = $rx; Y = $ry; W = $rw; H = $rh }
}

# Count saturated accent pixels in the checkbox square left of the OCR label.
function Count-CheckboxAccentPixels($x, $y, $w, $h) {
    if ($w -le 0 -or $h -le 0) { return 0 }
    try { Add-Type -AssemblyName System.Drawing } catch {}
    $bmp = New-Object System.Drawing.Bitmap $w, $h
    try {
        $g = [System.Drawing.Graphics]::FromImage($bmp)
        try { $g.CopyFromScreen($x, $y, 0, 0, $bmp.Size) } finally { $g.Dispose() }
        $hits = 0
        for ($py = 0; $py -lt $h; $py++) {
            for ($px = 0; $px -lt $w; $px++) {
                $c = $bmp.GetPixel($px, $py)
                $mx = [Math]::Max($c.R, [Math]::Max($c.G, $c.B))
                $mn = [Math]::Min($c.R, [Math]::Min($c.G, $c.B))
                if (($mx - $mn) -ge 45 -and $mx -ge 140) { $hits++ }
            }
        }
        return $hits
    } finally { $bmp.Dispose() }
}

# OCR scan + idempotent click on the input-permission label. Returns @{ Lines; Hit; InitialState; FinalState; Method }.
function Invoke-CastOcrFallback($paneRoot, $ocrRect, $savePath, $paneHandle = $null) {
    $res = @{ Lines = @(); Hit = $null; InitialState = 'unknown'; FinalState = 'unknown'; Method = 'none'; AccentBefore = 0; AccentAfter = 0; DismissedToasts = 0 }
    $res.DismissedToasts = Dismiss-OverlappingToasts $ocrRect $paneHandle
    if ($res.DismissedToasts -gt 0) {
        Start-Sleep -Milliseconds 350
        $fgAfter = Get-ForegroundClass
        if ($fgAfter.Class -ne 'ControlCenterWindow' -and $fgAfter.Class -ne 'Windows.UI.Core.CoreWindow') {
            try { Start-Process 'ms-settings-connectabledevices:devicediscovery' } catch { [CastWin]::SendWinK() }
            Start-Sleep -Milliseconds 1200
        }
    }
    for ($attempt = 0; $attempt -lt 2; $attempt++) {
        $res.Lines = @()
        $res.Hit = $null
        $fallbackHit = $null
        try {
            $ocrRes = Invoke-OcrRect $ocrRect.X $ocrRect.Y $ocrRect.W $ocrRect.H $savePath
            foreach ($ln in $ocrRes.Lines) {
                $txt = ([string]$ln.Text).Trim()
                if ($txt) { $res.Lines += $txt }
                if (-not (Test-OcrInputLine $txt)) { continue }
                $x1 = [double]::MaxValue; $y1 = [double]::MaxValue
                $x2 = [double]::MinValue; $y2 = [double]::MinValue
                foreach ($word in $ln.Words) {
                    $b = $word.BoundingRect
                    $x1 = [Math]::Min($x1, $b.X / 2.0)
                    $y1 = [Math]::Min($y1, $b.Y / 2.0)
                    $x2 = [Math]::Max($x2, ($b.X + $b.Width) / 2.0)
                    $y2 = [Math]::Max($y2, ($b.Y + $b.Height) / 2.0)
                }
                if ($x1 -ne [double]::MaxValue) {
                    $cx = [int]($ocrRect.X + ($x1 + $x2) / 2.0)
                    $cy = [int]($ocrRect.Y + ($y1 + $y2) / 2.0)
                    $boxX = [int]([Math]::Max($ocrRect.X, $ocrRect.X + $x1 - 56))
                    $boxY = [int]([Math]::Max($ocrRect.Y, $ocrRect.Y + $y1 - 8))
                    $boxW = [int]([Math]::Max(8, ($ocrRect.X + $x1 - 4) - $boxX))
                    $boxH = [int]([Math]::Max(20, ($y2 - $y1) + 16))
                    $cand = [pscustomobject]@{ Text = $txt; X = $cx; Y = $cy; BoxX = $boxX; BoxY = $boxY; BoxW = $boxW; BoxH = $boxH }
                    if (($txt -replace '\s+', '') -match '允許|Allow') {
                        if ($null -eq $res.Hit) { $res.Hit = $cand }
                    } elseif ($null -eq $fallbackHit) {
                        $fallbackHit = $cand
                    }
                }
            }
        } catch { return $res }
        if ($null -eq $res.Hit) { $res.Hit = $fallbackHit }
        if ($null -ne $res.Hit) { break }
        if ($attempt -eq 0) {
            $extra = Dismiss-OverlappingToasts $ocrRect $paneHandle
            $res.DismissedToasts += $extra
            Start-Sleep -Milliseconds 600
        }
    }
    if ($null -eq $res.Hit) { return $res }
    $before = Count-CheckboxAccentPixels $res.Hit.BoxX $res.Hit.BoxY $res.Hit.BoxW $res.Hit.BoxH
    $res.AccentBefore = $before
    if ($before -ge 40) {
        $res.InitialState = 'On'
        $res.FinalState = 'On'
        $res.AccentAfter = $before
        $res.Method = 'OcrAlreadyOn'
        return $res
    }
    $res.InitialState = 'Off'
    try { [CastWin]::ClickAt($res.Hit.X, $res.Hit.Y) } catch {}
    Start-Sleep -Milliseconds 500
    $after = Count-CheckboxAccentPixels $res.Hit.BoxX $res.Hit.BoxY $res.Hit.BoxW $res.Hit.BoxH
    $res.AccentAfter = $after
    $res.Method = 'OcrClick'
    if ($after -ge 40) { $res.FinalState = 'On' } else { $res.FinalState = 'Off' }
    if ($savePath -ne '') {
        try {
            $afterPath = $savePath -replace '\.png$', '-after.png'
            if ($afterPath -eq $savePath) { $afterPath = $savePath + '-after.png' }
            Save-CastPanePng $ocrRect.X $ocrRect.Y $ocrRect.W $ocrRect.H $afterPath
        } catch {}
    }
    return $res
}

if ($SelfTest) {
    # Pure matching + assembly load check; never opens the Cast pane.
    $t = ([System.Management.Automation.PSTypeName]'System.Windows.Automation.AutomationElement').Type
    if ($null -eq $t) { Write-Output 'SELFTEST FAIL: UIAutomationClient not loaded'; exit 1 }
    $cases = @(
        @('Allow mouse, keyboard, touch, and pen input from this device', '', 'CheckBox', '', $true),
        @('允許來自此裝置的滑鼠、鍵盤、觸控和手寫筆輸入', '', 'CheckBox', '', $true),
        @('Allow input (UIMBC test)', 'inputToggle', 'Button', '', $true),
        @('Allow input', '', 'Custom', 'ToggleSwitch', $true),
        @('Allow input', '', 'Custom', '', $false),
        @('Cast', '', 'CheckBox', '', $false),
        @('Allow input', '', 'Text', '', $false)
    )
    foreach ($c in $cases) {
        $got = Match-CastInputControl $c[0] $c[1] $c[2] $c[3]
        if ($got -ne $c[4]) { Write-Output ('SELFTEST FAIL: name="{0}" ct={1} cls={2}' -f $c[0], $c[2], $c[3]); exit 1 }
    }
    $ocrCases = @(
        @('Allow mouse, keyboard, touch, and pen input from this device', $true),
        @('允許來自此裝置的滑鼠輸入', $true),
        @('允 許 來 自 此 裝 置 上 的 滑 鼠 、 鍵 盤 及 其 他 翰 入', $true),
        @('一 般 其 他 輸 入', $false),
        @('以 啟 用 9469X 上 的 滑 鼠 、 鍵 盤 、 觸 控 與 手 寫', $false),
        @('parsec 的 通 知 ?', $false),
        @('尋找其他裝置', $false),
        @('中斷連線', $false),
        @('Disconnect', $false),
        @('Windows', $false),
        @('Cast', $false)
    )
    foreach ($c in $ocrCases) {
        $got = Test-OcrInputLine $c[0]
        if ($got -ne $c[1]) { Write-Output ('SELFTEST FAIL: ocr="{0}"' -f $c[0]); exit 1 }
    }
    if (-not (Test-NotificationToastWindow 'Windows.UI.Core.CoreWindow' '新通知')) { Write-Output 'SELFTEST FAIL: toast zh'; exit 1 }
    if (-not (Test-NotificationToastWindow 'Windows.UI.Core.CoreWindow' 'New notification')) { Write-Output 'SELFTEST FAIL: toast en'; exit 1 }
    if (Test-NotificationToastWindow 'ControlCenterWindow' '新通知') { Write-Output 'SELFTEST FAIL: toast class'; exit 1 }
    if (-not (Test-RectOverlap @{X=0;Y=0;W=100;H=100} @{X=50;Y=50;W=100;H=100})) { Write-Output 'SELFTEST FAIL: overlap true'; exit 1 }
    if (Test-RectOverlap @{X=0;Y=0;W=100;H=100} @{X=100;Y=0;W=100;H=100}) { Write-Output 'SELFTEST FAIL: overlap false'; exit 1 }
    Write-Output 'SELFTEST OK'
    exit 0
}

if ($InspectOnly) {
    $pane = Open-CastPane $TimeoutSeconds
    try {
        if ($null -eq $pane) {
            $o = [pscustomobject]@{
                utc = (Get-Date).ToUniversalTime().ToString('o'); windowClass = ''
                controls = @(); ocrLines = @()
            }
            Write-Output ($o | ConvertTo-Json -Compress -Depth 4)
            exit 1
        }
        $items = Get-AllCastControls $pane.Root 300
        $summ = @()
        foreach ($it in $items) {
            $summ += [pscustomobject]@{
                name = $it.name; automationId = $it.automationId; controlType = $it.controlType
                className = $it.className; toggleState = $it.toggleState; bounds = $it.bounds
            }
        }
        $o = [pscustomobject]@{
            utc = (Get-Date).ToUniversalTime().ToString('o'); windowClass = $pane.Class
            controls = $summ; ocrLines = @()
        }
        Write-Output ($o | ConvertTo-Json -Compress -Depth 4)
        exit 0
    } finally { Close-CastPane }

}

# Default mode: enable input permission.
try {
    $pane = Open-CastPane $TimeoutSeconds -needMatch
    if ($null -eq $pane) {
        $o = [pscustomobject]@{
            utc = (Get-Date).ToUniversalTime().ToString('o'); windowClass = ''
            matched = $false; matchedBy = $null; name = ''; automationId = ''
            initialState = 'unknown'; finalState = 'unknown'; method = 'none'
            enabled = $false; controls = @(); ocrLines = @()
        }
        Write-Output ($o | ConvertTo-Json -Compress -Depth 4)
        exit 1
    }
    $items = Get-AllCastControls $pane.Root 300
    $match = $null
    $matchedBy = $null
    function Find-InputMatch($list) {
        foreach ($it in $list) {
            if (-not (Match-CastInputControl $it.name $it.automationId $it.controlType $it.className)) { continue }
            if ($it.controlType -eq 'CheckBox') { return @{ Item = $it; By = 'keyword' } }
            if ($it.toggleState -ne 'unknown') { return @{ Item = $it; By = 'keyword' } }
            if ($it.className -match 'ToggleSwitch|CheckBox') { return @{ Item = $it; By = 'keyword' } }
        }
        $boxes = @($list | Where-Object { $_.controlType -eq 'CheckBox' })
        if ($boxes.Count -eq 1) { return @{ Item = $boxes[0]; By = 'sole_checkbox' } }
        return $null
    }
    $foundMatch = Find-InputMatch $items
    if ($null -eq $foundMatch) {
        # Connected card in Win+K may be collapsed; click the "Wireless display / Casting to ..." tray icon to open the connected Cast flyout.
        $trayBtn = $null
        foreach ($it in $items) {
            if ($it.automationId -eq 'SystemTrayIcon' -and $it.name -match '無線顯示器|投射到|Wireless display|Casting to') {
                $trayBtn = $it; break
            }
        }
        if ($null -ne $trayBtn) {
            Close-CastPane
            Start-Sleep -Milliseconds 300
            $clickedTray = $false
            try {
                $ip = $null
                if ($trayBtn.Element.TryGetCurrentPattern([System.Windows.Automation.InvokePattern]::Pattern, [ref]$ip)) {
                    ([System.Windows.Automation.InvokePattern]$ip).Invoke()
                    $clickedTray = $true
                }
            } catch {}
            if (-not $clickedTray -and $trayBtn.bounds -match '^(-?\d+),(-?\d+),(\d+)x(\d+)$') {
                [CastWin]::ClickAt([int]([int]$Matches[1] + [int]$Matches[3] / 2), [int]([int]$Matches[2] + [int]$Matches[4] / 2))
            }
            Start-Sleep -Milliseconds 1000
            $fgNow = Get-ForegroundClass
            $fgRoot = $null
            try { $fgRoot = [System.Windows.Automation.AutomationElement]::FromHandle($fgNow.Handle) } catch {}
            if ($null -ne $fgRoot) {
                $pane = @{ Class = $fgNow.Class; Handle = $fgNow.Handle; Root = $fgRoot }
                $items = Get-AllCastControls $fgRoot 300
                $foundMatch = Find-InputMatch $items
            }
        }
    }
    if ($null -ne $foundMatch) {
        $match = $foundMatch.Item
        $matchedBy = $foundMatch.By
    }

    $summ = @()
    $k = 0
    foreach ($it in $items) {
        if ($k -ge 40) { break }
        $k++
        $summ += [pscustomobject]@{
            name = $it.name; automationId = $it.automationId; controlType = $it.controlType
            className = $it.className; toggleState = $it.toggleState; bounds = $it.bounds
        }
    }

    $ocrLines = @()
    if ($null -eq $match) {
        # UIA missed the island control; try OCR click on the label text.
        $ocrRect = Get-CastOcrRect $pane.Handle $items
        if ($null -ne $ocrRect) {
            $ocr = Invoke-CastOcrFallback $pane.Root $ocrRect $DebugPngPath $pane.Handle
            $ocrLines = $ocr.Lines
            if ($null -ne $ocr.Hit) {
                $isOn = ($ocr.FinalState -eq 'On')
                $o = [pscustomobject]@{
                    utc = (Get-Date).ToUniversalTime().ToString('o'); windowClass = $pane.Class
                    matched = $true; matchedBy = 'ocr'; name = $ocr.Hit.Text; automationId = ''
                    initialState = $ocr.InitialState; finalState = $ocr.FinalState; method = $ocr.Method
                    accentBefore = $ocr.AccentBefore; accentAfter = $ocr.AccentAfter
                    dismissedToasts = $ocr.DismissedToasts
                    enabled = $isOn; controls = $summ; ocrLines = $ocrLines
                }
                Write-Output ($o | ConvertTo-Json -Compress -Depth 4)
                if ($isOn) { exit 0 } else { exit 1 }
            }
        }
        $o = [pscustomobject]@{
            utc = (Get-Date).ToUniversalTime().ToString('o'); windowClass = $pane.Class
            matched = $false; matchedBy = $null; name = ''; automationId = ''
            initialState = 'unknown'; finalState = 'unknown'; method = 'none'
            enabled = $false; controls = $summ; ocrLines = $ocrLines
        }
        Write-Output ($o | ConvertTo-Json -Compress -Depth 4)
        exit 1
    }

    $initial = Get-ToggleState $match.Element
    $final = $initial
    $method = 'none'
    if ($initial -eq 'On') {
        $method = 'already_on'
    } else {
        try {
            $p = $null
            if ($match.Element.TryGetCurrentPattern([System.Windows.Automation.TogglePattern]::Pattern, [ref]$p)) {
                ([System.Windows.Automation.TogglePattern]$p).Toggle()
                Start-Sleep -Milliseconds 350
                $final = Get-ToggleState $match.Element
                $method = 'TogglePattern'
            }
        } catch {}
        if ($final -ne 'On') {
            try {
                $ip = $null
                if ($match.Element.TryGetCurrentPattern([System.Windows.Automation.InvokePattern]::Pattern, [ref]$ip)) {
                    ([System.Windows.Automation.InvokePattern]$ip).Invoke()
                    Start-Sleep -Milliseconds 350
                    $final = Get-ToggleState $match.Element
                    $method = 'InvokePattern'
                }
            } catch {}
        }
        if ($final -ne 'On') {
            try {
                $r = $match.Element.Current.BoundingRectangle
                if (Test-FiniteRect $r) {
                    $cx2 = [int]($r.X + $r.Width / 2)
                    $cy2 = [int]($r.Y + $r.Height / 2)
                    [CastWin]::ClickAt($cx2, $cy2)
                    Start-Sleep -Milliseconds 400
                    $final = Get-ToggleState $match.Element
                    $method = 'ClickAt'
                }
            } catch {}
        }
    }
    if ($final -ne 'On') {
        # UIA toggle failed; fall back to OCR click on the label text.
        $ocrRect = Get-CastOcrRect $pane.Handle $items
        if ($null -ne $ocrRect) {
            $ocr = Invoke-CastOcrFallback $pane.Root $ocrRect $DebugPngPath $pane.Handle
            $ocrLines = $ocr.Lines
            if ($null -ne $ocr.Hit) {
                $isOn = ($ocr.FinalState -eq 'On')
                if ($isOn) { $final = $ocr.FinalState }
                $o = [pscustomobject]@{
                    utc = (Get-Date).ToUniversalTime().ToString('o'); windowClass = $pane.Class
                    matched = $true; matchedBy = 'ocr'; name = $ocr.Hit.Text; automationId = $match.automationId
                    initialState = $initial; finalState = $final; method = 'OcrClick'
                    dismissedToasts = $ocr.DismissedToasts
                    enabled = $isOn; controls = $summ; ocrLines = $ocrLines
                }
                Write-Output ($o | ConvertTo-Json -Compress -Depth 4)
                if ($isOn) { exit 0 } else { exit 1 }
            }
        }
    }
    $enabled = ($final -eq 'On')
    $o = [pscustomobject]@{
        utc = (Get-Date).ToUniversalTime().ToString('o'); windowClass = $pane.Class
        matched = $true; matchedBy = $matchedBy; name = $match.name; automationId = $match.automationId
        initialState = $initial; finalState = $final; method = $method
        enabled = $enabled; controls = $summ; ocrLines = $ocrLines
    }
    Write-Output ($o | ConvertTo-Json -Compress -Depth 4)
    if ($enabled) { exit 0 } else { exit 1 }
} finally { Close-CastPane }
