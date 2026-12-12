package com.mdmesh.notificationrules;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.media.AudioManager;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.HashMap;
import java.util.Map;
import java.util.ArrayList;
import java.util.List;

public final class NotificationMonitor extends NotificationListenerService {
    private final Map<String, String> observed = new HashMap<>();
    private final Map<String, Long> lastRun = new HashMap<>();
    static volatile boolean connected;
    private Store store;
    private ActiveSignalController signal;

    @Override public void onCreate() { super.onCreate(); store = new Store(this); signal = ActiveSignalController.get(this); }
    @Override public void onListenerConnected() {
        connected = true;
        observed.clear();
        try { for (StatusBarNotification sbn : getActiveNotifications()) observed.put(sbn.getKey(), content(sbn.getNotification())); }
        catch (SecurityException ignored) { }
    }
    @Override public void onListenerDisconnected() { connected = false; observed.clear(); }
    @Override public void onDestroy() { connected = false; signal.stop(); super.onDestroy(); }
    @Override public void onNotificationRemoved(StatusBarNotification sbn) { observed.remove(sbn.getKey()); }
    @Override public void onNotificationRemoved(StatusBarNotification sbn, RankingMap rankingMap, int reason) {
        observed.remove(sbn.getKey());
        if (sbn.getPackageName().equals(getPackageName()) && (reason == REASON_CLICK || reason == REASON_CANCEL))
            signal.stopIfNotification(sbn.getTag(), sbn.getId());
    }
    static void stopSignal(android.content.Context context) {
        ActiveSignalController.stop(context);
    }

    @Override public void onNotificationPosted(StatusBarNotification sbn, RankingMap rankingMap) {
        if (sbn.getPackageName().equals(getPackageName())) return;
        Notification notification = sbn.getNotification();
        List<String> fields = contentFields(notification);
        String text = String.join("\n", fields);
        String previous = observed.put(sbn.getKey(), text);
        String event = previous == null ? "new" : previous.equals(text) ? "update" : "changed";
        String channel = notification.getChannelId() == null ? "" : notification.getChannelId();
        String channelName = "";
        Ranking ranking = new Ranking();
        if (rankingMap != null && rankingMap.getRanking(sbn.getKey(), ranking) && ranking.getChannel() != null)
            channelName = String.valueOf(ranking.getChannel().getName());
        if (store.diagnostic()) {
            try {
                JSONObject item = new JSONObject().put("package", sbn.getPackageName()).put("channel", channel)
                        .put("channelName", channelName).put("text", text).put("event", event).put("time", System.currentTimeMillis());
                store.addEvent("events", item, 50);
            } catch (Exception ignored) { }
        }
        JSONArray rules = store.read("rules");
        RuleSignalSelector signalSelector = new RuleSignalSelector();
        for (int i = 0; i < rules.length(); i++) {
            JSONObject rule = rules.optJSONObject(i);
            if (rule == null || !rule.optBoolean("enabled", true)) continue;
            String keyword = rule.optString("keyword");
            String mode = rule.optString("mode", "changed");
            if (!RuleEventMatcher.matches(fields, keyword, rule.optString("matchType", "contains"), mode, event)) continue;
            String id = rule.optString("id");
            long now = android.os.SystemClock.elapsedRealtime();
            long cooldown = rule.optLong("cooldown", 10) * 1000;
            if (RuleCooldown.active(lastRun.get(id), now, cooldown)) {
                if (store.diagnostic()) log(rule, getString(R.string.rule_skipped_cooldown));
                continue;
            }
            lastRun.put(id, now);
            boolean runSignal = signalSelector.select(rule.optBoolean("sound", true), rule.optBoolean("vibrate", true));
            if (!runSignal && store.diagnostic() && (rule.optBoolean("sound", true) || rule.optBoolean("vibrate", true)))
                log(rule, getString(R.string.rule_signal_skipped));
            alert(rule, runSignal);
        }
    }

    private String content(Notification n) {
        return String.join("\n", contentFields(n));
    }

    private List<String> contentFields(Notification n) {
        List<String> result = new ArrayList<>();
        Bundle b = n.extras;
        if (b == null) return result;
        for (String key : new String[]{Notification.EXTRA_TITLE, Notification.EXTRA_TEXT, Notification.EXTRA_BIG_TEXT, Notification.EXTRA_SUB_TEXT, Notification.EXTRA_SUMMARY_TEXT}) {
            CharSequence value = b.getCharSequence(key);
            if (value != null && value.length() > 0) result.add(value.toString().trim());
        }
        CharSequence[] lines = b.getCharSequenceArray(Notification.EXTRA_TEXT_LINES);
        if (lines != null) for (CharSequence line : lines) if (line != null && line.length() > 0) result.add(line.toString().trim());
        return result;
    }

    private void log(JSONObject rule, String result) {
        try { store.addEvent("history", new JSONObject().put("name", rule.optString("name")).put("time", System.currentTimeMillis()).put("result", result), 100); }
        catch (Exception ignored) { }
    }

    private void alert(JSONObject rule, boolean runSignal) {
        NotificationManager manager = getSystemService(NotificationManager.class);
        AudioManager audio = getSystemService(AudioManager.class);
        boolean soundAllowed = manager.getCurrentInterruptionFilter() == NotificationManager.INTERRUPTION_FILTER_ALL
                && audio.getRingerMode() == AudioManager.RINGER_MODE_NORMAL && audio.getStreamVolume(AudioManager.STREAM_NOTIFICATION) > 0;
        Integer notificationId = null;
        if (rule.optBoolean("show", true)) {
            String id = RuleChannels.id(rule);
            NotificationChannel channel = RuleChannels.ensure(this, rule);
            if (!manager.areNotificationsEnabled() || channel == null || channel.getImportance() == NotificationManager.IMPORTANCE_NONE) {
                log(rule, getString(R.string.own_notification_disabled));
            } else {
                Intent intent = new Intent(this, MainActivity.class);
                PendingIntent pending = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
                Intent stopIntent = new Intent(this, StopSignalReceiver.class);
                PendingIntent stopPending = PendingIntent.getBroadcast(this, 1, stopIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
                Notification.Builder builder = new Notification.Builder(this, id).setSmallIcon(android.R.drawable.ic_dialog_info)
                        .setContentTitle(rule.optString("name", getString(R.string.app_name)))
                        .setContentText(rule.optString("message", getString(R.string.rule_notification_default)))
                        .setContentIntent(pending).setAutoCancel(true)
                        .addAction(new Notification.Action.Builder(null, getString(R.string.stop), stopPending).build());
                try {
                    notificationId = rule.optString("id").hashCode();
                    manager.notify(notificationId, builder.build());
                    log(rule, getString(R.string.notification_posted));
                } catch (SecurityException e) {
                    notificationId = null;
                    log(rule, getString(R.string.notification_permission_denied_stop));
                }
            }
        }
        if (runSignal) signal.apply(rule, soundAllowed, notificationId, result -> log(rule, result));
    }
}
