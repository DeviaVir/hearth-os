package org.hearthos.panel;

import org.json.JSONObject;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Zero-hub local-LAN peer-to-peer hydronic heating zone sync client (UDP multicast/broadcast + MQTT/API ingest).
 *
 * Design guarantees:
 *   - Pure Java (zero Android imports) so multi-room peer sync & HMAC verification run directly on JVM.
 *   - Strictly local subnet only (TTL=1, accepts packets only from RFC1918 / loopback / link-local addresses).
 *   - Zero sockets or threads allocated when heatingSyncGroup is empty (standalone / Bedroom units pay 0 cost).
 *   - Strict 60-second peer staleness TTL; self-packets ignored by deviceId.
 *   - Optional shared HMAC-SHA256 sync key (empty by default for plug-and-play LAN sync; if set, rejects
 *     unauthenticated or tampered peer packets).
 */
public final class ZoneSyncClient {
    public static final String MULTICAST_ADDR = "239.255.80.22";
    public static final int DEFAULT_PORT = 8022;
    public static final long PEER_TTL_MS = 60_000L;
    private static final int MAX_PACKET_BYTES = 1024;

    public static final class PeerState {
        public final String deviceId;
        public final String roomName;
        public final String syncGroup;
        public final boolean primaryDemand;
        public final boolean relayOn;
        public final double tempC;
        public final double targetC;
        public final long lastSeenMonoMs;

        public PeerState(
                String deviceId, String roomName, String syncGroup,
                boolean primaryDemand, boolean relayOn, double tempC, double targetC, long lastSeenMonoMs) {
            this.deviceId = deviceId;
            this.roomName = roomName;
            this.syncGroup = syncGroup;
            this.primaryDemand = primaryDemand;
            this.relayOn = relayOn;
            this.tempC = tempC;
            this.targetC = targetC;
            this.lastSeenMonoMs = lastSeenMonoMs;
        }
    }

    public static final class SyncSummary {
        public final boolean peerPrimaryDemand;
        public final List<PeerState> peers;

        public SyncSummary(boolean peerPrimaryDemand, List<PeerState> peers) {
            this.peerPrimaryDemand = peerPrimaryDemand;
            this.peers = Collections.unmodifiableList(peers);
        }
    }

    public interface Listener {
        void onPeerDemandChanged(SyncSummary summary);
    }

    private final String selfDeviceId;
    private final int port;
    private final Listener listener;
    private final ConcurrentHashMap<String, PeerState> peers = new ConcurrentHashMap<>();

    private volatile String syncGroup = "";
    private volatile String syncKey = "";
    private volatile boolean running = false;
    private volatile DatagramSocket socket = null;
    private volatile Thread rxThread = null;
    private volatile boolean lastPeerPrimary = false;
    private volatile boolean lastSentPrimary = false;
    private volatile boolean lastSentRelay = false;
    private volatile long lastBroadcastMonoMs = 0L;

    public ZoneSyncClient(String selfDeviceId, Listener listener) {
        this(selfDeviceId, DEFAULT_PORT, listener);
    }

    public ZoneSyncClient(String selfDeviceId, int port, Listener listener) {
        this.selfDeviceId = selfDeviceId == null ? "" : selfDeviceId.trim();
        this.port = port;
        this.listener = listener;
    }

    public int getBoundPort() {
        DatagramSocket s = socket;
        return s != null ? s.getLocalPort() : port;
    }

    public synchronized void configure(String group, String key) {
        String g = normalizeGroup(group);
        String k = key == null ? "" : key.trim();
        boolean groupChanged = !g.equals(this.syncGroup);
        boolean keyChanged = !k.equals(this.syncKey);
        this.syncGroup = g;
        this.syncKey = k;

        if (g.isEmpty()) {
            stopInternal();
            peers.clear();
            notifyIfChanged(true);
            return;
        }
        if (groupChanged || keyChanged) {
            peers.clear();
            lastBroadcastMonoMs = 0L;
        }
        if (!running) {
            startInternal();
        }
        notifyIfChanged(groupChanged);
    }

    public synchronized void shutdown() {
        stopInternal();
        peers.clear();
    }

    private void startInternal() {
        if (running) return;
        try {
            MulticastSocket ms = new MulticastSocket(null);
            ms.setReuseAddress(true);
            ms.bind(new InetSocketAddress(port));
            try { ms.setBroadcast(true); } catch (Exception ignored) {}
            try { ms.setTimeToLive(1); } catch (Exception ignored) {}
            try { ms.joinGroup(InetAddress.getByName(MULTICAST_ADDR)); } catch (Exception ignored) {}
            ms.setSoTimeout(1000);
            socket = ms;
            running = true;
            rxThread = new Thread(new Runnable() {
                @Override public void run() { receiveLoop(ms); }
            }, "hearth-zone-sync");
            rxThread.setDaemon(true);
            rxThread.start();
        } catch (Exception ignored) {
            // Fallback: socket unavailable (still works via MQTT / POST /api/sync ingest)
        }
    }

    private void stopInternal() {
        running = false;
        DatagramSocket s = socket;
        socket = null;
        if (s != null) {
            try { s.close(); } catch (Exception ignored) {}
        }
        Thread t = rxThread;
        rxThread = null;
        if (t != null) t.interrupt();
    }

    private void receiveLoop(DatagramSocket s) {
        byte[] buf = new byte[MAX_PACKET_BYTES];
        while (running && socket == s) {
            try {
                DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                s.receive(pkt);
                InetAddress srcAddr = pkt.getAddress();
                if (srcAddr == null || !(srcAddr.isSiteLocalAddress()
                        || srcAddr.isLoopbackAddress() || srcAddr.isLinkLocalAddress())) {
                    continue;
                }
                int len = pkt.getLength();
                if (len <= 2 || len > MAX_PACKET_BYTES) continue;
                String jsonStr = new String(pkt.getData(), pkt.getOffset(), len, StandardCharsets.UTF_8);
                ingestPacketJson(jsonStr);
            } catch (java.net.SocketTimeoutException ste) {
                // Periodic TTL sweep
                notifyIfChanged(false);
            } catch (Exception ignored) {
                if (!running) break;
                try { Thread.sleep(100); } catch (InterruptedException ie) { break; }
            }
        }
    }

    /** Ingest a peer state packet from UDP, MQTT, or LAN API. Returns true if accepted. */
    public boolean ingestPacketJson(String jsonStr) {
        String myGroup = this.syncGroup;
        if (myGroup.isEmpty() || jsonStr == null || jsonStr.length() > MAX_PACKET_BYTES) return false;
        try {
            JSONObject j = new JSONObject(jsonStr);
            String id = j.optString("id", "").trim();
            String grp = normalizeGroup(j.optString("group", ""));
            if (id.isEmpty() || id.length() > 64 || id.equals(selfDeviceId)) return false;
            if (!myGroup.equalsIgnoreCase(grp)) return false;

            String k = this.syncKey;
            if (!k.isEmpty()) {
                String sig = j.optString("sig", "");
                String expected = computeSig(k, id, grp, j.optBoolean("primary", false), j.optBoolean("relay", false));
                if (!constantTimeEquals(expected, sig)) return false;
            }

            String room = j.optString("room", id).trim();
            if (room.isEmpty()) room = id;
            if (room.length() > 36) room = room.substring(0, 36);
            boolean primary = j.optBoolean("primary", false);
            boolean relay = j.optBoolean("relay", false);
            double temp = j.optDouble("temp_c", Double.NaN);
            double target = j.optDouble("target_c", Double.NaN);
            if (!Double.isFinite(temp) || temp < -40.0 || temp > 85.0) temp = Double.NaN;
            if (!Double.isFinite(target) || target < 4.0 || target > 35.0) target = Double.NaN;

            if (peers.size() >= 32 && !peers.containsKey(id)) return false;
            peers.put(id, new PeerState(id, room, grp, primary, relay, temp, target, monoMs()));
            notifyIfChanged(false);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    /** Build signed/unsigned JSON payload for broadcasting over UDP or MQTT. */
    public String buildPacketJson(String roomName, boolean primaryDemand, boolean relayOn, Double tempC, double targetC) {
        String g = this.syncGroup;
        if (g.isEmpty()) return null;
        try {
            JSONObject j = new JSONObject();
            j.put("v", 1);
            j.put("id", selfDeviceId);
            j.put("room", roomName == null ? "" : roomName);
            j.put("group", g);
            j.put("primary", primaryDemand);
            j.put("relay", relayOn);
            if (tempC != null && Double.isFinite(tempC)) {
                j.put("temp_c", Math.round(tempC * 10.0) / 10.0);
            }
            if (Double.isFinite(targetC)) {
                j.put("target_c", Math.round(targetC * 10.0) / 10.0);
            }
            String k = this.syncKey;
            if (!k.isEmpty()) {
                j.put("sig", computeSig(k, selfDeviceId, g, primaryDemand, relayOn));
            }
            return j.toString();
        } catch (Exception e) {
            return null;
        }
    }

    /** Broadcast local state immediately on transition, or every 15 s heartbeat while in a sync group. */
    public boolean publishLocalStateIfDue(
            String roomName, boolean primaryDemand, boolean relayOn, Double tempC, double targetC) {
        return publishLocalStateToTargets(roomName, primaryDemand, relayOn, tempC, targetC, null, -1, false);
    }

    /** Public helper allowing deterministic loopback unicast tests on ephemeral ports. */
    public boolean publishLocalStateToTargets(
            String roomName, boolean primaryDemand, boolean relayOn, Double tempC, double targetC,
            InetAddress explicitTarget, int explicitPort, boolean force) {
        String g = this.syncGroup;
        DatagramSocket s = this.socket;
        if (g.isEmpty() || s == null || s.isClosed()) return false;
        long now = monoMs();
        boolean changed = (primaryDemand != lastSentPrimary) || (relayOn != lastSentRelay);
        if (!force && !changed && (now - lastBroadcastMonoMs) < 15_000L) return false;

        String payload = buildPacketJson(roomName, primaryDemand, relayOn, tempC, targetC);
        if (payload == null) return false;
        byte[] data = payload.getBytes(StandardCharsets.UTF_8);
        boolean sent = false;
        try {
            if (explicitTarget != null && explicitPort > 0) {
                s.send(new DatagramPacket(data, data.length, explicitTarget, explicitPort));
                sent = true;
            } else {
                try {
                    s.send(new DatagramPacket(data, data.length, InetAddress.getByName(MULTICAST_ADDR), port));
                    sent = true;
                } catch (Exception ignored) {}
                try {
                    s.send(new DatagramPacket(data, data.length, InetAddress.getByName("255.255.255.255"), port));
                    sent = true;
                } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {
        }
        if (sent) {
            lastSentPrimary = primaryDemand;
            lastSentRelay = relayOn;
            lastBroadcastMonoMs = now;
        }
        return sent;
    }

    public SyncSummary getSummary() {
        long now = monoMs();
        boolean anyPrimary = false;
        List<PeerState> active = new ArrayList<>();
        Iterator<Map.Entry<String, PeerState>> it = peers.entrySet().iterator();
        while (it.hasNext()) {
            PeerState p = it.next().getValue();
            if ((now - p.lastSeenMonoMs) > PEER_TTL_MS) {
                it.remove();
            } else {
                active.add(p);
                if (p.primaryDemand) anyPrimary = true;
            }
        }
        Collections.sort(active, new Comparator<PeerState>() {
            @Override
            public int compare(PeerState a, PeerState b) {
                return a.roomName.compareToIgnoreCase(b.roomName);
            }
        });
        return new SyncSummary(anyPrimary, active);
    }

    private void notifyIfChanged(boolean force) {
        SyncSummary sum = getSummary();
        if (force || sum.peerPrimaryDemand != lastPeerPrimary) {
            lastPeerPrimary = sum.peerPrimaryDemand;
            if (listener != null) {
                listener.onPeerDemandChanged(sum);
            }
        }
    }

    public static String normalizeGroup(String raw) {
        if (raw == null) return "";
        String t = raw.trim();
        if (t.length() > 32) t = t.substring(0, 32);
        return t;
    }

    private static String computeSig(String key, String id, String group, boolean primary, boolean relay) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String msg = "v1|" + id + "|" + group.toLowerCase(Locale.US) + "|" + (primary ? "1" : "0") + "|" + (relay ? "1" : "0");
        byte[] digest = mac.doFinal(msg.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder(16);
        for (int i = 0; i < 8; i++) sb.append(String.format(Locale.US, "%02x", digest[i] & 0xFF));
        return sb.toString();
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null || a.length() != b.length()) return false;
        int diff = 0;
        for (int i = 0; i < a.length(); i++) diff |= a.charAt(i) ^ b.charAt(i);
        return diff == 0;
    }

    private static long monoMs() {
        return System.nanoTime() / 1_000_000L;
    }
}
