package com.rawmechatronics.easyscanner

import android.util.Log
import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * Kotlin front-end for the native OpenCV `DICT_4X4_50` sub-pixel 3D tag constellation tracker
 * (`tag_tracker_jni.cpp` inside `libsupervins_jni.so`).
 *
 * Each detected tag supplies 4 sub-pixel corners and its exact projective center. Once >= 1 tag
 * establishes the metric world frame (using the physical [tagSizeMm], default 12.0 mm), additional
 * tags are automatically added and triangulated across camera viewpoints into a rigid 3D
 * constellation solved via `SOLVEPNP_SQPNP` + Levenberg-Marquardt refinement.
 */
class TagTracker(initialTagSizeMm: Double = TagSheetPdf.DEFAULT_TAG_SIZE_MM) {

    enum class Mode(val label: String, val prefValue: String) {
        OFF("VIO", "off"),
        VIO_PLUS_TAGS("VIO+Tags", "vio_tags"),
        TAGS_ONLY("Tags", "tags_only");

        companion object {
            fun fromPref(v: String?): Mode = when (v) {
                "vio_tags" -> VIO_PLUS_TAGS
                "tags_only" -> TAGS_ONLY
                else -> OFF
            }
        }
    }

    data class DetectedTag(
        val id: Int,
        /** 8 floats: `[c0x, c0y, c1x, c1y, c2x, c2y, c3x, c3y]` in analysis-frame pixels. */
        val corners: FloatArray,
        val centerX: Float,
        val centerY: Float,
        /** 0 = unmapped, 1 = provisional IPPE seed, 2 = multi-view triangulated landmark. */
        val mapState: Int,
    )

    data class Snapshot(
        val pose16: DoubleArray?,
        val tags: List<DetectedTag>,
        val visibleTags: Int,
        val visibleMappedTags: Int,
        val totalMappedTags: Int,
        val reprojRmsPx: Double,
        val detectMs: Double,
        val frameW: Int,
        val frameH: Int,
        /** 0 = none, 1 = tags_only, 2 = vio+tags locked, 3 = vio+tags bridging. */
        val poseSource: Int = 0,
    ) {
        val poseValid: Boolean get() = pose16 != null
        val isHybridLocked: Boolean get() = poseSource == POSE_SRC_HYBRID_LOCKED
        val isHybridBridging: Boolean get() = poseSource == POSE_SRC_HYBRID_BRIDGE
    }

    @Volatile var mode: Mode = Mode.OFF
    val enabled: Boolean get() = mode != Mode.OFF
    @Volatile var maskLaser: Boolean = true
    @Volatile var tagSizeMm: Double = initialTagSizeMm.coerceIn(4.0, 200.0)
        private set
    @Volatile var latest: Snapshot? = null
        private set

    private val lock = Any()
    private var handle: Long = 0L
    private val poseBuf = DoubleArray(16)
    private val detBuf = FloatArray(MAX_TAGS * DET_STRIDE)
    private val statsBuf = DoubleArray(7)

    fun setTagSizeMm(sizeMm: Double) {
        val clamped = sizeMm.coerceIn(4.0, 200.0)
        tagSizeMm = clamped
        synchronized(lock) {
            if (handle != 0L) {
                runCatching { NativeLib.nativeTagSetSize(handle, clamped) }
            }
        }
    }

    fun reset() {
        latest = null
        synchronized(lock) {
            if (handle != 0L) {
                runCatching { NativeLib.nativeTagReset(handle) }
            }
        }
    }

    fun release() {
        latest = null
        synchronized(lock) {
            val h = handle
            handle = 0L
            if (h != 0L) {
                runCatching { NativeLib.nativeTagDestroy(h) }
            }
        }
    }

    /**
     * Runs tag detection + constellation PnP (or Hybrid VIO + Tags SE(3) fusion when
     * [vioPose16] is non-null in [Mode.VIO_PLUS_TAGS]) on one camera Y-plane frame.
     * Called on [FrameProcessor]'s processing thread.
     */
    fun processFrame(
        yBuf: ByteBuffer,
        yStride: Int,
        width: Int,
        height: Int,
        fx: Double,
        fy: Double,
        cx: Double,
        cy: Double,
        dist5: DoubleArray?,
        vioPose16: DoubleArray? = null,
    ): Snapshot? {
        val curMode = mode
        if (curMode == Mode.OFF || !NativeLib.hasSuperVins) return null
        val yDup = yBuf.duplicate()
        yDup.rewind()
        val feedVio = if (curMode == Mode.VIO_PLUS_TAGS) vioPose16 else null
        val count: Int
        val poseCopy: DoubleArray?
        val tagsList: ArrayList<DetectedTag>
        val visMapped: Int
        val totalMapped: Int
        val rms: Double
        val ms: Double
        val srcCode: Int

        synchronized(lock) {
            if (handle == 0L) {
                handle = try {
                    NativeLib.nativeTagCreate(tagSizeMm)
                } catch (t: Throwable) {
                    Log.w(TAG, "nativeTagCreate failed", t)
                    return null
                }
            }
            if (handle == 0L) return null
            count = try {
                NativeLib.nativeTagProcessFrame(
                    handle, yDup, yStride, width, height,
                    fx, fy, cx, cy, dist5,
                    feedVio,
                    poseBuf, detBuf, statsBuf,
                )
            } catch (t: Throwable) {
                Log.w(TAG, "nativeTagProcessFrame failed", t)
                return null
            }
            val valid = statsBuf[0] > 0.5
            poseCopy = if (valid) poseBuf.copyOf() else null
            visMapped = statsBuf[2].toInt()
            totalMapped = statsBuf[3].toInt()
            rms = statsBuf[4]
            ms = statsBuf[5]
            srcCode = statsBuf[6].toInt()

            tagsList = ArrayList(count)
            for (i in 0 until count) {
                val base = i * DET_STRIDE
                val c = FloatArray(8)
                System.arraycopy(detBuf, base + 1, c, 0, 8)
                tagsList.add(
                    DetectedTag(
                        id = detBuf[base].toInt(),
                        corners = c,
                        centerX = detBuf[base + 9],
                        centerY = detBuf[base + 10],
                        mapState = detBuf[base + 11].toInt(),
                    )
                )
            }
        }

        val snap = Snapshot(
            pose16 = poseCopy,
            tags = tagsList,
            visibleTags = count,
            visibleMappedTags = visMapped,
            totalMappedTags = totalMapped,
            reprojRmsPx = rms,
            detectMs = ms,
            frameW = width,
            frameH = height,
            poseSource = srcCode,
        )
        latest = snap
        return snap
    }

    companion object {
        private const val TAG = "TagTracker"
        const val DET_STRIDE = 12
        const val MAX_TAGS = 64
        const val POSE_SRC_NONE = 0
        const val POSE_SRC_TAGS_ONLY = 1
        const val POSE_SRC_HYBRID_LOCKED = 2
        const val POSE_SRC_HYBRID_BRIDGE = 3

        /**
         * Exact projective center of a convex quad (intersection of diagonals c0-c2 and c1-c3).
         * Mirrors `projectiveCenter` in `tag_tracker_jni.cpp`.
         */
        fun projectiveQuadCenter(corners8: FloatArray): Pair<Float, Float> {
            val x0 = corners8[0].toDouble(); val y0 = corners8[1].toDouble()
            val x1 = corners8[2].toDouble(); val y1 = corners8[3].toDouble()
            val x2 = corners8[4].toDouble(); val y2 = corners8[5].toDouble()
            val x3 = corners8[6].toDouble(); val y3 = corners8[7].toDouble()
            val dx1 = x2 - x0; val dy1 = y2 - y0
            val dx2 = x3 - x1; val dy2 = y3 - y1
            val denom = dx1 * dy2 - dy1 * dx2
            if (abs(denom) > 1e-6) {
                val u = ((x1 - x0) * dy2 - (y1 - y0) * dx2) / denom
                if (u in 0.05..0.95) {
                    return (x0 + u * dx1).toFloat() to (y0 + u * dy1).toFloat()
                }
            }
            return (0.25 * (x0 + x1 + x2 + x3)).toFloat() to (0.25 * (y0 + y1 + y2 + y3)).toFloat()
        }

        /**
         * Returns true if pixel `(px, py)` lies inside the detected tag quad expanded radially
         * from its center by [expandScale] (e.g. `1.25f` covers the quiet border around the tag).
         */
        fun isPointInsideTag(px: Float, py: Float, tag: DetectedTag, expandScale: Float = 1.25f): Boolean {
            val c = tag.corners
            val cx = tag.centerX
            val cy = tag.centerY
            var sign = 0
            for (i in 0 until 4) {
                val j = (i + 1) and 3
                val ax = cx + (c[i * 2] - cx) * expandScale
                val ay = cy + (c[i * 2 + 1] - cy) * expandScale
                val bx = cx + (c[j * 2] - cx) * expandScale
                val by = cy + (c[j * 2 + 1] - cy) * expandScale
                val cross = (bx - ax) * (py - ay) - (by - ay) * (px - ax)
                if (cross > 0f) {
                    if (sign < 0) return false
                    sign = 1
                } else if (cross < 0f) {
                    if (sign > 0) return false
                    sign = -1
                }
            }
            return true
        }

        /**
         * Strips laser points that land on any detected tag sticker (plus quiet-border margin)
         * from `LASER_RAW`, `LASER_IN`, and `LASER_CAM` layers in-place.
         *
         * For `LASER_CAM` (3D camera-frame points in mm), each point is projected back to pixels
         * using `(fx, fy, cx, cy)` so sticker-surface laser hits never create depth bumps.
         */
        fun maskLaserInPlace(
            r: FrameResult,
            tags: List<DetectedTag>,
            expandScale: Float = 1.25f,
        ): Int {
            if (tags.isEmpty() || r.length <= FrameResult.H.LEN) return 0
            val fx = r[FrameResult.H.FX]
            val fy = r[FrameResult.H.FY]
            val cx = r[FrameResult.H.CX]
            val cy = r[FrameResult.H.CY]
            val hasK = fx > 10f && fy > 10f

            var removed = 0
            var read = FrameResult.H.LEN
            var write = FrameResult.H.LEN
            val data = r.data
            while (read + 3 <= r.length) {
                val kind = data[read].toInt()
                val stride = data[read + 1].toInt()
                val count = data[read + 2].toInt()
                val total = 3 + stride * count
                val is2dLaser = (kind == FrameResult.Layer.LASER_RAW || kind == FrameResult.Layer.LASER_IN) && stride == 2
                val is3dLaser = (kind == FrameResult.Layer.LASER_CAM) && stride == 3 && hasK

                if ((is2dLaser || is3dLaser) && count > 0) {
                    val headerWrite = write
                    data[write++] = kind.toFloat()
                    data[write++] = stride.toFloat()
                    write++ // placeholder for kept count
                    var kept = 0
                    val srcBase = read + 3
                    for (i in 0 until count) {
                        val off = srcBase + i * stride
                        val px: Float
                        val py: Float
                        if (is2dLaser) {
                            px = data[off]
                            py = data[off + 1]
                        } else {
                            val lz = data[off + 2]
                            if (lz <= 1f) {
                                // Keep degenerate check consistent; skip invalid Z
                                removed++
                                continue
                            }
                            px = fx * (data[off] / lz) + cx
                            py = fy * (data[off + 1] / lz) + cy
                        }
                        var masked = false
                        for (t in tags) {
                            if (isPointInsideTag(px, py, t, expandScale)) {
                                masked = true
                                break
                            }
                        }
                        if (masked) {
                            removed++
                        } else {
                            for (k in 0 until stride) data[write++] = data[off + k]
                            kept++
                        }
                    }
                    if (kept == 0) {
                        write = headerWrite // drop empty layer cleanly
                    } else {
                        data[headerWrite + 2] = kept.toFloat()
                    }
                } else {
                    if (write != read) System.arraycopy(data, read, data, write, total)
                    write += total
                }
                read += total
            }
            r.length = write
            return removed
        }
    }
}
