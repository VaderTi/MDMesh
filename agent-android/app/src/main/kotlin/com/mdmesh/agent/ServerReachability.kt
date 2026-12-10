package com.mdmesh.agent

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import javax.net.ssl.SSLException

/** A token-free connectivity check; an HTTP response does not prove enrollment will succeed. */
internal object ServerReachability {
    enum class Result { AVAILABLE, SERVER_ERROR, TLS_ERROR, UNREACHABLE }

    suspend fun check(server: String): Result = withContext(Dispatchers.IO) {
        probe { URL("$server/").openConnection() as HttpURLConnection }
    }

    internal fun probe(open: () -> HttpURLConnection): Result {
        var connection: HttpURLConnection? = null
        return try {
            connection = open()
            connection.requestMethod = "HEAD"
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 8000
            connection.readTimeout = 8000
            connection.useCaches = false
            when (connection.responseCode) {
                in 100..499 -> Result.AVAILABLE
                in 500..599 -> Result.SERVER_ERROR
                else -> Result.UNREACHABLE
            }
        } catch (_: SSLException) {
            Result.TLS_ERROR
        } catch (_: IOException) {
            Result.UNREACHABLE
        } finally {
            connection?.disconnect()
        }
    }
}
