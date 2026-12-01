// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.pairing

import com.pairspace.app.core.Outcome
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The zero-knowledge relay "box" codec (`docs/design/G_BACKUP_DISCOVERY_RELAY.md` §4.3).
 *
 * The relay stores opaque boxes; it never holds a key. A box is sealed under the **already-paired**
 * root keys, so only the two phones can open it:
 *
 * ```text
 * box        = 0x01 ‖ nonce(12) ‖ AES-256-GCM ciphertext+tag
 * key        = a2b when selfRole == A, b2a when selfRole == B
 * aad        = "relay/1|" + from + "|" + to + "|" + frameId
 * plaintext  = one SyncWire envelope (≤ 60 KiB)
 * ```
 *
 * The AAD binds the box to its sender, recipient and frame id, so a malicious relay can drop or
 * replay a frame (both detected by the client LRU / envelope cursors) but cannot re-address it.
 */
object RelayFrames {

    const val BOX_VERSION: Int = 1
    const val MAX_BOX_BYTES: Int = 61_472
    const val MAX_ENVELOPE_BYTES: Int = 60 * 1024
    const val NONCE_BYTES: Int = 12
    const val TAG_BITS: Int = 128
    const val FINGERPRINT_HEX_CHARS: Int = 16
    const val FRAME_ID_HEX_CHARS: Int = 32

    private val FINGERPRINT = Regex("[0-9a-f]{$FINGERPRINT_HEX_CHARS}")
    private val FRAME_ID = Regex("[0-9a-f]{$FRAME_ID_HEX_CHARS}")
    private val RANDOM = java.security.SecureRandom()

    /** A sealed relay frame ready to POST. */
    data class RelayFrame(
        val fromHex: String,
        val toHex: String,
        val frameId: String,
        val expSeconds: Long,
        val box: ByteArray,
    )

    fun isFingerprint(value: String): Boolean = FINGERPRINT.matches(value)

    fun isFrameId(value: String): Boolean = FRAME_ID.matches(value)

    fun aad(fromHex: String, toHex: String, frameId: String): ByteArray =
        "relay/1|$fromHex|$toHex|$frameId".toByteArray(Charsets.UTF_8)

    /** Direction key for the *sender* of a box. */
    fun senderKey(keys: LanSessionKeys, selfRole: PairRole): ByteArray =
        if (selfRole == PairRole.A) keys.a2b else keys.b2a

    /** Direction key for the *recipient* of a box. */
    fun recipientKey(keys: LanSessionKeys, selfRole: PairRole): ByteArray =
        if (selfRole == PairRole.A) keys.b2a else keys.a2b

    /** Seals [envelope] for [toHex]; the caller persists/inspects nothing. */
    fun seal(
        keys: LanSessionKeys,
        selfRole: PairRole,
        fromHex: String,
        toHex: String,
        frameId: String,
        expSeconds: Long,
        envelope: ByteArray,
    ): Outcome<ByteArray> {
        if (!isFingerprint(fromHex) || !isFingerprint(toHex)) {
            return Outcome.Err("bad_fingerprint", "A relay fingerprint is malformed.")
        }
        if (!isFrameId(frameId)) return Outcome.Err("bad_frame_id", "The relay frame id is malformed.")
        if (expSeconds <= 0) return Outcome.Err("bad_expiry", "The relay frame expiry is invalid.")
        if (envelope.isEmpty()) return Outcome.Err("empty_envelope", "There is nothing to send.")
        if (envelope.size > MAX_ENVELOPE_BYTES) {
            return Outcome.Err("envelope_too_large", "That update is too large for the relay.")
        }
        return runCatching {
            val nonce = ByteArray(NONCE_BYTES).also { RANDOM.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(senderKey(keys, selfRole), "AES"), GCMParameterSpec(TAG_BITS, nonce))
            cipher.updateAAD(aad(fromHex, toHex, frameId))
            val sealed = cipher.doFinal(envelope)
            val box = ByteArray(1 + NONCE_BYTES + sealed.size)
            box[0] = BOX_VERSION.toByte()
            nonce.copyInto(box, 1)
            sealed.copyInto(box, 1 + NONCE_BYTES)
            if (box.size > MAX_BOX_BYTES) return Outcome.Err("box_too_large", "That update is too large for the relay.")
            Outcome.Ok(box)
        }.getOrElse { Outcome.Err("encrypt_failed", "Could not seal that update.") }
    }

    /** Opens a box addressed to this device; null failures are typed, never an exception. */
    fun open(
        keys: LanSessionKeys,
        selfRole: PairRole,
        fromHex: String,
        toHex: String,
        frameId: String,
        box: ByteArray,
    ): Outcome<ByteArray> {
        if (box.size < 1 + NONCE_BYTES + 16 || box.size > MAX_BOX_BYTES) {
            return Outcome.Err("bad_box", "The relay delivered a damaged box.")
        }
        if (box[0].toInt() != BOX_VERSION) return Outcome.Err("bad_box_version", "That box version is not supported.")
        if (!isFingerprint(fromHex) || !isFingerprint(toHex)) {
            return Outcome.Err("bad_fingerprint", "A relay fingerprint is malformed.")
        }
        if (!isFrameId(frameId)) return Outcome.Err("bad_frame_id", "The relay frame id is malformed.")
        return runCatching {
            val nonce = box.copyOfRange(1, 1 + NONCE_BYTES)
            val ciphertext = box.copyOfRange(1 + NONCE_BYTES, box.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(recipientKey(keys, selfRole), "AES"), GCMParameterSpec(TAG_BITS, nonce))
            cipher.updateAAD(aad(fromHex, toHex, frameId))
            Outcome.Ok(cipher.doFinal(ciphertext))
        }.getOrElse { Outcome.Err("auth_failed", "That update could not be verified.") }
    }

    /** 16-hex-char fingerprint string of an 8-byte long fingerprint. */
    fun hexFingerprint(bytes: ByteArray): String = hex(bytes)

    fun hex(bytes: ByteArray): String = buildString(bytes.size * 2) {
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            append(HEX[value ushr 4]).append(HEX[value and 0x0F])
        }
    }

    fun unhex(text: String): ByteArray? {
        if (text.length % 2 != 0 || text.isEmpty()) return null
        val out = ByteArray(text.length / 2)
        for (index in out.indices) {
            val high = HEX.indexOf(text[index * 2].lowercaseChar())
            val low = HEX.indexOf(text[index * 2 + 1].lowercaseChar())
            if (high < 0 || low < 0) return null
            out[index] = ((high shl 4) or low).toByte()
        }
        return out
    }

    /** A random 32-hex frame id. */
    fun newFrameId(): String = hex(ByteArray(16).also { RANDOM.nextBytes(it) })

    private const val HEX = "0123456789abcdef"
}
