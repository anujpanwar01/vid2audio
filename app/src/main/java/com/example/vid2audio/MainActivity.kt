package com.example.vid2audio

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.text.format.DateFormat
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Audiotrack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Merge
import androidx.compose.material.icons.filled.Movie
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.vid2audio.data.CompressionSizes
import com.example.vid2audio.data.HistoryEntry
import com.example.vid2audio.data.JobStatus
import com.example.vid2audio.data.ProcessingMode
import com.example.vid2audio.data.VideoJob
import com.example.vid2audio.ui.theme.Vid2AudioTheme
import java.util.Date
import java.text.NumberFormat

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { Vid2AudioTheme { Vid2AudioApp() } }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun Vid2AudioApp(viewModel: MainViewModel = viewModel()) {
    val state by viewModel.state.collectAsState()
    var showHistory by rememberSaveable { mutableStateOf(false) }
    BackHandler(enabled = showHistory) { showHistory = false }
    val snackbar = remember { SnackbarHostState() }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val selection = result.data
            val uris = buildList {
                selection?.data?.let { add(it) }
                selection?.clipData?.let { clips ->
                    for (index in 0 until clips.itemCount) {
                        clips.getItemAt(index).uri?.let { add(it) }
                    }
                }
            }
            viewModel.addVideos(uris)
        }
    }
    LaunchedEffect(state.message) {
        state.message?.let {
            snackbar.showSnackbar(it)
            viewModel.dismissMessage()
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text(if (showHistory) "History" else "Vid2Audio", fontWeight = FontWeight.Bold) },
                actions = {
                    TextButton(onClick = { showHistory = !showHistory }) {
                        Text(if (showHistory) "Queue" else "History")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
            )
        },
    ) { padding ->
        if (showHistory) {
            HistoryScreen(
                entries = state.history,
                loading = state.historyLoading,
                warning = state.historyWarning,
                modifier = Modifier.fillMaxSize().padding(padding),
            )
            return@Scaffold
        }

        Column(
            modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 20.dp),
        ) {
            val idle = !state.isConverting && !state.isMerging
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = state.mode == ProcessingMode.AUDIO,
                    onClick = { viewModel.selectMode(ProcessingMode.AUDIO) },
                    enabled = idle,
                    label = { Text("Extract audio") },
                )
                FilterChip(
                    selected = state.mode == ProcessingMode.VIDEO,
                    onClick = { viewModel.selectMode(ProcessingMode.VIDEO) },
                    enabled = idle,
                    label = { Text("Compress video") },
                )
                FilterChip(
                    selected = state.mode == ProcessingMode.SPLIT,
                    onClick = { viewModel.selectMode(ProcessingMode.SPLIT) },
                    enabled = idle,
                    label = { Text("Split video") },
                )
            }
            IntroCard(
                count = state.jobs.size,
                enabled = idle,
                onSelect = {
                    picker.launch(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "video/*"
                        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                        putExtra(Intent.EXTRA_LOCAL_ONLY, true)
                    })
                },
            )
            if (state.mode == ProcessingMode.SPLIT) {
                OutlinedTextField(
                    value = state.splitCount,
                    onValueChange = viewModel::setSplitCount,
                    enabled = idle,
                    label = { Text("Number of parts") },
                    supportingText = { Text("2–30 parts of approximately equal length per video") },
                    isError = state.validSplitCount == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                )
            }
            Spacer(Modifier.height(18.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("Video queue", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                if (state.jobs.isNotEmpty() && idle) {
                    IconButton(onClick = viewModel::clearFinished) { Icon(Icons.Default.Close, "Clear queue") }
                }
            }
            if (state.jobs.isEmpty()) {
                EmptyQueue(Modifier.weight(1f))
            } else {
                LazyColumn(
                    modifier = Modifier.weight(1f),
                    contentPadding = PaddingValues(vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(state.jobs, key = { it.id }) { job ->
                        JobCard(job, state.mode, canRemove = idle, onRemove = { viewModel.remove(job.id) })
                    }
                }
            }
            ActionPanel(
                mode = state.mode,
                hasJobs = state.hasPendingJobs,
                completedCount = state.completedOutputs.size,
                converting = state.isConverting,
                merging = state.isMerging,
                mergeProgress = state.mergeProgress,
                onConvert = viewModel::convertAll,
                onCancel = viewModel::cancelConversion,
                onMerge = viewModel::mergeCompleted,
            )
        }
    }
}

@Composable
private fun HistoryScreen(
    entries: List<HistoryEntry>,
    loading: Boolean,
    warning: String?,
    modifier: Modifier,
) {
    if (loading) {
        Box(modifier, contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }
    val context = LocalContext.current
    val dateFormat = remember(context) { DateFormat.getMediumDateFormat(context) }
    val timeFormat = remember(context) { DateFormat.getTimeFormat(context) }
    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (warning != null) {
            item { Text(warning, color = MaterialTheme.colorScheme.error) }
        }
        if (entries.isEmpty() && warning == null) {
            item { Text("Completed compressions, splits, and audio extractions will appear here.") }
        }
        items(entries, key = { it.id }) { entry ->
            val date = Date(entry.completedAt)
            Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp)) {
                Row(
                    modifier = Modifier.padding(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        if (entry.mode == ProcessingMode.AUDIO) Icons.Default.Audiotrack else Icons.Default.Movie,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(entry.sourceName, fontWeight = FontWeight.Medium)
                        Text(
                            when (entry.mode) {
                                ProcessingMode.AUDIO -> "Audio extracted · M4A"
                                ProcessingMode.VIDEO -> "Video compressed · MP4"
                                ProcessingMode.SPLIT -> "Video part · MP4"
                            },
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Text(
                            "Saved to ${entry.outputLocation ?: entry.mode.outputFolder}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        if (entry.mode == ProcessingMode.VIDEO) {
                            val sizes = entry.compressionSizes
                            if (sizes == null) {
                                Text("Compression sizes weren’t recorded", style = MaterialTheme.typography.bodySmall)
                            } else {
                                CompressionSizeText(sizes)
                            }
                        }
                        Text(
                            "${dateFormat.format(date)} · ${timeFormat.format(date)}",
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun IntroCard(count: Int, enabled: Boolean, onSelect: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
        shape = RoundedCornerShape(24.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(Modifier.padding(20.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(54.dp).background(MaterialTheme.colorScheme.primary, RoundedCornerShape(18.dp)),
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Default.Audiotrack, null, tint = Color.White, modifier = Modifier.size(30.dp)) }
            Column(Modifier.weight(1f).padding(horizontal = 16.dp)) {
                Text("Choose your videos", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                Text(if (count == 0) "Select several files at once" else "$count video${if (count == 1) "" else "s"} selected")
            }
            FilledTonalButton(onClick = onSelect, enabled = enabled) {
                Icon(Icons.Default.Add, null)
                Text(" Add")
            }
        }
    }
}

@Composable
private fun JobCard(job: VideoJob, mode: ProcessingMode, canRemove: Boolean, onRemove: () -> Unit) {
    val result = job.result(mode)
    Card(shape = RoundedCornerShape(18.dp), elevation = CardDefaults.cardElevation(1.dp)) {
        Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(44.dp).background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(13.dp)),
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Default.Movie, null, tint = MaterialTheme.colorScheme.primary) }
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text(job.displayName, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(5.dp))
                when (result.status) {
                    JobStatus.QUEUED -> Text("Ready", style = MaterialTheme.typography.bodySmall)
                    JobStatus.CONVERTING -> {
                        LinearProgressIndicator(progress = { result.progress }, modifier = Modifier.fillMaxWidth())
                        Text("${(result.progress * 100).toInt()}%", style = MaterialTheme.typography.labelSmall)
                    }
                    JobStatus.COMPLETE -> {
                        StatusText(
                            when (mode) {
                                ProcessingMode.AUDIO -> "Saved as M4A"
                                ProcessingMode.VIDEO -> "Saved as MP4"
                                ProcessingMode.SPLIT -> "Saved ${result.splitParts} MP4 parts"
                            },
                            Icons.Default.CheckCircle,
                            MaterialTheme.colorScheme.primary,
                        )
                        result.compressionSizes?.let { CompressionSizeText(it) }
                    }
                    JobStatus.FAILED -> StatusText(result.error ?: "Failed", Icons.Default.Error, MaterialTheme.colorScheme.error)
                }
            }
            if (canRemove) IconButton(onClick = onRemove) { Icon(Icons.Default.Close, "Remove") }
            else if (result.status == JobStatus.CONVERTING) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
        }
    }
}

@Composable
private fun CompressionSizeText(sizes: CompressionSizes) {
    val context = LocalContext.current
    val before = sizes.originalBytes?.let { Formatter.formatFileSize(context, it) } ?: "size unavailable"
    val after = Formatter.formatFileSize(context, sizes.compressedBytes)
    val reduction = sizes.originalBytes?.takeIf { it > sizes.compressedBytes }?.let {
        NumberFormat.getPercentInstance().apply { maximumFractionDigits = 1 }
            .format((it - sizes.compressedBytes).toDouble() / it)
    }
    Text(
        "Before $before → After $after" + (reduction?.let { " · $it smaller" } ?: ""),
        style = MaterialTheme.typography.bodySmall,
    )
}

@Composable
private fun StatusText(text: String, icon: androidx.compose.ui.graphics.vector.ImageVector, color: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = color, modifier = Modifier.size(15.dp))
        Text(" $text", color = color, style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun EmptyQueue(modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(Icons.Default.Movie, null, modifier = Modifier.size(54.dp), tint = MaterialTheme.colorScheme.secondary)
        Spacer(Modifier.height(12.dp))
        Text("No videos yet", style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun ActionPanel(
    mode: ProcessingMode,
    hasJobs: Boolean,
    completedCount: Int,
    converting: Boolean,
    merging: Boolean,
    mergeProgress: Float,
    onConvert: () -> Unit,
    onCancel: () -> Unit,
    onMerge: () -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (merging) {
            LinearProgressIndicator(progress = { mergeProgress }, modifier = Modifier.fillMaxWidth())
            Text("Merging audio… ${(mergeProgress * 100).toInt()}%", style = MaterialTheme.typography.bodySmall)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
                onClick = if (converting) onCancel else onConvert,
                enabled = (hasJobs || converting) && !merging,
                modifier = Modifier.weight(1f).height(52.dp),
            ) {
                Text(if (converting) "Cancel" else when (mode) {
                    ProcessingMode.AUDIO -> "Extract audio"
                    ProcessingMode.VIDEO -> "Compress all"
                    ProcessingMode.SPLIT -> "Split videos"
                })
            }
            if (mode == ProcessingMode.AUDIO) FilledTonalButton(
                onClick = onMerge,
                enabled = completedCount >= 2 && !converting && !merging,
                modifier = Modifier.weight(1f).height(52.dp),
            ) {
                Icon(Icons.Default.Merge, null)
                Text(" Merge ($completedCount)")
            }
        }
    }
}
