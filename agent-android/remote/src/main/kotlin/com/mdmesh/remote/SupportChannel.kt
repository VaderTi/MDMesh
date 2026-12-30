package com.mdmesh.remote

import android.os.Handler
import android.os.Looper
import android.util.Base64
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.json.JSONObject
import org.webrtc.DataChannel
import java.nio.ByteBuffer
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

internal class IncomingDocument(val name: String, size: Int) {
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
                incoming = IncomingDocument(message.getString("name"), message.getInt("size"))
            }
            "chunk" -> checkNotNull(incoming).append(Base64.decode(message.getString("data"), Base64.NO_WRAP))
            "done" -> {
                val file = checkNotNull(incoming)
                incoming = null
                listener.onFile(file.name, file.finish())
            }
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
        if (pending != null || bytes.size !in 1..MAX_FILE) return false
        val sent = send(JSONObject().put("type", "file").put("name", name).put("size", bytes.size))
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
            send(JSONObject().put("type", "done"))
        }
    }

    fun close() {
        closed = true
        channel.unregisterObserver()
        channel.dispose()
        pending = null
        incoming = null
    }
}
