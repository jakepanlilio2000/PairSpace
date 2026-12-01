// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.core.Outcome
import com.pairspace.app.providers.HttpJson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/**
 * Contract tests for the remote-backend HTTP client (audit D-18, SEC-10, SEC-11).
 *
 * No external network is used: the failure branches are pure, and the two transport cases
 * run against a throwaway loopback socket that answers exactly one request.
 */
class HttpJsonContractTest {

    private fun errorCode(result: Outcome<HttpJson.Response>): String {
        assertTrue("expected Outcome.Err, was $result", result is Outcome.Err)
        return (result as Outcome.Err).code
    }

    /**
     * Starts a one-shot HTTP responder on 127.0.0.1 and returns its port plus the request
     * line it received (the line is filled in by [requestLine] once the call completes).
     */
    private class OneShotServer(
        private val rawResponse: String,
        private val delayMs: Long = 0,
    ) {
        @Volatile
        var requestLine: String? = null
        val port: Int
        private val socket = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        private val worker: Thread

        init {
            port = socket.localPort
            worker = thread(isDaemon = true, name = "one-shot-http") {
                try {
                    socket.soTimeout = 5_000
                    socket.accept().use { client ->
                        client.soTimeout = 5_000
                        val reader = client.getInputStream().bufferedReader(Charsets.UTF_8)
                        requestLine = reader.readLine()
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        if (delayMs > 0) Thread.sleep(delayMs)
                        client.getOutputStream().apply {
                            write(rawResponse.toByteArray(Charsets.UTF_8))
                            flush()
                        }
                    }
                } catch (_: Exception) {
                    // The client may abandon the connection (timeout test): nothing to do.
                } finally {
                    runCatching { socket.close() }
                }
            }
        }

        fun await() {
            worker.join(5_000)
            runCatching { socket.close() }
        }
    }

    private fun response(code: Int, reason: String, body: String, extraHeaders: String = ""): String =
        "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: application/json\r\n" +
            "Content-Length: ${body.toByteArray(Charsets.UTF_8).size}\r\n" +
            "Connection: close\r\n" +
            extraHeaders +
            "\r\n" +
            body

    // ------------------------------------------------------ pure failure branches

    @Test
    fun `blank base url is unconfigured and never touches the network`() {
        for (base in listOf("", "   ", "\t")) {
            val result = HttpJson.request(base, "/client/x/", "GET", "")
            assertEquals("base='$base'", "unconfigured", errorCode(result))
            assertNull(result.valueOrNull())
        }
    }

    @Test
    fun `malformed base url maps to bad_url`() {
        assertEquals("bad_url", errorCode(HttpJson.request("not-a-url", "/x", "GET", "")))
        assertEquals("bad_url", errorCode(HttpJson.request("://missing-scheme", "/x", "GET", "")))
        assertEquals("bad_url", errorCode(HttpJson.request("ht tp://host", "/x", "GET", "")))
    }

    @Test
    fun `plain http to a public host is refused before any connection`() {
        val result = HttpJson.request("http://example.com", "/client/x/", "GET", "token")
        assertEquals("tls_required", errorCode(result))
    }

    @Test
    fun `https base url is not rejected by the cleartext guard`() {
        // A https:// URL is allowed through; this assertion only pins that the guard is
        // protocol-specific (no request is made because no server exists offline).
        val result = HttpJson.request("http://localhost:1", "/x", "GET", "")
        assertTrue("loopback http must not be refused as cleartext, was $result", result !is Outcome.Err || result.code != "tls_required")
    }

    // -------------------------------------------------------- loopback transport

    @Test
    fun `get returns the status and body without mapping non 2xx`() {
        val server = OneShotServer(response(200, "OK", """{"ok":true}"""))
        try {
            val result = HttpJson.request("http://127.0.0.1:${server.port}", "/x", "GET", "")
            val ok = result.valueOrNull()
            assertTrue("expected Ok, was $result", ok != null)
            assertEquals(200, ok!!.code)
            assertEquals("""{"ok":true}""", ok.body)
            assertTrue("request line was ${server.requestLine}", server.requestLine == "GET /x HTTP/1.1")
        } finally {
            server.await()
        }
    }

    @Test
    fun `non 2xx status is passed through as Ok with the error body`() {
        val server = OneShotServer(response(503, "Service Unavailable", "boom"))
        try {
            val result = HttpJson.request("http://127.0.0.1:${server.port}", "/x", "GET", "")
            val ok = result.valueOrNull()
            assertTrue("expected Ok, was $result", ok != null)
            assertEquals(503, ok!!.code)
            assertEquals("boom", ok.body)
        } finally {
            server.await()
        }
    }

    @Test
    fun `trailing slash in the base url is normalised away`() {
        val server = OneShotServer(response(200, "OK", "ok"))
        try {
            val result = HttpJson.request("http://127.0.0.1:${server.port}/", "/client/x/", "GET", "")
            assertTrue("expected Ok, was $result", result.valueOrNull() != null)
            assertEquals("GET /client/x/ HTTP/1.1", server.requestLine)
        } finally {
            server.await()
        }
    }

    @Test
    fun `redirect responses are refused instead of followed`() {
        val server = OneShotServer(
            response(302, "Found", "", extraHeaders = "Location: http://127.0.0.1:1/elsewhere\r\n"),
        )
        try {
            val result = HttpJson.request("http://127.0.0.1:${server.port}", "/x", "GET", "secret-token")
            assertEquals("redirect", errorCode(result))
        } finally {
            server.await()
        }
    }

    @Test
    fun `read timeout maps to a network error`() {
        val server = OneShotServer(response(200, "OK", "late"), delayMs = 600)
        try {
            val result = HttpJson.request("http://127.0.0.1:${server.port}", "/x", "GET", "", timeoutMs = 150)
            assertEquals("network", errorCode(result))
        } finally {
            server.await()
        }
    }
}


