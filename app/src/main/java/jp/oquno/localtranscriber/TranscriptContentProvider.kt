package jp.oquno.localtranscriber

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/**
 * Read-only ContentProvider that exposes finalized transcripts and diagnostics logs
 * for background transcription jobs via grantable content:// URIs.
 *
 * Declared with `android:exported="false"` and `android:grantUriPermissions="true"` so
 * external callers can read only the specific URIs explicitly granted by [TranscriptionService].
 */
class TranscriptContentProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String? =
        if (resolveTarget(uri) != null) "text/plain" else null

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? {
        val target = resolveTarget(uri) ?: return null
        if (!target.file.isFile) return null
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val cursor = MatrixCursor(cols, 1)
        val row = Array<Any?>(cols.size) { index ->
            when (cols[index]) {
                OpenableColumns.DISPLAY_NAME -> target.displayName
                OpenableColumns.SIZE -> target.file.length()
                else -> null
            }
        }
        cursor.addRow(row)
        return cursor
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") {
            throw SecurityException("Read-only provider: mode=$mode is not allowed")
        }
        val target = resolveTarget(uri) ?: throw FileNotFoundException("Invalid URI: $uri")
        if (!target.file.isFile) {
            throw FileNotFoundException("Result file not found: $uri")
        }
        return ParcelFileDescriptor.open(target.file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? =
        throw UnsupportedOperationException("Read-only provider")

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("Read-only provider")

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = throw UnsupportedOperationException("Read-only provider")

    private data class ResolvedFile(val file: File, val displayName: String)

    private fun resolveTarget(uri: Uri): ResolvedFile? {
        val ctx = context ?: return null
        val parsed = parsePathSegments(uri.pathSegments) ?: return null
        val store = JobStore(ctx.filesDir)
        val baseName = store.load(parsed.jobId)?.info?.displayName
            ?.substringBeforeLast('.')
            ?.replace(Regex("[/\\\\]"), "_")
            ?.ifBlank { parsed.jobId }
            ?: parsed.jobId
        return when (parsed.kind) {
            KIND_TRANSCRIPT -> ResolvedFile(store.transcriptFile(parsed.jobId), "$baseName.txt")
            KIND_DIAGNOSTICS -> ResolvedFile(store.diagnosticsFile(parsed.jobId), "$baseName.diagnostics.txt")
            else -> null
        }
    }

    internal data class ParsedPath(val jobId: String, val kind: String)

    companion object {
        const val AUTHORITY = "jp.oquno.localtranscriber.provider"
        const val KIND_TRANSCRIPT = "transcript"
        const val KIND_DIAGNOSTICS = "diagnostics"

        fun transcriptUriString(jobId: String): String =
            "content://$AUTHORITY/jobs/$jobId/$KIND_TRANSCRIPT"

        fun diagnosticsUriString(jobId: String): String =
            "content://$AUTHORITY/jobs/$jobId/$KIND_DIAGNOSTICS"

        fun transcriptUri(jobId: String): Uri = Uri.parse(transcriptUriString(jobId))
        fun diagnosticsUri(jobId: String): Uri = Uri.parse(diagnosticsUriString(jobId))

        internal fun parsePathSegments(segments: List<String>?): ParsedPath? {
            if (segments == null || segments.size != 3) return null
            if (segments[0] != "jobs") return null
            val jobId = segments[1]
            val kind = segments[2]
            if (!JobStore.isValidJobId(jobId)) return null
            if (kind != KIND_TRANSCRIPT && kind != KIND_DIAGNOSTICS) return null
            return ParsedPath(jobId, kind)
        }
    }
}
