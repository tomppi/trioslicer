package com.tomppi.splatproto

import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.Locale

/**
 * Focused post-processing screen for EasyScanner captures:
 * U2Net NPU masking -> Parallax SfM + BA + Dense MVS -> unified All-in-One Fusion
 * (Combined masked Laser + Dense MVS Cross3DGS training + Triple-Authority TSDF STL meshing).
 *
 * Launched for a specific raw capture (`EXTRA_EASYSCAN_SESSION`) or an already-imported scan
 * (`EXTRA_SCAN_DIR` + `EXTRA_ACTION` = `redo` | `fuse_train` | `fuse` | `train` | `export_pc`).
 */
class PipelineActivity : ComponentActivity() {

    private data class State(
        val phase: String = "working", // maskPrompt | masking | reconstructing | ready | training | done | error
        val scanKind: ScanKind = ScanKind.FUSED,
        val status: String = "Preparing scan…",
        val progress: Float = 0f,
        val detail: String = "",
        val ply: String? = null,
        val hasMasks: Boolean = false,
        val fusedStl: String? = null,
        val fusedCloudSplat: String? = null,
        val laserOnlyPly: String? = null,
    )

    private val state = MutableStateFlow(State())
    private val debugLock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    @Volatile private var hasRoot: Boolean? = null
    private var settings = PipelineSettings()
    private val showSettings = mutableStateOf(false)
    private val maskPoints = mutableStateOf<List<Pair<Float, Float>>>(emptyList())
    private val maskNegatives = mutableStateOf<List<Pair<Float, Float>>>(emptyList())
    private val seedMask = mutableStateOf<File?>(null)
    private val maskPreview = mutableStateOf<Bitmap?>(null)
    private var maskFirstFrame by mutableStateOf<ImageBitmap?>(null)
    private var lastScan: Scan? = null
    private var scanDir: File? = null

    private fun scanHasMasks(dir: File?): Boolean =
        dir != null && File(dir, "masks").listFiles { f -> f.isFile && f.name.endsWith(".png", true) }?.isNotEmpty() == true

    private fun hasTrioSlicerPlate(): Boolean =
        packageManager.resolveActivity(Intent().setClassName(packageName, "com.tomppi.enderslicer.MainActivity"), 0) != null

    private fun dbg(message: String) {
        try {
            synchronized(debugLock) {
                File(filesDir, "debug.log").appendText(
                    "[${System.currentTimeMillis()}] $message\n",
                )
            }
        } catch (_: Throwable) {
        }
    }

    private fun checkRoot(onResult: (Boolean) -> Unit) {
        hasRoot?.let { onResult(it); return }
        scope.launch(Dispatchers.IO) {
            val ok = runCatching {
                val p = ProcessBuilder("su", "-c", "id").redirectErrorStream(true).start()
                val out = p.inputStream.bufferedReader().readText()
                p.waitFor() == 0 && out.contains("uid=0")
            }.getOrDefault(false)
            if (ok) hasRoot = true
            withContext(Dispatchers.Main) { onResult(ok) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        settings = PipelineSettings.load(this)
        val incomingMarkerMm = intent?.getIntExtra(EXTRA_MARKER_SIZE_MM, 0) ?: 0
        if (incomingMarkerMm > 0) {
            Settings.setMarkerSizeMm(this, incomingMarkerMm)
            settings = settings.copy(sfmMarkerMm = incomingMarkerMm.toFloat())
            settings.save(this)
        }
        BuildConfigCompat.versionName = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull() ?: "?"
        verifyNativeLibraries()

        val incomingSession = intent?.getStringExtra(EXTRA_EASYSCAN_SESSION)
            ?.let { File(it) }
            ?.takeIf {
                it.isDirectory && (
                    File(it, "splat_session.json").isFile ||
                        File(it, "frames.csv").isFile ||
                        File(it, "session.json").isFile
                    )
            }
        val incomingScanDir = intent?.getStringExtra(EXTRA_SCAN_DIR)
            ?.let { File(it) }
            ?.takeIf { it.isDirectory }
        val action = intent?.getStringExtra(EXTRA_ACTION) ?: ACTION_REDO

        when {
            incomingSession != null -> {
                val incomingSplatOnly = intent?.getBooleanExtra(EXTRA_SPLAT_ONLY, false) == true ||
                    (File(incomingSession, "splat_session.json").isFile && !File(incomingSession, "frames.csv").isFile)
                state.value = state.value.copy(
                    phase = "reconstructing",
                    scanKind = if (incomingSplatOnly) ScanKind.SPLAT_ONLY else ScanKind.FUSED,
                    progress = 0f,
                    status = if (incomingSplatOnly) "Importing high-res Splat session…" else "Importing EasyScanner fusion session…",
                    detail = incomingSession.name,
                )
                importEasyScannerSessionDir(incomingSession)
            }
            incomingScanDir != null -> {
                val scan = Scan(incomingScanDir)
                lastScan = scan
                scanDir = scan.dir
                when (action) {
                    ACTION_FUSE_TRAIN -> {
                        openScanReady(scan)
                        runUnifiedFusion(scan)
                    }
                    ACTION_FUSE -> {
                        openScanReady(scan)
                        fuseAndMesh(scan)
                    }
                    ACTION_TRAIN -> {
                        openScanReady(scan)
                        train()
                    }
                    ACTION_EXPORT_PC -> {
                        openScanReady(scan)
                        exportScanForPc(scan)
                    }
                    else -> resumeScan(scan)
                }
            }
            else -> {
                state.value = state.value.copy(
                    phase = "error",
                    status = "No scan selected",
                    detail = "Open a capture from EasyScanner or the Sessions tab in Scans & Splats.",
                )
            }
        }

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                PipelineScreen()
            }
        }
    }

    @Composable
    private fun PipelineScreen() {
        val s by state.collectAsState()
        val reconstructionJob by ReconstructionService.state.collectAsState()
        LaunchedEffect(reconstructionJob) {
            when (val job = reconstructionJob) {
                is com.tomppi.splatproto.Job.Done -> {
                    val report = job.scan.reportJson()
                    val poseSource = report?.optString("poseSource", "?") ?: "?"
                    val sparse = report?.optInt("sparsePoints", -1) ?: -1
                    val registered = report?.optInt("imagesRegistered", -1) ?: -1
                    val total = report?.optInt("imagesTotal", -1) ?: -1
                    val rms = report?.optDouble("meanReprojError", Double.NaN) ?: Double.NaN
                    val dense = report?.optInt("densePoints", 0) ?: 0
                    val kind = job.scan.kind()
                    val summary = buildString {
                        append("$registered/$total cams · $sparse sparse")
                        if (dense > 0) append(" · $dense dense")
                        if (rms.isFinite()) append(String.format(Locale.US, " · %.2f px", rms))
                        append(" · pose $poseSource")
                    }
                    Log.i("Pipeline", "reconstruction done: $summary")
                    lastScan = job.scan
                    scanDir = job.scan.dir
                    val existingStl = File(job.scan.dir, "exports/fused-mesh.stl")
                        .takeIf { it.isFile && it.length() > 84L }?.absolutePath
                    val existingCloud = File(filesDir, "splats/fused-${job.scan.name}.splat")
                        .takeIf { it.isFile && it.length() > 0L }?.name
                    val existingLaser = File(job.scan.dir, "exports/laser-ba-refined.ply")
                        .takeIf { it.isFile && it.length() > 0L }?.absolutePath
                    val existingSplat = File(job.scan.dir, "exports/splat.ply")
                        .takeIf { it.isFile && it.length() > 0L }?.absolutePath
                        ?: File(filesDir, "splats/${job.scan.name}-splat.ply")
                            .takeIf { it.isFile && it.length() > 0L }?.absolutePath
                    state.value = state.value.copy(
                        phase = "ready",
                        scanKind = kind,
                        progress = 1f,
                        status = if (kind == ScanKind.FUSED) "Reconstructed — ready for All-in-One Fusion" else "Reconstructed — ready to train",
                        detail = summary,
                        ply = existingSplat,
                        fusedStl = existingStl,
                        fusedCloudSplat = existingCloud,
                        laserOnlyPly = existingLaser,
                        hasMasks = scanHasMasks(job.scan.dir),
                    )
                    ReconstructionService.acknowledge()
                }
                is com.tomppi.splatproto.Job.Failed -> {
                    Log.e("Pipeline", "reconstruction failed: ${job.message}")
                    state.value = state.value.copy(
                        phase = "error",
                        status = "Reconstruction failed",
                        detail = job.message,
                    )
                    ReconstructionService.acknowledge()
                }
                is com.tomppi.splatproto.Job.Running -> {
                    state.value = state.value.copy(
                        phase = "reconstructing",
                        progress = job.fraction,
                        status = if (job.cancelling) "Cancelling…" else "Reconstructing",
                        detail = job.stage,
                    )
                }
                com.tomppi.splatproto.Job.Idle -> Unit
            }
        }

        val stlActionLabel = if (hasTrioSlicerPlate()) "Send to Plate" else "Save & Share STL"
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF101318))
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                if (s.phase == "maskPrompt") {
                    MaskPromptScreen(
                        image = maskFirstFrame,
                        points = maskPoints.value,
                        negatives = maskNegatives.value,
                        previewBitmap = maskPreview.value,
                        onTap = { tap ->
                            val seed = seedMask.value
                            if (seed != null) {
                                scope.launch(Dispatchers.IO) {
                                    val stored = storedPoint(tap.first, tap.second)
                                    val changed = MaskParts.togglePartAt(stored.first, stored.second)
                                    val keyframe = lastScan?.let { firstKeyframe(it) }
                                    val bitmap = if (changed && keyframe != null) {
                                        MaskParts.previewBitmap(seed, keyframe)
                                    } else null
                                    withContext(Dispatchers.Main) {
                                        if (bitmap != null) maskPreview.value = bitmap
                                        state.value = state.value.copy(
                                            status = "Auto mask parts: " +
                                                String.format(Locale.US, "%.1f", MaskParts.keptArea() * 100) +
                                                "% kept — tap more parts",
                                        )
                                    }
                                }
                            } else {
                                autoMask()
                            }
                        },
                        onLongPress = { },
                    )
                } else {
                    Column(
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(24.dp),
                    ) {
                        Text(
                            text = s.status,
                            style = MaterialTheme.typography.titleMedium,
                            color = Color.White,
                        )
                        if (s.detail.isNotBlank()) {
                            Text(
                                text = s.detail,
                                style = MaterialTheme.typography.bodyMedium,
                                color = Color(0xFFB4C0CE),
                                modifier = Modifier.padding(top = 8.dp),
                            )
                        }
                        if (s.phase == "reconstructing" || s.phase == "training" || s.phase == "masking") {
                            LinearProgressIndicator(
                                progress = { s.progress },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 18.dp),
                            )
                        }
                    }
                }
                if (s.phase == "maskPrompt") {
                    Column(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .padding(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        OutlinedText(s.detail.ifEmpty { s.status })
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                when (s.phase) {
                    "maskPrompt" -> {
                        Button(
                            onClick = ::startMasking,
                            enabled = maskPoints.value.isNotEmpty() || seedMask.value != null,
                        ) { Text("Mask & continue") }
                        Button(onClick = ::autoMask) { Text("Auto mask") }
                        Button(onClick = {
                            maskPoints.value = emptyList()
                            maskNegatives.value = emptyList()
                            seedMask.value = null
                            maskPreview.value = null
                        }) { Text("Clear mask") }
                        Button(onClick = ::skipMasking) { Text("Skip masks") }
                        Button(onClick = { finish() }) { Text("Back") }
                    }
                    "ready" -> {
                        when (s.scanKind) {
                            ScanKind.SPLAT_ONLY -> {
                                Button(onClick = { train() }) { Text("Train Splat") }
                                s.ply?.let { plyPath ->
                                    Button(onClick = { openSplat3DView(File(plyPath)) }) { Text("3D View") }
                                }
                            }
                            ScanKind.FUSED -> {
                                Button(onClick = { lastScan?.let { runUnifiedFusion(it) } }) { Text("Fuse & Train") }
                                s.fusedStl?.let { stlPath ->
                                    Button(onClick = { sendOrShareStl(stlPath) }) { Text(stlActionLabel) }
                                }
                                s.ply?.let { plyPath ->
                                    Button(onClick = { openSplat3DView(File(plyPath)) }) { Text("View Splat") }
                                }
                                s.fusedCloudSplat?.let { splatName ->
                                    Button(onClick = { openCloudView(splatName) }) { Text("View Cloud") }
                                }
                                s.laserOnlyPly?.let { laserPlyPath ->
                                    Button(onClick = { openLaserOnlyCloud(File(laserPlyPath)) }) { Text("Laser only") }
                                }
                            }
                            ScanKind.LASER_ONLY -> {
                                s.fusedStl?.let { stlPath ->
                                    Button(onClick = { sendOrShareStl(stlPath) }) { Text(stlActionLabel) }
                                }
                                s.laserOnlyPly?.let { laserPlyPath ->
                                    Button(onClick = { openLaserOnlyCloud(File(laserPlyPath)) }) { Text("View Cloud") }
                                }
                            }
                        }
                        lastScan?.let { scan ->
                            Button(onClick = { exportScanForPc(scan) }) { Text("Export PC (COLMAP)") }
                        }
                        Button(onClick = { finish() }) { Text("Done") }
                    }
                    "done" -> {
                        s.fusedStl?.let { stlPath ->
                            Button(onClick = { sendOrShareStl(stlPath) }) { Text(stlActionLabel) }
                        }
                        s.ply?.let { plyPath ->
                            Button(onClick = { openSplat3DView(File(plyPath)) }) { Text("Open 3D Splat") }
                        }
                        s.fusedCloudSplat?.let { splatName ->
                            Button(onClick = { openCloudView(splatName) }) { Text("View Cloud") }
                        }
                        if (s.scanKind == ScanKind.FUSED) {
                            Button(onClick = { lastScan?.let { runUnifiedFusion(it, warmStart = true) } }) { Text("Refine & Re-fuse") }
                            Button(onClick = { lastScan?.let { fuseAndMesh(it) } }) { Text("Re-mesh STL") }
                            if (s.hasMasks) {
                                Button(onClick = { lastScan?.let { runUnifiedFusion(it, useMasksOverride = false) } }) {
                                    Text("Retrain unmasked")
                                }
                            }
                        } else {
                            Button(onClick = { train(null, warmStart = true) }) { Text("Refine splat") }
                            if (s.hasMasks) {
                                Button(onClick = { train(useMasksOverride = false) }) { Text("Retrain unmasked") }
                            }
                        }
                        lastScan?.let { scan ->
                            Button(onClick = { exportScanForPc(scan) }) { Text("Export PC (COLMAP)") }
                        }
                        Button(onClick = { finish() }) { Text("Done") }
                    }
                    "masking", "reconstructing", "training" -> {
                        Button(onClick = {}, enabled = false) { Text("Working…") }
                    }
                    "error" -> {
                        val retryScan = lastScan?.takeIf { it.kind() != ScanKind.LASER_ONLY }
                        if (retryScan != null) {
                            Button(onClick = { resumeScan(retryScan) }) { Text("Retry") }
                        }
                        Button(onClick = { finish() }) { Text("Back") }
                    }
                }
                Button(onClick = { showSettings.value = true }) { Text("Settings") }
            }
        }

        if (showSettings.value) {
            SettingsDialog(
                current = settings,
                activeKind = s.scanKind,
                onSave = { updated ->
                    settings = updated
                    updated.save(this@PipelineActivity)
                    lastScan?.let { writeScanMarkerSizeMm(it, updated.sfmMarkerMm.toDouble()) }
                    showSettings.value = false
                },
                onDismiss = { showSettings.value = false },
            )
        }
    }

    private fun verifyNativeLibraries() {
        dbg("onCreate")
        try {
            NativeCore.buildInfo()
            val caps = org.unclearness.cross3dgs.NativeBridge.queryDeviceCaps()
            Log.i("Pipeline", "parallaxcore + cross3dgs_android loaded caps=${caps.take(180)}")
        } catch (error: Throwable) {
            Log.e("Pipeline", "native library load failed", error)
        }
    }

    private fun storedPoint(u: Float, v: Float): Pair<Float, Float> {
        val orientation = lastScan?.let { firstKeyframe(it) }?.let { exifOrientation(it) }
            ?: ExifInterface.ORIENTATION_NORMAL
        val stored = when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> v to 1f - u
            ExifInterface.ORIENTATION_ROTATE_270 -> 1f - v to u
            ExifInterface.ORIENTATION_ROTATE_180 -> 1f - u to 1f - v
            else -> u to v
        }
        return stored.first.coerceIn(0f, 1f) to stored.second.coerceIn(0f, 1f)
    }

    private fun u2netConfig() = NpuMasker.Config(
        tta = settings.maskTta,
        twoPass = settings.maskTwoPass,
        cropMargin = settings.maskCropMargin,
        threshold = settings.maskThreshold,
        guidedRadius = settings.maskGuidedRadius,
        closePx = settings.maskClosePx,
    )

    private fun autoMask() {
        val scan = lastScan ?: return
        checkRoot { rootOk ->
            if (!rootOk) {
                state.value = state.value.copy(
                    status = "Masking needs root (NPU masker cannot run inside the app sandbox)",
                    detail = "Masking disabled on this device — press Skip masks",
                )
                return@checkRoot
            }
            val keyframe = firstKeyframe(scan) ?: return@checkRoot
            state.value = state.value.copy(
                status = "Segmenting first keyframe (NPU)…",
                detail = "U2Net on the NPU",
            )
            scope.launch(Dispatchers.IO) {
                val logger: (String) -> Unit = { message -> dbg("u2net: $message") }
                MaskParts.rememberContext(this@PipelineActivity)
                val segmented = NpuMasker.u2netSegmentFirstFrame(this@PipelineActivity, scan, logger, u2netConfig())
                segmented?.let { MaskParts.prepareParts(it.first, keyframe) }
                val bitmap = segmented?.let { MaskParts.previewBitmap(it.first, keyframe) }
                withContext(Dispatchers.Main) {
                    if (segmented == null || bitmap == null) {
                        state.value = state.value.copy(
                            status = "Auto mask failed — check debug.log",
                            detail = "Auto mask failed — check debug.log",
                        )
                    } else {
                        seedMask.value = segmented.first
                        maskPreview.value = bitmap
                        state.value = state.value.copy(
                            status = "Auto mask: U2Net ${String.format(Locale.US, "%.1f", segmented.second * 100)}%",
                            detail = "Auto mask ready — tap parts to add/remove, press Mask & continue",
                        )
                    }
                }
            }
        }
    }

    private fun startMasking() {
        val scan = lastScan ?: return
        if (hasRoot == false) {
            state.value = state.value.copy(
                status = "Masking needs root (NPU masker cannot run inside the app sandbox)",
                detail = "Masking disabled on this device — press Skip masks",
            )
            return
        }
        val seed = seedMask.value
        val images = (scan.imagesDir.listFiles { f -> f.isFile && f.name.endsWith(".jpg", true) } ?: emptyArray())
            .sortedBy { it.name }
        if (images.isEmpty()) {
            state.value = state.value.copy(status = "No keyframes to mask")
            return
        }
        dbg("mask: u2net scan frames=${images.size} seed=${seed != null}")
        state.value = state.value.copy(
            phase = "masking",
            progress = 0f,
            status = "Masking frames",
            detail = "U2Net on the NPU",
        )
        scope.launch(Dispatchers.IO) {
            val logger: (String) -> Unit = { message -> dbg("mask: $message") }
            MaskParts.releaseParts()
            val result = NpuMasker.maskScanU2Net(
                this@PipelineActivity,
                scan,
                { fraction, message ->
                    runOnUiThread {
                        state.value = state.value.copy(progress = fraction, status = message, detail = message)
                    }
                },
                logger,
                seedMask = seedMask.value,
                config = u2netConfig(),
            )
            dbg("mask: u2net ok=${result.ok} msg=${result.message} rss=${MaskParts.rssMb()} MB")
            withContext(Dispatchers.Main) {
                if (!result.ok) {
                    state.value = state.value.copy(
                        status = "Masks failed: ${result.message}",
                        detail = "Continuing without masks",
                    )
                }
                ReconstructionService.start(this@PipelineActivity, scan)
                state.value = state.value.copy(
                    phase = "reconstructing",
                    progress = 0f,
                    status = "Reconstructing",
                    detail = "",
                )
            }
        }
    }

    private fun skipMasking() {
        val scan = lastScan ?: return
        ReconstructionService.start(this, scan)
        state.value = state.value.copy(
            phase = "reconstructing",
            progress = 0f,
            status = "Reconstructing",
            detail = "No masks",
        )
    }

    private fun firstKeyframe(scan: Scan): File? {
        val name = runCatching {
            JSONObject(scan.meta.readText()).optJSONArray("images")
                ?.optJSONObject(0)?.optString("file").orEmpty()
        }.getOrNull()
        if (!name.isNullOrEmpty()) {
            val f = File(scan.imagesDir, name)
            if (f.isFile) return f
        }
        return scan.imagesDir.listFiles { f -> f.isFile && f.name.endsWith(".jpg", true) }
            ?.minByOrNull { it.name }
    }

    private fun loadPreviewBitmap(file: File): ImageBitmap? = runCatching {
        val options = BitmapFactory.Options().apply { inSampleSize = 2 }
        val decoded = BitmapFactory.decodeFile(file.absolutePath, options) ?: return null
        rotateForExif(decoded, exifOrientation(file)).asImageBitmap()
    }.getOrNull()

    private fun exifOrientation(file: File): Int = runCatching {
        ExifInterface(file.absolutePath).getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_NORMAL,
        )
    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

    private fun rotateForExif(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            else -> return bitmap
        }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    private fun syncScanMarkerSize(scan: Scan) {
        val mm = runCatching {
            if (scan.meta.isFile) org.json.JSONObject(scan.meta.readText()).optDouble("markerSizeMm", 0.0) else 0.0
        }.getOrDefault(0.0)
        if (mm.isFinite() && mm > 0.0) {
            Settings.setMarkerSizeMm(this, kotlin.math.round(mm).toInt())
            if (kotlin.math.abs(settings.sfmMarkerMm - mm.toFloat()) > 0.05f) {
                settings = settings.copy(sfmMarkerMm = mm.toFloat())
                settings.save(this)
            }
        }
    }

    private fun writeScanMarkerSizeMm(scan: Scan, mm: Double) {
        if (!scan.meta.isFile) return
        runCatching {
            val obj = org.json.JSONObject(scan.meta.readText())
            if (mm.isFinite() && mm > 0.0) obj.put("markerSizeMm", mm) else obj.remove("markerSizeMm")
            scan.meta.writeText(obj.toString(1))
        }
    }

    private fun resumeScan(scan: Scan) {
        syncScanMarkerSize(scan)
        val kind = scan.kind()
        if (kind == ScanKind.LASER_ONLY) {
            openScanReady(scan)
            return
        }
        lastScan = scan
        scanDir = scan.dir
        maskFirstFrame = null
        maskPoints.value = emptyList()
        maskNegatives.value = emptyList()
        seedMask.value = null
        maskPreview.value = null
        state.value = state.value.copy(
            phase = "maskPrompt",
            scanKind = kind,
            progress = 0f,
            status = "Auto mask the object, then tap parts to adjust",
            detail = "Resuming ${kind.badge.lowercase()} scan ${scan.name} — press Auto mask or Skip masks",
            ply = null,
            fusedStl = null,
            fusedCloudSplat = null,
            laserOnlyPly = null,
        )
        scope.launch(Dispatchers.IO) {
            val file = firstKeyframe(scan)
            val bitmap = file?.let { loadPreviewBitmap(it) }
            withContext(Dispatchers.Main) { maskFirstFrame = bitmap }
        }
    }

    private fun openScanReady(scan: Scan) {
        syncScanMarkerSize(scan)
        lastScan = scan
        scanDir = scan.dir
        val kind = scan.kind()
        val pose = scan.reportJson()?.optString("poseSource", "")?.takeIf { it.isNotBlank() }
        val exportsDir = File(scan.dir, "exports")
        val existingSplat = if (kind != ScanKind.LASER_ONLY) {
            File(exportsDir, "splat.ply").takeIf { it.isFile && it.length() > 0L }?.absolutePath
                ?: File(filesDir, "splats/${scan.name}-splat.ply").takeIf { it.isFile && it.length() > 0L }?.absolutePath
        } else null
        val existingStl = if (kind != ScanKind.SPLAT_ONLY) {
            File(exportsDir, "fused-mesh.stl").takeIf { it.isFile && it.length() > 84L }?.absolutePath
                ?: File(exportsDir, "laser-only.stl").takeIf { it.isFile && it.length() > 84L }?.absolutePath
        } else null
        val existingCloud = if (kind == ScanKind.FUSED) {
            File(filesDir, "splats/fused-${scan.name}.splat").takeIf { it.isFile && it.length() > 0L }?.name
        } else null
        val existingLaser = if (kind != ScanKind.SPLAT_ONLY) {
            File(exportsDir, "laser-ba-refined.ply").takeIf { it.isFile && it.length() > 0L }?.absolutePath
                ?: File(exportsDir, "laser-only.ply").takeIf { it.isFile && it.length() > 0L }?.absolutePath
        } else null
        val readyStatus = when (kind) {
            ScanKind.LASER_ONLY -> "Laser-only scan"
            else -> if (pose != null) "Reconstructed · pose $pose" else "Reconstructed"
        }
        val readyDetail = when (kind) {
            ScanKind.SPLAT_ONLY -> "Ready to train Cross3DGS on ${scan.name}"
            ScanKind.FUSED -> "Ready for All-in-One Fusion (Laser + Cross3DGS + TSDF STL) on ${scan.name}"
            ScanKind.LASER_ONLY -> "Laser cloud / STL exports for ${scan.name}"
        }
        state.value = state.value.copy(
            phase = "ready",
            scanKind = kind,
            progress = 1f,
            status = readyStatus,
            detail = readyDetail,
            ply = existingSplat,
            fusedStl = existingStl,
            fusedCloudSplat = existingCloud,
            laserOnlyPly = existingLaser,
            hasMasks = scanHasMasks(scan.dir),
        )
    }

    private fun importEasyScannerSessionDir(src: File) {
        Thread {
            val r = runCatching { EasyScanImport.import(this, src) }
            runOnUiThread {
                r.onSuccess {
                    val intentMarkerMm = intent?.getIntExtra(EXTRA_MARKER_SIZE_MM, 0) ?: 0
                    val effectiveMarkerMm = if (it.markerSizeMm > 0.0) it.markerSizeMm else intentMarkerMm.toDouble()
                    if (effectiveMarkerMm > 0.0) {
                        writeScanMarkerSizeMm(it.scan, effectiveMarkerMm)
                    }
                    when (it.kind) {
                        ScanKind.SPLAT_ONLY -> {
                            resumeScan(it.scan)
                            val resTag = if (it.imageWidth > 0 && it.imageHeight > 0) " · ${it.imageWidth}×${it.imageHeight}" else ""
                            state.value = state.value.copy(
                                scanKind = ScanKind.SPLAT_ONLY,
                                status = "High-res Splat ready (${it.images} photos$resTag)",
                                detail = "Auto mask object or press Skip masks to reconstruct & train Cross3DGS",
                            )
                        }
                        ScanKind.FUSED -> {
                            resumeScan(it.scan)
                            val resTag = if (it.imageWidth > 0 && it.imageHeight > 0) " · ${it.imageWidth}×${it.imageHeight}" else ""
                            state.value = state.value.copy(
                                scanKind = ScanKind.FUSED,
                                status = "HD Fusion ready (${it.images} photos$resTag, ${it.laserFrames} laser)",
                                detail = "Auto mask object or press Skip masks to run BA + Dense MVS + Laser Fusion",
                            )
                        }
                        ScanKind.LASER_ONLY -> {
                            openScanReady(it.scan)
                            state.value = state.value.copy(
                                scanKind = ScanKind.LASER_ONLY,
                                status = "Laser-only scan ready (${it.laserFrames} sweeps)",
                                detail = "View laser cloud or export STL mesh",
                            )
                        }
                    }
                }.onFailure { err ->
                    state.value = state.value.copy(
                        phase = "error",
                        status = "Import failed: ${err.message ?: err.javaClass.simpleName}",
                    )
                }
            }
        }.start()
    }

    private fun train(useMasksOverride: Boolean? = null, warmStart: Boolean = false) {
        val dir = scanDir ?: return
        val exports = File(dir, "exports").apply { mkdirs() }
        val useMasks = useMasksOverride ?: settings.useMasks
        val steps = settings.trainSteps
        state.value = state.value.copy(
            phase = "training",
            progress = 0f,
            status = "Training (Cross3DGS)",
            detail = "Preparing Cross3DGS initialization…",
        )
        scope.launch(Dispatchers.Default) {
            val initTarget = File(dir, "init.ply")
            var cross3dgsInit = ""
            if (warmStart) {
                val nativeChk = File(exports, "checkpoint.d3gs").takeIf { it.isFile && Cross3dgsCheckpoint.readCount(it) > 0 }
                if (nativeChk != null) {
                    cross3dgsInit = nativeChk.absolutePath
                } else {
                    val source = state.value.ply?.let { File(it) }?.takeIf {
                        it.isFile && !it.name.startsWith("laser-") && !it.name.startsWith("fused-")
                    } ?: exports.listFiles { f ->
                        f.isFile && f.extension == "ply" &&
                            !f.name.startsWith("laser-") && !f.name.startsWith("fused-")
                    }?.maxByOrNull { it.lastModified() }
                    val warmChk = File(dir, "warm_init.d3gs")
                    if (source != null && Cross3dgsCheckpoint.fromPly(source, warmChk)) {
                        cross3dgsInit = warmChk.absolutePath
                    }
                }
            } else {
                val scanForInit = Scan(dir)
                val initCap = (settings.maxSplats * 3 / 4).coerceIn(20_000, 300_000)
                val laserPly = LaserInit.build(scanForInit, initTarget, maxGaussians = initCap, useMasks = useMasks)
                val checkpoint = File(dir, "laser_init.chk")
                val laserUsed = laserPly && Cross3dgsCheckpoint.fromPly(initTarget, checkpoint)
                if (laserUsed) cross3dgsInit = checkpoint.absolutePath
            }
            dbg("train steps=$steps res=${settings.maxResolution} useMasks=$useMasks sh=${settings.shDegree} strategy=${settings.densityStrategy}")
            val result = Cross3dgsTrainer.train(
                dir,
                exports,
                cross3dgsInit,
                settings,
                useMasks,
            ) { iter, total, loss, elapsedSec ->
                if (iter % 100 == 0 || iter == total) {
                    Log.i("Pipeline", String.format(Locale.US, "cross3dgs iter=%d/%d l1=%.4f t=%.1fs", iter, total, loss, elapsedSec))
                }
                val fraction = (iter.toFloat() / total.coerceAtLeast(1)).coerceIn(0f, 1f)
                state.value = state.value.copy(
                    progress = fraction,
                    detail = String.format(Locale.US, "Cross3DGS: %d / %d · L1 %.4f (%.0fs)", iter, total, loss, elapsedSec),
                )
                true
            }
            if (result.exitCode != 0) {
                state.value = state.value.copy(
                    phase = "error",
                    status = "Training failed (code ${result.exitCode})",
                    detail = result.message,
                )
                return@launch
            }
            val ply = File(exports, "splat.ply").takeIf { it.isFile }
                ?: exports.listFiles { f ->
                    f.isFile && f.extension == "ply" &&
                        !f.name.startsWith("laser-") && !f.name.startsWith("fused-")
                }?.maxByOrNull { it.lastModified() }
            if (ply == null) {
                state.value = state.value.copy(
                    phase = "error",
                    status = "Training finished without a PLY",
                )
                return@launch
            }
            val splatsDir = File(filesDir, "splats").apply { mkdirs() }
            val target = File(splatsDir, "${dir.name}-splat.ply")
            ply.copyTo(target, overwrite = true)
            state.value = state.value.copy(
                phase = "done",
                progress = 1f,
                status = "Trained (Cross3DGS)",
                detail = "Saved ${target.name} — open 3D View to inspect or crop",
                ply = target.absolutePath,
                hasMasks = useMasks && scanHasMasks(dir),
            )
        }
    }

    /**
     * Unified All-in-One Fusion pipeline for `ScanKind.FUSED`:
     *   1. Combined masked Laser + Dense MVS Cross3DGS initialization (or warm-start checkpoint)
     *   2. Cross3DGS Vulkan GPU training -> photorealistic `<scan>-splat.ply`
     *   3. Triple-Authority Native TSDF Dual Contouring (Laser weight 12 + MVS weight 2 +
     *      trained Cross3DGS surfels weight 1) -> metric `fused-mesh.stl`, `fused-mesh.ply`,
     *      and `fused-<scan>.splat`.
     */
    private fun runUnifiedFusion(
        scan: Scan,
        useMasksOverride: Boolean? = null,
        warmStart: Boolean = false,
    ) {
        if (scan.kind() != ScanKind.FUSED) {
            train(useMasksOverride, warmStart)
            return
        }
        lastScan = scan
        scanDir = scan.dir
        val dir = scan.dir
        val exports = File(dir, "exports").apply { mkdirs() }
        val splatsDir = File(filesDir, "splats").apply { mkdirs() }
        val useMasks = useMasksOverride ?: settings.useMasks
        val steps = settings.trainSteps

        state.value = state.value.copy(
            phase = "training",
            scanKind = ScanKind.FUSED,
            progress = 0f,
            status = "All-in-One Fusion (1/3): Seeding Laser + MVS…",
            detail = "Preparing masked Laser + Dense MVS initialization for ${scan.name}",
            fusedStl = null,
            fusedCloudSplat = null,
        )

        scope.launch(Dispatchers.Default) {
            // Stage 1: Combined masked Laser + MVS checkpoint (or warm start).
            val initTarget = File(dir, "init.ply")
            var cross3dgsInit = ""
            if (warmStart) {
                val nativeChk = File(exports, "checkpoint.d3gs")
                    .takeIf { it.isFile && Cross3dgsCheckpoint.readCount(it) > 0 }
                if (nativeChk != null) {
                    cross3dgsInit = nativeChk.absolutePath
                } else {
                    val source = state.value.ply?.let { File(it) }?.takeIf {
                        it.isFile && !it.name.startsWith("laser-") && !it.name.startsWith("fused-")
                    } ?: File(exports, "splat.ply").takeIf { it.isFile }
                    val warmChk = File(dir, "warm_init.d3gs")
                    if (source != null && Cross3dgsCheckpoint.fromPly(source, warmChk)) {
                        cross3dgsInit = warmChk.absolutePath
                    }
                }
            } else {
                val initCap = (settings.maxSplats * 3 / 4).coerceIn(20_000, 300_000)
                val built = LaserInit.build(scan, initTarget, maxGaussians = initCap, useMasks = useMasks)
                val checkpoint = File(dir, "laser_init.chk")
                if (built && Cross3dgsCheckpoint.fromPly(initTarget, checkpoint)) {
                    cross3dgsInit = checkpoint.absolutePath
                }
            }

            // Stage 2: Train Cross3DGS on Vulkan GPU.
            state.value = state.value.copy(
                progress = 0.10f,
                status = "All-in-One Fusion (2/3): Training Cross3DGS…",
                detail = "Starting Vulkan GPU training ($steps steps)…",
            )
            dbg("unifiedFusion train steps=$steps res=${settings.maxResolution} useMasks=$useMasks sh=${settings.shDegree} strategy=${settings.densityStrategy}")
            val trainResult = Cross3dgsTrainer.train(
                dir,
                exports,
                cross3dgsInit,
                settings,
                useMasks,
            ) { iter, total, loss, elapsedSec ->
                if (iter % 100 == 0 || iter == total) {
                    Log.i("Pipeline", String.format(Locale.US, "unified cross3dgs iter=%d/%d l1=%.4f t=%.1fs", iter, total, loss, elapsedSec))
                }
                val trainFrac = (iter.toFloat() / total.coerceAtLeast(1)).coerceIn(0f, 1f)
                state.value = state.value.copy(
                    progress = 0.10f + trainFrac * 0.62f,
                    detail = String.format(Locale.US, "Cross3DGS: %d / %d · L1 %.4f (%.0fs)", iter, total, loss, elapsedSec),
                )
                true
            }
            if (trainResult.exitCode != 0) {
                state.value = state.value.copy(
                    phase = "error",
                    status = "Cross3DGS training failed (code ${trainResult.exitCode})",
                    detail = trainResult.message,
                )
                return@launch
            }
            val trainedPly = File(exports, "splat.ply").takeIf { it.isFile }
                ?: exports.listFiles { f ->
                    f.isFile && f.extension == "ply" &&
                        !f.name.startsWith("laser-") && !f.name.startsWith("fused-")
                }?.maxByOrNull { it.lastModified() }
            if (trainedPly == null) {
                state.value = state.value.copy(
                    phase = "error",
                    status = "Training finished without a PLY",
                )
                return@launch
            }
            val savedSplat = File(splatsDir, "${dir.name}-splat.ply")
            trainedPly.copyTo(savedSplat, overwrite = true)

            // Stage 3: Triple-Authority TSDF Dual Contouring (Laser + Dense MVS + Trained Cross3DGS).
            state.value = state.value.copy(
                progress = 0.72f,
                status = "All-in-One Fusion (3/3): Meshing Laser + MVS + Splat…",
                detail = "Fusing sharp laser sweeps with trained Cross3DGS surfels…",
                ply = savedSplat.absolutePath,
            )
            val fuseRes = runCatching {
                LaserMvsFusion.fuse(
                    scan = scan,
                    splatsDir = splatsDir,
                    preferredVoxelMm = settings.fusionVoxelMm,
                    splatPly = trainedPly,
                ) { fraction, msg ->
                    state.value = state.value.copy(
                        progress = 0.72f + fraction * 0.28f,
                        detail = msg,
                    )
                }
            }
            withContext(Dispatchers.Main) {
                fuseRes.onSuccess { out ->
                    val parts = ArrayList<String>(9)
                    if (out.triangles > 0) parts += "${out.triangles} tris (${String.format(Locale.US, "%.2g", out.voxelMm)} mm)"
                    if (out.laserPoints > 0) parts += "${out.laserPoints} laser"
                    if (out.postIcpMedianMm > 0f) {
                        parts += String.format(Locale.US, "ICP %.2f→%.2f mm", out.preIcpMedianMm, out.postIcpMedianMm)
                    }
                    if (out.mvsPoints > 0) parts += "${out.mvsPoints} MVS"
                    if (out.splatPoints > 0) parts += "${out.splatPoints} splat surfels"
                    if (out.laserPoints > 0) parts += String.format(Locale.US, "scale %.3fx", out.laserScale)
                    if (out.maskFiltered) parts += "masked"
                    val stlPath = out.stlFile.takeIf { it.isFile && it.length() > 84L && out.triangles > 0 }?.absolutePath
                    val splatName = out.previewSplatFile?.takeIf { it.isFile }?.name
                    val laserPlyPath = out.laserRefinedPlyFile?.takeIf { it.isFile && it.length() > 0L }?.absolutePath
                    state.value = state.value.copy(
                        phase = "done",
                        progress = 1f,
                        status = if (stlPath != null) "All-in-One Fusion ready (Splat + STL)" else "Cross3DGS trained (mesh empty)",
                        detail = parts.joinToString(" · "),
                        ply = savedSplat.absolutePath,
                        fusedStl = stlPath,
                        fusedCloudSplat = splatName,
                        laserOnlyPly = laserPlyPath,
                        hasMasks = useMasks && scanHasMasks(dir),
                    )
                }.onFailure { err ->
                    Log.e("Pipeline", "Unified fusion TSDF stage failed", err)
                    state.value = state.value.copy(
                        phase = "done",
                        progress = 1f,
                        status = "Splat trained — TSDF mesh failed",
                        detail = err.message ?: err.javaClass.simpleName,
                        ply = savedSplat.absolutePath,
                        hasMasks = useMasks && scanHasMasks(dir),
                    )
                }
            }
        }
    }

    private fun fuseAndMesh(scan: Scan) {
        if (scan.kind() != ScanKind.FUSED) {
            state.value = state.value.copy(
                phase = "ready",
                scanKind = scan.kind(),
                status = "Fusion unavailable for ${scan.kind().badge} scan",
                detail = "No laser sweep data was captured in ${scan.name}",
            )
            return
        }
        lastScan = scan
        scanDir = scan.dir
        state.value = state.value.copy(
            phase = "training",
            scanKind = ScanKind.FUSED,
            progress = 0f,
            status = "Meshing Laser + MVS + Splat…",
            detail = "Preparing bundle-adjusted TSDF fusion for ${scan.name}",
            fusedStl = null,
            fusedCloudSplat = null,
        )
        scope.launch(Dispatchers.Default) {
            val res = runCatching {
                LaserMvsFusion.fuse(
                    scan = scan,
                    splatsDir = File(filesDir, "splats"),
                    preferredVoxelMm = settings.fusionVoxelMm,
                ) { fraction, msg ->
                    state.value = state.value.copy(progress = fraction, detail = msg)
                }
            }
            withContext(Dispatchers.Main) {
                res.onSuccess { out ->
                    val parts = ArrayList<String>(9)
                    if (out.triangles > 0) parts += "${out.triangles} tris (${String.format(Locale.US, "%.2g", out.voxelMm)} mm)"
                    if (out.laserPoints > 0) parts += "${out.laserPoints} laser pts"
                    if (out.postIcpMedianMm > 0f) {
                        parts += String.format(Locale.US, "ICP %.2f→%.2f mm", out.preIcpMedianMm, out.postIcpMedianMm)
                    }
                    parts += "${out.mvsPoints} MVS pts"
                    if (out.splatPoints > 0) parts += "${out.splatPoints} splat surfels"
                    if (out.laserPoints > 0) {
                        parts += String.format(Locale.US, "scale %.3fx", out.laserScale)
                    }
                    if (out.maskFiltered) parts += "masked"
                    val stlPath = out.stlFile.takeIf { it.isFile && it.length() > 84L && out.triangles > 0 }?.absolutePath
                    val splatName = out.previewSplatFile?.takeIf { it.isFile }?.name
                    val laserPlyPath = out.laserRefinedPlyFile?.takeIf { it.isFile && it.length() > 0L }?.absolutePath
                    state.value = state.value.copy(
                        phase = "done",
                        progress = 1f,
                        status = when {
                            stlPath != null && out.splatPoints > 0 -> "Fused Laser + MVS + Splat mesh ready"
                            stlPath != null -> "Fused STL mesh ready"
                            else -> "Fused cloud ready"
                        },
                        detail = parts.joinToString(" · "),
                        fusedStl = stlPath,
                        fusedCloudSplat = splatName,
                        laserOnlyPly = laserPlyPath,
                    )
                }.onFailure { err ->
                    Log.e("Pipeline", "Laser+MVS fusion failed", err)
                    state.value = state.value.copy(
                        phase = "ready",
                        progress = 0f,
                        status = "Fusion failed",
                        detail = err.message ?: err.javaClass.simpleName,
                    )
                }
            }
        }
    }

    private fun sendOrShareStl(stlPath: String) {
        if (hasTrioSlicerPlate()) {
            val intent = Intent().setClassName(packageName, "com.tomppi.enderslicer.MainActivity")
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(EXTRA_IMPORT_STL_PATH, stlPath)
            runCatching {
                startActivity(intent)
                finish()
            }.onFailure { e ->
                state.value = state.value.copy(
                    status = "Could not open plate",
                    detail = e.message ?: e.javaClass.simpleName,
                )
            }
            return
        }
        val file = File(stlPath)
        if (!file.isFile || file.length() <= 0L) {
            state.value = state.value.copy(status = "STL export failed", detail = "File not found: ${file.name}")
            return
        }
        scope.launch(Dispatchers.IO) {
            val relDir = Environment.DIRECTORY_DOWNLOADS + "/" + com.rawmechatronics.easyscanner.SessionExport.DOWNLOADS_DIR
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, file.name)
                put(MediaStore.Downloads.MIME_TYPE, "model/stl")
                put(MediaStore.Downloads.RELATIVE_PATH, relDir)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            var uri: Uri? = null
            val error = runCatching {
                val inserted = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IOException("MediaStore refused the entry")
                uri = inserted
                contentResolver.openOutputStream(inserted)!!.use { out -> file.inputStream().use { it.copyTo(out) } }
                contentResolver.update(inserted, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
            }.exceptionOrNull()
            if (error != null) uri?.let { contentResolver.delete(it, null, null) }
            withContext(Dispatchers.Main) {
                val savedUri = uri
                if (error != null || savedUri == null) {
                    state.value = state.value.copy(status = "Could not save STL", detail = error?.message ?: "MediaStore save failed")
                } else {
                    state.value = state.value.copy(
                        status = "Saved STL",
                        detail = "Download/${com.rawmechatronics.easyscanner.SessionExport.DOWNLOADS_DIR}/${file.name}",
                    )
                    val send = Intent(Intent.ACTION_SEND)
                        .setType("model/stl")
                        .putExtra(Intent.EXTRA_STREAM, savedUri)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    runCatching { startActivity(Intent.createChooser(send, "Share STL Mesh")) }
                }
            }
        }
    }

    private fun exportScanForPc(scan: Scan) {
        val prevPhase = state.value.phase
        state.value = state.value.copy(
            status = "Exporting PC dataset…",
            detail = "Packing ${scan.name} for COLMAP / Postshot / CloudCompare",
            progress = 0.05f,
        )
        scope.launch(Dispatchers.IO) {
            val res = runCatching {
                PcDatasetExporter.exportZipToDownloads(this@PipelineActivity, scan) { frac, msg ->
                    runOnUiThread {
                        state.value = state.value.copy(progress = frac, detail = msg)
                    }
                }
            }
            withContext(Dispatchers.Main) {
                res.onSuccess { out ->
                    val s = out.stats
                    val parts = ArrayList<String>(4)
                    if (s.images > 0) parts += "${s.images} images"
                    if (s.hasColmap) parts += "COLMAP sparse/0"
                    if (s.masks > 0) parts += "${s.masks} masks"
                    if (s.hasDensePly) parts += "dense.ply"
                    state.value = state.value.copy(
                        phase = prevPhase,
                        progress = 1f,
                        status = "Saved Download/${out.relativePath}",
                        detail = "${mb(out.bytes)} (${parts.joinToString(" · ")})",
                    )
                    val send = Intent(Intent.ACTION_SEND)
                        .setType("application/zip")
                        .putExtra(Intent.EXTRA_STREAM, out.uri)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    runCatching { startActivity(Intent.createChooser(send, "Share PC COLMAP Dataset")) }
                }.onFailure { err ->
                    Log.e("Pipeline", "PC dataset export failed", err)
                    state.value = state.value.copy(
                        phase = prevPhase,
                        status = "PC export failed",
                        detail = err.message ?: err.javaClass.simpleName,
                    )
                }
            }
        }
    }

    private fun openSplat3DView(ply: File) {
        val candidates = listOf(
            "com.tomppi.enderslicer.splat.SplatViewerActivity",
            "com.rawmechatronics.easyscanner.splat.SplatViewerActivity",
        )
        for (cls in candidates) {
            val ok = runCatching {
                startActivity(
                    Intent().setClassName(packageName, cls)
                        .putExtra("splat_path", ply.absolutePath)
                        .putExtra("splat_title", ply.name),
                )
                true
            }.getOrDefault(false)
            if (ok) return
        }
        state.value = state.value.copy(status = "3D viewer unavailable", detail = ply.name)
    }

    private fun openCloudView(splatName: String) {
        val file = File(File(filesDir, "splats"), splatName)
        val candidates = listOf(
            "com.tomppi.enderslicer.easyscan.LaserCloudViewerActivity",
            "com.rawmechatronics.easyscanner.splat.LaserCloudViewerActivity",
        )
        for (cls in candidates) {
            val ok = runCatching {
                startActivity(
                    Intent().setClassName(packageName, cls)
                        .putExtra("file", splatName)
                        .putExtra("path", file.absolutePath)
                        .putExtra("title", splatName),
                )
                true
            }.getOrDefault(false)
            if (ok) return
        }
        state.value = state.value.copy(status = "Could not open CloudView", detail = splatName)
    }

    private fun openLaserOnlyCloud(laserPly: File) {
        if (!laserPly.isFile || laserPly.length() <= 0L) return
        val base = laserPly.parentFile?.parentFile?.name ?: laserPly.nameWithoutExtension
        val splatName = "laser-ba-$base.splat"
        val target = File(File(filesDir, "splats").apply { mkdirs() }, splatName)
        if (target.isFile && target.length() > 0L) {
            openCloudView(splatName)
            return
        }
        state.value = state.value.copy(status = "Preparing laser cloud…", detail = laserPly.name)
        scope.launch(Dispatchers.Default) {
            val n = runCatching {
                com.rawmechatronics.easyscanner.SplatExporter.convert(laserPly, target, voxelMm = 0f)
            }.getOrDefault(0)
            withContext(Dispatchers.Main) {
                if (n > 0 && target.isFile) {
                    openCloudView(splatName)
                } else {
                    state.value = state.value.copy(
                        status = "Laser preview failed",
                        detail = "Could not convert ${laserPly.name} to CloudView",
                    )
                }
            }
        }
    }

    private fun mb(bytes: Long): String = String.format(Locale.US, "%.0f MB", bytes / 1048576.0)

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    @Composable
    private fun SettingsDialog(
        current: PipelineSettings,
        activeKind: ScanKind?,
        onSave: (PipelineSettings) -> Unit,
        onDismiss: () -> Unit,
    ) {
        var s by remember { mutableStateOf(current) }
        val showFusion = activeKind == null || activeKind == ScanKind.FUSED
        val showSplat = activeKind == null || activeKind == ScanKind.SPLAT_ONLY || activeKind == ScanKind.FUSED
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Pipeline settings") },
            text = {
                Column(
                    modifier = Modifier
                        .heightIn(max = 520.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    if (activeKind != ScanKind.LASER_ONLY) {
                        Text("Masking (U2Net NPU)", style = MaterialTheme.typography.titleSmall)
                        SettingsToggle("Flip TTA", s.maskTta) { v -> s = s.copy(maskTta = v) }
                        SettingsToggle("Two-pass crop", s.maskTwoPass) { v -> s = s.copy(maskTwoPass = v) }
                        SettingsNumber("Crop margin", s.maskCropMargin) { v -> s = s.copy(maskCropMargin = v.coerceIn(1f, 3f)) }
                        SettingsNumber("Mask threshold", s.maskThreshold) { v -> s = s.copy(maskThreshold = v.coerceIn(0.2f, 0.9f)) }
                        SettingsNumber("Guided radius", s.maskGuidedRadius.toFloat()) { v -> s = s.copy(maskGuidedRadius = v.toInt().coerceIn(1, 20)) }
                        SettingsNumber("Close px", s.maskClosePx.toFloat()) { v -> s = s.copy(maskClosePx = v.toInt().coerceIn(0, 9)) }
                        Text("SfM & Dense MVS (Parallax)", style = MaterialTheme.typography.titleSmall)
                        SettingsNumber("Feature side", s.sfmFeatureSide.toFloat()) { v -> s = s.copy(sfmFeatureSide = v.toInt().coerceAtLeast(256)) }
                        SettingsNumber("Max features", s.sfmMaxFeatures.toFloat()) { v -> s = s.copy(sfmMaxFeatures = v.toInt().coerceAtLeast(100)) }
                        SettingsNumber("Match window", s.sfmMatchWindow.toFloat()) { v -> s = s.copy(sfmMatchWindow = v.toInt().coerceIn(1, 50)) }
                        SettingsNumber("Ratio test", s.sfmRatio) { v -> s = s.copy(sfmRatio = v) }
                        SettingsNumber("Max reproj (px)", s.sfmMaxReproj) { v -> s = s.copy(sfmMaxReproj = v) }
                        SettingsNumber("Min tri angle", s.sfmMinTriAngle) { v -> s = s.copy(sfmMinTriAngle = v) }
                        SettingsToggle("Dense stereo", s.sfmDense) { v -> s = s.copy(sfmDense = v) }
                        SettingsNumber("Dense side", s.sfmDenseMaxSide.toFloat()) { v -> s = s.copy(sfmDenseMaxSide = v.toInt().coerceAtLeast(256)) }
                        SettingsNumber("Dense images", s.sfmDenseMaxImages.toFloat()) { v -> s = s.copy(sfmDenseMaxImages = v.toInt().coerceIn(1, 200)) }
                        SettingsToggle("Rolling shutter", s.sfmRollingShutter) { v -> s = s.copy(sfmRollingShutter = v) }
                        SettingsNumber("Marker (mm)", s.sfmMarkerMm) { v -> s = s.copy(sfmMarkerMm = v) }
                    }
                    if (showFusion) {
                        Text("Laser + MVS Fusion (STL)", style = MaterialTheme.typography.titleSmall)
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            for (preset in listOf(0.5f, 1.0f, 1.5f)) {
                                val selected = kotlin.math.abs(s.fusionVoxelMm - preset) < 0.05f
                                if (selected) {
                                    Button(onClick = { s = s.copy(fusionVoxelMm = preset) }, modifier = Modifier.weight(1f)) {
                                        Text("${preset}mm")
                                    }
                                } else {
                                    TextButton(onClick = { s = s.copy(fusionVoxelMm = preset) }, modifier = Modifier.weight(1f)) {
                                        Text("${preset}mm")
                                    }
                                }
                            }
                        }
                        SettingsNumber("Fusion voxel (mm)", s.fusionVoxelMm) { v ->
                            s = s.copy(fusionVoxelMm = v.coerceIn(0.4f, 6.0f))
                        }
                    }
                    if (showSplat) {
                        Text("Cross3DGS training (Vulkan)", style = MaterialTheme.typography.titleSmall)
                        SettingsNumber("Steps", s.trainSteps.toFloat()) { v -> s = s.copy(trainSteps = v.toInt().coerceIn(100, 100000)) }
                        SettingsNumber("Max splats", s.maxSplats.toFloat()) { v -> s = s.copy(maxSplats = v.toInt().coerceIn(1000, 2_000_000)) }
                        SettingsNumber("Max resolution", s.maxResolution.toFloat()) { v -> s = s.copy(maxResolution = v.toInt().coerceIn(128, 2048)) }
                        SettingsNumber("SH degree (0-3)", s.shDegree.toFloat()) { v -> s = s.copy(shDegree = v.toInt().coerceIn(0, 3)) }
                        SettingsToggle("Use U2Net masks (black bg)", s.useMasks) { v -> s = s.copy(useMasks = v) }
                        SettingsToggle("MCMC densification", s.densityStrategy != "fixed") { v ->
                            s = s.copy(densityStrategy = if (v) "mcmc" else "fixed")
                        }
                        SettingsNumber("SSIM weight", s.ssimWeight) { v -> s = s.copy(ssimWeight = v.coerceIn(0f, 1f)) }
                        SettingsNumber("MCMC clone offset", s.mcmcCloneOffset) { v -> s = s.copy(mcmcCloneOffset = v.coerceIn(0.05f, 2f)) }
                        SettingsNumber("MCMC grad sampling", s.mcmcGradientSampling) { v -> s = s.copy(mcmcGradientSampling = v.coerceIn(0.1f, 5f)) }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { onSave(s) }) { Text("Save") } },
            dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        )
    }

    @Composable
    private fun OutlinedText(
        text: String,
        style: TextStyle = MaterialTheme.typography.bodyMedium,
        color: Color = Color.White,
    ) {
        Text(
            text = text,
            style = style.copy(shadow = Shadow(color = Color.Black, offset = Offset(0f, 0f), blurRadius = 6f)),
            color = color,
        )
    }

    @Composable
    private fun SettingsNumber(label: String, value: Float, onChange: (Float) -> Unit) {
        val initial = if (value == value.toInt().toFloat()) value.toInt().toString() else value.toString()
        var textValue by remember(value) { mutableStateOf(initial) }
        OutlinedTextField(
            value = textValue,
            onValueChange = { input ->
                textValue = input
                input.toFloatOrNull()?.let(onChange)
            },
            label = { Text(label) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
    }

    @Composable
    private fun SettingsToggle(label: String, value: Boolean, onChange: (Boolean) -> Unit) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, modifier = Modifier.weight(1f))
            Switch(checked = value, onCheckedChange = onChange)
        }
    }

    @Composable
    private fun MaskPromptScreen(
        image: ImageBitmap?,
        points: List<Pair<Float, Float>>,
        negatives: List<Pair<Float, Float>>,
        previewBitmap: Bitmap?,
        onTap: (Pair<Float, Float>) -> Unit,
        onLongPress: (Pair<Float, Float>) -> Unit,
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black),
        ) {
            val boxWidth = constraints.maxWidth.toFloat()
            val boxHeight = constraints.maxHeight.toFloat()
            if (image == null) {
                Text("Loading keyframe…", color = Color.White, modifier = Modifier.align(Alignment.Center))
            } else {
                val scale = minOf(boxWidth / image.width, boxHeight / image.height)
                val displayWidth = image.width * scale
                val displayHeight = image.height * scale
                val offsetX = (boxWidth - displayWidth) / 2f
                val offsetY = (boxHeight - displayHeight) / 2f
                Image(
                    bitmap = image,
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Fit,
                )
                if (previewBitmap != null) {
                    Image(
                        bitmap = previewBitmap.asImageBitmap(),
                        contentDescription = "Mask preview",
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Fit,
                    )
                }
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(Unit) {
                            detectTapGestures(
                                onTap = { tap ->
                                    onTap(
                                        ((tap.x - offsetX) / displayWidth).coerceIn(0f, 1f) to
                                            ((tap.y - offsetY) / displayHeight).coerceIn(0f, 1f),
                                    )
                                },
                                onLongPress = { tap ->
                                    onLongPress(
                                        ((tap.x - offsetX) / displayWidth).coerceIn(0f, 1f) to
                                            ((tap.y - offsetY) / displayHeight).coerceIn(0f, 1f),
                                    )
                                },
                            )
                        },
                )
                Canvas(modifier = Modifier.fillMaxSize()) {
                    for (pt in points) {
                        val c = Offset(offsetX + pt.first * displayWidth, offsetY + pt.second * displayHeight)
                        drawCircle(Color(0xFF00E676), radius = 14f, center = c)
                        drawCircle(Color.White, radius = 6f, center = c)
                    }
                    for (pt in negatives) {
                        val c = Offset(offsetX + pt.first * displayWidth, offsetY + pt.second * displayHeight)
                        drawCircle(Color(0xFFFF5252), radius = 14f, center = c)
                        drawContext.canvas.nativeCanvas.drawText(
                            "-",
                            c.x - 8f,
                            c.y + 12f,
                            android.graphics.Paint().apply {
                                color = android.graphics.Color.WHITE
                                textSize = 42f
                                isAntiAlias = true
                            },
                        )
                    }
                }
                Text(
                    "Press Auto mask first, then tap parts to adjust",
                    color = Color.White,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 18.dp),
                )
            }
        }
    }

    companion object {
        const val EXTRA_EASYSCAN_SESSION = "com.tomppi.splatproto.EASYSCAN_SESSION"
        const val EXTRA_SCAN_DIR = "com.tomppi.splatproto.SCAN_DIR"
        const val EXTRA_ACTION = "com.tomppi.splatproto.ACTION"
        const val EXTRA_SPLAT_ONLY = "com.tomppi.splatproto.SPLAT_ONLY"
        const val EXTRA_MARKER_SIZE_MM = "com.tomppi.splatproto.MARKER_SIZE_MM"
        const val EXTRA_IMPORT_STL_PATH = "com.tomppi.enderslicer.IMPORT_STL_PATH"

        const val ACTION_REDO = "redo"
        const val ACTION_FUSE_TRAIN = "fuse_train"
        const val ACTION_FUSE = "fuse"
        const val ACTION_TRAIN = "train"
        const val ACTION_EXPORT_PC = "export_pc"
    }
}
