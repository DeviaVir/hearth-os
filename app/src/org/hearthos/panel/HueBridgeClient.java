package org.hearthos.panel;

import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * Hardened direct local LAN Philips Hue Bridge v2 CLIP API client + SSE eventstream listener.
 *
 * Hardening:
 *   - Network I/O runs completely outside synchronized monitors (zero UI ANR stalls!)
 *   - Publishes immutable snapshots atomically
 *   - Explicitly disconnects active SSE HttpURLConnection on stopEventStream()
 *   - Restricts bridge host to RFC1918 / loopback LAN addresses (no cloud exfiltration)
 *   - Pins Hue Bridge leaf certificate SHA-256 fingerprint on first pair (TOFU pinning)
 */
public final class HueBridgeClient {
    public static final class LightState {
        public final String id;
        public final String name;
        public final boolean on;
        public final float brightness;
        public final int mirek;
        public final String ownerDeviceId;

        public LightState(String id, String name, boolean on, float brightness, int mirek) {
            this(id, name, on, brightness, mirek, "");
        }

        public LightState(String id, String name, boolean on, float brightness, int mirek, String ownerDeviceId) {
            this.id = id;
            this.name = name;
            this.on = on;
            this.brightness = brightness;
            this.mirek = mirek;
            this.ownerDeviceId = ownerDeviceId == null ? "" : ownerDeviceId;
        }
    }

    public static final class GroupState {
        public final String groupId;
        public final String resourceId;
        public final String name;
        public final boolean isZone;
        public final boolean on;
        public final float brightness;
        public final Set<String> lightIds;
        public final boolean hasChildrenMetadata;

        public GroupState(String groupId, String name, boolean isZone, boolean on, float brightness) {
            this(groupId, "", name, isZone, on, brightness, Collections.<String>emptySet(), false);
        }

        public GroupState(
                String groupId, String resourceId, String name, boolean isZone, boolean on, float brightness,
                Set<String> lightIds, boolean hasChildrenMetadata) {
            this.groupId = groupId;
            this.resourceId = resourceId == null ? "" : resourceId;
            this.name = name;
            this.isZone = isZone;
            this.on = on;
            this.brightness = brightness;
            this.lightIds = Collections.unmodifiableSet(new LinkedHashSet<>(lightIds));
            this.hasChildrenMetadata = hasChildrenMetadata;
        }
    }

    public static final class SceneState {
        public final String id;
        public final String name;
        public final boolean active;
        public final String groupRid;

        public SceneState(String id, String name, boolean active) {
            this(id, name, active, "");
        }

        public SceneState(String id, String name, boolean active, String groupRid) {
            this.id = id;
            this.name = name;
            this.active = active;
            this.groupRid = groupRid == null ? "" : groupRid;
        }
    }

    public static final class MotionSensorState {
        public final String id;
        public final String ownerDeviceId;
        public final String name;
        public final boolean enabled;
        public final boolean motion;

        public MotionSensorState(String id, String ownerDeviceId, String name, boolean enabled, boolean motion) {
            this.id = id;
            this.ownerDeviceId = ownerDeviceId == null ? "" : ownerDeviceId;
            this.name = (name == null || name.trim().isEmpty()) ? id : name.trim();
            this.enabled = enabled;
            this.motion = motion;
        }
    }

    public interface Listener {
        void onHueStateUpdated(List<GroupState> groups, List<LightState> lights, List<SceneState> scenes);
    }

    public interface MotionListener {
        void onHueMotionEvent(MotionSensorState sensor, boolean motionDetected);
    }

    private final String baseUrl;
    private volatile String appKey;
    private volatile String pinnedCertSha256;
    private volatile List<GroupState> groups = Collections.emptyList();
    private volatile List<LightState> lights = Collections.emptyList();
    private volatile List<SceneState> scenes = Collections.emptyList();
    private volatile List<MotionSensorState> motionSensors = Collections.emptyList();
    private volatile MotionListener motionListener;
    private volatile boolean running = false;
    private volatile HttpURLConnection activeSseConn = null;
    private Thread sseThread;

    public HueBridgeClient(String bridgeHostOrUrl, String appKey) {
        this(bridgeHostOrUrl, appKey, "");
    }

    public HueBridgeClient(String bridgeHostOrUrl, String appKey, String pinnedCertSha256) {
        String url;
        if (bridgeHostOrUrl.startsWith("http://") || bridgeHostOrUrl.startsWith("https://")) {
            url = bridgeHostOrUrl.endsWith("/")
                    ? bridgeHostOrUrl.substring(0, bridgeHostOrUrl.length() - 1)
                    : bridgeHostOrUrl;
        } else {
            url = "https://" + bridgeHostOrUrl;
        }
        validateLanUrl(url);
        this.baseUrl = url;
        this.appKey = appKey == null ? "" : appKey;
        this.pinnedCertSha256 = pinnedCertSha256 == null ? "" : pinnedCertSha256.trim().toLowerCase();
    }

    private static void validateLanUrl(String urlStr) {
        try {
            URL u = new URL(urlStr);
            String host = u.getHost();
            InetAddress addr = InetAddress.getByName(host);
            if (!(addr.isSiteLocalAddress() || addr.isLoopbackAddress() || addr.isLinkLocalAddress())) {
                throw new SecurityException("Hue Bridge host must be a private LAN IP: " + host);
            }
            // Allow plain http only for localhost simulator testing; require https on LAN
            if ("http".equalsIgnoreCase(u.getProtocol()) && !addr.isLoopbackAddress()) {
                throw new SecurityException("Non-loopback Hue Bridge must use HTTPS");
            }
        } catch (SecurityException se) {
            throw se;
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid Hue Bridge address: " + urlStr, e);
        }
    }

    public String getAppKey() { return appKey; }
    public String getPinnedCertSha256() { return pinnedCertSha256; }
    public void setMotionListener(MotionListener ml) { this.motionListener = ml; }

    public String pairWithBridge() throws Exception {
        String resp = request("POST", "/api", "{\"devicetype\":\"hearthos#panel\",\"generateclientkey\":true}");
        JSONArray arr = new JSONArray(resp);
        JSONObject first = arr.getJSONObject(0);
        if (first.has("error")) {
            throw new IllegalStateException(first.getJSONObject("error").optString("description", "pair failed"));
        }
        String key = first.getJSONObject("success").getString("username");
        this.appKey = key;
        return key;
    }

    /** Fetch resources completely outside any lock, then publish snapshots atomically. */
    public void refreshResources(Listener listener) throws Exception {
        String lightJson = request("GET", "/clip/v2/resource/light", null);
        JSONArray lData = new JSONObject(lightJson).getJSONArray("data");
        List<LightState> nextLights = new ArrayList<>();
        Map<String, List<String>> deviceToLights = new HashMap<>();
        for (int i = 0; i < lData.length(); i++) {
            JSONObject o = lData.getJSONObject(i);
            String id = o.getString("id");
            String name = o.optJSONObject("metadata") != null
                    ? o.optJSONObject("metadata").optString("name", id) : id;
            boolean on = o.optJSONObject("on") != null && o.optJSONObject("on").optBoolean("on", false);
            float bri = o.optJSONObject("dimming") != null
                    ? (float) o.optJSONObject("dimming").optDouble("brightness", 50.0) : 50.0f;
            int mirek = o.optJSONObject("color_temperature") != null
                    ? o.optJSONObject("color_temperature").optInt("mirek", 350) : 350;
            String ownerDev = o.optJSONObject("owner") != null
                    ? o.optJSONObject("owner").optString("rid", "") : "";
            nextLights.add(new LightState(id, name, on, bri, mirek, ownerDev));
            if (!ownerDev.isEmpty()) {
                List<String> list = deviceToLights.get(ownerDev);
                if (list == null) {
                    list = new ArrayList<>();
                    deviceToLights.put(ownerDev, list);
                }
                list.add(id);
            }
        }

        Map<String, JSONObject> grpMap = new HashMap<>();
        try {
            JSONArray gData = new JSONObject(request("GET", "/clip/v2/resource/grouped_light", null)).getJSONArray("data");
            for (int i = 0; i < gData.length(); i++) {
                JSONObject g = gData.getJSONObject(i);
                grpMap.put(g.getString("id"), g);
            }
        } catch (Exception ignored) {
        }
        List<GroupState> nextGroups = new ArrayList<>();
        loadRoomsOrZones("/clip/v2/resource/room", false, grpMap, deviceToLights, nextGroups);
        loadRoomsOrZones("/clip/v2/resource/zone", true, grpMap, deviceToLights, nextGroups);

        String sceneJson = request("GET", "/clip/v2/resource/scene", null);
        JSONArray sData = new JSONObject(sceneJson).getJSONArray("data");
        List<SceneState> nextScenes = new ArrayList<>();
        for (int i = 0; i < sData.length(); i++) {
            JSONObject o = sData.getJSONObject(i);
            String id = o.getString("id");
            String name = o.optJSONObject("metadata") != null
                    ? o.optJSONObject("metadata").optString("name", id) : id;
            boolean active = o.optJSONObject("status") != null
                    && !"inactive".equals(o.optJSONObject("status").optString("active", "inactive"));
            String grpRid = o.optJSONObject("group") != null
                    ? o.optJSONObject("group").optString("rid", "") : "";
            nextScenes.add(new SceneState(id, name, active, grpRid));
        }

        this.groups = Collections.unmodifiableList(nextGroups);
        this.lights = Collections.unmodifiableList(nextLights);
        this.scenes = Collections.unmodifiableList(nextScenes);
        this.motionSensors = Collections.unmodifiableList(loadMotionSensors());

        if (listener != null) {
            listener.onHueStateUpdated(this.groups, this.lights, this.scenes);
        }
    }

    private List<MotionSensorState> loadMotionSensors() {
        List<MotionSensorState> out = new ArrayList<>();
        try {
            Map<String, String> deviceNames = new HashMap<>();
            try {
                JSONArray devArr = new JSONObject(request("GET", "/clip/v2/resource/device", null)).getJSONArray("data");
                for (int i = 0; i < devArr.length(); i++) {
                    JSONObject d = devArr.optJSONObject(i);
                    if (d == null) continue;
                    String did = d.optString("id", "");
                    String dname = d.optJSONObject("metadata") != null
                            ? d.optJSONObject("metadata").optString("name", "").trim() : "";
                    if (!did.isEmpty() && !dname.isEmpty()) {
                        deviceNames.put(did, dname);
                    }
                }
            } catch (Exception ignored) {
            }

            JSONArray mArr = new JSONObject(request("GET", "/clip/v2/resource/motion", null)).getJSONArray("data");
            for (int i = 0; i < mArr.length(); i++) {
                JSONObject o = mArr.optJSONObject(i);
                if (o == null) continue;
                String id = o.optString("id", "").trim();
                if (id.isEmpty()) continue;
                String ownerDev = o.optJSONObject("owner") != null
                        ? o.optJSONObject("owner").optString("rid", "") : "";
                boolean enabled = o.optBoolean("enabled", true);
                boolean motion = parseMotionDetected(o, false);
                String name = deviceNames.get(ownerDev);
                if (name == null || name.isEmpty()) {
                    name = "Hue Motion " + id.substring(0, Math.min(6, id.length()));
                }
                if (name.length() > 36) name = name.substring(0, 36);
                out.add(new MotionSensorState(id, ownerDev, name, enabled, motion));
            }
            Collections.sort(out, new java.util.Comparator<MotionSensorState>() {
                @Override
                public int compare(MotionSensorState a, MotionSensorState b) {
                    return a.name.compareToIgnoreCase(b.name);
                }
            });
        } catch (Exception ignored) {
        }
        return out;
    }

    private static boolean parseMotionDetected(JSONObject item, boolean fallback) {
        if (item == null) return fallback;
        JSONObject m = item.optJSONObject("motion");
        if (m == null) return fallback;
        JSONObject report = m.optJSONObject("motion_report");
        if (report != null && report.has("motion")) {
            return report.optBoolean("motion", fallback);
        }
        if (m.has("motion")) {
            return m.optBoolean("motion", fallback);
        }
        return fallback;
    }

    private void loadRoomsOrZones(
            String endpoint, boolean isZone, Map<String, JSONObject> grpMap,
            Map<String, List<String>> deviceToLights, List<GroupState> out) {
        try {
            JSONArray arr = new JSONObject(request("GET", endpoint, null)).getJSONArray("data");
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                String resourceId = o.optString("id", "");
                String name = o.optJSONObject("metadata") != null
                        ? o.optJSONObject("metadata").optString("name", resourceId) : resourceId;
                JSONArray children = o.optJSONArray("children");
                boolean hasChildren = (children != null);
                Set<String> memberLights = new LinkedHashSet<>();
                if (children != null) {
                    for (int c = 0; c < children.length(); c++) {
                        JSONObject ch = children.optJSONObject(c);
                        if (ch == null) continue;
                        String rid = ch.optString("rid", "");
                        String rtype = ch.optString("rtype", "");
                        if (rid.isEmpty()) continue;
                        if ("light".equals(rtype)) {
                            memberLights.add(rid);
                        } else if ("device".equals(rtype)) {
                            List<String> devLights = deviceToLights.get(rid);
                            if (devLights != null) memberLights.addAll(devLights);
                        }
                    }
                }
                JSONArray svcs = o.optJSONArray("services");
                if (svcs == null) continue;
                for (int j = 0; j < svcs.length(); j++) {
                    JSONObject svc = svcs.getJSONObject(j);
                    if ("grouped_light".equals(svc.optString("rtype"))) {
                        String gid = svc.getString("rid");
                        JSONObject g = grpMap.get(gid);
                        boolean on = g != null && g.optJSONObject("on") != null && g.optJSONObject("on").optBoolean("on", false);
                        float bri = g != null && g.optJSONObject("dimming") != null
                                ? (float) g.optJSONObject("dimming").optDouble("brightness", 50.0) : 50.0f;
                        out.add(new GroupState(gid, resourceId, name, isZone, on, bri, memberLights, hasChildren));
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    public void setLight(String lightId, boolean on, Float brightness, Integer mirek) throws Exception {
        request("PUT", "/clip/v2/resource/light/" + lightId, buildLightBody(on, brightness, mirek).toString());
    }

    public void setGroupedLight(String groupId, boolean on, Float brightness, Integer mirek) throws Exception {
        request("PUT", "/clip/v2/resource/grouped_light/" + groupId, buildLightBody(on, brightness, mirek).toString());
    }

    private static JSONObject buildLightBody(boolean on, Float brightness, Integer mirek) throws Exception {
        JSONObject body = new JSONObject();
        body.put("on", new JSONObject().put("on", on));
        if (brightness != null) {
            body.put("dimming", new JSONObject().put("brightness", Math.max(1.0, Math.min(100.0, brightness))));
        }
        if (mirek != null) {
            body.put("color_temperature", new JSONObject().put("mirek", Math.max(153, Math.min(500, mirek))));
        }
        return body;
    }

    public void recallScene(String sceneId) throws Exception {
        request("PUT", "/clip/v2/resource/scene/" + sceneId, "{\"recall\":{\"action\":\"active\"}}");
    }

    private static final int MAX_HTTP_RESPONSE_BYTES = 524288; // 512 KB cap
    private static final int MAX_SSE_LINE_BYTES = 65536;       // 64 KB cap

    public void startEventStream(final Listener listener) {
        if (running || appKey.isEmpty()) return;
        running = true;
        sseThread = new Thread(new Runnable() {
            @Override
            public void run() {
                long backoffMs = 2000L;
                while (running) {
                    HttpURLConnection conn = null;
                    try {
                        // Always sync full Hue resource state on startup AND every SSE reconnect
                        refreshResources(listener);
                        backoffMs = 2000L;

                        conn = openConnection("/eventstream/clip/v2", "GET");
                        activeSseConn = conn;
                        conn.setRequestProperty("Accept", "text/event-stream");
                        conn.setReadTimeout(45_000);
                        InputStream is = conn.getInputStream();
                        String line;
                        while (running && (line = readBoundedLine(is, MAX_SSE_LINE_BYTES)) != null) {
                            if (line.startsWith("data:")) {
                                applySsePayload(line.substring(5).trim(), listener);
                            }
                        }
                        // Normal EOF still backs off to avoid tight reconnect spin
                        if (!running) break;
                        try { Thread.sleep(backoffMs); } catch (InterruptedException ie) { break; }
                        backoffMs = Math.min(30_000L, backoffMs * 2L);
                    } catch (Exception ignored) {
                        if (!running) break;
                        try { Thread.sleep(backoffMs); } catch (InterruptedException ie) { break; }
                        backoffMs = Math.min(30_000L, backoffMs * 2L);
                    } finally {
                        activeSseConn = null;
                        if (conn != null) conn.disconnect();
                    }
                }
            }
        }, "hue-sse");
        sseThread.setDaemon(true);
        sseThread.start();
    }

    public void stopEventStream() {
        running = false;
        HttpURLConnection conn = activeSseConn;
        if (conn != null) {
            try { conn.disconnect(); } catch (Exception ignored) {}
        }
        if (sseThread != null) sseThread.interrupt();
    }

    private void applySsePayload(String jsonStr, Listener listener) {
        try {
            JSONArray events = new JSONArray(jsonStr);
            List<LightState> nextLights = new ArrayList<>(this.lights);
            List<GroupState> nextGroups = new ArrayList<>(this.groups);
            List<SceneState> nextScenes = new ArrayList<>(this.scenes);
            List<MotionSensorState> nextMotions = new ArrayList<>(this.motionSensors);
            List<MotionSensorState> firedMotions = null;
            boolean changed = false;
            for (int i = 0; i < events.length(); i++) {
                JSONArray items = events.getJSONObject(i).optJSONArray("data");
                if (items == null) continue;
                for (int j = 0; j < items.length(); j++) {
                    JSONObject item = items.getJSONObject(j);
                    String type = item.optString("type");
                    String id = item.optString("id");
                    if ("light".equals(type)) {
                        for (int k = 0; k < nextLights.size(); k++) {
                            LightState l = nextLights.get(k);
                            if (l.id.equals(id)) {
                                boolean on = item.has("on") ? item.getJSONObject("on").optBoolean("on", l.on) : l.on;
                                float bri = item.has("dimming") ? (float) item.getJSONObject("dimming").optDouble("brightness", l.brightness) : l.brightness;
                                int mir = item.has("color_temperature") ? item.getJSONObject("color_temperature").optInt("mirek", l.mirek) : l.mirek;
                                nextLights.set(k, new LightState(l.id, l.name, on, bri, mir, l.ownerDeviceId));
                                changed = true;
                            }
                        }
                    } else if ("grouped_light".equals(type)) {
                        for (int k = 0; k < nextGroups.size(); k++) {
                            GroupState g = nextGroups.get(k);
                            if (g.groupId.equals(id)) {
                                boolean on = item.has("on") ? item.getJSONObject("on").optBoolean("on", g.on) : g.on;
                                float bri = item.has("dimming") ? (float) item.getJSONObject("dimming").optDouble("brightness", g.brightness) : g.brightness;
                                nextGroups.set(k, new GroupState(
                                        g.groupId, g.resourceId, g.name, g.isZone, on, bri, g.lightIds, g.hasChildrenMetadata));
                                changed = true;
                            }
                        }
                    } else if ("scene".equals(type) && item.has("status")) {
                        String st = item.getJSONObject("status").optString("active", "inactive");
                        boolean active = !"inactive".equals(st);
                        for (int k = 0; k < nextScenes.size(); k++) {
                            SceneState sc = nextScenes.get(k);
                            if (sc.id.equals(id) && sc.active != active) {
                                nextScenes.set(k, new SceneState(sc.id, sc.name, active, sc.groupRid));
                                changed = true;
                            }
                        }
                    } else if ("motion".equals(type) && item.has("motion")) {
                        boolean detected = parseMotionDetected(item, false);
                        MotionSensorState matched = null;
                        for (int k = 0; k < nextMotions.size(); k++) {
                            MotionSensorState ms = nextMotions.get(k);
                            if (ms.id.equals(id)) {
                                boolean en = item.has("enabled") ? item.optBoolean("enabled", ms.enabled) : ms.enabled;
                                matched = new MotionSensorState(ms.id, ms.ownerDeviceId, ms.name, en, detected);
                                if (ms.motion != detected || ms.enabled != en) {
                                    nextMotions.set(k, matched);
                                    changed = true;
                                }
                                break;
                            }
                        }
                        if (matched == null && !id.isEmpty()) {
                            String ownerDev = item.optJSONObject("owner") != null
                                    ? item.optJSONObject("owner").optString("rid", "") : "";
                            matched = new MotionSensorState(id, ownerDev, "Hue Motion", true, detected);
                        }
                        if (matched != null && detected) {
                            if (firedMotions == null) firedMotions = new ArrayList<>();
                            firedMotions.add(matched);
                        }
                    }
                }
            }
            if (changed) {
                this.lights = Collections.unmodifiableList(nextLights);
                this.groups = Collections.unmodifiableList(nextGroups);
                this.scenes = Collections.unmodifiableList(nextScenes);
                this.motionSensors = Collections.unmodifiableList(nextMotions);
                if (listener != null) {
                    listener.onHueStateUpdated(this.groups, this.lights, this.scenes);
                }
            }
            if (firedMotions != null) {
                MotionListener ml = this.motionListener;
                if (ml != null) {
                    for (MotionSensorState ms : firedMotions) {
                        ml.onHueMotionEvent(ms, true);
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    public List<GroupState> getGroupsSnapshot() { return groups; }
    public List<LightState> getLightsSnapshot() { return lights; }
    public List<SceneState> getScenesSnapshot() { return scenes; }
    public List<MotionSensorState> getMotionSensorsSnapshot() { return motionSensors; }

    private String request(String method, String path, String jsonBody) throws Exception {
        HttpURLConnection conn = openConnection(path, method);
        try {
            if (jsonBody != null) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json");
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(jsonBody.getBytes(StandardCharsets.UTF_8));
                }
            }
            int code = conn.getResponseCode();
            InputStream stream = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String body = stream == null ? "" : readBoundedStream(stream, MAX_HTTP_RESPONSE_BYTES);
            if (code >= 400) throw new IllegalStateException("Hue HTTP " + code + ": " + body);
            return body;
        } finally {
            conn.disconnect();
        }
    }

    private static String readBoundedStream(InputStream is, int maxBytes) throws Exception {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int total = 0, n;
        try {
            while ((n = is.read(buf)) >= 0) {
                total += n;
                if (total > maxBytes) throw new IllegalStateException("Hue response exceeds " + maxBytes + " byte cap");
                bos.write(buf, 0, n);
            }
        } finally {
            try { is.close(); } catch (Exception ignored) {}
        }
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    private static String readBoundedLine(InputStream is, int maxBytes) throws Exception {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream(256);
        int b;
        boolean sawAny = false;
        while ((b = is.read()) != -1) {
            sawAny = true;
            if (b == '\n') break;
            if (b != '\r') {
                if (bos.size() >= maxBytes) throw new IllegalStateException("Hue SSE line exceeds " + maxBytes + " byte cap");
                bos.write(b);
            }
        }
        if (!sawAny) return null;
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    private HttpURLConnection openConnection(String path, String method) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(baseUrl + path).openConnection();
        conn.setInstanceFollowRedirects(false); // Never leak hue-application-key across redirects!
        if (conn instanceof HttpsURLConnection) {
            SSLContext sc = SSLContext.getInstance("TLS");
            sc.init(null, new TrustManager[]{new X509TrustManager() {
                public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                public void checkClientTrusted(X509Certificate[] c, String a) {}
                public void checkServerTrusted(X509Certificate[] chain, String a) throws CertificateException {
                    if (chain == null || chain.length == 0) throw new CertificateException("Empty Hue cert chain");
                    try {
                        MessageDigest md = MessageDigest.getInstance("SHA-256");
                        byte[] dig = md.digest(chain[0].getEncoded());
                        StringBuilder sb = new StringBuilder(64);
                        for (byte b : dig) sb.append(String.format("%02x", b & 0xFF));
                        String sha = sb.toString();
                        if (pinnedCertSha256.isEmpty()) {
                            pinnedCertSha256 = sha; // TOFU pin on initial local pairing
                        } else if (!pinnedCertSha256.equals(sha)) {
                            throw new CertificateException("Hue Bridge certificate pin mismatch! Expected " + pinnedCertSha256 + " got " + sha);
                        }
                    } catch (CertificateException ce) {
                        throw ce;
                    } catch (Exception e) {
                        throw new CertificateException(e);
                    }
                }
            }}, new SecureRandom());
            ((HttpsURLConnection) conn).setSSLSocketFactory(sc.getSocketFactory());
            ((HttpsURLConnection) conn).setHostnameVerifier(new HostnameVerifier() {
                public boolean verify(String h, javax.net.ssl.SSLSession s) { return true; }
            });
        }
        conn.setRequestMethod(method);
        conn.setConnectTimeout(4000);
        conn.setReadTimeout(6000);
        if (!appKey.isEmpty()) {
            conn.setRequestProperty("hue-application-key", appKey);
        }
        return conn;
    }
}
