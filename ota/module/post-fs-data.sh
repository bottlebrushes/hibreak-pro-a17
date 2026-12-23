#!/system/bin/sh
# Runs before Android's services on every boot. In a trial boot, guard makes the old slot active again, so any
# reset returns to it, and the detached watcher accepts the update or restarts. Magisk waits for this script.
MODDIR=${0%/*}
LOG=/metadata/hbota/boot.log
umask 077
mkdir -p /metadata/hbota
chmod 700 /metadata/hbota
[ -f "$LOG" ] && [ "$(stat -c %s "$LOG")" -gt 65536 ] && mv "$LOG" "$LOG.1"
verdict=$("$MODDIR/hbota" guard 2>>"$LOG")
rc=$?
[ -n "$verdict" ] || [ $rc != 0 ] && echo "$(date '+%F %T') $(getprop ro.boot.slot_suffix) guard rc=$rc $verdict" >>"$LOG"
case "$verdict" in
  watch) setsid "$MODDIR/hbota" watch >>"$LOG" 2>&1 </dev/null & ;;
esac
