package org.hearthos.panel;

import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;

/**
 * Persistent local configuration with:
 *   - Durable config.corrupt.lock sentinel that SURVIVES process restarts & reboots (C1 / Mythos #1).
 *   - Redundant commissioning.json requiring explicit "relayInverted" key (rejects "{}"), auto-resynced
 *     on load if missing or stale (Mythos #2), and failing saveAtomic() if commissioning write fails.
 *   - Persisted hueCertPinSha256, overtempLatched, overtempSources, maxRuntimeCooldownUntilWallSec,
 *     and unredacted private otaManifestUrl on disk.
 */
public final class HearthConfig {
    private static final Object IO_LOCK = new Object();
    private static final int MAX_CONFIG_BYTES = 131072;

    public volatile String roomName = "Bedroom";
    public volatile String deviceId = generateRandomId("hearth_");
    public volatile String apiToken = generateRandomHex(16);

    public volatile boolean coolingInstalled = false;
    public volatile boolean relayInverted = false;
    public volatile double maxSafeTempC = 32.0;
    public volatile boolean overtempLatched = false;
    public volatile String overtempSources = "";
    public volatile int maxContinuousHeatSec = 14400;
    public volatile long maxRuntimeCooldownUntilWallSec = 0L;
    public volatile long continuousHeatStartWallSec = 0L;

    public transient volatile boolean configCorrupt = false;
    public transient volatile boolean polarityKnown = true;
    public transient volatile boolean needsMigrationSave = false;

    public volatile String mode = "heat";
    public volatile String preset = "schedule";
    public volatile double targetC = 21.0;
    public volatile double workTargetC = 21.0;
    public volatile double fallbackTargetC = 19.0;
    public volatile int workStartMinute = 9 * 60;      // 09:00
    public volatile int workEndMinute = 18 * 60;       // 18:00
    public volatile boolean weekendWorkEnabled = false;
    public volatile double learnedHeatRateCPerHr = 0.60; // Conservative hydronic underfloor starting rate
    public volatile double learnedLagMin = 15.0;         // Learned thermal dead-time lag before air rises
    public volatile double learnedBaseCoolRateCPerHr = 0.08; // Baseline overnight passive cooling rate
    public volatile int earlyStartMaxLeadMin = 180;      // Up to 3h early-start lead for underfloor heating
    public volatile double openWindowDropC = 1.2;        // Sharp drop threshold within 10 min
    public volatile double ecoTargetC = 18.5;
    public volatile double awayTargetC = 16.0;
    public volatile double frostProtectC = 7.0;
    public volatile double tempOffsetC = 0.0;
    public volatile double hysteresisC = 0.3;
    public volatile int sensorTimeoutSec = 300;
    public volatile int bleSensorTimeoutSec = 900;
    public volatile double failsafeDutyCycle = 0.25;
    public volatile boolean earlyStartEnabled = true;
    public volatile boolean openWindowEnabled = true;
    public volatile String heatingSyncGroup = "";        // Opt-in LAN hydronic boiler batching group (e.g. "Main Floor"; "" = independent)
    public volatile String heatingSyncKey = "";          // Optional shared HMAC-SHA256 key for LAN peer sync (write-only, redacted)
    public volatile int heatingSyncPreHeatMin = 30;      // Join peer's morning pre-heat up to N min before own schedule (0..60)

    public volatile String bleSensorMac = "";

    public volatile int activeBrightness = 150;
    public volatile int dimBrightness = 18;              // Dimmed ambient clock+temp after 60s idle
    public volatile int nightWakeBrightness = 28;
    public volatile int nightBrightness = 1;
    public volatile boolean nightHoursEnabled = true;
    public volatile int nightStartMinute = 23 * 60;      // 23:00
    public volatile int nightEndMinute = 7 * 60 + 9;     // 07:09
    public volatile int nightHoursBacklight = 0;         // True black screen-off during scheduled night hours
    public volatile float nightLuxThreshold = 8.0f;
    public volatile int sleepTimeoutSec = 60;            // 60s idle -> dim clock+temp screen
    public volatile int screenOffTimeoutSec = 300;       // 5 min idle -> screen backlight completely OFF (0)
    public volatile boolean proximityWakeEnabled = true; // Daytime-only close-range proximity peek (Time+Temp)

    public volatile String hueBridgeIp = "";
    public volatile String hueAppKey = "";
    public volatile String hueCertPinSha256 = "";
    public volatile String huePrimaryGroupId = "";
    public volatile String hueMotionSensorId = "";       // Optional Hue CLIP v2 motion resource UUID for daytime walk-by peek
    public volatile int presencePeekSec = 30;            // How long daytime motion/presence peek lights dim Time+Temp screen (10..300s)

    public volatile String mqttHost = "";
    public volatile int mqttPort = 1883;
    public volatile String mqttUser = "";
    public volatile String mqttPassword = "";

    public volatile String castHost = "";
    public volatile int castPort = 8009;
    public volatile String castSpeakerName = "";
    public volatile String castStableId = "";
    public volatile String castPresets = "Chill Mix,Focus,Morning";
    public volatile String musicWebhookUrl = "";
    public volatile String musicWebhookToken = "";
    public volatile String castDefaultStreamUrl = "";

    public volatile String mediaTabMode = "audio";       // "audio" (Cast/YT Music) | "camera" (MJPEG/JPEG Doorbell)
    public volatile String cameraName = "Doorbell";
    public volatile String cameraStreamUrl = "";         // LAN MJPEG stream (e.g. go2rtc or HA camera_proxy_stream)
    public volatile String cameraSnapshotUrl = "";       // Optional LAN JPEG snapshot fallback (e.g. HA camera_proxy)
    public volatile String cameraAuthHeader = "";        // Optional Authorization header (write-only, redacted)
    public volatile int cameraRefreshMs = 1000;          // Snapshot poll interval (350..10000 ms)
    public volatile String cameraCropMode = "fill";      // "fill" (center-crop) | "fit" (letterbox)
    public volatile String haBaseUrl = "";               // Optional local Home Assistant URL for camera discovery
    public volatile String haToken = "";                 // Optional HA Long-Lived Access Token (write-only, redacted)
    public volatile String cameraProfilesJson = "[]";    // Optional JSON array of up to 8 named LAN camera profiles
    public volatile int activeCameraIdx = 0;             // Active index inside cameraProfilesJson

    public volatile boolean otaAutoCheck = true;
    public volatile boolean otaAutoInstall = true;       // Silent daily auto-install when installed in /system/priv-app
    public volatile int otaCheckHour = 3;                // 03:00 local (+ per-device minute stagger 0..29)
    public volatile String otaManifestUrl = "https://github.com/DeviaVir/hearth-os/releases/latest/download/manifest.json";

    public static String generateRandomHex(int numBytes) {
        byte[] b = new byte[numBytes];
        new SecureRandom().nextBytes(b);
        StringBuilder sb = new StringBuilder(numBytes * 2);
        for (byte x : b) sb.append(String.format("%02x", x & 0xFF));
        return sb.toString();
    }

    private static String generateRandomId(String prefix) {
        return prefix + generateRandomHex(4);
    }

    public static boolean isFiniteInRange(double v, double lo, double hi) {
        return !Double.isNaN(v) && !Double.isInfinite(v) && v >= lo && v <= hi;
    }

    public static double clampFinite(double v, double lo, double hi, double fallback) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return fallback;
        return Math.max(lo, Math.min(hi, v));
    }

    public static String formatMinute(int minuteOfDay) {
        int m = Math.max(0, Math.min(1439, minuteOfDay));
        return String.format(java.util.Locale.US, "%02d:%02d", m / 60, m % 60);
    }

    public static int parseMinute(String hhmm, int fallback) {
        if (hhmm == null) return fallback;
        String[] parts = hhmm.trim().split(":");
        if (parts.length != 2) return fallback;
        try {
            int h = Integer.parseInt(parts[0].trim());
            int m = Integer.parseInt(parts[1].trim());
            if (h < 0 || h > 23 || m < 0 || m > 59) return fallback;
            return h * 60 + m;
        } catch (Exception e) {
            return fallback;
        }
    }

    public static boolean isInMinuteWindow(int minuteOfDay, int startMin, int endMin) {
        if (startMin == endMin) return false;
        if (startMin < endMin) {
            return minuteOfDay >= startMin && minuteOfDay < endMin;
        }
        return minuteOfDay >= startMin || minuteOfDay < endMin;
    }

    /** Pure deterministic 2-stage screen sleep/backlight transition (Active -> Dim Clock -> Screen Off). */
    public static final class SleepTransition {
        public final boolean sleeping;
        public final boolean screenOff;
        public final boolean autoSleptByNightHours;
        public final int targetBacklight; // -1 = unchanged

        public SleepTransition(boolean sleeping, boolean screenOff, boolean autoSleptByNightHours, int targetBacklight) {
            this.sleeping = sleeping;
            this.screenOff = screenOff;
            this.autoSleptByNightHours = autoSleptByNightHours;
            this.targetBacklight = targetBacklight;
        }
    }

    public static SleepTransition evaluateScreenSleep(
            boolean nowNight, boolean wasInNightHours,
            boolean currentlySleeping, boolean currentlyScreenOff, boolean wasAutoSleptByNight,
            long idleSec, int sleepTimeoutSec, int screenOffTimeoutSec,
            int nightHoursBacklight, int dimSleepBacklight) {
        return evaluateScreenSleep(
                nowNight, wasInNightHours, currentlySleeping, currentlyScreenOff, wasAutoSleptByNight,
                idleSec, sleepTimeoutSec, screenOffTimeoutSec, nightHoursBacklight, dimSleepBacklight, false);
    }

    public static SleepTransition evaluateScreenSleep(
            boolean nowNight, boolean wasInNightHours,
            boolean currentlySleeping, boolean currentlyScreenOff, boolean wasAutoSleptByNight,
            long idleSec, int sleepTimeoutSec, int screenOffTimeoutSec,
            int nightHoursBacklight, int dimSleepBacklight, boolean proximityPeekActive) {
        int dimSec = Math.max(10, sleepTimeoutSec);
        int offSec = Math.max(dimSec + 10, screenOffTimeoutSec);
        if (nowNight) {
            if (!currentlySleeping && idleSec >= 20L) {
                return new SleepTransition(true, true, true, nightHoursBacklight);
            }
            if (currentlySleeping && (!currentlyScreenOff || !wasAutoSleptByNight)) {
                return new SleepTransition(true, true, true, nightHoursBacklight);
            }
            return new SleepTransition(currentlySleeping, currentlyScreenOff, wasAutoSleptByNight, -1);
        }
        // Daytime proximity peek: keep dim Time+Temp screen visible (never full wake) until peek expires
        if (proximityPeekActive && currentlySleeping) {
            int bl = currentlyScreenOff ? dimSleepBacklight : -1;
            return new SleepTransition(true, false, false, bl);
        }
        // Outside night hours: 2-stage daytime idle (60s -> dim time+temp, 5 min -> backlight 0 until touched)
        if (idleSec >= offSec) {
            if (!currentlySleeping || !currentlyScreenOff || wasAutoSleptByNight) {
                return new SleepTransition(true, true, false, 0);
            }
            return new SleepTransition(true, true, false, -1);
        }
        if (idleSec >= dimSec) {
            if (!currentlySleeping) {
                return new SleepTransition(true, false, false, dimSleepBacklight);
            }
            return new SleepTransition(currentlySleeping, currentlyScreenOff, wasAutoSleptByNight, -1);
        }
        if (wasInNightHours && currentlySleeping && wasAutoSleptByNight) {
            return new SleepTransition(true, true, false, 0);
        }
        return new SleepTransition(currentlySleeping, currentlyScreenOff, wasAutoSleptByNight, -1);
    }

    /** Deterministic daily OTA check window (once per calendar day at targetHour + per-device stagger). */
    public static boolean shouldRunDailyOtaCheck(
            boolean autoCheckEnabled, int currentDayKey, int lastCheckedDayKey,
            int hourOfDay, int minuteOfHour, int targetHour, int staggerMinute, long idleSec) {
        if (!autoCheckEnabled) return false;
        if (currentDayKey == lastCheckedDayKey) return false;
        if (idleSec < 60L) return false;
        int tgtH = Math.max(0, Math.min(23, targetHour));
        int tgtM = Math.max(0, Math.min(59, staggerMinute));
        int nowMin = hourOfDay * 60 + minuteOfHour;
        int startMin = tgtH * 60 + tgtM;
        return nowMin >= startMin && nowMin < startMin + 45;
    }

    public void rotateApiToken() {
        this.apiToken = generateRandomHex(16);
    }

    public static File commissioningFileFor(File configFile) {
        if (configFile == null || configFile.getParentFile() == null) return null;
        return new File(configFile.getParentFile(), "commissioning.json");
    }

    public static File corruptLockFileFor(File configFile) {
        if (configFile == null || configFile.getParentFile() == null) return null;
        return new File(configFile.getParentFile(), "config.corrupt.lock");
    }

    private static byte[] readAllBounded(File f, int maxBytes) throws Exception {
        try (FileInputStream fis = new FileInputStream(f); ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int total = 0, n;
            while ((n = fis.read(buf)) > 0) {
                total += n;
                if (total > maxBytes) throw new IllegalStateException("Config exceeds " + maxBytes + " bytes");
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        }
    }

    public static HearthConfig load(File file) {
        HearthConfig cfg = new HearthConfig();
        File commFile = commissioningFileFor(file);
        File lockFile = corruptLockFileFor(file);
        boolean recoveredComm = false;
        boolean commRelayInv = false;
        boolean commCooling = false;
        boolean commOt = false;
        String commOtSrc = "";
        long commCooldown = 0L;
        long commHeatStart = 0L;

        if (commFile != null && commFile.exists()) {
            synchronized (IO_LOCK) {
                try {
                    String ctxt = new String(readAllBounded(commFile, 8192), StandardCharsets.UTF_8).trim();
                    if (ctxt.startsWith("{")) {
                        JSONObject cj = new JSONObject(ctxt);
                        // C1: Require explicit boolean relayInverted key (reject empty "{}"!)
                        if (cj.has("relayInverted") && cj.get("relayInverted") instanceof Boolean) {
                            commRelayInv = cj.getBoolean("relayInverted");
                            commCooling = cj.optBoolean("coolingInstalled", false);
                            commOt = cj.optBoolean("overtempLatched", false);
                            commOtSrc = cj.optString("overtempSources", "");
                            commCooldown = Math.max(0L, cj.optLong("maxRuntimeCooldownUntilWallSec", 0L));
                            commHeatStart = Math.max(0L, cj.optLong("continuousHeatStartWallSec", 0L));
                            cfg.relayInverted = commRelayInv;
                            cfg.coolingInstalled = commCooling;
                            cfg.overtempLatched = commOt;
                            cfg.overtempSources = commOtSrc;
                            cfg.maxRuntimeCooldownUntilWallSec = commCooldown;
                            cfg.continuousHeatStartWallSec = commHeatStart;
                            recoveredComm = true;
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        }

        // C1 / Mythos #1: Persistent corrupt-lock survives restarts/reboots until explicitly cleared!
        boolean lockPresent = lockFile != null && lockFile.exists();
        if (file == null || !file.exists()) {
            if (lockPresent || recoveredComm) {
                // Missing config.json while prior commissioning or corrupt lock exists -> MUST fail safe!
                cfg.configCorrupt = true;
                cfg.mode = "off";
                cfg.polarityKnown = recoveredComm;
                return cfg;
            }
            // Genuine first boot on uncommissioned device
            cfg.needsMigrationSave = true;
            cfg.polarityKnown = true;
            return cfg;
        }
        if (lockPresent) {
            cfg.configCorrupt = true;
            cfg.mode = "off";
            cfg.polarityKnown = recoveredComm;
            return cfg;
        }

        synchronized (IO_LOCK) {
            try {
                byte[] raw = readAllBounded(file, MAX_CONFIG_BYTES);
                if (raw.length == 0) throw new IllegalStateException("Empty config.json");
                String text = new String(raw, StandardCharsets.UTF_8).trim();
                if (!text.startsWith("{")) throw new IllegalStateException("config.json is not a JSON object");
                JSONObject j = new JSONObject(text);
                cfg.roomName = j.optString("roomName", cfg.roomName);

                String loadedId = j.optString("deviceId", "");
                if (!loadedId.isEmpty()) cfg.deviceId = loadedId;
                else cfg.needsMigrationSave = true;

                String loadedTok = j.optString("apiToken", "");
                if (loadedTok.length() >= 16) cfg.apiToken = loadedTok;
                else cfg.needsMigrationSave = true;

                if (j.has("coolingInstalled")) {
                    Object ci = j.get("coolingInstalled");
                    if (!(ci instanceof Boolean)) throw new IllegalStateException("Non-boolean coolingInstalled in config.json");
                    cfg.coolingInstalled = (Boolean) ci;
                }
                if (j.has("relayInverted")) {
                    Object ri = j.get("relayInverted");
                    if (!(ri instanceof Boolean)) throw new IllegalStateException("Non-boolean relayInverted in config.json");
                    cfg.relayInverted = (Boolean) ri;
                }
                cfg.maxSafeTempC = clampFinite(j.optDouble("maxSafeTempC", 32.0), 22.0, 40.0, 32.0);
                // Pass-5/6 H2: Reconcile divergent dual-file safety state CONSERVATIVELY so power loss between
                // commissioning.json and config.json writes NEVER drops a just-latched overtemp or cooldown!
                boolean mainOt = j.has("overtempLatched") && j.optBoolean("overtempLatched", false);
                String mainOtSrc = j.has("overtempSources") ? j.optString("overtempSources", "") : "";
                cfg.overtempLatched = mainOt || (recoveredComm && commOt);
                cfg.overtempSources = cfg.overtempLatched ? unionCsvSources(mainOtSrc, recoveredComm ? commOtSrc : "") : "";
                cfg.maxContinuousHeatSec = Math.max(0, Math.min(86400, j.optInt("maxContinuousHeatSec", 14400)));
                long mainCooldown = j.has("maxRuntimeCooldownUntilWallSec")
                        ? Math.max(0L, j.optLong("maxRuntimeCooldownUntilWallSec", 0L)) : 0L;
                cfg.maxRuntimeCooldownUntilWallSec = Math.max(recoveredComm ? commCooldown : 0L, mainCooldown);
                long mainHeatStart = j.has("continuousHeatStartWallSec")
                        ? Math.max(0L, j.optLong("continuousHeatStartWallSec", 0L)) : 0L;
                if (recoveredComm && commHeatStart > 0L && mainHeatStart > 0L) {
                    cfg.continuousHeatStartWallSec = Math.min(commHeatStart, mainHeatStart);
                } else {
                    cfg.continuousHeatStartWallSec = Math.max(recoveredComm ? commHeatStart : 0L, mainHeatStart);
                }

                // Resync commissioning.json & config.json immediately if missing or diverged on ANY safety field!
                if (!recoveredComm
                        || commRelayInv != cfg.relayInverted
                        || commCooling != cfg.coolingInstalled
                        || commOt != cfg.overtempLatched
                        || !commOtSrc.equals(cfg.overtempSources)
                        || commCooldown != cfg.maxRuntimeCooldownUntilWallSec
                        || commHeatStart != cfg.continuousHeatStartWallSec
                        || mainOt != cfg.overtempLatched
                        || !mainOtSrc.equals(cfg.overtempSources)
                        || mainCooldown != cfg.maxRuntimeCooldownUntilWallSec
                        || mainHeatStart != cfg.continuousHeatStartWallSec) {
                    cfg.needsMigrationSave = true;
                }

                String m = j.optString("mode", "heat");
                if ("heat".equals(m) || "off".equals(m) || ("cool".equals(m) && cfg.coolingInstalled)) {
                    cfg.mode = m;
                } else {
                    cfg.mode = "off";
                }
                String p = j.optString("preset", "schedule");
                if ("schedule".equals(p) || "manual".equals(p) || "eco".equals(p) || "away".equals(p) || "boost".equals(p)) {
                    cfg.preset = p;
                }
                cfg.targetC = clampFinite(j.optDouble("targetC", 21.0), 5.0, 30.0, 21.0);
                cfg.workTargetC = clampFinite(j.optDouble("workTargetC", 21.0), 5.0, 30.0, 21.0);
                cfg.fallbackTargetC = clampFinite(j.optDouble("fallbackTargetC", 19.0), 5.0, 30.0, 19.0);
                cfg.workStartMinute = Math.max(0, Math.min(1439, j.optInt("workStartMinute", 9 * 60)));
                cfg.workEndMinute = Math.max(0, Math.min(1439, j.optInt("workEndMinute", 18 * 60)));
                cfg.weekendWorkEnabled = j.optBoolean("weekendWorkEnabled", false);
                cfg.learnedHeatRateCPerHr = clampFinite(j.optDouble("learnedHeatRateCPerHr", 0.60), 0.25, 3.0, 0.60);
                cfg.learnedLagMin = clampFinite(j.optDouble("learnedLagMin", 15.0), 5.0, 45.0, 15.0);
                cfg.learnedBaseCoolRateCPerHr = clampFinite(j.optDouble("learnedBaseCoolRateCPerHr", 0.08), 0.02, 0.60, 0.08);
                cfg.earlyStartMaxLeadMin = Math.max(15, Math.min(240, j.optInt("earlyStartMaxLeadMin", 180)));
                cfg.openWindowDropC = clampFinite(j.optDouble("openWindowDropC", 1.2), 0.5, 4.0, 1.2);
                cfg.ecoTargetC = clampFinite(j.optDouble("ecoTargetC", 18.5), 5.0, 28.0, 18.5);
                cfg.awayTargetC = clampFinite(j.optDouble("awayTargetC", 16.0), 5.0, 25.0, 16.0);
                cfg.frostProtectC = clampFinite(j.optDouble("frostProtectC", 7.0), 4.0, 15.0, 7.0);
                cfg.tempOffsetC = clampFinite(j.optDouble("tempOffsetC", 0.0), -5.0, 5.0, 0.0);
                cfg.hysteresisC = clampFinite(j.optDouble("hysteresisC", 0.3), 0.1, 2.0, 0.3);
                cfg.sensorTimeoutSec = Math.max(60, Math.min(1800, j.optInt("sensorTimeoutSec", 300)));
                cfg.bleSensorTimeoutSec = Math.max(120, Math.min(3600, j.optInt("bleSensorTimeoutSec", 900)));
                cfg.failsafeDutyCycle = clampFinite(j.optDouble("failsafeDutyCycle", 0.25), 0.0, 0.5, 0.25);
                cfg.earlyStartEnabled = j.optBoolean("earlyStartEnabled", true);
                cfg.openWindowEnabled = j.optBoolean("openWindowEnabled", true);
                cfg.heatingSyncGroup = ZoneSyncClient.normalizeGroup(j.optString("heatingSyncGroup", ""));
                cfg.heatingSyncKey = j.optString("heatingSyncKey", "").trim();
                cfg.heatingSyncPreHeatMin = Math.max(0, Math.min(60, j.optInt("heatingSyncPreHeatMin", 30)));
                cfg.bleSensorMac = j.optString("bleSensorMac", "");
                cfg.activeBrightness = Math.max(10, Math.min(255, j.optInt("activeBrightness", 150)));
                cfg.dimBrightness = Math.max(1, Math.min(80, j.optInt("dimBrightness", 18)));
                cfg.nightWakeBrightness = Math.max(5, Math.min(80, j.optInt("nightWakeBrightness", 28)));
                cfg.nightBrightness = Math.max(0, Math.min(40, j.optInt("nightBrightness", 1)));
                cfg.nightHoursEnabled = j.optBoolean("nightHoursEnabled", true);
                cfg.nightStartMinute = Math.max(0, Math.min(1439, j.optInt("nightStartMinute", 23 * 60)));
                cfg.nightEndMinute = Math.max(0, Math.min(1439, j.optInt("nightEndMinute", 7 * 60 + 9)));
                cfg.nightHoursBacklight = Math.max(0, Math.min(20, j.optInt("nightHoursBacklight", 0)));
                cfg.nightLuxThreshold = (float) clampFinite(j.optDouble("nightLuxThreshold", 8.0), 0.0, 200.0, 8.0);
                cfg.sleepTimeoutSec = Math.max(15, Math.min(3600, j.optInt("sleepTimeoutSec", 60)));
                cfg.screenOffTimeoutSec = Math.max(30, Math.min(7200, j.optInt("screenOffTimeoutSec", 300)));
                cfg.proximityWakeEnabled = j.optBoolean("proximityWakeEnabled", true);
                if (!j.has("screenOffTimeoutSec")) {
                    if (cfg.sleepTimeoutSec == 45) cfg.sleepTimeoutSec = 60;
                    cfg.needsMigrationSave = true;
                }
                cfg.hueBridgeIp = j.optString("hueBridgeIp", "");
                cfg.hueAppKey = j.optString("hueAppKey", "");
                cfg.hueCertPinSha256 = j.optString("hueCertPinSha256", "");
                cfg.huePrimaryGroupId = j.optString("huePrimaryGroupId", "");
                cfg.hueMotionSensorId = j.optString("hueMotionSensorId", "");
                cfg.presencePeekSec = Math.max(10, Math.min(300, j.optInt("presencePeekSec", 30)));
                cfg.mqttHost = j.optString("mqttHost", "");
                cfg.mqttPort = Math.max(1, Math.min(65535, j.optInt("mqttPort", 1883)));
                cfg.mqttUser = j.optString("mqttUser", "");
                cfg.mqttPassword = j.optString("mqttPassword", "");
                cfg.castHost = j.optString("castHost", "");
                cfg.castPort = Math.max(1, Math.min(65535, j.optInt("castPort", 8009)));
                cfg.castSpeakerName = j.optString("castSpeakerName", "");
                cfg.castStableId = j.optString("castStableId", "");
                cfg.castPresets = j.optString("castPresets", cfg.castPresets);
                cfg.musicWebhookUrl = j.optString("musicWebhookUrl", "");
                cfg.musicWebhookToken = j.optString("musicWebhookToken", "");
                cfg.castDefaultStreamUrl = j.optString("castDefaultStreamUrl", "");
                String mtm = j.optString("mediaTabMode", "audio").trim().toLowerCase(java.util.Locale.US);
                cfg.mediaTabMode = "camera".equals(mtm) ? "camera" : "audio";
                String cn = j.optString("cameraName", "Doorbell").trim();
                cfg.cameraName = cn.isEmpty() ? "Doorbell" : (cn.length() > 32 ? cn.substring(0, 32) : cn);
                cfg.cameraStreamUrl = j.optString("cameraStreamUrl", "");
                cfg.cameraSnapshotUrl = j.optString("cameraSnapshotUrl", "");
                cfg.cameraAuthHeader = j.optString("cameraAuthHeader", "");
                cfg.cameraRefreshMs = Math.max(350, Math.min(10000, j.optInt("cameraRefreshMs", 1000)));
                String ccm = j.optString("cameraCropMode", "fill").trim().toLowerCase(java.util.Locale.US);
                cfg.cameraCropMode = "fit".equals(ccm) ? "fit" : "fill";
                cfg.haBaseUrl = j.optString("haBaseUrl", "");
                cfg.haToken = j.optString("haToken", "");
                String cpj = j.optString("cameraProfilesJson", "[]").trim();
                cfg.cameraProfilesJson = cpj.startsWith("[") ? cpj : "[]";
                cfg.activeCameraIdx = Math.max(0, Math.min(7, j.optInt("activeCameraIdx", 0)));
                cfg.otaAutoCheck = j.optBoolean("otaAutoCheck", true);
                cfg.otaAutoInstall = j.optBoolean("otaAutoInstall", true);
                cfg.otaCheckHour = Math.max(0, Math.min(23, j.optInt("otaCheckHour", 3)));
                if (!j.has("otaAutoInstall")) {
                    cfg.otaAutoCheck = true;
                    cfg.needsMigrationSave = true;
                }
                cfg.otaManifestUrl = j.optString("otaManifestUrl", cfg.otaManifestUrl);
                cfg.polarityKnown = true;
            } catch (Exception e) {
                // Pass-5 H1: ONLY quarantine config.json if durable config.corrupt.lock persisted!
                // If sentinel creation fails (e.g. read-only/full dir), keep corrupt file in place so restarts stay locked!
                cfg.configCorrupt = true;
                cfg.mode = "off";
                cfg.polarityKnown = recoveredComm;
                boolean lockPersisted = false;
                if (lockFile != null) {
                    lockPersisted = writeAtomicBytes(
                            lockFile, ("corrupt:" + System.currentTimeMillis() + "\n").getBytes(StandardCharsets.UTF_8));
                }
                if (lockPersisted) {
                    try {
                        File quarantined = new File(file.getParentFile(), file.getName() + ".corrupt-" + System.currentTimeMillis());
                        file.renameTo(quarantined);
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        return cfg;
    }

    public JSONObject toDiskJson() {
        JSONObject j = toPublicRedactedJson();
        try {
            j.put("apiToken", apiToken);
            j.put("hueAppKey", hueAppKey);
            j.put("hueCertPinSha256", hueCertPinSha256);
            j.put("mqttUser", mqttUser);
            j.put("mqttPassword", mqttPassword);
            j.put("musicWebhookUrl", musicWebhookUrl);
            j.put("musicWebhookToken", musicWebhookToken);
            j.put("heatingSyncKey", heatingSyncKey);
            j.put("cameraStreamUrl", cameraStreamUrl);
            j.put("cameraSnapshotUrl", cameraSnapshotUrl);
            j.put("cameraAuthHeader", cameraAuthHeader);
            j.put("haBaseUrl", haBaseUrl);
            j.put("haToken", haToken);
            j.put("cameraProfilesJson", cameraProfilesJson);
            j.put("activeCameraIdx", activeCameraIdx);
            j.put("otaManifestUrl", otaManifestUrl);
        } catch (Exception ignored) {
        }
        return j;
    }

    public JSONObject toPublicRedactedJson() {
        JSONObject j = new JSONObject();
        try {
            j.put("roomName", roomName);
            j.put("deviceId", deviceId);
            j.put("coolingInstalled", coolingInstalled);
            j.put("relayInverted", relayInverted);
            j.put("maxSafeTempC", maxSafeTempC);
            j.put("overtempLatched", overtempLatched);
            j.put("overtempSources", overtempSources);
            j.put("maxContinuousHeatSec", maxContinuousHeatSec);
            j.put("maxRuntimeCooldownUntilWallSec", maxRuntimeCooldownUntilWallSec);
            j.put("continuousHeatStartWallSec", continuousHeatStartWallSec);
            j.put("configCorrupt", configCorrupt);
            j.put("polarityKnown", polarityKnown);
            j.put("mode", mode);
            j.put("preset", preset);
            j.put("targetC", targetC);
            j.put("workTargetC", workTargetC);
            j.put("fallbackTargetC", fallbackTargetC);
            j.put("workStartMinute", workStartMinute);
            j.put("workEndMinute", workEndMinute);
            j.put("workStart", formatMinute(workStartMinute));
            j.put("workEnd", formatMinute(workEndMinute));
            j.put("weekendWorkEnabled", weekendWorkEnabled);
            j.put("learnedHeatRateCPerHr", learnedHeatRateCPerHr);
            j.put("learnedLagMin", learnedLagMin);
            j.put("learnedBaseCoolRateCPerHr", learnedBaseCoolRateCPerHr);
            j.put("earlyStartMaxLeadMin", earlyStartMaxLeadMin);
            j.put("openWindowDropC", openWindowDropC);
            j.put("ecoTargetC", ecoTargetC);
            j.put("awayTargetC", awayTargetC);
            j.put("frostProtectC", frostProtectC);
            j.put("tempOffsetC", tempOffsetC);
            j.put("hysteresisC", hysteresisC);
            j.put("sensorTimeoutSec", sensorTimeoutSec);
            j.put("bleSensorTimeoutSec", bleSensorTimeoutSec);
            j.put("failsafeDutyCycle", failsafeDutyCycle);
            j.put("earlyStartEnabled", earlyStartEnabled);
            j.put("openWindowEnabled", openWindowEnabled);
            j.put("heatingSyncGroup", heatingSyncGroup);
            j.put("heatingSyncKeySet", heatingSyncKey != null && !heatingSyncKey.isEmpty());
            j.put("heatingSyncPreHeatMin", heatingSyncPreHeatMin);
            j.put("bleSensorMac", bleSensorMac);
            j.put("activeBrightness", activeBrightness);
            j.put("dimBrightness", dimBrightness);
            j.put("nightWakeBrightness", nightWakeBrightness);
            j.put("nightBrightness", nightBrightness);
            j.put("nightHoursEnabled", nightHoursEnabled);
            j.put("nightStartMinute", nightStartMinute);
            j.put("nightEndMinute", nightEndMinute);
            j.put("nightStart", formatMinute(nightStartMinute));
            j.put("nightEnd", formatMinute(nightEndMinute));
            j.put("nightHoursBacklight", nightHoursBacklight);
            j.put("nightLuxThreshold", nightLuxThreshold);
            j.put("sleepTimeoutSec", sleepTimeoutSec);
            j.put("screenOffTimeoutSec", screenOffTimeoutSec);
            j.put("proximityWakeEnabled", proximityWakeEnabled);
            j.put("hueBridgeIp", hueBridgeIp);
            j.put("huePaired", hueAppKey != null && !hueAppKey.isEmpty());
            j.put("hueCertPinned", hueCertPinSha256 != null && !hueCertPinSha256.isEmpty());
            j.put("huePrimaryGroupId", huePrimaryGroupId);
            j.put("hueMotionSensorId", hueMotionSensorId);
            j.put("presencePeekSec", presencePeekSec);
            j.put("mqttHost", mqttHost);
            j.put("mqttPort", mqttPort);
            j.put("mqttUserSet", mqttUser != null && !mqttUser.isEmpty());
            j.put("mqttPasswordSet", mqttPassword != null && !mqttPassword.isEmpty());
            j.put("castHost", castHost);
            j.put("castPort", castPort);
            j.put("castSpeakerName", castSpeakerName);
            j.put("castStableId", castStableId);
            j.put("castPresets", castPresets);
            j.put("musicWebhookUrl", stripUrlCredentials(musicWebhookUrl));
            j.put("musicWebhookTokenSet", musicWebhookToken != null && !musicWebhookToken.isEmpty());
            j.put("castDefaultStreamUrl", stripUrlCredentials(castDefaultStreamUrl));
            j.put("mediaTabMode", mediaTabMode);
            j.put("cameraName", cameraName);
            j.put("cameraStreamUrl", stripUrlCredentials(cameraStreamUrl));
            j.put("cameraSnapshotUrl", stripUrlCredentials(cameraSnapshotUrl));
            j.put("cameraAuthSet", cameraAuthHeader != null && !cameraAuthHeader.isEmpty());
            j.put("cameraRefreshMs", cameraRefreshMs);
            j.put("cameraCropMode", cameraCropMode);
            j.put("haBaseUrl", stripUrlCredentials(haBaseUrl));
            j.put("haTokenSet", haToken != null && !haToken.isEmpty());
            j.put("cameraProfiles", buildRedactedCameraProfilesArray());
            j.put("activeCameraIdx", activeCameraIdx);
            j.put("otaAutoCheck", otaAutoCheck);
            j.put("otaAutoInstall", otaAutoInstall);
            j.put("otaCheckHour", otaCheckHour);
            j.put("otaManifestUrl", stripUrlCredentials(otaManifestUrl));
        } catch (Exception ignored) {
        }
        return j;
    }

    private org.json.JSONArray buildRedactedCameraProfilesArray() {
        org.json.JSONArray out = new org.json.JSONArray();
        try {
            org.json.JSONArray arr = new org.json.JSONArray(cameraProfilesJson == null ? "[]" : cameraProfilesJson);
            for (int i = 0; i < arr.length() && i < 8; i++) {
                JSONObject p = arr.optJSONObject(i);
                if (p == null) continue;
                JSONObject c = new JSONObject();
                c.put("name", p.optString("name", "Camera " + (i + 1)));
                c.put("entityId", p.optString("entityId", ""));
                c.put("streamUrl", stripUrlCredentials(p.optString("streamUrl", "")));
                c.put("snapshotUrl", stripUrlCredentials(p.optString("snapshotUrl", "")));
                out.put(c);
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private static String stripUrlCredentials(String url) {
        if (url == null) return "";
        int q = url.indexOf('?');
        String base = q >= 0 ? url.substring(0, q) : url;
        return base.replaceFirst("://[^/@]+@", "://");
    }

    private static boolean writeAtomicBytes(File target, byte[] data) {
        File tmp = null;
        try {
            File parent = target.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            tmp = File.createTempFile("hearth-cfg-", ".tmp", parent);
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(data);
                fos.getFD().sync();
            }
            if (!tmp.renameTo(target)) {
                tmp.delete();
                return false;
            }
            return true;
        } catch (Exception e) {
            if (tmp != null) tmp.delete();
            return false;
        }
    }

    /**
     * Atomically persist BOTH config.json AND commissioning.json.
     * Refuses to save while configCorrupt==true and propagates commissioning write failures (C1)!
     */
    public boolean saveAtomic(File file) {
        if (file == null || configCorrupt) return false;
        synchronized (IO_LOCK) {
            byte[] mainBytes;
            byte[] commBytes;
            try {
                mainBytes = toDiskJson().toString(2).getBytes(StandardCharsets.UTF_8);
                JSONObject cj = new JSONObject();
                cj.put("relayInverted", relayInverted);
                cj.put("coolingInstalled", coolingInstalled);
                cj.put("overtempLatched", overtempLatched);
                cj.put("overtempSources", overtempSources);
                cj.put("maxRuntimeCooldownUntilWallSec", maxRuntimeCooldownUntilWallSec);
                cj.put("continuousHeatStartWallSec", continuousHeatStartWallSec);
                commBytes = cj.toString(2).getBytes(StandardCharsets.UTF_8);
            } catch (Exception e) {
                return false;
            }
            if (mainBytes.length > MAX_CONFIG_BYTES) return false;
            File commFile = commissioningFileFor(file);
            if (commFile != null && !writeAtomicBytes(commFile, commBytes)) {
                return false; // C1: Never report success if commissioning backup write failed!
            }
            if (!writeAtomicBytes(file, mainBytes)) {
                return false;
            }
            needsMigrationSave = false;
            return true;
        }
    }

    private static String unionCsvSources(String a, String b) {
        java.util.LinkedHashSet<String> set = new java.util.LinkedHashSet<>();
        for (String raw : new String[]{a, b}) {
            if (raw == null || raw.trim().isEmpty()) continue;
            for (String s : raw.split(",")) {
                String t = s.trim();
                if (!t.isEmpty()) set.add(t);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (String s : set) {
            if (sb.length() > 0) sb.append(',');
            sb.append(s);
        }
        return sb.toString();
    }
}
