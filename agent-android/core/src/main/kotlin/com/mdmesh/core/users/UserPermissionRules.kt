/* Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0. */
package com.mdmesh.core.users

import android.Manifest.permission.ACCESS_BACKGROUND_LOCATION
import android.Manifest.permission.ACCESS_COARSE_LOCATION
import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.content.SharedPreferences
import com.mdmesh.core.command.handlers.LocationChange
import com.mdmesh.core.command.handlers.PermissionChange
import com.mdmesh.proto.ProtocolJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement

/** One edit is either a single permission or the entire declared location group. */
internal data class PermissionEdit(val key: String, val values: Map<String, String>) {
    fun allowed(requested: Set<String>, managed: Set<String>, sensors: Boolean): Boolean =
        values.isNotEmpty() && values.all { (name, state) ->
            name in requested && name !in managed && (state != "grant" || canGrant(name, sensors))
        } && (key != LOCATION || values.keys == requested.intersect(LOCATION_NAMES))

    companion object {
        const val LOCATION = "location"
        val LOCATION_NAMES = setOf(ACCESS_BACKGROUND_LOCATION, ACCESS_COARSE_LOCATION, ACCESS_FINE_LOCATION)
        private val SENSOR_PERMISSIONS = LOCATION_NAMES + setOf(
            "android.permission.CAMERA", "android.permission.RECORD_AUDIO", "android.permission.BODY_SENSORS",
            "android.permission.BODY_SENSORS_BACKGROUND", "android.permission.ACTIVITY_RECOGNITION",
            "android.permission.BACKGROUND_CAMERA", "android.permission.RECORD_BACKGROUND_AUDIO",
        )

        // Network and OTHER_SENSORS are separate runtime permissions on GrapheneOS.
        fun canGrant(name: String, sensors: Boolean) = sensors ||
            (name !in SENSOR_PERMISSIONS && !name.startsWith("android.permission.health."))

        fun parse(pkg: String, change: JsonObject, requested: Set<String>): PermissionEdit {
            val payload = JsonObject(change + ("pkg" to JsonPrimitive(pkg)))
            if ("locationMode" in change) {
                val group = ProtocolJson.json.decodeFromJsonElement<LocationChange>(payload)
                return PermissionEdit(LOCATION, group.plan(requested, emptySet()))
            }
            val single = PermissionChange.parse(payload)
            require(single.name !in LOCATION_NAMES && single.name != LOCATION)
            return PermissionEdit(single.name, mapOf(single.name to single.state))
        }
    }
}

/** User-private credential-encrypted storage. The package key alone is never sufficient to replay
 * an edit. Serial, first install and current signer must match. A version upgrade is allowed. */
internal class UserPermissionRules(private val prefs: SharedPreferences) {
    @Serializable
    private data class Saved(
        val serial: Long,
        val installed: Long,
        val signer: String,
        val rules: Map<String, String>,
    ) {
        fun matches(target: UserAppRequest) = serial > 0 && target.serialNumber == serial &&
            target.signerSha256 == signer && target.firstInstallTime == installed
    }

    val packages get() = prefs.all.keys

    fun read(target: UserAppRequest): Map<String, String> {
        val raw = prefs.getString(target.packageName, null) ?: return emptyMap()
        val saved = ProtocolJson.json.decodeFromString<Saved>(raw)
        return if (saved.matches(target)) saved.rules else emptyMap()
    }

    fun save(target: UserAppRequest, states: Map<String, String>) {
        require(target.serialNumber > 0)
        if (states.isEmpty()) return forget(target.packageName)
        require(states.values.all { it == "grant" || it == "deny" })
        val data = Saved(target.serialNumber, checkNotNull(target.firstInstallTime),
            checkNotNull(target.signerSha256), states)
        check(prefs.edit().putString(target.packageName, ProtocolJson.json.encodeToString(data)).commit())
    }

    fun forget(pkg: String) {
        check(prefs.edit().remove(pkg).commit())
    }

    fun suspendGrants(target: UserAppRequest, edit: PermissionEdit) {
        val previous = read(target)
        val safe = previous.filterNot { (name, state) ->
            state == "grant" && name in edit.values && edit.values[name] != "grant"
        }
        if (safe != previous) save(target, safe)
    }

    fun retainRequested(target: UserAppRequest, requested: Set<String>) {
        val saved = read(target)
        val previous = saved.keys.intersect(PermissionEdit.LOCATION_NAMES)
        val changed = previous != requested.intersect(PermissionEdit.LOCATION_NAMES)
        val retained = saved.filterKeys { it in requested && !(changed && it in previous) }
        if (saved.isEmpty() || retained != saved) save(target, retained)
    }

    /** Only the names explicitly chosen by the operator survive. A changed location group needs a fresh edit. */
    fun edits(target: UserAppRequest): List<PermissionEdit> =
        read(target).entries.groupBy {
            if (it.key in PermissionEdit.LOCATION_NAMES) PermissionEdit.LOCATION else it.key
        }
            .map { (key, entries) -> PermissionEdit(key, entries.associate { it.toPair() }) }
}
