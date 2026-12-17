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

    private const val TIMEOUT_MILLIS = 8_000
    private const val HTTP_SUCCESS = 100
    private const val HTTP_CLIENT_ERROR = 499
    private const val HTTP_SERVER_ERROR = 500
    private const val HTTP_SERVER_ERROR_MAX = 599

    suspend fun check(server: String): Result = withContext(Dispatchers.IO) {
        probe { URL("$server/").openConnection() as HttpURLConnection }
    }

    internal fun probe(open: () -> HttpURLConnection): Result {
        var connection: HttpURLConnection? = null
        return try {
            connection = open()
            connection.requestMethod = "HEAD"
            connection.instanceFollowRedirects = false
            connection.connectTimeout = TIMEOUT_MILLIS
            connection.readTimeout = TIMEOUT_MILLIS
            connection.useCaches = false
            when (connection.responseCode) {
                in HTTP_SUCCESS..HTTP_CLIENT_ERROR -> Result.AVAILABLE
                in HTTP_SERVER_ERROR..HTTP_SERVER_ERROR_MAX -> Result.SERVER_ERROR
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
