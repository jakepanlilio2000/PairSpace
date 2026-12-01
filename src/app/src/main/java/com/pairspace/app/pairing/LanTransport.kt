// SPDX-License-Identifier: Apache-2.0

package com.pairspace.app.pairing

import com.pairspace.app.core.Outcome
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.PrivateKey
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Which side of a pair a device is. A is the inviter, B the joiner; the role is persisted. */
enum class PairRole(val wire: Int, val label: String) {
    A(1, "A"),
    B(2, "B"),
    ;

    fun peer(): PairRole = if (this == A) B else A

    companion object {
        fun fromWire(value: Int): PairRole? = entries.firstOrNull { it.wire == value }
    }
}

/** Handshake mode of one link: first pairing, or a silent re-key between known devices. */
enum class LanMode(val wire: Int) {
    PAIR(1),
    RESUME(2),
    ;

    companion object {
        fun fromWire(value: Int): LanMode? = entries.firstOrNull { it.wire == value }
    }
}

/** Timeouts of one link attempt. Tests inject short values instead of sleeping 30 s. */
data class LanTimeouts(
    val connectMs: Int = 5_000,
    val handshakeMs: Int = 10_000,
    val idleMs: Int = 30_000,
    val pingIntervalMs: Int = 10_000,
)

/** Everything one link attempt needs. One instance = one peer, one handshake. */
data class LanConfig(
    val role: PairRole,
    val deviceId: String,
    val listenPort: Int = PairingCode.DEFAULT_PORT,
    val peerHost: String? = null,
    val peerPort: Int = PairingCode.DEFAULT_PORT,
    val bindAddress: String? = null,
    val mode: LanMode = LanMode.PAIR,
    val timeouts: LanTimeouts = LanTimeouts(),
)

/** A frame produced by the sync layer or the safety-code step. */
sealed interface LanFrame {

    /** Keep-alive; consumed by the transport and never delivered to [LanTransport.onFrame]. */
    object Ping : LanFrame

    /** "They match" - only valid while both phones compare the six digits. */
    object SasConfirm : LanFrame

    /** "They don't match" with a short reason; closes the link. */
    data class SasReject(val reason: String) : LanFrame

    /** Opaque payload (a sync envelope in UTF-8), delivered byte-identically. */
    data class Data(val bytes: ByteArray) : LanFrame
}

/**
 * Typed failure of one link.
 *
 * [code] is the stable contract used by the screens (`PairingCopy.forCode`) and by the tests;
 * [terminal] is false for the single non-fatal warning a handshake can raise (`key_changed`).
 * A terminal error closes the link and is delivered exactly once.
 */
data class LanError(val code: String, val message: String, val terminal: Boolean = true) {

    override fun toString(): String = "$code: $message"

    companion object {
        // Setup
        const val CONFIG_INVALID = "config_invalid"
        const val NO_NETWORK = "no_network"
        const val BIND_FAILED = "bind_failed"
        const val PEER_UNKNOWN = "peer_unknown"
        const val KEYSTORE_UNAVAILABLE = "keystore_unavailable"

        // Connect
        const val CONNECT_FAILED = "connect_failed"
        const val CONNECT_TIMEOUT = "connect_timeout"
        const val PEER_CLOSED = "peer_closed"

        // Handshake
        const val HANDSHAKE_TIMEOUT = "handshake_timeout"
        const val HELLO_INVALID = "hello_invalid"
        const val VERSION_UNSUPPORTED = "version_unsupported"
        const val ROLE_CONFLICT = "role_conflict"
        const val PEER_KEY_INVALID = "peer_key_invalid"
        const val KEY_CHANGED = "key_changed"
        const val MAC_FAILED = "mac_failed"

        // Safety code
        const val SAS_REJECTED = "sas_rejected"
        const val SAS_TIMEOUT = "sas_timeout"

        // Frames
        const val FRAME_INVALID = "frame_invalid"
        const val FRAME_TOO_LARGE = "frame_too_large"
        const val DIRECTION_MISMATCH = "direction_mismatch"
        const val AUTH_FAILED = "auth_failed"
        const val REPLAY = "replay"
        const val SEQ_EXHAUSTED = "seq_exhausted"
        const val IDLE_TIMEOUT = "idle_timeout"

        // Local (returned by send / confirmSas, not terminating)
        const val QUEUE_FULL = "queue_full"
        const val NOT_ESTABLISHED = "not_established"
        const val PAYLOAD_TOO_LARGE = "payload_too_large"
        const val IO_ERROR = "io_error"
        const val CLOSED = "closed"
    }
}

/** The transport's view of the other phone after a successful handshake. */
data class PeerHandshake(
    val deviceId: String,
    val publicKey: ByteArray,
    val role: PairRole,
    val verified: Boolean,
)

/**
 * The 96 bytes of root key material one pairing persists.
 *
 * `a2b || b2a || confirm`: the two AES-256-GCM transport keys plus the confirmation key used for
 * the safety code and the resume proof. It is stored wrapped by the data layer and never leaves
 * the device.
 */
data class LanSessionKeys(val a2b: ByteArray, val b2a: ByteArray, val confirm: ByteArray) {

    init {
        require(a2b.size == PairingCrypto.KEY_BYTES) { "a2b must be a 32-byte key" }
        require(b2a.size == PairingCrypto.KEY_BYTES) { "b2a must be a 32-byte key" }
        require(confirm.size == PairingCrypto.KEY_BYTES) { "confirm must be a 32-byte key" }
    }

    /** The key this endpoint seals outgoing frames with. */
    fun sendKey(role: PairRole): ByteArray = if (role == PairRole.A) a2b else b2a

    /** The key this endpoint opens incoming frames with. */
    fun recvKey(role: PairRole): ByteArray = if (role == PairRole.A) b2a else a2b

    /** The persisted 96-byte form. */
    fun okm(): ByteArray = a2b + b2a + confirm

    /** A deep copy, so a caller cannot mutate key material held by the link. */
    fun copy(): LanSessionKeys = LanSessionKeys(a2b.copyOf(), b2a.copyOf(), confirm.copyOf())

    companion object {
        /** Size of the persisted root material. */
        const val BYTES: Int = PairingCrypto.KEY_BYTES * 3

        /** Reads the persisted form back; null for anything that is not exactly 96 bytes. */
        fun fromOkm(okm: ByteArray?): LanSessionKeys? {
            if (okm == null || okm.size != BYTES) return null
            return LanSessionKeys(
                okm.copyOfRange(0, PairingCrypto.KEY_BYTES),
                okm.copyOfRange(PairingCrypto.KEY_BYTES, PairingCrypto.KEY_BYTES * 2),
                okm.copyOfRange(PairingCrypto.KEY_BYTES * 2, BYTES),
            )
        }
    }
}

/**
 * HKDF-SHA256 key schedule of the link.
 *
 * PAIR: `root = deriveSession(Z, nonceA||nonceB, "pairspace/pair/v1")`, and both endpoints use the
 * root material directly. RESUME: `session = deriveSession(root.okm(), nonceA||nonceB,
 * "pairspace/pair/v1|resume")`, so a lost frame from an earlier connection cannot be replayed into
 * a later one even though the long-term root is the same.
 *
 * The 96-byte derivation is a superset of the phase-1 64-byte one: for the same `(Z, salt)` the
 * first two blocks equal `PairingCrypto.deriveKeys(...).sendKey` / `.recvKey`.
 */
object LanKeySchedule {

    /** HKDF `info` of the resume re-key. */
    const val RESUME_INFO: String = "pairspace/pair/v1|resume"

    private val PAIR_INFO: ByteArray = PairingCrypto.DEFAULT_INFO.toByteArray(Charsets.UTF_8)
    private val RESUME_INFO_BYTES: ByteArray = RESUME_INFO.toByteArray(Charsets.UTF_8)

    /** 96 bytes of root material from the ECDH secret. */
    fun deriveSession(
        ikm: ByteArray,
        salt: ByteArray,
        info: ByteArray = PAIR_INFO,
    ): LanSessionKeys {
        require(ikm.isNotEmpty()) { "the ECDH secret must not be empty" }
        require(!PairingCrypto.isAllZero(ikm)) { "the ECDH secret must not be all zero" }
        val okm = PairingCrypto.hkdfSha256(ikm, salt, info, LanSessionKeys.BYTES)
        return LanSessionKeys(
            okm.copyOfRange(0, PairingCrypto.KEY_BYTES),
            okm.copyOfRange(PairingCrypto.KEY_BYTES, PairingCrypto.KEY_BYTES * 2),
            okm.copyOfRange(PairingCrypto.KEY_BYTES * 2, LanSessionKeys.BYTES),
        )
    }

    /** Fresh per-connection session keys from the persisted root material. */
    fun deriveResumeSession(root: LanSessionKeys, salt: ByteArray): LanSessionKeys =
        deriveSession(root.okm(), salt, RESUME_INFO_BYTES)
}

/** One decoded handshake record. */
data class LanHello(
    val mode: LanMode,
    val role: PairRole,
    val deviceId: String,
    val nonce: ByteArray,
    val publicKey: ByteArray?,
    val mac: ByteArray?,
)

/**
 * Strict, self-delimiting handshake records (`PAIRSPACE/1`) and the canonical transcripts.
 *
 * Handshake bytes travel before any key exists, so they use this record instead of
 * [FrameCodec]: `u16 BE recordLength` followed by exactly that many bytes. Every field is
 * length-prefixed and [decode] fails closed - wrong magic, a length that does not match the
 * bytes that follow, trailing bytes, an unknown mode/role, a device id outside 1..64 printable
 * ASCII characters, a nonce that is not 32 bytes, a public key that is not 91 bytes (X.509
 * SubjectPublicKeyInfo) or an absent/oversized MAC all return null.
 *
 * The PAIR transcript is `canon("PAIRSPACE/1", "pair", deviceIdA, pubA, nonceA, deviceIdB, pubB,
 * nonceB)` with the A fields always first, so both phones derive the same safety code.
 *
 * RESUME does not reuse that transcript for the hello proof: the hello is a single one-shot
 * record and each endpoint writes it before it has seen the peer's nonce, so the proof covers
 * the sender's own claim `canon("PAIRSPACE/1", "resume", deviceId, role, nonce)`. Both nonces are
 * still bound together by the session keys [LanKeySchedule.deriveResumeSession] derives from
 * them, which is what every frame is authenticated with; only the holder of the root can produce
 * either. Nothing is weakened: an endpoint without the root cannot derive the session keys and
 * cannot send an authenticated frame.
 */
object LanHandshake {

    /** Protocol magic and version of the handshake record. */
    const val MAGIC: String = "PAIRSPACE/1"

    /** Largest accepted handshake record, length prefix included. */
    const val MAX_RECORD_BYTES: Int = 512

    /** Size of the handshake nonce. */
    const val NONCE_BYTES: Int = 32

    /** Size of the resume proof. */
    const val MAC_BYTES: Int = 32

    /** Largest accepted device id. */
    const val MAX_DEVICE_ID_BYTES: Int = 64

    private val MAGIC_BYTES: ByteArray = MAGIC.toByteArray(Charsets.US_ASCII)
    private val PAIR_TAG: ByteArray = "pair".toByteArray(Charsets.US_ASCII)
    private val RESUME_TAG: ByteArray = "resume".toByteArray(Charsets.US_ASCII)

    /** Serialises [hello] into its length-prefixed record form. */
    fun encode(hello: LanHello): ByteArray {
        val deviceIdBytes = hello.deviceId.toByteArray(Charsets.US_ASCII)
        require(deviceIdBytes.size in 1..MAX_DEVICE_ID_BYTES) {
            "a device id is 1..$MAX_DEVICE_ID_BYTES ASCII bytes"
        }
        require(deviceIdBytes.all { it in 0x20..0x7E }) { "a device id is printable ASCII" }
        require(hello.nonce.size == NONCE_BYTES) { "a handshake nonce is $NONCE_BYTES bytes" }
        val tail: ByteArray = when (hello.mode) {
            LanMode.PAIR -> {
                val key = hello.publicKey
                require(key != null && key.size == PairingCrypto.PUBLIC_KEY_X509_BYTES) {
                    "a PAIR hello carries the 91-byte X.509 public key"
                }
                key
            }
            LanMode.RESUME -> {
                val mac = hello.mac
                require(mac != null && mac.size == MAC_BYTES) {
                    "a RESUME hello carries a $MAC_BYTES-byte proof"
                }
                mac
            }
        }
        val bodySize = MAGIC_BYTES.size + 1 + 1 + 1 + deviceIdBytes.size + 1 + NONCE_BYTES + tail.size
        require(bodySize <= MAX_RECORD_BYTES) {
            "the handshake record is at most $MAX_RECORD_BYTES bytes"
        }
        val body = ByteArray(bodySize)
        var at = 0
        MAGIC_BYTES.copyInto(body, at)
        at += MAGIC_BYTES.size
        body[at++] = hello.mode.wire.toByte()
        body[at++] = hello.role.wire.toByte()
        body[at++] = deviceIdBytes.size.toByte()
        deviceIdBytes.copyInto(body, at)
        at += deviceIdBytes.size
        body[at++] = NONCE_BYTES.toByte()
        hello.nonce.copyInto(body, at)
        at += NONCE_BYTES
        tail.copyInto(body, at)
        val record = ByteArray(2 + body.size)
        record[0] = ((body.size ushr 8) and 0xFF).toByte()
        record[1] = (body.size and 0xFF).toByte()
        body.copyInto(record, 2)
        return record
    }

    /** True when [record] starts with the protocol magic (used to tell a version clash apart). */
    fun hasValidMagic(record: ByteArray?): Boolean {
        if (record == null || record.size < 2 + MAGIC_BYTES.size) return false
        for (index in MAGIC_BYTES.indices) {
            if (record[2 + index] != MAGIC_BYTES[index]) return false
        }
        return true
    }

    /** Parses one handshake record, or null when anything about it is not exactly right. */
    fun decode(record: ByteArray?): LanHello? {
        if (record == null || record.size < 2 + MAGIC_BYTES.size + 3) return null
        val declared = ((record[0].toInt() and 0xFF) shl 8) or (record[1].toInt() and 0xFF)
        if (declared != record.size - 2) return null
        if (declared !in 1..MAX_RECORD_BYTES) return null
        val body = record.copyOfRange(2, record.size)
        var at = 0
        for (index in MAGIC_BYTES.indices) {
            if (body[at + index] != MAGIC_BYTES[index]) return null
        }
        at += MAGIC_BYTES.size
        if (body.size - at < 3) return null
        val mode = LanMode.fromWire(body[at++].toInt() and 0xFF) ?: return null
        val role = PairRole.fromWire(body[at++].toInt() and 0xFF) ?: return null
        val idLength = body[at++].toInt() and 0xFF
        if (idLength !in 1..MAX_DEVICE_ID_BYTES) return null
        if (body.size - at < idLength) return null
        val idBytes = body.copyOfRange(at, at + idLength)
        at += idLength
        if (!idBytes.all { it in 0x20..0x7E }) return null
        val deviceId = String(idBytes, Charsets.US_ASCII)
        if (body.size - at < 1) return null
        val nonceLength = body[at++].toInt() and 0xFF
        if (nonceLength != NONCE_BYTES) return null
        if (body.size - at < NONCE_BYTES) return null
        val nonce = body.copyOfRange(at, at + NONCE_BYTES)
        at += NONCE_BYTES
        val tailLength = body.size - at
        return when (mode) {
            LanMode.PAIR -> {
                if (tailLength != PairingCrypto.PUBLIC_KEY_X509_BYTES) return null
                LanHello(mode, role, deviceId, nonce, body.copyOfRange(at, body.size), null)
            }
            LanMode.RESUME -> {
                if (tailLength != MAC_BYTES) return null
                LanHello(mode, role, deviceId, nonce, null, body.copyOfRange(at, body.size))
            }
        }
    }

    /**
     * Length-prefixed concatenation: every field becomes `u32 BE length || bytes`, so two
     * different field sequences can never produce the same transcript.
     */
    fun canon(vararg fields: ByteArray): ByteArray {
        var size = 0
        for (field in fields) size += 4 + field.size
        val out = ByteArray(size)
        var at = 0
        for (field in fields) {
            val length = field.size
            out[at] = ((length ushr 24) and 0xFF).toByte()
            out[at + 1] = ((length ushr 16) and 0xFF).toByte()
            out[at + 2] = ((length ushr 8) and 0xFF).toByte()
            out[at + 3] = (length and 0xFF).toByte()
            at += 4
            field.copyInto(out, at)
            at += length
        }
        return out
    }

    /** Canonical PAIR transcript; the A fields always come first on both phones. */
    fun pairTranscript(
        deviceIdA: String,
        publicKeyA: ByteArray,
        nonceA: ByteArray,
        deviceIdB: String,
        publicKeyB: ByteArray,
        nonceB: ByteArray,
    ): ByteArray = canon(
        MAGIC_BYTES,
        PAIR_TAG,
        deviceIdA.toByteArray(Charsets.US_ASCII),
        publicKeyA,
        nonceA,
        deviceIdB.toByteArray(Charsets.US_ASCII),
        publicKeyB,
        nonceB,
    )

    /** One endpoint's own claim in a RESUME hello, covered by the resume proof. */
    fun resumeProofInput(deviceId: String, role: PairRole, nonce: ByteArray): ByteArray = canon(
        MAGIC_BYTES,
        RESUME_TAG,
        deviceId.toByteArray(Charsets.US_ASCII),
        role.label.toByteArray(Charsets.US_ASCII),
        nonce,
    )
}

/** The stored pairing of one peer, as the transport needs it. */
data class StoredPeer(
    val deviceId: String,
    val publicKey: ByteArray,
    val selfRole: PairRole,
    val keys: LanSessionKeys,
)

/**
 * Peer lookup and storage seam of the transport (implemented by the Keystore-backed vault).
 *
 * [pairedPeer] answers before a handshake, when a RESUME hello still has to be built and the
 * peer's device id is not known yet; v1 pairs exactly one phone, so "the paired peer" is
 * unambiguous. [lookup] answers once the hello named a device id. [store] is called only after
 * both humans confirmed the safety code, with this endpoint's persisted role and the 96 bytes of
 * root material; an implementation that cannot wrap them must fail rather than store plaintext.
 */
interface LanKeySource {

    /** The one paired phone, or null when this install has none. */
    fun pairedPeer(): StoredPeer?

    /** The pairing with [deviceId], or null. */
    fun lookup(deviceId: String): StoredPeer?

    /** Persists the pairing after both confirmations (PAIR only). */
    fun store(peer: PeerHandshake, selfRole: PairRole, keys: LanSessionKeys): Outcome<Unit>
}

/** Socket creation seam, so the JVM tests can supply a scripted socket without real timing. */
interface LanSocketFactory {

    /** An unbound server socket; the transport binds it. */
    fun newServerSocket(): ServerSocket

    /** An unconnected client socket; the transport connects it. */
    fun newSocket(): Socket
}

/** The real sockets used on a device. */
object RealLanSocketFactory : LanSocketFactory {
    override fun newServerSocket(): ServerSocket = ServerSocket()
    override fun newSocket(): Socket = Socket()
}

/** Sentinel that stops the dispatch thread; unreachable from outside this file. */
private object PoisonFrame : LanFrame

/**
 * End-to-end encrypted TCP link between two phones on the same LAN (v1).
 *
 * One instance is one link attempt with exactly one peer. It owns the socket, the handshake, the
 * per-direction sequence numbers, the replay windows, one reader thread, one send executor, one
 * dispatch thread and one watchdog. It is Android-free (`java.*` only) so the whole transport,
 * including a real two-endpoint loopback handshake, runs in the JVM suite; the Android layer only
 * supplies addresses, executors and callbacks.
 *
 * ### Protocol
 * 1. The listener accepts one connection; the dialer connects. Both immediately write a
 *    [LanHandshake] record and then read the peer's.
 * 2. PAIR: `Z = ECDH(ephemeral, peer)`, `root = HKDF(Z, nonceA||nonceB, "pairspace/pair/v1")`,
 *    the safety code is `Sas.derive(HMAC(root.confirm, pairTranscript))`. Both phones compare it.
 *    `SasConfirm` / `SasReject` are ordinary authenticated frames.
 * 3. RESUME: the persisted root proves possession with `HMAC(root.confirm, ownClaim)`; the
 *    session keys are freshly derived from the stored root and the two nonces, so the link can be
 *    used without a human step while every frame still authenticates.
 * 4. Established frames are [FrameCodec] frames with a deterministic nonce
 *    `00000000 || u64 BE(seq)`. The replay window only advances after the GCM tag verifies, so a
 *    forged frame cannot burn a legitimate sequence number.
 *
 * ### Limits
 * At most [MAX_PIPELINED_FRAMES] outbound frames are ever queued (further [send] calls fail with
 * `queue_full`), the inbound dispatch queue is equally deep and blocks the reader instead of
 * dropping data, handshake records are capped at 512 bytes and frames at 64 KiB before anything
 * is allocated. Handshake, idle and connect timeouts come from [LanTimeouts]; the watchdog ticks
 * at `max(50 ms, min(1 s, handshakeMs / 4))` so tests never sleep for 30 s.
 *
 * ### Callbacks
 * [Events] callbacks are delivered in order on [callbackExecutor] (Android passes the main
 * executor) and exactly one terminal event is emitted - either `onError` or `onClosed` - after
 * which no further callback is delivered. [close] is idempotent and safe from any thread,
 * including from a callback.
 */
class LanTransport(
    private val config: LanConfig,
    private val keys: LanKeySource,
    private val events: Events,
    private val callbackExecutor: Executor,
    private val socketFactory: LanSocketFactory = RealLanSocketFactory,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {

    /** Link lifecycle of one attempt. */
    enum class State {
        IDLE,
        LISTENING,
        CONNECTING,
        HANDSHAKE,
        AWAITING_SAS,
        ESTABLISHED,
        CLOSING,
        CLOSED,
        FAILED,
    }

    /** Transport counters; [sent] and [received] count authenticated frames. */
    data class Stats(
        val sent: Long = 0L,
        val received: Long = 0L,
        val lastFrameAtMs: Long = 0L,
    )

    /** Ordered callbacks of one link attempt. Every method has a no-op default. */
    interface Events {
        fun onState(state: State) {}
        fun onSas(digits: String) {}
        fun onEstablished(peer: PeerHandshake) {}
        fun onError(error: LanError) {}
        fun onClosed() {}
    }

    /** Exposed so a screen can name the states it renders without owning the enum. */
    val state: State get() = stateInternal

    /** Counters snapshot. */
    val stats: Stats
        get() = Stats(sentFrames.get(), receivedFrames.get(), lastAuthenticatedAtMs.get())

    /** The peer of an established link, or null before that. */
    val peer: PeerHandshake? get() = peerHandshake

    private val started = AtomicBoolean(false)
    private val closing = AtomicBoolean(false)
    private val terminalEmitted = AtomicBoolean(false)
    private val sasEmitted = AtomicBoolean(false)
    private val promoted = AtomicBoolean(false)

    @Volatile
    private var stateInternal: State = State.IDLE

    @Volatile
    private var socket: Socket? = null

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var socketInput: InputStream? = null

    @Volatile
    private var socketOutput: OutputStream? = null

    @Volatile
    private var session: LanSessionKeys? = null

    @Volatile
    private var peerHandshake: PeerHandshake? = null

    @Volatile
    private var frameCallback: ((ByteArray) -> Unit)? = null

    @Volatile
    private var ephemeralPrivate: PrivateKey? = null

    @Volatile
    private var ephemeralPublicBytes: ByteArray? = null

    @Volatile
    private var nonceSelf: ByteArray = ByteArray(0)

    @Volatile
    private var peerDeviceId: String = ""

    @Volatile
    private var peerPublicKeyBytes: ByteArray = ByteArray(0)

    @Volatile
    private var peerRole: PairRole? = null

    private val sendSeq = AtomicInteger(0)
    private val outbound = ArrayBlockingQueue<LanFrame>(MAX_PIPELINED_FRAMES)
    private val inbound = ArrayBlockingQueue<ByteArray>(MAX_PIPELINED_FRAMES)
    private val recvWindow = ReplayWindow()
    private val writeLock = Any()
    private val localConfirmed = AtomicBoolean(false)
    private val peerConfirmed = AtomicBoolean(false)
    private val sentFrames = AtomicLong(0L)
    private val receivedFrames = AtomicLong(0L)
    private val lastAuthenticatedAtMs = AtomicLong(0L)
    private val lastSentAtMs = AtomicLong(0L)
    private val phaseStartedAtMs = AtomicLong(0L)

    private val sendExecutor: ExecutorService =
        Executors.newSingleThreadExecutor(daemonThreads("lan-send"))
    private val watchdog: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor(daemonThreads("lan-watchdog"))

    /** Off-UI persistence worker: the send thread is busy draining frames, so it cannot host it. */
    private val workExecutor: ExecutorService =
        Executors.newSingleThreadExecutor(daemonThreads("lan-work"))

    @Volatile
    private var readerThread: Thread? = null

    @Volatile
    private var dispatchThread: Thread? = null

    /** Lazily attached frame sink; may be registered before or after [start]. */
    fun onFrame(callback: (ByteArray) -> Unit) {
        frameCallback = callback
    }

    /**
     * Starts the link attempt and returns the local port (listener) or the peer port (dialer).
     *
     * A listener binds [LanConfig.bindAddress] (null binds every interface, which is what the
     * loopback tests use) with a backlog of one; the first accepted connection takes the link and
     * the listening socket is closed immediately so a second peer can never attach.
     */
    fun start(port: Int = config.listenPort): Outcome<Int> {
        if (!started.compareAndSet(false, true)) {
            return Outcome.Err(LanError.CONFIG_INVALID, "this transport was already started")
        }
        val invalid = validate(port)
        if (invalid != null) {
            terminate(invalid)
            return Outcome.Err(invalid.code, invalid.message)
        }
        return try {
            startMachinery()
            val peerHost = config.peerHost
            if (peerHost == null) {
                bindListener(port)
            } else {
                stateInternal = State.CONNECTING
                phaseStartedAtMs.set(nowMs())
                emitState()
                startReader(dialer = true)
                Outcome.Ok(config.peerPort)
            }
        } catch (e: IOException) {
            val error = LanError(LanError.BIND_FAILED, "Could not open the pairing port: ${e.message}")
            terminate(error)
            Outcome.Err(error.code, error.message)
        }
    }

    /**
     * Queues one frame. Never blocks and never throws.
     *
     * Returns `not_established` before the link is established, `payload_too_large` above
     * [MAX_DATA_BYTES], and `queue_full` once [MAX_PIPELINED_FRAMES] frames are already waiting.
     */
    fun send(frame: LanFrame): Outcome<Unit> {
        if (closing.get() || stateInternal == State.FAILED || stateInternal == State.CLOSED) {
            return Outcome.Err(LanError.CLOSED, "the link is closed")
        }
        if (stateInternal != State.ESTABLISHED) {
            return Outcome.Err(LanError.NOT_ESTABLISHED, "the link is not established yet")
        }
        return when (frame) {
            is LanFrame.Data -> {
                if (frame.bytes.size > MAX_DATA_BYTES) {
                    Outcome.Err(
                        LanError.PAYLOAD_TOO_LARGE,
                        "a data frame carries at most $MAX_DATA_BYTES bytes",
                    )
                } else {
                    enqueue(frame)
                }
            }
            is LanFrame.SasConfirm, is LanFrame.SasReject ->
                Outcome.Err(
                    LanError.CONFIG_INVALID,
                    "safety-code frames go through confirmSas()/rejectSas()",
                )
            is LanFrame.Ping -> enqueue(frame)
            else -> Outcome.Err(LanError.CONFIG_INVALID, "this frame cannot be sent")
        }
    }

    /**
     * "They match": sends the authenticated confirmation for the six displayed digits.
     *
     * Only valid while [State.AWAITING_SAS]; idempotent. The link becomes established only when
     * the peer's confirmation has also arrived.
     */
    fun confirmSas(): Outcome<Unit> {
        if (stateInternal != State.AWAITING_SAS) {
            return Outcome.Err(
                LanError.NOT_ESTABLISHED,
                "the safety code can only be confirmed while both phones compare it",
            )
        }
        if (!localConfirmed.compareAndSet(false, true)) return Outcome.Ok(Unit)
        val queued = enqueue(LanFrame.SasConfirm)
        if (queued is Outcome.Err) {
            localConfirmed.set(false)
            return queued
        }
        promoteWhenReady()
        return Outcome.Ok(Unit)
    }

    /**
     * "They don't match": sends a best-effort rejection and closes the link.
     *
     * Nothing is persisted, the ephemeral key is dropped and the terminal error is `sas_rejected`.
     */
    fun rejectSas(reason: String) {
        if (stateInternal == State.FAILED || stateInternal == State.CLOSED) return
        val trimmed = reason.trim().take(MAX_REJECT_BYTES)
        runCatching { writeFrameNow(LanFrame.SasReject(trimmed)) }
        terminate(
            LanError(
                LanError.SAS_REJECTED,
                if (trimmed.isBlank()) "The safety codes did not match" else trimmed,
            ),
        )
    }

    /** Idempotent close; emits `onClosed` (or the pending terminal error) exactly once. */
    fun close() {
        terminate(null)
    }

    // ---------------------------------------------------------------- start-up helpers

    private fun validate(port: Int): LanError? {
        if (config.deviceId.isBlank() || config.deviceId.length > LanHandshake.MAX_DEVICE_ID_BYTES) {
            return LanError(LanError.CONFIG_INVALID, "a device id is required")
        }
        if (config.deviceId.toByteArray(Charsets.US_ASCII).any { it !in 0x20..0x7E }) {
            return LanError(LanError.CONFIG_INVALID, "a device id is printable ASCII")
        }
        if (port !in 0..65535) {
            return LanError(LanError.CONFIG_INVALID, "the port must be 0..65535")
        }
        if (config.peerPort !in 1..65535) {
            return LanError(LanError.CONFIG_INVALID, "the peer port must be 1..65535")
        }
        val peerHost = config.peerHost
        if (peerHost != null && !PairingCode.isDialableHost(peerHost)) {
            return LanError(LanError.CONFIG_INVALID, "the peer host is not a dialable IPv4 address")
        }
        if (config.bindAddress != null && PairingCode.parseIpv4(config.bindAddress) == null) {
            return LanError(LanError.CONFIG_INVALID, "the bind address is not an IPv4 literal")
        }
        if (config.mode == LanMode.RESUME && keys.pairedPeer() == null) {
            return LanError(LanError.PEER_UNKNOWN, "this phone has no paired device to resume with")
        }
        if (config.timeouts.handshakeMs <= 0 || config.timeouts.idleMs <= 0) {
            return LanError(LanError.CONFIG_INVALID, "the timeouts must be positive")
        }
        return null
    }

    private fun startMachinery() {
        val tick = tickMs()
        sendExecutor.execute { sendLoop() }
        watchdog.scheduleWithFixedDelay(
            { runCatching { watchdogTick() } },
            tick.toLong(),
            tick.toLong(),
            TimeUnit.MILLISECONDS,
        )
        val dispatcher = Thread(
            {
                dispatchThread = Thread.currentThread()
                dispatchLoop()
            },
            "lan-dispatch",
        ).apply { isDaemon = true }
        dispatchThread = dispatcher
        dispatcher.start()
    }

    private fun bindListener(port: Int): Outcome<Int> {
        val server = socketFactory.newServerSocket()
        server.reuseAddress = true
        val address = config.bindAddress?.let { InetAddress.getByName(it) }
        val endpoint = if (address == null) InetSocketAddress(port) else InetSocketAddress(address, port)
        server.bind(endpoint, LISTEN_BACKLOG)
        serverSocket = server
        stateInternal = State.LISTENING
        phaseStartedAtMs.set(nowMs())
        emitState()
        startReader(dialer = false)
        return Outcome.Ok(server.localPort)
    }

    private fun startReader(dialer: Boolean) {
        val reader = Thread({ readerMain(dialer) }, "lan-reader").apply { isDaemon = true }
        readerThread = reader
        reader.start()
    }

    // ---------------------------------------------------------------- reader

    private fun readerMain(dialer: Boolean) {
        try {
            if (dialer) dial() else accept()
            runHandshake()
            runFrames()
        } catch (failure: LanFailure) {
            terminate(failure.error)
        } catch (timeout: SocketTimeoutException) {
            terminate(
                if (stateInternal == State.CONNECTING) {
                    LanError(LanError.CONNECT_TIMEOUT, "The other phone did not answer in time")
                } else {
                    LanError(LanError.HANDSHAKE_TIMEOUT, "The handshake did not finish in time")
                },
            )
        } catch (eof: EOFException) {
            terminate(
                if (stateInternal == State.ESTABLISHED || stateInternal == State.AWAITING_SAS) {
                    LanError(LanError.PEER_CLOSED, "The other phone closed the connection")
                } else {
                    LanError(LanError.HANDSHAKE_TIMEOUT, "The other phone stopped during the handshake")
                },
            )
        } catch (interrupted: InterruptedIOException) {
            terminate(if (closing.get()) null else LanError(LanError.IO_ERROR, "The link was interrupted"))
        } catch (e: SocketException) {
            terminate(if (closing.get()) null else LanError(LanError.IO_ERROR, "The connection dropped"))
        } catch (e: IOException) {
            terminate(if (closing.get()) null else LanError(LanError.IO_ERROR, "The connection dropped"))
        } catch (t: Throwable) {
            terminate(
                if (closing.get()) null else LanError(LanError.IO_ERROR, t.message ?: "The link failed"),
            )
        } finally {
            shutdownResources()
        }
    }

    private fun dial() {
        val host = config.peerHost ?: fail(LanError.CONFIG_INVALID, "a dialled link needs a peer host")
        val client = socketFactory.newSocket()
        socket = client
        try {
            client.tcpNoDelay = true
            client.connect(
                InetSocketAddress(InetAddress.getByName(host), config.peerPort),
                config.timeouts.connectMs,
            )
        } catch (timeout: SocketTimeoutException) {
            fail(LanError.CONNECT_TIMEOUT, "The other phone did not answer in time")
        } catch (e: IOException) {
            fail(LanError.CONNECT_FAILED, "Could not reach the other phone on this network")
        }
    }

    private fun accept() {
        val server = serverSocket ?: fail(LanError.CONFIG_INVALID, "the listener is not bound")
        val slice = tickMs()
        while (!closing.get()) {
            server.soTimeout = slice
            val accepted = try {
                server.accept()
            } catch (timeout: SocketTimeoutException) {
                continue
            }
            socket = accepted
            accepted.tcpNoDelay = true
            // Exactly one link per invite: stop listening as soon as a peer is in, so a second
            // connection cannot attach to this attempt.
            runCatching { server.close() }
            serverSocket = null
            return
        }
        fail(LanError.CLOSED, "The link was closed")
    }

    private fun runHandshake() {
        val active = socket ?: fail(LanError.IO_ERROR, "there is no socket to hand over")
        active.soTimeout = tickMs()
        stateInternal = State.HANDSHAKE
        phaseStartedAtMs.set(nowMs())
        emitState()
        val input = BufferedInputStream(active.getInputStream())
        val output = BufferedOutputStream(active.getOutputStream())
        socketInput = input
        socketOutput = output
        if (config.mode == LanMode.PAIR) {
            val ephemeral = PairingCrypto.generateEphemeralKeyPair()
            ephemeralPrivate = ephemeral.private
            ephemeralPublicBytes = PairingCrypto.encodePublicKey(ephemeral.public)
        }
        nonceSelf = PairingCrypto.randomBytes(LanHandshake.NONCE_BYTES)
        writeHandshakeRecord(buildHello())
        val deadline = phaseStartedAtMs.get() + config.timeouts.handshakeMs
        val header = readHandshake(input, 2, deadline)
            ?: fail(LanError.HELLO_INVALID, "The other phone sent no handshake record")
        val declared = ((header[0].toInt() and 0xFF) shl 8) or (header[1].toInt() and 0xFF)
        if (declared !in 1..LanHandshake.MAX_RECORD_BYTES) {
            fail(LanError.HELLO_INVALID, "The handshake record has an impossible length")
        }
        val body = readHandshake(input, declared, deadline)
            ?: fail(LanError.HELLO_INVALID, "The other phone stopped mid handshake")
        val record = header + body
        if (!LanHandshake.hasValidMagic(record)) {
            fail(LanError.VERSION_UNSUPPORTED, "The other phone speaks a different protocol version")
        }
        val hello = LanHandshake.decode(record)
            ?: fail(LanError.HELLO_INVALID, "The handshake record from the other phone is malformed")
        if (hello.mode != config.mode) {
            fail(LanError.HELLO_INVALID, "The other phone is not in the same pairing step")
        }
        if (hello.role == config.role) {
            fail(LanError.ROLE_CONFLICT, "Both phones chose the same pairing role")
        }
        peerDeviceId = hello.deviceId
        peerRole = hello.role
        peerPublicKeyBytes = hello.publicKey?.copyOf() ?: ByteArray(0)
        when (hello.mode) {
            LanMode.PAIR -> completePair(hello)
            LanMode.RESUME -> completeResume(hello)
        }
    }

    private fun buildHello(): LanHello {
        return when (config.mode) {
            LanMode.PAIR -> {
                val publicKey = ephemeralPublicBytes
                    ?: fail(LanError.CONFIG_INVALID, "the ephemeral key is missing")
                LanHello(
                    mode = LanMode.PAIR,
                    role = config.role,
                    deviceId = config.deviceId,
                    nonce = nonceSelf,
                    publicKey = publicKey,
                    mac = null,
                )
            }
            LanMode.RESUME -> {
                val stored = keys.pairedPeer()
                    ?: fail(LanError.PEER_UNKNOWN, "This phone has no paired device to resume with")
                val proof = PairingCrypto.hmacSha256(
                    stored.keys.confirm,
                    LanHandshake.resumeProofInput(config.deviceId, config.role, nonceSelf),
                )
                LanHello(
                    mode = LanMode.RESUME,
                    role = config.role,
                    deviceId = config.deviceId,
                    nonce = nonceSelf,
                    publicKey = null,
                    mac = proof,
                )
            }
        }
    }

    private fun completePair(hello: LanHello) {
        val peerKeyBytes = hello.publicKey
            ?: fail(LanError.PEER_KEY_INVALID, "The other phone sent no public key")
        val peerKey = PairingCrypto.decodePublicKey(peerKeyBytes)
            ?: fail(
                LanError.PEER_KEY_INVALID,
                "The other phone's public key is not a valid P-256 point",
            )
        val privateKey = ephemeralPrivate
            ?: fail(LanError.CONFIG_INVALID, "the ephemeral key is missing")
        val shared = PairingCrypto.sharedSecret(privateKey, peerKey)
            ?: fail(LanError.PEER_KEY_INVALID, "The key agreement with the other phone failed")
        val myKeyBytes = ephemeralPublicBytes
            ?: fail(LanError.CONFIG_INVALID, "the ephemeral key is missing")
        val aFirst = config.role == PairRole.A
        val nonceA = if (aFirst) nonceSelf else hello.nonce
        val nonceB = if (aFirst) hello.nonce else nonceSelf
        val deviceIdA = if (aFirst) config.deviceId else hello.deviceId
        val deviceIdB = if (aFirst) hello.deviceId else config.deviceId
        val publicKeyA = if (aFirst) myKeyBytes else peerKeyBytes
        val publicKeyB = if (aFirst) peerKeyBytes else myKeyBytes
        val salt = nonceA + nonceB
        val root = LanKeySchedule.deriveSession(shared, salt)
        val transcript = LanHandshake.pairTranscript(
            deviceIdA, publicKeyA, nonceA,
            deviceIdB, publicKeyB, nonceB,
        )
        val sas = Sas.derive(PairingCrypto.hmacSha256(root.confirm, transcript))
        session = root
        // A known device id with a new key is a warning, not a silent replacement: the humans
        // still have to compare the new code before the keys are stored (design §3.6).
        val stored = keys.lookup(hello.deviceId)
        if (stored != null && !stored.publicKey.contentEquals(peerKeyBytes)) {
            emitWarning(
                LanError(
                    LanError.KEY_CHANGED,
                    "This phone was paired before with a different key; compare the new code",
                    terminal = false,
                ),
            )
        }
        stateInternal = State.AWAITING_SAS
        lastAuthenticatedAtMs.set(nowMs())
        lastSentAtMs.set(nowMs())
        emitState()
        if (sasEmitted.compareAndSet(false, true)) {
            post { events.onSas(sas) }
        }
    }

    private fun completeResume(hello: LanHello) {
        val stored = keys.pairedPeer()
            ?: fail(LanError.PEER_UNKNOWN, "This phone has no paired device to resume with")
        if (stored.deviceId != hello.deviceId) {
            fail(LanError.PEER_UNKNOWN, "The other phone is not the paired device")
        }
        if (stored.selfRole != config.role) {
            fail(LanError.ROLE_CONFLICT, "This phone has to resume with its persisted pairing role")
        }
        val proof = hello.mac
            ?: fail(LanError.MAC_FAILED, "The other phone sent no resume proof")
        val expected = PairingCrypto.hmacSha256(
            stored.keys.confirm,
            LanHandshake.resumeProofInput(hello.deviceId, hello.role, hello.nonce),
        )
        if (!PairingCrypto.constantTimeEquals(expected, proof)) {
            fail(LanError.MAC_FAILED, "The other phone could not prove the pairing")
        }
        val aFirst = config.role == PairRole.A
        val nonceA = if (aFirst) nonceSelf else hello.nonce
        val nonceB = if (aFirst) hello.nonce else nonceSelf
        session = LanKeySchedule.deriveResumeSession(stored.keys, nonceA + nonceB)
        val established = PeerHandshake(hello.deviceId, stored.publicKey.copyOf(), hello.role, verified = true)
        peerHandshake = established
        stateInternal = State.ESTABLISHED
        lastAuthenticatedAtMs.set(nowMs())
        lastSentAtMs.set(nowMs())
        emitState()
        post { events.onEstablished(established) }
    }

    private fun runFrames() {
        val input = socketInput ?: fail(LanError.IO_ERROR, "there is no socket input")
        // Fully blocking reads: the watchdog owns the idle deadline and close() closes the
        // socket, which unblocks this thread promptly. A timeout in the middle of a frame would
        // desynchronise the stream, so it is never used here.
        socket?.soTimeout = 0
        while (!closing.get()) {
            handleFrame(readFrame(input))
        }
    }

    private fun readFrame(input: InputStream): ByteArray {
        val prefix = readExactly(input, FrameCodec.PREFIX_BYTES) ?: throw EOFException()
        val declared = ((prefix[0].toLong() and 0xFF) shl 24) or
            ((prefix[1].toLong() and 0xFF) shl 16) or
            ((prefix[2].toLong() and 0xFF) shl 8) or
            (prefix[3].toLong() and 0xFF)
        // Cap before allocating anything: a hostile length must not be trusted.
        if (declared > FrameCodec.MAX_PAYLOAD_BYTES.toLong()) {
            fail(LanError.FRAME_TOO_LARGE, "A frame from the other phone is too large")
        }
        if (declared < (FrameCodec.MIN_FRAME_BYTES - FrameCodec.PREFIX_BYTES).toLong()) {
            fail(LanError.FRAME_INVALID, "A frame from the other phone is truncated")
        }
        val body = readExactly(input, declared.toInt()) ?: throw EOFException()
        val frame = FrameCodec.decode(prefix + body)
            ?: fail(LanError.FRAME_INVALID, "A frame from the other phone is malformed")
        val activeSession = session
            ?: fail(LanError.FRAME_INVALID, "a frame arrived before the keys were ready")
        if (frame.dir != receiveDirection()) {
            fail(LanError.DIRECTION_MISMATCH, "A frame arrived in the wrong direction")
        }
        if (!recvWindow.accept(frame.seq.toLong())) {
            fail(LanError.REPLAY, "A replayed frame was rejected")
        }
        // Authentication first, window commit second: one forged frame must not burn a sequence.
        val plain = FrameCodec.open(frame, activeSession.recvKey(config.role))
            ?: fail(LanError.AUTH_FAILED, "A frame from the other phone did not authenticate")
        recvWindow.markSeen(frame.seq.toLong())
        lastAuthenticatedAtMs.set(nowMs())
        receivedFrames.incrementAndGet()
        return plain
    }

    private fun handleFrame(plain: ByteArray) {
        if (plain.isEmpty()) fail(LanError.FRAME_INVALID, "An empty frame was rejected")
        when (plain[0].toInt() and 0xFF) {
            FRAME_PING -> Unit // authenticated keep-alive, never delivered
            FRAME_SAS_CONFIRM -> onPeerConfirm()
            FRAME_SAS_REJECT -> {
                val reason = String(plain, 1, plain.size - 1, Charsets.UTF_8).trim()
                terminate(
                    LanError(
                        LanError.SAS_REJECTED,
                        if (reason.isEmpty()) "The other phone rejected the safety code" else reason,
                    ),
                )
            }
            FRAME_DATA -> {
                val payload = plain.copyOfRange(1, plain.size)
                // Blocking put: when the dispatch queue is full the reader simply stops reading
                // and TCP back-pressure applies, instead of dropping data.
                try {
                    inbound.put(payload)
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    fail(LanError.CLOSED, "the link was closed")
                }
            }
            else -> fail(LanError.FRAME_INVALID, "A frame with an unknown opcode was rejected")
        }
    }

    private fun onPeerConfirm() {
        if (stateInternal != State.AWAITING_SAS) {
            fail(
                LanError.FRAME_INVALID,
                "A safety-code confirmation arrived outside the comparison step",
            )
        }
        peerConfirmed.set(true)
        promoteWhenReady()
    }

    /**
     * Completes the PAIR handshake once both confirmations exist.
     *
     * The persistence runs on the send thread, never on the caller's (potentially main) thread,
     * because wrapping 96 bytes of key material with the Keystore is real work.
     */
    private fun promoteWhenReady() {
        if (stateInternal != State.AWAITING_SAS) return
        if (!localConfirmed.get() || !peerConfirmed.get()) return
        if (!promoted.compareAndSet(false, true)) return
        val root = session ?: return
        val role = peerRole ?: return
        val established = PeerHandshake(peerDeviceId, peerPublicKeyBytes.copyOf(), role, verified = true)
        peerHandshake = established
        stateInternal = State.ESTABLISHED
        lastAuthenticatedAtMs.set(nowMs())
        lastSentAtMs.set(nowMs())
        runCatching {
            workExecutor.execute {
                if (closing.get()) return@execute
                val stored = runCatching { keys.store(established, config.role, root) }
                    .getOrElse { failure ->
                        Outcome.Err(
                            LanError.KEYSTORE_UNAVAILABLE,
                            failure.message ?: "The pairing keys could not be stored",
                        )
                    }
                when (stored) {
                    is Outcome.Ok -> {
                        emitState()
                        post { events.onEstablished(established) }
                    }
                    is Outcome.Err -> terminate(LanError(stored.code, stored.message))
                }
            }
        }
    }

    // ---------------------------------------------------------------- sender

    private fun sendLoop() {
        while (!closing.get()) {
            val frame = try {
                outbound.take()
            } catch (interrupted: InterruptedException) {
                return
            }
            if (frame === PoisonFrame) return
            try {
                writeFrame(frame, countInStats = frame !is LanFrame.Ping)
            } catch (failure: LanFailure) {
                terminate(failure.error)
                return
            } catch (e: IOException) {
                terminate(
                    if (closing.get()) null else LanError(LanError.IO_ERROR, "The frames stopped flowing"),
                )
                return
            }
        }
    }

    private fun writeFrame(frame: LanFrame, countInStats: Boolean) {
        val activeSession = session ?: fail(LanError.NOT_ESTABLISHED, "the link has no keys yet")
        val output = socketOutput ?: fail(LanError.IO_ERROR, "there is no socket output")
        val plain = encodeInner(frame)
        val seq = nextSequence()
        val sealed = FrameCodec.seal(
            sendDirection(),
            seq,
            activeSession.sendKey(config.role),
            plain,
            deterministicNonce(seq),
        )
        val bytes = FrameCodec.encode(sealed)
        synchronized(writeLock) {
            output.write(bytes)
            output.flush()
        }
        lastSentAtMs.set(nowMs())
        if (countInStats) sentFrames.incrementAndGet()
    }

    /**
     * Writes one frame straight to the stream: the handshake record before keys exist, and the
     * safety-code verdict when the link is about to close anyway.
     */
    private fun writeHandshakeRecord(hello: LanHello) {
        val output = socketOutput ?: throw LanFailure(LanError(LanError.IO_ERROR, "there is no socket output"))
        val record = LanHandshake.encode(hello)
        synchronized(writeLock) {
            output.write(record)
            output.flush()
        }
        lastSentAtMs.set(nowMs())
    }

    private fun writeFrameNow(frame: LanFrame) {
        val output = socketOutput ?: throw LanFailure(LanError(LanError.IO_ERROR, "there is no socket output"))
        val activeSession = session
            ?: throw LanFailure(LanError(LanError.NOT_ESTABLISHED, "the link has no keys yet"))
        val plain = encodeInner(frame)
        val seq = nextSequence()
        val sealed = FrameCodec.seal(
            sendDirection(),
            seq,
            activeSession.sendKey(config.role),
            plain,
            deterministicNonce(seq),
        )
        val bytes = FrameCodec.encode(sealed)
        synchronized(writeLock) {
            output.write(bytes)
            output.flush()
        }
        lastSentAtMs.set(nowMs())
        sentFrames.incrementAndGet()
    }

    private fun nextSequence(): Int {
        val seq = sendSeq.getAndIncrement()
        if (seq > FrameCodec.MAX_SEQ) {
            terminate(LanError(LanError.SEQ_EXHAUSTED, "The sequence numbers of this link ran out"))
            fail(LanError.SEQ_EXHAUSTED, "the sequence numbers of this link ran out")
        }
        return seq
    }

    private fun encodeInner(frame: LanFrame): ByteArray = when (frame) {
        is LanFrame.Ping -> byteArrayOf(FRAME_PING.toByte())
        is LanFrame.SasConfirm -> byteArrayOf(FRAME_SAS_CONFIRM.toByte())
        is LanFrame.SasReject -> {
            val reason = frame.reason.toByteArray(Charsets.UTF_8)
            val trimmed = if (reason.size > MAX_REJECT_BYTES) reason.copyOf(MAX_REJECT_BYTES) else reason
            ByteArray(1 + trimmed.size).also {
                it[0] = FRAME_SAS_REJECT.toByte()
                trimmed.copyInto(it, 1)
            }
        }
        is LanFrame.Data -> {
            if (frame.bytes.size > MAX_DATA_BYTES) {
                fail(
                    LanError.PAYLOAD_TOO_LARGE,
                    "a data frame carries at most $MAX_DATA_BYTES bytes",
                )
            }
            ByteArray(1 + frame.bytes.size).also {
                it[0] = FRAME_DATA.toByte()
                frame.bytes.copyInto(it, 1)
            }
        }
        else -> fail(LanError.CONFIG_INVALID, "this frame cannot be encoded")
    }

    private fun deterministicNonce(seq: Int): ByteArray {
        val nonce = ByteArray(PairingCrypto.NONCE_BYTES)
        val value = seq.toLong() and 0xFFFF_FFFFL
        for (index in 0 until 8) {
            nonce[PairingCrypto.NONCE_BYTES - 1 - index] =
                ((value ushr (8 * index)) and 0xFF).toByte()
        }
        return nonce
    }

    // ---------------------------------------------------------------- dispatch / events

    private fun dispatchLoop() {
        while (true) {
            val payload = try {
                inbound.take()
            } catch (interrupted: InterruptedException) {
                return
            }
            if (payload === POISON) return
            val callback = frameCallback ?: continue
            post { callback(payload) }
        }
    }

    private fun post(block: () -> Unit) {
        runCatching {
            callbackExecutor.execute {
                if (terminalEmitted.get()) return@execute
                runCatching { block() }
            }
        }.onFailure { failure ->
            terminate(LanError(LanError.IO_ERROR, failure.message ?: "A callback could not be delivered"))
        }
    }

    private fun emitState() {
        val current = stateInternal
        post { events.onState(current) }
    }

    private fun emitWarning(error: LanError) {
        post { events.onError(error) }
    }

    // ---------------------------------------------------------------- watchdog

    private fun watchdogTick() {
        if (closing.get()) return
        val now = nowMs()
        when (stateInternal) {
            State.CONNECTING -> {
                if (now - phaseStartedAtMs.get() > config.timeouts.handshakeMs) {
                    terminate(
                        LanError(LanError.CONNECT_TIMEOUT, "The other phone did not answer in time"),
                    )
                }
            }
            State.HANDSHAKE -> {
                if (now - phaseStartedAtMs.get() > config.timeouts.handshakeMs) {
                    terminate(
                        LanError(LanError.HANDSHAKE_TIMEOUT, "The handshake did not finish in time"),
                    )
                }
            }
            State.AWAITING_SAS, State.ESTABLISHED -> {
                val last = lastAuthenticatedAtMs.get()
                if (last > 0L && now - last > config.timeouts.idleMs) {
                    terminate(LanError(LanError.IDLE_TIMEOUT, "The other phone went quiet"))
                } else if (now - lastSentAtMs.get() >= config.timeouts.pingIntervalMs) {
                    if (session != null) {
                        // A ping is dropped when the queue is full so control traffic can never
                        // starve real data.
                        outbound.offer(LanFrame.Ping)
                    }
                }
            }
            else -> Unit
        }
    }

    // ---------------------------------------------------------------- shutdown

    private fun terminate(error: LanError?) {
        if (!terminalEmitted.compareAndSet(false, true)) return
        stateInternal = if (error != null) State.FAILED else State.CLOSED
        shutdownResources()
        val finalState = stateInternal
        val terminal = error
        runCatching {
            callbackExecutor.execute {
                runCatching { events.onState(finalState) }
                if (terminal != null) {
                    runCatching { events.onError(terminal) }
                } else {
                    runCatching { events.onClosed() }
                }
            }
        }
    }

    private fun shutdownResources() {
        if (!closing.compareAndSet(false, true)) return
        ephemeralPrivate = null
        ephemeralPublicBytes = null
        runCatching { socket?.close() }
        runCatching { serverSocket?.close() }
        socket = null
        serverSocket = null
        outbound.clear()
        outbound.offer(PoisonFrame)
        sendExecutor.shutdownNow()
        workExecutor.shutdownNow()
        inbound.clear()
        inbound.offer(POISON)
        watchdog.shutdownNow()
        val self = Thread.currentThread()
        val reader = readerThread
        if (reader != null && reader !== self) {
            // Interrupt instead of only joining: the reader may be parked in the inbound queue.
            runCatching { reader.interrupt() }
            runCatching { reader.join(SHUTDOWN_JOIN_MS) }
        }
        val dispatch = dispatchThread
        if (dispatch != null && dispatch !== self) {
            runCatching { dispatch.interrupt() }
            runCatching { dispatch.join(SHUTDOWN_JOIN_MS) }
        }
        if (self.name != SEND_THREAD_NAME) {
            runCatching { sendExecutor.awaitTermination(SHUTDOWN_JOIN_MS, TimeUnit.MILLISECONDS) }
        }
    }

    // ---------------------------------------------------------------- small helpers

    private fun enqueue(frame: LanFrame): Outcome<Unit> {
        if (closing.get()) return Outcome.Err(LanError.CLOSED, "the link is closed")
        if (!outbound.offer(frame)) {
            return Outcome.Err(
                LanError.QUEUE_FULL,
                "at most $MAX_PIPELINED_FRAMES frames may be in flight",
            )
        }
        return Outcome.Ok(Unit)
    }

    /**
     * Reads [count] handshake bytes, retrying across `soTimeout` slices until the handshake
     * deadline. A slow but honest peer must not be failed by the 1 s watchdog slice, and a peer
     * that never answers must not keep the link forever.
     */
    private fun readHandshake(input: InputStream, count: Int, deadline: Long): ByteArray? {
        val out = ByteArray(count)
        var read = 0
        while (read < count) {
            val chunk = try {
                input.read(out, read, count - read)
            } catch (timeout: SocketTimeoutException) {
                if (closing.get() || nowMs() >= deadline) {
                    fail(LanError.HANDSHAKE_TIMEOUT, "The handshake did not finish in time")
                }
                continue
            }
            if (chunk < 0) return null
            read += chunk
        }
        return out
    }

    private fun readExactly(input: InputStream, count: Int): ByteArray? {
        if (count <= 0) return ByteArray(0)
        val out = ByteArray(count)
        var read = 0
        while (read < count) {
            val chunk = input.read(out, read, count - read)
            if (chunk < 0) return null
            read += chunk
        }
        return out
    }

    private fun sendDirection(): Direction =
        if (config.role == PairRole.A) Direction.A_TO_B else Direction.B_TO_A

    private fun receiveDirection(): Direction =
        if (config.role == PairRole.A) Direction.B_TO_A else Direction.A_TO_B

    private fun tickMs(): Int =
        maxOf(MIN_TICK_MS, minOf(MAX_TICK_MS, config.timeouts.handshakeMs / 4))

    private fun fail(code: String, message: String): Nothing =
        throw LanFailure(LanError(code, message))

    private class LanFailure(val error: LanError) : Exception(error.message)

    companion object {
        /** Frames that may be pipelined in either direction. */
        const val MAX_PIPELINED_FRAMES: Int = 8

        /** Largest accepted listener backlog: exactly one peer can attach. */
        const val LISTEN_BACKLOG: Int = 1

        /**
         * Largest DATA payload of one frame: the 64 KiB frame cap minus the header, the nonce,
         * the GCM tag and the one-byte opcode (65,496 bytes).
         */
        const val MAX_DATA_BYTES: Int =
            FrameCodec.MAX_PAYLOAD_BYTES - FrameCodec.HEADER_BYTES - PairingCrypto.NONCE_BYTES -
                (PairingCrypto.TAG_BITS / 8) - 1

        /** Envelope cap the sync layer should keep to, leaving headroom inside one frame. */
        const val MAX_SYNC_ENVELOPE_BYTES: Int = 60 * 1024

        /** Longest accepted rejection reason. */
        const val MAX_REJECT_BYTES: Int = 120

        private const val FRAME_PING = 0x01
        private const val FRAME_SAS_CONFIRM = 0x02
        private const val FRAME_SAS_REJECT = 0x03
        private const val FRAME_DATA = 0x10

        private const val MIN_TICK_MS = 50
        private const val MAX_TICK_MS = 1_000
        private const val SHUTDOWN_JOIN_MS = 500L
        private const val SEND_THREAD_NAME = "lan-send"

        private val POISON = ByteArray(0)

        private fun daemonThreads(name: String): ThreadFactory = ThreadFactory { runnable ->
            Thread(runnable, name).apply { isDaemon = true }
        }
    }
}
