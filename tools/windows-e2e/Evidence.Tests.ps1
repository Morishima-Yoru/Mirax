# Offline evidence sealing controls. Uses temp fixtures and stubbed replay/verifier only.
Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$PSStyle.OutputRendering = 'PlainText'
. "$PSScriptRoot/Evidence.ps1"

$script:checks = 0
function Assert-True([bool]$Condition, [string]$Message) {
    if (-not $Condition) { throw $Message }
    $script:checks++
}

function Assert-Rejected([scriptblock]$Action, [string]$Message) {
    $caught = $null
    try { & $Action } catch { $caught = $_ }
    Assert-True ($null -ne $caught) "Must reject: $Message"
}

$temp = [IO.Directory]::CreateTempSubdirectory('mirax-evidence-')
try {
    $rootDir = Join-Path $temp.FullName 'run'
    $null = New-Item -ItemType Directory -Path (Join-Path $rootDir 'panel'), (Join-Path $rootDir 'adb-helper') -Force
    [IO.File]::WriteAllText((Join-Path $rootDir 'b.txt'), 'bravo', [Text.UTF8Encoding]::new($false))
    [IO.File]::WriteAllText((Join-Path $rootDir 'panel/a.txt'), 'alpha', [Text.UTF8Encoding]::new($false))
    [IO.File]::WriteAllText((Join-Path $rootDir 'skip.log'), 'skip', [Text.UTF8Encoding]::new($false))
    [IO.File]::WriteAllText((Join-Path $rootDir 'adb-helper/start.log'), 'owner=HELPER', [Text.UTF8Encoding]::new($false))

    $map = Get-MiraxEvidenceDigestMap -RunDir $rootDir -Exclude @('skip.log')
    Assert-True ($map -is [Collections.Specialized.OrderedDictionary]) 'Digest map must be ordered.'
    Assert-True (($map.Keys -join ',') -ceq 'adb-helper/start.log,b.txt,panel/a.txt') 'Digest map keys must be sorted and exclude requested files.'
    Assert-True ($map['b.txt'] -ceq (Get-FileHash -LiteralPath (Join-Path $rootDir 'b.txt') -Algorithm SHA256).Hash.ToLowerInvariant()) 'Digest must match file hash.'
    Assert-True (!$map.Contains('skip.log')) 'Excluded file must not be sealed.'
    Assert-Rejected { Get-MiraxEvidenceDigestMap -RunDir (Join-Path $rootDir 'missing') } 'Missing run dir'

    $observer = [ordered]@{}
    foreach ($core in 'tools/windows-e2e/WindowsCast.ps1', 'tools/windows-e2e/Invoke-Retained.ps1',
        'tools/windows-e2e/Invoke-Leg.ps1', 'tools/windows-e2e/sink_ui.py') {
        $observer[$core] = 'a' * 64
    }
    $observer['tools/windows-e2e/standard.xml'] = 'b' * 64
    function New-BaseBinding {
        $observe = [ordered]@{}
        foreach ($key in $observer.Keys) { $observe[$key] = $observer[$key] }
        return [pscustomobject]@{
            serial = 'HA1CSQTM'
            appPid = [long]23787
            tree = 'c' * 40
            appSha256 = '1' * 64
            testSha256 = '2' * 64
            helperJarSha256 = '3' * 64
            sinkName = 'TrebleDroid vanilla'
            observerSha256 = [pscustomobject]$observe
            host = 'DESKTOP-2JHJLHH'
            profile = 'standard'
        }
    }
    $baseBinding = New-BaseBinding
    $binding = New-MiraxEvidenceBinding -BaseBinding $baseBinding -Commit ('d' * 40) -ArtifactManifestSha256 ('4' * 64)
    Assert-True ($binding.commit -ceq ('d' * 40) -and $binding.tree -ceq ('c' * 40) -and $binding.appPid -is [int] -and
        $binding.appPid -eq 23787) 'Binding must convert long appPid and preserve identity.'
    Assert-True ($binding.observerSha256['tools/windows-e2e/sink_ui.py'] -ceq ('a' * 64)) 'Binding must keep observer hashes.'
    $bad = New-BaseBinding
    $bad.tree = 'not-a-tree'
    Assert-Rejected { New-MiraxEvidenceBinding -BaseBinding $bad -Commit ('d' * 40) -ArtifactManifestSha256 ('4' * 64) } 'Bad tree'
    $bad = New-BaseBinding
    $bad.observerSha256 = [pscustomobject]@{ 'tools/windows-e2e/WindowsCast.ps1' = ('a' * 64) }
    Assert-Rejected { New-MiraxEvidenceBinding -BaseBinding $bad -Commit ('d' * 40) -ArtifactManifestSha256 ('4' * 64) } 'Missing core observers'
    Assert-Rejected { New-MiraxEvidenceBinding -BaseBinding $baseBinding -Commit 'bad' -ArtifactManifestSha256 ('4' * 64) } 'Bad commit'
    Assert-Rejected { New-MiraxEvidenceBinding -BaseBinding $baseBinding -Commit ('d' * 40) -ArtifactManifestSha256 'bad' } 'Bad manifest hash'

    # Full seal with stubbed commit, replay and verifier. Real file hashing and manifest accounting are exercised.
    $runDir = Join-Path $temp.FullName 'sealed'
    $null = New-Item -ItemType Directory -Path (Join-Path $runDir 'panel') -Force
    [IO.File]::WriteAllText((Join-Path $runDir 'artifacts.sha256'), "app`n", [Text.UTF8Encoding]::new($false))
    [IO.File]::WriteAllText((Join-Path $runDir 'candidate.json'), '{"serial":"HA1CSQTM"}', [Text.UTF8Encoding]::new($false))
    [IO.File]::WriteAllText((Join-Path $runDir 'panel/trace.tar'), 'trace', [Text.UTF8Encoding]::new($false))
    $pendingBinding = [ordered]@{
        serial = 'HA1CSQTM'; appPid = 23787; tree = ('c' * 40)
        appSha256 = ('1' * 64); testSha256 = ('2' * 64); helperJarSha256 = ('3' * 64)
        sinkName = 'TrebleDroid vanilla'; observerSha256 = $observer
        host = 'DESKTOP-2JHJLHH'; profile = 'standard'
    }
    $run = [ordered]@{
        preferredMode = [ordered]@{ width = 1280; height = 720; refreshHz = 30 }
        offer = @(); streamMode = $null; m3Query = $null; m4Selection = $null
        lpcmNegotiated = $false; dropObserved = $true; unexpectedDrop = $false
        markerAdvanced = $true; cornersIntact = $true
        panelEnd = [ordered]@{ projectionStopped = $true; inputStopped = $true; sinkReady = $true }
    }
    $pending = [ordered]@{
        binding = $pendingBinding
        options = [ordered]@{ customMode = $false; audioProbe = $false; inspectInput = $false; observeGroup = $true; observeOverlay = $false }
        legs = [ordered]@{
            panel = [ordered]@{ kind = 'retained'; sessionId = '01234567-89ab-4cde-8f01-23456789abcd';
                nonce = ('e' * 32); driverExit = 0; run = $run }
        }
    }
    [IO.File]::WriteAllText((Join-Path $runDir 'retained-pending.json'), ($pending | ConvertTo-Json -Depth 20), [Text.UTF8Encoding]::new($false))

    $script:replayCalls = [Collections.Generic.List[string]]::new()
    function Get-MiraxCandidateCommit { param([string]$Root) return ('d' * 40) }
    function Invoke-MiraxLegReplay {
        param([string]$Root, [string]$Name, [string]$RecordPath, [string]$VerdictPath, [string]$ErrorPath)
        $script:replayCalls.Add($Name)
        $record = Get-Content -LiteralPath $RecordPath -Raw | ConvertFrom-Json -DateKind String
        if ($record.binding.scenario -cnotin "retained-$Name", "discovery-$Name" -or $record.binding.serial -cne 'HA1CSQTM') {
            throw "Record binding missing: $($record.binding.scenario)/$Name/$($record.binding.serial)"
        }
        [IO.File]::WriteAllText($VerdictPath, '{"ruleVersion":1,"results":{}}', [Text.UTF8Encoding]::new($false))
        [IO.File]::WriteAllText($ErrorPath, '', [Text.UTF8Encoding]::new($false))
    }
    function Invoke-MiraxEvidenceVerifier {
        param([string]$RunDir)
        [IO.File]::WriteAllText((Join-Path $RunDir 'verdict.json'), '{"aggregate":"UNKNOWN"}', [Text.UTF8Encoding]::new($false))
    }
    $sealed = Seal-MiraxRunEvidence -Root $temp.FullName -RunDir $runDir -Kind 'windows-host-retained'
    Assert-True ($script:replayCalls.Count -eq 1 -and $script:replayCalls[0] -ceq 'panel') 'Replay must run once per leg.'
    Assert-True (!(Test-Path -LiteralPath (Join-Path $runDir 'retained-pending.json'))) 'Pending metadata must be removed before sealing.'
    $manifest = Get-Content -LiteralPath (Join-Path $runDir 'manifest.json') -Raw | ConvertFrom-Json -DateKind String
    Assert-True (($manifest.PSObject.Properties.Name -join ',') -ceq 'ruleVersion,kind,binding,options,evidence,records,verdicts,verdictErrors') 'Manifest shape.'
    Assert-True ($manifest.ruleVersion -eq 1 -and $manifest.kind -ceq 'windows-host-retained') 'Manifest identity.'
    Assert-True ($manifest.binding.commit -ceq ('d' * 40) -and $manifest.binding.tree -ceq ('c' * 40) -and
        $manifest.binding.artifactManifestSha256 -ceq (Get-FileHash -LiteralPath (Join-Path $runDir 'artifacts.sha256') -Algorithm SHA256).Hash.ToLowerInvariant()) 'Manifest binding.'
    Assert-True ($manifest.options.observeGroup -eq $true -and $manifest.options.customMode -eq $false) 'Manifest options.'
    Assert-True (!$manifest.evidence.PSObject.Properties.Name.Contains('manifest.json') -and
        !$manifest.evidence.PSObject.Properties.Name.Contains('verdict.json') -and
        !$manifest.evidence.PSObject.Properties.Name.Contains('panel.v1.json')) 'Outputs must not be listed as raw evidence.'
    Assert-True ($manifest.evidence.'panel/trace.tar' -ceq (Get-FileHash -LiteralPath (Join-Path $runDir 'panel/trace.tar') -Algorithm SHA256).Hash.ToLowerInvariant()) 'Evidence digest.'
    Assert-True ($manifest.records.'panel.v1.json' -ceq (Get-FileHash -LiteralPath (Join-Path $runDir 'panel.v1.json') -Algorithm SHA256).Hash.ToLowerInvariant()) 'Record digest.'
    Assert-True ($manifest.verdicts.'panel.verdict.json' -ceq (Get-FileHash -LiteralPath (Join-Path $runDir 'panel.verdict.json') -Algorithm SHA256).Hash.ToLowerInvariant()) 'Verdict digest.'
    Assert-True ($manifest.verdictErrors.'panel.verdict.err' -ceq (Get-FileHash -LiteralPath (Join-Path $runDir 'panel.verdict.err') -Algorithm SHA256).Hash.ToLowerInvariant()) 'Verdict error digest.'
    $record = Get-Content -LiteralPath (Join-Path $runDir 'panel.v1.json') -Raw | ConvertFrom-Json -DateKind String
    Assert-True ($record.ruleVersion -eq 1 -and $record.binding.scenario -ceq 'retained-panel' -and
        $record.binding.sessionId -ceq '01234567-89ab-4cde-8f01-23456789abcd' -and $record.binding.nonce -ceq ('e' * 32) -and
        $record.binding.driverExit -eq 0 -and $record.binding.observeGroup -eq $true -and
        $null -eq $record.binding.PSObject.Properties['observeOverlay']) 'Retained record binding.'
    Assert-True ($record.evidence.'panel/trace.tar' -ceq $manifest.evidence.'panel/trace.tar' -and
        $record.run.panelEnd.sinkReady -eq $true) 'Record must carry full evidence map and observations.'
    Assert-True ((Get-Content -LiteralPath (Join-Path $runDir 'verdict.json') -Raw).Trim() -ceq '{"aggregate":"UNKNOWN"}') 'Verifier output must be saved.'

    # Discovery legs carry no run or session, and only explicit switches add optional bindings.
    $discDir = Join-Path $temp.FullName 'discovery'
    $null = New-Item -ItemType Directory -Path $discDir -Force
    [IO.File]::WriteAllText((Join-Path $discDir 'artifacts.sha256'), "app`n", [Text.UTF8Encoding]::new($false))
    $pending2 = [ordered]@{
        binding = $pendingBinding
        options = [ordered]@{ customMode = $false; audioProbe = $false; inspectInput = $false; observeGroup = $false; observeOverlay = $false }
        legs = [ordered]@{
            panel = [ordered]@{ kind = 'discovery'; nonce = ('f' * 32); driverExit = 1 }
        }
    }
    [IO.File]::WriteAllText((Join-Path $discDir 'retained-pending.json'), ($pending2 | ConvertTo-Json -Depth 20), [Text.UTF8Encoding]::new($false))
    $null = Seal-MiraxRunEvidence -Root $temp.FullName -RunDir $discDir -Kind 'windows-retained'
    $record2 = Get-Content -LiteralPath (Join-Path $discDir 'panel.v1.json') -Raw | ConvertFrom-Json -DateKind String
    Assert-True ($record2.binding.scenario -ceq 'discovery-panel' -and $record2.binding.driverExit -eq 1 -and
        $null -eq $record2.binding.PSObject.Properties['sessionId'] -and
        $null -eq $record2.binding.PSObject.Properties['observeGroup'] -and
        $null -eq $record2.PSObject.Properties['run']) 'Discovery record must omit session and run.'

    # Parameter sets keep cold receiver isolation; deferred sealing is projection-only.
    $entry = Get-Command "$PSScriptRoot/Invoke-Retained.ps1"
    $deferSets = @($entry.ParameterSets | Where-Object { 'DeferSeal' -cin $_.Parameters.Name })
    Assert-True ($deferSets.Count -eq 1 -and $deferSets[0].Name -ceq 'Projection') 'DeferSeal must be projection-only.'
    $tokens = $errors = $null
    foreach ($file in 'Invoke-Retained.ps1', 'Invoke-HostE2e.ps1', 'Evidence.ps1') {
        $null = [Management.Automation.Language.Parser]::ParseFile((Join-Path $PSScriptRoot $file), [ref]$tokens, [ref]$errors)
        Assert-True ($errors.Count -eq 0) "Syntax errors in $file"
    }
    Write-Host "Host evidence: $script:checks checks passed"
} finally {
    Remove-Item -LiteralPath $temp.FullName -Recurse -Force -ErrorAction SilentlyContinue
}
