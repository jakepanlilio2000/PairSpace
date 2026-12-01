// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.core.Outcome
import com.pairspace.app.domain.Json
import com.pairspace.app.pairing.RelayFrames
import com.pairspace.app.pairing.RelayWire
import com.pairspace.app.providers.HttpJson
import com.pairspace.app.providers.RelayProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Relay wire contract (`G §4.2`, §4.8): exact bodies, response/error parsing, the provider's
 * configuration gate and the policy mirror loaded from the shared `relay/contract/v1.json`.
 */
class RelayWireTest {

    private fun contract(): Map<String, Any?> {
        val candidates = listOf(
            File("../../relay/contract/v1.json"),
            File("../relay/contract/v1.json"),
            File("relay/contract/v1.json"),
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("relay/contract/v1.json is missing; the contract must not be skipped")
        return Json.parseObject(file.readText())
    }

    @Suppress("UNCHECKED_CAST")
    private fun fixture(name: String): Map<String, Any?> =
        (contract()["fixtures"] as Map<String, Any?>)[name] as Map<String, Any?>

    @Test
    fun `the push body matches the contract fixture exactly`() {
        val expected = Json.encode(fixture("push"))
        val actual = RelayWire.pushBody(
            from = "9f0c1a2b3c4d5e6f",
            to = "0a1b2c3d4e5f6071",
            frameId = "8e2f0a1b9c3d4e5f6a7b8c9d0e1f2a3b",
            expSeconds = 1_790_600_000L,
            boxBase64 = "AbCd",
        )
        assertEquals(expected, actual)
    }

    @Test
    fun `the pull and ack bodies match the fixtures`() {
        assertEquals(Json.encode(fixture("pull")), RelayWire.pullBody("0a1b2c3d4e5f6071", 4, 1_790_000_000_000L))
        assertEquals(
            Json.encode(fixture("ack")),
            RelayWire.ackBody("0a1b2c3d4e5f6071", listOf("8e2f0a1b9c3d4e5f6a7b8c9d0e1f2a3b")),
        )
    }

    @Test
    fun `responses parse and malformed answers are typed errors`() {
        val push = RelayWire.parsePushResponse("{\"v\":1,\"ok\":true,\"accepted\":1,\"queued\":3,\"serverTime\":1790000000123}")
        assertTrue(push is Outcome.Ok)
        assertEquals(1, (push as Outcome.Ok).value.accepted)
        assertEquals(3, push.value.queued)

        val pullJson = Json.encode(fixture("pullResponse"))
        val pull = RelayWire.parsePullResponse(pullJson)
        assertTrue(pull is Outcome.Ok)
        val result = (pull as Outcome.Ok).value
        assertEquals(1, result.frames.size)
        assertEquals("AbCd", result.frames.single().box)
        assertEquals("9f0c1a2b3c4d5e6f", result.frames.single().from)
        assertFalse(result.more)

        val ack = RelayWire.parseAckResponse("{\"v\":1,\"ok\":true,\"purged\":2}")
        assertEquals(2, (ack as Outcome.Ok).value)
        val health = RelayWire.parseHealth(Json.encode(fixture("health")))
        assertEquals("pairspace-relay/1", (health as Outcome.Ok).value.service)

        assertTrue(RelayWire.parsePullResponse("not json") is Outcome.Err)
        assertTrue(RelayWire.parseHealth("{\"v\":1,\"ok\":false}") is Outcome.Err)
        assertTrue(RelayWire.parsePushResponse("{\"ok\":false}") is Outcome.Err)
    }

    @Test
    fun `errors map to the shared outcome vocabulary`() {
        assertEquals("auth", RelayWire.mapStatus(401, null).code)
        assertEquals("replay", RelayWire.mapStatus(409, null).code)
        assertEquals("too_large", RelayWire.mapStatus(413, null).code)
        assertEquals("rate_limited", RelayWire.mapStatus(429, "{\"v\":1,\"ok\":false,\"code\":\"rate_limited\"}").code)
        assertEquals("queue_full", RelayWire.mapStatus(429, "{\"v\":1,\"ok\":false,\"code\":\"queue_full\"}").code)
        assertEquals("not_found", RelayWire.mapStatus(404, null).code)
        assertEquals("retryable", RelayWire.mapStatus(503, null).code)
        assertEquals("bad_request", RelayWire.mapStatus(400, null).code)
        assertEquals("bad_request", RelayWire.mapStatus(400, "{\"ok\":false,\"code\":\"bad_request\"}").code)
        assertEquals("rate_limited", RelayWire.errorCode("{\"ok\":false,\"code\":\"rate_limited\"}"))
        assertNull(RelayWire.errorCode("{\"ok\":true}"))
        assertNull(RelayWire.errorCode(null))
    }

    @Test
    fun `the provider makes no request when it is not configured`() {
        var calls = 0
        val provider = RelayProvider("", "") { _, _, _, _, _, _ ->
            calls++
            Outcome.Err("unexpected", "must not be called")
        }
        assertFalse(provider.isConfigured())
        assertTrue(provider.push("9f0c1a2b3c4d5e6f", "0a1b2c3d4e5f6071", RelayFrames.newFrameId(), 1L, byteArrayOf(1)) is Outcome.Err)
        assertTrue(provider.pull("0a1b2c3d4e5f6071", 0L) is Outcome.Err)
        assertTrue(provider.ack("0a1b2c3d4e5f6071", emptyList()) is Outcome.Ok)
        assertTrue(provider.health() is Outcome.Err)
        assertEquals("no request may be made while unconfigured", 0, calls)
        assertFalse(RelayProvider("ftp://relay.example.com").isConfigured())
        assertTrue(RelayProvider("https://relay.example.com").isConfigured())
        assertTrue(RelayProvider("http://127.0.0.1:8080").isConfigured())
        assertFalse(RelayProvider("http://relay.example.com").isConfigured())
    }

    @Test
    fun `the provider maps a healthy push and a 401`() {
        val provider = RelayProvider("https://relay.example.com", "token") { _, path, method, token, body, _ ->
            when (path) {
                RelayWire.ENDPOINT_PUSH -> {
                    assertEquals("POST", method)
                    assertEquals("token", token)
                    assertNotNull(body)
                    Outcome.Ok(HttpJson.Response(200, "{\"v\":1,\"ok\":true,\"accepted\":1,\"queued\":1,\"serverTime\":5}"))
                }
                RelayWire.ENDPOINT_HEALTH -> Outcome.Ok(HttpJson.Response(401, "{\"ok\":false,\"code\":\"auth\"}"))
                else -> Outcome.Ok(HttpJson.Response(500, ""))
            }
        }
        val push = provider.push("9f0c1a2b3c4d5e6f", "0a1b2c3d4e5f6071", RelayFrames.newFrameId(), 100L, byteArrayOf(1, 2, 3))
        assertTrue("$push", push is Outcome.Ok)
        val health = provider.health()
        assertEquals("auth", (health as Outcome.Err).code)
        assertNull(provider.decodeBox("!!!not-base64!!!"))
    }

    @Test
    fun `the policy mirror matches the shared contract`() {
        val limits = contract()["limits"] as Map<*, *>
        fun value(key: String): Long = (limits[key] as Long)
        assertEquals(64, value("maxFramesPerRecipient").toInt())
        assertEquals(1_048_576L, value("maxBytesPerRecipient"))
        assertEquals(4, value("pullMax").toInt())
        assertEquals(604_800L, value("ttlSeconds"))
        assertEquals(60L, value("leaseSeconds"))
        assertEquals(2, value("maxDeliveries").toInt())
        assertEquals(30, value("pushPerMinute").toInt())
        assertEquals(240, value("perIpPerMinute").toInt())
        assertEquals(4, (contract()["endpoints"] as Map<*, *>).size)
    }
}
