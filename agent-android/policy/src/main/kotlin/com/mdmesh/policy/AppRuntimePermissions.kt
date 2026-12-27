package com.mdmesh.policy

import android.Manifest.permission.ACCESS_BACKGROUND_LOCATION
import android.Manifest.permission.ACCESS_COARSE_LOCATION
import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.PackageManager.NameNotFoundException
import android.content.pm.PermissionInfo
import android.os.Build
import com.mdmesh.policy.wifi.DpmHandle

/** Runtime permission control shared by configuration rules and device commands. */
interface AppRuntimePermissions {
    fun set(packageName: String, permission: String, state: String): AppPermissionOutcome

    /** Zero when absent in this profile, null when package changes cannot be observed. */
    fun installTime(packageName: String): Long? = null

    /** Remove the policy lock without changing the app's current permission grant. */
    fun release(packageName: String, permission: String): AppPermissionOutcome = set(packageName, permission, DEFAULT)

    companion object {
        const val GRANT = "grant"
        const val DENY = "deny"
        const val DEFAULT = "default"
    }
}

sealed interface AppPermissionOutcome {
    data object Applied : AppPermissionOutcome
    data object Unsupported : AppPermissionOutcome
    data object NotRequested : AppPermissionOutcome
    /** Keep the rule locally until this package appears. */
    data object NotInstalled : AppPermissionOutcome
    data class Failed(val reason: String) : AppPermissionOutcome
}

/** Safe fallback for JVM wiring/tests before an Android Device Owner implementation is supplied. */
object UnsupportedAppRuntimePermissions : AppRuntimePermissions {
    override fun set(packageName: String, permission: String, state: String): AppPermissionOutcome =
        AppPermissionOutcome.Unsupported
}

/** Null when an APK declares a permission this Android version does not know. */
@Suppress("DEPRECATION")
fun PackageManager.isRuntimePermission(name: String): Boolean? = try {
    getPermissionInfo(name, 0).protection == PermissionInfo.PROTECTION_DANGEROUS
} catch (_: NameNotFoundException) {
    null
}

/** Device and profile owners only manage permissions requested by the installed package. */
class DeviceOwnerAppRuntimePermissions(
    private val context: Context,
    private val handle: DpmHandle,
) : AppRuntimePermissions {
    private val pm get() = context.packageManager
    private val origins = PermissionOrigins(context)

    // A rejected self-rule can still be in the delivered document. Dropping it must leave provisioning grants alone.
    override fun release(packageName: String, permission: String): AppPermissionOutcome =
        if (packageName == context.packageName) AppPermissionOutcome.Applied else super.release(packageName, permission)

    override fun set(packageName: String, permission: String, state: String): AppPermissionOutcome = runCatching {
        val admin = handle.admin.packageName
        if (packageName == context.packageName ||
            (!handle.dpm.isDeviceOwnerApp(admin) && !handle.dpm.isProfileOwnerApp(admin))
        ) {
            AppPermissionOutcome.Unsupported
        } else {
            applyRequested(packageName, permission, state)
        }
    }.getOrElse { AppPermissionOutcome.Failed(it.message ?: "permission policy failed") }

    @Suppress("DEPRECATION")
    private fun installedPackage(packageName: String, flags: Int): PackageInfo? {
        // A hidden package is still installed. Only a package absent for this user has nothing left to release.
        val info = try {
            pm.getPackageInfo(packageName, flags or PackageManager.MATCH_UNINSTALLED_PACKAGES)
        } catch (_: NameNotFoundException) {
            return null
        }
        val app = checkNotNull(info.applicationInfo) { "Could not inspect the installed app" }
        return info.takeIf { app.flags and ApplicationInfo.FLAG_INSTALLED != 0 }
    }

    override fun installTime(packageName: String): Long =
        installedPackage(packageName, 0)?.let { maxOf(1L, it.firstInstallTime, it.lastUpdateTime) } ?: 0L

    @Suppress("ReturnCount")
    private fun applyRequested(packageName: String, permission: String, state: String): AppPermissionOutcome {
        val info = installedPackage(packageName, PackageManager.GET_PERMISSIONS)
            ?: return AppPermissionOutcome.NotInstalled
        if (permission !in info.requestedPermissions.orEmpty()) return AppPermissionOutcome.NotRequested
        val runtime = pm.isRuntimePermission(permission)
        if (runtime == null) {
            // A newer APK can name permissions absent on an older OS. No policy can be held for one there.
            return if (state == AppRuntimePermissions.DEFAULT) AppPermissionOutcome.NotRequested
            else AppPermissionOutcome.Unsupported
        }
        if (!runtime) {
            // An invalid rule may still be in the last document. Never write a non-runtime permission.
            if (state == AppRuntimePermissions.DEFAULT &&
                handle.dpm.getPermissionGrantState(handle.admin, packageName, permission) ==
                DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT
            ) return AppPermissionOutcome.Applied
            return AppPermissionOutcome.Failed("Not a runtime permission")
        }
        if (isBackgroundLocation(permission) && state == AppRuntimePermissions.GRANT) {
            require(hasForegroundLocation(info, checkNotNull(info.applicationInfo))) {
                "Grant foreground location first"
            }
        }
        return write(info, permission, state)
    }

    private fun hasForegroundLocation(info: PackageInfo, app: ApplicationInfo): Boolean =
        listOf(ACCESS_COARSE_LOCATION, ACCESS_FINE_LOCATION).any { name ->
            name in info.requestedPermissions.orEmpty() &&
                pm.checkPermission(name, info.packageName) == PackageManager.PERMISSION_GRANTED &&
                context.permissionAppOp(app, name)?.blocked != true &&
                handle.dpm.getPermissionGrantState(handle.admin, info.packageName, name) in setOf(
                    DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED,
                    DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT,
                )
        }

    private fun write(info: PackageInfo, permission: String, state: String): AppPermissionOutcome {
        val packageName = info.packageName
        val grantState = androidState(state) ?: return AppPermissionOutcome.Failed("invalid state")
        val before = hasGrantFlag(info, permission)
        val masked = before && handle.maskedDenial(packageName, permission, grantState)
        val legacy = origins.invalidateLegacy(info, permission, state)
        // A report of Deny can come from an AppOps restriction masking a fixed Grant.
        val accepted = handle.writes.grantState(packageName, permission, grantState) {
            when (state) {
                AppRuntimePermissions.GRANT -> before && !accessBlocked(info, permission)
                AppRuntimePermissions.DENY -> !before
                else -> true
            }
        }
        if (!accepted && legacy != null) origins.record(info, permission, legacy, "legacy")
        check(accepted) { "Android rejected the permission change" }
        check(handle.dpm.getPermissionGrantState(handle.admin, packageName, permission) == grantState) {
            "Android did not confirm this policy"
        }
        val current = installedPackage(packageName, PackageManager.GET_PERMISSIONS)
        check(current != null && current.firstInstallTime == info.firstInstallTime) {
            "Installation changed during the permission update"
        }
        val after = hasGrantFlag(current, permission)
        // A successful callback and the same conflicting preflight cannot distinguish a no-op
        // from a real denial while Android's privacy controls mask the original grant.
        check(!masked || !after) { "Policy still ambiguous. Check Android restrictions and scan again." }
        check(confirmsAccess(current, permission, state, before, after)) { "Android did not confirm permission access" }
        if (state == AppRuntimePermissions.DEFAULT && info.firstInstallTime > 0) {
            origins.record(info, permission, state, "manual")
        }
        return AppPermissionOutcome.Applied
    }

    private fun confirmsAccess(
        info: PackageInfo, permission: String, state: String, before: Boolean, after: Boolean,
    ): Boolean = when (state) {
        AppRuntimePermissions.GRANT -> after && !accessBlocked(info, permission)
        AppRuntimePermissions.DENY -> !after || accessBlocked(info, permission)
        else -> after == before
    }

    private fun hasGrantFlag(info: PackageInfo, permission: String): Boolean {
        val index = info.requestedPermissions.orEmpty().indexOf(permission)
        val flag = info.requestedPermissionsFlags?.getOrNull(index)
        return flag?.let { it and PackageInfo.REQUESTED_PERMISSION_GRANTED != 0 }
            ?: (pm.checkPermission(permission, info.packageName) == PackageManager.PERMISSION_GRANTED)
    }

    private fun accessBlocked(info: PackageInfo, permission: String): Boolean =
        context.permissionAppOp(info.applicationInfo, permission)?.blocked == true ||
            (isBackgroundLocation(permission) && context.backgroundLocationRestricted(info))
}

private fun isBackgroundLocation(permission: String): Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && permission == ACCESS_BACKGROUND_LOCATION

private fun androidState(state: String) = when (state) {
    AppRuntimePermissions.GRANT -> DevicePolicyManager.PERMISSION_GRANT_STATE_GRANTED
    AppRuntimePermissions.DENY -> DevicePolicyManager.PERMISSION_GRANT_STATE_DENIED
    AppRuntimePermissions.DEFAULT -> DevicePolicyManager.PERMISSION_GRANT_STATE_DEFAULT
    else -> null
}

private fun DpmHandle.maskedDenial(pkg: String, permission: String, target: Int) =
    target == DevicePolicyManager.PERMISSION_GRANT_STATE_DENIED && runCatching {
        dpm.getPermissionGrantState(admin, pkg, permission) == target
    }.getOrDefault(true)

/** Some Android builds enforce background access through the foreground operations only. */
fun Context.backgroundLocationRestricted(info: PackageInfo): Boolean {
    val modes = listOf(ACCESS_COARSE_LOCATION, ACCESS_FINE_LOCATION)
        .filter { name ->
            name in info.requestedPermissions.orEmpty() &&
                packageManager.checkPermission(name, info.packageName) == PackageManager.PERMISSION_GRANTED
        }
        .map { permissionAppOp(info.applicationInfo, it) }
    return modes.isNotEmpty() && modes.all { it == PermissionAppOp.FOREGROUND || it?.blocked == true }
}
