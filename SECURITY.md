# Security & Physical Safety Policy

## Supported Scope
HearthOS targets **only** the **Shelly Wall Display Gen 1 (`SAWD-0A1XX10EU1` / `k400_mt6580_32_n` / MT6580)**.

## Physical Heating & Mains Relay Safety
- HearthOS controls a physical heating actuator (`red_enable`). Always keep an independent hardware thermal cutout / boiler limit thermostat in your heating circuit.
- Heating-only equipment mode is the default (`coolingInstalled = false`); `cool` mode is disabled unless explicitly commissioned to prevent positive-feedback runaway.
- Frost protection (`7.0 °C` default) and a `32.0 °C` hard over-temperature cutoff take precedence over schedules and open-window pauses.
- Every relay write is verified via sysfs readback; write/readback failures raise an `ACTUATOR FAULT` status in both the UI and `/api/state`.

## Network & OTA Security
- **Zero cloud:** HearthOS makes no connections to Shelly Cloud or Philips Hue Cloud.
- **Authenticated LAN API:** All mutating `POST` endpoints on `:8021` require the per-device 128-bit `Authorization: Bearer <token>` displayed on the panel, `Content-Type: application/json`, and a same-origin check. `GET /api/config` redacts all credentials.
- **Explicit BLE binding:** Passive Shelly BLU H&T sensors (`0xFCD2`) are discovered on screen, but only an explicitly bound MAC address can feed the thermostat.
- **Signed OTA:** Release manifests are verified against a compile-time pinned Ed25519 public key (`Ed25519Verifier.java` with small-order public-key rejection) plus monotonic `versionCode` anti-downgrade checks and SHA-256 artifact verification.
- **Fail-closed kernel flashing:** `installer/install.py --apply` installs HearthOS userspace only by default. Flashing `mmcblk0p7` requires explicit opt-in (`--flash-kernel --confirm-brom-recovery`), an immutable baseline backup, and verified bootloader unlock state (or explicit expert override after analyzing `lk.img` and `seccfg.img`).

## Reporting Vulnerabilities
Please report security issues privately via GitHub Security Advisories on `DeviaVir/hearth-os` rather than opening a public issue.
