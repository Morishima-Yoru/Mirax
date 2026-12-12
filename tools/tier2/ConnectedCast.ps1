using namespace System.Windows.Automation

function Resolve-MiraxConnectedCastAction {
    param([string] $Action, [string] $TargetName, [string] $ConnectedLabel, [string[]] $Selection,
        [object[]] $Modes, [object[]] $DisconnectButtons)

    if (-not [string]::Equals($ConnectedLabel, "已連線到 $TargetName", [StringComparison]::Ordinal)) {
        throw 'The connected Cast target does not match the booked sink exactly.'
    }
    if ($Selection.Count -ne 1 -or -not $Selection[0]) { throw 'The Cast mode selection is not unique.' }
    $selected = @($Modes | Where-Object RuntimeId -CEQ $Selection[0])
    if ($selected.Count -ne 1 -or [string]::IsNullOrWhiteSpace($selected[0].Name)) {
        throw 'The selected Cast mode is not a unique visible row.'
    }
    $plan = [pscustomobject] @{ Mode = $selected[0]; Status = 'Inspected'; Control = $null }
    if ($Action -eq 'Inspect') { return $plan }
    if ($Action -eq 'Extend') {
        if ([string]::Equals($plan.Mode.Name, '延伸', [StringComparison]::Ordinal)) {
            $plan.Status = 'AlreadyExtended'
            return $plan
        }
        if (-not [string]::Equals($plan.Mode.Name, '同步顯示', [StringComparison]::Ordinal)) {
            throw 'Extend requires the selected mode to be 同步顯示.'
        }
        $choices = $Modes
        $name = '延伸'
    } elseif ($Action -eq 'Disconnect') {
        $choices = $DisconnectButtons
        $name = '中斷連線'
    } else { throw 'Unknown connected Cast action.' }

    $matches = @($choices | Where-Object { [string]::Equals($_.Name, $name, [StringComparison]::Ordinal) })
    if ($matches.Count -ne 1 -or $matches[0].Enabled -isnot [bool] -or -not $matches[0].Enabled) {
        throw "No unique enabled visible '$name' control."
    }
    $plan.Control = $matches[0]
    $plan.Status = 'Ready'
    return $plan
}

function Assert-MiraxIdlePickerBinding($Booking, $Connection, [int] $SessionId, $Native, $Owner) {
    if ($Connection.Action -cne 'Inspect' -or $Connection.Status -cne 'Inspected' -or
        -not [string]::Equals($Connection.Host, $Booking.Host, [StringComparison]::OrdinalIgnoreCase) -or
        -not [string]::Equals($Connection.Serial, $Booking.Serial, [StringComparison]::Ordinal) -or
        -not [string]::Equals($Connection.TargetName, $Booking.SinkName, [StringComparison]::Ordinal) -or
        -not [string]::Equals($Connection.ConnectedDeviceName, "已連線到 $($Booking.SinkName)", [StringComparison]::Ordinal) -or
        $Connection.SessionId -isnot [int] -or $SessionId -le 0 -or $Connection.SessionId -ne $SessionId -or
        $Connection.ControlCenterHandle -isnot [long] -or $Connection.ControlCenterHandle -eq 0 -or
        $Connection.InputSiteHandle -isnot [long] -or $Connection.InputSiteHandle -eq 0 -or
        $Connection.ControlCenterHandle -eq $Connection.InputSiteHandle -or
        $Connection.OwnerId -isnot [int] -or $Connection.OwnerId -le 0 -or
        [string]::IsNullOrWhiteSpace($Connection.OwnerPath) -or
        $Connection.OwnerStartUtc -isnot [datetime] -or $Connection.OwnerStartUtc.Kind -ne [DateTimeKind]::Utc) {
        throw 'The Cast inspection is not bound to the current booking and console.'
    }
    if ($null -ne $Native -and ($Native.Handle.ToInt64() -ne $Connection.ControlCenterHandle -or
        $Native.Site.ToInt64() -ne $Connection.InputSiteHandle -or $Native.OwnerId -ne $Connection.OwnerId -or
        -not [string]::Equals($Owner.Path, $Connection.OwnerPath, [StringComparison]::OrdinalIgnoreCase) -or
        $Owner.StartUtc -ne $Connection.OwnerStartUtc)) {
        throw 'The foreground Cast pane does not match the earlier inspection.'
    }
}

function Assert-MiraxConnectedCastReady {
    if (-not $IsWindows -or -not [Environment]::UserInteractive -or -not ('MiraxCastWindows' -as [type]) -or
        -not ('System.Windows.Automation.AutomationElement' -as [type])) {
        throw 'The Cast driver must initialize in this interactive Windows process first.'
    }
}

function Get-MiraxConnectedNative($Booking, [switch] $AllowAbsent) {
    Assert-MiraxCastBookingCurrent $Booking
    $class = 'ControlCenterWindow'
    $handles = [MiraxCastWindows]::VisibleWindows([IntPtr]::Zero, $class)
    if ($handles.Length -eq 0) {
        if ($AllowAbsent) { return }
        throw 'No visible Cast pane.'
    }
    if ($handles.Length -ne 1 -or $handles[0] -ne [MiraxCastWindows]::GetForegroundWindow()) {
        throw 'Cast requires exactly one visible Control Center in the foreground.'
    }
    $handle = $handles[0]
    $ownerId = [MiraxCastWindows]::OwnerId($handle)
    $sites = [MiraxCastWindows]::VisibleWindows($handle, 'Windows.UI.Input.InputSite.WindowClass')
    if ($ownerId -le 0 -or $sites.Length -ne 1 -or [MiraxCastWindows]::OwnerId($sites[0]) -ne $ownerId -or
        -not [MiraxCastWindows]::IsChild($handle, $sites[0]) -or $handle -ne [MiraxCastWindows]::GetForegroundWindow()) {
        throw 'The foreground Control Center does not have one visible owned input site.'
    }
    return @{ Handle = $handle; Site = $sites[0]; OwnerId = $ownerId }
}

function Get-MiraxConnectedProperty($Booking, $Element, [AutomationProperty] $Property) {
    Assert-MiraxCastBookingCurrent $Booking
    $value = $Element.GetCurrentPropertyValue($Property, $true)
    if ([object]::ReferenceEquals($value, [AutomationElement]::NotSupported)) {
        throw "Cast UI Automation did not provide $($Property.ProgrammaticName)."
    }
    return $value
}

function Get-MiraxConnectedNativeElement($Booking, [IntPtr] $Handle, [int] $OwnerId) {
    Assert-MiraxCastBookingCurrent $Booking
    $element = [AutomationElement]::FromHandle($Handle)
    if ($null -eq $element -or (Get-MiraxConnectedProperty $Booking $element ([AutomationElement]::ProcessIdProperty)) -ne $OwnerId -or
        [IntPtr](Get-MiraxConnectedProperty $Booking $element ([AutomationElement]::NativeWindowHandleProperty)) -ne $Handle) {
        throw 'The Cast native window and visible UI Automation element do not match.'
    }
    Assert-MiraxCastBookingCurrent $Booking
    # ShellHost native panes can omit IsOffscreen; corroborate its UIA default with native visibility and bounds.
    $current = $element.Current
    $bounds = $current.BoundingRectangle
    if (-not [MiraxCastWindows]::IsWindowVisible($Handle) -or $bounds.IsEmpty -or
        -not ($bounds.Width -gt 0 -and $bounds.Height -gt 0) -or $current.IsOffscreen -ne $false) {
        throw 'The Cast native window and visible UI Automation element do not match.'
    }
    return $element
}

function Find-MiraxConnectedVisible($Booking, $Parent, [Condition] $Condition, [int] $OwnerId, [switch] $RequireUnique) {
    Assert-MiraxCastBookingCurrent $Booking
    $matches = $Parent.FindAll([TreeScope]::Descendants, $Condition)
    if ($RequireUnique -and $matches.Count -ne 1) { throw 'Expected one Cast control including offscreen matches.' }
    foreach ($element in $matches) {
        if (Get-MiraxConnectedProperty $Booking $element ([AutomationElement]::IsOffscreenProperty)) { continue }
        if ((Get-MiraxConnectedProperty $Booking $element ([AutomationElement]::ProcessIdProperty)) -ne $OwnerId) {
            throw 'A visible Cast control is not owned by the foreground ShellHost.'
        }
        $element
    }
}

function Get-MiraxConnectedControl($Booking, $Parent, [string] $Id, [ControlType] $Type, [int] $OwnerId, [switch] $RequireUnique) {
    $condition = [PropertyCondition]::new([AutomationElement]::AutomationIdProperty, $Id)
    $elements = @(Find-MiraxConnectedVisible $Booking $Parent $condition $OwnerId -RequireUnique:$RequireUnique)
    if ($elements.Count -ne 1 -or (Get-MiraxConnectedProperty $Booking $elements[0] ([AutomationElement]::ControlTypeProperty)) -ne $Type) {
        throw "Expected one visible owned '$Id' control of the expected type."
    }
    return $elements[0]
}

function Get-MiraxCastSurfaceOwner($Booking, $Native, [int] $SessionId) {
    Assert-MiraxCastBookingCurrent $Booking
    $owner = Get-Process -Id $Native.OwnerId
    if ($owner.ProcessName -cne 'ShellHost' -or $owner.SessionId -ne $SessionId -or -not $owner.Path) {
        throw 'The Cast UI is not owned by ShellHost in the current session.'
    }
    $windows = [Environment]::GetFolderPath([Environment+SpecialFolder]::Windows)
    $windowsPrefix = [IO.Path]::GetFullPath($windows).TrimEnd('\') + '\'
    $ownerPath = [IO.Path]::GetFullPath($owner.Path)
    if (-not $ownerPath.StartsWith($windowsPrefix, [StringComparison]::OrdinalIgnoreCase) -or
        -not [string]::Equals([IO.Path]::GetFileName($ownerPath), 'ShellHost.exe', [StringComparison]::OrdinalIgnoreCase)) {
        throw 'The Cast UI owner does not have the expected Windows ShellHost path.'
    }
    return @{ Path = $ownerPath; StartUtc = $owner.StartTime.ToUniversalTime() }
}

function Get-MiraxCastPage($Booking, $Native, [switch] $RequireUnique) {
    $ownerId = $Native.OwnerId
    $root = Get-MiraxConnectedNativeElement $Booking $Native.Handle $ownerId
    if ((Get-MiraxConnectedProperty $Booking $root ([AutomationElement]::ClassNameProperty)) -cne 'ControlCenterWindow') {
        throw 'The foreground ShellHost UI is not Control Center.'
    }
    $site = Get-MiraxConnectedNativeElement $Booking $Native.Site $ownerId
    $page = Get-MiraxConnectedControl $Booking $site 'PageWindow' ([ControlType]::Group) $ownerId -RequireUnique:$RequireUnique
    if (-not [string]::Equals((Get-MiraxConnectedProperty $Booking $page ([AutomationElement]::NameProperty)), '投射', [StringComparison]::Ordinal)) {
        throw 'Control Center is not on the zh-TW Cast page.'
    }
    return $page
}

function Invoke-MiraxConnectedCast {
    <#
    .SYNOPSIS
        Inspects or dispatches one action on an already foreground, booked Cast connection.
    .DESCRIPTION
        Run after Invoke-MiraxCastTarget in the same exclusive interactive PowerShell process.
        CheckLink must throw if the independently verified link identity is no longer current.
        Dispatched describes InvokePattern only, not the resulting topology or link state.
    #>
    param(
        [Parameter(Mandatory)] [object] $Reservation,
        [Parameter(Mandatory)] [string] $ActualSerial,
        [Parameter(Mandatory)] [string] $TargetName,
        [Parameter(Mandatory)] [ValidateSet('Inspect', 'Extend', 'Disconnect')] [string] $Action,
        [Parameter(Mandatory)] [scriptblock] $CheckLink
    )

    $ErrorActionPreference = 'Stop'
    $booking = Copy-MiraxCastBooking $Reservation $ActualSerial $TargetName
    Assert-MiraxConnectedCastReady
    $sessionId = [Diagnostics.Process]::GetCurrentProcess().SessionId

    function Get-MiraxConnectedRuntimeId($Element) {
        Assert-MiraxCastBookingCurrent $booking
        $key = $Element.GetRuntimeId() -join ':'
        if (-not $key) { throw 'A Cast control has no runtime identity.' }
        return $key
    }

    function Get-MiraxConnectedSelection($List) {
        Assert-MiraxCastBookingCurrent $booking
        foreach ($element in $List.GetCurrentPattern([SelectionPattern]::Pattern).Current.GetSelection()) {
            Get-MiraxConnectedRuntimeId $element
        }
    }

    function Get-MiraxConnectedRow($Element) {
        [pscustomobject] @{
            Element = $Element
            RuntimeId = Get-MiraxConnectedRuntimeId $Element
            Name = Get-MiraxConnectedProperty $booking $Element ([AutomationElement]::NameProperty)
            Enabled = Get-MiraxConnectedProperty $booking $Element ([AutomationElement]::IsEnabledProperty)
        }
    }

    function Get-MiraxConnectedState {
        $native = Get-MiraxConnectedNative $booking
        $ownerId = $native.OwnerId
        $owner = Get-MiraxCastSurfaceOwner $booking $native $sessionId
        $page = Get-MiraxCastPage $booking $native
        $label = Get-MiraxConnectedControl $booking $page 'TextConnectedDeviceName' ([ControlType]::Text) $ownerId
        $connectedName = Get-MiraxConnectedProperty $booking $label ([AutomationElement]::NameProperty)
        $list = Get-MiraxConnectedControl $booking $page 'ListViewDisplaySwitch' ([ControlType]::List) $ownerId
        $modeCondition = [PropertyCondition]::new([AutomationElement]::ControlTypeProperty, [ControlType]::ListItem)
        $modes = @(Find-MiraxConnectedVisible $booking $list $modeCondition $ownerId | ForEach-Object { Get-MiraxConnectedRow $_ })
        $buttons = @()
        if ($Action -eq 'Disconnect') {
            $buttonCondition = [AndCondition]::new([Condition[]] @(
                [PropertyCondition]::new([AutomationElement]::ControlTypeProperty, [ControlType]::Button),
                [PropertyCondition]::new([AutomationElement]::NameProperty, '中斷連線')
            ))
            $buttons = @(Find-MiraxConnectedVisible $booking $page $buttonCondition $ownerId | ForEach-Object { Get-MiraxConnectedRow $_ })
        }
        $plan = Resolve-MiraxConnectedCastAction -Action $Action -TargetName $booking.SinkName -ConnectedLabel $connectedName `
            -Selection @(Get-MiraxConnectedSelection $list) -Modes $modes -DisconnectButtons $buttons
        $uibc = Get-MiraxConnectedControl $booking $page 'UIBCEnabledCheckBox' ([ControlType]::CheckBox) $ownerId
        Assert-MiraxCastBookingCurrent $booking
        $toggleState = $uibc.GetCurrentPattern([TogglePattern]::Pattern).Current.ToggleState
        return @{
            Page = $page; List = $list; Plan = $plan
            Summary = [pscustomobject] @{
                Host = $booking.Host; Serial = $booking.Serial; TargetName = $booking.SinkName; SessionId = $sessionId
                ControlCenterHandle = $native.Handle.ToInt64(); InputSiteHandle = $native.Site.ToInt64()
                OwnerId = $ownerId; OwnerPath = $owner.Path; OwnerStartUtc = $owner.StartUtc
                PageRuntimeId = Get-MiraxConnectedRuntimeId $page
                ConnectedDeviceName = $connectedName; ConnectedRuntimeId = Get-MiraxConnectedRuntimeId $label
                ModeListRuntimeId = Get-MiraxConnectedRuntimeId $list
                SelectedMode = $plan.Mode.Name; SelectedModeRuntimeId = $plan.Mode.RuntimeId
                UibcToggleState = $toggleState.ToString(); UibcRuntimeId = Get-MiraxConnectedRuntimeId $uibc
                Action = $Action; Status = $plan.Status
                ControlName = if ($null -ne $plan.Control) { $plan.Control.Name }
                ControlRuntimeId = if ($null -ne $plan.Control) { $plan.Control.RuntimeId }
                DispatchBeginUtc = $null; DispatchReturnUtc = $null
            }
        }
    }

    $initial = Get-MiraxConnectedState
    Assert-MiraxCastBookingCurrent $booking
    # Check the independent link just before the final UI binding, with no intervening input.
    $null = & $CheckLink
    $current = Get-MiraxConnectedState
    $summary = $current.Summary
    foreach ($field in $summary.PSObject.Properties.Name) {
        if (-not [object]::Equals($initial.Summary.$field, $summary.$field)) {
            throw "The foreground Cast binding changed ($field); no action was dispatched."
        }
    }

    $invoke = $null
    if ($null -ne $current.Plan.Control) {
        $control = $current.Plan.Control.Element
        Assert-MiraxCastBookingCurrent $booking
        if (-not $control.TryGetCurrentPattern([InvokePattern]::Pattern, [ref] $invoke) -or $invoke -isnot [InvokePattern] -or
            -not (Get-MiraxConnectedProperty $booking $control ([AutomationElement]::IsEnabledProperty)) -or
            (Get-MiraxConnectedProperty $booking $control ([AutomationElement]::IsOffscreenProperty)) -or
            -not [string]::Equals((Get-MiraxConnectedProperty $booking $control ([AutomationElement]::NameProperty)), $summary.ControlName, [StringComparison]::Ordinal)) {
            throw 'The bound Cast control is no longer enabled, visible and invokable.'
        }
        $selected = @(Get-MiraxConnectedSelection $current.List)
        $modeName = Get-MiraxConnectedProperty $booking $current.Plan.Mode.Element ([AutomationElement]::NameProperty)
        if ($selected.Count -ne 1 -or $selected[0] -cne $summary.SelectedModeRuntimeId -or
            -not [string]::Equals($modeName, $summary.SelectedMode, [StringComparison]::Ordinal)) {
            throw 'The Cast mode selection changed before dispatch.'
        }
    }
    $label = Get-MiraxConnectedControl $booking $current.Page 'TextConnectedDeviceName' ([ControlType]::Text) $summary.OwnerId
    if ((Get-MiraxConnectedRuntimeId $label) -cne $summary.ConnectedRuntimeId -or
        -not [string]::Equals((Get-MiraxConnectedProperty $booking $label ([AutomationElement]::NameProperty)), $summary.ConnectedDeviceName, [StringComparison]::Ordinal)) {
        throw 'The bound Cast target changed before dispatch.'
    }
    $native = Get-MiraxConnectedNative $booking
    if ($native.Handle.ToInt64() -ne $summary.ControlCenterHandle -or $native.Site.ToInt64() -ne $summary.InputSiteHandle -or
        $native.OwnerId -ne $summary.OwnerId) {
        throw 'The Cast surface lost its foreground binding.'
    }
    Assert-MiraxCastBookingCurrent $booking
    if ($null -eq $invoke) { return $summary }

    $summary.Status = 'DispatchUnconfirmed'
    try {
        try {
            $summary.DispatchBeginUtc = [DateTimeOffset]::UtcNow
            $invoke.Invoke()
        } finally {
            $summary.DispatchReturnUtc = [DateTimeOffset]::UtcNow
        }
        Assert-MiraxCastBookingCurrent $booking
    } catch {
        Write-Host ('MiraxConnectedCastDispatch ' + ($summary | ConvertTo-Json -Compress))
        throw
    }
    $summary.Status = 'Dispatched'
    return $summary
}

function Close-MiraxIdlePicker {
    <#
    .SYNOPSIS
        Closes the run's foreground idle Cast picker, or reports its absence without input.
    .DESCRIPTION
        Pass the in-process Inspect result from this connection. The caller must first verify
        disconnection, idle sink P2P and no Miracast output on the exclusive console. Load Retained.ps1.
    #>
    param(
        [Parameter(Mandatory)] [object] $Reservation,
        [Parameter(Mandatory)] [string] $ActualSerial,
        [Parameter(Mandatory)] [string] $TargetName,
        [Parameter(Mandatory)] [object] $Connection
    )

    $ErrorActionPreference = 'Stop'
    $booking = Copy-MiraxCastBooking $Reservation $ActualSerial $TargetName
    Assert-MiraxConnectedCastReady
    $sessionId = [Diagnostics.Process]::GetCurrentProcess().SessionId
    Assert-MiraxIdlePickerBinding $booking $Connection $sessionId
    $native = Get-MiraxConnectedNative $booking -AllowAbsent
    $handle = [IntPtr] $Connection.ControlCenterHandle
    $result = [pscustomobject] @{
        Status = 'AlreadyClosed'; ControlCenterHandle = $Connection.ControlCenterHandle
        DispatchBeginUtc = $null; ObservedClosedUtc = $null
    }
    if ($null -eq $native) {
        if ([MiraxCastWindows]::IsWindowVisible($handle)) { throw 'The known Cast pane is missing from the visible window inventory.' }
        Assert-MiraxCastBookingCurrent $booking
        $result.ObservedClosedUtc = [DateTimeOffset]::UtcNow
        return $result
    }

    Initialize-CastShortcut
    function Assert-MiraxIdlePickerConsole {
        Assert-MiraxCastBookingCurrent $booking
        if ([MiraxCastShortcut]::WTSGetActiveConsoleSessionId() -ne $sessionId -or
            (Get-Process -ErrorAction Stop | Where-Object { $_.ProcessName -ieq 'LogonUI' -and $_.SessionId -eq $sessionId })) {
            throw 'The inspected Cast picker is not on the active unlocked console.'
        }
    }
    function Assert-MiraxIdlePickerPage($Native) {
        $owner = Get-MiraxCastSurfaceOwner $booking $Native $sessionId
        Assert-MiraxIdlePickerBinding $booking $Connection $sessionId $Native $owner
        $page = Get-MiraxCastPage $booking $Native -RequireUnique
        $connected = [PropertyCondition]::new([AutomationElement]::AutomationIdProperty, 'TextConnectedDeviceName')
        Assert-MiraxCastBookingCurrent $booking
        if ($page.FindAll([TreeScope]::Descendants, $connected).Count -ne 0) {
            throw 'The Cast picker still has a connected device control.'
        }
        $null = Get-MiraxConnectedControl $booking $page 'ListViewDevices' ([ControlType]::List) $Native.OwnerId -RequireUnique
    }

    Assert-MiraxIdlePickerConsole
    Assert-MiraxIdlePickerPage $native
    # 7236 is the Wi-Fi Display RTSP source port; reject pending and half-closed connections too.
    if (@(Get-NetTCPConnection -ErrorAction Stop | Where-Object {
        $_.LocalPort -eq 7236 -and $_.State -notin 'Listen', 'Closed', 'TimeWait', 'DeleteTCB'
    }).Count -ne 0) { throw 'A Cast RTSP connection is still active.' }

    $native = Get-MiraxConnectedNative $booking
    Assert-MiraxIdlePickerPage $native
    Assert-MiraxIdlePickerConsole
    $final = Get-MiraxConnectedNative $booking
    $owner = Get-MiraxCastSurfaceOwner $booking $final $sessionId
    Assert-MiraxIdlePickerBinding $booking $Connection $sessionId $final $owner
    if ([MiraxCastWindows]::VisibleWindows($handle, 'ControlCenterWindow') -contains $handle -or
        -not [MiraxCastWindows]::IsWindowVisible($handle) -or [MiraxCastWindows]::GetForegroundWindow() -ne $handle) {
        throw 'The idle Cast picker lost foreground before dismissal.'
    }
    Assert-MiraxCastBookingCurrent $booking
    $result.DispatchBeginUtc = [DateTimeOffset]::UtcNow
    [MiraxCastShortcut]::Open()

    $deadline = [DateTimeOffset]::UtcNow.AddSeconds(4)
    while ([DateTimeOffset]::UtcNow -lt $deadline) {
        Assert-MiraxCastBookingCurrent $booking
        if (-not [MiraxCastWindows]::IsWindowVisible($handle)) {
            if ([MiraxCastWindows]::VisibleWindows([IntPtr]::Zero, 'ControlCenterWindow').Length -ne 0) {
                throw 'Another Control Center is visible after Cast dismissal.'
            }
            Assert-MiraxCastBookingCurrent $booking
            $result.ObservedClosedUtc = [DateTimeOffset]::UtcNow
            $result.Status = 'Closed'
            return $result
        }
        Start-Sleep -Milliseconds 150
    }
    throw 'The Cast picker did not close before the dismissal deadline.'
}
