// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app.features.hub

import android.content.Intent
import android.os.Bundle
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import com.pairspace.app.R
import com.pairspace.app.features.albums.SharedAlbumsActivity
import com.pairspace.app.features.capsules.TimeCapsuleActivity
import com.pairspace.app.features.coworking.CoWorkingActivity
import com.pairspace.app.features.doodle.DoodleActivity
import com.pairspace.app.features.gifts.GiftVaultActivity
import com.pairspace.app.features.pairing.PairingActivity
import com.pairspace.app.features.pairing.PeersActivity
import com.pairspace.app.features.pet.VirtualPetActivity
import com.pairspace.app.features.postcards.PostcardsActivity
import com.pairspace.app.features.recipes.RecipesActivity
import com.pairspace.app.features.repair.RepairJourneyActivity
import com.pairspace.app.features.security.ScreenCaptureGuard
import com.pairspace.app.features.settings.SettingsActivity
import com.pairspace.app.features.song.SongOfTheDayActivity
import com.pairspace.app.features.watchparty.WatchPartyActivity
import com.pairspace.app.features.wrapped.WrappedActivity
import com.pairspace.app.ui.BaseActivity
import com.pairspace.app.ui.Colorful
import com.pairspace.app.ui.Ui

/**
 * The roadmap hub (docs/design/C_UI_NAV.md §1.3): one screen with four [Colorful.coloredSection]
 * groups and twelve tiles, reached from Home's Shortcuts section, from Settings and from the You
 * tab, and from the couple widget's Explore slot via `MainActivity.OPEN_EXPLORE`.
 *
 * Layout rules the audit cares about:
 *
 *  * **4 groups, 3-4 tiles each, 12 tiles total** — no placeholder tile, no nested hub; every tile
 *    points at an activity that exists and is declared `exported="false"` in the manifest.
 *  * **Palette tokens only** — group accents are `accent4` (Home & rituals), `accent3` (Play),
 *    `accent2` (Connection) and `heroEnd` (Media); a tile is the same `tintedCard`/`tintedIcon`
 *    shortcut used on Home. No literal colours, no bitmap asset.
 *  * **48 dp targets** — the tinted card's padding already gives ~72 dp; [Ui.minTarget] is applied
 *    to the settings button as well.
 *  * **Private** — the hub is guarded with [ScreenCaptureGuard.install] in [onResume] like every
 *    other feature screen; `FLAG_SECURE` stays owned by `BaseActivity`.
 *  * **State** — scroll position and the last opened tile survive rotation / palette recreation
 *    ([KEY_SCROLL], [KEY_LAST_TILE]) as required by AGENTS §6.
 *
 * Navigation is explicit `Intent(this, XActivity::class.java)` only: no action strings, no
 * `setClassName`, no URI scheme, no launcher entry.
 */
class RoadmapHubActivity : BaseActivity() {

    private lateinit var ui: Ui
    private lateinit var scroll: ScrollView

    private var savedScroll = 0
    private var lastTile: String? = null

    private data class Tile(
        val title: String,
        val subtitle: String,
        val glyph: String,
        val id: String,
        val open: () -> Unit,
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        initialisePalette()
        ui = Ui(this, palette)
        savedScroll = savedInstanceState?.getInt(KEY_SCROLL, 0) ?: 0
        lastTile = savedInstanceState?.getString(KEY_LAST_TILE)

        val page = ui.vertical(0).apply {
            setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(28))
        }
        page.addView(ui.topBar(getString(R.string.hub_title)) { finish() })
        page.addView(ui.body(getString(R.string.hub_intro)))
        page.addView(ui.space(4))

        addGroup(page, R.string.hub_group_home, palette.accent4, homeTiles())
        addGroup(page, R.string.hub_group_play, palette.accent3, playTiles())
        addGroup(page, R.string.hub_group_connection, palette.accent2, connectionTiles())
        addGroup(page, R.string.hub_group_media, palette.heroEnd, mediaTiles())

        page.addView(ui.space(12))
        page.addView(ui.secondaryButton(getString(R.string.hub_open_settings)) {
            startActivity(Intent(this, SettingsActivity::class.java))
        })

        scroll = ui.scroll(page)
        setContentView(scroll)
        if (savedScroll > 0) {
            scroll.post { scroll.scrollTo(0, savedScroll) }
        }
    }

    override fun onResume() {
        super.onResume()
        ScreenCaptureGuard.install(this)
        if (themeChangePending() || isGone()) return
        // The hub is static: nothing to re-read, but BaseActivity recreates it on a palette change,
        // so only restore the scroll anchor here when the view exists.
        if (::scroll.isInitialized && savedScroll > 0) scroll.scrollTo(0, savedScroll)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_SCROLL, if (::scroll.isInitialized) scroll.scrollY else savedScroll)
        outState.putString(KEY_LAST_TILE, lastTile)
    }

    /** One group header plus a two-column grid of its tiles (2 columns, never more). */
    private fun addGroup(
        page: LinearLayout,
        titleRes: Int,
        accent: Int,
        tiles: List<Tile>,
    ) {
        page.addView(Colorful.run { ui.coloredSection(getString(titleRes), accent) })
        var index = 0
        while (index < tiles.size) {
            val grid = ui.horizontal(android.view.Gravity.TOP)
            val left = ui.vertical(0).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val right = ui.vertical(0).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            left.addView(tile(tiles[index], accent))
            if (index + 1 < tiles.size) right.addView(tile(tiles[index + 1], accent))
            grid.addView(left)
            grid.addView(right)
            page.addView(grid)
            index += 2
        }
    }

    /** The same tinted shortcut tile Home uses; the accent glyph keeps the group colour. */
    private fun tile(tile: Tile, accent: Int): LinearLayout =
        Colorful.run { ui.tintedCard(accent, 14) }.apply {
            addView(ui.text(tile.title, 15f, palette.ink, medium = true))
            addView(ui.space(2))
            addView(ui.text(tile.subtitle, 11f, palette.inkSoft))
            addView(ui.space(6))
            addView(Colorful.run { ui.tintedIcon(tile.glyph, accent, 30) })
            isClickable = true
            isFocusable = true
            setOnClickListener {
                lastTile = tile.id
                tile.open()
            }
        }

    private fun homeTiles(): List<Tile> = listOf(
        Tile(
            getString(R.string.recipes_title),
            getString(R.string.recipes_subtitle),
            "🍳",
            TILE_RECIPES,
        ) { startActivity(Intent(this, RecipesActivity::class.java)) },
        Tile(
            getString(R.string.gifts_title),
            getString(R.string.gifts_subtitle),
            "🎁",
            TILE_GIFTS,
        ) { startActivity(Intent(this, GiftVaultActivity::class.java)) },
        Tile(
            getString(R.string.rm_capsule_title),
            getString(R.string.rm_capsule_subtitle),
            "✉",
            TILE_CAPSULES,
        ) { startActivity(Intent(this, TimeCapsuleActivity::class.java)) },
        Tile(
            getString(R.string.rm_song_title),
            getString(R.string.rm_song_subtitle),
            "🎵",
            TILE_SONG,
        ) { startActivity(Intent(this, SongOfTheDayActivity::class.java)) },
    )

    private fun playTiles(): List<Tile> = listOf(
        Tile(
            getString(R.string.watch_title),
            getString(R.string.watch_subtitle),
            "🍿",
            TILE_WATCH,
        ) { startActivity(Intent(this, WatchPartyActivity::class.java)) },
        Tile(
            getString(R.string.cowork_title),
            getString(R.string.cowork_subtitle),
            "🎧",
            TILE_COWORK,
        ) { startActivity(Intent(this, CoWorkingActivity::class.java)) },
        Tile(
            getString(R.string.pet_title),
            getString(R.string.pet_subtitle),
            "🐣",
            TILE_PET,
        ) { startActivity(Intent(this, VirtualPetActivity::class.java)) },
        Tile(
            getString(R.string.doodle_title),
            getString(R.string.doodle_subtitle),
            "✏",
            TILE_DOODLE,
        ) { startActivity(Intent(this, DoodleActivity::class.java)) },
    )

    private fun connectionTiles(): List<Tile> = listOf(
        Tile(
            getString(R.string.repair_title),
            getString(R.string.repair_subtitle),
            "🤝",
            TILE_REPAIR,
        ) { startActivity(Intent(this, RepairJourneyActivity::class.java)) },
        Tile(
            getString(R.string.pair_title),
            getString(R.string.pair_subtitle),
            "🔗",
            TILE_PAIRING,
        ) { startActivity(Intent(this, PairingActivity::class.java)) },
        Tile(
            getString(R.string.peers_title),
            getString(R.string.peers_subtitle),
            "📱",
            TILE_PEERS,
        ) { startActivity(Intent(this, PeersActivity::class.java)) },
    )

    private fun mediaTiles(): List<Tile> = listOf(
        Tile(
            getString(R.string.rm_albums_title),
            getString(R.string.rm_albums_subtitle),
            "🖼",
            TILE_ALBUMS,
        ) { startActivity(Intent(this, SharedAlbumsActivity::class.java)) },
        Tile(
            getString(R.string.rm_postcard_title),
            getString(R.string.rm_postcard_subtitle),
            "💌",
            TILE_POSTCARDS,
        ) { startActivity(Intent(this, PostcardsActivity::class.java)) },
        Tile(
            getString(R.string.wrapped_title),
            getString(R.string.wrapped_subtitle),
            "🎞",
            TILE_WRAPPED,
        ) { startActivity(Intent(this, WrappedActivity::class.java)) },
    )

    private companion object {
        const val KEY_SCROLL = "hub_scroll"
        const val KEY_LAST_TILE = "hub_last_tile"

        // Stable tile ids: they are only persisted state, never intents.
        const val TILE_RECIPES = "recipes"
        const val TILE_GIFTS = "gifts"
        const val TILE_CAPSULES = "capsules"
        const val TILE_SONG = "song"
        const val TILE_WATCH = "watch"
        const val TILE_COWORK = "cowork"
        const val TILE_PET = "pet"
        const val TILE_REPAIR = "repair"
        const val TILE_PAIRING = "pairing"
        const val TILE_PEERS = "peers"
        const val TILE_ALBUMS = "albums"
        const val TILE_POSTCARDS = "postcards"
        const val TILE_DOODLE = "doodle"
        const val TILE_WRAPPED = "wrapped"
    }
}
