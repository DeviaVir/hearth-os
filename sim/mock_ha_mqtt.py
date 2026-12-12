"""Local Home Assistant MQTT auto-discovery & in-memory broker simulator."""

from __future__ import annotations

import json
import time
from dataclasses import dataclass, field
from typing import Any, Callable, Dict, List, Optional


@dataclass
class MqttMessage:
    topic: str
    payload: str
    retain: bool = False
    timestamp: float = field(default_factory=time.time)


class MockHomeAssistantMqtt:
    """Simulates HA MQTT auto-discovery topics and bi-directional state/command sync."""

    def __init__(self, device_id: str = "hearth_sawd_01", device_name: str = "Bedroom Wall Display"):
        self.device_id = device_id
        self.device_name = device_name
        self.prefix = f"hearthos/{device_id}"
        self.retained: Dict[str, MqttMessage] = {}
        self.history: List[MqttMessage] = []
        self._handlers: Dict[str, Callable[[str], None]] = {}

    def publish(self, topic: str, payload: Any, retain: bool = False) -> MqttMessage:
        text = payload if isinstance(payload, str) else json.dumps(payload, separators=(",", ":"))
        msg = MqttMessage(topic=topic, payload=text, retain=retain)
        self.history.append(msg)
        if len(self.history) > 250:
            self.history = self.history[-250:]
        if retain:
            self.retained[topic] = msg
        handler = self._handlers.get(topic)
        if handler:
            handler(text)
        return msg

    def subscribe(self, topic: str, callback: Callable[[str], None]) -> None:
        self._handlers[topic] = callback

    def publish_ha_discovery(self) -> List[MqttMessage]:
        """Publish standard Home Assistant MQTT auto-discovery payloads (zero cloud)."""
        device_info = {
            "identifiers": [self.device_id],
            "name": self.device_name,
            "manufacturer": "HearthOS",
            "model": "Shelly Wall Display Gen 1 (MT6580)",
            "sw_version": "0.1.0",
        }
        msgs = []
        # Climate entity
        msgs.append(
            self.publish(
                f"homeassistant/climate/{self.device_id}/config",
                {
                    "name": "Thermostat",
                    "unique_id": f"{self.device_id}_climate",
                    "device": device_info,
                    "modes": ["off", "heat", "cool"],
                    "preset_modes": ["schedule", "manual", "eco", "away", "boost"],
                    "current_temperature_topic": f"{self.prefix}/thermostat/current_temp",
                    "temperature_state_topic": f"{self.prefix}/thermostat/target_temp",
                    "temperature_command_topic": f"{self.prefix}/thermostat/set_target",
                    "mode_state_topic": f"{self.prefix}/thermostat/mode",
                    "mode_command_topic": f"{self.prefix}/thermostat/set_mode",
                    "action_topic": f"{self.prefix}/thermostat/action",
                    "preset_mode_state_topic": f"{self.prefix}/thermostat/preset",
                    "preset_mode_command_topic": f"{self.prefix}/thermostat/set_preset",
                    "min_temp": 10.0,
                    "max_temp": 30.0,
                    "temp_step": 0.5,
                },
                retain=True,
            )
        )
        # Relay switch entity
        msgs.append(
            self.publish(
                f"homeassistant/switch/{self.device_id}_relay0/config",
                {
                    "name": "Heating Relay",
                    "unique_id": f"{self.device_id}_relay0",
                    "device": device_info,
                    "state_topic": f"{self.prefix}/relay0/state",
                    "command_topic": f"{self.prefix}/relay0/set",
                    "payload_on": "ON",
                    "payload_off": "OFF",
                },
                retain=True,
            )
        )
        # Internal compensated temperature sensor
        msgs.append(
            self.publish(
                f"homeassistant/sensor/{self.device_id}_temp/config",
                {
                    "name": "Temperature",
                    "unique_id": f"{self.device_id}_temp",
                    "device": device_info,
                    "device_class": "temperature",
                    "unit_of_measurement": "°C",
                    "state_topic": f"{self.prefix}/sensor/temperature",
                },
                retain=True,
            )
        )
        # Ambient light sensor
        msgs.append(
            self.publish(
                f"homeassistant/sensor/{self.device_id}_lux/config",
                {
                    "name": "Illuminance",
                    "unique_id": f"{self.device_id}_lux",
                    "device": device_info,
                    "device_class": "illuminance",
                    "unit_of_measurement": "lx",
                    "state_topic": f"{self.prefix}/sensor/lux",
                },
                retain=True,
            )
        )
        return msgs

    def publish_state(self, decision: dict, hal_snapshot: dict) -> None:
        self.publish(f"{self.prefix}/thermostat/current_temp", f"{decision.get('current_temp_c') or ''}", retain=True)
        self.publish(f"{self.prefix}/thermostat/target_temp", f"{decision['active_target_c']:.1f}", retain=True)
        self.publish(f"{self.prefix}/thermostat/action", decision["state"], retain=True)
        self.publish(f"{self.prefix}/relay0/state", "ON" if hal_snapshot["relay0_on"] else "OFF", retain=True)
        self.publish(f"{self.prefix}/sensor/temperature", f"{hal_snapshot['sht3x_compensated_temp_c']:.2f}", retain=True)
        self.publish(f"{self.prefix}/sensor/lux", f"{hal_snapshot['lux']:.1f}", retain=True)

    def snapshot(self) -> dict:
        return {
            "device_id": self.device_id,
            "discovery_count": sum(1 for t in self.retained if t.startswith("homeassistant/")),
            "retained_topics": {k: v.payload for k, v in self.retained.items()},
            "recent_messages": [
                {"topic": m.topic, "payload": m.payload, "retain": m.retain}
                for m in self.history[-20:]
            ],
        }
