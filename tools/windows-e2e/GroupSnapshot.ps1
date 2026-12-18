# The caller binds the serial and owns the leg budget and any verdict.
function Get-MiraxGroupSnapshot($Guard, [string]$Step, [string]$Serial, [int]$AppPid, [string]$Nonce, [string]$SourceHost, $Origin = $null) {
    $ErrorActionPreference = 'Stop'
    if ($null -eq $Guard -or $Step -cnotmatch '\A(?:Before|During|After)\z' -or
        $Serial -cnotmatch '\A[A-Za-z0-9]+\z' -or $AppPid -le 0 -or $Nonce -cnotmatch '\A[0-9a-f]{32}\z' -or
        [string]::IsNullOrWhiteSpace($SourceHost) -or $SourceHost -match '[\p{C}\p{Zl}\p{Zp}]') {
        throw 'Group snapshot: Invalid attribution'
    }
    $during = $Step -ceq 'During'
    if ($during) {
        $ip = $null
        if ($Origin -isnot [string] -or ![ipaddress]::TryParse($Origin, [ref]$ip) -or
            $ip.AddressFamily -ne [Net.Sockets.AddressFamily]::InterNetwork -or $ip.ToString() -cne $Origin) {
            throw 'Group snapshot: Invalid origin'
        }
    } elseif ($null -ne $Origin) { throw 'Group snapshot: Unexpected idle origin' }

    # No caller values enter the device script. Only a successful directory listing can establish absence.
    $query = @'
set -ef
set -o pipefail
uptime_field() {
    read -r up idle extra < /proc/uptime
    [ -n "$idle" ] && [ -z "$extra" ] || return 1
    printf '%s %s\n' "$1" "$up"
}
identity() {
    pid=$(pidof me.trinitrix.mirax)
    case "$pid" in ''|*[!0-9]*|0*) return 1 ;; esac
    process_uid=$(ps -p "$pid" -o UID=)
    mode=$1
    set -- $process_uid
    [ "$#" -eq 1 ] || return 1
    case "$1" in ''|*[!0-9]*) return 1 ;; esac
    printf 'pid %s\n' "$pid"
    run-as me.trinitrix.mirax sh -ec '
        uid=$(id -u)
        [ "$uid" = "$1" ] && [ "$uid" -ge 10000 ] && [ "$uid" -lt 20000 ] || exit 1
        owned() {
            [ ! -L "$1" ] && [ -r "$1" ] && owner=$(stat -c %u "$1") && [ "$owner" = "$uid" ]
        }
        directory() { owned "$1" && [ -d "$1" ] && [ -x "$1" ]; }
        regular() { owned "$1" && [ -f "$1" ]; }
        nonce=cache/mirax-windows-e2e/nonce
        directory . && directory cache && directory cache/mirax-windows-e2e && regular "$nonce" || exit 1
        size=$(stat -c %s "$nonce")
        [ "$size" = 32 ] || exit 1
        digest=$(sha256sum "$nonce")
        hash=${digest%% *}
        [ "$digest" = "$hash  $nonce" ] || exit 1
        printf "nonceSha256 %s\n" "$hash"
        if [ "$2" = history ]; then
            history=./files/datastore/connection_history.preferences_pb
            for entry in ./files ./files/datastore "$history"; do
                parent=${entry%/*}
                match=$(find "$parent" -maxdepth 1 -name "${entry##*/}" -print)
                if [ -z "$match" ]; then
                    directory "$parent" || exit 1
                    printf "history absent\n"
                    exit 0
                fi
                [ "$match" = "$entry" ] || exit 1
                if [ "$entry" = "$history" ]; then regular "$entry" || exit 1
                else directory "$entry" || exit 1; fi
            done
            printf "history present\n"
        fi
    ' sh "$1" "$mode"
}
filter_groups() {
    section= member= closed=
    while IFS= read -r line; do
        case "$line" in
            'Permission Denial:'*|"Can't find service:"*|'Error '*|'*** SERVICE '*|'----'*'timed out'*) return 1 ;;
            curState*|mWifiP2pInfo*) printf '%s\n' "$line" ;;
            mGroups[[:space:]:=]*|mGroups) section=saved; member=; printf '%s\n' "$line" ;;
            mGroup[[:space:]:=]*|mGroup) section=active; member=; printf '%s\n' "$line" ;;
            network[[:space:]:=]*|network)
                [ "$section" = saved ] || return 1
                member=; printf '%s\n' "$line" ;;
            ' GO'*)
                [ -n "$section" ] || continue
                case "$line" in ' GO: Device: '*) member=owner ;; *) return 1 ;; esac
                if [ "$section" = saved ]; then line=' GO: Device:'; fi
                printf '%s\n' "$line" ;;
            ' Client:'*) member=client ;;
            ' deviceAddress'*)
                [ -n "$section" ] || continue
                case "$member" in owner) printf '%s\n' "$line" ;; client) ;; *) return 1 ;; esac ;;
            ' networkId'*|' isGO'*) if [ -n "$section" ]; then printf '%s\n' "$line"; fi ;;
            m[A-Z]*)
                if [ "$section" = saved ]; then printf 'groupsEnd\n'; closed=yes; fi
                section= member= ;;
        esac
    done
    [ "$closed" = yes ]
}
export LC_ALL=C
uptime_field startUptime
identity history
dumpsys wifip2p | filter_groups
identity bracket
uptime_field endUptime
'@
    try { $lines = @(Invoke-MiraxInputRead $Guard adb @('-s',$Serial,'shell',$query.Replace("`r`n","`n"))) }
    catch { throw 'Group snapshot: Android read unavailable' }

    function Get-MiraxSnapshotDigest([string]$Value) {
        [Convert]::ToHexString([Security.Cryptography.SHA256]::HashData([Text.Encoding]::UTF8.GetBytes($Value))).ToLowerInvariant()
    }

    if ($lines.Count -lt 12 -or @($lines -match '[\p{Cc}\p{Cf}\p{Zl}\p{Zp}\uFFFD]').Count) {
        throw 'Group snapshot: Incomplete sample'
    }
    $endAt = $lines.Count - 4
    if ($lines[$endAt] -cne 'groupsEnd' -or $lines[0] -cnotmatch '\AstartUptime ([0-9]{1,20}\.[0-9]{2})\z') {
        throw 'Group snapshot: Incomplete sample'
    }
    $start = $Matches[1]
    if ($lines[-1] -cnotmatch '\AendUptime ([0-9]{1,20}\.[0-9]{2})\z') { throw 'Group snapshot: Invalid uptime' }
    $end = $Matches[1]
    if ([decimal]$end -lt [decimal]$start) { throw 'Group snapshot: Invalid uptime bracket' }
    $pidLine = "pid $AppPid"
    $nonceLine = 'nonceSha256 ' + (Get-MiraxSnapshotDigest $Nonce)
    if (![string]::Equals($lines[1], $pidLine) -or ![string]::Equals($lines[-3], $pidLine) -or
        ![string]::Equals($lines[2], $nonceLine) -or ![string]::Equals($lines[-2], $nonceLine)) {
        throw 'Group snapshot: Process or private nonce changed'
    }
    if ($lines[3] -cnotmatch '\Ahistory (absent|present)\z') { throw 'Group snapshot: Unknown history state' }
    $history = $Matches[1]
    $state = if ($during) { 'GroupCreatedState' } else { 'InactiveState' }
    $info = if ($during) { "true isGroupOwner: false groupOwnerIpAddress: $Origin" } else { 'false isGroupOwner: false groupOwnerIpAddress: none' }
    if (![string]::Equals($lines[4], "curState=$state") -or ![string]::Equals($lines[5], "mWifiP2pInfo groupFormed: $info")) {
        throw 'Group snapshot: Unexpected group state'
    }

    function Read-MiraxSnapshotRow([string]$Network, [ref]$At, [bool]$Live) {
        if ($Network -cnotmatch '\ADIRECT-[A-Za-z0-9]{2}.*\z' -or [Text.Encoding]::UTF8.GetByteCount($Network) -gt 32) {
            throw 'Group snapshot: Invalid network name'
        }
        $fields = @{}
        for ($At.Value++; $At.Value -lt $endAt; $At.Value++) {
            if ($lines[$At.Value] -cnotmatch '\A (GO|deviceAddress|networkId|isGO): (.*)\z') { break }
            $name = $Matches[1]
            if ($fields.ContainsKey($name) -or ($name -ceq 'deviceAddress' -and !$fields.ContainsKey('GO'))) {
                throw 'Group snapshot: Ambiguous group fields'
            }
            $fields[$name] = $Matches[2]
        }
        $id = 0
        if ($fields.Count -ne 4 -or $fields.deviceAddress -cnotmatch '\A[0-9a-fA-F]{2}(?::[0-9a-fA-F]{2}){5}\z' -or
            $fields.isGO -cnotmatch '\A(?:true|false)\z' -or $fields.networkId -cnotmatch '\A[0-9]+\z' -or
            ![int]::TryParse($fields.networkId, [Globalization.NumberStyles]::None, [Globalization.CultureInfo]::InvariantCulture, [ref]$id)) {
            throw 'Group snapshot: Invalid group fields'
        }
        if ($Live) {
            if ($fields.isGO -cne 'false' -or ![string]::Equals($fields.GO, "Device: $SourceHost")) {
                throw 'Group snapshot: Wrong active group owner'
            }
        } elseif ($fields.GO -cne 'Device:') { throw 'Group snapshot: Invalid saved group owner' }
        $mac = $fields.deviceAddress.ToLowerInvariant()
        if ($mac -cin '00:00:00:00:00:00','02:00:00:00:00:00' -or ([Convert]::ToByte($mac.Substring(0,2),16) -band 1)) {
            throw 'Group snapshot: Invalid group owner address'
        }
        $key = "${Nonce}:${mac}:$Network"
        $canonicalId = $id.ToString([Globalization.CultureInfo]::InvariantCulture)
        $rowKey = "${key}:${canonicalId}:$($fields.isGO)"
        @{Id=$id; Receipt=[ordered]@{group=(Get-MiraxSnapshotDigest $key);row=(Get-MiraxSnapshotDigest $rowKey)}}
    }

    $at = 6
    $active = $null
    if ($during) {
        if ($lines[$at] -cnotmatch '\AmGroup network: (.+)\z') { throw 'Group snapshot: Missing active group' }
        $active = Read-MiraxSnapshotRow $Matches[1] ([ref]$at) $true
    } else {
        if ($lines[$at] -cne 'mGroup null') { throw 'Group snapshot: Unexpected active group' }
        $at++
    }
    $saved = [Collections.Generic.List[object]]::new()
    $ids = [Collections.Generic.HashSet[int]]::new()
    if ($lines[$at] -cmatch '\AmGroups network: (.+)\z') {
        do {
            $row = Read-MiraxSnapshotRow $Matches[1] ([ref]$at) $false
            if (!$ids.Add($row.Id) -or ($null -ne $active -and $row.Id -eq $active.Id -and $row.Receipt.group -cne $active.Receipt.group)) {
                throw 'Group snapshot: Ambiguous persistent group ID'
            }
            $saved.Add($row.Receipt)
        } while ($at -lt $endAt -and $lines[$at] -cmatch '\Anetwork: (.+)\z')
    } elseif ($lines[$at] -cmatch '\AmGroups ?\z') { $at++ }
    else { throw 'Group snapshot: Missing saved group list' }
    if ($at -ne $endAt) { throw 'Group snapshot: Invalid saved group list' }

    [ordered]@{
        step=$Step; serial=$Serial; appPid=$AppPid; nonce=$Nonce; sourceHost=$SourceHost
        startUptime=$start; endUptime=$end; history=$history
        active=if ($null -ne $active) { $active.Receipt } else { $null }
        saved=$saved.ToArray()
    }
}
