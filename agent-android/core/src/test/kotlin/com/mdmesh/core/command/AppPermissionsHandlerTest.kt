package com.mdmesh.core.command

import com.mdmesh.core.command.handlers.PermissionChange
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

    @Test fun acceptsExplicitPoliciesOnly() {
        for (state in listOf("default", "grant", "deny")) {
            assertEquals(state, PermissionChange.parse(request(state)).state)
        }
        assertTrue(runCatching { PermissionChange.parse(request("allow")) }.isFailure)
        assertTrue(runCatching { PermissionChange.parse(buildJsonObject { put("state", "deny") }) }.isFailure)
    }
}
