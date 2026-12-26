package com.dasong.rokidbus.plugin.xiaomi

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

class QueueClientTest {
    private val exec = "https://script.google.com/macros/s/AKfycbx1234567890abcdef_-XYZ/exec"
    private val echo = "https://script.googleusercontent.com/macros/echo?user_content_key=abc&lib=xyz"

    private class FakeTransport(private val answers: List<(HttpRequest) -> HttpResponse>) : HttpTransport {
        val seen = mutableListOf<HttpRequest>()
        override fun execute(request: HttpRequest): HttpResponse {
            seen += request
            return answers[seen.size - 1](request)
        }
    }

    private fun client(vararg answers: (HttpRequest) -> HttpResponse) = FakeTransport(answers.toList()).let { it to QueueClient(it) }

    @Test
    fun endpointMustBeAnAppsScriptExecUrl() {
        assertEquals(exec, QueueEndpoint.normalize("  $exec \n"))
        listOf(
            "http://script.google.com/macros/s/AKfycbx1234567890/exec",
            "https://script.google.com/macros/s/AKfycbx1234567890/dev",
            "https://script.google.com/macros/s/AKfycbx1234567890/exec?x=1",
            "https://script.google.com/macros/s/AKfycbx1234567890/exec#a",
            "https://script.google.com:444/macros/s/AKfycbx1234567890/exec",
            "https://user@script.google.com/macros/s/AKfycbx1234567890/exec",
            "https://script.google.com.evil.example/macros/s/AKfycbx1234567890/exec",
            "https://evil.example/macros/s/AKfycbx1234567890/exec",
            "https://script.google.com/a/macros/example.com/s/AKfycbx1234567890/exec",
            "https://script.google.com/macros/s/short/exec",
            "not a url",
            "",
        ).forEach { assertNull(it, QueueEndpoint.normalize(it)) }
        assertEquals("script.google.com/macros/s/AKfycb…-XYZ/exec", QueueEndpoint.display(exec))
    }

    @Test
    fun redirectHostsAreGoogleOnly() {
        assertTrue(QueueEndpoint.isAllowedRedirect(echo))
        assertTrue(QueueEndpoint.isAllowedRedirect("https://n-abc123-0lu-script.googleusercontent.com/x"))
        assertFalse(QueueEndpoint.isAllowedRedirect("http://script.googleusercontent.com/x"))
        assertFalse(QueueEndpoint.isAllowedRedirect("https://googleusercontent.com.evil.example/x"))
        assertFalse(QueueEndpoint.isAllowedRedirect("https://evil.example/x"))
    }

    @Test
    fun postThen302ThenGetTheEchoUrl() {
        val (transport, client) = client(
            { HttpResponse(302, echo, "<html>Moved</html>") },
            { HttpResponse(200, null, """{"ok":true,"id":"3f2b8c1e-9a4d-4c7e-8f10-2b6a5d9e1c03","received_at":"2026-12-20T11:43:31+08:00"}""") },
        )
        val result = client.submit(exec, "{\"payload\":\"x\",\"sig\":\"y\"}")
        assertEquals(QueueResult.Accepted("3f2b8c1e-9a4d-4c7e-8f10-2b6a5d9e1c03", "2026-12-20T11:43:31+08:00"), result)
        assertEquals(2, transport.seen.size)
        val post = transport.seen[0]
        assertEquals("POST", post.method)
        assertEquals(exec, post.url)
        assertArrayEquals("{\"payload\":\"x\",\"sig\":\"y\"}".toByteArray(), post.body)
        assertTrue(post.timeoutMs in 1..QueueClient.DEFAULT_DEADLINE_MS.toInt())
        val get = transport.seen[1]
        assertEquals("GET", get.method)
        assertEquals(echo, get.url)
        assertNull("the POST body is never re-sent", get.body)
    }

    @Test
    fun serverAnswersMapToResults() {
        fun via(body: String) = client({ HttpResponse(302, echo, "") }, { HttpResponse(200, null, body) }).second.submit(exec, "{}")
        assertEquals(QueueResult.Rejected, via("""{"ok":false}"""))
        assertEquals(QueueResult.TooLong, via("""{"ok":false,"error":"too_long"}"""))
        assertEquals(QueueResult.Clock, via("""{"ok":false,"error":"clock"}"""))
        assertEquals(QueueResult.Rejected, via("""{"ok":false,"error":"something_new"}"""))
        assertEquals(QueueResult.ServerError, via("<!DOCTYPE html><title>Error</title>"))
        assertEquals(QueueResult.ServerError, via("""{"ok":true}"""))
        assertEquals(QueueResult.ServerError, via("""{"latest_id":null}"""))
    }

    @Test
    fun unexpectedRedirectsAndCodes() {
        assertEquals(QueueResult.ServerError, client({ HttpResponse(302, "https://evil.example/x", "") }).second.submit(exec, "{}"))
        assertEquals(QueueResult.ServerError, client({ HttpResponse(302, null, "") }).second.submit(exec, "{}"))
        assertEquals(
            QueueResult.NeedsLogin,
            client({ HttpResponse(302, "https://accounts.google.com/ServiceLogin?continue=x", "") }).second.submit(exec, "{}"),
        )
        assertEquals(QueueResult.NeedsLogin, client({ HttpResponse(403, null, "") }).second.submit(exec, "{}"))
        assertEquals(QueueResult.ServerError, client({ HttpResponse(500, null, "") }).second.submit(exec, "{}"))
        val loop = (1..QueueClient.MAX_HOPS).map { { _: HttpRequest -> HttpResponse(302, echo, "") } }
        assertEquals(QueueResult.ServerError, FakeTransport(loop).let { QueueClient(it).submit(exec, "{}") })
        assertEquals(QueueResult.InvalidEndpoint, client().second.submit("https://evil.example/x", "{}"))
    }

    @Test
    fun networkFailuresMapToPlainResults() {
        fun failing(error: IOException) = client({ throw error }).second.submit(exec, "{}")
        assertEquals(QueueResult.NoNetwork, failing(UnknownHostException("script.google.com")))
        assertEquals(QueueResult.NoNetwork, failing(ConnectException()))
        assertEquals(QueueResult.Timeout, failing(SocketTimeoutException()))
        assertEquals(QueueResult.ServerError, failing(SSLHandshakeException("x")))
        assertEquals(QueueResult.ServerError, failing(IOException("reset")))
    }

    @Test
    fun oneDeadlineCoversEveryHop() {
        var now = 0L
        val transport = FakeTransport(
            listOf(
                { request -> now += 14_000; assertEquals(15_000, request.timeoutMs); HttpResponse(302, echo, "") },
                { request -> assertEquals(1_000, request.timeoutMs); now += 2_000; HttpResponse(302, echo, "") },
            ),
        )
        val result = QueueClient(transport, deadlineMs = 15_000, clock = { now }).submit(exec, "{}")
        assertEquals(QueueResult.Timeout, result)
        assertEquals(2, transport.seen.size)
    }

    @Test
    fun testConnectionPingsWithoutATokenAndExpectsTheGenericRefusal() {
        val (transport, client) = client({ HttpResponse(302, echo, "") }, { HttpResponse(200, null, """{"ok":false}""") })
        assertEquals(QueueResult.Reachable, client.testConnection(exec))
        assertEquals("GET", transport.seen[0].method)
        assertEquals("$exec?action=ping", transport.seen[0].url)
        assertNull(transport.seen[0].body)
        assertEquals(QueueResult.ServerError, QueueResult.ofPingBody("""{"latest_id":null,"latest_at":null}"""))
        assertEquals(QueueResult.ServerError, QueueResult.ofPingBody("<html>"))
    }

    @Test
    fun everyFailureHasAPlainGlassesMessage() {
        assertNull(QueueResult.Accepted("x", null).problem())
        assertEquals(DictationProblem.REJECTED, QueueResult.Rejected.problem())
        assertEquals("送出被拒，請檢查密鑰設定", QueueResult.Rejected.problem()!!.message)
        assertEquals(DictationProblem.TOO_LONG, QueueResult.TooLong.problem())
        assertEquals("超過 1,000 字，請重說", QueueResult.TooLong.problem()!!.message)
        assertEquals(DictationProblem.CLOCK, QueueResult.Clock.problem())
        assertEquals(DictationProblem.NO_NETWORK, QueueResult.NoNetwork.problem())
        assertEquals(DictationProblem.TIMEOUT, QueueResult.Timeout.problem())
        assertEquals(DictationProblem.NEEDS_LOGIN, QueueResult.NeedsLogin.problem())
        assertEquals(DictationProblem.SERVER_ERROR, QueueResult.ServerError.problem())
        assertEquals(DictationProblem.NOT_CONFIGURED, QueueResult.InvalidEndpoint.problem())
        // Too long is re-dictated; everything else on the network side resends the same text.
        assertEquals(RetryKind.REDICTATE, DictationProblem.TOO_LONG.retry)
        listOf(
            DictationProblem.REJECTED, DictationProblem.CLOCK, DictationProblem.NO_NETWORK, DictationProblem.TIMEOUT,
            DictationProblem.NEEDS_LOGIN, DictationProblem.SERVER_ERROR, DictationProblem.NOT_CONFIGURED,
        ).forEach { assertEquals(it.name, RetryKind.RESEND, it.retry) }
    }

    @Test
    fun modeDefaultsToTheRealQueueOnceConfigured() {
        assertEquals(SendMode.MOCK_UNCONFIGURED, SendMode.resolve(false, null, false))
        assertEquals(SendMode.MOCK_UNCONFIGURED, SendMode.resolve(false, exec, false))
        assertEquals(SendMode.MOCK_UNCONFIGURED, SendMode.resolve(false, "https://evil.example/x", true))
        assertEquals(SendMode.ENDPOINT, SendMode.resolve(false, exec, true))
        assertEquals(SendMode.MOCK_FORCED, SendMode.resolve(true, exec, true))
    }
}
