# Phase 1 Forensic Report, Bootloader Verification Analysis & Safe Flashing / Rollback Plan

## 1. Exact `wd-boot.img` Forensic Layout (Verified from `mmcblk0p7` Dump)

| Field | Verified Value |
|---|---|
| Raw dump file size | `16,777,312` bytes (`16 MiB` + `96` bytes of `dd` stderr text captured via `adb shell`) |
| Sanitized partition size | `16,777,216` bytes (exact `16 MiB`) |
| Magic / Header | `ANDROID!` v0, `pagesz = 2048`, `os_version = 0x0e000125` (Android 7.0, 2017-05) |
| Board name / cmdline | `name = "vXD10000M"`, `cmdline = "bootopt=64S3,32S1,32S1"` |
| Header SHA-1 (`id[:20]`) | `bab32e8653eacd0af552fcc9f1d23c316de9f23f` (matches recomputed Android v0 SHA-1) |
| Kernel blob (`0x800..0x7d5475`) | `8,211,573` bytes (`zImage` `0x0..0x6bd010` + appended FDT DTB `0x6bd010..0x7d4c75`, `1,145,957` bytes) |
| Piggyback gzip (`kernel + 0x47b8`) | `7,047,199` bytes (`0x6b881f`), `FLG=0x00`, ends at `kernel + 0x6bcfd7`; trailing `57` bytes hold the ARM `zImage` GOT/relocation table |
| Uncompressed `vmlinux` | `18,954,716` bytes (`va_base = 0xc0008000`), exact match with `wd-vmlinux.bin` (`sha256=d6dca25b008769f3b60a53aee995b7a73788f40b6a661d233b00997cab341ef0`) |
| Ramdisk (`0x7d5800..0x99d094`) | `1,865,876` bytes gzipped CPIO (`57` entries; `default.prop` shows `userdebug/test-keys`, `ro.debuggable=1`, `ro.adb.secure=0`, `ro.oem_unlock_supported=1`; `fstab.mt6580` mounts `/system` `ro wait` with no `verify` flag) |
| **Non-zero tail (`0x99d800..0x99d8ff`)** | **Exactly `256` high-entropy bytes immediately after page-aligned ramdisk (`0x99d800`), followed by zeros through `0x1000000`** |

## 2. Bootloader Signature & Fail-Closed Verified-Boot Gate

The `256`-byte high-entropy block at `0x99d800..0x99d8ff` is the exact size of a raw 2048-bit RSA signature (or MTK legacy boot signature block). Until `lk.img` and `seccfg.img` are dumped from a unit and inspected offline, **`installer/install.py` treats bootloader verification strictly fail-closed**:
1. `--apply` is **userspace-only by default** and never touches `mmcblk0p7`.
2. `--backup-only` pulls and SHA-256-verifies immutable baseline images of `boot`, `recovery`, `lk`, `seccfg`, and `para` via native ADB `sync:` into `<backup-dir>/stock-original/`.
3. `evaluate_bootloader_safety()` parses all occurrences of `cmdline` `key=value` tokens and props (`ro.boot.verifiedbootstate`, `ro.boot.flash.locked`), **never** trusts `userdebug/test-keys` as proof of unlock, rejects any lock or contradictory duplicate signal, and allows kernel flashing **only** when `--flash-kernel --confirm-brom-recovery` is passed AND either `verifiedbootstate=orange` + `flash.locked=0` is unambiguously confirmed OR an expert explicitly supplies `--override-lk-gate` after inspecting the dumped `lk.img` and `seccfg.img`.

## 3. Exact Kernel Patches Verified in ARMv7 Unicorn Engine

1. **Primary fix (`wlan_release_pending_cmd_loop_fix`)** at VA `0xc06aa550` (`vmlinux + 0x6a2550`):
   - Stock bytes: `2930d4e5 070053e1 f2ffff1a` (`ldrb r3, [r4, #0x29]; cmp r3, r7; bne 0xc06aa528`)
   - Patched bytes: `0a0000ea 00f020e3 00f020e3` (`b 0xc06aa580; nop; nop`)
   - Unicorn proof: Stock binary spins forever at `0xc06aa528..0xc06aa558` (hitting `PC=0xc06aa530` >100 times and corrupting `u4NumElem` while holding `SPIN_LOCK_CMD_PENDING` with IRQs off). Patched binary terminates with exact queue order, `tail->next == NULL`, balanced `spin_lock`/`spin_unlock`, restored IRQ flags, accurate OID sequence notifications, and intact callee-saved registers.
2. **Optional log-spam fix (`silence_so6212d_als_printk`)** at VA `0xc044e030` (`vmlinux + 0x446030`):
   - Stock bytes: `fafc1beb` (`bl 0xc0b4d420` calling `printk` every 10 ms in `als_get_data`)
   - Patched bytes: `00f020e3` (`nop`)

## 4. Linux 3.18 Early-`__gunzip`-Compatible `FLG=0x00` Zero-GOT-Drift Repacking

To guarantee zero GOT/relocation drift inside the stock ARM `zImage` decompressor (`arch/arm/boot/compressed/decompress.c` expects a bare 10-byte `FLG=0x00` header and starts raw DEFLATE strictly at byte offset `10`):
- **Requires 7-Zip (`7zz` or `7z`)**: `7zz -mx=9` compresses the bulk kernel with ~247 KB of headroom inside the `7,047,199`-byte slot (standard `zlib` alone overflows the slot by ~219–502 bytes).
- Emits an exact 10-byte `FLG=0x00` gzip header (`1f8b0800000000000203`, identical to stock `wd-boot.img`, **zero `FEXTRA`**) + byte-aligned `Z_SYNC_FLUSH` stored-block prefix + RFC 1951 empty stored blocks (`00 00 00 ff ff`) to hit **exact `7,047,199` bytes**.
- Preserves the 256-byte tail by default (`zero_known_256b_tail=False`) and verifies every output with BOTH GNU `gzip -t` AND raw offset-10 DEFLATE inflation + Android v0 header SHA-1 recomputation.

## 5. Safe Local Patching, Flash & Rollback Sequence

1. `--dry-run`: Verify Ed25519 signature, artifact SHA-256 sums, device identity, and live bootloader state (zero device writes).
2. `--backup-only`: Pull byte-exact `boot.img`, `recovery.img`, `lk.img`, `seccfg.img`, and `para.img` into `<backup-dir>/stock-original/` with mandatory on-device SHA-256 verification.
3. `--apply` *(recommended default — userspace only)*: Installs HearthOS, merges any CLI config overrides into existing `config.json`, verifies app-UID `/api/health` readiness **before** disabling `cloud.shelly.stargate`, and does **not** touch `mmcblk0p7`.
4. Local kernel build from your own stock backup (requires `7zz`/`7z` and Unicorn):
   ```bash
   python3 -m kernel.patch_kernel --input <BACKUP_DIR>/stock-original/boot.img --output ./hearth-boot-patched.img
   ```
5. `--apply --flash-kernel --confirm-brom-recovery --reboot` *(expert opt-in only)*: Only after inspecting `stock-original/lk.img` & `seccfg.img` and confirming a hardware BROM/SP-Flash recovery path. Writes `mmcblk0p7`, drops page caches, and verifies full read-back SHA-256 against the signed digest before rebooting.
6. `--rollback` *(userspace)* or `--rollback --restore-kernel` *(if boot was flashed)*: Re-enables and launches `cloud.shelly.stargate` before uninstalling HearthOS, and skips rewriting `mmcblk0p7` if its live SHA-256 already matches the immutable stock baseline.
