param([string]$WorkerPeer)

function Get-MiraxInputObserverTopology {
    & "$PSScriptRoot/Show-WindowsPattern.ps1" -ReadTopology
}

function Get-MiraxInputObserverReply([string]$Peer, [string]$Request) {
    if ($Request -cnotmatch '\A([0-9a-f]{32}) (Topology|Link|Routes)\z') {
        throw [InvalidOperationException]::new('Input observer rejected the request.')
    }
    $sensor = $Matches[2]
    $header = "$($Matches[1]) $sensor $Peer"
    try {
        $lines = @(switch -CaseSensitive ($sensor) {
            'Topology' { Get-MiraxInputObserverTopology }
            'Link' { Get-MiraxLink -Peer $Peer | ConvertTo-Json -Depth 5 -Compress }
            'Routes' { ConvertTo-Json -InputObject @(Get-MiraxPointerRoutes) -Compress }
        })
        $reply = "$header $(ConvertTo-Json -InputObject $lines -Compress)"
        if ($reply.Length -lt 256KB) { return $reply }
    } catch {
        # Do not send host details or a partial observation across the pipe.
    }
    return "$header UNAVAILABLE"
}

function Wait-MiraxInputObserverTask($Task, [scriptblock]$Remaining) {
    $ms = & $Remaining
    if (!$ms -or !$Task.Wait($ms) -or !(& $Remaining)) { throw [TimeoutException]::new() }
    $Task.GetAwaiter().GetResult()
}

function Read-MiraxInputObserverLine($Reader, [int]$MaxChars, [scriptblock]$Remaining) {
    $line = [Text.StringBuilder]::new()
    $buffer = [char[]]::new([Math]::Min(4096, $MaxChars + 1))
    for (;;) {
        $count = if ($Remaining) {
            if (!(& $Remaining)) { throw [TimeoutException]::new() }
            Wait-MiraxInputObserverTask ($Reader.ReadAsync($buffer, 0, $buffer.Length)) $Remaining
        } else { $Reader.Read($buffer, 0, $buffer.Length) }
        if (!$count) {
            if ($line.Length) { throw [IO.IOException]::new('Incomplete observer frame.') }
            return $null
        }
        $lf = [Array]::IndexOf[char]($buffer, [char]10, 0, $count)
        $take = if ($lf -ge 0) { $lf } else { $count }
        if ($line.Length + $take -gt $MaxChars -or ($lf -ge 0 -and $lf -ne $count - 1)) {
            throw [IO.IOException]::new('Oversize or unsolicited observer frame.')
        }
        $null = $line.Append($buffer, 0, $take)
        if ($lf -ge 0) { return $line.ToString().TrimEnd([char]13) }
    }
}

function Invoke-MiraxInputObserverWorker([string]$Peer) {
    $ErrorActionPreference = 'Stop'
    $ProgressPreference = 'SilentlyContinue'
    . "$PSScriptRoot/Measure-Link.ps1"
    . "$PSScriptRoot/PointerRoute.ps1"
    if (!(Test-MiraxLinkIpv4 $Peer)) { throw 'Input observer startup binding is invalid.' }
    $encoding = [Text.UTF8Encoding]::new($false, $true)
    [Console]::OutputEncoding = $encoding
    $reader = [IO.StreamReader]::new([Console]::OpenStandardInput(), $encoding, $false)
    try {
        while ($null -ne ($request = Read-MiraxInputObserverLine $reader 48)) {
            [Console]::Out.WriteLine((Get-MiraxInputObserverReply $Peer $request))
            [Console]::Out.Flush()
        }
    } finally { $reader.Dispose() }
}

function Start-MiraxInputObserverProcess([string]$Peer) {
    $info = [Diagnostics.ProcessStartInfo]::new("$PSHOME/pwsh.exe")
    $info.UseShellExecute = $false
    $info.CreateNoWindow = $true
    $info.RedirectStandardInput = $info.RedirectStandardOutput = $info.RedirectStandardError = $true
    $info.StandardInputEncoding = $info.StandardOutputEncoding = [Text.UTF8Encoding]::new($false, $true)
    foreach ($arg in '-NoProfile','-NonInteractive','-STA','-File',"$PSScriptRoot/InputObserver.ps1",'-WorkerPeer',$Peer) {
        $info.ArgumentList.Add($arg)
    }
    [Diagnostics.Process]::Start($info)
}

function Remove-MiraxInputObserver($Guard, [scriptblock]$Remaining) {
    $observer = $Guard.Observer
    if ($null -eq $observer) { return }
    $observer.Retiring = $true
    $process = $observer.Process
    if ($null -ne $process) {
        $reapClock = [Diagnostics.Stopwatch]::StartNew()
        function ReapTime {
            return [int][Math]::Max(0L, [Math]::Min(2000L - $reapClock.ElapsedMilliseconds, [long](& $Remaining 0)))
        }
        if (!$process.HasExited) {
            try { $process.Kill() } catch { if (!$process.HasExited) { throw } }
        }
        if (!$process.WaitForExit((ReapTime))) { throw 'Observer process did not exit.' }
        if ($observer.Drain -and !$observer.Drain.Wait((ReapTime))) { throw 'Observer stderr did not drain.' }
        try {
            $process.StandardInput.Dispose()
            $process.StandardOutput.Dispose()
            $process.StandardError.Dispose()
        } finally { $process.Dispose() }
    }
    $Guard.Observer = $null
}

function Stop-MiraxInputObserver($Guard) {
    if ($null -eq $Guard.Observer) { return }
    try {
        Remove-MiraxInputObserver $Guard {
            if ($Guard['RetirementObservation']) { Get-MiraxInputWait $Guard } else { 2000 }
        }
    } catch {
        $cause = if ($Guard['RetirementObservation']) { $_.Exception }
        throw [InvalidOperationException]::new('Input: observer final reap was not confirmed.', $cause)
    }
}

# The parent owns the guard, calls serially and validates the returned sensor records.
function Invoke-MiraxInputObservation($Guard, [string]$Sensor) {
    $ErrorActionPreference = 'Stop'
    if ($Sensor -cnotin 'Topology','Link','Routes') { throw [ArgumentException]::new('Input: unknown observer sensor.') }
    $observer = $Guard.Observer
    if ($null -ne $observer -and ($observer.Busy -or $observer.Retiring)) {
        throw [InvalidOperationException]::new("Input: $Sensor observation has a pending request or unconfirmed reap.")
    }
    $observationClock = [Diagnostics.Stopwatch]::StartNew()
    $capMs = if ($Guard['RetirementObservation'] -and $Sensor -cin 'Link','Topology') { 14000 } else { 8000 }
    $observationLimit = Get-MiraxInputWait $Guard -CapMs $capMs
    $remaining = {
        param([int]$Reserve = 2000)
        $left = [Math]::Min([long](Get-MiraxInputWait $Guard -CapMs $capMs), $observationLimit - $observationClock.ElapsedMilliseconds)
        return [int][Math]::Max(0L, $left - $Reserve)
    }
    if (!(& $remaining)) { throw [TimeoutException]::new("Input: $Sensor observation budget exhausted before request.") }
    $phase = 'binding'
    try {
        if ($Guard.Peer -isnot [string] -or !(Test-MiraxLinkIpv4 $Guard.Peer) -or
            ($null -ne $observer -and $observer.Peer -cne $Guard.Peer)) {
            throw [InvalidOperationException]::new()
        }
        if ($null -eq $observer) {
            $phase = 'start'
            $observer = @{Peer=$Guard.Peer;Process=$null;Drain=$null;Busy=$true;Retiring=$false}
            $Guard.Observer = $observer
            $observer.Process = Start-MiraxInputObserverProcess $observer.Peer
            $observer.Drain = $observer.Process.StandardError.BaseStream.CopyToAsync([IO.Stream]::Null)
            if (!(& $remaining)) { throw [TimeoutException]::new() }
        }
        $observer.Busy = $true
        $phase = 'request'
        $process = $observer.Process
        if ($process.HasExited) { throw [IO.IOException]::new() }
        if (!(& $remaining)) { throw [TimeoutException]::new() }
        $id = [guid]::NewGuid().ToString('N')
        $null = Wait-MiraxInputObserverTask ($process.StandardInput.WriteLineAsync("$id $Sensor")) $remaining
        $null = Wait-MiraxInputObserverTask ($process.StandardInput.FlushAsync()) $remaining
        $phase = 'reply'
        $line = Read-MiraxInputObserverLine $process.StandardOutput 256KB $remaining
        if ($null -eq $line) { throw [IO.IOException]::new() }
        $fields = $line.Split([char]' ', 4, [StringSplitOptions]::None)
        if ($fields.Count -ne 4) { throw [IO.IOException]::new() }
        if ($fields[0] -cne $id -or $fields[1] -cne $Sensor -or $fields[2] -cne $observer.Peer -or $Guard.Peer -cne $observer.Peer) {
            $phase = 'identity'
            throw [InvalidOperationException]::new()
        }
        if ($fields[3] -ceq 'UNAVAILABLE') { $phase = 'query'; throw [IO.IOException]::new() }
        $lines = ConvertFrom-Json -InputObject $fields[3] -DateKind String -NoEnumerate
        if ($lines -isnot [array] -or !$lines.Count -or ($Sensor -cne 'Topology' -and $lines.Count -ne 1)) {
            throw [IO.IOException]::new()
        }
        foreach ($entry in $lines) {
            if ($entry -isnot [string] -or [string]::IsNullOrWhiteSpace($entry) -or $entry -match '[\r\n]') {
                throw [IO.IOException]::new()
            }
        }
        if ($process.HasExited -or $observer.Drain.IsFaulted) { throw [IO.IOException]::new() }
        if (!(& $remaining)) { throw [TimeoutException]::new() }
        $observer.Busy = $false
        return $lines
    } catch {
        $failure = $_.Exception
        $message = "Input: $Sensor observation failed during $phase"
        try { Remove-MiraxInputObserver $Guard $remaining }
        catch {
            $causes = [AggregateException]::new([Exception[]]@($failure, $_.Exception))
            throw [InvalidOperationException]::new("$message; worker reap unconfirmed.", $causes)
        }
        if ($failure -is [TimeoutException]) { throw [TimeoutException]::new("$message (deadline expired).") }
        if ($phase -cin 'binding','identity') { throw [InvalidOperationException]::new("$message (identity invalid).") }
        throw [IO.IOException]::new("$message (unavailable).")
    }
}

if ($PSBoundParameters.ContainsKey('WorkerPeer')) { Invoke-MiraxInputObserverWorker $WorkerPeer }
