package org.hearthos.panel;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;

/**
 * Unified Android 7.0 (API 24) NSD discovery coordinator for BOTH Philips Hue (_hue._tcp.)
 * and Google Cast (_googlecast._tcp.) speakers / Speaker Groups.
 *
 * Fixes Android 7.0 NsdService pitfalls:
 *   - Single shared resolve queue across both service types (eliminates FAILURE_ALREADY_ACTIVE races).
 *   - Bounded retry on FAILURE_ALREADY_ACTIVE + 10s resolve watchdog so queue never stalls.
 *   - Acquires a non-reference-counted WifiManager.MulticastLock while active (releases on stop).
 *   - Handles onServiceLost(), ignores IPv6 addresses, and tracks Cast speakers by stable ID/name
 *     so multi-room Speaker Group dynamic port changes are reconciled automatically.
 *   - Automatically restarts discovery on Wi-Fi connectivity transitions.
 */
public final class SharedNsdCoordinator {
    private static final int MAX_SPEAKERS = 16;
    private static final int MAX_HUE_BRIDGES = 8;
    private static final int MAX_QUEUE = 32;
    private static final long RESOLVE_WATCHDOG_MS = 10_000L;

    public static final class HueBridgeInfo {
        public final String ip;
        public final String name;
        public final String serviceKey;

        public HueBridgeInfo(String ip, String name, String serviceKey) {
            this.ip = ip;
            this.name = (name == null || name.trim().isEmpty()) ? ("Hue Bridge (" + ip + ")") : name.trim();
            this.serviceKey = serviceKey == null ? ip : serviceKey;
        }
    }

    public interface Listener {
        void onHueBridgesUpdated(List<HueBridgeInfo> bridges);
        void onCastSpeakersUpdated(List<CastClient.SpeakerInfo> speakers);
    }

    private static final class PendingResolve {
        final NsdServiceInfo info;
        final boolean isHue;
        int retries;
        PendingResolve(NsdServiceInfo info, boolean isHue) {
            this.info = info;
            this.isHue = isHue;
        }
    }

    private final Context context;
    private final NsdManager nsdManager;
    private final WifiManager wifiManager;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Queue<PendingResolve> resolveQueue = new ArrayDeque<>();
    private final LinkedHashMap<String, HueBridgeInfo> hueBridges = new LinkedHashMap<>();
    private final LinkedHashMap<String, CastClient.SpeakerInfo> castSpeakers = new LinkedHashMap<>();

    private WifiManager.MulticastLock multicastLock;
    private NsdManager.DiscoveryListener hueListener;
    private NsdManager.DiscoveryListener castListener;
    private Listener activeListener;
    private boolean running = false;
    private boolean resolving = false;
    private int resolveGen = 0;
    private boolean netReceiverRegistered = false;

    private final BroadcastReceiver netReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ctx, Intent intent) {
            if (!running) return;
            try {
                ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
                NetworkInfo ni = cm != null ? cm.getActiveNetworkInfo() : null;
                if (ni != null && ni.isConnected()) {
                    handler.postDelayed(new Runnable() {
                        @Override public void run() { restartDiscoverySessions(); }
                    }, 1500L);
                }
            } catch (Exception ignored) {
            }
        }
    };

    public SharedNsdCoordinator(Context context) {
        this.context = context.getApplicationContext();
        this.nsdManager = (NsdManager) this.context.getSystemService(Context.NSD_SERVICE);
        this.wifiManager = (WifiManager) this.context.getSystemService(Context.WIFI_SERVICE);
    }

    public synchronized List<CastClient.SpeakerInfo> getCastSpeakersSnapshot() {
        return new ArrayList<>(castSpeakers.values());
    }

    public synchronized List<HueBridgeInfo> getHueBridgesSnapshot() {
        return new ArrayList<>(hueBridges.values());
    }

    public synchronized void start(Listener listener) {
        if (nsdManager == null || running) return;
        this.activeListener = listener;
        this.running = true;

        try {
            if (wifiManager != null) {
                multicastLock = wifiManager.createMulticastLock("hearthos-mdns");
                multicastLock.setReferenceCounted(false);
                multicastLock.acquire();
            }
        } catch (Exception ignored) {
        }

        try {
            if (!netReceiverRegistered) {
                context.registerReceiver(netReceiver, new IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION));
                netReceiverRegistered = true;
            }
        } catch (Exception ignored) {
        }

        startDiscoverySessions();
    }

    public synchronized void stop() {
        running = false;
        handler.removeCallbacksAndMessages(null);
        stopDiscoverySessions();
        resolveQueue.clear();
        resolving = false;
        resolveGen++;

        if (netReceiverRegistered) {
            try { context.unregisterReceiver(netReceiver); } catch (Exception ignored) {}
            netReceiverRegistered = false;
        }
        if (multicastLock != null && multicastLock.isHeld()) {
            try { multicastLock.release(); } catch (Exception ignored) {}
        }
        multicastLock = null;
    }

    private synchronized void restartDiscoverySessions() {
        if (!running) return;
        stopDiscoverySessions();
        startDiscoverySessions();
    }

    private synchronized void startDiscoverySessions() {
        if (nsdManager == null || !running) return;
        if (hueListener == null) {
            hueListener = makeDiscoveryListener(true);
            try {
                nsdManager.discoverServices("_hue._tcp.", NsdManager.PROTOCOL_DNS_SD, hueListener);
            } catch (Exception ignored) {
                hueListener = null;
            }
        }
        if (castListener == null) {
            castListener = makeDiscoveryListener(false);
            try {
                nsdManager.discoverServices("_googlecast._tcp.", NsdManager.PROTOCOL_DNS_SD, castListener);
            } catch (Exception ignored) {
                castListener = null;
            }
        }
    }

    private synchronized void stopDiscoverySessions() {
        if (nsdManager != null && hueListener != null) {
            try { nsdManager.stopServiceDiscovery(hueListener); } catch (Exception ignored) {}
            hueListener = null;
        }
        if (nsdManager != null && castListener != null) {
            try { nsdManager.stopServiceDiscovery(castListener); } catch (Exception ignored) {}
            castListener = null;
        }
    }

    private NsdManager.DiscoveryListener makeDiscoveryListener(final boolean isHue) {
        return new NsdManager.DiscoveryListener() {
            @Override public void onDiscoveryStarted(String regType) {}
            @Override public void onDiscoveryStopped(String serviceType) {}
            @Override public void onStartDiscoveryFailed(String serviceType, int errorCode) {
                synchronized (SharedNsdCoordinator.this) {
                    if (isHue) hueListener = null; else castListener = null;
                }
            }
            @Override public void onStopDiscoveryFailed(String serviceType, int errorCode) {}

            @Override
            public void onServiceFound(NsdServiceInfo service) {
                enqueueResolve(new PendingResolve(service, isHue));
            }

            @Override
            public void onServiceLost(NsdServiceInfo service) {
                if (service != null && service.getServiceName() != null) {
                    if (isHue) removeLostHueService(service.getServiceName());
                    else removeLostCastService(service.getServiceName());
                }
            }
        };
    }

    private synchronized void removeLostHueService(String serviceName) {
        String keyToRemove = null;
        for (Map.Entry<String, HueBridgeInfo> e : hueBridges.entrySet()) {
            if (e.getKey().equals(serviceName) || e.getValue().serviceKey.equals(serviceName)) {
                keyToRemove = e.getKey();
                break;
            }
        }
        if (keyToRemove != null) {
            hueBridges.remove(keyToRemove);
            if (activeListener != null) {
                activeListener.onHueBridgesUpdated(new ArrayList<>(hueBridges.values()));
            }
        }
    }

    private synchronized void removeLostCastService(String serviceName) {
        String keyToRemove = null;
        for (Map.Entry<String, CastClient.SpeakerInfo> e : castSpeakers.entrySet()) {
            if (e.getKey().equals(serviceName) || e.getValue().serviceKey.equals(serviceName)) {
                keyToRemove = e.getKey();
                break;
            }
        }
        if (keyToRemove != null) {
            castSpeakers.remove(keyToRemove);
            if (activeListener != null) {
                activeListener.onCastSpeakersUpdated(new ArrayList<>(castSpeakers.values()));
            }
        }
    }

    private synchronized void enqueueResolve(PendingResolve item) {
        if (!running || resolveQueue.size() >= MAX_QUEUE) return;
        resolveQueue.add(item);
        drainQueue();
    }

    private synchronized void drainQueue() {
        if (!running || resolving || resolveQueue.isEmpty() || nsdManager == null) return;
        final PendingResolve next = resolveQueue.poll();
        resolving = true;
        final int myGen = ++resolveGen;

        // 10s watchdog so a wedged Android 7.0 NsdService resolve never freezes discovery permanently
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                synchronized (SharedNsdCoordinator.this) {
                    if (resolving && resolveGen == myGen) {
                        resolving = false;
                        drainQueue();
                    }
                }
            }
        }, RESOLVE_WATCHDOG_MS);

        try {
            nsdManager.resolveService(next.info, new NsdManager.ResolveListener() {
                @Override
                public void onResolveFailed(NsdServiceInfo s, int errorCode) {
                    synchronized (SharedNsdCoordinator.this) {
                        if (resolveGen != myGen) return;
                        resolving = false;
                        if (errorCode == NsdManager.FAILURE_ALREADY_ACTIVE && next.retries < 3 && running) {
                            next.retries++;
                            handler.postDelayed(new Runnable() {
                                @Override public void run() { enqueueResolve(next); }
                            }, 400L * next.retries);
                        } else {
                            drainQueue();
                        }
                    }
                }

                @Override
                public void onServiceResolved(NsdServiceInfo resolved) {
                    synchronized (SharedNsdCoordinator.this) {
                        if (resolveGen != myGen) return;
                        handleResolved(resolved, next.isHue);
                        resolving = false;
                        drainQueue();
                    }
                }
            });
        } catch (Exception ignored) {
            resolving = false;
            drainQueue();
        }
    }

    private void handleResolved(NsdServiceInfo resolved, boolean isHue) {
        InetAddress host = resolved.getHost();
        if (!(host instanceof Inet4Address)) return; // Reject IPv6 addresses
        String ip = host.getHostAddress();
        if (!CastClient.isLanIpv4(ip)) return;

        if (isHue) {
            String svcName = resolved.getServiceName() == null ? ip : resolved.getServiceName();
            if (!hueBridges.containsKey(ip) && hueBridges.size() >= MAX_HUE_BRIDGES) {
                String oldest = hueBridges.keySet().iterator().next();
                hueBridges.remove(oldest);
            }
            hueBridges.put(ip, new HueBridgeInfo(ip, svcName, svcName));
            if (activeListener != null) {
                activeListener.onHueBridgesUpdated(new ArrayList<>(hueBridges.values()));
            }
            return;
        }

        int port = resolved.getPort();
        if (port < 1 || port > 65535) return;

        String serviceKey = resolved.getServiceName() == null ? (ip + ":" + port) : resolved.getServiceName();
        String fn = serviceKey;
        String md = "Google Cast";
        String stableId = serviceKey;
        Map<String, byte[]> attrs = resolved.getAttributes();
        if (attrs != null) {
            if (attrs.get("fn") != null && attrs.get("fn").length > 0) {
                fn = new String(attrs.get("fn"), StandardCharsets.UTF_8).trim();
            }
            if (attrs.get("md") != null && attrs.get("md").length > 0) {
                md = new String(attrs.get("md"), StandardCharsets.UTF_8).trim();
            }
            if (attrs.get("id") != null && attrs.get("id").length > 0) {
                stableId = new String(attrs.get("id"), StandardCharsets.UTF_8).trim();
            }
        }
        if (!castSpeakers.containsKey(stableId) && castSpeakers.size() >= MAX_SPEAKERS) {
            String oldest = castSpeakers.keySet().iterator().next();
            castSpeakers.remove(oldest);
        }
        castSpeakers.put(stableId, new CastClient.SpeakerInfo(stableId, serviceKey, fn, md, ip, port));
        if (activeListener != null) {
            activeListener.onCastSpeakersUpdated(new ArrayList<>(castSpeakers.values()));
        }
    }
}
