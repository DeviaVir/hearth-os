"""Phase 4 & cross-language JVM tests: Ed25519 OTA, LAN OTA, Live Java<->Hue v2 & Java<->MQTT 3.1.1."""

import json
import socket
import struct
import subprocess
import threading
import time
import urllib.request
from pathlib import Path

import uvicorn

from ota.crypto import generate_keypair, verify_manifest_envelope
from ota.lan_ota_server import create_lan_ota_server
from ota.release import build_signed_manifest
from sim.hal import VirtualWallDisplayHAL, encode_bthome_v2
from sim.mock_cast import MockCastSpeakerServer
from sim.server import create_app

REPO_ROOT = Path(__file__).resolve().parent.parent


class MiniMqttBroker:
    """Minimal TCP MQTT 3.1.1 broker for live integration testing of Java MqttLocalClient."""

    def __init__(self):
        self.published: list[tuple[str, str]] = []
        self.subscribed: list[str] = []
        self._srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self._srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self._srv.bind(("127.0.0.1", 0))
        self._srv.listen(4)
        self.port = self._srv.getsockname()[1]
        self._running = True
        self._thread = threading.Thread(target=self._serve, daemon=True)
        self._thread.start()

    def stop(self):
        self._running = False
        try:
            self._srv.close()
        except Exception:
            pass

    def _read_exact(self, conn: socket.socket, n: int) -> bytes:
        buf = bytearray()
        while len(buf) < n:
            c = conn.recv(n - len(buf))
            if not c:
                raise EOFError
            buf.extend(c)
        return bytes(buf)

    def _read_rem_len(self, conn: socket.socket) -> int:
        mult, val = 1, 0
        while True:
            b = self._read_exact(conn, 1)[0]
            val += (b & 127) * mult
            if not (b & 128):
                return val
            mult *= 128

    def _send_publish(self, conn: socket.socket, topic: str, payload: str):
        tb = topic.encode("utf-8")
        pb = payload.encode("utf-8")
        body = struct.pack("!H", len(tb)) + tb + pb
        rem = bytearray()
        x = len(body)
        while True:
            d = x % 128
            x //= 128
            if x > 0:
                d |= 0x80
            rem.append(d)
            if x == 0:
                break
        conn.sendall(bytes([0x30]) + bytes(rem) + body)

    def _serve(self):
        while self._running:
            try:
                conn, _ = self._srv.accept()
            except OSError:
                break
            threading.Thread(target=self._handle, args=(conn,), daemon=True).start()

    def _handle(self, conn: socket.socket):
        try:
            while self._running:
                hdr = self._read_exact(conn, 1)[0]
                rem = self._read_rem_len(conn)
                body = self._read_exact(conn, rem) if rem else b""
                ptype = hdr & 0xF0
                if ptype == 0x10:  # CONNECT
                    conn.sendall(bytes([0x20, 0x02, 0x00, 0x00]))  # CONNACK OK
                elif ptype == 0x30:  # PUBLISH
                    tlen = struct.unpack("!H", body[:2])[0]
                    topic = body[2 : 2 + tlen].decode("utf-8")
                    payload = body[2 + tlen :].decode("utf-8")
                    self.published.append((topic, payload))
                elif ptype == 0x80:  # SUBSCRIBE
                    pid = body[:2]
                    tlen = struct.unpack("!H", body[2:4])[0]
                    topic = body[4 : 4 + tlen].decode("utf-8")
                    self.subscribed.append(topic)
                    conn.sendall(bytes([0x90, 0x03]) + pid + bytes([0x00]))  # SUBACK
                    if topic.endswith("/set_target"):
                        self._send_publish(conn, topic, "22.5")
                elif ptype == 0xE0:  # DISCONNECT
                    break
        except Exception:
            pass
        finally:
            conn.close()


def test_ota_signing_rejects_tampering_and_lan_server(tmp_path: Path):
    kp = generate_keypair()
    fake_apk = tmp_path / "hearth-os-panel-v0.2.0.apk"
    fake_apk.write_bytes(b"PK\x03\x04hearth-test-apk-payload")

    srv = create_lan_ota_server(tmp_path, host="127.0.0.1", port=0)
    port = srv.server_address[1]
    t = threading.Thread(target=srv.serve_forever, daemon=True)
    t.start()
    try:
        env = build_signed_manifest(
            version="0.7.0",
            version_code=700,
            apk_path=fake_apk,
            apk_url=f"http://127.0.0.1:{port}/{fake_apk.name}",
            private_key_hex=kp.private_hex,
            notes="LAN OTA test",
        )
        (tmp_path / "manifest.json").write_text(json.dumps(env))
        (tmp_path / "secret.key").write_text("DO_NOT_SERVE")
        (tmp_path / "evil.apk").symlink_to(tmp_path / "secret.key")

        # Allowlisted manifest succeeds; non-allowlisted secret.key & symlinked evil.apk MUST return 403!
        fetched = json.loads(urllib.request.urlopen(f"http://127.0.0.1:{port}/manifest.json").read().decode())
        payload = verify_manifest_envelope(fetched, kp.public_hex)
        assert payload["version"] == "0.7.0" and payload["version_code"] == 700
        for bad in ("secret.key", "evil.apk"):
            try:
                urllib.request.urlopen(f"http://127.0.0.1:{port}/{bad}")
                assert False, f"LAN OTA server must refuse {bad}"
            except urllib.error.HTTPError as he:
                assert he.code == 403

        tampered = dict(fetched, payload=fetched["payload"].replace("0.7.0", "9.9.9"))
        try:
            verify_manifest_envelope(tampered, kp.public_hex)
            assert False, "Tampered manifest should have failed verification"
        except ValueError:
            pass
    finally:
        srv.shutdown()
        srv.server_close()


def test_android_java_classes_cross_language_and_live_protocols(tmp_path: Path):
    """Compile and execute HearthJavaTests against live Python MockHueBridge + MiniMqttBroker + Ed25519."""
    kp = generate_keypair()
    fake_apk = tmp_path / "hearth.apk"
    fake_apk.write_bytes(b"hearth-apk-bytes")
    env = build_signed_manifest(
        version="0.11.0",
        version_code=1100,
        apk_path=fake_apk,
        apk_url="http://127.0.0.1/hearth.apk",
        private_key_hex=kp.private_hex,
    )
    manifest_p = tmp_path / "manifest.json"
    manifest_p.write_text(json.dumps(env))

    bt_hires_hex = encode_bthome_v2(temperature_c=19.75, humidity_pct=52.40, battery_pct=94, packet_id=9).hex()
    bt_compact_btn_hex = encode_bthome_v2(
        temperature_c=21.4, humidity_pct=48.0, battery_pct=91, packet_id=10, compact_shelly_blu=True, button_event=1
    ).hex()

    sysfs_root = tmp_path / "sysfs"
    hal = VirtualWallDisplayHAL(sysfs_root=sysfs_root, ambient_temp_c=20.75, ambient_humidity_pct=47.0)
    hal.self_heat_offset_c = 1.60
    hal.sync_to_sysfs()

    # Start live FastAPI Hue Bridge v2 server on ephemeral port with link button pressed
    sim_app = create_app(sysfs_root=tmp_path / "sim_sysfs")
    sim_app.state.runtime.hue.press_link_button(True)
    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    sock.bind(("127.0.0.1", 0))
    hue_port = sock.getsockname()[1]
    sock.close()
    uvi_cfg = uvicorn.Config(sim_app, host="127.0.0.1", port=hue_port, log_level="error")
    uvi_srv = uvicorn.Server(uvi_cfg)
    uvi_thread = threading.Thread(target=uvi_srv.run, daemon=True)
    uvi_thread.start()
    for _ in range(40):
        try:
            urllib.request.urlopen(f"http://127.0.0.1:{hue_port}/api/state", timeout=0.5).read()
            break
        except Exception:
            time.sleep(0.1)

    mqtt_broker = MiniMqttBroker()
    cast_server = MockCastSpeakerServer(tmp_path)

    jdk_bin = Path.home() / "jdks" / "jdk-17.0.19+10" / "bin"
    javac = str(jdk_bin / "javac") if (jdk_bin / "javac").exists() else "javac"
    java = str(jdk_bin / "java") if (jdk_bin / "java").exists() else "java"

    classes_dir = tmp_path / "jvm_classes"
    classes_dir.mkdir()
    src_dir = REPO_ROOT / "app" / "src" / "org" / "hearthos" / "panel"
    test_src = REPO_ROOT / "app" / "tests" / "HearthJavaTests.java"

    # Minimal JVM org.json.{JSONObject, JSONArray} shim for host JVM testing
    json_obj_shim = tmp_path / "JSONObject.java"
    json_arr_shim = tmp_path / "JSONArray.java"
    json_obj_shim.write_text(
        """package org.json;
import java.util.*;
public class JSONObject {
    final Map<String, Object> map = new LinkedHashMap<>();
    public JSONObject() {}
    public JSONObject(String s) { int[] i = {0}; map.putAll(parseObj(s.trim(), i)); }
    static void skipWs(String s, int[] i) { while (i[0] < s.length() && Character.isWhitespace(s.charAt(i[0]))) i[0]++; }
    static String parseStr(String s, int[] i) {
        skipWs(s, i); i[0]++; StringBuilder sb = new StringBuilder();
        while (i[0] < s.length()) {
            char c = s.charAt(i[0]++);
            if (c == '"') return sb.toString();
            if (c == '\\\\') { char n = s.charAt(i[0]++); sb.append(n == 'n' ? '\\n' : n == 't' ? '\\t' : n); }
            else sb.append(c);
        }
        return sb.toString();
    }
    static Object parseVal(String s, int[] i) {
        skipWs(s, i);
        char c = s.charAt(i[0]);
        if (c == '"') return parseStr(s, i);
        if (c == '{') { JSONObject o = new JSONObject(); o.map.putAll(parseObj(s, i)); return o; }
        if (c == '[') { return JSONArray.parseArr(s, i); }
        int start = i[0];
        while (i[0] < s.length() && ",}] \\n\\r\\t".indexOf(s.charAt(i[0])) < 0) i[0]++;
        String tok = s.substring(start, i[0]);
        if ("true".equals(tok)) return Boolean.TRUE;
        if ("false".equals(tok)) return Boolean.FALSE;
        if ("null".equals(tok)) return null;
        return tok.contains(".") ? Double.valueOf(tok) : Long.valueOf(tok);
    }
    static Map<String, Object> parseObj(String s, int[] i) {
        Map<String, Object> out = new LinkedHashMap<>();
        skipWs(s, i); i[0]++; skipWs(s, i);
        if (s.charAt(i[0]) == '}') { i[0]++; return out; }
        while (i[0] < s.length()) {
            String k = parseStr(s, i);
            skipWs(s, i); i[0]++;
            Object v = parseVal(s, i);
            out.put(k, v);
            skipWs(s, i);
            if (s.charAt(i[0]) == ',') { i[0]++; continue; }
            if (s.charAt(i[0]) == '}') { i[0]++; break; }
        }
        return out;
    }
    public boolean has(String k) { return map.containsKey(k); }
    public boolean isNull(String k) { return !map.containsKey(k) || map.get(k) == null; }
    public Object get(String k) { if (!map.containsKey(k)) throw new RuntimeException("Missing key: " + k); return map.get(k); }
    public JSONObject put(String k, Object v) { map.put(k, v); return this; }
    public String getString(String k) { return String.valueOf(map.get(k)); }
    public String optString(String k, String d) { return map.containsKey(k) ? String.valueOf(map.get(k)) : d; }
    public String optString(String k) { return optString(k, ""); }
    public double getDouble(String k) { return ((Number) map.get(k)).doubleValue(); }
    public double optDouble(String k, double d) { return map.get(k) instanceof Number ? ((Number) map.get(k)).doubleValue() : d; }
    public int optInt(String k, int d) { return map.get(k) instanceof Number ? ((Number) map.get(k)).intValue() : d; }
    public long optLong(String k, long d) { return map.get(k) instanceof Number ? ((Number) map.get(k)).longValue() : d; }
    public boolean getBoolean(String k) { if (!(map.get(k) instanceof Boolean)) throw new RuntimeException("Not boolean: " + k); return (Boolean) map.get(k); }
    public boolean optBoolean(String k, boolean d) { return map.get(k) instanceof Boolean ? (Boolean) map.get(k) : d; }
    public JSONObject getJSONObject(String k) { return (JSONObject) map.get(k); }
    public JSONObject optJSONObject(String k) { return map.get(k) instanceof JSONObject ? (JSONObject) map.get(k) : null; }
    public JSONArray getJSONArray(String k) { return (JSONArray) map.get(k); }
    public JSONArray optJSONArray(String k) { return map.get(k) instanceof JSONArray ? (JSONArray) map.get(k) : null; }
    public String toString() { return toString(0); }
    public String toString(int indent) {
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, Object> e : map.entrySet()) {
            if (!first) sb.append(",");
            first = false;
            sb.append('"').append(e.getKey()).append('"').append(':');
            Object v = e.getValue();
            if (v instanceof String) sb.append('"').append(((String) v).replace("\\\\", "\\\\\\\\").replace("\\"", "\\\\\\"")).append('"');
            else sb.append(v);
        }
        return sb.append("}").toString();
    }
}
"""
    )
    json_arr_shim.write_text(
        """package org.json;
import java.util.*;
public class JSONArray {
    final List<Object> list = new ArrayList<>();
    public JSONArray() {}
    public JSONArray(String s) { int[] i = {0}; list.addAll(parseArr(s.trim(), i).list); }
    static JSONArray parseArr(String s, int[] i) {
        JSONArray a = new JSONArray();
        JSONObject.skipWs(s, i); i[0]++; JSONObject.skipWs(s, i);
        if (s.charAt(i[0]) == ']') { i[0]++; return a; }
        while (i[0] < s.length()) {
            a.list.add(JSONObject.parseVal(s, i));
            JSONObject.skipWs(s, i);
            if (s.charAt(i[0]) == ',') { i[0]++; continue; }
            if (s.charAt(i[0]) == ']') { i[0]++; break; }
        }
        return a;
    }
    public int length() { return list.size(); }
    public JSONObject getJSONObject(int idx) { return (JSONObject) list.get(idx); }
    public JSONObject optJSONObject(int idx) {
        if (idx < 0 || idx >= list.size()) return null;
        Object v = list.get(idx);
        return (v instanceof JSONObject) ? (JSONObject) v : null;
    }
    public JSONArray put(Object o) { list.add(o); return this; }
    public String toString() {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(",");
            Object v = list.get(i);
            if (v instanceof String) sb.append('"').append(((String) v).replace("\\\\", "\\\\\\\\").replace("\\"", "\\\\\\"")).append('"');
            else sb.append(v);
        }
        return sb.append("]").toString();
    }
}
"""
    )

    try:
        sources = [
            str(json_obj_shim),
            str(json_arr_shim),
            str(src_dir / "Ed25519Verifier.java"),
            str(src_dir / "HearthConfig.java"),
            str(src_dir / "HardwareHal.java"),
            str(src_dir / "ThermostatEngine.java"),
            str(src_dir / "OtaManager.java"),
            str(src_dir / "HueBridgeClient.java"),
            str(src_dir / "CastClient.java"),
            str(src_dir / "CameraStreamClient.java"),
            str(src_dir / "ZoneSyncClient.java"),
            str(src_dir / "LocalApiServer.java"),
            str(src_dir / "MqttLocalClient.java"),
            str(test_src),
        ]
        subprocess.check_call([javac, "--release", "8", "-d", str(classes_dir), *sources])
        out = subprocess.check_output(
            [
                java,
                "-Dsun.net.http.allowRestrictedHeaders=true",
                "-cp",
                str(classes_dir),
                "HearthJavaTests",
                str(manifest_p),
                kp.public_hex,
                bt_hires_hex,
                bt_compact_btn_hex,
                str(sysfs_root),
                f"http://127.0.0.1:{hue_port}/hue",
                str(mqtt_broker.port),
                str(cast_server.port),
                str(tmp_path),
            ],
            text=True,
        )
        assert "ALL_JAVA_TESTS_PASSED" in out
        assert any("QUEUE_UPDATE" in c for c in cast_server.commands_received)
        assert any("SET_VOLUME" in c for c in cast_server.commands_received)
        assert not cast_server.session_active  # STOP terminated session
        # Verify MQTT broker received valid JSON Home Assistant discovery (with LWT availability & heating-only modes!)
        disc_map = {t: p for t, p in mqtt_broker.published if t.startswith("homeassistant/")}
        assert "homeassistant/climate/hearth_java_test/config" in disc_map
        assert "homeassistant/binary_sensor/hearth_java_test_relay0/config" in disc_map
        assert "homeassistant/sensor/hearth_java_test_protection/config" in disc_map
        climate_cfg = json.loads(disc_map["homeassistant/climate/hearth_java_test/config"])
        assert climate_cfg["modes"] == ["off", "heat"]
        assert climate_cfg["availability_topic"] == "hearthos/hearth_java_test/availability"
        assert "Küche" in climate_cfg["device"]["name"]
    finally:
        uvi_srv.should_exit = True
        mqtt_broker.stop()
        cast_server.stop()
