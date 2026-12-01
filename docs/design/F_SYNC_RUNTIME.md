# F — Sync runtime: LAN content runner, HTTPS provider, real-time channels, lifecycle

Status: **design only. No source, manifest, resource, schema or test file has been edited for this
document.** It is the implementation contract for the batch that turns the paired link into a
content-sync runtime and makes the watch-party and co-working surfaces genuinely shared.

Read first: [`PROJECT_INDEX.md`](../../PROJECT_INDEX.md), [`../LAN_PAIRING.md`](../LAN_PAIRING.md),
[`B_SYNC_PAIRING.md`](B_SYNC_PAIRING.md) (protocol, merge and remote contract — still authoritative),
[`A_SCHEMA_DOMAIN.md`](A_SCHEMA_DOMAIN.md) (domain schema and the reserved sync entity names),
[`D_INTEGRATION_AUDIT.md`](D_INTEGRATION_AUDIT.md) (open items INT-11 and INT-12),
[`AGENTS.md`](../../AGENTS.md).

`E_V7_PERSISTENCE.md` was **not present in the tree at the time of writing**; the assumptions this
document makes about the v7 data layer are listed explicitly in §1.2 and §8.2 so the two batches
can be reconciled without guessing. Where that note lands with a different shape, the contract in
§1.2 wins or the difference is recorded in `PROJECT_INDEX.md` §9 in the same change.

---

## 0. What exists today, and what this document adds

Already in the tree (and not changed by this design):

| Layer | Code | State |
|---|---|---|
| Crypto | `pairing/PairingCrypto.kt` | P-256 ECDH, HKDF-SHA256, AES-256-GCM, strict `decodePublicKey`, constant-time compare |
| Framing | `pairing/FrameCodec.kt` | u32 length prefix, 64 KiB cap, AAD `1\|dir\|seq`, strict `decode` |
| Replay | `pairing/ReplayWindow.kt` | 64-frame accept-then-commit window |
| Merge | `pairing/SyncMerge.kt` | `(lamport, tombstone, deviceId)` LWW, `(id, deviceId)` replay keys, `MergeResult.conflicts` |
| Transport | `pairing/LanTransport.kt` | one link attempt, PAIR/RESUME, both-direction seq counters, 8-frame pipeline, 60 KiB envelope cap (`MAX_SYNC_ENVELOPE_BYTES`), one terminal callback |
| Seams | `pairing/PeerDirectory.kt` | `PeerInfo`, `PeerDirectory`, `SyncController`, `SyncReport`, `SyncConflict`, `PairingEnvironment`, in-memory fakes |
| Domain | `domain/WatchParty.kt`, `domain/Pomodoro.kt`, `domain/GiftVault.kt`, `domain/CapsuleLock.kt` | pure engines with the privacy gates already expressed (`GiftVault.syncable`, `CapsuleLock.canOpen`) |
| Screens | `features/pairing/PeersActivity.kt`, `features/watchparty/WatchPartyActivity.kt`, `features/coworking/CoWorkingActivity.kt` | private, capture-guarded, already call `SyncController.syncNow`, already render the status vocabulary |
| System | `features/system/BootReceiver.kt` | `BOOT_COMPLETED`, `MY_PACKAGE_REPLACED`, `TIME_SET`, `TIMEZONE_CHANGED`; finite five-receiver manifest inventory |

Missing, and what this note specifies:

1. a **content-sync runner** over `LanTransport` (hello → pull → push → ack, ack-gated watermarks,
   idempotency, resume, backoff, foreground-only triggers);
2. the **HTTPS sync provider** (Phase 4 of `B_SYNC_PAIRING.md`) with a strict envelope on
   `HttpURLConnection` and an offline mock server contract;
3. the **privacy boundary** (one serializer, explicit predicates, logging rules, deny proof);
4. a **real-time channel** for watch party and co-working on the same link, with ordering, clock
   handling, retention and UI badge states;
5. the **boot / lifecycle** rules that keep all of it foreground-only;
6. the **test contract** and the **D/E task split**.

Hard rules inherited from the repository (they are constraints on the implementation, not wishes):

- no new dependency, no service, no job, no worker, no discovery broadcast, **no new permission**
  (LAN needs the already-declared `INTERNET`; the remote path reuses `ACCESS_NETWORK_STATE`);
- `res/xml/network_security_config.xml` is **not touched**: HTTPS everywhere, cleartext only for
  `10.0.2.2`, `localhost`, `127.0.0.1`;
- no new activity and no new receiver: `ManifestContractTest` pins 46 activities, 5 receivers and
  exactly 10 permissions, and this design adds **zero** of either;
- every new prefs key is wiped by `SettingsStore.clearAll()` (the whole `pairspace_settings` file
  is cleared) and no new secret is exported; every new table is the v7 batch's job, not this one;
- every new Kotlin file starts with `// SPDX-License-Identifier: Apache-2.0`;
- user-facing copy avoids blame, epoch-0 dates, and states the current truth about pairing.

---

## 1. LAN content sync runner

### 1.1 File map (all new unless marked *extend*)

| File | Role |
|---|---|
| `…/pairing/SyncWire.kt` | the one strict codec for every sync message (hand-written; `org.json` is unusable in the JVM test runtime) |
| `…/pairing/SyncPolicy.kt` | entity allowlist / denylist / reserved set, forbidden payload keys, per-entity gates |
| `…/pairing/SyncSerializer.kt` | the **only** code that turns repository rows into `SyncEvent`s |
| `…/pairing/SyncStore.kt` | storage interface + `InMemorySyncStore` (fallback environment and tests) |
| `…/pairing/SyncEngine.kt` | transport-free engine: hello, pull, batch build, ack, merge, conflict report |
| `…/pairing/SyncSession.kt` | the message-driven session state machine over one link |
| `…/pairing/LanSyncLink.kt` | `SyncLink` over `LanTransport` (`send(Data)`, match by `rid`) |
| `…/pairing/SyncCoordinator.kt` | `SyncController` implementation: single-flight, foreground gate, TTL, backoff, status writes |
| `…/pairing/SyncTriggers.kt` | Android-free trigger policy + backoff maths |
| `…/pairing/LanAddress.kt` | pure IPv4 parse / same-subnet maths |
| `…/features/system/SyncRetry.kt` | inexact `AlarmManager` cue through the existing `BootReceiver` (explicit intent; manifest unchanged) |
| `…/features/pairing/LanNetworkInfo.kt` | Android-side Wi-Fi IPv4 + netmask lookup |
| `…/data/SyncSettings.kt` | remote-sync config + last-known peer address hints (same `pairspace_settings` file, so `clearAll()` wipes it) |
| `…/pairing/LanTransport.kt` *(extend, additive)* | `val remoteAddress: String?` read-only accessor |
| `…/providers/RemoteProviders.kt` *(extend)* | `HttpJson.requestText(...)` + `HttpSyncProvider` |
| `…/features/settings/ProviderSettingsActivity.kt` *(extend)* | "Remote sync" section |
| `…/ui/Theme.kt` (`BaseActivity`) *(extend, 2 lines)* | foreground hooks for `SyncTriggers` |

Everything in `pairing/` stays **Android-free** (`java.*` only), exactly like `LanTransport`, so
the whole runner is exercisable from the JVM suite with real loopback sockets.

### 1.2 Contract with the v7 persistence batch (agent E)

The runner talks to SQL through one interface, `SyncStore`. `E_V7_PERSISTENCE.md` owns the tables,
the DAO and the export/wipe pins; this document only fixes what the runner needs:

```kotlin
data class SyncCursor(val lamport: Long, val deviceId: String)   // (0, "") = "from the beginning"

interface SyncStore {
    /** Our own-origin events with (lamport, deviceId) strictly greater than [cursor], ordered. */
    fun ownEventsAfter(cursor: SyncCursor, limit: Int): List<SyncEvent>

    /** Rows originating at [deviceId] strictly after [cursor], ordered by (lamport, deviceId). */
    fun peerEventsAfter(deviceId: String, cursor: SyncCursor, limit: Int): List<SyncEvent>

    /** One transaction: the merged rows AND the new pull cursor. Never half-applies. */
    fun applyPage(peerDeviceId: String, applied: List<SyncEvent>, nextPull: SyncCursor): Outcome<Unit>

    /** Persists the acked push watermark (and nothing else). */
    fun recordPushed(peerDeviceId: String, through: SyncCursor): Outcome<Unit>

    /** One lamport tick per appended row, monotone across process restarts (persisted). */
    fun nextLamport(): Long

    fun appendLocal(event: SyncEvent): Outcome<Unit>

    fun cursors(peerDeviceId: String): Pair<SyncCursor, SyncCursor>   // pulled, pushed
}
```

Requirements on E's v7 batch (stated so the two can land independently):

1. `peers` carries the pull/push cursors as columns (as `B_SYNC_PAIRING.md` §3.1 already specifies)
   and `sync_events` carries `(id, device_id, entity, op, payload, lamport, deleted, created_at)`.
2. **One lamport tick per appended row.** Two rows of the same device never share a lamport. This is
   what makes the `(lamport, deviceId)` cursor lossless; `SyncStoreTest` asserts 200 appends produce
   200 distinct lamports, so a future batching allocator cannot silently break the cursor.
3. `applyPage` is one `SQLiteDatabase` transaction covering the rows **and** the cursor update.
4. The `SyncStore` implementation never logs payload text.
5. `Repositories.exportData()` gains `syncEvents` (decrypted payload objects) and `peers` (public
   keys only); no transport material, no token and no cursor leaves the device.

If E lands without `SyncStore`, agent D's `InMemorySyncStore` keeps the runner, its tests and the
fallback `PairingEnvironment` working; the install is a one-line swap in `data/SyncRuntime.kt`.

### 1.3 Why one codec, and what a "frame" means here

There is exactly **one** wire format: a UTF-8 `SyncWire` message carried as a `LanFrame.Data` payload
(the transport already seals it with `FrameCodec`), or as the body of an HTTPS request. No second
framing layer, no second cipher.

Inside the link, one message = one `DATA` frame:

```text
FrameCodec frame (built and opened by LanTransport)
  u32 BE declared payload length
  u8  version = 1
  u8  direction (1 = a2b, 2 = b2a)
  u32 BE sequence (per direction, per connection)
  u8  nonce length = 12
  u8[12] nonce = 0x00000000 || u64 BE(seq)
  AES-256-GCM ciphertext of: 0x10 || SyncWire bytes          AAD = "1|dir|seq"
```

`0x10` is the existing `DATA` opcode; `SyncWire` bytes are at most
`LanTransport.MAX_SYNC_ENVELOPE_BYTES` (60 KiB), under `MAX_DATA_BYTES` (65,496). The link's
authentication, replay window, sequence exhaustion and idle policy are inherited unchanged — the
runner never touches a socket, a nonce or a sequence number.

Canonical message and event shapes (key order is normative; a decoder rejects any other order, an
unknown key, a duplicate key, a wrong type or trailing bytes):

```json
{"v":1,"t":"hello","rid":"5f2c9a0d7b1e4c63","device":"b9d3…","proto":["sync/1"],
 "caps":{"events":200,"batchBytes":49152,"payloadBytes":32768,"page":200},
 "pull":{"lamport":41,"device":"6f1a…"},"push":{"lamport":77,"device":"b9d3…"},
 "mono":149822013,"wall":1730000000000}

{"v":1,"t":"pull","rid":"…","since":{"lamport":41,"device":"6f1a…"},"limit":200}

{"v":1,"t":"pull.ok","rid":"…","events":[EVENT,…],"next":{"lamport":79,"device":"6f1a…"},"more":false}

{"v":1,"t":"push","rid":"…","batch":"2f0b7c…","events":[EVENT,…],
 "since":{"lamport":77,"device":"b9d3…"},"through":{"lamport":93,"device":"b9d3…"}}

{"v":1,"t":"push.ack","rid":"…","batch":"2f0b7c…","applied":12,
 "through":{"lamport":93,"device":"b9d3…"}}

{"v":1,"t":"nack","rid":"…","code":"denied_entity","detail":"entity not allowlisted","terminal":true}

{"v":1,"t":"bye","rid":"…","code":"ok"}

EVENT = {"id":"…","entity":"chat.message","op":"upsert","device":"b9d3…",
         "lamport":42,"deleted":false,"at":1730000000000,"payload":{"…":"…"}}
```

`SyncWire` rules (`SyncWireTest` pins every one):

- messages ≤ 60 KiB; events per message ≤ `caps.events`; one event ≤ 8 KiB on the wire;
- payload object: depth ≤ 4, ≤ 64 keys, string values ≤ 4,096 chars, no floats, no `null` inside
  arrays, numbers are decimal `Long` only;
- strings: only `\" \\ \/ \b \f \n \r \t \uXXXX` escapes; rejects a lone surrogate, a raw control
  character and invalid UTF-8;
- arrays ≤ 1,000; objects ≤ 64 keys; no duplicate key at any depth; unknown key at the top level or
  in an `EVENT` is a decode failure (`sync_protocol`);
- `op` ∈ {`upsert`, `delete`}; `deleted = true` and `op = "delete"` are the same statement and the
  encoder always writes `op = "delete"` for a tombstone (one representation on the wire);
- `SyncMerge` consumes the decoded `SyncEvent` unchanged; `payload` stays an object here and is
  stringified by `SyncStore` (E's DAO applies `FieldCipher` on write).

Capability and cap values (normative; `SyncCaps` in `SyncWire.kt` exposes exactly these):

| Constant | Value | Enforced where |
|---|---|---|
| `SYNC_PROTOCOL` | `"sync/1"` (single entry in `hello.proto`) | a peer whose `proto` does not contain it is `sync_caps_unsupported` |
| `MAX_MESSAGE_BYTES` | 60 KiB | `SyncWire` encode **and** decode (before allocation) |
| `MAX_EVENTS_PER_BATCH` | 200 | batch build, `hello.caps.events`, receive validation |
| `MAX_BATCH_BYTES` | 48 KiB | batch build (`hello.caps.batchBytes`) |
| `MAX_EVENT_WIRE_BYTES` | 8 KiB | encode, receive validation |
| `MAX_PAYLOAD_BYTES` | 32 KiB | encoder refusals, `SyncGuard`, receive validation |
| `MAX_EVENT_ID_CHARS` | 128 | encoder, `SyncGuard` |
| `PULL_PAGE_SIZE` | 200 | pull request `limit`, responder page |
| `MAX_PULL_PAGES_PER_RUN` | 8 | session budget |
| `MAX_PUSH_BATCHES_PER_RUN` | 8 | session budget |
| `MAX_RUN_MS` | 45 s | session deadline |
| `SYNC_REPLY_TIMEOUT_MS` | 10 s | per-message wait |

The effective caps of a run are `min(own, peer normalised)`: a peer that announces a smaller
`events`/`batchBytes`/`page` is obeyed, a peer that announces a larger one is clamped down to these
values (never up), and a missing or malformed `caps` object is `sync_caps_unsupported`.

### 1.4 Session flow

Both endpoints run the **same** flow after `onEstablished`; there is no leader. The runner is a
message-driven state machine on one coordinator thread, so no `SyncSession` state is shared.

```text
IDLE
 └─ prerequisite (paired, verified, unlocked, foreground, single-flight, Wi-Fi IPv4)
     └─ LISTEN or DIAL ──LanTransport RESUME──> ESTABLISHED
         └─ HELLO          both send hello immediately; no other message may precede it
             └─ PULL       both send pull(since = own pull cursor)
                 ├─ pull.ok → apply page transactionally → more ? next pull : PULL_DONE
                 └─ nack(terminal) → FAILED
             └─ PUSH       both build batches from local rows > max(own push cursor, peer hello pull)
                 ├─ push.ack → record watermark → next batch while budget allows
                 └─ nack(terminal) → FAILED
         └─ both sides drained → send bye → close transport → status "ok", lastSyncAt = now
FAILED(code) → close transport → write status → schedule backoff (foreground only)
```

Rules:

- The link is **always** `LanMode.RESUME`. The runner never pairs; a missing or unverified peer row
  ends the run before any socket work (`offline` + "Pair the other phone first"). Pairing stays in
  `PairingActivity`, exactly as `B_SYNC_PAIRING.md` §4.1 specifies.
- One endpoint dials and one listens, deterministically: `role` comes from the persisted
  `StoredPeer.selfRole`; the endpoint with the **lexicographically smaller device id dials**
  (`peerHost` = the peer's last-known IPv4, `peerPort` = last-known port) and the other **listens**
  (`peerHost = null`, `bindAddress` = own Wi-Fi IPv4, port `PairingCode.DEFAULT_PORT`). The address
  hints live in `data/SyncSettings.kt` (`peerHost(deviceId)`, `peerPort(deviceId)`) and are written
  on every established link: the dialer knows the address it used; the listener reads
  `LanTransport.remoteAddress`. If the dialer has no hint yet, both ends listen and the run ends
  `offline` with "Open Paired phones and sync once more" — the recovery is a pairing/resume link,
  which captures both addresses again.
- At most one outbound sync message is in flight per direction (the transport pipeline is 8 deep,
  the runner uses 1 for data and leaves the rest to pings). Waits are bounded by
  `SYNC_REPLY_TIMEOUT_MS = 10_000`.
- `hello` is mandatory: a data message before `hello` is `sync_protocol` (terminal). A peer whose
  `proto` does not contain `sync/1` gets `sync_caps_unsupported` and **no cursor is touched**.
- The run budget is `MAX_RUN_MS = 45_000`, at most `MAX_PUSH_BATCHES_PER_RUN = 8` and
  `MAX_PULL_PAGES_PER_RUN = 8`; hitting a cap ends the run as `ok` with `more` work left for the
  next TTL/manual run (never a failure).

### 1.5 Pull: watermarks, pagination, transactional apply

- A pull returns **only rows that originate at the responder** (`device_id = responder`). Our own
  rows are never echoed back, so there is no feedback loop and no duplicated write. Rows received
  from the peer are stored locally with their origin `deviceId` (the merge and the export need it).
- Selection is `(lamport, deviceId) > cursor` ordered ascending, page ≤ `caps.page` (200). The
  responder answers from its own `sync_events`; with the one-tick-per-row invariant the cursor is
  lossless.
- The requester validates the response before applying:
  every event's `deviceId` equals the peer's id, no duplicate `(id, deviceId)` in the page, ordered
  ascending, `next` is ≥ the newest event's cursor, page size within caps. A violation is
  `sync_bad_cursor` (terminal, nothing applied).
- `applyPull` runs `SyncMerge.merge(localVersions, page)` and then `SyncStore.applyPage(applied,
  nextPull)` **in one transaction**. Conflicts are collected for the report (§1.11) and are never
  auto-resolved beyond the deterministic winner already applied by `SyncMerge`.
- The pull cursor advances to the `next` of the page that was just committed. A page that fails to
  decode or fails validation advances nothing.

### 1.6 Push: delta batches and the ack gate

- Start cursor for the push stream = `max(ownPushCursor, peer.hello.pullCursor)`. The second term is
  an optimisation (the peer already told us what it has); correctness does not depend on it.
- Batch build: take our own rows after that cursor, greedily up to `caps.events` (200) **and**
  `caps.batchBytes` (48 KiB) **and** one 60 KiB message; `through` = the cursor of the last event in
  the batch; `batch` = 16 random hex bytes identifying this attempt group.
- The ack is the only authority:

  | ack | meaning | what the runner does |
  |---|---|---|
  | `applied = n`, `through = C` | the peer committed the whole batch | `recordPushed(peer, C)`; continue if more |
  | `applied < n`, `through = C` | the peer committed a **prefix** and skipped the rest as a newer entity | `recordPushed(peer, C)`; **stop** the run with `ok`, the rest waits for the next run |
  | `nack terminal` | hard stop (`denied_entity`, `protocol`, `bad_cursor`) | **no** watermark change; status `error:<code>`; the batch stays queued |

- `recordPushed` is one transaction and only ever moves the watermark **forward** (monotone compare
  of `(lamport, deviceId)`); a duplicate ack, an out-of-order ack or a replayed ack is a no-op.
- The runner never advances a watermark optimistically, before the ack, or from local state.
- A timeout after a partial write is safe: the next run re-pushes from the unchanged watermark and
  the peer de-duplicates by `(id, deviceId)`.

### 1.7 Idempotency

Four independent mechanisms, each with a test:

1. **Event identity** `(id, deviceId)` — `SyncMerge` ignores a repeat; the store uses
   `INSERT OR REPLACE` on the same key, so replaying a batch converges.
2. **Batch id** `batch` — the peer remembers the last `(peerDeviceId, batch)` → `through` for the
   lifetime of the link, so a duplicated `push` (a retried message after a slow ack) is answered
   from that memo instead of being applied twice.
3. **Watermarks** — monotone, transactional, ack-gated (§1.5, §1.6).
4. **Session identity** — fresh resume keys per connection and a fresh sequence space, so a frame
   from an earlier session cannot be accepted in a later one (`ReplayWindow` is per-connection).

### 1.8 Resume after a disconnect

The runner persists **nothing** about an in-flight session. All durable state is the two cursors,
the stream rows and the status columns. Therefore:

- a drop between pages → the next run re-hellos with the last committed cursors and continues;
- a drop after `push.ack` but before `recordPushed` → the watermark is older than reality and the
  batch is re-sent; the peer de-duplicates and acks again;
- a drop mid-batch → nothing was applied and nothing advanced on our side either;
- a process death mid-page → SQLite rolled the transaction back, so the rows and the cursor are
  both absent; the page is re-pulled.

The run reports `offline` for a lost link (not a data failure), `error:<code>` for a protocol or
privacy failure, and `conflict` when at least one row ended in two versions.

### 1.9 Error taxonomy, retry and backoff

`SyncSession` never throws; it maps every failure onto a `SyncFault(code, terminal, status)`:

| Group | Codes | Terminal | Written status |
|---|---|---|---|
| Preconditions | `offline`, `not_paired`, `peer_unverified`, `locked`, `busy`, `no_network` | — (no link) | `offline` / `auth` (unverified pair → `error:peer_unverified`) |
| Link | transport codes from `LanError` (`connect_timeout`, `handshake_timeout`, `mac_failed`, `peer_unknown`, `idle_timeout`, `peer_closed`, `replay`, `auth_failed`, …) | yes | `offline`, except `mac_failed`/`key_changed`/`peer_unknown` → `auth` |
| Protocol | `sync_protocol`, `caps_unsupported`, `bad_cursor`, `batch_too_large`, `message_too_large` | yes | `error:<code>` |
| Privacy | `denied_entity`, `denied_payload`, `denied_entity_unknown` | yes | `error:denied_entity` |
| Budget | `run_budget`, `page_cap`, `batch_cap` | no | `ok` (work remains) |
| Local | `store_error`, `keystore_unavailable`, `closed` | yes | `error:<code>` |

Mapping to the UI keeps the existing pinned vocabulary in `PeersCopy.statusFor`:
`ok`, `offline`, `auth`, `key_changed`, `conflict`, `error:<code>`. No new status token is added.

Retry policy (pure, so `SyncTriggersTest` can pin it):

```kotlin
val backoffMs = longArrayOf(60_000, 120_000, 240_000)       // between automatic runs
const val TTL_MS = 15 * 60_000                              // periodic foreground run
const val DEBOUNCE_MS = 30_000                              // one automatic run per peer per 30 s
const val MAX_ATTEMPTS_PER_TRIGGER = 3                      // in-run link retries: 1 s / 4 s / 16 s
```

- Manual "Sync now" ignores TTL, debounce and backoff; it never ignores single-flight, the app lock
  or the paired/verified preconditions.
- A privacy fault (`denied_entity`) is **not** retried automatically: it is a bug or a hostile peer,
  and retrying would repeat the leak attempt. The row keeps `error:denied_entity` until a manual run.
- Backoff resets on any `ok` run and on unpair/repair.

### 1.10 Triggers: foreground only

`SyncTriggers` (in `pairing/`, Android-free) owns the policy; `SyncCoordinator` owns the effects.

| Trigger | Entry point | Condition | Effect |
|---|---|---|---|
| Manual | `PeersActivity` → `SyncController.syncNow(peer, onDone)` | always allowed (single-flight) | run now; report to the screen |
| Foreground | `BaseActivity.onResume` → `SyncTriggers.onScreenResumed(app)` | paired ∧ verified ∧ unlocked ∧ `now - lastSyncAt ≥ TTL` ∧ backoff elapsed ∧ not debounced | `maybeAutoSync()` |
| Return from background | same hook | same conditions | run if TTL elapsed |
| Peer row changed (pair, unpair, repair) | `PeersActivity` refresh / pairing success | new verified pair | clear backoff, run once |
| Retry cue | `BootReceiver` explicit action | only consumed while a screen is resumed | run if the cue is due |

Rules:

- **One mechanism.** The "automatic run" decision lives entirely in `SyncTriggers.nextDecision(...)`,
  a pure function of `(nowMs, lastSyncAtMs, lastAttemptAtMs, failures, foreground, locked, paired,
  verified, manual)` returning `RUN_NOW | SKIP(reason)`. The coordinator only asks it.
- **No polling.** No `Handler.postDelayed` loop and no `Timer` beyond the link's own watchdog
  (owned by `LanTransport`). The TTL is evaluated on resume and when a screen reports foreground.
- **Single-flight.** A `java.util.concurrent.atomic.AtomicBoolean` latch in the coordinator; a second
  call returns the in-flight report when it completes. `PeersActivity` also disables the button.
- **App lock.** `AppLock.isUnlockedNow(app)` is a hard precondition. While the lock is engaged no
  link is opened; the run resumes after unlock via the same foreground hook.
- **Background.** `BaseActivity.onPause` → `SyncTriggers.onScreenPaused(app)` with the same 500 ms
  debounce idea as `AppLock` (an in-app screen change is not a background event). On a real
  background: close the link, keep the last committed cursors, cancel the retry cue, **do not** write
  a failure status.
- **Wi-Fi.** `LanNetworkInfo.wifiIpv4()` must return a non-loopback IPv4 and `LanAddress.sameSubnet`
  must accept the peer's last-known address; otherwise `offline` before any socket work.
- **API surface for the screen** is unchanged: `PeersActivity` already calls
  `PairingEnvironmentRegistry.get().sync()?.syncNow(...)` and renders `PeerInfo.lastSyncStatus` /
  `lastSyncAt` through `PeersCopy`. The only screen-side change is that the installed environment
  now returns a real controller (E's install), so **no `PeersActivity` edit is required** — a
  deliberate constraint of this design.

### 1.11 Invocation from `PeersActivity` and the automatic path, concretely

```kotlin
// E's install, in App.onCreate (one line):
PairingEnvironmentRegistry.install(SqlitePairingEnvironment(this))

// data/SqlitePairingEnvironment.kt (E):
override fun sync(): SyncController? = SyncRuntime.coordinator       // D-created object

// D: SyncCoordinator implements SyncController
override fun syncNow(peer: PeerInfo, onDone: (SyncReport) -> Unit) = run(peer, Trigger.MANUAL, onDone)

// D: foreground path
object SyncTriggers {
    fun onScreenResumed(app: App) { … coordinator.maybeAutoSync() … }
    fun onScreenPaused(app: App) { … coordinator.onBackground() … }
}
```

`SyncReport` is filled exactly as the seam already defines: `status` from the fault mapping,
`applied` = merged events, `conflicts` = `SyncMerge.MergeResult.conflicts` projected to
`SyncConflict(eventId, entity, summary)` where **`summary` is built from the entity label only**
(`"A chat message from the other phone"`, `"Two check-ins for today"`); it never contains payload
text, because `PeersActivity` renders it in a dialog.

---

## 2. HTTPS sync provider (Phase 4)

### 2.1 Configuration and coexistence with the optional remote backend

The existing `HttpBackendProvider` (location points) and the new sync provider are **separate
configurations that never share a value**:

| Setting | Owner | Default | Rule |
|---|---|---|---|
| `backendMode` / `backendBaseUrl` / `backendToken` | existing backend card | LOCAL / blank | unchanged; a configured backend never enables sync |
| `syncRemoteEnabled` | `data/SyncSettings.kt` | `false` | must be explicitly on |
| `syncBaseUrl` | `data/SyncSettings.kt` | blank | must start with `https://` **or** be a loopback host for tests |
| `syncToken` | `data/SyncSettings.kt` | blank | stored with `TokenCipher` (existing `pairspace.token.v1` alias — **no new alias**, so the wipe contract is unchanged) |

```kotlin
fun isConfigured(): Boolean =
    settings.syncRemoteEnabled && settings.syncBaseUrl.isNotBlank() &&
        settings.syncToken.isNotBlank() && settings.syncBaseUrl.startsWith(HttpsOrLoopback)
```

- `ProviderSettingsActivity` gains a "Remote sync" section: toggle (off), base URL field, token field
  (masked, "stored encrypted"), a "Test connection" action that calls `/v1/sync/health`, and one
  sentence: "Optional. Your content syncs directly over Wi-Fi when both phones are on the same
  network; this server is only a fallback relay." Text goes to `strings.xml` (the provider screen is
  not one of the four "play" screens).
- No `BuildConfig` default URL is reused, so a configured location backend never turns sync on.
- The server is a **dumb relay**: it must not be required for LAN sync, and the app is fully
  functional with remote sync unconfigured (`isConfigured() == false` ⇒ zero sockets).
- All configuration is wiped: `SyncSettings` lives in `pairspace_settings`, cleared by
  `SettingsStore.clearAll()` in `Repositories.deleteAllLocalData()`; the token is unreadable after
  `TokenCipher.deleteKeys()` in `App.wipeAllData()`. No export key is added.

### 2.2 Transport rules

`HttpJson.requestText(baseUrl, path, method, token, body: String, timeoutMs)` is the only way the
provider writes: a prebuilt body string (produced by `SyncWire`) is written with an explicit UTF-8
`Content-Length`, so no `org.json` sits on the sync path. The rules, all already true of `HttpJson`
and reused verbatim:

- `Authorization: Bearer <syncToken>` only when non-blank; `Accept`/`Content-Type` JSON; `User-Agent`
  as today;
- `instanceFollowRedirects = false` and a `3xx` is `redirect` (never followed, never re-sent with the
  bearer);
- `connectTimeout`/`readTimeout` = 10 s (`health` 6 s), `disconnect()` in `finally`;
- cleartext guard before any request (`tls_required`) — loopback hosts are the only exception, which
  is exactly the shipped `network_security_config`;
- response body is read only for `2xx`, mapped otherwise; the provider never fabricates success.

### 2.3 Endpoints, pagination and caps

| Method | Path | Purpose |
|---|---|---|
| `POST` | `/v1/sync/push` | upload one batch of our events |
| `POST` | `/v1/sync/pull` | download the peer's events after a cursor |
| `GET` | `/v1/sync/health` | configuration test only (`{"v":1,"ok":true,"serverTime":…}`) |

Bodies and responses are the §1.3 messages, unchanged — the LAN peer and the server see byte-identical
envelopes. Server-side rules:

- push response is `push.ack` (with `applied`/`through`) or `nack`; pull response is `pull.ok` with
  `more`/`next`;
- `400 bad_request`, `401`/`403 auth`, `409 bad_cursor`, `413 too_large`, `429 rate_limited`, `5xx
  retryable`; mapped to `Outcome.Err` codes `bad_cursor`, `auth`, `too_large`, `rate_limited`,
  `http_<code>`, `bad_response`;
- caps are the §1.4 values; the request is ≤ 256 KiB, the response ≤ 512 KiB, per-event payload
  ≤ 32 KiB; a bigger response is rejected before merge;
- ordering is `(lamport, deviceId)` ascending; a cursor behind the newest event in the batch is
  `bad_cursor` and nothing is applied.

### 2.4 Retry and idempotency

- Foreground only, at most 3 attempts per run, 1 s / 4 s / 16 s; every attempt reuses the **same
  `batch`** so the server's dedupe (by `(event.id, event.deviceId)` and by `batch`) cannot duplicate.
- TLS failure, `redirect`, `bad_cursor` and any non-`429` 4xx are terminal for the run.
- Cursors advance only from the server's acknowledged `through`/`next`, in the same transaction as
  the applied rows — identical to the LAN path because it is the same `SyncStore` call.
- A `401` writes `auth`; a `409` writes `error:bad_cursor`; both surface through `PeersCopy`.

### 2.5 Offline / mock server contract

`SyncMockServer` lives in the **test** sources (`app/src/test/java/com/pairspace/app/SyncMockServer.kt`)
and is the only "server" the project ships:

```kotlin
class SyncMockServer(private val options: Options = Options()) : Closeable {
    val port: Int                                   // ServerSocket(0, 1, 127.0.0.1)
    fun push(body: String): MockReply               // dedupe by (id, device), batch memo
    fun pull(body: String): MockReply
    fun health(): MockReply
    val received: List<Recorded>                     // method, path, headers, body
    data class Options(
        val token: String = "test-token",
        val requireHttps: Boolean = false,           // loopback only
        val statusFor: Map<String, Int> = emptyMap(),// path → forced status
        val pageSize: Int = 2,                       // exercise pagination
        val delayMs: Long = 0,
    )
}
```

It parses the request with the **same** `SyncWire` (no second parser), enforces the bearer, keeps an
in-memory per-device event list, honours `limit`/`more`, and records every request so a test can
assert exact bytes and that nothing denied was ever transmitted. Because `unitTests.isReturnDefaultValues
= true` makes Android's `org.json` unusable in the JVM suite, `SyncWire` (not `org.json`) is what
makes this contract possible.

### 2.6 Network-security statement

`res/xml/network_security_config.xml` is **not modified by this batch**. Production sync is
HTTPS-only, enforced twice (config check + `HttpJson` cleartext guard). The loopback exception
(`10.0.2.2`, `localhost`, `127.0.0.1`) exists today for operator tile/API servers and is what the
mock-server and emulator tests use; no trust anchor and no certificate pin is added. LAN sync is raw
TCP and does not consult the HTTP configuration; its protection is the E2E AES-GCM layer plus the
stored pairing keys.

---

## 3. Privacy enforcement

### 3.1 One serializer boundary

`SyncSerializer` is the only code in the app that reads repository rows to build `SyncEvent`s; no
screen, no provider and no UI filter participates. Its whole API is:

```kotlin
class SyncSerializer(private val repos: Repositories) {
    /** Everything this device may send, in lamport order, for the allowlisted entities only. */
    fun collect(after: SyncCursor, limit: Int): List<SyncEvent>

    /** Events for one logical row (used by the recorder when a local write happens). */
    fun forRow(entity: String, rowId: String): SyncEvent?
}
```

The recorder (`syncEvents` appends) is behind `Repositories` (E's v7 change), so a screen cannot
forget it, and `collect` re-checks the same predicate set at read time — the two layers cannot drift
silently.

### 3.2 Explicit allow / deny predicates, verified at the runner

`SyncPolicy` is a pure object (no Android imports) with four answers, not a boolean:

```kotlin
enum class Decision { ALLOW, DENY, RESERVED, UNKNOWN }

object SyncPolicy {
    val allowlist: Set<String> = setOf(
        "chat.message", "chat.read", "checkin", "location.point",
        "story.post", "story.reaction", "pin.status",
        "cycle.sharing", "lists.item", "gift",
        "watch.event", "focus.event", "focus.goal",        // real-time channels, §4/§5
    )
    val denylist: Set<String> = setOf(
        "capsule_meta", "capsule.letter", "capsule.media",
        "album_item", "song", "journey_step", "pet_state",
        "app.prefs", "app.lock", "app.token", "peer.keys", "user.credentials",
        "diagnostics", "media.blob", "inbox", "outbox", "cycle.flow", "cycle.symptoms",
    )
    val reserved: Set<String> = emptySet()                  // reserved names stay denied until an adapter lands

    fun decision(entity: String): Decision

    val forbiddenPayloadKeys: Set<String> = setOf(
        "letter", "mediaPath", "filePath", "photoUri", "mediaRef", "note", "notes",
        "symptoms", "flow", "token", "password", "keys", "payloadRaw",
    )
    fun payloadPermitted(entity: String, keys: Set<String>): Boolean

    /** The existing domain gates are the only producers of gift and cycle-sharing events. */
    fun giftPermitted(gift: Gift): Boolean = GiftVault.isSyncable(gift)
    fun cycleSharingPermitted(meta: CycleMeta): Boolean = !meta.sharingPaused
    fun capsulePermitted(capsule: Capsule, today: LocalDate, nowMs: Long, zone: ZoneId): Boolean =
        CapsuleLock.canOpen(capsule, today, nowMs, zone)
}
```

Verified **at the runner**, before anything is encoded or sent:

```kotlin
object SyncGuard {
    /** Returns the first violation, or null when the batch is safe to transmit. */
    fun verify(batch: PushBatch): SyncViolation?
    // per event: decision == ALLOW, payload keys ⊆ permitted, payload ≤ 32 KiB,
    // id ≤ 128 chars printable, entity/op consistent with deleted, no key from forbiddenPayloadKeys
}
```

A violation is never "skipped quietly": the run stops with `error:denied_entity`, nothing in the
batch is sent, and only counts are logged. On the receive side the same predicate runs before
`SyncMerge`: `DENY`/`RESERVED` from a peer is a **terminal** `nack` (a peer that sends a forbidden
entity is either buggy or hostile — the batch is dropped wholesale, exactly as
`B_SYNC_PAIRING.md` §5.1 requires). `UNKNOWN` (a newer entity from a newer version) is skipped and
counted ("N items from a newer version were ignored") without failing the run.

### 3.3 Per-feature enforcement points

| Case | Rule | Where it is enforced | Proof |
|---|---|---|---|
| Gift PRIVATE | only `GiftVault.syncable()` rows become events; the private vault and every private field never cross | `SyncSerializer.forRow("gift")` + `SyncPolicy.giftPermitted` + runner guard | `SyncPrivacyDenylistTest`: a PRIVATE gift with a marker title produces no event, appears in no batch, and the marker is absent from the raw frames |
| Cycle sharing paused | while `sharingPaused` no cycle entity is produced at all; the stored `cycle.sharing` row is tombstoned so the partner's care view stops updating; `flow`, `symptoms`, `notes` and the timing columns are denied keys | `SyncPolicy.cycleSharingPermitted`, `forbiddenPayloadKeys`, recorder | same test: paused meta + a `flow` payload attempt ⇒ no event / denied |
| Capsule date lock | sealed capsules produce **no** event; even an unlocked capsule may only carry `title`, `unlockDate`, `openedAt`; the letter and media path are denied keys and `CapsuleLock.canOpen` is the gate | `SyncPolicy.capsulePermitted` + denied keys (the entity is on the denylist this phase, so the gate is already exercised before an adapter exists) | a sealed capsule with a marker letter ⇒ `forRow` returns null, `SyncGuard` would reject `capsule.letter`, marker absent from the wire |
| Media and file paths | never serialized | `forbiddenPayloadKeys` | marker path string absent from every frame |
| Notes / journal prose | never synced (`focus` notes, journey answers) | `forbiddenPayloadKeys` + entity denylist | `focus.event` builder has no `note` key; test asserts |

### 3.4 Logging rules

- New `pairing/SyncLog.kt` with three calls only: `runStarted(peer)`, `runFinished(peer, status,
  counts)`, `fault(code, counts)`. Nothing accepts a payload, a row, a text field or a key.
- `Logx` is used for **codes and counts**: `Logx.w("sync push failed: ${code}")`, never a body.
- Never logged anywhere: event payloads, message bodies, pairing digits, tokens, addresses (a bare
  IPv4 is operator configuration, not content, but the runner logs only "link up/down").
- A static test scans `pairing/Sync*.kt` and `providers/RemoteProviders.kt` for payload identifiers
  inside logging calls; a runtime test injects a `LogSink` and asserts the collected lines contain
  no marker string.

### 3.5 Evidence the runner cannot serialize a denied entity

Three independent layers, each with its own test, so a single bug cannot leak:

1. **Producer**: `SyncSerializer` returns `null` for a denied row (unit test, pure JVM).
2. **Sender**: `SyncGuard.verify` rejects a hand-constructed violating batch (unit test + a test
   that calls the guard directly with a `SyncEvent` carrying `letter`).
3. **Wire**: the loopback end-to-end test captures every `DATA` payload before the peer applies it and
   asserts the marker strings (`PRIVATE-MARKER`, `flow-marker`, `LETTER-MARKER`, a `/files/…` path)
   appear in **no** captured frame, in either direction.

The E2E test is the acceptance evidence: it uses real sockets and the real `SyncWire`, so a future
change that bypasses the serializer still cannot pass it.

---

## 4. Watch Party real-time channel

### 4.1 Event schema

The local `watch_events` table and `domain/WatchParty.kt` stay the local record. Remote events travel
as the `watch.event` sync entity (append-only), so no new table is needed:

```json
{"party":"<partyId>","actor":"<deviceId>","seq":12,"lamport":99,"at":1730000000000,
 "mono":149822013,"kind":"PLAY","pos":84000,"extra":""}
```

| Wire `kind` | Local `PartyEventKind` | Notes |
|---|---|---|
| `PLAY` | `PLAY` | `pos` is the sender's position at send time |
| `PAUSE` | `PAUSE` | `pos` |
| `SEEK` | `SEEK` | `pos` = target |
| `REACTION` | `REACTION` | `extra` = the glyph; ≤ 16 chars, no user text |
| `END` | `END` | terminal for the party; `pos` = 0..`MAX_POSITION_MS` |
| `PRESENCE` | **new** `PRESENCE` | heartbeat only, never persisted in `watch_events` |

`CREATE`, `JOIN` and `LEAVE` remain local-only kinds (the peer learns about the party from the first
event it receives; `PartyEventKind` gains exactly one entry, `PRESENCE`, and `WatchParty.apply` treats
it as state-preserving like `JOIN`/`LEAVE` — a `PRESENCE` never changes state, position or
`updatedAt` beyond the max rule).

### 4.2 Ordering, `seq` and lamport

- Local writes allocate `seq = partyStore.nextSeq(partyId)` (existing, unique per party) and a
  lamport tick; the pair `(actorId, seq)` identifies an event, so two devices can both start at 1 and
  never collide.
- The wire carries both `seq` (per actor) and `lamport` (per device, monotone). The **total order used
  for folding is `(lamport ASC, actor ASC, seq ASC)`**; the tie-break by `actor` makes it identical on
  both phones regardless of arrival order.
- `WatchParty.timeline` keeps its current `(seq, actorId)` contract for the local log; the merged
  render uses a new pure helper (E):

  ```kotlin
  fun mergedOrder(local: List<PartyEvent>, remote: List<PartyEvent>): List<PartyEvent>
  fun fold(party: Party, ordered: List<PartyEvent>): Party     // = ordered.fold(party, WatchParty::apply)
  ```

  Convergence: both devices fold the same union in the same total order, and `apply` is a total
  function, so both end in the same `Party` — the property `WatchPartyConvergenceTest` asserts for
  both delivery directions, duplicates and out-of-order arrival.
- A peer event for an unknown `partyId` is dropped (counted) rather than creating a local party; a
  local `CREATE` for an existing party id is impossible (ids are UUIDs).
- `WirePartyEvent` (pairing land, Android-free) is the decoded `watch.event` payload; E's adapter maps
  it to a `PartyEvent` for rendering only. It is never inserted into `watch_events`, so the local
  table's `UNIQUE(party_id, seq)` index can never collide with a peer's numbering.

### 4.3 Clock drift

Wall clocks between two phones can differ by minutes, so wall time is never used to move playback:

- Each side records, from the `hello`, `linkEpochMonoLocal = SystemClock.elapsedRealtime()` and the
  peer's `mono`. Every event carries the sender's `mono` (monotonic since boot) and its `at` (wall).
- `ageMs = (nowMonoLocal - linkEpochMonoLocal) - (event.mono - peerMonoAtHello)`, clamped to
  `0..60_000`. A negative or absurd age means a stale/duplicated event: it is dropped.
- `PLAY`/`SEEK` apply `event.pos + ageMs`: the sender's position advanced by the transit time, so both
  phones show the same instant.
- `PAUSE`/`END` apply `event.pos` unchanged: those positions are frozen at send time and adding the
  age would move a paused clock.
- `WatchParty.apply` clamps whatever arrives to `0..MAX_POSITION_MS`.
- `event.at` (wall) is used only as the engine's `atMs` for the "older than the party" guard and for
  display; it can never move the state backwards, and a wrong wall clock cannot cause a seek storm
  because `apply` ignores `atMs < createdAt` and the ordered fold is lamport-driven.
- `WatchParty.inSync(party, nowMs, peerPositionMs)` (existing, tolerance 2 s) drives the "Degraded"
  badge when the peer's last reported position drifts outside tolerance.

### 4.4 Local echo, dedupe, retention

- **Local echo**: the screen appends locally first (existing `repos.appendPartyEvent`), renders, and
  the hub sends the event. A frame that comes back for our own `(actor, seq)` is dropped by dedupe.
- **Dedupe**: the hub keeps an `(actor, seq)` set for the life of the link plus a per-party seen set
  of the last 512 events; `SyncMerge`/`SyncStore` de-duplicate at the row level as well.
- **Retention**: per party, `WatchParty.MAX_EVENTS = 500` total local rows (existing); the remote
  channel keeps at most 200 applied remote events per party in memory and relies on the sync log for
  durability; trimming drops the lowest `lamport` first and **never** drops the newest `END`/`CREATE`.
  `sync_events` retention (`sync_events` ≤ 5,000 rows or 90 days, E) never prunes a row above the
  push watermark.
- A `PRESENCE` is never stored and never folded; it only updates `lastPeerFrameAtMs` and the badge.

### 4.5 Apply on the UI

The screen keeps calling the engine for every state change:

```kotlin
val party = WatchParty.fold(WatchParty.initial(partyId, firstAtMs),
                            WatchParty.mergedOrder(localEvents, remoteEvents))
val position = WatchParty.positionAt(party, System.currentTimeMillis())
```

No screen-local state machine, no duplicated transition rules: the pure engine owns them and the
convergence test proves the fold. `PartyPlayback.positionLabel` and the existing ticker render the
result unchanged.

### 4.6 Badge states, exact strings, and where they live

One pure mapping, used by both real-time screens:

```kotlin
enum class RealtimeBadge { LOCAL_ONLY, CONNECTING, LIVE, DEGRADED }
enum class RealtimeScreen { WATCH, COWORK }
enum class Reason { NONE, UNPAIRED, SAME_WIFI, SLOW_LINK }

object RealtimeStatus {
    fun badgeFor(paired: Boolean, link: LinkPhase, lastPeerFrameAgeMs: Long, driftMs: Long): RealtimeBadge
    fun reasonFor(badge: RealtimeBadge, paired: Boolean): Reason
    fun stringRes(screen: RealtimeScreen, badge: RealtimeBadge): Int   // the exact badge label
    fun noteRes(screen: RealtimeScreen, reason: Reason): Int?          // the second line, NONE ⇒ null
}
```

| Badge | Condition | Watch string | Co-work string |
|---|---|---|---|
| Local only | no paired phone, or no verified peer row | `watch_badge_local_only` = **"Local only"** | `cowork_badge_local_only` = **"Local only"** |
| Connecting | paired, run opening the link (≤ 10 s) | `watch_badge_connecting` = **"Connecting"** | `cowork_badge_connecting` = **"Connecting"** |
| Live | link up and a peer frame within 15 s | `watch_badge_live` = **"Live"** | `cowork_badge_live` = **"Live"** |
| Degraded | link up but no peer frame for ≥ 15 s, or drift > 2 s, or send queue full | `watch_badge_degraded` = **"Degraded"** | `cowork_badge_degraded` = **"Degraded"** |

Reason copy (rendered as the second line under the badge, and only when it applies):

- `watch_badge_note_unpaired` = "No phone paired. This watch night stays on this device."
- `watch_badge_note_same_wifi` = "Could not reach the other phone. Both phones need the app open on
  the same Wi-Fi."
- `watch_badge_note_slow` = "The other phone stopped responding. Actions still apply here."
- `cowork_badge_note_unpaired` = "No phone paired. Focus blocks and notes stay on this device."
- `cowork_badge_note_same_wifi` = "Could not reach the other phone. Both phones need the app open on
  the same Wi-Fi."
- `cowork_badge_note_slow` = "The other phone went quiet. Your block keeps running here."

Where they live:

- `WatchPartyActivity`: the badge is added in `heroCard(shown)` under the state line, rendered with
  `Colorful.badge(getString(RealtimeStatus.stringRes(RealtimeScreen.WATCH, badge)), accent)` where
  `accent` is `palette.success` (Live), `palette.accent3` (Connecting), `palette.accent4` (Degraded),
  `palette.inkFaint` (Local only); the reason line is `ui.text(getString(noteRes), 12f,
  palette.inkFaint)`. The existing `watch_local_note` tinted card at the top is replaced by this pair
  so the screen never states two different truths.
- `CoWorkingActivity`: the badge is added in `ambientHeader(...)` next to the round line, with the
  same accents; the reason line replaces the current static local-only claim.
- Strings live in `res/values/strings_roadmap_play.xml` (the play copy file) with the `watch_`/
  `cowork_` prefixes, so `RoadmapPlayScreenContractTest` keeps passing (`every referenced string is
  declared`, `no line of the copy file is dead`, `copy stays on the approved prefixes`).
- Copy that becomes untrue when sync ships must change in the same batch: `watch_local_note` and
  `watch_ended_note` (and `watch_intro`'s "one local log") are reworded to describe both states;
  `D_INTEGRATION_AUDIT.md` INT-12 and `PROJECT_INDEX.md` §6 stop saying "both are local logs".

### 4.7 Channel API (shared with §5)

```kotlin
// pairing/RealtimeHub.kt (D). All callbacks are delivered on the coordinator's executor and then
// posted to the main thread by the screen, exactly like LanTransport callbacks.
interface RealtimeSink {
    fun onLink(phase: LinkPhase)                       // LINKING | UP | DOWN
    fun onWatchEvent(event: WirePartyEvent)
    fun onFocusEvent(event: WireFocusEvent)
    fun onPeerSeen(atMs: Long)                          // any authenticated frame
}

object RealtimeHub {
    fun register(sink: RealtimeSink)                    // one sink at a time; null on detach
    fun detach(sink: RealtimeSink)
    fun sendWatch(event: WirePartyEvent): Outcome<Unit>
    fun sendFocus(event: WireFocusEvent): Outcome<Unit>
    fun state(): LinkPhase
}
```

The hub multiplexes both feature entities over the one link, allocates nothing but lamport ticks
(from `SyncStore`), and refuses to send when `state() != UP` — the screen then shows "Connecting" or
"Degraded" rather than pretending. Sending is fire-and-forget with a queue depth of 32; a full queue
degrades the badge and drops the oldest `PRESENCE` first (never a state event).

---

## 5. Co-Working real-time channel

### 5.1 Event schema

```json
{"id":"<sessionId>","phase":"WORK","round":2,"planned":1500000,"startedMono":149800000,
 "at":1730000000000,"lamport":77,"mono":149822013,"actor":"<deviceId>",
 "kind":"PHASE_START","pos":0,"goal":{"done":2,"goal":4},"extra":""}
```

| Kind | Meaning | Applied locally as |
|---|---|---|
| `PHASE_START` | the partner opened a block | `PartnerFocus.phase`, `plannedMs`, local monotonic anchor |
| `PHASE_END` | the partner closed a block | clears the partner block; shows "finished" for 30 s |
| `PAUSE` | the partner paused their timer | `paused = true`, `remainingMsAtPause` computed locally |
| `RESUME` | the partner resumed | `paused = false`, re-anchored at `pos` |
| `GOAL` | partner's counts only (`done`, `goal`) | updates the goal row; **never** a note |
| `PRESENCE` | heartbeat every 10 s | `lastPeerSeenAtMs`; no state change |

`note` is never on the wire (`forbiddenPayloadKeys`), and `focus.event` events are ephemeral: they are
stored in the sync log only if the feature keeps them (retention 200 per day), and never in
`focus_sessions` — the partner's block must not become a local session row, or the local streak and
daily summary (which count only this device's completed WORK sessions) would be corrupted.

### 5.2 `Pomodoro` integration

The partner view is a projection over the existing pure engine, not a second timer:

```kotlin
data class PartnerFocus(
    val phase: FocusPhase, val roundIndex: Int,
    val startedAtLocalMs: Long, val plannedMs: Long,
    val paused: Boolean, val pausedRemainingMs: Long,
    val present: Boolean, val lastSeenAtMs: Long,
)

object CoworkSync {
    fun apply(state: PartnerFocus?, event: WireFocusEvent, nowMonoMs: Long): PartnerFocus?
    fun remainingMs(state: PartnerFocus, nowMs: Long): Long =
        if (state.paused) state.pausedRemainingMs
        else Pomodoro.remainingMs(state.startedAtLocalMs, nowMs, state.plannedMs)
    fun progress(state: PartnerFocus, nowMs: Long): Float   // 0..1, reuses FocusClock.progress maths
    fun isPresent(state: PartnerFocus?, nowMs: Long): Boolean = nowMs - (state?.lastSeenAtMs ?: 0) <= 25_000
}
```

- `PHASE_START`/`RESUME` convert the sender's monotonic `startedMono` into a **local** start instant
  with the §4.3 age mapping, then everything is `Pomodoro.remainingMs(localStart, now, planned)`.
- `PAUSE` stores `pausedRemainingMs = remainingMs(...)` at receive time (clamped ≥ 0) so a paused
  partner timer cannot tick.
- The local session lifecycle is untouched: `repos.startFocusSession` / `finishFocusSession` remain
  the only writers of `focus_sessions`, and the local countdown stays derived from the row.
- The partner row renders `cowork_round_of`-style copy with a separate `cowork_partner_round` string
  ("Round %1$d · %2$s · partner") so the two columns are never confused.

### 5.3 Presence heartbeat and timeout

- While the co-working screen is resumed and the hub is `UP`, send `PRESENCE` every 10 s; renovate on
  any local action (start/end/pause) so the heartbeat never competes with state.
- Timeout: 25 s without any authenticated frame ⇒ `present = false`, badge `Degraded`, reason
  `cowork_badge_note_slow`. 120 s ⇒ badge `Local only` with `cowork_badge_note_same_wifi` (the link
  closed; the run reports `offline`).
- The partner's block is **not** ended by a timeout: a partner who closes the app leaves a paused
  shadow that expires after 30 minutes, and never writes anything to `focus_sessions`.

### 5.4 Apply semantics and truthful copy

- Every received event folds into the `PartnerFocus` state through `CoworkSync.apply`; the UI renders
  from that state only. No optimistic local mutation of the partner's block.
- Goal row: `GOAL` updates `done/goal` counts only; the copy is
  `cowork_partner_goal` = "%1$d of %2$d rounds · partner" and never reveals a note or a task title.
- Not paired: badge `Local only` + `cowork_badge_note_unpaired`; the static `cowork_intro` gets one
  sentence ("Your block is shared only while both phones have the app open."). No screen ever claims
  "live" when the hub is down — `RealtimeStatus.badgeFor(...)` is the only source of the badge.

---

## 6. BOOT_COMPLETED and lifecycle

### 6.1 Boot

`BootReceiver` keeps its manifest contract **exactly** (`ManifestContractTest` pins 5 receivers and
4 filter actions). The sync cue is delivered by an **explicit component intent**, which needs no
filter:

```kotlin
// features/system/SyncRetry.kt (D)
const val ACTION_SYNC_RETRY = "com.pairspace.app.action.SYNC_RETRY"

fun arm(context: Context, atMs: Long)          // AlarmManager.set(RTC, atMs, pendingIntent)
fun cancel(context: Context)                   // no-op when absent
fun pendingIntent(context: Context): PendingIntent  // FLAG_UPDATE_CURRENT or FLAG_IMMUTABLE,
                                                   // explicit Intent(context, BootReceiver::class.java)
fun nextAttemptMs(failures: Int, nowMs: Long): Long // pure, pinned by SyncTriggersTest
```

- `BootReceiver.onReceive` gains one branch: `ACTION_SYNC_RETRY` → `SyncRuntime.onRetryCue(app)`; on
  `BOOT_COMPLETED`/`MY_PACKAGE_REPLACED`/`TIME_SET`/`TIMEZONE_CHANGED` it additionally calls
  `SyncRetry.cancel(app)` and `SyncRuntime.onBoot(app)`, both inside the existing `goAsync()` work.
- `SyncRuntime.onBoot` does exactly two things: reset the in-memory retry counters (the process is
  new anyway) and clear a stale `offline` status only if the last attempt was interrupted by the
  reboot — no alarm is armed at boot, because nothing may run in the background.
- The alarm is **inexact** (`AlarmManager.set`, no `setExact`, no `setExactAndAllowWhileIdle`, no
  `setAlarmClock`) and is armed only while the app is in the foreground (it exists to space out a
  retry loop, not to wake the device). On real background it is cancelled.
- The boot path therefore **arms nothing by itself**: the first foreground trigger after a reboot
  evaluates the TTL and arms the cue. That is the whole reconnect policy after `BOOT_COMPLETED` —
  re-armed, not run in the background — and it is what `SyncRetryTest` pins.

### 6.2 Foreground / background transitions

- `BaseActivity.onResume` (after `AppLock.onScreenResumed(this)`, one added line):
  `runCatching { SyncTriggers.onScreenResumed(app) }`.
- `BaseActivity.onPause` (before `super`, one added line):
  `runCatching { SyncTriggers.onScreenPaused(app) }`.
- The tracker keeps a **set** of resumed activities (same reason as `AppLock`: an activity that
  finishes in `onCreate` never pauses) and debounces the "we are in the background" decision by
  500 ms so an in-app screen transition is not a background event.
- On real background: `coordinator.onBackground()` → close the link, cancel the cue, keep cursors,
  keep the last `ok` status. No status write, no toast, no notification.
- Rotation/recreation is not a background event (the 500 ms debounce), so a running sync survives a
  rotation; the coordinator is held by the process-wide `SyncRuntime`, never by an activity.

### 6.3 App-lock gating

`AppLock.isUnlockedNow(app)` is checked in three places: the trigger decision, the run
precondition, and `onBackground` (nothing cached across a lock). While locked: no link, no alarm,
badge `Local only` with `watch_badge_note_unpaired`/`cowork_badge_note_unpaired` (both screens sit
behind the lock anyway, so this is defence in depth). `FLAG_SECURE` ownership stays in
`BaseActivity`; nothing here touches it.

### 6.4 Socket teardown ordering (normative)

1. Set `runClosing = true` and reject new hub sends with `closed`.
2. Commit nothing further: the last transaction is already durable (cursors are ack-gated).
3. `transport.close()` — idempotent, closes the socket, poisons both queues, joins reader/dispatch
   (≤ 500 ms each) and emits exactly one terminal callback.
4. Drop the frame callback (`onFrame(null)`) and the hub sink.
5. Write the run outcome: `PeerDirectory.markSynced(deviceId, at, status)` (one row update).
6. Arm or cancel the retry cue (foreground only) and clear the single-flight latch **last**, so a
   second trigger that arrives during teardown observes `busy` rather than starting a second link.
7. On `wipeAllData()`, `App` calls `SyncRuntime.shutdown()` **before** the database step (E wires the
   call in the same change that adds the v7 tables, as `B_SYNC_PAIRING.md` §3.5 requires).

### 6.5 Battery and timeout caps

| Cap | Value | Why |
|---|---|---|
| Run budget | 45 s | two phones, two screens; a run must end before a human notices |
| Link budget | `LanTimeouts` (5 s connect, 10 s handshake, 30 s idle, 10 s ping) | unchanged transport policy |
| Reply wait | 10 s per message | bounded liveness |
| Pages / batches per run | 8 / 8 | bounded work per wake |
| Auto-run TTL | 15 min, debounce 30 s | no polling |
| Background sync | none (not even a cue) | policy |
| Wake locks / exact alarms / jobs / services / UDP | none | policy |

---

## 7. Test contract

Everything is JVM (`app/src/test/java/com/pairspace/app/`), offline, with real loopback sockets where
a socket is the thing under test. New classes:

| Class | Kind | Asserts | Pins |
|---|---|---|---|
| `SyncWireTest` | pure | canonical round-trip; rejects duplicate key, unknown key, trailing bytes, wrong type, depth > 6, > 64 keys, lone surrogate, 60 KiB + 1 message, array > 1,000; `op`/`deleted` normalisation; event caps | the whole §1.3 rule list |
| `SyncPolicyTest` | pure | every allowlist name is `ALLOW`; every denylist name is `DENY`; an unknown newer name is `UNKNOWN`; every forbidden payload key is rejected for every entity | the exact sets |
| `SyncPrivacyDenylistTest` | pure + fake store | PRIVATE gift with a marker title ⇒ no event, empty batch; paused cycle ⇒ no event and `flow`/`symptoms` denied; sealed capsule with a marker letter ⇒ null, and a hand-built `capsule.letter` event is a guard violation; a note/media path never appears; the log sink lines contain no marker | the §3.3 table |
| `SyncSerializerTest` | pure + fakes | allowlisted rows produce events with exactly the documented payload keys; deleted rows produce tombstones; a row whose title is user text carries it only in `payload`, never in a log line | B §5.1 matrix |
| `SyncEngineTest` | pure + `InMemorySyncStore` | hello caps; batch building respects events/bytes/message caps; ack advances the watermark; a partial ack advances to the prefix and stops; duplicate ack is a no-op; ack never moves a watermark backwards; pull page validation (`bad_cursor`) | §1.6 |
| `SyncStoreTest` | pure (in-memory) | 200 appends ⇒ 200 distinct lamports; `applyPage` writes rows + cursor or neither; `recordPushed` is monotone | §1.2 invariant |
| `LanSyncRunnerE2ETest` | **real sockets** | two endpoints on `127.0.0.1`: `FakePeerDirectory` + `FakeLanKeySource` + `InMemorySyncStore`; hello → pull → push → ack; both directions converge to the same rows; every `DATA` frame is captured and contains no marker; a mid-run `transport.close()` resumes from the committed cursors; the same batch delivered twice converges once | the acceptance test for §1 |
| `LanSyncReplayTest` | real sockets + scripted peer | duplicate `push`, replayed `push` with an older batch id, out-of-order ack, a `nack denied_entity` (nothing applied) | §1.7, §3.2 |
| `HttpSyncContractTest` | mock server (`SyncMockServer`) | exact request line/path/method/bearer/body for push, pull, health; two-page pull via `pageSize = 2`; 401/403 → `auth`, 409 → `bad_cursor`, 413 → `too_large`, 429 → `rate_limited`, 500 → `http_500`; a malformed body → `bad_response` with nothing applied; disabled config makes zero connections; `http://` to a public host → `tls_required` before any socket | §2 |
| `WatchPartyConvergenceTest` | pure | A→B and B→A delivery produce the same `Party`; duplicates and out-of-order arrival converge; `(lamport, actor, seq)` order; clock skew (peer wall 10 min off) never moves the position backwards; a stale `PRESENCE` changes nothing; retention keeps `END`; the six kinds map as documented | §4 |
| `CoworkConvergenceTest` | pure | the six kinds fold to the documented `PartnerFocus`; pause freezes `remainingMs`; presence timeout at 25 s / 120 s; a partner note never appears; local `focus_sessions` untouched by remote events | §5 |
| `RealtimeStatusTest` | pure | `badgeFor` returns the exact four states for the documented inputs; `reasonFor`; the exact badge strings are `Local only` / `Connecting` / `Live` / `Degraded` | §4.6 |
| `LwwConflictSurfacingTest` | pure | same lamport, both live, different content ⇒ `conflicts` has the row and the deterministic winner is applied **identically in both directions**; a tombstone wins a tie; resolution writes `max + 1` and then wins | `SyncMerge` policy |
| `SyncTriggersTest` | pure | TTL/backoff/debounce/manual/locked/paired matrix; `nextAttemptMs`; a privacy fault is not auto-retried; a boot cue is never consumed in the background | §1.9/§6 |
| `SyncRetryTest` | static + pure | `BootReceiver` accepts the new action and still declares exactly the four filter actions; no new receiver/activity/permission in the manifest; no `setExact`/wake lock/job in the sync sources | `ManifestContractTest` stays untouched |

Updated existing tests (owned by E unless marked):

- `RoadmapPlayScreenContractTest` — the badge strings are referenced by both screens, the copy file
  has no dead line, prefixes hold, the forbidden-term scan still passes.
- `ExportDeleteContractTest` / `ExportDeleteGapTest` — v7 (E): 36 tables, 35 export keys, version 7,
  and no `keys_wrapped` / `a2b` / `b2a` / `confirm` / token in the export. `ExportDeleteGapTest`'s
  boot assertion (the receiver re-arms both reminders and refreshes both widgets) still holds: the
  sync calls are additive inside the same `goAsync()` block.
- `ManifestContractTest` — **no change expected**; the batch asserts the pins still hold (46
  activities, 5 receivers, 10 permissions, no `usesCleartextTraffic`).
- `NetworkPolicyTest` / `NoTrackingSdkTest` — unchanged, asserted untouched.
- `PROJECT_INDEX.md` §4 test totals: measured after the suite runs, never forecast.

### 7.1 Emulator / device smoke checklist

| # | Device setup | Steps | Expected |
|---|---|---|---|
| 1 | two phones on the same Wi-Fi, paired | open both apps, `Paired phones` on each, tap "Sync now" | the row shows "Synced just now" and status "Ready"; no crash, no stale conflict |
| 2 | same pair | send a chat message on A, sync on B, open B's chat | message present exactly once; no duplicate after a second sync |
| 3 | same pair | disable Wi-Fi on B, sync on A | status "Sync paused — connect both phones to the same Wi-Fi" (the existing copy); no crash, no socket leak |
| 4 | same pair | put A in the background mid-sync | the run stops; B sees `peer_closed` in its log only; re-entering the app resumes |
| 5 | app lock ON | lock the app, background it, return | no sync while the gate is up; sync starts after unlock |
| 6 | two phones, both apps open | open the watch party on both, play on A, seek on B | both show the same state within ~1 s; badge "Live" on both |
| 7 | same | kill B's app, keep watching on A | A's badge goes "Degraded" after ~15 s; actions still apply locally |
| 8 | same | re-open B | badge returns to "Live" without a duplicate timeline row |
| 9 | same | pause on A, resume on B while a clock differs by 5 min | the countdown stays continuous, never jumps or rewinds |
| 10 | co-working on both | start a block on A | B shows the partner block and the goal row; no note text crosses |
| 11 | unpaired install | open watch party and co-working | badge "Local only" + the unpaired reason line, never "Live" |
| 12 | emulator + host mock server | set the remote sync URL to `http://10.0.2.2:<port>`, token, enable; "Test connection" | health OK; a remote sync round trip lands the same rows; with the mock stopped the row reads "Sync paused" and nothing hangs |
| 13 | emulator only | rotate during a sync; press Home mid-run | the run survives rotation; Home stops it cleanly; no ANR, no thread leak in `adb shell ps -T` |

Two real phones are required for 1–10 (two emulators cannot see each other on their own virtual
routers); 12–13 run on one emulator against the host mock server.

---

## 8. Task breakdown and ordering

Two implementation agents, disjoint write scopes. Every new Kotlin file carries the SPDX header.

### 8.1 Agent D — engine (runner, remote provider, privacy boundary, lifecycle plumbing)

Write scopes (advisory, workspace-relative):

```
src/app/src/main/java/com/pairspace/app/pairing/
src/app/src/main/java/com/pairspace/app/data/SyncSettings.kt
src/app/src/main/java/com/pairspace/app/features/system/SyncRetry.kt
src/app/src/main/java/com/pairspace/app/features/pairing/LanNetworkInfo.kt
src/app/src/main/java/com/pairspace/app/providers/RemoteProviders.kt             (additive only)
src/app/src/main/java/com/pairspace/app/features/settings/ProviderSettingsActivity.kt
src/app/src/main/java/com/pairspace/app/ui/Theme.kt                              (two lifecycle lines)
src/app/src/test/java/com/pairspace/app/{SyncWireTest,SyncPolicyTest,SyncPrivacyDenylistTest,SyncSerializerTest,SyncEngineTest,SyncStoreTest,LanSyncRunnerE2ETest,LanSyncReplayTest,HttpSyncContractTest,SyncTriggersTest,SyncRetryTest,LwwConflictSurfacingTest,SyncMockServer}.kt
```

D must **not** edit `data/Db.kt`, `data/Repositories.kt`, `data/SettingsStore.kt`, `App.kt`,
`core/TokenCipher.kt`, `res/values/strings_roadmap_play.xml`, or either real-time screen — those are
E's.

Order (each step ends green and independently useful):

1. **Pure wire + policy**: `SyncWire`, `SyncPolicy`, `SyncPolicyTest`, `SyncWireTest`.
2. **Pure engine**: `SyncStore` (interface + in-memory), `SyncEngine`, `SyncSerializer`,
   `SyncEngineTest`, `SyncStoreTest`, `SyncSerializerTest`.
3. **Privacy proof**: `SyncPrivacyDenylistTest` (must pass before any socket code is written).
4. **Link + session**: `LanSyncLink`, `SyncSession`, `LanSyncRunnerE2ETest`, `LanSyncReplayTest`
   (real sockets, in-memory stores, fakes from `PeerDirectory.kt`), plus the additive
   `LanTransport.remoteAddress` accessor.
5. **Remote path**: `HttpJson.requestText`, `HttpSyncProvider`, `SyncSettings`,
   `ProviderSettingsActivity` section, `SyncMockServer`, `HttpSyncContractTest`, `SyncRetryTest`.
6. **Triggers/lifecycle**: `SyncTriggers`, `SyncCoordinator` (`SyncController`), `SyncRetry`,
   `LanAddress` + `LanNetworkInfo`, `BaseActivity` hooks, `SyncTriggersTest`; the process-wide
   `SyncRuntime` holder lives in `pairing/SyncCoordinator.kt` (Android-free: it takes the interfaces
   `App` supplies) and exposes `shutdown()` for E's wipe hook.
7. Docs touched by D: none beyond the code comments; `PROJECT_INDEX.md` §1/§2/§4/§9 notes are made
   once at integration with E (avoid two agents editing one file).

### 8.2 Agent E — v7 persistence, real-time engine and UI badges

Prerequisite: `E_V7_PERSISTENCE.md`'s data layer (or at minimum the `SyncStore` implementation and
the `PairingEnvironment` install). E's second batch is the real-time work; the two are ordered
inside E's own branch.

Write scopes:

```
src/app/src/main/java/com/pairspace/app/data/{Db.kt,Repositories.kt,SettingsStore.kt,SqliteSyncStore.kt,SqlitePairingEnvironment.kt}
src/app/src/main/java/com/pairspace/app/App.kt
src/app/src/main/java/com/pairspace/app/core/{TokenCipher.kt,PeerKeyVault.kt}
src/app/src/main/java/com/pairspace/app/domain/WatchParty.kt                    (PRESENCE, mergedOrder, fold)
src/app/src/main/java/com/pairspace/app/domain/CoworkSync.kt                    (new, pure)
src/app/src/main/java/com/pairspace/app/domain/RealtimeStatus.kt               (new, pure badge mapping)
src/app/src/main/java/com/pairspace/app/features/watchparty/WatchPartyActivity.kt
src/app/src/main/java/com/pairspace/app/features/coworking/CoWorkingActivity.kt
src/app/src/main/res/values/strings_roadmap_play.xml
src/app/src/test/java/com/pairspace/app/{WatchPartyConvergenceTest,CoworkConvergenceTest,RealtimeStatusTest,ExportDeleteContractTest,ExportDeleteGapTest,Phase1SchemaContractTest,RoadmapPlayScreenContractTest}.kt
```

`LinkPhase` is declared in `domain/RealtimeStatus.kt` (a plain enum, no Android type), so the domain
layer never imports `pairing/`; `pairing/RealtimeHub` and the screens both use that one enum.

E must **not** edit `pairing/**`, `providers/**`, `ProviderSettingsActivity`, `BaseActivity` or the
test files D owns.

Order:

1. **v7 data** (existing E plan): tables, DAO, `SqliteSyncStore implements SyncStore`, peer cursors,
   `PeerKeyVault`, export/wipe pins, `PairingEnvironmentRegistry.install` in `App.onCreate`,
   `App.wipeAllData()` closes `SyncRuntime` first.
2. **Real-time domain**: `PartyEventKind.PRESENCE`, `WatchParty.mergedOrder/fold`,
   `CoworkSync`, `RealtimeStatus`, and their pure tests (no Android, no sockets). This can be written
   in parallel with D's steps 1–4 because it only needs the wire shapes in §4.1 and §5.1.
3. **Screen wiring** (after D's §8.1 step 4 lands): both screens register a `RealtimeSink`, render
   the badge from `RealtimeStatus`, replace the static local-only copy, save/restore the badge state
   where it matters (it is derived, so only the draft fields are saved, as today).
4. **Copy + copy tests**: badge strings, reworded `watch_local_note`/`watch_ended_note`, contract
   test updates.
5. **Integration**: `App` install + wipe hook, remote-sync section visible only when D's provider is
   present, docs (`PROJECT_INDEX.md` §1/§2/§4/§6/§9, `CHANGELOG.md`, `docs/LAN_PAIRING.md` status,
   `D_INTEGRATION_AUDIT.md` INT-11/INT-12).

### 8.3 Dependency and gate table

| Step | Owner | Depends on | Gate |
|---|---|---|---|
| Wire + policy + engine + privacy tests | D | — | `SyncWireTest`, `SyncPolicyTest`, `SyncEngineTest`, `SyncPrivacyDenylistTest` green |
| Loopback runner e2e | D | step above | `LanSyncRunnerE2ETest`, `LanSyncReplayTest` green with real sockets |
| HTTPS provider + mock | D | wire/engine | `HttpSyncContractTest`; remote disabled by default |
| Triggers/lifecycle | D | coordinator | `SyncTriggersTest`, `SyncRetryTest`; manifest pins untouched |
| v7 data layer | E | E's own note | `ExportDeleteContractTest` (36/35/7) green |
| Real-time domain + badges | E | wire shapes (parallel OK) | `WatchPartyConvergenceTest`, `CoworkConvergenceTest`, `RealtimeStatusTest` |
| Screen wiring | E | D step 4 | both screens show the four badges; `RoadmapPlayScreenContractTest` green |
| Integration + docs | E | all | full gate: `clean assembleDebug testDebugUnitTest assembleRelease lintDebug` via `src/build.ps1` |

The final gate is always the repository's offline gate; no step in this design adds a dependency, a
network resource or a generated artifact.

---

## 9. Risks and decisions still open

1. **Address hints.** The resumed link needs a peer address, and the pairing screen is the only place
   that has one. This design stores it in `pairspace_settings` on the first established link (dialer
   or listener) and fails `offline` with repair copy when it is missing. If the listener's
   `remoteAddress` is null on a device, the pair needs one more pairing-screen link; a later
   refinement is a small QR/manual-address row in `PeersActivity`.
2. **`sync_events` growth.** A per-row lamport and full history make the sync log the largest table.
   The retention rule (5,000 rows / 90 days, never above the push watermark) is E's to implement and
   test; the runner only refuses to advance a watermark past a pruned row.
3. **Real-time volume.** `watch.event` and `focus.event` are append-only streams over the same
   request/ack path as bulk content. A long watch night produces ~1 event per second at most, well
   inside the batch caps, but the channel keeps its own 200-event window so the bulk runner never
   starves.
4. **Capsule and album metadata** stay denied in this phase even though the gate predicates exist.
   Enabling them is a deliberate later change with its own copy ("Only the title and the date travel,
   never the letter").
5. **Presence and privacy.** A `PRESENCE` frame reveals "the app is open", which the two paired people
   already know. It carries no content, no screen name and no location, and is never persisted.
6. **Remote relay trust.** The optional server sees the same envelope a LAN peer sees (ciphertext only
   if the operator terminates TLS at the expected endpoint); the bearer is a shared operator
   credential, not an account. Self-hosting is the intended use, and the feature stays off by default.
7. **Two-emulator LAN.** Two AVDs cannot reach each other on their own virtual routers, so the smoke
   checklist uses two real phones for the LAN cases and one emulator for the HTTPS/mock and lifecycle
   cases. The loopback JVM suite covers the protocol itself.
8. **Derived badge on return.** The badge is derived, not persisted, so a process death re-derives
   it. The trade-off is that "Degraded" can flash for one frame on return; the screen debounces the
   first frame by 300 ms.
