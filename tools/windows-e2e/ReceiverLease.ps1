# A successful adb exit alone says nothing about the named test or its handshake.
function Get-MiraxReceiverFrame($Lease, [ValidateSet('Ready','Acked','Finished')]$Stage, [string]$Text) {
    $text = $Text.Replace("`r`n","`n")
    $cls = 'me.trinitrix.mirax.ui.projection.RetainedInputDeviceTest'
    $s = 'INSTRUMENTATION_STATUS: '
    $code = 'INSTRUMENTATION_STATUS_CODE: '
    $header = "${s}class=$cls`n${s}current=1`n${s}id=AndroidJUnitRunner`n${s}numtests=1`n${s}stream="
    $test = "${s}test=holdRetainedReceiver`n$code"
    $prefix = "$header`n${cls}:`n${test}1`n${s}miraxRetained=READY:"
    if (!$text.StartsWith($prefix,[StringComparison]::Ordinal)) { throw 'Receiver: wrong test or missing READY' }
    $lines = $text.Substring($prefix.Length) -split "`n", 3
    if ($lines.Count -ne 3 -or $lines[1] -cne "${code}2" -or
        $lines[0] -cnotmatch '\A([a-f0-9]{32}):([1-9][0-9]{0,8}):(0|[1-9][0-9]{0,17}):([1-9][0-9]{0,17}):([1-9][0-9]{0,11})\z') {
        throw 'Receiver: malformed READY'
    }
    $ns = [long]$Matches[4]
    if ($Matches[1] -cne $Lease.Nonce -or [long]$Matches[5] -ne $Lease.DeadlineMs -or
        $ns -lt $Lease.StartMs * 1000000L -or $ns -ge $Lease.DeadlineMs * 1000000L) { throw 'Receiver: stale READY' }
    $identity = $lines[0]
    $tail = $lines[2]
    if ($Stage -eq 'Ready') {
        if ($tail.Length) { throw 'Receiver: unsolicited status before ACK' }
        return @{Identity=$identity;AppPid=[int]$Matches[2];ReadyNs=$ns;Stem="retained-$($Matches[1])-$($Matches[2])-$($Matches[3])-$ns"}
    }
    $ack = "${s}miraxRetained=ACKED:$identity`n${code}3`n"
    if ($identity -cne $Lease.Frame.Identity -or !$tail.StartsWith($ack,[StringComparison]::Ordinal)) {
        throw 'Receiver: missing or mismatched ACKED'
    }
    $tail = $tail.Substring($ack.Length)
    if ($Stage -eq 'Acked') {
        if ($tail.Length) { throw 'Receiver: unsolicited status before RELEASE' }
        return
    }
    $terminal = [regex]::Escape("$header.`n${test}0`nINSTRUMENTATION_RESULT: stream=`n`n")
    if ($tail -cnotmatch "\A${terminal}Time: [0-9]+(?:\.[0-9]+)?\n\nOK \(1 test\)\n\n\nINSTRUMENTATION_CODE: -1\n\z") {
        throw 'Receiver: expected one successful named terminal'
    }
}

# Both streams drain to the new evidence directory even if a candidate check fails.
function Wait-MiraxReceiverFrame($Lease, $Stage) {
    $expected = if ($Stage -eq 'Ready') { 2 } else { 3 }
    $job = $Lease.Job
    $until = [Math]::Min(45000L, $Lease.Clock.ElapsedMilliseconds + 20000L)
    do {
        if ($job.HasExited -or $Lease.Stderr.Length -or $Lease.Stdout.Length -gt 16384) { throw "Receiver: lost runner at $Stage" }
        $stream = [IO.File]::Open($Lease.Stdout.Name,'Open','Read','ReadWrite')
        try { $text = [IO.StreamReader]::new($stream).ReadToEnd() } finally { $stream.Dispose() }
        if ($text.Contains("INSTRUMENTATION_STATUS_CODE: $expected`n") -or $text.Contains("INSTRUMENTATION_STATUS_CODE: $expected`r`n")) {
            if ($Stage -eq 'Acked') { $Lease.AckBytes = [Text.Encoding]::UTF8.GetByteCount($text) }
            return Get-MiraxReceiverFrame $Lease $Stage $text
        }
        $null = $job.WaitForExit(50)
    } while ($Lease.Clock.ElapsedMilliseconds -lt $until)
    throw "Receiver: timeout at $Stage"
}

# The phone checks the foreground, process and private files again after transport delay.
function Send-MiraxReceiverMarker($Lease, [ValidateSet('ack','release')]$Kind) {
    $frame = $Lease.Frame
    $nonce = $Lease.Nonce
    $stem = $frame.Stem
    $deadline = $Lease.DeadlineMs
    $prior = if ($Kind -eq 'ack') {
        $deadline = [Math]::Min($deadline, [long][Math]::Floor($frame.ReadyNs / 1000000) + 30000L)
        "test -f nonce; test ! -L nonce; test `"`$(cat nonce)`" = $nonce"
    } else {
        "test -f $stem.ack; test ! -L $stem.ack; test ! -s $stem.ack"
    }
    $command = @'
set -ef -o pipefail
{0}
test "$(pidof me.trinitrix.mirax)" = {1}
read -r now rest < /proc/uptime; test "${{now%%.*}}" -lt {6}
run-as me.trinitrix.mirax sh -ec 'umask 077; set -C; test ! -L cache; test ! -L cache/mirax-windows-e2e; cd cache/mirax-windows-e2e
    test -f retained-{2}.used; test ! -L retained-{2}.used; test ! -s retained-{2}.used
    {3}
    test ! -e {4}.release; test ! -L {4}.release; test ! -e {4}.{5}; test ! -L {4}.{5}
    : > {4}.{5}'
echo {4}.{5}
'@
    if ($Lease.Job.HasExited -or $Lease.Stderr.Length) { throw "Receiver: lost runner before $Kind" }
    $state = $Lease.Idle
    if ($Kind -ceq 'release' -and $Lease['Dashboard']) {
        if (!$Lease.Off) { throw 'Receiver: dashboard withdrawal unconfirmed' }
        Assert-MiraxDashboard $Lease
        $state = $Lease.DashboardIdle
    }
    $command = $command.Replace("`r`n","`n") -f $state,$frame.AppPid,$nonce,$prior,$stem,$Kind,([Math]::Floor($deadline / 1000))
    $reply = Invoke-MiraxBoundedTool $Lease adb @('-s',$Lease.Serial,'shell','-n',$command) @(0) " marker-$Kind"
    if ($reply -isnot [string] -or $reply -cne "$stem.$Kind") { throw "Receiver: unconfirmed $Kind" }
    "$([DateTimeOffset]::UtcNow.ToString('o')) $reply" >> "$($Lease.Dir)/markers.log"
}

# Cold check only. Never use am instrument to attach to an already running app.
function Invoke-MiraxReceiverCheck($Identity, $Dir, [scriptblock]$PrepareDashboard) {
    $cold = Confirm-MiraxCandidate @Identity -Cold
    $cold | ConvertTo-Json -Depth 6 | Out-File -NoClobber "$Dir/cold.json"
    $serial = $cold.serial
    $budget = if ($PrepareDashboard) { 180000L } else { 90000L }
    $lease = @{Serial=$serial;Dir=$Dir;Nonce=[guid]::NewGuid().ToString('N');Clock=[Diagnostics.Stopwatch]::StartNew();
        BudgetMs=$budget;EndUtc=[DateTimeOffset]::UtcNow.AddMilliseconds($budget);Restoring=$false;Off=$false}
    $awake = @'
test "$(am get-current-user)" = 0
power=$(dumpsys power | grep -E "^[[:blank:]]*mWakefulness="); set -- $power
test "$*" = mWakefulness=Awake || test "$*" = "mWakefulness=Awake mWakefulness=1"
policy=$(dumpsys window policy | grep -E "^ *(showing|inputRestricted|occluded|screenState)="); set -- $policy
test "$*" = "showing=false inputRestricted=false occluded=false screenState=SCREEN_STATE_ON"
group=$(dumpsys wifip2p | grep -E "^mGroup |^curState="); set -- $group
'@
    $lease.Awake = $awake.Replace("`r`n","`n") + "`n"
    $idle = @'
test "$*" = "curState=P2pDisabledState mGroup null"
home=$(cmd package resolve-activity --brief --user 0 -a android.intent.action.MAIN -c android.intent.category.HOME | tail -n 1)
pkg=${home%/*}; cls=${home#*/}; case "$cls" in .*) cls=$pkg$cls;; esac
focus=$(dumpsys window displays | grep -E "Display: mDisplayId=|mCurrentFocus="); set -- $focus
# The inactive cover display on Fold precedes the default display.
if test "$#" = 10 && test "$1 $2 $3 $4" = 'Display: mDisplayId=1 (organized) mCurrentFocus=null'; then shift 4; fi
test "$#" = 6; test "$1 $2 $3" = 'Display: mDisplayId=0 (organized)'
case "$4" in 'mCurrentFocus=Window{'?*) ;; *) exit 1;; esac
test "$5" = u0; test "$6" = "$pkg/$cls}"
'@
    $lease.Idle = $lease.Awake + $idle.Replace("`r`n","`n")
    $lease.RestIdle = $lease.Idle.Replace(
        'test "$*" = "curState=P2pDisabledState mGroup null"',
        'test "$*" = "curState=InactiveState mGroup null" || test "$*" = "curState=P2pDisabledState mGroup null"')
    $absent = @'
names=$(ps -A -o NAME)
test "$(printf '%s\n' "$names" | grep -cE '^[[:blank:]]*system_server[[:blank:]]*$')" = 1
test "$(printf '%s\n' "$names" | grep -cE '^[[:blank:]]*me[.]trinitrix[.]mirax([.]test)?(:|[[:blank:]]*$)')" = 0
'@
    $absent = $absent.Replace("`r`n","`n")
    $elapsed = Invoke-MiraxInputRead $lease adb @('-s',$serial,'shell','read -r v other < /proc/uptime; echo "$v"')
    if ($elapsed -isnot [string] -or $elapsed -cnotmatch '\A([0-9]{1,9})\.([0-9]{2})\z') { throw 'Receiver: invalid device clock' }
    $lease.StartMs = [long]$Matches[1] * 1000L + [int]$Matches[2] * 10
    $lease.DeadlineMs = $lease.StartMs + $lease.BudgetMs
    $start = @'
set -ef -o pipefail
{0}
{1}
run-as me.trinitrix.mirax sh -ec 'umask 077; set -C; test ! -L shared_prefs; test ! -L shared_prefs/mirax_session.xml
    test ! -e shared_prefs/mirax_session.xml.bak; test "$(sha256sum shared_prefs/mirax_session.xml)" = "{2}  shared_prefs/mirax_session.xml"
    test ! -L cache; mkdir -p cache; mkdir cache/mirax-windows-e2e; printf %s {3} > cache/mirax-windows-e2e/nonce'
{1}
read -r now rest < /proc/uptime; test "${{now%%.*}}" -lt {4}
exec am instrument -w -r --user 0 -e class me.trinitrix.mirax.ui.projection.RetainedInputDeviceTest#holdRetainedReceiver -e miraxRetained {3}:{5} me.trinitrix.mirax.test/androidx.test.runner.AndroidJUnitRunner
'@
    $profile = $cold.observerSha256['tools/windows-e2e/standard.xml']
    $start = $start.Replace("`r`n","`n") -f $lease.Idle,$absent,$profile,$lease.Nonce,([long]$Matches[1]+10),$lease.DeadlineMs
    $start | Out-File -NoClobber "$Dir/start.command"
    try {
        try {
            $lease.Stdout = [IO.FileStream]::new("$Dir/runner.log",'CreateNew','Write','Read',1)
            $lease.Stderr = [IO.FileStream]::new("$Dir/runner.err",'CreateNew','Write','Read',1)
            $job = Start-MiraxInputRead adb @('-s',$serial,'shell','-n',$start)
            $lease.Job = $job
            $handshakeError = $drains = $null
            try {
                $drains = [Threading.Tasks.Task[]]@($job.StandardOutput.BaseStream.CopyToAsync($lease.Stdout),
                    $job.StandardError.BaseStream.CopyToAsync($lease.Stderr))
                $lease.Frame = Wait-MiraxReceiverFrame $lease Ready
                $appPid = $lease.Frame.AppPid
                $binding = Confirm-MiraxCandidate @Identity -AppPid $appPid
                $cold.appPid = $appPid
                if (($binding | ConvertTo-Json -Depth 6) -cne ($cold | ConvertTo-Json -Depth 6)) { throw 'Receiver: candidate changed' }
                $binding | ConvertTo-Json -Depth 6 | Out-File -NoClobber "$Dir/candidate.json"
                Send-MiraxReceiverMarker $lease ack
                Wait-MiraxReceiverFrame $lease Acked
                if ($PrepareDashboard) {
                    Invoke-MiraxDashboardCheck $lease $Identity $binding $PrepareDashboard
                }
                Send-MiraxReceiverMarker $lease release
            } catch {
                $handshakeError = $_
                throw
            } finally {
                try {
                    $left = [int][Math]::Max(0L,$lease.BudgetMs + 15000L - $lease.Clock.ElapsedMilliseconds)
                    $timedOut = !$job.WaitForExit($left)
                    if ($timedOut) {
                        # Only retire this host adb client, never the daemon or the Android receiver.
                        if (!$job.HasExited) { $job.Kill() }
                        if (!$job.WaitForExit(2000)) { throw 'Receiver: adb client retirement unconfirmed' }
                    }
                    $job.ExitCode > "$Dir/runner.exit"
                    if (!$drains -or ![Threading.Tasks.Task]::WaitAll($drains,2000)) { throw 'Receiver: output did not drain' }
                    if ($timedOut) { throw 'Receiver: no timely terminal, check the device independently' }
                    if ($job.ExitCode -or $lease.Stderr.Length) { throw 'Receiver: instrumentation command failed' }
                } catch {
                    if (!$handshakeError) { throw }
                    $_ | Out-String | Out-File -LiteralPath "$Dir/retirement-error.log" -NoClobber -ErrorAction Continue
                } finally { $job.Dispose() }
            }
        } finally {
            try { if ($lease['Stderr']) { $lease.Stderr.Dispose() } }
            finally { if ($lease['Stdout']) { $lease.Stdout.Dispose() } }
        }
        Get-MiraxReceiverFrame $lease Finished ([IO.File]::ReadAllText("$Dir/runner.log"))
        $lease.Restoring = $true
        $rest = if ($PrepareDashboard) { $lease.RestIdle } else { $lease.Idle }
        $retired = "set -ef -o pipefail`n$rest`n$absent`necho retired"
        $result = Invoke-MiraxInputRead $lease adb @('-s',$serial,'shell','-n',$retired) @(0) ' pid-retirement'
        if ($result -isnot [string] -or $result -cne 'retired') { throw 'Receiver: PID retirement unconfirmed' }
        "Cold receiver retired: serial=$serial pid=$appPid" | Tee-Object -FilePath "$Dir/retired.log"
    } catch {
        if (!$lease['StartError']) { throw }
        $_ | Out-String | Out-File -LiteralPath "$Dir/withdrawal-error.log" -NoClobber -ErrorAction Continue
    }
    if ($lease['StartError']) { throw $lease.StartError }
    if ($PrepareDashboard -and !$lease.Listening) { throw 'Receiver: listening not confirmed' }
}
