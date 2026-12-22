package org.hearthos.panel;

import android.Manifest;
import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.os.IBinder;
import android.provider.Settings;
import android.view.View;
import android.view.WindowManager;

/**
 * Pure UI-shell Kiosk Home Activity bound to ThermostatService.
 *
 * Hardening:
 *   - PackageInstaller callbacks are routed exclusively to non-exported OtaInstallReceiver (zero launcher intent-redirection).
 *   - Tracks bindRequested separately from ServiceConnection callback and removes UI listener by identity.
 *   - Restarts BLE scanner immediately upon runtime location permission grant.
 *   - Ignores Back press and re-applies immersive mode on focus regain.
 */
public final class MainActivity extends Activity implements PanelView.UiActions, ThermostatService.UiListener {
    private static final int REQ_LOCATION_PERM = 401;

    private PanelView panelView;
    private ThermostatService service;
    private boolean bindRequested = false;
    private boolean isResumed = false;

    private final ServiceConnection conn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            service = ((ThermostatService.LocalBinder) binder).getService();
            service.setPanelForeground(isResumed);
            service.setUiListener(MainActivity.this);
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            service = null;
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        enterImmersiveMode();

        panelView = new PanelView(this, this);
        setContentView(panelView);

        if (checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            try {
                requestPermissions(new String[]{
                        Manifest.permission.ACCESS_COARSE_LOCATION,
                        Manifest.permission.ACCESS_FINE_LOCATION}, REQ_LOCATION_PERM);
            } catch (Exception ignored) {
            }
        }

        Intent svcIntent = new Intent(this, ThermostatService.class);
        try { startService(svcIntent); } catch (Exception ignored) {}
        bindRequested = bindService(svcIntent, conn, Context.BIND_AUTO_CREATE);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_LOCATION_PERM && service != null) {
            service.restartBleScan();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        isResumed = true;
        if (service != null) service.setPanelForeground(true);
    }

    @Override
    protected void onPause() {
        isResumed = false;
        if (service != null) service.setPanelForeground(false);
        super.onPause();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) enterImmersiveMode();
    }

    @Override
    public void onBackPressed() {
        // Kiosk Home launcher ignores hardware Back press
    }

    private void enterImmersiveMode() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    @Override
    public void onSnapshot(ThermostatService.UiSnapshot snapshot) {
        if (panelView != null) {
            panelView.postSnapshot(snapshot);
        }
    }

    @Override
    public void onCameraFrame(Bitmap frame, CameraStreamClient.CameraSnapshot camSnap) {
        if (panelView != null) {
            panelView.postCameraFrame(frame, camSnap);
        }
    }

    @Override public void onSetTarget(double targetC) { if (service != null) service.setTarget(targetC); }
    @Override public void onDeltaTarget(double deltaC) { if (service != null) service.deltaEffectiveTarget(deltaC); }
    @Override public void onSelectPreset(String preset) { if (service != null) service.selectPreset(preset); }
    @Override public void onCycleMode() { if (service != null) service.cycleMode(); }
    @Override public void onQuickToggleRoomLights() { if (service != null) service.quickToggleRoomLights(); }
    @Override public void onToggleSleep() { if (service != null) service.toggleSleep(); }
    @Override public void onWake() { if (service != null) service.wakeFromSleep(); }
    @Override public void onToggleNightHours() { if (service != null) service.toggleNightHoursEnabled(); }
    @Override public void onAdjustNightStart(int deltaMin) { if (service != null) service.adjustNightStartMinute(deltaMin); }
    @Override public void onAdjustNightEnd(int deltaMin) { if (service != null) service.adjustNightEndMinute(deltaMin); }
    @Override public void onToggleWeekendWork() { if (service != null) service.toggleWeekendWorkEnabled(); }
    @Override public void onAdjustWorkStart(int deltaMin) { if (service != null) service.adjustWorkStartMinute(deltaMin); }
    @Override public void onAdjustWorkEnd(int deltaMin) { if (service != null) service.adjustWorkEndMinute(deltaMin); }
    @Override public void onAdjustWorkTarget(double deltaC) { if (service != null) service.adjustWorkTargetC(deltaC); }
    @Override public void onAdjustFallbackTarget(double deltaC) { if (service != null) service.adjustFallbackTargetC(deltaC); }
    @Override public void onToggleEarlyStart() { if (service != null) service.toggleEarlyStartEnabled(); }
    @Override public void onToggleOpenWindow() { if (service != null) service.toggleOpenWindowEnabled(); }
    @Override public void onToggleProximityWake() { if (service != null) service.toggleProximityWakeEnabled(); }
    @Override public void onCycleHueMotionSensor() { if (service != null) service.cycleHueMotionSensor(); }
    @Override public void onRefreshCastSpeakers() { if (service != null) service.refreshCastSpeakers(); }
    @Override public void onUserInteraction() { if (service != null) service.recordInteraction(); }
    @Override public void onPairDiscoveredHue(String preferredIp) { if (service != null) service.pairHueBridge(preferredIp); }
    @Override public void onToggleHueGroup(String g, boolean s) { if (service != null) service.toggleHueGroup(g, s); }
    @Override public void onToggleHueLight(String id, boolean s) { if (service != null) service.toggleHueLight(id, s); }
    @Override public void onDimHueLight(String id, float b) { if (service != null) service.dimHueLight(id, b); }
    @Override public void onSetHueColorTemp(String groupId, int mirek) { if (service != null) service.setHueColorTempForGroup(groupId, mirek); }
    @Override public void onRecallHueScene(String id) { if (service != null) service.recallHueScene(id); }
    @Override public void onBindBleSensor(String mac) { if (service != null) service.bindBleSensor(mac); }
    @Override public void onSelectCastSpeaker(CastClient.SpeakerInfo sp) { if (service != null) service.selectCastSpeaker(sp); }
    @Override public void onCastPlayPause() { if (service != null) service.castPlayPause(); }
    @Override public void onCastNext() { if (service != null) service.castNext(); }
    @Override public void onCastPrev() { if (service != null) service.castPrev(); }
    @Override public void onCastStop() { if (service != null) service.castStop(); }
    @Override public void onCastVolume(float level) { if (service != null) service.castVolume(level); }
    @Override public void onCastToggleMute() { if (service != null) service.castToggleMute(); }
    @Override public void onCastPreset(String name) { if (service != null) service.castPreset(name); }
    @Override public void onOtaButtonTap() { if (service != null) service.onOtaButtonTap(); }
    @Override public void onToggleAutoOta() { if (service != null) service.toggleAutoOta(); }
    @Override public void onToggleAdbWifi() { if (service != null) service.toggleAdbWifi(); }
    @Override public void onToggleMediaTabMode() { if (service != null) service.toggleMediaTabMode(); }
    @Override public void onCycleCamera() { if (service != null) service.cycleCamera(); }
    @Override public void onToggleCameraCropMode() { if (service != null) service.toggleCameraCropMode(); }
    @Override public void onRefreshCamera() { if (service != null) service.refreshCameraStream(); }
    @Override public void onDismissCameraRing() { if (service != null) service.dismissCameraRing(); }
    @Override public void onCameraTabVisibilityChanged(boolean visible) { if (service != null) service.setCameraTabVisible(visible); }
    @Override public void onRotateApiToken() { if (service != null) service.rotateApiToken(); }

    @Override
    public void onOpenWifiSettings() {
        if (service != null) service.setPanelForeground(false);
        try {
            startActivity(new Intent(Settings.ACTION_SETTINGS));
        } catch (Exception ignored) {
            try { startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS)); } catch (Exception ignored2) {}
        }
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= TRIM_MEMORY_UI_HIDDEN && panelView != null) {
            panelView.destroyDrawingCache();
        }
    }

    @Override
    protected void onDestroy() {
        if (service != null) service.clearUiListener(this);
        if (bindRequested) {
            try { unbindService(conn); } catch (Exception ignored) {}
            bindRequested = false;
        }
        service = null;
        super.onDestroy();
    }
}
