// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.pairing

/**
 * Pure model for `_pairspace._tcp.` discovery (`docs/design/G_BACKUP_DISCOVERY_RELAY.md` §2).
 *
 * `NsdManager` is Android-only, so everything that can be reasoned about is here: TXT parsing into
 * a [DiscoveredPeer], the serialised [ResolveQueue] policy (one resolve at a time, 300 ms gap, depth
 * 8, two attempts per service, per-resolve timeouts) and the [DiscoveryState] reducer. The Android
 * wrapper (`features/pairing/NsdDiscovery.kt`) only transports these decisions to the framework.
 */
object DiscoveryRecord {

    const val SERVICE_TYPE: String = "_pairspace._tcp."
    const val MAX_TXT_BYTES: Int = 200
    const val MAX_CONCURRENT_RESOLVES: Int = 1
    const val RESOLVE_GAP_MS: Long = 300L
    const val MAX_QUEUE_DEPTH: Int = 8
    const val MAX_ATTEMPTS: Int = 2
    const val RESOLVE_TIMEOUT_MS: Long = 4_000L
    const val DISCOVERY_WINDOW_MS: Long = 30_000L
    const val FINGERPRINT_PREFIX_HEX: Int = 8

    /** What a resolved (or unresolved) service row looks like to the screen. */
    data class DiscoveredPeer(
        val key: String,
        val label: String,
        val host: String? = null,
        val port: Int = 0,
        val fingerprintPrefix: String? = null,
        val protocolVersion: Int = 0,
        val pairingState: String = "open",
        val inviteCode: String? = null,
        val selectable: Boolean = false,
        val status: PeerStatus = PeerStatus.RESOLVING,
    ) {
        val isReachable: Boolean get() = selectable && host != null && port in 1..65535
    }

    enum class PeerStatus { RESOLVING, READY, UNRESOLVED, UNSUPPORTED, UNREACHABLE, KEY_CHANGED, SELF }

    /** TXT parse result: the peer, optionally blocked with a visible reason. */
    fun parseTxt(
        serviceName: String,
        attributes: Map<String, String>,
        ownFingerprintPrefix: String? = null,
    ): DiscoveredPeer {
        val version = attributes["v"]?.toIntOrNull() ?: 0
        val fingerprint = attributes["d"]?.lowercase()?.takeIf {
            it.length == FINGERPRINT_PREFIX_HEX && it.all { char -> char in '0'..'9' || char in 'a'..'f' }
        }
        val state = attributes["s"]?.takeIf { it in setOf("open", "busy", "paired") } ?: "open"
        val code = attributes["c"]?.let { PairingCode.normalize(it) }
        val label = attributes["n"]?.takeIf { it.isNotBlank() } ?: "Unknown phone"
        val key = fingerprint ?: serviceName
        val isSelf = fingerprint != null && ownFingerprintPrefix != null && fingerprint == ownFingerprintPrefix
        val status = when {
            isSelf -> PeerStatus.SELF
            version != 1 -> PeerStatus.UNSUPPORTED
            fingerprint == null -> PeerStatus.UNRESOLVED
            else -> PeerStatus.RESOLVING
        }
        return DiscoveredPeer(
            key = key,
            label = label,
            fingerprintPrefix = fingerprint,
            protocolVersion = version,
            pairingState = state,
            inviteCode = code,
            selectable = status == PeerStatus.RESOLVING,
            status = status,
        )
    }

    /** Fills in a resolved address; a non-dialable host is listed but disabled. */
    fun resolved(peer: DiscoveredPeer, host: String?, port: Int): DiscoveredPeer {
        if (host == null || port !in 1..65535) return peer.copy(status = PeerStatus.UNRESOLVED, selectable = false)
        if (!PairingCode.isDialableHost(host)) return peer.copy(status = PeerStatus.UNREACHABLE, selectable = false)
        return peer.copy(host = host, port = port, status = PeerStatus.READY, selectable = true)
    }

    /** Compares the TXT hint against a stored peer key; a mismatch needs a fresh SAS. */
    fun withKnownFingerprint(peer: DiscoveredPeer, knownFingerprintPrefix: String?): DiscoveredPeer =
        if (knownFingerprintPrefix != null && peer.fingerprintPrefix != null &&
            knownFingerprintPrefix != peer.fingerprintPrefix
        ) {
            peer.copy(status = PeerStatus.KEY_CHANGED)
        } else {
            peer
        }

    /** One queued resolve attempt. */
    data class QueuedResolve(val key: String, val serviceName: String, val enqueuedAtMs: Long, val attempts: Int = 0)

    /**
     * The serialised resolve queue. `NsdManager.resolveService` is the scarce resource: only one at
     * a time, at least 300 ms apart, at most 8 waiting, at most 2 attempts per service.
     */
    class ResolveQueue(private val now: () -> Long = System::currentTimeMillis) {
        private val queue = ArrayDeque<QueuedResolve>()
        private var inFlight: QueuedResolve? = null
        private var lastStartAtMs: Long = Long.MIN_VALUE / 2

        val pending: Int get() = queue.size + if (inFlight != null) 1 else 0

        /** Adds a service; false when the key is already known or the queue is full (9th drop). */
        fun offer(key: String, serviceName: String): Boolean {
            if (inFlight?.key == key || queue.any { it.key == key }) return false
            if (queue.size >= MAX_QUEUE_DEPTH) return false
            queue.addLast(QueuedResolve(key, serviceName, now()))
            return true
        }

        /** Removes a lost service from the queue and drops an in-flight resolve's interest. */
        fun remove(key: String) {
            queue.removeAll { it.key == key }
            if (inFlight?.key == key) inFlight = null
        }

        /** The next service to resolve, or null while the current one is still running. */
        fun next(): QueuedResolve? {
            if (inFlight != null) return null
            if (now() - lastStartAtMs < RESOLVE_GAP_MS) return null
            val next = queue.removeFirstOrNull() ?: return null
            inFlight = next.copy(attempts = next.attempts + 1)
            lastStartAtMs = now()
            return inFlight
        }

        /** Marks the in-flight resolve finished; a failed attempt under the cap is re-queued. */
        fun finish(success: Boolean) {
            val current = inFlight ?: return
            inFlight = null
            lastStartAtMs = now()
            if (!success && current.attempts < MAX_ATTEMPTS) queue.addLast(current)
        }

        /** The in-flight resolve has run past [RESOLVE_TIMEOUT_MS]; count it as a failed attempt. */
        fun timeout(): QueuedResolve? {
            val current = inFlight ?: return null
            inFlight = null
            lastStartAtMs = now()
            if (current.attempts < MAX_ATTEMPTS) queue.addLast(current)
            return current
        }

        fun clear() {
            queue.clear()
            inFlight = null
        }
    }

    /** Discovery state machine. */
    enum class DiscoveryState { IDLE, DISCOVERING, THROTTLED, WINDOW_CLOSED, STOPPED }

    sealed interface DiscoveryEvent {
        data object Start : DiscoveryEvent
        data object ServiceFound : DiscoveryEvent
        data class Failure(val alreadyActive: Boolean) : DiscoveryEvent
        data object WindowElapsed : DiscoveryEvent
        data object Stop : DiscoveryEvent
    }

    /** Total reducer: an unexpected event is a no-op, never a throw. */
    fun reduce(state: DiscoveryState, event: DiscoveryEvent): DiscoveryState = when (event) {
        DiscoveryEvent.Start -> if (state == DiscoveryState.IDLE || state == DiscoveryState.WINDOW_CLOSED) {
            DiscoveryState.DISCOVERING
        } else {
            state
        }
        DiscoveryEvent.ServiceFound -> state
        is DiscoveryEvent.Failure -> if (event.alreadyActive) DiscoveryState.THROTTLED else state
        DiscoveryEvent.WindowElapsed -> if (state == DiscoveryState.DISCOVERING) {
            DiscoveryState.WINDOW_CLOSED
        } else if (state == DiscoveryState.THROTTLED) {
            DiscoveryState.IDLE
        } else {
            state
        }
        DiscoveryEvent.Stop -> if (state == DiscoveryState.STOPPED) state else DiscoveryState.STOPPED
    }
}
