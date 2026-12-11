package com.mdmesh.notificationrules;

import android.app.NotificationManager;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.os.Build;
import android.os.VibrationAttributes;
import android.os.VibrationEffect;
import android.os.Vibrator;

final class VibrationAction {
    private VibrationAction() { }

    static String play(Context context, int durationSeconds) {
        NotificationManager notifications = context.getSystemService(NotificationManager.class);
        AudioManager audio = context.getSystemService(AudioManager.class);
        if (notifications.getCurrentInterruptionFilter() != NotificationManager.INTERRUPTION_FILTER_ALL)
            return context.getString(com.mdmesh.notificationrules.R.string.vibration_skipped_dnd);
        if (audio.getRingerMode() == AudioManager.RINGER_MODE_SILENT)
            return context.getString(com.mdmesh.notificationrules.R.string.vibration_skipped_silent);
        Vibrator vibrator = (Vibrator) context.getSystemService(Context.VIBRATOR_SERVICE);
        if (vibrator == null || !vibrator.hasVibrator()) return context.getString(com.mdmesh.notificationrules.R.string.vibration_unavailable);
        try {
            long remaining = Math.max(1, Math.min(30, durationSeconds)) * 1000L;
            java.util.ArrayList<Long> timings = new java.util.ArrayList<>();
            timings.add(0L);
            boolean vibrating = true;
            while (remaining > 0) {
                long interval = Math.min(vibrating ? 300L : 200L, remaining);
                timings.add(interval); remaining -= interval; vibrating = !vibrating;
            }
            long[] pattern = new long[timings.size()];
            for (int i = 0; i < pattern.length; i++) pattern[i] = timings.get(i);
            VibrationEffect effect = VibrationEffect.createWaveform(pattern, -1);
            if (Build.VERSION.SDK_INT >= 33) {
                vibrator.vibrate(effect, new VibrationAttributes.Builder().setUsage(VibrationAttributes.USAGE_NOTIFICATION).build());
            } else {
                vibrator.vibrate(effect, new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION).build());
            }
            return context.getString(com.mdmesh.notificationrules.R.string.vibration_requested);
        } catch (RuntimeException e) {
            return context.getString(com.mdmesh.notificationrules.R.string.vibration_failed);
        }
    }
}
