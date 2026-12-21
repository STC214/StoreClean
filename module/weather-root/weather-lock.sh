#!/system/bin/sh
set -eu

MODDIR=${0%/*}
. "$MODDIR/weather-guard.sh"
PKG=com.miui.weather2
PREF_DIR=/data/user_de/0/$PKG/shared_prefs
PREF=$PREF_DIR/$PKG.information.xml
STATE=/data/adb/storeclean-weather
SAVED=$STATE/original-state
MODE=${1:-status}
STAMP=

tool() {
    CLASSPATH="$MODDIR/weather-tool.jar" /system/bin/app_process /system/bin \
        io.github.storeclean.weather.WeatherPreferences "$@"
}

check_apk() {
    path=$(pm path --user 0 "$PKG") || return 1
    case "$path" in package:/data/app/*|package:/product/*|package:/system/*|package:/system_ext/*) ;; *) return 1 ;; esac
    apk=${path#package:}
    [ -f "$apk" ] || return 1
    now="$apk:$(stat -c '%i:%s:%Y' "$apk")" || return 1
    if [ "$STAMP" != "$now" ]; then
        tool verify-apk "$apk" || return 1
        STAMP=$now
    fi
}

prepare_state() {
    [ ! -L "$STATE" ] || return 1
    (umask 077; mkdir -p "$STATE") || return 1
    [ "$(readlink -f "$STATE")" = "$STATE" ] || return 1
    [ "$(stat -c '%u:%a' "$STATE")" = '0:700' ] || return 1
    [ ! -L "$SAVED" ] || return 1
}

change() (
    action=$1
    weather_write_allowed "$action" "$MODDIR" || exit 75
    weather_active && exit 75
    [ -d "$PREF_DIR" ] && [ "$(readlink -f "$PREF_DIR")" = "$PREF_DIR" ] || exit 75
    [ -f "$PREF" ] && [ ! -L "$PREF" ] && [ "$(readlink -f "$PREF")" = "$PREF" ] || exit 75
    prepare_state || exit 1
    mkdir "$STATE/lock" || exit 75
    work=
    staged=
    cleanup() {
        [ -z "$staged" ] || rm -f "$staged"
        if [ -n "$work" ]; then
            rm -f "$work/input" "$work/proposed"
            rmdir "$work" || :
        fi
        rmdir "$STATE/lock" || :
    }
    trap cleanup EXIT
    trap 'exit 75' HUP INT TERM
    if [ "$action" = restore ] && [ ! -e "$SAVED" ]; then
        printf 'No StoreClean Weather preference backup to restore\n'
        exit 0
    fi
    work=$(mktemp -d "$STATE/work.XXXXXX") || exit 1
    owner=$(stat -c '%u' "$PREF") || exit 1
    group=$(stat -c '%g' "$PREF") || exit 1
    perms=$(stat -c '%a' "$PREF") || exit 1
    case "$owner:$group:$perms" in
        1[0-9][0-9][0-9][0-9]:1[0-9][0-9][0-9][0-9]:600|1[0-9][0-9][0-9][0-9]:1[0-9][0-9][0-9][0-9]:660) ;;
        *) exit 1 ;;
    esac
    [ "$owner" = "$(stat -c '%u' "$PREF_DIR")" ] || exit 1
    label=$(ls -Zd "$PREF") || exit 1
    label=${label%% *}
    case "$label" in u:object_r:app_data_file:s0*|u:object_r:privapp_data_file:s0*) ;; *) exit 1 ;; esac
    cp "$PREF" "$work/input" || exit 1
    proposed=$(tool "$action" "$work/input" "$SAVED" "$work/proposed") || exit 1
    if [ "$proposed" = unchanged ]; then
        if [ "$action" = restore ]; then
            weather_write_allowed restore "$MODDIR" || exit 75
            mv "$SAVED" "$STATE/last-restored"
        fi
        exit 0
    fi
    [ "$proposed" = ready ] || exit 1
    staged=$(mktemp "$PREF_DIR/.storeclean-weather.XXXXXX") || exit 1
    cat "$work/proposed" > "$staged" || exit 1
    chown "$owner:$group" "$staged" && chmod "$perms" "$staged" && chcon "$label" "$staged" || exit 1
    [ ! -L "$PREF" ] && [ -f "$PREF" ] && cmp -s "$work/input" "$PREF" || exit 75
    weather_active && exit 75
    [ ! -e "$PREF.bak" ] || exit 75
    weather_write_allowed "$action" "$MODDIR" || exit 75
    mv -f "$staged" "$PREF" || exit 1
    staged=
    cmp -s "$work/proposed" "$PREF" || exit 1
    if [ "$action" = restore ]; then mv "$SAVED" "$STATE/last-restored"; fi
    printf 'Weather privacy rule %s: verified stored values\n' "$action"
)

[ "$(id -u)" = '0' ] || { echo 'Root required'; exit 1; }
case "$MODE" in
    status)
        if check_apk; then echo 'Weather APK contains the two verified preference keys'; else
            echo 'Weather APK not matched'; exit 1
        fi
        if weather_active; then echo 'Weather running: on-disk changes deferred'; fi
        ;;
    apply) weather_change_verified lock ;;
    restore) weather_change_verified restore ;;
    watch)
        while weather_write_allowed lock "$MODDIR"; do
            if ! weather_active; then weather_change_verified lock || :; fi
            sleep 30
        done
        ;;
    *) echo 'Usage: weather-lock.sh status|apply|restore|watch'; exit 2 ;;
esac
