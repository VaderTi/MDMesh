package com.mdmesh.core.command

import com.mdmesh.core.command.handlers.PolicyApplyHandler
import com.mdmesh.core.command.handlers.AppInstallHandler
import com.mdmesh.core.install.InstallQueue
import com.mdmesh.proto.CommandEnvelope
import com.mdmesh.proto.CommandResult
import com.mdmesh.proto.DeviceAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

/**
 * Routes a [CommandEnvelope] to the [CommandHandler] registered for its `type`.
 *
 * Core compatibility guarantees (see `proto/VERSIONING.md`):
 *  - **Unknown type -> `unsupported`.** This is how an old agent tells a new server
 *    it doesn't know a command, instead of crashing.
 *  - **Expired -> `expired`.** Commands past their TTL are dropped politely.
 *  - **Thrown error -> `failed`.** A handler exception never escapes the loop. A cancellation of the caller does:
 *    the command is not reported and not counted as run. A handler's own timeout is its failure.
 *
 * Idempotency: the dispatcher dedupes by `commandId` for this process's lifetime, so a command
 * fetched twice (e.g. a push wake and the reconcile floor racing within the delivered->done
 * window) runs its handler exactly once; the duplicate returns `done` without re-running.
 *
 * Wiping: once a wipe is accepted ([wiping], the per-boot `FactoryResetWipeHold`), only
 * [RUN_WHILE_WIPING] runs until the device reboots or the hold ends; the rest is reported `expired`
 * (not run), not `failed` (#222). `config.apply` and `policy.apply` run: the factory reset policy
 * defers Block itself while the hold lasts, and the document is kept as the newest delivered one
 * (saved or not), so the re-apply at the hold's end puts it in force (an Allow sent meanwhile isn't
 * lost). A Block sent by `policy.apply` meanwhile is reported deferred and is not re-applied at the
 * hold's end: a `policy.apply` lasts only until the next `config.apply`, and that re-apply is one.
 * Another `device.wipe` runs: a lost device is always wiped.
 */
class CommandDispatcher(
    handlers: List<CommandHandler>,
    private val nowEpochSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
    private val wiping: () -> Boolean = { false },
) {

    private val handlersByType: Map<String, CommandHandler> = handlers.associateBy { it.type }
    private val executed: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet())

    private fun rejection(command: CommandEnvelope): CommandResult? = when {
        isExpired(command) -> CommandResults.expired(command, "command past ttl")
        command.type !in RUN_WHILE_WIPING && wiping() -> CommandResults.expired(command, NOT_RUN_WIPING)
        // Legacy app handlers ignore extra JSON keys and would otherwise act on Owner.
        command.type in LEGACY_APPS && misdirected(command) ->
            CommandResults.failed(command, "User targeting requires a dedicated user app command")
        else -> null
    }

    suspend fun dispatch(
        command: CommandEnvelope,
        next: CommandEnvelope? = null,
        queue: InstallQueue? = null,
    ): CommandResult {
        val handler = handlersByType[command.type]
        return rejection(command) ?: when {
            handler?.persistsResult != true && !executed.add(command.commandId) ->
                CommandResults.done(command, "duplicate ignored")
            handler == null -> CommandResults.unsupported(command, "unknown command type: ${command.type}")
            else -> checkNotNull(guarded(command) {
                if (handler is AppInstallHandler && queue != null) {
                    val candidate = next?.takeIf {
                        it.type == handler.type && it.commandId !in executed && rejection(it) == null
                    }
                    handler.handleQueued(command, candidate, queue)
                } else handler.handle(command)
            })
        }
    }

    /**
     * The [CommandHandler.rerun] of [command], past the once-per-process guard: a `config.apply` whose rules waited for
     * the installs after it in its batch (CheckInCoordinator). The TTL and wipe checks passed when it first ran.
     */
    suspend fun rerun(command: CommandEnvelope, packageName: String? = null): CommandResult? =
        handlersByType[command.type]?.let { handler -> guarded(command) { handler.rerun(command, packageName) } }

    private suspend fun guarded(command: CommandEnvelope, block: suspend () -> CommandResult?): CommandResult? =
        runCatching { block() }.getOrElse {
            // The caller's cancellation only: a handler's own withTimeout that expires is that command's failure.
            if (it is CancellationException && !currentCoroutineContext().isActive) {
                // Cut off (a stopped check-in): no result to report, and a re-fetch runs it rather than ignoring it.
                executed.remove(command.commandId)
                throw it
            }
            CommandResults.failed(command, it.message ?: "handler threw")
        }

    private fun misdirected(command: CommandEnvelope): Boolean {
        val keys = command.payload.orEmpty().keys
        return command.requiresCapability in USER_APP_CAPABILITIES || USER_FIELDS.any(keys::contains) ||
            (command.type == "apps.permissions" && PERMISSION_FIELDS.any(keys::contains))
    }

    private fun isExpired(command: CommandEnvelope): Boolean {
        val ttl = command.ttlSeconds ?: return false
        if (ttl <= 0) return false
        val issuedAtEpoch = runCatching {
            java.time.Instant.parse(command.issuedAt).epochSecond
        }.getOrNull() ?: return false
        return nowEpochSeconds() - issuedAtEpoch > ttl
    }

    companion object {
        private val LEGACY_APPS = setOf("app.install", "app.uninstall", "apps.permissions")
        private val USER_APP_CAPABILITIES = setOf(
            "device.${DeviceAction.ANDROID_USER_PERMISSION_INVENTORY_KEY}",
            "device.${DeviceAction.ANDROID_USER_APPS_KEY}",
            "device.${DeviceAction.ANDROID_USER_APP_PERMISSIONS_KEY}",
        )
        private val USER_FIELDS = setOf("serialNumber", "sourceSerialNumber", "confirmSerialNumber")
        private val PERMISSION_FIELDS = setOf(
            "changes", "scanCommandId", "revision", "firstInstallTime", "signerSha256",
        )
        const val NOT_RUN_WIPING = "not run: a factory reset is under way"
        val RUN_WHILE_WIPING = setOf(DeviceAction.WIPE, DeviceAction.CONFIG_APPLY, PolicyApplyHandler.TYPE)
    }
}
