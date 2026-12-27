package com.mdmesh.core.command.handlers

import com.mdmesh.core.command.CommandHandler
import com.mdmesh.core.kiosk.KioskApplier
import com.mdmesh.core.command.CommandResults
import com.mdmesh.core.install.ApkPart
import com.mdmesh.core.install.InstallManager
import com.mdmesh.core.install.InstallOutcome
import com.mdmesh.core.install.InstallQueue
import com.mdmesh.core.install.InstallRequest
import com.mdmesh.devicepolicy.bestEffort
import com.mdmesh.proto.CommandEnvelope
import com.mdmesh.proto.CommandResult
import com.mdmesh.proto.ProtocolJson
import kotlinx.serialization.Serializable

/**
 * `app.install` — silently install (or upgrade) an app as Device Owner. Payload:
 * `{ url, packageName, versionCode?, sha256?, runAfterInstall?, parts? }`. A `parts` list (`[{url, sha256?}]`)
 * installs a split-APK bundle (base + splits) in one session; without it the single `url`/`localPath` is used.
 * A hex `sha256` that is present is always verified; it is required only while the server says it sends one with
 * every install ([com.mdmesh.core.install.InstallIntegrityPolicy]). Version gating, downgrade-blocking and the
 * install itself are delegated to [install] ([InstallManager.install]).
 *
 * @param afterInstall called with the package after a successful install or update, before the result is reported:
 *   the configuration's permission rules for it are applied then (ConfigApplier.applyAfterInstall). Its failure never
 *   fails the install.
 * @param launch starts the app (`runAfterInstall`) after [afterInstall], so it doesn't ask for what that grants.
 */
class AppInstallHandler(
    private val install: suspend (InstallRequest, InstallQueue?) -> InstallOutcome,
    private val launch: (packageName: String) -> Unit,
    private val afterInstall: suspend (packageName: String) -> Unit = {},
    private val canInstallForOwner: () -> Boolean = { false },
) : CommandHandler {

    override val type: String = "app.install"

    @Serializable
    private data class PartPayload(
        val url: String? = null,
        val localPath: String? = null,
        val sha256: String? = null,
    )

    @Serializable
    private data class Payload(
        val url: String? = null,
        val localPath: String? = null,
        val packageName: String,
        val versionCode: Long? = null,
        val sha256: String? = null,
        val runAfterInstall: Boolean = false,
        val parts: List<PartPayload> = emptyList(),
    ) {
        fun request() = InstallRequest(
            url = url, localPath = localPath, packageName = packageName, versionCode = versionCode, sha256 = sha256,
            parts = parts.map { ApkPart(url = it.url, localPath = it.localPath, sha256 = it.sha256) },
        )
    }

    override suspend fun handle(command: CommandEnvelope) = handleQueued(command, null, null)

    internal suspend fun handleQueued(
        command: CommandEnvelope,
        next: CommandEnvelope?,
        queue: InstallQueue?,
    ): CommandResult {
        val payload = command.payload
            ?: return CommandResults.failed(command, "app.install requires a payload")
        val parsed = runCatching {
            ProtocolJson.json.decodeFromJsonElement(Payload.serializer(), payload)
        }
        return when {
            parsed.isFailure -> CommandResults.failed(command, "bad payload: ${parsed.exceptionOrNull()?.message}")
            !canInstallForOwner() ->
                CommandResults.failed(command, "app.install is only allowed for the Device Owner in user 0")
            else -> installAndReport(command, parsed.getOrThrow(), next, queue)
        }
    }

    private suspend fun installAndReport(
        command: CommandEnvelope,
        p: Payload,
        next: CommandEnvelope?,
        queue: InstallQueue?,
    ): CommandResult {
        queue?.next = next?.payload?.let {
            runCatching { ProtocolJson.json.decodeFromJsonElement(Payload.serializer(), it).request() }.getOrNull()
        }
        val outcome = install(p.request(), queue)
        return when (outcome) {
            InstallOutcome.Success -> {
                // The install succeeded whatever the follow-up does; the server's re-send applies the rules later.
                runCatching { afterInstall(p.packageName) }
                    .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                if (p.runAfterInstall) launch(p.packageName)
                CommandResults.done(command)
            }
            is InstallOutcome.Skipped -> CommandResults.done(command, "skipped: ${outcome.reason}")
            is InstallOutcome.Failure -> CommandResults.failed(command, outcome.reason)
        }
    }

    companion object {
        /** Reapply explicit rules and kiosk protections independently after installation. */
        fun afterInstall(
            rules: suspend (packageName: String) -> Unit,
            kiosk: KioskApplier,
        ): suspend (String) -> Unit = each(
            rules,
            { kiosk.reconcileGuard() },
        )

        /**
         * [steps] as one [afterInstall], each run whatever the one before did (a step that throws is logged and the
         * next still runs): the permission rules failing must never skip protecting a kiosk app, or the reverse.
         */
        fun each(vararg steps: suspend (packageName: String) -> Unit): suspend (String) -> Unit = { pkg ->
            steps.forEach { step ->
                runCatching { step(pkg) }.onFailure {
                    if (it is kotlinx.coroutines.CancellationException) throw it
                    bestEffort { android.util.Log.w("AppInstallHandler", "after-install step failed", it) }
                }
            }
        }
    }
}
