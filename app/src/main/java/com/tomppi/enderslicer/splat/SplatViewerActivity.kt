package com.tomppi.enderslicer.splat

import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.doOnLayout
import androidx.webkit.WebViewAssetLoader
import com.tomppi.enderslicer.ui.EnderSlicerDimens
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.util.Locale

/**
 * A trained Gaussian-splat or point-cloud scene, rendered by the vendored Aholo viewer,
 * with a built-in interactive 3D Bounding-Box Crop Editor for `.splat` and `.ply` files.
 */
class SplatViewerActivity : ComponentActivity() {

    private data class PreparedView(
        val viewFile: File,
        val transform: SplatPlyCropper.PreviewTransform,
        val isPointCloudPly: Boolean = false,
        val displayedPoints: Int = 0,
        val totalPoints: Int = 0,
    )

    @Volatile private var currentSourceFile: File? = null
    @Volatile private var currentViewFile: File? = null
    @Volatile private var currentTransform: SplatPlyCropper.PreviewTransform = SplatPlyCropper.PreviewTransform.IDENTITY
    private var activeWebView: WebView? = null
    private var headerTitle by mutableStateOf("")
    private var pointSubtitle by mutableStateOf<String?>(null)
    private var showRawToggle by mutableStateOf(false)
    private var rawNoLimit by mutableStateOf(false)
    private var rebuildingRaw by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )

        val rawPath = intent.getStringExtra(EXTRA_PATH)
        val fileName = intent.getStringExtra(EXTRA_FILE)
        val file = when {
            !rawPath.isNullOrBlank() -> File(rawPath).takeIf { SplatLibrary.isInsideAppStorage(this, it) }
            !fileName.isNullOrBlank() -> File(SplatLibrary.directory(this), fileName)
            else -> null
        }
        if (file == null || !file.isFile || !SplatLibrary.isSupported(file.name)) {
            Toast.makeText(this, "That splat is no longer here.", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        val initialTitle = intent.getStringExtra(EXTRA_TITLE) ?: SplatLibrary.titleOf(file)
        val startCrop = intent.getBooleanExtra(EXTRA_START_CROP, false)
        headerTitle = initialTitle
        currentSourceFile = file
        val prepared = prepareViewFile(file, noLimit = false)
        applyPreparedMeta(prepared)

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                SplatViewerScreen(
                    title = headerTitle,
                    subtitle = pointSubtitle,
                    showRawToggle = showRawToggle,
                    rawNoLimit = rawNoLimit,
                    rebuildingRaw = rebuildingRaw,
                    startCrop = startCrop,
                    onToggleRaw = { toggleRawNoLimit() },
                    onClose = { finish() },
                )
            }
        }
    }

    private fun applyPreparedMeta(prepared: PreparedView) {
        currentViewFile = prepared.viewFile
        currentTransform = prepared.transform
        showRawToggle = prepared.isPointCloudPly
        pointSubtitle = if (prepared.isPointCloudPly && prepared.totalPoints > 0) {
            if (prepared.displayedPoints >= prepared.totalPoints) {
                String.format(Locale.US, "%,d pts (Raw)", prepared.totalPoints)
            } else {
                String.format(Locale.US, "%,d / %,d pts (1M cap)", prepared.displayedPoints, prepared.totalPoints)
            }
        } else {
            null
        }
    }

    private fun toggleRawNoLimit() {
        if (rebuildingRaw) return
        val src = currentSourceFile ?: return
        val nextRaw = !rawNoLimit
        rawNoLimit = nextRaw
        rebuildingRaw = true
        Thread {
            val prepared = prepareViewFile(src, noLimit = nextRaw)
            runOnUiThread {
                rebuildingRaw = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                applyPreparedMeta(prepared)
                val msg = if (nextRaw) {
                    String.format(Locale.US, "Raw mode ON: loaded all %,d pts", prepared.displayedPoints)
                } else {
                    String.format(Locale.US, "1M cap ON: %,d / %,d pts", prepared.displayedPoints, prepared.totalPoints)
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                activeWebView?.loadUrl(viewerUrl(prepared.viewFile, headerTitle, startCrop = false))
            }
        }.start()
    }

    private fun prepareViewFile(file: File, noLimit: Boolean = rawNoLimit): PreparedView {
        if (file.extension.lowercase() == "ply" && !SplatLibrary.isGaussianSplat(file)) {
            val conv = convertPointCloudPlyToSplat(file, noLimit = noLimit)
            if (conv != null) return conv
        }
        return PreparedView(file, SplatPlyCropper.PreviewTransform.IDENTITY)
    }

    @Composable
    private fun SplatViewerScreen(
        title: String,
        subtitle: String?,
        showRawToggle: Boolean,
        rawNoLimit: Boolean,
        rebuildingRaw: Boolean,
        startCrop: Boolean,
        onToggleRaw: () -> Unit,
        onClose: () -> Unit,
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(ComposeColor.Black)
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = EnderSlicerDimens.Space8),
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(vertical = EnderSlicerDimens.Space8),
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        color = ComposeColor.White,
                        maxLines = 1,
                    )
                    if (subtitle != null) {
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (rawNoLimit) ComposeColor(0xFF5EEAD4) else ComposeColor(0xFF94A3B8),
                            maxLines = 1,
                        )
                    }
                }
                if (showRawToggle) {
                    TextButton(
                        onClick = onToggleRaw,
                        enabled = !rebuildingRaw,
                    ) {
                        Text(
                            text = when {
                                rebuildingRaw -> "Loading…"
                                rawNoLimit -> "Raw: ON"
                                else -> "Raw: OFF"
                            },
                            color = if (rawNoLimit) ComposeColor(0xFF2DD4BF) else ComposeColor(0xFFCFE3F7),
                        )
                    }
                }
                TextButton(onClick = onClose) { Text("Close") }
            }
            AndroidView(
                factory = { context -> splatWebView(context, title, startCrop) },
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            )
        }
    }

    private fun viewerUrl(viewFile: File, displayTitle: String, startCrop: Boolean): String {
        val cropParam = if (startCrop) "&crop=1" else ""
        return "https://" + WebViewAssetLoader.DEFAULT_DOMAIN + "/assets/splatviewer/index.html" +
            "?splat=/splats/" + android.net.Uri.encode(viewFile.name) +
            "&name=" + android.net.Uri.encode(displayTitle) +
            cropParam +
            "&v=" + System.currentTimeMillis()
    }

    private fun splatWebView(context: android.content.Context, displayTitle: String, startCrop: Boolean): WebView {
        val assets = WebViewAssetLoader.AssetsPathHandler(this)
        val loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.PathHandler { path ->
                val response = assets.handle(path) ?: return@PathHandler null
                val mime = textAssetMime(path) ?: return@PathHandler response
                WebResourceResponse(mime, response.encoding ?: "utf-8", response.data)
            })
            .addPathHandler("/splats/", WebViewAssetLoader.PathHandler { path ->
                val vf = currentViewFile
                val target = if (vf != null && path == vf.name) vf else File(SplatLibrary.directory(this), path)
                splatResponse(target, vf?.parentFile ?: SplatLibrary.directory(this))
            })
            .build()
        return WebView(context).apply {
            activeWebView = this
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.mediaPlaybackRequiresUserGesture = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            settings.setSupportMultipleWindows(false)
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
            addJavascriptInterface(object {
                @android.webkit.JavascriptInterface
                fun log(message: String) { Log.i(TAG, "page: " + message) }

                @android.webkit.JavascriptInterface
                fun applyCrop(payloadJson: String) {
                    handleApplyCrop(payloadJson)
                }
            }, "SplatHost")
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                    Log.i(TAG, message.message() + " (" + message.sourceId() + ":" + message.lineNumber() + ")")
                    return true
                }
            }
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest,
                ): WebResourceResponse? = loader.shouldInterceptRequest(request.url)

                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest,
                ): Boolean = request.url.host != WebViewAssetLoader.DEFAULT_DOMAIN
            }
            doOnLayout { view ->
                Log.i(TAG, "webview laid out " + view.width + "x" + view.height)
                val vf = currentViewFile ?: return@doOnLayout
                loadUrl(viewerUrl(vf, displayTitle, startCrop))
            }
        }
    }

    private fun handleApplyCrop(payloadJson: String) {
        val src = currentSourceFile ?: return
        val xform = currentTransform
        Thread {
            val outcome = runCatching {
                val j = JSONObject(payloadJson)
                val box = SplatPlyCropper.CropBox(
                    cx = j.getDouble("cx"),
                    cy = j.getDouble("cy"),
                    cz = j.getDouble("cz"),
                    hx = j.getDouble("hx"),
                    hy = j.getDouble("hy"),
                    hz = j.getDouble("hz"),
                    rxDeg = j.optDouble("rxDeg", 0.0),
                    ryDeg = j.optDouble("ryDeg", 0.0),
                    rzDeg = j.optDouble("rzDeg", 0.0),
                    invert = j.optBoolean("invert", false),
                )
                // Always save as a new copy in SplatLibrary's primary folder so the original file
                // is never modified and the cropped copy appears immediately in Scans & Splats.
                val target = SplatPlyCropper.nextCroppedFile(
                    source = src,
                    outDir = SplatLibrary.directory(this),
                    stemHint = headerTitle.substringBeforeLast('.'),
                )
                val res = SplatPlyCropper.crop(src, target, box, xform)
                val nextPrepared = prepareViewFile(target)
                Triple(res, target, nextPrepared)
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                outcome.onSuccess { (res, target, nextPrepared) ->
                    currentSourceFile = target
                    applyPreparedMeta(nextPrepared)
                    val newTitle = SplatLibrary.titleOf(target)
                    headerTitle = newTitle
                    setResult(RESULT_OK)
                    val faceNote = if (res.originalFaces > 0) " · ${res.keptFaces} faces" else ""
                    val msg = String.format(
                        Locale.US,
                        "Saved %s: %,d / %,d pts kept%s",
                        target.name, res.keptCount, res.originalCount, faceNote,
                    )
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    activeWebView?.loadUrl(viewerUrl(nextPrepared.viewFile, newTitle, startCrop = false))
                }.onFailure { err ->
                    Log.w(TAG, "crop failed", err)
                    val msg = err.message ?: err.javaClass.simpleName
                    Toast.makeText(this, "Crop failed: $msg", Toast.LENGTH_LONG).show()
                    val quoted = JSONObject.quote(msg)
                    activeWebView?.evaluateJavascript("window.__onCropDone && window.__onCropDone(false, $quoted);", null)
                }
            }
        }.start()
    }

    /** The response for one scene file, or null when the name points outside the allowed folder. */
    private fun splatResponse(file: File, baseDir: File = SplatLibrary.directory(this)): WebResourceResponse? {
        val directory = baseDir.canonicalFile
        val canonical = runCatching { file.canonicalFile }.getOrNull() ?: return null
        if (!canonical.path.startsWith(directory.path + File.separator)) return null
        val cacheDirRoot = File(cacheDir, "aholo-ply").canonicalFile
        val inCache = canonical.path.startsWith(cacheDirRoot.path + File.separator)
        if (!inCache && !SplatLibrary.isInsideAppStorage(this, canonical)) return null
        if (!canonical.isFile || !SplatLibrary.isSupported(canonical.name)) return null
        val response = WebResourceResponse(
            "application/octet-stream",
            null,
            FileInputStream(canonical),
        )
        response.responseHeaders = mapOf(
            "Content-Length" to canonical.length().toString(),
            "Cache-Control" to "no-store",
        )
        return response
    }

    /**
     * Converts a plain XYZ(+RGB) point-cloud PLY into a cached 32-byte `.splat` so Aholo renders
     * laser/mesh PLYs with the exact same 360-degree viewer as trained 3DGS scenes, and returns
     * the exact [SplatPlyCropper.PreviewTransform] so 3D box crops map losslessly back to raw PLY coords.
     */
    private fun convertPointCloudPlyToSplat(ply: File, noLimit: Boolean = false): PreparedView? = runCatching {
        val outDir = File(cacheDir, "aholo-ply").apply { mkdirs() }
        val modeTag = if (noLimit) "raw" else "1m"
        val key = "v2_${modeTag}_${ply.absolutePath.hashCode().toUInt()}_${ply.length()}_${ply.lastModified()}"
        val out = File(outDir, "$key.splat")
        val xformFile = File(outDir, "$key.xform")
        if (out.isFile && out.length() >= 32L && xformFile.isFile) {
            val parts = xformFile.readText().trim().split(",")
            if (parts.size >= 5) {
                val ox = parts[0].toDoubleOrNull()
                val oy = parts[1].toDoubleOrNull()
                val oz = parts[2].toDoubleOrNull()
                val dispN = parts[3].toIntOrNull()
                val totN = parts[4].toIntOrNull()
                if (ox != null && oy != null && oz != null && dispN != null && totN != null) {
                    return@runCatching PreparedView(
                        out,
                        SplatPlyCropper.PreviewTransform(ox, oy, oz, swapFlipYz = true),
                        isPointCloudPly = true,
                        displayedPoints = dispN,
                        totalPoints = totN,
                    )
                }
            }
        }

        val data = ply.readBytes()
        val endMarker = "end_header".toByteArray(Charsets.US_ASCII)
        var headerEnd = -1
        outer@ for (i in 0..(data.size - endMarker.size).coerceAtMost(65536)) {
            for (j in endMarker.indices) if (data[i + j] != endMarker[j]) continue@outer
            headerEnd = i
            break
        }
        if (headerEnd < 0) return@runCatching null
        val header = String(data, 0, headerEnd, Charsets.US_ASCII)
        val lines = header.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val isBinaryLe = lines.any { it.startsWith("format binary_little_endian") }
        val isAscii = lines.any { it.startsWith("format ascii") }
        if (!isBinaryLe && !isAscii) return@runCatching null

        var vertexCount = 0
        var inVertex = false
        data class Prop(val name: String, val type: String, val offset: Int, val size: Int)
        val props = ArrayList<Prop>()
        var stride = 0
        fun typeSize(t: String): Int = when (t) {
            "char", "uchar", "int8", "uint8" -> 1
            "short", "ushort", "int16", "uint16" -> 2
            "int", "uint", "int32", "uint32", "float", "float32" -> 4
            "double", "float64" -> 8
            else -> 0
        }
        for (line in lines) {
            if (line.startsWith("element ")) {
                val parts = line.split(Regex("\\s+"))
                inVertex = parts.size >= 3 && parts[1] == "vertex"
                if (inVertex) vertexCount = parts[2].toIntOrNull() ?: 0
            } else if (inVertex && line.startsWith("property ") && !line.startsWith("property list")) {
                val parts = line.split(Regex("\\s+"))
                if (parts.size >= 3) {
                    val sz = typeSize(parts[1])
                    if (sz <= 0) return@runCatching null
                    props += Prop(parts[2], parts[1], stride, sz)
                    stride += sz
                }
            }
        }
        if (vertexCount <= 0 || props.isEmpty()) return@runCatching null

        val px = props.firstOrNull { it.name == "x" } ?: return@runCatching null
        val py = props.firstOrNull { it.name == "y" } ?: return@runCatching null
        val pz = props.firstOrNull { it.name == "z" } ?: return@runCatching null
        val pr = props.firstOrNull { it.name == "red" || it.name == "r" }
        val pg = props.firstOrNull { it.name == "green" || it.name == "g" }
        val pb = props.firstOrNull { it.name == "blue" || it.name == "b" }

        var payloadStart = headerEnd + endMarker.size
        while (payloadStart < data.size && (data[payloadStart] == '\r'.code.toByte() || data[payloadStart] == '\n'.code.toByte())) {
            payloadStart++
        }

        val maxPts = if (noLimit) Int.MAX_VALUE else DEFAULT_PLY_MAX_POINTS
        val step = if (noLimit) 1 else (vertexCount / maxPts).coerceAtLeast(1)
        val estCount = (vertexCount + step - 1) / step
        val xs = FloatArray(estCount)
        val ys = FloatArray(estCount)
        val zs = FloatArray(estCount)
        val rs = ByteArray(estCount)
        val gs = ByteArray(estCount)
        val bs = ByteArray(estCount)
        var n = 0

        if (isBinaryLe) {
            val bb = java.nio.ByteBuffer.wrap(data).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            fun readFloat(base: Int, p: Prop): Float = when (p.type) {
                "float", "float32" -> bb.getFloat(base + p.offset)
                "double", "float64" -> bb.getDouble(base + p.offset).toFloat()
                else -> 0f
            }
            fun readByte(base: Int, p: Prop?): Byte {
                if (p == null) return 0xD8.toByte()
                return when (p.type) {
                    "uchar", "uint8", "char", "int8" -> data[base + p.offset]
                    "float", "float32" -> (bb.getFloat(base + p.offset).coerceIn(0f, 1f) * 255f).toInt().toByte()
                    else -> 0xD8.toByte()
                }
            }
            var i = 0
            while (i < vertexCount && n < estCount) {
                val base = payloadStart + i * stride
                if (base + stride > data.size) break
                val x = readFloat(base, px)
                val y = readFloat(base, py)
                val z = readFloat(base, pz)
                if (x.isFinite() && y.isFinite() && z.isFinite()) {
                    xs[n] = x; ys[n] = y; zs[n] = z
                    rs[n] = readByte(base, pr)
                    gs[n] = readByte(base, pg)
                    bs[n] = readByte(base, pb)
                    n++
                }
                i += step
            }
        } else {
            val ix = props.indexOf(px); val iy = props.indexOf(py); val iz = props.indexOf(pz)
            val ir = pr?.let { props.indexOf(it) } ?: -1
            val ig = pg?.let { props.indexOf(it) } ?: -1
            val ib = pb?.let { props.indexOf(it) } ?: -1
            val body = String(data, payloadStart, data.size - payloadStart, Charsets.US_ASCII)
            var idx = 0
            for (line in body.lineSequence()) {
                if (idx >= vertexCount || n >= estCount) break
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue
                if (idx % step == 0) {
                    val cols = trimmed.split(Regex("\\s+"))
                    val x = cols.getOrNull(ix)?.toFloatOrNull()
                    val y = cols.getOrNull(iy)?.toFloatOrNull()
                    val z = cols.getOrNull(iz)?.toFloatOrNull()
                    if (x != null && y != null && z != null && x.isFinite() && y.isFinite() && z.isFinite()) {
                        xs[n] = x; ys[n] = y; zs[n] = z
                        rs[n] = (cols.getOrNull(ir)?.toIntOrNull() ?: 216).coerceIn(0, 255).toByte()
                        gs[n] = (cols.getOrNull(ig)?.toIntOrNull() ?: 216).coerceIn(0, 255).toByte()
                        bs[n] = (cols.getOrNull(ib)?.toIntOrNull() ?: 216).coerceIn(0, 255).toByte()
                        n++
                    }
                }
                idx++
            }
        }
        if (n == 0) return@runCatching null

        var minX = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE
        var minY = Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
        var minZ = Float.MAX_VALUE; var maxZ = -Float.MAX_VALUE
        for (i in 0 until n) {
            if (xs[i] < minX) minX = xs[i]; if (xs[i] > maxX) maxX = xs[i]
            if (ys[i] < minY) minY = ys[i]; if (ys[i] > maxY) maxY = ys[i]
            if (zs[i] < minZ) minZ = zs[i]; if (zs[i] > maxZ) maxZ = zs[i]
        }
        val cx = (minX + maxX) * 0.5f
        val cy = (minY + maxY) * 0.5f
        val cz = (minZ + maxZ) * 0.5f

        // Compute outlier-resistant 5th-95th percentile span so stray laser/background points
        // never inflate the Gaussian radius into giant blurry blobs.
        val sampleStep = (n / 20_000).coerceAtLeast(1)
        val sampleCap = (n + sampleStep - 1) / sampleStep
        val sx = FloatArray(sampleCap); val sy = FloatArray(sampleCap); val sz = FloatArray(sampleCap)
        var sn = 0
        var si = 0
        while (si < n && sn < sampleCap) {
            sx[sn] = xs[si]; sy[sn] = ys[si]; sz[sn] = zs[si]
            sn++
            si += sampleStep
        }
        java.util.Arrays.sort(sx, 0, sn)
        java.util.Arrays.sort(sy, 0, sn)
        java.util.Arrays.sort(sz, 0, sn)
        val lo = (sn * 0.05).toInt().coerceIn(0, sn - 1)
        val hi = (sn * 0.95).toInt().coerceIn(lo, sn - 1)
        val p95Span = maxOf(sx[hi] - sx[lo], sy[hi] - sy[lo], sz[hi] - sz[lo])
            .takeIf { it > 1e-4f }
            ?: maxOf(maxX - minX, maxY - minY, maxZ - minZ).coerceAtLeast(1e-3f)
        // Aholo renders 3D Gaussians out to ~3 sigma, so ~0.28 * spacing yields crisp laser/MVS points.
        val ptScale = (p95Span / kotlin.math.sqrt(n.toFloat()).coerceAtLeast(25f) * 0.28f)
            .coerceIn(p95Span * 0.00035f, p95Span * 0.005f)

        val buf = java.nio.ByteBuffer.allocate(n * 32).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until n) {
            buf.putFloat(xs[i] - cx)
            buf.putFloat(-(zs[i] - cz))
            buf.putFloat(-(ys[i] - cy))
            buf.putFloat(ptScale); buf.putFloat(ptScale); buf.putFloat(ptScale)
            buf.put(rs[i]); buf.put(gs[i]); buf.put(bs[i]); buf.put(0xFF.toByte())
            buf.put(128.toByte()); buf.put(128.toByte()); buf.put(128.toByte()); buf.put(0xFF.toByte())
        }
        val tmp = File(outDir, "$key.part")
        tmp.writeBytes(buf.array())
        tmp.renameTo(out)
        xformFile.writeText(
            String.format(Locale.US, "%.8f,%.8f,%.8f,%d,%d", cx.toDouble(), cy.toDouble(), cz.toDouble(), n, vertexCount),
        )
        PreparedView(
            out,
            SplatPlyCropper.PreviewTransform(cx.toDouble(), cy.toDouble(), cz.toDouble(), swapFlipYz = true),
            isPointCloudPly = true,
            displayedPoints = n,
            totalPoints = vertexCount,
        )
    }.onFailure { Log.w(TAG, "PLY -> .splat conversion failed for ${ply.name}", it) }.getOrNull()

    private fun textAssetMime(path: String): String? = when (path.substringAfterLast('.', "").lowercase()) {
        "js", "mjs" -> "text/javascript"
        "html" -> "text/html"
        "css" -> "text/css"
        "json" -> "application/json"
        else -> null
    }

    companion object {
        private const val TAG = "SplatViewer"
        const val DEFAULT_PLY_MAX_POINTS = 1_000_000
        const val EXTRA_FILE = "splat_file"
        const val EXTRA_PATH = "splat_path"
        const val EXTRA_TITLE = "splat_title"
        const val EXTRA_START_CROP = "splat_start_crop"
    }
}
