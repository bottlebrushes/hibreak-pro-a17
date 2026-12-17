#!/system/bin/sh
MODDIR=${0%/*}
JAR="$MODDIR/hibreak-data-sync.jar"
IMS_APK="/system/priv-app/MtkImsService/MtkImsService.apk"
LOGFILE="/data/adb/hibreakdatasync.log"
SETTINGS_FILE="/data/system/users/0/settings_global.xml"

log_msg() {
  ts=$(date "+%Y-%m-%d %H:%M:%S" 2>/dev/null || echo "boot")
  echo "$ts $1" >> "$LOGFILE"
  log -t HibreakDataSync "$1" 2>/dev/null || true
}

read_flag() {
  key="$1"
  val=$(settings get global "$key" 2>/dev/null | tr -d "\r\n")
  if [ "$val" = "0" ] || [ "$val" = "1" ]; then
    echo "$val"
  else
    echo ""
  fi
}

get_rild_pid() {
  for p in mtkfusionrild mtkrild rild; do
    pid=$(pidof "$p" 2>/dev/null | awk "{print \$1}")
    if [ -n "$pid" ]; then
      echo "$pid"
      return
    fi
  done
  echo "0"
}

if [ -f "$LOGFILE" ]; then
  tail -n 100 "$LOGFILE" > "$LOGFILE.tmp" 2>/dev/null && mv "$LOGFILE.tmp" "$LOGFILE" || true
fi

i=0
while [ "$(getprop sys.boot_completed)" != "1" ] && [ "$i" -lt 120 ]; do
  sleep 1
  i=$((i + 1))
done

if [ ! -f "$JAR" ] || [ ! -f "$IMS_APK" ]; then
  log_msg "ERROR missing jar or MtkImsService.apk; exiting"
  exit 1
fi

log_msg "started pid=$$"

last_synced=""
last_mtime=""

while true; do
  if [ -f "$MODDIR/disable" ] || [ -f "$MODDIR/remove" ]; then
    log_msg "module disabled/removed; exiting"
    exit 0
  fi

  sim0=$(getprop gsm.sim.state | cut -d, -f1)
  if [ "$sim0" != "READY" ] && [ "$sim0" != "LOADED" ]; then
    if [ -n "$last_synced" ]; then
      log_msg "sim0=$sim0; clearing cached sync state"
      last_synced=""
      last_mtime=""
    fi
    sleep 1
    continue
  fi

  rild_pid=$(get_rild_pid)
  [ -n "$rild_pid" ] || rild_pid="0"
  mtime=$(stat -c %Y "$SETTINGS_FILE" 2>/dev/null || echo "0")

  if [ -z "$last_synced" ] || [ "$mtime" != "$last_mtime" ] || [ "${last_synced%%:*}" != "$rild_pid" ]; then
    sub=$(settings get global multi_sim_data_call 2>/dev/null | tr -d "\r\n")
    case "$sub" in
      ""|*[!0-9]*) sub="" ;;
    esac

    data=""
    roam=""
    if [ -n "$sub" ]; then
      data=$(read_flag "mobile_data$sub")
      roam=$(read_flag "data_roaming$sub")
    fi
    [ -n "$data" ] || data=$(read_flag "mobile_data")
    [ -n "$roam" ] || roam=$(read_flag "data_roaming")
    [ -n "$data" ] || data="0"
    [ -n "$roam" ] || roam="0"

    key="$rild_pid:$data:$roam"
    if [ "$key" != "$last_synced" ]; then
      out=$(CLASSPATH="$JAR:$IMS_APK" timeout 5 app_process /system/bin HibreakDataSync "$data" "$roam" 2>&1)
      rc=$?
      if [ "$rc" -eq 0 ]; then
        last_synced="$key"
        last_mtime="$mtime"
        log_msg "OK sim0=$sim0 sub=${sub:-default} rild=$rild_pid data=$data roam=$roam ($out)"
      else
        log_msg "RETRY rc=$rc sim0=$sim0 sub=${sub:-default} rild=$rild_pid data=$data roam=$roam ($out)"
        sleep 3
        continue
      fi
    else
      last_mtime="$mtime"
    fi
  fi

  sleep 2
done
