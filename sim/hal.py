"""Virtual Hardware Abstraction Layer (HAL) for Shelly Wall Display Gen 1 (MT6580).

Emulates the exact verified sysfs interfaces from Stargate (X1) / k400_mt6580_32_n:
  - /sys/devices/platform/leds/red_enable                 (Relay 0, heating actuator)
  - /sys/devices/platform/leds/green_enable               (auxiliary LED/GPIO)
  - /sys/devices/platform/leds-mt65xx/leds/lcd-backlight/brightness  (0..255)
  - /sys/devices/platform/sht3x-user/sht3x_access         ("temp:humidity")
  - /sys/class/thermal/thermal_zone{0..3}/temp            (millidegrees C)
  - Ambient light sensor so6212d (lux)
  - Passive BLE BTHome v2 advertisements (Shelly BLU H&T compact 0x2E/0x3A/0x45 & high-res 0x02/0x03)
"""

from __future__ import annotations

import math
import struct
import time
from dataclasses import dataclass, field
from pathlib import Path
from typing import Dict, Optional, Tuple


BTHOME_V2_UUID_LE = b"\xd2\xfc"  # 0xFCD2

# Known BTHome v2 object payload byte lengths so unknown/auxiliary objects (like 0x3A button
# on Shelly BLU H&T) are skipped safely without aborting before 0x45 temperature!
BTHOME_V2_OBJECT_LENGTHS: Dict[int, int] = {
    0x00: 1,  # packet id (uint8)
    0x01: 1,  # battery (uint8, %)
    0x02: 2,  # temperature (sint16 * 0.01 C)
    0x03: 2,  # humidity (uint16 * 0.01 %)
    0x04: 3,  # pressure (uint24 * 0.01 hPa)
    0x05: 3,  # illuminance (uint24 * 0.01 lux)
    0x0C: 2,  # voltage (uint16 * 0.001 V)
    0x10: 1,  # power binary
    0x11: 1,  # opening binary
    0x21: 1,  # motion binary
    0x2D: 1,  # window binary
    0x2E: 1,  # humidity (uint8, %) — Shelly BLU H&T compact
    0x3A: 1,  # button event (uint8) — Shelly BLU H&T button!
    0x3F: 2,  # rotation (sint16 * 0.1 deg)
    0x45: 2,  # temperature (sint16 * 0.1 C) — Shelly BLU H&T compact
}


@dataclass
class BTHomeReading:
    mac: str
    packet_id: Optional[int] = None
    battery_pct: Optional[int] = None
    temperature_c: Optional[float] = None
    humidity_pct: Optional[float] = None
    button_event: Optional[int] = None
    trigger_based: bool = False
    rssi: int = -58
    timestamp: float = field(default_factory=time.time)


def encode_bthome_v2(
    temperature_c: float,
    humidity_pct: float,
    battery_pct: int = 98,
    packet_id: int = 1,
    compact_shelly_blu: bool = False,
    button_event: Optional[int] = None,
) -> bytes:
    """Encode a Shelly BLU H&T compatible BTHome v2 service data payload (UUID 0xFCD2).

    When compact_shelly_blu=True, emits the exact Shelly BLU H&T wire order:
      0x00 (pid), 0x01 (battery), 0x2E (uint8 humidity), [0x3A button], 0x45 (sint16*0.1 temp).
    """
    header = 0x44 if button_event is not None else 0x40  # v2, unencrypted, optional trigger bit
    out = bytearray([header])
    out.extend([0x00, packet_id & 0xFF])
    out.extend([0x01, max(0, min(100, int(battery_pct)))])
    if compact_shelly_blu:
        out.extend([0x2E, max(0, min(100, int(round(humidity_pct))))])
        if button_event is not None:
            out.extend([0x3A, button_event & 0xFF])
        temp_raw = int(round(temperature_c * 10))
        out.append(0x45)
        out.extend(struct.pack("<h", max(-32768, min(32767, temp_raw))))
    else:
        temp_raw = int(round(temperature_c * 100))
        out.append(0x02)
        out.extend(struct.pack("<h", max(-32768, min(32767, temp_raw))))
        hum_raw = int(round(humidity_pct * 100))
        out.append(0x03)
        out.extend(struct.pack("<H", max(0, min(10000, hum_raw))))
        if button_event is not None:
            out.extend([0x3A, button_event & 0xFF])
    return bytes(out)


def decode_bthome_v2(
    payload: bytes,
    mac: str = "00:00:00:00:00:00",
    rssi: int = -58,
    now: Optional[float] = None,
) -> BTHomeReading:
    """Parse an unencrypted BTHome v2 service data payload (UUID 0xFCD2)."""
    if len(payload) < 2:
        raise ValueError("BTHome v2 payload too short")
    header = payload[0]
    version = (header >> 5) & 0x07
    encrypted = bool(header & 0x01)
    trigger_based = bool(header & 0x04)
    if version != 2:
        raise ValueError(f"Unsupported BTHome version: {version}")
    if encrypted:
        raise ValueError("Encrypted BTHome v2 payload not supported in unencrypted parser")

    reading = BTHomeReading(
        mac=mac,
        trigger_based=trigger_based,
        rssi=rssi,
        timestamp=time.time() if now is None else now,
    )
    idx = 1
    while idx < len(payload):
        obj_id = payload[idx]
        idx += 1
        obj_len = BTHOME_V2_OBJECT_LENGTHS.get(obj_id)
        if obj_len is None or idx + obj_len > len(payload):
            break
        if obj_id == 0x00:
            reading.packet_id = payload[idx]
        elif obj_id == 0x01:
            reading.battery_pct = payload[idx]
        elif obj_id == 0x02:
            raw = struct.unpack_from("<h", payload, idx)[0]
            reading.temperature_c = round(raw * 0.01, 2)
        elif obj_id == 0x03:
            raw = struct.unpack_from("<H", payload, idx)[0]
            reading.humidity_pct = round(raw * 0.01, 2)
        elif obj_id == 0x2E:
            reading.humidity_pct = float(payload[idx])
        elif obj_id == 0x3A:
            reading.button_event = payload[idx]
        elif obj_id == 0x45:
            raw = struct.unpack_from("<h", payload, idx)[0]
            reading.temperature_c = round(raw * 0.1, 2)
        idx += obj_len
    return reading


class VirtualWallDisplayHAL:
    """Simulated Shelly Wall Display Gen 1 hardware with optional real sysfs backing tree."""

    def __init__(self, sysfs_root: Optional[Path] = None, ambient_temp_c: float = 20.5, ambient_humidity_pct: float = 46.0):
        self.sysfs_root = Path(sysfs_root) if sysfs_root else None
        self.ambient_temp_c = ambient_temp_c
        self.ambient_humidity_pct = ambient_humidity_pct
        self.relay0_on = False
        self.backlight = 140  # 0..255
        self.lux = 120.0
        self.self_heat_offset_c = 1.6  # equilibrium self-heat at moderate brightness
        self.max_self_heat_c = 2.0
        self.cpu_temp_c = 42.0
        self.pmic_temp_c = 33.0
        self.screen_sleeping = False
        self.last_touch_ts = time.time()
        self.ble_readings: Dict[str, BTHomeReading] = {}
        self.window_open = False
        self._packet_seq = 0

        if self.sysfs_root:
            self._init_sysfs_tree()
            self.sync_to_sysfs()

    def _init_sysfs_tree(self) -> None:
        assert self.sysfs_root is not None
        dirs = [
            "sys/devices/platform/leds",
            "sys/devices/platform/leds-mt65xx/leds/lcd-backlight",
            "sys/devices/platform/sht3x-user",
            "sys/class/thermal/thermal_zone0",
            "sys/class/thermal/thermal_zone1",
            "sys/class/thermal/thermal_zone2",
            "sys/class/thermal/thermal_zone3",
        ]
        for rel in dirs:
            (self.sysfs_root / rel).mkdir(parents=True, exist_ok=True)
        for idx, name in enumerate(["cpu-sysrst", "pmic-sysrst", "wmt-pa1", "cl-backlight02"]):
            (self.sysfs_root / f"sys/class/thermal/thermal_zone{idx}/type").write_text(name + "\n")

    def sync_to_sysfs(self) -> None:
        if not self.sysfs_root:
            return
        (self.sysfs_root / "sys/devices/platform/leds/red_enable").write_text("1\n" if self.relay0_on else "0\n")
        (self.sysfs_root / "sys/devices/platform/leds-mt65xx/leds/lcd-backlight/brightness").write_text(f"{self.backlight}\n")
        raw_t, raw_h = self.read_sht3x_raw()
        (self.sysfs_root / "sys/devices/platform/sht3x-user/sht3x_access").write_text(f"{raw_t:.2f}:{raw_h:.2f}\n")
        temps_mc = [
            int(self.cpu_temp_c * 1000),
            int(self.pmic_temp_c * 1000),
            int((self.cpu_temp_c - 5.0) * 1000),
            int((28.0 + (self.backlight / 255.0) * 12.0) * 1000),
        ]
        for idx, val in enumerate(temps_mc):
            (self.sysfs_root / f"sys/class/thermal/thermal_zone{idx}/temp").write_text(f"{val}\n")

    def set_relay(self, on: bool) -> None:
        self.relay0_on = bool(on)
        self.sync_to_sysfs()

    def get_relay(self) -> bool:
        if self.sysfs_root:
            txt = (self.sysfs_root / "sys/devices/platform/leds/red_enable").read_text().strip()
            self.relay0_on = txt == "1"
        return self.relay0_on

    def set_backlight(self, level: int) -> None:
        self.backlight = max(0, min(255, int(level)))
        self.screen_sleeping = self.backlight <= 1
        self.sync_to_sysfs()

    def read_sht3x_raw(self) -> Tuple[float, float]:
        return (round(self.ambient_temp_c + self.self_heat_offset_c, 2), round(self.ambient_humidity_pct, 2))

    def read_sht3x_compensated(self) -> Tuple[float, float]:
        raw_t, raw_h = self.read_sht3x_raw()
        return (round(raw_t - self.estimated_self_heat_c(), 2), raw_h)

    def estimated_self_heat_c(self) -> float:
        return round(0.7 + (self.backlight / 255.0) * 1.3, 2)

    def step_physics(self, dt_seconds: float, outdoor_temp_c: float = 8.0, heater_power_c_per_hour: float = 1.8) -> None:
        dt_hours = dt_seconds / 3600.0
        loss_rate = 0.25 if not self.window_open else 2.4
        delta_out = self.ambient_temp_c - outdoor_temp_c
        cooling = (delta_out / 10.0) * loss_rate * dt_hours
        heating = heater_power_c_per_hour * dt_hours if self.relay0_on else 0.0
        self.ambient_temp_c = round(self.ambient_temp_c + heating - cooling, 3)

        target_heat = 0.7 + (self.backlight / 255.0) * 1.3
        tau = 360.0
        alpha = 1.0 - math.exp(-dt_seconds / tau)
        self.self_heat_offset_c += (target_heat - self.self_heat_offset_c) * alpha
        self.cpu_temp_c = round(38.0 + (self.backlight / 255.0) * 6.0 + (1.0 if self.relay0_on else 0.0), 1)
        self.sync_to_sysfs()

    def emit_ble_ht(
        self,
        mac: str = "AA:BB:CC:DD:EE:01",
        battery_pct: int = 96,
        compact_shelly_blu: bool = True,
        now: Optional[float] = None,
    ) -> BTHomeReading:
        self._packet_seq = (self._packet_seq + 1) & 0xFF
        payload = encode_bthome_v2(
            temperature_c=self.ambient_temp_c,
            humidity_pct=self.ambient_humidity_pct,
            battery_pct=battery_pct,
            packet_id=self._packet_seq,
            compact_shelly_blu=compact_shelly_blu,
        )
        reading = decode_bthome_v2(payload, mac=mac, now=now)
        self.ble_readings[mac] = reading
        return reading

    def snapshot(self) -> dict:
        raw_t, raw_h = self.read_sht3x_raw()
        comp_t, _ = self.read_sht3x_compensated()
        return {
            "ambient_temp_c": round(self.ambient_temp_c, 2),
            "ambient_humidity_pct": round(self.ambient_humidity_pct, 1),
            "sht3x_raw_temp_c": raw_t,
            "sht3x_compensated_temp_c": comp_t,
            "self_heat_offset_c": round(self.self_heat_offset_c, 2),
            "relay0_on": self.relay0_on,
            "backlight": self.backlight,
            "screen_sleeping": self.screen_sleeping,
            "lux": round(self.lux, 1),
            "cpu_temp_c": self.cpu_temp_c,
            "pmic_temp_c": self.pmic_temp_c,
            "window_open": self.window_open,
            "ble_sensors": {
                mac: {
                    "temperature_c": r.temperature_c,
                    "humidity_pct": r.humidity_pct,
                    "battery_pct": r.battery_pct,
                    "rssi": r.rssi,
                    "packet_id": r.packet_id,
                    "timestamp": r.timestamp,
                }
                for mac, r in self.ble_readings.items()
            },
        }
