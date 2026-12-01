# G — v1.1 power upgrades: `.pairspace` encrypted backup, NSD discovery, pure-Kotlin QR, zero-knowledge relay

Status: **implemented in 1.1.0** on `feat/v1-1-power-upgrades`. Every byte offset,
signature and limit below is the shipped contract and is pinned by a JVM test; the decisions taken
where the note left a choice are recorded in §8. `PROJECT_INDEX.md` §1/§2/§3/§6 describe the shipped
surfaces, and the remaining open item (remote content sync over the relay) stays open.

Companion reading: [`PROJECT_INDEX.md`](../../PROJECT_INDEX.md) (feature map, invariants, pins),
[`AGENTS.md`](../../AGENTS.md) (privacy contract, quality gates), [`docs/LAN_PAIRING.md`](../LAN_PAIRING.md)
(pairing protocol v1), [`A_SCHEMA_DOMAIN.md`](A_SCHEMA_DOMAIN.md) (schema + `FieldCipher` columns),
[`B_SYNC_PAIRING.md`](B_SYNC_PAIRING.md) (sync envelope, remote provider, peers/sync v7),
[`E_V7_PERSISTENCE.md`](E_V7_PERSISTENCE.md) (v7 `peers`/`sync_events`),
[`F_SYNC_RUNTIME.md`](F_SYNC_RUNTIME.md) (**the shipped-contract candidate for `SyncWire`, the
`HttpSyncProvider` and the `/v1/sync/*` paths — this note's relay re-uses them unchanged and adds one
zero-knowledge transport beside them, §4.2/§4.9**), [`C_UI_NAV.md`](C_UI_NAV.md) (screen
conventions, manifest/nav pins).

Ground truth this design is built on (verified in the tree on `feat/v1-1-power-upgrades`):

| Fact | Value |
|---|---|
| Manifest | 46 activities (1 exported launcher), 10 permissions, 5 receivers, **0 services, 0 providers** |
| Database | `AppDb.VERSION = 6`, 34 tables in `AppDb.TABLES`, `SQLiteOpenHelper`, `PRAGMA secure_delete` + `VACUUM` on wipe |
| Export | `Repositories.exportData()` — 33 top-level keys, `format = pairspace.export.v1`, `unencrypted = true` |
| Encryption at rest | `TokenCipher` aliases `pairspace.token.v1`, `pairspace.field.v1`; prefix `enc:v1:`; `FieldCipher` wraps the field alias; 45 `FieldCipher.encrypt(...)` call sites in `data/Db.kt` |
| Preferences | one file `pairspace_settings` (`SettingsStore.clearAll()`), one beta file `pairspace_beta` (`BetaStore.clearAll()`) |
| Media | `filesDir/store/photos/*.jpg`, `filesDir/albums`, `filesDir/capsules`, `filesDir/postcards`; tile caches under `filesDir/tiles` + `cacheDir/tiles` |
| Pairing | `PairingCrypto` (P-256 ECDH/HKDF/AES-GCM, `FINGERPRINT_BYTES = 4`), `PairingCode` (8 chars, `DEFAULT_PORT = 47832`), `FrameCodec` (u32 prefix, 64 KiB), `LanTransport` (TCP host/join), `PeerDirectory`/`PairingEnvironment` seam |
| Suite | 723 tests in 54 classes, 0 failures |
| Version | `versionCode 2`, `versionName 1.0.1-beta` |

Hard rules that every section below inherits (they are not restated per feature):

1. Kotlin + framework Views only. No AndroidX, no Compose, no Room, no OkHttp/Retrofit, no QR/NSD/
   crypto library. No new Gradle dependency, offline build only (`src/local-m2`).
2. `domain/` stays **pure**: no `android.*` import, no `org.json` (the JVM test runtime stubs it),
   no `System.currentTimeMillis()` inside rules (callers pass instants). Every file starts with
   `// SPDX-License-Identifier: Apache-2.0`.
3. **No new permission, no exported component, no `FileProvider`, no `Service`.** Security invariants
   of `res/xml/network_security_config.xml` stay exactly as shipped (HTTPS everywhere; cleartext only
   for `10.0.2.2`, `localhost`, `127.0.0.1`).
4. Every new table, media directory, preferences key and Keystore alias is registered in the same
   change in `AppDb.TABLES`, `Repositories.exportData()` and `App.wipeAllData()`. This wave adds
   **no table, no media directory, one scratch directory tree, no preferences file, no alias** —
   §5 lists exactly what is added and which static pin must move.
5. Private screens extend `BaseActivity`, install `ScreenCaptureGuard.install(this)` in `onResume`,
   use `Ui`/`Palette`/`Colorful` tokens only, keep 48 dp targets, save/restore state, and never render
   epoch 0 as a date.
6. JVM tests never import `android.*` (`NoTrackingSdkTest` enforces it). A test that needs an
   Android API is a static source-contract test instead.

---

## 0. What this wave adds (scope in one table)

| Deliverable | Pure code (`domain/` or `pairing/`) | Android layer | New pins |
|---|---|---|---|
| 1. `.pairspace` encrypted backup + restore | `domain/backup/*` (format, KDF, chunk framing, manifest, policy, field envelopes, plan) | `features/backup/*`, `data/BackupSnapshot.kt`, `features/system/RestoreGuard.kt`, `App.kt`, manifest, Settings row | +1 activity, +2 wipe lines, new suite classes |
| 2. NSD discovery | `pairing/DiscoveryRecord.kt` (TXT/record parse, resolve queue, state machine) | `features/pairing/NsdDiscovery.kt`, `PairingActivity.kt` | 0 permissions, 0 components |
| 3. Pure-Kotlin QR encoder | `domain/qr/*` (capacity, GF(256), RS, mask, matrix) | `features/pairing/QrView.kt` | 0 |
| 4. `relay/` zero-knowledge server | `pairing/RelayFrames.kt` (box codec) | `providers/RelayProvider.kt`, `HttpJson.requestText` | 0 (server lives outside the Android module) |
| 5. Export/Delete-All registration | — | `App.kt` wipe lines, contract tests | exact pins in §5.4 |
| 6. Task breakdown | — | — | §6 |

Deliberately **not** in this wave: real two-device content sync (B Phase 4), the `peers` table
(v7), app-lock biometric change, cloud accounts, any background service.

---

## 1. `.pairspace` encrypted backup

One file the user owns, protected by a passphrase only they know, restorable on a fresh install of
the same app on any device. The file is streamed, never buffered whole, and never contains a value
the app can no longer read on the device that wrote it.

### 1.1 File layout (byte-exact)

```text
+------------------------------------------------------+
| header (103 bytes, §1.2)                             |  plaintext, authenticated by headerTag
+------------------------------------------------------+
| chunk 0 .. m-1        : manifest JSON bytes (§1.4)   |  AES-256-GCM, m = ceil(manifestLength/chunkSize)
| chunk m .. N-1        : payload entry stream (§1.5)  |
| chunk N (index FFFF)  : FINAL, empty plaintext       |  tag authenticates chunk count + payload length
+------------------------------------------------------+
```

`manifestLength`, `totalPayloadLength` and `totalChunks` are **header fields**, so every chunk —
including the manifest chunks — authenticates the same three values. That is what makes the reader
able to verify chunk 0 before it has parsed the manifest (the alternative, deriving the totals from
the manifest, would leave the first chunk unauthenticated). There are no trailing bytes after the
FINAL chunk; a reader that finds any rejects the file (`trailing_data`). The payload is one logical
byte stream split into chunks of at most `chunkSize`, so an entry may span chunks and a chunk may hold
several entries.

### 1.2 Header

All integers big-endian. `HEADER_BYTES = 103`.

| Off | Size | Field | Value / rule |
|---|---|---|---|
| 0 | 5 | `magic` | ASCII `PSBK1` |
| 5 | 1 | `formatVersion` | `1`; anything else → `unsupported_version` |
| 6 | 1 | `kdfId` | `1` = PBKDF2-HMAC-SHA256; unknown → `unsupported_kdf` |
| 7 | 4 | `kdfIterations` | `100_000 .. 2_000_000`; writer uses `600_000` (§1.7) |
| 11 | 1 | `saltLength` | `32` |
| 12 | 32 | `salt` | `SecureRandom` per archive |
| 44 | 1 | `noncePrefixLength` | `8` |
| 45 | 8 | `noncePrefix` | `SecureRandom` per archive |
| 53 | 1 | `cipherId` | `1` = AES-256-GCM, 128-bit tag |
| 54 | 1 | `framingId` | `1` = per-chunk nonce, u32 index, FFFF = FINAL |
| 55 | 4 | `chunkSize` | `1_048_576`; reader accepts `64 KiB .. 4 MiB` |
| 59 | 2 | `flags` | bit 0 = manifest v1; every other bit must be 0 |
| 61 | 4 | `manifestLength` | bytes of manifest JSON; `1 .. 1_048_576` (`manifest_too_large`) |
| 65 | 8 | `totalPayloadLength` | bytes of the entry stream (manifest excluded); `0 .. 4 GiB` |
| 73 | 4 | `totalChunks` | `2 + ceil(manifestLength/chunkSize) + ceil(totalPayloadLength/chunkSize)`; `≤ 131_072` |
| 77 | 8 | `createdAtMs` | informational (authenticated, never trusted for policy) |
| 85 | 2 | `headerLength` | `103` (must equal the bytes actually read) |
| 87 | 16 | `headerTag` | `HMAC-SHA256(K_header, bytes[0..87))[0..16)` |

Cross-checks the reader performs on the header (all `bad_header`): `manifestLength ≥ 1`,
`totalChunks` equals the formula above, `totalChunks × chunkSize ≥ totalPayloadLength`, and
`headerLength == 103`. A header that disagrees with itself cannot make the reader allocate more than
the documented caps.

Key schedule (all pure `javax.crypto`; no `android.*`):

```text
K_pass   = PBKDF2-HMAC-SHA256(passphraseNfcUtf8, salt, kdfIterations, dkLen = 32)
K_header = HKDF-SHA256(K_pass, salt, info = "pairspace.backup.header.v1", len = 32)
K_file   = HKDF-SHA256(K_pass, salt, info = "pairspace.backup.file.v1",   len = 32)
K_field  = HKDF-SHA256(K_pass, salt, info = "pairspace.backup.field.v1",  len = 32)
```

Validation order in the reader — **header first, chunks second**:

1. length ≥ `103` (`truncated`);
2. magic / `formatVersion` / `kdfId` / `cipherId` / `framingId` / `flags` / `headerLength` /
   `saltLength` / `noncePrefixLength` / `chunkSize` bounds / the three shape cross-checks
   (`bad_header`);
3. derive `K_pass`, compare `headerTag` in constant time — mismatch is reported as
   `bad_passphrase_or_damaged` (one code, two indistinguishable causes; the UI says "wrong
   passphrase, or the file was damaged");
4. only then touch a chunk.

`headerTag` is also the passphrase check: 600k PBKDF2 iterations plus one HMAC costs ~0.5–1.2 s on a
mid-range phone once per open, and a wrong passphrase fails before any allocation of chunk buffers.

### 1.3 Chunk framing and the final tag

```text
offset 0  u32 BE chunkIndex        0..N-1 for data, 0xFFFF_FFFF for FINAL
offset 4  u8     chunkFlags        bit 0 = FINAL, others must be 0
offset 5  u32 BE plaintextLength   0 for FINAL, else 1..chunkSize
offset 9  u8[12] nonce             noncePrefix(8) || u32 BE chunkIndex
offset 21 u32 BE ciphertextLength  plaintextLength + 16
offset 25 ciphertext               AES-256-GCM(plaintext), tag appended by the JCE
```

`CHUNK_HEADER_BYTES = 25`. Nonce uniqueness is structural: `noncePrefix` is fresh per archive and
`chunkIndex` never repeats (data 0..N-1; FINAL is `0xFFFF_FFFF`, which is disjoint from every data
index because `N ≤ 131_072` for the 4 GiB cap). No random-nonce collision reasoning is involved.

Authenticated data — identical shape for every chunk, so a chunk cannot be moved between archives,
reordered, re-labelled as FINAL, or reused with a different manifest. All three totals come from the
(already authenticated) header:

```text
aad = headerBytes[0..103)
      || u32BE chunkIndex
      || u8    chunkFlags
      || u32BE plaintextLength
      || u32BE totalChunks          // header field
      || u64BE totalPayloadLength   // header field, entry stream only (manifest excluded)
```

**Final tag.** The FINAL chunk (`chunkIndex = 0xFFFF_FFFF`, `chunkFlags = 1`, empty plaintext) closes
the stream: its tag is the only thing that proves the archive is complete and untampered, because it
authenticates `totalChunks` and `totalPayloadLength` — values the writer computed after hashing every
entry in pass 1 (§1.6) and before writing byte 104. Consequences, all tested: truncating a stream,
appending a valid-looking chunk, dropping the middle, or splicing another archive's chunk fails on a
tag; a file that ends one byte early fails as `truncated` before any tag work; a chunk whose index
does not equal the expected one fails as `chunk_out_of_order` even if its own tag is valid.

Reader loop (single pass, constant memory, manifest buffered up to `MAX_MANIFEST_BYTES`):

```text
expected = 0
while true:
  read chunk header -> validate index == expected, flags, plaintextLength, nonce == prefix||index
  verify tag over the AAD above -> on failure: auth_failed (expected never advances)
  if expected < manifestChunks: append plaintext to the manifest buffer (cap: MAX_MANIFEST_BYTES)
  else if chunkFlags == FINAL: assert expected == totalChunks, manifest parsed,
                               deliveredPayload == totalPayloadLength, and EOF
  else: deliver plaintext to the entry parser
  expected += 1
```

The manifest may span several chunks when `chunkSize` is small (`manifestChunks =
ceil(manifestLength / chunkSize)`); the payload then occupies `manifestChunks .. totalChunks-2`.

Limits (`BackupLimits`): `MAX_ARCHIVE_BYTES = 4 GiB`, `MAX_ENTRIES = 1_500`,
`MAX_SINGLE_ENTRY_BYTES = 256 MiB`, `MAX_MANIFEST_BYTES = 1 MiB`, `MAX_DB_BYTES = 512 MiB`.
Every limit is checked before allocating a buffer.

### 1.4 Manifest JSON (chunks 0..m-1)

Hand-written strict JSON, because the JVM suite cannot use `org.json` (the same reason
`B_SYNC_PAIRING.md` §6.4 hand-writes `SyncWire`). `domain/backup/MiniJson.kt` is a ~150-line writer
plus a recursive-descent parser: objects, arrays, strings (with `\u` escapes), integers, `true`/
`false`/`null` only — no floats, no comments, no duplicate keys, depth ≤ 8.

```json
{
  "format": "pairspace.backup.v1",
  "createdAt": 1790000000000,
  "app": { "name": "PairSpace", "versionName": "1.1.0", "versionCode": 3, "schemaVersion": 6 },
  "source": { "package": "com.pairspace.app", "filesRoot": "files" },
  "database": {
    "entry": "pairspace.db", "schemaVersion": 6, "size": 412672,
    "sha256": "9f0c…", "integrityCheck": "ok",
    "tables": ["users", "couples", "…", "lock_screen_meta"]
  },
  "fieldEncryption": { "envelope": "benc:v1", "columns": [ { "table": "messages", "columns": ["text"] } ] },
  "prefs": [
    { "name": "pairspace_settings", "entries": { "theme_mode": "DARK", "…": "…" } },
    { "name": "pairspace_beta", "entries": { "money.expenses": { } } }
  ],
  "files": [
    { "entry": "store/photos/img_1790000000_1.jpg", "size": 201334, "sha256": "1a2b…" },
    { "entry": "albums/1f3c.jpg", "size": 90411, "sha256": "3c4d…" }
  ],
  "counts": { "users": 1, "messages": 214, "memories": 31, "…": 0 },
  "omitted": ["backend_token", "app_lock_unlocked_at", "app_lock_backgrounded_at", "syncRelayToken"],
  "passphrase": { "kdf": "pbkdf2-hmac-sha256", "iterations": 600000, "normalization": "NFC" }
}
```

Rules: required members are `format`, `createdAt`, `app`, `database`, `files`, `prefs`,
`fieldEncryption`; unknown members are ignored (forward compatibility) but a *missing* required one
is `manifest_invalid`. `files` is sorted by `entry`, unique, and every entry must be a relative POSIX
path inside the app-private root (§1.8). `counts` is display-only and never trusted. The manifest is
written *first* so a restore can plan before it writes anything; it is inside the authenticated
chunk stream, so it cannot be modified without failing a tag, in addition to the per-entry SHA-256
check. The manifest is assembled in memory (≤ `MAX_MANIFEST_BYTES`) after pass 1 has hashed every
entry, because the header has to carry `manifestLength`, `totalPayloadLength` and `totalChunks`
before the first chunk is sealed (§1.2).

The per-file SHA-256 is a **manifest cross-check**, not the security boundary: GCM already proves
integrity of the whole stream. Its jobs are (a) verifying each entry to its manifest row before any
database swap, (b) a diagnosable "which photo is bad" message, and (c) a future partial-restore path.

### 1.5 Payload entries (chunks m..N-1)

The concatenation of data-chunk plaintexts is one byte stream of entries, in manifest order:

```text
u8      kind            1 = database, 2 = file
u16 BE  pathLength      1..1024
u8[]    entryPath       UTF-8, POSIX separators, relative (§1.8)
u64 BE  size
u8[size] body
```

The database entry is `kind = 1` with `entryPath = "pairspace.db"`; its size and SHA-256 must equal
the manifest's `database` block. Every file entry must match its manifest row byte-for-byte (size and
hash). The parser rejects an unlisted entry (`unexpected_entry`), a duplicate (`duplicate_entry`), a
missing one at EOF (`missing_entry`), and a `..`/absolute/NUL/non-UTF-8 path (`bad_entry`).

### 1.6 Archive creation — the pass that makes the file portable

`FieldCipher` values are AES/GCM ciphertext under the **Android Keystore alias
`pairspace.field.v1`**. That key cannot leave the device, so an archive that copied the SQLite pages
verbatim would restore a database of undecryptable strings on any other phone — and, after a factory
reset on the *same* phone, on that one too. The archive therefore carries every field-encrypted value
inside a passphrase-derived envelope.

Envelope written into the snapshot (`domain/backup/FieldEnvelope.kt`, pure):

```text
benc:v1:<b64url(nonce12)>:<b64url(ciphertext+tag)>
key = K_field, aad = "benc:v1|" + table + "|" + column
```

The AAD binds a value to its column, so a swapped cell fails to open. Nonces are random 12 bytes per
value (one AES-GCM key per archive; the collision bound for ≤ 2^24 distinct values is negligible, and
a repeated nonce would only weaken confidentiality of the two colliding cells, never integrity).

`core/FieldCipher.kt` gains one strict companion (Android layer only) so the backup can tell an empty
string from a lost key — today `TokenCipher.decrypt` returns `""` for both:

```kotlin
sealed interface FieldValue {
    data class Plain(val text: String) : FieldValue        // no `enc:v1:` prefix: legacy plaintext
    data class Encrypted(val text: String) : FieldValue    // `enc:v1:` and the tag verified
    data object Undecryptable : FieldValue                 // `enc:v1:`, Keystore key gone
}

internal fun TokenCipher.decryptFieldStrict(stored: String): FieldValue
```

**Legacy plaintext / `enc:v1:` detection (normative):**

- `stored.isEmpty()` → empty stays empty (never encrypted, never prefixed, exactly like today).
- `stored.startsWith("enc:v1:")` → decrypt; tag verifies → `Encrypted`; anything else →
  `Undecryptable`.
- anything else → `Plain` (legacy row written before the field cipher existed, or the documented
  Keystore-unavailable fallback of `TokenCipher.encrypt`).

Create-path handling of those three cases: `Plain` → wrap the text in `benc:v1`; `Encrypted` →
decrypt, then wrap the plaintext in `benc:v1`; `Undecryptable` → **abort the whole backup** with
`field_key_lost` and a count-only message ("12 values cannot be read on this phone; the Keystore key
is gone"). A backup with holes would restore a database that silently loses prose, which is worse
than no backup.

Restore-path handling (§1.10) is the mirror image: `benc:v1` → decrypt with `K_field` →
`FieldCipher.encrypt(plain)` under the **target** device's Keystore. Any `enc:v1:` found inside the
archive is rejected (`unsupported_envelope`) — our writer never produces it, so its presence means the
file was made by another tool. An empty value stays empty (never `enc:v1:` of `""`).

`data/BackupSnapshot.kt` (Android) owns the snapshot and the rewrite:

1. `VACUUM INTO '<staging>/pairspace.db'` when `sqliteVersion >= 3.27` (Android 11+). On API 29
   (SQLite 3.22) `VACUUM INTO` does not exist, so the fallback is: `PRAGMA wal_checkpoint(TRUNCATE)`
   under `BEGIN EXCLUSIVE` → copy `pairspace.db` + `-wal`/`-shm` presence rules → `PRAGMA
   integrity_check` on the copy. The feature detects at runtime and reports which path ran in the
   progress log; both produce a self-consistent single file.
2. Open the snapshot read-write, `PRAGMA user_version` must equal `AppDb.VERSION` (`schema_snapshot`
   mismatch → abort).
3. Iterate `BackupFieldColumns.ALL` (the exact 45-call-site inventory of `data/Db.kt`, pinned by
   §1.12) inside **one transaction**: read, strict-decrypt, re-wrap, update. Then `VACUUM`.
4. `PRAGMA integrity_check` must be `ok`; count rows for `counts`.
5. **pass 1 (no output):** hash the migrated snapshot and every media file with SHA-256, collect
   sizes, and build the manifest JSON in memory. Nothing is written yet, which is why a backup can
   still be abandoned without leaving a file.
6. **pass 2 (write):** encode the header (`manifestLength`, `totalPayloadLength`, `totalChunks`) →
   seal the manifest chunks → stream the entry chunks (database entry first) → seal the FINAL chunk.
   The output is the SAF `OutputStream` directly, or `cacheDir/backup/<uuid>.pairspace` for the
   share path; there is no other intermediate.

Ordering is normative: the header has to precede the chunks, and it can only be written once every
size is known. `BackupController` therefore runs the whole of pass 1 on `App.io` before it opens the
destination document, and reports progress per hashed entry (a 200-photo archive is two passes over
the media, never a second copy of it).

### 1.7 Passphrase policy (pure, `BackupPolicy`)

| Rule | Value |
|---|---|
| Normalization | `java.text.Normalizer.normalize(raw, NFC)`; the normalized value is what is hashed, so `e\u0301` and `é` open the same archive |
| Length | 12..1024 **code points** after normalization (`codePointCount`, never `String.length`) |
| Rejected | unpaired surrogates, C0/C1 control characters except U+0020, a value that is one repeated character, a value that is only whitespace |
| Iterations | writer `600_000` (OWASP 2023 guidance for PBKDF2-HMAC-SHA256; ~0.5–1.2 s on a mid-range phone); reader accepts `100_000..2_000_000` and uses the header value |
| Strength hint | pure scorer (`weak`/`fair`/`strong`) from length + character classes + a 32-entry common-passphrase prefix list; advisory only, never a block beyond the minimum |
| Storage | **never stored, never cached, no "remember" option.** The passphrase is held as a `CharArray`/`ByteArray`, passed to `PBEKeySpec`, and zeroed (`fill('\u0000')`) in a `finally`; `K_pass`/`K_file`/`K_field` are zeroed the same way when the operation ends |
| Confirmation | the create screen asks twice; the restore screen asks once |

### 1.8 Archive layout and path mapping

```text
staging/                         (writer)            staging/                (reader)
  pairspace.db   <- snapshot                          pairspace.db
  store/photos/<name>            <- filesDir/store/photos/*
  albums/<name>                  <- filesDir/albums/*
  capsules/<name>                <- filesDir/capsules/*
  postcards/<name>               <- filesDir/postcards/*
```

Absolute paths never enter the archive. `BackupPaths` (pure) maps
`<filesDir>/store/photos/x.jpg` → `store/photos/x.jpg` and back, and rejects anything that is not
lexically inside the four roots, anything with `..`, a drive/UNC prefix, a symlink (checked with
`canonicalPath` before hashing), or a non-UTF-8 name. **Excluded** from the archive:
`filesDir/store/diagnostics.log` (local analytics log), `filesDir/tiles`, `cacheDir/**`, any
`pairspace.db-wal`/`-shm` leftovers.

On restore the four path-bearing columns are rewritten to the **target** `filesDir` because a
different install/user profile may have a different absolute prefix:
`memories.photos` (newline-separated), `stories.photo_uri`, `users.avatar_uri`,
`album_items.file_path`, `capsules.media_path`, `postcards.media_path`, `postcards.thumb_path`.
`BackupPaths.rewriteInPlace` is pure and tested with a synthetic prefix change.

### 1.9 Preferences snapshot

`BackupPrefs` is an **allowlist**, never a denylist: a new preferences key added later is excluded by
default and the static contract test (§1.12) forces a conscious classification.

| Included (`pairspace_settings`) | Excluded |
|---|---|
| `session_user`, `session_couple`, `onboarding_complete`, `backend_mode`, `backend_base_url`, `map_tile_url`, `weather_mode`, `theme_mode`, `notify_checkin`, `notify_places`, `notify_cycle`, `cycle_reminder_last_date`, `analytics_enabled`, `share_location`, `app_lock_enabled`, `app_lock_grace_seconds` | `backend_token` (operator credential — never in a user file), `app_lock_unlocked_at`, `app_lock_backgrounded_at` (device/session state), every future `sync_*` key (device id, cursor, relay URL/token) |
| Whole `pairspace_beta` file (`BetaStore.exportAll()`) | `inbox`-style transient state, `diagnostics.log` |

Restore writes the included keys through `SettingsStore`/`SharedPreferences` (type-preserving), then
`BetaStore.importAll(JSONObject)` (new, additive: clear then write only `JSONObject` values, cap 512
keys and 256 KiB) and finally `AppLock.reset()` if the restored `app_lock_enabled` no longer matches
the device's enrolment state.

### 1.10 Restore: staging, verification, atomic swap, rollback

The rule is absolute: **the live data is only ever replaced by `rename()` within `filesDir`, and the
previous state is kept until the new state has been verified.** A failure at any step leaves either
the old state or the new state, never a mix.

```text
filesDir/backup/
  RESTORE_IN_PROGRESS     marker: { staging: <name>, phase: <0..4>, atMs }
  staging-<uuid>/         decrypted archive contents (deleted on success/failure)
  pre-restore-<uuid>/     the live files moved aside (deleted only after verification)
```

Phases (each one is a single visible step in the progress UI):

| # | Step | on failure |
|---|---|---|
| 0 | `RestoreGuard.begin()` writes the marker (fsync) | nothing touched |
| 1 | stream the archive from the SAF `InputStream` into `staging-<uuid>/`, verifying every chunk tag, entry hash and manifest row as it lands | delete staging dir, keep live data, `restore_failed` |
| 2 | field migration + path rewrite on `staging/pairspace.db` in one transaction | delete staging dir, keep live data |
| 3 | verify the migrated DB: `PRAGMA integrity_check == ok`, `user_version` sane, all 34 registry tables present, `counts` match | delete staging dir, keep live data |
| 4 | close `AppDb`; `rename` the live db + media dirs into `pre-restore-<uuid>/`; `rename` the staged files into place; write prefs; reopen `AppDb`; smoke read | `RestoreGuard.rollback()` — inverse renames — reopen, keep old data |
| 5 | delete `pre-restore-<uuid>/`, clear marker | success |

Details that make step 4 safe:

- The pre-restore prefs snapshot (`pre-restore-<uuid>/prefs.json`) is a plain file in app-private
  storage and is written **in the same phase**, so a process death mid-swap is recoverable on the
  next start. It contains no credential (the token is excluded by the allowlist) and it is deleted in
  phase 5 and by the wipe (§5). This is the one place where a transient non-archive file exists; the
  archive itself and every staged user file are deleted immediately after use.
- `RestoreGuard.recover(context)` runs as the **first statement of `App.onCreate`** (before `AppDb`
  is constructed): marker present and phase ≤ 3 → delete staging, keep live data; marker present and
  phase ≥ 4 → complete the rollback from `pre-restore-*` (`rename` back, restore prefs), then delete
  the marker. "When the evidence is ambiguous, keep the bytes that are already installed."
- Restore refuses while a backup export is running (`backup_busy`), while the app lock is on and
  unauthenticated (`AppLock.confirmAction`), and when free space is below
  `1.5 × (archive size + live data size)` (`low_storage`).
- Restore never touches the Keystore: `FieldCipher.encrypt` writes under the existing
  `pairspace.field.v1` alias, which is created on demand. That is why no new alias — and therefore no
  new wipe entry — is introduced.
- Compat: manifest `schemaVersion > AppDb.VERSION` → `backup_too_new` (never downgrade, the existing
  `onDowngrade` keeps files but a half-understood schema must not replace live data);
  `schemaVersion < AppDb.VERSION` → allow, `onUpgrade` runs when `AppDb` opens the restored file.

**How failure never corrupts current data (summary):** (a) every byte is authenticated before it is
used, (b) the snapshot is fully migrated and verified in a throwaway directory, (c) the live tree is
replaced only by same-filesystem `rename`, (d) the previous tree is retained until a post-swap smoke
read succeeds, (e) a durable marker plus `RestoreGuard` completes or undoes an interrupted swap on
the next start, and (f) the wipe path deletes the whole `backup/` tree.

### 1.11 SAF wiring, share sheet, temp files

The manifest pins **0 providers**, so there is no `FileProvider` and no `content://` URI we can hand
to an arbitrary app. That shapes the three surfaces:

| Surface | Mechanism | Notes |
|---|---|---|
| Create/save | `ActivityResultContracts.CreateDocument("application/octet-stream")` → `Intent.ACTION_CREATE_DOCUMENT` with `EXTRA_TITLE = "pairspace-backup-YYYY-MM-DD.pairspace"` | the archive is streamed straight into `contentResolver.openOutputStream(uri)` while being sealed; no intermediate file at all |
| Open/restore | `ActivityResultContracts.OpenDocument()` with `arrayOf("application/octet-stream", "application/zip", "*/*")` | streamed straight out of `contentResolver.openInputStream(uri)`; `takePersistableUriPermission` is **not** taken (we read once) |
| Share sheet | "Save & share": write the finished **ciphertext** archive to `cacheDir/backup/<uuid>.pairspace`, insert it into `MediaStore.Downloads` with `IS_PENDING = 1` → `RELATIVE_PATH = Environment.DIRECTORY_DOWNLOADS + "/PairSpace"`, clear `IS_PENDING`, then `ACTION_SEND` with `EXTRA_STREAM` = the returned content URI and `FLAG_GRANT_READ_URI_PERMISSION`; delete our `MediaStore` row and the cache file as soon as the chooser returns | no provider added; the shared artefact is ciphertext; the temporary row is ours (`MediaStore` allows deleting an own contribution) and a startup sweeper removes leftovers |

Temp-file rules (normative):

1. No plaintext user content is ever written outside `filesDir` (app-private, credential-encrypted
   by the platform). The SAF stream is consumed in place; MediaStore only ever receives ciphertext.
2. Scratch lives in exactly two directories, both wiped by delete-all: `cacheDir/backup/`
   (export/share scratch) and `filesDir/backup/` (restore staging + pre-restore + marker).
3. The archive writer/reader never holds the whole file in memory: 1 MiB chunk buffers, one entry
   body at a time, `use {}` everywhere, and `FileOutputStream.getFD().sync()` only for the marker.
4. A startup sweeper (`RestoreGuard.recover`) deletes any `staging-*` older than the marker's phase
   and any `cacheDir/backup/*` left by a crash.
5. `MediaStore` insert/replace races are handled as `RecoverableSecurityException` → retry once →
   otherwise fall back to "Save to Files" only, with copy that says sharing is unavailable.

### 1.12 Pure API surface and file plan

```kotlin
// domain/backup/BackupFormat.kt
object BackupFormat {
    const val MAGIC = "PSBK1"
    const val FORMAT_VERSION = 1
    const val HEADER_BYTES = 103
    const val CHUNK_HEADER_BYTES = 25
    const val FINAL_INDEX = 0xFFFF_FFFF.toInt()
    fun encodeHeader(header: BackupHeader): ByteArray
    fun readHeader(source: ByteArray): Outcome<BackupHeader>
    fun encodeChunk(index: Int, flags: Int, nonce: ByteArray, ciphertext: ByteArray): ByteArray
    fun chunkAad(header: BackupHeader, headerBytes: ByteArray, index: Int, flags: Int,
                 plaintextLen: Int): ByteArray
    fun totalChunks(manifestLength: Int, totalPayloadLength: Long, chunkSize: Int): Int
}
data class BackupHeader(val iterations: Int, val salt: ByteArray, val noncePrefix: ByteArray,
                        val chunkSize: Int, val manifestLength: Int,
                        val totalPayloadLength: Long, val totalChunks: Int,
                        val createdAtMs: Long)

// domain/backup/BackupCrypto.kt
object BackupCrypto {
    fun deriveKeys(passphrase: CharArray, salt: ByteArray, iterations: Int): ArchiveKeys
    fun headerTag(keys: ArchiveKeys, headerBody: ByteArray): ByteArray   // 16 bytes
    fun seal(key: ByteArray, nonce: ByteArray, plaintext: ByteArray, aad: ByteArray): ByteArray
    fun open(key: ByteArray, nonce: ByteArray, ciphertext: ByteArray, aad: ByteArray): ByteArray?
    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean
}
data class ArchiveKeys(val kPass: ByteArray, val kHeader: ByteArray,
                       val kFile: ByteArray, val kField: ByteArray) { fun wipe() }

// domain/backup/BackupArchive.kt
class BackupArchiveWriter(out: OutputStream, keys: ArchiveKeys, clock: () -> Long) {
    fun write(manifest: BackupManifest, entries: List<BackupEntrySource>): Outcome<BackupWriteReport>
}
class BackupArchiveReader(input: InputStream, aesKey: ByteArray) {
    fun readHeader(): Outcome<BackupHeader>
    fun readManifest(): Outcome<BackupManifest>
    fun forEachEntry(sink: (BackupEntryHeader, InputStream) -> Outcome<Unit>): Outcome<Unit>
}

// domain/backup/BackupManifest.kt + MiniJson.kt
data class BackupManifest(val createdAt: Long, val app: BackupAppInfo, val schemaVersion: Int,
                          val database: BackupDatabaseInfo, val files: List<BackupFileInfo>,
                          val prefs: List<BackupPrefsBlock>, val fieldColumns: List<FieldColumn>,
                          val counts: Map<String, Int>, val omitted: List<String>)
object BackupManifestCodec { fun encode(m: BackupManifest): String; fun decode(json: String): Outcome<BackupManifest> }

// domain/backup/BackupPolicy.kt
object BackupPolicy { fun normalizePassphrase(raw: CharArray): Outcome<CharArray>
                      fun validatePassphrase(raw: CharArray): Outcome<CharArray>
                      fun strength(raw: CharArray): Strength }

// domain/backup/BackupFieldColumns.kt  (the 45-call-site inventory, pinned by a static test)
object BackupFieldColumns { val ALL: List<FieldColumn> }

// domain/backup/FieldEnvelope.kt  (pure benc:v1 codec)
object FieldEnvelope { fun wrap(keys: ArchiveKeys, table: String, column: String, plain: String): String
                       fun unwrap(keys: ArchiveKeys, table: String, column: String, stored: String): Outcome<String> }

// domain/backup/BackupPaths.kt
object BackupPaths { fun toEntry(absolute: String, root: String): Outcome<String>
                     fun toAbsolute(entry: String, root: String): Outcome<String>
                     fun rewriteCell(column: String, value: String, oldRoot: String, newRoot: String): String }

// domain/backup/RestorePlan.kt  (the step list + exact inverse; executed by the Android layer)
data class SwapStep(val from: String, val to: String, val kind: Kind)
object RestorePlan { fun forward(...): List<SwapStep>; fun rollback(steps: List<SwapStep>): List<SwapStep> }
```

Android-side files: `data/BackupSnapshot.kt` (snapshot + strict field migration + path rewrite),
`features/backup/BackupController.kt` (create pipeline + progress), `features/backup/RestoreController.kt`
(restore pipeline + progress), `features/backup/BackupDocuments.kt` (SAF + MediaStore + sweeper),
`features/backup/BackupActivity.kt` (BaseActivity screen: "Create backup", "Restore from file",
passphrase policy UI, warning copy, progress, result), `features/system/RestoreGuard.kt`,
`core/FieldCipher.kt` (+`decryptFieldStrict`), `features/beta/BetaStore.kt` (+`importAll`).

### 1.13 Failure taxonomy (stable codes, used by copy and tests)

`wrong_passphrase_or_damaged`, `unsupported_version`, `unsupported_kdf`, `unsupported_cipher`,
`bad_header`, `truncated`, `trailing_data`, `auth_failed`, `chunk_out_of_order`, `bad_chunk`,
`manifest_invalid`, `manifest_too_large`, `unexpected_entry`, `missing_entry`, `duplicate_entry`,
`bad_entry`, `entry_hash_mismatch`, `hash_mismatch`, `field_key_lost`, `unsupported_envelope`,
`backup_too_new`, `low_storage`, `backup_busy`, `restore_failed`, `restore_rolled_back`,
`io_error`, `unconfigured`. No raw exception text reaches the UI; `BackupCopy` (pure) maps code →
title + one actionable sentence, exactly like `PairingCopy`.

### 1.14 Tests

| Class | Covers |
|---|---|
| `BackupFormatTest` | header round-trip; every rejected field; self-inconsistent `totalChunks`/`manifestLength`; header-tag tamper; truncation at each of the first 103 offsets; chunk header encode/decode; nonce = prefix‖index; multi-chunk manifest when `chunkSize` is 64 KiB |
| `BackupCryptoTest` | PBKDF2-HMAC-SHA256 known answer for `("password","salt",c=1,dkLen=32)` = `120fb6cf…be17b`; HKDF determinism; GCM open with wrong AAD/nonce/key returns null; `wipe()` zeroes |
| `BackupPolicyTest` | NFC composes `e`+U+0301; code-point length (emoji counts as 2 UTF-16 units but 1 point); surrogate/control rejection; strength bands; iterations bounds |
| `BackupManifestTest` | round-trip; unknown member ignored; missing member rejected; duplicate path rejected; > 1 MiB rejected; strict numbers |
| `BackupArchiveTest` | round-trip sizes 0 / 1 / chunk−1 / chunk / chunk+1 / 3·chunk+7; chunk reorder → `chunk_out_of_order`; one-bit flip → `auth_failed`; FINAL removed → `truncated`; extra chunk after FINAL → `trailing_data`; wrong passphrase → `bad_passphrase_or_damaged`; entry path escape → `bad_entry`; hash mismatch → `entry_hash_mismatch` |
| `FieldEnvelopeTest` | wrap/unwrap per column; AAD column swap fails; legacy plaintext plain→wrap→unwrap; empty stays empty; restore path writes under a *fake* target cipher and reads back the same plaintext |
| `BackupPathsTest` | absolute↔entry both roots; `..`/absolute/NUL rejected; prefix rewrite for all seven path-bearing columns |
| `RestorePlanTest` | `rollback(forward(x))` is the exact inverse list; a failure injected at each phase yields the documented state |
| `BackupFieldColumnsTest` *(static)* | the multiset of column names at every `put("<col>", FieldCipher.encrypt(` site in `data/Db.kt` equals `BackupFieldColumns.ALL`; every listed table is in `AppDb.TABLES` |
| `BackupPrefsTest` *(static)* | every `KEY_*` value in `data/SettingsStore.kt` is classified INCLUDED xor EXCLUDED; `backend_token` and every `sync_*` key are EXCLUDED |

Restore of an archive produced by the *same* build must be covered by a JVM round-trip that swaps two
in-memory `FieldValue` producers, because the JVM cannot reach the Keystore; the Android-only wiring
is covered by `BackupContractTest` (static) and the emulator checklist.

---

## 2. NSD discovery (`_pairspace._tcp.`)

Goal: stop typing an IP address. The user opens **Pair devices**, sees the phones on the same Wi-Fi
by name, taps one, and still compares the six-digit SAS. Discovery is a convenience layer over the
existing `LanTransport`; it never pairs anything by itself.

### 2.1 Service type and records

| Constant | Value | Note |
|---|---|---|
| Service type | `_pairspace._tcp.` | the service label is 9 bytes (mDNS limit is 15); passed to `NsdManager` as `"_pairspace._tcp."` |
| Protocol | `NsdManager.PROTOCOL_DNS_SD` | |
| Default port | the port `LanTransport.start(port)` actually bound (normally `PairingCode.DEFAULT_PORT = 47832`) | the SRV record carries the real port, so a busy default port is no longer fatal for discovery |

TXT attributes (each `NsdServiceInfo.setAttribute(key, value)`, keys ≤ 9 chars, total record kept
under 200 bytes):

| Key | Meaning | Example |
|---|---|---|
| `v` | pairing protocol version (`PairingCode.VERSION`) | `1` |
| `d` | long-fingerprint prefix: first 8 hex chars of `PairingCrypto.fingerprintLong(publicKey)` (first 8 bytes of SHA-256 over the X.509 SPKI) | `9f0c1a2b` |
| `s` | pairing state: `open` (idle, accepting), `busy` (a link attempt is in progress), `paired` (a peer row exists) | `open` |
| `n` | app version name (display only) | `1.1.0` |
| `c` | optional manual invite code, so a device that cannot resolve can still be entered by hand | `K7QM2XZP` |

The long fingerprint is **additive** in `pairing/PairingCrypto.kt`:
`const val FINGERPRINT_LONG_BYTES = 8` + `fun fingerprintLong(publicKey: PublicKey?): ByteArray?`
(first 8 bytes of the same digest `fingerprint()` already computes). The existing 4-byte
`fingerprint()` and the 8-char invite code are unchanged, so `PairingCodeTest` keeps passing.

`pairing/DiscoveryRecord.kt` (pure) parses a `Map<String, String>` into
`DiscoveredPeer(deviceLabel, host, port, fingerprintPrefixHex, protocolVersion, pairingState, inviteCode)`
and is total: unknown keys ignored, `v` other than 1 → `unsupported`, missing/odd `d` → the peer is
listed as "Unknown phone" and is **not** selectable, a non-dialable host → `unreachable`.

The fingerprint in TXT is a *hint for the UI* ("matches the phone you paired before" / "changed key"),
never authentication. Authentication stays the SAS in `LanTransport`.

### 2.2 Registration lifecycle (idempotent, foreground only)

```text
onStart   -> NsdDiscovery.start()      : register() then discover()   (one serialised executor)
onStop    -> NsdDiscovery.stop()       : stopDiscovery() then unregister()
onDestroy -> NsdDiscovery.stop()
Wi-Fi on/off (ConnectivityManager.NetworkCallback, ACCESS_NETWORK_STATE already held)
          -> debounced 500 ms stop()+start()
screenshot / app-lock -> stop() (the screen is going away or is hidden)
```

Idempotence rules (each one is a real `NsdManager` failure mode):

- A single-thread executor serialises `registerService`, `discoverServices`, `unregisterService`,
  `stopServiceDiscovery` — Android's NSD service rejects overlapping calls with
  `FAILURE_ALREADY_ACTIVE = 3`, and registering while a discovery is active is a documented way to
  get that error;
- `registrationState ∈ {IDLE, REGISTERING, REGISTERED, UNREGISTERING}`; `start()` during
  `REGISTERING|REGISTERED` is a no-op, `stop()` during `IDLE|UNREGISTERING` is a no-op;
- a new registration uses a **new** `RegistrationListener` object, so a late callback from the
  previous listener lands on a dead generation and is dropped (`generation` counter, the same pattern
  `PairingActivity` already uses for transports);
- `registerService` failure with `FAILURE_INTERNAL_ERROR` → retry once after 500 ms, then continue
  with discovery only (the local device simply is not advertised; typing a code still works);
- `onServiceRegistered` stores the framework-assigned name, because the framework may rename on a
  collision ("Sam's phone (2)"); TXT `d` is the identity, never the name.

### 2.3 Discovery, resolve queue, timeouts

`resolveService` is the scarce resource: it is rate-limited by the framework and returns
`FAILURE_ALREADY_ACTIVE` when the system is already resolving. The pure `ResolveQueue` in
`DiscoveryRecord.kt` enforces:

| Rule | Value |
|---|---|
| Concurrent resolves | **1** |
| Minimum gap between resolves | 300 ms |
| Queue depth | 8 (a 9th find is dropped and the list keeps the 8 nearest-first by discovery order) |
| Attempts per service | 2, then mark `unresolved` and keep it in the list with a "tap to enter manually" affordance |
| Per-resolve timeout | 4 s (generation token checked by a scheduled task) |
| Discovery window | 30 s after `discover()`, then `stopServiceDiscovery()` and show "Still looking? Enter the code instead" |
| Dedupe key | TXT `d` when present, else `serviceName` |

`onServiceFound` → parse TXT → drop our own long-fingerprint prefix → enqueue → render the row
immediately as "Resolving…" so the list is never blank while the queue drains. `onServiceLost` →
remove the row and cancel a pending resolve for that key.

Address selection: `if (SDK_INT >= 34) info.hostAddresses else listOfNotNull(info.host)`; prefer the
site-local IPv4 that matches our own subnet (`PairingActivity.LanNetwork.sameSubnet` logic, already
present), otherwise the first IPv4; never `::1`/loopback. A resolved IPv6-only service is listed but
disabled with "IPv6-only; enter the code".

### 2.4 Permissions — none added (normative)

`NsdManager` registration and DNS-SD discovery require **no runtime permission**. This design
therefore adds **nothing** to the manifest: permissions stay exactly 10, receivers 5, services 0,
providers 0. In particular:

- **Do not** add `android.permission.NEARBY_WIFI_DEVICES` (API 33): it guards Wi-Fi scan/hotspot and
  `WifiManager` local-only hotspot flows, not DNS-SD. Adding it would break
  `ManifestContractTest`'s exact 10-permission pin for no benefit.
- No location permission is needed for NSD (unlike `WifiManager.startScan`). The app already holds
  `ACCESS_NETWORK_STATE`, which is all the network callback needs.
- Known limits, stated in the UI rather than worked around: many guest/corporate APs enable client
  isolation or block multicast, so discovery finds nothing even though the two phones are on the same
  SSID; VPNs and private DNS can break resolution; a hotspot host usually cannot resolve its clients.
  The copy says "Not seeing the other phone? Enter the code." — the manual path is always present.

### 2.5 Manual-IP fallback and the QR path

Three ways to reach `Invite(host, port)`, all feeding the **same** `LanTransport` join path:

1. **Discovery** → `Invite(resolvedHost, resolvedPort)` (new);
2. **QR** → `QrPayload.parse(text)` (§3.1) → `Invite(host, port)` + fingerprint hint (new);
3. **Manual code** → `PairingCode.decode(code)` → `Invite(host, DEFAULT_PORT)` (existing).

Rules: discovery and QR only *prefill* the invite and highlight the row; the user still taps
"Connect", and the SAS comparison is unchanged. A discovered host that is outside our subnet is shown
with the existing advisory warning, not blocked (the subnet math is a guess, the SAS is the proof).
If the QR payload's fingerprint prefix differs from the stored peer's `publicKeyB64` fingerprint, the
UI says "This phone's key changed — compare the code carefully" and requires the SAS again (only
after confirmation does `PeerDirectory.save` replace the key, matching `LanError.KEY_CHANGED`).

`LanTransport` needs **no change**: `LanConfig` already takes `peerHost`, `peerPort`, `bindAddress`,
and `start(port)` accepts any port. `LanTransportTest` and `LanTransportLoopbackTest` stay green
untouched; discovery/QR are tested at the pure layer plus a static screen contract.

### 2.6 Teardown

`NsdDiscovery.stop()` is called from `onStop`, `onDestroy`, the screenshot callback and the app-lock
gate; it cancels the panding resolve (generation bump), clears the queue and the list, and issues
`stopServiceDiscovery`/`unregisterService` on the serialised executor. After `stop()` no callback may
touch a view: every listener checks `isGone() || generation != ownGeneration` first. A `NsdManager`
instance is obtained from the application context once (`getSystemService`), so nothing leaks the
activity.

### 2.7 Files and tests

- `pairing/DiscoveryRecord.kt` (pure): `DiscoveredPeer`, `parseTxt`, `ResolveQueue`, `DiscoveryState`
  + `reduce(state, event, nowMs)`, `DiscoveryCopy` (pure copy for the three failure states).
- `features/pairing/NsdDiscovery.kt` (Android): the wrapper described above.
- `features/pairing/PairingActivity.kt` (edit): lifecycle calls, "Phones on this Wi-Fi" section above
  the code field, QR block (§3.6), prefill logic. Owned by agent D — no other agent edits this file.
- `res/values/strings.xml`: `pair_nearby_title`, `pair_nearby_empty`, `pair_nearby_resolving`,
  `pair_nearby_unresolved`, `pair_nearby_self`, `pair_nearby_unsupported`, `pair_nearby_key_changed`,
  `pair_nearby_manual_hint`, `pair_qr_title`, `pair_qr_unavailable`, `pair_section_scan`.
- Tests: `DiscoveryRecordTest` (pure: TXT parse matrix, queue policy incl. 9th drop and 2-attempt
  limit, state machine incl. `FAILURE_ALREADY_ACTIVE` retry, no-op start/stop), and
  `NsdDiscoveryContractTest` (static: `_pairspace._tcp.` literal present exactly once,
  `registerService`, `unregisterService`, `discoverServices`, `stopServiceDiscovery` all appear,
  `stop()` is called from `onStop`/`onDestroy` in `PairingActivity`, no `NEARBY_WIFI_DEVICES`, no
  `WifiManager.startScan`).

---

## 3. Pure-Kotlin QR encoder (byte mode, ECC M, versions 1–10)

No QR library, no bitmap, no network. `domain/qr/*` is pure Kotlin (`java.security.MessageDigest`
only where needed — actually nothing is needed; the encoder is pure arithmetic).

### 3.1 Payload (`QrPayload`, pure)

`PSINV1` is deliberately human-readable so a user can retype it from a screenshot; the parser is
strict and total.

```text
pairspace://pair/1?c=<8 chars>&e=<ipv4>:<port>&f=<8 hex>
```

- `c`: `PairingCode.normalize(code)`; must be a valid v1 code (`PairingCode.decode`).
- `e`: dotted IPv4 + `:` + port `1024..65535`; must be `PairingCode.isDialableHost`.
- `f`: the 8-hex long-fingerprint prefix (§2.1).
- Query order is fixed by the encoder (byte-stable for tests); the parser accepts any order, rejects
  duplicate keys, unknown keys, missing keys, non-ASCII, and length > 128 characters.

Worst case length is 64 characters → QR version 5 at ECC M (84 bytes), comfortably inside 1–10.
Fallbacks, in order: (1) fingerprint or endpoint unknown → present the 8-char manual code only;
(2) payload longer than `QrMatrix.encode` supports → same; (3) user taps "Show QR" on a device with
no Wi-Fi address → disabled with `pair_qr_unavailable`.

```kotlin
data class QrInvite(val code: String, val host: String, val port: Int, val fingerprintPrefix: String)
object QrPayload {
    const val SCHEME = "pairspace://pair/1"
    const val MAX_LENGTH = 128
    fun encode(invite: QrInvite): String
    fun parse(text: String?): Outcome<QrInvite>
}
```

### 3.2 Supported subset

| Parameter | Value |
|---|---|
| Mode | byte (8-bit), mode indicator `0100` |
| ECC | **M** only (`QrEcc.M`); other levels return `null` from `encode` and are not tested |
| Versions | 1..10 (21×21 … 57×57 modules) |
| Count indicator | 8 bits for V1–9, 16 bits for V10–26 (only V10 matters here) |
| Quiet zone | not part of the matrix; the renderer adds 4 modules |

Capacity table (byte mode, ECC M) — the design pins the derived values, not just the table:

| V | size | total codewords | blocks × data | ECC/block | data codewords | **capacity bytes** |
|---|---|---|---|---|---|---|
| 1 | 21 | 26 | 1×16 | 10 | 16 | **14** |
| 2 | 25 | 44 | 1×28 | 16 | 28 | **26** |
| 3 | 29 | 70 | 1×44 | 26 | 44 | **42** |
| 4 | 33 | 100 | 2×32 | 18 | 64 | **62** |
| 5 | 37 | 134 | 2×43 | 24 | 86 | **84** |
| 6 | 41 | 172 | 4×27 | 16 | 108 | **106** |
| 7 | 45 | 196 | 4×31 | 18 | 124 | **122** |
| 8 | 49 | 242 | 2×38 + 2×39 | 22 | 154 | **152** |
| 9 | 53 | 292 | 3×36 + 2×37 | 22 | 182 | **180** |
| 10 | 57 | 346 | 4×43 + 1×44 | 26 | 216 | **213** |

`capacityBytes(v) = (dataCodewords(v) * 8 - 4 - countBits(v)) / 8` — the implementation **computes**
this from the table and a test asserts it equals the column above for all ten versions (a table typo
then fails a test instead of producing an unscannable code).

### 3.3 Encoder stages

```text
bits = 0100 ‖ count(countBits, textBytes.size) ‖ each byte MSB-first
terminator: append 0 bits, at most 4, until the bit count is a multiple of 8 (only while space remains)
pad to the codeword boundary with 0 bits
pad codewords: 0xEC, 0x11 alternating until dataCodewords bits are full
split into blocks per §3.2 (first blocks longer, remainder blocks last, standard long/short split)
ecc[i] = ReedSolomon.remainder(block[i], eccLen)
interleave: data codewords column-major across blocks, then ECC codewords column-major
append remainder bits: V2–V6 → 7 zero bits, V1 and V7–V10 → 0
```

Reed–Solomon over GF(256) with primitive polynomial `0x11D` (x⁸+x⁴+x³+x²+1), generator α = 2, roots
α⁰..α^(ecc−1); `ReedSolomon.remainder(data, eccLen)` returns the `eccLen` error-correction bytes. Tables are built
once (`exp[512]`, `log[256]`) with a self-check at class init (α^255 == 1).

### 3.4 Masks, penalty, function patterns, matrix build

Mask patterns applied to **non-function modules only** (`row`/`col` 0-based):

```text
0 (r + c) % 2 == 0            4 (r/2 + c/3) % 2 == 0
1 r % 2 == 0                  5 (r*c) % 2 + (r*c) % 3 == 0
2 c % 3 == 0                  6 ((r*c) % 2 + (r*c) % 3) % 2 == 0
3 (r + c) % 3 == 0            7 ((r + c) % 2 + (r*c) % 3) % 2 == 0
```

For each mask 0..7: apply, draw the format info for that mask, score, undo; keep the lowest score
(ties → lower mask index). Penalty (ISO/IEC 18004 §8.8.2), all four rules, integer arithmetic:

| Rule | Score |
|---|---|
| N1 runs | per row and column, a run of ≥ 5 same-colour modules scores `3 + (run − 5)` |
| N2 blocks | every 2×2 block of one colour scores `3` (overlapping windows counted) |
| N3 finder-like | the 11-module patterns `00001011101` and `10111010000` in any row/column score `40` each |
| N4 dark ratio | `k = ⌊|dark*20 − total*10| / total⌋`, score `k * 10` |

Format information (15 bits): `5 bits = (eccBits << 3) | mask` with ECC M = `00`, BCH(15,5) with
generator `0x537`, then XOR `0x5412`. Placement (row, column), using bit index 0 = LSB:

```text
copy 1: (i, 8) for i = 0..5; (7,8); (8,8); (8,7); (8, 14-i) for i = 9..14
copy 2: (size-1-i, 8) for i = 0..7; (8, size-15+i) for i = 8..14
dark module: (4*version+9, 8) always dark
```

Version information (18 bits, only V ≥ 7): `version(6) ‖ BCH(18,6) with generator 0x1F25`, placed in
the two 3×6 blocks at `(i%3 + size-11, i/3)` and its transpose, for `i = 0..17`.

Function patterns and reserved areas:

```text
finders      3 × 7×7 at (0,0), (0,size-7), (size-7,0) + 1-module light separators
timing       row 6 and column 6, alternating, dark at even index
alignment    centres per version, 5×5, skipped where it would overlap a finder:
             V2 6,18 · V3 6,22 · V4 6,26 · V5 6,30 · V6 6,34 · V7 6,22,38
             V8 6,24,42 · V9 6,26,46 · V10 6,28,50
format       2 copies (above); version 2 copies (V ≥ 7); dark module
data         the only modules that carry payload bits
```

Data placement: two-module-wide columns from the right edge, skipping the timing column 6, zigzag
(bottom-up then top-down), each module `getBit(codeword[i/8], 7 - i%8)`; stop when the bit stream is
exhausted and leave the remaining (reserved) modules as light.

### 3.5 API

```kotlin
// domain/qr/QrMatrix.kt
object QrMatrix {
    const val MIN_VERSION = 1
    const val MAX_VERSION = 10
    const val QUIET_ZONE_MODULES = 4

    /** Byte-mode ECC-M matrix without the quiet zone; null when the text does not fit V1–10. */
    fun encode(text: String, ecc: QrEcc = QrEcc.M): BooleanMatrix?

    fun versionFor(byteCount: Int, ecc: QrEcc = QrEcc.M): Int?
    fun capacityBytes(version: Int, ecc: QrEcc = QrEcc.M): Int
    fun finders(version: Int): List<Rect>            // three 7×7 regions incl. separators
    fun timing(version: Int): List<Point>            // the two timing lines
    fun alignmentCenters(version: Int): List<Int>
    fun alignmentPatterns(version: Int): List<Rect>  // 5×5 regions actually drawn
    fun formatBits(ecc: QrEcc, mask: Int): Int       // 15-bit value, test-pinned
    fun versionBits(version: Int): Int               // 18-bit value, test-pinned
}

// domain/qr/BooleanMatrix.kt
class BooleanMatrix(val size: Int) {
    operator fun get(row: Int, col: Int): Boolean
    fun copy(): BooleanMatrix
    fun render(aspect: (Boolean) -> Char): String    // test/debug only
}
```

`enum class QrEcc { L, M, Q, H }` exists for the signature, but only `M` is implemented;
`encode(..., ecc != M)` returns `null` rather than guessing a table.

### 3.6 Renderer (`features/pairing/QrView.kt`)

A plain `View` (no library, no bitmap, no allocation in `onDraw`):

- `setMatrix(BooleanMatrix?)`, `setPalette(foreground: Int, background: Int)` (defaults
  `palette.ink` on `palette.surface`; the pairing screen passes the current palette, so light/dark and
  the palette-change `recreate()` are correct automatically);
- quiet zone = `QrMatrix.QUIET_ZONE_MODULES` modules on every side, drawn as the background colour;
- `module = max(1, floor(min(usableW, usableH) / (size + 8)))`, the block is centred, drawn with
  `Canvas.drawRect` and integer coordinates (no anti-aliasing, no fractional module) so a scanner sees
  crisp modules;
- `contentDescription` is a static string ("Pairing QR code, scan it with the other phone"); the
  invite code itself is **not** in the description, and the existing screenshot guard still aborts the
  attempt;
- the view is at most `size*module` dp; on a 320 dp-wide screen a V5 code (37 modules) gets 7 px per
  module (259 px) — the renderer clamps to ≥ 2 px per module and otherwise shows "QR too small here,
  use the code" instead of a blurry block.

### 3.7 Tests

| Class | Asserts |
|---|---|
| `QrCapacityTest` | the computed `capacityBytes` equals the §3.2 column for V1..10; `versionFor` boundaries (14→1, 15→2, 26→2, 27→3, … 213→10, 214→null); size = 17 + 4V |
| `QrFormatTest` | `formatBits(M, mask)` equals the ISO Table C.1 values `0x5412, 0x5125, 0x5E7C, 0x5B4B, 0x45F9, 0x40CE, 0x4F97, 0x4A90`; `versionBits(7..10)` equals `0x07C94, 0x085BC, 0x09A99, 0x0A4D3` |
| `QrReedSolomonTest` | syndrome check: for every block of three generated symbols, evaluating the codeword polynomial at α¹..α^ecc yields 0; a single-symbol corruption yields a non-zero syndrome; generator table self-check |
| `QrEncoderTest` | bit streams for empty / 1 byte / 14 bytes (V1 exact fit) / 15 bytes (V2); terminator and `0xEC,0x11` padding on an exact-fit payload; block split for V4/V6/V8/V10 (long/short counts); remainder bits 7 for V2–V6 and 0 for V1/V7–V10; interleaving order on a two-block version |
| `QrMatrixTest` | finder corners dark, separators light, timing alternation, dark module at (4V+9,8), reserved modules untouched by data, exactly one mask chosen and the same mask reproduces the same matrix, `encode` of 214 bytes returns null, no module outside the data area changed by the mask |
| `QrPenaltyTest` | each rule on a hand-built 21×21 matrix (a 5-run scores 3, a 6-run 4; one 2×2 scores 3, a 3×3 block of one colour scores 12; both 11-module patterns score 40; the dark-ratio steps at 45/50/55 %) |
| `QrPayloadTest` | encode→parse round-trip; fixed query order; rejects duplicate/unknown/missing keys, non-ASCII, > 128 chars, bad code/address/port/fingerprint; worst-case length is 64 chars and encodes at V5 |

A golden-matrix test is deliberately **not** used (it would pin our own output); the mathematical
self-checks (capacity derivation, ISO format/version tables, RS syndromes, structural invariants)
catch far more, and are independent of the implementation.

---

## 4. `relay/` — zero-knowledge store-and-forward server

Purpose: let two already-paired phones exchange the same sealed frames they would exchange on a LAN,
when they are not on the same network — without an account, without plaintext, and without a
dependency that touches the Android build.

### 4.1 Language and tooling decision

**Node.js 20+ with `node:` standard modules only — one file, zero packages, no `npm install`, no
lockfile, no `node_modules`.** The directory lives at the **repository root** (`relay/`), outside
`src/`, so Gradle never sees it: `settings.gradle.kts`, `src/app/build.gradle.kts` and the offline
`src/local-m2` setup are untouched, and the Android build has **zero build-time impact**.

Rejected alternatives: Python 3 stdlib (`http.server` + `json` + `hmac`) is equally dependency-free
and equally viable; Node was chosen because `node --test` gives a built-in test runner for the
contract suite and `node:http`'s streaming API matches the frame relay more directly. No npm, no
TypeScript, no bundler, no framework.

### 4.2 Wire contract (matches the Android HTTPS sync provider)

Paths follow [`F_SYNC_RUNTIME.md`](F_SYNC_RUNTIME.md) §2.3 (and `B_SYNC_PAIRING.md` §6.2) exactly —
`/v1/sync/push`, `/v1/sync/pull`, `/v1/sync/health` — plus `/v1/sync/ack` for delivery confirmation.
A trailing slash is accepted and normalized, so both `/v1/sync/push` and `/v1/sync/push/` work. Auth
header, error codes and size limits mirror that contract. The one difference is what the server sees:

| Provider | Body crossing the TLS link | Server can read the events? |
|---|---|---|
| `HttpSyncProvider` (F §2, "dumb relay") | the plaintext `SyncWire` message, 60 KiB cap | **yes** — a trusted, operator-run relay |
| `relay/` (this note) | the same `SyncWire` message sealed into an opaque `box` (§4.3) | **no** — the server has no key |

Both speak the same paths, the same `{"v":1,"ok":…}` response shape and the same `Outcome.Err`
vocabulary, so `SyncCoordinator` selects between them without a second protocol. The relay also
implements `/v1/sync/ack` because an at-least-once queue needs an explicit purge signal; the
plaintext provider does not need it and may answer `501 not_implemented` if it is ever pointed at
this server (the opposite is not true — the relay always implements all four).

```http
POST /v1/sync/push
Authorization: Bearer <RELAY_TOKEN>          (optional; required only when the operator sets it)
Content-Type: application/json

{ "v":1, "from":"9f0c1a2b3c4d5e6f", "to":"0a1b2c3d4e5f6071",
  "frameId":"8e2f0a1b9c3d4e5f6a7b8c9d0e1f2a3b", "exp":1790600000,
  "box":"AbCd…" }
-> 200 { "v":1, "ok":true, "accepted":1, "queued":3, "serverTime":1790000000123 }
```

```http
POST /v1/sync/pull
{ "v":1, "fp":"0a1b2c3d4e5f6071", "max":4, "since":1790000000000 }
-> 200 { "v":1, "ok":true,
         "frames":[ { "frameId":"…", "from":"9f0c1a2b3c4d5e6f",
                      "receivedAt":1790000000000, "exp":1790600000, "box":"AbCd…" } ],
         "more":false, "cursor":1790000000000, "serverTime":1790000000123 }
```

```http
POST /v1/sync/ack
{ "v":1, "fp":"0a1b2c3d4e5f6071", "ids":["8e2f0a1b…","…"] }
-> 200 { "v":1, "ok":true, "purged":2 }

GET /v1/sync/health
-> 200 { "v":1, "ok":true, "service":"pairspace-relay/1", "now":1790000000123, "frames":17 }
```

Field rules: `v` must be `1`; `from`/`to`/`fp` are 16 lowercase hex characters (the 8-byte public-key
fingerprint, §2.1's long fingerprint); `frameId` is 32 lowercase hex characters; `box` is unpadded
base64url; `exp` is Unix seconds (`now + TTL`, clamped by the server); `since` is an opaque
per-recipient cursor. Unknown top-level members are **ignored** (forward compatibility), but the
server never interprets anything inside `box`.

Error contract (identical vocabulary to the Android provider's `Outcome.Err` codes):
`400 bad_request` (malformed/missing field, wrong types), `401 auth` / `403 auth`,
`404 not_found`, `405 method_not_allowed` (+ `Allow`), `409 replay` (the same `frameId` already
queued from the same sender — this is a duplicate push, not an error on the client), `413 too_large`,
`429 rate_limited` / `429 queue_full` (+ `Retry-After`), `503 unavailable`, `5xx retryable`.
Responses always carry `{"v":1,"ok":false,"code":"<snake_case>","message":"<short, no payload>"}`.

### 4.3 Zero-knowledge box (Android side, pure)

The relay routes by public-key fingerprint and stores an opaque box. The box is sealed with the
**already-paired** key material, so the server cannot read, forge, or redirect it:

```text
box plaintext   = one F_SYNC_RUNTIME SyncWire message, ≤ 60 KiB (its MAX_SYNC_ENVELOPE_BYTES)
box layout      = 0x01 ‖ nonce12 ‖ ciphertext+tag            (first byte = box version)
key             = peer root keys: a2b when self_role == A, b2a when self_role == B
aad             = "relay/1|" + from + "|" + to + "|" + frameId
nonce           = SecureRandom 12 bytes per frame
```

`pairing/RelayFrames.kt` (pure, JVM-tested) owns this codec:

```kotlin
data class RelayFrame(val fromHex: String, val toHex: String, val frameId: String,
                      val expSeconds: Long, val box: ByteArray)
object RelayFrames {
    const val BOX_VERSION = 1
    const val MAX_BOX_BYTES = 61_472
    fun seal(keys: LanSessionKeys, selfRole: PairRole, fromHex: String, toHex: String,
             frameId: String, expSeconds: Long, envelope: ByteArray): Outcome<ByteArray>
    fun open(keys: LanSessionKeys, selfRole: PairRole, fromHex: String, toHex: String,
             frameId: String, box: ByteArray): Outcome<ByteArray>
}
```

The recipient additionally keeps a 512-entry LRU of seen `frameId`s (the relay may deliver a frame
twice after a lost ack): a repeat is dropped before any decryption, and the GCM tag/AAD check is the
forgery gate. Sequence-number replay protection stays where it already is (`ReplayWindow`) inside the
envelope.

### 4.4 Queue model

| Concern | Policy |
|---|---|
| Store | in memory (`Map<recipientFp, Array<Frame>>`) by default; `RELAY_STATE_DIR` enables a disk mirror: `<dir>/frames/<fp>/<frameId>.json`, atomic write (temp + `rename`), index rebuilt by scanning on boot, directory mode `0700` |
| Ordering | FIFO per recipient, `frameId` unique per recipient |
| **Purge on delivery** | a `pull` returns frames and marks them in-flight with a `LEASE_SECONDS = 60` lease; a frame is **purged** when its `ack` arrives (batch or individual), or when its lease has expired and it has been delivered `MAX_DELIVERIES = 2` times (a frame the client keeps not acking is dropped rather than redelivered forever). `exp`-expired frames are purged by the sweeper. Purge-on-pull was rejected: losing one HTTP response would lose a frame that the sender already considered delivered |
| TTL | default `604800` s (7 days), per-frame `exp` clamped to `now + MAX_TTL_SECONDS` (max 30 days) |
| Size cap | decoded `box` ≤ 61,472 B; request body ≤ 96 KiB (the base64 expansion must fit); response body ≤ 512 KiB |
| Queue caps | per recipient `64` frames / `1 MiB`; global `4,096` frames / `64 MiB`; `pull.max` ≤ 4 (server clamps; `more:true` when more exist) |
| Rate limits | per fingerprint token bucket: push `30/min` burst `10`, pull `60/min` burst `20`, ack `120/min`; per IP: `240 req/min`; global concurrency `64`; `429` + `Retry-After` |
| Sweeper | every 60 s: expired TTL, delivery-limit purge, cap enforcement (oldest first), orphan disk dirs |
| Body handling | streamed with an early `Content-Length` check; the JSON parse is bounded (`MAX_BODY_BYTES`); no `box` value is ever logged, echoed, or stored in a string that survives the request |
| Shutdown | `SIGTERM`/`SIGINT` → stop accepting, flush the disk mirror, exit 0; `unhandledRejection` → log a code only, exit 1 |

### 4.5 Files, Dockerfile, README

```text
relay/
  server.mjs            # single file: router, queue, limits, sealing-agnostic storage
  contract/v1.json      # the pinned wire fixtures both the Node tests and the Kotlin test read
  test/push-pull.test.mjs
  test/limits.test.mjs
  test/lifecycle.test.mjs
  Dockerfile
  .dockerignore
  README.md
```

```dockerfile
# syntax=docker/dockerfile:1
FROM node:20-alpine
ENV NODE_ENV=production
WORKDIR /app
COPY server.mjs contract/ ./
USER node
EXPOSE 8080
ENV PORT=8080 HOST=0.0.0.0 MAX_TTL_SECONDS=604800
HEALTHCHECK --interval=30s --timeout=3s --start-period=5s \
  CMD node -e "fetch('http://127.0.0.1:'+(process.env.PORT||8080)+'/v1/sync/health').then(r=>process.exit(r.ok?0:1)).catch(()=>process.exit(1))"
CMD ["node","server.mjs"]
```

No `RUN npm install`, no `package.json`, no lockfile, no build stage — the image is the runtime plus
one file. `README.md` covers: `docker build`/`docker run`, the env table (`PORT`, `HOST`,
`RELAY_TOKEN`, `RELAY_STATE_DIR`, `MAX_TTL_SECONDS`, `RATE_*`, `MAX_FRAME_BYTES`), the two supported
deployments, and the test command.

**Cloudflare Tunnel (recommended, no open inbound port):**

```powershell
cloudflared tunnel create pairspace-relay
cloudflared tunnel route dns pairspace-relay relay.example.com
# ~/.cloudflared/config.yml: ingress: hostname relay.example.com -> service http://127.0.0.1:8080
cloudflared tunnel run pairspace-relay
```

The container publishes `127.0.0.1:8080:8080` only. Cloudflare terminates TLS with a publicly
trusted certificate; the app is configured with `https://relay.example.com`.

**VPS (the TLS proxy terminates TLS, the container stays on loopback):**

```nginx
server {
  listen 443 ssl http2;
  server_name relay.example.com;
  ssl_certificate     /etc/letsencrypt/live/relay.example.com/fullchain.pem;
  ssl_certificate_key /etc/letsencrypt/live/relay.example.com/privkey.pem;
  add_header Strict-Transport-Security "max-age=31536000" always;
  client_max_body_size 128k;                 # the relay's own 96 KiB cap stays the authority
  location / {
    proxy_pass http://127.0.0.1:8080;
    proxy_set_header Host $host;
    proxy_set_header X-Forwarded-For $remote_addr;   # never logged by the relay
  }
}
```

Caddy works the same way with its loopback-proxy directive and an HSTS header; the configuration is
one block, and the relay never terminates TLS itself in the documented deployments. TLS keys live in
the proxy, never in the relay process; `TLS_CERT`/`TLS_KEY` are supported for a direct HTTPS
deployment but are not the documented default.

### 4.6 TLS expectations (both sides)

- The app talks HTTPS only: `HttpJson` refuses plain HTTP for a non-loopback host and the NSC denies
  clear­text by base config. The relay therefore **must** be reachable at an `https://` origin with a
  publicly trusted certificate — no self-signed, no custom CA, because no trust anchor is added to
  the NSC (and none may be).
- The app does not follow redirects (`instanceFollowRedirects = false`): an `http→https` redirect is
  reported as `redirect` and is a configuration error. Configure the final `https://` origin.
- TLS 1.2+ (Android 29 Conscrypt supports 1.3); no client certificates, no pinning, no cookies.
- Loopback contract tests use `http://127.0.0.1:<port>`, which is the one cleartext exception the NSC
  and `HttpJson` already allow for tests (`10.0.2.2`, `localhost`, `127.0.0.1`).

### 4.7 Threat model

| Assumed | Mitigation |
|---|---|
| Hostile network / passive observer | TLS at the edge; the body is ciphertext regardless |
| Malicious relay operator (honest-but-curious, or fully malicious) | it never holds a key: `box` is AES-256-GCM under the paired root keys, AAD binds `from/to/frameId`; it can drop or replay frames, and both are detected (client LRU, envelope cursors, `SyncMerge` idempotence) |
| Anyone can reach the relay | no accounts, but per-IP/per-fingerprint rate limits, per-recipient and global caps, a short TTL, and an optional shared `RELAY_TOKEN` |
| Queue flooding a victim | per-recipient cap 64 frames/1 MiB; frames that fail the GCM tag are dropped by the client, never rendered |
| Blind enumeration of recipients | no listing endpoint, no "is this fingerprint known" signal, identical `200` for a push to an empty queue; `pull` returns only what was addressed to `fp`, and `fp` is a 64-bit digest prefix |
| Compromised container | runs as `node` (non-root), holds only ciphertext, `RELAY_STATE_DIR` is the only writable path; no shell, no build tooling in the image |
| Metadata leakage (accepted, stated) | the operator can see sender/recipient fingerprint pairs, frame sizes and timing. A 64-bit fingerprint prefix is pseudonymous, not anonymous; the README says so plainly |
| Logs | the access log is exactly `method path status bytes ms`; **no `box`, no JSON body, no fingerprint, no `Authorization`, no `X-Forwarded-For`** is written. Errors log a snake_case code only. `DEBUG=1` adds route timing, still never a body |
| Deletion / retention | TTL purge, ack purge, sweeper; the operator deletes the state dir to purge everything; nothing is written to disk by default |
| No accounts, no plaintext | no signup, no email, no PII, no user table; the server cannot produce a single byte of user text |

Out of scope: end-to-end encryption against a compromised *device*, traffic analysis by the hosting
provider, and any guarantee that a frame is delivered before its TTL (the relay is best-effort, and
the sync engine's cursors decide what to re-send).

### 4.8 Loopback contract test plan

Both sides are tested without a network and without each other:

**Node (`node --test relay/test`, no install):**

1. `health` returns `{v:1, ok:true, service, now}` and `Content-Type: application/json`.
2. push → pull → ack round-trip: the `box` comes back byte-identical, `from`/`frameId`/`exp`
   preserved, `purged:1` on ack, and the next pull is empty.
3. purge-on-ack: a frame pulled twice before its ack is *not* duplicated in the queue (the second pull
   does not return it while the lease holds); after the lease expires it is returned once more; after
   two deliveries it is dropped.
4. TTL: `exp` in the past → accepted but never delivered; sweeper purges it.
5. caps: 65th frame to one recipient → `429 queue_full`; oversize `box` → `413`; body > 96 KiB →
   `413` before parsing.
6. rate limits: the 31st push in a minute → `429 rate_limited` with `Retry-After`.
7. contract: malformed JSON → `400`; wrong `v` → `400`; bad hex `to` → `400`; `GET /v1/sync/push` →
   `405` + `Allow`; unknown path → `404`; duplicate `frameId` from the same sender → `409` and the
   queue is unchanged.
8. trailing-slash equivalence (`/v1/sync/push` == `/v1/sync/push/`).
9. auth: with `RELAY_TOKEN` set, a missing/incorrect bearer → `401`; correct → `200`.
10. log hygiene: capture stdout during a push/pull and assert the `box` string never appears.
11. disk mode: with `RELAY_STATE_DIR`, push, restart the queue (re-open, index re-scan), pull, ack —
    the frame survives and the directory is empty afterwards.
12. lifecycle: `SIGTERM` exits 0 and flushes; an oversized body does not crash the process.

**Android (JVM, no Node needed):**

- `RelayQueuePolicyTest`: a **test-source-set** mirror of §4.4 (caps, TTL, lease/purge, rate window,
  pull limit) that loads the same numbers from `relay/contract/v1.json`, so the Android suite pins the
  server's policy without spawning a process. The mirror lives under
  `app/src/test/java/com/pairspace/app/` (test-only), not in `domain/`: shipping a copy of the
  server's policy in the APK would be dead code, and two shipped copies could drift.
- `RelayWireTest` (pure): `RelayFrames.seal`/`open` round-trip for roles A and B; a frame opened under
  the wrong direction key fails; a changed `to`/`frameId`/`from` fails the AAD; box version 2 fails;
  the exact JSON body strings for push/pull/ack/health equal the fixtures in `relay/contract/v1.json`.
- `RelayProviderContractTest`: a loopback `ServerSocket(0,1,127.0.0.1)` (the `HttpJsonContractTest`
  `OneShotServer` pattern) pins the method, path, `Authorization`, `Content-Type`, exact body, the
  error mapping for 401/409/413/429/5xx, and that **no request is made** when the relay is not
  configured. This test proves the app and the server agree on bytes without running Node.
- `relay/contract/v1.json` is read by both: the Node tests read it directly, the Kotlin test resolves
  it through the existing two-candidate probing pattern (`File("../../relay/contract/v1.json")` from
  the app module, `File("../relay/contract/v1.json")` when the working dir is `src`) and **fails
  loudly** if it is missing — no silent skip, no weakened pin.

### 4.9 Android client seam (additive, no permission, composes with F)

`pairing/RelayFrames.kt` is the only new code that touches the wire: it takes and returns opaque
`ByteArray` (`SyncWire` bytes in, sealed `box` out), so it composes with F's provider regardless of
which design lands first.

- `providers/RelayProvider.kt` (new, small): `isConfigured()` = `syncRelayEnabled &&
  relayBaseUrl.startsWith("https://") && relayBaseUrl.isNotBlank()`; `push(fromHex, toHex, frameId,
  exp, box)`, `pull(max, since)`, `ack(ids)`, `health()`; it never parses the box, maps status codes
  to the shared `Outcome.Err` vocabulary and never fabricates success.
- `providers/RemoteProviders.kt`: use F's additive `HttpJson.requestText(baseUrl, path, method,
  token, bodyText, timeoutMs)` — the prebuilt-body overload both designs need (the JVM suite cannot
  use `org.json` on the request path). **Coordination:** if F has already added it, E reuses it and
  touches nothing; only if F has not landed does E add the identical overload. Exactly one agent
  edits that file per landing.
- `data/SettingsStore.kt` (existing file, existing prefs file): `syncRelayEnabled` (default `false`),
  `syncRelayUrl` (blank), `syncRelayToken` (`TokenCipher` at rest, like `backendToken`). Default-off is
  a hard rule: a fresh install makes no relay request, and `isConfigured()` gates every call before a
  socket is opened.
- **Cursor:** `since` is an opaque per-recipient value. When E's v7 `peers` row has landed, the
  existing per-peer `(lamport, deviceId)` cursor (E §3.1) is the natural home and the relay cursor is
  derived from it; without it, `since: 0` (full pull) is correct and only costs bandwidth. No new
  table and no new column is required by this note.
- **Not** in this wave: the sync engine that decides *what* to seal (that is F's runtime /
  `B_SYNC_PAIRING.md` Phase 4). `RelayProvider` is a tested transport seam only, and no screenshot,
  menu entry or `PROJECT_INDEX` row claims two-device sync works.

---

## 5. Export / Delete-All registration

### 5.1 What this wave adds (and therefore must register)

| Artefact | Kind | Registered in |
|---|---|---|
| `filesDir/backup/` (staging, pre-restore, marker) | app-private directory tree | `App.wipeAllData()` — explicit `deleteRecursively()` |
| `cacheDir/backup/` (export/share scratch) | cache directory | `App.wipeAllData()` — explicit `deleteRecursively()` (the generic cache sweep stays too) |
| `pairspace_settings` keys `backup_last_export_at`, `backup_last_restore_at`, `sync_relay_enabled`, `sync_relay_url`, `sync_relay_token` | preferences (existing file) | covered by `SettingsStore.clearAll()`; excluded from the archive by the `BackupPrefs` allowlist; a static test pins the classification |
| `.features.backup.BackupActivity` | 1 private activity | manifest + `ManifestContractTest` |
| — | **no** new table, **no** new media directory, **no** new preferences file, **no** new Keystore alias, **no** new permission/ receiver/ service/ provider | asserted by `BackupContractTest` |

`Repositories.exportData()` is **unchanged** (33 keys): the encrypted backup is a separate artefact,
not a JSON key, and the existing unencrypted JSON export is documented as such.

### 5.2 `App.wipeAllData()` additions (exact lines, in the files block)

```kotlin
// v1.1: encrypted backup staging / pre-restore, and the export-share scratch.
File(filesDir, "backup").deleteRecursively()
File(cacheDir, "backup").deleteRecursively()
```

plus, before `repos.deleteAllLocalData()`:

```kotlin
// v1.1: stop an in-flight backup/restore before its files disappear under it.
runCatching { BackupController.cancel(this) }.onFailure { Logx.w("Wipe: could not stop the backup", it) }
runCatching { RestoreGuard.cancelInProgress(this) }.onFailure { Logx.w("Wipe: could not clear the restore marker", it) }
```

and `RestoreGuard.recover(this)` as the first statement of `App.onCreate` (after `instance = this`,
before `AppDb(...)` is constructed).

### 5.3 Behavioural guarantees the pins protect

1. Delete-all removes every staged copy, every pre-restore copy, the marker and the share scratch, so
   "delete everything" cannot leave a decryptable remnant behind (`RestoreGuard` also removes the
   marker, so the next start does not try to roll back into a wiped install).
2. The archive itself is the user's file: it is on a SAF destination or in `Downloads/` (ciphertext),
   outside the app sandbox; delete-all cannot and must not reach it — the UI says so before the wipe.
3. A wiped install has no `backup_last_*` preference left (`clearAll()`), so the Backup screen starts
   empty rather than claiming a backup exists.

### 5.4 Exact test pins to update

| Test | Change |
|---|---|
| `ManifestContractTest` | activity count **46 → 47**; `expectedActivities` += `features.backup.BackupActivity`; the KDoc sentence ("… 13 roadmap screens") gains "the backup screen"; the failure message "pinned exactly 46 activities" → 47. Permissions stay **10**, receivers **5**, services/providers **0**, exported components **1**. |
| `ExportDeleteContractTest` | add a `wipe deletes the backup staging and share scratch` test asserting the two literal lines of §5.2; keep version **6**, tables **34**, export keys **33**. |
| `BackupContractTest` *(new, static)* | `BackupActivity` declared `exported="false"`; `RestoreGuard.recover(this)` is called before `AppDb(` in `App.kt`; no second `getSharedPreferences(` in the new sources; no `KeyStore`/`Alias` string in the new sources; `TokenCipher.deleteKeys()` still lists exactly two aliases; the new strings exist; `BackupCopy` has a sentence for every `BackupError` code. |
| `Phase1SchemaContractTest` | **unchanged** — this wave adds no table/column; the test must stay green as a proof of that. |
| `NetworkPolicyTest`, `NoTrackingSdkTest` | **unchanged**. `relay/` is outside `src/main`, so the SDK scan does not see it; the new Kotlin files must still be free of the forbidden tokens. |
| `PROJECT_INDEX.md` | §1 gains two rows (Encrypted backup; LAN discovery + QR) and the relay row under a new "Operator components" note; §2 gains the backup invariants; §3 gains the one activity (47) and repeats "no new permission"; §4 test totals measured, never forecast; §6 keeps backup/discovery/relay **open** until shipped. |
| `AGENTS.md` | §5 test-count sentence updated to the measured totals. |
| `CHANGELOG.md` | one entry per landing batch, user-visible wording, no claim beyond what shipped. |
| `docs/LAN_PAIRING.md` | `## Open questions` item 1 (QR) and 2 (beacon) resolved by §2/§3; the note links to this document. |

---

## 6. Task breakdown for implementation agents C / D / E

Ownership is by **file**, not by feature, so no two agents edit one file. Waves: W1 is pure code with
no Android file touched (all three run in parallel); W2 is the Android layer (disjoint files); W3 is
the docs + full gate (single owner).

> **Letter naming.** C/D/E below are *this document's* three implementation batches. `F_SYNC_RUNTIME.md`
> §8.1 uses its own D/E mapping for its batch; the two are independent, and the rule that keeps them
> compatible is the one in the ordering list below — one file, one owner, across all three notes.
> Concretely: `App.kt` + `AndroidManifest.xml` → C (here); `SyncWire`/`LanSyncLink`/`SyncCoordinator`
> → F's D; `PairingActivity.kt` / `PairingCrypto.kt` → D (here); `RemoteProviders.kt` → F's D if it
> lands `HttpJson.requestText` first, else E (here).

### Agent C — `.pairspace` backup + restore (+ the only `App.kt`/manifest editor)

| # | Task | Files (owned exclusively) | Depends on |
|---|---|---|---|
| C1 | Pure format: header, chunk framing, KDF/HKDF/GCM, final tag, limits | `domain/backup/{BackupFormat,BackupCrypto}.kt` | — |
| C2 | Pure manifest + strict JSON + policy + field envelopes + paths + restore plan | `domain/backup/{MiniJson,BackupManifest,BackupPolicy,FieldEnvelope,BackupPaths,BackupFieldColumns,RestorePlan}.kt` | C1 |
| C3 | Pure archive writer/reader (streaming, single pass, constant memory) | `domain/backup/BackupArchive.kt` | C1, C2 |
| C4 | Pure tests | `BackupFormatTest`, `BackupCryptoTest`, `BackupManifestTest`, `BackupArchiveTest`, `BackupPolicyTest`, `FieldEnvelopeTest`, `BackupPathsTest`, `RestorePlanTest`, `BackupFieldColumnsTest`, `BackupPrefsTest` | C1–C3 |
| C5 | Android snapshot + strict field decryption + path rewrite | `data/BackupSnapshot.kt`, `core/FieldCipher.kt` (add `FieldValue`/`decryptFieldStrict`), `core/TokenCipher.kt` (add `decryptWithStrict`) | C4 |
| C6 | Controllers + SAF/MediaStore + restore guard + screen | `features/backup/{BackupController,RestoreController,BackupDocuments,BackupActivity}.kt`, `features/system/RestoreGuard.kt`, `features/beta/BetaStore.kt` (+`importAll`) | C5 |
| C7 | Registration + pins | `App.kt` (recover hook, cancel, two wipe lines), `AndroidManifest.xml` (+1 activity), `features/settings/SettingsActivity.kt` (Privacy row), `res/values/strings.xml`, `ManifestContractTest`, `ExportDeleteContractTest`, `BackupContractTest` | C6 |

C is the **only** editor of `App.kt`, `AndroidManifest.xml`, `ManifestContractTest` and
`ExportDeleteContractTest`. Its W1 (C1–C4) must land before the tree is handed to D/E's W2.

### Agent D — NSD discovery + pure QR (+ the only `PairingActivity.kt`/`PairingCrypto.kt` editor)

| # | Task | Files (owned exclusively) | Depends on |
|---|---|---|---|
| D1 | QR spec: capacity/block tables, GF(256), RS, format/version info, penalty, mask, matrix, encoder, payload | `domain/qr/*` | — |
| D2 | QR tests (capacity, format, RS syndromes, encoder, matrix, penalty, payload) | `Qr*Test.kt` | D1 |
| D3 | Pure discovery model: TXT parse, resolve queue, state machine, copy | `pairing/DiscoveryRecord.kt`, `DiscoveryRecordTest` | — |
| D4 | Additive fingerprint API | `pairing/PairingCrypto.kt` (`FINGERPRINT_LONG_BYTES`, `fingerprintLong`) | — (E's W2 depends on this) |
| D5 | Android: NsdManager wrapper + QR view + screen integration | `features/pairing/NsdDiscovery.kt`, `features/pairing/QrView.kt`, `features/pairing/PairingActivity.kt`, `res/values/strings.xml` (pairing strings) | D2, D3, D4 |
| D6 | Screen/static contract | `NsdDiscoveryContractTest`, `PairingScreenContractTest` (no new permission; lifecycle stop calls; service-type literal) | D5 |

D is the **only** editor of `PairingActivity.kt` and `PairingCrypto.kt`. D must not touch
`LanTransport.kt`, `FrameCodec.kt`, `PairingCode.kt` (their tests are frozen) and must not add a
manifest entry.

### Agent E — `relay/` + Android relay seam + docs + final gate

| # | Task | Files (owned exclusively) | Depends on |
|---|---|---|---|
| E1 | Internal spec: `relay/contract/v1.json` fixtures for push/pull/ack/health and error bodies | `relay/contract/v1.json` | — |
| E2 | Server: router, queue, TTL, lease/purge, caps, rate limits, auth, log hygiene, disk mirror | `relay/server.mjs` | E1 |
| E3 | Node contract suite | `relay/test/*.test.mjs` | E2 |
| E4 | Packaging + operator docs | `relay/Dockerfile`, `relay/.dockerignore`, `relay/README.md` | E2 |
| E5 | Pure box codec + tests | `pairing/RelayFrames.kt`, `RelayWireTest` | D4 |
| E6 | Client seam: relay provider + settings keys (reuse F's `HttpJson.requestText` when it exists) | `providers/RelayProvider.kt`, `providers/RemoteProviders.kt` *(only if F has not landed `requestText`)*, `data/SettingsStore.kt`, `RelayProviderContractTest` | E5 |
| E7 | Final gate + docs | `PROJECT_INDEX.md`, `AGENTS.md` §5, `CHANGELOG.md`, `docs/LAN_PAIRING.md`, this document's status banner | C7, D6, E6 |

E is the **only** editor of `data/SettingsStore.kt`, `providers/RelayProvider.kt` and the repo-root
`relay/` tree; `providers/RemoteProviders.kt` is shared with F's batch, so E writes it only when F's
`HttpJson.requestText` overload is not already in the tree. E6's settings keys must be added **before**
C4's `BackupPrefsTest` is finalized, so the key list is classified once; E advertises the exact key
names on the shared task board (or lands them with E1).

### Ordering and coordination rules

1. **W1 (parallel):** C1–C4, D1–D4, E1–E5. No Android file changes, so the existing 723-test suite
   runs unchanged on every branch; each agent adds only new test classes.
2. **W2 (parallel, disjoint files):** C5–C7, D5–D6, E6. `App.kt`/manifest belong to C;
   `PairingActivity.kt` to D; `RemoteProviders.kt`/`SettingsStore.kt` to E. No cross-edits.
3. **W3:** E7 runs the gate `clean assembleDebug testDebugUnitTest assembleRelease lintDebug` via
   `src/build.ps1`, updates the measured test totals and only then removes the "open" wording from
   `PROJECT_INDEX.md` §6 for the parts that actually shipped.
4. A batch that needs a file owned by another agent leaves the change to that agent; nothing is
   "just a one-liner" across an ownership boundary (that is how the wipe registry gets broken).
5. **Documentation is a single-owner artefact at the end.** `PROJECT_INDEX.md`, `AGENTS.md` §5,
   `CHANGELOG.md` and `docs/LAN_PAIRING.md` are edited by **one** integration batch after the other
   waves are merged — never by two parallel agents, and never before the suite has run, so the test
   totals written there are measured, not forecast.
6. Every W1 batch must leave the suite green with the *unchanged* pins; only C7
   (`ManifestContractTest` 46→47, the two wipe lines) and E7 (documented totals) move a pin, and each
   moves it to an exact value, never a range.

---

## 7. Open questions (kept open on purpose)

1. **Partial restore** ("restore only photos") is not designed: the archive is a whole-install
   snapshot, and the manifest plumbing is there for a later per-entry restore.
2. **Two-device sync over the relay** is not shipped by this wave: the box format, the provider and
   the server exist; the engine that decides which events to seal is `B_SYNC_PAIRING.md` Phase 4.
3. **Passphrase change/re-wrap** (re-sealing an existing archive under a new passphrase) is a simple
   stream re-encrypt but has no UI in this wave; the archive format does not depend on it (the salt,
   nonce prefix and iterations are all per file).
4. **Multi-peer** stays out: the relay addresses one fingerprint at a time and `peers` is still the
   v7 work; nothing here widens the single-peer assumption.
5. **mDNS on client-isolated APs** cannot be fixed in the app; discovery is a convenience and the
   manual code plus the QR are the guaranteed paths.

### 7.1 Reconciliation with the drafts that exist while this note is being written

This note was written against `feat/v1-1-power-upgrades` at `ae93c54`. While it was being written,
uncommitted implementation drafts appeared in the tree (`domain/QrMatrix.kt`,
`domain/BackupArchive.kt`, `domain/RelayQueue.kt`, `pairing/PairingQrPayload.kt`, `domain/Json.kt`).
They are not referenced as shipped, and the constants below **differ from this design**. The rule for
the first implementation commit is: pick one value, pin it in a test, and update this section in the
same change — a silent divergence is the failure mode, not the difference itself.

| Item | This design (normative here) | Observed in the draft | Decision required |
|---|---|---|---|
| Archive magic | 5-byte binary `PSBK1` | text `PAIRSPACE-BACKUP` | one magic; the brief for this note specifies `PSBK1` |
| KDF iterations | `600_000` (reader accepts `100_000..2_000_000`) | `120_000` | raise to the design value; a 120k archive stays readable via the header range |
| Salt | 32 bytes | 16 bytes | 32; the field is length-prefixed either way |
| Chunk size | 1 MiB | 64 KiB | either is legal (`64 KiB..4 MiB` on read); 1 MiB reduces per-chunk overhead |
| Manifest cap | 1 MiB | 4 MiB | 1 MiB is enough for 1,500 entries; keep the tighter cap |
| Minimum passphrase | 12 code points, NFC | 8 | 12 + NFC (§1.7); the policy is the security control |
| QR API | `QrMatrix.encode(text, ecc): BooleanMatrix?` + `finders/timing/alignment` | `encodeText(...): QrCode?` with `isDark(x,y)` | keep both names in one object (`encode` delegates to `encodeText`) so neither the brief nor the draft breaks |
| JSON | `MiniJson` (backup) + one shared `domain/Json.kt` | a shared `Json.kt` exists | one strict codec shared by backup and relay; delete the duplicate rather than keeping two parsers |
| Relay language | one Node-stdlib file (`relay/server.mjs`), `node --test` | a Kotlin model mirrors a Python-stdlib server | both satisfy "stdlib only, nothing to install"; ship **one** server. The wire contract (§4.2) is the authority, not the language |
| Relay limits | 61,472 B box, pull ≤ 4, 64 frames/1 MiB per recipient, push 30/min | 256 KiB frame, pull ≤ 32, 64 frames/4 MiB, 120/min | one number set, in `relay/contract/v1.json`; the Kotlin policy mirror loads the same file so a change is one edit |
| Queue policy mirror | test source set only (`RelayQueuePolicyTest`) | `domain/RelayQueueModel.kt` (shipped) | keep the mirror **out of the APK**: a shipped copy is dead code and a second place to drift |

The QR draft's ECC-M/version-1..10/quiet-zone-4 shape already matches §3, so only the entry-point
name and the return type need reconciling.

---

## 8. Implementation status (1.1.0) — decisions taken

This note was implemented as designed; where §7.1 left a choice, the shipped value is:

| Item | Shipped decision | Pinned by |
|---|---|---|
| Archive magic / header | 5-byte `PSBK1`, 103-byte header, HMAC header tag as the passphrase check | `BackupFormatTest` |
| KDF / salt / chunk size | PBKDF2-HMAC-SHA256 600 000 iterations, 32-byte salt, 8-byte nonce prefix, 1 MiB chunks | `BackupFormatTest`, `BackupArchiveTest` |
| Manifest | strict hand-written JSON via the shared `domain/Json.kt` | `BackupFormatTest` |
| Portable field envelope | `benc:v1:<nonce>:<ct>` with AAD `benc:v1\|table\|column`; export aborts on `field_key_lost` | `BackupArchiveTest`, `BackupContractTest` |
| JSON codec | one shared `domain/Json.kt` (no duplicate MiniJson) | `BackupFormatTest` |
| QR API | one object with `QrMatrix.encode`/`encodeText`; `QrPayload` carries `pairspace://pair/1?c&e&f` | `QrMatrixTest`, `QrPayloadTest` |
| Relay | one Node 20 stdlib file `relay/server.mjs`; limits in `relay/contract/v1.json` read by both suites; policy mirror lives only in the JVM test source set | `relay/test/*.test.mjs`, `RelayWireTest` |
| Manifest pins | +1 activity (`BackupActivity`) and +2 screens in the H note; final tree: 49 activities, 6 receivers, 1 provider, 10 permissions, 34 tables/keys, version 6 | `ManifestContractTest`, `ExportDeleteContractTest` |
