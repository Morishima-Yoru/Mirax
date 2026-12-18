function Get-MiraxAudioIdSha256([string] $Id) {
    $bytes = [Text.Encoding]::UTF8.GetBytes($Id.ToUpperInvariant())
    [Convert]::ToHexString([Security.Cryptography.SHA256]::HashData($bytes)).ToLowerInvariant()
}

function Get-MiraxMonitorSha256([string] $MonitorDevicePath) {
    # The monitor interface link encodes the PnP instance between its prefix and class GUID.
    if ($MonitorDevicePath -and $MonitorDevicePath.ToUpperInvariant() -cmatch
        '\A\\\\\?\\(DISPLAY#[^#\\/\s\p{Cc}]+#[^#\\/\s\p{Cc}]+)#\{E6F07B5F-EE97-4A90-B076-33F57BF4EAA7\}\z') {
        Get-MiraxAudioIdSha256 ($Matches[1].Replace('#', '\'))
    }
}

function Read-MiraxAudioPnpProperty([string] $InstanceId, [string] $KeyName) {
    $property = @(Get-PnpDeviceProperty -InstanceId $InstanceId -KeyName $KeyName -ErrorAction Stop)
    if ($property.Count -ne 1 -or $property[0].KeyName -cne $KeyName -or
        -not [string]::Equals($property[0].InstanceId, $InstanceId, [StringComparison]::OrdinalIgnoreCase)) {
        throw 'PnP property is missing or ambiguous.'
    }
    return ,$property[0].Data
}

function Read-MiraxAudioContainerId([string] $InstanceId) {
    $value = Read-MiraxAudioPnpProperty $InstanceId 'DEVPKEY_Device_ContainerId'
    $container = [guid]::Empty
    if (($value -isnot [guid] -and $value -isnot [string]) -or -not [guid]::TryParse([string] $value, [ref] $container)) {
        throw 'PnP container ID is invalid.'
    }
    return $container
}

# No output means no attribution. The returned EndpointId is for transient WASAPI use, not logging.
function Get-MiraxAudioTarget {
    [CmdletBinding()]
    param([string] $MonitorSha256, [string] $SinkName)

    if ($MonitorSha256 -cnotmatch '\A[0-9a-f]{64}\z' -or [string]::IsNullOrWhiteSpace($SinkName)) { return }
    try {
        $monitors = @(Get-PnpDevice -Class Monitor -PresentOnly -Status OK -ErrorAction Stop | Where-Object {
            $_.Present -eq $true -and $_.Status -ceq 'OK' -and $_.InstanceId -is [string] -and $_.InstanceId -and
                (Get-MiraxAudioIdSha256 $_.InstanceId) -ceq $MonitorSha256
        })
        if ($monitors.Count -ne 1) { return }
        $monitorId = $monitors[0].InstanceId
        $monitorParent = Read-MiraxAudioPnpProperty $monitorId 'DEVPKEY_Device_Parent'
        if ($monitorParent -isnot [string] -or $monitorParent.ToUpperInvariant() -cnotmatch '\ASWD\\WIFIDIRECT\\[^\\/\s\p{Cc}]+\z') { return }
        $container = Read-MiraxAudioContainerId $monitorId
        # Windows assigns this well-known container to the local system.
        if ($container -eq [guid]::Empty -or $container -eq [guid] '00000000-0000-0000-ffff-ffffffffffff') { return }

        $match = $null
        foreach ($endpoint in (Get-PnpDevice -Class AudioEndpoint -PresentOnly -Status OK -ErrorAction Stop)) {
            $id = $endpoint.InstanceId
            if ($endpoint.Present -ne $true -or $endpoint.Status -cne 'OK' -or $id -isnot [string] -or
                $id.ToUpperInvariant() -cnotmatch '\ASWD\\MMDEVAPI\\\{0\.0\.0\.00000000\}\.\{[0-9A-F]{8}(?:-[0-9A-F]{4}){3}-[0-9A-F]{12}\}\z') { continue }
            $parent = Read-MiraxAudioPnpProperty $id 'DEVPKEY_Device_Parent'
            if ($parent -isnot [string] -or [string]::IsNullOrWhiteSpace($parent)) { return }
            if (-not [string]::Equals($parent, $monitorParent, [StringComparison]::OrdinalIgnoreCase)) { continue }
            if ((Read-MiraxAudioContainerId $id) -ne $container) { continue }
            if ($null -ne $match) { return }
            $match = $endpoint
        }
        if ($null -eq $match -or -not [string]::Equals($match.FriendlyName, "Digital Output ($SinkName)", [StringComparison]::Ordinal)) { return }

        $endpointId = $match.InstanceId.Substring('SWD\MMDEVAPI\'.Length)
        [pscustomobject] @{
            EndpointId = $endpointId
            MonitorSha256 = $MonitorSha256
            EndpointSha256 = Get-MiraxAudioIdSha256 $endpointId
            ParentSha256 = Get-MiraxAudioIdSha256 $monitorParent
        }
    } catch {
        # Query errors leave attribution unknown; do not expose raw IDs from PnP errors.
    }
}
