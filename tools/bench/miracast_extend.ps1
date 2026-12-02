# Miracast extend control. CCD QDC 0x12, SDC extend/validate/apply, DEVMODE read/mutate.
[CmdletBinding()]
param(
    [ValidateSet('SelfTest','Snapshot','InspectMiracast','Extend','SetMode','Restore')][string]$Action = 'InspectMiracast',
    [switch]$SelfTest,
    [string]$SnapshotPath,
    [int]$Width = 0,
    [int]$Height = 0,
    [int]$RefreshHz = 60,
    [int]$WaitSeconds = 6,
    [switch]$AllowDisplaySwitchFallback,
    [switch]$ValidateOnly
)
$ErrorActionPreference = 'Stop'
if ($SelfTest) { $Action = 'SelfTest' }
try {
    $screensAvailable = $true
    try { Add-Type -AssemblyName System.Windows.Forms } catch { $screensAvailable = $false }
    Add-Type -TypeDefinition @'
using System;
using System.Collections.Generic;
using System.Runtime.InteropServices;

public static class MiracastExtendControl
{
    private const uint QdcFlags = 0x12;
    private const uint QdcDatabaseCurrent = 0x4;
    private const uint QdcDatabaseFlags = 0x14;
    private const uint PathSupportVirtualMode = 0x8;
    private const uint ClassicModeInvalid = 0xFFFFFFFF;
    private const uint VirtualModeInvalid = 0xFFFF;
    private const int InsufficientBuffer = 122;
    private const uint MaximumCount = 128;
    private const uint SdcTopologyExtend = 0x4;
    private const uint SdcUseSupplied = 0x20;
    private const uint SdcValidate = 0x40;
    private const uint SdcApply = 0x80;
    private const uint SdcVirtualModeAware = 0x8000;
    private const int GetSourceName = 1;
    private const int GetTargetDeviceName = 2;
    private const int GetTargetBaseType = 6;
    private const int MiracastTechnology = 15;
    private const int EnumCurrentSettings = -1;
    private const uint PrimaryDeviceFlag = 0x4;
    private const int DmPelswidth = 0x80000;
    private const int DmPelsheight = 0x100000;
    private const int DmDisplayfrequency = 0x400000;

    [StructLayout(LayoutKind.Sequential)]
    public struct Luid { public uint LowPart; public int HighPart; }

    [StructLayout(LayoutKind.Sequential)]
    public struct Rational { public uint Numerator; public uint Denominator; }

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
    public struct Header { public int Type; public uint Size; public Luid AdapterId; public uint Id; }

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    public struct SourceDeviceName
    {
        public Header Header;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 32)] public string ViewGdiDeviceName;
    }

    [StructLayout(LayoutKind.Sequential)]
    public struct TargetBaseType { public Header Header; public int BaseOutputTechnology; }

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    public struct TargetDeviceName
    {
        public Header Header;
        public uint Flags;
        public int OutputTechnology;
        public ushort EdidManufactureId;
        public ushort EdidProductCodeId;
        public uint ConnectorInstance;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 64)] public string MonitorFriendlyDeviceName;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 128)] public string MonitorDevicePath;
    }

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    public struct DevModeW
    {
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 32)] public string dmDeviceName;
        public short dmSpecVersion;
        public short dmDriverVersion;
        public short dmSize;
        public short dmDriverExtra;
        public int dmFields;
        public int dmPositionX;
        public int dmPositionY;
        public int dmDisplayOrientation;
        public int dmDisplayFixedOutput;
        public short dmColor;
        public short dmDuplex;
        public short dmYResolution;
        public short dmTTOption;
        public short dmCollate;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 32)] public string dmFormName;
        public short dmLogPixels;
        public int dmBitsPerPel;
        public int dmPelsWidth;
        public int dmPelsHeight;
        public int dmDisplayFlags;
        public int dmDisplayFrequency;
        public int dmICMMethod;
        public int dmICMIntent;
        public int dmMediaType;
        public int dmDitherType;
        public int dmReserved1;
        public int dmReserved2;
        public int dmPanningWidth;
        public int dmPanningHeight;
    }

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    public struct DisplayDeviceW
    {
        public int Cb;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 32)] public string DeviceName;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 128)] public string DeviceString;
        public uint StateFlags;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 128)] public string DeviceID;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 128)] public string DeviceKey;
    }

    public sealed class ModeTriple { public int width { get; set; } public int height { get; set; } public int refresh { get; set; } }
    public sealed class CurrentModeInfo { public int x { get; set; } public int y { get; set; } public int width { get; set; } public int height { get; set; } public int refresh { get; set; } public int bits { get; set; } }
    public sealed class PathDetail
    {
        public int pathIndex { get; set; }
        public int source { get; set; }
        public int target { get; set; }
        public int technology { get; set; }
        public int baseTechnology { get; set; }
        public bool isMiracast { get; set; }
        public bool active { get; set; }
        public string gdiName { get; set; }
        public string friendlyName { get; set; }
        public string devicePath { get; set; }
        public bool primary { get; set; }
        public CurrentModeInfo currentMode { get; set; }
        public ModeTriple[] availableModes { get; set; }
    }
    public sealed class InspectResult
    {
        public int sizeStatus { get; set; }
        public int? queryStatus { get; set; }
        public int attempts { get; set; }
        public int? activePaths { get; set; }
        public int? distinctSources { get; set; }
        public int? distinctTargets { get; set; }
        public PathDetail[] paths { get; set; }
        public PathDetail miracast { get; set; }
    }
    public sealed class SnapshotData
    {
        public int sizeStatus { get; set; }
        public int? queryStatus { get; set; }
        public int attempts { get; set; }
        public int pathCount { get; set; }
        public int modeCount { get; set; }
        public byte[] pathBytes { get; set; }
        public byte[] modeBytes { get; set; }
    }
    public sealed class SetModeResult
    {
        public string gdiName { get; set; }
        public bool found { get; set; }
        public int changeStatus { get; set; }
        public bool applied { get; set; }
        public CurrentModeInfo current { get; set; }
        public ModeTriple[] availableModes { get; set; }
    }
    public sealed class DatabaseModeRef
    {
        public uint rawModeIndex { get; set; }
        public uint modeIndex { get; set; }
        public uint modeId { get; set; }
        public int infoType { get; set; }
    }
    public sealed class DatabasePathRef
    {
        public int pathIndex { get; set; }
        public uint pathFlags { get; set; }
        public uint sourceId { get; set; }
        public DatabaseModeRef sourceMode { get; set; }
        public uint targetId { get; set; }
        public DatabaseModeRef targetMode { get; set; }
        public int technology { get; set; }
        public int baseTechnology { get; set; }
        public bool isMiracast { get; set; }
        public string adapterLow { get; set; }
        public string adapterHigh { get; set; }
    }
    public sealed class DatabaseInspect
    {
        public int sizeStatus { get; set; }
        public int? queryStatus { get; set; }
        public int attempts { get; set; }
        public int? topologyId { get; set; }
        public int? pathCount { get; set; }
        public int? modeCount { get; set; }
        public DatabasePathRef[] paths { get; set; }
    }

    [DllImport("user32.dll")]
    private static extern int GetDisplayConfigBufferSizes(uint flags, out uint paths, out uint modes);
    [DllImport("user32.dll")]
    private static extern int QueryDisplayConfig(uint flags, ref uint paths, IntPtr pathBuffer, ref uint modes, IntPtr modeBuffer, IntPtr topologyId);
    [DllImport("user32.dll")]
    private static extern int SetDisplayConfig(uint numPathArrayElements, IntPtr pathArray, uint numModeInfoArrayElements, IntPtr modeInfoArray, uint flags);
    [DllImport("user32.dll", EntryPoint = "DisplayConfigGetDeviceInfo")]
    private static extern int GetDeviceInfoSource(ref SourceDeviceName packet);
    [DllImport("user32.dll", EntryPoint = "DisplayConfigGetDeviceInfo")]
    private static extern int GetDeviceInfoTargetName(ref TargetDeviceName packet);
    [DllImport("user32.dll", EntryPoint = "DisplayConfigGetDeviceInfo")]
    private static extern int GetDeviceInfoBaseType(ref TargetBaseType packet);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern bool EnumDisplaySettingsExW(string lpszDeviceName, int iModeNum, ref DevModeW lpDevMode, uint dwFlags);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern int ChangeDisplaySettingsExW(string lpszDeviceName, ref DevModeW lpDevMode, IntPtr hwnd, uint dwFlags, IntPtr lParam);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    private static extern bool EnumDisplayDevicesW(string lpDevice, uint iDevNum, ref DisplayDeviceW lpDisplayDevice, uint dwFlags);

    private static string Key(Luid adapter, uint id)
    {
        return adapter.LowPart.ToString("X8") + ":" + adapter.HighPart.ToString("X8") + ":" + id.ToString("X8");
    }
    private static int Ordinal(Dictionary<string, int> values, Luid adapter, uint id)
    {
        string key = Key(adapter, id);
        int ordinal;
        if (!values.TryGetValue(key, out ordinal)) { ordinal = values.Count; values.Add(key, ordinal); }
        return ordinal;
    }
    public static bool ShouldRefusePrimaryMutation(bool isPrimary, int posX, int posY, int distinctSources)
    {
        return isPrimary || (posX == 0 && posY == 0) || distinctSources < 2;
    }
    public static bool ModesEqual(int w1, int h1, int r1, int w2, int h2, int r2) { return w1 == w2 && h1 == h2 && r1 == r2; }
    public static bool ShouldRefuseEmptySnapshot(int pathCount, int modeCount, byte[] pathBytes, byte[] modeBytes)
    {
        if (pathCount <= 0 || modeCount <= 0) return true;
        if (pathBytes == null || modeBytes == null) return true;
        if (pathBytes.Length == 0 || modeBytes.Length == 0) return true;
        if (pathBytes.Length != pathCount * 72) return true;
        if (modeBytes.Length != modeCount * 64) return true;
        return false;
    }
    public static bool IsPrimaryDevice(string deviceName)
    {
        if (deviceName == null || deviceName.Length == 0) return false;
        for (uint i = 0; i < 64; i++)
        {
            DisplayDeviceW dd = new DisplayDeviceW();
            dd.Cb = Marshal.SizeOf(typeof(DisplayDeviceW));
            bool ok = EnumDisplayDevicesW(null, i, ref dd, 0);
            if (!ok) break;
            if (dd.DeviceName == deviceName) return (dd.StateFlags & PrimaryDeviceFlag) != 0;
        }
        return false;
    }
    public static CurrentModeInfo GetCurrentModeForDevice(string deviceName)
    {
        DevModeW dm = new DevModeW();
        dm.dmSize = (short)Marshal.SizeOf(typeof(DevModeW));
        bool ok = EnumDisplaySettingsExW(deviceName, EnumCurrentSettings, ref dm, 0);
        if (!ok) return null;
        CurrentModeInfo m = new CurrentModeInfo();
        m.x = dm.dmPositionX; m.y = dm.dmPositionY;
        m.width = dm.dmPelsWidth; m.height = dm.dmPelsHeight;
        m.refresh = dm.dmDisplayFrequency; m.bits = dm.dmBitsPerPel;
        return m;
    }
    private static void SortModes(List<ModeTriple> list)
    {
        list.Sort(delegate(ModeTriple a, ModeTriple b)
        {
            long pa = (long)a.width * (long)a.height;
            long pb = (long)b.width * (long)b.height;
            if (pa != pb) return pb.CompareTo(pa);
            return b.refresh.CompareTo(a.refresh);
        });
    }
    public static ModeTriple[] EnumModesForDevice(string deviceName)
    {
        List<ModeTriple> list = new List<ModeTriple>();
        Dictionary<string, bool> seen = new Dictionary<string, bool>();
        for (int i = 0; i < 2048; i++)
        {
            DevModeW dm = new DevModeW();
            dm.dmSize = (short)Marshal.SizeOf(typeof(DevModeW));
            if (!EnumDisplaySettingsExW(deviceName, i, ref dm, 0)) break;
            if (dm.dmPelsWidth <= 0 || dm.dmPelsHeight <= 0) continue;
            string key = dm.dmPelsWidth.ToString() + "x" + dm.dmPelsHeight.ToString() + "@" + dm.dmDisplayFrequency.ToString();
            if (seen.ContainsKey(key)) continue;
            seen[key] = true;
            ModeTriple t = new ModeTriple();
            t.width = dm.dmPelsWidth; t.height = dm.dmPelsHeight; t.refresh = dm.dmDisplayFrequency;
            list.Add(t);
        }
        SortModes(list);
        return list.ToArray();
    }
    private static IntPtr AllocTopologyPointer()
    {
        IntPtr ptr = Marshal.AllocHGlobal(sizeof(int));
        Marshal.WriteInt32(ptr, -1);
        return ptr;
    }
    private static SnapshotData QueryRawWithFlags(uint flags, out Path[] pathsOut, out int? topologyIdOut)
    {
        pathsOut = null;
        topologyIdOut = null;
        for (int attempt = 1; attempt <= 3; attempt++)
        {
            uint pathCap, modeCap;
            int sizeStatus = GetDisplayConfigBufferSizes(flags, out pathCap, out modeCap);
            if (sizeStatus != 0)
            {
                if (sizeStatus == InsufficientBuffer && attempt < 3) continue;
                SnapshotData f = new SnapshotData();
                f.sizeStatus = sizeStatus; f.queryStatus = null; f.attempts = attempt;
                f.pathCount = 0; f.modeCount = 0;
                f.pathBytes = new byte[0]; f.modeBytes = new byte[0];
                return f;
            }
            if (pathCap > MaximumCount || modeCap > MaximumCount)
            {
                SnapshotData f = new SnapshotData();
                f.sizeStatus = -1; f.queryStatus = null; f.attempts = attempt;
                f.pathCount = 0; f.modeCount = 0;
                f.pathBytes = new byte[0]; f.modeBytes = new byte[0];
                return f;
            }
            IntPtr pathPtr = IntPtr.Zero;
            IntPtr modePtr = IntPtr.Zero;
            IntPtr topologyPtr = IntPtr.Zero;
            bool usesDatabase = (flags & QdcDatabaseCurrent) != 0;
            try
            {
                int pathStride = Marshal.SizeOf(typeof(Path));
                int modeStride = Marshal.SizeOf(typeof(Mode));
                uint allocPaths = pathCap == 0 ? 1 : pathCap;
                uint allocModes = modeCap == 0 ? 1 : modeCap;
                pathPtr = Marshal.AllocHGlobal(checked((int)allocPaths * pathStride));
                modePtr = Marshal.AllocHGlobal(checked((int)allocModes * modeStride));
                if (usesDatabase) topologyPtr = AllocTopologyPointer();
                uint retPaths = pathCap;
                uint retModes = modeCap;
                int queryStatus = QueryDisplayConfig(flags, ref retPaths, pathPtr, ref retModes, modePtr, topologyPtr);
                if (queryStatus == InsufficientBuffer && attempt < 3) continue;
                SnapshotData d = new SnapshotData();
                d.sizeStatus = sizeStatus; d.queryStatus = queryStatus; d.attempts = attempt;
                if (queryStatus != 0)
                {
                    d.pathCount = 0; d.modeCount = 0;
                    d.pathBytes = new byte[0]; d.modeBytes = new byte[0];
                    return d;
                }
                if (retPaths > pathCap || retModes > modeCap)
                {
                    d.queryStatus = -1;
                    d.pathCount = 0; d.modeCount = 0;
                    d.pathBytes = new byte[0]; d.modeBytes = new byte[0];
                    return d;
                }
                if (usesDatabase) topologyIdOut = Marshal.ReadInt32(topologyPtr);
                int pathLen = checked((int)retPaths * pathStride);
                int modeLen = checked((int)retModes * modeStride);
                byte[] pb = new byte[pathLen];
                byte[] mb = new byte[modeLen];
                if (pathLen > 0) Marshal.Copy(pathPtr, pb, 0, pathLen);
                if (modeLen > 0) Marshal.Copy(modePtr, mb, 0, modeLen);
                d.pathCount = (int)retPaths; d.modeCount = (int)retModes;
                d.pathBytes = pb; d.modeBytes = mb;
                Path[] arr = new Path[(int)retPaths];
                for (int i = 0; i < arr.Length; i++)
                    arr[i] = (Path)Marshal.PtrToStructure(IntPtr.Add(pathPtr, i * pathStride), typeof(Path));
                pathsOut = arr;
                return d;
            }
            finally
            {
                if (pathPtr != IntPtr.Zero) Marshal.FreeHGlobal(pathPtr);
                if (modePtr != IntPtr.Zero) Marshal.FreeHGlobal(modePtr);
                if (topologyPtr != IntPtr.Zero) Marshal.FreeHGlobal(topologyPtr);
            }
        }
        throw new InvalidOperationException("Unreachable CCD retry state.");
    }
    private static SnapshotData QueryRawInternal(out Path[] pathsOut)
    {
        int? ignored;
        return QueryRawWithFlags(QdcFlags, out pathsOut, out ignored);
    }
    public static SnapshotData QuerySnapshot() { Path[] ignored; return QueryRawInternal(out ignored); }
    public static uint UnpackModeIndex(uint raw, bool virtualMode)
    {
        if (!virtualMode) return raw;
        uint high = (raw >> 16) & 0xFFFF;
        return high == VirtualModeInvalid ? ClassicModeInvalid : high;
    }
    public static DatabaseInspect InspectDatabaseCurrent()
    {
        Path[] paths;
        int? topologyId;
        SnapshotData snap = QueryRawWithFlags(QdcDatabaseFlags, out paths, out topologyId);
        DatabaseInspect r = new DatabaseInspect();
        r.sizeStatus = snap.sizeStatus; r.queryStatus = snap.queryStatus; r.attempts = snap.attempts;
        r.topologyId = snap.queryStatus != null && snap.queryStatus.Value == 0 ? topologyId : (int?)null;
        if (snap.sizeStatus != 0 || snap.queryStatus == null || snap.queryStatus.Value != 0 || paths == null)
        {
            r.pathCount = null; r.modeCount = null; r.paths = null;
            return r;
        }
        Dictionary<uint, Mode> modes = new Dictionary<uint, Mode>();
        int modeStride = Marshal.SizeOf(typeof(Mode));
        if (snap.modeBytes != null && modeStride > 0)
        {
            GCHandle handle = GCHandle.Alloc(snap.modeBytes, GCHandleType.Pinned);
            try
            {
                IntPtr basePtr = handle.AddrOfPinnedObject();
                for (uint i = 0; (ulong)i < (ulong)snap.modeBytes.Length / (ulong)modeStride; i++)
                    modes[i] = (Mode)Marshal.PtrToStructure(IntPtr.Add(basePtr, checked((int)i * modeStride)), typeof(Mode));
            }
            finally { try { handle.Free(); } catch { } }
        }
        List<DatabasePathRef> list = new List<DatabasePathRef>();
        for (int i = 0; i < paths.Length; i++)
        {
            bool virtualMode = (paths[i].Flags & PathSupportVirtualMode) != 0;
            DatabasePathRef p = new DatabasePathRef();
            p.pathIndex = i;
            p.pathFlags = paths[i].Flags;
            p.sourceId = paths[i].SourceInfo.Id;
            p.targetId = paths[i].TargetInfo.Id;
            p.technology = paths[i].TargetInfo.Technology;
            p.baseTechnology = -1;
            try
            {
                TargetBaseType bt = new TargetBaseType();
                bt.Header.Type = GetTargetBaseType;
                bt.Header.Size = (uint)Marshal.SizeOf(typeof(TargetBaseType));
                bt.Header.AdapterId = paths[i].TargetInfo.Adapter;
                bt.Header.Id = paths[i].TargetInfo.Id;
                if (GetDeviceInfoBaseType(ref bt) == 0) p.baseTechnology = bt.BaseOutputTechnology;
            }
            catch { p.baseTechnology = -1; }
            p.isMiracast = (p.baseTechnology == MiracastTechnology);
            p.adapterLow = paths[i].TargetInfo.Adapter.LowPart.ToString("X8");
            p.adapterHigh = paths[i].TargetInfo.Adapter.HighPart.ToString("X8");
            DatabaseModeRef sourceMode = new DatabaseModeRef();
            sourceMode.rawModeIndex = paths[i].SourceInfo.ModeIndex;
            sourceMode.modeIndex = UnpackModeIndex(paths[i].SourceInfo.ModeIndex, virtualMode);
            sourceMode.modeId = ClassicModeInvalid;
            sourceMode.infoType = -1;
            Mode sourceEntry;
            if (sourceMode.modeIndex != ClassicModeInvalid && modes.TryGetValue(sourceMode.modeIndex, out sourceEntry))
            {
                sourceMode.modeId = sourceEntry.Id;
                sourceMode.infoType = sourceEntry.InfoType;
            }
            p.sourceMode = sourceMode;
            DatabaseModeRef targetMode = new DatabaseModeRef();
            targetMode.rawModeIndex = paths[i].TargetInfo.ModeIndex;
            targetMode.modeIndex = UnpackModeIndex(paths[i].TargetInfo.ModeIndex, virtualMode);
            targetMode.modeId = ClassicModeInvalid;
            targetMode.infoType = -1;
            Mode targetEntry;
            if (targetMode.modeIndex != ClassicModeInvalid && modes.TryGetValue(targetMode.modeIndex, out targetEntry))
            {
                targetMode.modeId = targetEntry.Id;
                targetMode.infoType = targetEntry.InfoType;
            }
            p.targetMode = targetMode;
            list.Add(p);
        }
        r.pathCount = snap.pathCount; r.modeCount = snap.modeCount; r.paths = list.ToArray();
        return r;
    }
    public static InspectResult Inspect()
    {
        Path[] paths;
        SnapshotData snap = QueryRawInternal(out paths);
        InspectResult r = new InspectResult();
        r.sizeStatus = snap.sizeStatus; r.queryStatus = snap.queryStatus; r.attempts = snap.attempts;
        if (snap.sizeStatus != 0 || snap.queryStatus == null || snap.queryStatus.Value != 0 || paths == null)
        {
            r.activePaths = null; r.distinctSources = null; r.distinctTargets = null;
            r.paths = null; r.miracast = null;
            return r;
        }
        Dictionary<string, int> sources = new Dictionary<string, int>();
        Dictionary<string, int> targets = new Dictionary<string, int>();
        List<PathDetail> details = new List<PathDetail>();
        for (int i = 0; i < paths.Length; i++)
        {
            Path p = paths[i];
            PathDetail d = new PathDetail();
            d.pathIndex = i;
            d.source = Ordinal(sources, p.SourceInfo.Adapter, p.SourceInfo.Id);
            d.target = Ordinal(targets, p.TargetInfo.Adapter, p.TargetInfo.Id);
            d.technology = p.TargetInfo.Technology;
            d.active = (p.Flags & 1) != 0;
            d.baseTechnology = -1;
            d.isMiracast = false;
            try
            {
                TargetBaseType bt = new TargetBaseType();
                bt.Header.Type = GetTargetBaseType;
                bt.Header.Size = (uint)Marshal.SizeOf(typeof(TargetBaseType));
                bt.Header.AdapterId = p.TargetInfo.Adapter;
                bt.Header.Id = p.TargetInfo.Id;
                if (GetDeviceInfoBaseType(ref bt) == 0) d.baseTechnology = bt.BaseOutputTechnology;
            }
            catch { d.baseTechnology = -1; }
            d.isMiracast = (d.baseTechnology == MiracastTechnology);
            try
            {
                TargetDeviceName tn = new TargetDeviceName();
                tn.Header.Type = GetTargetDeviceName;
                tn.Header.Size = (uint)Marshal.SizeOf(typeof(TargetDeviceName));
                tn.Header.AdapterId = p.TargetInfo.Adapter;
                tn.Header.Id = p.TargetInfo.Id;
                if (GetDeviceInfoTargetName(ref tn) == 0)
                {
                    d.friendlyName = tn.MonitorFriendlyDeviceName;
                    d.devicePath = tn.MonitorDevicePath;
                }
            }
            catch { }
            try
            {
                SourceDeviceName sn = new SourceDeviceName();
                sn.Header.Type = GetSourceName;
                sn.Header.Size = (uint)Marshal.SizeOf(typeof(SourceDeviceName));
                sn.Header.AdapterId = p.SourceInfo.Adapter;
                sn.Header.Id = p.SourceInfo.Id;
                if (GetDeviceInfoSource(ref sn) == 0)
                {
                    string g = sn.ViewGdiDeviceName;
                    if (g != null) g = g.TrimEnd((char)0);
                    d.gdiName = g;
                }
            }
            catch { }
            if (d.gdiName != null && d.gdiName.Length > 0)
            {
                try { d.primary = IsPrimaryDevice(d.gdiName); } catch { d.primary = false; }
            }
            if (d.isMiracast && d.gdiName != null && d.gdiName.Length > 0)
            {
                try { d.currentMode = GetCurrentModeForDevice(d.gdiName); } catch { d.currentMode = null; }
                try { d.availableModes = EnumModesForDevice(d.gdiName); } catch { d.availableModes = new ModeTriple[0]; }
            }
            details.Add(d);
        }
        r.activePaths = paths.Length;
        r.distinctSources = sources.Count;
        r.distinctTargets = targets.Count;
        r.paths = details.ToArray();
        r.miracast = null;
        for (int i = 0; i < r.paths.Length; i++)
            if (r.paths[i].isMiracast) { r.miracast = r.paths[i]; break; }
        return r;
    }
    public static int SetExtend()
    {
        return SetDisplayConfig(0, IntPtr.Zero, 0, IntPtr.Zero, SdcTopologyExtend | SdcApply);
    }
    public static int ValidateOrRestore(byte[] pathBytes, byte[] modeBytes, int pathCount, int modeCount, bool validateOnly)
    {
        if (ShouldRefuseEmptySnapshot(pathCount, modeCount, pathBytes, modeBytes)) return -100;
        int pathStride = Marshal.SizeOf(typeof(Path));
        int modeStride = Marshal.SizeOf(typeof(Mode));
        if (pathBytes.Length != pathCount * pathStride || modeBytes.Length != modeCount * modeStride) return -101;
        IntPtr pathPtr = IntPtr.Zero;
        IntPtr modePtr = IntPtr.Zero;
        try
        {
            pathPtr = Marshal.AllocHGlobal(pathBytes.Length);
            modePtr = Marshal.AllocHGlobal(modeBytes.Length);
            Marshal.Copy(pathBytes, 0, pathPtr, pathBytes.Length);
            Marshal.Copy(modeBytes, 0, modePtr, modeBytes.Length);
            uint flags = (validateOnly ? SdcValidate : SdcApply) | SdcUseSupplied | SdcVirtualModeAware;
            return SetDisplayConfig((uint)pathCount, pathPtr, (uint)modeCount, modePtr, flags);
        }
        finally
        {
            if (pathPtr != IntPtr.Zero) Marshal.FreeHGlobal(pathPtr);
            if (modePtr != IntPtr.Zero) Marshal.FreeHGlobal(modePtr);
        }
    }
    public static SetModeResult FindAndSetMode(string gdiName, int width, int height, int refresh)
    {
        SetModeResult r = new SetModeResult();
        r.gdiName = gdiName; r.found = false; r.changeStatus = -101; r.applied = false;
        List<ModeTriple> modes = new List<ModeTriple>();
        Dictionary<string, bool> seen = new Dictionary<string, bool>();
        DevModeW match = new DevModeW();
        bool hasMatch = false;
        for (int i = 0; i < 2048; i++)
        {
            DevModeW dm = new DevModeW();
            dm.dmSize = (short)Marshal.SizeOf(typeof(DevModeW));
            if (!EnumDisplaySettingsExW(gdiName, i, ref dm, 0)) break;
            if (dm.dmPelsWidth <= 0 || dm.dmPelsHeight <= 0) continue;
            string key = dm.dmPelsWidth.ToString() + "x" + dm.dmPelsHeight.ToString() + "@" + dm.dmDisplayFrequency.ToString();
            if (!seen.ContainsKey(key))
            {
                seen[key] = true;
                ModeTriple t = new ModeTriple();
                t.width = dm.dmPelsWidth; t.height = dm.dmPelsHeight; t.refresh = dm.dmDisplayFrequency;
                modes.Add(t);
            }
            if (!hasMatch && ModesEqual(dm.dmPelsWidth, dm.dmPelsHeight, dm.dmDisplayFrequency, width, height, refresh))
            {
                match = dm;
                hasMatch = true;
            }
        }
        SortModes(modes);
        r.availableModes = modes.ToArray();
        if (!hasMatch)
        {
            try { r.current = GetCurrentModeForDevice(gdiName); } catch { r.current = null; }
            return r;
        }
        r.found = true;
        match.dmFields = DmPelswidth | DmPelsheight | DmDisplayfrequency;
        match.dmSize = (short)Marshal.SizeOf(typeof(DevModeW));
        int status = ChangeDisplaySettingsExW(gdiName, ref match, IntPtr.Zero, 0, IntPtr.Zero);
        r.changeStatus = status;
        CurrentModeInfo cur = null;
        try { cur = GetCurrentModeForDevice(gdiName); } catch { cur = null; }
        r.current = cur;
        r.applied = (status == 0 && cur != null && ModesEqual(cur.width, cur.height, cur.refresh, width, height, refresh));
        return r;
    }
    private static void Check(bool condition, string message)
    {
        if (!condition) throw new InvalidOperationException("ABI/self-test: " + message);
    }
    public static void SelfTest()
    {
        Check(Marshal.SizeOf(typeof(Luid)) == 8, "Luid size");
        Check(Marshal.SizeOf(typeof(Path)) == 72, "Path size");
        Check(Marshal.SizeOf(typeof(Mode)) == 64, "Mode size");
        Check(Marshal.SizeOf(typeof(Header)) == 20, "Header size");
        Check(Marshal.SizeOf(typeof(SourceDeviceName)) == 84, "SourceDeviceName size");
        Check(Marshal.SizeOf(typeof(TargetBaseType)) == 24, "TargetBaseType size");
        Check(Marshal.SizeOf(typeof(TargetDeviceName)) == 420, "TargetDeviceName size");
        Check(Marshal.SizeOf(typeof(DevModeW)) == 220, "DevModeW size");
        Check(Marshal.OffsetOf(typeof(Luid), "LowPart").ToInt32() == 0 && Marshal.OffsetOf(typeof(Luid), "HighPart").ToInt32() == 4, "Luid offsets");
        Check(Marshal.OffsetOf(typeof(Path), "SourceInfo").ToInt32() == 0 && Marshal.OffsetOf(typeof(Path), "TargetInfo").ToInt32() == 20 && Marshal.OffsetOf(typeof(Path), "Flags").ToInt32() == 68, "Path offsets");
        Check(Marshal.OffsetOf(typeof(Mode), "InfoType").ToInt32() == 0 && Marshal.OffsetOf(typeof(Mode), "Id").ToInt32() == 4 && Marshal.OffsetOf(typeof(Mode), "Adapter").ToInt32() == 8 && Marshal.OffsetOf(typeof(Mode), "PixelRate").ToInt32() == 16 && Marshal.OffsetOf(typeof(Mode), "ScanLineOrdering").ToInt32() == 56, "Mode offsets");
        Check(Marshal.OffsetOf(typeof(Header), "Type").ToInt32() == 0 && Marshal.OffsetOf(typeof(Header), "Size").ToInt32() == 4 && Marshal.OffsetOf(typeof(Header), "AdapterId").ToInt32() == 8 && Marshal.OffsetOf(typeof(Header), "Id").ToInt32() == 16, "Header offsets");
        Check(Marshal.OffsetOf(typeof(SourceDeviceName), "Header").ToInt32() == 0 && Marshal.OffsetOf(typeof(SourceDeviceName), "ViewGdiDeviceName").ToInt32() == 20, "SourceDeviceName offsets");
        Check(Marshal.OffsetOf(typeof(TargetBaseType), "Header").ToInt32() == 0 && Marshal.OffsetOf(typeof(TargetBaseType), "BaseOutputTechnology").ToInt32() == 20, "TargetBaseType offsets");
        Check(Marshal.OffsetOf(typeof(TargetDeviceName), "Header").ToInt32() == 0 && Marshal.OffsetOf(typeof(TargetDeviceName), "Flags").ToInt32() == 20 && Marshal.OffsetOf(typeof(TargetDeviceName), "OutputTechnology").ToInt32() == 24 && Marshal.OffsetOf(typeof(TargetDeviceName), "EdidManufactureId").ToInt32() == 28 && Marshal.OffsetOf(typeof(TargetDeviceName), "EdidProductCodeId").ToInt32() == 30 && Marshal.OffsetOf(typeof(TargetDeviceName), "ConnectorInstance").ToInt32() == 32 && Marshal.OffsetOf(typeof(TargetDeviceName), "MonitorFriendlyDeviceName").ToInt32() == 36 && Marshal.OffsetOf(typeof(TargetDeviceName), "MonitorDevicePath").ToInt32() == 164, "TargetDeviceName offsets");
        Check(Marshal.OffsetOf(typeof(DevModeW), "dmDeviceName").ToInt32() == 0 && Marshal.OffsetOf(typeof(DevModeW), "dmSize").ToInt32() == 68 && Marshal.OffsetOf(typeof(DevModeW), "dmFields").ToInt32() == 72 && Marshal.OffsetOf(typeof(DevModeW), "dmPositionX").ToInt32() == 76 && Marshal.OffsetOf(typeof(DevModeW), "dmPositionY").ToInt32() == 80 && Marshal.OffsetOf(typeof(DevModeW), "dmBitsPerPel").ToInt32() == 168 && Marshal.OffsetOf(typeof(DevModeW), "dmPelsWidth").ToInt32() == 172 && Marshal.OffsetOf(typeof(DevModeW), "dmPelsHeight").ToInt32() == 176 && Marshal.OffsetOf(typeof(DevModeW), "dmDisplayFrequency").ToInt32() == 184, "DevModeW offsets");
        Check(ShouldRefusePrimaryMutation(true, 1920, 0, 2) && ShouldRefusePrimaryMutation(false, 0, 0, 2) && ShouldRefusePrimaryMutation(false, 1920, 0, 1) && !ShouldRefusePrimaryMutation(false, 1920, 0, 2), "primary guard");
        Check(ModesEqual(1920, 1080, 60, 1920, 1080, 60) && !ModesEqual(1920, 1080, 60, 1920, 1080, 59) && !ModesEqual(1280, 720, 60, 1920, 1080, 60), "mode match");
        Check(ShouldRefuseEmptySnapshot(0, 0, null, null) && ShouldRefuseEmptySnapshot(1, 1, new byte[72], new byte[10]) && ShouldRefuseEmptySnapshot(1, 1, null, new byte[64]) && !ShouldRefuseEmptySnapshot(1, 1, new byte[72], new byte[64]), "empty snapshot");
        Check(QdcDatabaseFlags == 0x14 && (QdcDatabaseFlags & QdcDatabaseCurrent) != 0 && QdcDatabaseFlags != QdcFlags, "db flags");
        Check(UnpackModeIndex(0x0001FFFFu, true) == 1u && UnpackModeIndex(0xFFFF0002u, true) == ClassicModeInvalid && UnpackModeIndex(1u, false) == 1u && UnpackModeIndex(ClassicModeInvalid, false) == ClassicModeInvalid, "virtual mode unpack");
    }
}
'@ -ErrorAction Stop
    [MiracastExtendControl]::SelfTest()
    if ($Action -eq 'SelfTest') {
        [Console]::Out.WriteLine('SELFTEST OK')
        exit 0
    }
    if ($Action -eq 'Snapshot') {
        if ([string]::IsNullOrWhiteSpace($SnapshotPath)) { throw 'SnapshotPath required for Snapshot' }
        $snap = [MiracastExtendControl]::QuerySnapshot()
        if ($snap.sizeStatus -ne 0 -or $snap.queryStatus -eq $null -or $snap.queryStatus -ne 0) {
            $fail = [ordered]@{ utc = [DateTime]::UtcNow.ToString('o'); sizeStatus = $snap.sizeStatus; queryStatus = $snap.queryStatus; attempts = $snap.attempts }
            [Console]::Out.WriteLine((ConvertTo-Json -InputObject $fail -Compress -Depth 5))
            exit 1
        }
        $utc = [DateTime]::UtcNow.ToString('o')
        $screens = @()
        if ($screensAvailable) {
            try {
                $all = @([System.Windows.Forms.Screen]::AllScreens)
                $screens = @($all | ForEach-Object { [ordered]@{ primary = $_.Primary; deviceName = $_.DeviceName; x = $_.Bounds.X; y = $_.Bounds.Y; width = $_.Bounds.Width; height = $_.Bounds.Height } })
            } catch { $screens = @() }
        }
        $record = [ordered]@{
            utc = $utc; qdcFlags = 18; pathCount = $snap.pathCount; modeCount = $snap.modeCount
            sizeStatus = $snap.sizeStatus; queryStatus = $snap.queryStatus; attempts = $snap.attempts
            pathsBase64 = [Convert]::ToBase64String($snap.pathBytes); modesBase64 = [Convert]::ToBase64String($snap.modeBytes)
            screens = $screens
        }
        $parent = [IO.Path]::GetDirectoryName($SnapshotPath)
        if ($parent -ne $null -and $parent -ne '' -and -not (Test-Path $parent)) { New-Item -ItemType Directory -Path $parent -Force | Out-Null }
        (ConvertTo-Json -InputObject $record -Depth 8) | Out-File -FilePath $SnapshotPath -Encoding utf8
        $summary = [ordered]@{
            utc = $utc; qdcFlags = 18; pathCount = $snap.pathCount; modeCount = $snap.modeCount
            sizeStatus = $snap.sizeStatus; queryStatus = $snap.queryStatus; snapshotPath = $SnapshotPath; screens = $screens
        }
        [Console]::Out.WriteLine((ConvertTo-Json -InputObject $summary -Compress -Depth 8))
        exit 0
    }
    if ($Action -eq 'InspectMiracast') {
        $insp = [MiracastExtendControl]::Inspect()
        $record = [ordered]@{
            utc = [DateTime]::UtcNow.ToString('o'); sizeStatus = $insp.sizeStatus; queryStatus = $insp.queryStatus; attempts = $insp.attempts
            activePaths = $insp.activePaths; distinctSources = $insp.distinctSources; distinctTargets = $insp.distinctTargets
            miracast = $insp.miracast; paths = $insp.paths
        }
        [Console]::Out.WriteLine((ConvertTo-Json -InputObject $record -Compress -Depth 10))
        exit 0
    }
    if ($Action -eq 'Extend') {
        $preInspect = [MiracastExtendControl]::Inspect()
        $preDatabase = [MiracastExtendControl]::InspectDatabaseCurrent()
        $preDatabaseFailed = ($preDatabase.queryStatus -eq $null -or $preDatabase.queryStatus -ne 0)
        $setStatus = [MiracastExtendControl]::SetExtend()
        $usedFallback = $false
        $insp = [MiracastExtendControl]::Inspect()
        if (($setStatus -ne 0 -or $insp.distinctSources -eq $null -or $insp.distinctSources -lt 2) -and $AllowDisplaySwitchFallback) {
            try {
                $ds = Join-Path $env:SystemRoot 'System32\DisplaySwitch.exe'
                if (-not (Test-Path $ds)) { $ds = 'DisplaySwitch.exe' }
                & $ds /extend
                $usedFallback = $true
            } catch { $usedFallback = $true }
        }
        $end = [DateTime]::UtcNow.AddSeconds([Math]::Max(0, $WaitSeconds))
        while ($true) {
            $insp = [MiracastExtendControl]::Inspect()
            $ok = ($insp.distinctSources -ne $null -and $insp.distinctSources -ge 2 -and $insp.miracast -ne $null -and -not $insp.miracast.primary)
            if ($ok -or [DateTime]::UtcNow -ge $end) { break }
            Start-Sleep -Seconds 1
        }
        $miracastOut = $null
        if ($insp.miracast -ne $null) {
            $cm = $insp.miracast.currentMode
            $bounds = $null
            if ($cm -ne $null) { $bounds = [ordered]@{ x = $cm.x; y = $cm.y; width = $cm.width; height = $cm.height } }
            $miracastOut = [ordered]@{
                deviceName = $insp.miracast.gdiName; friendlyName = $insp.miracast.friendlyName
                currentMode = $cm; bounds = $bounds; availableModes = $insp.miracast.availableModes
                baseTechnology = $insp.miracast.baseTechnology; primary = $insp.miracast.primary
            }
        }
        $preMiracast = $null
        if ($preInspect.miracast -ne $null) {
            $preMiracast = [ordered]@{
                gdiName = $preInspect.miracast.gdiName; friendlyName = $preInspect.miracast.friendlyName
                source = $preInspect.miracast.source; currentMode = $preInspect.miracast.currentMode
                availableModes = $preInspect.miracast.availableModes
                baseTechnology = $preInspect.miracast.baseTechnology; primary = $preInspect.miracast.primary
            }
        }
        $preDatabaseOut = [ordered]@{
            flags = 20; sizeStatus = $preDatabase.sizeStatus; queryStatus = $preDatabase.queryStatus
            attempts = $preDatabase.attempts; topologyId = $preDatabase.topologyId
            pathCount = $preDatabase.pathCount; modeCount = $preDatabase.modeCount
            unknown = $preDatabaseFailed; dbResolutionUnknown = $true; paths = $preDatabase.paths
        }
        $record = [ordered]@{
            utc = [DateTime]::UtcNow.ToString('o'); setStatus = $setStatus; usedFallback = $usedFallback
            activePaths = $insp.activePaths; distinctSources = $insp.distinctSources; distinctTargets = $insp.distinctTargets
            miracast = $miracastOut; allPaths = $insp.paths
            preExtendActive = [ordered]@{
                sizeStatus = $preInspect.sizeStatus; queryStatus = $preInspect.queryStatus; attempts = $preInspect.attempts
                activePaths = $preInspect.activePaths; distinctSources = $preInspect.distinctSources
                distinctTargets = $preInspect.distinctTargets; paths = $preInspect.paths
            }
            preExtendMiracast = $preMiracast; preExtendDatabaseCurrent = $preDatabaseOut
        }
        [Console]::Out.WriteLine((ConvertTo-Json -InputObject $record -Compress -Depth 10))
        $hasExtend = ($insp.distinctSources -ne $null -and $insp.distinctSources -ge 2 -and $insp.miracast -ne $null -and -not $insp.miracast.primary)
        if ($setStatus -eq 5) { exit 5 }
        if (-not $hasExtend) { exit 1 }
        exit 0
    }
    if ($Action -eq 'SetMode') {
        if ($Width -le 0 -or $Height -le 0) { throw 'Width/Height required for SetMode' }
        $insp = [MiracastExtendControl]::Inspect()
        if ($insp.miracast -eq $null) {
            $ref = [ordered]@{ utc = [DateTime]::UtcNow.ToString('o'); refused = $true; reason = 'no Miracast target'; distinctSources = $insp.distinctSources }
            [Console]::Out.WriteLine((ConvertTo-Json -InputObject $ref -Compress -Depth 6))
            exit 1
        }
        $m = $insp.miracast
        $px = 0; $py = 0
        if ($m.currentMode -ne $null) { $px = $m.currentMode.x; $py = $m.currentMode.y }
        $dsCount = 0
        if ($insp.distinctSources -ne $null) { $dsCount = [int]$insp.distinctSources }
        if ([MiracastExtendControl]::ShouldRefusePrimaryMutation([bool]$m.primary, [int]$px, [int]$py, [int]$dsCount)) {
            $ref = [ordered]@{ utc = [DateTime]::UtcNow.ToString('o'); refused = $true; reason = 'Miracast is primary or not extended'; gdiName = $m.gdiName; primary = $m.primary; x = $px; y = $py; distinctSources = $dsCount }
            [Console]::Out.WriteLine((ConvertTo-Json -InputObject $ref -Compress -Depth 6))
            exit 1
        }
        $res = [MiracastExtendControl]::FindAndSetMode($m.gdiName, $Width, $Height, $RefreshHz)
        $bounds = $null
        if ($res.current -ne $null) { $bounds = [ordered]@{ x = $res.current.x; y = $res.current.y; width = $res.current.width; height = $res.current.height } }
        $record = [ordered]@{
            utc = [DateTime]::UtcNow.ToString('o'); gdiName = $res.gdiName
            requested = [ordered]@{ width = $Width; height = $Height; refresh = $RefreshHz }
            changeStatus = $res.changeStatus; applied = $res.applied; found = $res.found
            current = $res.current; bounds = $bounds; availableModes = $res.availableModes
        }
        [Console]::Out.WriteLine((ConvertTo-Json -InputObject $record -Compress -Depth 10))
        if (-not $res.found -or $res.changeStatus -ne 0 -or -not $res.applied) { exit 1 }
        exit 0
    }
    if ($Action -eq 'Restore') {
        if ([string]::IsNullOrWhiteSpace($SnapshotPath)) { throw 'SnapshotPath required for Restore' }
        $json = Get-Content -Raw -Path $SnapshotPath | ConvertFrom-Json
        $pathBytes = [Convert]::FromBase64String($json.pathsBase64)
        $modeBytes = [Convert]::FromBase64String($json.modesBase64)
        $pathCount = [int]$json.pathCount
        $modeCount = [int]$json.modeCount
        if ([MiracastExtendControl]::ShouldRefuseEmptySnapshot($pathCount, $modeCount, $pathBytes, $modeBytes)) { throw 'Refusing empty snapshot restore' }
        $status = [MiracastExtendControl]::ValidateOrRestore($pathBytes, $modeBytes, $pathCount, $modeCount, [bool]$ValidateOnly)
        $insp = [MiracastExtendControl]::Inspect()
        $record = [ordered]@{
            utc = [DateTime]::UtcNow.ToString('o'); status = $status; validateOnly = [bool]$ValidateOnly
            pathCount = $pathCount; modeCount = $modeCount
            activePaths = $insp.activePaths; distinctSources = $insp.distinctSources
            sizeStatus = $insp.sizeStatus; queryStatus = $insp.queryStatus
        }
        [Console]::Out.WriteLine((ConvertTo-Json -InputObject $record -Compress -Depth 6))
        if ($status -ne 0) { exit 1 }
        exit 0
    }
    throw 'Unknown Action: ' + $Action
} catch {
    [Console]::Error.WriteLine('Miracast extend failed: ' + $_.Exception.Message)
    exit 1
}
