SKIPMOUNT=true
PROPFILE=false
POSTFSDATA=false
LATESTARTSERVICE=true

[ -x /system/bin/app_process ] || abort "Android app_process is missing"
[ -f "$MODPATH/weather-tool.jar" ] || abort "Weather preference verifier is missing"
set_perm "$MODPATH/weather-lock.sh" 0 0 0755
set_perm "$MODPATH/service.sh" 0 0 0755
set_perm "$MODPATH/weather-guard.sh" 0 0 0644
set_perm "$MODPATH/weather-tool.jar" 0 0 0644
