package com.mdmesh.core.di

import android.content.ContextWrapper
import android.content.SharedPreferences
import com.mdmesh.core.config.ServerConfigStore
import com.mdmesh.core.net.BaseUrlInterceptor
import com.mdmesh.core.net.CheckInConnection
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Call
import retrofit2.http.Body
import retrofit2.http.Header
import retrofit2.http.POST
import retrofit2.http.Tag
import java.lang.reflect.Proxy
import java.util.concurrent.TimeUnit

/**
 * The agent has two OkHttp clients, and they must stay different. The API client rewrites every
 * request to the provisioned server (BaseUrlInterceptor). The download client must not: an APK URL
 * on another host has to reach that host, not our server. Each client gets one extra interceptor
 * appended last, which records the URL the client would have sent and answers without a network.
 */
class NetworkModuleTest {

    private val provisioned = "https://mdm.provisioned.test"

    interface CheckInTransport {
        @POST("rest/public/agent/v1/checkin")
        fun report(
            @Header("Authorization") authorization: String,
            @Body body: RequestBody,
            @Tag connection: CheckInConnection,
        ): Call<ResponseBody>
    }

    /** A ServerConfigStore whose files hold [url] as the saved address, with no Android runtime behind it. */
    private fun serverConfig(url: String): ServerConfigStore {
        // The store reads each file in one getAll (one write's keys); it saves the address as base_url.
        val prefs = Proxy.newProxyInstance(
            javaClass.classLoader, arrayOf(SharedPreferences::class.java),
        ) { _, method, _ -> if (method.name == "getAll") mapOf("base_url" to url) else null } as SharedPreferences
        val context = object : ContextWrapper(null) {
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
        }
        return ServerConfigStore(context)
    }

    /** The URL [client] sends for a GET of [url], after all of its own interceptors ran. */
    private fun sentUrl(client: OkHttpClient, url: String): HttpUrl {
        var seen: HttpUrl? = null
        val terminal = Interceptor { chain ->
            seen = chain.request().url
            Response.Builder()
                .request(chain.request())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body("".toResponseBody())
                .build()
        }
        client.newBuilder().addInterceptor(terminal).build()
            .newCall(Request.Builder().url(url).build())
            .execute()
            .close()
        return checkNotNull(seen)
    }

    @Test
    fun `download client keeps the host of an absolute APK URL`() {
        val apk = "https://cdn.vendor.test:8443/apps/app.apk?token=abc"

        assertEquals(apk, sentUrl(NetworkModule.provideDownloadOkHttp(), apk).toString())
    }

    @Test
    fun `download client carries no BaseUrlInterceptor`() {
        val client = NetworkModule.provideDownloadOkHttp()

        assertFalse((client.interceptors + client.networkInterceptors).any { it is BaseUrlInterceptor })
    }

    @Test
    fun `download client waits out a minute of silence, with no limit on the whole download`() {
        val client = NetworkModule.provideDownloadOkHttp()

        // OkHttp's default 10 s read timeout failed 125 MB APKs on slow, shared Wi-Fi (#174).
        assertEquals(60_000, client.readTimeoutMillis)
        assertEquals(30_000, client.connectTimeoutMillis)
        // A read timeout bounds a stall; a call timeout would also fail a large APK on a slow but healthy link.
        assertEquals(0, client.callTimeoutMillis)
    }

    @Test
    fun `API client waits 30 s for a busy server's answer`() {
        assertEquals(30_000, NetworkModule.provideApiOkHttp(serverConfig(provisioned)).readTimeoutMillis)
    }

    @Test
    fun `API client is still rewritten to the provisioned server`() {
        val client = NetworkModule.provideApiOkHttp(serverConfig(provisioned))

        val sent = sentUrl(client, "https://mdm.example.com/agent/v1/checkin?x=1")

        assertEquals("$provisioned/agent/v1/checkin?x=1", sent.toString())
    }

    @Test
    fun `a check-in after switching networks opens a fresh socket without changing the request`() {
        MockWebServer().use { server ->
            repeat(5) {
                server.enqueue(MockResponse().setBody("""{"status":"OK","data":{}}"""))
            }
            val client = NetworkModule.provideApiOkHttp(serverConfig(server.url("/").toString()))
            val api = NetworkModule.provideRetrofit(client).create(CheckInTransport::class.java)
            val request = """{"deviceId":"test"}""".toRequestBody()
            val connectionOrder = listOf(
                CheckInConnection.POOLED, CheckInConnection.POOLED, CheckInConnection.FRESH,
                CheckInConnection.FRESH, CheckInConnection.POOLED,
            )
            for (connection in connectionOrder) {
                val response = api.report("Bearer test", request, connection).execute()
                assertTrue(response.isSuccessful)
                checkNotNull(response.body()).close()
            }
            val sent = List(connectionOrder.size) { checkNotNull(server.takeRequest(1, TimeUnit.SECONDS)) }
            assertEquals(listOf(0, 1, 0, 0, 2), sent.map { it.sequenceNumber })
            assertTrue(sent.all {
                it.path == "/rest/public/agent/v1/checkin" && it.getHeader("Authorization") == "Bearer test"
            })
            assertEquals(1, sent.map { it.body.readUtf8() }.distinct().size)
        }
    }
}
