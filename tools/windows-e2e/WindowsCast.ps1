using namespace System.Windows.Automation

function Assert-MiraxCastBookingCurrent($Booking) {
    $now = [DateTimeOffset]::UtcNow
    if ($now -lt $Booking.Start -or $now -ge $Booking.End) {
        throw 'The Cast booking is not current.'
    }
}

function Copy-MiraxCastBooking($Reservation, $ActualSerial, $TargetName) {
    if ($Reservation -isnot [hashtable]) {
        throw 'A single trusted Cast booking hashtable is required.'
    }
    $booking = @{
        Host = $Reservation['Host']
        Serial = $Reservation['Serial']
        SinkName = $Reservation['SinkName']
        Start = $Reservation['Start']
        End = $Reservation['End']
    }
    if ($booking.Host -isnot [string] -or [string]::IsNullOrWhiteSpace($booking.Host) -or
        $booking.Serial -isnot [string] -or [string]::IsNullOrWhiteSpace($booking.Serial) -or
        $booking.SinkName -isnot [string] -or [string]::IsNullOrWhiteSpace($booking.SinkName) -or
        $booking.Start -isnot [DateTimeOffset] -or $booking.End -isnot [DateTimeOffset]) {
        throw 'The Cast booking requires nonblank Host, Serial, and SinkName strings and Start and End DateTimeOffset values.'
    }
    if (-not [string]::Equals($booking.Host, [Environment]::MachineName, [StringComparison]::OrdinalIgnoreCase)) {
        throw 'The Cast booking is not for this Windows host.'
    }
    if ($ActualSerial -isnot [string] -or -not [string]::Equals($ActualSerial, $booking.Serial, [StringComparison]::Ordinal)) {
        throw 'The actual serial is not the reserved serial.'
    }
    if ($TargetName -isnot [string] -or -not [string]::Equals($TargetName, $booking.SinkName, [StringComparison]::Ordinal)) {
        throw 'The requested Cast target is not the reserved sink.'
    }
    Assert-MiraxCastBookingCurrent $booking
    return $booking
}

function Find-MiraxCastMatches($Rows, [string] $SinkName) {
    $Rows | Where-Object { $_.Name -is [string] -and [string]::Equals($_.Name, $SinkName, [StringComparison]::Ordinal) }
}

function Invoke-UniqueCastTarget {
    param(
        [Parameter(Mandatory)] [object] $Reservation,
        [Parameter(Mandatory)] [object] $ActualSerial,
        [Parameter(Mandatory)] [object] $TargetName,
        [Parameter(Mandatory)] [object] $ExpectedRuntimeKey,
        [Parameter(Mandatory)] [AllowEmptyCollection()] [object[]] $Rows,
        [Parameter(Mandatory)] [scriptblock] $InvokeRow
    )

    $ErrorActionPreference = 'Stop'
    $booking = Copy-MiraxCastBooking $Reservation $ActualSerial $TargetName
    $exact = @(Find-MiraxCastMatches $Rows $booking.SinkName)
    if ($exact.Count -eq 0) { return 'NotFound' }
    if ($exact.Count -gt 1) { return 'Ambiguous' }
    $row = $exact[0]
    if ($ExpectedRuntimeKey -isnot [string] -or [string]::IsNullOrWhiteSpace($ExpectedRuntimeKey) -or
        $row.RuntimeKey -isnot [string] -or -not [string]::Equals($row.RuntimeKey, $ExpectedRuntimeKey, [StringComparison]::Ordinal)) {
        return 'Changed'
    }
    Assert-MiraxCastBookingCurrent $booking
    & $InvokeRow $row | Out-Null
    return 'Dispatched'
}

function Initialize-MiraxCastWindows {
    Add-Type -AssemblyName UIAutomationClient, UIAutomationTypes
    if (-not ('MiraxCastWindows' -as [type])) {
        Add-Type -TypeDefinition @'
using System;
using System.Collections.Generic;
using System.ComponentModel;
using System.Runtime.InteropServices;
using System.Text;

public static class MiraxCastWindows {
    private delegate bool WindowVisitor(IntPtr window, IntPtr data);
    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool EnumWindows(WindowVisitor visitor, IntPtr data);
    [DllImport("user32.dll")]
    private static extern bool EnumChildWindows(IntPtr parent, WindowVisitor visitor, IntPtr data);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern int GetClassName(IntPtr window, StringBuilder name, int capacity);
    [DllImport("user32.dll")]
    private static extern uint GetWindowThreadProcessId(IntPtr window, out int processId);
    [DllImport("user32.dll")]
    public static extern IntPtr GetForegroundWindow();
    [DllImport("user32.dll")]
    public static extern bool IsWindowVisible(IntPtr window);
    [DllImport("user32.dll")]
    public static extern bool IsChild(IntPtr parent, IntPtr child);
    [DllImport("user32.dll")]
    private static extern bool SetForegroundWindow(IntPtr window);
    [DllImport("user32.dll")]
    private static extern bool BringWindowToTop(IntPtr window);
    [DllImport("user32.dll")]
    private static extern bool ShowWindow(IntPtr window, int command);
    [DllImport("user32.dll")]
    private static extern bool AttachThreadInput(uint attach, uint attachTo, bool doAttach);
    [DllImport("kernel32.dll")]
    private static extern uint GetCurrentThreadId();

    public static int OwnerId(IntPtr window) {
        return GetWindowThreadProcessId(window, out int processId) == 0 ? 0 : processId;
    }

    public static bool ActivateWindow(IntPtr window) {
        if (window == IntPtr.Zero || !IsWindowVisible(window)) return false;
        ShowWindow(window, 9);
        IntPtr foreground = GetForegroundWindow();
        if (foreground == window) return true;
        uint currentThread = GetCurrentThreadId();
        uint foregroundThread = foreground == IntPtr.Zero ? 0 : GetWindowThreadProcessId(foreground, out int ignored);
        bool attached = foregroundThread != 0 && foregroundThread != currentThread &&
            AttachThreadInput(currentThread, foregroundThread, true);
        try {
            BringWindowToTop(window);
            SetForegroundWindow(window);
        } finally {
            if (attached) AttachThreadInput(currentThread, foregroundThread, false);
        }
        return GetForegroundWindow() == window;
    }

    public static IntPtr[] VisibleWindows(IntPtr parent, string className) {
        var matches = new List<IntPtr>();
        var name = new StringBuilder(256);
        WindowVisitor visit = (window, _) => {
            if (IsWindowVisible(window) && GetClassName(window, name, name.Capacity) > 0 &&
                String.Equals(name.ToString(), className, StringComparison.Ordinal)) {
                matches.Add(window);
            }
            return true;
        };
        if (parent != IntPtr.Zero) {
            EnumChildWindows(parent, visit, IntPtr.Zero);
        } else {
            if (!EnumWindows(visit, IntPtr.Zero)) throw new Win32Exception(Marshal.GetLastWin32Error());
            // EnumWindows can omit the foreground ShellHost Cast flyout on Windows 11.
            IntPtr foreground = GetForegroundWindow();
            if (foreground != IntPtr.Zero && !matches.Contains(foreground)) visit(foreground, IntPtr.Zero);
        }
        return matches.ToArray();
    }
}
'@
    }
}

function Invoke-MiraxCastTarget {
    <#
    .SYNOPSIS
        Initiates Cast to one booked sink from an exclusive interactive Windows 11 session.
    .DESCRIPTION
        The caller must keep the desktop exclusive and unlocked, with Settings and Control Center closed.
        By default Display Settings must expose the enabled, visible Connect control under Multiple displays.
        An explicit picker opener replaces only that launch step. Neither path retries or selects by position.
        Supply the owner-confirmed booking, the independently verified actual device serial, and the exact sink name.
        Dispatched means the Cast row was invoked, not that the sink accepted or connected.
        The caller controls the session, confirms the connection, and owns Cast teardown.
    .PARAMETER Reservation
        One trusted hashtable with nonblank Host, Serial, and SinkName strings and Start/End DateTimeOffset values.
        The current time must be in the booking's [Start, End) interval.
    .PARAMETER OpenPicker
        Trusted operator code that opens only the native Cast picker, e.g. authorized Win+K.
        It must throw on failure. Its output cannot supply a target or replace UI verification.
    .EXAMPLE
        Invoke-MiraxCastTarget -Reservation $trustedBooking -ActualSerial $actualSerial -TargetName $assignedSink
    #>
    param(
        [Parameter(Mandatory)] [object] $Reservation,
        [Parameter(Mandatory)] [object] $ActualSerial,
        [Parameter(Mandatory)] [object] $TargetName,
        [ValidateNotNull()] [scriptblock] $OpenPicker,
        [hashtable] $Discovery
    )

    $ErrorActionPreference = 'Stop'
    $booking = Copy-MiraxCastBooking $Reservation $ActualSerial $TargetName
    if (-not $IsWindows -or -not [Environment]::UserInteractive) { throw 'An interactive Windows session is required.' }
    Initialize-MiraxCastWindows

    $sessionId = [Diagnostics.Process]::GetCurrentProcess().SessionId
    $windows = [Environment]::GetFolderPath([Environment+SpecialFolder]::Windows)
    $windowsPrefix = [IO.Path]::GetFullPath($windows).TrimEnd('\') + '\'
    $settingsPath = [IO.Path]::Combine($windows, 'ImmersiveControlPanel', 'SystemSettings.exe')
    $controlCenterClass = 'ControlCenterWindow'
    $connectButtonId = 'SystemSettings_Display_ConnectWireless_Button'
    $deadline = $null

    function Assert-MiraxCastReadAllowed {
        Assert-MiraxCastBookingCurrent $booking
        # Reads inside an observation inherit the wait's step deadline.
        if ($null -ne $deadline -and [DateTimeOffset]::UtcNow -ge $deadline) { throw $Failure }
    }

    function Wait-MiraxCastState([int] $Seconds, [string] $Failure, [scriptblock] $Observe, [object] $Tracker = $null) {
        $deadline = [DateTimeOffset]::UtcNow.AddSeconds($Seconds)
        if ($booking.End -lt $deadline) { $deadline = $booking.End }
        while ([DateTimeOffset]::UtcNow -lt $deadline) {
            Assert-MiraxCastBookingCurrent $booking
            $state = & $Observe
            Assert-MiraxCastBookingCurrent $booking
            $remaining = ($deadline - [DateTimeOffset]::UtcNow).TotalMilliseconds
            if ($remaining -le 0) { break }
            if ($null -ne $state) { return $state }
            $sleep = [int][Math]::Floor([Math]::Min(200.0, $remaining))
            if ($sleep -lt 1) { break }
            Start-Sleep -Milliseconds $sleep
        }
        Assert-MiraxCastBookingCurrent $booking
        if ($null -ne $Tracker) { $Tracker.Expired = $true }
        throw $Failure
    }

    function Get-MiraxCastSearchStep($Observed, [hashtable] $Discovery, [string] $SinkName) {
        if ($null -ne $Observed) { $Observed.InFlight = $true }
        $surface = Get-MiraxOwnedCastPicker
        try {
            $rows = @(Get-MiraxCastRows $surface)
        } catch {
            if ($_.Exception.Message -cnotlike 'The Cast list returned an unknown or incomplete peer inventory*') { throw }
            # A freshly opened Cast list can expose an unrealized row before peers populate.
            # Keep the bounded observation waiting; the fresh pre-dispatch read still fails closed.
            if ($null -ne $Observed) { $Observed.InFlight = $false }
            Write-Warning "Cast inventory incomplete during discovery; waiting for a complete peer list. $($_.Exception.Message)"
            return $null
        }
        $exact = @(Find-MiraxCastMatches $rows $SinkName)
        if ($null -ne $Observed) {
            $Observed.Samples.Add([pscustomobject]@{ms = [int]$Observed.Watch.ElapsedMilliseconds; total = [int]$rows.Count; exact = [int]$exact.Count})
            $Observed.InFlight = $false
        }
        if ($null -ne $Discovery) {
            if ($exact.Count -gt 1) { $Discovery['state'] = 'Ambiguous' }
            elseif ($exact.Count -eq 1) { $Discovery['state'] = 'Seen' }
        }
        if ($exact.Count -gt 1) { throw 'More than one Cast row matches the reserved sink.' }
        if ($exact.Count -eq 1) { return $exact[0].RuntimeKey }
        return $null
    }

    function Confirm-MiraxCastSearchWindow($Observed, [hashtable] $Discovery, $Booking) {
        if (-not $Observed.Expired -or $Observed.InFlight) { return $false }
        if ($Discovery['state'] -cne 'Incomplete') { return $false }
        if ($Booking.End -isnot [DateTimeOffset] -or [DateTimeOffset]::UtcNow -ge $Booking.End) { return $false }
        $elapsed = $Discovery['elapsedMs']
        if ($elapsed -isnot [int] -or $elapsed -lt 22000 -or $elapsed -gt $Observed.Budget) { return $false }
        try {
            if ($null -eq (Get-MiraxOwnedCastPicker)) { return $false }
        } catch {
            Write-Warning 'Cast discovery recheck unavailable: ownership lost.' -WarningAction Continue
            return $false
        }
        $Discovery['state'] = 'WindowEnded'
        return $true
    }

    function Get-MiraxSessionSettings {
        Assert-MiraxCastReadAllowed
        $settings = @(Get-Process -Name SystemSettings -ErrorAction SilentlyContinue | Where-Object SessionId -eq $sessionId)
        if ($settings.Count -gt 1) { throw 'More than one SystemSettings process exists in this session.' }
        if ($settings.Count -eq 1) { return $settings[0] }
    }

    function Assert-MiraxWindowsProcess([Diagnostics.Process] $Process, [string] $Name) {
        if ($Process.ProcessName -cne $Name -or $Process.SessionId -ne $sessionId -or -not $Process.Path -or
            -not [IO.Path]::GetFullPath($Process.Path).StartsWith($windowsPrefix, [StringComparison]::OrdinalIgnoreCase)) {
            throw 'The UI owner is not the expected Windows process in this session.'
        }
    }

    function Get-MiraxCurrentProperty([AutomationElement] $Element, [AutomationProperty] $Property, [bool] $IgnoreDefault = $false) {
        Assert-MiraxCastReadAllowed
        return $Element.GetCurrentPropertyValue($Property, $IgnoreDefault)
    }

    function Test-MiraxSameElement([AutomationElement] $Left, [AutomationElement] $Right) {
        Assert-MiraxCastReadAllowed
        return [Automation]::Compare($Left, $Right)
    }

    function Get-MiraxNativeElement([IntPtr] $Handle, [int] $OwnerId) {
        Assert-MiraxCastReadAllowed
        $element = [AutomationElement]::FromHandle($Handle)
        if ((Get-MiraxCurrentProperty $element ([AutomationElement]::ProcessIdProperty)) -ne $OwnerId -or
            (Get-MiraxCurrentProperty $element ([AutomationElement]::IsOffscreenProperty)) -or
            [IntPtr](Get-MiraxCurrentProperty $element ([AutomationElement]::NativeWindowHandleProperty)) -ne $Handle) {
            throw 'The visible native window and its automation element do not match.'
        }
        return $element
    }

    function Get-MiraxUniqueControl([AutomationElement] $Scope, [string] $AutomationId) {
        Assert-MiraxCastReadAllowed
        $condition = [PropertyCondition]::new([AutomationElement]::AutomationIdProperty, $AutomationId)
        $controls = $Scope.FindAll([TreeScope]::Descendants, $condition)
        if ($controls.Count -gt 1) { throw "More than one control has automation ID '$AutomationId'." }
        if ($controls.Count -eq 1) { return $controls[0] }
    }

    function Get-MiraxSettingsFrame([IntPtr] $Handle) {
        $settings = Get-MiraxSessionSettings
        if ($null -eq $settings) { return }
        Assert-MiraxWindowsProcess $settings 'SystemSettings'
        $started = $settings.StartTime.ToUniversalTime()
        if (-not [string]::Equals($settings.Path, $settingsPath, [StringComparison]::OrdinalIgnoreCase) -or
            $started -lt $openedAt.UtcDateTime) {
            throw 'SystemSettings is not the fresh process from this launch.'
        }
        Assert-MiraxCastReadAllowed
        $frameId = [MiraxCastWindows]::OwnerId($Handle)
        Assert-MiraxCastReadAllowed
        if ($frameId -eq 0 -or -not [MiraxCastWindows]::IsWindowVisible($Handle)) { return }
        $frameOwner = $settings
        if ($frameId -ne $settings.Id) {
            $frameOwner = Get-Process -Id $frameId -ErrorAction SilentlyContinue
            if ($null -eq $frameOwner -or $frameOwner.ProcessName -cne 'ApplicationFrameHost') { return }
            Assert-MiraxWindowsProcess $frameOwner 'ApplicationFrameHost'
        }
        $frame = Get-MiraxNativeElement $Handle $frameId
        $content = $frame
        if ($frameId -ne $settings.Id) {
            if ((Get-MiraxCurrentProperty $frame ([AutomationElement]::ClassNameProperty)) -cne 'ApplicationFrameWindow') { return }
            $condition = [AndCondition]::new([Condition[]] @(
                [PropertyCondition]::new([AutomationElement]::ProcessIdProperty, $settings.Id)
                [PropertyCondition]::new([AutomationElement]::ControlTypeProperty, [ControlType]::Window)
            ))
            Assert-MiraxCastReadAllowed
            $children = @(foreach ($child in $frame.FindAll([TreeScope]::Descendants, $condition)) {
                if (Get-MiraxCurrentProperty $child ([AutomationElement]::IsOffscreenProperty)) { continue }
                $childHandle = [IntPtr](Get-MiraxCurrentProperty $child ([AutomationElement]::NativeWindowHandleProperty))
                if ($childHandle -eq [IntPtr]::Zero) { continue }
                Assert-MiraxCastReadAllowed
                $childOwnerId = [MiraxCastWindows]::OwnerId($childHandle)
                Assert-MiraxCastReadAllowed
                if ($childOwnerId -ne $settings.Id -or -not [MiraxCastWindows]::IsChild($Handle, $childHandle)) {
                    throw 'The Settings child is not owned by the fresh process in the native frame.'
                }
                $child
            })
            if ($children.Count -gt 1) { throw 'The Settings frame has more than one visible Settings child.' }
            if ($children.Count -eq 0) { return }
            $content = $children[0]
        } elseif ((Get-MiraxCurrentProperty $frame ([AutomationElement]::ControlTypeProperty)) -ne [ControlType]::Window) {
            throw 'The direct Settings surface is not a window.'
        }
        return [pscustomobject] @{
            Handle = $Handle; Frame = $frame; FrameId = $frameId; FrameStart = $frameOwner.StartTime.ToUniversalTime()
            Content = $content; SettingsId = $settings.Id; SettingsStart = $started
        }
    }

    function Get-MiraxOwnedSettingsFrame {
        $frame = Get-MiraxSettingsFrame $ownedSettings.Handle
        if ($null -eq $frame -or $frame.SettingsId -ne $ownedSettings.SettingsId -or
            $frame.SettingsStart -ne $ownedSettings.SettingsStart -or $frame.FrameId -ne $ownedSettings.FrameId -or
            $frame.FrameStart -ne $ownedSettings.FrameStart -or -not (Test-MiraxSameElement $frame.Frame $ownedSettings.Frame) -or
            -not (Test-MiraxSameElement $frame.Content $ownedSettings.Content)) {
            throw 'The launch-owned Settings frame can no longer be verified.'
        }
        return $frame
    }

    function Get-MiraxCastPicker {
        Assert-MiraxCastReadAllowed
        $windows = [MiraxCastWindows]::VisibleWindows([IntPtr]::Zero, $controlCenterClass)
        if ($windows.Length -gt 1) { throw 'More than one visible ControlCenterWindow exists.' }
        Assert-MiraxCastReadAllowed
        if ($windows.Length -ne 1 -or $windows[0] -ne [MiraxCastWindows]::GetForegroundWindow()) { return }
        $handle = $windows[0]
        Assert-MiraxCastReadAllowed
        $ownerId = [MiraxCastWindows]::OwnerId($handle)
        $owner = Get-Process -Id $ownerId
        Assert-MiraxWindowsProcess $owner 'ShellHost'
        $root = Get-MiraxNativeElement $handle $ownerId
        if ((Get-MiraxCurrentProperty $root ([AutomationElement]::ClassNameProperty)) -cne $controlCenterClass) {
            throw 'The foreground window is not Control Center.'
        }

        Assert-MiraxCastReadAllowed
        $sites = [MiraxCastWindows]::VisibleWindows($handle, 'Windows.UI.Input.InputSite.WindowClass')
        if ($sites.Length -gt 1) { throw 'The Cast surface has more than one visible native input site.' }
        if ($sites.Length -eq 0) { return }
        Assert-MiraxCastReadAllowed
        if ([MiraxCastWindows]::OwnerId($sites[0]) -ne $ownerId) { throw 'The Cast input site is not owned by ShellHost.' }
        $site = Get-MiraxNativeElement $sites[0] $ownerId
        $page = Get-MiraxUniqueControl $site 'PageWindow'
        if ($null -eq $page) { return }
        if ((Get-MiraxCurrentProperty $page ([AutomationElement]::ProcessIdProperty)) -ne $ownerId -or
            (Get-MiraxCurrentProperty $page ([AutomationElement]::IsOffscreenProperty))) {
            throw 'The Cast page is not visible and owned.'
        }
        $list = Get-MiraxUniqueControl $page 'ListViewDevices'
        if ($null -eq $list) { return }
        if ((Get-MiraxCurrentProperty $list ([AutomationElement]::ProcessIdProperty)) -ne $ownerId -or
            (Get-MiraxCurrentProperty $list ([AutomationElement]::ControlTypeProperty)) -ne [ControlType]::List -or
            -not (Get-MiraxCurrentProperty $list ([AutomationElement]::IsEnabledProperty)) -or
            (Get-MiraxCurrentProperty $list ([AutomationElement]::IsOffscreenProperty))) {
            throw 'The Cast list is not usable in the foreground ShellHost picker.'
        }
        Assert-MiraxCastReadAllowed
        if ($handle -ne [MiraxCastWindows]::GetForegroundWindow()) { throw 'The Cast picker lost foreground.' }
        return [pscustomobject] @{
            Handle = $handle; Root = $root; OwnerId = $ownerId; OwnerStart = $owner.StartTime.ToUniversalTime()
            Site = $site; Page = $page; List = $list
        }
    }

    function Get-MiraxOwnedCastPicker {
        $current = Get-MiraxCastPicker
        if ($null -eq $current -or $current.Handle -ne $picker.Handle -or $current.OwnerId -ne $picker.OwnerId -or
            $current.OwnerStart -ne $picker.OwnerStart -or -not (Test-MiraxSameElement $current.Root $picker.Root) -or
            -not (Test-MiraxSameElement $current.Site $picker.Site) -or -not (Test-MiraxSameElement $current.Page $picker.Page) -or
            -not (Test-MiraxSameElement $current.List $picker.List)) {
            throw 'The original foreground Cast picker or list can no longer be verified.'
        }
        return $current
    }

    function Get-MiraxCastRows($Surface) {
        Assert-MiraxCastReadAllowed
        $container = $null
        if (-not $Surface.List.TryGetCurrentPattern([ItemContainerPattern]::Pattern, [ref] $container)) {
            throw 'The Cast list cannot supply a complete ItemContainerPattern inventory.'
        }
        $seen = [Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
        $element = $null
        while ($true) {
            Assert-MiraxCastReadAllowed
            $element = $container.FindItemByProperty($element, $null, $null)
            if ($null -eq $element) { break }
            Assert-MiraxCastReadAllowed
            $runtimeKey = $element.GetRuntimeId() -join ':'
            $name = Get-MiraxCurrentProperty $element ([AutomationElement]::NameProperty) $true
            $ownerId = Get-MiraxCurrentProperty $element ([AutomationElement]::ProcessIdProperty)
            $controlType = Get-MiraxCurrentProperty $element ([AutomationElement]::ControlTypeProperty)
            $reason = if ($seen.Count -ge 128) { 'row limit' }
                elseif ([string]::IsNullOrEmpty($runtimeKey)) { 'empty runtime id' }
                elseif (-not $seen.Add($runtimeKey)) { 'duplicate runtime id' }
                elseif ($ownerId -ne $Surface.OwnerId) { 'foreign owner' }
                elseif ($controlType -ne [ControlType]::ListItem) { 'unexpected control type' }
                elseif ($name -isnot [string] -or [string]::IsNullOrWhiteSpace($name)) { 'empty name' }
            if ($null -ne $reason) {
                throw "The Cast list returned an unknown or incomplete peer inventory ($reason)."
            }
            [pscustomobject] @{ Name = $name; RuntimeKey = $runtimeKey; Element = $element }
        }
    }

    function Get-MiraxInvokePattern([AutomationElement] $Control, [int] $OwnerId, [ControlType] $ExpectedType, [string] $Identity) {
        $property = if ($ExpectedType -eq [ControlType]::Button) { [AutomationElement]::AutomationIdProperty } else { [AutomationElement]::NameProperty }
        $actual = Get-MiraxCurrentProperty $Control $property
        if ((Get-MiraxCurrentProperty $Control ([AutomationElement]::ProcessIdProperty)) -ne $OwnerId -or
            (Get-MiraxCurrentProperty $Control ([AutomationElement]::ControlTypeProperty)) -ne $ExpectedType -or
            -not [string]::Equals($actual, $Identity, [StringComparison]::Ordinal) -or
            -not (Get-MiraxCurrentProperty $Control ([AutomationElement]::IsEnabledProperty)) -or
            (Get-MiraxCurrentProperty $Control ([AutomationElement]::IsOffscreenProperty))) {
            throw 'The selected control is not the expected enabled, visible control.'
        }
        Assert-MiraxCastReadAllowed
        $pattern = $null
        if (-not $Control.TryGetCurrentPattern([InvokePattern]::Pattern, [ref] $pattern)) {
            throw 'The selected control is not invokable.'
        }
        return $pattern
    }

    $existingSettings = Get-MiraxSessionSettings
    Assert-MiraxCastReadAllowed
    if ($null -ne $existingSettings -or [MiraxCastWindows]::VisibleWindows([IntPtr]::Zero, $controlCenterClass).Length -ne 0) {
        throw 'Settings or a visible Control Center already exists; refusing to take over the session.'
    }

    $ownedSettings = $null
    $launchAttempted = $false
    try {
        Assert-MiraxCastBookingCurrent $booking
        if ($null -ne $OpenPicker) {
            $null = & $OpenPicker
            Assert-MiraxCastBookingCurrent $booking
        } else {
            $openedAt = [DateTimeOffset]::UtcNow
            $launchAttempted = $true
            Start-Process 'ms-settings:display'
            $ownedSettings = Wait-MiraxCastState 20 'No unique fresh foreground Settings frame appeared.' {
                Assert-MiraxCastReadAllowed
                $handle = [MiraxCastWindows]::GetForegroundWindow()
                $frame = Get-MiraxSettingsFrame $handle
                Assert-MiraxCastReadAllowed
                if ($null -eq $frame) {
                    # A launch from a non-foreground harness can open Settings behind the current window.
                    # Activate only one fresh owned Settings frame, then keep the foreground binding.
                    $candidates = @(foreach ($candidate in [MiraxCastWindows]::VisibleWindows([IntPtr]::Zero, 'ApplicationFrameWindow')) {
                        $found = Get-MiraxSettingsFrame $candidate
                        if ($null -ne $found) { $found }
                    })
                    if ($candidates.Count -eq 1) {
                        $null = [MiraxCastWindows]::ActivateWindow($candidates[0].Handle)
                        $handle = $candidates[0].Handle
                        $frame = Get-MiraxSettingsFrame $handle
                        Assert-MiraxCastReadAllowed
                    }
                }
                if ($null -ne $frame -and [MiraxCastWindows]::GetForegroundWindow() -eq $handle) { $frame }
            }
            $connect = Wait-MiraxCastState 15 'Display Settings did not expose Connect under Multiple displays.' {
                $frame = Get-MiraxOwnedSettingsFrame
                Assert-MiraxCastReadAllowed
                if ([MiraxCastWindows]::GetForegroundWindow() -ne $frame.Handle) { throw 'Display Settings lost foreground.' }
                $control = Get-MiraxUniqueControl $frame.Content $connectButtonId
                if ($null -eq $control) { return }
                if ((Get-MiraxCurrentProperty $control ([AutomationElement]::ProcessIdProperty)) -ne $ownedSettings.SettingsId -or
                    (Get-MiraxCurrentProperty $control ([AutomationElement]::ControlTypeProperty)) -ne [ControlType]::Button) { return }
                if (Get-MiraxCurrentProperty $control ([AutomationElement]::IsOffscreenProperty)) {
                    # The Connect row sits below the Display Settings fold; scroll only that row into view.
                    $scroll = $null
                    if ($control.TryGetCurrentPattern([ScrollItemPattern]::Pattern, [ref] $scroll)) { $null = $scroll.ScrollIntoView() }
                    return
                }
                if (-not (Get-MiraxCurrentProperty $control ([AutomationElement]::IsEnabledProperty))) { return }
                Get-MiraxInvokePattern $control $ownedSettings.SettingsId ([ControlType]::Button) $connectButtonId
            }
            Assert-MiraxCastReadAllowed
            $visibleControlCenters = [MiraxCastWindows]::VisibleWindows([IntPtr]::Zero, $controlCenterClass)
            Assert-MiraxCastReadAllowed
            if ($visibleControlCenters.Length -ne 0 -or [MiraxCastWindows]::GetForegroundWindow() -ne $ownedSettings.Handle) {
                throw 'Display Settings lost foreground or Control Center appeared before Connect.'
            }
            Assert-MiraxCastBookingCurrent $booking
            $connect.Invoke()
        }

        $picker = Wait-MiraxCastState 22 'No unique foreground Cast picker appeared.' { Get-MiraxCastPicker }
        $observed = $null
        if ($null -ne $Discovery -and $Discovery.Count -eq 0) {
            $observed = [pscustomobject]@{
                Budget = [int][Math]::Floor([Math]::Max(0.0, ($booking.End - [DateTimeOffset]::UtcNow).TotalMilliseconds))
                Watch = [Diagnostics.Stopwatch]::StartNew()
                Samples = [Collections.Generic.List[object]]::new()
                Expired = $false
                InFlight = $false
            }
            $Discovery['state'] = 'Incomplete'
            $Discovery['availableMs'] = $observed.Budget
            $Discovery['elapsedMs'] = 0
            $Discovery['samples'] = @()
        }
        try {
            $expectedRuntimeKey = Wait-MiraxCastState 22 'The reserved sink did not appear in the Cast picker.' {
                Get-MiraxCastSearchStep $observed $Discovery $booking.SinkName
            } $observed
        } catch {
            if ($null -ne $observed) {
                $Discovery['elapsedMs'] = [int]$observed.Watch.ElapsedMilliseconds
                $Discovery['samples'] = $observed.Samples.ToArray()
                $null = Confirm-MiraxCastSearchWindow $observed $Discovery $booking
            }
            throw
        }
        if ($null -ne $observed) {
            $Discovery['elapsedMs'] = [int]$observed.Watch.ElapsedMilliseconds
            $Discovery['samples'] = $observed.Samples.ToArray()
        }

        # Rebind and enumerate again; only the fresh row can be dispatched.
        $fresh = Get-MiraxOwnedCastPicker
        $rows = @(Get-MiraxCastRows $fresh)
        $result = Invoke-UniqueCastTarget -Reservation $booking -ActualSerial $booking.Serial -TargetName $booking.SinkName -ExpectedRuntimeKey $expectedRuntimeKey -Rows $rows -InvokeRow {
            param($row)
            $invoke = Wait-MiraxCastState 10 'The reserved Cast row did not become enabled and visible.' {
                $current = Get-MiraxOwnedCastPicker
                if ((Get-MiraxCurrentProperty $row.Element ([AutomationElement]::ProcessIdProperty)) -ne $current.OwnerId -or
                    (Get-MiraxCurrentProperty $row.Element ([AutomationElement]::ControlTypeProperty)) -ne [ControlType]::ListItem -or
                    -not [string]::Equals((Get-MiraxCurrentProperty $row.Element ([AutomationElement]::NameProperty)),
                        $booking.SinkName, [StringComparison]::Ordinal)) {
                    throw 'The selected control is not the expected enabled, visible control.'
                }
                if (-not (Get-MiraxCurrentProperty $row.Element ([AutomationElement]::IsEnabledProperty))) { return }
                if (Get-MiraxCurrentProperty $row.Element ([AutomationElement]::IsOffscreenProperty)) {
                    $scroll = $null
                    if ($row.Element.TryGetCurrentPattern([ScrollItemPattern]::Pattern, [ref] $scroll)) { $null = $scroll.ScrollIntoView() }
                    return
                }
                Get-MiraxInvokePattern $row.Element $current.OwnerId ([ControlType]::ListItem) $booking.SinkName
            }
            Assert-MiraxCastReadAllowed
            $current = Get-MiraxOwnedCastPicker
            if ([MiraxCastWindows]::GetForegroundWindow() -ne $current.Handle) { throw 'The Cast picker lost foreground.' }
            Assert-MiraxCastBookingCurrent $booking
            $invoke.Invoke()
        }
        if ($result -ne 'Dispatched') { throw 'The reserved Cast row changed or ceased to be unique before dispatch.' }
        return $result
    } finally {
        if ($launchAttempted) {
            try {
                Assert-MiraxCastBookingCurrent $booking
                if ($null -eq $ownedSettings) { throw 'No launch-owned foreground frame was identified.' }
                $frame = Get-MiraxOwnedSettingsFrame
                Assert-MiraxCastReadAllowed
                $close = $null
                if (-not $frame.Frame.TryGetCurrentPattern([WindowPattern]::Pattern, [ref] $close)) {
                    throw 'The launch-owned frame does not support WindowPattern.Close.'
                }
                Assert-MiraxCastBookingCurrent $booking
                $close.Close()
            } catch {
                Write-Warning "Could not safely close the launch-owned Display Settings frame: $($_.Exception.Message)" -WarningAction Continue
            }
        }
    }
}
