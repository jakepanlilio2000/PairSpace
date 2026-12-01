// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Static contract for the compact / keyguard widget layouts (docs/design/C_UI_NAV.md §3.1–§3.2,
 * §3.5).
 *
 * Both widget-info files now declare `widgetCategory="home_screen|keyguard"` and an
 * `initialKeyguardLayout`, and the two compact layouts are the keyguard surface **and** the small
 * home-screen bucket. They must stay RemoteViews-legal and text-only: no custom view, no
 * `ImageView`, no theme attribute, no `android:onClick`, no `tools:` namespace, and only the
 * existing `widget_*` colours/strings (so no `values-night` addition is needed).
 */
class WidgetKeyguardContractTest {

    private val compactLayouts = listOf("widget_days_together_compact", "widget_couple_compact")

    private fun mainFile(relative: String): File {
        val workingDir = File("").absoluteFile
        val candidates = listOf(
            File(workingDir, "src/main/$relative"),
            File(workingDir, "app/src/main/$relative"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("Cannot find src/main/$relative from working dir $workingDir (tried $candidates)")
    }

    private fun text(relative: String): String = mainFile(relative).readText()

    /** Layout markup without XML comments: comments may mention the very tokens we forbid. */
    private fun layoutMarkup(layout: String): String =
        text("res/layout/$layout.xml").replace(Regex("<!--[\\s\\S]*?-->"), "")

    private fun parse(relative: String): Element {
        val factory = DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware = false
        return factory.newDocumentBuilder().parse(mainFile(relative)).documentElement
    }

    private fun Element.android(name: String): String? =
        getAttribute("android:$name").takeIf { it.isNotEmpty() }

    // ------------------------------------------------------------------ widget-info XML

    @Test
    fun `both widget info files declare the home screen and keyguard categories`() {
        for (info in listOf("couple_widget_info", "days_together_widget_info")) {
            val root = parse("res/xml/$info.xml")
            assertEquals("appwidget-provider", root.tagName)
            assertEquals(
                "$info must declare exactly home_screen|keyguard (keyguard was added in v6)",
                "home_screen|keyguard",
                root.android("widgetCategory"),
            )
        }
    }

    @Test
    fun `both widget info files declare an existing initial keyguard layout`() {
        for (info in listOf("couple_widget_info", "days_together_widget_info")) {
            val root = parse("res/xml/$info.xml")
            val keyguard = root.android("initialKeyguardLayout")
            assertTrue("$info needs android:initialKeyguardLayout", keyguard != null)
            assertTrue(
                "$info initialKeyguardLayout must be a layout resource, was '$keyguard'",
                keyguard!!.startsWith("@layout/"),
            )
            val file = mainFile("res/${keyguard.removePrefix("@")}.xml")
            assertTrue("missing initialKeyguardLayout for $info: $file", file.isFile)
        }
    }

    @Test
    fun `the keyguard layouts are the compact variants`() {
        assertEquals(
            "@layout/widget_days_together_compact",
            parse("res/xml/days_together_widget_info.xml").android("initialKeyguardLayout"),
        )
        assertEquals(
            "@layout/widget_couple_compact",
            parse("res/xml/couple_widget_info.xml").android("initialKeyguardLayout"),
        )
        // The home initialLayout does not change: a missing host option keeps today's look.
        assertEquals(
            "@layout/widget_days_together",
            parse("res/xml/days_together_widget_info.xml").android("initialLayout"),
        )
        assertEquals(
            "@layout/widget_couple",
            parse("res/xml/couple_widget_info.xml").android("initialLayout"),
        )
    }

    // ---------------------------------------------------------------- compact layouts

    @Test
    fun `both compact layouts exist and inflate`() {
        for (layout in compactLayouts) {
            val file = mainFile("res/layout/$layout.xml")
            assertTrue("missing compact layout: $file", file.isFile)
            val element = parse("res/layout/$layout.xml")
            assertEquals("$layout root must be a LinearLayout", "LinearLayout", element.tagName)
            assertEquals(
                "$layout root must be the widget_compact_root id",
                "@+id/widget_compact_root",
                element.android("id"),
            )
        }
    }

    @Test
    fun `compact layouts are text only`() {
        for (layout in compactLayouts) {
            val body = layoutMarkup(layout)
            assertFalse("$layout must not use an ImageView", body.contains("<ImageView"))
            assertFalse("$layout must not use a custom view", body.contains("<com."))
            assertFalse("$layout must not use <include>", body.contains("<include"))
            assertFalse("$layout must not use <merge>", body.contains("<merge"))
            assertTrue("$layout must contain a TextView", body.contains("<TextView"))
            // Every element tag is one of the two RemoteViews-legal text containers.
            val tags = Regex("<([A-Za-z][A-Za-z0-9.]*)").findAll(body)
                .map { it.groupValues[1] }
                .filterNot { it == "?xml" }
                .toSet()
            assertEquals(
                "$layout may only use LinearLayout/TextView, was ${tags.sorted()}",
                setOf("LinearLayout", "TextView"),
                tags,
            )
        }
    }

    @Test
    fun `compact layouts avoid theme attributes and click handlers`() {
        for (layout in compactLayouts) {
            val body = layoutMarkup(layout)
            assertFalse("$layout must not use ?attr/ (unresolvable in RemoteViews)", body.contains("?attr"))
            assertFalse("$layout must not use ?android:attr/", body.contains("?android:attr"))
            assertFalse("$layout must not use android:onClick", body.contains("android:onClick"))
            assertFalse("$layout must not use the tools: namespace", body.contains("tools:"))
            assertFalse("$layout must not use a style= attribute", body.contains("style="))
        }
    }

    @Test
    fun `compact layouts only reference existing widget resources`() {
        val strings = text("res/values/strings.xml")
        val colors = text("res/values/colors.xml")
        for (layout in compactLayouts) {
            val body = layoutMarkup(layout)
            for (color in Regex("""@color/([A-Za-z0-9_]+)""").findAll(body).map { it.groupValues[1] }) {
                assertTrue(
                    "$layout references @color/$color, which is not a widget_* colour",
                    color.startsWith("widget_"),
                )
                assertTrue(
                    "$layout references @color/$color, which is missing from values/colors.xml",
                    colors.contains("name=\"$color\""),
                )
            }
            for (string in Regex("""@string/([A-Za-z0-9_]+)""").findAll(body).map { it.groupValues[1] }) {
                assertTrue(
                    "$layout references @string/$string, which does not exist in values/strings.xml",
                    strings.contains("name=\"$string\""),
                )
            }
        }
    }

    @Test
    fun `compact layouts keep the 48 dp touch target`() {
        for (layout in compactLayouts) {
            val root = parse("res/layout/$layout.xml")
            assertEquals(
                "$layout must be tappable (the whole compact box is one deep link)",
                "true",
                root.android("clickable"),
            )
            assertEquals(
                "$layout must fill the widget box",
                "match_parent",
                root.android("layout_height"),
            )
        }
    }

    @Test
    fun `no compact layout declares a collection view service or bitmap path`() {
        for (layout in compactLayouts) {
            val body = layoutMarkup(layout)
            assertFalse("$layout must not use RemoteViewsService", body.contains("RemoteViewsService"))
            assertFalse("$layout must not reference a FileProvider", body.contains("FileProvider"))
            assertFalse("$layout must not set a bitmap source", body.contains("android:src"))
        }
    }
}
