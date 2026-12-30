package com.mdmesh.agent

import android.net.Uri
import android.provider.OpenableColumns
import android.widget.Button
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.mdmesh.remote.SupportService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.InputStream

internal const val SUPPORT_MAX_BYTES = 5 * 1024 * 1024

internal class InvalidSupportFileSize : IllegalArgumentException()

internal fun readSupportFile(stream: InputStream): ByteArray =
    stream.readNBytes(SUPPORT_MAX_BYTES + 1).also {
        if (it.size !in 1..SUPPORT_MAX_BYTES) throw InvalidSupportFileSize()
    }

internal fun safeSupportName(name: String): String =
    name.substringAfterLast('/').substringAfterLast('\\')
        .replace(Regex("[\\p{Cc}\\p{Cf}]"), "").trim(' ', '.').take(MAX_NAME_LENGTH)
        .trimEnd { it.isHighSurrogate() || it == ' ' || it == '.' }.ifBlank { "file.bin" }

private const val MAX_NAME_LENGTH = 100

/** Only a local picker result grants a document URI. Never open a received file. */
internal class SupportFiles(
    private val host: ComponentActivity,
    private val revoke: () -> Unit,
    private val notifyUser: (Int) -> Unit,
) {
    private val save = host.findViewById<Button>(R.id.support_save)
    private val send = host.findViewById<Button>(R.id.support_file)
    private var incoming: ByteArray? = null
    private var filename = ""
    private var job: Job? = null
    private var closed = false
    private val open = host.registerForActivityResult(OpenDocument()) { uri ->
        if (uri != null && !closed) transfer { upload(uri) }
    }
    private val create = host.registerForActivityResult(CreateDocument("application/octet-stream")) { uri ->
        val bytes = incoming
        if (uri != null && bytes != null && !closed) transfer { download(uri, bytes) }
    }

    init {
        send.setOnClickListener { pick { open.launch(arrayOf("*/*")) } }
        save.setOnClickListener { pick { create.launch(filename) } }
    }

    private fun pick(block: () -> Unit) {
        if (closed || !host.hasWindowFocus() || host.isFinishing) return
        revoke()
        runCatching(block).onFailure { notifyUser(R.string.support_failure) }
    }

    fun receive(name: String, data: ByteArray): Boolean {
        if (closed || data.size !in 1..SUPPORT_MAX_BYTES) return false
        val available = incoming == null
        if (available) {
            incoming = data
            filename = safeSupportName(name)
            save.text = host.getString(R.string.support_save, filename)
            save.isVisible = true
        } else {
            notifyUser(R.string.support_pending_file)
        }
        return available
    }

    fun close() {
        closed = true
        job?.cancel()
        incoming = null
        save.isVisible = false
    }

    private fun transfer(block: suspend () -> Unit) {
        if (job?.isActive == true) return
        job = host.lifecycleScope.launch {
            send.isEnabled = false
            save.isEnabled = false
            runCatching { block() }.onFailure {
                if (it is CancellationException) throw it
                notifyUser(if (it is InvalidSupportFileSize) R.string.support_file_size else R.string.support_failure)
            }
            send.isEnabled = true
            save.isEnabled = true
        }
    }

    private suspend fun upload(uri: Uri) {
        require(uri.scheme == "content")
        val (name, data) = withContext(Dispatchers.IO) {
            val resolver = host.contentResolver
            val columns = arrayOf(OpenableColumns.DISPLAY_NAME)
            val name = resolver.query(uri, columns, null, null, null)?.use {
                val index = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0 && it.moveToFirst()) it.getString(index) else null
            }
            safeSupportName(name.orEmpty()) to requireNotNull(resolver.openInputStream(uri)).use(::readSupportFile)
        }
        check(!closed && SupportService.file(name, data))
        notifyUser(R.string.support_sent)
    }

    private suspend fun download(uri: Uri, data: ByteArray) {
        require(uri.scheme == "content")
        withContext(Dispatchers.IO) {
            requireNotNull(host.contentResolver.openOutputStream(uri, "wt")).use { it.write(data) }
        }
        incoming = null
        save.isVisible = false
        notifyUser(R.string.support_saved)
    }

}
