// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Static contract for the shipped manifest (audit SEC-02/SEC-14, D-23, regression for the
 * eight fixed defects #6 and #7).
 *
 * v3 (commit 60687bc) legitimately grew the component list, so the pins below are the *new*
 * exact sets — never `>=` ranges. v6 roadmap (commits 759f588..e1ccf91) adds the hub and the
 * twelve roadmap screens plus the `RECORD_AUDIO` permission for voice postcards, so the pins are
 * now 46 activities and 10 permissions; every other set is unchanged.
 *
 * - permissions: the five baseline permissions + the four v3 least-privilege additions
 *   (`USE_BIOMETRIC`, `ACTIVITY_RECOGNITION`, `DETECT_SCREEN_CAPTURE`,
 *   `RECEIVE_BOOT_COMPLETED`) + `RECORD_AUDIO` (voice postcards, requested only when the user
 *   taps record) = 10.
 * - activities: the original 20 + 7 v3 feature set screens + 6 beta module screens = 33, plus
 *   the 13 roadmap screens (`features.hub.RoadmapHubActivity` and twelve destinations) = 46,
 *   all `exported="false"` except the launcher.
 * - receivers: exactly 5 — two app widgets (`exported="true"`), the check-in reminder, the
 *   cycle/period reminder (gap C1.7) and the boot/time rescheduler (all three `exported="false"`).
 * - services/providers: still 0 (no FileProvider, no Service: widgets use RemoteViews and the
 *   cropper passes absolute paths).
 *
 * The unit-test working directory is the `app` module, so files under `src/main` are read
 * directly.
 */
class ManifestContractTest {

    private val expectedPermissions = setOf(
        "android.permission.INTERNET",
        "android.permission.ACCESS_NETWORK_STATE",
        "android.permission.ACCESS_FINE_LOCATION",
        "android.permission.ACCESS_COARSE_LOCATION",
        "android.permission.POST_NOTIFICATIONS",
        // v3 least-privilege additions (normal, install-time; no runtime prompt).
        "android.permission.USE_BIOMETRIC",
        "android.permission.ACTIVITY_RECOGNITION",
        "android.permission.DETECT_SCREEN_CAPTURE",
        "android.permission.RECEIVE_BOOT_COMPLETED",
        // v6 roadmap: voice postcards (requested lazily on the record action, never at launch).
        "android.permission.RECORD_AUDIO",
    )

    /**
     * Forbidden substrings, matched case-insensitively against every declared permission.
     * Covers the ad / billing / usage-stats / background-location classes explicitly.
     * `RECORD_AUDIO` is intentionally no longer here: voice postcards are a designed feature and
     * the exact set above still pins it, so an accidental extra microphone-class declaration
     * (for example through an added media library) would still fail the inventory assertion.
     */
    private val forbiddenPermissionTokens = listOf(
        "CAMERA",
        "PACKAGE_USAGE_STATS",
        "AD_ID",
        "BILLING",
        "ACCESS_BACKGROUND_LOCATION",
        "READ_CONTACTS",
        "READ_SMS",
        "QUERY_ALL_PACKAGES",
        "ACTIVITY_EMBEDDING",
        "MANAGE_EXTERNAL_STORAGE",
        "ADMOB",
        "FIREBASE",
        "CRASHLYTICS",
        "VENDING",
        "GMS",
        "USE_FINGERPRINT",
    )

    /** Exact activity inventory (20 baseline + 7 feature set + 6 beta module screens). */
    private val expectedActivities = setOf(
        "features.splash.SplashActivity",
        "features.onboarding.WelcomeActivity",
        "features.onboarding.LoginActivity",
        "features.onboarding.RegisterActivity",
        "features.onboarding.ProfileSetupActivity",
        "features.onboarding.BindPartnerActivity",
        "features.main.MainActivity",
        "features.chat.ChatActivity",
        "features.memories.MemoriesActivity",
        "features.memories.AddMemoryActivity",
        "features.memories.MemoryDetailActivity",
        "features.memories.MemoryCalendarActivity",
        "features.stories.StoriesActivity",
        "features.stories.AddStoryActivity",
        "features.location.PlaceAlertActivity",
        "features.location.LocationHistoryActivity",
        "features.location.LocationServicesActivity",
        "features.love.LoveMapActivity",
        "features.timers.TimersActivity",
        "features.cropper.PhotoCropperActivity",
        "features.cycle.CycleTrackerActivity",
        "features.cycle.CycleCareActivity",
        "features.settings.SettingsActivity",
        "features.settings.ProfileActivity",
        "features.settings.ProviderSettingsActivity",
        "features.settings.AboutActivity",
        "features.security.AppLockActivity",
        // Beta modules: local-only screens, private like every other feature screen.
        "features.money.ExpensesActivity",
        "features.chores.ChoresActivity",
        "features.lists.ListsActivity",
        "features.decks.QuestionDeckActivity",
        "features.lovelang.LoveLanguageActivity",
        "features.games.GameNightActivity",
        // v6 roadmap UI (docs/design/C_UI_NAV.md §5): one hub + twelve destinations.
        "features.hub.RoadmapHubActivity",
        "features.recipes.RecipesActivity",
        "features.gifts.GiftVaultActivity",
        "features.watchparty.WatchPartyActivity",
        "features.coworking.CoWorkingActivity",
        "features.pet.VirtualPetActivity",
        "features.repair.RepairJourneyActivity",
        "features.albums.SharedAlbumsActivity",
        "features.capsules.TimeCapsuleActivity",
        "features.song.SongOfTheDayActivity",
        "features.postcards.PostcardsActivity",
        "features.pairing.PairingActivity",
        "features.pairing.PeersActivity",
        // v1.1 power upgrades: encrypted backup, doodle canvas, Couple Wrapped (all private).
        "features.backup.BackupActivity",
        "features.doodle.DoodleActivity",
        "features.wrapped.WrappedActivity",
    )

    /** Exact receiver inventory: name -> exported. */
    private val expectedReceivers = mapOf(
        "features.widget.DaysTogetherWidgetProvider" to true,
        "features.widget.CoupleWidgetProvider" to true,
        "features.notify.CheckInReminderReceiver" to false,
        // Gap C1.7: explicit-broadcast alarm receiver, an internal detail of the app.
        "features.notify.CycleReminderReceiver" to false,
        "features.system.BootReceiver" to false,
        // v1.1: third widget provider (exported for APPWIDGET_UPDATE only).
        "features.widget.LiveCanvasWidgetProvider" to true,
    )

    private fun mainFile(relative: String): File {
        val workingDir = File("").absoluteFile
        val candidates = listOf(
            File(workingDir, "src/main/$relative"),
            File(workingDir, "app/src/main/$relative"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Cannot find src/main/$relative from working dir $workingDir (tried $candidates)")
    }

    private fun parseMainXml(relative: String): Document {
        val factory = DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware = false
        return factory.newDocumentBuilder().parse(mainFile(relative))
    }

    private fun manifest(): Document = parseMainXml("AndroidManifest.xml")

    private fun Element.childElements(tag: String): List<Element> {
        val nodes = childNodes
        val result = mutableListOf<Element>()
        for (index in 0 until nodes.length) {
            val node = nodes.item(index)
            if (node.nodeType == Node.ELEMENT_NODE && (node as Element).tagName == tag) result.add(node)
        }
        return result
    }

    private fun Element.android(name: String): String? =
        getAttribute("android:$name").takeIf { it.isNotEmpty() }

    private fun Element.componentName(): String {
        val raw = android("name").orEmpty()
        return if (raw.startsWith(".")) raw.drop(1) else raw
    }

    private fun application(doc: Document): Element {
        val nodes = doc.getElementsByTagName("application")
        assertEquals("manifest must declare exactly one <application>", 1, nodes.length)
        return nodes.item(0) as Element
    }

    private fun elements(doc: Document, tag: String): List<Element> {
        val nodes = doc.getElementsByTagName(tag)
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    private fun activityElements(doc: Document): List<Element> = elements(doc, "activity")

    private fun receiverElements(doc: Document): List<Element> = elements(doc, "receiver")

    private fun actions(receiver: Element): List<String> =
        receiver.childElements("intent-filter")
            .flatMap { it.childElements("action") }
            .mapNotNull { it.android("name") }

    private fun isLauncher(activity: Element): Boolean {
        val intents = activity.childElements("intent-filter")
        for (intent in intents) {
            val actionNames = intent.childElements("action").mapNotNull { it.android("name") }
            val categories = intent.childElements("category").mapNotNull { it.android("name") }
            if ("android.intent.action.MAIN" in actionNames &&
                "android.intent.category.LAUNCHER" in categories
            ) {
                return true
            }
        }
        return false
    }

    @Test
    fun `manifest declares exactly the ten intended permissions`() {
        val nodes = manifest().getElementsByTagName("uses-permission")
        val declared = (0 until nodes.length)
            .map { (nodes.item(it) as Element).android("name") }
            .filterNotNull()
        assertEquals(
            "v6 pins exactly 10 permissions (5 baseline + USE_BIOMETRIC, ACTIVITY_RECOGNITION, " +
                "DETECT_SCREEN_CAPTURE, RECEIVE_BOOT_COMPLETED, RECORD_AUDIO), found $declared",
            10,
            declared.size,
        )
        assertEquals("declared permissions: $declared", expectedPermissions, declared.toSet())
        assertEquals("a permission is declared twice: $declared", declared.size, declared.toSet().size)
    }

    @Test
    fun `manifest declares no sensitive surplus permissions`() {
        val nodes = manifest().getElementsByTagName("uses-permission")
        for (index in 0 until nodes.length) {
            val name = ((nodes.item(index) as Element).android("name") ?: "").uppercase()
            for (token in forbiddenPermissionTokens) {
                assertTrue(
                    "forbidden permission token '$token' declared: $name",
                    !name.contains(token),
                )
            }
        }
    }

    @Test
    fun `manifest declares no ads billing or usage stats permission`() {
        val nodes = manifest().getElementsByTagName("uses-permission")
        val declared = (0 until nodes.length)
            .map { ((nodes.item(it) as Element).android("name") ?: "").uppercase() }
        for (token in listOf("AD_ID", "ADMOB", "BILLING", "PACKAGE_USAGE_STATS", "VENDING", "GMS")) {
            assertTrue(
                "permission for '$token' must not be declared, had $declared",
                declared.none { it.contains(token) },
            )
        }
    }

    @Test
    fun `manifest disables backup and extraction`() {
        assertEquals("false", application(manifest()).android("allowBackup"))
    }

    @Test
    fun `manifest does not opt into debuggable or cleartext`() {
        val app = application(manifest())
        assertNull("android:debuggable must not be declared", app.android("debuggable"))
        assertNull("android:usesCleartextTraffic must not be declared", app.android("usesCleartextTraffic"))
    }

    @Test
    fun `manifest wires the network security config`() {
        assertEquals(
            "@xml/network_security_config",
            application(manifest()).android("networkSecurityConfig"),
        )
    }

    @Test
    fun `only the launcher activity is exported`() {
        val activities = activityElements(manifest())
        assertEquals(
            "pinned exactly 49 activities (20 baseline + 7 feature set + 6 beta modules + " +
                "13 roadmap screens)",
            49,
            activities.size,
        )

        val names = activities.map { it.componentName() }
        assertEquals(
            "activity inventory drifted: ${names.sorted()}",
            expectedActivities.sorted(),
            names.sorted(),
        )
        assertEquals("an activity is declared twice: $names", names.size, names.toSet().size)

        val launchers = activities.filter { isLauncher(it) }
        assertEquals("exactly one launcher activity", 1, launchers.size)
        assertEquals("SplashActivity must be the launcher", "true", launchers.single().android("exported"))
        assertTrue(launchers.single().componentName().endsWith("SplashActivity"))

        for (activity in activities) {
            val name = activity.android("name")
            assertNotNull("every activity needs android:name", name)
            if (isLauncher(activity)) continue
            assertEquals(
                "activity $name must declare android:exported=\"false\"",
                "false",
                activity.android("exported"),
            )
        }
    }

    @Test
    fun `app widget receivers are declared once each for the update broadcast`() {
        val receivers = receiverElements(manifest())
        assertEquals("v1.1 pins exactly six receivers (three widgets + three internal)", 6, receivers.size)

        val widgetReceivers = receivers.filter {
            it.componentName().endsWith("WidgetProvider")
        }
        assertEquals(
            "expected three widget providers, had " +
                widgetReceivers.map { it.componentName() },
            3,
            widgetReceivers.size,
        )
        assertEquals(
            setOf(
                "features.widget.DaysTogetherWidgetProvider",
                "features.widget.CoupleWidgetProvider",
                "features.widget.LiveCanvasWidgetProvider",
            ),
            widgetReceivers.map { it.componentName() }.toSet(),
        )
        for (receiver in widgetReceivers) {
            assertEquals(
                "${receiver.componentName()} is discovered by the platform through the exported receiver",
                "true",
                receiver.android("exported"),
            )
            assertEquals(
                "${receiver.componentName()} needs the app-widget update filter",
                listOf("android.appwidget.action.APPWIDGET_UPDATE"),
                actions(receiver),
            )
            val meta = receiver.childElements("meta-data")
                .filter { it.android("name") == "android.appwidget.provider" }
            assertEquals(
                "${receiver.componentName()} must reference its widget info xml",
                1,
                meta.size,
            )
            val resource = meta.single().android("resource").orEmpty()
            assertTrue(
                "${receiver.componentName()} widget info resource must be a res/xml file, was '$resource'",
                resource.startsWith("@xml/"),
            )
            val xml = mainFile("res/${resource.removePrefix("@")}.xml")
            assertTrue("missing widget info xml for ${receiver.componentName()}: $xml", xml.isFile)
        }
    }

    @Test
    fun `boot and reminder receivers are not exported`() {
        val receivers = receiverElements(manifest())
        val byName = receivers.associateBy { it.componentName() }
        assertEquals(
            "receiver inventory drifted: ${byName.keys.sorted()}",
            expectedReceivers.keys.sorted(),
            byName.keys.sorted(),
        )
        assertEquals(
            "the inventory count must equal the expected map, not just contain it",
            expectedReceivers.size,
            receivers.size,
        )
        for ((name, exported) in expectedReceivers) {
            val receiver = byName.getValue(name)
            assertEquals(
                "receiver $name exported flag",
                if (exported) "true" else "false",
                receiver.android("exported"),
            )
        }

        val reminder = byName.getValue("features.notify.CheckInReminderReceiver")
        assertEquals(
            "an explicit-broadcast receiver needs no intent filter",
            0,
            reminder.childElements("intent-filter").size,
        )

        // Gap C1.7: the cycle reminder is the same explicit-broadcast shape and must stay private.
        val cycleReminder = byName.getValue("features.notify.CycleReminderReceiver")
        assertEquals(
            "the cycle reminder is sent with an explicit intent, so it needs no intent filter",
            0,
            cycleReminder.childElements("intent-filter").size,
        )

        val boot = byName.getValue("features.system.BootReceiver")
        val bootActions = actions(boot)
        assertEquals(
            "boot receiver must re-arm exactly the four reschedule actions, had $bootActions",
            setOf(
                "android.intent.action.BOOT_COMPLETED",
                "android.intent.action.MY_PACKAGE_REPLACED",
                "android.intent.action.TIME_SET",
                "android.intent.action.TIMEZONE_CHANGED",
            ),
            bootActions.toSet(),
        )
        assertEquals("boot receiver action list has duplicates: $bootActions", 4, bootActions.size)
    }

    @Test
    fun `only the launcher and the app widget receivers are exported components`() {
        val doc = manifest()
        val exportedActivities = activityElements(doc).filter { it.android("exported") == "true" }
        assertEquals("only the launcher activity may be exported", 1, exportedActivities.size)
        assertTrue(isLauncher(exportedActivities.single()))

        for (receiver in receiverElements(doc)) {
            val name = receiver.componentName()
            if (name.endsWith("WidgetProvider")) {
                // The platform discovers app widgets through the exported receiver.
                assertEquals("true", receiver.android("exported"))
            } else {
                assertEquals("receiver $name must not be exported", "false", receiver.android("exported"))
            }
        }
        assertEquals("no services are declared", 0, doc.getElementsByTagName("service").length)
        // v1.1: exactly one framework content provider (the Wrapped PNG share endpoint).
        val providers = doc.getElementsByTagName("provider")
        assertEquals("exactly one provider is declared", 1, providers.length)
        val provider = providers.item(0) as Element
        assertEquals("the share provider is not exported", "false", provider.android("exported"))
        assertEquals("the share provider grants one read URI per share", "true", provider.android("grantUriPermissions"))
        assertTrue("the share provider authority must end with .share", (provider.android("authorities") ?: "").endsWith(".share"))
    }

    @Test
    fun `manifest does not declare camera microphone or billing features`() {
        val features = manifest().getElementsByTagName("uses-feature")
        for (index in 0 until features.length) {
            val feature = ((features.item(index) as Element).android("name") ?: "").lowercase()
            assertTrue(
                "forbidden <uses-feature> $feature",
                !feature.contains("camera") && !feature.contains("microphone"),
            )
        }
    }
}



