# This file is sourced by the Weather sidecar. A dangling disable marker also means disabled.
weather_active() {
    processes=$(ps -A -o NAME) || return 0
    # A failed scan is not proof the application has stopped.
    [ -n "$processes" ] || return 0
    result=0
    printf '%s\n' "$processes" | grep -q -E '^com\.miui\.weather2(:[^[:space:]]+)?$' || result=$?
    [ "$result" -ne 1 ]
}

weather_change_verified() {
    check_apk || return 1
    change "$1"
}

weather_write_allowed() {
    case "$1" in
        lock)
            [ ! -e "$2/disable" ] && [ ! -L "$2/disable" ] &&
                [ ! -e "$2/remove" ] && [ ! -L "$2/remove" ]
            ;;
        restore)
            [ -e "$2/disable" ] || [ -L "$2/disable" ] ||
                [ -e "$2/remove" ] || [ -L "$2/remove" ]
            ;;
        *) return 1 ;;
    esac
}
