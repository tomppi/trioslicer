package com.tomppi.enderslicer.splat

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.rawmechatronics.easyscanner.ScanLibrary
import com.rawmechatronics.easyscanner.ScanViewActivity
import com.tomppi.enderslicer.easyscan.LaserCloudViewerActivity
import com.tomppi.splatproto.PipelineActivity
import com.tomppi.splatproto.PipelineSettings
import com.tomppi.splatproto.Scan
import com.tomppi.splatproto.ScanKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Unified library for Gaussian Splats, laser point clouds, live meshes, STL conversion,
 * and in-place scan sessions (Redo / Mask, Fuse & Mesh, Train Splat, Pipeline Settings).
 */
class SplatLibraryActivity : ComponentActivity() {

    private enum class Tab { FILES, SESSIONS }

    private data class SessionCardItem(
        val id: String,
        val dir: File,
        val isRawCapture: Boolean,
        val badge: String,
        val kind: ScanKind?,
        val frames: Int,
        val masks: Int,
        val reconstructed: Boolean,
        val stlFile: File?,
        val cloudFile: File?,
        val bytes: Long,
        val modifiedMs: Long,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var activeTab by mutableStateOf(Tab.FILES)
    private var entries by mutableStateOf<List<SplatLibrary.Entry>>(emptyList())
    private var sessions by mutableStateOf<List<SessionCardItem>>(emptyList())
    private var statusBanner by mutableStateOf<String?>(null)
    private var deleteTarget by mutableStateOf<SplatLibrary.Entry?>(null)
    private var deleteSessionTarget by mutableStateOf<SessionCardItem?>(null)
    private var showPipelineSettings by mutableStateOf(false)
    private var pipelineSettings by mutableStateOf(PipelineSettings())
    private var meshTarget by mutableStateOf<SplatLibrary.Entry?>(null)
    private var meshDetail by mutableStateOf(PointCloudToMeshConverter.DetailPreset.MEDIUM)
    private var meshCleanFloaters by mutableStateOf(true)
    private var meshing by mutableStateOf(false)
    private var meshProgress by mutableFloatStateOf(0f)
    private var meshStep by mutableStateOf("")
    private var meshResult by mutableStateOf<PointCloudToMeshConverter.Result?>(null)
    private var meshError by mutableStateOf<String?>(null)

    private val importLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        val name = queryDisplayName(uri)
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { SplatLibrary.import(this@SplatLibraryActivity, uri, name) }
            }
            result.onSuccess { file ->
                statusBanner = "Imported ${file.name}"
                reload()
            }.onFailure { err ->
                Toast.makeText(this@SplatLibraryActivity, err.message ?: "Import failed", Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        pipelineSettings = PipelineSettings.load(this)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                LibraryScreen()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        pipelineSettings = PipelineSettings.load(this)
        reload()
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    private fun reload() {
        scope.launch {
            val (loadedFiles, loadedSessions) = withContext(Dispatchers.IO) {
                SplatLibrary.listEntries(this@SplatLibraryActivity) to loadSessionCards()
            }
            entries = loadedFiles
            sessions = loadedSessions
        }
    }

    private fun loadSessionCards(): List<SessionCardItem> {
        val out = ArrayList<SessionCardItem>()

        // 1. Imported / processed scan sessions in files/scans/<id>/
        val scansDir = File(filesDir, "scans")
        if (scansDir.isDirectory) {
            scansDir.listFiles { f -> f.isDirectory }?.forEach { d ->
                val scan = Scan(d)
                val frames = File(d, "images").listFiles { f -> f.isFile && f.name.endsWith(".jpg", true) }?.size ?: 0
                val hasLaser = scan.hasLaserData()
                if (frames == 0 && !hasLaser) return@forEach
                val kind = scan.kind()
                val masks = File(d, "masks").listFiles { f -> f.isFile && f.name.endsWith(".png", true) }?.size ?: 0
                val reconstructed = File(d, "sparse/0/images.txt").isFile
                val exportsDir = File(d, "exports")
                val stl = File(exportsDir, "fused-mesh.stl").takeIf { it.isFile && it.length() > 84L }
                    ?: File(exportsDir, "laser-only.stl").takeIf { it.isFile && it.length() > 84L }
                val allFiles = d.walkTopDown().filter { it.isFile }.toList()
                val latestMod = maxOf(d.lastModified(), allFiles.maxOfOrNull { it.lastModified() } ?: 0L)
                out += SessionCardItem(
                    id = d.name,
                    dir = d,
                    isRawCapture = false,
                    badge = kind.badge,
                    kind = kind,
                    frames = frames,
                    masks = masks,
                    reconstructed = reconstructed,
                    stlFile = stl,
                    cloudFile = null,
                    bytes = allFiles.sumOf { it.length() },
                    modifiedMs = latestMod,
                )
            }
        }

        // 2. Raw EasyScanner capture sessions in externalFilesDir/sessions/<id>/
        val sessionsRoot = getExternalFilesDir(null)?.let { File(it, "sessions") }
        if (sessionsRoot != null && sessionsRoot.isDirectory) {
            sessionsRoot.listFiles { f -> f.isDirectory }?.forEach { d ->
                val hasSplat = File(d, "splat_session.json").isFile
                val hasLaser = File(d, "frames.csv").isFile
                val hasLegacy = File(d, "session.json").isFile
                if (!hasSplat && !hasLaser && !hasLegacy) return@forEach
                val photos = ScanLibrary.photos(d)
                val cloud = ScanLibrary.cloudOf(d)
                val allFiles = d.walkTopDown().filter { it.isFile }.toList()
                val latestMod = maxOf(d.lastModified(), allFiles.maxOfOrNull { it.lastModified() } ?: 0L)
                val badge = when {
                    hasSplat && hasLaser -> "Raw HD Fusion"
                    hasSplat -> "Raw Splat"
                    hasLaser -> "Raw Laser/Fusion"
                    else -> "Raw Capture"
                }
                out += SessionCardItem(
                    id = d.name,
                    dir = d,
                    isRawCapture = true,
                    badge = badge,
                    kind = null,
                    frames = photos.size,
                    masks = 0,
                    reconstructed = false,
                    stlFile = null,
                    cloudFile = cloud,
                    bytes = allFiles.sumOf { it.length() },
                    modifiedMs = latestMod,
                )
            }
        }

        out.sortWith(compareByDescending<SessionCardItem> { it.modifiedMs }.thenByDescending { it.id })
        return out
    }

    private fun queryDisplayName(uri: Uri): String? =
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        } ?: uri.lastPathSegment

    private fun openAholo(entry: SplatLibrary.Entry, startCrop: Boolean = false) {
        startActivity(
            Intent(this, SplatViewerActivity::class.java)
                .putExtra(SplatViewerActivity.EXTRA_PATH, entry.file.absolutePath)
                .putExtra(SplatViewerActivity.EXTRA_TITLE, entry.displayName)
                .putExtra(SplatViewerActivity.EXTRA_START_CROP, startCrop),
        )
    }

    private fun openCloudView(entry: SplatLibrary.Entry) {
        startActivity(
            Intent(this, LaserCloudViewerActivity::class.java)
                .putExtra(LaserCloudViewerActivity.EXTRA_PATH, entry.file.absolutePath)
                .putExtra(LaserCloudViewerActivity.EXTRA_TITLE, entry.displayName),
        )
    }

    private fun launchSessionAction(session: SessionCardItem, action: String) {
        val intent = if (session.isRawCapture) {
            Intent(this, PipelineActivity::class.java)
                .putExtra(PipelineActivity.EXTRA_EASYSCAN_SESSION, session.dir.absolutePath)
        } else {
            Intent(this, PipelineActivity::class.java)
                .putExtra(PipelineActivity.EXTRA_SCAN_DIR, session.dir.absolutePath)
                .putExtra(PipelineActivity.EXTRA_ACTION, action)
        }
        startActivity(intent)
    }

    private fun openRawSessionViewer(session: SessionCardItem) {
        startActivity(
            Intent(this, ScanViewActivity::class.java).apply {
                putExtra(ScanViewActivity.EXTRA_NAME, session.id)
                putExtra(ScanViewActivity.EXTRA_DIR, session.dir.absolutePath)
                session.cloudFile?.let { putExtra(ScanViewActivity.EXTRA_CLOUD, it.absolutePath) }
            },
        )
    }

    private fun saveAndShareFile(file: File, mimeType: String, chooserTitle: String) {
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching { StlExport.copyToDownloads(this@SplatLibraryActivity, file, mimeType) }
            }
            saved.onSuccess { out ->
                statusBanner = "Saved to Download/${out.relativePath}"
                Toast.makeText(this@SplatLibraryActivity, "Saved to Download/${out.relativePath}", Toast.LENGTH_SHORT).show()
                runCatching { StlExport.launchShare(this@SplatLibraryActivity, out.uri, mimeType, chooserTitle) }
            }.onFailure { err ->
                Toast.makeText(
                    this@SplatLibraryActivity,
                    "Save failed: ${err.message ?: err.javaClass.simpleName}",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    private fun runMeshConversion(entry: SplatLibrary.Entry) {
        meshing = true
        meshProgress = 0.04f
        meshStep = "Starting mesh conversion…"
        meshResult = null
        meshError = null
        val opts = PointCloudToMeshConverter.Options(
            detail = meshDetail,
            cleanFloaters = meshCleanFloaters,
        )
        scope.launch {
            val res = withContext(Dispatchers.Default) {
                runCatching {
                    PointCloudToMeshConverter.convert(
                        context = this@SplatLibraryActivity,
                        source = entry.file,
                        displayName = entry.displayName,
                        options = opts,
                        onProgress = { frac, msg ->
                            runOnUiThread {
                                meshProgress = frac
                                meshStep = msg
                            }
                        },
                    )
                }
            }
            meshing = false
            res.onSuccess { out ->
                meshResult = out
                meshProgress = 1f
                meshStep = "Mesh ready"
            }.onFailure { err ->
                meshError = err.message ?: err.javaClass.simpleName
            }
        }
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun LibraryScreen() {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(ComposeColor(0xFF101318))
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 14.dp, vertical = 10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = "Scans & Splats",
                    style = MaterialTheme.typography.titleLarge,
                    color = ComposeColor.White,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { showPipelineSettings = true }) { Text("Settings") }
                TextButton(onClick = { finish() }) { Text("Close") }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 6.dp),
            ) {
                if (activeTab == Tab.FILES) {
                    Button(onClick = { activeTab = Tab.FILES }) { Text("Files (${entries.size})") }
                    OutlinedButton(onClick = { activeTab = Tab.SESSIONS }) { Text("Sessions (${sessions.size})") }
                } else {
                    OutlinedButton(onClick = { activeTab = Tab.FILES }) { Text("Files (${entries.size})") }
                    Button(onClick = { activeTab = Tab.SESSIONS }) { Text("Sessions (${sessions.size})") }
                }
                OutlinedButton(onClick = { importLauncher.launch(arrayOf("*/*")) }) {
                    Text("Import PLY/Splat")
                }
            }

            statusBanner?.let { msg ->
                Surface(
                    color = ComposeColor(0xFF1C2836),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp),
                ) {
                    Text(
                        text = msg,
                        color = ComposeColor(0xFFB8E1FF),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    )
                }
            }

            when (activeTab) {
                Tab.FILES -> {
                    if (entries.isEmpty()) {
                        EmptyState(
                            title = "No splats or point clouds yet.",
                            body = "Capture a Laser, Fusion, Live Mesh, or Splat scan, train/fuse from the Sessions tab, or import a .ply / .splat / .sog file.",
                        )
                    } else {
                        LazyColumn(
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                        ) {
                            items(entries, key = { it.file.absolutePath }) { entry ->
                                EntryCard(entry)
                            }
                        }
                    }
                }
                Tab.SESSIONS -> {
                    if (sessions.isEmpty()) {
                        EmptyState(
                            title = "No captured sessions yet.",
                            body = "Record a Fusion, Splat, or Laser scan in EasyScanner and it will appear here to mask, reconstruct, fuse, or retrain.",
                        )
                    } else {
                        LazyColumn(
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                        ) {
                            items(sessions, key = { it.dir.absolutePath }) { session ->
                                SessionCard(session)
                            }
                        }
                    }
                }
            }
        }

        deleteTarget?.let { target ->
            AlertDialog(
                onDismissRequest = { deleteTarget = null },
                title = { Text("Delete file?") },
                text = { Text("Delete ${target.displayName} from app storage?") },
                confirmButton = {
                    TextButton(onClick = {
                        SplatLibrary.delete(this@SplatLibraryActivity, target.file)
                        deleteTarget = null
                        reload()
                    }) { Text("Delete") }
                },
                dismissButton = { TextButton(onClick = { deleteTarget = null }) { Text("Cancel") } },
            )
        }

        deleteSessionTarget?.let { target ->
            val mb = String.format(Locale.US, "%.0f MB", target.bytes / 1048576.0)
            AlertDialog(
                onDismissRequest = { deleteSessionTarget = null },
                title = { Text("Delete session?") },
                text = { Text("Delete ${target.id} ($mb) including its captured images, masks, and exports?") },
                confirmButton = {
                    TextButton(onClick = {
                        target.dir.deleteRecursively()
                        deleteSessionTarget = null
                        reload()
                    }) { Text("Delete") }
                },
                dismissButton = { TextButton(onClick = { deleteSessionTarget = null }) { Text("Cancel") } },
            )
        }

        if (showPipelineSettings) {
            PipelineSettingsDialog(
                current = pipelineSettings,
                onSave = { updated ->
                    pipelineSettings = updated
                    updated.save(this@SplatLibraryActivity)
                    showPipelineSettings = false
                    statusBanner = "Pipeline settings saved (${updated.fusionVoxelMm} mm voxel · ${updated.sfmDenseMaxSide}px dense)"
                },
                onDismiss = { showPipelineSettings = false },
            )
        }

        meshTarget?.let { target -> MeshDialog(target) }
    }

    @Composable
    private fun ColumnScopeEmptyHelper(title: String, body: String, modifier: Modifier) {
        Column(
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = modifier.padding(24.dp),
        ) {
            Text(text = title, style = MaterialTheme.typography.titleMedium, color = ComposeColor.White)
            Spacer(Modifier.height(6.dp))
            Text(text = body, style = MaterialTheme.typography.bodyMedium, color = ComposeColor(0xFFAAB4C2))
        }
    }

    @Composable
    private fun androidx.compose.foundation.layout.ColumnScope.EmptyState(title: String, body: String) {
        ColumnScopeEmptyHelper(title, body, Modifier.fillMaxWidth().weight(1f))
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun EntryCard(entry: SplatLibrary.Entry) {
        val ext = entry.file.extension.lowercase()
        val sizeMb = String.format(Locale.US, "%.1f MB", entry.file.length() / (1024.0 * 1024.0))
        val timeText = SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()).format(Date(entry.modifiedMs))
        Card(
            colors = CardDefaults.cardColors(containerColor = ComposeColor(0xFF1A1F28)),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = entry.displayName,
                        color = ComposeColor.White,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Surface(
                        color = ComposeColor(0xFF28384D),
                        shape = RoundedCornerShape(6.dp),
                        modifier = Modifier.padding(start = 8.dp),
                    ) {
                        Text(
                            text = entry.badge,
                            color = ComposeColor(0xFF9ED0FF),
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
                Text(
                    text = "$timeText · $sizeMb · ${ext.uppercase(Locale.US)}",
                    color = ComposeColor(0xFF9AA5B4),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 2.dp, bottom = 8.dp),
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Button(onClick = { openAholo(entry, startCrop = false) }) {
                        Text("3D View")
                    }
                    if (ext in setOf("ply", "splat")) {
                        OutlinedButton(onClick = { openAholo(entry, startCrop = true) }) {
                            Text("Crop Box")
                        }
                        OutlinedButton(onClick = { openCloudView(entry) }) {
                            Text("CloudView")
                        }
                    }
                    if (PointCloudToMeshConverter.canConvert(entry.file)) {
                        OutlinedButton(onClick = {
                            meshTarget = entry
                            meshResult = null
                            meshError = null
                            meshProgress = 0f
                            meshStep = ""
                        }) {
                            Text("Make STL")
                        }
                    }
                    TextButton(onClick = {
                        saveAndShareFile(entry.file, StlExport.PLY_MIME, "Share ${entry.displayName}")
                    }) {
                        Text("Save & Share")
                    }
                    if (entry.canDelete) {
                        TextButton(onClick = { deleteTarget = entry }) {
                            Text("Delete", color = ComposeColor(0xFFFF8A80))
                        }
                    }
                }
            }
        }
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun SessionCard(session: SessionCardItem) {
        val timeText = SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()).format(Date(session.modifiedMs))
        val sizeMb = String.format(Locale.US, "%.0f MB", session.bytes / 1048576.0)
        val summaryParts = ArrayList<String>(6).apply {
            add(timeText)
            if (session.frames > 0) add("${session.frames} photos")
            if (session.masks > 0) add("${session.masks} masks")
            if (!session.isRawCapture && session.kind != ScanKind.LASER_ONLY) {
                add(if (session.reconstructed) "reconstructed" else "not reconstructed")
            }
            add(sizeMb)
        }
        Card(
            colors = CardDefaults.cardColors(containerColor = ComposeColor(0xFF1A1F28)),
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = session.id,
                        color = ComposeColor.White,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Surface(
                        color = if (session.isRawCapture) ComposeColor(0xFF332D22) else ComposeColor(0xFF28384D),
                        shape = RoundedCornerShape(6.dp),
                        modifier = Modifier.padding(start = 8.dp),
                    ) {
                        Text(
                            text = session.badge,
                            color = if (session.isRawCapture) ComposeColor(0xFFFFD580) else ComposeColor(0xFF9ED0FF),
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
                Text(
                    text = summaryParts.joinToString(" · "),
                    color = ComposeColor(0xFF9AA5B4),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 2.dp, bottom = 8.dp),
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (session.isRawCapture) {
                        Button(onClick = { launchSessionAction(session, PipelineActivity.ACTION_REDO) }) {
                            Text("Import & Process")
                        }
                        if (session.cloudFile != null || session.frames > 0) {
                            OutlinedButton(onClick = { openRawSessionViewer(session) }) {
                                Text("View Raw")
                            }
                        }
                    } else {
                        if (session.kind == ScanKind.FUSED && session.reconstructed) {
                            Button(onClick = { launchSessionAction(session, PipelineActivity.ACTION_FUSE_TRAIN) }) {
                                Text("Fuse & Train")
                            }
                            OutlinedButton(onClick = { launchSessionAction(session, PipelineActivity.ACTION_REDO) }) {
                                Text("Redo / Mask")
                            }
                            OutlinedButton(onClick = { launchSessionAction(session, PipelineActivity.ACTION_FUSE) }) {
                                Text("Re-mesh STL")
                            }
                        } else if (session.kind == ScanKind.SPLAT_ONLY && session.reconstructed) {
                            Button(onClick = { launchSessionAction(session, PipelineActivity.ACTION_TRAIN) }) {
                                Text("Train Splat")
                            }
                            OutlinedButton(onClick = { launchSessionAction(session, PipelineActivity.ACTION_REDO) }) {
                                Text("Redo / Mask")
                            }
                        } else if (session.kind != ScanKind.LASER_ONLY) {
                            Button(onClick = { launchSessionAction(session, PipelineActivity.ACTION_REDO) }) {
                                Text("Redo / Mask")
                            }
                        }
                        session.stlFile?.let { stl ->
                            OutlinedButton(onClick = { sendStlToPlate(stl.absolutePath) }) {
                                Text("Send to Plate")
                            }
                        }
                        TextButton(onClick = { launchSessionAction(session, PipelineActivity.ACTION_EXPORT_PC) }) {
                            Text("Export PC")
                        }
                    }
                    TextButton(onClick = { deleteSessionTarget = session }) {
                        Text("Delete", color = ComposeColor(0xFFFF8A80))
                    }
                }
            }
        }
    }

    @Composable
    private fun PipelineSettingsDialog(
        current: PipelineSettings,
        onSave: (PipelineSettings) -> Unit,
        onDismiss: () -> Unit,
    ) {
        var s by remember { mutableStateOf(current) }
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Pipeline settings") },
            text = {
                Column(
                    modifier = Modifier
                        .heightIn(max = 520.dp)
                        .verticalScroll(rememberScrollState()),
                ) {
                    Text("Masking (U2Net NPU)", style = MaterialTheme.typography.titleSmall)
                    SettingsToggleRow("Flip TTA", s.maskTta) { s = s.copy(maskTta = it) }
                    SettingsToggleRow("Two-pass crop", s.maskTwoPass) { s = s.copy(maskTwoPass = it) }
                    SettingsNumberField("Mask threshold", s.maskThreshold) { s = s.copy(maskThreshold = it.coerceIn(0.2f, 0.9f)) }
                    Text("SfM & Dense MVS (Parallax)", style = MaterialTheme.typography.titleSmall)
                    SettingsNumberField("Feature side", s.sfmFeatureSide.toFloat()) { s = s.copy(sfmFeatureSide = it.toInt().coerceAtLeast(256)) }
                    SettingsNumberField("Max features", s.sfmMaxFeatures.toFloat()) { s = s.copy(sfmMaxFeatures = it.toInt().coerceAtLeast(100)) }
                    SettingsToggleRow("Dense stereo", s.sfmDense) { s = s.copy(sfmDense = it) }
                    SettingsNumberField("Dense side", s.sfmDenseMaxSide.toFloat()) { s = s.copy(sfmDenseMaxSide = it.toInt().coerceAtLeast(256)) }
                    SettingsNumberField("Dense images", s.sfmDenseMaxImages.toFloat()) { s = s.copy(sfmDenseMaxImages = it.toInt().coerceIn(1, 200)) }
                    SettingsNumberField("Marker (mm)", s.sfmMarkerMm) { s = s.copy(sfmMarkerMm = it) }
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
                    SettingsNumberField("Fusion voxel (mm)", s.fusionVoxelMm) { s = s.copy(fusionVoxelMm = it.coerceIn(0.4f, 6.0f)) }
                    Text("Cross3DGS training (Vulkan)", style = MaterialTheme.typography.titleSmall)
                    SettingsNumberField("Steps", s.trainSteps.toFloat()) { s = s.copy(trainSteps = it.toInt().coerceIn(100, 100000)) }
                    SettingsNumberField("Max splats", s.maxSplats.toFloat()) { s = s.copy(maxSplats = it.toInt().coerceIn(1000, 2_000_000)) }
                    SettingsNumberField("Max resolution", s.maxResolution.toFloat()) { s = s.copy(maxResolution = it.toInt().coerceIn(128, 2048)) }
                    SettingsNumberField("SH degree (0-3)", s.shDegree.toFloat()) { s = s.copy(shDegree = it.toInt().coerceIn(0, 3)) }
                    SettingsToggleRow("Use U2Net masks (black bg)", s.useMasks) { s = s.copy(useMasks = it) }
                    SettingsToggleRow("MCMC densification", s.densityStrategy != "fixed") {
                        s = s.copy(densityStrategy = if (it) "mcmc" else "fixed")
                    }
                }
            },
            confirmButton = { TextButton(onClick = { onSave(s) }) { Text("Save") } },
            dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
        )
    }

    @Composable
    private fun SettingsNumberField(label: String, value: Float, onChange: (Float) -> Unit) {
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
    private fun SettingsToggleRow(label: String, value: Boolean, onChange: (Boolean) -> Unit) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, modifier = Modifier.weight(1f))
            Switch(checked = value, onCheckedChange = onChange)
        }
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun MeshDialog(entry: SplatLibrary.Entry) {
        AlertDialog(
            onDismissRequest = { if (!meshing) meshTarget = null },
            title = { Text("Convert to STL Mesh") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = entry.displayName,
                        style = MaterialTheme.typography.bodyMedium,
                        color = ComposeColor(0xFFB7C2D0),
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PointCloudToMeshConverter.DetailPreset.entries.forEach { preset ->
                            FilterChip(
                                selected = meshDetail == preset,
                                onClick = { if (!meshing) meshDetail = preset },
                                label = { Text(preset.label) },
                            )
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = meshCleanFloaters,
                            onCheckedChange = { if (!meshing) meshCleanFloaters = it },
                        )
                        Text("Remove floaters & outliers")
                    }
                    if (meshing) {
                        LinearProgressIndicator(
                            progress = { meshProgress.coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(meshStep, style = MaterialTheme.typography.bodySmall)
                    }
                    meshError?.let { err ->
                        Text(err, color = ComposeColor(0xFFFF8A80), style = MaterialTheme.typography.bodySmall)
                    }
                    meshResult?.let { res ->
                        val dim = String.format(
                            Locale.US,
                            "%.1f × %.1f × %.1f mm",
                            res.sizeMm[0],
                            res.sizeMm[1],
                            res.sizeMm[2],
                        )
                        Text(
                            text = "${res.triangles} triangles · $dim\n${res.sourceNote}",
                            color = ComposeColor(0xFFA5F0B5),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            },
            confirmButton = {
                val done = meshResult
                if (done != null) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = {
                            saveAndShareFile(done.stlFile, StlExport.STL_MIME, "Share STL Mesh")
                            meshTarget = null
                        }) {
                            Text("Save & Share")
                        }
                        Button(onClick = {
                            sendStlToPlate(done.stlFile.absolutePath)
                            meshTarget = null
                        }) {
                            Text("Send to Plate")
                        }
                    }
                } else {
                    Button(
                        enabled = !meshing,
                        onClick = { runMeshConversion(entry) },
                    ) {
                        Text(if (meshing) "Meshing…" else "Convert")
                    }
                }
            },
            dismissButton = {
                if (!meshing) {
                    TextButton(onClick = { meshTarget = null }) { Text("Close") }
                }
            },
        )
    }

    private fun sendStlToPlate(stlPath: String) {
        val intent = Intent().setClassName(packageName, "com.tomppi.enderslicer.MainActivity")
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra("com.tomppi.enderslicer.IMPORT_STL_PATH", stlPath)
        runCatching {
            startActivity(intent)
            finish()
        }.onFailure { e ->
            statusBanner = "Could not open plate: ${e.message}"
        }
    }
}
