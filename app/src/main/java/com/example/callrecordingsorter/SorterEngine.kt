package com.example.callrecordingsorter

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

data class SortResult(
    val moved: Int,
    val failed: Int,
    val summary: String
)

object SorterEngine {
    private const val PREFS_NAME = "call_sorter_prefs"
    private const val KEY_TREE_URI = "tree_uri"
    private const val KEY_AUTO_SORT = "auto_sort_enabled"
    private const val KEY_LAST_STATUS = "last_status"

    private val AUDIO_EXTENSIONS = setOf(
        "mp3", "m4a", "aac", "wav", "ogg", "amr", "3gp", "opus", "flac", "awb"
    )

    // Matches timestamps like 20261220_194311, 2026-12-20-19-43-11, 2026-12-20 19_43_11
    private val FILENAME_DATE_REGEX = Regex(
        """(20\d{2})[-_]?([01]\d)[-_]?([0-3]\d)[-_T ]?([0-2]\d)[-_:]?([0-5]\d)(?:[-_:]?([0-5]\d))?"""
    )

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getSavedTreeUri(context: Context): Uri? {
        val raw = prefs(context).getString(KEY_TREE_URI, null) ?: return null
        return runCatching { Uri.parse(raw) }.getOrNull()
    }

    fun getSuggestedInitialUri(): Uri {
        val manufacturer = Build.MANUFACTURER.lowercase(Locale.ROOT)
        val relativePath = when {
            manufacturer.contains("samsung") -> "Recordings/Call"
            manufacturer.contains("xiaomi") || manufacturer.contains("redmi") || manufacturer.contains("poco") ->
                "MIUI/sound_recorder/call_rec"
            manufacturer.contains("oneplus") || manufacturer.contains("oppo") || manufacturer.contains("realme") ->
                "Music/Recordings/Call Recordings"
            else -> "Recordings"
        }
        val encoded = Uri.encode("primary:$relativePath")
        return Uri.parse("content://com.android.externalstorage.documents/document/$encoded")
    }

    fun saveTreeUri(context: Context, uri: Uri) {
        prefs(context).edit().putString(KEY_TREE_URI, uri.toString()).apply()
    }

    fun isAutoSortEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_SORT, false)

    fun setAutoSortEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_SORT, enabled).apply()
    }

    fun getLastStatus(context: Context): String =
        prefs(context).getString(KEY_LAST_STATUS, "Ready.").orEmpty()

    fun saveLastStatus(context: Context, status: String) {
        prefs(context).edit().putString(KEY_LAST_STATUS, status).apply()
    }

    fun sortNow(context: Context): SortResult {
        val treeUri = getSavedTreeUri(context)
            ?: return SortResult(0, 0, "No folder selected.")

        val rootDir = DocumentFile.fromTreeUri(context, treeUri)
        if (rootDir == null || !rootDir.exists() || !rootDir.isDirectory) {
            return SortResult(0, 0, "Selected folder is no longer accessible.")
        }

        val files = rootDir.listFiles().filter { it.isFile && isAudioFile(it) }
        if (files.isEmpty()) {
            val msg = "No unsorted audio files found in folder."
            saveLastStatus(context, msg)
            return SortResult(0, 0, msg)
        }

        var moved = 0
        var failed = 0

        for (file in files) {
            val name = file.name ?: continue
            val timestampMs = extractTimestamp(name, file.lastModified())
            val cal = Calendar.getInstance().apply { timeInMillis = timestampMs }

            val dateFolderName = SimpleDateFormat("yyyy-MM-dd (EEEE)", Locale.getDefault())
                .format(Date(timestampMs))
            val bucketName = timeBucketForHour(cal.get(Calendar.HOUR_OF_DAY))

            val dateDir = getOrCreateSubdir(rootDir, dateFolderName)
            val bucketDir = if (dateDir != null) getOrCreateSubdir(dateDir, bucketName) else null

            if (bucketDir == null) {
                failed++
                continue
            }

            if (moveFileToFolder(context, file, rootDir, bucketDir)) {
                moved++
            } else {
                failed++
            }
        }

        val timeStamp = SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date())
        val summary = "Last run ($timeStamp): sorted $moved file(s)" +
            if (failed > 0) ", $failed failed" else "."
        saveLastStatus(context, summary)
        return SortResult(moved, failed, summary)
    }

    private fun isAudioFile(file: DocumentFile): Boolean {
        val mime = file.type.orEmpty()
        if (mime.startsWith("audio/")) return true
        val ext = file.name?.substringAfterLast('.', "")?.lowercase(Locale.ROOT).orEmpty()
        return ext in AUDIO_EXTENSIONS
    }

    private fun extractTimestamp(fileName: String, fallbackMs: Long): Long {
        val match = FILENAME_DATE_REGEX.find(fileName)
        if (match != null) {
            val year = match.groupValues[1].toIntOrNull()
            val month = match.groupValues[2].toIntOrNull()
            val day = match.groupValues[3].toIntOrNull()
            val hour = match.groupValues[4].toIntOrNull()
            val minute = match.groupValues[5].toIntOrNull()
            val second = match.groupValues[6].toIntOrNull() ?: 0

            if (year != null && month in 1..12 && day in 1..31 &&
                hour in 0..23 && minute in 0..59 && second in 0..59
            ) {
                return Calendar.getInstance().apply {
                    set(Calendar.YEAR, year)
                    set(Calendar.MONTH, month!! - 1)
                    set(Calendar.DAY_OF_MONTH, day!!)
                    set(Calendar.HOUR_OF_DAY, hour!!)
                    set(Calendar.MINUTE, minute!!)
                    set(Calendar.SECOND, second)
                    set(Calendar.MILLISECOND, 0)
                }.timeInMillis
            }
        }
        return if (fallbackMs > 0L) fallbackMs else System.currentTimeMillis()
    }

    private fun timeBucketForHour(hour24: Int): String = when (hour24) {
        in 5..11 -> "Day"
        in 12..16 -> "Afternoon"
        else -> "Night"
    }

    private fun getOrCreateSubdir(parent: DocumentFile, name: String): DocumentFile? {
        val existing = parent.findFile(name)
        if (existing != null && existing.isDirectory) return existing
        return parent.createDirectory(name)
    }

    private fun moveFileToFolder(
        context: Context,
        source: DocumentFile,
        sourceParent: DocumentFile,
        targetDir: DocumentFile
    ): Boolean {
        val fileName = source.name ?: return false
        val resolver = context.contentResolver

        // Try native SAF moveDocument first
        try {
            val movedUri = DocumentsContract.moveDocument(
                resolver,
                source.uri,
                sourceParent.uri,
                targetDir.uri
            )
            if (movedUri != null) return true
        } catch (_: Exception) {
            // Fall back to copy + delete
        }

        val mime = source.type ?: "audio/*"
        val dest = targetDir.createFile(mime, fileName) ?: return false

        return try {
            resolver.openInputStream(source.uri)?.use { input ->
                resolver.openOutputStream(dest.uri)?.use { output ->
                    input.copyTo(output)
                } ?: return false
            } ?: return false
            source.delete()
            true
        } catch (_: Exception) {
            dest.delete()
            false
        }
    }
}
