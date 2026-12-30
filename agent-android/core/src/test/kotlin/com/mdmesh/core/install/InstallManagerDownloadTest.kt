package com.mdmesh.core.install

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.mdmesh.core.testing.protoVector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import org.robolectric.shadows.ShadowStatFs
import java.io.FileNotFoundException
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentLinkedQueue

/** Every way an install ends releases its download: deleted, and no longer shielded from the sweep. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class InstallManagerDownloadTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val apk = "not really an apk".toByteArray()
    private val sha = MessageDigest.getInstance("SHA-256").digest(apk).joinToString("") { "%02x".format(it) }

    private fun leftovers() =
        context.cacheDir.listFiles().orEmpty().filter { it.name.startsWith(DownloadSweep.PREFIX) }

    @Test fun `prefetch needs 256 MiB available to the app excluding reserved blocks`() {
        val downloader = ApkDownloader(context, OkHttpClient())
        val minimum = 256 * 1024 * 1024 / ShadowStatFs.BLOCK_SIZE
        val cache = context.cacheDir
        try {
            ShadowStatFs.registerStats(cache, minimum * 2, minimum, minimum - 1)
            assertFalse(downloader.hasPrefetchSpace())
            ShadowStatFs.registerStats(cache, minimum * 2, minimum, minimum)
            assertTrue(downloader.hasPrefetchSpace())
        } finally {
            ShadowStatFs.unregisterStats(cache)
        }
    }

    private fun manager(interceptor: Interceptor) = InstallManager(
        context,
        InstallResultBus(),
        OkHttpClient.Builder().addInterceptor(interceptor).build(),
        InstallIntegrityPolicy(),
    )

    private fun respond(chain: Interceptor.Chain, code: Int, body: ByteArray) = Response.Builder()
        .request(chain.request())
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message("x")
        .body(body.toResponseBody("application/octet-stream".toMediaType()))
        .build()

    /** A 200 whose body is [bytes], then whatever [atEnd] does: -1 to end it, or throw. */
    private fun respond(
        chain: Interceptor.Chain,
        bytes: ByteArray,
        atEnd: () -> Long,
        onClose: () -> Unit = {},
    ): Response {
        val left = Buffer().write(bytes)
        val source = object : Source {
            override fun read(sink: Buffer, byteCount: Long) =
                if (left.size > 0) left.read(sink, byteCount) else atEnd()
            override fun timeout() = Timeout.NONE
            override fun close() = onClose()
        }
        return respond(chain, 200, ByteArray(0)).newBuilder()
            .body(source.buffer().asResponseBody("application/octet-stream".toMediaType()))
            .build()
    }

    private fun request(sha256: String = sha) =
        InstallRequest(url = "http://lan/app.apk", packageName = "com.example.absent", sha256 = sha256)

    @Test
    fun `busy APK transfers wait for a slot before retry and still verify the response`() = runBlocking {
        val vector = protoVector("apk-download-retry.json")
        val header = vector.getValue("optInHeader").jsonPrimitive.content
        val value = vector.getValue("optInValue").jsonPrimitive.content
        val busy = vector.getValue("busyStatus").jsonPrimitive.content.toInt()
        val retryAfter = vector.getValue("retryAfter").jsonPrimitive.content
        val waits = mutableListOf<Long>()
        var calls = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            assertEquals(value, chain.request().header(header))
            if (++calls == 1) respond(chain, busy, apk).newBuilder()
                .header(header, value).header("Retry-After", retryAfter).build()
            else respond(chain, 200, apk)
        }.build()
        val downloader = ApkDownloader(context, client) { waits.add(it) }
        downloader.withVerifiedApks(request(), { error(it) }) { files ->
            assertTrue(files.single().readBytes().contentEquals(apk))
        }
        assertEquals(2, calls)
        assertTrue(waits.single() in 5_000L until 20_000L)
        assertTrue(leftovers().isEmpty())
    }

    @Test
    fun `busy retries stop and unmarked 503 is never retried`() = runBlocking {
        for (marked in listOf(true, false)) {
            var calls = 0
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                calls++
                respond(chain, 503, apk).newBuilder().header("Retry-After", "5")
                    .apply { if (marked) header("X-MDMesh-Download-Retry", "1") }.build()
            }.build()
            val downloader = ApkDownloader(context, client) {}
            val failure = downloader.withVerifiedApks(request(), { it }) { error("must not dispatch") }
            assertTrue(failure.contains("HTTP 503"))
            assertEquals(if (marked) 13 else 1, calls)
            assertTrue(leftovers().isEmpty())
        }
    }

    @Test
    fun `only distinct hashed remote packages may overlap and agent updates are barriers`() {
        val first = request()
        val next = first.copy(packageName = "com.next", url = "http://lan/next.apk")
        val agent = context.packageName
        assertTrue(first.independentOf(next, agent))
        val barriers = listOf(
            next.copy(packageName = agent), next.copy(packageName = first.packageName),
            next.copy(parts = next.apkParts), next.copy(localPath = "/tmp/local.apk"),
            next.copy(sha256 = null), next.copy(sha256 = "malformed"),
        )
        for (blocked in barriers) {
            assertFalse(first.independentOf(blocked, agent))
            assertFalse(blocked.independentOf(first, agent))
        }
    }

    @Test
    fun `adjacent APKs overlap but each commit consumes its own verified bytes exactly once`() = runBlocking {
        val queue = InstallQueue(this)
        val both = CountDownLatch(2)
        val requests = ConcurrentLinkedQueue<String>()
        val secondBytes = "second APK".toByteArray()
        val second = request().copy(
            url = "http://lan/next.apk", packageName = "com.next",
            sha256 = MessageDigest.getInstance("SHA-256").digest(secondBytes).hex(),
        )
        val downloader = ApkDownloader(context, OkHttpClient.Builder().addInterceptor { chain ->
            val path = chain.request().url.encodedPath
            requests.add(path)
            both.countDown()
            check(both.await(5, TimeUnit.SECONDS))
            respond(chain, 200, if (path == "/next.apk") secondBytes else apk)
        }.build())
        val commits = mutableListOf<String>()
        try {
            for ((req, next) in listOf(request() to second, second to null)) {
                val outcome = queue.step {
                    queue.install(req, downloader, next) { files, prefetchedSha ->
                        assertEquals(if (req == second) second.sha256 else null, prefetchedSha)
                        commits += files.single().readText()
                        InstallOutcome.Success
                    }
                }
                assertEquals(InstallOutcome.Success, outcome)
            }
        } finally {
            queue.discard()
        }
        assertEquals(listOf("/app.apk", "/next.apk"), requests.sorted())
        assertEquals(listOf(String(apk), String(secondBytes)), commits)
        assertTrue(leftovers().isEmpty())
    }

    @Test
    fun `skipping a prefetched command closes the look-ahead and never commits its APK`() = runBlocking {
        val queue = InstallQueue(this)
        val first = request()
        val next = first.copy(packageName = "com.next", url = "http://lan/next.apk")
        val prefetched = CountDownLatch(1)
        val downloader = ApkDownloader(context, OkHttpClient.Builder().addInterceptor { chain ->
            if (chain.request().url.encodedPath == "/next.apk") prefetched.countDown()
            respond(chain, 200, apk)
        }.build())
        try {
            queue.step {
                queue.install(first, downloader, next) { _, _ ->
                    assertTrue(prefetched.await(5, TimeUnit.SECONDS))
                    InstallOutcome.Success
                }
            }
            queue.step { /* expired at dispatch */ }
            assertTrue(leftovers().isEmpty())
        } finally {
            queue.discard()
        }
    }

    @Test
    fun `look-ahead size limit applies before any write even without content length`() = runBlocking {
        val downloader = ApkDownloader(context, OkHttpClient.Builder().addInterceptor { chain ->
            respond(chain, apk, { -1L })
        }.build())
        val error = runCatching {
            downloader.withVerifiedApks(request(), { error(it) }, limit = 1L) { error("must not commit") }
        }.exceptionOrNull()
        assertTrue(error is PrefetchTooLarge)
        assertTrue(leftovers().isEmpty())
    }

    @Test
    fun `cancelling the batch aborts stalled look-ahead and releases both files`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("abc").setHeader("Content-Length", "100"))
            val active = CountDownLatch(2)
            val client = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    if (chain.request().url.host == "lan") respond(chain, 200, apk)
                    else chain.proceed(chain.request())
                }
                .eventListener(object : EventListener() {
                    override fun responseBodyStart(call: Call) = active.countDown()
                }).build()
            val downloader = ApkDownloader(context, client)
            val next = request().copy(packageName = "com.next", url = server.url("/next.apk").toString())
            val job = launch(Dispatchers.Default) {
                val queue = InstallQueue(this)
                try {
                    queue.step {
                        queue.install(request(), downloader, next) { _, _ ->
                            active.countDown()
                            awaitCancellation()
                        }
                    }
                } finally {
                    queue.discard()
                }
            }
            try {
                assertTrue(active.await(10, TimeUnit.SECONDS))
                withTimeout(3_000L) { job.cancelAndJoin() }
                assertTrue(leftovers().isEmpty())
            } finally {
                job.cancel()
                client.dispatcher.cancelAll()
            }
        }
    }

    @Test
    fun `a damaged look-ahead never reaches commit and does not fail the current command`() = runBlocking {
        val queue = InstallQueue(this)
        val next = request().copy(packageName = "com.next", url = "http://lan/next.apk")
        val downloader = ApkDownloader(context, OkHttpClient.Builder().addInterceptor { chain ->
            respond(chain, 200, if (chain.request().url.encodedPath == "/next.apk") byteArrayOf(1) else apk)
        }.build())
        try {
            val ok = queue.step { queue.install(request(), downloader, next) { _, _ -> InstallOutcome.Success } }
            assertEquals(InstallOutcome.Success, ok)
            val bad = queue.step { queue.install(next, downloader, null) { _, _ -> error("must not commit") } }
            assertTrue((bad as InstallOutcome.Failure).reason.contains("checksum mismatch"))
        } finally {
            queue.discard()
        }
        assertTrue(leftovers().isEmpty())
    }

    @Test
    fun `user app delivery retains verified splits until the target returns and releases them on failure`() =
        runBlocking {
            val installer = manager { chain -> respond(chain, 200, apk) }
            val part = ApkPart("http://lan/base.apk", sha256 = sha)
            val split = part.copy(url = "http://lan/split.apk")
            val bundle = request().copy(parts = listOf(part, split))
            val sent = installer.withVerifiedApks(bundle, { error(it) }) { files ->
                assertEquals(2, files.size)
                assertEquals(files.toSet(), leftovers().toSet())
                assertTrue(files.all { it.readBytes().contentEquals(apk) })
                "target unavailable"
            }
            assertEquals("target unavailable", sent)
            assertTrue(leftovers().isEmpty())
            val corrupt = bundle.copy(parts = listOf(part, split.copy(sha256 = "f".repeat(64))))
            val failure = installer.withVerifiedApks(corrupt, { it }) { error("must not dispatch") }
            assertTrue(failure.contains("checksum mismatch"))
            assertTrue(leftovers().isEmpty())
        }

    @Test
    fun `an install cancelled mid-download releases its file`() = runBlocking {
        val entered = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val manager = manager { chain ->
            entered.countDown()
            proceed.await(10, TimeUnit.SECONDS)
            respond(chain, 200, apk)
        }
        val job = launch(Dispatchers.Default) { manager.install(request()) }
        assertTrue(entered.await(10, TimeUnit.SECONDS))
        job.cancel()
        proceed.countDown()
        job.join()
        assertEquals(emptyList<java.io.File>(), leftovers())
        assertEquals(listOf("stopped"), endings()) // the cancellation goes on, not "apk fetch failed"
    }

    @Test
    fun `cancelling while the HTTP body stalls aborts the call and cleans up before read timeout`() = runBlocking {
        MockWebServer().use { server ->
            // The socket stays open waiting for the missing bytes.
            server.enqueue(MockResponse().setBody("abc").setHeader("Content-Length", "100"))
            val reading = CountDownLatch(1)
            val cancelled = CountDownLatch(1)
            val client = OkHttpClient.Builder().readTimeout(30, TimeUnit.SECONDS)
                .eventListener(object : EventListener() {
                    override fun responseBodyStart(call: Call) = reading.countDown()
                    override fun canceled(call: Call) = cancelled.countDown()
                }).build()
            val installer = InstallManager(context, InstallResultBus(), client, InstallIntegrityPolicy())
            val req = request().copy(url = server.url("/app.apk").toString())
            val job = launch(Dispatchers.Default) { installer.install(req) }
            try {
                assertTrue(reading.await(10, TimeUnit.SECONDS))
                withTimeout(3_000L) { job.cancelAndJoin() }
                assertEquals(0L, cancelled.count)
                assertEquals(listOf("stopped"), endings())
                assertTrue(leftovers().isEmpty())
            } finally {
                job.cancel()
                client.dispatcher.cancelAll()
            }
        }
    }

    @Test
    fun `a multi-block download verifies the entire stream and keeps credentials out of timing logs`() = runBlocking {
        val content = ByteArray(150_003) { it.toByte() }
        val expected = MessageDigest.getInstance("SHA-256").digest(content).joinToString("") { "%02X".format(it) }
        val installer = manager { chain -> respond(chain, 200, content) }
        val req = request(expected).copy(url = "http://lan/app.apk?token=secret")
        installer.withVerifiedApks(req, { error(it) }) { files ->
            assertTrue(files.single().readBytes().contentEquals(content))
        }
        assertEquals(listOf(content.size.toString()), logged("""downloaded (\d+) bytes"""))
        assertTrue(ShadowLog.getLogsForTag("InstallManager").none { "secret" in it.msg })
        assertTrue(leftovers().isEmpty())
    }

    @Test
    fun `a corrupt local APK is rejected and never deleted`() = runBlocking {
        val local = context.cacheDir.resolve("caller.apk").apply { writeBytes(apk) }
        val req = request("0".repeat(64)).copy(url = null, localPath = local.path)
        val outcome = manager { error("must not download") }.install(req)
        assertTrue((outcome as InstallOutcome.Failure).reason.startsWith("checksum mismatch"))
        assertTrue(local.readBytes().contentEquals(apk))
    }

    @Test
    fun `interrupted verified download restarts the file and digest after a server restart`() = runBlocking {
        var calls = 0
        val waits = mutableListOf<Long>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            when (++calls) {
                1 -> respond(chain, ByteArray(16384), atEnd = { throw java.net.SocketException("reset") })
                2 -> throw java.net.ConnectException("server starting")
                else -> respond(chain, 200, apk)
            }
        }.build()
        val downloader = ApkDownloader(context, client) { waits.add(it) }
        downloader.withVerifiedApks(request(), { error(it) }) { files ->
            assertTrue(files.single().readBytes().contentEquals(apk))
        }
        assertEquals(3, calls)
        assertEquals(2, waits.size)
        assertTrue(waits.all { it in 5_000L until 20_000L })
        assertTrue(leftovers().isEmpty())
    }

    @Test
    fun `a server closing a fixed length response mid APK can serve the next attempt`() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("truncated payload")
                .setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY))
            server.enqueue(MockResponse().setBody(Buffer().write(apk)))
            val downloader = ApkDownloader(context, OkHttpClient()) {}
            val req = request().copy(url = server.url("/app.apk").toString())
            downloader.withVerifiedApks(req, { error(it) }) { files ->
                assertTrue(files.single().readBytes().contentEquals(apk))
            }
            assertEquals(2, server.requestCount)
            assertTrue(leftovers().isEmpty())
        }
    }

    @Test
    fun `disconnects are bounded and certificate errors fail immediately`() = runBlocking {
        val errors = listOf(java.net.SocketTimeoutException(), javax.net.ssl.SSLHandshakeException("bad certificate"))
        for (error in errors) {
            var calls = 0
            val client = OkHttpClient.Builder().addInterceptor { calls++; throw error }.build()
            val downloader = ApkDownloader(context, client) {}
            val failure = downloader.withVerifiedApks(request(), { it }) { error("must not dispatch") }
            assertTrue(failure.contains("apk fetch failed"))
            assertEquals(if (error is java.net.SocketTimeoutException) 6 else 1, calls)
            assertTrue(leftovers().isEmpty())
        }
    }

    @Test
    fun `a download that fails part-way releases its file`() = runBlocking {
        val half = "half an apk".toByteArray()
        val outcome = manager { chain -> respond(chain, half, atEnd = { throw IOException("connection reset") }) }
            .install(request())
        assertEquals("apk fetch failed: connection reset", (outcome as InstallOutcome.Failure).reason)
        assertEquals(emptyList<java.io.File>(), leftovers())
    }

    @Test
    fun `a checksum mismatch releases its file`() = runBlocking {
        val outcome = manager { chain -> respond(chain, 200, apk) }.install(request(sha256 = "0".repeat(64)))
        assertTrue((outcome as InstallOutcome.Failure).reason.startsWith("checksum mismatch"))
        assertEquals(emptyList<java.io.File>(), leftovers())
    }

    /** The first group of [pattern] in each log line that has it. */
    private fun logged(pattern: String) = ShadowLog.getLogsForTag("InstallManager")
        .mapNotNull { Regex(pattern).find(it.msg)?.groupValues?.get(1) }

    /** How each install ended, from its log line ("installed", "skipped", "failed", "stopped" or "error: <class>"). */
    private fun endings() = logged(""": (\w+(?:: \w+)?) after \d+ ms$""")

    @Test
    fun `an install logs how it ended once, also when it returns early or throws`() = runBlocking {
        manager { chain -> respond(chain, 200, apk) }.install(request(sha256 = "0".repeat(64)))

        val missing = request().copy(url = null, localPath = context.cacheDir.resolve("missing.apk").path)
        val unread = manager { error("no network here") }.install(missing)
        assertTrue((unread as InstallOutcome.Failure).reason.startsWith("apk read failed"))

        // The cache file disappears after streaming. Do not pass a missing file to the installer.
        val vanishing = manager { chain -> respond(chain, apk, { -1 }, onClose = {
            val file = leftovers().single()
            check(file.delete()) { "download could not be removed from $file" }
        }) }
        val thrown = runCatching { vanishing.install(request()) }.exceptionOrNull()
        assertTrue("$thrown", thrown is FileNotFoundException)
        assertEquals(listOf("failed", "failed", "error: FileNotFoundException"), endings())
    }

    @Test
    fun `a part that fails its check stops the install before the next download`() = runBlocking {
        val asked = mutableListOf<String>()
        val parts = listOf(ApkPart("http://lan/base.apk", sha256 = "0".repeat(64)), ApkPart("http://lan/split.apk"))
        manager { chain -> asked += chain.request().url.encodedPath; respond(chain, 200, apk) }
            .install(InstallRequest(packageName = "com.example.absent", parts = parts))
        assertEquals(listOf("/base.apk"), asked)
    }

    @Test
    fun `the download line counts only what was downloaded`() = runBlocking {
        val local = context.cacheDir.resolve("split.apk").apply { writeBytes(apk) }
        val parts = listOf(ApkPart(localPath = local.path, sha256 = sha), ApkPart("http://lan/a.apk", sha256 = sha))
        // Both parts pass their checks. The local one is gone by the commit, which then fails at once (no result would
        // ever come back for a real commit here).
        val outcome = manager { chain -> respond(chain, apk, atEnd = { local.delete(); -1 }) }
            .install(InstallRequest(packageName = "com.example.absent", parts = parts))
        assertTrue("$outcome", (outcome as InstallOutcome.Failure).reason.startsWith("install session error"))
        assertEquals(listOf("${apk.size}"), logged("""downloaded (\d+) bytes"""))
    }

    /** Installs from an [https] (else HTTP) address redirecting to the other kind: its outcome, and was that asked? */
    private fun followRedirect(https: Boolean): Pair<InstallOutcome, Boolean> = runBlocking {
        val cert = HeldCertificate.Builder()
            .addSubjectAlternativeName("localhost")
            .addSubjectAlternativeName("127.0.0.1")
            .build()
        val tls = HandshakeCertificates.Builder().heldCertificate(cert).addTrustedCertificate(cert.certificate).build()
        MockWebServer().use { secure ->
            MockWebServer().use { plain ->
                secure.useHttps(tls.sslSocketFactory(), false)
                val (from, to) = if (https) secure to plain else plain to secure
                to.enqueue(MockResponse().setBody("not the APK"))
                from.enqueue(MockResponse().setResponseCode(302).setHeader("Location", to.url("/app.apk?token=secret")))
                val client = OkHttpClient.Builder().sslSocketFactory(tls.sslSocketFactory(), tls.trustManager).build()
                val outcome = InstallManager(context, InstallResultBus(), client, InstallIntegrityPolicy())
                    .install(request().copy(url = from.url("/app.apk").toString()))
                outcome to (to.requestCount > 0)
            }
        }
    }

    @Test
    fun `an APK named over HTTPS is not fetched over HTTP after a redirect, one named over HTTP may move to HTTPS`() {
        val (secure, toPlain) = followRedirect(https = true)
        assertTrue(secure is InstallOutcome.Failure)
        assertFalse(toPlain)
        val (plain, toSecure) = followRedirect(https = false)
        assertTrue(plain is InstallOutcome.Failure)
        assertTrue(toSecure)
    }

    @Test
    fun `a refused redirect says so and where it led, without the target's path and query`() {
        val reason = (followRedirect(https = true).first as InstallOutcome.Failure).reason
        val expected = Regex("apk fetch failed: refused redirect from HTTPS to http://[^/ ]+/\\.\\.\\.")
        assertTrue(reason, expected.matches(reason))
    }

    @Test
    fun `a redirect to another scheme is unfollowable, not a move to HTTP`() = runBlocking {
        val outcome = manager { chain ->
            respond(chain, 302, ByteArray(0)).newBuilder().header("Location", "market://details?id=x").build()
        }.install(request().copy(url = "https://lan/app.apk"))
        assertEquals("apk fetch failed: unfollowable redirect (HTTP 302)", (outcome as InstallOutcome.Failure).reason)
    }

    @Test
    fun `a failed fetch names the address without its query`() = runBlocking {
        val outcome = manager { chain -> respond(chain, 403, ByteArray(0)) }
            .install(request().copy(url = "http://lan/app.apk?X-Amz-Signature=secret"))
        assertEquals("apk fetch failed: HTTP 403 for http://lan/...", (outcome as InstallOutcome.Failure).reason)
    }

    @Test
    fun `an install cancelled while it waits for the platform releases its file`() = runBlocking {
        // No result broadcast comes here, so the install waits on the platform until the timeout cancels it (or
        // fails at the session, which also ends it).
        withTimeoutOrNull(3_000L) { manager { chain -> respond(chain, 200, apk) }.install(request()) }
        assertEquals(emptyList<java.io.File>(), leftovers())
    }
}
