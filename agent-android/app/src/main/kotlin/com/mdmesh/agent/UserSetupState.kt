package com.mdmesh.agent

import android.content.Context
import android.content.SharedPreferences
import android.os.UserManager
import com.mdmesh.devicepolicy.commitChanges

/** The target is committed once, before enrollment. An interrupted operation is never blindly repeated. */
internal object UserSetupState {
    fun begin(context: Context, target: Int): Boolean {
        require(UserSetupPlan.isValidTarget(target)) { "Invalid additional user count" }
        return prefs(context).commitChanges {
            putInt("target", target)
            putBoolean("pending", true)
            putInt("created", 0)
            remove("failure")
            remove("failure_current")
            remove("in_flight")
        }
    }
    fun isPending(context: Context) = prefs(context).getBoolean("pending", false)
    fun target(context: Context) = prefs(context).getInt("target", 0)
    fun inFlight(context: Context) = prefs(context).getBoolean("in_flight", false)
    fun markInFlight(context: Context) = prefs(context).commitChanges { putBoolean("in_flight", true) }
    fun created(context: Context) = prefs(context).getInt("created", 0)
    fun markCreated(context: Context): Boolean = finishAttempt(context, prefs(context).edit()
        .putInt("created", created(context) + 1).remove("in_flight"))
    fun finishAttempt(context: Context, edit: SharedPreferences.Editor): Boolean {
        if (edit.commit()) return true
        // SharedPreferences changes in memory even if disk persistence fails. Keep retries blocked.
        markInFlight(context)
        return false
    }
    fun complete(context: Context) = prefs(context).commitChanges { putBoolean("pending", false) }
}

private fun prefs(context: Context) = context.getSharedPreferences("mdm_user_setup", Context.MODE_PRIVATE)

internal data class UserSetupFailure(val reason: Int, val current: Int) {
    companion object {
        fun record(context: Context, reason: Int, current: Int): Boolean {
            val edit = prefs(context).edit().putInt("failure", reason)
                .putInt("failure_current", current).remove("in_flight")
            return UserSetupState.finishAttempt(context, edit)
        }

        fun read(context: Context): UserSetupFailure? {
            val store = prefs(context)
            return if (store.contains("failure")) UserSetupFailure(
                store.getInt("failure", UserManager.USER_OPERATION_ERROR_UNKNOWN),
                store.getInt("failure_current", 0),
            ) else null
        }

        fun clear(context: Context) =
            prefs(context).commitChanges { remove("failure").remove("failure_current") }
    }
}

internal object UserSetupPlan {
    const val MAX_ADDITIONAL_USERS = 31
    fun isValidTarget(target: Int): Boolean = target in 0..MAX_ADDITIONAL_USERS
    fun missing(target: Int, existing: Int): Int = (target - existing).coerceAtLeast(0)
    fun isConfirmedFailure(code: Int): Boolean = code == UserManager.USER_OPERATION_ERROR_MAX_USERS ||
        code == UserManager.USER_OPERATION_ERROR_LOW_STORAGE
}
