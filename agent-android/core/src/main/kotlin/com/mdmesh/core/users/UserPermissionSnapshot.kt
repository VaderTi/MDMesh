/* Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0. */
package com.mdmesh.core.users

import android.Manifest.permission.ACCESS_BACKGROUND_LOCATION as BACKGROUND

import com.mdmesh.proto.ProtocolJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

internal data class PermissionResult(val key: String, val reason: String? = null) {
    fun json() = buildJsonObject {
        put("permission", key)
        put("status", if (reason == null) "applied" else "failed")
        if (reason != null) put("reason", reason)
    }
}

/** Bind edits to the exact flags, policy, AppOps and rules the administrator saw. Results from
 * a previous batch never enter the revision, so a successful read-back is itself a fresh scan. */
internal class UserPermissionSnapshot(
    request: UserAppRequest,
    val rows: Map<String, JsonObject>,
    val readOnlyReason: String?,
    private val recordedDenials: Set<String> = emptySet(),
    private val backgroundRestricted: Boolean = false,
) {
    private val data = buildJsonObject {
        val target = request.copy(revision = null, changes = emptyList())
        ProtocolJson.json.encodeToJsonElement(target).jsonObject.forEach { (key, value) -> put(key, value) }
        if (readOnlyReason != null) put("readOnlyReason", readOnlyReason)
        put("permissions", JsonArray(rows.toSortedMap().values.toList()))
    }
    val revision = LocalUserApps.sha256(data.toString().encodeToByteArray())

    fun allows(edit: PermissionEdit) = readOnlyReason == null && edit.values.all { (name, value) ->
        val row = rows[name]
        row != null && row["configured"] != JsonPrimitive(true) && row["policy"] != JsonPrimitive("unknown") &&
            (value != "grant" || row["canGrant"] == JsonPrimitive(true))
    }

    fun unchanged(before: UserPermissionSnapshot, edit: PermissionEdit) = edit.values.keys.all {
        rows[it]?.minus("rule") == before.rows[it]?.minus("rule")
    }

    fun confirms(edit: PermissionEdit, written: Boolean = false): Boolean = edit.values.all { (name, state) ->
        val row = rows[name] ?: return@all false
        val granted = row["granted"]?.jsonPrimitive?.booleanOrNull
        val blocked = blocked(name, row)
        row["policy"] == JsonPrimitive(state) && when (state) {
            "default" -> true
            "grant" -> confirmsGrant(name, granted, blocked, edit)
            "deny" -> granted == false || (granted == true && blocked && (written || name in recordedDenials))
            else -> false
        }
    }

    private fun blocked(name: String, row: JsonObject): Boolean =
        row["appOp"]?.jsonPrimitive?.content in setOf("ignored", "errored") ||
            (name == BACKGROUND && backgroundRestricted)

    private fun confirmsGrant(name: String, granted: Boolean?, blocked: Boolean, edit: PermissionEdit): Boolean =
        granted == true && !blocked && (name != BACKGROUND || backgroundAllowed(edit))

    // Some releases encode a background denial only on the foreground permissions' AppOps.
    private fun backgroundAllowed(edit: PermissionEdit) = edit.values.any { (name, state) ->
        name != BACKGROUND && state == "grant" && rows[name]?.get("appOp") != JsonPrimitive("foreground")
    }

    fun detail(results: List<PermissionResult>) = buildJsonObject {
        data.forEach { (key, value) -> put(key, value) }
        put("revision", revision)
        put("results", JsonArray(results.map(PermissionResult::json)))
    }.toString().also { check(it.encodeToByteArray().size <= MAX_DETAIL) }

    private companion object {
        const val MAX_DETAIL = 48 * 1024
    }
}
