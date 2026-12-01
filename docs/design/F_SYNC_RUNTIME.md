# F — Sync runtime: LAN content runner, HTTPS provider, real-time channels, lifecycle

Status: **design only. No source, manifest, resource, schema or test file has been edited for this
document.** It is the implementation contract for the batch that turns the paired link into a
content-sync runtime and makes the watch-party and co-working surfaces genuinely shared.

Read first: [`PROJECT_INDEX.md`](../../PROJECT_INDEX.md), [`../LAN_PAIRING.md`](../LAN_PAIRING.md),
[`B_SYNC_PAIRING.md`](B_SYNC_PAIRING.md) (protocol, merge and remote contract — still authoritative
for the wire and the engine), [`E_V7_PERSISTENCE.md`](E_V7_PERSISTENCE.md) (v7 tables, ledger,
`SyncPrivacy`, export/wipe — authoritative for storage and the entity matrix),
[`A_SCHEMA_DOMAIN.md`](A_SCHEMA_DOMAIN.md), [`D_INTEGRATION_AUDIT.md`](D_INTEGRATION_AUDIT.md)
(open items INT-11 and INT-12), [`AGENTS.md`](../../AGENTS.md).

`E_V7_PERSISTENCE.md` landed while this note was being written and explicitly asks for a decision on
the storage shape. §0.1 below records the resolution (this note adopts E's shape) so the two can be
implemented together without a second negotiation.

---

## 0. What exists today, and what this document adds

Already in the tree (and not changed by this design):

| Layer | Code | State |
|---|---|---|
| Crypto | `pairing/PairingCrypto.kt` | P-256 ECDH, HKDF-SHA256, AES-256-GCM, strict `decodePublicKey`, constant-time compare |
| Framing | `pairing/FrameCodec.kt` | u32 length prefix, 64 KiB cap, AAD `1\|dir\|seq`, strict `decode` |
| Replay | `pairing/ReplayWindow.kt` | 64-frame accept-then-commit window |
| Merge | `pairing/SyncMerge.kt` | `(lamport, tombstone, deviceId)` LWW, `(id, deviceId)` replay keys, `MergeResult.conflicts` |
| Transport | `pairing/LanTransport.kt` | one link attempt, PAIR/RESUME, per-direction sequence counters, 8-frame pipeline, 60 KiB envelope cap (`MAX_SYNC_ENVELOPE_BYTES`), one terminal callback |
| Seams | `pairing/PeerDirectory.kt` | `PeerInfo`, `PeerDirectory`, `SyncController`, `SyncReport`, `SyncConflict`, `PairingEnvironment`, in-memory fakes |
| Domain | `domain/{WatchParty,Pomodoro,GiftVault,CapsuleLock}.kt` | pure engines; the privacy gates already exist (`GiftVault.isSyncable`, `CapsuleLock.canOpen`, `CycleMeta.sharingPaused`) |
| Screens | `features/pairing/PeersActivity.kt`, `features/watchparty/WatchPartyActivity.kt`, `features/coworking/CoWorkingActivity.kt` | private, capture-guarded, already call `SyncController.syncNow`, already render the status vocabulary |
| System | `features/system/BootReceiver.kt` | the four reboot/clock actions; the manifest inventory is pinned at 5 receivers |

Missing, and what this note specifies:

1. a **content-sync runner** over `LanTransport` (hello → pull → push → ack, ack-gated watermarks,
   idempotency, resume, backoff, foreground-only triggers);
2. the **HTTPS sync provider** (Phase 4 of `B_SYNC_PAIRING.md`) over `HttpURLConnection` with an
   offline mock server contract;
3. the **runner-side privacy gate** (the serializer and the policy object are E's; this note adds the
   last check before a frame leaves and the proof that it holds);
4. a **real-time channel** for watch party and co-working on the same link (ordering, clock handling,
   retention, UI badges);
5. the **boot / lifecycle** rules that keep all of it foreground-only, reconciled with E's
   `PeerReconnect`;
6. the **test contract** and the **D/E task split**.

Hard rules inherited from the repository (constraints on the implementation, not wishes):

- no new dependency, no service, no job, no worker, no discovery broadcast, **no new permission**
  (LAN needs the declared `INTERNET`; the remote path reuses `ACCESS_NETWORK_STATE`);
- `res/xml/network_security_config.xml` is **not touched**: HTTPS everywhere, cleartext only for
  `10.0.2.2`, `localhost`, `127.0.0.1`;
- no new activity and no new receiver: `ManifestContractTest` pins 46 activities, 5 receivers and
  exactly 10 permissions, and this design adds **zero** of either;
- every new prefs key is wiped by `SettingsStore.clearAll()` (the whole `pairspace_settings` file is
  cleared); no secret and no cursor is exported;
- every new Kotlin file starts with `// SPDX-License-Identifier: Apache-2.0`;
- user-facing copy avoids blame, epoch-0 dates, and states the current truth about pairing.

### 0.1 Reconciliation with `E_V7_PERSISTENCE.md` (the storage decision)

`E_V7_PERSISTENCE.md` §0.4 records four disagreements between its v7 shape and an earlier draft of
this note's §1.2, and gates its own data work on a lead decision. **This note now adopts E's shape**;
the earlier draft was written against `B_SYNC_PAIRING.md` §3.1, which E supersedes. Concretely:

| Concern | Adopted rule (E) |
|---|---|
| Tables | v7 adds **four** tables: `peers`, `peer_watermarks`, `peer_replay`, `sync_events` (38 total) |
| Cursor | `SyncCursor(lamport, lastEventId)` **per entity**, stored in `peer_watermarks` |
| Ledger identity | `sync_events.event_id` (a ULID minted once by its origin) is the idempotency key; the entity **row id travels inside the payload** and is what `SyncMerge` keys on |
| Tombstones | `sync_events.op = "delete"`; the `SyncEvent.deleted` flag is derived on read |
| Export | `peers` + `syncWatermarks` (33 → 35 keys); `sync_events` and `peer_replay` are documented internal exclusions |
| Policy | `pairing/SyncPrivacy.kt` (E's D1) and `pairing/DeltaSerializer.kt` (E's D5) are the only policy and the only producer |
| Ledger | `pairing/SyncLedger.kt` (interface) + `data/DbSyncLedger.kt` (implementation) |
| Schedule | `pairing/SyncSchedule.kt` (E's D2) owns debounce/backoff; `PeerReconnect` + `SyncRuntime` own the effects |

So this note **adds no table, no column, no export key and no second serializer**. What it adds on top
of E is the runner, the remote provider, the frame codec, the real-time channel, and the two
runner-side checks that a page really is safe before it is acked.

Owner naming differs between the two notes and must not be confused: E calls its data/wiring agent
**C** and its pure-`pairing/` agent **D**. This note calls the sync-engine agent **D** and the
persistence + real-time agent **E**. §8.3 carries the mapping; **file ownership is the authority**.

---

## 1. LAN content sync runner

### 1.1 File map

This note creates exactly these files (everything else is E's, marked *extend* where the batch adds
to an existing file):

| File | Owner | Role |
|---|---|---|
| `…/pairing/SyncWire.kt` | D | the one strict codec for every sync message (hand-written; `org.json` is unusable in the JVM test runtime) |
| `…/pairing/SyncGuard.kt` | D | the last check before a frame leaves and before a page is applied: size, id, entity verdict, declared caps |
| `…/pairing/SyncBridge.kt` | D | the narrow ledger view the runner codes against (interface + in-memory implementation) |
| `…/pairing/SyncSession.kt` | D | the message-driven session state machine over one link |
| `…/pairing/LanSyncLink.kt` | D | `send(Data)` / match-by-`rid` adapter over `LanTransport` |
| `…/pairing/RealtimeHub.kt` | D | real-time multiplexer for the two channels (§4.7) |
| `…/pairing/LanAddress.kt` | D | pure IPv4 parse / same-subnet maths |
| `…/pairing/SyncCoordinator.kt` | D | `SyncController` implementation: single-flight, foreground gate, status writes, run budgets |
| `…/features/pairing/LanNetworkInfo.kt` | D | Android-side Wi-Fi IPv4 + netmask lookup |
| `…/data/SyncSettings.kt` | D | **remote-sync only** config (`syncRemoteEnabled`, `syncBaseUrl`, `syncToken`, per-peer address hints) in the existing `pairspace_settings` file |
| `…/providers/RemoteProviders.kt` | D *(extend)* | `HttpJson.requestText(...)` + `HttpSyncProvider` |
| `…/features/settings/ProviderSettingsActivity.kt` | D *(extend)* | "Remote sync" section |
| `…/pairing/LanTransport.kt` | D *(extend, additive)* | `val remoteAddress: String?` read-only accessor |
| `…/ui/Theme.kt` (`BaseActivity`) | D *(extend, 2 lines)* | foreground hooks (§6.2) |

Everything in `pairing/` stays **Android-free** (`java.*` only), exactly like `LanTransport`, so the
whole runner is exercisable from the JVM suite with real loopback sockets.

### 1.2 The storage contract the runner consumes

The runner never touches SQL. It codes against one interface, `SyncBridge`, which E's data layer
implements over the v7 tables (E §0.4's adapter table is the implementation note):

```kotlin
/** One cursor of one entity for one peer: lamport plus the tie-breaking event id. */
// SyncCursor(lamport, lastEventId) is E's type (pairing/PeerRepository.kt); reused, not redeclared.

/** One ledger row as the runner sees it: the ledger id plus the merge-shaped event. */
data class LedgerRow(val eid: String, val event: SyncEvent)

interface SyncBridge {

    /** This install's device id (E: settings.syncDeviceId, never the user id). */
    fun localDeviceId(): String

    /** Entity keys that have ledger rows or watermarks — what the hello declares. */
    fun entities(): Set<String>

    /**
     * Rows of [entity] originating at [originDevice] with (lamport, eid) > [cursor], ordered.
     * [pendingOnly] narrows to rows with `applied_at IS NULL` (the push side); the responder side
     * passes `false` and its own device id.
     */
    fun rowsAfter(
        originDevice: String,
        entity: String,
        cursor: SyncCursor,
        pendingOnly: Boolean,
        limit: Int,
    ): List<LedgerRow>

    /** Inbox insert of a pulled page; INSERT OR IGNORE on the ledger id, returns rows written. */
    fun storeInbound(peerDeviceId: String, rows: List<LedgerRow>): Outcome<Int>

    /**
     * One transaction: mark [appliedEids] applied, advance [cursors], write [status] and the stamp.
     * A pull page passes the page's cursors; a push ack passes the entity's `through` cursor, and
     * that single call is what "the watermark advanced" means (E's `markApplied` + `peer_watermarks`).
     */
    fun commitPage(
        peerDeviceId: String,
        cursors: Map<String, SyncCursor>,
        appliedEids: Collection<String>,
        status: String,
        atMs: Long,
    ): Outcome<Int>

    /** One Lamport tick per appended row (E's invariant), monotone across restarts. */
    fun nextLamport(): Long

    /** E's ledger retention: 5,000 rows / 90 days, never a row above a push watermark. */
    fun prune(atMs: Long)
}
```

Requirements this note places on E's side (all already in `E_V7_PERSISTENCE.md`; restated so the
runner has a written contract):

1. `commitPage` is one `SQLiteDatabase` transaction covering the applied marks, the per-entity
   cursors and the status (E §3.3). A crash can neither skip a page nor advance a cursor for a page
   that was not committed. A push ack and a pull page use the same call, which is why the watermark
   rule cannot differ between them.
2. The Lamport allocator writes one tick per appended row and never repeats it (E §0.4). The sweep
   test appends 200 rows and asserts 200 distinct lamports.
3. `origin_device` is stored on every row and is the echo filter: a row whose origin is the local
   device is never pushed back to the peer that relayed it.
4. `sync_events.payload` is `FieldCipher` ciphertext at rest; the bridge decrypts and hands the runner
   plaintext, and the runner never logs it (§3.4).
5. `event_id` is the idempotency key; `INSERT OR IGNORE` makes a retried batch a no-op.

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
`LanTransport.MAX_SYNC_ENVELOPE_BYTES` (60 KiB), under `MAX_DATA_BYTES` (65,496). Authentication,
replay window, sequence exhaustion and the idle policy are inherited unchanged — the runner never
touches a socket, a nonce or a sequence number.

Canonical shapes (key order is normative; the decoder rejects any other order, an unknown key, a
duplicate key, a wrong type, or trailing bytes). Cursors are **per entity**, matching E's
`peer_watermarks`:

```json
{"v":1,"t":"hello","rid":"5f2c9a0d7b1e4c63","device":"b9d3…","proto":["sync/1"],
 "entities":["chat.message","watch.event"],
 "caps":{"events":200,"batchBytes":49152,"payloadBytes":32768,"page":200},
 "pull":{"chat.message":{"lamport":41,"id":"01J…"},"watch.event":{"lamport":9,"id":"01J…"}},
 "push":{"chat.message":{"lamport":77,"id":"01J…"}},
 "mono":149822013,"wall":1730000000000}

{"v":1,"t":"pull","rid":"…","entity":"chat.message","since":{"lamport":41,"id":"01J…"},"limit":200}

{"v":1,"t":"pull.ok","rid":"…","entity":"chat.message","rows":[ROW,…],
 "next":{"lamport":79,"id":"01J…"},"more":false}

{"v":1,"t":"push","rid":"…","entity":"chat.message","batch":"2f0b7c…","rows":[ROW,…],
 "through":{"lamport":93,"id":"01J…"}}

{"v":1,"t":"push.ack","rid":"…","entity":"chat.message","batch":"2f0b7c…","applied":12,
 "through":{"lamport":93,"id":"01J…"}}

{"v":1,"t":"nack","rid":"…","code":"denied_entity","detail":"entity not allowlisted","terminal":true}

{"v":1,"t":"bye","rid":"…","code":"ok"}

ROW = {"eid":"01J8…","id":"<entity row id>","entity":"chat.message","op":"upsert",
       "device":"b9d3…","lamport":42,"at":1730000000000,"payload":{"…":"…"}}
```

`SyncWire` rules (`SyncWireTest` pins every one):

- messages ≤ 60 KiB; one message carries rows of **one** entity; ≤ `caps.events` rows per message;
  one row ≤ 8 KiB on the wire;
- payload object: depth ≤ 4, ≤ 64 keys, string values ≤ 4,096 chars, no floats, numbers are decimal
  `Long` only, no `null` inside arrays;
- strings: only `\" \\ \/ \b \f \n \r \t \uXXXX` escapes; rejects a lone surrogate, a raw control
  character and invalid UTF-8;
- arrays ≤ 1,000; objects ≤ 64 keys; no duplicate key at any depth; unknown key at the top level or in
  a `ROW` is a decode failure (`sync_protocol`);
- `eid` and `id` are 1..128 printable ASCII characters; `op` ∈ {`upsert`, `delete`}; a delete carries
  an empty payload object (the merge only needs the tombstone);
- `SyncMerge` consumes the decoded `SyncEvent` (row id, entity, op→deleted, payload, lamport,
  device) unchanged; the ledger id `eid` is the runner's idempotency key and is not part of
  `SyncMerge`'s order.

Capability and cap values (normative; `SyncCaps` in `SyncWire.kt` exposes exactly these):

| Constant | Value | Enforced where |
|---|---|---|
| `SYNC_PROTOCOL` | `"sync/1"` (single entry in `hello.proto`) | a peer without it is `sync_caps_unsupported` |
| `MAX_MESSAGE_BYTES` | 60 KiB | `SyncWire` encode **and** decode (before allocation) |
| `MAX_EVENTS_PER_BATCH` | 200 | batch build, `hello.caps.events`, receive validation |
| `MAX_LEDGER_BATCH_EVENTS` | 500 | E's `SyncPrivacy` ceiling; only the HTTPS provider may use it (256 KiB request) |
| `MAX_BATCH_BYTES` | 48 KiB | batch build (`hello.caps.batchBytes`) |
| `MAX_ROW_WIRE_BYTES` | 8 KiB | encode, receive validation |
| `MAX_PAYLOAD_BYTES` | 32 KiB | encoder refusals, `SyncGuard`, receive validation |
| `PULL_PAGE_SIZE` | 200 | pull request `limit`, responder page |
| `MAX_MESSAGES_PER_RUN` | 96 | session budget (≈ 2 per entity plus pushes) |
| `MAX_RUN_MS` | 45 s | session deadline |
| `SYNC_REPLY_TIMEOUT_MS` | 10 s | per-message wait |

Effective caps are `min(own, peer normalised)`: a smaller announced cap is obeyed, a larger one is
clamped **down** to these values, and a missing or malformed `caps` object is `sync_caps_unsupported`.

### 1.4 Session flow

Both endpoints run the **same** flow after `onEstablished`; there is no leader. The runner is a
message-driven state machine on one coordinator thread, so no `SyncSession` state is shared.

```text
IDLE
 └─ prerequisite (paired, verified, unlocked, foreground, single-flight, Wi-Fi IPv4)
     └─ LISTEN or DIAL ──LanTransport RESUME──> ESTABLISHED
         └─ HELLO (both, immediately; no other message may precede it)
             └─ PULL: for each declared entity, page from own watermark
             └─ PUSH: for each declared entity, batches of outbox rows
         └─ both sides drained → send bye → close transport → status "ok", lastSyncAt = now
FAILED(code) → close transport → write status → next run per SyncSchedule
```

Rules:

- The link is **always** `LanMode.RESUME`. The runner never pairs; a missing or unverified peer row
  ends the run before any socket work (`offline` + "Pair the other phone first"). Pairing stays in
  `PairingActivity`, exactly as `B_SYNC_PAIRING.md` §4.1 specifies.
- One endpoint dials and one listens, deterministically: `role` comes from the persisted
  `StoredPeer.selfRole`; the endpoint with the **lexicographically smaller device id dials**
  (`peerHost` = the peer's last-known IPv4, `peerPort` = last-known port) and the other **listens**
  (`peerHost = null`, `bindAddress` = own Wi-Fi IPv4, port `PairingCode.DEFAULT_PORT`). The address
  hints live in `data/SyncSettings.kt` and are written on every established link: the dialer knows the
  address it used, the listener reads `LanTransport.remoteAddress`. If the dialer has no hint yet,
  both ends listen and the run ends `offline` with "Open Paired phones and sync once more"; the
  recovery is a pairing/resume link, which captures both addresses again.
- The declared entity set for a run = `SyncBridge.entities()` of both sides (from `hello.entities`),
  restricted to `SyncPrivacy`'s allowlist. An entity that neither side has is never mentioned.
- Message ordering: `hello` first, then pulls and pushes interleave for different entities; at most
  one message is in flight per direction (the transport pipeline is 8 deep, the runner uses 1 for
  data and leaves the rest to pings). Waits are bounded by `SYNC_REPLY_TIMEOUT_MS`.
- A data message before `hello` is `sync_protocol` (terminal). A peer whose `proto` does not contain
  `sync/1` gets `sync_caps_unsupported` and **no cursor is touched**.
- Hitting the run budget ends the run as `ok` with work left for the next TTL/manual run (never a
  failure).

### 1.5 Pull: per-entity watermarks, pagination, transactional apply

- A pull answers for **one entity**. The responder returns rows of that entity from its ledger whose
  `origin_device` is the responder and whose `(lamport, eventId) > since`, ordered ascending, page
  ≤ `min(caps.page, 200)`. Echo is impossible: our own-origin rows are filtered out on the responder
  side and again on the requester side.
- The requester validates the response before touching a row: every `device` equals the peer's id, no
  duplicate `eid` in the page, ascending order, `next` ≥ the newest row's cursor, page size within
  caps, and every row passes `SyncGuard.inbound(row)`. A violation is `sync_bad_cursor` (terminal,
  nothing applied).
- Apply is three ordered calls, with exactly one transaction:
  1. `SyncBridge.storeInbound(peer, rows)` — `INSERT OR IGNORE` by `eid`, rows land with
     `applied_at IS NULL` (idempotent, so a replay is a no-op);
  2. the **appliers** run for the winners `SyncMerge.merge(localVersions(page ids), rows)` selected —
     one idempotent upsert/delete per entity, through the normal repository methods (so `FieldCipher`
     and the user-visible side effects happen exactly as for a local write);
  3. `SyncBridge.commitPage(peer, cursors + (entity → next), appliedEids, status, now)` — the single
     transaction that marks the rows applied, advances the cursor and writes the status.
  A crash after (2) and before (3) re-runs the appliers on the next pull; because every applier is an
  idempotent upsert/delete keyed by the row id, re-running is safe and the cursor is still honest.
  Conflicts are collected for the report (§1.11) and never auto-resolved beyond the deterministic
  winner `SyncMerge` already picked.
- **Applier gap (flagged for the lead).** `E_V7_PERSISTENCE.md` specifies the ledger, the producer and
  the merge but not the registry that writes a winner back into `messages`/`gifts`/`watch_events`/…;
  this note requires one `SyncApplier` per allowlisted entity (E's half, same batch as
  `DeltaSerializer`), registered in a `Map<String, SyncApplier>` and pinned by a test that every
  allowlisted entity has an applier. Without it a pulled page is stored and never visible, which would
  look like a sync failure in the smoke checklist.
- The entity's pull watermark advances only to the `next` of the page just committed. A page that
  fails to decode, fails validation or fails a guard advances nothing.

### 1.6 Push: per-entity delta batches and the ack gate

- The start cursor of an entity's push stream = `max(own push watermark, peer.hello.pull[entity])`.
  The second term is an optimisation; correctness does not depend on it.
- Batch build: outbox rows of that entity after the cursor, greedily up to `caps.events` (200) **and**
  `caps.batchBytes` (48 KiB) **and** one 60 KiB message; `through` = the cursor of the last row;
  `batch` = 16 random hex bytes identifying this attempt group.
- The ack is the only authority:

  | ack | meaning | what the runner does |
  |---|---|---|
  | `applied = n`, `through = C` | the peer committed the whole batch | `commitPage(peer, {entity → C}, eids, "ok", now)`; continue if more |
  | `applied < n`, `through = C` | the peer committed a prefix and skipped the rest (reserved/newer entity) | same call with the prefix's `C` and eids; **stop this entity**, the rest waits for the next run |
  | `nack terminal` | hard stop (`denied_entity`, `sync_protocol`, `bad_cursor`) | **no** watermark change and **no** `applied_at`; status `error:<code>`; the batch stays queued |

- That `commitPage` call is the only way a push watermark moves, so it is monotone by construction
  (a duplicate ack, an out-of-order ack or a replayed ack is a no-op because the cursor compare is
  forward-only and the ledger ids are already applied).
- The runner never advances a watermark optimistically, before the ack, or from local state.
- A timeout after a partial write is safe: the next run re-pushes from the unchanged watermark and the
  peer de-duplicates by `eid`.

### 1.7 Idempotency

Four independent mechanisms, each with a test:

1. **Ledger identity** `eid` — `INSERT OR IGNORE` on the event id; replaying a batch converges.
2. **Merge identity** `(row id, origin device)` — `SyncMerge` ignores a repeat, so a duplicate that
   somehow reaches the merge is still a no-op.
3. **Batch id** — the peer remembers `(peerDeviceId, entity, batch) → through` for the lifetime of the
   link, so a duplicated `push` (a retried message after a slow ack) is answered from that memo.
4. **Session identity** — fresh resume keys and a fresh sequence space per connection, plus E's
   session-tagged replay mirror: a frame from an earlier session cannot be accepted in a later one.

### 1.8 Resume after a disconnect

The runner persists **nothing** about an in-flight session. All durable state is the ledgers, the
per-entity watermarks and the status columns. Therefore:

- a drop between pages → the next run re-hellos with the last committed watermarks and continues;
- a drop after `push.ack` but before the `commitPage` call → the watermark is older than reality; the
  batch is re-sent, the peer de-duplicates and acks again;
- a drop mid-batch → nothing was applied and nothing advanced on our side either;
- a process death mid-page → SQLite rolled the transaction back, so neither the rows nor the cursor
  moved; the page is re-pulled.

A lost link reports `offline` (not a data failure); a protocol or privacy failure reports
`error:<code>`; a row that ended in two versions reports `conflict`.

### 1.9 Error taxonomy

`SyncSession` never throws; it maps every failure onto a `SyncFault(code, terminal, status)`:

| Group | Codes | Terminal | Written status |
|---|---|---|---|
| Preconditions | `offline`, `not_paired`, `peer_unverified`, `locked`, `busy`, `no_network` | — (no link) | `offline` / `auth` / `error:peer_unverified` |
| Link | transport codes from `LanError` (`connect_timeout`, `handshake_timeout`, `mac_failed`, `peer_unknown`, `idle_timeout`, `peer_closed`, `replay`, `auth_failed`, …) | yes | `offline`, except `mac_failed`/`key_changed`/`peer_unknown` → `auth` |
| Protocol | `sync_protocol`, `caps_unsupported`, `bad_cursor`, `batch_too_large`, `message_too_large` | yes | `error:<code>` |
| Privacy | `denied_entity`, `denied_payload`, `denied_entity_unknown` | yes | `error:denied_entity` |
| Budget | `run_budget`, `message_cap` | no | `ok` (work remains) |
| Local | `store_error`, `keystore_unavailable`, `closed` | yes | `error:<code>` |

The UI vocabulary is unchanged and already pinned by `PeersCopy.statusFor`: `ok`, `offline`, `auth`,
`key_changed`, `conflict`, `error:<code>`. This batch adds **no** status token.

Timing lives in E's `pairing/SyncSchedule.kt` and is used, not re-implemented:

| Parameter | Value | Rule |
|---|---|---|
| Automatic debounce | 30 s per peer | manual runs bypass it |
| Backoff ladder | 60 → 120 → 240 → 480 → 900 s (cap) | failures reset by `ok` or a reboot |
| Max automatic attempts | 5 | then wait for a foreground event or a manual run |
| Non-retryable statuses | `auth`, `key_changed`, `conflict`, `error:keystore_unavailable`, `error:denied_entity` | the UI asks for a human action instead of retrying |
| In-run link retries | 3 attempts, 1 s / 4 s / 16 s | a dropped link inside one run |
| Clock rollback | `lastAttemptAtMs > now` ⇒ treat as `now` | no negative delay, no retry storm |
| TTL (this note) | 15 min | `SyncCoordinator`'s "quiet foreground" trigger |

A privacy fault is **not** retried automatically: it is a bug or a hostile peer, and retrying would
repeat the leak attempt.

### 1.10 Triggers: foreground only

E's `SyncRuntime`/`SyncSchedule` own the decision; `SyncCoordinator` (this note) owns the effects and
adds the runner-specific single-flight and TTL.

| Trigger | Entry point | Condition | Effect |
|---|---|---|---|
| Manual | `PeersActivity` → `SyncController.syncNow(peer, onDone)` | always allowed (single-flight) | run now; report to the screen |
| Foreground | `BaseActivity.onResume` → `SyncRuntime.onForeground()` | paired ∧ verified ∧ unlocked ∧ `SyncSchedule` says run (TTL/debounce/backoff) | auto run |
| Return from background | same hook | same conditions | run if due |
| New pair / repair | `PeersActivity` refresh, pairing success | verified peer | clear backoff, consume the reconnect flag |
| Boot cue | `PeerReconnect.sync(app)` (§6.1) | consumed on the next foreground | run if due |

Rules:

- **One decision function.** `SyncSchedule` decides; the coordinator only asks. No polling: the TTL
  is evaluated on foreground, never by a timer of its own (the only timers in the runtime are the
  link watchdog inside `LanTransport`).
- **Single-flight.** An `AtomicBoolean` latch in the coordinator; a second call receives the in-flight
  report when it completes. `PeersActivity` also disables its button while running.
- **App lock.** `AppLock.isUnlockedNow(app)` is a hard precondition (E §6.4). While locked no link is
  opened and an in-flight link is closed; the run resumes after unlock through the foreground hook.
- **Background.** `BaseActivity.onPause` → `SyncRuntime.onBackground()`: close the link, keep the
  committed watermarks, keep the last `ok` status, write **no** failure. No status write, no toast, no
  notification.
- **Wi-Fi.** `LanNetworkInfo.wifiIpv4()` must return a non-loopback IPv4 and
  `LanAddress.sameSubnet(own, peerHint, prefix)` must accept the peer's last-known address; otherwise
  the run is `offline` before any socket work.
- **API surface for the screen is unchanged**: `PeersActivity` already calls
  `PairingEnvironmentRegistry.get().sync()?.syncNow(...)` and renders `PeerInfo.lastSyncStatus` /
  `lastSyncAt` through `PeersCopy`, so **no `PeersActivity` edit is required** — a deliberate
  constraint of this design. E's `RepositoriesPairingEnvironment.sync()` returns this coordinator.

### 1.11 How the run is invoked, concretely

```kotlin
// E's install, in App.onCreate (one line):
PairingEnvironmentRegistry.install(RepositoriesPairingEnvironment(/* … */))

// data/RepositoriesPairingEnvironment.kt (E):
override fun sync(): SyncController? = SyncRuntime.coordinator        // D's SyncCoordinator

// D: SyncCoordinator implements SyncController
override fun syncNow(peer: PeerInfo, onDone: (SyncReport) -> Unit) = run(peer, Trigger.MANUAL, onDone)

// D: foreground path — the two hooks §6.2 installs call:
SyncRuntime.onForeground()   // → coordinator.maybeAutoSync()
SyncRuntime.onBackground()   // → coordinator.onBackground()

// D: wipe path — E calls it first in App.wipeAllData():
SyncRuntime.shutdown()       // idempotent: closes the link, drops sinks, clears the latch
```

`SyncReport` is filled exactly as the seam already defines: `status` from the §1.9 mapping,
`applied` = merged events, `conflicts` = `SyncMerge.MergeResult.conflicts` projected to
`SyncConflict(eventId, entity, summary)` where **`summary` is built from the entity label only**
(`"A chat message from the other phone"`, `"Two check-ins for today"`). It never contains payload
text, because `PeersActivity` renders it in a dialog.

---

## 2. HTTPS sync provider (Phase 4)

### 2.1 Configuration and coexistence with the optional remote backend

The existing `HttpBackendProvider` (location points) and the new sync provider are **separate
configurations that never share a value**:

| Setting | Owner | Default | Rule |
|---|---|---|---|
| `backendMode` / `backendBaseUrl` / `backendToken` | existing backend card | LOCAL / blank | unchanged; a configured backend never enables sync |
| `syncRemoteEnabled` | `data/SyncSettings.kt` (D) | `false` | must be explicitly on |
| `syncBaseUrl` | same | blank | `https://`, or a loopback host for tests |
| `syncToken` | same | blank | stored with `TokenCipher` (existing `pairspace.token.v1` alias — **no new alias**, so E's alias census stays three) |

```kotlin
fun isConfigured(): Boolean =
    settings.syncRemoteEnabled && settings.syncBaseUrl.isNotBlank() &&
        settings.syncToken.isNotBlank() && settings.syncBaseUrl.startsWith(HttpsOrLoopback)
```

- `ProviderSettingsActivity` gains a "Remote sync" section: toggle (off), base URL field, token field
  (masked, "stored encrypted"), a "Test connection" action calling `/v1/sync/health`, and one
  sentence: "Optional. Your content syncs directly over Wi-Fi when both phones are on the same
  network; this server is only a fallback relay." Copy goes to `strings.xml` (the provider screen is
  not one of the four "play" screens, so `strings_roadmap_play.xml` is untouched by D).
- No `BuildConfig` default URL is reused, so a configured location backend never turns sync on.
- The server is a **dumb relay**: never required for LAN sync; with `isConfigured() == false` the
  provider opens **zero** sockets.
- Wipe: `SyncSettings` lives in `pairspace_settings`, cleared by `SettingsStore.clearAll()`; the token
  is unreadable after `TokenCipher.deleteKeys()` in `App.wipeAllData()`. No export key is added.

### 2.2 Transport rules

`HttpJson.requestText(baseUrl, path, method, token, body: String, timeoutMs)` is the only way the
provider writes: a prebuilt body string (produced by `SyncWire`) is written as UTF-8 with an explicit
`Content-Length`, so no `org.json` sits on the sync path. The rules, all already true of `HttpJson`:

- `Authorization: Bearer <syncToken>` only when non-blank; `Accept`/`Content-Type` JSON; `User-Agent`
  as today;
- `instanceFollowRedirects = false`; a `3xx` is `redirect` (never followed, never re-sent with the
  bearer);
- `connectTimeout`/`readTimeout` = 10 s (`health` 6 s), `disconnect()` in `finally`;
- cleartext guard before any request (`tls_required`) — loopback hosts are the only exception, which is
  exactly the shipped `network_security_config`;
- the body is read only for `2xx`; the provider never fabricates success.

### 2.3 Endpoints, pagination, caps

| Method | Path | Purpose |
|---|---|---|
| `POST` | `/v1/sync/push` | upload one batch of one entity |
| `POST` | `/v1/sync/pull` | download one page of one entity after a cursor |
| `GET` | `/v1/sync/health` | configuration test only (`{"v":1,"ok":true,"serverTime":…}`) |

Bodies and responses are the §1.3 messages, unchanged — the LAN peer and the server see byte-identical
envelopes. Server-side rules:

- push responds `push.ack` (with `applied`/`through`) or `nack`; pull responds `pull.ok` with
  `rows`/`next`/`more`;
- `400 bad_request`, `401`/`403 auth`, `409 bad_cursor`, `413 too_large`, `429 rate_limited`, `5xx
  retryable`; mapped to `Outcome.Err` codes `bad_cursor`, `auth`, `too_large`, `rate_limited`,
  `http_<code>`, `bad_response`;
- caps are the §1.3 values, except that the HTTPS path may batch up to `MAX_LEDGER_BATCH_EVENTS` (500)
  with a request ≤ 256 KiB; the response is ≤ 512 KiB and per-event payload ≤ 32 KiB; a bigger
  response is rejected before merge;
- ordering is `(lamport, eventId)` ascending; a cursor behind the newest row in the batch is
  `bad_cursor` and nothing is applied.

### 2.4 Retry and idempotency

- Foreground only; in-run attempts 3 (1 s / 4 s / 16 s); every attempt reuses the **same `batch`**, so
  the server's dedupe (by `eid` and by `batch`) cannot duplicate.
- TLS failure, `redirect`, `bad_cursor` and any non-`429` 4xx are terminal for the run.
- Watermarks advance only from the acknowledged `through`/`next`, in the same transaction as the
  applied rows — identical to the LAN path because it is the same `commitPage` call.
- `401` writes `auth`; `409` writes `error:bad_cursor`; both surface through `PeersCopy`.

### 2.5 Offline / mock server contract

`SyncMockServer` lives in the **test** sources and is the only "server" the project ships:

```kotlin
class SyncMockServer(private val options: Options = Options()) : Closeable {
    val port: Int                                   // ServerSocket(0, 1, 127.0.0.1)
    fun push(body: String): MockReply               // dedupe by eid, batch memo
    fun pull(body: String): MockReply
    fun health(): MockReply
    val received: List<Recorded>                    // method, path, headers, body
    data class Options(
        val token: String = "test-token",
        val requireHttps: Boolean = false,          // loopback only
        val statusFor: Map<String, Int> = emptyMap(),// path → forced status
        val pageSize: Int = 2,                      // exercises pagination
        val delayMs: Long = 0,
    )
}
```

It parses requests with the **same** `SyncWire` (no second parser), enforces the bearer, keeps an
in-memory per-(device, entity) row list, honours `limit`/`more`, and records every request so a test
can assert exact bytes and that nothing denied was ever transmitted. Because
`unitTests.isReturnDefaultValues = true` makes Android's `org.json` unusable in the JVM suite,
`SyncWire` (not `org.json`) is what makes this contract possible.

### 2.6 Network-security statement

`res/xml/network_security_config.xml` is **not modified by this batch**. Production sync is
HTTPS-only, enforced twice (config check + `HttpJson` cleartext guard). The loopback exception
(`10.0.2.2`, `localhost`, `127.0.0.1`) exists today for operator tile/API servers and is what the
mock-server and emulator tests use; no trust anchor and no certificate pin is added. LAN sync is raw
TCP and does not consult the HTTP configuration; its protection is the E2E AES-GCM layer plus the
stored pairing keys.

---

## 3. Privacy enforcement

### 3.1 One serializer boundary (E's), one last check (this note's)

`pairing/DeltaSerializer.kt` (E §4.4) is the **only** producer of `SyncEvent`s, and it runs inside the
recorder behind `Repositories` (E §4.4), so no screen, provider or UI filter participates. This note
adds no second serializer and never builds an event from repository rows: the runner forwards ledger
rows (`SyncBridge`) and verifies them.

The verification points, in order of travel:

```kotlin
object SyncGuard {                                   // pairing/SyncGuard.kt (D) — pure
    /** Outbound: a ledger row → wire ROW, or the first violation. Called before encoding. */
    fun outbound(row: SyncEvent, eid: String): Outcome<WireRow>

    /** Inbound: a decoded ROW, before it is stored or merged. */
    fun inbound(row: WireRow): Outcome<SyncEvent>

    /** Batch-level: declared caps, one entity, no duplicate eid, ascending cursors. */
    fun batch(entity: String, rows: List<WireRow>, caps: SyncCaps): Outcome<Unit>
}
```

`outbound`/`inbound` delegate the policy answer to E's `SyncPrivacy.check(event)` (23-ish allowed,
14 forbidden, reserved skipped) and add only transport-level facts: the declared entity matches the
row, `eid` length, payload size ≤ 32 KiB, no forbidden field name, and — for real-time entities —
the extra predicates of §3.3. A failure is never "skipped quietly": the run stops with
`error:denied_entity`, nothing in the batch is sent or applied, and only counts are logged.

### 3.2 The entity set: E's matrix, plus three promoted entries

`E_V7_PERSISTENCE.md` §4.1 is the authoritative allowlist (23 entities, exact field sets, per-entity
predicates) and §4.2 the denylist (14). This batch **promotes three entries out of E's reserved set**
because the real-time channels have no other way to exist, and gives each one its payload schema, its
predicate and its test — exactly the "deliberate change" E §4.2 requires:

| Promoted entity | Row id | Exact payload fields | Predicate |
|---|---|---|---|
| `watch.party` | party id | `partyId, title, createdAt, actor` | title 1..80 chars; **no `mediaRef`** (device-local); actor ∈ {local, peer} |
| `watch.event` | party id | `partyId, actor, seq, lamport, at, mono, kind, pos, extra` | `kind ∈ {PLAY,PAUSE,SEEK,REACTION,END,PRESENCE}`; `pos ∈ 0..MAX_POSITION_MS`; `extra` ≤ 16 chars and only for `REACTION`; `PRESENCE` is never stored |
| `focus.session` | session id | `sessionId, actor, kind, phase, round, planned, startedMono, at, mono, goalDone, goalGoal` | `kind ∈ {PHASE_START,PHASE_END,PAUSE,RESUME,GOAL,PRESENCE}`; `phase ∈ FocusPhase`; `planned ∈ 60 s..90 min`; **no `note`** |

Consequences for E's pins (one line each):

- allowlist **23 → 26**, reserved **8 → 5** (`watch.event`, `focus.session`, `watch.party` move up;
  `pet.state`, `journey.step`, `journey.answer`, `love.tank`, `deck.answer` stay reserved);
- `ALLOWED_FIELDS` gains the three exact field sets above (no `""`, no `"*"`);
- `SyncPrivacyTest` and `SyncPersistenceContractTest`'s set counts move to `26 / 14 / 5`;
- the `FORBIDDEN_FIELDS` rule still applies to the new entities, so `note`, `mediaRef`, `mediaPath`,
  `filePath`, `letter`, `flow`, `symptoms`, `token`, `keys` are rejected on them too.

`SyncPolicy`/`SyncSerializer`/`SyncStore` names from an earlier draft of this note do **not** exist:
the policy is E's `SyncPrivacy`, the producer is E's `DeltaSerializer`, the store is E's
`DbSyncLedger` behind `SyncBridge`.

### 3.3 Per-feature enforcement points

| Case | Rule | Where it is enforced | Proof |
|---|---|---|---|
| Gift PRIVATE | only `GiftVault.syncable()` rows become events; the private vault and every private field never cross; a flip to PRIVATE emits a tombstone, never content | `DeltaSerializer.forGift` + `SyncPrivacy.canSyncGift` + `SyncGuard.outbound` | `SyncPrivacyTest` + `DeltaSerializerTest` + `SyncPrivacyDenylistTest` (this note) |
| Cycle sharing paused | `cycle.sharing` **always** crosses so the partner learns about the pause; `cycle.care` only when `!sharingPaused` and `phase != UNKNOWN`; `flow`, `symptoms`, `notes` and the timing columns are forbidden fields | `DeltaSerializer.forCycle` + `SyncPrivacy.canSyncCycleCare` + `FORBIDDEN_FIELDS` | a paused cycle produces `cycle.sharing(paused=true)` only; the care event is a tombstone; marker flow text appears in no frame |
| Capsule date lock | `capsule.meta` (`title`, `unlockDate`, `openedAt`) crosses **only when `CapsuleLock.state == OPENED`**; a sealed or merely due capsule produces nothing; `capsule.letter` and `capsule.media` are forbidden entities and no media path is ever a payload field | `DeltaSerializer.forCapsule` + `SyncPrivacy.canSyncCapsuleMeta` | sealed capsule with a marker letter ⇒ `null`; `capsule.letter` ⇒ `forbidden_entity`; marker absent from every captured frame |
| Focus notes / journey answers | never synced: `note` is a forbidden field on `focus.session`, `journey.*` stays reserved | `FORBIDDEN_FIELDS` + reserved set | `focus.session` builder has no `note` key; a hand-built row with it is `denied_payload` |
| Media and file paths | never serialized, never a field value | `FORBIDDEN_FIELDS` + `SyncPrivacy.isLocalPath` | marker path string absent from every frame |
| Unknown newer entity | skipped and counted, never applied | `SyncPrivacy.check` (`UNKNOWN` ⇒ `Ok(skip)`) | the count appears in the report; nothing is stored |

### 3.4 Logging rules

- Only counts, entities, event ids and error codes reach a log line: `SyncLog.runFinished(peer,
  status, counts)`, `SyncLog.fault(code, counts)`; `Logx.w("sync push failed: " + code)`.
- Never logged anywhere: payloads, message bodies, decrypted field values, pairing digits, tokens,
  wrapped keys, replay state. E's negative-grep tests already enforce the same rule inside `data/`,
  `core/` and `pairing/`; this note's runner files join that scan.
- The runner logs "link up / link down / run finished" and nothing per event.
- A static test scans the files this batch adds for a log call whose argument names `payload`,
  `text`, `letter`, `note`, `a2b`, `b2a`, `confirm`, `keys` or `token`.

### 3.5 Evidence the runner cannot transmit a denied entity

Three independent layers, each with its own test, so a single bug cannot leak:

1. **Producer** (`DeltaSerializer` + `SyncPrivacy`, E): denied rows produce `null`/tombstone.
2. **Sender** (`SyncGuard.outbound`, this note): a hand-built violating row is rejected; a batch that
   declares one entity but carries another is rejected; a row over 32 KiB is rejected.
3. **Wire** (`LanSyncRunnerE2ETest`, real sockets): every `DATA` payload is captured before the peer
   applies it and the marker strings (`PRIVATE-MARKER`, `flow-marker`, `LETTER-MARKER`, `/files/…`)
   appear in **no** frame, in either direction, on any run of the scenario.

The loopback E2E test is the acceptance evidence: it uses real sockets and the real `SyncWire`, so a
future change that bypasses the serializer still cannot pass it.

---

## 4. Watch Party real-time channel

### 4.1 Event schema

The local `watch_events` table and `domain/WatchParty.kt` stay the local record. Remote facts travel as
the promoted `watch.party` and `watch.event` entities (append-only), so no new table is needed.

```json
// watch.party
{"partyId":"<id>","title":"Saturday film","createdAt":1730000000000,"actor":"<deviceId>"}

// watch.event
{"partyId":"<id>","actor":"<deviceId>","seq":12,"lamport":99,"at":1730000000000,
 "mono":149822013,"kind":"PLAY","pos":84000,"extra":""}
```

| Wire `kind` | Local `PartyEventKind` | Notes |
|---|---|---|
| `PLAY` | `PLAY` | `pos` is the sender's position at send time |
| `PAUSE` | `PAUSE` | `pos` |
| `SEEK` | `SEEK` | `pos` = target |
| `REACTION` | `REACTION` | `extra` = the glyph, ≤ 16 chars, never user text |
| `END` | `END` | terminal for the party; `pos` clamped by the engine |
| `PRESENCE` | **new** `PRESENCE` | heartbeat only; never stored in the ledger or in `watch_events` |

`CREATE`, `JOIN` and `LEAVE` remain local-only kinds. `PartyEventKind` gains exactly one entry,
`PRESENCE`, and `WatchParty.apply` treats it as state-preserving like `JOIN`/`LEAVE`: a `PRESENCE`
never changes state, position or `updatedAt` beyond the existing max rule.

### 4.2 Ordering, `seq` and lamport

- Local writes allocate `seq = partyStore.nextSeq(partyId)` (existing, unique per party) and a lamport
  tick; the pair `(actorId, seq)` identifies an event, so two devices can both start at 1 and never
  collide.
- The wire carries both `seq` (per actor) and `lamport` (per device, monotone). The **total order used
  for folding is `(lamport ASC, actor ASC, seq ASC)`**; the tie-break by `actor` makes it identical on
  both phones regardless of arrival order.
- `WatchParty.timeline` keeps its current `(seq, actorId)` contract for the local log; the merged
  render uses new pure helpers (E):

  ```kotlin
  fun mergedOrder(local: List<PartyEvent>, remote: List<PartyEvent>): List<PartyEvent>
  fun fold(party: Party, ordered: List<PartyEvent>): Party     // ordered.fold(party, WatchParty::apply)
  ```

  Convergence: both devices fold the same union in the same total order and `apply` is a total
  function, so both end in the same `Party` — asserted by `WatchPartyConvergenceTest` for both
  delivery directions, duplicates and out-of-order arrival.
- A `watch.event` for a party id this device has never seen creates a local projection party from the
  `watch.party` row (or, if that row has not arrived yet, renders "Watch night" until it does); it
  never rewrites a local party's title.
- `WirePartyEvent` (pairing land, Android-free) is the decoded payload; E maps it to a `PartyEvent` for
  rendering only. It is never inserted into `watch_events`, so the local table's `UNIQUE(party_id, seq)`
  index can never collide with the peer's numbering.

### 4.3 Clock drift

Wall clocks between two phones can differ by minutes, so wall time is never used to move playback:

- Each side records, from `hello`, `linkEpochMonoLocal = SystemClock.elapsedRealtime()` and the peer's
  `mono`. Every event carries the sender's `mono` (monotonic since boot) and its `at` (wall).
- `ageMs = (nowMonoLocal - linkEpochMonoLocal) - (event.mono - peerMonoAtHello)`, clamped to
  `0..60_000`. A negative or absurd age means a stale or duplicated event: it is dropped.
- `PLAY`/`SEEK` apply `event.pos + ageMs` (the sender's position advanced by transit time, so both
  phones show the same instant). `PAUSE`/`END` apply `event.pos` unchanged (those positions are frozen
  at send time). `WatchParty.apply` clamps whatever arrives to `0..MAX_POSITION_MS`.
- `event.at` is used only as the engine's `atMs` for the "older than the party" guard and for display;
  it can never move the state backwards, and a wrong wall clock cannot cause a seek storm because the
  ordered fold is lamport-driven.
- `WatchParty.inSync(party, nowMs, peerPositionMs)` (existing, tolerance 2 s) drives the `Degraded`
  badge when the peer's last reported position drifts outside tolerance.

### 4.4 Local echo, dedupe, retention

- **Local echo**: the screen appends locally first (existing `repos.appendPartyEvent`), renders, and
  the hub sends the event. A frame that comes back for our own `(actor, seq)` is dropped by dedupe.
- **Dedupe**: the hub keeps an `(actor, seq)` set for the life of the link plus a per-party seen set of
  the last 512 events; E's ledger de-duplicates at the row level as well (`eid`, and `(row id, origin)`
  in `SyncMerge`).
- **Retention**: per party, `WatchParty.MAX_EVENTS = 500` local rows (existing); the hub keeps at most
  200 applied remote events per party in memory and relies on the ledger for durability; trimming drops
  the lowest `lamport` first and **never** drops the newest `END`/`CREATE`. E's ledger retention
  (5,000 rows / 90 days, never above a push watermark) applies to the stored stream.
- A `PRESENCE` is never stored, never folded and never retried; it only refreshes `lastPeerSeenAtMs`
  and the badge.
- `extra` is a glyph, not prose; the reaction feed is the only consumer and it never echoes peer text
  into a log or a dialog.

### 4.5 Apply on the UI

The screen keeps calling the engine for every state change:

```kotlin
val party = WatchParty.fold(WatchParty.initial(partyId, firstAtMs),
                            WatchParty.mergedOrder(localEvents, remoteEvents))
val position = WatchParty.positionAt(party, System.currentTimeMillis())
```

No screen-local state machine and no duplicated transition rules: the pure engine owns them and the
convergence test proves the fold. `PartyPlayback.positionLabel` and the existing ticker render the
result unchanged.

### 4.6 Badge states, exact strings, and where they live

One pure mapping, used by both real-time screens:

```kotlin
enum class RealtimeBadge { LOCAL_ONLY, CONNECTING, LIVE, DEGRADED }
enum class RealtimeScreen { WATCH, COWORK }
enum class LinkPhase { LINKING, UP, DOWN }
enum class Reason { NONE, UNPAIRED, SAME_WIFI, SLOW_LINK }

object RealtimeStatus {
    fun badgeFor(paired: Boolean, link: LinkPhase, lastPeerFrameAgeMs: Long, driftMs: Long): RealtimeBadge
    fun reasonFor(badge: RealtimeBadge, paired: Boolean): Reason
    fun stringRes(screen: RealtimeScreen, badge: RealtimeBadge): Int   // the exact badge label
    fun noteRes(screen: RealtimeScreen, reason: Reason): Int?          // second line; NONE ⇒ null
}
```

| Badge | Condition | Watch string | Co-work string |
|---|---|---|---|
| Local only | no paired phone, or no verified peer row | `watch_badge_local_only` = **"Local only"** | `cowork_badge_local_only` = **"Local only"** |
| Connecting | paired, link opening (≤ 10 s) | `watch_badge_connecting` = **"Connecting"** | `cowork_badge_connecting` = **"Connecting"** |
| Live | link up and a peer frame within 15 s | `watch_badge_live` = **"Live"** | `cowork_badge_live` = **"Live"** |
| Degraded | link up but no peer frame for ≥ 15 s, or drift > 2 s, or send queue full | `watch_badge_degraded` = **"Degraded"** | `cowork_badge_degraded` = **"Degraded"** |

Reason copy (the second line, rendered only when it applies):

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
  palette.inkFaint)`. The existing `watch_local_note` tinted card is replaced by this pair so the
  screen never states two different truths.
- `CoWorkingActivity`: the badge is added in `ambientHeader(...)` next to the round line, same accents;
  the reason line replaces the current static local-only claim.
- Strings live in `res/values/strings_roadmap_play.xml` with the `watch_`/`cowork_` prefixes, so
  `RoadmapPlayScreenContractTest` keeps passing (`every referenced string is declared`, `no line of
  the copy file is dead`, `copy stays on the approved prefixes`, and the forbidden-term scan).
- Copy that becomes untrue when sync ships changes in the same batch: `watch_local_note`,
  `watch_ended_note` and `watch_intro` ("one local log") are reworded to describe both states;
  `D_INTEGRATION_AUDIT.md` INT-12 and `PROJECT_INDEX.md` §6 stop saying "both are local logs".

### 4.7 Channel API (shared with §5)

```kotlin
// pairing/RealtimeHub.kt (D). Callbacks are delivered on the coordinator's executor and posted to
// the main thread by the screen, exactly like LanTransport callbacks.
interface RealtimeSink {
    fun onLink(phase: LinkPhase)                        // LINKING | UP | DOWN
    fun onWatchEvent(event: WirePartyEvent)
    fun onFocusEvent(event: WireFocusEvent)
    fun onPeerSeen(atMs: Long)                           // any authenticated frame
}

object RealtimeHub {
    fun register(sink: RealtimeSink)                     // one sink at a time
    fun detach(sink: RealtimeSink)
    fun sendWatch(event: WirePartyEvent): Outcome<Unit>   // null sink / DOWN ⇒ Err("offline")
    fun sendFocus(event: WireFocusEvent): Outcome<Unit>
    fun state(): LinkPhase
}
```

The hub multiplexes the two promoted entities over the one link, never builds an event from a row
(E's recorder does that), and refuses to send when `state() != UP` — the screen then shows
"Connecting"/"Degraded" rather than pretending. Sending is fire-and-forget with a queue depth of 32;
a full queue degrades the badge and drops the oldest `PRESENCE` first (never a state event).
`PRESENCE` frames are sent as one-row `push` messages with a throwaway `eid`, are never acked, never
retried and never stored by the receiver.

---

## 5. Co-Working real-time channel

### 5.1 Event schema

```json
{"sessionId":"<id>","actor":"<deviceId>","kind":"PHASE_START","phase":"WORK","round":2,
 "planned":1500000,"startedMono":149800000,"at":1730000000000,"mono":149822013,
 "goalDone":2,"goalGoal":4}
```

| Kind | Meaning | Applied locally as |
|---|---|---|
| `PHASE_START` | the partner opened a block | `PartnerFocus.phase`, `plannedMs`, local monotonic anchor |
| `PHASE_END` | the partner closed a block | clears the partner block; shows "finished" for 30 s |
| `PAUSE` | the partner paused their timer | `paused = true`, `pausedRemainingMs` computed locally |
| `RESUME` | the partner resumed | `paused = false`, re-anchored at `pos` |
| `GOAL` | partner's counts only (`goalDone`, `goalGoal`) | updates the goal row; **never** a note or a task title |
| `PRESENCE` | heartbeat every 10 s | `lastPeerSeenAtMs`; no state change, never stored |

`note` is a forbidden field on `focus.session`, and the partner's block is **never** written to
`focus_sessions`: a remote block must not become a local session row, or the local streak and daily
summary (which count only this device's completed WORK sessions) would be corrupted.

### 5.2 `Pomodoro` integration

The partner view is a projection over the existing pure engine, not a second timer:

```kotlin
data class PartnerFocus(
    val phase: FocusPhase, val roundIndex: Int,
    val startedAtLocalMs: Long, val plannedMs: Long,
    val paused: Boolean, val pausedRemainingMs: Long,
    val present: Boolean, val lastSeenAtMs: Long,
    val goalDone: Int, val goalGoal: Int,
)

object CoworkSync {                                   // domain/, pure (E)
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
- `PAUSE` stores `pausedRemainingMs = remainingMs(...)` at receive time (clamped ≥ 0), so a paused
  partner timer cannot tick.
- The local lifecycle is untouched: `repos.startFocusSession` / `finishFocusSession` remain the only
  writers of `focus_sessions`, and the local countdown stays derived from the row.
- The partner column uses its own string (`cowork_partner_round` = "Round %1$d · %2$s · partner") so
  the two columns can never be confused.

### 5.3 Presence heartbeat and timeout

- While the co-working screen is resumed and the hub is `UP`, send `PRESENCE` every 10 s; re-arm on any
  local action (start/end/pause) so the heartbeat never competes with state.
- Timeout: 25 s without any authenticated frame ⇒ `present = false`, badge `Degraded`, reason
  `cowork_badge_note_slow`. 120 s ⇒ the link is closed, badge `Local only` with
  `cowork_badge_note_same_wifi` (the run reports `offline`).
- The partner's block is **not** ended by a timeout: a partner who closes the app leaves a paused
  shadow that expires after 30 minutes, and never writes to `focus_sessions`.

### 5.4 Apply semantics and truthful copy

- Every received event folds into `PartnerFocus` through `CoworkSync.apply`; the UI renders from that
  state only. No optimistic local mutation of the partner's block.
- Goal row: `GOAL` updates counts only; the copy is
  `cowork_partner_goal` = "%1$d of %2$d rounds · partner" and never reveals a note or a task title.
- Not paired: badge `Local only` + `cowork_badge_note_unpaired`; `cowork_intro` gains one sentence
  ("Your block is shared only while both phones have the app open."). No screen claims "live" when the
  hub is down — `RealtimeStatus.badgeFor(...)` is the only source of the badge.

---

## 6. BOOT_COMPLETED and lifecycle

### 6.1 Boot: re-arm the intent, never the socket

E's `features/system/PeerReconnect.kt` is adopted as the boot contract: `BootReceiver` gains one
guarded call, `PeerReconnect.sync(app)`, inside its existing `goAsync()` work. It sets
`syncReconnectPending = true`, zeroes the debounce anchor, resets `syncFailures` and does nothing else
— no socket, no alarm, no notification. `ManifestContractTest` therefore keeps its 46 activities / 5
receivers / 10 permissions pins, and the boot receiver keeps exactly its four filter actions.

The runner's contribution is the consumer side: the next foreground trigger consumes the flag, clears
it, and runs once even if the TTL has not elapsed. That is the whole "re-arm after reboot" story:
**re-armed, not run in the background.**

If the lead ever wants an OS-scheduled cue instead, the only compatible shape is one **inexact**
`AlarmManager.set` delivered by an **explicit** component intent to the existing `BootReceiver`
(no manifest change), armed only while a screen is resumed and cancelled on background. It is *not*
recommended and it requires changing E's negative-grep assertion (§6.2) that forbids `AlarmManager`
in the sync sources — so it must be an explicit decision, not a side effect.

### 6.2 Foreground / background transitions

E §6.3 hooks `MainActivity` and `PeersActivity`. That is **not enough for this design**: the real-time
channels live in the watch-party and co-working screens, so a link opened there would be closed the
moment the user leaves Home. This note therefore requires the two hooks in `BaseActivity` instead
(one place, every screen, same 500 ms debounce idea as `AppLock`):

- `BaseActivity.onResume` (after `AppLock.onScreenResumed(this)`):
  `runCatching { SyncRuntime.onForeground() }`.
- `BaseActivity.onPause` (before `super`):
  `runCatching { SyncRuntime.onBackground() }`.
- The tracker keeps a **set** of resumed activities (an activity that finishes in `onCreate` never
  pauses) and debounces the "we are in the background" decision by 500 ms, so an in-app screen
  transition is not a background event and a running link survives a rotation.
- On real background: `SyncRuntime.onBackground()` → close the link, keep the committed watermarks,
  keep the last `ok` status, write no failure, cancel nothing else.
- The coordinator is held by the process-wide `SyncRuntime`, never by an activity.

This is the one place this note asks E's plan to change: E's C7 becomes "hooks in `BaseActivity`"
instead of the two screens. Both are the same number of edit sites; `BaseActivity` is the only one
that works for the real-time screens.

### 6.3 App-lock gating

`AppLock.isUnlockedNow(app)` is checked in three places: the trigger decision, the run precondition,
and `onBackground` (nothing is cached across a lock). While locked: no link, no run, and the badges
show `Local only` with the unpaired note (both screens sit behind the lock anyway, so this is defence
in depth). `FLAG_SECURE` ownership stays in `BaseActivity`; nothing here touches it. No sync call may
prompt for biometrics; the SAS digits are never rendered outside the pairing screen and never logged.

### 6.4 Socket teardown ordering (normative)

1. Set `runClosing = true`; new hub sends fail with `closed`.
2. Commit nothing further: the last transaction is already durable (watermarks are ack-gated).
3. `transport.close()` — idempotent; closes the socket, poisons both queues, joins reader/dispatch
   (≤ 500 ms each) and emits exactly one terminal callback.
4. Persist E's replay mirror (`saveReplayState`, at most once per 32 frames and on close), if the
   transport was seeded from it.
5. Drop the frame callback (`onFrame(null)`) and the hub sink.
6. Write the run outcome through `SyncBridge.commitPage(..., status, now)` /
   `PeerRepository.markSynced` — one transaction, once.
7. Clear the single-flight latch **last**, so a trigger arriving during teardown observes `busy`
   rather than starting a second link.
8. `App.wipeAllData()` calls `SyncRuntime.shutdown()` **before** the row wipe (E's §5.3 order:
   `closeAll()` → rows → db file → `deleteKeys()` → `clearSyncPairing()` → alarms/lock/providers →
   widgets). `SyncRuntime.shutdown()` is idempotent and does not touch rows.

### 6.5 Battery and timeout caps

| Cap | Value | Why |
|---|---|---|
| Run budget | 45 s | two phones, two screens; a run ends before a human notices |
| Link budget | `LanTimeouts` (5 s connect, 10 s handshake, 30 s idle, 10 s ping) | unchanged transport policy |
| Reply wait | 10 s per message | bounded liveness |
| Messages per run | 96 | bounded work per wake |
| Auto-run TTL | 15 min, debounce 30 s | no polling |
| Background sync | none | E's policy, unchanged |
| Wake locks / exact alarms / jobs / services / UDP | none | policy, negative-grep tested |

---

## 7. Test contract

Everything is JVM (`app/src/test/java/com/pairspace/app/`), offline, with real loopback sockets where a
socket is the thing under test. This batch's new classes (E's own list is in `E_V7_PERSISTENCE.md`
§4.6; do not duplicate those):

| Class | Kind | Asserts | Pins |
|---|---|---|---|
| `SyncWireTest` | pure | canonical round-trip; rejects duplicate key, unknown key, trailing bytes, wrong type, depth > 6, > 64 keys, lone surrogate, 60 KiB + 1 message, array > 1,000; `op`/`delete` normalisation; row caps; `eid`/`id` limits | the §1.3 rule list |
| `SyncGuardTest` | pure | a row over 32 KiB, a 129-char id, an entity/row mismatch, a forbidden field name and a forbidden entity are all refused; a denied row is refused by the guard even when it bypassed the serializer | §3.1, §3.5 |
| `SyncBridgeTest` | pure (in-memory) | `storeInbound` is `INSERT OR IGNORE`; `commitPage` writes rows + cursors or neither; a late or duplicate ack cannot move a cursor backwards; 200 appends ⇒ 200 distinct lamports | §1.2 |
| `LanSyncRunnerE2ETest` | **real sockets** | two endpoints on `127.0.0.1`: `FakePeerDirectory` + `FakeLanKeySource` + in-memory bridge; hello → per-entity pull → push → ack; both directions converge to the same ledger; every `DATA` frame captured and free of marker strings; a mid-run `transport.close()` resumes from committed watermarks; the same batch delivered twice converges once | the acceptance test for §1 |
| `LanSyncReplayTest` | real sockets + scripted peer | duplicate `push`, replayed `push` with an older batch id, out-of-order ack, a `nack denied_entity` (nothing applied), a `pull.ok` with a `next` behind the page (`bad_cursor`) | §1.5–§1.7, §3.2 |
| `HttpSyncContractTest` | mock server | exact request line/path/method/bearer/body for push, pull, health; two-page pull via `pageSize = 2`; 401/403 → `auth`, 409 → `bad_cursor`, 413 → `too_large`, 429 → `rate_limited`, 500 → `http_500`; malformed body → `bad_response` with nothing applied; disabled config makes zero connections; `http://` to a public host → `tls_required` before any socket | §2 |
| `SyncMockServer` | test utility | not a test: the loopback relay the provider test drives | §2.5 |
| `WatchPartyConvergenceTest` | pure (E) | A→B and B→A produce the same `Party`; duplicates and out-of-order arrival converge; `(lamport, actor, seq)` order; clock skew (peer wall 10 min off) never moves the position backwards; a `PRESENCE` changes nothing; retention keeps `END` | §4 |
| `CoworkConvergenceTest` | pure (E) | the six kinds fold to the documented `PartnerFocus`; pause freezes `remainingMs`; presence timeout at 25 s / 120 s; a partner note never appears; local `focus_sessions` untouched | §5 |
| `RealtimeStatusTest` | pure (E) | the exact four badge states for the documented inputs; the exact strings `Local only` / `Connecting` / `Live` / `Degraded`; the reason mapping | §4.6 |
| `RealtimeHubTest` | pure (D) | register/detach; send refused when DOWN; queue depth 32; a full queue drops `PRESENCE` first and never a state event; local echo dropped by `(actor, seq)` | §4.7 |
| `LwwConflictSurfacingTest` | pure | same lamport, both live, different content ⇒ a reported conflict and the same deterministic winner **in both directions**; a tombstone wins a tie; resolution writes `max + 1` and then wins | `SyncMerge` policy |

Updated existing tests:

- E's list from `E_V7_PERSISTENCE.md` §4.6/§5.4 (privacy counts move to 26/14/5, `ManifestContractTest`
  unchanged, export 35 keys, wipe order).
- `RoadmapPlayScreenContractTest` (E): badge strings referenced by both screens, no dead copy line,
  prefixes hold, forbidden-term scan passes.
- `ExportDeleteGapTest`'s boot assertion (the receiver re-arms both reminders and refreshes both
  widgets) still holds: `PeerReconnect.sync(app)` is additive inside the same `goAsync()` block.
- `ManifestContractTest` — **no change expected**; the batch asserts the pins still hold (46
  activities, 5 receivers, 10 permissions, no `usesCleartextTraffic`).
- `NetworkPolicyTest` / `NoTrackingSdkTest` — unchanged, asserted untouched.
- `PROJECT_INDEX.md` §4 test totals: measured after the suite runs, never forecast.

### 7.1 Emulator / device smoke checklist

| # | Device setup | Steps | Expected |
|---|---|---|---|
| 1 | two phones on the same Wi-Fi, paired | open both apps, `Paired phones` on each, tap "Sync now" | the row shows "Synced just now" and status "Ready"; no crash, no stale conflict |
| 2 | same pair | send a chat message on A, sync on B, open B's chat | message present exactly once; no duplicate after a second sync |
| 3 | same pair | disable Wi-Fi on B, sync on A | "Sync paused — connect both phones to the same Wi-Fi" (existing copy); no crash, no socket leak |
| 4 | same pair | put A in the background mid-sync | the run stops; B logs `peer_closed` only; re-entering the app resumes |
| 5 | app lock ON | lock the app, background it, return | no sync while the gate is up; sync starts after unlock |
| 6 | two phones, both apps open | open the watch party on both, play on A, seek on B | both show the same state within ~1 s; badge "Live" on both |
| 7 | same | kill B's app, keep watching on A | A's badge goes "Degraded" after ~15 s; actions still apply locally |
| 8 | same | re-open B | badge returns to "Live" without a duplicate timeline row |
| 9 | same | pause on A, resume on B while the clocks differ by 5 min | the countdown stays continuous, never jumps or rewinds |
| 10 | co-working on both | start a block on A | B shows the partner block and the goal row; no note text crosses |
| 11 | unpaired install | open watch party and co-working | badge "Local only" + the unpaired reason line, never "Live" |
| 12 | emulator + host mock server | set the remote sync URL to `http://10.0.2.2:<port>`, token, enable; "Test connection" | health OK; a remote round trip lands the same rows; with the mock stopped the row reads "Sync paused" and nothing hangs |
| 13 | emulator only | rotate during a sync; press Home mid-run | the run survives rotation; Home stops it cleanly; no ANR, no thread leak in `adb shell ps -T` |

Two real phones are required for 1–10 (two emulators cannot see each other on their own virtual
routers); 12–13 run on one emulator against the host mock server.

---

## 8. Task breakdown and ordering

### 8.1 Owner mapping across the two notes

| This note | `E_V7_PERSISTENCE.md` | Owns |
|---|---|---|
| **D** — sync engine | its **D** (pure `pairing/`) plus its **C6/C7** transport wiring | `pairing/` runner files, remote provider, `SyncCoordinator`, `RealtimeHub`, `SyncSettings`, provider settings, lifecycle hooks |
| **E** — persistence + real-time + badges | its **C** (data/wiring/contracts) plus its **D1/D2/D3/D4/D5** pure files | `data/`, `App.kt`, `core/`, `domain/` real-time helpers, both screens, play copy, contract pins |

Rule of thumb: if a file is under `data/`, `App.kt`, `core/` or is one of the two play screens, it is
E's; if it is a new file under `pairing/` that the runner needs, it is D's. `pairing/SyncPrivacy.kt`,
`DeltaSerializer.kt`, `SyncLedger.kt`, `SyncSchedule.kt` and `PeerRepository.kt` are E's (they are its
D1–D5) even though they live in `pairing/`.

### 8.2 D — write scopes and order

```
src/app/src/main/java/com/pairspace/app/pairing/{SyncWire,SyncGuard,SyncBridge,SyncSession,LanSyncLink,RealtimeHub,LanAddress,SyncCoordinator}.kt
src/app/src/main/java/com/pairspace/app/data/SyncSettings.kt
src/app/src/main/java/com/pairspace/app/features/pairing/LanNetworkInfo.kt
src/app/src/main/java/com/pairspace/app/providers/RemoteProviders.kt                  (additive only)
src/app/src/main/java/com/pairspace/app/features/settings/ProviderSettingsActivity.kt
src/app/src/main/java/com/pairspace/app/ui/Theme.kt                                   (two lifecycle lines)
src/app/src/main/java/com/pairspace/app/pairing/LanTransport.kt                        (additive accessor)
src/app/src/test/java/com/pairspace/app/{SyncWireTest,SyncGuardTest,SyncBridgeTest,LanSyncRunnerE2ETest,LanSyncReplayTest,HttpSyncContractTest,RealtimeHubTest,LwwConflictSurfacingTest,SyncMockServer}.kt
```

D must **not** edit `data/Db.kt`, `data/Repositories.kt`, `data/SettingsStore.kt`, `App.kt`,
`core/TokenCipher.kt`, `res/values/strings_roadmap_play.xml`, `domain/**` or either real-time screen.

Order (each step ends green and independently useful):

1. **Wire + guard**: `SyncWire`, `SyncGuard`, `SyncWireTest`, `SyncGuardTest`. Depends only on E's
   `SyncPrivacy` signature (`check(entity)`, `fieldsAllowed`), which D codes against.
2. **Bridge + session**: `SyncBridge` (interface + in-memory), `SyncSession`, `LanSyncLink`,
   `SyncBridgeTest`, `LanSyncRunnerE2ETest`, `LanSyncReplayTest` (real sockets), plus the additive
   `LanTransport.remoteAddress` accessor. `SyncBridgeTest` covers the §1.2 invariants so the runner is
   proven before E's SQL exists.
3. **Remote path**: `HttpJson.requestText`, `HttpSyncProvider`, `SyncSettings`, the
   `ProviderSettingsActivity` section, `SyncMockServer`, `HttpSyncContractTest`.
4. **Triggers/lifecycle**: `SyncCoordinator` (`SyncController`), `SyncRuntime` (process-wide holder in
   the same file), `LanAddress` + `LanNetworkInfo`, `BaseActivity` hooks, `RealtimeHub` +
   `RealtimeHubTest`.
5. **Privacy proof**: `SyncPrivacyDenylistTest` (real-socket marker scan) is written as soon as step 2
   compiles and must stay green; it is the acceptance evidence for §3.

### 8.3 E — write scopes and order

Per its own note (C1–C9) plus the real-time batch. Additions to its plan from this note:

1. **v7 data** exactly as `E_V7_PERSISTENCE.md` C1–C6 (tables, DAOs, `PeerKeyVault`, `DbPeerRepository`,
   `DbSyncLedger` + `SyncBridge` implementation, `Repositories` façade, export/wipe, install).
2. **Promotions**: `watch.party`, `watch.event`, `focus.session` move from reserved to allowed with the
   §3.2 field sets and predicates; `SyncPrivacy`, `DeltaSerializer` and the pins (26/14/5) update
   together. `DeltaSerializer` gains `forWatchParty`, `forWatchEvent`, `forFocusSession`, and the
   **applier registry** gains one idempotent applier per promoted entity (§1.5's gap).
3. **Real-time domain**: `PartyEventKind.PRESENCE`, `WatchParty.mergedOrder/fold`, `CoworkSync`,
   `RealtimeStatus` (with `LinkPhase`), and their pure tests. This can be written in parallel with D's
   steps 1–2 because it needs only the wire shapes in §4.1 and §5.1.
4. **Screen wiring** (after D step 2 lands): both screens register a `RealtimeSink`, render the badge
   from `RealtimeStatus`, append through the existing repository calls, and replace the static
   local-only copy. Badge state is derived, so only the existing drafts are saved.
5. **Copy + copy tests**, then **integration**: `App` install + wipe hook + `BaseActivity` hooks are
   split as in §8.1; docs (`PROJECT_INDEX.md` §1/§2/§4/§6/§9, `CHANGELOG.md`, `LAN_PAIRING.md` status,
   `D_INTEGRATION_AUDIT.md` INT-11/INT-12).

### 8.4 Dependency and gate table

| Step | Owner | Depends on | Gate |
|---|---|---|---|
| §0.1 storage adoption (no work: recorded) | lead | — | both notes reference the same four-table shape |
| Wire + guard | D | E's `SyncPrivacy` signature | `SyncWireTest`, `SyncGuardTest` green |
| Bridge + loopback e2e | D | wire | `LanSyncRunnerE2ETest`, `LanSyncReplayTest` green with real sockets |
| Remote provider + mock | D | wire/bridge | `HttpSyncContractTest`; remote disabled by default |
| Coordinator + lifecycle | D | bridge, E's `SyncSchedule`/`PeerReconnect` | `RealtimeHubTest`; no manifest pin changed |
| v7 data layer | E | its own note | `ExportDeleteContractTest` (38/35/7) green |
| Promotions | E | D's §3.2 schemas | `SyncPrivacyTest` 26/14/5; marker scans green |
| Real-time domain + badges | E | wire shapes | `WatchPartyConvergenceTest`, `CoworkConvergenceTest`, `RealtimeStatusTest` |
| Screen wiring | E | D step 2 | four badges; `RoadmapPlayScreenContractTest` green |
| Integration + docs | E | all | full offline gate via `src/build.ps1` |

The final gate is always the repository's offline gate (`clean assembleDebug testDebugUnitTest
assembleRelease lintDebug`); no step adds a dependency, a network resource or a generated artifact.

---

## 9. Risks and decisions

1. **Storage shape (resolved).** This note adopts E's four-table v7 shape; E's §0.4 adapter table is
   the integration note. Nothing in F requires a column, a table or an export key, so the earlier
   disagreement is closed rather than escalated.
2. **Address hints.** A resumed link needs a peer address and the pairing screen is the only place that
   has one. This design stores it in `pairspace_settings` on the first established link (dialer typed
   it, listener read `remoteAddress`) and reports `offline` with repair copy when it is missing. If the
   listener's `remoteAddress` is null, one more pairing-screen link fixes it; a later refinement is a
   manual address row in `PeersActivity`.
3. **Applier registry (gap in E, required here).** E specifies the ledger, the producer and the merge,
   but not the component that writes a merged winner back into `messages`/`gifts`/`watch_events`/…,
   and that component is what makes a pulled page visible. §1.5 requires one idempotent applier per
   allowlisted entity, a registry map, and a test that every allowlisted entity has one. This is E's
   work in the same batch as `DeltaSerializer`; without it sync looks broken while the ledger is
   quietly correct.
4. **Foreground hooks in `BaseActivity`.** E's plan hooks two screens; the real-time channels need any
   screen. This note requires the two `BaseActivity` lines instead. If the lead keeps E's placement,
   the watch-party and co-working screens must call the hooks themselves, and the badge will drop to
   "Degraded" whenever the hub loses its foreground owner.
5. **Ledger growth.** A per-row lamport plus the promoted real-time streams make `sync_events` the
   largest table. E's retention rule (5,000 rows / 90 days, never above a push watermark) plus the
   hub's 200-event window bound it; the runner refuses to advance a watermark past a pruned row.
6. **Real-time volume.** A long watch night produces ~1 event per second at most, inside the caps. The
   hub's own queue and window keep the bulk runner from starving, and `PRESENCE` is never stored.
7. **Capsule and album metadata.** Capsule metadata crosses only after `OPENED` and never carries the
   letter; album metadata never carries a path. Enabling anything more is a later change with its own
   copy ("Only the title and the date travel, never the letter").
8. **Presence and privacy.** A `PRESENCE` frame reveals "the app is open", which the two paired people
   already know. It carries no content, no screen name and no location, is never stored and is never
   retried.
9. **Remote relay trust.** The optional server sees the same envelope a LAN peer sees; the bearer is a
   shared operator credential, not an account. Self-hosting is the intended use and the feature stays
   off by default.
10. **Two-emulator LAN.** Two AVDs cannot reach each other on their own virtual routers, so the smoke
    checklist uses two real phones for the LAN cases and one emulator for the HTTPS/mock and lifecycle
    cases. The loopback JVM suite covers the protocol itself.
11. **Derived badge on return.** The badge is derived, not persisted, so a process death re-derives it.
    The trade-off is that "Degraded" can flash for one frame on return; the screen debounces the first
    frame by 300 ms.
