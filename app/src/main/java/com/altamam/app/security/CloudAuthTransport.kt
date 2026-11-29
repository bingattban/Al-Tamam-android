package com.altamam.app.security

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException

/** Disconnected transport groundwork. No session activation, persistence, or automatic retry.
 * Real connection creation is intentionally absent pending explicit approval.
 * Injected connections support isolated host tests only. The caller must parse and validate
 * the successful JSON before using it; HTTP success alone is not authentication.
 */
internal class CloudAuthTransport(
    private val openConnection: ((URL) -> HttpsURLConnection)? = null
) {
    enum class Failure { LINK_NOT_APPROVED, INVALID_BODY, REDIRECT, HTTP_REJECTED, UNEXPECTED_RESPONSE, RESPONSE_TOO_LARGE, TIMEOUT, TLS, NETWORK }
    sealed interface Result {
        class Reply internal constructor(val status: Int, val json: ByteArray) : Result {
            override fun toString() = "CloudAuthReply(status=$status, redacted)"
        }
        data class Rejected(val reason: Failure, val status: Int? = null) : Result
    }

    /** body is UTF-8 JSON prepared by the future typed auth adapter, never logged here. */
    fun execute(request: CloudServerConfig.AuthRequest, body: ByteArray? = null): Result {
        val opener = openConnection ?: return Result.Rejected(Failure.LINK_NOT_APPROVED)
        if (request.needsBody != (body != null) || (body != null && body.size !in 1..MAX_REQUEST_BYTES)) {
            return Result.Rejected(Failure.INVALID_BODY)
        }
        var connection: HttpsURLConnection? = null
        try {
            val target = URL(request.url)
            val conn = opener(target)
            connection = conn
            if (conn.url.toExternalForm() != target.toExternalForm()) return Result.Rejected(Failure.UNEXPECTED_RESPONSE)
            conn.instanceFollowRedirects = false
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.useCaches = false
            conn.requestMethod = request.method
            request.headers().forEach { (name, value) -> conn.setRequestProperty(name, value) }
            conn.setRequestProperty("Cache-Control", "no-store")
            conn.setRequestProperty("Accept-Encoding", "identity")
            if (body != null) {
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(body.size)
                conn.outputStream.use { it.write(body) }
            }
            val status = conn.responseCode
            if (status in 300..399) return Result.Rejected(Failure.REDIRECT, status)
            if (status !in 200..299) return Result.Rejected(Failure.HTTP_REJECTED, status)
            if (request.expectsEmptyResponse) {
                if (status != 204) return Result.Rejected(Failure.UNEXPECTED_RESPONSE, status)
                return Result.Reply(status, ByteArray(0))
            }
            if (status != 200 || !conn.contentType.orEmpty().substringBefore(';').trim().equals("application/json", ignoreCase = true)) {
                return Result.Rejected(Failure.UNEXPECTED_RESPONSE, status)
            }
            if (!conn.contentEncoding.isNullOrBlank() && !conn.contentEncoding.equals("identity", ignoreCase = true)) {
                return Result.Rejected(Failure.UNEXPECTED_RESPONSE, status)
            }
            val declaredLength = conn.contentLengthLong
            if (declaredLength > MAX_RESPONSE_BYTES) return Result.Rejected(Failure.RESPONSE_TOO_LARGE, status)
            val bytes = conn.inputStream.use { stream ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val n = stream.read(buffer)
                    if (n == -1) break
                    if (n <= 0 || n > buffer.size) return Result.Rejected(Failure.UNEXPECTED_RESPONSE, status)
                    if (n > MAX_RESPONSE_BYTES - output.size()) return Result.Rejected(Failure.RESPONSE_TOO_LARGE, status)
                    output.write(buffer, 0, n)
                }
                output.toByteArray()
            }
            if (bytes.isEmpty() || (declaredLength >= 0 && declaredLength != bytes.size.toLong())) {
                return Result.Rejected(Failure.UNEXPECTED_RESPONSE, status)
            }
            return Result.Reply(status, bytes)
        } catch (_: SocketTimeoutException) {
            return Result.Rejected(Failure.TIMEOUT)
        } catch (_: SSLException) {
            return Result.Rejected(Failure.TLS)
        } catch (_: IOException) {
            return Result.Rejected(Failure.NETWORK)
        } catch (_: SecurityException) {
            return Result.Rejected(Failure.NETWORK)
        } finally {
            connection?.disconnect()
        }
    }

    companion object {
        const val CONNECT_TIMEOUT_MS = 10_000
        const val READ_TIMEOUT_MS = 15_000
        const val MAX_REQUEST_BYTES = 32 * 1024
        const val MAX_RESPONSE_BYTES = 256 * 1024
    }
}
