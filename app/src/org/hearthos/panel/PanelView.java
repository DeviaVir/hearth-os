package org.hearthos.panel;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Rect;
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
import java.util.Objects;

/**
 * HearthOS — Dark-Glass 720x720 Canvas UI for Shelly Wall Display Gen 1 (X1).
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
        void onCycleHueMotionSensor();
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
        void onToggleMediaTabMode();
        void onCycleCamera();
        void onToggleCameraCropMode();
        void onRefreshCamera();
        void onDismissCameraRing();
        void onCameraTabVisibilityChanged(boolean visible);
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

    // Dial geometry (centered between top bar y=0..88 and segmented capsule y=492..560)
    private static final float DIAL_CX = 360f;
    private static final float DIAL_CY = 290f;
    private static final float DIAL_R = 152f;
    private static final float DIAL_START_DEG = 135f;
    private static final float DIAL_SWEEP_DEG = 270f;

    // Match ThermostatEngine.setTarget. Each quarter degree has one graduation.
    private static final float MIN_C = 5f, MAX_C = 30f;
    private static final int TICKS = 100;
    private final float[] tickLines = new float[(TICKS + 1) * 4];
    private final RectF scratch = new RectF();
    private final RectF tempChip = new RectF(302, 24, 418, 68);
    private final RectF bridgeCard = new RectF(44, 108, 676, 476);
    private final RectF volumeTrack = new RectF(80, 432, 474, 440);
    private final Typeface thin = Typeface.create("sans-serif-light", Typeface.NORMAL);
    private final char[] digits = new char[24];
    private final char[] ellipsized = new char[128];
    private final Date clockDate = new Date();
    private String clockLabel = "";
    private long clockMinute = -1;
    private String roomLabel, groupLabel, speakerLabel, humidityLabel, sleepLabel;
    private String bridgeLabel, bridgeCount, pairLabel, emptyLights, trackSubtitle;
    private String workLabel, fallbackLabel, earlyLabel, sensorTitle, sensorDetail;
    private String bleTitle, bleDetail, bleSecondTitle, bleSecondDetail;
    private String autoLabel, wifiDetail, adbLabel, mediaModeLabel, motionWakeLabel = "Off";
    private String camHeaderLabel = "Doorbell", camStatusLabel = "Idle", camHintLabel = "", camCropLabel = "Frame: Fill";
    private Bitmap cameraBitmap;
    private long lastCameraRingSeq = 0L;
    private boolean lastReportedCamVisible = false;
    private final Paint pBitmap = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Rect camSrcRect = new Rect();
    private final RectF camDstRect = new RectF();
    private final RectF camViewport = new RectF(36, 92, 684, 502);
    private final Path camClipPath = new Path();
    private final RectF camBtnRefresh = new RectF(36, 518, 240, 582);
    private final RectF camBtnCrop = new RectF(258, 518, 462, 582);
    private final RectF camBtnClose = new RectF(480, 518, 684, 582);
    private String[] musicLabels;
    private final String[] sceneLabels = new String[4];
    private final String[] tabIds = {"tab_0", "tab_1", "tab_2", "tab_3"};
    private final String[] presetIds = {"preset_0", "preset_1", "preset_2", "preset_3"};
    private final String[] sceneIds = {"scene_0", "scene_1", "scene_2", "scene_3"};
    private final String[] subIds = {"set_sub_0", "set_sub_1", "set_sub_2", "set_sub_3"};
    private final String[] castIds = {"cast_preset_0", "cast_preset_1", "cast_preset_2"};
    private final String[] powerIds = {"light_pwr_0", "light_pwr_1", "light_pwr_2", "light_pwr_3"};
    private final String[] bridgeIds = {"hue_bridge_0", "hue_bridge_1", "hue_bridge_2"};
    private HueBridgeClient.GroupState primaryGroup, selectedGroup;
    private List<HueBridgeClient.LightState> roomLights;
    private List<HueBridgeClient.SceneState> roomScenes;
    private int activeSceneIdx = -1;
    // Hue SSE carries light updates only. Keep the local selection until a scene refresh.
    private String selectedSceneId;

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
    private final RadialGradient playAura = new RadialGradient(308, 316, 92,
            0x99b7a2ff, 0x00b7a2ff, Shader.TileMode.CLAMP);
    private final RadialGradient lampGlow = new RadialGradient(48, 84, 252,
            0x54ff9828, 0x00ff9828, Shader.TileMode.CLAMP);

    // All animation state is local to the view. Never feed an interpolated value to control.
    private float animTargetC, animCurrentC, animHeatBlend;
    private final float[] animLightBri = new float[4];
    private final String[] lightIds = new String[4];
    private final Slide animPresetX = new Slide(), animSettingsSubX = new Slide();
    private final Slide animSceneX = new Slide(), animNavX = new Slide();
    private final String[] pressIds = {"climate_minus", "climate_plus", "cast_prev",
            "cast_play", "cast_next", "cast_stop"};
    private final float[] pressScale = {1, 1, 1, 1, 1, 1};
    private int rippleButton = -1, outgoingTab = -1;
    private long rippleStart, tabStart, lastFrame;
    private float rippleProgress, tabProgress, pulse, frameAlpha = 1f;
    private boolean needsNextFrame, ambientPending, resetMotion = true;
    private boolean screenOff;
    private boolean dialDragging;
    private float dialPreviewC;

    // Closed-form critically damped spring, including velocity when retargeted mid-slide.
    private static final class Slide {
        float x = -1f, velocity;

        boolean step(float goal, float dt, boolean snapNow) {
            if (snapNow || goal < 0 || x < 0 || (Math.abs(goal - x) < .25f && Math.abs(velocity) < .01f)) {
                x = goal;
                velocity = 0;
                return false;
            }
            float d = x - goal, k = velocity + .032f * d;
            float decay = (float) Math.exp(-.032f * dt);
            x = goal + (d + k * dt) * decay;
            velocity = (velocity - .032f * k * dt) * decay;
            return true;
        }
    }

    private final Runnable ambientFrame = new Runnable() {
        @Override public void run() {
            ambientPending = false;
            if (canAnimate() && ambientActive()) invalidate();
        }
    };

    // Owned strictly by Android UI thread
    private long lastSnapshotSeq = -1L;
    private ThermostatService.UiSnapshot snap = new ThermostatService.UiSnapshot(
            0L, "Room", "heat", "schedule",
            new ThermostatEngine.Decision(false, 21.0, null, "none", "initializing", false, false, false, false, false),
            Double.NaN, Double.NaN, Double.NaN, Float.NaN, Double.NaN,
            false, false, false, "127.0.0.1", "", "v" + OtaManager.CURRENT_VERSION + " · Tap to Check",
            false, "", Collections.<SharedNsdCoordinator.HueBridgeInfo>emptyList(),
            false, "", "Press link button on any Hue Bridge, then tap Pair",
            "", "",
            Collections.<HueBridgeClient.GroupState>emptyList(),
            Collections.<HueBridgeClient.LightState>emptyList(),
            Collections.<HueBridgeClient.SceneState>emptyList(),
            Collections.<HueBridgeClient.MotionSensorState>emptyList(),
            "",
            Collections.<BleBthomeScanner.DiscoveredSensor>emptyList(),
            CastClient.MediaSnapshot.disconnected("No Speaker", "", 8009),
            Collections.<CastClient.SpeakerInfo>emptyList(),
            "Chill Mix,Focus,Morning", "",
            true, "23:00", "07:09", false,
            "09:00", "18:00", 21.0, 19.0, false, 18.5, 16.0, 21.0, 0.60, true, true, true, false, true, true, false, 3,
            false, 0, 0, 0, 0, false,
            "audio", "Doorbell", 0, false, "fill", CameraStreamClient.CameraSnapshot.idle(), false, 0L);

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
            if (!canAnimate()) {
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
    private final RectF setTokenReveal = new RectF(44, 444, 336, 560);
    private final RectF setSysMediaMode = new RectF(350, 444, 506, 560);
    private final RectF setTokenRotate = new RectF(520, 444, 676, 560);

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
        pStroke.setStrokeCap(Paint.Cap.ROUND);
        initRects();
        for (int i = 0; i <= TICKS; i++) {
            double a = Math.toRadians(DIAL_START_DEG + DIAL_SWEEP_DEG * i / TICKS);
            float x = (float) Math.cos(a), y = (float) Math.sin(a);
            float outer = DIAL_R + (i % 4 == 0 ? 26f : 20f);
            tickLines[i * 4] = DIAL_CX + x * (DIAL_R + 14f);
            tickLines[i * 4 + 1] = DIAL_CY + y * (DIAL_R + 14f);
            tickLines[i * 4 + 2] = DIAL_CX + x * outer;
            tickLines[i * 4 + 3] = DIAL_CY + y * outer;
        }
        prepareSnapshot(null);
        prepareLights();
        prepareMusic();
        prepareCamera();
        prepareSettings();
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
        camClipPath.rewind();
        camClipPath.addRoundRect(camViewport, 28f, 28f, Path.Direction.CW);
    }

    public void postCameraFrame(final Bitmap frame, final CameraStreamClient.CameraSnapshot camSnap) {
        post(new Runnable() {
            @Override
            public void run() {
                cameraBitmap = frame;
                if (camSnap != null) {
                    camStatusLabel = formatCameraStatus(camSnap, snap.cameraRingActive);
                }
                if (activeTab == 2 && isCameraMode() && !snap.nightSleep && !screenOff && isShown()) {
                    invalidate();
                }
            }
        });
    }

    public void postSnapshot(final ThermostatService.UiSnapshot next) {
        if (next == null) return;
        post(new Runnable() {
            @Override
            public void run() {
                if (next.seq < lastSnapshotSeq) return;
                ThermostatService.UiSnapshot old = snap;
                lastSnapshotSeq = next.seq;
                snap = next;
                if (selectedSceneId != null && !old.hueScenes.equals(next.hueScenes)) selectedSceneId = null;
                if (old.nightSleep != next.nightSleep) {
                    stopMotion();
                    if (!next.nightSleep) activeTab = 0;
                    if (next.nightSleep) cameraBitmap = null;
                }
                boolean ringSwitch = next.cameraRingSeq != lastCameraRingSeq;
                if (ringSwitch) {
                    lastCameraRingSeq = next.cameraRingSeq;
                    if (next.cameraRingActive && "camera".equals(next.mediaTabMode) && !next.nightSleep) {
                        switchTab(2);
                    }
                }
                if (!"camera".equals(next.mediaTabMode)) {
                    cameraBitmap = null;
                }
                syncCameraTabVisibility();
                if (!draggingVolume) pendingVolume = next.mediaSnap.volumeLevel;
                long minute = clockMinute;
                boolean climateChanged = prepareSnapshot(old);
                boolean modeChanged = !old.mediaTabMode.equals(next.mediaTabMode);
                boolean changed = minute != clockMinute || old.nightSleep != next.nightSleep || modeChanged || ringSwitch;
                if (next.nightSleep || activeTab == 0) changed |= climateChanged;
                else if (activeTab == 1 && lightsChanged(old)) {
                    prepareLights();
                    changed = true;
                } else if (activeTab == 2) {
                    if ("camera".equals(next.mediaTabMode)) {
                        if (modeChanged || cameraChanged(old)) {
                            prepareCamera();
                            changed = true;
                        }
                    } else if (modeChanged || musicChanged(old)) {
                        prepareMusic();
                        changed = true;
                    }
                } else if (activeTab == 3 && (modeChanged || settingsChanged(old))) {
                    prepareSettings();
                    changed = true;
                }
                if (changed && !screenOff && isShown()) invalidate();
            }
        });
    }

    // Labels and filtered collections are prepared on data/selection changes, never during draw.
    private boolean prepareSnapshot(ThermostatService.UiSnapshot old) {
        long now = System.currentTimeMillis();
        boolean changed = old == null || old.nightSleep != snap.nightSleep || clockMinute != now / 60000L;
        if (clockMinute != now / 60000L) {
            clockMinute = now / 60000L;
            clockDate.setTime(now);
            clockLabel = clockFmt.format(clockDate);
        }
        ThermostatEngine.Decision d = snap.decision;
        ThermostatEngine.Decision prev = old == null ? null : old.decision;
        if (prev == null || prev.currentTempC == null || d.currentTempC == null
                || !d.activeSensor.equals(prev.activeSensor)) {
            animCurrentC = currentC();
        }
        if (prev == null || (prev.currentTempC == null) != (d.currentTempC == null)
                || (prev.currentTempC != null && Math.round(currentC() * 10) != Math.round(prev.currentTempC.floatValue() * 10))
                || !d.activeSensor.equals(prev.activeSensor)
                || !prev.state.equals(d.state) || prev.relayOn != d.relayOn
                || prev.overtempLatched != d.overtempLatched || prev.openWindowPaused != d.openWindowPaused
                || prev.earlyStartActive != d.earlyStartActive || prev.syncRideAlong != d.syncRideAlong
                || old.actuatorFault != snap.actuatorFault
                || old.maintenanceSafeOff != snap.maintenanceSafeOff
                || old.configCorrupt != snap.configCorrupt || !old.mode.equals(snap.mode)) changed = true;
        if (snap.nightSleep) {
            sleepLabel = hasVisibleFault() ? humanFaultOrState()
                    : d.openWindowPaused ? windowLabel() : "off".equals(d.state) ? "HEATING OFF"
                    : isHeating() ? "HEATING" : "cooling".equals(d.state) ? "COOLING"
                    : d.currentTempC == null ? "INITIALIZING" : "AT TARGET";
            return changed;
        }
        boolean wasOn = primaryGroup != null && primaryGroup.on;
        if (old == null || old.nightSleep || !old.hueGroups.equals(snap.hueGroups)
                || !Objects.equals(old.huePrimaryGroupId, snap.huePrimaryGroupId)
                || !Objects.equals(old.roomName, snap.roomName)) primaryGroup = resolvePrimaryGroup();
        if (old == null || old.nightSleep || !old.roomName.equals(snap.roomName) || !old.mode.equals(snap.mode)) {
            roomLabel = "off".equals(snap.mode) ? snap.roomName + " · OFF" : snap.roomName;
            changed = true;
        }
        if (old == null || old.nightSleep || Double.isNaN(old.humidityPct) != Double.isNaN(snap.humidityPct)
                || Math.round(old.humidityPct) != Math.round(snap.humidityPct)
                || humidityColor(old.humidityPct) != humidityColor(snap.humidityPct)) {
            humidityLabel = Double.isNaN(snap.humidityPct) ? "" : Math.round(snap.humidityPct) + "% Humidity";
            changed = true;
        }
        return changed || wasOn != (primaryGroup != null && primaryGroup.on)
                || prev.activeTargetC != d.activeTargetC || !old.preset.equals(snap.preset);
    }

    // The control tick publishes every five seconds, even if the visible page is identical.
    private boolean lightsChanged(ThermostatService.UiSnapshot old) {
        return old.huePaired != snap.huePaired || !Objects.equals(old.huePrimaryGroupId, snap.huePrimaryGroupId)
                || !Objects.equals(old.roomName, snap.roomName) || !old.hueGroups.equals(snap.hueGroups)
                || !old.hueLights.equals(snap.hueLights) || !old.hueScenes.equals(snap.hueScenes)
                || !old.discoveredHueBridges.equals(snap.discoveredHueBridges)
                || !old.discoveredHueIp.equals(snap.discoveredHueIp) || !old.huePairStatus.equals(snap.huePairStatus);
    }

    private boolean musicChanged(ThermostatService.UiSnapshot old) {
        CastClient.MediaSnapshot a = old.mediaSnap, b = snap.mediaSnap;
        return a.connected != b.connected || a.muted != b.muted || Float.compare(a.volumeLevel, b.volumeLevel) != 0
                || !Objects.equals(a.speakerName, b.speakerName) || !Objects.equals(a.title, b.title)
                || !a.artist.equals(b.artist) || !a.appName.equals(b.appName) || !Objects.equals(a.playerState, b.playerState)
                || old.castSpeakers.size() != snap.castSpeakers.size() || !Objects.equals(old.castPresets, snap.castPresets)
                || !old.musicActionStatus.equals(snap.musicActionStatus);
    }

    private boolean settingsChanged(ThermostatService.UiSnapshot old) {
        if (settingsSubTab == 0) {
            return old.weekendWorkEnabled != snap.weekendWorkEnabled || !old.workStart.equals(snap.workStart)
                    || !old.workEnd.equals(snap.workEnd) || old.workTargetC != snap.workTargetC
                    || old.fallbackTargetC != snap.fallbackTargetC || old.earlyStartEnabled != snap.earlyStartEnabled
                    || old.openWindowEnabled != snap.openWindowEnabled || old.learnedHeatRateCPerHr != snap.learnedHeatRateCPerHr;
        }
        if (settingsSubTab == 1) {
            return old.nightHoursEnabled != snap.nightHoursEnabled || !old.nightStart.equals(snap.nightStart)
                    || !old.nightEnd.equals(snap.nightEnd) || old.proximityWakeEnabled != snap.proximityWakeEnabled
                    || old.proximitySensorPresent != snap.proximitySensorPresent
                    || !old.hueMotionSensorId.equals(snap.hueMotionSensorId)
                    || old.hueMotionSensors.size() != snap.hueMotionSensors.size();
        }
        if (settingsSubTab == 2) {
            return !Objects.equals(old.decision.currentTempC, snap.decision.currentTempC)
                    || !old.decision.activeSensor.equals(snap.decision.activeSensor)
                    || Double.compare(old.humidityPct, snap.humidityPct) != 0
                    || Double.compare(old.sht3xCompC, snap.sht3xCompC) != 0 || Double.compare(old.cpuTempC, snap.cpuTempC) != 0
                    || !old.bleSensors.equals(snap.bleSensors) || !old.bleLastError.equals(snap.bleLastError)
                    || !old.boundBleMac.equals(snap.boundBleMac);
        }
        return !old.localIp.equals(snap.localIp) || !old.otaStatus.equals(snap.otaStatus)
                || old.otaUpdateReady != snap.otaUpdateReady || old.otaAutoCheck != snap.otaAutoCheck
                || old.otaCheckHour != snap.otaCheckHour || old.otaSilentCapable != snap.otaSilentCapable
                || old.adbWifiEnabled != snap.adbWifiEnabled || (old.adbWifiRemainingSec + 59) / 60 != (snap.adbWifiRemainingSec + 59) / 60
                || old.memTotalMb != snap.memTotalMb || old.memAvailableMb != snap.memAvailableMb
                || !Objects.equals(old.apiTokenFull, snap.apiTokenFull)
                || !old.mediaTabMode.equals(snap.mediaTabMode);
    }

    private boolean cameraChanged(ThermostatService.UiSnapshot old) {
        CameraStreamClient.CameraSnapshot a = old.cameraSnap, b = snap.cameraSnap;
        return !old.cameraName.equals(snap.cameraName) || old.cameraCount != snap.cameraCount
                || old.cameraConfigured != snap.cameraConfigured
                || !old.cameraCropMode.equals(snap.cameraCropMode) || old.cameraRingActive != snap.cameraRingActive
                || !old.localIp.equals(snap.localIp)
                || a.active != b.active || a.streaming != b.streaming
                || !a.mode.equals(b.mode) || !a.lastError.equals(b.lastError)
                || a.frameSeq != b.frameSeq;
    }

    private boolean isCameraMode() {
        return "camera".equals(snap.mediaTabMode);
    }

    private void syncCameraTabVisibility() {
        boolean vis = activeTab == 2 && !snap.nightSleep && isCameraMode();
        if (vis != lastReportedCamVisible) {
            lastReportedCamVisible = vis;
            actions.onCameraTabVisibilityChanged(vis);
        }
    }

    private static String formatCameraStatus(CameraStreamClient.CameraSnapshot cs, boolean ringActive) {
        if (ringActive) return "DOORBELL";
        if (cs == null) return "IDLE";
        if (cs.streaming) {
            if ("mjpeg".equals(cs.mode) && cs.fps >= 0.5f) {
                return String.format(Locale.US, "LIVE · %d fps", Math.max(1, Math.round(cs.fps)));
            }
            return "snapshot".equals(cs.mode) ? "LIVE · SNAP" : "LIVE";
        }
        if ("connecting".equals(cs.mode)) return "CONNECTING";
        if ("unconfigured".equals(cs.mode)) return "NOT SET";
        if ("error".equals(cs.mode)) return "OFFLINE";
        return "IDLE";
    }

    private void prepareCamera() {
        camHeaderLabel = snap.cameraCount > 1 ? snap.cameraName + " ▾" : snap.cameraName;
        camStatusLabel = formatCameraStatus(snap.cameraSnap, snap.cameraRingActive);
        camCropLabel = "fit".equals(snap.cameraCropMode) ? "Frame: Fit" : "Frame: Fill";
        if (!snap.cameraConfigured) {
            camHintLabel = "Discover HA cameras or add URL at http://" + snap.localIp + ":8021";
        } else if (snap.cameraSnap != null && !snap.cameraSnap.lastError.isEmpty()) {
            camHintLabel = snap.cameraSnap.lastError;
        } else if (snap.cameraSnap != null && snap.cameraSnap.streaming) {
            camHintLabel = "";
        } else {
            camHintLabel = "Connecting to " + snap.cameraName + "...";
        }
    }

    private void prepareLights() {
        selectedGroup = resolveSelectedLightsGroup();
        String name = selectedGroup == null ? "Lights" : selectedGroup.name;
        groupLabel = snap.hueGroups.size() > 1 ? name + " ▾" : name;
        emptyLights = selectedGroup == null ? "No lights found" : "No lights assigned to " + name;
        List<SharedNsdCoordinator.HueBridgeInfo> bridges = snap.discoveredHueBridges;
        bridgeLabel = bridges.isEmpty()
                ? (snap.discoveredHueIp.isEmpty() ? "Searching LAN (_hue._tcp.)..." : "Bridge: " + snap.discoveredHueIp)
                : (bridges.size() == 1 ? "Found Bridge: " + bridges.get(0).ip
                : "Found " + bridges.size() + " Bridges — Auto tries all");
        bridgeCount = "Auto (" + bridges.size() + ")";
        pairLabel = selectedHueBridgeIp.isEmpty() ? "Press Link Button → Auto-Pair"
                : "Press Button → Pair " + selectedHueBridgeIp;
        roomLights = filteredLightsForSelectedGroup();
        roomScenes = filteredScenesForSelectedGroup();
        int pages = Math.max(1, (roomLights.size() + 3) / 4);
        if (lightPage >= pages) lightPage = 0;
        activeSceneIdx = -1;
        for (int i = 0; i < 4; i++) {
            HueBridgeClient.LightState light = lightAt(i);
            if (light == null || !light.id.equals(lightIds[i])) {
                lightIds[i] = light == null ? null : light.id;
                animLightBri[i] = brightness(light);
            }
            if (pages > 1 && i == 3) sceneLabels[i] = (lightPage + 1) + " / " + pages;
            else if (i < roomScenes.size()) {
                HueBridgeClient.SceneState scene = roomScenes.get(i);
                sceneLabels[i] = scene.name;
                if (selectedSceneId == null ? scene.active : selectedSceneId.equals(scene.id)) activeSceneIdx = i;
            } else sceneLabels[i] = "";
        }
    }

    private void prepareMusic() {
        CastClient.MediaSnapshot ms = snap.mediaSnap;
        String spk = ms.speakerName == null || ms.speakerName.isEmpty() ? "Speaker" : ms.speakerName;
        speakerLabel = snap.castSpeakers.size() > 1 ? spk + " ▾" : spk;
        trackSubtitle = !snap.musicActionStatus.isEmpty() ? snap.musicActionStatus
                : !ms.artist.isEmpty() ? ms.artist + (ms.appName.isEmpty() ? "" : " · " + ms.appName)
                : playing() ? "Playing" : ms.connected ? "Tap Play to start music" : "Tap speaker name above to connect";
        musicLabels = parsePresets(snap.castPresets);
    }

    private void prepareSettings() {
        if (settingsSubTab == 0) {
            workLabel = String.format(Locale.US, "%.1f°", snap.workTargetC);
            fallbackLabel = String.format(Locale.US, "%.1f°", snap.fallbackTargetC);
            earlyLabel = snap.earlyStartEnabled
                    ? String.format(Locale.US, "ON · %.1f°/h learned", snap.learnedHeatRateCPerHr) : "OFF";
        } else if (settingsSubTab == 1) {
            String bound = snap.hueMotionSensorId;
            if (bound == null || bound.isEmpty()) {
                motionWakeLabel = "OFF · Tap to pick";
            } else {
                String found = "Bound";
                for (HueBridgeClient.MotionSensorState ms : snap.hueMotionSensors) {
                    if (ms.id.equals(bound)) {
                        found = ms.name;
                        break;
                    }
                }
                motionWakeLabel = found;
            }
        } else if (settingsSubTab == 2) {
            ThermostatEngine.Decision d = snap.decision;
            sensorTitle = "Active: " + humanSensorName(d.activeSensor);
            String cur = d.currentTempC == null ? "No reading" : String.format(Locale.US, "%.1f °C", d.currentTempC);
            String rh = Double.isNaN(snap.humidityPct) ? "" : " · " + humidityLabel;
            sensorDetail = cur + rh + (Double.isNaN(snap.sht3xCompC) ? ""
                    : String.format(Locale.US, " · SHT %.1f° · CPU %s", snap.sht3xCompC,
                    Double.isNaN(snap.cpuTempC) ? "--" : Math.round(snap.cpuTempC) + "°"));
            List<BleBthomeScanner.DiscoveredSensor> ble = snap.bleSensors;
            boolean bound = !snap.boundBleMac.isEmpty();
            if (ble.isEmpty()) {
                bleTitle = "Shelly BLU H&T (BLE)";
                bleDetail = !snap.bleLastError.isEmpty() ? snap.bleLastError
                        : bound ? "Waiting for " + snap.boundBleMac : "Scanning passive BTHome v2 (0xFCD2)...";
            } else {
                BleBthomeScanner.DiscoveredSensor b = ble.get(0);
                bleTitle = (b.mac.equalsIgnoreCase(snap.boundBleMac) ? "BOUND · " : "") + "Shelly BLU H&T (" + b.mac + ")";
                bleDetail = String.format(Locale.US, "%.1f °C · %.0f%% Humidity · Bat %d%% · %d dBm",
                        b.temperatureC, b.humidityPct, b.batteryPct, b.rssi);
            }
            if (bound) bleSecondDetail = "Bound: " + snap.boundBleMac;
            else if (ble.size() > 1) {
                BleBthomeScanner.DiscoveredSensor b = ble.get(1);
                bleSecondTitle = "Shelly BLU H&T (" + b.mac + ")";
                bleSecondDetail = String.format(Locale.US, "%.1f °C · %.0f%% Humidity · Bat %d%%",
                        b.temperatureC, b.humidityPct, b.batteryPct);
            }
        } else if (settingsSubTab == 3) {
            autoLabel = !snap.otaAutoCheck ? "OFF" : String.format(Locale.US,
                    snap.otaSilentCapable ? "%02d:00 Silent" : "%02d:00 Check", snap.otaCheckHour);
            String ram = snap.memTotalMb > 0 ? " · " + snap.memAvailableMb + "/" + snap.memTotalMb + "M free" : "";
            wifiDetail = "IP " + snap.localIp + ram + " · v" + OtaManager.CURRENT_VERSION;
            adbLabel = !snap.adbWifiEnabled ? "OFF" : snap.adbWifiRemainingSec > 0
                    ? "ON · " + Math.max(1, (snap.adbWifiRemainingSec + 59) / 60) + "m" : "ON :5555";
            mediaModeLabel = isCameraMode() ? "Video" : "Audio";
        }
    }

    @Override protected void onDetachedFromWindow() {
        stopMotion();
        super.onDetachedFromWindow();
    }

    @Override public void onVisibilityAggregated(boolean visible) {
        super.onVisibilityAggregated(visible);
        if (!visible) stopMotion();
        else invalidate();
    }

    @Override public void onScreenStateChanged(int state) {
        super.onScreenStateChanged(state);
        screenOff = state == SCREEN_STATE_OFF;
        if (screenOff) stopMotion();
        else invalidate();
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (!focused) stopMotion();
        else invalidate();
    }

    private void stopMotion() {
        cancelAllGestures();
        removeCallbacks(ambientFrame);
        ambientPending = false;
        outgoingTab = rippleButton = -1;
        resetMotion = true;
        clearConfirmations();
    }

    private boolean canAnimate() {
        return !screenOff && !snap.nightSleep && isShown() && hasWindowFocus() && getWindowVisibility() == VISIBLE;
    }

    private boolean playing() { return "PLAYING".equals(snap.mediaSnap.playerState); }

    private boolean isHeating() {
        return snap.decision.relayOn && !snap.maintenanceSafeOff && !hasVisibleFault()
                && !snap.decision.openWindowPaused && !"cooling".equals(snap.decision.state);
    }

    private boolean ambientActive() {
        return (activeTab == 0 && isHeating())
                || (activeTab == 2 && !isCameraMode() && playing())
                || (activeTab == 2 && isCameraMode() && snap.cameraRingActive);
    }

    private float currentC() {
        return snap.decision.currentTempC == null ? 0f : snap.decision.currentTempC.floatValue();
    }

    private HueBridgeClient.LightState lightAt(int slot) {
        int idx = lightPage * 4 + slot;
        return idx < roomLights.size() ? roomLights.get(idx) : null;
    }

    private float brightness(HueBridgeClient.LightState light) {
        if (light == null) return 0f;
        if (lightDragActivated && light.id.equals(draggingLightId)) return draggingLightPct;
        return light.on && Float.isFinite(light.brightness) ? Math.min(100f, Math.max(1f, light.brightness)) : 0f;
    }

    private float glide(float value, float goal, float decay, float epsilon) {
        float residual = (value - goal) * decay;
        if (!Float.isFinite(residual) || Math.abs(residual) <= epsilon) return goal;
        needsNextFrame = true;
        return goal + residual;
    }

    private void stepMotion(long now, boolean awake) {
        float dt = Math.min(50L, Math.max(1L, now - lastFrame));
        lastFrame = now;
        boolean reset = resetMotion || !awake;
        resetMotion = !awake;
        needsNextFrame = false;
        float decay = reset ? 0 : (float) Math.exp(-dt / 52f);
        float slow = reset ? 0 : (float) Math.exp(-dt / 105f);
        float climate = activeTab == 0 ? slow : 0f;
        float target = dialDragging ? dialPreviewC : (float) snap.decision.activeTargetC;
        animTargetC = glide(animTargetC, target, activeTab != 0 || dialDragging ? 0 : decay, .008f);
        animCurrentC = glide(animCurrentC, Math.round(currentC() * 10) * .1f, hasVisibleFault() ? 0f : climate, .02f);
        animHeatBlend = glide(animHeatBlend, isHeating() ? 1f : 0f, climate, .005f);
        int preset = findPresetIndex(snap.preset);
        needsNextFrame |= animPresetX.step(preset < 0 ? -1 : presetRects[preset].centerX(), dt, reset || activeTab != 0);
        needsNextFrame |= animSettingsSubX.step(settingsSubRects[settingsSubTab].centerX(), dt, reset || activeTab != 3);
        needsNextFrame |= animNavX.step(tabRects[activeTab].centerX(), dt, reset);
        if (activeTab == 1 && snap.huePaired) {
            needsNextFrame |= animSceneX.step(activeSceneIdx < 0 ? -1 : sceneRects[activeSceneIdx].centerX(), dt, reset);
            for (int i = 0; i < 4; i++) {
                animLightBri[i] = glide(animLightBri[i], brightness(lightAt(i)), decay, .15f);
            }
        }
        for (int i = 0; i < pressIds.length; i++) {
            float goal = pressIds[i].equals(downTarget) ? .93f : 1f;
            pressScale[i] = glide(pressScale[i], goal, decay, .001f);
        }
        if (rippleButton >= 0) {
            rippleProgress = (now - rippleStart) / 260f;
            if (rippleProgress >= 1f || reset || activeTab != 0) rippleButton = -1;
            else needsNextFrame = true;
        }
        if (outgoingTab >= 0) {
            float t = Math.max(0, 1f - (now - tabStart) / 180f);
            tabProgress = 1f - t * t * t;
            if (t <= 0 || reset) outgoingTab = -1;
            else needsNextFrame = true;
        }
        pulse = awake && activeTab == 0 && isHeating() ? (float) Math.sin(now * .00165) : 0f;
    }

    @Override protected void onDraw(Canvas c) {
        super.onDraw(c);
        c.save();
        c.scale(getWidth() / 720f, getHeight() / 720f);
        if (snap.nightSleep) {
            drawAmbientSleep(c);
            c.restore();
            return;
        }

        boolean awake = canAnimate();
        stepMotion(SystemClock.uptimeMillis(), awake);
        c.drawColor(COL_BG);
        // Fade paint alpha directly. No full-size bitmap or offscreen layer for either tab.
        if (outgoingTab >= 0) {
            drawAtmosphericBackground(c, outgoingTab, 1f);
            drawAtmosphericBackground(c, activeTab, tabProgress);
            drawPage(c, outgoingTab, 1f - tabProgress, -10f * tabProgress);
            drawPage(c, activeTab, tabProgress, 10f * (1f - tabProgress));
        } else {
            drawAtmosphericBackground(c, activeTab, 1f);
            drawPage(c, activeTab, 1f, 0f);
        }
        drawMinimalBottomNav(c);
        c.restore();

        if (!awake) return;
        if (needsNextFrame) postInvalidateOnAnimation();
        else if (!ambientPending && ambientActive()) {
            ambientPending = true;
            postDelayed(ambientFrame, 42L);
        }
    }

    private void drawPage(Canvas c, int tab, float alpha, float dy) {
        if (alpha <= 0f) return;
        frameAlpha = alpha;
        c.save();
        c.translate(0, dy);
        drawMinimalHeader(c, tab);
        if (tab == 0) drawClimateTab(c);
        else if (tab == 1) drawLightsTab(c);
        else if (tab == 2) {
            if (isCameraMode()) drawCameraTab(c);
            else drawMusicTab(c);
        } else drawSettingsTab(c);
        c.restore();
        frameAlpha = 1f;
    }

    private void color(Paint paint, int argb) {
        paint.setColor(frameAlpha == 1f ? argb : (argb & 0xffffff) | (Math.round((argb >>> 24) * frameAlpha) << 24));
    }

    // ---- Atmospheric Background Glow ----

    private void drawAtmosphericBackground(Canvas c, int tab, float alpha) {
        Shader base = glowIdle;
        float heat = 0f;
        if (tab == 0) {
            if (hasVisibleFault()) base = glowFault;
            else if (snap.decision.openWindowPaused) base = glowWindow;
            else heat = animHeatBlend * (.96f + .04f * pulse);
        } else if (tab == 1 && selectedGroup != null && selectedGroup.on) base = glowLightsOn;
        else if (tab == 2 && !isCameraMode() && playing()) base = glowMusicPlaying;
        else if (tab == 2 && isCameraMode() && snap.cameraRingActive) base = glowLightsOn;
        // Avoid a second full-panel gradient throughout steady heating.
        if (heat == 0f || animHeatBlend < 1f) {
            pGlow.setAlpha(Math.round(255 * alpha));
            pGlow.setShader(base);
            c.drawRect(0, 0, 720, 598, pGlow);
        }
        if (heat > 0) {
            pGlow.setAlpha(Math.round(255 * alpha * heat));
            pGlow.setShader(glowHeat);
            c.drawRect(0, 0, 720, 598, pGlow);
        }
        pGlow.setShader(null);
    }

    // Write digits straight into reusable Canvas input. Returns the first occupied index.
    private int number(int value, boolean degrees) {
        int i = digits.length;
        digits[--i] = degrees ? '°' : '%';
        int n = Math.abs(value);
        if (degrees) {
            digits[--i] = (char) ('0' + n % 10);
            digits[--i] = '.';
            n /= 10;
        }
        do {
            digits[--i] = (char) ('0' + n % 10);
            n /= 10;
        } while (n > 0);
        if (value < 0) digits[--i] = '−';
        return i;
    }

    private void drawReading(Canvas c, float x, float y, float temp) {
        if (snap.decision.currentTempC == null) {
            c.drawText("--.-°", x, y, pText);
            return;
        }
        int i = number(Math.round(temp * 10), true);
        float w = pText.measureText(digits, i, digits.length - i);
        if (w > 264f) pText.setTextSize(pText.getTextSize() * 264f / w);
        c.drawText(digits, i, digits.length - i, x, y, pText);
    }

    private void drawAmbientSleep(Canvas c) {
        c.drawColor(0xff040506);
        int idx = (int) (clockMinute % SLEEP_SHIFTS.length);
        float cx = 360f + SLEEP_SHIFTS[idx][0], sy = SLEEP_SHIFTS[idx][1];
        pText.setTextAlign(Paint.Align.CENTER);
        pText.setFakeBoldText(false);
        pText.setTypeface(thin);
        color(pText, COL_AMBIENT_TEXT);
        pText.setTextSize(152f);
        c.drawText(clockLabel, cx, 318f + sy, pText);
        color(pFill, COL_AMBIENT_SUB);
        c.drawRect(cx - 78, 355 + sy, cx + 78, 356 + sy, pFill);
        pText.setTextSize(64f);
        drawReading(c, cx, 434 + sy, currentC());
        pText.setTypeface(Typeface.SANS_SERIF);
        boolean fault = hasVisibleFault();
        color(pText, fault ? COL_FAULT : COL_AMBIENT_TEXT);
        pText.setFakeBoldText(fault);
        pText.setTextSize(fault ? 32f : 20f);
        if (isHeating()) {
            color(pFill, COL_AMBIENT_TEXT);
            c.drawCircle(cx - pText.measureText(sleepLabel) / 2f - 14f, 470f + sy, 4f, pFill);
        }
        c.drawText(sleepLabel, cx, 477f + sy, pText);
        pText.setFakeBoldText(false);
        color(pText, COL_AMBIENT_SUB);
        pText.setTextSize(22f);
        c.drawText("Tap to wake", cx, 648f + sy, pText);
    }

    // ---- Borderless Minimal Top Header (y=0..88) ----

    private void drawMinimalHeader(Canvas c, int tab) {
        if (tab == 0) {
            // Left: Room Name (+ subtle OFF tag only when mode is OFF)
            pText.setTextAlign(Paint.Align.LEFT);
            pText.setFakeBoldText(true);
            pText.setTextSize(28f);
            color(pText, "hdr_mode".equals(downTarget) ? COL_AMBER : COL_TEXT);
            drawFit(c, roomLabel, 240f, 36f, 56f);

            // Center: Clock
            pText.setTextAlign(Paint.Align.CENTER);
            pText.setFakeBoldText(true);
            pText.setTextSize(26f);
            color(pText, COL_TEXT);
            c.drawText(clockLabel, 360f, 56f, pText);

            // Right: Single minimalist Room Lights Bulb icon
            HueBridgeClient.GroupState grp = primaryGroup;
            boolean on = grp != null && grp.on;
            boolean pressed = "hdr_lights".equals(downTarget);
            if (pressed || on) {
                pFill.setStyle(Paint.Style.FILL);
                color(pFill, pressed ? 0x44FFA640 : 0x24FFA640);
                c.drawCircle(666f, 46f, 28f, pFill);
            }
            drawBulbIcon(c, 666f, 46f, 18f, (on || pressed) ? COL_AMBER : COL_TEXT_SUB, on);
        } else if (tab == 1) {
            HueBridgeClient.GroupState sel = selectedGroup;
            pText.setTextAlign(Paint.Align.LEFT);
            pText.setFakeBoldText(true);
            pText.setTextSize(28f);
            color(pText, "hdr_hue_group".equals(downTarget) ? COL_AMBER : COL_TEXT);
            drawFit(c, groupLabel, 245f, 36f, 56f);

            if (snap.huePaired) {
                boolean ctDown = "hdr_hue_temp".equals(downTarget);
                drawPill(c, tempChip, 22f,
                        ctDown ? COL_GLASS_PRESSED : COL_GLASS_SOFT, COL_GLASS_RIM, 1f);
                pText.setTextAlign(Paint.Align.CENTER);
                pText.setFakeBoldText(true);
                pText.setTextSize(22f);
                color(pText, COL_AMBER);
                c.drawText(colorTempLabels[colorTempIdx], 360f, 54f, pText);

                boolean on = sel != null && sel.on;
                boolean pressed = "hdr_lights".equals(downTarget);
                if (pressed || on) {
                    pFill.setStyle(Paint.Style.FILL);
                    color(pFill, pressed ? 0x44FFA640 : 0x24FFA640);
                    c.drawCircle(666f, 46f, 28f, pFill);
                }
                drawBulbIcon(c, 666f, 46f, 18f, (on || pressed) ? COL_AMBER : COL_TEXT_SUB, on);
            } else {
                pText.setTextAlign(Paint.Align.CENTER);
                pText.setFakeBoldText(true);
                pText.setTextSize(26f);
                color(pText, COL_TEXT);
                c.drawText(clockLabel, 360f, 56f, pText);
            }
        } else if (tab == 2) {
            if (isCameraMode()) {
                boolean live = snap.cameraSnap != null && snap.cameraSnap.streaming;
                int dotCol = snap.cameraRingActive ? COL_AMBER : (live ? COL_HEALTHY : COL_MUTED);
                pFill.setStyle(Paint.Style.FILL);
                color(pFill, dotCol);
                c.drawCircle(42f, 47f, 5f, pFill);

                pText.setTextAlign(Paint.Align.LEFT);
                pText.setFakeBoldText(true);
                pText.setTextSize(26f);
                color(pText, (snap.cameraRingActive || "hdr_cam_switch".equals(downTarget)) ? COL_AMBER : COL_TEXT);
                drawFit(c, camHeaderLabel, 232f, 58f, 56f);

                pText.setTextAlign(Paint.Align.CENTER);
                pText.setTextSize(26f);
                color(pText, COL_TEXT);
                c.drawText(clockLabel, 360f, 56f, pText);

                boolean refDown = "cam_refresh".equals(downTarget);
                if (refDown) {
                    color(pFill, COL_GLASS_PRESSED);
                    c.drawCircle(666f, 46f, 28f, pFill);
                }
                drawRefreshIcon(c, 666f, 46f, 16f, refDown ? COL_AMBER : COL_TEXT_SUB);
            } else {
                CastClient.MediaSnapshot ms = snap.mediaSnap;
                pFill.setStyle(Paint.Style.FILL);
                color(pFill, ms.connected ? COL_HEALTHY : COL_MUTED);
                c.drawCircle(42f, 47f, 5f, pFill);

                pText.setTextAlign(Paint.Align.LEFT);
                pText.setFakeBoldText(true);
                pText.setTextSize(26f);
                color(pText, "hdr_cast_spk".equals(downTarget) ? COL_AMBER : COL_TEXT);
                drawFit(c, speakerLabel, 232f, 58f, 56f);

                pText.setTextAlign(Paint.Align.CENTER);
                pText.setTextSize(26f);
                color(pText, COL_TEXT);
                c.drawText(clockLabel, 360f, 56f, pText);

                boolean refDown = "hdr_cast_refresh".equals(downTarget);
                if (refDown) {
                    color(pFill, COL_GLASS_PRESSED);
                    c.drawCircle(666f, 46f, 28f, pFill);
                }
                drawRefreshIcon(c, 666f, 46f, 16f, refDown ? COL_AMBER : COL_TEXT_SUB);
            }
        } else {
            // Settings Header: Settings (left) · Clock (center) · Moon Sleep icon (right)
            pText.setTextAlign(Paint.Align.LEFT);
            pText.setFakeBoldText(true);
            pText.setTextSize(28f);
            color(pText, COL_TEXT);
            c.drawText("Settings", 36f, 56f, pText);

            pText.setTextAlign(Paint.Align.CENTER);
            pText.setTextSize(26f);
            color(pText, COL_TEXT);
            c.drawText(clockLabel, 360f, 56f, pText);

            boolean sleepDown = "hdr_sleep".equals(downTarget);
            if (sleepDown) {
                pFill.setStyle(Paint.Style.FILL);
                color(pFill, COL_GLASS_PRESSED);
                c.drawCircle(666f, 46f, 28f, pFill);
            }
            drawMoonIcon(c, 666f, 46f, 15f, sleepDown ? COL_AMBER : COL_TEXT_SUB);
        }
    }

    // ---- Tab 0: Climate (Minimal Luminous Dial + Floating Glass +/- + Unified Segmented Capsule) ----

    private static int opacity(int col, float alpha) {
        return (col & 0xffffff) | (Math.round(255f * alpha) << 24);
    }

    private void drawClimateTab(Canvas c) {
        ThermostatEngine.Decision d = snap.decision;
        boolean fault = hasVisibleFault();
        float heat = fault || d.openWindowPaused ? 0f : animHeatBlend;
        int accent = fault ? COL_FAULT : d.openWindowPaused ? COL_ICE : COL_COOL_ARC;
        float fraction = Math.max(0, Math.min(1, (animTargetC - MIN_C) / (MAX_C - MIN_C)));
        float sweep = DIAL_SWEEP_DEG * fraction;

        pStroke.setStyle(Paint.Style.STROKE);
        pStroke.setStrokeCap(Paint.Cap.ROUND);
        pStroke.setStrokeWidth(1.5f);
        int lit = (1 + (int) (fraction * TICKS)) * 4;
        color(pStroke, 0x567d8799);
        if (lit < tickLines.length) c.drawLines(tickLines, lit, tickLines.length - lit, pStroke);
        color(pStroke, opacity(accent, .85f));
        c.drawLines(tickLines, 0, lit, pStroke);
        if (heat > 0) {
            color(pStroke, opacity(COL_HEAT_GOLD, heat));
            c.drawLines(tickLines, 0, lit, pStroke);
        }
        float width = fault ? 10f : 8f + heat * 3f;
        pStroke.setStrokeWidth(width);
        color(pStroke, fault ? 0xff4d1e22 : COL_COOL_TRACK);
        c.drawArc(dialArcRect, DIAL_START_DEG, DIAL_SWEEP_DEG, false, pStroke);
        if (heat > 0f) {
            color(pStroke, opacity(COL_HEAT_TRACK, heat));
            c.drawArc(dialArcRect, DIAL_START_DEG, DIAL_SWEEP_DEG, false, pStroke);
            pStroke.setStrokeWidth(24f);
            color(pStroke, opacity(COL_HEAT_ORANGE, heat * (.14f + .025f * pulse)));
            c.drawArc(dialArcRect, DIAL_START_DEG, sweep, false, pStroke);
        }
        pStroke.setStrokeWidth(width);
        color(pStroke, accent);
        c.drawArc(dialArcRect, DIAL_START_DEG, sweep, false, pStroke);
        if (heat > 0) {
            color(pStroke, opacity(Color.WHITE, heat));
            pStroke.setShader(heatArcGrad);
            c.drawArc(dialArcRect, DIAL_START_DEG, sweep, false, pStroke);
            pStroke.setShader(null);
        }
        double angle = Math.toRadians(DIAL_START_DEG + sweep);
        float x = DIAL_CX + DIAL_R * (float) Math.cos(angle);
        float y = DIAL_CY + DIAL_R * (float) Math.sin(angle);
        float knob = dialDragging ? 13f : 9f;
        int tint = heat > .5f ? COL_HEAT_GOLD : accent;
        color(pFill, opacity(tint, .13f));
        c.drawCircle(x, y, knob + 13, pFill);
        color(pFill, opacity(tint, .38f));
        c.drawCircle(x, y, knob + 6, pFill);
        color(pFill, COL_PILL_WHITE);
        c.drawCircle(x, y, knob, pFill);
        if (dialDragging) {
            pStroke.setStrokeWidth(2f);
            color(pStroke, COL_PILL_WHITE);
            c.drawCircle(x, y, knob + 10, pStroke);
        }

        pText.setTextAlign(Paint.Align.CENTER);
        pText.setFakeBoldText(false);
        pText.setTypeface(thin);
        pText.setTextSize(104f);
        color(pText, COL_TEXT);
        drawReading(c, DIAL_CX, 300f, animCurrentC);
        pText.setTypeface(Typeface.SANS_SERIF);
        drawStatus(c, fault);

        if (!humidityLabel.isEmpty()) {
            pText.setFakeBoldText(false);
            pText.setTextSize(19f);
            int col = humidityColor(snap.humidityPct);
            color(pFill, col);
            c.drawCircle(DIAL_CX - pText.measureText(humidityLabel) / 2f - 7f, 380f, 4f, pFill);
            color(pText, col);
            c.drawText(humidityLabel, DIAL_CX + 7f, 387f, pText);
        }
        if (dialDragging) {
            // Keep the actual reading and protection messages visible during preview.
            int i = number(Math.round(dialPreviewC * 10), true);
            scratch.set(301, 404, 419, 452);
            drawPill(c, scratch, 24, COL_PILL_WHITE, 0, 0);
            pText.setTextSize(28f);
            color(pText, COL_PILL_DARK_TEXT);
            c.drawText(digits, i, digits.length - i, 360, 438, pText);
        }
        drawFloatingCircleButton(c, 102f, DIAL_CY, 44f, "−", 0);
        drawFloatingCircleButton(c, 618f, DIAL_CY, 44f, "+", 1);
        drawSegmentedCapsule(c, bottomCapsule, presetRects, presetLabels, animPresetX.x, presetIds);
    }

    private String windowLabel() {
        return snap.decision.relayOn ? "WINDOW · PAUSE PENDING" : "OPEN WINDOW · PAUSED";
    }

    private void drawStatus(Canvas c, boolean fault) {
        ThermostatEngine.Decision d = snap.decision;
        boolean heating = isHeating();
        boolean showTarget = true;
        String label;
        int col = COL_TEXT_SUB;
        if (fault) {
            label = humanFaultOrState();
            col = COL_FAULT;
            showTarget = false;
        } else if (d.openWindowPaused) {
            label = windowLabel();
            col = COL_ICE;
            showTarget = false;
        } else if ("off".equals(d.state) || d.currentTempC == null) {
            label = "off".equals(d.state) ? "HEATING OFF" : "INITIALIZING";
            showTarget = false;
        } else if ("cooling".equals(d.state)) {
            label = "COOLING TO ";
            col = COL_ICE;
        } else if (heating || d.earlyStartActive) {
            label = "frost_protect".equals(d.state) ? "FROST · "
                    : d.syncRideAlong ? "SYNC HEATING TO "
                    : d.earlyStartActive ? (heating ? "PREHEATING TO " : "EARLY START · ")
                    : "HEATING TO ";
            col = COL_HEAT_GOLD;
        } else label = "manual".equals(snap.preset) ? "MANUAL · " : "AT TARGET · ";

        pText.setFakeBoldText(true);
        pText.setTextSize(19f);
        int i = number((int) Math.round(d.activeTargetC * 10), true);
        float icon = heating ? 23f : 0f;
        float w = pText.measureText(label) + (showTarget ? pText.measureText(digits, i, digits.length - i) : 0);
        if (w + icon > 244f) {
            pText.setTextSize(19f * (244f - icon) / w);
            w = 244f - icon;
        }
        float left = DIAL_CX - (w + icon) / 2;
        scratch.set(left - 12, 321, 2 * DIAL_CX - left + 12, 357);
        drawPill(c, scratch, 18, fault ? COL_FAULT_BG : 0x6608090e, opacity(col, .26f), 1f);
        if (heating) drawFlameIcon(c, left + 9f, 339f, 11f + pulse, COL_HEAT_ORANGE);
        color(pText, col);
        pText.setTextAlign(Paint.Align.LEFT);
        c.drawText(label, left + icon, 346f, pText);
        if (showTarget) c.drawText(digits, i, digits.length - i, left + icon + pText.measureText(label), 346f, pText);
        pText.setTextAlign(Paint.Align.CENTER);
    }

    // ---- Tab 1: Lights (Minimal Glass Room Cards + Unified Scene Capsule) ----

    private void drawLightsTab(Canvas c) {
        if (!snap.huePaired) {
            drawPill(c, bridgeCard, 30f, COL_GLASS_SOFT, COL_GLASS_RIM, 1f);
            pText.setTextAlign(Paint.Align.CENTER);
            pText.setFakeBoldText(true);
            pText.setTextSize(32f);
            color(pText, COL_TEXT);
            c.drawText("Philips Hue Bridge v2", 360f, 174f, pText);
            pText.setFakeBoldText(false);
            pText.setTextSize(22f);
            color(pText, COL_TEXT_SUB);
            List<SharedNsdCoordinator.HueBridgeInfo> bridges = snap.discoveredHueBridges;
            drawFit(c, bridgeLabel, 590f, 360f, 214f);
            color(pText, COL_AMBER);
            drawFit(c, snap.huePairStatus, 590f, 360f, 250f);

            if (!bridges.isEmpty()) {
                int chipCount = Math.min(2, bridges.size()) + 1;
                for (int i = 0; i < chipCount; i++) {
                    String chipIp = (i == 0) ? "" : bridges.get(i - 1).ip;
                    String chipLabel = (i == 0) ? bridgeCount : chipIp;
                    boolean sel = chipIp.equals(selectedHueBridgeIp);
                    boolean down = bridgeIds[i].equals(downTarget);
                    drawPill(c, hueBridgeChips[i], 30f,
                            (sel || down) ? COL_PILL_WHITE : COL_GLASS,
                            COL_GLASS_RIM, sel ? 0f : 1f);
                    pText.setFakeBoldText(sel || down);
                    pText.setTextSize(20f);
                    color(pText, (sel || down) ? COL_PILL_DARK_TEXT : COL_TEXT_SUB);
                    drawFit(c, chipLabel, 170f, hueBridgeChips[i].centerX(), hueBridgeChips[i].centerY() + 7f);
                }
            }

            boolean pressed = "hue_pair".equals(downTarget);
            drawPill(c, huePairBtn, 38f, pressed ? COL_AMBER : COL_PILL_WHITE, 0, 0f);
            pText.setFakeBoldText(true);
            pText.setTextSize(24f);
            color(pText, COL_PILL_DARK_TEXT);
            drawFit(c, pairLabel, 430f, huePairBtn.centerX(), huePairBtn.centerY() + 8f);
            return;
        }

        if (roomLights.isEmpty()) {
            pText.setTextAlign(Paint.Align.CENTER);
            pText.setFakeBoldText(false);
            pText.setTextSize(26f);
            color(pText, COL_MUTED);
            drawFit(c, emptyLights, 620f, 360f, 300f);
        }
        for (int i = 0; i < 4; i++) {
            HueBridgeClient.LightState light = lightAt(i);
            if (light == null) break;
            boolean dragging = lightDragActivated && light.id.equals(draggingLightId);
            boolean on = dragging || light.on;
            boolean pressed = powerIds[i].equals(downTarget);
            float level = animLightBri[i] * .01f;
            RectF card = lightCardRects[i];
            drawPill(c, card, 28, COL_GLASS_SOFT, on ? 0x66ffa640 : COL_GLASS_RIM, 1.2f);
            if (level > 0) {
                c.save();
                c.translate(card.left, card.top);
                pGlow.setShader(lampGlow);
                pGlow.setAlpha(Math.round(level * frameAlpha * 255));
                c.drawRoundRect(0, 0, card.width(), card.height(), 28, 28, pGlow);
                pGlow.setShader(null);
                c.restore();
            }
            float cx = card.left + 48f, cy = card.centerY();
            color(pFill, pressed ? COL_PILL_WHITE : on ? 0x38ffa640 : COL_GLASS);
            c.drawCircle(cx, cy, 30f, pFill);
            drawBulbIcon(c, cx, cy, 17f, pressed ? COL_PILL_DARK_TEXT : on ? COL_AMBER : COL_MUTED, on);
            float rx = card.left + 96f;
            pText.setTextAlign(Paint.Align.LEFT);
            pText.setFakeBoldText(true);
            pText.setTextSize(23f);
            color(pText, COL_TEXT);
            drawFit(c, light.name, 196f, rx, card.top + 48f);
            if (dragging) {
                scratch.set(rx, card.top + 61, rx + 106, card.top + 105);
                drawPill(c, scratch, 22, COL_AMBER, 0, 0);
                pText.setTextAlign(Paint.Align.CENTER);
            }
            pText.setFakeBoldText(dragging);
            pText.setTextSize(dragging ? 28 : 21);
            color(pText, dragging ? COL_PILL_DARK_TEXT : on ? COL_AMBER : COL_MUTED);
            if (on) {
                int start = number(Math.round(brightness(light)), false);
                c.drawText(digits, start, digits.length - start, dragging ? rx + 53 : rx, card.top + 92, pText);
            } else c.drawText("Off", rx, card.top + 92, pText);
            float y = card.bottom - 31, left = lightDimRects[i].left, right = card.right - 20;
            color(pFill, COL_GLASS_PRESSED);
            c.drawRoundRect(left, y - 5, right, y + 5, 5, 5, pFill);
            if (level > 0f) {
                float tip = left + (right - left) * level;
                color(pFill, COL_AMBER);
                c.drawRoundRect(left, y - 5, tip, y + 5, 5, 5, pFill);
                drawThumb(c, tip, y, dragging ? 9 : 6, COL_AMBER);
            }
        }
        drawSegmentedCapsule(c, bottomCapsule, sceneRects, sceneLabels, animSceneX.x, sceneIds);
    }

    private void drawThumb(Canvas c, float x, float y, float r, int col) {
        color(pFill, opacity(col, .19f));
        c.drawCircle(x, y, r + 7, pFill);
        color(pFill, col);
        c.drawCircle(x, y, r, pFill);
        color(pFill, COL_PILL_WHITE);
        c.drawCircle(x, y, r - 2, pFill);
    }

    // ---- Tab 2: Music (Minimal Centered Player + Circular Transport + Unified Preset Capsule) ----

    private void drawMusicTab(Canvas c) {
        CastClient.MediaSnapshot ms = snap.mediaSnap;
        boolean playing = "PLAYING".equals(ms.playerState);

        // Track title and subtitle
        pText.setTextAlign(Paint.Align.CENTER);
        pText.setFakeBoldText(true);
        pText.setTextSize(40f);
        color(pText, COL_TEXT);
        String title = (ms.title != null && !ms.title.isEmpty()) ? ms.title
                : (ms.connected ? (ms.appName.isEmpty() ? "Ready to Play" : ms.appName) : "Speaker Offline");
        drawFit(c, title, 620f, 360f, 174f);

        pText.setFakeBoldText(false);
        pText.setTextSize(23f);
        color(pText, !snap.musicActionStatus.isEmpty() ? COL_AMBER : COL_TEXT_SUB);
        float labelX = playing ? 378f : 360f;
        drawFit(c, trackSubtitle, 575f, labelX, 218f);
        if (playing) {
            float x = labelX - Math.min(575f, pText.measureText(trackSubtitle)) * .5f - 32;
            color(pFill, 0xffc7baff);
            for (int i = 0; i < 3; i++) {
                float h = 6f + 4f * (float) Math.sin(lastFrame * (.008 + i * .002) + 2 * i);
                c.drawRoundRect(x, 210 - h, x + 4, 210 + h, 2, 2, pFill);
                x += 8;
            }
            pGlow.setShader(playAura);
            pGlow.setAlpha(Math.round(255 * frameAlpha));
            c.drawCircle(308, 316, 92, pGlow);
            pGlow.setShader(null);
        }

        // Circular Minimal Transport Controls (Prev · Play/Pause · Next · Stop)
        boolean canCtrl = ms.connected;
        boolean canPlay = ms.connected || !snap.castSpeakers.isEmpty();

        scaleControl(c, btnCastPrev, 2);
        drawCircleTransport(c, btnCastPrev.centerX(), btnCastPrev.centerY(), 42f,
                "cast_prev".equals(downTarget) && canCtrl, false);
        drawPrevIcon(c, btnCastPrev.centerX(), btnCastPrev.centerY(), 16f, canCtrl ? COL_TEXT : COL_MUTED);

        c.restore();
        boolean playDown = "cast_play".equals(downTarget) && canPlay;
        scaleControl(c, btnCastPlay, 3);
        drawCircleTransport(c, btnCastPlay.centerX(), btnCastPlay.centerY(), 54f, playDown, canPlay);
        int playFg = canPlay ? COL_PILL_DARK_TEXT : COL_MUTED;
        if (playing) drawPauseIcon(c, btnCastPlay.centerX(), btnCastPlay.centerY(), 20f, playFg);
        else drawPlayIcon(c, btnCastPlay.centerX() + 3f, btnCastPlay.centerY(), 20f, playFg);

        c.restore();
        scaleControl(c, btnCastNext, 4);
        drawCircleTransport(c, btnCastNext.centerX(), btnCastNext.centerY(), 42f,
                "cast_next".equals(downTarget) && canCtrl, false);
        drawNextIcon(c, btnCastNext.centerX(), btnCastNext.centerY(), 16f, canCtrl ? COL_TEXT : COL_MUTED);

        c.restore();
        scaleControl(c, btnCastStop, 5);
        drawCircleTransport(c, btnCastStop.centerX(), btnCastStop.centerY(), 36f,
                "cast_stop".equals(downTarget) && canCtrl, false);
        drawStopIcon(c, btnCastStop.centerX(), btnCastStop.centerY(), 13f, canCtrl ? COL_TEXT_SUB : COL_MUTED);

        c.restore();

        // Sleek Glass Volume Capsule + Circular Mute Toggle
        float vol = draggingVolume ? pendingVolume : ms.volumeLevel;
        int volPct = Math.round(Math.max(0f, Math.min(1f, vol)) * 100f);
        drawPill(c, castVolBar, 32f, COL_GLASS_SOFT, draggingVolume ? COL_AMBER : COL_GLASS_RIM, 1f);
        float tip = volumeTrack.left + volumeTrack.width() * Math.min(1f, Math.max(0f, vol));
        color(pFill, COL_GLASS_PRESSED);
        c.drawRoundRect(volumeTrack, 4f, 4f, pFill);
        int tint = ms.muted ? COL_MUTED : COL_PILL_WHITE;
        color(pFill, tint);
        c.drawRoundRect(volumeTrack.left, volumeTrack.top, tip, volumeTrack.bottom, 4, 4, pFill);
        drawThumb(c, tip, volumeTrack.centerY(), volumeDragActivated ? 13 : 10, tint);

        pText.setTextAlign(Paint.Align.RIGHT);
        pText.setFakeBoldText(true);
        pText.setTextSize(21f);
        color(pText, ms.muted ? COL_FAULT : COL_TEXT);
        int start = number(volPct, false);
        if (ms.muted) c.drawText("OFF", castVolBar.right - 22, castVolBar.centerY() + 7, pText);
        else c.drawText(digits, start, digits.length - start, castVolBar.right - 22, castVolBar.centerY() + 7, pText);

        boolean muteDown = "cast_mute".equals(downTarget);
        drawPill(c, btnCastMute, 32f,
                muteDown ? COL_PILL_WHITE : (ms.muted ? COL_FAULT_BG : COL_GLASS_SOFT),
                ms.muted ? COL_FAULT : COL_GLASS_RIM, 1f);
        pText.setTextAlign(Paint.Align.CENTER);
        pText.setFakeBoldText(true);
        pText.setTextSize(20f);
        color(pText, muteDown ? COL_PILL_DARK_TEXT : (ms.muted ? COL_FAULT : COL_TEXT_SUB));
        c.drawText(ms.muted ? "Unm" : "Mute", btnCastMute.centerX(), btnCastMute.centerY() + 7f, pText);

        // Bottom unified Music Presets capsule
        drawSegmentedCapsule(c, bottomCapsule, castPresetRects, musicLabels, -1, castIds);
    }

    // ---- Tab 2 (Video Mode): Live Doorbell / LAN Camera Feed ----

    private void drawCameraTab(Canvas c) {
        boolean ring = snap.cameraRingActive;
        drawPill(c, camViewport, 28f, COL_GLASS_SOFT, ring ? COL_AMBER : COL_GLASS_RIM, ring ? 2.4f : 1.2f);

        Bitmap bmp = cameraBitmap;
        if (bmp != null && !bmp.isRecycled() && bmp.getWidth() > 0 && bmp.getHeight() > 0) {
            int bw = bmp.getWidth();
            int bh = bmp.getHeight();
            float vw = camViewport.width();
            float vh = camViewport.height();
            float bmpAspect = (float) bw / (float) bh;
            float viewAspect = vw / vh;

            if ("fit".equals(snap.cameraCropMode)) {
                camSrcRect.set(0, 0, bw, bh);
                if (bmpAspect > viewAspect) {
                    float drawH = vw / bmpAspect;
                    float top = camViewport.top + (vh - drawH) * 0.5f;
                    camDstRect.set(camViewport.left, top, camViewport.right, top + drawH);
                } else {
                    float drawW = vh * bmpAspect;
                    float left = camViewport.left + (vw - drawW) * 0.5f;
                    camDstRect.set(left, camViewport.top, left + drawW, camViewport.bottom);
                }
            } else {
                camDstRect.set(camViewport);
                if (bmpAspect > viewAspect) {
                    int cropW = Math.max(1, Math.round(bh * viewAspect));
                    int left = Math.max(0, (bw - cropW) / 2);
                    camSrcRect.set(left, 0, Math.min(bw, left + cropW), bh);
                } else {
                    int cropH = Math.max(1, Math.round(bw / viewAspect));
                    int top = Math.max(0, (bh - cropH) / 2);
                    camSrcRect.set(0, top, bw, Math.min(bh, top + cropH));
                }
            }

            c.save();
            c.clipPath(camClipPath);
            pBitmap.setAlpha(Math.round(255f * frameAlpha));
            c.drawBitmap(bmp, camSrcRect, camDstRect, pBitmap);
            c.restore();

            // Re-stroke crisp glass rim above video edge
            pStroke.setStyle(Paint.Style.STROKE);
            pStroke.setStrokeWidth(ring ? 2.6f : 1.2f);
            color(pStroke, ring ? COL_AMBER : COL_GLASS_RIM);
            c.drawRoundRect(camViewport, 28f, 28f, pStroke);
        } else {
            drawCameraIcon(c, camViewport.centerX(), camViewport.centerY() - 44f, 32f,
                    ring ? COL_AMBER : COL_MUTED);
            pText.setTextAlign(Paint.Align.CENTER);
            pText.setFakeBoldText(true);
            pText.setTextSize(28f);
            color(pText, COL_TEXT);
            drawFit(c, snap.cameraConfigured ? snap.cameraName : "Doorbell Camera Not Configured",
                    580f, camViewport.centerX(), camViewport.centerY() + 26f);

            pText.setFakeBoldText(false);
            pText.setTextSize(21f);
            color(pText, snap.cameraSnap != null && !snap.cameraSnap.lastError.isEmpty() ? COL_AMBER : COL_TEXT_SUB);
            drawFit(c, camHintLabel, 580f, camViewport.centerX(), camViewport.centerY() + 66f);
        }

        // Floating status pill at top-right inside viewport
        boolean live = snap.cameraSnap != null && snap.cameraSnap.streaming;
        scratch.set(camViewport.right - 168f, camViewport.top + 16f, camViewport.right - 16f, camViewport.top + 54f);
        drawPill(c, scratch, 19f, ring ? 0xDDFFA640 : 0xB80B0D12, ring ? COL_AMBER : COL_GLASS_RIM, 1f);
        pFill.setStyle(Paint.Style.FILL);
        color(pFill, ring ? COL_PILL_DARK_TEXT : (live ? COL_HEALTHY : COL_MUTED));
        c.drawCircle(scratch.left + 20f, scratch.centerY(), 5f, pFill);
        pText.setTextAlign(Paint.Align.LEFT);
        pText.setFakeBoldText(true);
        pText.setTextSize(17f);
        color(pText, ring ? COL_PILL_DARK_TEXT : COL_TEXT);
        drawFit(c, camStatusLabel, scratch.width() - 36f, scratch.left + 32f, scratch.centerY() + 6f);

        // Bottom frosted control row (Refresh · Fill/Fit · Dismiss / Climate)
        boolean rDown = "cam_refresh".equals(downTarget);
        drawPill(c, camBtnRefresh, 26f, rDown ? COL_PILL_WHITE : COL_GLASS_SOFT, COL_GLASS_RIM, 1f);
        pText.setTextAlign(Paint.Align.CENTER);
        pText.setFakeBoldText(true);
        pText.setTextSize(21f);
        color(pText, rDown ? COL_PILL_DARK_TEXT : COL_TEXT);
        c.drawText("Refresh", camBtnRefresh.centerX(), camBtnRefresh.centerY() + 7f, pText);

        boolean cDown = "cam_crop".equals(downTarget);
        drawPill(c, camBtnCrop, 26f, cDown ? COL_PILL_WHITE : COL_GLASS_SOFT, COL_GLASS_RIM, 1f);
        color(pText, cDown ? COL_PILL_DARK_TEXT : COL_TEXT);
        c.drawText(camCropLabel, camBtnCrop.centerX(), camBtnCrop.centerY() + 7f, pText);

        boolean xDown = "cam_close".equals(downTarget);
        drawPill(c, camBtnClose, 26f,
                xDown ? COL_PILL_WHITE : (ring ? COL_AMBER : COL_GLASS_SOFT),
                ring ? COL_AMBER : COL_GLASS_RIM, 1f);
        color(pText, (xDown || ring) ? COL_PILL_DARK_TEXT : COL_TEXT_SUB);
        c.drawText(ring ? "Dismiss" : "Climate", camBtnClose.centerX(), camBtnClose.centerY() + 7f, pText);
    }

    private void scaleControl(Canvas c, RectF bounds, int index) {
        c.save();
        float s = pressScale[index];
        c.scale(s, s, bounds.centerX(), bounds.centerY());
    }

    // ---- Tab 3: Settings (Unified Sub-Tab Capsule: Schedule | Sleep | Sensors | System) ----

    private void drawSettingsTab(Canvas c) {
        drawSegmentedCapsule(c, settingsCapsule, settingsSubRects, settingsSubLabels, animSettingsSubX.x, subIds);

        if (settingsSubTab == 0) {
            // Schedule: Active Heating Hours, Comfort/Off-Hours Temperatures, Early Start & Open Window
            drawGlassToggle(c, setR0Left, "Days", snap.weekendWorkEnabled ? "Every Day" : "Mon–Fri",
                    true, "sys_days_toggle".equals(downTarget));
            drawGlassStepper(c, setR0Mid, "Start", snap.workStart,
                    true, "sys_ws_minus".equals(downTarget), "sys_ws_plus".equals(downTarget));
            drawGlassStepper(c, setR0Right, "End", snap.workEnd,
                    true, "sys_we_minus".equals(downTarget), "sys_we_plus".equals(downTarget));

            drawGlassStepper(c, setR1Left, "Comfort Temp",
                    workLabel,
                    true, "sys_wt_minus".equals(downTarget), "sys_wt_plus".equals(downTarget));
            drawGlassStepper(c, setR1Right, "Off-Hours Temp",
                    fallbackLabel,
                    true, "sys_ft_minus".equals(downTarget), "sys_ft_plus".equals(downTarget));

            drawGlassToggle(c, setR2Left, "Adaptive Early Start",
                    earlyLabel,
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
            if (!snap.hueMotionSensors.isEmpty()) {
                drawGlassToggle(c, setR2Left, "Hue Motion Wake",
                        motionWakeLabel,
                        !snap.hueMotionSensorId.isEmpty(), "sys_hue_motion_cycle".equals(downTarget));
                drawPill(c, setR2Right, 26f, slDown ? COL_PILL_WHITE : COL_GLASS, COL_GLASS_RIM, 1f);
                pText.setTextAlign(Paint.Align.CENTER);
                pText.setFakeBoldText(true);
                pText.setTextSize(25f);
                color(pText, slDown ? COL_PILL_DARK_TEXT : COL_TEXT);
                c.drawText("Sleep Screen Now", setR2Right.centerX(), setR2Right.centerY() + 8f, pText);
            } else if (snap.proximitySensorPresent) {
                drawGlassToggle(c, setR2Left, "Proximity Peek",
                        snap.proximityWakeEnabled ? "ON · Day Time+Temp" : "OFF",
                        snap.proximityWakeEnabled, "sys_prox_toggle".equals(downTarget));
                drawPill(c, setR2Right, 26f, slDown ? COL_PILL_WHITE : COL_GLASS, COL_GLASS_RIM, 1f);
                pText.setTextAlign(Paint.Align.CENTER);
                pText.setFakeBoldText(true);
                pText.setTextSize(25f);
                color(pText, slDown ? COL_PILL_DARK_TEXT : COL_TEXT);
                c.drawText("Sleep Screen Now", setR2Right.centerX(), setR2Right.centerY() + 8f, pText);
            } else {
                drawPill(c, setRows[2], 26f, slDown ? COL_PILL_WHITE : COL_GLASS, COL_GLASS_RIM, 1f);
                pText.setTextAlign(Paint.Align.CENTER);
                pText.setFakeBoldText(true);
                pText.setTextSize(25f);
                color(pText, slDown ? COL_PILL_DARK_TEXT : COL_TEXT);
                c.drawText("Sleep Screen Now", setRows[2].centerX(), setRows[2].centerY() + 8f, pText);
            }
        } else if (settingsSubTab == 2) {
            // Sensors: Active Sensor + Internal Diagnostics + Shelly BLU H&T Binding
            ThermostatEngine.Decision dec = snap.decision;
            drawGlassRow(c, setRows[0], sensorTitle, sensorDetail,
                    dec.currentTempC != null ? COL_HEALTHY : COL_FAULT, false);

            List<BleBthomeScanner.DiscoveredSensor> ble = snap.bleSensors;
            long nowMs = SystemClock.elapsedRealtime();
            boolean hasBound = !snap.boundBleMac.isEmpty();
            if (!ble.isEmpty()) {
                BleBthomeScanner.DiscoveredSensor s = ble.get(0);
                boolean bound = s.mac.equalsIgnoreCase(snap.boundBleMac);
                boolean confirming = s.mac.equalsIgnoreCase(pendingBindMac) && nowMs < bindConfirmUntilMonoMs;
                drawGlassRow(c, setRows[1], bleTitle, confirming ? "Tap again to confirm binding" : bleDetail,
                        confirming ? COL_AMBER : (bound ? COL_HEALTHY : COL_TEXT_SUB),
                        "ble_row_0".equals(downTarget) || confirming);
            } else {
                drawGlassRow(c, setRows[1], bleTitle, bleDetail, COL_MUTED, false);
            }

            if (hasBound) {
                boolean confirming = "".equals(pendingBindMac) && nowMs < bindConfirmUntilMonoMs;
                drawGlassRow(c, setRows[2], "Unbind External BLE Sensor",
                        confirming ? "Tap again to switch to internal SHT3x" : bleSecondDetail,
                        confirming ? COL_FAULT : COL_MUTED, "ble_unbind".equals(downTarget) || confirming);
            } else if (ble.size() >= 2) {
                BleBthomeScanner.DiscoveredSensor s = ble.get(1);
                boolean confirming = s.mac.equalsIgnoreCase(pendingBindMac) && nowMs < bindConfirmUntilMonoMs;
                drawGlassRow(c, setRows[2], bleSecondTitle,
                        confirming ? "Tap again to confirm binding" : bleSecondDetail,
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
            drawGlassToggle(c, setOtaAuto, "Auto-OTA", autoLabel,
                    snap.otaAutoCheck, "sys_ota_auto".equals(downTarget));

            drawGlassRow(c, setSysWifi, "Wi-Fi & Android Settings", wifiDetail,
                    COL_TEXT_SUB, "sys_wifi".equals(downTarget));
            drawGlassToggle(c, setSysAdb, "ADB Wi-Fi", adbLabel,
                    snap.adbWifiEnabled, "sys_adb".equals(downTarget));

            long nowMs = SystemClock.elapsedRealtime();
            boolean revealed = nowMs < tokenRevealUntilMonoMs;
            drawGlassRow(c, setTokenReveal, "LAN Bearer Token",
                    revealed ? snap.apiTokenFull : "Tap to reveal (60s)",
                    revealed ? COL_AMBER : COL_TEXT_SUB, "sys_token_reveal".equals(downTarget) || revealed);

            drawGlassToggle(c, setSysMediaMode, "Tab 3 Mode", mediaModeLabel,
                    isCameraMode(), "sys_media_mode".equals(downTarget));

            boolean rotConfirm = nowMs < rotateConfirmUntilMonoMs;
            boolean rotDown = "sys_token_rotate".equals(downTarget);
            drawPill(c, setTokenRotate, 26f,
                    rotDown ? COL_FAULT : (rotConfirm ? COL_FAULT_BG : COL_GLASS_SOFT),
                    rotConfirm ? COL_FAULT : COL_GLASS_RIM, rotConfirm ? 1.8f : 1f);
            pText.setTextAlign(Paint.Align.CENTER);
            pText.setFakeBoldText(true);
            pText.setTextSize(23f);
            color(pText, rotDown ? COL_PILL_DARK_TEXT : (rotConfirm ? COL_FAULT : COL_TEXT));
            c.drawText(rotConfirm ? "Confirm?" : "Rotate", setTokenRotate.centerX(), setTokenRotate.centerY() + 8f, pText);
        }
    }

    // ---- Minimal Hairline-Divided 4-Tab Bottom Navigation (y=598..720) ----

    private void drawMinimalBottomNav(Canvas c) {
        pStroke.setStyle(Paint.Style.STROKE);
        pStroke.setStrokeWidth(1.2f);
        color(pStroke, COL_HAIRLINE);
        c.drawLine(0f, 598f, 720f, 598f, pStroke);
        float x = animNavX.x;
        color(pFill, 0x20aed5ff);
        c.drawRoundRect(x - 25, 602, x + 25, 612, 5, 5, pFill);
        color(pFill, COL_PILL_WHITE);
        c.drawRoundRect(x - 18, 605, x + 18, 609, 2, 2, pFill);

        for (int i = 0; i < 4; i++) {
            RectF r = tabRects[i];
            boolean active = (i == activeTab);
            boolean pressed = tabIds[i].equals(downTarget);
            int fg = (active || pressed) ? COL_TEXT : COL_MUTED;
            float cx = r.centerX();
            float iy = 640f;

            if (i == 0) drawThermoIcon(c, cx, iy, 17f, fg);
            else if (i == 1) drawBulbIcon(c, cx, iy, 17f, fg, active);
            else if (i == 2) {
                if (isCameraMode()) drawCameraIcon(c, cx, iy, 17f, snap.cameraRingActive ? COL_AMBER : fg);
                else drawMusicIcon(c, cx, iy, 17f, fg);
            } else drawGearIcon(c, cx, iy, 16f, fg);

            pText.setTextAlign(Paint.Align.CENTER);
            pText.setFakeBoldText(active);
            pText.setTextSize(21f);
            color(pText, (i == 2 && isCameraMode() && snap.cameraRingActive) ? COL_AMBER : fg);
            c.drawText((i == 2 && isCameraMode()) ? "Camera" : tabLabels[i], cx, 690f, pText);
        }
    }

    // ---- Shared Minimal Glass UI Primitives ----

    private void drawFloatingCircleButton(Canvas c, float cx, float cy, float r, String glyph, int index) {
        boolean pressed = pressIds[index].equals(downTarget);
        if (rippleButton == index) {
            pStroke.setStyle(Paint.Style.STROKE);
            pStroke.setStrokeWidth(1.7f);
            color(pStroke, opacity(COL_PILL_WHITE, .55f * (1f - rippleProgress)));
            c.drawCircle(cx, cy, r + 23f * rippleProgress, pStroke);
        }
        c.save();
        c.scale(pressScale[index], pressScale[index], cx, cy);
        pFill.setStyle(Paint.Style.FILL);
        color(pFill, pressed ? COL_PILL_WHITE : 0x24FFFFFF);
        c.drawCircle(cx, cy, r, pFill);
        pStroke.setStyle(Paint.Style.STROKE);
        pStroke.setStrokeWidth(1.5f);
        color(pStroke, pressed ? COL_PILL_WHITE : 0x38FFFFFF);
        c.drawCircle(cx, cy, r, pStroke);

        pText.setTextAlign(Paint.Align.CENTER);
        pText.setFakeBoldText(false);
        pText.setTextSize(50f);
        color(pText, pressed ? COL_PILL_DARK_TEXT : COL_TEXT);
        c.drawText(glyph, cx, cy + 16f, pText);
        c.restore();
    }

    private void drawCircleTransport(Canvas c, float cx, float cy, float r, boolean pressed, boolean primary) {
        pFill.setStyle(Paint.Style.FILL);
        if (primary) {
            color(pFill, pressed ? COL_AMBER : COL_PILL_WHITE);
            c.drawCircle(cx, cy, r, pFill);
        } else {
            color(pFill, pressed ? COL_GLASS_PRESSED : 0x20FFFFFF);
            c.drawCircle(cx, cy, r, pFill);
            pStroke.setStyle(Paint.Style.STROKE);
            pStroke.setStrokeWidth(1.2f);
            color(pStroke, 0x30FFFFFF);
            c.drawCircle(cx, cy, r, pStroke);
        }
    }

    private void drawSegmentedCapsule(
            Canvas c, RectF outer, RectF[] segs, String[] labels, float center, String[] ids) {
        drawPill(c, outer, outer.height() / 2f, COL_GLASS, COL_GLASS_RIM, 1f);
        float half = segs[0].width() / 2f;
        float radius = segs[0].height() / 2f;
        if (center >= 0) {
            scratch.set(center - half, segs[0].top, center + half, segs[0].bottom);
            drawPill(c, scratch, radius, COL_PILL_WHITE, 0, 0);
        }
        for (int i = 0; i < segs.length && i < labels.length; i++) {
            if (labels[i].isEmpty()) continue;
            boolean page = ids == sceneIds && i == 3 && roomLights.size() > 4;
            boolean pressed = (page ? "hue_page" : ids[i]).equals(downTarget);
            boolean lit = center >= 0 && Math.abs(center - segs[i].centerX()) < half;
            if (pressed && !lit) drawPill(c, segs[i], radius, COL_GLASS_PRESSED, 0, 0);
            pText.setTextAlign(Paint.Align.CENTER);
            pText.setFakeBoldText(lit || pressed || page);
            pText.setTextSize(ids == sceneIds ? 21f : 22f);
            color(pText, lit ? COL_PILL_DARK_TEXT : page ? COL_AMBER : pressed ? COL_TEXT : COL_TEXT_SUB);
            drawFit(c, labels[i], segs[i].width() - 16f, segs[i].centerX(), segs[i].centerY() + 8f);
        }
    }

    private void drawGlassRow(Canvas c, RectF r, String title, String detail, int detailColor, boolean highlight) {
        drawPill(c, r, 26f, highlight ? COL_GLASS_PRESSED : COL_GLASS_SOFT,
                highlight ? COL_AMBER : COL_GLASS_RIM, highlight ? 1.5f : 1f);
        pText.setTextAlign(Paint.Align.LEFT);
        pText.setFakeBoldText(true);
        pText.setTextSize(25f);
        color(pText, COL_TEXT);
        drawFit(c, title, r.width() - 40f, r.left + 22f, r.top + 48f);
        pText.setFakeBoldText(false);
        pText.setTextSize(21f);
        color(pText, detailColor);
        if (r == setTokenReveal && detail == snap.apiTokenFull) {
            float width = pText.measureText(detail);
            if (width > r.width() - 40f) pText.setTextSize(21f * (r.width() - 42f) / width);
        }
        drawFit(c, detail, r.width() - 40f, r.left + 22f, r.top + 86f);
    }

    private void drawGlassToggle(Canvas c, RectF r, String title, String state, boolean active, boolean pressed) {
        drawPill(c, r, 26f,
                pressed ? COL_PILL_WHITE : (active ? COL_GLASS : COL_GLASS_SOFT),
                active ? 0x4DFFA640 : COL_GLASS_RIM, active ? 1.5f : 1f);
        pText.setTextAlign(Paint.Align.CENTER);
        pText.setFakeBoldText(true);
        pText.setTextSize(22f);
        color(pText, pressed ? COL_PILL_DARK_TEXT : COL_TEXT);
        drawFit(c, title, r.width() - 20f, r.centerX(), r.top + 46f);
        pText.setFakeBoldText(false);
        pText.setTextSize(20f);
        color(pText, pressed ? COL_PILL_DARK_TEXT : (active ? COL_AMBER : COL_MUTED));
        drawFit(c, state, r.width() - 20f, r.centerX(), r.top + 84f);
    }

    private void drawGlassStepper(
            Canvas c, RectF r, String label, String value, boolean enabled, boolean minusDown, boolean plusDown) {
        drawPill(c, r, 26f, COL_GLASS_SOFT, (minusDown || plusDown) ? COL_AMBER : COL_GLASS_RIM, 1f);
        if (minusDown) {
            pFill.setStyle(Paint.Style.FILL);
            color(pFill, COL_GLASS_PRESSED);
            c.drawRoundRect(r.left + 2f, r.top + 2f, r.centerX(), r.bottom - 2f, 24f, 24f, pFill);
        } else if (plusDown) {
            pFill.setStyle(Paint.Style.FILL);
            color(pFill, COL_GLASS_PRESSED);
            c.drawRoundRect(r.centerX(), r.top + 2f, r.right - 2f, r.bottom - 2f, 24f, 24f, pFill);
        }
        pText.setTextAlign(Paint.Align.CENTER);
        pText.setFakeBoldText(false);
        pText.setTextSize(19f);
        color(pText, COL_TEXT_SUB);
        drawFit(c, label, r.width() - 24f, r.centerX(), r.top + 36f);

        pText.setFakeBoldText(true);
        pText.setTextSize(28f);
        color(pText, enabled ? COL_TEXT : COL_MUTED);
        c.drawText(value, r.centerX(), r.top + 86f, pText);

        pText.setFakeBoldText(false);
        pText.setTextSize(34f);
        color(pText, minusDown ? COL_AMBER : COL_TEXT_SUB);
        c.drawText("−", r.left + 26f, r.top + 88f, pText);
        color(pText, plusDown ? COL_AMBER : COL_TEXT_SUB);
        c.drawText("+", r.right - 26f, r.top + 88f, pText);
    }

    private void drawPill(Canvas c, RectF r, float rad, int fillCol, int borderCol, float borderW) {
        pFill.setStyle(Paint.Style.FILL);
        color(pFill, fillCol);
        c.drawRoundRect(r, rad, rad, pFill);
        if (borderW > 0f) {
            pStroke.setStyle(Paint.Style.STROKE);
            pStroke.setStrokeWidth(borderW);
            color(pStroke, borderCol);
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

            for (int i = 0; i < pressIds.length; i++) {
                if (pressIds[i].equals(downTarget)) {
                    pressScale[i] = .93f;
                    if (i < 2) {
                        rippleButton = i;
                        rippleStart = SystemClock.uptimeMillis();
                    }
                }
            }
            if ("climate_minus".equals(downTarget)) {
                holdDeltaC = -0.5;
                postDelayed(holdRepeatTask, HOLD_INITIAL_DELAY_MS);
            } else if ("climate_plus".equals(downTarget)) {
                holdDeltaC = +0.5;
                postDelayed(holdRepeatTask, HOLD_INITIAL_DELAY_MS);
            } else if (downTarget != null && downTarget.startsWith("light_dim_")) {
                int slot = Integer.parseInt(downTarget.substring("light_dim_".length()));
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
            if ("climate_dial".equals(downTarget)) {
                if (!onDial(x, y)) {
                    cancelAllGestures();
                    invalidate();
                } else if (dialDragging || distanceSquared(x - downX, y - downY) >= 100f) {
                    float next = dialTarget(x, y);
                    if (!dialDragging || next != dialPreviewC) {
                        dialDragging = true;
                        dialPreviewC = next;
                        invalidate();
                    }
                }
                return true;
            }
            if (holdDeltaC != 0.0 && !isInsideTarget(downTarget, x, y)) {
                cancelAllGestures();
                invalidate();
                return true;
            }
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
            boolean finishDial = dialDragging && onDial(x, y);
            boolean wasHold = holdFired;
            String finishedLight = lightDragActivated ? draggingLightId : null;
            float finishedPct = draggingLightPct;
            boolean finishedVol = draggingVolume && volumeDragActivated;
            float finishedVolVal = pendingVolume;
            String startTarget = downTarget;
            cancelAllGestures();

            if (finishDial) {
                float target = dialTarget(x, y);
                // setTarget also cancels a preset. Never send a tap, cancellation or unchanged step.
                if (target != snap.decision.activeTargetC) actions.onSetTarget(target);
            } else if (finishedLight != null) {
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
        dialDragging = false;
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

    private static float distanceSquared(float dx, float dy) {
        return dx * dx + dy * dy;
    }

    private static float dialAngle(float x, float y) {
        float deg = (float) Math.toDegrees(Math.atan2(y - DIAL_CY, x - DIAL_CX));
        return (deg - DIAL_START_DEG + 360f) % 360f;
    }

    private boolean onDial(float x, float y) {
        float r2 = distanceSquared(x - DIAL_CX, y - DIAL_CY);
        return r2 >= (DIAL_R - 46) * (DIAL_R - 46) && r2 <= (DIAL_R + 46) * (DIAL_R + 46)
                && !btnMinusHit.contains(x, y) && !btnPlusHit.contains(x, y)
                && dialAngle(x, y) <= DIAL_SWEEP_DEG;
    }

    private static float dialTarget(float x, float y) {
        float fraction = dialAngle(x, y) / DIAL_SWEEP_DEG;
        return MIN_C + .5f * Math.round(fraction * (MAX_C - MIN_C) * 2);
    }

    private String hitTest(float x, float y) {
        for (int i = 0; i < 4; i++) {
            if (tabRects[i].contains(x, y)) return tabIds[i];
        }

        if (activeTab == 0) {
            if (hdrLeftHit.contains(x, y)) return "hdr_mode";
            if (hdrRightHit.contains(x, y)) return "hdr_lights";
            if (btnMinusHit.contains(x, y)) return "climate_minus";
            if (btnPlusHit.contains(x, y)) return "climate_plus";
            if (onDial(x, y)) return "climate_dial";
            for (int i = 0; i < 4; i++) {
                if (presetRects[i].contains(x, y)) return presetIds[i];
            }
        } else if (activeTab == 1) {
            if (hdrLeftHit.contains(x, y)) return "hdr_hue_group";
            if (snap.huePaired && hdrCenterHit.contains(x, y)) return "hdr_hue_temp";
            if (snap.huePaired && hdrRightHit.contains(x, y)) return "hdr_lights";
            if (!snap.huePaired) {
                int chipCount = snap.discoveredHueBridges.isEmpty()
                        ? 0 : (Math.min(2, snap.discoveredHueBridges.size()) + 1);
                for (int i = 0; i < chipCount; i++) {
                    if (hueBridgeChips[i].contains(x, y)) return bridgeIds[i];
                }
                if (huePairBtn.contains(x, y)) return "hue_pair";
                return null;
            }
            int offset = lightPage * 4;
            for (int i = 0; i < 4; i++) {
                if (offset + i >= roomLights.size()) continue;
                if (lightPowerRects[i].contains(x, y)) return powerIds[i];
                if (lightDimRects[i].contains(x, y)) return "light_dim_" + i;
            }
            int pageCount = Math.max(1, (roomLights.size() + 3) / 4);
            int sceneSlots = pageCount > 1 ? 3 : 4;
            for (int i = 0; i < sceneSlots; i++) {
                if (i < roomScenes.size() && sceneRects[i].contains(x, y)) return sceneIds[i];
            }
            if (pageCount > 1 && sceneRects[3].contains(x, y)) return "hue_page";
        } else if (activeTab == 2) {
            if (isCameraMode()) {
                if (snap.cameraCount > 1 && hdrLeftHit.contains(x, y)) return "hdr_cam_switch";
                if (hdrRightHit.contains(x, y) || camBtnRefresh.contains(x, y)) return "cam_refresh";
                if (camBtnCrop.contains(x, y)) return "cam_crop";
                if (camBtnClose.contains(x, y)) return "cam_close";
                if (camViewport.contains(x, y)) return "cam_viewport";
            } else {
                if (hdrLeftHit.contains(x, y)) return "hdr_cast_spk";
                if (hdrRightHit.contains(x, y)) return "hdr_cast_refresh";
                if (btnCastPrev.contains(x, y)) return "cast_prev";
                if (btnCastPlay.contains(x, y)) return "cast_play";
                if (btnCastNext.contains(x, y)) return "cast_next";
                if (btnCastStop.contains(x, y)) return "cast_stop";
                if (castVolBar.contains(x, y)) return "cast_vol";
                if (btnCastMute.contains(x, y)) return "cast_mute";
                for (int i = 0; i < 3; i++) {
                    if (castPresetRects[i].contains(x, y)) return castIds[i];
                }
            }
        } else {
            if (hdrRightHit.contains(x, y)) return "hdr_sleep";
            for (int i = 0; i < 4; i++) {
                if (settingsSubRects[i].contains(x, y)) return subIds[i];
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
                if (!snap.hueMotionSensors.isEmpty()) {
                    if (setR2Left.contains(x, y)) return "sys_hue_motion_cycle";
                    if (setR2Right.contains(x, y)) return "sys_sleep";
                } else if (snap.proximitySensorPresent) {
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
                if (setSysMediaMode.contains(x, y)) return "sys_media_mode";
                if (setTokenRotate.contains(x, y)) return "sys_token_rotate";
            }
        }
        return null;
    }

    private boolean isInsideTarget(String target, float x, float y) {
        return target != null && target.equals(hitTest(x, y));
    }

    private void switchTab(int next) {
        if (next == activeTab) return;
        outgoingTab = activeTab;
        activeTab = next;
        tabStart = SystemClock.uptimeMillis();
        if (next == 1) prepareLights();
        else if (next == 2) {
            if (isCameraMode()) prepareCamera();
            else prepareMusic();
        } else if (next == 3) prepareSettings();
        syncCameraTabVisibility();
        clearConfirmations();
    }

    private void clearConfirmations() {
        tokenRevealUntilMonoMs = rotateConfirmUntilMonoMs = bindConfirmUntilMonoMs = 0L;
        pendingBindMac = null;
        removeCallbacks(expireLabels);
    }

    private final Runnable expireLabels = new Runnable() {
        @Override public void run() {
            if (activeTab == 3 && !snap.nightSleep) invalidate();
        }
    };

    private void dispatchClick(String id) {
        if (id.startsWith("tab_")) {
            switchTab(Integer.parseInt(id.substring(4)));
            return;
        }
        if (id.startsWith("set_sub_")) {
            settingsSubTab = Integer.parseInt(id.substring(8));
            clearConfirmations();
            prepareSettings();
            return;
        }
        if ("hdr_lights".equals(id)) {
            if (!snap.huePaired) {
                switchTab(1);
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
            prepareLights();
        } else if ("hdr_hue_group".equals(id)) {
            if (snap.hueGroups.size() > 1) {
                selectedSceneId = null;
                hueGroupIdx = (resolveSelectedLightsGroupIndex() + 1) % snap.hueGroups.size();
                lightPage = 0;
                prepareLights();
            }
        } else if ("hdr_hue_temp".equals(id)) {
            colorTempIdx = (colorTempIdx + 1) % colorTempMireks.length;
            HueBridgeClient.GroupState sel = resolveSelectedLightsGroup();
            if (sel != null && sel.on) actions.onSetHueColorTemp(sel.groupId, colorTempMireks[colorTempIdx]);
        } else if (id.startsWith("light_pwr_")) {
            int slot = Integer.parseInt(id.substring(10));
            int idx = lightPage * 4 + slot;
            if (idx < roomLights.size()) {
                HueBridgeClient.LightState l = roomLights.get(idx);
                actions.onToggleHueLight(l.id, !l.on);
            }
        } else if (id.startsWith("scene_")) {
            int idx = Integer.parseInt(id.substring(6));
            if (idx < roomScenes.size()) {
                activeSceneIdx = idx;
                selectedSceneId = roomScenes.get(idx).id;
                actions.onRecallHueScene(selectedSceneId);
            }
        } else if ("hue_page".equals(id)) {
            int pageCount = Math.max(1, (roomLights.size() + 3) / 4);
            lightPage = (lightPage + 1) % pageCount;
            prepareLights();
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
            String[] presets = musicLabels;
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
                    postDelayed(expireLabels, CONFIRM_WINDOW_MS);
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
                postDelayed(expireLabels, CONFIRM_WINDOW_MS);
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
        } else if ("sys_hue_motion_cycle".equals(id)) {
            actions.onCycleHueMotionSensor();
        } else if ("sys_wifi".equals(id)) {
            actions.onOpenWifiSettings();
        } else if ("sys_adb".equals(id)) {
            actions.onToggleAdbWifi();
        } else if ("sys_media_mode".equals(id)) {
            actions.onToggleMediaTabMode();
        } else if ("hdr_cam_switch".equals(id)) {
            cameraBitmap = null;
            actions.onCycleCamera();
        } else if ("cam_refresh".equals(id)) {
            actions.onRefreshCamera();
        } else if ("cam_crop".equals(id)) {
            actions.onToggleCameraCropMode();
        } else if ("cam_close".equals(id)) {
            if (snap.cameraRingActive) actions.onDismissCameraRing();
            else switchTab(0);
        } else if ("cam_viewport".equals(id)) {
            if (snap.cameraRingActive) actions.onDismissCameraRing();
            else actions.onRefreshCamera();
        } else if ("sys_ota".equals(id)) {
            actions.onOtaButtonTap();
        } else if ("sys_ota_auto".equals(id)) {
            actions.onToggleAutoOta();
        } else if ("sys_token_reveal".equals(id)) {
            tokenRevealUntilMonoMs = SystemClock.elapsedRealtime() + 60_000L;
            postDelayed(expireLabels, 60_000L);
        } else if ("sys_token_rotate".equals(id)) {
            long now = SystemClock.elapsedRealtime();
            if (now < rotateConfirmUntilMonoMs) {
                rotateConfirmUntilMonoMs = 0L;
                tokenRevealUntilMonoMs = now + 60_000L;
                postDelayed(expireLabels, 60_000L);
                actions.onRotateApiToken();
            } else {
                rotateConfirmUntilMonoMs = now + CONFIRM_WINDOW_MS;
                postDelayed(expireLabels, CONFIRM_WINDOW_MS);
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
        if ("max_runtime_pause".equals(s)) return "SAFETY COOLDOWN";
        if ("failsafe".equals(s)) return "SENSOR LOST · FAILSAFE";
        if ("sensor_fault".equals(s)) return "SENSOR FAULT · OFF";
        return "PROTECTION ACTIVE";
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

    private void drawFit(Canvas c, String text, float width, float x, float y) {
        if (text == null) return;
        if (pText.measureText(text) <= width) {
            c.drawText(text, x, y, pText);
            return;
        }
        int n = Math.min(ellipsized.length - 1, pText.breakText(text, true,
                width - pText.measureText("…"), null));
        if (n > 0 && Character.isHighSurrogate(text.charAt(n - 1))) n--;
        text.getChars(0, n, ellipsized, 0);
        ellipsized[n] = '…';
        c.drawText(ellipsized, 0, n + 1, x, y, pText);
    }

    private void drawFlameIcon(Canvas c, float cx, float cy, float r, int col) {
        pFill.setStyle(Paint.Style.FILL);
        color(pFill, col);
        tmpPath.rewind();
        tmpPath.moveTo(cx - .22f * r, cy - r);
        tmpPath.cubicTo(cx + .95f * r, cy - .36f * r, cx + r, cy + .85f * r, cx, cy + r);
        tmpPath.cubicTo(cx - .75f * r, cy + r, cx - r, cy + .3f * r, cx - .65f * r, cy - .27f * r);
        tmpPath.lineTo(cx - .42f * r, cy + .06f * r);
        tmpPath.quadTo(cx - .08f * r, cy - .36f * r, cx - .22f * r, cy - r);
        tmpPath.close();
        c.drawPath(tmpPath, pFill);
    }

    private void drawThermoIcon(Canvas c, float cx, float cy, float r, int col) {
        pStroke.setStyle(Paint.Style.STROKE);
        pStroke.setStrokeWidth(2.8f);
        color(pStroke, col);
        pFill.setStyle(Paint.Style.FILL);
        color(pFill, col);
        c.drawRoundRect(cx - 4f, cy - r, cx + 4f, cy + r * 0.35f, 4f, 4f, pStroke);
        c.drawCircle(cx, cy + r * 0.55f, 6.2f, pFill);
    }

    private void drawBulbIcon(Canvas c, float cx, float cy, float r, int col, boolean filled) {
        pStroke.setStyle(Paint.Style.STROKE);
        pStroke.setStrokeWidth(2.6f);
        color(pStroke, col);
        if (filled) {
            pFill.setStyle(Paint.Style.FILL);
            color(pFill, opacity(col, .17f));
            c.drawCircle(cx, cy - r * .18f, r * .96f, pFill);
            color(pFill, col);
            c.drawCircle(cx, cy - r * .18f, r * .56f, pFill);
            color(pStroke, col == COL_AMBER ? 0xfffff1c0 : COL_GLASS);
            c.drawLine(cx - 3, cy - 4, cx, cy, pStroke);
            c.drawLine(cx, cy, cx + 3, cy - 4, pStroke);
            color(pStroke, col);
        } else {
            c.drawCircle(cx, cy - r * 0.18f, r * 0.56f, pStroke);
        }
        c.drawLine(cx - 5f, cy + r * 0.62f, cx + 5f, cy + r * 0.62f, pStroke);
        c.drawLine(cx - 3.5f, cy + r * 0.90f, cx + 3.5f, cy + r * 0.90f, pStroke);
    }

    private void drawMusicIcon(Canvas c, float cx, float cy, float r, int col) {
        pStroke.setStyle(Paint.Style.STROKE);
        pStroke.setStrokeWidth(2.8f);
        color(pStroke, col);
        pFill.setStyle(Paint.Style.FILL);
        color(pFill, col);
        c.drawCircle(cx - r * 0.45f, cy + r * 0.55f, 4.6f, pFill);
        c.drawCircle(cx + r * 0.45f, cy + r * 0.40f, 4.6f, pFill);
        c.drawLine(cx - r * 0.45f + 4f, cy + r * 0.50f, cx - r * 0.45f + 4f, cy - r * 0.65f, pStroke);
        c.drawLine(cx + r * 0.45f + 4f, cy + r * 0.35f, cx + r * 0.45f + 4f, cy - r * 0.80f, pStroke);
        c.drawLine(cx - r * 0.45f + 4f, cy - r * 0.65f, cx + r * 0.45f + 4f, cy - r * 0.80f, pStroke);
    }

    private void drawCameraIcon(Canvas c, float cx, float cy, float r, int col) {
        pStroke.setStyle(Paint.Style.STROKE);
        pStroke.setStrokeWidth(2.6f);
        color(pStroke, col);
        c.drawRoundRect(cx - r, cy - r * 0.68f, cx + r * 0.42f, cy + r * 0.68f, 4f, 4f, pStroke);
        tmpPath.rewind();
        tmpPath.moveTo(cx + r * 0.48f, cy - r * 0.28f);
        tmpPath.lineTo(cx + r * 1.02f, cy - r * 0.56f);
        tmpPath.lineTo(cx + r * 1.02f, cy + r * 0.56f);
        tmpPath.lineTo(cx + r * 0.48f, cy + r * 0.28f);
        tmpPath.close();
        c.drawPath(tmpPath, pStroke);
        pFill.setStyle(Paint.Style.FILL);
        color(pFill, col);
        c.drawCircle(cx - r * 0.30f, cy, r * 0.24f, pFill);
    }

    private void drawGearIcon(Canvas c, float cx, float cy, float r, int col) {
        pStroke.setStyle(Paint.Style.STROKE);
        pStroke.setStrokeWidth(2.8f);
        color(pStroke, col);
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
        color(pStroke, col);
        c.drawArc(cx - r, cy - r, cx + r, cy + r, -45f, 285f, false, pStroke);
        pFill.setStyle(Paint.Style.FILL);
        color(pFill, col);
        tmpPath.rewind();
        tmpPath.moveTo(cx + r * 0.95f, cy - r * 0.85f);
        tmpPath.lineTo(cx + r * 0.95f, cy - r * 0.15f);
        tmpPath.lineTo(cx + r * 0.28f, cy - r * 0.30f);
        tmpPath.close();
        c.drawPath(tmpPath, pFill);
    }

    private void drawMoonIcon(Canvas c, float cx, float cy, float r, int col) {
        pFill.setStyle(Paint.Style.FILL);
        color(pFill, col);
        tmpPath.rewind();
        tmpPath.moveTo(cx + .1f * r, cy - r);
        tmpPath.cubicTo(cx - 1.6f * r, cy - .7f * r, cx - .45f * r, cy + 1.9f * r, cx + r, cy + .35f * r);
        tmpPath.cubicTo(cx + .18f * r, cy + .62f * r, cx - .34f * r, cy - .35f * r, cx + .1f * r, cy - r);
        c.drawPath(tmpPath, pFill);
    }

    private void drawPlayIcon(Canvas c, float cx, float cy, float r, int col) {
        pFill.setStyle(Paint.Style.FILL);
        color(pFill, col);
        tmpPath.rewind();
        tmpPath.moveTo(cx - r * 0.55f, cy - r * 0.78f);
        tmpPath.lineTo(cx + r * 0.80f, cy);
        tmpPath.lineTo(cx - r * 0.55f, cy + r * 0.78f);
        tmpPath.close();
        c.drawPath(tmpPath, pFill);
    }

    private void drawPauseIcon(Canvas c, float cx, float cy, float r, int col) {
        pFill.setStyle(Paint.Style.FILL);
        color(pFill, col);
        c.drawRoundRect(cx - r * 0.62f, cy - r * 0.75f, cx - r * 0.16f, cy + r * 0.75f, 3f, 3f, pFill);
        c.drawRoundRect(cx + r * 0.16f, cy - r * 0.75f, cx + r * 0.62f, cy + r * 0.75f, 3f, 3f, pFill);
    }

    private void drawNextIcon(Canvas c, float cx, float cy, float r, int col) {
        pFill.setStyle(Paint.Style.FILL);
        color(pFill, col);
        tmpPath.rewind();
        tmpPath.moveTo(cx - r * 0.75f, cy - r * 0.65f);
        tmpPath.lineTo(cx + r * 0.35f, cy);
        tmpPath.lineTo(cx - r * 0.75f, cy + r * 0.65f);
        tmpPath.close();
        c.drawPath(tmpPath, pFill);
        c.drawRoundRect(cx + r * 0.42f, cy - r * 0.65f, cx + r * 0.75f, cy + r * 0.65f, 2f, 2f, pFill);
    }

    private void drawPrevIcon(Canvas c, float cx, float cy, float r, int col) {
        pFill.setStyle(Paint.Style.FILL);
        color(pFill, col);
        c.drawRoundRect(cx - r * 0.75f, cy - r * 0.65f, cx - r * 0.42f, cy + r * 0.65f, 2f, 2f, pFill);
        tmpPath.rewind();
        tmpPath.moveTo(cx + r * 0.75f, cy - r * 0.65f);
        tmpPath.lineTo(cx - r * 0.35f, cy);
        tmpPath.lineTo(cx + r * 0.75f, cy + r * 0.65f);
        tmpPath.close();
        c.drawPath(tmpPath, pFill);
    }

    private void drawStopIcon(Canvas c, float cx, float cy, float r, int col) {
        pFill.setStyle(Paint.Style.FILL);
        color(pFill, col);
        c.drawRoundRect(cx - r * 0.65f, cy - r * 0.65f, cx + r * 0.65f, cy + r * 0.65f, 3f, 3f, pFill);
    }
}
