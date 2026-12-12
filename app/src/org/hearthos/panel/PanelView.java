package org.hearthos.panel;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import java.text.SimpleDateFormat;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * HearthOS v0.5.0 — Astra-ergonomics + Hybrid Visual-Craft 720x720 Canvas UI for Shelly Wall Display X1.
 *
 * Physical geometry (72 mm x 72 mm active display => 10 px ~ 1 mm):
 *   - Minimum primary touch target height: 96 px (9.6 mm), 16 px gaps, 24 px margins.
 *   - Strict ACTION_DOWN -> ACTION_UP target matching (sliding finger off/onto controls never misfires).
 *   - Climate: 152 px temperature, 68 px target, 128x108 px +/- with press-and-hold repeat,
 *     subtle non-interactive amber visual arc (zero dial touch-steal), explicit Manual state,
 *     persistent 228x96 px Room Lights toggle, and 1-tap 96x96 px Music Play/Pause & Next shortcuts.
 *   - Lights: 2x2 grid of 328x156 px cards physically split into 100x156 px Power + 16 px dead gap +
 *     212x156 px horizontal drag-only dimmer (>=18 px drag threshold prevents 2 AM accidental light-on!).
 *   - Music: 46 px title, vector transport icons (132/224/132 px), high-contrast volume readout outside fill.
 *   - Night Sleep: Pure #000000, 144 px #A06A42 clock, 48 px temp/state (or #FF827C fault alert),
 *     12-position burn-in pixel shift, first touch wakes into Climate only.
 */
public final class PanelView extends View {
    public interface UiActions {
        void onSetTarget(double targetC);
        void onDeltaTarget(double deltaC);
        void onSelectPreset(String preset);
        void onCycleMode();
        void onQuickToggleRoomLights();
        void onToggleSleep();
        void onWake();
        void onCycleNightHours();
        void onCycleScheduleFeatures();
        void onPairDiscoveredHue(String preferredIp);
        void onToggleHueGroup(String groupId, boolean newState);
        void onToggleHueLight(String lightId, boolean newState);
        void onDimHueLight(String lightId, float brightness);
        void onSetHueColorTemp(int mirek);
        void onRecallHueScene(String sceneId);
        void onBindBleSensor(String mac);
        void onSelectCastSpeaker(CastClient.SpeakerInfo speaker);
        void onCastPlayPause();
        void onCastNext();
        void onCastPrev();
        void onCastStop();
        void onCastVolume(float level);
        void onCastToggleMute();
        void onCastPreset(String presetName);
        void onOtaButtonTap();
        void onRotateApiToken();
        void onOpenWifiSettings();
        void onUserInteraction();
    }

    // True neutral black/charcoal IPS palette (0 blue cast on Shelly X1 LCD; red strictly reserved for faults)
    private static final int COL_BG = Color.parseColor("#000000");
    private static final int COL_CARD = Color.parseColor("#0B0B0D");
    private static final int COL_SURFACE = Color.parseColor("#151518");
    private static final int COL_SELECTED = Color.parseColor("#2B1D10");
    private static final int COL_TEXT = Color.parseColor("#F5F4F0");
    private static final int COL_MUTED = Color.parseColor("#9E9EA8");
    private static final int COL_AMBER = Color.parseColor("#FFAA4C");
    private static final int COL_AMBER_DIM = Color.parseColor("#6E461C");
    private static final int COL_HEALTHY = Color.parseColor("#5AD8A6");
    private static final int COL_FAULT = Color.parseColor("#FF6B66");
    private static final int COL_FAULT_BG = Color.parseColor("#331214");
    private static final int COL_NIGHT_AMBER = Color.parseColor("#A06A42");
    private static final int COL_NIGHT_HINT = Color.parseColor("#543A26");
    private static final int COL_BORDER = Color.parseColor("#27272D");

    private static final float DRAG_THRESHOLD_PX = 18f;
    private static final long HOLD_INITIAL_DELAY_MS = 450L;
    private static final long HOLD_REPEAT_MS = 320L;
    private static final long CONFIRM_WINDOW_MS = 4500L;

    private final Paint pFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pText = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path tmpPath = new Path();
    private final SimpleDateFormat clockFmt = new SimpleDateFormat("HH:mm", Locale.US);
    private final UiActions actions;

    // Owned strictly by Android UI thread
    private long lastSnapshotSeq = -1L;
    private ThermostatService.UiSnapshot snap = new ThermostatService.UiSnapshot(
            0L, "Bedroom", "heat", "schedule",
            new ThermostatEngine.Decision(false, 21.0, null, "none", "initializing", false, false, false, false, false),
            Double.NaN, Double.NaN, Double.NaN, Float.NaN, Double.NaN,
            false, false, false, "127.0.0.1", "", "v" + OtaManager.CURRENT_VERSION + " · Tap to Check",
            false, "", Collections.<SharedNsdCoordinator.HueBridgeInfo>emptyList(),
            false, "", "Press link button on any Hue Bridge, then tap Pair",
            "", "",
            Collections.<HueBridgeClient.GroupState>emptyList(),
            Collections.<HueBridgeClient.LightState>emptyList(),
            Collections.<HueBridgeClient.SceneState>emptyList(),
            Collections.<BleBthomeScanner.DiscoveredSensor>emptyList(),
            CastClient.MediaSnapshot.disconnected("No Speaker", "", 8009),
            Collections.<CastClient.SpeakerInfo>emptyList(),
            "Chill Mix,Focus,Morning", "",
            true, "23:00", "07:09", false,
            "09:00", "18:00", 21.0, 19.0, 0.60, true, true);

    private int activeTab = 0; // 0=Climate, 1=Lights, 2=Music, 3=Sensors, 4=System
    private int lightPage = 0;
    private int colorTempIdx = 1; // 0=2200K, 1=2700K, 2=3500K, 3=5000K
    private int hueGroupIdx = 0;
    private String selectedHueBridgeIp = ""; // "" = auto-try all discovered Hue Bridges!
    private long tokenRevealUntilMonoMs = 0L;
    private long rotateConfirmUntilMonoMs = 0L;
    private String pendingBindMac = null;
    private long bindConfirmUntilMonoMs = 0L;

    // Strict DOWN -> UP hit-target tracking & single-pointer drag state
    private int activePointerId = MotionEvent.INVALID_POINTER_ID;
    private String downTarget = null;
    private float downX = -1f, downY = -1f;
    private boolean holdFired = false;
    private double holdDeltaC = 0.0;

    private String draggingLightId = null;
    private boolean lightDragActivated = false;
    private float draggingLightPct = 100f;
    private RectF draggingLightRect = null;

    private boolean draggingVolume = false;
    private boolean volumeDragActivated = false;
    private float pendingVolume = 0.5f;
    private long lastDragDispatchMs = 0L;

    private final Runnable holdRepeatTask = new Runnable() {
        @Override
        public void run() {
            if (snap.nightSleep) {
                cancelAllGestures();
                return;
            }
            if ("climate_minus".equals(downTarget) || "climate_plus".equals(downTarget)) {
                holdFired = true;
                actions.onUserInteraction();
                actions.onDeltaTarget(holdDeltaC);
                postDelayed(this, HOLD_REPEAT_MS);
            }
        }
    };

    // ---- Shared 720x720 physical-mm layout rects (header y=20..116, main y=132..472, sec y=488..584, nav y=600..696) ----
    private final RectF hdrRoomMode = new RectF(24, 20, 248, 116);      // 224x96
    private final RectF hdrQuick1 = new RectF(260, 20, 356, 116);       // 96x96 (Pause/Play or Sleep)
    private final RectF hdrQuick2 = new RectF(364, 20, 460, 116);       // 96x96 (Next track)
    private final RectF hdrRoomLights = new RectF(468, 20, 696, 116);   // 228x96 persistent room lights

    private final RectF hdrHueGroup = new RectF(24, 20, 268, 116);      // 244x96
    private final RectF hdrHueTemp = new RectF(280, 20, 456, 116);      // 176x96
    private final RectF hdrCastSpeaker = new RectF(24, 20, 456, 116);   // 432x96

    // Climate main (y=132..472) & presets (y=488..584)
    private final RectF mainCard = new RectF(24, 132, 696, 472);
    private final RectF tempBarRect = new RectF(56, 152, 664, 160);
    private final RectF btnMinus = new RectF(44, 356, 172, 460);        // 128x104
    private final RectF btnPlus = new RectF(548, 356, 676, 460);        // 128x104
    private final RectF[] presetRects = new RectF[4];                   // 4 x 156x96
    private final String[] presetNames = {"schedule", "boost", "eco", "away"};
    private final String[] presetLabels = {"Schedule", "Boost", "Eco", "Away"};

    // Lights: 2x2 grid of 328x156 cards split into 100x156 Power + 16px dead gap + 212x156 Dimmer
    private final RectF[] lightCardRects = new RectF[4];
    private final RectF[] lightPowerRects = new RectF[4];
    private final RectF[] lightDimRects = new RectF[4];
    private final RectF[] hueBridgeChips = new RectF[3];                // Up to 3 selectable bridge chips (Auto + 2 IPs)
    private final RectF huePairBtn = new RectF(108, 354, 612, 454);     // 504x100
    private final RectF[] sceneRects = new RectF[4];                    // 4 x 156x96
    private final int[] colorTempMireks = {454, 370, 286, 200};
    private final String[] colorTempLabels = {"2200K", "2700K", "3500K", "5000K"};

    // Music: transport (y=252..352) + volume (y=368..460) + presets (y=488..584)
    private final RectF btnCastPrev = new RectF(44, 252, 176, 352);     // 132x100
    private final RectF btnCastPlay = new RectF(192, 252, 416, 352);    // 224x100
    private final RectF btnCastNext = new RectF(432, 252, 564, 352);    // 132x100
    private final RectF btnCastStop = new RectF(580, 252, 676, 352);    // 96x100
    private final RectF castVolBar = new RectF(44, 368, 536, 464);      // 492x96 (>=96px min!)
    private final RectF btnCastMute = new RectF(552, 368, 676, 464);    // 124x96 (>=96px min!)
    private final RectF[] castPresetRects = new RectF[3];               // 3 x 212x96

    // Sensors & System: 4 clean 672x104 rows (y=132, 248, 364, 480)
    private final RectF[] listRows = new RectF[4];
    private final RectF sysNightCfg = new RectF(24, 132, 468, 236);     // 444x104
    private final RectF sysSleepNow = new RectF(484, 132, 696, 236);    // 212x104
    private final RectF sysSchedCfg = new RectF(24, 248, 468, 352);     // 444x104
    private final RectF sysWifiBtn = new RectF(484, 248, 696, 352);     // 212x104
    private final RectF sysTokenReveal = new RectF(24, 480, 468, 584);  // 444x104
    private final RectF sysTokenRotate = new RectF(484, 480, 696, 584); // 212x104

    // Bottom permanent 5-tab bar (y=600..696, 124x96 each)
    private final RectF[] tabRects = new RectF[5];
    private final String[] tabLabels = {"Climate", "Lights", "Music", "Sensors", "System"};

    // Minute-based burn-in pixel shift offsets
    private static final float[][] SLEEP_SHIFTS = {
            {-22, -16}, {0, -22}, {22, -16}, {26, 0}, {22, 16}, {0, 22},
            {-22, 16}, {-26, 0}, {-12, -10}, {12, -10}, {12, 10}, {-12, 10}
    };

    public PanelView(Context context, UiActions actions) {
        super(context);
        this.actions = actions;
        initRects();
    }

    private void initRects() {
        for (int i = 0; i < 4; i++) {
            float x = 24f + i * 172f;
            presetRects[i] = new RectF(x, 488, x + 156f, 584);
            sceneRects[i] = new RectF(x, 488, x + 156f, 584);
        }
        for (int i = 0; i < 4; i++) {
            float x = (i % 2 == 0) ? 24f : 368f;
            float y = (i < 2) ? 132f : 304f;
            lightCardRects[i] = new RectF(x, y, x + 328f, y + 156f);
            lightPowerRects[i] = new RectF(x, y, x + 100f, y + 156f);
            lightDimRects[i] = new RectF(x + 116f, y, x + 328f, y + 156f);
        }
        for (int i = 0; i < 3; i++) {
            float x = 24f + i * 228f;
            castPresetRects[i] = new RectF(x, 488, x + 212f, 584);
            float bx = 44f + i * 214f;
            hueBridgeChips[i] = new RectF(bx, 274f, bx + 204f, 338f);
        }
        for (int i = 0; i < 4; i++) {
            float y = 132f + i * 116f;
            listRows[i] = new RectF(24f, y, 696f, y + 104f);
        }
        for (int i = 0; i < 5; i++) {
            float x = 24f + i * 136f;
            tabRects[i] = new RectF(x, 600f, x + 124f, 696f);
        }
    }

    public void postSnapshot(final ThermostatService.UiSnapshot next) {
        if (next == null) return;
        post(new Runnable() {
            @Override
            public void run() {
                if (next.seq < lastSnapshotSeq) return;
                boolean wokeFromSleep = snap.nightSleep && !next.nightSleep;
                boolean enteredSleep = !snap.nightSleep && next.nightSleep;
                lastSnapshotSeq = next.seq;
                snap = next;
                if (enteredSleep) {
                    cancelAllGestures(); // Never let hold-repeat or drag survive into Night Sleep!
                }
                if (wokeFromSleep) {
                    activeTab = 0; // Always wake into Climate (never into System controls)
                }
                if (!draggingVolume) {
                    pendingVolume = snap.mediaSnap.volumeLevel;
                }
                invalidate();
            }
        });
    }

    @Override
    protected void onDetachedFromWindow() {
        cancelAllGestures();
        super.onDetachedFromWindow();
    }

    @Override
    protected void onDraw(Canvas c) {
        super.onDraw(c);
        c.save();
        c.scale(getWidth() / 720f, getHeight() / 720f);

        if (snap.nightSleep) {
            drawNightSleep(c);
            c.restore();
            return;
        }

        c.drawColor(COL_BG);
        drawHeader(c);

        if (activeTab == 0) drawClimateTab(c);
        else if (activeTab == 1) drawLightsTab(c);
        else if (activeTab == 2) drawMusicTab(c);
        else if (activeTab == 3) drawSensorsTab(c);
        else drawSystemTab(c);

        drawBottomNav(c);
        c.restore();
    }

    // ---- Night Sleep Mode ----

    private void drawNightSleep(Canvas c) {
        c.drawColor(Color.BLACK);
        int idx = (int) ((System.currentTimeMillis() / 60000L) % SLEEP_SHIFTS.length);
        float sx = SLEEP_SHIFTS[idx][0];
        float sy = SLEEP_SHIFTS[idx][1];

        pText.setTextAlign(Paint.Align.CENTER);
        pText.setFakeBoldText(false);
        pText.setColor(COL_NIGHT_AMBER);
        pText.setTextSize(144f);
        c.drawText(clockFmt.format(new Date()), 360f + sx, 340f + sy, pText);

        ThermostatEngine.Decision dec = snap.decision;
        boolean fault = hasVisibleFault();
        String tempStr = dec.currentTempC != null ? String.format(Locale.US, "%.1f°", dec.currentTempC) : "--.-°";
        String stateStr = humanFaultOrState();
        pText.setColor(fault ? COL_FAULT : COL_NIGHT_AMBER);
        pText.setFakeBoldText(fault);
        pText.setTextSize(fault ? 36f : 46f);
        String line = fault ? stateStr : (tempStr + " · " + stateStr);
        c.drawText(fitText(line, 640f, pText), 360f + sx, 422f + sy, pText);

        pText.setFakeBoldText(false);
        pText.setColor(COL_NIGHT_HINT);
        pText.setTextSize(26f);
        c.drawText("Tap anywhere to wake", 360f + sx, 640f, pText);
    }

    // ---- Shared Header (y: 20..116, >=96 px touch targets) ----

    private void drawHeader(Canvas c) {
        // Persistent top-right Room Lights Toggle (228x96 px) on EVERY awake tab
        HueBridgeClient.GroupState primary = resolvePrimaryGroup();
        boolean lightsOn = primary != null && primary.on;
        boolean lightsPressed = "hdr_lights".equals(downTarget);
        drawCard(c, hdrRoomLights, 22f,
                lightsPressed ? COL_AMBER : (lightsOn ? COL_SELECTED : COL_SURFACE),
                lightsOn ? COL_AMBER : COL_BORDER, lightsOn ? 2.5f : 1.5f);
        drawBulbIcon(c, hdrRoomLights.left + 40f, hdrRoomLights.centerY(), 20f,
                lightsPressed ? COL_BG : (lightsOn ? COL_AMBER : COL_MUTED));
        pText.setTextAlign(Paint.Align.LEFT);
        pText.setFakeBoldText(true);
        pText.setTextSize(26f);
        pText.setColor(lightsPressed ? COL_BG : (lightsOn ? COL_AMBER : COL_TEXT));
        c.drawText(snap.huePaired ? (lightsOn ? "Lights ON" : "Lights") : "Pair Hue",
                hdrRoomLights.left + 72f, hdrRoomLights.centerY() + 9f, pText);

        if (activeTab == 0) {
            // Room + HVAC Mode card (224x96)
            boolean modePressed = "hdr_mode".equals(downTarget);
            drawCard(c, hdrRoomMode, 22f, modePressed ? COL_SELECTED : COL_SURFACE, COL_BORDER, 1.5f);
            pText.setTextAlign(Paint.Align.LEFT);
            pText.setFakeBoldText(true);
            pText.setTextSize(26f);
            pText.setColor(COL_TEXT);
            c.drawText(fitText(snap.roomName, 192f, pText), hdrRoomMode.left + 18f, hdrRoomMode.top + 42f, pText);
            pText.setTextSize(22f);
            pText.setColor("off".equals(snap.mode) ? COL_MUTED : COL_AMBER);
            c.drawText("Mode: " + snap.mode.toUpperCase(Locale.US), hdrRoomMode.left + 18f, hdrRoomMode.top + 76f, pText);

            // Quick shortcut buttons: 1-tap Music Pause/Play & Next when Cast active, else Night Sleep!
            CastClient.MediaSnapshot ms = snap.mediaSnap;
            boolean castActive = ms.connected && ("PLAYING".equals(ms.playerState) || "PAUSED".equals(ms.playerState));
            if (castActive) {
                boolean p1 = "hdr_cast_pp".equals(downTarget);
                boolean p2 = "hdr_cast_next".equals(downTarget);
                drawCard(c, hdrQuick1, 22f, p1 ? COL_AMBER : COL_SELECTED, COL_AMBER, 2f);
                if ("PLAYING".equals(ms.playerState)) {
                    drawPauseIcon(c, hdrQuick1.centerX(), hdrQuick1.centerY(), 18f, p1 ? COL_BG : COL_AMBER);
                } else {
                    drawPlayIcon(c, hdrQuick1.centerX(), hdrQuick1.centerY(), 18f, p1 ? COL_BG : COL_AMBER);
                }
                drawCard(c, hdrQuick2, 22f, p2 ? COL_SELECTED : COL_SURFACE, COL_BORDER, 1.5f);
                drawNextIcon(c, hdrQuick2.centerX(), hdrQuick2.centerY(), 18f, COL_TEXT);
            } else {
                boolean ps = "hdr_sleep".equals(downTarget);
                drawCard(c, hdrQuick1, 22f, ps ? COL_SELECTED : COL_SURFACE, COL_BORDER, 1.5f);
                drawMoonIcon(c, hdrQuick1.centerX(), hdrQuick1.top + 38f, 16f, ps ? COL_AMBER : COL_MUTED);
                pText.setTextAlign(Paint.Align.CENTER);
                pText.setFakeBoldText(false);
                pText.setTextSize(19f);
                pText.setColor(ps ? COL_AMBER : COL_MUTED);
                c.drawText("Sleep", hdrQuick1.centerX(), hdrQuick1.bottom - 14f, pText);
                pText.setTextSize(28f);
                pText.setColor(COL_MUTED);
                c.drawText(clockFmt.format(new Date()), hdrQuick2.centerX(), hdrQuick2.centerY() + 10f, pText);
            }
        } else if (activeTab == 1) {
            // Hue Group cycler (244x96) + Color Temp cycler (176x96)
            List<HueBridgeClient.GroupState> groups = snap.hueGroups;
            String grpLabel = "Rooms";
            boolean grpOn = false;
            if (!groups.isEmpty()) {
                HueBridgeClient.GroupState g = groups.get(hueGroupIdx % groups.size());
                grpLabel = g.name;
                grpOn = g.on;
            }
            drawCard(c, hdrHueGroup, 22f,
                    "hdr_hue_group".equals(downTarget) ? COL_SELECTED : COL_SURFACE,
                    grpOn ? COL_AMBER : COL_BORDER, 1.5f);
            pText.setTextAlign(Paint.Align.LEFT);
            pText.setFakeBoldText(true);
            pText.setTextSize(24f);
            pText.setColor(COL_TEXT);
            c.drawText(fitText(grpLabel, 210f, pText), hdrHueGroup.left + 16f, hdrHueGroup.top + 42f, pText);
            pText.setFakeBoldText(false);
            pText.setTextSize(20f);
            pText.setColor(COL_MUTED);
            c.drawText(groups.size() > 1 ? "Tap to switch room" : "Philips Hue v2",
                    hdrHueGroup.left + 16f, hdrHueGroup.top + 74f, pText);

            drawCard(c, hdrHueTemp, 22f,
                    "hdr_hue_temp".equals(downTarget) ? COL_SELECTED : COL_SURFACE, COL_BORDER, 1.5f);
            pText.setTextAlign(Paint.Align.CENTER);
            pText.setFakeBoldText(true);
            pText.setTextSize(24f);
            pText.setColor(COL_AMBER);
            c.drawText(colorTempLabels[colorTempIdx], hdrHueTemp.centerX(), hdrHueTemp.top + 44f, pText);
            pText.setFakeBoldText(false);
            pText.setTextSize(19f);
            pText.setColor(COL_MUTED);
            c.drawText("White Tone", hdrHueTemp.centerX(), hdrHueTemp.top + 74f, pText);
        } else if (activeTab == 2) {
            // Google Cast Speaker / Group selector (432x96)
            CastClient.MediaSnapshot ms = snap.mediaSnap;
            drawCard(c, hdrCastSpeaker, 22f,
                    "hdr_cast_spk".equals(downTarget) ? COL_SELECTED : COL_SURFACE,
                    ms.connected ? COL_AMBER : COL_BORDER, 1.5f);
            pText.setTextAlign(Paint.Align.LEFT);
            pText.setFakeBoldText(true);
            pText.setTextSize(26f);
            pText.setColor(COL_TEXT);
            String spkTitle = (ms.speakerName != null && !ms.speakerName.isEmpty()) ? ms.speakerName : "No Cast Speaker";
            c.drawText(fitText(spkTitle, 396f, pText), hdrCastSpeaker.left + 18f, hdrCastSpeaker.top + 44f, pText);
            pText.setFakeBoldText(false);
            pText.setTextSize(20f);
            pText.setColor(ms.connected ? COL_HEALTHY : COL_MUTED);
            int nSpk = snap.castSpeakers.size();
            String sub = ms.connected
                    ? ("Connected · " + (nSpk > 1 ? "Tap to switch (" + nSpk + ")" : "Cast v2 LAN"))
                    : (nSpk > 0 ? "Tap to connect (" + nSpk + " found)" : "Discovering Google Home...");
            c.drawText(sub, hdrCastSpeaker.left + 18f, hdrCastSpeaker.top + 76f, pText);
        } else {
            pText.setTextAlign(Paint.Align.LEFT);
            pText.setFakeBoldText(true);
            pText.setTextSize(34f);
            pText.setColor(COL_TEXT);
            c.drawText(activeTab == 3 ? "Sensors & BLE" : "System", 28f, 64f, pText);
            pText.setFakeBoldText(false);
            pText.setTextSize(22f);
            pText.setColor(COL_MUTED);
            c.drawText(snap.roomName + " · " + clockFmt.format(new Date()), 28f, 98f, pText);
        }
    }

    // ---- Tab 0: Climate (152 px temp, 68 px target, 128x108 +/- buttons, subtle visual arc) ----

    private void drawClimateTab(Canvas c) {
        ThermostatEngine.Decision dec = snap.decision;
        boolean fault = hasVisibleFault();
        boolean heating = dec.relayOn && !fault;

        drawCard(c, mainCard, 28f, fault ? COL_FAULT_BG : COL_CARD,
                fault ? COL_FAULT : (heating ? COL_AMBER_DIM : COL_BORDER), fault ? 2.5f : 1.5f);

        // Clean NON-INTERACTIVE horizontal setpoint progress bar cleanly ABOVE the 152 px temperature (zero overlap!)
        pFill.setStyle(Paint.Style.FILL);
        pFill.setColor(Color.parseColor("#1F1F24"));
        c.drawRoundRect(tempBarRect, 4f, 4f, pFill);
        double targetRatio = Math.max(0.0, Math.min(1.0, (dec.activeTargetC - 10.0) / 18.0));
        float targetX = tempBarRect.left + (float) (tempBarRect.width() * targetRatio);
        pFill.setColor(fault ? COL_FAULT : (heating ? COL_AMBER : COL_HEALTHY));
        c.drawRoundRect(new RectF(tempBarRect.left, tempBarRect.top, Math.max(tempBarRect.left + 8f, targetX), tempBarRect.bottom), 4f, 4f, pFill);
        if (dec.currentTempC != null) {
            double curRatio = Math.max(0.0, Math.min(1.0, (dec.currentTempC - 10.0) / 18.0));
            float curX = tempBarRect.left + (float) (tempBarRect.width() * curRatio);
            pFill.setColor(COL_TEXT);
            c.drawRoundRect(new RectF(curX - 2.5f, tempBarRect.top - 4f, curX + 2.5f, tempBarRect.bottom + 4f), 2.5f, 2.5f, pFill);
        }

        // 152 px primary current temperature (24+ px clear below progress bar; readable across 2-3 m!)
        pText.setTextAlign(Paint.Align.CENTER);
        pText.setFakeBoldText(false);
        pText.setTextSize(152f);
        pText.setColor(COL_TEXT);
        String curStr = dec.currentTempC != null ? String.format(Locale.US, "%.1f°", dec.currentTempC) : "--.-°";
        c.drawText(curStr, 360f, 296f, pText);

        // 34 px human-readable status + humidity (or bold fault banner)
        pText.setFakeBoldText(fault || heating);
        pText.setTextSize(fault ? 30f : 34f);
        pText.setColor(fault ? COL_FAULT : (heating ? COL_AMBER : COL_MUTED));
        String statusLine;
        if (fault) {
            statusLine = humanFaultOrState();
        } else {
            String rh = Double.isNaN(snap.humidityPct) ? "" : String.format(Locale.US, " · %.0f%% RH", snap.humidityPct);
            String manualTag = "manual".equals(snap.preset) ? " · Manual" : "";
            statusLine = humanFaultOrState() + rh + manualTag;
        }
        c.drawText(fitText(statusLine, 636f, pText), 360f, 342f, pText);

        // Setpoint control row: 128x108 px [-]   68 px Target   128x108 px [+]
        boolean minusDown = "climate_minus".equals(downTarget);
        boolean plusDown = "climate_plus".equals(downTarget);
        drawCard(c, btnMinus, 26f, minusDown ? COL_AMBER : COL_SURFACE,
                minusDown ? COL_AMBER : COL_BORDER, 2f);
        drawCard(c, btnPlus, 26f, plusDown ? COL_AMBER : COL_SURFACE,
                plusDown ? COL_AMBER : COL_BORDER, 2f);

        pText.setFakeBoldText(false);
        pText.setTextSize(64f);
        pText.setColor(minusDown ? COL_BG : COL_TEXT);
        c.drawText("−", btnMinus.centerX(), btnMinus.centerY() + 21f, pText);
        pText.setColor(plusDown ? COL_BG : COL_TEXT);
        c.drawText("+", btnPlus.centerX(), btnPlus.centerY() + 21f, pText);

        // 68 px target temperature + explicit preset/manual sub-label
        pText.setFakeBoldText(true);
        pText.setTextSize(68f);
        pText.setColor(COL_AMBER);
        c.drawText(String.format(Locale.US, "%.1f°", dec.activeTargetC), 360f, 422f, pText);

        pText.setFakeBoldText(false);
        pText.setTextSize(21f);
        pText.setColor(COL_MUTED);
        String tgtSub = "TARGET · " + snap.preset.toUpperCase(Locale.US);
        if (dec.openWindowPaused) tgtSub = "OPEN WINDOW PAUSED";
        else if (dec.earlyStartActive) tgtSub = "EARLY START ACTIVE";
        c.drawText(tgtSub, 360f, 454f, pText);

        // Secondary row: 4 x 156x96 px preset buttons
        for (int i = 0; i < 4; i++) {
            boolean active = presetNames[i].equals(snap.preset);
            boolean pressed = ("preset_" + i).equals(downTarget);
            drawCard(c, presetRects[i], 22f,
                    pressed ? COL_AMBER : (active ? COL_SELECTED : COL_SURFACE),
                    active ? COL_AMBER : COL_BORDER, active ? 2.5f : 1.5f);
            pText.setFakeBoldText(active || pressed);
            pText.setTextSize(26f);
            pText.setColor(pressed ? COL_BG : (active ? COL_AMBER : COL_MUTED));
            c.drawText(presetLabels[i], presetRects[i].centerX(), presetRects[i].centerY() + 9f, pText);
        }
    }

    // ---- Tab 1: Lights (Separated 100x156 Power + 16px dead gap + 212x156 drag-only dimmer) ----

    private void drawLightsTab(Canvas c) {
        if (!snap.huePaired) {
            drawCard(c, mainCard, 28f, COL_CARD, COL_BORDER, 1.5f);
            pText.setTextAlign(Paint.Align.CENTER);
            pText.setFakeBoldText(true);
            pText.setTextSize(34f);
            pText.setColor(COL_TEXT);
            c.drawText("Local Philips Hue Bridge v2", 360f, 192f, pText);
            pText.setFakeBoldText(false);
            pText.setTextSize(22f);
            pText.setColor(COL_MUTED);
            List<SharedNsdCoordinator.HueBridgeInfo> bridges = snap.discoveredHueBridges;
            String ipMsg;
            if (bridges.isEmpty()) {
                ipMsg = snap.discoveredHueIp.isEmpty()
                        ? "Searching LAN (_hue._tcp.) — or set IP at :8021"
                        : "Discovered Bridge: " + snap.discoveredHueIp;
            } else if (bridges.size() == 1) {
                ipMsg = "Found 1 Bridge: " + bridges.get(0).ip;
            } else {
                ipMsg = "Found " + bridges.size() + " Bridges — Auto tries all, or pick one:";
            }
            c.drawText(fitText(ipMsg, 636f, pText), 360f, 228f, pText);
            pText.setColor(COL_AMBER);
            c.drawText(fitText(snap.huePairStatus, 636f, pText), 360f, 258f, pText);

            // Multi-bridge selector chips (Auto + up to 2 discovered IPs)
            if (!bridges.isEmpty()) {
                int chipCount = Math.min(2, bridges.size()) + 1;
                for (int i = 0; i < chipCount; i++) {
                    String chipIp = (i == 0) ? "" : bridges.get(i - 1).ip;
                    String chipLabel = (i == 0) ? ("Auto (" + bridges.size() + ")") : chipIp;
                    boolean sel = chipIp.equals(selectedHueBridgeIp);
                    boolean chipDown = ("hue_bridge_" + i).equals(downTarget);
                    drawCard(c, hueBridgeChips[i], 18f,
                            chipDown ? COL_AMBER : (sel ? COL_SELECTED : COL_SURFACE),
                            sel ? COL_AMBER : COL_BORDER, sel ? 2f : 1.5f);
                    pText.setFakeBoldText(sel || chipDown);
                    pText.setTextSize(21f);
                    pText.setColor(chipDown ? COL_BG : (sel ? COL_AMBER : COL_TEXT));
                    c.drawText(fitText(chipLabel, 186f, pText),
                            hueBridgeChips[i].centerX(), hueBridgeChips[i].centerY() + 7f, pText);
                }
            }

            boolean pressed = "hue_pair".equals(downTarget);
            drawCard(c, huePairBtn, 26f, pressed ? COL_AMBER : COL_SELECTED, COL_AMBER, 2.5f);
            pText.setFakeBoldText(true);
            pText.setTextSize(27f);
            pText.setColor(pressed ? COL_BG : COL_AMBER);
            String btnText = selectedHueBridgeIp.isEmpty()
                    ? "Press Bridge Button → Auto-Pair"
                    : ("Press Button → Pair " + selectedHueBridgeIp);
            c.drawText(fitText(btnText, 476f, pText), huePairBtn.centerX(), huePairBtn.centerY() + 9f, pText);
            return;
        }

        List<HueBridgeClient.LightState> lights = snap.hueLights;
        int pageCount = Math.max(1, (lights.size() + 3) / 4);
        if (lightPage >= pageCount) lightPage = 0;
        int offset = lightPage * 4;

        for (int i = 0; i < 4; i++) {
            if (offset + i >= lights.size()) continue;
            HueBridgeClient.LightState l = lights.get(offset + i);
            boolean isDragging = l.id.equals(draggingLightId) && lightDragActivated;
            float bri = isDragging ? draggingLightPct : l.brightness;
            boolean on = isDragging || l.on;

            // Left 100x156 dedicated Power button
            RectF pwr = lightPowerRects[i];
            boolean pwrPressed = ("light_pwr_" + i).equals(downTarget);
            drawCard(c, pwr, 22f,
                    pwrPressed ? COL_AMBER : (on ? COL_SELECTED : COL_SURFACE),
                    on ? COL_AMBER : COL_BORDER, on ? 2.5f : 1.5f);
            drawBulbIcon(c, pwr.centerX(), pwr.top + 62f, 22f,
                    pwrPressed ? COL_BG : (on ? COL_AMBER : COL_MUTED));
            pText.setTextAlign(Paint.Align.CENTER);
            pText.setFakeBoldText(true);
            pText.setTextSize(22f);
            pText.setColor(pwrPressed ? COL_BG : (on ? COL_AMBER : COL_MUTED));
            c.drawText(on ? "ON" : "OFF", pwr.centerX(), pwr.bottom - 26f, pText);

            // Right 212x156 dedicated drag-only Dimmer surface (16px dead gap to the left!)
            RectF dim = lightDimRects[i];
            drawCard(c, dim, 22f, COL_CARD, isDragging ? COL_AMBER : COL_BORDER, isDragging ? 2.5f : 1.5f);
            pText.setTextAlign(Paint.Align.LEFT);
            pText.setFakeBoldText(true);
            pText.setTextSize(26f);
            pText.setColor(COL_TEXT);
            c.drawText(fitText(l.name, 184f, pText), dim.left + 14f, dim.top + 44f, pText);

            pText.setFakeBoldText(false);
            pText.setTextSize(24f);
            pText.setColor(on ? COL_AMBER : COL_MUTED);
            c.drawText(on ? (Math.round(bri) + "% · Drag") : "Off · Drag", dim.left + 14f, dim.top + 82f, pText);

            // Dimmer bar inside dimmer card
            RectF barBg = new RectF(dim.left + 14f, dim.bottom - 38f, dim.right - 14f, dim.bottom - 18f);
            pFill.setColor(COL_SURFACE);
            c.drawRoundRect(barBg, 10f, 10f, pFill);
            if (on) {
                float fillW = Math.max(14f, barBg.width() * (Math.max(1f, Math.min(100f, bri)) / 100f));
                pFill.setColor(COL_AMBER);
                c.drawRoundRect(new RectF(barBg.left, barBg.top, barBg.left + fillW, barBg.bottom), 10f, 10f, pFill);
            }
        }

        // Secondary row: up to 4 favorite scenes (or 3 scenes + Page switcher if >4 lights)
        List<HueBridgeClient.SceneState> scenes = snap.hueScenes;
        int sceneSlots = pageCount > 1 ? 3 : 4;
        for (int i = 0; i < sceneSlots; i++) {
            if (i >= scenes.size()) continue;
            HueBridgeClient.SceneState s = scenes.get(i);
            boolean pressed = ("scene_" + i).equals(downTarget);
            drawCard(c, sceneRects[i], 22f, pressed ? COL_AMBER : COL_SURFACE, COL_BORDER, 1.5f);
            pText.setTextAlign(Paint.Align.CENTER);
            pText.setFakeBoldText(true);
            pText.setTextSize(24f);
            pText.setColor(pressed ? COL_BG : COL_TEXT);
            c.drawText(fitText(s.name, 138f, pText), sceneRects[i].centerX(), sceneRects[i].centerY() + 8f, pText);
        }
        if (pageCount > 1) {
            boolean pressed = "hue_page".equals(downTarget);
            drawCard(c, sceneRects[3], 22f, pressed ? COL_AMBER : COL_SELECTED, COL_AMBER, 2f);
            pText.setTextAlign(Paint.Align.CENTER);
            pText.setFakeBoldText(true);
            pText.setTextSize(24f);
            pText.setColor(pressed ? COL_BG : COL_AMBER);
            c.drawText("Page " + (lightPage + 1) + "/" + pageCount, sceneRects[3].centerX(), sceneRects[3].centerY() + 8f, pText);
        }
    }

    // ---- Tab 2: Music (Google Cast v2 / YouTube Music) ----

    private void drawMusicTab(Canvas c) {
        CastClient.MediaSnapshot ms = snap.mediaSnap;
        drawCard(c, mainCard, 28f, COL_CARD, ms.connected ? COL_AMBER_DIM : COL_BORDER, 1.5f);

        // Track title (46 px) + Artist/App (28 px)
        pText.setTextAlign(Paint.Align.LEFT);
        pText.setFakeBoldText(true);
        pText.setTextSize(42f);
        pText.setColor(COL_TEXT);
        String title = (ms.title != null && !ms.title.isEmpty()) ? ms.title
                : (ms.connected ? (ms.appName.isEmpty() ? "Ready to Cast" : ms.appName) : "Speaker Offline");
        c.drawText(fitText(title, 540f, pText), 48f, 192f, pText);

        pText.setFakeBoldText(false);
        pText.setTextSize(25f);
        pText.setColor(!snap.musicActionStatus.isEmpty() ? COL_AMBER : COL_MUTED);
        String sub;
        if (!snap.musicActionStatus.isEmpty()) {
            sub = snap.musicActionStatus;
        } else if (!ms.artist.isEmpty()) {
            sub = ms.artist + (ms.appName.isEmpty() ? "" : " · " + ms.appName);
        } else {
            sub = ms.connected ? "Idle · Tap Play to start music" : "Select a Google Home speaker above";
        }
        c.drawText(fitText(sub, 624f, pText), 48f, 230f, pText);

        // Transport row: Prev (132x100), Play/Pause (224x100), Next (132x100), Stop (96x100)
        boolean canCtrl = ms.connected;
        boolean canPlay = ms.connected || !snap.castSpeakers.isEmpty();
        drawTransportBtn(c, btnCastPrev, "cast_prev", canCtrl, false);
        drawPrevIcon(c, btnCastPrev.centerX(), btnCastPrev.centerY(), 20f,
                canCtrl ? COL_TEXT : COL_BORDER);

        boolean playing = "PLAYING".equals(ms.playerState);
        drawTransportBtn(c, btnCastPlay, "cast_play", canPlay, true);
        int playFg = "cast_play".equals(downTarget) ? COL_BG : (canPlay ? COL_AMBER : COL_MUTED);
        if (playing) drawPauseIcon(c, btnCastPlay.centerX(), btnCastPlay.centerY(), 22f, playFg);
        else drawPlayIcon(c, btnCastPlay.centerX(), btnCastPlay.centerY(), 22f, playFg);

        drawTransportBtn(c, btnCastNext, "cast_next", canCtrl, false);
        drawNextIcon(c, btnCastNext.centerX(), btnCastNext.centerY(), 20f,
                canCtrl ? COL_TEXT : COL_BORDER);

        drawTransportBtn(c, btnCastStop, "cast_stop", canCtrl, false);
        drawStopIcon(c, btnCastStop.centerX(), btnCastStop.centerY(), 16f,
                canCtrl ? COL_MUTED : COL_BORDER);

        // Volume slider (492x92) with SEPARATE high-contrast numeric readout outside fill!
        float vol = draggingVolume ? pendingVolume : ms.volumeLevel;
        int volPct = Math.round(Math.max(0f, Math.min(1f, vol)) * 100f);
        drawCard(c, castVolBar, 22f, COL_SURFACE, draggingVolume ? COL_AMBER : COL_BORDER, 1.5f);
        RectF track = new RectF(castVolBar.left + 20f, castVolBar.bottom - 30f, castVolBar.right - 20f, castVolBar.bottom - 14f);
        pFill.setColor(COL_BG);
        c.drawRoundRect(track, 8f, 8f, pFill);
        float fillW = Math.max(12f, track.width() * Math.max(0f, Math.min(1f, vol)));
        pFill.setColor(ms.muted ? COL_MUTED : COL_AMBER);
        c.drawRoundRect(new RectF(track.left, track.top, track.left + fillW, track.bottom), 8f, 8f, pFill);

        pText.setTextAlign(Paint.Align.LEFT);
        pText.setFakeBoldText(true);
        pText.setTextSize(24f);
        pText.setColor(COL_MUTED);
        c.drawText("Volume", castVolBar.left + 20f, castVolBar.top + 38f, pText);
        pText.setTextAlign(Paint.Align.RIGHT);
        pText.setColor(COL_TEXT); // High-contrast >16:1 readout always above the fill!
        c.drawText(ms.muted ? "MUTED" : (volPct + "%"), castVolBar.right - 20f, castVolBar.top + 38f, pText);

        boolean mutePressed = "cast_mute".equals(downTarget);
        drawCard(c, btnCastMute, 22f,
                mutePressed ? COL_AMBER : (ms.muted ? COL_FAULT_BG : COL_SURFACE),
                ms.muted ? COL_FAULT : COL_BORDER, 1.5f);
        pText.setTextAlign(Paint.Align.CENTER);
        pText.setFakeBoldText(true);
        pText.setTextSize(24f);
        pText.setColor(mutePressed ? COL_BG : (ms.muted ? COL_FAULT : COL_TEXT));
        c.drawText(ms.muted ? "Unmute" : "Mute", btnCastMute.centerX(), btnCastMute.centerY() + 8f, pText);

        // 3 x 212x96 YouTube Music preset pills (via HA/MQTT)
        String[] presets = parsePresets(snap.castPresets);
        for (int i = 0; i < 3; i++) {
            String label = i < presets.length ? presets[i] : "";
            boolean pressed = ("cast_preset_" + i).equals(downTarget);
            drawCard(c, castPresetRects[i], 22f, pressed ? COL_AMBER : COL_SURFACE, COL_BORDER, 1.5f);
            pText.setTextAlign(Paint.Align.CENTER);
            pText.setFakeBoldText(true);
            pText.setTextSize(24f);
            pText.setColor(pressed ? COL_BG : (label.isEmpty() ? COL_BORDER : COL_TEXT));
            c.drawText(fitText(label.isEmpty() ? "—" : label, 188f, pText),
                    castPresetRects[i].centerX(), castPresetRects[i].centerY() + 8f, pText);
        }
    }

    private void drawTransportBtn(Canvas c, RectF r, String id, boolean enabled, boolean accent) {
        boolean pressed = id.equals(downTarget) && enabled;
        int bg = pressed ? COL_AMBER : (accent && enabled ? COL_SELECTED : COL_SURFACE);
        int border = accent && enabled ? COL_AMBER : COL_BORDER;
        drawCard(c, r, 24f, bg, border, accent && enabled ? 2.5f : 1.5f);
    }

    // ---- Tab 3: Sensors (4 x 672x104 rows, 2-tap BLE bind confirmation) ----

    private void drawSensorsTab(Canvas c) {
        ThermostatEngine.Decision dec = snap.decision;
        String curT = dec.currentTempC != null ? String.format(Locale.US, "%.1f °C", dec.currentTempC) : "No reading";
        String rh = Double.isNaN(snap.humidityPct) ? "" : String.format(Locale.US, " · %.0f%% RH", snap.humidityPct);
        drawRow(c, listRows[0], "Active Room Sensor",
                curT + rh + " · " + humanSensorName(dec.activeSensor),
                dec.currentTempC != null ? COL_HEALTHY : COL_FAULT, false);

        String sht = Double.isNaN(snap.sht3xCompC) ? "SHT3x unavailable"
                : String.format(Locale.US, "Comp %.1f° (Raw %.1f°) · CPU %s · Lux %s",
                snap.sht3xCompC, snap.sht3xRawC,
                Double.isNaN(snap.cpuTempC) ? "--" : String.format(Locale.US, "%.0f°", snap.cpuTempC),
                Float.isNaN(snap.ambientLux) ? "--" : String.format(Locale.US, "%.0f lx", snap.ambientLux));
        drawRow(c, listRows[1], "Internal Panel Diagnostics", sht, COL_MUTED, false);

        List<BleBthomeScanner.DiscoveredSensor> ble = snap.bleSensors;
        long nowMs = SystemClock.elapsedRealtime();
        boolean hasBound = !snap.boundBleMac.isEmpty();
        // Row 2: First discovered BLE sensor (or scanning status)
        if (!ble.isEmpty()) {
            BleBthomeScanner.DiscoveredSensor s = ble.get(0);
            boolean bound = s.mac.equalsIgnoreCase(snap.boundBleMac);
            boolean confirming = s.mac.equalsIgnoreCase(pendingBindMac) && nowMs < bindConfirmUntilMonoMs;
            String title = (bound ? "BOUND · " : "") + "Shelly BLU H&T (" + s.mac + ")";
            String detail = confirming
                    ? "Tap again to confirm binding this sensor"
                    : String.format(Locale.US, "%.1f °C · %.0f%% RH · Bat %d%% · %d dBm",
                    s.temperatureC, s.humidityPct, s.batteryPct, s.rssi);
            drawRow(c, listRows[2], title, detail, confirming ? COL_AMBER : (bound ? COL_HEALTHY : COL_MUTED),
                    "ble_row_0".equals(downTarget) || bound || confirming);
        } else {
            String msg = !snap.bleLastError.isEmpty() ? snap.bleLastError
                    : (!hasBound ? "Scanning passive BTHome v2 (0xFCD2)..." : "Waiting for bound " + snap.boundBleMac);
            drawRow(c, listRows[2], "Shelly BLU H&T (BLE)", msg, COL_MUTED, false);
        }
        // Row 3: Always offer Unbind when bound; otherwise show 2nd discovered BLE sensor or MQTT info
        if (hasBound) {
            boolean confirming = "".equals(pendingBindMac) && nowMs < bindConfirmUntilMonoMs;
            drawRow(c, listRows[3], "Unbind External BLE Sensor",
                    confirming ? "Tap again to switch back to internal SHT3x" : "Currently bound: " + snap.boundBleMac,
                    confirming ? COL_FAULT : COL_MUTED, "ble_unbind".equals(downTarget) || confirming);
        } else if (ble.size() >= 2) {
            BleBthomeScanner.DiscoveredSensor s = ble.get(1);
            boolean confirming = s.mac.equalsIgnoreCase(pendingBindMac) && nowMs < bindConfirmUntilMonoMs;
            String title = "Shelly BLU H&T (" + s.mac + ")";
            String detail = confirming
                    ? "Tap again to confirm binding this sensor"
                    : String.format(Locale.US, "%.1f °C · %.0f%% RH · Bat %d%% · %d dBm",
                    s.temperatureC, s.humidityPct, s.batteryPct, s.rssi);
            drawRow(c, listRows[3], title, detail, confirming ? COL_AMBER : COL_MUTED,
                    "ble_row_1".equals(downTarget) || confirming);
        } else {
            drawRow(c, listRows[3], "External HA / MQTT Sensor", "Accepts hearthos/<id>/external/temperature", COL_MUTED, false);
        }
    }

    // ---- Tab 4: System (4 x 672x104 rows, 2-tap token rotation confirm) ----

    private void drawSystemTab(Canvas c) {
        // Row 0: Night Hours Sleep Schedule (left 444x104) + Sleep Now (right 212x104)
        String nightDetail = snap.nightHoursEnabled
                ? (snap.nightStart + "–" + snap.nightEnd + " · Screen Off (tap to cycle)")
                : "Off · 45s idle dim (tap to enable)";
        drawRow(c, sysNightCfg, "Night Sleep Hours", nightDetail,
                snap.nightHoursEnabled ? COL_AMBER : COL_MUTED, "sys_night_cfg".equals(downTarget));
        boolean sleepDown = "sys_sleep".equals(downTarget);
        drawCard(c, sysSleepNow, 22f, sleepDown ? COL_AMBER : COL_SURFACE, COL_BORDER, 1.5f);
        pText.setTextAlign(Paint.Align.CENTER);
        pText.setFakeBoldText(true);
        pText.setTextSize(24f);
        pText.setColor(sleepDown ? COL_BG : COL_TEXT);
        c.drawText("Sleep Now", sysSleepNow.centerX(), sysSleepNow.centerY() + 8f, pText);

        // Row 1: Work Schedule + Early Start / Open Window (left 444x104) + Wi-Fi (right 212x104)
        String schedDetail = String.format(Locale.US, "%s–%s %.0f°/%.0f° · Early:%s Win:%s",
                snap.workStart, snap.workEnd, snap.workTargetC, snap.fallbackTargetC,
                snap.earlyStartEnabled ? "ON" : "OFF", snap.openWindowEnabled ? "ON" : "OFF");
        drawRow(c, sysSchedCfg, "Work Schedule & Window", schedDetail,
                (snap.earlyStartEnabled || snap.openWindowEnabled) ? COL_HEALTHY : COL_MUTED,
                "sys_sched_cfg".equals(downTarget));
        boolean wifiDown = "sys_wifi".equals(downTarget);
        drawCard(c, sysWifiBtn, 22f, wifiDown ? COL_SELECTED : COL_SURFACE, COL_BORDER, 1.5f);
        pText.setTextAlign(Paint.Align.CENTER);
        pText.setFakeBoldText(true);
        pText.setTextSize(24f);
        pText.setColor(COL_TEXT);
        c.drawText("Wi-Fi", sysWifiBtn.centerX(), sysWifiBtn.top + 44f, pText);
        pText.setFakeBoldText(false);
        pText.setTextSize(18f);
        pText.setColor(COL_MUTED);
        c.drawText(fitText(snap.localIp, 192f, pText), sysWifiBtn.centerX(), sysWifiBtn.top + 78f, pText);

        drawRow(c, listRows[2], "Signed OTA Update (Ed25519)",
                snap.otaStatus, snap.otaUpdateReady ? COL_AMBER : COL_MUTED,
                "sys_ota".equals(downTarget) || snap.otaUpdateReady);

        long nowMs = SystemClock.elapsedRealtime();
        boolean revealed = nowMs < tokenRevealUntilMonoMs;
        boolean revDown = "sys_token_reveal".equals(downTarget);
        drawCard(c, sysTokenReveal, 22f, revDown ? COL_SELECTED : COL_SURFACE,
                revealed ? COL_AMBER : COL_BORDER, 1.5f);
        pText.setTextAlign(Paint.Align.LEFT);
        pText.setFakeBoldText(true);
        pText.setTextSize(26f);
        pText.setColor(COL_TEXT);
        c.drawText("LAN Bearer Token", sysTokenReveal.left + 18f, sysTokenReveal.top + 42f, pText);
        pText.setFakeBoldText(false);
        pText.setTextSize(revealed ? 19f : 22f);
        pText.setColor(revealed ? COL_AMBER : COL_MUTED);
        c.drawText(revealed ? snap.apiTokenFull : "Tap to reveal full token (60s)",
                sysTokenReveal.left + 18f, sysTokenReveal.top + 78f, pText);

        boolean rotConfirm = nowMs < rotateConfirmUntilMonoMs;
        boolean rotDown = "sys_token_rotate".equals(downTarget);
        drawCard(c, sysTokenRotate, 22f,
                rotDown ? COL_FAULT : (rotConfirm ? COL_FAULT_BG : COL_SURFACE),
                rotConfirm ? COL_FAULT : COL_BORDER, rotConfirm ? 2.5f : 1.5f);
        pText.setTextAlign(Paint.Align.CENTER);
        pText.setFakeBoldText(true);
        pText.setTextSize(24f);
        pText.setColor(rotDown ? COL_BG : (rotConfirm ? COL_FAULT : COL_TEXT));
        c.drawText(rotConfirm ? "Confirm?" : "Rotate", sysTokenRotate.centerX(), sysTokenRotate.centerY() + 8f, pText);
    }

    private void drawRow(Canvas c, RectF r, String title, String detail, int detailColor, boolean highlight) {
        drawCard(c, r, 22f, highlight ? COL_SELECTED : COL_SURFACE, highlight ? COL_AMBER : COL_BORDER, highlight ? 2f : 1.5f);
        pText.setTextAlign(Paint.Align.LEFT);
        pText.setFakeBoldText(true);
        pText.setTextSize(28f);
        pText.setColor(COL_TEXT);
        c.drawText(fitText(title, r.width() - 36f, pText), r.left + 18f, r.top + 44f, pText);
        pText.setFakeBoldText(false);
        pText.setTextSize(23f);
        pText.setColor(detailColor);
        c.drawText(fitText(detail, r.width() - 36f, pText), r.left + 18f, r.top + 82f, pText);
    }

    // ---- Permanent Bottom Navigation (5 x 124x96 px icon+label tabs) ----

    private void drawBottomNav(Canvas c) {
        for (int i = 0; i < 5; i++) {
            RectF r = tabRects[i];
            boolean active = (i == activeTab);
            boolean pressed = ("tab_" + i).equals(downTarget);
            drawCard(c, r, 22f, pressed ? COL_SELECTED : (active ? COL_SELECTED : COL_CARD),
                    active ? COL_AMBER : COL_BORDER, active ? 2f : 1f);
            if (active) {
                pFill.setColor(COL_AMBER);
                c.drawRoundRect(new RectF(r.left + 28f, r.top + 4f, r.right - 28f, r.top + 9f), 3f, 3f, pFill);
            }
            int fg = active ? COL_AMBER : COL_MUTED;
            float cx = r.centerX();
            float iy = r.top + 38f;
            if (i == 0) drawThermoIcon(c, cx, iy, 16f, fg);
            else if (i == 1) drawBulbIcon(c, cx, iy, 16f, fg);
            else if (i == 2) drawMusicIcon(c, cx, iy, 16f, fg);
            else if (i == 3) drawSensorIcon(c, cx, iy, 16f, fg);
            else drawGearIcon(c, cx, iy, 15f, fg);

            pText.setTextAlign(Paint.Align.CENTER);
            pText.setFakeBoldText(active);
            pText.setTextSize(20f);
            pText.setColor(fg);
            c.drawText(tabLabels[i], cx, r.bottom - 14f, pText);
        }
    }

    // ---- Strict Touch Handling (ACTION_DOWN -> ACTION_UP matching + drag threshold + hold repeat) ----

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        int action = ev.getActionMasked();

        if (snap.nightSleep) {
            cancelAllGestures();
            if (action == MotionEvent.ACTION_DOWN) {
                actions.onWake();
            }
            return true;
        }
        actions.onUserInteraction();

        if (action == MotionEvent.ACTION_DOWN) {
            cancelAllGestures();
            activePointerId = ev.getPointerId(0);
            float x = ev.getX(0) * (720f / Math.max(1, getWidth()));
            float y = ev.getY(0) * (720f / Math.max(1, getHeight()));
            downX = x;
            downY = y;
            downTarget = hitTest(x, y);

            if ("climate_minus".equals(downTarget)) {
                holdDeltaC = -0.5;
                postDelayed(holdRepeatTask, HOLD_INITIAL_DELAY_MS);
            } else if ("climate_plus".equals(downTarget)) {
                holdDeltaC = +0.5;
                postDelayed(holdRepeatTask, HOLD_INITIAL_DELAY_MS);
            } else if (downTarget != null && downTarget.startsWith("light_dim_")) {
                int slot = Integer.parseInt(downTarget.substring("light_dim_".length()));
                int idx = lightPage * 4 + slot;
                if (idx < snap.hueLights.size()) {
                    HueBridgeClient.LightState l = snap.hueLights.get(idx);
                    draggingLightId = l.id;
                    draggingLightPct = l.brightness;
                    draggingLightRect = lightDimRects[slot];
                }
            } else if ("cast_vol".equals(downTarget) && snap.mediaSnap.connected) {
                draggingVolume = true;
                pendingVolume = snap.mediaSnap.volumeLevel;
            }
            invalidate();
            return true;
        }

        if (action == MotionEvent.ACTION_CANCEL) {
            cancelAllGestures();
            invalidate();
            return true;
        }

        // Ignore secondary pointers so multitouch cannot hijack an active drag or hold
        int pIdx = activePointerId == MotionEvent.INVALID_POINTER_ID ? -1 : ev.findPointerIndex(activePointerId);
        if (pIdx < 0) return true;
        float x = ev.getX(pIdx) * (720f / Math.max(1, getWidth()));
        float y = ev.getY(pIdx) * (720f / Math.max(1, getHeight()));

        if (action == MotionEvent.ACTION_POINTER_UP) {
            int upId = ev.getPointerId(ev.getActionIndex());
            if (upId != activePointerId) return true;
            action = MotionEvent.ACTION_UP; // Active pointer lifted while secondary finger remained
        }

        if (action == MotionEvent.ACTION_MOVE) {
            if (holdDeltaC != 0.0 && !isInsideTarget(downTarget, x, y)) {
                cancelHoldRepeat();
            }
            if (draggingLightId != null && draggingLightRect != null) {
                if (!lightDragActivated && Math.abs(x - downX) >= DRAG_THRESHOLD_PX) {
                    lightDragActivated = true;
                }
                if (lightDragActivated) {
                    float pct = Math.max(1f, Math.min(100f,
                            ((x - (draggingLightRect.left + 14f)) / Math.max(1f, draggingLightRect.width() - 28f)) * 100f));
                    draggingLightPct = pct;
                    long now = SystemClock.elapsedRealtime();
                    if (now - lastDragDispatchMs >= 150L) {
                        lastDragDispatchMs = now;
                        actions.onDimHueLight(draggingLightId, pct);
                    }
                    invalidate();
                }
            } else if (draggingVolume) {
                if (!volumeDragActivated && Math.abs(x - downX) >= DRAG_THRESHOLD_PX) {
                    volumeDragActivated = true;
                }
                if (volumeDragActivated) {
                    float v = Math.max(0f, Math.min(1f,
                            (x - (castVolBar.left + 20f)) / Math.max(1f, castVolBar.width() - 40f)));
                    pendingVolume = v;
                    long now = SystemClock.elapsedRealtime();
                    if (now - lastDragDispatchMs >= 150L) {
                        lastDragDispatchMs = now;
                        actions.onCastVolume(v);
                    }
                    invalidate();
                }
            }
            return true;
        }

        if (action == MotionEvent.ACTION_UP) {
            boolean wasHold = holdFired;
            String finishedLight = lightDragActivated ? draggingLightId : null;
            float finishedPct = draggingLightPct;
            boolean finishedVol = draggingVolume && volumeDragActivated;
            float finishedVolVal = pendingVolume;
            String startTarget = downTarget;
            cancelAllGestures();

            if (finishedLight != null) {
                actions.onDimHueLight(finishedLight, finishedPct);
            } else if (finishedVol) {
                actions.onCastVolume(finishedVolVal);
            } else if (startTarget != null && !wasHold && startTarget.equals(hitTest(x, y))) {
                dispatchClick(startTarget);
            }
            invalidate();
            return true;
        }
        return super.onTouchEvent(ev);
    }

    private void cancelAllGestures() {
        cancelHoldRepeat();
        activePointerId = MotionEvent.INVALID_POINTER_ID;
        downTarget = null;
        draggingLightId = null;
        lightDragActivated = false;
        draggingLightRect = null;
        draggingVolume = false;
        volumeDragActivated = false;
    }

    private void cancelHoldRepeat() {
        removeCallbacks(holdRepeatTask);
        holdFired = false;
        holdDeltaC = 0.0;
    }

    private String hitTest(float x, float y) {
        // Bottom nav
        for (int i = 0; i < 5; i++) {
            if (tabRects[i].contains(x, y)) return "tab_" + i;
        }
        // Persistent room lights button
        if (hdrRoomLights.contains(x, y)) return "hdr_lights";

        if (activeTab == 0) {
            if (hdrRoomMode.contains(x, y)) return "hdr_mode";
            CastClient.MediaSnapshot ms = snap.mediaSnap;
            boolean castActive = ms.connected && ("PLAYING".equals(ms.playerState) || "PAUSED".equals(ms.playerState));
            if (castActive) {
                if (hdrQuick1.contains(x, y)) return "hdr_cast_pp";
                if (hdrQuick2.contains(x, y)) return "hdr_cast_next";
            } else if (hdrQuick1.contains(x, y)) {
                return "hdr_sleep";
            }
            if (btnMinus.contains(x, y)) return "climate_minus";
            if (btnPlus.contains(x, y)) return "climate_plus";
            for (int i = 0; i < 4; i++) {
                if (presetRects[i].contains(x, y)) return "preset_" + i;
            }
        } else if (activeTab == 1) {
            if (hdrHueGroup.contains(x, y)) return "hdr_hue_group";
            if (hdrHueTemp.contains(x, y)) return "hdr_hue_temp";
            if (!snap.huePaired) {
                int chipCount = snap.discoveredHueBridges.isEmpty()
                        ? 0 : (Math.min(2, snap.discoveredHueBridges.size()) + 1);
                for (int i = 0; i < chipCount; i++) {
                    if (hueBridgeChips[i].contains(x, y)) return "hue_bridge_" + i;
                }
                if (huePairBtn.contains(x, y)) return "hue_pair";
                return null;
            }
            for (int i = 0; i < 4; i++) {
                if (lightPowerRects[i].contains(x, y)) return "light_pwr_" + i;
                if (lightDimRects[i].contains(x, y)) return "light_dim_" + i;
            }
            int pageCount = Math.max(1, (snap.hueLights.size() + 3) / 4);
            int sceneSlots = pageCount > 1 ? 3 : 4;
            for (int i = 0; i < sceneSlots; i++) {
                if (sceneRects[i].contains(x, y)) return "scene_" + i;
            }
            if (pageCount > 1 && sceneRects[3].contains(x, y)) return "hue_page";
        } else if (activeTab == 2) {
            if (hdrCastSpeaker.contains(x, y)) return "hdr_cast_spk";
            if (btnCastPrev.contains(x, y)) return "cast_prev";
            if (btnCastPlay.contains(x, y)) return "cast_play";
            if (btnCastNext.contains(x, y)) return "cast_next";
            if (btnCastStop.contains(x, y)) return "cast_stop";
            if (castVolBar.contains(x, y)) return "cast_vol";
            if (btnCastMute.contains(x, y)) return "cast_mute";
            for (int i = 0; i < 3; i++) {
                if (castPresetRects[i].contains(x, y)) return "cast_preset_" + i;
            }
        } else if (activeTab == 3) {
            if (listRows[2].contains(x, y) && !snap.bleSensors.isEmpty()) return "ble_row_0";
            if (listRows[3].contains(x, y)) {
                if (!snap.boundBleMac.isEmpty()) return "ble_unbind";
                if (snap.bleSensors.size() >= 2) return "ble_row_1";
            }
        } else if (activeTab == 4) {
            if (sysNightCfg.contains(x, y)) return "sys_night_cfg";
            if (sysSleepNow.contains(x, y)) return "sys_sleep";
            if (sysSchedCfg.contains(x, y)) return "sys_sched_cfg";
            if (sysWifiBtn.contains(x, y)) return "sys_wifi";
            if (listRows[2].contains(x, y)) return "sys_ota";
            if (sysTokenReveal.contains(x, y)) return "sys_token_reveal";
            if (sysTokenRotate.contains(x, y)) return "sys_token_rotate";
        }
        return null;
    }

    private boolean isInsideTarget(String target, float x, float y) {
        return target != null && target.equals(hitTest(x, y));
    }

    private void dispatchClick(String id) {
        if (id.startsWith("tab_")) {
            activeTab = Integer.parseInt(id.substring(4));
            return;
        }
        if ("hdr_lights".equals(id)) {
            if (snap.huePaired) actions.onQuickToggleRoomLights();
            else activeTab = 1;
        } else if ("hdr_mode".equals(id)) {
            actions.onCycleMode();
        } else if ("hdr_sleep".equals(id) || "sys_sleep".equals(id)) {
            actions.onToggleSleep();
        } else if ("hdr_cast_pp".equals(id) || "cast_play".equals(id)) {
            actions.onCastPlayPause();
        } else if ("hdr_cast_next".equals(id) || "cast_next".equals(id)) {
            actions.onCastNext();
        } else if ("climate_minus".equals(id)) {
            actions.onDeltaTarget(-0.5);
        } else if ("climate_plus".equals(id)) {
            actions.onDeltaTarget(+0.5);
        } else if (id.startsWith("preset_")) {
            int idx = Integer.parseInt(id.substring(7));
            actions.onSelectPreset(presetNames[idx]);
        } else if ("hue_pair".equals(id)) {
            actions.onPairDiscoveredHue(selectedHueBridgeIp);
        } else if (id.startsWith("hue_bridge_")) {
            int idx = Integer.parseInt(id.substring(11));
            if (idx == 0) {
                selectedHueBridgeIp = "";
            } else if (idx - 1 < snap.discoveredHueBridges.size()) {
                selectedHueBridgeIp = snap.discoveredHueBridges.get(idx - 1).ip;
            }
        } else if ("hdr_hue_group".equals(id)) {
            if (snap.hueGroups.size() > 1) {
                // Switch selected room cleanly WITHOUT accidentally toggling another room's lights!
                hueGroupIdx = (hueGroupIdx + 1) % snap.hueGroups.size();
            } else if (snap.hueGroups.size() == 1) {
                HueBridgeClient.GroupState g = snap.hueGroups.get(0);
                actions.onToggleHueGroup(g.groupId, !g.on);
            }
        } else if ("hdr_hue_temp".equals(id)) {
            colorTempIdx = (colorTempIdx + 1) % colorTempMireks.length;
            HueBridgeClient.GroupState pg = resolvePrimaryGroup();
            // Bedroom safety: only change color temp if lights are currently ON (never blast OFF room!)
            if (pg != null && pg.on) {
                actions.onSetHueColorTemp(colorTempMireks[colorTempIdx]);
            }
        } else if (id.startsWith("light_pwr_")) {
            int slot = Integer.parseInt(id.substring(10));
            int idx = lightPage * 4 + slot;
            if (idx < snap.hueLights.size()) {
                HueBridgeClient.LightState l = snap.hueLights.get(idx);
                actions.onToggleHueLight(l.id, !l.on);
            }
        } else if (id.startsWith("scene_")) {
            int idx = Integer.parseInt(id.substring(6));
            if (idx < snap.hueScenes.size()) actions.onRecallHueScene(snap.hueScenes.get(idx).id);
        } else if ("hue_page".equals(id)) {
            int pageCount = Math.max(1, (snap.hueLights.size() + 3) / 4);
            lightPage = (lightPage + 1) % pageCount;
        } else if ("hdr_cast_spk".equals(id)) {
            List<CastClient.SpeakerInfo> spks = snap.castSpeakers;
            if (!spks.isEmpty()) {
                int cur = -1;
                for (int i = 0; i < spks.size(); i++) {
                    if (spks.get(i).host.equals(snap.mediaSnap.host) && spks.get(i).port == snap.mediaSnap.port) {
                        cur = i;
                        break;
                    }
                }
                actions.onSelectCastSpeaker(spks.get((cur + 1) % spks.size()));
            }
        } else if ("cast_prev".equals(id)) {
            actions.onCastPrev();
        } else if ("cast_stop".equals(id)) {
            actions.onCastStop();
        } else if ("cast_mute".equals(id)) {
            actions.onCastToggleMute();
        } else if (id.startsWith("cast_preset_")) {
            int idx = Integer.parseInt(id.substring(12));
            String[] presets = parsePresets(snap.castPresets);
            if (idx < presets.length && !presets[idx].isEmpty()) actions.onCastPreset(presets[idx]);
        } else if (id.startsWith("ble_row_")) {
            int idx = Integer.parseInt(id.substring(8));
            if (idx < snap.bleSensors.size()) {
                String mac = snap.bleSensors.get(idx).mac;
                long now = SystemClock.elapsedRealtime();
                if (mac.equalsIgnoreCase(pendingBindMac) && now < bindConfirmUntilMonoMs) {
                    pendingBindMac = null;
                    bindConfirmUntilMonoMs = 0L;
                    actions.onBindBleSensor(mac);
                } else {
                    pendingBindMac = mac;
                    bindConfirmUntilMonoMs = now + CONFIRM_WINDOW_MS;
                }
            }
        } else if ("ble_unbind".equals(id)) {
            long now = SystemClock.elapsedRealtime();
            if ("".equals(pendingBindMac) && now < bindConfirmUntilMonoMs) {
                pendingBindMac = null;
                bindConfirmUntilMonoMs = 0L;
                actions.onBindBleSensor("");
            } else {
                pendingBindMac = "";
                bindConfirmUntilMonoMs = now + CONFIRM_WINDOW_MS;
            }
        } else if ("sys_night_cfg".equals(id)) {
            actions.onCycleNightHours();
        } else if ("sys_sched_cfg".equals(id)) {
            actions.onCycleScheduleFeatures();
        } else if ("sys_wifi".equals(id)) {
            actions.onOpenWifiSettings();
        } else if ("sys_ota".equals(id)) {
            actions.onOtaButtonTap();
        } else if ("sys_token_reveal".equals(id)) {
            tokenRevealUntilMonoMs = SystemClock.elapsedRealtime() + 60_000L;
        } else if ("sys_token_rotate".equals(id)) {
            long now = SystemClock.elapsedRealtime();
            if (now < rotateConfirmUntilMonoMs) {
                rotateConfirmUntilMonoMs = 0L;
                tokenRevealUntilMonoMs = now + 60_000L;
                actions.onRotateApiToken();
            } else {
                rotateConfirmUntilMonoMs = now + CONFIRM_WINDOW_MS;
            }
        }
    }

    // ---- Helpers & Crisp Vector Icons (Zero external font/glyph dependencies) ----

    private boolean hasVisibleFault() {
        String st = snap.decision.state;
        return snap.configCorrupt || snap.actuatorFault || snap.decision.overtempLatched
                || "sensor_fault".equals(st) || "failsafe".equals(st) || "max_runtime_pause".equals(st);
    }

    private String humanFaultOrState() {
        if (snap.configCorrupt) return "CONFIG FAULT · HEATING OFF";
        if (snap.actuatorFault) return "RELAY FAULT · CHECK ACTUATOR";
        if (snap.decision.overtempLatched) return "OVERHEAT CUTOFF · LOCKED OFF";
        String s = snap.decision.state;
        if ("heating".equals(s)) return "Heating";
        if ("cooling".equals(s)) return "Cooling";
        if ("idle".equals(s)) return "Idle";
        if ("off".equals(s)) return "Off";
        if ("frost_protect".equals(s)) return "Frost Protection";
        if ("max_runtime_pause".equals(s)) return "4h Safety Cooldown";
        if ("failsafe".equals(s)) return "Sensor Lost · 25% Failsafe";
        if ("sensor_fault".equals(s)) return "Sensor Fault · Heating Off";
        if ("initializing".equals(s)) return "Reading Sensors...";
        return s;
    }

    private static String humanSensorName(String src) {
        if (ThermostatEngine.SRC_BLE.equals(src)) return "Shelly BLU H&T";
        if (ThermostatEngine.SRC_SHT3X.equals(src)) return "Internal SHT3x";
        if (ThermostatEngine.SRC_MQTT.equals(src)) return "Home Assistant MQTT";
        if (ThermostatEngine.SRC_HTTP.equals(src)) return "External HTTP";
        return "None";
    }

    private HueBridgeClient.GroupState resolvePrimaryGroup() {
        List<HueBridgeClient.GroupState> groups = snap.hueGroups;
        if (groups.isEmpty()) return null;
        if (snap.huePrimaryGroupId != null && !snap.huePrimaryGroupId.isEmpty()) {
            for (HueBridgeClient.GroupState g : groups) {
                if (snap.huePrimaryGroupId.equals(g.groupId)) return g;
            }
        }
        return groups.get(0);
    }

    private static String[] parsePresets(String csv) {
        if (csv == null || csv.trim().isEmpty()) return new String[0];
        String[] raw = csv.split(",");
        String[] out = new String[Math.min(3, raw.length)];
        for (int i = 0; i < out.length; i++) out[i] = raw[i].trim();
        return out;
    }

    private void drawCard(Canvas c, RectF r, float rad, int fillCol, int borderCol, float borderW) {
        pFill.setStyle(Paint.Style.FILL);
        pFill.setColor(fillCol);
        c.drawRoundRect(r, rad, rad, pFill);
        if (borderW > 0f) {
            pStroke.setStyle(Paint.Style.STROKE);
            pStroke.setStrokeWidth(borderW);
            pStroke.setColor(borderCol);
            c.drawRoundRect(r, rad, rad, pStroke);
        }
    }

    private static String fitText(String s, float maxW, Paint p) {
        if (s == null) return "";
        if (p.measureText(s) <= maxW) return s;
        int lo = 0, hi = s.length();
        while (lo < hi) {
            int mid = (lo + hi + 1) / 2;
            if (p.measureText(s.substring(0, mid) + "…") <= maxW) lo = mid;
            else hi = mid - 1;
        }
        return lo <= 0 ? "…" : (s.substring(0, lo) + "…");
    }

    private void drawThermoIcon(Canvas c, float cx, float cy, float r, int col) {
        pStroke.setStyle(Paint.Style.STROKE);
        pStroke.setStrokeWidth(3f);
        pStroke.setColor(col);
        pFill.setStyle(Paint.Style.FILL);
        pFill.setColor(col);
        c.drawRoundRect(new RectF(cx - 4f, cy - r, cx + 4f, cy + r * 0.35f), 4f, 4f, pStroke);
        c.drawCircle(cx, cy + r * 0.55f, 6.5f, pFill);
    }

    private void drawBulbIcon(Canvas c, float cx, float cy, float r, int col) {
        pStroke.setStyle(Paint.Style.STROKE);
        pStroke.setStrokeWidth(3f);
        pStroke.setColor(col);
        c.drawCircle(cx, cy - r * 0.15f, r * 0.58f, pStroke);
        c.drawLine(cx - 5f, cy + r * 0.65f, cx + 5f, cy + r * 0.65f, pStroke);
        c.drawLine(cx - 3.5f, cy + r * 0.92f, cx + 3.5f, cy + r * 0.92f, pStroke);
    }

    private void drawMusicIcon(Canvas c, float cx, float cy, float r, int col) {
        pStroke.setStyle(Paint.Style.STROKE);
        pStroke.setStrokeWidth(3f);
        pStroke.setColor(col);
        pFill.setStyle(Paint.Style.FILL);
        pFill.setColor(col);
        c.drawCircle(cx - r * 0.45f, cy + r * 0.55f, 4.8f, pFill);
        c.drawCircle(cx + r * 0.45f, cy + r * 0.40f, 4.8f, pFill);
        c.drawLine(cx - r * 0.45f + 4f, cy + r * 0.50f, cx - r * 0.45f + 4f, cy - r * 0.65f, pStroke);
        c.drawLine(cx + r * 0.45f + 4f, cy + r * 0.35f, cx + r * 0.45f + 4f, cy - r * 0.80f, pStroke);
        c.drawLine(cx - r * 0.45f + 4f, cy - r * 0.65f, cx + r * 0.45f + 4f, cy - r * 0.80f, pStroke);
    }

    private void drawSensorIcon(Canvas c, float cx, float cy, float r, int col) {
        pStroke.setStyle(Paint.Style.STROKE);
        pStroke.setStrokeWidth(2.8f);
        pStroke.setColor(col);
        pFill.setStyle(Paint.Style.FILL);
        pFill.setColor(col);
        c.drawCircle(cx, cy + 2f, 3.5f, pFill);
        c.drawArc(new RectF(cx - r * 0.55f, cy - r * 0.55f + 2f, cx + r * 0.55f, cy + r * 0.55f + 2f), -145f, 110f, false, pStroke);
        c.drawArc(new RectF(cx - r, cy - r + 2f, cx + r, cy + r + 2f), -145f, 110f, false, pStroke);
    }

    private void drawGearIcon(Canvas c, float cx, float cy, float r, int col) {
        pStroke.setStyle(Paint.Style.STROKE);
        pStroke.setStrokeWidth(3f);
        pStroke.setColor(col);
        c.drawCircle(cx, cy, r * 0.55f, pStroke);
        for (int i = 0; i < 6; i++) {
            double a = i * Math.PI / 3.0;
            c.drawLine(cx + (float) Math.cos(a) * r * 0.62f, cy + (float) Math.sin(a) * r * 0.62f,
                    cx + (float) Math.cos(a) * r, cy + (float) Math.sin(a) * r, pStroke);
        }
    }

    private void drawMoonIcon(Canvas c, float cx, float cy, float r, int col) {
        pFill.setStyle(Paint.Style.FILL);
        pFill.setColor(col);
        Path outer = new Path();
        outer.addCircle(cx, cy, r * 0.85f, Path.Direction.CW);
        Path cutout = new Path();
        cutout.addCircle(cx + r * 0.42f, cy - r * 0.25f, r * 0.72f, Path.Direction.CW);
        outer.op(cutout, Path.Op.DIFFERENCE);
        c.drawPath(outer, pFill);
    }

    private void drawPlayIcon(Canvas c, float cx, float cy, float r, int col) {
        pFill.setStyle(Paint.Style.FILL);
        pFill.setColor(col);
        tmpPath.reset();
        tmpPath.moveTo(cx - r * 0.55f, cy - r * 0.78f);
        tmpPath.lineTo(cx + r * 0.80f, cy);
        tmpPath.lineTo(cx - r * 0.55f, cy + r * 0.78f);
        tmpPath.close();
        c.drawPath(tmpPath, pFill);
    }

    private void drawPauseIcon(Canvas c, float cx, float cy, float r, int col) {
        pFill.setStyle(Paint.Style.FILL);
        pFill.setColor(col);
        c.drawRoundRect(new RectF(cx - r * 0.62f, cy - r * 0.75f, cx - r * 0.16f, cy + r * 0.75f), 3f, 3f, pFill);
        c.drawRoundRect(new RectF(cx + r * 0.16f, cy - r * 0.75f, cx + r * 0.62f, cy + r * 0.75f), 3f, 3f, pFill);
    }

    private void drawNextIcon(Canvas c, float cx, float cy, float r, int col) {
        pFill.setStyle(Paint.Style.FILL);
        pFill.setColor(col);
        tmpPath.reset();
        tmpPath.moveTo(cx - r * 0.75f, cy - r * 0.65f);
        tmpPath.lineTo(cx + r * 0.35f, cy);
        tmpPath.lineTo(cx - r * 0.75f, cy + r * 0.65f);
        tmpPath.close();
        c.drawPath(tmpPath, pFill);
        c.drawRoundRect(new RectF(cx + r * 0.42f, cy - r * 0.65f, cx + r * 0.75f, cy + r * 0.65f), 2f, 2f, pFill);
    }

    private void drawPrevIcon(Canvas c, float cx, float cy, float r, int col) {
        pFill.setStyle(Paint.Style.FILL);
        pFill.setColor(col);
        c.drawRoundRect(new RectF(cx - r * 0.75f, cy - r * 0.65f, cx - r * 0.42f, cy + r * 0.65f), 2f, 2f, pFill);
        tmpPath.reset();
        tmpPath.moveTo(cx + r * 0.75f, cy - r * 0.65f);
        tmpPath.lineTo(cx - r * 0.35f, cy);
        tmpPath.lineTo(cx + r * 0.75f, cy + r * 0.65f);
        tmpPath.close();
        c.drawPath(tmpPath, pFill);
    }

    private void drawStopIcon(Canvas c, float cx, float cy, float r, int col) {
        pFill.setStyle(Paint.Style.FILL);
        pFill.setColor(col);
        c.drawRoundRect(new RectF(cx - r * 0.65f, cy - r * 0.65f, cx + r * 0.65f, cy + r * 0.65f), 3f, 3f, pFill);
    }
}
