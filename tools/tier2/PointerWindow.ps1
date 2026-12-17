. "$PSScriptRoot/PointerContact.ps1"

function Import-MiraxPointerWindowTypes {
    param([byte[]] $ProbeBytes = [IO.File]::ReadAllBytes("$PSScriptRoot/../pointer-probe/MultiTouchProbe.cs"))

    # Verify the pin even on a cache hit. Compile the probe and its consumers together.
    if ($null -eq $ProbeBytes -or [Convert]::ToHexString([Security.Cryptography.SHA256]::HashData($ProbeBytes)) -cne
        '1FBE529B6C2288E0B1F105E8063DACDBF641B1F86C9FD6DE78D25111D00DA5F5') {
        throw 'Pinned MultiTouchProbe SHA-256 mismatch.'
    }
    $probe = [Text.UTF8Encoding]::new($false, $true).GetString($ProbeBytes)
    $native = @'

public static class MiraxPointerWindowNative {
    static readonly IntPtr PerMonitorV2 = new IntPtr(-4);

    [StructLayout(LayoutKind.Sequential)]
    struct Point { public int X, Y; }

    [StructLayout(LayoutKind.Sequential)]
    public struct Rect {
        public int Left, Top, Right, Bottom;
        public bool Matches(int left, int top, int right, int bottom) =>
            Left == left && Top == top && Right == right && Bottom == bottom;
    }

    [StructLayout(LayoutKind.Sequential)]
    struct MonitorInfo { public uint Size; public Rect Bounds, Work; public uint Flags; }

    public sealed class Observation {
        public uint OwnerId;
        public IntPtr Root, Foreground;
        public Rect Client, Monitor;
        public bool Primary;

        public bool Matches(IntPtr window, System.Drawing.Rectangle bounds) =>
            OwnerId == Environment.ProcessId && Root == window && !Primary &&
            Client.Matches(bounds.Left, bounds.Top, bounds.Right, bounds.Bottom) &&
            Monitor.Matches(bounds.Left, bounds.Top, bounds.Right, bounds.Bottom);
    }

    // shortcut: 3-by-3 samples per region are not continuous coverage; recheck at dispatch.
    public static IEnumerable<System.Drawing.Point> Samples(int width, int height) {
        foreach (int px in new[] { 22, 25, 28, 72, 75, 78 }) {
            int x = (int)(((long)width * px + (px == 28 || px == 78 ? 99 : 0)) / 100);
            foreach (int py in new[] { 47, 50, 53 }) {
                int y = (int)(((long)height * py + (py == 53 ? 99 : 0)) / 100);
                if (x >= width || y >= height) throw new ArgumentException("Pointer sample outside client.");
                yield return new System.Drawing.Point(x, y);
            }
        }
    }

    [DllImport("user32.dll", SetLastError = true)] static extern IntPtr SetThreadDpiAwarenessContext(IntPtr context);
    [DllImport("user32.dll")] static extern IntPtr GetThreadDpiAwarenessContext();
    [DllImport("user32.dll")] static extern IntPtr GetWindowDpiAwarenessContext(IntPtr window);
    [DllImport("user32.dll")] static extern bool AreDpiAwarenessContextsEqual(IntPtr first, IntPtr second);
    [DllImport("kernel32.dll")] static extern uint GetCurrentThreadId();
    [DllImport("kernel32.dll")] static extern uint WTSGetActiveConsoleSessionId();
    [DllImport("kernel32.dll")] static extern bool ProcessIdToSessionId(uint processId, out uint sessionId);
    [DllImport("user32.dll")] static extern IntPtr GetThreadDesktop(uint threadId);
    [DllImport("user32.dll")] static extern IntPtr OpenInputDesktop(uint flags, bool inherit, uint access);
    [DllImport("user32.dll")] static extern bool CloseDesktop(IntPtr desktop);
    [DllImport("user32.dll", ExactSpelling = true, CharSet = CharSet.Unicode)]
    static extern bool GetUserObjectInformationW(IntPtr desktop, int index, StringBuilder info, uint length, out uint needed);
    [DllImport("user32.dll")] static extern uint GetWindowThreadProcessId(IntPtr window, out uint ownerId);
    [DllImport("user32.dll")] static extern bool IsWindowVisible(IntPtr window);
    [DllImport("user32.dll")] static extern bool IsWindowEnabled(IntPtr window);
    [DllImport("user32.dll")] static extern bool IsIconic(IntPtr window);
    [DllImport("user32.dll")] static extern IntPtr GetAncestor(IntPtr window, uint flags);
    [DllImport("user32.dll")] static extern IntPtr GetForegroundWindow();
    [DllImport("user32.dll")] public static extern bool SetForegroundWindow(IntPtr window);
    [DllImport("user32.dll")] static extern bool GetClientRect(IntPtr window, out Rect bounds);
    [DllImport("user32.dll")] static extern bool ClientToScreen(IntPtr window, ref Point point);
    [DllImport("user32.dll")] static extern IntPtr MonitorFromWindow(IntPtr window, uint flags);
    [DllImport("user32.dll", ExactSpelling = true)] static extern bool GetMonitorInfoW(IntPtr monitor, ref MonitorInfo info);
    [DllImport("user32.dll")] static extern IntPtr WindowFromPoint(Point point);
    [DllImport("user32.dll")] static extern IntPtr ChildWindowFromPointEx(IntPtr window, Point client, uint flags);

    static bool IsDpiContext(IntPtr actual, IntPtr expected) =>
        actual != IntPtr.Zero && AreDpiAwarenessContextsEqual(actual, expected);

    public static IntPtr EnterDpiContext() {
        IntPtr previous = SetThreadDpiAwarenessContext(PerMonitorV2);
        if (previous == IntPtr.Zero)
            throw new InvalidOperationException("Setting thread PMv2 failed (Win32 error " + Marshal.GetLastWin32Error() + ").");
        if (IsDpiContext(GetThreadDpiAwarenessContext(), PerMonitorV2)) return previous;
        RestoreDpiContext(previous);
        throw new InvalidOperationException("Thread PMv2 context not confirmed.");
    }

    public static void RestoreDpiContext(IntPtr previous) {
        if (previous == IntPtr.Zero || SetThreadDpiAwarenessContext(previous) == IntPtr.Zero ||
            !IsDpiContext(GetThreadDpiAwarenessContext(), previous))
            throw new InvalidOperationException("Thread DPI context restoration not confirmed.");
    }

    static bool IsDefaultDesktop(IntPtr desktop) {
        var name = new StringBuilder(64);
        return desktop != IntPtr.Zero &&
            GetUserObjectInformationW(desktop, 2, name, (uint)(name.Capacity * sizeof(char)), out _) && // UOI_NAME
            String.Equals(name.ToString(), "Default", StringComparison.OrdinalIgnoreCase);
    }

    static bool IsUnlockedConsole(uint thread) {
        uint console = WTSGetActiveConsoleSessionId();
        if (console == 0 || console == uint.MaxValue || !Environment.UserInteractive ||
            !ProcessIdToSessionId((uint)Environment.ProcessId, out uint session) || session != console ||
            !IsDefaultDesktop(GetThreadDesktop(thread))) return false;
        // A secure or switched input desktop must not be treated as the worker's console.
        IntPtr input = OpenInputDesktop(0, false, 1); // DESKTOP_READOBJECTS
        if (input == IntPtr.Zero) return false;
        bool unlocked, closed;
        try { unlocked = IsDefaultDesktop(input); }
        finally { closed = CloseDesktop(input); }
        return unlocked && closed;
    }

    [ThreadStatic] public static string ReadStage;

    public static Observation Read(IntPtr window) {
        uint thread = GetCurrentThreadId();
        ReadStage = "owner";
        if (window == IntPtr.Zero || GetWindowThreadProcessId(window, out uint owner) != thread ||
            !IsWindowVisible(window) || !IsWindowEnabled(window) || IsIconic(window)) return null;
        ReadStage = "dpi";
        if (!IsDpiContext(GetThreadDpiAwarenessContext(), PerMonitorV2) ||
            !IsDpiContext(GetWindowDpiAwarenessContext(window), PerMonitorV2)) return null;
        ReadStage = "desktop";
        if (!IsUnlockedConsole(thread)) return null;
        ReadStage = "geometry";
        if (!GetClientRect(window, out Rect client)) return null;
        var first = new Point { X = client.Left, Y = client.Top };
        var last = new Point { X = client.Right, Y = client.Bottom };
        IntPtr monitor = MonitorFromWindow(window, 0); // MONITOR_DEFAULTTONULL
        var info = new MonitorInfo { Size = (uint)Marshal.SizeOf<MonitorInfo>() };
        if (monitor == IntPtr.Zero || !GetMonitorInfoW(monitor, ref info) ||
            !ClientToScreen(window, ref first) || !ClientToScreen(window, ref last)) return null;
        ReadStage = "ok";
        return new Observation {
            OwnerId = owner, Root = GetAncestor(window, 2), Foreground = GetForegroundWindow(), // GA_ROOT
            Client = new Rect { Left = first.X, Top = first.Y, Right = last.X, Bottom = last.Y },
            Monitor = info.Bounds, Primary = (info.Flags & 1) != 0 // MONITORINFOF_PRIMARY
        };
    }

    public static IntPtr Hit(IntPtr window, int x, int y, int clientX, int clientY) {
        IntPtr hit = WindowFromPoint(new Point { X = x, Y = y });
        if (hit != window) return hit;
        // WindowFromPoint can skip static or disabled children; reject visible children too.
        return ChildWindowFromPointEx(window, new Point { X = clientX, Y = clientY }, 1); // CWP_SKIPINVISIBLE
    }
}

public sealed class MiraxPreviewForm : System.Windows.Forms.Form {
    [DllImport("kernel32.dll")] static extern IntPtr GetStdHandle(int handle);
    [DllImport("kernel32.dll")] static extern bool PeekNamedPipe(IntPtr pipe, IntPtr data, uint size,
        IntPtr read, out uint available, IntPtr remaining);

    // Only after the final read has completed. EOF or unsolicited bytes revoke the handoff.
    public static bool ParentWaiting() => PeekNamedPipe(GetStdHandle(-10), IntPtr.Zero, 0, IntPtr.Zero,
        out uint available, IntPtr.Zero) && available == 0;

    // Never wait for the parent's next command on the window thread. One frame per turn.
    public static System.Threading.Tasks.Task<string> ReadCommand(System.IO.Stream pipe) =>
        System.Threading.Tasks.Task.Run(() => {
            var buffer = new byte[704]; // Ten touch digests plus the ARM header and CRLF.
            int used = 0;
            while (used < buffer.Length) {
                int count = pipe.Read(buffer, used, buffer.Length - used);
                if (count == 0) return null;
                int lf = Array.IndexOf(buffer, (byte)10, used, count);
                used += count;
                if (lf < 0) continue;
                if (lf != used - 1) return null;
                if (lf > 0 && buffer[lf - 1] == 13) lf--;
                for (int i = 0; i < lf; i++) if (buffer[i] < 32 || buffer[i] > 126) return null;
                return Encoding.ASCII.GetString(buffer, 0, lf);
            }
            return null;
        });

    protected override bool ShowWithoutActivation => true;
    protected override System.Windows.Forms.CreateParams CreateParams {
        get {
            var parameters = base.CreateParams;
            parameters.ExStyle |= 0x08000000; // WS_EX_NOACTIVATE until the checked explicit request.
            return parameters;
        }
    }
}
'@
    $references = @("$PSHOME/System.Windows.Forms.dll", "$PSHOME/System.Windows.Forms.Primitives.dll")
    $references += foreach ($name in 'Runtime','Collections','Console','IO','Runtime.InteropServices',
        'Threading','Threading.Thread','Threading.Timer','Diagnostics.Tools','Drawing.Primitives',
        'ComponentModel.Primitives','ComponentModel.TypeConverter','Security.Cryptography') { "$PSHOME/ref/System.$name.dll" }
    Add-Type -ErrorAction Stop -ReferencedAssemblies $references -TypeDefinition (
        "using System.Text;`n" + $probe + "`n" + $native + "`n" + (Get-MiraxPointerContactSource))
}

function Initialize-MiraxPointerWindow {
    if (-not $IsWindows -or [Threading.Thread]::CurrentThread.GetApartmentState() -ne 'STA') {
        throw 'Pointer window readiness requires a Windows STA thread.'
    }
    Import-MiraxPointerWindowTypes
    return [MiraxPointerWindowNative]::EnterDpiContext()
}

function Restore-MiraxPointerWindow([IntPtr] $Previous) {
    [MiraxPointerWindowNative]::RestoreDpiContext($Previous)
}

function Read-MiraxPointerWindow([IntPtr] $Handle) {
    return [MiraxPointerWindowNative]::Read($Handle)
}

function Get-MiraxPointerWindowHit([IntPtr] $Handle, [int] $X, [int] $Y, [int] $ClientX, [int] $ClientY) {
    return [MiraxPointerWindowNative]::Hit($Handle, $X, $Y, $ClientX, $ClientY)
}

function Test-MiraxPointerWindow {
    param([IntPtr] $Handle, [int] $Left, [int] $Top, [int] $Width, [int] $Height,
        [hashtable] $Facts = @{}, [switch] $First, [switch] $Readback, [IntPtr] $Pane = [IntPtr]::Zero,
        [scriptblock] $CheckPane, [scriptblock] $CheckOutput, [scriptblock] $Activate)

    $Facts.Reason = 'placement'
    $right = [long] $Left + $Width
    $bottom = [long] $Top + $Height
    if ($Handle -eq [IntPtr]::Zero -or $Width -le 0 -or $Height -le 0 -or
        $right -gt [int]::MaxValue -or $bottom -gt [int]::MaxValue) { return $false }
    $bounds = [Drawing.Rectangle]::new($Left, $Top, $Width, $Height)
    try {
        $window = Read-MiraxPointerWindow $Handle
        if (!$window) { $Facts.Reason = 'native'; return $false }
        if (!$window.Matches($Handle, $bounds)) { return $false }
        $foreground = $window.Foreground
        if ($foreground -ne $Handle) {
            $Facts.Reason = 'foreground'
            if ($Readback -or !$First -or $Pane -eq [IntPtr]::Zero -or $foreground -ne $Pane -or !$CheckPane -or !$Activate) { return $false }
            $Facts.Reason = 'pane'
            & $CheckPane | Out-Null
        }
        if ($First -or $Readback) {
            $Facts.Reason = 'topology'
            if (!$CheckOutput) { return $false }
            & $CheckOutput | Out-Null
        }
        $Facts.Reason = 'hit'
        $hits = [Collections.Generic.List[IntPtr]]::new(18)
        foreach ($point in [MiraxPointerWindowNative]::Samples($Width, $Height)) {
            $hits.Add((Get-MiraxPointerWindowHit $Handle ($Left + $point.X) ($Top + $point.Y) $point.X $point.Y))
        }
        $Facts.Reason = 'changed-native'
        $window = Read-MiraxPointerWindow $Handle
        if (!$window) { return $false }
        $Facts.Reason = 'changed-placement'
        if (!$window.Matches($Handle, $bounds)) { return $false }
        if ($window.Foreground -ne $foreground) {
            $Facts.Reason = 'changed-foreground'
            $Facts.NowOwn = $window.Foreground -eq $Handle
            return $false
        }
        $Facts.Reason = 'hit'
        if ($foreground -ne $Handle) {
            if (@($hits | Where-Object { $_ -ne $Handle }).Count) { return $false }
            $Facts.Reason = 'activation'
            $Facts.Requested = $true
            $accepted = & $Activate
            # Let the STA pump messages before reading back. No request result permits a tick.
            $Facts.Reason = if ($accepted -is [bool] -and $accepted) { 'pending' } else { 'denied' }
            return $false
        }
        if (![MultiTouchProbe]::IsInputWindowReady($Handle, $window.Foreground, $hits.ToArray())) { return $false }
        $Facts.Reason = 'ready'
        return $true
    } catch {
        $Facts.ErrorType = $_.Exception.GetType().Name
        return $false
    }
}
