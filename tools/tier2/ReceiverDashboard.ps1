# The runner must still be waiting on the exact ACKED frame, not a terminal or a replacement PID.
function Assert-MiraxLeaseWaiting($Lease) {
    if ($Lease.Job.HasExited -or $Lease.Stderr.Length -or $Lease.Stdout.Length -ne $Lease.AckBytes -or
        (Get-MiraxInputWait $Lease) -lt 8000) { throw 'Receiver: lost lease or withdrawal reserve' }
}

function Assert-MiraxDashboard($Lease) {
    Assert-MiraxLeaseWaiting $Lease
    $sample = Get-MiraxRotationSample $Lease $Lease.Serial $Lease.Frame.AppPid
    if ($sample.Activity -cne 'Main' -or $sample.Window -cnotmatch '\A[a-f0-9]+\z') { throw 'Receiver: no dashboard' }
    if (!$Lease['Dashboard']) {
        $Lease.Dashboard = $sample
        $check = @'
test "$*" = "curState=InactiveState mGroup null" || test "$*" = "curState=P2pDisabledState mGroup null"
focus=$(dumpsys window displays | grep mCurrentFocus=Window); set -- $focus
test "$#" = 3; test "$1" = "mCurrentFocus=Window{{{0}"; test "$2" = u0
case "$3" in me.trinitrix.mirax/*) ;; *) exit 1;; esac
'@
        $Lease.DashboardIdle = $Lease.Awake + ($check.Replace("`r`n","`n") -f $sample.Window)
    }
    foreach ($key in 'Window','Record','Session','Mode','Angle') {
        if ($sample.$key -cne $Lease.Dashboard.$key) { throw "Receiver: dashboard $key changed" }
    }
    $query = "set -ef -o pipefail`n$($Lease.DashboardIdle)`ntest `"`$(pidof me.trinitrix.mirax)`" = $($Lease.Frame.AppPid)`n" +
        "read -r now rest < /proc/uptime`nprintf 'idle %s\n' `"`$now`""
    $result = Invoke-MiraxInputRead $Lease adb @('-s',$Lease.Serial,'shell','-n',$query) @(0) ' dashboard-idle'
    if ($result -isnot [string] -or $result -cnotmatch '\Aidle (0|[1-9][0-9]{0,8})\.([0-9]{2})\z') {
        throw 'Receiver: ambiguous dashboard state'
    }
    $uptimeMs = [long]$Matches[1] * 1000L + [int]$Matches[2] * 10
    $readyNs = $Lease.Frame.ReadyNs
    # /proc/uptime truncates to centiseconds, so compare READY at that precision.
    if ($uptimeMs * 1000000L -lt ($readyNs - $readyNs % 10000000L) -or
        $uptimeMs -lt ($Lease['DashboardUptimeMs'] ?? 0L) -or $uptimeMs -ge $Lease.DeadlineMs) {
        throw 'Receiver: stale or expired dashboard lease'
    }
    $Lease.DashboardUptimeMs = $uptimeMs
    Assert-MiraxLeaseWaiting $Lease
}

# The pre-dispatch Assert is a fresh foreground re-verification, not part of the GO
# dispatch window. Restart the cycle so the 8s cap bounds dispatch/verify only.
function Get-MiraxSwitchWait($Lease, $Cycle) {
    $Cycle.Restart()
    return Get-MiraxOverlayWait $Lease $Cycle
}

# Only the named switch may get GO, and only after a fresh, independent foreground sample.
function Invoke-MiraxDashboardStep($Lease, $Name, [ValidateSet('start','stop')]$Step) {
    $serial = $Lease.Serial
    $appPid = $Lease.Frame.AppPid
    $window = $Lease.Dashboard.Window
    $path = "$($Lease.Dir)/dashboard-$Step"
    $info = [Diagnostics.ProcessStartInfo]::new('uv')
    $info.CreateNoWindow = $true
    $info.UseShellExecute = $false
    $info.RedirectStandardInput = $info.RedirectStandardOutput = $info.RedirectStandardError = $true
    $info.StandardInputEncoding = [Text.Encoding]::ASCII
    $info.StandardOutputEncoding = [Text.Encoding]::UTF8
    $deadline = $Lease.DeadlineMs.ToString([Globalization.CultureInfo]::InvariantCulture)
    foreach ($arg in 'run','--offline','--no-project','--python','3.14','--with','uiautomator2==3.10.2','python','-B','-X','utf8',
        "$PSScriptRoot/sink_ui.py",$serial,$appPid,$Name,$Step,'--dashboard-window',$window,
        '--dashboard-deadline-ms',$deadline) { $info.ArgumentList.Add($arg) }
    $cycle = [Diagnostics.Stopwatch]::StartNew()
    $wait = { Get-MiraxOverlayWait $Lease $cycle }
    $capMs = if ($Step -ceq 'start') { 18000 } else { 14000 }
    $observe = { Get-MiraxOverlayWait $Lease $cycle -CapMs $capMs }
    $errors = $points = $stepError = $verificationTimeout = $null
    $ui = [Diagnostics.Process]::Start($info)
    try {
        $ui.StandardInput.NewLine = "`n"
        $errors = $ui.StandardError.ReadToEndAsync()
        $points = [Collections.Generic.List[string]]::new()
        $points.Add("start=$(Get-Date -AsUTC -Format o)")
        function Convert-StepRow($Line, [string]$Phase) {
            if (!$Line -or $Line.Length -gt 4096) { throw 'Receiver: no dashboard observation' }
            if ($Phase -cin 'first','verified') { $points.Add("${Phase}-row-ms=$($cycle.ElapsedMilliseconds)") }
            $Line >> "$path.jsonl"
            if ($Phase -cne 'late-verified') { $cycle.Restart() }
            $Line | ConvertFrom-Json -AsHashtable -DateKind String -NoEnumerate:($Phase -cne 'first')
        }
        function Read-Step {
            param([scriptblock]$Clock = $wait, [string]$Phase = 'step', [ref]$TimedOutRead)
            $read = $ui.StandardOutput.ReadLineAsync()
            $ms = & $Clock
            if ($ms -gt 0 -and $read.Wait($ms) -and (& $Clock)) {
                return Convert-StepRow ($read.GetAwaiter().GetResult()) $Phase
            }
            if ($TimedOutRead -and $ms -gt 0) { $TimedOutRead.Value = $read }
            throw [TimeoutException]::new("Receiver: dashboard $Step $Phase read timed out after $($cycle.ElapsedMilliseconds)ms")
        }
        $points.Add("first-ready-ms=$($cycle.ElapsedMilliseconds)")
        $row = Read-Step $observe 'first'
        $capMs = 8000
        $on = $Step -ceq 'stop'
        if ($row.step -isnot [string] -or $row.step -cne $Step -or
            ($row.pid -isnot [long] -and $row.pid -isnot [int]) -or $row.pid -ne $appPid -or $row.window -isnot [string] -or
            $row.window.Trim() -cnotmatch "\AmCurrentFocus=Window\{$window u0 me\.trinitrix\.mirax/(?:me\.trinitrix\.mirax)?\.(?:ui\.home\.)?MainActivity\}\z" -or
            $row.node.packageName -cne 'me.trinitrix.mirax' -or $row.node.className -cne 'android.widget.Switch' -or
            $row.node.checked -isnot [bool] -or $row.node.checked -ne $on) { throw 'Receiver: wrong dashboard step' }
        if ($on) {
            if ($row.serial -isnot [string] -or $row.serial -cne $serial -or
                $row.sinkName -isnot [string] -or $row.sinkName -cne $Name) { throw 'Receiver: wrong listening identity' }
            $listening = $row['listening'] -is [bool] -and $row['listening'] -and
                $row['waiting'] -is [bool] -and $row['waiting'] -and
                $row['winK'] -is [bool] -and $row['winK']
        }
        Assert-MiraxDashboard $Lease
        $points.Add("switch-assert-cycle-ms=$($cycle.ElapsedMilliseconds)")
        $Lease.Dashboard | ConvertTo-Json | Out-File -NoClobber "$path-owner.json"
        $switchInput = Get-MiraxInputWait $Lease
        $points.Add("switch-input-wait-ms=$switchInput")
        $switchWait = Get-MiraxSwitchWait $Lease $cycle
        $points.Add("switch-wait-ms=$switchWait")
        if ($switchWait -lt 4000 -or $ui.HasExited) { throw 'Receiver: no switch time' }
        $grant = "GO $Step $([DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds() + 4000)"
        if ($Step -ceq 'start') { $Lease.StartDispatch = 'granted' }
        $null = Wait-MiraxInputObserverTask ($ui.StandardInput.WriteLineAsync($grant)) $wait
        $cycle.Restart()
        $dispatch = Read-Step
        if ($dispatch -isnot [Collections.IDictionary] -or $dispatch['dispatched'] -isnot [string] -or
            $dispatch['dispatched'] -cne $Step) { throw 'Receiver: missing dispatch' }
        if ($Step -ceq 'start') { $Lease.StartDispatch = 'acknowledged' }
        function Assert-VerifiedStep($Last) {
            if ($Step -ceq 'start' -and $Last -is [Collections.IDictionary] -and
                (($Last['window'] -is [string] -and $Last['window'] -cne $row.window) -or
                 ($Last['verified'] -is [string] -and $Last['verified'] -cne $Step))) { $Lease.Lost = $true }
            if ($Last -isnot [Collections.IDictionary] -or $Last['verified'] -isnot [string] -or $Last['verified'] -cne $Step -or
                $Last['window'] -isnot [string] -or $Last['window'] -cne $row.window -or
                $Last['checked'] -isnot [bool] -or $Last['checked'] -eq $on) { throw 'Receiver: switch not confirmed' }
        }
        $capMs = 14000
        $last = Read-Step $observe 'verified' ([ref]$verificationTimeout)
        $capMs = 8000
        Assert-VerifiedStep $last
        $ui.StandardInput.Close()
        $tail = $ui.StandardOutput.ReadToEndAsync()
        if (!$ui.WaitForExit((& $wait)) -or $ui.ExitCode -or !$tail.Wait((& $wait)) -or $tail.Result) { throw 'Receiver: incomplete dashboard step' }
        if ($on) { return $listening }
    } catch {
        $stepError = $_
        throw
    } finally {
        try {
            $lateExit = $lateTail = $null
            $drains = $errors
            try {
                # The shared reaper can kill a live worker. Observe natural exit before calling it.
                if ($Step -ceq 'start' -and $verificationTimeout -and $ui.HasExited) {
                    $lateExit = $ui.ExitCode
                    if ($lateExit -eq 0 -and $verificationTimeout.IsCompletedSuccessfully) {
                        $lateTail = $ui.StandardOutput.ReadToEndAsync()
                        $drains = @($errors,$lateTail)
                    }
                }
            } finally { Close-MiraxOverlayWorker $Lease $cycle $ui $drains -Tree -CapMs $capMs }
            $stderr = if ($errors) { $errors.Result } else { '' }
            if ($stderr) { $stderr > "$path.err" }
            if ($points) { $points -join "`n" >> "$path-timing.log" }
            if (($null -ne $lateExit -and $lateExit -ne 0) -or ($lateTail -and $lateTail.Result -cne '')) {
                throw 'Receiver: incomplete dashboard step'
            }
            if ($lateTail -and $stderr -cmatch '\A(?:(?:owner1|u2-attach|wait\+probe|owner2) [0-9]+\.[0-9]{3}\r?\n)*\z') {
                Assert-VerifiedStep (Convert-StepRow ($verificationTimeout.GetAwaiter().GetResult()) 'late-verified')
                if (Get-MiraxOverlayWait $Lease $cycle 0 -CapMs $capMs) { $Lease.StartVerifiedAfterTimeout = $true }
            }
        } catch {
            if (!$stepError) { throw }
            $_ | Out-String | Out-File -LiteralPath "$path-retirement-error.log" -NoClobber -ErrorAction Continue
        }
    }
}

function Assert-MiraxDashboardCandidate($Lease, $Identity, $Binding) {
    $actual = Confirm-MiraxCandidate @Identity -AppPid $Lease.Frame.AppPid
    if (($actual | ConvertTo-Json -Depth 6) -cne ($Binding | ConvertTo-Json -Depth 6)) { throw 'Receiver: dashboard candidate changed' }
}

function Invoke-MiraxDashboardCheck($Lease, $Identity, $Binding, [scriptblock]$PrepareDashboard) {
    Assert-MiraxLeaseWaiting $Lease
    $prepared = & $PrepareDashboard $Lease.Serial $Lease.Frame.AppPid
    if ($prepared -isnot [bool] -or !$prepared) { throw 'Receiver: operator did not confirm dashboard preparation' }
    Assert-MiraxDashboardCandidate $Lease $Identity $Binding
    Assert-MiraxDashboard $Lease
    if ($Lease.Clock.ElapsedMilliseconds + 90000L -ge $Lease.BudgetMs -or
        [DateTimeOffset]::UtcNow.AddSeconds(90) -ge $Lease.EndUtc) { throw 'Receiver: no broadcast time' }
    # Catch only Start: a Stop attempt must never lead to another action.
    try { Invoke-MiraxDashboardStep $Lease $Binding.sinkName start }
    catch {
        if ($Lease['StartDispatch'] -cne 'acknowledged' -or !$Lease['StartVerifiedAfterTimeout'] -or $Lease['Lost']) { throw }
        $Lease.StartError = $_
    }
    $Lease.Restoring = $true
    if ($Lease['StartError']) {
        Assert-MiraxLeaseWaiting $Lease
        Assert-MiraxDashboardCandidate $Lease $Identity $Binding
    }
    Assert-MiraxDashboard $Lease
    $Lease.Listening = Invoke-MiraxDashboardStep $Lease $Binding.sinkName stop
    Assert-MiraxDashboard $Lease
    $Lease.Off = $true
}
