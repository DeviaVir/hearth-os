package org.hearthos.panel;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;

/**
 * Private non-exported BroadcastReceiver for Android 7.0 PackageInstaller session results.
 * Eliminates intent-redirection risk on the exported MainActivity launcher by validating the
 * active session ID inside ThermostatService before launching PackageInstaller confirmation UI.
 */
public final class OtaInstallReceiver extends BroadcastReceiver {
    public static final String ACTION_RESULT = "org.hearthos.panel.INTERNAL_OTA_INSTALL_RESULT";

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || !ACTION_RESULT.equals(intent.getAction())) return;
        int sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1);
        int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -999);
        String msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
        Intent confirm = status == PackageInstaller.STATUS_PENDING_USER_ACTION
                ? (Intent) intent.getParcelableExtra(Intent.EXTRA_INTENT) : null;
        ThermostatService.handlePrivateOtaResult(context, sessionId, status, msg, confirm);
    }
}
