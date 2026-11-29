using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Runtime.InteropServices;
using System.Threading;

public class MultiTouchProbe {
    [DllImport("user32.dll", SetLastError = true)]
    static extern IntPtr CreateWindowEx(
        uint dwExStyle, string lpClassName, string lpWindowName, uint dwStyle,
        int x, int y, int nWidth, int nHeight, IntPtr hWndParent, IntPtr hMenu,
        IntPtr hInstance, IntPtr lpParam);

    [DllImport("user32.dll")]
    static extern bool DestroyWindow(IntPtr hWnd);

    [DllImport("user32.dll")]
    static extern bool ShowWindow(IntPtr hWnd, int nCmdShow);

    [DllImport("user32.dll")]
    static extern bool UpdateWindow(IntPtr hWnd);

    [DllImport("user32.dll")]
    static extern bool SetForegroundWindow(IntPtr hWnd);

    [DllImport("user32.dll")]
    static extern IntPtr GetForegroundWindow();

    [DllImport("user32.dll")]
    static extern IntPtr WindowFromPoint(POINT point);

    [DllImport("user32.dll")]
    static extern uint GetWindowThreadProcessId(IntPtr window, IntPtr processId);

    [DllImport("kernel32.dll")]
    static extern uint GetCurrentThreadId();

    [DllImport("user32.dll")]
    static extern bool AttachThreadInput(uint fromThread, uint toThread, bool attach);

    [DllImport("user32.dll")]
    static extern int GetSystemMetrics(int nIndex);

    [DllImport("user32.dll")]
    static extern bool SetLayeredWindowAttributes(IntPtr hwnd, uint crKey, byte bAlpha, uint dwFlags);

    [DllImport("user32.dll")]
    static extern bool RegisterTouchWindow(IntPtr hWnd, uint ulFlags);

    [DllImport("user32.dll")]
    static extern bool GetPointerType(uint pointerId, out uint pointerType);

    [DllImport("user32.dll", SetLastError = true)]
    public static extern bool GetPointerInfo(uint pointerId, out POINTER_INFO pointerInfo);

    [DllImport("user32.dll")]
    static extern int DefWindowProc(IntPtr hWnd, uint uMsg, IntPtr wParam, IntPtr lParam);

    [DllImport("user32.dll")]
    static extern ushort RegisterClass(ref WNDCLASS lpWndClass);

    [DllImport("user32.dll")]
    static extern bool GetMessage(out MSG lpMsg, IntPtr hWnd, uint wMsgFilterMin, uint wMsgFilterMax);

    [DllImport("user32.dll")]
    static extern bool TranslateMessage(ref MSG lpMsg);

    [DllImport("user32.dll")]
    static extern IntPtr DispatchMessage(ref MSG lpMsg);

    [DllImport("user32.dll")]
    static extern void PostQuitMessage(int nExitCode);

    [DllImport("user32.dll")]
    static extern bool PostMessage(IntPtr hWnd, uint Msg, IntPtr wParam, IntPtr lParam);

    [DllImport("kernel32.dll")]
    static extern IntPtr GetModuleHandle(string lpModuleName);

    [DllImport("gdi32.dll")]
    static extern IntPtr GetStockObject(int fnObject);

    [DllImport("user32.dll", SetLastError = true)]
    static extern bool RegisterRawInputDevices([In] RAWINPUTDEVICE[] pRawInputDevices, uint uiNumDevices, uint cbSize);

    [DllImport("user32.dll")]
    static extern uint GetRawInputData(IntPtr hRawInput, uint uiCommand, IntPtr pData, ref uint pcbSize, uint cbSizeHeader);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    static extern uint GetRawInputDeviceInfo(IntPtr hDevice, uint uiCommand, IntPtr pData, ref uint pcbSize);

    [DllImport("shell32.dll")]
    static extern int SHGetPropertyStoreForWindow(IntPtr hwnd, ref Guid riid, out IPropertyStore ppv);

    [StructLayout(LayoutKind.Sequential)]
    struct RAWINPUTDEVICE {
        public ushort usUsagePage;
        public ushort usUsage;
        public uint dwFlags;
        public IntPtr hwndTarget;
    }

    [StructLayout(LayoutKind.Sequential)]
    struct RAWINPUTHEADER {
        public uint dwType;
        public uint dwSize;
        public IntPtr hDevice;
        public IntPtr wParam;
    }

    [StructLayout(LayoutKind.Sequential, Pack = 4)]
    struct PROPERTYKEY {
        public Guid fmtid;
        public uint pid;
    }

    [StructLayout(LayoutKind.Explicit, Size = 16)]
    struct PROPVARIANT {
        [FieldOffset(0)] public ushort vt;
        [FieldOffset(8)] public short boolVal;
    }

    [ComImport, Guid("886D8EEB-8CF2-4446-8D02-CDBA1DBDCF99"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IPropertyStore {
        [PreserveSig] int GetCount(out uint cProps);
        [PreserveSig] int GetAt(uint iProp, out PROPERTYKEY pkey);
        [PreserveSig] int GetValue(ref PROPERTYKEY key, out PROPVARIANT pv);
        [PreserveSig] int SetValue(ref PROPERTYKEY key, ref PROPVARIANT propvar);
        [PreserveSig] int Commit();
    }

    delegate IntPtr WndProcDelegate(IntPtr hWnd, uint msg, IntPtr wParam, IntPtr lParam);

    [StructLayout(LayoutKind.Sequential)]
    struct WNDCLASS {
        public uint style;
        public WndProcDelegate lpfnWndProc;
        public int cbClsExtra;
        public int cbWndExtra;
        public IntPtr hInstance;
        public IntPtr hIcon;
        public IntPtr hCursor;
        public IntPtr hbrBackground;
        public string lpszMenuName;
        public string lpszClassName;
    }

    [StructLayout(LayoutKind.Sequential)]
    struct MSG {
        public IntPtr hwnd;
        public uint message;
        public IntPtr wParam;
        public IntPtr lParam;
        public uint time;
        public int pt_x;
        public int pt_y;
    }

    [StructLayout(LayoutKind.Sequential)]
    public struct POINT {
        public int x;
        public int y;
    }

    [StructLayout(LayoutKind.Sequential)]
    public struct POINTER_INFO {
        public uint pointerType;
        public uint pointerId;
        public uint frameId;
        public uint pointerFlags;
        public IntPtr sourceDevice;
        public IntPtr hwndTarget;
        public POINT ptPixelLocation;
        public POINT ptHimetricLocation;
        public POINT ptPixelLocationRaw;
        public POINT ptHimetricLocationRaw;
        public uint dwTime;
        public uint historyCount;
        public int InputData;
        public uint dwKeyStates;
        public ulong PerformanceCount;
        public uint ButtonChangeType;
    }

    public delegate bool GetPointerInfoFunc(uint pointerId, out POINTER_INFO pointerInfo);
    public static GetPointerInfoFunc queryPointerInfo = GetPointerInfo;

    const uint WS_POPUP = 0x80000000;
    const uint WS_VISIBLE = 0x10000000;
    const uint WS_EX_TOPMOST = 0x00000008;
    const uint WS_EX_LAYERED = 0x00080000;
    const uint WS_EX_TOOLWINDOW = 0x00000080;
    const uint LWA_ALPHA = 0x00000002;

    const uint WM_DESTROY = 0x0002;
    const uint WM_CLOSE = 0x0010;
    const uint WM_INPUT = 0x00FF;
    const uint WM_TOUCH = 0x0240;
    const uint WM_POINTERUPDATE = 0x0245;
    const uint WM_POINTERDOWN = 0x0246;
    const uint WM_POINTERUP = 0x0247;
    const uint WM_POINTERCAPTURECHANGED = 0x024C;

    public const uint PT_POINTER = 1;
    public const uint PT_TOUCH = 2;
    public const uint PT_PEN = 3;
    public const uint PT_MOUSE = 4;

    public const uint POINTER_FLAG_NONE = 0x00000000;
    public const uint POINTER_FLAG_NEW = 0x00000001;
    public const uint POINTER_FLAG_INRANGE = 0x00000002;
    public const uint POINTER_FLAG_INCONTACT = 0x00000004;
    public const uint POINTER_FLAG_CANCELED = 0x00008000;
    public const uint POINTER_FLAG_DOWN = 0x00010000;
    public const uint POINTER_FLAG_UPDATE = 0x00020000;
    public const uint POINTER_FLAG_UP = 0x00040000;
    public const uint POINTER_FLAG_CAPTURECHANGED = 0x00200000;

    static int totalDowns = 0;
    static int maxConcurrent = 0;
    static HashSet<uint> activeIds = new HashSet<uint>();
    static HashSet<uint> distinctIds = new HashSet<uint>();
    static int penDowns = 0;
    static int maxPenConcurrent = 0;
    static bool touchPenConcurrent = false;
    static HashSet<uint> activePenIds = new HashSet<uint>();
    static HashSet<uint> distinctPenIds = new HashSet<uint>();

    static int confirmedMaxConcurrent = 0;
    static bool confirmedTouchPenConcurrent = false;
    static HashSet<string> loggedCandidatePairs = new HashSet<string>();
    static HashSet<uint> loggedQueryFailures = new HashSet<uint>();
    static int validMoveCount = 0;
    static string lastMoveLine = null;
    static string lastUpInfoLine = null;

    // Opt-in edge-capture state (Windows 11 edge swipe verification).
    static bool edgeCaptureMode = false;
    static HashSet<int> activeRawSlots = new HashSet<int>();
    static HashSet<IntPtr> loggedRawDevices = new HashSet<IntPtr>();
    static int rawTouchDowns = 0;
    static int rawTouchMoves = 0;
    static int rawTouchUps = 0;

    const uint RID_INPUT = 0x10000003;
    const uint RIM_TYPEHID = 2;
    const uint RIDI_DEVICENAME = 0x20000007;
    const uint RIDEV_INPUTSINK = 0x00000100;

    // Shared monotonic clock for DOWN/UP/MOVE hold/repeat checks.
    // NOTE: tMs is Windows receive-side time only; it does not prove Android-side intervals.
    // NOTE: coords may be virtualized when the process is not DPI-aware;
    // physical mapping is unverified, do not claim physical-coordinate proof.
    static readonly Stopwatch monotonicClock = Stopwatch.StartNew();
    static long CurrentMonotonicMs() {
        return monotonicClock.ElapsedMilliseconds;
    }

    static StreamWriter logWriter = null;
    static object lockObj = new object();

    static void Log(string text) {
        string line = string.Format("[{0:HH:mm:ss.fff}] {1}", DateTime.Now, text);
        Console.WriteLine(line);
        lock (lockObj) {
            if (logWriter != null) {
                logWriter.WriteLine(line);
                logWriter.Flush();
            }
        }
    }

    static string PointerTypeName(bool recognized, uint pointerType) {
        if (!recognized) return "UNKNOWN";
        if (pointerType == PT_TOUCH) return "TOUCH";
        if (pointerType == PT_PEN) return "PEN";
        if (pointerType == PT_MOUSE) return "MOUSE";
        return "OTHER";
    }

    static void RecordPointerDown(bool recognized, uint pointerType, uint pointerId) {
        lock (lockObj) {
            if (recognized && pointerType == PT_TOUCH) {
                totalDowns++;
                activeIds.Add(pointerId);
                distinctIds.Add(pointerId);
                maxConcurrent = Math.Max(maxConcurrent, activeIds.Count);
            } else if (recognized && pointerType == PT_PEN) {
                penDowns++;
                activePenIds.Add(pointerId);
                distinctPenIds.Add(pointerId);
                maxPenConcurrent = Math.Max(maxPenConcurrent, activePenIds.Count);
            }
            if (activeIds.Count > 0 && activePenIds.Count > 0) touchPenConcurrent = true;
        }
    }

    static void RecordPointerUp(uint pointerId) {
        lock (lockObj) {
            activeIds.Remove(pointerId);
            activePenIds.Remove(pointerId);
        }
    }

    public static bool VerifyPointer(uint pointerId, uint expectedType, out POINTER_INFO info, out bool isStale) {
        isStale = false;
        if (!queryPointerInfo(pointerId, out info)) {
            int err = Marshal.GetLastWin32Error();
            if (loggedQueryFailures.Add(pointerId)) {
                Log(string.Format("GetPointerInfo failed id={0} win32Error={1}", pointerId, err));
            }
            return false;
        }
        if (info.pointerId != pointerId) {
            return false;
        }
        if (info.pointerType != expectedType) {
            return false;
        }
        if ((info.pointerFlags & POINTER_FLAG_INCONTACT) == 0 ||
            (info.pointerFlags & POINTER_FLAG_CANCELED) != 0 ||
            (info.pointerFlags & POINTER_FLAG_UP) != 0 ||
            (info.pointerFlags & POINTER_FLAG_CAPTURECHANGED) != 0) {
            isStale = true;
            return false;
        }
        return true;
    }

    public static void EvaluateCandidateConcurrency() {
        lock (lockObj) {
            List<uint> confirmedTouches = new List<uint>();
            List<POINTER_INFO> touchInfos = new List<POINTER_INFO>();
            List<uint> staleTouches = new List<uint>();

            foreach (uint id in activeIds) {
                POINTER_INFO info;
                bool isStale;
                if (VerifyPointer(id, PT_TOUCH, out info, out isStale)) {
                    confirmedTouches.Add(id);
                    touchInfos.Add(info);
                } else if (isStale) {
                    staleTouches.Add(id);
                }
            }

            foreach (uint stale in staleTouches) {
                activeIds.Remove(stale);
            }

            List<uint> confirmedPens = new List<uint>();
            List<POINTER_INFO> penInfos = new List<POINTER_INFO>();
            List<uint> stalePens = new List<uint>();

            foreach (uint id in activePenIds) {
                POINTER_INFO info;
                bool isStale;
                if (VerifyPointer(id, PT_PEN, out info, out isStale)) {
                    confirmedPens.Add(id);
                    penInfos.Add(info);
                } else if (isStale) {
                    stalePens.Add(id);
                }
            }

            foreach (uint stale in stalePens) {
                activePenIds.Remove(stale);
            }

            if (confirmedTouches.Count > confirmedMaxConcurrent) {
                confirmedMaxConcurrent = confirmedTouches.Count;
            }

            if (confirmedTouches.Count > 0 && confirmedPens.Count > 0) {
                confirmedTouchPenConcurrent = true;
            }

            if (confirmedTouches.Count >= 2) {
                for (int i = 0; i < confirmedTouches.Count; i++) {
                    for (int j = i + 1; j < confirmedTouches.Count; j++) {
                        string pairKey = string.Format("T{0}-T{1}", confirmedTouches[i], confirmedTouches[j]);
                        if (loggedCandidatePairs.Add(pairKey)) {
                            POINTER_INFO p1 = touchInfos[i];
                            POINTER_INFO p2 = touchInfos[j];
                            Log(string.Format("CONFIRMED-CONCURRENT TOUCH+TOUCH p1[id={0} type=TOUCH flags=0x{1:X8} dev=0x{2:X} pt=({3},{4})] p2[id={5} type=TOUCH flags=0x{6:X8} dev=0x{7:X} pt=({8},{9})]",
                                p1.pointerId, p1.pointerFlags, p1.sourceDevice.ToInt64(), p1.ptPixelLocation.x, p1.ptPixelLocation.y,
                                p2.pointerId, p2.pointerFlags, p2.sourceDevice.ToInt64(), p2.ptPixelLocation.x, p2.ptPixelLocation.y));
                        }
                    }
                }
            }

            if (confirmedTouches.Count > 0 && confirmedPens.Count > 0) {
                for (int i = 0; i < confirmedTouches.Count; i++) {
                    for (int j = 0; j < confirmedPens.Count; j++) {
                        string pairKey = string.Format("T{0}-P{1}", confirmedTouches[i], confirmedPens[j]);
                        if (loggedCandidatePairs.Add(pairKey)) {
                            POINTER_INFO p1 = touchInfos[i];
                            POINTER_INFO p2 = penInfos[j];
                            Log(string.Format("CONFIRMED-CONCURRENT TOUCH+PEN touch[id={0} flags=0x{1:X8} dev=0x{2:X} pt=({3},{4})] pen[id={5} flags=0x{6:X8} dev=0x{7:X} pt=({8},{9})]",
                                p1.pointerId, p1.pointerFlags, p1.sourceDevice.ToInt64(), p1.ptPixelLocation.x, p1.ptPixelLocation.y,
                                p2.pointerId, p2.pointerFlags, p2.sourceDevice.ToInt64(), p2.ptPixelLocation.x, p2.ptPixelLocation.y));
                        }
                    }
                }
            }
        }
    }

    public static void ProcessRawTouchReport(IntPtr dev, byte[] report, int offset, int length, long tMs) {
        if (report == null) return;
        if (length != 10) return;
        if (offset < 0 || offset + 10 > report.Length) return;
        int rid = report[offset];
        if (rid < 1 || rid > 10) return;
        int flags = report[offset + 1];
        bool tip = (flags & 0x01) != 0;
        int cid = report[offset + 2];
        int x = report[offset + 3] | (report[offset + 4] << 8);
        int y = report[offset + 5] | (report[offset + 6] << 8);
        int cnt = report[offset + 9];
        int slot = (rid << 8) | cid;
        long devAddr = dev.ToInt64();
        lock (lockObj) {
            if (cnt > 0 && tip) {
                if (activeRawSlots.Add(slot)) {
                    rawTouchDowns++;
                    Log(string.Format("RAW-TOUCH-DOWN dev=0x{0:X} rid={1} cid={2} x={3} y={4} flags=0x{5:X2} cnt={6} tMs={7}",
                        devAddr, rid, cid, x, y, flags, cnt, tMs));
                } else {
                    rawTouchMoves++;
                    Log(string.Format("RAW-TOUCH-MOVE dev=0x{0:X} rid={1} cid={2} x={3} y={4} flags=0x{5:X2} cnt={6} tMs={7}",
                        devAddr, rid, cid, x, y, flags, cnt, tMs));
                }
            } else {
                if (activeRawSlots.Remove(slot)) {
                    rawTouchUps++;
                    Log(string.Format("RAW-TOUCH-UP dev=0x{0:X} rid={1} cid={2} x={3} y={4} flags=0x{5:X2} cnt={6} tMs={7}",
                        devAddr, rid, cid, x, y, flags, cnt, tMs));
                }
            }
        }
    }

    static string GetRawDeviceName(IntPtr dev) {
        try {
            uint len = 0;
            GetRawInputDeviceInfo(dev, RIDI_DEVICENAME, IntPtr.Zero, ref len);
            if (len == 0) return "?";
            IntPtr nameBuf = Marshal.AllocHGlobal((int)(len * 2 + 2));
            try {
                uint r = GetRawInputDeviceInfo(dev, RIDI_DEVICENAME, nameBuf, ref len);
                if (r == 0 || r == 0xFFFFFFFF) return "?";
                string name = Marshal.PtrToStringUni(nameBuf);
                return name != null ? name : "?";
            } finally {
                Marshal.FreeHGlobal(nameBuf);
            }
        } catch (Exception ex) {
            Log("RAW-HID-NAME failed: " + ex.Message);
            return "?";
        }
    }

    static void HandleRawInput(IntPtr lParam) {
        long tMs = CurrentMonotonicMs();
        uint headerSize = (uint)Marshal.SizeOf(typeof(RAWINPUTHEADER));
        uint size = 0;
        GetRawInputData(lParam, RID_INPUT, IntPtr.Zero, ref size, headerSize);
        if (size < headerSize + 8) return;
        IntPtr buf = Marshal.AllocHGlobal((int)size);
        try {
            uint bufSize = size;
            uint copied = GetRawInputData(lParam, RID_INPUT, buf, ref bufSize, headerSize);
            if (copied == 0 || copied == 0xFFFFFFFF || copied > size) return;
            RAWINPUTHEADER hdr = (RAWINPUTHEADER)Marshal.PtrToStructure(buf, typeof(RAWINPUTHEADER));
            IntPtr dev = hdr.hDevice;
            uint dwType = hdr.dwType;
            if (dwType != RIM_TYPEHID) return;
            int hidOffset = (int)headerSize;
            int dwSizeHid = Marshal.ReadInt32(buf, hidOffset);
            int dwCount = Marshal.ReadInt32(buf, hidOffset + 4);
            if (dwSizeHid <= 0 || dwCount <= 0) return;
            int dataOffset = hidOffset + 8;
            if ((long)dataOffset + (long)dwCount * (long)dwSizeHid > (long)copied) return;
            bool first;
            lock (lockObj) {
                first = loggedRawDevices.Add(dev);
            }
            if (first) {
                Log(string.Format("RAW-HID-DEVICE dev=0x{0:X} name={1}", dev.ToInt64(), GetRawDeviceName(dev)));
            }
            byte[] raw = new byte[copied];
            Marshal.Copy(buf, raw, 0, (int)copied);
            for (int i = 0; i < dwCount; i++) {
                int off = dataOffset + i * dwSizeHid;
                ProcessRawTouchReport(dev, raw, off, dwSizeHid, tMs);
            }
        } finally {
            Marshal.FreeHGlobal(buf);
        }
    }

    static void DisableEdgeGesturesForWindow(IntPtr hwnd) {
        IPropertyStore store = null;
        try {
            Guid iid = new Guid("886D8EEB-8CF2-4446-8D02-CDBA1DBDCF99");
            int hrGet = SHGetPropertyStoreForWindow(hwnd, ref iid, out store);
            if (hrGet != 0 || store == null) {
                Log(string.Format("EDGE-GESTURE-DISABLE ok={0} hrSet=0x{1:X} hrCommit=0x{2:X}", false, hrGet, 0));
                return;
            }
            PROPERTYKEY key = new PROPERTYKEY();
            key.fmtid = new Guid("32CE38B2-2C9A-41B1-9BC5-B3784394AA44");
            key.pid = 2;
            PROPVARIANT val = new PROPVARIANT();
            val.vt = 11;
            val.boolVal = -1;
            int hrSet = store.SetValue(ref key, ref val);
            int hrCommit = 0;
            bool ok = false;
            if (hrSet == 0) {
                hrCommit = store.Commit();
                ok = hrCommit == 0;
            }
            Log(string.Format("EDGE-GESTURE-DISABLE ok={0} hrSet=0x{1:X} hrCommit=0x{2:X}", ok, hrSet, hrCommit));
        } catch (Exception ex) {
            Log("EDGE-GESTURE-DISABLE exception: " + ex.Message);
        } finally {
            if (store != null) Marshal.ReleaseComObject(store);
        }
    }

    static void RegisterRawDigitizer(IntPtr hwnd) {
        RAWINPUTDEVICE[] devs = new RAWINPUTDEVICE[1];
        devs[0].usUsagePage = 0x0D;
        devs[0].usUsage = 0x04;
        devs[0].dwFlags = RIDEV_INPUTSINK;
        devs[0].hwndTarget = hwnd;
        bool ok = RegisterRawInputDevices(devs, 1, (uint)Marshal.SizeOf(typeof(RAWINPUTDEVICE)));
        int err = ok ? 0 : Marshal.GetLastWin32Error();
        Log(string.Format("RAW-INPUT-REGISTERED ok={0} err={1}", ok, err));
    }

    public static void ResetState() {
        lock (lockObj) {
            totalDowns = 0;
            maxConcurrent = 0;
            activeIds.Clear();
            distinctIds.Clear();
            penDowns = 0;
            maxPenConcurrent = 0;
            touchPenConcurrent = false;
            activePenIds.Clear();
            distinctPenIds.Clear();
            confirmedMaxConcurrent = 0;
            confirmedTouchPenConcurrent = false;
            loggedCandidatePairs.Clear();
            loggedQueryFailures.Clear();
            validMoveCount = 0;
            lastMoveLine = null;
            lastUpInfoLine = null;
            activeRawSlots.Clear();
            loggedRawDevices.Clear();
            rawTouchDowns = 0;
            rawTouchMoves = 0;
            rawTouchUps = 0;
            queryPointerInfo = GetPointerInfo;
        }
    }

    static IntPtr WndProc(IntPtr hWnd, uint msg, IntPtr wParam, IntPtr lParam) {
        if (msg == WM_POINTERDOWN) {
            long tMs = CurrentMonotonicMs();
            uint pId = (uint)((ulong)wParam & 0xFFFF);
            uint pType = 0;
            bool ok = GetPointerType(pId, out pType);
            int x = (short)((ulong)lParam & 0xFFFF);
            int y = (short)(((ulong)lParam >> 16) & 0xFFFF);
            string typeName = PointerTypeName(ok, pType);

            RecordPointerDown(ok, pType, pId);
            Log(string.Format("POINTER-DOWN type={0} id={1} x={2} y={3} active={4} penActive={5} tMs={6}",
                typeName, pId, x, y, activeIds.Count, activePenIds.Count, tMs));

            if (activeIds.Count + activePenIds.Count >= 2 || (activeIds.Count > 0 && activePenIds.Count > 0)) {
                EvaluateCandidateConcurrency();
            }
            return IntPtr.Zero;
        }
        else if (msg == WM_POINTERUP) {
            long tMs = CurrentMonotonicMs();
            uint pId = (uint)((ulong)wParam & 0xFFFF);
            uint pType = 0;
            bool ok = GetPointerType(pId, out pType);
            int x = (short)((ulong)lParam & 0xFFFF);
            int y = (short)(((ulong)lParam >> 16) & 0xFFFF);
            string typeName = PointerTypeName(ok, pType);

            bool wasTouchUp;
            bool wasPenUp;
            lock (lockObj) {
                wasTouchUp = activeIds.Contains(pId);
                wasPenUp = activePenIds.Contains(pId);
            }

            RecordPointerUp(pId);
            Log(string.Format("POINTER-UP type={0} id={1} x={2} y={3} active={4} penActive={5} tMs={6}",
                typeName, pId, x, y, activeIds.Count, activePenIds.Count, tMs));
            // UP alone cannot prove no cancel; fail closed unless id/type/flags/active all match.
            POINTER_INFO upInfo;
            if (queryPointerInfo(pId, out upInfo)) {
                string upResult = null;
                string upReason = null;
                if (upInfo.pointerId != pId) {
                    upResult = "unknown";
                    upReason = string.Format("id-mismatch got={0}", upInfo.pointerId);
                } else if (!wasTouchUp && !wasPenUp) {
                    upResult = "unknown";
                    upReason = "no-active-down";
                } else if (wasTouchUp && wasPenUp) {
                    // Same id in both active sets is ambiguous; never claim a clean UP.
                    upResult = "unknown";
                    upReason = "ambiguous-active-sets";
                } else if ((wasTouchUp && !wasPenUp && upInfo.pointerType != PT_TOUCH) ||
                    (!wasTouchUp && wasPenUp && upInfo.pointerType != PT_PEN)) {
                    upResult = "unknown";
                    upReason = string.Format("type-mismatch expected={0} got={1}",
                        wasTouchUp ? "TOUCH" : "PEN",
                        PointerTypeName(true, upInfo.pointerType));
                } else if ((upInfo.pointerFlags & POINTER_FLAG_CANCELED) != 0) {
                    upResult = "canceled";
                } else if ((upInfo.pointerFlags & POINTER_FLAG_CAPTURECHANGED) != 0) {
                    upResult = "unknown";
                    upReason = "capturechanged";
                } else if ((upInfo.pointerFlags & POINTER_FLAG_INCONTACT) != 0) {
                    // UP means contact ended; UP with INCONTACT is contradictory.
                    upResult = "unknown";
                    upReason = "up-with-incontact";
                } else if ((upInfo.pointerFlags & POINTER_FLAG_DOWN) != 0 ||
                    (upInfo.pointerFlags & POINTER_FLAG_UPDATE) != 0) {
                    // Unexpected state-change mix on UP; not a clean UP.
                    upResult = "unknown";
                    upReason = "up-with-down-or-update";
                } else if ((upInfo.pointerFlags & POINTER_FLAG_UP) == 0) {
                    upResult = "unknown";
                    upReason = "missing-up";
                } else {
                    // Only describes this verified UP message, not the whole sequence.
                    upResult = "up-confirmed";
                }
                string upLine;
                if (upResult == "unknown") {
                    upLine = string.Format("POINTER-UP-INFO id={0} result=unknown reason={1} flags=0x{2:X8} tMs={3}",
                        pId, upReason, upInfo.pointerFlags, tMs);
                } else {
                    upLine = string.Format("POINTER-UP-INFO type={0} id={1} flags=0x{2:X8} result={3} tMs={4}",
                        PointerTypeName(true, upInfo.pointerType), pId, upInfo.pointerFlags,
                        upResult, tMs);
                }
                lock (lockObj) { lastUpInfoLine = upLine; }
                Log(upLine);
            } else {
                int upErr = Marshal.GetLastWin32Error();
                string upLine = string.Format("POINTER-UP-INFO id={0} result=unknown reason=query-failed win32Error={1} tMs={2}",
                    pId, upErr, tMs);
                lock (lockObj) { lastUpInfoLine = upLine; }
                Log(upLine);
            }
            return IntPtr.Zero;
        }
        else if (msg == WM_POINTERUPDATE) {
            long tMs = CurrentMonotonicMs();
            uint pId = (uint)((ulong)wParam & 0xFFFF);
            POINTER_INFO info;
            if (queryPointerInfo(pId, out info)) {
                if (info.pointerId != pId) {
                    // Wrong id must never count as valid MOVE and must not touch real active state.
                    Log(string.Format("POINTER-UPDATE id-mismatch req={0} got={1} flags=0x{2:X8}", pId, info.pointerId, info.pointerFlags));
                } else if ((info.pointerFlags & POINTER_FLAG_CANCELED) != 0 ||
                    (info.pointerFlags & POINTER_FLAG_INCONTACT) == 0 ||
                    (info.pointerFlags & POINTER_FLAG_UP) != 0 ||
                    (info.pointerFlags & POINTER_FLAG_CAPTURECHANGED) != 0) {
                    RecordPointerUp(info.pointerId);
                    Log(string.Format("POINTER-UPDATE inactive id={0} flags=0x{1:X8}", info.pointerId, info.pointerFlags));
                } else if ((info.pointerFlags & POINTER_FLAG_UPDATE) == 0 ||
                    (info.pointerFlags & POINTER_FLAG_DOWN) != 0) {
                    // Simple update requires UPDATE without state-change flags; never a MOVE.
                    Log(string.Format("POINTER-UPDATE anomalous id={0} flags=0x{1:X8} reason=missing-update-or-extra-down", info.pointerId, info.pointerFlags));
                } else {
                    string moveType = PointerTypeName(true, info.pointerType);
                    bool isTouchMove = info.pointerType == PT_TOUCH && activeIds.Contains(pId);
                    bool isPenMove = info.pointerType == PT_PEN && activePenIds.Contains(pId);
                    if (isTouchMove || isPenMove) {
                        // Real active UPDATE: record id, verified type, flags, coords, monotonic time.
                        string line = string.Format("POINTER-MOVE type={0} id={1} x={2} y={3} flags=0x{4:X8} tMs={5} dwTime={6} qpc={7}",
                            moveType, pId, info.ptPixelLocation.x, info.ptPixelLocation.y,
                            info.pointerFlags, tMs, info.dwTime, info.PerformanceCount);
                        lock (lockObj) {
                            validMoveCount++;
                            lastMoveLine = line;
                        }
                        Log(line);
                    } else {
                        Log(string.Format("POINTER-UPDATE non-active type={0} id={1} flags=0x{2:X8}", moveType, pId, info.pointerFlags));
                    }
                    if (activeIds.Count + activePenIds.Count >= 2 || (activeIds.Count > 0 && activePenIds.Count > 0)) {
                        EvaluateCandidateConcurrency();
                    }
                }
            } else {
                int err = Marshal.GetLastWin32Error();
                if (loggedQueryFailures.Add(pId)) {
                    Log(string.Format("GetPointerInfo failed on update id={0} win32Error={1}", pId, err));
                }
            }
            return IntPtr.Zero;
        }
        else if (msg == WM_POINTERCAPTURECHANGED) {
            uint pId = (uint)((ulong)wParam & 0xFFFF);
            RecordPointerUp(pId);
            Log(string.Format("POINTER-CAPTURE-CHANGED id={0} active={1} penActive={2}",
                pId, activeIds.Count, activePenIds.Count));
            return IntPtr.Zero;
        }
        else if (msg == WM_TOUCH) {
            Log(string.Format("WM_TOUCH received wParam={0} lParam={1}", wParam, lParam));
            return IntPtr.Zero;
        }
        else if (msg == WM_INPUT) {
            if (edgeCaptureMode) HandleRawInput(lParam);
            return (IntPtr)DefWindowProc(hWnd, msg, wParam, lParam);
        }
        else if (msg == WM_CLOSE) {
            DestroyWindow(hWnd);
            return IntPtr.Zero;
        }
        else if (msg == WM_DESTROY) {
            PostQuitMessage(0);
            return IntPtr.Zero;
        }
        return (IntPtr)DefWindowProc(hWnd, msg, wParam, lParam);
    }

    static WndProcDelegate wndProcDelegate;

    public static bool IsInputWindowReady(IntPtr window, IntPtr foreground, IntPtr[] hits) {
        if (window == IntPtr.Zero || foreground != window || hits.Length == 0) return false;
        foreach (IntPtr hit in hits) {
            if (hit != window) return false;
        }
        return true;
    }

    static bool PrepareInputWindow(IntPtr window, int x, int y, int width, int height) {
        bool requested = SetForegroundWindow(window);
        if (!requested) {
            uint currentThread = GetCurrentThreadId();
            uint foregroundThread = GetWindowThreadProcessId(GetForegroundWindow(), IntPtr.Zero);
            bool attached = foregroundThread != 0 && foregroundThread != currentThread &&
                AttachThreadInput(currentThread, foregroundThread, true);
            if (attached) {
                bool detached;
                try { requested = SetForegroundWindow(window); }
                finally {
                    detached = AttachThreadInput(currentThread, foregroundThread, false);
                }
                if (!detached) {
                    Log("WINDOW-NOT-READY input thread detach failed");
                    return false;
                }
            }
        }
        var wait = System.Diagnostics.Stopwatch.StartNew();
        int[] percentages = new int[] { 5, 50, 95 };
        IntPtr[] hits = new IntPtr[9];
        IntPtr foreground;
        do {
            int index = 0;
            foreach (int horizontal in percentages) {
                foreach (int vertical in percentages) {
                    hits[index++] = WindowFromPoint(new POINT {
                        x = x + width * horizontal / 100,
                        y = y + height * vertical / 100
                    });
                }
            }
            foreground = GetForegroundWindow();
            if (IsInputWindowReady(window, foreground, hits)) {
                Log(string.Format("WINDOW-READY hwnd=0x{0:X} foreground=0x{1:X} hitSamples=9/9 activationRequested={2}",
                    window.ToInt64(), foreground.ToInt64(), requested));
                return true;
            }
            // The Cast flyout can outlive activation while its dismissal animates.
            Thread.Sleep(50);
        } while (wait.ElapsedMilliseconds < 3000);
        Log(string.Format("WINDOW-NOT-READY hwnd=0x{0:X} foreground=0x{1:X} activationRequested={2}",
            window.ToInt64(), foreground.ToInt64(), requested));
        return false;
    }

    public static int Main(string[] args) {
        if (args.Length > 0 && args[0] == "--selfcheck") {
            // Test 1: PointerTypeName mapping
            if (PointerTypeName(false, PT_TOUCH) != "UNKNOWN" ||
                PointerTypeName(true, PT_TOUCH) != "TOUCH" ||
                PointerTypeName(true, PT_PEN) != "PEN" ||
                PointerTypeName(true, PT_MOUSE) != "MOUSE" ||
                PointerTypeName(true, 99) != "OTHER") {
                Console.WriteLine("FAIL: PointerTypeName");
                return 1;
            }

            // Test 2: Legacy down/up tracking
            ResetState();
            RecordPointerDown(true, PT_TOUCH, 1);
            RecordPointerDown(true, PT_PEN, 2);
            if (totalDowns != 1 || penDowns != 1 || maxConcurrent != 1 ||
                maxPenConcurrent != 1 || !touchPenConcurrent) {
                Console.WriteLine("FAIL: Legacy down tracking");
                return 1;
            }
            RecordPointerUp(1);
            RecordPointerUp(2);
            if (activeIds.Count != 0 || activePenIds.Count != 0) {
                Console.WriteLine("FAIL: Legacy up tracking");
                return 1;
            }

            // Test 3: Failed query must not count as success; logs error once per id
            ResetState();
            queryPointerInfo = delegate(uint id, out POINTER_INFO info) {
                info = new POINTER_INFO();
                return false;
            };
            RecordPointerDown(true, PT_TOUCH, 10);
            RecordPointerDown(true, PT_TOUCH, 11);
            EvaluateCandidateConcurrency();
            if (maxConcurrent != 2) {
                Console.WriteLine("FAIL: legacy maxConcurrent should still be 2");
                return 1;
            }
            if (confirmedMaxConcurrent != 0) {
                Console.WriteLine("FAIL: failed query must not produce confirmedMaxConcurrent");
                return 1;
            }

            // Test 4: POINTER_FLAG_CANCELED rejected
            ResetState();
            queryPointerInfo = delegate(uint id, out POINTER_INFO info) {
                info = new POINTER_INFO();
                info.pointerId = id;
                info.pointerType = PT_TOUCH;
                info.pointerFlags = POINTER_FLAG_INCONTACT | POINTER_FLAG_CANCELED;
                return true;
            };
            RecordPointerDown(true, PT_TOUCH, 20);
            RecordPointerDown(true, PT_TOUCH, 21);
            EvaluateCandidateConcurrency();
            if (confirmedMaxConcurrent != 0) {
                Console.WriteLine("FAIL: CANCELED pointer must not be confirmed");
                return 1;
            }
            if (activeIds.Count != 0) {
                Console.WriteLine("FAIL: CANCELED pointer should be pruned from activeIds");
                return 1;
            }

            // Test 5: Non-INCONTACT pointer rejected (hovering without surface contact)
            ResetState();
            queryPointerInfo = delegate(uint id, out POINTER_INFO info) {
                info = new POINTER_INFO();
                info.pointerId = id;
                info.pointerType = PT_TOUCH;
                info.pointerFlags = POINTER_FLAG_INRANGE;
                return true;
            };
            RecordPointerDown(true, PT_TOUCH, 30);
            RecordPointerDown(true, PT_TOUCH, 31);
            EvaluateCandidateConcurrency();
            if (confirmedMaxConcurrent != 0) {
                Console.WriteLine("FAIL: Non-INCONTACT pointer must not be confirmed");
                return 1;
            }
            if (activeIds.Count != 0) {
                Console.WriteLine("FAIL: Non-INCONTACT pointer should be pruned from activeIds");
                return 1;
            }

            // Test 6: POINTER_FLAG_UP rejected even if INCONTACT flag is set
            ResetState();
            queryPointerInfo = delegate(uint id, out POINTER_INFO info) {
                info = new POINTER_INFO();
                info.pointerId = id;
                info.pointerType = PT_TOUCH;
                info.pointerFlags = POINTER_FLAG_INCONTACT | POINTER_FLAG_UP;
                return true;
            };
            RecordPointerDown(true, PT_TOUCH, 35);
            RecordPointerDown(true, PT_TOUCH, 36);
            EvaluateCandidateConcurrency();
            if (confirmedMaxConcurrent != 0) {
                Console.WriteLine("FAIL: UP flag must reject pointer");
                return 1;
            }
            if (activeIds.Count != 0) {
                Console.WriteLine("FAIL: UP flag should prune pointer from activeIds");
                return 1;
            }

            // Test 7: POINTER_FLAG_CAPTURECHANGED rejected even if INCONTACT flag is set
            ResetState();
            queryPointerInfo = delegate(uint id, out POINTER_INFO info) {
                info = new POINTER_INFO();
                info.pointerId = id;
                info.pointerType = PT_TOUCH;
                info.pointerFlags = POINTER_FLAG_INCONTACT | POINTER_FLAG_CAPTURECHANGED;
                return true;
            };
            RecordPointerDown(true, PT_TOUCH, 37);
            RecordPointerDown(true, PT_TOUCH, 38);
            EvaluateCandidateConcurrency();
            if (confirmedMaxConcurrent != 0) {
                Console.WriteLine("FAIL: CAPTURECHANGED flag must reject pointer");
                return 1;
            }
            if (activeIds.Count != 0) {
                Console.WriteLine("FAIL: CAPTURECHANGED flag should prune pointer from activeIds");
                return 1;
            }

            // Test 8: info.pointerId mismatch rejected
            ResetState();
            queryPointerInfo = delegate(uint id, out POINTER_INFO info) {
                info = new POINTER_INFO();
                info.pointerId = id + 999; // Mismatched pointerId returned by driver/OS
                info.pointerType = PT_TOUCH;
                info.pointerFlags = POINTER_FLAG_INCONTACT | POINTER_FLAG_DOWN;
                return true;
            };
            RecordPointerDown(true, PT_TOUCH, 39);
            RecordPointerDown(true, PT_TOUCH, 40);
            EvaluateCandidateConcurrency();
            if (confirmedMaxConcurrent != 0) {
                Console.WriteLine("FAIL: mismatched pointerId must not be confirmed");
                return 1;
            }

            // Test 9: One valid and one invalid candidate: confirmedMaxConcurrent must be 1, not 2
            ResetState();
            queryPointerInfo = delegate(uint id, out POINTER_INFO info) {
                info = new POINTER_INFO();
                info.pointerId = id;
                info.sourceDevice = new IntPtr(0x999);
                if (id == 45) {
                    info.pointerType = PT_TOUCH;
                    info.pointerFlags = POINTER_FLAG_INCONTACT | POINTER_FLAG_DOWN;
                } else if (id == 46) {
                    // id 46 is invalid (UP flag set)
                    info.pointerType = PT_TOUCH;
                    info.pointerFlags = POINTER_FLAG_INCONTACT | POINTER_FLAG_UP;
                }
                return true;
            };
            RecordPointerDown(true, PT_TOUCH, 45);
            RecordPointerDown(true, PT_TOUCH, 46);
            EvaluateCandidateConcurrency();
            if (maxConcurrent != 2) {
                Console.WriteLine("FAIL: legacy maxConcurrent should be 2");
                return 1;
            }
            if (confirmedMaxConcurrent != 1) {
                Console.WriteLine("FAIL: 1 valid + 1 invalid must result in confirmedMaxConcurrent=1");
                return 1;
            }
            if (!activeIds.Contains(45) || activeIds.Contains(46)) {
                Console.WriteLine("FAIL: invalid pointer 46 should be pruned while 45 is kept");
                return 1;
            }

            // Test 10: Typed touch + pen concurrency confirmed
            ResetState();
            queryPointerInfo = delegate(uint id, out POINTER_INFO info) {
                info = new POINTER_INFO();
                info.pointerId = id;
                info.sourceDevice = new IntPtr(0x1234);
                info.ptPixelLocation.x = (int)id * 10;
                info.ptPixelLocation.y = (int)id * 20;
                if (id == 50) {
                    info.pointerType = PT_TOUCH;
                    info.pointerFlags = POINTER_FLAG_INCONTACT | POINTER_FLAG_DOWN;
                } else if (id == 51) {
                    info.pointerType = PT_PEN;
                    info.pointerFlags = POINTER_FLAG_INCONTACT | POINTER_FLAG_DOWN;
                }
                return true;
            };
            RecordPointerDown(true, PT_TOUCH, 50);
            RecordPointerDown(true, PT_PEN, 51);
            EvaluateCandidateConcurrency();
            if (!touchPenConcurrent || !confirmedTouchPenConcurrent) {
                Console.WriteLine("FAIL: typed touch+pen should be confirmed concurrent");
                return 1;
            }

            // Test 11: Dual touch concurrency confirmed
            ResetState();
            queryPointerInfo = delegate(uint id, out POINTER_INFO info) {
                info = new POINTER_INFO();
                info.pointerId = id;
                info.pointerType = PT_TOUCH;
                info.pointerFlags = POINTER_FLAG_INCONTACT | POINTER_FLAG_DOWN;
                info.sourceDevice = new IntPtr(0x5678);
                info.ptPixelLocation.x = (int)id * 5;
                info.ptPixelLocation.y = (int)id * 6;
                return true;
            };
            RecordPointerDown(true, PT_TOUCH, 60);
            RecordPointerDown(true, PT_TOUCH, 61);
            EvaluateCandidateConcurrency();
            if (maxConcurrent != 2 || confirmedMaxConcurrent != 2) {
                Console.WriteLine("FAIL: dual touch should produce confirmedMaxConcurrent=2");
                return 1;
            }

            // Test 12: WM_POINTERCAPTURECHANGED cleans up active pointer
            ResetState();
            RecordPointerDown(true, PT_TOUCH, 70);
            if (activeIds.Count != 1) return 1;
            WndProc(IntPtr.Zero, WM_POINTERCAPTURECHANGED, (IntPtr)70, IntPtr.Zero);
            if (activeIds.Count != 0) {
                Console.WriteLine("FAIL: WM_POINTERCAPTURECHANGED should clear pointer from activeIds");
                return 1;
            }

            // Test 13: WM_POINTERUPDATE cancels pointer on CANCELED flag
            ResetState();
            RecordPointerDown(true, PT_TOUCH, 80);
            queryPointerInfo = delegate(uint id, out POINTER_INFO info) {
                info = new POINTER_INFO();
                info.pointerId = id;
                info.pointerType = PT_TOUCH;
                info.pointerFlags = POINTER_FLAG_CANCELED;
                return true;
            };
            WndProc(IntPtr.Zero, WM_POINTERUPDATE, (IntPtr)80, IntPtr.Zero);
            if (activeIds.Count != 0) {
                Console.WriteLine("FAIL: WM_POINTERUPDATE with CANCELED should clear pointer");
                return 1;
            }

            // Test 14: valid touch UPDATE records exact MOVE with timing fields
            ResetState();
            RecordPointerDown(true, PT_TOUCH, 81);
            queryPointerInfo = delegate(uint id, out POINTER_INFO info) {
                info = new POINTER_INFO();
                info.pointerId = id;
                info.pointerType = PT_TOUCH;
                info.pointerFlags = POINTER_FLAG_INCONTACT | POINTER_FLAG_UPDATE;
                info.ptPixelLocation.x = 123;
                info.ptPixelLocation.y = 456;
                info.dwTime = 777;
                info.PerformanceCount = 888;
                return true;
            };
            WndProc(IntPtr.Zero, WM_POINTERUPDATE, (IntPtr)81, IntPtr.Zero);
            if (validMoveCount != 1 || lastMoveLine == null) {
                Console.WriteLine("FAIL: valid touch UPDATE must record one MOVE");
                return 1;
            }
            if (!lastMoveLine.Contains("POINTER-MOVE") || !lastMoveLine.Contains("type=TOUCH") ||
                !lastMoveLine.Contains("id=81") || !lastMoveLine.Contains("x=123 y=456") ||
                !lastMoveLine.Contains("tMs=") || !lastMoveLine.Contains("dwTime=777") ||
                !lastMoveLine.Contains("qpc=888")) {
                Console.WriteLine("FAIL: touch MOVE line must carry id/type/flags/coords/timing");
                return 1;
            }
            if (activeIds.Count != 1) {
                Console.WriteLine("FAIL: valid MOVE must keep pointer active");
                return 1;
            }

            // Test 15: valid pen UPDATE records exact MOVE
            ResetState();
            RecordPointerDown(true, PT_PEN, 82);
            queryPointerInfo = delegate(uint id, out POINTER_INFO info2) {
                info2 = new POINTER_INFO();
                info2.pointerId = id;
                info2.pointerType = PT_PEN;
                info2.pointerFlags = POINTER_FLAG_INCONTACT | POINTER_FLAG_UPDATE;
                info2.ptPixelLocation.x = 11;
                info2.ptPixelLocation.y = 22;
                info2.dwTime = 333;
                info2.PerformanceCount = 444;
                return true;
            };
            WndProc(IntPtr.Zero, WM_POINTERUPDATE, (IntPtr)82, IntPtr.Zero);
            if (validMoveCount != 1 || lastMoveLine == null ||
                !lastMoveLine.Contains("type=PEN") || !lastMoveLine.Contains("id=82") ||
                !lastMoveLine.Contains("x=11 y=22")) {
                Console.WriteLine("FAIL: valid pen UPDATE must record exact MOVE");
                return 1;
            }

            // Test 16: id mismatch, stale/canceled, and query failure never count as MOVE
            ResetState();
            RecordPointerDown(true, PT_TOUCH, 83);
            queryPointerInfo = delegate(uint id, out POINTER_INFO info3) {
                info3 = new POINTER_INFO();
                info3.pointerId = (uint)(id + 999);
                info3.pointerType = PT_TOUCH;
                info3.pointerFlags = POINTER_FLAG_INCONTACT | POINTER_FLAG_UPDATE;
                return true;
            };
            WndProc(IntPtr.Zero, WM_POINTERUPDATE, (IntPtr)83, IntPtr.Zero);
            if (validMoveCount != 0) {
                Console.WriteLine("FAIL: id mismatch must not record MOVE");
                return 1;
            }
            queryPointerInfo = delegate(uint id, out POINTER_INFO info4) {
                info4 = new POINTER_INFO();
                info4.pointerId = id;
                info4.pointerType = PT_TOUCH;
                info4.pointerFlags = POINTER_FLAG_INCONTACT | POINTER_FLAG_UP;
                return true;
            };
            WndProc(IntPtr.Zero, WM_POINTERUPDATE, (IntPtr)83, IntPtr.Zero);
            if (validMoveCount != 0) {
                Console.WriteLine("FAIL: stale/UP UPDATE must not record MOVE");
                return 1;
            }
            queryPointerInfo = delegate(uint id, out POINTER_INFO info5) {
                info5 = new POINTER_INFO();
                return false;
            };
            WndProc(IntPtr.Zero, WM_POINTERUPDATE, (IntPtr)83, IntPtr.Zero);
            if (validMoveCount != 0) {
                Console.WriteLine("FAIL: query failure must not record MOVE");
                return 1;
            }

            // Test 17: WM_POINTERUP is fail-closed; only exact active UP claims up-confirmed
            ResetState();
            RecordPointerDown(true, PT_TOUCH, 90);
            queryPointerInfo = delegate(uint id, out POINTER_INFO upOk) {
                upOk = new POINTER_INFO();
                upOk.pointerId = id;
                upOk.pointerType = PT_TOUCH;
                upOk.pointerFlags = POINTER_FLAG_UP | POINTER_FLAG_INRANGE;
                return true;
            };
            WndProc(IntPtr.Zero, WM_POINTERUP, (IntPtr)90, IntPtr.Zero);
            if (lastUpInfoLine == null || !lastUpInfoLine.Contains("POINTER-UP-INFO") ||
                !lastUpInfoLine.Contains("id=90") || !lastUpInfoLine.Contains("result=up-confirmed")) {
                Console.WriteLine("FAIL: clean UP must record up-confirmed UP-INFO");
                return 1;
            }
            queryPointerInfo = delegate(uint id, out POINTER_INFO upCancel) {
                upCancel = new POINTER_INFO();
                upCancel.pointerId = id;
                upCancel.pointerType = PT_TOUCH;
                upCancel.pointerFlags = POINTER_FLAG_CANCELED | POINTER_FLAG_UP;
                return true;
            };
            RecordPointerDown(true, PT_TOUCH, 91);
            WndProc(IntPtr.Zero, WM_POINTERUP, (IntPtr)91, IntPtr.Zero);
            if (lastUpInfoLine == null || !lastUpInfoLine.Contains("id=91") ||
                !lastUpInfoLine.Contains("result=canceled")) {
                Console.WriteLine("FAIL: canceled UP must record canceled, not clean UP");
                return 1;
            }
            queryPointerInfo = delegate(uint id, out POINTER_INFO upFail) {
                upFail = new POINTER_INFO();
                return false;
            };
            RecordPointerDown(true, PT_TOUCH, 92);
            WndProc(IntPtr.Zero, WM_POINTERUP, (IntPtr)92, IntPtr.Zero);
            if (lastUpInfoLine == null || !lastUpInfoLine.Contains("id=92") ||
                !lastUpInfoLine.Contains("result=unknown")) {
                Console.WriteLine("FAIL: UP query failure must record unknown");
                return 1;
            }
            queryPointerInfo = delegate(uint id, out POINTER_INFO upMismatch) {
                upMismatch = new POINTER_INFO();
                upMismatch.pointerId = (uint)(id + 7);
                upMismatch.pointerType = PT_TOUCH;
                upMismatch.pointerFlags = POINTER_FLAG_UP;
                return true;
            };
            RecordPointerDown(true, PT_TOUCH, 93);
            WndProc(IntPtr.Zero, WM_POINTERUP, (IntPtr)93, IntPtr.Zero);
            if (lastUpInfoLine == null || !lastUpInfoLine.Contains("id=93") ||
                !lastUpInfoLine.Contains("result=unknown")) {
                Console.WriteLine("FAIL: UP id mismatch must record unknown");
                return 1;
            }

            // Test 18: UP fail-closed negative cases via actual WndProc
            ResetState();
            RecordPointerDown(true, PT_TOUCH, 100);
            queryPointerInfo = delegate(uint id, out POINTER_INFO zeroFlags) {
                zeroFlags = new POINTER_INFO();
                zeroFlags.pointerId = id;
                zeroFlags.pointerType = PT_TOUCH;
                zeroFlags.pointerFlags = POINTER_FLAG_NONE;
                return true;
            };
            WndProc(IntPtr.Zero, WM_POINTERUP, (IntPtr)100, IntPtr.Zero);
            if (lastUpInfoLine == null || !lastUpInfoLine.Contains("result=unknown") ||
                !lastUpInfoLine.Contains("missing-up")) {
                Console.WriteLine("FAIL: flags=0 UP must be unknown missing-up");
                return 1;
            }
            RecordPointerDown(true, PT_TOUCH, 101);
            queryPointerInfo = delegate(uint id, out POINTER_INFO captureChanged) {
                captureChanged = new POINTER_INFO();
                captureChanged.pointerId = id;
                captureChanged.pointerType = PT_TOUCH;
                captureChanged.pointerFlags = POINTER_FLAG_UP | POINTER_FLAG_CAPTURECHANGED;
                return true;
            };
            WndProc(IntPtr.Zero, WM_POINTERUP, (IntPtr)101, IntPtr.Zero);
            if (lastUpInfoLine == null || !lastUpInfoLine.Contains("result=unknown") ||
                !lastUpInfoLine.Contains("capturechanged")) {
                Console.WriteLine("FAIL: CAPTURECHANGED UP must be unknown");
                return 1;
            }
            RecordPointerDown(true, PT_TOUCH, 102);
            queryPointerInfo = delegate(uint id, out POINTER_INFO wrongType) {
                wrongType = new POINTER_INFO();
                wrongType.pointerId = id;
                wrongType.pointerType = PT_PEN;
                wrongType.pointerFlags = POINTER_FLAG_UP;
                return true;
            };
            WndProc(IntPtr.Zero, WM_POINTERUP, (IntPtr)102, IntPtr.Zero);
            if (lastUpInfoLine == null || !lastUpInfoLine.Contains("result=unknown") ||
                !lastUpInfoLine.Contains("type-mismatch")) {
                Console.WriteLine("FAIL: wrong-type UP must be unknown");
                return 1;
            }
            // Contradictory UP signals must stay unknown even with an active DOWN.
            RecordPointerDown(true, PT_TOUCH, 105);
            queryPointerInfo = delegate(uint id, out POINTER_INFO upIncontact) {
                upIncontact = new POINTER_INFO();
                upIncontact.pointerId = id;
                upIncontact.pointerType = PT_TOUCH;
                upIncontact.pointerFlags = POINTER_FLAG_UP | POINTER_FLAG_INCONTACT;
                return true;
            };
            WndProc(IntPtr.Zero, WM_POINTERUP, (IntPtr)105, IntPtr.Zero);
            if (lastUpInfoLine == null || !lastUpInfoLine.Contains("result=unknown") ||
                !lastUpInfoLine.Contains("up-with-incontact")) {
                Console.WriteLine("FAIL: UP with INCONTACT must be unknown");
                return 1;
            }
            RecordPointerDown(true, PT_TOUCH, 106);
            queryPointerInfo = delegate(uint id, out POINTER_INFO upDown) {
                upDown = new POINTER_INFO();
                upDown.pointerId = id;
                upDown.pointerType = PT_TOUCH;
                upDown.pointerFlags = POINTER_FLAG_UP | POINTER_FLAG_DOWN;
                return true;
            };
            WndProc(IntPtr.Zero, WM_POINTERUP, (IntPtr)106, IntPtr.Zero);
            if (lastUpInfoLine == null || !lastUpInfoLine.Contains("result=unknown") ||
                !lastUpInfoLine.Contains("up-with-down-or-update")) {
                Console.WriteLine("FAIL: UP with DOWN must be unknown");
                return 1;
            }
            RecordPointerDown(true, PT_TOUCH, 107);
            queryPointerInfo = delegate(uint id, out POINTER_INFO upUpdate) {
                upUpdate = new POINTER_INFO();
                upUpdate.pointerId = id;
                upUpdate.pointerType = PT_TOUCH;
                upUpdate.pointerFlags = POINTER_FLAG_UP | POINTER_FLAG_UPDATE;
                return true;
            };
            WndProc(IntPtr.Zero, WM_POINTERUP, (IntPtr)107, IntPtr.Zero);
            if (lastUpInfoLine == null || !lastUpInfoLine.Contains("result=unknown") ||
                !lastUpInfoLine.Contains("up-with-down-or-update")) {
                Console.WriteLine("FAIL: UP with UPDATE must be unknown");
                return 1;
            }
            RecordPointerDown(true, PT_TOUCH, 108);
            RecordPointerDown(true, PT_PEN, 108);
            queryPointerInfo = delegate(uint id, out POINTER_INFO bothSets) {
                bothSets = new POINTER_INFO();
                bothSets.pointerId = id;
                bothSets.pointerType = PT_TOUCH;
                bothSets.pointerFlags = POINTER_FLAG_UP;
                return true;
            };
            WndProc(IntPtr.Zero, WM_POINTERUP, (IntPtr)108, IntPtr.Zero);
            if (lastUpInfoLine == null || !lastUpInfoLine.Contains("result=unknown") ||
                !lastUpInfoLine.Contains("ambiguous-active-sets")) {
                Console.WriteLine("FAIL: UP in both active sets must be unknown");
                return 1;
            }
            queryPointerInfo = delegate(uint id, out POINTER_INFO noDown) {
                noDown = new POINTER_INFO();
                noDown.pointerId = id;
                noDown.pointerType = PT_TOUCH;
                noDown.pointerFlags = POINTER_FLAG_UP;
                return true;
            };
            WndProc(IntPtr.Zero, WM_POINTERUP, (IntPtr)103, IntPtr.Zero);
            if (lastUpInfoLine == null || !lastUpInfoLine.Contains("result=unknown") ||
                !lastUpInfoLine.Contains("no-active-down")) {
                Console.WriteLine("FAIL: UP without active DOWN must be unknown");
                return 1;
            }
            RecordPointerDown(true, PT_TOUCH, 104);
            queryPointerInfo = delegate(uint id, out POINTER_INFO idStaleCancel) {
                idStaleCancel = new POINTER_INFO();
                idStaleCancel.pointerId = (uint)(id + 999);
                idStaleCancel.pointerType = PT_TOUCH;
                idStaleCancel.pointerFlags = POINTER_FLAG_CANCELED;
                return true;
            };
            WndProc(IntPtr.Zero, WM_POINTERUPDATE, (IntPtr)104, IntPtr.Zero);
            if (!activeIds.Contains(104) || validMoveCount != 0) {
                Console.WriteLine("FAIL: mismatched stale UPDATE must not prune real active pointer");
                return 1;
            }
            // MOVE requires UPDATE: INCONTACT+DOWN without UPDATE is anomalous, not a MOVE.
            ResetState();
            RecordPointerDown(true, PT_TOUCH, 110);
            queryPointerInfo = delegate(uint id, out POINTER_INFO noUpdateFlag) {
                noUpdateFlag = new POINTER_INFO();
                noUpdateFlag.pointerId = id;
                noUpdateFlag.pointerType = PT_TOUCH;
                noUpdateFlag.pointerFlags = POINTER_FLAG_INCONTACT | POINTER_FLAG_DOWN;
                return true;
            };
            WndProc(IntPtr.Zero, WM_POINTERUPDATE, (IntPtr)110, IntPtr.Zero);
            if (validMoveCount != 0 || !activeIds.Contains(110)) {
                Console.WriteLine("FAIL: UPDATE without UPDATE flag must not count MOVE");
                return 1;
            }

            // Test 19: A visible window is not ready while another window owns input.
            IntPtr probeWindow = new IntPtr(1);
            IntPtr otherWindow = new IntPtr(2);
            if (!IsInputWindowReady(probeWindow, probeWindow, new IntPtr[] { probeWindow, probeWindow }) ||
                IsInputWindowReady(probeWindow, otherWindow, new IntPtr[] { probeWindow }) ||
                IsInputWindowReady(probeWindow, probeWindow, new IntPtr[] { probeWindow, otherWindow }) ||
                IsInputWindowReady(probeWindow, probeWindow, new IntPtr[0]) ||
                IsInputWindowReady(IntPtr.Zero, IntPtr.Zero, new IntPtr[] { IntPtr.Zero })) {
                Console.WriteLine("FAIL: input window readiness");
                return 1;
            }

            // Test 20: ProcessRawTouchReport down/move/up state machine
            ResetState();
            int expectHeader = IntPtr.Size == 8 ? 24 : 16;
            if (Marshal.SizeOf(typeof(RAWINPUTHEADER)) != expectHeader ||
                Marshal.OffsetOf(typeof(RAWINPUTHEADER), "dwType").ToInt32() != 0 ||
                Marshal.OffsetOf(typeof(RAWINPUTHEADER), "hDevice").ToInt32() != 8) {
                Console.WriteLine("FAIL: RAWINPUTHEADER layout");
                return 1;
            }
            IntPtr rawDev = new IntPtr(0xABCD);
            byte[] idle = new byte[] { 1, 0, 0, 0, 0, 0, 0, 0, 0, 0 };
            ProcessRawTouchReport(rawDev, idle, 0, 10, 100);
            if (rawTouchDowns != 0 || rawTouchMoves != 0 || rawTouchUps != 0 ||
                activeRawSlots.Count != 0) {
                Console.WriteLine("FAIL: idle empty raw report must be ignored");
                return 1;
            }
            byte[] down = new byte[] { 1, 7, 5, 128, 2, 30, 3, 0, 0, 1 };
            ProcessRawTouchReport(rawDev, down, 0, 10, 200);
            if (rawTouchDowns != 1 || rawTouchMoves != 0 || activeRawSlots.Count != 1) {
                Console.WriteLine("FAIL: raw tip down must record DOWN");
                return 1;
            }
            byte[] move = new byte[] { 1, 7, 5, 128, 2, 188, 2, 0, 0, 1 };
            ProcessRawTouchReport(rawDev, move, 0, 10, 300);
            if (rawTouchDowns != 1 || rawTouchMoves != 1 || activeRawSlots.Count != 1) {
                Console.WriteLine("FAIL: raw tip held must record MOVE");
                return 1;
            }
            byte[] up = new byte[] { 1, 6, 5, 128, 2, 28, 2, 0, 0, 1 };
            ProcessRawTouchReport(rawDev, up, 0, 10, 400);
            if (rawTouchDowns != 1 || rawTouchMoves != 1 || rawTouchUps != 1 ||
                activeRawSlots.Count != 0) {
                Console.WriteLine("FAIL: raw tip release must record UP");
                return 1;
            }
            ResetState();
            byte[] slot1 = new byte[] { 1, 7, 9, 10, 0, 20, 0, 0, 0, 1 };
            byte[] slot2 = new byte[] { 2, 7, 9, 30, 0, 40, 0, 0, 0, 1 };
            ProcessRawTouchReport(rawDev, slot1, 0, 10, 500);
            ProcessRawTouchReport(rawDev, slot2, 0, 10, 501);
            if (rawTouchDowns != 2 || activeRawSlots.Count != 2) {
                Console.WriteLine("FAIL: distinct raw slots must track independently");
                return 1;
            }
            byte[] badLen = new byte[] { 1, 7, 9, 10, 0, 20, 0, 0, 0 };
            ProcessRawTouchReport(rawDev, badLen, 0, 9, 502);
            byte[] penRid = new byte[] { 11, 7, 9, 10, 0, 20, 0, 0, 0, 1 };
            ProcessRawTouchReport(rawDev, penRid, 0, 10, 503);
            if (rawTouchDowns != 2 || rawTouchMoves != 0 || rawTouchUps != 0 ||
                activeRawSlots.Count != 2) {
                Console.WriteLine("FAIL: malformed raw report must be ignored");
                return 1;
            }

            Console.WriteLine("SELFCHECK OK");
            return 0;
        }

        int seconds = 30;
        int screenIndex = -2;
        string logSuffix = "probe";

        if (args.Length > 0) int.TryParse(args[0], out seconds);
        if (args.Length > 1) int.TryParse(args[1], out screenIndex);
        if (args.Length > 2 && args[2] != "--edge-capture") logSuffix = args[2];
        for (int ai = 0; ai < args.Length; ai++) {
            if (args[ai] == "--edge-capture") edgeCaptureMode = true;
        }

        string logFile = string.Format("touch-events-{0}.log", logSuffix);
        logWriter = new StreamWriter(new FileStream(logFile, FileMode.Create, FileAccess.Write, FileShare.ReadWrite));
        Log(string.Format("MultiTouchProbe started: duration={0}s screenIndex={1} log={2}", seconds, screenIndex, logFile));

        int x = 0, y = 0, w = 1920, h = 1080;
        if (screenIndex == -2) {
            x = GetSystemMetrics(76); // SM_XVIRTUALSCREEN
            y = GetSystemMetrics(77); // SM_YVIRTUALSCREEN
            w = GetSystemMetrics(78); // SM_CXVIRTUALSCREEN
            h = GetSystemMetrics(79); // SM_CYVIRTUALSCREEN
        } else {
            w = GetSystemMetrics(0); // SM_CXSCREEN
            h = GetSystemMetrics(1); // SM_CYSCREEN
        }

        Log(string.Format("Target desktop rect: x={0} y={1} w={2} h={3}", x, y, w, h));

        wndProcDelegate = new WndProcDelegate(WndProc);
        IntPtr hInst = GetModuleHandle(null);

        WNDCLASS wc = new WNDCLASS();
        wc.style = 0;
        wc.lpfnWndProc = wndProcDelegate;
        wc.cbClsExtra = 0;
        wc.cbWndExtra = 0;
        wc.hInstance = hInst;
        wc.hIcon = IntPtr.Zero;
        wc.hCursor = IntPtr.Zero;
        wc.hbrBackground = edgeCaptureMode ? GetStockObject(4) : IntPtr.Zero;
        wc.lpszMenuName = null;
        wc.lpszClassName = "MultiTouchProbeWindow";

        RegisterClass(ref wc);

        IntPtr hwnd;
        if (edgeCaptureMode) {
            hwnd = CreateWindowEx(
                WS_EX_TOPMOST,
                "MultiTouchProbeWindow",
                "MultiTouchProbe",
                WS_POPUP | WS_VISIBLE,
                x, y, w, h,
                IntPtr.Zero, IntPtr.Zero, hInst, IntPtr.Zero
            );
        } else {
            hwnd = CreateWindowEx(
                WS_EX_TOPMOST | WS_EX_LAYERED | WS_EX_TOOLWINDOW,
                "MultiTouchProbeWindow",
                "MultiTouchProbe",
                WS_POPUP | WS_VISIBLE,
                x, y, w, h,
                IntPtr.Zero, IntPtr.Zero, hInst, IntPtr.Zero
            );
        }

        if (hwnd == IntPtr.Zero) {
            Log("Failed to create probe window!");
            return 1;
        }

        if (edgeCaptureMode) {
            DisableEdgeGesturesForWindow(hwnd);
            RegisterRawDigitizer(hwnd);
        } else {
            SetLayeredWindowAttributes(hwnd, 0, 1, LWA_ALPHA);
        }
        RegisterTouchWindow(hwnd, 1);
        ShowWindow(hwnd, 1);
        UpdateWindow(hwnd);

        if (!PrepareInputWindow(hwnd, x, y, w, h)) {
            DestroyWindow(hwnd);
            return 1;
        }

        Log(string.Format("Probe window created hwnd={0}, listening for touch events...", hwnd));

        System.Threading.Timer timer = new System.Threading.Timer((state) => {
            Log(string.Format("Timer expired ({0}s), exiting probe loop...", seconds));
            PostMessage(hwnd, WM_CLOSE, IntPtr.Zero, IntPtr.Zero);
        }, null, seconds * 1000, Timeout.Infinite);

        MSG msg;
        while (GetMessage(out msg, IntPtr.Zero, 0, 0)) {
            TranslateMessage(ref msg);
            DispatchMessage(ref msg);
        }
        GC.KeepAlive(timer);
        timer.Dispose();

        DestroyWindow(hwnd);

        string summary = string.Format(
            "SUMMARY downs={0} maxConcurrent={1} distinctIds={2} penDowns={3} penMaxConcurrent={4} penDistinctIds={5} touchPenConcurrent={6} confirmedMaxConcurrent={7} confirmedTouchPenConcurrent={8}",
            totalDowns, maxConcurrent, distinctIds.Count, penDowns, maxPenConcurrent,
            distinctPenIds.Count, touchPenConcurrent, confirmedMaxConcurrent, confirmedTouchPenConcurrent);
        Log(summary);
        Console.WriteLine(summary);
        if (edgeCaptureMode) {
            string rawSummary = string.Format("RAW-SUMMARY rawDowns={0} rawMoves={1} rawUps={2}",
                rawTouchDowns, rawTouchMoves, rawTouchUps);
            Log(rawSummary);
            Console.WriteLine(rawSummary);
        }

        if (logWriter != null) {
            logWriter.Flush();
            logWriter.Close();
        }

        return 0;
    }
}
