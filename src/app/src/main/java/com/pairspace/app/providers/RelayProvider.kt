// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.providers

import com.pairspace.app.core.Outcome
import com.pairspace.app.pairing.RelayFrames
import com.pairspace.app.pairing.RelayWire
import java.util.Base64

/**
 * HTTPS relay transport seam (`docs/design/G_BACKUP_DISCOVERY_RELAY.md` §4.9).
 *
 * This class only moves opaque boxes: it never parses or stores a box payload, so a malicious
 * relay operator cannot make it fabricate success. Every call is gated by [isConfigured] — a fresh
 * install makes no relay request at all — and the inherited [HttpJson] rules stay intact: HTTPS is
 * required for a real host, cleartext only for the loopback test hosts, redirects are refused and
 * no certificate is pinned or added.
 */
class RelayProvider(
    private val baseUrl: String,
    private val token: String = "",
    private val http: (String, String, String, String, String?, Int) -> Outcome<HttpJson.Response> = { url, path, method, auth, body, timeout ->
        HttpJson.requestText(url, path, method, auth, body, timeout)
    },
) {

    fun isConfigured(): Boolean {
        val url = baseUrl.trim()
        if (url.isBlank()) return false
        val loopback = url.startsWith("http://127.0.0.1") || url.startsWith("http://localhost") ||
            url.startsWith("http://10.0.2.2")
        return url.startsWith("https://") || loopback
    }

    fun push(fromHex: String, toHex: String, frameId: String, expSeconds: Long, box: ByteArray): Outcome<RelayWire.PushAck> {
        if (!isConfigured()) return Outcome.Err("unconfigured", "No relay URL is configured.")
        if (!RelayFrames.isFingerprint(fromHex) || !RelayFrames.isFingerprint(toHex)) {
            return Outcome.Err("bad_fingerprint", "A relay fingerprint is malformed.")
        }
        if (!RelayFrames.isFrameId(frameId)) return Outcome.Err("bad_frame_id", "The relay frame id is malformed.")
        if (box.size > RelayFrames.MAX_BOX_BYTES) return Outcome.Err("too_large", "That frame is too large for the relay.")
        val body = RelayWire.pushBody(
            from = fromHex,
            to = toHex,
            frameId = frameId,
            expSeconds = expSeconds,
            boxBase64 = Base64.getUrlEncoder().withoutPadding().encodeToString(box),
        )
        return post(RelayWire.ENDPOINT_PUSH, body) { RelayWire.parsePushResponse(it) }
    }

    fun pull(recipientFingerprint: String, since: Long, max: Int = RelayWire.DEFAULT_PULL_MAX): Outcome<RelayWire.PullResult> {
        if (!isConfigured()) return Outcome.Err("unconfigured", "No relay URL is configured.")
        if (!RelayFrames.isFingerprint(recipientFingerprint)) {
            return Outcome.Err("bad_fingerprint", "A relay fingerprint is malformed.")
        }
        return post(RelayWire.ENDPOINT_PULL, RelayWire.pullBody(recipientFingerprint, max, since)) {
            RelayWire.parsePullResponse(it)
        }
    }

    fun ack(recipientFingerprint: String, ids: List<String>): Outcome<Int> {
        if (ids.isEmpty()) return Outcome.Ok(0)
        if (!isConfigured()) return Outcome.Err("unconfigured", "No relay URL is configured.")
        if (!RelayFrames.isFingerprint(recipientFingerprint)) {
            return Outcome.Err("bad_fingerprint", "A relay fingerprint is malformed.")
        }
        if (ids.any { !RelayFrames.isFrameId(it) }) return Outcome.Err("bad_frame_id", "A relay frame id is malformed.")
        return post(RelayWire.ENDPOINT_ACK, RelayWire.ackBody(recipientFingerprint, ids)) { RelayWire.parseAckResponse(it) }
    }

    fun health(): Outcome<RelayWire.Health> {
        if (!isConfigured()) return Outcome.Err("unconfigured", "No relay URL is configured.")
        val response = http(baseUrl.trim(), RelayWire.ENDPOINT_HEALTH, "GET", token, null, 10_000)
        return when (response) {
            is Outcome.Err -> response
            is Outcome.Ok -> {
                if (response.value.code !in 200..299) {
                    RelayWire.mapStatus(response.value.code, response.value.body)
                } else {
                    RelayWire.parseHealth(response.value.body)
                }
            }
        }
    }

    private fun <T> post(
        path: String,
        body: String,
        parse: (String) -> Outcome<T>,
    ): Outcome<T> {
        val response = http(baseUrl.trim(), path, "POST", token, body, 15_000)
        return when (response) {
            is Outcome.Err -> response
            is Outcome.Ok -> {
                val code = response.value.code
                // A duplicate push answers 409; the frame is already queued, so it surfaces as
                // the stable "replay" code and the caller treats it as delivered.
                if (code !in 200..299) {
                    RelayWire.mapStatus(code, response.value.body)
                } else {
                    parse(response.value.body)
                }
            }
        }
    }

    /** The box is base64url-unpadded on the wire; this helper decodes it for the applier. */
    fun decodeBox(boxBase64: String): ByteArray? = runCatching {
        Base64.getUrlDecoder().decode(boxBase64)
    }.getOrNull()
}
