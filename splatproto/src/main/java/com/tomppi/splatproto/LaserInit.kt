package com.tomppi.splatproto

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Builds a combined, U2Net-masked Gaussian initialization PLY (`init.ply`) in the exact COLMAP
 * world that Cross3DGS trains in:
 *
 * 1. **BA-aligned laser sweeps** (fine-detail authority): tight ~1.2 mm Gaussians with glare-free
 *    multi-view HD RGB sampled from a bounded `RGB_565` LRU cache.
 * 2. **Masked Dense MVS (`dense.ply`)** (macro surface coverage): broader ~2.4 mm Gaussians filling
 *    areas the laser did not sweep so Cross3DGS starts with both sharp laser details and complete
 *    object coverage from iteration 0.
 */
object LaserInit {
    private const val TAG = "LaserInit"
    private const val SH_C0 = 0.28209479177387814f
    private const val DEFAULT_GRAY = 0x9A

    fun build(
        scan: Scan,
        out: File,
        maxGaussians: Int = 250_000,
        useMasks: Boolean = true,
    ): Boolean {
        val poses = LaserMvsFusion.readColmapPoses(File(scan.dir, "sparse/0/images.txt")) ?: return false
        if (poses.isEmpty()) return false
        val intr = LaserMvsFusion.readPrimaryIntrinsics(scan)
        val rawDense = LaserMvsFusion.readParallaxPly(scan.dense, maxPoints = 1_200_000)
            ?: LaserMvsFusion.readParallaxPly(scan.sparse, maxPoints = 1_200_000)

        val unscaledFrames = LaserMvsFusion.loadBaLaserFramesTyped(scan, poses, scale = 1.0, vioToPoseScale = 1.0)
        // `laserScale = z_laser_m / z_colmap`: divide metric laser coordinates by `laserScale`
        // so the initial Gaussians land in COLMAP's native coordinate scale that Cross3DGS trains in.
        val laserScale = if (unscaledFrames.isNotEmpty() && intr != null && rawDense != null && rawDense.count >= 20) {
            LaserMvsFusion.estimateLaserScale(unscaledFrames, rawDense.xyzNxyz, 6, rawDense.count, intr)
        } else 1.0
        val invScale = 1.0 / laserScale
        val scaledFrames = if (unscaledFrames.isNotEmpty() && abs(laserScale - 1.0) > 1e-4) {
            LaserMvsFusion.loadBaLaserFramesTyped(scan, poses, scale = 1.0, vioToPoseScale = invScale)
        } else unscaledFrames

        val maskViews = if (useMasks && intr != null) {
            LaserMvsFusion.loadMaskViews(scan, poses, scale = 1.0, maxViews = 16)
        } else emptyList()

        val maskedFrames = if (maskViews.isNotEmpty() && intr != null && scaledFrames.isNotEmpty()) {
            LaserMvsFusion.filterLaserFramesByMasks(scaledFrames, maskViews, intr).first
        } else scaledFrames

        val dense = if (rawDense != null && maskViews.isNotEmpty() && intr != null) {
            LaserMvsFusion.filterByMasks(scan, rawDense, poses, intr, scale = 1.0, preloadedViews = maskViews).first
        } else rawDense

        // Gate laser frames against BA dense cloud (in COLMAP units) so stray air/table laser hits
        // or drifted laser frames are never seeded into Cross3DGS.
        val frames = if (maskedFrames.isNotEmpty() && dense != null && dense.count >= 500) {
            val invF = invScale.toFloat()
            val colmapFrames = if (abs(invScale - 1.0) > 1e-4) {
                maskedFrames.map { lf ->
                    val scaled = FloatArray(lf.pointsCamM.size) { i -> lf.pointsCamM[i] * invF }
                    lf.copy(pointsCamM = scaled)
                }
            } else maskedFrames
            val (gatedColmap, gated) = LaserMvsFusion.filterLaserFramesBySurface(
                laserFrames = colmapFrames,
                dense = dense,
                splatSurfels = null,
                cellM = 0.015 * invScale,
                minFrameInlierFrac = 0.35,
            )
            if (gated) {
                if (abs(invScale - 1.0) > 1e-4) {
                    val fwdF = laserScale.toFloat()
                    gatedColmap.map { lf ->
                        lf.copy(pointsCamM = FloatArray(lf.pointsCamM.size) { i -> lf.pointsCamM[i] * fwdF })
                    }
                } else gatedColmap
            } else maskedFrames
        } else maskedFrames

        val hasLaser = frames.isNotEmpty()
        val hasDense = dense != null && dense.count > 0
        if (!hasLaser && !hasDense) return false

        val budget = maxGaussians.coerceAtLeast(1_000)
        val laserBudget = if (hasDense) (budget * 3) / 5 else budget

        val pts = ArrayList<Float>()
        val shDc = ArrayList<Float>()
        val logScales = ArrayList<Float>()
        val opacities = ArrayList<Float>()

        val laserScaleColmap = (0.0012 * invScale).toFloat().coerceIn(1e-4f, 0.25f)
        val laserLogScale = ln(laserScaleColmap)
        val laserOpacity = 2.0f // sigmoid(2.0) ~ 0.88

        var laserCount = 0
        if (hasLaser) {
            val totalLaserPts = frames.sumOf { it.pointsCamM.size / 3 }
            val laserStride = if (totalLaserPts > laserBudget && laserBudget > 0) {
                (totalLaserPts + laserBudget - 1) / laserBudget
            } else 1

            val maxCachedBitmaps = 6
            val bitmaps = object : LinkedHashMap<String, Bitmap?>(maxCachedBitmaps + 2, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bitmap?>?): Boolean {
                    if (size > maxCachedBitmaps) {
                        eldest?.value?.recycle()
                        return true
                    }
                    return false
                }
            }
            fun loadRgb565(file: File): Bitmap? {
                val path = file.path
                if (bitmaps.containsKey(path)) return bitmaps[path]
                val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }
                val decoded = runCatching { BitmapFactory.decodeFile(path, opts) }.getOrNull()
                bitmaps[path] = decoded
                return decoded
            }

            val rgbScratch = IntArray(3)
            var globalIdx = 0
            for (lf in frames) {
                val r = lf.pose.r
                val t = lf.pose.t
                val sources = lf.colorSources.ifEmpty {
                    val f = lf.keyframeFile
                    val p = lf.keyframePose
                    if (f != null && p != null) listOf(LaserMvsFusion.ColorSource(f, p)) else emptyList()
                }
                val loadedSources = if (intr != null) {
                    sources.mapNotNull { src ->
                        val b = if (src.file.isFile) loadRgb565(src.file) else null
                        if (b != null) src.pose to b else null
                    }
                } else emptyList()

                val raw = lf.pointsCamM
                val n = raw.size / 3
                for (i in 0 until n) {
                    val take = (globalIdx % laserStride) == 0
                    globalIdx++
                    if (!take) continue
                    val px = raw[i * 3].toDouble() * invScale
                    val py = raw[i * 3 + 1].toDouble() * invScale
                    val pz = raw[i * 3 + 2].toDouble() * invScale
                    val dx = px - t[0]; val dy = py - t[1]; val dz = pz - t[2]
                    val wx = r[0] * dx + r[3] * dy + r[6] * dz
                    val wy = r[1] * dx + r[4] * dy + r[7] * dz
                    val wz = r[2] * dx + r[5] * dy + r[8] * dz
                    if (!wx.isFinite() || !wy.isFinite() || !wz.isFinite()) continue
                    if (abs(wx) > 1000.0 || abs(wy) > 1000.0 || abs(wz) > 1000.0) continue

                    var cr = DEFAULT_GRAY; var cg = DEFAULT_GRAY; var cb = DEFAULT_GRAY
                    if (intr != null && loadedSources.isNotEmpty()) {
                        var sampled = 0
                        for ((kp, bmp) in loadedSources) {
                            val kr = kp.r; val kt = kp.t
                            val cz = kr[6] * wx + kr[7] * wy + kr[8] * wz + kt[2]
                            if (cz <= 0.02) continue
                            val cx = kr[0] * wx + kr[1] * wy + kr[2] * wz + kt[0]
                            val cy = kr[3] * wx + kr[4] * wy + kr[5] * wz + kt[1]
                            val u = ((intr.fx * cx / cz + intr.cx) * bmp.width / max(1, intr.width)).roundToInt()
                            val v = ((intr.fy * cy / cz + intr.cy) * bmp.height / max(1, intr.height)).roundToInt()
                            if (u in 0 until bmp.width && v in 0 until bmp.height) {
                                rgbScratch[sampled++] = bmp.getPixel(u, v)
                                if (sampled == rgbScratch.size) break
                            }
                        }
                        if (sampled > 0) {
                            val cleanRgb = LaserMvsFusion.pickCleanestRgb(
                                if (sampled == rgbScratch.size) rgbScratch else rgbScratch.copyOf(sampled),
                            )
                            cr = (cleanRgb shr 16) and 0xFF
                            cg = (cleanRgb shr 8) and 0xFF
                            cb = cleanRgb and 0xFF
                        }
                    }

                    pts.add(wx.toFloat()); pts.add(wy.toFloat()); pts.add(wz.toFloat())
                    shDc.add(((cr / 255f) - 0.5f) / SH_C0)
                    shDc.add(((cg / 255f) - 0.5f) / SH_C0)
                    shDc.add(((cb / 255f) - 0.5f) / SH_C0)
                    logScales.add(laserLogScale)
                    opacities.add(laserOpacity)
                    laserCount++
                }
            }
            for (b in bitmaps.values) b?.recycle()
            bitmaps.clear()
        }

        var mvsCount = 0
        val mvsBudget = (budget - laserCount).coerceAtLeast(0)
        if (dense != null && dense.count > 0 && mvsBudget > 0) {
            val mvsStride = if (dense.count > mvsBudget) {
                (dense.count + mvsBudget - 1) / mvsBudget
            } else 1
            val mvsScaleColmap = if (hasLaser) {
                (0.0024 * invScale).toFloat().coerceIn(2e-4f, 0.25f)
            } else {
                val span = LaserMvsFusion.robustSpanMetres(dense, emptyList())
                (span / 160.0).toFloat().coerceIn(0.0015f, 0.08f)
            }
            val mvsLogScale = ln(mvsScaleColmap)
            val mvsOpacity = 0.85f // sigmoid(0.85) ~ 0.70

            var i = 0
            while (i < dense.count) {
                val wx = dense.xyzNxyz[i * 6]
                val wy = dense.xyzNxyz[i * 6 + 1]
                val wz = dense.xyzNxyz[i * 6 + 2]
                if (wx.isFinite() && wy.isFinite() && wz.isFinite() &&
                    abs(wx) <= 1000f && abs(wy) <= 1000f && abs(wz) <= 1000f
                ) {
                    val cr = dense.rgb[i * 3].toInt() and 0xFF
                    val cg = dense.rgb[i * 3 + 1].toInt() and 0xFF
                    val cb = dense.rgb[i * 3 + 2].toInt() and 0xFF
                    pts.add(wx); pts.add(wy); pts.add(wz)
                    shDc.add(((cr / 255f) - 0.5f) / SH_C0)
                    shDc.add(((cg / 255f) - 0.5f) / SH_C0)
                    shDc.add(((cb / 255f) - 0.5f) / SH_C0)
                    logScales.add(mvsLogScale)
                    opacities.add(mvsOpacity)
                    mvsCount++
                }
                i += mvsStride
            }
        }

        val count = pts.size / 3
        if (count == 0) return false

        runCatching {
            Log.i(
                TAG,
                "built combined Cross3DGS init: total=$count (laser=$laserCount mvs=$mvsCount) " +
                    "laserScale=%.4f masked=${maskViews.isNotEmpty()}".format(laserScale),
            )
        }

        out.parentFile?.mkdirs()
        val header = "ply\nformat binary_little_endian 1.0\n" +
            "element vertex $count\n" +
            "property float x\nproperty float y\nproperty float z\n" +
            "property float scale_0\nproperty float scale_1\nproperty float scale_2\n" +
            "property float rot_0\nproperty float rot_1\nproperty float rot_2\nproperty float rot_3\n" +
            "property float opacity\n" +
            "property float f_dc_0\nproperty float f_dc_1\nproperty float f_dc_2\n" +
            "end_header\n"
        FileOutputStream(out).use { os ->
            os.write(header.toByteArray(Charsets.US_ASCII))
            val chunk = ByteBuffer.allocate(minOf(count, 4096) * 14 * 4).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until count) {
                if (chunk.remaining() < 14 * 4) {
                    os.write(chunk.array(), 0, chunk.position())
                    chunk.clear()
                }
                val b = i * 3
                val ls = logScales[i]
                chunk.putFloat(pts[b]); chunk.putFloat(pts[b + 1]); chunk.putFloat(pts[b + 2])
                chunk.putFloat(ls); chunk.putFloat(ls); chunk.putFloat(ls)
                chunk.putFloat(1f); chunk.putFloat(0f); chunk.putFloat(0f); chunk.putFloat(0f)
                chunk.putFloat(opacities[i])
                chunk.putFloat(shDc[b]); chunk.putFloat(shDc[b + 1]); chunk.putFloat(shDc[b + 2])
            }
            if (chunk.position() > 0) os.write(chunk.array(), 0, chunk.position())
        }
        return true
    }
}
