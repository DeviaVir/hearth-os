"""24-hour winter thermostat soak test, Shelly BLU H&T edge cases, zero-cloud audit & APK contract."""

from __future__ import annotations

from datetime import datetime, timedelta
from pathlib import Path
import subprocess
import pytest

from sim.hal import VirtualWallDisplayHAL, decode_bthome_v2, encode_bthome_v2
from sim.thermostat import ThermostatConfig, ThermostatEngine

REPO_ROOT = Path(__file__).resolve().parent.parent


def test_24_hour_winter_thermostat_physics_soak(tmp_path: Path):
    """Simulate 1,440 consecutive minutes (24h) covering early-start, BLE outage, open window & failsafe."""
    hal = VirtualWallDisplayHAL(sysfs_root=tmp_path, ambient_temp_c=18.8, ambient_humidity_pct=46.0)
    eng = ThermostatEngine(
        ThermostatConfig(
            preset="schedule",
            hysteresis_c=0.3,
            min_cycle_s=120,
            sensor_timeout_s=300,
            failsafe_duty_cycle=0.25,
            failsafe_period_s=600,
            early_start_enabled=True,
            open_window_enabled=True,
        )
    )

    start_dt = datetime(2026, 12, 14, 5, 0)  # Monday 05:00
    saw_early_start = False
    saw_ble_fallback_to_sht3x = False
    saw_open_window_pause = False
    saw_failsafe_heating = False
    relay_switches = 0
    prev_relay = False

    for minute in range(1440):
        dt = start_dt + timedelta(minutes=minute)
        ts = dt.timestamp()

        # Simulate realistic daytime events:
        # 1) 11:00..11:20 (min 360..380): Shelly BLU H&T BLE battery swap / outage -> must fall back to SHT3x
        ble_alive = not (360 <= minute < 380 or 720 <= minute < 745)
        # 2) 17:00..17:25 (min 720..745): total sensor blackout -> must engage safe failsafe duty cycle
        sht_alive = not (720 <= minute < 745)
        # 3) 14:00..14:05 (min 540..545): bedroom window opened wide in winter -> rapid temp drop
        if minute == 540:
            hal.window_open = True
            hal.ambient_temp_c -= 1.0  # sudden cold draft
        elif minute == 545:
            hal.window_open = False

        hal.step_physics(60.0, outdoor_temp_c=5.0, heater_power_c_per_hour=2.2)

        if sht_alive:
            comp_t, _ = hal.read_sht3x_compensated()
            eng.update_sensor("internal_sht3x", comp_t, now=ts)
        if ble_alive:
            reading = hal.emit_ble_ht(compact_shelly_blu=True, now=ts)
            assert reading.temperature_c is not None
            eng.update_sensor("ble_bthome", reading.temperature_c, now=ts)

        dec = eng.evaluate(now=ts, dt=dt)
        hal.set_relay(dec.relay_on)

        if dec.relay_on != prev_relay:
            relay_switches += 1
            prev_relay = dec.relay_on

        if dec.early_start_active:
            saw_early_start = True
        if 366 <= minute < 380 and dec.active_sensor == "internal_sht3x":
            saw_ble_fallback_to_sht3x = True
        if dec.open_window_active:
            saw_open_window_pause = True
        if dec.failsafe_active and dec.relay_on:
            saw_failsafe_heating = True

        # Room temperature must never freeze or overheat across the entire 24h cycle
        assert 15.0 <= hal.ambient_temp_c <= 24.5, f"Temp out of safe bounds at min {minute}: {hal.ambient_temp_c}"

    assert saw_early_start is True
    assert saw_ble_fallback_to_sht3x is True
    assert saw_open_window_pause is True
    assert saw_failsafe_heating is True
    # Anti-short-cycling ensures modest number of relay transitions over 24h
    assert 6 <= relay_switches <= 120


def test_shelly_blu_ht_compact_button_and_malformed_packets():
    # Exact Shelly BLU H&T wire format with button press (0x3A) before temperature (0x45)
    pkt = encode_bthome_v2(
        temperature_c=-12.4,
        humidity_pct=63.0,
        battery_pct=88,
        packet_id=77,
        compact_shelly_blu=True,
        button_event=1,
    )
    r = decode_bthome_v2(pkt, mac="AA:BB:CC:DD:EE:FF", rssi=-62, now=1234.0)
    assert r.trigger_based is True
    assert r.packet_id == 77
    assert r.battery_pct == 88
    assert r.humidity_pct == 63.0
    assert r.button_event == 1
    assert r.temperature_c == -12.4
    assert r.rssi == -62

    # Malformed / unsupported / encrypted payloads rejected cleanly
    for bad in (b"", b"\x40", b"\x20\x00\x01", b"\x41\x00\x01"):
        with pytest.raises(ValueError):
            decode_bthome_v2(bad)


def test_zero_cloud_source_audit():
    """Source-string audit: verify zero cloud hostnames or hardcoded developer home paths exist in source."""
    forbidden = [
        "updates.shelly.cloud",
        "shelly.cloud",
        "discovery.meethue.com",
        "/home/chase/",
    ]
    checked = 0
    for folder in ("app/src", "sim", "kernel", "ota", "installer", "docs", "tests"):
        for p in (REPO_ROOT / folder).rglob("*"):
            if p.is_file() and p.suffix in (".py", ".java", ".xml", ".html", ".sh", ".md"):
                if p.name == "test_soak_and_bluetooth.py":
                    continue
                text = p.read_text(encoding="utf-8", errors="replace")
                checked += 1
                for needle in forbidden:
                    assert needle not in text, f"Forbidden string {needle!r} found in {p}"
    assert checked >= 25


def test_built_apk_signature_and_manifest_contract():
    import os
    ver_lines = [ln.strip() for ln in (REPO_ROOT / "VERSION").read_text(encoding="utf-8").splitlines() if ln.strip()]
    expected_ver, expected_code = ver_lines[0], ver_lines[1]
    apk = REPO_ROOT / "dist" / f"hearth-os-panel-v{expected_ver}.apk"
    if not apk.exists():
        pytest.skip("APK not built yet")
    assert apk.stat().st_size < 300 * 1024, f"APK unexpectedly large: {apk.stat().st_size} B"
    sdk_root = Path(os.environ.get("ANDROID_HOME", str(Path.home() / "Android" / "Sdk")))
    sdk = sdk_root / "build-tools" / "34.0.0"
    apksigner = str(sdk / "apksigner")
    aapt2 = str(sdk / "aapt2")
    ver = subprocess.check_output([apksigner, "verify", "--verbose", str(apk)], text=True)
    assert "Verifies" in ver and "Verified using v2 scheme (APK Signature Scheme v2): true" in ver
    badging = subprocess.check_output([aapt2, "dump", "badging", str(apk)], text=True)
    assert "package: name='org.hearthos.panel'" in badging
    assert f"versionName='{expected_ver}'" in badging
    assert f"versionCode='{expected_code}'" in badging
    assert "sdkVersion:'24'" in badging
    assert "android.permission.BLUETOOTH" in badging
    assert "android.permission.ACCESS_FINE_LOCATION" in badging
    assert "android.permission.RECEIVE_BOOT_COMPLETED" in badging
