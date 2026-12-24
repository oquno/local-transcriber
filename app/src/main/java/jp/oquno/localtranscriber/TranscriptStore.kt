package jp.oquno.localtranscriber

import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Persists finalized transcription segments incrementally to app-private storage
 * so results remain recoverable after cancellation, errors, or process termination.
 */
internal object TranscriptStore {
    private const val DIR_NAME = "transcripts"
    private const val MAX_STORED_FILES = 20

    data class SavedTranscript(
        val file: File,
        val displayName: String,
        val lastModified: Long,
        val sizeBytes: Long,
        val lineCount: Int,
        val preview: String
    )

    class SessionWriter(val file: File) {
        private val lock = Any()
        @Volatile var savedSegments: Int = 0
            private set
        @Volatile var savedChars: Int = 0
            private set

        fun appendSegment(segmentText: String): Boolean {
            val trimmed = segmentText.trim()
            if (trimmed.isEmpty()) return false
            val line = "$trimmed\n"
            synchronized(lock) {
                file.parentFile?.mkdirs()
                FileOutputStream(file, true).use { fos ->
                    fos.write(line.toByteArray(Charsets.UTF_8))
                    fos.flush()
                }
                savedSegments++
                savedChars += trimmed.length
            }
            return true
        }

        fun readAll(): String = synchronized(lock) {
            if (file.exists()) file.readText(Charsets.UTF_8) else ""
        }

        fun deleteIfEmpty() {
            synchronized(lock) {
                if (file.exists() && file.length() == 0L) {
                    file.delete()
                }
            }
        }
    }

    fun directory(filesDir: File): File = File(filesDir, DIR_NAME).apply { mkdirs() }

    fun startSession(filesDir: File, baseName: String, now: Date = Date()): SessionWriter {
        val dir = directory(filesDir)
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(now)
        val safeBase = baseName
            .replace(Regex("[^A-Za-z0-9._\\-\\p{InHiragana}\\p{InKatakana}\\p{InCJKUnifiedIdeographs}]"), "_")
            .trim('_')
            .take(40)
            .ifBlank { "audio" }
        var candidate = File(dir, "${stamp}_${safeBase}.txt")
        var suffix = 1
        while (candidate.exists()) {
            candidate = File(dir, "${stamp}_${safeBase}_${suffix++}.txt")
        }
        return SessionWriter(candidate)
    }

    fun listSaved(filesDir: File): List<SavedTranscript> {
        val dir = File(filesDir, DIR_NAME)
        if (!dir.isDirectory) return emptyList()
        return dir.listFiles { f -> f.isFile && f.extension == "txt" && f.length() > 0L }
            .orEmpty()
            .sortedByDescending { it.lastModified() }
            .map { file ->
                val text = runCatching { file.readText(Charsets.UTF_8) }.getOrDefault("")
                val lines = text.lines().filter { it.isNotBlank() }
                val preview = lines.firstOrNull().orEmpty().take(36)
                SavedTranscript(
                    file = file,
                    displayName = file.name,
                    lastModified = file.lastModified(),
                    sizeBytes = file.length(),
                    lineCount = lines.size,
                    preview = preview
                )
            }
    }

    fun pruneOld(filesDir: File, keepCount: Int = MAX_STORED_FILES) {
        val dir = File(filesDir, DIR_NAME)
        if (!dir.isDirectory) return
        val files = dir.listFiles { f -> f.isFile && f.extension == "txt" }
            .orEmpty()
            .sortedByDescending { it.lastModified() }
        // Remove empty leftover files other than the newest active one, and prune beyond keepCount.
        files.drop(keepCount).forEach { runCatching { it.delete() } }
    }
}
