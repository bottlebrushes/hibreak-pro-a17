# Updates over Wi-Fi

`hbota` installs signed system and app updates on a rooted HiBreak Pro (B651) without a computer.

**Status:** app updates work on a phone. System updates have only been rehearsed on image files (see Tests).

## How a system update works

1. `publish-ota.sh` runs `offline-check.sh`, splits `system.img` into content-defined chunks, stores the ones no
   earlier release has, and signs a manifest (Ed25519).
2. The phone marks its inactive slot unbootable, then fills that slot's `system` with chunks from the running system
   and downloads the rest. It copies `vendor` and the running (Magisk-patched) `boot` image. Everything is read back
   from storage and compared with the signed SHA-256.
3. The restart is a trial. `post-fs-data.sh` makes the old slot active again first, so any crash, hang or forced
   restart returns to it. The new slot is kept once Android has started, stayed up for three minutes, and cellular is
   back if it worked before.
4. If the new slot fails before that script runs, the bootloader uses up its tries and falls back. The copied `boot`
   image carries `androidboot.init_fatal_reboot_target=shell`, because init would otherwise stop in recovery.

Android also rolls `/data` back when a trial boot never completes (vold's f2fs checkpoint).

App updates are installed with `pm`. If the app does not stay running, its previous APK is put back.

## One-time cost

Two system images only fit in `super` without Bigme's `product_a` and `system_ext_a`, which this ROM never mounts.
They are only removed when `config.json` has `"drop_stock": true`. **Going back to Bigme's firmware then needs your own
backup of them.** A slot holds at most 5,760,557,056 bytes. Preloader, `lk`, `tee` and the modem are never written.

## Hosting

The feed is static files; `hbota serve` serves them, and any other server must support HTTP range requests. Development images trust any USB computer
(`ro.adb.secure=0`), so do not publish them; use a private network. The signing key can install software as root on
every phone that trusts it: keep it out of Git and backups you do not control.

## Build

`ota/build-module.sh OUT.zip` makes the Magisk module. It does nothing until `/data/adb/hbota/config.json` exists:

```json
{"feed": "https://...", "public_key": "...", "drop_stock": false, "restart": "tap"}
```

The phone wakes itself at 02:00 and installs updates until 05:00 if it is charging, on Wi-Fi and not in use. The
module's Action button does the same at once. With `"restart": "tap"` a prepared system update waits for that button;
with `"restart": "night"` the phone restarts into it by itself. After such a restart, apps that need the first unlock
stay silent until the phone is unlocked.

## Tests

`go test ./...` loses power at every write of two consecutive updates and checks that the phone still starts.
`cmd/rehearse` runs a full-size update on image files.
