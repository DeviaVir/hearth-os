package org.hearthos.panel;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * HearthOS v0.6.0 — Serene, Minimal Dark-Glass 720x720 Canvas UI for Shelly Wall Display Gen 1 (X1).
 *
 * Design language:
 *   - Atmospheric obsidian canvas (#0B0D12) with subtle radial ambient glow (warm furnace amber when
 *     heating, cool slate-blue at target, crimson on fault, ice-cyan on open-window pause).
 *   - Borderless top header (Room left, Clock center, single icon action right) and hairline-divided
 *     4-tab bottom navigation (Climate, Lights, Music, Settings).
 *   - Unified frosted-glass segmented capsules with solid-white active pills across Climate presets,
 *     Lights scenes, Music presets, and Settings sub-views (Schedule / Sleep / Sensors / System).
 *   - Strict ACTION_DOWN -> ACTION_UP target matching, >=18 px dimmer/volume drag threshold,
 *     press-and-hold +/- repeat, and 2-tap safety confirmations for BLE binding & token rotation.
 *   - Zero per-frame shader/object allocations inside onDraw() for 60 FPS on MT6580 Mali-400.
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
        void onToggleNightHours();
        void onAdjustNightStart(int deltaMin);
        void onAdjustNightEnd(int deltaMin);
        void onToggleWeekendWork();
        void onAdjustWorkStart(int deltaMin);
        void onAdjustWorkEnd(int deltaMin);
        void onAdjustWorkTarget(double deltaC);
        void onAdjustFallbackTarget(double deltaC);
        void onToggleEarlyStart();
        void onToggleOpenWindow();
        void onToggleProximityWake();
        void onRefreshCastSpeakers();
        void onPairDiscoveredHue(String preferredIp);
        void onToggleHueGroup(String groupId, boolean newState);
        void onToggleHueLight(String lightId, boolean newState);
        void onDimHueLight(String lightId, float brightness);
        void onSetHueColorTemp(String groupId, int mirek);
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
        void onToggleAutoOta();
        void onToggleAdbWifi();
        void onRotateApiToken();
        void onOpenWifiSettings();
        void onUserInteraction();
    }

    // Serene obsidian + frosted-glass + furnace-amber palette
    private static final int COL_BG = Color.parseColor("#0B0D12");
    private static final int COL_GLASS = Color.parseColor("#1A212C");
    private static final int COL_GLASS_SOFT = Color.parseColor("#141922");
    private static final int COL_GLASS_PRESSED = Color.parseColor("#2A3444");
    private static final int COL_GLASS_RIM = Color.parseColor("#2E3A4C");
    private static final int COL_HAIRLINE = Color.parseColor("#1E2532");
    private static final int COL_PILL_WHITE = Color.parseColor("#F5F7FA");
    private static final int COL_PILL_DARK_TEXT = Color.parseColor("#10141C");
    private static final int COL_TEXT = Color.parseColor("#F4F6FA");
    private static final int COL_TEXT_SUB = Color.parseColor("#A7B2C4");
    private static final int COL_MUTED = Color.parseColor("#7D8799");
    private static final int COL_COOL_TRACK = Color.parseColor("#263142");
    private static final int COL_COOL_ARC = Color.parseColor("#9FB4CE");
    private static final int COL_HEAT_TRACK = Color.parseColor("#472613");
    private static final int COL_HEAT_ORANGE = Color.parseColor("#FF7A1A");
    private static final int COL_HEAT_GOLD = Color.parseColor("#FFB53D");
    private static final int COL_AMBER = Color.parseColor("#FFA640");
    private static final int COL_HEALTHY = Color.parseColor("#5CD6A8");
    private static final int COL_ICE = Color.parseColor("#63C9F0");
    private static final int COL_FAULT = Color.parseColor("#FF6B66");
    private static final int COL_FAULT_BG = Color.parseColor("#381518");
    private static final int COL_AMBIENT_TEXT = Color.parseColor("#C98A4B");
    private static final int COL_AMBIENT_SUB = Color.parseColor("#6E5034");

    private static final float DRAG_THRESHOLD_PX = 18f;
    private static final long HOLD_INITIAL_DELAY_MS = 450L;
    private static final long HOLD_REPEAT_MS = 320L;
    private static final long CONFIRM_WINDOW_MS = 4500L;

    // Dial geometry (centered cleanly between top bar y=0..88 and segmented capsule y=492..560)
    private static final float DIAL_CX = 360f;
    private static final float DIAL_CY = 290f;
    private static final float DIAL_R = 152f;
    private static final float DIAL_START_DEG = 135f;
    private static final float DIAL_SWEEP_DEG = 270f;

    private final Paint pFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pGlow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pText = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path tmpPath = new Path();
    private final SimpleDateFormat clockFmt = new SimpleDateFormat("HH:mm", Locale.US);
    private final UiActions actions;

    // Pre-allocated shaders (zero per-frame allocation!)
    private final RadialGradient glowIdle;
    private final RadialGradient glowHeat;
    private final RadialGradient glowWindow;
    private final RadialGradient glowFault;
    private final RadialGradient glowLightsOn;
    private final RadialGradient glowMusicPlaying;
    private final LinearGradient heatArcGrad;

    // Owned strictly by Android UI thread
    private long lastSnapshotSeq = -1L;
    private ThermostatService.UiSnapshot snap = new ThermostatService.UiSnapshot(
            0L, "Office", "heat", "schedule",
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
            "09:00", "18:00", 21.0, 19.0, false, 18.5, 16.0, 21.0, 0.60, true, true, true, false, true, true, false, 3,
            false, 0, 0, 0, 0);

    private int activeTab = 0;        // 0=Climate, 1=Lights, 2=Music, 3=Settings
    private int settingsSubTab = 0;   // 0=Schedule, 1=Sleep, 2=Sensors, 3=System
    private int lightPage = 0;
    private int colorTempIdx = 1;     // 0=2200K, 1=2700K, 2=3500K, 3=5000K
    private int hueGroupIdx = -1;     // -1 = auto-select primary/roomName group
    private String selectedHueBridgeIp = "";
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

    // ---- Layout Rects (720x720) ----
    // Borderless Top Header (y=0..88)
    private final RectF hdrLeftHit = new RectF(16, 4, 290, 88);
    private final RectF hdrCenterHit = new RectF(290, 4, 430, 88);
    private final RectF hdrRightHit = new RectF(580, 4, 708, 88);

    // Climate Dial + Floating Circular +/- + Unified Segmented Capsule
    private final RectF dialArcRect = new RectF(DIAL_CX - DIAL_R, DIAL_CY - DIAL_R, DIAL_CX + DIAL_R, DIAL_CY + DIAL_R);
    private final RectF btnMinusHit = new RectF(46, 236, 158, 344);
    private final RectF btnPlusHit = new RectF(562, 236, 674, 344);
    private final RectF bottomCapsule = new RectF(56, 492, 664, 560);
    private final RectF[] presetRects = new RectF[4];
    private final String[] presetNames = {"schedule", "boost", "eco", "away"};
    private final String[] presetLabels = {"Schedule", "Boost", "Eco", "Away"};

    // Lights: 2x2 translucent glass cards (y=102..470) + unified scene capsule (y=492..560)
    private final RectF[] lightCardRects = new RectF[4];
    private final RectF[] lightPowerRects = new RectF[4];
    private final RectF[] lightDimRects = new RectF[4];
    private final RectF[] hueBridgeChips = new RectF[3];
    private final RectF huePairBtn = new RectF(128, 368, 592, 444);
    private final RectF[] sceneRects = new RectF[4];
    private final int[] colorTempMireks = {454, 370, 286, 200};
    private final String[] colorTempLabels = {"2200K", "2700K", "3500K", "5000K"};

    // Music: Centered track, circular transport buttons, glass volume bar, preset capsule
    private final RectF btnCastPrev = new RectF(110, 268, 206, 364);
    private final RectF btnCastPlay = new RectF(248, 256, 368, 376);
    private final RectF btnCastNext = new RectF(410, 268, 506, 364);
    private final RectF btnCastStop = new RectF(534, 276, 614, 356);
    private final RectF castVolBar = new RectF(56, 404, 566, 468);
    private final RectF btnCastMute = new RectF(582, 404, 664, 468);
    private final RectF[] castPresetRects = new RectF[3];

    // Settings: Unified Sub-tab Capsule (y=92..152) + spacious content rows (y=176..568)
    private final RectF settingsCapsule = new RectF(44, 92, 676, 152);
    private final RectF[] settingsSubRects = new RectF[4];
    private final String[] settingsSubLabels = {"Schedule", "Sleep", "Sensors", "System"};

    // Settings Rows (3 spacious 116 px rows: y=176..292, 310..426, 444..560)
    private final RectF[] setRows = new RectF[3];
    // Row 0 split (Schedule: Days + Start + End; Sleep: Night Toggle + Start + End)
    private final RectF setR0Left = new RectF(44, 176, 224, 292);
    private final RectF setR0Mid = new RectF(240, 176, 450, 292);
    private final RectF setR0MidMinus = new RectF(240, 176, 345, 292);
    private final RectF setR0MidPlus = new RectF(345, 176, 450, 292);
    private final RectF setR0Right = new RectF(466, 176, 676, 292);
    private final RectF setR0RightMinus = new RectF(466, 176, 571, 292);
    private final RectF setR0RightPlus = new RectF(571, 176, 676, 292);
    // Row 1 halves (Work Temp / Fallback Temp)
    private final RectF setR1Left = new RectF(44, 310, 352, 426);
    private final RectF setR1LeftMinus = new RectF(44, 310, 198, 426);
    private final RectF setR1LeftPlus = new RectF(198, 310, 352, 426);
    private final RectF setR1Right = new RectF(368, 310, 676, 426);
    private final RectF setR1RightMinus = new RectF(368, 310, 522, 426);
    private final RectF setR1RightPlus = new RectF(522, 310, 676, 426);
    // Row 2 halves (Early Start / Open Window; or Sleep info + Sleep Now; or Token + Rotate)
    private final RectF setR2Left = new RectF(44, 444, 352, 560);
    private final RectF setR2Right = new RectF(368, 444, 676, 560);
    private final RectF setOtaLeft = new RectF(44, 176, 476, 292);
    private final RectF setOtaAuto = new RectF(492, 176, 676, 292);
    private final RectF setSysWifi = new RectF(44, 310, 476, 426);
    private final RectF setSysAdb = new RectF(492, 310, 676, 426);
    private final RectF setTokenReveal = new RectF(44, 444, 476, 560);
    private final RectF setTokenRotate = new RectF(492, 444, 676, 560);

    // Bottom Minimal 4-Tab Bar (y=598..720, 180x122 each)
    private final RectF[] tabRects = new RectF[4];
    private final String[] tabLabels = {"Climate", "Lights", "Music", "Settings"};

    // Minute-based burn-in pixel shift offsets for ambient clock screen
    private static final float[][] SLEEP_SHIFTS = {
            {-22, -16}, {0, -22}, {22, -16}, {26, 0}, {22, 16}, {0, 22},
            {-22, 16}, {-26, 0}, {-12, -10}, {12, -10}, {12, 10}, {-12, 10}
    };

    public PanelView(Context context, UiActions actions) {
        super(context);
        this.actions = actions;
        this.glowIdle = new RadialGradient(
                DIAL_CX, DIAL_CY, 330f,
                new int[]{Color.parseColor("#1D2A3D"), Color.parseColor("#111722"), COL_BG},
                new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP);
        this.glowHeat = new RadialGradient(
                DIAL_CX, DIAL_CY, 350f,
                new int[]{Color.parseColor("#A8460C"), Color.parseColor("#4A1E08"), COL_BG},
                new float[]{0f, 0.52f, 1f}, Shader.TileMode.CLAMP);
        this.glowWindow = new RadialGradient(
                DIAL_CX, DIAL_CY, 330f,
                new int[]{Color.parseColor("#12394D"), Color.parseColor("#0D1B26"), COL_BG},
                new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP);
        this.glowFault = new RadialGradient(
                DIAL_CX, DIAL_CY, 330f,
                new int[]{Color.parseColor("#6B181C"), Color.parseColor("#2A0E12"), COL_BG},
                new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP);
        this.glowLightsOn = new RadialGradient(
                360f, 140f, 380f,
                new int[]{Color.parseColor("#472C12"), Color.parseColor("#181312"), COL_BG},
                new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP);
        this.glowMusicPlaying = new RadialGradient(
                360f, 240f, 340f,
                new int[]{Color.parseColor("#292242"), Color.parseColor("#131420"), COL_BG},
                new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP);
        this.heatArcGrad = new LinearGradient(
                DIAL_CX - DIAL_R, DIAL_CY + DIAL_R, DIAL_CX + DIAL_R, DIAL_CY - DIAL_R,
                new int[]{COL_HEAT_ORANGE, COL_HEAT_GOLD, COL_HEAT_ORANGE},
                new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP);
        pText.setTypeface(Typeface.SANS_SERIF);
        initRects();
    }

    private void initRects() {
        float capW = bottomCapsule.width() / 4f;
        for (int i = 0; i < 4; i++) {
            float sx = bottomCapsule.left + i * capW;
            presetRects[i] = new RectF(sx + 4f, bottomCapsule.top + 4f, sx + capW - 4f, bottomCapsule.bottom - 4f);
            sceneRects[i] = new RectF(sx + 4f, bottomCapsule.top + 4f, sx + capW - 4f, bottomCapsule.bottom - 4f);
        }
        float subW = settingsCapsule.width() / 4f;
        for (int i = 0; i < 4; i++) {
            float sx = settingsCapsule.left + i * subW;
            settingsSubRects[i] = new RectF(sx + 4f, settingsCapsule.top + 4f, sx + subW - 4f, settingsCapsule.bottom - 4f);
        }
        float musW = bottomCapsule.width() / 3f;
        for (int i = 0; i < 3; i++) {
            float sx = bottomCapsule.left + i * musW;
            castPresetRects[i] = new RectF(sx + 4f, bottomCapsule.top + 4f, sx + musW - 4f, bottomCapsule.bottom - 4f);
            float bx = 64f + i * 204f;
            hueBridgeChips[i] = new RectF(bx, 286f, bx + 188f, 346f);
        }
        for (int i = 0; i < 4; i++) {
            float x = (i % 2 == 0) ? 40f : 372f;
            float y = (i < 2) ? 104f : 292f;
            lightCardRects[i] = new RectF(x, y, x + 308f, y + 168f);
            lightPowerRects[i] = new RectF(x, y, x + 96f, y + 168f);
            lightDimRects[i] = new RectF(x + 104f, y, x + 308f, y + 168f);
        }
        for (int i = 0; i < 3; i++) {
            float y = 176f + i * 134f;
            setRows[i] = new RectF(44f, y, 676f, y + 116f);
        }
        for (int i = 0; i < 4; i++) {
            float x = i * 180f;
            tabRects[i] = new RectF(x, 598f, x + 180f, 720f);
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
                if (enteredSleep) cancelAllGestures();
                if (wokeFromSleep) activeTab = 0;
                if (!draggingVolume) pendingVolume = snap.mediaSnap.volumeLevel;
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
            drawAmbientSleep(c);
            c.restore();
            return;
        }

        drawAtmosphericBackground(c);
        drawMinimalHeader(c);

        if (activeTab == 0) drawClimateTab(c);
        else if (activeTab == 1) drawLightsTab(c);
        else if (activeTab == 2) drawMusicTab(c);
        else drawSettingsTab(c);

        drawMinimalBottomNav(c);
        c.restore();
    }

    // ---- Atmospheric Background Glow ----

    private void drawAtmosphericBackground(Canvas c) {
        c.drawColor(COL_BG);
        Shader s = null;
        if (activeTab == 0) {
            boolean fault = hasVisibleFault();
            boolean heating = snap.decision.relayOn && !fault;
            if (fault) s = glowFault;
            else if (heating) s = glowHeat;
            else if (snap.decision.openWindowPaused) s = glowWindow;
            else s = glowIdle;
        } else if (activeTab == 1) {
            HueBridgeClient.GroupState sel = resolveSelectedLightsGroup();
            s = (sel != null && sel.on) ? glowLightsOn : glowIdle;
        } else if (activeTab == 2) {
            s = "PLAYING".equals(snap.mediaSnap.playerState) ? glowMusicPlaying : glowIdle;
        } else {
            s = glowIdle;
        }
        pGlow.setStyle(Paint.Style.FILL);
        pGlow.setShader(s);
        c.drawRect(0f, 0f, 720f, 600f, pGlow);
        pGlow.setShader(null);
    }

    // ---- Dim Ambient Clock + Temp Screen (60s..5m idle) ----

    private void drawAmbientSleep(Canvas c) {
        c.drawColor(Color.BLACK);
        int idx = (int) ((System.currentTimeMillis() / 60000L) % SLEEP_SHIFTS.length);
        float sx = SLEEP_SHIFTS[idx][0];
        float sy = SLEEP_SHIFTS[idx][1];

        pText.setTextAlign(Paint.Align.CENTER);
        pText.setFakeBoldText(false);
        pText.setColor(COL_AMBIENT_TEXT);
        pText.setTextSize(148f);
        c.drawText(clockFmt.format(new Date()), 360f + sx, 342f + sy, pText);

        ThermostatEngine.Decision dec = snap.decision;
        boolean fault = hasVisibleFault();
        String tempStr = dec.currentTempC != null ? String.format(Locale.US, "%.1f°", dec.currentTempC) : "--.-°";
        String stateStr = fault ? humanFaultOrState() : (dec.relayOn ? "HEATING" : "AT TARGET");
        pText.setColor(fault ? COL_FAULT : COL_AMBIENT_TEXT);
        pText.setFakeBoldText(fault);
        pText.setTextSize(fault ? 34f : 42f);
        String line = fault ? stateStr : (tempStr + "  ·  " + stateStr);
        c.drawText(fitText(line, 640f, pText), 360f + sx, 422f + sy, pText);

        pText.setFakeBoldText(false);
        pText.setColor(COL_AMBIENT_SUB);
        pText.setTextSize(22f);
        c.drawText("Tap to wake", 360f + sx, 648f, pText);
    }

    // ---- Borderless Minimal Top Header (y=0..88) ----

    private void drawMinimalHeader(Canvas c) {
        if (activeTab == 0) {
            // Left: Room Name (+ subtle OFF tag only when mode is OFF)
            pText.setTextAlign(Paint.Align.LEFT);
            pText.setFakeBoldText(true);
            pText.setTextSize(28f);
            pText.setColor("hdr_mode".equals(downTarget) ? COL_AMBER : COL_TEXT);
            String leftLabel = "off".equals(snap.mode) ? (snap.roomName + " · OFF") : snap.roomName;
            c.drawText(fitText(leftLabel, 240f, pText), 36f, 56f, pText);

            // Center: Clock
            pText.setTextAlign(Paint.Align.CENTER);
            pText.setFakeBoldText(true);
            pText.setTextSize(26f);
            pText.setColor(COL_TEXT);
            c.drawText(clockFmt.format(new Date()), 360f, 56f, pText);

            // Right: Single minimalist Room Lights Bulb icon
            HueBridgeClient.GroupState grp = resolvePrimaryGroup();
            boolean on = grp != null && grp.on;
            boolean pressed = "hdr_lights".equals(downTarget);
            if (pressed || on) {
                pFill.setStyle(Paint.Style.FILL);
                pFill.setColor(pressed ? Color.parseColor("#44FFA640") : Color.parseColor("#24FFA640"));
                c.drawCircle(666f, 46f, 28f, pFill);
            }
            drawBulbIcon(c, 666f, 46f, 18f, (on || pressed) ? COL_AMBER : COL_TEXT_SUB, on);
        } else if (activeTab == 1) {
            // Lights Header: Room Name ▾ (left) · 2700K (center) · Room Power Bulb (right)
            HueBridgeClient.GroupState sel = resolveSelectedLightsGroup();
            String grpName = sel != null ? sel.name : "Lights";
            boolean multi = snap.hueGroups.size() > 1;
            pText.setTextAlign(Paint.Align.LEFT);
            pText.setFakeBoldText(true);
            pText.setTextSize(28f);
            pText.setColor("hdr_hue_group".equals(downTarget) ? COL_AMBER : COL_TEXT);
            c.drawText(fitText(multi ? (grpName + " ▾") : grpName, 245f, pText), 36f, 56f, pText);

            if (snap.huePaired) {
                boolean ctDown = "hdr_hue_temp".equals(downTarget);
                drawPill(c, new RectF(302, 24, 418, 68), 22f,
                        ctDown ? COL_GLASS_PRESSED : COL_GLASS_SOFT, COL_GLASS_RIM, 1f);
                pText.setTextAlign(Paint.Align.CENTER);
                pText.setFakeBoldText(true);
                pText.setTextSize(22f);
                pText.setColor(COL_AMBER);
                c.drawText(colorTempLabels[colorTempIdx], 360f, 54f, pText);

                boolean on = sel != null && sel.on;
                boolean pressed = "hdr_lights".equals(downTarget);
                if (pressed || on) {
                    pFill.setStyle(Paint.Style.FILL);
                    pFill.setColor(pressed ? Color.parseColor("#44FFA640") : Color.parseColor("#24FFA640"));
                    c.drawCircle(666f, 46f, 28f, pFill);
                }
                drawBulbIcon(c, 666f, 46f, 18f, (on || pressed) ? COL_AMBER : COL_TEXT_SUB, on);
            } else {
                pText.setTextAlign(Paint.Align.CENTER);
                pText.setFakeBoldText(true);
                pText.setTextSize(26f);
                pText.setColor(COL_TEXT);
                c.drawText(clockFmt.format(new Date()), 360f, 56f, pText);
            }
        } else if (activeTab == 2) {
            // Music Header: Speaker Name ▾ (left) · Clock (center) · Refresh icon (right)
            CastClient.MediaSnapshot ms = snap.mediaSnap;
            String spk = (ms.speakerName != null && !ms.speakerName.isEmpty()) ? ms.speakerName : "Speaker";
            boolean multi = snap.castSpeakers.size() > 1;
            pFill.setStyle(Paint.Style.FILL);
            pFill.setColor(ms.connected ? COL_HEALTHY : COL_MUTED);
            c.drawCircle(42f, 47f, 5f, pFill);

            pText.setTextAlign(Paint.Align.LEFT);
            pText.setFakeBoldText(true);
            pText.setTextSize(26f);
            pText.setColor("hdr_cast_spk".equals(downTarget) ? COL_AMBER : COL_TEXT);
            c.drawText(fitText(multi ? (spk + " ▾") : spk, 232f, pText), 58f, 56f, pText);

            pText.setTextAlign(Paint.Align.CENTER);
            pText.setTextSize(26f);
            pText.setColor(COL_TEXT);
            c.drawText(clockFmt.format(new Date()), 360f, 56f, pText);

            boolean refDown = "hdr_cast_refresh".equals(downTarget);
            if (refDown) {
                pFill.setColor(COL_GLASS_PRESSED);
                c.drawCircle(666f, 46f, 28f, pFill);
            }
            drawRefreshIcon(c, 666f, 46f, 16f, refDown ? COL_AMBER : COL_TEXT_SUB);
        } else {
            // Settings Header: Settings (left) · Clock (center) · Moon Sleep icon (right)
            pText.setTextAlign(Paint.Align.LEFT);
            pText.setFakeBoldText(true);
            pText.setTextSize(28f);
            pText.setColor(COL_TEXT);
            c.drawText("Settings", 36f, 56f, pText);

            pText.setTextAlign(Paint.Align.CENTER);
            pText.setTextSize(26f);
            pText.setColor(COL_TEXT);
            c.drawText(clockFmt.format(new Date()), 360f, 56f, pText);

            boolean sleepDown = "hdr_sleep".equals(downTarget);
            if (sleepDown) {
                pFill.setStyle(Paint.Style.FILL);
                pFill.setColor(COL_GLASS_PRESSED);
                c.drawCircle(666f, 46f, 28f, pFill);
            }
            drawMoonIcon(c, 666f, 46f, 15f, sleepDown ? COL_AMBER : COL_TEXT_SUB);
        }
    }

    // ---- Tab 0: Climate (Minimal Luminous Dial + Floating Glass +/- + Unified Segmented Capsule) ----

    private void drawClimateTab(Canvas c) {
        ThermostatEngine.Decision dec = snap.decision;
        boolean fault = hasVisibleFault();
        boolean heating = dec.relayOn && !fault;

        // 1. Dial background track
        pStroke.setStyle(Paint.Style.STROKE);
        pStroke.setStrokeCap(Paint.Cap.ROUND);
        pStroke.setShader(null);
        pStroke.setStrokeWidth(heating ? 12f : 8f);
        pStroke.setColor(fault ? Color.parseColor("#4D1E22") : (heating ? COL_HEAT_TRACK : COL_COOL_TRACK));
        c.drawArc(dialArcRect, DIAL_START_DEG, DIAL_SWEEP_DEG, false, pStroke);

        // 2. Active target arc (scaled 10..28°C)
        double ratio = Math.max(0.06, Math.min(1.0, (dec.activeTargetC - 10.0) / 18.0));
        float sweep = (float) (DIAL_SWEEP_DEG * ratio);
        if (heating) {
            // Soft multi-pass furnace glow halo (no BlurMaskFilter stutter!)
            pStroke.setStrokeWidth(26f);
            pStroke.setColor(Color.parseColor("#22FF7A1A"));
            c.drawArc(dialArcRect, DIAL_START_DEG, sweep, false, pStroke);
            pStroke.setStrokeWidth(18f);
            pStroke.setColor(Color.parseColor("#44FF9A2E"));
            c.drawArc(dialArcRect, DIAL_START_DEG, sweep, false, pStroke);
            pStroke.setStrokeWidth(12f);
            pStroke.setShader(heatArcGrad);
            c.drawArc(dialArcRect, DIAL_START_DEG, sweep, false, pStroke);
            pStroke.setShader(null);
        } else {
            pStroke.setStrokeWidth(fault ? 11f : 8f);
            pStroke.setColor(fault ? COL_FAULT : (dec.openWindowPaused ? COL_ICE : COL_COOL_ARC));
            c.drawArc(dialArcRect, DIAL_START_DEG, sweep, false, pStroke);
        }

        // 3. Inside Dial: Big Temperature + Status/Target + Humidity
        pText.setTextAlign(Paint.Align.CENTER);
        pText.setFakeBoldText(false);
        pText.setTextSize(104f);
        pText.setColor(COL_TEXT);
        String curStr = dec.currentTempC != null ? String.format(Locale.US, "%.1f°", dec.currentTempC) : "--.-°";
        c.drawText(curStr, DIAL_CX, 304f, pText);

        String tgtFmt = String.format(Locale.US, "%.1f°", dec.activeTargetC);
        if (fault) {
            pText.setFakeBoldText(true);
            pText.setTextSize(21f);
            pText.setColor(COL_FAULT);
            c.drawText(fitText(humanFaultOrState(), 256f, pText), DIAL_CX, 348f, pText);
        } else if (heating) {
            String statusTxt = dec.earlyStartActive ? ("PREHEATING TO " + tgtFmt) : ("HEATING TO " + tgtFmt);
            pText.setFakeBoldText(true);
            pText.setTextSize(21f);
            pText.setColor(COL_HEAT_GOLD);
            float tw = pText.measureText(statusTxt);
            float iconX = DIAL_CX - (tw / 2f) - 10f;
            drawFlameIcon(c, iconX, 340f, 11f, COL_HEAT_ORANGE);
            c.drawText(statusTxt, DIAL_CX + 10f, 348f, pText);
        } else if (dec.openWindowPaused) {
            pText.setFakeBoldText(true);
            pText.setTextSize(21f);
            pText.setColor(COL_ICE);
            c.drawText("OPEN WINDOW · PAUSED", DIAL_CX, 348f, pText);
        } else if ("off".equals(dec.state)) {
            pText.setFakeBoldText(false);
            pText.setTextSize(21f);
            pText.setColor(COL_MUTED);
            c.drawText("HEATING OFF", DIAL_CX, 348f, pText);
        } else {
            String idleTxt = "manual".equals(snap.preset) ? ("MANUAL · " + tgtFmt) : ("AT TARGET · " + tgtFmt);
            pText.setFakeBoldText(false);
            pText.setTextSize(21f);
            pText.setColor(COL_TEXT_SUB);
            c.drawText(idleTxt, DIAL_CX, 348f, pText);
        }

        // Humidity readout below status (green 40-60%, orange 30-39%/61-69%, red <30% or >=70%)
        if (!Double.isNaN(snap.humidityPct)) {
            pText.setFakeBoldText(false);
            pText.setTextSize(20f);
            pText.setColor(humidityColor(snap.humidityPct));
            String humStr = String.format(Locale.US, "%.0f%% Humidity", snap.humidityPct);
            c.drawText(humStr, DIAL_CX, 384f, pText);
        }

        // 4. Floating Translucent Circular [-] and [+] Buttons
        drawFloatingCircleButton(c, 102f, DIAL_CY, 44f, "−", "climate_minus".equals(downTarget));
        drawFloatingCircleButton(c, 618f, DIAL_CY, 44f, "+", "climate_plus".equals(downTarget));

        // 5. Unified Frosted-Glass Segmented Capsule (Schedule | Boost | Eco | Away)
        drawSegmentedCapsule(c, bottomCapsule, presetRects, presetLabels, findPresetIndex(snap.preset), "preset_");
    }

    // ---- Tab 1: Lights (Minimal Glass Room Cards + Unified Scene Capsule) ----

    private void drawLightsTab(Canvas c) {
        if (!snap.huePaired) {
            drawPill(c, new RectF(44, 108, 676, 476), 30f, COL_GLASS_SOFT, COL_GLASS_RIM, 1f);
            pText.setTextAlign(Paint.Align.CENTER);
            pText.setFakeBoldText(true);
            pText.setTextSize(32f);
            pText.setColor(COL_TEXT);
            c.drawText("Philips Hue Bridge v2", 360f, 174f, pText);
            pText.setFakeBoldText(false);
            pText.setTextSize(22f);
            pText.setColor(COL_TEXT_SUB);
            List<SharedNsdCoordinator.HueBridgeInfo> bridges = snap.discoveredHueBridges;
            String ipMsg = bridges.isEmpty()
                    ? (snap.discoveredHueIp.isEmpty() ? "Searching LAN (_hue._tcp.)..." : "Bridge: " + snap.discoveredHueIp)
                    : (bridges.size() == 1 ? ("Found Bridge: " + bridges.get(0).ip) : ("Found " + bridges.size() + " Bridges — Auto tries all"));
            c.drawText(fitText(ipMsg, 590f, pText), 360f, 214f, pText);
            pText.setColor(COL_AMBER);
            c.drawText(fitText(snap.huePairStatus, 590f, pText), 360f, 250f, pText);

            if (!bridges.isEmpty()) {
                int chipCount = Math.min(2, bridges.size()) + 1;
                for (int i = 0; i < chipCount; i++) {
                    String chipIp = (i == 0) ? "" : bridges.get(i - 1).ip;
                    String chipLabel = (i == 0) ? ("Auto (" + bridges.size() + ")") : chipIp;
                    boolean sel = chipIp.equals(selectedHueBridgeIp);
                    boolean down = ("hue_bridge_" + i).equals(downTarget);
                    drawPill(c, hueBridgeChips[i], 30f,
                            (sel || down) ? COL_PILL_WHITE : COL_GLASS,
                            COL_GLASS_RIM, sel ? 0f : 1f);
                    pText.setFakeBoldText(sel || down);
                    pText.setTextSize(20f);
                    pText.setColor((sel || down) ? COL_PILL_DARK_TEXT : COL_TEXT_SUB);
                    c.drawText(fitText(chipLabel, 170f, pText),
                            hueBridgeChips[i].centerX(), hueBridgeChips[i].centerY() + 7f, pText);
                }
            }

            boolean pressed = "hue_pair".equals(downTarget);
            drawPill(c, huePairBtn, 38f, pressed ? COL_AMBER : COL_PILL_WHITE, 0, 0f);
            pText.setFakeBoldText(true);
            pText.setTextSize(24f);
            pText.setColor(COL_PILL_DARK_TEXT);
            String btnText = selectedHueBridgeIp.isEmpty()
                    ? "Press Link Button → Auto-Pair"
                    : ("Press Button → Pair " + selectedHueBridgeIp);
            c.drawText(fitText(btnText, 430f, pText), huePairBtn.centerX(), huePairBtn.centerY() + 8f, pText);
            return;
        }

        List<HueBridgeClient.LightState> lights = filteredLightsForSelectedGroup();
        int pageCount = Math.max(1, (lights.size() + 3) / 4);
        if (lightPage >= pageCount) lightPage = 0;
        int offset = lightPage * 4;

        if (lights.isEmpty()) {
            pText.setTextAlign(Paint.Align.CENTER);
            pText.setFakeBoldText(false);
            pText.setTextSize(26f);
            pText.setColor(COL_MUTED);
            HueBridgeClient.GroupState sel = resolveSelectedLightsGroup();
            c.drawText(sel != null ? ("No lights assigned to " + sel.name) : "No lights found", 360f, 300f, pText);
        }

        for (int i = 0; i < 4; i++) {
            if (offset + i >= lights.size()) continue;
            HueBridgeClient.LightState l = lights.get(offset + i);
            boolean isDragging = l.id.equals(draggingLightId) && lightDragActivated;
            float bri = isDragging ? draggingLightPct : l.brightness;
            boolean on = isDragging || l.on;
            boolean pwrPressed = ("light_pwr_" + i).equals(downTarget);

            RectF card = lightCardRects[i];
            drawPill(c, card, 28f,
                    on ? Color.parseColor("#241F1B") : COL_GLASS_SOFT,
                    (on || isDragging) ? Color.parseColor("#55FFA640") : COL_GLASS_RIM, 1.2f);

            // Left circular power toggle icon
            float pcx = card.left + 48f;
            float pcy = card.centerY();
            pFill.setStyle(Paint.Style.FILL);
            pFill.setColor(pwrPressed ? COL_PILL_WHITE : (on ? Color.parseColor("#38FFA640") : COL_GLASS));
            c.drawCircle(pcx, pcy, 30f, pFill);
            drawBulbIcon(c, pcx, pcy, 17f, pwrPressed ? COL_PILL_DARK_TEXT : (on ? COL_AMBER : COL_MUTED), on);

            // Right light title, % readout, and sleek drag dimmer bar
            float rx = card.left + 96f;
            pText.setTextAlign(Paint.Align.LEFT);
            pText.setFakeBoldText(true);
            pText.setTextSize(23f);
            pText.setColor(COL_TEXT);
            c.drawText(fitText(l.name, 196f, pText), rx, card.top + 52f, pText);

            pText.setFakeBoldText(false);
            pText.setTextSize(21f);
            pText.setColor(on ? COL_AMBER : COL_MUTED);
            c.drawText(on ? (Math.round(bri) + "%") : "Off", rx, card.top + 88f, pText);

            RectF track = new RectF(rx, card.bottom - 38f, card.right - 20f, card.bottom - 24f);
            pFill.setColor(COL_GLASS);
            c.drawRoundRect(track, 7f, 7f, pFill);
            if (on) {
                float fillW = Math.max(14f, track.width() * (Math.max(1f, Math.min(100f, bri)) / 100f));
                pFill.setColor(COL_AMBER);
                c.drawRoundRect(new RectF(track.left, track.top, track.left + fillW, track.bottom), 7f, 7f, pFill);
            }
        }

        // Bottom unified scene segmented capsule (matching Climate!)
        List<HueBridgeClient.SceneState> scenes = filteredScenesForSelectedGroup();
        int sceneSlots = pageCount > 1 ? 3 : 4;
        String[] labels = new String[4];
        int activeSceneIdx = -1;
        for (int i = 0; i < 4; i++) {
            if (i < sceneSlots && i < scenes.size()) {
                labels[i] = scenes.get(i).name;
                if (scenes.get(i).active) activeSceneIdx = i;
            } else if (pageCount > 1 && i == 3) {
                labels[i] = (lightPage + 1) + " / " + pageCount;
            } else {
                labels[i] = "";
            }
        }
        drawPill(c, bottomCapsule, 34f, COL_GLASS, COL_GLASS_RIM, 1f);
        for (int i = 0; i < 4; i++) {
            if (labels[i].isEmpty()) continue;
            boolean isPage = (pageCount > 1 && i == 3);
            boolean pressed = isPage ? "hue_page".equals(downTarget) : ("scene_" + i).equals(downTarget);
            boolean active = !isPage && (i == activeSceneIdx);
            if (active || pressed) {
                drawPill(c, sceneRects[i], 30f, COL_PILL_WHITE, 0, 0f);
            }
            pText.setTextAlign(Paint.Align.CENTER);
            pText.setFakeBoldText(active || pressed || isPage);
            pText.setTextSize(21f);
            pText.setColor((active || pressed) ? COL_PILL_DARK_TEXT : (isPage ? COL_AMBER : COL_TEXT_SUB));
            c.drawText(fitText(labels[i], sceneRects[i].width() - 18f, pText),
                    sceneRects[i].centerX(), sceneRects[i].centerY() + 7f, pText);
        }
    }

    // ---- Tab 2: Music (Minimal Centered Player + Circular Transport + Unified Preset Capsule) ----

    private void drawMusicTab(Canvas c) {
        CastClient.MediaSnapshot ms = snap.mediaSnap;
        boolean playing = "PLAYING".equals(ms.playerState);

        // Track Title + Subtitle (clean open space, no heavy box)
        pText.setTextAlign(Paint.Align.CENTER);
        pText.setFakeBoldText(true);
        pText.setTextSize(40f);
        pText.setColor(COL_TEXT);
        String title = (ms.title != null && !ms.title.isEmpty()) ? ms.title
                : (ms.connected ? (ms.appName.isEmpty() ? "Ready to Play" : ms.appName) : "Speaker Offline");
        c.drawText(fitText(title, 620f, pText), 360f, 174f, pText);

        pText.setFakeBoldText(false);
        pText.setTextSize(23f);
        pText.setColor(!snap.musicActionStatus.isEmpty() ? COL_AMBER : COL_TEXT_SUB);
        String sub;
        if (!snap.musicActionStatus.isEmpty()) {
            sub = snap.musicActionStatus;
        } else if (!ms.artist.isEmpty()) {
            sub = ms.artist + (ms.appName.isEmpty() ? "" : " · " + ms.appName);
        } else {
            sub = ms.connected ? "Tap Play to start music" : "Tap speaker name above to connect";
        }
        c.drawText(fitText(sub, 620f, pText), 360f, 218f, pText);

        // Circular Minimal Transport Controls (Prev · Play/Pause · Next · Stop)
        boolean canCtrl = ms.connected;
        boolean canPlay = ms.connected || !snap.castSpeakers.isEmpty();

        drawCircleTransport(c, btnCastPrev.centerX(), btnCastPrev.centerY(), 42f,
                "cast_prev".equals(downTarget) && canCtrl, false);
        drawPrevIcon(c, btnCastPrev.centerX(), btnCastPrev.centerY(), 16f, canCtrl ? COL_TEXT : COL_MUTED);

        boolean playDown = "cast_play".equals(downTarget) && canPlay;
        drawCircleTransport(c, btnCastPlay.centerX(), btnCastPlay.centerY(), 54f, playDown, canPlay);
        int playFg = canPlay ? COL_PILL_DARK_TEXT : COL_MUTED;
        if (playing) drawPauseIcon(c, btnCastPlay.centerX(), btnCastPlay.centerY(), 20f, playFg);
        else drawPlayIcon(c, btnCastPlay.centerX() + 3f, btnCastPlay.centerY(), 20f, playFg);

        drawCircleTransport(c, btnCastNext.centerX(), btnCastNext.centerY(), 42f,
                "cast_next".equals(downTarget) && canCtrl, false);
        drawNextIcon(c, btnCastNext.centerX(), btnCastNext.centerY(), 16f, canCtrl ? COL_TEXT : COL_MUTED);

        drawCircleTransport(c, btnCastStop.centerX(), btnCastStop.centerY(), 36f,
                "cast_stop".equals(downTarget) && canCtrl, false);
        drawStopIcon(c, btnCastStop.centerX(), btnCastStop.centerY(), 13f, canCtrl ? COL_TEXT_SUB : COL_MUTED);

        // Sleek Glass Volume Capsule + Circular Mute Toggle
        float vol = draggingVolume ? pendingVolume : ms.volumeLevel;
        int volPct = Math.round(Math.max(0f, Math.min(1f, vol)) * 100f);
        drawPill(c, castVolBar, 32f, COL_GLASS_SOFT, draggingVolume ? COL_AMBER : COL_GLASS_RIM, 1f);
        RectF track = new RectF(castVolBar.left + 24f, castVolBar.centerY() - 5f, castVolBar.right - 92f, castVolBar.centerY() + 5f);
        pFill.setStyle(Paint.Style.FILL);
        pFill.setColor(COL_GLASS_PRESSED);
        c.drawRoundRect(track, 5f, 5f, pFill);
        float fillW = Math.max(10f, track.width() * Math.max(0f, Math.min(1f, vol)));
        pFill.setColor(ms.muted ? COL_MUTED : COL_PILL_WHITE);
        c.drawRoundRect(new RectF(track.left, track.top, track.left + fillW, track.bottom), 5f, 5f, pFill);

        pText.setTextAlign(Paint.Align.RIGHT);
        pText.setFakeBoldText(true);
        pText.setTextSize(21f);
        pText.setColor(ms.muted ? COL_FAULT : COL_TEXT);
        c.drawText(ms.muted ? "OFF" : (volPct + "%"), castVolBar.right - 22f, castVolBar.centerY() + 7f, pText);

        boolean muteDown = "cast_mute".equals(downTarget);
        drawPill(c, btnCastMute, 32f,
                muteDown ? COL_PILL_WHITE : (ms.muted ? COL_FAULT_BG : COL_GLASS_SOFT),
                ms.muted ? COL_FAULT : COL_GLASS_RIM, 1f);
        pText.setTextAlign(Paint.Align.CENTER);
        pText.setFakeBoldText(true);
        pText.setTextSize(20f);
        pText.setColor(muteDown ? COL_PILL_DARK_TEXT : (ms.muted ? COL_FAULT : COL_TEXT_SUB));
        c.drawText(ms.muted ? "Unm" : "Mute", btnCastMute.centerX(), btnCastMute.centerY() + 7f, pText);

        // Bottom unified Music Presets capsule
        String[] presets = parsePresets(snap.castPresets);
        String[] pLabels = new String[3];
        for (int i = 0; i < 3; i++) pLabels[i] = i < presets.length ? presets[i] : "";
        drawSegmentedCapsule(c, bottomCapsule, castPresetRects, pLabels, -1, "cast_preset_");
    }

    // ---- Tab 3: Settings (Unified Sub-Tab Capsule: Schedule | Sleep | Sensors | System) ----

    private void drawSettingsTab(Canvas c) {
        drawSegmentedCapsule(c, settingsCapsule, settingsSubRects, settingsSubLabels, settingsSubTab, "set_sub_");

        if (settingsSubTab == 0) {
            // Schedule: Office Heating Hours, Temperatures, Early Start & Open Window
            drawGlassToggle(c, setR0Left, "Days", snap.weekendWorkEnabled ? "Every Day" : "Mon–Fri",
                    true, "sys_days_toggle".equals(downTarget));
            drawGlassStepper(c, setR0Mid, "Start", snap.workStart,
                    true, "sys_ws_minus".equals(downTarget), "sys_ws_plus".equals(downTarget));
            drawGlassStepper(c, setR0Right, "End", snap.workEnd,
                    true, "sys_we_minus".equals(downTarget), "sys_we_plus".equals(downTarget));

            drawGlassStepper(c, setR1Left, "Office Work Temp",
                    String.format(Locale.US, "%.1f°", snap.workTargetC),
                    true, "sys_wt_minus".equals(downTarget), "sys_wt_plus".equals(downTarget));
            drawGlassStepper(c, setR1Right, "Off-Hours Fallback",
                    String.format(Locale.US, "%.1f°", snap.fallbackTargetC),
                    true, "sys_ft_minus".equals(downTarget), "sys_ft_plus".equals(downTarget));

            drawGlassToggle(c, setR2Left, "Adaptive Early Start",
                    snap.earlyStartEnabled ? String.format(Locale.US, "ON · %.1f°/h learned", snap.learnedHeatRateCPerHr) : "OFF",
                    snap.earlyStartEnabled, "sys_early_toggle".equals(downTarget));
            drawGlassToggle(c, setR2Right, "Open Window Pause",
                    snap.openWindowEnabled ? "ON · Auto Pause" : "OFF",
                    snap.openWindowEnabled, "sys_win_toggle".equals(downTarget));
        } else if (settingsSubTab == 1) {
            // Sleep: Night Screen-Off Toggle + Start/End Hours + Daytime Idle Summary + Sleep Now
            drawGlassToggle(c, setR0Left, "Night Off", snap.nightHoursEnabled ? "ON" : "OFF",
                    snap.nightHoursEnabled, "sys_night_toggle".equals(downTarget));
            drawGlassStepper(c, setR0Mid, "Start", snap.nightStart,
                    snap.nightHoursEnabled, "sys_ns_minus".equals(downTarget), "sys_ns_plus".equals(downTarget));
            drawGlassStepper(c, setR0Right, "Wake", snap.nightEnd,
                    snap.nightHoursEnabled, "sys_ne_minus".equals(downTarget), "sys_ne_plus".equals(downTarget));

            drawGlassRow(c, setRows[1], "Daytime Screen Sleep",
                    "Dim to Time & Temp at 60s · Screen Off at 5m · Tap wakes",
                    COL_TEXT_SUB, false);

            boolean slDown = "sys_sleep".equals(downTarget);
            if (snap.proximitySensorPresent) {
                drawGlassToggle(c, setR2Left, "Proximity Peek",
                        snap.proximityWakeEnabled ? "ON · Day Time+Temp" : "OFF",
                        snap.proximityWakeEnabled, "sys_prox_toggle".equals(downTarget));
                drawPill(c, setR2Right, 26f, slDown ? COL_PILL_WHITE : COL_GLASS, COL_GLASS_RIM, 1f);
                pText.setTextAlign(Paint.Align.CENTER);
                pText.setFakeBoldText(true);
                pText.setTextSize(25f);
                pText.setColor(slDown ? COL_PILL_DARK_TEXT : COL_TEXT);
                c.drawText("Sleep Screen Now", setR2Right.centerX(), setR2Right.centerY() + 8f, pText);
            } else {
                drawPill(c, setRows[2], 26f, slDown ? COL_PILL_WHITE : COL_GLASS, COL_GLASS_RIM, 1f);
                pText.setTextAlign(Paint.Align.CENTER);
                pText.setFakeBoldText(true);
                pText.setTextSize(25f);
                pText.setColor(slDown ? COL_PILL_DARK_TEXT : COL_TEXT);
                c.drawText("Sleep Screen Now", setRows[2].centerX(), setRows[2].centerY() + 8f, pText);
            }
        } else if (settingsSubTab == 2) {
            // Sensors: Active Sensor + Internal Diagnostics + Shelly BLU H&T Binding
            ThermostatEngine.Decision dec = snap.decision;
            String curT = dec.currentTempC != null ? String.format(Locale.US, "%.1f °C", dec.currentTempC) : "No reading";
            String rh = Double.isNaN(snap.humidityPct) ? "" : String.format(Locale.US, " · %.0f%% Humidity", snap.humidityPct);
            String shtSub = Double.isNaN(snap.sht3xCompC) ? ""
                    : String.format(Locale.US, " · SHT %.1f° · CPU %s", snap.sht3xCompC,
                    Double.isNaN(snap.cpuTempC) ? "--" : String.format(Locale.US, "%.0f°", snap.cpuTempC));
            drawGlassRow(c, setRows[0], "Active: " + humanSensorName(dec.activeSensor),
                    curT + rh + shtSub, dec.currentTempC != null ? COL_HEALTHY : COL_FAULT, false);

            List<BleBthomeScanner.DiscoveredSensor> ble = snap.bleSensors;
            long nowMs = SystemClock.elapsedRealtime();
            boolean hasBound = !snap.boundBleMac.isEmpty();
            if (!ble.isEmpty()) {
                BleBthomeScanner.DiscoveredSensor s = ble.get(0);
                boolean bound = s.mac.equalsIgnoreCase(snap.boundBleMac);
                boolean confirming = s.mac.equalsIgnoreCase(pendingBindMac) && nowMs < bindConfirmUntilMonoMs;
                String title = (bound ? "BOUND · " : "") + "Shelly BLU H&T (" + s.mac + ")";
                String detail = confirming ? "Tap again to confirm binding"
                        : String.format(Locale.US, "%.1f °C · %.0f%% Humidity · Bat %d%% · %d dBm",
                        s.temperatureC, s.humidityPct, s.batteryPct, s.rssi);
                drawGlassRow(c, setRows[1], title, detail,
                        confirming ? COL_AMBER : (bound ? COL_HEALTHY : COL_TEXT_SUB),
                        "ble_row_0".equals(downTarget) || confirming);
            } else {
                String msg = !snap.bleLastError.isEmpty() ? snap.bleLastError
                        : (!hasBound ? "Scanning passive BTHome v2 (0xFCD2)..." : "Waiting for " + snap.boundBleMac);
                drawGlassRow(c, setRows[1], "Shelly BLU H&T (BLE)", msg, COL_MUTED, false);
            }

            if (hasBound) {
                boolean confirming = "".equals(pendingBindMac) && nowMs < bindConfirmUntilMonoMs;
                drawGlassRow(c, setRows[2], "Unbind External BLE Sensor",
                        confirming ? "Tap again to switch to internal SHT3x" : "Bound: " + snap.boundBleMac,
                        confirming ? COL_FAULT : COL_MUTED, "ble_unbind".equals(downTarget) || confirming);
            } else if (ble.size() >= 2) {
                BleBthomeScanner.DiscoveredSensor s = ble.get(1);
                boolean confirming = s.mac.equalsIgnoreCase(pendingBindMac) && nowMs < bindConfirmUntilMonoMs;
                drawGlassRow(c, setRows[2], "Shelly BLU H&T (" + s.mac + ")",
                        confirming ? "Tap again to confirm binding"
                                : String.format(Locale.US, "%.1f °C · %.0f%% Humidity · Bat %d%%",
                                s.temperatureC, s.humidityPct, s.batteryPct),
                        confirming ? COL_AMBER : COL_TEXT_SUB, "ble_row_1".equals(downTarget) || confirming);
            } else {
                drawGlassRow(c, setRows[2], "External MQTT / HA Sensor",
                        "Topic: hearthos/<id>/external/temperature", COL_MUTED, false);
            }
        } else {
            // System: Signed OTA + Daily Auto-OTA Toggle, Wi-Fi Settings, LAN Bearer Token
            drawGlassRow(c, setOtaLeft, "Signed OTA Update",
                    snap.otaStatus, snap.otaUpdateReady ? COL_AMBER : COL_TEXT_SUB,
                    "sys_ota".equals(downTarget) || snap.otaUpdateReady);
            String autoSub = !snap.otaAutoCheck ? "OFF"
                    : (snap.otaSilentCapable
                        ? String.format(Locale.US, "%02d:00 Silent", snap.otaCheckHour)
                        : String.format(Locale.US, "%02d:00 Check", snap.otaCheckHour));
            drawGlassToggle(c, setOtaAuto, "Auto-OTA", autoSub,
                    snap.otaAutoCheck, "sys_ota_auto".equals(downTarget));

            String ramPart = snap.memTotalMb > 0
                    ? String.format(Locale.US, " · %d/%dM free", snap.memAvailableMb, snap.memTotalMb)
                    : "";
            drawGlassRow(c, setSysWifi, "Wi-Fi & Android Settings",
                    "IP " + snap.localIp + ramPart + " · v" + OtaManager.CURRENT_VERSION,
                    COL_TEXT_SUB, "sys_wifi".equals(downTarget));
            String adbSub = snap.adbWifiEnabled
                    ? (snap.adbWifiRemainingSec > 0
                        ? String.format(Locale.US, "ON · %dm", Math.max(1, (snap.adbWifiRemainingSec + 59) / 60))
                        : "ON :5555")
                    : "OFF";
            drawGlassToggle(c, setSysAdb, "ADB Wi-Fi", adbSub,
                    snap.adbWifiEnabled, "sys_adb".equals(downTarget));

            long nowMs = SystemClock.elapsedRealtime();
            boolean revealed = nowMs < tokenRevealUntilMonoMs;
            drawGlassRow(c, setTokenReveal, "LAN Bearer Token",
                    revealed ? snap.apiTokenFull : "Tap to reveal full token (60s)",
                    revealed ? COL_AMBER : COL_TEXT_SUB, "sys_token_reveal".equals(downTarget) || revealed);

            boolean rotConfirm = nowMs < rotateConfirmUntilMonoMs;
            boolean rotDown = "sys_token_rotate".equals(downTarget);
            drawPill(c, setTokenRotate, 26f,
                    rotDown ? COL_FAULT : (rotConfirm ? COL_FAULT_BG : COL_GLASS_SOFT),
                    rotConfirm ? COL_FAULT : COL_GLASS_RIM, rotConfirm ? 1.8f : 1f);
            pText.setTextAlign(Paint.Align.CENTER);
            pText.setFakeBoldText(true);
            pText.setTextSize(23f);
            pText.setColor(rotDown ? COL_PILL_DARK_TEXT : (rotConfirm ? COL_FAULT : COL_TEXT));
            c.drawText(rotConfirm ? "Confirm?" : "Rotate", setTokenRotate.centerX(), setTokenRotate.centerY() + 8f, pText);
        }
    }

    // ---- Minimal Hairline-Divided 4-Tab Bottom Navigation (y=598..720) ----

    private void drawMinimalBottomNav(Canvas c) {
        pStroke.setStyle(Paint.Style.STROKE);
        pStroke.setStrokeWidth(1.2f);
        pStroke.setColor(COL_HAIRLINE);
        c.drawLine(0f, 598f, 720f, 598f, pStroke);

        for (int i = 0; i < 4; i++) {
            RectF r = tabRects[i];
            boolean active = (i == activeTab);
            boolean pressed = ("tab_" + i).equals(downTarget);
            int fg = (active || pressed) ? COL_TEXT : COL_MUTED;
            float cx = r.centerX();
            float iy = 640f;

            if (i == 0) drawThermoIcon(c, cx, iy, 17f, fg);
            else if (i == 1) drawBulbIcon(c, cx, iy, 17f, fg, active);
            else if (i == 2) drawMusicIcon(c, cx, iy, 17f, fg);
            else drawGearIcon(c, cx, iy, 16f, fg);

            pText.setTextAlign(Paint.Align.CENTER);
            pText.setFakeBoldText(active);
            pText.setTextSize(21f);
            pText.setColor(fg);
            c.drawText(tabLabels[i], cx, 690f, pText);
        }
    }

    // ---- Shared Minimal Glass UI Primitives ----

    private void drawFloatingCircleButton(Canvas c, float cx, float cy, float r, String glyph, boolean pressed) {
        pFill.setStyle(Paint.Style.FILL);
        pFill.setColor(pressed ? COL_PILL_WHITE : Color.parseColor("#24FFFFFF"));
        c.drawCircle(cx, cy, r, pFill);
        pStroke.setStyle(Paint.Style.STROKE);
        pStroke.setStrokeWidth(1.5f);
        pStroke.setColor(pressed ? COL_PILL_WHITE : Color.parseColor("#38FFFFFF"));
        c.drawCircle(cx, cy, r, pStroke);

        pText.setTextAlign(Paint.Align.CENTER);
        pText.setFakeBoldText(false);
        pText.setTextSize(50f);
        pText.setColor(pressed ? COL_PILL_DARK_TEXT : COL_TEXT);
        c.drawText(glyph, cx, cy + 16f, pText);
    }

    private void drawCircleTransport(Canvas c, float cx, float cy, float r, boolean pressed, boolean primary) {
        pFill.setStyle(Paint.Style.FILL);
        if (primary) {
            pFill.setColor(pressed ? COL_AMBER : COL_PILL_WHITE);
            c.drawCircle(cx, cy, r, pFill);
        } else {
            pFill.setColor(pressed ? COL_GLASS_PRESSED : Color.parseColor("#20FFFFFF"));
            c.drawCircle(cx, cy, r, pFill);
            pStroke.setStyle(Paint.Style.STROKE);
            pStroke.setStrokeWidth(1.2f);
            pStroke.setColor(Color.parseColor("#30FFFFFF"));
            c.drawCircle(cx, cy, r, pStroke);
        }
    }

    private void drawSegmentedCapsule(
            Canvas c, RectF outer, RectF[] segs, String[] labels, int activeIdx, String targetPrefix) {
        drawPill(c, outer, outer.height() / 2f, COL_GLASS, COL_GLASS_RIM, 1f);
        for (int i = 0; i < segs.length; i++) {
            String lbl = (i < labels.length && labels[i] != null) ? labels[i] : "";
            if (lbl.isEmpty()) continue;
            boolean active = (i == activeIdx);
            boolean pressed = (targetPrefix + i).equals(downTarget);
            if (active || pressed) {
                drawPill(c, segs[i], segs[i].height() / 2f, COL_PILL_WHITE, 0, 0f);
            }
            pText.setTextAlign(Paint.Align.CENTER);
            pText.setFakeBoldText(active || pressed);
            pText.setTextSize(22f);
            pText.setColor((active || pressed) ? COL_PILL_DARK_TEXT : COL_TEXT_SUB);
            c.drawText(fitText(lbl, segs[i].width() - 16f, pText),
                    segs[i].centerX(), segs[i].centerY() + 8f, pText);
        }
    }

    private void drawGlassRow(Canvas c, RectF r, String title, String detail, int detailColor, boolean highlight) {
        drawPill(c, r, 26f, highlight ? COL_GLASS_PRESSED : COL_GLASS_SOFT,
                highlight ? COL_AMBER : COL_GLASS_RIM, highlight ? 1.5f : 1f);
        pText.setTextAlign(Paint.Align.LEFT);
        pText.setFakeBoldText(true);
        pText.setTextSize(25f);
        pText.setColor(COL_TEXT);
        c.drawText(fitText(title, r.width() - 40f, pText), r.left + 22f, r.top + 48f, pText);
        pText.setFakeBoldText(false);
        pText.setTextSize(21f);
        pText.setColor(detailColor);
        c.drawText(fitText(detail, r.width() - 40f, pText), r.left + 22f, r.top + 86f, pText);
    }

    private void drawGlassToggle(Canvas c, RectF r, String title, String state, boolean active, boolean pressed) {
        drawPill(c, r, 26f,
                pressed ? COL_PILL_WHITE : (active ? COL_GLASS : COL_GLASS_SOFT),
                active ? Color.parseColor("#4DFFA640") : COL_GLASS_RIM, active ? 1.5f : 1f);
        pText.setTextAlign(Paint.Align.CENTER);
        pText.setFakeBoldText(true);
        pText.setTextSize(22f);
        pText.setColor(pressed ? COL_PILL_DARK_TEXT : COL_TEXT);
        c.drawText(fitText(title, r.width() - 20f, pText), r.centerX(), r.top + 46f, pText);
        pText.setFakeBoldText(false);
        pText.setTextSize(20f);
        pText.setColor(pressed ? COL_PILL_DARK_TEXT : (active ? COL_AMBER : COL_MUTED));
        c.drawText(fitText(state, r.width() - 20f, pText), r.centerX(), r.top + 84f, pText);
    }

    private void drawGlassStepper(
            Canvas c, RectF r, String label, String value, boolean enabled, boolean minusDown, boolean plusDown) {
        drawPill(c, r, 26f, COL_GLASS_SOFT, (minusDown || plusDown) ? COL_AMBER : COL_GLASS_RIM, 1f);
        if (minusDown) {
            pFill.setStyle(Paint.Style.FILL);
            pFill.setColor(COL_GLASS_PRESSED);
            c.drawRoundRect(new RectF(r.left + 2f, r.top + 2f, r.centerX(), r.bottom - 2f), 24f, 24f, pFill);
        } else if (plusDown) {
            pFill.setStyle(Paint.Style.FILL);
            pFill.setColor(COL_GLASS_PRESSED);
            c.drawRoundRect(new RectF(r.centerX(), r.top + 2f, r.right - 2f, r.bottom - 2f), 24f, 24f, pFill);
        }
        pText.setTextAlign(Paint.Align.CENTER);
        pText.setFakeBoldText(false);
        pText.setTextSize(19f);
        pText.setColor(COL_TEXT_SUB);
        c.drawText(fitText(label, r.width() - 24f, pText), r.centerX(), r.top + 36f, pText);

        pText.setFakeBoldText(true);
        pText.setTextSize(28f);
        pText.setColor(enabled ? COL_TEXT : COL_MUTED);
        c.drawText(value, r.centerX(), r.top + 86f, pText);

        pText.setFakeBoldText(false);
        pText.setTextSize(34f);
        pText.setColor(minusDown ? COL_AMBER : COL_TEXT_SUB);
        c.drawText("−", r.left + 26f, r.top + 88f, pText);
        pText.setColor(plusDown ? COL_AMBER : COL_TEXT_SUB);
        c.drawText("+", r.right - 26f, r.top + 88f, pText);
    }

    private void drawPill(Canvas c, RectF r, float rad, int fillCol, int borderCol, float borderW) {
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

    // ---- Strict Touch Handling (ACTION_DOWN -> ACTION_UP matching + drag threshold + hold repeat) ----

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        int action = ev.getActionMasked();

        if (snap.nightSleep) {
            cancelAllGestures();
            if (action == MotionEvent.ACTION_DOWN) actions.onWake();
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
                List<HueBridgeClient.LightState> roomLights = filteredLightsForSelectedGroup();
                int idx = lightPage * 4 + slot;
                if (idx < roomLights.size()) {
                    HueBridgeClient.LightState l = roomLights.get(idx);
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

        int pIdx = activePointerId == MotionEvent.INVALID_POINTER_ID ? -1 : ev.findPointerIndex(activePointerId);
        if (pIdx < 0) return true;
        float x = ev.getX(pIdx) * (720f / Math.max(1, getWidth()));
        float y = ev.getY(pIdx) * (720f / Math.max(1, getHeight()));

        if (action == MotionEvent.ACTION_POINTER_UP) {
            int upId = ev.getPointerId(ev.getActionIndex());
            if (upId != activePointerId) return true;
            action = MotionEvent.ACTION_UP;
        }

        if (action == MotionEvent.ACTION_MOVE) {
            if (holdDeltaC != 0.0 && !isInsideTarget(downTarget, x, y)) cancelHoldRepeat();
            if (draggingLightId != null && draggingLightRect != null) {
                if (!lightDragActivated && Math.abs(x - downX) >= DRAG_THRESHOLD_PX) {
                    lightDragActivated = true;
                }
                if (lightDragActivated) {
                    float pct = Math.max(1f, Math.min(100f,
                            ((x - draggingLightRect.left) / Math.max(1f, draggingLightRect.width() - 20f)) * 100f));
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
                            (x - (castVolBar.left + 24f)) / Math.max(1f, castVolBar.width() - 116f)));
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
        for (int i = 0; i < 4; i++) {
            if (tabRects[i].contains(x, y)) return "tab_" + i;
        }

        if (activeTab == 0) {
            if (hdrLeftHit.contains(x, y)) return "hdr_mode";
            if (hdrRightHit.contains(x, y)) return "hdr_lights";
            if (btnMinusHit.contains(x, y)) return "climate_minus";
            if (btnPlusHit.contains(x, y)) return "climate_plus";
            for (int i = 0; i < 4; i++) {
                if (presetRects[i].contains(x, y)) return "preset_" + i;
            }
        } else if (activeTab == 1) {
            if (hdrLeftHit.contains(x, y)) return "hdr_hue_group";
            if (snap.huePaired && hdrCenterHit.contains(x, y)) return "hdr_hue_temp";
            if (snap.huePaired && hdrRightHit.contains(x, y)) return "hdr_lights";
            if (!snap.huePaired) {
                int chipCount = snap.discoveredHueBridges.isEmpty()
                        ? 0 : (Math.min(2, snap.discoveredHueBridges.size()) + 1);
                for (int i = 0; i < chipCount; i++) {
                    if (hueBridgeChips[i].contains(x, y)) return "hue_bridge_" + i;
                }
                if (huePairBtn.contains(x, y)) return "hue_pair";
                return null;
            }
            List<HueBridgeClient.LightState> roomLights = filteredLightsForSelectedGroup();
            int offset = lightPage * 4;
            for (int i = 0; i < 4; i++) {
                if (offset + i >= roomLights.size()) continue;
                if (lightPowerRects[i].contains(x, y)) return "light_pwr_" + i;
                if (lightDimRects[i].contains(x, y)) return "light_dim_" + i;
            }
            int pageCount = Math.max(1, (roomLights.size() + 3) / 4);
            int sceneSlots = pageCount > 1 ? 3 : 4;
            List<HueBridgeClient.SceneState> roomScenes = filteredScenesForSelectedGroup();
            for (int i = 0; i < sceneSlots; i++) {
                if (i < roomScenes.size() && sceneRects[i].contains(x, y)) return "scene_" + i;
            }
            if (pageCount > 1 && sceneRects[3].contains(x, y)) return "hue_page";
        } else if (activeTab == 2) {
            if (hdrLeftHit.contains(x, y)) return "hdr_cast_spk";
            if (hdrRightHit.contains(x, y)) return "hdr_cast_refresh";
            if (btnCastPrev.contains(x, y)) return "cast_prev";
            if (btnCastPlay.contains(x, y)) return "cast_play";
            if (btnCastNext.contains(x, y)) return "cast_next";
            if (btnCastStop.contains(x, y)) return "cast_stop";
            if (castVolBar.contains(x, y)) return "cast_vol";
            if (btnCastMute.contains(x, y)) return "cast_mute";
            for (int i = 0; i < 3; i++) {
                if (castPresetRects[i].contains(x, y)) return "cast_preset_" + i;
            }
        } else {
            if (hdrRightHit.contains(x, y)) return "hdr_sleep";
            for (int i = 0; i < 4; i++) {
                if (settingsSubRects[i].contains(x, y)) return "set_sub_" + i;
            }
            if (settingsSubTab == 0) {
                if (setR0Left.contains(x, y)) return "sys_days_toggle";
                if (setR0MidMinus.contains(x, y)) return "sys_ws_minus";
                if (setR0MidPlus.contains(x, y)) return "sys_ws_plus";
                if (setR0RightMinus.contains(x, y)) return "sys_we_minus";
                if (setR0RightPlus.contains(x, y)) return "sys_we_plus";
                if (setR1LeftMinus.contains(x, y)) return "sys_wt_minus";
                if (setR1LeftPlus.contains(x, y)) return "sys_wt_plus";
                if (setR1RightMinus.contains(x, y)) return "sys_ft_minus";
                if (setR1RightPlus.contains(x, y)) return "sys_ft_plus";
                if (setR2Left.contains(x, y)) return "sys_early_toggle";
                if (setR2Right.contains(x, y)) return "sys_win_toggle";
            } else if (settingsSubTab == 1) {
                if (setR0Left.contains(x, y)) return "sys_night_toggle";
                if (setR0MidMinus.contains(x, y)) return "sys_ns_minus";
                if (setR0MidPlus.contains(x, y)) return "sys_ns_plus";
                if (setR0RightMinus.contains(x, y)) return "sys_ne_minus";
                if (setR0RightPlus.contains(x, y)) return "sys_ne_plus";
                if (snap.proximitySensorPresent) {
                    if (setR2Left.contains(x, y)) return "sys_prox_toggle";
                    if (setR2Right.contains(x, y)) return "sys_sleep";
                } else {
                    if (setRows[2].contains(x, y)) return "sys_sleep";
                }
            } else if (settingsSubTab == 2) {
                if (setRows[1].contains(x, y) && !snap.bleSensors.isEmpty()) return "ble_row_0";
                if (setRows[2].contains(x, y)) {
                    if (!snap.boundBleMac.isEmpty()) return "ble_unbind";
                    if (snap.bleSensors.size() >= 2) return "ble_row_1";
                }
            } else {
                if (setOtaLeft.contains(x, y)) return "sys_ota";
                if (setOtaAuto.contains(x, y)) return "sys_ota_auto";
                if (setSysWifi.contains(x, y)) return "sys_wifi";
                if (setSysAdb.contains(x, y)) return "sys_adb";
                if (setTokenReveal.contains(x, y)) return "sys_token_reveal";
                if (setTokenRotate.contains(x, y)) return "sys_token_rotate";
            }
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
        if (id.startsWith("set_sub_")) {
            settingsSubTab = Integer.parseInt(id.substring(8));
            return;
        }
        if ("hdr_lights".equals(id)) {
            if (!snap.huePaired) {
                activeTab = 1;
            } else if (activeTab == 1) {
                HueBridgeClient.GroupState sel = resolveSelectedLightsGroup();
                if (sel != null) actions.onToggleHueGroup(sel.groupId, !sel.on);
                else actions.onQuickToggleRoomLights();
            } else {
                actions.onQuickToggleRoomLights();
            }
        } else if ("hdr_mode".equals(id)) {
            actions.onCycleMode();
        } else if ("hdr_sleep".equals(id) || "sys_sleep".equals(id)) {
            actions.onToggleSleep();
        } else if ("climate_minus".equals(id)) {
            actions.onDeltaTarget(-0.5);
        } else if ("climate_plus".equals(id)) {
            actions.onDeltaTarget(+0.5);
        } else if (id.startsWith("preset_")) {
            actions.onSelectPreset(presetNames[Integer.parseInt(id.substring(7))]);
        } else if ("hue_pair".equals(id)) {
            actions.onPairDiscoveredHue(selectedHueBridgeIp);
        } else if (id.startsWith("hue_bridge_")) {
            int idx = Integer.parseInt(id.substring(11));
            if (idx == 0) selectedHueBridgeIp = "";
            else if (idx - 1 < snap.discoveredHueBridges.size()) selectedHueBridgeIp = snap.discoveredHueBridges.get(idx - 1).ip;
        } else if ("hdr_hue_group".equals(id)) {
            if (snap.hueGroups.size() > 1) {
                hueGroupIdx = (resolveSelectedLightsGroupIndex() + 1) % snap.hueGroups.size();
                lightPage = 0;
            }
        } else if ("hdr_hue_temp".equals(id)) {
            colorTempIdx = (colorTempIdx + 1) % colorTempMireks.length;
            HueBridgeClient.GroupState sel = resolveSelectedLightsGroup();
            if (sel != null && sel.on) actions.onSetHueColorTemp(sel.groupId, colorTempMireks[colorTempIdx]);
        } else if (id.startsWith("light_pwr_")) {
            int slot = Integer.parseInt(id.substring(10));
            List<HueBridgeClient.LightState> roomLights = filteredLightsForSelectedGroup();
            int idx = lightPage * 4 + slot;
            if (idx < roomLights.size()) {
                HueBridgeClient.LightState l = roomLights.get(idx);
                actions.onToggleHueLight(l.id, !l.on);
            }
        } else if (id.startsWith("scene_")) {
            int idx = Integer.parseInt(id.substring(6));
            List<HueBridgeClient.SceneState> roomScenes = filteredScenesForSelectedGroup();
            if (idx < roomScenes.size()) actions.onRecallHueScene(roomScenes.get(idx).id);
        } else if ("hue_page".equals(id)) {
            int pageCount = Math.max(1, (filteredLightsForSelectedGroup().size() + 3) / 4);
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
        } else if ("hdr_cast_refresh".equals(id)) {
            actions.onRefreshCastSpeakers();
        } else if ("cast_play".equals(id)) {
            actions.onCastPlayPause();
        } else if ("cast_next".equals(id)) {
            actions.onCastNext();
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
        } else if ("sys_night_toggle".equals(id)) {
            actions.onToggleNightHours();
        } else if ("sys_ns_minus".equals(id)) {
            actions.onAdjustNightStart(-30);
        } else if ("sys_ns_plus".equals(id)) {
            actions.onAdjustNightStart(+30);
        } else if ("sys_ne_minus".equals(id)) {
            actions.onAdjustNightEnd(-30);
        } else if ("sys_ne_plus".equals(id)) {
            actions.onAdjustNightEnd(+30);
        } else if ("sys_days_toggle".equals(id)) {
            actions.onToggleWeekendWork();
        } else if ("sys_ws_minus".equals(id)) {
            actions.onAdjustWorkStart(-30);
        } else if ("sys_ws_plus".equals(id)) {
            actions.onAdjustWorkStart(+30);
        } else if ("sys_we_minus".equals(id)) {
            actions.onAdjustWorkEnd(-30);
        } else if ("sys_we_plus".equals(id)) {
            actions.onAdjustWorkEnd(+30);
        } else if ("sys_wt_minus".equals(id)) {
            actions.onAdjustWorkTarget(-0.5);
        } else if ("sys_wt_plus".equals(id)) {
            actions.onAdjustWorkTarget(+0.5);
        } else if ("sys_ft_minus".equals(id)) {
            actions.onAdjustFallbackTarget(-0.5);
        } else if ("sys_ft_plus".equals(id)) {
            actions.onAdjustFallbackTarget(+0.5);
        } else if ("sys_early_toggle".equals(id)) {
            actions.onToggleEarlyStart();
        } else if ("sys_win_toggle".equals(id)) {
            actions.onToggleOpenWindow();
        } else if ("sys_prox_toggle".equals(id)) {
            actions.onToggleProximityWake();
        } else if ("sys_wifi".equals(id)) {
            actions.onOpenWifiSettings();
        } else if ("sys_adb".equals(id)) {
            actions.onToggleAdbWifi();
        } else if ("sys_ota".equals(id)) {
            actions.onOtaButtonTap();
        } else if ("sys_ota_auto".equals(id)) {
            actions.onToggleAutoOta();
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

    // ---- Helpers & Minimal Crisp Vector Icons ----

    private static int humidityColor(double humPct) {
        if (humPct >= 40.0 && humPct <= 60.0) return COL_HEALTHY;
        if (humPct >= 30.0 && humPct < 70.0) return COL_AMBER;
        return COL_FAULT;
    }

    private int findPresetIndex(String preset) {
        for (int i = 0; i < presetNames.length; i++) {
            if (presetNames[i].equals(preset)) return i;
        }
        return -1;
    }

    private boolean hasVisibleFault() {
        String st = snap.decision.state;
        return snap.configCorrupt || snap.actuatorFault || snap.decision.overtempLatched
                || "sensor_fault".equals(st) || "failsafe".equals(st) || "max_runtime_pause".equals(st);
    }

    private String humanFaultOrState() {
        if (snap.configCorrupt) return "CONFIG FAULT · OFF";
        if (snap.actuatorFault) return "RELAY FAULT";
        if (snap.decision.overtempLatched) return "OVERHEAT CUTOFF";
        String s = snap.decision.state;
        if ("max_runtime_pause".equals(s)) return "4H SAFETY COOLDOWN";
        if ("failsafe".equals(s)) return "SENSOR LOST · 25% FAILSAFE";
        if ("sensor_fault".equals(s)) return "SENSOR FAULT · OFF";
        return s.toUpperCase(Locale.US);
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
        if (snap.roomName != null && !snap.roomName.trim().isEmpty()) {
            for (HueBridgeClient.GroupState g : groups) {
                if (snap.roomName.trim().equalsIgnoreCase(g.name)) return g;
            }
        }
        return groups.get(0);
    }

    private int resolveSelectedLightsGroupIndex() {
        List<HueBridgeClient.GroupState> groups = snap.hueGroups;
        if (groups.isEmpty()) return -1;
        if (hueGroupIdx >= 0 && hueGroupIdx < groups.size()) return hueGroupIdx;
        HueBridgeClient.GroupState primary = resolvePrimaryGroup();
        if (primary != null) {
            for (int i = 0; i < groups.size(); i++) {
                if (groups.get(i).groupId.equals(primary.groupId)) return i;
            }
        }
        return 0;
    }

    private HueBridgeClient.GroupState resolveSelectedLightsGroup() {
        int idx = resolveSelectedLightsGroupIndex();
        return idx >= 0 && idx < snap.hueGroups.size() ? snap.hueGroups.get(idx) : null;
    }

    private List<HueBridgeClient.LightState> filteredLightsForSelectedGroup() {
        HueBridgeClient.GroupState sel = resolveSelectedLightsGroup();
        if (sel == null || !sel.hasChildrenMetadata) return snap.hueLights;
        List<HueBridgeClient.LightState> out = new ArrayList<>();
        for (HueBridgeClient.LightState l : snap.hueLights) {
            if (sel.lightIds.contains(l.id)) out.add(l);
        }
        return out;
    }

    private List<HueBridgeClient.SceneState> filteredScenesForSelectedGroup() {
        HueBridgeClient.GroupState sel = resolveSelectedLightsGroup();
        if (sel == null || sel.resourceId.isEmpty()) return snap.hueScenes;
        boolean anyTagged = false;
        List<HueBridgeClient.SceneState> out = new ArrayList<>();
        for (HueBridgeClient.SceneState s : snap.hueScenes) {
            if (!s.groupRid.isEmpty()) anyTagged = true;
            if (sel.resourceId.equals(s.groupRid)) out.add(s);
        }
        return anyTagged ? out : snap.hueScenes;
    }

    private static String[] parsePresets(String csv) {
        if (csv == null || csv.trim().isEmpty()) return new String[0];
        String[] raw = csv.split(",");
        String[] out = new String[Math.min(3, raw.length)];
        for (int i = 0; i < out.length; i++) out[i] = raw[i].trim();
        return out;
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

    private void drawFlameIcon(Canvas c, float cx, float cy, float r, int col) {
        pFill.setStyle(Paint.Style.FILL);
        pFill.setColor(col);
        tmpPath.reset();
        tmpPath.moveTo(cx, cy - r);
        tmpPath.cubicTo(cx + r * 0.85f, cy - r * 0.25f, cx + r * 0.8f, cy + r * 0.75f, cx, cy + r);
        tmpPath.cubicTo(cx - r * 0.8f, cy + r * 0.75f, cx - r * 0.85f, cy - r * 0.25f, cx, cy - r);
        tmpPath.close();
        c.drawPath(tmpPath, pFill);
    }

    private void drawThermoIcon(Canvas c, float cx, float cy, float r, int col) {
        pStroke.setStyle(Paint.Style.STROKE);
        pStroke.setStrokeWidth(2.8f);
        pStroke.setColor(col);
        pFill.setStyle(Paint.Style.FILL);
        pFill.setColor(col);
        c.drawRoundRect(new RectF(cx - 4f, cy - r, cx + 4f, cy + r * 0.35f), 4f, 4f, pStroke);
        c.drawCircle(cx, cy + r * 0.55f, 6.2f, pFill);
    }

    private void drawBulbIcon(Canvas c, float cx, float cy, float r, int col, boolean filled) {
        pStroke.setStyle(Paint.Style.STROKE);
        pStroke.setStrokeWidth(2.6f);
        pStroke.setColor(col);
        if (filled) {
            pFill.setStyle(Paint.Style.FILL);
            pFill.setColor(col);
            c.drawCircle(cx, cy - r * 0.18f, r * 0.56f, pFill);
        } else {
            c.drawCircle(cx, cy - r * 0.18f, r * 0.56f, pStroke);
        }
        c.drawLine(cx - 5f, cy + r * 0.62f, cx + 5f, cy + r * 0.62f, pStroke);
        c.drawLine(cx - 3.5f, cy + r * 0.90f, cx + 3.5f, cy + r * 0.90f, pStroke);
    }

    private void drawMusicIcon(Canvas c, float cx, float cy, float r, int col) {
        pStroke.setStyle(Paint.Style.STROKE);
        pStroke.setStrokeWidth(2.8f);
        pStroke.setColor(col);
        pFill.setStyle(Paint.Style.FILL);
        pFill.setColor(col);
        c.drawCircle(cx - r * 0.45f, cy + r * 0.55f, 4.6f, pFill);
        c.drawCircle(cx + r * 0.45f, cy + r * 0.40f, 4.6f, pFill);
        c.drawLine(cx - r * 0.45f + 4f, cy + r * 0.50f, cx - r * 0.45f + 4f, cy - r * 0.65f, pStroke);
        c.drawLine(cx + r * 0.45f + 4f, cy + r * 0.35f, cx + r * 0.45f + 4f, cy - r * 0.80f, pStroke);
        c.drawLine(cx - r * 0.45f + 4f, cy - r * 0.65f, cx + r * 0.45f + 4f, cy - r * 0.80f, pStroke);
    }

    private void drawGearIcon(Canvas c, float cx, float cy, float r, int col) {
        pStroke.setStyle(Paint.Style.STROKE);
        pStroke.setStrokeWidth(2.8f);
        pStroke.setColor(col);
        c.drawCircle(cx, cy, r * 0.52f, pStroke);
        for (int i = 0; i < 6; i++) {
            double a = i * Math.PI / 3.0;
            c.drawLine(cx + (float) Math.cos(a) * r * 0.62f, cy + (float) Math.sin(a) * r * 0.62f,
                    cx + (float) Math.cos(a) * r, cy + (float) Math.sin(a) * r, pStroke);
        }
    }

    private void drawRefreshIcon(Canvas c, float cx, float cy, float r, int col) {
        pStroke.setStyle(Paint.Style.STROKE);
        pStroke.setStrokeCap(Paint.Cap.ROUND);
        pStroke.setStrokeWidth(2.8f);
        pStroke.setColor(col);
        c.drawArc(new RectF(cx - r, cy - r, cx + r, cy + r), -45f, 285f, false, pStroke);
        pFill.setStyle(Paint.Style.FILL);
        pFill.setColor(col);
        tmpPath.reset();
        tmpPath.moveTo(cx + r * 0.95f, cy - r * 0.85f);
        tmpPath.lineTo(cx + r * 0.95f, cy - r * 0.15f);
        tmpPath.lineTo(cx + r * 0.28f, cy - r * 0.30f);
        tmpPath.close();
        c.drawPath(tmpPath, pFill);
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
