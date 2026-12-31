import org.hearthos.panel.*;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Calendar;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Comprehensive JVM verification suite testing ALL Pass-1 & Pass-2 security, safety,
 * protocol, and 24-hour winter soak invariants directly on production Java classes.
 */
public final class HearthJavaTests {
    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAIL: " + msg);
    }

    public static void main(String[] args) throws Exception {
        String manifestJson = new String(Files.readAllBytes(new File(args[0]).toPath()), StandardCharsets.UTF_8);
        String pubKeyHex = args[1].trim();
        byte[] btHiRes = Ed25519Verifier.hexToBytes(args[2].trim());
        byte[] btCompactBtn = Ed25519Verifier.hexToBytes(args[3].trim());
        String sysfsRoot = args[4];
        String hueBaseUrl = args[5];
        int mqttPort = Integer.parseInt(args[6]);
        int castPort = Integer.parseInt(args[7]);
        String tmpDir = args[8];

        // 1. Official RFC 8032 Section 7.1 TEST 1 + small-order pubkey rejection + strict hex
        byte[] rfcPub = Ed25519Verifier.hexToBytes("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a");
        byte[] rfcSig = Ed25519Verifier.hexToBytes(
                "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155"
                + "5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b");
        check(Ed25519Verifier.verify(rfcPub, new byte[0], rfcSig), "RFC 8032 vector #1 failed!");
        byte[] smallOrderPub = Ed25519Verifier.hexToBytes("0100000000000000000000000000000000000000000000000000000000000000");
        byte[] zeroSig = new byte[64];
        zeroSig[0] = 1;
        check(!Ed25519Verifier.verify(smallOrderPub, "anything".getBytes(StandardCharsets.UTF_8), zeroSig),
                "Small-order public key must be rejected!");
        boolean badHexRejected = false;
        try { Ed25519Verifier.hexToBytes("+a"); } catch (IllegalArgumentException e) { badHexRejected = true; }
        check(badHexRejected, "hexToBytes must reject '+a'");

        // 2. Cross-language Ed25519 OTA manifest + anti-downgrade check
        OtaManager.VerifiedManifest vm = OtaManager.verifySignedManifestJson(manifestJson, pubKeyHex, OtaManager.CURRENT_VERSION_CODE);
        check(OtaManager.CURRENT_VERSION.equals(vm.version) && vm.versionCode == OtaManager.CURRENT_VERSION_CODE, "Verified manifest mismatch");
        boolean downgradeBlocked = false;
        try { OtaManager.verifySignedManifestJson(manifestJson, pubKeyHex, OtaManager.CURRENT_VERSION_CODE + 1); } catch (SecurityException e) { downgradeBlocked = true; }
        check(downgradeBlocked, "Downgrade manifest must be rejected");
        boolean tamperedBlocked = false;
        try { OtaManager.verifySignedManifestJson(manifestJson.replace(OtaManager.CURRENT_VERSION, "9.9.9"), pubKeyHex, OtaManager.CURRENT_VERSION_CODE); } catch (SecurityException e) { tamperedBlocked = true; }
        check(tamperedBlocked, "Tampered manifest must throw SecurityException");

        // 3. BTHome v2 high-res AND compact+button (0x2E/0x3A/0x45)
        HardwareHal.BTHomeReading bt1 = HardwareHal.parseBTHomeV2(btHiRes);
        check(bt1.temperatureC != null && Math.abs(bt1.temperatureC - 19.75) < 0.001, "HiRes temp mismatch");
        HardwareHal.BTHomeReading bt2 = HardwareHal.parseBTHomeV2(btCompactBtn);
        check(bt2.triggerBased && bt2.buttonEvent == 1 && Math.abs(bt2.temperatureC - 21.4) < 0.01, "Compact+button BTHome mismatch");

        // 4. HearthConfig persistence (F33 hueCertPinSha256 + overtempLatched + corrupt failsafe F04)
        File cfgDisk = new File(tmpDir, "cfg-roundtrip.json");
        HearthConfig cSave = new HearthConfig();
        cSave.hueBridgeIp = "192.168.1.20";
        cSave.hueAppKey = "secret-hue-key";
        cSave.hueCertPinSha256 = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        cSave.relayInverted = true;
        cSave.overtempLatched = true;
        check(cSave.saveAtomic(cfgDisk), "saveAtomic failed");
        HearthConfig cLoad = HearthConfig.load(cfgDisk);
        check(cSave.hueCertPinSha256.equals(cLoad.hueCertPinSha256), "F33: hueCertPinSha256 MUST survive disk roundtrip!");
        check(cLoad.relayInverted && cLoad.overtempLatched && !cLoad.configCorrupt, "Safety fields lost on load");

        File corruptDir = new File(tmpDir, "corrupt-inv");
        corruptDir.mkdirs();
        File invCfgFile = new File(corruptDir, "config.json");
        HearthConfig invInit = new HearthConfig();
        invInit.relayInverted = true;
        check(invInit.saveAtomic(invCfgFile), "Initial inverted saveAtomic failed");
        // Corrupt config.json while commissioning.json survives -> C1 MUST recover relayInverted=true!
        Files.write(invCfgFile.toPath(), "{corrupt-json".getBytes(StandardCharsets.UTF_8));
        HearthConfig cRecovered = HearthConfig.load(invCfgFile);
        check(cRecovered.configCorrupt && cRecovered.polarityKnown && cRecovered.relayInverted,
                "C1: Corrupt config must recover relayInverted=true from commissioning.json!");
        check(!cRecovered.saveAtomic(invCfgFile), "Mythos H2: saveAtomic MUST refuse to overwrite corrupt config!");

        // Corrupt config with NO commissioning.json -> polarityKnown MUST be false across 1st AND 2nd restarts (Pass-4 C1)!
        File bareCorruptDir = new File(tmpDir, "corrupt-bare");
        bareCorruptDir.mkdirs();
        File corruptFile = new File(bareCorruptDir, "config.json");
        Files.write(corruptFile.toPath(), "{not-valid-json".getBytes(StandardCharsets.UTF_8));
        HearthConfig cCorrupt = HearthConfig.load(corruptFile);
        check(cCorrupt.configCorrupt && !cCorrupt.polarityKnown && "off".equals(cCorrupt.mode),
                "C1: corrupt config without commissioning backup must set polarityKnown=false!");
        // 2nd restart after quarantine moved config.json -> config.corrupt.lock MUST keep fault active!
        HearthConfig cCorrupt2 = HearthConfig.load(corruptFile);
        check(cCorrupt2.configCorrupt && !cCorrupt2.polarityKnown && "off".equals(cCorrupt2.mode),
                "Pass-4 C1: 2nd restart after corrupt config MUST stay in configCorrupt with polarityKnown=false!");
        ThermostatEngine teCorrupt = new ThermostatEngine(cCorrupt2);
        teCorrupt.updateSensor(ThermostatEngine.SRC_SHT3X, 10.0, 100L);
        check(!teCorrupt.evaluate(100L, false, 600).relayOn, "Corrupt config must NEVER energize heating!");

        // Pass-4 Mythos #2: Empty {} commissioning.json MUST be rejected (explicit boolean relayInverted required)!
        File emptyCommDir = new File(tmpDir, "corrupt-empty-comm");
        emptyCommDir.mkdirs();
        Files.write(new File(emptyCommDir, "commissioning.json").toPath(), "{}".getBytes(StandardCharsets.UTF_8));
        File emptyCommCfg = new File(emptyCommDir, "config.json");
        Files.write(emptyCommCfg.toPath(), "{broken".getBytes(StandardCharsets.UTF_8));
        HearthConfig cEmptyComm = HearthConfig.load(emptyCommCfg);
        check(cEmptyComm.configCorrupt && !cEmptyComm.polarityKnown,
                "Pass-4 Mythos #2: empty {} commissioning.json must NOT set polarityKnown=true!");

        // Pass-5 H1: If lock creation fails (read-only dir), corrupt config MUST stay unquarantined so restart #2 stays locked!
        File roDir = new File(tmpDir, "corrupt-ro");
        roDir.mkdirs();
        File roCfg = new File(roDir, "config.json");
        Files.write(roCfg.toPath(), "{bad-json".getBytes(StandardCharsets.UTF_8));
        roDir.setWritable(false);
        try {
            HearthConfig r1 = HearthConfig.load(roCfg);
            HearthConfig r2 = HearthConfig.load(roCfg);
            check(r1.configCorrupt && !r1.polarityKnown && "off".equals(r1.mode), "Pass-5 H1: load 1 failed");
            check(r2.configCorrupt && !r2.polarityKnown && "off".equals(r2.mode) && roCfg.exists(),
                    "Pass-5 H1: load 2 MUST remain corrupt when lock write fails!");
        } finally {
            roDir.setWritable(true);
        }

        // Pass-5 H2: Divergent dual-file save (commissioning latched, main unlatched) MUST preserve overtemp latch!
        File divDir = new File(tmpDir, "divergent-ot");
        divDir.mkdirs();
        File divCfg = new File(divDir, "config.json");
        HearthConfig divBase = new HearthConfig();
        divBase.relayInverted = true;
        divBase.overtempLatched = false;
        check(divBase.saveAtomic(divCfg), "divBase save failed");
        // Simulate power loss after commissioning.json wrote overtempLatched=true, before config.json renamed!
        Files.write(new File(divDir, "commissioning.json").toPath(),
                "{\"relayInverted\":true,\"coolingInstalled\":false,\"overtempLatched\":true,\"overtempSources\":\"internal_sht3x\",\"maxRuntimeCooldownUntilWallSec\":0,\"continuousHeatStartWallSec\":0}"
                        .getBytes(StandardCharsets.UTF_8));
        HearthConfig divLoaded = HearthConfig.load(divCfg);
        check(divLoaded.overtempLatched && "internal_sht3x".equals(divLoaded.overtempSources) && divLoaded.needsMigrationSave,
                "Pass-5 H2: divergent commissioning overtemp latch MUST be preserved on load!");

        // Pass-6 CRITICAL: "relayInverted":null in config.json MUST fault & preserve commissioning relayInverted=true!
        File nullPolDir = new File(tmpDir, "null-polarity");
        nullPolDir.mkdirs();
        File nullPolCfg = new File(nullPolDir, "config.json");
        HearthConfig npInit = new HearthConfig();
        npInit.relayInverted = true;
        check(npInit.saveAtomic(nullPolCfg), "npInit save failed");
        Files.write(nullPolCfg.toPath(), "{\"relayInverted\":null,\"mode\":\"heat\"}".getBytes(StandardCharsets.UTF_8));
        HearthConfig npLoaded = HearthConfig.load(nullPolCfg);
        check(npLoaded.configCorrupt && npLoaded.polarityKnown && npLoaded.relayInverted && "off".equals(npLoaded.mode),
                "Pass-6 CRITICAL: non-boolean relayInverted:null MUST fault and keep commissioning relayInverted=true!");

        // 5. HardwareHal: verified write/readback, live-X1 millidegree sht3x_access, AND honest actuatorFault
        HardwareHal hal = new HardwareHal(sysfsRoot);
        check(hal.setRelay0(true) && hal.getRelay0() && !hal.hasActuatorFault(), "Valid sysfs relay write failed");
        check(hal.writeSafeOff(false) && !hal.getRelay0(), "writeSafeOff failed");
        // Live Shelly X1 sht3x_access returns integer millidegrees:millipercent (e.g. "22350:26180")
        File milliSht = new File(tmpDir, "sht3x_milli");
        Files.write(milliSht.toPath(), "22350:26180\n".getBytes(StandardCharsets.UTF_8));
        HardwareHal milliHal = new HardwareHal(
                new File(sysfsRoot, "sys/devices/platform/leds/red_enable"),
                new File(sysfsRoot, "sys/devices/platform/leds-mt65xx/leds/lcd-backlight/brightness"),
                milliSht,
                new File(sysfsRoot, "sys/class/thermal/thermal_zone0/temp"));
        HardwareHal.Sht3xReading mRead = milliHal.readSht3x();
        check(mRead != null && Math.abs(mRead.rawTempC - 22.35) < 0.001 && Math.abs(mRead.humidityPct - 26.18) < 0.001,
                "v0.5.1 live-X1 millidegree sht3x_access 22350:26180 parsing failed!");
        Files.write(milliSht.toPath(), "-5200:42500\n".getBytes(StandardCharsets.UTF_8));
        HardwareHal.Sht3xReading mNeg = milliHal.readSht3x();
        check(mNeg != null && Math.abs(mNeg.rawTempC - (-5.20)) < 0.001 && Math.abs(mNeg.humidityPct - 42.50) < 0.001,
                "v0.5.1 negative millidegree sht3x_access -5200:42500 parsing failed!");
        HardwareHal brokenHal = new HardwareHal("/nonexistent-hearth-sysfs-path");
        check(!brokenHal.setRelay0(true) && !brokenHal.getRelay0() && brokenHal.hasActuatorFault(),
                "Failed sysfs write must NOT cache relay=true and must set actuatorFault");

        // 6. ThermostatEngine Pass-2 safety matrix (F02, F03, F06, F07, F08, F09, F14)
        HearthConfig cfg = new HearthConfig();
        cfg.preset = "manual";
        cfg.targetC = 21.0;
        cfg.coolingInstalled = false;
        ThermostatEngine te = new ThermostatEngine(cfg);

        // 6a. H8: Already-expired first observation MUST be rejected before setting hasEverReceivedSensor!
        check(!te.updateSensor(ThermostatEngine.SRC_BLE, 18.0, 0L, 2000L), "H8: expired first obs must be rejected");
        ThermostatEngine.Decision dInit = te.evaluate(0L, false, 600);
        check(!dInit.relayOn && "initializing".equals(dInit.state), "Startup must not heat before first sensor read");
        ThermostatEngine.Decision dGraceDone = te.evaluate(65L, false, 601);
        check("failsafe".equals(dGraceDone.state), "F07: initialization must be bounded after 60s");

        // 6b. Cool mode blocked on heating-only panel; NaN rejected
        check(!te.setMode("cool"), "cool must be rejected when coolingInstalled=false");
        check(!te.updateSensor(ThermostatEngine.SRC_SHT3X, Double.NaN, 100L), "NaN sensor must be rejected");
        check(!te.setTarget(Double.NaN), "NaN target must be rejected");

        // 6c. F03 + C2: SHT3x=35C vetoes BLE=17C AND stays latched even if ONLY SHT3x expires while BLE=17C stays fresh!
        te.updateSensor(ThermostatEngine.SRC_BLE, 17.0, 200L, 200L);
        te.updateSensor(ThermostatEngine.SRC_SHT3X, 35.0, 200L, 200L);
        ThermostatEngine.Decision dVeto = te.evaluate(200L, false, 600);
        check(!dVeto.relayOn && "overtemp_cutoff".equals(dVeto.state) && dVeto.overtempLatched && dVeto.sensorDisagreement,
                "F03: SHT3x 35C must veto BLE 17C and latch overtemp!");

        // Asymmetric expiration: at t=550s, SHT3x expired (>300s) while BLE (timeout 900s) is STILL fresh at 17C!
        ThermostatEngine.Decision dAsym = te.evaluate(550L, false, 606);
        check(!dAsym.relayOn && "overtemp_cutoff".equals(dAsym.state) && dAsym.overtempLatched,
                "C2: overtemp latch MUST NOT clear when triggering SHT3x expires while cold BLE stays fresh!");

        // 6d. F02 Latched overtemp MUST stay OFF even after all sensors expire (>1500s later)!
        ThermostatEngine.Decision dExpiredHot = te.evaluate(1500L, false, 620);
        check(!dExpiredHot.relayOn && "overtemp_cutoff".equals(dExpiredHot.state) && dExpiredHot.overtempLatched,
                "F02: latched overtemp must NOT re-enable failsafe heat after sensor expiry!");

        // Latched overtemp clears ONLY once triggering SHT3x itself drops <= 30.0C!
        te.updateSensor(ThermostatEngine.SRC_SHT3X, 29.5, 1600L, 1600L);
        ThermostatEngine.Decision dCooled = te.evaluate(1600L, false, 622);
        check(!dCooled.overtempLatched, "Latched overtemp should clear once triggering SHT3x drops below 30.0C");

        // 6d2. Pass-4 H2 + Mythos #7: Hot BLE sensor MAC A replaced by cold BLE sensor MAC B MUST NOT clear latch;
        //      manual reset requires fresh cool SHT3x!
        te.updateSensor(ThermostatEngine.SRC_BLE, 34.0, 1620L, 1620L, "ble:AA:AA:AA:AA:AA:AA");
        te.updateSensor(ThermostatEngine.SRC_SHT3X, 22.0, 1620L, 1620L);
        ThermostatEngine.Decision dBleHot = te.evaluate(1620L, false, 623);
        check(dBleHot.overtempLatched && !dBleHot.relayOn, "Hot BLE MAC A must latch overtemp");
        // Rebind to cold replacement MAC B
        te.clearSensor(ThermostatEngine.SRC_BLE);
        te.updateSensor(ThermostatEngine.SRC_BLE, 20.0, 1630L, 1630L, "ble:BB:BB:BB:BB:BB:BB");
        ThermostatEngine.Decision dBleRebind = te.evaluate(1630L, false, 623);
        check(dBleRebind.overtempLatched && !dBleRebind.relayOn,
                "Pass-4 H2: rebinding cold BLE MAC B MUST NOT clear hot BLE MAC A overtemp latch!");
        // Manual reset rejected if SHT3x expired, accepted once SHT3x fresh & cool!
        check(!te.resetOvertempManual(2500L), "Mythos #7: resetOvertempManual must fail when SHT3x stale");
        te.updateSensor(ThermostatEngine.SRC_SHT3X, 21.0, 2500L, 2500L);
        check(te.resetOvertempManual(2500L), "Mythos #7: resetOvertempManual must succeed when SHT3x fresh & cool");
        check(!te.evaluate(2500L, false, 630).overtempLatched, "Overtemp latch should be cleared after manual reset");

        // 6d3. Pass-4 H3: OFF-mode frost enforces maxContinuousHeatSec AND persists cooldown across restart!
        HearthConfig frostCfg = new HearthConfig();
        frostCfg.mode = "off";
        frostCfg.maxContinuousHeatSec = 3600;
        ThermostatEngine teFrost = new ThermostatEngine(frostCfg);
        teFrost.updateSensor(ThermostatEngine.SRC_SHT3X, 5.0, 100L, 100L);
        ThermostatEngine.Decision df1 = teFrost.evaluate(100L, false, 600);
        check(df1.relayOn && "frost_protect".equals(df1.state), "OFF-mode frost should start heating at 5C");
        teFrost.confirmRelayState(true, 100L);
        teFrost.updateSensor(ThermostatEngine.SRC_SHT3X, 5.0, 3800L, 3800L);
        ThermostatEngine.Decision df2 = teFrost.evaluate(3800L, false, 660);
        check(!df2.relayOn && "max_runtime_pause".equals(df2.state) && frostCfg.maxRuntimeCooldownUntilWallSec > 0L,
                "Pass-4 H3: OFF-mode frost must trigger max_runtime_pause after maxContinuousHeatSec!");
        // Simulate process restart with same persisted config -> cooldown MUST still hold!
        ThermostatEngine teFrostRestart = new ThermostatEngine(frostCfg);
        teFrostRestart.updateSensor(ThermostatEngine.SRC_SHT3X, 5.0, 50L, 50L);
        ThermostatEngine.Decision df3 = teFrostRestart.evaluate(50L, false, 661);
        check(!df3.relayOn && "max_runtime_pause".equals(df3.state),
                "Pass-4 H3: max_runtime_pause cooldown MUST survive service restart!");

        // 6d4. Pass-5 H3: Continuous heating duration before cutoff MUST survive service restart!
        HearthConfig contCfg = new HearthConfig();
        contCfg.mode = "off";
        contCfg.maxContinuousHeatSec = 600;
        contCfg.continuousHeatStartWallSec = (System.currentTimeMillis() / 1000L) - 599L;
        ThermostatEngine teContRestart = new ThermostatEngine(contCfg);
        teContRestart.confirmInitialPhysicalRelayState(true, 100L);
        teContRestart.updateSensor(ThermostatEngine.SRC_SHT3X, 5.0, 101L, 101L);
        ThermostatEngine.Decision dCont = teContRestart.evaluate(101L, false, 662);
        check(!dCont.relayOn && "max_runtime_pause".equals(dCont.state),
                "Pass-5 H3: restart at 599s while relay physically ON MUST trigger max_runtime_pause at 600s!");

        // 6d5. Pass-6 H3: Even if onCreate initial relay read returned null, first confirmRelayState(true) honors persisted start!
        HearthConfig contNullInitCfg = new HearthConfig();
        contNullInitCfg.mode = "off";
        contNullInitCfg.maxContinuousHeatSec = 600;
        contNullInitCfg.continuousHeatStartWallSec = (System.currentTimeMillis() / 1000L) - 599L;
        ThermostatEngine teNullInit = new ThermostatEngine(contNullInitCfg);
        teNullInit.confirmRelayState(true, 100L);
        teNullInit.updateSensor(ThermostatEngine.SRC_SHT3X, 5.0, 101L, 101L);
        ThermostatEngine.Decision dNullInit = teNullInit.evaluate(101L, false, 662);
        check(!dNullInit.relayOn && "max_runtime_pause".equals(dNullInit.state),
                "Pass-6 H3: failed startup readback MUST NOT reset persisted continuousHeatStartWallSec!");

        // 6e. H5 & F08: Frost protection overrides min-off AND has +0.5C reset hysteresis (zero 7.0/7.1 chatter!)
        te.confirmRelayState(true, 2700L);
        te.confirmRelayState(false, 2750L);
        te.updateSensor(ThermostatEngine.SRC_SHT3X, 6.8, 2800L, 2800L);
        ThermostatEngine.Decision dFrost = te.evaluate(2800L, false, 625);
        check(dFrost.relayOn && "frost_protect".equals(dFrost.state), "F08: frost_protect must override min-off");
        te.updateSensor(ThermostatEngine.SRC_SHT3X, 7.1, 2810L, 2810L);
        ThermostatEngine.Decision dFrostHold = te.evaluate(2810L, false, 625);
        check(dFrostHold.relayOn && "frost_protect".equals(dFrostHold.state), "H5: frost must stay latched at 7.1C!");
        te.updateSensor(ThermostatEngine.SRC_SHT3X, 7.6, 2820L, 2820L);
        ThermostatEngine.Decision dFrostRel = te.evaluate(2820L, false, 625);
        check(!"frost_protect".equals(dFrostRel.state), "H5: frost should release above 7.5C");

        // 6e2. M1: Pressing -0.5C during boost (at 23.0C) sets target to 22.5C manual (NOT 24.5C!)
        te.setTarget(21.0);
        te.setPreset("boost", 2850L);
        ThermostatEngine.Decision dBoost = te.evaluate(2850L, false, 626);
        check(Math.abs(dBoost.activeTargetC - 23.0) < 0.01, "Boost should target 23.0C");
        te.deltaEffectiveTarget(-0.5);
        ThermostatEngine.Decision dBoostDown = te.evaluate(2855L, false, 626);
        check(Math.abs(dBoostDown.activeTargetC - 22.5) < 0.01 && "manual".equals(cfg.preset),
                "M1: -0.5C from 23.0C boost must become 22.5C manual, got " + dBoostDown.activeTargetC);

        // 6f. F78/M16 FULL 24-HOUR WINTER SOAK directly on production Java ThermostatEngine!
        HearthConfig soakCfg = new HearthConfig();
        soakCfg.preset = "schedule";
        soakCfg.mode = "heat";
        ThermostatEngine soakTe = new ThermostatEngine(soakCfg);
        double roomTemp = 19.5;
        boolean physRelay = false;
        int switchCount = 0;
        long lastSw = -999L;
        for (int min = 0; min < 1440; min++) {
            long mono = 10_000L + min * 60L;
            // Friday -> Saturday crossover around minute 1380..1439
            int dow = (min < 1380) ? Calendar.FRIDAY : Calendar.SATURDAY;
            int tod = min % 1440;
            // Simulate open window at minute 600..615
            double loss = (min >= 600 && min <= 615) ? 0.20 : 0.015;
            double gain = physRelay ? 0.06 : 0.0;
            roomTemp += gain - loss;
            soakTe.updateSensor(ThermostatEngine.SRC_SHT3X, roomTemp, mono);
            ThermostatEngine.Decision dec = soakTe.evaluate(mono, dow, tod);
            if (dec.relayOn != physRelay) {
                if (lastSw >= 0 && !"frost_protect".equals(dec.state)) {
                    check((mono - lastSw) >= 120L, "24h Java soak violated 120s min-cycle at min=" + min);
                }
                physRelay = dec.relayOn;
                lastSw = mono;
                switchCount++;
                soakTe.confirmRelayState(physRelay, mono);
            }
            check(roomTemp >= 14.0 && roomTemp <= 25.0, "24h Java soak temp out of bounds: " + roomTemp);
        }
        check(switchCount > 0 && switchCount < 120, "24h Java soak switchCount unreasonable: " + switchCount);

        // 6g. v0.5.4: Night sleep schedule wraparound (23:00-07:09), working hours (21C/19C),
        //     hydronic early-start + online heat-rate learning, and 10-min open-window detection!
        check(!HearthConfig.isInMinuteWindow(22 * 60 + 59, 23 * 60, 7 * 60 + 9), "22:59 must be outside 23:00-07:09");
        check(HearthConfig.isInMinuteWindow(23 * 60, 23 * 60, 7 * 60 + 9), "23:00 must be inside 23:00-07:09");
        check(HearthConfig.isInMinuteWindow(2 * 60 + 30, 23 * 60, 7 * 60 + 9), "02:30 must be inside 23:00-07:09");
        check(HearthConfig.isInMinuteWindow(7 * 60 + 8, 23 * 60, 7 * 60 + 9), "07:08 must be inside 23:00-07:09");
        check(!HearthConfig.isInMinuteWindow(7 * 60 + 9, 23 * 60, 7 * 60 + 9), "07:09 must exit 23:00-07:09");

        // v0.5.6: 2-stage screen sleep (Active -> 60s Dim Clock+Temp -> 300s Screen Off, plus Night Hours)
        HearthConfig.SleepTransition st59 = HearthConfig.evaluateScreenSleep(false, false, false, false, false, 59L, 60, 300, 0, 18);
        check(!st59.sleeping && !st59.screenOff && st59.targetBacklight == -1, "59s daytime idle must stay active");
        HearthConfig.SleepTransition st60 = HearthConfig.evaluateScreenSleep(false, false, false, false, false, 60L, 60, 300, 0, 18);
        check(st60.sleeping && !st60.screenOff && st60.targetBacklight == 18, "60s daytime idle must dim to clock+temp");
        HearthConfig.SleepTransition st180 = HearthConfig.evaluateScreenSleep(false, false, true, false, false, 180L, 60, 300, 0, 18);
        check(st180.sleeping && !st180.screenOff && st180.targetBacklight == -1, "180s daytime must stay dimmed");
        HearthConfig.SleepTransition st300 = HearthConfig.evaluateScreenSleep(false, false, true, false, false, 300L, 60, 300, 0, 18);
        check(st300.sleeping && st300.screenOff && st300.targetBacklight == 0, "300s daytime idle must turn backlight off (0)");
        HearthConfig.SleepTransition stManual = HearthConfig.evaluateScreenSleep(false, false, true, true, false, 70L, 60, 300, 0, 18);
        check(stManual.sleeping && stManual.screenOff && stManual.targetBacklight == -1, "Manual Sleep Now must stay off past 60s");
        HearthConfig.SleepTransition stNightFromDim = HearthConfig.evaluateScreenSleep(true, false, true, false, false, 90L, 60, 300, 0, 18);
        check(stNightFromDim.sleeping && stNightFromDim.screenOff && stNightFromDim.autoSleptByNightHours && stNightFromDim.targetBacklight == 0,
                "Entering night hours from dimmed clock must immediately turn screen off (0)");
        HearthConfig.SleepTransition stNight20 = HearthConfig.evaluateScreenSleep(true, true, false, false, false, 20L, 60, 300, 0, 18);
        check(stNight20.sleeping && stNight20.screenOff && stNight20.autoSleptByNightHours && stNight20.targetBacklight == 0,
                "20s idle during night hours must turn screen off (0)");
        // v0.6.2: Daytime proximity peek shows ONLY dim Time+Temp (sleeping=true, screenOff=false), blocked during Night Hours
        HearthConfig.SleepTransition stProxPeek = HearthConfig.evaluateScreenSleep(false, false, true, true, false, 400L, 60, 300, 0, 18, true);
        check(stProxPeek.sleeping && !stProxPeek.screenOff && stProxPeek.targetBacklight == 18,
                "Daytime proximity peek from screen-off must show dim Time+Temp sleep screen");
        HearthConfig.SleepTransition stProxExpire = HearthConfig.evaluateScreenSleep(false, false, true, false, false, 460L, 60, 300, 0, 18, false);
        check(stProxExpire.sleeping && stProxExpire.screenOff && stProxExpire.targetBacklight == 0,
                "When daytime proximity peek expires, screen must turn back off (0)");
        HearthConfig.SleepTransition stProxNight = HearthConfig.evaluateScreenSleep(true, true, true, true, true, 400L, 60, 300, 0, 18, true);
        check(stProxNight.sleeping && stProxNight.screenOff && stProxNight.targetBacklight == -1,
                "Proximity peek MUST remain blocked during Night Hours");
        // v0.6.3: Daily staggered auto-OTA scheduler
        check(!HearthConfig.shouldRunDailyOtaCheck(false, 2026348, -1, 3, 15, 3, 10, 120L),
                "Disabled auto-OTA must not trigger");
        check(!HearthConfig.shouldRunDailyOtaCheck(true, 2026348, -1, 3, 5, 3, 10, 120L),
                "Must respect per-device minute stagger");
        check(!HearthConfig.shouldRunDailyOtaCheck(true, 2026348, -1, 3, 15, 3, 10, 30L),
                "Must wait for >=60s user idle before daily auto-OTA");
        check(HearthConfig.shouldRunDailyOtaCheck(true, 2026348, -1, 3, 15, 3, 10, 120L),
                "Must trigger once inside staggered daily window when idle");
        check(!HearthConfig.shouldRunDailyOtaCheck(true, 2026348, 2026348, 3, 20, 3, 10, 120L),
                "Must run at most once per calendar day");
        check(HearthConfig.shouldRunDailyOtaCheck(true, 2026349, 2026348, 3, 15, 3, 10, 120L),
                "Must run again on the following calendar day");

        HearthConfig schedCfg = new HearthConfig();
        schedCfg.preset = "schedule";
        schedCfg.mode = "heat";
        ThermostatEngine schedTe = new ThermostatEngine(schedCfg);
        // Monday 11:00 -> working hours 21.0 C
        schedTe.updateSensor(ThermostatEngine.SRC_BLE, 20.0, 100L);
        ThermostatEngine.Decision dWork = schedTe.evaluate(100L, Calendar.MONDAY, 11 * 60);
        check(Math.abs(dWork.activeTargetC - 21.0) < 0.01 && !dWork.earlyStartActive, "Work hours must target 21.0C");
        // Saturday 11:00 -> weekend fallback 19.0 C
        ThermostatEngine.Decision dWknd = schedTe.evaluate(110L, Calendar.SATURDAY, 11 * 60);
        check(Math.abs(dWknd.activeTargetC - 19.0) < 0.01, "Weekend must fall back to 19.0C");
        // Monday 07:30 with room at 19.0 C (needs +2.0 C @ 0.6 C/hr -> 180 min lead) -> early start active!
        schedTe.updateSensor(ThermostatEngine.SRC_BLE, 19.0, 200L);
        ThermostatEngine.Decision dEarly = schedTe.evaluate(200L, Calendar.MONDAY, 7 * 60 + 30);
        check(dEarly.earlyStartActive && Math.abs(dEarly.activeTargetC - 21.0) < 0.01,
                "Monday 07:30 at 19.0C must trigger adaptive early start to 21.0C");
        // Online heat-rate learning: 30 min heating from 19.0 C -> 19.6 C (1.2 C/hr) adapts learnedHeatRateCPerHr upward
        double beforeRate = schedCfg.learnedHeatRateCPerHr;
        schedTe.confirmRelayState(true, 200L);
        schedTe.updateSensor(ThermostatEngine.SRC_BLE, 19.0, 205L);
        schedTe.evaluate(205L, Calendar.MONDAY, 7 * 60 + 30);
        schedTe.updateSensor(ThermostatEngine.SRC_BLE, 19.6, 2005L);
        schedTe.evaluate(2005L, Calendar.MONDAY, 8 * 60);
        check(schedCfg.learnedHeatRateCPerHr > beforeRate,
                "Online heat-rate learning must adapt upward from " + beforeRate + ", got " + schedCfg.learnedHeatRateCPerHr);
        // Open-window detection: sharp 1.4 C drop within 5 min pauses heating
        schedTe.updateSensor(ThermostatEngine.SRC_BLE, 18.1, 2305L);
        ThermostatEngine.Decision dWin = schedTe.evaluate(2305L, Calendar.MONDAY, 8 * 60 + 5);
        check(dWin.openWindowPaused, "Sharp 1.5C drop must trigger open-window pause!");

        // v0.6.1: Cold-snap passive cooling compensation & optional outdoor temp derating
        HearthConfig coldCfg = new HearthConfig();
        ThermostatEngine coldTe = new ThermostatEngine(coldCfg);
        double mildLead = coldTe.computeEarlyStartLeadMin(0.8, 5000L);
        // Simulate 1 hour of fast passive overnight cooling (0.30 C/hr vs 0.08 C/hr baseline -> cold snap!)
        coldTe.confirmRelayState(false, 100L);
        coldTe.updateSensor(ThermostatEngine.SRC_BLE, 19.6, 100L);
        coldTe.evaluate(100L, Calendar.MONDAY, 2 * 60);
        coldTe.updateSensor(ThermostatEngine.SRC_BLE, 19.3, 3700L);
        coldTe.evaluate(3700L, Calendar.MONDAY, 3 * 60);
        double coldSnapLead = coldTe.computeEarlyStartLeadMin(0.8, 5000L);
        check(coldSnapLead > mildLead + 15.0,
                "Cold-snap faster passive cooling must extend early-start lead: mild=" + mildLead + " cold=" + coldSnapLead);
        coldTe.updateOutdoorTemp(-5.0, 5000L);
        double freezingLead = coldTe.computeEarlyStartLeadMin(0.8, 5000L);
        check(freezingLead > coldSnapLead + 10.0,
                "Freezing outdoor temp (-5C) must further extend early-start lead: cold=" + coldSnapLead + " freeze=" + freezingLead);

        // 7. LIVE HueBridgeClient <-> Python MockHueBridge + LIVE SSE push update!
        HueBridgeClient hue = new HueBridgeClient(hueBaseUrl, "");
        String pairedKey = hue.pairWithBridge();
        check(pairedKey != null && pairedKey.length() == 40, "Hue pair failed");
        hue.refreshResources(null);
        check(hue.getLightsSnapshot().size() == 4 && hue.getGroupsSnapshot().size() >= 2, "Hue resources mismatch");
        // v0.5.5: Verify BOTH direct light children (Bedroom) AND real Hue CLIP v2 device-owner children (Living Room)!
        HueBridgeClient.GroupState bedGrp = null, livGrp = null;
        for (HueBridgeClient.GroupState g : hue.getGroupsSnapshot()) {
            if ("Bedroom".equals(g.name)) bedGrp = g;
            if ("Living Room".equals(g.name)) livGrp = g;
        }
        check(bedGrp != null && bedGrp.hasChildrenMetadata && bedGrp.lightIds.size() == 2
                && bedGrp.lightIds.contains("light-bed-left") && !bedGrp.lightIds.contains("light-ceiling"),
                "Bedroom room light filtering mismatch: " + (bedGrp == null ? "null" : bedGrp.lightIds));
        check(livGrp != null && livGrp.hasChildrenMetadata && livGrp.lightIds.size() == 2
                && livGrp.lightIds.contains("light-ceiling") && livGrp.lightIds.contains("light-floor")
                && !livGrp.lightIds.contains("light-bed-left"),
                "Living Room CLIP v2 device-owner light filtering mismatch: " + (livGrp == null ? "null" : livGrp.lightIds));
        int livScenes = 0;
        for (HueBridgeClient.SceneState sc : hue.getScenesSnapshot()) {
            if (livGrp.resourceId.equals(sc.groupRid)) livScenes++;
        }
        check(livScenes == 1, "Living Room scene filtering must match exactly 1 scene, got " + livScenes);
        // v0.10.0: Verify Hue CLIP v2 Motion sensor discovery (with friendly names from /device)
        java.util.List<HueBridgeClient.MotionSensorState> motions = hue.getMotionSensorsSnapshot();
        check(motions.size() == 2 && "Hallway Motion".equals(motions.get(0).name) && "Office Motion".equals(motions.get(1).name),
                "Expected 2 sorted Hue Motion sensors, got " + motions.size());

        final CountDownLatch sseLatch = new CountDownLatch(1);
        final CountDownLatch motionSseLatch = new CountDownLatch(1);
        hue.setMotionListener(new HueBridgeClient.MotionListener() {
            @Override
            public void onHueMotionEvent(HueBridgeClient.MotionSensorState sensor, boolean motionDetected) {
                if (motionDetected && "motion-hallway".equals(sensor.id) && "Hallway Motion".equals(sensor.name)) {
                    motionSseLatch.countDown();
                }
            }
        });
        hue.startEventStream(new HueBridgeClient.Listener() {
            @Override
            public void onHueStateUpdated(java.util.List<HueBridgeClient.GroupState> g,
                                          java.util.List<HueBridgeClient.LightState> l,
                                          java.util.List<HueBridgeClient.SceneState> s) {
                for (HueBridgeClient.LightState ls : l) {
                    if ("light-bed-left".equals(ls.id) && Math.abs(ls.brightness - 5.0f) < 0.5f) {
                        sseLatch.countDown();
                    }
                }
            }
        });
        Thread.sleep(300);
        hue.recallScene("scene-nightlight");
        check(sseLatch.await(4, TimeUnit.SECONDS), "Timed out waiting for LIVE Hue SSE push update!");
        // Trigger live Hue Motion SSE event and verify instant callback!
        HttpURLConnection mc = (HttpURLConnection) new URL(hueBaseUrl + "/clip/v2/resource/motion/motion-hallway/trigger").openConnection();
        mc.setRequestMethod("POST");
        mc.setDoOutput(true);
        mc.setRequestProperty("hue-application-key", pairedKey);
        mc.setRequestProperty("Content-Type", "application/json");
        try (OutputStream os = mc.getOutputStream()) { os.write("{\"motion\":true}".getBytes(StandardCharsets.UTF_8)); }
        check(mc.getResponseCode() == 200, "Mock Hue motion trigger failed");
        mc.disconnect();
        check(motionSseLatch.await(4, TimeUnit.SECONDS), "Timed out waiting for LIVE Hue Motion SSE callback!");
        hue.stopEventStream();

        // 8. LIVE LocalApiServer: public /api/health, Bearer auth on GET /api/state & /api/config + POST,
        //    exact application/json, strict Origin, UTF-8 "Küche", redacted config
        cfg.hueAppKey = "SUPER_SECRET_HUE_KEY";
        cfg.mqttPassword = "SUPER_SECRET_MQTT_PW";
        cfg.cameraAuthHeader = "Bearer SUPER_SECRET_CAM_TOKEN";
        cfg.haBaseUrl = "http://127.0.0.1:8123";
        cfg.haToken = "SUPER_SECRET_HA_TOKEN";
        cfg.heatingSyncGroup = "Main Floor";
        cfg.heatingSyncKey = "SUPER_SECRET_SYNC_KEY";
        cfg.cameraProfilesJson = "[{\"name\":\"Entrance\",\"entityId\":\"camera.entrance\",\"streamUrl\":\"http://127.0.0.1:8123/api/camera_proxy_stream/camera.entrance\",\"snapshotUrl\":\"http://127.0.0.1:8123/api/camera_proxy/camera.entrance\"}]";
        cfg.mediaTabMode = "camera";
        cfg.cameraName = "Front Door";
        LocalApiServer api = new LocalApiServer(0, new LocalApiServer.Handler() {
            public String getApiToken() { return cfg.apiToken; }
            public JSONObject getHealthJson() { return new JSONObject().put("ok", true).put("ready", true); }
            public JSONObject getStateJson() { return new JSONObject().put("room", cfg.roomName); }
            public JSONObject getRedactedConfigJson() { return cfg.toPublicRedactedJson(); }
            public boolean onUpdateConfig(JSONObject p) { cfg.roomName = p.optString("roomName", cfg.roomName); return true; }
            public String onPairHue(String ip) { return "demo"; }
            public boolean onApplyThermostatPatch(JSONObject p) { return !p.has("mode") || "heat".equals(p.optString("mode")); }
            public boolean onExternalTemp(double t) { return true; }
            public boolean onOutdoorTemp(double t) { return true; }
            public boolean onMediaCommand(JSONObject cmd) { return "play_pause".equals(cmd.optString("action", "")); }
            public boolean onHueCommand(JSONObject cmd) { return "group".equals(cmd.optString("action", "")); }
            public JSONObject onCameraCommand(JSONObject cmd) {
                String a = cmd.optString("action", "status");
                return new JSONObject().put("ok", true).put("action", a).put("ring_active", "ring".equals(a));
            }
            public JSONObject onPresenceCommand(JSONObject cmd) {
                String a = cmd.optString("action", "status");
                return new JSONObject().put("ok", true).put("action", a).put("peeked", "peek".equals(a));
            }
            public JSONObject onOtaCommand(JSONObject cmd) throws Exception {
                String a = cmd.optString("action", "status");
                return new JSONObject().put("ok", true).put("action", a)
                        .put("current_version", OtaManager.CURRENT_VERSION);
            }
            public JSONObject onAdbCommand(JSONObject cmd) throws Exception {
                boolean en = cmd.optBoolean("enabled", false);
                return new JSONObject().put("ok", true).put("enabled", en).put("port", 5555);
            }
        });
        api.start();
        try {
            String base = "http://127.0.0.1:" + api.getBoundPort();
            // Public minimal /api/health returns 200
            check(httpGetCode(base + "/api/health", null) == 200, "/api/health must be 200");
            // F47: Unauthenticated GET /api/state and /api/config MUST return 401!
            check(httpGetCode(base + "/api/state", null) == 401, "Unauthenticated GET /api/state must be 401");
            check(httpGetCode(base + "/api/config", null) == 401, "Unauthenticated GET /api/config must be 401");
            // Authenticated GET /api/config must NEVER leak secrets
            String redCfg = httpGet(base + "/api/config", "Bearer " + cfg.apiToken);
            check(!redCfg.contains("SUPER_SECRET") && !redCfg.contains(cfg.apiToken), "Secret leaked in GET /api/config!");
            // Unauthenticated POST must return 401
            check(httpPostCode(base + "/api/config", "{\"roomName\":\"Hack\"}", null, "application/json", null) == 401,
                    "Unauthenticated POST must return 401");
            // Non-JSON / prefix-spoof Content-Type must return 415
            check(httpPostCode(base + "/api/config", "{}", "Bearer " + cfg.apiToken, "application/json-evil", null) == 415,
                    "Prefix-spoof CT must return 415");
            // Cross-site / spoofed suffix Origin must return 403
            check(httpPostCode(base + "/api/config", "{}", "Bearer " + cfg.apiToken, "application/json", "https://evil.example") == 403,
                    "Cross-origin POST must return 403");
            check(httpPostCode(base + "/api/media", "{\"action\":\"play_pause\"}", "Bearer " + cfg.apiToken, "application/json",
                    "https://evil.com://127.0.0.1:" + api.getBoundPort()) == 403,
                    "Spoofed Origin suffix must return 403");
            // Authenticated UTF-8 multibyte "Küche" POST must succeed 200!
            check(httpPostCode(base + "/api/config", "{\"roomName\":\"Küche\"}", "Bearer " + cfg.apiToken, "application/json; charset=utf-8", null) == 200,
                    "Authenticated UTF-8 Küche POST must return 200");
            check("Küche".equals(cfg.roomName), "UTF-8 roomName mismatch: " + cfg.roomName);
            // Remote Signed OTA API requires Bearer auth and handles check/status
            check(httpPostCode(base + "/api/ota", "{\"action\":\"check\"}", null, "application/json", null) == 401,
                    "Unauthenticated POST /api/ota must return 401");
            check(httpPostCode(base + "/api/ota", "{\"action\":\"check\"}", "Bearer " + cfg.apiToken, "application/json", null) == 200,
                    "Authenticated POST /api/ota must return 200");
            // Media endpoint requires Bearer auth and returns 409 when unavailable
            check(httpPostCode(base + "/api/media", "{\"action\":\"play_pause\"}", "Bearer " + cfg.apiToken, "application/json", null) == 200,
                    "Authenticated /api/media play_pause must return 200");
            check(httpPostCode(base + "/api/media", "{\"action\":\"evil\"}", "Bearer " + cfg.apiToken, "application/json", null) == 409,
                    "Unavailable /api/media action must return 409");
            // Hue endpoint requires Bearer auth and dispatches valid commands
            check(httpPostCode(base + "/api/hue", "{\"action\":\"group\",\"on\":true}", "Bearer " + cfg.apiToken, "application/json", null) == 200,
                    "Authenticated /api/hue group must return 200");
            check(httpPostCode(base + "/api/hue", "{\"action\":\"nope\"}", "Bearer " + cfg.apiToken, "application/json", null) == 409,
                    "Unavailable /api/hue action must return 409");
            // ADB Wi-Fi endpoint requires Bearer auth + same-origin + JSON
            check(httpPostCode(base + "/api/system/adb", "{\"enabled\":true}", null, "application/json", null) == 401,
                    "Unauthenticated POST /api/system/adb must return 401");
            check(httpPostCode(base + "/api/system/adb", "{\"enabled\":true}", "Bearer " + cfg.apiToken, "application/json", "https://evil.example") == 403,
                    "Cross-origin POST /api/system/adb must return 403");
            check(httpPostCode(base + "/api/system/adb", "{\"enabled\":true,\"timeout_sec\":600}", "Bearer " + cfg.apiToken, "application/json", null) == 200,
                    "Authenticated POST /api/system/adb must return 200");
            // Camera / Doorbell endpoint requires Bearer auth + same-origin + JSON
            check(httpPostCode(base + "/api/camera", "{\"action\":\"ring\"}", null, "application/json", null) == 401,
                    "Unauthenticated POST /api/camera must return 401");
            check(httpPostCode(base + "/api/camera", "{\"action\":\"ring\"}", "Bearer " + cfg.apiToken, "application/json", "https://evil.example") == 403,
                    "Cross-origin POST /api/camera must return 403");
            check(httpPostCode(base + "/api/camera", "{\"action\":\"ring\",\"durationSec\":30}", "Bearer " + cfg.apiToken, "application/json", null) == 200,
                    "Authenticated POST /api/camera ring must return 200");
            // Presence peek endpoint requires Bearer auth + same-origin + JSON
            check(httpPostCode(base + "/api/presence", "{\"action\":\"peek\"}", null, "application/json", null) == 401,
                    "Unauthenticated POST /api/presence must return 401");
            check(httpPostCode(base + "/api/presence", "{\"action\":\"peek\"}", "Bearer " + cfg.apiToken, "application/json", "https://evil.example") == 403,
                    "Cross-origin POST /api/presence must return 403");
            check(httpPostCode(base + "/api/presence", "{\"action\":\"peek\",\"durationSec\":25}", "Bearer " + cfg.apiToken, "application/json", null) == 200,
                    "Authenticated POST /api/presence peek must return 200");
            check(redCfg.contains("\"mediaTabMode\":\"camera\"") && redCfg.contains("\"cameraAuthSet\":true")
                    && redCfg.contains("\"haTokenSet\":true") && redCfg.contains("\"cameraProfiles\""),
                    "Redacted config must include mediaTabMode, cameraAuthSet, haTokenSet, and cameraProfiles without leaking tokens");
        } finally {
            api.stop();
        }

        // 8b. HardwareHal /proc/meminfo parser & sysprop token sanitizer (v0.6.5)
        File mem1 = new File(sysfsRoot, "meminfo_avail");
        java.nio.file.Files.write(mem1.toPath(),
                "MemTotal:         972800 kB\nMemFree:          102400 kB\nMemAvailable:     358400 kB\nBuffers:           20480 kB\nCached:           245760 kB\n".getBytes(StandardCharsets.UTF_8));
        HardwareHal.MemInfo mi1 = HardwareHal.parseMemInfoFile(mem1);
        check(mi1 != null && mi1.totalMb == 950 && mi1.availableMb == 350 && mi1.usedMb == 600 && mi1.cachedMb == 260,
                "MemInfo with MemAvailable mismatch");
        File mem2 = new File(sysfsRoot, "meminfo_legacy");
        java.nio.file.Files.write(mem2.toPath(),
                "MemTotal:         972800 kB\nMemFree:          102400 kB\nBuffers:           51200 kB\nCached:           153600 kB\n".getBytes(StandardCharsets.UTF_8));
        HardwareHal.MemInfo mi2 = HardwareHal.parseMemInfoFile(mem2);
        check(mi2 != null && mi2.totalMb == 950 && mi2.availableMb == 300 && mi2.usedMb == 650,
                "Legacy MemInfo fallback mismatch");
        check(HardwareHal.isValidSysPropToken("service.adb.tcp.port")
                && HardwareHal.isValidSysPropToken("5555")
                && HardwareHal.isValidSysPropToken("-1")
                && HardwareHal.isValidSysPropToken("cloud.shelly.websocket.running"),
                "Valid sysprop tokens rejected");
        check(!HardwareHal.isValidSysPropToken("")
                && !HardwareHal.isValidSysPropToken("5555; rm -rf /")
                && !HardwareHal.isValidSysPropToken("$(id)")
                && !HardwareHal.isValidSysPropToken("a b"),
                "Malicious sysprop tokens must be rejected");

        // 9. LIVE MqttLocalClient <-> Python Mock MQTT 3.1.1 TCP Broker (with retained flag!)
        final CountDownLatch cmdLatch = new CountDownLatch(1);
        final AtomicReference<String> receivedCmd = new AtomicReference<>("");
        final AtomicBoolean sawNonRetained = new AtomicBoolean(false);
        MqttLocalClient mqtt = new MqttLocalClient("127.0.0.1", mqttPort, "hearth_java_test", "", "",
                new MqttLocalClient.MessageListener() {
                    @Override
                    public void onMessage(String topic, String payload, boolean retained) {
                        if (topic.endsWith("/set_target")) {
                            receivedCmd.set(payload);
                            if (!retained) sawNonRetained.set(true);
                            cmdLatch.countDown();
                        }
                    }
                });
        mqtt.connect();
        mqtt.publishHomeAssistantDiscovery("hearth_java_test", "Küche \"Quote\"", false);
        check(cmdLatch.await(5, TimeUnit.SECONDS), "Timed out waiting for MQTT set_target command");
        check("22.5".equals(receivedCmd.get()) && sawNonRetained.get(), "Unexpected MQTT set_target payload/retain");
        mqtt.close();

        // 10. LIVE CastClient <-> Python TLSv1.2 MockCastSpeakerServer (Google Home + YouTube Music)
        boolean castRejectedPublic = false;
        try { new CastClient("Bad", "8.8.8.8", 8009); } catch (IllegalArgumentException expected) { castRejectedPublic = true; }
        check(castRejectedPublic, "CastClient must reject non-LAN public IPv4");
        boolean rejectedOversize = false;
        try {
            CastClient.readFrame(new java.io.ByteArrayInputStream(new byte[]{0x00, 0x02, 0x00, 0x00}));
        } catch (java.io.IOException expected) { rejectedOversize = true; }
        check(rejectedOversize, "CastClient must reject frames > 64 KB");
        // F31: Reject fieldNum 0 protobuf
        boolean rejectedBadProto = false;
        try { CastClient.decodeCastMessage(new byte[]{0x00, 0x01}); } catch (java.io.IOException expected) { rejectedBadProto = true; }
        check(rejectedBadProto, "CastClient must reject protobuf fieldNum=0");

        final CountDownLatch castReady = new CountDownLatch(1);
        final CountDownLatch castPaused = new CountDownLatch(1);
        final CountDownLatch castNextTrack = new CountDownLatch(1);
        final CountDownLatch castVolMuted = new CountDownLatch(1);
        CastClient cast = new CastClient("Bedroom Nest Audio", "127.0.0.1", castPort);
        cast.start(new CastClient.Listener() {
            @Override
            public void onMediaUpdated(CastClient.MediaSnapshot snap) {
                if (snap.connected && "YouTube Music".equals(snap.appName) && "Midnight City".equals(snap.title)
                        && "PLAYING".equals(snap.playerState)) {
                    castReady.countDown();
                }
                if ("PAUSED".equals(snap.playerState)) castPaused.countDown();
                if ("Nights".equals(snap.title) && "Frank Ocean".equals(snap.artist)) castNextTrack.countDown();
                if (Math.abs(snap.volumeLevel - 0.72f) < 0.02f && snap.muted) castVolMuted.countDown();
            }
        });
        try {
            check(castReady.await(5, TimeUnit.SECONDS), "Timed out waiting for live Cast YouTube Music status");
            check(cast.submitPlayPauseAsync(), "Cast pause command failed");
            check(castPaused.await(4, TimeUnit.SECONDS), "Timed out waiting for Cast PAUSED push");
            check(cast.submitNextAsync(), "Cast nextTrack command failed");
            check(castNextTrack.await(4, TimeUnit.SECONDS), "Timed out waiting for Cast next track (Nights)");
            check(cast.submitVolumeAsync(0.72f), "Cast setVolume failed");
            check(cast.submitToggleMuteAsync(), "Cast toggleMute failed");
            check(castVolMuted.await(4, TimeUnit.SECONDS), "Timed out waiting for Cast volume+mute update");
            check(cast.submitStopAsync(), "Cast stopMedia failed");
            Thread.sleep(250);
        } finally {
            cast.stop();
        }

        // 11. LIVE CameraStreamClient: LAN SSRF guard, MJPEG multipart + Bearer auth, JPEG snapshot fallback, instant stop
        check(CameraStreamClient.isAllowedLanCameraUrl("http://127.0.0.1:8123/api/camera_proxy/camera.doorbell"),
                "Loopback camera URL must be allowed");
        check(!CameraStreamClient.isAllowedLanCameraUrl("http://8.8.8.8/stream.mjpeg"),
                "Public IP camera URL must be blocked (SSRF/token leak guard)");
        check(!CameraStreamClient.isAllowedLanCameraUrl("file:///etc/passwd"),
                "Non-HTTP camera URL must be blocked");

        final byte[] fakeJpeg = new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0x00, 0x02, (byte) 0xFF, (byte) 0xD9};
        final AtomicBoolean sawBearer = new AtomicBoolean(false);
        final java.util.concurrent.atomic.AtomicInteger flakyStreamHits = new java.util.concurrent.atomic.AtomicInteger(0);
        final java.net.ServerSocket camSrv = new java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"));
        final int camPort = camSrv.getLocalPort();
        final AtomicBoolean camSrvStop = new AtomicBoolean(false);
        Thread camSrvThread = new Thread(new Runnable() {
            @Override
            public void run() {
                while (!camSrvStop.get()) {
                    try {
                        final java.net.Socket s = camSrv.accept();
                        s.setSoTimeout(3000);
                        Thread h = new Thread(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    BufferedReader br = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.ISO_8859_1));
                                    String reqLine = br.readLine();
                                    String line;
                                    while ((line = br.readLine()) != null && !line.isEmpty()) {
                                        if (line.toLowerCase(java.util.Locale.US).startsWith("authorization:")
                                                && line.contains("Bearer TEST_CAM_SECRET")) {
                                            sawBearer.set(true);
                                        }
                                    }
                                    OutputStream os = s.getOutputStream();
                                    if (reqLine != null && reqLine.contains(" /mjpeg ")) {
                                        String hdr = "HTTP/1.1 200 OK\r\nContent-Type: multipart/x-mixed-replace; boundary=frame\r\n\r\n";
                                        os.write(hdr.getBytes(StandardCharsets.ISO_8859_1));
                                        for (int i = 0; i < 3; i++) {
                                            String part = "--frame\r\nContent-Type: image/jpeg\r\nContent-Length: " + fakeJpeg.length + "\r\n\r\n";
                                            os.write(part.getBytes(StandardCharsets.ISO_8859_1));
                                            os.write(fakeJpeg);
                                            os.write("\r\n".getBytes(StandardCharsets.ISO_8859_1));
                                            os.flush();
                                            Thread.sleep(30);
                                        }
                                    } else if (reqLine != null && reqLine.contains(" /mjpeg-noclen ")) {
                                        String hdr = "HTTP/1.1 200 OK\r\nContent-Type: multipart/x-mixed-replace; boundary=--frameboundary\r\n\r\n";
                                        os.write(hdr.getBytes(StandardCharsets.ISO_8859_1));
                                        for (int i = 0; i < 2; i++) {
                                            os.write("--frameboundary\r\nContent-Type: image/jpeg\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                                            os.write(fakeJpeg);
                                            os.write("\r\n".getBytes(StandardCharsets.ISO_8859_1));
                                        }
                                        os.write("--frameboundary--\r\n".getBytes(StandardCharsets.ISO_8859_1));
                                        os.flush();
                                    } else if (reqLine != null && reqLine.contains(" /empty-mjpeg ")) {
                                        String hdr = "HTTP/1.1 200 OK\r\nContent-Type: multipart/x-mixed-replace; boundary=--frameboundary\r\n\r\n";
                                        os.write(hdr.getBytes(StandardCharsets.ISO_8859_1));
                                        os.flush();
                                    } else if (reqLine != null && reqLine.contains(" /api/states ")) {
                                        String body = "[{\"entity_id\":\"light.office\",\"state\":\"on\",\"attributes\":{\"friendly_name\":\"Office Light\"}},"
                                                + "{\"entity_id\":\"camera.google_doorbell\",\"state\":\"streaming\",\"attributes\":{\"friendly_name\":\"Front Doorbell\"}},"
                                                + "{\"entity_id\":\"camera.driveway_cam\",\"state\":\"idle\",\"attributes\":{\"friendly_name\":\"Driveway\"}}]";
                                        byte[] b = body.getBytes(StandardCharsets.UTF_8);
                                        String hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " + b.length + "\r\n\r\n";
                                        os.write(hdr.getBytes(StandardCharsets.ISO_8859_1));
                                        os.write(b);
                                        os.flush();
                                    } else if (reqLine != null && reqLine.contains(" /flaky-mjpeg ")) {
                                        if (flakyStreamHits.incrementAndGet() == 1) {
                                            os.write("HTTP/1.1 500 ERR\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                                            os.flush();
                                        } else {
                                            String hdr = "HTTP/1.1 200 OK\r\nContent-Type: multipart/x-mixed-replace; boundary=frame\r\n\r\n";
                                            os.write(hdr.getBytes(StandardCharsets.ISO_8859_1));
                                            String part = "--frame\r\nContent-Type: image/jpeg\r\nContent-Length: " + fakeJpeg.length + "\r\n\r\n";
                                            os.write(part.getBytes(StandardCharsets.ISO_8859_1));
                                            os.write(fakeJpeg);
                                            os.write("\r\n".getBytes(StandardCharsets.ISO_8859_1));
                                            os.flush();
                                        }
                                    } else if (reqLine != null && reqLine.contains(" /snap.jpg ")) {
                                        String hdr = "HTTP/1.1 200 OK\r\nContent-Type: image/jpeg\r\nContent-Length: " + fakeJpeg.length + "\r\n\r\n";
                                        os.write(hdr.getBytes(StandardCharsets.ISO_8859_1));
                                        os.write(fakeJpeg);
                                        os.flush();
                                    } else {
                                        os.write("HTTP/1.1 500 ERR\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                                        os.flush();
                                    }
                                } catch (Exception ignored) {
                                } finally {
                                    try { s.close(); } catch (Exception ignored) {}
                                }
                            }
                        });
                        h.setDaemon(true);
                        h.start();
                    } catch (Exception ignored) {
                        if (camSrvStop.get()) break;
                    }
                }
            }
        });
        camSrvThread.setDaemon(true);
        camSrvThread.start();
        try {
            final CountDownLatch mjpegFrames = new CountDownLatch(3);
            final CountDownLatch noClenFrames = new CountDownLatch(2);
            final CountDownLatch zeroFrameErr = new CountDownLatch(1);
            final CountDownLatch snapFallback = new CountDownLatch(1);
            final CountDownLatch recoveredAfter500 = new CountDownLatch(1);
            final AtomicBoolean countingNoClen = new AtomicBoolean(false);
            final AtomicBoolean countingRecovery = new AtomicBoolean(false);
            CameraStreamClient cam = new CameraStreamClient(new CameraStreamClient.Listener() {
                @Override
                public void onJpegFrame(byte[] jpegBytes, CameraStreamClient.CameraSnapshot snap) {
                    if (jpegBytes.length == fakeJpeg.length && "mjpeg".equals(snap.mode)) {
                        if (countingRecovery.get()) recoveredAfter500.countDown();
                        else if (countingNoClen.get()) noClenFrames.countDown();
                        else mjpegFrames.countDown();
                    } else if (jpegBytes.length == fakeJpeg.length && "snapshot".equals(snap.mode)) {
                        snapFallback.countDown();
                    }
                }
                @Override
                public void onCameraStatus(CameraStreamClient.CameraSnapshot snap) {
                    if ("error".equals(snap.mode) && snap.lastError.contains("0 frames")) {
                        zeroFrameErr.countDown();
                    }
                }
            });
            try {
                cam.configure("http://127.0.0.1:" + camPort + "/mjpeg", "", "Bearer TEST_CAM_SECRET", 400);
                cam.setActive(true);
                check(mjpegFrames.await(5, TimeUnit.SECONDS), "Timed out receiving 3 MJPEG frames");
                check(sawBearer.get(), "CameraStreamClient must send Authorization Bearer header to LAN host");
                // Verify no-Content-Length KMP boundary extraction with double-dash boundary header
                countingNoClen.set(true);
                cam.configure("http://127.0.0.1:" + camPort + "/mjpeg-noclen", "", "", 400);
                check(noClenFrames.await(5, TimeUnit.SECONDS), "Timed out receiving 2 boundary-delimited MJPEG frames");
                // Verify HTTP 200 0-byte multipart stream reports '0 frames' error AND falls back to snapshot URL
                cam.configure("http://127.0.0.1:" + camPort + "/empty-mjpeg", "http://127.0.0.1:" + camPort + "/snap.jpg", "Bearer TEST_CAM_SECRET", 400);
                check(zeroFrameErr.await(5, TimeUnit.SECONDS), "Timed out seeing '0 frames' error on 0-byte multipart stream");
                check(snapFallback.await(5, TimeUnit.SECONDS), "Timed out falling back to JPEG snapshot URL after 0-frame stream");
                // Regression (v0.9.1): When stream fails once AND fallback snapshot ALSO returns HTTP 500,
                // CameraStreamClient must bounce back to primary streamUrl and recover instead of sticking on snapshotUrl!
                countingRecovery.set(true);
                cam.configure("http://127.0.0.1:" + camPort + "/flaky-mjpeg", "http://127.0.0.1:" + camPort + "/fail-snap", "Bearer TEST_CAM_SECRET", 400);
                check(recoveredAfter500.await(6, TimeUnit.SECONDS), "Failed recovering primary MJPEG stream after snapshot fallback HTTP 500");
                cam.setActive(false);
                check(!cam.getSnapshot().active, "CameraStreamClient must report active=false after setActive(false)");
            } finally {
                cam.shutdown();
            }
            // Verify Home Assistant LAN /api/states camera.* discovery + SSRF rejection
            java.util.List<CameraStreamClient.DiscoveredHaCamera> haCams =
                    CameraStreamClient.discoverHomeAssistantCameras("http://127.0.0.1:" + camPort, "TEST_CAM_SECRET");
            check(haCams.size() == 2, "Expected exactly 2 HA cameras, got " + haCams.size());
            check("Driveway".equals(haCams.get(0).friendlyName) && "camera.driveway_cam".equals(haCams.get(0).entityId),
                    "HA cameras must be sorted alphabetically by friendlyName");
            check("Front Doorbell".equals(haCams.get(1).friendlyName)
                    && haCams.get(1).streamUrl.endsWith("/api/camera_proxy_stream/camera.google_doorbell")
                    && haCams.get(1).snapshotUrl.endsWith("/api/camera_proxy/camera.google_doorbell"),
                    "HA camera proxy stream/snapshot URLs mismatch");
            boolean haSsrfBlocked = false;
            try {
                CameraStreamClient.discoverHomeAssistantCameras("http://8.8.8.8:8123", "SECRET");
            } catch (java.io.IOException expected) {
                haSsrfBlocked = true;
            }
            check(haSsrfBlocked, "HA camera discovery must block public non-LAN hosts");
        } finally {
            camSrvStop.set(true);
            try { camSrv.close(); } catch (Exception ignored) {}
        }

        // 12. Peer-to-Peer Hydronic Zone Sync (v0.11.0): UDP sync, HMAC verification, Ride-Along no-loop,
        //     Bedroom opt-out, Away safety, aligned pre-heat, and 24-hour 3-room boiler-start reduction!
        final CountDownLatch syncLatch = new CountDownLatch(1);
        ZoneSyncClient peerOffice = new ZoneSyncClient("dev_office", 0, null);
        ZoneSyncClient peerBijkeuken = new ZoneSyncClient("dev_bijkeuken", 0, new ZoneSyncClient.Listener() {
            @Override public void onPeerDemandChanged(ZoneSyncClient.SyncSummary sum) {
                if (sum.peerPrimaryDemand && sum.peers.size() == 1) syncLatch.countDown();
            }
        });
        try {
            peerOffice.configure("Main Floor", "shared_boiler_key");
            peerBijkeuken.configure("Main Floor", "shared_boiler_key");
            // Tampered / wrong-group / self packets must be rejected
            check(!peerBijkeuken.ingestPacketJson("{\"v\":1,\"id\":\"dev_bijkeuken\",\"group\":\"Main Floor\",\"primary\":true}"),
                    "Self packet must be ignored");
            check(!peerBijkeuken.ingestPacketJson("{\"v\":1,\"id\":\"dev_office\",\"group\":\"Main Floor\",\"primary\":true,\"sig\":\"deadbeef\"}"),
                    "Tampered HMAC sync packet must be rejected");
            check(!peerBijkeuken.ingestPacketJson("{\"v\":1,\"id\":\"dev_bed\",\"group\":\"Bedroom\",\"primary\":true}"),
                    "Different sync group packet must be ignored");
            // Send authentic signed UDP packet over loopback between ephemeral sockets
            peerOffice.publishLocalStateToTargets("Office", true, true, 20.4, 21.0,
                    java.net.InetAddress.getByName("127.0.0.1"), peerBijkeuken.getBoundPort(), true);
            check(syncLatch.await(4, TimeUnit.SECONDS), "Timed out receiving signed UDP ZoneSync peer demand");
            check(peerBijkeuken.getSummary().peerPrimaryDemand, "Bijkeuken must see Office primary demand");
        } finally {
            peerOffice.shutdown();
            peerBijkeuken.shutdown();
        }

        // Ride-Along state machine & no-feedback-loop invariants
        HearthConfig cBijk = new HearthConfig();
        cBijk.heatingSyncGroup = "Main Floor";
        cBijk.mode = "heat";
        cBijk.preset = "manual";
        cBijk.targetC = 20.0;
        cBijk.hysteresisC = 0.6; // deadband 19.7..20.3
        ThermostatEngine teBijk = new ThermostatEngine(cBijk);
        teBijk.confirmRelayState(false, 1000L);
        teBijk.updateSensor(ThermostatEngine.SRC_BLE, 19.85, 1000L);
        // Without peer demand, 19.85 is inside deadband -> stays idle
        ThermostatEngine.Decision dIdle = teBijk.evaluate(1000L, Calendar.TUESDAY, 10 * 60);
        check(!dIdle.relayOn && !dIdle.primaryDemand && !dIdle.syncRideAlong, "Inside deadband without peer must stay idle");
        // With peer primary demand -> rides along as non-primary sync_heating!
        teBijk.updatePeerPrimaryDemand(true, 1200L);
        teBijk.updateSensor(ThermostatEngine.SRC_BLE, 19.85, 1200L);
        ThermostatEngine.Decision dRide = teBijk.evaluate(1200L, Calendar.TUESDAY, 10 * 60);
        check(dRide.relayOn && dRide.syncRideAlong && !dRide.primaryDemand && "sync_heating".equals(dRide.state),
                "Ride-along must open relay with syncRideAlong=true and primaryDemand=false: " + dRide.state);
        teBijk.confirmRelayState(true, 1200L);
        // Once peer primary demand ends (and >5 min wax dwell passed), Bijkeuken closes cleanly instead of solo short-cycling
        teBijk.updatePeerPrimaryDemand(false, 1600L);
        teBijk.updateSensor(ThermostatEngine.SRC_BLE, 19.95, 1600L);
        ThermostatEngine.Decision dStop = teBijk.evaluate(1600L, Calendar.TUESDAY, 10 * 60);
        check(!dStop.relayOn && !dStop.syncRideAlong && !dStop.primaryDemand,
                "Ride-along must stop cleanly after peer finishes and dwell elapsed");
        // Bedroom (opt-out: heatingSyncGroup="") MUST ignore peer demand
        HearthConfig cBed = new HearthConfig();
        cBed.heatingSyncGroup = "";
        cBed.mode = "heat";
        cBed.preset = "manual";
        cBed.targetC = 20.0;
        cBed.hysteresisC = 0.6;
        ThermostatEngine teBed = new ThermostatEngine(cBed);
        teBed.confirmRelayState(false, 1000L);
        teBed.updatePeerPrimaryDemand(true, 1200L);
        teBed.updateSensor(ThermostatEngine.SRC_BLE, 19.85, 1200L);
        check(!teBed.evaluate(1200L, Calendar.TUESDAY, 10 * 60).relayOn, "Opt-out Bedroom must ignore peer demand");
        // Away mode MUST never ride along
        cBijk.preset = "away";
        cBijk.awayTargetC = 16.0;
        teBijk.confirmRelayState(false, 1700L);
        teBijk.updatePeerPrimaryDemand(true, 2000L);
        teBijk.updateSensor(ThermostatEngine.SRC_BLE, 15.9, 2000L);
        check(!teBijk.evaluate(2000L, Calendar.TUESDAY, 10 * 60).syncRideAlong, "Away preset must never ride along");

        // 24-hour 3-room boiler-start reduction simulation (unsynced vs synced)
        int unsyncedStarts = simulateThreeRoomBoilerStarts(false);
        int syncedStarts = simulateThreeRoomBoilerStarts(true);
        System.out.println("ZONE_SYNC_24H_BOILER_STARTS unsynced=" + unsyncedStarts + " synced=" + syncedStarts);
        check(syncedStarts < unsyncedStarts,
                "Zone sync must strictly reduce 24h boiler starts: synced=" + syncedStarts + " unsynced=" + unsyncedStarts);

        // 15. v0.11.1 Asymmetric sensor_disagreement + 1.5C hysteresis (Shelly X1 wall-box self-heating fix)
        HearthConfig cDis = new HearthConfig();
        cDis.mode = "heat";
        cDis.preset = "manual";
        cDis.targetC = 21.0;
        cDis.hysteresisC = 0.3;
        ThermostatEngine teDis = new ThermostatEngine(cDis);
        teDis.confirmRelayState(false, 1000L);
        // Hallway real-world case: BLE=20.6C, SHT3x=26.63C (+6.03C wall-box self-heat) MUST stay on ble_blu_ht!
        teDis.updateSensor(ThermostatEngine.SRC_BLE, 20.6, 1200L);
        teDis.updateSensor(ThermostatEngine.SRC_SHT3X, 26.63, 1200L);
        ThermostatEngine.Decision dHall1 = teDis.evaluate(1200L, Calendar.WEDNESDAY, 10 * 60);
        check(!dHall1.sensorDisagreement && ThermostatEngine.SRC_BLE.equals(dHall1.activeSensor) && dHall1.relayOn,
                "v0.11.1: +6.03C SHT3x self-heating must NOT trigger disagreement or block heating");
        // Cooler hallway night: BLE=17.5C, SHT3x=26.6C (+9.1C self-heat) still <= 12.0C -> stays on BLE!
        teDis.updateSensor(ThermostatEngine.SRC_BLE, 17.5, 1260L);
        teDis.updateSensor(ThermostatEngine.SRC_SHT3X, 26.6, 1260L);
        ThermostatEngine.Decision dHall2 = teDis.evaluate(1260L, Calendar.WEDNESDAY, 10 * 60);
        check(!dHall2.sensorDisagreement && ThermostatEngine.SRC_BLE.equals(dHall2.activeSensor),
                "v0.11.1: +9.1C SHT3x self-heating must stay on ble_blu_ht");
        // Freezer/outdoors BLE sensor: BLE=4.0C, SHT3x=25.0C (+21.0C > 12.0C) -> MUST trigger disagreement & block fake frost!
        teDis.updateSensor(ThermostatEngine.SRC_BLE, 4.0, 1320L);
        teDis.updateSensor(ThermostatEngine.SRC_SHT3X, 25.0, 1320L);
        ThermostatEngine.Decision dFreezer = teDis.evaluate(1320L, Calendar.WEDNESDAY, 10 * 60);
        check(dFreezer.sensorDisagreement && ThermostatEngine.SRC_SHT3X.equals(dFreezer.activeSensor) && !dFreezer.relayOn,
                "v0.11.1: implausibly cold BLE (21C below SHT3x) must fall back to internal_sht3x and block frost/heat");
        // Hysteresis check: gap narrows to 11.2C (> 10.5C clear limit) -> MUST stay latched (zero flapping!)
        teDis.updateSensor(ThermostatEngine.SRC_BLE, 13.8, 1380L);
        teDis.updateSensor(ThermostatEngine.SRC_SHT3X, 25.0, 1380L);
        ThermostatEngine.Decision dHystHold = teDis.evaluate(1380L, Calendar.WEDNESDAY, 10 * 60);
        check(dHystHold.sensorDisagreement && ThermostatEngine.SRC_SHT3X.equals(dHystHold.activeSensor),
                "v0.11.1: disagreement must hold within 1.5C hysteresis band (11.2C > 10.5C)");
        // Gap narrows to 10.0C (<= 10.5C clear limit) -> clears back to BLE!
        teDis.updateSensor(ThermostatEngine.SRC_BLE, 15.0, 1440L);
        teDis.updateSensor(ThermostatEngine.SRC_SHT3X, 25.0, 1440L);
        ThermostatEngine.Decision dHystClear = teDis.evaluate(1440L, Calendar.WEDNESDAY, 10 * 60);
        check(!dHystClear.sensorDisagreement && ThermostatEngine.SRC_BLE.equals(dHystClear.activeSensor),
                "v0.11.1: disagreement must clear once spread <= 10.5C");
        // Reverse direction: BLE hotter than SHT3x by +6.5C (> 6.0C strict limit) -> MUST trigger disagreement!
        teDis.updateSensor(ThermostatEngine.SRC_BLE, 29.5, 1500L);
        teDis.updateSensor(ThermostatEngine.SRC_SHT3X, 23.0, 1500L);
        ThermostatEngine.Decision dHotBle = teDis.evaluate(1500L, Calendar.WEDNESDAY, 10 * 60);
        check(dHotBle.sensorDisagreement && ThermostatEngine.SRC_SHT3X.equals(dHotBle.activeSensor),
                "v0.11.1: external sensor >6C warmer than SHT3x must still trigger strict disagreement");

        System.out.println("ALL_JAVA_TESTS_PASSED");
    }

    private static int simulateThreeRoomBoilerStarts(boolean enableSync) {
        HearthConfig[] cfgs = new HearthConfig[3];
        ThermostatEngine[] engines = new ThermostatEngine[3];
        double[] temps = {20.2, 19.95, 20.1};
        double[] targets = {20.5, 20.0, 20.5};
        double[] lossPerStep = {0.011, 0.014, 0.009}; // staggered per-room heat loss per 2-min step
        double[] gainPerStep = {0.045, 0.050, 0.042};
        boolean[] relays = {false, false, false};
        boolean[] primaries = {false, false, false};
        for (int i = 0; i < 3; i++) {
            cfgs[i] = new HearthConfig();
            cfgs[i].mode = "heat";
            cfgs[i].preset = "manual";
            cfgs[i].targetC = targets[i];
            cfgs[i].hysteresisC = 0.6;
            cfgs[i].heatingSyncGroup = enableSync ? "Main Floor" : "";
            engines[i] = new ThermostatEngine(cfgs[i]);
            engines[i].confirmRelayState(false, 1000L);
        }
        int boilerStarts = 0;
        boolean prevBoilerOn = false;
        long t = 1000L;
        for (int step = 0; step < 720; step++) { // 24 hours @ 2-min steps
            t += 120L;
            boolean anyPrimary = primaries[0] || primaries[1] || primaries[2];
            boolean anyRelay = false;
            for (int i = 0; i < 3; i++) {
                temps[i] += relays[i] ? gainPerStep[i] : -lossPerStep[i];
                engines[i].updateSensor(ThermostatEngine.SRC_BLE, temps[i], t);
                boolean peerHasPrimary = false;
                for (int j = 0; j < 3; j++) if (j != i && primaries[j]) peerHasPrimary = true;
                engines[i].updatePeerPrimaryDemand(enableSync && peerHasPrimary, t);
                ThermostatEngine.Decision d = engines[i].evaluate(t, Calendar.WEDNESDAY, (int) ((t / 60L) % 1440L));
                relays[i] = d.relayOn;
                primaries[i] = d.primaryDemand;
                engines[i].confirmRelayState(d.relayOn, t);
                if (d.relayOn) anyRelay = true;
            }
            if (anyRelay && !prevBoilerOn) boilerStarts++;
            prevBoilerOn = anyRelay;
        }
        return boilerStarts;
    }

    private static int httpGetCode(String url, String auth) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(3000);
        c.setReadTimeout(3000);
        if (auth != null) c.setRequestProperty("Authorization", auth);
        int code = c.getResponseCode();
        c.disconnect();
        return code;
    }

    private static String httpGet(String url, String auth) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(3000);
        c.setReadTimeout(3000);
        if (auth != null) c.setRequestProperty("Authorization", auth);
        check(c.getResponseCode() == 200, "Expected HTTP 200 for " + url);
        try (BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
            StringBuilder sb = new StringBuilder();
            String l;
            while ((l = br.readLine()) != null) sb.append(l);
            return sb.toString();
        } finally {
            c.disconnect();
        }
    }

    private static int httpPostCode(String url, String body, String auth, String ct, String origin) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(3000);
        c.setReadTimeout(3000);
        if (auth != null) c.setRequestProperty("Authorization", auth);
        if (ct != null) c.setRequestProperty("Content-Type", ct);
        if (origin != null) c.setRequestProperty("Origin", origin);
        try (OutputStream os = c.getOutputStream()) {
            os.write(body.getBytes(StandardCharsets.UTF_8));
        }
        int code = c.getResponseCode();
        c.disconnect();
        return code;
    }
}
