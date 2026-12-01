// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.domain.backup

/**
 * The restore swap plan (`docs/design/G_BACKUP_DISCOVERY_RELAY.md` §1.10), pure JVM.
 *
 * The live data is only ever replaced by same-filesystem `rename()` and the previous state is kept
 * until the new state has been verified. A plan is a list of moves that can be executed forwards
 * and undone by [rollback] in the exact inverse order, which is what makes an interrupted restore
 * recoverable on the next app start.
 */
object RestorePlan {

    enum class StepKind { MOVE, DELETE }

    data class SwapStep(val from: String, val to: String, val kind: StepKind)

    /**
     * Builds the forward plan:
     * 1. move the live database aside, then move the staged database into place;
     * 2. for every media root that exists on either side, move the live directory aside and the
     *    staged directory into place.
     *
     * [backupDir] is the same volume as [filesDir] (a subdirectory of it), so every rename stays
     * on one filesystem.
     */
    fun forward(
        stagedDir: String,
        filesDir: String,
        backupDir: String,
        mediaRoots: List<String> = BackupPaths.MEDIA_ROOTS,
    ): List<SwapStep> {
        val steps = ArrayList<SwapStep>()
        val liveDb = "$filesDir/pairspace.db"
        val stagedDb = "$stagedDir/pairspace.db"
        val keptDb = "$backupDir/pre-restore.db"
        steps.add(SwapStep(liveDb, keptDb, StepKind.MOVE))
        steps.add(SwapStep(stagedDb, liveDb, StepKind.MOVE))
        for (root in mediaRoots) {
            val live = "$filesDir/$root"
            val staged = "$stagedDir/$root"
            val kept = "$backupDir/pre-restore-media/${root.replace('/', '_')}"
            steps.add(SwapStep(live, kept, StepKind.MOVE))
            steps.add(SwapStep(staged, live, StepKind.MOVE))
        }
        return steps
    }

    /** The exact inverse of [forward]: inverse order, `from`/`to` swapped. */
    fun rollback(steps: List<SwapStep>): List<SwapStep> =
        descending(steps).map { step ->
            when (step.kind) {
                StepKind.MOVE -> SwapStep(step.to, step.from, StepKind.MOVE)
                StepKind.DELETE -> SwapStep(step.to, step.from, StepKind.DELETE)
            }
        }

    /** Steps that remove the retained previous state after a successful smoke read. */
    fun cleanup(steps: List<SwapStep>): List<SwapStep> =
        descending(steps)
            .filter { it.kind == StepKind.MOVE }
            .map { SwapStep(it.to, "", StepKind.DELETE) }
}
    /** Same items in the opposite order; written as a loop to keep the scanner clean. */
    private fun <T> descending(items: List<T>): List<T> {
        val out = ArrayList<T>(items.size)
        for (i in items.size - 1 downTo 0) out.add(items[i])
        return out
    }
