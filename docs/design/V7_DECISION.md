# Decision: v7 sync storage shape

Status: decided 2026-12-01. Authoritative for all implementation agents.

Two designs proposed different v7 storage shapes:

- `E_V7_PERSISTENCE.md`: four tables — `peers`, `peer_watermarks` (PK `(peer_id, entity)`),
  `peer_replay` (PK `(peer_id, direction)`), `sync_events` (`event_id UNIQUE`, `applied_at`).
- `F_SYNC_RUNTIME.md`: two tables — `peers` with cursor columns plus `sync_events`
  (PK `(id, device_id)`), exporting `syncEvents`.

## Decision

Adopt **E's four-table shape**. Reasons:

1. **Per-entity watermarks** allow partial domain sync and per-entity retry; a single cursor
   per peer forces a full replay when any entity lags.
2. **Replay state per direction** with a session tag is the only shape that survives a
   restart meaningfully (`ReplayWindow.snapshot()/restore()`), and it cannot be derived from a
   single `peers` row without overloading it.
3. **`event_id UNIQUE`** gives idempotency at the storage layer instead of trusting callers.
4. Export can stay narrow: `peers` (public key + status, never `keys_wrapped`) and
   `syncWatermarks`; `sync_events`/`peer_replay` remain internal, joining the existing
   documented `outbox` exclusion. Total export keys 33 → 35, `TABLES` 34 → 38, `VERSION` 7.

## Consequence for the runtime design

F keeps its runtime semantics and stores through E's tables:

- one lamport tick per applied row (F §1.2), never two rows per event;
- no payload text in logs (both docs agree);
- `SyncCursor(lamport, deviceId)` is the **composed view** over `peer_watermarks` rows, not a
  separate table: `SyncStore` is implemented by E's `DbSyncLedger` adapter (E §0.4), with no
  DDL change;
- pull/push pages continue to be ack-gated; the watermark row is advanced in the same
  `BEGIN IMMEDIATE` transaction that applies the page (`commitPage`).

No implementation agent may add the two-table variant. If a runtime requirement genuinely
cannot be met by the adapter, raise it before writing DDL.

## Accepted from F

- hardware/lifecycle rules (foreground-only, app-lock matrix, socket teardown ordering);
- real-time Watch Party / Co-Working event loop and truthful badge states;
- HTTPS envelope and relay-facing `/v1/sync/*` contract (relay milestone depends on it).
