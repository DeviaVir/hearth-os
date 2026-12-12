package org.hearthos.panel;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Starts foreground ThermostatService immediately on BOTH device boot AND OTA self-replacement
 * (ACTION_MY_PACKAGE_REPLACED) so heating supervision resumes immediately with zero manual steps.
 */
public final class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            return;
        }

        try {
            context.startService(new Intent(context, ThermostatService.class));
        } catch (Exception ignored) {
        }

        try {
            Intent launch = new Intent(context, MainActivity.class);
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(launch);
        } catch (Exception ignored) {
        }
    }
}
