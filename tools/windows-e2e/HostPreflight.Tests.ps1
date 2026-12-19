# Offline host preflight controls. Never reads the live host or mutates Windows state.
Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$PSStyle.OutputRendering = 'PlainText'
. "$PSScriptRoot/HostPreflight.ps1"

$script:checks = 0
function Assert-True([bool]$Condition, [string]$Message) {
    if (-not $Condition) { throw $Message }
    $script:checks++
}

function New-PreflightState {
    return [pscustomobject]@{
        Host = 'MIRAX-HOST'
        IsWindows = $true
        UserInteractive = $true
        SessionId = 1
        ActiveConsoleSessionId = 1
        LogonUiCount = 0
        Locale = 'zh-TW'
        SettingsCount = 0
        VisibleControlCenter = 0
        PatternWindowVisible = 0
        ForegroundWindow = [long]65536
    }
}

$good = New-PreflightState
$result = Test-MiraxHostPreflightState -State $good -ExpectedHost 'mirax-host'
Assert-True ($result -is [pscustomobject]) 'Preflight result must be a pscustomobject.'
Assert-True ($result.Ok -is [bool] -and $result.Ok) 'Good host state must pass.'
Assert-True ($result.Errors -is [string[]] -and $result.Errors.Count -eq 0) 'Good host state must have an empty string array of errors.'
Assert-True ([object]::ReferenceEquals($result.State, $good)) 'Preflight result must preserve the original state reference.'

$lowerLocale = New-PreflightState
$lowerLocale.Locale = 'zh-tw'
Assert-True ((Test-MiraxHostPreflightState -State $lowerLocale -ExpectedHost 'MIRAX-HOST').Ok) 'Locale comparison must be case-insensitive.'

$violations = @(
    @{ Name = 'host'; Pattern = '^Host '; Change = { param($state) $state.Host = 'OTHER-HOST' } },
    @{ Name = 'IsWindows'; Pattern = '^IsWindows '; Change = { param($state) $state.IsWindows = $false } },
    @{ Name = 'UserInteractive'; Pattern = '^UserInteractive '; Change = { param($state) $state.UserInteractive = $false } },
    @{ Name = 'session mismatch'; Pattern = '^SessionId must equal ActiveConsoleSessionId'; Change = { param($state) $state.SessionId = 2 } },
    @{ Name = 'LogonUi'; Pattern = '^LogonUiCount '; Change = { param($state) $state.LogonUiCount = 1 } },
    @{ Name = 'locale'; Pattern = '^Locale '; Change = { param($state) $state.Locale = 'en-US' } },
    @{ Name = 'SettingsCount'; Pattern = '^SettingsCount '; Change = { param($state) $state.SettingsCount = 1 } },
    @{ Name = 'ControlCenter'; Pattern = '^VisibleControlCenter '; Change = { param($state) $state.VisibleControlCenter = 1 } },
    @{ Name = 'pattern'; Pattern = '^PatternWindowVisible '; Change = { param($state) $state.PatternWindowVisible = 1 } },
    @{ Name = 'foreground zero'; Pattern = '^ForegroundWindow '; Change = { param($state) $state.ForegroundWindow = [long]0 } }
)
foreach ($violation in $violations) {
    $state = New-PreflightState
    & $violation.Change $state
    $threw = $false
    $bad = $null
    try {
        $bad = Test-MiraxHostPreflightState -State $state -ExpectedHost 'MIRAX-HOST'
    } catch {
        $threw = $true
    }
    Assert-True (-not $threw) "Preflight must not throw for ordinary mismatch: $($violation.Name)."
    Assert-True ($bad.Ok -is [bool] -and -not $bad.Ok) "Violation must fail preflight: $($violation.Name)."
    Assert-True ($bad.Errors -is [string[]] -and $bad.Errors.Count -eq 1) "Violation must report one stable error: $($violation.Name)."
    Assert-True ($bad.Errors[0] -cmatch $violation.Pattern) "Unexpected preflight error for $($violation.Name): $($bad.Errors[0])"
    Assert-True ([object]::ReferenceEquals($bad.State, $state)) "Violation result must preserve state: $($violation.Name)."
}

$combined = New-PreflightState
$combined.Host = 'OTHER-HOST'
$combined.SettingsCount = 2
$combined.ForegroundWindow = [long]0
$combinedResult = Test-MiraxHostPreflightState -State $combined -ExpectedHost 'MIRAX-HOST'
Assert-True (-not $combinedResult.Ok -and $combinedResult.Errors.Count -eq 3) 'Preflight must collect all violations.'
Assert-True (($combinedResult.Errors[0] -cmatch '^Host ') -and ($combinedResult.Errors[1] -cmatch '^SettingsCount ') -and
    ($combinedResult.Errors[2] -cmatch '^ForegroundWindow ')) 'Collected preflight errors must be deterministic.'

$temp = [IO.Directory]::CreateTempSubdirectory('mirax-host-preflight-')
try {
    $goodDir = Join-Path $temp.FullName 'good-artifacts'
    Assert-True (-not (Test-Path -LiteralPath $goodDir)) 'Artifact directory must start absent.'
    $asserted = Assert-MiraxHostPreflight -State $good -ExpectedHost 'MIRAX-HOST' -ArtifactDir $goodDir
    Assert-True ($asserted.Ok -is [bool] -and $asserted.Ok) 'Assert must return the successful preflight result.'
    Assert-True ($asserted.Errors -is [string[]] -and $asserted.Errors.Count -eq 0) 'Successful assert must keep empty errors.'
    $preflightPath = Join-Path $goodDir 'preflight.json'
    Assert-True (Test-Path -LiteralPath $preflightPath -PathType Leaf) 'Assert must write preflight.json.'
    $saved = Get-Content -LiteralPath $preflightPath -Raw | ConvertFrom-Json -DateKind String
    Assert-True ((@($saved.PSObject.Properties.Name) -join ',') -ceq 'utc,state,result') 'preflight.json must contain utc, state and result.'
    Assert-True ($saved.state.Host -ceq 'MIRAX-HOST' -and $saved.state.SessionId -eq 1 -and
        $saved.state.ForegroundWindow -eq 65536) 'preflight.json must preserve the supplied state.'
    Assert-True ($saved.result.Ok -is [bool] -and $saved.result.Ok -and @($saved.result.Errors).Count -eq 0) 'preflight.json must preserve the result.'
    $parsedUtc = [DateTimeOffset]::MinValue
    Assert-True ([DateTimeOffset]::TryParse([string]$saved.utc, [ref]$parsedUtc) -and
        $parsedUtc -gt [DateTimeOffset]::UtcNow.AddMinutes(-5)) 'preflight.json utc must be a recent ISO timestamp.'

    $badState = New-PreflightState
    $badState.Host = 'OTHER-HOST'
    $badState.SettingsCount = 2
    $badState.ForegroundWindow = [long]0
    $badDir = Join-Path $temp.FullName 'bad-artifacts'
    $caught = $null
    try {
        $null = Assert-MiraxHostPreflight -State $badState -ExpectedHost 'MIRAX-HOST' -ArtifactDir $badDir
    } catch {
        $caught = $_
    }
    Assert-True ($null -ne $caught) 'Failed preflight must throw.'
    $expected = Test-MiraxHostPreflightState -State $badState -ExpectedHost 'MIRAX-HOST'
    $expectedMessage = "Host preflight failed: $($expected.Errors -join '; ')"
    Assert-True ($caught.Exception.Message -ceq $expectedMessage) 'Failed preflight must throw with all collected errors.'
    $badPath = Join-Path $badDir 'preflight.json'
    Assert-True (Test-Path -LiteralPath $badPath -PathType Leaf) 'Failed preflight must still write preflight.json.'
    $badSaved = Get-Content -LiteralPath $badPath -Raw | ConvertFrom-Json -DateKind String
    Assert-True ($badSaved.result.Ok -is [bool] -and -not $badSaved.result.Ok -and @($badSaved.result.Errors).Count -eq 3) 'Failed artifact must contain the failed result.'
    Assert-True ($badSaved.state.Host -ceq 'OTHER-HOST' -and $badSaved.state.ForegroundWindow -eq 0) 'Failed artifact must preserve the failed state.'
} finally {
    $temp.Delete($true)
}

$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '../..')).Path
$baseline = Get-MiraxSelectorLabelBaseline
Assert-True ($baseline -is [pscustomobject]) 'Baseline must be a pscustomobject.'
Assert-True ($baseline.HostLocale -ceq 'zh-TW' -and $baseline.PhoneLocalePrefix -ceq 'en-') 'Baseline must record the host locale and phone locale prefix.'
Assert-True (($baseline.WindowClasses -join ',') -ceq 'ControlCenterWindow,Windows.UI.Input.InputSite.WindowClass,ApplicationFrameWindow') 'Baseline window classes must be ordered.'
Assert-True (($baseline.WindowTitles -join ',') -ceq 'WindowsPattern') 'Baseline window titles must be ordered.'
Assert-True (($baseline.AutomationIds -join ',') -ceq 'SystemSettings_Display_ConnectWireless_Button,PageWindow,ListViewDevices,TextConnectedDeviceName,ListViewDisplaySwitch,UIBCEnabledCheckBox') 'Baseline automation IDs must be ordered.'
Assert-True ($baseline.WindowsLabels -is [Collections.Specialized.OrderedDictionary] -and
    (@($baseline.WindowsLabels.Keys) -join ',') -ceq 'CastPage,ConnectedPrefix,Extend,Clone,Disconnect' -and
    $baseline.WindowsLabels.CastPage -ceq '投射' -and $baseline.WindowsLabels.ConnectedPrefix -ceq '已連線到 ' -and
    $baseline.WindowsLabels.Extend -ceq '延伸' -and $baseline.WindowsLabels.Clone -ceq '同步顯示' -and
    $baseline.WindowsLabels.Disconnect -ceq '中斷連線') 'Baseline Windows labels must be the ordered zh-TW labels.'
Assert-True ($baseline.PhoneLabels -is [Collections.Specialized.OrderedDictionary] -and
    (@($baseline.PhoneLabels.Keys) -join ',') -ceq 'START,STOP,END,ASK,HANDLE,SETTINGS,DEBUG,CLOSE,WAITING,MATTER_WAITING,INVITE' -and
    $baseline.PhoneLabels.START -ceq 'Broadcast off. Activate to start broadcast.' -and
    $baseline.PhoneLabels.STOP -ceq 'Broadcast on. Activate to stop broadcast.' -and
    $baseline.PhoneLabels.END -ceq 'End connection' -and
    $baseline.PhoneLabels.ASK -ceq 'End this Miracast connection?' -and
    $baseline.PhoneLabels.HANDLE -ceq 'Open projection controls' -and
    $baseline.PhoneLabels.SETTINGS -ceq 'Other settings' -and
    $baseline.PhoneLabels.DEBUG -ceq 'Show debug info' -and
    $baseline.PhoneLabels.CLOSE -ceq 'Close control panel' -and
    $baseline.PhoneLabels.WAITING -ceq 'Preparing gesture protection…' -and
    $baseline.PhoneLabels.MATTER_WAITING -ceq 'Matter status: Waiting for Connection' -and
    $baseline.PhoneLabels.INVITE -ceq 'Windows · Press Win + K') 'Baseline phone labels must match sink_ui.py exactly.'

$baselineResult = Test-MiraxSelectorLabelBaseline -Root $repoRoot
Assert-True ($baselineResult -is [pscustomobject] -and $baselineResult.Ok -is [bool] -and $baselineResult.Ok) 'Actual repository baseline must pass.'
Assert-True ($baselineResult.Errors -is [string[]] -and $baselineResult.Errors.Count -eq 0) 'Actual repository baseline must have no errors.'
Assert-True ($baselineResult.Baseline.HostLocale -ceq 'zh-TW') 'Baseline check must return the effective baseline.'
$withRoot = Test-MiraxHostPreflightState -State $good -ExpectedHost 'MIRAX-HOST' -Root $repoRoot
Assert-True ($withRoot.Ok -is [bool] -and $withRoot.Ok -and $withRoot.Errors.Count -eq 0) 'Good host state with repository baseline root must pass.'

$baselineTemp = [IO.Directory]::CreateTempSubdirectory('mirax-host-baseline-')
try {
    $sourceNames = 'WindowsCast.ps1', 'ConnectedCast.ps1', 'Retained.ps1', 'sink_ui.py'
    function New-BaselineFixture([string]$Name) {
        $root = Join-Path $baselineTemp.FullName $Name
        $dir = Join-Path $root 'tools/windows-e2e'
        $null = [IO.Directory]::CreateDirectory($dir)
        foreach ($sourceName in $sourceNames) {
            Copy-Item -LiteralPath (Join-Path $PSScriptRoot $sourceName) -Destination (Join-Path $dir $sourceName)
        }
        return $root
    }

    $driftCases = @(
        @{
            Name = 'id-drift'; File = 'WindowsCast.ps1'
            Old = "'SystemSettings_Display_ConnectWireless_Button'"; New = "'ChangedConnectId'"
            Error = 'Selector/label baseline drift: tools/windows-e2e/WindowsCast.ps1 lacks SystemSettings_Display_ConnectWireless_Button.'
        },
        @{
            Name = 'label-drift'; File = 'ConnectedCast.ps1'
            Old = '延伸'; New = '擴展'
            Error = 'Selector/label baseline drift: tools/windows-e2e/ConnectedCast.ps1 lacks 延伸.'
        },
        @{
            Name = 'phone-drift'; File = 'sink_ui.py'
            Old = "END: Final[str] = 'End connection'"; New = "END: Final[str] = 'End connection drift'"
            Error = "Selector/label baseline drift: tools/windows-e2e/sink_ui.py lacks END: Final[str] = 'End connection'."
        }
    )
    foreach ($driftCase in $driftCases) {
        $fixtureRoot = New-BaselineFixture $driftCase.Name
        $fixtureFile = Join-Path (Join-Path $fixtureRoot 'tools/windows-e2e') $driftCase.File
        $original = [IO.File]::ReadAllText($fixtureFile)
        Assert-True ($original.Contains($driftCase.Old)) "Fixture must contain the original token: $($driftCase.Name)."
        [IO.File]::WriteAllText($fixtureFile, $original.Replace($driftCase.Old, $driftCase.New), [Text.UTF8Encoding]::new($false))
        $drift = Test-MiraxSelectorLabelBaseline -Root $fixtureRoot
        Assert-True ($drift.Ok -is [bool] -and -not $drift.Ok) "Drift must fail the baseline: $($driftCase.Name)."
        Assert-True ($drift.Errors -is [string[]] -and $drift.Errors.Count -eq 1) "Drift must report one stable error: $($driftCase.Name)."
        Assert-True ($drift.Errors[0] -ceq $driftCase.Error) "Unexpected drift error for $($driftCase.Name): $($drift.Errors[0])"
        $driftState = Test-MiraxHostPreflightState -State $good -ExpectedHost 'MIRAX-HOST' -Root $fixtureRoot
        Assert-True (-not $driftState.Ok -and $driftState.Errors.Count -eq 1 -and
            $driftState.Errors[0] -ceq $driftCase.Error) "Preflight state must append baseline drift unchanged: $($driftCase.Name)."
    }

    $missingRoot = New-BaselineFixture 'missing-source'
    Remove-Item -LiteralPath (Join-Path $missingRoot 'tools/windows-e2e/Retained.ps1')
    $missingCaught = $null
    try {
        $null = Test-MiraxSelectorLabelBaseline -Root $missingRoot
    } catch {
        $missingCaught = $_
    }
    Assert-True ($null -ne $missingCaught -and
        $missingCaught.Exception.Message -ceq 'Missing baseline source: tools/windows-e2e/Retained.ps1') 'Missing baseline source must throw with its relative path.'

    $absentCaught = $null
    try {
        $null = Test-MiraxSelectorLabelBaseline -Root (Join-Path $baselineTemp.FullName 'absent')
    } catch {
        $absentCaught = $_
    }
    Assert-True ($null -ne $absentCaught) 'Missing baseline root must throw.'

    $assertRoot = New-BaselineFixture 'assert-drift'
    $assertSource = Join-Path $assertRoot 'tools/windows-e2e/WindowsCast.ps1'
    $assertText = [IO.File]::ReadAllText($assertSource)
    [IO.File]::WriteAllText($assertSource, $assertText.Replace("'SystemSettings_Display_ConnectWireless_Button'", "'ChangedConnectId'"), [Text.UTF8Encoding]::new($false))
    $driftArtifactDir = Join-Path $baselineTemp.FullName 'assert-drift-artifacts'
    $driftCaught = $null
    try {
        $null = Assert-MiraxHostPreflight -State $good -ExpectedHost 'MIRAX-HOST' -ArtifactDir $driftArtifactDir -Root $assertRoot
    } catch {
        $driftCaught = $_
    }
    $expectedDrift = 'Selector/label baseline drift: tools/windows-e2e/WindowsCast.ps1 lacks SystemSettings_Display_ConnectWireless_Button.'
    Assert-True ($null -ne $driftCaught) 'Baseline drift must fail preflight assertion.'
    Assert-True ($driftCaught.Exception.Message -ceq "Host preflight failed: $expectedDrift") 'Failed baseline must use the stable preflight failure message.'
    $driftArtifactPath = Join-Path $driftArtifactDir 'preflight.json'
    Assert-True (Test-Path -LiteralPath $driftArtifactPath -PathType Leaf) 'Failed baseline assertion must still write preflight.json.'
    $driftSaved = Get-Content -LiteralPath $driftArtifactPath -Raw | ConvertFrom-Json -DateKind String
    Assert-True ((@($driftSaved.PSObject.Properties.Name) -join ',') -ceq 'utc,state,result') 'Failed baseline artifact top-level properties must stay utc, state and result.'
    Assert-True ($driftSaved.result.Ok -is [bool] -and -not $driftSaved.result.Ok) 'Failed baseline artifact must record a failed result.'
    Assert-True (@($driftSaved.result.Errors).Count -eq 1 -and $driftSaved.result.Errors[0] -ceq $expectedDrift) 'Failed baseline artifact must capture the drift error.'
    Assert-True ($driftSaved.result.baseline.HostLocale -ceq 'zh-TW' -and
        $driftSaved.result.baseline.PhoneLocalePrefix -ceq 'en-') 'Failed baseline artifact must include the baseline object when Root is supplied.'

    $rootArtifactDir = Join-Path $baselineTemp.FullName 'root-artifacts'
    $rootAsserted = Assert-MiraxHostPreflight -State $good -ExpectedHost 'MIRAX-HOST' -ArtifactDir $rootArtifactDir -Root $repoRoot
    Assert-True ($rootAsserted.Ok -is [bool] -and $rootAsserted.Ok -and $rootAsserted.Errors.Count -eq 0 -and
        $rootAsserted.baseline -is [pscustomobject] -and $rootAsserted.baseline.HostLocale -ceq 'zh-TW') 'Assert with a clean Root must return the result with baseline.'
    $rootSaved = Get-Content -LiteralPath (Join-Path $rootArtifactDir 'preflight.json') -Raw | ConvertFrom-Json -DateKind String
    Assert-True ((@($rootSaved.PSObject.Properties.Name) -join ',') -ceq 'utc,state,result') 'Root artifact top-level properties must stay utc, state and result.'
    Assert-True ($rootSaved.result.Ok -is [bool] -and $rootSaved.result.Ok -and
        $rootSaved.result.baseline.HostLocale -ceq 'zh-TW') 'Root artifact must record the clean result and baseline.'
} finally {
    $baselineTemp.Delete($true)
}

"Host preflight: $script:checks checks passed"
