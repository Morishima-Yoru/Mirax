# Offline host pipeline controls. Uses temp fixtures and mock ADB scriptblocks only.
Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$PSStyle.OutputRendering = 'PlainText'
. "$PSScriptRoot/HostPipeline.ps1"

$script:checks = 0
function Assert-True([bool]$Condition, [string]$Message) {
    if (-not $Condition) { throw $Message }
    $script:checks++
}

function Assert-Rejected([scriptblock]$Action, [string]$Message, [string]$Pattern = '') {
    $caught = $null
    try { & $Action } catch { $caught = $_ }
    Assert-True ($null -ne $caught) "Must reject: $Message"
    if ($Pattern) {
        Assert-True ($caught.Exception.Message -cmatch $Pattern) "Unexpected rejection for ${Message}: $($caught.Exception.Message)"
    }
}

# PID parsing rejects everything except one positive Int32 token.
Assert-True ((ConvertFrom-MiraxPidText '4321') -is [int] -and (ConvertFrom-MiraxPidText '4321') -eq 4321) 'Exact PID must parse as Int32.'
Assert-True ((ConvertFrom-MiraxPidText "  4321  `r`n") -eq 4321) 'Whitespace around PID must parse.'
Assert-True ((ConvertFrom-MiraxPidText "`t4321`n") -eq 4321) 'Tabs and newline around PID must parse.'
Assert-True ((ConvertFrom-MiraxPidText ([string][int]::MaxValue)) -eq [int]::MaxValue) 'Int32.MaxValue PID must parse.'
foreach ($bad in @('', '   ', "`r`n", '4321 4322', "4321`n4322", '0', '0123', '-1', '-4321', 'abc', '12a', '2147483648', '9999999999', '1.5', '+123')) {
    Assert-Rejected { ConvertFrom-MiraxPidText $bad } "Bad PID '$bad'" '^Expected exactly one receiver PID$'
}
$nullPid = $null
Assert-Rejected { ConvertFrom-MiraxPidText $nullPid } 'Null PID' '^Expected exactly one receiver PID$'

$temp = [IO.Directory]::CreateTempSubdirectory('mirax-host-pipeline-')
try {
    $root = $temp.FullName
    $rootTrim = [IO.Path]::TrimEndingDirectorySeparator($root)
    $seedDir = Join-Path $root 'tools/windows-e2e'
    $appDir = Join-Path $root 'app/build/outputs/apk/debug'
    $testDir = Join-Path $root 'app/build/outputs/apk/androidTest/debug'
    $null = New-Item -ItemType Directory -Path $seedDir -Force
    $null = New-Item -ItemType Directory -Path $appDir -Force
    $null = New-Item -ItemType Directory -Path $testDir -Force
    $standardPath = Join-Path $seedDir 'standard.xml'
    $customPath = Join-Path $seedDir 'custom.xml'
    $standardText = "<map>`n    <string name=`"preferred_mode`">1280x720@30</string>`n</map>`n"
    $customText = "<map>`n    <string name=`"preferred_mode`">1536x960@30</string>`n</map>`n"
    Set-Content -LiteralPath $standardPath -Value $standardText -NoNewline -Encoding utf8
    Set-Content -LiteralPath $customPath -Value $customText -NoNewline -Encoding utf8
    $appBytes = [byte[]](1..32)
    $testBytes = [byte[]](33..64)
    $appPath = Join-Path $appDir 'app-debug.apk'
    $testPath = Join-Path $testDir 'app-debug-androidTest.apk'
    [IO.File]::WriteAllBytes($appPath, $appBytes)
    [IO.File]::WriteAllBytes($testPath, $testBytes)
    $appFull = "$rootTrim/app/build/outputs/apk/debug/app-debug.apk"
    $testFull = "$rootTrim/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"

    # Seed profiles resolve the right file and hash.
    $standardHash = (Get-FileHash -LiteralPath $standardPath -Algorithm SHA256).Hash.ToLowerInvariant()
    $customHash = (Get-FileHash -LiteralPath $customPath -Algorithm SHA256).Hash.ToLowerInvariant()
    $standardProfile = Get-MiraxSeedProfile -Root $root
    Assert-True ($standardProfile -is [pscustomobject]) 'Seed profile must be a pscustomobject.'
    Assert-True ((@($standardProfile.PSObject.Properties.Name) -join ',') -ceq 'Path,Relative,Sha256') 'Seed profile shape.'
    Assert-True ($standardProfile.Path -ceq (Resolve-Path -LiteralPath $standardPath).Path) 'Standard profile path.'
    Assert-True ($standardProfile.Relative -ceq 'tools/windows-e2e/standard.xml') 'Standard profile relative path.'
    Assert-True ($standardProfile.Sha256 -ceq $standardHash -and $standardProfile.Sha256 -cmatch '\A[0-9a-f]{64}\z') 'Standard profile hash.'
    $customProfile = Get-MiraxSeedProfile -Root $root -CustomMode
    Assert-True ($customProfile.Path -ceq (Resolve-Path -LiteralPath $customPath).Path) 'Custom profile path.'
    Assert-True ($customProfile.Relative -ceq 'tools/windows-e2e/custom.xml') 'Custom profile relative path.'
    Assert-True ($customProfile.Sha256 -ceq $customHash -and $customProfile.Sha256 -cne $standardHash) 'Custom profile hash.'
    $emptyRoot = Join-Path $root 'empty-root'
    $null = New-Item -ItemType Directory -Path $emptyRoot
    Assert-Rejected { Get-MiraxSeedProfile -Root $emptyRoot } 'Missing standard profile' '^Missing seed profile'
    Assert-Rejected { Get-MiraxSeedProfile -Root $emptyRoot -CustomMode } 'Missing custom profile' '^Missing seed profile'
    Assert-Rejected { Get-MiraxSeedProfile -Root (Join-Path $root 'absent') } 'Missing root' '^Missing seed profile'

    # Remote hash assertion handles CRLF and trims, and rejects changed lines.
    $hash = 'a' * 64
    $relative = 'shared_prefs/mirax_session.xml'
    $line = "$hash  $relative"
    Assert-True ((Assert-MiraxRemoteSha256 -Text $line -ExpectedSha256 $hash -RelativePath $relative) -eq $true) 'Exact remote hash line.'
    Assert-True ((Assert-MiraxRemoteSha256 -Text "$line`r`n" -ExpectedSha256 $hash -RelativePath $relative) -eq $true) 'CRLF remote hash line.'
    Assert-True ((Assert-MiraxRemoteSha256 -Text "`r`n  $line  `r`n" -ExpectedSha256 $hash -RelativePath $relative) -eq $true) 'Padded remote hash line.'
    Assert-Rejected { Assert-MiraxRemoteSha256 -Text (($hash.Substring(1) + 'b') + "  $relative") -ExpectedSha256 $hash -RelativePath $relative } 'Wrong remote hash' '^Remote SHA-256 mismatch$'
    Assert-Rejected { Assert-MiraxRemoteSha256 -Text "$hash  other.xml" -ExpectedSha256 $hash -RelativePath $relative } 'Wrong remote path' '^Remote SHA-256 mismatch$'
    Assert-Rejected { Assert-MiraxRemoteSha256 -Text '' -ExpectedSha256 $hash -RelativePath $relative } 'Missing remote hash' '^Remote SHA-256 mismatch$'
    Assert-Rejected { Assert-MiraxRemoteSha256 -Text 'noise only' -ExpectedSha256 $hash -RelativePath $relative } 'Noise instead of remote hash' '^Remote SHA-256 mismatch$'
    Assert-Rejected { Assert-MiraxRemoteSha256 -Text $line -ExpectedSha256 ($hash.ToUpperInvariant()) -RelativePath $relative } 'Uppercase expected hash' '^Remote SHA-256 mismatch$'

    # Shared package state mock for Ensure and Uninstall.
    $script:fakePackages = [Collections.Generic.List[string]]::new()
    $script:fakeLog = [Collections.Generic.List[string]]::new()
    $script:fakeInstallError = $null
    $script:fakeUninstallError = $null
    $script:fakeClearError = $null
    $packageAdb = {
        param([string]$Serial, [string[]]$Arguments)
        $script:fakeLog.Add("$Serial|$($Arguments -join ' ')")
        if ($Arguments.Count -ge 5 -and $Arguments[0] -ceq 'shell' -and $Arguments[1] -ceq 'pm' -and
            $Arguments[2] -ceq 'list' -and $Arguments[3] -ceq 'packages' -and $Arguments[4] -ceq 'me.trinitrix.mirax') {
            [string[]]$rows = @($script:fakePackages | Where-Object { $_ -clike 'me.trinitrix.mirax*' } |
                ForEach-Object { "package:$_" })
            return [pscustomobject]@{ ExitCode = 0; Output = $rows }
        }
        if ($Arguments.Count -eq 2 -and $Arguments[0] -ceq 'uninstall') {
            $pkg = $Arguments[1]
            if ($null -ne $script:fakeUninstallError -and $script:fakeUninstallError.Package -ceq $pkg) {
                if (-not $script:fakeUninstallError.Keep) {
                    $idx = $script:fakePackages.IndexOf($pkg)
                    if ($idx -ge 0) { $script:fakePackages.RemoveAt($idx) }
                }
                return [pscustomobject]@{
                    ExitCode = [int]$script:fakeUninstallError.ExitCode
                    Output = [string[]]@($script:fakeUninstallError.Output)
                }
            }
            $idx = $script:fakePackages.IndexOf($pkg)
            if ($idx -ge 0) { $script:fakePackages.RemoveAt($idx) }
            return [pscustomobject]@{ ExitCode = 0; Output = [string[]]@('Success') }
        }
        if ($Arguments.Count -eq 4 -and $Arguments[0] -ceq 'shell' -and $Arguments[1] -ceq 'pm' -and
            $Arguments[2] -ceq 'clear' -and $Arguments[3] -ceq 'me.trinitrix.mirax') {
            if ($null -ne $script:fakeClearError) {
                return [pscustomobject]@{
                    ExitCode = [int]$script:fakeClearError.ExitCode
                    Output = [string[]]@($script:fakeClearError.Output)
                }
            }
            return [pscustomobject]@{ ExitCode = 0; Output = [string[]]@('Success') }
        }
        if ($Arguments.Count -eq 3 -and $Arguments[0] -ceq 'install' -and $Arguments[1] -ceq '-r') {
            $apk = $Arguments[2]
            if ($null -ne $script:fakeInstallError -and $apk -clike $script:fakeInstallError.Match) {
                return [pscustomobject]@{
                    ExitCode = [int]$script:fakeInstallError.ExitCode
                    Output = [string[]]@($script:fakeInstallError.Output)
                }
            }
            if ($apk -clike '*/app-debug.apk') { $script:fakePackages.Add('me.trinitrix.mirax') }
            elseif ($apk -clike '*/app-debug-androidTest.apk') { $script:fakePackages.Add('me.trinitrix.mirax.test') }
            else { throw "Unexpected APK path: $apk" }
            return [pscustomobject]@{ ExitCode = 0; Output = [string[]]@('Performing Streamed Install', 'Success') }
        }
        throw "Unexpected adb call: $($Arguments -join ' ')"
    }
    function Reset-FakePackages([string[]]$Names) {
        $script:fakePackages.Clear()
        foreach ($name in $Names) { $script:fakePackages.Add($name) }
        $script:fakeLog.Clear()
        $script:fakeInstallError = $null
        $script:fakeUninstallError = $null
        $script:fakeClearError = $null
    }

    Reset-FakePackages @('me.trinitrix.mirax', 'me.trinitrix.mirax.test', 'me.trinitrix.mirax.standbytrial', 'me.trinitrix.mirax.peerprobe')
    $summary = Ensure-MiraxCandidateInstalled -Root $root -Serial 'SERIAL1' -Adb $packageAdb
    Assert-True ((@($summary.PSObject.Properties.Name) -join ',') -ceq 'AppApk,TestApk,Uninstalled') 'Install summary property order.'
    Assert-True ($summary.AppApk -ceq $appFull -and $summary.TestApk -ceq $testFull) 'Install summary APK paths.'
    Assert-True ($summary.Uninstalled -is [string[]] -and ($summary.Uninstalled -join ',') -ceq 'me.trinitrix.mirax,me.trinitrix.mirax.test') 'Uninstalled exact packages.'
    Assert-True (($script:fakePackages -join ',') -ceq 'me.trinitrix.mirax.standbytrial,me.trinitrix.mirax.peerprobe,me.trinitrix.mirax,me.trinitrix.mirax.test') 'Other prefixed packages must remain installed.'
    $expectedEnsureLog = @(
        'SERIAL1|shell pm list packages me.trinitrix.mirax'
        'SERIAL1|uninstall me.trinitrix.mirax'
        'SERIAL1|uninstall me.trinitrix.mirax.test'
        'SERIAL1|shell pm list packages me.trinitrix.mirax'
        "SERIAL1|install -r $appFull"
        "SERIAL1|install -r $testFull"
        'SERIAL1|shell pm clear me.trinitrix.mirax'
    )
    Assert-True (($script:fakeLog -join "`n") -ceq ($expectedEnsureLog -join "`n")) "Install command order: $($script:fakeLog -join '; ')"

    Reset-FakePackages @()
    $script:fakeInstallError = @{ Match = '*/app-debug.apk'; ExitCode = 0; Output = @('Failure') }
    Assert-Rejected { Ensure-MiraxCandidateInstalled -Root $root -Serial 'SERIAL1' -Adb $packageAdb } 'App install without Success must fail' '^Failed to install app APK'
    Assert-True (@($script:fakeLog | Where-Object { $_ -clike 'SERIAL1|install -r *' }).Count -eq 1) 'Failed app install must not attempt the test APK.'
    Reset-FakePackages @()
    $script:fakeInstallError = @{ Match = '*/app-debug-androidTest.apk'; ExitCode = 1; Output = @('Success') }
    Assert-Rejected { Ensure-MiraxCandidateInstalled -Root $root -Serial 'SERIAL1' -Adb $packageAdb } 'Nonzero test install must fail' '^Failed to install test APK'
    $installLines = @($script:fakeLog | Where-Object { $_ -clike 'SERIAL1|install -r *' })
    Assert-True ($installLines.Count -eq 2 -and $installLines[0] -ceq "SERIAL1|install -r $appFull" -and $installLines[1] -ceq "SERIAL1|install -r $testFull") 'Installs must run app first then test APK.'
    Reset-FakePackages @()
    $script:fakeClearError = @{ ExitCode = 1; Output = @('Success') }
    Assert-Rejected { Ensure-MiraxCandidateInstalled -Root $root -Serial 'SERIAL1' -Adb $packageAdb } 'App data clear failure must fail' '^Failed to clear installed app data'
    Assert-Rejected { Ensure-MiraxCandidateInstalled -Root $root -Serial 'bad-serial' -Adb $packageAdb } 'Invalid serial must fail' '^Invalid device serial\.$'
    Assert-Rejected { Ensure-MiraxCandidateInstalled -Root $emptyRoot -Serial 'SERIAL1' -Adb $packageAdb } 'Missing APKs must fail' '^Missing app APK'

    # Prefs seeding preserves exact seed bytes in one run-as command and checks the remote hash.
    $script:prefsSerial = $null
    $script:prefsArgs = $null
    $script:prefsOutput = @()
    $script:prefsExit = 0
    $prefsAdb = {
        param([string]$Serial, [string[]]$Arguments)
        $script:prefsSerial = $Serial
        $script:prefsArgs = @($Arguments)
        return [pscustomobject]@{ ExitCode = [int]$script:prefsExit; Output = [string[]]@($script:prefsOutput) }
    }
    $seedBytes = [IO.File]::ReadAllBytes($standardPath)
    $standardB64 = [Convert]::ToBase64String($seedBytes)
    $script:prefsOutput = @("$standardHash  shared_prefs/mirax_session.xml")
    $seeded = Set-MiraxCandidatePrefs -Root $root -Serial 'SERIAL1' -Adb $prefsAdb
    Assert-True ($seeded.Path -ceq $standardProfile.Path -and $seeded.Relative -ceq 'tools/windows-e2e/standard.xml' -and $seeded.Sha256 -ceq $standardHash) 'Prefs seeding returns the standard profile.'
    Assert-True ($script:prefsSerial -ceq 'SERIAL1' -and $script:prefsArgs.Count -eq 2 -and $script:prefsArgs[0] -ceq 'shell') 'Prefs seeding runs one shell command.'
    $command = $script:prefsArgs[1]
    $expectedCommand = "run-as me.trinitrix.mirax sh -c 'umask 077; mkdir -p shared_prefs; echo $standardB64 | base64 -d > shared_prefs/mirax_session.xml; test ! -e files/datastore/connection_history.preferences_pb; sha256sum shared_prefs/mirax_session.xml'"
    Assert-True ($command -ceq $expectedCommand) "Prefs seed command mismatch: $command"
    Assert-True ($command.Contains('run-as') -and $command.Contains('base64') -and $command.Contains('sha256sum')) 'Prefs command must seed, decode and hash.'
    $b64Match = [regex]::Match($command, 'echo ([A-Za-z0-9+/=]+) \| base64 -d')
    Assert-True ($b64Match.Success -and ([Convert]::FromBase64String($b64Match.Groups[1].Value) -join ',') -ceq ($seedBytes -join ',')) 'Prefs command must carry the exact XML bytes.'

    $script:prefsOutput = @("$customHash  shared_prefs/mirax_session.xml")
    $customSeeded = Set-MiraxCandidatePrefs -Root $root -Serial 'SERIAL1' -CustomMode -Adb $prefsAdb
    Assert-True ($customSeeded.Relative -ceq 'tools/windows-e2e/custom.xml' -and $customSeeded.Sha256 -ceq $customHash) 'Custom prefs seeding returns the custom profile.'
    $customB64 = [Convert]::ToBase64String([IO.File]::ReadAllBytes($customPath))
    Assert-True ($script:prefsArgs[1].Contains($customB64)) 'Custom prefs command must carry custom XML bytes.'
    $script:prefsOutput = @(('b' * 64) + '  shared_prefs/mirax_session.xml')
    $script:prefsExit = 0
    Assert-Rejected { Set-MiraxCandidatePrefs -Root $root -Serial 'SERIAL1' -Adb $prefsAdb } 'Wrong remote prefs hash' '^Remote SHA-256 mismatch$'
    $script:prefsOutput = @("$standardHash  shared_prefs/mirax_session.xml")
    $script:prefsExit = 1
    Assert-Rejected { Set-MiraxCandidatePrefs -Root $root -Serial 'SERIAL1' -Adb $prefsAdb } 'Nonzero prefs seed exit' '^Failed to seed candidate preferences'
    $script:prefsExit = 0

    # Phone locale resolution, preflight state and artifact assertion.
    Assert-True ((Resolve-MiraxPhoneLocale 'en-US') -is [string] -and (Resolve-MiraxPhoneLocale 'en-US') -ceq 'en-US') 'en-US locale must parse as string.'
    Assert-True ((Resolve-MiraxPhoneLocale "`r`n  en-GB  `r`n") -ceq 'en-GB') 'Padded en-GB locale must parse.'
    Assert-True ((Resolve-MiraxPhoneLocale "null`n`n  `n en-US ") -ceq 'en-US') 'Null and blank lines must be skipped.'
    Assert-True ((Resolve-MiraxPhoneLocale "null`nen-GB`nfr-FR") -ceq 'en-GB') 'First candidate locale must win.'
    foreach ($bad in @('', '   ', "`r`n", 'null', "null`r`n", 'de-DE', 'zh-TW', 'Taiwan', 'en_US')) {
        Assert-Rejected { Resolve-MiraxPhoneLocale $bad } "Bad locale '$bad'" '^Unexpected phone locale$'
    }
    $nullLocale = $null
    Assert-Rejected { Resolve-MiraxPhoneLocale $nullLocale } 'Null locale' '^Unexpected phone locale$'

    $script:phoneLog = [Collections.Generic.List[string]]::new()
    $script:phoneExit = 0
    $script:phoneOutput = [string[]]@()
    $phoneAdb = {
        param([string]$Serial, [string[]]$Arguments)
        $script:phoneLog.Add("$Serial|$($Arguments -join ' ')")
        return [pscustomobject]@{ ExitCode = [int]$script:phoneExit; Output = [string[]]@($script:phoneOutput) }
    }
    $script:phoneOutput = [string[]]@('', 'en-US')
    $phoneState = Get-MiraxPhonePreflightState -Serial 'SERIAL1' -Adb $phoneAdb
    Assert-True ((@($phoneState.PSObject.Properties.Name) -join ',') -ceq 'Serial,Locale,ExpectedPrefix,Utc') 'Phone preflight state shape.'
    Assert-True ($phoneState.Serial -ceq 'SERIAL1' -and $phoneState.Locale -ceq 'en-US' -and $phoneState.ExpectedPrefix -ceq 'en-') 'Phone state with empty first line.'
    $parsedPhoneUtc = [DateTimeOffset]::MinValue
    Assert-True ([DateTimeOffset]::TryParse([string]$phoneState.Utc, [ref]$parsedPhoneUtc) -and
        $parsedPhoneUtc -gt [DateTimeOffset]::UtcNow.AddMinutes(-5)) 'Phone state Utc must be a recent ISO timestamp.'
    Assert-True ($script:phoneLog[0] -ceq 'SERIAL1|shell getprop persist.sys.locale; getprop ro.product.locale') 'Phone preflight queries both locale props.'
    $script:phoneOutput = [string[]]@('en-US', 'en-GB')
    $phoneState2 = Get-MiraxPhonePreflightState -Serial 'SERIAL1' -Adb $phoneAdb
    Assert-True ($phoneState2.Locale -ceq 'en-US') 'Phone state with en-US then en-GB.'

    $phoneDir = Join-Path $root 'phone-ok'
    $script:phoneOutput = [string[]]@('', 'en-US')
    $assertedPhone = Assert-MiraxPhonePreflight -Serial 'SERIAL1' -ArtifactDir $phoneDir -Adb $phoneAdb
    Assert-True ($assertedPhone.Locale -ceq 'en-US') 'Assert returns phone state.'
    $phoneArtifact = Get-Content -LiteralPath (Join-Path $phoneDir 'phone-preflight.json') -Raw | ConvertFrom-Json
    Assert-True ($phoneArtifact.ok -eq $true -and $phoneArtifact.state.Locale -ceq 'en-US' -and $null -ne $phoneArtifact.utc) 'Accepted phone preflight artifact.'

    $phoneBadDir = Join-Path $root 'phone-bad-locale'
    $script:phoneOutput = [string[]]@('de-DE', 'de-DE')
    Assert-Rejected { Assert-MiraxPhonePreflight -Serial 'SERIAL1' -ArtifactDir $phoneBadDir -Adb $phoneAdb } 'Rejected phone locale' '^Phone preflight failed: Unexpected phone locale$'
    $badArtifact = Get-Content -LiteralPath (Join-Path $phoneBadDir 'phone-preflight.json') -Raw | ConvertFrom-Json
    Assert-True ($badArtifact.ok -eq $false -and $null -eq $badArtifact.state -and $badArtifact.error -ceq 'Unexpected phone locale') 'Rejected locale artifact.'

    $phoneExitDir = Join-Path $root 'phone-bad-exit'
    $script:phoneExit = 1
    $script:phoneOutput = [string[]]@('error: device offline')
    Assert-Rejected { Get-MiraxPhonePreflightState -Serial 'SERIAL1' -Adb $phoneAdb } 'Nonzero phone preflight exit' '^Failed to read phone locale \(exit 1\): error: device offline$'
    Assert-Rejected { Assert-MiraxPhonePreflight -Serial 'SERIAL1' -ArtifactDir $phoneExitDir -Adb $phoneAdb } 'Phone preflight nonzero exit' '^Phone preflight failed: Failed to read phone locale'
    $exitArtifact = Get-Content -LiteralPath (Join-Path $phoneExitDir 'phone-preflight.json') -Raw | ConvertFrom-Json
    Assert-True ($exitArtifact.ok -eq $false -and $null -eq $exitArtifact.state -and $exitArtifact.error -cmatch '^Failed to read phone locale') 'Nonzero exit artifact.'
    $script:phoneExit = 0

    # PID query and assertion.
    $script:pidLog = [Collections.Generic.List[string]]::new()
    $script:pidResult = [pscustomobject]@{ ExitCode = 0; Output = [string[]]@('5678') }
    $pidAdb = {
        param([string]$Serial, [string[]]$Arguments)
        $script:pidLog.Add("$Serial|$($Arguments -join ' ')")
        return $script:pidResult
    }
    $pidValue = Get-MiraxReceiverPid -Serial 'SERIAL1' -Adb $pidAdb
    Assert-True ($pidValue -is [int] -and $pidValue -eq 5678) 'Get PID returns parsed Int32.'
    Assert-True ($script:pidLog[0] -ceq 'SERIAL1|shell pidof me.trinitrix.mirax') 'Get PID queries pidof.'
    $asserted = Assert-MiraxReceiverPid -Serial 'SERIAL1' -ExpectedPid 5678 -Adb $pidAdb
    Assert-True ($asserted -is [bool] -and $asserted) 'Assert PID returns true on match.'
    Assert-True ($script:pidLog.Count -eq 2) 'Assert PID queries pidof.'
    Assert-Rejected { Assert-MiraxReceiverPid -Serial 'SERIAL1' -ExpectedPid 5679 -Adb $pidAdb } 'PID mismatch' '^Receiver PID mismatch$'
    $script:pidResult = [pscustomobject]@{ ExitCode = 1; Output = [string[]]@() }
    Assert-True ($null -eq (Get-MiraxReceiverPid -Serial 'SERIAL1' -Adb $pidAdb)) 'Nonzero empty pidof returns null.'
    $script:pidResult = [pscustomobject]@{ ExitCode = 0; Output = [string[]]@('') }
    Assert-True ($null -eq (Get-MiraxReceiverPid -Serial 'SERIAL1' -Adb $pidAdb)) 'Empty pidof output returns null.'
    Assert-Rejected { Assert-MiraxReceiverPid -Serial 'SERIAL1' -ExpectedPid 5678 -Adb $pidAdb } 'Missing PID cannot match' '^Receiver PID mismatch$'
    $script:pidResult = [pscustomobject]@{ ExitCode = 0; Output = [string[]]@('5678 5679') }
    Assert-Rejected { Get-MiraxReceiverPid -Serial 'SERIAL1' -Adb $pidAdb } 'Multiple pidof values' '^Expected exactly one receiver PID$'
    $script:pidResult = [pscustomobject]@{ ExitCode = 0; Output = [string[]]@('not-a-pid') }
    Assert-Rejected { Get-MiraxReceiverPid -Serial 'SERIAL1' -Adb $pidAdb } 'Malformed pidof value' '^Expected exactly one receiver PID$'
    $script:pidResult = [pscustomobject]@{ ExitCode = 1; Output = [string[]]@('error: device offline') }
    Assert-True ($null -eq (Get-MiraxReceiverPid -Serial 'SERIAL1' -Adb $pidAdb)) 'Nonzero pidof returns null.'
    $script:pidResult = [pscustomobject]@{ ExitCode = 0; Output = [string[]]@() }
    Assert-True ($null -eq (Get-MiraxReceiverPid -Serial 'SERIAL1' -Adb $pidAdb)) 'Empty output at exit 0 returns null.'

    # Receiver start and stop commands.
    $script:startLog = [Collections.Generic.List[string]]::new()
    $script:startSerial = 'SERIAL1'
    $script:startPidOutput = [string[]]@('4321')
    $script:startPidExit = 0
    $script:startPidOnForceStop = $true
    $script:startFocusExit = 0
    $script:startFocusCalls = 0
    $script:startFocusOutput = [string[]]@('  mCurrentFocus=Window{1a2b3c u0 me.trinitrix.mirax/me.trinitrix.mirax.ui.home.MainActivity}')
    $script:startPidAfterFocusOutput = $null
    $receiverAdb = {
        param([string]$Serial, [string[]]$Arguments)
        $script:startLog.Add("$Serial|$($Arguments -join ' ')")
        if ($Arguments.Count -eq 1 -and $Arguments[0] -ceq 'get-serialno') {
            return [pscustomobject]@{ ExitCode = 0; Output = [string[]]@($script:startSerial) }
        }
        if ($Arguments.Count -eq 3 -and $Arguments[0] -ceq 'shell' -and $Arguments[1] -ceq 'pidof' -and $Arguments[2] -ceq 'me.trinitrix.mirax') {
            return [pscustomobject]@{ ExitCode = [int]$script:startPidExit; Output = [string[]]@($script:startPidOutput) }
        }
        if ($Arguments.Count -eq 2 -and $Arguments[0] -ceq 'shell' -and $Arguments[1] -ceq 'dumpsys window displays | grep mCurrentFocus=Window') {
            $script:startFocusCalls++
            if ($null -ne $script:startPidAfterFocusOutput) {
                $script:startPidOutput = [string[]]@($script:startPidAfterFocusOutput)
                $script:startPidAfterFocusOutput = $null
            }
            return [pscustomobject]@{ ExitCode = [int]$script:startFocusExit; Output = [string[]]@($script:startFocusOutput) }
        }
        if ($Arguments.Count -eq 4 -and $Arguments[0] -ceq 'shell' -and $Arguments[1] -ceq 'am' -and
            $Arguments[2] -ceq 'force-stop' -and $Arguments[3] -ceq 'me.trinitrix.mirax') {
            if ($script:startPidOnForceStop) {
                $script:startPidOutput = [string[]]@()
                $script:startPidExit = 1
            }
            return [pscustomobject]@{ ExitCode = 0; Output = [string[]]@() }
        }
        return [pscustomobject]@{ ExitCode = 0; Output = [string[]]@() }
    }
    $runDir = Join-Path $root 'run-not-created'
    $receiver = Start-MiraxReceiver -Serial 'SERIAL1' -RunDir $runDir -Adb $receiverAdb -Sleep { throw 'Sleep must not run when PID is immediate.' }
    Assert-True ($receiver.Pid -is [int] -and $receiver.Pid -eq 4321) 'Started receiver PID is Int32.'
    Assert-True ($receiver.Serial -ceq 'SERIAL1') 'Started receiver serial.'
    $parsedStarted = [DateTimeOffset]::MinValue
    Assert-True ([DateTimeOffset]::TryParse([string]$receiver.StartedUtc, [ref]$parsedStarted) -and
        $parsedStarted -gt [DateTimeOffset]::UtcNow.AddMinutes(-5)) 'StartedUtc must be a recent ISO timestamp.'
    Assert-True ((@($receiver.PSObject.Properties.Name) -join ',') -ceq 'Pid,Serial,StartedUtc') 'Start result shape.'
    $expectedStartLog = @(
        'SERIAL1|get-serialno'
        'SERIAL1|shell input keyevent KEYCODE_WAKEUP'
        'SERIAL1|shell wm dismiss-keyguard'
        'SERIAL1|shell input keyevent KEYCODE_HOME'
        'SERIAL1|shell am start -n me.trinitrix.mirax/.ui.home.MainActivity'
        'SERIAL1|shell pidof me.trinitrix.mirax'
        'SERIAL1|shell dumpsys window displays | grep mCurrentFocus=Window'
        'SERIAL1|shell pidof me.trinitrix.mirax'
    )
    Assert-True (($script:startLog -join "`n") -ceq ($expectedStartLog -join "`n")) "Start command sequence: $($script:startLog -join '; ')"
    Assert-True ($script:startFocusCalls -eq 1) 'Immediate focus must poll once.'

    $script:startLog.Clear()
    $script:startSerial = 'SERIAL2'
    Assert-Rejected { Start-MiraxReceiver -Serial 'SERIAL1' -RunDir $runDir -Adb $receiverAdb -Sleep { throw 'Sleep must not run.' } } 'Wrong device serial' '^Unexpected device serial\.$'
    Assert-True (($script:startLog -join ',') -ceq 'SERIAL1|get-serialno') 'Wrong serial must stop before wake commands.'
    $script:startSerial = 'SERIAL1'

    $script:startLog.Clear()
    $script:startPidOutput = [string[]]@()
    $script:startPidExit = 1
    $script:sleepCalls = 0
    Assert-Rejected { Start-MiraxReceiver -Serial 'SERIAL1' -RunDir $runDir -Adb $receiverAdb -TimeoutSeconds 0 -Sleep { $script:sleepCalls++ } } 'Receiver start timeout' '^Receiver did not start within 0 seconds\.$'
    Assert-True ($script:sleepCalls -eq 0) 'Zero start timeout must not sleep.'
    Assert-True (@($script:startLog | Where-Object { $_ -ceq 'SERIAL1|shell pidof me.trinitrix.mirax' }).Count -eq 1) 'Timed-out start polls once and skips the post-start assertion.'

    $script:startLog.Clear()
    $script:startPidOutput = [string[]]@()
    $script:startPidExit = 1
    $script:sleepCalls = 0
    $delaySleep = {
        $script:sleepCalls++
        if ($script:sleepCalls -eq 2) {
            $script:startPidOutput = [string[]]@('4321')
            $script:startPidExit = 0
        }
    }
    $script:startFocusCalls = 0
    $receiver2 = Start-MiraxReceiver -Serial 'SERIAL1' -RunDir $runDir -Adb $receiverAdb -TimeoutSeconds 5 -Sleep $delaySleep
    Assert-True ($receiver2.Pid -eq 4321 -and $script:sleepCalls -eq 2 -and $script:startFocusCalls -eq 1) 'Start polling must retry after injected sleeps.'

    $script:startLog.Clear()
    $script:startPidOutput = [string[]]@('4321')
    $script:startPidExit = 0
    $script:startFocusExit = 0
    $script:startFocusCalls = 0
    $script:startFocusOutput = [string[]]@('  mCurrentFocus=Window{1 u0 com.android.launcher3/.Launcher}')
    $script:sleepCalls = 0
    $delayFocusSleep = {
        $script:sleepCalls++
        if ($script:sleepCalls -eq 2) {
            $script:startFocusOutput = [string[]]@('', '  mCurrentFocus=Window{2 u0 me.trinitrix.mirax/.ui.home.MainActivity}')
        }
    }
    $receiver3 = Start-MiraxReceiver -Serial 'SERIAL1' -RunDir $runDir -Adb $receiverAdb -TimeoutSeconds 5 -Sleep $delayFocusSleep
    Assert-True ($receiver3.Pid -eq 4321 -and $script:sleepCalls -eq 2 -and $script:startFocusCalls -eq 3) 'Focus polling must sleep once per retry.'
    Assert-True (($script:startLog | Select-Object -Last 5) -join "`n" -ceq (@(
                'SERIAL1|shell pidof me.trinitrix.mirax'
                'SERIAL1|shell dumpsys window displays | grep mCurrentFocus=Window'
                'SERIAL1|shell dumpsys window displays | grep mCurrentFocus=Window'
                'SERIAL1|shell dumpsys window displays | grep mCurrentFocus=Window'
                'SERIAL1|shell pidof me.trinitrix.mirax'
            ) -join "`n")) 'Focus polling must precede PID assertion.'
    Assert-True (@($script:startLog | Where-Object { $_ -ceq 'SERIAL1|shell pidof me.trinitrix.mirax' }).Count -eq 2) 'Delayed focus still asserts PID after focus.'

    $script:startLog.Clear()
    $script:startPidOutput = [string[]]@('4321')
    $script:startPidExit = 0
    $script:startFocusCalls = 0
    $script:startFocusOutput = [string[]]@('  mCurrentFocus=Window{9 u0 me.trinitrix.mirax/.MainActivity}')
    $script:startPidAfterFocusOutput = '9999'
    Assert-Rejected { Start-MiraxReceiver -Serial 'SERIAL1' -RunDir $runDir -Adb $receiverAdb -Sleep { throw 'Sleep must not run.' } } 'PID assertion after focus' '^Receiver PID mismatch$'
    Assert-True (($script:startLog | Select-Object -Last 2) -join "`n" -ceq (@(
                'SERIAL1|shell dumpsys window displays | grep mCurrentFocus=Window'
                'SERIAL1|shell pidof me.trinitrix.mirax'
            ) -join "`n")) 'Assert-MiraxReceiverPid must run after focus.'
    Assert-True ($script:startFocusCalls -eq 1 -and $script:startPidExit -eq 0) 'Short-form MainActivity focus must be accepted.'

    $script:startLog.Clear()
    $script:startPidOutput = [string[]]@('4321')
    $script:startPidExit = 0
    $script:startFocusExit = 0
    $script:startFocusCalls = 0
    $script:startFocusOutput = [string[]]@('  mCurrentFocus=Window{1 u0 com.android.launcher3/.Launcher}')
    $script:startPidAfterFocusOutput = $null
    $script:sleepCalls = 0
    Assert-Rejected { Start-MiraxReceiver -Serial 'SERIAL1' -RunDir $runDir -Adb $receiverAdb -TimeoutSeconds 0 -Sleep { $script:sleepCalls++ } } 'Receiver focus timeout' '^Receiver did not show MainActivity within 0 seconds\.$'
    Assert-True ($script:sleepCalls -eq 0 -and $script:startFocusCalls -eq 1) 'Zero focus timeout must poll once without sleeping.'
    Assert-True (@($script:startLog | Where-Object { $_ -ceq 'SERIAL1|shell pidof me.trinitrix.mirax' }).Count -eq 1) 'Timed-out focus skips the post-start PID assertion.'

    $script:startLog.Clear()
    $script:startPidOutput = [string[]]@('4321')
    $script:startPidExit = 0
    $script:startPidOnForceStop = $true
    $script:sleepCalls = 0
    $stopResult = Stop-MiraxReceiver -Serial 'SERIAL1' -Adb $receiverAdb -Sleep { $script:sleepCalls++ }
    Assert-True ($null -eq $stopResult) 'Stop returns no value.'
    Assert-True ($script:sleepCalls -eq 0) 'Stop must not sleep when PID disappears.'
    Assert-True (($script:startLog -join "`n") -ceq (@('SERIAL1|shell am force-stop me.trinitrix.mirax', 'SERIAL1|shell pidof me.trinitrix.mirax') -join "`n")) 'Stop must force-stop then confirm PID absence.'

    $script:startLog.Clear()
    $script:startPidOnForceStop = $false
    $script:startPidOutput = [string[]]@('4321')
    $script:startPidExit = 0
    $script:sleepCalls = 0
    Assert-Rejected { Stop-MiraxReceiver -Serial 'SERIAL1' -Adb $receiverAdb -TimeoutSeconds 0 -Sleep { $script:sleepCalls++ } } 'Receiver stop timeout' '^Receiver did not stop within 0 seconds\.$'
    Assert-True ($script:sleepCalls -eq 0) 'Zero stop timeout must not sleep.'

    # Standalone uninstall removes only the exact two packages.
    Reset-FakePackages @('me.trinitrix.mirax', 'me.trinitrix.mirax.test', 'me.trinitrix.mirax.standbytrial', 'me.trinitrix.mirax.peerprobe')
    $removed = @(Uninstall-MiraxPackages -Serial 'SERIAL1' -Adb $packageAdb)
    Assert-True (($removed -join ',') -ceq 'me.trinitrix.mirax,me.trinitrix.mirax.test') 'Uninstall returns exact removed packages.'
    Assert-True (($script:fakePackages -join ',') -ceq 'me.trinitrix.mirax.standbytrial,me.trinitrix.mirax.peerprobe') 'Uninstall preserves other prefixed packages.'
    $expectedUninstallLog = @(
        'SERIAL1|shell pm list packages me.trinitrix.mirax'
        'SERIAL1|uninstall me.trinitrix.mirax'
        'SERIAL1|uninstall me.trinitrix.mirax.test'
        'SERIAL1|shell pm list packages me.trinitrix.mirax'
    )
    Assert-True (($script:fakeLog -join "`n") -ceq ($expectedUninstallLog -join "`n")) 'Uninstall must list, remove exact packages and verify absence.'
    Reset-FakePackages @('me.trinitrix.mirax.standbytrial')
    $noneRemoved = @(Uninstall-MiraxPackages -Serial 'SERIAL1' -Adb $packageAdb)
    Assert-True ($noneRemoved.Count -eq 0) 'No exact packages means none removed.'
    Assert-True ($script:fakeLog.Count -eq 2) 'No exact packages still requires initial and verification lists.'
    Reset-FakePackages @('me.trinitrix.mirax')
    $script:fakeUninstallError = @{ Package = 'me.trinitrix.mirax'; ExitCode = 0; Output = @('Failure'); Keep = $false }
    Assert-Rejected { Uninstall-MiraxPackages -Serial 'SERIAL1' -Adb $packageAdb } 'Uninstall without Success must fail' '^Failed to uninstall me\.trinitrix\.mirax'
    Reset-FakePackages @('me.trinitrix.mirax')
    $script:fakeUninstallError = @{ Package = 'me.trinitrix.mirax'; ExitCode = 0; Output = @('Success'); Keep = $true }
    Assert-Rejected { Uninstall-MiraxPackages -Serial 'SERIAL1' -Adb $packageAdb } 'Package remaining after uninstall must fail' '^Mirax packages still installed: me\.trinitrix\.mirax$'
} finally {
    $temp.Delete($true)
}

"PASS: host pipeline $script:checks checks passed"
