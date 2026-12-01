// SPDX-License-Identifier: Apache-2.0
package com.pairspace.app

import com.pairspace.app.domain.BrushWidth
import com.pairspace.app.domain.CanvasWidget
import com.pairspace.app.domain.Doodle
import com.pairspace.app.domain.DoodleBackground
import com.pairspace.app.domain.DoodleDoc
import com.pairspace.app.domain.DoodleKind
import com.pairspace.app.domain.DoodleMeta
import com.pairspace.app.domain.DoodlePoint
import com.pairspace.app.domain.DoodleStroke
import com.pairspace.app.features.doodle.DoodleMetaCodec
import com.pairspace.app.features.widget.WidgetRequestCodes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure doodle document/rules, metadata codec, widget state and request-code contract (H §1, §2). */
class DoodleTest {

    private fun stroke(x: Float = 10f, y: Float = 10f, color: Int = 0, width: Int = 1, points: Int = 1): DoodleStroke {
        var current = Doodle.newStroke(DoodlePoint(x, y), color, width)
        repeat(points - 1) { index -> current = Doodle.appendPoint(current, DoodlePoint(x + (index + 1) * 3f, y + (index + 1) * 3f)) }
        return current
    }

    @Test
    fun `add clear undo and redo are whole stroke operations`() {
        var doc = DoodleDoc()
        assertTrue(doc.isEmpty)
        assertFalse(doc.canUndo)
        assertFalse(doc.canRedo)
        doc = doc.add(stroke())
        assertEquals(1, doc.strokes.size)
        assertTrue(doc.canUndo)
        doc = doc.undo()
        assertEquals(0, doc.strokes.size)
        assertTrue(doc.canRedo)
        doc = doc.redo()
        assertEquals(1, doc.strokes.size)
        // A new stroke clears the redo stack.
        doc = doc.undo()
        doc = doc.add(stroke(50f, 50f))
        assertFalse(doc.canRedo)
        // Clear is one undoable step that restores everything.
        val beforeClear = doc.strokes
        doc = doc.clear()
        assertEquals(0, doc.strokes.size)
        doc = doc.undo()
        assertEquals(beforeClear, doc.strokes)
        // undo/redo are no-ops at the ends.
        assertEquals(DoodleDoc(), DoodleDoc().undo())
        assertEquals(DoodleDoc(), DoodleDoc().redo())
    }

    @Test
    fun `caps and gaps are enforced`() {
        var stroke = Doodle.newStroke(DoodlePoint(1f, 1f), 0, 0)
        val same = Doodle.appendPoint(stroke, DoodlePoint(1.5f, 1.5f))
        assertEquals("a still finger adds no point", 1, same.points.size)
        stroke = Doodle.appendPoint(stroke, DoodlePoint(10f, 10f))
        assertEquals(2, stroke.points.size)
        val atCap = DoodleStroke(List(Doodle.MAX_POINTS_PER_STROKE) { DoodlePoint(it.toFloat(), (it % 900).toFloat()) }, 0, 0)
        val pointCapped = Doodle.appendPoint(atCap, DoodlePoint(999f, 999f))
        assertEquals("the point cap is enforced", Doodle.MAX_POINTS_PER_STROKE, pointCapped.points.size)

        var doc = DoodleDoc()
        repeat(Doodle.MAX_STROKES + 5) { doc = doc.add(stroke(1f + it, 1f)) }
        assertEquals(Doodle.MAX_STROKES, doc.strokes.size)
        // The undo stack is capped.
        var capped = DoodleDoc()
        repeat(Doodle.UNDO_DEPTH + 20) { capped = capped.add(stroke(1f + it, 2f)) }
        assertEquals(Doodle.UNDO_DEPTH, capped.undoStack.size)
    }

    @Test
    fun `points clamp and numeric helpers are normalised`() {
        assertEquals(DoodlePoint(0f, 0f), Doodle.clampPoint(DoodlePoint(-5f, -5f)))
        assertEquals(DoodlePoint(1000f, 1000f), Doodle.clampPoint(DoodlePoint(5000f, 5000f)))
        assertEquals(DoodlePoint(0f, 0f), Doodle.clampPoint(DoodlePoint(Float.NaN, Float.POSITIVE_INFINITY)))
        assertEquals(0, Doodle.normalizeColorIndex(-4))
        assertEquals(Doodle.PALETTE_SIZE - 1, Doodle.normalizeColorIndex(99))
        assertEquals(0, Doodle.normalizeWidthStep(-1))
        assertEquals(2, Doodle.normalizeWidthStep(9))
        assertEquals(BrushWidth.FINE, BrushWidth.of(0))
        assertEquals(BrushWidth.BOLD, BrushWidth.of(2))
        assertEquals(2, BrushWidth.indexOf(BrushWidth.BOLD))
        for (index in 0 until Doodle.PALETTE_SIZE) {
            val colour = Doodle.colorArgb(index)
            assertEquals(0xFF, (colour ushr 24) and 0xFF)
        }
        assertEquals(0xFFFFF8F2.toInt(), Doodle.PAPER_ARGB)
    }

    @Test
    fun `export sizing never upscales and keeps the aspect`() {
        assertEquals(500 to 500, Doodle.exportSize(500, 500))
        assertEquals(1024 to 512, Doodle.exportSize(2048, 1024))
        assertEquals(512 to 1024, Doodle.exportSize(1024, 2048))
        val (width, height) = Doodle.exportSize(3000, 4000)
        assertEquals(768, width)
        assertEquals(1024, height)
        assertEquals(1024f / 1024f, Doodle.fitScale(1024, 1024), 0.0001f)
        assertTrue(Doodle.strokeWidthPx(2, 1f) > Doodle.strokeWidthPx(0, 1f))
        assertTrue(Doodle.strokeWidthPx(0, 0.01f) >= 1f)
    }

    @Test
    fun `caps and kinds are documented`() {
        assertTrue(Doodle.isWithinCap(1))
        assertTrue(Doodle.isWithinCap(Doodle.MAX_BYTES))
        assertFalse(Doodle.isWithinCap(0))
        assertFalse(Doodle.isWithinCap(Doodle.MAX_BYTES + 1))
        assertTrue(Doodle.requiresSyncReencode(Doodle.MAX_BYTES + 1))
        assertFalse(Doodle.requiresSyncReencode(Doodle.MAX_BYTES))
        assertEquals("png", Doodle.fileExtension(DoodleKind.DOODLE))
        assertEquals("webp", Doodle.fileExtension(DoodleKind.PHOTO))
        assertEquals("image/png", Doodle.mimeOf(DoodleKind.DOODLE))
        assertEquals("image/webp", Doodle.mimeOf(DoodleKind.PHOTO))
        assertNull(Doodle.validateForSync(DoodleKind.DOODLE, 1_000, 512, 512))
        assertEquals("too_large", Doodle.validateForSync(DoodleKind.DOODLE, Doodle.MAX_BYTES + 1, 512, 512))
        assertEquals("bad_size", Doodle.validateForSync(DoodleKind.PHOTO, 1_000, 2048, 512))
    }

    @Test
    fun `the draft codec round trips and tolerates garbage`() {
        val doc = DoodleDoc(
            strokes = listOf(
                DoodleStroke(listOf(DoodlePoint(0.5f, 1f), DoodlePoint(999.9f, 500f)), 3, 2),
                DoodleStroke(listOf(DoodlePoint(10f, 20f)), 1, 0),
            ),
            background = DoodleBackground.NONE,
            photoPath = "/files/doodles/a.webp",
        )
        val encoded = Doodle.encodeDraft(doc)
        val decoded = Doodle.decodeDraft(encoded)
        assertEquals(doc.strokes.size, decoded.strokes.size)
        assertEquals(doc.background, decoded.background)
        assertEquals(doc.photoPath, decoded.photoPath)
        assertEquals(doc.strokes[0].colorIndex, decoded.strokes[0].colorIndex)
        assertEquals(doc.strokes[0].points[0].x, decoded.strokes[0].points[0].x, 0.11f)
        assertTrue(Doodle.decodeDraft("garbage").isEmpty)
        assertTrue(Doodle.decodeDraft(null).isEmpty)
        assertTrue(Doodle.decodeDraft("v1|bg=Z|photo=-|s:bad").isEmpty)
        assertNotNull(Doodle.encodeDocKey(doc))
        assertEquals(Doodle.encodeDocKey(doc), Doodle.encodeDocKey(decoded))
    }

    @Test
    fun `metadata sanitises and the store codec round trips`() {
        val meta = DoodleMeta(
            id = "id-1",
            kind = DoodleKind.PHOTO,
            createdAtMs = 10L,
            senderId = "user",
            sha256 = "AB".repeat(32),
            bytes = (Doodle.MAX_BYTES + 100).toLong(),
            mime = "not-a-mime",
            width = 99999,
            height = 1024,
            filePath = "/files/doodles/a.webp",
        )
        val clean = Doodle.sanitize(meta)
        assertEquals("ab".repeat(32), clean.sha256)
        assertEquals(Doodle.MAX_BYTES.toLong(), clean.bytes)
        assertEquals(Doodle.MAX_DIM_PX, clean.width)
        assertEquals("image/webp", clean.mime)
        assertEquals(1024, clean.height)

        val encoded = DoodleMetaCodec.encode(listOf(meta, meta.copy(id = "id-2", createdAtMs = 20L)))
        val decoded = DoodleMetaCodec.decode(encoded)
        assertEquals(2, decoded.size)
        assertEquals("id-2", decoded.first().id)
        assertTrue(DoodleMetaCodec.decode(encoded).first().filePath.endsWith("a.webp"))
        assertTrue(DoodleMetaCodec.decode(null).isEmpty())
        assertTrue(DoodleMetaCodec.decode("not json").isEmpty())
        assertTrue(DoodleMetaCodec.decode("{\"format\":\"other\",\"items\":[]}").isEmpty())
        val damaged = encoded.replace("\"kind\":\"PHOTO\"", "\"kind\":\"VIDEO\"")
        assertEquals(0, DoodleMetaCodec.decode(damaged).size)
    }

    @Test
    fun `the canvas widget never reports presence while locked`() {
        assertEquals(CanvasWidget.CanvasWidgetState.LOCKED, CanvasWidget.state(locked = true, hasDoodle = true))
        assertEquals(CanvasWidget.CanvasWidgetState.LOCKED, CanvasWidget.state(locked = true, hasDoodle = false))
        assertEquals(CanvasWidget.CanvasWidgetState.READY, CanvasWidget.state(locked = false, hasDoodle = true))
        assertEquals(CanvasWidget.CanvasWidgetState.EMPTY, CanvasWidget.state(locked = false, hasDoodle = false))
        assertFalse(CanvasWidget.mayDecode(CanvasWidget.CanvasWidgetState.LOCKED))
        assertTrue(CanvasWidget.mayDecode(CanvasWidget.CanvasWidgetState.READY))
        assertFalse(CanvasWidget.mayDecode(CanvasWidget.CanvasWidgetState.EMPTY))
        assertEquals(128, CanvasWidget.bitmapEdgePx(0, 2f))
        assertEquals(256, CanvasWidget.bitmapEdgePx(128, 2f))
        assertEquals(512, CanvasWidget.bitmapEdgePx(10_000, 2f))
        assertEquals(128, CanvasWidget.bitmapEdgePx(500, 0f))
        assertTrue(CanvasWidget.bitmapEdgePx(200, 2f) <= CanvasWidget.bitmapEdgePx(300, 2f))
        assertTrue(CanvasWidget.caption("Today").contains("Today"))
        assertTrue(CanvasWidget.caption(null).isNotBlank())
    }

    @Test
    fun `the three widget request-code families are disjoint`() {
        for (id in listOf(0, 1, 42, 9_999)) {
            assertTrue("id $id", WidgetRequestCodes.disjoint(id))
            val couple = (0..7).map { WidgetRequestCodes.couple(id, it) }
            val days = (8..15).map { WidgetRequestCodes.days(id, it) }
            val canvas = (0..15).mapNotNull { WidgetRequestCodes.canvas(id, it) }
            assertEquals(8, couple.size)
            assertEquals(8, days.size)
            assertEquals(16, canvas.size)
            assertTrue((couple + days + canvas).toSet().size == couple.size + days.size + canvas.size)
        }
        assertEquals(
            WidgetRequestCodes.CANVAS_BASE + 42 * WidgetRequestCodes.SLOTS_PER_PROVIDER + 3,
            WidgetRequestCodes.canvas(42, 3),
        )
        assertNull(WidgetRequestCodes.canvas(-1, 0))
        assertNull(WidgetRequestCodes.canvas(WidgetRequestCodes.MAX_CANVAS_WIDGET_ID + 1, 0))
        assertNull(WidgetRequestCodes.canvas(1, 16))
        assertNotNull(WidgetRequestCodes.canvas(WidgetRequestCodes.MAX_CANVAS_WIDGET_ID, 15))
        assertTrue(WidgetRequestCodes.MAX_CANVAS_WIDGET_ID > 0)
    }
}
