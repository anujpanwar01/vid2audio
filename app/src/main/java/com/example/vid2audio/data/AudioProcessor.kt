package com.example.vid2audio.data

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import kotlin.coroutines.coroutineContext

/**
 * Extracts the original compressed audio stream without re-encoding it. This is fast,
 * lossless, battery-friendly, and well suited to processing several files concurrently.
 */
class AudioProcessor(private val context: Context) {
    private val resolver: ContentResolver = context.contentResolver

    suspend fun extractAudio(
        source: Uri,
        outputName: String,
        onProgress: (Float) -> Unit,
    ): Uri = withContext(Dispatchers.IO) {
        val extractor = MediaExtractor()
        val pendingOutput = createAudioOutput(outputName)
        try {
            resolver.openFileDescriptor(source, "r")?.use { descriptor ->
                extractor.setDataSource(descriptor.fileDescriptor)
            } ?: error("Unable to open the selected video")

            val audioTrack = findAudioTrack(extractor)
            require(audioTrack >= 0) { "This video does not contain an audio track" }
            extractor.selectTrack(audioTrack)
            val format = extractor.getTrackFormat(audioTrack)
            val durationUs = format.getLongOrDefault(MediaFormat.KEY_DURATION, 0L)

            writeMuxedAudio(extractor, format, pendingOutput.uri) { sampleTime ->
                if (durationUs > 0) onProgress((sampleTime.toFloat() / durationUs).coerceIn(0f, 1f))
            }
            publish(pendingOutput)
            onProgress(1f)
            pendingOutput.uri
        } catch (error: Throwable) {
            resolver.delete(pendingOutput.uri, null, null)
            throw error
        } finally {
            extractor.release()
        }
    }

    suspend fun mergeAudio(
        inputs: List<Uri>,
        outputName: String,
        onProgress: (Float) -> Unit,
    ): Uri = withContext(Dispatchers.IO) {
        require(inputs.size >= 2) { "Select at least two completed audio files" }
        val pendingOutput = createAudioOutput(outputName)
        var muxer: MediaMuxer? = null
        try {
            resolver.openFileDescriptor(pendingOutput.uri, "rw")?.use { outputFd ->
                muxer = MediaMuxer(outputFd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                var outputTrack = -1
                var expectedMime: String? = null
                var expectedRate = -1
                var expectedChannels = -1
                var timelineUs = 0L

                inputs.forEachIndexed { index, input ->
                    coroutineContext.ensureActive()
                    val extractor = MediaExtractor()
                    try {
                        resolver.openFileDescriptor(input, "r")?.use {
                            extractor.setDataSource(it.fileDescriptor)
                        } ?: error("Unable to open audio ${index + 1}")
                        val track = findAudioTrack(extractor)
                        require(track >= 0) { "File ${index + 1} has no audio track" }
                        extractor.selectTrack(track)
                        val format = extractor.getTrackFormat(track)
                        val mime = format.getString(MediaFormat.KEY_MIME)
                        val rate = format.getIntegerOrDefault(MediaFormat.KEY_SAMPLE_RATE, -1)
                        val channels = format.getIntegerOrDefault(MediaFormat.KEY_CHANNEL_COUNT, -1)
                        if (outputTrack < 0) {
                            expectedMime = mime
                            expectedRate = rate
                            expectedChannels = channels
                            outputTrack = muxer!!.addTrack(format)
                            muxer!!.start()
                        } else {
                            require(mime == expectedMime && rate == expectedRate && channels == expectedChannels) {
                                "Audio formats differ. Convert videos recorded with matching audio settings."
                            }
                        }
                        timelineUs = appendTrack(extractor, muxer!!, outputTrack, timelineUs)
                    } finally {
                        extractor.release()
                    }
                    onProgress((index + 1f) / inputs.size)
                }
            }
            muxer?.stop()
            muxer?.release()
            muxer = null
            publish(pendingOutput)
            pendingOutput.uri
        } catch (error: Throwable) {
            runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            resolver.delete(pendingOutput.uri, null, null)
            throw error
        }
    }

    private suspend fun writeMuxedAudio(
        extractor: MediaExtractor,
        format: MediaFormat,
        output: Uri,
        progress: (Long) -> Unit,
    ) {
        resolver.openFileDescriptor(output, "rw")?.use { descriptor ->
            val muxer = MediaMuxer(descriptor.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            try {
                val outputTrack = muxer.addTrack(format)
                muxer.start()
                val buffer = ByteBuffer.allocateDirect(bufferSize(format))
                val info = MediaCodec.BufferInfo()
                while (true) {
                    coroutineContext.ensureActive()
                    val size = extractor.readSampleData(buffer, 0)
                    if (size < 0) break
                    info.set(0, size, extractor.sampleTime, extractor.sampleFlags)
                    muxer.writeSampleData(outputTrack, buffer, info)
                    progress(extractor.sampleTime)
                    extractor.advance()
                }
                muxer.stop()
            } finally {
                muxer.release()
            }
        } ?: error("Unable to create the output file")
    }

    private suspend fun appendTrack(
        extractor: MediaExtractor,
        muxer: MediaMuxer,
        outputTrack: Int,
        startAtUs: Long,
    ): Long {
        val format = extractor.getTrackFormat(findAudioTrack(extractor).coerceAtLeast(0))
        val buffer = ByteBuffer.allocateDirect(bufferSize(format))
        val info = MediaCodec.BufferInfo()
        var lastTimestamp = startAtUs
        var previousSourceTime = -1L
        var typicalFrameDuration = 23_220L
        while (true) {
            coroutineContext.ensureActive()
            val size = extractor.readSampleData(buffer, 0)
            if (size < 0) break
            val sourceTime = extractor.sampleTime
            if (previousSourceTime >= 0 && sourceTime > previousSourceTime) {
                typicalFrameDuration = sourceTime - previousSourceTime
            }
            val timestamp = startAtUs + sourceTime.coerceAtLeast(0L)
            info.set(0, size, timestamp, extractor.sampleFlags)
            muxer.writeSampleData(outputTrack, buffer, info)
            lastTimestamp = timestamp
            previousSourceTime = sourceTime
            extractor.advance()
        }
        return lastTimestamp + typicalFrameDuration
    }

    private fun findAudioTrack(extractor: MediaExtractor): Int =
        (0 until extractor.trackCount).firstOrNull { index ->
            extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
        } ?: -1

    private fun bufferSize(format: MediaFormat): Int =
        format.getIntegerOrDefault(MediaFormat.KEY_MAX_INPUT_SIZE, 1 shl 20).coerceAtLeast(64 * 1024)

    private data class PendingOutput(val uri: Uri)

    private fun createAudioOutput(name: String): PendingOutput {
        val safeName = name.substringBeforeLast('.').replace(Regex("[^A-Za-z0-9._ -]"), "_")
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, "$safeName.m4a")
            put(MediaStore.Audio.Media.MIME_TYPE, "audio/mp4")
            put(MediaStore.Audio.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MUSIC}/Vid2Audio")
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }
        return PendingOutput(
            resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
                ?: error("Unable to reserve an output file")
        )
    }

    private fun publish(output: PendingOutput) {
        resolver.update(output.uri, ContentValues().apply {
            put(MediaStore.Audio.Media.IS_PENDING, 0)
        }, null, null)
    }
}

private fun MediaFormat.getLongOrDefault(key: String, default: Long): Long =
    if (containsKey(key)) getLong(key) else default

private fun MediaFormat.getIntegerOrDefault(key: String, default: Int): Int =
    if (containsKey(key)) getInteger(key) else default
