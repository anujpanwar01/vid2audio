package com.example.vid2audio.data

import android.content.ContentValues
import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import kotlin.coroutines.coroutineContext

@OptIn(UnstableApi::class)
class VideoProcessor(private val context: Context) {
    private val resolver = context.contentResolver

    data class Result(val output: Uri, val sizes: CompressionSizes)

    suspend fun compress(source: Uri, displayName: String, onProgress: (Float) -> Unit): Result {
        val temporary = File(context.cacheDir, "compress-${UUID.randomUUID()}.mp4")
        var output: Uri? = null
        try {
            val input = withContext(Dispatchers.IO) { inspect(source) }
            export(MediaItem.fromUri(source), input.bitrate, input.targetHeight, temporary, onProgress)
            return withContext(Dispatchers.IO) {
                val size = temporary.length()
                check(size > 0) { "The encoder produced an empty video" }
                if (input.size != null) {
                    require(size < input.size) { "This video is already smaller than the compressed copy" }
                }
                val uri = reserveOutput("${safeStem(displayName)}_compressed.mp4", ProcessingMode.VIDEO.outputFolder)
                output = uri
                saveOutput(temporary, uri)
                temporary.delete()
                Result(uri, CompressionSizes(input.size, size))
            }
        } catch (failure: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) {
                output?.let { uri -> runCatching { resolver.delete(uri, null, null) } }
                temporary.delete()
            }
            throw failure
        }
    }

    suspend fun split(source: Uri, displayName: String, parts: Int, onProgress: (Float) -> Unit): List<Uri> {
        val outputs = mutableListOf<Uri>()
        val temporary = File(context.cacheDir, "split-${UUID.randomUUID()}.mp4")
        try {
            val (durationMs, bitrate) = withContext(Dispatchers.IO) {
                val metadata = MediaMetadataRetriever()
                try {
                    metadata.setDataSource(context, source)
                    val duration = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                        ?.toLongOrNull() ?: error("Could not read the video duration")
                    require(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes") {
                        "No supported video track found"
                    }
                    val sourceBitrate = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)
                        ?.toIntOrNull()?.takeIf { it > 0 } ?: 8_000_000
                    duration to sourceBitrate
                } finally {
                    metadata.release()
                }
            }
            require(parts in 2..30) { "Choose between 2 and 30 parts" }
            require(durationMs / parts >= 1000) { "Each part needs at least one second. Choose fewer parts." }
            repeat(parts) { index ->
                val clip = MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(durationMs * index / parts)
                    .apply {
                        if (index < parts - 1) setEndPositionMs(durationMs * (index + 1) / parts)
                    }
                    .build()
                val item = MediaItem.Builder().setUri(source).setClippingConfiguration(clip).build()
                export(item, bitrate, null, temporary) { onProgress((index + it) / parts) }
                withContext(Dispatchers.IO) {
                    check(temporary.length() > 0) { "The encoder produced an empty video" }
                    val part = (index + 1).toString().padStart(2, '0')
                    val uri = reserveOutput(
                        "${safeStem(displayName)}_part_${part}_of_${parts}.mp4",
                        ProcessingMode.SPLIT.outputFolder,
                    )
                    outputs.add(uri)
                    saveOutput(temporary, uri)
                    check(temporary.delete()) { "Unable to clear the temporary video" }
                }
                onProgress((index + 1f) / parts)
            }
            return outputs.toList()
        } catch (failure: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) {
                outputs.forEach { uri -> runCatching { resolver.delete(uri, null, null) } }
                temporary.delete()
            }
            throw failure
        }
    }

    private fun safeStem(name: String) = name.substringBeforeLast('.')
        .replace(Regex("""[\\/:\p{Cntrl}]"""), "_").take(100).ifBlank { "Video" }

    private fun reserveOutput(filename: String, folder: String): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, filename)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, folder)
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        return resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("Unable to create a video in Movies")
    }

    private suspend fun saveOutput(file: File, uri: Uri) {
        val destination = resolver.openOutputStream(uri) ?: error("Unable to open the output video")
        destination.use { stream ->
            file.inputStream().use { input ->
                val buffer = ByteArray(128 * 1024)
                while (true) {
                    coroutineContext.ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    stream.write(buffer, 0, count)
                }
            }
        }
        coroutineContext.ensureActive()
        val published = resolver.update(uri, ContentValues().apply {
            put(MediaStore.Video.Media.IS_PENDING, 0)
        }, null, null)
        check(published == 1) { "Unable to publish the video" }
    }

    private data class Input(val size: Long?, val targetHeight: Int?, val bitrate: Int)

    private fun inspect(source: Uri): Input {
        val metadata = MediaMetadataRetriever()
        try {
            metadata.setDataSource(context, source)
            fun int(key: Int) = metadata.extractMetadata(key)?.toIntOrNull() ?: 0
            val width = int(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
            val height = int(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
            require(width > 0 && height > 0) { "No supported video track found" }
            val rotated = int(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION) % 180 != 0
            val displayHeight = if (rotated) width else height
            val longestSide = maxOf(width, height)
            val targetHeight = if (longestSide > 1280) {
                ((displayHeight.toLong() * 1280 / longestSide).toInt() / 2 * 2).coerceAtLeast(2)
            } else null
            val sourceBitrate = int(MediaMetadataRetriever.METADATA_KEY_BITRATE)
            val bitrate = if (sourceBitrate > 0) {
                (sourceBitrate * 0.65).toInt().coerceIn(160_000, 2_000_000)
            } else 2_000_000
            val reportedSize = runCatching {
                resolver.query(source, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
                    if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null
                }
            }.getOrNull()?.takeIf { it > 0 }
            val size = reportedSize ?: runCatching {
                resolver.openAssetFileDescriptor(source, "r")?.use { it.length }
            }.getOrNull()?.takeIf { it > 0 }
            return Input(size, targetHeight, bitrate)
        } finally {
            metadata.release()
        }
    }

    private suspend fun export(mediaItem: MediaItem, bitrate: Int, targetHeight: Int?, file: File, onProgress: (Float) -> Unit) =
        withContext(Dispatchers.Main.immediate) {
            val finished = CompletableDeferred<Unit>()
            val encoder = DefaultEncoderFactory.Builder(context)
                .setRequestedVideoEncoderSettings(
                    VideoEncoderSettings.Builder().setBitrate(bitrate).build()
                )
                .build()
            val transformer = Transformer.Builder(context)
                .setEncoderFactory(encoder)
                .setVideoMimeType(MimeTypes.VIDEO_H264)
                .setAudioMimeType(MimeTypes.AUDIO_AAC)
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        finished.complete(Unit)
                    }

                    override fun onError(
                        composition: Composition,
                        exportResult: ExportResult,
                        exportException: ExportException,
                    ) {
                        finished.completeExceptionally(exportException)
                    }
                })
                .build()
            val item = EditedMediaItem.Builder(mediaItem)
                .setEffects(Effects(emptyList(), listOfNotNull(targetHeight?.let {
                    Presentation.createForHeight(it)
                })))
                .build()
            try {
                transformer.start(item, file.absolutePath)
                val progress = ProgressHolder()
                while (!finished.isCompleted) {
                    if (transformer.getProgress(progress) == Transformer.PROGRESS_STATE_AVAILABLE) {
                        onProgress(progress.progress / 100f * 0.95f)
                    }
                    delay(200)
                }
                finished.await()
                onProgress(0.95f)
            } finally {
                if (!finished.isCompleted) transformer.cancel()
            }
        }
}
