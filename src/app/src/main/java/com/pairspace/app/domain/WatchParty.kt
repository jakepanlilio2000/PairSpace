// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.domain

/**
 * F3 — watch party.
 *
 * Phase 1 is a local state machine plus an append-only event log: no network, no player. The
 * log shape (`id`, `partyId`, `seq`, `atMs`, `actorId`, `kind`, `positionMs`, `payload`) is
 * already `SyncEvent`-compatible so the pairing adapter can push `entity = "watch_event"` later
 * without a migration.
 */
enum class PartyState { IDLE, PLAYING, PAUSED, ENDED }

enum class PartyEventKind { CREATE, JOIN, PLAY, PAUSE, SEEK, REACTION, LEAVE, END }

/**
 * A watch night. [title] and [mediaRef] are user-authored text (encrypted at rest); the state
 * and positions are plain columns.
 */
data class Party(
    val id: String,
    val title: String,
    val mediaRef: String = "",
    val state: PartyState = PartyState.IDLE,
    val positionMs: Long = 0L,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
)

data class PartyEvent(
    val id: String,
    val partyId: String,
    val seq: Int,
    val atMs: Long,
    val actorId: String,
    val kind: PartyEventKind,
    val positionMs: Long = 0L,
    val payload: String = "",
)

object WatchParty {

    const val MAX_EVENTS = 500
    const val DRIFT_TOLERANCE_MS = 2_000L
    const val MAX_POSITION_MS = 12L * 60L * 60L * 1_000L

    /** The initial `IDLE` state of a freshly created party. */
    fun initial(partyId: String, atMs: Long): Party = Party(
        id = partyId,
        title = "",
        state = PartyState.IDLE,
        positionMs = 0L,
        createdAt = atMs,
        updatedAt = atMs,
    )

    /**
     * Total state transition. Unknown/foreign/backwards events are no-ops. `ENDED` absorbs every
     * kind except `CREATE` (which starts a fresh state); `SEEK` moves the position without
     * changing the state, and `REACTION`/`JOIN`/`LEAVE` never change it.
     */
    fun apply(party: Party, event: PartyEvent): Party {
        if (party.id != event.partyId) return party
        if (event.atMs < party.createdAt) return party
        if (party.state == PartyState.ENDED && event.kind != PartyEventKind.CREATE) return party
        val nextState = when (event.kind) {
            PartyEventKind.CREATE -> PartyState.IDLE
            PartyEventKind.PLAY ->
                if (party.state == PartyState.IDLE || party.state == PartyState.PAUSED) PartyState.PLAYING
                else party.state
            PartyEventKind.PAUSE ->
                if (party.state == PartyState.PLAYING) PartyState.PAUSED else party.state
            PartyEventKind.END -> PartyState.ENDED
            PartyEventKind.SEEK, PartyEventKind.REACTION, PartyEventKind.JOIN, PartyEventKind.LEAVE ->
                party.state
        }
        val position = when (event.kind) {
            PartyEventKind.CREATE -> 0L
            PartyEventKind.SEEK, PartyEventKind.PLAY, PartyEventKind.PAUSE, PartyEventKind.END ->
                event.positionMs.coerceIn(0L, MAX_POSITION_MS)
            else -> party.positionMs
        }
        return party.copy(
            state = nextState,
            positionMs = position,
            updatedAt = maxOf(party.updatedAt, event.atMs),
        )
    }

    /** Sorts by `(seq, actorId)` and drops duplicate `(seq, actorId)` pairs. */
    fun timeline(events: List<PartyEvent>): List<PartyEvent> =
        events.sortedWith(compareBy({ it.seq }, { it.actorId }))
            .distinctBy { it.seq to it.actorId }

    /** Folds a timeline onto the initial state; an empty log replays as [initial]. */
    fun replay(events: List<PartyEvent>): Party {
        val ordered = timeline(events)
        val first = ordered.firstOrNull() ?: return initial("", 0L)
        return ordered.fold(initial(first.partyId, maxOf(0L, first.atMs))) { party, event ->
            apply(party, event)
        }
    }

    /** PLAYING advances with the clock and clamps at [MAX_POSITION_MS]; any other state is fixed. */
    fun positionAt(party: Party, nowMs: Long): Long {
        val stored = party.positionMs.coerceIn(0L, MAX_POSITION_MS)
        if (party.state != PartyState.PLAYING) return stored
        val elapsed = (nowMs - party.updatedAt).coerceAtLeast(0L)
        return (stored + elapsed).coerceIn(0L, MAX_POSITION_MS)
    }

    /** Absolute distance between the local position and the peer's position. */
    fun driftMs(party: Party, nowMs: Long, peerPositionMs: Long): Long =
        kotlin.math.abs(positionAt(party, nowMs) - peerPositionMs.coerceIn(0L, MAX_POSITION_MS))

    /** At exactly [DRIFT_TOLERANCE_MS] the two devices are still considered in sync. */
    fun inSync(party: Party, nowMs: Long, peerPositionMs: Long): Boolean =
        driftMs(party, nowMs, peerPositionMs) <= DRIFT_TOLERANCE_MS

    fun stateLabel(state: PartyState): String = when (state) {
        PartyState.IDLE -> "Not started"
        PartyState.PLAYING -> "Playing"
        PartyState.PAUSED -> "Paused"
        PartyState.ENDED -> "Finished"
    }
}
