package com.mdmesh.notificationrules;

/** Tracks the notification associated with the currently playing rule signal. */
final class SignalNotificationOwner {
    private Integer notificationId;
    private String ruleId;

    static String tag(String ruleId) { return "rule:" + ruleId; }
    void set(Integer id, String ruleId) { notificationId = id; this.ruleId = ruleId; }
    void clear() { notificationId = null; ruleId = null; }
    boolean matches(String tag, int id) {
        return notificationId != null && notificationId == id && ruleId != null && tag(ruleId).equals(tag);
    }
    boolean matchesRule(String id) { return id != null && id.equals(ruleId); }
}
