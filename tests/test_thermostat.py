"""Phase 0 & 2 tests: Virtual HAL, BTHome v2 BLE, and ThermostatEngine safety rules."""

from datetime import datetime
from pathlib import Path

from sim.hal import VirtualWallDisplayHAL, decode_bthome_v2, encode_bthome_v2
from sim.thermostat import ThermostatConfig, ThermostatEngine


def test_virtual_hal_sysfs_and_self_heat_compensation(tmp_path: Path):
    hal = VirtualWallDisplayHAL(sysfs_root=tmp_path, ambient_temp_c=20.0, ambient_humidity_pct=48.0)
    hal.set_relay(True)
    assert (tmp_path / "sys/devices/platform/leds/red_enable").read_text().strip() == "1"
    assert hal.get_relay() is True

    hal.set_backlight(255)
    assert (tmp_path / "sys/devices/platform/leds-mt65xx/leds/lcd-backlight/brightness").read_text().strip() == "255"
    # Step physics so self-heat converges near 2.0C
    for _ in range(12):
        hal.step_physics(300.0)
    raw_t, _ = hal.read_sht3x_raw()
    comp_t, _ = hal.read_sht3x_compensated()
    assert raw_t > hal.ambient_temp_c + 1.5
    assert abs(comp_t - hal.ambient_temp_c) < 0.25


def test_bthome_v2_roundtrip_positive_and_negative():
    for t_c, h_pct, bat in [(21.34, 49.55, 97), (-4.25, 81.0, 50)]:
        payload = encode_bthome_v2(t_c, h_pct, battery_pct=bat, packet_id=42)
        dec = decode_bthome_v2(payload, mac="AA:BB:CC:DD:EE:01", now=1000.0)
        assert dec.packet_id == 42
        assert dec.battery_pct == bat
        assert dec.temperature_c == t_c
        assert dec.humidity_pct == h_pct


def test_thermostat_sensor_priority_and_failsafe_timeout():
    eng = ThermostatEngine(ThermostatConfig(preset="manual", target_c=21.0, sensor_timeout_s=300, failsafe_duty_cycle=0.25, failsafe_period_s=600))
    eng.update_sensor("internal_sht3x", 22.0, now=1000.0)
    eng.update_sensor("ble_bthome", 20.0, now=1000.0)
    d1 = eng.evaluate(now=1000.0)
    assert d1.active_sensor == "ble_bthome"
    assert d1.relay_on is True

    # BLE times out -> falls back cleanly to internal_sht3x (22.0C -> turns off)
    eng.update_sensor("internal_sht3x", 22.0, now=1400.0)
    d2 = eng.evaluate(now=1400.0)
    assert d2.active_sensor == "internal_sht3x"
    assert d2.relay_on is False

    # All sensors expire -> failsafe duty cycle activates (never silently leaves heat off!)
    d_on = eng.evaluate(now=1800.0)  # 1800 % 600 = 0 (< 150s -> ON)
    assert d_on.failsafe_active is True and d_on.state == "failsafe" and d_on.relay_on is True
    d_off = eng.evaluate(now=2100.0)  # 2100 % 600 = 300 (>= 150s -> OFF)
    assert d_off.failsafe_active is True and d_off.relay_on is False


def test_thermostat_adaptive_early_start_and_open_window():
    eng = ThermostatEngine(ThermostatConfig(preset="schedule", heating_rate_c_per_hour=1.5, early_start_enabled=True))
    # Weekday 06:00 (30 min before 06:30 21.5C slot); room at 19.5C needs 80 min -> early start triggers!
    dt_early = datetime(2026, 12, 14, 6, 0)  # Monday
    ts = dt_early.timestamp()
    eng.update_sensor("ble_bthome", 19.5, now=ts)
    dec = eng.evaluate(now=ts, dt=dt_early)
    assert dec.early_start_active is True
    assert dec.active_target_c == 21.5
    assert dec.relay_on is True

    # Open window: sudden 1.2C drop within 2 minutes pauses heating
    eng.update_sensor("ble_bthome", 18.3, now=ts + 120)
    dec_win = eng.evaluate(now=ts + 120, dt=dt_early)
    assert dec_win.open_window_active is True
    assert dec_win.state == "open_window_pause"
    assert dec_win.relay_on is False


def test_thermostat_frost_protection_and_calibration_offset():
    eng = ThermostatEngine(ThermostatConfig(mode="off", frost_protect_c=7.0, temp_offset_c=-0.5))
    # Raw 7.3C - 0.5C offset = 6.8C <= 7.0C -> frost protection activates even in mode=off!
    eng.update_sensor("ble_bthome", 7.3, now=1000.0)
    d_cold = eng.evaluate(now=1000.0)
    assert d_cold.state == "frost_protect" and d_cold.relay_on is True
    assert d_cold.current_temp_c == 6.8

    # Warms up to raw 8.5C (calibrated 8.0C > 7.5C) -> turns off
    eng.update_sensor("ble_bthome", 8.5, now=1200.0)
    d_warm = eng.evaluate(now=1200.0)
    assert d_warm.state == "off" and d_warm.relay_on is False

