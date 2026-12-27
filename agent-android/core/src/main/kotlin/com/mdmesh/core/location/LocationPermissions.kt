package com.mdmesh.core.location

import android.Manifest
import android.os.Build

/** The location permissions the agent holds, foreground first: Android grants background only on top of them. */
object LocationPermissions {
    // Permission plans and saved rules use Android permission names even on devices predating API 29.
    internal const val BACKGROUND = "android.permission.ACCESS_BACKGROUND_LOCATION"
    internal val NAMES = setOf(
        Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION, BACKGROUND,
    )

    fun forThisDevice(): List<String> = listOfNotNull(
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.ACCESS_COARSE_LOCATION,
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) Manifest.permission.ACCESS_BACKGROUND_LOCATION else null,
    )
}
