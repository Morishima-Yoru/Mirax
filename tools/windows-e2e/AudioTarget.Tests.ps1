# Offline only: compile the QDC declaration without running the topology or UI script.
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest

function Assert-Fixture($Condition, [string] $Message) {
    if (-not $Condition) { throw $Message }
}

$tokens = $parseErrors = $null
$ast = [System.Management.Automation.Language.Parser]::ParseFile(
    "$PSScriptRoot/Show-WindowsPattern.ps1", [ref] $tokens, [ref] $parseErrors)
Assert-Fixture ($parseErrors.Count -eq 0) 'Show-WindowsPattern.ps1 must parse.'
$native = @($ast.FindAll({
    param($node)
    $node -is [System.Management.Automation.Language.StringConstantExpressionAst] -and
        $node.Value.Contains('public static class QdcApi', [StringComparison]::Ordinal)
}, $true))
Assert-Fixture ($native.Count -eq 1) 'Expected one QDC native declaration.'
Add-Type -TypeDefinition $native[0].Value
Assert-Fixture ($null -ne ('QdcTargetName' -as [type])) 'Missing QDC target device info packet.'
Assert-Fixture ([Runtime.InteropServices.Marshal]::SizeOf([type] [QdcTargetName]) -eq 420) 'Invalid QDC target packet size.'
Assert-Fixture ([Runtime.InteropServices.Marshal]::OffsetOf([QdcTargetName], 'monitorDevicePath').ToInt32() -eq 164) 'Invalid QDC monitor path offset.'
Write-Host 'PASS: Show-WindowsPattern parses and QDC target packet compiles with the expected layout; no native calls'

# A reused reader must reject cached WinForms bounds after a source move or replacement.
Assert-Fixture ($ast.ParamBlock.Parameters.Name.VariablePath.UserPath -ccontains 'ReadTopology') 'No reusable topology query.'
Assert-Fixture ([Runtime.InteropServices.Marshal]::SizeOf([type][QdcModeBuf]) -eq 64) 'Invalid QDC mode stride.'
Assert-Fixture ([Runtime.InteropServices.Marshal]::OffsetOf([QdcModeBuf], 'x').ToInt32() -eq 28) 'Invalid QDC source position.'
$source = [QdcSourceInfo]@{id=9;adapterId=[QdcLuid]@{LowPart=80;HighPart=1}}
$mode = [QdcModeBuf]@{type=1;id=9;adapterId=$source.adapterId;width=1280;height=720;x=-1280;y=-30}
Assert-Fixture ($mode.Matches($source,-1280,-30,1280,720)) 'Signed source bounds were lost.'
Assert-Fixture (!$mode.Matches($source,-1280,0,1280,720)) 'Stale geometry accepted.'
$source.id = 10
Assert-Fixture (!$mode.Matches($source,-1280,-30,1280,720)) 'Changed source accepted.'
$source.id = 9
$mode.type = 2
Assert-Fixture (!$mode.Matches($source,-1280,-30,1280,720)) 'Target mode accepted as source.'
Write-Host 'PASS: fresh QDC source identity and signed geometry controls'

function Get-PnpDevice {
    [CmdletBinding()]
    param([string] $Class, [switch] $PresentOnly, [string] $Status)
    Assert-Fixture ($PresentOnly -and $Status -ceq 'OK') 'PnP queries must be scoped to present OK instances.'
    # Deliberately return stale and failed rows too to exercise the resolver guard.
    $script:devices | Where-Object { $_.Class -ceq $Class }
}

function Get-PnpDeviceProperty {
    [CmdletBinding()]
    param([string] $InstanceId, [string] $KeyName)
    $device = $script:properties[$InstanceId]
    if ($null -ne $device -and $device.ContainsKey($KeyName)) {
        [pscustomobject] @{ InstanceId = $InstanceId; KeyName = $KeyName; Data = $device[$KeyName] }
    }
}

. "$PSScriptRoot/AudioTarget.ps1"

function Get-FixtureHash([string] $CanonicalId) {
    [Convert]::ToHexString([Security.Cryptography.SHA256]::HashData([Text.Encoding]::UTF8.GetBytes($CanonicalId))).ToLowerInvariant()
}

$monitorId = 'display\fix0001\7&fixture&0&uid42'
$monitorPath = '\\?\display#fix0001#7&fixture&0&uid42#{e6f07b5f-ee97-4a90-b076-33f57bf4eaa7}'
$monitorHash = Get-FixtureHash 'DISPLAY\FIX0001\7&FIXTURE&0&UID42'
$renderId = '{0.0.0.00000000}.{bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb}'
$endpointId = "swd\mmdevapi\$renderId"
$parentId = 'swd\wifidirect\fixture-parent'
$sinkName = 'Fixture Sink'
$monitor = [pscustomobject] @{
    Class = 'Monitor'; Present = $true; Status = 'OK'; InstanceId = $monitorId; FriendlyName = 'Generic Monitor (Fixtur)'
}
$endpoint = [pscustomobject] @{
    Class = 'AudioEndpoint'; Present = $true; Status = 'OK'; InstanceId = $endpointId; FriendlyName = "Digital Output ($sinkName)"
}
$parentKey = 'DEVPKEY_Device_Parent'
$containerKey = 'DEVPKEY_Device_ContainerId'
$container = [guid] 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa'
$script:properties = @{
    $monitorId = @{ $parentKey = $parentId; $containerKey = $container }
    $endpointId = @{ $parentKey = 'SWD\WiFiDirect\Fixture-Parent'; $containerKey = $container.ToString('B') }
}
$script:devices = @($monitor, $endpoint)

$culture = [Globalization.CultureInfo]::CurrentCulture
try {
    [Globalization.CultureInfo]::CurrentCulture = [Globalization.CultureInfo]::GetCultureInfo('tr-TR')
    Assert-Fixture ((Get-MiraxMonitorSha256 $monitorPath) -ceq $monitorHash) 'QDC interface path must hash as the invariant PnP instance ID.'
    $resolved = @(Get-MiraxAudioTarget -MonitorSha256 $monitorHash -SinkName $sinkName)
} finally {
    [Globalization.CultureInfo]::CurrentCulture = $culture
}
Assert-Fixture ($resolved.Count -eq 1 -and $resolved[0] -is [pscustomobject]) 'Expected one audio target despite the truncated monitor label.'
$target = $resolved[0]
Assert-Fixture (($target.PSObject.Properties.Name -join ',') -ceq 'EndpointId,MonitorSha256,EndpointSha256,ParentSha256') 'Unexpected audio target fields.'
Assert-Fixture ($target.EndpointId -ceq $renderId -and $target.MonitorSha256 -ceq $monitorHash) 'Expected the full WASAPI ID and matching monitor hash.'
Assert-Fixture ($target.EndpointSha256 -ceq (Get-FixtureHash '{0.0.0.00000000}.{BBBBBBBB-BBBB-4BBB-8BBB-BBBBBBBBBBBB}') -and
    $target.ParentSha256 -ceq (Get-FixtureHash 'SWD\WIFIDIRECT\FIXTURE-PARENT')) 'Expected hashes of the WASAPI ID and full PnP parent.'

foreach ($path in @($null, '', $monitorId, "prefix$monitorPath",
    $monitorPath.Replace('e6f07b5f', '00000000'), "$monitorPath`n")) {
    Assert-Fixture ($null -eq (Get-MiraxMonitorSha256 $path)) 'Invalid or absent monitor path must not produce a hash.'
}

function Assert-NoTarget([string] $Case, [string] $Digest = $monitorHash, [string] $Name = $sinkName) {
    $result = @(Get-MiraxAudioTarget -MonitorSha256 $Digest -SinkName $Name *>&1)
    Assert-Fixture ($result.Count -eq 0) "Expected no target or diagnostic output: $Case"
}

Assert-NoTarget 'malformed digest' -Digest 'unsafe'
Assert-NoTarget 'unmatched digest' -Digest ('0' * 64)
Assert-NoTarget 'case-mismatched friendly name' -Name 'fixture sink'
Assert-NoTarget 'space-mismatched friendly name' -Name 'Fixture Sink '
$script:devices = @($monitor, $monitor, $endpoint)
Assert-NoTarget 'duplicate monitor digest match'

foreach ($row in @($monitor, $endpoint)) {
    foreach ($field in @{ Present = $false; Status = 'Error' }.GetEnumerator()) {
        $old = $row.($field.Key)
        $row.($field.Key) = $field.Value
        $script:devices = @($monitor, $endpoint)
        Assert-NoTarget "$($row.Class) is not present and OK"
        $row.($field.Key) = $old
    }
}

$other = $endpoint.PSObject.Copy()
$other.InstanceId = $endpointId.Replace('bbbbbbbb', 'cccccccc')
$script:properties[$other.InstanceId] = $script:properties[$endpointId].Clone()
$script:devices = @($monitor, $endpoint, $other)
$other.FriendlyName = 'Different name'
Assert-NoTarget 'two associated render endpoints even though only one friendly name matches'
$other.FriendlyName = $endpoint.FriendlyName
$script:devices = @($monitor, $other)
$script:properties[$other.InstanceId][$parentKey] = "$parentId-other"
Assert-NoTarget 'same WiFiDirect bus and container, different full parent'
$script:properties[$other.InstanceId][$parentKey] = $parentId
$script:properties[$other.InstanceId][$containerKey] = 'dddddddd-dddd-4ddd-8ddd-dddddddddddd'
Assert-NoTarget 'same parent and name, different container'
$script:devices = @($monitor, $endpoint, $other)
Assert-Fixture (@(Get-MiraxAudioTarget $monitorHash $sinkName).Count -eq 1) 'Unrelated same-name endpoint does not bind or make the relation ambiguous.'
$script:properties[$other.InstanceId].Remove($containerKey)
Assert-NoTarget 'competing endpoint with unavailable association property'

$script:devices = @($monitor, $endpoint)
foreach ($value in @([guid]::Empty, '00000000-0000-0000-ffff-ffffffffffff', '', 'not-a-guid')) {
    $script:properties[$monitorId][$containerKey] = $value
    $script:properties[$endpointId][$containerKey] = $value
    Assert-NoTarget 'empty, malformed, or system container on both rows'
}
$script:properties[$monitorId][$containerKey] = $container
$script:properties[$endpointId][$containerKey] = $container
$script:properties[$monitorId][$parentKey] = 'SWD\OtherBus\Fixture-Parent'
$script:properties[$endpointId][$parentKey] = $script:properties[$monitorId][$parentKey]
Assert-NoTarget 'shared parent not on WiFiDirect'
$script:properties[$monitorId][$parentKey] = $parentId
$capture = $endpoint.PSObject.Copy()
$capture.InstanceId = $endpointId.Replace('{0.0.0.', '{0.0.1.')
$script:properties[$capture.InstanceId] = @{ $parentKey = $parentId; $containerKey = $container }
$script:devices = @($monitor, $capture)
Assert-NoTarget 'matching capture endpoint is not a render target'
Write-Host 'PASS: offline unique render binding, invariant hashes, and fail-closed PnP cases'
