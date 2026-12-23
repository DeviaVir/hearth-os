package org.hearthos.panel;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Binder;
import android.os.Build;
import android.os.Debug;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.TextView;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.FileInputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Authoritative foreground supervisor service owning ALL heating control, HAL, BLE, NSD,
 * Philips Hue v2, Google Cast v2, MQTT, LAN API, and Signed OTA lifecycles.
 *
 * Pass-3 safety guarantees:
 *   - Never writes relay pin when configCorrupt && !polarityKnown (C1: prevents energizing inverted valve!).
 *   - Every tick path (periodic, BLE, UI, MQTT, API) routes through runControlTickGuarded() with
 *     Throwable catch, emergency safe OFF, and atomic HardwareHal.setRelay0Atomic() confirmation (H3/H10).
 *   - onDestroy() stops producers, drains controlExec, and writes verified safe OFF (H2).
 *   - Overtemperature persistence retries until saveAtomic() succeeds and acknowledges generation (H1).
 *   - Dedicated single-thread mqttPubExec (zero DiscardOldestPolicy publishBusy wedge M13/M6).
 *   - Deletes stale boot_healthy on startup and reports monotonic tick_age_sec in /api/health (C3).
 *   - Safe OFF before PackageInstaller.commit() + ACTION_OTA_INSTALL_RESULT confirmation flow (H19).
 *   - Monotonic UiSnapshot sequence + defensive unmodifiable list copies (M5).
 */
public final class ThermostatService extends Service implements SensorEventListener {
    private static final int NOTIF_ID = 1001;
    private static final long OTA_SAFE_OFF_WINDOW_MS = 180_000L;
    private static volatile ThermostatService activeInstance;

    public interface UiListener {
        void onSnapshot(UiSnapshot snapshot);
        void onCameraFrame(Bitmap frame, CameraStreamClient.CameraSnapshot camSnap);
    }

    /** Immutable snapshot safe to hand directly to PanelView on the Android UI thread. */
    public static final class UiSnapshot {
        public final long seq;
        public final String roomName;
        public final String mode;
        public final String preset;
        public final ThermostatEngine.Decision decision;
        public final double sht3xRawC;
        public final double sht3xCompC;
        public final double humidityPct;
        public final float ambientLux;
        public final double cpuTempC;
        public final boolean nightSleep;
        public final boolean actuatorFault;
        public final boolean configCorrupt;
        public final String localIp;
        public final String apiTokenFull;
        public final String otaStatus;
        public final boolean otaUpdateReady;
        public final String discoveredHueIp;
        public final List<SharedNsdCoordinator.HueBridgeInfo> discoveredHueBridges;
        public final boolean huePaired;
        public final String huePrimaryGroupId;
        public final String huePairStatus;
        public final String boundBleMac;
        public final String bleLastError;
        public final List<HueBridgeClient.GroupState> hueGroups;
        public final List<HueBridgeClient.LightState> hueLights;
        public final List<HueBridgeClient.SceneState> hueScenes;
        public final List<HueBridgeClient.MotionSensorState> hueMotionSensors;
        public final String hueMotionSensorId;
        public final List<BleBthomeScanner.DiscoveredSensor> bleSensors;
        public final CastClient.MediaSnapshot mediaSnap;
        public final List<CastClient.SpeakerInfo> castSpeakers;
        public final String castPresets;
        public final String musicActionStatus;
        public final boolean nightHoursEnabled;
        public final String nightStart;
        public final String nightEnd;
        public final boolean inNightHours;
        public final String workStart;
        public final String workEnd;
        public final double workTargetC;
        public final double fallbackTargetC;
        public final boolean weekendWorkEnabled;
        public final double ecoTargetC;
        public final double awayTargetC;
        public final double configuredTargetC;
        public final double learnedHeatRateCPerHr;
        public final boolean earlyStartEnabled;
        public final boolean openWindowEnabled;
        public final boolean proximityWakeEnabled;
        public final boolean proximitySensorPresent;
        public final boolean otaAutoCheck;
        public final boolean otaAutoInstall;
        public final boolean otaSilentCapable;
        public final int otaCheckHour;
        public final boolean adbWifiEnabled;
        public final int adbWifiRemainingSec;
        public final int memTotalMb;
        public final int memAvailableMb;
        public final int appPssMb;
        public final boolean maintenanceSafeOff;
        public final String mediaTabMode;
        public final String cameraName;
        public final int cameraCount;
        public final boolean cameraConfigured;
        public final String cameraCropMode;
        public final CameraStreamClient.CameraSnapshot cameraSnap;
        public final boolean cameraRingActive;
        public final long cameraRingSeq;

        public UiSnapshot(
                long seq, String roomName, String mode, String preset, ThermostatEngine.Decision decision,
                double sht3xRawC, double sht3xCompC, double humidityPct, float ambientLux,
                double cpuTempC, boolean nightSleep, boolean actuatorFault, boolean configCorrupt,
                String localIp, String apiTokenFull, String otaStatus, boolean otaUpdateReady,
                String discoveredHueIp, List<SharedNsdCoordinator.HueBridgeInfo> discoveredHueBridges,
                boolean huePaired, String huePrimaryGroupId, String huePairStatus,
                String boundBleMac, String bleLastError,
                List<HueBridgeClient.GroupState> hueGroups,
                List<HueBridgeClient.LightState> hueLights,
                List<HueBridgeClient.SceneState> hueScenes,
                List<HueBridgeClient.MotionSensorState> hueMotionSensors,
                String hueMotionSensorId,
                List<BleBthomeScanner.DiscoveredSensor> bleSensors,
                CastClient.MediaSnapshot mediaSnap,
                List<CastClient.SpeakerInfo> castSpeakers,
                String castPresets, String musicActionStatus,
                boolean nightHoursEnabled, String nightStart, String nightEnd, boolean inNightHours,
                String workStart, String workEnd, double workTargetC, double fallbackTargetC,
                boolean weekendWorkEnabled, double ecoTargetC, double awayTargetC, double configuredTargetC,
                double learnedHeatRateCPerHr, boolean earlyStartEnabled, boolean openWindowEnabled,
                boolean proximityWakeEnabled, boolean proximitySensorPresent,
                boolean otaAutoCheck, boolean otaAutoInstall, boolean otaSilentCapable, int otaCheckHour,
                boolean adbWifiEnabled, int adbWifiRemainingSec,
                int memTotalMb, int memAvailableMb, int appPssMb, boolean maintenanceSafeOff,
                String mediaTabMode, String cameraName, int cameraCount, boolean cameraConfigured, String cameraCropMode,
                CameraStreamClient.CameraSnapshot cameraSnap, boolean cameraRingActive, long cameraRingSeq) {
            this.seq = seq;
            this.roomName = roomName;
            this.mode = mode;
            this.preset = preset;
            this.decision = decision;
            this.sht3xRawC = sht3xRawC;
            this.sht3xCompC = sht3xCompC;
            this.humidityPct = humidityPct;
            this.ambientLux = ambientLux;
            this.cpuTempC = cpuTempC;
            this.nightSleep = nightSleep;
            this.actuatorFault = actuatorFault;
            this.configCorrupt = configCorrupt;
            this.localIp = localIp;
            this.apiTokenFull = apiTokenFull;
            this.otaStatus = otaStatus;
            this.otaUpdateReady = otaUpdateReady;
            this.discoveredHueIp = discoveredHueIp;
            this.discoveredHueBridges = Collections.unmodifiableList(new ArrayList<>(discoveredHueBridges));
            this.huePaired = huePaired;
            this.huePrimaryGroupId = huePrimaryGroupId;
            this.huePairStatus = huePairStatus;
            this.boundBleMac = boundBleMac;
            this.bleLastError = bleLastError;
            this.hueGroups = Collections.unmodifiableList(new ArrayList<>(hueGroups));
            this.hueLights = Collections.unmodifiableList(new ArrayList<>(hueLights));
            this.hueScenes = Collections.unmodifiableList(new ArrayList<>(hueScenes));
            this.hueMotionSensors = Collections.unmodifiableList(new ArrayList<>(hueMotionSensors));
            this.hueMotionSensorId = hueMotionSensorId == null ? "" : hueMotionSensorId;
            this.bleSensors = Collections.unmodifiableList(new ArrayList<>(bleSensors));
            this.mediaSnap = mediaSnap;
            this.castSpeakers = Collections.unmodifiableList(new ArrayList<>(castSpeakers));
            this.castPresets = castPresets;
            this.musicActionStatus = musicActionStatus == null ? "" : musicActionStatus;
            this.nightHoursEnabled = nightHoursEnabled;
            this.nightStart = nightStart;
            this.nightEnd = nightEnd;
            this.inNightHours = inNightHours;
            this.workStart = workStart;
            this.workEnd = workEnd;
            this.workTargetC = workTargetC;
            this.fallbackTargetC = fallbackTargetC;
            this.weekendWorkEnabled = weekendWorkEnabled;
            this.ecoTargetC = ecoTargetC;
            this.awayTargetC = awayTargetC;
            this.configuredTargetC = configuredTargetC;
            this.learnedHeatRateCPerHr = learnedHeatRateCPerHr;
            this.earlyStartEnabled = earlyStartEnabled;
            this.openWindowEnabled = openWindowEnabled;
            this.proximityWakeEnabled = proximityWakeEnabled;
            this.proximitySensorPresent = proximitySensorPresent;
            this.otaAutoCheck = otaAutoCheck;
            this.otaAutoInstall = otaAutoInstall;
            this.otaSilentCapable = otaSilentCapable;
            this.otaCheckHour = otaCheckHour;
            this.adbWifiEnabled = adbWifiEnabled;
            this.adbWifiRemainingSec = adbWifiRemainingSec;
            this.memTotalMb = memTotalMb;
            this.memAvailableMb = memAvailableMb;
            this.appPssMb = appPssMb;
            this.maintenanceSafeOff = maintenanceSafeOff;
            this.mediaTabMode = "camera".equals(mediaTabMode) ? "camera" : "audio";
            this.cameraName = (cameraName == null || cameraName.isEmpty()) ? "Doorbell" : cameraName;
            this.cameraCount = Math.max(0, cameraCount);
            this.cameraConfigured = cameraConfigured;
            this.cameraCropMode = "fit".equals(cameraCropMode) ? "fit" : "fill";
            this.cameraSnap = cameraSnap != null ? cameraSnap : CameraStreamClient.CameraSnapshot.idle();
            this.cameraRingActive = cameraRingActive;
            this.cameraRingSeq = cameraRingSeq;
        }
    }

    public final class LocalBinder extends Binder {
        public ThermostatService getService() { return ThermostatService.this; }
    }

    private final IBinder binder = new LocalBinder();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private WindowManager overlayWindowManager;
    private View returnOverlayView;
    private PowerManager.WakeLock wakeLock;
    private SensorManager sensorManager;
    private Sensor proximitySensor;
    private volatile boolean proximityRegistered = false;
    private volatile float lastProximityValue = Float.NaN;
    private volatile float proximityMaxRange = 5.0f;
    private volatile boolean proximitySeenFar = false;
    private volatile boolean lastProximityNear = false;
    private final AtomicLong proximityTransitions = new AtomicLong(0L);
    private volatile long proximityPeekUntilMonoMs = 0L;

    private File cfgFile;
    private HearthConfig cfg;
    private HardwareHal hal;
    private ThermostatEngine thermostat;
    private BleBthomeScanner bleScanner;
    private SharedNsdCoordinator nsdCoordinator;
    private LocalApiServer apiServer;
    private OtaManager otaManager;

    private volatile HueBridgeClient hueClient;
    private volatile CastClient castClient;
    private volatile CameraStreamClient cameraClient;
    private volatile ZoneSyncClient zoneSyncClient;
    private volatile MqttLocalClient mqttClient;
    private volatile UiListener uiListener;

    // Dedicated executors (separate MQTT publisher so DiscardOldestPolicy NEVER drops publishBusy finally!)
    private final ScheduledExecutorService controlExec = Executors.newSingleThreadScheduledExecutor();
    private final ExecutorService opsExec = Executors.newSingleThreadExecutor();
    private final ExecutorService mqttPubExec = Executors.newSingleThreadExecutor();
    private final ThreadPoolExecutor netExec = createNetExecutor();

    private static ThreadPoolExecutor createNetExecutor() {
        ThreadPoolExecutor exec = new ThreadPoolExecutor(
                1, 3, 30L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<Runnable>(32),
                new ThreadPoolExecutor.AbortPolicy());
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }

    private final AtomicLong controlTicks = new AtomicLong(0L);
    private final AtomicLong lastGoodTickMonoMs = new AtomicLong(0L);
    private final AtomicLong snapshotSeq = new AtomicLong(1L);
    private final AtomicInteger huePairGen = new AtomicInteger(0);
    private final AtomicInteger mqttGen = new AtomicInteger(0);
    private final AtomicBoolean otaInFlight = new AtomicBoolean(false);
    private final AtomicBoolean overtempSaveInFlight = new AtomicBoolean(false);
    private final AtomicReference<OtaManager.VerifiedManifest> pendingOtaManifest = new AtomicReference<>(null);
    private final AtomicReference<UiSnapshot> lastSnapshot = new AtomicReference<>(null);

    private volatile boolean controlLoopFault = false;
    private volatile boolean commandVerifyFault = false;
    private volatile boolean maintenanceSafeOff = false;
    private volatile long otaPendingUntilMonoMs = 0L;
    private volatile int activeOtaSessionId = -1;
    private volatile int lastAutoOtaDayKey = -1;
    private volatile double lastShtRaw = Double.NaN;
    private volatile double lastShtComp = Double.NaN;
    private volatile double lastHumidity = Double.NaN;
    private volatile long lastBleHumidityMonoSec = 0L;
    private volatile float lastLux = Float.NaN;
    private volatile double lastCpuC = Double.NaN;
    private volatile String cachedLocalIp = "127.0.0.1";
    private volatile boolean sleeping = false;
    private volatile boolean screenOff = false;
    private volatile boolean autoSleptByNightHours = false;
    private volatile boolean panelForeground = true;
    private volatile boolean inNightHours = false;
    private volatile boolean wasInNightHours = false;
    private volatile boolean healthConfirmed = false;
    private volatile boolean stopped = false;
    private volatile long lastInteractionMonoMs = SystemClock.elapsedRealtime();
    private volatile String discoveredHueIp = "";
    private volatile List<SharedNsdCoordinator.HueBridgeInfo> lastHueBridges = Collections.emptyList();
    private volatile String huePairStatus = "Press link button on any Hue Bridge, then tap Pair";
    private volatile String otaStatus = "v" + OtaManager.CURRENT_VERSION + " · Tap to Check";
    private volatile List<HueBridgeClient.GroupState> lastHueGroups = Collections.emptyList();
    private volatile List<HueBridgeClient.LightState> lastHueLights = Collections.emptyList();
    private volatile List<HueBridgeClient.SceneState> lastHueScenes = Collections.emptyList();
    private volatile List<HueBridgeClient.MotionSensorState> lastHueMotionSensors = Collections.emptyList();
    private final AtomicLong presenceWakeCount = new AtomicLong(0L);
    private volatile String lastPresenceSource = "";
    private volatile long lastPresenceWallSec = 0L;
    private final LinkedHashMap<String, CastClient.SpeakerInfo> stickyCastSpeakers = new LinkedHashMap<>();
    private volatile List<CastClient.SpeakerInfo> lastCastSpeakers = Collections.emptyList();
    private volatile CastClient.MediaSnapshot lastMediaSnap =
            CastClient.MediaSnapshot.disconnected("No Speaker", "", 8009);
    private final AtomicLong playRequestSeq = new AtomicLong(0L);
    private volatile String lastPlayRequestPrompt = "";
    private volatile String lastPlayRequestSpeaker = "";
    private volatile long lastPlayRequestWallSec = 0L;
    private volatile String musicActionStatus = "";
    private volatile long musicActionStatusUntilMonoMs = 0L;
    private volatile boolean adbWifiEnabled = false;
    private volatile long adbWifiUntilMonoMs = 0L;
    private volatile HardwareHal.MemInfo lastMemInfo = null;
    private volatile int lastAppPssMb = 0;
    private volatile CameraStreamClient.CameraSnapshot lastCameraSnap = CameraStreamClient.CameraSnapshot.idle();
    private final AtomicReference<Bitmap> latestCameraBitmap = new AtomicReference<>(null);
    private volatile boolean cameraTabVisible = false;
    private volatile long cameraRingUntilMonoMs = 0L;
    private final AtomicLong cameraRingSeq = new AtomicLong(0L);

    @Override
    public void onCreate() {
        super.onCreate();
        activeInstance = this;
        // C3 / Mythos H3: Delete stale boot_healthy marker on every fresh service start!
        try { new File(getFilesDir(), "boot_healthy").delete(); } catch (Exception ignored) {}

        try {
            Intent homeIntent = new Intent(this, MainActivity.class);
            homeIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            PendingIntent homePi = PendingIntent.getActivity(this, 0, homeIntent, PendingIntent.FLAG_UPDATE_CURRENT);
            Notification.Builder nb = new Notification.Builder(this)
                    .setContentTitle("HearthOS Thermostat")
                    .setContentText("Tap to return to HearthOS panel (v" + OtaManager.CURRENT_VERSION + ")")
                    .setSmallIcon(android.R.drawable.ic_menu_compass)
                    .setContentIntent(homePi)
                    .setOngoing(true);
            startForeground(NOTIF_ID, nb.build());
        } catch (Exception ignored) {
        }

        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "hearthos:thermostat");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire();
            }
        } catch (Exception ignored) {
        }

        cfgFile = new File(getFilesDir(), "config.json");
        cfg = HearthConfig.load(cfgFile);
        if (cfg.needsMigrationSave && !cfg.configCorrupt) {
            cfg.saveAtomic(cfgFile);
        }
        hal = new HardwareHal();
        thermostat = new ThermostatEngine(cfg);
        otaManager = new OtaManager(cfg, getFilesDir());
        lastMediaSnap = CastClient.MediaSnapshot.disconnected(cfg.castSpeakerName, cfg.castHost, cfg.castPort);
        rememberConfiguredCastSpeaker();

        Boolean initPhys = hal.readRelay0Confirmed();
        if (initPhys != null && cfg.polarityKnown) {
            thermostat.confirmInitialPhysicalRelayState(cfg.relayInverted ? !initPhys : initPhys, monotonicSec());
        }

        // Emergency safe-OFF crash handler (respects polarityKnown so corrupt inverted relay isn't energized!)
        final Thread.UncaughtExceptionHandler prevUeh = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread t, Throwable e) {
                try {
                    if (hal != null && cfg != null && cfg.polarityKnown) {
                        hal.writeSafeOff(cfg.relayInverted);
                    }
                } catch (Throwable ignored) {
                }
                if (prevUeh != null) prevUeh.uncaughtException(t, e);
            }
        });

        sensorManager = (SensorManager) getSystemService(SENSOR_SERVICE);
        if (sensorManager != null) {
            Sensor light = sensorManager.getDefaultSensor(Sensor.TYPE_LIGHT);
            if (light != null) {
                sensorManager.registerListener(this, light, SensorManager.SENSOR_DELAY_NORMAL);
            }
            // Shelly Wall Display Gen 1 (k400_mt6580_32_n / SAWD-0A1XX10EU1) has no wired proximity hardware;
            // its MediaTek so6212d driver registers a non-functional TYPE_PROXIMITY stub that emits 0 events.
            proximitySensor = isProximityHardwareSupportedOnBoard()
                    ? sensorManager.getDefaultSensor(Sensor.TYPE_PROXIMITY)
                    : null;
            if (proximitySensor != null && proximitySensor.getMaximumRange() > 0f) {
                proximityMaxRange = proximitySensor.getMaximumRange();
            }
            syncProximityRegistration();
        }

        bleScanner = new BleBthomeScanner(this, new BleBthomeScanner.Listener() {
            @Override
            public void onBluHtReading(
                    final BleBthomeScanner.DiscoveredSensor sensor,
                    final boolean isBoundSensor,
                    final int bindingGen) {
                if (stopped) return;
                if (isBoundSensor) {
                    safeControlExecute(new Runnable() {
                        @Override
                        public void run() {
                            if (bindingGen != bleScanner.getBindingGeneration()) return;
                            if (!sensor.mac.equalsIgnoreCase(cfg.bleSensorMac)) return;
                            if (thermostat.updateSensor(ThermostatEngine.SRC_BLE, sensor.temperatureC,
                                    sensor.lastSeenMonoSec, monotonicSec(), "ble:" + sensor.mac)) {
                                lastHumidity = sensor.humidityPct;
                                lastBleHumidityMonoSec = sensor.lastSeenMonoSec;
                                runControlTickGuarded();
                            }
                        }
                    });
                } else {
                    publishUiSnapshot();
                }
            }
        });
        bleScanner.setBoundMac(cfg.bleSensorMac);
        bleScanner.start();

        nsdCoordinator = new SharedNsdCoordinator(this);
        nsdCoordinator.start(new SharedNsdCoordinator.Listener() {
            @Override
            public void onHueBridgesUpdated(List<SharedNsdCoordinator.HueBridgeInfo> bridges) {
                lastHueBridges = bridges;
                discoveredHueIp = bridges.isEmpty() ? "" : bridges.get(0).ip;
                publishUiSnapshot();
            }

            @Override
            public void onCastSpeakersUpdated(final List<CastClient.SpeakerInfo> speakers) {
                mergeStickyCastSpeakers(speakers);
                // M18: Reconcile dynamic Speaker Group ports strictly by stableId (fallback name only if unset)
                if (!cfg.castHost.isEmpty()) {
                    for (final CastClient.SpeakerInfo sp : speakers) {
                        boolean match = (!cfg.castStableId.isEmpty() && cfg.castStableId.equals(sp.stableId))
                                || (cfg.castStableId.isEmpty() && !cfg.castSpeakerName.isEmpty()
                                    && sp.name.equalsIgnoreCase(cfg.castSpeakerName));
                        if (match && (!sp.host.equals(cfg.castHost) || sp.port != cfg.castPort)) {
                            opsExec.execute(new Runnable() {
                                @Override public void run() {
                                    if (cfg.castHost.isEmpty()) return;
                                    cfg.castHost = sp.host;
                                    cfg.castPort = sp.port;
                                    cfg.castStableId = sp.stableId;
                                    cfg.saveAtomic(cfgFile);
                                    reinitCastClient();
                                }
                            });
                            break;
                        }
                    }
                }
                publishUiSnapshot();
            }
        });

        opsExec.execute(new Runnable() {
            @Override
            public void run() {
                cachedLocalIp = computeLocalIp();
                refreshMemoryStats();
                // Restore stock iptables.rc port 80 -> 8021 redirect once per boot if absent
                if (!"1".equals(HardwareHal.getProp("cloud.shelly.websocket.running"))) {
                    HardwareHal.setProp("cloud.shelly.websocket.running", "1");
                }
                adbWifiEnabled = HardwareHal.isLocalTcpPortOpen(5555, 150);
                if (adbWifiEnabled && adbWifiUntilMonoMs <= 0L) {
                    // Ensure an already-open adbd surviving an app restart/upgrade still auto-closes after 10m
                    adbWifiUntilMonoMs = SystemClock.elapsedRealtime() + 600_000L;
                }
                reinitHueClient();
                reinitMqttClient();
                reinitCastClient();
                reinitCameraClient();
                reinitZoneSyncClient();
            }
        });

        apiServer = new LocalApiServer(8021, buildApiHandler());
        try {
            apiServer.start();
        } catch (Exception firstErr) {
            // Retry briefly if port 8021 is still releasing from stock Stargate cutover
            opsExec.execute(new Runnable() {
                @Override
                public void run() {
                    for (int attempt = 0; attempt < 6 && !stopped; attempt++) {
                        try {
                            Thread.sleep(1000L);
                            apiServer.start();
                            return;
                        } catch (Exception ignored) {
                        }
                    }
                }
            });
        }

        // Zero-flash startup during Night Hours (essential for unattended 03:00 AM silent OTA restarts!)
        Calendar initCal = Calendar.getInstance();
        int initMin = initCal.get(Calendar.HOUR_OF_DAY) * 60 + initCal.get(Calendar.MINUTE);
        boolean initNight = cfg.nightHoursEnabled
                && HearthConfig.isInMinuteWindow(initMin, cfg.nightStartMinute, cfg.nightEndMinute);
        if (initNight) {
            inNightHours = true;
            wasInNightHours = true;
            sleeping = true;
            screenOff = true;
            autoSleptByNightHours = true;
            hal.setBacklight(cfg.nightHoursBacklight);
        } else {
            hal.setBacklight(cfg.activeBrightness);
        }

        controlExec.scheduleAtFixedRate(new Runnable() {
            @Override
            public void run() {
                runControlTickGuarded();
            }
        }, 0, 5, TimeUnit.SECONDS);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    public void setUiListener(UiListener listener) {
        this.uiListener = listener;
        UiSnapshot snap = lastSnapshot.get();
        if (listener != null && snap != null) {
            listener.onSnapshot(snap);
        }
    }

    /** M9: Remove UI listener strictly by identity so an old Activity never clears a new one! */
    public void clearUiListener(UiListener expected) {
        if (this.uiListener == expected) {
            this.uiListener = null;
        }
    }

    public void restartBleScan() {
        if (bleScanner != null && !stopped) {
            bleScanner.stop();
            bleScanner.start();
        }
    }

    public void reportOtaInstallStatus(String msg) {
        otaStatus = msg;
        otaInFlight.set(false);
        publishUiSnapshot();
    }

    /** Private non-exported PackageInstaller result handler (validates active sessionId!). */
    public static void handlePrivateOtaResult(Context ctx, int sessionId, int status, String msg, Intent confirm) {
        ThermostatService svc = activeInstance;
        if (svc == null || sessionId < 0 || sessionId != svc.activeOtaSessionId) return;
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            if (confirm != null) {
                try {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    ctx.startActivity(confirm);
                    svc.otaStatus = "Confirm install on screen...";
                    svc.publishUiSnapshot();
                } catch (Exception e) {
                    svc.activeOtaSessionId = -1;
                    svc.maintenanceSafeOff = false;
                    svc.otaPendingUntilMonoMs = 0L;
                    svc.reportOtaInstallStatus("Install UI failed: " + e.getMessage());
                }
            }
        } else if (status == PackageInstaller.STATUS_SUCCESS) {
            svc.activeOtaSessionId = -1;
            svc.maintenanceSafeOff = false;
            svc.otaPendingUntilMonoMs = 0L;
            svc.reportOtaInstallStatus("Update installed!");
        } else if (status != -999) {
            svc.activeOtaSessionId = -1;
            svc.maintenanceSafeOff = false;
            svc.otaPendingUntilMonoMs = 0L;
            svc.reportOtaInstallStatus("OTA install failed (" + status + "): " + (msg == null ? "" : msg));
        }
    }

    private static boolean isProximityHardwareSupportedOnBoard() {
        String dev = Build.DEVICE == null ? "" : Build.DEVICE.trim().toLowerCase(java.util.Locale.US);
        return !"k400_mt6580_32_n".equals(dev);
    }

    private boolean hasAnyActuatorOrControlFault() {
        return hal.hasActuatorFault() || controlLoopFault || commandVerifyFault;
    }

    private static long monotonicSec() {
        return SystemClock.elapsedRealtime() / 1000L;
    }

    private void safeControlExecute(Runnable r) {
        if (stopped || controlExec.isShutdown()) return;
        try {
            controlExec.execute(r);
        } catch (Exception ignored) {
        }
    }

    private boolean safeNetExecute(Runnable r) {
        if (stopped || netExec.isShutdown()) return false;
        try {
            netExec.execute(r);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    /** H3: Single guarded control-tick entry point for ALL periodic & event-driven ticks. */
    private void runControlTickGuarded() {
        try {
            runControlTickSerialized();
            controlLoopFault = false;
        } catch (Throwable fatal) {
            controlLoopFault = true;
            try {
                if (cfg != null && cfg.polarityKnown && hal != null) {
                    hal.writeSafeOff(cfg.relayInverted);
                }
            } catch (Throwable ignored) {
            }
            publishUiSnapshot();
        }
    }

    private void runControlTickSerialized() {
        long nowMono = monotonicSec();
        HardwareHal.Sht3xReading sht = hal.readSht3x();
        if (sht != null) {
            lastShtRaw = sht.rawTempC;
            lastShtComp = sht.compensatedTempC;
            thermostat.updateSensor(ThermostatEngine.SRC_SHT3X, sht.compensatedTempC, nowMono, nowMono);
        } else {
            lastShtRaw = Double.NaN;
            lastShtComp = Double.NaN;
        }
        double cpu = hal.readCpuTempC();
        lastCpuC = Double.isNaN(cpu) ? Double.NaN : cpu;

        ZoneSyncClient zsc = zoneSyncClient;
        if (zsc != null) {
            thermostat.updatePeerPrimaryDemand(zsc.getSummary().peerPrimaryDemand, nowMono);
        } else {
            thermostat.updatePeerPrimaryDemand(false, nowMono);
        }

        final ThermostatEngine.Decision dec = thermostat.evaluateAt(nowMono);
        if (zsc != null && cfg.heatingSyncGroup != null && !cfg.heatingSyncGroup.isEmpty()) {
            final ZoneSyncClient syncTarget = zsc;
            final String syncRoom = cfg.roomName;
            final boolean syncPrimary = dec.primaryDemand && !stopped && !maintenanceSafeOff;
            final boolean syncRelay = dec.relayOn && !stopped && !maintenanceSafeOff;
            final Double syncTemp = dec.currentTempC;
            final double syncTgt = dec.activeTargetC;
            safeNetExecute(new Runnable() {
                @Override public void run() {
                    syncTarget.publishLocalStateIfDue(syncRoom, syncPrimary, syncRelay, syncTemp, syncTgt);
                }
            });
        }
        if (dec.currentTempC == null) {
            lastHumidity = Double.NaN;
        } else if (ThermostatEngine.SRC_BLE.equals(dec.activeSensor)) {
            if (lastBleHumidityMonoSec <= 0L || (nowMono - lastBleHumidityMonoSec) > cfg.bleSensorTimeoutSec) {
                lastHumidity = sht != null ? sht.humidityPct : Double.NaN;
            }
        } else {
            lastHumidity = sht != null ? sht.humidityPct : Double.NaN;
        }

        // H1: Retry persisting overtemp/cooldown state without queuing unbounded opsExec work!
        final int otGen = thermostat.getPendingOvertempPersistGen();
        if (otGen > 0 && !cfg.configCorrupt && overtempSaveInFlight.compareAndSet(false, true)) {
            try {
                opsExec.execute(new Runnable() {
                    @Override public void run() {
                        try {
                            if (cfg.saveAtomic(cfgFile)) {
                                thermostat.acknowledgeOvertempPersisted(otGen);
                            }
                        } finally {
                            overtempSaveInFlight.set(false);
                        }
                    }
                });
            } catch (Exception rejected) {
                overtempSaveInFlight.set(false);
            }
        }

        long nowMonoMs = SystemClock.elapsedRealtime();
        if (maintenanceSafeOff && nowMonoMs >= otaPendingUntilMonoMs) {
            // Pass-6 H4 / Mythos M3: ONLY release safe-OFF after confirming PackageInstaller session is actually gone!
            int sid = activeOtaSessionId;
            boolean sessionGone = true;
            if (sid >= 0) {
                try {
                    PackageInstaller pi = getPackageManager().getPackageInstaller();
                    try {
                        pi.abandonSession(sid);
                    } catch (SecurityException ignored) {
                        // Already abandoned or committed/completed
                    }
                    sessionGone = (pi.getSessionInfo(sid) == null);
                } catch (Exception e) {
                    sessionGone = false;
                }
            }
            if (sessionGone) {
                activeOtaSessionId = -1;
                maintenanceSafeOff = false;
                otaPendingUntilMonoMs = 0L;
                otaInFlight.set(false);
            }
        }
        boolean inOtaSafeOff = stopped || maintenanceSafeOff;
        boolean desiredLogicalRelay = !inOtaSafeOff && dec.relayOn;

        // C1 & H10 & Pass-4 H4: NEVER write relay pin if configCorrupt && !polarityKnown; preserve commandVerifyFault!
        boolean writeOk = false;
        Boolean confirmedPhys = null;
        if (cfg.configCorrupt && !cfg.polarityKnown) {
            confirmedPhys = hal.readRelay0Confirmed();
        } else {
            boolean physicalTarget = cfg.relayInverted ? !desiredLogicalRelay : desiredLogicalRelay;
            HardwareHal.RelayResult rr = hal.setRelay0Atomic(physicalTarget);
            writeOk = rr.writeOk;
            confirmedPhys = rr.confirmedPhysical;
            if (writeOk) {
                commandVerifyFault = false;
            } else {
                commandVerifyFault = true;
                // If energizing write failed verification, immediately attempt safe OFF (fault stays latched!)
                if (desiredLogicalRelay) {
                    HardwareHal.RelayResult safeRes = hal.setRelay0Atomic(cfg.relayInverted);
                    confirmedPhys = safeRes.confirmedPhysical;
                }
            }
            if (confirmedPhys != null) {
                boolean confirmedLogical = cfg.relayInverted ? !confirmedPhys : confirmedPhys;
                thermostat.confirmRelayState(confirmedLogical, nowMono);
            }
        }

        long ticks = controlTicks.incrementAndGet();
        boolean hasSensor = dec.currentTempC != null;
        if (writeOk && hasSensor && !cfg.configCorrupt && !hasAnyActuatorOrControlFault()) {
            lastGoodTickMonoMs.set(nowMonoMs);
            if (!healthConfirmed) {
                healthConfirmed = true;
                opsExec.execute(new Runnable() { @Override public void run() { otaManager.markControlLoopHealthy(); } });
            }
        }

        if (ticks % 12 == 0) {
            opsExec.execute(new Runnable() {
                @Override public void run() {
                    cachedLocalIp = computeLocalIp();
                    refreshMemoryStats();
                }
            });
        }

        if (adbWifiEnabled && adbWifiUntilMonoMs > 0L && nowMonoMs >= adbWifiUntilMonoMs) {
            adbWifiUntilMonoMs = 0L;
            opsExec.execute(new Runnable() {
                @Override public void run() {
                    applyAdbWifiState(false, 0);
                }
            });
        }

        long idleSec = (nowMonoMs - lastInteractionMonoMs) / 1000L;
        Calendar calNow = Calendar.getInstance();
        int minuteOfDay = calNow.get(Calendar.HOUR_OF_DAY) * 60 + calNow.get(Calendar.MINUTE);
        boolean nowNight = cfg.nightHoursEnabled
                && HearthConfig.isInMinuteWindow(minuteOfDay, cfg.nightStartMinute, cfg.nightEndMinute);
        inNightHours = nowNight;
        if (nowNight) {
            proximityPeekUntilMonoMs = 0L;
        }
        if (!panelForeground) {
            // Never blank backlight while user is in external Android Settings / Developer Options / Installer
            lastInteractionMonoMs = nowMonoMs;
        } else {
            boolean proxPeekActive = !nowNight && nowMonoMs < proximityPeekUntilMonoMs;
            HearthConfig.SleepTransition st = HearthConfig.evaluateScreenSleep(
                    nowNight, wasInNightHours, sleeping, screenOff, autoSleptByNightHours,
                    idleSec, cfg.sleepTimeoutSec, cfg.screenOffTimeoutSec,
                    cfg.nightHoursBacklight, cfg.dimBrightness, proxPeekActive);
            sleeping = st.sleeping;
            screenOff = st.screenOff;
            autoSleptByNightHours = st.autoSleptByNightHours;
            if (st.targetBacklight >= 0) {
                hal.setBacklight(st.targetBacklight);
            }
            if (sleeping || screenOff) {
                syncCameraActiveState();
            }
        }
        wasInNightHours = nowNight;
        if (cameraRingUntilMonoMs > 0L && nowMonoMs >= cameraRingUntilMonoMs) {
            cameraRingUntilMonoMs = 0L;
            syncCameraActiveState();
        }

        // Daily staggered auto-OTA check (and silent install when granted INSTALL_PACKAGES in /system/priv-app)
        int dayKey = calNow.get(Calendar.YEAR) * 1000 + calNow.get(Calendar.DAY_OF_YEAR);
        int staggerMin = Math.abs((cfg.deviceId == null ? "" : cfg.deviceId).hashCode()) % 30;
        if (HearthConfig.shouldRunDailyOtaCheck(
                cfg.otaAutoCheck, dayKey, lastAutoOtaDayKey,
                calNow.get(Calendar.HOUR_OF_DAY), calNow.get(Calendar.MINUTE),
                cfg.otaCheckHour, staggerMin, idleSec)) {
            lastAutoOtaDayKey = dayKey;
            runDailyAutoOtaCheckAsync();
        }
        if (musicActionStatusUntilMonoMs > 0L && nowMonoMs >= musicActionStatusUntilMonoMs) {
            musicActionStatus = "";
            musicActionStatusUntilMonoMs = 0L;
        }

        publishUiSnapshot();

        // M13 / Mythos M6: Dedicated single-thread mqttPubExec (never DiscardOldestPolicy dropping finally!)
        final MqttLocalClient mc = mqttClient;
        if (mc != null && mc.tryBeginPublishBatch()) {
            final boolean fault = hasAnyActuatorOrControlFault() || cfg.configCorrupt;
            final Boolean logicalRelay = (confirmedPhys != null && cfg.polarityKnown)
                    ? (cfg.relayInverted ? !confirmedPhys : confirmedPhys) : null;
            try {
                mqttPubExec.execute(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            String p = "hearthos/" + cfg.deviceId;
                            mc.publish(p + "/thermostat/current_temp",
                                    dec.currentTempC != null ? String.valueOf(dec.currentTempC) : "", true);
                            mc.publish(p + "/thermostat/target_temp", String.valueOf(dec.activeTargetC), true);
                            mc.publish(p + "/thermostat/mode", cfg.mode, true);
                            mc.publish(p + "/thermostat/preset", cfg.preset, true);
                            mc.publish(p + "/thermostat/action", dec.toHaHvacAction(fault), true);
                            mc.publish(p + "/thermostat/protection_state", fault ? "fault" : dec.state, true);
                            if (logicalRelay != null) {
                                mc.publish(p + "/relay0/state", logicalRelay ? "ON" : "OFF", true);
                            }
                        } catch (Exception ignored) {
                        } finally {
                            mc.endPublishBatch();
                        }
                    }
                });
            } catch (Exception rejected) {
                mc.endPublishBatch();
            }
        }
    }

    private void publishUiSnapshot() {
        UiSnapshot snap = new UiSnapshot(
                snapshotSeq.incrementAndGet(),
                cfg.roomName,
                cfg.mode,
                cfg.preset,
                thermostat.getLastDecision(),
                lastShtRaw,
                lastShtComp,
                lastHumidity,
                lastLux,
                lastCpuC,
                sleeping,
                hasAnyActuatorOrControlFault(),
                cfg.configCorrupt,
                cachedLocalIp,
                cfg.apiToken,
                otaStatus,
                pendingOtaManifest.get() != null,
                discoveredHueIp,
                lastHueBridges,
                cfg.hueAppKey != null && !cfg.hueAppKey.isEmpty(),
                cfg.huePrimaryGroupId,
                huePairStatus,
                cfg.bleSensorMac,
                bleScanner != null ? bleScanner.getLastScanError() : "",
                lastHueGroups,
                lastHueLights,
                lastHueScenes,
                lastHueMotionSensors,
                cfg.hueMotionSensorId,
                bleScanner != null ? bleScanner.getDiscoveredSensors() : Collections.<BleBthomeScanner.DiscoveredSensor>emptyList(),
                lastMediaSnap,
                lastCastSpeakers,
                cfg.castPresets,
                musicActionStatus,
                cfg.nightHoursEnabled,
                HearthConfig.formatMinute(cfg.nightStartMinute),
                HearthConfig.formatMinute(cfg.nightEndMinute),
                inNightHours,
                HearthConfig.formatMinute(cfg.workStartMinute),
                HearthConfig.formatMinute(cfg.workEndMinute),
                cfg.workTargetC,
                cfg.fallbackTargetC,
                cfg.weekendWorkEnabled,
                cfg.ecoTargetC,
                cfg.awayTargetC,
                cfg.targetC,
                cfg.learnedHeatRateCPerHr,
                cfg.earlyStartEnabled,
                cfg.openWindowEnabled,
                cfg.proximityWakeEnabled,
                proximitySensor != null,
                cfg.otaAutoCheck,
                cfg.otaAutoInstall,
                hasSilentOtaPermission(),
                cfg.otaCheckHour,
                adbWifiEnabled,
                getAdbWifiRemainingSec(),
                lastMemInfo != null ? lastMemInfo.totalMb : 0,
                lastMemInfo != null ? lastMemInfo.availableMb : 0,
                lastAppPssMb,
                maintenanceSafeOff,
                cfg.mediaTabMode,
                getActiveCameraProfile() != null ? getActiveCameraProfile().name : cfg.cameraName,
                resolveCameraProfiles().size(),
                isCameraConfigured(),
                cfg.cameraCropMode,
                lastCameraSnap,
                isCameraRingActive(),
                cameraRingSeq.get());
        lastSnapshot.set(snap);
        UiListener l = uiListener;
        if (l != null) {
            l.onSnapshot(snap);
        }
    }

    // ---- UI & API Actions ----

    public void setTarget(final double targetC) {
        safeControlExecute(new Runnable() {
            @Override public void run() {
                if (thermostat.setTarget(targetC)) {
                    persistConfigAsync();
                    runControlTickGuarded();
                }
            }
        });
    }

    public void deltaEffectiveTarget(final double deltaC) {
        safeControlExecute(new Runnable() {
            @Override public void run() {
                if (thermostat.deltaEffectiveTarget(deltaC)) {
                    persistConfigAsync();
                    runControlTickGuarded();
                }
            }
        });
    }

    public void selectPreset(final String preset) {
        safeControlExecute(new Runnable() {
            @Override public void run() {
                if (thermostat.setPreset(preset, monotonicSec())) {
                    persistConfigAsync();
                    runControlTickGuarded();
                }
            }
        });
    }

    public void cycleMode() {
        safeControlExecute(new Runnable() {
            @Override public void run() {
                String next = cfg.coolingInstalled
                        ? ("heat".equals(cfg.mode) ? "cool" : ("cool".equals(cfg.mode) ? "off" : "heat"))
                        : ("heat".equals(cfg.mode) ? "off" : "heat");
                if (thermostat.setMode(next)) {
                    persistConfigAsync();
                    runControlTickGuarded();
                }
            }
        });
    }

    public void toggleSleep() {
        sleeping = true;
        screenOff = true;
        autoSleptByNightHours = false;
        proximityPeekUntilMonoMs = 0L;
        hal.setBacklight(cfg.nightHoursBacklight);
        syncCameraActiveState();
        publishUiSnapshot();
    }

    public void wakeFromSleep() {
        sleeping = false;
        screenOff = false;
        autoSleptByNightHours = false;
        proximityPeekUntilMonoMs = 0L;
        lastInteractionMonoMs = SystemClock.elapsedRealtime();
        // Bedroom safety: dim wake during night hours or dark room (lux <= threshold)
        boolean dimWake = inNightHours || (!Float.isNaN(lastLux) && lastLux <= cfg.nightLuxThreshold);
        hal.setBacklight(dimWake ? cfg.nightWakeBrightness : cfg.activeBrightness);
        syncCameraActiveState();
        publishUiSnapshot();
    }

    public void toggleProximityWakeEnabled() {
        opsExec.execute(new Runnable() {
            @Override public void run() {
                if (cfg.configCorrupt) return;
                cfg.proximityWakeEnabled = !cfg.proximityWakeEnabled;
                if (!cfg.proximityWakeEnabled) proximityPeekUntilMonoMs = 0L;
                syncProximityRegistration();
                cfg.saveAtomic(cfgFile);
                publishUiSnapshot();
            }
        });
    }

    public boolean hasSilentOtaPermission() {
        try {
            return checkSelfPermission("android.permission.INSTALL_PACKAGES") == PackageManager.PERMISSION_GRANTED;
        } catch (Exception e) {
            return false;
        }
    }

    public void toggleAutoOta() {
        opsExec.execute(new Runnable() {
            @Override public void run() {
                if (cfg.configCorrupt) return;
                cfg.otaAutoCheck = !cfg.otaAutoCheck;
                if (cfg.otaAutoCheck) cfg.otaAutoInstall = true;
                cfg.saveAtomic(cfgFile);
                publishUiSnapshot();
            }
        });
    }

    /** Daily background Ed25519-verified OTA check; auto-installs silently ONLY if INSTALL_PACKAGES is granted. */
    private void runDailyAutoOtaCheckAsync() {
        if (!otaInFlight.compareAndSet(false, true)) return;
        boolean queued = safeNetExecute(new Runnable() {
            @Override
            public void run() {
                try {
                    OtaManager.VerifiedManifest m = otaManager.checkForUpdate();
                    if (m.versionCode <= OtaManager.CURRENT_VERSION_CODE) {
                        otaStatus = "Up to date (v" + m.version + ")";
                        otaInFlight.set(false);
                        publishUiSnapshot();
                        return;
                    }
                    if (!cfg.otaAutoInstall || !hasSilentOtaPermission()) {
                        pendingOtaManifest.set(m);
                        otaStatus = "v" + m.version + " ready · Tap to Install";
                        otaInFlight.set(false);
                        publishUiSnapshot();
                        return;
                    }
                    // Silent privileged unattended install (zero screen wake, safe-OFF relay interlock!)
                    otaStatus = "Auto-updating to v" + m.version + "...";
                    publishUiSnapshot();
                    File apk = otaManager.downloadAndVerifyArtifact(m);
                    Boolean safeOffOk = controlExec.submit(new Callable<Boolean>() {
                        @Override
                        public Boolean call() {
                            if (!cfg.polarityKnown) return false;
                            otaPendingUntilMonoMs = SystemClock.elapsedRealtime() + OTA_SAFE_OFF_WINDOW_MS;
                            maintenanceSafeOff = true;
                            HardwareHal.RelayResult rr = hal.setRelay0Atomic(cfg.relayInverted);
                            if (rr.confirmedPhysical != null) {
                                boolean confirmedLogical = cfg.relayInverted ? !rr.confirmedPhysical : rr.confirmedPhysical;
                                thermostat.confirmRelayState(confirmedLogical, monotonicSec());
                            }
                            if (!rr.writeOk) {
                                maintenanceSafeOff = false;
                                otaPendingUntilMonoMs = 0L;
                            }
                            return rr.writeOk;
                        }
                    }).get(5, TimeUnit.SECONDS);
                    if (!Boolean.TRUE.equals(safeOffOk)) {
                        throw new IllegalStateException("Safe-OFF confirmation failed before auto-OTA");
                    }
                    stagePackageInstallerSession(apk);
                    otaStatus = "Installing v" + m.version + " silently...";
                    publishUiSnapshot();
                } catch (Exception e) {
                    maintenanceSafeOff = false;
                    otaPendingUntilMonoMs = 0L;
                    activeOtaSessionId = -1;
                    otaStatus = "Auto-OTA: " + e.getMessage();
                    otaInFlight.set(false);
                    publishUiSnapshot();
                }
            }
        });
        if (!queued) {
            otaInFlight.set(false);
        }
    }

    private synchronized void syncProximityRegistration() {
        if (sensorManager == null || proximitySensor == null) return;
        if (cfg.proximityWakeEnabled && !proximityRegistered) {
            try {
                proximitySeenFar = false;
                lastProximityNear = false;
                sensorManager.registerListener(this, proximitySensor, SensorManager.SENSOR_DELAY_NORMAL);
                proximityRegistered = true;
            } catch (Exception ignored) {
            }
        } else if (!cfg.proximityWakeEnabled && proximityRegistered) {
            try {
                sensorManager.unregisterListener(this, proximitySensor);
            } catch (Exception ignored) {
            }
            proximityRegistered = false;
        }
    }

    private void onProximityDetected() {
        if (!cfg.proximityWakeEnabled) return;
        triggerPresencePeek(Math.max(15, cfg.sleepTimeoutSec), "proximity");
    }

    /**
     * Daytime-only dim Time+Temp walk-by peek triggered by Hue Motion SSE, POST /api/presence, or MQTT.
     * Strictly ignored during Night Hours so the display stays pitch-black at night.
     * Only wakes into the dim ambient Time+Temp screen (touch is still required for full interactive wake).
     */
    public boolean triggerPresencePeek(int durationSec, String source) {
        if (stopped || cfg == null || inNightHours) return false;
        int clampedSec = Math.max(10, Math.min(300, durationSec > 0 ? durationSec : cfg.presencePeekSec));
        lastPresenceSource = source == null ? "api" : source;
        lastPresenceWallSec = System.currentTimeMillis() / 1000L;
        if (!sleeping) return true;
        long nowMs = SystemClock.elapsedRealtime();
        proximityPeekUntilMonoMs = nowMs + (clampedSec * 1000L);
        presenceWakeCount.incrementAndGet();
        if (screenOff) {
            screenOff = false;
            autoSleptByNightHours = false;
            hal.setBacklight(cfg.dimBrightness);
            publishUiSnapshot();
        }
        return true;
    }

    public void cycleHueMotionSensor() {
        opsExec.execute(new Runnable() {
            @Override public void run() {
                if (cfg.configCorrupt) return;
                List<HueBridgeClient.MotionSensorState> sensors = lastHueMotionSensors;
                if (sensors == null || sensors.isEmpty()) return;
                String cur = cfg.hueMotionSensorId == null ? "" : cfg.hueMotionSensorId;
                int curIdx = -1;
                for (int i = 0; i < sensors.size(); i++) {
                    if (sensors.get(i).id.equals(cur)) {
                        curIdx = i;
                        break;
                    }
                }
                if (curIdx < 0) {
                    cfg.hueMotionSensorId = sensors.get(0).id;
                } else if (curIdx + 1 < sensors.size()) {
                    cfg.hueMotionSensorId = sensors.get(curIdx + 1).id;
                } else {
                    cfg.hueMotionSensorId = "";
                }
                cfg.saveAtomic(cfgFile);
                publishUiSnapshot();
            }
        });
    }

    public void toggleNightHoursEnabled() {
        opsExec.execute(new Runnable() {
            @Override public void run() {
                if (cfg.configCorrupt) return;
                cfg.nightHoursEnabled = !cfg.nightHoursEnabled;
                cfg.saveAtomic(cfgFile);
                publishUiSnapshot();
            }
        });
    }

    public void adjustNightStartMinute(final int deltaMin) {
        opsExec.execute(new Runnable() {
            @Override public void run() {
                if (cfg.configCorrupt) return;
                int base = ((cfg.nightStartMinute + 15) / 30) * 30;
                cfg.nightStartMinute = Math.floorMod(base + deltaMin, 1440);
                cfg.nightHoursEnabled = true;
                cfg.saveAtomic(cfgFile);
                publishUiSnapshot();
            }
        });
    }

    public void adjustNightEndMinute(final int deltaMin) {
        opsExec.execute(new Runnable() {
            @Override public void run() {
                if (cfg.configCorrupt) return;
                int base = (cfg.nightEndMinute % 30 == 0) ? cfg.nightEndMinute : ((cfg.nightEndMinute + 15) / 30) * 30;
                cfg.nightEndMinute = Math.floorMod(base + deltaMin, 1440);
                cfg.nightHoursEnabled = true;
                cfg.saveAtomic(cfgFile);
                publishUiSnapshot();
            }
        });
    }

    public void toggleWeekendWorkEnabled() {
        opsExec.execute(new Runnable() {
            @Override public void run() {
                if (cfg.configCorrupt) return;
                cfg.weekendWorkEnabled = !cfg.weekendWorkEnabled;
                cfg.saveAtomic(cfgFile);
                safeControlExecute(new Runnable() { @Override public void run() { runControlTickGuarded(); } });
                publishUiSnapshot();
            }
        });
    }

    public void adjustWorkStartMinute(final int deltaMin) {
        opsExec.execute(new Runnable() {
            @Override public void run() {
                if (cfg.configCorrupt) return;
                int base = ((cfg.workStartMinute + 15) / 30) * 30;
                cfg.workStartMinute = Math.floorMod(base + deltaMin, 1440);
                cfg.saveAtomic(cfgFile);
                safeControlExecute(new Runnable() { @Override public void run() { runControlTickGuarded(); } });
                publishUiSnapshot();
            }
        });
    }

    public void adjustWorkEndMinute(final int deltaMin) {
        opsExec.execute(new Runnable() {
            @Override public void run() {
                if (cfg.configCorrupt) return;
                int base = ((cfg.workEndMinute + 15) / 30) * 30;
                cfg.workEndMinute = Math.floorMod(base + deltaMin, 1440);
                cfg.saveAtomic(cfgFile);
                safeControlExecute(new Runnable() { @Override public void run() { runControlTickGuarded(); } });
                publishUiSnapshot();
            }
        });
    }

    public void adjustWorkTargetC(final double deltaC) {
        opsExec.execute(new Runnable() {
            @Override public void run() {
                if (cfg.configCorrupt) return;
                double next = Math.round((cfg.workTargetC + deltaC) * 2.0) / 2.0;
                cfg.workTargetC = HearthConfig.clampFinite(next, 10.0, 28.0, 21.0);
                cfg.saveAtomic(cfgFile);
                safeControlExecute(new Runnable() { @Override public void run() { runControlTickGuarded(); } });
                publishUiSnapshot();
            }
        });
    }

    public void adjustFallbackTargetC(final double deltaC) {
        opsExec.execute(new Runnable() {
            @Override public void run() {
                if (cfg.configCorrupt) return;
                double next = Math.round((cfg.fallbackTargetC + deltaC) * 2.0) / 2.0;
                cfg.fallbackTargetC = HearthConfig.clampFinite(next, 10.0, 26.0, 19.0);
                cfg.saveAtomic(cfgFile);
                safeControlExecute(new Runnable() { @Override public void run() { runControlTickGuarded(); } });
                publishUiSnapshot();
            }
        });
    }

    public void toggleEarlyStartEnabled() {
        opsExec.execute(new Runnable() {
            @Override public void run() {
                if (cfg.configCorrupt) return;
                cfg.earlyStartEnabled = !cfg.earlyStartEnabled;
                cfg.saveAtomic(cfgFile);
                safeControlExecute(new Runnable() { @Override public void run() { runControlTickGuarded(); } });
                publishUiSnapshot();
            }
        });
    }

    public void toggleOpenWindowEnabled() {
        opsExec.execute(new Runnable() {
            @Override public void run() {
                if (cfg.configCorrupt) return;
                cfg.openWindowEnabled = !cfg.openWindowEnabled;
                cfg.saveAtomic(cfgFile);
                safeControlExecute(new Runnable() { @Override public void run() { runControlTickGuarded(); } });
                publishUiSnapshot();
            }
        });
    }

    public void cycleNightHoursPreset() {
        opsExec.execute(new Runnable() {
            @Override public void run() {
                if (cfg.configCorrupt) return;
                if (!cfg.nightHoursEnabled) {
                    cfg.nightHoursEnabled = true;
                    cfg.nightStartMinute = 23 * 60;
                    cfg.nightEndMinute = 7 * 60 + 9;
                } else if (cfg.nightStartMinute == 23 * 60 && cfg.nightEndMinute == 7 * 60 + 9) {
                    cfg.nightStartMinute = 22 * 60 + 30;
                    cfg.nightEndMinute = 7 * 60;
                } else if (cfg.nightStartMinute == 22 * 60 + 30 && cfg.nightEndMinute == 7 * 60) {
                    cfg.nightStartMinute = 23 * 60 + 30;
                    cfg.nightEndMinute = 7 * 60 + 30;
                } else if (cfg.nightStartMinute == 23 * 60 + 30 && cfg.nightEndMinute == 7 * 60 + 30) {
                    cfg.nightStartMinute = 0;
                    cfg.nightEndMinute = 7 * 60;
                } else {
                    cfg.nightHoursEnabled = false;
                }
                cfg.saveAtomic(cfgFile);
                publishUiSnapshot();
            }
        });
    }

    public void cycleScheduleFeatures() {
        opsExec.execute(new Runnable() {
            @Override public void run() {
                if (cfg.configCorrupt) return;
                if (cfg.earlyStartEnabled && cfg.openWindowEnabled) {
                    cfg.openWindowEnabled = false;
                } else if (cfg.earlyStartEnabled) {
                    cfg.earlyStartEnabled = false;
                    cfg.openWindowEnabled = true;
                } else if (cfg.openWindowEnabled) {
                    cfg.openWindowEnabled = false;
                } else {
                    cfg.earlyStartEnabled = true;
                    cfg.openWindowEnabled = true;
                }
                cfg.saveAtomic(cfgFile);
                safeControlExecute(new Runnable() { @Override public void run() { runControlTickGuarded(); } });
                publishUiSnapshot();
            }
        });
    }

    public void recordInteraction() {
        lastInteractionMonoMs = SystemClock.elapsedRealtime();
    }

    public void setPanelForeground(boolean fg) {
        panelForeground = fg;
        if (fg) {
            lastInteractionMonoMs = SystemClock.elapsedRealtime();
            hideReturnOverlay();
        } else if (!stopped) {
            showReturnOverlay();
        }
        syncCameraActiveState();
    }

    public void setCameraTabVisible(boolean visible) {
        if (cameraTabVisible != visible) {
            cameraTabVisible = visible;
            syncCameraActiveState();
        }
    }

    public Bitmap getLatestCameraBitmap() {
        return latestCameraBitmap.get();
    }

    public void toggleMediaTabMode() {
        opsExec.execute(new Runnable() {
            @Override public void run() {
                if (cfg.configCorrupt) return;
                cfg.mediaTabMode = "camera".equals(cfg.mediaTabMode) ? "audio" : "camera";
                if (!"camera".equals(cfg.mediaTabMode)) {
                    cameraRingUntilMonoMs = 0L;
                }
                cfg.saveAtomic(cfgFile);
                syncCameraActiveState();
                publishUiSnapshot();
            }
        });
    }

    public void toggleCameraCropMode() {
        opsExec.execute(new Runnable() {
            @Override public void run() {
                if (cfg.configCorrupt) return;
                cfg.cameraCropMode = "fit".equals(cfg.cameraCropMode) ? "fill" : "fit";
                cfg.saveAtomic(cfgFile);
                publishUiSnapshot();
            }
        });
    }

    public void refreshCameraStream() {
        CameraStreamClient cc = cameraClient;
        if (cc != null) {
            syncCameraActiveState();
            cc.requestRefresh();
        }
    }

    public void dismissCameraRing() {
        cameraRingUntilMonoMs = 0L;
        syncCameraActiveState();
        publishUiSnapshot();
    }

    private static final class CameraProfile {
        final String name;
        final String entityId;
        final String streamUrl;
        final String snapshotUrl;

        CameraProfile(String name, String entityId, String streamUrl, String snapshotUrl) {
            this.name = name;
            this.entityId = entityId;
            this.streamUrl = streamUrl;
            this.snapshotUrl = snapshotUrl;
        }
    }

    private List<CameraProfile> resolveCameraProfiles() {
        List<CameraProfile> out = new ArrayList<>();
        if (cfg == null) return out;
        try {
            JSONArray arr = new JSONArray(cfg.cameraProfilesJson == null ? "[]" : cfg.cameraProfilesJson);
            for (int i = 0; i < arr.length() && out.size() < 8; i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String nm = o.optString("name", "").trim();
                String eid = o.optString("entityId", "").trim();
                String su = o.optString("streamUrl", "").trim();
                String sn = o.optString("snapshotUrl", "").trim();
                if (su.isEmpty() && sn.isEmpty()) continue;
                if (!su.isEmpty() && !CameraStreamClient.isAllowedLanCameraUrl(su)) su = "";
                if (!sn.isEmpty() && !CameraStreamClient.isAllowedLanCameraUrl(sn)) sn = "";
                if (su.isEmpty() && sn.isEmpty()) continue;
                if (nm.isEmpty()) nm = "Camera " + (out.size() + 1);
                if (nm.length() > 32) nm = nm.substring(0, 32);
                out.add(new CameraProfile(nm, eid, su, sn));
            }
        } catch (Exception ignored) {
        }
        if (out.isEmpty()) {
            String su = cfg.cameraStreamUrl == null ? "" : cfg.cameraStreamUrl.trim();
            String sn = cfg.cameraSnapshotUrl == null ? "" : cfg.cameraSnapshotUrl.trim();
            if (!su.isEmpty() || !sn.isEmpty()) {
                String nm = (cfg.cameraName == null || cfg.cameraName.trim().isEmpty()) ? "Doorbell" : cfg.cameraName.trim();
                out.add(new CameraProfile(nm, "", su, sn));
            }
        }
        return out;
    }

    private CameraProfile getActiveCameraProfile() {
        List<CameraProfile> list = resolveCameraProfiles();
        if (list.isEmpty()) return null;
        int idx = Math.max(0, Math.min(list.size() - 1, cfg.activeCameraIdx));
        return list.get(idx);
    }

    private String resolveEffectiveCameraAuth(CameraProfile active) {
        if (cfg == null) return "";
        if (cfg.cameraAuthHeader != null && !cfg.cameraAuthHeader.trim().isEmpty()) {
            return cfg.cameraAuthHeader.trim();
        }
        if (cfg.haToken == null || cfg.haToken.trim().isEmpty() || active == null) return "";
        String haHost = extractHostLower(cfg.haBaseUrl);
        if (haHost.isEmpty()) return "";
        String urlHost = extractHostLower(!active.streamUrl.isEmpty() ? active.streamUrl : active.snapshotUrl);
        if (!haHost.equals(urlHost)) return "";
        String tok = cfg.haToken.trim();
        return tok.regionMatches(true, 0, "Bearer ", 0, 7) ? tok : ("Bearer " + tok);
    }

    private static String extractHostLower(String urlStr) {
        if (urlStr == null || urlStr.trim().isEmpty()) return "";
        try {
            String h = new URL(urlStr.trim()).getHost();
            return h == null ? "" : h.toLowerCase(java.util.Locale.US);
        } catch (Exception e) {
            return "";
        }
    }

    public void cycleCamera() {
        opsExec.execute(new Runnable() {
            @Override public void run() {
                if (cfg.configCorrupt) return;
                List<CameraProfile> list = resolveCameraProfiles();
                if (list.size() <= 1) return;
                int nextIdx = (Math.max(0, cfg.activeCameraIdx) + 1) % list.size();
                selectCameraInternal(nextIdx, list);
            }
        });
    }

    private boolean selectCameraByIndexOrName(int idx, String nameOrEntity) {
        List<CameraProfile> list = resolveCameraProfiles();
        if (list.isEmpty()) return false;
        int target = -1;
        if (nameOrEntity != null && !nameOrEntity.trim().isEmpty()) {
            String needle = nameOrEntity.trim();
            for (int i = 0; i < list.size(); i++) {
                CameraProfile p = list.get(i);
                if (p.name.equalsIgnoreCase(needle) || (!p.entityId.isEmpty() && p.entityId.equalsIgnoreCase(needle))) {
                    target = i;
                    break;
                }
            }
        }
        if (target < 0 && idx >= 0 && idx < list.size()) {
            target = idx;
        }
        if (target < 0) return false;
        selectCameraInternal(target, list);
        return true;
    }

    private void selectCameraInternal(int idx, List<CameraProfile> list) {
        CameraProfile chosen = list.get(idx);
        cfg.activeCameraIdx = idx;
        cfg.cameraName = chosen.name;
        cfg.cameraStreamUrl = chosen.streamUrl;
        cfg.cameraSnapshotUrl = chosen.snapshotUrl;
        latestCameraBitmap.set(null);
        cfg.saveAtomic(cfgFile);
        reinitCameraClient();
        publishUiSnapshot();
    }

    private boolean isCameraConfigured() {
        return !resolveCameraProfiles().isEmpty();
    }

    private boolean isCameraRingActive() {
        return cameraRingUntilMonoMs > 0L && SystemClock.elapsedRealtime() < cameraRingUntilMonoMs;
    }

    private void reinitZoneSyncClient() {
        ZoneSyncClient zsc = zoneSyncClient;
        if (zsc == null) {
            zsc = new ZoneSyncClient(cfg.deviceId, new ZoneSyncClient.Listener() {
                @Override
                public void onPeerDemandChanged(final ZoneSyncClient.SyncSummary summary) {
                    if (stopped) return;
                    safeControlExecute(new Runnable() {
                        @Override public void run() {
                            thermostat.updatePeerPrimaryDemand(summary.peerPrimaryDemand, monotonicSec());
                            runControlTickGuarded();
                        }
                    });
                }
            });
            zoneSyncClient = zsc;
        }
        zsc.configure(cfg.heatingSyncGroup, cfg.heatingSyncKey);
    }

    private void reinitCameraClient() {
        CameraStreamClient cc = cameraClient;
        if (cc == null) {
            cc = new CameraStreamClient(new CameraStreamClient.Listener() {
                @Override
                public void onJpegFrame(byte[] jpegBytes, CameraStreamClient.CameraSnapshot snap) {
                    Bitmap bmp = decodeDownscaledRgb565(jpegBytes, 720);
                    if (bmp == null) return;
                    latestCameraBitmap.set(bmp);
                    lastCameraSnap = snap;
                    UiListener l = uiListener;
                    if (l != null) {
                        l.onCameraFrame(bmp, snap);
                    }
                }

                @Override
                public void onCameraStatus(CameraStreamClient.CameraSnapshot snap) {
                    lastCameraSnap = snap;
                    publishUiSnapshot();
                }
            });
            cameraClient = cc;
        }
        CameraProfile active = getActiveCameraProfile();
        String su = active != null ? active.streamUrl : "";
        String sn = active != null ? active.snapshotUrl : "";
        String auth = resolveEffectiveCameraAuth(active);
        cc.configure(su, sn, auth, cfg.cameraRefreshMs);
        syncCameraActiveState();
    }

    private void syncCameraActiveState() {
        CameraStreamClient cc = cameraClient;
        if (cc == null || cfg == null) return;
        boolean want = !stopped && panelForeground && !sleeping && !screenOff
                && "camera".equals(cfg.mediaTabMode)
                && (cameraTabVisible || isCameraRingActive());
        cc.setActive(want);
        if (!want) {
            latestCameraBitmap.set(null);
        }
    }

    private static Bitmap decodeDownscaledRgb565(byte[] jpegBytes, int maxDimPx) {
        if (jpegBytes == null || jpegBytes.length < 4) return null;
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.length, bounds);
            int w = bounds.outWidth;
            int h = bounds.outHeight;
            if (w <= 0 || h <= 0) return null;
            int sample = 1;
            int maxSide = Math.max(w, h);
            while ((maxSide / sample) > maxDimPx * 2) {
                sample *= 2;
            }
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            opts.inPreferredConfig = Bitmap.Config.RGB_565;
            opts.inDither = false;
            return BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.length, opts);
        } catch (Throwable ignored) {
            return null;
        }
    }

    public void returnToPanel() {
        hideReturnOverlay();
        try {
            Intent homeIntent = new Intent(this, MainActivity.class);
            homeIntent.addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK
                            | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                            | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(homeIntent);
        } catch (Exception ignored) {
        }
    }

    @SuppressWarnings("deprecation")
    private void showReturnOverlay() {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                if (stopped || panelForeground || returnOverlayView != null) return;
                try {
                    WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
                    if (wm == null) return;
                    overlayWindowManager = wm;

                    TextView pill = new TextView(ThermostatService.this);
                    pill.setText("← HearthOS");
                    pill.setTextColor(Color.parseColor("#F5F7FA"));
                    pill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f);
                    pill.setTypeface(Typeface.DEFAULT_BOLD);
                    pill.setGravity(Gravity.CENTER);
                    pill.setPadding(34, 20, 34, 20);
                    GradientDrawable bg = new GradientDrawable();
                    bg.setColor(Color.parseColor("#EB141A24"));
                    bg.setCornerRadius(44f);
                    bg.setStroke(3, Color.parseColor("#FF8C2B"));
                    pill.setBackground(bg);
                    pill.setOnClickListener(new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            returnToPanel();
                        }
                    });

                    int winType = Settings.canDrawOverlays(ThermostatService.this)
                            ? WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
                            : WindowManager.LayoutParams.TYPE_TOAST;
                    WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                            WindowManager.LayoutParams.WRAP_CONTENT,
                            WindowManager.LayoutParams.WRAP_CONTENT,
                            winType,
                            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                    | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                                    | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                            PixelFormat.TRANSLUCENT);
                    lp.gravity = Gravity.BOTTOM | Gravity.END;
                    lp.x = 24;
                    lp.y = 24;
                    try {
                        wm.addView(pill, lp);
                    } catch (Exception firstErr) {
                        if (winType != WindowManager.LayoutParams.TYPE_TOAST) {
                            lp.type = WindowManager.LayoutParams.TYPE_TOAST;
                            wm.addView(pill, lp);
                        } else {
                            throw firstErr;
                        }
                    }
                    returnOverlayView = pill;
                } catch (Throwable ignored) {
                    returnOverlayView = null;
                }
            }
        });
    }

    private void hideReturnOverlay() {
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                View v = returnOverlayView;
                returnOverlayView = null;
                if (v != null && overlayWindowManager != null) {
                    try { overlayWindowManager.removeView(v); } catch (Throwable ignored) {}
                }
            }
        });
    }

    public void rotateApiToken() {
        opsExec.execute(new Runnable() {
            @Override public void run() {
                if (cfg.configCorrupt) return;
                cfg.rotateApiToken();
                cfg.saveAtomic(cfgFile);
                publishUiSnapshot();
            }
        });
    }

    public void bindBleSensor(final String mac) {
        safeControlExecute(new Runnable() {
            @Override public void run() {
                cfg.bleSensorMac = mac == null ? "" : mac.trim();
                bleScanner.setBoundMac(cfg.bleSensorMac);
                thermostat.clearSensor(ThermostatEngine.SRC_BLE);
                persistConfigAsync();
                runControlTickGuarded();
            }
        });
    }

    public void quickToggleRoomLights() {
        final HueBridgeClient hc = hueClient;
        if (hc == null) return;
        HueBridgeClient.GroupState target = resolvePrimaryHueGroup(hc.getGroupsSnapshot());
        if (target != null) {
            toggleHueGroup(target.groupId, !target.on);
        }
    }

    private HueBridgeClient.GroupState resolvePrimaryHueGroup(List<HueBridgeClient.GroupState> groups) {
        if (groups == null || groups.isEmpty()) return null;
        if (cfg.huePrimaryGroupId != null && !cfg.huePrimaryGroupId.isEmpty()) {
            for (HueBridgeClient.GroupState g : groups) {
                if (cfg.huePrimaryGroupId.equals(g.groupId)) return g;
            }
            return null; // L8: Don't silently control a different room if configured group vanished
        }
        if (cfg.roomName != null && !cfg.roomName.trim().isEmpty()) {
            for (HueBridgeClient.GroupState g : groups) {
                if (cfg.roomName.trim().equalsIgnoreCase(g.name)) return g;
            }
        }
        return groups.get(0);
    }

    public void pairDiscoveredHue() {
        pairHueBridge("");
    }

    /**
     * Multi-bridge-aware Hue pairing:
     *   - If preferredIp is non-empty, pairs directly against that bridge.
     *   - Otherwise tries EVERY discovered LAN Hue Bridge (plus configured IP) so pressing the
     *     link button on EITHER of 2+ bridges automatically pairs the right one!
     */
    public void pairHueBridge(final String preferredIp) {
        final List<String> candidates = collectHueBridgeCandidates(preferredIp);
        if (candidates.isEmpty()) {
            huePairStatus = "No bridge IP yet — set at http://" + cachedLocalIp + ":8021";
            publishUiSnapshot();
            return;
        }
        final int gen = huePairGen.incrementAndGet();
        huePairStatus = candidates.size() == 1
                ? ("Pairing with " + candidates.get(0) + "...")
                : ("Checking " + candidates.size() + " Hue Bridges...");
        publishUiSnapshot();
        safeNetExecute(new Runnable() {
            @Override
            public void run() {
                String pairedIp = null;
                String pairedKey = null;
                String pairedPin = null;
                String lastErr = "link button not pressed";
                for (String ip : candidates) {
                    if (huePairGen.get() != gen) return;
                    try {
                        HueBridgeClient client = new HueBridgeClient(ip, "", "");
                        pairedKey = client.pairWithBridge();
                        pairedPin = client.getPinnedCertSha256();
                        pairedIp = ip;
                        break;
                    } catch (Exception e) {
                        lastErr = e.getMessage() == null ? "pair failed" : e.getMessage();
                    }
                }
                if (pairedIp != null && pairedKey != null) {
                    final String winIp = pairedIp;
                    final String winKey = pairedKey;
                    final String winPin = pairedPin == null ? "" : pairedPin;
                    opsExec.execute(new Runnable() {
                        @Override public void run() {
                            if (huePairGen.get() != gen) return;
                            cfg.hueBridgeIp = winIp;
                            cfg.hueAppKey = winKey;
                            cfg.hueCertPinSha256 = winPin;
                            cfg.saveAtomic(cfgFile);
                            huePairStatus = "Paired with " + winIp;
                            reinitHueClient();
                            publishUiSnapshot();
                        }
                    });
                } else {
                    if (candidates.size() > 1) {
                        huePairStatus = "Press button on " + joinStrings(candidates, " or ") + ", then tap Pair";
                    } else {
                        huePairStatus = candidates.get(0) + ": " + lastErr;
                    }
                    publishUiSnapshot();
                }
            }
        });
    }

    private List<String> collectHueBridgeCandidates(String preferredIp) {
        LinkedHashSet<String> ips = new LinkedHashSet<>();
        if (preferredIp != null && !preferredIp.trim().isEmpty()) {
            ips.add(preferredIp.trim());
            return new ArrayList<>(ips);
        }
        for (SharedNsdCoordinator.HueBridgeInfo b : lastHueBridges) {
            if (b.ip != null && !b.ip.isEmpty()) ips.add(b.ip);
        }
        if (cfg.hueBridgeIp != null && !cfg.hueBridgeIp.trim().isEmpty()) {
            ips.add(cfg.hueBridgeIp.trim());
        }
        if (discoveredHueIp != null && !discoveredHueIp.isEmpty()) {
            ips.add(discoveredHueIp);
        }
        return new ArrayList<>(ips);
    }

    private static String joinStrings(List<String> list, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(sep);
            sb.append(list.get(i));
        }
        return sb.toString();
    }

    public void toggleHueGroup(final String groupId, final boolean newState) {
        final HueBridgeClient hc = hueClient;
        if (hc == null) return;
        safeNetExecute(new Runnable() {
            @Override public void run() { try { hc.setGroupedLight(groupId, newState, null, null); } catch (Exception ignored) {} }
        });
    }

    public void toggleHueLight(final String lightId, final boolean newState) {
        final HueBridgeClient hc = hueClient;
        if (hc == null) return;
        safeNetExecute(new Runnable() {
            @Override public void run() { try { hc.setLight(lightId, newState, null, null); } catch (Exception ignored) {} }
        });
    }

    public void dimHueLight(final String lightId, final float brightness) {
        final HueBridgeClient hc = hueClient;
        if (hc == null) return;
        safeNetExecute(new Runnable() {
            @Override public void run() { try { hc.setLight(lightId, true, brightness, null); } catch (Exception ignored) {} }
        });
    }

    public void setHueColorTemp(final int mirek) {
        setHueColorTempForGroup(null, mirek);
    }

    public void setHueColorTempForGroup(final String groupId, final int mirek) {
        final HueBridgeClient hc = hueClient;
        if (hc == null) return;
        safeNetExecute(new Runnable() {
            @Override public void run() {
                try {
                    String gid = groupId;
                    if (gid == null || gid.isEmpty()) {
                        HueBridgeClient.GroupState target = resolvePrimaryHueGroup(hc.getGroupsSnapshot());
                        if (target != null) gid = target.groupId;
                    }
                    if (gid != null && !gid.isEmpty()) hc.setGroupedLight(gid, true, null, mirek);
                } catch (Exception ignored) {}
            }
        });
    }

    public void recallHueScene(final String sceneId) {
        final HueBridgeClient hc = hueClient;
        if (hc == null) return;
        safeNetExecute(new Runnable() {
            @Override public void run() { try { hc.recallScene(sceneId); } catch (Exception ignored) {} }
        });
    }

    private void rememberConfiguredCastSpeaker() {
        if (cfg.castHost == null || cfg.castHost.trim().isEmpty() || !CastClient.isLanIpv4(cfg.castHost)) return;
        String name = (cfg.castSpeakerName == null || cfg.castSpeakerName.trim().isEmpty())
                ? cfg.castHost : cfg.castSpeakerName.trim();
        String sid = (cfg.castStableId == null || cfg.castStableId.trim().isEmpty())
                ? (cfg.castHost + ":" + cfg.castPort) : cfg.castStableId.trim();
        CastClient.SpeakerInfo sp = new CastClient.SpeakerInfo(sid, sid, name, "Google Cast", cfg.castHost, cfg.castPort);
        synchronized (stickyCastSpeakers) {
            stickyCastSpeakers.put(speakerKey(sp), sp);
            lastCastSpeakers = new ArrayList<>(stickyCastSpeakers.values());
        }
    }

    private void mergeStickyCastSpeakers(List<CastClient.SpeakerInfo> discovered) {
        synchronized (stickyCastSpeakers) {
            for (CastClient.SpeakerInfo sp : discovered) {
                if (sp == null || !CastClient.isLanIpv4(sp.host)) continue;
                String k = speakerKey(sp);
                // Replace any older host:port-keyed placeholder for the same host+port
                stickyCastSpeakers.remove(sp.host + ":" + sp.port);
                stickyCastSpeakers.put(k, sp);
            }
            if (cfg.castHost != null && !cfg.castHost.trim().isEmpty() && CastClient.isLanIpv4(cfg.castHost)) {
                boolean present = false;
                for (CastClient.SpeakerInfo sp : stickyCastSpeakers.values()) {
                    if (sp.host.equals(cfg.castHost) && sp.port == cfg.castPort) {
                        present = true;
                        break;
                    }
                }
                if (!present) {
                    String name = (cfg.castSpeakerName == null || cfg.castSpeakerName.trim().isEmpty())
                            ? cfg.castHost : cfg.castSpeakerName.trim();
                    String sid = (cfg.castStableId == null || cfg.castStableId.trim().isEmpty())
                            ? (cfg.castHost + ":" + cfg.castPort) : cfg.castStableId.trim();
                    CastClient.SpeakerInfo cfgSp = new CastClient.SpeakerInfo(
                            sid, sid, name, "Google Cast", cfg.castHost, cfg.castPort);
                    stickyCastSpeakers.put(speakerKey(cfgSp), cfgSp);
                }
            }
            lastCastSpeakers = new ArrayList<>(stickyCastSpeakers.values());
        }
    }

    private static String speakerKey(CastClient.SpeakerInfo sp) {
        return (sp.stableId != null && !sp.stableId.trim().isEmpty())
                ? sp.stableId.trim() : (sp.host + ":" + sp.port);
    }

    public void refreshCastSpeakers() {
        musicActionStatus = "Scanning LAN for Google Home speakers...";
        musicActionStatusUntilMonoMs = SystemClock.elapsedRealtime() + 6_000L;
        if (nsdCoordinator != null) {
            nsdCoordinator.refreshDiscovery();
        }
        publishUiSnapshot();
    }

    public void selectCastSpeaker(final CastClient.SpeakerInfo speaker) {
        if (speaker == null || !CastClient.isLanIpv4(speaker.host)) return;
        opsExec.execute(new Runnable() {
            @Override public void run() {
                cfg.castHost = speaker.host;
                cfg.castPort = speaker.port;
                cfg.castSpeakerName = speaker.name.length() > 48 ? speaker.name.substring(0, 48) : speaker.name;
                cfg.castStableId = speaker.stableId == null ? "" : speaker.stableId;
                rememberConfiguredCastSpeaker();
                cfg.saveAtomic(cfgFile);
                reinitCastClient();
                publishUiSnapshot();
            }
        });
    }

    public boolean castPlayPause() {
        CastClient cc = castClient;
        if (cc != null && cc.canControlMedia()) {
            return cc.submitPlayPauseAsync();
        }
        return triggerPlayMusicOnSpeaker("");
    }

    /**
     * When nothing is playing on the selected speaker, send "play some music on <speaker>" via
     * LAN webhook (OpenClaw / HA), MQTT, or direct Cast audio stream URL, and expose the
     * play request in /api/state. Never claims "Sent" unless a delivery path is actually configured.
     */
    public boolean triggerPlayMusicOnSpeaker(String optionalPreset) {
        String spk = (cfg.castSpeakerName != null && !cfg.castSpeakerName.trim().isEmpty())
                ? cfg.castSpeakerName.trim()
                : (!lastCastSpeakers.isEmpty() ? lastCastSpeakers.get(0).name : "speaker");
        final String prompt = (optionalPreset != null && !optionalPreset.trim().isEmpty())
                ? ("play " + optionalPreset.trim() + " on " + spk)
                : ("play some music on " + spk);
        final long seq = playRequestSeq.incrementAndGet();
        lastPlayRequestPrompt = prompt;
        lastPlayRequestSpeaker = spk;
        lastPlayRequestWallSec = System.currentTimeMillis() / 1000L;

        final JSONObject payload = new JSONObject();
        try {
            payload.put("action", "play_music");
            payload.put("seq", seq);
            payload.put("prompt", prompt);
            payload.put("speaker", spk);
            payload.put("host", cfg.castHost);
            payload.put("port", cfg.castPort);
            if (optionalPreset != null && !optionalPreset.trim().isEmpty()) {
                payload.put("preset", optionalPreset.trim());
            }
        } catch (Exception ignored) {
        }

        boolean dispatched = false;
        final String webhook = cfg.musicWebhookUrl;
        final String webhookTok = cfg.musicWebhookToken;
        if (webhook != null && !webhook.trim().isEmpty() && isAllowedLanWebhookUrl(webhook)) {
            dispatched = true;
            musicActionStatus = "Sending: " + prompt + "...";
            musicActionStatusUntilMonoMs = SystemClock.elapsedRealtime() + 12_000L;
            publishUiSnapshot();
            safeNetExecute(new Runnable() {
                @Override public void run() {
                    int rc = postLanJsonWebhook(webhook.trim(), webhookTok, payload.toString());
                    if (rc >= 200 && rc < 300) {
                        musicActionStatus = "Sent to webhook: " + prompt;
                    } else {
                        musicActionStatus = (rc > 0)
                                ? ("Music webhook HTTP " + rc)
                                : "Music webhook unreachable";
                    }
                    musicActionStatusUntilMonoMs = SystemClock.elapsedRealtime() + 12_000L;
                    publishUiSnapshot();
                }
            });
        }

        final MqttLocalClient mc = mqttClient;
        if (mc != null && mc.isConnected()) {
            dispatched = true;
            if (webhook == null || webhook.trim().isEmpty()) {
                musicActionStatus = "Sent via MQTT: " + prompt;
                musicActionStatusUntilMonoMs = SystemClock.elapsedRealtime() + 12_000L;
                publishUiSnapshot();
            }
            mqttPubExec.execute(new Runnable() {
                @Override public void run() {
                    try {
                        mc.publish("hearthos/" + cfg.deviceId + "/media/play_music", payload.toString(), false);
                        if (optionalPreset != null && !optionalPreset.trim().isEmpty()) {
                            mc.publish("hearthos/" + cfg.deviceId + "/media/play_preset", payload.toString(), false);
                        }
                    } catch (Exception ignored) {
                    }
                }
            });
        }

        final CastClient cc = castClient;
        final String streamUrl = cfg.castDefaultStreamUrl;
        if (!dispatched && cc != null && cc.canControlReceiver()
                && streamUrl != null && !streamUrl.trim().isEmpty()) {
            dispatched = true;
            musicActionStatus = "Casting stream to " + spk + "...";
            musicActionStatusUntilMonoMs = SystemClock.elapsedRealtime() + 12_000L;
            publishUiSnapshot();
            cc.submitLaunchAndLoadUrlAsync(streamUrl.trim(), spk + " Music");
        }

        if (!dispatched) {
            musicActionStatus = "Cast Idle · Link Music Webhook or Stream URL via OpenClaw";
            musicActionStatusUntilMonoMs = SystemClock.elapsedRealtime() + 12_000L;
            publishUiSnapshot();
        }
        return true;
    }

    private static boolean isAllowedLanWebhookUrl(String urlStr) {
        try {
            URL u = new URL(urlStr.trim());
            String proto = u.getProtocol().toLowerCase(java.util.Locale.US);
            if (!"http".equals(proto) && !"https".equals(proto)) return false;
            InetAddress addr = InetAddress.getByName(u.getHost());
            return addr.isSiteLocalAddress() || addr.isLoopbackAddress() || addr.isLinkLocalAddress();
        } catch (Exception e) {
            return false;
        }
    }

    private static int postLanJsonWebhook(String urlStr, String bearerToken, String jsonBody) {
        HttpURLConnection conn = null;
        try {
            URL u = new URL(urlStr);
            conn = (HttpURLConnection) u.openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(4000);
            conn.setReadTimeout(5000);
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            if (bearerToken != null && !bearerToken.isEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer " + bearerToken);
            }
            byte[] data = jsonBody.getBytes(StandardCharsets.UTF_8);
            conn.setFixedLengthStreamingMode(data.length);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(data);
            }
            return conn.getResponseCode();
        } catch (Exception ignored) {
            return -1;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public boolean castNext() { CastClient cc = castClient; return cc != null && cc.submitNextAsync(); }
    public boolean castPrev() { CastClient cc = castClient; return cc != null && cc.submitPrevAsync(); }
    public boolean castStop() { CastClient cc = castClient; return cc != null && cc.submitStopAsync(); }
    public boolean castVolume(float level) { CastClient cc = castClient; return cc != null && cc.submitVolumeAsync(level); }
    public boolean castToggleMute() { CastClient cc = castClient; return cc != null && cc.submitToggleMuteAsync(); }

    public boolean castPreset(final String presetName) {
        if (presetName == null || presetName.trim().isEmpty()) return false;
        return triggerPlayMusicOnSpeaker(presetName.trim());
    }

    /** Pass-4 C3 / Mythos #6: Single-flight 2-tap Signed OTA with serialized safe-OFF interlock + private receiver. */
    public void onOtaButtonTap() {
        if (!otaInFlight.compareAndSet(false, true)) return;
        final OtaManager.VerifiedManifest ready = pendingOtaManifest.getAndSet(null);
        if (ready != null) {
            otaStatus = "Downloading & verifying v" + ready.version + "...";
            publishUiSnapshot();
            boolean queued = safeNetExecute(new Runnable() {
                @Override
                public void run() {
                    try {
                        File apk = otaManager.downloadAndVerifyArtifact(ready);
                        otaStatus = "Verified v" + ready.version + " · Entering safe OFF...";
                        publishUiSnapshot();
                        // Pass-5 H4: Set BOTH interlock deadline & flag atomically on controlExec before safe-OFF!
                        Boolean safeOffOk = controlExec.submit(new Callable<Boolean>() {
                            @Override
                            public Boolean call() {
                                if (!cfg.polarityKnown) return false;
                                otaPendingUntilMonoMs = SystemClock.elapsedRealtime() + OTA_SAFE_OFF_WINDOW_MS;
                                maintenanceSafeOff = true;
                                HardwareHal.RelayResult rr = hal.setRelay0Atomic(cfg.relayInverted);
                                if (rr.confirmedPhysical != null) {
                                    boolean confirmedLogical = cfg.relayInverted ? !rr.confirmedPhysical : rr.confirmedPhysical;
                                    thermostat.confirmRelayState(confirmedLogical, monotonicSec());
                                }
                                if (!rr.writeOk) {
                                    maintenanceSafeOff = false;
                                    otaPendingUntilMonoMs = 0L;
                                }
                                return rr.writeOk;
                            }
                        }).get(5, TimeUnit.SECONDS);
                        if (!Boolean.TRUE.equals(safeOffOk)) {
                            throw new IllegalStateException("Safe-OFF confirmation failed before OTA install");
                        }
                        stagePackageInstallerSession(apk);
                        otaStatus = "Confirm v" + ready.version + " install prompt";
                    } catch (Exception e) {
                        maintenanceSafeOff = false;
                        otaPendingUntilMonoMs = 0L;
                        activeOtaSessionId = -1;
                        otaStatus = "OTA err: " + e.getMessage();
                        otaInFlight.set(false);
                    }
                    publishUiSnapshot();
                }
            });
            if (!queued) {
                otaInFlight.set(false);
                otaStatus = "OTA busy — retry shortly";
                publishUiSnapshot();
            }
            return;
        }
        otaStatus = "Checking signed manifest...";
        publishUiSnapshot();
        boolean queued = safeNetExecute(new Runnable() {
            @Override
            public void run() {
                try {
                    OtaManager.VerifiedManifest m = otaManager.checkForUpdate();
                    if (m.versionCode > OtaManager.CURRENT_VERSION_CODE) {
                        pendingOtaManifest.set(m);
                        otaStatus = "v" + m.version + " ready · Tap to Install";
                    } else {
                        otaStatus = "Up to date (v" + m.version + ")";
                    }
                } catch (Exception e) {
                    otaStatus = "OTA: " + e.getMessage();
                } finally {
                    otaInFlight.set(false);
                }
                publishUiSnapshot();
            }
        });
        if (!queued) {
            otaInFlight.set(false);
            otaStatus = "OTA busy — retry shortly";
            publishUiSnapshot();
        }
    }

    private void stagePackageInstallerSession(File verifiedApk) throws Exception {
        PackageInstaller pi = getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params =
                new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(getPackageName());
        int sessionId = pi.createSession(params);
        activeOtaSessionId = sessionId;
        PackageInstaller.Session session = pi.openSession(sessionId);
        try {
            try (FileInputStream fis = new FileInputStream(verifiedApk);
                 OutputStream os = session.openWrite("hearthos_update.apk", 0, verifiedApk.length())) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = fis.read(buf)) > 0) os.write(buf, 0, n);
                session.fsync(os);
            }
            Intent cb = new Intent(this, OtaInstallReceiver.class);
            cb.setAction(OtaInstallReceiver.ACTION_RESULT);
            PendingIntent piIntent = PendingIntent.getBroadcast(this, sessionId, cb, PendingIntent.FLAG_UPDATE_CURRENT);
            session.commit(piIntent.getIntentSender());
        } catch (Exception e) {
            activeOtaSessionId = -1;
            session.abandon();
            throw e;
        } finally {
            session.close();
        }
    }

    private void persistConfigAsync() {
        opsExec.execute(new Runnable() { @Override public void run() { cfg.saveAtomic(cfgFile); } });
    }

    // ---- Supervised network client lifecycle (all executed on opsExec) ----

    private void reinitHueClient() {
        HueBridgeClient old = hueClient;
        hueClient = null;
        if (old != null) old.stopEventStream();
        lastHueGroups = Collections.emptyList();
        lastHueLights = Collections.emptyList();
        lastHueScenes = Collections.emptyList();
        lastHueMotionSensors = Collections.emptyList();
        if (cfg.hueBridgeIp == null || cfg.hueBridgeIp.isEmpty() || cfg.hueAppKey == null || cfg.hueAppKey.isEmpty()) {
            publishUiSnapshot();
            return;
        }
        try {
            final HueBridgeClient hc = new HueBridgeClient(cfg.hueBridgeIp, cfg.hueAppKey, cfg.hueCertPinSha256);
            hueClient = hc;
            hc.setMotionListener(new HueBridgeClient.MotionListener() {
                @Override
                public void onHueMotionEvent(HueBridgeClient.MotionSensorState sensor, boolean motionDetected) {
                    if (hueClient != hc || !motionDetected || sensor == null) return;
                    String bound = cfg.hueMotionSensorId;
                    if (bound != null && !bound.isEmpty() && bound.equals(sensor.id)) {
                        triggerPresencePeek(cfg.presencePeekSec, "hue:" + sensor.name);
                    }
                }
            });
            hc.startEventStream(new HueBridgeClient.Listener() {
                @Override
                public void onHueStateUpdated(
                        List<HueBridgeClient.GroupState> groups,
                        List<HueBridgeClient.LightState> lights,
                        List<HueBridgeClient.SceneState> scenes) {
                    if (hueClient != hc) return;
                    lastHueGroups = groups;
                    lastHueLights = lights;
                    lastHueScenes = scenes;
                    lastHueMotionSensors = hc.getMotionSensorsSnapshot();
                    huePairStatus = "Connected";
                    publishUiSnapshot();
                }
            });
        } catch (Exception e) {
            huePairStatus = e.getMessage();
            publishUiSnapshot();
        }
    }

    private void reinitCastClient() {
        CastClient old = castClient;
        castClient = null;
        if (old != null) old.stop();
        lastMediaSnap = CastClient.MediaSnapshot.disconnected(cfg.castSpeakerName, cfg.castHost, cfg.castPort);
        if (cfg.castHost == null || cfg.castHost.isEmpty() || !CastClient.isLanIpv4(cfg.castHost)) {
            publishUiSnapshot();
            return;
        }
        try {
            final CastClient cc = new CastClient(cfg.castSpeakerName, cfg.castHost, cfg.castPort);
            castClient = cc;
            cc.start(new CastClient.Listener() {
                @Override
                public void onMediaUpdated(CastClient.MediaSnapshot snapshot) {
                    if (castClient != cc) return;
                    lastMediaSnap = snapshot;
                    publishUiSnapshot();
                }
            });
        } catch (Exception ignored) {
        }
    }

    private void reinitMqttClient() {
        final int myGen = mqttGen.incrementAndGet();
        MqttLocalClient old = mqttClient;
        mqttClient = null;
        if (old != null) old.close();
        safeControlExecute(new Runnable() {
            @Override public void run() { thermostat.clearSensor(ThermostatEngine.SRC_MQTT); }
        });
        if (cfg.mqttHost == null || cfg.mqttHost.isEmpty()) return;
        final String prefix = "hearthos/" + cfg.deviceId;
        final MqttLocalClient mc = new MqttLocalClient(
                cfg.mqttHost, cfg.mqttPort, cfg.deviceId, cfg.mqttUser, cfg.mqttPassword,
                new MqttLocalClient.MessageListener() {
                    @Override
                    public void onMessage(String topic, String payload, boolean retained) {
                        if (retained || mqttGen.get() != myGen) return;
                        final long obsMono = monotonicSec();
                        try {
                            if (topic.equals(prefix + "/thermostat/set_target")) {
                                setTarget(Double.parseDouble(payload.trim()));
                            } else if (topic.equals(prefix + "/thermostat/set_preset")) {
                                selectPreset(payload.trim());
                            } else if (topic.equals(prefix + "/thermostat/set_mode")) {
                                final String m = payload.trim();
                                safeControlExecute(new Runnable() {
                                    @Override public void run() {
                                        if (mqttGen.get() != myGen) return;
                                        if (thermostat.setMode(m)) {
                                            persistConfigAsync();
                                            runControlTickGuarded();
                                        }
                                    }
                                });
                            } else if (topic.equals(prefix + "/external/temperature")) {
                                final double t = Double.parseDouble(payload.trim());
                                safeControlExecute(new Runnable() {
                                    @Override public void run() {
                                        if (mqttGen.get() != myGen) return;
                                        if (thermostat.updateSensor(ThermostatEngine.SRC_MQTT, t, obsMono, monotonicSec())) {
                                            runControlTickGuarded();
                                        }
                                    }
                                });
                            } else if (topic.equals(prefix + "/external/outdoor_temp")) {
                                final double ot = Double.parseDouble(payload.trim());
                                safeControlExecute(new Runnable() {
                                    @Override public void run() {
                                        if (mqttGen.get() != myGen) return;
                                        if (thermostat.updateOutdoorTemp(ot, monotonicSec())) {
                                            runControlTickGuarded();
                                        }
                                    }
                                });
                            } else if (topic.equals(prefix + "/presence")) {
                                String raw = payload == null ? "" : payload.trim().toLowerCase(java.util.Locale.US);
                                if ("1".equals(raw) || "on".equals(raw) || "true".equals(raw)
                                        || "motion".equals(raw) || "peek".equals(raw) || raw.contains("\"peek\"")) {
                                    triggerPresencePeek(cfg.presencePeekSec, "mqtt");
                                }
                            }
                        } catch (Exception ignored) {
                        }
                    }
                });
        mc.configureDiscovery(cfg.deviceId, cfg.roomName, cfg.coolingInstalled);
        mqttClient = mc;
        mc.startSupervised();
    }

    private LocalApiServer.Handler buildApiHandler() {
        return new LocalApiServer.Handler() {
            @Override public String getApiToken() { return cfg.apiToken; }

            @Override
            public JSONObject getHealthJson() {
                ThermostatEngine.Decision d = thermostat.getLastDecision();
                boolean hasSensor = d.currentTempC != null;
                boolean fault = hasAnyActuatorOrControlFault();
                long ticks = controlTicks.get();
                long lastGood = lastGoodTickMonoMs.get();
                long tickAgeSec = lastGood > 0L ? Math.max(0L, (SystemClock.elapsedRealtime() - lastGood) / 1000L) : 999999L;
                boolean ready = ticks >= 1L && tickAgeSec <= 15L && !fault && !cfg.configCorrupt && hasSensor;
                JSONObject h = new JSONObject();
                try {
                    h.put("ok", true);
                    h.put("ready", ready);
                    h.put("version", OtaManager.CURRENT_VERSION);
                    h.put("version_code", OtaManager.CURRENT_VERSION_CODE);
                    h.put("control_ticks", ticks);
                    h.put("last_tick_age_sec", tickAgeSec);
                    h.put("actuator_fault", fault);
                    h.put("config_corrupt", cfg.configCorrupt);
                    h.put("has_sensor", hasSensor);
                    h.put("relay0_confirmed", hal.readRelay0Confirmed());
                } catch (Exception ignored) {
                }
                return h;
            }

            @Override
            public JSONObject getStateJson() {
                ThermostatEngine.Decision d = thermostat.getLastDecision();
                Boolean phys = hal.readRelay0Confirmed();
                Boolean logical = (phys != null && cfg.polarityKnown) ? (cfg.relayInverted ? !phys : phys) : null;
                JSONObject j = new JSONObject();
                try {
                    j.put("version", OtaManager.CURRENT_VERSION);
                    j.put("room", cfg.roomName);
                    j.put("mode", cfg.mode);
                    j.put("preset", cfg.preset);
                    j.put("cooling_installed", cfg.coolingInstalled);
                    j.put("target_c", d.activeTargetC);
                    j.put("configured_target_c", cfg.targetC);
                    j.put("current_temp_c", d.currentTempC);
                    j.put("active_sensor", d.activeSensor);
                    j.put("state", d.state);
                    j.put("overtemp_latched", d.overtempLatched);
                    j.put("sensor_disagreement", d.sensorDisagreement);
                    j.put("relay0_requested", d.relayOn);
                    j.put("relay0_confirmed", phys);
                    j.put("relay0_confirmed_logical", logical);
                    j.put("actuator_fault", hasAnyActuatorOrControlFault());
                    j.put("config_corrupt", cfg.configCorrupt);
                    j.put("sht3x_raw_c", Double.isNaN(lastShtRaw) ? JSONObject.NULL : lastShtRaw);
                    j.put("sht3x_comp_c", Double.isNaN(lastShtComp) ? JSONObject.NULL : lastShtComp);
                    j.put("humidity_pct", Double.isNaN(lastHumidity) ? JSONObject.NULL : lastHumidity);
                    j.put("lux", Float.isNaN(lastLux) ? JSONObject.NULL : lastLux);
                    j.put("cpu_temp_c", Double.isNaN(lastCpuC) ? JSONObject.NULL : lastCpuC);
                    j.put("night_sleep", sleeping);
                    j.put("screen_off", screenOff);
                    j.put("backlight", hal.getBacklight());
                    j.put("sleep_timeout_sec", cfg.sleepTimeoutSec);
                    j.put("screen_off_timeout_sec", cfg.screenOffTimeoutSec);
                    j.put("proximity_wake_enabled", cfg.proximityWakeEnabled);
                    j.put("proximity_sensor_present", proximitySensor != null);
                    j.put("proximity_value", Float.isNaN(lastProximityValue) ? JSONObject.NULL : lastProximityValue);
                    j.put("proximity_max_range", proximityMaxRange);
                    j.put("proximity_transitions", proximityTransitions.get());
                    j.put("night_hours_enabled", cfg.nightHoursEnabled);
                    j.put("night_start", HearthConfig.formatMinute(cfg.nightStartMinute));
                    j.put("night_end", HearthConfig.formatMinute(cfg.nightEndMinute));
                    j.put("in_night_hours", inNightHours);
                    j.put("work_start", HearthConfig.formatMinute(cfg.workStartMinute));
                    j.put("work_end", HearthConfig.formatMinute(cfg.workEndMinute));
                    j.put("work_target_c", cfg.workTargetC);
                    j.put("fallback_target_c", cfg.fallbackTargetC);
                    j.put("weekend_work_enabled", cfg.weekendWorkEnabled);
                    j.put("learned_heat_rate_c_per_hr", cfg.learnedHeatRateCPerHr);
                    j.put("learned_lag_min", cfg.learnedLagMin);
                    j.put("learned_base_cool_rate_c_per_hr", cfg.learnedBaseCoolRateCPerHr);
                    double rc = thermostat.getRecentCoolRateCPerHr();
                    j.put("recent_cool_rate_c_per_hr", Double.isNaN(rc) ? JSONObject.NULL : rc);
                    long nowM = monotonicSec();
                    Double outT = thermostat.getFreshOutdoorTempC(nowM);
                    j.put("outdoor_temp_c", outT == null ? JSONObject.NULL : outT);
                    j.put("effective_heat_rate_c_per_hr", thermostat.computeEffectiveHeatRateCPerHr(nowM));
                    j.put("early_start_enabled", cfg.earlyStartEnabled);
                    j.put("early_start_active", d.earlyStartActive);
                    j.put("open_window_enabled", cfg.openWindowEnabled);
                    j.put("open_window_paused", d.openWindowPaused);
                    j.put("hue_bridge_ip", cfg.hueBridgeIp);
                    j.put("discovered_hue_ip", discoveredHueIp);
                    JSONArray hbArr = new JSONArray();
                    for (SharedNsdCoordinator.HueBridgeInfo hb : lastHueBridges) {
                        hbArr.put(new JSONObject().put("ip", hb.ip).put("name", hb.name));
                    }
                    j.put("discovered_hue_bridges", hbArr);
                    j.put("hue_paired", !cfg.hueAppKey.isEmpty());
                    j.put("hue_primary_group_id", cfg.huePrimaryGroupId);
                    JSONArray hgArr = new JSONArray();
                    for (HueBridgeClient.GroupState g : lastHueGroups) {
                        JSONArray lidArr = new JSONArray();
                        for (String lid : g.lightIds) lidArr.put(lid);
                        hgArr.put(new JSONObject()
                                .put("id", g.groupId)
                                .put("resource_id", g.resourceId)
                                .put("name", g.name)
                                .put("is_zone", g.isZone)
                                .put("on", g.on)
                                .put("brightness", g.brightness)
                                .put("light_ids", lidArr));
                    }
                    j.put("hue_groups", hgArr);
                    JSONArray hlArr = new JSONArray();
                    for (HueBridgeClient.LightState l : lastHueLights) {
                        hlArr.put(new JSONObject()
                                .put("id", l.id)
                                .put("name", l.name)
                                .put("on", l.on)
                                .put("brightness", l.brightness)
                                .put("mirek", l.mirek));
                    }
                    j.put("hue_lights", hlArr);
                    JSONArray hsArr = new JSONArray();
                    for (HueBridgeClient.SceneState sc : lastHueScenes) {
                        hsArr.put(new JSONObject()
                                .put("id", sc.id)
                                .put("name", sc.name)
                                .put("active", sc.active)
                                .put("group_rid", sc.groupRid));
                    }
                    j.put("hue_scenes", hsArr);
                    JSONArray bleArr = new JSONArray();
                    for (BleBthomeScanner.DiscoveredSensor s : bleScanner.getDiscoveredSensors()) {
                        bleArr.put(new JSONObject()
                                .put("mac", s.mac)
                                .put("temp_c", s.temperatureC)
                                .put("humidity_pct", s.humidityPct)
                                .put("battery_pct", s.batteryPct)
                                .put("rssi", s.rssi));
                    }
                    j.put("ble_sensors", bleArr);
                    JSONArray spkArr = new JSONArray();
                    for (CastClient.SpeakerInfo sp : lastCastSpeakers) {
                        spkArr.put(new JSONObject()
                                .put("name", sp.name)
                                .put("model", sp.model)
                                .put("host", sp.host)
                                .put("port", sp.port)
                                .put("stable_id", sp.stableId));
                    }
                    j.put("cast_speakers", spkArr);
                    j.put("media", lastMediaSnap.toJson());
                    j.put("play_request", new JSONObject()
                            .put("seq", playRequestSeq.get())
                            .put("prompt", lastPlayRequestPrompt)
                            .put("speaker", lastPlayRequestSpeaker)
                            .put("wall_sec", lastPlayRequestWallSec));
                    j.put("ota_status", otaStatus);
                    j.put("ota_update_ready", pendingOtaManifest.get() != null);
                    j.put("ota_silent_capable", hasSilentOtaPermission());
                    j.put("ota_auto_check", cfg.otaAutoCheck);
                    j.put("ota_auto_install", cfg.otaAutoInstall);
                    j.put("ota_check_hour", cfg.otaCheckHour);
                    j.put("media_tab_mode", cfg.mediaTabMode);
                    j.put("camera", buildCameraStatusJson());
                    j.put("heating_sync", buildHeatingSyncJson(d));
                    j.put("hue_motion_sensor_id", cfg.hueMotionSensorId);
                    j.put("presence_peek_sec", cfg.presencePeekSec);
                    j.put("presence_wake_count", presenceWakeCount.get());
                    j.put("last_presence_source", lastPresenceSource);
                    j.put("hue_motion_sensors", buildHueMotionSensorsJson());
                    j.put("adb_wifi", buildAdbWifiStatusJson(false));
                    j.put("memory", buildMemoryStatsJson());
                } catch (Exception ignored) {
                }
                return j;
            }

            @Override public JSONObject getRedactedConfigJson() { return cfg.toPublicRedactedJson(); }

            @Override
            public boolean onUpdateConfig(final JSONObject patch) {
                // M25: Validate fields upfront before submitting to opsExec
                if (patch.has("bleSensorMac")) {
                    String mac = patch.optString("bleSensorMac", "").trim();
                    if (!mac.isEmpty() && !mac.matches("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$")) return false;
                }
                if (patch.has("castHost")) {
                    String ch = patch.optString("castHost", "").trim();
                    if (!ch.isEmpty() && !CastClient.isLanIpv4(ch)) return false;
                }
                try {
                    Future<Boolean> f = opsExec.submit(new Callable<Boolean>() {
                        @Override
                        public Boolean call() {
                            if (cfg.configCorrupt) return false;
                            boolean hueChanged = false, mqttChanged = false, castChanged = false;
                            if (patch.has("roomName")) {
                                String rn = patch.optString("roomName", "").trim();
                                if (!rn.isEmpty() && rn.length() <= 40 && !rn.equals(cfg.roomName)) {
                                    cfg.roomName = rn;
                                    mqttChanged = !cfg.mqttHost.isEmpty(); // M16: refresh HA discovery on rename
                                }
                            }
                            if (patch.has("hueBridgeIp")) {
                                String newIp = patch.optString("hueBridgeIp", "").trim();
                                if (!newIp.equals(cfg.hueBridgeIp)) {
                                    huePairGen.incrementAndGet();
                                    cfg.hueBridgeIp = newIp;
                                    cfg.hueAppKey = "";
                                    cfg.hueCertPinSha256 = "";
                                    hueChanged = true;
                                }
                            }
                            if (patch.has("hueAppKey")) {
                                String newKey = patch.optString("hueAppKey", "").trim();
                                if (newKey.length() <= 128 && !newKey.equals(cfg.hueAppKey)) {
                                    cfg.hueAppKey = newKey;
                                    hueChanged = true;
                                }
                            }
                            if (patch.has("huePrimaryGroupId")) {
                                String gid = patch.optString("huePrimaryGroupId", "").trim();
                                if (gid.length() <= 64) cfg.huePrimaryGroupId = gid;
                            }
                            if (patch.has("hueMotionSensorId")) {
                                String mid = patch.optString("hueMotionSensorId", "").trim();
                                if (mid.isEmpty()) {
                                    cfg.hueMotionSensorId = "";
                                } else if (mid.length() <= 64) {
                                    // Match by exact UUID or friendly name of a discovered Hue Motion sensor
                                    String resolved = mid;
                                    for (HueBridgeClient.MotionSensorState ms : lastHueMotionSensors) {
                                        if (ms.id.equals(mid) || ms.name.equalsIgnoreCase(mid)) {
                                            resolved = ms.id;
                                            break;
                                        }
                                    }
                                    cfg.hueMotionSensorId = resolved;
                                }
                            }
                            if (patch.has("presencePeekSec")) {
                                int ps = patch.optInt("presencePeekSec", cfg.presencePeekSec);
                                if (ps >= 10 && ps <= 300) cfg.presencePeekSec = ps;
                            }
                            if (patch.has("hysteresisC")) {
                                double h = patch.optDouble("hysteresisC", cfg.hysteresisC);
                                if (HearthConfig.isFiniteInRange(h, 0.1, 2.0)) cfg.hysteresisC = h;
                            }
                            if (patch.has("sleepTimeoutSec")) {
                                int st = patch.optInt("sleepTimeoutSec", cfg.sleepTimeoutSec);
                                if (st >= 10 && st <= 3600) cfg.sleepTimeoutSec = st;
                            }
                            if (patch.has("screenOffTimeoutSec")) {
                                int so = patch.optInt("screenOffTimeoutSec", cfg.screenOffTimeoutSec);
                                if (so >= 30 && so <= 7200) cfg.screenOffTimeoutSec = so;
                            }
                            if (patch.has("dimBrightness")) {
                                int db = patch.optInt("dimBrightness", cfg.dimBrightness);
                                if (db >= 1 && db <= 80) cfg.dimBrightness = db;
                            }
                            if (patch.has("proximityWakeEnabled")) {
                                cfg.proximityWakeEnabled = patch.optBoolean("proximityWakeEnabled", cfg.proximityWakeEnabled);
                                if (!cfg.proximityWakeEnabled) proximityPeekUntilMonoMs = 0L;
                                syncProximityRegistration();
                            }
                            if (patch.has("activeBrightness")) {
                                int ab = patch.optInt("activeBrightness", cfg.activeBrightness);
                                if (ab >= 10 && ab <= 255) {
                                    cfg.activeBrightness = ab;
                                    if (!sleeping) hal.setBacklight(ab);
                                }
                            }
                            if (patch.has("nightBrightness")) {
                                int nb = patch.optInt("nightBrightness", cfg.nightBrightness);
                                if (nb >= 0 && nb <= 40) cfg.nightBrightness = nb;
                            }
                            if (patch.has("nightHoursEnabled")) {
                                cfg.nightHoursEnabled = patch.optBoolean("nightHoursEnabled", cfg.nightHoursEnabled);
                            }
                            if (patch.has("nightStart")) {
                                cfg.nightStartMinute = HearthConfig.parseMinute(patch.optString("nightStart", ""), cfg.nightStartMinute);
                            }
                            if (patch.has("nightStartMinute")) {
                                int m = patch.optInt("nightStartMinute", cfg.nightStartMinute);
                                if (m >= 0 && m <= 1439) cfg.nightStartMinute = m;
                            }
                            if (patch.has("nightEnd")) {
                                cfg.nightEndMinute = HearthConfig.parseMinute(patch.optString("nightEnd", ""), cfg.nightEndMinute);
                            }
                            if (patch.has("nightEndMinute")) {
                                int m = patch.optInt("nightEndMinute", cfg.nightEndMinute);
                                if (m >= 0 && m <= 1439) cfg.nightEndMinute = m;
                            }
                            if (patch.has("nightHoursBacklight")) {
                                int nb = patch.optInt("nightHoursBacklight", cfg.nightHoursBacklight);
                                if (nb >= 0 && nb <= 20) cfg.nightHoursBacklight = nb;
                            }
                            if (patch.has("workStart")) {
                                cfg.workStartMinute = HearthConfig.parseMinute(patch.optString("workStart", ""), cfg.workStartMinute);
                            }
                            if (patch.has("workStartMinute")) {
                                int m = patch.optInt("workStartMinute", cfg.workStartMinute);
                                if (m >= 0 && m <= 1439) cfg.workStartMinute = m;
                            }
                            if (patch.has("workEnd")) {
                                cfg.workEndMinute = HearthConfig.parseMinute(patch.optString("workEnd", ""), cfg.workEndMinute);
                            }
                            if (patch.has("workEndMinute")) {
                                int m = patch.optInt("workEndMinute", cfg.workEndMinute);
                                if (m >= 0 && m <= 1439) cfg.workEndMinute = m;
                            }
                            if (patch.has("workTargetC")) {
                                double wt = patch.optDouble("workTargetC", cfg.workTargetC);
                                if (HearthConfig.isFiniteInRange(wt, 5.0, 30.0)) cfg.workTargetC = Math.round(wt * 2.0) / 2.0;
                            }
                            if (patch.has("fallbackTargetC")) {
                                double ft = patch.optDouble("fallbackTargetC", cfg.fallbackTargetC);
                                if (HearthConfig.isFiniteInRange(ft, 5.0, 30.0)) cfg.fallbackTargetC = Math.round(ft * 2.0) / 2.0;
                            }
                            if (patch.has("weekendWorkEnabled")) {
                                cfg.weekendWorkEnabled = patch.optBoolean("weekendWorkEnabled", cfg.weekendWorkEnabled);
                            }
                            if (patch.has("earlyStartEnabled")) {
                                cfg.earlyStartEnabled = patch.optBoolean("earlyStartEnabled", cfg.earlyStartEnabled);
                            }
                            if (patch.has("earlyStartMaxLeadMin")) {
                                int ml = patch.optInt("earlyStartMaxLeadMin", cfg.earlyStartMaxLeadMin);
                                if (ml >= 15 && ml <= 240) cfg.earlyStartMaxLeadMin = ml;
                            }
                            if (patch.has("openWindowEnabled")) {
                                cfg.openWindowEnabled = patch.optBoolean("openWindowEnabled", cfg.openWindowEnabled);
                            }
                            if (patch.has("openWindowDropC")) {
                                double dc = patch.optDouble("openWindowDropC", cfg.openWindowDropC);
                                if (HearthConfig.isFiniteInRange(dc, 0.5, 4.0)) cfg.openWindowDropC = dc;
                            }
                            boolean syncChanged = false;
                            if (patch.has("heatingSyncGroup")) {
                                String sg = ZoneSyncClient.normalizeGroup(patch.optString("heatingSyncGroup", ""));
                                if (!sg.equals(cfg.heatingSyncGroup)) {
                                    cfg.heatingSyncGroup = sg;
                                    syncChanged = true;
                                }
                            }
                            if (patch.optBoolean("clearHeatingSyncKey", false)) {
                                cfg.heatingSyncKey = "";
                                syncChanged = true;
                            } else if (patch.has("heatingSyncKey")) {
                                String sk = patch.optString("heatingSyncKey", "").trim();
                                if (sk.length() <= 128 && !sk.equals(cfg.heatingSyncKey)) {
                                    cfg.heatingSyncKey = sk;
                                    syncChanged = true;
                                }
                            }
                            if (patch.has("heatingSyncPreHeatMin")) {
                                int pm = Math.max(0, Math.min(60, patch.optInt("heatingSyncPreHeatMin", cfg.heatingSyncPreHeatMin)));
                                cfg.heatingSyncPreHeatMin = pm;
                            }
                            if (patch.has("ecoTargetC")) {
                                double et = patch.optDouble("ecoTargetC", cfg.ecoTargetC);
                                if (HearthConfig.isFiniteInRange(et, 5.0, 28.0)) cfg.ecoTargetC = Math.round(et * 2.0) / 2.0;
                            }
                            if (patch.has("awayTargetC")) {
                                double at = patch.optDouble("awayTargetC", cfg.awayTargetC);
                                if (HearthConfig.isFiniteInRange(at, 5.0, 25.0)) cfg.awayTargetC = Math.round(at * 2.0) / 2.0;
                            }
                            if (patch.has("tempOffsetC")) {
                                double off = patch.optDouble("tempOffsetC", cfg.tempOffsetC);
                                if (HearthConfig.isFiniteInRange(off, -5.0, 5.0)) cfg.tempOffsetC = Math.round(off * 10.0) / 10.0;
                            }
                            if (patch.has("otaAutoCheck")) {
                                cfg.otaAutoCheck = patch.optBoolean("otaAutoCheck", cfg.otaAutoCheck);
                            }
                            if (patch.has("otaAutoInstall")) {
                                cfg.otaAutoInstall = patch.optBoolean("otaAutoInstall", cfg.otaAutoInstall);
                            }
                            if (patch.has("otaCheckHour")) {
                                int oh = patch.optInt("otaCheckHour", cfg.otaCheckHour);
                                if (oh >= 0 && oh <= 23) cfg.otaCheckHour = oh;
                            }
                            if (patch.optBoolean("wake", false)) {
                                wakeFromSleep();
                            }
                            if (patch.optBoolean("return_home", false)) {
                                returnToPanel();
                            }
                            if (patch.has("otaManifestUrl")) {
                                String mu = patch.optString("otaManifestUrl", "").trim();
                                if (!mu.isEmpty() && mu.length() <= 512) {
                                    try {
                                        OtaManager.validateOtaUrl(mu);
                                        cfg.otaManifestUrl = mu;
                                    } catch (Exception ignored) {
                                    }
                                }
                            }
                            if (patch.has("musicWebhookUrl")) {
                                String wu = patch.optString("musicWebhookUrl", "").trim();
                                if (wu.isEmpty() || (wu.length() <= 256 && isAllowedLanWebhookUrl(wu))) {
                                    cfg.musicWebhookUrl = wu;
                                }
                            }
                            if (patch.has("musicWebhookToken")) {
                                String wt = patch.optString("musicWebhookToken", "").trim();
                                if (wt.length() <= 256) cfg.musicWebhookToken = wt;
                            }
                            if (patch.has("castDefaultStreamUrl")) {
                                String su = patch.optString("castDefaultStreamUrl", "").trim();
                                if (su.isEmpty() || (su.length() <= 512 && (su.startsWith("http://") || su.startsWith("https://")))) {
                                    cfg.castDefaultStreamUrl = su;
                                }
                            }
                            if (patch.has("bleSensorMac")) {
                                bindBleSensor(patch.optString("bleSensorMac", "").trim());
                            }
                            if (patch.has("mqttHost")) {
                                String newHost = patch.optString("mqttHost", "").trim();
                                if (newHost.length() <= 128 && !newHost.equals(cfg.mqttHost)) {
                                    cfg.mqttHost = newHost;
                                    cfg.mqttUser = "";
                                    cfg.mqttPassword = "";
                                    mqttChanged = true;
                                }
                            }
                            if (patch.has("mqttPort")) {
                                int mp = Math.max(1, Math.min(65535, patch.optInt("mqttPort", cfg.mqttPort)));
                                if (mp != cfg.mqttPort) { cfg.mqttPort = mp; mqttChanged = true; }
                            }
                            if (patch.has("mqttUser")) {
                                String u = patch.optString("mqttUser", "").trim();
                                if (u.length() <= 64 && !u.equals(cfg.mqttUser)) { cfg.mqttUser = u; mqttChanged = true; }
                            }
                            if (patch.has("mqttPassword")) {
                                String pw = patch.optString("mqttPassword", "");
                                if (pw.length() <= 128 && !pw.equals(cfg.mqttPassword)) { cfg.mqttPassword = pw; mqttChanged = true; }
                            }
                            if (patch.has("castHost")) {
                                String newCast = patch.optString("castHost", "").trim();
                                boolean hostChanged = !newCast.equals(cfg.castHost);
                                cfg.castHost = newCast;
                                if (newCast.isEmpty()) cfg.castStableId = "";
                                if (patch.has("castPort")) {
                                    int cp = Math.max(1, Math.min(65535, patch.optInt("castPort", cfg.castPort)));
                                    if (cp != cfg.castPort) { cfg.castPort = cp; castChanged = true; }
                                } else if (hostChanged) {
                                    cfg.castPort = 8009;
                                }
                                if (patch.has("castSpeakerName")) {
                                    String nm = patch.optString("castSpeakerName", "").trim();
                                    cfg.castSpeakerName = nm.length() > 48 ? nm.substring(0, 48) : nm;
                                }
                                if (patch.has("castStableId")) {
                                    String sid = patch.optString("castStableId", "").trim();
                                    cfg.castStableId = sid.length() > 64 ? sid.substring(0, 64) : sid;
                                }
                                if (hostChanged) castChanged = true;
                                rememberConfiguredCastSpeaker();
                            }
                            if (patch.has("castPresets")) {
                                String cp = patch.optString("castPresets", "").trim();
                                if (cp.length() <= 120) cfg.castPresets = cp;
                            }
                            boolean cameraChanged = false;
                            if (patch.has("mediaTabMode")) {
                                String mm = patch.optString("mediaTabMode", "audio").trim().toLowerCase(java.util.Locale.US);
                                String norm = "camera".equals(mm) ? "camera" : "audio";
                                if (!norm.equals(cfg.mediaTabMode)) {
                                    cfg.mediaTabMode = norm;
                                    if (!"camera".equals(norm)) cameraRingUntilMonoMs = 0L;
                                    cameraChanged = true;
                                }
                            }
                            if (patch.has("cameraName")) {
                                String cn = patch.optString("cameraName", "Doorbell").trim();
                                if (!cn.isEmpty()) {
                                    cfg.cameraName = cn.length() > 32 ? cn.substring(0, 32) : cn;
                                }
                            }
                            if (patch.has("cameraStreamUrl")) {
                                String su = patch.optString("cameraStreamUrl", "").trim();
                                if (su.isEmpty() || CameraStreamClient.isAllowedLanCameraUrl(su)) {
                                    if (!su.equals(cfg.cameraStreamUrl)) {
                                        cfg.cameraStreamUrl = su;
                                        cameraChanged = true;
                                    }
                                }
                            }
                            if (patch.has("cameraSnapshotUrl")) {
                                String sn = patch.optString("cameraSnapshotUrl", "").trim();
                                if (sn.isEmpty() || CameraStreamClient.isAllowedLanCameraUrl(sn)) {
                                    if (!sn.equals(cfg.cameraSnapshotUrl)) {
                                        cfg.cameraSnapshotUrl = sn;
                                        cameraChanged = true;
                                    }
                                }
                            }
                            if (patch.optBoolean("clearCameraAuth", false)) {
                                cfg.cameraAuthHeader = "";
                                cameraChanged = true;
                            } else if (patch.has("cameraAuthHeader")) {
                                String ah = patch.optString("cameraAuthHeader", "").trim();
                                if (ah.length() <= 512 && !ah.equals(cfg.cameraAuthHeader)) {
                                    cfg.cameraAuthHeader = ah;
                                    cameraChanged = true;
                                }
                            }
                            if (patch.has("cameraRefreshMs")) {
                                int rms = Math.max(350, Math.min(10000, patch.optInt("cameraRefreshMs", cfg.cameraRefreshMs)));
                                if (rms != cfg.cameraRefreshMs) {
                                    cfg.cameraRefreshMs = rms;
                                    cameraChanged = true;
                                }
                            }
                            if (patch.has("cameraCropMode")) {
                                String cm = patch.optString("cameraCropMode", "fill").trim().toLowerCase(java.util.Locale.US);
                                cfg.cameraCropMode = "fit".equals(cm) ? "fit" : "fill";
                            }
                            if (patch.has("haBaseUrl")) {
                                String hu = patch.optString("haBaseUrl", "").trim();
                                if (hu.isEmpty() || CameraStreamClient.isAllowedLanCameraUrl(hu)) {
                                    if (!hu.equals(cfg.haBaseUrl)) {
                                        cfg.haBaseUrl = hu;
                                        cameraChanged = true;
                                    }
                                }
                            }
                            if (patch.optBoolean("clearHaToken", false)) {
                                cfg.haToken = "";
                                cameraChanged = true;
                            } else if (patch.has("haToken")) {
                                String ht = patch.optString("haToken", "").trim();
                                if (ht.length() <= 512 && !ht.equals(cfg.haToken)) {
                                    cfg.haToken = ht;
                                    cameraChanged = true;
                                }
                            }
                            if (patch.has("cameraProfiles")) {
                                JSONArray rawArr = patch.optJSONArray("cameraProfiles");
                                JSONArray sanitized = new JSONArray();
                                if (rawArr != null) {
                                    for (int i = 0; i < rawArr.length() && sanitized.length() < 8; i++) {
                                        JSONObject p = rawArr.optJSONObject(i);
                                        if (p == null) continue;
                                        String su = p.optString("streamUrl", "").trim();
                                        String sn = p.optString("snapshotUrl", "").trim();
                                        if (!su.isEmpty() && !CameraStreamClient.isAllowedLanCameraUrl(su)) su = "";
                                        if (!sn.isEmpty() && !CameraStreamClient.isAllowedLanCameraUrl(sn)) sn = "";
                                        if (su.isEmpty() && sn.isEmpty()) continue;
                                        String nm = p.optString("name", "").trim();
                                        if (nm.isEmpty()) nm = "Camera " + (sanitized.length() + 1);
                                        if (nm.length() > 32) nm = nm.substring(0, 32);
                                        String eid = p.optString("entityId", "").trim();
                                        if (eid.length() > 120) eid = eid.substring(0, 120);
                                        try {
                                            JSONObject item = new JSONObject();
                                            item.put("name", nm);
                                            item.put("entityId", eid);
                                            item.put("streamUrl", su);
                                            item.put("snapshotUrl", sn);
                                            sanitized.put(item);
                                        } catch (Exception ignored) {
                                        }
                                    }
                                }
                                cfg.cameraProfilesJson = sanitized.toString();
                                if (sanitized.length() > 0) {
                                    if (cfg.activeCameraIdx >= sanitized.length()) cfg.activeCameraIdx = 0;
                                    JSONObject activeObj = sanitized.optJSONObject(cfg.activeCameraIdx);
                                    if (activeObj != null) {
                                        cfg.cameraName = activeObj.optString("name", cfg.cameraName);
                                        cfg.cameraStreamUrl = activeObj.optString("streamUrl", "");
                                        cfg.cameraSnapshotUrl = activeObj.optString("snapshotUrl", "");
                                    }
                                }
                                latestCameraBitmap.set(null);
                                cameraChanged = true;
                            }
                            if (patch.has("activeCameraIdx")) {
                                List<CameraProfile> list = resolveCameraProfiles();
                                int idx = patch.optInt("activeCameraIdx", cfg.activeCameraIdx);
                                if (!list.isEmpty() && idx >= 0 && idx < list.size() && idx != cfg.activeCameraIdx) {
                                    CameraProfile chosen = list.get(idx);
                                    cfg.activeCameraIdx = idx;
                                    cfg.cameraName = chosen.name;
                                    cfg.cameraStreamUrl = chosen.streamUrl;
                                    cfg.cameraSnapshotUrl = chosen.snapshotUrl;
                                    latestCameraBitmap.set(null);
                                    cameraChanged = true;
                                }
                            }
                            boolean saved = cfg.saveAtomic(cfgFile);
                            if (hueChanged) reinitHueClient();
                            if (mqttChanged) reinitMqttClient();
                            if (castChanged) reinitCastClient();
                            if (cameraChanged) reinitCameraClient();
                            if (syncChanged) reinitZoneSyncClient();
                            publishUiSnapshot();
                            return saved;
                        }
                    });
                    return Boolean.TRUE.equals(f.get(3, TimeUnit.SECONDS));
                } catch (Exception e) {
                    return false;
                }
            }

            @Override
            public String onPairHue(String bridgeIp) throws Exception {
                final List<String> candidates = collectHueBridgeCandidates(bridgeIp);
                if (candidates.isEmpty()) throw new IllegalStateException("No Hue Bridge IP configured or discovered");
                final int gen = huePairGen.incrementAndGet();
                String winIp = null;
                String winKey = null;
                String winPin = "";
                Exception lastEx = null;
                for (String ip : candidates) {
                    try {
                        HueBridgeClient client = new HueBridgeClient(ip, "", "");
                        winKey = client.pairWithBridge();
                        winPin = client.getPinnedCertSha256();
                        winIp = ip;
                        break;
                    } catch (Exception e) {
                        lastEx = e;
                    }
                }
                if (winIp == null || winKey == null) {
                    throw new IllegalStateException("Failed pairing with " + joinStrings(candidates, ", ")
                            + ": " + (lastEx != null ? lastEx.getMessage() : "link button not pressed"));
                }
                final String finalIp = winIp;
                final String finalKey = winKey;
                final String finalPin = winPin;
                opsExec.submit(new Runnable() {
                    @Override public void run() {
                        if (huePairGen.get() != gen) return;
                        cfg.hueBridgeIp = finalIp;
                        cfg.hueAppKey = finalKey;
                        cfg.hueCertPinSha256 = finalPin;
                        cfg.saveAtomic(cfgFile);
                        huePairStatus = "Paired with " + finalIp;
                        reinitHueClient();
                    }
                }).get(3, TimeUnit.SECONDS);
                return finalKey;
            }

            @Override
            public boolean onApplyThermostatPatch(final JSONObject patch) {
                final boolean hasTarget = patch.has("target_c");
                final boolean hasDelta = patch.has("delta_c");
                final boolean hasPreset = patch.has("preset");
                final boolean hasMode = patch.has("mode");
                final boolean resetOvertemp = patch.optBoolean("reset_overtemp", false);
                final double targetVal = hasTarget ? patch.optDouble("target_c", Double.NaN) : Double.NaN;
                final double deltaVal = hasDelta ? patch.optDouble("delta_c", Double.NaN) : Double.NaN;
                final String presetVal = hasPreset ? patch.optString("preset", "") : "";
                final String modeVal = hasMode ? patch.optString("mode", "") : "";

                if (hasTarget && !HearthConfig.isFiniteInRange(targetVal, 5.0, 30.0)) return false;
                if (hasDelta && !HearthConfig.isFiniteInRange(deltaVal, -10.0, 10.0)) return false;
                if (hasPreset && !("schedule".equals(presetVal) || "manual".equals(presetVal)
                        || "eco".equals(presetVal) || "away".equals(presetVal) || "boost".equals(presetVal))) return false;
                if (hasMode && !("heat".equals(modeVal) || "off".equals(modeVal)
                        || ("cool".equals(modeVal) && cfg.coolingInstalled))) return false;

                try {
                    return Boolean.TRUE.equals(controlExec.submit(new Callable<Boolean>() {
                        @Override public Boolean call() {
                            if (resetOvertemp && !thermostat.resetOvertempManual(monotonicSec())) {
                                return false;
                            }
                            if (hasTarget) thermostat.setTarget(targetVal);
                            if (hasDelta) thermostat.deltaEffectiveTarget(deltaVal);
                            if (hasPreset) thermostat.setPreset(presetVal, monotonicSec());
                            if (hasMode) thermostat.setMode(modeVal);
                            persistConfigAsync();
                            runControlTickGuarded();
                            return true;
                        }
                    }).get(2, TimeUnit.SECONDS));
                } catch (Exception e) {
                    return false;
                }
            }

            @Override
            public boolean onExternalTemp(final double tempC) {
                if (!HearthConfig.isFiniteInRange(tempC, -40.0, 85.0)) return false;
                final long obsMono = monotonicSec();
                try {
                    return Boolean.TRUE.equals(controlExec.submit(new Callable<Boolean>() {
                        @Override public Boolean call() {
                            boolean ok = thermostat.updateSensor(
                                    ThermostatEngine.SRC_HTTP, tempC, obsMono, monotonicSec(), ThermostatEngine.SRC_HTTP);
                            if (ok) runControlTickGuarded();
                            return ok;
                        }
                    }).get(2, TimeUnit.SECONDS));
                } catch (Exception e) {
                    return false;
                }
            }

            @Override
            public boolean onOutdoorTemp(final double tempC) {
                if (!HearthConfig.isFiniteInRange(tempC, -50.0, 60.0)) return false;
                try {
                    return Boolean.TRUE.equals(controlExec.submit(new Callable<Boolean>() {
                        @Override public Boolean call() {
                            boolean ok = thermostat.updateOutdoorTemp(tempC, monotonicSec());
                            if (ok) runControlTickGuarded();
                            return ok;
                        }
                    }).get(2, TimeUnit.SECONDS));
                } catch (Exception e) {
                    return false;
                }
            }

            @Override
            public boolean onMediaCommand(final JSONObject cmd) {
                String action = cmd.optString("action", "");
                if ("play_pause".equals(action)) return castPlayPause();
                if ("next".equals(action)) return castNext();
                if ("prev".equals(action)) return castPrev();
                if ("stop".equals(action)) return castStop();
                if ("mute".equals(action)) return castToggleMute();
                if ("volume".equals(action)) {
                    double v = cmd.optDouble("level", Double.NaN);
                    return HearthConfig.isFiniteInRange(v, 0.0, 1.0) && castVolume((float) v);
                }
                if ("select".equals(action)) {
                    String host = cmd.optString("host", "").trim();
                    int port = cmd.optInt("port", 8009);
                    String name = cmd.optString("name", host).trim();
                    if (!CastClient.isLanIpv4(host) || port < 1 || port > 65535 || name.length() > 48) return false;
                    selectCastSpeaker(new CastClient.SpeakerInfo(name, "Google Cast", host, port));
                    return true;
                }
                if ("preset".equals(action)) {
                    String preset = cmd.optString("preset", "").trim();
                    return !preset.isEmpty() && preset.length() <= 60 && castPreset(preset);
                }
                if ("refresh".equals(action)) {
                    refreshCastSpeakers();
                    return true;
                }
                return false;
            }

            @Override
            public boolean onHueCommand(final JSONObject cmd) {
                final HueBridgeClient hc = hueClient;
                if (hc == null) return false;
                String action = cmd.optString("action", "");
                if ("group".equals(action)) {
                    String id = cmd.optString("id", "").trim();
                    if (id.isEmpty()) {
                        HueBridgeClient.GroupState primary = resolvePrimaryHueGroup(hc.getGroupsSnapshot());
                        if (primary == null) return false;
                        id = primary.groupId;
                    }
                    final String gid = id;
                    final Boolean on = cmd.has("on") ? Boolean.valueOf(cmd.optBoolean("on")) : null;
                    final Float bri = cmd.has("brightness") ? Float.valueOf((float) cmd.optDouble("brightness")) : null;
                    final Integer mirek = cmd.has("mirek") ? Integer.valueOf(cmd.optInt("mirek")) : null;
                    return safeNetExecute(new Runnable() {
                        @Override public void run() { try { hc.setGroupedLight(gid, on, bri, mirek); } catch (Exception ignored) {} }
                    });
                }
                if ("light".equals(action)) {
                    final String id = cmd.optString("id", "").trim();
                    if (id.isEmpty()) return false;
                    final Boolean on = cmd.has("on") ? Boolean.valueOf(cmd.optBoolean("on")) : null;
                    final Float bri = cmd.has("brightness") ? Float.valueOf((float) cmd.optDouble("brightness")) : null;
                    final Integer mirek = cmd.has("mirek") ? Integer.valueOf(cmd.optInt("mirek")) : null;
                    return safeNetExecute(new Runnable() {
                        @Override public void run() { try { hc.setLight(id, on, bri, mirek); } catch (Exception ignored) {} }
                    });
                }
                if ("scene".equals(action)) {
                    final String id = cmd.optString("id", "").trim();
                    if (id.isEmpty()) return false;
                    return safeNetExecute(new Runnable() {
                        @Override public void run() { try { hc.recallScene(id); } catch (Exception ignored) {} }
                    });
                }
                if ("color_temp".equals(action)) {
                    int mirek = cmd.optInt("mirek", -1);
                    if (mirek < 153 || mirek > 500) return false;
                    setHueColorTemp(mirek);
                    return true;
                }
                return false;
            }

            @Override
            public JSONObject onCameraCommand(final JSONObject cmd) {
                String action = cmd.optString("action", "status").trim().toLowerCase(java.util.Locale.US);
                if ("discover_ha".equals(action)) {
                    JSONObject out = new JSONObject();
                    try {
                        final String base = cmd.has("haBaseUrl") && !cmd.optString("haBaseUrl", "").trim().isEmpty()
                                ? cmd.optString("haBaseUrl", "").trim() : cfg.haBaseUrl;
                        final String tok = cmd.has("haToken") && !cmd.optString("haToken", "").trim().isEmpty()
                                ? cmd.optString("haToken", "").trim()
                                : (!cfg.haToken.isEmpty() ? cfg.haToken : cfg.cameraAuthHeader);
                        List<CameraStreamClient.DiscoveredHaCamera> found =
                                CameraStreamClient.discoverHomeAssistantCameras(base, tok);
                        JSONArray arr = new JSONArray();
                        for (CameraStreamClient.DiscoveredHaCamera c : found) {
                            JSONObject o = new JSONObject();
                            o.put("entity_id", c.entityId);
                            o.put("name", c.friendlyName);
                            o.put("state", c.state);
                            o.put("stream_url", c.streamUrl);
                            o.put("snapshot_url", c.snapshotUrl);
                            arr.put(o);
                        }
                        if (cmd.optBoolean("save", false) && CameraStreamClient.isAllowedLanCameraUrl(base)) {
                            final String saveTok = tok;
                            opsExec.execute(new Runnable() {
                                @Override public void run() {
                                    if (cfg.configCorrupt) return;
                                    cfg.haBaseUrl = base;
                                    if (saveTok != null && !saveTok.isEmpty()) cfg.haToken = saveTok;
                                    cfg.saveAtomic(cfgFile);
                                    reinitCameraClient();
                                    publishUiSnapshot();
                                }
                            });
                        }
                        out.put("ok", true);
                        out.put("count", found.size());
                        out.put("cameras", arr);
                    } catch (Exception e) {
                        try {
                            out.put("ok", false);
                            out.put("error", e.getMessage() == null ? "discovery_failed" : e.getMessage());
                        } catch (Exception ignored) {
                        }
                    }
                    return out;
                }
                if ("select".equals(action)) {
                    final int idx = cmd.optInt("index", -1);
                    final String name = cmd.optString("camera", cmd.optString("name", cmd.optString("entity_id", ""))).trim();
                    try {
                        Future<Boolean> f = opsExec.submit(new Callable<Boolean>() {
                            @Override public Boolean call() {
                                return !cfg.configCorrupt && selectCameraByIndexOrName(idx, name);
                            }
                        });
                        f.get(3, TimeUnit.SECONDS);
                    } catch (Exception ignored) {
                    }
                    return buildCameraStatusJson();
                }
                if ("next".equals(action)) {
                    cycleCamera();
                    return buildCameraStatusJson();
                }
                if ("ring".equals(action)) {
                    final String targetCam = cmd.optString("camera", cmd.optString("entity_id", "")).trim();
                    if (!targetCam.isEmpty()) {
                        try {
                            Future<Boolean> f = opsExec.submit(new Callable<Boolean>() {
                                @Override public Boolean call() {
                                    return !cfg.configCorrupt && selectCameraByIndexOrName(-1, targetCam);
                                }
                            });
                            f.get(2, TimeUnit.SECONDS);
                        } catch (Exception ignored) {
                        }
                    }
                    int durationSec = Math.max(5, Math.min(120, cmd.optInt("durationSec", 30)));
                    boolean forceWake = cmd.optBoolean("forceWake", true);
                    cameraRingUntilMonoMs = SystemClock.elapsedRealtime() + durationSec * 1000L;
                    cameraRingSeq.incrementAndGet();
                    if (forceWake || !inNightHours) {
                        wakeFromSleep();
                        returnToPanel();
                    }
                    syncCameraActiveState();
                    CameraStreamClient cc = cameraClient;
                    if (cc != null) cc.requestRefresh();
                    publishUiSnapshot();
                } else if ("dismiss".equals(action)) {
                    dismissCameraRing();
                } else if ("refresh".equals(action)) {
                    refreshCameraStream();
                } else if ("crop".equals(action)) {
                    String mode = cmd.optString("mode", "").trim().toLowerCase(java.util.Locale.US);
                    if ("fit".equals(mode) || "fill".equals(mode)) {
                        final String targetMode = mode;
                        opsExec.execute(new Runnable() {
                            @Override public void run() {
                                if (cfg.configCorrupt) return;
                                cfg.cameraCropMode = targetMode;
                                cfg.saveAtomic(cfgFile);
                                publishUiSnapshot();
                            }
                        });
                    } else {
                        toggleCameraCropMode();
                    }
                }
                return buildCameraStatusJson();
            }

            @Override
            public JSONObject onPresenceCommand(final JSONObject cmd) {
                String action = cmd.optString("action", "status").trim().toLowerCase(java.util.Locale.US);
                boolean peeked = false;
                boolean nightBlocked = false;
                if ("peek".equals(action) || "motion".equals(action)) {
                    int dur = Math.max(10, Math.min(300, cmd.optInt("durationSec", cfg.presencePeekSec)));
                    String src = cmd.optString("source", "api").trim();
                    if (src.isEmpty()) src = "api";
                    if (src.length() > 32) src = src.substring(0, 32);
                    nightBlocked = inNightHours;
                    peeked = triggerPresencePeek(dur, src);
                }
                JSONObject out = new JSONObject();
                try {
                    long rem = 0L;
                    if (proximityPeekUntilMonoMs > 0L) {
                        rem = Math.max(0L, (proximityPeekUntilMonoMs - SystemClock.elapsedRealtime() + 999L) / 1000L);
                    }
                    out.put("ok", true);
                    out.put("action", action);
                    out.put("peeked", peeked);
                    out.put("night_blocked", nightBlocked);
                    out.put("in_night_hours", inNightHours);
                    out.put("sleeping", sleeping);
                    out.put("screen_off", screenOff);
                    out.put("peek_remaining_sec", rem);
                    out.put("presence_peek_sec", cfg.presencePeekSec);
                    out.put("presence_wake_count", presenceWakeCount.get());
                    out.put("last_presence_source", lastPresenceSource);
                    out.put("last_presence_wall_sec", lastPresenceWallSec);
                    out.put("bound_hue_motion_id", cfg.hueMotionSensorId);
                    out.put("hue_motion_sensors", buildHueMotionSensorsJson());
                } catch (Exception ignored) {
                }
                return out;
            }

            @Override
            public JSONObject onOtaCommand(final JSONObject cmd) throws Exception {
                final String action = cmd.optString("action", "status").trim().toLowerCase(java.util.Locale.US);
                final String customUrl = cmd.optString("manifest_url", "").trim();
                JSONObject out = new JSONObject();
                out.put("current_version", OtaManager.CURRENT_VERSION);
                out.put("current_version_code", OtaManager.CURRENT_VERSION_CODE);

                if ("status".equals(action)) {
                    OtaManager.VerifiedManifest ready = pendingOtaManifest.get();
                    out.put("ok", true);
                    out.put("ota_status", otaStatus);
                    out.put("in_flight", otaInFlight.get());
                    out.put("update_ready", ready != null);
                    if (ready != null) {
                        out.put("available_version", ready.version);
                        out.put("available_version_code", ready.versionCode);
                        out.put("release_notes", ready.releaseNotes);
                    }
                    return out;
                }

                if ("check".equals(action)) {
                    if (!otaInFlight.compareAndSet(false, true)) {
                        throw new IllegalStateException("OTA operation already in flight");
                    }
                    try {
                        OtaManager.VerifiedManifest m = otaManager.checkForUpdateFromUrl(customUrl);
                        boolean newer = m.versionCode > OtaManager.CURRENT_VERSION_CODE;
                        if (newer) {
                            pendingOtaManifest.set(m);
                            otaStatus = "v" + m.version + " ready · Tap to Install";
                        } else {
                            otaStatus = "Up to date (v" + m.version + ")";
                        }
                        publishUiSnapshot();
                        out.put("ok", true);
                        out.put("update_available", newer);
                        out.put("available_version", m.version);
                        out.put("available_version_code", m.versionCode);
                        out.put("release_notes", m.releaseNotes);
                        out.put("ota_status", otaStatus);
                        return out;
                    } finally {
                        otaInFlight.set(false);
                    }
                }

                if ("install".equals(action)) {
                    if (!otaInFlight.compareAndSet(false, true)) {
                        throw new IllegalStateException("OTA operation already in flight");
                    }
                    try {
                        OtaManager.VerifiedManifest target = !customUrl.isEmpty()
                                ? otaManager.checkForUpdateFromUrl(customUrl)
                                : pendingOtaManifest.getAndSet(null);
                        if (target == null) {
                            target = otaManager.checkForUpdate();
                        }
                        if (target.versionCode <= OtaManager.CURRENT_VERSION_CODE) {
                            otaStatus = "Up to date (v" + target.version + ")";
                            otaInFlight.set(false);
                            publishUiSnapshot();
                            out.put("ok", true);
                            out.put("status", "already_up_to_date");
                            out.put("available_version", target.version);
                            out.put("available_version_code", target.versionCode);
                            return out;
                        }
                        otaStatus = "Downloading & verifying v" + target.version + "...";
                        publishUiSnapshot();
                        final OtaManager.VerifiedManifest verifiedTarget = target;
                        boolean queued = safeNetExecute(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    File apk = otaManager.downloadAndVerifyArtifact(verifiedTarget);
                                    otaStatus = "Verified v" + verifiedTarget.version + " · Entering safe OFF...";
                                    publishUiSnapshot();
                                    Boolean safeOffOk = controlExec.submit(new Callable<Boolean>() {
                                        @Override
                                        public Boolean call() {
                                            if (!cfg.polarityKnown) return false;
                                            otaPendingUntilMonoMs = SystemClock.elapsedRealtime() + OTA_SAFE_OFF_WINDOW_MS;
                                            maintenanceSafeOff = true;
                                            HardwareHal.RelayResult rr = hal.setRelay0Atomic(cfg.relayInverted);
                                            if (rr.confirmedPhysical != null) {
                                                boolean confirmedLogical = cfg.relayInverted ? !rr.confirmedPhysical : rr.confirmedPhysical;
                                                thermostat.confirmRelayState(confirmedLogical, monotonicSec());
                                            }
                                            if (!rr.writeOk) {
                                                maintenanceSafeOff = false;
                                                otaPendingUntilMonoMs = 0L;
                                            }
                                            return rr.writeOk;
                                        }
                                    }).get(5, TimeUnit.SECONDS);
                                    if (!Boolean.TRUE.equals(safeOffOk)) {
                                        throw new IllegalStateException("Safe-OFF confirmation failed before OTA install");
                                    }
                                    final boolean silentOk = hasSilentOtaPermission();
                                    if (!silentOk) {
                                        wakeFromSleep();
                                    }
                                    stagePackageInstallerSession(apk);
                                    otaStatus = silentOk
                                            ? ("Installing v" + verifiedTarget.version + " silently...")
                                            : ("Confirm v" + verifiedTarget.version + " install prompt");
                                } catch (Exception e) {
                                    maintenanceSafeOff = false;
                                    otaPendingUntilMonoMs = 0L;
                                    activeOtaSessionId = -1;
                                    otaStatus = "OTA err: " + e.getMessage();
                                    otaInFlight.set(false);
                                }
                                publishUiSnapshot();
                            }
                        });
                        if (!queued) {
                            otaInFlight.set(false);
                            throw new IllegalStateException("Network executor busy — retry shortly");
                        }
                        boolean silentCapable = hasSilentOtaPermission();
                        out.put("ok", true);
                        out.put("status", silentCapable ? "installing_signed_update_silently" : "staging_signed_update");
                        out.put("target_version", target.version);
                        out.put("target_version_code", target.versionCode);
                        out.put("silent_capable", silentCapable);
                        out.put("requires_screen_confirm", !silentCapable);
                        return out;
                    } catch (Exception e) {
                        otaInFlight.set(false);
                        throw e;
                    }
                }

                throw new IllegalArgumentException("Unsupported OTA action: " + action);
            }

            @Override
            public JSONObject onAdbCommand(final JSONObject cmd) throws Exception {
                final String action = cmd.optString("action", "").trim().toLowerCase(java.util.Locale.US);
                if ("status".equals(action) || (!cmd.has("enabled") && action.isEmpty())) {
                    return buildAdbWifiStatusJson(true);
                }
                final boolean enable = cmd.has("enabled")
                        ? cmd.optBoolean("enabled", false)
                        : ("enable".equals(action) || "on".equals(action));
                final int timeoutSec = Math.max(60, Math.min(1800, cmd.optInt("timeout_sec", 600)));
                Future<JSONObject> f = opsExec.submit(new Callable<JSONObject>() {
                    @Override public JSONObject call() {
                        return applyAdbWifiState(enable, timeoutSec);
                    }
                });
                return f.get(5, TimeUnit.SECONDS);
            }
        };
    }

    public void toggleAdbWifi() {
        final boolean target = !adbWifiEnabled;
        opsExec.execute(new Runnable() {
            @Override public void run() {
                applyAdbWifiState(target, 600);
            }
        });
    }

    private int getAdbWifiRemainingSec() {
        if (!adbWifiEnabled || adbWifiUntilMonoMs <= 0L) return 0;
        long rem = (adbWifiUntilMonoMs - SystemClock.elapsedRealtime()) / 1000L;
        return (int) Math.max(0L, rem);
    }

    private JSONObject applyAdbWifiState(boolean enable, int timeoutSec) {
        if (enable) {
            int clampedSec = Math.max(60, Math.min(1800, timeoutSec));
            HardwareHal.setProp("service.adb.tcp.port", "5555");
            HardwareHal.setProp("ctl.stop", "adbd");
            try { Thread.sleep(250L); } catch (InterruptedException ignored) {}
            HardwareHal.setProp("ctl.start", "adbd");
            boolean listening = false;
            for (int i = 0; i < 6; i++) {
                if (HardwareHal.isLocalTcpPortOpen(5555, 200)) {
                    listening = true;
                    break;
                }
                try { Thread.sleep(250L); } catch (InterruptedException ignored) {}
            }
            adbWifiEnabled = listening;
            adbWifiUntilMonoMs = listening ? (SystemClock.elapsedRealtime() + clampedSec * 1000L) : 0L;
        } else {
            HardwareHal.setProp("service.adb.tcp.port", "-1");
            HardwareHal.setProp("ctl.stop", "adbd");
            try { Thread.sleep(200L); } catch (InterruptedException ignored) {}
            adbWifiEnabled = HardwareHal.isLocalTcpPortOpen(5555, 150);
            adbWifiUntilMonoMs = 0L;
        }
        publishUiSnapshot();
        return buildAdbWifiStatusJson(true);
    }

    private JSONObject buildHeatingSyncJson(ThermostatEngine.Decision d) {
        JSONObject j = new JSONObject();
        try {
            String grp = cfg != null && cfg.heatingSyncGroup != null ? cfg.heatingSyncGroup : "";
            j.put("group", grp);
            j.put("enabled", !grp.isEmpty());
            j.put("key_set", cfg != null && cfg.heatingSyncKey != null && !cfg.heatingSyncKey.isEmpty());
            j.put("pre_heat_min", cfg != null ? cfg.heatingSyncPreHeatMin : 30);
            j.put("primary_demand", d != null && d.primaryDemand);
            j.put("ride_along", d != null && d.syncRideAlong);
            ZoneSyncClient zsc = zoneSyncClient;
            ZoneSyncClient.SyncSummary sum = zsc != null ? zsc.getSummary()
                    : new ZoneSyncClient.SyncSummary(false, Collections.<ZoneSyncClient.PeerState>emptyList());
            j.put("peer_primary_demand", sum.peerPrimaryDemand);
            JSONArray peerArr = new JSONArray();
            long nowMs = System.nanoTime() / 1_000_000L;
            for (ZoneSyncClient.PeerState p : sum.peers) {
                JSONObject po = new JSONObject();
                po.put("id", p.deviceId);
                po.put("room", p.roomName);
                po.put("primary_demand", p.primaryDemand);
                po.put("relay_on", p.relayOn);
                po.put("temp_c", Double.isNaN(p.tempC) ? JSONObject.NULL : p.tempC);
                po.put("target_c", Double.isNaN(p.targetC) ? JSONObject.NULL : p.targetC);
                po.put("age_sec", Math.max(0L, (nowMs - p.lastSeenMonoMs) / 1000L));
                peerArr.put(po);
            }
            j.put("peers", peerArr);
        } catch (Exception ignored) {
        }
        return j;
    }

    private JSONArray buildHueMotionSensorsJson() {
        JSONArray arr = new JSONArray();
        String bound = cfg != null && cfg.hueMotionSensorId != null ? cfg.hueMotionSensorId : "";
        for (HueBridgeClient.MotionSensorState ms : lastHueMotionSensors) {
            try {
                JSONObject o = new JSONObject();
                o.put("id", ms.id);
                o.put("owner_device_id", ms.ownerDeviceId);
                o.put("name", ms.name);
                o.put("enabled", ms.enabled);
                o.put("motion", ms.motion);
                o.put("bound", !bound.isEmpty() && bound.equals(ms.id));
                arr.put(o);
            } catch (Exception ignored) {
            }
        }
        return arr;
    }

    private JSONObject buildCameraStatusJson() {
        CameraStreamClient cc = cameraClient;
        CameraStreamClient.CameraSnapshot cs = cc != null ? cc.getSnapshot() : lastCameraSnap;
        long ringRem = 0L;
        if (cameraRingUntilMonoMs > 0L) {
            ringRem = Math.max(0L, (cameraRingUntilMonoMs - SystemClock.elapsedRealtime() + 999L) / 1000L);
        }
        long frameAge = -1L;
        if (cs.lastFrameMonoMs > 0L) {
            frameAge = Math.max(0L, ((System.nanoTime() / 1_000_000L) - cs.lastFrameMonoMs) / 1000L);
        }
        List<CameraProfile> profiles = resolveCameraProfiles();
        int activeIdx = profiles.isEmpty() ? 0 : Math.max(0, Math.min(profiles.size() - 1, cfg.activeCameraIdx));
        CameraProfile activeProf = profiles.isEmpty() ? null : profiles.get(activeIdx);
        JSONArray camArr = new JSONArray();
        for (int i = 0; i < profiles.size(); i++) {
            CameraProfile p = profiles.get(i);
            try {
                JSONObject po = new JSONObject();
                po.put("index", i);
                po.put("name", p.name);
                po.put("entity_id", p.entityId);
                po.put("active", i == activeIdx);
                camArr.put(po);
            } catch (Exception ignored) {
            }
        }
        JSONObject j = new JSONObject();
        try {
            j.put("ok", true);
            j.put("mode_enabled", "camera".equals(cfg.mediaTabMode));
            j.put("name", activeProf != null ? activeProf.name : cfg.cameraName);
            j.put("active_index", activeIdx);
            j.put("camera_count", profiles.size());
            j.put("cameras", camArr);
            j.put("configured", !profiles.isEmpty());
            j.put("auth_configured", !resolveEffectiveCameraAuth(activeProf).isEmpty());
            j.put("active", cs.active);
            j.put("streaming", cs.streaming);
            j.put("stream_mode", cs.mode);
            j.put("fps", Math.round(cs.fps * 10.0) / 10.0);
            j.put("frame_seq", cs.frameSeq);
            j.put("frame_age_sec", frameAge < 0L ? JSONObject.NULL : frameAge);
            j.put("last_error", cs.lastError);
            j.put("crop_mode", cfg.cameraCropMode);
            j.put("ring_active", ringRem > 0L);
            j.put("ring_remaining_sec", ringRem);
        } catch (Exception ignored) {
        }
        return j;
    }

    private JSONObject buildAdbWifiStatusJson(boolean probeLive) {
        boolean listening = probeLive ? HardwareHal.isLocalTcpPortOpen(5555, 150) : adbWifiEnabled;
        if (probeLive) {
            adbWifiEnabled = listening;
            if (!listening) adbWifiUntilMonoMs = 0L;
        }
        JSONObject a = new JSONObject();
        try {
            a.put("ok", true);
            a.put("enabled", adbWifiEnabled);
            a.put("listening", listening);
            a.put("port", 5555);
            a.put("remaining_sec", getAdbWifiRemainingSec());
            if (probeLive) {
                a.put("prop_port", HardwareHal.getProp("service.adb.tcp.port"));
                a.put("svc_state", HardwareHal.getProp("init.svc.adbd"));
            }
        } catch (Exception ignored) {
        }
        return a;
    }

    private void refreshMemoryStats() {
        HardwareHal.MemInfo mi = hal.readMemInfo();
        if (mi != null) lastMemInfo = mi;
        try {
            Debug.MemoryInfo dmi = new Debug.MemoryInfo();
            Debug.getMemoryInfo(dmi);
            lastAppPssMb = Math.max(1, Math.round(dmi.getTotalPss() / 1024.0f));
        } catch (Throwable ignored) {
            Runtime rt = Runtime.getRuntime();
            lastAppPssMb = (int) Math.max(1L, Math.round((rt.totalMemory() - rt.freeMemory()) / (1024.0 * 1024.0)));
        }
    }

    private JSONObject buildMemoryStatsJson() {
        HardwareHal.MemInfo mi = hal.readMemInfo();
        if (mi != null) lastMemInfo = mi;
        Runtime rt = Runtime.getRuntime();
        int heapUsedMb = (int) Math.round((rt.totalMemory() - rt.freeMemory()) / (1024.0 * 1024.0));
        int heapMaxMb = (int) Math.round(rt.maxMemory() / (1024.0 * 1024.0));
        JSONObject m = new JSONObject();
        try {
            if (mi != null) {
                m.put("total_mb", mi.totalMb);
                m.put("available_mb", mi.availableMb);
                m.put("used_mb", mi.usedMb);
                m.put("free_mb", mi.freeMb);
                m.put("cached_mb", mi.cachedMb);
            }
            m.put("app_pss_mb", lastAppPssMb);
            m.put("app_heap_used_mb", heapUsedMb);
            m.put("app_heap_max_mb", heapMaxMb);
        } catch (Exception ignored) {
        }
        return m;
    }

    private static String computeLocalIp() {
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            for (NetworkInterface ni : Collections.list(nis)) {
                if (ni.isLoopback() || !ni.isUp()) continue;
                for (InetAddress addr : Collections.list(ni.getInetAddresses())) {
                    if (addr instanceof Inet4Address) return addr.getHostAddress();
                }
            }
        } catch (Exception ignored) {}
        return "127.0.0.1";
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (event.sensor.getType() == Sensor.TYPE_LIGHT && event.values.length > 0) {
            lastLux = event.values[0];
        } else if (event.sensor.getType() == Sensor.TYPE_PROXIMITY && event.values.length > 0) {
            float val = event.values[0];
            float maxR = event.sensor.getMaximumRange();
            if (maxR > 0f) proximityMaxRange = maxR;
            lastProximityValue = val;
            boolean isNear = val < Math.min(5.0f, Math.max(0.5f, proximityMaxRange));
            if (!isNear) {
                proximitySeenFar = true;
                lastProximityNear = false;
            } else if (proximitySeenFar && !lastProximityNear) {
                lastProximityNear = true;
                proximityTransitions.incrementAndGet();
                onProximityDetected();
            } else {
                lastProximityNear = true;
            }
        }
    }

    @Override public void onAccuracyChanged(Sensor sensor, int accuracy) {}

    @Override
    public void onDestroy() {
        stopped = true;
        hideReturnOverlay();
        if (activeInstance == this) activeInstance = null;
        if (sensorManager != null) sensorManager.unregisterListener(this);
        if (bleScanner != null) bleScanner.stop();
        if (nsdCoordinator != null) nsdCoordinator.stop();
        if (apiServer != null) apiServer.stop();
        HueBridgeClient hc = hueClient;
        if (hc != null) hc.stopEventStream();
        CastClient cc = castClient;
        if (cc != null) cc.stop();
        CameraStreamClient cam = cameraClient;
        if (cam != null) cam.shutdown();
        latestCameraBitmap.set(null);
        ZoneSyncClient zsc = zoneSyncClient;
        if (zsc != null) zsc.shutdown();
        MqttLocalClient mc = mqttClient;
        if (mc != null) mc.close();

        // H2: Wait cleanly for active control tick, then write verified safe OFF!
        controlExec.shutdown();
        try { controlExec.awaitTermination(2, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
        controlExec.shutdownNow();
        if (cfg != null && cfg.polarityKnown && hal != null) {
            try { hal.writeSafeOff(cfg.relayInverted); } catch (Throwable ignored) {}
        }

        opsExec.shutdownNow();
        mqttPubExec.shutdownNow();
        netExec.shutdownNow();
        if (wakeLock != null && wakeLock.isHeld()) {
            try { wakeLock.release(); } catch (Exception ignored) {}
        }
        super.onDestroy();
    }
}
