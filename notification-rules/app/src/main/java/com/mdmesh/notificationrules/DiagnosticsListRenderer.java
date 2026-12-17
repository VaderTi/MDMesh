package com.mdmesh.notificationrules;

import android.content.Context;
import android.widget.LinearLayout;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.DateFormat;
import java.util.Date;

/** Renders diagnostic event cards; notification details and rule creation are supplied by the Activity. */
final class DiagnosticsListRenderer {
    interface Listener {
        void onEventSelected(JSONObject event);
    }

    private DiagnosticsListRenderer() { }

    static int statusMessage(boolean recording, boolean granted, boolean connected, int count) {
        if (!recording) return R.string.diagnostics_off;
        if (!granted) return R.string.diagnostics_no_access;
        if (!connected) return R.string.diagnostics_disconnected;
        return count == 0 ? R.string.diagnostics_waiting : 0;
    }

    static void render(Context context, LinearLayout parent, JSONArray events,
                       int ink, int muted, Listener listener) {
        DateFormat dateFormat = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT);
        for (int i = 0; i < events.length(); i++) {
            JSONObject item = events.optJSONObject(i);
            if (item == null) continue;
            String event = item.optString("event");
            String eventLabel = context.getString(event.equals("new") ? R.string.event_new
                    : event.equals("changed") ? R.string.event_changed : R.string.event_updated);
            String timestamp = dateFormat.format(new Date(item.optLong("time")));
            String title = context.getString(R.string.event_card_title, eventLabel, timestamp);
            String detail = item.optString("package") + " / " + item.optString("channelName") + "\n"
                    + item.optString("text");
            RuleViews.addCard(context, parent, title, detail, () -> listener.onEventSelected(item), ink, muted);
        }
    }
}
