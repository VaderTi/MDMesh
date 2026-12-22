/* Copyright (C) 2026 the MDMesh contributors. Licensed under the Apache License, Version 2.0. */
package com.mdmesh.core.users

import com.mdmesh.proto.DeviceAction
import com.mdmesh.proto.ProtocolJson
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement

/** Validate before forwarding and again in the target. An arbitrary nested JSON object must never cross users. */
internal object UserPermissionPayload {
    private const val MAX_CHANGES = 32
    private val NAME = Regex("[a-zA-Z0-9_.]{1,255}")
    private val IDENTITY = setOf("serialNumber", "packageName", "versionCode", "signerSha256", "firstInstallTime")
    private val SINGLE = setOf("permission", "state")
    private val GROUP = setOf("locationMode", "precise", "permissions")

    fun validate(type: String, body: JsonObject, request: UserAppRequest) {
        val write = type == DeviceAction.USER_PERMISSIONS_SET
        val keys = if (write) IDENTITY + setOf("revision", "changes") else IDENTITY
        require(body.keys == keys)
        // In particular, IDs must be JSON numbers. The protocol decoder also accepts quoted numbers.
        require(body == ProtocolJson.json.encodeToJsonElement(request))
        if (write) validateChanges(request.packageName, request.changes)
    }

    private fun validateChanges(pkg: String, changes: List<JsonObject>) {
        require(changes.size in 1..MAX_CHANGES)
        val permissions = mutableSetOf<String>()
        for (row in changes) {
            val names = when (row.keys) {
                SINGLE -> emptySet()
                GROUP -> declaredLocation(row)
                else -> throw IllegalArgumentException("Invalid permission change")
            }
            // Validate against the declared group here. The target checks it against its installed APK.
            val edit = PermissionEdit.parse(pkg, row, names)
            require(NAME.matches(edit.key) && permissions.add(edit.key))
        }
    }

    private fun declaredLocation(row: JsonObject): Set<String> {
        require(row["precise"] == JsonPrimitive(true) || row["precise"] == JsonPrimitive(false))
        val names = requireNotNull(row["permissions"] as? JsonArray)
        require(names.size in 1..PermissionEdit.LOCATION_NAMES.size)
        return names.map { it.text() }.toSet()
    }

    private fun JsonElement?.text() = requireNotNull((this as? JsonPrimitive)?.takeIf { it.isString }).content
}
