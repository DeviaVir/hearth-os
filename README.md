# HearthOS — Open-Source Custom OS & UI for Shelly Wall Display Gen 1 (X1)

<p align="center">
  <img src="docs/images/hearthos-device-hero.jpg" alt="HearthOS v0.6.2 running on Shelly Wall Display Gen 1 (X1) mounted on an office wall — minimal dark-glass Climate UI" width="100%" />
</p>

> **HARDWARE COMPATIBILITY — SHELLY WALL DISPLAY GEN 1 (`X1`) ONLY**
>
> HearthOS currently supports **ONLY** the **Shelly Wall Display Gen 1 (`SAWD-0A1XX10EU1`, board `Stargate (X1)` / `k400_mt6580_32_n`, MediaTek MT6580, 4" 720×720, Android 7.0)**.
>
> **Do NOT install on Wall Display X2, XL, or newer non-MT6580 hardware.** The installer automatically checks `ro.product.device == k400_mt6580_32_n` and aborts immediately on any other model.

HearthOS turns the **Shelly Wall Display Gen 1 (X1)** into a fast, 100% local-first wall thermostat and room controller with zero cloud dependencies, fixing the MT6580 kernel watchdog reboot bug and replacing the sluggish 27 MB stock app with a purpose-built **~257 KB** native 720×720 minimal dark-glass touch UI (`v0.6.2` with atmospheric ambient glow, luminous heating dial, frosted segmented capsules, and 4-tab hairline navigation).

> **Legal, Trademark & Open-Source Note:** HearthOS is an independent, unofficial open-source project and is **not** affiliated with, sponsored by, or endorsed by Shelly Group AD, MediaTek, Signify (Philips Hue), or Google. Product names and trademarks are used solely to identify compatible hardware. This repository and its GitHub Releases distribute **zero** proprietary Shelly/MediaTek binaries; kernel fixes are shipped strictly as verified patch definitions (`kernel/patches.py`) that operate locally on a user's own `mmcblk0p7` backup. Signed HearthOS APKs, userspace OpenClaw bundles, and Ed25519 OTA manifests are published via **GitHub Releases** on [`DeviaVir/hearth-os`](https://github.com/DeviaVir/hearth-os).

---

## Visual Preview

### On-Device UI Modes *(Concept Renders — Lights, YouTube Music Cast & Night Sleep)*

<p align="center">
  <img src="docs/images/hearthos-device-modes.jpg" alt="HearthOS modes on Shelly Wall Display X1: Philips Hue v2 local lights, YouTube Music via Google Cast v2, and pitch-black bedroom Night Sleep mode" width="100%" />
</p>

### Interactive Phase 0 Hardware Simulator *(Live Browser Screenshots)*

Run `.venv/bin/uvicorn sim.server:create_app --factory --port 8720` to test the exact 720×720 panel alongside virtual `sht3x` thermal drift, `so6212d` lux, BTHome v2 BLE, Mock Hue Bridge v2 CLIP+SSE, and Google Cast controls:

| Climate & Virtual Hardware Controls | Philips Hue v2 Local Bridge & Scenes | Google Cast v2 (YouTube Music) |
|---|---|---|
| ![Phase 0 Simulator — Climate](docs/images/sim-climate.png) | ![Phase 0 Simulator — Philips Hue](docs/images/sim-hue.png) | ![Phase 0 Simulator — Google Cast Music](docs/images/sim-music.png) |

---

## What HearthOS Changes, Fixes & Why

| Area | Stock Shelly X1 Behavior | What HearthOS Changes | Why It Matters |
|---|---|---|---|
| **Wi-Fi 802.11k TSM Watchdog Crash (`kernel/`)** | `wlanReleasePendingCmdById()` (`0xc06aa484`) has a 13-instruction infinite loop (`0xc06aa528..0xc06aa558`) when a non-matching pending command sits ahead of a timed-out `0x5f` TSM request, holding `SPIN_LOCK_CMD_PENDING` with IRQs off until the 30s hardware watchdog panics. | 1-branch patch at `0xc06aa550` (`b 0xc06aa580; nop; nop`) proven in ARMv7 Unicorn Engine, repacked into `zImage-dtb` with zero GOT/DTB offset drift. | Stops 2–6+ daily random reboots (and blinding nighttime boot-logo flashes) on HPE Aruba Instant On, Cisco, Ruckus, and UniFi 802.11k Wi-Fi networks. |
| **Ambient Light `dmesg` Flood (`kernel/`)** | `so6212d` `als_get_data()` calls `printk` every ~10 ms, flooding `dmesg` and `pstore/console-ramoops`. | Optional 1-instruction `nop` at `0xc044e030`. | Preserves kernel logs and eliminates constant log ring-buffer churn. |
| **Cloud & RAM Bloat (`app/`, `installer/`)** | `Stargate.apk` (`27.1 MB`) runs WebViews, Shelly Cloud sockets, `updates.shelly.cloud`, weather/radio/Sonos UPnP discovery, leaving only ~43 MB free RAM. | Reversibly disables `cloud.shelly.stargate` via `pm disable-user` after proving live HearthOS app-UID `/api/health` readiness over native ADB `tcp:8021`, and runs `org.hearthos.panel` (**~257 KB** native Canvas app + foreground `ThermostatService`). Zero files deleted from `/system`. | Reclaims >120 MB RAM, eliminates cloud traffic and eMMC flash churn, and remains reversible with one command. |
| **Thermostat & Cold-Day Learning (`app/`, `sim/`)** | Single-sensor reliance; silent shutdown on sensor timeout; screen self-heating skews internal SHT3x by ~1.5–2 °C. | Local thermostat with **Shelly BLU H&T** passive BLE (BTHome v2 `0xFCD2`), screen-heat-compensated SHT3x fallback, external HA/MQTT sensor input, **25% failsafe duty cycle**, **7 °C pipe frost protection** even in `OFF` mode, **open-window detection**, and **cold-day adaptive early-start** (learns warming rate, hydronic slab dead-time lag, overnight passive heat-loss cold snaps, plus optional local outdoor temp feed). | Heating keeps working reliably even if Wi-Fi or a BLE battery dies, and warms rooms on time even during freezing cold snaps. |
| **720×720 Minimal Dark-Glass UI & 2-Stage Sleep (`app/`)** | Cluttered light/WebView UI; bright wake flashes at night. | 60 FPS minimal dark-glass Canvas UI (`Climate`, `Lights`, `Music`, `Settings` with unified `Schedule / Sleep / Sensors / System` sub-tabs), atmospheric furnace-amber heating glow, color-coded `Humidity` comfort readout (green/orange/red), **2-stage idle sleep** (`60 s` dim Time+Temp → `5 min` backlight OFF), scheduled **Night Hours** screen-off, and daytime-only edge-triggered **Proximity Peek**. | Instant touch response, 2-meter legibility, and pitch-black nights. |
| **Philips Hue v2, Google Home Cast & Home Assistant (`app/`)** | Cloud-dependent or absent Hue/Cast support. | Direct local **Hue Bridge v2 CLIP API** (multi-bridge `_hue._tcp.` discovery, 1-tap auto-pair, strict per-room/zone light & scene filtering, drag-to-dim, 2200K–5000K white tone, real-time SSE), direct local **Google Cast v2** (sticky speaker cache, YouTube Music Now Playing, Play/Pause/Next/Prev/Stop, drag Volume & Mute, LAN webhook / Music Assistant trigger), pure-Java **MQTT 3.1.1 HA auto-discovery**, and authenticated **LAN REST/OTA API (`:8021`)**. | Sub-100 ms local light, music, and OpenClaw automation with zero cloud or Google Play Services. |
| **Updates & Rollback (`ota/`, `installer/`)** | Stock OTA polls `updates.shelly.cloud` and never updates `boot`. | Manual-first **Ed25519 + SHA-256** signed OTA verifier natively on Android 7.0 API 24 (compile-time pinned key + anti-downgrade `versionCode`), immutable baseline backup, and fail-closed bootloader gate (userspace-only by default). | Cryptographically verified updates; kernel flashing stays opt-in until bootloader unlock / hardware recovery is verified. |

---

## Easy Installation Guide (Shelly Wall Display Gen 1 / X1)

### Prerequisites
1. **Enable ADB over Wi-Fi on your Shelly Wall Display X1** (stock firmware 2.8.6):
   Go to **Settings → About** and tap the hardware/firmware rows in sequence:
   **`HW, FW, HW, HW, FW, FW, FW, FW`** (<2 seconds between taps), then enable **ADB over Wi-Fi** (TCP port `5555`).
2. **On any Linux / macOS / Umbrel machine** with `python3` (3.11+) and `openssl` (no native `adb` binary required):

```bash
git clone https://github.com/DeviaVir/hearth-os.git
cd hearth-os
```
Download the signed release APK + `manifest.json` + `ota-public-key.hex` from [GitHub Releases](https://github.com/DeviaVir/hearth-os/releases) into `./release/` (or build locally with `./app/build.sh`).

### Step 1 — Dry-Run & Bootloader Safety Check (Zero Writes)
```bash
python3 installer/install.py --host <SHELLY_IP> --bundle-dir ./release --dry-run
```
Verifies the Ed25519 signature, APK checksum, device identity (`k400_mt6580_32_n`), root `su`, and live bootloader verified-boot state.

### Step 2 — Immutable 5-Partition Backup (Mandatory Safety Net)
```bash
python3 installer/install.py --host <SHELLY_IP> --backup-dir ./hearth-backup --backup-only
```
Pulls byte-exact, on-device SHA-256-verified backups of `boot`, `recovery`, `lk`, `seccfg`, and `para` into `./hearth-backup/stock-original/`.

### Step 3a — Recommended: Install HearthOS Userspace Only (Default, Reversible)
```bash
python3 installer/install.py --host <SHELLY_IP> --bundle-dir ./release \
  --backup-dir ./hearth-backup --room Bedroom --apply
```
`--apply` does **not** touch `mmcblk0p7` by default. It creates/verifies the immutable stock backup under `./hearth-backup/stock-original/`, merges CLI flags into any existing `config.json` (preserving commissioned `relayInverted`, tokens, and Hue cert pins), grants Android 7.0 BLE permissions for Shelly BLU H&T, proves app-UID `/api/health` readiness **before** disabling `cloud.shelly.stargate`, and serves the authenticated local web portal at `http://<SHELLY_IP>:8021/` (tap **Reveal Full LAN Bearer Token** on the panel's `System` tab to unlock).

### Step 3b — Expert Opt-In: Local Kernel Patching (`mmcblk0p7`, requires `7zz`/`7z`)
> **WARNING:** GitHub Releases intentionally distribute **zero** proprietary kernel images. To build a patched `boot.img` from your own `stock-original/boot.img` backup (requires `7zz`/`7z` and Unicorn), run:
> ```bash
> python3 -m kernel.patch_kernel --input ./hearth-backup/stock-original/boot.img --output ./hearth-boot-patched.img
> ```
> Flashing `mmcblk0p7` carries brick risk if the MT6580 LK bootloader enforces signatures on the 256-byte tail in stock `boot.img` and you do not have MediaTek BROM / SP-Flash recovery ready. Inspect your dumped `hearth-backup/stock-original/lk.img` and `seccfg.img` first!

### Rollback to Stock Anytime
```bash
# Restore stock Shelly Stargate launcher immediately:
python3 installer/install.py --host <SHELLY_IP> --backup-dir ./hearth-backup --rollback

# Also restore original stock boot.img if you flashed the kernel:
python3 installer/install.py --host <SHELLY_IP> --backup-dir ./hearth-backup --rollback --restore-kernel
```

---

## Repository Structure

```text
hearth-os/
├── app/         Native Android 7.0 (API 24) 720×720 Canvas launcher, BLE BLU H&T, Hue v2, MQTT, LAN Web UI, Ed25519 OTA
├── kernel/      MT6580 binary patch specs, ARMv7 Unicorn verifier, zero-GOT-drift zImage-dtb & boot.img repacker
├── sim/         Phase 0 Virtual HAL, thermostat physics, Mock Hue v2 CLIP+SSE, Mock HA MQTT, 720×720 web preview
├── ota/         Ed25519 manifest signer/verifier and zero-cloud LAN OTA HTTP server
├── installer/   Zero-dependency Python 3 + OpenSSL ADB TCP installer, backup/rollback CLI, and bundle packager
├── docs/        Phase 1 forensics & rollback plan, Architecture, Android OS ceiling analysis, OpenClaw runbook
├── tests/       Pytest + JVM live-protocol + Unicorn + 24-hour winter soak + zero-cloud security audit suite
└── .github/     CI test/APK build and signed Ed25519 GitHub Release workflows
```

## Local Development & Phase 0 Simulator

```bash
# Run full automated test suite (Unicorn, boot.img, 24h soak, live Java<->Hue/MQTT, mock ADB E2E)
.venv/bin/pytest -v

# Launch interactive 720x720 browser simulator at http://127.0.0.1:8720
.venv/bin/python -m sim.server

# Build & sign the Android 7.0 APK locally
./app/build.sh
```

## Documentation
- [docs/PHASE1_FLASH_AND_ROLLBACK_PLAN.md](docs/PHASE1_FLASH_AND_ROLLBACK_PLAN.md) — `wd-boot.img` forensics, 256-byte tail analysis, Unicorn proof, and safe flash/rollback plan
- [docs/ANDROID_UPGRADE_ANALYSIS.md](docs/ANDROID_UPGRADE_ANALYSIS.md) — Why hardened Android 7.0 + patched `3.18.35+` kernel + native ~99 KB Canvas UI is optimal on MT6580
- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) — End-to-end architecture across Phases 0–4
- [docs/OPENCLAW_INSTALL.md](docs/OPENCLAW_INSTALL.md) — Autonomous Umbrel / OpenClaw installation runbook
