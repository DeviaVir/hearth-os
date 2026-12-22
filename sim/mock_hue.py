"""Local Philips Hue Bridge v2 CLIP API + SSE eventstream simulator.

Implements the exact Hue Bridge v2 local LAN protocol:
  - POST /api                          -> link-button pairing (error 101 if not pressed)
  - GET  /clip/v2/resource/light       -> individual lights with on/dimming/mirek
  - PUT  /clip/v2/resource/light/{id}  -> toggle, dim, color temperature
  - GET  /clip/v2/resource/room        -> rooms bound to grouped_light IDs
  - GET  /clip/v2/resource/zone        -> zones bound to grouped_light IDs
  - GET  /clip/v2/resource/grouped_light
  - PUT  /clip/v2/resource/grouped_light/{id}
  - GET  /clip/v2/resource/scene       -> scenes (Relax, Concentrate, Nightlight, Energize)
  - PUT  /clip/v2/resource/scene/{id}  -> recall scene (updates all lights in room)
  - GET  /eventstream/clip/v2          -> real-time Server-Sent Events (SSE)
"""

from __future__ import annotations

import asyncio
import json
import secrets
import time
from dataclasses import dataclass, field
from typing import Any, Dict, List, Optional, Set


@dataclass
class HueLight:
    id: str
    name: str
    room_id: str
    on: bool = True
    brightness: float = 75.0  # 0..100
    mirek: int = 340  # 153 (6500K cool) .. 500 (2000K warm)

    def to_clip_v2(self) -> dict:
        return {
            "id": self.id,
            "type": "light",
            "owner": {"rid": f"dev-{self.id}", "rtype": "device"},
            "metadata": {"name": self.name, "archetype": "sultan_bulb"},
            "on": {"on": self.on},
            "dimming": {"brightness": round(self.brightness, 1)},
            "color_temperature": {"mirek": self.mirek, "mirek_schema": {"mirek_minimum": 153, "mirek_maximum": 500}},
        }


@dataclass
class HueScene:
    id: str
    name: str
    group_id: str
    on: bool
    brightness: float
    mirek: int

    def to_clip_v2(self) -> dict:
        return {
            "id": self.id,
            "type": "scene",
            "metadata": {"name": self.name},
            "group": {"rid": self.group_id, "rtype": "room"},
            "status": {"active": "inactive"},
        }


class MockHueBridge:
    """In-memory Philips Hue Bridge v2 simulator with SSE event fan-out."""

    def __init__(self, bridge_id: str = "001788FFFE102030"):
        self.bridge_id = bridge_id
        self.link_button_pressed: bool = False
        self.authorized_keys: Set[str] = {"hearth-sim-demo-key"}
        self._sse_subscribers: List[asyncio.Queue] = []

        self.rooms: Dict[str, dict] = {
            "room-bedroom": {
                "id": "room-bedroom",
                "type": "room",
                "metadata": {"name": "Bedroom", "archetype": "bedroom"},
                "services": [{"rid": "grp-bedroom", "rtype": "grouped_light"}],
                "children": [{"rid": "light-bed-left", "rtype": "light"}, {"rid": "light-bed-right", "rtype": "light"}],
            },
            "room-living": {
                "id": "room-living",
                "type": "room",
                "metadata": {"name": "Living Room", "archetype": "living_room"},
                "services": [{"rid": "grp-living", "rtype": "grouped_light"}],
                "children": [{"rid": "dev-light-ceiling", "rtype": "device"}, {"rid": "dev-light-floor", "rtype": "device"}],
            },
        }
        self.zones: Dict[str, dict] = {
            "zone-downstairs": {
                "id": "zone-downstairs",
                "type": "zone",
                "metadata": {"name": "All Lights", "archetype": "home"},
                "services": [{"rid": "grp-all", "rtype": "grouped_light"}],
            }
        }
        self.lights: Dict[str, HueLight] = {
            "light-bed-left": HueLight("light-bed-left", "Bedside Left", "room-bedroom", True, 45.0, 420),
            "light-bed-right": HueLight("light-bed-right", "Bedside Right", "room-bedroom", True, 45.0, 420),
            "light-ceiling": HueLight("light-ceiling", "Ceiling", "room-living", False, 80.0, 290),
            "light-floor": HueLight("light-floor", "Floor Lamp", "room-living", True, 65.0, 380),
        }
        self.scenes: Dict[str, HueScene] = {
            "scene-relax": HueScene("scene-relax", "Relax", "room-bedroom", True, 50.0, 447),
            "scene-read": HueScene("scene-read", "Read", "room-bedroom", True, 85.0, 343),
            "scene-nightlight": HueScene("scene-nightlight", "Nightlight", "room-bedroom", True, 5.0, 500),
            "scene-bright": HueScene("scene-bright", "Bright", "room-living", True, 100.0, 250),
        }
        self.devices: Dict[str, dict] = {
            "dev-motion-hallway": {"id": "dev-motion-hallway", "type": "device", "metadata": {"name": "Hallway Motion"}},
            "dev-motion-office": {"id": "dev-motion-office", "type": "device", "metadata": {"name": "Office Motion"}},
        }
        self.motion_sensors: Dict[str, dict] = {
            "motion-hallway": {
                "id": "motion-hallway",
                "type": "motion",
                "owner": {"rid": "dev-motion-hallway", "rtype": "device"},
                "enabled": True,
                "motion": {"motion": False, "motion_valid": True, "motion_report": {"motion": False}},
            },
            "motion-office": {
                "id": "motion-office",
                "type": "motion",
                "owner": {"rid": "dev-motion-office", "rtype": "device"},
                "enabled": True,
                "motion": {"motion": False, "motion_valid": True, "motion_report": {"motion": False}},
            },
        }
        self.active_scene_id: Optional[str] = "scene-relax"
        self.event_log: List[dict] = []

    def press_link_button(self, pressed: bool = True) -> None:
        self.link_button_pressed = pressed

    def pair(self, devicetype: str = "hearthos#panel") -> List[dict]:
        if not self.link_button_pressed:
            return [{"error": {"type": 101, "address": "", "description": "link button not pressed"}}]
        app_key = secrets.token_hex(20)
        client_key = secrets.token_hex(16).upper()
        self.authorized_keys.add(app_key)
        self.link_button_pressed = False
        return [{"success": {"username": app_key, "clientkey": client_key}}]

    def is_authorized(self, app_key: Optional[str]) -> bool:
        return bool(app_key and app_key in self.authorized_keys)

    def _emit_event(self, items: List[dict]) -> None:
        ev = {
            "creationtime": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime()),
            "id": secrets.token_hex(8),
            "type": "update",
            "data": items,
        }
        self.event_log.append(ev)
        if len(self.event_log) > 200:
            self.event_log = self.event_log[-200:]
        payload = [ev]
        for q in list(self._sse_subscribers):
            try:
                q.put_nowait(payload)
            except asyncio.QueueFull:
                pass

    def subscribe_sse(self) -> asyncio.Queue:
        q: asyncio.Queue = asyncio.Queue(maxsize=64)
        self._sse_subscribers.append(q)
        return q

    def unsubscribe_sse(self, q: asyncio.Queue) -> None:
        if q in self._sse_subscribers:
            self._sse_subscribers.remove(q)

    def get_grouped_lights(self) -> List[dict]:
        groups = []
        for grp_id, room_filter in [
            ("grp-bedroom", "room-bedroom"),
            ("grp-living", "room-living"),
            ("grp-all", None),
        ]:
            members = [l for l in self.lights.values() if room_filter is None or l.room_id == room_filter]
            any_on = any(l.on for l in members)
            avg_bri = sum(l.brightness for l in members) / len(members) if members else 0.0
            groups.append({
                "id": grp_id,
                "type": "grouped_light",
                "on": {"on": any_on},
                "dimming": {"brightness": round(avg_bri, 1)},
            })
        return groups

    def update_light(self, light_id: str, body: dict) -> dict:
        if light_id not in self.lights:
            raise KeyError(f"Unknown light {light_id}")
        light = self.lights[light_id]
        if "on" in body and isinstance(body["on"], dict):
            light.on = bool(body["on"].get("on", light.on))
        if "dimming" in body and isinstance(body["dimming"], dict):
            light.brightness = max(1.0, min(100.0, float(body["dimming"].get("brightness", light.brightness))))
        if "color_temperature" in body and isinstance(body["color_temperature"], dict):
            mirek = body["color_temperature"].get("mirek")
            if mirek is not None:
                light.mirek = max(153, min(500, int(mirek)))
        self.active_scene_id = None
        self._emit_event([light.to_clip_v2()])
        return {"errors": [], "data": [{"rid": light.id, "rtype": "light"}]}

    def update_grouped_light(self, grp_id: str, body: dict) -> dict:
        mapping = {"grp-bedroom": "room-bedroom", "grp-living": "room-living", "grp-all": None}
        if grp_id not in mapping:
            raise KeyError(f"Unknown grouped_light {grp_id}")
        room_filter = mapping[grp_id]
        changed = []
        for light in self.lights.values():
            if room_filter is None or light.room_id == room_filter:
                if "on" in body and isinstance(body["on"], dict):
                    light.on = bool(body["on"].get("on", light.on))
                if "dimming" in body and isinstance(body["dimming"], dict):
                    light.brightness = max(1.0, min(100.0, float(body["dimming"].get("brightness", light.brightness))))
                if "color_temperature" in body and isinstance(body["color_temperature"], dict):
                    mirek = body["color_temperature"].get("mirek")
                    if mirek is not None:
                        light.mirek = max(153, min(500, int(mirek)))
                changed.append(light.to_clip_v2())
        self.active_scene_id = None
        if changed:
            self._emit_event(changed)
        return {"errors": [], "data": [{"rid": grp_id, "rtype": "grouped_light"}]}

    def recall_scene(self, scene_id: str) -> dict:
        if scene_id not in self.scenes:
            raise KeyError(f"Unknown scene {scene_id}")
        scene = self.scenes[scene_id]
        changed = []
        for light in self.lights.values():
            if light.room_id == scene.group_id:
                light.on = scene.on
                light.brightness = scene.brightness
                light.mirek = scene.mirek
                changed.append(light.to_clip_v2())
        self.active_scene_id = scene.id
        if changed:
            self._emit_event(changed)
        return {"errors": [], "data": [{"rid": scene.id, "rtype": "scene"}]}

    def trigger_motion(self, motion_id: str, detected: bool = True) -> dict:
        if motion_id not in self.motion_sensors:
            raise KeyError(f"Unknown motion sensor {motion_id}")
        sensor = self.motion_sensors[motion_id]
        sensor["motion"] = {
            "motion": bool(detected),
            "motion_valid": True,
            "motion_report": {"motion": bool(detected), "changed": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())},
        }
        self._emit_event([sensor])
        return {"errors": [], "data": [{"rid": motion_id, "rtype": "motion"}]}

    def snapshot(self) -> dict:
        return {
            "bridge_id": self.bridge_id,
            "link_button_pressed": self.link_button_pressed,
            "active_scene_id": self.active_scene_id,
            "rooms": list(self.rooms.values()),
            "zones": list(self.zones.values()),
            "grouped_lights": self.get_grouped_lights(),
            "lights": [l.to_clip_v2() for l in self.lights.values()],
            "scenes": [
                {
                    **s.to_clip_v2(),
                    "status": {"active": "static" if s.id == self.active_scene_id else "inactive"},
                }
                for s in self.scenes.values()
            ],
        }
