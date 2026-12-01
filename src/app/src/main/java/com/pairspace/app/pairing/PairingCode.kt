// SPDX-License-Identifier: Apache-2.0

package com.pairspace.app.pairing

import java.security.MessageDigest

/**
 * The invite a peer can be reached at, once its short code has been decoded.
 *
 * A manual eight-character code can only carry the address: see [PairingCode] for the bit
 * budget. [port] is therefore the default LAN port; a listener on a different port has to be
 * paired through the full QR payload instead.
 */
data class Invite(val host: String, val port: Int = PairingCode.DEFAULT_PORT) {
    /** `host:port`, ready to be dialled. */
    fun address(): String = "$host:$port"
}

/**
 * Eight-character manual invite code (v1).
 *
 * ### Alphabet
 * Crockford style: uppercase letters and digits with the five ambiguous characters `0`, `O`,
 * `1`, `I` and `L` removed. That leaves 31 symbols ([ALPHABET]), so eight characters carry
 * `floor(log2(31^8)) = 39` bits. Lowercase input and `-`/`_`/space separators are accepted by
 * [decode] for convenience.
 *
 * ### Bit budget
 * ```text
 * bits 38..37  format version (2 bits, v1 == 1)
 * bits 36..5   IPv4 address   (32 bits)
 * bits  4..0   checksum       (5 bits, SHA-256 of version + address)
 * ```
 * A full invite - IPv4 *and* a 16-bit port *and* the 4-byte public-key fingerprint - needs 80
 * bits, which no eight-character code can hold. v1 therefore spends the 48 bits it does not
 * have on nothing at all: the manual code identifies **where** the peer listens on
 * [DEFAULT_PORT], and the port plus fingerprint travel in the QR payload. The fingerprint is
 * additionally committed to by the short authentication string ([Sas]) that both people read
 * out loud and compare, so an attacker who swaps the address or the key is caught by the
 * human check rather than by the eight characters.
 *
 * ### Validation
 * [encode] rejects anything that is not a dialable IPv4 literal (unspecified, multicast,
 * broadcast, reserved and leading-zero octets), a port other than [DEFAULT_PORT], or a
 * malformed fingerprint. [decode] returns null for a wrong length, an unknown character, an
 * unknown version, a non-dialable address or a bad checksum; every single-character typo
 * changes the value modulo 32 (because `31 == -1 (mod 32)`) and therefore fails the checksum.
 */
object PairingCode {

    /** Number of characters in a manual invite code. */
    const val LENGTH: Int = 8

    /** Port the short code always resolves to; or `47832` in decimal. */
    const val DEFAULT_PORT: Int = 47832

    /** Crockford-style alphabet: no `0`, `O`, `1`, `I` or `L`; 31 symbols. */
    const val ALPHABET: String = "23456789ABCDEFGHJKMNPQRSTUVWXYZ"

    /** Format version carried in the top two bits. */
    const val VERSION: Int = 1

    private const val BASE: Long = 31L
    private const val MAX_VALUE: Long = 852_891_037_440L // 31^8 - 1
    private const val VERSION_SHIFT = 37
    private const val ADDRESS_SHIFT = 5
    private const val CHECKSUM_MASK = 0x1FL
    private val INVITE_DOMAIN: ByteArray = "pairspace/invite/v1".toByteArray(Charsets.UTF_8)

    /**
     * The eight-character code for [host] on [port] with the public key fingerprint
     * [fingerprint] (4 bytes).
     *
     * The code itself carries the address only (see the class documentation); [port] and
     * [fingerprint] are validated so a caller cannot mint a code from a non-default listener or
     * an empty fingerprint. Phase 3 will use the same validation when it builds the QR payload.
     *
     * @throws IllegalArgumentException when the host, port or fingerprint is not usable.
     */
    fun encode(host: String, port: Int, fingerprint: ByteArray): String {
        val address = parseIpv4(host)
        require(address != null) { "invite host must be a dotted IPv4 literal: $host" }
        require(isDialableIpv4(address)) { "invite host is not dialable: $host" }
        require(port == DEFAULT_PORT) {
            "the eight-character code cannot carry a port; only $DEFAULT_PORT is supported"
        }
        require(fingerprint.size == PairingCrypto.FINGERPRINT_BYTES) {
            "a public key fingerprint is ${PairingCrypto.FINGERPRINT_BYTES} bytes"
        }
        require(!PairingCrypto.isAllZero(fingerprint)) { "fingerprint must not be all zero" }
        val checksum = checksumOf(address)
        val value = (VERSION.toLong() shl VERSION_SHIFT) or
            (address shl ADDRESS_SHIFT) or
            checksum.toLong()
        return toBase31(value)
    }

    /**
     * Decodes a manual code, or returns null for anything that is not a valid v1 code
     * (wrong length, unknown character, unknown version, non-dialable address, bad checksum).
     */
    fun decode(code: String?): Invite? {
        val normalized = normalize(code) ?: return null
        val value = fromBase31(normalized) ?: return null
        val version = ((value shr VERSION_SHIFT) and 0x3L).toInt()
        if (version != VERSION) return null
        val address = (value shr ADDRESS_SHIFT) and 0xFFFF_FFFFL
        if (!isDialableIpv4(address)) return null
        val expected = checksumOf(address)
        if ((value and CHECKSUM_MASK) != expected.toLong()) return null
        return Invite(formatIpv4(address))
    }

    /** Uppercases, strips separators, and returns the code only when it is exactly [LENGTH] characters. */
    fun normalize(code: String?): String? {
        if (code == null) return null
        val out = StringBuilder(LENGTH)
        for (ch in code) {
            if (ch == ' ' || ch == '-' || ch == '_' || ch == '\t') continue
            val upper = ch.uppercaseChar()
            if (ALPHABET.indexOf(upper) < 0) return null
            out.append(upper)
            if (out.length > LENGTH) return null
        }
        return if (out.length == LENGTH) out.toString() else null
    }

    /** True when [host] is a dotted IPv4 literal that can be dialled on a LAN. */
    fun isDialableHost(host: String?): Boolean {
        val address = parseIpv4(host) ?: return false
        return isDialableIpv4(address)
    }

    /** Parses `a.b.c.d` into an unsigned 32-bit value, or null for anything else. */
    fun parseIpv4(host: String?): Long? {
        if (host == null) return null
        val parts = host.split('.')
        if (parts.size != 4) return null
        var value = 0L
        for (part in parts) {
            if (part.isEmpty() || part.length > 3) return null
            if (part.length > 1 && part[0] == '0') return null
            var octet = 0
            for (ch in part) {
                if (ch !in '0'..'9') return null
                octet = octet * 10 + (ch - '0')
            }
            if (octet > 255) return null
            value = (value shl 8) or octet.toLong()
        }
        return value
    }

    /** Formats an unsigned 32-bit address as `a.b.c.d`. */
    fun formatIpv4(address: Long): String {
        val a = (address ushr 24) and 0xFF
        val b = (address ushr 16) and 0xFF
        val c = (address ushr 8) and 0xFF
        val d = address and 0xFF
        return "$a.$b.$c.$d"
    }

    /** True when the host part of an address can actually be connected to on a LAN. */
    private fun isDialableIpv4(address: Long): Boolean {
        if (address <= 0L) return false
        if (address == 0xFFFF_FFFFL) return false
        val first = ((address ushr 24) and 0xFF).toInt()
        if (first == 0) return false
        if (first in 224..239) return false // multicast
        if (first in 240..255) return false // reserved for future use / broadcast
        return true
    }

    /** Five-bit checksum over the version byte and the address. */
    private fun checksumOf(address: Long): Int {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(INVITE_DOMAIN)
        digest.update(VERSION.toByte())
        digest.update((address ushr 24).toByte())
        digest.update((address ushr 16).toByte())
        digest.update((address ushr 8).toByte())
        digest.update(address.toByte())
        return (digest.digest()[0].toInt() and 0xFF) ushr 3
    }

    private fun toBase31(value: Long): String {
        require(value in 0..MAX_VALUE) { "invite value out of range: $value" }
        var rest = value
        val digits = CharArray(LENGTH)
        for (index in LENGTH - 1 downTo 0) {
            digits[index] = ALPHABET[(rest % BASE).toInt()]
            rest /= BASE
        }
        require(rest == 0L) { "invite value out of range: $value" }
        return String(digits)
    }

    private fun fromBase31(code: String): Long? {
        var value = 0L
        for (ch in code) {
            val digit = ALPHABET.indexOf(ch)
            if (digit < 0) return null
            value = value * BASE + digit
            if (value > MAX_VALUE) return null
        }
        return value
    }
}

/**
 * Short authentication string (SAS) of pairing protocol v1.
 *
 * Both devices derive a six-digit decimal number from the pairing transcript - in practice
 * `HMAC(k_ab, transcript)` - and the two people read the number out loud. A man-in-the-middle
 * would have to make both devices show the same six digits, which it cannot do after the fact,
 * so the human comparison closes the active-MITM gap left by an unauthenticated ECDH.
 */
object Sas {

    /** Number of decimal digits shown on the screen. */
    const val LENGTH: Int = 6

    private const val MODULUS: Long = 1_000_000L
    private const val SAMPLE_BYTES: Int = 8

    /**
     * Six zero-padded decimal digits (UTF-16 `'0'..'9'`) from [transcriptHash].
     *
     * [transcriptHash] is expected to be `HMAC(confirmKey, transcript)`; the first eight bytes
     * are read big-endian and reduced modulo 1,000,000 (HOTP-style truncation, so a leading
     * zero is possible and must be rendered).
     *
     * @throws IllegalArgumentException when fewer than eight bytes are supplied.
     */
    fun derive(transcriptHash: ByteArray): String {
        require(transcriptHash.size >= SAMPLE_BYTES) {
            "transcript hash must be at least $SAMPLE_BYTES bytes"
        }
        var value = 0L
        for (index in 0 until SAMPLE_BYTES) {
            value = (value shl 8) or (transcriptHash[index].toLong() and 0xFF)
        }
        return sixDigits(java.lang.Long.remainderUnsigned(value, MODULUS))
    }

    /** Renders [value] as exactly six digits, keeping leading zeros (`7` becomes `000007`). */
    fun sixDigits(value: Long): String {
        val normalized = Math.floorMod(value, MODULUS)
        return normalized.toString().padStart(LENGTH, '0')
    }

    /**
     * Constant-time comparison of two six-digit strings.
     *
     * Null, short and non-six-digit input simply does not match; a real comparison visits every
     * position without an early return so the timing does not reveal how many digits differ.
     */
    fun matches(a: String?, b: String?): Boolean {
        if (a == null || b == null) return false
        if (a.length != LENGTH || b.length != LENGTH) return false
        var diff = 0
        for (index in 0 until LENGTH) diff = diff or (a[index].code xor b[index].code)
        return diff == 0
    }
}
