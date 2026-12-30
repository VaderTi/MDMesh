package com.mdmesh.proto

/**
 * Open registry of device-action command types. By convention the action's command [type] is
 * identical to its capability token and to the server-side `requiresCapability` string, so there
 * is exactly one string per action and no drift between agent, server, and UI.
 *
 * The agent advertises [ADVERTISED_KEYS] in `capabilities.device`; the server flattens each into a
 * `device.<key>` token (see `AgentCapabilityTokens`).
 */
object DeviceAction {
    const val LOCK = "device.lock"
    const val REBOOT = "device.reboot"
    const val LOCKSCREEN_MESSAGE = "device.lockscreenMessage"
    const val ALERT = "device.alert"
    const val RING = "device.ring"
    const val RING_STOP = "device.ringStop"
    const val PASSCODE_RESET = "device.passcodeReset"
    const val WIPE = "device.wipe"

    /** Set the agent's connectivity power mode. Payload: `{ "mode": "adaptive" | "alwaysOn" }`. */
    const val POWER_MODE = "device.powerMode"

    /** Connectivity power-mode values (see [POWER_MODE]). */
    const val POWER_ADAPTIVE = "adaptive"
    const val POWER_ALWAYS_ON = "alwaysOn"

    /** Set how location is captured. Payload: `{ "mode": "passive" | "active" | "off" }` (`off` since 1.4). */
    const val LOCATION_MODE = "device.locationMode"

    /**
     * Location-mode values (see [LOCATION_MODE]). Passive = last-known (cheap); active = fresh fix;
     * off = no location is read at all (the configuration's "Do not track"). An agent without
     * [LOCATION_OFF_KEY] treats `off` as passive, so the server must not assume it is honoured there.
     */
    const val LOCATION_PASSIVE = "passive"
    const val LOCATION_ACTIVE = "active"
    const val LOCATION_OFF = "off"

    /** Device key advertised when the agent honours [LOCATION_OFF] (protocol 1.4). */
    const val LOCATION_OFF_KEY = "locationOff"
    const val LOCATION_INTERVAL_KEY = "locationInterval"
    const val TELEMETRY_INTERVAL_KEY = "telemetryInterval"

    /** Desired-state document push (see ConfigApplyPayload). Advertised as device key [CONFIG_APPLY_KEY]. */
    const val CONFIG_APPLY = "config.apply"
    const val CONFIG_APPLY_KEY = "configApply"

    /**
     * Clear the kiosk exit PIN's wrong-PIN count and lockout (protocol 1.11). No payload. Advertised as device key
     * [KIOSK_CLEAR_PIN_LOCKOUT_KEY], so the server holds it for agents before 0.5.0, which have no handler for it.
     */
    const val KIOSK_CLEAR_PIN_LOCKOUT = "kiosk.clearPinLockout"
    const val KIOSK_CLEAR_PIN_LOCKOUT_KEY = "kioskClearPinLockout"

    /** Only a Device Owner in the system user advertises this key (protocol 1.22). */
    const val ANDROID_USERS_KEY = "androidUsers"
    const val USERS_CREATE = "users.create"
    const val USERS_REMOVE = "users.remove"
    const val ANDROID_USER_APPS_KEY = "androidUserApps"
    const val USER_INSTALL_EXISTING = "users.apps.installExisting"
    const val USER_INSTALL = "users.apps.install"
    const val USER_UNINSTALL = "users.apps.uninstall"
    const val ANDROID_USER_APP_PERMISSIONS_KEY = "androidUserAppPermissions"
    const val ANDROID_USER_PERMISSION_INVENTORY_KEY = "androidUserPermissionInventory"
    const val USER_PERMISSION_INVENTORY = "users.apps.permissions.inventory"
    const val USER_PERMISSIONS_SCAN = "users.apps.permissions.scan"
    const val USER_PERMISSIONS_SET = "users.apps.permissions.set"

    /** Keys (after the `device.` prefix) advertised in `capabilities.device`. */
    val ADVERTISED_KEYS: List<String> = listOf(
        "lock", "reboot", "exploitProtection", "lockscreenMessage", "alert", "ring", "ringStop",
        "passcodeReset", "wipe", "powerMode", "locationMode", "configApply", LOCATION_OFF_KEY,
        KIOSK_CLEAR_PIN_LOCKOUT_KEY, LOCATION_INTERVAL_KEY, TELEMETRY_INTERVAL_KEY,
    )
}
