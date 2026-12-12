# Fixture-only checks. No host action, device transport, file capture or networking.
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot/Retained.ps1"
$now = [DateTimeOffset]::UtcNow
$peer = '192.0.2.5'
$origin = '192.0.2.1'
$row = [pscustomobject]@{LocalAddress=$origin;LocalPort=7236;RemoteAddress=$peer;RemotePort=46000;OwningProcess=999;State='Established';CreationTimeUtc=$now.AddSeconds(-1).ToString('o')}
$sample = [pscustomobject]@{Connections=@($row);Peer=$peer;FinishedUtc=$now.ToString('o')}
$before = $now.AddSeconds(-3)
$baseline = Confirm-ProjectionFlow $sample $origin $before
if ($baseline.RemotePort -ne 46000) { throw 'Positive control' }
function Assert-Rejected([scriptblock] $Case, [string]$Reason = 'RTSP') {
    try { & $Case } catch { if ($_.Exception.Message -like "${Reason}:*") { return }; throw }
    throw 'Unsafe acceptance'
}
Assert-Rejected { Confirm-ProjectionFlow $sample '192.0.2.2' $before }
Assert-Rejected { Confirm-ProjectionFlow $sample $origin $now }
$sample.Connections = @($row,$row)
Assert-Rejected { Confirm-ProjectionFlow $sample $origin $before }
$sample.Connections = @($row.PSObject.Copy())
$sample.Connections[0].RemotePort++
Assert-Rejected { Confirm-ProjectionFlow $sample $origin $before $baseline }
$sample.Connections[0].RemotePort--
$sample.Connections[0].CreationTimeUtc=$now.ToString('o')
Assert-Rejected { Confirm-ProjectionFlow $sample $origin $before $baseline }
$sample.Connections[0].State='CloseWait'
Assert-Rejected { Confirm-ProjectionFlow $sample $origin $before }
'7/7 flow controls'

$nonce = '2c59320e60b94716921deaa57e256fc6'
if ((Get-MiraxMarker $nonce 3) -cne 'b0a93d84f0670a0f' -or (Get-MiraxMarker $nonce 10) -cne 'af11ce219d2433c7') {
    throw 'Pattern identity does not match the SHA-256 vectors.'
}
$phone = @('b0a93d84f0670a0f','af11ce219d2433c7')
if ((Test-MiraxProgress $nonce @(3,10) $phone) -ne $true) { throw 'Expected two advancing marks' }
if ((Test-MiraxProgress $nonce @(3,10) @($phone[0],$phone[0])) -ne $false) { throw 'Frozen picture' }
if ($null -ne (Test-MiraxProgress $nonce @(3,10) @($phone[1],$null))) { throw 'One capture is insufficient' }
if ($null -ne (Test-MiraxProgress ('0' * 32) @(3,10) $phone)) { throw 'Foreign nonce' }
if ($null -ne (Test-MiraxProgress $nonce @(1,2) $phone)) { throw 'Missing source marker' }
'6/6 marker controls'

if ((Get-MiraxLandscape ' init=800x1280 240dpi cur=1280x800' 'free') -ne 'lock 1' -or
    (Get-MiraxLandscape ' init=2176x1812 480dpi cur=2176x1812' 'lock 0') -ne 'lock 0' -or
    (Get-MiraxLandscape ' init=800x1280 240dpi cur=1280x800' 'lock 3') -ne 'lock 3') { throw 'Landscape axis mismatch' }
Assert-Rejected { Get-MiraxLandscape ' init=800x1280 240dpi' 'wrong' } Rotation
Assert-Rejected { Get-MiraxLandscape ' init=800x1280 240dpi init=720x400 160dpi' 'free' } Rotation
'5/5 rotation controls'
$fold = "Display: mDisplayId=1 (organized)`n init=904x2316 420dpi cur=904x2316`n mCurrentFocus=null`nDisplay: mDisplayId=0 (organized)`n init=1812x2176 420dpi cur=1812x2176`n mCurrentFocus=Window{test u0 me.trinitrix.mirax/.MainActivity}"
if ((Get-MiraxLandscape $fold 'lock 0') -ne 'lock 1') { throw 'Do not bind the inactive cover display' }
Assert-Rejected { Get-MiraxLandscape ($fold.Replace('mCurrentFocus=null','mCurrentFocus=Window{other}')) 'lock 0' } Rotation
'2/2 foldable display controls'
