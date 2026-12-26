package com.dasong.rokidbus.plugin.xiaomi

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.net.UnknownHostException
import javax.net.ssl.HttpsURLConnection

/** Which URLs the plugin talks to: only an Apps Script web app's /exec, and Google's redirect hosts. */
internal object QueueEndpoint {
    private val EXEC_PATH = Regex("^/macros/s/[A-Za-z0-9_-]{10,200}/exec$")

    /** The cleaned URL when [raw] is `https://script.google.com/macros/s/<id>/exec`, else null. */
    fun normalize(raw: String): String? {
        val trimmed = raw.trim()
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        if (uri.scheme != "https" || uri.host != HOST || uri.port != -1) return null
        if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) return null
        if (!EXEC_PATH.matches(uri.rawPath ?: "")) return null
        return "https://$HOST${uri.rawPath}"
    }

    /** Apps Script answers /exec with a 302 to script.googleusercontent.com; nothing else is followed. */
    fun isAllowedRedirect(location: String): Boolean {
        val uri = runCatching { URI(location) }.getOrNull() ?: return false
        if (uri.scheme != "https" || uri.rawUserInfo != null || uri.port != -1) return false
        val host = uri.host ?: return false
        return host == HOST || host == "script.googleusercontent.com" || host.endsWith(".googleusercontent.com")
    }

    /** Short form for the settings screen: script.google.com/macros/s/AKfy…Xq9/exec. */
    fun display(url: String): String {
        val id = url.removePrefix("https://$HOST/macros/s/").removeSuffix("/exec")
        val short = if (id.length > 12) "${id.take(6)}…${id.takeLast(4)}" else id
        return "$HOST/macros/s/$short/exec"
    }

    const val HOST = "script.google.com"
}

/** What one send (or test) came back as. Text is never part of it. */
internal sealed interface QueueResult {
    data class Accepted(val id: String, val receivedAt: String?) : QueueResult
    /** The generic `{"ok":false}`: bad signature, unknown device, replay… the server never says which. */
    data object Rejected : QueueResult
    data object TooLong : QueueResult
    data object Clock : QueueResult
    /** No route to Google at all: nothing left the phone. */
    data object NoNetwork : QueueResult
    /** The request may or may not have arrived. */
    data object Timeout : QueueResult
    /** Google wants a sign-in: the deployment is not "Anyone". */
    data object NeedsLogin : QueueResult
    /** Anything else: HTML error page, 5xx, a redirect to an unexpected host, broken TLS… */
    data object ServerError : QueueResult
    /** The test ping answered the expected generic refusal: the web app is reachable. */
    data object Reachable : QueueResult
    data object InvalidEndpoint : QueueResult

    companion object {
        /** Maps a final 200 body of a command POST. */
        fun ofSubmitBody(body: String): QueueResult {
            val json = runCatching { JSONObject(body.trim()) }.getOrNull() ?: return ServerError
            if (!json.has("ok")) return ServerError
            return if (json.optBoolean("ok", false)) {
                val id = json.optString("id", "")
                if (id.isEmpty()) ServerError else Accepted(id, json.optString("received_at", "").ifEmpty { null })
            } else when (json.optString("error", "")) {
                "too_long" -> TooLong
                "clock" -> Clock
                else -> Rejected
            }
        }

        /** A token-less ping must be refused with exactly the generic body. */
        fun ofPingBody(body: String): QueueResult {
            val json = runCatching { JSONObject(body.trim()) }.getOrNull() ?: return ServerError
            return if (json.length() == 1 && json.has("ok") && !json.optBoolean("ok", true)) Reachable else ServerError
        }

        fun ofException(error: Throwable): QueueResult = when (error) {
            is SocketTimeoutException -> Timeout
            is UnknownHostException, is ConnectException, is NoRouteToHostException -> NoNetwork
            else -> ServerError
        }
    }
}

/** What the glasses show for a failed send; null for success. */
internal fun QueueResult.problem(): DictationProblem? = when (this) {
    is QueueResult.Accepted, QueueResult.Reachable -> null
    QueueResult.Rejected -> DictationProblem.REJECTED
    QueueResult.TooLong -> DictationProblem.TOO_LONG
    QueueResult.Clock -> DictationProblem.CLOCK
    QueueResult.NoNetwork -> DictationProblem.NO_NETWORK
    QueueResult.Timeout -> DictationProblem.TIMEOUT
    QueueResult.NeedsLogin -> DictationProblem.NEEDS_LOGIN
    QueueResult.ServerError -> DictationProblem.SERVER_ERROR
    QueueResult.InvalidEndpoint -> DictationProblem.NOT_CONFIGURED
}

internal class HttpRequest(
    val method: String,
    val url: String,
    val body: ByteArray?,
    val contentType: String?,
    val timeoutMs: Int,
)

internal class HttpResponse(val code: Int, val location: String?, val body: String)

/** One HTTP exchange, no redirects followed. Swappable so the redirect logic is unit-tested. */
internal fun interface HttpTransport {
    @Throws(IOException::class)
    fun execute(request: HttpRequest): HttpResponse
}

/**
 * Talks to the Apps Script web app. POST to /exec answers 302 → GET the googleusercontent URL,
 * which carries the doPost output; we follow that by hand so the POST is never re-sent and no
 * other host is ever contacted. One overall deadline (about 15 s) covers every hop. Blocking:
 * call off the main thread.
 */
internal class QueueClient(
    private val transport: HttpTransport = UrlConnectionTransport,
    private val deadlineMs: Long = DEFAULT_DEADLINE_MS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    fun submit(endpoint: String, envelope: String, deadlineMs: Long = this.deadlineMs): QueueResult {
        val url = QueueEndpoint.normalize(endpoint) ?: return QueueResult.InvalidEndpoint
        return exchange(
            HttpRequest("POST", url, envelope.toByteArray(Charsets.UTF_8), "application/json; charset=utf-8", 0),
            QueueResult::ofSubmitBody,
            deadlineMs,
        )
    }

    /** "測試連線": a ping without a token. Sends nothing sensitive; expects the generic refusal. */
    fun testConnection(endpoint: String): QueueResult {
        val url = QueueEndpoint.normalize(endpoint) ?: return QueueResult.InvalidEndpoint
        return exchange(HttpRequest("GET", "$url?action=ping", null, null, 0), QueueResult::ofPingBody, deadlineMs)
    }

    private fun exchange(first: HttpRequest, mapBody: (String) -> QueueResult, budgetMs: Long): QueueResult {
        val deadline = clock() + budgetMs
        var request = first
        repeat(MAX_HOPS) {
            val remaining = deadline - clock()
            if (remaining <= 0) return QueueResult.Timeout
            val response = try {
                transport.execute(request.withTimeout(remaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()))
            } catch (error: IOException) {
                return QueueResult.ofException(error)
            } catch (error: RuntimeException) {
                return QueueResult.ServerError
            }
            when (response.code) {
                200 -> return mapBody(response.body)
                301, 302, 303, 307, 308 -> {
                    val location = response.location ?: return QueueResult.ServerError
                    val next = runCatching { URL(URL(request.url), location).toString() }.getOrNull()
                        ?: return QueueResult.ServerError
                    if (isLogin(next)) return QueueResult.NeedsLogin
                    if (!QueueEndpoint.isAllowedRedirect(next)) return QueueResult.ServerError
                    // Apps Script's 302 is answered with GET; the POST body has already been consumed.
                    request = HttpRequest("GET", next, null, null, 0)
                }
                401, 403 -> return QueueResult.NeedsLogin
                else -> return QueueResult.ServerError
            }
        }
        return QueueResult.ServerError
    }

    private fun isLogin(url: String): Boolean {
        val host = runCatching { URI(url).host }.getOrNull() ?: return false
        return host == "accounts.google.com" || host.endsWith(".accounts.google.com")
    }

    private fun HttpRequest.withTimeout(ms: Int) = HttpRequest(method, url, body, contentType, ms)

    companion object {
        /** Apps Script cold start + Drive write + redirect can exceed 15 s; the first try waits 35 s. */
        const val DEFAULT_DEADLINE_MS = 35_000L
        /** After an ambiguous first try, the same envelope is resent once to confirm (server is idempotent). */
        const val CONFIRM_DEADLINE_MS = 25_000L
        /** A failed command keeps its id for manual retries while its created_at is this fresh (server window ±5 min). */
        const val REUSE_ID_MS = 4 * 60_000L
        const val MAX_HOPS = 4
    }
}

/** HttpsURLConnection with redirects off; reads at most 64 KiB of body. */
internal object UrlConnectionTransport : HttpTransport {
    private const val MAX_BODY_BYTES = 64 * 1024

    override fun execute(request: HttpRequest): HttpResponse {
        val connection = URL(request.url).openConnection() as? HttpsURLConnection
            ?: throw IOException("not https")
        try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = request.timeoutMs
            connection.readTimeout = request.timeoutMs
            connection.requestMethod = request.method
            connection.setRequestProperty("Accept", "application/json")
            val body = request.body
            if (body != null) {
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(body.size)
                request.contentType?.let { connection.setRequestProperty("Content-Type", it) }
                connection.outputStream.use { it.write(body) }
            }
            val code = connection.responseCode
            val location = connection.getHeaderField("Location")
            val stream: InputStream? = if (code >= 400) connection.errorStream else connection.inputStream
            val text = stream?.use { readCapped(it) }.orEmpty()
            return HttpResponse(code, location, text)
        } finally {
            connection.disconnect()
        }
    }

    private fun readCapped(input: InputStream): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        while (out.size() < MAX_BODY_BYTES) {
            val n = input.read(buffer, 0, minOf(buffer.size, MAX_BODY_BYTES - out.size()))
            if (n < 0) break
            out.write(buffer, 0, n)
        }
        return out.toString(Charsets.UTF_8.name())
    }
}
