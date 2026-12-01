// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Static contract for the two widget providers' deep-link request codes (widget/map commit
 * `9c94ae2`, audit gap 3: "two widgets used to share request code 0").
 *
 * There is no pure helper to execute (the providers are Android `AppWidgetProvider`s), so the
 * documented request-code namespace is asserted from the sources:
 *
 * - one formula, identical in both providers: `widgetId * SLOTS_PER_WIDGET + PROVIDER_SLOT_OFFSET
 *   + slot`, with `SLOTS_PER_WIDGET = 16`, the couple provider owning `offset = 0` and the days
 *   provider `offset = 8`;
 * - every `SLOT_*` constant of the couple provider lands in 0..7 and every days slot inside
 *   8..15, so the same `appWidgetId` can never alias across the two providers;
 * - the formula is injective per widget id, so instance `n` and `n+1` never collide either;
 * - every `PendingIntent` is immutable (no mutable deep link a foreign app could fill in), and an
 *   immutable flag is required on the `FLAG_NO_CREATE` cancellation lookups too;
 * - intents target components structurally (`X::class.java`), never by a raw component/class
 *   string, and each provider routes its codes through the shared `requestCode(...)` helper.
 *
 * Static/file-reading test: no Android imports, no runtime needed.
 */
class WidgetRouteContractTest {

    private val widgetDir = "java/com/pairspace/app/features/widget"

    private val coupleSource: String by lazy { source("CoupleWidgetProvider.kt") }
    private val daysSource: String by lazy { source("DaysTogetherWidgetProvider.kt") }

    private fun mainFile(relative: String): File {
        val workingDir = File("").absoluteFile
        val candidates = listOf(
            File(workingDir, "src/main/$relative"),
            File(workingDir, "app/src/main/$relative"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Cannot find src/main/$relative from working dir $workingDir (tried $candidates)")
    }

    private fun source(name: String): String = mainFile("$widgetDir/$name").readText()

    private fun constInt(source: String, name: String): Int =
        Regex("""const val $name = (\d+)""").find(source)?.groupValues?.get(1)?.toInt()
            ?: error("constant $name not found in the widget provider")

    /** Every `SLOT_*` request-code constant of a provider: name -> value. */
    private fun slots(source: String): Map<String, Int> =
        Regex("""const val (SLOT_[A-Z_]+) = (\d+)""").findAll(source)
            .associate { it.groupValues[1] to it.groupValues[2].toInt() }

    /** Text of each `marker(...)` call up to its closing argument list at the same indent. */
    private fun callBlocks(source: String, marker: String): List<String> {
        val blocks = mutableListOf<String>()
        var index = source.indexOf(marker)
        while (index >= 0) {
            val close = source.indexOf("\n        )", index)
            val end = if (close >= 0) close + 9 else minOf(source.length, index + 400)
            blocks.add(source.substring(index, end))
            index = source.indexOf(marker, index + marker.length)
        }
        return blocks
    }

    private fun requestCodeFormula(source: String): String? =
        Regex("""widgetId\s*\*\s*SLOTS_PER_WIDGET\s*\+\s*PROVIDER_SLOT_OFFSET\s*\+\s*slot""")
            .find(source)
            ?.value

    // ------------------------------------------------------------------ shared formula

    @Test
    fun `both providers share the documented request code formula`() {
        assertEquals(
            "the couple provider must compute its codes with the shared formula",
            1,
            Regex("""widgetId\s*\*\s*SLOTS_PER_WIDGET\s*\+\s*PROVIDER_SLOT_OFFSET\s*\+\s*slot""")
                .findAll(coupleSource).count(),
        )
        assertEquals(
            "the days provider must compute its codes with the shared formula",
            1,
            Regex("""widgetId\s*\*\s*SLOTS_PER_WIDGET\s*\+\s*PROVIDER_SLOT_OFFSET\s*\+\s*slot""")
                .findAll(daysSource).count(),
        )
        assertEquals(
            "both providers must use the same code arithmetic",
            requestCodeFormula(coupleSource),
            requestCodeFormula(daysSource),
        )
    }

    @Test
    fun `the sixteen code block is split into two provider halves`() {
        assertEquals("each widget id owns a block of 16 codes", 16, constInt(coupleSource, "SLOTS_PER_WIDGET"))
        assertEquals(16, constInt(daysSource, "SLOTS_PER_WIDGET"))
        assertEquals(
            "the couple provider owns the first half",
            0,
            constInt(coupleSource, "PROVIDER_SLOT_OFFSET"),
        )
        assertEquals(
            "the days provider owns the second half",
            8,
            constInt(daysSource, "PROVIDER_SLOT_OFFSET"),
        )
        assertNotEquals(
            "two exported receivers must never share a request-code offset",
            constInt(coupleSource, "PROVIDER_SLOT_OFFSET"),
            constInt(daysSource, "PROVIDER_SLOT_OFFSET"),
        )
    }

    @Test
    fun `every slot constant stays inside its provider half`() {
        val couple = constInt(coupleSource, "PROVIDER_SLOT_OFFSET")
        val days = constInt(daysSource, "PROVIDER_SLOT_OFFSET")
        val slotsPerWidget = constInt(coupleSource, "SLOTS_PER_WIDGET")

        val coupleSlots = slots(coupleSource)
        val daysSlots = slots(daysSource)
        assertTrue("the couple provider must declare its zone slots", coupleSlots.size >= 7)
        assertTrue("the days provider must declare its zone slots", daysSlots.size >= 2)

        for ((name, slot) in coupleSlots) {
            assertTrue("$name must own codes $couple..${couple + 7}, was $slot", slot in 0..7)
            assertTrue(
                "$name lands outside the couple half (offset=$couple, slot=$slot)",
                couple + slot < days,
            )
        }
        for ((name, slot) in daysSlots) {
            assertTrue("$name must own codes $days..${days + 7}, was $slot", slot in 0..7)
            assertTrue(
                "$name leaves the 16-code block (offset=$days, slot=$slot)",
                days + slot < slotsPerWidget,
            )
        }
    }

    @Test
    fun `request codes never collide across providers for the same widget id`() {
        val slotsPerWidget = constInt(coupleSource, "SLOTS_PER_WIDGET")
        val coupleOffset = constInt(coupleSource, "PROVIDER_SLOT_OFFSET")
        val daysOffset = constInt(daysSource, "PROVIDER_SLOT_OFFSET")
        val coupleCodes = slots(coupleSource).values.map { coupleOffset + it }.toSet()
        val daysCodes = slots(daysSource).values.map { daysOffset + it }.toSet()

        assertTrue(
            "the couple provider's codes ($coupleCodes) and the days provider's codes ($daysCodes) must be disjoint",
            coupleCodes.intersect(daysCodes).isEmpty(),
        )
        assertTrue("the ids in the block must stay below 16", coupleCodes.max() < slotsPerWidget)
        assertTrue("the ids in the block must stay below 16", daysCodes.max() < slotsPerWidget)
    }

    @Test
    fun `the formula is injective so no two widget instances alias`() {
        val slotsPerWidget = constInt(coupleSource, "SLOTS_PER_WIDGET")
        val coupleOffset = constInt(coupleSource, "PROVIDER_SLOT_OFFSET")
        val daysOffset = constInt(daysSource, "PROVIDER_SLOT_OFFSET")
        val coupleSlots = slots(coupleSource).values
        val daysSlots = slots(daysSource).values

        val all = mutableSetOf<Int>()
        for (widgetId in 0..4) {
            for (slot in coupleSlots) all.add(widgetId * slotsPerWidget + coupleOffset + slot)
            for (slot in daysSlots) all.add(widgetId * slotsPerWidget + daysOffset + slot)
        }
        val expected = 5 * (coupleSlots.size + daysSlots.size)
        assertEquals(
            "every (widget id, provider, slot) triple must map to one code",
            expected,
            all.size,
        )
    }

    // ----------------------------------------------------------- pending intent safety

    @Test
    fun `every pending intent is immutable`() {
        for ((name, source) in listOf("CoupleWidgetProvider.kt" to coupleSource, "DaysTogetherWidgetProvider.kt" to daysSource)) {
            val blocks = callBlocks(source, "PendingIntent.getActivity(")
            assertTrue("$name must create deep-link PendingIntents", blocks.isNotEmpty())
            for (block in blocks) {
                assertTrue(
                    "$name: every PendingIntent needs FLAG_IMMUTABLE (mutable intents are a hijack surface):\n$block",
                    block.contains("PendingIntent.FLAG_IMMUTABLE"),
                )
            }
            assertFalse("$name must never use FLAG_MUTABLE", source.contains("FLAG_MUTABLE"))
        }
    }

    @Test
    fun `pending intents resolve through the shared request code helper`() {
        for ((name, source) in listOf("CoupleWidgetProvider.kt" to coupleSource, "DaysTogetherWidgetProvider.kt" to daysSource)) {
            for (block in callBlocks(source, "PendingIntent.getActivity(")) {
                assertTrue(
                    "$name: a PendingIntent must be keyed with requestCode(widgetId, slot), not a literal:\n$block",
                    block.contains("requestCode(widgetId, slot)"),
                )
            }
            val cancels = callBlocks(source, "PendingIntent.getActivity(")
                .filter { it.contains("FLAG_NO_CREATE") }
            assertTrue("$name must cancel removed instances by request code", cancels.isNotEmpty())
            for (block in cancels) {
                assertTrue(
                    "$name: FLAG_NO_CREATE lookups must keep FLAG_IMMUTABLE so they match the pending intent",
                    block.contains("PendingIntent.FLAG_IMMUTABLE"),
                )
            }
        }
    }

    @Test
    fun `widget intents target components structurally not by raw string`() {
        for ((name, source) in listOf("CoupleWidgetProvider.kt" to coupleSource, "DaysTogetherWidgetProvider.kt" to daysSource)) {
            assertFalse(
                "$name must not build an Intent from a raw action/component string",
                Regex("""Intent\(\s*"""").containsMatchIn(source),
            )
            assertFalse(
                "$name must not resolve components from raw class-name strings",
                Regex("""ComponentName\(\s*"""").containsMatchIn(source),
            )
            assertFalse("$name must not use setClassName()", source.contains("setClassName("))
            assertFalse("$name must not use setComponent()", source.contains("setComponent("))
            assertTrue(
                "$name must target activities with an explicit X::class.java component",
                source.contains("::class.java"),
            )
        }
    }

    @Test
    fun `no provider hard codes a request code outside the helper`() {
        for ((name, source) in listOf("CoupleWidgetProvider.kt" to coupleSource, "DaysTogetherWidgetProvider.kt" to daysSource)) {
            assertTrue(
                "$name must expose exactly one requestCode helper",
                Regex("""private fun requestCode\(widgetId: Int, slot: Int\): Int""").findAll(source).count() == 1,
            )
            // `PendingIntent.getActivity(context, 12, ...)` with a literal code is the regression.
            assertFalse(
                "$name must not pass a literal request code to getActivity",
                Regex("""PendingIntent\.getActivity\(\s*context,\s*\d+""").containsMatchIn(source),
            )
        }
    }
}


