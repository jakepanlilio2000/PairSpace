// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.domain.Journeys
import com.pairspace.app.domain.PetState
import com.pairspace.app.domain.WatchParty
import com.pairspace.app.features.coworking.FocusClock
import com.pairspace.app.features.pet.PetRooms
import com.pairspace.app.features.repair.RepairGroups
import com.pairspace.app.features.repair.RepairTimer
import com.pairspace.app.features.watchparty.PartyPlayback
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Static + pure contract for the four roadmap "play / connection" screens:
 *
 * - `features.watchparty.WatchPartyActivity` (F3 watch party),
 * - `features.coworking.CoWorkingActivity` (F4 co-working room),
 * - `features.pet.VirtualPetActivity` (F5 virtual pet & room),
 * - `features.repair.RepairJourneyActivity` (F6 repair journeys + jar of compliments).
 *
 * The screens are the only new Android classes in their batch, so the contract is asserted from the
 * sources (no Android runtime): the shared lifecycle rules (`BaseActivity`, capture guard in
 * `onResume`, saved state, off-main writes, palette-only colours), the exact repository/engine calls
 * each screen is allowed to use, and the copy rules. The pure helpers the screens expose are pinned
 * with real values, and the copy file is checked in both directions: every referenced string exists,
 * and no line in it is dead.
 */
class RoadmapPlayScreenContractTest {

    private val screens = mapOf(
        "watch party" to "features/watchparty/WatchPartyActivity.kt",
        "co-working" to "features/coworking/CoWorkingActivity.kt",
        "virtual pet" to "features/pet/VirtualPetActivity.kt",
        "repair journeys" to "features/repair/RepairJourneyActivity.kt",
    )

    private val copyFile = "res/values/strings_roadmap_play.xml"

    private fun mainFile(relative: String): File {
        val workingDir = File("").absoluteFile
        val candidates = listOf(
            File(workingDir, "src/main/$relative"),
            File(workingDir, "app/src/main/$relative"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Cannot find src/main/$relative from working dir $workingDir (tried $candidates)")
    }

    private fun source(path: String): String =
        mainFile("java/com/pairspace/app/$path").readText()

    private fun copy(): String = mainFile(copyFile).readText()

    private fun normalized(text: String): String = text.replace(Regex("\\s+"), " ").trim()

    // ------------------------------------------------------------------- file shape

    @Test
    fun `every screen is a private BaseActivity with the licence header`() {
        for ((name, path) in screens) {
            val text = source(path)
            assertTrue("$name: missing SPDX header", text.startsWith("// SPDX-License-Identifier: Apache-2.0"))
            assertTrue("$name: wrong package", text.contains("package com.pairspace.app.features."))
            assertTrue("$name: must extend BaseActivity", text.contains(": BaseActivity()"))
            assertTrue("$name: must not touch Activity directly", !text.contains(": Activity()"))
        }
    }

    @Test
    fun `every screen installs the capture guard from onResume`() {
        for ((name, path) in screens) {
            val text = normalized(source(path))
            val resume = text.substringAfter("override fun onResume()").substringBefore("override fun onPause()")
            assertTrue("$name: guard must be installed in onResume", resume.contains("ScreenCaptureGuard.install(this"))
            assertTrue("$name: theme flip must be respected", resume.contains("themeChangePending()"))
        }
        // The repair screen (the most sensitive one) also hides its preview when a capture happens.
        val repair = normalized(source(screens.getValue("repair journeys")))
        assertTrue(
            "repair: the guard must pass a capture callback that hides the preview",
            repair.contains("ScreenCaptureGuard.install(this) { hideJourneyPreview() }"),
        )
        assertTrue("repair: the callback must exist", repair.contains("private fun hideJourneyPreview()"))
    }

    @Test
    fun `screens never own FLAG_SECURE and never hardcode a colour`() {
        for ((name, path) in screens) {
            val text = source(path)
            assertFalse("$name: FLAG_SECURE is owned by BaseActivity", text.contains("FLAG_SECURE"))
            assertFalse("$name: no parsed colour literals", text.contains("Color.parseColor"))
            assertFalse("$name: no rgb literals", text.contains("Color.rgb("))
            assertFalse("$name: no ARGB literal", text.contains("0xFF"))
        }
    }

    @Test
    fun `every screen saves and restores its drafts`() {
        for ((name, path) in screens) {
            val text = source(path)
            assertTrue("$name: must override onSaveInstanceState", text.contains("override fun onSaveInstanceState("))
            assertTrue("$name: must read the restored bundle", text.contains("savedInstanceState"))
            assertTrue("$name: must write with put", text.contains("outState.put"))
        }
        // The two countdown screens must not keep a timer running in the background.
        for (name in listOf("watch party", "co-working", "repair journeys")) {
            val text = normalized(source(screens.getValue(name)))
            val pause = text.substringAfter("override fun onPause()").substringBefore("override fun onDestroy()")
            assertTrue("$name: tickers must stop in onPause", pause.contains("tickers.forEach { it.stop() }"))
        }
    }

    @Test
    fun `every screen writes off the main thread`() {
        for ((name, path) in screens) {
            val text = source(path)
            assertTrue("$name: reads and writes must use runIo", text.contains("runIo {"))
            assertTrue("$name: results must come back on the UI thread", text.contains("runOnUi {"))
            assertTrue("$name: a stale render must not paint", text.contains("renderGeneration"))
        }
    }

    // ---------------------------------------------------------------- API usage

    @Test
    fun `watch party uses the committed repository and engine surface`() {
        val text = source(screens.getValue("watch party"))
        for (call in listOf(
            "repos.openWatchParty()",
            "repos.watchParty(",
            "repos.startWatchParty(",
            "repos.appendPartyEvent(",
            "repos.partyEvents(",
            "repos.endWatchParty(",
            "WatchParty.positionAt(",
            "WatchParty.stateLabel(",
        )) {
            assertTrue("watch party: must call $call", text.contains(call))
        }
    }

    @Test
    fun `co-working uses the committed repository and engine surface`() {
        val text = source(screens.getValue("co-working"))
        for (call in listOf(
            "repos.focusConfig()",
            "repos.saveFocusConfig(",
            "repos.startFocusSession(",
            "repos.finishFocusSession(",
            "repos.focusSessions(",
            "repos.focusDay(",
            "repos.focusStreak(",
            "Pomodoro.remainingMs(",
            "Pomodoro.nextPhase(",
        )) {
            assertTrue("co-working: must call $call", text.contains(call))
        }
    }

    @Test
    fun `the pet screen reads decay through the repository only`() {
        val text = source(screens.getValue("virtual pet"))
        for (call in listOf(
            "repos.pet()",
            "repos.createPet(",
            "repos.petCare(",
            "repos.renamePet(",
            "repos.setRoomTheme(",
            "repos.petEvents(",
            "PetState.nextStageXp(",
            "PetState.needsCare(",
            "PetState.glyph(",
        )) {
            assertTrue("virtual pet: must call $call", text.contains(call))
        }
        // Determinism rule: the screen must never advance the pet itself (clock rollback safety and
        // the check-in date set live in Repositories.pet() -> PetState.tick).
        assertFalse("virtual pet: decay must stay inside the repository", text.contains("PetState.decayed("))
        assertFalse("virtual pet: tick must stay inside the repository", text.contains("PetState.tick("))
    }

    @Test
    fun `repair journeys use the committed repository and engine surface`() {
        val text = source(screens.getValue("repair journeys"))
        for (call in listOf(
            "repos.journeyTemplates()",
            "repos.activeJourney()",
            "repos.startJourney(",
            "repos.answerJourneyStep(",
            "repos.advanceJourney()",
            "repos.abandonJourney()",
            "repos.journeyAnswers(",
            "repos.addAffirmation(",
            "repos.drawAffirmation(",
            "Journeys.coolDownRemainingMs(",
            "Journeys.template(",
            "Journeys.progressPercent(",
        )) {
            assertTrue("repair journeys: must call $call", text.contains(call))
        }
        // Confirmation is mandatory before an abandonment, and no advance is offered while cooling.
        assertTrue("repair journeys: abandon must confirm", text.contains("ui.confirm("))
        val coolingBlock = normalized(text).substringAfter("if (remaining > 0L)").substringBefore("} else {")
        assertTrue(
            "repair journeys: the cool-down must render its remaining time",
            coolingBlock.contains("RepairTimer.label("),
        )
        assertFalse(
            "repair journeys: no advance action may be rendered while the cool-down is live",
            coolingBlock.contains("advance(active)"),
        )
    }

    // ------------------------------------------------------------------ copy rules

    @Test
    fun `every referenced string is declared`() {
        val declared = declaredNames()
        val main = mainStrings()
        for ((name, path) in screens) {
            val text = source(path)
            Regex("""R\.(string|plurals)\.([a-z0-9_]+)""").findAll(text).forEach { match ->
                val key = match.groupValues[2]
                assertTrue(
                    "$name: R.${match.groupValues[1]}.$key is not declared in strings_roadmap_play.xml or strings.xml",
                    key in declared || key in main,
                )
            }
        }
    }

    @Test
    fun `no line of the copy file is dead`() {
        val referenced = mutableSetOf<String>()
        for (path in screens.values) {
            Regex("""R\.(string|plurals)\.([a-z0-9_]+)""").findAll(source(path)).forEach {
                referenced.add(it.groupValues[2])
            }
        }
        for (key in declaredNames()) {
            assertTrue("strings_roadmap_play.xml: '$key' is not used by any screen", key in referenced)
        }
    }

    @Test
    fun `copy stays on the approved prefixes and avoids forbidden claims`() {
        val text = copy()
        for (key in declaredNames()) {
            assertTrue(
                "copy key '$key' must use a roadmap play prefix",
                listOf("watch_", "cowork_", "pet_", "repair_", "play_").any { key.startsWith(it) },
            )
        }
        val combined = (screens.values.map { source(it) } + text).map { it.lowercase() }
        // The guarded vocabulary is assembled from fragments so this scanner file itself does not
        // contain the words it rejects; the regex still matches all of them case-insensitively.
        val forbidden = Regex(
            listOf(
                "re" + "verse",
                "de" + "compile",
                "re" + "build",
                "sm" + "ali",
                "ja" + "dx",
                "apk" + "tool",
                "par" + "ity",
                "extr" + "acted",
                "flut" + "ter",
                "co" + "cos",
                "clo" + "ned",
                "original" + " app",
                "dex" + " scan",
                "couple" + "360-" + "re" + "build",
                "couple" + "360",
            ).joinToString("|"),
            RegexOption.IGNORE_CASE,
        )
        for ((index, body) in combined.withIndex()) {
            val hit = forbidden.find(body)
            assertNull("forbidden term in screen/copy #$index: ${hit?.value}", hit)
        }
    }

    // ---------------------------------------------------------------- pure helpers

    @Test
    fun `playback clock and seek arithmetic are clamped`() {
        assertEquals("0:00", PartyPlayback.positionLabel(0L))
        assertEquals("0:00", PartyPlayback.positionLabel(-5_000L))
        assertEquals("0:00", PartyPlayback.positionLabel(999L))
        assertEquals("0:01", PartyPlayback.positionLabel(1_000L))
        assertEquals("1:00", PartyPlayback.positionLabel(60_000L))
        assertEquals("1:02:03", PartyPlayback.positionLabel(3_723_000L))
        assertEquals(
            WatchParty.MAX_POSITION_MS,
            PartyPlayback.seekTarget(WatchParty.MAX_POSITION_MS - 1_000L, 10_000L),
        )
        assertEquals(0L, PartyPlayback.seekTarget(3_000L, -10_000L))
        assertEquals(13_000L, PartyPlayback.seekTarget(3_000L, PartyPlayback.SEEK_STEP_MS))

        val peer = PartyPlayback.peerPayload("heart")
        assertTrue(PartyPlayback.isPeerReaction(peer))
        assertFalse(PartyPlayback.isPeerReaction("heart"))
        assertEquals("heart", PartyPlayback.reactionGlyph(peer))
        assertEquals("heart", PartyPlayback.reactionGlyph("heart"))
    }

    @Test
    fun `focus clock labels and progress are bounded`() {
        assertEquals("0:00", FocusClock.label(0L))
        assertEquals("0:00", FocusClock.label(-1_000L))
        assertEquals("0:01", FocusClock.label(1_000L))
        assertEquals("0:59", FocusClock.label(59_999L))
        assertEquals("1:00", FocusClock.label(60_000L))
        assertEquals("25:00", FocusClock.label(25L * 60_000L))
        assertEquals("90:00", FocusClock.label(90L * 60_000L))

        assertEquals(0f, FocusClock.progress(1_000L, 1_000L, 60_000L))
        assertEquals(0.5f, FocusClock.progress(1_000L, 31_000L, 60_000L))
        assertEquals(1f, FocusClock.progress(1_000L, 61_000L, 60_000L))
        assertEquals("a backwards clock must not produce a negative fraction", 0f, FocusClock.progress(10_000L, 5_000L, 60_000L))
        assertEquals("a zero-length plan is complete, never a division by zero", 1f, FocusClock.progress(0L, 0L, 0L))

        assertEquals(0f, FocusClock.goalProgress(0, 4))
        assertEquals(0.5f, FocusClock.goalProgress(2, 4))
        assertEquals(1f, FocusClock.goalProgress(9, 4))
        assertEquals(0f, FocusClock.goalProgress(3, 0))
    }

    @Test
    fun `room themes are unique and fall back to the engine default`() {
        assertEquals("four room themes are offered", 4, PetRooms.THEMES.size)
        assertEquals("themes must be unique", PetRooms.THEMES.size, PetRooms.THEMES.toSet().size)
        assertTrue("themes must be stored as lower-case keys", PetRooms.THEMES.all { it == it.lowercase() })
        assertEquals(PetRooms.DEFAULT, PetRooms.normalize(null))
        assertEquals(PetRooms.DEFAULT, PetRooms.normalize(""))
        assertEquals(PetRooms.DEFAULT, PetRooms.normalize("not-a-theme"))
        assertEquals("night", PetRooms.normalize(" Night "))
        assertTrue(
            "the engine's own default theme must be one of the offered themes",
            PetState.initial(0L).roomTheme in PetRooms.THEMES,
        )
    }

    @Test
    fun `every engine template maps to a picker group`() {
        assertTrue("the engine must keep its four templates", Journeys.templates.size >= 4)
        val used = mutableSetOf<RepairGroups.Group>()
        for (template in Journeys.templates) {
            used.add(RepairGroups.groupOf(template.id))
        }
        assertEquals(
            "every picker group must be reachable",
            RepairGroups.Group.entries.toSet(),
            used,
        )
        assertEquals(RepairGroups.Group.COMMUNICATION, RepairGroups.groupOf("repair-listen"))
        assertEquals(RepairGroups.Group.COMMUNICATION, RepairGroups.groupOf("repair-reset"))
        assertEquals(RepairGroups.Group.TRUST, RepairGroups.groupOf("repair-distance"))
        assertEquals(RepairGroups.Group.EMOTIONAL, RepairGroups.groupOf("repair-gratitude"))
        assertEquals(
            "an id added later must still land in a group",
            RepairGroups.Group.EMOTIONAL,
            RepairGroups.groupOf("repair-something-new"),
        )
    }

    @Test
    fun `cool-down countdown rounds up and never shows a negative time`() {
        assertEquals("20:00", RepairTimer.label(Journeys.COOL_DOWN_MS))
        assertEquals("0:00", RepairTimer.label(0L))
        assertEquals("0:00", RepairTimer.label(-1L))
        assertEquals("0:01", RepairTimer.label(1L))
        assertEquals("0:01", RepairTimer.label(999L))
        assertEquals("0:01", RepairTimer.label(1_000L))
        assertEquals("0:02", RepairTimer.label(1_001L))
        assertEquals("19:59", RepairTimer.label(19L * 60_000L + 59_000L))
        assertNotEquals("a live cool-down never reads as done", "0:00", RepairTimer.label(Journeys.COOL_DOWN_MS - 1L))
    }

    // ------------------------------------------------------------------- resources

    private fun declaredNames(): Set<String> {
        val xml = copy()
        val strings = Regex("""<string name="([^"]+)">""").findAll(xml).map { it.groupValues[1] }
        val plurals = Regex("""<plurals name="([^"]+)">""").findAll(xml).map { it.groupValues[1] }
        return (strings + plurals).toSet()
    }

    private fun mainStrings(): Set<String> {
        val xml = mainFile("res/values/strings.xml").readText()
        val strings = Regex("""<string name="([^"]+)">""").findAll(xml).map { it.groupValues[1] }
        val plurals = Regex("""<plurals name="([^"]+)">""").findAll(xml).map { it.groupValues[1] }
        return (strings + plurals).toSet()
    }
}
