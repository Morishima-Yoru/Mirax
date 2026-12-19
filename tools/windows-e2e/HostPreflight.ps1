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

function Test-MiraxHostPreflightState {
    param(
        [AllowNull()] $State,
        [AllowNull()] [string]$ExpectedHost,
        [string]$ExpectedLocale = 'zh-TW'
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
        [string]$ExpectedLocale = 'zh-TW'
    )

    $result = Test-MiraxHostPreflightState -State $State -ExpectedHost $ExpectedHost -ExpectedLocale $ExpectedLocale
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
