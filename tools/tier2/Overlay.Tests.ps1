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
& {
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
}

$png = [Convert]::FromHexString('89504E470D0A1A0A0000000D49484452000000010000000108060000001F15C48900000010494441547801010500FAFF000000000000050001647895380000000049454E44AE426082')

# Run just the real pattern block with in-memory processes and fake screens.
& {
    . "$PSScriptRoot/Measure-Link.ps1"
    . "$PSScriptRoot/InputObserver.ps1"
    Add-Type @'
using System;
public static class MiraxCastShortcut {
    public static IntPtr Window;
    public static IntPtr PatternWindow() => Window;
    public static int WTSGetActiveConsoleSessionId() => 1;
}
public static class MiraxCastWindows {
    public static bool IsWindowVisible(IntPtr h) => h == MiraxCastShortcut.Window;
    public static int OwnerId(IntPtr h) => 37;
}
public static class MiraxPatternCover {
    public static bool Covers(IntPtr h, int x, int y, int w, int height) => x == -1280 && y == -20 && w == 1280 && height == 720;
}
namespace Windows.Forms {
    public sealed class Screen {
        public static Screen FromHandle(IntPtr h) => new Screen();
        public bool Primary => false;
        public string DeviceName => @"\\.\DISPLAY4";
    }
}
'@
    function Add-Type($AssemblyName) { if ($AssemblyName -cne 'System.Windows.Forms') { throw 'Unexpected assembly' } }
    $body = $leg.Extent.Text
    $begin = $body.IndexOf("    `$script:phase = 'pattern'", [StringComparison]::Ordinal)
    $end = $body.IndexOf('    if ($AudioProbe) {', $begin, [StringComparison]::Ordinal)
    $runPattern = [scriptblock]::Create($body.Substring($begin, $end - $begin))
    $begin = $body.IndexOf("    `$script:phase = 'before-end'", $end, [StringComparison]::Ordinal)
    $end = $body.IndexOf("    `$script:phase = 'after-end'", $begin, [StringComparison]::Ordinal)
    $runEnd = [scriptblock]::Create($body.Substring($begin, $end - $begin))
    $check = $leg.Find({ param($node)
        $node -is [Management.Automation.Language.AssignmentStatementAst] -and $node.Left.Extent.Text -ceq '$check'
    }, $true).Right.Expression.ScriptBlock.GetScriptBlock()
    foreach ($name in 'Utc','DeviceState','Write-MiraxLegLink','Snapshot','Topology') {
        $definition = $leg.Find({ param($node)
            $node -is [Management.Automation.Language.FunctionDefinitionAst] -and $node.Name -ceq $name
        }, $true)
        . ([scriptblock]::Create($definition.Extent.Text))
    }
    $peer = '192.0.2.5'; $origin = '192.0.2.1'; $Serial = 'FIXTURE'; $AppPid = 42; $SinkName = 'Fixture'
    $focus = 'mCurrentFocus=Window{abc u0 me.trinitrix.mirax/.ui.projection.PictureActivity}'
    $phone = "$AppPid`n$focus`ngroupFormed: true isGroupOwner: false groupOwnerIpAddress: $origin`ncurState=GroupCreatedState`n inet $peer/24"
    $expectedScreen = '\\.\DISPLAY4'
    $top = @(
        'SCREEN name=\\.\DISPLAY1 primary=true bounds=0,0,1920,1080 work=0,0,1920,1040 bits=32',
        'SCREEN name=\\.\DISPLAY4 primary=false bounds=-1280,-20,1280,720 work=-1280,-20,1280,680 bits=32',
        ('AUDIO_TARGET monitorSha256=' + ('a' * 64)),
        "VERDICT result=CONFIRMED reason=ok miracastIdx=1 gdi=$expectedScreen screen=$expectedScreen primary=false count=2 clone=no"
    )
    $inspection = @{UibcToggleState='Off'}
    $Pattern = 'unused'; $nonce = 'fixture'; $captureDensity = 240
    function Assert-MiraxCastBookingCurrent($Binding) { if ($Binding -ne $booking) { throw 'Booking drift' } }
    function Sink($Query) {
        if ($Query -like 'pidof*') { return $phone }
        if ($Query -like 'dumpsys window*') { return $focus }
        if ($Query -notlike 'dumpsys SurfaceFlinger*') { throw 'Unexpected phone query' }
    }
    $EndPath = 'Windows'; $castArgs = @{}
    function pwsh {
        if ($args[-1] -cne '-ReadTopology') { throw 'Unexpected topology query' }
        $script:LASTEXITCODE = 0
        'TOPO fixture'
        $top
    }
    function Get-MiraxRetirementTopology { @{Path='fixture';Wired='fixture'} }
    function Open-ConnectedPane { $script:fixture.Dispatch.Add('picker') }
    function MarkClock {}
    function Invoke-MiraxConnectedCast($CheckLink, $Action) { $script:fixture.Dispatch.Add($Action) }
    function Get-MiraxLink([string]$Peer) {
        $script:fixture.Links++
        $rows = if ($fault -cne 'warm-drift' -and !($fault -ceq 'post-capture-loss' -and $script:fixture.FrameRead)) {
            @{LocalPort=7236;State='Established';LocalAddress=$origin;RemoteAddress=$Peer;OwningProcess=37;RemotePort=40000;
                CreationTimeUtc=$dispatch.ToString('o')}
        }
        [pscustomobject]@{Peer=$Peer;Sequence=$script:fixture.Links;FinishedUtc=(Utc);Connections=@($rows | Where-Object { $_ })}
    }
    function Get-MiraxInputObserverTopology {
        if ($fault -cin 'observer','observer-reap') { throw 'fixture topology unavailable' }
        "TOPO frame=$(++$script:fixture.Topologies)"
        $top
    }
    function Start-MiraxInputObserverProcess([string]$Peer) {
        $script:fixture.Starts++
        $pipe = [pscustomobject]@{Peer=$Peer;Requests=$script:fixture.Requests;Reply=$null}
        $pipe | Add-Member ScriptMethod WriteLineAsync {
            param($line)
            $this.Requests.Add($line)
            $this.Dispose()
            $this.Reply = [IO.StringReader]::new((Get-MiraxInputObserverReply $this.Peer $line) + "`n")
            [Threading.Tasks.Task]::CompletedTask
        }
        $pipe | Add-Member ScriptMethod FlushAsync { [Threading.Tasks.Task]::CompletedTask }
        $pipe | Add-Member ScriptMethod ReadAsync { param($buf,$index,$count) $this.Reply.ReadAsync($buf,$index,$count) }
        $pipe | Add-Member ScriptMethod Dispose { if ($this.Reply) { $this.Reply.Dispose(); $this.Reply = $null } }
        $child = [pscustomobject]@{HasExited=$false;Kills=0;Waits=0;Disposed=$false;CanReap=($fault -cnotin 'observer-reap','launch-reap');
            StandardInput=$pipe;StandardOutput=$pipe;StandardError=[IO.MemoryStream]::new()}
        $child.StandardError = [IO.StreamReader]::new($child.StandardError)
        $child | Add-Member ScriptMethod Kill { $this.Kills++; $this.HasExited = $this.CanReap }
        $child | Add-Member ScriptMethod WaitForExit { param($ms) $this.Waits++; $this.HasExited }
        $child | Add-Member ScriptMethod Dispose { $this.Disposed = $true }
        $script:fixture.Worker = $child
        $child
    }
    function Start-Process {
        $script:fixture.Launches++
        if ($ObserveOverlay -and ($script:fixture.Starts -ne 1 -or $script:fixture.Phones -ne 1 -or
            $script:fixture.Requests.Count -ne 1 -or $script:fixture.Requests[0] -cnotlike '* Link' -or
            $guard.Overlay -or $guard.Window -or $guard.ContainsKey('First'))) {
            throw 'Pattern launch did not follow one bounded, warmed Link'
        }
        if ($fault -cin 'launch','launch-reap') { throw 'fixture launch failed' }
        [MiraxCastShortcut]::Window = [IntPtr]123
        $job = [pscustomobject]@{Id=37;SessionId=1;ExitCode=0;HasExited=$false;Waits=0}
        $job | Add-Member ScriptMethod Refresh {}
        $job | Add-Member ScriptMethod WaitForExit { param($ms) $this.Waits++; [MiraxCastShortcut]::Window = [IntPtr]::Zero; $true }
        $script:fixture.Job = $job
        $job
    }
    function Start-Sleep {
        $script:fixture.Iterations++
        if ($script:fixture.Iterations -eq $limit) { $script:fixture.Job.HasExited = $true }
    }
    function adb { $script:LASTEXITCODE = 0; 'pattern frame' }
    function Test-MiraxPngFile($Path) { (Get-Content -LiteralPath $Path) -ceq 'pattern frame' }
    $started = [DateTime]::new(2026,12,12,10,20,0,[DateTimeKind]::Utc)
    function Start-MiraxInputRead($Tool, $Arguments) {
        if ($Tool -cne 'adb' -or ($Arguments[0..1] -join ',') -cne '-s,FIXTURE') { throw 'Unbound phone worker' }
        if ($Arguments[2] -ceq 'shell') {
            $mode = ''; $expire = $false
            $text = switch -Wildcard ($Arguments[-1]) {
                'pidof*' { $script:fixture.Phones++; $phone }
                'wm density' {
                    if ($fault -clike 'density-*') { $mode = $fault.Substring(8) }
                    'Physical density: 240'
                }
                'read -r up rest*' {
                    if (++$script:fixture.BootReads -eq 2) {
                        if ($fault -clike 'panel-*') { $mode = $fault.Substring(6) }
                        $expire = $fault -ceq 'pre-settings-expiry'
                    }
                    '443.20'
                }
                default { throw 'Unexpected bounded phone read' }
            }
            $reader = [pscustomobject]@{Id=4321;StartTime=$started;HasExited=$false;ExitCode=0;Kills=0;Disposed=$false;
                Mode=$mode;Clock=$legClock;Expire=$expire;Waits=[Collections.Generic.List[int]]::new();
                StandardOutput=[IO.StringReader]::new($text);StandardError=[IO.StringReader]::new('')}
            $reader | Add-Member ScriptMethod WaitForExit {
                param($ms)
                $this.Waits.Add($ms)
                if ($this.Mode -and !$this.Kills) { $this.Clock.ElapsedMilliseconds += 800 }
                $this.HasExited = !$this.Mode -or ($this.Kills -and $this.Mode -ceq 'reaped')
                $this.HasExited
            }
            $reader | Add-Member ScriptMethod Kill {
                $this.Kills++
                if ($this.Mode -ceq 'kill-error') { throw 'fixture read kill failed' }
            }
            $reader | Add-Member ScriptMethod Dispose {
                $this.StandardOutput.Dispose(); $this.StandardError.Dispose()
                $this.Disposed = $true; $this.Id = 0; $this.StartTime = [DateTime]::MinValue
                if ($this.Expire) { $this.Clock.ElapsedMilliseconds = 315000 }
            }
            if ($mode) { $legClock.ElapsedMilliseconds = 312500; $script:fixture.Stalled.Add($reader) }
            return $reader
        }
        if (($Arguments -join ',') -cne '-s,FIXTURE,exec-out,screencap,-p') { throw 'Unexpected capture' }
        $reader = [pscustomobject]@{HasExited=$false;ExitCode=0;
            StandardOutput=@{BaseStream=[IO.MemoryStream]::new($png)};StandardError=[IO.StringReader]::new('')}
        $reader | Add-Member ScriptMethod WaitForExit { param($ms) $script:fixture.FrameRead = $true; $this.HasExited = $true; $true }
        $reader | Add-Member ScriptMethod Dispose { $this.StandardOutput.BaseStream.Dispose(); $this.StandardError.Dispose() }
        $reader
    }
    function Invoke-MiraxOverlayUi($Guard, $Serial, $AppPid, $SinkName, $Dir, $VerifyLive, $CapturePanel) {
        $steps = [Collections.Generic.Queue[string]]::new()
        foreach ($action in 'open','settings','enable','collapse') {
            foreach ($event in 'ready','verified') { $steps.Enqueue((@{window=$focus;pid=$AppPid;$event=$action;checked=$true} | ConvertTo-Json -Compress)) }
        }
        $script:fixture.UiStarts++
        try {
            Invoke-MiraxOverlayPanel $Guard $AppPid -VerifyLive $VerifyLive -CapturePanel $CapturePanel -Read { $steps.Dequeue() } -Send {
                param($line)
                $script:fixture.Grants.Add($line.Split(' ')[1])
            }
        } finally {
            if ($fault -ceq 'panel-masked-unreaped') { $Guard.Lost = $true; throw 'fixture UI worker reap failed' }
        }
    }
    $readFailures = [Collections.Generic.List[string]]::new()
    foreach ($fault in 'ok','short','launch','warm-drift','observer','observer-reap','launch-reap','post-capture-loss','pre-settings-expiry','plain',
        'density-unreaped','panel-kill-error','panel-masked-unreaped','density-reaped','panel-reaped') {
        $script:fixture = @{Starts=0;Phones=0;Links=0;Topologies=0;BootReads=0;FrameRead=$false;Launches=0;Iterations=0;Worker=$null;Job=$null;UiStarts=0;
            Requests=[Collections.Generic.List[string]]::new();Grants=[Collections.Generic.List[string]]::new();
            Dispatch=[Collections.Generic.List[string]]::new();Stalled=[Collections.Generic.List[object]]::new()}
        $readCase = $fault -cmatch '^(?:density|panel)-'
        $ObserveOverlay = $fault -cne 'plain'
        $limit = if ($fault -cin 'short','plain') { 2 } else { 5 }
        $start = $dispatch = [DateTimeOffset]::UtcNow
        $booking = @{End=$start.AddMinutes(6)}
        $legClock = @{ElapsedMilliseconds=0}
        $script:bound = $null
        $temp = [IO.Directory]::CreateTempSubdirectory('mirax-overlay-leg-')
        try {
            $dir = $temp.FullName
            $failure = try {
                $null = & $runPattern
                if ($readCase) { $null = & $runEnd }
            } catch { $_.Exception }
            $expected = switch ($fault) {
                'launch' { 'fixture launch failed' }
                'warm-drift' { 'RTSP: lost or ambiguous control channel' }
                'observer' { 'Input: Topology observation failed during query (unavailable).' }
                'observer-reap' { 'Input: Topology observation failed during query; worker reap unconfirmed.' }
                'post-capture-loss' { 'RTSP: lost or ambiguous control channel' }
                'pre-settings-expiry' { 'Input: Topology observation budget exhausted before request.' }
            }
            if (!$readCase -and $fault -cne 'launch-reap' -and $failure.Message -cne $expected) {
                throw "${fault}: unexpected result '$($failure.Message)' (expected '$expected')"
            }
            $worker = $script:fixture.Worker
            if ($ObserveOverlay -and ($script:fixture.Starts -ne 1 -or $worker.Kills -ne 1 -or $worker.Waits -ne 1 -or
                $worker.Disposed -eq ($fault -cin 'observer-reap','launch-reap'))) { throw "${fault}: observer was not reaped once or its failed reap was retried" }
            if ($fault -ceq 'warm-drift' -and $script:fixture.Launches) { throw 'Launch after an unbound pre-pattern Link' }
            if ($fault -ceq 'launch-reap' -and ($failure -isnot [AggregateException] -or
                ($failure.InnerExceptions.Message -join '|') -cne 'fixture launch failed|Input: observer final reap was not confirmed.')) { throw 'Lost launch or cleanup error' }
            if ($fault -ceq 'observer-reap' -and ($failure.InnerException.InnerExceptions[0] -isnot [IO.IOException] -or
                $failure.InnerException.InnerExceptions[1].Message -cne 'Observer process did not exit.')) { throw 'Lost observation or cleanup error' }
            if ($script:fixture.Job -and $script:fixture.Job.Waits -ne 1) { throw "${fault}: pattern not reaped" }
            $sensors = @($script:fixture.Requests | ForEach-Object { ($_ -split ' ')[1] })
            $grants = $script:fixture.Grants -join ','
            if ($readCase) {
                $panel = $fault -clike 'panel-*'
                $reaped = $fault -clike '*-reaped'
                $masked = $fault -ceq 'panel-masked-unreaped'
                $killError = $fault -ceq 'panel-kill-error'
                $endActions = $script:fixture.Dispatch -join ','
                $expectedGrants = if ($panel) { 'open' } else { '' }
                $expectedEnd = if ($reaped) { 'picker,Disconnect' } else { '' }
                $expectedLinks = 6 + (4 * [int]$panel) + (2 * [int]$reaped)
                if ($grants -cne $expectedGrants -or $endActions -cne $expectedEnd -or
                    (Test-Path -LiteralPath "$dir/end-attempt.txt") -ne $reaped -or $script:fixture.Links -ne $expectedLinks -or
                    $script:fixture.UiStarts -ne [int]$panel -or $script:fixture.BootReads -ne (2 * [int]$panel) -or
                    (Test-Path -LiteralPath "$dir/overlay-captures.jsonl") -or $script:fixture.FrameRead -ne $panel) {
                    $readFailures.Add("${fault}: grants='$grants' post-pattern='$endActions' link-reads=$($script:fixture.Links)")
                }
                $read = $script:fixture.Stalled[0]
                if ($script:fixture.Stalled.Count -ne 1 -or $read.Kills -ne 1 -or !$read.Disposed -or $read.HasExited -ne $reaped -or
                    $read.Waits.Count -ne (2 - [int]$killError) -or $read.Waits[0] -notin 1..500 -or
                    (!$killError -and $read.Waits[1] -notin 1..1700)) { $readFailures.Add("${fault}: invalid bounded retirement") }
                $diagnostic = Get-Content -LiteralPath "$dir/overlay-error.log" -Raw
                $identity = "pid=4321 startUtc=$($started.ToString('o'))"
                $cleanupError = if ($killError) { 'fixture read kill failed' } else { 'Input: observation did not retire' }
                if ($reaped) {
                    if ($failure -or $diagnostic -cnotlike '*Input: adb observation timed out*' -or $diagnostic -clike '*pid=*') {
                        $readFailures.Add("${fault}: reaped timeout no longer nonfatal")
                    }
                } elseif ($diagnostic -cnotlike "*$identity*" -or $diagnostic -cnotlike "*$cleanupError*" -or
                    $diagnostic -cnotlike '*Input: adb observation timed out*' -or
                    ($masked -and $failure.Message -cne 'fixture UI worker reap failed') -or
                    (!$masked -and ($failure -isnot [AggregateException] -or $failure.InnerExceptions[0] -isnot [TimeoutException] -or
                        $failure.InnerExceptions[1].GetBaseException().Message -cne $cleanupError))) {
                    $readFailures.Add("${fault}: missing original worker identity or failure causes: $diagnostic")
                }
            } elseif ($fault -ceq 'ok') {
                $links = @(Get-Content -LiteralPath "$dir/links.jsonl" | ConvertFrom-Json -DateKind String)
                if (($sensors -join ',') -cne ('Link' + (',Topology,Link' * 11)) -or
                    @($script:fixture.Requests | Sort-Object -Unique).Count -ne 23 -or
                    ($links.Sample.Sequence -join ',') -cne ((1..$script:fixture.Links) -join ',') -or
                    $grants -cne 'open,settings,enable,collapse') { throw 'Lost a fresh reply or a separately guarded grant' }
            } elseif ($fault -cin 'post-capture-loss','pre-settings-expiry') {
                $published = Test-Path -LiteralPath "$dir/panel-open.png"
                if ($grants -cne 'open' -or !$script:fixture.FrameRead -or $published -eq ($fault -ceq 'post-capture-loss') -or
                    ($sensors -join ',') -cne ('Link' + (',Topology,Link' * 4)) -or
                    (Test-Path -LiteralPath "$dir/overlay-1.png")) { throw "${fault}: credited an unsafe capture, retried, or granted Settings" }
            } elseif ($grants -or ($fault -ceq 'plain' -and $script:fixture.Starts) -or
                ($fault -cin 'short','launch','warm-drift','launch-reap' -and ($sensors -join ',') -cne 'Link') -or
                ($fault -cin 'observer','observer-reap' -and ($sensors -join ',') -cne 'Link,Topology')) { throw "${fault}: unexpected observation or grant" }
        } finally { $temp.Delete($true) }
    }
    '10/10 pre-pattern reuse, fresh replies, early reap, and guarded Settings controls'
    if ($readFailures.Count) { throw ($readFailures -join "`n") }
    '5/5 bounded read timeout and retirement controls'
}

# Save-MiraxOverlayFrame pins the capture display only when one was resolved.
& {
    $guard = @{Overlay=$true;Watch=@{ElapsedMilliseconds=1000};Clock=@{ElapsedMilliseconds=0};BudgetMs=360000;EndUtc=[DateTimeOffset]::UtcNow.AddMinutes(6);Target=@{Screen='fixture'};Hwnd=[IntPtr]::Zero;Pattern=@{Id=1};Window='w';Dpi=240}
    $cases = @(
        @{Id='4630947175568309891';ExpectPinned=$true}
        @{Id=$null;ExpectPinned=$false}
        @{Id='';ExpectPinned=$false}
    )
    foreach ($case in $cases) {
        $source = [IO.MemoryStream]::new($png)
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
