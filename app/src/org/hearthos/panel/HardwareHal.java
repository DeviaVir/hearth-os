package org.hearthos.panel;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Safety-hardened hardware abstraction layer for Shelly Wall Display Gen 1 (X1 / MT6580).
 *
 * Key safety guarantees:
 *   - Every relay write performs an immediate sysfs read-back verification.
 *   - On write or read-back mismatch, sets actuatorFault=true and never lies about relay state.
 *   - Backlight readback reconciles actual physical brightness; screen self-heating compensation
 *     integrates over monotonic nanoTime (immune to NTP/DST wall-clock jumps!).
 *   - writeSafeOff(relayInverted) provides an emergency safe-de-energize path for crash handlers.
 *   - Rejects NaN, Infinite, or out-of-range SHT3x readings (-40..85 C, 0..100 %RH).
 */
public final class HardwareHal {
    public static final String DEFAULT_RELAY0 = "/sys/devices/platform/leds/red_enable";
    public static final String DEFAULT_BACKLIGHT = "/sys/devices/platform/leds-mt65xx/leds/lcd-backlight/brightness";
    public static final String DEFAULT_SHT3X = "/sys/devices/platform/sht3x-user/sht3x_access";
    public static final String DEFAULT_CPU_THERMAL = "/sys/class/thermal/thermal_zone0/temp";
    public static final String DEFAULT_PROC_MEMINFO = "/proc/meminfo";

    private static final double THERMAL_TAU_SEC = 360.0; // ~6 min PCB thermal inertia time constant

    private final File relay0Path;
    private final File backlightPath;
    private final File sht3xPath;
    private final File cpuThermalPath;
    private final File procMemInfoPath;

    private volatile Boolean confirmedRelay0 = null;
    private volatile boolean actuatorFault = false;
    private volatile String lastActuatorError = "";
    private volatile int confirmedBacklight = 150;
    private double thermalOffsetC = 1.1;
    private long lastThermalMonoNs = System.nanoTime();

    public static final class Sht3xReading {
        public final double rawTempC;
        public final double compensatedTempC;
        public final double humidityPct;
        public final double compensationC;

        public Sht3xReading(double rawTempC, double compensatedTempC, double humidityPct, double compensationC) {
            this.rawTempC = rawTempC;
            this.compensatedTempC = compensatedTempC;
            this.humidityPct = humidityPct;
            this.compensationC = compensationC;
        }
    }

    public static final class BTHomeReading {
        public final Double temperatureC;
        public final Double humidityPct;
        public final Integer batteryPct;
        public final Integer packetId;
        public final Integer buttonEvent;
        public final boolean triggerBased;

        public BTHomeReading(Double temperatureC, Double humidityPct, Integer batteryPct,
                             Integer packetId, Integer buttonEvent, boolean triggerBased) {
            this.temperatureC = temperatureC;
            this.humidityPct = humidityPct;
            this.batteryPct = batteryPct;
            this.packetId = packetId;
            this.buttonEvent = buttonEvent;
            this.triggerBased = triggerBased;
        }
    }

    /** Pure-Java BTHome v2 parser (supports compact Shelly BLU H&T 0x45/0x2E/0x3A + hi-res 0x02/0x03). */
    public static BTHomeReading parseBTHomeV2(byte[] data) {
        if (data == null || data.length < 2) return null;
        int info = data[0] & 0xFF;
        if ((info & 0x01) != 0) return null; // Encrypted BTHome unsupported without bindkey
        if (((info >> 5) & 0x07) != 2) return null; // Must be BTHome v2
        boolean triggerBased = (info & 0x04) != 0;

        Double tempC = null, humPct = null;
        Integer battPct = null, pktId = null, btnEvt = null;
        int i = 1;
        while (i < data.length) {
            int objId = data[i++] & 0xFF;
            if (objId == 0x00) {
                if (i >= data.length) return null;
                pktId = data[i++] & 0xFF;
            } else if (objId == 0x01) {
                if (i >= data.length) return null;
                int b = data[i++] & 0xFF;
                if (b > 100) return null;
                battPct = b;
            } else if (objId == 0x02) {
                if (i + 1 >= data.length) return null;
                int raw = (data[i] & 0xFF) | (data[i + 1] << 8);
                i += 2; tempC = raw * 0.01;
            } else if (objId == 0x45) {
                if (i + 1 >= data.length) return null;
                int raw = (data[i] & 0xFF) | (data[i + 1] << 8);
                i += 2; tempC = raw * 0.1;
            } else if (objId == 0x03) {
                if (i + 1 >= data.length) return null;
                int raw = (data[i] & 0xFF) | ((data[i + 1] & 0xFF) << 8);
                i += 2;
                double h = raw * 0.01;
                if (h < 0.0 || h > 100.0) return null;
                humPct = h;
            } else if (objId == 0x2E) {
                if (i >= data.length) return null;
                int h = data[i++] & 0xFF;
                if (h > 100) return null;
                humPct = (double) h;
            } else if (objId == 0x3A) {
                if (i >= data.length) return null;
                btnEvt = data[i++] & 0xFF;
            } else if (objId == 0x04) {
                if (i + 2 >= data.length) return null;
                i += 3;
            } else if (objId == 0x05) {
                if (i + 2 >= data.length) return null;
                i += 3;
            } else {
                return null; // Reject unknown/malformed trailing objects strictly
            }
        }
        return new BTHomeReading(tempC, humPct, battPct, pktId, btnEvt, triggerBased);
    }

    public HardwareHal() {
        this(new File(DEFAULT_RELAY0), new File(DEFAULT_BACKLIGHT), new File(DEFAULT_SHT3X),
                new File(DEFAULT_CPU_THERMAL), new File(DEFAULT_PROC_MEMINFO));
    }

    public HardwareHal(String sysfsRoot) {
        this(new File(sysfsRoot));
    }

    public HardwareHal(File sysfsRoot) {
        this(
                new File(sysfsRoot, "sys/devices/platform/leds/red_enable"),
                new File(sysfsRoot, "sys/devices/platform/leds-mt65xx/leds/lcd-backlight/brightness"),
                new File(sysfsRoot, "sys/devices/platform/sht3x-user/sht3x_access"),
                new File(sysfsRoot, "sys/class/thermal/thermal_zone0/temp"),
                new File(sysfsRoot, "proc/meminfo"));
    }

    public HardwareHal(File relay0, File backlight, File sht3x, File cpuThermal) {
        this(relay0, backlight, sht3x, cpuThermal, new File(DEFAULT_PROC_MEMINFO));
    }

    public HardwareHal(File relay0, File backlight, File sht3x, File cpuThermal, File procMemInfo) {
        this.relay0Path = relay0;
        this.backlightPath = backlight;
        this.sht3xPath = sht3x;
        this.cpuThermalPath = cpuThermal;
        this.procMemInfoPath = procMemInfo;
        readRelay0Confirmed();
        readBacklightConfirmed();
    }

    /** Atomic result of a relay write + immediate readback verification (H10). */
    public static final class RelayResult {
        public final boolean writeOk;
        public final Boolean confirmedPhysical;
        public final boolean actuatorFault;

        public RelayResult(boolean writeOk, Boolean confirmedPhysical, boolean actuatorFault) {
            this.writeOk = writeOk;
            this.confirmedPhysical = confirmedPhysical;
            this.actuatorFault = actuatorFault;
        }
    }

    /**
     * Write physical relay state and IMMEDIATELY verify by reading back sysfs atomically.
     */
    public synchronized RelayResult setRelay0Atomic(boolean physicalOn) {
        String desired = physicalOn ? "1" : "0";
        if (!writeSysfs(relay0Path, desired)) {
            actuatorFault = true;
            lastActuatorError = "Failed writing " + relay0Path.getAbsolutePath();
            return new RelayResult(false, readRelay0Confirmed(), true);
        }
        Boolean actual = readRelay0Confirmed();
        if (actual == null || actual != physicalOn) {
            actuatorFault = true;
            lastActuatorError = "Read-back mismatch on " + relay0Path.getAbsolutePath()
                    + " (expected=" + desired + ", actual=" + actual + ")";
            return new RelayResult(false, actual, true);
        }
        actuatorFault = false;
        lastActuatorError = "";
        return new RelayResult(true, actual, false);
    }

    public synchronized boolean setRelay0(boolean physicalOn) {
        return setRelay0Atomic(physicalOn).writeOk;
    }

    /** Emergency safe logical OFF helper for uncaught exception / fatal tick handlers. */
    public boolean writeSafeOff(boolean relayInverted) {
        return setRelay0(relayInverted); // logical OFF => physical false (normal) or true (inverted)
    }

    /** Reads current physical relay state directly from sysfs (null if unreadable). */
    public Boolean readRelay0Confirmed() {
        String raw = readSysfs(relay0Path);
        if (raw == null) return null;
        String t = raw.trim();
        if ("1".equals(t)) {
            confirmedRelay0 = Boolean.TRUE;
            return Boolean.TRUE;
        }
        if ("0".equals(t)) {
            confirmedRelay0 = Boolean.FALSE;
            return Boolean.FALSE;
        }
        return null;
    }

    public boolean getRelay0() {
        return Boolean.TRUE.equals(confirmedRelay0);
    }

    public boolean hasActuatorFault() { return actuatorFault; }
    public String getLastActuatorError() { return lastActuatorError; }

    public synchronized boolean setBacklight(int brightness) {
        int clamped = Math.max(0, Math.min(255, brightness));
        updateThermalModel();
        boolean ok = writeSysfs(backlightPath, String.valueOf(clamped));
        readBacklightConfirmed();
        return ok;
    }

    public int readBacklightConfirmed() {
        String raw = readSysfs(backlightPath);
        if (raw != null) {
            try {
                int v = Integer.parseInt(raw.trim());
                if (v >= 0 && v <= 255) {
                    confirmedBacklight = v;
                }
            } catch (Exception ignored) {
            }
        }
        return confirmedBacklight;
    }

    public int getBacklight() {
        return confirmedBacklight;
    }

    private synchronized void updateThermalModel() {
        long nowNs = System.nanoTime();
        double dtSec = Math.max(0.0, (nowNs - lastThermalMonoNs) / 1_000_000_000.0);
        lastThermalMonoNs = nowNs;
        if (dtSec > 3600.0) dtSec = 3600.0;
        double targetOffset = 0.55 + (confirmedBacklight / 255.0) * 1.45;
        double alpha = 1.0 - Math.exp(-dtSec / THERMAL_TAU_SEC);
        thermalOffsetC += (targetOffset - thermalOffsetC) * alpha;
    }

    public synchronized double currentThermalCompensationC() {
        readBacklightConfirmed();
        updateThermalModel();
        return thermalOffsetC;
    }

    public Sht3xReading readSht3x() {
        String raw = readSysfs(sht3xPath);
        if (raw == null || raw.isEmpty()) return null;
        try {
            String[] parts = raw.trim().split("[: ,]+");
            if (parts.length < 2) return null;
            double rawT = Double.parseDouble(parts[0]);
            double hum = Double.parseDouble(parts[1]);
            // Live Shelly X1 sht3x_access returns integer millidegrees:millipercent (e.g. "22350:26180" -> 22.35C, 26.18%RH)
            boolean isIntPair = parts[0].indexOf('.') < 0 && parts[1].indexOf('.') < 0;
            if (isIntPair && (Math.abs(rawT) > 100.0 || hum > 100.0)) {
                rawT /= 1000.0;
                hum /= 1000.0;
            }
            if (!HearthConfig.isFiniteInRange(rawT, -40.0, 85.0)
                    || !HearthConfig.isFiniteInRange(hum, 0.0, 100.0)) {
                return null;
            }
            double comp = currentThermalCompensationC();
            double compT = Math.round((rawT - comp) * 100.0) / 100.0;
            return new Sht3xReading(rawT, compT, hum, Math.round(comp * 100.0) / 100.0);
        } catch (Exception e) {
            return null;
        }
    }

    public double readCpuTempC() {
        double v = parseThermalTempC(readSysfs(cpuThermalPath));
        if (!Double.isNaN(v)) return v;
        // On MT6580 Wall Display (no Li-Po battery), thermal_zone0 (mtktsbattery) reads -127000;
        // scan thermal_zone1..9 for mtktscpu / cpu-sysrst when using default sysfs paths.
        if (DEFAULT_CPU_THERMAL.equals(cpuThermalPath.getPath())) {
            double fallback = Double.NaN;
            for (int i = 0; i <= 9; i++) {
                File dir = new File("/sys/class/thermal/thermal_zone" + i);
                double zt = parseThermalTempC(readSysfs(new File(dir, "temp")));
                if (Double.isNaN(zt)) continue;
                String type = readSysfs(new File(dir, "type"));
                if (type != null && type.toLowerCase(java.util.Locale.US).contains("cpu")) {
                    return zt;
                }
                if (Double.isNaN(fallback)) fallback = zt;
            }
            return fallback;
        }
        return Double.NaN;
    }

    private static double parseThermalTempC(String raw) {
        if (raw == null || raw.isEmpty()) return Double.NaN;
        try {
            double v = Double.parseDouble(raw.trim());
            if (!Double.isFinite(v)) return Double.NaN;
            if (Math.abs(v) > 200.0) v /= 1000.0;
            if (v < -40.0 || v > 125.0) return Double.NaN; // Reject MTK -127 C battery-absent sentinel
            return Math.round(v * 100.0) / 100.0;
        } catch (Exception e) {
            return Double.NaN;
        }
    }

    public static final class MemInfo {
        public final int totalMb;
        public final int freeMb;
        public final int availableMb;
        public final int cachedMb;
        public final int usedMb;

        public MemInfo(int totalMb, int freeMb, int availableMb, int cachedMb) {
            this.totalMb = Math.max(0, totalMb);
            this.freeMb = Math.max(0, freeMb);
            this.availableMb = Math.max(0, availableMb);
            this.cachedMb = Math.max(0, cachedMb);
            this.usedMb = Math.max(0, this.totalMb - this.availableMb);
        }
    }

    /** Parse Linux /proc/meminfo into MiB totals (falls back to Free+Buffers+Cached when MemAvailable absent). */
    public static MemInfo parseMemInfoFile(File memInfoFile) {
        if (memInfoFile == null || !memInfoFile.exists()) return null;
        long totalKb = -1L, freeKb = -1L, availKb = -1L, buffersKb = 0L, cachedKb = 0L;
        try (BufferedReader br = new BufferedReader(new FileReader(memInfoFile))) {
            String line;
            while ((line = br.readLine()) != null) {
                int colon = line.indexOf(':');
                if (colon <= 0) continue;
                String key = line.substring(0, colon).trim();
                String rest = line.substring(colon + 1).trim();
                int sp = rest.indexOf(' ');
                String numStr = sp > 0 ? rest.substring(0, sp) : rest;
                long val;
                try {
                    val = Long.parseLong(numStr);
                } catch (Exception ignored) {
                    continue;
                }
                if ("MemTotal".equals(key)) totalKb = val;
                else if ("MemFree".equals(key)) freeKb = val;
                else if ("MemAvailable".equals(key)) availKb = val;
                else if ("Buffers".equals(key)) buffersKb = val;
                else if ("Cached".equals(key)) cachedKb = val;
            }
        } catch (Exception e) {
            return null;
        }
        if (totalKb <= 0L) return null;
        if (freeKb < 0L) freeKb = 0L;
        if (availKb < 0L) availKb = freeKb + buffersKb + cachedKb;
        return new MemInfo(
                (int) Math.round(totalKb / 1024.0),
                (int) Math.round(freeKb / 1024.0),
                (int) Math.round(availKb / 1024.0),
                (int) Math.round((buffersKb + cachedKb) / 1024.0));
    }

    public MemInfo readMemInfo() {
        return parseMemInfoFile(procMemInfoPath);
    }

    /** Strict allowlist validation for Android system property names/values (prevents injection). */
    public static boolean isValidSysPropToken(String s) {
        if (s == null || s.isEmpty() || s.length() > 64) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-';
            if (!ok) return false;
        }
        return true;
    }

    /** Read an Android system property via /system/bin/getprop (never invokes a shell). */
    public static String getProp(String key) {
        if (!isValidSysPropToken(key)) return "";
        Process p = null;
        try {
            p = new ProcessBuilder("/system/bin/getprop", key).redirectErrorStream(true).start();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line = br.readLine();
                p.waitFor();
                return line == null ? "" : line.trim();
            }
        } catch (Exception e) {
            return "";
        } finally {
            if (p != null) {
                try { p.destroy(); } catch (Exception ignored) {}
            }
        }
    }

    /**
     * Write an Android system property via /system/bin/setprop (works on Shelly X1 where stock
     * iptables.rc sets SELinux permissive and /init property_service checks SELinux only).
     */
    public static boolean setProp(String key, String value) {
        if (!isValidSysPropToken(key) || !isValidSysPropToken(value)) return false;
        Process p = null;
        try {
            p = new ProcessBuilder("/system/bin/setprop", key, value).redirectErrorStream(true).start();
            int rc = p.waitFor();
            return rc == 0;
        } catch (Exception e) {
            return false;
        } finally {
            if (p != null) {
                try { p.destroy(); } catch (Exception ignored) {}
            }
        }
    }

    /** Probe whether a local TCP port (e.g. adbd 5555) is actively accepting connections. */
    public static boolean isLocalTcpPortOpen(int port, int timeoutMs) {
        if (port < 1 || port > 65535) return false;
        try (Socket sock = new Socket()) {
            sock.connect(new InetSocketAddress("127.0.0.1", port), Math.max(50, Math.min(2000, timeoutMs)));
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static String readSysfs(File f) {
        if (f == null || !f.exists()) return null;
        try (BufferedReader br = new BufferedReader(new FileReader(f))) {
            return br.readLine();
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean writeSysfs(File f, String val) {
        if (f == null) return false;
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(val.getBytes(StandardCharsets.US_ASCII));
            fos.flush();
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
