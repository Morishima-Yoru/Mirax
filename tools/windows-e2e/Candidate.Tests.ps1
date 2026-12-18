# Offline host identity fixtures. Native commands and artifact reads are shadowed.
$ErrorActionPreference = 'Stop'
$root = (Get-Item -LiteralPath "$PSScriptRoot/../..").FullName
$tree = 'a1' * 20
$serial = 'Fixture123'
$sink = 'Assigned Sink'
$manifestPath = Join-Path ([IO.Path]::GetTempPath()) "manifest fixture $([guid]::NewGuid().ToString('N')).sha256"
$inputs = @{ Serial = $serial; AppPid = 123; ExpectedTree = $tree; Root = $root; SinkName = $sink; ArtifactManifest = $manifestPath }
$pkg = 'me.trinitrix.mirax'
$appPath = 'app/build/outputs/apk/debug/app-debug.apk'
$testPath = 'app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk'
$helperPath = 'wfd-helper/build/outputs/helper/mirax-helper.jar'
$appApk = "/data/app/~~fixture0==/$pkg-fixture==/base.apk"
$testApk = "/data/app/~~fixture1==/$pkg.test-fixture==/base.apk"
$observerPaths = 'tools/windows-e2e/standard.xml', 'tools/windows-e2e/unused.txt', 'tools/windows-e2e/Candidate.Tests.ps1',
    'tools/windows-e2e/nested/sink_ui.py', 'tools/windows-e2e/Candidate.ps1'
$hashes = @{
    $appPath = 'a' * 64; $testPath = 'b' * 64; $helperPath = 'c' * 64
    $observerPaths[0] = 'd' * 64; $observerPaths[3] = 'e' * 64; $observerPaths[4] = 'f' * 64
}
$manifest = @("$($hashes[$appPath]) *$appPath", "$($hashes[$testPath]) *$testPath", "$($hashes[$helperPath]) *$helperPath")
$xml = @'
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <boolean value="true" name="advertising_enabled" />
    <boolean value="true" name="touch_enabled" />
    <string name="picture_scale">PROPORTIONAL</string>
    <boolean value="false" name="auto_wm_size_on_connect" />
    <set name="checked_standard_modes">
        <string>1280x720@30</string>
    </set>
    <string name="custom_modes">1280x720@30</string>
    <string name="preferred_mode">1280x720@30</string>
</map>
'@
$prefsQuery = "shell run-as $pkg cat shared_prefs/mirax_session.xml"
$stagedQuery = "diff --cached --quiet $tree --"
$untrackedQuery = 'ls-files --others -- app/src wfd-helper/src tools/windows-e2e'
$gitRows = @{
    'rev-parse --show-toplevel' = $root.Replace('\','/'); "cat-file -t $tree" = 'tree'
    $stagedQuery = $null; 'diff --quiet --' = $null; $untrackedQuery = $null
}
$adbRows = @{
    'get-serialno' = $serial; "shell pidof $pkg" = '123'
    "shell pm path $pkg" = "package:$appApk"; "shell pm path $pkg.test" = "package:$testApk"
    "shell sha256sum $appApk" = "$($hashes[$appPath])  $appApk"
    "shell sha256sum $testApk" = "$($hashes[$testPath])  $testApk"
    $prefsQuery = $xml -split "`n"
}
$script:nativeCalls = 0
$script:failures = 0

function Emit-FixtureQuery($Query, $Rows) {
    $script:nativeCalls++
    if (!$Rows.ContainsKey($Query)) { throw "Unexpected query: $Query" }
    $global:LASTEXITCODE = 0
    if ($Query -ceq $failedQuery) { $global:LASTEXITCODE = $exitCode }
    if ($Query -ceq $diagnosticQuery) { Write-Error 'fixture stderr' -ErrorAction Continue }
    if ($null -ne $Rows[$Query]) { $Rows[$Query] }
}

function git {
    if ($args[0] -cne '--no-optional-locks' -or $args[1] -cne '-C' -or $args[2] -cne $script:root) { throw 'Wrong Git root or mode.' }
    Emit-FixtureQuery ($args[3..($args.Count - 1)] -join ' ') $gitRows
}

function adb {
    if ($args[0] -cne '-s' -or $args[1] -cne $script:serial) { throw 'Wrong adb target.' }
    Emit-FixtureQuery ($args[2..($args.Count - 1)] -join ' ') $adbRows
}

function Get-Content {
    [CmdletBinding()]
    param([string]$LiteralPath)
    if ($LiteralPath -ceq "$script:manifestPath.missing") {
        Write-Error 'Artifact manifest file not found.' -Category ObjectNotFound
        return
    }
    if ($LiteralPath -cne $script:manifestPath) { throw 'Wrong artifact manifest path.' }
    $manifest
}

function Get-FileHash {
    [CmdletBinding()]
    param([string]$LiteralPath, [string]$Algorithm)
    $path = [IO.Path]::GetRelativePath($script:root, $LiteralPath).Replace('\','/')
    if ($Algorithm -cne 'SHA256' -or !$hashes.ContainsKey($path)) { throw "Unexpected artifact read: $path" }
    [pscustomobject]@{ Hash = $hashes[$path].ToUpperInvariant() }
}

function Get-ChildItem {
    [CmdletBinding()]
    param([string]$LiteralPath, [switch]$File, [switch]$Recurse, [switch]$Force)
    if ($LiteralPath -cne "$script:root/tools/windows-e2e" -or !$File -or !$Recurse -or !$Force) { throw 'Wrong observer scope.' }
    foreach ($path in $script:observerPaths) { [IO.FileInfo]::new("$script:root/$path") }
}

. "$PSScriptRoot/Candidate.ps1"

function Assert-Fact($Condition, [string]$Message) {
    if (!$Condition) { throw $Message }
}

function Test-Fixture([string]$Name, [scriptblock]$Check) {
    try { & $Check; Write-Host "ok: $Name" }
    catch { $script:failures++; Write-Host "not ok: ${Name}: $($_.Exception.Message)" }
}

function Assert-Rejected([string]$Expected) {
    $failure = $null
    $emitted = [Collections.Generic.List[object]]::new()
    try { Confirm-MiraxCandidate @inputs | ForEach-Object { $emitted.Add($_) } }
    catch { $failure = $_.Exception.Message }
    Assert-Fact ($emitted.Count -eq 0 -and $failure -clike "*$Expected*") "Expected no output and '$Expected'; got $($emitted.Count) output(s) and '$failure'."
}

Test-Fixture 'one ordered identity with normalized digests and sorted observer paths' {
    $output = @(Confirm-MiraxCandidate @inputs)
    Assert-Fact ($output.Count -eq 1 -and $output[0] -is [Collections.Specialized.OrderedDictionary]) 'Wrong output shape.'
    $id = $output[0]
    Assert-Fact (($id.Keys -join ',') -ceq 'serial,appPid,tree,appSha256,testSha256,helperJarSha256,sinkName,observerSha256') 'Wrong identity schema.'
    Assert-Fact ($id.serial -ceq $serial -and $id.appPid -is [int] -and $id.appPid -eq 123 -and $id.tree -ceq $tree -and
        $id.sinkName -ceq $sink -and $id.appSha256 -ceq $hashes[$appPath] -and $id.testSha256 -ceq $hashes[$testPath] -and
        $id.helperJarSha256 -ceq $hashes[$helperPath]) 'Wrong identity values.'
    Assert-Fact ($id.observerSha256 -is [Collections.Specialized.OrderedDictionary] -and
        ($id.observerSha256.Keys -join ',') -ceq "$($observerPaths[4]),$($observerPaths[3]),$($observerPaths[0])" -and
        ($id.observerSha256.Values -join ',') -ceq "$($hashes[$observerPaths[4]]),$($hashes[$observerPaths[3]]),$($hashes[$observerPaths[0]])") 'Wrong observer inventory.'
}

Test-Fixture 'absent touch and scale use app defaults; empty or absent custom modes add none' {
    $adbRows = $adbRows.Clone()
    $lines = $adbRows[$prefsQuery] -cnotmatch 'name="(touch_enabled|picture_scale|custom_modes)"'
    $adbRows[$prefsQuery] = $lines
    Assert-Fact (@(Confirm-MiraxCandidate @inputs).Count -eq 1) 'Valid app defaults were rejected.'
    $adbRows[$prefsQuery] = $lines -creplace '</map>', '<string name="custom_modes"></string></map>'
    Assert-Fact (@(Confirm-MiraxCandidate @inputs).Count -eq 1) 'Empty custom mode list was rejected.'
}

Test-Fixture 'malformed inputs reject before native access' {
    $before = $script:nativeCalls
    $valid = $inputs
    foreach ($bad in @(@{Serial="Fixture123`n"}, @{ExpectedTree=$tree.ToUpperInvariant()}, @{AppPid=0},
            @{AppPid='123.5'}, @{SinkName='   '}, @{SinkName="Name`rOther"})) {
        $inputs = $valid.Clone()
        foreach ($key in $bad.Keys) { $inputs[$key] = $bad[$key] }
        Assert-Rejected 'Invalid candidate identity input'
    }
    Assert-Fact ($script:nativeCalls -eq $before) 'Invalid input reached a native command.'
}

Test-Fixture 'dirty index, dirty worktree, and fatal Git exit fail closed' {
    foreach ($failedQuery in @($stagedQuery, 'diff --quiet --', $untrackedQuery)) {
        $exitCode = if ($failedQuery -ceq $untrackedQuery) { 128 } else { 1 }
        Assert-Rejected 'git query failed'
    }
}

Test-Fixture 'Git diagnostics, wrong tree type, and untracked paths fail closed' {
    $diagnosticQuery = $untrackedQuery
    Assert-Rejected 'git query failed'
    $diagnosticQuery = $null
    $gitRows = $gitRows.Clone()
    $gitRows["cat-file -t $tree"] = 'commit'
    Assert-Rejected 'not a Git tree'
    $gitRows["cat-file -t $tree"] = 'tree'
    $gitRows[$untrackedQuery] = 'tools/windows-e2e/untracked.py'
    Assert-Rejected 'Untracked candidate files'
}

Test-Fixture 'manifest must be supplied as an absolute path to a readable file' {
    $parameter = (Get-Command Confirm-MiraxCandidate).Parameters['ArtifactManifest']
    Assert-Fact ($parameter.Attributes.Mandatory -contains $true) 'ArtifactManifest must be mandatory.'
    $inputs = $inputs.Clone()
    $inputs.ArtifactManifest = 'relative/fixture.sha256'
    Assert-Rejected 'ArtifactManifest must be an absolute file path'
    $inputs.ArtifactManifest = "$manifestPath.missing"
    Assert-Rejected 'Artifact manifest file not found'
}

Test-Fixture 'wrong manifest, duplicate or missing entry, and changed helper bytes reject' {
    $reference = $manifest
    $manifest = @("$('0' * 64) *$appPath") + $reference[1..2]
    Assert-Rejected "Artifact SHA-256 mismatch: $appPath"
    $manifest = $reference + $reference[0]
    Assert-Rejected 'artifact manifest'
    $manifest = $reference[0..1]
    Assert-Rejected "Artifact SHA-256 mismatch: $helperPath"
    $manifest = $reference
    $hashes = $hashes.Clone()
    $hashes[$helperPath] = '0' * 64
    Assert-Rejected "Artifact SHA-256 mismatch: $helperPath"
}

Test-Fixture 'exact serial, sole PID, base paths, and both installed SHA outputs are required' {
    foreach ($bad in @(
        @{Query='get-serialno'; Value=$serial.ToLowerInvariant(); Reason='Unexpected device serial'},
        @{Query='get-serialno'; Value=@($serial, $serial); Reason='Unexpected device serial'},
        @{Query="shell pidof $pkg"; Value='123 456'; Reason='Unexpected application PID'},
        @{Query="shell pm path $pkg"; Value=@("package:$appApk", 'package:/data/app/fixture/split.apk'); Reason='No unique base APK'},
        @{Query="shell pm path $pkg.test"; Value='package:/data/app/fixture;echo/base.apk'; Reason='No unique base APK'},
        @{Query="shell pm path $pkg.test"; Value="package:$appApk"; Reason='Duplicate installed base APK path'},
        @{Query="shell sha256sum $appApk"; Value="$($hashes[$testPath])  $appApk"; Reason='Installed APK SHA-256 mismatch'},
        @{Query="shell sha256sum $testApk"; Value="$($hashes[$testPath])  $appApk"; Reason='Installed APK SHA-256 mismatch'}
    )) {
        $original = $adbRows
        $adbRows = $original.Clone()
        $adbRows[$bad.Query] = $bad.Value
        Assert-Rejected $bad.Reason
        $adbRows = $original
    }
    $failedQuery = $prefsQuery
    $exitCode = 1
    Assert-Rejected 'adb query failed'
}

Test-Fixture 'mismatched, extra, duplicated, or malformed preferences reject' {
    $adbRows = $adbRows.Clone()
    foreach ($bad in @(
        @{Old='name="preferred_mode">1280x720@30'; New='name="preferred_mode">1920x1080@30'; Key='preferred_mode'},
        @{Old='</set>'; New='<string>1920x1080@30</string></set>'; Key='checked_standard_modes'},
        @{Old='name="custom_modes">1280x720@30'; New='name="custom_modes">1280x720@30,1920x1080@30'; Key='custom_modes'},
        @{Old='value="false" name="auto_wm_size_on_connect"'; New='value="true" name="auto_wm_size_on_connect"'; Key='auto_wm_size_on_connect'},
        @{Old='value="true" name="touch_enabled"'; New='value="false" name="touch_enabled"'; Key='touch_enabled'},
        @{Old='name="picture_scale">PROPORTIONAL'; New='name="picture_scale">MATCH_EDGES'; Key='picture_scale'},
        @{Old='</map>'; New='<boolean name="touch_enabled" value="true" /></map>'; Key='touch_enabled'}
    )) {
        $adbRows[$prefsQuery] = $xml.Replace($bad.Old, $bad.New) -split "`n"
        Assert-Rejected "preference: $($bad.Key)"
    }
    $adbRows[$prefsQuery] = @('<!DOCTYPE map>', '<map/>')
    Assert-Rejected 'Invalid mirax_session.xml'
    $adbRows[$prefsQuery] = @('<map>')
    Assert-Rejected 'Invalid mirax_session.xml'
}

$customXml = [IO.File]::ReadAllText("$PSScriptRoot/custom.xml")
Test-Fixture 'opt-in binds the custom fixture with the same identity and rereads active prefs' {
    $standard = Confirm-MiraxCandidate @inputs
    $inputs = $inputs.Clone()
    $inputs.CustomMode = $true
    $adbRows = $adbRows.Clone()
    $adbRows[$prefsQuery] = $customXml -split '\r?\n'
    $output = @(Confirm-MiraxCandidate @inputs)
    Assert-Fact ($output.Count -eq 1 -and $output[0] -is [Collections.Specialized.OrderedDictionary]) 'Wrong custom output shape.'
    Assert-Fact (($output[0] | ConvertTo-Json -Depth 4 -Compress) -ceq ($standard | ConvertTo-Json -Depth 4 -Compress)) 'Custom mode changed the identity.'
    $adbRows[$prefsQuery] = $xml -split "`n"
    Assert-Rejected 'preference: preferred_mode'
}

Test-Fixture 'standard binding rejects active custom prefs without opt-in' {
    $adbRows = $adbRows.Clone()
    $adbRows[$prefsQuery] = $customXml -split '\r?\n'
    Assert-Rejected 'preference: preferred_mode'
}

Test-Fixture 'custom binding requires exactly one explicit entry for each profile key' {
    $inputs = $inputs.Clone()
    $inputs.CustomMode = $true
    $adbRows = $adbRows.Clone()
    $lines = $customXml -split '\r?\n'
    foreach ($key in 'preferred_mode', 'checked_standard_modes', 'custom_modes', 'auto_wm_size_on_connect', 'touch_enabled', 'picture_scale') {
        $entry = $lines -cmatch "name=`"$key`""
        $adbRows[$prefsQuery] = $lines -cnotmatch "name=`"$key`""
        Assert-Rejected "preference: $key"
        $adbRows[$prefsQuery] = $lines -creplace '</map>', "$entry</map>"
        Assert-Rejected "preference: $key"
    }
}

Test-Fixture 'custom binding rejects altered, extra, or ignored profile values' {
    $inputs = $inputs.Clone()
    $inputs.CustomMode = $true
    $adbRows = $adbRows.Clone()
    foreach ($bad in @(
        @{Old='name="preferred_mode">1536x960@30'; New='name="preferred_mode">1536x960@60'; Key='preferred_mode'},
        @{Old='<string>1280x720@30</string>'; New='<string>1536x960@30</string>'; Key='checked_standard_modes'},
        @{Old='</set>'; New='<string>ignored</string></set>'; Key='checked_standard_modes'},
        @{Old='name="custom_modes">1536x960@30'; New='name="custom_modes">1536x960@30,1536x960@30'; Key='custom_modes'},
        @{Old='name="custom_modes">1536x960@30'; New='name="custom_modes">1536x960@30,ignored'; Key='custom_modes'},
        @{Old='name="custom_modes">1536x960@30'; New='name="custom_modes">1536x960@30<!-- comment --> '; Key='custom_modes'},
        @{Old='name="auto_wm_size_on_connect" value="false"'; New='name="auto_wm_size_on_connect" value="true"'; Key='auto_wm_size_on_connect'},
        @{Old='name="touch_enabled" value="true"'; New='name="touch_enabled" value="false"'; Key='touch_enabled'},
        @{Old='name="picture_scale">PROPORTIONAL'; New='name="picture_scale">ignored'; Key='picture_scale'}
    )) {
        $adbRows[$prefsQuery] = $customXml.Replace($bad.Old, $bad.New) -split '\r?\n'
        Assert-Rejected "preference: $($bad.Key)"
    }
}

$standardXml = [IO.File]::ReadAllText("$PSScriptRoot/standard.xml")
$psQuery = 'shell ps -A -o NAME'
$prefsShaQuery = "shell run-as $pkg sha256sum shared_prefs/mirax_session.xml"
$coldInputs = @{ Serial=$serial; ExpectedTree=$tree; Root=$root; SinkName=$sink; ArtifactManifest=$manifestPath; Cold=$true }

function New-ColdAdbRows {
    # ps -A -o NAME header may be padded: "NAME                       ".
    $rows = $adbRows.Clone()
    $rows.Remove("shell pidof $pkg")
    $rows[$psQuery] = @('NAME                       ', 'system_server')
    $rows[$prefsQuery] = $standardXml -split '\r?\n'
    $rows[$prefsShaQuery] = "$($hashes['tools/windows-e2e/standard.xml'])  shared_prefs/mirax_session.xml"
    $rows
}

Test-Fixture 'cold preflight returns same schema with null PID when receiver is idle and profile matches' {
    $inputs = $coldInputs.Clone()
    $adbRows = New-ColdAdbRows
    $adbRows[$psQuery] = @('NAME                       ', 'init', 'system_server', 'me.trinitrix.mirax.peerprobe', 'me.trinitrix.mirax.other', 'me.trinitrix.mirax2', 'me.trinitrix.mirax.foo', 'xme.trinitrix.mirax')
    $output = @(Confirm-MiraxCandidate @inputs)
    Assert-Fact ($output.Count -eq 1 -and $output[0] -is [Collections.Specialized.OrderedDictionary]) 'Wrong cold output shape.'
    $id = $output[0]
    Assert-Fact (($id.Keys -join ',') -ceq 'serial,appPid,tree,appSha256,testSha256,helperJarSha256,sinkName,observerSha256') 'Wrong cold schema.'
    Assert-Fact ($id.serial -ceq $serial -and $null -eq $id.appPid -and $id.Contains('appPid') -and $id.tree -ceq $tree -and
        $id.sinkName -ceq $sink -and $id.appSha256 -ceq $hashes[$appPath] -and $id.testSha256 -ceq $hashes[$testPath] -and
        $id.helperJarSha256 -ceq $hashes[$helperPath]) 'Wrong cold values.'
    Assert-Fact ($id.observerSha256 -is [Collections.Specialized.OrderedDictionary] -and
        ($id.observerSha256.Keys -join ',') -ceq "$($observerPaths[4]),$($observerPaths[3]),$($observerPaths[0])") 'Wrong cold observer inventory.'
}

Test-Fixture 'cold rejects any running receiver process but allows similarly named packages' {
    $inputs = $coldInputs.Clone()
    $adbRows = New-ColdAdbRows
    foreach ($bad in @($pkg, "$pkg.test", "${pkg}:foreground", "$pkg.test:foreground", "  $pkg  ", "  $pkg.test  ", "${pkg}:", "$pkg.test:")) {
        $adbRows[$psQuery] = @('NAME', 'system_server', $bad)
        Assert-Rejected 'running receiver'
    }
    $adbRows[$psQuery] = @('NAME', 'system_server', 'me.trinitrix.mirax.peerprobe', 'me.trinitrix.mirax.other', 'me.trinitrix.mirax2', 'me.trinitrix.mirax.foo', 'xme.trinitrix.mirax')
    Assert-Fact (@(Confirm-MiraxCandidate @inputs).Count -eq 1) 'Allowed package was rejected.'
    $failedQuery = $psQuery
    $exitCode = 1
    Assert-Rejected 'adb query failed'
}

Test-Fixture 'cold rejects empty or truncated process inventory' {
    $inputs = $coldInputs.Clone()
    $cases = @(
        @{ Value = $null; Name = 'empty' }, @{ Value = @(); Name = 'empty' }, @{ Value = @('NAME'); Name = 'header-only' },
        @{ Value = @('NAME', 'init'); Name = 'missing system_server' }, @{ Value = @('name', 'system_server'); Name = 'lowercase header' },
        @{ Value = @('  PID  ', 'system_server'); Name = 'wrong header' }
    )
    foreach ($bad in $cases) {
        $adbRows = New-ColdAdbRows
        $adbRows[$psQuery] = $bad.Value
        Assert-Rejected 'process inventory'
    }
    $before = $script:nativeCalls
    $inputs = $coldInputs.Clone()
    $inputs.Cold = $false
    $adbRows = New-ColdAdbRows
    try {
        Assert-Rejected 'Invalid candidate identity input'
        Assert-Fact ($script:nativeCalls -eq $before) 'Explicit false Cold reached a native command.'
    } finally {
        $inputs = $coldInputs.Clone()
        $adbRows = New-ColdAdbRows
    }
    $script:observerPaths = @($script:observerPaths | Where-Object { $_ -cne 'tools/windows-e2e/standard.xml' })
    try {
        $adbRows = New-ColdAdbRows
        Assert-Rejected 'No SHA-256 for tools/windows-e2e/standard.xml'
    } finally {
        $script:observerPaths = 'tools/windows-e2e/standard.xml', 'tools/windows-e2e/unused.txt', 'tools/windows-e2e/Candidate.Tests.ps1',
            'tools/windows-e2e/nested/sink_ui.py', 'tools/windows-e2e/Candidate.ps1'
        $adbRows = New-ColdAdbRows
    }
}

Test-Fixture 'cold requires exact standard bytes and standard preferences' {
    $inputs = $coldInputs.Clone()
    $adbRows = New-ColdAdbRows
    $goodSha = "$($hashes[$observerPaths[0]])  shared_prefs/mirax_session.xml"
    Assert-Fact (@(Confirm-MiraxCandidate @inputs).Count -eq 1) 'Valid cold profile was rejected.'
    $adbRows[$prefsQuery] = $xml -split "`n"
    $adbRows[$prefsShaQuery] = "$('0' * 64)  shared_prefs/mirax_session.xml"
    Assert-Rejected 'SHA-256 mismatch'
    $lines = ($standardXml -split '\r?\n') -cnotmatch 'name="(touch_enabled|picture_scale)"'
    $adbRows[$prefsQuery] = $lines
    $adbRows[$prefsShaQuery] = "$('0' * 64)  shared_prefs/mirax_session.xml"
    Assert-Rejected 'SHA-256 mismatch'
    $adbRows[$prefsQuery] = $customXml -split '\r?\n'
    $adbRows[$prefsShaQuery] = $goodSha
    Assert-Rejected 'preference: preferred_mode'
    $adbRows[$prefsQuery] = $standardXml -split '\r?\n'
    foreach ($badSha in @(
        "$($hashes[$observerPaths[0]].ToUpperInvariant())  shared_prefs/mirax_session.xml",
        "$($hashes[$observerPaths[0]]) shared_prefs/mirax_session.xml",
        "$($hashes[$observerPaths[0]])  shared_prefs/other.xml",
        @($goodSha, $goodSha)
    )) {
        $adbRows[$prefsShaQuery] = $badSha
        Assert-Rejected 'SHA-256 mismatch'
    }
    $failedQuery = $prefsShaQuery
    $exitCode = 1
    Assert-Rejected 'adb query failed'
}

Test-Fixture 'cold reuses candidate tree, serial, and installed hashes' {
    $inputs = $coldInputs.Clone()
    $baseRows = New-ColdAdbRows
    $adbRows = $baseRows.Clone()
    $adbRows['get-serialno'] = $serial.ToLowerInvariant()
    Assert-Rejected 'Unexpected device serial'
    $adbRows = $baseRows.Clone()
    $adbRows["shell sha256sum $appApk"] = "$($hashes[$testPath])  $appApk"
    Assert-Rejected 'Installed APK SHA-256 mismatch'
    $adbRows = $baseRows.Clone()
    $gitRows = $gitRows.Clone()
    $gitRows["cat-file -t $tree"] = 'commit'
    Assert-Rejected 'not a Git tree'
}

Test-Fixture 'cold is mutually exclusive with PID and custom mode; ordinary keeps mandatory PID' {
    $command = Get-Command Confirm-MiraxCandidate
    $appPidAttrs = @($command.Parameters['AppPid'].Attributes)
    $coldAttr = $command.Parameters['Cold']
    $customAttrs = @($command.Parameters['CustomMode'].Attributes)
    # AppPid stays mandatory on the untouched ordinary entry; -Cold never takes a PID or custom profile.
    Assert-Fact (($appPidAttrs | Where-Object { $_ -is [Management.Automation.ParameterAttribute] -and $_.Mandatory -and $_.ParameterSetName -ceq 'Default' }).Count -eq 1) 'AppPid must be mandatory in Default.'
    Assert-Fact (($appPidAttrs | Where-Object { $_ -is [Management.Automation.ParameterAttribute] -and $_.ParameterSetName -ceq 'Cold' }).Count -eq 0) 'AppPid must be absent in Cold.'
    Assert-Fact ($coldAttr.ParameterType -eq [switch]) 'Cold must be a switch.'
    Assert-Fact ((@($coldAttr.Attributes) | Where-Object { $_ -is [Management.Automation.ParameterAttribute] -and $_.ParameterSetName -ceq 'Cold' -and $_.Mandatory }).Count -eq 1) 'Cold must be mandatory in Cold.'
    Assert-Fact (($customAttrs | Where-Object { $_ -is [Management.Automation.ParameterAttribute] -and $_.ParameterSetName -ceq 'Cold' }).Count -eq 0) 'CustomMode must be absent in Cold.'
    Assert-Fact ($command.DefaultParameterSet -ceq 'Default') 'Default set must remain ordinary.'
    $sets = $command.ParameterSets | Where-Object { $_.Name -ceq 'Cold' }
    Assert-Fact ($sets.Count -eq 1) 'Cold parameter set must exist once.'
    $coldNames = @($sets[0].Parameters.Name)
    Assert-Fact ('AppPid' -cnotin $coldNames) 'AppPid must not resolve in Cold.'
    Assert-Fact ('CustomMode' -cnotin $coldNames) 'CustomMode must not resolve in Cold.'
    Assert-Fact ('Cold' -cin $coldNames) 'Cold must resolve in Cold.'
}

if ($script:failures) { exit 1 }
exit 0
