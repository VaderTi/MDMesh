package com.mdmesh.notificationrules;

/** Tracks the notification associated with the currently playing rule signal. */
final class SignalNotificationOwner {
    private Integer notificationId;

    void set(Integer id) { notificationId = id; }
    void clear() { notificationId = null; }
    boolean matches(String tag, int id) {
        return tag == null && notificationId != null && notificationId == id;
    }
}
