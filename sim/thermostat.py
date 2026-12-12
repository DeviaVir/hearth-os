"""Local-first Thermostat Engine for HearthOS.

Features:
  - Heating / cooling / off / boost / eco / away modes
  - Configurable hysteresis and minimum on/off anti-short-cycle guard
  - Multi-sensor priority (BLE BTHome v2 -> external MQTT/HA -> internal SHT3x)
  - Failsafe sensor-timeout handling: falls back across sources, and if all
    sensors expire, maintains a configurable safe duty cycle (frost/comfort guard)
    instead of silently shutting off heating
  - Weekday / weekend schedules
  - Adaptive early-start preheating based on room thermal rise rate (C/hour)
  - Open-window detection via rapid negative temperature gradient with auto-resume
"""

from __future__ import annotations

import time
from collections import deque
from dataclasses import dataclass, field
from datetime import datetime
from typing import Deque, Dict, List, Optional, Tuple


@dataclass
class ScheduleEntry:
    days: Tuple[int, ...]  # 0=Mon .. 6=Sun
    hour: int
    minute: int
    target_c: float

    @property
    def minute_of_day(self) -> int:
        return self.hour * 60 + self.minute


@dataclass
class SensorSample:
    source: str  # "ble_bthome" | "external_mqtt" | "internal_sht3x"
    temp_c: float
    timestamp: float


@dataclass
class ThermostatConfig:
    mode: str = "heat"  # "heat" | "cool" | "off"
    preset: str = "schedule"  # "schedule" | "manual" | "eco" | "away" | "boost"
    target_c: float = 21.0
    eco_target_c: float = 18.5
    away_target_c: float = 16.0
    frost_protect_c: float = 7.0
    temp_offset_c: float = 0.0
    relay_inverted: bool = False
    boost_delta_c: float = 2.0
    boost_duration_s: int = 1800
    hysteresis_c: float = 0.3
    min_cycle_s: int = 120
    sensor_timeout_s: int = 300
    failsafe_duty_cycle: float = 0.25  # 25% on-duty if all sensors fail
    failsafe_period_s: int = 600
    early_start_enabled: bool = True
    heating_rate_c_per_hour: float = 1.5
    open_window_enabled: bool = True
    open_window_drop_c: float = 0.8
    open_window_window_s: int = 300
    open_window_pause_s: int = 900
    schedules: List[ScheduleEntry] = field(default_factory=lambda: [
        ScheduleEntry(days=(0, 1, 2, 3, 4), hour=6, minute=30, target_c=21.5),
        ScheduleEntry(days=(0, 1, 2, 3, 4), hour=9, minute=0, target_c=19.5),
        ScheduleEntry(days=(0, 1, 2, 3, 4), hour=17, minute=30, target_c=21.5),
        ScheduleEntry(days=(0, 1, 2, 3, 4), hour=22, minute=30, target_c=18.5),
        ScheduleEntry(days=(5, 6), hour=8, minute=0, target_c=21.5),
        ScheduleEntry(days=(5, 6), hour=23, minute=0, target_c=18.5),
    ])


@dataclass
class ThermostatDecision:
    relay_on: bool
    active_target_c: float
    current_temp_c: Optional[float]
    active_sensor: str
    state: str  # "heating" | "cooling" | "idle" | "off" | "open_window_pause" | "failsafe"
    reason: str
    early_start_active: bool = False
    open_window_active: bool = False
    failsafe_active: bool = False


class ThermostatEngine:
    """Deterministic, side-effect-free thermostat controller."""

    SENSOR_PRIORITY = ("ble_bthome", "external_mqtt", "internal_sht3x")

    def __init__(self, config: Optional[ThermostatConfig] = None):
        self.config = config or ThermostatConfig()
        self.sensors: Dict[str, SensorSample] = {}
        self.relay_on: bool = False
        self.last_switch_ts: float = -1e9
        self.boost_until_ts: float = 0.0
        self.open_window_until_ts: float = 0.0
        self._temp_history: Deque[Tuple[float, float]] = deque(maxlen=120)

    def update_sensor(self, source: str, temp_c: float, now: Optional[float] = None) -> None:
        ts = time.time() if now is None else now
        self.sensors[source] = SensorSample(source=source, temp_c=float(temp_c), timestamp=ts)

    def activate_boost(self, now: Optional[float] = None) -> None:
        ts = time.time() if now is None else now
        self.config.preset = "boost"
        self.boost_until_ts = ts + self.config.boost_duration_s

    def set_preset(self, preset: str, now: Optional[float] = None) -> None:
        if preset == "boost":
            self.activate_boost(now=now)
        else:
            self.config.preset = preset
            self.boost_until_ts = 0.0

    def set_target(self, target_c: float) -> None:
        self.config.target_c = round(max(5.0, min(32.0, float(target_c))), 1)
        if self.config.preset in ("eco", "away", "schedule"):
            self.config.preset = "manual"

    def _select_sensor(self, now: float) -> Tuple[Optional[float], str]:
        for src in self.SENSOR_PRIORITY:
            sample = self.sensors.get(src)
            if sample is not None and (now - sample.timestamp) <= self.config.sensor_timeout_s:
                return sample.temp_c, src
        return None, "none"

    def _scheduled_target(self, dt: datetime) -> Tuple[float, Optional[Tuple[int, float]]]:
        """Return (current_slot_target, next_slot_info=(minutes_until, next_target))."""
        day = dt.weekday()
        now_min = dt.hour * 60 + dt.minute
        today_slots = sorted(
            [s for s in self.config.schedules if day in s.days],
            key=lambda s: s.minute_of_day,
        )
        if not today_slots:
            return self.config.target_c, None

        active_target = today_slots[-1].target_c
        next_slot = None
        for slot in today_slots:
            if slot.minute_of_day <= now_min:
                active_target = slot.target_c
            elif next_slot is None:
                next_slot = (slot.minute_of_day - now_min, slot.target_c)

        if next_slot is None:
            tomorrow = (day + 1) % 7
            tomorrow_slots = sorted(
                [s for s in self.config.schedules if tomorrow in s.days],
                key=lambda s: s.minute_of_day,
            )
            if tomorrow_slots:
                mins = (24 * 60 - now_min) + tomorrow_slots[0].minute_of_day
                next_slot = (mins, tomorrow_slots[0].target_c)

        return active_target, next_slot

    def _check_open_window(self, current_temp: float, now: float) -> bool:
        if not self.config.open_window_enabled:
            return False
        self._temp_history.append((now, current_temp))
        cutoff = now - self.config.open_window_window_s
        while len(self._temp_history) > 1 and self._temp_history[0][0] < cutoff:
            self._temp_history.popleft()

        if now < self.open_window_until_ts:
            return True

        if len(self._temp_history) >= 2:
            oldest_t = max(t for _, t in self._temp_history)
            if (oldest_t - current_temp) >= self.config.open_window_drop_c:
                self.open_window_until_ts = now + self.config.open_window_pause_s
                return True
        return False

    def evaluate(self, now: Optional[float] = None, dt: Optional[datetime] = None) -> ThermostatDecision:
        ts = time.time() if now is None else now
        current_dt = dt or datetime.fromtimestamp(ts)

        raw_temp, sensor_src = self._select_sensor(ts)
        current_temp = round(raw_temp + self.config.temp_offset_c, 2) if raw_temp is not None else None

        if self.config.mode == "off":
            if current_temp is not None and self.config.frost_protect_c > 0.0:
                frost_on = (
                    current_temp < self.config.frost_protect_c + 0.5
                    if self.relay_on
                    else current_temp <= self.config.frost_protect_c
                )
                if frost_on:
                    self._apply_relay(True, ts, force=True)
                    return ThermostatDecision(
                        True, self.config.frost_protect_c, current_temp, sensor_src, "frost_protect", "pipe frost protection active"
                    )
            self._apply_relay(False, ts, force=True)
            return ThermostatDecision(False, self.config.target_c, current_temp, sensor_src, "off", "mode=off")

        # Expire boost automatically
        if self.config.preset == "boost" and ts >= self.boost_until_ts:
            self.config.preset = "schedule"

        # Compute effective target temperature
        early_start_active = False
        if self.config.preset == "eco":
            target_c = self.config.eco_target_c
        elif self.config.preset == "away":
            target_c = self.config.away_target_c
        elif self.config.preset == "boost":
            target_c = min(30.0, self.config.target_c + self.config.boost_delta_c)
        elif self.config.preset == "schedule":
            target_c, next_slot = self._scheduled_target(current_dt)
            if (
                self.config.early_start_enabled
                and self.config.mode == "heat"
                and current_temp is not None
                and next_slot is not None
            ):
                mins_until, next_target = next_slot
                if next_target > target_c and current_temp < next_target:
                    needed_hours = (next_target - current_temp) / max(0.2, self.config.heating_rate_c_per_hour)
                    if mins_until <= needed_hours * 60.0:
                        target_c = next_target
                        early_start_active = True
        else:
            target_c = self.config.target_c

        # Failsafe degradation when ALL sensors are stale/missing
        if current_temp is None:
            cycle_pos = (ts % self.config.failsafe_period_s) / self.config.failsafe_period_s
            want_on = (self.config.mode == "heat") and (cycle_pos < self.config.failsafe_duty_cycle)
            self._apply_relay(want_on, ts, force=True)
            return ThermostatDecision(
                relay_on=self.relay_on,
                active_target_c=target_c,
                current_temp_c=None,
                active_sensor="none",
                state="failsafe",
                reason=f"all sensors timed out >{self.config.sensor_timeout_s}s; failsafe duty {int(self.config.failsafe_duty_cycle*100)}%",
                failsafe_active=True,
            )

        # Open-window rapid-drop protection
        if self.config.mode == "heat" and self._check_open_window(current_temp, ts):
            self._apply_relay(False, ts, force=True)
            return ThermostatDecision(
                relay_on=False,
                active_target_c=target_c,
                current_temp_c=current_temp,
                active_sensor=sensor_src,
                state="open_window_pause",
                reason="rapid temperature drop detected; heating paused",
                open_window_active=True,
            )

        # Hysteresis decision
        h = self.config.hysteresis_c
        want_on = self.relay_on
        if self.config.mode == "heat":
            if current_temp <= target_c - h:
                want_on = True
            elif current_temp >= target_c + h:
                want_on = False
        elif self.config.mode == "cool":
            if current_temp >= target_c + h:
                want_on = True
            elif current_temp <= target_c - h:
                want_on = False

        self._apply_relay(want_on, ts, force=False)
        state = ("heating" if self.config.mode == "heat" else "cooling") if self.relay_on else "idle"
        return ThermostatDecision(
            relay_on=self.relay_on,
            active_target_c=round(target_c, 1),
            current_temp_c=round(current_temp, 2),
            active_sensor=sensor_src,
            state=state,
            reason=f"{state} (target={target_c:.1f}C, temp={current_temp:.2f}C, src={sensor_src})",
            early_start_active=early_start_active,
        )

    def _apply_relay(self, want_on: bool, now: float, force: bool) -> None:
        if want_on == self.relay_on:
            return
        if not force and (now - self.last_switch_ts) < self.config.min_cycle_s:
            return
        self.relay_on = want_on
        self.last_switch_ts = now
