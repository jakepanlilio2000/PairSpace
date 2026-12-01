// SPDX-License-Identifier: Apache-2.0

package com.pairspace.app.pairing

/**
 * One append-only sync event exchanged between the two paired devices.
 *
 * [id] identifies the logical row, [deviceId] identifies where the write originated and
 * [lamport] is that device's logical clock. Deletes are events too: [deleted] marks a tombstone
 * whose payload is no longer shown but which still has to win against older content.
 */
data class SyncEvent(
    val id: String,
    val entity: String,
    val op: String,
    val payloadJson: String,
    val lamport: Long,
    val deviceId: String,
    val deleted: Boolean = false,
)

/** Two versions of the same row that the human has to look at. */
data class MergeConflict(val local: SyncEvent, val remote: SyncEvent) {
    /** The row the conflict is about. */
    val id: String get() = local.id
}

/**
 * What [SyncMerge.merge] decided: the remote events to apply and the rows that ended in two
 * versions.
 */
data class MergeResult(
    val applied: List<SyncEvent>,
    val conflicts: List<MergeConflict>,
) {
    /** True when at least one row has two competing versions. */
    val hasConflicts: Boolean get() = conflicts.isNotEmpty()

    /**
     * The local list with [applied] folded in.
     *
     * Applied events replace every local version of the same row (the losing versions are what
     * [conflicts] reports) and the result is ordered by row id, then by the merge order.
     */
    fun mergedInto(local: List<SyncEvent>): List<SyncEvent> {
        if (applied.isEmpty()) return local.toList()
        val appliedById = applied.groupBy { it.id }
        val merged = ArrayList<SyncEvent>(local.size + applied.size)
        for (event in local) {
            if (!appliedById.containsKey(event.id)) merged.add(event)
        }
        merged.addAll(applied)
        merged.sortWith(compareBy<SyncEvent> { it.id }.thenComparing(SyncMerge.ORDER))
        return merged
    }
}

/**
 * Pure last-writer-wins merge for the paired sync streams.
 *
 * Ordering is `(lamport, tombstone, deviceId)`:
 *  1. a higher [SyncEvent.lamport] wins;
 *  2. at the same lamport a tombstone ([SyncEvent.deleted]) beats live content, so a delete is
 *     never resurrected by a write it ties with - only a genuinely newer write (higher lamport)
 *     brings a row back;
 *  3. at the same lamport and the same deleted flag the lexicographically higher
 *     [SyncEvent.deviceId] wins, which makes the outcome identical on both devices no matter
 *     which direction the events travelled.
 *
 * Two live versions of the same row with the same lamport but different content are not
 * resolved silently: the deterministic winner by device id is applied *and* the pair is
 * reported through [MergeResult.conflicts] so the UI can show "two versions".
 *
 * Repeats are ignored by `(id, deviceId)`: replaying the same event, sending it twice in one
 * batch, or receiving something already in the local list is a no-op. Nothing here depends on
 * arrival order, so merging A into B and B into A converge on the same rows.
 */
object SyncMerge {

    /** The total order used by the merge: lamport, then tombstone, then device id. */
    val ORDER: Comparator<SyncEvent> = compareBy<SyncEvent> { it.lamport }
        .thenBy { it.deleted }
        .thenBy { it.deviceId }

    /** Negative when [a] is older than [b], zero when they are the same version. */
    fun compare(a: SyncEvent, b: SyncEvent): Int = ORDER.compare(a, b)

    /** True when both events describe exactly the same row state. */
    fun sameContent(a: SyncEvent, b: SyncEvent): Boolean =
        a.entity == b.entity &&
            a.op == b.op &&
            a.payloadJson == b.payloadJson &&
            a.deleted == b.deleted

    /** The merge of [remote] into [local]; the input lists are never modified. */
    fun merge(local: List<SyncEvent>, remote: List<SyncEvent>): MergeResult {
        val applied = ArrayList<SyncEvent>()
        val conflicts = ArrayList<MergeConflict>()
        val known = HashMap<String, SyncEvent>()
        val versionsById = HashMap<String, MutableList<SyncEvent>>()
        for (event in local) {
            if (known.put(keyOf(event), event) == null) {
                versionsById.getOrPut(event.id) { ArrayList() }.add(event)
            }
        }
        val batchKeys = HashSet<String>()
        for (event in remote) {
            val key = keyOf(event)
            if (!batchKeys.add(key)) continue
            if (known.containsKey(key)) continue // already have this exact (id, device) event
            val versions = versionsById[event.id]
            if (versions.isNullOrEmpty()) {
                applied.add(event)
                known[key] = event
                versionsById.getOrPut(event.id) { ArrayList() }.add(event)
                continue
            }
            val existing = versions.maxWithOrNull(ORDER) ?: continue
            if (event.lamport == existing.lamport &&
                !event.deleted &&
                !existing.deleted &&
                !sameContent(event, existing)
            ) {
                conflicts.add(MergeConflict(local = existing, remote = event))
            }
            if (ORDER.compare(event, existing) > 0) {
                applied.add(event)
                known[key] = event
                versionsById.getOrPut(event.id) { ArrayList() }.add(event)
            }
        }
        return MergeResult(applied = applied, conflicts = conflicts)
    }

    private fun keyOf(event: SyncEvent): String = event.id + '\u0000' + event.deviceId
}
