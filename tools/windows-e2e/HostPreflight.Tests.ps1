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

"Host preflight: $script:checks checks passed"
