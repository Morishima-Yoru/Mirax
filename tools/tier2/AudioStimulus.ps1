function Initialize-MiraxAudioStimulusNative {
    if ('MiraxTier2AudioStimulusNative' -as [type]) { return }
    Add-Type -ErrorAction Stop -TypeDefinition @'
using System;
using System.Buffers.Binary;
using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Threading;

public static class MiraxTier2AudioStimulusNative
{
    private const int SampleRate = 48000;
    private const int FirstHz = 750;
    private const int SecondHz = 1250;
    private const int ToneLength = SampleRate;
    private const int QuietLength = SampleRate;
    private const int TotalFrames = 2 * ToneLength + QuietLength;
    private const int MaxQueuedFrames = SampleRate / 10;
    private const int DeadlineMs = 6000;
    private const double Amplitude = 0.034;
    private static readonly Guid Pcm = new Guid("00000001-0000-0010-8000-00AA00389B71");
    private static readonly Guid Float = new Guid("00000003-0000-0010-8000-00AA00389B71");

    [ComImport, Guid("BCDE0395-E52F-467C-8E3D-C4579291692E")]
    private class MMDeviceEnumerator { }

    [ComImport, Guid("A95664D2-9614-4F35-A746-DE8DB63617E6"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IMMDeviceEnumerator
    {
        [PreserveSig] int EnumAudioEndpoints(int dataFlow, uint stateMask, out IntPtr devices);
        [PreserveSig] int GetDefaultAudioEndpoint(int dataFlow, int role, out IMMDevice endpoint);
        [PreserveSig] int GetDevice([MarshalAs(UnmanagedType.LPWStr)] string id, out IMMDevice endpoint);
    }

    [ComImport, Guid("D666063F-1587-4E43-81F1-B948E807363F"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IMMDevice
    {
        [PreserveSig] int Activate(in Guid iid, uint clsCtx, IntPtr activationParams, [MarshalAs(UnmanagedType.IUnknown)] out object instance);
        [PreserveSig] int OpenPropertyStore(uint access, out IntPtr properties);
        [PreserveSig] int GetId(out IntPtr id);
        [PreserveSig] int GetState(out uint state);
    }

    [ComImport, Guid("1BE09788-6894-4089-8586-9A2A6C265AC5"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IMMEndpoint
    {
        [PreserveSig] int GetDataFlow(out int dataFlow);
    }

    [ComImport, Guid("1CB9AD4C-DBFA-4C32-B178-C2F568A703B2"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IAudioClient
    {
        [PreserveSig] int Initialize(int shareMode, uint flags, long bufferDuration, long periodicity, IntPtr format, IntPtr sessionGuid);
        [PreserveSig] int GetBufferSize(out uint frames);
        [PreserveSig] int GetStreamLatency(out long latency);
        [PreserveSig] int GetCurrentPadding(out uint frames);
        [PreserveSig] int IsFormatSupported(int shareMode, IntPtr format, out IntPtr closest);
        [PreserveSig] int GetMixFormat(out IntPtr format);
        [PreserveSig] int GetDevicePeriod(out long defaultPeriod, out long minimumPeriod);
        [PreserveSig] int Start();
        [PreserveSig] int Stop();
        [PreserveSig] int Reset();
        [PreserveSig] int SetEventHandle(IntPtr handle);
        [PreserveSig] int GetService(in Guid iid, [MarshalAs(UnmanagedType.IUnknown)] out object service);
    }

    [ComImport, Guid("F294ACFC-3146-4483-A7BF-ADDCA7C260E2"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IAudioRenderClient
    {
        [PreserveSig] int GetBuffer(uint frames, out IntPtr data);
        [PreserveSig] int ReleaseBuffer(uint frames, uint flags);
    }

    [ComImport, Guid("CD63314F-3FBA-4A1B-812C-EF96358728E7"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    private interface IAudioClock
    {
        [PreserveSig] int GetFrequency(out ulong frequency);
        [PreserveSig] int GetPosition(out ulong position, out ulong qpcPosition);
    }

    public sealed class Result
    {
        public string StartUtc { get; }
        public string EndUtc { get; }
        public int AHz => FirstHz;
        public int BHz => SecondHz;
        public int Rate => SampleRate;
        public int ToneFrames => ToneLength;
        public int QuietFrames => QuietLength;
        public int RenderedFrames { get; }
        public bool Succeeded => true;

        internal Result(DateTime start, DateTime end, int renderedFrames)
        {
            StartUtc = start.ToString("o");
            EndUtc = end.ToString("o");
            RenderedFrames = renderedFrames;
        }
    }

    private sealed class Failure : Exception
    {
        internal Failure(string message) : base(message) { }
    }

    private static string Describe(Exception error, string step) => error is Failure
        ? error.Message : $"WASAPI {step} failed (0x{unchecked((uint)error.HResult):X8}).";

    private static void Check(int status, string step)
    {
        if (status != 0) throw new Failure($"WASAPI {step} failed (0x{unchecked((uint)status):X8}).");
    }

    private static void RequireTime(Stopwatch elapsed, long parentDeadline)
    {
        if (elapsed.ElapsedMilliseconds >= DeadlineMs || Stopwatch.GetTimestamp() >= parentDeadline)
            throw new Failure("The WASAPI stimulus deadline expired.");
    }

    private static void RequireExactRenderDevice(string requested, string actual, int dataFlow)
    {
        if (dataFlow != 0 || !String.Equals(requested, actual, StringComparison.Ordinal))
            throw new Failure("The WASAPI endpoint is not the exact render device.");
    }

    private static void RequireActive(IMMDevice device)
    {
        Check(device.GetState(out uint state), "IMMDevice.GetState");
        if (state != 1) throw new Failure("The WASAPI endpoint is not active.");
    }

    private static string ReadDeviceId(IMMDevice device)
    {
        IntPtr id = IntPtr.Zero;
        try
        {
            Check(device.GetId(out id), "IMMDevice.GetId");
            return Marshal.PtrToStringUni(id);
        }
        finally { Marshal.FreeCoTaskMem(id); }
    }

    private static int ReadFrameBytes(IntPtr format)
    {
        var unsupported = new Failure("The WASAPI mix format is not supported.");
        if (format == IntPtr.Zero) throw unsupported;
        // WAVEFORMATEX is packed; the extensible layout appends valid bits, mask, and subtype.
        int tag = (ushort)Marshal.ReadInt16(format, 0);
        int bits = Marshal.ReadInt16(format, 14);
        int frameBytes = 2 * bits / 8;
        int extra = Marshal.ReadInt16(format, 16);
        if ((bits != 16 && bits != 32) || Marshal.ReadInt16(format, 2) != 2 ||
            Marshal.ReadInt32(format, 4) != SampleRate || Marshal.ReadInt32(format, 8) != SampleRate * frameBytes ||
            Marshal.ReadInt16(format, 12) != frameBytes) throw unsupported;
        if (tag == 0xFFFE)
        {
            if (extra != 22 || Marshal.ReadInt16(format, 18) != bits || Marshal.ReadInt32(format, 20) != 3)
                throw unsupported;
            Guid subtype = Marshal.PtrToStructure<Guid>(IntPtr.Add(format, 24));
            tag = subtype == Pcm ? 1 : subtype == Float ? 3 : 0;
        }
        else if (extra != 0) throw unsupported;
        if (!((tag == 1 && bits == 16) || (tag == 3 && bits == 32))) throw unsupported;
        return frameBytes;
    }

    private static byte[] BuildSequence(int frameBytes)
    {
        byte[] samples = new byte[TotalFrames * frameBytes];
        void WriteStereo(int index, int hz, int phaseFrame)
        {
            int offset = index * frameBytes;
            double sample = Amplitude * Math.Sin(Math.Tau * hz * phaseFrame / SampleRate);
            if (frameBytes == 4)
                BinaryPrimitives.WriteInt16LittleEndian(samples.AsSpan(offset), (short)Math.Round(sample * 32768));
            else
                BinaryPrimitives.WriteSingleLittleEndian(samples.AsSpan(offset), (float)sample);
            Buffer.BlockCopy(samples, offset, samples, offset + frameBytes / 2, frameBytes / 2);
        }
        for (int frame = 0; frame < ToneLength; frame++)
        {
            WriteStereo(frame, FirstHz, frame);
            WriteStereo(ToneLength + QuietLength + frame, SecondHz, frame);
        }
        return samples;
    }

    private static int PlanWrite(int queued, uint padding, int limit)
    {
        if (padding > Math.Min(queued, limit)) throw new Failure("The WASAPI render padding is invalid.");
        if (queued != 0 && queued < TotalFrames && padding == 0)
            throw new Failure("The WASAPI render queue underrun was observed.");
        return Math.Min(limit - (int)padding, TotalFrames - queued);
    }

    private static bool ClockReachedEnd(int status, ulong position, ulong target)
    {
        if (status == 1) return false; // S_FALSE does not certify an accurate position.
        Check(status, "IAudioClock.GetPosition");
        return position >= target;
    }

    public static Result Render(string endpointId, long parentDeadline)
    {
        var elapsed = Stopwatch.StartNew();
        object enumerator = null, clientObject = null, renderObject = null, clockObject = null;
        IMMDevice device = null;
        IAudioClient client = null;
        IAudioRenderClient render = null;
        IntPtr format = IntPtr.Zero;
        bool holdingBuffer = false, stopNeeded = false, failed = false;
        Result result = null;

        void NoteFailure(Exception error, string step)
        {
            failed = true;
            // Write before cleanup, which may block in the failed WASAPI session.
            try { Console.WriteLine("FAIL " + Describe(error, step)); }
            catch (System.IO.IOException) { } // The parent pipe is gone; still attempt cleanup.
        }
        void Clean(string step, Action action)
        {
            try { action(); }
            catch (Exception error) { NoteFailure(error, step); }
        }
        void Release(string name, object instance)
        {
            if (instance != null) Clean("release " + name, () => Marshal.ReleaseComObject(instance));
        }

        try
        {
            RequireTime(elapsed, parentDeadline);
            enumerator = new MMDeviceEnumerator();
            Check(((IMMDeviceEnumerator)enumerator).GetDevice(endpointId, out device), "IMMDeviceEnumerator.GetDevice");
            if (device == null) throw new Failure("WASAPI GetDevice returned no endpoint.");
            Check(((IMMEndpoint)device).GetDataFlow(out int dataFlow), "IMMEndpoint.GetDataFlow");
            RequireExactRenderDevice(endpointId, ReadDeviceId(device), dataFlow);
            RequireActive(device);
            RequireTime(elapsed, parentDeadline);

            Check(device.Activate(typeof(IAudioClient).GUID, 1, IntPtr.Zero, out clientObject), "IMMDevice.Activate"); // CLSCTX_INPROC_SERVER
            client = (IAudioClient)clientObject;
            Check(client.GetMixFormat(out format), "IAudioClient.GetMixFormat");
            int frameBytes = ReadFrameBytes(format);
            byte[] samples = BuildSequence(frameBytes);
            RequireTime(elapsed, parentDeadline);
            // Shared mode, no stream flags or conversion; use the unmodified mix format and request 100 ms.
            Check(client.Initialize(0, 0, 1000000, 0, format, IntPtr.Zero), "IAudioClient.Initialize");
            Check(client.GetBufferSize(out uint capacity), "IAudioClient.GetBufferSize");
            if (capacity == 0) throw new Failure("WASAPI returned no render capacity.");
            int limit = (int)Math.Min(capacity, (uint)MaxQueuedFrames);
            Check(client.GetService(typeof(IAudioRenderClient).GUID, out renderObject), "IAudioClient.GetService for render");
            render = (IAudioRenderClient)renderObject;
            Check(client.GetService(typeof(IAudioClock).GUID, out clockObject), "IAudioClient.GetService for clock");
            var clock = (IAudioClock)clockObject;
            Check(clock.GetFrequency(out ulong frequency), "IAudioClock.GetFrequency");
            if (frequency == 0 || frequency > ulong.MaxValue / (TotalFrames / SampleRate))
                throw new Failure("The WASAPI stream clock frequency is invalid.");
            ulong target = frequency * (TotalFrames / SampleRate);
            Check(clock.GetPosition(out ulong origin, out _), "IAudioClock.GetPosition before start");
            if (origin != 0) throw new Failure("The WASAPI stream clock did not start at zero.");

            int submitted = 0;
            void Queue(int frames)
            {
                if (frames == 0) return;
                RequireTime(elapsed, parentDeadline);
                Check(render.GetBuffer((uint)frames, out IntPtr buffer), "IAudioRenderClient.GetBuffer");
                holdingBuffer = true;
                if (buffer == IntPtr.Zero) throw new Failure("WASAPI returned a null render buffer.");
                Marshal.Copy(samples, submitted * frameBytes, buffer, frames * frameBytes);
                RequireTime(elapsed, parentDeadline);
                holdingBuffer = false;
                Check(render.ReleaseBuffer((uint)frames, 0), "IAudioRenderClient.ReleaseBuffer");
                submitted += frames;
            }

            Check(client.GetCurrentPadding(out uint initialPadding), "IAudioClient.GetCurrentPadding before start");
            Queue(PlanWrite(submitted, initialPadding, limit));
            RequireActive(device);
            DateTime start = DateTime.UtcNow;
            // Do not start unless the parent's remaining window can hold the full sequence.
            RequireTime(elapsed, parentDeadline - Stopwatch.Frequency * (TotalFrames / SampleRate));
            stopNeeded = true;
            Check(client.Start(), "IAudioClient.Start");
            while (true)
            {
                RequireTime(elapsed, parentDeadline);
                RequireActive(device);
                Check(client.GetCurrentPadding(out uint padding), "IAudioClient.GetCurrentPadding");
                int frames = PlanWrite(submitted, padding, limit);
                if (submitted == TotalFrames && padding == 0 &&
                    ClockReachedEnd(clock.GetPosition(out ulong position, out _), position, target)) break;
                Queue(frames);
                Thread.Sleep(5);
            }
            DateTime end = DateTime.UtcNow;
            if (end <= start) throw new Failure("The WASAPI playback UTC interval is invalid.");
            result = new Result(start, end, submitted);
        }
        catch (Exception error) { NoteFailure(error, "operation"); }
        finally
        {
            if (holdingBuffer) Clean("abort buffer", () => Check(render.ReleaseBuffer(0, 0), "IAudioRenderClient.ReleaseBuffer (abort)"));
            if (stopNeeded) Clean("stop stream", () => Check(client.Stop(), "IAudioClient.Stop"));
            if (result != null && !failed) Clean("post-stop endpoint state", () => RequireActive(device));
            Release("IAudioClock", clockObject);
            Release("IAudioRenderClient", renderObject);
            Release("IAudioClient", clientObject);
            Release("IMMDevice", device);
            Release("IMMDeviceEnumerator", enumerator);
            Marshal.FreeCoTaskMem(format);
        }
        if (!failed) Clean("operation", () => RequireTime(elapsed, parentDeadline));
        return failed ? null : result;
    }
}
'@
}

function Test-MiraxAudioStimulusEndpointId($Value) {
    $Value -is [string] -and $Value.Length -le 1024 -and -not [string]::IsNullOrWhiteSpace($Value) -and
        $Value -ceq $Value.Trim() -and $Value -notmatch '[\x00-\x1F\x7F]'
}

function Invoke-MiraxAudioStimulusWorker {
    $ErrorActionPreference = 'Stop'
    $failure = 'The audio stimulus worker could not initialize.'
    try {
        if ([Threading.Thread]::CurrentThread.GetApartmentState() -ne 'STA') { throw $failure }
        Initialize-MiraxAudioStimulusNative *> $null
        $inputPipe = [IO.StreamReader]::new([Console]::OpenStandardInput(), [Text.UTF8Encoding]::new($false, $true), $false)
        [Console]::WriteLine('READY')
        $failure = 'The audio stimulus worker rejected its input.'
        [long]$deadline = 0
        if (-not [long]::TryParse($inputPipe.ReadLine(), 'None', [cultureinfo]::InvariantCulture, [ref]$deadline)) { throw $failure }
        $endpointId = $inputPipe.ReadLine()
        if (-not (Test-MiraxAudioStimulusEndpointId $endpointId)) { throw $failure }

        $failure = 'The audio stimulus worker failed unexpectedly.'
        $result = [MiraxTier2AudioStimulusNative]::Render($endpointId, $deadline)
        if ($null -eq $result) { return 1 }
        [Console]::WriteLine(('OK', $result.StartUtc, $result.EndUtc, $result.AHz, $result.BHz, $result.Rate,
            $result.ToneFrames, $result.QuietFrames, $result.RenderedFrames, $result.Succeeded -join ' '))
        return 0
    } catch {
        [Console]::WriteLine("FAIL $failure")
        return 1
    }
}

function Start-MiraxAudioStimulusProcess([string]$Command) {
    $info = [Diagnostics.ProcessStartInfo]::new([IO.Path]::Combine($PSHOME, 'pwsh.exe'))
    $info.UseShellExecute = $false
    $info.CreateNoWindow = $true
    $info.RedirectStandardInput = $true
    $info.RedirectStandardOutput = $true
    $info.RedirectStandardError = $true
    $info.StandardInputEncoding = [Text.UTF8Encoding]::new($false, $true)
    foreach ($argument in @('-NoProfile', '-NonInteractive', '-STA', '-EncodedCommand',
            [Convert]::ToBase64String([Text.Encoding]::Unicode.GetBytes($Command)))) {
        $info.ArgumentList.Add($argument)
    }
    [Diagnostics.Process]::Start($info)
}

function Get-MiraxAudioStimulusDeadline([int]$Milliseconds) {
    [Diagnostics.Stopwatch]::GetTimestamp() + [long]($Milliseconds * ([Diagnostics.Stopwatch]::Frequency / 1000.0))
}

function Get-MiraxAudioStimulusUtcNow { [DateTimeOffset]::UtcNow }

function Get-MiraxAudioStimulusLegDeadline([DateTimeOffset]$EndUtc) {
    # Sample the shared monotonic clock first so taking the UTC sample cannot extend the budget.
    $ticks = [Diagnostics.Stopwatch]::GetTimestamp()
    $remaining = ($EndUtc - (Get-MiraxAudioStimulusUtcNow)).TotalSeconds
    $ticks + [long][Math]::Floor($remaining * [Diagnostics.Stopwatch]::Frequency)
}

function Get-MiraxAudioStimulusRemaining([long]$Deadline) {
    $ticks = $Deadline - [Diagnostics.Stopwatch]::GetTimestamp()
    [Math]::Max(0, [int][Math]::Floor($ticks * 1000.0 / [Diagnostics.Stopwatch]::Frequency))
}

function Get-MiraxAudioStimulusDiagnostics([string]$Text) {
    # Treat pipe output as untrusted. Only known sentences and HRESULTs may cross this boundary.
    $steps = 'operation|abort buffer|stop stream|post-stop endpoint state|release (?:IAudioClock|IAudioRenderClient|IAudioClient|IMMDevice|IMMDeviceEnumerator)|IMMDeviceEnumerator\.GetDevice|IMMEndpoint\.GetDataFlow|IMMDevice\.(?:GetId|GetState|Activate)|IAudioClient\.(?:GetMixFormat|Initialize|GetBufferSize|GetService for (?:render|clock)|GetCurrentPadding(?: before start)?|Start|Stop)|IAudioRenderClient\.(?:GetBuffer|ReleaseBuffer(?: \(abort\))?)|IAudioClock\.(?:GetFrequency|GetPosition(?: before start)?)'
    $known = 'The audio stimulus worker (?:could not initialize|rejected its input|failed unexpectedly)|WASAPI (?:GetDevice returned no endpoint|returned no render capacity|returned a null render buffer)|The WASAPI (?:stimulus deadline expired|endpoint is not (?:active|the exact render device)|mix format is not supported|render padding is invalid|render queue underrun was observed|stream clock (?:frequency is invalid|did not start at zero)|playback UTC interval is invalid)'
    foreach ($line in ($Text -split '\r?\n')) {
        if ($line -cmatch "\AFAIL ((?:$known|WASAPI (?:$steps) failed \(0x[0-9A-F]{8}\))\.)\z") { $Matches[1] }
    }
}

function ConvertFrom-MiraxAudioStimulusReceipt([string]$Text) {
    $invalid = 'The audio stimulus worker returned an invalid receipt.'
    $utc = '[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}\.[0-9]{7}Z'
    if ($Text -cnotmatch "\AOK ($utc) ($utc) 750 1250 48000 48000 48000 144000 True\r?\n\z") { throw $invalid }
    $start = $Matches[1]
    $end = $Matches[2]
    $startTime = $endTime = [datetime]::MinValue
    if (-not [datetime]::TryParseExact($start, 'o', [cultureinfo]::InvariantCulture, 'RoundtripKind', [ref]$startTime) -or
        -not [datetime]::TryParseExact($end, 'o', [cultureinfo]::InvariantCulture, 'RoundtripKind', [ref]$endTime) -or
        $endTime -le $startTime) { throw $invalid }
    [pscustomobject]@{
        StartUtc = $start; EndUtc = $end; AHz = 750; BHz = 1250; Rate = 48000
        ToneFrames = 48000; QuietFrames = 48000; RenderedFrames = 144000; Succeeded = $true
    }
}

function Invoke-MiraxAudioStimulusProcess([string]$EndpointId, [scriptblock]$CheckLink, [string]$Command,
    [DateTimeOffset]$EndUtc, [int]$ReadyMs = 10000, [int]$RenderMs = 8000) {
    $worker = $output = $readyLine = $receipt = $failure = $null
    $tooLate = 'Audio stimulus requires at least three seconds before EndUtc.'
    $minimumTicks = 3 * [Diagnostics.Stopwatch]::Frequency
    $timeout = 'The audio stimulus worker deadline expired.'
    $phase = $tooLate
    try {
        $legDeadline = Get-MiraxAudioStimulusLegDeadline $EndUtc
        if ($legDeadline - [Diagnostics.Stopwatch]::GetTimestamp() -lt $minimumTicks) { throw $phase }
        $phase = 'The audio stimulus worker could not start.'
        $readyDeadline = [Math]::Min($legDeadline, (Get-MiraxAudioStimulusDeadline $ReadyMs))
        $worker = Start-MiraxAudioStimulusProcess $Command
        $phase = 'The audio stimulus worker did not become ready.'
        $stderr = $worker.StandardError.ReadToEndAsync()
        $ready = $worker.StandardOutput.ReadLineAsync()
        if (-not $ready.Wait((Get-MiraxAudioStimulusRemaining $readyDeadline))) { throw $phase }
        $readyLine = $ready.Result
        if ($readyLine -cne 'READY' -or (Get-MiraxAudioStimulusRemaining $readyDeadline) -eq 0) { throw $phase }
        $output = $worker.StandardOutput.ReadToEndAsync()

        $phase = 'Audio stimulus link check failed before activation.'
        & $CheckLink *> $null
        # Windows Stopwatch timestamps use the same system counter in both processes.
        $phase = $tooLate
        $deadline = [Math]::Min($legDeadline, (Get-MiraxAudioStimulusLegDeadline $EndUtc))
        $deadline = [Math]::Min($deadline, (Get-MiraxAudioStimulusDeadline $RenderMs))
        if ($deadline - [Diagnostics.Stopwatch]::GetTimestamp() -lt $minimumTicks) { throw $phase }
        $phase = 'The audio stimulus worker input failed.'
        $write = $worker.StandardInput.WriteLineAsync($deadline.ToString([cultureinfo]::InvariantCulture) + "`n" + $EndpointId)
        if (-not $write.Wait((Get-MiraxAudioStimulusRemaining $deadline))) { $phase = $timeout; throw $phase }
        $phase = $timeout
        if (-not $worker.WaitForExit((Get-MiraxAudioStimulusRemaining $deadline)) -or
            -not $output.Wait((Get-MiraxAudioStimulusRemaining $deadline)) -or
            -not $stderr.Wait((Get-MiraxAudioStimulusRemaining $deadline)) -or
            (Get-MiraxAudioStimulusRemaining $deadline) -eq 0) { throw $phase }
        $phase = 'The audio stimulus worker failed.'
        if ($worker.ExitCode -ne 0 -or $stderr.Result.Length -ne 0) { throw $phase }
        $phase = 'The audio stimulus worker returned an invalid receipt.'
        $receipt = ConvertFrom-MiraxAudioStimulusReceipt $output.Result
    } catch { $failure = $phase }
    finally {
        if ($null -ne $worker) {
            $reaped = $false
            try {
                if (-not $worker.HasExited) {
                    try { $worker.Kill() } catch { if (-not $worker.HasExited) { throw } }
                }
                $reaped = $worker.WaitForExit(2000)
            } catch { $reaped = $false }
            if ($failure -and $reaped) {
                $text = $readyLine
                try { if ($null -ne $output -and $output.Wait(250)) { $text = $output.Result } } catch { $text = $null }
                $diagnostics = @(Get-MiraxAudioStimulusDiagnostics $text)
                if ($diagnostics.Count) { $failure += ' ' + ($diagnostics -join ' ') }
            }
            try { $worker.Dispose() } catch { $reaped = $false }
            if (-not $reaped) { $failure = ("$failure The audio stimulus worker could not be reaped.").TrimStart() }
        }
    }
    if ($failure) { throw $failure }
    try { & $CheckLink *> $null }
    catch { throw 'Audio stimulus link check failed after playback.' }
    $receipt
}

function Invoke-MiraxAudioStimulus {
    <#
    .SYNOPSIS
        Queues a fixed low-level WASAPI stimulus on one already attributed Windows render endpoint.
    .DESCRIPTION
        Requires PowerShell 7.5+ on Windows. The UTC interval covers Start through verified drain.
        Success measures this host stream only, not sink playback. Failure throws without a receipt.
        The private STA worker has up to 10 seconds to become ready and up to 8 seconds from handoff to exit, bounded by EndUtc.
    .PARAMETER EndpointId
        The complete, unchanged, caller-attributed WASAPI render endpoint ID.
    .PARAMETER EndUtc
        The explicit DateTimeOffset end of the current leg. No handoff with under three seconds remaining.
    .PARAMETER CheckLink
        A trusted, bounded scriptblock that throws if attribution is not current. The caller's
        process runs it just before sending the ID and again after successful playback and cleanup.
    #>
    [CmdletBinding()]
    param([object]$EndpointId, [object]$CheckLink, [object]$EndUtc)

    $ErrorActionPreference = 'Stop'
    $ProgressPreference = 'SilentlyContinue'
    if (-not (Test-MiraxAudioStimulusEndpointId $EndpointId)) { throw 'An explicit WASAPI endpoint ID is required.' }
    if ($CheckLink -isnot [scriptblock]) { throw 'A trusted CheckLink scriptblock is required.' }
    if ($EndUtc -isnot [DateTimeOffset]) { throw 'Audio stimulus requires an explicit DateTimeOffset EndUtc.' }
    if ($PSVersionTable.PSVersion -lt [version]'7.5' -or -not $IsWindows) { throw 'The WASAPI stimulus requires PowerShell 7.5+ on Windows.' }

    $path = $PSCommandPath.Replace("'", "''")
    Invoke-MiraxAudioStimulusProcess $EndpointId $CheckLink ". '$path'; exit (Invoke-MiraxAudioStimulusWorker)" -EndUtc $EndUtc
}
