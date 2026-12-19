# Owner-granted reset authority for the assigned Windows host and console session.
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

# Read-only active topology readback through Show-WindowsPattern -Inspect.
function New-MiraxHostResetTopologyProbe {
    return {
        $output = @(pwsh -NoProfile -NonInteractive -File "$PSScriptRoot/Show-WindowsPattern.ps1" -Inspect)
        if ($LASTEXITCODE -notin 0,2) { throw 'Topology probe failed.' }
        $verdicts = @($output | Where-Object { $_ -is [string] -and $_ -match '^VERDICT ' })
        if ($verdicts.Count -eq 0) { throw 'Topology probe failed.' }
        # Miracast output technology is 15; any active path with it means topology takeover is needed.
        return [bool](@($output | Where-Object { $_ -is [string] -and $_ -match '(?:^| )tech=15(?: |$)' }).Count -ge 1)
    }
}

function Get-MiraxHostResetState {
    param(
        [int]$SessionId = [Diagnostics.Process]::GetCurrentProcess().SessionId,
        [scriptblock]$TopologyProbe = $null
    )

    Initialize-MiraxHostWindows
    if ($null -eq $TopologyProbe) { $TopologyProbe = New-MiraxHostResetTopologyProbe }
    $activeValue = [long][MiraxHostWindows]::WTSGetActiveConsoleSessionId()
    $activeSessionId = if ($activeValue -le [int]::MaxValue) { [int]$activeValue } else { $activeValue }
    $logonUiCount = @(Get-Process -Name LogonUI -ErrorAction SilentlyContinue |
        Where-Object { $_.SessionId -eq $SessionId }).Count
    $settings = @(Get-Process -Name SystemSettings -ErrorAction SilentlyContinue |
        Where-Object { $_.SessionId -eq $SessionId } |
        ForEach-Object {
            [pscustomobject]@{
                Id = [int]$_.Id
                SessionId = [int]$_.SessionId
                Path = $_.Path
            }
        })
    $controlCenter = [long[]]@([MiraxHostWindows]::VisibleWindowsByClass('ControlCenterWindow') |
        ForEach-Object { $_.ToInt64() })
    $pattern = [long[]]@([MiraxHostWindows]::VisibleWindowsByTitle('WindowsPattern') |
        ForEach-Object { $_.ToInt64() })
    $topologyActive = [bool](& $TopologyProbe)

    return [pscustomobject]@{
        Host = [Environment]::MachineName
        IsWindows = [bool]$IsWindows
        UserInteractive = [bool][Environment]::UserInteractive
        SessionId = $SessionId
        ActiveConsoleSessionId = $activeSessionId
        LogonUiCount = $logonUiCount
        Settings = $settings
        ControlCenter = $controlCenter
        Pattern = $pattern
        TopologyActive = $topologyActive
    }
}

function Get-MiraxHostResetPlan {
    param(
        [AllowNull()] $State,
        [AllowNull()] [string]$SourceHost,
        [int]$SessionId = [Diagnostics.Process]::GetCurrentProcess().SessionId
    )

    function Read-ResetField($Object, [string]$Name) {
        if ($null -eq $Object) { return $null }
        if ($Object -is [Collections.IDictionary]) {
            if ($Object.Contains($Name)) { return $Object[$Name] }
            return $null
        }
        $property = $Object.PSObject.Properties[$Name]
        if ($null -ne $property) { return $property.Value }
        return $null
    }

    function Test-ResetInteger($Value) {
        return $Value -is [byte] -or $Value -is [sbyte] -or $Value -is [int16] -or $Value -is [uint16] -or
            $Value -is [int] -or $Value -is [uint32] -or $Value -is [long] -or $Value -is [uint64]
    }

    function Test-ResetNumberEquals($Value, [long]$Expected) {
        if (-not (Test-ResetInteger $Value)) { return $false }
        try { return [long]$Value -eq $Expected } catch { return $false }
    }

    function ConvertTo-ResetLong($Value) {
        if (-not (Test-ResetInteger $Value)) { return $null }
        try { return [long]$Value } catch { return $null }
    }

    $errors = [Collections.Generic.List[string]]::new()

    $hostValue = Read-ResetField $State 'Host'
    if ([string]::IsNullOrWhiteSpace($SourceHost) -or $hostValue -isnot [string] -or
        [string]::IsNullOrWhiteSpace($hostValue) -or
        -not [string]::Equals($hostValue, $SourceHost, [StringComparison]::OrdinalIgnoreCase)) {
        $errors.Add("Host must equal source host '$SourceHost' (actual '$hostValue').")
    }

    $windowsHost = Read-ResetField $State 'IsWindows'
    if ($windowsHost -isnot [bool] -or -not $windowsHost) {
        $errors.Add('IsWindows must be true.')
    }

    $interactive = Read-ResetField $State 'UserInteractive'
    if ($interactive -isnot [bool] -or -not $interactive) {
        $errors.Add('UserInteractive must be true.')
    }

    $stateSession = Read-ResetField $State 'SessionId'
    $activeSession = Read-ResetField $State 'ActiveConsoleSessionId'
    if ($SessionId -le 0) {
        $errors.Add("SessionId must be a positive Int32 (actual '$SessionId').")
    } elseif ($stateSession -isnot [int] -or $stateSession -le 0) {
        $errors.Add("State SessionId must be a positive Int32 (actual '$stateSession').")
    } elseif ($stateSession -ne $SessionId) {
        $errors.Add("State SessionId must equal assigned session $SessionId (actual '$stateSession').")
    } elseif (-not (Test-ResetNumberEquals $activeSession $SessionId)) {
        $errors.Add("ActiveConsoleSessionId must equal assigned session $SessionId (actual '$activeSession').")
    }

    $logonUiCount = Read-ResetField $State 'LogonUiCount'
    if (-not (Test-ResetNumberEquals $logonUiCount 0)) {
        $errors.Add("LogonUiCount must be 0 (actual '$logonUiCount').")
    }

    if ($errors.Count -gt 0) {
        throw "Host reset refused: $($errors -join '; ')"
    }

    $actions = [Collections.Generic.List[object]]::new()
    foreach ($setting in @(Read-ResetField $State 'Settings')) {
        if ($null -eq $setting) { continue }
        if (-not (Test-ResetNumberEquals (Read-ResetField $setting 'SessionId') $SessionId)) { continue }
        $settingId = ConvertTo-ResetLong (Read-ResetField $setting 'Id')
        if ($null -eq $settingId -or $settingId -le 0 -or $settingId -gt [int]::MaxValue) { continue }
        $actions.Add([pscustomobject]@{ Kind = 'StopSystemSettings'; Target = [int]$settingId })
    }
    foreach ($handle in @(Read-ResetField $State 'ControlCenter')) {
        $value = ConvertTo-ResetLong $handle
        if ($null -eq $value -or $value -eq 0) { continue }
        $actions.Add([pscustomobject]@{ Kind = 'CloseControlCenterWindow'; Target = $value })
    }
    foreach ($handle in @(Read-ResetField $State 'Pattern')) {
        $value = ConvertTo-ResetLong $handle
        if ($null -eq $value -or $value -eq 0) { continue }
        $actions.Add([pscustomobject]@{ Kind = 'ClosePatternWindow'; Target = $value })
    }
    $topologyActive = Read-ResetField $State 'TopologyActive'
    if ($topologyActive -is [bool] -and $topologyActive) {
        $actions.Add([pscustomobject]@{ Kind = 'RestoreTopology'; Target = $null })
    }

    return $actions.ToArray()
}

function Invoke-MiraxHostReset {
    param(
        [AllowNull()] [string]$SourceHost,
        [Parameter(Mandatory)] [string]$LedgerPath,
        [int]$SessionId = [Diagnostics.Process]::GetCurrentProcess().SessionId,
        [scriptblock]$GetState = $null,
        [scriptblock]$StopProcess = $null,
        [scriptblock]$CloseWindow = $null,
        [scriptblock]$RestoreTopology = $null,
        [scriptblock]$TopologyProbe = $null
    )

    if ([string]::IsNullOrWhiteSpace($LedgerPath)) {
        throw 'Host reset ledger path is required.'
    }
    $ledgerFull = [IO.Path]::GetFullPath($LedgerPath)
    $ledgerDir = [IO.Path]::GetDirectoryName($ledgerFull)
    if (-not [string]::IsNullOrEmpty($ledgerDir)) {
        $null = [IO.Directory]::CreateDirectory($ledgerDir)
    }

    function Add-ResetLedgerEntry([string]$Action, $Target, [string]$Outcome, [string]$Detail) {
        $entry = [ordered]@{
            utc = [DateTimeOffset]::UtcNow.ToString('o')
            action = $Action
            target = $Target
            outcome = $Outcome
            detail = $Detail
        }
        $entry | ConvertTo-Json -Compress -Depth 4 |
            Add-Content -LiteralPath $ledgerFull -Encoding utf8
    }

    if ($null -eq $TopologyProbe) { $TopologyProbe = New-MiraxHostResetTopologyProbe }
    function Read-HostResetState {
        if ($null -eq $GetState) {
            return Get-MiraxHostResetState -SessionId $SessionId -TopologyProbe $TopologyProbe
        }
        return & $GetState
    }
    $state = Read-HostResetState

    try {
        $actions = @(Get-MiraxHostResetPlan -State $state -SourceHost $SourceHost -SessionId $SessionId)
    } catch {
        $message = $_.Exception.Message
        if ($message.StartsWith('Host reset refused: ', [StringComparison]::Ordinal)) {
            Add-ResetLedgerEntry 'Guard' $SourceHost 'Refused' $message
        }
        throw
    }

    $needsTopologyRestore = @($actions | Where-Object { $_.Kind -ceq 'RestoreTopology' }).Count -gt 0
    if ($needsTopologyRestore -and $null -eq $RestoreTopology) {
        $message = 'Host reset refused: active topology restore is unavailable'
        Add-ResetLedgerEntry 'RestoreTopology' $null 'Refused' $message
        throw $message
    }

    if ($null -eq $StopProcess) {
        $StopProcess = {
            param($Target)
            $processId = [int]$Target
            if ($processId -le 0) { throw "Invalid process ID '$Target'." }
            if ($null -eq (Get-Process -Id $processId -ErrorAction SilentlyContinue)) { return }
            Stop-Process -Id $processId -Force -ErrorAction Stop
            $deadline = [DateTimeOffset]::UtcNow.AddSeconds(5)
            # -Id can report access denied transiently while a Windows app is terminating.
            while (@(Get-Process -Name SystemSettings -ErrorAction SilentlyContinue |
                Where-Object { $_.Id -eq $processId }).Count -gt 0) {
                if ([DateTimeOffset]::UtcNow -ge $deadline) {
                    throw "SystemSettings process $processId did not stop within 5 seconds."
                }
                Start-Sleep -Milliseconds 100
            }
        }
    }
    if ($null -eq $CloseWindow) {
        $CloseWindow = {
            param($Target)
            $handle = [long]$Target
            if ($handle -eq 0) { throw "Invalid window handle '$Target'." }
            Initialize-MiraxHostWindows
            if (-not [MiraxHostWindows]::PostClose($handle)) {
                throw "Failed to post WM_CLOSE to window $handle."
            }
            $deadline = [DateTimeOffset]::UtcNow.AddSeconds(5)
            while ([MiraxHostWindows]::IsVisibleHandle($handle)) {
                if ([DateTimeOffset]::UtcNow -ge $deadline) {
                    throw "Window $handle did not close within 5 seconds."
                }
                Start-Sleep -Milliseconds 100
            }
        }
    }

    foreach ($action in $actions) {
        $kind = $action.Kind
        $target = $action.Target
        try {
            switch ($kind) {
                'StopSystemSettings' { $null = & $StopProcess $target }
                'CloseControlCenterWindow' { $null = & $CloseWindow $target }
                'ClosePatternWindow' { $null = & $CloseWindow $target }
                'RestoreTopology' { $null = & $RestoreTopology $target }
                default { throw "Unknown host reset action '$kind'." }
            }
        } catch {
            Add-ResetLedgerEntry $kind $target 'Failed' $_.Exception.Message
            throw
        }
        Add-ResetLedgerEntry $kind $target 'Succeeded' ''
    }

    try {
        $finalState = Read-HostResetState
        $residual = @(Get-MiraxHostResetPlan -State $finalState -SourceHost $SourceHost -SessionId $SessionId)
    } catch {
        $message = $_.Exception.Message
        Add-ResetLedgerEntry 'FinalState' $null 'Unverified' $message
        throw "Host reset verification failed: $message"
    }
    if ($residual.Count -eq 0) {
        Add-ResetLedgerEntry 'FinalState' $null 'Clean' ''
    } else {
        $residualDetail = @($residual | ForEach-Object { "$($_.Kind):$($_.Target)" }) -join ','
        Add-ResetLedgerEntry 'FinalState' $null 'Residual' $residualDetail
        throw "Host reset left residual state: $residualDetail"
    }

    return [pscustomobject]@{
        Host = $SourceHost
        SessionId = $SessionId
        Actions = [object[]]$actions
        FinalState = $finalState
        Residual = [object[]]$residual
    }
}
