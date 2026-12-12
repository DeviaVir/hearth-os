# Android OS Ceiling Analysis for Shelly Wall Display Gen 1 (MT6580)

## Why HearthOS Keeps Hardened Android 7.0 (API 24) Instead of Porting Android 10–15

| Constraint | Shelly Wall Display Gen 1 Reality | Impact on Newer Android Versions |
|---|---|---|
| SoC & RAM | MediaTek MT6580 (32-bit quad Cortex-A7, Mali-400 MP2, ~512 MB–1 GB RAM) | Android 10–15 SystemUI + ART + Treble daemons require 600–900 MB RAM alone, causing severe OOM thrashing and sluggish touch response. |
| Kernel ABI | Linux `3.18.35+` with proprietary MT6580 `wmt_drv`/`wlan_gen2`, `mtkfb`, `sht3x`, `so6212d`, and closed-source `jlink` LCM panel init sequences | Android 9+ mandates Linux 4.4+/4.9+ eBPF/netd, updated Binder/HIDL/AIDL HALs, and newer SELinux policy versions incompatible with 3.18.35 without losing Wi-Fi/BT/GPU/touch drivers. |
| Bootloader | Closed-source MT6580 LK bootloader (`mmcblk0p7` 16 MiB `boot`) | Keeping stock Android 7.0 HALs + our targeted Unicorn-verified `3.18.35+` kernel patch guarantees 100% display, touch, SHT3x, relay, Wi-Fi, and BLE hardware compatibility with instant rollback. |

## What HearthOS Upgrades Instead (Where Speed, Safety, and Modern Features Actually Live)

1. **Kernel stability:** Patches the MT6580 `wlan_gen2` 802.11k TSM infinite-loop watchdog reboot (`0xc06aa550`) and silences `so6212d` 10 ms `dmesg` spam (`0xc044e030`).
2. **Userspace replacement:** Replaces the `27.1 MB` WebView-heavy `Stargate.apk` (leaving ~43 MB free RAM) with a **`~85 KB` native hardware-accelerated Canvas launcher** compiled with `compileSdk 34` / Java 8 bytecode for API 24, freeing >120 MB RAM and delivering instant touch responsiveness.
3. **Modern cryptography on API 24:** Bundles pure-Java RFC 8032 **Ed25519** signature verification (`Ed25519Verifier.java`) so signed OTA updates work natively on Android 7.0 without needing Android 13's JCA provider.
4. **Zero-cloud local protocols:** Direct LAN Philips Hue Bridge v2 CLIP + mDNS + SSE, live passive Shelly BLU H&T BTHome v2 BLE (`0xFCD2`) with Android 7.0 MT6580 8-minute scan refresh, pure-Java MQTT 3.1.1 Home Assistant auto-discovery, and an embedded LAN Web Setup Portal on port `8021`.
