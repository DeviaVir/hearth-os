"""FastAPI server for Phase 0 HearthOS Simulator + 720x720 Interactive Panel Preview.

Exposes:
  - GET  /                              -> Interactive 720x720 wall display + hardware simulator UI
  - GET  /api/state                     -> Combined HAL + Thermostat + Hue + HA/MQTT + OTA state
  - POST /api/thermostat/target         -> Set target temperature
  - POST /api/thermostat/preset         -> Set preset (schedule|manual|eco|away|boost)
  - POST /api/thermostat/mode           -> Set mode (heat|cool|off)
  - POST /api/hal/backlight             -> Set backlight / sleep mode
  - POST /api/hal/environment           -> Adjust ambient temp, lux, window_open, BLE fault
  - POST /api/hal/step                  -> Advance thermal simulation by N seconds
  - POST /api/hue/pair                  -> Local Hue Bridge link-button pairing
  - GET/PUT /hue/clip/v2/...            -> Authentic Hue Bridge v2 CLIP API
  - GET  /hue/eventstream/clip/v2       -> Authentic Hue Bridge v2 SSE event stream
  - WS   /ws                            -> Real-time UI state stream
"""

from __future__ import annotations

import asyncio
import json
import time
from dataclasses import asdict
from pathlib import Path
from typing import List, Optional

from fastapi import FastAPI, Header, HTTPException, Request, WebSocket, WebSocketDisconnect
from fastapi.responses import HTMLResponse, StreamingResponse

from sim.hal import VirtualWallDisplayHAL
from sim.mock_ha_mqtt import MockHomeAssistantMqtt
from sim.mock_hue import MockHueBridge
from sim.thermostat import ThermostatConfig, ThermostatEngine


class HearthSimRuntime:
    def __init__(self, sysfs_root: Optional[Path] = None):
        self.hal = VirtualWallDisplayHAL(sysfs_root=sysfs_root)
        self.thermostat = ThermostatEngine(ThermostatConfig())
        self.hue = MockHueBridge()
        self.mqtt = MockHomeAssistantMqtt()
        self.ble_enabled = True
        self.night_mode_lux_threshold = 8.0
        self.ota_status = {
            "version": "0.10.1",
            "channel": "github-releases",
            "auto_check": True,
            "manifest_url": "https://github.com/DeviaVir/hearth-os/releases/latest/download/manifest.json",
            "signature_verified": True,
            "boot_health": "healthy",
        }
        self.media_tab_mode = "audio"
        self.camera = {
            "name": "Entrance",
            "active_index": 0,
            "cameras": ["Entrance", "Driveway", "Garden"],
            "configured": True,
            "streaming": True,
            "fps": 12.0,
            "crop_mode": "fill",
            "ring_active": False,
        }
        self._ws_clients: List[WebSocket] = []

        self.mqtt.publish_ha_discovery()
        self.mqtt.subscribe(f"{self.mqtt.prefix}/thermostat/set_target", lambda v: self.thermostat.set_target(float(v)))
        self.mqtt.subscribe(f"{self.mqtt.prefix}/thermostat/set_preset", lambda v: self.thermostat.set_preset(v.strip()))
        self.mqtt.subscribe(f"{self.mqtt.prefix}/external/temperature", lambda v: self.thermostat.update_sensor("external_mqtt", float(v)))

        # Explicit simulation clock & cached decision (GET /api/state never mutates engine!)
        self.sim_time: float = time.time()
        self.manual_wake_until: float = 0.0
        self._last_decision = None

        # Seed initial sensors and evaluate
        self.tick(0.0)

    def tick(self, dt_seconds: float = 0.0) -> dict:
        if dt_seconds > 0:
            self.sim_time += dt_seconds
            self.hal.step_physics(dt_seconds)
        now = self.sim_time
        comp_t, _ = self.hal.read_sht3x_compensated()
        self.thermostat.update_sensor("internal_sht3x", comp_t, now=now)
        if self.ble_enabled:
            reading = self.hal.emit_ble_ht(now=now)
            if reading.temperature_c is not None:
                self.thermostat.update_sensor("ble_bthome", reading.temperature_c, now=now)
        decision = self.thermostat.evaluate(now=now)
        self._last_decision = decision
        self.hal.set_relay(decision.relay_on)
        self.mqtt.publish_state(asdict(decision), self.hal.snapshot())
        return self.state()

    def state(self) -> dict:
        decision = self._last_decision or self.thermostat.evaluate(now=self.sim_time)
        awake_grace = self.sim_time < self.manual_wake_until
        night_mode = (not awake_grace) and (self.hal.lux <= self.night_mode_lux_threshold or self.hal.screen_sleeping)
        return {
            "hal": self.hal.snapshot(),
            "thermostat": {
                **asdict(decision),
                "mode": self.thermostat.config.mode,
                "preset": self.thermostat.config.preset,
                "hysteresis_c": self.thermostat.config.hysteresis_c,
                "ble_enabled": self.ble_enabled,
            },
            "hue": self.hue.snapshot(),
            "mqtt": self.mqtt.snapshot(),
            "ota": self.ota_status,
            "media_tab_mode": self.media_tab_mode,
            "camera": self.camera,
            "night_mode": night_mode,
        }

    async def broadcast(self) -> None:
        payload = json.dumps(self.state())
        dead = []
        for ws in self._ws_clients:
            try:
                await ws.send_text(payload)
            except Exception:
                dead.append(ws)
        for ws in dead:
            if ws in self._ws_clients:
                self._ws_clients.remove(ws)


def create_app(sysfs_root: Optional[Path] = None) -> FastAPI:
    app = FastAPI(title="HearthOS Phase 0 Simulator & 720x720 Preview")
    rt = HearthSimRuntime(sysfs_root=sysfs_root)
    app.state.runtime = rt
    static_html = Path(__file__).parent / "static" / "index.html"

    @app.get("/", response_class=HTMLResponse)
    async def index():
        return static_html.read_text(encoding="utf-8")

    @app.get("/api/state")
    async def get_state():
        return rt.state()

    @app.post("/api/thermostat/target")
    async def set_target(body: dict):
        rt.thermostat.set_target(float(body["target_c"]))
        st = rt.tick(0.0)
        await rt.broadcast()
        return st

    @app.post("/api/thermostat/preset")
    async def set_preset(body: dict):
        rt.thermostat.set_preset(str(body["preset"]))
        st = rt.tick(0.0)
        await rt.broadcast()
        return st

    @app.post("/api/thermostat/mode")
    async def set_mode(body: dict):
        mode = str(body["mode"])
        if mode not in ("heat", "cool", "off"):
            raise HTTPException(400, "mode must be heat|cool|off")
        rt.thermostat.config.mode = mode
        st = rt.tick(0.0)
        await rt.broadcast()
        return st

    @app.post("/api/hal/backlight")
    async def set_backlight(body: dict):
        bri = int(body["brightness"])
        rt.hal.set_backlight(bri)
        rt.manual_wake_until = (rt.sim_time + 45.0) if bri > 5 else 0.0
        st = rt.state()
        await rt.broadcast()
        return st

    @app.post("/api/hal/environment")
    async def set_environment(body: dict):
        if "ambient_temp_c" in body:
            rt.hal.ambient_temp_c = float(body["ambient_temp_c"])
        if "lux" in body:
            rt.hal.lux = float(body["lux"])
        if "window_open" in body:
            rt.hal.window_open = bool(body["window_open"])
        if "ble_enabled" in body:
            rt.ble_enabled = bool(body["ble_enabled"])
        if "link_button_pressed" in body:
            rt.hue.press_link_button(bool(body["link_button_pressed"]))
        st = rt.tick(0.0)
        await rt.broadcast()
        return st

    @app.post("/api/hal/step")
    async def step_sim(body: dict):
        dt = float(body.get("seconds", 60))
        st = rt.tick(dt)
        await rt.broadcast()
        return st

    @app.post("/api/camera")
    async def camera_cmd(body: dict):
        action = str(body.get("action", "status")).lower()
        if action == "mode":
            m = str(body.get("mediaTabMode", "audio")).lower()
            rt.media_tab_mode = "camera" if m == "camera" else "audio"
        elif action == "ring":
            rt.media_tab_mode = "camera"
            rt.camera["ring_active"] = True
            rt.manual_wake_until = rt.sim_time + 30.0
            rt.hal.set_backlight(150)
        elif action == "dismiss":
            rt.camera["ring_active"] = False
        elif action == "crop":
            rt.camera["crop_mode"] = "fit" if rt.camera["crop_mode"] == "fill" else "fill"
        elif action == "next":
            cams = rt.camera.get("cameras", ["Entrance"])
            idx = (int(rt.camera.get("active_index", 0)) + 1) % len(cams)
            rt.camera["active_index"] = idx
            rt.camera["name"] = cams[idx]
        st = rt.state()
        await rt.broadcast()
        return st

    # ---- Authentic Local Philips Hue Bridge v2 CLIP API ----
    def _check_hue_auth(hue_application_key: Optional[str]) -> None:
        if not rt.hue.is_authorized(hue_application_key):
            raise HTTPException(403, "unauthorized hue-application-key")

    @app.post("/hue/api")
    async def hue_pair(body: dict):
        res = rt.hue.pair(body.get("devicetype", "hearthos#panel"))
        await rt.broadcast()
        return res

    @app.get("/hue/clip/v2/resource/light")
    async def hue_lights(hue_application_key: Optional[str] = Header(None)):
        _check_hue_auth(hue_application_key)
        return {"errors": [], "data": [l.to_clip_v2() for l in rt.hue.lights.values()]}

    @app.get("/hue/clip/v2/resource/room")
    async def hue_rooms(hue_application_key: Optional[str] = Header(None)):
        _check_hue_auth(hue_application_key)
        return {"errors": [], "data": list(rt.hue.rooms.values())}

    @app.get("/hue/clip/v2/resource/zone")
    async def hue_zones(hue_application_key: Optional[str] = Header(None)):
        _check_hue_auth(hue_application_key)
        return {"errors": [], "data": list(rt.hue.zones.values())}

    @app.get("/hue/clip/v2/resource/grouped_light")
    async def hue_grouped_lights(hue_application_key: Optional[str] = Header(None)):
        _check_hue_auth(hue_application_key)
        return {"errors": [], "data": rt.hue.get_grouped_lights()}

    @app.get("/hue/clip/v2/resource/scene")
    async def hue_scenes(hue_application_key: Optional[str] = Header(None)):
        _check_hue_auth(hue_application_key)
        return {"errors": [], "data": [s.to_clip_v2() for s in rt.hue.scenes.values()]}

    @app.get("/hue/clip/v2/resource/device")
    async def hue_devices(hue_application_key: Optional[str] = Header(None)):
        _check_hue_auth(hue_application_key)
        return {"errors": [], "data": list(rt.hue.devices.values())}

    @app.get("/hue/clip/v2/resource/motion")
    async def hue_motion(hue_application_key: Optional[str] = Header(None)):
        _check_hue_auth(hue_application_key)
        return {"errors": [], "data": list(rt.hue.motion_sensors.values())}

    @app.post("/hue/clip/v2/resource/motion/{motion_id}/trigger")
    async def hue_trigger_motion(motion_id: str, body: dict, hue_application_key: Optional[str] = Header(None)):
        _check_hue_auth(hue_application_key)
        try:
            res = rt.hue.trigger_motion(motion_id, bool(body.get("motion", True)))
        except KeyError as exc:
            raise HTTPException(404, str(exc))
        await rt.broadcast()
        return res

    @app.put("/hue/clip/v2/resource/light/{light_id}")
    async def hue_put_light(light_id: str, body: dict, hue_application_key: Optional[str] = Header(None)):
        _check_hue_auth(hue_application_key)
        try:
            res = rt.hue.update_light(light_id, body)
        except KeyError as exc:
            raise HTTPException(404, str(exc))
        await rt.broadcast()
        return res

    @app.put("/hue/clip/v2/resource/grouped_light/{grp_id}")
    async def hue_put_grouped(grp_id: str, body: dict, hue_application_key: Optional[str] = Header(None)):
        _check_hue_auth(hue_application_key)
        try:
            res = rt.hue.update_grouped_light(grp_id, body)
        except KeyError as exc:
            raise HTTPException(404, str(exc))
        await rt.broadcast()
        return res

    @app.put("/hue/clip/v2/resource/scene/{scene_id}")
    async def hue_put_scene(scene_id: str, body: dict, hue_application_key: Optional[str] = Header(None)):
        _check_hue_auth(hue_application_key)
        try:
            res = rt.hue.recall_scene(scene_id)
        except KeyError as exc:
            raise HTTPException(404, str(exc))
        await rt.broadcast()
        return res

    @app.get("/hue/eventstream/clip/v2")
    async def hue_sse(request: Request, hue_application_key: Optional[str] = Header(None)):
        _check_hue_auth(hue_application_key)
        q = rt.hue.subscribe_sse()

        async def gen():
            try:
                yield ": hi\n\n"
                while True:
                    if await request.is_disconnected():
                        break
                    try:
                        item = await asyncio.wait_for(q.get(), timeout=15.0)
                        yield f"data: {json.dumps(item)}\n\n"
                    except asyncio.TimeoutError:
                        yield ": keepalive\n\n"
            finally:
                rt.hue.unsubscribe_sse(q)

        return StreamingResponse(gen(), media_type="text/event-stream")

    @app.websocket("/ws")
    async def ws_endpoint(ws: WebSocket):
        await ws.accept()
        rt._ws_clients.append(ws)
        try:
            await ws.send_text(json.dumps(rt.state()))
            while True:
                await ws.receive_text()
        except WebSocketDisconnect:
            pass
        finally:
            if ws in rt._ws_clients:
                rt._ws_clients.remove(ws)

    return app


if __name__ == "__main__":
    import uvicorn

    uvicorn.run(create_app(), host="127.0.0.1", port=8720)
