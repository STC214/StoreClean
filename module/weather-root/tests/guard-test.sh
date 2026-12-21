#!/bin/sh
set -eu
. "$1"

weather_write_allowed lock "$2/active"
if weather_write_allowed restore "$2/active"; then exit 1; fi
for state in disabled removed; do
    if weather_write_allowed lock "$2/$state"; then exit 1; fi
    weather_write_allowed restore "$2/$state"
done
if weather_write_allowed unexpected "$2/active"; then exit 1; fi

# Simulate disable arriving after proposal preparation, but before the publish guard.
weather_write_allowed lock "$2/interrupted"
: > "$2/interrupted/disable"
if weather_write_allowed lock "$2/interrupted"; then exit 1; fi
weather_write_allowed restore "$2/interrupted"

# Fail closed when an empty process listing or a matcher error cannot establish absence.
(
    ps() { printf '%s\n' NAME com.miui.weather2:provider; }
    weather_active
    ps() { printf '%s\n' NAME com.miui.weather2.debug; }
    if weather_active; then exit 1; fi
    ps() { return 1; }
    weather_active
    ps() { return 0; }
    weather_active
    ps() { printf '%s\n' NAME unrelated; }
    grep() { return 2; }
    weather_active
)

# An updated/missing APK must not cause a rollback write into a repurposed store.
(
    check_apk() { return 1; }
    change() { printf '%s\n' "unexpected $1 write" >&2; exit 2; }
    if weather_change_verified lock || weather_change_verified restore; then exit 1; fi
    check_apk() { return 0; }
    change() { [ "$1" = "$expected" ]; }
    for expected in lock restore; do weather_change_verified "$expected"; done
)
printf 'PASS Weather guard: lock only while active, restore only after disable or removal\n'
