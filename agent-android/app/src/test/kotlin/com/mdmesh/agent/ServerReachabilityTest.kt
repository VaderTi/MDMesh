package com.mdmesh.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

class ServerReachabilityTest {
    private class FakeConnection(private val status: Int) : HttpURLConnection(URL("https://mdm.example.com/")) {
        var disconnected = false
        override fun connect() = Unit
        override fun disconnect() { disconnected = true }
        override fun usingProxy() = false
        override fun getResponseCode() = status
    }

    @Test fun requestHasNoCredentialsOrRedirects() {
        val connection = FakeConnection(405)
        assertEquals(ServerReachability.Result.AVAILABLE, ServerReachability.probe { connection })
        assertEquals("HEAD", connection.requestMethod)
        assertFalse(connection.instanceFollowRedirects)
        assertFalse(connection.doOutput)
        assertNull(connection.getRequestProperty("Authorization"))
        assertTrue(connection.disconnected)
    }

    @Test fun reportsServerAndNetworkErrors() {
        assertEquals(ServerReachability.Result.SERVER_ERROR, ServerReachability.probe { FakeConnection(503) })
        assertEquals(ServerReachability.Result.UNREACHABLE, ServerReachability.probe { throw UnknownHostException() })
        val tlsError = ServerReachability.probe { throw SSLHandshakeException("invalid") }
        assertEquals(ServerReachability.Result.TLS_ERROR, tlsError)
    }
}
