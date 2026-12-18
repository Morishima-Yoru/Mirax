# Rotation can replace Main's window, not the activity record, task or process session.
function Assert-MiraxReturnedMain($Original, $Current, [string]$Landscape) {
    if ($Original.Activity -cne 'Main' -or $Current.Activity -cne 'Main' -or
        !$Original.Record -or $Current.Record -cne $Original.Record -or
        !$Original.Session -or $Current.Session -cne $Original.Session -or
        $Current.Mode -cne $Landscape -or $Landscape -cne "lock $($Current.Angle)") {
        throw 'Retirement: original Main no longer owns the display'
    }
}

# Read one bounded sample. The caller owns all rotation writes and continuity checks.
function Get-MiraxRotationSample($Guard, [string]$Serial, [int]$AppPid) {
    $ErrorActionPreference = 'Stop'
    if ($null -eq $Guard -or $Serial -cnotmatch '\A[A-Za-z0-9]+\z' -or $AppPid -le 0) { throw 'Rotation: invalid attribution' }

    # Join the window block by focus ID on the device so other window titles never leave it.
    $query = @'
set -ef
set -o pipefail
export LC_ALL=C
field() {
    name=$1
    shift
    value=$("$@") || return 1
    printf '%s %s\n' "$name" "$value"
}
mirax_component() {
    case "$1" in me.trinitrix.mirax/*) ;; *) return 1 ;; esac
    name=${1#*/}
    case "${name#me.trinitrix.mirax}" in
        .MainActivity|.ui.home.MainActivity|.ui.projection.PictureActivity) return 0 ;;
        *) return 1 ;;
    esac
}
owner_fields() {
    display= focus= windows= selected=
    while read -r key a b c d extra; do
        case "$key" in
            MIRAX_WINDOWS)
                [ -z "$windows" ] && [ -n "$focus" ] || return 1
                windows=yes ;;
            Display:)
                [ -z "$windows" ] || continue
                case "$a" in mDisplayId=0|mDisplayId=1) ;; mDisplayId=*) return 1 ;; *) continue ;; esac
                display=$a
                printf '%s %s\n' "$key" "$a" ;;
            mCurrentFocus=null)
                [ -z "$windows" ] || continue
                [ -z "$a" ] || return 1
                printf '%s\n' "$key" ;;
            mCurrentFocus=*)
                [ -z "$windows" ] || continue
                [ -z "$focus" ] && [ "$a" = u0 ] && [ -z "$c" ] || return 1
                focus=${key#mCurrentFocus=Window\{}
                case "$focus" in ''|*[!0-9a-f]*) return 1 ;; esac
                [ "$b" != "${b%\}}" ] && mirax_component "${b%\}}" || return 1
                printf '%s %s %s\n' "$key" "$a" "$b" ;;
            Window)
                [ "$windows" ] || continue
                case "$a" in \#*) ;; *) continue ;; esac
                selected=
                [ "$b" = "Window{$focus" ] || continue
                [ "$c" = u0 ] && [ -z "$extra" ] && [ "$d" != "${d%\}:}" ] && mirax_component "${d%\}:}" || return 1
                selected=yes
                printf '%s %s %s %s %s\n' "$key" "$a" "$b" "$c" "$d" ;;
            mDisplayId=*)
                [ "$selected" ] || continue
                case "$a:$b" in rootTaskId=*:mSession=Session\{*|taskId=*:mSession=Session\{*) ;; *) return 1 ;; esac
                printf '%s %s %s %s\n' "$key" "$a" "$b" "$c" ;;
            mFocusedApp=*|mActivityRecord=*)
                case "$windows:$selected:$display:$key" in
                    ::mDisplayId=0:mFocusedApp=*|yes:yes:*:mActivityRecord=*) ;;
                    *) continue ;;
                esac
                [ "$a" = u0 ] && [ -z "$d" ] && mirax_component "$b" || return 1
                printf '%s %s %s %s\n' "$key" "$a" "$b" "$c" ;;
            Permission|"Can't"|\*\*\*|Error) return 1 ;;
        esac
    done
}
field user am get-current-user
dumpsys power | grep -E '^[[:blank:]]*mWakefulness='
dumpsys window policy | grep -E '^[[:blank:]]*(showing|inputRestricted)='
field pid pidof me.trinitrix.mirax
{
    dumpsys window displays || exit 1
    printf '\nMIRAX_WINDOWS\n'
    dumpsys window windows
} | owner_fields
field mode wm user-rotation -d 0
field angle settings --user 0 get system user_rotation
field auto settings --user 0 get system accelerometer_rotation
'@
    try { $lines = @(Invoke-MiraxInputRead $Guard adb @('-s',$Serial,'shell',$query.Replace("`r`n","`n"))) }
    catch { throw 'Rotation: Android read unavailable' }

    $inactive = '(?<inactiveDisplay>Display: mDisplayId=1\nmCurrentFocus=null\n)?'
    $package = 'me\.trinitrix\.mirax/(?:me\.trinitrix\.mirax)?'
    $activity = '\.(?:MainActivity|ui\.home\.MainActivity|ui\.projection\.PictureActivity)'
    # Fold reports numeric Awake after the named state; never accept the number alone.
    $pattern = @"
\Auser 0
[ \t]*mWakefulness=Awake[ \t]*
(?:mWakefulness=1\n)?[ \t]*showing=false[ \t]*
[ \t]*inputRestricted=false[ \t]*
pid $AppPid
${inactive}Display: mDisplayId=0
mCurrentFocus=Window\{(?<window>[0-9a-f]+) u0 ${package}(?<focusClass>$activity)\}
mFocusedApp=ActivityRecord\{(?<record>[0-9a-f]+) u0 ${package}(?<recordClass>$activity) t(?<task>[0-9]+)\}
${inactive}Window #[0-9]+ Window\{\k<window> u0 ${package}\k<focusClass>\}:
mDisplayId=0 (?:rootTaskId=[0-9]+|taskId=\k<task>) mSession=Session\{(?<session>[0-9a-f]+) ${AppPid}:u0a[0-9]+\}
mActivityRecord=ActivityRecord\{\k<record> u0 ${package}\k<recordClass> t\k<task>\}
mode (?<mode>free|lock [0-3])
angle (?<angle>[0-3])
auto (?<auto>[01])\z
"@
    $sample = [regex]::Match(($lines -join "`n"), $pattern.Replace("`r`n","`n"))
    if (!$sample.Success -or $sample.Groups['inactiveDisplay'].Captures.Count -gt 1) { throw 'Rotation: incomplete or unbound sample' }
    $fields = $sample.Groups
    $main = $fields['focusClass'].Value.EndsWith('.MainActivity')
    if ($main -ne $fields['recordClass'].Value.EndsWith('.MainActivity')) { throw 'Rotation: focused activity disagrees with window record' }
    $mode = $fields['mode'].Value
    $angle = $fields['angle'].Value
    $auto = $fields['auto'].Value
    if (($mode -ceq 'free' -and $auto -cne '1') -or
        ($mode -cne 'free' -and ($auto -cne '0' -or $mode -cne "lock $angle"))) { throw 'Rotation: mode and raw settings disagree' }
    return [pscustomobject]@{
        Mode=$mode; Angle=$angle; Activity=$(if ($main) { 'Main' } else { 'Picture' })
        Record=$fields['record'].Value + ':t' + $fields['task'].Value
        Window=$fields['window'].Value; Session=$fields['session'].Value
    }
}
