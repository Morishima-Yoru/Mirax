# Read-only, test-only observer. No display configuration or DPI setters.
[CmdletBinding()]
param(
    [ValidateRange(1, 180)][int]$Samples = 1,
    [ValidateRange(1000, 5000)][int]$IntervalMilliseconds = 1000,
    [switch]$SelfTest
)

$ErrorActionPreference = 'Stop'
try {
    Add-Type -AssemblyName System.Windows.Forms
    Add-Type -TypeDefinition @'
using System;
using System.Collections.Generic;
using System.Runtime.InteropServices;

public static class WindowsTopologyReadOnly
{
    private const uint ActivePaths = 2;
    private const int InsufficientBuffer = 122;
    private const int MaximumCount = 128;

    [StructLayout(LayoutKind.Sequential)]
    public struct Luid
    {
        public uint LowPart;
        public int HighPart;
    }

    [StructLayout(LayoutKind.Sequential)]
    public struct Rational
    {
        public uint Numerator;
        public uint Denominator;
    }

    [StructLayout(LayoutKind.Explicit, Size = 20)]
    public struct Source
    {
        [FieldOffset(0)] public Luid Adapter;
        [FieldOffset(8)] public uint Id;
        [FieldOffset(12)] public uint ModeIndex;
        [FieldOffset(16)] public uint StatusFlags;
    }

    [StructLayout(LayoutKind.Explicit, Size = 48)]
    public struct Target
    {
        [FieldOffset(0)] public Luid Adapter;
        [FieldOffset(8)] public uint Id;
        [FieldOffset(12)] public uint ModeIndex;
        [FieldOffset(16)] public int Technology;
        [FieldOffset(20)] public uint Rotation;
        [FieldOffset(24)] public uint Scaling;
        [FieldOffset(28)] public Rational RefreshRate;
        [FieldOffset(36)] public uint ScanLineOrdering;
        [FieldOffset(40)] public int Available;
        [FieldOffset(44)] public uint StatusFlags;
    }

    [StructLayout(LayoutKind.Explicit, Size = 72)]
    public struct Path
    {
        [FieldOffset(0)] public Source SourceInfo;
        [FieldOffset(20)] public Target TargetInfo;
        [FieldOffset(68)] public uint Flags;
    }

    [StructLayout(LayoutKind.Explicit, Size = 64)]
    public struct Mode
    {
        [FieldOffset(0)] public int InfoType;
        [FieldOffset(4)] public uint Id;
        [FieldOffset(8)] public Luid Adapter;
        [FieldOffset(16)] public ulong PixelRate;
        [FieldOffset(56)] public uint ScanLineOrdering;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct Rect
    {
        public int Left, Top, Right, Bottom;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct MonitorInfo
    {
        public uint Size;
        public Rect Monitor;
        public Rect Work;
        public uint Flags;
    }

    public sealed class NumericMonitor
    {
        public bool primary { get; set; }
        public int x { get; set; }
        public int y { get; set; }
        public int width { get; set; }
        public int height { get; set; }
    }

    public sealed class MonitorResult
    {
        public int? status { get; set; }
        public int? count { get; set; }
        public NumericMonitor[] monitors { get; set; }
    }

    public sealed class PathRecord
    {
        public int source { get; set; }
        public int target { get; set; }
        public int technology { get; set; }
        public bool active { get; set; }
    }

    public sealed class CcdResult
    {
        public int sizeStatus { get; set; }
        public int? queryStatus { get; set; }
        public int attempts { get; set; }
        public int? activePaths { get; set; }
        public int? distinctSources { get; set; }
        public int? distinctTargets { get; set; }
        public PathRecord[] paths { get; set; }
    }

    private delegate bool MonitorCallback(IntPtr monitor, IntPtr dc, ref Rect rect, IntPtr data);

    [DllImport("user32.dll", SetLastError = true)]
    private static extern bool EnumDisplayMonitors(IntPtr dc, IntPtr clip, MonitorCallback callback, IntPtr data);

    [DllImport("user32.dll", EntryPoint = "GetMonitorInfoW", SetLastError = true)]
    private static extern bool GetMonitorInfo(IntPtr monitor, ref MonitorInfo info);

    [DllImport("user32.dll")]
    private static extern int GetDisplayConfigBufferSizes(uint flags, out uint paths, out uint modes);

    [DllImport("user32.dll")]
    private static extern int QueryDisplayConfig(uint flags, ref uint paths, IntPtr pathBuffer, ref uint modes, IntPtr modeBuffer, IntPtr topologyId);

    private static string Key(Luid adapter, uint id)
    {
        return adapter.LowPart.ToString("X8") + ":" + adapter.HighPart.ToString("X8") + ":" + id.ToString("X8");
    }

    private static int Ordinal(Dictionary<string, int> values, Luid adapter, uint id)
    {
        string key = Key(adapter, id);
        int ordinal;
        if (!values.TryGetValue(key, out ordinal))
        {
            ordinal = values.Count;
            values.Add(key, ordinal);
        }
        return ordinal;
    }

    private static CcdResult Result(int sizeStatus, int? queryStatus, int attempts, Path[] paths)
    {
        CcdResult result = new CcdResult { sizeStatus = sizeStatus, queryStatus = queryStatus, attempts = attempts };
        if (sizeStatus != 0 || queryStatus != 0 || paths == null)
            return result;
        Dictionary<string, int> sources = new Dictionary<string, int>();
        Dictionary<string, int> targets = new Dictionary<string, int>();
        List<PathRecord> records = new List<PathRecord>();
        foreach (Path path in paths)
        {
            records.Add(new PathRecord {
                source = Ordinal(sources, path.SourceInfo.Adapter, path.SourceInfo.Id),
                target = Ordinal(targets, path.TargetInfo.Adapter, path.TargetInfo.Id),
                technology = path.TargetInfo.Technology,
                active = (path.Flags & 1) != 0
            });
        }
        result.activePaths = paths.Length;
        result.distinctSources = sources.Count;
        result.distinctTargets = targets.Count;
        result.paths = records.ToArray();
        return result;
    }

    private static bool Retry(int status, int attempt)
    {
        return status == InsufficientBuffer && attempt < 3;
    }

    public static CcdResult ReadCcd()
    {
        for (int attempt = 1; attempt <= 3; attempt++)
        {
            uint pathCount, modeCount;
            int sizeStatus = GetDisplayConfigBufferSizes(ActivePaths, out pathCount, out modeCount);
            if (sizeStatus != 0)
            {
                if (Retry(sizeStatus, attempt)) continue;
                return Result(sizeStatus, null, attempt, null);
            }
            if (pathCount > MaximumCount || modeCount > MaximumCount)
                return Result(-1, null, attempt, null);
            IntPtr paths = IntPtr.Zero;
            IntPtr modes = IntPtr.Zero;
            try
            {
                paths = Marshal.AllocHGlobal(checked((int)Math.Max(1, pathCount) * Marshal.SizeOf(typeof(Path))));
                modes = Marshal.AllocHGlobal(checked((int)Math.Max(1, modeCount) * Marshal.SizeOf(typeof(Mode))));
                uint returnedPaths = pathCount;
                uint returnedModes = modeCount;
                int queryStatus = QueryDisplayConfig(ActivePaths, ref returnedPaths, paths, ref returnedModes, modes, IntPtr.Zero);
                if (Retry(queryStatus, attempt)) continue;
                if (queryStatus != 0) return Result(sizeStatus, queryStatus, attempt, null);
                if (returnedPaths > pathCount || returnedModes > modeCount)
                    return Result(sizeStatus, -1, attempt, null);
                Path[] pathArray = new Path[returnedPaths];
                int stride = Marshal.SizeOf(typeof(Path));
                for (int index = 0; index < pathArray.Length; index++)
                    pathArray[index] = (Path)Marshal.PtrToStructure(IntPtr.Add(paths, index * stride), typeof(Path));
                return Result(sizeStatus, queryStatus, attempt, pathArray);
            }
            finally
            {
                if (paths != IntPtr.Zero) Marshal.FreeHGlobal(paths);
                if (modes != IntPtr.Zero) Marshal.FreeHGlobal(modes);
            }
        }
        throw new InvalidOperationException("Unreachable CCD retry state.");
    }

    public static MonitorResult ReadMonitors()
    {
        List<NumericMonitor> records = new List<NumericMonitor>();
        int callbackError = 0;
        MonitorCallback callback = delegate(IntPtr monitor, IntPtr dc, ref Rect rect, IntPtr data)
        {
            MonitorInfo info = new MonitorInfo { Size = (uint)Marshal.SizeOf(typeof(MonitorInfo)) };
            if (!GetMonitorInfo(monitor, ref info))
            {
                callbackError = Marshal.GetLastWin32Error();
                return false;
            }
            records.Add(new NumericMonitor {
                primary = (info.Flags & 1) != 0,
                x = info.Monitor.Left, y = info.Monitor.Top,
                width = info.Monitor.Right - info.Monitor.Left,
                height = info.Monitor.Bottom - info.Monitor.Top
            });
            return true;
        };
        bool ok = EnumDisplayMonitors(IntPtr.Zero, IntPtr.Zero, callback, IntPtr.Zero);
        if (!ok)
        {
            int error = callbackError != 0 ? callbackError : Marshal.GetLastWin32Error();
            return new MonitorResult { status = error != 0 ? error : -1 };
        }
        return new MonitorResult { status = 0, count = records.Count, monitors = records.ToArray() };
    }

    private static void Check(bool condition, string message)
    {
        if (!condition) throw new InvalidOperationException("ABI/self-test: " + message);
    }

    public static void SelfTest()
    {
        Check(Marshal.SizeOf(typeof(Luid)) == 8 && Marshal.SizeOf(typeof(Rational)) == 8 &&
              Marshal.SizeOf(typeof(Source)) == 20 &&
              Marshal.SizeOf(typeof(Target)) == 48 && Marshal.SizeOf(typeof(Path)) == 72 &&
              Marshal.SizeOf(typeof(Mode)) == 64, "native strides");
        Check(Marshal.OffsetOf(typeof(Source), "Adapter").ToInt32() == 0 &&
              Marshal.OffsetOf(typeof(Source), "Id").ToInt32() == 8 &&
              Marshal.OffsetOf(typeof(Target), "Technology").ToInt32() == 16 &&
              Marshal.OffsetOf(typeof(Target), "Available").ToInt32() == 40 &&
              Marshal.OffsetOf(typeof(Target), "StatusFlags").ToInt32() == 44 &&
              Marshal.OffsetOf(typeof(Path), "TargetInfo").ToInt32() == 20 &&
              Marshal.OffsetOf(typeof(Path), "Flags").ToInt32() == 68 &&
              Marshal.OffsetOf(typeof(Mode), "Adapter").ToInt32() == 8 &&
              Marshal.OffsetOf(typeof(Mode), "PixelRate").ToInt32() == 16 &&
              Marshal.OffsetOf(typeof(Mode), "ScanLineOrdering").ToInt32() == 56, "native offsets");
        Luid a = new Luid { LowPart = 5, HighPart = 3 };
        Luid b = new Luid { LowPart = 6, HighPart = 3 };
        Path[] paths = new Path[3];
        for (int i = 0; i < 3; i++)
        {
            paths[i].SourceInfo.Adapter = i == 2 ? b : a;
            paths[i].SourceInfo.Id = 7;
            paths[i].TargetInfo.Adapter = i == 2 ? b : a;
            paths[i].TargetInfo.Id = i == 2 ? 0U : (uint)i;
            paths[i].TargetInfo.Technology = i == 1 ? 15 : 17;
            paths[i].Flags = i == 2 ? 0U : 1U;
        }
        CcdResult result = Result(0, 0, 1, paths);
        Check(result.activePaths == 3 && result.distinctSources == 2 && result.distinctTargets == 3 &&
              result.paths[0].source == result.paths[1].source && result.paths[2].source != result.paths[0].source &&
              result.paths[1].technology == 15 && result.paths[2].technology == 17 &&
              result.paths[2].target == 2 && !result.paths[2].active,
              "clone grouping, adapter identity and unfiltered paths");
        Check(Retry(122, 1) && Retry(122, 2) && !Retry(122, 3) && !Retry(-5, 1) &&
              Result(0, 122, 3, null).activePaths == null &&
              Result(-5, null, 1, null).distinctTargets == null &&
              Result(0, -5, 1, paths).paths == null, "unknown error and bounded retry");
    }
}
'@ -ErrorAction Stop
    [WindowsTopologyReadOnly]::SelfTest()
    if ($SelfTest) {
        [Console]::Out.WriteLine('SELFTEST OK (managed ABI checks; no native SDK compile)')
        exit 0
    }
    for ($sample = 0; $sample -lt $Samples; $sample++) {
        $utc = [DateTime]::UtcNow.ToString('o')
        $screens = @([System.Windows.Forms.Screen]::AllScreens)
        $winforms = @($screens | ForEach-Object {
            [ordered]@{ primary = $_.Primary; x = $_.Bounds.X; y = $_.Bounds.Y; width = $_.Bounds.Width; height = $_.Bounds.Height }
        })
        $native = [WindowsTopologyReadOnly]::ReadMonitors()
        $ccd = [WindowsTopologyReadOnly]::ReadCcd()
        $record = [ordered]@{
            utc = $utc
            winforms = [ordered]@{ count = $screens.Count; primaryCount = @($screens | Where-Object Primary).Count; screens = $winforms }
            nativeMonitors = $native
            ccd = $ccd
        }
        [Console]::Out.WriteLine((ConvertTo-Json -InputObject $record -Compress -Depth 8))
        if ($sample + 1 -lt $Samples) { Start-Sleep -Milliseconds $IntervalMilliseconds }
    }
} catch {
    [Console]::Error.WriteLine('Windows topology probe failed: ' + $_.Exception.Message)
    exit 1
}
