"""Phase 0 & 3 integration tests: 720x720 preview server, Hue Bridge v2 CLIP + SSE, HA MQTT."""

from pathlib import Path
from fastapi.testclient import TestClient

from sim.server import create_app


def test_sim_server_preview_thermostat_hue_and_ha(tmp_path: Path):
    app = create_app(sysfs_root=tmp_path)
    client = TestClient(app)

    # 1. Interactive 720x720 preview page renders
    r = client.get("/")
    assert r.status_code == 200
    assert "720px" in r.text and "HearthOS" in r.text

    # 2. Initial state includes HA MQTT auto-discovery entities
    st = client.get("/api/state").json()
    assert st["mqtt"]["discovery_count"] == 4
    assert st["ota"]["signature_verified"] is True

    # 3. Thermostat setpoint & night mode control
    st2 = client.post("/api/thermostat/target", json={"target_c": 23.0}).json()
    assert st2["thermostat"]["active_target_c"] == 23.0
    assert st2["hal"]["relay0_on"] is True

    st_night = client.post("/api/hal/environment", json={"lux": 2.0}).json()
    assert st_night["night_mode"] is True

    # 4. Philips Hue Bridge v2 link-button pairing
    r_fail = client.post("/hue/api", json={"devicetype": "hearthos#test"}).json()
    assert r_fail[0]["error"]["type"] == 101

    client.post("/api/hal/environment", json={"link_button_pressed": True})
    r_ok = client.post("/hue/api", json={"devicetype": "hearthos#test"}).json()
    app_key = r_ok[0]["success"]["username"]
    assert len(app_key) == 40

    # 5. CLIP v2 light control, grouped_light, and scene recall + SSE event emission
    hdrs = {"hue-application-key": app_key}
    assert client.get("/hue/clip/v2/resource/light").status_code == 403
    lights = client.get("/hue/clip/v2/resource/light", headers=hdrs).json()["data"]
    assert len(lights) == 4

    put_res = client.put(
        "/hue/clip/v2/resource/light/light-bed-left",
        json={"on": {"on": False}, "dimming": {"brightness": 20.0}},
        headers=hdrs,
    )
    assert put_res.status_code == 200
    assert app.state.runtime.hue.lights["light-bed-left"].on is False

    scene_res = client.put(
        "/hue/clip/v2/resource/scene/scene-nightlight",
        json={"recall": {"action": "active"}},
        headers=hdrs,
    )
    assert scene_res.status_code == 200
    assert app.state.runtime.hue.lights["light-bed-left"].on is True
    assert app.state.runtime.hue.lights["light-bed-left"].brightness == 5.0
    assert len(app.state.runtime.hue.event_log) >= 2
