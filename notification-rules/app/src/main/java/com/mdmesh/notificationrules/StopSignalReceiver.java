package com.mdmesh.notificationrules;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public final class StopSignalReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        NotificationMonitor.stopSignal(context);
    }
}
