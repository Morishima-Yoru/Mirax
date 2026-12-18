<# Windows E2E retained Miracast topology observer and bounded pattern.
Inspect: read-only QueryDisplayConfig active topology, no mutation.
Show: only one confirmed extended Miracast screen from this run, bounded WinForms pattern, auto cleanup.
Usage:
  pwsh -NoProfile -File Show-WindowsPattern.ps1 -Inspect
  Show is invoked by Invoke-Leg only after binding the sink and active extended screen.
#>
[CmdletBinding(DefaultParameterSetName = 'Inspect')]
param(
    [Parameter(ParameterSetName = 'Inspect')][switch]$Inspect,
    [Parameter(ParameterSetName = 'Inspect')][switch]$ReadTopology,
    [Parameter(ParameterSetName = 'Show', Mandatory)][switch]$Show,
    [Parameter(ParameterSetName = 'Show', Mandatory)][ValidatePattern('^[a-f0-9]{32}$')][string]$Nonce,
    [Parameter(ParameterSetName = 'Show', Mandatory)][string]$ExpectedScreen,
    [Parameter(ParameterSetName = 'Show')][ValidatePattern('^[a-f0-9]{64}$')][string]$InputMonitorSha256,
    [Parameter(ParameterSetName = 'Show')][string]$InputPane,
    [Parameter(ParameterSetName = 'Show')][DateTimeOffset]$InputUntil,
    [Parameter(ParameterSetName = 'Show')][ValidatePattern('^px:-?\d+,-?\d+,[1-9]\d*,[1-9]\d*$')][string]$InputBounds,
    [Parameter(ParameterSetName = 'Show')][switch]$OverlaySafe,
    [Parameter(ParameterSetName = 'Show')][ValidateRange(1, 60)][int]$Seconds = 30
)
$ErrorActionPreference = 'Stop'
if ($Inspect -and $Show) { Write-Error 'specify only one of -Inspect or -Show'; exit 2 }
if (-not $Inspect -and -not $Show) { $Inspect = $true }

$csharp = @'
using System;
using System.Runtime.InteropServices;
public struct QdcLuid { public uint LowPart; public int HighPart; }
[StructLayout(LayoutKind.Sequential)]
public struct QdcRational { public uint Numerator; public uint Denominator; }
[StructLayout(LayoutKind.Sequential)]
public struct QdcSourceInfo { public QdcLuid adapterId; public uint id; public uint modeInfoIdx; public uint statusFlags; }
[StructLayout(LayoutKind.Sequential)]
public struct QdcTargetInfo {
    public QdcLuid adapterId; public uint id; public uint modeInfoIdx;
    public uint outputTechnology; public uint rotation; public uint scaling;
    public QdcRational refreshRate; public uint scanLineOrdering;
    [MarshalAs(UnmanagedType.Bool)] public bool targetAvailable;
    public uint statusFlags;
}
[StructLayout(LayoutKind.Sequential)]
public struct QdcPathInfo { public QdcSourceInfo sourceInfo; public QdcTargetInfo targetInfo; public uint flags; }
[StructLayout(LayoutKind.Sequential, Size = 64)]
public struct QdcModeBuf {
    // DISPLAYCONFIG_MODE_INFO: interpret the union only for a source mode.
    public uint type, id;
    public QdcLuid adapterId;
    public uint width, height, pixelFormat;
    public int x, y;
    public bool Matches(QdcSourceInfo source, int left, int top, int w, int h) =>
        type == 1 && id == source.id && adapterId.LowPart == source.adapterId.LowPart &&
        adapterId.HighPart == source.adapterId.HighPart && x == left && y == top && width == w && height == h;
}
[StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
public struct QdcSourceName {
    public uint type; public uint size; public QdcLuid adapterId; public uint id;
    [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 32)] public string viewGdiDeviceName;
}
[StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
public struct QdcTargetName {
    public uint type; public uint size; public QdcLuid adapterId; public uint id;
    public uint flags; public uint outputTechnology;
    public ushort edidManufactureId; public ushort edidProductCodeId; public uint connectorInstance;
    [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 64)] public string monitorFriendlyDeviceName;
    [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 128)] public string monitorDevicePath;
}
public static class QdcApi {
    public const uint QDC_ONLY_ACTIVE_PATHS = 0x00000002;
    [DllImport("user32.dll")]
    public static extern int GetDisplayConfigBufferSizes(uint flags, out uint pc, out uint mc);
    [DllImport("user32.dll", EntryPoint = "QueryDisplayConfig")]
    public static extern int QueryDisplayConfigRaw(uint flags, ref uint pc, IntPtr paths, ref uint mc, IntPtr modes, IntPtr currentTopologyId);
    [DllImport("user32.dll")]
    public static extern int DisplayConfigGetDeviceInfo(ref QdcSourceName req);
    [DllImport("user32.dll", ExactSpelling = true)]
    private static extern int DisplayConfigGetDeviceInfo(ref QdcTargetName req);
    public static int GetActivePaths(out QdcPathInfo[] paths, out QdcModeBuf[] modes, out uint rawPc, out uint rawMc) {
        modes = Array.Empty<QdcModeBuf>();
        rawPc = 0; rawMc = 0;
        uint pc = 0; uint mc = 0;
        int err = GetDisplayConfigBufferSizes(QDC_ONLY_ACTIVE_PATHS, out pc, out mc);
        rawPc = pc; rawMc = mc;
        if (err != 0) { paths = null; return err; }
        if (pc == 0) { paths = new QdcPathInfo[0]; return 0; }
        int pathSize = Marshal.SizeOf(typeof(QdcPathInfo));
        int modeSize = 64;
        for (int attempt = 0; attempt < 3; attempt++) {
            IntPtr pPaths = Marshal.AllocHGlobal((int)(pc * (uint)pathSize));
            IntPtr pModes = (mc > 0) ? Marshal.AllocHGlobal((int)(mc * (uint)modeSize)) : IntPtr.Zero;
            try {
                uint pc2 = pc; uint mc2 = mc;
                // QDC_ONLY_ACTIVE_PATHS requires currentTopologyId NULL.
                err = QueryDisplayConfigRaw(QDC_ONLY_ACTIVE_PATHS, ref pc2, pPaths, ref mc2, pModes, IntPtr.Zero);
                if (err == 122) { pc = pc2; mc = mc2; rawPc = pc; rawMc = mc; continue; }
                if (err != 0) { paths = null; return err; }
                rawPc = pc2; rawMc = mc2;
                QdcPathInfo[] outArr = new QdcPathInfo[pc2];
                for (int i = 0; i < (int)pc2; i++) {
                    IntPtr cur = new IntPtr(pPaths.ToInt64() + (long)(i * pathSize));
                    outArr[i] = (QdcPathInfo)Marshal.PtrToStructure(cur, typeof(QdcPathInfo));
                }
                modes = new QdcModeBuf[mc2];
                for (int i = 0; i < modes.Length; i++)
                    modes[i] = Marshal.PtrToStructure<QdcModeBuf>(IntPtr.Add(pModes, i * modeSize));
                paths = outArr;
                return 0;
            } finally {
                Marshal.FreeHGlobal(pPaths);
                if (pModes != IntPtr.Zero) Marshal.FreeHGlobal(pModes);
            }
        }
        paths = null;
        return 122;
    }
    public static int GetSourceGdi(QdcLuid adapterId, uint sourceId, out string gdi) {
        QdcSourceName req = new QdcSourceName();
        req.type = 1;
        req.size = (uint)Marshal.SizeOf(typeof(QdcSourceName));
        req.adapterId = adapterId;
        req.id = sourceId;
        req.viewGdiDeviceName = new string((char)0, 32);
        int err = DisplayConfigGetDeviceInfo(ref req);
        gdi = (err == 0) ? req.viewGdiDeviceName : null;
        return err;
    }
    public static int GetTargetMonitorDevicePath(QdcLuid adapterId, uint targetId, out string path) {
        QdcTargetName req = new QdcTargetName();
        req.type = 2; // DISPLAYCONFIG_DEVICE_INFO_GET_TARGET_NAME
        req.size = (uint)Marshal.SizeOf(typeof(QdcTargetName));
        req.adapterId = adapterId;
        req.id = targetId;
        int err = DisplayConfigGetDeviceInfo(ref req);
        path = (err == 0) ? req.monitorDevicePath : null;
        return err;
    }
}
'@
if (-not ([System.Management.Automation.PSTypeName]'QdcApi').Type) {
    Add-Type -TypeDefinition $csharp -Language CSharp
}
if ($InputMonitorSha256) {
    if (![Console]::IsInputRedirected) { throw 'Preview requires an owned pipe' }
    . "$PSScriptRoot/WindowsCast.ps1"
    Initialize-MiraxCastWindows
    # First UIA use changes the process DPI default. Capture the thread baseline only afterward.
    $null = [System.Windows.Automation.AutomationElement]::RootElement.Current.ProcessId
}
if ($ReadTopology -or $InputMonitorSha256) {
    . "$PSScriptRoot/PointerWindow.ps1"
    $previousDpi = Initialize-MiraxPointerWindow
}
$script:channel = $pipe = $null
try {
Add-Type -AssemblyName System.Windows.Forms
Add-Type -AssemblyName System.Drawing
if ($InputMonitorSha256) {
    . "$PSScriptRoot/PointerSession.ps1"
    . "$PSScriptRoot/ConnectedCast.ps1"
    . "$PSScriptRoot/Retained.ps1"
    Initialize-CastShortcut
    $script:pane = ConvertFrom-MiraxPreviewPane $InputPane
    $script:consoleId = [Diagnostics.Process]::GetCurrentProcess().SessionId
    $script:scope = Copy-MiraxCastBooking @{
        Host=$pane.Host; Serial=$pane.Serial; SinkName=$pane.TargetName; Start=[DateTimeOffset]::UtcNow; End=$InputUntil
    } $pane.Serial $pane.TargetName
    Assert-MiraxIdlePickerBinding $scope $pane $consoleId
    [Console]::WriteLine('READY')
    [Console]::Out.Flush()
    $pipe = [Console]::OpenStandardInput()
    $script:channel = Open-MiraxPreviewChannel $pipe $Nonce $Seconds
    if ($script:channel) {
        if ($OverlaySafe) { throw 'Input: no overlay during contact observation' }
        Assert-MiraxPreviewPane $scope $pane $consoleId
    }
}

function Get-TechName([uint32]$t) {
    switch ($t) {
        0 { return 'HD15' } 1 { return 'SVIDEO' } 2 { return 'COMPOSITE' } 3 { return 'COMPONENT' }
        4 { return 'DVI' } 5 { return 'HDMI' } 6 { return 'LVDS' } 8 { return 'D_JPN' }
        9 { return 'SDI' } 10 { return 'DP_EMBEDDED' } 11 { return 'DP_EXTERNAL' }
        12 { return 'UDI_EMBEDDED' } 13 { return 'UDI_EXTERNAL' } 14 { return 'EMBEDDED' }
        15 { return 'MIRACAST' } 2147483648 { return 'INTERNAL' } default { return 'UNKNOWN' }
    }
}
function Get-CloneFlag($arr) {
    if ($null -eq $arr -or $arr.Length -lt 2) { return 'no' }
    $keys = @()
    foreach ($q in $arr) { $keys += "$($q.sourceInfo.adapterId.LowPart):$($q.sourceInfo.adapterId.HighPart):$($q.sourceInfo.id)" }
    $uniq = $keys | Sort-Object -Unique
    if ($uniq.Count -lt $keys.Count) { return 'yes' } else { return 'no' }
}

$paths = $null
$rawPc = [uint32]0
$rawMc = [uint32]0
$modes = $null
$qdcErr = [QdcApi]::GetActivePaths([ref]$paths, [ref]$modes, [ref]$rawPc, [ref]$rawMc)
$utc0 = [DateTime]::UtcNow.ToString('o')
if ($qdcErr -ne 0 -or $null -eq $paths) {
    Write-Output "TOPO utc=$utc0 qdc=QDC_ONLY_ACTIVE_PATHS count=0 rawPc=$rawPc rawMc=$rawMc clone=no-miracast error=$qdcErr"
    Write-Output 'VERDICT result=FAIL reason=qdc-error miracastIdx=none gdi=none screen=none primary=none count=0 clone=no-miracast'
    if ($ReadTopology) { throw [IO.IOException]::new('Input: QDC query failed') }
    exit 1
}
$count = $paths.Length
$cloneEarly = Get-CloneFlag $paths
Write-Output "TOPO utc=$utc0 qdc=QDC_ONLY_ACTIVE_PATHS count=$count rawPc=$rawPc rawMc=$rawMc clone=$cloneEarly"
for ($i = 0; $i -lt $count; $i++) {
    $p = $paths[$i]
    $srcLuid = "$($p.sourceInfo.adapterId.LowPart):$($p.sourceInfo.adapterId.HighPart)"
    $tgtLuid = "$($p.targetInfo.adapterId.LowPart):$($p.targetInfo.adapterId.HighPart)"
    $tech = $p.targetInfo.outputTechnology
    $avail = $p.targetInfo.targetAvailable.ToString().ToLower()
    Write-Output "PATH idx=$i srcLuid=$srcLuid srcId=$($p.sourceInfo.id) srcModeIdx=$($p.sourceInfo.modeInfoIdx) srcStatus=$($p.sourceInfo.statusFlags) tgtLuid=$tgtLuid tgtId=$($p.targetInfo.id) tgtModeIdx=$($p.targetInfo.modeInfoIdx) tech=$tech techName=$(Get-TechName $tech) avail=$avail rotation=$($p.targetInfo.rotation) scaling=$($p.targetInfo.scaling) flags=$($p.flags) tgtStatus=$($p.targetInfo.statusFlags)"
}
$gdiByIdx = @{}
$srcErrByIdx = @{}
for ($i = 0; $i -lt $count; $i++) {
    $g = $null
    $e = [QdcApi]::GetSourceGdi($paths[$i].sourceInfo.adapterId, $paths[$i].sourceInfo.id, [ref]$g)
    if ($e -eq 0 -and $g) {
        $clean = $g.TrimEnd([char]0)
        $gdiByIdx[$i] = $clean
        Write-Output "SRC idx=$i gdi=$clean status=ok"
    } else {
        $srcErrByIdx[$i] = $e
        Write-Output "SRC idx=$i gdi=none status=fail:$e"
    }
}
$screens = [System.Windows.Forms.Screen]::AllScreens
foreach ($s in $screens) {
    $b = $s.Bounds
    $w = $s.WorkingArea
    $prim = $s.Primary.ToString().ToLower()
    Write-Output "SCREEN name=$($s.DeviceName) primary=$prim bounds=$($b.X),$($b.Y),$($b.Width),$($b.Height) work=$($w.X),$($w.Y),$($w.Width),$($w.Height) bits=$($s.BitsPerPixel)"
}

$result = 'FAIL'
$reason = 'unknown'
$miIdx = 'none'
$gdiConfirmed = 'none'
$screenName = 'none'
$screenPrimary = 'none'
$miList = @()
for ($i = 0; $i -lt $count; $i++) { if ($paths[$i].targetInfo.outputTechnology -eq 15) { $miList += $i } }
$cloneFinal = Get-CloneFlag $paths
if ($count -eq 0) { $reason = 'no-active-path' }
elseif ($cloneFinal -eq 'yes') { $reason = 'clone-source-duplicate' }
elseif ($miList.Count -eq 0) { $reason = 'no-miracast-path' }
elseif ($miList.Count -gt 1) { $reason = 'ambiguous-miracast'; $miIdx = ($miList -join ',') }
else {
    $mi = $miList[0]
    $miIdx = "$mi"
    if ($count -lt 2) { $reason = 'not-extended-single-path' }
    elseif (-not $paths[$mi].targetInfo.targetAvailable) { $reason = 'target-unavailable' }
    elseif (-not $gdiByIdx.ContainsKey($mi)) { $reason = 'source-name-error' }
    else {
        $gdiConfirmed = $gdiByIdx[$mi]
        $matches = @($screens | Where-Object { $_.DeviceName -ceq $gdiConfirmed })
        if ($matches.Count -eq 0) { $reason = 'no-screen-match' }
        elseif ($matches.Count -gt 1) { $reason = 'ambiguous-screen-match' }
        elseif ($matches[0].Primary) { $screenName = $matches[0].DeviceName; $screenPrimary = 'true'; $reason = 'miracast-is-primary' }
        else { $screenName = $matches[0].DeviceName; $screenPrimary = 'false'; $result = 'CONFIRMED'; $reason = 'ok' }
    }
}
if ($ReadTopology -and $cloneFinal -eq 'no') {
    # WinForms may cache screens across reads. Check each against the modes from this QDC call.
    for ($i = 0; $i -lt $count; $i++) {
        $source = $paths[$i].sourceInfo
        $index = $source.modeInfoIdx
        $screen = @($screens | Where-Object DeviceName -ceq $gdiByIdx[$i])
        $b = if ($screen.Count -eq 1) { $screen[0].Bounds }
        if ($screens.Length -ne $count -or !$b -or $index -ge $modes.Length -or
            !$modes[$index].Matches($source,$b.Left,$b.Top,$b.Width,$b.Height) -or
            $screen[0].Primary -ne ($b.Left -eq 0 -and $b.Top -eq 0)) {
            $result = 'FAIL'; $reason = 'source-layout-changed'; break
        }
    }
}
if (($Inspect -or $InputMonitorSha256) -and $result -eq 'CONFIRMED') {
    try {
        $monitorDevicePath = $null
        $targetInfo = $paths[$mi].targetInfo
        if ([QdcApi]::GetTargetMonitorDevicePath($targetInfo.adapterId, $targetInfo.id, [ref] $monitorDevicePath) -eq 0) {
            . "$PSScriptRoot/AudioTarget.ps1"
            $monitorSha256 = Get-MiraxMonitorSha256 $monitorDevicePath
            if ($monitorSha256) { Write-Output "AUDIO_TARGET monitorSha256=$monitorSha256" }
        }
    } catch {
        # Optional audio attribution must not change the visual topology verdict.
    }
}
Write-Output "VERDICT result=$result reason=$reason miracastIdx=$miIdx gdi=$gdiConfirmed screen=$screenName primary=$screenPrimary count=$count clone=$cloneFinal"
if ($ReadTopology) { return }
if ($Inspect) {
    if ($result -eq 'CONFIRMED') { exit 0 } else { exit 2 }
}

# Show path: fail closed unless confirmed extended Miracast from this run.
if ($result -ne 'CONFIRMED' -or $ExpectedScreen -cne $gdiConfirmed -or
    ($InputMonitorSha256 -and $InputMonitorSha256 -cne $monitorSha256)) { exit 2 }
. "$PSScriptRoot/Retained.ps1"
. "$PSScriptRoot/PointerMarker.ps1"
$sta = [System.Threading.Thread]::CurrentThread.GetApartmentState()
if ($sta -ne 'STA') {
    Write-Output "SHOW result=FAIL reason=not-sta need=STA current=$sta"
    exit 2
}
$target = @($screens | Where-Object { $_.DeviceName -ceq $gdiConfirmed })[0]
if ($null -eq $target -or $target.Primary) {
    Write-Output 'SHOW result=FAIL reason=screen-lost'
    exit 2
}
$bounds = $target.Bounds
Write-Output "SHOW result=START gdi=$($target.DeviceName) bounds=$($bounds.X),$($bounds.Y),$($bounds.Width),$($bounds.Height) seconds=$Seconds utc=$([DateTime]::UtcNow.ToString('o'))"

$form = if ($InputMonitorSha256) { [MiraxPreviewForm]::new() } else { [Windows.Forms.Form]::new() }
$form.Text = 'WindowsPattern'
$form.FormBorderStyle = [System.Windows.Forms.FormBorderStyle]::None
$form.StartPosition = [System.Windows.Forms.FormStartPosition]::Manual
$form.Bounds = $bounds
$form.TopMost = $true
$form.ShowInTaskbar = $false
$form.BackColor = [System.Drawing.Color]::Black
$form.KeyPreview = $true
$form.Add_KeyDown({ param($s, $e) if ($e.KeyCode -eq [System.Windows.Forms.Keys]::Escape) { $s.Close() } })

$cw = [Math]::Max(120, [int]($bounds.Width / 6))
$ch = [Math]::Max(120, [int]($bounds.Height / 6))
$cornerDefs = @(
    @{ C = [System.Drawing.Color]::Red; X = 0; Y = 0 },
    @{ C = [System.Drawing.Color]::Lime; X = $bounds.Width - $cw; Y = 0 },
    @{ C = [System.Drawing.Color]::Blue; X = 0; Y = $bounds.Height - $ch },
    @{ C = [System.Drawing.Color]::Yellow; X = $bounds.Width - $cw; Y = $bounds.Height - $ch }
)
foreach ($d in $cornerDefs) {
    $p = New-Object System.Windows.Forms.Panel
    $p.BackColor = $d.C
    $p.Location = New-Object System.Drawing.Point($d.X, $d.Y)
    $p.Size = New-Object System.Drawing.Size($cw, $ch)
    [void]$form.Controls.Add($p)
}
$mw = [Math]::Max(200, [int]($bounds.Width / 3))
$mh = [Math]::Max(200, [int]($bounds.Height / 3))
$mx = [int](($bounds.Width - $mw) / 2)
$my = [int](($bounds.Height - $mh) / 2)
$script:marker = New-Object System.Windows.Forms.Panel
$script:marker.BackColor = [System.Drawing.Color]::White
$script:marker.Location = New-Object System.Drawing.Point($mx, $my)
$script:marker.Size = New-Object System.Drawing.Size($mw, $mh)
$script:label = New-Object System.Windows.Forms.Label
$script:label.Dock = [System.Windows.Forms.DockStyle]::Fill
$script:label.TextAlign = [System.Drawing.ContentAlignment]::MiddleCenter
$script:label.Font = New-Object System.Drawing.Font('Arial', 32, [System.Drawing.FontStyle]::Bold)
$script:label.BackColor = [System.Drawing.Color]::Transparent
$script:label.ForeColor = [System.Drawing.Color]::Black
$script:label.Text = 'TICK 0'
$script:marker.Controls.Add($script:label)
[void]$form.Controls.Add($script:marker)

$script:bits = $null
$form.Add_Paint({
    param($sender, $eventArgs)
    Draw-MiraxMarker $eventArgs.Graphics $sender.ClientSize.Width $sender.ClientSize.Height $script:bits -OverlaySafe:$script:OverlaySafe
})
$script:cycle = @('White', 'Magenta', 'Cyan', 'Orange')
$script:state = @{ tick = 0; half = 0 }
$script:bounds = $bounds
$script:gdi = $target.DeviceName
$script:limit = $Seconds
$script:form = $form
$timer = New-Object System.Windows.Forms.Timer
$timer.Interval = 500
$timer.Add_Tick({
    if ($script:InputMonitorSha256) {
        $b = $script:bounds
        $facts = @{Requested=$false;Reason='hwnd'}
        $first = !$script:state.sampled
        $script:state.sampled = $true
        $readback = [bool]$script:state.pending -or ($script:channel -and !$first)
        $checkOutput = {
            $live = & "$PSScriptRoot/Show-WindowsPattern.ps1" -ReadTopology
            $null = Get-MiraxInputScreen $live $script:gdi $script:previewTarget
        }
        $ready = $script:form.Handle -eq $script:previewHandle -and (Test-MiraxPointerWindow `
            $script:previewHandle $b.X $b.Y $b.Width $b.Height -Facts $facts -First:$first -Readback:$readback `
            -Pane ([IntPtr]$script:pane.ControlCenterHandle) -CheckPane {
                Assert-MiraxPreviewPane $script:scope $script:pane $script:consoleId
            } -CheckOutput $checkOutput -Activate {
                Assert-MiraxCastBookingCurrent $script:scope
                if ($script:form.Handle -ne $script:previewHandle) { throw 'Preview HWND changed' }
                [MiraxPointerWindowNative]::SetForegroundWindow($script:previewHandle)
            })
        [Console]::WriteLine("WINDOW utc=$([DateTime]::UtcNow.ToString('o')) pid=$PID hwnd=$($script:form.Handle.ToInt64()) ready=$ready reason=$($facts.Reason) requested=$($facts.Requested) stage=$([MiraxPointerWindowNative]::ReadStage) nowOwn=$($facts.NowOwn) error=$($facts.ErrorType)")
        $script:state.pending = $first -and $facts.Reason -ceq 'pending'
        if ($script:state.pending) { return }
        if (!$ready) { $script:form.Close(); return }
        if ($script:channel) {
            try {
                Assert-MiraxCastBookingCurrent $script:scope
                $receipt = Update-MiraxContact $script:channel $script:previewHandle $script:state.tick $script:scope.End {
                    param($request)
                    [MiraxPointerContact]::new($script:form, $script:previewHandle, $script:bounds,
                        $request.Kind, $request.Devices, $request.TimeoutMs)
                } -CheckResponse {
                    $script:form.IsHandleCreated -and $script:form.Handle -eq $script:previewHandle -and
                        (Test-MiraxPointerWindow $script:previewHandle $b.X $b.Y $b.Width $b.Height -Readback -CheckOutput $checkOutput)
                }
                if ($receipt) {
                    if ($receipt.Failure -or !$receipt.Tag) { $script:form.Close(); return }
                    Assert-MiraxCastBookingCurrent $script:scope
                    $script:bits = [Convert]::FromHexString($receipt.Tag)
                    $script:form.Refresh()
                    [Console]::WriteLine("RESPONSE event=$($receipt.Arm.EventId) tag=$($receipt.Tag) utc=$([DateTime]::UtcNow.ToString('o')) qpc=$([Diagnostics.Stopwatch]::GetTimestamp()) gdi=$($script:gdi)")
                    $script:state.painted = $true
                    $script:state.hold = [Diagnostics.Stopwatch]::StartNew()
                }
                # Do not label the response as an ordinary emitted tick.
                if ($script:state.hold -and $script:state.hold.ElapsedMilliseconds -lt 3000) { return }
            } catch {
                [Console]::Error.WriteLine("Contact observation stopped: $($_.Exception.GetType().Name)")
                $script:form.Close()
                return
            }
        }
    }
    $script:state.half++
    if (($script:state.half % 2) -eq 1) {
        $script:state.tick++
        $tick = $script:state.tick
        $colorName = $script:cycle[($tick - 1) % $script:cycle.Length]
        $script:marker.BackColor = [System.Drawing.Color]::FromName($colorName)
        $utc = [DateTime]::UtcNow.ToString('o')
        if ($colorName -eq 'Magenta') { $script:label.ForeColor = [System.Drawing.Color]::White } else { $script:label.ForeColor = [System.Drawing.Color]::Black }
        $script:label.Text = "TICK $tick`r`n$utc`r`n$colorName"
        $b = $script:bounds
        $tag = Get-MiraxMarker $script:Nonce $tick
        $script:bits = [Convert]::FromHexString($tag)
        $script:form.Refresh()
        [Console]::WriteLine("MARK tick=$tick utc=$utc color=$colorName tag=$tag bounds=$($b.X),$($b.Y),$($b.Width),$($b.Height) gdi=$($script:gdi)")
        if ($tick -ge $script:limit) { $script:form.Close() }
    } else {
        $script:marker.BackColor = [System.Drawing.Color]::Black
        $script:label.ForeColor = [System.Drawing.Color]::White
    }
})
$form.Add_FormClosed({ $timer.Stop(); $timer.Dispose() })
try {
    if ($InputMonitorSha256) {
        $script:previewHandle = $form.Handle
        $script:previewTarget = @{Screen=$ExpectedScreen;MonitorSha256=$InputMonitorSha256;
            Left=$bounds.Left;Top=$bounds.Top;Width=$bounds.Width;Height=$bounds.Height}
        $hiddenScreen = [Windows.Forms.Screen]::FromHandle($script:previewHandle)
        $client = $form.RectangleToScreen($form.ClientRectangle)
        Assert-MiraxPreviewPlacement $ExpectedScreen $InputBounds $hiddenScreen $client
        Write-Output "PLACEMENT hwnd=$($form.Handle.ToInt64()) screen=$ExpectedScreen bounds=$InputBounds"
    }
    $timer.Start()
    if ($InputMonitorSha256) { [Windows.Forms.Application]::Run($form) }
    else { [void]$form.ShowDialog() }
} finally {
    $timer.Stop()
    $timer.Dispose()
    try {
        if ($script:channel) { $null = Close-MiraxContact $script:channel }
    } finally { $form.Dispose() }
}
Write-Output "SHOW result=END ticks=$($script:state.tick) utc=$([DateTime]::UtcNow.ToString('o'))"
if ($InputMonitorSha256 -and ($script:state.tick -ne $Seconds -or ($script:channel -and !$script:state.painted))) { exit 3 }
} finally {
    try { if ($pipe) { $pipe.Dispose() } }
    finally { if ($ReadTopology -or $InputMonitorSha256) { Restore-MiraxPointerWindow $previousDpi } }
}
exit 0
