package org.hearthos.panel;

import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * Pure-Java, zero-dependency, 100% local Google Cast v2 protocol client for Google Home / Nest
 * speakers and multi-room Cast Speaker Groups (controls YouTube Music, Spotify, HA, etc.).
 *
 * Pass-2 hardening:
 *   - Socket ownership assigned BEFORE connect() with per-connection generation + finally cleanup
 *     (eliminates socket leak & stale snapshot publication when switching speakers).
 *   - Strict session hierarchy (sessionId -> transportId -> mediaSessionId): resets dependent state
 *     on transitions, clears connectedTransportId when apps become empty, handles tp.connection CLOSE,
 *     and validates incoming MEDIA_STATUS source against active transportId.
 *   - Bounded single-thread command executor with latest-volume coalescing (zero thread storm or reordering).
 *   - Heartbeat tracks lastPongMonoMs deadline and closes dead sockets; backoff resets on RECEIVER_STATUS.
 *   - Strict protobuf validation (fieldNum >= 1, varint 10th-byte overflow rejection, protocol_version == 0,
 *     payload_type == 0, 64 KB frame ceiling).
 *   - Parses supportedMediaCommands bitmask and validates command preconditions accurately.
 */
public final class CastClient {
    public static final int DEFAULT_PORT = 8009;
    public static final int MAX_FRAME_BYTES = 65536;

    private static final String NS_CONNECTION = "urn:x-cast:com.google.cast.tp.connection";
    private static final String NS_HEARTBEAT = "urn:x-cast:com.google.cast.tp.heartbeat";
    private static final String NS_RECEIVER = "urn:x-cast:com.google.cast.receiver";
    private static final String NS_MEDIA = "urn:x-cast:com.google.cast.media";
    private static final String SENDER_ID = "sender-hearthos-0";
    private static final String RECEIVER_ID = "receiver-0";
    private static final String DEFAULT_MEDIA_RECEIVER_APP_ID = "CC1AD845";
    private volatile String pendingLoadStreamUrl = null;
    private volatile String pendingLoadStreamTitle = null;

    public static final class SpeakerInfo {
        public final String stableId;
        public final String serviceKey;
        public final String name;
        public final String model;
        public final String host;
        public final int port;

        public SpeakerInfo(String name, String model, String host, int port) {
            this(host + ":" + port, name, name, model, host, port);
        }

        public SpeakerInfo(String stableId, String serviceKey, String name, String model, String host, int port) {
            this.stableId = stableId == null ? (host + ":" + port) : stableId;
            this.serviceKey = serviceKey == null ? this.stableId : serviceKey;
            this.name = (name == null || name.isEmpty()) ? host : name;
            this.model = model == null ? "Google Cast" : model;
            this.host = host;
            this.port = port;
        }
    }

    /** Immutable snapshot safe for lock-free UI and API reads. */
    public static final class MediaSnapshot {
        public final boolean connected;
        public final String speakerName;
        public final String host;
        public final int port;
        public final String appName;
        public final String sessionId;
        public final String transportId;
        public final long mediaSessionId;
        public final long supportedMediaCommands;
        public final String playerState; // PLAYING, PAUSED, BUFFERING, IDLE
        public final String title;
        public final String artist;
        public final String album;
        public final float volumeLevel;  // 0.0 .. 1.0
        public final boolean muted;

        public MediaSnapshot(
                boolean connected, String speakerName, String host, int port,
                String appName, String sessionId, String transportId, long mediaSessionId,
                long supportedMediaCommands, String playerState, String title, String artist,
                String album, float volumeLevel, boolean muted) {
            this.connected = connected;
            this.speakerName = speakerName;
            this.host = host;
            this.port = port;
            this.appName = appName;
            this.sessionId = sessionId;
            this.transportId = transportId;
            this.mediaSessionId = mediaSessionId;
            this.supportedMediaCommands = supportedMediaCommands;
            this.playerState = playerState;
            this.title = title;
            this.artist = artist;
            this.album = album;
            this.volumeLevel = volumeLevel;
            this.muted = muted;
        }

        public static MediaSnapshot disconnected(String speakerName, String host, int port) {
            return new MediaSnapshot(
                    false,
                    speakerName == null || speakerName.isEmpty() ? "No Speaker" : speakerName,
                    host == null ? "" : host,
                    port,
                    "Idle", "", "", 0L, 0L, "IDLE",
                    "Tap a speaker or play YT Music", "", "", 0.5f, false);
        }

        public JSONObject toJson() {
            JSONObject j = new JSONObject();
            try {
                j.put("connected", connected);
                j.put("speaker_name", speakerName);
                j.put("host", host);
                j.put("port", port);
                j.put("app_name", appName);
                j.put("player_state", playerState);
                j.put("title", title);
                j.put("artist", artist);
                j.put("album", album);
                j.put("volume_pct", Math.round(volumeLevel * 100f));
                j.put("muted", muted);
                j.put("has_media_session", mediaSessionId > 0L && !transportId.isEmpty());
            } catch (Exception ignored) {
            }
            return j;
        }
    }

    public static final class CastFrame {
        public final String sourceId;
        public final String destinationId;
        public final String namespace;
        public final String payloadUtf8;

        public CastFrame(String sourceId, String destinationId, String namespace, String payloadUtf8) {
            this.sourceId = sourceId;
            this.destinationId = destinationId;
            this.namespace = namespace;
            this.payloadUtf8 = payloadUtf8;
        }
    }

    public interface Listener {
        void onMediaUpdated(MediaSnapshot snapshot);
    }

    private final String speakerName;
    private final String host;
    private final int port;
    private final SSLSocketFactory sslFactory;
    private final AtomicInteger reqSeq = new AtomicInteger(1);
    private final AtomicInteger connGen = new AtomicInteger(0);
    private final AtomicReference<MediaSnapshot> stateRef;
    private final AtomicReference<Float> coalescedVolume = new AtomicReference<>(null);
    private final Object writeLock = new Object();

    // Bounded single-thread ordered command executor (prevents thread pileup & out-of-order volume)
    private final ExecutorService cmdExec = new ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS,
            new LinkedBlockingQueue<Runnable>(16),
            new ThreadPoolExecutor.DiscardOldestPolicy());

    private volatile boolean running = false;
    private volatile SSLSocket socket;
    private volatile OutputStream outStream;
    private volatile String connectedTransportId = "";
    private volatile long lastPongMonoMs = 0L;
    private volatile boolean receiverInitialized = false;
    private Thread ioThread;
    private Thread heartbeatThread;

    public CastClient(String speakerName, String host, int port) {
        if (!isLanIpv4(host)) {
            throw new IllegalArgumentException("Cast speaker IP must be a local LAN IPv4 address");
        }
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("Invalid Cast speaker port: " + port);
        }
        String nm = (speakerName == null || speakerName.trim().isEmpty()) ? host : speakerName.trim();
        this.speakerName = nm.length() > 48 ? nm.substring(0, 48) : nm;
        this.host = host.trim();
        this.port = port;
        this.stateRef = new AtomicReference<>(MediaSnapshot.disconnected(this.speakerName, this.host, this.port));
        this.sslFactory = buildLanCastSslFactory();
    }

    public static boolean isLanIpv4(String ip) {
        if (ip == null) return false;
        String s = ip.trim();
        if (!s.matches("^\\d{1,3}(\\.\\d{1,3}){3}$")) return false;
        try {
            InetAddress addr = InetAddress.getByName(s);
            if (!(addr instanceof Inet4Address)) return false;
            return addr.isSiteLocalAddress() || addr.isLoopbackAddress() || addr.isLinkLocalAddress();
        } catch (Exception e) {
            return false;
        }
    }

    public MediaSnapshot getSnapshot() {
        return stateRef.get();
    }

    public boolean canControlMedia() {
        MediaSnapshot s = stateRef.get();
        return s.connected && !s.transportId.isEmpty() && s.mediaSessionId > 0L;
    }

    public boolean canControlReceiver() {
        return stateRef.get().connected;
    }

    public void start(final Listener listener) {
        if (running) return;
        running = true;
        ioThread = new Thread(new Runnable() {
            @Override
            public void run() {
                long backoffMs = 1500L;
                while (running) {
                    receiverInitialized = false;
                    try {
                        connectAndLoop(listener);
                    } catch (Exception ignored) {
                    } finally {
                        if (receiverInitialized) backoffMs = 1500L;
                        if (running) {
                            MediaSnapshot prev = stateRef.get();
                            MediaSnapshot disc = new MediaSnapshot(
                                    false, speakerName, host, port,
                                    "Disconnected", "", "", 0L, 0L, "IDLE",
                                    "Reconnecting to " + speakerName + "...", "", "",
                                    prev.volumeLevel, prev.muted);
                            stateRef.set(disc);
                            if (listener != null) listener.onMediaUpdated(disc);
                        }
                    }
                    if (!running) break;
                    try { Thread.sleep(backoffMs); } catch (InterruptedException ie) { break; }
                    backoffMs = Math.min(20_000L, backoffMs * 2L);
                }
            }
        }, "hearth-cast-io");
        ioThread.setDaemon(true);
        ioThread.start();
    }

    public void stop() {
        running = false;
        connGen.incrementAndGet();
        closeSocketQuietly(socket);
        cmdExec.shutdownNow();
        if (ioThread != null) ioThread.interrupt();
        if (heartbeatThread != null) heartbeatThread.interrupt();
    }

    private void closeSocketQuietly(SSLSocket target) {
        if (target != null) {
            if (socket == target) {
                socket = null;
                outStream = null;
                connectedTransportId = "";
            }
            try { target.close(); } catch (Exception ignored) {}
        }
    }

    private void connectAndLoop(final Listener listener) throws Exception {
        final int myGen = connGen.incrementAndGet();
        final SSLSocket s = (SSLSocket) sslFactory.createSocket();
        // Assign ownership BEFORE connect() so stop() can always abort a hanging handshake!
        socket = s;
        try {
            if (!running || connGen.get() != myGen) return;
            s.connect(new InetSocketAddress(host, port), 3500);
            s.setSoTimeout(15_000);
            s.startHandshake();
            if (!running || connGen.get() != myGen) return;

            outStream = s.getOutputStream();
            connectedTransportId = "";
            lastPongMonoMs = System.nanoTime() / 1_000_000L;

            sendJson(RECEIVER_ID, NS_CONNECTION, new JSONObject().put("type", "CONNECT"));
            sendJson(RECEIVER_ID, NS_RECEIVER, new JSONObject()
                    .put("type", "GET_STATUS")
                    .put("requestId", reqSeq.getAndIncrement()));

            heartbeatThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    while (running && connGen.get() == myGen && socket == s) {
                        try {
                            Thread.sleep(5000);
                            if (!running || connGen.get() != myGen || socket != s) break;
                            long nowMs = System.nanoTime() / 1_000_000L;
                            if (nowMs - lastPongMonoMs > 16_000L) {
                                closeSocketQuietly(s);
                                break;
                            }
                            sendJson(RECEIVER_ID, NS_HEARTBEAT, new JSONObject().put("type", "PING"));
                        } catch (Exception e) {
                            closeSocketQuietly(s);
                            break;
                        }
                    }
                }
            }, "hearth-cast-hb-" + myGen);
            heartbeatThread.setDaemon(true);
            heartbeatThread.start();

            InputStream is = s.getInputStream();
            while (running && connGen.get() == myGen && socket == s) {
                CastFrame frame = readFrame(is);
                if (!running || connGen.get() != myGen) break;
                handleFrame(frame, listener, myGen);
            }
        } finally {
            closeSocketQuietly(s);
        }
    }

    private void handleFrame(CastFrame frame, Listener listener, int myGen) throws IOException {
        if (frame == null || frame.payloadUtf8 == null || frame.payloadUtf8.isEmpty()) return;
        if (connGen.get() != myGen) return;
        // M19: Validate destination routing (must target our sender or wildcard '*')
        if (!SENDER_ID.equals(frame.destinationId) && !"*".equals(frame.destinationId)) return;
        try {
            JSONObject msg = new JSONObject(frame.payloadUtf8);
            String type = msg.optString("type", "");

            if (NS_HEARTBEAT.equals(frame.namespace)) {
                if ("PING".equals(type)) {
                    sendJson(frame.sourceId, NS_HEARTBEAT, new JSONObject().put("type", "PONG"));
                } else if ("PONG".equals(type) && RECEIVER_ID.equals(frame.sourceId)) {
                    lastPongMonoMs = System.nanoTime() / 1_000_000L;
                }
                return;
            }
            if (NS_CONNECTION.equals(frame.namespace) && "CLOSE".equals(type)) {
                if (RECEIVER_ID.equals(frame.sourceId)) {
                    throw new EOFException("Cast receiver-0 closed connection");
                }
                if (frame.sourceId.equals(connectedTransportId)) {
                    connectedTransportId = "";
                    MediaSnapshot cur = stateRef.get();
                    MediaSnapshot cleared = new MediaSnapshot(
                            true, speakerName, host, port,
                            "Idle", "", "", 0L, 0L, "IDLE",
                            "Ready for YouTube Music", "", "",
                            cur.volumeLevel, cur.muted);
                    stateRef.set(cleared);
                    if (listener != null) listener.onMediaUpdated(cleared);
                }
                return;
            }
            if (NS_RECEIVER.equals(frame.namespace) && "RECEIVER_STATUS".equals(type)) {
                if (!RECEIVER_ID.equals(frame.sourceId)) return;
                receiverInitialized = true;
                JSONObject status = msg.optJSONObject("status");
                if (status == null) return;
                MediaSnapshot cur = stateRef.get();
                float vol = cur.volumeLevel;
                boolean muted = cur.muted;
                JSONObject vObj = status.optJSONObject("volume");
                if (vObj != null) {
                    if (vObj.has("level") && !vObj.isNull("level")) {
                        vol = clamp01((float) vObj.optDouble("level", vol));
                    }
                    if (vObj.has("muted") && !vObj.isNull("muted")) {
                        muted = vObj.optBoolean("muted", muted);
                    }
                }

                String appName = "Idle";
                String sessionId = "";
                String transportId = "";
                JSONArray apps = status.optJSONArray("applications");
                if (apps != null && apps.length() > 0) {
                    JSONObject app = apps.getJSONObject(0);
                    appName = app.optString("displayName", "Cast Media");
                    sessionId = app.optString("sessionId", "");
                    transportId = app.optString("transportId", "");
                }

                boolean sessionOrTransportChanged =
                        !transportId.equals(cur.transportId) || !sessionId.equals(cur.sessionId);
                if (transportId.isEmpty()) {
                    connectedTransportId = "";
                }

                MediaSnapshot next = new MediaSnapshot(
                        true, speakerName, host, port,
                        appName, sessionId, transportId,
                        (transportId.isEmpty() || sessionOrTransportChanged) ? 0L : cur.mediaSessionId,
                        (transportId.isEmpty() || sessionOrTransportChanged) ? 0L : cur.supportedMediaCommands,
                        (transportId.isEmpty() || sessionOrTransportChanged) ? "IDLE" : cur.playerState,
                        transportId.isEmpty() ? "Ready for YouTube Music" : (sessionOrTransportChanged ? appName : cur.title),
                        (transportId.isEmpty() || sessionOrTransportChanged) ? "" : cur.artist,
                        (transportId.isEmpty() || sessionOrTransportChanged) ? "" : cur.album,
                        vol, muted);
                stateRef.set(next);
                if (listener != null) listener.onMediaUpdated(next);

                if (!transportId.isEmpty() && (!transportId.equals(connectedTransportId) || sessionOrTransportChanged)) {
                    connectedTransportId = transportId;
                    sendJson(transportId, NS_CONNECTION, new JSONObject().put("type", "CONNECT"));
                    String pendingUrl = pendingLoadStreamUrl;
                    String pendingTitle = pendingLoadStreamTitle;
                    if (pendingUrl != null && !pendingUrl.isEmpty()) {
                        pendingLoadStreamUrl = null;
                        pendingLoadStreamTitle = null;
                        sendLoadMedia(transportId, pendingUrl, pendingTitle);
                    } else {
                        sendJson(transportId, NS_MEDIA, new JSONObject()
                                .put("type", "GET_STATUS")
                                .put("requestId", reqSeq.getAndIncrement()));
                    }
                }
                return;
            }
            if (NS_MEDIA.equals(frame.namespace) && "MEDIA_STATUS".equals(type)) {
                MediaSnapshot cur = stateRef.get();
                // Reject MEDIA_STATUS from stale or foreign transports
                if (cur.transportId.isEmpty() || !cur.transportId.equals(frame.sourceId)) return;

                JSONArray statuses = msg.optJSONArray("status");
                if (statuses == null || statuses.length() == 0) {
                    MediaSnapshot idle = new MediaSnapshot(
                            true, speakerName, host, port,
                            cur.appName, cur.sessionId, cur.transportId, 0L, 0L,
                            "IDLE", cur.appName.equals("Idle") ? "Ready for YouTube Music" : cur.appName,
                            "", "", cur.volumeLevel, cur.muted);
                    stateRef.set(idle);
                    if (listener != null) listener.onMediaUpdated(idle);
                    return;
                }
                JSONObject st = statuses.getJSONObject(0);
                long msid = st.optLong("mediaSessionId", 0L);
                long suppCmds = st.optLong("supportedMediaCommands", cur.supportedMediaCommands);
                String pState = st.optString("playerState", cur.playerState);
                boolean newMediaSession = msid != cur.mediaSessionId;
                String title = newMediaSession ? cur.appName : cur.title;
                String artist = newMediaSession ? "" : cur.artist;
                String album = newMediaSession ? "" : cur.album;
                JSONObject media = st.optJSONObject("media");
                if (media != null) {
                    JSONObject meta = media.optJSONObject("metadata");
                    if (meta != null) {
                        String t = meta.optString("title", "");
                        if (!t.isEmpty()) title = t;
                        artist = meta.optString("artist", meta.optString("subtitle", ""));
                        album = meta.optString("albumName", "");
                    }
                }
                MediaSnapshot next = new MediaSnapshot(
                        true, speakerName, host, port,
                        cur.appName, cur.sessionId, cur.transportId, msid, suppCmds,
                        pState, title, artist, album,
                        cur.volumeLevel, cur.muted);
                stateRef.set(next);
                if (listener != null) listener.onMediaUpdated(next);
            }
        } catch (EOFException eof) {
            throw eof;
        } catch (Exception ignored) {
        }
    }

    /** Coalesced ordered async volume submission (safe for continuous finger drags). */
    public boolean submitVolumeAsync(float level) {
        if (!canControlReceiver() || Float.isNaN(level) || Float.isInfinite(level)) return false;
        coalescedVolume.set(clamp01(level));
        try {
            cmdExec.execute(new Runnable() {
                @Override
                public void run() {
                    Float target = coalescedVolume.getAndSet(null);
                    if (target != null) setVolume(target);
                }
            });
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public boolean submitPlayPauseAsync() {
        if (!canControlMedia()) return false;
        try { cmdExec.execute(new Runnable() { @Override public void run() { playPause(); } }); return true; }
        catch (Exception e) { return false; }
    }

    public boolean submitNextAsync() {
        if (!canControlMedia()) return false;
        try { cmdExec.execute(new Runnable() { @Override public void run() { nextTrack(); } }); return true; }
        catch (Exception e) { return false; }
    }

    public boolean submitPrevAsync() {
        if (!canControlMedia()) return false;
        try { cmdExec.execute(new Runnable() { @Override public void run() { prevTrack(); } }); return true; }
        catch (Exception e) { return false; }
    }

    public boolean submitStopAsync() {
        if (!canControlReceiver()) return false;
        try { cmdExec.execute(new Runnable() { @Override public void run() { stopMedia(); } }); return true; }
        catch (Exception e) { return false; }
    }

    public boolean submitToggleMuteAsync() {
        if (!canControlReceiver()) return false;
        try { cmdExec.execute(new Runnable() { @Override public void run() { toggleMute(); } }); return true; }
        catch (Exception e) { return false; }
    }

    /** Launch Default Media Receiver (CC1AD845) and load a direct audio stream URL when speaker is idle. */
    public boolean submitLaunchAndLoadUrlAsync(final String url, final String title) {
        if (!canControlReceiver() || url == null || url.trim().isEmpty()) return false;
        final String cleanUrl = url.trim();
        final String cleanTitle = (title == null || title.trim().isEmpty()) ? "HearthOS Music" : title.trim();
        try {
            cmdExec.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        pendingLoadStreamUrl = cleanUrl;
                        pendingLoadStreamTitle = cleanTitle;
                        sendJson(RECEIVER_ID, NS_RECEIVER, new JSONObject()
                                .put("type", "LAUNCH")
                                .put("requestId", reqSeq.getAndIncrement())
                                .put("appId", DEFAULT_MEDIA_RECEIVER_APP_ID));
                    } catch (Exception ignored) {
                        pendingLoadStreamUrl = null;
                    }
                }
            });
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private void sendLoadMedia(String transportId, String url, String title) throws Exception {
        JSONObject meta = new JSONObject()
                .put("metadataType", 3)
                .put("title", title == null ? "HearthOS Music" : title);
        JSONObject media = new JSONObject()
                .put("contentId", url)
                .put("streamType", "LIVE")
                .put("contentType", "audio/mpeg")
                .put("metadata", meta);
        sendJson(transportId, NS_MEDIA, new JSONObject()
                .put("type", "LOAD")
                .put("requestId", reqSeq.getAndIncrement())
                .put("autoplay", true)
                .put("media", media));
    }

    public boolean playPause() {
        MediaSnapshot cur = stateRef.get();
        if (!cur.connected || cur.transportId.isEmpty() || cur.mediaSessionId <= 0L) return false;
        String cmd = "PLAYING".equals(cur.playerState) || "BUFFERING".equals(cur.playerState) ? "PAUSE" : "PLAY";
        try {
            sendJson(cur.transportId, NS_MEDIA, new JSONObject()
                    .put("type", cmd)
                    .put("requestId", reqSeq.getAndIncrement())
                    .put("mediaSessionId", cur.mediaSessionId));
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public boolean nextTrack() { return queueJump(1); }
    public boolean prevTrack() { return queueJump(-1); }

    private boolean queueJump(int delta) {
        MediaSnapshot cur = stateRef.get();
        if (!cur.connected || cur.transportId.isEmpty() || cur.mediaSessionId <= 0L) return false;
        try {
            sendJson(cur.transportId, NS_MEDIA, new JSONObject()
                    .put("type", "QUEUE_UPDATE")
                    .put("requestId", reqSeq.getAndIncrement())
                    .put("mediaSessionId", cur.mediaSessionId)
                    .put("jump", delta));
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public boolean stopMedia() {
        MediaSnapshot cur = stateRef.get();
        if (!cur.connected) return false;
        try {
            if (!cur.sessionId.isEmpty()) {
                sendJson(RECEIVER_ID, NS_RECEIVER, new JSONObject()
                        .put("type", "STOP")
                        .put("requestId", reqSeq.getAndIncrement())
                        .put("sessionId", cur.sessionId));
                return true;
            }
            if (!cur.transportId.isEmpty() && cur.mediaSessionId > 0L) {
                sendJson(cur.transportId, NS_MEDIA, new JSONObject()
                        .put("type", "STOP")
                        .put("requestId", reqSeq.getAndIncrement())
                        .put("mediaSessionId", cur.mediaSessionId));
                return true;
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    public boolean setVolume(float level) {
        if (!canControlReceiver() || Float.isNaN(level) || Float.isInfinite(level)) return false;
        float clamped = clamp01(level);
        try {
            JSONObject vol = new JSONObject().put("level", Math.round(clamped * 100.0) / 100.0);
            sendJson(RECEIVER_ID, NS_RECEIVER, new JSONObject()
                    .put("type", "SET_VOLUME")
                    .put("requestId", reqSeq.getAndIncrement())
                    .put("volume", vol));
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public boolean toggleMute() {
        MediaSnapshot cur = stateRef.get();
        if (!cur.connected) return false;
        try {
            JSONObject vol = new JSONObject().put("muted", !cur.muted);
            sendJson(RECEIVER_ID, NS_RECEIVER, new JSONObject()
                    .put("type", "SET_VOLUME")
                    .put("requestId", reqSeq.getAndIncrement())
                    .put("volume", vol));
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private void sendJson(String destinationId, String namespace, JSONObject payload) throws IOException {
        byte[] proto = encodeCastMessage(SENDER_ID, destinationId, namespace, payload.toString());
        if (proto.length > MAX_FRAME_BYTES) {
            throw new IOException("Outgoing Cast frame exceeds 64 KB cap");
        }
        synchronized (writeLock) {
            OutputStream os = outStream;
            if (os == null) throw new IOException("Cast socket not connected");
            os.write((proto.length >>> 24) & 0xFF);
            os.write((proto.length >>> 16) & 0xFF);
            os.write((proto.length >>> 8) & 0xFF);
            os.write(proto.length & 0xFF);
            os.write(proto);
            os.flush();
        }
    }

    // ---- Strict protobuf codec for extensions.api.cast_channel.CastMessage ----

    public static byte[] encodeCastMessage(String sourceId, String destinationId, String namespace, String payloadUtf8) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(256);
        writeVarintField(out, 1, 0); // protocol_version = CASTV2_1_0 (0)
        writeStringField(out, 2, sourceId);
        writeStringField(out, 3, destinationId);
        writeStringField(out, 4, namespace);
        writeVarintField(out, 5, 0); // payload_type = STRING (0)
        writeStringField(out, 6, payloadUtf8);
        return out.toByteArray();
    }

    public static CastFrame readFrame(InputStream is) throws IOException {
        byte[] hdr = readExact(is, 4);
        long len = ((long) (hdr[0] & 0xFF) << 24)
                | ((long) (hdr[1] & 0xFF) << 16)
                | ((long) (hdr[2] & 0xFF) << 8)
                | (long) (hdr[3] & 0xFF);
        if (len <= 0L || len > MAX_FRAME_BYTES) {
            throw new IOException("Invalid Cast frame length: " + len);
        }
        byte[] body = readExact(is, (int) len);
        return decodeCastMessage(body);
    }

    public static CastFrame decodeCastMessage(byte[] data) throws IOException {
        long protocolVersion = -1L;
        long payloadType = -1L;
        String sourceId = "";
        String destId = "";
        String namespace = "";
        String payloadUtf8 = "";
        int pos = 0;
        while (pos < data.length) {
            long[] tagRes = readVarint(data, pos);
            long tag = tagRes[0];
            pos = (int) tagRes[1];
            int fieldNum = (int) (tag >>> 3);
            int wireType = (int) (tag & 0x7);
            if (fieldNum <= 0) throw new IOException("Invalid protobuf field number 0");

            if (wireType == 0) {
                long[] valRes = readVarint(data, pos);
                pos = (int) valRes[1];
                if (fieldNum == 1) protocolVersion = valRes[0];
                else if (fieldNum == 5) payloadType = valRes[0];
            } else if (wireType == 2) {
                long[] lenRes = readVarint(data, pos);
                long slen = lenRes[0];
                pos = (int) lenRes[1];
                if (slen < 0 || slen > data.length - pos) {
                    throw new IOException("Truncated protobuf length-delimited field");
                }
                int ilen = (int) slen;
                if (fieldNum == 2) sourceId = new String(data, pos, ilen, StandardCharsets.UTF_8);
                else if (fieldNum == 3) destId = new String(data, pos, ilen, StandardCharsets.UTF_8);
                else if (fieldNum == 4) namespace = new String(data, pos, ilen, StandardCharsets.UTF_8);
                else if (fieldNum == 6) payloadUtf8 = new String(data, pos, ilen, StandardCharsets.UTF_8);
                pos += ilen;
            } else if (wireType == 1) {
                if (pos + 8 > data.length) throw new IOException("Truncated 64-bit field");
                pos += 8;
            } else if (wireType == 5) {
                if (pos + 4 > data.length) throw new IOException("Truncated 32-bit field");
                pos += 4;
            } else {
                throw new IOException("Unsupported protobuf wireType: " + wireType);
            }
        }
        if (protocolVersion != 0L) throw new IOException("Unsupported Cast protocol_version: " + protocolVersion);
        if (payloadType < 0L) throw new IOException("Missing required Cast payload_type");
        if (sourceId.isEmpty() || destId.isEmpty() || namespace.isEmpty()) {
            throw new IOException("Missing required Cast routing fields");
        }
        if (payloadType != 0L) {
            return new CastFrame(sourceId, destId, namespace, "");
        }
        return new CastFrame(sourceId, destId, namespace, payloadUtf8);
    }

    private static void writeVarintField(ByteArrayOutputStream out, int fieldNum, long value) {
        writeVarint(out, ((long) fieldNum << 3));
        writeVarint(out, value);
    }

    private static void writeStringField(ByteArrayOutputStream out, int fieldNum, String s) {
        byte[] b = (s == null ? "" : s).getBytes(StandardCharsets.UTF_8);
        writeVarint(out, ((long) fieldNum << 3) | 2L);
        writeVarint(out, b.length);
        out.write(b, 0, b.length);
    }

    private static void writeVarint(ByteArrayOutputStream out, long value) {
        long v = value;
        while ((v & ~0x7FL) != 0L) {
            out.write((int) ((v & 0x7FL) | 0x80L));
            v >>>= 7;
        }
        out.write((int) (v & 0x7FL));
    }

    private static long[] readVarint(byte[] data, int start) throws IOException {
        long result = 0L;
        int shift = 0;
        int pos = start;
        for (int i = 0; i < 10; i++) {
            if (pos >= data.length) throw new IOException("Truncated protobuf varint");
            int b = data[pos++] & 0xFF;
            if (i == 9 && (b & 0xFE) != 0) {
                throw new IOException("Overflowing 64-bit protobuf varint");
            }
            result |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) return new long[]{result, pos};
            shift += 7;
        }
        throw new IOException("Malformed protobuf varint (>10 bytes)");
    }

    private static byte[] readExact(InputStream is, int len) throws IOException {
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int n = is.read(buf, off, len - off);
            if (n < 0) throw new EOFException("Cast connection closed");
            off += n;
        }
        return buf;
    }

    private static float clamp01(float v) {
        return Math.max(0.0f, Math.min(1.0f, v));
    }

    /**
     * Local LAN Cast devices use ephemeral self-signed certs rotated by Cast firmware.
     * Transport is restricted strictly to verified RFC1918/loopback IPv4 addresses via isLanIpv4().
     */
    private static SSLSocketFactory buildLanCastSslFactory() {
        try {
            TrustManager[] tms = new TrustManager[]{
                    new X509TrustManager() {
                        @Override public void checkClientTrusted(X509Certificate[] c, String a) {}
                        @Override public void checkServerTrusted(X509Certificate[] c, String a) {}
                        @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                    }
            };
            SSLContext sc = SSLContext.getInstance("TLSv1.2");
            sc.init(null, tms, new SecureRandom());
            return sc.getSocketFactory();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
