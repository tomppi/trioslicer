package com.tomppi.enderslicer.splat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class SplatPlyCropperTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun cropSplatKeepsExactBytesInsideBoxAndSupportsInvert() {
        val src = File(tmp.root, "scene.splat")
        val pts = arrayOf(
            floatArrayOf(0f, 0f, 0f),     // inside
            floatArrayOf(0.4f, -0.3f, 0.2f), // inside
            floatArrayOf(2.0f, 0f, 0f),   // outside
            floatArrayOf(0f, -2.0f, 0f),  // outside
        )
        val raw = ByteBuffer.allocate(pts.size * 32).order(ByteOrder.LITTLE_ENDIAN)
        pts.forEachIndexed { idx, p ->
            raw.putFloat(p[0]); raw.putFloat(p[1]); raw.putFloat(p[2])
            raw.putFloat(0.05f); raw.putFloat(0.05f); raw.putFloat(0.05f)
            raw.put((10 + idx).toByte()); raw.put((20 + idx).toByte()); raw.put((30 + idx).toByte()); raw.put(0xFF.toByte())
            raw.put(128.toByte()); raw.put(128.toByte()); raw.put(128.toByte()); raw.put(0xFF.toByte())
        }
        src.writeBytes(raw.array())

        val box = SplatPlyCropper.CropBox(cx = 0.0, cy = 0.0, cz = 0.0, hx = 0.5, hy = 0.5, hz = 0.5)
        val outInside = File(tmp.root, "inside.splat")
        val resIn = SplatPlyCropper.crop(src, outInside, box)
        assertEquals(4, resIn.originalCount)
        assertEquals(2, resIn.keptCount)
        assertEquals(64L, outInside.length())
        val outBytes = outInside.readBytes()
        assertEquals(10.toByte(), outBytes[24]) // exact R byte of point 0
        assertEquals(11.toByte(), outBytes[32 + 24]) // exact R byte of point 1

        // Inverted box ("Delete Inside") keeps the 2 outer points
        val outOutside = File(tmp.root, "outside.splat")
        val resOut = SplatPlyCropper.crop(src, outOutside, box.copy(invert = true))
        assertEquals(2, resOut.keptCount)
        val outsideBytes = outOutside.readBytes()
        assertEquals(12.toByte(), outsideBytes[24])
        assertEquals(13.toByte(), outsideBytes[32 + 24])
    }

    @Test
    fun cropBinaryPlyWithPreviewTransformAndFaceRemapping() {
        val src = File(tmp.root, "mesh.ply")
        val header = """
            ply
            format binary_little_endian 1.0
            element vertex 4
            property float x
            property float y
            property float z
            property uchar red
            property uchar green
            property uchar blue
            element face 2
            property list uchar int vertex_indices
            end_header
        """.trimIndent() + "\n"

        // 4 vertices: v0, v1, v2 near (10, 20, 30), v3 far away at (100, 20, 30)
        val baos = ByteArrayOutputStream()
        baos.write(header.toByteArray(Charsets.US_ASCII))
        val vb = ByteBuffer.allocate(4 * 15).order(ByteOrder.LITTLE_ENDIAN)
        fun addV(x: Float, y: Float, z: Float, r: Int) {
            vb.putFloat(x); vb.putFloat(y); vb.putFloat(z)
            vb.put(r.toByte()); vb.put(100.toByte()); vb.put(50.toByte())
        }
        addV(10f, 20f, 30f, 1)
        addV(11f, 20f, 30f, 2)
        addV(10f, 21f, 30f, 3)
        addV(100f, 20f, 30f, 4) // outside!
        baos.write(vb.array())

        // 2 faces: (0,1,2) stays; (1,2,3) dropped because v3 is removed!
        val fb = ByteBuffer.allocate(2 * 13).order(ByteOrder.LITTLE_ENDIAN)
        fb.put(3.toByte()); fb.putInt(0); fb.putInt(1); fb.putInt(2)
        fb.put(3.toByte()); fb.putInt(1); fb.putInt(2); fb.putInt(3)
        baos.write(fb.array())
        src.writeBytes(baos.toByteArray())

        // Simulate SplatViewerActivity's PreviewTransform: off=(10, 20, 30), swapFlipYz=true
        val transform = SplatPlyCropper.PreviewTransform(10.0, 20.0, 30.0, swapFlipYz = true)
        val box = SplatPlyCropper.CropBox(cx = 0.0, cy = 0.0, cz = 0.0, hx = 5.0, hy = 5.0, hz = 5.0)
        val out = File(tmp.root, "mesh-cropped.ply")
        val res = SplatPlyCropper.crop(src, out, box, transform)
        assertEquals(4, res.originalCount)
        assertEquals(3, res.keptCount)
        assertEquals(2, res.originalFaces)
        assertEquals(1, res.keptFaces)

        val outText = String(out.readBytes(), Charsets.ISO_8859_1)
        assertTrue(outText.contains("element vertex 3\n"))
        assertTrue(outText.contains("element face 1\n"))
    }

    @Test
    fun cropAsciiPlyAndRotatedOrientedBox() {
        val src = File(tmp.root, "cloud.ply")
        src.writeText(
            """
            ply
            format ascii 1.0
            element vertex 3
            property float x
            property float y
            property float z
            end_header
            0.0 0.0 0.0
            0.8 0.8 0.0
            0.8 -0.8 0.0
            """.trimIndent() + "\n"
        )
        // Rotate box +45 deg around Z so long X axis (hx=1.3, hy=0.2) aligns with y = +x!
        val obb = SplatPlyCropper.CropBox(
            cx = 0.0, cy = 0.0, cz = 0.0,
            hx = 1.3, hy = 0.2, hz = 0.5,
            rzDeg = 45.0,
        )
        val out = File(tmp.root, "obb.ply")
        val res = SplatPlyCropper.crop(src, out, obb)
        assertEquals(3, res.originalCount)
        assertEquals(2, res.keptCount) // (0,0,0) and (0.8, 0.8, 0) are inside; (0.8, -0.8, 0) is outside!
        val lines = out.readLines()
        assertTrue(lines.contains("0.0 0.0 0.0"))
        assertTrue(lines.contains("0.8 0.8 0.0"))
        assertTrue(!lines.contains("0.8 -0.8 0.0"))
    }
}
