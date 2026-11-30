package com.rawmechatronics.easyscanner

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale

/**
 * Generates an exact-scale vector ISO A4 PDF (`210 x 297 mm`) filled with
 * 12.0 mm matte tracking stickers from OpenCV's `DICT_4X4_50` dictionary
 * (10 columns x 13 rows = 130 stickers covering IDs 0..49, plus a 100 mm
 * print-scale verification ruler).
 *
 * Pure vector PDF 1.4 (no Android Canvas / external PDF dependency), so it
 * prints razor-sharp at any printer DPI and is directly unit-testable on JVM.
 */
object TagSheetPdf {
    const val DEFAULT_TAG_SIZE_MM = 12.0
    const val A4_WIDTH_MM = 210.0
    const val A4_HEIGHT_MM = 297.0
    private const val MM_TO_PT = 72.0 / 25.4

    /**
     * Exact OpenCV `DICT_4X4_50` rotation-0 16-bit codes (MSB-first, row-major 4x4,
     * 1 = white cell, 0 = black cell), extracted directly from `libopencv_vio4.so`.
     */
    @JvmField
    val DICT_4X4_50_CODES: IntArray = intArrayOf(
        0xB532, 0x0F9A, 0x332D, 0x9946, 0x549E, 0x79CD, 0x9E2E, 0xC4F2, 0xFEDA, 0xCF56,
        0xF991, 0x11A7, 0x0EB7, 0x2A0F, 0x24B1, 0x263E, 0x4665, 0x6600, 0x6C5E, 0x76AF,
        0x868B, 0xB02B, 0xCCD5, 0xDD82, 0xFE47, 0x9471, 0xACE4, 0xA554, 0x2123, 0x346F,
        0x4415, 0x57B2, 0x9ECF, 0xF0CB, 0x08AE, 0x0929, 0x1875, 0x04FF, 0x0DF6, 0x1C5A,
        0x1718, 0x2A28, 0x328C, 0x38B2, 0x24E8, 0x2EEB, 0x2D3F, 0x4B64, 0x502E, 0x5013,
    )

    data class SheetSpec(
        val tagSizeMm: Double = DEFAULT_TAG_SIZE_MM,
        val cols: Int,
        val rows: Int,
        val totalStickers: Int,
        val cellWidthMm: Double,
        val cellHeightMm: Double,
    )

    /** Returns true if bit `(row, col)` inside the 4x4 inner grid is WHITE (`1`), false if BLACK (`0`). */
    fun isBitWhite(id: Int, row: Int, col: Int): Boolean {
        require(id in DICT_4X4_50_CODES.indices) { "DICT_4X4_50 id out of range: $id" }
        require(row in 0..3 && col in 0..3) { "row/col out of range: ($row,$col)" }
        val bitIndex = row * 4 + col
        return ((DICT_4X4_50_CODES[id] ushr (15 - bitIndex)) and 1) == 1
    }

    /** Computes the grid layout that fills an A4 sheet cleanly for [tagSizeMm]. */
    fun computeLayout(tagSizeMm: Double = DEFAULT_TAG_SIZE_MM): SheetSpec {
        val tag = tagSizeMm.coerceIn(6.0, 40.0)
        // Quiet white border >= 1.5 cell widths around the outer black edge so ArucoDetector
        // never gets clipped by cut lines or neighboring stickers.
        val quietSideMm = (tag * 0.25).coerceAtLeast(2.5)
        val labelStripMm = 3.2
        val cellW = tag + quietSideMm * 2.0
        val cellH = tag + quietSideMm * 2.0 + labelStripMm
        val marginX = 10.0
        val headerH = 18.0
        val footerH = 18.0
        val usableW = A4_WIDTH_MM - 2.0 * marginX
        val usableH = A4_HEIGHT_MM - headerH - footerH
        val cols = (usableW / cellW).toInt().coerceAtLeast(1)
        val rows = (usableH / cellH).toInt().coerceAtLeast(1)
        return SheetSpec(
            tagSizeMm = tag,
            cols = cols,
            rows = rows,
            totalStickers = cols * rows,
            cellWidthMm = cellW,
            cellHeightMm = cellH,
        )
    }

    /** Builds the complete vector A4 PDF bytes. */
    fun generateA4PdfBytes(tagSizeMm: Double = DEFAULT_TAG_SIZE_MM): ByteArray {
        val spec = computeLayout(tagSizeMm)
        val pageW = A4_WIDTH_MM * MM_TO_PT
        val pageH = A4_HEIGHT_MM * MM_TO_PT

        val cs = StringBuilder(65536)
        fun pt(mm: Double): String = String.format(Locale.US, "%.3f", mm * MM_TO_PT)
        // PDF origin is bottom-left; helper converts top-down mm (yTopMm) to PDF y (pt).
        fun yPt(yTopMm: Double): String = String.format(Locale.US, "%.3f", (A4_HEIGHT_MM - yTopMm) * MM_TO_PT)
        fun rectTop(xMm: Double, yTopMm: Double, wMm: Double, hMm: Double) {
            val yBottomMm = A4_HEIGHT_MM - (yTopMm + hMm)
            cs.append(String.format(
                Locale.US,
                "%.3f %.3f %.3f %.3f re f\n",
                xMm * MM_TO_PT,
                yBottomMm * MM_TO_PT,
                wMm * MM_TO_PT,
                hMm * MM_TO_PT,
            ))
        }
        fun lineTop(x1Mm: Double, y1TopMm: Double, x2Mm: Double, y2TopMm: Double) {
            cs.append(String.format(
                Locale.US,
                "%.3f %.3f m %.3f %.3f l S\n",
                x1Mm * MM_TO_PT,
                (A4_HEIGHT_MM - y1TopMm) * MM_TO_PT,
                x2Mm * MM_TO_PT,
                (A4_HEIGHT_MM - y2TopMm) * MM_TO_PT,
            ))
        }
        fun textTop(xMm: Double, yTopMm: Double, sizePt: Double, font: String, text: String) {
            val esc = text.replace("\\", "\\\\").replace("(", "\\(").replace(")", "\\)")
            cs.append(String.format(
                Locale.US,
                "BT /%s %.2f Tf %.3f %.3f Td (%s) Tj ET\n",
                font,
                sizePt,
                xMm * MM_TO_PT,
                (A4_HEIGHT_MM - yTopMm) * MM_TO_PT,
                esc,
            ))
        }

        // White background
        cs.append("1 1 1 rg\n")
        cs.append(String.format(Locale.US, "0 0 %.3f %.3f re f\n", pageW, pageH))

        // Header
        cs.append("0.1 0.1 0.1 rg\n")
        val tagStr = if (spec.tagSizeMm == spec.tagSizeMm.toInt().toDouble()) {
            "${spec.tagSizeMm.toInt()} mm"
        } else {
            String.format(Locale.US, "%.1f mm", spec.tagSizeMm)
        }
        textTop(
            10.0, 9.5, 11.0, "F2",
            "EasyScanner $tagStr Tracking Tags  (ArUco DICT_4X4_50  |  ${spec.totalStickers} stickers, IDs 0-49)",
        )
        cs.append("0.32 0.32 0.32 rg\n")
        textTop(
            10.0, 14.0, 7.6, "F1",
            "PRINT AT 100% / ACTUAL SIZE (disable Fit-to-Page) on MATTE label/paper. Use 4+ unique IDs unevenly ~100-150 mm apart around or on the object.",
        )

        // Centered sticker grid
        val gridW = spec.cols * spec.cellWidthMm
        val gridH = spec.rows * spec.cellHeightMm
        val originX = (A4_WIDTH_MM - gridW) * 0.5
        val originY = 18.0 + ((A4_HEIGHT_MM - 18.0 - 18.0) - gridH) * 0.5

        val tag = spec.tagSizeMm
        val cell = tag / 6.0 // 6x6 grid (1-cell black border + 4x4 data bits)
        val quietSideX = (spec.cellWidthMm - tag) * 0.5
        val quietTop = ((spec.cellHeightMm - 3.2) - tag) * 0.5

        // Light-gray corner cut ticks (outside quiet zone so they never interfere with detection)
        cs.append("0.78 0.78 0.78 RG 0.35 w\n")
        val tick = 1.6
        for (r in 0..spec.rows) {
            val y = originY + r * spec.cellHeightMm
            for (c in 0..spec.cols) {
                val x = originX + c * spec.cellWidthMm
                val x1 = if (c == 0) x else x - tick
                val x2 = if (c == spec.cols) x else x + tick
                val y1 = if (r == 0) y else y - tick
                val y2 = if (r == spec.rows) y else y + tick
                lineTop(x1, y, x2, y)
                lineTop(x, y1, x, y2)
            }
        }

        // Draw all ArUco stickers
        var idx = 0
        for (r in 0 until spec.rows) {
            val cellY = originY + r * spec.cellHeightMm
            for (c in 0 until spec.cols) {
                val cellX = originX + c * spec.cellWidthMm
                val id = idx % DICT_4X4_50_CODES.size
                idx++

                val tagX = cellX + quietSideX
                val tagY = cellY + quietTop

                // Outer 12x12 mm solid black square (exact vector dimensions, no bleed)
                cs.append("0 0 0 rg\n")
                rectTop(tagX, tagY, tag, tag)

                // Inner 4x4 white cells (1-cell inset from black border)
                cs.append("1 1 1 rg\n")
                for (br in 0 until 4) {
                    for (bc in 0 until 4) {
                        if (isBitWhite(id, br, bc)) {
                            // Slight 0.015 mm overlap between adjacent white cells avoids hairline seams in PDF viewers
                            val overlap = 0.015
                            val wx = tagX + (bc + 1) * cell - overlap * 0.5
                            val wy = tagY + (br + 1) * cell - overlap * 0.5
                            rectTop(wx, wy, cell + overlap, cell + overlap)
                        }
                    }
                }

                // Subtle ID label well below the quiet zone so the user picks distinct IDs easily
                cs.append("0.45 0.45 0.45 rg\n")
                val idLabel = String.format(Locale.US, "#%02d", id)
                textTop(cellX + spec.cellWidthMm * 0.5 - 2.3, cellY + spec.cellHeightMm - 0.9, 5.2, "F1", idLabel)
            }
        }

        // Footer: exact 100.0 mm calibration ruler to verify 100% print scale
        val rulerY = A4_HEIGHT_MM - 10.5
        val rulerX = 10.0
        cs.append("0.1 0.1 0.1 RG 0.6 w\n")
        lineTop(rulerX, rulerY, rulerX + 100.0, rulerY)
        cs.append("0.1 0.1 0.1 rg\n")
        for (mm in 0..100 step 5) {
            val major = (mm % 10 == 0)
            val tickH = if (major) 3.2 else 1.8
            lineTop(rulerX + mm, rulerY - tickH, rulerX + mm, rulerY)
            if (major && (mm == 0 || mm == 50 || mm == 100)) {
                textTop(rulerX + mm - (if (mm == 100) 4.0 else if (mm == 50) 2.5 else 0.5), rulerY + 3.2, 6.5, "F1", "${mm}mm")
            }
        }
        cs.append("0.25 0.25 0.25 rg\n")
        textTop(
            rulerX + 106.0, rulerY - 0.8, 7.2, "F2",
            "SCALE CHECK: verify 0-100 mm with a ruler",
        )
        textTop(
            rulerX + 106.0, rulerY + 3.0, 6.8, "F1",
            "Black tag square = $tagStr x $tagStr (keep white quiet border when cutting)",
        )

        val streamBytes = cs.toString().toByteArray(Charsets.US_ASCII)
        return wrapSinglePagePdf(pageW, pageH, streamBytes)
    }

    /** Writes the A4 sticker sheet PDF to [outFile] and returns its layout summary. */
    fun writeA4Pdf(outFile: File, tagSizeMm: Double = DEFAULT_TAG_SIZE_MM): SheetSpec {
        outFile.parentFile?.mkdirs()
        outFile.writeBytes(generateA4PdfBytes(tagSizeMm))
        return computeLayout(tagSizeMm)
    }

    private fun wrapSinglePagePdf(pageW: Double, pageH: Double, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(content.size + 2048)
        val offsets = IntArray(7) // 1..6

        fun writeAscii(s: String) = out.write(s.toByteArray(Charsets.US_ASCII))
        fun beginObj(num: Int) {
            offsets[num] = out.size()
            writeAscii("$num 0 obj\n")
        }

        writeAscii("%PDF-1.4\n")
        out.write(byteArrayOf('%'.code.toByte(), 0xE2.toByte(), 0xE3.toByte(), 0xCF.toByte(), 0xD3.toByte(), '\n'.code.toByte()))
        beginObj(1)
        writeAscii("<< /Type /Catalog /Pages 2 0 R >>\nendobj\n")

        beginObj(2)
        writeAscii("<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n")

        beginObj(3)
        writeAscii(String.format(
            Locale.US,
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 %.3f %.3f] /Resources << /Font << /F1 4 0 R /F2 5 0 R >> >> /Contents 6 0 R >>\nendobj\n",
            pageW, pageH,
        ))

        beginObj(4)
        writeAscii("<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>\nendobj\n")

        beginObj(5)
        writeAscii("<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica-Bold >>\nendobj\n")

        beginObj(6)
        writeAscii("<< /Length ${content.size} >>\nstream\n")
        out.write(content)
        writeAscii("\nendstream\nendobj\n")

        val xrefStart = out.size()
        writeAscii("xref\n0 7\n")
        writeAscii("0000000000 65535 f \n")
        for (i in 1..6) {
            writeAscii(String.format(Locale.US, "%010d 00000 n \n", offsets[i]))
        }
        writeAscii("trailer\n<< /Size 7 /Root 1 0 R >>\nstartxref\n$xrefStart\n%%EOF\n")
        return out.toByteArray()
    }
}
