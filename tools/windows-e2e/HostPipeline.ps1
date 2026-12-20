# Offline-testable device pipeline steps for the single unattended host E2E entry.

function Invoke-MiraxAdb {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][string[]]$Arguments,
        [scriptblock]$Adb = $null
    )
    if ($null -ne $Adb) {
        $result = & $Adb $Serial $Arguments
        if ($null -eq $result) { throw 'ADB runner returned no result.' }
        $output = if ($null -eq $result.Output) { [string[]]@() } else { [string[]]@($result.Output) }
        return [pscustomobject]@{
            ExitCode = [int]$result.ExitCode
            Output = $output
        }
    }
    $ErrorActionPreference = 'Stop'
    $PSNativeCommandUseErrorActionPreference = $false
    $lines = [Collections.Generic.List[string]]::new()
    & adb -s $Serial @Arguments 2>&1 | ForEach-Object { $lines.Add([string]$_) }
    $exitCode = $LASTEXITCODE
    return [pscustomobject]@{
        ExitCode = [int]$exitCode
        Output = [string[]]$lines.ToArray()
    }
}

function Test-MiraxAdbSuccess {
    param([AllowNull()]$Result)
    if ($null -eq $Result) { return $false }
    foreach ($line in @($Result.Output)) {
        if ($null -eq $line) { continue }
        foreach ($part in ([string]$line -split '\r?\n')) {
            if ($part.Trim() -ceq 'Success') { return $true }
        }
    }
    return $false
}

function Invoke-MiraxCheckedAdb {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][string[]]$Arguments,
        [Parameter(Mandatory)][string]$Action,
        [scriptblock]$Adb = $null
    )
    $result = Invoke-MiraxAdb -Serial $Serial -Arguments $Arguments -Adb $Adb
    if ($result.ExitCode -ne 0) {
        throw "Failed to $Action (exit $($result.ExitCode)): $($result.Output -join '; ')"
    }
    return $result
}

function Resolve-MiraxPhoneLocale {
    param([AllowNull()][string]$Text)
    if ($null -ne $Text) {
        foreach ($line in ($Text -split '\r?\n')) {
            $trimmed = $line.Trim()
            if ($trimmed.Length -eq 0 -or $trimmed -ceq 'null') { continue }
            if ($trimmed -cmatch '\Aen(?:-[A-Za-z0-9]+)?\z') { return $trimmed }
            throw 'Unexpected phone locale'
        }
    }
    throw 'Unexpected phone locale'
}

function Get-MiraxPhonePreflightState {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [scriptblock]$Adb = $null
    )
    $result = Invoke-MiraxAdb -Serial $Serial -Arguments @('shell', 'getprop persist.sys.locale; getprop ro.product.locale') -Adb $Adb
    if ($result.ExitCode -ne 0) {
        throw "Failed to read phone locale (exit $($result.ExitCode)): $($result.Output -join '; ')"
    }
    $locale = Resolve-MiraxPhoneLocale -Text ($result.Output -join "`n")
    return [pscustomobject][ordered]@{
        Serial = $Serial
        Locale = $locale
        ExpectedPrefix = 'en-'
        Utc = [DateTimeOffset]::UtcNow.ToString('o')
    }
}

function Assert-MiraxPhonePreflight {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][string]$ArtifactDir,
        [scriptblock]$Adb = $null
    )
    $utc = [DateTimeOffset]::UtcNow.ToString('o')
    try {
        $state = Get-MiraxPhonePreflightState -Serial $Serial -Adb $Adb
        $null = New-Item -ItemType Directory -Path $ArtifactDir -Force
        [ordered]@{
            utc = $utc
            state = $state
            ok = $true
        } | ConvertTo-Json -Depth 4 | Set-Content -LiteralPath "$ArtifactDir/phone-preflight.json" -Encoding utf8
        return $state
    } catch {
        $message = $_.Exception.Message
        try {
            $null = New-Item -ItemType Directory -Path $ArtifactDir -Force
            [ordered]@{
                utc = $utc
                state = $null
                ok = $false
                error = $message
            } | ConvertTo-Json -Depth 4 | Set-Content -LiteralPath "$ArtifactDir/phone-preflight.json" -Encoding utf8
        } catch {
            Write-Warning "Failed to write phone-preflight.json: $($_.Exception.Message)"
        }
        throw "Phone preflight failed: $message"
    }
}

function ConvertFrom-MiraxPidText {
    param([AllowNull()][string]$Text)
    if ([string]::IsNullOrWhiteSpace($Text)) { throw 'Expected exactly one receiver PID' }
    $tokens = @($Text.Trim() -split '\s+')
    if ($tokens.Count -ne 1 -or $tokens[0] -cnotmatch '\A[1-9][0-9]{0,9}\z') {
        throw 'Expected exactly one receiver PID'
    }
    $value = [long]$tokens[0]
    if ($value -gt [int]::MaxValue) { throw 'Expected exactly one receiver PID' }
    return [int]$value
}

function Get-MiraxSeedProfile {
    param(
        [Parameter(Mandatory)][string]$Root,
        [switch]$CustomMode
    )
    if ([string]::IsNullOrWhiteSpace($Root)) { throw 'Candidate root is required.' }
    $name = if ($CustomMode) { 'custom.xml' } else { 'standard.xml' }
    $relative = "tools/windows-e2e/$name"
    $path = Join-Path -Path $Root -ChildPath $relative
    if (-not (Test-Path -LiteralPath $path -PathType Leaf)) {
        throw "Missing seed profile: $relative"
    }
    $full = (Resolve-Path -LiteralPath $path).Path
    $sha256 = (Get-FileHash -LiteralPath $full -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($sha256 -cnotmatch '\A[0-9a-f]{64}\z') { throw "Invalid seed profile hash: $relative" }
    return [pscustomobject]@{
        Path = $full
        Relative = $relative
        Sha256 = $sha256
    }
}

function Assert-MiraxRemoteSha256 {
    param(
        [AllowNull()][string]$Text,
        [AllowNull()][string]$ExpectedSha256,
        [AllowNull()][string]$RelativePath
    )
    if ([string]::IsNullOrEmpty($ExpectedSha256) -or $ExpectedSha256 -cnotmatch '\A[0-9a-f]{64}\z' -or
        [string]::IsNullOrEmpty($RelativePath)) {
        throw 'Remote SHA-256 mismatch'
    }
    $last = $null
    if ($null -ne $Text) {
        foreach ($line in ($Text -split '\r?\n')) {
            $trimmed = $line.Trim()
            if ($trimmed.Length -gt 0) { $last = $trimmed }
        }
    }
    if ($null -eq $last -or $last -cne "$ExpectedSha256  $RelativePath") {
        throw 'Remote SHA-256 mismatch'
    }
    return $true
}

function Get-MiraxInstalledPackageNames {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [scriptblock]$Adb = $null
    )
    $result = Invoke-MiraxAdb -Serial $Serial -Arguments @('shell','pm','list','packages','me.trinitrix.mirax') -Adb $Adb
    if ($result.ExitCode -ne 0) {
        throw "Failed to list Mirax packages (exit $($result.ExitCode)): $($result.Output -join '; ')"
    }
    $names = [Collections.Generic.List[string]]::new()
    foreach ($line in $result.Output) {
        if ($null -eq $line) { continue }
        foreach ($part in ([string]$line -split '\r?\n')) {
            $trimmed = $part.Trim()
            if ($trimmed.Length -eq 0) { continue }
            if ($trimmed -cnotmatch '\Apackage:(\S+)\z') {
                throw "Unexpected package list output: $trimmed"
            }
            $names.Add($Matches[1])
        }
    }
    return $names.ToArray()
}

function Get-MiraxExactPackagesPresent {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [scriptblock]$Adb = $null
    )
    $installed = @(Get-MiraxInstalledPackageNames -Serial $Serial -Adb $Adb)
    $present = [Collections.Generic.List[string]]::new()
    foreach ($package in 'me.trinitrix.mirax','me.trinitrix.mirax.test') {
        if ($installed -ccontains $package) { $present.Add($package) }
    }
    return $present.ToArray()
}

function Invoke-MiraxTargetUninstall {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [scriptblock]$Adb = $null
    )
    $removed = [Collections.Generic.List[string]]::new()
    foreach ($package in @(Get-MiraxExactPackagesPresent -Serial $Serial -Adb $Adb)) {
        $result = Invoke-MiraxAdb -Serial $Serial -Arguments @('uninstall', $package) -Adb $Adb
        if ($result.ExitCode -ne 0 -or -not (Test-MiraxAdbSuccess $result)) {
            throw "Failed to uninstall ${package} (exit $($result.ExitCode)): $($result.Output -join '; ')"
        }
        $removed.Add($package)
    }
    $remaining = @(Get-MiraxExactPackagesPresent -Serial $Serial -Adb $Adb)
    if ($remaining.Count -gt 0) {
        throw "Mirax packages still installed: $($remaining -join ', ')"
    }
    return $removed.ToArray()
}

function Uninstall-MiraxPackages {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [scriptblock]$Adb = $null
    )
    Invoke-MiraxTargetUninstall -Serial $Serial -Adb $Adb
}

function Ensure-MiraxCandidateInstalled {
    param(
        [Parameter(Mandatory)][string]$Root,
        [Parameter(Mandatory)][string]$Serial,
        [scriptblock]$Adb = $null
    )
    if ([string]::IsNullOrWhiteSpace($Root) -or $Root -match '\p{Cc}') { throw 'Invalid candidate root.' }
    if ([string]::IsNullOrWhiteSpace($Serial) -or $Serial -cnotmatch '\A[A-Za-z0-9]+\z') {
        throw 'Invalid device serial.'
    }
    $rootItem = Get-Item -LiteralPath $Root -ErrorAction SilentlyContinue
    if ($rootItem -isnot [IO.DirectoryInfo]) { throw 'Candidate root is not a directory.' }
    $Root = [IO.Path]::TrimEndingDirectorySeparator($rootItem.FullName)
    $appRelative = 'app/build/outputs/apk/debug/app-debug.apk'
    $testRelative = 'app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk'
    $appApk = "$Root/$appRelative"
    $testApk = "$Root/$testRelative"
    if (-not (Test-Path -LiteralPath $appApk -PathType Leaf)) { throw "Missing app APK: $appRelative" }
    if (-not (Test-Path -LiteralPath $testApk -PathType Leaf)) { throw "Missing test APK: $testRelative" }
    $uninstalled = @(Invoke-MiraxTargetUninstall -Serial $Serial -Adb $Adb)
    $appResult = Invoke-MiraxAdb -Serial $Serial -Arguments @('install','-r',$appApk) -Adb $Adb
    if ($appResult.ExitCode -ne 0 -or -not (Test-MiraxAdbSuccess $appResult)) {
        throw "Failed to install app APK (exit $($appResult.ExitCode)): $($appResult.Output -join '; ')"
    }
    $testResult = Invoke-MiraxAdb -Serial $Serial -Arguments @('install','-r',$testApk) -Adb $Adb
    if ($testResult.ExitCode -ne 0 -or -not (Test-MiraxAdbSuccess $testResult)) {
        throw "Failed to install test APK (exit $($testResult.ExitCode)): $($testResult.Output -join '; ')"
    }
    # Clear any auto-restored legacy data (observed on Fold 5) before seeding the clean baseline.
    $clearResult = Invoke-MiraxAdb -Serial $Serial -Arguments @('shell','pm','clear','me.trinitrix.mirax') -Adb $Adb
    if ($clearResult.ExitCode -ne 0 -or -not (Test-MiraxAdbSuccess $clearResult)) {
        throw "Failed to clear installed app data (exit $($clearResult.ExitCode)): $($clearResult.Output -join '; ')"
    }
    return [pscustomobject][ordered]@{
        AppApk = $appApk
        TestApk = $testApk
        Uninstalled = [string[]]$uninstalled
    }
}

function Set-MiraxCandidatePrefs {
    param(
        [Parameter(Mandatory)][string]$Root,
        [Parameter(Mandatory)][string]$Serial,
        [switch]$CustomMode,
        [scriptblock]$Adb = $null
    )
    $profile = Get-MiraxSeedProfile -Root $Root -CustomMode:$CustomMode
    $encoded = [Convert]::ToBase64String([IO.File]::ReadAllBytes($profile.Path))
    # Keep the exact seed XML bytes, verify empty history and confirm the remote hash in one shell command.
    $command = "run-as me.trinitrix.mirax sh -c 'umask 077; mkdir -p shared_prefs; echo $encoded | base64 -d > shared_prefs/mirax_session.xml; test ! -e files/datastore/connection_history.preferences_pb; sha256sum shared_prefs/mirax_session.xml'"
    $result = Invoke-MiraxAdb -Serial $Serial -Arguments @('shell', $command) -Adb $Adb
    if ($result.ExitCode -ne 0) {
        throw "Failed to seed candidate preferences (exit $($result.ExitCode)): $($result.Output -join '; ')"
    }
    $null = Assert-MiraxRemoteSha256 -Text ($result.Output -join "`n") -ExpectedSha256 $profile.Sha256 -RelativePath 'shared_prefs/mirax_session.xml'
    return $profile
}

function Get-MiraxReceiverPid {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [scriptblock]$Adb = $null
    )
    $result = Invoke-MiraxAdb -Serial $Serial -Arguments @('shell','pidof','me.trinitrix.mirax') -Adb $Adb
    if ($result.ExitCode -ne 0) { return $null }
    $text = ((@($result.Output) | ForEach-Object { [string]$_ }) -join ' ').Trim()
    if ($text.Length -eq 0) { return $null }
    return ConvertFrom-MiraxPidText -Text $text
}

function Assert-MiraxReceiverPid {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][int]$ExpectedPid,
        [scriptblock]$Adb = $null
    )
    $pidValue = Get-MiraxReceiverPid -Serial $Serial -Adb $Adb
    if ($null -eq $pidValue -or $pidValue -ne $ExpectedPid) {
        throw 'Receiver PID mismatch'
    }
    return $true
}

function Wait-MiraxReceiverForeground {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [scriptblock]$Adb = $null,
        [int]$TimeoutSeconds = 20,
        [scriptblock]$Sleep = $null
    )
    if ($null -eq $Sleep) { $Sleep = { Start-Sleep -Milliseconds 100 } }
    $watch = [Diagnostics.Stopwatch]::StartNew()
    while ($true) {
        $focus = Invoke-MiraxAdb -Serial $Serial -Arguments @('shell', 'dumpsys window displays | grep mCurrentFocus=Window') -Adb $Adb
        $matched = 0
        if ($focus.ExitCode -eq 0) {
            foreach ($line in @($focus.Output)) {
                if ($null -eq $line) { continue }
                foreach ($part in ([string]$line -split '\r?\n')) {
                    if ($part.Trim() -cmatch 'mCurrentFocus=Window\{[^\r\n]+ u0 me\.trinitrix\.mirax/(?:me\.trinitrix\.mirax)?(?:\.ui\.home)?\.MainActivity\}') {
                        $matched++
                    }
                }
            }
        }
        if ($matched -eq 1) { return $true }
        if ($watch.Elapsed.TotalSeconds -ge $TimeoutSeconds) {
            throw "Receiver did not show MainActivity within $TimeoutSeconds seconds."
        }
        & $Sleep
    }
}

function Start-MiraxReceiver {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(Mandatory)][string]$RunDir,
        [scriptblock]$Adb = $null,
        [int]$TimeoutSeconds = 20,
        [scriptblock]$Sleep = $null
    )
    if ($null -eq $Sleep) { $Sleep = { Start-Sleep -Milliseconds 100 } }
    $observed = Invoke-MiraxAdb -Serial $Serial -Arguments @('get-serialno') -Adb $Adb
    $serialLines = @($observed.Output | ForEach-Object { ([string]$_ -split '\r?\n') } |
        ForEach-Object { $_.Trim() } | Where-Object { $_.Length -gt 0 })
    if ($observed.ExitCode -ne 0 -or $serialLines.Count -ne 1 -or $serialLines[0] -cne $Serial) {
        throw 'Unexpected device serial.'
    }
    $null = Invoke-MiraxCheckedAdb -Serial $Serial -Arguments @('shell','input','keyevent','KEYCODE_WAKEUP') -Action 'wake receiver display' -Adb $Adb
    $null = Invoke-MiraxCheckedAdb -Serial $Serial -Arguments @('shell','wm','dismiss-keyguard') -Action 'dismiss keyguard' -Adb $Adb
    $null = Invoke-MiraxCheckedAdb -Serial $Serial -Arguments @('shell','input','keyevent','KEYCODE_HOME') -Action 'return to home' -Adb $Adb
    $null = Invoke-MiraxCheckedAdb -Serial $Serial -Arguments @('shell','am','start','-n','me.trinitrix.mirax/.ui.home.MainActivity') -Action 'launch receiver' -Adb $Adb
    $watch = [Diagnostics.Stopwatch]::StartNew()
    $pidValue = $null
    while ($true) {
        $pidValue = Get-MiraxReceiverPid -Serial $Serial -Adb $Adb
        if ($null -ne $pidValue) { break }
        if ($watch.Elapsed.TotalSeconds -ge $TimeoutSeconds) {
            throw "Receiver did not start within $TimeoutSeconds seconds."
        }
        & $Sleep
    }
    $null = Wait-MiraxReceiverForeground -Serial $Serial -Adb $Adb -TimeoutSeconds $TimeoutSeconds -Sleep $Sleep
    $null = Assert-MiraxReceiverPid -Serial $Serial -ExpectedPid $pidValue -Adb $Adb
    return [pscustomobject][ordered]@{
        Pid = [int]$pidValue
        Serial = $Serial
        StartedUtc = [DateTimeOffset]::UtcNow.ToString('o')
    }
}

function Stop-MiraxReceiver {
    param(
        [Parameter(Mandatory)][string]$Serial,
        [scriptblock]$Adb = $null,
        [int]$TimeoutSeconds = 5,
        [scriptblock]$Sleep = $null
    )
    if ($null -eq $Sleep) { $Sleep = { Start-Sleep -Milliseconds 100 } }
    $null = Invoke-MiraxCheckedAdb -Serial $Serial -Arguments @('shell','am','force-stop','me.trinitrix.mirax') -Action 'stop receiver' -Adb $Adb
    $watch = [Diagnostics.Stopwatch]::StartNew()
    while ($true) {
        $pidValue = Get-MiraxReceiverPid -Serial $Serial -Adb $Adb
        if ($null -eq $pidValue) { break }
        if ($watch.Elapsed.TotalSeconds -ge $TimeoutSeconds) {
            throw "Receiver did not stop within $TimeoutSeconds seconds."
        }
        & $Sleep
    }
    $watch.Stop()
    return
}
