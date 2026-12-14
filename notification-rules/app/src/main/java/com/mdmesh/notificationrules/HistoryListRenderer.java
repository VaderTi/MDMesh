package com.mdmesh.notificationrules;

import android.content.Context;
import android.widget.LinearLayout;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.DateFormat;
import java.util.Date;

/** Renders history rows into the supplied scrolling content; storage and screen navigation stay in MainActivity. */
final class HistoryListRenderer {
    private HistoryListRenderer() { }

    static void render(Context context, LinearLayout parent, JSONArray entries,
                       String emptyMessage, int ink, int muted) {
        if (entries.length() == 0) {
            RuleViews.addMutedText(context, parent, emptyMessage, muted);
            return;
        }
        DateFormat dateFormat = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT);
        for (int i = 0; i < entries.length(); i++) {
            JSONObject item = entries.optJSONObject(i);
            if (item == null) continue;
            String title = item.optString("name");
            String detail = dateFormat.format(new Date(item.optLong("time"))) + "\n" + item.optString("result");
            RuleViews.addCard(context, parent, title, detail, null, ink, muted);
        }
    }
}
