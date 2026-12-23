package org.hearthos.panel;

import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Security-hardened embedded local HTTP Web Setup Portal + JSON REST API on port 8021.
 *
 * Pass-2 hardening:
 *   - Bounded ThreadPoolExecutor (4 workers + 8 queued slots); immediately closes overflow sockets
 *     so unauthenticated LAN floods can NEVER exhaust file descriptors needed by sysfs relay writes!
 *   - Whole-request 5-second deadline + 50 ms accept-error backoff (prevents busy-spin).
 *   - Validates Authorization: Bearer, exact application/json media type, Host, and strict Origin
 *     BEFORE reading request body!
 *   - Requires Bearer auth on /api/state, /api/config, and ALL POST mutations (only / and minimal
 *     /api/health readiness JSON are public, exposing zero household PII, MACs, or network topology).
 *   - Portal exposes Cast port + MQTT port/user/password (write-only) + full Bearer token prompt.
 */
public final class LocalApiServer {
    private static final int MAX_HEADER_BYTES = 8192;
    private static final int MAX_BODY_BYTES = 65536;
    private static final long MAX_REQUEST_MS = 5000L;

    public interface Handler {
        String getApiToken();
        JSONObject getHealthJson();
        JSONObject getStateJson();
        JSONObject getRedactedConfigJson();
        boolean onUpdateConfig(JSONObject patch);
        String onPairHue(String bridgeIp) throws Exception;
        boolean onApplyThermostatPatch(JSONObject patch);
        boolean onExternalTemp(double tempC);
        boolean onOutdoorTemp(double tempC);
        boolean onMediaCommand(JSONObject cmd);
        boolean onHueCommand(JSONObject cmd);
        JSONObject onCameraCommand(JSONObject cmd);
        JSONObject onPresenceCommand(JSONObject cmd);
        JSONObject onOtaCommand(JSONObject cmd) throws Exception;
        JSONObject onAdbCommand(JSONObject cmd) throws Exception;
    }

    private final int port;
    private final Handler handler;
    private volatile boolean running = false;
    private ServerSocket serverSocket;
    private Thread acceptThread;
    private ThreadPoolExecutor pool;
    private final Set<Socket> activeSockets = Collections.newSetFromMap(new ConcurrentHashMap<Socket, Boolean>());

    private static final String PORTAL_HTML =
            "<!doctype html><html><head><meta charset=utf-8><meta name=viewport content='width=device-width,initial-scale=1'>"
            + "<title>HearthOS Local Setup</title><style>"
            + "body{background:#07090d;color:#f3f6fb;font-family:system-ui,sans-serif;max-width:640px;margin:20px auto;padding:0 16px}"
            + ".c{background:#121722;border-radius:16px;padding:16px;margin:14px 0;border:1px solid #222a3a}"
            + "h1{color:#ff9f43;font-size:22px}h2{font-size:15px;color:#8c97ac;margin:0 0 10px;text-transform:uppercase}"
            + "input{width:100%;box-sizing:border-box;padding:10px;border-radius:10px;border:1px solid #2a3448;background:#090c12;color:#fff;margin:5px 0 10px}"
            + "button{padding:10px 16px;border-radius:10px;border:none;background:#ff9f43;color:#07090d;font-weight:700;cursor:pointer;margin-right:8px}"
            + "pre{background:#090c12;padding:10px;border-radius:10px;overflow:auto;font-size:12px;color:#9fb0c8}</style></head><body>"
            + "<h1>HearthOS · Local Wall Panel</h1>"
            + "<div class=c><h2>Panel Access Token (System Tab → Reveal Token)</h2>"
            + "<input id=tok type=password placeholder='Enter 32-char Bearer token from panel System tab'>"
            + "<button onclick='load()'>Unlock &amp; Refresh</button></div>"
            + "<div class=c><h2>Live Status</h2><pre id=st>Enter token and click Unlock...</pre>"
            + "<button onclick='adj(-0.5)'>−0.5°</button><button onclick='adj(0.5)'>+0.5°</button></div>"
            + "<div class=c><h2>Philips Hue Bridge v2 (Local LAN) &amp; Walk-By Motion Wake</h2>"
            + "<input id=hueIp placeholder='Hue Bridge IP (e.g. 192.168.1.20)'>"
            + "<button onclick='pairHue()'>Press Link Button → Pair</button>"
            + "<select id=hueMotion style='width:100%;padding:10px;border-radius:10px;border:1px solid #2a3448;background:#090c12;color:#fff;margin:10px 0 6px'>"
            + "<option value=''>Walk-By Motion Wake: Off (Daytime Time+Temp Peek)</option></select>"
            + "<input id=peekSec placeholder='Walk-By Peek Duration sec (10-300, default 30)'></div>"
            + "<div class=c><h2>Doorbell &amp; LAN Cameras (Home Assistant Discovery + Multi-Camera)</h2>"
            + "<select id=mediaMode style='width:100%;padding:10px;border-radius:10px;border:1px solid #2a3448;background:#090c12;color:#fff;margin:5px 0 10px'>"
            + "<option value='audio'>Tab 3: Audio (Google Cast / YT Music)</option>"
            + "<option value='camera'>Tab 3: Video (Doorbell / LAN Camera)</option></select>"
            + "<input id=haUrl placeholder='Home Assistant LAN URL (e.g. http://192.168.1.50:8123)'>"
            + "<input id=haTok type=password placeholder='Home Assistant Long-Lived Token (write-only, for discovery &amp; streams)'>"
            + "<button onclick='discoverHa()'>Discover HA Cameras</button>"
            + "<div id=haFound style='margin:10px 0'></div>"
            + "<div id=camList style='margin:10px 0'></div>"
            + "<input id=camName placeholder='Custom Camera Name (e.g. Entrance)'>"
            + "<input id=camStream placeholder='Custom MJPEG Stream URL (HA camera_proxy_stream / go2rtc / Frigate)'>"
            + "<input id=camSnap placeholder='Custom JPEG Snapshot URL (optional fallback)'>"
            + "<input id=camAuth type=password placeholder='Override Camera Authorization Header (optional, write-only)'>"
            + "<button onclick='addCustomCam()'>+ Add Camera to List</button></div>"
            + "<div class=c><h2>Room, Schedule, Night Sleep, BLU H&amp;T, MQTT &amp; Music</h2>"
            + "<input id=room placeholder='Room Name (e.g. Living Room)'>"
            + "<input id=nightStart placeholder='Night Sleep Start HH:MM (e.g. 23:00)'>"
            + "<input id=nightEnd placeholder='Night Sleep End HH:MM (e.g. 07:09)'>"
            + "<input id=workStart placeholder='Schedule Start HH:MM (e.g. 07:00)'>"
            + "<input id=workEnd placeholder='Schedule End HH:MM (e.g. 20:00)'>"
            + "<input id=workTarget placeholder='Comfort Temp °C (e.g. 21.0)'>"
            + "<input id=fallTarget placeholder='Off-Hours Temp °C (e.g. 19.0)'>"
            + "<input id=syncGrp placeholder='Boiler Zone Sync Group (e.g. Main Floor, blank = independent)'>"
            + "<input id=syncPre placeholder='Sync Pre-Heat Window min (0-60, default 30)'>"
            + "<input id=syncKey type=password placeholder='Optional Shared Zone Sync Key (write-only)'>"
            + "<input id=bleMac placeholder='Bound BLU H&T MAC (AA:BB:CC:DD:EE:FF)'>"
            + "<input id=mqttHost placeholder='Home Assistant MQTT Broker IP'>"
            + "<input id=mqttPort placeholder='MQTT Port (1883)'>"
            + "<input id=mqttUser placeholder='MQTT Username (optional, write-only)'>"
            + "<input id=mqttPass type=password placeholder='MQTT Password (optional, write-only)'>"
            + "<input id=castHost placeholder='Google Home Speaker IP (optional)'>"
            + "<input id=castPort placeholder='Google Home Cast Port (8009 or group port)'>"
            + "<input id=castPresets placeholder='YT Music Presets (Chill Mix,Focus,Morning)'>"
            + "<input id=musicHook placeholder='LAN Music Webhook URL (optional, e.g. OpenClaw/HA)'>"
            + "<input id=musicTok type=password placeholder='LAN Music Webhook Bearer Token (write-only)'>"
            + "<button onclick='saveCfg()'>Save Config</button></div>"
            + "<script>let S=null,CAMS=[],ACT_CAM=0;function hdrs(){return {'Content-Type':'application/json','Authorization':'Bearer '+(tok.value||'')};}"
            + "function esc(s){return String(s||'').replace(/[&<>\"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','\"':'&quot;',\"'\":'&#39;'}[c]));}"
            + "function renderCams(){if(!CAMS.length){camList.innerHTML='<small style=color:#8c97ac>No camera profiles yet. Discover from Home Assistant or add a custom LAN URL below.</small>';return;}"
            + "camList.innerHTML=CAMS.map((c,i)=>'<div style=\"display:flex;justify-content:space-between;align-items:center;padding:8px 10px;margin:4px 0;border-radius:10px;background:#090c12;border:1px solid '+(i===ACT_CAM?'#ff9f43':'#222a3a')+'\"><span><b>'+esc(c.name)+'</b>'+(c.entityId?' <small style=color:#8c97ac>('+esc(c.entityId)+')</small>':'')+'</span><span><button onclick=\"selCam('+i+')\">Use</button><button onclick=\"rmCam('+i+')\" style=background:#2a3448;color:#fff>✕</button></span></div>').join('');}"
            + "async function selCam(i){ACT_CAM=i;renderCams();await fetch('/api/camera',{method:'POST',headers:hdrs(),body:JSON.stringify({action:'select',index:i})});load();}"
            + "function rmCam(i){CAMS.splice(i,1);if(ACT_CAM>=CAMS.length)ACT_CAM=0;renderCams();}"
            + "function addCustomCam(){if(!camStream.value&&!camSnap.value)return;CAMS.push({name:camName.value||'Camera '+(CAMS.length+1),entityId:'',streamUrl:camStream.value.trim(),snapshotUrl:camSnap.value.trim()});camName.value='';camStream.value='';camSnap.value='';mediaMode.value='camera';renderCams();}"
            + "async function discoverHa(){haFound.textContent='Querying Home Assistant /api/states...';const body={action:'discover_ha',save:true};if(haUrl.value.trim())body.haBaseUrl=haUrl.value.trim();if(haTok.value.trim())body.haToken=haTok.value.trim();"
            + "const r=await(await fetch('/api/camera',{method:'POST',headers:hdrs(),body:JSON.stringify(body)})).json();if(!r.ok){haFound.textContent='Discovery error: '+(r.error||'failed');return;}"
            + "if(!r.cameras||!r.cameras.length){haFound.textContent='No camera.* entities found in Home Assistant.';return;}"
            + "haFound.innerHTML='<small style=color:#8c97ac>Found '+r.cameras.length+' HA cameras — click to add:</small><br>'+r.cameras.map((c,i)=>'<button style=\"margin:4px 6px 0 0\" onclick=\"addDisc('+i+')\">+ '+esc(c.name)+'</button>').join('');window._DISC=r.cameras;}"
            + "function addDisc(i){const c=window._DISC&&window._DISC[i];if(!c)return;if(!CAMS.some(x=>x.entityId===c.entity_id)){CAMS.push({name:c.name,entityId:c.entity_id,streamUrl:c.stream_url,snapshotUrl:c.snapshot_url});}mediaMode.value='camera';renderCams();}"
            + "async function load(){const r1=await fetch('/api/state',{headers:hdrs()});if(!r1.ok){st.textContent='HTTP '+r1.status+' — enter full Bearer token from panel System tab';return;}"
            + "S=await r1.json();const C=await(await fetch('/api/config',{headers:hdrs()})).json();"
            + "st.textContent=JSON.stringify(S,null,2);"
            + "hueIp.value=C.hueBridgeIp||'';room.value=C.roomName||'';bleMac.value=C.bleSensorMac||'';"
            + "peekSec.value=C.presencePeekSec||30;"
            + "const ms=(S&&Array.isArray(S.hue_motion_sensors))?S.hue_motion_sensors:[];"
            + "hueMotion.innerHTML='<option value=\"\">Walk-By Motion Wake: Off</option>'+ms.map(m=>'<option value=\"'+esc(m.id)+'\">'+esc(m.name)+(m.enabled?'':' (disabled)')+'</option>').join('');"
            + "hueMotion.value=C.hueMotionSensorId||'';"
            + "nightStart.value=C.nightStart||'23:00';nightEnd.value=C.nightEnd||'07:09';"
            + "workStart.value=C.workStart||'09:00';workEnd.value=C.workEnd||'18:00';"
            + "workTarget.value=C.workTargetC||21.0;fallTarget.value=C.fallbackTargetC||19.0;"
            + "syncGrp.value=C.heatingSyncGroup||'';syncPre.value=(C.heatingSyncPreHeatMin!=null?C.heatingSyncPreHeatMin:30);"
            + "mqttHost.value=C.mqttHost||'';mqttPort.value=C.mqttPort||1883;"
            + "castHost.value=C.castHost||'';castPort.value=C.castPort||8009;castPresets.value=C.castPresets||'';musicHook.value=C.musicWebhookUrl||'';"
            + "mediaMode.value=C.mediaTabMode||'audio';haUrl.value=C.haBaseUrl||'';CAMS=Array.isArray(C.cameraProfiles)?C.cameraProfiles:[];ACT_CAM=C.activeCameraIdx||0;"
            + "if(!CAMS.length&&(C.cameraStreamUrl||C.cameraSnapshotUrl)){CAMS=[{name:C.cameraName||'Doorbell',entityId:'',streamUrl:C.cameraStreamUrl||'',snapshotUrl:C.cameraSnapshotUrl||''}];}renderCams();}"
            + "async function adj(d){await fetch('/api/thermostat',{method:'POST',headers:hdrs(),body:JSON.stringify({delta_c:d})});load();}"
            + "async function saveCfg(){const p={roomName:room.value,mediaTabMode:mediaMode.value,haBaseUrl:haUrl.value.trim(),cameraProfiles:CAMS,activeCameraIdx:ACT_CAM,hueMotionSensorId:hueMotion.value,presencePeekSec:parseInt(peekSec.value||'30',10),heatingSyncGroup:syncGrp.value.trim(),heatingSyncPreHeatMin:parseInt(syncPre.value||'30',10),nightStart:nightStart.value,nightEnd:nightEnd.value,workStart:workStart.value,workEnd:workEnd.value,workTargetC:parseFloat(workTarget.value||'21'),fallbackTargetC:parseFloat(fallTarget.value||'19'),hueBridgeIp:hueIp.value,bleSensorMac:bleMac.value,mqttHost:mqttHost.value,mqttPort:parseInt(mqttPort.value||'1883',10),castHost:castHost.value,castPort:parseInt(castPort.value||'8009',10),castPresets:castPresets.value,musicWebhookUrl:musicHook.value};"
            + "if(mqttUser.value)p.mqttUser=mqttUser.value;if(mqttPass.value)p.mqttPassword=mqttPass.value;if(musicTok.value)p.musicWebhookToken=musicTok.value;if(camAuth.value)p.cameraAuthHeader=camAuth.value;if(haTok.value)p.haToken=haTok.value;if(syncKey.value)p.heatingSyncKey=syncKey.value;"
            + "await fetch('/api/config',{method:'POST',headers:hdrs(),body:JSON.stringify(p)});mqttPass.value='';musicTok.value='';camAuth.value='';haTok.value='';syncKey.value='';load();}"
            + "async function pairHue(){const r=await(await fetch('/api/hue/pair',{method:'POST',headers:hdrs(),body:JSON.stringify({bridge_ip:hueIp.value})})).json();alert(JSON.stringify(r));load();}"
            + "</script></body></html>";

    public LocalApiServer(int port, Handler handler) {
        this.port = port;
        this.handler = handler;
    }

    public int getBoundPort() {
        return serverSocket != null ? serverSocket.getLocalPort() : port;
    }

    public void start() throws Exception {
        if (running) return;
        serverSocket = new ServerSocket();
        serverSocket.setReuseAddress(true);
        serverSocket.bind(new InetSocketAddress(port));
        pool = new ThreadPoolExecutor(
                2, 4, 30L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<Runnable>(8));
        pool.allowCoreThreadTimeOut(true);
        running = true;
        acceptThread = new Thread(new Runnable() {
            @Override
            public void run() {
                while (running) {
                    try {
                        final Socket client = serverSocket.accept();
                        activeSockets.add(client);
                        try {
                            pool.execute(new Runnable() {
                                @Override public void run() { handleClient(client); }
                            });
                        } catch (RejectedExecutionException rex) {
                            activeSockets.remove(client);
                            try { client.close(); } catch (Exception ignored) {}
                        }
                    } catch (Exception ignored) {
                        if (!running) break;
                        try { Thread.sleep(50); } catch (InterruptedException ie) { break; }
                    }
                }
            }
        }, "hearth-local-api");
        acceptThread.setDaemon(true);
        acceptThread.start();
    }

    public void stop() {
        running = false;
        try { if (serverSocket != null) serverSocket.close(); } catch (Exception ignored) {}
        for (Socket s : activeSockets) {
            try { s.close(); } catch (Exception ignored) {}
        }
        activeSockets.clear();
        if (pool != null) pool.shutdownNow();
    }

    private void handleClient(Socket s) {
        long deadlineNs = System.nanoTime() + (MAX_REQUEST_MS * 1_000_000L);
        try {
            s.setSoTimeout(2000);
            InputStream is = s.getInputStream();
            ByteArrayOutputStream hdrBuf = new ByteArrayOutputStream();
            int prev3 = 0, prev2 = 0, prev1 = 0, b;
            boolean headerComplete = false;
            while ((b = is.read()) != -1) {
                if (System.nanoTime() > deadlineNs) {
                    writeHttp(s.getOutputStream(), 408, "application/json", "{\"error\":\"request_timeout\"}");
                    return;
                }
                hdrBuf.write(b);
                if (hdrBuf.size() > MAX_HEADER_BYTES) {
                    writeHttp(s.getOutputStream(), 431, "application/json", "{\"error\":\"headers_too_large\"}");
                    return;
                }
                if (prev3 == '\r' && prev2 == '\n' && prev1 == '\r' && b == '\n') {
                    headerComplete = true;
                    break;
                }
                prev3 = prev2;
                prev2 = prev1;
                prev1 = b;
            }
            if (!headerComplete) return; // M24: Reject truncated EOF headers!
            String hdrText = new String(hdrBuf.toByteArray(), StandardCharsets.ISO_8859_1);
            String[] lines = hdrText.split("\r\n");
            if (lines.length == 0 || lines[0].isEmpty()) return;
            String[] reqParts = lines[0].split(" ");
            String method = reqParts.length > 0 ? reqParts[0] : "GET";
            String path = reqParts.length > 1 ? reqParts[1] : "/";

            Map<String, String> headers = new HashMap<>();
            for (int i = 1; i < lines.length; i++) {
                int colon = lines[i].indexOf(':');
                if (colon > 0) {
                    String k = lines[i].substring(0, colon).trim().toLowerCase(Locale.US);
                    String v = lines[i].substring(colon + 1).trim();
                    if (headers.containsKey(k) && ("authorization".equals(k) || "host".equals(k)
                            || "origin".equals(k) || "content-length".equals(k) || "content-type".equals(k))) {
                        writeHttp(s.getOutputStream(), 400, "application/json", "{\"error\":\"duplicate_header\"}");
                        return;
                    }
                    headers.put(k, v);
                }
            }

            // Public minimal routes (zero household PII / network topology leaked)
            if ("GET".equals(method) && "/".equals(path)) {
                writeHttp(s.getOutputStream(), 200, "text/html; charset=utf-8", PORTAL_HTML);
                return;
            }
            if ("GET".equals(method) && "/api/health".equals(path)) {
                writeHttp(s.getOutputStream(), 200, "application/json", handler.getHealthJson().toString());
                return;
            }

            // Authenticate ALL remaining endpoints BEFORE reading body!
            String expectedToken = handler.getApiToken();
            String auth = headers.get("authorization");
            if (expectedToken == null || expectedToken.isEmpty()
                    || auth == null || !constantTimeEquals("Bearer " + expectedToken, auth)) {
                writeHttp(s.getOutputStream(), 401, "application/json", "{\"error\":\"unauthorized\"}");
                return;
            }

            if ("GET".equals(method) && "/api/state".equals(path)) {
                writeHttp(s.getOutputStream(), 200, "application/json", handler.getStateJson().toString());
                return;
            }
            if ("GET".equals(method) && "/api/config".equals(path)) {
                writeHttp(s.getOutputStream(), 200, "application/json", handler.getRedactedConfigJson().toString());
                return;
            }

            if ("POST".equals(method)) {
                // Exact application/json media-type check (strip optional ;charset=...)
                String ct = headers.get("content-type");
                String mediaType = ct == null ? "" : ct.split(";")[0].trim().toLowerCase(Locale.US);
                if (!"application/json".equals(mediaType)) {
                    writeHttp(s.getOutputStream(), 415, "application/json", "{\"error\":\"require_application_json\"}");
                    return;
                }
                String host = headers.get("host");
                String origin = headers.get("origin");
                if (origin != null) {
                    if (host == null || (!origin.equals("http://" + host) && !origin.equals("https://" + host))) {
                        writeHttp(s.getOutputStream(), 403, "application/json", "{\"error\":\"cross_origin_rejected\"}");
                        return;
                    }
                }

                int contentLen = 0;
                if (headers.containsKey("content-length")) {
                    contentLen = Integer.parseInt(headers.get("content-length"));
                    if (contentLen < 0 || contentLen > MAX_BODY_BYTES) {
                        writeHttp(s.getOutputStream(), 413, "application/json", "{\"error\":\"body_too_large\"}");
                        return;
                    }
                }

                String body = "";
                if (contentLen > 0) {
                    byte[] rawBody = readExact(is, contentLen, deadlineNs);
                    body = new String(rawBody, StandardCharsets.UTF_8);
                }

                JSONObject resp;
                if ("/api/config".equals(path)) {
                    if (!handler.onUpdateConfig(new JSONObject(body))) {
                        writeHttp(s.getOutputStream(), 500, "application/json", "{\"error\":\"config_save_failed\"}");
                        return;
                    }
                    resp = handler.getRedactedConfigJson();
                } else if ("/api/hue/pair".equals(path)) {
                    JSONObject j = new JSONObject(body);
                    String key = handler.onPairHue(j.optString("bridge_ip", ""));
                    resp = new JSONObject().put("ok", true).put("paired", true)
                            .put("key_prefix", key.substring(0, Math.min(6, key.length())));
                } else if ("/api/thermostat".equals(path)) {
                    JSONObject j = new JSONObject(body);
                    if (!handler.onApplyThermostatPatch(j)) {
                        writeHttp(s.getOutputStream(), 400, "application/json", "{\"error\":\"invalid_thermostat_patch\"}");
                        return;
                    }
                    resp = handler.getStateJson();
                } else if ("/api/sensor/external".equals(path)) {
                    JSONObject j = new JSONObject(body);
                    boolean any = false;
                    if (j.has("temp_c")) {
                        if (!handler.onExternalTemp(j.getDouble("temp_c"))) {
                            writeHttp(s.getOutputStream(), 400, "application/json", "{\"error\":\"invalid_temperature\"}");
                            return;
                        }
                        any = true;
                    }
                    if (j.has("outdoor_temp_c")) {
                        if (!handler.onOutdoorTemp(j.getDouble("outdoor_temp_c"))) {
                            writeHttp(s.getOutputStream(), 400, "application/json", "{\"error\":\"invalid_outdoor_temperature\"}");
                            return;
                        }
                        any = true;
                    }
                    if (!any) {
                        writeHttp(s.getOutputStream(), 400, "application/json", "{\"error\":\"missing_temperature\"}");
                        return;
                    }
                    resp = handler.getStateJson();
                } else if ("/api/media".equals(path)) {
                    JSONObject j = new JSONObject(body);
                    if (!handler.onMediaCommand(j)) {
                        writeHttp(s.getOutputStream(), 409, "application/json", "{\"error\":\"media_command_unavailable\"}");
                        return;
                    }
                    resp = handler.getStateJson();
                } else if ("/api/hue".equals(path)) {
                    JSONObject j = new JSONObject(body);
                    if (!handler.onHueCommand(j)) {
                        writeHttp(s.getOutputStream(), 409, "application/json", "{\"error\":\"hue_command_unavailable\"}");
                        return;
                    }
                    resp = handler.getStateJson();
                } else if ("/api/camera".equals(path)) {
                    JSONObject j = body.trim().isEmpty() ? new JSONObject() : new JSONObject(body);
                    resp = handler.onCameraCommand(j);
                } else if ("/api/presence".equals(path)) {
                    JSONObject j = body.trim().isEmpty() ? new JSONObject() : new JSONObject(body);
                    resp = handler.onPresenceCommand(j);
                } else if ("/api/ota".equals(path)) {
                    JSONObject j = body.trim().isEmpty() ? new JSONObject() : new JSONObject(body);
                    resp = handler.onOtaCommand(j);
                } else if ("/api/system/adb".equals(path)) {
                    JSONObject j = body.trim().isEmpty() ? new JSONObject() : new JSONObject(body);
                    resp = handler.onAdbCommand(j);
                } else {
                    writeHttp(s.getOutputStream(), 404, "application/json", "{\"error\":\"not_found\"}");
                    return;
                }
                writeHttp(s.getOutputStream(), 200, "application/json", resp.toString());
                return;
            }

            writeHttp(s.getOutputStream(), 405, "application/json", "{\"error\":\"method_not_allowed\"}");
        } catch (Exception e) {
            try {
                JSONObject err = new JSONObject().put("error", String.valueOf(e.getMessage()));
                writeHttp(s.getOutputStream(), 400, "application/json", err.toString());
            } catch (Exception ignored) {
            }
        } finally {
            activeSockets.remove(s);
            try { s.close(); } catch (Exception ignored) {}
        }
    }

    private static byte[] readExact(InputStream is, int len, long deadlineNs) throws IOException {
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            if (System.nanoTime() > deadlineNs) throw new IOException("HTTP body timeout");
            int n = is.read(buf, off, len - off);
            if (n < 0) throw new IOException("Truncated HTTP body");
            off += n;
        }
        return buf;
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a.length() != b.length()) return false;
        int diff = 0;
        for (int i = 0; i < a.length(); i++) {
            diff |= a.charAt(i) ^ b.charAt(i);
        }
        return diff == 0;
    }

    private static void writeHttp(OutputStream os, int status, String contentType, String bodyStr) throws Exception {
        byte[] payload = bodyStr.getBytes(StandardCharsets.UTF_8);
        String hdr = "HTTP/1.1 " + status + (status == 200 ? " OK" : " ERR") + "\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + payload.length + "\r\n"
                + "X-Content-Type-Options: nosniff\r\n"
                + "Connection: close\r\n\r\n";
        os.write(hdr.getBytes(StandardCharsets.US_ASCII));
        os.write(payload);
        os.flush();
    }
}
