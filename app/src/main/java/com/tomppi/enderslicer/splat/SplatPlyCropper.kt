package com.tomppi.enderslicer.splat

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Lossless 3D oriented bounding-box cropper for both `.splat` (32-byte Gaussian splat)
 * and `.ply` (3DGS Gaussian PLY, binary little-endian or ASCII point clouds, and triangle
 * mesh PLYs with `element face` remapping).
 *
 * Every kept record's raw vertex bytes (SH coefficients, opacities, scales, rotations,
 * normals, colours) are copied byte-for-byte without re-quantization.
 */
object SplatPlyCropper {

    /**
     * Oriented 3D box in viewer coordinates:
     * a viewer-space point `p` is inside when `|R^T * (p - center)| <= (hx, hy, hz)`,
     * where `R = Rz(rzDeg) * Ry(ryDeg) * Rx(rxDeg)`.
     */
    data class CropBox(
        val cx: Double,
        val cy: Double,
        val cz: Double,
        val hx: Double,
        val hy: Double,
        val hz: Double,
        val rxDeg: Double = 0.0,
        val ryDeg: Double = 0.0,
        val rzDeg: Double = 0.0,
        val invert: Boolean = false,
    ) {
        // Precomputed R^T rows so per-point containment is 9 multiplies + 3 abs checks.
        private val r00: Double; private val r01: Double; private val r02: Double
        private val r10: Double; private val r11: Double; private val r12: Double
        private val r20: Double; private val r21: Double; private val r22: Double

        init {
            val rx = Math.toRadians(rxDeg)
            val ry = Math.toRadians(ryDeg)
            val rz = Math.toRadians(rzDeg)
            val cxr = cos(rx); val sxr = sin(rx)
            val cyr = cos(ry); val syr = sin(ry)
            val czr = cos(rz); val szr = sin(rz)
            // R = Rz * Ry * Rx
            val m00 = czr * cyr
            val m01 = czr * syr * sxr - szr * cxr
            val m02 = czr * syr * cxr + szr * sxr
            val m10 = szr * cyr
            val m11 = szr * syr * sxr + czr * cxr
            val m12 = szr * syr * cxr - czr * sxr
            val m20 = -syr
            val m21 = cyr * sxr
            val m22 = cyr * cxr
            // Store R^T rows
            r00 = m00; r01 = m10; r02 = m20
            r10 = m01; r11 = m11; r12 = m21
            r20 = m02; r21 = m12; r22 = m22
        }

        fun keepViewerPoint(vx: Double, vy: Double, vz: Double): Boolean {
            if (!vx.isFinite() || !vy.isFinite() || !vz.isFinite()) return false
            val dx = vx - cx
            val dy = vy - cy
            val dz = vz - cz
            val lx = r00 * dx + r01 * dy + r02 * dz
            val ly = r10 * dx + r11 * dy + r12 * dz
            val lz = r20 * dx + r21 * dy + r22 * dz
            val inside = abs(lx) <= hx && abs(ly) <= hy && abs(lz) <= hz
            return if (invert) !inside else inside
        }
    }

    /**
     * Maps raw file `(x, y, z)` coordinates into viewer coordinates when the viewer displayed
     * a recentered / axis-swapped preview `.splat` for a non-Gaussian PLY point cloud:
     * `vx = x - offX`, `vy = -(z - offZ)`, `vz = -(y - offY)`.
     */
    data class PreviewTransform(
        val offX: Double = 0.0,
        val offY: Double = 0.0,
        val offZ: Double = 0.0,
        val swapFlipYz: Boolean = false,
    ) {
        fun keepRawPoint(box: CropBox, x: Double, y: Double, z: Double): Boolean {
            return if (swapFlipYz) {
                box.keepViewerPoint(x - offX, -(z - offZ), -(y - offY))
            } else {
                box.keepViewerPoint(x - offX, y - offY, z - offZ)
            }
        }

        companion object {
            val IDENTITY = PreviewTransform()
        }
    }

    data class CropResult(
        val outFile: File,
        val originalCount: Int,
        val keptCount: Int,
        val originalFaces: Int = 0,
        val keptFaces: Int = 0,
    )

    /**
     * Crops [input] into [output] atomically (via a `.tmp` sibling + rename).
     * [output] may equal [input] for safe in-place overwrite.
     */
    fun crop(
        input: File,
        output: File,
        box: CropBox,
        transform: PreviewTransform = PreviewTransform.IDENTITY,
    ): CropResult {
        require(input.isFile) { "Input file does not exist: ${input.absolutePath}" }
        val ext = input.extension.lowercase()
        val tmp = File(output.parentFile ?: input.parentFile, output.name + ".crop.tmp")
        try {
            val res = when (ext) {
                "splat" -> cropSplat(input, tmp, output, box, transform)
                "ply" -> cropPly(input, tmp, output, box, transform)
                else -> throw IllegalArgumentException("Unsupported format for box crop: .$ext (supports .splat and .ply)")
            }
            if (res.keptCount <= 0) {
                tmp.delete()
                throw IllegalStateException("Nothing inside the crop box (0 of ${res.originalCount} points kept).")
            }
            if (output.exists() && output.canonicalPath != tmp.canonicalPath) {
                output.delete()
            }
            check(tmp.renameTo(output)) { "Could not save cropped file to ${output.name}" }
            return res
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
    }

    /** Generates a unique non-overwriting file inside [outDir] like `scan-cropped.splat`. */
    fun nextCroppedFile(source: File, outDir: File = source.parentFile ?: File("."), stemHint: String? = null): File {
        outDir.mkdirs()
        val ext = source.extension
        val rawStem = (stemHint?.takeIf { it.isNotBlank() } ?: source.nameWithoutExtension)
            .replace(Regex("[^A-Za-z0-9._-]+"), "-")
            .trim('-', '.')
            .ifEmpty { "cropped" }
        val baseStem = if (rawStem.endsWith("-cropped")) rawStem else "$rawStem-cropped"
        var n = 0
        while (true) {
            val suffix = if (n == 0) "" else "-${n + 1}"
            val name = if (ext.isEmpty()) "$baseStem$suffix" else "$baseStem$suffix.$ext"
            val cand = File(outDir, name)
            if (!cand.exists()) return cand
            n++
        }
    }

    private fun cropSplat(
        input: File,
        tmp: File,
        finalOut: File,
        box: CropBox,
        transform: PreviewTransform,
    ): CropResult {
        val data = input.readBytes()
        val stride = 32
        val count = data.size / stride
        require(count > 0) { "Empty .splat file" }
        val bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        var kept = 0
        BufferedOutputStream(FileOutputStream(tmp), 64 * 1024).use { out ->
            for (i in 0 until count) {
                val base = i * stride
                val x = bb.getFloat(base).toDouble()
                val y = bb.getFloat(base + 4).toDouble()
                val z = bb.getFloat(base + 8).toDouble()
                if (transform.keepRawPoint(box, x, y, z)) {
                    out.write(data, base, stride)
                    kept++
                }
            }
        }
        return CropResult(finalOut, count, kept)
    }

    private data class PlyProp(
        val name: String,
        val type: String,
        val offset: Int,
        val size: Int,
        val isList: Boolean = false,
        val listCountType: String = "",
        val listItemType: String = "",
    )

    private fun plyTypeSize(t: String): Int = when (t) {
        "char", "uchar", "int8", "uint8" -> 1
        "short", "ushort", "int16", "uint16" -> 2
        "int", "uint", "int32", "uint32", "float", "float32" -> 4
        "double", "float64" -> 8
        else -> 0
    }

    private fun cropPly(
        input: File,
        tmp: File,
        finalOut: File,
        box: CropBox,
        transform: PreviewTransform,
    ): CropResult {
        val data = input.readBytes()
        val endMarker = "end_header".toByteArray(Charsets.US_ASCII)
        var headerEnd = -1
        val limit = (data.size - endMarker.size).coerceAtMost(256 * 1024)
        outer@ for (i in 0..limit) {
            for (j in endMarker.indices) {
                if (data[i + j] != endMarker[j]) continue@outer
            }
            headerEnd = i
            break
        }
        require(headerEnd >= 0) { "Invalid PLY: missing end_header" }
        val rawHeader = String(data, 0, headerEnd, Charsets.US_ASCII)
        val rawLines = rawHeader.replace("\r\n", "\n").split("\n").filter { it.isNotEmpty() }
        val isBinaryLe = rawLines.any { it.trim().startsWith("format binary_little_endian") }
        val isAscii = rawLines.any { it.trim().startsWith("format ascii") }
        require(isBinaryLe || isAscii) { "Unsupported PLY format (only binary_little_endian and ascii are supported)" }

        var payloadStart = headerEnd + endMarker.size
        if (payloadStart < data.size && data[payloadStart] == '\r'.code.toByte()) payloadStart++
        if (payloadStart < data.size && data[payloadStart] == '\n'.code.toByte()) payloadStart++

        var vertexCount = 0
        var faceCount = 0
        var section = ""
        val vProps = ArrayList<PlyProp>()
        val fProps = ArrayList<PlyProp>()
        var vStride = 0
        var otherElements = false

        for (line in rawLines) {
            val t = line.trim()
            if (t.startsWith("element ")) {
                val p = t.split(Regex("\\s+"))
                section = p.getOrNull(1) ?: ""
                when (section) {
                    "vertex" -> vertexCount = p.getOrNull(2)?.toIntOrNull() ?: 0
                    "face" -> faceCount = p.getOrNull(2)?.toIntOrNull() ?: 0
                    else -> otherElements = true
                }
            } else if (t.startsWith("property ")) {
                val p = t.split(Regex("\\s+"))
                if (section == "vertex" && p.size >= 3 && p[1] != "list") {
                    val sz = plyTypeSize(p[1])
                    require(sz > 0) { "Unsupported vertex property type: ${p[1]}" }
                    vProps += PlyProp(p[2], p[1], vStride, sz)
                    vStride += sz
                } else if (section == "face") {
                    if (p.size >= 5 && p[1] == "list") {
                        fProps += PlyProp(p[4], "list", 0, 0, isList = true, listCountType = p[2], listItemType = p[3])
                    } else if (p.size >= 3) {
                        fProps += PlyProp(p[2], p[1], 0, plyTypeSize(p[1]))
                    }
                }
            }
        }
        require(vertexCount > 0 && vProps.isNotEmpty()) { "PLY has no vertices" }
        val px = vProps.firstOrNull { it.name == "x" } ?: error("PLY missing x property")
        val py = vProps.firstOrNull { it.name == "y" } ?: error("PLY missing y property")
        val pz = vProps.firstOrNull { it.name == "z" } ?: error("PLY missing z property")

        if (isBinaryLe) {
            return cropBinaryPly(
                data, payloadStart, rawLines, vertexCount, faceCount, otherElements,
                vStride, px, py, pz, fProps, tmp, finalOut, box, transform,
            )
        }
        return cropAsciiPly(
            data, payloadStart, rawLines, vertexCount, faceCount,
            vProps.indexOf(px), vProps.indexOf(py), vProps.indexOf(pz),
            tmp, finalOut, box, transform,
        )
    }

    private fun cropBinaryPly(
        data: ByteArray,
        payloadStart: Int,
        rawLines: List<String>,
        vertexCount: Int,
        faceCount: Int,
        otherElements: Boolean,
        vStride: Int,
        px: PlyProp,
        py: PlyProp,
        pz: PlyProp,
        fProps: List<PlyProp>,
        tmp: File,
        finalOut: File,
        box: CropBox,
        transform: PreviewTransform,
    ): CropResult {
        val bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        fun readCoord(base: Int, p: PlyProp): Double = when (p.type) {
            "float", "float32" -> bb.getFloat(base + p.offset).toDouble()
            "double", "float64" -> bb.getDouble(base + p.offset)
            else -> 0.0
        }

        val remap = IntArray(vertexCount) { -1 }
        var kept = 0
        for (i in 0 until vertexCount) {
            val base = payloadStart + i * vStride
            if (base + vStride > data.size) break
            val x = readCoord(base, px)
            val y = readCoord(base, py)
            val z = readCoord(base, pz)
            if (transform.keepRawPoint(box, x, y, z)) {
                remap[i] = kept++
            }
        }
        if (kept == 0) {
            return CropResult(finalOut, vertexCount, 0, faceCount, 0)
        }

        // Optional binary face remapping (when single vertex_indices list property is present).
        val facesStart = payloadStart + vertexCount * vStride
        val canRemapFaces = faceCount > 0 && !otherElements && fProps.size == 1 && fProps[0].isList
        val keptFaceBytes = java.io.ByteArrayOutputStream()
        var keptFaces = 0
        if (canRemapFaces) {
            val fp = fProps[0]
            val cntSz = plyTypeSize(fp.listCountType)
            val itemSz = plyTypeSize(fp.listItemType)
            var pos = facesStart
            val itemOut = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            for (f in 0 until faceCount) {
                if (pos + cntSz > data.size) break
                val nIdx = readUnsignedInt(data, bb, pos, fp.listCountType)
                pos += cntSz
                if (nIdx <= 0 || pos + nIdx * itemSz > data.size) break
                var allKept = true
                val newIds = IntArray(nIdx)
                for (k in 0 until nIdx) {
                    val oldId = readSignedInt(data, bb, pos + k * itemSz, fp.listItemType)
                    val mapped = if (oldId in 0 until vertexCount) remap[oldId] else -1
                    if (mapped < 0) {
                        allKept = false
                        break
                    }
                    newIds[k] = mapped
                }
                pos += nIdx * itemSz
                if (allKept) {
                    writeInt(keptFaceBytes, itemOut, nIdx, fp.listCountType)
                    for (id in newIds) writeInt(keptFaceBytes, itemOut, id, fp.listItemType)
                    keptFaces++
                }
            }
        }

        val headerOut = buildUpdatedPlyHeader(
            rawLines,
            keptVertices = kept,
            dropFaces = faceCount > 0 && !canRemapFaces,
            keptFaces = if (canRemapFaces) keptFaces else 0,
        )
        BufferedOutputStream(FileOutputStream(tmp), 64 * 1024).use { out ->
            out.write(headerOut.toByteArray(Charsets.US_ASCII))
            for (i in 0 until vertexCount) {
                if (remap[i] >= 0) {
                    out.write(data, payloadStart + i * vStride, vStride)
                }
            }
            if (canRemapFaces && keptFaces > 0) {
                out.write(keptFaceBytes.toByteArray())
            }
        }
        return CropResult(finalOut, vertexCount, kept, faceCount, keptFaces)
    }

    private fun cropAsciiPly(
        data: ByteArray,
        payloadStart: Int,
        rawLines: List<String>,
        vertexCount: Int,
        faceCount: Int,
        ix: Int,
        iy: Int,
        iz: Int,
        tmp: File,
        finalOut: File,
        box: CropBox,
        transform: PreviewTransform,
    ): CropResult {
        val body = String(data, payloadStart, data.size - payloadStart, Charsets.US_ASCII)
        val lines = body.replace("\r\n", "\n").split("\n")
        val remap = IntArray(vertexCount) { -1 }
        val keptVertexLines = ArrayList<String>()
        var li = 0
        var vRead = 0
        while (li < lines.size && vRead < vertexCount) {
            val l = lines[li++].trim()
            if (l.isEmpty()) continue
            val cols = l.split(Regex("\\s+"))
            val x = cols.getOrNull(ix)?.toDoubleOrNull()
            val y = cols.getOrNull(iy)?.toDoubleOrNull()
            val z = cols.getOrNull(iz)?.toDoubleOrNull()
            if (x != null && y != null && z != null && transform.keepRawPoint(box, x, y, z)) {
                remap[vRead] = keptVertexLines.size
                keptVertexLines.add(l)
            }
            vRead++
        }
        val kept = keptVertexLines.size
        if (kept == 0) return CropResult(finalOut, vertexCount, 0, faceCount, 0)

        val keptFaceLines = ArrayList<String>()
        var fRead = 0
        while (li < lines.size && fRead < faceCount) {
            val l = lines[li++].trim()
            if (l.isEmpty()) continue
            val cols = l.split(Regex("\\s+"))
            val nIdx = cols.firstOrNull()?.toIntOrNull() ?: 0
            if (nIdx > 0 && cols.size >= 1 + nIdx) {
                var ok = true
                val sb = StringBuilder().append(nIdx)
                for (k in 0 until nIdx) {
                    val oldId = cols[1 + k].toIntOrNull() ?: -1
                    val mapped = if (oldId in 0 until vertexCount) remap[oldId] else -1
                    if (mapped < 0) { ok = false; break }
                    sb.append(' ').append(mapped)
                }
                if (ok) {
                    for (k in 1 + nIdx until cols.size) sb.append(' ').append(cols[k])
                    keptFaceLines.add(sb.toString())
                }
            }
            fRead++
        }

        val headerOut = buildUpdatedPlyHeader(
            rawLines,
            keptVertices = kept,
            dropFaces = false,
            keptFaces = keptFaceLines.size,
        )
        BufferedOutputStream(FileOutputStream(tmp), 64 * 1024).use { out ->
            out.write(headerOut.toByteArray(Charsets.US_ASCII))
            for (l in keptVertexLines) {
                out.write(l.toByteArray(Charsets.US_ASCII))
                out.write('\n'.code)
            }
            for (l in keptFaceLines) {
                out.write(l.toByteArray(Charsets.US_ASCII))
                out.write('\n'.code)
            }
        }
        return CropResult(finalOut, vertexCount, kept, faceCount, keptFaceLines.size)
    }

    private fun buildUpdatedPlyHeader(
        rawLines: List<String>,
        keptVertices: Int,
        dropFaces: Boolean,
        keptFaces: Int,
    ): String {
        val sb = StringBuilder()
        var skippingElement = false
        for (line in rawLines) {
            val t = line.trim()
            if (t.startsWith("element ")) {
                val p = t.split(Regex("\\s+"))
                val name = p.getOrNull(1) ?: ""
                when (name) {
                    "vertex" -> {
                        skippingElement = false
                        sb.append("element vertex ").append(keptVertices).append('\n')
                    }
                    "face" -> {
                        if (dropFaces || keptFaces == 0) {
                            skippingElement = true
                        } else {
                            skippingElement = false
                            sb.append("element face ").append(keptFaces).append('\n')
                        }
                    }
                    else -> {
                        skippingElement = true
                    }
                }
            } else if (skippingElement && t.startsWith("property ")) {
                // drop properties of removed element
            } else {
                sb.append(t).append('\n')
            }
        }
        sb.append("end_header\n")
        return sb.toString()
    }

    private fun readUnsignedInt(data: ByteArray, bb: ByteBuffer, pos: Int, type: String): Int = when (type) {
        "uchar", "uint8" -> data[pos].toInt() and 0xFF
        "char", "int8" -> data[pos].toInt()
        "ushort", "uint16" -> bb.getShort(pos).toInt() and 0xFFFF
        "short", "int16" -> bb.getShort(pos).toInt()
        "int", "uint", "int32", "uint32" -> bb.getInt(pos)
        else -> 0
    }

    private fun readSignedInt(data: ByteArray, bb: ByteBuffer, pos: Int, type: String): Int = when (type) {
        "uchar", "uint8" -> data[pos].toInt() and 0xFF
        "char", "int8" -> data[pos].toInt()
        "ushort", "uint16" -> bb.getShort(pos).toInt() and 0xFFFF
        "short", "int16" -> bb.getShort(pos).toInt()
        "int", "uint", "int32", "uint32" -> bb.getInt(pos)
        else -> -1
    }

    private fun writeInt(out: java.io.ByteArrayOutputStream, tmp: ByteBuffer, v: Int, type: String) {
        tmp.clear()
        when (type) {
            "uchar", "uint8", "char", "int8" -> out.write(v and 0xFF)
            "ushort", "uint16", "short", "int16" -> {
                tmp.putShort(v.toShort())
                out.write(tmp.array(), 0, 2)
            }
            else -> {
                tmp.putInt(v)
                out.write(tmp.array(), 0, 4)
            }
        }
    }
}
