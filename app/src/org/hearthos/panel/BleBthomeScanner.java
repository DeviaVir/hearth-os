package org.hearthos.panel;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanRecord;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.os.SystemClock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Hardened passive BLE scanner for Shelly BLU H&T (BTHome v2, Service Data UUID 0xFCD2)
 * on Android 7.0 (API 24, MT6580).
 *
 * Pass-2 hardening:
 *   - Immutable DiscoveredSensor snapshots (zero ARMv7 torn double reads across threads!).
 *   - Binding generation counter: every reading carries the generation at receipt so a queued
 *     callback from a just-unbound sensor is rejected on the controller executor.
 *   - Uses ScanResult.getTimestampNanos() (API 24 elapsed-realtime observation time) rather than
 *     callback delivery time, rejecting stale/replayed/out-of-order advertisements.
 *   - Explicit MAC binding required to drive thermostat (never auto-accepts neighbour sensors).
 *   - Capped 32-entry LRU discovery cache, 8-minute MT6580 scan refresh, and Bluetooth STATE_ON recovery.
 */
public final class BleBthomeScanner {
    public static final ParcelUuid BTHOME_SERVICE_UUID =
            ParcelUuid.fromString("0000fcd2-0000-1000-8000-00805f9b34fb");
    private static final long MT6580_SCAN_REFRESH_MS = 8 * 60 * 1000L;
    private static final int MAX_DISCOVERED_CACHE = 32;

    /** Immutable sensor observation safe for lock-free UI & controller sharing. */
    public static final class DiscoveredSensor {
        public final String mac;
        public final String name;
        public final double temperatureC;
        public final double humidityPct;
        public final int batteryPct;
        public final int buttonEvent;
        public final int lastPacketId;
        public final int rssi;
        public final long lastSeenMonoSec;

        public DiscoveredSensor(
                String mac, String name, double temperatureC, double humidityPct,
                int batteryPct, int buttonEvent, int lastPacketId, int rssi, long lastSeenMonoSec) {
            this.mac = mac;
            this.name = name;
            this.temperatureC = temperatureC;
            this.humidityPct = humidityPct;
            this.batteryPct = batteryPct;
            this.buttonEvent = buttonEvent;
            this.lastPacketId = lastPacketId;
            this.rssi = rssi;
            this.lastSeenMonoSec = lastSeenMonoSec;
        }
    }

    public interface Listener {
        void onBluHtReading(DiscoveredSensor sensor, boolean isBoundSensor, int bindingGeneration);
    }

    private final Context context;
    private final Listener listener;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final LinkedHashMap<String, DiscoveredSensor> discovered = new LinkedHashMap<>();
    private final AtomicInteger bindingGen = new AtomicInteger(1);

    private BluetoothAdapter btAdapter;
    private BluetoothLeScanner leScanner;
    private volatile String boundMac = "";
    private volatile boolean running = false;
    private volatile String lastScanError = "";
    private int scanFailBackoffMs = 2000;
    private boolean receiverRegistered = false;

    private final BroadcastReceiver btStateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context ctx, Intent intent) {
            if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(intent.getAction())) {
                int state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
                if (state == BluetoothAdapter.STATE_ON && running) {
                    lastScanError = "";
                    restartScanNow();
                } else if (state == BluetoothAdapter.STATE_OFF) {
                    lastScanError = "Bluetooth adapter OFF";
                }
            }
        }
    };

    private final Runnable refreshRunnable = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            restartScanNow();
            handler.postDelayed(this, MT6580_SCAN_REFRESH_MS);
        }
    };

    public BleBthomeScanner(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
        BluetoothManager mgr = (BluetoothManager) this.context.getSystemService(Context.BLUETOOTH_SERVICE);
        if (mgr != null) {
            this.btAdapter = mgr.getAdapter();
        }
    }

    public int setBoundMac(String mac) {
        this.boundMac = mac == null ? "" : mac.trim().toUpperCase(Locale.US);
        return bindingGen.incrementAndGet();
    }

    public String getBoundMac() {
        return boundMac;
    }

    public int getBindingGeneration() {
        return bindingGen.get();
    }

    public String getLastScanError() {
        return lastScanError;
    }

    public synchronized List<DiscoveredSensor> getDiscoveredSensors() {
        return new ArrayList<>(discovered.values());
    }

    public synchronized void start() {
        if (running) return;
        running = true;
        try {
            if (!receiverRegistered) {
                context.registerReceiver(btStateReceiver, new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED));
                receiverRegistered = true;
            }
        } catch (Exception ignored) {
        }
        restartScanNow();
        handler.postDelayed(refreshRunnable, MT6580_SCAN_REFRESH_MS);
    }

    public synchronized void stop() {
        running = false;
        handler.removeCallbacksAndMessages(null);
        if (receiverRegistered) {
            try { context.unregisterReceiver(btStateReceiver); } catch (Exception ignored) {}
            receiverRegistered = false;
        }
        stopScannerQuietly();
    }

    private void stopScannerQuietly() {
        if (leScanner != null) {
            try { leScanner.stopScan(scanCallback); } catch (Exception ignored) {}
        }
    }

    private void restartScanNow() {
        if (!running) return;
        if (btAdapter == null) {
            lastScanError = "Bluetooth hardware unavailable";
            return;
        }
        if (!btAdapter.isEnabled()) {
            lastScanError = "Bluetooth OFF — waiting for adapter";
            return;
        }
        stopScannerQuietly();
        leScanner = btAdapter.getBluetoothLeScanner();
        if (leScanner == null) {
            lastScanError = "BLE scanner unavailable";
            return;
        }
        try {
            ScanFilter filter = new ScanFilter.Builder()
                    .setServiceData(BTHOME_SERVICE_UUID, new byte[0], new byte[0])
                    .build();
            ScanSettings settings = new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .build();
            leScanner.startScan(Collections.singletonList(filter), settings, scanCallback);
            lastScanError = "";
            scanFailBackoffMs = 2000;
        } catch (SecurityException se) {
            lastScanError = "Missing Location permission for BLE scan";
        } catch (Exception e) {
            lastScanError = "BLE startScan failed: " + e.getMessage();
        }
    }

    private final ScanCallback scanCallback = new ScanCallback() {
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            if (!running || result == null || result.getDevice() == null) return;
            ScanRecord rec = result.getScanRecord();
            if (rec == null) return;
            byte[] serviceData = rec.getServiceData(BTHOME_SERVICE_UUID);
            if (serviceData == null || serviceData.length < 3) return;

            HardwareHal.BTHomeReading parsed = HardwareHal.parseBTHomeV2(serviceData);
            if (parsed == null || parsed.temperatureC == null) return;
            if (!HearthConfig.isFiniteInRange(parsed.temperatureC, -40.0, 85.0)) return;

            String mac = result.getDevice().getAddress().toUpperCase(Locale.US);
            String name = rec.getDeviceName();
            if (name == null || name.isEmpty()) name = result.getDevice().getName();
            if (name == null || name.isEmpty()) name = "Shelly BLU H&T";

            // API 24 hardware observation timestamp in elapsed-realtime seconds
            long nowMonoSec = SystemClock.elapsedRealtime() / 1000L;
            long obsMonoSec = result.getTimestampNanos() > 0L
                    ? (result.getTimestampNanos() / 1_000_000_000L)
                    : nowMonoSec;
            if (obsMonoSec > nowMonoSec + 5L) obsMonoSec = nowMonoSec;

            DiscoveredSensor next;
            synchronized (BleBthomeScanner.this) {
                DiscoveredSensor prev = discovered.get(mac);
                if (prev != null) {
                    if (obsMonoSec < prev.lastSeenMonoSec) return; // Reject out-of-order stale batch
                    if (parsed.packetId != null && parsed.packetId == prev.lastPacketId
                            && (obsMonoSec - prev.lastSeenMonoSec) < 30L) {
                        return; // Deduplicate identical burst packets
                    }
                }
                if (prev == null && discovered.size() >= MAX_DISCOVERED_CACHE) {
                    String oldest = discovered.keySet().iterator().next();
                    discovered.remove(oldest);
                }
                double hum = parsed.humidityPct != null ? parsed.humidityPct : (prev != null ? prev.humidityPct : 0.0);
                int batt = parsed.batteryPct != null ? parsed.batteryPct : (prev != null ? prev.batteryPct : 100);
                int btn = parsed.buttonEvent != null ? parsed.buttonEvent : 0;
                int pid = parsed.packetId != null ? parsed.packetId : (prev != null ? prev.lastPacketId : -1);
                next = new DiscoveredSensor(mac, name, parsed.temperatureC, hum, batt, btn, pid, result.getRssi(), obsMonoSec);
                discovered.put(mac, next);
            }

            if (listener != null) {
                int gen = bindingGen.get();
                String targetMac = boundMac;
                boolean isBound = !targetMac.isEmpty() && targetMac.equalsIgnoreCase(mac);
                listener.onBluHtReading(next, isBound, gen);
            }
        }

        @Override
        public void onScanFailed(int errorCode) {
            lastScanError = "BLE scan error " + errorCode;
            if (!running) return;
            final int delay = scanFailBackoffMs;
            scanFailBackoffMs = Math.min(60_000, scanFailBackoffMs * 2);
            handler.postDelayed(new Runnable() {
                @Override public void run() { restartScanNow(); }
            }, delay);
        }
    };
}
