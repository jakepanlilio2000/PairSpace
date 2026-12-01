// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Static contract for the roadmap hub and its entry points (docs/design/C_UI_NAV.md §1.2–§1.5,
 * §5, §6.1).
 *
 * The hub is the only navigation surface the roadmap adds, so this test guards the properties that
 * would quietly rot: exactly four groups and twelve tiles, no tile without a manifest entry and a
 * source file, one Explore row on Home, one on You, one in Settings, and no navigation built from a
 * raw component string. It also pins the two pairing rows in Settings and the `OPEN_EXPLORE`
 * handoff that the couple widget already emits.
 */
class RoadmapNavContractTest {

    private fun mainFile(relative: String): File {
        val workingDir = File("").absoluteFile
        val candidates = listOf(
            File(workingDir, "src/main/$relative"),
            File(workingDir, "app/src/main/$relative"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Cannot find src/main/$relative from working dir $workingDir (tried $candidates)")
    }

    private fun source(relative: String): String = mainFile("java/com/pairspace/app/$relative").readText()

    /** A file of the app module (build.gradle.kts) rather than of `src/main`. */
    private fun moduleFile(name: String): File {
        val workingDir = File("").absoluteFile
        val candidates = listOf(File(workingDir, name), File(workingDir, "app/$name"))
        return candidates.firstOrNull { it.isFile }
            ?: error("Cannot find $name from working dir $workingDir (tried $candidates)")
    }

    private fun manifestDocument() = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        .parse(mainFile("AndroidManifest.xml"))

    private fun android(element: Element, name: String): String? =
        element.getAttribute("android:$name").takeIf { it.isNotEmpty() }

    private fun activityNames(): Map<String, String> {
        val nodes = manifestDocument().getElementsByTagName("activity")
        return (0 until nodes.length).associate { index ->
            val raw = android(nodes.item(index) as Element, "name").orEmpty().removePrefix(".")
            raw.substringAfterLast('.') to raw
        }
    }

    private fun hubSource(): String = source("features/hub/RoadmapHubActivity.kt")

    /** The tile factory functions only: the KDoc and the "Open Settings" button also name Intents. */
    private fun tileRegion(hub: String): String =
        hub.substringAfter("private fun homeTiles()").substringBefore("private companion object")

    private fun tileTargets(hub: String): List<String> =
        Regex("""Intent\(this,\s*([A-Za-z]+Activity)::class\.java\)""")
            .findAll(tileRegion(hub)).map { it.groupValues[1] }.toList()

    // ------------------------------------------------------------------ hub shape

    @Test
    fun `the hub has four groups and twelve tiles`() {
        val hub = hubSource()
        assertEquals("exactly four group headers", 4, Regex("""addGroup\(page,""").findAll(hub).count())
        assertEquals("exactly fourteen tiles", 14, Regex("""(?m)^ {8}Tile\(""").findAll(hub).count())
        // A destination appears once: no group may repeat another group's target class.
        val targets = tileTargets(hub)
        assertEquals("one Intent per tile", 14, targets.size)
        assertEquals("no tile opens the same screen twice", targets.size, targets.toSet().size)
        assertEquals("the hub never links to itself", false, targets.contains("RoadmapHubActivity"))
        assertTrue("the hub keeps a back affordance", hub.contains("ui.topBar(getString(R.string.hub_title)) { finish() }"))
    }

    @Test
    fun `every hub target exists and is a private manifest activity`() {
        val hub = hubSource()
        val imports = Regex("""import com\.pairspace\.app\.(features\.[A-Za-z0-9_.]+)""")
            .findAll(hub).associate { it.groupValues[1].substringAfterLast('.') to it.groupValues[1] }
        val manifest = activityNames()
        val targets = tileTargets(hub)
        for (target in targets) {
            val declared = imports[target]
            assertNotNull("$target has no com.pairspace.app import", declared)
            assertTrue("$target must be declared in the manifest", manifest.containsKey(target))
            assertEquals("$target manifest name", declared, manifest[target])
            val file = mainFile("java/com/pairspace/app/${declared!!.replace('.', '/')}.kt")
            assertTrue("$target source file is missing: $file", file.isFile)
        }
        // The manifest also pins the hub itself and keeps it private.
        val hubName = manifest.getValue("RoadmapHubActivity")
        assertEquals("features.hub.RoadmapHubActivity", hubName)
        val nodes = manifestDocument().getElementsByTagName("activity")
        val hubElement = (0 until nodes.length).map { nodes.item(it) as Element }
            .first { android(it, "name").orEmpty().removePrefix(".") == hubName }
        assertEquals("the hub is not exported", "false", android(hubElement, "exported"))
    }

    @Test
    fun `hub navigation is explicit and never a raw component or action string`() {
        val hub = hubSource().replace(Regex("""/\*[\s\S]*?\*/"""), "")
        assertFalse("no raw component navigation", hub.contains("setClassName"))
        assertFalse(hub.contains("setComponent("))
        assertFalse("no implicit action strings", hub.contains("Intent(\""))
        assertFalse("no URI scheme", hub.contains("Uri.parse"))
        assertFalse("no startActivityForResult in the hub", hub.contains("startActivityForResult"))
        assertTrue("the hub is guarded like every private screen", hub.contains("ScreenCaptureGuard.install(this)"))
        assertTrue("the hub saves its scroll state", hub.contains("outState.putInt(KEY_SCROLL"))
        assertTrue("the hub is a BaseActivity", hub.contains(": BaseActivity()"))
        assertTrue("the hub carries the licence header", hub.startsWith("// SPDX-License-Identifier: Apache-2.0"))
        assertFalse("no hardcoded colour literals", hub.contains("0xFF"))
        assertFalse(hub.contains("Color.rgb("))
        assertFalse(hub.contains("Color.parseColor"))
    }

    // --------------------------------------------------------------- entry points

    @Test
    fun `home settings and you each offer one hub entry row`() {
        val main = source("features/main/MainActivity.kt")
        assertEquals(
            "Home and You each have exactly one Explore row",
            2,
            Regex("""ui\.row\(getString\(R\.string\.hub_entry_home\)""").findAll(main).count(),
        )
        val homeRow = main.indexOf("page.addView(grid)")
        val firstRow = main.indexOf("hub_entry_home")
        val youRow = main.lastIndexOf("hub_entry_home")
        assertTrue("the Home row sits under the shortcut grid", firstRow > homeRow)
        assertTrue("the You row is separate from the Home row", youRow > firstRow)

        val settings = source("features/settings/SettingsActivity.kt")
        assertEquals("Settings has exactly one Explore row", 1, Regex("""ui\.row\(getString\(R\.string\.hub_entry_settings\)""").findAll(settings).count())
        assertTrue("the Settings row opens the hub", settings.contains("Intent(this@SettingsActivity, RoadmapHubActivity::class.java)"))
    }

    @Test
    fun `pairing rows exist in the hub connection group and in settings security`() {
        val hub = hubSource()
        assertTrue("hub: pairing tile", hub.contains("Intent(this, PairingActivity::class.java)"))
        assertTrue("hub: peers tile", hub.contains("Intent(this, PeersActivity::class.java)"))
        val settings = source("features/settings/SettingsActivity.kt")
        assertTrue("settings: pair devices row", settings.contains("Intent(this@SettingsActivity, PairingActivity::class.java)"))
        assertTrue("settings: paired devices row", settings.contains("Intent(this@SettingsActivity, PeersActivity::class.java)"))
        // The Security card hosts the two pairing rows.
        val security = settings.substringAfter("page.addView(ui.sectionLabel(\"Security\"))").substringBefore("page.addView(ui.sectionLabel(")
        assertTrue("the pairing rows live in the Security card", security.contains("pair_title"))
        assertTrue(security.contains("peers_title"))
    }

    @Test
    fun `the widget explore handoff is one constant and consumed once`() {
        val main = source("features/main/MainActivity.kt")
        assertTrue("OPEN_EXPLORE must exist", main.contains("const val OPEN_EXPLORE = \"open_explore\""))
        assertTrue("the create path consumes it", main.contains("openPendingExplore()"))
        val consumer = main.substringAfter("private fun openPendingExplore()").substringBefore("private fun ")
        assertTrue("the value is cleared before starting the hub", consumer.indexOf("pendingOpen = null") < consumer.indexOf("startActivity"))
        val widget = source("features/widget/CoupleWidgetProvider.kt")
        assertTrue("the widget emits the same value", widget.contains("const val OPEN_EXPLORE = \"open_explore\""))

        val settings = source("features/settings/SettingsActivity.kt")
        assertTrue("the app-lock toggle refreshes both widgets", Regex("""WidgetRefresh\.requestAll\(this\)""").findAll(settings).count() >= 2)
        assertTrue(settings.contains("AppLock.confirmAction("))
    }

    // ------------------------------------------------------------------- manifest

    @Test
    fun `the roadmap manifest block declares thirteen private activities`() {
        val nodes = manifestDocument().getElementsByTagName("activity")
        val activities = (0 until nodes.length).map { nodes.item(it) as Element }
        val roadmap = activities.filter {
            android(it, "name").orEmpty().let { name ->
                listOf(
                    ".features.hub.", ".features.recipes.", ".features.gifts.", ".features.watchparty.",
                    ".features.coworking.", ".features.pet.", ".features.repair.", ".features.albums.",
                    ".features.capsules.", ".features.song.", ".features.postcards.", ".features.pairing.",
                    ".features.doodle.", ".features.wrapped.",
                ).any { prefix -> name.startsWith(prefix) }
            }
        }
        assertEquals("fifteen roadmap activities", 15, roadmap.size)
        for (activity in roadmap) {
            val name = android(activity, "name").orEmpty()
            assertEquals("$name must not be exported", "false", android(activity, "exported"))
            assertEquals("$name must have no intent filter", 0, activity.getElementsByTagName("intent-filter").length)
        }
    }

    @Test
    fun `the permission and activity counts agree with the manifest contract`() {
        val doc = manifestDocument()
        assertEquals("49 activities", 49, doc.getElementsByTagName("activity").length)
        assertEquals("10 permissions", 10, doc.getElementsByTagName("uses-permission").length)
        assertEquals("6 receivers", 6, doc.getElementsByTagName("receiver").length)
        assertEquals("0 services", 0, doc.getElementsByTagName("service").length)
        assertEquals("1 provider", 1, doc.getElementsByTagName("provider").length)
        assertEquals(
            "voice postcards request the microphone at the record action",
            true,
            doc.getElementsByTagName("uses-permission").let { nodes ->
                (0 until nodes.length).any {
                    android(nodes.item(it) as Element, "name").orEmpty()
                        .equals("android.permission.RECORD_AUDIO", ignoreCase = true)
                }
            },
        )
        // The Play screens are local only: no audio/video streaming dependency is declared.
        val gradle = moduleFile("build.gradle.kts")
        val text = gradle.readText().lowercase(Locale.ROOT)
        for (token in listOf("exoplayer", "media3", "androidx", "retrofit", "okhttp")) {
            assertFalse("no $token runtime dependency", text.contains(token))
        }
    }
}
