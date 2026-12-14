package com.mdmesh.notificationrules;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.media.AudioAttributes;
import org.json.JSONObject;

/** Creates rule channels and updates their names without resetting user settings. */
final class RuleChannels {
    private RuleChannels() { }

    static String id(JSONObject rule) {
        return id(rule.optString("id"), rule.optInt("revision", 1));
    }

    static String id(Rule rule) {
        return id(rule.id(), rule.revision());
    }

    private static String id(String ruleId, int revision) {
        return "rule_sound3_" + ruleId + "_" + revision;
    }

    static NotificationChannel ensure(Context context, JSONObject rule) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        String id = id(rule);
        NotificationChannel channel = manager.getNotificationChannel(id);
        if (channel == null) {
            channel = new NotificationChannel(id, name(context, rule), NotificationManager.IMPORTANCE_DEFAULT);
            channel.enableVibration(false);
            channel.setSound(null, new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION).build());
            manager.createNotificationChannel(channel);
        } else {
            updateName(context, manager, channel, rule);
        }
        return manager.getNotificationChannel(id);
    }

    static void syncExisting(Context context, JSONObject rule) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        NotificationChannel channel = manager.getNotificationChannel(id(rule));
        if (channel != null) updateName(context, manager, channel, rule);
    }

    private static String name(Context context, JSONObject rule) { return context.getString(R.string.rule_channel_name, rule.optString("name")); }

    private static void updateName(Context context, NotificationManager manager, NotificationChannel channel, JSONObject rule) {
        String name = name(context, rule);
        if (!name.contentEquals(channel.getName())) {
            channel.setName(name);
            manager.createNotificationChannel(channel);
        }
    }
}
