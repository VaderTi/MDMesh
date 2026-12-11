package com.mdmesh.notificationrules;

import android.app.NotificationManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;
import android.util.Log;

/** Requests reconnection after the current user unlocks or the application is updated. */
public final class RestoreListenerReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action) && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) return;
        ComponentName component = new ComponentName(context, NotificationMonitor.class);
        if (!hasListenerAccess(context, component)) return;
        try {
            NotificationListenerService.requestRebind(component);
        } catch (RuntimeException e) {
            Log.w("NotificationRules", "Cannot request notification listener reconnection", e);
        }
    }

    static boolean hasListenerAccess(Context context, ComponentName component) {
        if (Build.VERSION.SDK_INT >= 27) {
            return context.getSystemService(NotificationManager.class).isNotificationListenerAccessGranted(component);
        }
        String enabled = Settings.Secure.getString(context.getContentResolver(), "enabled_notification_listeners");
        if (enabled == null) return false;
        for (String entry : enabled.split(":")) {
            if (component.equals(ComponentName.unflattenFromString(entry))) return true;
        }
        return false;
    }
}
