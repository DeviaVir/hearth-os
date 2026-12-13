# OpenClaw Installation & Rollback Runbook (Umbrel arm64)

This bundle is self-contained for **Umbrel (`Python 3.13` + `openssl`, no native `adb` required)** and targets **Shelly Wall Display Gen 1 (`X1` / `k400_mt6580_32_n`) ONLY**.

## Prerequisites on the Shelly Wall Display X1
1. Developer Options + ADB over Wi-Fi (TCP `5555`) enabled (`Settings → About → HW, FW, HW, HW, FW, FW, FW, FW`).
2. Existing ADB RSA key (pass via `--key <path>`).

## Step-by-Step Commands

Unpack and verify checksums:
```bash
tar -xzf hearth-os-v0.5.5-userspace-openclaw.tar.gz
cd hearth-os-v0.5.5-openclaw
sha256sum -c SHA256SUMS
```

### 1. Dry-Run & Bootloader Preflight (Zero Device Writes)
Verifies the Ed25519 manifest signature against the pinned release key, APK checksum, device identity (`k400_mt6580_32_n`, Linux `3.18.35+` `armv7l`), root `su`, block-special boot device, and live bootloader verified-boot state:
```bash
python3 install.py --host <SHELLY_IP> --key <ADB_KEY_PATH> --dry-run
```

### 2. Immutable Baseline Backup (5 Partitions)
Pulls `boot.img`, `recovery.img`, `lk.img`, `seccfg.img`, and `para.img` into `<backup-dir>/stock-original/` with adaptive on-device checksum verification (`sha256sum`/`sha1sum`/`md5sum`) and host SHA-256 verification (never overwritten by subsequent runs):
```bash
python3 install.py --host <SHELLY_IP> --key <ADB_KEY_PATH> \
  --backup-dir <BACKUP_DIR> --backup-only
```

### 3a. Recommended: Userspace Install Only (Default, Reversible)
Installs `org.hearthos.panel` (`v0.5.5`), preserves commissioned `commissioning.json` polarity & safety state (pass `--relay-inverted true|false` only if explicitly commissioning or recovering a quarantined config with `--clear-corrupt-lock`), grants Android 7.0 BLE location permissions + enables Bluetooth, verifies live app-UID `/api/health` over native ADB `tcp:8021` forwarding (`control_ticks >= 1`, `actuator_fault == false`, valid sensor) **before** disabling `cloud.shelly.stargate`, and does **not** touch `mmcblk0p7`:
```bash
python3 install.py --host <SHELLY_IP> --key <ADB_KEY_PATH> \
  --backup-dir <BACKUP_DIR> --room Bedroom --ble-mac <BLU_HT_MAC> --apply
```
Open `http://<SHELLY_IP>:8021/` in a LAN browser and tap **Reveal Full LAN Bearer Token** on the panel's `System` tab to unlock setup for Hue, MQTT auth, and Google Home Cast speakers.

### 3b. Expert Opt-In: Kernel Flash (`mmcblk0p7`)
> **WARNING:** Only run after inspecting `<BACKUP_DIR>/stock-original/lk.img` and `seccfg.img` and confirming a hardware BROM/SP-Flash recovery path.
```bash
python3 install.py --host <SHELLY_IP> --key <ADB_KEY_PATH> \
  --backup-dir <BACKUP_DIR> --apply --flash-kernel --confirm-brom-recovery --reboot
```

### 4. Post-Install Health Check & Rollback
```bash
python3 install.py --host <SHELLY_IP> --key <ADB_KEY_PATH> --verify
curl -s http://<SHELLY_IP>:8021/api/health

# Userspace rollback (re-enables and launches cloud.shelly.stargate before uninstalling HearthOS):
python3 install.py --host <SHELLY_IP> --key <ADB_KEY_PATH> --backup-dir <BACKUP_DIR> --rollback

# ONLY if you previously ran --flash-kernel: also restore immutable stock boot.img
python3 install.py --host <SHELLY_IP> --key <ADB_KEY_PATH> --backup-dir <BACKUP_DIR> --rollback --restore-kernel
```
