# Offline only: model the guarded phone-side conversation without dispatching input.
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot/Retained.ps1"
. "$PSScriptRoot/Overlay.ps1"

function Test-Panel([string]$Fault) {
    $guard = @{Clock=@{ElapsedMilliseconds=0};BudgetMs=100000;EndUtc=[DateTimeOffset]::UtcNow.AddMinutes(2);Window='original'}
    $steps = 'open','settings','enable','collapse'
    $requests = [Collections.Generic.Queue[string]]::new()
    $actions = [Collections.Generic.List[string]]::new()
    foreach ($step in $steps) {
        $row = @{pid=42;window='original';ready=$step}
        if ($Fault -eq 'pid' -and $step -eq 'enable') { $row.pid++ }
        if ($Fault -eq 'window' -and $step -eq 'settings') { $row.window='other' }
        if ($Fault -eq 'order' -and $step -eq 'open') { $row.ready='collapse' }
        $requests.Enqueue(($row | ConvertTo-Json -Compress))
        $requests.Enqueue((@{pid=42;window='original';verified=$step;checked=($Fault -ne 'unchecked')} | ConvertTo-Json -Compress))
    }
    $failure = $false
    try {
        Invoke-MiraxOverlayPanel $guard 42 -Read { $requests.Dequeue() } -Send {
            param($line)
            if ($line -cnotmatch '^GO ([a-z]+) [0-9]{13}$') { throw 'Bad message' }
            $actions.Add($Matches[1])
        } -VerifyLive {
            if ($Fault -eq 'expired') { $guard.Clock.ElapsedMilliseconds=55001 }
            if ($Fault -eq 'lost' -and $actions.Contains('enable')) { throw 'RTSP: dropped' }
            $actions.Add('check')
        } -CapturePanel { $actions.Add('panel') }
    } catch { $failure = $true }
    if ($failure -ne [bool]$Fault) { throw "Wrong disposition: $Fault" }
    return $actions -join ','
}
if ((Test-Panel '') -cne 'check,open,panel,check,settings,check,enable,check,collapse') { throw 'Ordering' }
if ((Test-Panel 'order') -ne '' -or (Test-Panel 'expired') -ne 'check') { throw 'Stale grant' }
if ((Test-Panel 'window') -ne 'check,open' -or (Test-Panel 'pid') -ne 'check,open,panel,check,settings') { throw 'Wrong owner' }
foreach ($fault in 'lost','unchecked') {
    if ((Test-Panel $fault) -ne 'check,open,panel,check,settings,check,enable') { throw "Unsafe collapse: $fault" }
}
'7/7 guarded panel controls'

$guard = @{Overlay=$true;Watch=@{ElapsedMilliseconds=54000};Clock=@{ElapsedMilliseconds=0};BudgetMs=360000;EndUtc=[DateTimeOffset]::UtcNow.AddMinutes(6)}
if ((Get-MiraxInputWait $guard) -ne 0) { throw 'Dispatch beyond the pattern guard' }
$guard.Watch.ElapsedMilliseconds = 53100
if ((Get-MiraxInputWait $guard) -ne 900) { throw 'Did not reserve pattern retirement time' }
'2/2 pattern deadline controls'

# A blocked screencap has to return its worker within the same observation budget.
& {
    $guard.Watch.ElapsedMilliseconds = 51000
    $fake = [pscustomobject]@{Waits=[Collections.Generic.List[int]]::new();HasExited=$false;Disposed=$false;
        StandardOutput=@{BaseStream=[IO.MemoryStream]::new()};StandardError=[IO.StringReader]::new('')}
    $fake | Add-Member ScriptMethod WaitForExit { param($ms) $this.Waits.Add($ms); $this.HasExited }
    $fake | Add-Member ScriptMethod Kill { $this.HasExited=$true }
    $fake | Add-Member ScriptMethod Dispose { $this.Disposed=$true }
    function Invoke-MiraxInputRead { '443.20' }
    function Start-MiraxInputRead { $fake }
    try { Save-MiraxOverlayFrame $guard 'phone' 'unused' 'fixture' {}; throw 'Accepted timeout' }
    catch { if ($_.Exception.Message -cne 'Overlay: screen capture failed') { throw } }
    if (!$fake.Disposed -or !$fake.HasExited -or $fake.Waits.Count -ne 2 -or
        $fake.Waits[0] -notin 1..1000 -or $fake.Waits[1] -notin 1..2000) { throw 'Capture consumed its reap reserve' }
    $cycle = @{ElapsedMilliseconds=7180}
    $guard.Watch.ElapsedMilliseconds = 22000
    if ((Get-MiraxOverlayWait $guard $cycle) -or (Get-MiraxOverlayWait $guard $cycle 0) -ne 820) { throw 'Read restarted its deadline' }
    $guard.Watch.ElapsedMilliseconds = 53900
    if ((Get-MiraxOverlayWait $guard $cycle 0) -ne 100) { throw 'Reap exceeded pattern deadline' }
}
'3/3 worker retirement controls'

# Run the actual caller's guard against fake sensors; never execute the Cast script.
$tokens = $parseErrors = $null
$leg = [Management.Automation.Language.Parser]::ParseFile("$PSScriptRoot/Invoke-Leg.ps1", [ref]$tokens, [ref]$parseErrors)
if ($parseErrors) { throw $parseErrors[0] }
$assignment = $leg.Find({ param($node)
    $node -is [Management.Automation.Language.AssignmentStatementAst] -and $node.Left.Extent.Text -ceq '$verifyOverlay'
}, $true)
$live = $assignment.Right.Expression.ScriptBlock.GetScriptBlock()
function Topology { 'monitor' }
function Get-MiraxInputScreen { if ($fault -eq 'output') { throw 'output' } }
function Assert-MiraxOverlayWindow { if ($fault -eq 'window') { throw 'window' } }
$check = { if ($fault -eq 'link') { throw 'link' } }
foreach ($fault in 'output','window','link') {
    $guard = @{Lost=$false;Count=0}
    try { & $live; throw 'missed guard' } catch { if ($_.Exception.Message -ne $fault) { throw } }
    if (!$guard.Lost) { throw "A $fault mismatch must stop the leg" }
}
'3/3 binding losses halt the leg'

# Start the observer on the bound link instead of charging worker and QDC startup to one read.
$observed = [Collections.Generic.List[string]]::new()
$guard = @{Lost=$false;Count=0}
function Topology { $observed.Add('qdc'); 'monitor' }
function Assert-MiraxOverlayWindow { $observed.Add('window') }
$check = { $observed.Add('link') }
& $live
& $live
if (($observed -join ',') -cne 'link,qdc,link,window,qdc,link,window') { throw 'Cold QDC or missing fresh check' }
'1/1 bound observer startup order'

# Save-MiraxOverlayFrame pins the capture display only when one was resolved.
& {
    $guard = @{Overlay=$true;Watch=@{ElapsedMilliseconds=1000};Clock=@{ElapsedMilliseconds=0};BudgetMs=360000;EndUtc=[DateTimeOffset]::UtcNow.AddMinutes(6);Target=@{Screen='fixture'};Hwnd=[IntPtr]::Zero;Pattern=@{Id=1};Window='w';Dpi=240}
    $cases = @(
        @{Id='4630947175568309891';ExpectPinned=$true}
        @{Id=$null;ExpectPinned=$false}
        @{Id='';ExpectPinned=$false}
    )
    foreach ($case in $cases) {
        $source = [IO.MemoryStream]::new()
        $bitmap = [Drawing.Bitmap]::new(2, 2)
        try { $bitmap.Save($source, [Drawing.Imaging.ImageFormat]::Png) } finally { $bitmap.Dispose() }
        $source.Position = 0
        $fake = [pscustomobject]@{HasExited=$false;Disposed=$false;ExitCode=0;
            StandardOutput=@{BaseStream=$source};StandardError=[IO.StringReader]::new('')}
        $fake | Add-Member ScriptMethod WaitForExit { param($ms) $this.HasExited=$true; $true }
        $fake | Add-Member ScriptMethod Kill { $this.HasExited=$true }
        $fake | Add-Member ScriptMethod Dispose { $this.Disposed=$true }
        function Invoke-MiraxInputRead { '443.20' }
        function Start-MiraxInputRead {
            param($tool, $argv)
            $script:seenArgs = @($argv)
            $fake
        }
        $tmpDir = Join-Path ([IO.Path]::GetTempPath()) ("mirax-overlay-" + [Guid]::NewGuid().ToString('N'))
        New-Item -ItemType Directory -Path $tmpDir | Out-Null
        try {
            Save-MiraxOverlayFrame $guard 'phone' $tmpDir 'fixture' {} -CaptureDisplayId $case.Id
            if (-not (Test-Path -LiteralPath "$tmpDir/fixture.png")) { throw 'Overlay frame did not save the PNG file' }
            $saved = [IO.File]::ReadAllBytes("$tmpDir/fixture.png")
            if (-not (Test-MiraxPngBytes $saved)) { throw 'Saved overlay frame is not a PNG' }
            $row = Get-Content -LiteralPath "$tmpDir/overlay-captures.jsonl" -Raw | ConvertFrom-Json
            if ($row.Name -cne 'fixture' -or $row.Screen -cne 'fixture') { throw 'Overlay capture row does not match the frame' }
            $argsText = $script:seenArgs -join ' '
            $hasD = ($script:seenArgs -contains '-d')
            if ($case.ExpectPinned) {
                if (-not $hasD -or $argsText -notmatch ('-d ' + [regex]::Escape($case.Id))) { throw "Pinned capture missing -d: $argsText" }
            } elseif ($hasD) { throw "Unpinned capture unexpectedly carries -d: $argsText" }
        } finally {
            $source.Dispose()
            if (Test-Path -LiteralPath $tmpDir) { Remove-Item -Recurse -Force -LiteralPath $tmpDir }
        }
    }
}
'3/3 overlay capture pinning controls'
