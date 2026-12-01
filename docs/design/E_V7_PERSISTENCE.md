# E — v7 persistence: paired phones, sync cursors, replay state and the delta ledger

Status: **design only — nothing in this document is implemented.** Branch
`feat/persistent-sync-phase3`, project `src/`, package `com.pairspace.app`. Everything below is a
target for the Phase-3 data change; `PROJECT_INDEX.md` §6 must keep listing "persistent `peers`
table and peer export/wipe" as **open** until that change lands green.

Companion reading, in this order:

1. [`PROJECT_INDEX.md`](../../PROJECT_INDEX.md) — navigation map, invariants, pinned counts.
2. [`../../AGENTS.md`](../../AGENTS.md) — privacy contract, quality gates, playbooks.
3. [`../LAN_PAIRING.md`](../LAN_PAIRING.md) — protocol threat model and the Phase 3/4 rollout note.
4. [`A_SCHEMA_DOMAIN.md`](A_SCHEMA_DOMAIN.md) — the shipped v6 wave and its contract tests.
5. [`B_SYNC_PAIRING.md`](B_SYNC_PAIRING.md) — transport, key schedule, sync engine, entity matrix.
6. [`D_INTEGRATION_AUDIT.md`](D_INTEGRATION_AUDIT.md) — INT-10 (this change) and its neighbours.

Package root for every Kotlin file below: `com.pairspace.app`; source root
`src/app/src/main/java/com/pairspace/app/` (written as `<src>/…`). New files start with
`// SPDX-License-Identifier: Apache-2.0`.

---

## 0. Scope reconciliation (read before the details)

### 0.1 What is in the tree today (the baseline this design must not break)

Verified against the branch, not against the older notes:

| Fact | Evidence (source of truth) |
|---|---|
| `AppDb.VERSION = 6` | `<src>/data/Db.kt` (`companion object`, `const val VERSION = 6`) |
| `AppDb.TABLES` holds exactly 34 names, `wipe()` iterates it | same file; `TABLES.forEach { execSQL("DELETE FROM $it") }` |
| `createV2Schema…createV6Schema`, wired into `createSchema`/`onUpgrade`/`onDowngrade` | same file |
| `Repositories.exportData()` emits exactly 33 top-level keys and `format = "pairspace.export.v1"` | `<src>/data/Repositories.kt`; pinned by `ExportDeleteContractTest` |
| `TokenCipher` owns two Keystore aliases (`pairspace.token.v1`, `pairspace.field.v1`) and a two-entry `deleteKeys()` | `<src>/core/TokenCipher.kt` |
| `FieldCipher` wraps the field alias only | `<src>/core/FieldCipher.kt` |
| `LanTransport`, `LanKeySource`, `StoredPeer`, `LanSessionKeys` (96 bytes), `ReplayWindow` (64-wide), `SyncMerge`, `SyncEvent` exist and are JVM-tested | `<src>/pairing/` |
| `PeerDirectory`, `SyncController`, `PairingEnvironment`, `PairingEnvironmentRegistry`, `PeerInfo`, `SyncReport` are the UI seam; **no real implementation is installed** | `<src>/pairing/PeerDirectory.kt`; `App.onCreate` never calls `PairingEnvironmentRegistry.install` |
| Pairing/peers screens are private activities already wired into the hub and Settings | `AndroidManifest.xml`, `ManifestContractTest` (46 activities, 10 permissions, 5 receivers) |
| `BootReceiver` already handles `BOOT_COMPLETED`/`MY_PACKAGE_REPLACED`/`TIME_SET`/`TIMEZONE_CHANGED` off the main thread | `<src>/features/system/BootReceiver.kt` |
| No `sync_device_id`, no lamport counter, no remote-sync settings fields yet | `<src>/data/SettingsStore.kt` |

So Phase 3 is **one additive schema wave plus the data layer that fills the seam that already
exists**. No screen needs a second wiring path, and no manifest entry changes.

### 0.2 This note supersedes `B_SYNC_PAIRING.md` §3.1–§3.5 (and only those)

`B` pinned **two** tables (`peers`, `sync_events`) with the cursors as columns on `peers`. This note
pins **four** (`peers`, `peer_watermarks`, `peer_replay`, `sync_events`), because a two-device
delta stream needs a cursor **per entity**, a replay window **per direction**, and an idempotent
ledger — three different lifetimes that must not share one row:

| Concern | B's shape | This note | Why the change |
|---|---|---|---|
| Cursor | `sync_pulled_lamport`/`sync_pushed_*` columns | `peer_watermarks(peer_id, entity, lamport, last_event_id)` | `SyncMerge` orders by `(lamport, tombstone, deviceId)` **per row**, and a push window is per entity. A single pair of columns cannot express "chat is at 12, groceries at 40" without a JSON blob in a column, which defeats indexing and the one-row-one-fact rule. |
| Replay/nonce state | none (in-memory only) | `peer_replay(peer_id, direction, highest_seq, window_state)` | A process death mid-link must not silently reset the acceptance floor; the row makes the floor durable and testable (§2.3). |
| Ledger dedupe key | `PRIMARY KEY(id, device_id)` | `event_id TEXT NOT NULL UNIQUE` | The ledger keys on the **event** (a ULID minted once by its origin), not on the entity row: a retry after a timeout re-sends the same event id and must be a no-op (`INSERT OR IGNORE`). The entity row id travels inside the payload and is what `SyncMerge` keys on. |

Everything else in `B` stands unchanged: the handshake, key schedule, SAS, framing, timeouts,
`SyncEngine`, the entity naming style, and the "foreground only, no service, no discovery"
constraints.

### 0.3 Exact deltas at a glance (the numbers every pin below uses)

| Inventory | Today | After v7 |
|---|---|---|
| `AppDb.VERSION` | 6 | **7** |
| `AppDb.TABLES` | 34 | **38** (`peers`, `peer_watermarks`, `peer_replay`, `sync_events`) |
| `Repositories.exportData()` top-level keys | 33 | **35** (`peers`, `syncWatermarks`) |
| v7 `CREATE TABLE IF NOT EXISTS` | — | **4** |
| v7 `CREATE INDEX IF NOT EXISTS` | — | **5** |
| Keystore aliases (`TokenCipher`) | 2 | **3** (`pairspace.peer.v1`) |
| Manifest activities / receivers / permissions / services+providers | 46 / 5 / 10 / 0 | **unchanged** |
| Sync entity allowlist | — | **23** allowed, **14** forbidden, **8** reserved (§4) |
| Media directories | 3 (`albums`, `capsules`, `postcards`) | **unchanged** — v7 stores no media |

Two consequences worth stating plainly:

* The bulk is data-layer code, not UI: the pairing screens already render `PeerInfo`/`SyncReport`
  from the seam, so they need no new data path.
* Every number above is an **exact** pin in a contract test (§5.4). Never widen one to a range.

### 0.4 Reconciliation with `F_SYNC_RUNTIME.md` §1.2 — **needs a lead decision**

`docs/design/F_SYNC_RUNTIME.md` was written alongside this note and its §1.2 states the storage
contract the LAN runner wants. That contract was written against **`B` §3.1's two-table shape**, so
it and this note currently disagree on four points. Nothing in this section changes the pins above;
it is a decision sheet plus the adapter that lets both land without editing the pinned DDL.

| # | F §1.2 expects | E (this note, per the Phase-3 brief) | Blocker? |
|---|---|---|---|
| 1 | pull/push cursors as **columns on `peers`** | `peer_watermarks(peer_id, entity, lamport, last_event_id)` | Yes — a column vs a table |
| 2 | `SyncCursor(lamport, deviceId)`, device-global | `SyncCursor(lamport, lastEventId)`, **per entity** | Yes — different cursor semantics |
| 3 | `sync_events(id, device_id, …, deleted, …)`, PK `(id, device_id)` | `sync_events(event_id UNIQUE, origin_device, applied_at, …)`, no `deleted` | Yes — different dedupe/replica key |
| 4 | export gains `syncEvents` **and** `peers` (36 keys) | export gains `peers` **and** `syncWatermarks`; `sync_events` is an internal-only exclusion (35 keys) | Yes — different export surface |

**Adapter (recommended if the lead keeps E's shape):** F's `SyncStore` is implementable over the
four v7 tables without a schema change, because a *page* cursor and a *per-entity* watermark are
different bookmarks, not one thing:

| `SyncStore` member | Implementation over E's tables |
|---|---|
| `ownEventsAfter(cursor, limit)` | `sync_events WHERE origin_device = :local AND lamport > :cursor.lamport ORDER BY lamport, event_id LIMIT …` |
| `peerEventsAfter(deviceId, cursor, limit)` | same query with `origin_device = :deviceId`; the tie-break is `event_id` (a ULID), which is monotone per origin, so the ordering is the same one F expects from `(lamport, deviceId)` |
| `applyPage(peer, applied, nextPull)` | E's `PeerRepository.commitPage(peer, cursors, appliedEventIds, status, atMs)` — one transaction, rows + cursor + status (§3.3) |
| `recordPushed(peer, through)` | `commitPage` with an empty `appliedEventIds` and the page cursor advanced |
| `nextLamport()` / `appendLocal()` / `cursors()` | `SyncLedger.append` / `pending` / a `PeerRepository.watermark` row |

Two requirements from F that this note **adopts because they are strictly better**, and pins:

* **One lamport tick per appended ledger row** (F §1.2 req. 2). Two rows of the same origin never
  share a lamport, so a `(lamport, eventId)` page cursor is lossless. Enforced by the allocator
  (one counter, one write per row, persisted through `settings.syncLamport` on a rare `commit()`),
  asserted by a test that appends 200 rows and sees 200 distinct lamports. It is **not** a unique
  index: the ledger is written in single-row transactions, and a unique index on
  `(lamport, origin_device)` would turn a retry race into a constraint error instead of a no-op.
* **The ledger never logs payload text** (F §1.2 req. 4), in addition to §2.6's key rule: a log call
  in `data/` may name an event id, an entity or an error code — never `payload` or a field value.

**If the lead instead adopts F's shape**, this note's delta is mechanical and small: drop
`peer_watermarks`/`peer_replay` and the §3.3 `commitPage`; add four cursor columns and `deleted` to
`sync_events`; export `syncEvents` (36 keys, one internal-only exclusion instead of three); pins
become 36 tables / 36 keys / version 7 / one index set. The privacy allowlist (§4), the encryption
rules for keys (§2), and the wipe order (§5.3) are unchanged either way — those are the parts that
must not be renegotiated.

Until the lead decides, **D and C must not start C1/D3**: the schema and the `PeerRepository`
interface are exactly what the two shapes disagree about.

---

## 1. DB v7 — the additive migration

### 1.1 Wiring into `data/Db.kt`

`createV7Schema(db)` is a new private member of `AppDb`, called from exactly three places, all
`IF NOT EXISTS`:

```kotlin
// companion object: VERSION 6 -> 7, plus a v7 line in the version KDoc.
const val VERSION = 7

// onUpgrade: append after the v6 guard, never replace it.
if (oldVersion < 6) createV6Schema(db)
if (oldVersion < 7) createV7Schema(db)

// onDowngrade: re-assert the newest level too (lossless, additive).
createV6Schema(db)
createV7Schema(db)

// createSchema: last call, so a fresh install converges on the same schema.
createV6Schema(db)
createV7Schema(db)
```

`TABLES` gains four names at the end, parents before children, so `wipe()`'s `DELETE FROM` order
stays readable (SQLite does not enforce it):

```kotlin
    // v7 phase 3: paired phones, per-entity sync cursors, per-direction replay state and the
    // delta ledger. The ledger and the replay rows are internal transport state and are the only
    // two tables deliberately excluded from the export (see docs/design/E_V7_PERSISTENCE.md §5).
    "peers", "peer_watermarks", "peer_replay", "sync_events",
```

`wipe()` itself is **not** edited: it already iterates `TABLES`, which is exactly why the registry
is the single place a table is registered.

> **Placement constraint (do not skip this).** `createV7Schema` must be declared **after** the
> `ensureColumn` helper, not between `createV6Schema` and `ensureColumn`.
> `Phase1SchemaContractTest.v6Block()` cuts the v6 block at the `ensureColumn` KDoc
> (`"Adds [column]"`); a v7 function inserted before that helper would be swallowed into the v6
> slice and turn its exact counts (18 tables / 13 indexes / 31 `IF NOT EXISTS`) red for a reason
> that has nothing to do with v6. Placing v7 after the helper keeps the shipped v6 pins byte-for-
> byte intact, which is the whole discipline of that test.

### 1.2 DDL — `createV7Schema(db)` (verbatim target)

```kotlin
/**
 * v7: the Phase-3 pairing persistence. Four additive tables and five indexes; every statement is
 * `CREATE … IF NOT EXISTS`, so a fresh install, a v6 upgrade and a retried/interrupted upgrade
 * converge and no data is ever dropped, renamed or retyped.
 *
 * Encryption follows the project rule: `peers.label` is user-authored text and goes through
 * [FieldCipher]; `peers.keys_wrapped` and `peer_replay.window_state` are credentials/transport
 * state and go through [TokenCipher]'s `pairspace.peer.v1` alias; `sync_events.payload` is
 * user content and goes through [FieldCipher]. Ids, timestamps, enums, counters and lamports stay
 * plain because they are queried, ordered and indexed.
 *
 * There is deliberately no `ALTER`, no `ensureColumn` and no `DROP` here: v7 is table-only, like
 * v6. See docs/design/E_V7_PERSISTENCE.md §1 and §2.
 */
private fun createV7Schema(db: SQLiteDatabase) {
    // P1 paired phones ---------------------------------------------------------
    // One row per paired install. `keys_wrapped` is the wrapped 96-byte root schedule; it is the
    // credential for the link and the only column `PeerKeyVault` may read it from.
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS peers(
            device_id TEXT PRIMARY KEY, label TEXT NOT NULL DEFAULT '',
            public_key TEXT NOT NULL, self_role TEXT NOT NULL,
            key_generation INTEGER NOT NULL DEFAULT 1, keys_wrapped TEXT NOT NULL,
            last_sync_at INTEGER, last_sync_status TEXT NOT NULL DEFAULT '',
            created_at INTEGER NOT NULL, sas_verified_at INTEGER)"""
    )
    db.execSQL("CREATE INDEX IF NOT EXISTS idx_peers_created ON peers(created_at)")

    // P2 per-entity delta cursors ---------------------------------------------
    // (lamport, last_event_id) is the cursor of one entity for one peer: the merge order is
    // (lamport, tombstone, deviceId), so a bare lamport would skip the events that tie.
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS peer_watermarks(
            peer_id TEXT NOT NULL, entity TEXT NOT NULL,
            lamport INTEGER NOT NULL DEFAULT 0, last_event_id TEXT,
            updated_at INTEGER NOT NULL, PRIMARY KEY(peer_id, entity))"""
    )
    db.execSQL(
        "CREATE INDEX IF NOT EXISTS idx_peer_watermarks_lamport " +
            "ON peer_watermarks(peer_id, lamport)"
    )

    // P3 per-direction replay state -------------------------------------------
    // A durable mirror of the 64-frame window: highest committed sequence number plus the bitmap,
    // TokenCipher-wrapped together with the session tag that makes the mirror meaningful (§2.3).
    // `highest_seq = -1` is the empty-window sentinel, matching ReplayWindow.highest.
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS peer_replay(
            peer_id TEXT NOT NULL, direction TEXT NOT NULL,
            highest_seq INTEGER NOT NULL DEFAULT -1, window_state TEXT NOT NULL DEFAULT '',
            updated_at INTEGER NOT NULL, PRIMARY KEY(peer_id, direction))"""
    )

    // P4 delta ledger: outbox while applied_at IS NULL, inbox once applied ------
    // `event_id` is a ULID minted once by its origin, so it is the idempotency key and a retried
    // batch collapses through INSERT OR IGNORE. `payload` is FieldCipher(JSON); the entity row id
    // lives inside the payload and is what SyncMerge keys on.
    db.execSQL(
        """CREATE TABLE IF NOT EXISTS sync_events(
            event_id TEXT NOT NULL UNIQUE, entity TEXT NOT NULL, op TEXT NOT NULL,
            payload TEXT NOT NULL, lamport INTEGER NOT NULL, origin_device TEXT NOT NULL,
            created_at INTEGER NOT NULL, applied_at INTEGER)"""
    )
    db.execSQL(
        "CREATE INDEX IF NOT EXISTS idx_sync_events_order ON sync_events(lamport, origin_device)"
    )
    db.execSQL("CREATE INDEX IF NOT EXISTS idx_sync_events_pending ON sync_events(applied_at)")
    db.execSQL(
        "CREATE INDEX IF NOT EXISTS idx_sync_events_entity ON sync_events(entity, created_at)"
    )
}
```

### 1.3 Column census — what each column is for, and why that type

| Table | Column | Type / nullability | Encrypted | Reason |
|---|---|---|---|---|
| `peers` | `device_id` | `TEXT PRIMARY KEY` | no | Peer install UUID; the identity every lookup and cursor keys on |
| | `label` | `TEXT NOT NULL DEFAULT ''` | **FieldCipher** | The only user-authored value on this row ("Sam's phone"); blank renders as "Partner's phone" (`PeersCopy.labelFor`) |
| | `public_key` | `TEXT NOT NULL` | no (public by definition) | base64 X.509 SubjectPublicKeyInfo verified at pairing; it travels in the hello record in the clear, so it is not a secret, and `LanKeySource.StoredPeer` needs the bytes |
| | `self_role` | `TEXT NOT NULL` | no | `"A"`/`"B"` enum; `PairRole.label`, parsed with a `runCatching` default like every other enum column |
| | `key_generation` | `INTEGER NOT NULL DEFAULT 1` | no | +1 on every re-key; the session tag binds to it (§2.3) and "key changed" is reported against it |
| | `keys_wrapped` | `TEXT NOT NULL` (no default) | **TokenCipher `pairspace.peer.v1`** | The 96-byte root schedule; deliberately no default so a row can never exist without a credential (see §2.2 for the TEXT-vs-BLOB decision) |
| | `last_sync_at` | `INTEGER` (null = never) | no | Epoch ms; `null`/`0` renders "Never synced", never epoch 0 |
| | `last_sync_status` | `TEXT NOT NULL DEFAULT ''` | no | Closed vocabulary `ok｜offline｜auth｜key_changed｜conflict｜error:<code>`; `PeersCopy.statusFor` already maps it |
| | `created_at` | `INTEGER NOT NULL` | no | Pairing time; ordering and the export |
| | `sas_verified_at` | `INTEGER` (null = not verified) | no | Set only after both humans compared the six digits (`PeerKeyVault.store` runs after `SAS_CONFIRM` in both directions) |
| `peer_watermarks` | `peer_id` | `TEXT NOT NULL`, PK part | no | `peers.device_id` |
| | `entity` | `TEXT NOT NULL`, PK part | no | Allowlisted entity key (§4.1) |
| | `lamport` | `INTEGER NOT NULL DEFAULT 0` | no | Cursor position in the merge order |
| | `last_event_id` | `TEXT` (null before the first page) | no | Tie-breaker inside one lamport; also the resume key for a paged pull |
| | `updated_at` | `INTEGER NOT NULL` | no | Diagnostics and the export |
| `peer_replay` | `peer_id`/`direction` | `TEXT NOT NULL`, PK | no | `Direction.wire` (`a2b`/`b2a`) |
| | `highest_seq` | `INTEGER NOT NULL DEFAULT -1` | no | `-1` = empty window, the same sentinel `ReplayWindow.highest` uses; a plain counter cannot hold a secret |
| | `window_state` | `TEXT NOT NULL DEFAULT ''` | **TokenCipher `pairspace.peer.v1`** | Base64 bitmap + session tag envelope; empty string = "no window yet" (never a plaintext bitmap) |
| | `updated_at` | `INTEGER NOT NULL` | no | — |
| `sync_events` | `event_id` | `TEXT NOT NULL UNIQUE` | no | ULID; the idempotency key |
| | `entity` | `TEXT NOT NULL` | no | Allowlisted entity key |
| | `op` | `TEXT NOT NULL` | no | `upsert｜delete` (the `deleted` flag of `SyncEvent` is derived from it) |
| | `payload` | `TEXT NOT NULL` | **FieldCipher** | Plaintext JSON inside the tunnel, encrypted at rest; the DAO decrypts before merge/export |
| | `lamport` | `INTEGER NOT NULL` | no | Merge order |
| | `origin_device` | `TEXT NOT NULL` | no | Who wrote it; also the echo filter (skip events whose `origin_device` is this install) |
| | `created_at` | `INTEGER NOT NULL` | no | Ledger order and the push window |
| | `applied_at` | `INTEGER` (null = pending) | no | The outbox/inbox switch: one table, one index, no second queue |

### 1.4 DAOs (same file, house style)

Four DAOs next to the existing ones, each doing SQL only — no policy, no privacy decisions, no
`SyncMerge`:

```kotlin
class PeerDao(private val db: AppDb) {
    fun list(): List<PeerRow>                       // ORDER BY created_at ASC
    fun byId(deviceId: String): PeerRow?
    fun upsert(row: PeerRow): Boolean               // CONFLICT_REPLACE on device_id
    fun updateKeys(deviceId: String, wrapped: String, generation: Int): Boolean
    fun markVerified(deviceId: String, atMs: Long)
    fun markSynced(deviceId: String, atMs: Long, status: String)
    fun relabel(deviceId: String, labelEnc: String)
    fun delete(deviceId: String): Int
}

class PeerWatermarkDao(private val db: AppDb) {
    fun list(peerId: String): List<PeerWatermarkRow>
    fun byId(peerId: String, entity: String): PeerWatermarkRow?
    fun deleteAll(peerId: String): Int              // inside the caller's transaction
}

class PeerReplayDao(private val db: AppDb) {
    fun byId(peerId: String, direction: String): PeerReplayRow?
    fun upsert(row: PeerReplayRow)
    fun deleteAll(peerId: String): Int
}

class SyncEventDao(private val db: AppDb) {
    fun insertIgnore(row: SyncEventRow): Boolean    // INSERT OR IGNORE -> false when it was a retry
    fun pending(limit: Int): List<SyncEventRow>     // applied_at IS NULL, ORDER BY lamport, event_id
    fun after(lamport: Long, eventId: String?, entity: String?, limit: Int): List<SyncEventRow>
    fun byEntity(entity: String, limit: Int): List<SyncEventRow>
    fun markApplied(eventIds: Collection<String>, atMs: Long): Int
    fun countPending(): Int
}
```

`PeerRow`, `PeerWatermarkRow`, `PeerReplayRow`, `SyncEventRow` are plain data classes declared in
`Db.kt` (the v3 precedent: `Trip`, `TripPlace`, `PinnedStatus` live there). They carry **stored**
strings (already encrypted); decryption happens in the repository (§3), never in the DAO, so there
is exactly one decrypt point per column and the DAO cannot accidentally leak ciphertext upward.

### 1.5 Migration behaviour, restated because it is easy to get wrong

1. **Fresh install** → `onCreate` → `createSchema` → v6 then v7: 38 tables, 5 new indexes.
2. **v6 upgrade** → `onUpgrade(old=6, new=7)` → only `createV7Schema` runs.
3. **v5 → v7** → both v6 and v7 blocks run, in order.
4. **Downgrade** (an older build opening the v7 file) → `onDowngrade` re-asserts every level;
   unknown tables/columns are simply ignored by the older DAOs' explicit reads, and no data is
   dropped.
5. **Interrupted upgrade** → every statement is `IF NOT EXISTS`, so re-running the block converges.
6. **Idempotence proof**: the new contract test counts `IF NOT EXISTS` occurrences and forbids
   `DROP`/`ALTER`/`RENAME`/`DELETE`/`ensureColumn` inside the v7 block, exactly like
   `Phase1SchemaContractTest` does for v6.

---

## 2. Encryption policy

One sentence: **credentials and transport state go through `TokenCipher`'s peer alias, peer labels
go through `FieldCipher`, and nothing that is an id, timestamp, enum, counter or lamport is
encrypted at all.**

### 2.1 `core/TokenCipher.kt` — the third alias

Additive only; the existing two aliases, the `enc:v1:` format and the never-throw contract do not
change:

```kotlin
private const val PEER_ALIAS = "pairspace.peer.v1"

/** Wraps the peer root schedule / replay state with the pairing-only Keystore alias. */
internal fun encryptPeer(value: String): String = encryptWith(PEER_ALIAS, value)

/** Unwraps peer material; a value without the enc:v1: prefix is returned unchanged (caller must reject it). */
internal fun decryptPeer(value: String): String = decryptWith(PEER_ALIAS, value)

fun deleteKeys() {                       // v7: three aliases, same one call site
    keyCache.clear()
    runCatching {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        listOf(TOKEN_ALIAS, FIELD_ALIAS, PEER_ALIAS).forEach { alias ->
            if (keyStore.containsAlias(alias)) keyStore.deleteEntry(alias)
        }
    }.onFailure { Logx.w("Could not delete Keystore keys", it) }
}
```

Why the peer material is **not** under `pairspace.field.v1`: the field key decrypts every
user-authored column on every read and is deleted only at the end of a full wipe; the peer root is
a long-lived credential with a different rotation story (re-key ⇒ `key_generation + 1`, keys
rewritten, peers row kept). Separate aliases mean "rotate or delete the credential" and "keep
reading my journal" can never interfere — the same reasoning that already separates the token and
field aliases.

### 2.2 `peers.keys_wrapped` — format, TEXT, and why not BLOB

Chosen shape: `TEXT` holding `TokenCipher.encryptPeer(json)` where `json` is

```json
{"v":1,"a2b":"<base64 32 bytes>","b2a":"<base64 32 bytes>","confirm":"<base64 32 bytes>"}
```

i.e. the **96-byte schedule** (`LanSessionKeys.okm()` = `a2b || b2a || confirm`), base64-per-field
so a truncated or reordered blob fails loudly instead of silently deriving wrong keys.

The brief allows `BLOB`; `TEXT` is chosen for three concrete reasons:

1. `TokenCipher` is string-in/string-out and its format is `enc:v1:<b64 iv>:<b64 ct+tag>`. A BLOB
   column would need a second cipher path, a second prefix check and a second `deleteKeys`
   interaction — two ways to hold the same secret is how a "keys never in plaintext" rule rots.
2. The `enc:v1:` prefix is the **plaintext tripwire**: `PeerKeyVault` refuses to unwrap anything
   without it. `TokenCipher.encrypt` degrades to returning plaintext when the Keystore is
   unavailable, so the prefix is the only thing that lets the data layer *detect* that degradation
   and fail closed (§2.6).
3. A `BLOB` in a `TEXT`-everywhere schema makes every export/serialisation path branch, and the
   export must be provably free of this column at all.

`keys_wrapped` deliberately has **no default**: a `peers` row may not exist without a credential,
so `INSERT` that forgets it fails loudly at the schema level instead of creating a keyless pairing.

### 2.3 `peer_replay.window_state` — the durable mirror, with a session tag

The live `ReplayWindow` is per connection and starts empty; the persisted row exists so a process
death cannot quietly lower the acceptance floor, and so a rollback attempt is visible. Because the
v7 columns are fixed (`highest_seq`, `window_state`, `updated_at`), the session identity is carried
**inside** the encrypted envelope:

```json
{"v":1,"session":"<base64 first 16 bytes of SHA-256(nonceA || nonceB || key_generation)>",
 "bits":"<base64 8-byte big-endian bitmap>"}
```

Semantics (normative):

1. **Link start.** Build `sessionTag` from the two handshake nonces and `peers.key_generation`,
   then read `peer_replay(peer_id, direction)`. If the stored tag equals the live one, seed
   `ReplayWindow` with `highest_seq` + `bits`; otherwise the row belongs to an earlier session and
   is **reset**, not treated as an error (RESUME derives fresh keys from fresh nonces, so a new
   tag is normal).
2. **Commit point.** The window advances only after the GCM tag verifies (`ReplayWindow.markSeen`
   already has that ordering; `LanTransport` must not change it). The row is written afterwards:
   at most once per 32 committed frames and unconditionally on `close()` — a per-frame write would
   be one SQLite transaction per 64 KiB frame.
3. **Failure.** A frame accepted by `accept()` but rejected by `open()` must not move the row:
   same rule as the in-memory window, for the same reason (one forged frame must not burn a
   legitimate sequence number).
4. **Never exported.** The row is transport state, not user data (§5.1). It is wiped with the peer
   row (§3.5) and by `TABLES` on delete-all.
5. **`direction`** stores `Direction.wire` (`"a2b"` / `"b2a"`), so a row is unambiguous even if
   the enum is ever reordered; unknown values are ignored on read.

`ReplayWindow` gains two additive members so the mirror can be seeded without reflection:

```kotlin
/** The committed bitmap, for persistence. Meaningless when [highest] < 0. */
fun snapshot(): Long = bitmap

/** Seeds the window from a persisted snapshot; negative [highest] clears it. */
fun restore(highest: Long, bits: Long) { ... }   // validates: highest < 0 => reset()
```

Both are pinned by new `ReplayWindowTest` cases (round-trip a window of N frames, `restore(-1, …)`
equals `reset()`, a restored window rejects exactly the sequences the live one rejected).

### 2.4 Peer labels — `FieldCipher`

`peers.label` is the only user-authored text on the row, so it is the only `FieldCipher` column in
v7, alongside `sync_events.payload`. Both are encrypted on write and decrypted at the repository
boundary (§3). Label rules (unchanged from Phase 2's UI): trim, cap at 60 characters, blank ⇒
render "Partner's phone"; a label that fails to decrypt reads as blank and never as ciphertext.

### 2.5 Deliberately plain (and why)

Same list as `A_SCHEMA_DOMAIN.md` §2.2, extended to the new columns: every `*_id`, every
`created_at`/`updated_at`/`applied_at`/`last_sync_at`/`sas_verified_at`, `key_generation`,
`lamport`, `highest_seq`, `public_key` (public by definition), `self_role`, `direction`, `entity`,
`op`, `origin_device`. These are keys, orders, ranges and enums: they are queried, indexed and
compared, and encrypting them would break every cursor query while protecting nothing that is not
already public or non-secret metadata.

### 2.6 Keys never in an export and never in a log (enforceable rules)

1. **No key material leaves `data/`/`core/`.** `Repositories.exportData()` never reads
   `keys_wrapped` or `window_state`: the peers block is built by explicit `JSONObject.put` calls on
   the `PeerInfo` projection, and `PeerInfo` has no key field at all (it is the shipped five-field
   type plus `lastSyncStatus`). A test asserts the export block's field names are exactly the
   pinned list and contain none of `keys_wrapped｜a2b｜b2a｜confirm｜okm｜window_state｜highest_seq｜
   sync_token`.
2. **No key material in a log.** `Logx`/`android.util.Log` calls in `pairing/`, `data/` and
   `core/` may name an error **code**, never a value: the new `PeerKeyVault` logs
   `Logx.w("peer keys unavailable: " + error.code)` and nothing else. A static test scans those
   three package trees for any log call whose argument expression mentions
   `a2b`/`b2a`/`confirm`/`okm`/`keysWrapped`/`keys_wrapped`/`windowState`/`window_state`/
   `transportKeys`/`rootKeys`.
3. **No key material in `toString`.** `LanSessionKeys` is a data class over three `ByteArray`s, so
   its generated `toString` prints reference identities rather than bytes — but it must still never
   be logged or interpolated into copy. The static test above is the pin; `PeerKeyVault` also avoids
   including the row it read in any message.
4. **Fail closed on degradation.** `TokenCipher.encryptPeer` returns its input unchanged when the
   Keystore is unavailable. `PeerKeyVault.store` therefore checks `TokenCipher.isEncrypted(wrapped)`
   **before** writing and returns `Outcome.Err(LanError.KEYSTORE_UNAVAILABLE)` if it is not
   encrypted: a pairing is never persisted with plaintext keys. Symmetrically, `lookup`/`pairedPeer`
   return `null` for a stored blob without the prefix, and the transport surfaces
   `keystore_unavailable` rather than attempting a handshake with a bogus key.
5. **One reader.** `keys_wrapped` is read only by `PeerKeyVault`; the DAOs return the stored string
   and the repository never decrypts it. `PeerRepository.updateKeys` takes **plaintext 96 bytes**
   from the transport and hands them to the vault, which wraps them — the plaintext never reaches a
   DAO.

---

## 3. `PeerRepository`, `PeerKeyVault` and the repository façade

### 3.1 Layering (already half-built; this finishes it)

```text
PairingActivity / PeersActivity            (features/pairing/, unchanged)
        │  reads PairingEnvironmentRegistry.get()
        ▼
PairingEnvironment  (pairing/, pure)  ── installed by ── App.onCreate → RepositoriesPairingEnvironment (data/)
        ├── peers(): PeerDirectory        ← DB implementation (data/DbPeerRepository.kt)
        ├── lanKeys(): LanKeySource       ← PeerKeyVault (data/)
        ├── sync(): SyncController?       ← SyncCoordinatorImpl (data/)
        └── closeAll()                    ← closes the coordinator + live link (wipe path)
```

Rules:

* **Pure interfaces stay in `pairing/`** (`PeerRepository`, `SyncLedger`, `SyncPrivacy`,
  `SyncSchedule`, `PeerKeyBlob`, plus the shipped `PeerDirectory`/`LanKeySource`/`SyncController`/
  `PairingEnvironment`). No `import android.` and no `org.json` in `pairing/` — that is what keeps
  them JVM-testable.
* **Implementations live in `data/`** (`DbPeerRepository`, `PeerKeyVault`, `DbSyncLedger`,
  `SyncCoordinatorImpl`, `RepositoriesPairingEnvironment`).
* **Screens never hold a DAO.** Content goes through `Repositories`; pairing/sync goes through
  `PairingEnvironment`. The two screens already follow this; a reviewer checks it did not slip in
  C's diff.
* `PeerDirectory` (the shipped, smaller interface) stays — `DbPeerRepository` implements it by
  delegation, so `PeersActivity` compiles and behaves unchanged. `PeerRepository` is the richer
  data-layer contract the new code uses.

### 3.2 `pairing/PeerRepository.kt` (pure, the contract)

```kotlin
/** One cursor position of one entity for one peer. */
data class SyncCursor(val lamport: Long = 0L, val lastEventId: String? = null)

/** The persisted replay window of one direction (see §2.3). */
data class ReplaySnapshot(
    val sessionTag: String,
    val highestSeq: Long,
    val bitmap: Long,
)

/**
 * Persistence contract of paired phones. Implemented in `data/` over the v7 DAOs; every method is
 * allowed to block and is called off the UI thread. `keys` parameters are the plaintext 96-byte
 * root schedule — the implementation wraps them before they reach a DAO.
 */
interface PeerRepository {

    /** Every paired phone, oldest pairing first (v1: zero or one). */
    fun peers(): List<PeerInfo>

    /** The pairing with [deviceId], or null. */
    fun peer(deviceId: String): PeerInfo?

    /** Writes the pairing row + wrapped keys in one transaction (PAIR, after both SAS confirms). */
    fun save(peer: PeerInfo, keys: ByteArray): Outcome<Unit>

    /** Replaces the root schedule, bumps [generation] and keeps cursors (re-pair / re-key). */
    fun updateKeys(deviceId: String, keys: ByteArray, generation: Int): Outcome<Unit>

    /** Records the SAS comparison time; idempotent, never creates a row. */
    fun markVerified(deviceId: String, atMs: Long)

    /** Records one finished sync attempt: stamp + closed-vocabulary status. */
    fun markSynced(deviceId: String, atMs: Long, status: String)

    /** The cursor of one entity, or null when nothing was pulled for it yet. */
    fun watermark(deviceId: String, entity: String): SyncCursor?

    /** Every cursor of [deviceId], in entity order. */
    fun watermarks(deviceId: String): List<Pair<String, SyncCursor>>

    /**
     * Advances the given cursors, marks [applied] ledger rows as applied and writes the status,
     * **all in one transaction with the applied rows** so a crash cannot skip or replay a page.
     * Returns how many cursor rows were written.
     */
    fun commitPage(
        deviceId: String,
        cursors: Map<String, SyncCursor>,
        appliedEventIds: Collection<String>,
        status: String,
        atMs: Long,
    ): Outcome<Int>

    /** The persisted replay window of one direction, or null when none was stored. */
    fun replayState(deviceId: String, direction: Direction): ReplaySnapshot?

    /** Overwrites one direction's replay window (called at most every 32 frames and on close). */
    fun saveReplayState(deviceId: String, direction: Direction, snapshot: ReplaySnapshot, atMs: Long): Outcome<Unit>

    /**
     * Forgets one pairing in one transaction: `peers` row, wrapped keys (with the row),
     * `peer_watermarks`, `peer_replay` and the **pending inbound** ledger rows that can no longer
     * be applied (`applied_at IS NULL AND origin_device = <deviceId>`). Local pending outbox rows
     * are kept so a re-pair can push them; shared content rows are kept, as the UI promises.
     */
    fun deletePeer(deviceId: String): Outcome<Int>
}
```

`markVerified`, `markSynced` are deliberately `Unit`-returning: they are idempotent bookkeeping and
a vanished peer is not an error (the shipped `PeerDirectory` contract says exactly that). Everything
that can fail meaningfully returns `Outcome`.

### 3.3 `commitPage` — the transactional cursor rule

The one rule that makes a delta pull crash-safe:

```sql
BEGIN IMMEDIATE;
  UPDATE sync_events SET applied_at = :now WHERE event_id IN (:ids);   -- the merged page
  INSERT OR REPLACE INTO peer_watermarks(peer_id, entity, lamport, last_event_id, updated_at)
    VALUES (:peer, :entity, :lamport, :lastEventId, :now);             -- same transaction
  UPDATE peers SET last_sync_at = :now, last_sync_status = :status WHERE device_id = :peer;
COMMIT;
```

Consequences, all testable without Android:

* A crash before `COMMIT` leaves both the events unapplied **and** the cursors unmoved, so the page
  is pulled again and re-merging is a no-op (`SyncMerge` keys on the row id, the ledger keys on the
  event id).
* A crash after `COMMIT` cannot skip a page.
* The status write rides the same transaction, so `PeersActivity` never renders "ok" for a page
  that was not committed.

`save()` is the other transaction: `peers` upsert + the wrapped-key blob are one write, because a
row without a credential is the one state the link cannot recover from.

### 3.4 `data/DbPeerRepository.kt` — mapping

| Interface member | DAO calls | Notes |
|---|---|---|
| `peers()` / `peer()` | `PeerDao.list()` / `byId()` | `label` decrypted with `FieldCipher`; `last_sync_at ?: 0L` so `PeerInfo.hasSynced()` stays "Never" |
| `save()` | `PeerDao.upsert()` | wraps via `PeerKeyVault.wrap()`, sets `created_at`, `sas_verified_at = now`, `key_generation = 1` |
| `updateKeys()` | `PeerDao.updateKeys()` | wraps first; fails `keystore_unavailable` if not wrapped |
| `markVerified()` / `markSynced()` | `PeerDao.markVerified()` / `markSynced()` | `markSynced` clamps a blank status to `""` |
| `watermark()` / `watermarks()` | `PeerWatermarkDao.byId()` / `list()` | `last_event_id` null is a legal first cursor |
| `commitPage()` | `PeerWatermarkDao` + `SyncEventDao.markApplied()` + `PeerDao.markSynced()` | one `db.writableDatabase.beginTransaction()` |
| `replayState()` | `PeerReplayDao.byId()` | unwrap `window_state`; a non-`enc:v1:` blob returns `null` (fail closed) |
| `saveReplayState()` | `PeerReplayDao.upsert()` | wrap `{v,session,bits}` |
| `deletePeer()` | `PeerDao.delete()` + watermark/replay deletes + `SyncEventDao` pending-inbound delete | one transaction, in that order |

`DbPeerRepository` also implements `PeerDirectory` (`peers()`, `save()`, `markSynced()`, `unpair()`)
by delegating to the members above, so the existing screens and `LanTransport`'s `LanKeySource`
seam are satisfied by one object.

### 3.5 `data/PeerKeyVault.kt` — the credential seam

```kotlin
// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.data

/**
 * Keystore-backed [LanKeySource] over the v7 `peers` row. This is the only reader and the only
 * writer of `peers.keys_wrapped`; plaintext 96-byte material exists only inside this class and the
 * link that is using it.
 */
class PeerKeyVault(
    private val peers: PeerRepository,
    private val clock: Clock = SystemClock,
) : LanKeySource {

    override fun pairedPeer(): StoredPeer?               // peers().firstOrNull() -> stored()
    override fun lookup(deviceId: String): StoredPeer?
    override fun store(peer: PeerHandshake, selfRole: PairRole, keys: LanSessionKeys): Outcome<Unit>

    /** Interprets [PeerKeyBlob] and refuses anything that is not a valid 96-byte schedule. */
    private fun stored(info: PeerInfo): StoredPeer?
    private fun wrap(keys: LanSessionKeys): String?      // null => Keystore unavailable => fail closed
}
```

Rules (each one is a pin in §5.4/§4.6):

1. `store` runs only after both SAS confirmations (`LanTransport` guarantees it) and writes
   `sas_verified_at = clock.nowMs()`.
2. `wrap` returns `null` unless `TokenCipher.isEncrypted(wrapped)`; `store` then returns
   `Outcome.Err(LanError.KEYSTORE_UNAVAILABLE)`. No plaintext fallback, ever.
3. `stored` returns `null` for a missing/blank `public_key`, a role that is not `A`/`B`, or a blob
   `PeerKeyBlob.decode` rejects — the transport then reports `peer_unknown`/`keystore_unavailable`
   and the UI says "pair again" instead of attempting a doomed handshake.
4. `pairedPeer()` answers **before** a handshake (RESUME hello needs the peer's key without knowing
   its device id); v1 has one peer, so "the paired peer" is unambiguous and `peers().firstOrNull()`
   is correct.
5. `deletePeer` deletes the row and therefore the wrapped keys with it; there is no second store to
   forget.

### 3.6 `Repositories` façade (the only path screens may use)

The vault needs the DAOs and the DAOs need the vault, so the pair is built once in `App.onCreate`
and handed to the repository through a `var`, exactly like the shipped `storage` provider (the
existing `SEC-07` precedent — no new construction order, no service locator inside `data/`):

```kotlin
// data/PairingStores.kt — one hand-off object, so there is no second construction order to get wrong.
data class PairingStores(val peers: PeerRepository, val ledger: SyncLedger)

// Repositories: wired by App after the Keystore vault exists, same pattern as `var storage`.
var pairing: PairingStores? = null

// v7 phase 3 façade: every one of these is the only screen-facing entry point.
fun peers(): List<PeerInfo> = pairing?.peers?.peers().orEmpty()
fun peer(deviceId: String): PeerInfo? = pairing?.peers?.peer(deviceId)
fun unlinkPeer(deviceId: String): Outcome<Int> =
    pairing?.peers?.deletePeer(deviceId)
        ?: Outcome.Err("pairing_unavailable", "Pairing is not installed")
fun syncWatermarks(deviceId: String): List<Pair<String, SyncCursor>> =
    pairing?.peers?.watermarks(deviceId).orEmpty()
fun markPeerSynced(deviceId: String, atMs: Long = clock.nowMs(), status: String = "ok") {
    pairing?.peers?.markSynced(deviceId, atMs, status)
}
```

`App.onCreate` therefore builds, in this order: `DbPeerRepository(db, clock)` → `PeerKeyVault`
(over that repository) → `DbSyncLedger(SyncEventDao(db))` → `repos.pairing = PairingStores(...)`
→ `RepositoriesPairingEnvironment` → `PairingEnvironmentRegistry.install(...)`. An unwired build
still renders (the façade returns empties and the registry falls back to
`UnavailablePairingEnvironment`), which is how the pairing screens behave before this change.

`SyncLedger` (pure interface in `pairing/`, implementation in `data/`):

```kotlin
interface SyncLedger {
    /** Appends one event; a repeat of the same [SyncEvent.id] is a no-op (idempotent retry). */
    fun append(event: SyncEvent, atMs: Long): Outcome<Boolean>
    /** Local events not yet pushed to any peer, oldest first. */
    fun pending(limit: Int = 200): List<SyncEvent>
    /** Events of one entity after a cursor, for paginated push/pull. */
    fun after(entity: String, cursor: SyncCursor, limit: Int = 200): List<SyncEvent>
    /** Marks a pushed/delivered batch without deleting the log (tombstones must survive). */
    fun markApplied(eventIds: Collection<String>, atMs: Long): Int
    /** Allocates the next Lamport tick: one tick per appended row, never shared (§0.4). */
    fun nextLamport(): Long
    fun pendingCount(): Int
}
```

`Repositories.exportData()` and `App.wipeAllData()` are the only other call sites (§5).

### 3.7 Threading

Same rule as the rest of the data layer: `Repositories`/`PeerRepository` methods are synchronous
and do no threading. Screens call them on `App.instance.io` and post back with `runOnUiThread`;
`LanTransport` calls `LanKeySource` from its reader/send threads (the vault is therefore
`@Synchronized`-safe through SQLite, which serialises writers anyway). Nothing in this layer touches
a `View`, and nothing here posts a notification.

---

## 4. Privacy-filtered delta serializer

### 4.1 Entity allowlist (23) — the only things that may cross the link

Entity names keep the shipped `PeersCopy.entityLabel` vocabulary where it exists, so the conflict
dialog needs no new copy.

| # | Entity | Source | Row id | Payload fields (exact set) | Predicate that must hold |
|---|---|---|---|---|---|
| 1 | `chat.message` | `messages` | message id | `threadId,senderId,kind,text,createdAt,readAt,state` | sender is this install or the peer |
| 2 | `chat.read` | `messages` | message id | `readAt` | `readAt != null` |
| 3 | `checkin` | `checkins` | `date/userId` | `date,userId,value,createdAt` | — |
| 4 | `location.point` | `locations` | point id | `lat,lon,accuracy,battery,activity,createdAt` | **`locations.shared = 1`** |
| 5 | `story.post` | `stories` | story id | `text,bgIndex,authorId,createdAt,expiresAt` | not expired; **no `photoUri`** |
| 6 | `story.reaction` | `stories` | story id | `reaction,authorId` | `reaction != null` |
| 7 | `pin.status` | `pinned_status` | `current` | `text,storyId,updatedAt` | — |
| 8 | `cycle.sharing` | `cycle_meta` | `current` | `sharingPaused,updatedAt` | always allowed (the peer must learn about a pause) |
| 9 | `cycle.care` | `cycle_meta` + `CycleMath.phase` | `current` | `phase,updatedAt` | **`!sharingPaused`** and `phase != UNKNOWN` |
| 10 | `lists.item` | `pairspace_beta` `lists` | `listId/itemId` | `listId,itemId,title,checked,createdAt` | — (tombstone on removal) |
| 11 | `beta.money` | `pairspace_beta` `money` | module key | module fields minus `private*`/`secret*` | per-module field allowlist |
| 12 | `beta.chores` | `pairspace_beta` `chores` | module key | idem | idem |
| 13 | `beta.decks` | `pairspace_beta` `decks` | module key | idem | idem |
| 14 | `beta.lovelang` | `pairspace_beta` `lovelang` | module key | idem | idem |
| 15 | `beta.games` | `pairspace_beta` `games` | module key | idem | idem |
| 16 | `recipe` | `recipes` (v6) | recipe id | `title,note,servings,ingredients,steps,authorId,createdAt` | — |
| 17 | `meal.plan` | `meal_plans` (v6) | `weekStart/dayIndex/meal` | `weekStart,dayIndex,meal,recipeId,label` | — |
| 18 | `gift` | `gifts` (v6) | gift id | `title,note,url,priceLabel,occasion,forDate,state,visibility,updatedAt` | **`GiftVault.isSyncable` → `visibility == SHARED`** |
| 19 | `album.meta` | `albums` (v6) | album id | `title,coverItemId,authorId,updatedAt` | **no item paths** |
| 20 | `album.item.meta` | `album_items` (v6) | item id | `albumId,caption,takenAt,takenDay,width,height` | **no `file_path`** |
| 21 | `capsule.meta` | `capsules` (v6) | capsule id | `title,unlockDate,openedAt` | **`CapsuleLock.state == OPENED`** (also a tombstone when sealed → opened) |
| 22 | `song` | `songs` (v6) | local date | `date,title,artist,note` | **no `mediaRef`** (a device-local ref) |
| 23 | `postcard.meta` | `postcards` (v6) | postcard id | `kind,durationMs,waveform,caption,createdAt` | **no `mediaPath`/`thumbPath`** |

### 4.2 Denylist (14, normative — a batch containing one is rejected wholesale)

| Forbidden entity | What it would leak |
|---|---|
| `gift.private` | the PRIVATE gift vault: titles, notes, prices, links |
| `cycle.flow` | flow intensity per day |
| `cycle.symptoms` | symptom log |
| `cycle.notes` | free-text cycle notes |
| `cycle.dates` | `last_start`, `period_end`, cycle/period length — raw dating |
| `capsule.letter` | a sealed letter before its unlock date |
| `capsule.media` | capsule media (and its path) |
| `media.blob` | photo/voice/video bytes of any kind |
| `app.prefs` | theme, reminders, map/tile configuration, backend URL |
| `app.lock` | app-lock state, grace window, unlock timestamps |
| `app.token` | the operator bearer token or any credential |
| `peer.keys` | the wrapped root schedule, replay state, key generation |
| `user.credentials` | email + password hash, session ids |
| `diagnostics` | the app-private diagnostics log |

**Reserved (8): known names, no producer/applier this change.** `watch.event`, `pet.state`,
`journey.step`, `journey.answer`, `watch.party`, `focus.session`, `love.tank`, `deck.answer`.
A reserved entity in a batch is **skipped and counted** ("N items from a newer version were
ignored"); it is never applied, never echoed, and never exported. Adding one to the allowlist is a
deliberate change with its own payload schema, predicate and test.

### 4.3 Exact predicate functions to implement and verify

`pairing/SyncPrivacy.kt` — pure Kotlin, no `android.*`, no `org.json` (payload objects are a small
`Map<String, String>` written by `DeltaSerializer`, so the codec stays hand-written and JVM-tested,
the same reason `SyncWire` is hand-written):

```kotlin
enum class EntityVerdict { ALLOWED, FORBIDDEN, RESERVED, UNKNOWN }
enum class DropReason { PRIVATE_VISIBILITY, SEALED_CAPSULE, CYCLE_PAUSED, NOT_SHARED, EXPIRED, PATH_FIELD, OVERSIZE, BAD_ID }

object SyncPrivacy {
    val ALLOWED_ENTITIES: Set<String>   // 23, exact, §4.1
    val FORBIDDEN_ENTITIES: Set<String> // 14, exact, §4.2
    val RESERVED_ENTITIES: Set<String>  // 8, exact, §4.2
    val ALLOWED_FIELDS: Map<String, Set<String>>   // entity -> the field set of §4.1
    val FORBIDDEN_FIELDS: Set<String>  // flow, symptoms, notes_of_cycle?, letter, mediaPath, thumbPath, filePath, privateNote, secret, token, keys_wrapped, a2b, b2a, confirm, window_state

    const val MAX_PAYLOAD_BYTES = 32 * 1024
    const val MAX_EVENT_ID_CHARS = 128
    const val MAX_EVENTS_PER_BATCH = 500

    fun classify(entity: String): EntityVerdict

    /** The gate a received batch passes before anything is touched. */
    fun checkBatch(events: List<SyncEvent>): Outcome<BatchDecision>   // Rejected | Accepted(applied, skipped)

    /** The gate one outgoing event passes; Err(code) means "do not append". */
    fun check(event: SyncEvent): Outcome<Unit>

    /** Field-level: every name must be allowlisted for [entity], and no value may be a local path. */
    fun fieldsAllowed(entity: String, fields: Set<String>): Boolean

    /** A value that addresses local storage (`/`, `file:`, `content:`) never crosses. */
    fun isLocalPath(value: String): Boolean

    fun canSyncLocation(shared: Boolean): Boolean = shared

    /** The only gift gate; delegates so there is exactly one definition of "shared". */
    fun canSyncGift(gift: Gift): Boolean = GiftVault.isSyncable(gift)

    fun canSyncCycleCare(sharingPaused: Boolean, phase: CyclePhase): Boolean =
        !sharingPaused && phase != CyclePhase.UNKNOWN

    /** A capsule's metadata crosses only once the letter is openable on both sides. */
    fun canSyncCapsuleMeta(state: CapsuleState): Boolean = state == CapsuleState.OPENED

    /** Always false: the letter itself has no sync path in v1. */
    fun canSyncCapsuleLetter(): Boolean = false

    /** Always false: media bytes and media paths have no sync path in v1. */
    fun canSyncMedia(): Boolean = false

    /** Redaction used by the export and by the push path: null = drop the event. */
    fun redact(event: SyncEvent): SyncEvent?
}
```

Implementation notes that decide correctness:

1. `check` order is: id length → entity verdict (FORBIDDEN ⇒ `Outcome.Err("forbidden_entity")`;
   RESERVED ⇒ `Ok(skip)`; UNKNOWN ⇒ `Ok(skip)` and counted) → payload size → field allowlist →
   path predicate → per-entity predicate (§4.1). The **field allowlist is the primary defence**;
   the per-entity predicates are the second. Both must be present so a mis-registered entity cannot
   smuggle a `letter` field.
2. `FORBIDDEN_FIELDS` is checked on **every** allowed entity too, so `capsule.meta` can never carry
   a `letter` even if someone widens its allowlist by mistake, and `song` can never re-gain a
   path.
3. `redact` is used by the export **and** by `DeltaSerializer` for the "visibility changed" case:
   a gift flipped from SHARED to PRIVATE emits a `delete` tombstone for that gift id, never the
   private content.
4. `beta.*` modules need one field allowlist each. If a module's store shape is not yet enumerable,
   it goes back to RESERVED rather than an "allow everything" entry — an allow-everything entry is
   the one thing this file must never contain (the test forbids `""`/`"*"` in `ALLOWED_FIELDS`).

### 4.4 Delta emission rules

`pairing/DeltaSerializer.kt` (pure; takes domain models, returns `SyncEvent`):

```kotlin
object DeltaSerializer {
    fun forMessage(m: Message, localDeviceId: String, lamport: Long): SyncEvent
    fun forReadReceipt(m: Message, ...): SyncEvent
    fun forCheckIn(c: CheckIn, ...): SyncEvent
    fun forLocation(p: LocationPoint, ...): SyncEvent?          // null when !shared
    fun forStory(s: Story, nowMs: Long, ...): SyncEvent?         // null expired / photo dropped
    fun forReaction(s: Story, ...): SyncEvent?
    fun forPinned(p: PinnedStatus?, ...): SyncEvent
    fun forCycle(meta: CycleMeta, phase: CyclePhase, ...): List<SyncEvent>  // sharing + care
    fun forListItem(item: SharedItem, ...): SyncEvent
    fun forGift(g: Gift, ...): SyncEvent?                        // null unless SHARED; tombstone on flip
    fun forCapsule(c: Capsule, today: LocalDate, nowMs: Long, zone: ZoneId, ...): SyncEvent?
    fun forSong(s: Song, ...): SyncEvent
    fun forPostcard(p: Postcard, ...): SyncEvent
    fun forAlbumItem(i: AlbumItem, ...): SyncEvent
    fun forBeta(module: String, key: String, json: Map<String, String>, ...): SyncEvent
    fun tombstone(entity: String, id: String, lamport: Long, deviceId: String): SyncEvent
}
```

Every producer calls `SyncPrivacy.check(event)` and returns `null`/drops on failure; the
**recorder** is the only caller and it lives behind `Repositories`, so a screen cannot forget it
(the `A_SCHEMA_DOMAIN.md` §5.2 rule, unchanged). Producers are wired in C's wave for the entities
whose tables already exist; the eight v6-only ones (`gift`, `album.meta`, `album.item.meta`,
`capsule.meta`, `song`, `postcard.meta`, `recipe`, `meal.plan`) join in the same wave because their
tables shipped with v6.

Three logging rules apply to everything this section adds, and they are static-test pins (§4.6):
no payload text in a log (event id, entity or error code only); no key material in a log (§2.6); and
an entity that fails `check` is counted, never echoed back into a message the user could screenshot.

### 4.5 Export redaction (peer material)

`Repositories.exportData()` carries **no** key material and **no** replay state. Two rules:

1. The `peers` block is built from `PeerInfo` only (it has no key field by construction), with the
   exact field list §5.1.
2. The `syncWatermarks` block is built from the `SyncCursor` projection (`lamport`, `lastEventId`,
   `updatedAt`); it has no `window_state`, no `highest_seq` and no key generation, and it is the
   only place a cursor is exported at all.

The general export is unchanged: `unencrypted: true`, `format = "pairspace.export.v1"`, every block
`runCatching`-guarded, and the export never re-reads a table it does not need (so `sync_events` and
`peer_replay` are not read at all — a stronger guarantee than writing them and redacting).

### 4.6 Tests that must prove exclusion

New JVM classes (owned by D except the contract pins, §7):

| Class | Pins |
|---|---|
**`SyncPrivacyTest`** | every one of the 23 allowed entities passes `check` with its §4.1 field set; every one of the 14 forbidden entities is `Outcome.Err("forbidden_entity")`; a mixed batch containing one forbidden entity is **rejected wholesale** (nothing applied); each reserved entity is skipped and counted; `ALLOWED_FIELDS` has no `""`/`"*"` entry and no forbidden field name; a `capsule.meta` payload carrying `letter` is rejected even though the entity is allowed; a `song` payload carrying `mediaRef` is rejected; a `cycle.care` payload carrying `flow`/`symptoms`/`notes`/`lastStart` is rejected; `canSyncCycleCare(paused=true, …)` is false and `(paused=false, UNKNOWN)` is false; `canSyncCapsuleMeta(SEALED/DUE)` is false and `OPENED` true; `canSyncGift(privateGift)` false and `canSyncGift(sharedGift)` true (delegated to `GiftVault.isSyncable`); `canSyncLocation(shared=false)` false; `isLocalPath` true for `/data/…`, `content://…`, `file://…`, false for `https://…` and plain prose; payload of 32 KiB + 1 byte is `too_large`; event id of 129 chars is `bad_id`; `redact` turns a now-PRIVATE gift into a tombstone and never returns its note.
**`SyncScheduleTest`** | debounce at exactly 30 000 ms (attempt), 29 999 (no attempt); backoff 1/2/4/8/15 min and the 15 min cap; a clock rollback yields a non-negative delay and no immediate retry storm; manual runs bypass the debounce but not single-flight; `auth`/`key_changed`/`conflict` are not retried automatically while `offline`/`io_error` are.
**`ReplayWindowTest`** (extended) | `snapshot()`/`restore()` round-trip over 64 frames; `restore(-1, bits)` equals `reset()`; a restored window rejects exactly what the live one rejected; `restore` never accepts a negative `highest` with a non-zero bitmap.
**`PeerKeyBlobTest`** | `encode(LanSessionKeys)` → 96 bytes across three base64 fields; `decode` rejects a 95-byte, a reordered and a wrong-`v` blob; the session tag changes when either nonce or `key_generation` changes and is stable otherwise.
**`SyncPersistenceContractTest`** (static, §5.4) | the schema/registry/export/wipe/alias/log pins, plus the **200-append Lamport invariant** of §0.4 (200 appends ⇒ 200 distinct lamports, monotone across a simulated restart).
**`SyncLedgerTest`** (fake DAO, no SQLite) | `append` is idempotent on a repeated `event_id`; `pending` orders by `(lamport, event_id)`; `markApplied` never deletes a tombstone; `nextLamport` never repeats and survives a reload of the persisted counter.
**`ExportDeleteContractTest` additions** | `peers` block field names exactly §5.1; the block contains none of `keys_wrapped｜a2b｜b2a｜confirm｜window_state｜highest_seq`; `sync_events`/`peer_replay` are not export keys; the wipe order markers of §5.3.

Additionally, the **negative-grep** tests in `SyncPersistenceContractTest` are what stop a future
edit from reintroducing a leak: the sources of `pairing/`, `data/` and `core/` must not contain a
log call naming key material, `Repositories.kt` must not read `keys_wrapped`/`window_state`,
`pairing/` must not import `android.`, and `SyncPrivacy` must not contain an allow-everything field
entry.

### 4.7 Residual risks stated honestly

1. **Cycle phase is a timing signal.** `cycle.care` carries a phase, and a phase plus a date plus a
   cycle length implies a start date. The user controls it: the toggle is "share cycle care", and
   pausing pushes a tombstone so the partner's app stops showing a phase. This note says so in the
   UI copy and in `docs/LAN_PAIRING.md`; it does **not** claim phase sharing is anonymous.
2. **Beta modules are a wide surface.** Five modules cross as opaque per-module payloads; each one
   gets a field allowlist in `ALLOWED_FIELDS` and the `private*`/`secret*` name rule. If a module's
   shape is not enumerable, it stays RESERVED.
3. **Capsule metadata is post-unlock only.** A capsule's title and unlock date cross once it is
   `OPENED`; the letter never crosses at all in v1. Two devices enforcing the same date lock is
   the precondition for anything more, and that is a separate change.
4. **Media never crosses.** Paths and bytes are both excluded, so both phones show a
   "Photo not on this device" placeholder rather than a broken image.

---

## 5. Export / Delete-All wiring

### 5.1 New export keys (33 → 35)

```json
"peers": [{
  "deviceId": "b9d3…", "label": "Sam's phone", "publicKey": "<base64 X.509 SPKI>",
  "selfRole": "A", "keyGeneration": 1, "sasVerifiedAt": 1729999999000,
  "lastSyncAt": 1730000000000, "lastSyncStatus": "ok", "createdAt": 1729999999000
}],
"syncWatermarks": [{
  "peerId": "b9d3…", "entity": "chat.message", "lamport": 42,
  "lastEventId": "01J…", "updatedAt": 1730000000000
}]
```

Exact field lists (a test pins both, in order and by name):

* `peers[]` = `deviceId, label, publicKey, selfRole, keyGeneration, sasVerifiedAt, lastSyncAt,
  lastSyncStatus, createdAt`. `sasVerifiedAt`/`lastSyncAt` are `JSONObject.NULL` when absent (never
  `0`). `label` is the decrypted user text; `publicKey` is the verified base64 SPKI.
* `syncWatermarks[]` = `peerId, entity, lamport, lastEventId, updatedAt`; `lastEventId` is
  `JSONObject.NULL` for a first cursor.
* **Never** in the export: `keys_wrapped`, `a2b`/`b2a`/`confirm`, `window_state`, `highest_seq`,
  this install's `sync_device_id`, the lamport counter, any `syncToken`. `peer_replay` and
  `sync_events` are not read at all.
* Both blocks are `runCatching`-guarded and empty (`[]`) rather than absent when the tables are
  empty, matching the v6 blocks' precedent.

### 5.2 Why `sync_events` and `peer_replay` are documented exclusions

The lifecycle rule is "every table is wiped, and every table holding user data is exported". The
shipped test carries **one** documented exclusion (`outbox`, a dead internal queue). v7 adds two
more, and each needs its reason in the test, not in a comment nobody reads:

| Table | Why not exported | Why that is safe |
|---|---|---|
| `sync_events` | It is the internal delivery queue; its payloads are the **same content** already exported through `messages`, `checkins`, `locations`, `gifts`, … and the row also carries the peer's device id on every event. Exporting it would duplicate user content and add transport identifiers to a file the user may share. | The user's export is complete without it: every allowlisted entity has a home block (§4.1 ↔ §5.1). A pending event that was never pushed is the only thing not represented, and it is a duplicate of a row that is exported. |
| `peer_replay` | Transport credential state (a sequence floor + bitmap), not user data. | Deleting it loses nothing the user can see; a re-pair resets it, and it is wiped with the peer. |

`outbox` stays the third exclusion, unchanged. The pin becomes "exactly three documented
exclusions, each named with its reason", so a fourth cannot appear silently.

### 5.3 Delete-All — the exact wipe order

`App.wipeAllData()` keeps every existing step and its position; v7 inserts two:

```kotlin
fun wipeAllData() {
    // v7: a live socket must not outlive the keys and rows it decrypts. Idempotent; the fallback
    // environment returns immediately.
    runCatching { PairingEnvironmentRegistry.get().closeAll() }
        .onFailure { Logx.w("Wipe: could not close the pairing links", it) }

    runCatching { (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).cancelAll() }
    runCatching { repos.deleteAllLocalData() }               // TABLES -> 38 tables including peers
        .onFailure { Logx.w("Wipe: could not clear database rows/preferences", it) }
    runCatching { beta.clearAll() }                          // …existing guarded steps unchanged…
    runCatching { /* filesDir/store, diagnostics, tiles, cacheDir, albums, capsules, postcards */ }
    runCatching { db.deleteDatabaseFiles() }

    TokenCipher.deleteKeys()                                 // now token + field + peer aliases

    // v7: belt and braces for the pairing preferences (settings.clearAll() above already covers
    // them; explicit here so the wipe order is readable and testable).
    runCatching { settings.clearSyncPairing() }
        .onFailure { Logx.w("Wipe: could not clear the pairing preferences", it) }

    runCatching { CheckInReminders.cancel(this) }             // …existing steps unchanged…
    runCatching { CycleReminders.cancel(this) }
    runCatching { AppLock.reset() }
    runCatching { refreshProviders() }
    runCatching { WidgetRefresh.requestAll(this) }            // still last
}
```

The order the brief requires is therefore explicit and testable:

```text
closeAll (sockets) → rows (TABLES, incl. peers/watermarks/replay/ledger) → db file
                  → TokenCipher.deleteKeys (peer alias) → clearSyncPairing (deviceId, lamport)
                  → alarms / app lock / providers → WidgetRefresh.requestAll
```

Two supporting changes:

* `PairingEnvironment` gains `fun closeAll() {}` (default no-op, so the fallback object and any
  test double keep compiling). `RepositoriesPairingEnvironment.closeAll()` closes the coordinator's
  in-flight link and drops the transport reference; it does not touch rows (the wipe does that).
* `SettingsStore` gains the five Phase-3 preference fields and `clearSyncPairing()`:

```kotlin
var syncDeviceId: String                 // lazy UUID v4, per install, never the user id
var syncLamport: Long                    // persisted Lamport counter
var syncReconnectPending: Boolean        // set on boot, consumed on the next foreground
var syncLastAttemptAtMs: Long             // debounce anchor
var syncFailures: Int                    // backoff input
fun clearSyncPairing() = prefs.edit()
    .remove(KEY_SYNC_DEVICE_ID).remove(KEY_SYNC_LAMPORT).remove(KEY_SYNC_RECONNECT_PENDING)
    .remove(KEY_SYNC_LAST_ATTEMPT).remove(KEY_SYNC_FAILURES).apply()
```

All five live in the single `pairspace_settings` file, so `SettingsStore.clearAll()` already covers
them and the `preferences live in one file that clearAll empties` pin stays true.

### 5.4 Contract pin deltas (exact, never a range)

| File | Pin today | Delta |
|---|---|---|
| `ExportDeleteContractTest` — `database version is six` | `6` | rename to `database version is seven`, assert `7`, message names v1–v7 |
| `ExportDeleteContractTest` — `table list is pinned exactly` | 34 | `38`; add four `tableExportKeys` rows (`"peers" to "peers"`, `"peer_watermarks" to "syncWatermarks"`, `"peer_replay" to "[excluded: transport state]"`, `"sync_events" to "[excluded: internal ledger]"`) |
| `ExportDeleteContractTest` — new `all four v7 tables are in the wipe list` | — | `v7Tables = ["peers","peer_watermarks","peer_replay","sync_events"]`, same shape as the `phase1Tables` test |
| `ExportDeleteContractTest` — `export top level keys are pinned exactly` | 33 | `35` (`peers`, `syncWatermarks`) |
| `ExportDeleteContractTest` — `every table maps to an export key` | — | passes via the two new exclusion markers (the helper already skips `[`-prefixed values) |
| `ExportDeleteContractTest` — new `peer export carries no key material` | — | the `peers`/`syncWatermarks` blocks contain the pinned field lists and none of `keys_wrapped｜a2b｜b2a｜confirm｜window_state｜highest_seq` |
| `ExportDeleteContractTest` — new `only three tables are internal-only` | — | `outbox`, `sync_events`, `peer_replay` are the exactly-three `[excluded: …]` markers |
| `ExportDeleteContractTest` — new `wipe order closes links then keys then widgets` | — | index order `closeAll() < deleteKeys() < clearSyncPairing() < WidgetRefresh.requestAll(this)` in `App.wipeAllData()` |
| `Phase1SchemaContractTest` — `database version is six` | `6` | `7`; **all of its v6 DDL pins stay** (18 tables / 13 indexes / 31 `IF NOT EXISTS` / no `createV7` inside the v6 slice — the placement rule of §1.1 is what keeps this true) |
| `Phase1SchemaContractTest` — `TABLES is exactly the pinned thirty four names` | 34 | `38`, `expectedTables` + the four v7 names, message updated |
| `ExportDeleteGapTest` — `tables list is pinned at thirty four…` | 34 | `38`, name and message updated; cycle assertions untouched |
| `ManifestContractTest` | 46 / 10 / 5 / 0 | **unchanged.** v7 adds no activity, receiver, service, provider or permission; a diff here means the design leaked a background component — fix the code, not the pin |
| new `SyncPersistenceContractTest` | — | pins §1.2–§1.5, §2.1–§2.3, §2.6, §4.3's exact set counts, §5.1/§5.3, and the negative greps (long-form list in §4.6) |
| `PROJECT_INDEX.md` §2/§4/§6/§9, `LAN_PAIRING.md` Phase 3, `CHANGELOG.md` | — | C9: 38 tables, 35 export keys, 3 aliases, measured test totals, "Phase 3 shipped / Phase 4 open" wording |

Non-negotiables for the implementers:

* Never weaken a pin to a `>=` range, and never delete an assertion to make a build pass.
* The suite totals in `PROJECT_INDEX.md` §4 and `AGENTS.md` §5 are **measured after** the gate runs
  with `src/build.ps1`; do not forecast a number and do not copy a total from another branch.

---

## 6. Boot, reconnect, foreground trigger and the app lock

### 6.1 Decision: no exact alarms, no new component

v7 adds **no** receiver, service, job or exact alarm. The product rule is foreground-only sync
(`LAN_PAIRING.md` "Sync runs only while the app is in the foreground"; `B` §5.4), and the manifest
pins (5 receivers, 0 services) make a background component a deliberate product change rather than a
side effect of persistence. "Re-arm on boot" therefore means: **re-arm the intent to reconnect**, not
re-arm a socket.

### 6.2 `BOOT_COMPLETED` re-arm

`features/system/PeerReconnect.kt` (Android, small, off-main like `BootReceiver` already is):

```kotlin
object PeerReconnect {
    /** Called from BootReceiver for BOOT_COMPLETED / MY_PACKAGE_REPLACED / TIME_SET / TIMEZONE_CHANGED. */
    fun sync(app: App)          // never dials, never arms an alarm
}
```

`sync(app)` does exactly four things, all guarded:

1. If `app.repos.peers()` is empty → clear the flags and return (no pairing, nothing to re-arm).
2. `settings.syncReconnectPending = true` and `settings.syncLastAttemptAtMs = 0` — a clock change or
   an app update invalidates the old debounce/backoff anchor, so the next foreground run is allowed
   immediately.
3. Reset `syncFailures` to 0 (a reboot is a new situation; the backoff ladder starts over).
4. Nothing else: no socket, no notification, no alarm. `BootReceiver` keeps its two reminder
   `sync` calls and `WidgetRefresh.requestAll` exactly as shipped, and gains one line:
   `runCatching { PeerReconnect.sync(app) }`.

Boot and clock-change actions need no manifest edit because `BootReceiver` already declares all
four. The pin is a **negative** one: `PeerReconnect.kt` and `BootReceiver.kt` must contain no
`setExact`, `setExactAndAllowWhileIdle`, `setAlarmClock`, `AlarmManager`, `JobScheduler` or
`startService` — asserted by `SyncPersistenceContractTest`, so a later "just one alarm" cannot slip
in without a design decision.

### 6.3 Foreground trigger, debounce and backoff

* `MainActivity.onStart` → `app.syncRuntime.onForeground()`; `onStop` → `onBackground()`.
  `PeersActivity` does the same (its screen is the sync surface).
* `SyncRuntime` (data/, owns `SyncCoordinatorImpl`): single-flight per peer; consumes
  `syncReconnectPending`; runs the engine; writes `lastSyncAt`/`lastSyncStatus` through
  `PeerRepository.markSynced`; hands conflicts to `SyncController`'s callback. It never touches a
  `View` and never posts a notification.
* `pairing/SyncSchedule.kt` (pure, JVM-tested) owns every timing decision:

| Parameter | Value | Rule |
|---|---|---|
| Automatic debounce | 30 s per peer | `now - lastAttemptAtMs >= 30_000` (manual runs bypass it) |
| First retry | 60 s | after a retryable failure |
| Backoff ladder | 60 s → 120 s → 240 s → 480 s → 900 s (cap) | `backoffMs(failures)`; failures reset by `ok` or a reboot |
| Max automatic attempts | 5 | then wait for a foreground event or a manual run |
| Non-retryable statuses | `auth`, `key_changed`, `conflict`, `error:keystore_unavailable` | the UI asks for a human action instead of retrying |
| Clock rollback | `lastAttemptAtMs > nowMs` ⇒ treat as `nowMs` | no negative delay, no retry storm; also covers `TIME_SET` |

Tests (`SyncScheduleTest`) pin every boundary (29 999 vs 30 000 ms, ladder values, rollback,
non-retryable classification, manual-vs-automatic).

### 6.4 Interaction with the app lock

| App state | Automatic sync | Boot reconnect flag | Manual "Sync now" |
|---|---|---|---|
| Unlocked, foreground | runs (debounced) | consumed on the first foreground run | enabled |
| Locked, foreground (gate on screen) | never starts; an in-flight link is closed | stays pending | disabled with copy "Unlock to sync" |
| Backgrounded | `onBackground()` cancels in-flight and sets the debounce anchor | — | — |
| App lock turned off | behaves as unlocked | consumed normally | enabled |
| Delete-all | `closeAll()` first, then rows/keys | flags cleared | n/a |

Rules that make this safe: the lock check is `AppLock`'s state (the one gate `BaseActivity` uses),
not a second flag; no sync call may prompt for biometrics; the SAS digits are never rendered in a
notification and never logged; and `FLAG_SECURE` stays owned by `BaseActivity` only.

---

## 7. Task breakdown for implementation agents C (data/UI) and D (engine)

Disjoint write scopes. D owns **`pairing/` and pure tests**; C owns **`data/`, `core/TokenCipher.kt`,
`App.kt`, `features/{pairing,system,main}/`, the contract tests and the docs**. `data/Db.kt` and
`data/Repositories.kt` are C-only, so the two agents never touch the same file.

### 7.1 D — engine (pure Kotlin, no `android.*`, no `org.json`)

| Id | Work | Files (write scope) | Depends | Done when |
|---|---|---|---|---|
| D1 | `SyncPrivacy`: verdicts, field allowlists, path predicate, per-entity predicates, `redact` | `pairing/SyncPrivacy.kt`, test `SyncPrivacyTest.kt` | — | §4.6 table's privacy cases green; the 23/14/8 sets are exact constants |
| D2 | `SyncSchedule`: debounce, backoff ladder, rollback sanitisation, retry classification | `pairing/SyncSchedule.kt`, `SyncScheduleTest.kt` | — | boundary tests green |
| D3 | `PeerRepository` contract types + `ReplayWindow.snapshot()/restore()` + `PairingEnvironment.closeAll()` default | `pairing/PeerRepository.kt`, `pairing/ReplayWindow.kt`, `pairing/PeerDirectory.kt`, `ReplayWindowTest.kt` | — | new `ReplayWindowTest` cases green; shipped assertions untouched |
| D4 | `PeerKeyBlob` (96-byte envelope + session tag) | `pairing/PeerKeyBlob.kt`, `PeerKeyBlobTest.kt` | — | round-trip + every rejection case green |
| D5 | `SyncLedger` interface + `DeltaSerializer` for the 23 entities | `pairing/SyncLedger.kt`, `pairing/DeltaSerializer.kt`, `DeltaSerializerTest.kt` | D1 | a serializer test proves a PRIVATE gift, a sealed capsule, a paused cycle, an unshared location and an expired story produce `null`/tombstone, never content |
| D6 | `SyncPrivacy`→`DeltaSerializer` integration pass: every entity's payload field set matches §4.1 exactly | same files | D1, D5 | a table-driven test compares `ALLOWED_FIELDS` against the serializer output for each entity |

Gate after D: `testDebugUnitTest` green with C's tree untouched (D writes no non-`pairing/` file).

### 7.2 C — data, wiring, contracts, docs

| Id | Work | Files (write scope) | Depends | Done when |
|---|---|---|---|---|
| C1 | `Db.kt`: `VERSION = 7`, `createV7Schema` **after `ensureColumn`**, `TABLES` +4, `PeerDao`/`PeerWatermarkDao`/`PeerReplayDao`/`SyncEventDao`, row models | `data/Db.kt` | D3 | `assembleDebug` compiles; app opens on a v6 file and on a fresh install |
| C2 | `TokenCipher`: `PEER_ALIAS`, `encryptPeer`/`decryptPeer`, three-alias `deleteKeys()` | `core/TokenCipher.kt` | — | alias census test placeholder green; `deleteKeys` deletes three entries |
| C3 | `PeerKeyVault` (`LanKeySource`) over `PeerRepository` + `PeerKeyBlob` | `data/PeerKeyVault.kt` | C1, C2, D4 | `store` fails closed when the wrapper is not `enc:v1:`; `lookup` rejects an unparseable blob |
| C4 | `DbPeerRepository` (implements `PeerRepository` + `PeerDirectory`), transactional `commitPage`/`save`/`deletePeer` | `data/DbPeerRepository.kt` | C1, C3, D3 | every §3.4 row mapped; `deletePeer` keeps local pending ledger rows and drops the peer's pending inbound rows |
| C5 | `DbSyncLedger` + `Repositories` façade (`peers`, `peer`, `unlinkPeer`, `syncWatermarks`, `markPeerSynced`, ledger accessors) + export blocks `peers`/`syncWatermarks` | `data/DbSyncLedger.kt`, `data/Repositories.kt` | C4, D5 | export has 35 keys and no key material; `INSERT OR IGNORE` idempotency proven by a unit test over a fake DAO |
| C6 | `SyncCoordinatorImpl` (`SyncController`) + `RepositoriesPairingEnvironment` + `App.onCreate` install + `wipeAllData` close/alias/pref steps + `SettingsStore` sync fields and `clearSyncPairing()` | `data/SyncCoordinatorImpl.kt`, `data/RepositoriesPairingEnvironment.kt`, `App.kt`, `data/SettingsStore.kt` | C5, D2, D4 | `PairingEnvironmentRegistry.isInstalled()` true at runtime; wipe order markers present |
| C7 | Boot + foreground + lock hooks: `PeerReconnect.sync(app)` from `BootReceiver`, `MainActivity`/`PeersActivity` foreground/background, lock gating | `features/system/PeerReconnect.kt`, `features/system/BootReceiver.kt`, `features/main/MainActivity.kt`, `features/pairing/PeersActivity.kt` | C6 | no exact alarm/JobScheduler/service appears; reconnect flag consumed exactly once |
| C8 | Contract pins: update `ExportDeleteContractTest`, `Phase1SchemaContractTest`, `ExportDeleteGapTest`; add `SyncPersistenceContractTest`, `PeerCipherContractTest` | `src/app/src/test/java/com/pairspace/app/{ExportDeleteContractTest,Phase1SchemaContractTest,ExportDeleteGapTest,SyncPersistenceContractTest,PeerCipherContractTest}.kt` | C1–C7 | full gate green: 38 tables / 35 keys / version 7 / 46 activities / 10 permissions / 5 receivers |
| C9 | Docs: `PROJECT_INDEX.md` §1/§2/§4/§6/§9, `LAN_PAIRING.md` Phase 3 → shipped / Phase 4 open, `CHANGELOG.md` | those files | C8 | numbers are the measured ones; "Phase 4 open" still listed |

### 7.3 Ordering and gates

```text
GATE 0 (blocking): the lead resolves §0.4 — E's four-table shape or F §1.2's two-table shape.
                   C1 and D3 are not claimed before that decision.
D1 ┐
D2 ├─ (parallel, pure)  ── gate A: unit tests green, no non-pairing/ file touched
D4 ┘
D3 ── gate B (D3 defines the types C compiles against)
D5, D6 ── gate C
C1 ─ C2 ─ C3 ─ C4 ─ gate D: assembleDebug + a manual v6→v7 upgrade on an existing file
C5 ─ gate E: export/wipe walk-through by hand (peer block, no key material)
C6 ─ C7 ─ gate F: boot, foreground, lock matrix exercised manually
C8 ─ gate G: `src/build.ps1` (clean assembleDebug testDebugUnitTest assembleRelease lintDebug)
C9 ─ gate H: docs reviewed against the measured suite totals
```

Hard ordering reasons (not style): C3 needs D4's envelope format; C4 needs D3's interface; C5's
export block must exist before C8 can pin it; C6's install must exist before C7's hooks can be
exercised; C9 must run last so it records measured values. C1 must land after D3 but before C2's
consumers, and **C1 alone** touches `Db.kt` — a parallel edit of that file by two agents is the one
conflict this plan forbids outright.

---

## 8. Risks and open questions

1. **Four tables, not two — and `F` currently assumes the other shape.** `B` §3.1 is superseded
   here (§0.2) but `F_SYNC_RUNTIME.md` §1.2 was written against it (§0.4). The risk is that C1/D3
   start before the lead's decision and the whole schema/interface pair has to be written twice. The
   mitigation is GATE 0 in §7.3, the adapter in §0.4, and `LAN_PAIRING.md` gaining a pointer to this
   note in C9.
2. **`createV7Schema` placement.** Inserted before `ensureColumn`, it silently breaks
   `Phase1SchemaContractTest`'s v6 slice. Placement is part of C1's definition of done.
3. **TEXT vs BLOB for `keys_wrapped`.** Chosen TEXT for the prefix tripwire and one cipher path. If
   a later migration wants a BLOB, that is a new version with a guarded column, not an edit here.
4. **Replay persistence is defence in depth.** The acceptance rule is the session tag; a tag
   mismatch resets the row and is not an error. Anyone reading §2.3 as "resume a session across
   reboots" should re-read §2.3(1).
5. **`deletePeer` and the ledger.** Local pending outbox rows survive an unpair (a re-pair may push
   them); the peer's pending inbound rows are dropped (they can be pulled again). Both predicates
   are pinned so the behaviour cannot drift silently.
6. **`sync_events` as an export exclusion.** Defensible only because every payload duplicates an
   exported row; if a future entity ever exists *only* in the ledger, it must gain an export block
   in the same change.
7. **Beta module breadth.** Five modules crossing at once is the largest privacy surface in this
   change. The field allowlists and the `private*`/`secret*` rule are the guard; a module without an
   enumerable shape stays RESERVED (§4.1 note 4).
8. **Cycle phase leak.** Stated, user-controlled, and never described as anonymous (§4.7).
9. **Suite totals.** `PROJECT_INDEX.md` §4 states 723 tests / 54 classes while the test tree on this
   branch holds 55 test files, so that text is already at least one class stale. C9 must record the
   **measured** values from the green run and must not carry a forecast.
10. **X.509 public key export.** It is public by definition and is needed for a portable export; it
    is still a stable device identifier. The export is user-initiated and already warns
    `unencrypted: true`; the peers block is documented in the About/export copy in C9.

---

## 9. Acceptance checklist (for the reviewer of C's and D's diffs)

Schema and wiring

- [ ] `VERSION = 7`; `createV7Schema` declared after `ensureColumn`; called from `createSchema`,
      `onUpgrade` (`if (oldVersion < 7)`), `onDowngrade` — exactly three call sites.
- [ ] 4 `CREATE TABLE IF NOT EXISTS`, 5 `CREATE (UNIQUE )?INDEX IF NOT EXISTS`, 9 `IF NOT EXISTS`,
      zero `DROP`/`ALTER`/`RENAME`/`DELETE`/`ensureColumn` in the v7 block.
- [ ] `TABLES` = 38 names, no duplicates, the four appended at the end.
- [ ] A v6 database file upgrades in place and the app keeps its rows (manual check).

Encryption

- [ ] `TokenCipher` has `pairspace.peer.v1` + `encryptPeer`/`decryptPeer`; `deleteKeys` deletes
      three aliases and clears the cache.
- [ ] `keys_wrapped` and `window_state` are only ever written through `encryptPeer`; both are
      `FieldCipher`-free and `PeerInfo`-free.
- [ ] `PeerKeyVault.store` fails with `keystore_unavailable` instead of storing unencrypted keys.
- [ ] `peers.label` and `sync_events.payload` go through `FieldCipher`; no id/timestamp/enum is
      encrypted.

Privacy

- [ ] 23 allowed / 14 forbidden / 8 reserved are exact constants, and the negative greps of §4.6
      pass (no key material in a log, no allow-everything field entry, no `android.` import in
      `pairing/`).
- [ ] A mixed batch with one forbidden entity is rejected wholesale; a reserved entity is skipped
      and counted.
- [ ] PRIVATE gift, sealed capsule letter, paused cycle care, unshared location, expired story and
      every media path are proven excluded by tests, not by reading code.

Export / wipe

- [ ] `exportData()` has 35 keys; `peers` + `syncWatermarks` carry exactly the pinned fields and no
      key material; `sync_events`/`peer_replay` are not read.
- [ ] `wipeAllData()` order: `closeAll()` → rows (38) → db file → `deleteKeys()` →
      `clearSyncPairing()` → alarms/app lock/providers → `WidgetRefresh.requestAll` last.
- [ ] Exactly three documented exclusions in the export test, each with its reason.

Boot / foreground / lock

- [ ] `BootReceiver` calls `PeerReconnect.sync(app)`; no exact alarm, no JobScheduler, no service,
      no new receiver.
- [ ] Debounce/backoff boundaries pinned; clock rollback cannot produce a negative delay.
- [ ] No sync while the app is locked; in-flight link closed on background; manual button disabled
      with copy while locked.

Gate

- [ ] `src/build.ps1` green: `clean assembleDebug testDebugUnitTest assembleRelease lintDebug`.
- [ ] `PROJECT_INDEX.md` §2 (registry row), §4 (measured totals), §6 (Phase 3 shipped, Phase 4
      open) and §9 updated in the same change; `CHANGELOG.md` has a user-visible entry.

---

### Appendix A — pinned strings the new contract test must read (copy-ready)

```text
VERSION regex:        const val VERSION = (\d+)                                    -> 7
v7 wiring:            createV7Schema\(db\)                                         -> exactly 3
v7 tables:            CREATE TABLE IF NOT EXISTS (peers|peer_watermarks|peer_replay|sync_events)\(
v7 indexes:           CREATE (UNIQUE )?INDEX IF NOT EXISTS                        -> 5
idempotence:          IF NOT EXISTS                                               -> 9
forbidden in v7:      DROP |ALTER |RENAME |DELETE |ensureColumn                   -> 0
tables:               val TABLES = listOf\(([\s\S]*?)\)                            -> 38 names
peer columns:         device_id|label|public_key|self_role|key_generation|keys_wrapped|
                      last_sync_at|last_sync_status|created_at|sas_verified_at     -> 10, exact set
watermark pk:         PRIMARY KEY\(peer_id, entity\)
replay pk:            PRIMARY KEY\(peer_id, direction\)
ledger idempotency:   event_id TEXT NOT NULL UNIQUE
peer alias:           private const val PEER_ALIAS = "pairspace.peer.v1"
three aliases:        listOf\(TOKEN_ALIAS, FIELD_ALIAS, PEER_ALIAS\)
vault fails closed:   TokenCipher\.isEncrypted\(
exportredaction:      keys_wrapped|a2b|b2a|confirm|window_state|highest_seq        -> 0 in exportData()
internal only:        sync_events, peer_replay                                    -> not export keys
```
