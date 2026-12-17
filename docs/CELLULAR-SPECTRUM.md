# Verified working cellular data, VoLTE and MMS on Android 17 (Spectrum Mobile / Verizon MVNO)

Recorded 2026-12-16. **LTE mobile data (IPv4 + IPv6), VoLTE/IMS registration (outbound + inbound ringing), and MMS
(`VZWAPP`) are verified working on the Bigme HiBreak Pro B651 running this Android 17 Evolution X GSI on Spectrum
Mobile (Verizon MVNO, PLMN `311480`, GID `BA01490000000000`).**

This document records the four MediaTek/Android 17 GSI gaps that prevented VoLTE and mobile data from working out of
the box, the reversible Magisk modules and APN alignment that resolve them, the SIM-tray orientation requirement,
verification checks, and full rollback commands.

> **Scope and limits.** Tested on one HiBreak Pro B651 (`CP2A.260605.016`, stock Android 12 / VNDK 31 vendor
> `Bigme/HiBreak/Smartphone:12/SP1A.210812.016/1769762323`, Magisk-rooted boot image) on Spectrum Mobile.
> Outbound VoLTE call establishment, inbound VoLTE ringing, LTE IPv4/IPv6 internet, and MMS PDN activation were
> verified; two-way voice audio quality on the swapped SIM has not been independently logged here. None of these
> steps modify modem firmware, `nvram`, `nvdata`, `nvcfg`, or `protect*` partitions.

---

## Verified outcome (2026-12-16)

With Wi-Fi off (`wifi_on=0`) on Slot 1 (`gsm.sim.state=LOADED,ABSENT`):

| Function | Observed state |
| --- | --- |
| LTE registration | `mVoiceRegState=0(IN_SERVICE)`, `mDataRegState=0(IN_SERVICE)`, `LTE` with carrier aggregation, `mDataConnectionState=2` |
| Mobile data (`VZWINTERNET`) | `ccmni0` connected and `VALID` on the first attempt (zero `+CME ERROR: 5752` retries), dual-stack IPv4 + IPv6, MTU `1428` |
| Live IPv4 connectivity | `ping -c 3 1.1.1.1` → 3/3 received, 0% loss, `25.7 ms` avg |
| Live IPv6 connectivity | `ping6 -c 2 2606:4700:4700::1111` → 2/2 received, 0% loss, `31.5 ms` avg |
| VoLTE / IMS (`IMS`) | `ccmni1` connected and `VALID` (IPv6, `MMTEL`), SIP registered (`VZIMS.COM:5070`); outbound `*86` reached `ACTIVE` and inbound call reached Telecom `SET_RINGING` |
| MMS (`VZWAPP`) | `ccmni2` connected (IPv4) |
| Modem data-sync daemon | `hibreakdatasync` auto-started at boot, synced `data=1 roam=0` to `IMtkRadioEx/mtkAssist1` before radio-on (`OK`) |

---

## Root causes on Android 17 GSI + stock Android 12 MTK vendor

Four distinct gaps separated Bigme's stock firmware from a working cellular stack on Android 17:

1. **No MediaTek IMS service in the GSI (`mtkims`).**
   Verizon/Spectrum is LTE/VoLTE-only (no 3G fallback). The GSI does not ship MediaTek's Android 12 IMS service
   (`MtkImsService.apk`) or the persistent IMS availability override properties (`persist.dbg.volte_avail_ovr=1`,
   `persist.dbg.wfc_avail_ovr=1`, `persist.dbg.allow_ims_off=1`, `persist.vendor.vilte_support=0`).

2. **Android 17 removed `TelephonyMetrics` (`hibreakmetrics`).**
   When the stock Android 12 `MtkImsService.apk` runs on Android 17, it crashes with `NoClassDefFoundError` for
   `com.android.internal.telephony.metrics.TelephonyMetrics` (five diagnostic counter methods removed after Android
   12). Supplying those five no-op methods through the APK's already-declared optional shared library
   `com.mediatek.ims.legacy` fixes the crash without touching or re-signing the vendor APK.

3. **TrebleDroid's `AT+EAIC=3` patch breaks incoming VoLTE calls (`hibreakeaic2`).**
   During early boot (`post-fs`), `/system/bin/rw-system.sh` copies `/vendor/lib64/libmtk-ril.so` to tmpfs
   (`/mnt/phh/_vendor_lib64_libmtk-ril.so`), patches `AT+EAIC=2` to `AT+EAIC=3`, and bind-mounts it. On the B651
   vendor RIL, `AT+EAIC=3` causes incoming VoLTE calls to terminate with `+ECPI` invalid parameters and never ring.
   A hash-guarded Magisk `post-fs-data.sh` module restores `AT+EAIC=2` in tmpfs before `mtkfusionrild` starts
   (`class main`), leaving the `/vendor` partition untouched.

4. **Missing MediaTek mobile-data sync bridge (`hibreakdatasync`).**
   Android 17 toggles mobile data through Radio DATA HAL `setUserDataEnabled`, which the Android 12 MediaTek RIL
   rejects with `setUserDataEnabled not supported on service DATA < 2.4`. On stock Bigme firmware,
   `/system_ext/priv-app/MtkTelephonyAssist/MtkTelephonyAssist.apk` mirrors Android's Mobile Data and Data Roaming
   flags to the modem over HIDL `vendor.mediatek.hardware.mtkradioex@3.0::IMtkRadioEx/mtkAssist1` via:
   ```java
   syncDataSettingsToMd(serial, [dataEnabled, roamingEnabled, -2, -2, -2])
   ```
   Without that sync, the modem leaves mobile data disabled internally and rejects every `VZWINTERNET` request
   locally in a few milliseconds with `+CME ERROR: 5752` (`VZW_DATA_NOT_ALLOWED`).

In addition, two carrier-side operational details matter on Spectrum Mobile / Verizon MVNOs:

5. **Spectrum APN profiles and network defaults.**
   The native Spectrum rows (`numeric=311480`, `carrier_id=2126`, `mvno_type=gid`,
   `mvno_match_data=BA01490000000000`) — especially `IMS` (`ia,ims`, profile `2`) and `VZWINTERNET`
   (`default,supl,dun`) — must be active and aligned with a stock Spectrum configuration (`authtype=-1`, `mtu=1428`,
   `bearer_bitmask=0`, `network_type_bitmask=0`, `modem_cognitive=1`, `mobile_data_always_on=0`, `data_roaming=0`).

6. **Physical SIM tray orientation (Slot 1 vs Slot 2).**
   The HiBreak Pro has **one double-sided SIM tray** holding two nano-SIMs:
   - **Underside face** = **Slot 1 (`SIM1`)** → Android reports `gsm.sim.state=LOADED,ABSENT`
   - **Top face** = **Slot 2 (`SIM2`)** → Android reports `gsm.sim.state=ABSENT,LOADED`

   On Spectrum Mobile / Verizon, putting an active SIM on the wrong face (`SIM2`, which carries Slot 2's separate
   IMEI) caused a network-initiated PDN disconnect (`+CGEV: NW PDN DEACT 0`) after ~50 seconds and temporary
   `SERVICE_OPTION_NOT_SUBSCRIBED` (ESM Cause 33) data throttling even after moving the SIM back to a stock phone
   until the line recovered. Always verify `LOADED,ABSENT` while Airplane Mode is ON before letting the radio
   register.

---

## Published modules and files

All non-proprietary module source files, shell scripts, and verified JARs are in [`docs/cellular/`](cellular/) with
checksums in [`docs/cellular/SHA256SUMS`](cellular/SHA256SUMS).

| Module | Path in repo | Purpose | Proprietary binary? |
| --- | --- | --- | --- |
| `mtkims` | *(not redistributed)* | MediaTek Android 12 `MtkImsService.apk` (`SHA-256 026795ae3c031b59e64d1cf9e87df0098e33d7a758e7ccb7eeddd5a269a3c4f1`) | Yes — provide your own `ims-mtk-s.apk` |
| `hibreakmetrics` | [`docs/cellular/hibreakmetrics/`](cellular/hibreakmetrics/) | No-op `TelephonyMetrics` optional library (`com.mediatek.ims.legacy`) so Android 12 `MtkImsService.apk` runs on Android 17 | No (Apache-2.0 stub + compiled JAR) |
| `hibreakeaic2` | [`docs/cellular/hibreakeaic2/`](cellular/hibreakeaic2/) | Hash-guarded `post-fs-data.sh` reversing PHH's `AT+EAIC=3` patch back to `AT+EAIC=2` in tmpfs for incoming VoLTE ringing | No (script only; patches device's own `/vendor/lib64/libmtk-ril.so` in tmpfs) |
| `hibreakdatasync` | [`docs/cellular/hibreakdatasync/`](cellular/hibreakdatasync/) | Mirrors Android's `mobile_data` and `data_roaming` flags to `IMtkRadioEx/mtkAssist1` via `syncDataSettingsToMd` | No (Apache-2.0 source + `service.sh` + compiled JAR) |

### Building the JARs from source

Both JARs under `docs/cellular/` were compiled with OpenJDK 17 and Android SDK `d8 --min-api 31` (using Android SDK
`android.jar` API 31+):

```sh
# 1. hibreak-telephony-metrics.jar
mkdir -p build-metrics/classes build-metrics/dex
javac --release 11 -d build-metrics/classes docs/cellular/hibreakmetrics/TelephonyMetrics.java
d8 --min-api 31 --output build-metrics/dex build-metrics/classes/com/android/internal/telephony/metrics/TelephonyMetrics.class
(cd build-metrics/dex && zip -0 -q ../hibreak-telephony-metrics.jar classes.dex)

# 2. hibreak-data-sync.jar
mkdir -p build-datasync/classes build-datasync/dex
javac --release 11 -d build-datasync/classes docs/cellular/hibreakdatasync/HibreakDataSync.java
d8 --min-api 31 --output build-datasync/dex build-datasync/classes/HibreakDataSync.class
(cd build-datasync/dex && zip -0 -q ../hibreak-data-sync.jar classes.dex)
```

Verify checksums of the published files:

```sh
(cd docs/cellular && sha256sum -c SHA256SUMS)
```

---

## Step-by-step setup

### Prerequisites

- HiBreak Pro B651 running the Android 17 GSI with Magisk root and `adb` authorized.
- **No SIM inserted yet** (or **Airplane Mode ON** before inserting any SIM).
- `mtkims` Magisk module already installed at `/data/adb/modules/mtkims/system/priv-app/MtkImsService/MtkImsService.apk`
  (Android 12 MediaTek IMS APK) along with the standard TrebleDroid IMS properties:
  ```sh
  adb shell su -c '
    setprop persist.dbg.volte_avail_ovr 1
    setprop persist.dbg.wfc_avail_ovr 1
    setprop persist.dbg.allow_ims_off 1
    setprop persist.vendor.vilte_support 0
  '
  ```

### 1. Install `hibreakmetrics`, `hibreakeaic2`, and `hibreakdatasync`

Push the three module directories from `docs/cellular/` to a staging folder and install them under
`/data/adb/modules/` with correct ownership and SELinux contexts:

```sh
adb shell 'mkdir -p /data/local/tmp/cellular-stage'
adb push docs/cellular/hibreakmetrics /data/local/tmp/cellular-stage/
adb push docs/cellular/hibreakeaic2 /data/local/tmp/cellular-stage/
adb push docs/cellular/hibreakdatasync /data/local/tmp/cellular-stage/

adb shell su -c '
  set -e
  for m in hibreakmetrics hibreakeaic2 hibreakdatasync; do
    rm -rf "/data/adb/modules/$m"
    cp -R "/data/local/tmp/cellular-stage/$m" "/data/adb/modules/$m"
    rm -f "/data/adb/modules/$m"/*.java
    chown -R 0:0 "/data/adb/modules/$m"
    find "/data/adb/modules/$m" -type d -exec chmod 0755 {} \;
    find "/data/adb/modules/$m" -type f -exec chmod 0644 {} \;
    chcon -R u:object_r:system_file:s0 "/data/adb/modules/$m"
  done
  chmod 0755 /data/adb/modules/hibreakeaic2/post-fs-data.sh
  chmod 0755 /data/adb/modules/hibreakdatasync/service.sh
  /data/adb/magisk/busybox sh -n /data/adb/modules/hibreakeaic2/post-fs-data.sh
  /data/adb/magisk/busybox sh -n /data/adb/modules/hibreakdatasync/service.sh
  rm -rf /data/local/tmp/cellular-stage
'
```

> **Note on `hibreakeaic2`:** `post-fs-data.sh` is intentionally hash-guarded to ROM build `CP2A.260605.016` and
> vendor `libmtk-ril.so` SHA-256 `da0a8c78a938f1798730845f587d00651b82a263b242a212610981c69887f724` (patched by PHH)
> → `bdef66e65832bfc63879e5e89e683ee458c1622055c4c2acbd6abf7b3ada570d` (stock `AT+EAIC=2`). On a different ROM build
> or vendor revision, it exits `0` safely without touching the library; inspect `strings` and byte offset on your
> build before adapting it.

### 2. Align Spectrum APN profiles and network defaults

Ensure the four native Spectrum (`numeric=311480`, `carrier_id=2126`, GID `BA01490000000000`) rows match a working
stock Spectrum device (`authtype=-1`, `mtu=1428`, `bearer_bitmask=0`, `network_type_bitmask=0`, `edited=0`):

```sh
adb shell su -c '
  content update --uri content://telephony/carriers \
    --bind authtype:i:-1 --bind bearer_bitmask:i:0 --bind network_type_bitmask:i:0 \
    --bind mtu:i:1428 --bind edited:i:0 \
    --where "numeric=\"311480\" AND carrier_id=2126 AND apn IN (\"VZWADMIN\",\"VZWAPP\",\"VZWINTERNET\",\"IMS\")"
  settings put global mobile_data_always_on 0
  settings put global data_roaming 0
'
```

Expected Spectrum rows:

| Name | APN | Type | Protocol / Roaming | Profile ID | Auth | MTU | Masks | Modem cognitive |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| Spectrum | `VZWADMIN` | `fota` | `IPV4V6` / `IP` | `3` | `-1` | `1428` | `0` | `1` |
| Spectrum | `VZWAPP` | `cbs,mms` | `IPV4V6` / `IP` | `4` | `-1` | `1428` | `0` | `1` |
| Spectrum | `VZWINTERNET` | `default,supl,dun` | `IPV4V6` / `IP` | `0` | `-1` | `1428` | `0` | `1` |
| Spectrum IMS | `IMS` | `ia,ims` | `IPV4V6` / `IPV6` | `2` | `-1` | `1428` | `0` | `1` |

### 3. Reboot and verify modules before inserting the SIM

```sh
adb reboot
adb wait-for-device
```

After unlock, confirm all three modules initialized cleanly:

```sh
adb shell su -c '
  # 1. hibreakeaic2 active in mapped libmtk-ril.so
  strings /vendor/lib64/libmtk-ril.so | grep -E "^AT\+EAIC=[23]$"
  # Expected: AT+EAIC=2

  # 2. MtkImsService running (hibreakmetrics prevented TelephonyMetrics crash)
  pidof com.mediatek.ims

  # 3. hibreakdatasync daemon running and HIDL assist reachable
  ps -ef | grep hibreakdatasync | grep -v grep
  CLASSPATH=/data/adb/modules/hibreakdatasync/hibreak-data-sync.jar:/system/priv-app/MtkImsService/MtkImsService.apk \
    app_process /system/bin HibreakDataSync check
  # Expected: assist-ready
  tail -n 10 /data/adb/hibreakdatasync.log
'
```

### 4. Insert the SIM safely into Slot 1 (Airplane Mode ON first)

1. Turn **Airplane Mode ON** on the HiBreak Pro (`adb shell cmd connectivity airplane-mode enable`).
2. Place the Spectrum nano-SIM on the **underside (`SIM1`) face** of the double-sided tray (leave the top/`SIM2`
   face empty) and insert the tray.
3. While **Airplane Mode is still ON**, verify Android sees **Slot 1** and check the subscription ID:
   ```sh
   adb shell '
     echo AIR=$(settings get global airplane_mode_on)
     echo SIM=$(getprop gsm.sim.state)
     echo SUB=$(settings get global multi_sim_data_call)
   '
   ```
   Confirm `AIR=1` and `SIM=LOADED,ABSENT`. If `SIM=ABSENT,LOADED`, the SIM is on the Slot 2 face — eject the tray
   and flip the SIM to the opposite face while Airplane Mode stays ON.
4. Match per-subscription roaming to `0` and pre-arm mobile data to `1` **while Airplane Mode is still ON** so
   `hibreakdatasync` syncs `data=1, roam=0` to the modem *before* the radio powers up (eliminates any startup
   `CME 5752` race):
   ```sh
   SUB=$(adb shell settings get global multi_sim_data_call | tr -d '\r\n')
   adb shell "settings put global data_roaming${SUB} 0 && settings put global mobile_data${SUB} 1"
   sleep 4
   adb shell su -c 'tail -n 5 /data/adb/hibreakdatasync.log'
   ```
   Confirm the last log line prints `OK sim0=LOADED sub=<SUB> rild=<pid> data=1 roam=0`.
5. Turn **Airplane Mode OFF** (and Wi-Fi OFF to test cellular data directly).

### 5. Verify live connectivity

```sh
adb shell '
  ip -br addr | grep ccmni | grep -v DOWN
  dumpsys telephony.registry | grep -E "mServiceState=|mDataConnectionState" | head -n 4
  ping -c 3 -W 3 1.1.1.1
  ping6 -c 2 -W 3 2606:4700:4700::1111
'
```

Expected: `ccmni0` (`VZWINTERNET`, IPv4 + IPv6) and `ccmni1` (`IMS`, IPv6) up, `mDataConnectionState=2`, `0%` loss
on both IPv4 and IPv6 pings, and zero `+CME ERROR: 5752` lines in `logcat -b radio -d`.

---

## Rollback

Every change is cleanly reversible without reflashing or wiping data:

1. **Disable or remove the three Magisk modules** and reboot:
   ```sh
   adb shell su -c '
     touch /data/adb/modules/hibreakdatasync/disable \
           /data/adb/modules/hibreakeaic2/disable \
           /data/adb/modules/hibreakmetrics/disable
   '
   adb reboot
   ```
   To remove permanently instead of disabling:
   ```sh
   adb shell su -c '
     rm -rf /data/adb/modules/hibreakdatasync \
            /data/adb/modules/hibreakeaic2 \
            /data/adb/modules/hibreakmetrics \
            /data/adb/hibreakdatasync.log
   '
   adb reboot
   ```
2. **Restore original Spectrum APN column defaults** (if desired):
   ```sh
   adb shell su -c '
     content update --uri content://telephony/carriers \
       --bind authtype:i:0 --bind bearer_bitmask:i:685831 --bind network_type_bitmask:i:684935 \
       --bind mtu:i:0 --bind edited:i:0 \
       --where "numeric=\"311480\" AND carrier_id=2126 AND apn IN (\"VZWADMIN\",\"VZWAPP\",\"VZWINTERNET\")"
     content update --uri content://telephony/carriers \
       --bind authtype:i:0 --bind bearer_bitmask:i:663552 --bind network_type_bitmask:i:659456 \
       --bind mtu:i:0 --bind edited:i:0 \
       --where "numeric=\"311480\" AND carrier_id=2126 AND apn=\"IMS\""
     settings put global mobile_data_always_on 1
     settings put global data_roaming 1
   '
   ```
