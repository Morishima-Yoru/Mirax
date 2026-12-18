function Get-MiraxPointerContactSource {
    @'
public sealed class MiraxPointerContact : IDisposable {
    const uint InContact = MultiTouchProbe.POINTER_FLAG_INCONTACT;
    const uint DownFlag = MultiTouchProbe.POINTER_FLAG_DOWN;
    const uint UpdateFlag = MultiTouchProbe.POINTER_FLAG_UPDATE;
    const uint UpFlag = MultiTouchProbe.POINTER_FLAG_UP;
    const uint Canceled = MultiTouchProbe.POINTER_FLAG_CANCELED;
    const uint CaptureChanged = MultiTouchProbe.POINTER_FLAG_CAPTURECHANGED;

    public enum EventKind { Down, Up, Update, CaptureLost, WindowLost }
    public struct Packet {
        public EventKind Event;
        public uint MessageId, Id, Type, Flags, HistoryCount;
        public bool ReadOk, TargetMatches, DownVerified;
        public int X, Y, PredictedX, PredictedY;
        public ulong PerformanceCount;
        public string DeviceSha256;
    }
    public sealed class ArmRecord(string kind, DateTimeOffset utc, long qpc, int timeoutMs,
        int left, int top, int width, int height, long qpcFrequency, string[] digests) {
        public string EventId { get; } = Guid.NewGuid().ToString("N");
        public string Kind { get; } = kind;
        public DateTimeOffset Utc { get; } = utc;
        public long Qpc { get; } = qpc;
        public int TimeoutMs { get; } = timeoutMs;
        public int Left { get; } = left;
        public int Top { get; } = top;
        public int Width { get; } = width;
        public int Height { get; } = height;
        public long QpcFrequency { get; } = qpcFrequency;
        public IReadOnlyList<string> Devices { get; } = Array.AsReadOnly((string[])digests.Clone());
    }
    public class ClockRecord(string eventName, DateTimeOffset utc, long observedQpc) {
        public string Event { get; } = eventName;
        public DateTimeOffset Utc { get; } = utc;
        public long ObservedQpc { get; } = observedQpc;
    }
    public sealed class Sample(Packet packet, DateTimeOffset utc, long observedQpc)
        : ClockRecord(packet.Event.ToString(), utc, observedQpc) {
        public uint Id { get; } = packet.Id;
        public uint Type { get; } = packet.Type;
        public uint Flags { get; } = packet.Flags;
        public string DeviceSha256 { get; } = packet.DeviceSha256;
        public int X { get; } = packet.X;
        public int Y { get; } = packet.Y;
        public int PredictedX { get; } = packet.PredictedX;
        public int PredictedY { get; } = packet.PredictedY;
        public ulong PerformanceCount { get; } = packet.PerformanceCount;
        public uint MessageId { get; } = packet.MessageId;
        public uint HistoryCount { get; } = packet.HistoryCount;
        public bool ReadOk { get; } = packet.ReadOk;
        public bool TargetMatches { get; } = packet.TargetMatches;
        public bool DownVerified { get; } = packet.DownVerified;
    }
    public sealed class FailureRecord(string reason, DateTimeOffset utc, long observedQpc) {
        public string Reason { get; } = reason;
        public DateTimeOffset Utc { get; } = utc;
        public long ObservedQpc { get; } = observedQpc;
    }

    // Value-only admission and sequence checks; the live adapter supplies the native snapshot.
    public sealed class Sequence {
        const int MaxEvents = 32;
        readonly int left, top, width, height, center;
        readonly long duration;
        readonly DateTimeOffset end;
        readonly HashSet<string> allowed = new HashSet<string>(StringComparer.Ordinal);
        readonly List<ClockRecord> events = new List<ClockRecord>(MaxEvents);
        DateTimeOffset lastObservedUtc;
        long lastObservedQpc;
        ulong lastPerformanceCount;
        ClockRecord seal;
        bool consumed;

        public ArmRecord Arm { get; }
        public Sample Down { get; private set; }
        public Sample Up { get; private set; }
        public IReadOnlyList<ClockRecord> Events { get; }
        public ClockRecord Seal => seal;
        public FailureRecord Error { get; private set; }
        public string Failure => Error?.Reason;
        public bool Complete => seal != null && Up != null && Error == null;
        internal uint ExpectedType { get; }

        public Sequence(int left, int top, int width, int height, string kind, string[] digests,
            DateTimeOffset armUtc, long armQpc, int timeoutMs)
            : this(left, top, width, height, kind, digests, armUtc, armQpc, timeoutMs, Stopwatch.Frequency) { }

        public Sequence(int left, int top, int width, int height, string kind, string[] digests,
            DateTimeOffset armUtc, long armQpc, int timeoutMs, long qpcFrequency) {
            if (width <= 0 || height <= 0 || (long)left + width > int.MaxValue || (long)top + height > int.MaxValue ||
                timeoutMs < 1 || timeoutMs > 8000 || armUtc.Offset != TimeSpan.Zero || armQpc <= 0)
                throw new ArgumentException("Invalid contact arm bounds or deadline.");
            if (qpcFrequency <= 0 || qpcFrequency > long.MaxValue / timeoutMs)
                throw new ArgumentException("Invalid contact QPC frequency.");
            ExpectedType = kind switch {
                "Touch" => MultiTouchProbe.PT_TOUCH, "Pen" => MultiTouchProbe.PT_PEN,
                _ => throw new ArgumentException("Invalid contact tool.")
            };
            if (digests == null || digests.Length == 0 || digests.Length > 256)
                throw new ArgumentException("Invalid contact device allow-list.");
            Arm = new ArmRecord(kind, armUtc, armQpc, timeoutMs, left, top, width, height, qpcFrequency, digests);
            foreach (string digest in Arm.Devices) {
                if (digest == null || digest.Length != 64) throw new ArgumentException("Invalid contact device digest.");
                foreach (char c in digest)
                    if (!(c >= '0' && c <= '9') && !(c >= 'a' && c <= 'f'))
                        throw new ArgumentException("Invalid contact device digest.");
                if (!allowed.Add(digest)) throw new ArgumentException("Duplicate contact device digest.");
            }
            this.left = left; this.top = top; this.width = width; this.height = height;
            center = kind == "Touch" ? 25 : 75;
            Events = events.AsReadOnly();
            lastObservedUtc = armUtc;
            lastObservedQpc = armQpc;
            end = armUtc.AddMilliseconds(timeoutMs);
            duration = qpcFrequency * timeoutMs / 1000;
        }

        bool InRegion(int x, int y) {
            long dx = (long)x - left, dy = (long)y - top;
            return dx >= 0 && dx < width && dy >= 0 && dy < height &&
                Math.Abs(100 * dx - (long)center * width) <= 3L * width &&
                Math.Abs(100 * dy - 50L * height) <= 3L * height;
        }

        internal void Reject(string reason, DateTimeOffset utc, long qpc) {
            if (seal == null && Error == null) Error = new FailureRecord(reason, utc, qpc);
        }

        void CheckClock(DateTimeOffset utc, long qpc) {
            if (seal != null || Error != null) return;
            if (qpc < lastObservedQpc || utc < lastObservedUtc) Reject("clock", utc, qpc);
            else if (qpc - Arm.Qpc >= duration || utc >= end) Reject("expired", utc, qpc);
            lastObservedUtc = utc;
            lastObservedQpc = qpc;
        }

        bool HasEventRoom(DateTimeOffset utc, long qpc) {
            if (events.Count < MaxEvents) return true;
            Reject("evidence-overflow", utc, qpc);
            return false;
        }

        public void Check(DateTimeOffset utc, long qpc) {
            CheckClock(utc, qpc);
            if (seal == null && Error == null && HasEventRoom(utc, qpc))
                events.Add(new ClockRecord("Check", utc, qpc));
        }

        public void Finish(DateTimeOffset utc, long qpc) {
            if (seal != null) return;
            CheckClock(utc, qpc);
            if (Up == null) Reject("incomplete", utc, qpc);
            seal = new ClockRecord("Finish", utc, qpc);
        }

        // The launch and native packet share the host QPC clock. Never retry with another launch time.
        public string TakeEventId(long dispatchQpc) {
            if (!Complete || consumed) return null;
            consumed = true;
            return Arm.Qpc < dispatchQpc && (ulong)dispatchQpc < Down.PerformanceCount ? Arm.EventId : null;
        }

        public void Observe(Packet packet, DateTimeOffset utc, long qpc) {
            CheckClock(utc, qpc);
            if (seal != null || Error != null) return;
            string failure = Validate(packet, qpc);
            if (failure != null) { Reject(failure, utc, qpc); return; }
            if (!HasEventRoom(utc, qpc)) return;
            if (packet.Event == EventKind.CaptureLost ||
                (packet.Event == EventKind.Update && (Down == null || Up != null || packet.Id != Down.Id))) {
                events.Add(new ClockRecord("Check", utc, qpc));
                return;
            }
            var sample = new Sample(packet, utc, qpc);
            events.Add(sample);
            if (packet.Event == EventKind.Down) Down = sample;
            else if (packet.Event == EventKind.Up) Up = sample;
            lastPerformanceCount = packet.PerformanceCount;
        }

        string Validate(Packet p, long qpc) {
            if (p.Event == EventKind.WindowLost) return "window-lost";
            // Capture notification for our already-ended pointer is only a clock checkpoint.
            if (p.Event == EventKind.CaptureLost) return Up != null && p.MessageId == Up.Id ? null : "capture-lost";
            if (p.Event == EventKind.Down && Down != null) return p.MessageId == Down.Id ? "duplicate-down" : "overlap";
            if (p.Event == EventKind.Up && Down == null) return "up-without-down";
            if (p.Event == EventKind.Up && Up != null) return "duplicate-up";
            if (!p.ReadOk) return "read-failed";
            // GetPointerInfo returns only the last point of a coalesced message.
            if (p.HistoryCount != 1) return "history-unobserved";
            if ((p.Flags & Canceled) != 0) return "canceled";
            if ((p.Flags & CaptureChanged) != 0) return "capture-lost";
            if (p.Id == 0 || p.Id != p.MessageId) return "wrong-id";
            bool active = Down != null && Up == null;
            // Only an identified, unrelated hover may be ignored.
            if (p.Event == EventKind.Update && (p.Flags & (InContact | DownFlag | UpFlag | UpdateFlag)) == UpdateFlag &&
                (!active || p.Id != Down.Id)) return null;
            if (p.Event == EventKind.Update && !active) return "unexpected-contact";
            if (active && p.Id != Down.Id) return p.Event == EventKind.Update ? "overlap" : "wrong-id";
            if (!p.TargetMatches) return "wrong-target";
            if (p.Type != ExpectedType) return "wrong-tool";
            if (!allowed.Contains(p.DeviceSha256)) return "wrong-source";
            if (active && p.DeviceSha256 != Down.DeviceSha256) return "changed-source";
            if (p.PerformanceCount <= (ulong)Arm.Qpc || p.PerformanceCount > (ulong)qpc ||
                p.PerformanceCount < lastPerformanceCount || (p.Event == EventKind.Up && p.PerformanceCount == lastPerformanceCount))
                return "stale";
            if (!InRegion(p.X, p.Y) || !InRegion(p.PredictedX, p.PredictedY)) return "wrong-position";
            uint state = p.Flags & (InContact | DownFlag | UpFlag | UpdateFlag);
            return p.Event switch {
                EventKind.Down => p.DownVerified && state == (InContact | DownFlag) ? null : "down-flags",
                EventKind.Up => state == UpFlag ? null : "up-flags",
                EventKind.Update => state == (InContact | UpdateFlag) ? null : "update-flags",
                _ => "unexpected-message"
            };
        }
    }

    readonly IntPtr hwnd;
    readonly System.Drawing.Rectangle bounds;
    readonly int thread = Environment.CurrentManagedThreadId;
    readonly MiraxPreviewForm form;
    readonly Sequence sequence;
    readonly WindowHook hook;
    bool disposed;

    public ArmRecord Arm => sequence.Arm;
    public Sample Down => sequence.Down;
    public Sample Up => sequence.Up;
    public IReadOnlyList<ClockRecord> Events => sequence.Events;
    public ClockRecord Seal => sequence.Seal;
    public FailureRecord Error => sequence.Error;
    public string Failure => sequence.Failure;
    public bool Complete => sequence.Complete;

    public string TakeEventId(long dispatchQpc) {
        RequireThread();
        return sequence.TakeEventId(dispatchQpc);
    }

    public MiraxPointerContact(MiraxPreviewForm form, IntPtr hwnd, System.Drawing.Rectangle bounds,
        string kind, string[] allowedDeviceSha256, int timeoutMs) {
        if (!Stopwatch.IsHighResolution || Thread.CurrentThread.GetApartmentState() != ApartmentState.STA ||
            hwnd == IntPtr.Zero || form == null || !form.IsHandleCreated || form.InvokeRequired ||
            bounds.Width <= 0 || bounds.Height <= 0 || bounds.Right <= bounds.Left || bounds.Bottom <= bounds.Top)
            throw new InvalidOperationException("Contact requires the owned preview STA HWND.");
        this.form = form; this.hwnd = hwnd; this.bounds = bounds;
        if (!WindowCurrent()) throw new InvalidOperationException("Contact preview window is not current.");
        sequence = new Sequence(bounds.Left, bounds.Top, bounds.Width, bounds.Height, kind, allowedDeviceSha256,
            DateTimeOffset.UtcNow, Stopwatch.GetTimestamp(), timeoutMs);
        hook = new WindowHook(this);
    }

    bool WindowCurrent() {
        if (!form.IsHandleCreated || form.Handle != hwnd || !form.TopLevel) return false;
        var before = MiraxPointerWindowNative.Read(hwnd);
        if (before == null || before.Foreground != hwnd || !before.Matches(hwnd, bounds)) return false;
        var hits = new List<IntPtr>(18);
        foreach (var p in MiraxPointerWindowNative.Samples(bounds.Width, bounds.Height))
            hits.Add(MiraxPointerWindowNative.Hit(hwnd, bounds.Left + p.X, bounds.Top + p.Y, p.X, p.Y));
        var after = MiraxPointerWindowNative.Read(hwnd);
        return after != null && after.Matches(hwnd, bounds) && form.IsHandleCreated && form.Handle == hwnd &&
            MultiTouchProbe.IsInputWindowReady(hwnd, after.Foreground, hits.ToArray());
    }

    void RequireThread() {
        if (Environment.CurrentManagedThreadId != thread)
            throw new InvalidOperationException("Contact must stay on the preview STA thread.");
    }

    void Reject(string reason) => sequence.Reject(reason, DateTimeOffset.UtcNow, Stopwatch.GetTimestamp());

    public void Check() {
        RequireThread();
        if (disposed || Failure != null) return;
        if (hook.Handle != hwnd || !WindowCurrent()) Reject("window-lost");
        else sequence.Check(DateTimeOffset.UtcNow, Stopwatch.GetTimestamp());
    }

    public void Dispose() {
        RequireThread();
        if (disposed) return;
        try { Check(); }
        finally {
            disposed = true;
            if (hook.Handle != IntPtr.Zero) hook.ReleaseHandle();
        }
        // Failed or interrupted detachment must leave the live sequence unsealed.
        if (hook.Handle != IntPtr.Zero) Reject("detach-failed");
        else sequence.Finish(DateTimeOffset.UtcNow, Stopwatch.GetTimestamp());
    }

    void Observe(ref System.Windows.Forms.Message message) {
        if (disposed || Failure != null) return;
        int msg = message.Msg;
        if (msg == 0x0002 || msg == 0x0082 || msg == 0x001F || msg == 0x007E || msg == 0x02E0 ||
            (msg == 0x0006 && (message.WParam.ToInt64() & 0xFFFF) == 0) ||
            ((msg == 0x0018 || msg == 0x001C) && message.WParam == IntPtr.Zero)) {
            Reject("window-lost");
            return;
        }
        EventKind kind;
        switch (msg) {
            case 0x0246: kind = EventKind.Down; break;
            case 0x0247: kind = EventKind.Up; break;
            case 0x0245: kind = EventKind.Update; break;
            case 0x024C: kind = EventKind.CaptureLost; break;
            default: return;
        }
        var packet = new Packet { Event = kind, MessageId = (uint)(message.WParam.ToInt64() & 0xFFFF) };
        // Read once on the receiving thread before making further window calls.
        if (kind != EventKind.CaptureLost) {
            bool down = kind == EventKind.Down;
            MultiTouchProbe.POINTER_INFO info;
            bool ok = down
                ? MultiTouchProbe.VerifyPointer(packet.MessageId, sequence.ExpectedType, out info, out _)
                : MultiTouchProbe.GetPointerInfo(packet.MessageId, out info);
            if (!ok) {
                Reject(down ? "down-unverified" : "read-failed");
                return;
            }
            packet.ReadOk = true;
            packet.DownVerified = down;
            packet.Id = info.pointerId; packet.Type = info.pointerType; packet.Flags = info.pointerFlags;
            packet.TargetMatches = info.hwndTarget == hwnd;
            packet.X = info.ptPixelLocationRaw.x; packet.Y = info.ptPixelLocationRaw.y;
            packet.PredictedX = info.ptPixelLocation.x; packet.PredictedY = info.ptPixelLocation.y;
            packet.HistoryCount = info.historyCount;
            packet.PerformanceCount = info.PerformanceCount;
            if (info.sourceDevice != IntPtr.Zero)
                packet.DeviceSha256 = Convert.ToHexString(System.Security.Cryptography.SHA256.HashData(
                    BitConverter.GetBytes(info.sourceDevice.ToInt64()))).ToLowerInvariant();
        }
        if (message.HWnd != hwnd || !WindowCurrent()) Reject("window-lost");
        else sequence.Observe(packet, DateTimeOffset.UtcNow, Stopwatch.GetTimestamp());
    }

    sealed class WindowHook : System.Windows.Forms.NativeWindow {
        readonly MiraxPointerContact owner;
        public WindowHook(MiraxPointerContact owner) {
            this.owner = owner;
            AssignHandle(owner.hwnd);
        }
        protected override void OnHandleChange() {
            if (Handle != owner.hwnd && !owner.disposed) owner.Reject("window-lost");
            base.OnHandleChange();
        }
        protected override void WndProc(ref System.Windows.Forms.Message message) {
            try { owner.Observe(ref message); }
            catch (Exception error) { owner.Reject("observer-error:" + error.GetType().Name); }
            base.WndProc(ref message);
        }
    }
}
'@
}

# This marker is a response to a sealed contact, not proof that the phone received it.
function Get-MiraxContactMarker($Contact, $Nonce, [long]$DispatchQpc, $UsedTags) {
    if ($Contact -isnot [MiraxPointerContact] -and $Contact -isnot [MiraxPointerContact+Sequence]) {
        throw 'Input: missing contact observer.'
    }
    $eventId = $Contact.TakeEventId($DispatchQpc)
    if ($eventId) { Get-MiraxInputMarker $Nonce $eventId $UsedTags }
}

function ConvertFrom-MiraxArmRequest($Line, $Nonce) {
    if ($Nonce -isnot [string] -or $Nonce -cnotmatch '\A[0-9a-f]{32}\z' -or $Line -isnot [string] -or
        $Line -cnotmatch "\AARM $Nonce (Touch|Pen) ([1-9][0-9]{0,3}) ([0-9a-f]{64}(?:,[0-9a-f]{64}){0,9})\z") {
        throw 'Input: invalid ARM frame.'
    }
    $kind = $Matches[1]
    $timeoutMs = [int]$Matches[2]
    $devices = $Matches[3].Split(',')
    $count = if ($kind -ceq 'Touch') { 10 } else { 1 }
    if ($timeoutMs -gt 8000 -or $devices.Length -ne $count -or @($devices | Select-Object -Unique).Count -ne $count) {
        throw 'Input: invalid ARM timeout or device list.'
    }
    return [ordered]@{Kind=$kind;TimeoutMs=$timeoutMs;Devices=$devices}
}

function New-MiraxArmReceipt($Contact, $Nonce, [IntPtr]$Handle) {
    if ($Contact -isnot [MiraxPointerContact] -and $Contact -isnot [MiraxPointerContact+Sequence]) {
        throw 'Input: missing contact observer.'
    }
    if ($Nonce -isnot [string] -or $Nonce -cnotmatch '\A[0-9a-f]{32}\z' -or $Handle -eq [IntPtr]::Zero -or
        $Contact.Down -or $Contact.Up -or $Contact.Failure -or $Contact.Complete) {
        throw 'Input: no untouched contact arm.'
    }
    return [ordered]@{Nonce=$Nonce;Pid=$PID;Hwnd=$Handle.ToInt64();Arm=$Contact.Arm}
}

function Confirm-MiraxArmReceipt($Line, $Command, $Nonce, [Diagnostics.Process]$Child, [IntPtr]$Handle,
    [Drawing.Rectangle]$Bounds, $Timing, [Collections.Generic.HashSet[string]]$Seen) {
    $ErrorActionPreference = 'Stop'
    $request = ConvertFrom-MiraxArmRequest $Command $Nonce
    if ($Line -isnot [string] -or $Line.Length -gt 2048 -or
        !$Line.StartsWith('ARMED ', [StringComparison]::Ordinal) -or $Line -cmatch '[^\x20-\x7e]') {
        throw 'Input: invalid ARMED frame.'
    }
    if ($null -eq $Child -or $null -eq $Seen -or $Handle -eq [IntPtr]::Zero -or
        $Bounds.Width -le 0 -or $Bounds.Height -le 0 -or
        [long]$Bounds.Left + $Bounds.Width -gt [int]::MaxValue -or
        [long]$Bounds.Top + $Bounds.Height -gt [int]::MaxValue) { throw 'Input: invalid ARMED context.' }

    try {
        $receipt = ConvertFrom-Json -InputObject ($Line.Substring(6)) -Depth 4 -NoEnumerate -DateKind String -ErrorAction Stop
        $eventId, $utcText, $qpc = $receipt.Arm.EventId, $receipt.Arm.Utc, $receipt.Arm.Qpc
    } catch { throw 'Input: invalid ARMED body.' }
    $utc = [DateTimeOffset]::MinValue
    if ($eventId -isnot [string] -or $eventId -cnotmatch '\A[0-9a-f]{32}\z' -or $eventId -ceq $Nonce -or
        $qpc -isnot [long] -or $qpc -le 0 -or $utcText -isnot [string] -or
        ![DateTimeOffset]::TryParse($utcText, [cultureinfo]::InvariantCulture, [Globalization.DateTimeStyles]::None, [ref]$utc) -or
        $utc.Offset -ne [TimeSpan]::Zero) { throw 'Input: invalid ARMED event ID or clocks.' }

    try {
        $sentUtc, $readUtc, $endUtc = $Timing.SentUtc, $Timing.ReadUtc, $Timing.EndUtc
        $sentQpc, $readQpc, $endQpc = $Timing.SentQpc, $Timing.ReadQpc, $Timing.EndQpc
    } catch { throw 'Input: invalid ARMED timing context.' }
    $frequency = [Diagnostics.Stopwatch]::Frequency
    # Match Sequence's whole QPC ticks without overflowing the expiry or rounding through double.
    $qpcProduct = [decimal]$frequency * $request.TimeoutMs
    $qpcExpiry = [decimal]$qpc + [decimal]::Truncate($qpcProduct / 1000)
    $utcExpiry = $utc.Ticks + $request.TimeoutMs * [TimeSpan]::TicksPerMillisecond
    if ($sentUtc -isnot [DateTimeOffset] -or $readUtc -isnot [DateTimeOffset] -or $endUtc -isnot [DateTimeOffset] -or
        $sentUtc.Offset -ne [TimeSpan]::Zero -or $readUtc.Offset -ne [TimeSpan]::Zero -or $endUtc.Offset -ne [TimeSpan]::Zero -or
        $sentUtc -gt $utc -or $utc -gt $readUtc -or $readUtc.Ticks -ge $utcExpiry -or $utcExpiry -ge $endUtc.Ticks) {
        throw 'Input: ARMED UTC outside timing bracket.'
    }
    if ($sentQpc -isnot [long] -or $readQpc -isnot [long] -or $endQpc -isnot [long] -or $sentQpc -le 0 -or
        $qpcProduct -le 0 -or $qpcProduct -gt [long]::MaxValue -or $sentQpc -gt $qpc -or $qpc -gt $readQpc -or
        $qpcExpiry -le $readQpc -or $qpcExpiry -ge $endQpc) { throw 'Input: ARMED QPC outside timing bracket.' }

    # Compare the original bytes, not a reserialization of the parsed receipt, to reject duplicates and extras.
    try {
        $expected = [ordered]@{Nonce=$Nonce;Pid=$Child.Id;Hwnd=$Handle.ToInt64();Arm=[ordered]@{
            EventId=$eventId;Kind=$request.Kind;Utc=$utc;Qpc=$qpc;TimeoutMs=$request.TimeoutMs
            Left=$Bounds.Left;Top=$Bounds.Top;Width=$Bounds.Width;Height=$Bounds.Height
            QpcFrequency=$frequency;Devices=$request.Devices
        }}
        $canonical = 'ARMED ' + (ConvertTo-Json -InputObject $expected -Depth 4 -Compress -ErrorAction Stop)
        $exited = $Child.HasExited
    } catch { throw 'Input: ARMED child binding unavailable.' }
    if ($exited -isnot [bool] -or $exited -or $expected.Pid -isnot [int] -or $expected.Pid -le 0 -or
        ![string]::Equals($Line, $canonical, [StringComparison]::Ordinal)) {
        throw 'Input: ARMED receipt does not match the live arm.'
    }
    if (!$Seen.Add($eventId)) { throw 'Input: repeated ARMED event ID.' }
    return $receipt
}

function Complete-MiraxArm($Contact, $Nonce, [IntPtr]$Handle, $Line) {
    $receipt = [ordered]@{Nonce=$null;Pid=$PID;Hwnd=$Handle.ToInt64();Arm=$null;Down=$null;Up=$null;Events=$null;Seal=$null;
        Error=$null;DispatchQpc=$null;Tag=$null;Failure=$null}
    if ($Nonce -is [string] -and $Nonce -cmatch '\A[0-9a-f]{32}\z') { $receipt.Nonce = $Nonce }
    if ($Contact -isnot [MiraxPointerContact] -and $Contact -isnot [MiraxPointerContact+Sequence]) {
        $receipt.Failure = 'missing-observer'
        return $receipt
    }
    $receipt.Arm = $Contact.Arm
    $receipt.Down = $Contact.Down
    $receipt.Up = $Contact.Up
    $receipt.Events = $Contact.Events
    $receipt.Seal = $Contact.Seal
    $receipt.Error = $Contact.Error
    [long]$dispatchQpc = 0
    if ($receipt.Nonce -and $receipt.Hwnd -ne 0 -and $Line -is [string] -and
        $Line -cmatch "\ADISPATCH $Nonce $($receipt.Arm.EventId) ([1-9][0-9]{0,18})\z" -and
        [long]::TryParse($Matches[1], [ref]$dispatchQpc)) {
        $receipt.DispatchQpc = $dispatchQpc
    }

    # Zero still consumes a sealed result when no bound dispatch was received.
    try { $receipt.Tag = Get-MiraxContactMarker $Contact $receipt.Nonce $dispatchQpc @() }
    catch { $receipt.Failure = 'marker-error'; return $receipt }
    if (!$receipt.Tag) {
        $receipt.Failure = if ($Contact.Failure) { $Contact.Failure }
        elseif (!$Contact.Complete) { 'unsealed' }
        elseif (!$dispatchQpc) { 'missing-or-invalid-dispatch' }
        else { 'dispatch-refused' }
    }
    return $receipt
}
