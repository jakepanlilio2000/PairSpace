// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.wrapped

import android.content.Context
import com.pairspace.app.App
import com.pairspace.app.core.TimeFmt
import com.pairspace.app.domain.WrappedExpense
import com.pairspace.app.domain.WrappedPoint
import com.pairspace.app.domain.WrappedSources
import com.pairspace.app.features.chores.ChoreStore
import com.pairspace.app.features.money.MoneyStore

/**
 * The only data bridge for Couple Wrapped (`docs/design/H_WIDGET_WRAPPED.md` §4.5).
 *
 * Screens never touch a DAO, and every source is independently guarded: a missing table, a damaged
 * `pairspace_beta` store or a decode error substitutes an empty list, so the pure engine always
 * receives a well-formed input. The money and chore stores are `Context`-bound singletons owned by
 * their screens, which is why this loader lives in the feature package rather than `Repositories`.
 */
class WrappedSourcesLoader(context: Context) {

    private val app = context.applicationContext as App
    private val money = MoneyStore(context)
    private val chores = ChoreStore(context)

    fun load(): WrappedSources = runCatching { build() }.getOrElse { WrappedSources() }

    private fun build(): WrappedSources = with(app.repos) {
        val checkIns = runCatching { checkIns.all(10_000) }.getOrDefault(emptyList())
        WrappedSources(
            anniversary = runCatching { currentCouple() }.getOrNull()?.anniversary,
            checkInDays = checkIns.map { it.date }.toSet(),
            places = runCatching { places.list() }.getOrDefault(emptyList()).map { it.name },
            points = runCatching { locations.history(5_000) }.getOrDefault(emptyList())
                .map { WrappedPoint(it.latitude, it.longitude, it.createdAt) },
            memoryDays = runCatching { memories.list(1_000) }.getOrDefault(emptyList()).map { it.date },
            storyDays = runCatching { stories.all() }.getOrDefault(emptyList()).map { TimeFmt.toDate(it.createdAt) },
            moods = checkIns.map { it.value },
            activities = runCatching { locations.activitiesById(5_000) }.getOrDefault(emptyMap()).values.toList(),
            expenses = runCatching { money.expenses() }.getOrDefault(emptyList())
                .map { WrappedExpense(it.currency, it.amountMinor, it.date) },
            choreWeeksDone = runCatching { chores.chores() }.getOrDefault(emptyList()).mapNotNull { it.lastDoneWeek },
            songDays = runCatching { songStore.all(2_000) }.getOrDefault(emptyList()).map { it.date },
            capsuleOpenedDays = runCatching { capsuleStore.all(1_000) }.getOrDefault(emptyList())
                .mapNotNull { it.openedAtMs?.let(TimeFmt::toDate) },
            albumPhotoDays = runCatching { albumStore.itemsByAlbum(2_000) }.getOrDefault(emptyMap())
                .values.flatten().mapNotNull { it.takenDay ?: TimeFmt.toDate(it.createdAt) },
        )
    }
}
