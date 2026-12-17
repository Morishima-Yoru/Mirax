# Fixture-only checks. This mock never starts a worker or runs the Android query.
Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$PSStyle.OutputRendering = 'PlainText'
. "$PSScriptRoot/GroupSnapshot.ps1"

function Get-FixtureDigest([string]$Value) {
    [Convert]::ToHexString([Security.Cryptography.SHA256]::HashData([Text.Encoding]::UTF8.GetBytes($Value))).ToLowerInvariant()
}

$script:budget = @{}
$script:command = $null
$script:reads = 0
$script:badCall = $false
$script:fault = $false
$script:fixture = @()
function Invoke-MiraxInputRead($Guard, [string]$Tool, [string[]]$Arguments) {
    $script:reads++
    if (![object]::ReferenceEquals($Guard, $script:budget) -or $Tool -cne 'adb' -or
        $Arguments.Count -ne 4 -or ($Arguments[0..2] -join '|') -cne '-s|FIXTURE01|shell' -or
        [string]::IsNullOrWhiteSpace($Arguments[3]) -or ($script:command -and $script:command -cne $Arguments[3])) {
        $script:badCall = $true
        throw 'Mock call contract violated'
    }
    $script:command = $Arguments[3]
    if ($script:fault) { throw [IO.IOException]::new('PRIVATE DEVICE DIAGNOSTIC') }
    $script:fixture
}

$nonce = '0123456789abcdef0123456789abcdef'
$marker = 'nonceSha256 ' + (Get-FixtureDigest $nonce)
$arguments = @{Guard=$budget; Serial='FIXTURE01'; AppPid=117; Nonce=$nonce; SourceHost='DESKTOP-FIXTURE'}
$idleInfo = 'mWifiP2pInfo groupFormed: false isGroupOwner: false groupOwnerIpAddress: none'
$liveInfo = 'mWifiP2pInfo groupFormed: true isGroupOwner: false groupOwnerIpAddress: 192.0.2.1'
$activeRows = @('mGroup network: DIRECT-A1Fixture',' isGO: false',' GO: Device: DESKTOP-FIXTURE',
    ' deviceAddress: 02:12:34:AB:CD:EF',' networkId: 020')
$savedRows = @('mGroups network: DIRECT-A1Fixture',' isGO: false',' GO: Device:',
    ' deviceAddress: 02:12:34:ab:cd:ef',' networkId: 19',
    'network: DIRECT-B2Other',' isGO: true',' GO: Device:',
    ' deviceAddress: 02:98:76:54:32:10',' networkId: 7')

function New-Fixture([string[]]$Dump, [string]$History = 'absent') {
    @('startUptime 123.45','pid 117',$marker,"history $History") + $Dump +
        @('groupsEnd','pid 117',$marker,'endUptime 123.46')
}

function Assert-Rejected([string]$Label, [scriptblock]$Action) {
    try { $null = & $Action }
    catch {
        if ($_.Exception.Message -cnotmatch '\AGroup snapshot: [A-Za-z ]+\z') { throw "Unexpected or unredacted error: $Label" }
        return
    }
    throw "Unsafe sample accepted: $Label"
}

$idle = @('curState=InactiveState',$idleInfo,'mGroup null')
$beforeFixture = New-Fixture ($idle + $savedRows)
$script:fixture = $beforeFixture
$before = @(Get-MiraxGroupSnapshot @arguments -Step Before -Origin $null)
if ($script:reads -ne 1 -or $before.Count -ne 1) { throw 'Expected one read and one snapshot' }
$before = $before[0]
if (($before.Keys -join ',') -cne 'step,serial,appPid,nonce,sourceHost,startUptime,endUptime,history,active,saved' -or
    $before.step -cne 'Before' -or $before.serial -cne 'FIXTURE01' -or $before.appPid -isnot [int] -or $before.appPid -ne 117 -or
    $before.nonce -cne $nonce -or $before.sourceHost -cne 'DESKTOP-FIXTURE' -or $before.history -cne 'absent' -or
    $before.startUptime -isnot [string] -or $before.startUptime -cne '123.45' -or
    $before.endUptime -isnot [string] -or $before.endUptime -cne '123.46' -or
    $null -ne $before.active -or $before.saved -isnot [array] -or $before.saved.Count -ne 2) { throw 'Before schema or binding' }
$key = "${nonce}:02:12:34:ab:cd:ef:DIRECT-A1Fixture"
if ($before.saved[0].group -cne (Get-FixtureDigest $key) -or $before.saved[0].row -cne (Get-FixtureDigest "${key}:19:false") -or
    $before.saved[1].group -cne (Get-FixtureDigest "${nonce}:02:98:76:54:32:10:DIRECT-B2Other")) { throw 'Saved group or bare row identity' }

$retained = $savedRows -creplace ' networkId: 19',' networkId: 20'
$liveFixture = New-Fixture (@('curState=GroupCreatedState',$liveInfo) + $activeRows + $retained)
$script:fixture = $liveFixture
$live = Get-MiraxGroupSnapshot @arguments -Step During -Origin '192.0.2.1'
if ($script:reads -ne 2 -or $live.step -cne 'During' -or $live.history -cne 'absent' -or $live.saved.Count -ne 2 -or
    $live.active.group -cne $before.saved[0].group -or $live.active.row -ceq $before.saved[0].row -or
    $live.active.row -cne (Get-FixtureDigest "${key}:20:false") -or $live.active.row -cne $live.saved[0].row) { throw 'Active identity or persistent ID change' }
foreach ($row in @($live.active) + $live.saved) {
    if (($row.Keys -join ',') -cne 'group,row' -or $row.group -cnotmatch '\A[0-9a-f]{64}\z' -or $row.row -cnotmatch '\A[0-9a-f]{64}\z') {
        throw 'Unexpected group row schema'
    }
}
$json = $live | ConvertTo-Json -Depth 5 -Compress
if ($json -match 'DIRECT-|02:12:34:|02:98:76:|192\.0\.2\.|nonceSha256|networkId|deviceAddress|isGO') { throw 'Raw fields escaped the collector' }

$script:fixture = New-Fixture ($idle + $retained[0..4]) 'present'
$after = Get-MiraxGroupSnapshot @arguments -Step After -Origin $null
if ($script:reads -ne 3 -or $after.step -cne 'After' -or $after.history -cne 'present' -or $null -ne $after.active -or
    $after.saved -isnot [array] -or $after.saved.Count -ne 1 -or $after.saved[0].row -cne $live.active.row) { throw 'After snapshot' }
$script:fixture = (New-Fixture ($idle + 'mGroups ')) -creplace 'endUptime 123.46','endUptime 123.45'
$empty = Get-MiraxGroupSnapshot @arguments -Step Before -Origin $null
if ($script:reads -ne 4 -or $empty.saved -isnot [array] -or $empty.saved.Count -ne 0) { throw 'Empty saved group list' }

$roleChanged = $retained.Clone()
$roleChanged[1] = ' isGO: true'
$script:fixture = New-Fixture (@('curState=GroupCreatedState',$liveInfo) + $activeRows + $roleChanged)
$mutated = Get-MiraxGroupSnapshot @arguments -Step During -Origin '192.0.2.1'
if ($mutated.saved[0].row -ceq $live.saved[0].row -or $mutated.saved[0].row -cne (Get-FixtureDigest "${key}:20:true")) {
    throw 'Changing only the saved role must change the row digest'
}
if ($mutated.saved.Count -ne 2 -or $mutated.saved[0].group -cne $live.saved[0].group -or
    $mutated.active.row -cne $live.active.row -or $mutated.saved[1].group -cne $live.saved[1].group -or
    $mutated.saved[1].row -cne $live.saved[1].row) { throw 'Saved role change affected other identities' }
'Valid phases, role-aware row identity and output schema verified'

$mutants = @(
    @('duplicate state','curState=GroupCreatedState',"curState=GroupCreatedState`ncurState=GroupCreatedState"),
    @('inactive during','curState=GroupCreatedState','curState=InactiveState'),
    @('wrong IP','192.0.2.1','192.0.2.2'),
    @('not client','isGroupOwner: false','isGroupOwner: true'),
    @('unfinished group','groupFormed: true','groupFormed: false'),
    @('wrong active role',' isGO: false',' isGO: true'),
    @('wrong host case',' GO: Device: DESKTOP-FIXTURE',' GO: Device: Desktop-Fixture'),
    @('denied history','history absent','history denied'),
    @('ambiguous history','history absent',"history absent`nhistory present"),
    @('wrong nonce',$marker,('nonceSha256 ' + ('0' * 64))),
    @('ambiguous PID','pid 117','pid 117 118'),
    @('decreasing uptime','endUptime 123.46','endUptime 123.44'),
    @('malformed uptime','startUptime 123.45','startUptime 123.450'),
    @('unclosed saved list',"groupsEnd`n",''),
    @('duplicate saved header','network: DIRECT-B2Other','mGroups network: DIRECT-B2Other'),
    @('duplicate saved ID',' networkId: 7',' networkId: 0020'),
    @('negative saved ID',' networkId: 7',' networkId: -1'),
    @('negative active ID',' networkId: 020',' networkId: -1'),
    @('missing saved ID'," networkId: 7`n",''),
    @('masked saved MAC','02:98:76:54:32:10','02:00:00:00:00:00'),
    @('multicast active MAC','02:12:34:AB:CD:EF','03:12:34:AB:CD:EF'),
    @('unbound saved MAC'," GO: Device:`n deviceAddress: 02:98:76:54:32:10",' deviceAddress: 02:98:76:54:32:10'),
    @('duplicate owner MAC',' deviceAddress: 02:98:76:54:32:10'," deviceAddress: 02:98:76:54:32:10`n deviceAddress: 02:98:76:54:32:10"),
    @('inconsistent active ID',' networkId: 020',' networkId: 7'),
    @('invalid network','DIRECT-B2Other','BAD-NETWORK'),
    @('unexpected raw field',' networkId: 7'," networkId: 7`n passphrase: PRIVATE DEVICE DIAGNOSTIC")
)
foreach ($mutant in $mutants) {
    $wire = $liveFixture -join "`n"
    $changed = $wire.Replace($mutant[1], $mutant[2])
    if ($changed -ceq $wire) { throw ('Fixture mutation did not apply: ' + $mutant[0]) }
    $script:fixture = $changed -csplit "`n"
    $count = $script:reads
    Assert-Rejected $mutant[0] { Get-MiraxGroupSnapshot @arguments -Step During -Origin '192.0.2.1' }
    if ($script:reads -ne $count + 1) { throw 'Expected one bounded read per Android sample' }
}

$script:fixture = $beforeFixture.Clone()
$script:fixture[-3] = 'pid 118'
Assert-Rejected 'closing PID changed' { Get-MiraxGroupSnapshot @arguments -Step Before -Origin $null }
$script:fixture = $beforeFixture.Clone()
$script:fixture[-2] = 'nonceSha256 ' + ('0' * 64)
Assert-Rejected 'closing nonce changed' { Get-MiraxGroupSnapshot @arguments -Step Before -Origin $null }
$script:fixture = $beforeFixture[0..($beforeFixture.Length - 2)]
Assert-Rejected 'partial response' { Get-MiraxGroupSnapshot @arguments -Step Before -Origin $null }
$script:fixture = New-Fixture (@('curState=InactiveState',$idleInfo) + $activeRows + $savedRows)
Assert-Rejected 'active group while idle' { Get-MiraxGroupSnapshot @arguments -Step Before -Origin $null }
$script:fixture = New-Fixture ($idle + $savedRows[5..9] + 'mGroups ')
Assert-Rejected 'unscoped bare group' { Get-MiraxGroupSnapshot @arguments -Step Before -Origin $null }
$script:fixture = New-Fixture (@('curState=GroupCreatedState',$liveInfo) + $activeRows)
Assert-Rejected 'missing saved list' { Get-MiraxGroupSnapshot @arguments -Step During -Origin '192.0.2.1' }

$script:fixture = $liveFixture
$count = $script:reads
Assert-Rejected 'noncanonical phase' { Get-MiraxGroupSnapshot @arguments -Step during -Origin '192.0.2.1' }
Assert-Rejected 'unexpected idle origin' { Get-MiraxGroupSnapshot @arguments -Step After -Origin '192.0.2.1' }
Assert-Rejected 'missing live origin' { Get-MiraxGroupSnapshot @arguments -Step During -Origin $null }
Assert-Rejected 'malformed IPv4' { Get-MiraxGroupSnapshot @arguments -Step During -Origin '192.0.2.256' }
$invalid = $arguments.Clone()
$invalid.Nonce = $nonce.ToUpperInvariant()
Assert-Rejected 'uppercase nonce' { Get-MiraxGroupSnapshot @invalid -Step During -Origin '192.0.2.1' }
if ($script:reads -ne $count) { throw 'Invalid arguments started a sensor read' }

$script:fault = $true
Assert-Rejected 'private worker error' { Get-MiraxGroupSnapshot @arguments -Step During -Origin '192.0.2.1' }
if ($script:reads -ne $count + 1 -or $script:badCall) { throw 'Bounded read contract violated' }
'Invalid inputs, ambiguous Android samples and sanitized errors verified'
