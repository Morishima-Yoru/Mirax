# One retained-pair leg. The caller owns the clean install, launch, radio and final cleanup.
param(
    [Parameter(Mandatory)][string]$Serial,
    [Parameter(Mandatory)][string]$SinkName,
    [Parameter(Mandatory)][int]$AppPid,
    [Parameter(Mandatory)][string]$SourceHost,
    [Parameter(Mandatory)][ValidateSet('Panel','Windows')][string]$EndPath,
    [switch]$AudioProbe,
    [switch]$InspectInput,
    [switch]$ObserveGroup,
    [switch]$ObserveOverlay,
    [Parameter(Mandatory)][string]$RunDir
)
$ErrorActionPreference = 'Stop'
$PSStyle.OutputRendering = 'PlainText'
[Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
$Pattern = "$PSScriptRoot/Show-WindowsPattern.ps1"
. "$PSScriptRoot/WindowsCast.ps1"
. "$PSScriptRoot/Measure-Link.ps1"
. "$PSScriptRoot/ConnectedCast.ps1"
. "$PSScriptRoot/Retained.ps1"
. "$PSScriptRoot/RotationOwner.ps1"
. "$PSScriptRoot/InputObserver.ps1"
if ($InspectInput -and ($AudioProbe -or $EndPath -ne 'Panel')) { throw 'InspectInput requires the first leg without audio' }
if ($ObserveOverlay) {
    if ($EndPath -ne 'Windows' -or $AudioProbe -or $ObserveGroup -or $InspectInput) { throw 'Unexpected overlay profile' }
    . "$PSScriptRoot/Overlay.ps1"
    Initialize-MiraxOverlayWindow
}
if ($ObserveGroup) {
    if ($InspectInput -or $EndPath -ne 'Panel') { throw 'ObserveGroup requires the first leg without input inspection' }
    . "$PSScriptRoot/GroupSnapshot.ps1"
    . "$PSScriptRoot/Receipt.ps1"
    $groupSamples = [ordered]@{}
}
$dir = (New-Item -ItemType Directory -Path $RunDir -ErrorAction Stop).FullName
$pkg = 'me.trinitrix.mirax'
$actual = adb -s $Serial get-serialno
if ($LASTEXITCODE -or $actual -cne $Serial -or $Serial -notmatch '^[A-Za-z0-9]+$' -or $AppPid -le 0) { throw 'Unexpected sink' }
$legClock = [Diagnostics.Stopwatch]::StartNew()
$start = [DateTimeOffset]::UtcNow
$booking = @{Host=$SourceHost; Serial=$Serial; SinkName=$SinkName; Start=$start; End=$start.AddMinutes(6)}
$castArgs = @{Reservation=$booking; ActualSerial=$actual; TargetName=$SinkName}
$null = Copy-MiraxCastBooking $booking $actual $SinkName
Initialize-CastShortcut
$session = (Get-Process -Id $PID).SessionId
if ($session -ne [MiraxCastShortcut]::WTSGetActiveConsoleSessionId() -or (Get-Process LogonUI -ErrorAction SilentlyContinue | Where-Object SessionId -eq $session)) { throw 'Console unavailable' }
$booking | ConvertTo-Json > "$dir/binding.json"
function Utc { [DateTimeOffset]::UtcNow.ToString('o') }
function Sink([string]$Command) {
    $text = adb -s $Serial shell $Command
    if ($LASTEXITCODE) { throw "Sink query failed: $Command" }
    return ($text -join "`n").Trim()
}
function Ui($Step, $Capture = $Step) {
    uv run --offline --no-project --python 3.14 --with uiautomator2==3.10.2 python "$PSScriptRoot/sink_ui.py" $Serial $AppPid $SinkName $Step | Tee-Object -FilePath "$dir/$Capture.jsonl"
    if ($LASTEXITCODE) { throw "Sink action not confirmed: $Step" }
}
function Get-MiraxLogBuffer {
    $line = @(adb -s $Serial logcat -b main -g)
    if ($LASTEXITCODE -or $line.Count -ne 1 -or $line[0] -cnotmatch '^main: ring buffer is (\d+) (KiB|MiB) \(') {
        throw 'Log buffer: unreadable main size'
    }
    $kib = [int]$Matches[1]
    if ($Matches[2] -ceq 'MiB') { $kib *= 1024 }
    if ($kib -le 0) { throw 'Log buffer: invalid main size' }
    return $kib
}
function Set-MiraxLogBuffer([int]$Kib) {
    adb -s $Serial logcat -b main -G "${Kib}K" | Out-Null
    if ($LASTEXITCODE -or (Get-MiraxLogBuffer) -ne $Kib) { throw 'Log buffer: resize not confirmed' }
}
function Topology($Step, $Budget = $null) {
    if ($Budget) {
        $lines = Invoke-MiraxInputObservation $Budget Topology
    } elseif ($Step -ceq 'before-end') {
        # Compare physical bounds in the same DPI context as the retirement worker.
        $lines = pwsh -NoProfile -NonInteractive -STA -File $Pattern -ReadTopology
    } else {
        $lines = pwsh -NoProfile -NonInteractive -File $Pattern -Inspect
    }
    if ($Step -clike 'settle-*') { $lines | Out-File -NoClobber -LiteralPath "$dir/$Step-topology.log" }
    else { $lines > "$dir/$Step-topology.log" }
    if ((!$Budget -and $LASTEXITCODE -notin 0,2) -or !($lines -match '^TOPO ') -or !($lines -match '^VERDICT ')) {
        throw [IO.IOException]::new('Missing topology')
    }
    return $lines
}
function DeviceState($Budget = $null) {
    $at = Utc
    $query = 'pidof me.trinitrix.mirax; dumpsys window displays | grep -E "Display: mDisplayId=|mCurrentFocus=| mRotation=| cur="; dumpsys wifip2p | grep -E "^mWifiP2pInfo|^mGroup null|^curState="; ip -4 -o addr show | grep -E " p2p[^ ]* +inet " || true'
    $raw = if ($Budget) {
        ((Invoke-MiraxInputRead $Budget adb @('-s',$Serial,'shell',$query)) -join "`n").Trim()
    } else { Sink $query }
    [pscustomobject]@{Start=$at;End=(Utc);Device=$raw} | ConvertTo-Json -Compress >> "$dir/sink.jsonl"
    if (($raw -split "`n")[0] -cne [string]$AppPid) { throw 'Application process changed' }
    return $raw
}
function Measure-LegGroup($Step, $OwnerIp = $null, $Budget = $rotationBudget) {
    Assert-MiraxCastBookingCurrent $booking
    try {
        $groupSamples[$Step.ToLowerInvariant()] = Get-MiraxGroupSnapshot -Guard $budget -Step $Step `
            -Serial $Serial -AppPid $AppPid -Nonce $nonce -SourceHost $SourceHost -Origin $OwnerIp
    } catch {
        "utc=$(Utc) step=$Step type=$($_.Exception.GetType().Name)" >> "$dir/group-error.log"
    }
}
function MarkClock($Tag, $Budget = $null) {
    try {
        $batch = @(Measure-MiraxClock $Serial $Tag $Budget)
        $batch | ForEach-Object { $_ | ConvertTo-Json -Compress >> "$dir/clock.jsonl" }
    } catch {
        if ($null -eq $Budget) { throw }
        $_ | Out-String >> "$dir/clock-error.log"
        if ($Budget['UnreapedClock']) {
            $Budget.UnreapedClock | ConvertTo-Json | Out-File -NoClobber "$dir/clock-unreaped.json"
            throw
        }
    }
}
function Write-MiraxLegLink($Tag, $Sample) {
    [pscustomobject]@{Step=$Tag;Sample=$Sample} | ConvertTo-Json -Depth 6 -Compress >> "$dir/links.jsonl"
}
function Snapshot($Tag, $Budget = $null) {
    $sample = if ($Budget) {
        Invoke-MiraxInputObservation $Budget Link | ConvertFrom-Json -DateKind String
    } else { Get-MiraxLink -Peer $peer }
    Write-MiraxLegLink $Tag $sample
    return $sample
}
$script:bound = $null
$script:phase = 'preflight'
$check = {
    param($Budget = $null, [switch]$WarmOverlay)
    Assert-MiraxCastBookingCurrent $booking
    $live = DeviceState $Budget
    if ($live -notmatch 'mCurrentFocus=Window\{[^\n]+ u0 me\.trinitrix\.mirax/(me\.trinitrix\.mirax)?\.ui\.projection\.PictureActivity\}' -or
        !$live.Contains("groupFormed: true isGroupOwner: false groupOwnerIpAddress: $origin`n") -or
        !$live.Contains("inet $peer/") -or $live -notmatch 'curState=GroupCreatedState') { throw 'No live assigned picture' }
    $null = Get-MiraxDisplay $live
    $sample = Snapshot $script:phase $Budget
    $script:bound = Confirm-ProjectionFlow $sample $origin $dispatch $script:bound
    if ($script:phase -ceq 'before-end') { $script:retirementBefore = @{Link=$sample;Phone=$live} }
    if ($Budget.Overlay) {
        $focus = @($live -split "`n" -cmatch 'mCurrentFocus=Window\{')
        if ($focus.Count -ne 1 -or $focus[0].Trim() -cne $Budget.Window) { throw 'Overlay: phone ownership changed' }
    } elseif ($Budget -and !$WarmOverlay) {
        if (!$Budget.First) { $Budget.First = $sample }
        else { Assert-MiraxInputFlows $Budget.First $sample $Budget.Port $dispatch }
    }
}
$peer = $null
$legFailed = $false
$rotationBudget = @{EndUtc=$booking.End;Clock=$legClock;BudgetMs=($booking.End - $start).TotalMilliseconds;Restoring=$false}
$turn = @{
    Turned=$false
    Read={ param($Budget = $rotationBudget)
        $sample = Get-MiraxRotationSample $Budget $Serial $AppPid
        [ordered]@{Utc=(Utc);Sample=$sample} | ConvertTo-Json -Compress >> "$dir/rotation.jsonl"
        $sample
    }
    Write={ param($mode,$prior,$pending)
        [ordered]@{Utc=(Utc);Attempt=$mode} | ConvertTo-Json -Compress >> "$dir/rotation.jsonl"
        Invoke-MiraxRotationWrite $rotationBudget $Serial $AppPid $prior $mode $pending
    }
}
$since = Sink 'date +%s'
$logBufferOriginal = $null
$logBufferChanged = $false
try {
    # The 256 KiB default main ring buffer evicts early leg events under verbose H.264 logs.
    $logBufferOriginal = Get-MiraxLogBuffer
    if ($logBufferOriginal -lt 8192) {
        $logBufferChanged = $true
        Set-MiraxLogBuffer 8192
    }
    $idle = DeviceState
    if (!$idle.Contains('groupFormed: false') -or !$idle.Contains('mGroup null') -or !$idle.Contains('curState=InactiveState')) { throw 'No idle advertising sink' }
    $turn.Original = & $turn.Read
    if ($turn.Original.Activity -cne 'Main') { throw 'Rotation: not on the dashboard' }
    $turn.Landscape = Get-MiraxLandscape $idle $turn.Original.Mode
    $turn.Original.Mode > "$dir/original-rotation.txt"
    Ui ready
    $pre = Topology before
    if (!($pre -match '^VERDICT result=FAIL reason=no-miracast-path ') -or ($pre -match ' tech=15 ') -or
        @(Get-NetTCPConnection -ErrorAction Stop | Where-Object { $_.LocalPort -eq 7236 -and $_.State -notin 'Listen','Closed','TimeWait','DeleteTCB' }).Count) { throw 'Another projection may exist' }
    if ($InspectInput) {
        . "$PSScriptRoot/PointerRoute.ps1"
        . "$PSScriptRoot/PointerSession.ps1"
        $beforeRoutes = @(Get-MiraxPointerRoutes)
        [ordered]@{Utc=(Utc);Routes=$beforeRoutes} | ConvertTo-Json -Depth 5 > "$dir/input-disconnected.json"
    }
    $nonce = [Guid]::NewGuid().ToString('N')
    $nonce > "$dir/nonce.txt"
    Sink "run-as $pkg sh -c 'umask 077; mkdir -p cache/mirax-windows-e2e && test ! -L cache/mirax-windows-e2e && printf %s $nonce > cache/mirax-windows-e2e/nonce && sha256sum cache/mirax-windows-e2e/nonce'" > "$dir/marker.sha256"
    $expected = [Convert]::ToHexString([Security.Cryptography.SHA256]::HashData([Text.Encoding]::ASCII.GetBytes($nonce))).ToLowerInvariant()
    if ((Get-Content -LiteralPath "$dir/marker.sha256") -cne "$expected  cache/mirax-windows-e2e/nonce") { throw 'Private marker did not match' }
    if ($ObserveGroup) { Measure-LegGroup Before }
    $script:phase = 'cast'
    MarkClock before
    $dispatch = [DateTimeOffset]::UtcNow
    "cast_begin=$($dispatch.ToString('o')) nonce=$nonce"
    $search = @{}
    # Deterministic Settings Connect opener: no Win+K shortcut and no fixed settle.
    $cast = Invoke-MiraxCastTarget @castArgs -Discovery $search
    Write-Host "picker=settings-connect dispatched=$(Utc)"
    "cast_end=$(Utc) result=$cast"
    if ($cast -cne 'Dispatched') { throw 'No unique Cast dispatch' }
    # Monotonic 55s bound: wall-clock changes must not extend or shorten the cast wait.
    $castWatch = [Diagnostics.Stopwatch]::StartNew()
    do {
        $live = DeviceState
        if ($live -match 'mCurrentFocus=Window\{[^\n]+PictureActivity\}') { break }
        if ($live -match 'groupFormed: true') { $hadGroup = $true }
        if ($hadGroup -and $live -match 'groupFormed: false') { throw 'Group lost before picture' }
        Start-Sleep -Milliseconds 400
    } while ($castWatch.Elapsed.TotalSeconds -lt 55)
    if ($live -notmatch 'groupFormed: true isGroupOwner: false groupOwnerIpAddress: ([0-9.]+)') { throw 'Not a P2P client' }
    $origin = $Matches[1]
    $ips = [regex]::Matches($live,' inet ([0-9.]+)/')
    if ($ips.Count -ne 1) { throw 'No unique assigned P2P IPv4' }
    $peer = $ips[0].Groups[1].Value
    $script:phase = 'connected'
    & $check
    # Pin the screencap SurfaceFlinger display once per leg. Multi-display Fold devices warn instead of capturing without it.
    # Parse ids first: a single display keeps the legacy path and never needs the bound size.
    $displayIdLines = @(Invoke-MiraxInputRead $rotationBudget adb @('-s',$Serial,'shell','dumpsys SurfaceFlinger --display-id'))
    $captureIds = Get-MiraxCaptureDisplayIds $displayIdLines
    $captureDisplayId = $null
    if ($captureIds.Count -gt 1) {
        $boundBlock = Get-MiraxDisplay (DeviceState $rotationBudget)
        $boundSizes = [regex]::Matches($boundBlock, '(?<!\S)cur=(\S*)')
        if ($boundSizes.Count -ne 1 -or $boundSizes[0].Groups[1].Value -cnotmatch '\A([0-9]+)x([0-9]+)\z') {
            throw 'Capture display: no unique bound size'
        }
        $boundWidth = [int]$Matches[1]; $boundHeight = [int]$Matches[2]
        if ($boundWidth -le 0 -or $boundHeight -le 0) { throw 'Capture display: bound size invalid' }
        $captureDisplayId = Get-MiraxCaptureDisplayId $displayIdLines $boundWidth $boundHeight {
            param($id)
            Invoke-MiraxCaptureProbe $rotationBudget $Serial $id "$dir/capture-probe.log"
        }
    }
    $turn.Picture = & $turn.Read
    if ($turn.Picture.Activity -cne 'Picture' -or $turn.Picture.Session -cne $turn.Original.Session -or
        $turn.Picture.Mode -cne $turn.Original.Mode -or $turn.Picture.Angle -cne $turn.Original.Angle) {
        throw 'Rotation: original app or rotation changed before playback'
    }
    MarkClock connected
    $script:bound | ConvertTo-Json > "$dir/control.json"
    if ($ObserveGroup) {
        Measure-LegGroup During $origin
        & $check
    }
    $top = Topology connected
    $settle = [DateTimeOffset]::UtcNow.AddSeconds(12)
    $n = 0
    while (($top -match 'reason=no-miracast-path ') -and [DateTimeOffset]::UtcNow -lt $settle) {
        & $check
        $top = Topology "connected-$n"
        $n++
    }
    if (!($top -match '^VERDICT result=CONFIRMED ')) {
        if (@($top -match ' tech=15 ').Count -ne 1 -or !($top -match 'reason=clone-source-duplicate')) { throw 'Extend source is not attributable' }
        $script:phase = 'extend'
        Open-ConnectedPane $booking $check
        Invoke-MiraxConnectedCast @castArgs -CheckLink $check -Action Extend | ConvertTo-Json -Depth 4 | Tee-Object -FilePath "$dir/extend.json"
        $deadline = [DateTimeOffset]::UtcNow.AddSeconds(25)
        $n = 0
        do {
            & $check
            $top = Topology "extend-$n"
            $n++
        } while (!($top -match '^VERDICT result=CONFIRMED ') -and [DateTimeOffset]::UtcNow -lt $deadline)
    }
    $confirmed = @($top -match '^VERDICT result=CONFIRMED ')
    if ($confirmed.Count -ne 1 -or $confirmed[0] -cnotmatch ' screen=(\\\\\.\\DISPLAY[0-9]+) primary=false .* clone=no$') { throw 'No extended Miracast screen' }
    $expectedScreen = $Matches[1]
    Open-ConnectedPane $booking $check
    $inspection = Invoke-MiraxConnectedCast @castArgs -CheckLink $check -Action Inspect
    $inspection | ConvertTo-Json > "$dir/connected-cast.json"
    if ($inspection.SelectedMode -cne '延伸') { throw 'Expected the bound extended output' }
    & $check
    Set-MiraxLegRotation $turn
    # Monotonic 8s bound for the landscape settle.
    $landscapeWatch = [Diagnostics.Stopwatch]::StartNew()
    do {
        $turned = Get-MiraxDisplay (DeviceState)
        $verified = $turned -match ' cur=(\d+)x(\d+)' -and [int]$Matches[1] -gt [int]$Matches[2] -and
            (Sink 'wm user-rotation') -ceq $turn.Landscape
        if ($verified) { break }
        Start-Sleep -Milliseconds 200
    } while ($landscapeWatch.Elapsed.TotalSeconds -lt 8)
    if (!$verified) { throw 'Landscape not verified' }
    $captureDensity = (Invoke-MiraxInputRead $rotationBudget adb @('-s',$Serial,'shell','wm density -d 0')) -join "`n"
    if (!$captureDensity) { Write-Warning 'Capture display: missing density observation' }
    if ($InspectInput) {
        $script:phase = 'input-route'
        $guard = @{Count=0;Attempted=$false;Restored=$false;Lost=$false;Restoring=$false;Failure=$null;
            EndUtc=$booking.End;Clock=$legClock;BudgetMs=($booking.End - $start).TotalMilliseconds;
            Connection=$inspection;First=$null;Peer=$peer;Nonce=$nonce;Observer=$null;WindowStarted=$false;WindowRetired=$false}
        $inputCheck = {
            Invoke-MiraxInputCheck $guard {
                Assert-MiraxCastBookingCurrent $booking
                $guard.Count++
                $current = Topology "input-$($guard.Count)" $guard
                $null = Get-MiraxInputScreen $current $expectedScreen $screenBinding
                & $check $guard
            }
        }
        try {
            $screenBinding = Get-MiraxInputScreen $top $expectedScreen
            $portLines = Invoke-MiraxInputRead $guard adb @('-s',$Serial,'logcat','-d','-T',"$since.000",'-s','MiraxSink:I')
            $ports = @(foreach ($line in $portLines) {
                if ($line -cmatch "\s$AppPid\s+\d+\s+I MiraxSink:\s+UIBC endpoint port=(\d+) hidType=2(?:\s|$)") { [int]$Matches[1] }
            })
            if ($ports.Count -ne 1) { throw 'Input: no unique HIDC port' }
            $guard.Port = $ports[0]
            # Bind both sockets before the first monitor sample and before any change to consent.
            Invoke-MiraxInputCheck $guard { & $check $guard }
            Invoke-MiraxInputProbe $inspection $booking.End -SetConsent {
                param($operation,$mark)
                $guard.Restoring = $operation -ceq 'InputOff'
                if ($guard.Restoring -and $guard.WindowStarted) {
                    if (!$guard.WindowRetired -or [MiraxCastShortcut]::PatternWindow() -ne [IntPtr]::Zero) {
                        throw 'Input: unconfirmed pattern retirement'
                    }
                    & $inputCheck
                    $reopen = [MiraxCastWindows]::VisibleWindows([IntPtr]::Zero,'ControlCenterWindow').Length -eq 0
                    if ($reopen) {
                        if ([MiraxCastWindows]::IsWindowVisible([IntPtr]$inspection.ControlCenterHandle)) { throw 'Input: hidden pane mismatch' }
                        Open-ConnectedPane $booking -RequireNew -Check {
                            & $inputCheck
                            Assert-MiraxRestoreOwner $booking $session $inspection
                            if ([MiraxCastWindows]::IsWindowVisible([IntPtr]$inspection.ControlCenterHandle) -or
                                [MiraxCastShortcut]::PatternWindow() -ne [IntPtr]::Zero -or !(Get-MiraxInputWait $guard)) {
                                throw 'Input: no safe Cast reopen'
                            }
                        }
                    }
                    $fresh = Invoke-MiraxConnectedCast @castArgs -Action Inspect -CheckLink $inputCheck
                    Assert-MiraxRestorePane $booking $session $inspection $fresh -Reopened:$reopen
                    $guard.Connection = $fresh
                    $guard.Reopened = $reopen
                }
                $receipt = Invoke-MiraxConnectedCast @castArgs -Connection $guard.Connection -Action $operation `
                    -InputBudget $guard -CheckLink $inputCheck -OnDispatch {
                        if (!(Get-MiraxInputWait $guard)) { throw 'Input: outside consent budget' }
                        & $mark
                        if ($operation -ceq 'InputOn') { $guard.Attempted = $true }
                    }
                $receipt | ConvertTo-Json -Depth 4 | Out-File -NoClobber "$dir/$operation.json"
                if ($receipt.Status -cnotin 'Verified','AlreadySet' -or $receipt.ObservedUibcState -cne $operation.Substring(5)) {
                    throw 'Input: unconfirmed Windows permission'
                }
                if ($operation -ceq 'InputOff') {
                    $guard.Restored = $true
                    if ($guard.WindowStarted) {
                        [ordered]@{Reopened=$guard.Reopened;Inspection=$guard.Connection} |
                            ConvertTo-Json -Depth 4 | Out-File -NoClobber "$dir/input-reinspection.json"
                    }
                }
            } -Observe {
                param($step)
                & $inputCheck
                $devices = (Read-MiraxInputRoutes $guard $screenBinding $dir $step).Routes
                if ($step -ceq 'initial') { $guard.InitialRoutes = $devices }
                if ($step -ceq 'enabled' -and $guard.Attempted) {
                    Assert-MiraxInputRoutes $screenBinding $beforeRoutes $guard.InitialRoutes $devices
                    $guard.EnabledRoutes = $devices
                    Invoke-MiraxPointerPreview $guard $screenBinding $dir {
                        & $inputCheck
                        if ([MiraxCastShortcut]::PatternWindow() -ne [IntPtr]::Zero) { throw 'Input: competing window' }
                    }
                }
            }
        } catch {
            "utc=$(Utc) check=$($guard.Failure) error=$($_.Exception.Message)" | Out-File -NoClobber "$dir/input-error.log"
            if ($guard.Lost -or ($guard.Attempted -and !$guard.Restored)) { throw }
            & $check
        } finally {
            Stop-MiraxInputObserver $guard
        }
        $inspection = $guard.Connection
    }
    $script:phase = 'pattern'
    Add-Type -AssemblyName System.Windows.Forms
    if ([MiraxCastShortcut]::PatternWindow() -ne [IntPtr]::Zero) { throw 'Competing marker window' }
    if ($ObserveOverlay) {
        $guard = @{Restoring=$false;Lost=$false;Observer=$null;Peer=$peer;Count=0;
            EndUtc=$booking.End;Clock=$legClock;BudgetMs=($booking.End - $start).TotalMilliseconds}
    }
    $job = $patternFailure = $null
    $patternComplete = $false
    try {
        if ($ObserveOverlay) { & $check $guard -WarmOverlay } else { & $check }
        $patternArgs = @('-NoProfile','-NonInteractive','-STA','-File',"`"$Pattern`"",'-Show','-ExpectedScreen',$expectedScreen,'-Nonce',$nonce)
        if ($ObserveOverlay) { $patternArgs += '-Seconds','60','-OverlaySafe' } else { $patternArgs += '-Seconds','28' }
        $job = Start-Process pwsh -ArgumentList $patternArgs -PassThru -NoNewWindow `
            -RedirectStandardOutput "$dir/pattern.log" -RedirectStandardError "$dir/pattern.err"
        $watch = [Diagnostics.Stopwatch]::StartNew()
        $i = 0
        $watchSeconds = if ($ObserveOverlay) { 68 } else { 36 }
        while (!$job.HasExited -and $watch.Elapsed.TotalSeconds -lt $watchSeconds) {
            & $check
            $job.Refresh()
            $hwnd = [MiraxCastShortcut]::PatternWindow()
            if ($hwnd -ne [IntPtr]::Zero -and [MiraxCastWindows]::IsWindowVisible($hwnd) -and $i -lt 5) {
                $screen = Get-MiraxPatternScreen $hwnd
                if ([MiraxCastWindows]::OwnerId($hwnd) -ne $job.Id -or $screen.Primary -or
                    !($top -match ('^VERDICT result=CONFIRMED .* screen=' + [regex]::Escape($screen.DeviceName) + ' primary=false '))) { throw 'Pattern window moved' }
                $i++
                $focus = Sink 'dumpsys window displays | grep mCurrentFocus=Window'
                if ($focus.Contains("`n") -or $focus -notmatch ' u0 me\.trinitrix\.mirax/(me\.trinitrix\.mirax)?\.ui\.projection\.PictureActivity\}') { throw 'Picture lost foreground' }
                $captureStart = Utc
                # Pin the display on multi-display devices; keep single-display captures byte-identical.
                if ($null -ne $captureDisplayId) {
                    adb -s $Serial exec-out screencap -p -d $captureDisplayId > "$dir/phone-$i.png"
                } else {
                    adb -s $Serial exec-out screencap -p > "$dir/phone-$i.png"
                }
                if ($LASTEXITCODE) { throw 'Sink capture failed' }
                if (-not (Test-MiraxPngFile "$dir/phone-$i.png")) { throw 'Sink capture invalid PNG' }
                [ordered]@{Index=$i;Begin=$captureStart;End=(Utc);Screen=$screen.DeviceName;Density=$captureDensity} | ConvertTo-Json -Compress >> "$dir/captures.jsonl"
                if ($i -eq 2) { Sink 'dumpsys SurfaceFlinger | grep -E "PictureActivity|s_wh:.*d_xywh:"' > "$dir/surface.log" }
                if ($ObserveOverlay -and $i -eq 5) {
                    $script:phase = 'overlay'
                    $guard.Watch = $watch
                    $guard.Pattern = $job
                    $guard.Hwnd = $hwnd
                    $guard.Window = $focus
                    $guard.Overlay = $true
                    $verifyOverlay = {
                        try {
                            $guard.Count++
                            $active = Topology "overlay-$($guard.Count)" $guard
                            $null = Get-MiraxInputScreen $active $expectedScreen $guard.Target
                            & $check $guard
                            Assert-MiraxOverlayWindow $guard
                        } catch { $guard.Lost = $true; throw }
                    }
                    $guard.Target = Get-MiraxInputScreen $top $expectedScreen
                    $overlayFailure = $null
                    try {
                        if ($inspection.UibcToggleState -cne 'Off') { throw 'Overlay: Windows input not off' }
                        $density = @(Invoke-MiraxInputRead $guard adb @('-s',$Serial,'shell','wm density'))
                        if ($density[-1] -cnotmatch '^(?:Physical|Override) density: (\d+)$') { throw 'Overlay: no current density' }
                        $guard.Dpi = [int]$Matches[1]
                        & $verifyOverlay
                        Invoke-MiraxOverlayUi $guard $Serial $AppPid $SinkName $dir $verifyOverlay {
                            Save-MiraxOverlayFrame $guard $Serial $dir 'panel-open' $verifyOverlay -CaptureDisplayId $captureDisplayId
                        }
                        foreach ($index in 1..2) {
                            Save-MiraxOverlayFrame $guard $Serial $dir "overlay-$index" $verifyOverlay -CaptureDisplayId $captureDisplayId
                        }
                    } catch {
                        $overlayFailure = $_.Exception
                        "utc=$(Utc) incomplete=$($overlayFailure.Message)" > "$dir/overlay-error.log"
                        if ($guard['UnreapedRead'] -and $guard.UnreapedRead -ne $overlayFailure) {
                            "unreaped_read=$($guard.UnreapedRead.Message)" >> "$dir/overlay-error.log"
                        }
                        if ($guard.Lost) { throw }
                        & $check
                    }
                    Stop-MiraxOverlayObserver $guard $overlayFailure
                    $script:phase = 'pattern'
                }
            }
            Start-Sleep -Milliseconds 450
        }
        $patternComplete = $true
    } catch {
        $patternFailure = $_.Exception
        throw
    } finally {
        try {
            if ($ObserveOverlay) { Stop-MiraxOverlayObserver $guard $patternFailure }
        } catch {
            $patternFailure = $_.Exception
            throw
        } finally {
            if ($job) {
                try {
                    if ($ObserveOverlay) {
                        $remaining = if ($patternComplete) { [int][Math]::Max(0L, 68000L - $watch.ElapsedMilliseconds) } else { 0 }
                        if (!$job.WaitForExit($remaining)) {
                            try { $job.Kill() } catch { if (!$job.HasExited) { throw } }
                            $reapMs = [int][Math]::Clamp(70000L - $watch.ElapsedMilliseconds, 0L, 2000L)
                            if (!$job.WaitForExit($reapMs)) { throw 'Overlay: owned pattern retirement not confirmed' }
                            if ($patternComplete) { throw 'Overlay: pattern deadline exceeded' }
                        }
                        if ([MiraxCastShortcut]::PatternWindow() -ne [IntPtr]::Zero) { throw 'Overlay: pattern window still present' }
                    } elseif (!$job.WaitForExit(32000)) { throw 'Pattern did not retire' }
                    "pattern_exit=$($job.ExitCode) captures=$i"
                } catch {
                    if (!$ObserveOverlay -or !$patternFailure) { throw }
                    throw [AggregateException]::new('Overlay: operation and pattern reap failed.', [Exception[]]@($patternFailure, $_.Exception))
                }
            }
        }
    }
    if ($AudioProbe) {
        $script:phase = 'audio'
        & $check
        . "$PSScriptRoot/AudioTarget.ps1"
        . "$PSScriptRoot/AudioStimulus.ps1"
        function Get-CurrentAudioTarget($Step) {
            $active = Topology $Step
            $monitor = @($active -cmatch '^AUDIO_TARGET monitorSha256=[0-9a-f]{64}$')
            if ($monitor.Count -ne 1 -or !($active -cmatch ('^VERDICT result=CONFIRMED .* screen=' +
                [regex]::Escape($expectedScreen) + ' primary=false .* clone=no$'))) { return }
            Get-MiraxAudioTarget -MonitorSha256 ($monitor[0].Split('=')[1]) -SinkName $SinkName
        }
        $stage = 'selection'
        try {
            $lines = adb -s $Serial logcat -d -T "$since.000" -s MiraxSink:I
            if ($LASTEXITCODE -or !(Test-MiraxLpcmSelection $lines $AppPid)) { throw 'No current LPCM selection' }
            $stage = 'target'
            $targetBinding = Get-CurrentAudioTarget audio-before
            if (!$targetBinding) { throw 'No attributable audio endpoint' }
            MarkClock before-audio
            $stage = 'playback'
            $script:audioLinkLost = $false
            $script:audioGuard = 'audio-activation'
            $stimulus = Invoke-MiraxAudioStimulus -EndpointId $targetBinding.EndpointId -EndUtc $booking.End -CheckLink {
                try { & $check } catch { $script:audioLinkLost = $true; throw }
                $currentTarget = Get-CurrentAudioTarget $script:audioGuard
                if (!(Test-MiraxAudioBinding $targetBinding $currentTarget)) { throw 'Audio endpoint changed' }
                $currentTarget | Select-Object MonitorSha256,ParentSha256,EndpointSha256 |
                    ConvertTo-Json > "$dir/$script:audioGuard.json"
                $script:audioGuard = 'audio-after'
            }
            $stage = 'receipt'
            Save-MiraxAudioReceipt $dir $stimulus $targetBinding $nonce { MarkClock after-audio }
        } catch {
            $detail = $_.Exception.GetBaseException().Message
            $unreaped = $detail.EndsWith('The audio stimulus worker could not be reaped.')
            if ($stage -ne 'playback' -or $detail -cnotmatch '\A(?:The audio stimulus worker |Audio stimulus )[ A-Za-z0-9.,():-]{1,512}\z') {
                $detail = $_.Exception.GetType().Name
            }
            "utc=$(Utc) incomplete=$stage error=$detail" | Tee-Object -FilePath "$dir/audio-error.log"
            if ($unreaped) { throw 'Audio worker retirement unconfirmed' }
            if ($script:audioLinkLost) { throw 'Projection binding lost during audio stimulus' }
        }
    }
    $script:phase = 'before-end'
    & $check
    $assigned = Get-MiraxRetirementTopology $top $expectedScreen
    $present = Get-MiraxRetirementTopology (Topology before-end) $expectedScreen
    if (!$assigned.Path -or $present.Path -cne $assigned.Path -or $present.Wired -cne $assigned.Wired) {
        throw 'Projection changed before end'
    }
    if ($EndPath -eq 'Panel') {
        Ui open
        & $check
        Ui request
        & $check
        MarkClock before-confirm
        Utc > "$dir/end-attempt.txt"
        Ui confirm
    } else {
        Open-ConnectedPane $booking $check
        MarkClock before-disconnect
        Utc > "$dir/end-attempt.txt"
        Invoke-MiraxConnectedCast @castArgs -CheckLink $check -Action Disconnect | ConvertTo-Json -Depth 4 | Tee-Object -FilePath "$dir/disconnect.json"
    }
    $script:phase = 'after-end'
    $retirementGuard = New-MiraxRetirementGuard $rotationBudget $peer
    # Missing timing permits diagnostics; an unreaped worker stops automatic cleanup.
    MarkClock after-action $retirementGuard
    $settled = Wait-MiraxRetirement $retirementGuard $script:retirementBefore.Link $present $expectedScreen $AppPid $script:retirementBefore.Phone
    MarkClock after-end $retirementGuard
    if ($ObserveGroup) { Measure-LegGroup After -Budget $retirementGuard }
    Assert-MiraxReturnedMain $turn.Original (& $turn.Read $retirementGuard) $turn.Landscape
    if (!(Get-MiraxInputWait $retirementGuard)) { throw 'Retirement: ownership observation expired' }
    $settled.Topology | Out-File -NoClobber -LiteralPath "$dir/after-end-topology.log"
    Write-MiraxLegLink 'after-action' $settled.AfterAction
    Write-MiraxLegLink 'pre-cleanup' $settled.PreCleanup
    Close-MiraxIdlePicker @castArgs -Connection $inspection -RetirementGuard $retirementGuard | ConvertTo-Json > "$dir/picker-retired.json"
    if (Test-Path -LiteralPath "$dir/clock-error.log") { throw 'Incomplete post-action clock capture' }
    "observed_return=$(Utc) path=$EndPath"
} catch {
    $legFailed = $true
    "error=$(Utc) step=$script:phase failure=$($_.Exception.Message)" | Tee-Object -FilePath "$dir/stop.log"
    $failureUtc = Utc
    try { Topology failure } catch { Write-Warning $_ }
    $failureState = $null
    try { $failureState = DeviceState; $failureState } catch { Write-Warning $_ }
    if ($script:phase -ceq 'cast' -and $search.state -cin 'WindowEnded','Ambiguous','Incomplete') {
        $idleAfter = $false
        try {
            Assert-MiraxCastBookingCurrent $booking
            if ($failureState -and $failureState.Contains('mGroup null') -and
                $failureState.Contains('groupFormed: false') -and $failureState.Contains('curState=InactiveState')) {
                Ui ready 'ready-after'
                Assert-MiraxCastBookingCurrent $booking
                $idleAfter = $true
            }
        } catch { Write-Warning "Discovery recheck unavailable: $($_.Exception.GetType().Name)" }
        [ordered]@{
            host=$SourceHost;serial=$Serial;appPid=$AppPid;sinkName=$SinkName;nonce=$nonce
            begin=$dispatch.ToString('o');end=$failureUtc;idleAfter=$idleAfter;picker=$search
        } | ConvertTo-Json -Depth 5 | Out-File -NoClobber "$dir/discovery.json"
    }
    if ($peer) { try { $null = Snapshot 'failure' } catch { Write-Warning $_ } }
    throw
} finally {
    try {
        adb -s $Serial logcat -d -T "$since.000" -s MiraxSink:V MiraxUibc:V MiraxH264:V MiraxWfdBeacon:V MiraxAudio:V NegotiationTrace:V PictureActivity:V wpa_supplicant:I > "$dir/sink.log"
        $logExit = $LASTEXITCODE
        adb -s $Serial exec-out run-as $pkg tar -cf - cache/mirax-windows-e2e > "$dir/trace.tar"
        $traceExit = $LASTEXITCODE
        "logcat_exit=$logExit trace_exit=$traceExit"
        if ($ObserveGroup) {
            try {
                $trace = Read-MiraxTrace $dir
                if ($trace.play.state -ceq 'PLAYING' -and $trace.nonce -ceq $nonce) {
                    $groupSamples.sessionId = $trace.sessionId
                    $groupSamples.traceSha256 = (Get-FileHash -LiteralPath "$dir/trace.tar").Hash.ToLowerInvariant()
                    $groupSamples.playBootNs = $trace.play.bootNs
                    $groupSamples.endBootNs = $trace.end.bootNs
                }
            } catch {
                "utc=$(Utc) step=Trace type=$($_.Exception.GetType().Name)" >> "$dir/group-error.log"
            }
            $groupSamples | ConvertTo-Json -Depth 6 | Out-File -NoClobber "$dir/group.json"
        }
        if ($logExit -or $traceExit) { throw 'Incomplete diagnostic capture' }
    } finally {
        $restoreFailure = $null
        if ($logBufferChanged) {
            try {
                Set-MiraxLogBuffer $logBufferOriginal
                "log_buffer=original:${logBufferOriginal}K active:8192K restored"
            } catch {
                "utc=$(Utc) error=$($_.Exception.Message)" > "$dir/log-buffer-error.log"
                $restoreFailure = $_.Exception
            }
        }
        if ($turn.Original) {
            $rotationBudget.Restoring = $true
            try {
                Set-MiraxLegRotation $turn -Restore
                "rotation_restored=$(Utc) mode=$($turn.Original.Mode) angle=$($turn.Original.Angle)"
            } catch {
                "utc=$(Utc) error=$($_.Exception.Message)" > "$dir/rotation-error.log"
                if ($null -eq $restoreFailure) { $restoreFailure = $_.Exception }
            }
        }
        if ($restoreFailure -and !$legFailed) { throw $restoreFailure }
        if ($restoreFailure) { Write-Warning 'Cleanup restore not confirmed; preserving the original leg failure' }
    }
}
