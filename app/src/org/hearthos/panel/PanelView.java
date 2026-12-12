package org.hearthos.panel;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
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
 * Thread-safe 720x720 dark-first hardware-accelerated Canvas UI for Shelly Wall Display Gen 1 (X1).
 *
 * Pass-2 UI thread-safety & usability hardening:
 *   - ALL state updates arrive as immutable ThermostatService.UiSnapshot objects applied strictly on
 *     the Android UI thread via post(Runnable) — zero cross-thread list/field races!
 *   - Dial drag preview stays strictly inside PanelView; commits ONCE on ACTION_UP and discards cleanly on ACTION_CANCEL.
 *   - Hue light drag holds the selected lightId (never mutates LightState or acts on wrong index if list refreshes).
 *   - Missing sensors display "--.-°" and "NO SENSOR" (never fabricated measurements).
 *   - System tab supports 1-tap full 32-char Bearer token reveal (auto-hides after 60s) + token rotation.
 *   - Lights & Music tabs support paging when >4 lights or >3 speakers exist.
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
        void onPairDiscoveredHue();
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

    private final UiActions actions;
    private final Paint pFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pStroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pText = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final SimpleDateFormat clockFmt = new SimpleDateFormat("HH:mm", Locale.US);

    // Owned STRICTLY by the Android UI thread!
    private long lastSnapshotSeq = -1L;
    private ThermostatService.UiSnapshot snap = new ThermostatService.UiSnapshot(
            0L, "Bedroom", "heat", "schedule",
            new ThermostatEngine.Decision(false, 21.0, null, "none", "initializing", false, false, false, false, false),
            Double.NaN, Double.NaN, Double.NaN, 100.0f, Double.NaN,
            false, false, false, "127.0.0.1", "", "v" + OtaManager.CURRENT_VERSION + " · Tap to Check",
            false, "", false, "", "Tap after pressing Hue Bridge link button",
            "", "",
            Collections.<HueBridgeClient.GroupState>emptyList(),
            Collections.<HueBridgeClient.LightState>emptyList(),
            Collections.<HueBridgeClient.SceneState>emptyList(),
            Collections.<BleBthomeScanner.DiscoveredSensor>emptyList(),
            CastClient.MediaSnapshot.disconnected("No Speaker", "", 8009),
            Collections.<CastClient.SpeakerInfo>emptyList(),
            "Chill Mix,Focus,Morning");

    private int activeTab = 0; // 0=Climate, 1=Lights, 2=Music, 3=Sensors, 4=System
    private int lightPage = 0;
    private int speakerPage = 0;
    private long tokenRevealUntilMonoMs = 0L;
    private float downX = -1f, downY = -1f;

    // Local-only drag state (owned strictly by UI thread)
    private boolean draggingDial = false;
    private double dialPreviewTargetC = 21.0;
    private String draggingLightId = null;
    private float draggingLightPct = 100f;
    private boolean draggingVolume = false;
    private float pendingVolume = 0.5f;
    private long lastDragDispatchMs = 0L;

    // 720x720 layout rects
    private final RectF modePillRect = new RectF(468, 22, 574, 64);
    private final RectF quickLightRect = new RectF(584, 22, 694, 64);
    private final RectF dialRect = new RectF(186, 102, 534, 450);
    private final RectF btnMinus = new RectF(108, 376, 198, 466);
    private final RectF btnPlus = new RectF(522, 376, 612, 466);
    private final RectF[] presetRects = new RectF[4];
    private final String[] presetNames = {"schedule", "boost", "eco", "away"};
    private final RectF[] tabRects = new RectF[5];
    private final RectF[] hueGroupRects = new RectF[3];
    private final RectF[] hueTileRects = new RectF[4];
    private final RectF hueNextPageRect = new RectF(612, 86, 692, 138);
    private final RectF[] colorTempRects = new RectF[4];
    private final int[] colorTempMireks = {454, 370, 286, 200};
    private final String[] colorTempLabels = {"2200K", "2700K", "3500K", "5000K"};
    private final RectF[] hueSceneRects = new RectF[4];
    private final RectF huePairBtnRect = new RectF(120, 350, 600, 444);
    private final RectF[] castSpeakerRects = new RectF[3];
    private final RectF castNextPageRect = new RectF(624, 86, 692, 140);
    private final RectF castPrevRect = new RectF(40, 326, 176, 418);
    private final RectF castPlayRect = new RectF(196, 320, 384, 424);
    private final RectF castNextRect = new RectF(404, 326, 540, 418);
    private final RectF castStopRect = new RectF(560, 326, 680, 418);
    private final RectF castVolBarRect = new RectF(28, 444, 566, 506);
    private final RectF castMuteRect = new RectF(580, 444, 692, 506);
    private final RectF[] castPresetRects = new RectF[3];
    private final RectF[] bleSensorRects = new RectF[3];
    private final RectF sysSleepRect = new RectF(28, 96, 348, 232);
    private final RectF sysOtaRect = new RectF(372, 96, 692, 232);
    private final RectF sysWifiRect = new RectF(28, 248, 692, 318);
    private final RectF sysTokenRevealRect = new RectF(28, 332, 480, 396);
    private final RectF sysTokenRotateRect = new RectF(496, 332, 692, 396);

    public PanelView(Context ctx, UiActions actions) {
        super(ctx);
        this.actions = actions;
        setBackgroundColor(Color.BLACK);
        pStroke.setStyle(Paint.Style.STROKE);
        pStroke.setStrokeCap(Paint.Cap.ROUND);

        for (int i = 0; i < 4; i++) {
            float x = 28 + i * 168;
            presetRects[i] = new RectF(x, 526, x + 156, 594);
            colorTempRects[i] = new RectF(x, 456, x + 156, 504);
            hueSceneRects[i] = new RectF(x, 520, x + 156, 592);
        }
        for (int i = 0; i < 5; i++) {
            float x = 20 + i * 138;
            tabRects[i] = new RectF(x, 622, x + 128, 694);
        }
        for (int i = 0; i < 3; i++) {
            float x = 28 + i * 192;
            hueGroupRects[i] = new RectF(x, 86, x + 184, 138);
            castSpeakerRects[i] = new RectF(x, 86, x + 184, 140);
            castPresetRects[i] = new RectF(28 + i * 224, 526, 28 + i * 224 + 212, 592);
            bleSensorRects[i] = new RectF(28, 118 + i * 110, 692, 214 + i * 110);
        }
        for (int i = 0; i < 4; i++) {
            int col = i % 2;
            int row = i / 2;
            float x = 28 + col * 344;
            float y = 152 + row * 146;
            hueTileRects[i] = new RectF(x, y, x + 320, y + 134);
        }
    }

    /** Thread-safe monotonic snapshot publication (ignores out-of-order stale snapshots M5). */
    public void postSnapshot(final ThermostatService.UiSnapshot next) {
        if (next == null) return;
        post(new Runnable() {
            @Override
            public void run() {
                if (next.seq >= lastSnapshotSeq) {
                    lastSnapshotSeq = next.seq;
                    snap = next;
                    invalidate();
                }
            }
        });
    }

    @Override
    protected void onDraw(Canvas c) {
        float sx = getWidth() / 720f;
        float sy = getHeight() / 720f;
        c.save();
        c.scale(sx, sy);

        if (snap.nightSleep) {
            drawNightSleep(c);
            c.restore();
            return;
        }

        c.drawColor(0xFF07090D);
        drawTopBar(c);
        if (activeTab == 0) drawClimateTab(c);
        else if (activeTab == 1) drawHueTab(c);
        else if (activeTab == 2) drawMusicTab(c);
        else if (activeTab == 3) drawSensorsTab(c);
        else drawSystemTab(c);
        drawBottomTabs(c);
        c.restore();
    }

    private void drawNightSleep(Canvas c) {
        c.drawColor(Color.BLACK);
        long minSlot = (System.currentTimeMillis() / 60_000L) % 12L;
        float ox = ((minSlot % 4L) - 1.5f) * 14f;
        float oy = ((minSlot / 4L) - 1.0f) * 14f;
        pText.setTextAlign(Paint.Align.CENTER);
        pText.setColor(0xFF281A10);
        pText.setTextSize(112f);
        c.drawText(clockFmt.format(new Date()), 360f + ox, 336f + oy, pText);

        pText.setColor(0xFF362214);
        pText.setTextSize(30f);
        String tempStr = snap.decision.currentTempC == null
                ? "--.-°"
                : String.format(Locale.US, "%.1f°", snap.decision.currentTempC);
        c.drawText(tempStr + " · " + snap.decision.state, 360f + ox, 404f + oy, pText);
    }

    private void drawTopBar(Canvas c) {
        pText.setTextAlign(Paint.Align.LEFT);
        pText.setColor(0xFFF3F6FB);
        pText.setTextSize(25f);
        c.drawText(snap.roomName + "  ·  " + clockFmt.format(new Date()), 30f, 52f, pText);

        pFill.setColor(snap.decision.relayOn ? 0x38FF9F43 : 0xFF141A26);
        c.drawRoundRect(modePillRect, 20, 20, pFill);
        pText.setTextAlign(Paint.Align.CENTER);
        pText.setColor(snap.decision.relayOn ? 0xFFFF9F43 : 0xFF8C97AC);
        pText.setTextSize(19f);
        c.drawText(snap.mode.toUpperCase(Locale.US), modePillRect.centerX(), modePillRect.centerY() + 7f, pText);

        boolean primaryOn = isPrimaryRoomLightOn();
        pFill.setColor(primaryOn ? 0x44FFCA58 : 0xFF141A26);
        c.drawRoundRect(quickLightRect, 20, 20, pFill);
        pText.setColor(primaryOn ? 0xFFFFD369 : 0xFF8C97AC);
        c.drawText(primaryOn ? "LIGHTS ON" : "LIGHTS", quickLightRect.centerX(), quickLightRect.centerY() + 7f, pText);
    }

    private boolean isPrimaryRoomLightOn() {
        List<HueBridgeClient.GroupState> groups = snap.hueGroups;
        if (!groups.isEmpty()) {
            if (snap.huePrimaryGroupId != null && !snap.huePrimaryGroupId.isEmpty()) {
                for (HueBridgeClient.GroupState g : groups) {
                    if (snap.huePrimaryGroupId.equals(g.groupId)) return g.on;
                }
            }
            return groups.get(0).on;
        }
        return false;
    }

    private void drawClimateTab(Canvas c) {
        ThermostatEngine.Decision dec = snap.decision;
        double displayTarget = draggingDial ? dialPreviewTargetC : dec.activeTargetC;

        pStroke.setStrokeWidth(24f);
        pStroke.setColor(0xFF1A2230);
        c.drawArc(dialRect, 140f, 260f, false, pStroke);

        float frac = (float) Math.max(0.0, Math.min(1.0, (displayTarget - 10.0) / 20.0));
        int arcColor = (snap.actuatorFault || snap.configCorrupt || dec.overtempLatched) ? 0xFFFF4D4F
                : ("frost_protect".equals(dec.state) ? 0xFF5CC8FF
                : (dec.relayOn ? 0xFFFF8C2E : 0xFF475569));
        pStroke.setColor(arcColor);
        c.drawArc(dialRect, 140f, 260f * frac, false, pStroke);

        double thumbRad = Math.toRadians(140.0 + 260.0 * frac);
        float tx = dialRect.centerX() + (float) (Math.cos(thumbRad) * (dialRect.width() / 2f));
        float ty = dialRect.centerY() + (float) (Math.sin(thumbRad) * (dialRect.height() / 2f));
        pFill.setColor(0xFFF3F6FB);
        c.drawCircle(tx, ty, 15f, pFill);

        pText.setTextAlign(Paint.Align.CENTER);
        pText.setColor(0xFFF3F6FB);
        pText.setTextSize(92f);
        String curStr = dec.currentTempC == null
                ? "--.-°"
                : String.format(Locale.US, "%.1f°", dec.currentTempC);
        c.drawText(curStr, 360f, 294f, pText);

        pText.setColor(0xFF8C97AC);
        pText.setTextSize(21f);
        String srcLabel = ThermostatEngine.SRC_BLE.equals(dec.activeSensor) ? "BLU H&T"
                : (ThermostatEngine.SRC_MQTT.equals(dec.activeSensor) ? "MQTT"
                : (ThermostatEngine.SRC_SHT3X.equals(dec.activeSensor) ? "SHT3x" : "NO SENSOR"));
        String humStr = Double.isNaN(snap.humidityPct) ? "--%" : String.format(Locale.US, "%.0f%%", snap.humidityPct);
        c.drawText(String.format(Locale.US, "%s · %s RH · %s", srcLabel, humStr, dec.state.toUpperCase(Locale.US)),
                360f, 336f, pText);

        pText.setColor(draggingDial ? 0xFFFFD369 : 0xFFFF9F43);
        pText.setTextSize(32f);
        c.drawText(String.format(Locale.US, "Target %.1f°", displayTarget), 360f, 392f, pText);

        if (snap.configCorrupt) {
            pFill.setColor(0x55FF3B30);
            c.drawRoundRect(new RectF(170, 408, 550, 442), 12, 12, pFill);
            pText.setColor(0xFFFF6961);
            pText.setTextSize(18f);
            c.drawText("CONFIG FAULT — HEATING DISABLED", 360f, 431f, pText);
        } else if (snap.actuatorFault) {
            pFill.setColor(0x55FF3B30);
            c.drawRoundRect(new RectF(180, 408, 540, 442), 12, 12, pFill);
            pText.setColor(0xFFFF6961);
            pText.setTextSize(18f);
            c.drawText("ACTUATOR FAULT — CHECK RELAY", 360f, 431f, pText);
        } else if (dec.overtempLatched) {
            pFill.setColor(0x55FF3B30);
            c.drawRoundRect(new RectF(170, 408, 550, 442), 12, 12, pFill);
            pText.setColor(0xFFFF6961);
            pText.setTextSize(18f);
            c.drawText("OVERTEMP LATCHED — COOLING DOWN", 360f, 431f, pText);
        } else if (dec.sensorDisagreement) {
            pFill.setColor(0x44FF9F43);
            c.drawRoundRect(new RectF(180, 408, 540, 442), 12, 12, pFill);
            pText.setColor(0xFFFFD369);
            pText.setTextSize(17f);
            c.drawText("SENSOR MISMATCH — SAFETY GUARD ON", 360f, 431f, pText);
        }

        // Tactile - / + buttons
        pFill.setColor(0xFF141B27);
        c.drawRoundRect(btnMinus, 45, 45, pFill);
        c.drawRoundRect(btnPlus, 45, 45, pFill);
        pText.setColor(0xFFF3F6FB);
        pText.setTextSize(48f);
        c.drawText("−", btnMinus.centerX(), btnMinus.centerY() + 16f, pText);
        c.drawText("+", btnPlus.centerX(), btnPlus.centerY() + 16f, pText);

        for (int i = 0; i < 4; i++) {
            boolean active = presetNames[i].equals(snap.preset);
            pFill.setColor(active ? 0x38FF9F43 : 0xFF131823);
            c.drawRoundRect(presetRects[i], 18, 18, pFill);
            pText.setColor(active ? 0xFFFF9F43 : 0xFF8C97AC);
            pText.setTextSize(22f);
            c.drawText(presetNames[i].toUpperCase(Locale.US), presetRects[i].centerX(), presetRects[i].centerY() + 8f, pText);
        }
    }

    private void drawHueTab(Canvas c) {
        if (!snap.huePaired) {
            RectF card = new RectF(44, 120, 676, 490);
            pFill.setColor(0xFF131823);
            c.drawRoundRect(card, 24, 24, pFill);
            pText.setTextAlign(Paint.Align.CENTER);
            pText.setColor(0xFFF3F6FB);
            pText.setTextSize(32f);
            c.drawText("Philips Hue Bridge v2 (Local)", 360f, 196f, pText);
            pText.setColor(0xFF8C97AC);
            pText.setTextSize(22f);
            String found = snap.discoveredHueIp.isEmpty()
                    ? "Scanning LAN (_hue._tcp.) or enter IP at :" + 8021
                    : "Discovered Bridge: " + snap.discoveredHueIp;
            c.drawText(found, 360f, 250f, pText);
            c.drawText(snap.huePairStatus, 360f, 296f, pText);

            pFill.setColor(0xFFFF9F43);
            c.drawRoundRect(huePairBtnRect, 20, 20, pFill);
            pText.setColor(0xFF07090D);
            pText.setTextSize(24f);
            c.drawText("PRESS LINK BUTTON → TAP TO PAIR", huePairBtnRect.centerX(), huePairBtnRect.centerY() + 9f, pText);
            return;
        }

        if (snap.hueLights.isEmpty()) {
            pText.setTextAlign(Paint.Align.CENTER);
            pText.setColor(0xFF8C97AC);
            pText.setTextSize(24f);
            c.drawText("Hue paired · Syncing lights (" + snap.huePairStatus + ")...", 360f, 320f, pText);
            return;
        }

        // Room/Zone quick toggles + page button if >4 lights
        for (int i = 0; i < Math.min(3, snap.hueGroups.size()); i++) {
            HueBridgeClient.GroupState g = snap.hueGroups.get(i);
            RectF r = hueGroupRects[i];
            pFill.setColor(g.on ? 0x38FFCA58 : 0xFF141A26);
            c.drawRoundRect(r, 16, 16, pFill);
            pText.setTextAlign(Paint.Align.CENTER);
            pText.setColor(g.on ? 0xFFFFD369 : 0xFF8C97AC);
            pText.setTextSize(18f);
            String label = g.name.length() > 11 ? g.name.substring(0, 10) + "…" : g.name;
            c.drawText(label + (g.on ? " ON" : ""), r.centerX(), r.centerY() + 7f, pText);
        }
        if (snap.hueLights.size() > 4) {
            pFill.setColor(0xFF1A2232);
            c.drawRoundRect(hueNextPageRect, 14, 14, pFill);
            pText.setTextAlign(Paint.Align.CENTER);
            pText.setColor(0xFFF3F6FB);
            pText.setTextSize(18f);
            int pages = (snap.hueLights.size() + 3) / 4;
            c.drawText((lightPage % pages + 1) + "/" + pages + " ▸", hueNextPageRect.centerX(), hueNextPageRect.centerY() + 6f, pText);
        }

        int pages = Math.max(1, (snap.hueLights.size() + 3) / 4);
        int startIdx = (lightPage % pages) * 4;
        for (int i = 0; i < 4 && (startIdx + i) < snap.hueLights.size(); i++) {
            HueBridgeClient.LightState l = snap.hueLights.get(startIdx + i);
            RectF r = hueTileRects[i];
            boolean isDraggingThis = l.id.equals(draggingLightId);
            boolean on = isDraggingThis || l.on;
            float bri = isDraggingThis ? draggingLightPct : l.brightness;

            pFill.setColor(on ? 0xFF211C15 : 0xFF131823);
            c.drawRoundRect(r, 20, 20, pFill);
            pText.setTextAlign(Paint.Align.LEFT);
            pText.setColor(0xFFF3F6FB);
            pText.setTextSize(23f);
            String nm = l.name.length() > 18 ? l.name.substring(0, 17) + "…" : l.name;
            c.drawText(nm, r.left + 18, r.top + 42, pText);
            pText.setColor(on ? 0xFFFFCA58 : 0xFF6B7280);
            pText.setTextSize(19f);
            c.drawText(on ? String.format(Locale.US, "ON · %d%% (slide to dim)", Math.round(bri)) : "OFF (tap)", r.left + 18, r.top + 74, pText);

            RectF barBg = new RectF(r.left + 18, r.bottom - 34, r.right - 18, r.bottom - 14);
            pFill.setColor(0xFF1E2636);
            c.drawRoundRect(barBg, 10, 10, pFill);
            if (on) {
                float w = barBg.width() * Math.max(0.05f, Math.min(1.0f, bri / 100f));
                pFill.setColor(0xFFFFCA58);
                c.drawRoundRect(new RectF(barBg.left, barBg.top, barBg.left + w, barBg.bottom), 10, 10, pFill);
            }
        }

        for (int i = 0; i < 4; i++) {
            pFill.setColor(0xFF141A26);
            c.drawRoundRect(colorTempRects[i], 14, 14, pFill);
            pText.setTextAlign(Paint.Align.CENTER);
            pText.setColor(i == 0 ? 0xFFFFA94D : (i == 1 ? 0xFFFFD369 : (i == 2 ? 0xFFE2E8F0 : 0xFF93C5FD)));
            pText.setTextSize(19f);
            c.drawText(colorTempLabels[i], colorTempRects[i].centerX(), colorTempRects[i].centerY() + 7f, pText);
        }

        for (int i = 0; i < Math.min(4, snap.hueScenes.size()); i++) {
            HueBridgeClient.SceneState sc = snap.hueScenes.get(i);
            pFill.setColor(sc.active ? 0x38FF9F43 : 0xFF131823);
            c.drawRoundRect(hueSceneRects[i], 16, 16, pFill);
            pText.setTextAlign(Paint.Align.CENTER);
            pText.setColor(sc.active ? 0xFFFF9F43 : 0xFFF3F6FB);
            pText.setTextSize(20f);
            String nm = sc.name.length() > 11 ? sc.name.substring(0, 10) + "…" : sc.name;
            c.drawText(nm, hueSceneRects[i].centerX(), hueSceneRects[i].centerY() + 7f, pText);
        }
    }

    private void drawMusicTab(Canvas c) {
        CastClient.MediaSnapshot ms = snap.mediaSnap;
        if (snap.castSpeakers.isEmpty()) {
            pFill.setColor(0xFF131823);
            c.drawRoundRect(new RectF(28, 86, 692, 140), 16, 16, pFill);
            pText.setTextAlign(Paint.Align.CENTER);
            pText.setColor(0xFF8C97AC);
            pText.setTextSize(19f);
            String label = ms.host.isEmpty()
                    ? "Scanning LAN for Google Home speakers (_googlecast._tcp.)"
                    : ("Speaker: " + ms.speakerName + " (" + ms.host + ":" + ms.port + ")");
            c.drawText(label, 360f, 120f, pText);
        } else {
            int pages = Math.max(1, (snap.castSpeakers.size() + 2) / 3);
            int startIdx = (speakerPage % pages) * 3;
            for (int i = 0; i < 3 && (startIdx + i) < snap.castSpeakers.size(); i++) {
                CastClient.SpeakerInfo sp = snap.castSpeakers.get(startIdx + i);
                RectF r = castSpeakerRects[i];
                boolean active = sp.host.equals(ms.host) && sp.port == ms.port;
                pFill.setColor(active ? 0x38FF5252 : 0xFF141A26);
                c.drawRoundRect(r, 16, 16, pFill);
                pText.setTextAlign(Paint.Align.CENTER);
                pText.setColor(active ? 0xFFFF8A80 : 0xFF8C97AC);
                pText.setTextSize(18f);
                String nm = sp.name.length() > 12 ? sp.name.substring(0, 11) + "…" : sp.name;
                c.drawText(nm, r.centerX(), r.centerY() + 7f, pText);
            }
            if (snap.castSpeakers.size() > 3) {
                pFill.setColor(0xFF1A2232);
                c.drawRoundRect(castNextPageRect, 14, 14, pFill);
                pText.setTextAlign(Paint.Align.CENTER);
                pText.setColor(0xFFF3F6FB);
                pText.setTextSize(17f);
                c.drawText((speakerPage % pages + 1) + "/" + pages + "▸", castNextPageRect.centerX(), castNextPageRect.centerY() + 6f, pText);
            }
        }

        RectF npCard = new RectF(28, 156, 692, 304);
        pFill.setColor(0xFF131823);
        c.drawRoundRect(npCard, 22, 22, pFill);

        boolean playing = "PLAYING".equals(ms.playerState);
        pFill.setColor(playing ? 0x38FF5252 : 0xFF1B2333);
        c.drawRoundRect(new RectF(48, 174, 310, 210), 14, 14, pFill);
        pText.setTextAlign(Paint.Align.LEFT);
        pText.setColor(playing ? 0xFFFF8A80 : 0xFF8C97AC);
        pText.setTextSize(18f);
        String appBadge = ms.appName + " · " + (ms.connected ? ms.playerState : "OFFLINE");
        if (appBadge.length() > 24) appBadge = appBadge.substring(0, 23) + "…";
        c.drawText(appBadge, 62f, 198f, pText);

        pText.setTextAlign(Paint.Align.RIGHT);
        pText.setColor(0xFF7C879C);
        pText.setTextSize(18f);
        c.drawText(ms.speakerName, 672f, 198f, pText);

        pText.setTextAlign(Paint.Align.LEFT);
        pText.setColor(0xFFF3F6FB);
        pText.setTextSize(30f);
        String title = ms.title == null || ms.title.isEmpty() ? "Ready for YouTube Music" : ms.title;
        if (title.length() > 30) title = title.substring(0, 29) + "…";
        c.drawText(title, 50f, 254f, pText);

        pText.setColor(0xFF9FB0C8);
        pText.setTextSize(21f);
        String sub = ms.artist == null || ms.artist.isEmpty()
                ? (ms.connected ? "Cast YouTube Music to control playback" : "Set speaker IP at http://" + snap.localIp + ":8021")
                : (ms.album.isEmpty() ? ms.artist : ms.artist + " · " + ms.album);
        if (sub.length() > 44) sub = sub.substring(0, 43) + "…";
        c.drawText(sub, 50f, 288f, pText);

        pFill.setColor(0xFF161D2B);
        c.drawRoundRect(castPrevRect, 20, 20, pFill);
        c.drawRoundRect(castNextRect, 20, 20, pFill);
        c.drawRoundRect(castStopRect, 20, 20, pFill);
        pFill.setColor(playing ? 0xFFFF5252 : 0xFFFF9F43);
        c.drawRoundRect(castPlayRect, 24, 24, pFill);

        pText.setTextAlign(Paint.Align.CENTER);
        pText.setColor(0xFFF3F6FB);
        pText.setTextSize(24f);
        c.drawText("PREV", castPrevRect.centerX(), castPrevRect.centerY() + 9f, pText);
        c.drawText("NEXT", castNextRect.centerX(), castNextRect.centerY() + 9f, pText);
        c.drawText("STOP", castStopRect.centerX(), castStopRect.centerY() + 9f, pText);
        pText.setColor(0xFF07090D);
        pText.setTextSize(28f);
        c.drawText(playing ? "PAUSE" : "PLAY", castPlayRect.centerX(), castPlayRect.centerY() + 10f, pText);

        float vol = draggingVolume ? pendingVolume : ms.volumeLevel;
        pFill.setColor(0xFF141A26);
        c.drawRoundRect(castVolBarRect, 18, 18, pFill);
        float fillW = Math.max(24f, castVolBarRect.width() * Math.max(0f, Math.min(1f, vol)));
        pFill.setColor(ms.muted ? 0xFF3A4458 : 0xFFFF9F43);
        c.drawRoundRect(new RectF(castVolBarRect.left, castVolBarRect.top, castVolBarRect.left + fillW, castVolBarRect.bottom), 18, 18, pFill);
        pText.setTextAlign(Paint.Align.LEFT);
        pText.setColor(0xFFF3F6FB);
        pText.setTextSize(21f);
        c.drawText(String.format(Locale.US, "Volume  %d%%%s", Math.round(vol * 100f), ms.muted ? "  (MUTED)" : ""),
                castVolBarRect.left + 20, castVolBarRect.centerY() + 8f, pText);

        pFill.setColor(ms.muted ? 0x44FF5252 : 0xFF141A26);
        c.drawRoundRect(castMuteRect, 18, 18, pFill);
        pText.setTextAlign(Paint.Align.CENTER);
        pText.setColor(ms.muted ? 0xFFFF8A80 : 0xFF8C97AC);
        pText.setTextSize(20f);
        c.drawText(ms.muted ? "UNMUTE" : "MUTE", castMuteRect.centerX(), castMuteRect.centerY() + 7f, pText);

        String[] presets = parsePresets(snap.castPresets);
        for (int i = 0; i < 3; i++) {
            RectF r = castPresetRects[i];
            pFill.setColor(0xFF131823);
            c.drawRoundRect(r, 16, 16, pFill);
            pText.setTextAlign(Paint.Align.CENTER);
            pText.setColor(0xFFE2E8F0);
            pText.setTextSize(20f);
            String pn = presets[i].length() > 14 ? presets[i].substring(0, 13) + "…" : presets[i];
            c.drawText("♪ " + pn, r.centerX(), r.centerY() + 7f, pText);
        }
    }

    private static String[] parsePresets(String csv) {
        String[] out = {"Chill Mix", "Focus", "Morning"};
        if (csv != null && !csv.trim().isEmpty()) {
            String[] parts = csv.split(",");
            for (int i = 0; i < 3; i++) {
                String v = i < parts.length ? parts[i].trim() : "";
                if (!v.isEmpty()) out[i] = v;
            }
        }
        return out;
    }

    private void drawSensorsTab(Canvas c) {
        pText.setTextAlign(Paint.Align.LEFT);
        pText.setColor(0xFF8C97AC);
        pText.setTextSize(18f);
        String bleHdr = snap.bleLastError.isEmpty()
                ? "Passive BTHome v2 (0xFCD2) · Tap sensor to bind"
                : ("BLE Status: " + snap.bleLastError);
        c.drawText(bleHdr, 32f, 104f, pText);

        if (snap.bleSensors.isEmpty()) {
            pFill.setColor(0xFF131823);
            c.drawRoundRect(new RectF(28, 120, 692, 240), 20, 20, pFill);
            pText.setColor(0xFFF3F6FB);
            pText.setTextSize(24f);
            c.drawText("Scanning for Shelly BLU H&T...", 50f, 168f, pText);
            pText.setColor(0xFF8C97AC);
            pText.setTextSize(19f);
            c.drawText("Press BLU H&T button to wake; explicit MAC binding required.", 50f, 206f, pText);
        } else {
            long nowMonoSec = SystemClock.elapsedRealtime() / 1000L;
            for (int i = 0; i < Math.min(3, snap.bleSensors.size()); i++) {
                BleBthomeScanner.DiscoveredSensor s = snap.bleSensors.get(i);
                RectF r = bleSensorRects[i];
                boolean bound = snap.boundBleMac.equalsIgnoreCase(s.mac);
                pFill.setColor(bound ? 0xFF211C15 : 0xFF131823);
                c.drawRoundRect(r, 18, 18, pFill);
                pText.setTextAlign(Paint.Align.LEFT);
                pText.setColor(0xFFF3F6FB);
                pText.setTextSize(21f);
                c.drawText(s.name + " [" + s.mac + "]" + (bound ? " ★ BOUND" : " (Tap)"), r.left + 18, r.top + 38, pText);
                pText.setColor(0xFFFF9F43);
                pText.setTextSize(19f);
                long age = Math.max(0L, nowMonoSec - s.lastSeenMonoSec);
                c.drawText(String.format(Locale.US, "%.1f°C · %.0f%% RH · Bat %d%% · %d dBm · %ds ago",
                        s.temperatureC, s.humidityPct, s.batteryPct, s.rssi, age), r.left + 18, r.top + 74, pText);
            }
        }

        RectF hwCard = new RectF(28, 456, 692, 594);
        pFill.setColor(0xFF111620);
        c.drawRoundRect(hwCard, 18, 18, pFill);
        pText.setTextAlign(Paint.Align.LEFT);
        pText.setColor(0xFFF3F6FB);
        pText.setTextSize(22f);
        c.drawText("Internal SHT3x & MT6580 Health", 50f, 496f, pText);
        pText.setColor(0xFF8C97AC);
        pText.setTextSize(19f);
        String shtLine = Double.isNaN(snap.sht3xCompC)
                ? "SHT3x: UNAVAILABLE (no valid reading yet)"
                : String.format(Locale.US, "SHT3x Comp: %.2f°C (Raw: %.2f°C) · %.0f%% RH",
                        snap.sht3xCompC, snap.sht3xRawC, Double.isNaN(snap.humidityPct) ? 0.0 : snap.humidityPct);
        c.drawText(shtLine, 50f, 534f, pText);
        String cpuStr = Double.isNaN(snap.cpuTempC) ? "--.-°C" : String.format(Locale.US, "%.1f°C", snap.cpuTempC);
        c.drawText(String.format(Locale.US, "CPU: %s · Lux: %.0f lx · Relay 0: %s",
                cpuStr, snap.ambientLux, snap.decision.relayOn ? "ON" : "OFF"), 50f, 568f, pText);
    }

    private void drawSystemTab(Canvas c) {
        pFill.setColor(0xFF131823);
        c.drawRoundRect(sysSleepRect, 20, 20, pFill);
        pFill.setColor(snap.otaUpdateReady ? 0x38FF9F43 : 0xFF131823);
        c.drawRoundRect(sysOtaRect, 20, 20, pFill);
        pFill.setColor(0xFF131823);
        c.drawRoundRect(sysWifiRect, 18, 18, pFill);
        c.drawRoundRect(sysTokenRevealRect, 16, 16, pFill);
        c.drawRoundRect(sysTokenRotateRect, 16, 16, pFill);

        pText.setTextAlign(Paint.Align.LEFT);
        pText.setColor(0xFFF3F6FB);
        pText.setTextSize(24f);
        c.drawText("Night Mode", sysSleepRect.left + 20, sysSleepRect.top + 46, pText);
        c.drawText("Signed OTA", sysOtaRect.left + 20, sysOtaRect.top + 46, pText);

        pText.setColor(0xFF8C97AC);
        pText.setTextSize(17f);
        c.drawText("Tap for pitch-black sleep", sysSleepRect.left + 20, sysSleepRect.top + 82, pText);
        c.drawText(String.format(Locale.US, "Lux: %.0f lx (dim wake)", snap.ambientLux), sysSleepRect.left + 20, sysSleepRect.top + 114, pText);
        pText.setColor(snap.otaUpdateReady ? 0xFFFFD369 : 0xFF8C97AC);
        c.drawText(snap.otaStatus, sysOtaRect.left + 20, sysOtaRect.top + 82, pText);
        pText.setColor(0xFF8C97AC);
        c.drawText("DeviaVir/hearth-os (Ed25519)", sysOtaRect.left + 20, sysOtaRect.top + 114, pText);

        pText.setTextAlign(Paint.Align.CENTER);
        pText.setColor(0xFF7AD3FF);
        pText.setTextSize(21f);
        c.drawText("Open Android Wi-Fi & Network Settings", sysWifiRect.centerX(), sysWifiRect.centerY() + 7f, pText);

        boolean revealed = SystemClock.elapsedRealtime() < tokenRevealUntilMonoMs;
        pText.setColor(revealed ? 0xFFFFD369 : 0xFFF3F6FB);
        pText.setTextSize(19f);
        c.drawText(revealed ? "Hide Panel Bearer Token" : "Tap to Reveal Full LAN Bearer Token (60s)",
                sysTokenRevealRect.centerX(), sysTokenRevealRect.centerY() + 7f, pText);
        pText.setColor(0xFFFF8A80);
        c.drawText("Rotate Token", sysTokenRotateRect.centerX(), sysTokenRotateRect.centerY() + 7f, pText);

        RectF infoCard = new RectF(28, 412, 692, 594);
        pFill.setColor(0xFF111620);
        c.drawRoundRect(infoCard, 20, 20, pFill);
        pText.setTextAlign(Paint.Align.LEFT);
        pText.setColor(0xFFF3F6FB);
        pText.setTextSize(21f);
        c.drawText("Local Web Portal:  http://" + snap.localIp + ":8021", 48f, 452f, pText);

        pText.setColor(0xFFFF9F43);
        pText.setTextSize(revealed ? 18f : 19f);
        String tokDisplay = revealed
                ? ("Bearer Token:  " + snap.apiTokenFull)
                : ("Bearer Token:  " + snap.apiTokenFull.substring(0, Math.min(8, snap.apiTokenFull.length())) + "•••••••••••••••••••••••• (hidden)");
        c.drawText(tokDisplay, 48f, 496f, pText);

        pText.setColor(0xFF8C97AC);
        pText.setTextSize(18f);
        c.drawText("Configure Hue, BLU H&T, MQTT auth & Google Home Cast.", 48f, 536f, pText);
        c.drawText("HearthOS v" + OtaManager.CURRENT_VERSION + " · Shelly X1 (MT6580) · 0 Cloud Sockets", 48f, 570f, pText);
    }

    private void drawBottomTabs(Canvas c) {
        String[] labels = {"Climate", "Lights", "Music", "Sensors", "System"};
        for (int i = 0; i < 5; i++) {
            boolean sel = (i == activeTab);
            pFill.setColor(sel ? 0xFF1E2636 : 0xFF111620);
            c.drawRoundRect(tabRects[i], 16, 16, pFill);
            pText.setTextAlign(Paint.Align.CENTER);
            pText.setColor(sel ? 0xFFF3F6FB : 0xFF7C879C);
            pText.setTextSize(20f);
            c.drawText(labels[i], tabRects[i].centerX(), tabRects[i].centerY() + 7f, pText);
        }
    }

    private double angleToTargetC(float x, float y) {
        double deg = Math.toDegrees(Math.atan2(y - dialRect.centerY(), x - dialRect.centerX()));
        if (deg < 0) deg += 360.0;
        double rel = deg - 140.0;
        if (rel < 0) rel += 360.0;
        if (rel > 260.0) rel = (rel < 310.0) ? 260.0 : 0.0;
        double raw = 10.0 + (rel / 260.0) * 20.0;
        return Math.round(raw * 2.0) / 2.0;
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        float x = ev.getX() * (720f / Math.max(1, getWidth()));
        float y = ev.getY() * (720f / Math.max(1, getHeight()));
        int action = ev.getAction();

        if (snap.nightSleep) {
            if (action == MotionEvent.ACTION_UP) actions.onWake();
            return true;
        }
        actions.onUserInteraction();

        if (action == MotionEvent.ACTION_CANCEL) {
            // Discard local previews cleanly on cancelled gestures (zero phantom thermostat changes!)
            draggingDial = false;
            draggingLightId = null;
            draggingVolume = false;
            invalidate();
            return true;
        }

        if (action == MotionEvent.ACTION_DOWN) {
            downX = x;
            downY = y;
            draggingDial = false;
            draggingLightId = null;
            draggingVolume = false;
            if (activeTab == 0) {
                float dx = x - dialRect.centerX();
                float dy = y - dialRect.centerY();
                float dist = (float) Math.hypot(dx, dy);
                if (dist >= 120f && dist <= 210f && y < 385f) {
                    draggingDial = true;
                    dialPreviewTargetC = angleToTargetC(x, y);
                    invalidate();
                    return true;
                }
            } else if (activeTab == 1 && snap.huePaired && !snap.hueLights.isEmpty()) {
                int pages = Math.max(1, (snap.hueLights.size() + 3) / 4);
                int startIdx = (lightPage % pages) * 4;
                for (int i = 0; i < 4 && (startIdx + i) < snap.hueLights.size(); i++) {
                    RectF r = hueTileRects[i];
                    if (r.contains(x, y) && y >= r.bottom - 52) {
                        HueBridgeClient.LightState l = snap.hueLights.get(startIdx + i);
                        draggingLightId = l.id;
                        draggingLightPct = Math.max(5f, Math.min(100f, ((x - (r.left + 18)) / (r.width() - 36)) * 100f));
                        invalidate();
                        return true;
                    }
                }
            } else if (activeTab == 2 && castVolBarRect.contains(x, y)) {
                draggingVolume = true;
                pendingVolume = Math.max(0.0f, Math.min(1.0f, (x - castVolBarRect.left) / castVolBarRect.width()));
                invalidate();
                return true;
            }
            return true;
        }

        if (action == MotionEvent.ACTION_MOVE) {
            if (draggingDial) {
                double next = angleToTargetC(x, y);
                if (next != dialPreviewTargetC) {
                    dialPreviewTargetC = next;
                    invalidate();
                }
                return true;
            }
            if (draggingLightId != null) {
                int pages = Math.max(1, (snap.hueLights.size() + 3) / 4);
                int startIdx = (lightPage % pages) * 4;
                for (int i = 0; i < 4 && (startIdx + i) < snap.hueLights.size(); i++) {
                    if (snap.hueLights.get(startIdx + i).id.equals(draggingLightId)) {
                        RectF r = hueTileRects[i];
                        draggingLightPct = Math.max(5f, Math.min(100f, ((x - (r.left + 18)) / (r.width() - 36)) * 100f));
                        invalidate();
                        long now = SystemClock.elapsedRealtime();
                        if (now - lastDragDispatchMs > 150) {
                            lastDragDispatchMs = now;
                            actions.onDimHueLight(draggingLightId, draggingLightPct);
                        }
                        break;
                    }
                }
                return true;
            }
            if (draggingVolume) {
                pendingVolume = Math.max(0.0f, Math.min(1.0f, (x - castVolBarRect.left) / castVolBarRect.width()));
                invalidate();
                long now = SystemClock.elapsedRealtime();
                if (now - lastDragDispatchMs > 150) {
                    lastDragDispatchMs = now;
                    actions.onCastVolume(pendingVolume);
                }
                return true;
            }
            return true;
        }

        if (action != MotionEvent.ACTION_UP) return true;

        if (draggingDial) {
            draggingDial = false;
            actions.onSetTarget(dialPreviewTargetC);
            invalidate();
            return true;
        }
        if (draggingLightId != null) {
            String lid = draggingLightId;
            float pct = draggingLightPct;
            draggingLightId = null;
            actions.onDimHueLight(lid, pct);
            invalidate();
            return true;
        }
        if (draggingVolume) {
            draggingVolume = false;
            pendingVolume = Math.max(0.0f, Math.min(1.0f, (x - castVolBarRect.left) / castVolBarRect.width()));
            actions.onCastVolume(pendingVolume);
            invalidate();
            return true;
        }

        // M8: Require DOWN and UP inside sensitive controls to prevent accidental slide activation
        if (modePillRect.contains(x, y) && modePillRect.contains(downX, downY)) { actions.onCycleMode(); return true; }
        if (quickLightRect.contains(x, y) && quickLightRect.contains(downX, downY)) { actions.onQuickToggleRoomLights(); return true; }

        for (int i = 0; i < 5; i++) {
            if (tabRects[i].contains(x, y)) {
                if (activeTab == 4 && i != 4) tokenRevealUntilMonoMs = 0L; // L6: hide token when leaving System tab
                activeTab = i;
                invalidate();
                return true;
            }
        }

        if (activeTab == 0) {
            if (btnMinus.contains(x, y)) actions.onDeltaTarget(-0.5);
            else if (btnPlus.contains(x, y)) actions.onDeltaTarget(+0.5);
            else {
                for (int i = 0; i < 4; i++) {
                    if (presetRects[i].contains(x, y)) actions.onSelectPreset(presetNames[i]);
                }
            }
        } else if (activeTab == 1) {
            if (!snap.huePaired) {
                if (huePairBtnRect.contains(x, y)) actions.onPairDiscoveredHue();
                return true;
            }
            if (snap.hueLights.size() > 4 && hueNextPageRect.contains(x, y)) {
                lightPage++;
                invalidate();
                return true;
            }
            for (int i = 0; i < Math.min(3, snap.hueGroups.size()); i++) {
                if (hueGroupRects[i].contains(x, y)) {
                    HueBridgeClient.GroupState g = snap.hueGroups.get(i);
                    actions.onToggleHueGroup(g.groupId, !g.on);
                    return true;
                }
            }
            int pages = Math.max(1, (snap.hueLights.size() + 3) / 4);
            int startIdx = (lightPage % pages) * 4;
            for (int i = 0; i < 4 && (startIdx + i) < snap.hueLights.size(); i++) {
                if (hueTileRects[i].contains(x, y)) {
                    HueBridgeClient.LightState l = snap.hueLights.get(startIdx + i);
                    actions.onToggleHueLight(l.id, !l.on);
                    return true;
                }
            }
            for (int i = 0; i < 4; i++) {
                if (colorTempRects[i].contains(x, y)) {
                    actions.onSetHueColorTemp(colorTempMireks[i]);
                    return true;
                }
            }
            for (int i = 0; i < Math.min(4, snap.hueScenes.size()); i++) {
                if (hueSceneRects[i].contains(x, y)) {
                    actions.onRecallHueScene(snap.hueScenes.get(i).id);
                    return true;
                }
            }
        } else if (activeTab == 2) {
            if (snap.castSpeakers.size() > 3 && castNextPageRect.contains(x, y)) {
                speakerPage++;
                invalidate();
                return true;
            }
            int pages = Math.max(1, (snap.castSpeakers.size() + 2) / 3);
            int startIdx = (speakerPage % pages) * 3;
            for (int i = 0; i < 3 && (startIdx + i) < snap.castSpeakers.size(); i++) {
                if (castSpeakerRects[i].contains(x, y)) {
                    actions.onSelectCastSpeaker(snap.castSpeakers.get(startIdx + i));
                    return true;
                }
            }
            if (castPrevRect.contains(x, y)) { actions.onCastPrev(); return true; }
            if (castPlayRect.contains(x, y)) { actions.onCastPlayPause(); return true; }
            if (castNextRect.contains(x, y)) { actions.onCastNext(); return true; }
            if (castStopRect.contains(x, y)) { actions.onCastStop(); return true; }
            if (castMuteRect.contains(x, y)) { actions.onCastToggleMute(); return true; }
            String[] presets = parsePresets(snap.castPresets);
            for (int i = 0; i < 3; i++) {
                if (castPresetRects[i].contains(x, y)) {
                    actions.onCastPreset(presets[i]);
                    return true;
                }
            }
        } else if (activeTab == 3) {
            for (int i = 0; i < Math.min(3, snap.bleSensors.size()); i++) {
                if (bleSensorRects[i].contains(x, y)) {
                    String mac = snap.bleSensors.get(i).mac;
                    actions.onBindBleSensor(mac.equalsIgnoreCase(snap.boundBleMac) ? "" : mac);
                    return true;
                }
            }
        } else if (activeTab == 4) {
            if (sysSleepRect.contains(x, y) && sysSleepRect.contains(downX, downY)) actions.onToggleSleep();
            else if (sysOtaRect.contains(x, y) && sysOtaRect.contains(downX, downY)) actions.onOtaButtonTap();
            else if (sysWifiRect.contains(x, y) && sysWifiRect.contains(downX, downY)) actions.onOpenWifiSettings();
            else if (sysTokenRevealRect.contains(x, y) && sysTokenRevealRect.contains(downX, downY)) {
                long now = SystemClock.elapsedRealtime();
                tokenRevealUntilMonoMs = (now < tokenRevealUntilMonoMs) ? 0L : (now + 60_000L);
                invalidate();
            } else if (sysTokenRotateRect.contains(x, y) && sysTokenRotateRect.contains(downX, downY)) {
                actions.onRotateApiToken();
                tokenRevealUntilMonoMs = SystemClock.elapsedRealtime() + 60_000L;
                invalidate();
            }
        }
        return true;
    }
}
