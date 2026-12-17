function Initialize-MiraxPointerRoute {
    if ('MiraxPointerRouteNative' -as [type]) { return }
    Add-Type -ErrorAction Stop -TypeDefinition @'
using System;
using System.Collections.Generic;
using System.Runtime.InteropServices;
using System.Security.Cryptography;

public static class MiraxPointerRouteNative {
    const uint MaxPointerDevices = 256;
    const uint MonitorInfoPrimary = 1;
    static readonly IntPtr PerMonitorV2 = new IntPtr(-4);

    enum PointerDeviceType : uint { IntegratedPen = 1, ExternalPen = 2, Touch = 3, TouchPad = 4 }

    // Preserve the WCHAR[520] slot without marshaling it as a product name.
    [StructLayout(LayoutKind.Sequential, Size = 520 * sizeof(ushort))]
    struct ReservedProduct {
        public ushort Alignment;
    }

    [StructLayout(LayoutKind.Sequential)]
    struct PointerDeviceInfo {
        public uint DisplayOrientation;
        public IntPtr Device;
        public PointerDeviceType Type;
        public IntPtr Monitor;
        public uint StartingCursorId;
        public ushort MaxActiveContacts;
        public ReservedProduct ProductBuffer;
    }

    [StructLayout(LayoutKind.Sequential)]
    struct Rect {
        public int Left, Top, Right, Bottom;
        public int Width => checked(Right - Left);
        public int Height => checked(Bottom - Top);
    }

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    struct MonitorInfoEx {
        public uint Size;
        public Rect Monitor, Work;
        public uint Flags;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 32)] public string Gdi;
    }

    public sealed class Route {
        public string Kind, DeviceSha256, Gdi;
        public bool IsPrimary;
        public int Left, Top, Width, Height, MaxContacts, DisplayWidth, DisplayHeight;
    }

    [DllImport("user32.dll", ExactSpelling = true, SetLastError = true)]
    static extern bool GetPointerDevices(ref uint count, [Out] PointerDeviceInfo[] devices);
    [DllImport("user32.dll", ExactSpelling = true, SetLastError = true)]
    static extern bool GetPointerDeviceRects(IntPtr device, out Rect deviceRect, out Rect displayRect);
    [DllImport("user32.dll", ExactSpelling = true, SetLastError = true)]
    static extern bool GetMonitorInfoW(IntPtr monitor, ref MonitorInfoEx info);
    [DllImport("user32.dll", ExactSpelling = true, SetLastError = true)]
    static extern IntPtr SetThreadDpiAwarenessContext(IntPtr context);
    [DllImport("user32.dll", ExactSpelling = true)]
    static extern IntPtr GetThreadDpiAwarenessContext();
    [DllImport("user32.dll", ExactSpelling = true)]
    static extern bool AreDpiAwarenessContextsEqual(IntPtr first, IntPtr second);

    static InvalidOperationException NativeFailure(string operation) =>
        new InvalidOperationException(operation + " failed (Win32 error " + Marshal.GetLastWin32Error() + ").");

    static bool HasThreadDpi(IntPtr expected) {
        IntPtr actual = GetThreadDpiAwarenessContext();
        return actual != IntPtr.Zero && AreDpiAwarenessContextsEqual(actual, expected);
    }

    public static Route[] Read() {
        IntPtr previous = SetThreadDpiAwarenessContext(PerMonitorV2);
        if (previous == IntPtr.Zero) throw NativeFailure("SetThreadDpiAwarenessContext (PMv2)");
        try {
            if (!HasThreadDpi(PerMonitorV2)) throw new InvalidOperationException("Thread PMv2 context not confirmed.");
            return ReadCurrent();
        } finally {
            if (SetThreadDpiAwarenessContext(previous) == IntPtr.Zero)
                throw NativeFailure("SetThreadDpiAwarenessContext (restore)");
            if (!HasThreadDpi(previous)) throw new InvalidOperationException("Thread DPI context restoration not confirmed.");
        }
    }

    static Route[] ReadCurrent() {
        uint count = 0;
        if (!GetPointerDevices(ref count, null)) throw NativeFailure("GetPointerDevices (count)");
        if (count == 0) return Array.Empty<Route>();
        if (count > MaxPointerDevices) throw new InvalidOperationException("Pointer device count exceeds the observation bound.");
        var devices = new PointerDeviceInfo[(int)count];
        if (!GetPointerDevices(ref count, devices)) throw NativeFailure("GetPointerDevices (inventory)");
        if (count != (uint)devices.Length) throw new InvalidOperationException("Pointer device count changed during observation.");

        var routes = new List<Route>(devices.Length);
        foreach (var device in devices) {
            if (device.Device == IntPtr.Zero) throw new InvalidOperationException("Pointer device handle is missing.");
            string kind;
            switch (device.Type) {
                case PointerDeviceType.IntegratedPen:
                case PointerDeviceType.ExternalPen: kind = "Pen"; break;
                case PointerDeviceType.Touch: kind = "Touch"; break;
                case PointerDeviceType.TouchPad: continue;
                default: throw new InvalidOperationException("Unrecognized pointer device type.");
            }
            if (device.Monitor == IntPtr.Zero) throw new InvalidOperationException("Pointer device has no mapped monitor handle.");
            var monitor = new MonitorInfoEx { Size = (uint)Marshal.SizeOf<MonitorInfoEx>() };
            if (!GetMonitorInfoW(device.Monitor, ref monitor)) throw NativeFailure("GetMonitorInfoW");
            if (String.IsNullOrWhiteSpace(monitor.Gdi)) throw new InvalidOperationException("Mapped monitor GDI name is missing.");
            if (!GetPointerDeviceRects(device.Device, out _, out Rect display)) throw NativeFailure("GetPointerDeviceRects");

            routes.Add(new Route {
                Kind = kind,
                DeviceSha256 = Convert.ToHexString(SHA256.HashData(BitConverter.GetBytes(device.Device.ToInt64()))).ToLowerInvariant(),
                Gdi = monitor.Gdi,
                IsPrimary = (monitor.Flags & MonitorInfoPrimary) != 0,
                Left = monitor.Monitor.Left,
                Top = monitor.Monitor.Top,
                Width = monitor.Monitor.Width,
                Height = monitor.Monitor.Height,
                MaxContacts = device.MaxActiveContacts,
                // displayRect gives the mapped resolution, not a virtual-desktop origin.
                DisplayWidth = display.Width,
                DisplayHeight = display.Height
            });
        }
        return routes.ToArray();
    }
}
'@
}

# DeviceSha256 hashes the handle's little-endian Int64 bytes; it is not a persistent device ID.
function Get-MiraxPointerRoutes {
    [CmdletBinding()]
    param()

    $ErrorActionPreference = 'Stop'
    if (-not $IsWindows) { throw 'Pointer mapping inventory requires Windows.' }
    Initialize-MiraxPointerRoute
    foreach ($route in [MiraxPointerRouteNative]::Read()) {
        [pscustomobject] @{
            Kind = $route.Kind; DeviceSha256 = $route.DeviceSha256; Gdi = $route.Gdi; IsPrimary = $route.IsPrimary
            Left = $route.Left; Top = $route.Top; Width = $route.Width; Height = $route.Height
            MaxContacts = $route.MaxContacts; DisplayWidth = $route.DisplayWidth; DisplayHeight = $route.DisplayHeight
        }
    }
}

# Mapping evidence only. Topology, device ownership and permission require independent checks.
function Test-MiraxPointerMapping {
    param([object[]] $Routes, [string] $Screen, [int] $Left, [int] $Top, [int] $Width, [int] $Height)

    if ($null -eq $Routes -or $Routes.Count -lt 2 -or [string]::IsNullOrWhiteSpace($Screen) -or
        $Width -le 0 -or $Height -le 0) { return $false }
    $handles = [Collections.Generic.HashSet[string]]::new([StringComparer]::OrdinalIgnoreCase)
    $hasTouch = $hasPen = $false
    foreach ($route in $Routes) {
        if ($null -eq $route) { return $false }
        $properties = $route.PSObject.Properties
        foreach ($name in 'Kind', 'DeviceSha256', 'Gdi', 'IsPrimary') {
            if ($null -eq $properties[$name]) { return $false }
        }
        foreach ($name in 'Left', 'Top', 'Width', 'Height', 'MaxContacts', 'DisplayWidth', 'DisplayHeight') {
            $property = $properties[$name]
            if ($null -eq $property -or ($property.Value -isnot [int] -and $property.Value -isnot [long])) { return $false }
        }
        if ($route.Kind -isnot [string] -or $route.Kind -cnotin 'Touch', 'Pen' -or
            $route.IsPrimary -isnot [bool] -or $route.IsPrimary -or
            $route.Gdi -isnot [string] -or -not [string]::Equals($route.Gdi, $Screen, [StringComparison]::OrdinalIgnoreCase) -or
            $route.Left -ne $Left -or $route.Top -ne $Top -or $route.Width -ne $Width -or $route.Height -ne $Height -or
            $route.MaxContacts -le 0 -or $route.DisplayWidth -ne $Width -or $route.DisplayHeight -ne $Height -or
            $route.DeviceSha256 -isnot [string] -or $route.DeviceSha256 -cnotmatch '\A[0-9a-fA-F]{64}\z' -or
            -not $handles.Add($route.DeviceSha256)) { return $false }
        $hasTouch = $hasTouch -or $route.Kind -ceq 'Touch'
        $hasPen = $hasPen -or $route.Kind -ceq 'Pen'
    }
    return ($hasTouch -and $hasPen)
}
