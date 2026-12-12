# Verified working Google Wallet setup

Recorded 2026-12-12. **Google Wallet tap to pay works on the owner's existing Bigme HiBreak Pro Android 17
installation and is in active use.** The owner explicitly confirmed both successful verification and continuing use.
This is an established outcome, not a hypothesis awaiting another test.

This document supersedes the earlier blanket statement that Wallet cannot work on this phone. It records the
working configuration, the attestation-bypass stack that produced it and the order that worked. It describes one
configured installation: a freshly flashed image still needs the stack below, and other banking apps are not covered.

## Outcome and evidence

The owner completed the final step after the assistant's connection dropped at bank verification.

The assistant directly observed, on 7 December 2026:

1. A fresh request in **1nikolas Play Integrity API Checker** returned **BASIC, DEVICE and STRONG**. Both the
   actual screen and the same request's JSON were checked.
2. Wallet enrollment for the selected Chase Visa reached the issuer's terms and then
   **"Your bank needs to verify it's you"**, instead of the earlier security rejection.
3. The owner subsequently confirmed verified tap-to-pay status and active use.

This records **enrollment and tap-to-pay readiness**, not an observed payment at a terminal. The final verification
method used by the owner was not observed.

## How the attestation bypass works

Play Integrity backs its device labels with key attestation. Keys generated in the TEE (or StrongBox) carry a
certificate chain rooted at Google's key-attestation root, and the attested record includes verified-boot state, the
verified boot key and hash, and OS/patch levels. An unlocked bootloader or a custom system normally changes those
values, so DEVICE/STRONG fail and Wallet refuses to set up tap to pay.

This installation keeps root and the unlocked bootloader. Three modules change what the checked apps see:

- **BreZygisk** provides the Zygisk API under Magisk, so Magisk's own Zygisk stays disabled and only one
  implementation is active.
- **PlayIntegrityFork (PIFork)** supplies a certified Pixel 6a build identity and properties to the checked processes.
- **TEESimulator** redirects key attestation for selected apps to an in-process reference KeyMint implementation. It
  signs with a keybox whose chain Google currently trusts and reports a verified-boot digest computed from the
  partitions.

The net effect is that a rooted, unlocked GSI attests like a locked, certified device. That is the "bypass": the
phone itself is still unlocked. The keybox is credential-like material, is required, and is not distributed here.

## Recorded software and configuration

These identify the components present in the successful installation, not an instruction to install their latest
versions. Source revisions are transcribed from the existing success record; they were not rebuilt or newly tested
for this commit.

| Component | Recorded version / revision |
| --- | --- |
| Hardware | Bigme HiBreak Pro B651, black-and-white e-ink model |
| System | Existing custom Android 17 installation, SDK37; owner identified the earlier Bigme Evolution mod as its base |
| Root | Magisk 31.1, versionCode31100; no KernelSU migration or kernel replacement |
| BreZygisk | Magisk-compatible original build554; `5e2b4bb385356730d1b89b49a3a44d7d9740c344` |
| PlayIntegrityFork | osm0sis v19; `a364a3079bdfbe4361de7df048fe94c1e2e8fa50` |
| TEESimulator | JingMatrix v4.0 canary76; `06f9f2ee11b86c5144a1f345f70f8fb23cae4493`, with the retained local boot-hash repair |
| Diagnostic app | 1nikolas Play Integrity API Checker, `gr.nikolasspyr.integritycheck`, versionCode22; owner reinstalled it from Google Play |
| SELinux | Enforcing in the recorded successful comparison |

Machine-readable non-secret provenance and recorded checksums: [wallet-success-provenance.json](wallet-success-provenance.json).

### PlayIntegrityFork identity and switches

Configuration file: `/data/adb/modules/playintegrityfix/custom.pif.prop`, published verbatim as
[wallet/pifork-custom.pif.prop](wallet/pifork-custom.pif.prop).

```text
FINGERPRINT=google/bluejay_beta/bluejay:CANARY/ZP11.261016.008/16754936:user/release-keys
DEVICE=bluejay          PRODUCT=bluejay_beta       MODEL=Pixel 6a
DEVICE_INITIAL_SDK_INT=32
SECURITY_PATCH=2026-11-05

spoofBuild=1
spoofProps=1
spoofProvider=0
spoofSignature=0
spoofVendingFinger=1
spoofVendingSdk=0
```

The embedded October16 build identifier is not the image's release date; existing official image metadata recorded a
November4 release timestamp. The successful run did not replace this fingerprint merely because its build identifier
looked older. An earlier Pixel 6a Android 17 fingerprint (`CP4A.261105.040.A1`) was in place before this one and is
not part of the winning configuration.

Recorded configuration SHA256:

```text
b26567ef4849da9a8215f68056658bb55b007bd4f22442873897bdda0c2d75f7
```

Recorded original `classes.dex` SHA256 (the file the winning run used):

```text
83c5ca09d9e86d49597a20f12832924500007e10e7c853b41b7ff63ec0070fcc
```

### TEESimulator configuration and local boot-hash repair

- Preserve the existing `/data/adb/teesim/config.json`, persistent state, harvested state and key-encryption inputs.
  This was **not a clean reinstall**. The retained configuration names four target apps.
- The credential was installed as `/data/adb/teesim/keybox-20261207-key67.xml` (root-owned, mode 0600) and the
  default profile's `keybox` pointer was set to that file name. The supplying thread verified the accepted reload:
  `POST /rescan` returned `{"ok":true,"uids":4}`, the daemon acknowledged `applied=1`, `failed=0`, and zero keys
  were re-rooted. The reload alone was not treated as proof of a passing verdict.
- The final configuration is published verbatim as [wallet/teesim-config.json](wallet/teesim-config.json)
  (683 bytes, SHA-256 `c13e370f93e9e0779284b0805667141c62195c490dfea5f02abd6dae5dcfe9d4`).
- The selected credential's leaf certificate was recorded as expiring **2026-12-16 06:14:28 UTC**. That is a
  historical validity bound, not a guarantee of lasting Google acceptance.
- **Local modification:** [wallet/teesimulator-06f9f2e-boot-hash-fix.patch](wallet/teesimulator-06f9f2e-boot-hash-fix.patch)
  changes `app/src/main/java/org/matrix/teesim/Harvester.kt`; the built file is published as
  [wallet/artifacts/teesim-daemon-boot-hash-fixed.dex](wallet/artifacts/teesim-daemon-boot-hash-fixed.dex)
  (2,694,072 bytes, SHA-256 `fdfa8059cc00d2bc2652361a43d97e6e2317519b8e63de43e388fa35a167a224`). The patch rejects
  the all-00 and all-FF 32-byte boot-hash sentinels and keeps the existing AVB-digest fallback, computed over the
  `vbmeta`, `boot`, `vbmeta_system` and `vbmeta_vendor` structs. It does **not** change the boot-key rules that pin
  the key-encryption key.
  - Recorded effective boot hash: `9378b4e84f909445df8535953d9c773e69cb777542e79f68ec0f2833949f0c5f`.
  - Build route: JDK 21, Gradle 9.8.0, `./gradlew --no-daemon --console=plain :app:dex` with Android SDK API 36 and
    build-tools 36.0.0.
  - Only `/data/adb/modules/teesim/classes.dex` is replaced; the native libraries and keybox are unchanged. The
    upstream module ZIP's dex is `90fdf7a41a58cc32b827ea8414c2eef987d66e453e54f22b337ddb411b113ba3`; the deployed
    file is the digest above.
  - The module's `module.prop` labels this as a local fix:
    `v4.0 (76-06f9f2e-release + local-boot-hash-fix)`.
  - An upstream module update can overwrite `/data/adb/modules/teesim/classes.dex`; re-apply the patch after one.

The published configuration is byte-identical to the on-device file: the 682-byte capture plus the recorded
keybox-pointer change reproduces the digest recorded at the time. It names four target apps (Play services, Play
Store, Wallet and the key-attestation sample app), keeps `mode: generation`, the 2026-11-05 patch levels and the
Pixel 6a/bluejay identity. The keybox contents are not part of it; the profile points at the installed keybox file
name.

## Setup, in the order that worked

### 0. Prerequisites

- This Android 17 image installed on the phone, with a bootloader-unlocked device and a Magisk-patched boot image
  (see [INSTALL.md](INSTALL.md); the release image does not include the modules below).
- adb with an authorised, root-capable shell.
- Module packages: [the recorded BreZygisk build](wallet/artifacts/BreZygisk-v1.0.0-1-1-5e2b4bb-release.zip),
  `PlayIntegrityFork-v19.zip` (341,951 B, SHA-256
  `83b4d5f32743805c5b5a69361d73b8ab9c095325e24f20711afa1abea837b58f`) and
  `TEESimulator-v4.0-76-06f9f2e-Release.zip` (18,160,200 B, SHA-256
  `eb9af65a50f44bb4c887aeee7a2c110988cd54835ce80667488d09957aa3b376`), the latter two from their pinned GitHub
  releases.
- Recorded payload digests: [wallet/SHA256SUMS](wallet/SHA256SUMS).
- A keybox XML you are entitled to use.
- The 1nikolas Play Integrity API Checker, installed from Google Play.

### 1. Preserve the existing installation

Keep Magisk, the existing ROM/kernel, accounts and Keystore state. Retain the rollback images and a module-state
backup before changing the stack. The recorded capture covered `boot_a`, `boot_b`, `init_boot_a` and `init_boot_b`,
with matching partition/phone-copy/Mac-copy hashes. Private module state stayed on the phone and is not published.

A future restore was not tested; the copies were verified as copies.

### 2. Magisk: one Zygisk implementation

Use Magisk 31.1. In Magisk's settings:

- **Disable built-in Zygisk** (BreZygisk provides it instead).
- **Enable Enforce DenyList.**
- The recorded DenyList contained Wallet (`com.google.android.apps.walletnfcrel`); it did not contain Play services
  (`com.google.android.gms`).

Check the stored settings:

```sh
adb shell su -c "magisk --sqlite \"SELECT key,value FROM settings WHERE key IN ('zygisk','denylist');\""
# key=zygisk|value=0
# key=denylist|value=1
```

### 3. Install BreZygisk

Build the module from the pinned source instead of using the labelled release ZIP:

```sh
git clone --recurse-submodules https://github.com/rrr333nnn333/BreZygisk.git
git -C BreZygisk checkout 5e2b4bb385356730d1b89b49a3a44d7d9740c344   # tag 554
git -C BreZygisk submodule update --init --recursive
make -C BreZygisk clean   NDK_PATH=<android-ndk-r29-beta1>
make -C BreZygisk release -j"$(nproc)" NDK_PATH=<android-ndk-r29-beta1>
```

The upstream Makefile pins NDK `29.0.13113456` (r29-beta1). The recorded build used a
`BreZygisk-v1.0.0-1-1-5e2b4bb-release.zip` with SHA-256
`1d82ae882589ee829aef39b6509ef05a50c931a0b25c54a7b4fc35bfe5793dfa`; it is published as
[wallet/artifacts/BreZygisk-v1.0.0-1-1-5e2b4bb-release.zip](wallet/artifacts/BreZygisk-v1.0.0-1-1-5e2b4bb-release.zip)
(504,136 bytes), so the source build can be skipped. The ZIP is unsigned: absent signing keys produce empty
`machikado.*` and `misaki.sig` files, and the installer verifies only presence plus SHA-256 sidecars. Install the ZIP
through the Magisk app (Magisk versionCode ≥ 26402). The installer rejects recovery installs and disables other
Zygisk module directories (`zygisksu`, `zygisknextsu`, `yukizygisk`, `onyxzygisk`, `brezygisk`) so only one
implementation is active. The built module installs as `rezygisk`.

After the reboot in step 6, verify the running implementation rather than the install result:

```sh
adb shell su -c 'ps -A | grep -E "zygisk|teesim"'
# zygisk-ptrace64 monitor, zygiskd64, zygiskd32, teesim
adb shell su -c 'for p in $(pidof zygote) $(pidof zygote64); do grep -i zygisk /proc/$p/maps; done'
```

Both zygotes showed the BreZygisk loader and the PIFork companion mappings. The module directory name `rezygisk`
does not mean a second implementation is active.

### 4. Install and configure PlayIntegrityFork

Install `PlayIntegrityFork-v19.zip` (341,951 bytes, SHA-256
`83b4d5f32743805c5b5a69361d73b8ab9c095325e24f20711afa1abea837b58f`; module `playintegrityfix`). If an Android 17
signature-hook experiment was tried earlier, restore the original `classes.dex` first; the winning run used the
original DEX with `spoofSignature=0`.

Copy [wallet/pifork-custom.pif.prop](wallet/pifork-custom.pif.prop) to
`/data/adb/modules/playintegrityfix/custom.pif.prop` and confirm the recorded SHA-256
`b26567ef4849da9a8215f68056658bb55b007bd4f22442873897bdda0c2d75f7`. The recorded application restarted
`com.google.android.gms.unstable` and `com.android.vending` on next use; the reboot below completes the switch.

### 5. Install TEESimulator and apply the local boot-hash fix

Install `TEESimulator-v4.0-76-06f9f2e-Release.zip` (18,160,200 bytes, SHA-256
`eb9af65a50f44bb4c887aeee7a2c110988cd54835ce80667488d09957aa3b376`; module `teesim`). Then, keeping the existing
data directory:

1. Deploy [the published `classes.dex`](wallet/artifacts/teesim-daemon-boot-hash-fixed.dex) (SHA-256
   `fdfa8059cc00d2bc2652361a43d97e6e2317519b8e63de43e388fa35a167a224`) to
   `/data/adb/modules/teesim/classes.dex`. To build it yourself, apply
   [the patch](wallet/teesimulator-06f9f2e-boot-hash-fix.patch) to the pinned source and run `:app:dex`. Leaving the
   upstream dex in place keeps the all-FF sentinel behavior and is not the recorded configuration.
2. Put the keybox XML at `/data/adb/teesim/keybox-20261207-key67.xml` (root-owned, mode 0600) and point
   `profiles.default.keybox` at that file name. Use another file name only if you change the pointer too; the
   keybox contents are credential material and are not published.
3. Copy [wallet/teesim-config.json](wallet/teesim-config.json) to `/data/adb/teesim/config.json` and confirm SHA-256
   `c13e370f93e9e0779284b0805667141c62195c490dfea5f02abd6dae5dcfe9d4`. It keeps `mode: generation`, the 2026-11-05
   patch levels, the Pixel 6a/bluejay identity and the recorded four-app target list.
4. Reload through the daemon's root-only control socket:

   ```sh
   adb shell su -c '/data/adb/teesim/teesim-uds /data/adb/teesim/admin.sock POST /rescan "$(cat /data/adb/teesim/admin.token)"'
   # {"ok":true,"uids":4}
   ```

   The daemon log then recorded `Control: ack epoch=… ok=true applied=1 failed=0` and
   `ReAttest: 0 pre-existing target key(s) to re-root over … uid(s)`. The `uids` value is the target count; the
   recorded run reported four.

Do not delete protected keys or wipe Play services/Wallet data as part of this step. The successful sequence did
neither.

### 6. Reboot once, with the configuration unchanged

This was the last controlled change before the checker passed. A read-only query first found no existing APP keys
with ATTEST_KEY purpose across all lifecycle states, a conservative preflight against the pinned daemon's startup
purge selector.

1. Reboot once.
2. Wait for boot completion and verify the boot ID changed
   (`adb shell cat /proc/sys/kernel/random/boot_id`).
3. Unlock normally with the owner's PIN, entered privately.
4. Dismiss the USB-mode sheet without changing the USB mode.
5. Verify BreZygisk/PIF start-up, the TEESimulator/Keystore processes, the Magisk settings and SELinux.

```sh
adb shell getenforce        # Enforcing
adb shell su -c "magisk --sqlite \"SELECT key,value FROM settings WHERE key IN ('zygisk','denylist');\""
adb shell su -c 'ps -A | grep -E "zygisk|teesim"'
```

### 7. Accept the checker result

Open `gr.nikolasspyr.integritycheck` and press **CHECK once** after the reboot. The observed response was:

```text
Request timestampMillis: 1796620886293
App recognition: PLAY_RECOGNIZED
Licensing: LICENSED
SDK version: 37

MEETS_BASIC_INTEGRITY
MEETS_DEVICE_INTEGRITY
MEETS_STRONG_INTEGRITY
```

The screen showed three green checks. The same request's JSON was inspected without issuing another request.

Before this reboot the same app still returned BASIC only, while a separate Play Store diagnostic returned all
three labels. The Store result was not counted as satisfying the acceptance requirement. The reboot was the last
controlled change; which cache, process restart or backend state changed was not isolated. Read the sequence as
"this reboot completed the setup", not "a reboot is always required or sufficient".

### 8. Enroll the card and complete issuer verification

With the passing stack untouched, the observed wallet sequence was:

1. Open Wallet.
2. **Add to Wallet → Payment card**.
3. Choose the saved card (recorded as the Chase Visa ending 2799).
4. Enter its security code privately.
5. Use **More**, then **Save and continue**.
6. Read and accept the issuer's digital-wallet terms. The recorded Chase terms stated no additional fee for adding
   or using the card in a wallet.
7. Reach **"Your bank needs to verify it's you."**

The form was submitted once; an earlier Back action had cancelled an unsubmitted form, so reopening it was UI
recovery, not a second submitted enrollment. Chase offered SMS and email verification. The Mac disconnected while
email was being selected, before Continue was pressed to request a code. The owner subsequently completed
verification privately and confirmed tap to pay. The owner's verification channel was **not recorded**.

## What was not part of the winning configuration

Do not add these because they appeared earlier in the investigation:

- No KernelSU migration, kernel compilation/replacement or ROM reflash.
- No AlwaysStrong, Specter, Tricky Addon, HMA-OSS or TEESimulator-RS migration. The `tricky_store` module (Tricky
  Store OSS) was present but disabled at cutover; the working stack did not use it.
- No legacy `spoofVendingSdk=1` route.
- No retained experimental Android17 signature-hook DEX. That trial returned BASIC only and was rolled back to the
  original DEX and `spoofSignature=0` before the successful reboot.
- No factory reset, Play services/Wallet data wipe or deliberate deletion of existing protected keys.
- No claim that a generic Play Store STRONG result alone proves Wallet activation.

## Limits, maintenance and risks

- **Keybox:** this setup depends on a keybox Google currently trusts. Revocation or expiry breaks it; the recorded
  leaf certificate expired 2026-12-16 06:14:28 UTC. Keep a replacement path in mind, but do not rotate a working
  keybox merely to test another one.
- **Module updates:** re-apply the TEESimulator boot-hash patch after any update that replaces `classes.dex`. Keep the
  existing simulator state and key-encryption inputs when updating.
- **Fingerprint and verdicts:** Google can change acceptance at any time. A newer fingerprint, module or device
  identity is not automatically better than the pinned combination.
- **Preservation evidence:** after the reboot and checker request, all 77 pre-existing protected keys kept identical
  recorded metadata and algorithm metadata; all four accounts remained (three Google, one Duolingo); recorded
  module/configuration and SELinux-policy hashes were unchanged. The Store regenerated its permitted diagnostic
  alias and GMS added one AES key, giving 79 total, so the database was not claimed byte-identical. Metadata
  equality is not proof of every key's cryptographic usability.
- **Not recorded:** a new preservation snapshot after the owner's final issuer verification and a separately
  instrumented terminal payment. These omissions do not negate the owner's confirmed working outcome.
- **Not claimed:** universal compatibility, permanent Google acceptance, or a bit-for-bit match between this
  configured installation and a freshly flashed public release image.

## Existing ROM build and installation documentation

The ROM source, manifests and scripts remain in their existing canonical locations:

- [Build documentation](../source/README.md)
- [Pinned source manifest](../source/rom/manifests/pinned-20261111.xml)
- [Local manifest](../source/rom/manifests/hibreak-a17.xml)
- [Existing build script](../source/rom/build.sh)
- [Installation guide](INSTALL.md)
- [Rollback guide](ROLLBACK.md)
- [Existing release and checksums](https://github.com/bottlebrushes/hibreak-pro-a17/releases/tag/v17.0-hibreak.1)

These are references, not instructions to reflash the working phone. They cover the ROM; the Wallet modules above
are installed on top of it through Magisk. No scripts or releases were changed by this documentation update.

## Evidence index

Published with this record (non-secret allowlist):

- [wallet-success-provenance.json](wallet-success-provenance.json) — versions, revisions, checksums, settings.
- [wallet/SHA256SUMS](wallet/SHA256SUMS) — digests of every payload under `wallet/`.
- [wallet/pifork-custom.pif.prop](wallet/pifork-custom.pif.prop) — the exact PIFork configuration.
- [wallet/teesim-config.json](wallet/teesim-config.json) — the exact TEESimulator configuration.
- [wallet/teesimulator-06f9f2e-boot-hash-fix.patch](wallet/teesimulator-06f9f2e-boot-hash-fix.patch) — the local
  boot-hash repair.
- [wallet/artifacts/teesim-daemon-boot-hash-fixed.dex](wallet/artifacts/teesim-daemon-boot-hash-fixed.dex) — the
  built patched daemon dex.
- [wallet/artifacts/BreZygisk-v1.0.0-1-1-5e2b4bb-release.zip](wallet/artifacts/BreZygisk-v1.0.0-1-1-5e2b4bb-release.zip)
  — the recorded BreZygisk build.
- [wallet/brezygisk-original554-build.txt](wallet/brezygisk-original554-build.txt) — the recorded source build,
  toolchain and artifact hash.

The raw audit artifacts remain in the private evidence workspace (not this repository), under
`wallet-audit/execution-20261120T045558Z/`:

- `r1-controlled-reboot-receipt.json` — the single reboot and boot-ID change.
- `r1-reboot-startup-preflight.json` — startup key-preservation preflight.
- `r1-reboot-injection.json` — actual loader/zygote state and Magisk settings.
- `r1-reboot-checker-result.json` — fresh three-pass UI and response JSON.
- `r1-reboot-preservation.json` — metadata/account/configuration comparisons and limits.
- `r1-reboot-final.json` — snapshot after the successful checker request.
- `r1-post-reboot-wallet-before.json` — pre-enrollment snapshot.
- `r1-post-reboot-wallet-issuer-verification.json` — progression to issuer verification.

The final tap-to-pay confirmation is the owner's message in the source conversation. The longer historical
investigation is in its private `bigme-wallet-preflight.md` evidence ledger; its earlier failure and
connection-blocker entries predate that confirmation.

## Publication boundary

This is a sanitized record plus the operational instructions needed to rebuild the stack. The allowlist is this
document, the payloads and text files under `wallet/` (including the two build artifacts and their checksum
manifest), the provenance JSON, and documentation links/status corrections. PINs, card details, verification codes,
account data, keyboxes/private keys, Keystore databases, device-specific provisioning, personal logs and binary
backups are excluded. The original workspace was not copied into Git beyond that allowlist.
