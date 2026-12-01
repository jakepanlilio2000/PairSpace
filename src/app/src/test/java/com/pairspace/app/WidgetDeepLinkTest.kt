// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Static contract for the two widget surfaces (feature item 4, PLAN §7-4).
 *
 * There is no pure route-helper object in the widget feature package yet, so the deep-link
 * routing itself is asserted from the *sources* instead of by executing it:
 *
 * - both widget receivers exist, are exported (the platform discovers app widgets through the
 *   receiver) and point at distinct, valid `res/xml` provider info files;
 * - every `initialLayout` resolves to a real layout and the refresh cadence stays at the
 *   30-minute platform floor (a widget must not ask for a per-second update);
 * - every activity/receiver a widget targets with `Intent(context, X::class.java)` is declared
 *   in the manifest, so a deep link can never point at a missing screen;
 * - `PendingIntent`s are immutable and no widget declares a collection-view service (0 services
 *   is a manifest contract) — the widget image stays a pushed `Bitmap`, never a FileProvider.
 */
class WidgetDeepLinkTest {

    private val widgetDir = "java/com/pairspace/app/features/widget"

    private fun mainFile(relative: String): File {
        val workingDir = File("").absoluteFile
        val candidates = listOf(
            File(workingDir, "src/main/$relative"),
            File(workingDir, "app/src/main/$relative"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Cannot find src/main/$relative from working dir $workingDir (tried $candidates)")
    }

    /** Resolves a path under `src/main`, requiring it to exist (file or directory). */
    private fun mainPath(relative: String): File {
        val workingDir = File("").absoluteFile
        val candidates = listOf(
            File(workingDir, "src/main/$relative"),
            File(workingDir, "app/src/main/$relative"),
        )
        return candidates.firstOrNull { it.exists() }
            ?: error("Cannot find src/main/$relative from working dir $workingDir (tried $candidates)")
    }

    private fun manifest(): Document {
        val factory = DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware = false
        return factory.newDocumentBuilder().parse(mainFile("AndroidManifest.xml"))
    }

    private fun widgetSources(): List<File> {
        val dir = mainPath(widgetDir)
        return dir.listFiles { file -> file.isFile && file.extension == "kt" }?.sortedBy { it.name }
            ?: error("No widget sources under $dir")
    }

    private fun widgetSourceText(): String = widgetSources().joinToString("\n") { it.readText() }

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

    private fun widgetReceivers(doc: Document): List<Element> {
        val nodes = doc.getElementsByTagName("receiver")
        return (0 until nodes.length)
            .map { nodes.item(it) as Element }
            .filter { (it.android("name") ?: "").endsWith("WidgetProvider") }
    }

    private fun providerInfoResource(receiver: Element): String {
        val meta = receiver.childElements("meta-data")
            .filter { it.android("name") == "android.appwidget.provider" }
        assertEquals(
            "receiver ${receiver.android("name")} must declare exactly one widget info resource",
            1,
            meta.size,
        )
        return meta.single().android("resource").orEmpty()
    }

    // ---------------------------------------------------------------- receivers + info xml

    @Test
    fun `both widget receivers are declared and exported`() {
        val doc = manifest()
        val receivers = widgetReceivers(doc)
        assertEquals(
            "v1.1 requires three widget providers, had " +
                receivers.map { it.android("name") },
            3,
            receivers.size,
        )
        assertEquals(
            setOf(
                "features.widget.DaysTogetherWidgetProvider",
                "features.widget.CoupleWidgetProvider",
                "features.widget.LiveCanvasWidgetProvider",
            ),
            receivers.map { (it.android("name") ?: "").removePrefix(".") }.toSet(),
        )
        for (receiver in receivers) {
            assertEquals(
                "${receiver.android("name")} must be exported for the host",
                "true",
                receiver.android("exported"),
            )
            val actions = receiver.childElements("intent-filter")
                .flatMap { it.childElements("action") }
                .mapNotNull { it.android("name") }
            assertEquals(
                "${receiver.android("name")} must listen for APPWIDGET_UPDATE",
                listOf("android.appwidget.action.APPWIDGET_UPDATE"),
                actions,
            )
        }
        assertEquals("no services are declared", 0, doc.getElementsByTagName("service").length)
    }

    @Test
    fun `widget info resources are distinct valid xml files`() {
        val receivers = widgetReceivers(manifest())
        val resources = receivers.map { providerInfoResource(it) }
        assertEquals("the three widgets need three provider info files", 3, resources.toSet().size)
        for (resource in resources) {
            assertTrue("widget info must be a res/xml resource, was '$resource'", resource.startsWith("@xml/"))
            val file = mainFile("res/${resource.removePrefix("@")}.xml")
            assertTrue("missing widget info xml: $file", file.isFile)
            assertTrue("empty widget info xml: $file", file.readText().contains("appwidget-provider"))
        }
    }

    @Test
    fun `every widget initial layout exists and refresh stays at the platform floor`() {
        val factory = DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware = false
        for (receiver in widgetReceivers(manifest())) {
            val resource = providerInfoResource(receiver)
            val infoFile = mainFile("res/${resource.removePrefix("@")}.xml")
            val info = factory.newDocumentBuilder().parse(infoFile)
            val root = info.documentElement
            assertEquals("appwidget-provider", root.tagName)

            val initialLayout = root.android("initialLayout")
            assertTrue("${infoFile.name} needs android:initialLayout", initialLayout != null)
            assertTrue(
                "initialLayout must be a layout resource, was '$initialLayout'",
                initialLayout!!.startsWith("@layout/"),
            )
            val layout = mainFile("res/${initialLayout.removePrefix("@")}.xml")
            assertTrue("missing initial layout for ${infoFile.name}: $layout", layout.isFile)

            val period = root.android("updatePeriodMillis")?.toLongOrNull()
            assertTrue(
                "${infoFile.name} must declare updatePeriodMillis, was '${root.android("updatePeriodMillis")}'",
                period != null,
            )
            assertTrue(
                "${infoFile.name}: updatePeriodMillis=$period must be 0 (provider-driven) or at least the 30 min floor",
                period == 0L || period!! >= 1_800_000L,
            )
            val category = root.android("widgetCategory").orEmpty()
            assertTrue(
                "${infoFile.name} must be a home_screen widget, was '$category'",
                category.contains("home_screen"),
            )
            val minWidth = root.android("minWidth").orEmpty()
            assertTrue("${infoFile.name} needs a minWidth, was '$minWidth'", minWidth.isNotBlank())
        }
    }

    // --------------------------------------------------------------- deep-link safety rails

    @Test
    fun `every widget intent target is a declared component`() {
        val doc = manifest()
        val declared = mutableSetOf<String>()
        for (tag in listOf("activity", "receiver")) {
            val nodes = doc.getElementsByTagName(tag)
            for (index in 0 until nodes.length) {
                val name = ((nodes.item(index) as Element).android("name") ?: "").removePrefix(".")
                declared.add(name.substringAfterLast('.'))
            }
        }

        val targets = Regex("""([A-Za-z0-9_.]+)::class\.java""").findAll(widgetSourceText())
            .map { it.groupValues[1].substringAfterLast('.') }
            .toSet()
        assertTrue("no Intent target found in the widget sources", targets.isNotEmpty())
        for (target in targets) {
            assertTrue(
                "widget Intent targets '$target', which is not declared in AndroidManifest.xml " +
                    "(declared: ${declared.sorted()})",
                target in declared,
            )
        }
    }

    @Test
    fun `widget pending intents are immutable`() {
        val source = widgetSourceText()
        assertTrue(
            "a widget PendingIntent can be hijacked by another app unless it is immutable",
            source.contains("PendingIntent.FLAG_IMMUTABLE"),
        )
        assertFalse("FLAG_MUTABLE must not be used for widget deep links", source.contains("FLAG_MUTABLE"))
    }

    @Test
    fun `widget deep link extras and actions use shared constants`() {
        val source = widgetSourceText()
        // A raw-string extra is a typo-prone duplicate of a constant owned by the target screen.
        assertFalse(
            "widget putExtra(...) must reference the target activity constant, not a raw string",
            Regex("putExtra\\(\\s*\"").containsMatchIn(source),
        )
        val actionConstants = Regex("const val ([A-Z_]*(?:ACTION|EXTRA)[A-Z_]*) = \"([^\"]*)\"")
            .findAll(source)
            .associate { it.groupValues[1] to it.groupValues[2] }
        for ((name, value) in actionConstants) {
            assertTrue("deep-link constant $name must have a non-empty value", value.isNotBlank())
        }
        assertEquals(
            "each published action/extra constant must be unique",
            actionConstants.size,
            actionConstants.values.toSet().size,
        )
    }

    @Test
    fun `widgets avoid the collection view and provider workarounds`() {
        val source = widgetSourceText()
        assertFalse("a widget without a declared service cannot use RemoteViewsService", source.contains("RemoteViewsService"))
        assertFalse("setRemoteAdapter requires a service (0 services are declared)", source.contains("setRemoteAdapter"))
        assertFalse("no FileProvider image path is permitted (0 providers)", source.contains("FileProvider"))
        // A bitmap is pushed, not loaded from a content URI.
        assertTrue(
            "the couple widget must push a Bitmap via setImageViewBitmap",
            source.contains("setImageViewBitmap"),
        )
    }

    @Test
    fun `live canvas widget is lock-safe`() {
        val provider = mainFile("java/com/pairspace/app/features/widget/LiveCanvasWidgetProvider.kt").readText()
        assertTrue("the provider must use the pure canvas rule", provider.contains("showsCanvasBitmap("))
        val guard = provider.indexOf("showsCanvasBitmap(")
        val store = provider.indexOf("app.canvas.latest()")
        val decode = provider.indexOf("ImageDecode.sampled")
        val bitmap = provider.lastIndexOf("setImageViewBitmap")
        assertTrue("the lock guard must precede the store read", guard in 0 until store)
        assertTrue("the lock guard must precede the bitmap decode", guard in 0 until decode)
        assertTrue("no bitmap may be attached before the guard", bitmap > guard)
        for (forbidden in listOf("FileProvider", "content://", "setImageViewUri")) {
            assertFalse("$forbidden must not appear in the canvas provider", provider.contains(forbidden))
        }
        val placeholder = mainFile("res/layout/widget_live_canvas_placeholder.xml").readText()
        assertFalse("the locked/empty layout must contain no ImageView", placeholder.contains("<ImageView"))
        val doodle = mainFile("java/com/pairspace/app/features/doodle/DoodleActivity.kt").readText()
        assertTrue(doodle.contains("ScreenCaptureGuard.install(this)"))
        assertFalse("FLAG_SECURE is owned by BaseActivity only", doodle.contains("FLAG_SECURE"))
        val info = mainFile("res/xml/live_canvas_widget_info.xml").readText()
        assertTrue("the canvas widget never polls", info.contains("updatePeriodMillis=\"0\""))
        assertTrue(info.contains("widgetCategory=\"home_screen\""))
        val refresh = mainFile("java/com/pairspace/app/features/system/WidgetRefresh.kt").readText()
        assertTrue("requestAll must refresh the canvas widget", refresh.contains("requestCanvas("))
        val infos = listOf("days_together_widget_info", "couple_widget_info", "live_canvas_widget_info")
            .map { mainFile("res/xml/$it.xml").readText() }
        assertEquals("exactly one widget info file declares zero update period", 1, infos.count { it.contains("updatePeriodMillis=\"0\"") })
        val media = mainFile("java/com/pairspace/app/features/media/MediaFiles.kt").readText()
        assertTrue("the doodle bytes live under filesDir/doodles", media.contains("DOODLE(\"doodles\")"))
    }
}
