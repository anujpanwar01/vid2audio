package com.example.vid2audio.data

import android.net.Uri

enum class JobStatus { QUEUED, CONVERTING, COMPLETE, FAILED }

enum class ProcessingMode(val outputFolder: String) {
    AUDIO("Music/Vid2Audio"),
    VIDEO("Movies/Vid2Audio"),
    SPLIT("Movies/Vid2Audio/Split"),
}

data class VideoJob(
    val id: String,
    val source: Uri,
    val displayName: String,
    val results: Map<ProcessingMode, JobResult> = emptyMap(),
) {
    fun result(mode: ProcessingMode): JobResult = results[mode] ?: JobResult()
}

data class JobResult(
    val status: JobStatus = JobStatus.QUEUED,
    val progress: Float = 0f,
    val output: Uri? = null,
    val error: String? = null,
    val compressionSizes: CompressionSizes? = null,
    val splitParts: Int? = null,
)

data class CompressionSizes(val originalBytes: Long?, val compressedBytes: Long)
