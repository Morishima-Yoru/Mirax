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
    $query = "set -ef -o pipefail`n$($Lease.DashboardIdle)`ntest `"`$(pidof me.trinitrix.mirax)`" = $($Lease.Frame.AppPid)`necho idle"
    $result = Invoke-MiraxInputRead $Lease adb @('-s',$Lease.Serial,'shell','-n',$query) @(0) ' dashboard-idle'
    if ($result -isnot [string] -or $result -cne 'idle') { throw 'Receiver: ambiguous dashboard state' }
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
    foreach ($arg in 'run','--offline','--no-project','--python','3.14','--with','uiautomator2==3.10.2','python','-B','-X','utf8',
        "$PSScriptRoot/sink_ui.py",$serial,$appPid,$Name,$Step,'--dashboard-window',$window) { $info.ArgumentList.Add($arg) }
    $cycle = [Diagnostics.Stopwatch]::StartNew()
    $wait = { Get-MiraxOverlayWait $Lease $cycle }
    $capMs = if ($Step -ceq 'start') { 18000 } else { 14000 }
    $observe = { Get-MiraxOverlayWait $Lease $cycle -CapMs $capMs }
    $errors = $null
    $ui = [Diagnostics.Process]::Start($info)
    try {
        $ui.StandardInput.NewLine = "`n"
        $errors = $ui.StandardError.ReadToEndAsync()
        $points = [Collections.Generic.List[string]]::new()
        $points.Add("start=$(Get-Date -AsUTC -Format o)")
        function Read-Step {
            param([scriptblock]$Clock = $wait, [string]$Phase = 'step')
            try { $line = Wait-MiraxInputObserverTask ($ui.StandardOutput.ReadLineAsync()) $Clock }
            catch [TimeoutException] {
                throw [TimeoutException]::new("Receiver: dashboard $Step $Phase read timed out after $($cycle.ElapsedMilliseconds)ms")
            }
            if (!$line -or $line.Length -gt 4096) { throw 'Receiver: no dashboard observation' }
            if ($Phase -cin 'first','verified') { $points.Add("${Phase}-row-ms=$($cycle.ElapsedMilliseconds)") }
            $line >> "$path.jsonl"
            $cycle.Restart()
            $line | ConvertFrom-Json -AsHashtable -DateKind String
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
        $null = Wait-MiraxInputObserverTask ($ui.StandardInput.WriteLineAsync($grant)) $wait
        $cycle.Restart()
        if ((Read-Step).dispatched -cne $Step) { throw 'Receiver: missing dispatch' }
        $capMs = 14000
        $last = Read-Step $observe 'verified'
        $capMs = 8000
        if ($last.verified -isnot [string] -or $last.verified -cne $Step -or
            $last.window -isnot [string] -or $last.window -cne $row.window -or
            $last.checked -isnot [bool] -or $last.checked -eq $on) { throw 'Receiver: switch not confirmed' }
        $ui.StandardInput.Close()
        $tail = $ui.StandardOutput.ReadToEndAsync()
        if (!$ui.WaitForExit((& $wait)) -or $ui.ExitCode -or !$tail.Wait((& $wait)) -or $tail.Result) { throw 'Receiver: incomplete dashboard step' }
        if ($on) { return $listening }
    } finally {
        Close-MiraxOverlayWorker $Lease $cycle $ui $errors -Tree -CapMs $capMs
        if ($errors -and $errors.Result) { $errors.Result > "$path.err" }
        if ($points) { $points -join "`n" >> "$path-timing.log" }
    }
}

function Invoke-MiraxDashboardCheck($Lease, $Identity, $Binding, [scriptblock]$PrepareDashboard) {
    Assert-MiraxLeaseWaiting $Lease
    $prepared = & $PrepareDashboard $Lease.Serial $Lease.Frame.AppPid
    if ($prepared -isnot [bool] -or !$prepared) { throw 'Receiver: operator did not confirm dashboard preparation' }
    $actual = Confirm-MiraxCandidate @Identity -AppPid $Lease.Frame.AppPid
    if (($actual | ConvertTo-Json -Depth 6) -cne ($Binding | ConvertTo-Json -Depth 6)) { throw 'Receiver: dashboard candidate changed' }
    Assert-MiraxDashboard $Lease
    if ($Lease.Clock.ElapsedMilliseconds + 90000L -ge $Lease.BudgetMs -or
        [DateTimeOffset]::UtcNow.AddSeconds(90) -ge $Lease.EndUtc) { throw 'Receiver: no broadcast time' }
    Invoke-MiraxDashboardStep $Lease $Binding.sinkName start
    $Lease.Restoring = $true
    Assert-MiraxDashboard $Lease
    $Lease.Listening = Invoke-MiraxDashboardStep $Lease $Binding.sinkName stop
    Assert-MiraxDashboard $Lease
    $Lease.Off = $true
}
