# HearthOS New Device Onboarding Runbook (Shelly Wall Display Gen 1 / X1)

End-to-end checklist for provisioning a brand-new **Shelly Wall Display Gen 1 (`SAWD-0A1XX10EU1`, board `k400_mt6580_32_n`, MT6580, Android 7.0)** — covering both `vXD10000M` and `vXD10000M2` hardware revisions — from unboxing to full multi-room commissioning.

> **Hardware Guardrail:** HearthOS supports **Gen 1 (`X1` / `k400_mt6580_32_n`) ONLY**. Do **not** run against Wall Display X2, XL, or non-MT6580 devices. `install.py` checks `ro.product.device` case-insensitively and aborts on any mismatch.

---

## Phase 0 — Unbox, Wi-Fi & Stock Firmware Baseline

1. Mount and power on the Shelly Wall Display Gen 1 (`X1`), and connect it to your local Wi-Fi network.
2. Open **Settings → About** and note:
   - **Serial Number** (starts with `SAWD...`)
   - **Device ID** (12-hex MAC)
   - **FW Version** (e.g., `1.2.5` vs `2.8.6`)
   - **Hardware Revision** (`vXD10000M` or `vXD10000M2`)
   - **Local IP** (from **Settings → Wi-Fi** or your router/DHCP table)
3. **Ensure stock firmware is `2.8.6` before installing HearthOS.**
   - Updating to stock `2.8.6` installs the verified `/system/etc/init/iptables.rc` (permissions on `red_enable`, `lcd-backlight`, `setenforce 0`, and port `80 → 8021` redirect), updated `mdnsd`, and `bt_stack.conf`.
   - **Known `1.2.x` Bug ("Check for update..." says "No updates"):** Legacy `1.2.5` units frequently fail to bridge to `2.x` from the on-screen updater even with internet access. Push a local copy of the official signed stock `wd-2.8.6.zip` directly over LAN via Shelly RPC:
     ```bash
     # Host the signed stock zip briefly on a LAN machine (<LAN_HOST_IP>):
     python3 -m http.server 8765 --directory /path/to/stock-ota/

     # Trigger Shelly's native recovery OTA:
     curl -sS -X POST "http://<NEW_IP>/rpc/Shelly.Update" \
       -H "Content-Type: application/json" \
       -d '{"url":"http://<LAN_HOST_IP>:8765/wd-2.8.6.zip"}'
     ```
     Wait ~2–3 minutes for recovery to flash and reboot, stop the temporary HTTP server, and confirm `GET http://<NEW_IP>/rpc/Shelly.GetDeviceInfo` reports `ver: "2.8.6"`.

---

## Phase 1 — Enable ADB over Wi-Fi (One-Time Stock Step)

1. On stock `2.8.6`, open **Settings → About**.
2. Tap these two rows in the exact 8-tap sequence (<2 seconds between taps):
   - **`HW`** = **Hardware Revision** row
   - **`FW`** = **FW Version** row
   - Sequence: **`HW, FW, HW, HW, FW, FW, FW, FW`**
3. Open the newly unlocked **Developer Options** menu and switch **ADB over Wi-Fi** (TCP `:5555`) **ON**.

---

## Phase 2 — Verify Release Bundle, Dry-Run & Per-Device 5-Partition Backup

Always use a **unique per-device backup directory** (`<BACKUP_ROOT>/<room-slug>/`) so you never overwrite another unit's immutable stock images.

1. Download the latest signed userspace bundle from [GitHub Releases](https://github.com/DeviaVir/hearth-os/releases/latest) (`hearth-os-vX.Y.Z-userspace-openclaw.tar.gz`), verify its SHA-256 against `SHA256SUMS-vX.Y.Z`, and extract it:
   ```bash
   tar -xzf hearth-os-vX.Y.Z-userspace-openclaw.tar.gz
   cd hearth-os-vX.Y.Z-openclaw
   sha256sum -c SHA256SUMS
   ```
2. **Dry-run (zero writes to the display):**
   ```bash
   python3 install.py --host <NEW_IP> --bundle-dir . --dry-run
   ```
   Confirm `ok: true`, `bundle_verified: true`, `device: "k400_mt6580_32_n"`, and note `serial`.
3. **Immutable 5-partition backup (`boot`, `recovery`, `lk`, `seccfg`, `para`):**
   ```bash
   python3 install.py --host <NEW_IP> \
     --backup-dir <BACKUP_ROOT>/<room-slug> --backup-only
   ```
   Confirm all 5 partitions verify cleanly in `<BACKUP_ROOT>/<room-slug>/stock-original/`.

---

## Phase 3 — Install HearthOS + Priv-App Silent OTA + Reversible Debloat

Run userspace installation with `/system/priv-app/HearthOS` promotion (enables hands-free daily Ed25519 silent OTA) and reversible 19-package Android/MTK debloat (zero `boot` partition writes in this step):

```bash
python3 install.py --host <NEW_IP> --bundle-dir . \
  --backup-dir <BACKUP_ROOT>/<room-slug> \
  --room "<ROOM_NAME>" \
  --apply --install-priv-app --debloat --reboot
```

Wait ~45 seconds for reboot, then verify all 3 checks:
- `GET http://<NEW_IP>:8021/api/health` → `ok: true`, `ready: true`, `has_sensor: true`, `actuator_fault: false`, `config_corrupt: false`, expected `version`
- `GET http://<NEW_IP>/api/health` (port 80 redirect) → HTTP `200`
- TCP `<NEW_IP>:5555` → **closed** (`ECONNREFUSED`)

---

## Phase 4 — Grab LAN Bearer Token & Flash 802.11k TSM Kernel Fix (Recommended on 802.11k Wi-Fi)

Skip the 8-tap sequence forever — HearthOS has a built-in 1-tap ADB toggle:

1. On the new display, tap **Settings → System → ADB Wi-Fi** (opens `:5555` for 10 minutes and auto-closes on reboot).
2. **Pull the LAN Bearer token** from `/data/data/org.hearthos.panel/files/config.json` (or tap **Settings → System → LAN Bearer Token** on screen) and store it with `chmod 0600`.
3. **Verify hardware hashes before touching `mmcblk0p7`:**
   Compare `<BACKUP_ROOT>/<room-slug>/stock-original/lk.img` and `boot.img` SHA-256 against the audited Gen 1 X1 hashes:
   - Audited non-enforcing `lk.img`: `dd39e116d875ab65c697680102bfac08980008c8d63b11fc47a091d9e06e4381`
   - Stock `3.18.35+` `boot.img`: `ae5bb183aadb67da549e2fdde9feff91e300b736da4b63efd070adac828b4147`
   - **If BOTH match byte-for-byte:** build or reuse your locally patched `boot.img` (`python3 -m kernel.patch_kernel --input stock-original/boot.img --output patched-boot.img`, expected patched SHA-256 `f004ad97bb67e94d899171ff3c0607aa144c7af84a6d14413d4d3db11928845f`) and flash ONLY `boot` via `install.flash_boot_with_readback(...)` (verifies full 16 MB eMMC readback SHA-256 before rebooting; if readback ever mismatches, restore `stock-original/boot.img` without rebooting!).
   - **If EITHER hash differs:** **STOP** — do not flash a mismatched `boot.img`. Inspect the new unit's `lk.img` and `boot.img` first.
4. Run `sync && reboot`, wait ~45 s, and verify:
   - `GET http://<NEW_IP>:8021/api/health` (`ready: true`)
   - `GET http://<NEW_IP>:8021/api/state` (with `Authorization: Bearer <TOKEN>`): `ota_silent_capable: true`, realistic `cpu_temp_c` (~38–46 °C), `memory.available_mb` (~550–600 MB), `adb_wifi.listening: false`
   - TCP `<NEW_IP>:5555` closed.

---

## Phase 5 — Room Commissioning Checklist

Configure everything via the local Web Portal (`http://<NEW_IP>:8021/`), on-screen Settings, or `POST /api/config`:

### A. Thermostat, Schedule & Relay Check
- Confirm `roomName`, `workStart` / `workEnd`, `workTargetC` (**Comfort Temp**), `fallbackTargetC` (**Off-Hours Temp**), `weekendWorkEnabled`, `earlyStartEnabled: true`, `openWindowEnabled: true`.
- Verify relay polarity once: temporarily raise target above room temp, confirm `relay0_confirmed: true` and the manifold valve/actuator opens (wait ~3–4 minutes for wax thermal actuators), then return to `Schedule`. If wired inverted, commission `relayInverted: true`.

### B. Shelly BLU H&T External Sensor (Passive BTHome v2 — No Shelly App Needed)
1. Pull the battery tab (or insert CR2032) on the room's BLU H&T; leave encryption **OFF** (factory default).
2. Stand near the new wall display and press the small button on the BLU H&T **once** to send an immediate BTHome v2 (`0xFCD2`) broadcast.
3. Bind it:
   - **On screen:** **Settings → Sensors** → verify the MAC does **not** belong to another room's sensor → tap once (amber confirm) → tap a second time to bind.
   - **Via API:** read `ble_sensors` in `GET /api/state` and send `POST /api/config {"bleSensorMac": "<NEW_MAC>"}`.
4. Confirm `active_sensor: "ble_blu_ht"` and realistic `current_temp_c` / `humidity_pct`.

### C. Philips Hue Lights & Walk-By Motion Peek (Optional)
1. Press the link button on your Hue Bridge, then tap **Lights → Pair** (or `POST /api/hue/pair {"bridge_ip": "<HUE_IP>"}`).
2. Pin the room's Hue group via `POST /api/config {"huePrimaryGroupId": "<GROUP_UUID>"}`.
3. *(Optional)* Bind a Hue Motion sensor for daytime-only dim **Time + Temp** walk-by peek (stays pitch-black during Night Hours):
   - **On screen:** **Settings → Sleep → Hue Motion Wake** (cycles through discovered Hue Motion sensors)
   - **Via API:** `POST /api/config {"hueMotionSensorId": "<MOTION_UUID_OR_NAME>", "presencePeekSec": 30}`

### D. Tab 3 Mode — Audio (Cast) vs. Video (Camera / Doorbell)
- **Audio mode (default, `"mediaTabMode": "audio"`):** Bind the room's Google Home / Cast speaker via top-left speaker switcher or `POST /api/media {"action": "select", "host": "<SPEAKER_IP>", "port": 8009, "name": "<SPEAKER_NAME>"}`.
- **Video mode (`"mediaTabMode": "camera"`):** Flip **Settings → System → Tab 3 Mode** (or `POST /api/config {"mediaTabMode": "camera"}`), then open `http://<NEW_IP>:8021/` → **Discover HA Cameras** (or configure `cameraProfiles` / `cameraStreamUrl` + `cameraSnapshotUrl` via API). Optionally attach doorbell/motion triggers to `POST /api/camera {"action": "ring", "durationSec": 30}`.

### E. Hydronic Boiler Zone Sync (`v0.11.0+`)
- **Shared-boiler / main-floor rooms:** `POST /api/config {"heatingSyncGroup": "Main Floor", "heatingSyncPreHeatMin": 30}`. Wait ~20 s and verify peer rooms appear in `GET /api/state` → `heating_sync.peers`.
- **Independent rooms (Bedrooms / Guest Rooms):** Leave `heatingSyncGroup: ""` (blank) so they never ride along on downstairs boiler cycles.

### F. Night Hours & Health Monitoring
- Confirm Night Hours (`nightHoursEnabled: true`, e.g., `23:00`–`07:09`).
- Add the new display to your LAN health monitor polling `GET http://<NEW_IP>:8021/api/health` (alert only on unreachable, `ready != true`, `actuator_fault`, `config_corrupt`, or `!has_sensor`).

---

## Phase 6 — Emergency Rollback Reference

```bash
# Re-enable stock Shelly Stargate launcher (userspace rollback):
python3 install.py --host <NEW_IP> --backup-dir <BACKUP_ROOT>/<room-slug> --rollback

# Also restore original stock boot.img (only if Phase 4 kernel flash was performed):
python3 install.py --host <NEW_IP> --backup-dir <BACKUP_ROOT>/<room-slug> --rollback --restore-kernel
```
