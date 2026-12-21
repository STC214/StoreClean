#!/system/bin/sh
MODDIR=${0%/*}
while [ "$(getprop sys.boot_completed)" != "1" ]; do sleep 3; done
exec /system/bin/sh "$MODDIR/weather-lock.sh" watch
