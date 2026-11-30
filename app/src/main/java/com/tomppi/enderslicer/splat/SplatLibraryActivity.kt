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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.rawmechatronics.easyscanner.LibraryActivity
import com.tomppi.enderslicer.easyscan.LaserCloudViewerActivity
import com.tomppi.splatproto.PipelineActivity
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
 * Standalone EasyScanner library for Gaussian Splats, laser point clouds, live meshes,
 * STL mesh conversion, and quick access to the Splat Pipeline and captured photo sessions.
 */
class SplatLibraryActivity : ComponentActivity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var entries by mutableStateOf<List<SplatLibrary.Entry>>(emptyList())
    private var statusBanner by mutableStateOf<String?>(null)
    private var deleteTarget by mutableStateOf<SplatLibrary.Entry?>(null)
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
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                LibraryScreen()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    private fun reload() {
        scope.launch {
            val loaded = withContext(Dispatchers.IO) { SplatLibrary.listEntries(this@SplatLibraryActivity) }
            entries = loaded
        }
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

    private fun saveAndShareFile(file: File, mimeType: String, chooserTitle: String) {
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching { StlExport.copyToDownloads(this@SplatLibraryActivity, file, mimeType) }
            }
            saved.onSuccess { out ->
                statusBanner = "Saved to Download/${out.relativePath}"
                Toast.makeText(
                    this@SplatLibraryActivity,
                    "Saved to Download/${out.relativePath}",
                    Toast.LENGTH_SHORT,
                ).show()
                runCatching {
                    StlExport.launchShare(this@SplatLibraryActivity, out.uri, mimeType, chooserTitle)
                }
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
                TextButton(onClick = { finish() }) { Text("Close") }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 6.dp),
            ) {
                Button(onClick = { startActivity(Intent(this@SplatLibraryActivity, PipelineActivity::class.java)) }) {
                    Text("Splat Pipeline")
                }
                OutlinedButton(
                    onClick = {
                        startActivity(
                            Intent(this@SplatLibraryActivity, PipelineActivity::class.java)
                                .putExtra(PipelineActivity.EXTRA_OPEN_SCANS, true),
                        )
                    },
                ) {
                    Text("Sessions")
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

            if (entries.isEmpty()) {
                Column(
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .padding(24.dp),
                ) {
                    Text(
                        text = "No splats or point clouds yet.",
                        style = MaterialTheme.typography.titleMedium,
                        color = ComposeColor.White,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "Capture a Laser, Fusion, Live Mesh, or Splat scan, train a Cross3DGS scene in Splat Pipeline, or import a .ply / .splat / .sog file.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = ComposeColor(0xFFAAB4C2),
                    )
                }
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
                dismissButton = {
                    TextButton(onClick = { deleteTarget = null }) { Text("Cancel") }
                },
            )
        }

        meshTarget?.let { target ->
            MeshDialog(target)
        }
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
