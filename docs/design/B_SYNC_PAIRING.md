# LAN Pairing Phase 2 + remote sync — design

Status: design proposal. Nothing in this document is implemented yet beyond the Phase 1
primitives listed below. This note is the implementation contract for the next two batches and
supersedes the rollout section of [LAN_PAIRING.md](../LAN_PAIRING.md); the threat model and the
protocol goals there still apply unchanged.

Related: [LAN_PAIRING.md](../LAN_PAIRING.md) (v1 protocol note), [A_SCHEMA_DOMAIN.md](A_SCHEMA_DOMAIN.md)
(authoritative domain schema/v6 wave and the reserved sync-adapter entity names),
[PROJECT_INDEX.md](../../PROJECT_INDEX.md) (navigation map, invariants, manifest inventory),
[AGENTS.md](../../AGENTS.md) (working agreement).

## 0. What already exists (Phase 1)

All of the following is plain JVM code, Android-free, and covered by the existing suite:
`PairingCrypto` (P-256 ECDH, curve validation, HKDF-SHA256, AES-256-GCM), `PairingCode`/`Invite`
(8-character code) and `Sas` (6 digits), `FrameCodec` (u32 length prefix, 64 KiB cap, AAD
`1|dir|seq`), `ReplayWindow` (64-wide, accept-then-commit) and `SyncMerge` (last-writer-wins on
`(lamport, tombstone, deviceId)` with surfaced conflicts). Phase 2 builds on these without
changing their behaviour; the only additive edit is `PairingCrypto.deriveSession` (§2.5).

## 1. Architecture

```text
PairingActivity / PeersActivity            Phase 3 UI (exported="false", BaseActivity)
        │
        ├── PairingFlow (pure state rules) ──────────────┐
        ├── PeersActivity ───────────────┐               │
        ▼                                ▼               ▼
SyncCoordinator (foreground only)   HttpSyncProvider    LanTransport
        │                          (HttpURLConnection)   (Socket/ServerSocket)
        ▼                                │                    │
SyncEngine ── SyncMerge (existing)       │                    │
        │   SyncWire / SyncEntities    │                    │
        ▼                                ▼                    ▼
Repositories + PeerDao/SyncEventDao   HttpJson (existing)   LanHandshake (pure)
        │                                                    │
        ▼                                                    ▼
AppDb v7 (peers, sync_events) + PeerKeyVault (TokenCipher peer alias)
```

Two independent transports feed one merge engine: the LAN socket path (preferred, same
subnet, no server) and the optional operator-hosted HTTPS path (works across networks, disabled
by default). Both carry the same `SyncEnvelope` JSON, so a device can sync with its peer over
either path without a second protocol.

Hard rules inherited from the repository:

- no new runtime dependency, no service, no background worker, no discovery broadcast;
- no new permission (LAN needs `INTERNET` + the existing `ACCESS_NETWORK_STATE` only);
- private screens are `exported="false"`, extend `BaseActivity`, call
  `ScreenCaptureGuard.install(this)` in `onResume`, use `Ui`/`Palette` tokens only;
- every new table, preference key or Keystore alias is registered in `AppDb.TABLES`,
  `Repositories.exportData()` and `App.wipeAllData()` in the same change;
- new Kotlin files start with `// SPDX-License-Identifier: Apache-2.0`.

### Key decisions at a glance

1. `LanTransport` is a self-contained, Android-free TCP link; roles A/B are pairing identities
   (persisted), not "who dialled", so either phone can start the socket next time.
2. Pair once with ephemeral ECDH + SAS; persist 96 bytes of root key material wrapped by a new
   `pairspace.peer.v1` Keystore alias. Later connections re-key from fresh nonces and are
   authenticated by a MAC under the stored root, with no human step.
3. GCM nonces are per-direction counters (unique by construction), not random, and the replay
   window only advances after the tag verifies.
4. `sync_events.payload` is FieldCipher-encrypted at rest although it is plaintext inside the
   tunnel; this keeps the existing field-encryption rule true for the new table.
5. Exactly one paired phone in v1; the schema is keyed per device so multi-peer is a later,
   deliberate change.
6. Export carries peer public keys and decrypted sync events; transport keys, cursors, device id
   and remote token never leave the device in an export.
7. LAN and remote HTTPS share one `SyncEngine` + `SyncWire` envelope, and the merge stays the
   existing `SyncMerge`; neither transport is required for the other to work.
8. The `SyncWire` codec is hand-written and strict because the JVM test runtime cannot use
   Android's `org.json`; that is what makes the offline loopback/mock contracts possible.
9. **Schema slot: v7, after the domain v6 wave.** [A_SCHEMA_DOMAIN.md](A_SCHEMA_DOMAIN.md) is
   authoritative for the v6 migration (34 tables, 33 export keys) and defers `peers` to the
   pairing phase. Phase 2 of this design therefore changes no schema and no `Repositories`/
   `App.kt` wiring; the `peers`/`sync_events` tables and their export/wipe registration land as
   one separate v7 change (36 tables, 35 export keys) when the pairing UI lands.
10. No permission, manifest-exported component, network-security-config entry or bundled
    certificate is added by this feature.

---

## 2. `pairing/LanTransport.kt` — TCP transport

### 2.1 Responsibilities and constraints

One instance is one link attempt with exactly one peer. The class owns the socket, the
handshake, the per-direction sequence numbers, the replay windows, the reader thread, the send
executor and the watchdog. It is **Android-free** (no `android.*`, no `org.json`) so the whole
transport is exercised by JVM tests; the Android layer only supplies addresses, executors and
callbacks.

Constraints:

- IPv4 only (the 8-character code carries an IPv4 literal; `PairingCode.encode` rejects a
  non-dotted host). Bind to the active Wi-Fi address, not `0.0.0.0`; if no Wi-Fi IPv4 exists the
  start call fails with `no_network`.
- Manual code resolves to `PairingCode.DEFAULT_PORT` (47832). The UI tries that port; a bind
  failure is surfaced as `bind_failed` and the user retries. `start(port)` accepts any port so
  the loopback tests can use `0`.
- At most one accepted connection: listen backlog 1, every further connection is accepted and
  closed immediately while a link exists or after `ESTABLISHED`.
- No cleartext HTTP is involved, so `res/xml/network_security_config.xml` is unchanged; the
  platform applies that config to its HTTP stacks, not to raw sockets. The remote path in §6
  stays HTTPS-only.

### 2.2 Public API

```kotlin
data class LanTimeouts(
    val connectMs: Int = 5_000,
    val handshakeMs: Int = 10_000,   // connect/accept + hello + key derivation
    val idleMs: Int = 30_000,        // no authenticated frame in either direction
    val pingIntervalMs: Int = 10_000,
)

data class LanConfig(
    val role: PairRole,              // A = inviter, B = joiner; persisted per peer
    val deviceId: String,            // per-install UUID (settings)
    val listenPort: Int = PairingCode.DEFAULT_PORT,
    val peerHost: String? = null,    // null => listen, non-null => dial
    val peerPort: Int = PairingCode.DEFAULT_PORT,
    val bindAddress: String? = null, // resolved Wi-Fi IPv4, null for loopback tests
    val timeouts: LanTimeouts = LanTimeouts(),
)

enum class PairRole { A, B }

sealed interface LanFrame {
    data object Ping : LanFrame
    data object SasConfirm : LanFrame
    data class SasReject(val reason: String) : LanFrame
    data class Data(val bytes: ByteArray) : LanFrame   // opaque; SyncEnvelope UTF-8
}

class LanTransport(
    private val config: LanConfig,
    private val keys: LanKeySource,                  // peer lookup + storage seam
    private val events: Events,                      // callbacks
    private val callbackExecutor: Executor,          // serialised; Android passes main executor
    private val socketFactory: LanSocketFactory = RealLanSocketFactory,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    fun start(port: Int = config.listenPort): Outcome<Int>  // bound port; dialer returns peer port
    fun onFrame(callback: (ByteArray) -> Unit)              // registered before/after start
    fun send(frame: LanFrame): Outcome<Unit>                // enqueue, non-blocking
    fun confirmSas(): Outcome<Unit>                         // PAIR mode, AWAITING_SAS only
    fun rejectSas(reason: String)                           // PAIR mode, best-effort control frame
    fun close()                                             // idempotent, any thread
    val state: State
    val stats: Stats                                        // sent, received, lastFrameAtMs

    sealed interface Events {
        fun onState(state: State) {}
        fun onSas(digits: String) {}                        // exactly once in PAIR mode
        fun onEstablished(peer: PeerHandshake) {}            // deviceId + verified public key
        fun onError(error: LanError) {}                      // exactly one terminal callback
        fun onClosed() {}
    }
}
```

`send` is the only producer of sequence numbers: it validates `ESTABLISHED`, seals the frame with
the next sequence number under the send key, and queues the encoded bytes. It never blocks the
caller and never throws.

### 2.3 Handshake state machine

```text
IDLE ──start()──> LISTENING (role A holds ServerSocket)          ┐
              └──> CONNECTING (dialer connects)                  │
LISTENING ──accept()──> HANDSHAKE                                 │
CONNECTING ──connect()──> HANDSHAKE                               │
HANDSHAKE ──hello+keys+mac ok (RESUME)──> ESTABLISHED             │
HANDSHAKE ──hello+keys ok (PAIR)────────> AWAITING_SAS            │
AWAITING_SAS ──both CONFIRM─────────────> ESTABLISHED             │
AWAITING_SAS ──either REJECT / timeout──> FAILED                  │
any ──close() / timeout / protocol error──> CLOSING ──> CLOSED    ┘ (terminal)
FAILED ──terminal, port released, ephemeral keys dropped
```

Rules:

- Exactly one terminal event per instance: either `onError(LanError)` or `onClosed()`; no
  callback is delivered after the terminal event.
- `ESTABLISHED` is reachable only after the peer's `SasConfirm` frame has been authenticated in
  PAIR mode; a local `confirmSas()` alone does not advance the state.
- In RESUME mode both sides verify the hello MAC before sending any frame; there is no SAS
  callback and no `AWAITING_SAS` state.
- Any failure closes the socket, clears the replay windows and drops the ephemeral private key.
  In PAIR mode nothing is persisted unless both confirmations arrived.

### 2.4 Handshake records (plaintext, size-bounded)

Handshake bytes are exchanged **before** keys exist, so they use a strict self-delimiting record
instead of `FrameCodec`:

Common header and body (both modes):

```text
u16 BE recordLength (1..512, must match the bytes that follow exactly)
u8[10] "PAIRSPACE/1"          protocol magic and version
u8      mode                  1 = PAIR, 2 = RESUME
u8      role                  1 = A, 2 = B
u8      deviceIdLength        1..64
u8[n]   deviceId              UTF-8, printable ASCII only
u8      nonceLength           32
u8[32]  nonce                 SecureRandom
```

Mode-specific tail, reaching `recordLength` exactly:

```text
PAIR   : u8[91] publicKey     X.509 SubjectPublicKeyInfo of the ephemeral P-256 key
RESUME : u8[32] mac           HMAC-SHA256(root.confirm, resumeTranscript), constant-time compare
```

Validation is strict and fails closed: wrong magic, `recordLength` mismatch, trailing bytes,
unknown mode/role, `deviceIdLength` outside range, nonce size not 32,
`PairingCrypto.decodePublicKey` rejecting the point (off-curve, infinity, wrong algorithm), or a
MAC that does not verify in constant time. Every rejection maps to a typed error (§2.10) and
closes the link. The hello body is capped at 512 bytes, so a peer cannot force a large read
before authentication.

### 2.5 Key schedule

`PairingCrypto` gains one additive function (the existing `deriveKeys` is untouched and stays the
64-byte API):

```kotlin
data class SessionKeys(val a2b: ByteArray, val b2a: ByteArray, val confirm: ByteArray) {
    fun sendKey(role: PairRole): ByteArray = if (role == PairRole.A) a2b else b2a
    fun recvKey(role: PairRole): ByteArray = if (role == PairRole.A) b2a else a2b
}

/** okm = HKDF-SHA256(ikm, salt, info, 96) split into a2b || b2a || confirm. */
fun deriveSession(ikm: ByteArray, salt: ByteArray, info: ByteArray = DEFAULT_INFO): SessionKeys
```

PAIR mode:

```text
Z          = ECDH(myEphemeralPriv, peerEphemeralPub)          (existing sharedSecret())
salt       = nonceA || nonceB                                 (role A first, 64 bytes)
info       = "pairspace/pair/v1"                              (PairingCrypto.DEFAULT_INFO)
root       = deriveSession(Z, salt, info)                     (96 bytes)
send/recv  = root.sendKey(role) / root.recvKey(role)
persist    = root (a2b, b2a, confirm)                       => peers.keys_wrapped, §3.3
```

RESUME mode (both sides already paired):

```text
rootOkm    = persisted a2b || b2a || confirm                  (96 bytes, from PAIR)
salt       = nonceA || nonceB                                 (fresh per connection)
info       = "pairspace/pair/v1|resume"
session    = deriveSession(rootOkm, salt, info)
send/recv  = session.sendKey(role) / session.recvKey(role)
mac        = HMAC-SHA256(root.confirm, resumeTranscript)       (constant-time compare)
```

Compatibility invariant (pinned by a unit test): for the same `(Z, salt)`,
`deriveSession(...).a2b == deriveKeys(Z, salt, A_TO_B).sendKey` and likewise for `b2a`; the
96-byte derivation is a superset of the 64-byte one.

Fresh session keys per connection mean a lost or replayed frame from an earlier session cannot
be replayed into a later one; `ReplayWindow` is reset at the start of each connection and the
sequence counters restart at 0.

### 2.6 SAS

Both sides build the **same** canonical transcript; every field is length-prefixed so
concatenation cannot be ambiguous:

```text
pairTranscript = canon(
  "PAIRSPACE/1", "pair",
  deviceIdA, ephemeralPubA, nonceA,
  deviceIdB, ephemeralPubB, nonceB )              // A fields always first
sasInput = HMAC-SHA256(root.confirm, pairTranscript)
digits   = Sas.derive(sasInput)                   // existing 6-digit renderer
```

RESUME transcripts use the same canonical encoding and the same field order, with no public
key and a different tag so a PAIR transcript can never be replayed into a RESUME check:

```text
resumeTranscript = canon("PAIRSPACE/1", "resume", deviceIdA, deviceIdB, nonceA, nonceB)
mac              = HMAC-SHA256(root.confirm, resumeTranscript)
```

- SAS is emitted once via `onSas(digits)` and rendered as two groups of three digits with a
  content description ("Safety code 123 456"); users compare and press "They match".
- Confirm and reject are ordinary encrypted frames (`SasConfirm` / `SasReject`), so they are
  authenticated by the just-derived keys. A frame that arrives before `AWAITING_SAS` is a
  protocol error.
- A mismatch or rejection sends `SasReject`, closes the link, deletes the ephemeral key and
  persists nothing. The UI returns to the invite screen with the reason.
- The SAS window is bounded by the screen (120 s in §4.1), not by the transport; heartbeats
  every 10 s keep the 30 s idle timer from closing the link while the humans compare.

### 2.7 Framing, sequencing and replay

After `HANDSHAKE` every byte on the wire is a `FrameCodec` frame (`u32` length prefix, version
1, direction byte, u32 sequence, 12-byte nonce, AES-256-GCM ciphertext with the 128-bit tag over
a 1-byte opcode plus payload). AAD continues to be `1|dir|seq`; a frame moved to another
direction or sequence fails the tag.

Inner plaintext:

```text
0x01            PING           (control; consumed by the transport, never delivered)
0x02            SAS_CONFIRM    (control)
0x03 + UTF-8    SAS_REJECT     (control, reason ≤ 120 bytes)
0x10 + bytes    DATA           (opaque; delivered to onFrame)
```

- **Nonce**: deterministic per-direction counter, not random: 12 bytes = `0x00 0x00 0x00 0x00 ||
u64 BE(seq)`. Keys are per direction, per connection and fresh, so `(key, nonce)` is unique by
  construction. This removes any dependence on random-nonce collision odds; `FrameCodec.seal`'s
  optional random nonce is still used by its own tests.
- **Sequence**: sender allocates `seq` 0, 1, 2, … per direction, u32, `FrameCodec.MAX_SEQ`.
  Exhaustion is unreachable in practice and closes the link with `seq_exhausted`.
- **Receive order** (this ordering is the security rule):
  1. read the prefix, reject `declaredLength > FrameCodec.MAX_PAYLOAD_BYTES` **before
     allocating** (`frame_too_large`);
  2. `FrameCodec.decode` strict split (`frame_invalid`);
  3. direction must equal the expected receive direction (`direction_mismatch`);
  4. `replayWindow.accept(seq)` — pure check, no commit (`replay`);
  5. `FrameCodec.open` — GCM authentication (`auth_failed`); on failure the window is **not**
     advanced, so one forged frame cannot burn a legitimate sequence number;
  6. only then `replayWindow.markSeen(seq)` and dispatch.
- **Pipelining**: at most 8 frames in flight per direction. The outbound queue is an
  `ArrayBlockingQueue(8)`: `send` returns `Err("queue_full")` when full instead of blocking.
  The inbound dispatch queue is also 8 deep; when it is full, the reader stops reading (TCP
  back-pressure) rather than dropping data. Pings are dropped when the queue is full so control
  traffic can never starve data.
- **Payload cap**: `DATA` plaintext ≤ `MAX_PAYLOAD_BYTES - HEADER_BYTES - NONCE_BYTES -
TAG_BYTES` (65,497 bytes). The sync layer caps a whole envelope at 60 KiB to leave headroom.

### 2.8 Timeouts, keep-alive, limits

| Timer | Default | Starts | Fires when | Error |
|---|---|---|---|---|
| connect | 5 s | dialer start | `Socket.connect` does not return | `connect_timeout` |
| handshake | 10 s | accept/connect | no valid hello and no derived keys yet | `handshake_timeout` |
| idle | 30 s | last authenticated frame (either direction) | nothing authenticated received | `idle_timeout` |

- A watchdog thread ticks every `max(50 ms, min(1 s, handshakeMs / 4))`; tests inject short
  timeouts and get a fast tick without sleeping 30 s.
- While `ESTABLISHED` or `AWAITING_SAS`, the sender queues a `PING` when nothing else was sent
  for `pingIntervalMs` (10 s). Pings count as authenticated traffic for the idle timer. A peer
  that stops answering pings is closed after 30 s.
- All socket reads use `soTimeout` equal to the remaining phase deadline (bounded by 1 s slices)
  so `close()` always unblocks the reader promptly.
- `tcpNoDelay = true`; `soTimeout` on accept is the handshake deadline.

### 2.9 Thread model and cancellation

- **One reader thread** per instance: accept/connect, send our hello, read the peer hello,
  derive/verify keys, then loop reading frames until closed. Owns the handshake writes because
  nothing else may write before keys exist.
- **One single-thread executor** for sends. All sealing and writes happen on it, so sequence
  allocation has a single writer and frames cannot interleave. `send` only enqueues.
- **One scheduled watchdog** thread (shared per transport) for the three timers.
- **One serialised callback executor** (the Android layer passes `mainExecutor`) so `onState`,
  `onSas`, `onEstablished`, `onFrame` and the terminal event arrive in order. Android callbacks
  check `isGone()` before touching views.
- `close()` is idempotent and safe from any thread (including callbacks): atomically move to
  `CLOSING`, close the socket (unblocks reads/writes), poison both queues, shut the executors
  down, interrupt the reader, wait ≤ 500 ms for threads, then emit the single terminal event.
  A close during handshake sends nothing; a close after `ESTABLISHED` closes the TCP stream
  without a goodbye frame (the peer sees EOF → `peer_closed`).
- Ephemeral private keys are only held by the transport instance and are cleared in `close()`.

### 2.10 Error taxonomy

`sealed class LanError(val code: String, val message: String, val terminal: Boolean)`; `code` is
the stable contract used by tests and by UI copy. Terminal errors close the link; the returned
`Outcome.Err` codes from `send` are not errors of the link.

| Group | Codes |
|---|---|
| Setup | `config_invalid`, `no_network`, `bind_failed`, `peer_unknown`, `keystore_unavailable` |
| Connect | `connect_failed`, `connect_timeout`, `peer_closed` |
| Handshake | `handshake_timeout`, `hello_invalid`, `version_unsupported`, `role_conflict`, `peer_key_invalid`, `key_changed`, `mac_failed` |
| SAS | `sas_rejected`, `sas_timeout` |
| Frames | `frame_invalid`, `frame_too_large`, `direction_mismatch`, `auth_failed`, `replay`, `seq_exhausted`, `idle_timeout` |
| Local | `queue_full` (send), `not_established` (send), `payload_too_large` (send), `io_error`, `closed` |

`key_changed` is emitted when a PAIR hello arrives for a device id whose stored public key
differs; the UI must re-verify the SAS and replace the peer keys rather than trust the new key
silently (§3.6).

### 2.11 In-process loopback test contract

`LanTransportLoopbackTest` (JVM, no emulator, no external network) starts two endpoints on
`127.0.0.1` with `ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))`. Pattern:

```kotlin
val a = LanTransport(config(role = A, peerHost = null), keysA, eventsA, directExecutor)
val bound = a.start(0).valueOrNull() ?: error("listener did not bind")
val b = LanTransport(config(role = B, peerHost = "127.0.0.1", peerPort = bound), keysB, eventsB, directExecutor)
b.start()
awaitSas(a, 5_000); awaitSas(b, 5_000)
assertEquals(sasA, sasB)
a.confirmSas(); b.confirmSas()
awaitEstablished(a); awaitEstablished(b)
repeat(5) { a.send(LanFrame.Data("a-$it".toByteArray())) }
assertEquals(listOf("a-0", "a-1", "a-2", "a-3", "a-4"), receivedByB)
```

The test class pins, with 5 s latches and daemon threads:

1. PAIR handshake completes on both sides; both SAS values are equal, 6 digits, and both sides
   persist the same `(deviceId, publicKey)` pair for the other.
2. `ESTABLISHED` requires both confirmations; one confirmation alone does not advance the state.
3. Reject on one side closes both links with `sas_rejected`; nothing is persisted.
4. Five `DATA` frames in each direction arrive exactly once, in order, byte-identical; the last
   sequence number is 4; a `PING` is never delivered to `onFrame`.
5. RESUME flow between the persisted pair: no `onSas`, data flows both ways.
6. A wrong resume MAC fails with `mac_failed`; an unknown device id fails with `peer_unknown`; a
   PAIR hello with a different key for a known device id reports `key_changed`.
7. `close()` is idempotent and both reader and sender threads terminate within 1 s; no callback
   is delivered after the terminal event.

`LanTransportTest` uses the `LanSocketFactory` seam and a scripted socket to cover, without real
timing: replayed frame → `replay` (and the following legitimate frame is still accepted);
one-bit ciphertext flip → `auth_failed` and the window does not advance; declared length 65,537 →
`frame_too_large` rejected before allocation; wrong direction byte → `direction_mismatch`;
9th queued frame → `Err("queue_full")`; handshake and idle timeouts with 200 ms/300 ms injected
values; `bind_failed` on a port already bound.

`LanHandshakeTest` covers the pure parts: record encode/decode strictness (magic, length,
trailing bytes, role, nonce size, off-curve key), nonce ordering in the salt, `deriveSession`
symmetry and its compatibility with `deriveKeys`, transcript determinism and SAS sensitivity to
every transcript field.

### 2.12 Security notes

- The LAN is hostile; SAS is the only human check. Never skip or auto-confirm it, and never log
  or screenshot the digits (§4 privacy).
- Bind to the Wi-Fi address, not all interfaces; the phone may also be on cellular.
- Reject packets that do not authenticate before touching the replay window.
- Cap everything before allocation: hello 512 B, frame 64 KiB, envelope 60 KiB, dispatch/queue 8.
- No discovery: the joiner types the 8-character code. An optional UDP beacon stays out of scope.

---

## 3. Peer persistence

### 3.1 Schema v7 (`data/Db.kt`, after the domain v6 wave)

Migration slot and coordination: [A_SCHEMA_DOMAIN.md](A_SCHEMA_DOMAIN.md) owns the v6 domain wave
(`VERSION = 6`, `TABLES` 16 → 34, export 20 → 33 keys) and explicitly defers the `peers` table to
the pairing phase with its own migration/export/wipe wiring. This section is therefore a **v7**
change that lands after that commit: `VERSION = 7`, `TABLES` 34 → 36, export keys 33 → 35. The
v6 assertions stay exactly as shipped until then; the v7 change only bumps the version pin
(6 → 7) and appends the two tables, never weakens a pin to a range. The pairing batch must not
edit `data/Db.kt`, `data/Repositories.kt` or `App.kt` while v6 is in flight, and must not add
anything to `AppDb.TABLES`/`exportData()` for pairing until the v6 tree is green.

Two additive, idempotent tables, added to `AppDb.TABLES` by the v7 change:

```sql
CREATE TABLE IF NOT EXISTS peers(
    device_id           TEXT PRIMARY KEY,          -- peer install id (UUID)
    public_key          TEXT NOT NULL,             -- base64(X.509 SPKI) verified at pairing
    self_role           TEXT NOT NULL,             -- 'A' or 'B' for this pair
    label               TEXT NOT NULL DEFAULT '',  -- FieldCipher(user label)
    last_seen           INTEGER NOT NULL DEFAULT 0,
    sas_verified_at     INTEGER,                   -- NULL until the humans compared the code
    keys_wrapped        TEXT NOT NULL,             -- TokenCipher(peer alias) over the key JSON
    key_generation      INTEGER NOT NULL DEFAULT 1,
    sync_pulled_lamport INTEGER NOT NULL DEFAULT 0,
    sync_pulled_device  TEXT NOT NULL DEFAULT '',
    sync_pushed_lamport INTEGER NOT NULL DEFAULT 0,
    sync_pushed_device  TEXT NOT NULL DEFAULT '',
    last_sync_at        INTEGER,
    last_sync_status    TEXT NOT NULL DEFAULT '',  -- ok|offline|auth|conflict|error:<code>
    created_at          INTEGER NOT NULL);

CREATE TABLE IF NOT EXISTS sync_events(
    id          TEXT NOT NULL,
    device_id   TEXT NOT NULL,                     -- origin device
    entity      TEXT NOT NULL,
    op          TEXT NOT NULL,                     -- upsert|delete
    payload     TEXT NOT NULL,                     -- FieldCipher(JSON object text)
    lamport     INTEGER NOT NULL,
    deleted     INTEGER NOT NULL DEFAULT 0,
    created_at  INTEGER NOT NULL,
    PRIMARY KEY(id, device_id));
CREATE INDEX IF NOT EXISTS idx_sync_events_order  ON sync_events(lamport, device_id);
CREATE INDEX IF NOT EXISTS idx_sync_events_entity ON sync_events(entity, id);
```

Rationale:

- The pair's transport keys live on the `peers` row so one delete removes the credential and its
  audit metadata together; the row is the pairing record, not a hidden key file.
- Cursors are columns, not a third table: one row per peer, one transaction, one export key.
  Composite cursors `(lamport, deviceId)` are required because the merge order is
  `(lamport, tombstone, deviceId)`; a bare lamport would skip events that tie.
- `sync_events.payload` is **FieldCipher-encrypted at rest** even though it travels as plaintext
  inside the encrypted tunnel. Without this, decrypted user text would sit unencrypted in SQLite
  and bypass the `FieldCipher` rule. DAO reads decrypt before merge/export; DAO writes encrypt.
  The export therefore carries plaintext payloads, exactly like every other encrypted column.
- `sync_events` is the local append-only log; tombstones stay so a delete can win later.

Migration follows the existing pattern inside that v7 change: `if (oldVersion < 7)
createV7Schema(db)` in `onUpgrade`, `createV7Schema(db)` in `onDowngrade` and `createSchema`, all
`IF NOT EXISTS`, no drops/renames. The v6 block stays exactly as shipped; v7 only appends.

### 3.2 DAO and repository API

`PeerDao` and `SyncEventDao` live in `data/Db.kt` next to the other DAOs (repository playbook).
`Repositories` exposes them and a small façade (all of it lands in the v7 change; Phase 2 keeps the
transport/UI seam — the `PeerDirectory`/`SyncController`/`PairingEnvironment` interfaces the
transport batch introduces in `pairing/PeerDirectory.kt` — on in-memory implementations so the
transport is testable before persistence exists):

```kotlin
data class Peer(/* row fields above, keys object excluded from the model by default */)
data class SyncCursor(val lamport: Long, val deviceId: String)

val peers = PeerDao(db)
val syncEvents = SyncEventDao(db)

fun peer(): Peer?                                   // v1 supports one paired device
fun savePeer(peer: Peer, rootKeys: SessionKeys): Outcome<Unit>  // wraps keys first
fun markPeerVerified(deviceId: String, atMs: Long)
fun touchPeer(deviceId: String, atMs: Long)
fun relabelPeer(deviceId: String, label: String)
fun unpair(deviceId: String)                        // row + keys + cursors; keeps content
fun setSyncCursor(deviceId: String, pulled: SyncCursor?, pushed: SyncCursor?, status: String)
fun appendSyncEvent(event: SyncEvent): Outcome<Unit>
fun localEvents(ids: Collection<String>): List<SyncEvent>
fun eventsAfter(cursor: SyncCursor, limit: Int): List<SyncEvent>
fun applyMerged(result: MergeResult): Outcome<Unit>  // one DB transaction + appliers
```

All plain-JVM logic stays in `pairing/` (`SyncMerge`, `SyncWire`, `SyncEntities`); the DAO only
does SQL. `Peer` never exposes the wrapped key blob to callers; `PeerKeyVault` is the only reader.

### 3.3 Key wrapping

- Extend `core/TokenCipher.kt` with a third alias `pairspace.peer.v1` and
  `encryptPeer/decryptPeer`, and add the alias to `deleteKeys()` so the existing wipe step
  destroys it. The peer key JSON is
  `{"v":1,"a2b":"<b64>","b2a":"<b64>","confirm":"<b64>"}` (96 bytes of material).
- `core/PeerKeyVault.kt` (Android-only, v7 change) implements the transport's `LanKeySource`:
  load the peer row, unwrap, reject anything that is not `enc:v1:`-prefixed (Keystore
  unavailable => pairing fails with `keystore_unavailable` rather than storing plaintext keys),
  and wipe on unpair. Phase 2/loopback tests use the transport batch's in-memory
  `FakeLanKeySource` (or a test-local fake of the same interface) instead.
- Per-install `deviceId` is a UUID created lazily in `SettingsStore` (`sync_device_id`); it is
  not the user id, so pairing is device-scoped and survives account switches on the same install.
- Peer labels are user-authored text: `FieldCipher.encrypt` on write, decrypt in
  `PeersActivity`/export. An empty label renders as "Partner's phone".

### 3.4 Export policy — public keys only

`Repositories.exportData()` gains two top-level keys in the v7 change, on top of the v6 baseline
(33 → 35):

```json
"peers": [{
  "deviceId": "...", "publicKey": "<base64 X.509>", "selfRole": "A",
  "label": "Sam's phone", "lastSeen": 1730000000000,
  "sasVerifiedAt": 1729999999000, "keyGeneration": 1, "createdAt": 1729999999000
}],
"syncEvents": [{
  "id": "...", "entity": "chat.message", "op": "upsert",
  "payload": { "...": "decrypted JSON object" },
  "lamport": 42, "deviceId": "...", "deleted": false, "createdAt": 1730000000000
}]
```

Rules: transport keys (`keys_wrapped`, `a2b`, `b2a`, `confirm`), the local device id and all
cursors are **never** exported. The peer public key is public by definition and is included so
the export stays portable. A contract test asserts the serialized export has no `keys_wrapped`,
no `a2b`/`b2a`/`confirm` and no `syncToken`.

### 3.5 Wipe policy

`App.wipeAllData()` already runs `db.wipe()` (which deletes every `TABLES` entry; the v7 change
adds `peers` and `sync_events` to that list), `settings.clearAll()` (device id, lamport, sync
URLs/tokens), `TokenCipher.deleteKeys()` (now also the peer alias) and `db.deleteDatabaseFiles()`.
Additions in the v7 change:

1. `App` closes every live transport/coordinator before the database step
   (`runCatching { sync.close() }`), so no thread keeps a key or socket after delete-all.
2. `TokenCipher.deleteKeys()` covers `pairspace.peer.v1`; the in-memory key cache is cleared
   with it.
3. `PeerKeyVault` registers itself with the wipe path only through `TokenCipher` + the table, so
   there is no extra alias to forget.
4. Contract pins grow in the same v7 change: `ExportDeleteContractTest` (36 tables, 35 export
   keys, version 7) and the peers-export assertion above; all other v6 assertions stay exactly as
   shipped. `outbox` remains the only documented export exclusion.

### 3.6 Revocation and key change

- **Unpair (this phone):** close the link, delete the `peers` row (keys and cursors go with it),
  keep the shared content on the device. If the peer still tries to connect, this side answers
  `peer_unknown`; the peer's UI says the pairing was removed.
- **Unpair (other phone):** this phone keeps its row, but the next RESUME MAC fails
  (`mac_failed`) or the peer is gone (`peer_closed`); `PeersActivity` offers "Pair again".
- **Key change:** a PAIR hello for a known `device_id` whose `public_key` differs must not
  overwrite silently. The transport emits `key_changed`, the UI shows "This phone was paired
  before with a different key. Compare the code again." and the new keys replace the old ones
  only after a fresh SAS confirmation (`key_generation + 1`).
- **Re-pair:** wipe the old wrapped keys, run PAIR again, store the new root keys and reset both
  cursors (events stay in `sync_events`, so nothing is lost).

---

## 4. Pairing UI and peer management

### 4.1 `features/pairing/PairingActivity`

`BaseActivity`, `exported="false"`, `ScreenCaptureGuard.install(this)` in `onResume` (SAS digits
are private), palette tokens only, no hardcoded colours, touch targets ≥ 48 dp, state saved in
`onSaveInstanceState`. Threading: transport callbacks arrive on the main executor; sockets and
key wrapping run on transport/`App.io` threads, never on the UI thread.

Screens, driven by a pure `features/pairing/PairingFlow.kt` state machine (JVM-testable, no
Android imports):

| Step | Content | Actions |
|---|---|---|
| `Choose` | explanatory copy, both paths visible | "Show my code" / "Enter a code" |
| `Hosting(code, address)` | 8-character code (`PairingCode.encode`), `address` = Wi-Fi IPv4 + default port, hint to keep this screen open, Cancel | transport is already listening |
| `Joining(input)` | 8-character field, inline validation via `PairingCode.normalize`/`decode`, subnet warning when the decoded host is outside the local subnet (local IPv4 + link netmask), Connect | "Connect" |
| `Connecting` | "Waiting for the other phone…", Cancel, elapsed hint | — |
| `SasCompare(digits)` | both codes shown as "123 456", copy "Both phones must show the same six digits", mismatch guidance | "They match" (confirm), "They don't match" (reject) |
| `Paired(label)` | success, peer label editor, "Done" → `PeersActivity` | label save |
| `Failed(code)` | code-specific copy, "Try again" (regenerate ephemeral keys) | — |

Rules:

- The inviter generates an ephemeral P-256 pair **before** showing the code and drops it on exit;
  the code stays valid while the activity is visible.
- The joiner checks the decoded IPv4 against the device's own Wi-Fi subnet (address + link
  netmask) and shows a warning; it still allows the attempt — the warning is advisory, never a
  hard block based on a guess.
- `confirmSas()` is only enabled in `SasCompare`; rejection is immediate and irreversible.
- `onStop` closes the transport (no background pairing); rotation restarts the flow but keeps the
  displayed code (the handshake state itself is not retained — documented tradeoff that keeps
  the transport thread out of the activity lifecycle).
- Copy: singular/plural correct, no epoch-0 timestamps, no blame language; errors map from
  `LanError.code` via a pure `copyFor(code)` function so no raw exception text reaches the UI.

### 4.2 `features/pairing/PeersActivity`

List of paired devices (v1: zero or one), each with:

- label, short device id, verification state ("Verified on 12 Nov" / "Not verified yet" if the
  row exists mid-flow) and status ("Ready", "Sync paused", "Key changed — pair again");
- last sync: `TimeFmt.relative(lastSyncAt)` or "Never" when `lastSyncAt <= 0` (never epoch-0);
  last status mapped to copy (`ok`, `offline`, `auth`, `conflict`, `error:<code>`);
- primary "Sync now" (single-flight, disabled while running, always manual-safe), secondary
  "Unpair" behind `ui.confirm` (`"Unpair"`, body "Shared content stays on this phone.").

Behaviours:

- Refresh on `onResume` from `app.io`; no polling.
- "Pair a new phone" opens `PairingActivity`; disabled while a peer exists (unpair first) with a
  short explanation — v1 is a single-partner design even though the schema is keyed per device.
- Conflict banner: "1 change needs your choice" → dialog with "Keep this phone's version" /
  "Use the partner's version" (write a new event at `lamport = max + 1`, so the choice wins);
  the losing version remains in `sync_events` until the next pull recomputes the conflict.
- Revoked/changed key rows are shown with a warning colour from the palette and a "Pair again"
  action, never silently updated.
- Empty state: "No phones paired yet" plus the pairing call to action.
- Screen capture guard installed in `onResume`; the dialog copy is never logged.

### 4.3 Manifest, theme, settings entry

- Manifest: two activities, both `android:exported="false"`:
  `.features.pairing.PairingActivity`, `.features.pairing.PeersActivity`. `ManifestContractTest`
  grows by exactly **+2 activities** over whatever its pin is when this lands (33 on the
  pre-roadmap baseline; 45 after the roadmap phase-1 screens from A_SCHEMA_DOMAIN land, so expect 47 then —
  always the exact tree value, never a range). Permissions stay exactly 9 (LAN needs no new one).
  Receivers are unchanged by this design (A's v6 wave may already have raised that pin to 6 with
  `CapsuleUnlockReceiver`; this design adds none) and services/providers stay 0.
- Settings: a "Paired devices" row in the Providers card
  (`SettingsActivity` → `PeersActivity`); `ProviderSettingsActivity` gains a "Remote sync"
  section (enable toggle, HTTPS base URL, token) that is off by default.
- Strings live in `res/values/strings.xml`; no literal user-facing text beyond the existing
  pattern.

---

## 5. Sync integration

### 5.1 Entity matrix

The allowlist is deliberately explicit. "Implemented" rows are backed by storage in the tree
today or by the v6 roadmap tables from [A_SCHEMA_DOMAIN.md](A_SCHEMA_DOMAIN.md); "beta" rows read
the `pairspace_beta` store; "reserved" names are normative (the `pairing/SyncAdapters.kt` entity
names in A_SCHEMA_DOMAIN wave 6) but have no producer or applier yet, so they stay out of the
allowlist until their adapter lands. Adding one is a deliberate change with its own payload
schema and test.

| Entity key | Source of truth | Row id | Syncs | Payload (plaintext inside the tunnel) |
|---|---|---|---|---|
| `chat.message` | `messages` | message id | yes | threadId, senderId, kind, text, createdAt, readAt, state |
| `chat.read` | `messages` | message id | yes | readAt (separate event so receipts do not race text) |
| `checkin` | `checkins` | `date/userId` | yes | date, userId, value, createdAt |
| `location.point` | `locations` | point id | yes, `shared = 1` only | lat, lon, accuracy, battery, activity, createdAt |
| `story.post` | `stories` | story id | yes | text, backgroundIndex, authorId, createdAt, expiresAt (photo omitted, §5.2) |
| `story.reaction` | `stories` | story id | yes | reaction |
| `pin.status` | `pinned_status` | `current` | yes | text, storyId, updatedAt |
| `cycle.sharing` | `cycle_meta` | `current` | yes, **flag only** | sharingPaused, updatedAt |
| `lists.item` | `pairspace_beta` (`lists`) | `listId/itemId` | yes | listId, itemId, title, checked, createdAt, plus delete tombstone |
| `gift` | `gifts` (v6) | gift id | only `visibility = SHARED`, and only through `GiftVault.syncable()` | title, state, visibility, dates, note; `PRIVATE` rows never leave the device |
| `watch_event` | `watch_events` (v6) | event id | when the adapter lands | partyId, seq, atMs, actorId, kind, positionMs, payload (the log is already `SyncEvent`-shaped) |
| `song` | `songs` (v6) | local date | when the adapter lands | date, title/artist/rendition metadata |
| `journey_step` | `journey_steps` (v6) | step id | when the adapter lands | journeyId, step order, prompt/note, state |
| `album_item` | `albums` / `album_items` (v6) | item id | metadata only, when the adapter lands | albumId, itemId, caption, kind; media bytes and file paths never |
| `capsule_meta` | `capsules` (v6) | capsule id | metadata only, when the adapter lands | title, unlockDate, openedAt; **never** the letter or the media |
| `pet_state` | `pet_state` / `pet_events` (v6) | pet id | reserved: table exists, A's wave-6 adapter list does not include pet yet, so it must be added to `SyncAdapters` explicitly | state fields; no event log spam |
| `canvas.post` | `pairspace_canvas` prefs + `filesDir/doodles` (v1.1) | doodle id, hash-idempotent | metadata event `upsert`; the image bytes travel as transport-only 16 KiB chunks (≤32, 512 KiB cap) | id, kind, senderId, size, mime, sha256, dimensions; never a file path — see `docs/design/H_WIDGET_WRAPPED.md` §3 |

Never synced, ever (enforced by `SyncEntities`, not by convention):

- `gift` rows whose `visibility = PRIVATE` (the private vault) and every private gift field;
  `GiftVault.syncable()` is the only producer of gift events;
- `cycle.flow`, `cycle.symptoms`, `cycle.notes`, and the cycle timing columns
  (`lastStart`, `periodEnd`, `cycleLength`, `periodLength`) — only `cycle.sharing` crosses;
- capsule content before unlock: the letter and media of `capsules` never sync at all in v1;
  `capsule_meta` is reserved and, per A_SCHEMA_DOMAIN wave 6, may only ever carry
  `title`/`unlockDate`/`openedAt` once both devices can enforce the same date lock;
- `app.prefs`, `app.lock`, `app.token`, `peer.keys`, `user.credentials`, `diagnostics`,
  `media.blob`, photo/story/album/capsule file paths, `inbox` (local notifications), `outbox`;
- beta modules `money`, `chores`, `decks`, `lovelang`, `games` — not in the allowlist (only the
  grocery `lists` module crosses, as `lists.item`).

`SyncEntities` also enforces a per-entity schema: unknown keys are rejected, payload size ≤ 32 KiB,
ids ≤ 128 characters, `entity` must be allowlisted. A batch containing a known-but-forbidden
entity is rejected wholesale (it signals a privacy bug); a batch containing an unknown, newer
entity is skipped and counted ("N items from a newer version were ignored").

### 5.2 Event production, payloads and media

- Every allowlisted repository mutation appends a `SyncEvent` in the same transaction: the
  recorder lives behind `Repositories` so UI code cannot forget it (Phase 3 wires each method:
  `sendMessage`, `markThreadRead`, `checkInToday`, `recordLocation`, `postStory`,
  `reactToStory`, `pinStatus`/`unpinStatus`, `setCycleSharingPaused`, `ListsStore.saveItems`).
  The v6 roadmap tables (`gift`, `watch_event`, `song`, `journey_step`, `album_item`,
  `capsule_meta`) get their producers from A_SCHEMA_DOMAIN wave 6 (`pairing/SyncAdapters.kt`);
  `GiftVault.syncable()` is the only gift producer and `capsules` contributes metadata only.
- Payloads carry **plaintext** field values because they are encrypted in transit/at the
  transport layer. They are never stored plaintext: `sync_events.payload` is FieldCipher-wrapped
  (§3.1). The event log is the only place a decrypted copy exists on disk, and it is encrypted.
- Photos and file paths never sync. `story.post` omits `photoUri`; the receiver stores `null` and
  renders a "Photo not on this device" placeholder. Media transfer needs its own design (size,
  hashing, resumability) and is out of scope here.
- `location.point` syncs only points with `shared = 1`; the local history limit (200) stays, and
  the push window is the last 24 h or the last 500 points, whichever is smaller.
- Deletes are tombstones (`deleted = true`), so an unfavourite/unpin/uncheck wins over an older
  live event and is not resurrected by a retry.
- Lamport allocation: a cached counter initialised to `max(prefs, SELECT MAX(lamport))`, ticked
  under the recorder's lock and persisted with `commit()` (rare, correctness over speed);
  `observeRemote()` raises it past every lamport seen in a pull so local writes always beat what
  was just merged.

### 5.3 Cursor and merge

- Pull cursor = `(lamport, deviceId)` after the newest event applied; push cursor = the newest
  event pushed. Both are stored on the `peers` row and updated in the *same transaction* as the
  applied events, so a crash cannot skip or replay a page.
- Merge reuses `SyncMerge.merge(localVersionsOf(ids), remoteEvents)` and then
  `applyMerged()`:
  1. winners are applied through the normal repository methods (so FieldCipher and side effects
     happen exactly as for local writes);
  2. `MergeResult.conflicts` (same lamport, both live, different content) are surfaced to the UI
     — the deterministic winner by device id is already applied, the pair is reported;
  3. replays are no-ops because `SyncMerge` keys on `(id, deviceId)`.
- Conflict policy: last-writer-wins with tombstones winning ties, plus a visible "two versions"
  report. Nothing is silently overwritten without a surface. Manual resolution writes a fresh
  event at `max(lamport) + 1`, so the human choice is the newest write.
- Server-side order must be `(lamport ASC, deviceId ASC)`; a peer that returns a different order
  is still mergeable (the merge is order-independent) but the cursor would be wrong, so the
  response is rejected with `bad_cursor` if it reports a cursor behind the newest event in the
  batch.

### 5.4 Trigger policy

- **Foreground only.** `MainActivity.onStart` and `PeersActivity.onStart` notify
  `SyncCoordinator.onForeground()`; `onStop` notifies `onBackground()` and cancels in-flight
  work. No alarm, job, service, broadcast receiver or boot resync is involved.
- **App lock.** No sync while the app is locked (`AppLock` state); sync resumes on unlock.
- **Wi-Fi / subnet.** LAN sync requires an active Wi-Fi network and an IPv4 address; the peer is
  reachable only when the two addresses are in the same IPv4 subnet (derived from the local
  address and the link netmask; advisory check, plus the pairing-code check in §4.1). If Wi-Fi
  is unavailable or the peer is on another subnet, the sync run
  ends with `offline` and the UI says "Connect both phones to the same Wi-Fi".
- **Debounce / backoff.** Automatic runs are debounced to one per peer per 30 s; after a failure
  automatic retries back off to 1 minute. Manual "Sync now" always runs (single-flight).
- **Manual fallback.** "Sync now" in `PeersActivity` is the always-available path; last-sync and
  last-status are visible there, and the row explains what to fix (`offline`, `auth`,
  `key_changed`).
- **Remote path.** If LAN is unavailable and remote sync is configured and enabled, the same
  `SyncEngine` run uses the HTTPS link; otherwise the run is offline.

### 5.5 Engine and link seam

```kotlin
interface SyncLink {
    val kind: LinkKind                  // LAN | REMOTE
    fun roundTrip(request: SyncEnvelope, timeoutMs: Int): Outcome<SyncEnvelope>
}

class SyncEngine(private val store: SyncStore, private val entities: SyncEntities) {
    fun preparePush(peer: Peer): Outcome<SyncEnvelope>
    fun applyPull(peer: Peer, response: SyncEnvelope): Outcome<SyncApplyResult>
}
```

`LanSyncLink` wraps a `LanTransport` (`send(LanFrame.Data(envelope))`, matching response by the
envelope's `requestId`), `HttpSyncLink` wraps `HttpSyncProvider` (§6). `SyncEnvelope` is the JSON
object in §6.2 and `SyncWire.encode/decode` is its only reader/writer, so the LAN and HTTPS paths
share one codec. `SyncCoordinator` owns the foreground state, single-flight per peer, the
LAN-then-remote choice, cursor/status writes and the conflict list it hands to the UI. Keeping
`SyncEngine` free of sockets and HTTP is what makes the merge rules JVM-testable and lets the
same engine power both transports.

---

## 6. Remote HTTPS contract

Optional, operator-hosted, disabled by default. The app ships **no** default endpoint and no
certificate; `BuildConfig.DEFAULT_API_BASE_URL` is not reused, so an existing location-backend
configuration never silently turns sync on.

### 6.1 Configuration and auth

`SettingsStore` additions (all in `pairspace_settings`, wiped by `clearAll()`). They are wired in
the Phase 3 v7 change so no shared data file is edited while the v6 domain wave is in flight;
Phase 2's `HttpSyncProvider` takes the same five values through a small `RemoteSyncConfig`
parameter instead, which keeps the provider and its loopback test compiling before the settings
fields exist:

```kotlin
var syncRemoteEnabled: Boolean          // default false
var syncBaseUrl: String                 // must start with https://; blank = unconfigured
var syncToken: String                   // TokenCipher at rest, like backendToken
var syncDeviceId: String                // lazy UUID, per install
var syncLamport: Long                   // persisted counter, see §5.2
```

`HttpSyncProvider.isConfigured()` = `syncRemoteEnabled && syncBaseUrl.startsWith("https://") &&
syncToken.isNotBlank()`. Auth is `Authorization: Bearer <syncToken>`; `HttpJson` already refuses
redirects and refuses plain HTTP for non-loopback hosts, and `RemoteProviders.kt` gains a
`requestText(...)` overload that sends a prebuilt body string (no `org.json` on the request
path) plus a `HttpSyncProvider` class. `NSC` stays exactly as it is: HTTPS everywhere, cleartext
only for `10.0.2.2`/`localhost`/`127.0.0.1` (tests), no trust anchors, no debug overrides.

### 6.2 Endpoints and envelope

| Method | Path | Purpose |
|---|---|---|
| `POST` | `/v1/sync/push/` | upload local events newer than the push cursor |
| `POST` | `/v1/sync/pull/` | download peer events newer than the pull cursor |
| `GET` | `/v1/sync/health/` | configuration test from Provider settings |

Push request:

```json
{
  "v": 1,
  "deviceId": "b9d3…",
  "peerDeviceId": "6f1a…",
  "requestId": "9f0c…",
  "batchId": "1a2b…",
  "pushedThrough": {"lamport": 41, "deviceId": "b9d3…"},
  "events": [{
    "id": "…", "entity": "chat.message", "op": "upsert",
    "payload": {"text": "…", "createdAt": 1730000000000},
    "lamport": 42, "deviceId": "b9d3…", "deleted": false
  }]
}
```

Push response / pull request / pull response:

```json
{"v":1,"ok":true,"accepted":12,"pushedThrough":{"lamport":54,"deviceId":"b9d3…"},"serverTime":1730000001000}

{"v":1,"deviceId":"b9d3…","peerDeviceId":"6f1a…","requestId":"…",
 "since":{"lamport":54,"deviceId":"b9d3…"},"limit":200}

{"v":1,"ok":true,"events":[…],"since":{"lamport":79,"deviceId":"6f1a…"},
 "hasMore":false,"serverTime":1730000002000}
```

- The envelope names are the same ones `SyncWire` encodes/decodes and the same ones §5 uses
  between devices, so the server sees exactly what a LAN peer would see.
- Codes: `400 bad_request`, `401/403 auth`, `409 bad_cursor`, `413 too_large`, `429
  rate_limited`, `5xx retryable`; the provider maps them to `Outcome.Err` codes
  (`auth`, `bad_cursor`, `too_large`, `rate_limited`, `http_<code>`) and never fabricates
  success.
- Limits: ≤ 500 events per request, request ≤ 256 KiB, response ≤ 512 KiB, per-event payload
  ≤ 32 KiB, timeouts 10 s connect/read.
- Idempotency: the server dedups by `(event.id, event.deviceId)`; `batchId` identifies one push
  attempt group so a retry after a timeout cannot duplicate. Cursor advances only from the
  server's `pushedThrough`/`since` acknowledgement, never from optimistic local state.

### 6.3 Errors, retries and merge reuse

- Retries are foreground-only, at most 3 attempts per run with 1 s/4 s/16 s backoff; every
  attempt reuses the same `batchId`. TLS/redirect/4xx-other failures are terminal for that run.
- Pull applies through the same `applyPull`/`SyncMerge` path as LAN, in one DB transaction with
  the cursor; a partially downloaded page is never half-applied.
- The server is a dumb transport for the events: it may be a small self-hosted service. It must
  not be required for LAN sync to work, and the app remains fully functional with remote sync
  unconfigured.

### 6.4 Offline/mock testability

`RemoteSyncContractTest` (JVM, no external network) reuses the `OneShotServer` pattern from
`HttpJsonContractTest`: a `ServerSocket(0, 1, 127.0.0.1)` that records the request line, headers
and body and answers with a canned envelope. It pins:

- blank/plain-HTTP/non-HTTPS config is `unconfigured`/`tls_required` before any socket call;
- push path, method, bearer header and exact body produced by `SyncWire.encode`;
- pull cursor and limit serialization, and `hasMore` handling across two pages;
- error mapping for 401/409/413/429/5xx;
- a malformed or oversized response is rejected (`bad_response`) without applying anything;
- no request is made when remote sync is disabled even if URL and token are set.

Because the provider's request/response handling is pure `SyncWire` plus the string-based
`HttpJson.requestText`, this test runs on plain JVM even though `unitTests.isReturnDefaultValues
= true` makes Android's `org.json` unusable in tests. `org.json` stays in Android-only code that
already uses it (export, existing providers) and never on the sync wire path.

### 6.5 Network security statement

`res/xml/network_security_config.xml` is not touched by this design. The remote endpoint is
HTTPS-only (`https://` enforced twice: config check + `HttpJson` cleartext guard), redirects are
not followed, and no trust anchor or pin is added. The LAN transport is raw TCP and does not
consult the HTTP network-security configuration; its protection is the E2E AES-GCM layer plus
the SAS.

---

## 7. Delivery order, file plan and contracts

### 7.1 Phase 2 must land before Phase 3 UI (and before the v7 schema change)

Coordination: [A_SCHEMA_DOMAIN.md](A_SCHEMA_DOMAIN.md) owns the v6 domain wave (`VERSION = 6`,
34 tables, 33 export keys) and this design's `peers`/`sync_events` are a **v7** change that lands
after that commit. Phase 2 of this design changes no schema and does not touch `data/Db.kt`,
`data/Repositories.kt` or `App.kt`; a pairing branch that adds anything to `AppDb.TABLES` or
`exportData()` before the v6 tree is green is out of order and must be reverted.

Phase 2 (transport, engine, remote client — no new screens, no schema change, manifest unchanged):

- `pairing/LanHandshake.kt`, `pairing/LanTransport.kt`, `pairing/LanKeys.kt`,
  `pairing/LanAddress.kt`;
- `pairing/SyncWire.kt`, `pairing/SyncEntities.kt`, `pairing/SyncEngine.kt`,
  `pairing/SyncCoordinator.kt` (engine-only for now);
- transport key persistence runs through the `LanKeySource` seam with the transport batch's
  in-memory implementations (`PeerDirectory.kt`); the persistent `PeerKeyVault` and the
  `TokenCipher` peer alias land with v7;
- `HttpJson.requestText` + `HttpSyncProvider` (inside `RemoteProviders.kt`, configured with
  `RemoteSyncConfig`, no `SettingsStore` change);
- transport/engine/remote tests from §7.3; `PROJECT_INDEX.md`/`CHANGELOG.md` notes.

Phase 3 must not start until:

1. `LanTransportLoopbackTest` + `LanTransportTest` + `LanHandshakeTest` pass;
2. `SyncWireTest`/`SyncEngineTest`/`SyncEntitiesTest` prove the allowlist, forbidden entities,
   cursor-in-transaction and conflict reporting;
3. `RemoteSyncContractTest` passes and remote sync is disabled by default;
4. the v6 domain change is committed and its suite is green with 34 tables / 33 export keys.

Phase 3 then lands in two steps:

- **Data (v7):** `peers` + `sync_events`, `PeerDao`/`SyncEventDao`, the `Repositories` façade,
  `peers`/`syncEvents` export blocks, `TokenCipher` peer alias + `PeerKeyVault`, the
  `PeerDirectory`/`PairingEnvironment` install and the wipe close/wiring. Pins become version 7,
  36 tables and 35 export keys; every other v6 assertion stays exactly as shipped.
- **UI:** `PairingFlow`, `PairingActivity`, `PeersActivity`, manifest entries (+2 activities),
  Settings/Provider settings entries, foreground hooks, entity recorders/`SyncAdapters`,
  `ListsStore` diff, story photo placeholders, conflict dialog, strings, and
  `PROJECT_INDEX` §1/§2/§3/§9.

### 7.2 Create vs extend

| File | Action | Phase |
|---|---|---|
| `src/app/src/main/java/com/pairspace/app/pairing/LanHandshake.kt` | create | 2 |
| `…/pairing/LanTransport.kt` | create | 2 |
| `…/pairing/LanKeys.kt` | create | 2 |
| `…/pairing/LanAddress.kt` | create (pure IPv4/subnet math) | 2 |
| `…/pairing/SyncWire.kt` | create | 2 |
| `…/pairing/SyncEntities.kt` | create | 2 |
| `…/pairing/SyncEngine.kt` | create | 2 |
| `…/pairing/SyncCoordinator.kt` | create | 2 |
| `…/pairing/PairingCrypto.kt` | extend: additive `SessionKeys`/`deriveSession` | 2 |
| `…/pairing/PeerDirectory.kt` | Phase 2 transport batch: `PeerDirectory`/`SyncController`/`PairingEnvironment` seam + in-memory fakes; the SQLite/Keystore implementation lands with v7 | 2 / 3 |
| `…/core/TokenCipher.kt` | extend: `PEER_ALIAS`, `encryptPeer`/`decryptPeer`, `deleteKeys` | 3 (v7) |
| `…/core/PeerKeyVault.kt` | create (Android-only vault over the alias) | 3 (v7) |
| `…/data/Db.kt` | extend: v7 additive tables, `PeerDao`, `SyncEventDao`, `TABLES`, `VERSION = 7` | 3 (v7) |
| `…/data/Repositories.kt` | extend: peer/sync façade, `peers`/`syncEvents` export blocks | 3 (v7) |
| `…/data/SettingsStore.kt` | extend: `syncDeviceId`, `syncLamport`, remote-sync config | 3 (v7) |
| `…/providers/RemoteProviders.kt` | extend: `HttpJson.requestText`, `HttpSyncProvider` (`RemoteSyncConfig`) | 2 |
| `…/providers/LocalProviders.kt` | extend: registry exposes the sync provider | 3 |
| `…/App.kt` | extend: `PairingEnvironment` install, coordinator wiring, close-before-wipe | 3 (v7) |
| `…/features/pairing/PairingFlow.kt` | create (pure, Android-free) | 3 |
| `…/features/pairing/PairingActivity.kt` | create | 3 |
| `…/features/pairing/PeersActivity.kt` | create | 3 |
| `…/features/pairing/LanNetworkInfo.kt` | create (Wi-Fi IPv4, Android-only; pure subnet math in `pairing/`) | 3 |
| `…/features/settings/SettingsActivity.kt` | extend: "Paired devices" row | 3 |
| `…/features/settings/ProviderSettingsActivity.kt` | extend: remote-sync section | 3 |
| `src/app/src/main/AndroidManifest.xml` | extend: two `exported="false"` activities | 3 |
| `…/res/values/strings.xml` | extend: pairing/peer copy | 3 |
| `…/features/lists/ListsStore.kt` | extend: item diff → `lists.item` events | 3 |
| `…/features/main/MainActivity.kt` | extend: foreground hook | 3 |
| `docs/LAN_PAIRING.md` | extend: point at this note, mark Phase 2 in progress | 2 |
| `PROJECT_INDEX.md`, `CHANGELOG.md`, `AGENTS.md` | extend: §1/§2/§3/§9, test counts | 2 and 3 |

### 7.3 Tests and pinned contracts

New JVM classes: `LanHandshakeTest`, `LanTransportTest`, `LanTransportLoopbackTest`,
`SyncWireTest`, `SyncEntitiesTest`, `SyncEngineTest`, `RemoteSyncContractTest`,
`PeerKeyVaultContractTest`, `PairingFlowTest`, `LanSubnetTest`, `ListSyncDiffTest`; the existing
`PairingCryptoTest` gains the `deriveSession`/`deriveKeys` compatibility case.

Updated pins, all exact (never a `>=` range). The static data pins land in the Phase 3 v7 change,
which updates the version assertion (v6 → v7) and appends the two tables; the rest of
A_SCHEMA_DOMAIN's v6 assertions (18 DDL names, media directories, receiver list) stay intact:

- `ExportDeleteContractTest`: version 7, 36 tables, 35 top-level export keys, `peers` +
  `sync_events` in the wipe list via `TABLES`, peers export has no transport material;
- `Phase1SchemaContractTest`: version assertion 7 and the v7 block reachable from `createSchema`/
  `onUpgrade`/`onDowngrade`; it still asserts the v6 tables/DDL exactly as shipped;
- `ManifestContractTest`: +2 activities over its current pin (47 after A's 45-screen wave),
  still exactly one exported launcher, permissions still 9, receivers unchanged by this design;
- `NetworkPolicyTest`, `NoTrackingSdkTest`: unchanged (assert nothing drifted);
- `PROJECT_INDEX.md` §4 / `AGENTS.md` §5 test totals updated to the measured values after the
  suite runs; nothing forecast.

The Phase 2 branch must not touch any of these pins; it only adds new test classes and the
`PairingCryptoTest` case, so the v6 gate can run on it unchanged.

Gate: `clean assembleDebug testDebugUnitTest assembleRelease lintDebug` via `src/build.ps1`
(offline, no new dependency). The design itself needs no build.

### 7.4 Docs and rollout note

`docs/LAN_PAIRING.md` keeps the threat model and marks: "Phase 2 design in
`docs/design/B_SYNC_PAIRING.md`". `PROJECT_INDEX.md` §6 removes "remote two-device sync" from the
roadmap only when the feature is actually shipped; until then it stays listed as not
implemented, and §9 is rewritten to describe Phase 1 + Phase 2 status honestly.

---

## 8. Risks and open questions

1. **Rotation restarts pairing.** The transport is not retained across activity recreation; a
   rotation during the SAS comparison restarts the handshake. Acceptable for a 10 s handshake,
   but if it hurts, a small retained holder (no Service) can own the transport later.
2. **Manual code has no port.** Default-port binding is a hard requirement for the 8-character
   code; a busy port means retry. A QR payload (which can carry port and fingerprint) is the
   clean fix and stays a Phase 3+ option.
3. **Beta list merge granularity.** Per-item events keep concurrent adds/checks correct, but the
   beta store has no schema; the diff helper must treat "item vanished" as a tombstone and must
   never resurrect a deleted item from a stale snapshot.
4. **Remote server is a trust boundary.** The contract makes the server able to see ciphertext
   only if the operator terminates TLS at the app's expected endpoint; the token is a shared
   operator credential, not an account. A self-hosted server is the intended use.
5. **Cycle phase sharing.** Only the sharing flag syncs; the partner's care view remains a local
   estimate. Sharing `lastStart` would leak cycle timing and needs its own explicit,
   owner-controlled decision — out of scope here.
6. **Reserved sync adapters.** The v6 roadmap tables (`gifts`, `watch_events`, `songs`,
   `journey_steps`, `album_items`, `capsules`, `pet_state`) exist, but their sync adapters
   (`pairing/SyncAdapters.kt`, A_SCHEMA_DOMAIN wave 6) do not. Until an adapter lands and its
   entity is added to the allowlist, those rows must not be described as synced and must not
   appear in navigation. `pet_state` in particular is not in A's wave-6 name list yet and needs
   that list updated before it can sync.
