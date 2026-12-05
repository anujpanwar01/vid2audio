package com.example.vid2audio.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class HistoryEntry(
    val id: Long,
    val sourceName: String,
    val mode: ProcessingMode,
    val completedAt: Long,
    val outputLocation: String?,
    val compressionSizes: CompressionSizes?,
)

class HistoryStore(context: Context) : SQLiteOpenHelper(context, "history.db", null, 3) {
    private val resolver = context.contentResolver

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE history (
                id INTEGER PRIMARY KEY,
                source_name TEXT NOT NULL,
                mode TEXT NOT NULL,
                completed_at INTEGER NOT NULL,
                output_location TEXT,
                original_bytes INTEGER,
                compressed_bytes INTEGER
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE history ADD COLUMN output_location TEXT")
        }
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE history ADD COLUMN original_bytes INTEGER")
            db.execSQL("ALTER TABLE history ADD COLUMN compressed_bytes INTEGER")
        }
    }

    suspend fun load(): List<HistoryEntry> = withContext(Dispatchers.IO) {
        readableDatabase.query(
            "history", arrayOf("id", "source_name", "mode", "completed_at", "output_location",
                "original_bytes", "compressed_bytes"),
            null, null, null, null, "completed_at DESC, id DESC",
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    val sizes = if (cursor.isNull(6)) null else CompressionSizes(
                        originalBytes = if (cursor.isNull(5)) null else cursor.getLong(5),
                        compressedBytes = cursor.getLong(6),
                    )
                    add(HistoryEntry(
                        cursor.getLong(0), cursor.getString(1),
                        ProcessingMode.valueOf(cursor.getString(2)), cursor.getLong(3), cursor.getString(4),
                        sizes,
                    ))
                }
            }
        }
    }

    suspend fun record(
        sourceName: String,
        mode: ProcessingMode,
        output: Uri,
        sizes: CompressionSizes?,
    ): HistoryEntry =
        withContext(Dispatchers.IO) {
            val completedAt = System.currentTimeMillis()
            val outputLocation = outputLocation(output, mode)
            val values = ContentValues().apply {
                put("source_name", sourceName)
                put("mode", mode.name)
                put("completed_at", completedAt)
                put("output_location", outputLocation)
                put("original_bytes", sizes?.originalBytes)
                put("compressed_bytes", sizes?.compressedBytes)
            }
            val id = writableDatabase.insertOrThrow("history", null, values)
            HistoryEntry(id, sourceName, mode, completedAt, outputLocation, sizes)
        }

    private fun outputLocation(output: Uri, mode: ProcessingMode): String? = runCatching {
        val columns = arrayOf(MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.DISPLAY_NAME)
        resolver.query(output, columns, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val folder = cursor.getString(0)?.trimEnd('/')?.takeIf { it.isNotBlank() } ?: mode.outputFolder
            val filename = cursor.getString(1)?.takeIf { it.isNotBlank() }
            if (filename == null) folder else "$folder/$filename"
        }
    }.getOrNull()
}
