package com.tomppi.splatproto

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import com.rawmechatronics.easyscanner.NativeLiveTsdf
import com.rawmechatronics.easyscanner.SplatExporter
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Accuracy-first metrology fusion of EasyScanner line-laser sweeps, Parallax bundle-adjusted
 * Dense MVS (`dense.ply`), and trained Cross3DGS surfels (`splat.ply`).
 *
 * Pipeline stages:
 * 1. **Consistent BA + VIO pose loading**: auto-detects metric VIO (`|t| <= 10 m`) vs mm board
 *    poses, estimates global BA/VIO step scale, and bridges laser frames between BA keyframes via
 *    bidirectional drift-compensated SE(3) VIO anchoring (never smearing wide curved gaps with
 *    straight-line SLERP).
 * 2. **Unbiased Point-to-Plane metric scale & 6-DOF extrinsic self-calibration**: solves global
 *    scale and camera-frame laser rigid residual `(dR, dt)` via Huber-IRLS Gauss-Newton on exact
 *    BA keyframes against a 3D spatial surface index (eliminating min-Z pixel-buffer bias and
 *    laser-mount / focus residuals).
 * 3. **Rigid-window VIO-regularized Point-to-Plane ICP**: snaps 5-frame local 2D laser patches
 *    onto the BA macro surface (`dense.ply` + `splat.ply`) with monotonic Huber-cost acceptance
 *    and soft VIO Tikhonov anchoring, rejecting drifted sweeps cleanly.
 * 4. **Per-point residual & incidence-angle gating + glare-free HD RGB**: strips grazing rays
 *    (`cos theta < 0.20`) and isolated outliers (`|p2p| > 5 mm`), weights each laser hit by
 *    `cos(incidence)`, and samples laser-glare-free HD RGB from neighboring BA keyframes.
 * 5. **Multi-sweep consensus TSDF + QEF Dual Contouring + island pruning**: integrates weighted
 *    colored laser sweeps + Dense MVS + Cross3DGS surfels into the native off-heap TSDF and
 *    exports metric binary STL (`fused-mesh.stl`), colored mesh PLY (`fused-mesh.ply`), and
 *    merged point cloud (`fused-cloud.ply` + `.splat`).
 */
object LaserMvsFusion {
    private const val TAG = "LaserMvsFusion"

    /** World -> camera rigid pose: p_cam = R * p_world + t, with unit quaternion q = [w, x, y, z]. */
    data class CameraPose(
        val r: DoubleArray,
        val t: DoubleArray,
        val q: DoubleArray,
    ) {
        /** Camera centre in world coordinates: C = -R^T * t. */
        fun centre(): DoubleArray = doubleArrayOf(
            -(r[0] * t[0] + r[3] * t[1] + r[6] * t[2]),
            -(r[1] * t[0] + r[4] * t[1] + r[7] * t[2]),
            -(r[2] * t[0] + r[5] * t[1] + r[8] * t[2]),
        )

        fun scaled(scale: Double): CameraPose = CameraPose(
            r.copyOf(),
            doubleArrayOf(t[0] * scale, t[1] * scale, t[2] * scale),
            q.copyOf(),
        )
    }

    data class DenseCloud(
        val xyzNxyz: FloatArray,
        val rgb: ByteArray,
        val count: Int,
        val hasNormals: Boolean,
    )

    data class ColorSource(
        val file: File,
        val pose: CameraPose,
    )

    data class MaskView(
        val pose: CameraPose,
        val mask: ByteArray,
        val w: Int,
        val h: Int,
    )

    data class LaserFrame(
        val frame: Int,
        val timestampNs: Long,
        val pose: CameraPose,
        val pointsCamM: FloatArray,
        val keyframeFile: File?,
        val keyframePose: CameraPose?,
        val vioAnchored: Boolean = false,
        val colorSources: List<ColorSource> = emptyList(),
        val isExactKeyframe: Boolean = false,
    )

    data class ExtrinsicCorrection(
        val r: DoubleArray,
        val t: DoubleArray,
        val applied: Boolean,
        val rotDeg: Double,
        val transMm: Double,
        val beforeMedianMm: Double,
        val afterMedianMm: Double,
    )

    data class IcpSummary(
        val frames: List<LaserFrame>,
        val acceptedFrames: Int,
        val rejectedFrames: Int,
        val preMedianMm: Double,
        val postMedianMm: Double,
    )

    data class Result(
        val stlFile: File,
        val meshPlyFile: File?,
        val cloudPlyFile: File,
        val laserRefinedPlyFile: File?,
        val previewSplatFile: File?,
        val laserSplatFile: File?,
        val triangles: Int,
        val laserPoints: Int,
        val mvsPoints: Int,
        val laserScale: Double,
        val voxelMm: Float,
        val maskFiltered: Boolean,
        val vioAnchoredFrames: Int = 0,
        val splatPoints: Int = 0,
        val preIcpMedianMm: Float = 0f,
        val postIcpMedianMm: Float = 0f,
        val icpAcceptedFrames: Int = 0,
        val icpRejectedFrames: Int = 0,
    )

    // =========================================================================
    // Exact 3D Spatial Surface Index for Point-to-Plane Metrology
    // =========================================================================

    data class SurfaceHit(
        val px: Double,
        val py: Double,
        val pz: Double,
        val nx: Double,
        val ny: Double,
        val nz: Double,
        val dist: Double,
        val signedP2p: Double,
    )

    /**
     * Exact 3D spatial-hash index over oriented surface points `(p, n)` for fast nearest-surface
     * point-to-plane queries during scale calibration, extrinsic refinement, ICP, and gating.
     */
    class SurfaceIndex(
        private val xyzNxyz: FloatArray,
        val count: Int,
        private val cellM: Double = 0.006,
    ) {
        private val invCell = 1.0 / cellM.coerceAtLeast(0.002)
        private val buckets = HashMap<Long, IntArray>(min(count, 200_000))

        init {
            val counts = HashMap<Long, Int>(min(count, 200_000))
            val keys = LongArray(count)
            val valid = BooleanArray(count)
            for (i in 0 until count) {
                val fo = i * 6
                val x = xyzNxyz[fo].toDouble()
                val y = xyzNxyz[fo + 1].toDouble()
                val z = xyzNxyz[fo + 2].toDouble()
                val nx = xyzNxyz[fo + 3].toDouble()
                val ny = xyzNxyz[fo + 4].toDouble()
                val nz = xyzNxyz[fo + 5].toDouble()
                if (!x.isFinite() || !y.isFinite() || !z.isFinite()) continue
                val nl = nx * nx + ny * ny + nz * nz
                if (!nl.isFinite() || nl < 1e-4) continue
                val k = pack(floor(x * invCell).toInt(), floor(y * invCell).toInt(), floor(z * invCell).toInt())
                keys[i] = k
                valid[i] = true
                counts[k] = (counts[k] ?: 0) + 1
            }
            val cursors = HashMap<Long, Int>(counts.size * 2)
            for ((k, c) in counts) {
                // Cap per-cell samples at 12 so ultra-dense regions never slow down lookup.
                buckets[k] = IntArray(min(c, 12))
                cursors[k] = 0
            }
            for (i in 0 until count) {
                if (!valid[i]) continue
                val k = keys[i]
                val arr = buckets[k] ?: continue
                val cur = cursors[k] ?: 0
                if (cur < arr.size) {
                    arr[cur] = i
                    cursors[k] = cur + 1
                }
            }
        }

        private fun pack(gx: Int, gy: Int, gz: Int): Long =
            ((gx.toLong() + 500_000L) shl 40) or ((gy.toLong() + 500_000L) shl 20) or (gz.toLong() + 500_000L)

        fun isEmpty(): Boolean = buckets.isEmpty()

        /** Finds the exact nearest oriented surface point within [maxDistM] (up to 2-cell radius). */
        fun findNearest(wx: Double, wy: Double, wz: Double, maxDistM: Double): SurfaceHit? {
            if (buckets.isEmpty()) return null
            val gx = floor(wx * invCell).toInt()
            val gy = floor(wy * invCell).toInt()
            val gz = floor(wz * invCell).toInt()
            val rCells = min(2, max(1, (maxDistM * invCell).toInt() + 1))
            var bestD2 = maxDistM * maxDistM
            var bestIdx = -1
            for (oz in -rCells..rCells) {
                for (oy in -rCells..rCells) {
                    for (ox in -rCells..rCells) {
                        val arr = buckets[pack(gx + ox, gy + oy, gz + oz)] ?: continue
                        for (idx in arr) {
                            val fo = idx * 6
                            val dx = wx - xyzNxyz[fo].toDouble()
                            val dy = wy - xyzNxyz[fo + 1].toDouble()
                            val dz = wz - xyzNxyz[fo + 2].toDouble()
                            val d2 = dx * dx + dy * dy + dz * dz
                            if (d2 < bestD2) {
                                bestD2 = d2
                                bestIdx = idx
                            }
                        }
                    }
                }
            }
            if (bestIdx < 0) return null
            val fo = bestIdx * 6
            val px = xyzNxyz[fo].toDouble()
            val py = xyzNxyz[fo + 1].toDouble()
            val pz = xyzNxyz[fo + 2].toDouble()
            var nx = xyzNxyz[fo + 3].toDouble()
            var ny = xyzNxyz[fo + 4].toDouble()
            var nz = xyzNxyz[fo + 5].toDouble()
            val nl = sqrt(nx * nx + ny * ny + nz * nz).coerceAtLeast(1e-9)
            nx /= nl; ny /= nl; nz /= nl
            val p2p = (wx - px) * nx + (wy - py) * ny + (wz - pz) * nz
            return SurfaceHit(px, py, pz, nx, ny, nz, sqrt(bestD2), p2p)
        }

        companion object {
            fun fromClouds(
                dense: DenseCloud,
                splatSurfels: DenseCloud? = null,
                cellM: Double = 0.006,
                maxPoints: Int = 250_000,
            ): SurfaceIndex {
                val nDense = if (dense.hasNormals) dense.count else 0
                val nSplat = if (splatSurfels != null && splatSurfels.hasNormals) splatSurfels.count else 0
                val total = nDense + nSplat
                if (total <= 0) return SurfaceIndex(FloatArray(0), 0, cellM)
                val step = max(1, (total + maxPoints - 1) / maxPoints)
                val cap = (total + step - 1) / step
                val buf = FloatArray(cap * 6)
                var out = 0
                var i = 0
                while (i < nDense && out < cap) {
                    System.arraycopy(dense.xyzNxyz, i * 6, buf, out * 6, 6)
                    out++
                    i += step
                }
                if (splatSurfels != null && nSplat > 0) {
                    var j = 0
                    while (j < nSplat && out < cap) {
                        System.arraycopy(splatSurfels.xyzNxyz, j * 6, buf, out * 6, 6)
                        out++
                        j += step
                    }
                }
                return SurfaceIndex(buf, out, cellM)
            }
        }
    }

    // =========================================================================
    // SE(3) Math & Linear Algebra Helpers
    // =========================================================================

    fun quatToMat(q: DoubleArray): DoubleArray {
        val w = q[0]; val x = q[1]; val y = q[2]; val z = q[3]
        return doubleArrayOf(
            1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w),
            2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w),
            2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y),
        )
    }

    fun matToQuat(r: DoubleArray): DoubleArray {
        val trace = r[0] + r[4] + r[8]
        val w: Double; val x: Double; val y: Double; val z: Double
        if (trace > 0.0) {
            val s = sqrt(trace + 1.0) * 2.0
            w = 0.25 * s; x = (r[7] - r[5]) / s; y = (r[2] - r[6]) / s; z = (r[3] - r[1]) / s
        } else if (r[0] > r[4] && r[0] > r[8]) {
            val s = sqrt(1.0 + r[0] - r[4] - r[8]) * 2.0
            w = (r[7] - r[5]) / s; x = 0.25 * s; y = (r[1] + r[3]) / s; z = (r[2] + r[6]) / s
        } else if (r[4] > r[8]) {
            val s = sqrt(1.0 + r[4] - r[0] - r[8]) * 2.0
            w = (r[2] - r[6]) / s; x = (r[1] + r[3]) / s; y = 0.25 * s; z = (r[5] + r[7]) / s
        } else {
            val s = sqrt(1.0 + r[8] - r[0] - r[4]) * 2.0
            w = (r[3] - r[1]) / s; x = (r[2] + r[6]) / s; y = (r[5] + r[7]) / s; z = 0.25 * s
        }
        val n = sqrt(w * w + x * x + y * y + z * z).coerceAtLeast(1e-12)
        return doubleArrayOf(w / n, x / n, y / n, z / n)
    }

    private fun rodrigues(rx: Double, ry: Double, rz: Double): DoubleArray {
        val th = sqrt(rx * rx + ry * ry + rz * rz)
        if (!th.isFinite() || th < 1e-10) {
            return doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0)
        }
        val kx = rx / th; val ky = ry / th; val kz = rz / th
        val c = cos(th); val s = sin(th); val v = 1.0 - c
        return doubleArrayOf(
            c + kx * kx * v, kx * ky * v - kz * s, kx * kz * v + ky * s,
            ky * kx * v + kz * s, c + ky * ky * v, ky * kz * v - kx * s,
            kz * kx * v - ky * s, kz * ky * v + kx * s, c + kz * kz * v,
        )
    }

    /** Logarithm map SO(3) -> axis-angle vector (rx, ry, rz) in radians. */
    private fun rotLog(r: DoubleArray): DoubleArray {
        val cosTh = ((r[0] + r[4] + r[8] - 1.0) * 0.5).coerceIn(-1.0, 1.0)
        val th = acos(cosTh)
        if (!th.isFinite() || th < 1e-8) {
            return doubleArrayOf(0.5 * (r[7] - r[5]), 0.5 * (r[2] - r[6]), 0.5 * (r[3] - r[1]))
        }
        val s = sin(th)
        if (abs(s) < 1e-8) return doubleArrayOf(0.0, 0.0, 0.0)
        val f = th / (2.0 * s)
        return doubleArrayOf((r[7] - r[5]) * f, (r[2] - r[6]) * f, (r[3] - r[1]) * f)
    }

    private fun matMul3(a: DoubleArray, b: DoubleArray): DoubleArray {
        val out = DoubleArray(9)
        for (i in 0 until 3) {
            val i3 = i * 3
            for (j in 0 until 3) {
                out[i3 + j] = a[i3] * b[j] + a[i3 + 1] * b[3 + j] + a[i3 + 2] * b[6 + j]
            }
        }
        return out
    }

    private fun matMul3AT(a: DoubleArray, b: DoubleArray): DoubleArray {
        val out = DoubleArray(9)
        for (i in 0 until 3) {
            for (j in 0 until 3) {
                out[i * 3 + j] = a[i] * b[j] + a[3 + i] * b[3 + j] + a[6 + i] * b[6 + j]
            }
        }
        return out
    }

    private fun matMul3BT(a: DoubleArray, b: DoubleArray): DoubleArray {
        val out = DoubleArray(9)
        for (i in 0 until 3) {
            val i3 = i * 3
            for (j in 0 until 3) {
                val j3 = j * 3
                out[i3 + j] = a[i3] * b[j3] + a[i3 + 1] * b[j3 + 1] + a[i3 + 2] * b[j3 + 2]
            }
        }
        return out
    }

    private fun rotationAngleDeg(ra: DoubleArray, rb: DoubleArray): Double {
        var tr = 0.0
        for (i in 0 until 9) tr += ra[i] * rb[i]
        val c = ((tr - 1.0) * 0.5).coerceIn(-1.0, 1.0)
        return Math.toDegrees(acos(c))
    }

    private fun dist3(a: DoubleArray, b: DoubleArray): Double {
        val dx = a[0] - b[0]; val dy = a[1] - b[1]; val dz = a[2] - b[2]
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    /** Solves 6x6 linear system A * x = b via partial-pivoting Gaussian elimination. */
    private fun solve6x6(a: DoubleArray, b: DoubleArray): DoubleArray? {
        val m = Array(6) { r -> DoubleArray(7) { c -> if (c < 6) a[r * 6 + c] else b[r] } }
        for (col in 0 until 6) {
            var piv = col
            var best = abs(m[col][col])
            for (r in col + 1 until 6) {
                val v = abs(m[r][col])
                if (v > best) { best = v; piv = r }
            }
            if (!best.isFinite() || best < 1e-12) return null
            if (piv != col) {
                val tmp = m[col]; m[col] = m[piv]; m[piv] = tmp
            }
            val inv = 1.0 / m[col][col]
            for (j in col until 7) m[col][j] *= inv
            for (r in 0 until 6) {
                if (r == col) continue
                val f = m[r][col]
                if (f == 0.0) continue
                for (j in col until 7) m[r][j] -= f * m[col][j]
            }
        }
        val x = DoubleArray(6) { m[it][6] }
        return if (x.all { it.isFinite() }) x else null
    }

    // =========================================================================
    // COLMAP & Hybrid Pose Parsing + VIO-Anchored SE(3) Interpolation
    // =========================================================================

    /** Parses COLMAP `sparse/0/images.txt` into world->camera poses keyed by image filename. */
    fun readColmapPoses(file: File): Map<String, CameraPose>? {
        if (!file.isFile) return null
        val out = HashMap<String, CameraPose>()
        file.bufferedReader().useLines { lines ->
            for (line in lines) {
                val s = line.trim()
                if (s.isEmpty() || s.startsWith("#")) continue
                val p = s.split(Regex("\\s+"))
                if (p.size < 10) continue
                val qw = p[1].toDoubleOrNull() ?: continue
                val qx = p[2].toDoubleOrNull() ?: continue
                val qy = p[3].toDoubleOrNull() ?: continue
                val qz = p[4].toDoubleOrNull() ?: continue
                val tx = p[5].toDoubleOrNull() ?: continue
                val ty = p[6].toDoubleOrNull() ?: continue
                val tz = p[7].toDoubleOrNull() ?: continue
                val name = p[9]
                val n = sqrt(qw * qw + qx * qx + qy * qy + qz * qz)
                if (n < 1e-12) continue
                val q = doubleArrayOf(qw / n, qx / n, qy / n, qz / n)
                out[name] = CameraPose(quatToMat(q), doubleArrayOf(tx, ty, tz), q)
            }
        }
        return out
    }

    /** Parses a whitespace-separated row-major 4x4 world->camera pose string. */
    fun parsePose16String(raw: String, translationScale: Double = 1.0): CameraPose? {
        if (raw.isBlank()) return null
        val parts = raw.trim().split(Regex("\\s+"))
        if (parts.size < 16) return null
        val v = DoubleArray(16)
        for (i in 0 until 16) {
            val d = parts[i].toDoubleOrNull() ?: return null
            if (!d.isFinite()) return null
            v[i] = d
        }
        val r = doubleArrayOf(v[0], v[1], v[2], v[4], v[5], v[6], v[8], v[9], v[10])
        val det = r[0] * (r[4] * r[8] - r[5] * r[7]) -
            r[1] * (r[3] * r[8] - r[5] * r[6]) +
            r[2] * (r[3] * r[7] - r[4] * r[6])
        if (!det.isFinite() || abs(det - 1.0) > 0.15) return null
        val q = matToQuat(r)
        val t = doubleArrayOf(v[3] * translationScale, v[7] * translationScale, v[11] * translationScale)
        return CameraPose(quatToMat(q), t, q)
    }

    /**
     * Propagates [baAnchor] forward/backward using the relative VIO SE(3) motion from [vioAnchor]
     * to [vioTarget]. Works under arbitrary world-frame rotations, origins, and metric scales.
     */
    fun propagateFromAnchor(
        baAnchor: CameraPose,
        vioAnchor: CameraPose,
        vioTarget: CameraPose,
        vioToPoseScale: Double = 1.0,
    ): CameraPose {
        val rel = matMul3BT(vioTarget.r, vioAnchor.r) // R_vioTarget * R_vioAnchor^T
        val rOut = matMul3(rel, baAnchor.r)
        val cva = vioAnchor.centre()
        val cvt = vioTarget.centre()
        val dvx = cvt[0] - cva[0]; val dvy = cvt[1] - cva[1]; val dvz = cvt[2] - cva[2]
        val rva = vioAnchor.r
        val dcx = rva[0] * dvx + rva[1] * dvy + rva[2] * dvz
        val dcy = rva[3] * dvx + rva[4] * dvy + rva[5] * dvz
        val dcz = rva[6] * dvx + rva[7] * dvy + rva[8] * dvz
        val rba = baAnchor.r
        val cba = baAnchor.centre()
        val cx = cba[0] + vioToPoseScale * (rba[0] * dcx + rba[3] * dcy + rba[6] * dcz)
        val cy = cba[1] + vioToPoseScale * (rba[1] * dcx + rba[4] * dcy + rba[7] * dcz)
        val cz = cba[2] + vioToPoseScale * (rba[2] * dcx + rba[5] * dcy + rba[8] * dcz)
        val tOut = doubleArrayOf(
            -(rOut[0] * cx + rOut[1] * cy + rOut[2] * cz),
            -(rOut[3] * cx + rOut[4] * cy + rOut[5] * cz),
            -(rOut[6] * cx + rOut[7] * cy + rOut[8] * cz),
        )
        return CameraPose(rOut, tOut, matToQuat(rOut))
    }

    /**
     * Drift-compensated bidirectional VIO-anchored SE(3) interpolation between BA keyframes
     * [baA] and [baB]. Returns `null` if VIO fails consistency checks.
     */
    fun interpolatePoseVioAnchored(
        baA: CameraPose,
        baB: CameraPose,
        vioA: CameraPose,
        vioB: CameraPose,
        vioTarget: CameraPose,
        alphaRaw: Double,
        vioToPoseScale: Double = 1.0,
    ): CameraPose? {
        val alpha = alphaRaw.coerceIn(0.0, 1.0)
        if (alpha <= 1e-9) return CameraPose(baA.r.copyOf(), baA.t.copyOf(), baA.q.copyOf())
        if (alpha >= 1.0 - 1e-9) return CameraPose(baB.r.copyOf(), baB.t.copyOf(), baB.q.copyOf())

        val fwdB = propagateFromAnchor(baA, vioA, vioB, vioToPoseScale)
        val rotErrDeg = rotationAngleDeg(fwdB.r, baB.r)
        if (!rotErrDeg.isFinite() || rotErrDeg > 18.0) return null

        val dBa = dist3(baA.centre(), baB.centre())
        val dVio = dist3(vioA.centre(), vioB.centre()) * vioToPoseScale
        val maxSpan = 1.5 * vioToPoseScale
        if (dVio > maxSpan || dBa > maxSpan) return null
        if (dBa > 0.02 * vioToPoseScale) {
            val ratio = dVio / dBa
            if (ratio !in 0.35..2.8) return null
        }
        val endpointPosErr = dist3(fwdB.centre(), baB.centre())
        if (endpointPosErr > max(0.06 * vioToPoseScale, 0.70 * dBa)) return null

        val dA = dist3(vioA.centre(), vioTarget.centre()) * vioToPoseScale
        val dB = dist3(vioB.centre(), vioTarget.centre()) * vioToPoseScale
        val maxDetour = max(0.20 * vioToPoseScale, 2.5 * max(dBa, dVio))
        if (dA > maxDetour || dB > maxDetour) return null

        val fwd = propagateFromAnchor(baA, vioA, vioTarget, vioToPoseScale)
        val bwd = propagateFromAnchor(baB, vioB, vioTarget, vioToPoseScale)
        return interpolatePose(fwd, bwd, alpha)
    }

    /** Smooth SE(3) SLERP + linear camera-centre interpolation. */
    fun interpolatePose(a: CameraPose, b: CameraPose, alphaRaw: Double): CameraPose {
        val alpha = alphaRaw.coerceIn(0.0, 1.0)
        if (alpha <= 1e-9) return CameraPose(a.r.copyOf(), a.t.copyOf(), a.q.copyOf())
        if (alpha >= 1.0 - 1e-9) return CameraPose(b.r.copyOf(), b.t.copyOf(), b.q.copyOf())

        var bw = b.q[0]; var bx = b.q[1]; var by = b.q[2]; var bz = b.q[3]
        var dot = a.q[0] * bw + a.q[1] * bx + a.q[2] * by + a.q[3] * bz
        if (dot < 0.0) {
            dot = -dot; bw = -bw; bx = -bx; by = -by; bz = -bz
        }
        val q = if (dot > 0.9995) {
            val w = a.q[0] + (bw - a.q[0]) * alpha
            val x = a.q[1] + (bx - a.q[1]) * alpha
            val y = a.q[2] + (by - a.q[2]) * alpha
            val z = a.q[3] + (bz - a.q[3]) * alpha
            val n = sqrt(w * w + x * x + y * y + z * z).coerceAtLeast(1e-12)
            doubleArrayOf(w / n, x / n, y / n, z / n)
        } else {
            val theta = acos(dot.coerceIn(-1.0, 1.0))
            val invSin = 1.0 / sin(theta)
            val w0 = sin((1.0 - alpha) * theta) * invSin
            val w1 = sin(alpha * theta) * invSin
            doubleArrayOf(
                a.q[0] * w0 + bw * w1,
                a.q[1] * w0 + bx * w1,
                a.q[2] * w0 + by * w1,
                a.q[3] * w0 + bz * w1,
            )
        }
        val r = quatToMat(q)
        val ca = a.centre(); val cb = b.centre()
        val cx = ca[0] + (cb[0] - ca[0]) * alpha
        val cy = ca[1] + (cb[1] - ca[1]) * alpha
        val cz = ca[2] + (cb[2] - ca[2]) * alpha
        val t = doubleArrayOf(
            -(r[0] * cx + r[1] * cy + r[2] * cz),
            -(r[3] * cx + r[4] * cy + r[5] * cz),
            -(r[6] * cx + r[7] * cy + r[8] * cz),
        )
        return CameraPose(r, t, q)
    }

    // =========================================================================
    // Stage 2: Unbiased Point-to-Plane Metric Scale & 6-DOF Extrinsic Calibration
    // =========================================================================

    /**
     * Coarse projection-based scale estimator used only to get within ~10% when COLMAP coordinates
     * are in arbitrary uncalibrated units (far from metres). Always refined afterward by
     * [estimateUnbiasedLaserScale].
     */
    fun estimateLaserScale(
        laserFrames: List<LaserFrame>,
        worldXyz: FloatArray,
        worldStride: Int,
        worldCount: Int,
        intr: Intrinsics,
    ): Double {
        if (laserFrames.isEmpty() || worldCount < 20 || intr.fx <= 0.0 || intr.fy <= 0.0) return 1.0
        val gridW = 160
        val gridH = max(60, (gridW.toDouble() * intr.height / max(1, intr.width)).roundToInt())
        val sx = gridW.toDouble() / max(1, intr.width)
        val sy = gridH.toDouble() / max(1, intr.height)
        val zGrid = FloatArray(gridW * gridH)
        val ptStep = max(1, worldCount / 20_000)
        // Prefer exact BA keyframes first for scale estimation so VIO drift cannot skew scale.
        val kfFrames = laserFrames.filter { it.isExactKeyframe }.ifEmpty { laserFrames }
        val frameStep = max(1, kfFrames.size / 24)
        val ratios = ArrayList<Double>(2048)

        var fi = 0
        while (fi < kfFrames.size) {
            val lf = kfFrames[fi]
            zGrid.fill(Float.POSITIVE_INFINITY)
            val r = lf.pose.r; val t = lf.pose.t
            var pi = 0
            while (pi < worldCount) {
                val base = pi * worldStride
                val wx = worldXyz[base].toDouble()
                val wy = worldXyz[base + 1].toDouble()
                val wz = worldXyz[base + 2].toDouble()
                val cz = r[6] * wx + r[7] * wy + r[8] * wz + t[2]
                if (cz > 0.04 && cz < 6.0) {
                    val cx = r[0] * wx + r[1] * wy + r[2] * wz + t[0]
                    val cy = r[3] * wx + r[4] * wy + r[5] * wz + t[1]
                    val gx = ((intr.fx * (cx / cz) + intr.cx) * sx).toInt()
                    val gy = ((intr.fy * (cy / cz) + intr.cy) * sy).toInt()
                    if (gx in 0 until gridW && gy in 0 until gridH) {
                        val idx = gy * gridW + gx
                        if (cz.toFloat() < zGrid[idx]) zGrid[idx] = cz.toFloat()
                    }
                }
                pi += ptStep
            }
            val pts = lf.pointsCamM
            val n = pts.size / 3
            for (k in 0 until n) {
                val lx = pts[k * 3].toDouble()
                val ly = pts[k * 3 + 1].toDouble()
                val lz = pts[k * 3 + 2].toDouble()
                if (lz <= 0.04 || lz > 4.0) continue
                val gx = ((intr.fx * (lx / lz) + intr.cx) * sx).toInt()
                val gy = ((intr.fy * (ly / lz) + intr.cy) * sy).toInt()
                if (gx !in 0 until gridW || gy !in 0 until gridH) continue
                var zMvs = zGrid[gy * gridW + gx].toDouble()
                if (!zMvs.isFinite()) {
                    for (dy in -1..1) {
                        val ny = gy + dy
                        if (ny !in 0 until gridH) continue
                        val rowOff = ny * gridW
                        for (dx in -1..1) {
                            val nx = gx + dx
                            if (nx !in 0 until gridW) continue
                            val cand = zGrid[rowOff + nx].toDouble()
                            if (cand.isFinite() && (!zMvs.isFinite() || cand < zMvs)) zMvs = cand
                        }
                    }
                }
                if (!zMvs.isFinite() || zMvs <= 0.04) continue
                val ratio = lz / zMvs
                if (ratio in 0.05..20.0) ratios.add(ratio)
            }
            fi += frameStep
        }
        if (ratios.size < 30) return 1.0
        ratios.sort()
        val median = ratios[ratios.size / 2]
        val relIqr = (ratios[(ratios.size * 3) / 4] - ratios[ratios.size / 4]) / max(1e-6, median)
        return if (median.isFinite() && median in 0.05..20.0 && relIqr <= 0.45) median else 1.0
    }

    /**
     * Unbiased 3D Point-to-Plane metric scale solver (`s = metres / colmap_unit`).
     *
     * Minimizes Huber-weighted squared point-to-plane error `sum rho((p_laser(s) - s * q_mvs) . n_mvs)`
     * across exact BA keyframes ONLY, completely eliminating the 3-4% foreground min-Z bias of
     * pixel-buffer depth ratio estimation.
     *
     * Note that in world space with scale `s`, a camera-frame laser point `p_cam` maps to:
     *   `p_w(s) = R^T * (p_cam - s * t) = R^T * p_cam + s * C_colmap`
     * while an MVS point maps to `s * q_colmap`. Thus:
     *   `p_w(s) - s * q_colmap = R^T * p_cam + s * (C_colmap - q_colmap)`
     * which is strictly linear in `s`, yielding an exact closed-form IRLS update at every iteration!
     */
    fun estimateUnbiasedLaserScale(
        unscaledLaserFrames: List<LaserFrame>,
        rawDense: DenseCloud,
        initialScale: Double,
    ): Double {
        if (!rawDense.hasNormals || rawDense.count < 50 || unscaledLaserFrames.isEmpty()) return initialScale
        val kfFrames = unscaledLaserFrames.filter { it.isExactKeyframe }.ifEmpty {
            unscaledLaserFrames.filterIndexed { i, _ -> i % max(1, unscaledLaserFrames.size / 24) == 0 }
        }
        if (kfFrames.isEmpty()) return initialScale

        // Build spatial index in raw COLMAP coordinates (search radius scaled by 1/s).
        var s = initialScale.coerceIn(0.05, 20.0)
        val colIndex = SurfaceIndex.fromClouds(rawDense, null, cellM = (0.008 / s).coerceIn(0.001, 0.25))
        if (colIndex.isEmpty()) return initialScale

        val huberM = 0.004 // 4 mm Huber threshold
        for (iter in 0 until 6) {
            val invS = 1.0 / s
            val searchCol = 0.025 * invS
            var num = 0.0
            var den = 0.0
            var used = 0
            for (lf in kfFrames) {
                val r = lf.pose.r
                val c = lf.pose.centre() // C_colmap
                val pts = lf.pointsCamM
                val n = pts.size / 3
                val pStep = max(1, n / 120)
                var i = 0
                while (i < n) {
                    val lx = pts[i * 3].toDouble()
                    val ly = pts[i * 3 + 1].toDouble()
                    val lz = pts[i * 3 + 2].toDouble()
                    if (lz > 0.04 && lz < 4.0) {
                        // Ray vector in world: d_w = R^T * p_cam (metres)
                        val dwx = r[0] * lx + r[3] * ly + r[6] * lz
                        val dwy = r[1] * lx + r[4] * ly + r[7] * lz
                        val dwz = r[2] * lx + r[5] * ly + r[8] * lz
                        // Query in COLMAP coords: p_col = C_colmap + (1/s) * d_w
                        val hit = colIndex.findNearest(c[0] + dwx * invS, c[1] + dwy * invS, c[2] + dwz * invS, searchCol)
                        if (hit != null) {
                            // Residual(s) = (d_w + s * (C_colmap - q_colmap)) . n = a_i * s + b_i
                            val a = (c[0] - hit.px) * hit.nx + (c[1] - hit.py) * hit.ny + (c[2] - hit.pz) * hit.nz
                            val b = dwx * hit.nx + dwy * hit.ny + dwz * hit.nz
                            val res = a * s + b // metres
                            if (abs(res) < 0.025 && abs(a) > 0.05) {
                                val w = if (abs(res) <= huberM) 1.0 else huberM / abs(res)
                                num -= w * a * b
                                den += w * a * a
                                used++
                            }
                        }
                    }
                    i += pStep
                }
            }
            if (used < 40 || den < 1e-6) break
            val nextS = (num / den).coerceIn(0.05, 20.0)
            val delta = abs(nextS - s)
            s = nextS
            if (delta < 1e-5) break
        }
        runCatching {
            Log.i(TAG, "Unbiased point-to-plane scale: initial=%.4f -> refined=%.4f (keyframes=%d)".format(initialScale, s, kfFrames.size))
        }
        return s
    }

    /**
     * Self-calibrates a small 6-DOF rigid camera-frame laser correction `(dR, dt)` across all
     * exact BA keyframes using Huber-IRLS Gauss-Newton point-to-plane minimization.
     *
     * Compensates for minor laser mount flex, lens focus shifts, or calibration residual.
     * Conservatively clamped (`<= 2.0 deg`, `<= 8 mm`) and strictly accepted only when it reduces
     * median `|p2p|` error across the keyframes.
     */
    fun refineLaserExtrinsics(
        scaledLaserFrames: List<LaserFrame>,
        surface: SurfaceIndex,
    ): ExtrinsicCorrection {
        val idR = doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0)
        val zeroT = doubleArrayOf(0.0, 0.0, 0.0)
        val noop = ExtrinsicCorrection(idR, zeroT, false, 0.0, 0.0, 0.0, 0.0)
        if (surface.isEmpty() || scaledLaserFrames.isEmpty()) return noop
        val kfFrames = scaledLaserFrames.filter { it.isExactKeyframe }
        if (kfFrames.size < 3) return noop

        var curR = idR.copyOf()
        var curT = zeroT.copyOf()

        fun evalMedianMm(rExt: DoubleArray, tExt: DoubleArray): Double {
            val errs = ArrayList<Double>(2048)
            for (lf in kfFrames) {
                val r = lf.pose.r; val t = lf.pose.t
                val pts = lf.pointsCamM
                val n = pts.size / 3
                val step = max(1, n / 120)
                var i = 0
                while (i < n) {
                    val lx = pts[i * 3].toDouble(); val ly = pts[i * 3 + 1].toDouble(); val lz = pts[i * 3 + 2].toDouble()
                    val cx = rExt[0] * lx + rExt[1] * ly + rExt[2] * lz + tExt[0]
                    val cy = rExt[3] * lx + rExt[4] * ly + rExt[5] * lz + tExt[1]
                    val cz = rExt[6] * lx + rExt[7] * ly + rExt[8] * lz + tExt[2]
                    val dx = cx - t[0]; val dy = cy - t[1]; val dz = cz - t[2]
                    val wx = r[0] * dx + r[3] * dy + r[6] * dz
                    val wy = r[1] * dx + r[4] * dy + r[7] * dz
                    val wz = r[2] * dx + r[5] * dy + r[8] * dz
                    val hit = surface.findNearest(wx, wy, wz, 0.015)
                    if (hit != null) errs.add(abs(hit.signedP2p) * 1000.0)
                    i += step
                }
            }
            if (errs.size < 60) return Double.NaN
            errs.sort()
            return errs[errs.size / 2]
        }

        val beforeMm = evalMedianMm(curR, curT)
        if (!beforeMm.isFinite()) return noop

        val huberM = 0.003
        val aMat = DoubleArray(36)
        val bVec = DoubleArray(6)
        val jac = DoubleArray(6)

        for (iter in 0 until 6) {
            aMat.fill(0.0); bVec.fill(0.0)
            // Light Tikhonov damping anchored to identity: locks unconstrained axes without shrinking
            // well-observed axes (prevents systematic bias on true mount/focus offsets).
            val rotLogCur = rotLog(curR)
            val rotReg = 0.5; val transReg = 1.0
            for (k in 0 until 3) {
                aMat[k * 6 + k] += rotReg
                bVec[k] -= rotReg * rotLogCur[k]
                aMat[(k + 3) * 6 + (k + 3)] += transReg
                bVec[k + 3] -= transReg * curT[k]
            }

            var inliers = 0
            for (lf in kfFrames) {
                val r = lf.pose.r; val t = lf.pose.t
                val pts = lf.pointsCamM
                val n = pts.size / 3
                val step = max(1, n / 120)
                var i = 0
                while (i < n) {
                    val lx = pts[i * 3].toDouble(); val ly = pts[i * 3 + 1].toDouble(); val lz = pts[i * 3 + 2].toDouble()
                    val cx = curR[0] * lx + curR[1] * ly + curR[2] * lz + curT[0]
                    val cy = curR[3] * lx + curR[4] * ly + curR[5] * lz + curT[1]
                    val cz = curR[6] * lx + curR[7] * ly + curR[8] * lz + curT[2]
                    val dx = cx - t[0]; val dy = cy - t[1]; val dz = cz - t[2]
                    val wx = r[0] * dx + r[3] * dy + r[6] * dz
                    val wy = r[1] * dx + r[4] * dy + r[7] * dz
                    val wz = r[2] * dx + r[5] * dy + r[8] * dz
                    val hit = surface.findNearest(wx, wy, wz, 0.015)
                    if (hit != null && abs(hit.signedP2p) < 0.012) {
                        // Rotate surface normal into camera frame: n_cam = R * n_world
                        val ncx = r[0] * hit.nx + r[1] * hit.ny + r[2] * hit.nz
                        val ncy = r[3] * hit.nx + r[4] * hit.ny + r[5] * hit.nz
                        val ncz = r[6] * hit.nx + r[7] * hit.ny + r[8] * hit.nz
                        val w = if (abs(hit.signedP2p) <= huberM) 1.0 else huberM / abs(hit.signedP2p)
                        // p_cam' = p_cam + dtheta x p_cam + dt => J = [(p_cam x n_cam), n_cam]
                        jac[0] = cy * ncz - cz * ncy
                        jac[1] = cz * ncx - cx * ncz
                        jac[2] = cx * ncy - cy * ncx
                        jac[3] = ncx; jac[4] = ncy; jac[5] = ncz
                        for (ri in 0 until 6) {
                            val wr = w * jac[ri]
                            bVec[ri] -= wr * hit.signedP2p
                            val rowOff = ri * 6
                            for (ci in 0 until 6) aMat[rowOff + ci] += wr * jac[ci]
                        }
                        inliers++
                    }
                    i += step
                }
            }
            if (inliers < 60) break
            val step6 = solve6x6(aMat, bVec) ?: break
            val dR = rodrigues(step6[0], step6[1], step6[2])
            val nextR = matMul3(dR, curR)
            val nextT = doubleArrayOf(
                dR[0] * curT[0] + dR[1] * curT[1] + dR[2] * curT[2] + step6[3],
                dR[3] * curT[0] + dR[4] * curT[1] + dR[5] * curT[2] + step6[4],
                dR[6] * curT[0] + dR[7] * curT[1] + dR[8] * curT[2] + step6[5],
            )
            curR = nextR; curT = nextT
            if (sqrt(step6[0] * step6[0] + step6[1] * step6[1] + step6[2] * step6[2]) < 1e-5 &&
                sqrt(step6[3] * step6[3] + step6[4] * step6[4] + step6[5] * step6[5]) < 1e-5
            ) break
        }

        val rotDeg = rotationAngleDeg(curR, idR)
        val transMm = sqrt(curT[0] * curT[0] + curT[1] * curT[1] + curT[2] * curT[2]) * 1000.0
        if (rotDeg > 2.0 || transMm > 8.0) {
            return ExtrinsicCorrection(idR, zeroT, false, rotDeg, transMm, beforeMm, beforeMm)
        }
        val afterMm = evalMedianMm(curR, curT)
        val accepted = afterMm.isFinite() && afterMm < beforeMm - 0.03
        runCatching {
            Log.i(
                TAG,
                "Laser extrinsic self-cal: accepted=$accepted rot=%.2fdeg trans=%.2fmm median=%.2f->%.2fmm"
                    .format(rotDeg, transMm, beforeMm, if (afterMm.isFinite()) afterMm else beforeMm),
            )
        }
        return if (accepted) {
            ExtrinsicCorrection(curR, curT, true, rotDeg, transMm, beforeMm, afterMm)
        } else {
            ExtrinsicCorrection(idR, zeroT, false, 0.0, 0.0, beforeMm, beforeMm)
        }
    }

    private fun applyExtrinsicToFrames(
        frames: List<LaserFrame>,
        ext: ExtrinsicCorrection,
    ): List<LaserFrame> {
        if (!ext.applied) return frames
        val r = ext.r; val t = ext.t
        return frames.map { lf ->
            val src = lf.pointsCamM
            val dst = FloatArray(src.size)
            val n = src.size / 3
            for (i in 0 until n) {
                val x = src[i * 3].toDouble(); val y = src[i * 3 + 1].toDouble(); val z = src[i * 3 + 2].toDouble()
                dst[i * 3] = (r[0] * x + r[1] * y + r[2] * z + t[0]).toFloat()
                dst[i * 3 + 1] = (r[3] * x + r[4] * y + r[5] * z + t[1]).toFloat()
                dst[i * 3 + 2] = (r[6] * x + r[7] * y + r[8] * z + t[2]).toFloat()
            }
            lf.copy(pointsCamM = dst)
        }
    }

    // =========================================================================
    // Stage 3: Rigid-Window VIO-Regularized Point-to-Plane ICP
    // =========================================================================

    /**
     * Groups consecutive laser frames into short rigid 2D surface windows (up to [windowSize]
     * contiguous frames) and snaps each window onto [surface] via Huber-IRLS Gauss-Newton
     * Point-to-Plane ICP with a total-displacement prior anchored to VIO.
     *
     * Grouping 5 adjacent sweeps (~150 ms, < 0.2 mm relative VIO drift) forms a true 2D surface
     * patch so ICP locks all 6 DOFs cleanly without sliding along a single 1D laser stripe.
     * Any window that fails to converge within [maxPostMedianMm] or [< minInlierFrac] is dropped.
     */
    fun refineLaserSweepsIcp(
        frames: List<LaserFrame>,
        surface: SurfaceIndex,
        windowSize: Int = 5,
        maxCorrDistM: Double = 0.018,
        maxTransM: Double = 0.025,
        maxRotDeg: Double = 4.0,
        maxPostMedianMm: Double = 3.5,
        minInlierFrac: Double = 0.45,
    ): IcpSummary {
        if (frames.isEmpty() || surface.isEmpty()) {
            return IcpSummary(frames, frames.size, 0, 0.0, 0.0)
        }

        // Partition sorted frames into contiguous windows (never bridging large frame jumps).
        val sorted = frames.sortedBy { it.frame }
        val windows = ArrayList<List<LaserFrame>>()
        var curWin = ArrayList<LaserFrame>(windowSize)
        for (lf in sorted) {
            if (curWin.isNotEmpty() && (curWin.size >= windowSize || lf.frame - curWin.last().frame > 6)) {
                windows.add(curWin)
                curWin = ArrayList(windowSize)
            }
            curWin.add(lf)
        }
        if (curWin.isNotEmpty()) windows.add(curWin)

        val accepted = ArrayList<LaserFrame>(frames.size)
        var rejectedCount = 0
        val preErrs = ArrayList<Double>(4096)
        val postErrs = ArrayList<Double>(4096)

        val aMat = DoubleArray(36)
        val bVec = DoubleArray(6)
        val jac = DoubleArray(6)
        val huberM = 0.003

        fun huberCost(absR: Double): Double =
            if (absR <= huberM) 0.5 * absR * absR else huberM * (absR - 0.5 * huberM)

        for (win in windows) {
            // Collect world-space laser points for this rigid window.
            val rawPts = ArrayList<Double>(win.size * 180)
            for (lf in win) {
                val r = lf.pose.r; val t = lf.pose.t
                val pts = lf.pointsCamM
                val n = pts.size / 3
                val stride = max(1, n / 90)
                var i = 0
                while (i < n) {
                    val px = pts[i * 3].toDouble(); val py = pts[i * 3 + 1].toDouble(); val pz = pts[i * 3 + 2].toDouble()
                    val dx = px - t[0]; val dy = py - t[1]; val dz = pz - t[2]
                    val wx = r[0] * dx + r[3] * dy + r[6] * dz
                    val wy = r[1] * dx + r[4] * dy + r[7] * dz
                    val wz = r[2] * dx + r[5] * dy + r[8] * dz
                    if (wx.isFinite() && wy.isFinite() && wz.isFinite()) {
                        rawPts.add(wx); rawPts.add(wy); rawPts.add(wz)
                    }
                    i += stride
                }
            }
            val mPts = rawPts.size / 3
            if (mPts < 15) {
                rejectedCount += win.size
                continue
            }

            // Centroid of the window for numerically well-conditioned rotation Jacobian.
            var mx = 0.0; var my = 0.0; var mz = 0.0
            for (i in 0 until mPts) {
                mx += rawPts[i * 3]; my += rawPts[i * 3 + 1]; mz += rawPts[i * 3 + 2]
            }
            mx /= mPts; my /= mPts; mz /= mPts

            // Rigid world correction around centroid: p' = m + dR * (p - m) + dT.
            var curR = doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0)
            var curT = doubleArrayOf(0.0, 0.0, 0.0)

            fun evaluate(rW: DoubleArray, tW: DoubleArray): Triple<Double, Double, Double> {
                var costSum = 0.0
                var matched = 0
                var tight = 0
                val absList = ArrayList<Double>(mPts)
                for (i in 0 until mPts) {
                    val ox = rawPts[i * 3] - mx; val oy = rawPts[i * 3 + 1] - my; val oz = rawPts[i * 3 + 2] - mz
                    val wx = mx + rW[0] * ox + rW[1] * oy + rW[2] * oz + tW[0]
                    val wy = my + rW[3] * ox + rW[4] * oy + rW[5] * oz + tW[1]
                    val wz = mz + rW[6] * ox + rW[7] * oy + rW[8] * oz + tW[2]
                    val hit = surface.findNearest(wx, wy, wz, maxCorrDistM)
                    if (hit != null) {
                        val ar = abs(hit.signedP2p)
                        absList.add(ar * 1000.0)
                        costSum += huberCost(ar)
                        matched++
                        if (ar <= 0.005 && hit.dist <= 0.012) tight++
                    }
                }
                if (matched < 10) return Triple(Double.POSITIVE_INFINITY, Double.POSITIVE_INFINITY, 0.0)
                absList.sort()
                val medMm = absList[absList.size / 2]
                val avgCost = costSum / matched
                return Triple(avgCost, medMm, tight.toDouble() / mPts.toDouble())
            }

            val (initCost, initMedMm, initInlier) = evaluate(curR, curT)
            if (initMedMm.isFinite()) preErrs.add(initMedMm)

            // Exact BA keyframes already sit on the BA trajectory; only allow tiny refinement if needed.
            val allExact = win.all { it.isExactKeyframe }
            val maxIter = if (allExact) 2 else 6
            val rotPrior = if (allExact) 40.0 else 0.5
            val transPrior = if (allExact) 200.0 else 0.5

            var bestR = curR.copyOf()
            var bestT = curT.copyOf()
            var bestCost = initCost
            var bestMedMm = initMedMm
            var bestInlier = initInlier

            for (iter in 0 until maxIter) {
                aMat.fill(0.0); bVec.fill(0.0)
                val curLog = rotLog(curR)
                for (k in 0 until 3) {
                    aMat[k * 6 + k] += rotPrior
                    bVec[k] -= rotPrior * curLog[k]
                    aMat[(k + 3) * 6 + (k + 3)] += transPrior
                    bVec[k + 3] -= transPrior * curT[k]
                }
                var used = 0
                for (i in 0 until mPts) {
                    val ox = rawPts[i * 3] - mx; val oy = rawPts[i * 3 + 1] - my; val oz = rawPts[i * 3 + 2] - mz
                    val rx = curR[0] * ox + curR[1] * oy + curR[2] * oz + curT[0]
                    val ry = curR[3] * ox + curR[4] * oy + curR[5] * oz + curT[1]
                    val rz = curR[6] * ox + curR[7] * oy + curR[8] * oz + curT[2]
                    val hit = surface.findNearest(mx + rx, my + ry, mz + rz, maxCorrDistM) ?: continue
                    val ar = abs(hit.signedP2p)
                    if (ar > maxCorrDistM) continue
                    val w = if (ar <= huberM) 1.0 else huberM / ar
                    jac[0] = ry * hit.nz - rz * hit.ny
                    jac[1] = rz * hit.nx - rx * hit.nz
                    jac[2] = rx * hit.ny - ry * hit.nx
                    jac[3] = hit.nx; jac[4] = hit.ny; jac[5] = hit.nz
                    for (ri in 0 until 6) {
                        val wr = w * jac[ri]
                        bVec[ri] -= wr * hit.signedP2p
                        val rowOff = ri * 6
                        for (ci in 0 until 6) aMat[rowOff + ci] += wr * jac[ci]
                    }
                    used++
                }
                if (used < 12) break
                val step6 = solve6x6(aMat, bVec) ?: break
                val dR = rodrigues(step6[0], step6[1], step6[2])
                val candR = matMul3(dR, curR)
                val candT = doubleArrayOf(
                    dR[0] * curT[0] + dR[1] * curT[1] + dR[2] * curT[2] + step6[3],
                    dR[3] * curT[0] + dR[4] * curT[1] + dR[5] * curT[2] + step6[4],
                    dR[6] * curT[0] + dR[7] * curT[1] + dR[8] * curT[2] + step6[5],
                )
                val rotDeg = rotationAngleDeg(candR, doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0))
                val transM = sqrt(candT[0] * candT[0] + candT[1] * candT[1] + candT[2] * candT[2])
                if (rotDeg > maxRotDeg || transM > maxTransM) break

                val (candCost, candMed, candInlier) = evaluate(candR, candT)
                if (candCost < bestCost) {
                    bestCost = candCost; bestMedMm = candMed; bestInlier = candInlier
                    bestR = candR; bestT = candT
                    curR = candR; curT = candT
                } else {
                    break
                }
                if (sqrt(step6[0] * step6[0] + step6[1] * step6[1] + step6[2] * step6[2]) < 1e-4 &&
                    sqrt(step6[3] * step6[3] + step6[4] * step6[4] + step6[5] * step6[5]) < 5e-5
                ) break
            }

            if (!bestMedMm.isFinite() || bestMedMm > maxPostMedianMm || bestInlier < minInlierFrac) {
                rejectedCount += win.size
                continue
            }
            postErrs.add(bestMedMm)

            // Apply world correction (p' = m + bestR*(p - m) + bestT) to every camera pose in the window:
            //   C' = m + bestR * (C - m) + bestT
            //   R' = R * bestR^T
            //   t' = -R' * C'
            for (lf in win) {
                val c = lf.pose.centre()
                val ocx = c[0] - mx; val ocy = c[1] - my; val ocz = c[2] - mz
                val cxNew = mx + bestR[0] * ocx + bestR[1] * ocy + bestR[2] * ocz + bestT[0]
                val cyNew = my + bestR[3] * ocx + bestR[4] * ocy + bestR[5] * ocz + bestT[1]
                val czNew = mz + bestR[6] * ocx + bestR[7] * ocy + bestR[8] * ocz + bestT[2]
                val rNew = matMul3BT(lf.pose.r, bestR)
                val tNew = doubleArrayOf(
                    -(rNew[0] * cxNew + rNew[1] * cyNew + rNew[2] * czNew),
                    -(rNew[3] * cxNew + rNew[4] * cyNew + rNew[5] * czNew),
                    -(rNew[6] * cxNew + rNew[7] * cyNew + rNew[8] * czNew),
                )
                accepted.add(lf.copy(pose = CameraPose(rNew, tNew, matToQuat(rNew))))
            }
        }

        preErrs.sort(); postErrs.sort()
        val preMed = if (preErrs.isNotEmpty()) preErrs[preErrs.size / 2] else 0.0
        val postMed = if (postErrs.isNotEmpty()) postErrs[postErrs.size / 2] else preMed
        runCatching {
            Log.i(
                TAG,
                "Rigid-window ICP: accepted=${accepted.size}/${frames.size} (rejected=$rejectedCount) " +
                    "median |p2p| %.2fmm -> %.2fmm".format(preMed, postMed),
            )
        }
        return IcpSummary(
            frames = accepted,
            acceptedFrames = accepted.size,
            rejectedFrames = rejectedCount,
            preMedianMm = preMed,
            postMedianMm = postMed,
        )
    }

    // =========================================================================
    // Point Cloud, Mask & Cross3DGS Surfel Readers
    // =========================================================================

    /**
     * Reads a binary little-endian Parallax PLY (`dense.ply` or `sparse.ply`).
     * Supports float x/y/z, optional float nx/ny/nz, and optional uchar red/green/blue.
     */
    fun readParallaxPly(file: File, maxPoints: Int = 500_000): DenseCloud? {
        if (!file.isFile || file.length() < 32L) return null
        val raw = BufferedInputStream(FileInputStream(file)).use { it.readBytes() }
        val marker = "end_header\n".toByteArray(Charsets.US_ASCII)
        val markerCrLf = "end_header\r\n".toByteArray(Charsets.US_ASCII)
        var headerEnd = indexOfBytes(raw, marker)
        var dataOffset = if (headerEnd >= 0) headerEnd + marker.size else -1
        if (headerEnd < 0) {
            headerEnd = indexOfBytes(raw, markerCrLf)
            dataOffset = if (headerEnd >= 0) headerEnd + markerCrLf.size else -1
        }
        if (headerEnd < 0 || dataOffset < 0) return null

        val header = String(raw, 0, headerEnd, Charsets.US_ASCII)
        if (!header.contains("binary_little_endian")) return null

        var vertexCount = 0
        var inVertex = false
        var stride = 0
        var offX = -1; var offY = -1; var offZ = -1
        var offNx = -1; var offNy = -1; var offNz = -1
        var offR = -1; var offG = -1; var offB = -1

        for (rawLine in header.lineSequence()) {
            val line = rawLine.trim()
            if (line.startsWith("element ")) {
                val parts = line.split(Regex("\\s+"))
                inVertex = parts.size >= 3 && parts[1] == "vertex"
                if (inVertex) vertexCount = parts[2].toIntOrNull() ?: 0
                continue
            }
            if (!inVertex || !line.startsWith("property ")) continue
            val parts = line.split(Regex("\\s+"))
            if (parts.size < 3 || parts[1] == "list") continue
            val typeSize = when (parts[1]) {
                "float", "float32", "int", "int32", "uint", "uint32" -> 4
                "double", "float64" -> 8
                "short", "int16", "ushort", "uint16" -> 2
                "uchar", "uint8", "char", "int8" -> 1
                else -> return null
            }
            when (parts[2]) {
                "x" -> offX = stride
                "y" -> offY = stride
                "z" -> offZ = stride
                "nx" -> offNx = stride
                "ny" -> offNy = stride
                "nz" -> offNz = stride
                "red", "r" -> offR = stride
                "green", "g" -> offG = stride
                "blue", "b" -> offB = stride
            }
            stride += typeSize
        }
        if (vertexCount <= 0 || stride < 12 || offX < 0 || offY < 0 || offZ < 0) return null
        val available = ((raw.size - dataOffset) / stride).coerceAtMost(vertexCount)
        if (available <= 0) return null

        val step = max(1, (available + maxPoints - 1) / maxPoints)
        val outCap = (available + step - 1) / step
        val xyzNxyz = FloatArray(outCap * 6)
        val rgb = ByteArray(outCap * 3)
        val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        val hasNormals = offNx >= 0 && offNy >= 0 && offNz >= 0
        val hasColor = offR >= 0 && offG >= 0 && offB >= 0

        var outCount = 0
        var i = 0
        while (i < available) {
            val base = dataOffset + i * stride
            val x = bb.getFloat(base + offX)
            val y = bb.getFloat(base + offY)
            val z = bb.getFloat(base + offZ)
            if (x.isFinite() && y.isFinite() && z.isFinite()) {
                val nx = if (hasNormals) bb.getFloat(base + offNx) else 0f
                val ny = if (hasNormals) bb.getFloat(base + offNy) else 0f
                val nz = if (hasNormals) bb.getFloat(base + offNz) else 0f
                val fo = outCount * 6
                xyzNxyz[fo] = x; xyzNxyz[fo + 1] = y; xyzNxyz[fo + 2] = z
                xyzNxyz[fo + 3] = if (nx.isFinite()) nx else 0f
                xyzNxyz[fo + 4] = if (ny.isFinite()) ny else 0f
                xyzNxyz[fo + 5] = if (nz.isFinite()) nz else 0f
                val co = outCount * 3
                if (hasColor) {
                    rgb[co] = raw[base + offR]
                    rgb[co + 1] = raw[base + offG]
                    rgb[co + 2] = raw[base + offB]
                } else {
                    rgb[co] = 200.toByte(); rgb[co + 1] = 200.toByte(); rgb[co + 2] = 200.toByte()
                }
                outCount++
            }
            i += step
        }
        return DenseCloud(
            xyzNxyz = if (outCount == outCap) xyzNxyz else xyzNxyz.copyOf(outCount * 6),
            rgb = if (outCount == outCap) rgb else rgb.copyOf(outCount * 3),
            count = outCount,
            hasNormals = hasNormals,
        )
    }

    /** Loads up to [maxViews] evenly distributed U2Net object masks paired with scaled BA poses. */
    fun loadMaskViews(
        scan: Scan,
        poses: Map<String, CameraPose>,
        scale: Double,
        maxViews: Int = 16,
    ): List<MaskView> {
        val masksDir = File(scan.dir, "masks")
        if (!masksDir.isDirectory) return emptyList()
        val maskFiles = masksDir.listFiles { f -> f.isFile && f.name.endsWith(".png", true) }
            ?.sortedBy { it.name } ?: return emptyList()
        if (maskFiles.isEmpty()) return emptyList()

        val views = ArrayList<MaskView>(min(maxViews, maskFiles.size))
        val step = max(1, maskFiles.size / maxViews)
        var i = 0
        while (i < maskFiles.size && views.size < maxViews) {
            val mf = maskFiles[i]
            val stem = mf.name.removeSuffix(".png").removeSuffix(".PNG")
            val pose = poses["$stem.jpg"] ?: poses["$stem.jpeg"] ?: poses["$stem.png"] ?: poses[stem]
            if (pose != null) {
                val bmp = runCatching { BitmapFactory.decodeFile(mf.absolutePath) }.getOrNull()
                if (bmp != null) {
                    val w = bmp.width; val h = bmp.height
                    val px = IntArray(w * h)
                    bmp.getPixels(px, 0, w, 0, 0, w, h)
                    bmp.recycle()
                    val alpha = ByteArray(w * h) { idx -> if ((px[idx] and 0xFF) >= 96) 1 else 0 }
                    views += MaskView(pose.scaled(scale), alpha, w, h)
                }
            }
            i += step
        }
        return views
    }

    /** Returns true if a 3D world point projects inside the foreground mask in >= 50% of observing views. */
    fun isPointInMaskForeground(
        wx: Double,
        wy: Double,
        wz: Double,
        views: List<MaskView>,
        intr: Intrinsics,
    ): Boolean {
        var visible = 0
        var inside = 0
        for (v in views) {
            val r = v.pose.r; val t = v.pose.t
            val cz = r[6] * wx + r[7] * wy + r[8] * wz + t[2]
            if (cz <= 0.03) continue
            val cx = r[0] * wx + r[1] * wy + r[2] * wz + t[0]
            val cy = r[3] * wx + r[4] * wy + r[5] * wz + t[1]
            val u = ((intr.fx * (cx / cz) + intr.cx) * v.w / max(1, intr.width)).roundToInt()
            val vv = ((intr.fy * (cy / cz) + intr.cy) * v.h / max(1, intr.height)).roundToInt()
            if (u in 0 until v.w && vv in 0 until v.h) {
                visible++
                if (v.mask[vv * v.w + u].toInt() != 0) inside++
            }
        }
        return visible > 0 && inside * 2 >= visible
    }

    /** Filters a dense cloud through U2Net object masks when masks exist. */
    fun filterByMasks(
        scan: Scan,
        cloud: DenseCloud,
        poses: Map<String, CameraPose>,
        intr: Intrinsics,
        scale: Double,
        preloadedViews: List<MaskView>? = null,
    ): Pair<DenseCloud, Boolean> {
        val views = preloadedViews ?: loadMaskViews(scan, poses, scale, maxViews = 16)
        if (views.isEmpty()) return cloud to false
        val keptXyz = FloatArray(cloud.count * 6)
        val keptRgb = ByteArray(cloud.count * 3)
        var kept = 0
        for (i in 0 until cloud.count) {
            val fo = i * 6
            if (isPointInMaskForeground(
                    cloud.xyzNxyz[fo].toDouble(),
                    cloud.xyzNxyz[fo + 1].toDouble(),
                    cloud.xyzNxyz[fo + 2].toDouble(),
                    views,
                    intr,
                )
            ) {
                System.arraycopy(cloud.xyzNxyz, fo, keptXyz, kept * 6, 6)
                System.arraycopy(cloud.rgb, i * 3, keptRgb, kept * 3, 3)
                kept++
            }
        }
        if (kept < 100) return cloud to false
        return DenseCloud(
            xyzNxyz = keptXyz.copyOf(kept * 6),
            rgb = keptRgb.copyOf(kept * 3),
            count = kept,
            hasNormals = cloud.hasNormals,
        ) to true
    }

    /** Filters BA-posed laser sweeps through U2Net object masks. */
    fun filterLaserFramesByMasks(
        laserFrames: List<LaserFrame>,
        views: List<MaskView>,
        intr: Intrinsics,
    ): Pair<List<LaserFrame>, Boolean> {
        if (laserFrames.isEmpty() || views.isEmpty()) return laserFrames to false
        var totalPts = 0
        var keptTotal = 0
        val out = ArrayList<LaserFrame>(laserFrames.size)
        for (lf in laserFrames) {
            val r = lf.pose.r; val t = lf.pose.t
            val pts = lf.pointsCamM
            val n = pts.size / 3
            totalPts += n
            val keptPts = FloatArray(pts.size)
            var kept = 0
            for (i in 0 until n) {
                val dx = pts[i * 3].toDouble() - t[0]
                val dy = pts[i * 3 + 1].toDouble() - t[1]
                val dz = pts[i * 3 + 2].toDouble() - t[2]
                val wx = r[0] * dx + r[3] * dy + r[6] * dz
                val wy = r[1] * dx + r[4] * dy + r[7] * dz
                val wz = r[2] * dx + r[5] * dy + r[8] * dz
                if (!wx.isFinite() || !wy.isFinite() || !wz.isFinite()) continue
                if (isPointInMaskForeground(wx, wy, wz, views, intr)) {
                    keptPts[kept * 3] = pts[i * 3]
                    keptPts[kept * 3 + 1] = pts[i * 3 + 1]
                    keptPts[kept * 3 + 2] = pts[i * 3 + 2]
                    kept++
                }
            }
            if (kept > 0) {
                keptTotal += kept
                out += lf.copy(pointsCamM = if (kept == n) keptPts else keptPts.copyOf(kept * 3))
            }
        }
        val minRequired = max(1, totalPts / 20)
        if (keptTotal < minRequired) return laserFrames to false
        return out to true
    }

    /**
     * Spatial-hash surface gate used by [LaserInit] and tests to drop stray air/far-table laser
     * points and drifted frames before seeding Cross3DGS.
     */
    fun filterLaserFramesBySurface(
        laserFrames: List<LaserFrame>,
        dense: DenseCloud,
        splatSurfels: DenseCloud? = null,
        cellM: Double = 0.010,
        minFrameInlierFrac: Double = 0.45,
    ): Pair<List<LaserFrame>, Boolean> {
        val splatCount = splatSurfels?.count ?: 0
        if (laserFrames.isEmpty() || dense.count + splatCount < 500) return laserFrames to false
        val invCell = 1.0 / cellM.coerceAtLeast(0.002)
        fun packCell(gx: Int, gy: Int, gz: Int): Long =
            ((gx.toLong() + 500_000L) shl 40) or ((gy.toLong() + 500_000L) shl 20) or (gz.toLong() + 500_000L)

        val occ = HashSet<Long>((dense.count + splatCount).coerceAtMost(400_000))
        for (i in 0 until dense.count) {
            val fo = i * 6
            val x = dense.xyzNxyz[fo].toDouble(); val y = dense.xyzNxyz[fo + 1].toDouble(); val z = dense.xyzNxyz[fo + 2].toDouble()
            if (x.isFinite() && y.isFinite() && z.isFinite()) {
                occ.add(packCell(floor(x * invCell).toInt(), floor(y * invCell).toInt(), floor(z * invCell).toInt()))
            }
        }
        if (splatSurfels != null) {
            for (i in 0 until splatSurfels.count) {
                val fo = i * 6
                val x = splatSurfels.xyzNxyz[fo].toDouble(); val y = splatSurfels.xyzNxyz[fo + 1].toDouble(); val z = splatSurfels.xyzNxyz[fo + 2].toDouble()
                if (x.isFinite() && y.isFinite() && z.isFinite()) {
                    occ.add(packCell(floor(x * invCell).toInt(), floor(y * invCell).toInt(), floor(z * invCell).toInt()))
                }
            }
        }
        if (occ.isEmpty()) return laserFrames to false

        var totalPts = 0
        var keptTotal = 0
        val out = ArrayList<LaserFrame>(laserFrames.size)
        for (lf in laserFrames) {
            val r = lf.pose.r; val t = lf.pose.t
            val pts = lf.pointsCamM
            val n = pts.size / 3
            if (n <= 0) continue
            totalPts += n
            val keptPts = FloatArray(pts.size)
            var kept = 0
            for (i in 0 until n) {
                val dx = pts[i * 3].toDouble() - t[0]
                val dy = pts[i * 3 + 1].toDouble() - t[1]
                val dz = pts[i * 3 + 2].toDouble() - t[2]
                val wx = r[0] * dx + r[3] * dy + r[6] * dz
                val wy = r[1] * dx + r[4] * dy + r[7] * dz
                val wz = r[2] * dx + r[5] * dy + r[8] * dz
                if (!wx.isFinite() || !wy.isFinite() || !wz.isFinite()) continue
                val gx = floor(wx * invCell).toInt()
                val gy = floor(wy * invCell).toInt()
                val gz = floor(wz * invCell).toInt()
                var near = false
                outer@ for (oz in -1..1) {
                    for (oy in -1..1) {
                        for (ox in -1..1) {
                            if (occ.contains(packCell(gx + ox, gy + oy, gz + oz))) {
                                near = true
                                break@outer
                            }
                        }
                    }
                }
                if (near) {
                    keptPts[kept * 3] = pts[i * 3]
                    keptPts[kept * 3 + 1] = pts[i * 3 + 1]
                    keptPts[kept * 3 + 2] = pts[i * 3 + 2]
                    kept++
                }
            }
            if (kept > 0 && kept.toDouble() / n.toDouble() >= minFrameInlierFrac) {
                keptTotal += kept
                out += lf.copy(pointsCamM = if (kept == n) keptPts else keptPts.copyOf(kept * 3))
            }
        }
        val minRequired = max(1, totalPts / 20)
        return if (keptTotal < minRequired) laserFrames to false else out to true
    }

    /** Scores how strongly an RGB pixel looks contaminated by a red/green laser stripe or white core. */
    fun laserGlareScore(rgb: Int): Int {
        val r = (rgb shr 16) and 0xFF
        val g = (rgb shr 8) and 0xFF
        val b = rgb and 0xFF
        val redEx = r - max(g, b)
        val greenEx = g - max(r, b)
        val chroma = max(0, max(redEx, greenEx) - 45)
        val whiteCore = if (r >= 246 && g >= 246 && b >= 246) 120 else 0
        return chroma + whiteCore
    }

    /** Picks the cleanest (lowest laser glare) RGB pixel across candidate views observing the 3D point. */
    fun pickCleanestRgb(candidates: IntArray): Int {
        if (candidates.isEmpty()) return 0xD8D8D8
        var bestRgb = candidates[0]
        var bestScore = laserGlareScore(bestRgb)
        for (i in 1 until candidates.size) {
            val rgb = candidates[i]
            val score = laserGlareScore(rgb)
            if (score < bestScore) {
                bestScore = score
                bestRgb = rgb
                if (bestScore == 0) break
            }
        }
        return bestRgb
    }

    /**
     * Streams a trained Cross3DGS binary little-endian 3DGS PLY and extracts metric,
     * U2Net-masked, camera-oriented surface surfels ready for TSDF integration.
     */
    fun readCross3dgsSurfels(
        splatPly: File,
        poses: Map<String, CameraPose>,
        intr: Intrinsics,
        laserScale: Double,
        maskViews: List<MaskView>,
        voxelM: Float,
        maxSurfels: Int = 600_000,
    ): DenseCloud? {
        if (!splatPly.isFile || splatPly.length() < 64L) return null
        val shC0 = 0.28209479f
        val headBuf = ByteArray(min(splatPly.length().toInt(), 16384))
        FileInputStream(splatPly).use { fis ->
            var got = 0
            while (got < headBuf.size) {
                val r = fis.read(headBuf, got, headBuf.size - got)
                if (r <= 0) break
                got += r
            }
        }
        val endToken = "end_header\n".toByteArray(Charsets.US_ASCII)
        val headerEnd = indexOfBytes(headBuf, endToken)
        if (headerEnd < 0) return null
        val header = String(headBuf, 0, headerEnd, Charsets.US_ASCII)
        val lines = header.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        if (lines.firstOrNull() != "ply" || lines.none { it == "format binary_little_endian 1.0" }) return null
        val vertexCount = lines.firstOrNull { it.startsWith("element vertex ") }
            ?.removePrefix("element vertex ")?.trim()?.toIntOrNull() ?: return null
        if (vertexCount <= 0) return null

        val propOffsets = HashMap<String, Int>()
        var stride = 0
        var inVertex = false
        for (line in lines) {
            if (line.startsWith("element ")) {
                inVertex = line.startsWith("element vertex ")
                continue
            }
            if (!inVertex || !line.startsWith("property ")) continue
            val parts = line.split(Regex("\\s+"))
            if (parts.size < 3 || parts[1] == "list") return null
            val size = when (parts[1]) {
                "float", "float32", "int", "int32", "uint", "uint32" -> 4
                "uchar", "uint8", "char", "int8" -> 1
                "double", "float64" -> 8
                "short", "ushort", "int16", "uint16" -> 2
                else -> return null
            }
            propOffsets[parts[2]] = stride
            stride += size
        }
        val ox = propOffsets["x"] ?: return null
        val oy = propOffsets["y"] ?: return null
        val oz = propOffsets["z"] ?: return null
        val os0 = propOffsets["scale_0"] ?: return null
        val os1 = propOffsets["scale_1"] ?: return null
        val os2 = propOffsets["scale_2"] ?: return null
        val or0 = propOffsets["rot_0"] ?: return null
        val or1 = propOffsets["rot_1"] ?: return null
        val or2 = propOffsets["rot_2"] ?: return null
        val or3 = propOffsets["rot_3"] ?: return null
        val oOpac = propOffsets["opacity"] ?: return null
        val odc0 = propOffsets["f_dc_0"]
        val odc1 = propOffsets["f_dc_1"]
        val odc2 = propOffsets["f_dc_2"]
        if (stride < 44) return null

        val payloadStart = (headerEnd + endToken.size).toLong()
        if (payloadStart + vertexCount.toLong() * stride.toLong() > splatPly.length()) return null

        fun sigmoid(logit: Float): Float =
            if (!logit.isFinite()) 0f else (1.0 / (1.0 + exp(-logit.coerceIn(-12f, 12f).toDouble()))).toFloat()

        fun safeExp(logS: Float): Float =
            if (!logS.isFinite()) 0f else exp(logS.coerceIn(-12f, 4f).toDouble()).toFloat()

        // Pass 1: strided sample for adaptive opacity cutoff & robust metric bounding box.
        val sampleStep = max(1, vertexCount / 16_384)
        val sampleOps = ArrayList<Float>(4096)
        val sxList = ArrayList<Float>(4096)
        val syList = ArrayList<Float>(4096)
        val szList = ArrayList<Float>(4096)
        val rowBytes = ByteArray(stride)
        val rowBb = ByteBuffer.wrap(rowBytes).order(ByteOrder.LITTLE_ENDIAN)
        RandomAccessFile(splatPly, "r").use { raf ->
            var idx = 0
            while (idx < vertexCount) {
                raf.seek(payloadStart + idx.toLong() * stride.toLong())
                if (raf.read(rowBytes) != stride) break
                val op = sigmoid(rowBb.getFloat(oOpac))
                if (op > 0.05f) {
                    val x = (rowBb.getFloat(ox).toDouble() * laserScale).toFloat()
                    val y = (rowBb.getFloat(oy).toDouble() * laserScale).toFloat()
                    val z = (rowBb.getFloat(oz).toDouble() * laserScale).toFloat()
                    if (x.isFinite() && y.isFinite() && z.isFinite()) {
                        sampleOps.add(op)
                        if (op >= 0.35f) {
                            sxList.add(x); syList.add(y); szList.add(z)
                        }
                    }
                }
                idx += sampleStep
            }
        }
        if (sampleOps.isEmpty() || sxList.size < 4) return null
        sampleOps.sort()
        // Stricter opacity floor (0.45..0.78) so semi-transparent wispy floaters stay out of the mesh.
        val minOpacity = sampleOps[(sampleOps.size * 0.40).toInt().coerceIn(0, sampleOps.lastIndex)]
            .coerceIn(0.45f, 0.78f)

        sxList.sort(); syList.sort(); szList.sort()
        val lo = (sxList.size * 0.02).toInt()
        val hi = min(sxList.size - 1, (sxList.size * 0.98).toInt())
        val spanM = max(sxList[hi] - sxList[lo], max(syList[hi] - syList[lo], szList[hi] - szList[lo]))
            .toDouble().coerceIn(0.05, 10.0)
        val pad = (spanM * 0.15).toFloat()
        val minX = sxList[lo] - pad; val maxX = sxList[hi] + pad
        val minY = syList[lo] - pad; val maxY = syList[hi] + pad
        val minZ = szList[lo] - pad; val maxZ = szList[hi] + pad
        val maxAllowedScaleM = min(0.05, spanM * 0.10).coerceAtLeast(voxelM * 8.0)

        val allPoses = poses.values.toList()
        val camStep = max(1, allPoses.size / 24)
        val camPoses = ArrayList<CameraPose>(24)
        val camCentres = ArrayList<DoubleArray>(24)
        var ci = 0
        while (ci < allPoses.size) {
            val mp = allPoses[ci].scaled(laserScale)
            camPoses.add(mp); camCentres.add(mp.centre())
            ci += camStep
        }

        val maxBase = max(1, maxSurfels / 3)
        val baseStep = max(1, (vertexCount + maxBase - 1) / maxBase)
        val cap = maxSurfels.coerceAtLeast(1024)
        val xyzNxyz = FloatArray(cap * 6)
        val rgb = ByteArray(cap * 3)
        var kept = 0
        var unmaskedEligible = 0

        fun emit(px: Float, py: Float, pz: Float, nx: Float, ny: Float, nz: Float, r: Byte, g: Byte, b: Byte) {
            if (kept >= cap) return
            val fo = kept * 6; val co = kept * 3
            xyzNxyz[fo] = px; xyzNxyz[fo + 1] = py; xyzNxyz[fo + 2] = pz
            xyzNxyz[fo + 3] = nx; xyzNxyz[fo + 4] = ny; xyzNxyz[fo + 5] = nz
            rgb[co] = r; rgb[co + 1] = g; rgb[co + 2] = b
            kept++
        }

        val chunkRows = max(1, 65536 / stride)
        val chunkBuf = ByteArray(chunkRows * stride)
        val chunkBb = ByteBuffer.wrap(chunkBuf).order(ByteOrder.LITTLE_ENDIAN)

        FileInputStream(splatPly).use { fis ->
            var toSkip = payloadStart
            while (toSkip > 0L) {
                val skipped = fis.skip(toSkip)
                if (skipped <= 0L) break
                toSkip -= skipped
            }
            var idx = 0
            while (idx < vertexCount && kept < cap) {
                val rowsWant = min(chunkRows, vertexCount - idx)
                val bytesWant = rowsWant * stride
                var got = 0
                while (got < bytesWant) {
                    val r = fis.read(chunkBuf, got, bytesWant - got)
                    if (r <= 0) break
                    got += r
                }
                val rowsRead = got / stride
                if (rowsRead <= 0) break

                for (rIdx in 0 until rowsRead) {
                    if ((idx + rIdx) % baseStep != 0) continue
                    if (kept >= cap) break
                    val base = rIdx * stride
                    val op = sigmoid(chunkBb.getFloat(base + oOpac))
                    if (op < minOpacity) continue

                    val wx = (chunkBb.getFloat(base + ox).toDouble() * laserScale).toFloat()
                    val wy = (chunkBb.getFloat(base + oy).toDouble() * laserScale).toFloat()
                    val wz = (chunkBb.getFloat(base + oz).toDouble() * laserScale).toFloat()
                    if (!wx.isFinite() || !wy.isFinite() || !wz.isFinite()) continue
                    if (wx < minX || wx > maxX || wy < minY || wy > maxY || wz < minZ || wz > maxZ) continue

                    val s0m = safeExp(chunkBb.getFloat(base + os0)).toDouble() * laserScale
                    val s1m = safeExp(chunkBb.getFloat(base + os1)).toDouble() * laserScale
                    val s2m = safeExp(chunkBb.getFloat(base + os2)).toDouble() * laserScale
                    val maxSM = max(s0m, max(s1m, s2m))
                    if (!maxSM.isFinite() || maxSM < 1e-5 || maxSM > maxAllowedScaleM) continue

                    unmaskedEligible++
                    if (maskViews.isNotEmpty() &&
                        !isPointInMaskForeground(wx.toDouble(), wy.toDouble(), wz.toDouble(), maskViews, intr)
                    ) continue

                    val rw = chunkBb.getFloat(base + or0).toDouble()
                    val rx = chunkBb.getFloat(base + or1).toDouble()
                    val ry = chunkBb.getFloat(base + or2).toDouble()
                    val rz = chunkBb.getFloat(base + or3).toDouble()
                    val qn = sqrt(rw * rw + rx * rx + ry * ry + rz * rz)
                    if (!qn.isFinite() || qn < 1e-6) continue
                    val rm = quatToMat(doubleArrayOf(rw / qn, rx / qn, ry / qn, rz / qn))

                    var nx: Double; var ny: Double; var nz: Double
                    val ux: Double; val uy: Double; val uz: Double; val su: Double
                    val vx: Double; val vy: Double; val vz: Double; val sv: Double
                    if (s0m <= s1m && s0m <= s2m) {
                        nx = rm[0]; ny = rm[3]; nz = rm[6]
                        ux = rm[1]; uy = rm[4]; uz = rm[7]; su = s1m
                        vx = rm[2]; vy = rm[5]; vz = rm[8]; sv = s2m
                    } else if (s1m <= s0m && s1m <= s2m) {
                        nx = rm[1]; ny = rm[4]; nz = rm[7]
                        ux = rm[0]; uy = rm[3]; uz = rm[6]; su = s0m
                        vx = rm[2]; vy = rm[5]; vz = rm[8]; sv = s2m
                    } else {
                        nx = rm[2]; ny = rm[5]; nz = rm[8]
                        ux = rm[0]; uy = rm[3]; uz = rm[6]; su = s0m
                        vx = rm[1]; vy = rm[4]; vz = rm[7]; sv = s1m
                    }
                    val nl = sqrt(nx * nx + ny * ny + nz * nz)
                    if (nl < 1e-6) continue
                    nx /= nl; ny /= nl; nz /= nl

                    if (camCentres.isNotEmpty()) {
                        var sumVx = 0.0; var sumVy = 0.0; var sumVz = 0.0
                        var seen = 0; var bestD2 = Double.POSITIVE_INFINITY; var nearIdx = 0
                        val pxD = wx.toDouble(); val pyD = wy.toDouble(); val pzD = wz.toDouble()
                        for (k in camCentres.indices) {
                            val c = camCentres[k]
                            val dx = c[0] - pxD; val dy = c[1] - pyD; val dz = c[2] - pzD
                            val d2 = dx * dx + dy * dy + dz * dz
                            if (d2 < bestD2) { bestD2 = d2; nearIdx = k }
                            val cp = camPoses[k]
                            val cz = cp.r[6] * pxD + cp.r[7] * pyD + cp.r[8] * pzD + cp.t[2]
                            if (cz > 0.02) {
                                val cx = cp.r[0] * pxD + cp.r[1] * pyD + cp.r[2] * pzD + cp.t[0]
                                val cy = cp.r[3] * pxD + cp.r[4] * pyD + cp.r[5] * pzD + cp.t[1]
                                val u = intr.fx * cx / cz + intr.cx
                                val v = intr.fy * cy / cz + intr.cy
                                if (u >= 0.0 && u < intr.width && v >= 0.0 && v < intr.height && d2 > 1e-8) {
                                    val invD = 1.0 / sqrt(d2)
                                    sumVx += dx * invD; sumVy += dy * invD; sumVz += dz * invD
                                    seen++
                                }
                            }
                        }
                        if (seen == 0) {
                            val c = camCentres[nearIdx]
                            sumVx = c[0] - pxD; sumVy = c[1] - pyD; sumVz = c[2] - pzD
                        }
                        if (nx * sumVx + ny * sumVy + nz * sumVz < 0.0) {
                            nx = -nx; ny = -ny; nz = -nz
                        }
                    }

                    val rB = (odc0?.let { ((0.5f + shC0 * chunkBb.getFloat(base + it)).coerceIn(0f, 1f) * 255f).roundToInt() } ?: 200).toByte()
                    val gB = (odc1?.let { ((0.5f + shC0 * chunkBb.getFloat(base + it)).coerceIn(0f, 1f) * 255f).roundToInt() } ?: 200).toByte()
                    val bB = (odc2?.let { ((0.5f + shC0 * chunkBb.getFloat(base + it)).coerceIn(0f, 1f) * 255f).roundToInt() } ?: 200).toByte()

                    val nxf = nx.toFloat(); val nyf = ny.toFloat(); val nzf = nz.toFloat()
                    emit(wx, wy, wz, nxf, nyf, nzf, rB, gB, bB)

                    if (max(su, sv) > voxelM * 1.2 && kept + 4 <= cap) {
                        val maxStep = voxelM * 3.5
                        val ru = min(su * 0.65, maxStep).toFloat()
                        val rv = min(sv * 0.65, maxStep).toFloat()
                        if (ru > voxelM * 0.4f) {
                            val dux = (ux * ru).toFloat(); val duy = (uy * ru).toFloat(); val duz = (uz * ru).toFloat()
                            emit(wx + dux, wy + duy, wz + duz, nxf, nyf, nzf, rB, gB, bB)
                            emit(wx - dux, wy - duy, wz - duz, nxf, nyf, nzf, rB, gB, bB)
                        }
                        if (rv > voxelM * 0.4f) {
                            val dvx = (vx * rv).toFloat(); val dvy = (vy * rv).toFloat(); val dvz = (vz * rv).toFloat()
                            emit(wx + dvx, wy + dvy, wz + dvz, nxf, nyf, nzf, rB, gB, bB)
                            emit(wx - dvx, wy - dvy, wz - dvz, nxf, nyf, nzf, rB, gB, bB)
                        }
                    }
                }
                idx += rowsRead
            }
        }

        if (maskViews.isNotEmpty() && unmaskedEligible >= 50 && kept < max(50, unmaskedEligible / 20)) {
            return readCross3dgsSurfels(splatPly, poses, intr, laserScale, emptyList(), voxelM, maxSurfels)
        }
        if (kept == 0) return null
        return DenseCloud(xyzNxyz.copyOf(kept * 6), rgb.copyOf(kept * 3), kept, hasNormals = true)
    }

    // =========================================================================
    // Stage 1: BA-Anchored Laser Frame Loader
    // =========================================================================

    private data class ResolvedFramePose(
        val pose: CameraPose,
        val keyframeFile: File,
        val keyframePose: CameraPose,
        val vioAnchored: Boolean,
        val isExactKeyframe: Boolean,
        val colorSources: List<ColorSource>,
    )

    /** Public typed wrapper used by [fuse], [LaserInit], and unit tests. */
    fun loadBaLaserFramesTyped(
        scan: Scan,
        colmapPoses: Map<String, CameraPose>,
        scale: Double = 1.0,
        vioToPoseScale: Double = 1.0,
    ): List<LaserFrame> {
        val hybrid = File(scan.dir, "hybrid/hybrid.json")
        if (!hybrid.isFile) return emptyList()
        val doc = runCatching { JSONObject(hybrid.readText()) }.getOrNull() ?: return emptyList()
        val images = doc.optJSONArray("images") ?: return emptyList()
        val frames = doc.optJSONArray("laser_frames") ?: images

        fun parseMetricBoard(row: JSONObject): CameraPose? {
            val bp = parsePose16String(row.optString("board_pose16", ""), 1.0) ?: return null
            val tn = sqrt(bp.t[0] * bp.t[0] + bp.t[1] * bp.t[1] + bp.t[2] * bp.t[2])
            return if (tn <= 10.0) bp else null
        }

        var hasAnyVio = false
        var laserMetricBoard = 0
        var laserExplicitVio = 0
        for (k in 0 until images.length()) {
            val row = images.optJSONObject(k) ?: continue
            if (parsePose16String(row.optString("vio_pose16", ""), 1.0) != null || parseMetricBoard(row) != null) {
                hasAnyVio = true; break
            }
        }
        for (k in 0 until frames.length()) {
            val row = frames.optJSONObject(k) ?: continue
            if (parsePose16String(row.optString("vio_pose16", ""), 1.0) != null) {
                laserExplicitVio++; hasAnyVio = true
            } else if (parseMetricBoard(row) != null) {
                laserMetricBoard++; hasAnyVio = true
            }
        }
        val preferMetricBoardOnKeyframes = hasAnyVio && laserMetricBoard > laserExplicitVio

        fun parseKfLocal(row: JSONObject): CameraPose? = if (hasAnyVio) {
            if (preferMetricBoardOnKeyframes) {
                parseMetricBoard(row) ?: parsePose16String(row.optString("vio_pose16", ""), 1.0)
            } else {
                parsePose16String(row.optString("vio_pose16", ""), 1.0) ?: parseMetricBoard(row)
            }
        } else {
            parsePose16String(row.optString("board_pose16", ""), 0.001)
        }

        fun parseLaserLocal(row: JSONObject): CameraPose? = if (hasAnyVio) {
            parsePose16String(row.optString("vio_pose16", ""), 1.0) ?: parseMetricBoard(row)
        } else {
            parsePose16String(row.optString("board_pose16", ""), 0.001)
        }

        data class KeyPose(
            val frame: Int,
            val ts: Long,
            val file: File,
            val pose: CameraPose,
            val vioPose: CameraPose?,
        )
        val keyPoses = ArrayList<KeyPose>()
        for (k in 0 until images.length()) {
            val row = images.optJSONObject(k) ?: continue
            val name = row.optString("file", "")
            val pose = colmapPoses[name] ?: continue
            val frame = row.optInt("frame", -1)
            val ts = row.optLong("sensor_timestamp_ns", 0L)
            if (frame >= 0) {
                keyPoses += KeyPose(frame, ts, File(scan.imagesDir, name), pose.scaled(scale), parseKfLocal(row))
            }
        }
        if (keyPoses.isEmpty()) return emptyList()
        keyPoses.sortBy { it.frame }
        val byFrame = keyPoses.associateBy { it.frame }

        // Estimate actual median BA/VIO translation step scale across consecutive keyframes
        // so VIO propagation matches BA scale tightly (when caller passed default 1.0).
        val effectiveVioScale = if (abs(vioToPoseScale - 1.0) < 1e-6 && keyPoses.size >= 4) {
            val ratios = ArrayList<Double>(keyPoses.size)
            for (k in 1 until keyPoses.size) {
                val va = keyPoses[k - 1].vioPose ?: continue
                val vb = keyPoses[k].vioPose ?: continue
                val dVio = dist3(va.centre(), vb.centre())
                val dBa = dist3(keyPoses[k - 1].pose.centre(), keyPoses[k].pose.centre())
                if (dVio > 0.02 && dBa > 0.02) {
                    val r = dBa / dVio
                    if (r in 0.5..2.0) ratios.add(r)
                }
            }
            if (ratios.size >= 3) {
                ratios.sort()
                ratios[ratios.size / 2]
            } else vioToPoseScale
        } else vioToPoseScale

        fun pickColorSources(nearIdx: Int, frame: Int): List<ColorSource> {
            val out = ArrayList<ColorSource>(3)
            val seen = HashSet<Int>(3)
            fun add(idx: Int) {
                if (idx in keyPoses.indices && seen.add(idx)) {
                    val kp = keyPoses[idx]
                    out.add(ColorSource(kp.file, kp.pose))
                }
            }
            if (keyPoses.size >= 2 && abs(keyPoses[nearIdx].frame - frame) <= 1) {
                add(nearIdx + 1); add(nearIdx - 1); add(nearIdx)
            } else {
                add(nearIdx); add(nearIdx + 1); add(nearIdx - 1)
            }
            return out
        }

        fun resolve(frame: Int, ts: Long, frameVio: CameraPose?): ResolvedFramePose? {
            if (frame < 0) return null
            var lo = 0; var hi = keyPoses.size - 1
            while (lo < hi) {
                val mid = (lo + hi) / 2
                if (keyPoses[mid].frame < frame) lo = mid + 1 else hi = mid
            }
            byFrame[frame]?.let { exact ->
                val sources = pickColorSources(lo, frame)
                val primary = sources.first()
                return ResolvedFramePose(exact.pose, primary.file, primary.pose, false, true, sources)
            }
            fun extrapolateEdge(edge: KeyPose, nearIdx: Int): ResolvedFramePose? {
                val sources = pickColorSources(nearIdx, frame)
                val primary = sources.first()
                if (frameVio != null && edge.vioPose != null) {
                    val step = dist3(edge.vioPose.centre(), frameVio.centre()) * effectiveVioScale
                    val rot = rotationAngleDeg(edge.vioPose.r, frameVio.r)
                    if (step < 0.35 * effectiveVioScale && rot < 40.0) {
                        val prop = propagateFromAnchor(edge.pose, edge.vioPose, frameVio, effectiveVioScale)
                        return ResolvedFramePose(prop, primary.file, primary.pose, true, abs(frame - edge.frame) <= 1, sources)
                    }
                }
                if (abs(frame - edge.frame) <= 2) {
                    return ResolvedFramePose(edge.pose, primary.file, primary.pose, false, abs(frame - edge.frame) <= 1, sources)
                }
                return null
            }

            val right = keyPoses[lo]
            if (lo == 0) {
                return if (abs(right.frame - frame) <= 90) extrapolateEdge(right, 0) else null
            }
            val left = keyPoses[lo - 1]
            if (frame > right.frame) {
                return if (frame - right.frame <= 90) extrapolateEdge(right, lo) else null
            }
            val spanFrames = right.frame - left.frame
            if (spanFrames <= 0 || spanFrames > 300) {
                val nearIdx = if (abs(frame - left.frame) <= abs(right.frame - frame)) lo - 1 else lo
                return if (min(abs(frame - left.frame), abs(right.frame - frame)) <= 90) {
                    extrapolateEdge(keyPoses[nearIdx], nearIdx)
                } else null
            }
            val alpha = if (ts > 0L && left.ts > 0L && right.ts > left.ts) {
                (ts - left.ts).toDouble() / (right.ts - left.ts).toDouble()
            } else {
                (frame - left.frame).toDouble() / spanFrames.toDouble()
            }
            val nearIdx = if (alpha < 0.5) lo - 1 else lo
            val sources = pickColorSources(nearIdx, frame)
            val primary = sources.first()
            val isNearKf = abs(frame - left.frame) <= 1 || abs(right.frame - frame) <= 1

            if (frameVio != null && left.vioPose != null && right.vioPose != null) {
                val anchored = interpolatePoseVioAnchored(
                    left.pose, right.pose, left.vioPose, right.vioPose, frameVio, alpha, effectiveVioScale,
                )
                if (anchored != null) {
                    return ResolvedFramePose(anchored, primary.file, primary.pose, true, isNearKf, sources)
                }
            }
            val rotSpanDeg = rotationAngleDeg(left.pose.r, right.pose.r)
            val posSpan = dist3(left.pose.centre(), right.pose.centre())
            if (spanFrames > 15 || rotSpanDeg > 15.0 || posSpan > 0.25 * effectiveVioScale) return null
            val interp = interpolatePose(left.pose, right.pose, alpha)
            return ResolvedFramePose(interp, primary.file, primary.pose, false, isNearKf, sources)
        }

        val result = ArrayList<LaserFrame>()
        for (k in 0 until frames.length()) {
            val row = frames.optJSONObject(k) ?: continue
            val rel = row.optString("laser", "")
            if (rel.isEmpty()) continue
            val laserFile = File(scan.dir, rel)
            if (!laserFile.isFile || laserFile.length() < 12L) continue
            val frame = row.optInt("frame", -1)
            val ts = row.optLong("sensor_timestamp_ns", 0L)
            val resolved = resolve(frame, ts, parseLaserLocal(row)) ?: continue

            val raw = laserFile.readBytes()
            val n = raw.size / 12
            if (n <= 0) continue
            val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            val ptsM = FloatArray(n * 3)
            var kept = 0
            for (i in 0 until n) {
                val x = bb.getFloat(i * 12) * 0.001f
                val y = bb.getFloat(i * 12 + 4) * 0.001f
                val z = bb.getFloat(i * 12 + 8) * 0.001f
                if (x.isFinite() && y.isFinite() && z.isFinite() && z > 0.04f && z < 4.0f) {
                    ptsM[kept * 3] = x; ptsM[kept * 3 + 1] = y; ptsM[kept * 3 + 2] = z
                    kept++
                }
            }
            if (kept > 0) {
                result += LaserFrame(
                    frame = frame,
                    timestampNs = ts,
                    pose = resolved.pose,
                    pointsCamM = if (kept == n) ptsM else ptsM.copyOf(kept * 3),
                    keyframeFile = resolved.keyframeFile,
                    keyframePose = resolved.keyframePose,
                    vioAnchored = resolved.vioAnchored,
                    colorSources = resolved.colorSources,
                    isExactKeyframe = resolved.isExactKeyframe,
                )
            }
        }
        return result
    }

    // =========================================================================
    // Main Entry Point: Full Metrology Fusion Pipeline
    // =========================================================================

    fun fuse(
        scan: Scan,
        splatsDir: File,
        preferredVoxelMm: Float = 0.5f,
        splatPly: File? = null,
        onProgress: (Float, String) -> Unit = { _, _ -> },
    ): Result {
        onProgress(0.04f, "Loading bundle-adjusted poses…")
        val poses = readColmapPoses(File(scan.dir, "sparse/0/images.txt"))
            ?: error("Scan has not been reconstructed yet (missing sparse/0/images.txt)")
        val intr = readPrimaryIntrinsics(scan)
            ?: error("Missing camera intrinsics for scan")

        onProgress(0.10f, "Reading dense MVS point cloud…")
        val rawDense = readParallaxPly(scan.dense, maxPoints = 1_200_000)
            ?: readParallaxPly(scan.sparse, maxPoints = 1_200_000)
            ?: error("Missing dense.ply and sparse.ply")

        onProgress(0.18f, "Calibrating unbiased metric scale on BA keyframes…")
        val unscaledLaser = loadBaLaserFramesTyped(scan, poses, scale = 1.0)
        val coarseScale = if (unscaledLaser.isNotEmpty()) {
            estimateLaserScale(unscaledLaser, rawDense.xyzNxyz, 6, rawDense.count, intr)
        } else 1.0
        val laserScale = if (unscaledLaser.isNotEmpty() && rawDense.hasNormals) {
            estimateUnbiasedLaserScale(unscaledLaser, rawDense, coarseScale)
        } else coarseScale

        val scaledDense = if (abs(laserScale - 1.0) > 1e-4) {
            val s = laserScale.toFloat()
            val arr = rawDense.xyzNxyz.copyOf()
            for (i in 0 until rawDense.count) {
                arr[i * 6] *= s; arr[i * 6 + 1] *= s; arr[i * 6 + 2] *= s
            }
            rawDense.copy(xyzNxyz = arr)
        } else rawDense

        onProgress(0.26f, "Applying U2Net masks to MVS & laser…")
        val maskViews = loadMaskViews(scan, poses, laserScale, maxViews = 16)
        val (filteredDense, denseMasked) = filterByMasks(scan, scaledDense, poses, intr, laserScale, maskViews)
        val scaledLaser = if (unscaledLaser.isNotEmpty()) {
            if (abs(laserScale - 1.0) > 1e-4) loadBaLaserFramesTyped(scan, poses, laserScale) else unscaledLaser
        } else emptyList()
        val (maskedLaser, laserMasked) = filterLaserFramesByMasks(scaledLaser, maskViews, intr)
        val maskFiltered = denseMasked || laserMasked

        val exports = File(scan.dir, "exports").apply { mkdirs() }
        val spanM = robustSpanMetres(filteredDense, emptyList())
        val voxelMm = max(preferredVoxelMm, (spanM * 1000.0 / 600.0).toFloat()).coerceIn(0.4f, 6.0f)
        val voxelM = voxelMm * 0.001f
        val maxDepthM = max(4.0, spanM * 3.0)

        val resolvedSplat = splatPly?.takeIf { it.isFile && it.length() > 0L }
            ?: File(exports, "splat.ply").takeIf { it.isFile && it.length() > 0L }
        val splatSurfels = if (resolvedSplat != null) {
            onProgress(0.34f, "Sampling Cross3DGS surface surfels…")
            readCross3dgsSurfels(resolvedSplat, poses, intr, laserScale, maskViews, voxelM)
        } else null

        onProgress(0.42f, "Building 3D surface index & self-calibrating laser…")
        val surface = SurfaceIndex.fromClouds(filteredDense, splatSurfels, cellM = 0.006, maxPoints = 250_000)

        val extCal = if (maskedLaser.isNotEmpty() && !surface.isEmpty()) {
            refineLaserExtrinsics(maskedLaser, surface)
        } else {
            ExtrinsicCorrection(
                doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0),
                doubleArrayOf(0.0, 0.0, 0.0), false, 0.0, 0.0, 0.0, 0.0,
            )
        }
        val calibratedLaser = applyExtrinsicToFrames(maskedLaser, extCal)

        onProgress(0.50f, "Snapping laser sweeps onto BA surface (Point-to-Plane ICP)…")
        val icpSummary = if (calibratedLaser.isNotEmpty() && !surface.isEmpty()) {
            refineLaserSweepsIcp(calibratedLaser, surface)
        } else {
            IcpSummary(calibratedLaser, calibratedLaser.size, 0, 0.0, 0.0)
        }
        val icpFrames = icpSummary.frames

        // Stage 4: Per-point residual & incidence-angle gating + glare-free HD RGB.
        var laserRefinedPly: File? = null
        val worldLaserXyz = ArrayList<Float>()
        val worldLaserRgb = ArrayList<Byte>()
        val cleanFrames = ArrayList<LaserFrame>(icpFrames.size)
        val cleanRgbs = ArrayList<ByteArray>(icpFrames.size)
        val cleanWeights = ArrayList<FloatArray>(icpFrames.size)

        if (icpFrames.isNotEmpty()) {
            onProgress(0.58f, "Gating & coloring ${icpFrames.size} ICP-aligned laser sweeps…")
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
            val useSurfaceGate = !surface.isEmpty()
            for (lf in icpFrames) {
                val r = lf.pose.r; val t = lf.pose.t
                val camC = lf.pose.centre()
                val sources = lf.colorSources.ifEmpty {
                    val f = lf.keyframeFile; val p = lf.keyframePose
                    if (f != null && p != null) listOf(ColorSource(f, p)) else emptyList()
                }
                val loadedSources = sources.mapNotNull { src ->
                    val b = if (src.file.isFile) loadRgb565(src.file) else null
                    if (b != null) src.pose to b else null
                }
                val pts = lf.pointsCamM
                val n = pts.size / 3
                val keptCam = FloatArray(pts.size)
                val keptRgb = ByteArray(n * 3)
                val keptW = FloatArray(n)
                var kept = 0

                for (i in 0 until n) {
                    val px = pts[i * 3].toDouble(); val py = pts[i * 3 + 1].toDouble(); val pz = pts[i * 3 + 2].toDouble()
                    val dx = px - t[0]; val dy = py - t[1]; val dz = pz - t[2]
                    val wx = r[0] * dx + r[3] * dy + r[6] * dz
                    val wy = r[1] * dx + r[4] * dy + r[7] * dz
                    val wz = r[2] * dx + r[5] * dy + r[8] * dz
                    if (!wx.isFinite() || !wy.isFinite() || !wz.isFinite()) continue

                    var incidenceWeight = 1.0f
                    if (useSurfaceGate) {
                        val hit = surface.findNearest(wx, wy, wz, 0.008) ?: continue
                        if (abs(hit.signedP2p) > 0.005) continue
                        val vx = camC[0] - wx; val vy = camC[1] - wy; val vz = camC[2] - wz
                        val vl = sqrt(vx * vx + vy * vy + vz * vz).coerceAtLeast(1e-6)
                        val cosInc = abs((vx * hit.nx + vy * hit.ny + vz * hit.nz) / vl)
                        if (cosInc < 0.20) continue
                        // Weight sharply by incidence cosine AND residual proximity to the BA surface.
                        val prox = (1.0 - abs(hit.signedP2p) / 0.005).coerceIn(0.25, 1.0)
                        incidenceWeight = (cosInc * prox).toFloat().coerceIn(0.20f, 1.0f)
                    }

                    var sampledCount = 0
                    for ((kp, bmp) in loadedSources) {
                        val kr = kp.r; val kt = kp.t
                        val cz = kr[6] * wx + kr[7] * wy + kr[8] * wz + kt[2]
                        if (cz <= 0.02) continue
                        val cx = kr[0] * wx + kr[1] * wy + kr[2] * wz + kt[0]
                        val cy = kr[3] * wx + kr[4] * wy + kr[5] * wz + kt[1]
                        val u = ((intr.fx * cx / cz + intr.cx) * bmp.width / max(1, intr.width)).roundToInt()
                        val v = ((intr.fy * cy / cz + intr.cy) * bmp.height / max(1, intr.height)).roundToInt()
                        if (u in 0 until bmp.width && v in 0 until bmp.height) {
                            rgbScratch[sampledCount++] = bmp.getPixel(u, v)
                            if (sampledCount == rgbScratch.size) break
                        }
                    }
                    val rgbInt = if (sampledCount > 0) {
                        pickCleanestRgb(if (sampledCount == rgbScratch.size) rgbScratch else rgbScratch.copyOf(sampledCount))
                    } else 0xB8B8B8
                    val rb = ((rgbInt shr 16) and 0xFF).toByte()
                    val gb = ((rgbInt shr 8) and 0xFF).toByte()
                    val bb = (rgbInt and 0xFF).toByte()

                    keptCam[kept * 3] = pts[i * 3]
                    keptCam[kept * 3 + 1] = pts[i * 3 + 1]
                    keptCam[kept * 3 + 2] = pts[i * 3 + 2]
                    keptRgb[kept * 3] = rb; keptRgb[kept * 3 + 1] = gb; keptRgb[kept * 3 + 2] = bb
                    keptW[kept] = incidenceWeight
                    kept++

                    worldLaserXyz.add(wx.toFloat()); worldLaserXyz.add(wy.toFloat()); worldLaserXyz.add(wz.toFloat())
                    worldLaserRgb.add(rb); worldLaserRgb.add(gb); worldLaserRgb.add(bb)
                }
                if (kept > 0) {
                    cleanFrames.add(lf.copy(pointsCamM = if (kept == n) keptCam else keptCam.copyOf(kept * 3)))
                    cleanRgbs.add(if (kept == n) keptRgb else keptRgb.copyOf(kept * 3))
                    cleanWeights.add(if (kept == n) keptW else keptW.copyOf(kept))
                }
            }
            for (b in bitmaps.values) b?.recycle()
            bitmaps.clear()

            if (worldLaserXyz.isNotEmpty()) {
                val outLaser = File(exports, "laser-ba-refined.ply")
                writeColoredCloudPly(outLaser, worldLaserXyz, worldLaserRgb, toMm = true)
                laserRefinedPly = outLaser
            }
        }

        val laserSplat = laserRefinedPly?.let { ply ->
            val dst = File(splatsDir.apply { mkdirs() }, "laser-ba-${scan.name}.splat")
            if (runCatching { SplatExporter.convert(ply, dst, voxelMm = 0f) > 0 }.getOrDefault(false)) dst else null
        }

        onProgress(0.68f, "Writing fused point cloud…")
        val cloudPly = File(exports, "fused-cloud.ply")
        writeFusedCloudPly(cloudPly, worldLaserXyz, worldLaserRgb, filteredDense, splatSurfels, toMm = true)
        val previewSplat = File(splatsDir.apply { mkdirs() }, "fused-${scan.name}.splat")
        val splatOk = runCatching { SplatExporter.convert(cloudPly, previewSplat, voxelMm = 0f) > 0 }.getOrDefault(false)

        onProgress(0.72f, "Fusing into native TSDF (${String.format("%.2f", voxelMm)} mm voxels)…")
        val stlFile = File(exports, "fused-mesh.stl")
        val meshPlyFile = File(exports, "fused-mesh.ply")
        var triangles = 0
        if (NativeLiveTsdf.available) {
            val handle = NativeLiveTsdf.nativeCreate(voxelM, voxelM * 4.0f, 262144, maxDepthM)
            try {
                // Pass 1: ICP-snapped, incidence-weighted, HD-colored laser sweeps (base weight = 4.5
                // so >= 2 agreeing sweeps build consensus laserWeight > 6.0 and lock sharp micro-details).
                for (fi in cleanFrames.indices) {
                    val lf = cleanFrames[fi]
                    NativeLiveTsdf.nativeIntegrateLaserWeighted(
                        handle, lf.pose.r, lf.pose.t, lf.pointsCamM, cleanRgbs[fi], cleanWeights[fi], 4.5f,
                    )
                }
                // Pass 2: Dense MVS oriented point cloud (metric multi-view surface, weight = 2.5).
                onProgress(0.80f, "Integrating ${filteredDense.count} MVS points…")
                if (filteredDense.count > 0 && filteredDense.hasNormals) {
                    NativeLiveTsdf.nativeIntegrateOrientedPoints(
                        handle, filteredDense.xyzNxyz, filteredDense.rgb, filteredDense.count, 2.5f,
                    )
                }
                // Pass 3: Trained Cross3DGS opaque surfels (macro gap fill, weight = 1.0).
                if (splatSurfels != null && splatSurfels.count > 0) {
                    onProgress(0.86f, "Integrating ${splatSurfels.count} Cross3DGS surfels…")
                    NativeLiveTsdf.nativeIntegrateOrientedPoints(
                        handle, splatSurfels.xyzNxyz, splatSurfels.rgb, splatSurfels.count, 1.0f,
                    )
                }
                onProgress(0.92f, "Extracting sharp-edge Dual Contouring mesh…")
                var stlTris = NativeLiveTsdf.nativeWriteMeshStlDualContouring(handle, stlFile.absolutePath, true)
                var plyTris = NativeLiveTsdf.nativeWriteMeshPlyDualContouring(handle, meshPlyFile.absolutePath, true)
                if (stlTris <= 0) stlTris = NativeLiveTsdf.nativeWriteMeshStl(handle, stlFile.absolutePath, true)
                if (plyTris <= 0) NativeLiveTsdf.nativeWriteMeshPly(handle, meshPlyFile.absolutePath, true)
                triangles = max(0, stlTris)
            } finally {
                NativeLiveTsdf.nativeDestroy(handle)
            }
        }

        onProgress(1.0f, "Fusion complete")
        val laserPtCount = worldLaserXyz.size / 3
        val splatPtCount = splatSurfels?.count ?: 0
        val vioAnchoredCount = cleanFrames.count { it.vioAnchored }
        Log.i(
            TAG,
            "fused scan=${scan.name} laserPts=$laserPtCount mvsPts=${filteredDense.count} splatPts=$splatPtCount " +
                "icp=${icpSummary.acceptedFrames}/${icpSummary.acceptedFrames + icpSummary.rejectedFrames} " +
                "p2p=%.2f->%.2fmm scale=%.4f voxel=%.2fmm tris=$triangles masked=$maskFiltered"
                    .format(icpSummary.preMedianMm, icpSummary.postMedianMm, laserScale, voxelMm),
        )
        return Result(
            stlFile = stlFile,
            meshPlyFile = meshPlyFile.takeIf { it.isFile && it.length() > 0L },
            cloudPlyFile = cloudPly,
            laserRefinedPlyFile = laserRefinedPly,
            previewSplatFile = previewSplat.takeIf { splatOk && it.isFile },
            laserSplatFile = laserSplat,
            triangles = triangles,
            laserPoints = laserPtCount,
            mvsPoints = filteredDense.count,
            laserScale = laserScale,
            voxelMm = voxelMm,
            maskFiltered = maskFiltered,
            vioAnchoredFrames = vioAnchoredCount,
            splatPoints = splatPtCount,
            preIcpMedianMm = icpSummary.preMedianMm.toFloat(),
            postIcpMedianMm = icpSummary.postMedianMm.toFloat(),
            icpAcceptedFrames = icpSummary.acceptedFrames,
            icpRejectedFrames = icpSummary.rejectedFrames,
        )
    }

    // =========================================================================
    // Intrinsics, Span & Binary PLY Writers
    // =========================================================================

    fun readPrimaryIntrinsics(scan: Scan): Intrinsics? {
        val camTxt = File(scan.dir, "sparse/0/cameras.txt")
        if (camTxt.isFile) {
            camTxt.bufferedReader().useLines { lines ->
                for (line in lines) {
                    val s = line.trim()
                    if (s.isEmpty() || s.startsWith("#")) continue
                    val p = s.split(Regex("\\s+"))
                    if (p.size < 8) continue
                    val w = p[2].toIntOrNull() ?: continue
                    val h = p[3].toIntOrNull() ?: continue
                    val fx = p[4].toDoubleOrNull() ?: continue
                    val fy = p[5].toDoubleOrNull() ?: continue
                    val cx = p[6].toDoubleOrNull() ?: continue
                    val cy = p[7].toDoubleOrNull() ?: continue
                    return Intrinsics(w, h, fx, fy, cx, cy, 0.0, 0.0, 0.0, 0.0, 0.0, true)
                }
            }
        }
        return scan.load()?.cameras?.firstOrNull()?.intr
    }

    internal fun robustSpanMetres(dense: DenseCloud, laserXyz: List<Float>): Double {
        val xs = ArrayList<Float>(); val ys = ArrayList<Float>(); val zs = ArrayList<Float>()
        if (laserXyz.size >= 30) {
            val step = max(1, (laserXyz.size / 3) / 5000)
            var i = 0
            while (i * 3 + 2 < laserXyz.size) {
                xs.add(laserXyz[i * 3]); ys.add(laserXyz[i * 3 + 1]); zs.add(laserXyz[i * 3 + 2])
                i += step
            }
        } else if (dense.count > 0) {
            val step = max(1, dense.count / 5000)
            var i = 0
            while (i < dense.count) {
                xs.add(dense.xyzNxyz[i * 6]); ys.add(dense.xyzNxyz[i * 6 + 1]); zs.add(dense.xyzNxyz[i * 6 + 2])
                i += step
            }
        }
        if (xs.size < 4) return 0.3
        xs.sort(); ys.sort(); zs.sort()
        val lo = (xs.size * 0.05).toInt()
        val hi = min(xs.size - 1, (xs.size * 0.95).toInt())
        return max(xs[hi] - xs[lo], max(ys[hi] - ys[lo], zs[hi] - zs[lo])).toDouble().coerceIn(0.05, 5.0)
    }

    private fun writeColoredCloudPly(out: File, xyz: List<Float>, rgb: List<Byte>, toMm: Boolean) {
        val n = xyz.size / 3
        val s = if (toMm) 1000f else 1f
        val hdr = "ply\nformat binary_little_endian 1.0\n" +
            "element vertex $n\n" +
            "property float x\nproperty float y\nproperty float z\n" +
            "property uchar red\nproperty uchar green\nproperty uchar blue\nend_header\n"
        FileOutputStream(out).use { os ->
            os.write(hdr.toByteArray(Charsets.US_ASCII))
            val chunk = ByteBuffer.allocate(min(n, 4096) * 15).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until n) {
                if (chunk.remaining() < 15) {
                    os.write(chunk.array(), 0, chunk.position()); chunk.clear()
                }
                chunk.putFloat(xyz[i * 3] * s); chunk.putFloat(xyz[i * 3 + 1] * s); chunk.putFloat(xyz[i * 3 + 2] * s)
                chunk.put(rgb[i * 3]); chunk.put(rgb[i * 3 + 1]); chunk.put(rgb[i * 3 + 2])
            }
            if (chunk.position() > 0) os.write(chunk.array(), 0, chunk.position())
        }
    }

    private fun writeFusedCloudPly(
        out: File,
        laserXyz: List<Float>,
        laserRgb: List<Byte>,
        dense: DenseCloud,
        splatSurfels: DenseCloud? = null,
        toMm: Boolean,
    ) {
        val nLaser = laserXyz.size / 3
        val nSplat = splatSurfels?.count ?: 0
        val total = nLaser + dense.count + nSplat
        val s = if (toMm) 1000f else 1f
        val hdr = "ply\nformat binary_little_endian 1.0\n" +
            "element vertex $total\n" +
            "property float x\nproperty float y\nproperty float z\n" +
            "property uchar red\nproperty uchar green\nproperty uchar blue\nend_header\n"
        FileOutputStream(out).use { os ->
            os.write(hdr.toByteArray(Charsets.US_ASCII))
            val chunk = ByteBuffer.allocate(4096 * 15).order(ByteOrder.LITTLE_ENDIAN)
            fun flushIfNeeded() {
                if (chunk.remaining() < 15) {
                    os.write(chunk.array(), 0, chunk.position()); chunk.clear()
                }
            }
            for (i in 0 until nLaser) {
                flushIfNeeded()
                chunk.putFloat(laserXyz[i * 3] * s); chunk.putFloat(laserXyz[i * 3 + 1] * s); chunk.putFloat(laserXyz[i * 3 + 2] * s)
                chunk.put(laserRgb[i * 3]); chunk.put(laserRgb[i * 3 + 1]); chunk.put(laserRgb[i * 3 + 2])
            }
            for (i in 0 until dense.count) {
                flushIfNeeded()
                val fo = i * 6; val co = i * 3
                chunk.putFloat(dense.xyzNxyz[fo] * s); chunk.putFloat(dense.xyzNxyz[fo + 1] * s); chunk.putFloat(dense.xyzNxyz[fo + 2] * s)
                chunk.put(dense.rgb[co]); chunk.put(dense.rgb[co + 1]); chunk.put(dense.rgb[co + 2])
            }
            if (splatSurfels != null) {
                for (i in 0 until nSplat) {
                    flushIfNeeded()
                    val fo = i * 6; val co = i * 3
                    chunk.putFloat(splatSurfels.xyzNxyz[fo] * s); chunk.putFloat(splatSurfels.xyzNxyz[fo + 1] * s); chunk.putFloat(splatSurfels.xyzNxyz[fo + 2] * s)
                    chunk.put(splatSurfels.rgb[co]); chunk.put(splatSurfels.rgb[co + 1]); chunk.put(splatSurfels.rgb[co + 2])
                }
            }
            if (chunk.position() > 0) os.write(chunk.array(), 0, chunk.position())
        }
    }

    private fun indexOfBytes(hay: ByteArray, needle: ByteArray): Int {
        val limit = min(hay.size - needle.size, 8192)
        outer@ for (i in 0..limit) {
            for (j in needle.indices) if (hay[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }
}
