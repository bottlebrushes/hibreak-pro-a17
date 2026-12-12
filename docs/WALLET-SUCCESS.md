# Verified working Wallet setup: historical record

Recorded 2026-12-12. **Google Wallet tap to pay works on the owner's existing Bigme HiBreak Pro Android 17 setup and is in active use.** The owner explicitly confirmed both successful verification and continuing use. This is an established outcome, not a hypothesis awaiting another test.

This document supersedes the earlier blanket statement that Wallet cannot work on this phone. It describes one configured installation; it does not claim that a freshly flashed release image has the same outcome without further setup, or that every banking app is supported.

## Scope

Documentation and preservation only. No new builds, tests, integrity requests, enrollment attempts, device modifications or reboots were performed for this documentation change. Programmatic replication and additional validation are separate future tasks, not prerequisites for recording this success.

This is a sanitized historical record, not an attestation-bypass installation guide. Credential material, targeting recipes, identity-spoofing settings and operational attestation modifications are not distributed here.

## Recorded software inventory

These identify the components present in the successful installation, not an instruction to install their latest versions. Source revisions are transcribed from the existing success record; they were not rebuilt or newly tested for this commit.

| Component | Recorded version / revision |
| --- | --- |
| Hardware | Bigme HiBreak Pro B651, black-and-white e-ink model |
| System | Existing custom Android 17 installation, SDK37; owner identified the earlier Bigme Evolution mod as its base |
| Root | Magisk 31.1, versionCode31100; no KernelSU migration or kernel replacement |
| BreZygisk | Magisk-compatible original build554; `5e2b4bb385356730d1b89b49a3a44d7d9740c344` |
| PlayIntegrityFork | osm0sis v19; `a364a3079bdfbe4361de7df048fe94c1e2e8fa50` |
| TEESimulator | JingMatrix v4.0 canary76; `06f9f2ee11b86c5144a1f345f70f8fb23cae4493`, with an existing local boot-hash repair retained |
| Diagnostic app | 1nikolas Play Integrity API Checker, `gr.nikolasspyr.integritycheck`, versionCode22; owner reinstalled it from Google Play |
| SELinux | Enforcing in the recorded successful comparison |

The local simulator repair was present before the final successful reboot. Its presence is part of the provenance; this documentation commit neither implements nor distributes that operational modification. It was not independently isolated as the cause of success.

Machine-readable non-secret provenance and recorded checksums: [wallet-success-provenance.json](wallet-success-provenance.json).

## Successful sequence

### 1. Preserve the existing installation

The working sequence retained the existing ROM/kernel, Magisk installation, accounts and persistent key state. Existing rollback images and module-state backups were retained. No factory reset, ROM reflash, account reset or application-data wipe was part of this successful sequence.

The backups included both slots' boot and init_boot images and a device-local module-state archive. Personal backups and their contents are deliberately not included in this repository. Historical copy verification did not establish that a future restore would boot.

### 2. Retain the final component set

The successful installation used the versions listed above, rather than a migration to another root implementation or a stack of all the suggested alternatives. Existing simulator state and its local repair were retained. Credential handling was performed separately and no private credential material is included here.

An experimental Android 17 signature-hook compatibility change had returned BASIC only and was rolled back before the successful reboot. The successful run used the restored original PIF DEX. Its recorded checksum is preserved in the provenance file.

### 3. Use the Play-installed checker as the acceptance surface

The owner reinstalled the selected checker through Google Play. Recorded responses then reported `PLAY_RECOGNIZED` and `LICENSED`.

Before the final reboot, that checker still reported BASIC only while a separate Play Store diagnostic reported all three integrity labels. The Store result was not counted as satisfying the selected-checker acceptance requirement.

### 4. Reboot once with the configuration unchanged

A preservation baseline was recorded before one controlled reboot. After boot completed, the owner-supplied device credential was entered privately through the normal lock screen. A USB-mode chooser was dismissed without changing the USB mode.

The historical post-boot observations confirmed the expected module processes/mappings, running Keystore/simulator and SELinux Enforcing. These observations were already recorded; they were not repeated for this documentation commit.

### 5. Observe the fresh three-pass result

One fresh request in the selected checker after reboot returned:

```text
PLAY_RECOGNIZED
LICENSED
SDK37
MEETS_BASIC_INTEGRITY
MEETS_DEVICE_INTEGRITY
MEETS_STRONG_INTEGRITY
```

Both the actual three-green-check screen and that same request's JSON response were observed. This was not a substituted Store diagnostic or a fabricated result.

**The reboot was the last controlled change before the successful check.** The exact cache/process/backend mechanism was not established. The evidence supports the successful sequence, not a universal claim that rebooting is always sufficient.

### 6. Complete normal Wallet enrollment and issuer verification

With that configuration unchanged, the observed UI sequence was:

1. Open Wallet and choose **Add to Wallet → Payment card**.
2. Select the intended existing card and enter its security code privately.
3. Use **More → Save and continue**.
4. Review and accept the issuer's digital-wallet terms.
5. Reach **Your bank needs to verify it's you**, rather than the earlier device-security rejection.

The assistant's connection dropped at issuer verification. The owner subsequently confirmed that verification succeeded, then explicitly confirmed that tap to pay was working and in active use. The final verification channel was not recorded. No payment-card identifiers, contact destinations or verification codes are published.

## What the success does and does not establish

- **Established:** this specific Android 17 setup is verified working for Wallet tap to pay and is actively used by its owner.
- **Directly recorded:** the fresh selected-checker three-pass result and subsequent progression into issuer verification.
- **Historical preservation comparison:** pre-existing protected-key metadata and algorithm metadata were unchanged after the reboot/checker sequence; recorded accounts and configuration/policy hashes were preserved. A diagnostic key regenerated and one new AES key appeared, so the entire database was not claimed to be byte-identical.
- **Not recorded:** the owner's exact final issuer-verification method, a new preservation snapshot after that final step, or a separately instrumented terminal transaction. These omissions do not negate the owner's confirmed working outcome.
- **Not claimed:** universal compatibility, permanent Google acceptance, or a bit-for-bit match between the configured live installation and a freshly flashed public release image.

## Distinguish the working state from abandoned experiments

The successful sequence did not require a KernelSU migration, kernel compilation/replacement, ROM reflash, or migration to the other suggested module stacks. The experimental signature-hook candidate was rolled back. Earlier failures and the temporary connection blocker are historical records, not the current Wallet outcome.

Do not change a working installation merely to test another proposed recipe. No additional testing is requested by this document.

## Existing ROM build and installation documentation

The ROM source, manifests and scripts remain in their existing canonical locations:

- [Build documentation](../source/README.md)
- [Pinned source manifest](../source/rom/manifests/pinned-20261111.xml)
- [Local manifest](../source/rom/manifests/hibreak-a17.xml)
- [Existing build script](../source/rom/build.sh)
- [Installation guide](INSTALL.md)
- [Rollback guide](ROLLBACK.md)
- [Existing release and checksums](https://github.com/bottlebrushes/hibreak-pro-a17/releases/tag/v17.0-hibreak.1)

These are references, not instructions to reflash the working phone. Existing installation and rollback procedures can erase data; they are not a preservation-oriented Wallet maintenance procedure. No scripts or releases were changed by this documentation update.

## Publication boundary

The allowlist for this update is this report, its hand-selected non-secret provenance file and documentation links/status corrections. The original workspace was not copied into Git. PINs, card details, verification codes, account data, keyboxes/private keys, Keystore databases, device-specific provisioning, personal logs and binary backups are excluded.
