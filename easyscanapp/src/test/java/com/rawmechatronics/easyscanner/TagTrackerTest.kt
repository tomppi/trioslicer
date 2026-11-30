package com.rawmechatronics.easyscanner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TagTrackerTest {

    @Test
    fun a4PdfHasValidHeaderMediaBoxAndAll50UniqueIds() {
        val spec = TagSheetPdf.computeLayout(12.0)
        assertEquals(12.0, spec.tagSizeMm, 1e-6)
        assertEquals(10, spec.cols)
        assertEquals(12, spec.rows)
        assertEquals(120, spec.totalStickers)

        val bytes = TagSheetPdf.generateA4PdfBytes(12.0)
        val ascii = String(bytes, Charsets.ISO_8859_1)
        assertTrue("Missing PDF header", ascii.startsWith("%PDF-1.4\n"))
        assertTrue("Missing A4 MediaBox", ascii.contains("/MediaBox [0 0 595.276 841.890]"))
        assertTrue("Missing 100 mm scale check", ascii.contains("SCALE CHECK: verify 0-100 mm with a ruler"))
        assertTrue("Missing EOF", ascii.trimEnd().endsWith("%%EOF"))
        for (id in 0 until 50) {
            val label = String.format("#%02d", id)
            assertTrue("Missing sticker label $label", ascii.contains("($label) Tj"))
        }
    }

    @Test
    fun dict4x450CodesAreUniqueAndRotationallyDistinct() {
        val codes = TagSheetPdf.DICT_4X4_50_CODES
        assertEquals(50, codes.size)

        fun rot90(code: Int): Int {
            var out = 0
            for (r in 0 until 4) {
                for (c in 0 until 4) {
                    val srcBit = (code ushr (15 - (r * 4 + c))) and 1
                    val nr = c
                    val nc = 3 - r
                    if (srcBit == 1) out = out or (1 shl (15 - (nr * 4 + nc)))
                }
            }
            return out
        }

        val allRotations = HashSet<Int>()
        for (i in codes.indices) {
            var cur = codes[i]
            assertTrue("Code $i must not be all-black or all-white", cur != 0 && cur != 0xFFFF)
            for (rot in 0 until 4) {
                assertTrue("Collision for id=$i rot=$rot", allRotations.add(cur))
                cur = rot90(cur)
            }
        }
        assertEquals(200, allRotations.size)
    }

    @Test
    fun projectiveQuadCenterMatchesExactDiagonalIntersectionUnderPerspective() {
        // Strongly perspective-foreshortened trapezoid: top edge narrow (y=100), bottom edge wide (y=200)
        val quad = floatArrayOf(
            120f, 100f, // c0 top-left
            180f, 100f, // c1 top-right
            240f, 200f, // c2 bottom-right
            60f, 200f,  // c3 bottom-left
        )
        val (cx, cy) = TagTracker.projectiveQuadCenter(quad)
        // Symmetrical trapezoid: x = 150 exactly, but projective y is closer to top edge than 150!
        // Line c0(120,100)->c2(240,200) hits x=150 at t=(150-120)/120=0.25 -> y=125.0!
        assertEquals(150f, cx, 1e-3f)
        assertEquals(125f, cy, 1e-3f)
    }

    @Test
    fun maskLaserInPlaceRemovesPointsInsideTagAndKeepsOutside() {
        val r = FrameResult(256)
        r.data[FrameResult.H.FX] = 1000f
        r.data[FrameResult.H.FY] = 1000f
        r.data[FrameResult.H.CX] = 320f
        r.data[FrameResult.H.CY] = 240f

        var p = FrameResult.H.LEN
        // LASER_RAW (stride 2, count 3): inside (100,100), on quiet border (112,100), outside (300,300)
        r.data[p++] = FrameResult.Layer.LASER_RAW.toFloat()
        r.data[p++] = 2f
        r.data[p++] = 3f
        r.data[p++] = 100f; r.data[p++] = 100f
        r.data[p++] = 112f; r.data[p++] = 100f
        r.data[p++] = 300f; r.data[p++] = 300f

        // LASER_CAM (stride 3, count 2):
        // pt 0 projects to u = 1000*(-220/1000)+320 = 100, v = 1000*(-140/1000)+240 = 100 (INSIDE)
        // pt 1 projects to u = 1000*(0/1000)+320 = 320, v = 1000*(0/1000)+240 = 240 (OUTSIDE)
        r.data[p++] = FrameResult.Layer.LASER_CAM.toFloat()
        r.data[p++] = 3f
        r.data[p++] = 2f
        r.data[p++] = -220f; r.data[p++] = -140f; r.data[p++] = 1000f
        r.data[p++] = 0f; r.data[p++] = 0f; r.data[p++] = 1000f
        r.length = p

        val tag = TagTracker.DetectedTag(
            id = 7,
            corners = floatArrayOf(90f, 90f, 110f, 90f, 110f, 110f, 90f, 110f),
            centerX = 100f,
            centerY = 100f,
            mapState = 2,
        )
        assertTrue(TagTracker.isPointInsideTag(100f, 100f, tag))
        assertTrue(TagTracker.isPointInsideTag(112f, 100f, tag)) // inside 1.25x quiet border
        assertFalse(TagTracker.isPointInsideTag(300f, 300f, tag))

        val removed = TagTracker.maskLaserInPlace(r, listOf(tag))
        assertEquals(3, removed)

        var rawCount = 0
        var camCount = 0
        r.forEachLayer { kind, stride, count, offset ->
            if (kind == FrameResult.Layer.LASER_RAW) {
                rawCount = count
                assertEquals(300f, r.data[offset], 1e-3f)
                assertEquals(300f, r.data[offset + 1], 1e-3f)
            } else if (kind == FrameResult.Layer.LASER_CAM) {
                camCount = count
                assertEquals(0f, r.data[offset], 1e-3f)
                assertEquals(0f, r.data[offset + 1], 1e-3f)
                assertEquals(1000f, r.data[offset + 2], 1e-3f)
            }
        }
        assertEquals(1, rawCount)
        assertEquals(1, camCount)
    }

    @Test
    fun hybridModeEnumAndSnapshotSourceHelpers() {
        assertEquals(TagTracker.Mode.OFF, TagTracker.Mode.fromPref(null))
        assertEquals(TagTracker.Mode.VIO_PLUS_TAGS, TagTracker.Mode.fromPref("vio_tags"))
        assertEquals(TagTracker.Mode.TAGS_ONLY, TagTracker.Mode.fromPref("tags_only"))

        val locked = TagTracker.Snapshot(
            pose16 = DoubleArray(16),
            tags = emptyList(),
            visibleTags = 4,
            visibleMappedTags = 4,
            totalMappedTags = 8,
            reprojRmsPx = 0.32,
            detectMs = 2.1,
            frameW = 960,
            frameH = 720,
            poseSource = TagTracker.POSE_SRC_HYBRID_LOCKED,
        )
        assertTrue(locked.poseValid)
        assertTrue(locked.isHybridLocked)
        assertFalse(locked.isHybridBridging)

        val bridge = locked.copy(poseSource = TagTracker.POSE_SRC_HYBRID_BRIDGE)
        assertTrue(bridge.isHybridBridging)
        assertFalse(bridge.isHybridLocked)
    }
}
