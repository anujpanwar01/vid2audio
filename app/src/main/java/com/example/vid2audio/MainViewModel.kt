package com.example.vid2audio

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.vid2audio.data.AudioProcessor
import com.example.vid2audio.data.CompressionSizes
import com.example.vid2audio.data.HistoryEntry
import com.example.vid2audio.data.HistoryStore
import com.example.vid2audio.data.JobResult
import com.example.vid2audio.data.JobStatus
import com.example.vid2audio.data.ProcessingMode
import com.example.vid2audio.data.VideoProcessor
import com.example.vid2audio.data.VideoJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID

data class AppUiState(
    val jobs: List<VideoJob> = emptyList(),
    val mode: ProcessingMode = ProcessingMode.AUDIO,
    val isConverting: Boolean = false,
    val isMerging: Boolean = false,
    val mergeProgress: Float = 0f,
    val message: String? = null,
    val history: List<HistoryEntry> = emptyList(),
    val historyLoading: Boolean = true,
    val historyWarning: String? = null,
    val splitCount: String = "2",
) {
    val completedOutputs: List<Uri> get() = jobs.mapNotNull { it.result(ProcessingMode.AUDIO).output }
    val validSplitCount: Int? get() = splitCount.toIntOrNull()?.takeIf { it in 2..30 }
    val hasPendingJobs: Boolean get() = (mode != ProcessingMode.SPLIT || validSplitCount != null) &&
        jobs.any { needsProcessing(it) }

    fun needsProcessing(job: VideoJob): Boolean {
        val result = job.result(mode)
        return result.status != JobStatus.COMPLETE ||
            (mode == ProcessingMode.SPLIT && result.splitParts != validSplitCount)
    }
}

class MainViewModel(application: Application) : AndroidViewModel(application) {
    private val processor = AudioProcessor(application)
    private val videoProcessor = VideoProcessor(application)
    private val historyStore = HistoryStore(application)
    private val _state = MutableStateFlow(AppUiState())
    val state = _state.asStateFlow()
    private var conversionJob: Job? = null

    init {
        viewModelScope.launch {
            try {
                val entries = historyStore.load()
                _state.update { it.copy(historyLoading = false, history = orderedHistory(it.history + entries)) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                _state.update { it.copy(historyLoading = false, historyWarning = "Some history could not be loaded.") }
            }
        }
    }

    fun selectMode(mode: ProcessingMode) {
        if (!_state.value.isConverting && !_state.value.isMerging) {
            _state.update { it.copy(mode = mode) }
        }
    }

    fun setSplitCount(count: String) {
        if (!_state.value.isConverting && count.length <= 2 && count.all { it in '0'..'9' }) {
            _state.update { it.copy(splitCount = count) }
        }
    }

    fun addVideos(uris: List<Uri>) {
        val existing = _state.value.jobs.map { it.source }.toSet()
        val additions = uris.distinct().filterNot(existing::contains).map { uri ->
            VideoJob(UUID.randomUUID().toString(), uri, displayName(uri))
        }
        _state.update { it.copy(jobs = it.jobs + additions, message = null) }
    }

    fun remove(id: String) {
        if (_state.value.isConverting) return
        _state.update { it.copy(jobs = it.jobs.filterNot { job -> job.id == id }) }
    }

    fun clearFinished() {
        if (_state.value.isConverting) return
        _state.update { it.copy(jobs = emptyList(), message = null) }
    }

    fun convertAll() {
        val snapshot = _state.value
        if (snapshot.isConverting || snapshot.isMerging || !snapshot.hasPendingJobs) return
        val mode = snapshot.mode
        val batch = snapshot.jobs.filter { snapshot.needsProcessing(it) }
        val parts = snapshot.validSplitCount
        _state.update { it.copy(isConverting = true, message = null) }
        batch.forEach { item -> updateJob(item.id, mode) { JobResult() } }
        conversionJob = viewModelScope.launch {
            val semaphore = Semaphore(when (mode) {
                ProcessingMode.AUDIO -> 3
                ProcessingMode.VIDEO -> 2
                ProcessingMode.SPLIT -> 1
            })
            try {
                val failures = batch.map { item ->
                    async {
                        semaphore.withPermit {
                            updateJob(item.id, mode) { it.copy(status = JobStatus.CONVERTING) }
                            val onProgress: (Float) -> Unit = { progress ->
                                updateJob(item.id, mode) { it.copy(progress = progress) }
                            }
                            try {
                                var sizes: CompressionSizes? = null
                                val outputs = when (mode) {
                                    ProcessingMode.AUDIO -> listOf(
                                        processor.extractAudio(item.source, item.displayName, onProgress)
                                    )
                                    ProcessingMode.VIDEO -> {
                                        val compression = videoProcessor.compress(item.source, item.displayName, onProgress)
                                        sizes = compression.sizes
                                        listOf(compression.output)
                                    }
                                    ProcessingMode.SPLIT -> videoProcessor.split(
                                        item.source, item.displayName, requireNotNull(parts), onProgress,
                                    )
                                }
                                updateJob(item.id, mode) {
                                    JobResult(
                                        JobStatus.COMPLETE, 1f, outputs.first(),
                                        compressionSizes = sizes,
                                        splitParts = outputs.size.takeIf { mode == ProcessingMode.SPLIT },
                                    )
                                }
                                withContext(NonCancellable) {
                                    outputs.forEach { recordHistory(item.displayName, mode, it, sizes) }
                                }
                                false
                            } catch (cancelled: CancellationException) {
                                updateJob(item.id, mode) { JobResult() }
                                throw cancelled
                            } catch (error: Exception) {
                                updateJob(item.id, mode) {
                                    JobResult(JobStatus.FAILED, error = error.message ?: "Processing failed")
                                }
                                true
                            }
                        }
                    }
                }.awaitAll().count { it }
                _state.update {
                    it.copy(message = if (failures == 0) "Saved to ${mode.outputFolder}"
                    else "Finished with $failures failed file${if (failures == 1) "" else "s"}")
                }
            } catch (cancelled: CancellationException) {
                _state.update { it.copy(message = "Batch cancelled") }
                throw cancelled
            } finally {
                _state.update { it.copy(isConverting = false) }
            }
        }
    }

    fun cancelConversion() {
        conversionJob?.cancel()
    }

    fun mergeCompleted() {
        val inputs = _state.value.completedOutputs
        if (inputs.size < 2 || _state.value.isMerging || _state.value.isConverting) return
        viewModelScope.launch {
            _state.update { it.copy(isMerging = true, mergeProgress = 0f, message = null) }
            val timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"))
            runCatching {
                processor.mergeAudio(inputs, "Merged_$timestamp") { progress ->
                    _state.update { it.copy(mergeProgress = progress) }
                }
            }.onSuccess {
                _state.update { state ->
                    state.copy(isMerging = false, mergeProgress = 1f, message = "Merged audio saved to Music/Vid2Audio")
                }
            }.onFailure { error ->
                _state.update { state ->
                    state.copy(isMerging = false, message = error.message ?: "Merge failed")
                }
            }
        }
    }

    fun dismissMessage() = _state.update { it.copy(message = null) }

    private suspend fun recordHistory(sourceName: String, mode: ProcessingMode, output: Uri, sizes: CompressionSizes?) {
        try {
            val entry = historyStore.record(sourceName, mode, output, sizes)
            _state.update { it.copy(history = orderedHistory(it.history + entry)) }
        } catch (_: Exception) {
            _state.update { it.copy(historyWarning = "Some completed files could not be added to history.") }
        }
    }

    private fun orderedHistory(entries: List<HistoryEntry>): List<HistoryEntry> =
        entries.distinctBy { it.id }
            .sortedWith(compareByDescending<HistoryEntry> { it.completedAt }.thenByDescending { it.id })

    private fun updateJob(id: String, mode: ProcessingMode, transform: (JobResult) -> JobResult) {
        _state.update { state ->
            state.copy(jobs = state.jobs.map { job ->
                if (job.id == id) job.copy(results = job.results + (mode to transform(job.result(mode))))
                else job
            })
        }
    }

    private fun displayName(uri: Uri): String {
        val resolver = getApplication<Application>().contentResolver
        return resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        } ?: "Video_${_state.value.jobs.size + 1}.mp4"
    }

}
