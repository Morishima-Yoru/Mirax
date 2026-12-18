# The measured peer and its original port pair must still be live when the Cast pane is reopened.
function Assert-MiraxInputFlows($First, $Current, [int]$Port, [DateTimeOffset]$Dispatch) {
    if ($Port -lt 1 -or $Port -gt 65535 -or $Port -eq 7236) { throw 'Input: no UIBC port' }
    $sample = $Current.PSObject.Copy()
    $sample | Add-Member -NotePropertyName ActionUtc -NotePropertyValue $sample.StartedUtc
    $match = Compare-MiraxLink $First $sample $Port
    if ($match.BindingIssue -or !$match.Rtsp.SameFlowEstablished -or !$match.Uibc.SameFlowEstablished -or
        $match.Rtsp.PossibleReplacements.Count -or $match.Rtsp.SameFlow.Count -ne 1 -or $match.Uibc.SameFlow.Count -ne 1 -or
        $First.Connections.Count -ne 2 -or $Current.Connections.Count -ne 2) { throw 'Input: original RTSP and UIBC pair not verified' }
    $rtsp = $match.Rtsp.PriorEstablished[0]
    $uibc = $match.Uibc.PriorEstablished[0]
    if ($rtsp.OwningProcess -ne $uibc.OwningProcess -or $rtsp.LocalAddress -cne $uibc.LocalAddress -or
        [DateTimeOffset]$rtsp.CreationTimeUtc -lt $Dispatch -or [DateTimeOffset]$uibc.CreationTimeUtc -lt $Dispatch) {
        throw 'Input: socket owner, source or creation time mismatch'
    }
}

function Read-MiraxInputRoutes($Guard, $Target, $Dir, [ValidateSet('initial','enabled','handoff','restored')]$Step) {
    $routes = @(Invoke-MiraxInputCheck $Guard {
        $raw = Invoke-MiraxInputObservation $Guard Routes
        try { $items = ConvertFrom-Json -InputObject $raw -NoEnumerate -DateKind String -ErrorAction Stop }
        catch { throw [IO.IOException]::new("Input: invalid route observation ($($_.Exception.GetType().Name))") }
        if ($items -isnot [array]) { throw [IO.IOException]::new('Input: missing route inventory') }
        $items
    })
    $sample = [ordered]@{Utc=[DateTimeOffset]::UtcNow.ToString('o');Nonce=$Guard.Nonce;Target=$Target;Routes=$routes;
        Mapped=(Test-MiraxPointerMapping $routes $Target.Screen $Target.Left $Target.Top $Target.Width $Target.Height)}
    $sample | ConvertTo-Json -Depth 5 | Out-File -NoClobber "$Dir/input-$Step.json"
    return $sample
}

# Only credit newly enumerated digitizers on an otherwise empty dedicated host.
function Assert-MiraxInputRoutes($Target, $Disconnected, $Initial, $Enabled) {
    if ($Disconnected -isnot [array] -or $Disconnected.Count -or $Initial -isnot [array] -or
        $Enabled -isnot [array] -or !$Enabled.Count) { throw 'Input: no dedicated console baseline' }
    foreach ($set in $Initial,$Enabled) {
        if (!$set.Count) { continue }
        if ($set.Count -ne 11 -or @($set | Where-Object Kind -ceq 'Pen').Count -ne 1 -or
            @($set | Where-Object MaxContacts -ne 1).Count -or !(Test-MiraxPointerMapping $set $Target.Screen `
                $Target.Left $Target.Top $Target.Width $Target.Height)) { throw 'Input: unexpected digitizer mapping' }
    }
    if ($Initial.Count -and @($Enabled | Where-Object DeviceSha256 -in $Initial.DeviceSha256).Count) {
        throw 'Input: competing or reused digitizer handle'
    }
}

function Assert-MiraxRestoreOwner($Booking, [int]$SessionId, $Original) {
    $before = Get-MiraxOriginalCastInspection $Booking $Original $SessionId
    $current = Get-MiraxCastSurfaceOwner $Booking $before $SessionId
    if ($current.StartUtc -ne $before.OwnerStartUtc -or $current.Path -cne $before.OwnerPath) {
        throw 'Input: original ShellHost no longer owns the console'
    }
}

# Only a witnessed pane closure allows a new UIA identity. The original intent and ShellHost must survive.
function Assert-MiraxRestorePane($Booking, [int]$SessionId, $Original, $Current, [switch]$Reopened) {
    try {
        $before = Get-MiraxOriginalCastInspection $Booking $Original $SessionId
        $after = Get-MiraxOriginalCastInspection $Booking $Current $SessionId
        if (!$Reopened) { Assert-MiraxConnectedConsentBinding $before $after }
    } catch { throw "Input: $($_.Exception.Message)" }
    if ($before.UibcToggleState -cne 'Off' -or $after.UibcToggleState -cnotin 'On','Off' -or
        $before.SelectedMode -cne '延伸' -or $after.SelectedMode -cne '延伸' -or
        $before.OwnerId -ne $after.OwnerId -or $before.OwnerPath -cne $after.OwnerPath -or
        $before.OwnerStartUtc -ne $after.OwnerStartUtc) { throw 'Input: not the original Cast connection' }
}

# Match both the hidden HWND's physical client and its monitor against the parent's signed rectangle.
function Assert-MiraxPreviewPlacement($ExpectedScreen, $ExpectedBounds, $Screen, [Drawing.Rectangle]$Client) {
    if ($Screen.Primary -ne $false -or $Screen.DeviceName -cne $ExpectedScreen -or !$Client.Equals($Screen.Bounds) -or
        $ExpectedBounds -cne "px:$($Client.X),$($Client.Y),$($Client.Width),$($Client.Height)") {
        throw 'Input: hidden preview outside the original display'
    }
}

# JSON carries comparison data only. It cannot replace an in-process consent inspection.
function ConvertFrom-MiraxPreviewPane([string]$Json) {
    $pane = ConvertFrom-Json -InputObject $Json -DateKind Utc
    $pane.OwnerId = [int]$pane.OwnerId
    $pane.SessionId = [int]$pane.SessionId
    return $pane
}

function Assert-MiraxPreviewPane($Booking, $Pane, [int]$SessionId) {
    try {
        Assert-MiraxIdlePickerBinding $Booking $Pane $SessionId
        $live = (Get-MiraxConnectedState $Booking $SessionId Inspect -Consent).Summary
        Assert-MiraxConnectedConsentBinding $Pane $live
        if ($Pane.UibcToggleState -cne 'Off' -or $live.UibcToggleState -cne 'On') { throw 'Unexpected consent' }
    } catch { throw 'Input: preview no longer has the original foreground Cast pane' }
}

# The three-tick preview cannot listen, even when given a valid watch nonce.
function Open-MiraxPreviewChannel([IO.Stream]$Pipe, [string]$Nonce, [int]$Seconds) {
    $command = [MiraxPreviewForm]::ReadCommand($Pipe)
    if (!$command.Wait(8000)) { throw 'Input: preview handshake expired' }
    if ($Seconds -eq 3 -and $command.Result -ceq 'SHOW') { return }
    if ($Seconds -ne 28 -or $Nonce -cnotmatch '\A[0-9a-f]{32}\z' -or $command.Result -cne "WATCH $Nonce") {
        throw 'Input: preview not armed'
    }
    @{Pipe=$Pipe;Nonce=$Nonce;Pending=[MiraxPreviewForm]::ReadCommand($Pipe);Contact=$null;Done=$false}
}

# Closing without a dispatch receipt preserves observations but can never authorize a marker.
function Close-MiraxContact($Channel, $Dispatch = $null) {
    if (!$Channel -or $Channel.Done) { return }
    $Channel.Done = $true
    if (!$Channel.Contact) { return }
    $Channel.Contact.Dispose()
    if ($Dispatch -and (!$Channel.Pending.IsCompletedSuccessfully -or ![MiraxPreviewForm]::ParentWaiting())) {
        $Dispatch = $null
    }
    $receipt = Complete-MiraxArm $Channel.Contact $Channel.Nonce $Channel.Handle $Dispatch
    [Console]::WriteLine('CONTACT ' + ($receipt | ConvertTo-Json -Depth 5 -Compress))
    return $receipt
}

# Called on the STA only after this sample verifies the original display and foreground HWND.
function Update-MiraxContact($Channel, [IntPtr]$Handle, [int]$Ticks, [DateTimeOffset]$Until,
    [scriptblock]$Attach, [scriptblock]$CheckResponse) {
    if ($Channel.Done) { return }
    try {
        if ([DateTimeOffset]::UtcNow -ge $Until) { throw 'Input: contact window expired' }
        if (!$Channel.Contact) {
            if (!$Channel.Pending.IsCompleted) { return }
            if ($Ticks -lt 2 -or $Handle -eq [IntPtr]::Zero) { throw 'Input: premature contact request' }
            $request = ConvertFrom-MiraxArmRequest $Channel.Pending.Result $Channel.Nonce
            if ([DateTimeOffset]::UtcNow.AddMilliseconds($request.TimeoutMs) -ge $Until) { throw 'Input: arm exceeds window' }
            $Channel.Handle = $Handle
            $Channel.Contact = & $Attach $request
            $armed = New-MiraxArmReceipt $Channel.Contact $Channel.Nonce $Handle
            $Channel.Pending = [MiraxPreviewForm]::ReadCommand($Channel.Pipe)
            if ($armed.Arm.Utc.AddMilliseconds($armed.Arm.TimeoutMs) -ge $Until -or $Channel.Pending.IsCompleted) {
                throw 'Input: invalid handoff before ARMED'
            }
            [Console]::WriteLine('ARMED ' + ($armed | ConvertTo-Json -Depth 4 -Compress))
            [Console]::Out.Flush()
            return
        }
        if ($Handle -ne $Channel.Handle) { throw 'Input: contact window changed' }
        $Channel.Contact.Check()
        if ($Channel.Contact.Failure) { return Close-MiraxContact $Channel }
        if (!$Channel.Pending.IsCompleted) { return }
        $line = $Channel.Pending.Result
        if ($line -and !$Channel.Contact.Up -and [MiraxPreviewForm]::ParentWaiting()) { return }
        $receipt = Close-MiraxContact $Channel $line
        if ($receipt.Tag) {
            # CONTACT records delivery, not permission to paint after a blocking stdout write.
            $ready = if ($CheckResponse) { & $CheckResponse }
            if ($ready -isnot [bool] -or !$ready -or ![MiraxPreviewForm]::ParentWaiting() -or
                [DateTimeOffset]::UtcNow -ge $Until) { throw 'Input: response target lost' }
        }
        return $receipt
    } catch {
        $null = Close-MiraxContact $Channel
        throw
    }
}

# A distinct nonce prevents this focus check from ever crediting the later video captures.
function Start-MiraxPreview($Target, $Guard) {
    $info = [Diagnostics.ProcessStartInfo]::new("$PSHOME/pwsh.exe")
    $info.UseShellExecute = $false
    $info.CreateNoWindow = $true
    $info.RedirectStandardInput = $info.RedirectStandardOutput = $info.RedirectStandardError = $true
    $info.StandardInputEncoding = [Text.Encoding]::ASCII
    foreach ($arg in @('-NoProfile','-NonInteractive','-STA','-File',"$PSScriptRoot/Show-WindowsPattern.ps1",'-Show','-Seconds','3',
        '-ExpectedScreen',$Target.Screen,'-Nonce',[Guid]::NewGuid().ToString('N'),'-InputMonitorSha256',$Target.MonitorSha256,
        '-InputPane',($Guard.Connection | ConvertTo-Json -Compress),'-InputUntil',$Guard.EndUtc.AddSeconds(-45).ToString('o'),
        '-InputBounds',"px:$($Target.Left),$($Target.Top),$($Target.Width),$($Target.Height)")) {
        $info.ArgumentList.Add($arg)
    }
    [Diagnostics.Process]::Start($info)
}

function Save-MiraxPreviewOutput($Dir, $Stdout, $Stderr) {
    if ($Stdout.IsCompletedSuccessfully) { $Stdout.Result | Out-File -NoClobber "$Dir/preview.log" }
    if ($Stderr.IsCompletedSuccessfully) { $Stderr.Result | Out-File -NoClobber "$Dir/preview.err" }
}

# Windows can delegate only foreground rights this process already has, to this live child only.
function Grant-MiraxPreviewForeground([Diagnostics.Process]$Job, $Connection) {
    if ($Job.HasExited -or $Job.SessionId -ne $Connection.SessionId -or
        $Job.SessionId -ne [MiraxCastShortcut]::WTSGetActiveConsoleSessionId() -or
        [MiraxCastWindows]::GetForegroundWindow() -ne [IntPtr]$Connection.ControlCenterHandle -or
        [MiraxCastWindows]::OwnerId([IntPtr]$Connection.ControlCenterHandle) -ne $Connection.OwnerId) {
        throw 'Input: preview or Cast owner changed'
    }
    return [MiraxCastShortcut]::AllowPreview($Job.Id)
}

function Invoke-MiraxPointerPreview($Guard, $Target, $Dir, [scriptblock]$CheckLink) {
    if (!$CheckLink -or $Guard.Restoring -or !$Guard.Attempted -or $Guard.WindowStarted -or $Guard.Failure -or $Guard.Lost -or
        $Target.Screen -cnotmatch '^\\\\\.\\DISPLAY[0-9]+$' -or $Target.MonitorSha256 -cnotmatch '^[a-f0-9]{64}$' -or
        (Get-MiraxInputWait $Guard) -lt 8000) { throw 'Input: no bound preview window' }
    # Cold UIA and C# initialization may exceed six seconds before the child can accept SHOW.
    $phaseMs = 14000
    $watch = [Diagnostics.Stopwatch]::StartNew()
    function PreviewTime([int]$Reserve = 2000) {
        $left = [Math]::Min([long](Get-MiraxInputWait $Guard -CapMs $phaseMs), $phaseMs - $watch.ElapsedMilliseconds)
        [int][Math]::Max(0L, $left - $Reserve)
    }
    $stdout = $stderr = $null
    $job = Start-MiraxPreview $Target $Guard
    try {
        $stderr = $job.StandardError.ReadToEndAsync()
        $ready = $job.StandardOutput.ReadLineAsync()
        if (!$ready.Wait((PreviewTime)) -or $ready.Result -cne 'READY' -or !(PreviewTime)) { throw 'Input: preview not ready' }
        $stdout = $job.StandardOutput.ReadToEndAsync()
        # The child waits eight seconds for SHOW after READY. Reserve the last two for retirement.
        $phaseMs = 8000
        $watch.Restart()
        $handoffEnd = $Guard.Clock.ElapsedMilliseconds + 6000
        function HandoffTime {
            if ([MiraxCastShortcut]::PatternWindow() -ne [IntPtr]::Zero) { throw 'Input: competing window' }
            $ms = $handoffEnd - $Guard.Clock.ElapsedMilliseconds
            if ($Guard.Lost -or $Guard.Failure -or $job.HasExited -or (Get-MiraxInputWait $Guard) -lt 8000 -or
                $ms -le 0) { throw 'Input: no time or binding for handoff' }
            return [int]$ms
        }
        $Guard.HandoffUntilMs = $handoffEnd
        try {
            & $CheckLink | Out-Null
            if ($Guard.Lost -or $Guard.Failure -or $job.HasExited -or (Get-MiraxInputWait $Guard) -le 2000) {
                throw 'Input: no time or binding for route check'
            }
            $handoff = Read-MiraxInputRoutes $Guard $Target $Dir handoff
        } finally { $Guard.Remove('HandoffUntilMs') }
        if (!$handoff.Mapped -or $Guard.EnabledRoutes.Count -ne 11 -or
            (Compare-Object $Guard.EnabledRoutes $handoff.Routes -Property DeviceSha256,Kind,MaxContacts -CaseSensitive)) {
            throw 'Input: digitizers changed before preview'
        }
        $null = HandoffTime
        $watch.Restart()
        $allowed = Grant-MiraxPreviewForeground $job $Guard.Connection
        Write-Host "Preview foreground delegation accepted=$allowed"
        $showWait = HandoffTime
        $Guard.WindowStarted = $true
        if (!$job.StandardInput.WriteLineAsync('SHOW').Wait($showWait) -or !$job.WaitForExit((PreviewTime)) -or
            ![Threading.Tasks.Task]::WaitAll(@($stdout,$stderr),(PreviewTime)) -or !(PreviewTime)) { throw 'Input: preview timed out' }
        if ($job.ExitCode -or $stderr.Result) { throw "Input: preview ended with exit $($job.ExitCode)" }
    } finally {
        try {
            if (!$job.HasExited) {
                try { $job.Kill() } catch { if (!$job.HasExited) { throw } }
                $null = $job.WaitForExit([Math]::Min(2000,(PreviewTime 0)))
            }
            $Guard.WindowRetired = $job.HasExited
            if ($stdout -and $stderr) { Save-MiraxPreviewOutput $Dir $stdout $stderr }
            if (!$Guard.WindowRetired) { throw 'Input: preview retirement unconfirmed' }
        } finally { $job.Dispose() }
    }
}
