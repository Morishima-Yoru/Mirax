# Fixture-only checks. This mock never runs the Android query.
Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$PSStyle.OutputRendering = 'PlainText'
. "$PSScriptRoot/RotationOwner.ps1"

$binding = @{Guard=@{}; Serial='FIXTURE01'; AppPid=19803}
$script:query = $null
$script:reads = 0
$script:badCall = $false
$script:fault = $false
function Invoke-MiraxInputRead($Guard, [string]$Tool, [string[]]$Arguments) {
    $script:reads++
    if (![object]::ReferenceEquals($Guard, $script:binding.Guard) -or $Tool -cne 'adb' -or
        $Arguments.Count -ne 4 -or ($Arguments[0..2] -join '|') -cne '-s|FIXTURE01|shell' -or
        $Arguments[3] -cmatch '\r|FIXTURE01|19803' -or $Arguments[3] -cnotmatch '\n' -or
        ($script:query -and $Arguments[3] -cne $script:query)) {
        $script:badCall = $true
        throw 'Unexpected read contract'
    }
    $script:query = $Arguments[3]
    if ($script:fault) { throw [IO.IOException]::new('PRIVATE DIAGNOSTIC') }
    $script:fixture -csplit "`n"
}

$main = @'
user 0
  mWakefulness=Awake
      showing=false
      inputRestricted=false
pid 19803
Display: mDisplayId=0
mCurrentFocus=Window{e766a8a u0 me.trinitrix.mirax/me.trinitrix.mirax.ui.home.MainActivity}
mFocusedApp=ActivityRecord{f6eafa3 u0 me.trinitrix.mirax/.MainActivity t9993}
Window #9 Window{e766a8a u0 me.trinitrix.mirax/.ui.home.MainActivity}:
mDisplayId=0 rootTaskId=1 mSession=Session{835c7b1 19803:u0a10162}
mActivityRecord=ActivityRecord{f6eafa3 u0 me.trinitrix.mirax/me.trinitrix.mirax.MainActivity t9993}
mode free
angle 2
auto 1
'@ -creplace "`r`n", "`n"

$script:fixture = $main
$sample = @(Get-MiraxRotationSample @binding)
if ($script:reads -ne 1 -or $sample.Count -ne 1 -or
    ($sample[0].PSObject.Properties.Name -join ',') -cne 'Mode,Angle,Activity,Record,Window,Session' -or
    $sample[0].Mode -cne 'free' -or $sample[0].Angle -isnot [string] -or $sample[0].Angle -cne '2' -or
    $sample[0].Activity -cne 'Main' -or $sample[0].Record -cne 'f6eafa3:t9993' -or
    $sample[0].Window -cne 'e766a8a' -or $sample[0].Session -cne '835c7b1') { throw 'Expected one bound Main sample and string angle' }

# A rotation may recreate the window, but must not replace the task or session.
$original = $sample[0]
$returned = $original.PSObject.Copy()
$returned.Window = 'abc123'
$returned.Mode = 'lock 1'
$returned.Angle = '1'
Assert-MiraxReturnedMain $original $returned 'lock 1'
foreach ($field in 'Record','Session','Mode','Angle','Activity') {
    $foreign = $returned.PSObject.Copy()
    $foreign.$field = 'changed'
    try { Assert-MiraxReturnedMain $original $foreign 'lock 1' }
    catch { if ($_.Exception.Message -like 'Retirement: *') { continue }; throw }
    throw "Unowned Main accepted: $field"
}
'Original Main required before retirement publication; window recreation allowed'

$picture = $main.Replace('ui.home.', '').Replace('.MainActivity', '.ui.projection.PictureActivity').
    Replace('Display: mDisplayId=0', "Display: mDisplayId=1`nmCurrentFocus=null`nDisplay: mDisplayId=0").
    Replace('rootTaskId=1', 'taskId=9993').Replace('mode free', 'mode lock 1').Replace('angle 2', 'angle 1').Replace('auto 1', 'auto 0')
$script:fixture = $picture
$sample = @(Get-MiraxRotationSample @binding)
if ($script:reads -ne 2 -or $sample.Count -ne 1 -or $sample[0].Mode -cne 'lock 1' -or
    $sample[0].Angle -isnot [string] -or $sample[0].Angle -cne '1' -or $sample[0].Activity -cne 'Picture') {
    throw 'Expected locked Picture sample with inactive Fold display'
}
$fold = $picture.Replace("  mWakefulness=Awake`n", "  mWakefulness=Awake`nmWakefulness=1`n")
if ($fold -ceq $picture) { throw 'Fold wakefulness fixture did not change' }
$script:fixture = $fold
$foldSample = @(Get-MiraxRotationSample @binding)
if ($script:reads -ne 3 -or $foldSample.Count -ne 1 -or
    ($foldSample[0] | ConvertTo-Json -Compress) -cne ($sample[0] | ConvertTo-Json -Compress)) {
    throw 'Expected the same Fold sample with the numeric Awake line'
}
'Main free/2 and Fold Picture lock 1 samples verified, including numeric Awake'

function Assert-Rejected([string]$Label, [string]$Fixture) {
    $script:fixture = $Fixture
    $count = $script:reads
    try { $null = Get-MiraxRotationSample @binding }
    catch {
        if ($script:badCall -or $script:reads -ne $count + 1 -or $_.Exception.Message -cnotmatch '\ARotation: [a-zA-Z ]+\z') {
            throw "Unexpected read count or unredacted error: $Label"
        }
        return
    }
    throw "Unsafe sample accepted: $Label"
}

$mutations = @(
    @('foreign current user','user 0','user 10'),
    @('asleep','mWakefulness=Awake','mWakefulness=Dozing'),
    @('keyguard visible','showing=false','showing=true'),
    @('input restricted','inputRestricted=false','inputRestricted=true'),
    @('missing policy field',"      inputRestricted=false`n",''),
    @('foreign PID','pid 19803','pid 19804'),
    @('ambiguous PID','pid 19803','pid 19803 19804'),
    @('missing PID',"pid 19803`n",''),
    @('missing display header',"Display: mDisplayId=0`n",''),
    @('focus on secondary display','Display: mDisplayId=0','Display: mDisplayId=1'),
    @('foreign focus','me.trinitrix.mirax/me.trinitrix.mirax.ui.home.MainActivity','example.foreign/.Activities'),
    @('foreign focus user','mCurrentFocus=Window{e766a8a u0','mCurrentFocus=Window{e766a8a u10'),
    @('focus is not the window carrying the owner','Window #9 Window{e766a8a','Window #9 Window{e766a8b'),
    @('wrong window display','mDisplayId=0 rootTaskId','mDisplayId=1 rootTaskId'),
    @('foreign session PID','19803:u0a10162','19804:u0a10162'),
    @('foreign session user','19803:u0a10162','19803:u10a10162'),
    @('missing session',"mDisplayId=0 rootTaskId=1 mSession=Session{835c7b1 19803:u0a10162}`n",''),
    @('ambiguous session','mSession=Session{835c7b1 19803:u0a10162}',"mSession=Session{835c7b1 19803:u0a10162}`nmDisplayId=0 rootTaskId=1 mSession=Session{835c7b2 19803:u0a10162}"),
    @('foreign ActivityRecord','mActivityRecord=ActivityRecord{f6eafa3','mActivityRecord=ActivityRecord{f6eafa4'),
    @('wrong ActivityRecord task',"t9993}`nmode free","t9994}`nmode free"),
    @('wrong ActivityRecord component','mirax/me.trinitrix.mirax.MainActivity t9993','mirax/.ui.projection.PictureActivity t9993'),
    @('wrong focused app component','/.MainActivity t9993','/.ui.projection.PictureActivity t9993'),
    @('focus disagrees with both activity records','.ui.home.MainActivity','.ui.projection.PictureActivity'),
    @('non-Mirax activity','/.MainActivity t9993','/.SettingsActivity t9993'),
    @('missing raw angle',"angle 2`n",''),
    @('null raw angle','angle 2','angle null'),
    @('invalid angle','angle 2','angle 4'),
    @('null raw mode','auto 1','auto null'),
    @('free with raw lock','auto 1','auto 0')
)
foreach ($mutation in $mutations) {
    $changed = $main.Replace($mutation[1], $mutation[2])
    if ($changed -ceq $main) { throw "Fixture mutation did not apply: $($mutation[0])" }
    Assert-Rejected $mutation[0] $changed
}
Assert-Rejected 'locked with raw free' ($picture.Replace('auto 0','auto 1'))
Assert-Rejected 'locked with a different raw angle' ($picture.Replace('angle 1','angle 2'))
Assert-Rejected 'contradictory window task' ($picture.Replace('taskId=9993','taskId=9994'))
Assert-Rejected 'two focused displays' ($picture.Replace('mCurrentFocus=null', 'mCurrentFocus=Window{835c7b3 u0 me.trinitrix.mirax/.ui.projection.PictureActivity}'))
Assert-Rejected 'duplicate inactive display' ($picture.Replace('mCurrentFocus=null', "mCurrentFocus=null`nDisplay: mDisplayId=1`nmCurrentFocus=null"))
Assert-Rejected 'inactive display on both sides of default' ($fold.Replace("`nWindow #9", "`nDisplay: mDisplayId=1`nmCurrentFocus=null`nWindow #9"))
Assert-Rejected 'conflicting numeric wakefulness' ($fold.Replace('mWakefulness=1', 'mWakefulness=0'))
Assert-Rejected 'indented numeric wakefulness' ($fold.Replace('mWakefulness=1', '  mWakefulness=1'))
Assert-Rejected 'missing named wakefulness' ($fold.Replace("  mWakefulness=Awake`n", ''))
Assert-Rejected 'numeric wakefulness cannot override asleep' ($fold.Replace('mWakefulness=Awake', 'mWakefulness=Dozing'))
Assert-Rejected 'duplicate numeric wakefulness' ($fold.Replace('mWakefulness=1', "mWakefulness=1`nmWakefulness=1"))
Assert-Rejected 'duplicate named wakefulness' ($fold.Replace('mWakefulness=Awake', "mWakefulness=Awake`n  mWakefulness=Awake"))
$script:fault = $true
Assert-Rejected 'read unavailable' $main
'Refused missing, ambiguous, foreign and incoherent samples'
