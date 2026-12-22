#!/system/bin/sh
MODDIR=${0%/*}
DATA=/data/adb/hbota
[ -f "$DATA/config.json" ] || exit 0
until [ "$(getprop sys.boot_completed)" = 1 ]; do sleep 5; done
[ -f "$DATA/hbota.log" ] && [ "$(stat -c %s "$DATA/hbota.log")" -gt 262144 ] && mv "$DATA/hbota.log" "$DATA/hbota.log.1"
exec setsid "$MODDIR/hbota" daemon >>"$DATA/hbota.log" 2>&1 </dev/null
