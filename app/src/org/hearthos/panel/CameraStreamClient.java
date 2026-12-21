package org.hearthos.panel;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Ultra-lightweight local LAN MJPEG / JPEG camera client for Shelly Wall Display Gen 1 (MT6580).
 *
 * Design guarantees:
 *   - Zero Android imports so full HTTP MJPEG/JPEG protocol & SSRF tests run directly on JVM.
 *   - Zero background network or CPU work unless setActive(true) (only while viewing Camera tab & awake).
 *   - Strict private-LAN URL enforcement (RFC1918 / loopback / link-local) with redirects disabled so
 *     Home Assistant Bearer tokens can never leak off-LAN.
 *   - Hard 2 MB per-frame cap so malformed or 4K streams can never OOM Android 7's 128 MB heap.
 *   - Supports multipart/x-mixed-replace MJPEG (both Content-Length and boundary-delimited parts)
 *     and single-frame image/jpeg polling, with automatic fallback to cameraSnapshotUrl.
 */
public final class CameraStreamClient {
    public static final int MAX_FRAME_BYTES = 2 * 1024 * 1024;
    private static final int MAX_DISCOVERY_BYTES = 2 * 1024 * 1024;
    private static final int CONNECT_TIMEOUT_MS = 5000;
    private static final int READ_TIMEOUT_MS = 15000; // Allow cold-start RTSP->MJPEG first I-frame (e.g. Comelit/go2rtc)

    public static final class DiscoveredHaCamera {
        public final String entityId;
        public final String friendlyName;
        public final String state;
        public final String streamUrl;
        public final String snapshotUrl;

        public DiscoveredHaCamera(String entityId, String friendlyName, String state, String streamUrl, String snapshotUrl) {
            this.entityId = entityId;
            this.friendlyName = friendlyName;
            this.state = state;
            this.streamUrl = streamUrl;
            this.snapshotUrl = snapshotUrl;
        }
    }

    public static final class CameraSnapshot {
        public final boolean active;
        public final boolean streaming;
        public final String mode;       // idle | unconfigured | connecting | mjpeg | snapshot | error
        public final float fps;
        public final long frameSeq;
        public final long lastFrameMonoMs;
        public final String lastError;

        public CameraSnapshot(
                boolean active, boolean streaming, String mode,
                float fps, long frameSeq, long lastFrameMonoMs, String lastError) {
            this.active = active;
            this.streaming = streaming;
            this.mode = mode == null ? "idle" : mode;
            this.fps = fps;
            this.frameSeq = frameSeq;
            this.lastFrameMonoMs = lastFrameMonoMs;
            this.lastError = lastError == null ? "" : lastError;
        }

        public static CameraSnapshot idle() {
            return new CameraSnapshot(false, false, "idle", 0f, 0L, 0L, "");
        }
    }

    public interface Listener {
        void onJpegFrame(byte[] jpegBytes, CameraSnapshot snapshot);
        void onCameraStatus(CameraSnapshot snapshot);
    }

    private final Listener listener;
    private final Object lock = new Object();

    private volatile String streamUrl = "";
    private volatile String snapshotUrl = "";
    private volatile String authHeader = "";
    private volatile int refreshMs = 1000;

    private volatile boolean active = false;
    private volatile boolean shutdown = false;
    private volatile int configGen = 0;
    private volatile HttpURLConnection currentConn = null;
    private volatile Thread workerThread = null;
    private volatile CameraSnapshot lastSnapshot = CameraSnapshot.idle();

    private long frameSeq = 0L;
    private long lastFrameMonoMs = 0L;
    private float emaFps = 0f;

    public CameraStreamClient(Listener listener) {
        this.listener = listener;
    }

    public static boolean isAllowedLanCameraUrl(String urlStr) {
        if (urlStr == null) return false;
        String trimmed = urlStr.trim();
        if (trimmed.isEmpty() || trimmed.length() > 512) return false;
        try {
            URL u = new URL(trimmed);
            String proto = u.getProtocol().toLowerCase(Locale.US);
            if (!"http".equals(proto) && !"https".equals(proto)) return false;
            String host = u.getHost();
            if (host == null || host.isEmpty()) return false;
            InetAddress addr = InetAddress.getByName(host);
            return addr.isSiteLocalAddress() || addr.isLoopbackAddress() || addr.isLinkLocalAddress();
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Discover all camera.* entities from a local LAN Home Assistant instance (/api/states).
     * Works generically for Google Home/Nest, Comelit, UniFi, Frigate, Reolink, ESPHome, or any HA camera.
     */
    public static List<DiscoveredHaCamera> discoverHomeAssistantCameras(String haBaseUrl, String haToken) throws IOException {
        if (!isAllowedLanCameraUrl(haBaseUrl)) {
            throw new IOException("Home Assistant URL must be a local LAN HTTP/HTTPS address");
        }
        String base = haBaseUrl.trim();
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        if (base.endsWith("/api")) base = base.substring(0, base.length() - 4);
        String statesUrl = base + "/api/states";

        HttpURLConnection conn = (HttpURLConnection) new URL(statesUrl).openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(6000);
        conn.setUseCaches(false);
        conn.setRequestMethod("GET");
        conn.setRequestProperty("Accept", "application/json");
        if (haToken != null && !haToken.trim().isEmpty()) {
            String tok = haToken.trim();
            conn.setRequestProperty("Authorization", tok.regionMatches(true, 0, "Bearer ", 0, 7) ? tok : ("Bearer " + tok));
        }

        try {
            int code = conn.getResponseCode();
            if (code == 401 || code == 403) {
                throw new IOException("Home Assistant auth error (HTTP " + code + ")");
            }
            if (code < 200 || code >= 300) {
                throw new IOException("Home Assistant HTTP " + code);
            }
            byte[] raw = readBoundedAll(conn.getInputStream(), MAX_DISCOVERY_BYTES);
            JSONArray arr = new JSONArray(new String(raw, StandardCharsets.UTF_8));
            List<DiscoveredHaCamera> out = new ArrayList<>();
            for (int i = 0; i < arr.length() && out.size() < 32; i++) {
                JSONObject item = arr.optJSONObject(i);
                if (item == null) continue;
                String eid = item.optString("entity_id", "").trim();
                if (!eid.startsWith("camera.") || eid.length() > 120) continue;
                String state = item.optString("state", "unknown");
                JSONObject attrs = item.optJSONObject("attributes");
                String friendly = attrs != null ? attrs.optString("friendly_name", "").trim() : "";
                if (friendly.isEmpty()) friendly = prettifyEntityId(eid);
                if (friendly.length() > 36) friendly = friendly.substring(0, 36);
                out.add(new DiscoveredHaCamera(
                        eid,
                        friendly,
                        state,
                        base + "/api/camera_proxy_stream/" + eid,
                        base + "/api/camera_proxy/" + eid));
            }
            Collections.sort(out, new Comparator<DiscoveredHaCamera>() {
                @Override
                public int compare(DiscoveredHaCamera a, DiscoveredHaCamera b) {
                    return a.friendlyName.compareToIgnoreCase(b.friendlyName);
                }
            });
            return out;
        } catch (IOException ioe) {
            throw ioe;
        } catch (Exception e) {
            throw new IOException("Invalid Home Assistant /api/states JSON: " + e.getMessage());
        } finally {
            conn.disconnect();
        }
    }

    private static String prettifyEntityId(String entityId) {
        String s = entityId.startsWith("camera.") ? entityId.substring(7) : entityId;
        String[] parts = s.split("_+");
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (p.isEmpty()) continue;
            if (sb.length() > 0) sb.append(' ');
            sb.append(Character.toUpperCase(p.charAt(0)));
            if (p.length() > 1) sb.append(p.substring(1));
        }
        return sb.length() == 0 ? "Camera" : sb.toString();
    }

    public void configure(String streamUrl, String snapshotUrl, String authHeader, int refreshMs) {
        String su = streamUrl == null ? "" : streamUrl.trim();
        String sn = snapshotUrl == null ? "" : snapshotUrl.trim();
        String ah = authHeader == null ? "" : authHeader.trim();
        int rMs = Math.max(350, Math.min(10000, refreshMs));
        boolean changed;
        synchronized (lock) {
            changed = !su.equals(this.streamUrl) || !sn.equals(this.snapshotUrl)
                    || !ah.equals(this.authHeader) || rMs != this.refreshMs;
            this.streamUrl = su;
            this.snapshotUrl = sn;
            this.authHeader = ah;
            this.refreshMs = rMs;
            if (changed) {
                configGen++;
                disconnectCurrent();
                lock.notifyAll();
            }
        }
        if (changed && active) {
            emitStatus("connecting", "");
        }
    }

    public void setActive(boolean wantActive) {
        synchronized (lock) {
            if (shutdown) return;
            if (this.active == wantActive) return;
            this.active = wantActive;
            if (!wantActive) {
                emaFps = 0f;
                disconnectCurrent();
                lock.notifyAll();
                publishSnapshot(new CameraSnapshot(false, false, "idle", 0f, frameSeq, lastFrameMonoMs, ""));
                return;
            }
            if (workerThread == null || !workerThread.isAlive()) {
                workerThread = new Thread(new Runnable() {
                    @Override public void run() { runLoop(); }
                }, "hearth-camera-stream");
                workerThread.setDaemon(true);
                workerThread.start();
            }
            lock.notifyAll();
        }
        emitStatus("connecting", "");
    }

    public void requestRefresh() {
        synchronized (lock) {
            configGen++;
            disconnectCurrent();
            lock.notifyAll();
        }
    }

    public CameraSnapshot getSnapshot() {
        CameraSnapshot s = lastSnapshot;
        if (s.streaming && s.lastFrameMonoMs > 0L) {
            long ageMs = monoMs() - s.lastFrameMonoMs;
            if (ageMs > Math.max(6000L, refreshMs * 3L)) {
                return new CameraSnapshot(s.active, false, s.mode, 0f, s.frameSeq, s.lastFrameMonoMs, s.lastError);
            }
        }
        return s;
    }

    public void shutdown() {
        synchronized (lock) {
            shutdown = true;
            active = false;
            disconnectCurrent();
            lock.notifyAll();
        }
        Thread t = workerThread;
        if (t != null) t.interrupt();
    }

    private void disconnectCurrent() {
        HttpURLConnection c = currentConn;
        currentConn = null;
        if (c != null) {
            try { c.disconnect(); } catch (Exception ignored) {}
        }
    }

    private void runLoop() {
        int backoffMs = 1000;
        int snapshotFallbackRemaining = 0;
        int lastGen = -1;

        while (!shutdown) {
            String su, sn, ah;
            int rMs, gen;
            synchronized (lock) {
                while (!shutdown && !active) {
                    backoffMs = 1000;
                    snapshotFallbackRemaining = 0;
                    try { lock.wait(500); } catch (InterruptedException ie) {
                        if (shutdown) return;
                    }
                }
                if (shutdown) return;
                su = this.streamUrl;
                sn = this.snapshotUrl;
                ah = this.authHeader;
                rMs = this.refreshMs;
                gen = this.configGen;
            }
            if (gen != lastGen) {
                lastGen = gen;
                backoffMs = 1000;
                snapshotFallbackRemaining = 0;
            }

            boolean hasStream = !su.isEmpty();
            boolean hasSnap = !sn.isEmpty();
            if (!hasStream && !hasSnap) {
                emitStatus("unconfigured", "");
                sleepInterruptible(2000, gen);
                continue;
            }

            String targetUrl;
            boolean usingFallbackSnap = false;
            if (hasStream && (snapshotFallbackRemaining <= 0 || !hasSnap)) {
                targetUrl = su;
            } else {
                targetUrl = hasSnap ? sn : su;
                usingFallbackSnap = hasStream && hasSnap && !sn.equals(su);
            }

            if (!isAllowedLanCameraUrl(targetUrl)) {
                emitStatus("error", "Non-LAN camera URL blocked");
                sleepInterruptible(3000, gen);
                continue;
            }

            try {
                boolean gotFrame = fetchUrl(targetUrl, ah, rMs, gen, usingFallbackSnap);
                if (gotFrame) {
                    backoffMs = 1000;
                    if (usingFallbackSnap && snapshotFallbackRemaining > 0) {
                        snapshotFallbackRemaining--;
                    }
                } else if (active && !shutdown && gen == configGen) {
                    throw new IOException("Stream closed (0 frames)");
                }
            } catch (Exception e) {
                if (!active || shutdown || gen != configGen) continue;
                String msg = e.getMessage();
                if (msg == null || msg.trim().isEmpty()) msg = e.getClass().getSimpleName();
                if (msg.length() > 64) msg = msg.substring(0, 64);
                emitStatus("error", msg);
                if (hasStream && hasSnap && !usingFallbackSnap && !sn.equals(su)) {
                    snapshotFallbackRemaining = 5;
                    sleepInterruptible(400, gen);
                } else {
                    if (usingFallbackSnap) {
                        // Snapshot fallback also failed — bounce back to primary streamUrl on next retry!
                        snapshotFallbackRemaining = 0;
                    }
                    sleepInterruptible(backoffMs, gen);
                    backoffMs = Math.min(8000, backoffMs * 2);
                }
            } finally {
                disconnectCurrent();
            }
        }
    }

    private boolean fetchUrl(String urlStr, String auth, int rMs, int gen, boolean fallbackSnap) throws IOException {
        if (!active || shutdown || gen != configGen) return false;
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        currentConn = conn;
        conn.setInstanceFollowRedirects(false);
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setUseCaches(false);
        conn.setRequestMethod("GET");
        conn.setRequestProperty("Accept", "multipart/x-mixed-replace, image/jpeg, */*");
        if (auth != null && !auth.isEmpty()) {
            conn.setRequestProperty("Authorization", auth);
        }

        int code = conn.getResponseCode();
        if (code == 401 || code == 403) {
            throw new IOException("Auth error (HTTP " + code + ")");
        }
        if (code < 200 || code >= 300) {
            throw new IOException("HTTP " + code);
        }

        String ct = conn.getContentType();
        String ctLower = ct == null ? "" : ct.toLowerCase(Locale.US);
        BufferedInputStream bis = new BufferedInputStream(conn.getInputStream(), 16384);

        if (ctLower.contains("multipart/")) {
            String boundary = extractBoundary(ct);
            return readMjpegMultipart(bis, boundary, gen);
        }

        // Single-frame JPEG snapshot (image/jpeg or octet-stream JPEG)
        byte[] frame = trimToJpegStart(readBoundedAll(bis, MAX_FRAME_BYTES));
        if (!isValidJpeg(frame)) {
            throw new IOException("Invalid JPEG frame");
        }
        deliverFrame(frame, fallbackSnap ? "snapshot" : "snapshot");
        sleepInterruptible(rMs, gen);
        return true;
    }

    private boolean readMjpegMultipart(BufferedInputStream bis, String boundary, int gen) throws IOException {
        boolean anyFrame = false;
        byte[] boundaryBytes = (boundary != null && !boundary.isEmpty())
                ? ("--" + boundary).getBytes(StandardCharsets.ISO_8859_1)
                : null;

        while (active && !shutdown && gen == configGen) {
            int contentLength = -1;
            boolean sawHeader = false;
            for (int lineCount = 0; lineCount < 32; lineCount++) {
                String line = readHeaderLine(bis, 512);
                if (line == null) return anyFrame;
                if (line.isEmpty()) {
                    if (sawHeader) break;
                    continue;
                }
                if (line.startsWith("--")) {
                    sawHeader = false;
                    contentLength = -1;
                    continue;
                }
                sawHeader = true;
                String lower = line.toLowerCase(Locale.US);
                if (lower.startsWith("content-length:")) {
                    try {
                        contentLength = Integer.parseInt(line.substring(15).trim());
                    } catch (NumberFormatException ignored) {
                    }
                }
            }

            byte[] frame;
            if (contentLength > 0) {
                if (contentLength > MAX_FRAME_BYTES) {
                    throw new IOException("Frame too large (" + contentLength + " B)");
                }
                frame = readExact(bis, contentLength);
            } else if (boundaryBytes != null) {
                frame = readUntilBoundary(bis, boundaryBytes, MAX_FRAME_BYTES);
            } else {
                frame = readJpegByMarkers(bis, MAX_FRAME_BYTES);
            }

            if (frame == null) return anyFrame;
            frame = trimToJpegStart(frame);
            if (isValidJpeg(frame)) {
                deliverFrame(frame, "mjpeg");
                anyFrame = true;
            }
        }
        return anyFrame;
    }

    private void deliverFrame(byte[] jpegBytes, String mode) {
        long now = monoMs();
        long prev = lastFrameMonoMs;
        if (prev > 0L && now > prev) {
            float instFps = 1000f / Math.max(16L, now - prev);
            emaFps = (emaFps <= 0.01f) ? instFps : (emaFps * 0.7f + instFps * 0.3f);
            if (emaFps > 30f) emaFps = 30f;
        }
        lastFrameMonoMs = now;
        frameSeq++;
        CameraSnapshot snap = new CameraSnapshot(true, true, mode, emaFps, frameSeq, now, "");
        lastSnapshot = snap;
        if (listener != null && active && !shutdown) {
            listener.onJpegFrame(jpegBytes, snap);
        }
    }

    private void emitStatus(String mode, String error) {
        CameraSnapshot snap = new CameraSnapshot(active, false, mode, 0f, frameSeq, lastFrameMonoMs, error);
        publishSnapshot(snap);
    }

    private void publishSnapshot(CameraSnapshot snap) {
        lastSnapshot = snap;
        if (listener != null) {
            listener.onCameraStatus(snap);
        }
    }

    private void sleepInterruptible(long ms, int expectedGen) {
        long deadline = monoMs() + ms;
        synchronized (lock) {
            while (!shutdown && active && configGen == expectedGen) {
                long rem = deadline - monoMs();
                if (rem <= 0L) break;
                try { lock.wait(rem); } catch (InterruptedException ie) { break; }
            }
        }
    }

    private static long monoMs() {
        return System.nanoTime() / 1_000_000L;
    }

    static String extractBoundary(String contentType) {
        if (contentType == null) return null;
        String[] parts = contentType.split(";");
        for (String p : parts) {
            String t = p.trim();
            if (t.toLowerCase(Locale.US).startsWith("boundary=")) {
                String b = t.substring(9).trim();
                if (b.length() >= 2 && b.startsWith("\"") && b.endsWith("\"")) {
                    b = b.substring(1, b.length() - 1);
                }
                while (b.startsWith("--")) b = b.substring(2);
                return b.isEmpty() ? null : b;
            }
        }
        return null;
    }

    private static String readHeaderLine(InputStream is, int maxLen) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(64);
        int b;
        boolean sawAny = false;
        while ((b = is.read()) != -1) {
            sawAny = true;
            if (b == '\n') break;
            if (b == '\r') continue;
            if (out.size() < maxLen) out.write(b);
        }
        if (!sawAny) return null;
        return new String(out.toByteArray(), StandardCharsets.ISO_8859_1).trim();
    }

    private static byte[] readExact(InputStream is, int len) throws IOException {
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int n = is.read(buf, off, len - off);
            if (n < 0) return null;
            off += n;
        }
        return buf;
    }

    private static byte[] readBoundedAll(InputStream is, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(32768);
        byte[] tmp = new byte[8192];
        int n;
        while ((n = is.read(tmp)) != -1) {
            if (out.size() + n > maxBytes) {
                throw new IOException("Frame too large (>" + maxBytes + " B)");
            }
            out.write(tmp, 0, n);
        }
        return out.toByteArray();
    }

    private static int[] buildKmpLps(byte[] pat) {
        int[] lps = new int[pat.length];
        int len = 0;
        for (int i = 1; i < pat.length; ) {
            if (pat[i] == pat[len]) {
                lps[i++] = ++len;
            } else if (len > 0) {
                len = lps[len - 1];
            } else {
                lps[i++] = 0;
            }
        }
        return lps;
    }

    private static byte[] readUntilBoundary(BufferedInputStream bis, byte[] boundary, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(32768);
        int[] lps = buildKmpLps(boundary);
        int match = 0;
        int b;
        while ((b = bis.read()) != -1) {
            while (match > 0 && b != (boundary[match] & 0xFF)) {
                int nextMatch = lps[match - 1];
                out.write(boundary, 0, match - nextMatch);
                match = nextMatch;
            }
            if (b == (boundary[match] & 0xFF)) {
                match++;
                if (match == boundary.length) {
                    readHeaderLine(bis, 128);
                    byte[] raw = out.toByteArray();
                    int end = raw.length;
                    while (end > 0 && (raw[end - 1] == '\n' || raw[end - 1] == '\r')) end--;
                    if (end == raw.length) return raw;
                    byte[] trimmed = new byte[end];
                    System.arraycopy(raw, 0, trimmed, 0, end);
                    return trimmed;
                }
            } else {
                out.write(b);
            }
            if (out.size() > maxBytes) {
                throw new IOException("Frame too large (>" + maxBytes + " B)");
            }
        }
        return null;
    }

    private static byte[] trimToJpegStart(byte[] data) {
        if (data == null || data.length < 4) return data;
        int maxScan = Math.min(16, data.length - 2);
        for (int i = 0; i <= maxScan; i++) {
            if ((data[i] & 0xFF) == 0xFF && (data[i + 1] & 0xFF) == 0xD8) {
                if (i == 0) return data;
                byte[] sliced = new byte[data.length - i];
                System.arraycopy(data, i, sliced, 0, sliced.length);
                return sliced;
            }
        }
        return data;
    }

    private static byte[] readJpegByMarkers(BufferedInputStream bis, int maxBytes) throws IOException {
        int prev = -1;
        int b;
        while ((b = bis.read()) != -1) {
            if (prev == 0xFF && b == 0xD8) break;
            prev = b;
        }
        if (b == -1) return null;
        ByteArrayOutputStream out = new ByteArrayOutputStream(32768);
        out.write(0xFF);
        out.write(0xD8);
        prev = -1;
        while ((b = bis.read()) != -1) {
            out.write(b);
            if (out.size() > maxBytes) {
                throw new IOException("Frame too large (>" + maxBytes + " B)");
            }
            if (prev == 0xFF && b == 0xD9) {
                return out.toByteArray();
            }
            prev = b;
        }
        return null;
    }

    static boolean isValidJpeg(byte[] data) {
        return data != null && data.length >= 4
                && (data[0] & 0xFF) == 0xFF && (data[1] & 0xFF) == 0xD8;
    }
}
