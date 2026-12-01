// SPDX-License-Identifier: Apache-2.0

package com.pairspace.app.pairing

import com.pairspace.app.core.Outcome
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * One paired phone as the UI sees it.
 *
 * This is a *view* of the `peers` row (design `docs/design/B_SYNC_PAIRING.md` §3.1). The wrapped
 * transport keys never appear here: they are the credential, not display data, and only
 * [LanKeySource] may unwrap them. [deviceId] is the peer install's UUID, [publicKeyB64] is the
 * base64 X.509 SubjectPublicKeyInfo verified at pairing time, [lastSyncAt] is an epoch-ms stamp
 * (`0` means never - it must render as "Never", not as 1970) and [sasVerified] is true only after
 * both humans compared the six-digit safety code.
 *
 * [lastSyncStatus] is the same short vocabulary the sync layer writes on the row:
 * `ok`, `offline`, `auth`, `conflict`, `key_changed` or `error:<code>`; blank means "no sync
 * attempt yet". It is additive and defaults to blank, so the five-field constructor the design
 * pins keeps working.
 */
data class PeerInfo(
    val deviceId: String,
    val label: String,
    val publicKeyB64: String,
    val lastSyncAt: Long,
    val sasVerified: Boolean,
    val lastSyncStatus: String = "",
) {
    /** True when [lastSyncAt] is a real timestamp, not the "never" sentinel. */
    fun hasSynced(): Boolean = lastSyncAt > 0L

    /** The first [chars] characters of the device id, for a compact row subtitle. */
    fun shortDeviceId(chars: Int = 8): String =
        if (deviceId.length <= chars) deviceId else deviceId.substring(0, chars)
}

/**
 * Persistence seam for paired phones.
 *
 * The pairing UI and the sync surface only ever talk to this interface, so every screen stays
 * testable on the JVM with [FakePeerDirectory] and the data layer owns the SQL. The implementation
 * is expected to be the `peers` row in `AppDb` (design §3.1/§3.2): [save] writes the row and wraps
 * the transport keys with the `pairspace.peer.v1` Keystore alias, [unpair] deletes the row (keys
 * and cursors go with it) but keeps the shared content, [markSynced] updates the last-sync stamp
 * and status without touching the keys.
 *
 * All four methods are called off the UI thread by the screens; an implementation may block.
 * They must be idempotent: [unpair] of an unknown device is a no-op and [markSynced] for a
 * vanished peer must not create a row.
 */
interface PeerDirectory {

    /** Every paired phone, oldest pairing first. v1 has zero or one entry. */
    fun peers(): List<PeerInfo>

    /**
     * Stores one pairing.
     *
     * [transportKeys] is the 96-byte root key material from the PAIR handshake
     * (`a2b || b2a || confirm`, see [LanSessionKeys.okm]). The implementation wraps it before it
     * touches the database; plaintext key material is never persisted.
     */
    fun save(peer: PeerInfo, transportKeys: ByteArray)

    /** Records a completed sync attempt: [at] is epoch ms, [status] uses the vocabulary above. */
    fun markSynced(deviceId: String, at: Long, status: String = "ok")

    /** Forgets one pairing (row, wrapped keys and cursors) but keeps the shared content. */
    fun unpair(deviceId: String)
}

/** What the user chose for one conflicting change (`docs/design/B_SYNC_PAIRING.md` §4.2). */
enum class ConflictChoice {
    /** "Keep this phone's version". */
    MINE,

    /** "Use the partner's version". */
    PARTNER,
}

/** One change that exists in two versions and needs a human decision. */
data class SyncConflict(
    val eventId: String,
    val entity: String,
    val summary: String,
)

/**
 * Result of one sync run, as handed back to [SyncController] callers.
 *
 * [status] uses the same vocabulary as [PeerInfo.lastSyncStatus]; a run that needs a decision
 * reports `conflict` and fills [conflicts]. [applied] counts merged events.
 */
data class SyncReport(
    val status: String,
    val applied: Int = 0,
    val conflicts: List<SyncConflict> = emptyList(),
    val atMs: Long = 0L,
) {
    fun needsDecision(): Boolean = conflicts.isNotEmpty()
}

/**
 * Manual sync seam, implemented by the data layer's sync coordinator.
 *
 * The peer screen only ever asks for one run at a time ("Sync now" is single-flight) and never
 * polls. Both calls are allowed to block or to hand work to another thread; [onDone] may be
 * invoked on any thread and must be safe to call exactly once. When no coordinator is installed
 * the environment returns null and the screen explains that sync is unavailable instead of
 * pretending it ran.
 */
interface SyncController {

    /** Runs one foreground sync for [peer]; [onDone] receives the outcome exactly once. */
    fun syncNow(peer: PeerInfo, onDone: (SyncReport) -> Unit)

    /** Resolves one surfaced conflict by writing the human choice as the newest event. */
    fun resolveConflict(conflict: SyncConflict, choice: ConflictChoice, onDone: (SyncReport) -> Unit)
}

/**
 * The process-wide wiring the pairing screens need from the data layer.
 *
 * `App.onCreate` installs the real implementation (SQLite `peers` table, `SyncController` and the
 * Keystore-backed [LanKeySource]); the screens fall back to [UnavailablePairingEnvironment] so a
 * build that has not wired persistence yet still opens and explains the limitation instead of
 * crashing. Nothing here holds an Activity, so the environment survives screen recreation.
 */
interface PairingEnvironment {

    /** Stable per-install UUID from `SettingsStore` (never the user id). */
    fun deviceId(): String

    /** Peer persistence. */
    fun peers(): PeerDirectory

    /** Root-key lookup/storage used by the transport handshake. */
    fun lanKeys(): LanKeySource

    /** Manual sync, or null when the sync layer is not installed. */
    fun sync(): SyncController?

    /** True when this is the real data-layer wiring rather than the in-memory fallback. */
    fun isInstalled(): Boolean
}

/**
 * Single installation point for [PairingEnvironment].
 *
 * Kept deliberately tiny: the screens read [get] on the UI thread and copy the interfaces they
 * need, so a later [install] (for example during a `refreshProviders`-style rebind) is safe.
 */
object PairingEnvironmentRegistry {

    @Volatile
    private var installed: PairingEnvironment? = null

    /** Installs the data layer's environment; called once from `App.onCreate`. */
    fun install(environment: PairingEnvironment) {
        installed = environment
    }

    /** Removes the installed environment (delete-all / tests). */
    fun clear() {
        installed = null
    }

    /** True when the real data layer is wired. */
    fun isInstalled(): Boolean = installed?.isInstalled() == true

    /** The installed environment, or the in-memory fallback so screens still render. */
    fun get(): PairingEnvironment = installed ?: UnavailablePairingEnvironment
}

/**
 * In-memory fallback used when the data layer has not installed a [PairingEnvironment].
 *
 * Pairing still works end-to-end inside one app process (the transport stores its root keys here),
 * but nothing survives a restart and manual sync is unavailable. The screens check
 * [PairingEnvironment.isInstalled] and say so, rather than silently pretending the pairing was
 * saved to the database.
 */
object UnavailablePairingEnvironment : PairingEnvironment {

    private val deviceId: String = UUID.randomUUID().toString()
    private val directory = FakePeerDirectory()
    private val keys = FakeLanKeySource()

    override fun deviceId(): String = deviceId

    override fun peers(): PeerDirectory = directory

    override fun lanKeys(): LanKeySource = keys

    override fun sync(): SyncController? = null

    override fun isInstalled(): Boolean = false
}

/**
 * In-memory [PeerDirectory] for JVM tests and the fallback environment.
 *
 * Thread-safe (the pairing transport persists from its reader/send threads while the UI reads),
 * keeps insertion order, copies the key material it is handed and refuses to store blank device
 * ids, so a test can assert exactly what the transport persisted.
 */
class FakePeerDirectory : PeerDirectory {

    private val order = CopyOnWriteArrayList<String>()
    private val rows = LinkedHashMap<String, PeerInfo>()
    private val keys = LinkedHashMap<String, ByteArray>()

    @Synchronized
    override fun peers(): List<PeerInfo> = order.mapNotNull { rows[it] }

    /** The stored peer with [deviceId], or null. */
    @Synchronized
    fun peer(deviceId: String): PeerInfo? = rows[deviceId]

    /** The stored 96-byte root material for [deviceId], copied; null when unknown. */
    @Synchronized
    fun transportKeys(deviceId: String): ByteArray? = keys[deviceId]?.copyOf()

    @Synchronized
    override fun save(peer: PeerInfo, transportKeys: ByteArray) {
        if (peer.deviceId.isBlank()) return
        if (!rows.containsKey(peer.deviceId)) order.add(peer.deviceId)
        rows[peer.deviceId] = peer
        keys[peer.deviceId] = transportKeys.copyOf()
    }

    @Synchronized
    override fun markSynced(deviceId: String, at: Long, status: String) {
        val current = rows[deviceId] ?: return
        rows[deviceId] = current.copy(lastSyncAt = at, lastSyncStatus = status)
    }

    @Synchronized
    override fun unpair(deviceId: String) {
        order.remove(deviceId)
        rows.remove(deviceId)
        keys.remove(deviceId)
    }

    /** Wipes everything (test setup / delete-all in the fallback environment). */
    @Synchronized
    fun clear() {
        order.clear()
        rows.clear()
        keys.clear()
    }
}

/**
 * In-memory [LanKeySource] for JVM tests and the fallback environment.
 *
 * One instance is one *device's* storage: the loopback pairing test keeps one per endpoint, and
 * each endpoint stores the root material of the other device exactly like the real vault does.
 */
class FakeLanKeySource : LanKeySource {

    private val stored = LinkedHashMap<String, StoredPeer>()

    @Synchronized
    override fun pairedPeer(): StoredPeer? = stored.values.firstOrNull()

    @Synchronized
    override fun lookup(deviceId: String): StoredPeer? = stored[deviceId]

    @Synchronized
    override fun store(peer: PeerHandshake, selfRole: PairRole, keys: LanSessionKeys): Outcome<Unit> {
        if (peer.deviceId.isBlank()) {
            return Outcome.Err(LanError.CONFIG_INVALID, "a paired peer needs a device id")
        }
        stored[peer.deviceId] = StoredPeer(
            deviceId = peer.deviceId,
            publicKey = peer.publicKey.copyOf(),
            selfRole = selfRole,
            keys = keys.copy(),
        )
        return Outcome.Ok(Unit)
    }

    /** Every peer this device has persisted, for assertions. */
    @Synchronized
    fun all(): List<StoredPeer> = stored.values.toList()

    /** Forgets one peer (mirrors an unpair). */
    @Synchronized
    fun forget(deviceId: String) {
        stored.remove(deviceId)
    }

    /** Wipes the store (test setup). */
    @Synchronized
    fun clear() {
        stored.clear()
    }
}
