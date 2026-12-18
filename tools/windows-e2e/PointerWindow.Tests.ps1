# Offline only: compile the pinned probe and substitute all window observations.
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
. "$PSScriptRoot/PointerWindow.ps1"

Import-MiraxPointerWindowTypes
Import-MiraxPointerWindowTypes
if (!('MiraxPointerContact' -as [type]) -or [MultiTouchProbe].Assembly -ne [MiraxPointerContact].Assembly) {
    throw 'Expected the verified preview and contact observer to share one probe assembly.'
}
try {
    Import-MiraxPointerWindowTypes -ProbeBytes ([byte[]] @(1, 2, 3))
    throw 'The already-loaded probe accepted different source bytes.'
} catch {
    if ($_.Exception.Message -notlike 'Pinned MultiTouchProbe SHA-256 mismatch*') { throw }
}
Write-Host 'PASS: pinned probe and native declarations compile; changed bytes rejected after load'

# The public attachment boundary must reject a raw HWND, including ordinary top-level forms.
$constructors = [MiraxPointerContact].GetConstructors()
if ($constructors.Count -ne 1 -or $constructors[0].GetParameters()[0].ParameterType.Name -cne 'MiraxPreviewForm') {
    throw 'Contacts are not restricted to the owned preview form.'
}

$script:own = [IntPtr] 101
$script:other = [IntPtr] 202
$script:samples = [Collections.Generic.List[string]]::new()
$script:miss = ''
$script:loseForeground = $false
$script:reads = 0
$rect = [MiraxPointerWindowNative+Rect]::new()
$rect.Left = -1500
$rect.Top = -600
$rect.Right = -500
$rect.Bottom = 200
$script:window = [MiraxPointerWindowNative+Observation]::new()
$script:window.OwnerId = $PID
$script:window.Root = $script:window.Foreground = $script:own
$script:window.Client = $script:window.Monitor = $rect

function Read-MiraxPointerWindow([IntPtr] $Handle) {
    if ($Handle -ne $script:own) { throw 'Unexpected HWND in the metadata query.' }
    $script:reads++
    if ($script:loseForeground -and $script:reads -eq 2) { $script:window.Foreground = $script:other }
    return $script:window
}

function Get-MiraxPointerWindowHit([IntPtr] $Handle, [int] $X, [int] $Y, [int] $ClientX, [int] $ClientY) {
    if ($Handle -ne $script:own -or $X - $ClientX -ne -1500 -or $Y - $ClientY -ne -600) {
        throw 'Hit test lost the signed desktop origin.'
    }
    $point = "$X,$Y"
    $script:samples.Add($point)
    if ($point -ceq $script:miss) { return $script:other }
    return $script:own
}

function Assert-Window([string] $Case, [bool] $Expected, [IntPtr] $Handle = $script:own) {
    $script:samples.Clear()
    $script:reads = 0
    $result = @(Test-MiraxPointerWindow -Handle $Handle -Left -1500 -Top -600 -Width 1000 -Height 800)
    if ($result.Count -ne 1 -or $result[0] -isnot [bool] -or $result[0] -ne $Expected) {
        throw "Pointer window fixture '$Case': expected $Expected; got [$($result -join ', ')]."
    }
}

Assert-Window 'matching window at a negative origin' $true
$expected = foreach ($x in -1280, -1250, -1220, -780, -750, -720) {
    foreach ($y in -224, -200, -176) { "$x,$y" }
}
if ($script:reads -ne 2 -or ($script:samples -join ';') -cne ($expected -join ';')) {
    throw 'Expected both pinned 3-by-3 hit regions, bracketed by window observations.'
}
Assert-Window 'null handle' $false ([IntPtr]::Zero)
foreach ($invalid in ([ordered] @{
    OwnerId = [uint32] ($PID + 1); Root = $script:other; Foreground = $script:other; Primary = $true
}).GetEnumerator()) {
    $old = $script:window.($invalid.Key)
    $script:window.($invalid.Key) = $invalid.Value
    Assert-Window "invalid $($invalid.Key)" $false
    if ($script:samples.Count -ne 0) { throw 'Sampled an unconfirmed window.' }
    $script:window.($invalid.Key) = $old
}
foreach ($field in 'Client', 'Monitor') {
    $wrong = $rect
    $wrong.Left++
    $script:window.$field = $wrong
    Assert-Window "incorrect $field rectangle" $false
    $script:window.$field = $rect
}
foreach ($script:miss in '-1250,-200', '-720,-176') {
    Assert-Window "child or overlay at $script:miss" $false
}
$script:miss = ''
$script:loseForeground = $true
Assert-Window 'foreground changed after hits' $false
if ($script:samples.Count -ne 18) { throw 'The focus-loss fixture did not reach the second observation.' }
Write-Host 'PASS: offline HWND ownership, foreground, signed bounds and both hit regions; no native calls'

$script:loseForeground = $false
function Check-Reason([string] $Reason) {
    $script:reads = 0
    $facts = @{}
    $ready = Test-MiraxPointerWindow $script:own -1500 -600 1000 800 -Facts $facts
    if ($facts.Reason -cne $Reason -or $ready -ne ($Reason -ceq 'ready')) { throw "Unexpected readiness reason: $Reason" }
}
$script:window.Foreground = $script:other
Check-Reason 'foreground'
$script:window.Primary = $true
Check-Reason 'placement'
$script:window.Primary = $false
$script:window.Foreground = $script:own
$script:miss = '-1250,-200'
Check-Reason 'hit'
$script:miss = ''
Check-Reason 'ready'
$script:loseForeground = $true
Check-Reason 'changed-foreground'
$script:loseForeground = $false
& {
    function Read-MiraxPointerWindow([IntPtr] $Handle) {
        $script:reads++
        if ($script:reads -eq 1) { return $script:window }
        if ($moved) {
            $script:window.Primary = $true
            return $script:window
        }
    }
    $script:window.Foreground = $script:own
    $moved = $false
    Check-Reason 'changed-native'
    $moved = $true
    Check-Reason 'changed-placement'
    $script:window.Primary = $false
}
Write-Host 'PASS: readiness failure categories distinguish movement, focus loss and obstructed regions'

# Activation is not readiness and is allowed only once, after all placement and route checks.
$script:loseForeground = $false
$script:window.Foreground = $script:other
$script:events = [Collections.Generic.List[string]]::new()
$script:drift = $false
function Try-Focus([bool] $First) {
    $script:events.Clear()
    $script:samples.Clear()
    $facts = @{}
    $ready = Test-MiraxPointerWindow $script:own -1500 -600 1000 800 -Facts $facts -Pane $script:other -First:$First `
        -CheckPane { $script:events.Add('pane'); if ($script:drift) { $script:window.Primary=$true } } `
        -CheckOutput { $script:events.Add('qdc') } `
        -Activate { $script:events.Add('activate'); $true }
    if ($ready -ne ($facts.Reason -eq 'ready')) { throw 'Readback required' }
    if ($script:events.Contains('activate') -and ($ready -or $facts.Reason -cne 'pending')) {
        throw 'An accepted request must return to the STA without a tick'
    }
    $script:events -join ','
}
if ((Try-Focus $false) -or (Try-Focus $true) -cne 'pane,qdc,activate' -or $script:samples.Count -ne 18) {
    throw 'Single guarded handoff failed'
}
$facts = @{}
if (Test-MiraxPointerWindow $script:own -1500 -600 1000 800 -Facts $facts -Readback -CheckOutput {}) {
    throw 'Foreground transfer unconfirmed'
}
$script:window.Foreground = $script:own
if (!(Test-MiraxPointerWindow $script:own -1500 -600 1000 800 -Facts $facts -Readback `
    -CheckOutput { $script:events.Add('qdc') }) -or $script:samples.Count -ne 36 -or
    ($script:events -join ',') -cne 'pane,qdc,activate,qdc') { throw 'Expected fresh topology and 18 own hits after handoff' }
if (Test-MiraxPointerWindow $script:own -1500 -600 1000 800 -Readback -CheckOutput { throw 'Moved' }) {
    throw 'Readback ignored the changed output'
}
if ((Try-Focus $true) -cne 'qdc') { throw 'First sample must check the output without requesting focus again' }
$facts = @{}
if ((Test-MiraxPointerWindow $script:own -1500 -600 1000 800 -First -Facts $facts `
    -CheckOutput { throw 'Changed output' }) -or $facts.Reason -cne 'topology') {
    throw 'First sample already in foreground accepted a changed output'
}
$script:window.Foreground = [IntPtr]303
if (Try-Focus $true) { throw 'Wrong foreground' }
$script:window.Foreground = $script:other
$script:miss = '-1250,-200'
if ((Try-Focus $true) -match 'activate') { throw 'Activated through obstruction' }
$script:miss = ''
$script:drift = $true
if ((Try-Focus $true) -match 'activate') { throw 'Activated after movement' }
$script:window.Primary=$false
$script:drift = $false
$facts = @{}
if ((Test-MiraxPointerWindow $script:own -1500 -600 1000 800 -Facts $facts -Pane $script:other -First -CheckPane {} -CheckOutput {} -Activate { $false }) -or
    $facts.Reason -cne 'denied') { throw 'Activation denial must close without another request' }
Write-Host 'PASS: first-sample handoff, owned pane only, recheck before and after, no forced fallback'
