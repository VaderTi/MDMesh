package com.mdmesh.remote

import android.os.Handler
import android.os.Looper
import android.util.Base64
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.json.JSONObject
import org.webrtc.DataChannel
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

internal const val MAX_FILE = 5 * 1024 * 1024
internal const val CHUNK = 12 * 1024
private const val MAX_MESSAGE = 20 * 1024
// Budget for one encoded chunk with JSON framing and room for control packets.
private const val BUFFER_LIMIT = 64 * 1024L
private const val FILE_WATERMARK = BUFFER_LIMIT - MAX_MESSAGE
private const val MAX_CHAT = 2000
private const val MAX_FILENAME = 255
private const val MAX_CHUNKS = 1024
private val forbiddenName = Regex("""[\\/\p{Cc}\p{Cf}]""")

// JSONObject on Android escapes slashes. A 12 KiB block of 0xff would exceed the console's
// 20,000-character limit if each Base64 slash was escaped.
internal fun chunkPacket(base64: String): String = buildJsonObject {
    put("type", "chunk")
    put("data", base64)
}.toString()

private const val RECEIPT_TIMEOUT = 15_000L
private const val ID_LIMIT = 64

internal fun receiptId(id: Any?) = (id as? String)?.takeIf { it.length in 1..ID_LIMIT }

internal class FileReceipt(private val report: (String, Boolean?) -> Unit) {
    private val waiting = mutableMapOf<String, String>()

    fun full() = waiting.size >= MAX_RECEIPTS

    fun expect(id: String, name: String) {
        check(!full())
        waiting[id] = name
    }

    fun accept(id: Any?, accepted: Any?) {
        if (id is String && accepted is Boolean) waiting.remove(id)?.let { report(it, accepted) }
    }

    fun expire(id: String) {
        waiting.remove(id)?.let { report(it, null) }
    }

    private companion object {
        const val MAX_RECEIPTS = 16
    }
}

internal class IncomingDocument(val name: String, size: Int, val id: String? = null) {
    init {
        require(size in 1..MAX_FILE)
        require(name.isNotBlank() && name.length <= MAX_FILENAME && !forbiddenName.containsMatchIn(name))
    }
    private val data = ByteArray(size)
    private var offset = 0
    private var count = 0

    fun append(bytes: ByteArray) {
        require(bytes.size in 1..CHUNK && bytes.size <= data.size - offset)
        require(++count <= MAX_CHUNKS)
        bytes.copyInto(data, offset)
        offset += bytes.size
    }

    fun finish(): ByteArray {
        require(offset == data.size)
        return data
    }
}

@Suppress("TooManyFunctions") // DataChannel.Observer callbacks share the lifetime of the two transfer buffers.
internal class SupportChannel(
    private val channel: DataChannel,
    private val listener: SupportListener,
    private val control: (JSONObject) -> Unit,
    private val end: () -> Unit,
) : DataChannel.Observer {
    private val main = Handler(Looper.getMainLooper())
    private var incoming: IncomingDocument? = null
    private val receipt = FileReceipt(listener::onReceipt)
    private var outgoingId = ""
    private var outgoingName = ""
    private var pending: ByteArray? = null
    private var offset = 0
    private val queued = AtomicInteger()
    private var closed = false
    private var opened = false

    fun begin() {
        check(channel.label() == "support")
        channel.registerObserver(this)
        onStateChange()
    }

    override fun onStateChange() = post {
        when (channel.state()) {
            DataChannel.State.OPEN -> if (!opened) {
                opened = true
                listener.onConnected()
            }
            DataChannel.State.CLOSING, DataChannel.State.CLOSED -> end()
            else -> Unit
        }
    }

    private fun post(action: () -> Unit) {
        main.post { if (!closed) runCatching(action).onFailure { end() } }
    }

    override fun onMessage(buffer: DataChannel.Buffer) {
        val length = buffer.data.remaining()
        if (buffer.binary || length !in 1..MAX_MESSAGE || queued.addAndGet(length) > MAX_FILE) {
            post(end)
            return
        }
        val bytes = ByteArray(length)
        buffer.data.get(bytes)
        post {
            queued.addAndGet(-length)
            receive(JSONObject(bytes.decodeToString(throwOnInvalidSequence = true)))
        }
    }

    private fun receive(message: JSONObject) {
        when (message.getString("type")) {
            "chat" -> listener.onChat(message.getString("text").also { require(it.length in 1..MAX_CHAT) })
            "file" -> {
                require(incoming == null)
                val id = receiptId(message.opt("id"))
                incoming = IncomingDocument(message.getString("name"), message.getInt("size"), id)
            }
            "chunk" -> checkNotNull(incoming).append(Base64.decode(message.getString("data"), Base64.NO_WRAP))
            "done" -> {
                val file = checkNotNull(incoming)
                incoming = null
                val accepted = listener.onFile(file.name, file.finish())
                file.id?.let { send(JSONObject().put("type", "fileAck").put("id", it).put("accepted", accepted)) }
            }
            "fileAck" -> receipt.accept(message.opt("id"), message.opt("accepted"))
            "stop" -> end()
            else -> control(message)
        }
    }

    fun send(message: JSONObject) = sendPacket(message.toString())

    private fun sendPacket(message: String): Boolean {
        if (closed || !opened) return false
        val packet = DataChannel.Buffer(ByteBuffer.wrap(message.encodeToByteArray()), false)
        return channel.send(packet).also { if (!it) post(end) }
    }

    fun chat(text: String) = text.length in 1..MAX_CHAT && send(JSONObject().put("type", "chat").put("text", text))

    fun file(name: String, bytes: ByteArray): Boolean {
        if (pending != null || receipt.full() || bytes.size !in 1..MAX_FILE) return false
        outgoingId = UUID.randomUUID().toString()
        outgoingName = name
        val header = JSONObject().put("type", "file").put("name", name).put("size", bytes.size)
        val sent = send(header.put("id", outgoingId))
        if (sent) {
            pending = bytes
            offset = 0
            pump()
        }
        return sent
    }

    override fun onBufferedAmountChange(previousAmount: Long) = post { pump() }

    private fun pump() {
        val bytes = pending ?: return
        while (offset < bytes.size && channel.bufferedAmount() <= FILE_WATERMARK) {
            val length = minOf(CHUNK, bytes.size - offset)
            val chunk = Base64.encodeToString(bytes, offset, length, Base64.NO_WRAP)
            if (!sendPacket(chunkPacket(chunk))) return
            offset += length
        }
        if (offset == bytes.size) {
            pending = null
            if (send(JSONObject().put("type", "done"))) {
                val id = outgoingId
                receipt.expect(id, outgoingName)
                main.postDelayed({ receipt.expire(id) }, RECEIPT_TIMEOUT)
            }
        }
    }

    fun close() {
        closed = true
        main.removeCallbacksAndMessages(null)
        channel.unregisterObserver()
        channel.dispose()
        pending = null
        incoming = null
    }
}
