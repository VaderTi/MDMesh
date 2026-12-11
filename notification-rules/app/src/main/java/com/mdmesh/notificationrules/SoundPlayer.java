package com.mdmesh.notificationrules;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import org.json.JSONObject;
import java.util.function.Consumer;

/** Plays one selected notification sound at a time without changing system volume. */
final class SoundPlayer {
    private static SoundPlayer active;
    private final Context context;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private MediaPlayer player;
    private Runnable timeout;

    SoundPlayer(Context context) { this.context = context.getApplicationContext(); }

    void stop() {
        synchronized (SoundPlayer.class) { if (active == this) active = null; }
        if (timeout != null) { handler.removeCallbacks(timeout); timeout = null; }
        if (player != null) { player.release(); player = null; }
    }

    void play(JSONObject rule, Consumer<String> result) {
        synchronized (SoundPlayer.class) { if (active != null) active.stop(); active = this; }
        String selected = rule.optString("soundUri", "");
        Uri uri = selected.isEmpty() ? RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION) : Uri.parse(selected);
        int duration = Math.max(1, Math.min(30, rule.optInt("soundDuration", 5)));
        float volume = Math.max(0, Math.min(100, rule.optInt("soundVolume", 100))) / 100f;
        MediaPlayer candidate = new MediaPlayer();
        player = candidate;
        try {
            candidate.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build());
            candidate.setDataSource(context, uri);
            candidate.setLooping(true);
            candidate.setVolume(volume, volume);
            candidate.setOnPreparedListener(p -> {
                if (player != p) return;
                try {
                    p.start();
                    timeout = () -> { if (player == p) stop(); };
                    handler.postDelayed(timeout, duration * 1000L);
                    result.accept(context.getString(R.string.sound_started));
                } catch (RuntimeException e) { stop(); result.accept(context.getString(R.string.sound_playback_failed)); }
            });
            candidate.setOnErrorListener((p, what, extra) -> {
                if (player == p) { stop(); result.accept(context.getString(R.string.sound_playback_failed)); }
                return true;
            });
            candidate.prepareAsync();
        } catch (Exception e) {
            stop();
            result.accept(context.getString(R.string.sound_access_failed));
        }
    }
}
