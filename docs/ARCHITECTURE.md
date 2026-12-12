# HearthOS Architecture (Phases 0–4)

HearthOS is an open-source, 100% local-first operating stack for the **Shelly Wall Display Gen 1 (`SAWD-0A1XX10EU1`, MT6580, 720×720, Android 7.0 API 24)**.

## Repository Map

| Directory | Phase | Responsibility |
|---|---|---|
| `sim/` | Phase 0 | Virtual HAL (sysfs `red_enable`, `lcd-backlight`, `sht3x_access` thermal drift model, `so6212d` lux, BTHome v2 BLE), Thermostat engine, Mock Philips Hue Bridge v2 CLIP API + SSE, Mock HA/MQTT discovery broker, FastAPI + WebSocket **720×720 interactive preview** |
| `kernel/` | Phase 1 | MT6580 binary patch specs (`wlanReleasePendingCmdById` infinite-loop fix + `so6212d` printk silencer), Unicorn Engine ARMv7 execution verifier, zero-GOT-drift `zImage-dtb` & Android v0 `boot.img` repacker (zero proprietary blobs committed) |
| `app/` | Phase 2–3 | Native Java 8 / Android 7.0 (API 24) hardware-accelerated Canvas kiosk launcher (`~65 KB` signed APK, `<15 MB` RSS), direct sysfs HAL, BTHome v2 BLE parser, Thermostat engine, local Philips Hue v2 CLIP + SSE client, embedded port `8021` local JSON API, pure-Java RFC 8032 Ed25519 OTA verifier |
| `ota/` | Phase 4 | Ed25519 signing/verification, canonical signed `manifest.json` generator for GitHub Releases, and zero-cloud local LAN OTA HTTP server |
| `installer/` | OpenClaw | Zero-dependency Python 3.13 + OpenSSL ADB TCP `5555` client (`shell` + binary `sync:` push/pull), bootloader-gated flasher, full eMMC backup & rollback CLI, and release bundle packager |
| `tests/` | CI | Automated pytest + JVM test suite verifying Unicorn emulation, `boot.img` roundtrip, thermostat physics & failsafe rules, Hue v2 CLIP+SSE, Ed25519 cross-language verification, and end-to-end mock-ADB installer tests |

## Zero-Cloud & Memory Design

- Stock `Stargate.apk` (`27.1 MB`) runs WebViews, Shelly Cloud sockets, weather/radio/Sonos discovery, leaving ~43 MB RAM free.
- HearthOS replaces it with a `65 KB` single-process hardware-accelerated Canvas launcher with zero cloud endpoints, atomic debounced config writes (eliminating eMMC churn), local-only Philips Hue Bridge v2 CLIP+SSE, local Home Assistant MQTT auto-discovery, and manual-first signed OTA checks supporting airgapped LAN OTA servers.
