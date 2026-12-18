# Bind an already prepared sink to the staged host candidate without changing either.
function Confirm-MiraxCandidate {
    [CmdletBinding(DefaultParameterSetName='Default')]
    param(
        [Parameter(Mandatory)][string]$Serial,
        [Parameter(ParameterSetName='Default', Mandatory)][string]$AppPid,
        [Parameter(Mandatory)][string]$ExpectedTree,
        [Parameter(Mandatory)][string]$Root,
        [Parameter(Mandatory)][string]$SinkName,
        [Parameter(Mandatory)][string]$ArtifactManifest,
        [Parameter(ParameterSetName='Default')][switch]$CustomMode,
        [Parameter(ParameterSetName='Cold', Mandatory)][switch]$Cold
    )
    $ErrorActionPreference = 'Stop'
    $PSNativeCommandUseErrorActionPreference = $false
    if ($Serial -cnotmatch '\A[A-Za-z0-9]+\z' -or $ExpectedTree -cnotmatch '\A[0-9a-f]{40}\z' -or
        [string]::IsNullOrWhiteSpace($SinkName) -or $SinkName -match '\p{Cc}' -or
        [string]::IsNullOrWhiteSpace($Root) -or $Root -match '\p{Cc}') {
        throw 'Invalid candidate identity input.'
    }
    if ($PSCmdlet.ParameterSetName -ceq 'Cold') {
        if (!$Cold -or $PSBoundParameters.ContainsKey('AppPid') -or $PSBoundParameters.ContainsKey('CustomMode')) {
            throw 'Invalid candidate identity input.'
        }
    } elseif ($AppPid -cnotmatch '\A[1-9][0-9]{0,9}\z' -or [long]$AppPid -gt [int]::MaxValue) {
        throw 'Invalid candidate identity input.'
    }
    if ($ArtifactManifest -match '\p{Cc}' -or ![IO.Path]::IsPathFullyQualified($ArtifactManifest)) {
        throw 'ArtifactManifest must be an absolute file path.'
    }
    $rootItem = Get-Item -LiteralPath $Root
    if ($rootItem -isnot [IO.DirectoryInfo]) { throw 'Candidate root is not a directory.' }
    $Root = [IO.Path]::TrimEndingDirectorySeparator($rootItem.FullName)

    function Invoke-CandidateQuery {
        $toolName = $args[0]
        $arguments = $args[1..($args.Count - 1)]
        $rows = @(& $toolName @arguments 2>&1)
        $code = $LASTEXITCODE
        $diagnostics = $rows.Where({ $_ -isnot [string] })
        if ($code -ne 0 -or $diagnostics.Count) {
            throw "$toolName query failed (exit $code): $arguments $($diagnostics -join '; ')"
        }
        $rows
    }

    function Get-CandidateHash([string]$Path) {
        $hash = (Get-FileHash -LiteralPath "$Root/$Path" -Algorithm SHA256).Hash
        if ($hash -isnot [string] -or $hash -cnotmatch '\A[0-9A-Fa-f]{64}\z') { throw "No SHA-256 for $Path." }
        $hash.ToLowerInvariant()
    }

    $gitArgs = @('--no-optional-locks', '-C', $Root)
    $workTree = @(Invoke-CandidateQuery git @gitArgs rev-parse --show-toplevel)
    if ($workTree.Count -ne 1 -or ![IO.Path]::IsPathFullyQualified($workTree[0]) -or
        [IO.Path]::GetFullPath($workTree[0]) -cne $Root) { throw 'Candidate root is not the Git worktree root.' }
    $treeType = @(Invoke-CandidateQuery git @gitArgs cat-file -t $ExpectedTree)
    if ($treeType.Count -ne 1 -or ![string]::Equals($treeType[0], 'tree', [StringComparison]::Ordinal)) {
        throw 'ExpectedTree is not a Git tree.'
    }
    if (@(Invoke-CandidateQuery git @gitArgs diff --cached --quiet $ExpectedTree '--').Count -or
        @(Invoke-CandidateQuery git @gitArgs diff --quiet '--').Count) { throw 'Unexpected Git diff output.' }
    if (@(Invoke-CandidateQuery git @gitArgs ls-files --others '--' app/src wfd-helper/src tools/windows-e2e).Count) {
        throw 'Untracked candidate files.'
    }

    $manifestDigests = [Collections.Generic.Dictionary[string,string]]::new([StringComparer]::Ordinal)
    foreach ($line in (Get-Content -LiteralPath $ArtifactManifest)) {
        if ($line -cnotmatch '\A([0-9a-f]{64}) \*(\S+)\z' -or !$manifestDigests.TryAdd($Matches[2], $Matches[1])) {
            throw 'Malformed or duplicate entry in the artifact manifest.'
        }
    }
    $artifactPaths = [ordered]@{
        appSha256 = 'app/build/outputs/apk/debug/app-debug.apk'
        testSha256 = 'app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk'
        helperJarSha256 = 'wfd-helper/build/outputs/helper/mirax-helper.jar'
    }
    $artifactDigests = @{}
    foreach ($key in $artifactPaths.Keys) {
        $path = $artifactPaths[$key]
        $digest = Get-CandidateHash $path
        if (!$manifestDigests.ContainsKey($path) -or $digest -cne $manifestDigests[$path]) {
            throw "Artifact SHA-256 mismatch: $path."
        }
        $artifactDigests[$key] = $digest
    }
    if ($artifactDigests.appSha256 -ceq $artifactDigests.testSha256) { throw 'Expected distinct app and test APKs.' }

    [string[]]$paths = @(Get-ChildItem -LiteralPath "$Root/tools/windows-e2e" -File -Recurse -Force |
        Where-Object { $_.Extension -in '.ps1', '.py', '.xml' -and $_.Name -notlike '*.Tests.ps1' } |
        ForEach-Object { [IO.Path]::GetRelativePath($Root, $_.FullName).Replace('\','/') })
    if (!$paths.Count) { throw 'No Windows E2E observers.' }
    [Array]::Sort($paths, [StringComparer]::Ordinal)
    $observerDigests = [ordered]@{}
    foreach ($path in $paths) { $observerDigests.Add($path, (Get-CandidateHash $path)) }

    $adbArgs = @('-s', $Serial)
    $appPackage = 'me.trinitrix.mirax'
    $actual = @(Invoke-CandidateQuery adb @adbArgs get-serialno)
    if ($actual.Count -ne 1 -or ![string]::Equals($actual[0], $Serial, [StringComparison]::Ordinal)) { throw 'Unexpected device serial.' }
    if ($Cold) {
        $processes = @(Invoke-CandidateQuery adb @adbArgs shell ps -A -o NAME)
        if ($processes.Count -lt 2 -or ![string]::Equals($processes[0].Trim(), 'NAME', [StringComparison]::Ordinal)) {
            throw 'Unexpected process inventory.'
        }
        $names = @($processes[1..($processes.Count - 1)] | ForEach-Object { $_.Trim() })
        if ($names -cnotcontains 'system_server') { throw 'Unexpected process inventory.' }
        foreach ($name in $names) {
            if ($name -cmatch '\Ame\.trinitrix\.mirax(\.test)?(:|$)') { throw 'Unexpected running receiver process.' }
        }
    } else {
        $process = @(Invoke-CandidateQuery adb @adbArgs shell pidof $appPackage)
        if ($process.Count -ne 1 -or ![string]::Equals($process[0], $AppPid, [StringComparison]::Ordinal)) { throw 'Unexpected application PID.' }
    }
    $apkDigests = [ordered]@{ $appPackage = $artifactDigests.appSha256; "$appPackage.test" = $artifactDigests.testSha256 }
    $apkPaths = [Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
    foreach ($package in $apkDigests.Keys) {
        $reported = @(Invoke-CandidateQuery adb @adbArgs shell pm path $package)
        if ($reported.Count -ne 1 -or $reported[0] -cnotmatch '\Apackage:(/data/app/(?:[A-Za-z0-9_~=+-][A-Za-z0-9._~=+-]*/)+base\.apk)\z') {
            throw "No unique base APK for $package."
        }
        $apk = $Matches[1]
        if (!$apkPaths.Add($apk)) { throw "Duplicate installed base APK path for $package." }
        $remoteHash = @(Invoke-CandidateQuery adb @adbArgs shell sha256sum $apk)
        if ($remoteHash.Count -ne 1 -or ![string]::Equals($remoteHash[0], "$($apkDigests[$package])  $apk", [StringComparison]::Ordinal)) {
            throw "Installed APK SHA-256 mismatch: $package."
        }
    }

    if ($Cold) {
        $standardPath = 'tools/windows-e2e/standard.xml'
        if (!$observerDigests.Contains($standardPath)) { throw "No SHA-256 for $standardPath." }
        $remotePrefs = @(Invoke-CandidateQuery adb @adbArgs shell run-as $appPackage sha256sum shared_prefs/mirax_session.xml)
        $expectedPrefs = "$($observerDigests[$standardPath])  shared_prefs/mirax_session.xml"
        if ($remotePrefs.Count -ne 1 -or ![string]::Equals($remotePrefs[0], $expectedPrefs, [StringComparison]::Ordinal)) {
            throw 'Installed prefs SHA-256 mismatch: mirax_session.xml.'
        }
    }
    $xmlText = (Invoke-CandidateQuery adb @adbArgs shell run-as $appPackage cat shared_prefs/mirax_session.xml) -join "`n"
    $reader = [Xml.XmlReader]::Create([IO.StringReader]::new($xmlText))
    $prefs = [Xml.XmlDocument]::new()
    if ($CustomMode) { $prefs.PreserveWhitespace = $true }
    try { $prefs.Load($reader) }
    catch { throw [IO.InvalidDataException]::new('Invalid mirax_session.xml.', $_.Exception) }
    finally { $reader.Dispose() }
    $standardMode = '1280x720@30'
    $preferredMode = if ($CustomMode) { '1536x960@30' } else { $standardMode }
    $preferredCheck = "self::string[not(*) and .='$preferredMode']"
    $checks = [ordered]@{
        preferred_mode = $preferredCheck
        checked_standard_modes = "self::set[count(*)=1 and not(text()[normalize-space()]) and string[not(*) and .='$standardMode']]"
        auto_wm_size_on_connect = "self::boolean[@value='false' and not(*) and not(text()[normalize-space()])]"
        touch_enabled = "self::boolean[@value='true' and not(*) and not(text()[normalize-space()])]"
        picture_scale = "self::string[not(*) and .='PROPORTIONAL']"
        custom_modes = if ($CustomMode) { $preferredCheck } else { "self::string[not(*) and (.='' or .='$standardMode')]" }
    }
    foreach ($key in $checks.Keys) {
        $nodes = $prefs.SelectNodes("/map/*[@name='$key']")
        # Only the standard profile permits app defaults for these preferences.
        if (!$CustomMode -and !$nodes.Count -and $key -in 'touch_enabled', 'picture_scale', 'custom_modes') { continue }
        if ($nodes.Count -ne 1 -or $null -eq $nodes[0].SelectSingleNode($checks[$key])) {
            throw "Unexpected mirax_session.xml preference: $key."
        }
    }

    [ordered]@{
        serial = $Serial
        appPid = if ($Cold) { $null } else { [int]$AppPid }
        tree = $ExpectedTree
        appSha256 = $artifactDigests.appSha256
        testSha256 = $artifactDigests.testSha256
        helperJarSha256 = $artifactDigests.helperJarSha256
        sinkName = $SinkName
        observerSha256 = $observerDigests
    }
}
