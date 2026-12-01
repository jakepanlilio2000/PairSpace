// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.pairing

import com.pairspace.app.core.Outcome
import com.pairspace.app.domain.Json

/**
 * The relay HTTP bodies (`docs/design/G_BACKUP_DISCOVERY_RELAY.md` §4.2), pure JVM.
 *
 * Hand-written with the shared [Json] codec because the Android `org.json` implementation is not
 * available in the JVM test runtime, and these exact strings are pinned against
 * `relay/contract/v1.json`. The relay provider only moves bytes: it never inspects a `box`.
 */
object RelayWire {

    const val HEALTH_SERVICE: String = "pairspace-relay/1"
    const val DEFAULT_PULL_MAX: Int = 4
    const val ENDPOINT_PUSH: String = "/v1/sync/push"
    const val ENDPOINT_PULL: String = "/v1/sync/pull"
    const val ENDPOINT_ACK: String = "/v1/sync/ack"
    const val ENDPOINT_HEALTH: String = "/v1/sync/health"

    fun pushBody(from: String, to: String, frameId: String, expSeconds: Long, boxBase64: String): String =
        Json.encode(
            linkedMapOf<String, Any?>(
                "v" to 1,
                "from" to from,
                "to" to to,
                "frameId" to frameId,
                "exp" to expSeconds,
                "box" to boxBase64,
            ),
        )

    fun pullBody(recipientFingerprint: String, max: Int = DEFAULT_PULL_MAX, since: Long): String =
        Json.encode(
            linkedMapOf<String, Any?>(
                "v" to 1,
                "fp" to recipientFingerprint,
                "max" to max,
                "since" to since,
            ),
        )

    fun ackBody(recipientFingerprint: String, ids: List<String>): String =
        Json.encode(
            linkedMapOf<String, Any?>(
                "v" to 1,
                "fp" to recipientFingerprint,
                "ids" to ids,
            ),
        )

    data class PushAck(val accepted: Int, val queued: Int, val serverTime: Long)

    data class FrameDto(
        val frameId: String,
        val from: String,
        val receivedAt: Long,
        val exp: Long,
        val box: String,
    )

    data class PullResult(
        val frames: List<FrameDto>,
        val more: Boolean,
        val cursor: Long,
        val serverTime: Long,
    )

    data class Health(val service: String, val nowMs: Long, val frames: Int)

    fun parsePushResponse(body: String): Outcome<PushAck> = try {
        val root = okRoot(body)
        Outcome.Ok(
            PushAck(
                accepted = (root["accepted"] as? Long)?.toInt() ?: 1,
                queued = (root["queued"] as? Long)?.toInt() ?: 0,
                serverTime = (root["serverTime"] as? Long) ?: 0L,
            ),
        )
    } catch (t: Throwable) {
        Outcome.Err("bad_response", "The relay sent an unexpected answer.")
    }

    fun parsePullResponse(body: String): Outcome<PullResult> = try {
        val root = okRoot(body)
        val frames = ArrayList<FrameDto>()
        (root["frames"] as? List<*>)?.forEach { raw ->
            val item = raw as? Map<*, *> ?: return@forEach
            frames.add(
                FrameDto(
                    frameId = item["frameId"] as? String ?: return@forEach,
                    from = item["from"] as? String ?: return@forEach,
                    receivedAt = (item["receivedAt"] as? Long) ?: 0L,
                    exp = (item["exp"] as? Long) ?: 0L,
                    box = item["box"] as? String ?: return@forEach,
                ),
            )
        }
        Outcome.Ok(
            PullResult(
                frames = frames,
                more = (root["more"] as? Boolean) ?: false,
                cursor = (root["cursor"] as? Long) ?: 0L,
                serverTime = (root["serverTime"] as? Long) ?: 0L,
            ),
        )
    } catch (t: Throwable) {
        Outcome.Err("bad_response", "The relay sent an unexpected answer.")
    }

    fun parseAckResponse(body: String): Outcome<Int> = try {
        val root = okRoot(body)
        Outcome.Ok((root["purged"] as? Long)?.toInt() ?: 0)
    } catch (t: Throwable) {
        Outcome.Err("bad_response", "The relay sent an unexpected answer.")
    }

    fun parseHealth(body: String): Outcome<Health> = try {
        val root = okRoot(body)
        Outcome.Ok(
            Health(
                service = root["service"] as? String ?: "",
                nowMs = (root["now"] as? Long) ?: 0L,
                frames = (root["frames"] as? Long)?.toInt() ?: 0,
            ),
        )
    } catch (t: Throwable) {
        Outcome.Err("bad_response", "The relay sent an unexpected answer.")
    }

    /** The relay's snake_case error code, or null when the body is not an error. */
    fun errorCode(body: String?): String? = runCatching {
        if (body.isNullOrBlank()) return null
        val root = Json.parseObject(body)
        if ((root["ok"] as? Boolean) != false) return null
        root["code"] as? String
    }.getOrNull()

    private fun okRoot(body: String): Map<String, Any?> {
        val root = Json.parseObject(body)
        require((root["ok"] as? Boolean) != false) { "relay answered with an error" }
        return root
    }

    /** Maps the HTTP status (and the relay's code) onto the shared `Outcome.Err` vocabulary. */
    fun mapStatus(status: Int, body: String?): Outcome.Err {
        val code = errorCode(body)
        return when {
            status == 401 || status == 403 -> Outcome.Err("auth", "The relay rejected the token.")
            status == 409 -> Outcome.Err("replay", "The relay already has that frame.")
            status == 413 -> Outcome.Err("too_large", "That frame is too large for the relay.")
            status == 429 -> Outcome.Err(if (code == "queue_full") "queue_full" else "rate_limited", "The relay is busy; try again later.")
            status == 404 -> Outcome.Err("not_found", "The relay endpoint is missing.")
            status == 405 -> Outcome.Err("method_not_allowed", "The relay does not accept that method.")
            status in 500..599 -> Outcome.Err("retryable", "The relay is temporarily unavailable.")
            status in 400..499 -> Outcome.Err(code ?: "bad_request", "The relay rejected the request.")
            else -> Outcome.Err("network", "The relay request failed.")
        }
    }
}
