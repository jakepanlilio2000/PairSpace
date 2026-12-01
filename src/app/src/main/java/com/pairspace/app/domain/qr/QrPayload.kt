// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.domain.qr

import com.pairspace.app.core.Outcome
import com.pairspace.app.pairing.PairingCode

/**
 * The QR pairing payload (`docs/design/G_BACKUP_DISCOVERY_RELAY.md` §3.1).
 *
 * ```text
 * pairspace://pair/1?c=<8 chars>&e=<ipv4>:<port>&f=<8 hex>
 * ```
 *
 * The worst case is 64 characters (version 5 at ECC M, 84 bytes), so it always fits the pure
 * encoder. The encoder writes a fixed query order; the parser accepts any order but rejects
 * duplicate keys, unknown keys, missing keys, non-ASCII text and anything over [MAX_LENGTH].
 * A QR is only a *hint*: the six-digit SAS compared by the two humans stays the key authority.
 */
object QrPayload {

    const val SCHEME: String = "pairspace://pair/1"
    const val MAX_LENGTH: Int = 128
    const val MIN_PORT: Int = 1024
    const val MAX_PORT: Int = 65535
    const val FINGERPRINT_HEX_CHARS: Int = 8

    data class QrInvite(
        val code: String,
        val host: String,
        val port: Int,
        val fingerprintPrefix: String,
    ) {
        fun address(): String = "$host:$port"
    }

    fun encode(invite: QrInvite): Outcome<String> {
        val code = PairingCode.normalize(invite.code)
            ?: return Outcome.Err("bad_code", "That pairing code is not eight valid characters.")
        if (PairingCode.decode(code) == null) {
            return Outcome.Err("bad_code", "That pairing code is not a valid invite.")
        }
        if (!PairingCode.isDialableHost(invite.host)) {
            return Outcome.Err("bad_host", "That address is not a usable Wi-Fi IPv4 address.")
        }
        if (invite.port !in MIN_PORT..MAX_PORT) {
            return Outcome.Err("bad_port", "That port is out of range.")
        }
        val fingerprint = invite.fingerprintPrefix.lowercase()
        if (!fingerprint.matches(Regex("[0-9a-f]{$FINGERPRINT_HEX_CHARS}"))) {
            return Outcome.Err("bad_fingerprint", "That key fingerprint is not eight hex characters.")
        }
        val payload = "$SCHEME?c=$code&e=${invite.host}:${invite.port}&f=$fingerprint"
        if (payload.length > MAX_LENGTH) {
            return Outcome.Err("too_long", "That invite is too long for a QR code.")
        }
        return Outcome.Ok(payload)
    }

    fun parse(text: String?): Outcome<QrInvite> {
        val raw = text?.trim().orEmpty()
        if (raw.isEmpty()) return Outcome.Err("empty", "There is no invite in that code.")
        if (raw.length > MAX_LENGTH) return Outcome.Err("too_long", "That code is not a PairSpace invite.")
        if (raw.any { it.code !in 0x20..0x7E }) {
            return Outcome.Err("bad_charset", "That code is not a PairSpace invite.")
        }
        val prefix = "$SCHEME?"
        if (!raw.startsWith(prefix)) {
            return Outcome.Err("bad_scheme", "That code is not a PairSpace invite.")
        }
        val query = raw.substring(prefix.length)
        val values = LinkedHashMap<String, String>()
        for (part in query.split('&')) {
            val split = part.indexOf('=')
            if (split <= 0 || split == part.length - 1) {
                return Outcome.Err("bad_query", "That invite is incomplete.")
            }
            val key = part.substring(0, split)
            val value = part.substring(split + 1)
            if (key !in setOf("c", "e", "f")) return Outcome.Err("unknown_key", "That invite has an unknown field.")
            if (values.containsKey(key)) return Outcome.Err("duplicate_key", "That invite repeats a field.")
            values[key] = value
        }
        val code = values["c"] ?: return Outcome.Err("missing_key", "That invite is missing its pairing code.")
        val endpoint = values["e"] ?: return Outcome.Err("missing_key", "That invite is missing its address.")
        val fingerprint = values["f"] ?: return Outcome.Err("missing_key", "That invite is missing its key fingerprint.")

        val normalizedCode = PairingCode.normalize(code)
            ?: return Outcome.Err("bad_code", "That pairing code is damaged.")
        if (PairingCode.decode(normalizedCode) == null) {
            return Outcome.Err("bad_code", "That pairing code is damaged.")
        }
        val colon = endpoint.lastIndexOf(':')
        if (colon <= 0) return Outcome.Err("bad_endpoint", "That invite's address is damaged.")
        val host = endpoint.substring(0, colon)
        val port = endpoint.substring(colon + 1).toIntOrNull()
            ?: return Outcome.Err("bad_endpoint", "That invite's address is damaged.")
        if (!PairingCode.isDialableHost(host)) {
            return Outcome.Err("bad_host", "That invite does not carry a usable Wi-Fi address.")
        }
        if (port !in MIN_PORT..MAX_PORT) {
            return Outcome.Err("bad_port", "That invite's port is out of range.")
        }
        val lowerFingerprint = fingerprint.lowercase()
        if (!lowerFingerprint.matches(Regex("[0-9a-f]{$FINGERPRINT_HEX_CHARS}"))) {
            return Outcome.Err("bad_fingerprint", "That invite's key fingerprint is damaged.")
        }
        return Outcome.Ok(QrInvite(normalizedCode, host, port, lowerFingerprint))
    }

    fun looksLikePairInvite(text: String?): Boolean =
        text?.trim()?.startsWith("$SCHEME?") == true
}
