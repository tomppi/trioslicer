package com.tomppi.splatproto

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.cos
import kotlin.math.sin

class LaserMvsFusionTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun interpolatePoseMovesCentreLinearlyAndSlerpsRotation() {
        // Pose A: identity at C = (0, 0, 0)
        val qa = doubleArrayOf(1.0, 0.0, 0.0, 0.0)
        val a = LaserMvsFusion.CameraPose(LaserMvsFusion.quatToMat(qa), doubleArrayOf(0.0, 0.0, 0.0), qa)

        // Pose B: 90 deg rotation about Z, world camera centre at C = (2, 0, 0) => t = -R * C
        val ang = Math.PI / 2.0
        val qb = doubleArrayOf(cos(ang / 2.0), 0.0, 0.0, sin(ang / 2.0))
        val rb = LaserMvsFusion.quatToMat(qb)
        val cb = doubleArrayOf(2.0, 0.0, 0.0)
        val tb = doubleArrayOf(
            -(rb[0] * cb[0] + rb[1] * cb[1] + rb[2] * cb[2]),
            -(rb[3] * cb[0] + rb[4] * cb[1] + rb[5] * cb[2]),
            -(rb[6] * cb[0] + rb[7] * cb[1] + rb[8] * cb[2]),
        )
        val b = LaserMvsFusion.CameraPose(rb, tb, qb)

        val mid = LaserMvsFusion.interpolatePose(a, b, 0.5)
        val cm = mid.centre()
        assertEquals(1.0, cm[0], 1e-6)
        assertEquals(0.0, cm[1], 1e-6)
        assertEquals(0.0, cm[2], 1e-6)

        // Rotation angle at midpoint must be 45 degrees about Z.
        val expectedW = cos(Math.PI / 8.0)
        assertEquals(expectedW, kotlin.math.abs(mid.q[0]), 1e-6)
    }

    @Test
    fun estimateLaserScaleRecoversKnownMetricScaleFactor() {
        val intr = Intrinsics(640, 480, 500.0, 500.0, 320.0, 240.0, 0.0, 0.0, 0.0, 0.0, 0.0, true)
        val q = doubleArrayOf(1.0, 0.0, 0.0, 0.0)
        val pose = LaserMvsFusion.CameraPose(LaserMvsFusion.quatToMat(q), doubleArrayOf(0.0, 0.0, 0.0), q)

        // Suppose MVS world has a plane at z = 0.50 m, while true metric laser measures z = 0.75 m.
        // True scale factor should be 0.75 / 0.50 = 1.50.
        val gridCount = 20 * 20
        val worldXyz = FloatArray(gridCount * 6)
        val laserCamM = FloatArray(gridCount * 3)
        var k = 0
        for (iy in 0 until 20) {
            for (ix in 0 until 20) {
                val u = 160.0 + ix * 16.0
                val v = 120.0 + iy * 12.0
                val rx = (u - intr.cx) / intr.fx
                val ry = (v - intr.cy) / intr.fy
                val zMvs = 0.50
                val zLaser = 0.75
                worldXyz[k * 6] = (rx * zMvs).toFloat()
                worldXyz[k * 6 + 1] = (ry * zMvs).toFloat()
                worldXyz[k * 6 + 2] = zMvs.toFloat()
                worldXyz[k * 6 + 5] = -1f
                laserCamM[k * 3] = (rx * zLaser).toFloat()
                laserCamM[k * 3 + 1] = (ry * zLaser).toFloat()
                laserCamM[k * 3 + 2] = zLaser.toFloat()
                k++
            }
        }
        val lf = LaserMvsFusion.LaserFrame(0, 1_000_000L, pose, laserCamM, null, pose)
        val scale = LaserMvsFusion.estimateLaserScale(listOf(lf), worldXyz, 6, gridCount, intr)
        assertEquals(1.5, scale, 0.03)
    }

    @Test
    fun readParallaxPlyAndLaserInitProduceValidBinaryOutputs() {
        val scanDir = tmp.newFolder("scan-test")
        val sparseDir = File(scanDir, "sparse/0").apply { mkdirs() }
        val imagesDir = File(scanDir, "images").apply { mkdirs() }
        val hybridLaserDir = File(scanDir, "hybrid/laser").apply { mkdirs() }

        // Write a 3-point binary dense.ply (Parallax 27-byte format).
        val densePly = File(scanDir, "dense.ply")
        val hdr = "ply\nformat binary_little_endian 1.0\n" +
            "element vertex 3\n" +
            "property float x\nproperty float y\nproperty float z\n" +
            "property float nx\nproperty float ny\nproperty float nz\n" +
            "property uchar red\nproperty uchar green\nproperty uchar blue\nend_header\n"
        FileOutputStream(densePly).use { os ->
            os.write(hdr.toByteArray(Charsets.US_ASCII))
            val bb = ByteBuffer.allocate(3 * 27).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until 3) {
                bb.putFloat(i * 0.1f); bb.putFloat(0.2f); bb.putFloat(0.5f)
                bb.putFloat(0f); bb.putFloat(0f); bb.putFloat(-1f)
                bb.put((50 + i * 20).toByte()); bb.put(120.toByte()); bb.put(200.toByte())
            }
            os.write(bb.array())
        }
        val cloud = LaserMvsFusion.readParallaxPly(densePly)
        assertNotNull(cloud)
        assertEquals(3, cloud!!.count)
        assertTrue(cloud.hasNormals)
        assertEquals(0.2f, cloud.xyzNxyz[1], 1e-6f)
        assertEquals(-1f, cloud.xyzNxyz[5], 1e-6f)
        assertEquals(70, cloud.rgb[3].toInt() and 0xFF)

        // Write COLMAP cameras.txt + images.txt with 2 keyframes (frame 0 at x=0, frame 10 at x=0.2 m).
        File(sparseDir, "cameras.txt").writeText("1 PINHOLE 640 480 500 500 320 240\n")
        File(sparseDir, "images.txt").writeText(
            "1 1 0 0 0 0 0 0 1 f00000.jpg\n\n" +
                "2 1 0 0 0 -0.2 0 0 1 f00010.jpg\n\n",
        )
        // Laser frame at frame 5 (halfway between frame 0 and frame 10 => camera centre x = 0.1 m).
        val f5 = File(hybridLaserDir, "f00005.f32")
        val lbb = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
        lbb.putFloat(0f); lbb.putFloat(0f); lbb.putFloat(500f) // 0.5 m in front of camera
        f5.writeBytes(lbb.array())

        val hybridJson = JSONObject()
            .put(
                "images",
                JSONArray()
                    .put(JSONObject().put("file", "f00000.jpg").put("frame", 0).put("sensor_timestamp_ns", 1_000_000_000L))
                    .put(JSONObject().put("file", "f00010.jpg").put("frame", 10).put("sensor_timestamp_ns", 2_000_000_000L)),
            )
            .put(
                "laser_frames",
                JSONArray()
                    .put(JSONObject().put("frame", 5).put("sensor_timestamp_ns", 1_500_000_000L).put("laser", "hybrid/laser/f00005.f32")),
            )
        File(scanDir, "hybrid/hybrid.json").writeText(hybridJson.toString())

        val initPly = File(scanDir, "init.ply")
        assertTrue(LaserInit.build(Scan(scanDir), initPly))
        assertTrue(initPly.isFile && initPly.length() > 100L)

        // Verify LaserInit -> Cross3dgsCheckpoint round-trip includes 1 laser + 3 dense MVS points,
        // placing frame 5's laser point at world (0.1, 0.0, 0.5).
        val chk = File(scanDir, "init.d3gs")
        assertTrue(Cross3dgsCheckpoint.fromPly(initPly, chk))
        assertEquals(4, Cross3dgsCheckpoint.readCount(chk))
        val cb = ByteBuffer.wrap(chk.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        // Header is 16 bytes; first Gaussian mean (laser point: x, y, z, pad) is at offset 16.
        assertEquals(0.1f, cb.getFloat(16), 1e-4f)
        assertEquals(0.0f, cb.getFloat(20), 1e-4f)
        assertEquals(0.5f, cb.getFloat(24), 1e-4f)
        // Tight laser linear scale (0.0012 m) sits in scales_opacity right after 4 means (offset 16 + 4*16 = 80).
        assertEquals(0.0012f, cb.getFloat(80), 1e-5f)
    }

    @Test
    fun estimateLaserScaleHandlesLargeColmapScaleFactor() {
        val intr = Intrinsics(640, 480, 500.0, 500.0, 320.0, 240.0, 0.0, 0.0, 0.0, 0.0, 0.0, true)
        val q = doubleArrayOf(1.0, 0.0, 0.0, 0.0)
        val pose = LaserMvsFusion.CameraPose(LaserMvsFusion.quatToMat(q), doubleArrayOf(0.0, 0.0, 0.0), q)

        // COLMAP arbitrary scale is 8x smaller than metric (z_colmap = 0.10, z_laser = 0.80 => scale = 8.0).
        val gridCount = 20 * 20
        val worldXyz = FloatArray(gridCount * 6)
        val laserCamM = FloatArray(gridCount * 3)
        var k = 0
        for (iy in 0 until 20) {
            for (ix in 0 until 20) {
                val u = 160.0 + ix * 16.0
                val v = 120.0 + iy * 12.0
                val rx = (u - intr.cx) / intr.fx
                val ry = (v - intr.cy) / intr.fy
                val zColmap = 0.10
                val zLaser = 0.80
                worldXyz[k * 6] = (rx * zColmap).toFloat()
                worldXyz[k * 6 + 1] = (ry * zColmap).toFloat()
                worldXyz[k * 6 + 2] = zColmap.toFloat()
                laserCamM[k * 3] = (rx * zLaser).toFloat()
                laserCamM[k * 3 + 1] = (ry * zLaser).toFloat()
                laserCamM[k * 3 + 2] = zLaser.toFloat()
                k++
            }
        }
        val lf = LaserMvsFusion.LaserFrame(0, 1_000_000L, pose, laserCamM, null, pose)
        val scale = LaserMvsFusion.estimateLaserScale(listOf(lf), worldXyz, 6, gridCount, intr)
        assertEquals(8.0, scale, 0.15)
    }

    @Test
    fun laserInitAppliesEstimatedColmapScaleToMetricLaserPoints() {
        val scanDir = tmp.newFolder("scan-scaled")
        val sparseDir = File(scanDir, "sparse/0").apply { mkdirs() }
        File(scanDir, "images").mkdirs()
        val hybridLaserDir = File(scanDir, "hybrid/laser").apply { mkdirs() }

        // COLMAP world is at 0.5x metric scale: dense plane sits at z = 0.25 while metric laser reads z = 0.50 m.
        val count = 100
        val densePly = File(scanDir, "dense.ply")
        val hdr = "ply\nformat binary_little_endian 1.0\n" +
            "element vertex $count\n" +
            "property float x\nproperty float y\nproperty float z\n" +
            "property float nx\nproperty float ny\nproperty float nz\n" +
            "property uchar red\nproperty uchar green\nproperty uchar blue\nend_header\n"
        val lbb = ByteBuffer.allocate(count * 12).order(ByteOrder.LITTLE_ENDIAN)
        FileOutputStream(densePly).use { os ->
            os.write(hdr.toByteArray(Charsets.US_ASCII))
            val bb = ByteBuffer.allocate(count * 27).order(ByteOrder.LITTLE_ENDIAN)
            for (iy in 0 until 10) {
                for (ix in 0 until 10) {
                    val u = 220.0 + ix * 20.0
                    val v = 140.0 + iy * 20.0
                    val rx = (u - 320.0) / 500.0
                    val ry = (v - 240.0) / 500.0
                    bb.putFloat((rx * 0.25).toFloat()); bb.putFloat((ry * 0.25).toFloat()); bb.putFloat(0.25f)
                    bb.putFloat(0f); bb.putFloat(0f); bb.putFloat(-1f)
                    bb.put(180.toByte()); bb.put(180.toByte()); bb.put(180.toByte())
                    // Laser stored in millimetres at z = 500 mm (0.50 m).
                    lbb.putFloat((rx * 500.0).toFloat()); lbb.putFloat((ry * 500.0).toFloat()); lbb.putFloat(500f)
                }
            }
            os.write(bb.array())
        }
        File(sparseDir, "cameras.txt").writeText("1 PINHOLE 640 480 500 500 320 240\n")
        File(sparseDir, "images.txt").writeText("1 1 0 0 0 0 0 0 1 f00000.jpg\n\n")
        File(hybridLaserDir, "f00000.f32").writeBytes(lbb.array())
        val hybridJson = JSONObject()
            .put("images", JSONArray().put(JSONObject().put("file", "f00000.jpg").put("frame", 0).put("sensor_timestamp_ns", 1_000_000_000L)))
            .put("laser_frames", JSONArray().put(JSONObject().put("frame", 0).put("sensor_timestamp_ns", 1_000_000_000L).put("laser", "hybrid/laser/f00000.f32")))
        File(scanDir, "hybrid/hybrid.json").writeText(hybridJson.toString())

        val initPly = File(scanDir, "init.ply")
        assertTrue(LaserInit.build(Scan(scanDir), initPly))
        val chk = File(scanDir, "init.d3gs")
        assertTrue(Cross3dgsCheckpoint.fromPly(initPly, chk))
        // Combined seed includes both BA-scaled laser points AND dense MVS points.
        assertEquals(count * 2, Cross3dgsCheckpoint.readCount(chk))
        val cb = ByteBuffer.wrap(chk.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        // Z of first Gaussian (laser) must land at COLMAP's 0.25 (not metric 0.50)!
        assertEquals(0.25f, cb.getFloat(24), 0.01f)
        // Z of dense MVS Gaussian (index = count) also lands at COLMAP's 0.25!
        assertEquals(0.25f, cb.getFloat(16 + count * 16 + 8), 0.01f)
    }

    private fun poseFromCentreAndYawZ(cx: Double, cy: Double, cz: Double, yawRad: Double): LaserMvsFusion.CameraPose {
        val q = doubleArrayOf(cos(yawRad / 2.0), 0.0, 0.0, sin(yawRad / 2.0))
        val r = LaserMvsFusion.quatToMat(q)
        val t = doubleArrayOf(
            -(r[0] * cx + r[1] * cy + r[2] * cz),
            -(r[3] * cx + r[4] * cy + r[5] * cz),
            -(r[6] * cx + r[7] * cy + r[8] * cz),
        )
        return LaserMvsFusion.CameraPose(r, t, q)
    }

    private fun poseToRowMajor16(p: LaserMvsFusion.CameraPose): String = listOf(
        p.r[0], p.r[1], p.r[2], p.t[0],
        p.r[3], p.r[4], p.r[5], p.t[1],
        p.r[6], p.r[7], p.r[8], p.t[2],
        0.0, 0.0, 0.0, 1.0,
    ).joinToString(" ")

    @Test
    fun vioAnchoredInterpolationRecoversCurvedMotionUnderArbitraryWorldOffset() {
        // True camera follows a curved arc in BA world:
        //   A (t=0): C=(0.0, 0.0, 0.0), yaw=0
        //   M (t=0.5): C=(0.10, 0.08, 0.02), yaw=20 deg  <-- 8 cm curved detour off the straight chord!
        //   B (t=1): C=(0.20, 0.0, 0.0), yaw=30 deg
        val baA = poseFromCentreAndYawZ(0.0, 0.0, 0.0, 0.0)
        val baMTrue = poseFromCentreAndYawZ(0.10, 0.08, 0.02, Math.toRadians(20.0))
        val baB = poseFromCentreAndYawZ(0.20, 0.0, 0.0, Math.toRadians(30.0))

        // VIO observes the exact same motion in a completely different world frame:
        // rotated 90 deg around Z and shifted by (+1.5, -2.0, +0.4) m!
        val qWorld = doubleArrayOf(cos(Math.PI / 4.0), 0.0, 0.0, sin(Math.PI / 4.0))
        val rw = LaserMvsFusion.quatToMat(qWorld)
        fun toVioWorld(ba: LaserMvsFusion.CameraPose): LaserMvsFusion.CameraPose {
            // R_vio = R_ba * R_w, C_vio = R_w^T * C_ba + origin
            val rVio = DoubleArray(9)
            for (i in 0 until 3) for (j in 0 until 3) {
                rVio[i * 3 + j] = ba.r[i * 3] * rw[j] + ba.r[i * 3 + 1] * rw[3 + j] + ba.r[i * 3 + 2] * rw[6 + j]
            }
            val c = ba.centre()
            val cv = doubleArrayOf(
                rw[0] * c[0] + rw[3] * c[1] + rw[6] * c[2] + 1.5,
                rw[1] * c[0] + rw[4] * c[1] + rw[7] * c[2] - 2.0,
                rw[2] * c[0] + rw[5] * c[1] + rw[8] * c[2] + 0.4,
            )
            val tVio = doubleArrayOf(
                -(rVio[0] * cv[0] + rVio[1] * cv[1] + rVio[2] * cv[2]),
                -(rVio[3] * cv[0] + rVio[4] * cv[1] + rVio[5] * cv[2]),
                -(rVio[6] * cv[0] + rVio[7] * cv[1] + rVio[8] * cv[2]),
            )
            return LaserMvsFusion.CameraPose(rVio, tVio, LaserMvsFusion.matToQuat(rVio))
        }

        val vioA = toVioWorld(baA)
        val vioM = toVioWorld(baMTrue)
        val vioB = toVioWorld(baB)

        val recovered = LaserMvsFusion.interpolatePoseVioAnchored(baA, baB, vioA, vioB, vioM, 0.5, 1.0)
        assertNotNull(recovered)
        val cm = recovered!!.centre()
        // Curved detour (0.10, 0.08, 0.02) recovered to sub-micron accuracy (linear SLERP would give y=0.00!).
        assertEquals(0.10, cm[0], 1e-6)
        assertEquals(0.08, cm[1], 1e-6)
        assertEquals(0.02, cm[2], 1e-6)
        for (i in 0 until 9) assertEquals(baMTrue.r[i], recovered.r[i], 1e-6)
    }

    @Test
    fun vioAnchoredInterpolationRejectsCorruptedVioJumpAndFallsBackInLoader() {
        val baA = poseFromCentreAndYawZ(0.0, 0.0, 0.0, 0.0)
        val baB = poseFromCentreAndYawZ(0.10, 0.0, 0.0, 0.0)
        // VIO suffered a 45-degree glitch between A and B -> sanity gate must return null.
        val vioA = poseFromCentreAndYawZ(0.0, 0.0, 0.0, 0.0)
        val vioM = poseFromCentreAndYawZ(0.05, 0.0, 0.0, Math.toRadians(22.0))
        val vioB = poseFromCentreAndYawZ(0.10, 0.0, 0.0, Math.toRadians(45.0))
        val rejected = LaserMvsFusion.interpolatePoseVioAnchored(baA, baB, vioA, vioB, vioM, 0.5, 1.0)
        assertEquals(null, rejected)
    }

    @Test
    fun loadBaLaserFramesUsesVioAnchoringForIntermediateLaserFrames() {
        val scanDir = tmp.newFolder("scan-vio-anchor")
        val sparseDir = File(scanDir, "sparse/0").apply { mkdirs() }
        File(scanDir, "images").mkdirs()
        val hybridLaserDir = File(scanDir, "hybrid/laser").apply { mkdirs() }

        val ba0 = poseFromCentreAndYawZ(0.0, 0.0, 0.0, 0.0)
        val ba5True = poseFromCentreAndYawZ(0.10, 0.06, 0.0, 0.0) // 6 cm curved arc off chord
        val ba10 = poseFromCentreAndYawZ(0.20, 0.0, 0.0, 0.0)

        File(sparseDir, "cameras.txt").writeText("1 PINHOLE 640 480 500 500 320 240\n")
        File(sparseDir, "images.txt").writeText(
            "1 1 0 0 0 0 0 0 1 f00000.jpg\n\n" +
                "2 1 0 0 0 -0.2 0 0 1 f00010.jpg\n\n",
        )
        val f5 = File(hybridLaserDir, "f00005.f32")
        val lbb = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
        lbb.putFloat(0f); lbb.putFloat(0f); lbb.putFloat(400f)
        f5.writeBytes(lbb.array())

        val hybridJson = JSONObject()
            .put(
                "images",
                JSONArray()
                    .put(JSONObject().put("file", "f00000.jpg").put("frame", 0).put("sensor_timestamp_ns", 1_000_000_000L).put("vio_pose16", poseToRowMajor16(ba0)))
                    .put(JSONObject().put("file", "f00010.jpg").put("frame", 10).put("sensor_timestamp_ns", 2_000_000_000L).put("vio_pose16", poseToRowMajor16(ba10))),
            )
            .put(
                "laser_frames",
                JSONArray()
                    .put(JSONObject().put("frame", 5).put("sensor_timestamp_ns", 1_500_000_000L).put("laser", "hybrid/laser/f00005.f32").put("vio_pose16", poseToRowMajor16(ba5True))),
            )
        File(scanDir, "hybrid/hybrid.json").writeText(hybridJson.toString())

        val poses = LaserMvsFusion.readColmapPoses(File(sparseDir, "images.txt"))!!
        val frames = LaserMvsFusion.loadBaLaserFramesTyped(Scan(scanDir), poses, scale = 1.0, vioToPoseScale = 1.0)
        assertEquals(1, frames.size)
        assertTrue("intermediate frame with valid VIO must be VIO-anchored", frames[0].vioAnchored)
        val c = frames[0].pose.centre()
        assertEquals(0.10, c[0], 1e-5)
        assertEquals(0.06, c[1], 1e-5)
        assertEquals(0.0, c[2], 1e-5)
    }

    @Test
    fun filterLaserFramesByMasksRemovesBackgroundLaserAndKeepsObject() {
        val intr = Intrinsics(100, 100, 100.0, 100.0, 50.0, 50.0, 0.0, 0.0, 0.0, 0.0, 0.0, true)
        val identity = poseFromCentreAndYawZ(0.0, 0.0, 0.0, 0.0)
        // Mask with foreground circle/box at centre x in [30..70], y in [30..70].
        val mask = ByteArray(100 * 100) { idx ->
            val x = idx % 100
            val y = idx / 100
            if (x in 30..70 && y in 30..70) 1 else 0
        }
        val views = listOf(LaserMvsFusion.MaskView(identity, mask, 100, 100))

        // Build 60 foreground points (u=50, v=50 => x=0, y=0, z=0.5) and 40 background desk points (u=10, v=50 => x=-0.2, y=0, z=0.5).
        val pts = FloatArray((60 + 40) * 3)
        for (i in 0 until 60) {
            pts[i * 3] = 0.0f
            pts[i * 3 + 1] = 0.0f
            pts[i * 3 + 2] = 0.5f
        }
        for (i in 60 until 100) {
            pts[i * 3] = -0.2f
            pts[i * 3 + 1] = 0.0f
            pts[i * 3 + 2] = 0.5f
        }
        val lf = LaserMvsFusion.LaserFrame(0, 1_000_000L, identity, pts, null, identity)
        val (filtered, applied) = LaserMvsFusion.filterLaserFramesByMasks(listOf(lf), views, intr)
        assertTrue("mask filter must be applied when foreground points survive", applied)
        assertEquals(1, filtered.size)
        assertEquals(60, filtered[0].pointsCamM.size / 3)
    }

    @Test
    fun pickCleanestRgbAvoidsRedAndGreenLaserGlareAndWhiteCore() {
        val redLaser = 0xFF1A14
        val greenLaser = 0x18FF20
        val blownWhite = 0xFFFFFF
        val naturalWood = 0x8A6C52

        assertTrue(LaserMvsFusion.laserGlareScore(redLaser) > 150)
        assertTrue(LaserMvsFusion.laserGlareScore(greenLaser) > 150)
        assertTrue(LaserMvsFusion.laserGlareScore(blownWhite) >= 120)
        assertEquals(0, LaserMvsFusion.laserGlareScore(naturalWood))
        assertEquals(naturalWood, LaserMvsFusion.pickCleanestRgb(intArrayOf(redLaser, blownWhite, naturalWood)))
        assertEquals(naturalWood, LaserMvsFusion.pickCleanestRgb(intArrayOf(greenLaser, naturalWood, redLaser)))
    }

    @Test
    fun loadBaLaserFramesBridgesWide150FrameGapBetweenHdStills() {
        val scanDir = tmp.newFolder("scan-hd-wide-gap")
        val sparseDir = File(scanDir, "sparse/0").apply { mkdirs() }
        val imagesDir = File(scanDir, "images").apply { mkdirs() }
        val hybridLaserDir = File(scanDir, "hybrid/laser").apply { mkdirs() }

        File(imagesDir, "s0000.jpg").writeBytes(byteArrayOf(1, 2, 3))
        File(imagesDir, "s0001.jpg").writeBytes(byteArrayOf(1, 2, 3))
        File(sparseDir, "cameras.txt").writeText("1 PINHOLE 2048 1536 1600 1600 1024 768\n")
        File(sparseDir, "images.txt").writeText(
            "1 1 0 0 0 0 0 0 1 s0000.jpg\n\n" +
                "2 1 0 0 0 -0.2 0 0 1 s0001.jpg\n\n",
        )
        val f75 = File(hybridLaserDir, "f00075.f32")
        val lbb = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
        lbb.putFloat(0f); lbb.putFloat(0f); lbb.putFloat(400f)
        f75.writeBytes(lbb.array())

        val ba0 = poseFromCentreAndYawZ(0.0, 0.0, 0.0, 0.0)
        val ba75 = poseFromCentreAndYawZ(0.10, 0.04, 0.0, 0.0)
        val ba150 = poseFromCentreAndYawZ(0.20, 0.0, 0.0, 0.0)

        val hybridJson = JSONObject()
            .put(
                "images",
                JSONArray()
                    .put(JSONObject().put("file", "s0000.jpg").put("frame", 0).put("sensor_timestamp_ns", 1_000_000_000L).put("vio_pose16", poseToRowMajor16(ba0)))
                    .put(JSONObject().put("file", "s0001.jpg").put("frame", 150).put("sensor_timestamp_ns", 6_000_000_000L).put("vio_pose16", poseToRowMajor16(ba150))),
            )
            .put(
                "laser_frames",
                JSONArray()
                    .put(JSONObject().put("frame", 75).put("sensor_timestamp_ns", 3_500_000_000L).put("laser", "hybrid/laser/f00075.f32").put("vio_pose16", poseToRowMajor16(ba75))),
            )
        File(scanDir, "hybrid/hybrid.json").writeText(hybridJson.toString())

        val poses = LaserMvsFusion.readColmapPoses(File(sparseDir, "images.txt"))!!
        val frames = LaserMvsFusion.loadBaLaserFramesTyped(Scan(scanDir), poses, scale = 1.0, vioToPoseScale = 1.0)
        assertEquals("wide 150-frame gap between HD stills must still resolve laser frame", 1, frames.size)
        assertTrue(frames[0].vioAnchored)
        assertEquals(2, frames[0].colorSources.size)
        val c = frames[0].pose.centre()
        assertEquals(0.10, c[0], 1e-5)
        assertEquals(0.04, c[1], 1e-5)
    }

    @Test
    fun pipelineSettingsDefaultsUseMaximumQualitySpec() {
        val s = PipelineSettings()
        assertEquals(1600, s.sfmFeatureSide)
        assertEquals(6000, s.sfmMaxFeatures)
        assertEquals(1280, s.sfmDenseMaxSide)
        assertEquals(64, s.sfmDenseMaxImages)
        assertEquals(960, s.maxResolution)
        assertEquals(0.5f, s.fusionVoxelMm, 1e-6f)
    }

    @Test
    fun readCross3dgsSurfelsExtractsMetricCameraOrientedSurfelsAndDropsFloaters() {
        val splatPly = tmp.newFile("trained-splat.ply")
        val validCount = 20
        val transparentCount = 5
        val giantCount = 3
        val total = validCount + transparentCount + giantCount
        val header = "ply\nformat binary_little_endian 1.0\n" +
            "element vertex $total\n" +
            "property float x\nproperty float y\nproperty float z\n" +
            "property float scale_0\nproperty float scale_1\nproperty float scale_2\n" +
            "property float rot_0\nproperty float rot_1\nproperty float rot_2\nproperty float rot_3\n" +
            "property float opacity\n" +
            "property float f_dc_0\nproperty float f_dc_1\nproperty float f_dc_2\n" +
            "end_header\n"
        val logTangent = kotlin.math.ln(0.002f) // 2 mm in COLMAP -> 4 mm at laserScale=2.0 (> 1.2 * 0.5 mm voxel)
        val logNormal = kotlin.math.ln(0.0002f) // shortest axis is local Z
        val logGiant = kotlin.math.ln(0.25f)    // 0.5 m at laserScale=2.0 -> rejected giant fog
        val shRed = ((200f / 255f) - 0.5f) / 0.28209479f
        val shGrn = ((100f / 255f) - 0.5f) / 0.28209479f
        val shBlu = ((50f / 255f) - 0.5f) / 0.28209479f

        FileOutputStream(splatPly).use { os ->
            os.write(header.toByteArray(Charsets.US_ASCII))
            val bb = ByteBuffer.allocate(total * 14 * 4).order(ByteOrder.LITTLE_ENDIAN)
            // 20 flat opaque Gaussians on a wall at COLMAP z = 0.25 (identity quat -> local +Z points away from cam)
            for (i in 0 until validCount) {
                val x = -0.05f + (i % 5) * 0.025f
                val y = -0.04f + (i / 5) * 0.025f
                bb.putFloat(x); bb.putFloat(y); bb.putFloat(0.25f)
                bb.putFloat(logTangent); bb.putFloat(logTangent); bb.putFloat(logNormal)
                bb.putFloat(1f); bb.putFloat(0f); bb.putFloat(0f); bb.putFloat(0f)
                bb.putFloat(2.5f) // sigmoid(2.5) ~ 0.92
                bb.putFloat(shRed); bb.putFloat(shGrn); bb.putFloat(shBlu)
            }
            // 5 transparent Gaussians -> must be dropped
            for (i in 0 until transparentCount) {
                bb.putFloat(0f); bb.putFloat(0f); bb.putFloat(0.25f)
                bb.putFloat(logTangent); bb.putFloat(logTangent); bb.putFloat(logNormal)
                bb.putFloat(1f); bb.putFloat(0f); bb.putFloat(0f); bb.putFloat(0f)
                bb.putFloat(-4.0f) // sigmoid(-4) ~ 0.018
                bb.putFloat(0f); bb.putFloat(0f); bb.putFloat(0f)
            }
            // 3 giant fog Gaussians -> must be dropped by scale filter
            for (i in 0 until giantCount) {
                bb.putFloat(0f); bb.putFloat(0f); bb.putFloat(0.25f)
                bb.putFloat(logGiant); bb.putFloat(logGiant); bb.putFloat(logGiant)
                bb.putFloat(1f); bb.putFloat(0f); bb.putFloat(0f); bb.putFloat(0f)
                bb.putFloat(2.5f)
                bb.putFloat(0f); bb.putFloat(0f); bb.putFloat(0f)
            }
            os.write(bb.array())
        }

        // Camera at origin looking along +Z (R = I, t = 0).
        val camPose = LaserMvsFusion.CameraPose(
            doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0),
            doubleArrayOf(0.0, 0.0, 0.0),
            doubleArrayOf(1.0, 0.0, 0.0, 0.0),
        )
        val intr = Intrinsics(640, 480, 500.0, 500.0, 320.0, 240.0, 0.0, 0.0, 0.0, 0.0, 0.0, true)
        val surfels = LaserMvsFusion.readCross3dgsSurfels(
            splatPly = splatPly,
            poses = mapOf("f0.jpg" to camPose),
            intr = intr,
            laserScale = 2.0,
            maskViews = emptyList(),
            voxelM = 0.0005f,
        )
        assertNotNull(surfels)
        // Each of the 20 valid flat Gaussians expands into center + 4 tangent disk samples = 100 surfels.
        assertEquals(validCount * 5, surfels!!.count)
        assertTrue(surfels.hasNormals)
        for (i in 0 until surfels.count) {
            val z = surfels.xyzNxyz[i * 6 + 2]
            val nz = surfels.xyzNxyz[i * 6 + 5]
            // Metric Z = 0.25 * laserScale(2.0) = 0.50 m
            assertEquals(0.50f, z, 1e-4f)
            // Normal flipped to point outward toward the camera at origin (0, 0, 0) -> nz = -1
            assertTrue("expected camera-facing normal nz < -0.95, got $nz", nz < -0.95f)
        }
        assertEquals(200, surfels.rgb[0].toInt() and 0xFF)
        assertEquals(100, surfels.rgb[1].toInt() and 0xFF)
        assertEquals(50, surfels.rgb[2].toInt() and 0xFF)
    }

    @Test
    fun loadBaLaserFramesTreatsMetricBoardPoseAsMetresNotMillimetres() {
        val scanDir = tmp.newFolder("scan-metric-board-pose")
        val sparseDir = File(scanDir, "sparse/0").apply { mkdirs() }
        val imagesDir = File(scanDir, "images").apply { mkdirs() }
        val hybridLaserDir = File(scanDir, "hybrid/laser").apply { mkdirs() }

        File(imagesDir, "s0000.jpg").writeBytes(byteArrayOf(1, 2, 3))
        File(imagesDir, "s0001.jpg").writeBytes(byteArrayOf(1, 2, 3))
        File(sparseDir, "cameras.txt").writeText("1 PINHOLE 640 480 500 500 320 240\n")

        // Camera starts far from VIO origin (0.30, 0.20, 0.0) so a 0.001x bug teleports by >30 cm!
        val ba0 = poseFromCentreAndYawZ(0.30, 0.20, 0.0, 0.0)
        val ba50 = poseFromCentreAndYawZ(0.40, 0.28, 0.0, 0.0) // 8 cm curved detour
        val ba100 = poseFromCentreAndYawZ(0.50, 0.20, 0.0, 0.0)

        fun colmapRow(id: Int, p: LaserMvsFusion.CameraPose, name: String): String =
            "$id ${p.q[0]} ${p.q[1]} ${p.q[2]} ${p.q[3]} ${p.t[0]} ${p.t[1]} ${p.t[2]} 1 $name\n\n"
        File(sparseDir, "images.txt").writeText(
            colmapRow(1, ba0, "s0000.jpg") + colmapRow(2, ba100, "s0001.jpg"),
        )
        val f50 = File(hybridLaserDir, "f00050.f32")
        val lbb = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
        lbb.putFloat(0f); lbb.putFloat(0f); lbb.putFloat(400f)
        f50.writeBytes(lbb.array())

        // Mirrors real EasyScanner HD Fusion hybrid.json: images have vio_pose16 + board_pose16 (metres),
        // while intermediate laser_frames have vio_pose16=null and metric VIO in board_pose16!
        val hybridJson = JSONObject()
            .put(
                "images",
                JSONArray()
                    .put(
                        JSONObject().put("file", "s0000.jpg").put("frame", 0).put("sensor_timestamp_ns", 1_000_000_000L)
                            .put("vio_pose16", poseToRowMajor16(ba0)).put("board_pose16", poseToRowMajor16(ba0)),
                    )
                    .put(
                        JSONObject().put("file", "s0001.jpg").put("frame", 100).put("sensor_timestamp_ns", 4_000_000_000L)
                            .put("vio_pose16", poseToRowMajor16(ba100)).put("board_pose16", poseToRowMajor16(ba100)),
                    ),
            )
            .put(
                "laser_frames",
                JSONArray()
                    .put(
                        JSONObject().put("frame", 50).put("sensor_timestamp_ns", 2_500_000_000L)
                            .put("laser", "hybrid/laser/f00050.f32")
                            .put("board_pose16", poseToRowMajor16(ba50))
                            .put("vio_pose16", JSONObject.NULL),
                    ),
            )
        File(scanDir, "hybrid/hybrid.json").writeText(hybridJson.toString())

        val poses = LaserMvsFusion.readColmapPoses(File(sparseDir, "images.txt"))!!
        val frames = LaserMvsFusion.loadBaLaserFramesTyped(Scan(scanDir), poses, scale = 1.0, vioToPoseScale = 1.0)
        assertEquals(1, frames.size)
        assertTrue("intermediate metric board_pose16 frame must be VIO-anchored", frames[0].vioAnchored)
        val c = frames[0].pose.centre()
        assertEquals(0.40, c[0], 1e-4)
        assertEquals(0.28, c[1], 1e-4)
        assertEquals(0.00, c[2], 1e-4)
    }

    @Test
    fun surfaceGateKeepsOnObjectLaserAndDropsStrayPointsAndDriftedFrames() {
        // Build a 600-point BA dense surface patch at z = 0.40 m, x in [-0.05..0.05], y in [-0.05..0.05].
        val count = 600
        val xyzNxyz = FloatArray(count * 6)
        val rgb = ByteArray(count * 3)
        for (i in 0 until count) {
            val ix = i % 30
            val iy = i / 30
            xyzNxyz[i * 6] = -0.05f + ix * (0.10f / 29f)
            xyzNxyz[i * 6 + 1] = -0.05f + iy * (0.10f / 19f)
            xyzNxyz[i * 6 + 2] = 0.40f
            xyzNxyz[i * 6 + 5] = -1f
        }
        val dense = LaserMvsFusion.DenseCloud(xyzNxyz, rgb, count, true)
        val idPose = LaserMvsFusion.CameraPose(
            doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0),
            doubleArrayOf(0.0, 0.0, 0.0),
            doubleArrayOf(1.0, 0.0, 0.0, 0.0),
        )
        // Good frame: 8 points on object (z=0.402 m) + 2 far-table points (y=0.35 m) -> keeps the 8 on-object pts!
        val goodPts = FloatArray(10 * 3)
        for (i in 0 until 8) {
            goodPts[i * 3] = 0f; goodPts[i * 3 + 1] = -0.02f + i * 0.005f; goodPts[i * 3 + 2] = 0.402f
        }
        goodPts[8 * 3] = 0f; goodPts[8 * 3 + 1] = 0.35f; goodPts[8 * 3 + 2] = 0.40f
        goodPts[9 * 3] = 0f; goodPts[9 * 3 + 1] = -0.35f; goodPts[9 * 3 + 2] = 0.40f

        // Drifted frame: 9 points 8 cm off the object (z=0.48 m) + 1 accidental hit -> entire frame rejected!
        val driftedPts = FloatArray(10 * 3)
        for (i in 0 until 9) {
            driftedPts[i * 3] = 0f; driftedPts[i * 3 + 1] = -0.02f + i * 0.005f; driftedPts[i * 3 + 2] = 0.48f
        }
        driftedPts[9 * 3] = 0f; driftedPts[9 * 3 + 1] = 0f; driftedPts[9 * 3 + 2] = 0.40f

        val frames = listOf(
            LaserMvsFusion.LaserFrame(1, 100L, idPose, goodPts, null, null),
            LaserMvsFusion.LaserFrame(2, 200L, idPose, driftedPts, null, null),
        )
        val (kept, gated) = LaserMvsFusion.filterLaserFramesBySurface(frames, dense, splatSurfels = null, cellM = 0.010, minFrameInlierFrac = 0.45)
        assertTrue(gated)
        assertEquals("drifted frame must be rejected completely", 1, kept.size)
        assertEquals("only the 8 on-object points must survive from the good frame", 8, kept[0].pointsCamM.size / 3)
    }

    /** Helper: builds a 3-face orthogonal corner (XY, XZ, YZ planes) in metres with exact unit normals. */
    private fun buildThreeFaceCornerCloud(scaleDiv: Double = 1.0): LaserMvsFusion.DenseCloud {
        val pts = ArrayList<Float>()
        val rgbs = ArrayList<Byte>()
        val s = (1.0 / scaleDiv).toFloat()
        fun addPt(x: Float, y: Float, z: Float, nx: Float, ny: Float, nz: Float) {
            pts.add(x * s); pts.add(y * s); pts.add(z * s)
            pts.add(nx); pts.add(ny); pts.add(nz)
            rgbs.add(180.toByte()); rgbs.add(180.toByte()); rgbs.add(180.toByte())
        }
        val g = 25
        for (a in 0 until g) {
            for (b in 0 until g) {
                val u = -0.06f + a * (0.12f / (g - 1))
                val v = -0.06f + b * (0.12f / (g - 1))
                // Face 1: back wall z = 0.40, normal (0, 0, -1)
                addPt(u, v, 0.40f, 0f, 0f, -1f)
                // Face 2: right wall x = 0.06, normal (-1, 0, 0)
                addPt(0.06f, u, 0.34f + (v + 0.06f) * 0.5f, -1f, 0f, 0f)
                // Face 3: floor y = 0.06, normal (0, -1, 0)
                addPt(u, 0.06f, 0.34f + (v + 0.06f) * 0.5f, 0f, -1f, 0f)
            }
        }
        return LaserMvsFusion.DenseCloud(pts.toFloatArray(), rgbs.toByteArray(), pts.size / 6, hasNormals = true)
    }

    @Test
    fun estimateUnbiasedLaserScaleRecoversExactMetricScale() {
        // Dense cloud is in COLMAP units where 1 unit = 1.25 m (true laserScale = 1.25).
        val trueScale = 1.25
        val rawDense = buildThreeFaceCornerCloud(scaleDiv = trueScale)
        val camPose = poseFromCentreAndYawZ(0.0, 0.0, 0.0, 0.0)
        // Exact metric laser points on back wall z = 0.40 m.
        val laserPts = FloatArray(100 * 3)
        for (i in 0 until 100) {
            val ix = i % 10; val iy = i / 10
            laserPts[i * 3] = -0.04f + ix * 0.008f
            laserPts[i * 3 + 1] = -0.04f + iy * 0.008f
            laserPts[i * 3 + 2] = 0.40f
        }
        val kf = LaserMvsFusion.LaserFrame(0, 100L, camPose, laserPts, null, null, isExactKeyframe = true)
        // Start from a biased initial guess (1.30 = 4% off) and verify unbiased P2P converges to 1.25!
        val refined = LaserMvsFusion.estimateUnbiasedLaserScale(listOf(kf), rawDense, initialScale = 1.30)
        assertEquals(trueScale, refined, 0.005)
    }

    @Test
    fun refineLaserExtrinsicsRecoversSystematicMountShiftToSubMillimetre() {
        val dense = buildThreeFaceCornerCloud(scaleDiv = 1.0)
        val surface = LaserMvsFusion.SurfaceIndex.fromClouds(dense, null, cellM = 0.006)
        // Inject a real systematic camera-frame laser mount offset: (+2.0 mm X, +1.5 mm Y, +3.5 mm Z).
        val offX = 0.0020f; val offY = 0.0015f; val offZ = 0.0035f
        val trueShiftMm = kotlin.math.sqrt(2.0 * 2.0 + 1.5 * 1.5 + 3.5 * 3.5)

        val frames = ArrayList<LaserMvsFusion.LaserFrame>()
        val camPoses = listOf(
            poseFromCentreAndYawZ(0.00, 0.00, 0.00, 0.0),
            poseFromCentreAndYawZ(-0.02, -0.01, 0.00, 0.0),
            poseFromCentreAndYawZ(0.01, -0.02, 0.00, 0.0),
            poseFromCentreAndYawZ(-0.01, 0.01, 0.00, 0.0),
        )
        for ((idx, cp) in camPoses.withIndex()) {
            val pts = ArrayList<Float>()
            fun emitWorld(wx: Float, wy: Float, wz: Float) {
                // Convert true world point to camera frame, then add systematic mount offset!
                val cx = (cp.r[0] * wx + cp.r[1] * wy + cp.r[2] * wz + cp.t[0]).toFloat() + offX
                val cy = (cp.r[3] * wx + cp.r[4] * wy + cp.r[5] * wz + cp.t[1]).toFloat() + offY
                val cz = (cp.r[6] * wx + cp.r[7] * wy + cp.r[8] * wz + cp.t[2]).toFloat() + offZ
                pts.add(cx); pts.add(cy); pts.add(cz)
            }
            for (k in 0 until 20) {
                val u = -0.04f + k * 0.004f
                emitWorld(u, -0.01f, 0.40f)
                emitWorld(0.06f, u, 0.365f)
                emitWorld(u, 0.06f, 0.365f)
            }
            frames += LaserMvsFusion.LaserFrame(idx * 10, idx * 100L, cp, pts.toFloatArray(), null, null, isExactKeyframe = true)
        }

        val cal = LaserMvsFusion.refineLaserExtrinsics(frames, surface)
        assertTrue("extrinsic refinement must be accepted on systematic 4 mm shift", cal.applied)
        assertTrue("before median must exceed 1.5 mm, was ${cal.beforeMedianMm}", cal.beforeMedianMm > 1.5)
        assertTrue("after median must drop below 0.35 mm, was ${cal.afterMedianMm}", cal.afterMedianMm < 0.35)
        assertEquals(trueShiftMm, cal.transMm, 0.6)
    }

    @Test
    fun refineLaserSweepsIcpSnapsDriftedWindowAndRejectsBrokenSweep() {
        val dense = buildThreeFaceCornerCloud(scaleDiv = 1.0)
        val surface = LaserMvsFusion.SurfaceIndex.fromClouds(dense, null, cellM = 0.006)
        val truePose = poseFromCentreAndYawZ(0.0, 0.0, 0.0, 0.0)
        // Window 1 (frames 10..14): drifted by 6 mm in X, 4 mm in Y, 6 mm in Z -> ICP must snap to < 0.5 mm!
        val driftedPose = poseFromCentreAndYawZ(0.006, 0.004, 0.006, 0.0)
        // Window 2 (frames 100..104): corrupted 65 mm jump -> ICP must reject all 5 frames!
        val brokenPose = poseFromCentreAndYawZ(0.065, 0.0, 0.0, 0.0)

        fun makeCornerLaserPts(): FloatArray {
            val pts = ArrayList<Float>()
            for (k in 0 until 20) {
                val u = -0.04f + k * 0.004f
                pts.add(u); pts.add(-0.01f); pts.add(0.40f)
                pts.add(0.06f); pts.add(u); pts.add(0.365f)
                pts.add(u); pts.add(0.06f); pts.add(0.365f)
            }
            return pts.toFloatArray()
        }
        val laserPts = makeCornerLaserPts()
        val input = ArrayList<LaserMvsFusion.LaserFrame>()
        for (f in 10..14) input += LaserMvsFusion.LaserFrame(f, f * 33L, driftedPose, laserPts, null, null, vioAnchored = true)
        for (f in 100..104) input += LaserMvsFusion.LaserFrame(f, f * 33L, brokenPose, laserPts, null, null, vioAnchored = true)

        val summary = LaserMvsFusion.refineLaserSweepsIcp(input, surface)
        assertEquals("only the 5 drifted-but-recoverable frames must survive", 5, summary.acceptedFrames)
        assertEquals("all 5 corrupted 65 mm frames must be rejected", 5, summary.rejectedFrames)
        assertTrue("post-ICP median must drop below 0.5 mm, was ${summary.postMedianMm}", summary.postMedianMm < 0.5)
        val c = summary.frames[0].pose.centre()
        assertEquals(truePose.centre()[0], c[0], 0.0015)
        assertEquals(truePose.centre()[1], c[1], 0.0015)
        assertEquals(truePose.centre()[2], c[2], 0.0015)
    }
}
