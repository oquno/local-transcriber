package jp.oquno.localtranscriber

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.Properties
import java.util.UUID

/**
 * Durable per-job storage for background transcription queue and recovery across process death.
 *
 * Each job lives in `<filesDir>/jobs/<jobId>/`:
 * - `meta.properties`: atomically persisted job state & source reference
 * - `source.bin`: optional staged copy of input audio (deleted automatically once terminal)
 * - `transcript.txt`: incrementally saved UTF-8 transcript segments
 * - `diagnostics.txt`: UTF-8 diagnostics log saved when the job ends
 */
internal class JobStore(private val baseDir: File) {
    private val lock = Any()

    data class JobRecord(
        val info: TranscriptionJobInfo,
        val callerUid: Int,
        val sourceUriString: String?,
        val stagedInputPath: String?,
        val attemptCount: Int
    )

    fun jobsRoot(): File = File(baseDir, JOBS_DIR_NAME).apply { mkdirs() }

    fun jobDir(jobId: String): File {
        require(isValidJobId(jobId)) { "不正な jobId: $jobId" }
        return File(jobsRoot(), jobId)
    }

    fun stagedInputFile(jobId: String, displayName: String? = null): File {
        val ext = displayName
            ?.substringAfterLast('.', "")
            ?.lowercase()
            ?.takeIf { SAFE_EXT.matches(it) }
            ?: "bin"
        return File(jobDir(jobId), "source.$ext")
    }
    fun transcriptFile(jobId: String): File = File(jobDir(jobId), TRANSCRIPT_NAME)
    fun previousTranscriptFile(jobId: String): File = File(jobDir(jobId), PREV_TRANSCRIPT_NAME)
    fun diagnosticsFile(jobId: String): File = File(jobDir(jobId), DIAGNOSTICS_NAME)
    private fun metaFile(jobId: String): File = File(jobDir(jobId), META_NAME)

    fun createJob(
        callerUid: Int,
        displayName: String,
        language: String,
        paced: Boolean,
        sourceUriString: String?,
        stagedInputPath: String?,
        nowMs: Long = System.currentTimeMillis(),
        jobId: String = UUID.randomUUID().toString()
    ): JobRecord = synchronized(lock) {
        require(isValidJobId(jobId)) { "不正な jobId: $jobId" }
        jobDir(jobId).mkdirs()
        val info = TranscriptionJobInfo(
            jobId = jobId,
            displayName = displayName.ifBlank { "audio" },
            state = TranscriptionJobInfo.STATE_QUEUED,
            progressPercent = 0,
            decodedBytes = 0L,
            sentBytes = 0L,
            totalEstimatedBytes = 0L,
            segmentCount = 0,
            confirmedChars = 0,
            eofSent = false,
            createdAtMs = nowMs,
            startedAtMs = 0L,
            updatedAtMs = nowMs,
            finishedAtMs = 0L,
            resultUri = null,
            diagnosticsUri = null,
            statusMessage = "キュー待機中",
            errorMessage = null,
            language = language.ifBlank { DEFAULT_LANGUAGE },
            paced = paced
        )
        val record = JobRecord(
            info = info,
            callerUid = callerUid,
            sourceUriString = sourceUriString,
            stagedInputPath = stagedInputPath,
            attemptCount = 0
        )
        saveLocked(record)
        record
    }

    fun save(record: JobRecord) = synchronized(lock) {
        saveLocked(record)
    }

    fun load(jobId: String): JobRecord? = synchronized(lock) {
        if (!isValidJobId(jobId)) return null
        val file = metaFile(jobId)
        if (!file.isFile) return null
        runCatching { readProperties(file) }.getOrNull()
    }

    fun loadAll(): List<JobRecord> = synchronized(lock) {
        val root = File(baseDir, JOBS_DIR_NAME)
        if (!root.isDirectory) return emptyList()
        root.listFiles { f -> f.isDirectory && isValidJobId(f.name) }
            .orEmpty()
            .mapNotNull { dir ->
                val meta = File(dir, META_NAME)
                if (!meta.isFile) null else runCatching { readProperties(meta) }.getOrNull()
            }
            .sortedByDescending { it.info.createdAtMs }
    }

    fun nextQueuedJob(): JobRecord? = synchronized(lock) {
        loadAll()
            .filter { it.info.state == TranscriptionJobInfo.STATE_QUEUED }
            .minByOrNull { it.info.createdAtMs }
    }

    fun hasPendingOrRunning(): Boolean = synchronized(lock) {
        loadAll().any {
            it.info.state == TranscriptionJobInfo.STATE_QUEUED ||
                it.info.state == TranscriptionJobInfo.STATE_RUNNING
        }
    }

    /**
     * Recovers jobs that were left in [TranscriptionJobInfo.STATE_RUNNING] when the service process
     * died unexpectedly. Re-queues them while attempts remain and input is still accessible;
     * otherwise transitions them to INCOMPLETE (if partial transcript exists) or FAILED.
     */
    fun recoverInterruptedJobs(
        maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
        nowMs: Long = System.currentTimeMillis()
    ): List<JobRecord> = synchronized(lock) {
        val recovered = ArrayList<JobRecord>()
        for (record in loadAll()) {
            if (record.info.state != TranscriptionJobInfo.STATE_RUNNING) continue
            val jobId = record.info.jobId
            val stagedFile = record.stagedInputPath?.let { File(it) }
            val inputAvailable = (stagedFile != null && stagedFile.isFile && stagedFile.length() > 0L) ||
                !record.sourceUriString.isNullOrBlank()
            val transcript = transcriptFile(jobId)
            val hasTranscript = transcript.isFile && transcript.length() > 0L

            val updated = if (inputAvailable && record.attemptCount < maxAttempts) {
                record.copy(
                    info = record.info.copy(
                        state = TranscriptionJobInfo.STATE_QUEUED,
                        progressPercent = 0,
                        updatedAtMs = nowMs,
                        statusMessage = "前回中断から再開待ち (試行 ${record.attemptCount + 1}/$maxAttempts)"
                    )
                )
            } else if (hasTranscript) {
                deleteStagedInputLocked(record)
                record.copy(
                    stagedInputPath = null,
                    info = record.info.copy(
                        state = TranscriptionJobInfo.STATE_INCOMPLETE,
                        updatedAtMs = nowMs,
                        finishedAtMs = nowMs,
                        resultUri = TranscriptContentProvider.transcriptUriString(jobId),
                        statusMessage = "中断により未完了（保存済みの途中結果を回収可能）",
                        errorMessage = "バックグラウンド処理が中断されました"
                    )
                )
            } else {
                deleteStagedInputLocked(record)
                record.copy(
                    stagedInputPath = null,
                    info = record.info.copy(
                        state = TranscriptionJobInfo.STATE_FAILED,
                        updatedAtMs = nowMs,
                        finishedAtMs = nowMs,
                        statusMessage = "中断により失敗（再開不可）",
                        errorMessage = if (!inputAvailable) "入力音声にアクセスできません" else "再開上限(${maxAttempts}回)に到達しました"
                    )
                )
            }
            saveLocked(updated)
            recovered.add(updated)
        }
        recovered
    }

    fun deleteStagedInput(jobId: String) = synchronized(lock) {
        val record = load(jobId)
        if (record != null) {
            deleteStagedInputLocked(record)
            if (record.stagedInputPath != null) {
                saveLocked(record.copy(stagedInputPath = null))
            }
        } else if (isValidJobId(jobId)) {
            deleteAnyStagedFilesInDir(jobDir(jobId))
        }
    }

    fun deleteJob(jobId: String): Boolean = synchronized(lock) {
        if (!isValidJobId(jobId)) return false
        val dir = jobDir(jobId)
        if (!dir.exists()) return false
        dir.deleteRecursively()
    }

    fun pruneOldTerminal(keepCount: Int = MAX_TERMINAL_JOBS) = synchronized(lock) {
        val terminals = loadAll()
            .filter { it.info.isTerminal }
            .sortedByDescending { maxOf(it.info.finishedAtMs, it.info.updatedAtMs) }
        terminals.drop(keepCount).forEach { record ->
            runCatching { jobDir(record.info.jobId).deleteRecursively() }
        }
    }

    private fun deleteStagedInputLocked(record: JobRecord) {
        record.stagedInputPath?.let { path ->
            runCatching { File(path).delete() }
        }
        deleteAnyStagedFilesInDir(jobDir(record.info.jobId))
    }

    private fun deleteAnyStagedFilesInDir(dir: File) {
        dir.listFiles { f -> f.isFile && f.name.startsWith("source.") }
            ?.forEach { runCatching { it.delete() } }
    }

    private fun saveLocked(record: JobRecord) {
        val dir = jobDir(record.info.jobId).apply { mkdirs() }
        val props = Properties().apply {
            val i = record.info
            setProperty("jobId", i.jobId)
            setProperty("displayName", i.displayName)
            setProperty("state", i.state.toString())
            setProperty("progressPercent", i.progressPercent.toString())
            setProperty("decodedBytes", i.decodedBytes.toString())
            setProperty("sentBytes", i.sentBytes.toString())
            setProperty("totalEstimatedBytes", i.totalEstimatedBytes.toString())
            setProperty("segmentCount", i.segmentCount.toString())
            setProperty("confirmedChars", i.confirmedChars.toString())
            setProperty("eofSent", i.eofSent.toString())
            setProperty("createdAtMs", i.createdAtMs.toString())
            setProperty("startedAtMs", i.startedAtMs.toString())
            setProperty("updatedAtMs", i.updatedAtMs.toString())
            setProperty("finishedAtMs", i.finishedAtMs.toString())
            i.resultUri?.let { setProperty("resultUri", it) }
            i.diagnosticsUri?.let { setProperty("diagnosticsUri", it) }
            setProperty("statusMessage", i.statusMessage)
            i.errorMessage?.let { setProperty("errorMessage", it) }
            setProperty("language", i.language)
            setProperty("paced", i.paced.toString())
            setProperty("callerUid", record.callerUid.toString())
            record.sourceUriString?.let { setProperty("sourceUriString", it) }
            record.stagedInputPath?.let { setProperty("stagedInputPath", it) }
            setProperty("attemptCount", record.attemptCount.toString())
        }
        val tmp = File(dir, "$META_NAME.tmp")
        val target = File(dir, META_NAME)
        OutputStreamWriter(FileOutputStream(tmp), Charsets.UTF_8).use { writer ->
            props.store(writer, "LocalTranscriber job metadata")
        }
        if (!tmp.renameTo(target)) {
            target.delete()
            check(tmp.renameTo(target)) { "ジョブメタデータの保存に失敗: ${target.absolutePath}" }
        }
    }

    private fun readProperties(file: File): JobRecord {
        val props = Properties()
        InputStreamReader(FileInputStream(file), Charsets.UTF_8).use { reader ->
            props.load(reader)
        }
        val info = TranscriptionJobInfo(
            jobId = props.getProperty("jobId") ?: file.parentFile?.name.orEmpty(),
            displayName = props.getProperty("displayName") ?: "audio",
            state = props.getProperty("state")?.toIntOrNull() ?: TranscriptionJobInfo.STATE_FAILED,
            progressPercent = props.getProperty("progressPercent")?.toIntOrNull() ?: 0,
            decodedBytes = props.getProperty("decodedBytes")?.toLongOrNull() ?: 0L,
            sentBytes = props.getProperty("sentBytes")?.toLongOrNull() ?: 0L,
            totalEstimatedBytes = props.getProperty("totalEstimatedBytes")?.toLongOrNull() ?: 0L,
            segmentCount = props.getProperty("segmentCount")?.toIntOrNull() ?: 0,
            confirmedChars = props.getProperty("confirmedChars")?.toIntOrNull() ?: 0,
            eofSent = props.getProperty("eofSent")?.toBoolean() ?: false,
            createdAtMs = props.getProperty("createdAtMs")?.toLongOrNull() ?: 0L,
            startedAtMs = props.getProperty("startedAtMs")?.toLongOrNull() ?: 0L,
            updatedAtMs = props.getProperty("updatedAtMs")?.toLongOrNull() ?: 0L,
            finishedAtMs = props.getProperty("finishedAtMs")?.toLongOrNull() ?: 0L,
            resultUri = props.getProperty("resultUri")?.ifBlank { null },
            diagnosticsUri = props.getProperty("diagnosticsUri")?.ifBlank { null },
            statusMessage = props.getProperty("statusMessage").orEmpty(),
            errorMessage = props.getProperty("errorMessage")?.ifBlank { null },
            language = props.getProperty("language") ?: DEFAULT_LANGUAGE,
            paced = props.getProperty("paced")?.toBoolean() ?: false
        )
        return JobRecord(
            info = info,
            callerUid = props.getProperty("callerUid")?.toIntOrNull() ?: -1,
            sourceUriString = props.getProperty("sourceUriString")?.ifBlank { null },
            stagedInputPath = props.getProperty("stagedInputPath")?.ifBlank { null },
            attemptCount = props.getProperty("attemptCount")?.toIntOrNull() ?: 0
        )
    }

    companion object {
        private const val JOBS_DIR_NAME = "jobs"
        private const val META_NAME = "meta.properties"
        private const val STAGED_INPUT_NAME = "source.bin"
        private const val TRANSCRIPT_NAME = "transcript.txt"
        private const val PREV_TRANSCRIPT_NAME = "transcript.prev.txt"
        private const val DIAGNOSTICS_NAME = "diagnostics.txt"
        private const val DEFAULT_LANGUAGE = "ja-JP"
        const val DEFAULT_MAX_ATTEMPTS = 3
        const val MAX_TERMINAL_JOBS = 30
        private val VALID_ID = Regex("^[A-Za-z0-9_-]{1,64}$")
        private val SAFE_EXT = Regex("^[a-z0-9]{1,8}$")

        fun isValidJobId(jobId: String?): Boolean = jobId != null && VALID_ID.matches(jobId)
    }
}
