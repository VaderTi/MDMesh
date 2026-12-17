package com.mdmesh.agent

import android.annotation.TargetApi
import android.app.admin.DevicePolicyManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.UserManager
import android.view.View
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.mdmesh.agent.admin.AdminReceiver
import com.mdmesh.agent.ui.DialogSlot
import com.mdmesh.agent.ui.MdmDialog
import com.mdmesh.core.sync.SyncStatus
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

@AndroidEntryPoint
class UsersSetupActivity : ComponentActivity() {
    @Inject lateinit var syncStatus: SyncStatus
    private lateinit var status: TextView
    private lateinit var action: MaterialButton
    private lateinit var finishSetup: MaterialButton
    private val dialogs = DialogSlot("userSetupDialog")
    private var setupStarted = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildScreen()
        dialogs.restore(savedInstanceState)
        if (dialogs.takeRestored() == FINISH_DIALOG) confirmFinishIncomplete()
        runSetup()
    }

    private fun buildScreen() {
        val layout = SetupLayout(this)
        val panel = layout.card()
        layout.title(panel, R.string.users_setup_title)
        status = layout.text(panel).apply {
            accessibilityLiveRegion = TextView.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        action = layout.button(panel, R.string.users_setup_retry, R.drawable.ic_setup_refresh, primary = true)
            .apply { setOnClickListener { runSetup(retry = true) } }
        finishSetup = layout.button(panel, R.string.users_setup_finish_incomplete, R.drawable.ic_v2_check)
            .apply {
                visibility = View.GONE
                setOnClickListener { confirmFinishIncomplete() }
            }
        layout.button(panel, R.string.users_setup_close, R.drawable.ic_setup_arrow_back)
            .setOnClickListener {
                startActivity(Intent(this, StatusActivity::class.java))
                finish()
            }
    }

    private fun confirmFinishIncomplete() {
        if (dialogs.showing != null) return
        val spec = MdmDialog.Spec(
            title = getString(R.string.users_setup_finish_confirm_title),
            message = getString(R.string.users_setup_finish_confirm_message),
            confirm = getString(R.string.users_setup_finish_incomplete),
            cancel = getString(R.string.action_cancel),
            icon = R.drawable.ic_v2_check,
        )
        dialogs.show(FINISH_DIALOG, MdmDialog.create(this, spec) { dialog ->
            dialog.dismiss()
            if (UserSetupState.complete(this)) {
                status.setText(R.string.users_setup_finished_incomplete)
                finishSetup.visibility = View.GONE
                action.isEnabled = false
            }
        })
    }

    override fun onSaveInstanceState(outState: Bundle) {
        dialogs.save(outState)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        dialogs.dismiss()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        if (!setupStarted) lifecycleScope.launch {
            while (RUNNING.get()) delay(RESUME_POLL_MS)
            if (!setupStarted) runSetup()
        }
    }

    private fun runSetup(retry: Boolean = false) {
        if (!RUNNING.compareAndSet(false, true)) return
        setupStarted = true
        action.isEnabled = false
        status.setText(R.string.users_setup_waiting)
        lifecycleScope.launch {
            try {
                performSetup(retry)
            } catch (failure: CancellationException) {
                throw failure
            } catch (@Suppress("TooGenericExceptionCaught") failure: Exception) {
                // Keep the recovery screen available even if a vendor service fails unexpectedly.
                showSetupFailure(failure)
            } finally {
                RUNNING.set(false)
            }
        }
    }

    private suspend fun performSetup(retry: Boolean) {
        if (!UserSetupState.isPending(this)) {
            status.setText(R.string.users_setup_done)
            return
        }
        if (retry && UserSetupFailure.read(this) != null) {
            check(UserSetupFailure.clear(this))
        }
        if (!awaitUserEnrollment(this, syncStatus, status)) return
        status.setText(R.string.users_setup_creating)
        status.text = withContext(Dispatchers.IO) {
            UserCreator(this@UsersSetupActivity, status).createMissingUsers()
        }
        updateActions()
    }

    private fun showSetupFailure(failure: Exception) {
        val message = failure.message ?: failure.javaClass.simpleName
        status.text = if (UserSetupState.inFlight(this)) {
            getString(R.string.users_setup_uncertain_error, message)
        } else {
            getString(R.string.users_setup_error, message)
        }
        updateActions()
    }

    private fun updateActions() {
        val pending = UserSetupState.isPending(this)
        action.isEnabled = pending && !UserSetupState.inFlight(this)
        finishSetup.visibility = if (pending) View.VISIBLE else View.GONE
    }

    companion object {
        private const val RESUME_POLL_MS = 200L
        private const val FINISH_DIALOG = "finishIncomplete"
        private val RUNNING = AtomicBoolean(false)
    }
}

private class UserCreator(private val activity: UsersSetupActivity, private val status: TextView) {
    fun createMissingUsers(): String {
        val target = UserSetupState.target(activity)
        check(UserSetupPlan.isValidTarget(target)) { "Invalid additional user count" }
        return when {
            target == 0 -> completeSetup()
            else -> createMissingUsersApi28(target)
        }
    }

    private fun completeSetup(): String {
        check(UserSetupState.complete(activity))
        return activity.getString(R.string.users_setup_done)
    }

    @TargetApi(Build.VERSION_CODES.P)
    private fun createMissingUsersApi28(target: Int): String {
        val dpm = checkNotNull(activity.getSystemService(DevicePolicyManager::class.java))
        check(dpm.isDeviceOwnerApp(activity.packageName)) { activity.getString(R.string.bootstrap_owner_required) }
        val admin = AdminReceiver.componentName(activity)
        val pending = UserSetupFailure.read(activity)
        if (UserSetupState.inFlight(activity) || pending != null) {
            return pending?.let { formatFailure(it, target) } ?: activity.getString(R.string.users_setup_uncertain)
        }

        var result = activity.getString(R.string.users_setup_uncertain)
        var continueSetup = true
        while (continueSetup) {
            val count = dpm.getSecondaryUsers(admin).size
            if (UserSetupPlan.missing(target, count) == 0) {
                check(UserSetupState.complete(activity))
                result = activity.getString(R.string.users_setup_complete, count)
                continueSetup = false
            } else {
                result = createNextUser(dpm, admin, count, target)
                continueSetup = UserSetupState.isPending(activity) && !UserSetupState.inFlight(activity) &&
                    UserSetupFailure.read(activity) == null
            }
        }
        return result
    }

    @TargetApi(Build.VERSION_CODES.P)
    private fun createNextUser(
        dpm: DevicePolicyManager,
        admin: android.content.ComponentName,
        count: Int,
        target: Int,
    ): String {
        check(UserSetupState.markInFlight(activity))
        return try {
            if (dpm.createAndManageUser(
                admin,
                "User ${count + 1}",
                admin,
                null,
                DevicePolicyManager.LEAVE_ALL_SYSTEM_APPS_ENABLED,
            ) == null) return activity.getString(R.string.users_setup_uncertain)
            check(UserSetupState.markCreated(activity))
            status.post { status.text = activity.getString(R.string.users_setup_progress, count + 1, target) }
            activity.getString(R.string.users_setup_creating)
        } catch (failure: UserManager.UserOperationException) {
            recordUserCreationFailure(dpm, admin, failure, target)
        }
    }

    @TargetApi(Build.VERSION_CODES.P)
    private fun recordUserCreationFailure(
        dpm: DevicePolicyManager,
        admin: android.content.ComponentName,
        failure: UserManager.UserOperationException,
        target: Int,
    ): String {
        val reason = failure.userOperationResult
        if (!UserSetupPlan.isConfirmedFailure(reason)) throw failure
        val count = dpm.getSecondaryUsers(admin).size
        check(UserSetupFailure.record(activity, reason, count))
        return formatFailure(UserSetupFailure(reason, count), target)
    }

    private fun formatFailure(failure: UserSetupFailure, target: Int): String {
        val reason = when (failure.reason) {
            UserManager.USER_OPERATION_ERROR_MAX_USERS -> activity.getString(R.string.users_setup_reason_max_users)
            UserManager.USER_OPERATION_ERROR_LOW_STORAGE -> activity.getString(R.string.users_setup_reason_low_storage)
            else -> activity.getString(R.string.users_setup_reason_unknown)
        }
        return activity.getString(
            R.string.users_setup_partial, UserSetupState.created(activity), failure.current, target, reason,
        )
    }
}
