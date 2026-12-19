# Seal Windows E2E run evidence and invoke the standalone offline verifier.

function Get-MiraxEvidenceFileSha256([string]$Path) {
    $hash = (Get-FileHash -LiteralPath $Path -Algorithm SHA256).Hash.ToLowerInvariant()
    if ($hash -cnotmatch '\A[0-9a-f]{64}\z') { throw "Invalid SHA-256 for $Path" }
    return $hash
}

function Get-MiraxEvidenceDigestMap {
    param(
        [Parameter(Mandatory)][string]$RunDir,
        [string[]]$Exclude = @()
    )
    if ([string]::IsNullOrWhiteSpace($RunDir) -or -not (Test-Path -LiteralPath $RunDir -PathType Container)) {
        throw 'Evidence run directory is missing'
    }
    $full = [IO.Path]::TrimEndingDirectorySeparator((Resolve-Path -LiteralPath $RunDir).Path)
    $excluded = [Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
    foreach ($entry in $Exclude) {
        if (![string]::IsNullOrWhiteSpace($entry)) { $null = $excluded.Add(($entry -replace '\\', '/')) }
    }
    $files = [Collections.Generic.List[string]]::new()
    foreach ($item in @(Get-ChildItem -LiteralPath $full -Recurse -Force)) {
        if ($item.Attributes -band [IO.FileAttributes]::ReparsePoint) {
            throw "Evidence contains a link: $($item.Name)"
        }
        if ($item.PSIsContainer) { continue }
        $relative = [IO.Path]::GetRelativePath($full, $item.FullName).Replace('\', '/')
        if (!$excluded.Contains($relative)) { $files.Add($relative) }
    }
    [string[]]$paths = $files.ToArray()
    [Array]::Sort($paths, [StringComparer]::Ordinal)
    $map = [ordered]@{}
    foreach ($path in $paths) {
        $map[$path] = Get-MiraxEvidenceFileSha256 -Path (Join-Path $full $path)
    }
    return $map
}

function Get-MiraxCandidateCommit {
    param([Parameter(Mandatory)][string]$Root)
    $ErrorActionPreference = 'Stop'
    $PSNativeCommandUseErrorActionPreference = $false
    $lines = @(& git --no-optional-locks -C $Root rev-parse --verify HEAD 2>&1)
    if ($LASTEXITCODE -ne 0 -or $lines.Count -ne 1 -or [string]$lines[0] -cnotmatch '\A[0-9a-f]{40}\z') {
        throw 'Candidate commit is unavailable'
    }
    return [string]$lines[0]
}

function New-MiraxEvidenceBinding {
    param(
        [Parameter(Mandatory)]$BaseBinding,
        [Parameter(Mandatory)][string]$Commit,
        [Parameter(Mandatory)][string]$ArtifactManifestSha256
    )
    if ($Commit -cnotmatch '\A[0-9a-f]{40}\z' -or $ArtifactManifestSha256 -cnotmatch '\A[0-9a-f]{64}\z') {
        throw 'Invalid evidence binding identity'
    }
    $fields = [ordered]@{}
    foreach ($property in $BaseBinding.PSObject.Properties) { $fields[$property.Name] = $property.Value }
    foreach ($key in 'serial', 'appPid', 'tree', 'host', 'sinkName', 'profile', 'appSha256', 'testSha256', 'helperJarSha256', 'observerSha256') {
        if (!$fields.Contains($key)) { throw "Missing binding field: $key" }
    }
    $tree = [string]$fields['tree']
    $profile = [string]$fields['profile']
    $serial = [string]$fields['serial']
    if ($tree -cnotmatch '\A[0-9a-f]{40}\z' -or $profile -cnotin 'standard', 'custom' -or
        $serial -cnotmatch '\A[A-Za-z0-9]+\z' -or $fields['appPid'] -isnot [ValueType] -or
        [string]$fields['appPid'] -cnotmatch '\A[1-9][0-9]{0,9}\z' -or [long]$fields['appPid'] -gt [int]::MaxValue) {
        throw 'Invalid evidence binding identity'
    }
    $appPid = [int]$fields['appPid']
    foreach ($key in 'appSha256', 'testSha256', 'helperJarSha256') {
        if ([string]$fields[$key] -cnotmatch '\A[0-9a-f]{64}\z') { throw "Invalid binding hash: $key" }
    }
    $observers = [ordered]@{}
    foreach ($property in $fields['observerSha256'].PSObject.Properties) {
        if ($property.Value -cnotmatch '\A[0-9a-f]{64}\z') { throw 'Invalid observer hash' }
        $observers[$property.Name] = [string]$property.Value
    }
    if ($observers.Count -lt 4) { throw 'Missing core observer hashes' }
    foreach ($core in 'tools/windows-e2e/WindowsCast.ps1', 'tools/windows-e2e/Invoke-Retained.ps1',
        'tools/windows-e2e/Invoke-Leg.ps1', 'tools/windows-e2e/sink_ui.py') {
        if (!$observers.Contains($core)) { throw "Missing observer hash: $core" }
    }
    return [ordered]@{
        commit = $Commit
        tree = $tree
        host = [string]$fields['host']
        serial = $serial
        sinkName = [string]$fields['sinkName']
        profile = $profile
        appPid = $appPid
        appSha256 = [string]$fields['appSha256']
        testSha256 = [string]$fields['testSha256']
        helperJarSha256 = [string]$fields['helperJarSha256']
        artifactManifestSha256 = $ArtifactManifestSha256
        observerSha256 = $observers
    }
}

function Invoke-MiraxLegReplay {
    param(
        [Parameter(Mandatory)][string]$Root,
        [Parameter(Mandatory)][string]$Name,
        [Parameter(Mandatory)][string]$RecordPath,
        [Parameter(Mandatory)][string]$VerdictPath,
        [Parameter(Mandatory)][string]$ErrorPath
    )
    $ErrorActionPreference = 'Stop'
    $PSNativeCommandUseErrorActionPreference = $false
    & "$Root/gradlew.bat" -p $Root -q :app:replayWindowsE2e "-PwindowsE2eRecord=$RecordPath" --offline --stacktrace --console plain 1> $VerdictPath 2> $ErrorPath
    if ($LASTEXITCODE) { throw "Verdict runner failed for $Name" }
}

function Invoke-MiraxEvidenceVerifier {
    param([Parameter(Mandatory)][string]$RunDir)
    $ErrorActionPreference = 'Stop'
    $start = [Diagnostics.ProcessStartInfo]::new('python')
    $start.ArgumentList.Add("$PSScriptRoot/verify_evidence.py")
    $start.ArgumentList.Add($RunDir)
    $start.UseShellExecute = $false
    $start.RedirectStandardOutput = $true
    $start.RedirectStandardError = $true
    $start.StandardOutputEncoding = [Text.UTF8Encoding]::new($false)
    $start.StandardErrorEncoding = [Text.UTF8Encoding]::new($false)
    $process = [Diagnostics.Process]::Start($start)
    try {
        $stdout = $process.StandardOutput.ReadToEnd()
        $stderr = $process.StandardError.ReadToEnd()
        if (-not $process.WaitForExit(120000)) {
            try { $process.Kill($true) } catch { Write-Warning $_ }
            throw 'Evidence verification timed out'
        }
        if ($process.ExitCode -ne 0) {
            throw "Evidence verification failed (exit $($process.ExitCode)): $($stderr.Trim())"
        }
    } finally {
        $process.Dispose()
    }
    $text = $stdout.TrimEnd()
    if ($text.Length -eq 0) { throw 'Evidence verification produced no verdict' }
    [IO.File]::WriteAllText((Join-Path $RunDir 'verdict.json'), $text + "`n", [Text.UTF8Encoding]::new($false))
}

function Seal-MiraxRunEvidence {
    param(
        [Parameter(Mandatory)][string]$Root,
        [Parameter(Mandatory)][string]$RunDir,
        [Parameter(Mandatory)][ValidateSet('windows-retained', 'windows-host-retained')][string]$Kind
    )
    $ErrorActionPreference = 'Stop'
    $rootFull = [IO.Path]::TrimEndingDirectorySeparator((Resolve-Path -LiteralPath $Root).Path)
    $runFull = [IO.Path]::TrimEndingDirectorySeparator((Resolve-Path -LiteralPath $RunDir).Path)
    $pendingPath = Join-Path $runFull 'retained-pending.json'
    if (-not (Test-Path -LiteralPath $pendingPath -PathType Leaf)) { throw 'Missing retained evidence metadata' }
    try {
        $pending = Get-Content -LiteralPath $pendingPath -Raw | ConvertFrom-Json -DateKind String
    } finally {
        Remove-Item -LiteralPath $pendingPath -Force -ErrorAction SilentlyContinue
    }
    if ($null -eq $pending.binding -or $null -eq $pending.options -or $null -eq $pending.legs) {
        throw 'Malformed retained evidence metadata'
    }
    $options = [ordered]@{
        customMode = [bool]$pending.options.customMode
        audioProbe = [bool]$pending.options.audioProbe
        inspectInput = [bool]$pending.options.inspectInput
        observeGroup = [bool]$pending.options.observeGroup
        observeOverlay = [bool]$pending.options.observeOverlay
    }
    $artifactManifest = Join-Path $runFull 'artifacts.sha256'
    if (-not (Test-Path -LiteralPath $artifactManifest -PathType Leaf)) { throw 'Missing artifacts.sha256' }
    $artifactSha = Get-MiraxEvidenceFileSha256 -Path $artifactManifest
    $commit = Get-MiraxCandidateCommit -Root $rootFull
    $manifestBinding = New-MiraxEvidenceBinding -BaseBinding $pending.binding -Commit $commit -ArtifactManifestSha256 $artifactSha

    $legs = [Collections.Generic.List[object]]::new()
    foreach ($property in $pending.legs.PSObject.Properties) {
        if ($property.Name -cnotin 'panel', 'windows', 'readiness') { throw "Unexpected leg: $($property.Name)" }
        $legs.Add([pscustomobject]@{ Name = [string]$property.Name; Value = $property.Value })
    }
    $excluded = [Collections.Generic.List[string]]::new()
    foreach ($item in 'manifest.json', 'verdict.json') { $excluded.Add($item) }
    foreach ($leg in $legs) {
        foreach ($suffix in '.v1.json', '.verdict.json', '.verdict.err') { $excluded.Add("$($leg.Name)$suffix") }
    }
    $evidence = Get-MiraxEvidenceDigestMap -RunDir $runFull -Exclude $excluded.ToArray()
    if (!$evidence.Contains('artifacts.sha256') -or $evidence['artifacts.sha256'] -cne $artifactSha) {
        throw 'Artifact manifest is not sealed evidence'
    }

    $records = [ordered]@{}
    $verdicts = [ordered]@{}
    $verdictErrors = [ordered]@{}
    foreach ($leg in $legs) {
        $name = $leg.Name
        $entry = $leg.Value
        $bound = [ordered]@{}
        foreach ($property in $pending.binding.PSObject.Properties) { $bound[$property.Name] = $property.Value }
        $driverExit = $entry.driverExit
        if ($driverExit -isnot [int]) {
            if ($null -ne $driverExit -and [string]$driverExit -cmatch '\A-?[0-9]+\z') {
                $driverExit = [int]$driverExit
            } else {
                throw "Invalid driver exit for $name"
            }
        }
        $legKind = [string]$entry.kind
        if ($legKind -ceq 'discovery') {
            if ($driverExit -eq 0 -or [string]$entry.nonce -cnotmatch '\A[0-9a-f]{32}\z') {
                throw "Invalid discovery leg: $name"
            }
            $bound['scenario'] = "discovery-$name"
            $bound['nonce'] = [string]$entry.nonce
            $bound['driverExit'] = $driverExit
            $record = [ordered]@{ ruleVersion = 1; binding = $bound; evidence = $evidence }
        } elseif ($legKind -ceq 'retained') {
            if ([string]$entry.sessionId -cnotmatch '\A[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\z' -or
                [string]$entry.nonce -cnotmatch '\A[0-9a-f]{32}\z' -or $null -eq $entry.run) {
                throw "Invalid retained leg: $name"
            }
            $bound['scenario'] = "retained-$name"
            $bound['sessionId'] = [string]$entry.sessionId
            $bound['nonce'] = [string]$entry.nonce
            $bound['driverExit'] = $driverExit
            if ($options.observeGroup -and $name -ceq 'panel') { $bound['observeGroup'] = $true }
            if ($options.observeOverlay -and $name -ceq 'readiness') { $bound['observeOverlay'] = $true }
            $record = [ordered]@{ ruleVersion = 1; binding = $bound; evidence = $evidence; run = $entry.run }
        } else { throw "Unexpected leg kind for $name" }
        $recordPath = Join-Path $runFull "$name.v1.json"
        $recordJson = ($record | ConvertTo-Json -Depth 20).Replace("`r`n", "`n")
        [IO.File]::WriteAllText($recordPath, $recordJson, [Text.UTF8Encoding]::new($false))
        $records["$name.v1.json"] = Get-MiraxEvidenceFileSha256 -Path $recordPath
        $verdictPath = Join-Path $runFull "$name.verdict.json"
        $errorPath = Join-Path $runFull "$name.verdict.err"
        Invoke-MiraxLegReplay -Root $rootFull -Name $name -RecordPath $recordPath -VerdictPath $verdictPath -ErrorPath $errorPath
        if (-not (Test-Path -LiteralPath $verdictPath -PathType Leaf) -or -not (Test-Path -LiteralPath $errorPath -PathType Leaf)) {
            throw "Missing replay outputs for $name"
        }
        $verdicts["$name.verdict.json"] = Get-MiraxEvidenceFileSha256 -Path $verdictPath
        $verdictErrors["$name.verdict.err"] = Get-MiraxEvidenceFileSha256 -Path $errorPath
    }

    $manifest = [ordered]@{
        ruleVersion = 1
        kind = $Kind
        binding = $manifestBinding
        options = $options
        evidence = $evidence
        records = $records
        verdicts = $verdicts
        verdictErrors = $verdictErrors
    }
    $manifestPath = Join-Path $runFull 'manifest.json'
    [IO.File]::WriteAllText($manifestPath, ($manifest | ConvertTo-Json -Depth 20).Replace("`r`n", "`n"), [Text.UTF8Encoding]::new($false))
    Invoke-MiraxEvidenceVerifier -RunDir $runFull
    return [pscustomobject]@{ Manifest = $manifestPath; Verdict = (Join-Path $runFull 'verdict.json'); Legs = $legs.Count }
}
