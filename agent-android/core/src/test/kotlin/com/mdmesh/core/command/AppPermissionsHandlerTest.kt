package com.mdmesh.core.command

import com.mdmesh.core.command.handlers.PermissionChange
import com.mdmesh.core.command.handlers.ReleaseEntry
import com.mdmesh.core.testing.protoVector
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppPermissionsHandlerTest {
    private fun request(state: String) = buildJsonObject {
        put("pkg", "android.example")
        put("permission", "android.permission.ACCESS_BACKGROUND_LOCATION")
        put("state", state)
    }

    @Test fun releaseBindsEachPairToAnInstallationAndRejectsManagedLocationSiblings() {
        val example = protoVector("user-app-permissions.json").getValue("releaseExample").jsonObject
        val entries = ReleaseEntry.parse(example)
        assertEquals(2, entries.size)
        assertTrue(entries.last().reserved(setOf("org.example.notes" to "android.permission.ACCESS_FINE_LOCATION")))
        val first = example.getValue("release").jsonArray.first().jsonObject
        val invalid = listOf(
            listOf(first, first), List(101) { first },
            listOf(JsonObject(first + ("origin" to JsonPrimitive("manual")))),
            listOf(JsonObject(first - "firstInstallTime")),
            listOf(JsonObject(first + ("firstInstallTime" to JsonPrimitive("1234")))),
        )
        invalid.forEach { rows ->
            val bad = buildJsonObject { put("release", JsonArray(rows)) }
            assertTrue(runCatching { ReleaseEntry.parse(bad) }.isFailure)
        }
    }

    @Test fun acceptsExplicitPoliciesOnly() {
        for (state in listOf("default", "grant", "deny")) {
            assertEquals(state, PermissionChange.parse(request(state)).state)
        }
        assertTrue(runCatching { PermissionChange.parse(request("allow")) }.isFailure)
        assertTrue(runCatching { PermissionChange.parse(buildJsonObject { put("state", "deny") }) }.isFailure)
    }
}
