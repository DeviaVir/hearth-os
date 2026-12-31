package org.hearthos.panel;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Safety-hardened local thermostat engine for Shelly Wall Display Gen 1 (X1).
 *
 * Pass-3 safety guarantees:
 *   - Per-source latched overtemperature cutoff (C2): records EVERY sensor source that triggered >= maxSafeTempC
 *     and persists via cfg.overtempSources. Clears ONLY when EVERY triggering source reports a fresh reading
 *     <= maxSafeTempC - 2.0 C (so hot SHT3x expiring while BLE=16C NEVER clears the latch!).
 *   - Generation-acked overtemperature persistence (H1): pendingOvertempGen != ackedOvertempGen until
 *     cfg.saveAtomic() actually succeeds!
 *   - Frost protection hysteresis (H5/M4): enters at <= frostProtectC, stays latched until >= frostProtectC + 0.5 C
 *     (eliminates 5-second ON/OFF relay chatter at 7.0/7.1 C!).
 *   - Real 15-minute (900s) max-runtime cooldown deadline (H6/M3) starting at confirmed OFF.
 *   - Initial confirmed relay state initializes lastSwitchMonoSec conservatively (H7).
 *   - Freshness-gated sensor insertion (H8): rejects already-expired observations BEFORE setting hasEverReceivedSensor!
 *   - Asymmetric sensor disagreement with hysteresis: allows up to 12.0 C when internal_sht3x > external
 *     (Shelly X1 chassis/PSU self-heating in enclosed wall boxes), keeps strict 6.0 C when external > SHT3x
 *     or external sensors disagree, with 1.5 C clear hysteresis to prevent boundary flapping (Mythos M5).
 *   - Target adjustments always switch to manual and cancel boost/eco/away/schedule (M1).
 */
public final class ThermostatEngine {
    public static final String SRC_BLE = "ble_blu_ht";
    public static final String SRC_MQTT = "mqtt_external";
    public static final String SRC_HTTP = "http_external";
    public static final String SRC_SHT3X = "internal_sht3x";

    private static final double OVERTEMP_RESET_MARGIN_C = 2.0;
    private static final double FROST_RESET_HYSTERESIS_C = 0.5;
    private static final double SENSOR_DISAGREEMENT_SELFHEAT_C = 12.0;
    private static final double SENSOR_DISAGREEMENT_STRICT_C = 6.0;
    private static final double SENSOR_DISAGREEMENT_HYSTERESIS_C = 1.5;
    private static final long STARTUP_GRACE_SEC = 60L;
    private static final long MAX_RUNTIME_COOLDOWN_SEC = 900L; // 15-minute cooldown
    private static final int MAX_HISTORY_SAMPLES = 256;

    public static final class SensorSample {
        public final double tempC;
        public final long monoSec;
        public final String identity;
        public SensorSample(double tempC, long monoSec, String identity) {
            this.tempC = tempC;
            this.monoSec = monoSec;
            this.identity = identity;
        }
    }

    public static final class ScheduleSlot {
        public final int minuteOfDay;
        public final double targetC;
        public ScheduleSlot(int minuteOfDay, double targetC) {
            this.minuteOfDay = minuteOfDay;
            this.targetC = targetC;
        }
    }

    public static final class Decision {
        public final boolean relayOn;
        public final double activeTargetC;
        public final Double currentTempC;
        public final String activeSensor;
        public final String state;
        public final boolean failsafeActive;
        public final boolean openWindowPaused;
        public final boolean earlyStartActive;
        public final boolean overtempLatched;
        public final boolean sensorDisagreement;
        public final boolean primaryDemand;
        public final boolean syncRideAlong;

        public Decision(
                boolean relayOn, double activeTargetC, Double currentTempC, String activeSensor,
                String state, boolean failsafeActive, boolean openWindowPaused, boolean earlyStartActive,
                boolean overtempLatched, boolean sensorDisagreement) {
            this(relayOn, activeTargetC, currentTempC, activeSensor, state, failsafeActive,
                    openWindowPaused, earlyStartActive, overtempLatched, sensorDisagreement,
                    relayOn && !"cooling".equals(state), false);
        }

        public Decision(
                boolean relayOn, double activeTargetC, Double currentTempC, String activeSensor,
                String state, boolean failsafeActive, boolean openWindowPaused, boolean earlyStartActive,
                boolean overtempLatched, boolean sensorDisagreement,
                boolean primaryDemand, boolean syncRideAlong) {
            this.relayOn = relayOn;
            this.activeTargetC = activeTargetC;
            this.currentTempC = currentTempC;
            this.activeSensor = activeSensor;
            this.state = state;
            this.failsafeActive = failsafeActive;
            this.openWindowPaused = openWindowPaused;
            this.earlyStartActive = earlyStartActive;
            this.overtempLatched = overtempLatched;
            this.sensorDisagreement = sensorDisagreement;
            this.primaryDemand = primaryDemand;
            this.syncRideAlong = syncRideAlong;
        }

        public String toHaHvacAction(boolean actuatorFault) {
            if (actuatorFault) return "off";
            if ("off".equals(state) || "overtemp_cutoff".equals(state) || "config_fault".equals(state)) return "off";
            if (relayOn) return "cooling".equals(state) ? "cooling" : "heating";
            return "idle";
        }
    }

    private final HearthConfig cfg;
    private final Map<String, SensorSample> sensors = new HashMap<>();
    private final Deque<SensorSample> recentHistory = new ArrayDeque<>();
    private final List<ScheduleSlot> weekdaySlots = new ArrayList<>();
    private final List<ScheduleSlot> weekendSlots = new ArrayList<>();
    private final Set<String> overtempTriggerSources = new LinkedHashSet<>();

    private boolean confirmedRelayOn = false;
    private boolean initialRelayConfirmed = false;
    private boolean hasEverReceivedSensor = false;
    private long bootMonoSec = -1L;
    private String lastActiveSensor = "none";
    private long lastSwitchMonoSec = -999999L;
    private long continuousOnStartMonoSec = 0L;
    private boolean continuousOnActive = false;
    private Double heatLearnStartTempC = null;
    private long heatLearnStartMonoSec = 0L;
    private String heatLearnSensor = "";
    private boolean heatLearnRecordedThisCycle = false;
    private boolean heatLagRecordedThisCycle = false;
    private Double coolLearnStartTempC = null;
    private long coolLearnStartMonoSec = 0L;
    private String coolLearnSensor = "";
    private volatile double recentCoolRateCPerHr = Double.NaN;
    private volatile Double outdoorTempC = null;
    private volatile long outdoorTempMonoSec = -999999L;
    private static final long OUTDOOR_TEMP_TTL_SEC = 10800L; // 3 hours
    private long maxRuntimeCooldownUntilMonoSec = 0L;
    private long windowPauseUntilMonoSec = 0L;
    private long boostUntilMonoSec = 0L;
    private boolean overtempLatched;
    private boolean frostLatched = false;
    private boolean earlyStartLatched = false;
    private boolean sensorDisagreementLatched = false;
    private boolean peerPrimaryDemandActive = false;
    private long peerPrimaryDemandMonoSec = -999999L;
    private boolean ridingAlong = false;
    private long rideAlongStartMonoSec = 0L;
    private static final long PEER_DEMAND_TTL_SEC = 65L;
    private static final long RIDE_ALONG_MIN_DWELL_SEC = 300L; // 5-min wax actuator protection
    private int overtempPersistGen = 0;
    private int overtempAckedGen = 0;
    private volatile Decision lastDecision;

    public ThermostatEngine(HearthConfig cfg) {
        this.cfg = cfg;
        this.overtempLatched = cfg.overtempLatched;
        if (cfg.overtempSources != null && !cfg.overtempSources.trim().isEmpty()) {
            for (String s : cfg.overtempSources.split(",")) {
                String t = s.trim();
                if (!t.isEmpty()) overtempTriggerSources.add(t);
            }
        }
        // H3: Reconstruct remaining max-runtime cooldown across restarts if persisted!
        long nowWall = System.currentTimeMillis() / 1000L;
        if (cfg.maxRuntimeCooldownUntilWallSec > nowWall) {
            long rem = Math.min(MAX_RUNTIME_COOLDOWN_SEC, cfg.maxRuntimeCooldownUntilWallSec - nowWall);
            maxRuntimeCooldownUntilMonoSec = rem;
        }

        this.lastDecision = new Decision(
                false, cfg.targetC, null, "none",
                cfg.configCorrupt ? "config_fault" : (overtempLatched ? "overtemp_cutoff" : "initializing"),
                false, false, false, overtempLatched, false);
    }

    public synchronized boolean updateSensor(String source, double tempC, long obsMonoSec) {
        return updateSensor(source, tempC, obsMonoSec, obsMonoSec, source);
    }

    public synchronized void updatePeerPrimaryDemand(boolean active, long nowMonoSec) {
        this.peerPrimaryDemandActive = active;
        this.peerPrimaryDemandMonoSec = nowMonoSec;
    }

    public synchronized boolean updateSensor(String source, double tempC, long obsMonoSec, long nowMonoSec) {
        return updateSensor(source, tempC, obsMonoSec, nowMonoSec, source);
    }

    /** H2 & H8: Tracks exact sensor identity (e.g. ble:<MAC>) and rejects already-expired samples. */
    public synchronized boolean updateSensor(
            String source, double tempC, long obsMonoSec, long nowMonoSec, String sensorIdentity) {
        if (!HearthConfig.isFiniteInRange(tempC, -40.0, 85.0)) return false;
        int timeout = SRC_BLE.equals(source) ? cfg.bleSensorTimeoutSec : cfg.sensorTimeoutSec;
        long age = nowMonoSec - obsMonoSec;
        if (age > timeout || age < -5L) return false;
        SensorSample existing = sensors.get(source);
        if (existing != null && obsMonoSec < existing.monoSec) return false;
        String id = (sensorIdentity == null || sensorIdentity.trim().isEmpty()) ? source : sensorIdentity.trim();
        sensors.put(source, new SensorSample(tempC, obsMonoSec, id));
        hasEverReceivedSensor = true;
        return true;
    }

    /** Mythos #7: Authenticated manual overtemp reset allowed ONLY when SHT3x is fresh & all fresh sensors <= reset. */
    public synchronized boolean resetOvertempManual(long nowMonoSec) {
        SensorSample sht = freshSample(SRC_SHT3X, nowMonoSec);
        if (sht == null) return false;
        double resetThreshold = cfg.maxSafeTempC - OVERTEMP_RESET_MARGIN_C;
        for (String src : new String[]{SRC_BLE, SRC_MQTT, SRC_HTTP, SRC_SHT3X}) {
            SensorSample s = freshSample(src, nowMonoSec);
            if (s != null && (s.tempC + cfg.tempOffsetC) > resetThreshold) {
                return false;
            }
        }
        overtempLatched = false;
        overtempTriggerSources.clear();
        cfg.overtempLatched = false;
        cfg.overtempSources = "";
        overtempPersistGen++;
        return true;
    }

    public synchronized void clearSensor(String source) {
        sensors.remove(source);
        if (source != null && source.equals(lastActiveSensor)) {
            recentHistory.clear();
        }
    }

    /** Optional local outdoor temperature feed (e.g. from Home Assistant / OpenClaw) for cold-day early-start compensation. */
    public synchronized boolean updateOutdoorTemp(double tempC, long nowMonoSec) {
        if (!HearthConfig.isFiniteInRange(tempC, -50.0, 60.0)) return false;
        this.outdoorTempC = Math.round(tempC * 10.0) / 10.0;
        this.outdoorTempMonoSec = nowMonoSec;
        return true;
    }

    public synchronized Double getFreshOutdoorTempC(long nowMonoSec) {
        if (outdoorTempC == null) return null;
        long age = nowMonoSec - outdoorTempMonoSec;
        return (age >= -5L && age <= OUTDOOR_TEMP_TTL_SEC) ? outdoorTempC : null;
    }

    public synchronized double getRecentCoolRateCPerHr() {
        return recentCoolRateCPerHr;
    }

    /** Effective warming rate (°C/hr) adjusted for overnight heat-loss spikes (cold snaps) & optional outdoor temp. */
    public synchronized double computeEffectiveHeatRateCPerHr(long nowMonoSec) {
        double rate = Math.max(0.25, Math.min(3.0, cfg.learnedHeatRateCPerHr));
        if (!Double.isNaN(recentCoolRateCPerHr)) {
            double baseCool = Math.max(0.02, Math.min(0.60, cfg.learnedBaseCoolRateCPerHr));
            double extraLoss = Math.max(0.0, recentCoolRateCPerHr - baseCool);
            rate -= Math.min(0.35, extraLoss);
        }
        Double outT = getFreshOutdoorTempC(nowMonoSec);
        if (outT != null && outT < 8.0) {
            double factor = 1.0 - Math.min(0.35, (8.0 - outT) * 0.02);
            rate *= factor;
        }
        return Math.round(Math.max(0.20, Math.min(3.0, rate)) * 100.0) / 100.0;
    }

    public synchronized double computeEarlyStartLeadMin(double riseNeededC, long nowMonoSec) {
        int maxLead = Math.max(15, Math.min(240, cfg.earlyStartMaxLeadMin));
        if (riseNeededC <= 0.0) return 0.0;
        double effRate = computeEffectiveHeatRateCPerHr(nowMonoSec);
        double lagMin = Math.max(5.0, Math.min(45.0, cfg.learnedLagMin));
        return Math.min(maxLead, Math.max(10.0, lagMin + (riseNeededC / effRate) * 60.0));
    }

    /** Pass-5 H3: Restore pre-existing physical relay state at service startup WITHOUT resetting runtime watchdog! */
    public synchronized void confirmInitialPhysicalRelayState(boolean logicalRelayOn, long nowMonoSec) {
        initialRelayConfirmed = true;
        confirmedRelayOn = logicalRelayOn;
        lastSwitchMonoSec = nowMonoSec;
        if (logicalRelayOn) {
            long nowWall = System.currentTimeMillis() / 1000L;
            continuousOnActive = true;
            if (cfg.continuousHeatStartWallSec > 0L && cfg.continuousHeatStartWallSec <= nowWall) {
                long elapsed = Math.min(Math.max(0L, (long) cfg.maxContinuousHeatSec), nowWall - cfg.continuousHeatStartWallSec);
                continuousOnStartMonoSec = nowMonoSec - elapsed;
            } else if (cfg.maxContinuousHeatSec > 0) {
                // Relay was already energized across crash/reboot with no persisted start -> conservatively enforce cooldown!
                continuousOnStartMonoSec = nowMonoSec - cfg.maxContinuousHeatSec;
            } else {
                continuousOnStartMonoSec = nowMonoSec;
            }
        } else {
            continuousOnActive = false;
            continuousOnStartMonoSec = 0L;
            if (cfg.continuousHeatStartWallSec != 0L) {
                cfg.continuousHeatStartWallSec = 0L;
                overtempPersistGen++;
            }
        }
    }

    /** Reconcile engine timing with confirmed physical sysfs state (logical polarity already decoded). */
    public synchronized void confirmRelayState(boolean logicalRelayOn, long nowMonoSec) {
        if (!initialRelayConfirmed) {
            initialRelayConfirmed = true;
            confirmedRelayOn = logicalRelayOn;
            lastSwitchMonoSec = nowMonoSec; // H7: Conservative initial switch timestamp
            if (logicalRelayOn) {
                continuousOnActive = true;
                long nowWall = System.currentTimeMillis() / 1000L;
                if (cfg.continuousHeatStartWallSec > 0L && cfg.continuousHeatStartWallSec <= nowWall) {
                    // Pass-6 H3: Honor persisted start time even if initial onCreate relay read returned null!
                    long elapsed = Math.min(Math.max(0L, (long) cfg.maxContinuousHeatSec), nowWall - cfg.continuousHeatStartWallSec);
                    continuousOnStartMonoSec = nowMonoSec - elapsed;
                } else {
                    continuousOnStartMonoSec = nowMonoSec;
                    cfg.continuousHeatStartWallSec = nowWall;
                    overtempPersistGen++;
                }
            } else {
                continuousOnActive = false;
                continuousOnStartMonoSec = 0L;
                if (cfg.continuousHeatStartWallSec != 0L) {
                    cfg.continuousHeatStartWallSec = 0L;
                    overtempPersistGen++;
                }
            }
            return;
        }
        if (logicalRelayOn != confirmedRelayOn) {
            confirmedRelayOn = logicalRelayOn;
            lastSwitchMonoSec = nowMonoSec;
            if (logicalRelayOn) {
                continuousOnActive = true;
                continuousOnStartMonoSec = nowMonoSec;
                cfg.continuousHeatStartWallSec = System.currentTimeMillis() / 1000L;
                overtempPersistGen++;
            } else {
                continuousOnActive = false;
                continuousOnStartMonoSec = 0L;
                if (cfg.continuousHeatStartWallSec != 0L) {
                    cfg.continuousHeatStartWallSec = 0L;
                    overtempPersistGen++;
                }
            }
        } else if (logicalRelayOn && !continuousOnActive) {
            continuousOnActive = true;
            continuousOnStartMonoSec = nowMonoSec;
            if (cfg.continuousHeatStartWallSec == 0L) {
                cfg.continuousHeatStartWallSec = System.currentTimeMillis() / 1000L;
                overtempPersistGen++;
            }
        }
    }

    /** H1: Generation-based persistence handshake (stays dirty until saveAtomic actually succeeds!). */
    public synchronized int getPendingOvertempPersistGen() {
        return overtempPersistGen != overtempAckedGen ? overtempPersistGen : 0;
    }

    public synchronized void acknowledgeOvertempPersisted(int gen) {
        if (gen > overtempAckedGen) overtempAckedGen = gen;
    }

    /** M1: Explicit target changes ALWAYS switch to manual and cancel boost/eco/away/schedule! */
    public synchronized boolean setTarget(double targetC) {
        if (!HearthConfig.isFiniteInRange(targetC, 5.0, 30.0)) return false;
        cfg.targetC = Math.round(targetC * 2.0) / 2.0;
        cfg.preset = "manual";
        boostUntilMonoSec = 0L;
        return true;
    }

    public synchronized boolean deltaEffectiveTarget(double deltaC) {
        // Never use frostProtectC (7.0C) as baseline when user taps +/- during frost_protect!
        double base = (lastDecision != null && !"frost_protect".equals(lastDecision.state))
                ? lastDecision.activeTargetC : cfg.targetC;
        return setTarget(base + deltaC);
    }

    public synchronized boolean setMode(String mode) {
        if ("heat".equals(mode) || "off".equals(mode)) {
            cfg.mode = mode;
            return true;
        }
        if ("cool".equals(mode) && cfg.coolingInstalled) {
            cfg.mode = mode;
            return true;
        }
        return false;
    }

    public synchronized boolean setPreset(String preset, long nowMonoSec) {
        if (!("schedule".equals(preset) || "manual".equals(preset) || "eco".equals(preset)
                || "away".equals(preset) || "boost".equals(preset))) {
            return false;
        }
        cfg.preset = preset;
        boostUntilMonoSec = "boost".equals(preset) ? (nowMonoSec + 3600L) : 0L;
        return true;
    }

    public Decision getLastDecision() {
        return lastDecision;
    }

    public synchronized Decision evaluateAt(long nowMonoSec) {
        Calendar cal = Calendar.getInstance();
        int dow = cal.get(Calendar.DAY_OF_WEEK);
        int minuteOfDay = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE);
        return evaluate(nowMonoSec, dow, minuteOfDay);
    }

    public synchronized Decision evaluate(long nowMonoSec, boolean weekend, int minuteOfDay) {
        int dow = weekend ? Calendar.SATURDAY : Calendar.WEDNESDAY;
        return evaluate(nowMonoSec, dow, minuteOfDay);
    }

    public synchronized Decision evaluate(long nowMonoSec, int calendarDayOfWeek, int minuteOfDay) {
        if (bootMonoSec < 0L) {
            bootMonoSec = nowMonoSec;
            if (maxRuntimeCooldownUntilMonoSec > 0L) {
                maxRuntimeCooldownUntilMonoSec = bootMonoSec + maxRuntimeCooldownUntilMonoSec;
            }
        }

        if (cfg.configCorrupt) {
            lastDecision = new Decision(false, cfg.targetC, null, "none", "config_fault",
                    false, false, false, overtempLatched, false);
            return lastDecision;
        }

        // Gather ALL fresh sensors by exact identity (H2: ble:<MAC> distinct per physical sensor!)
        Map<String, Double> freshTempsBySrc = new HashMap<>();
        Map<String, Double> freshTempsById = new HashMap<>();
        double maxFreshTemp = Double.NEGATIVE_INFINITY;
        double minFreshTemp = Double.POSITIVE_INFINITY;
        for (String src : new String[]{SRC_BLE, SRC_MQTT, SRC_HTTP, SRC_SHT3X}) {
            SensorSample s = freshSample(src, nowMonoSec);
            if (s != null) {
                double calibrated = Math.round((s.tempC + cfg.tempOffsetC) * 100.0) / 100.0;
                freshTempsBySrc.put(src, calibrated);
                freshTempsById.put(s.identity, calibrated);
                if (calibrated > maxFreshTemp) maxFreshTemp = calibrated;
                if (calibrated < minFreshTemp) minFreshTemp = calibrated;
            }
        }
        int freshCount = freshTempsBySrc.size();
        boolean disagreement = evaluateSensorDisagreement(freshTempsBySrc);

        String src = (disagreement && freshTempsBySrc.containsKey(SRC_SHT3X))
                ? SRC_SHT3X : pickSensor(nowMonoSec);
        Double cur = freshTempsBySrc.get(src);
        if (!src.equals(lastActiveSensor)) {
            recentHistory.clear();
            lastActiveSensor = src;
        }

        // 1. C2 + H2: Per-identity latched Overtemperature Cutoff!
        boolean overtempChanged = false;
        for (Map.Entry<String, Double> e : freshTempsById.entrySet()) {
            if (e.getValue() >= cfg.maxSafeTempC) {
                boolean added = overtempTriggerSources.add(e.getKey());
                if (!overtempLatched || added) {
                    overtempLatched = true;
                    overtempChanged = true;
                }
            }
        }
        if (overtempLatched && freshCount > 0) {
            double resetThreshold = cfg.maxSafeTempC - OVERTEMP_RESET_MARGIN_C;
            boolean allTriggerRecovered = true;
            if (overtempTriggerSources.isEmpty()) {
                allTriggerRecovered = maxFreshTemp <= resetThreshold;
            } else {
                for (String trigId : overtempTriggerSources) {
                    Double t = freshTempsById.get(trigId);
                    if (t == null || t > resetThreshold) {
                        allTriggerRecovered = false;
                        break;
                    }
                }
            }
            if (allTriggerRecovered && maxFreshTemp <= resetThreshold) {
                overtempLatched = false;
                overtempTriggerSources.clear();
                overtempChanged = true;
            }
        }
        if (overtempChanged) {
            cfg.overtempLatched = overtempLatched;
            cfg.overtempSources = joinSources(overtempTriggerSources);
            overtempPersistGen++;
        }

        if (overtempLatched && !"cool".equals(cfg.mode)) {
            frostLatched = false;
            ridingAlong = false;
            lastDecision = new Decision(false, cfg.targetC, cur, src, "overtemp_cutoff",
                    false, false, false, true, disagreement, false, false);
            return lastDecision;
        }

        // 2. H3: Max continuous heating 15-min cooldown watchdog applies to ALL non-cool heating (including OFF-mode frost!)
        if (!"cool".equals(cfg.mode) && cfg.maxContinuousHeatSec > 0
                && confirmedRelayOn && continuousOnActive
                && (nowMonoSec - continuousOnStartMonoSec) >= cfg.maxContinuousHeatSec) {
            long nextDeadline = nowMonoSec + MAX_RUNTIME_COOLDOWN_SEC;
            if (nextDeadline > maxRuntimeCooldownUntilMonoSec) {
                maxRuntimeCooldownUntilMonoSec = nextDeadline;
                cfg.maxRuntimeCooldownUntilWallSec = (System.currentTimeMillis() / 1000L) + MAX_RUNTIME_COOLDOWN_SEC;
                overtempPersistGen++; // Reuse durable commissioning persistence channel!
            }
        }
        if (nowMonoSec < maxRuntimeCooldownUntilMonoSec && !"cool".equals(cfg.mode)) {
            frostLatched = false;
            ridingAlong = false;
            lastDecision = new Decision(false, cfg.targetC, cur, src, "max_runtime_pause",
                    false, false, false, overtempLatched, disagreement, false, false);
            return lastDecision;
        }

        // 3. H5/M4: Hard Frost Protection with +0.5 C reset hysteresis across ALL non-cool modes
        double frostCheckTemp = (disagreement && freshTempsBySrc.containsKey(SRC_SHT3X))
                ? freshTempsBySrc.get(SRC_SHT3X) : minFreshTemp;
        if (!"cool".equals(cfg.mode) && freshCount > 0) {
            if (frostCheckTemp <= cfg.frostProtectC) {
                frostLatched = true;
            } else if (frostLatched && frostCheckTemp >= cfg.frostProtectC + FROST_RESET_HYSTERESIS_C) {
                frostLatched = false;
            }
            if (frostLatched) {
                lastDecision = new Decision(true, cfg.frostProtectC, cur, src, "frost_protect",
                        false, false, false, overtempLatched, disagreement);
                return lastDecision;
            }
        } else {
            frostLatched = false;
        }

        // 4. Explicit OFF mode (and unknown mode fallback)
        if (!"heat".equals(cfg.mode) && !("cool".equals(cfg.mode) && cfg.coolingInstalled)) {
            ridingAlong = false;
            lastDecision = new Decision(false, cfg.targetC, cur, src, "off",
                    false, false, false, overtempLatched, disagreement, false, false);
            return lastDecision;
        }

        // 5. All sensors missing or stale -> bounded startup grace, then explicit failsafe/sensor_fault
        if (cur == null) {
            if (!hasEverReceivedSensor && (nowMonoSec - bootMonoSec) < STARTUP_GRACE_SEC) {
                lastDecision = new Decision(false, cfg.targetC, null, "none", "initializing",
                        false, false, false, overtempLatched, false);
                return lastDecision;
            }
            if ("cool".equals(cfg.mode) || cfg.failsafeDutyCycle <= 0.0) {
                lastDecision = new Decision(false, cfg.targetC, null, "none", "sensor_fault",
                        true, false, false, overtempLatched, false);
                return lastDecision;
            }
            long periodSec = 1200L;
            long onWindow = Math.max(120L, (long) (periodSec * cfg.failsafeDutyCycle));
            boolean desired = (Math.floorMod(nowMonoSec, periodSec) < onWindow);
            boolean out = applyMinCycle(desired, nowMonoSec, false);
            ridingAlong = false;
            lastDecision = new Decision(out, cfg.targetC, null, "none", "failsafe",
                    true, false, false, overtempLatched, false, false, false);
            return lastDecision;
        }

        // 6. Resolve active target & adaptive early-start using real day-of-week + learned room heat rate
        boolean syncGroupEnabled = cfg.heatingSyncGroup != null && !cfg.heatingSyncGroup.trim().isEmpty();
        boolean peerPrimary = syncGroupEnabled && peerPrimaryDemandActive
                && (nowMonoSec - peerPrimaryDemandMonoSec) >= 0L
                && (nowMonoSec - peerPrimaryDemandMonoSec) <= PEER_DEMAND_TTL_SEC;
        double activeTarget = cfg.targetC;
        double syncPreHeatTarget = Double.NaN;
        boolean earlyStart = false;
        if ("boost".equals(cfg.preset)) {
            if (nowMonoSec >= boostUntilMonoSec) {
                cfg.preset = "schedule";
            } else {
                activeTarget = Math.min(30.0, cfg.targetC + 2.0);
            }
        }
        if ("eco".equals(cfg.preset)) {
            activeTarget = cfg.ecoTargetC;
        } else if ("away".equals(cfg.preset)) {
            activeTarget = cfg.awayTargetC;
        } else if ("schedule".equals(cfg.preset)) {
            double[] sched = scheduledTarget(calendarDayOfWeek, minuteOfDay);
            activeTarget = sched[0];
            double minsToNext = sched[1];
            double nextTarget = sched[2];
            int maxLead = Math.max(15, Math.min(240, cfg.earlyStartMaxLeadMin));
            if (cfg.earlyStartEnabled && "heat".equals(cfg.mode)
                    && nextTarget > activeTarget && minsToNext > 0 && minsToNext <= maxLead) {
                double riseNeeded = Math.max(0.0, nextTarget - cur);
                double leadMin = computeEarlyStartLeadMin(riseNeeded, nowMonoSec);
                if (earlyStartLatched || minsToNext <= leadMin) {
                    earlyStartLatched = true;
                    activeTarget = nextTarget;
                    earlyStart = true;
                } else if (peerPrimary && cfg.heatingSyncPreHeatMin > 0
                        && minsToNext <= Math.min(maxLead, leadMin + cfg.heatingSyncPreHeatMin)
                        && cur <= nextTarget - 0.1) {
                    // Join peer's morning pre-heat as non-primary Ride-Along!
                    syncPreHeatTarget = nextTarget;
                }
            } else {
                earlyStartLatched = false;
            }
        } else {
            earlyStartLatched = false;
        }

        // 6b. Online room heat-rate, slab dead-time lag, and overnight passive cooling-rate learning
        if ("heat".equals(cfg.mode) && confirmedRelayOn && !disagreement) {
            coolLearnStartTempC = null;
            if (heatLearnStartTempC == null || !src.equals(heatLearnSensor)) {
                heatLearnStartTempC = cur;
                heatLearnStartMonoSec = nowMonoSec;
                heatLearnSensor = src;
                heatLearnRecordedThisCycle = false;
                heatLagRecordedThisCycle = false;
            } else {
                long elapsedSec = nowMonoSec - heatLearnStartMonoSec;
                double deltaT = cur - heatLearnStartTempC;
                // Measure initial hydronic slab lag until air temperature rises +0.1 C
                if (!heatLagRecordedThisCycle && elapsedSec >= 180L && elapsedSec <= 3600L && deltaT >= 0.1) {
                    double obsLagMin = Math.max(5.0, Math.min(45.0, elapsedSec / 60.0));
                    cfg.learnedLagMin = Math.round((0.75 * cfg.learnedLagMin + 0.25 * obsLagMin) * 10.0) / 10.0;
                    heatLagRecordedThisCycle = true;
                    overtempPersistGen++;
                }
                // Learn heat rate on normal cycles (>=20m, +0.3C) OR slow cold-day cycles (>=45m, +0.15C)
                boolean normalSample = elapsedSec >= 1200L && deltaT >= 0.3;
                boolean slowColdSample = elapsedSec >= 2700L && deltaT >= 0.15;
                if (!heatLearnRecordedThisCycle && (normalSample || slowColdSample)) {
                    double obsRate = Math.max(0.25, Math.min(3.0, deltaT / (elapsedSec / 3600.0)));
                    double updated = Math.round((0.75 * cfg.learnedHeatRateCPerHr + 0.25 * obsRate) * 100.0) / 100.0;
                    cfg.learnedHeatRateCPerHr = Math.max(0.25, Math.min(3.0, updated));
                    heatLearnRecordedThisCycle = true;
                    overtempPersistGen++; // Reuse durable async config persistence channel
                }
            }
        } else {
            heatLearnStartTempC = null;
            heatLearnRecordedThisCycle = false;
            heatLagRecordedThisCycle = false;
            // Measure passive overnight cooling rate while relay is OFF (>=45m, ignoring open-window drops)
            if ("heat".equals(cfg.mode) && !confirmedRelayOn && !disagreement && nowMonoSec >= windowPauseUntilMonoSec) {
                if (coolLearnStartTempC == null || !src.equals(coolLearnSensor)) {
                    coolLearnStartTempC = cur;
                    coolLearnStartMonoSec = nowMonoSec;
                    coolLearnSensor = src;
                } else {
                    long elapsedSec = nowMonoSec - coolLearnStartMonoSec;
                    if (elapsedSec >= 2700L) {
                        double dropC = coolLearnStartTempC - cur;
                        double obsCool = dropC / (elapsedSec / 3600.0);
                        if (obsCool >= 0.0 && obsCool <= 0.80) {
                            recentCoolRateCPerHr = Math.round(obsCool * 100.0) / 100.0;
                            double baseUpdated = 0.90 * cfg.learnedBaseCoolRateCPerHr + 0.10 * obsCool;
                            cfg.learnedBaseCoolRateCPerHr = Math.round(Math.max(0.02, Math.min(0.60, baseUpdated)) * 100.0) / 100.0;
                            overtempPersistGen++;
                        }
                        coolLearnStartTempC = cur;
                        coolLearnStartMonoSec = nowMonoSec;
                    }
                }
            } else {
                coolLearnStartTempC = null;
            }
        }

        // 7. Open-window detection (heat mode only; 10-min sliding window, capped history size H4)
        if (cfg.openWindowEnabled && "heat".equals(cfg.mode)) {
            recentHistory.addLast(new SensorSample(cur, nowMonoSec, src));
            while (recentHistory.size() > MAX_HISTORY_SAMPLES
                    || (!recentHistory.isEmpty() && (nowMonoSec - recentHistory.peekFirst().monoSec) > 600L)) {
                recentHistory.removeFirst();
            }
            double dropThreshold = Math.max(0.5, Math.min(4.0, cfg.openWindowDropC));
            if (recentHistory.size() >= 2 && (recentHistory.peekFirst().tempC - cur) >= dropThreshold) {
                windowPauseUntilMonoSec = Math.max(windowPauseUntilMonoSec, nowMonoSec + 900L);
            }
            if (nowMonoSec < windowPauseUntilMonoSec) {
                ridingAlong = false;
                boolean out = applyMinCycle(false, nowMonoSec, false);
                String st = out ? "window_pause_pending" : "open_window_pause";
                lastDecision = new Decision(out, activeTarget, cur, src, st,
                        false, true, earlyStart, overtempLatched, disagreement, false, false);
                return lastDecision;
            }
        }

        // 8. Hysteresis control + Peer-to-Peer Hydronic Zone Sync (non-primary Ride-Along)
        double half = cfg.hysteresisC / 2.0;
        boolean primaryDesired = false;
        boolean syncRideDesired = false;
        double effectiveDisplayTarget = activeTarget;

        if ("heat".equals(cfg.mode)) {
            if (cur <= activeTarget - half) {
                primaryDesired = true;
            } else if (cur >= activeTarget + half) {
                primaryDesired = false;
            } else {
                // Inside deadband: retain primary demand ONLY if already heating on genuine primary demand
                primaryDesired = confirmedRelayOn && !ridingAlong;
            }

            if (primaryDesired) {
                ridingAlong = false;
            } else if (peerPrimary && !"away".equals(cfg.preset)) {
                double rideTarget = Double.isNaN(syncPreHeatTarget) ? activeTarget : syncPreHeatTarget;
                boolean belowRideTarget = ridingAlong ? (cur < rideTarget + 0.05) : (cur <= rideTarget - 0.05);
                if (belowRideTarget) {
                    syncRideDesired = true;
                    effectiveDisplayTarget = rideTarget;
                    if (!ridingAlong) {
                        ridingAlong = true;
                        rideAlongStartMonoSec = nowMonoSec;
                    }
                } else {
                    ridingAlong = false;
                }
            } else if (ridingAlong) {
                // Peer primary demand ended: respect minimum wax-actuator dwell before closing, unless at target
                boolean atOwnTarget = cur >= activeTarget + 0.05;
                if (!atOwnTarget && confirmedRelayOn && (nowMonoSec - rideAlongStartMonoSec) < RIDE_ALONG_MIN_DWELL_SEC) {
                    syncRideDesired = true;
                } else {
                    ridingAlong = false;
                }
            }
        } else if ("cool".equals(cfg.mode) && cfg.coolingInstalled) {
            ridingAlong = false;
            if (cur >= activeTarget + half) primaryDesired = true;
            else if (cur <= activeTarget - half) primaryDesired = false;
            else primaryDesired = confirmedRelayOn;
        } else {
            ridingAlong = false;
        }

        boolean desired = primaryDesired || syncRideDesired;
        boolean out = applyMinCycle(desired, nowMonoSec, false);
        boolean outPrimary = out && primaryDesired && "heat".equals(cfg.mode);
        boolean outSyncRide = out && !primaryDesired && syncRideDesired;
        if (!out) ridingAlong = false;
        String state = outSyncRide ? "sync_heating"
                : (out ? ("heat".equals(cfg.mode) ? "heating" : "cooling") : "idle");
        lastDecision = new Decision(out, effectiveDisplayTarget, cur, src, state,
                false, false, earlyStart || (outSyncRide && !Double.isNaN(syncPreHeatTarget)),
                overtempLatched, disagreement, outPrimary, outSyncRide);
        return lastDecision;
    }

    private static String joinSources(Set<String> s) {
        StringBuilder sb = new StringBuilder();
        for (String item : s) {
            if (sb.length() > 0) sb.append(',');
            sb.append(item);
        }
        return sb.toString();
    }

    private SensorSample freshSample(String src, long nowMonoSec) {
        SensorSample s = sensors.get(src);
        if (s == null) return null;
        int timeout = SRC_BLE.equals(src) ? cfg.bleSensorTimeoutSec : cfg.sensorTimeoutSec;
        long age = nowMonoSec - s.monoSec;
        return (age >= 0L && age <= timeout) ? s : null;
    }

    private boolean evaluateSensorDisagreement(Map<String, Double> freshTempsBySrc) {
        if (freshTempsBySrc.size() < 2) {
            sensorDisagreementLatched = false;
            return false;
        }
        Double sht = freshTempsBySrc.get(SRC_SHT3X);
        double extMin = Double.POSITIVE_INFINITY;
        double extMax = Double.NEGATIVE_INFINITY;
        int extCount = 0;
        for (String s : new String[]{SRC_BLE, SRC_MQTT, SRC_HTTP}) {
            Double v = freshTempsBySrc.get(s);
            if (v != null) {
                extCount++;
                if (v < extMin) extMin = v;
                if (v > extMax) extMax = v;
            }
        }
        double selfHeatLimit = sensorDisagreementLatched
                ? (SENSOR_DISAGREEMENT_SELFHEAT_C - SENSOR_DISAGREEMENT_HYSTERESIS_C)
                : SENSOR_DISAGREEMENT_SELFHEAT_C;
        double strictLimit = sensorDisagreementLatched
                ? (SENSOR_DISAGREEMENT_STRICT_C - SENSOR_DISAGREEMENT_HYSTERESIS_C)
                : SENSOR_DISAGREEMENT_STRICT_C;

        boolean bad = false;
        if (extCount >= 2 && (extMax - extMin) > strictLimit) {
            bad = true;
        }
        if (sht != null && extCount >= 1) {
            if ((extMax - sht) > strictLimit) bad = true;
            if ((sht - extMin) > selfHeatLimit) bad = true;
        }
        sensorDisagreementLatched = bad;
        return bad;
    }

    private String pickSensor(long nowMonoSec) {
        if (freshSample(SRC_BLE, nowMonoSec) != null) return SRC_BLE;
        if (freshSample(SRC_MQTT, nowMonoSec) != null) return SRC_MQTT;
        if (freshSample(SRC_HTTP, nowMonoSec) != null) return SRC_HTTP;
        if (freshSample(SRC_SHT3X, nowMonoSec) != null) return SRC_SHT3X;
        return "none";
    }

    private static boolean isWeekendDow(int calendarDow) {
        return calendarDow == Calendar.SATURDAY || calendarDow == Calendar.SUNDAY;
    }

    private static int prevDow(int dow) {
        return dow == Calendar.SUNDAY ? Calendar.SATURDAY : (dow - 1);
    }

    private static int nextDow(int dow) {
        return dow == Calendar.SATURDAY ? Calendar.SUNDAY : (dow + 1);
    }

    private boolean isWorkDay(int calendarDow) {
        return cfg.weekendWorkEnabled || !isWeekendDow(calendarDow);
    }

    /**
     * Built-in configurable working-hours schedule:
     *   - Working days [workStartMinute, workEndMinute) -> workTargetC (default 21.0 C, Mon-Fri 09:00-18:00)
     *   - All other times & non-working weekends -> fallbackTargetC (default 19.0 C)
     * Returns {currentTargetC, minsToNextTransition, nextTargetC}.
     */
    private double[] scheduledTarget(int calendarDow, int minuteOfDay) {
        int ws = Math.max(0, Math.min(1439, cfg.workStartMinute));
        int we = Math.max(0, Math.min(1439, cfg.workEndMinute));
        double workT = cfg.workTargetC;
        double fallT = cfg.fallbackTargetC;
        if (ws >= we) {
            // Degenerate or disabled work window -> constant fallback target
            return new double[]{fallT, -1.0, fallT};
        }
        boolean workToday = isWorkDay(calendarDow);
        if (workToday && minuteOfDay >= ws && minuteOfDay < we) {
            return new double[]{workT, (double) (we - minuteOfDay), fallT};
        }
        if (workToday && minuteOfDay < ws) {
            return new double[]{fallT, (double) (ws - minuteOfDay), workT};
        }
        // After workEnd (or non-working day): find next working day's workStartMinute
        int dow = calendarDow;
        int daysAhead = 0;
        for (int step = 1; step <= 7; step++) {
            dow = nextDow(dow);
            if (isWorkDay(dow)) {
                daysAhead = step;
                break;
            }
        }
        if (daysAhead <= 0) {
            return new double[]{fallT, -1.0, fallT};
        }
        double minsToNext = (1440 - minuteOfDay) + (daysAhead - 1) * 1440.0 + ws;
        return new double[]{fallT, minsToNext, workT};
    }

    private boolean applyMinCycle(boolean desired, long nowMonoSec, boolean force) {
        if (desired == confirmedRelayOn || force) return desired;
        if ((nowMonoSec - lastSwitchMonoSec) < 120L) return confirmedRelayOn;
        return desired;
    }
}
