# Offline only: fixture rows and native declaration compilation, without calling User32.
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
. "$PSScriptRoot/PointerRoute.ps1"

function Assert-Mapping([string] $Case, [bool] $Expected, [object[]] $Routes) {
    $actual = @(Test-MiraxPointerMapping -Routes $Routes -Screen '\\.\DISPLAY2' -Left -1920 -Top -240 -Width 1920 -Height 1080)
    if ($actual.Count -ne 1 -or $actual[0] -isnot [bool] -or $actual[0] -ne $Expected) {
        throw "Pointer mapping fixture '$Case': expected $Expected; got [$($actual -join ', ')]."
    }
}

$touch = [pscustomobject] @{
    Kind = 'Touch'; DeviceSha256 = 'a' * 64; Gdi = '\\.\DISPLAY2'; IsPrimary = $false
    Left = -1920; Top = -240; Width = 1920; Height = 1080
    MaxContacts = 10; DisplayWidth = 1920; DisplayHeight = 1080
}
$pen = $touch.PSObject.Copy()
$pen.Kind = 'Pen'
$pen.DeviceSha256 = 'b' * 64
$pen.MaxContacts = 1
$secondTouch = $touch.PSObject.Copy()
$secondTouch.DeviceSha256 = 'c' * 64

Assert-Mapping 'mixed touch and pen at a negative origin' $true @($touch, $pen)
Assert-Mapping 'multiple touch TLCs' $true @($touch, $secondTouch, $pen)
Assert-Mapping 'empty' $false @()
Assert-Mapping 'touch only' $false @($touch, $secondTouch)
Assert-Mapping 'pen only' $false @($pen)
Assert-Mapping 'duplicate touch TLC' $false @($touch, $pen, $touch)

foreach ($invalid in ([ordered] @{
    IsPrimary = $true; Gdi = '\\.\DISPLAY3'; Left = 0; Top = 0; Width = 1919; Height = 1079
    MaxContacts = 0; DisplayWidth = -1; DisplayHeight = 0; Kind = 'TouchPad'; DeviceSha256 = ''
}).GetEnumerator()) {
    $changed = $secondTouch.PSObject.Copy()
    $changed.($invalid.Key) = $invalid.Value
    Assert-Mapping "invalid $($invalid.Key) on an additional TLC" $false @($touch, $pen, $changed)
}

$changed = $secondTouch.PSObject.Copy()
$changed.DisplayWidth = 1919
Assert-Mapping 'positive mapped extent differs from assigned extent' $false @($touch, $pen, $changed)

$changed = $pen.PSObject.Copy()
$changed.DeviceSha256 = $touch.DeviceSha256.ToUpperInvariant()
Assert-Mapping 'duplicate handle across kinds' $false @($touch, $changed)
$changed = $pen.PSObject.Copy()
$changed.PSObject.Properties.Remove('IsPrimary')
Assert-Mapping 'missing primary flag' $false @($touch, $changed)
Write-Host 'PASS: offline pointer mapping fixtures'

Get-Command Get-MiraxPointerRoutes -CommandType Function -ErrorAction Stop | Out-Null
Initialize-MiraxPointerRoute
$pointer = [MiraxPointerRouteNative].GetNestedType('PointerDeviceInfo', [Reflection.BindingFlags]::NonPublic)
$monitor = [MiraxPointerRouteNative].GetNestedType('MonitorInfoEx', [Reflection.BindingFlags]::NonPublic)
$pointerSize, $deviceOffset, $monitorOffset, $productOffset = if ([IntPtr]::Size -eq 8) { 1080, 8, 24, 38 } else { 1064, 4, 12, 22 }
if ([Runtime.InteropServices.Marshal]::SizeOf([type] $pointer) -ne $pointerSize -or
    [Runtime.InteropServices.Marshal]::OffsetOf($pointer, 'Device').ToInt32() -ne $deviceOffset -or
    [Runtime.InteropServices.Marshal]::OffsetOf($pointer, 'Monitor').ToInt32() -ne $monitorOffset -or
    [Runtime.InteropServices.Marshal]::OffsetOf($pointer, 'ProductBuffer').ToInt32() -ne $productOffset -or
    [Runtime.InteropServices.Marshal]::SizeOf([type] $monitor) -ne 104 -or
    [Runtime.InteropServices.Marshal]::OffsetOf($monitor, 'Gdi').ToInt32() -ne 40) {
    throw 'Unexpected POINTER_DEVICE_INFO or MONITORINFOEXW layout.'
}
Write-Host 'PASS: native declarations compiled with expected layout; no native calls'
