package com.mdmesh.core.command.handlers

import android.Manifest.permission.ACCESS_COARSE_LOCATION as COARSE
import android.Manifest.permission.ACCESS_FINE_LOCATION as FINE
import com.mdmesh.core.location.LocationPermissions
import com.mdmesh.core.location.LocationPermissions.BACKGROUND
import com.mdmesh.devicepolicy.bestEffort
import kotlinx.serialization.Serializable

private const val BACKGROUND_PRIORITY = 2

/** Foreground first when granting, background first when restricting or releasing. */
internal fun permissionOrder(name: String, state: String): Int = when (name) {
    BACKGROUND -> if (state == "grant") BACKGROUND_PRIORITY else -BACKGROUND_PRIORITY
    FINE -> if (state == "grant") 1 else -1
    else -> 0
}

@Serializable
internal data class LocationChange(
    val pkg: String,
    val locationMode: String,
    val precise: Boolean,
    val permissions: List<String>,
) {
    fun plan(requested: Set<String>, managed: Set<Pair<String, String>>): Map<String, String> {
        val names = LocationPermissions.NAMES.intersect(requested)
        require(pkg.isNotBlank()) { "Missing package name" }
        require(names.isNotEmpty() && names.size == permissions.size && names == permissions.toSet()) {
            "Location permissions changed. Scan again."
        }
        require(names.none { (pkg to it) in managed }) { "Edit location on the device or in its configuration" }
        require(locationMode in setOf("default", "deny", "foreground", "always")) { "Invalid location mode" }
        if (locationMode == "always") require(BACKGROUND in names) { "Background location not requested" }
        if (locationMode in setOf("always", "foreground")) {
            require((if (precise) FINE else COARSE) in names) { "Requested accuracy unavailable" }
        }
        return names.associateWith { name ->
            when {
                locationMode == "default" -> "default"
                locationMode == "deny" -> "deny"
                name == BACKGROUND && locationMode != "always" -> "deny"
                name == FINE && !precise -> "deny"
                else -> "grant"
            }
        }
    }
}

internal data class LocationState(val policy: String, val granted: Boolean, val blocked: Boolean = false) {
    // A legacy app can retain the permission flag while AppOps enforces a denial.
    val accessible get() = granted && !blocked
}

/** Android has no batch API. Restore both the original grants and their policy locks on failure. */
@Suppress("TooGenericExceptionCaught") // Every platform failure after a write requires rollback.
internal fun applyLocation(
    plan: Map<String, String>,
    read: (String) -> LocationState,
    write: (String, String) -> Unit,
) {
    val before = plan.keys.associateWith(read)
    require(before.values.all { it.policy in setOf("default", "grant", "deny") }) { "Unknown location policy" }
    try {
        plan.entries.sortedBy { permissionOrder(it.key, it.value) }.forEach { (name, state) ->
            write(name, state)
        }
        check(plan.all { (name, state) ->
            val actual = read(name)
            actual.policy == state && (state == "default" || actual.accessible == (state == "grant"))
        }) { "Android did not confirm location access" }
    } catch (failure: Exception) {
        before.entries.sortedBy { permissionOrder(it.key, if (it.value.accessible) "grant" else "deny") }
            .forEach { (name, old) ->
                bestEffort {
                    if (old.policy == "default" && read(name).accessible != old.accessible) {
                        write(name, if (old.accessible) "grant" else "deny")
                    }
                }
                bestEffort { if (read(name).policy != old.policy) write(name, old.policy) }
            }
        if (!runCatching { before.all { (name, old) -> read(name) == old } }.getOrDefault(false)) {
            error("Could not fully restore location access. Scan again.")
        }
        throw failure
    }
}
