package com.tomppi.splatproto

import android.os.Build
import java.util.concurrent.TimeUnit

/** Pinhole + Brown-Conrady intrinsics in pixels of one output stream (OpenCV convention). */
data class Intrinsics(
    val width: Int,
    val height: Int,
    val fx: Double,
    val fy: Double,
    val cx: Double,
    val cy: Double,
    val k1: Double = 0.0,
    val k2: Double = 0.0,
    val p1: Double = 0.0,
    val p2: Double = 0.0,
    val k3: Double = 0.0,
    val calibrated: Boolean,
)

/** Processing options passed to native Parallax SfM / Dense MVS. */
data class Processing(
    val name: String,
    val featureMaxSide: Int,
    val maxFeatures: Int,
    val denseMaxSide: Int,
    val maxDenseImages: Int,
    val dense: Boolean = true,
) {
    fun asOptions(markerSizeMm: Int = 0) = intArrayOf(
        if (dense) 1 else 0,
        featureMaxSide,
        maxFeatures,
        denseMaxSide,
        maxDenseImages,
        markerSizeMm,
    )
}

/** Minimal device identity metadata embedded into `scan.json`. */
object DeviceProbe {

    fun identity(): Map<String, String> = identity

    private val identity: Map<String, String> by lazy {
        mapOf(
            "device" to "${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})",
            "android" to "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
            "rom" to rom(),
            "soc" to soc(),
        )
    }

    private fun prop(key: String): String = runCatching {
        val p = ProcessBuilder("getprop", key).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText().trim()
        p.waitFor(2, TimeUnit.SECONDS)
        out
    }.getOrDefault("")

    fun rom(): String {
        val lineage = prop("ro.lineage.version")
        val name = when {
            lineage.isNotEmpty() -> "LineageOS $lineage"
            prop("ro.build.version.oneui").isNotEmpty() -> "Samsung One UI ${prop("ro.build.version.oneui")}"
            prop("ro.e.version").isNotEmpty() -> "/e/OS ${prop("ro.e.version")}"
            prop("ro.modversion").isNotEmpty() -> prop("ro.modversion")
            else -> Build.DISPLAY
        }
        return "$name (${Build.TYPE}, ${Build.TAGS})"
    }

    fun soc(): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && Build.SOC_MODEL != Build.UNKNOWN) {
            return "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}".trim()
        }
        return prop("ro.board.platform").ifEmpty { Build.HARDWARE }
    }
}
