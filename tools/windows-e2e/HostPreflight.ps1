# Read-only Windows host baseline for the assigned Windows 11 zh-TW E2E host.
function Initialize-MiraxHostWindows {
    if ('MiraxHostWindows' -as [type]) { return }
    Add-Type -TypeDefinition @'
using System;
using System.Collections.Generic;
using System.ComponentModel;
using System.Runtime.InteropServices;
using System.Text;

public static class MiraxHostWindows {
    private delegate bool WindowVisitor(IntPtr window, IntPtr data);
    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool EnumWindows(WindowVisitor visitor, IntPtr data);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern int GetClassName(IntPtr window, StringBuilder name, int capacity);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern int GetWindowText(IntPtr window, StringBuilder name, int capacity);
    [DllImport("user32.dll")]
    public static extern bool IsWindowVisible(IntPtr window);
    [DllImport("user32.dll")]
    public static extern IntPtr GetForegroundWindow();
    [DllImport("kernel32.dll")]
    public static extern uint WTSGetActiveConsoleSessionId();
    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool PostMessage(IntPtr window, uint message, IntPtr wParam, IntPtr lParam);

    private const uint WM_CLOSE = 0x0010;

    private static IntPtr[] VisibleWindows(Predicate<IntPtr> match) {
        var matches = new List<IntPtr>();
        WindowVisitor visit = (window, _) => {
            if (IsWindowVisible(window) && match(window) && !matches.Contains(window)) matches.Add(window);
            return true;
        };
        if (!EnumWindows(visit, IntPtr.Zero)) throw new Win32Exception(Marshal.GetLastWin32Error());
        // EnumWindows can omit a ShellHost flyout or foreground pattern window on Windows 11.
        IntPtr foreground = GetForegroundWindow();
        if (foreground != IntPtr.Zero && IsWindowVisible(foreground) && match(foreground) && !matches.Contains(foreground)) {
            matches.Add(foreground);
        }
        return matches.ToArray();
    }

    public static IntPtr[] VisibleWindowsByClass(string className) {
        return VisibleWindows(window => {
            var name = new StringBuilder(256);
            return GetClassName(window, name, name.Capacity) > 0 &&
                String.Equals(name.ToString(), className, StringComparison.Ordinal);
        });
    }

    public static IntPtr[] VisibleWindowsByTitle(string title) {
        return VisibleWindows(window => {
            var name = new StringBuilder(1024);
            return GetWindowText(window, name, name.Capacity) > 0 &&
                String.Equals(name.ToString(), title, StringComparison.Ordinal);
        });
    }

    public static bool IsVisibleHandle(long handle) {
        return handle != 0 && IsWindowVisible(new IntPtr(handle));
    }

    public static bool PostClose(long handle) {
        return handle != 0 && PostMessage(new IntPtr(handle), WM_CLOSE, IntPtr.Zero, IntPtr.Zero);
    }
}
'@
}

function Get-MiraxSelectorLabelBaseline {
    return [pscustomobject]@{
        HostLocale = 'zh-TW'
        PhoneLocalePrefix = 'en-'
        WindowClasses = [string[]]@('ControlCenterWindow', 'Windows.UI.Input.InputSite.WindowClass', 'ApplicationFrameWindow')
        WindowTitles = [string[]]@('WindowsPattern')
        AutomationIds = [string[]]@(
            'SystemSettings_Display_ConnectWireless_Button', 'PageWindow', 'ListViewDevices',
            'TextConnectedDeviceName', 'ListViewDisplaySwitch', 'UIBCEnabledCheckBox'
        )
        WindowsLabels = [ordered]@{
            CastPage = '投射'
            ConnectedPrefix = '已連線到 '
            Extend = '延伸'
            Clone = '同步顯示'
            Disconnect = '中斷連線'
        }
        PhoneLabels = [ordered]@{
            START = 'Broadcast off. Activate to start broadcast.'
            STOP = 'Broadcast on. Activate to stop broadcast.'
            END = 'End connection'
            ASK = 'End this Miracast connection?'
            HANDLE = 'Open projection controls'
            SETTINGS = 'Other settings'
            DEBUG = 'Show debug info'
            CLOSE = 'Close control panel'
            WAITING = 'Preparing gesture protection…'
            MATTER_WAITING = 'Matter status: Waiting for Connection'
            INVITE = 'Windows · Press Win + K'
        }
    }
}

function Test-MiraxSelectorLabelBaseline {
    param(
        [Parameter(Mandatory)] [string]$Root,
        [AllowNull()] $Baseline = $null
    )

    if ([string]::IsNullOrWhiteSpace($Root) -or -not (Test-Path -LiteralPath $Root -PathType Container)) {
        throw "Selector/label baseline root is not a directory: $Root"
    }

    function Read-BaselineField($Object, [string]$Name) {
        if ($null -eq $Object) { return $null }
        if ($Object -is [Collections.IDictionary]) {
            if ($Object.Contains($Name)) { return $Object[$Name] }
            return $null
        }
        $property = $Object.PSObject.Properties[$Name]
        if ($null -ne $property) { return $property.Value }
        return $null
    }

    function Get-BaselineEntries($Map) {
        if ($null -eq $Map) { return }
        if ($Map -is [Collections.IDictionary]) {
            foreach ($key in $Map.Keys) {
                [pscustomobject]@{ Key = [string]$key; Value = [string]$Map[$key] }
            }
            return
        }
        foreach ($property in $Map.PSObject.Properties) {
            [pscustomobject]@{ Key = [string]$property.Name; Value = [string]$property.Value }
        }
    }

    if ($null -eq $Baseline) { $Baseline = Get-MiraxSelectorLabelBaseline }
    $rootFull = [IO.Path]::GetFullPath($Root)
    $windowsCast = 'tools/windows-e2e/WindowsCast.ps1'
    $connectedCast = 'tools/windows-e2e/ConnectedCast.ps1'
    $retained = 'tools/windows-e2e/Retained.ps1'
    $sinkUi = 'tools/windows-e2e/sink_ui.py'
    $texts = @{}
    foreach ($relative in @($windowsCast, $connectedCast, $retained, $sinkUi)) {
        $path = [IO.Path]::Combine($rootFull, $relative.Replace('/', [IO.Path]::DirectorySeparatorChar))
        if (-not (Test-Path -LiteralPath $path -PathType Leaf)) {
            throw "Missing baseline source: $relative"
        }
        $texts[$relative] = [IO.File]::ReadAllText($path)
    }

    $errors = [Collections.Generic.List[string]]::new()
    function Add-BaselineDrift([string]$Relative, [string]$Value) {
        $errors.Add("Selector/label baseline drift: $Relative lacks $Value.")
    }

    $windowClasses = @(Read-BaselineField $Baseline 'WindowClasses')
    $windowTitles = @(Read-BaselineField $Baseline 'WindowTitles')
    $automationIds = @(Read-BaselineField $Baseline 'AutomationIds')
    $windowsLabels = Read-BaselineField $Baseline 'WindowsLabels'
    $phoneLabels = Read-BaselineField $Baseline 'PhoneLabels'

    # WindowsCast.ps1 owns all window classes and the Settings/connect/picker automation IDs.
    foreach ($value in $windowClasses) {
        if ($value -isnot [string] -or $value.Length -eq 0) { continue }
        if (-not $texts[$windowsCast].Contains($value)) { Add-BaselineDrift $windowsCast $value }
    }
    foreach ($index in 0, 1, 2) {
        if ($index -ge $automationIds.Count) { continue }
        $value = [string]$automationIds[$index]
        if (-not $texts[$windowsCast].Contains($value)) { Add-BaselineDrift $windowsCast $value }
    }

    # ConnectedCast.ps1 owns the two ShellHost window classes, connected IDs and zh-TW labels.
    foreach ($index in 0, 1) {
        if ($index -ge $windowClasses.Count) { continue }
        $value = [string]$windowClasses[$index]
        if (-not $texts[$connectedCast].Contains($value)) { Add-BaselineDrift $connectedCast $value }
    }
    foreach ($index in 1, 2, 3, 4, 5) {
        if ($index -ge $automationIds.Count) { continue }
        $value = [string]$automationIds[$index]
        if (-not $texts[$connectedCast].Contains($value)) { Add-BaselineDrift $connectedCast $value }
    }
    foreach ($entry in @(Get-BaselineEntries $windowsLabels)) {
        if (-not $texts[$connectedCast].Contains($entry.Value)) { Add-BaselineDrift $connectedCast $entry.Value }
    }

    # Retained.ps1 owns the pattern window title used for FindWindow.
    foreach ($value in $windowTitles) {
        if ($value -isnot [string] -or $value.Length -eq 0) { continue }
        if (-not $texts[$retained].Contains($value)) { Add-BaselineDrift $retained $value }
    }

    # Phone UI labels must stay exact Final[str] constants in sink_ui.py.
    foreach ($entry in @(Get-BaselineEntries $phoneLabels)) {
        $pattern = '(?m)^{0}: Final\[str\] = ''{1}''$' -f ([regex]::Escape($entry.Key)), ([regex]::Escape($entry.Value))
        if (-not [regex]::IsMatch($texts[$sinkUi], $pattern)) {
            Add-BaselineDrift $sinkUi "$($entry.Key): Final[str] = '$($entry.Value)'"
        }
    }

    return [pscustomobject]@{
        Ok = ($errors.Count -eq 0)
        Errors = [string[]]$errors.ToArray()
        Baseline = $Baseline
    }
}

function Test-MiraxHostPreflightState {
    param(
        [AllowNull()] $State,
        [AllowNull()] [string]$ExpectedHost,
        [string]$ExpectedLocale = 'zh-TW',
        [string]$Root = $null
    )

    function Read-HostField([string]$Name) {
        if ($null -eq $State) { return $null }
        if ($State -is [Collections.IDictionary]) {
            if ($State.Contains($Name)) { return $State[$Name] }
            return $null
        }
        $property = $State.PSObject.Properties[$Name]
        if ($null -ne $property) { return $property.Value }
        return $null
    }

    function Test-HostInteger($Value) {
        return $Value -is [byte] -or $Value -is [sbyte] -or $Value -is [int16] -or $Value -is [uint16] -or
            $Value -is [int] -or $Value -is [uint32] -or $Value -is [long] -or $Value -is [uint64]
    }

    function Test-HostNumberEquals($Value, [long]$Expected) {
        if (-not (Test-HostInteger $Value)) { return $false }
        try { return [long]$Value -eq $Expected } catch { return $false }
    }

    $errors = [Collections.Generic.List[string]]::new()

    $windowsHost = Read-HostField 'IsWindows'
    if ($windowsHost -isnot [bool] -or -not $windowsHost) {
        $errors.Add('IsWindows must be true.')
    }

    $interactive = Read-HostField 'UserInteractive'
    if ($interactive -isnot [bool] -or -not $interactive) {
        $errors.Add('UserInteractive must be true.')
    }

    $hostValue = Read-HostField 'Host'
    if ($hostValue -isnot [string] -or [string]::IsNullOrWhiteSpace($hostValue) -or
        [string]::IsNullOrWhiteSpace($ExpectedHost) -or
        -not [string]::Equals($hostValue, $ExpectedHost, [StringComparison]::OrdinalIgnoreCase)) {
        $errors.Add("Host must equal expected host '$ExpectedHost' (actual '$hostValue').")
    }

    $sessionId = Read-HostField 'SessionId'
    $activeSessionId = Read-HostField 'ActiveConsoleSessionId'
    $sessionValid = $sessionId -is [int] -and $sessionId -gt 0
    if (-not $sessionValid) {
        $errors.Add("SessionId must be a positive Int32 (actual '$sessionId').")
    } elseif (-not (Test-HostNumberEquals $activeSessionId ([long]$sessionId))) {
        $errors.Add("SessionId must equal ActiveConsoleSessionId (SessionId=$sessionId, ActiveConsoleSessionId=$activeSessionId).")
    }

    $logonUiCount = Read-HostField 'LogonUiCount'
    if (-not (Test-HostNumberEquals $logonUiCount 0)) {
        $errors.Add("LogonUiCount must be 0 (actual '$logonUiCount').")
    }

    $locale = Read-HostField 'Locale'
    if ($locale -isnot [string] -or
        -not [string]::Equals($locale, $ExpectedLocale, [StringComparison]::OrdinalIgnoreCase)) {
        $errors.Add("Locale must equal expected locale '$ExpectedLocale' (actual '$locale').")
    }

    $settingsCount = Read-HostField 'SettingsCount'
    if (-not (Test-HostNumberEquals $settingsCount 0)) {
        $errors.Add("SettingsCount must be 0 (actual '$settingsCount').")
    }

    $visibleControlCenter = Read-HostField 'VisibleControlCenter'
    if (-not (Test-HostNumberEquals $visibleControlCenter 0)) {
        $errors.Add("VisibleControlCenter must be 0 (actual '$visibleControlCenter').")
    }

    $patternWindowVisible = Read-HostField 'PatternWindowVisible'
    if (-not (Test-HostNumberEquals $patternWindowVisible 0)) {
        $errors.Add("PatternWindowVisible must be 0 (actual '$patternWindowVisible').")
    }

    $foreground = Read-HostField 'ForegroundWindow'
    if (-not (Test-HostInteger $foreground) -or $foreground -eq 0) {
        $errors.Add("ForegroundWindow must be a nonzero Int64 handle (actual '$foreground').")
    }

    if (-not [string]::IsNullOrWhiteSpace($Root)) {
        $baseline = Test-MiraxSelectorLabelBaseline -Root $Root
        foreach ($baselineError in $baseline.Errors) {
            $errors.Add($baselineError)
        }
    }

    return [pscustomobject]@{
        Ok = ($errors.Count -eq 0)
        Errors = [string[]]$errors.ToArray()
        State = $State
    }
}

function Get-MiraxHostPreflightState {
    param(
        [int]$SessionId = [Diagnostics.Process]::GetCurrentProcess().SessionId
    )

    Initialize-MiraxHostWindows
    $activeValue = [long][MiraxHostWindows]::WTSGetActiveConsoleSessionId()
    $activeSessionId = if ($activeValue -le [int]::MaxValue) { [int]$activeValue } else { $activeValue }
    $logonUiCount = @(Get-Process -Name LogonUI -ErrorAction SilentlyContinue |
        Where-Object { $_.SessionId -eq $SessionId }).Count
    $settingsCount = @(Get-Process -Name SystemSettings -ErrorAction SilentlyContinue |
        Where-Object { $_.SessionId -eq $SessionId }).Count
    $visibleControlCenter = @([MiraxHostWindows]::VisibleWindowsByClass('ControlCenterWindow')).Count
    $patternWindowVisible = @([MiraxHostWindows]::VisibleWindowsByTitle('WindowsPattern')).Count
    $foregroundWindow = ([MiraxHostWindows]::GetForegroundWindow()).ToInt64()

    return [pscustomobject]@{
        Host = [Environment]::MachineName
        IsWindows = [bool]$IsWindows
        UserInteractive = [bool][Environment]::UserInteractive
        SessionId = $SessionId
        ActiveConsoleSessionId = $activeSessionId
        LogonUiCount = $logonUiCount
        Locale = [Globalization.CultureInfo]::CurrentUICulture.Name
        SettingsCount = $settingsCount
        VisibleControlCenter = $visibleControlCenter
        PatternWindowVisible = $patternWindowVisible
        ForegroundWindow = $foregroundWindow
    }
}

function Assert-MiraxHostPreflight {
    param(
        [AllowNull()] $State,
        [AllowNull()] [string]$ExpectedHost,
        [Parameter(Mandatory)] [string]$ArtifactDir,
        [string]$ExpectedLocale = 'zh-TW',
        [string]$Root = $null
    )

    $result = Test-MiraxHostPreflightState -State $State -ExpectedHost $ExpectedHost -ExpectedLocale $ExpectedLocale -Root $Root
    if (-not [string]::IsNullOrWhiteSpace($Root)) {
        $result | Add-Member -NotePropertyName baseline -NotePropertyValue (Get-MiraxSelectorLabelBaseline)
    }
    $fullDir = [IO.Path]::GetFullPath($ArtifactDir)
    $null = [IO.Directory]::CreateDirectory($fullDir)
    $artifact = [ordered]@{
        utc = [DateTimeOffset]::UtcNow.ToString('o')
        state = $State
        result = $result
    }
    $artifact | ConvertTo-Json -Depth 8 |
        Set-Content -LiteralPath (Join-Path $fullDir 'preflight.json') -Encoding utf8

    if (-not $result.Ok) {
        throw "Host preflight failed: $($result.Errors -join '; ')"
    }
    return $result
}
