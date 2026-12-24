package jp.oquno.localtranscriber

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.RemoteCallbackList
import android.provider.OpenableColumns
import android.speech.SpeechRecognizer
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.UUID

/**
 * Exported background transcription service providing an AIDL contract ([ITranscriptionService])
 * for external apps to enqueue audio files without opening UI, track progress, cancel jobs,
 * and retrieve UTF-8 transcript / diagnostics via grantable content:// URIs.
 *
 * Original audio retention/deletion always remains the caller's responsibility.
 */
class TranscriptionService : Service() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var jobStore: JobStore
    private lateinit var engine: TranscriptionEngine
    private val callbacks = RemoteCallbackList<ITranscriptionCallback>()

    @Volatile
    private var activeJobId: String? = null
    @Volatile
    private var activeJobRecord: JobStore.JobRecord? = null
    private var activeDiagnostics: DiagnosticsLogger? = null
    private var lastNotificationUpdateMs: Long = 0L
    private var lastProgressPersistMs: Long = 0L
    private var inForeground: Boolean = false
    private val onSessionReleased: () -> Unit = {
        mainHandler.post { processNext() }
    }

    private val binder = object : ITranscriptionService.Stub() {
        override fun getApiVersion(): Int = TranscriptionJobInfo.API_VERSION

        override fun enqueueUri(
            audioUri: Uri?,
            displayName: String?,
            language: String?,
            paced: Boolean
        ): String {
            requireNotNull(audioUri) { "audioUri must not be null" }
            val callerUid = Binder.getCallingUid()
            val jobId = UUID.randomUUID().toString()
            val resolvedName = displayName?.takeIf { it.isNotBlank() }
                ?: queryDisplayName(audioUri)
                ?: "audio"
            val resolvedLang = language?.takeIf { it.isNotBlank() } ?: TranscriptionEngine.DEFAULT_LANGUAGE

            var persistableUri: String? = null
            var stagedPath: String? = null
            val tookPersistable = runCatching {
                contentResolver.takePersistableUriPermission(
                    audioUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }.isSuccess

            if (tookPersistable) {
                // Verify readability right away; fall back to staging if provider refuses.
                val readable = runCatching {
                    contentResolver.openAssetFileDescriptor(audioUri, "r")?.use { true } ?: false
                }.getOrDefault(false)
                if (readable) {
                    persistableUri = audioUri.toString()
                }
            }

            if (persistableUri == null) {
                val input = contentResolver.openInputStream(audioUri)
                    ?: throw IllegalArgumentException("音声URIを開けません: $audioUri")
                stagedPath = stageInputStream(jobId, resolvedName, input)
            }

            val record = jobStore.createJob(
                callerUid = callerUid,
                displayName = resolvedName,
                language = resolvedLang,
                paced = paced,
                sourceUriString = persistableUri,
                stagedInputPath = stagedPath,
                jobId = jobId
            )
            broadcastUpdate(record)
            scheduleQueueProcessing()
            return jobId
        }

        override fun enqueueFileDescriptor(
            audioFd: ParcelFileDescriptor?,
            displayName: String?,
            language: String?,
            paced: Boolean
        ): String {
            requireNotNull(audioFd) { "audioFd must not be null" }
            val callerUid = Binder.getCallingUid()
            val jobId = UUID.randomUUID().toString()
            val resolvedName = displayName?.takeIf { it.isNotBlank() } ?: "audio"
            val resolvedLang = language?.takeIf { it.isNotBlank() } ?: TranscriptionEngine.DEFAULT_LANGUAGE

            val stagedPath = ParcelFileDescriptor.AutoCloseInputStream(audioFd).use { input ->
                stageInputStream(jobId, resolvedName, input)
            }

            val record = jobStore.createJob(
                callerUid = callerUid,
                displayName = resolvedName,
                language = resolvedLang,
                paced = paced,
                sourceUriString = null,
                stagedInputPath = stagedPath,
                jobId = jobId
            )
            broadcastUpdate(record)
            scheduleQueueProcessing()
            return jobId
        }

        override fun getJobStatus(jobId: String?): TranscriptionJobInfo? {
            if (!JobStore.isValidJobId(jobId)) return null
            val callerUid = Binder.getCallingUid()
            val live = activeJobRecord
            val record = if (live != null && live.info.jobId == jobId) live else jobStore.load(jobId!!)
            if (record == null || !canAccess(record, callerUid)) return null
            return record.info
        }

        override fun listJobs(): List<TranscriptionJobInfo> {
            val callerUid = Binder.getCallingUid()
            val live = activeJobRecord
            return jobStore.loadAll()
                .map { if (live != null && it.info.jobId == live.info.jobId) live else it }
                .filter { canAccess(it, callerUid) }
                .map { it.info }
        }

        override fun cancelJob(jobId: String?): Boolean {
            if (!JobStore.isValidJobId(jobId)) return false
            val callerUid = Binder.getCallingUid()
            val record = jobStore.load(jobId!!) ?: return false
            if (!canAccess(record, callerUid)) return false
            return requestCancelJob(jobId, "呼び出し元による中断")
        }

        override fun getResultUri(jobId: String?): Uri? {
            if (!JobStore.isValidJobId(jobId)) return null
            val callerUid = Binder.getCallingUid()
            val record = jobStore.load(jobId!!) ?: return null
            if (!canAccess(record, callerUid)) return null
            val file = jobStore.transcriptFile(jobId)
            if (!file.isFile || file.length() <= 0L) return null
            val uri = TranscriptContentProvider.transcriptUri(jobId)
            grantReadToUid(callerUid, uri)
            return uri
        }

        override fun getDiagnosticsUri(jobId: String?): Uri? {
            if (!JobStore.isValidJobId(jobId)) return null
            val callerUid = Binder.getCallingUid()
            val record = jobStore.load(jobId!!) ?: return null
            if (!canAccess(record, callerUid)) return null
            val file = jobStore.diagnosticsFile(jobId)
            if (!file.isFile || file.length() <= 0L) return null
            val uri = TranscriptContentProvider.diagnosticsUri(jobId)
            grantReadToUid(callerUid, uri)
            return uri
        }

        override fun deleteJobResult(jobId: String?): Boolean {
            if (!JobStore.isValidJobId(jobId)) return false
            val callerUid = Binder.getCallingUid()
            val record = jobStore.load(jobId!!) ?: return false
            if (!canAccess(record, callerUid)) return false
            if (!record.info.isTerminal) return false
            return jobStore.deleteJob(jobId)
        }

        override fun registerCallback(callback: ITranscriptionCallback?) {
            if (callback != null) {
                callbacks.register(callback, Binder.getCallingUid())
            }
        }

        override fun unregisterCallback(callback: ITranscriptionCallback?) {
            if (callback != null) {
                callbacks.unregister(callback)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        jobStore = JobStore(filesDir)
        ensureNotificationChannel()
        engine = TranscriptionEngine(this, engineListener)
        ActiveSessionCoordinator.addOnReleaseListener(onSessionReleased)

        // Recover any jobs interrupted by a previous process kill and resume processing.
        val recovered = jobStore.recoverInterruptedJobs()
        recovered.forEach { broadcastUpdate(it) }
        if (jobStore.hasPendingOrRunning()) {
            mainHandler.post { processNext() }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL_JOB -> {
                val targetId = intent.getStringExtra(EXTRA_JOB_ID)
                if (JobStore.isValidJobId(targetId)) {
                    requestCancelJob(targetId!!, "通知/UIからの中断")
                }
            }
            else -> {
                mainHandler.post { processNext() }
            }
        }
        return if (activeJobId != null || jobStore.hasPendingOrRunning()) {
            START_STICKY
        } else {
            START_NOT_STICKY
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onTimeout(startId: Int, fgsType: Int) {
        // Android 15+ dataSync FGS timeout safeguard: pause cleanly while keeping STATE_RUNNING
        // so the job resumes cleanly on next start/bind instead of crashing with RemoteServiceException.
        pauseActiveForResume("Foreground Service 制限時間に到達（再開待機）")
        leaveForegroundIfIdle()
    }

    override fun onDestroy() {
        ActiveSessionCoordinator.removeOnReleaseListener(onSessionReleased)
        pauseActiveForResume("サービス終了")
        callbacks.kill()
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun pauseActiveForResume(reason: String) {
        if (activeJobId != null) {
            // Clear activeJobId before cancelling the engine so onFinished() does not overwrite
            // STATE_RUNNING or delete staged input; recoverInterruptedJobs() will resume it on restart.
            activeJobRecord?.let { runCatching { jobStore.save(it) } }
            activeJobId = null
            activeJobRecord = null
            activeDiagnostics = null
            engine.cancel(reason)
            ActiveSessionCoordinator.release(ActiveSessionCoordinator.Owner.SERVICE)
        }
    }

    private fun scheduleQueueProcessing() {
        // Keep the service started while work is queued so client unbind does not terminate it.
        runCatching {
            val intent = Intent(this, TranscriptionService::class.java).setAction(ACTION_RESUME_QUEUE)
            startService(intent)
        }
        mainHandler.post { processNext() }
    }

    private fun processNext() {
        if (activeJobId != null || engine.isRunning) return
        val next = jobStore.nextQueuedJob()
        if (next == null) {
            leaveForegroundIfIdle()
            return
        }
        if (!ActiveSessionCoordinator.tryAcquire(ActiveSessionCoordinator.Owner.SERVICE)) {
            // MainActivity is currently using the on-device SpeechRecognizer; wait for its release callback.
            return
        }

        val jobId = next.info.jobId
        val now = System.currentTimeMillis()
        val diagnostics = DiagnosticsLogger()
        diagnostics.log("ジョブ開始: jobId=$jobId, name=${next.info.displayName}, attempt=${next.attemptCount + 1}")

        // Check preconditions before invoking SpeechRecognizer.
        if (!SpeechRecognizer.isOnDeviceRecognitionAvailable(this)) {
            failJobImmediately(
                next,
                diagnostics,
                "端末内音声認識サービスが利用できません（クラウドへのフォールバックはしません）"
            )
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            failJobImmediately(
                next,
                diagnostics,
                "RECORD_AUDIO 権限が未許可です。Local Transcriber を一度開いて権限を許可してください。"
            )
            return
        }

        val audioUri = resolveInputUri(next)
        if (audioUri == null) {
            failJobImmediately(next, diagnostics, "入力音声ファイルが見つかりません")
            return
        }

        val transcriptFile = jobStore.transcriptFile(jobId)
        val prevFile = jobStore.previousTranscriptFile(jobId)
        if (transcriptFile.isFile && transcriptFile.length() > 0L) {
            // Preserve partial transcript from an earlier crashed attempt until the new attempt produces output.
            runCatching {
                prevFile.delete()
                transcriptFile.renameTo(prevFile)
            }
        }

        val running = next.copy(
            attemptCount = next.attemptCount + 1,
            info = next.info.copy(
                state = TranscriptionJobInfo.STATE_RUNNING,
                progressPercent = 0,
                startedAtMs = if (next.info.startedAtMs > 0L) next.info.startedAtMs else now,
                updatedAtMs = now,
                statusMessage = "音声ファイルを解析中...",
                errorMessage = null
            )
        )
        jobStore.save(running)
        activeJobId = jobId
        activeJobRecord = running
        activeDiagnostics = diagnostics
        lastProgressPersistMs = now
        broadcastUpdate(running)
        enterOrUpdateForeground(running.info, force = true)

        val writer = TranscriptStore.SessionWriter(transcriptFile)
        val started = engine.start(
            TranscriptionEngine.Config(
                audioUri = audioUri,
                language = running.info.language,
                paced = running.info.paced,
                transcriptWriter = writer,
                diagnostics = diagnostics
            )
        )
        if (!started) {
            activeJobId = null
            activeJobRecord = null
            activeDiagnostics = null
            ActiveSessionCoordinator.release(ActiveSessionCoordinator.Owner.SERVICE)
            failJobImmediately(running, diagnostics, "文字起こしエンジンの起動に失敗しました")
        }
    }

    private val engineListener = object : TranscriptionEngine.Listener {
        override fun onProgress(snapshot: TranscriptionEngine.ProgressSnapshot) {
            val jobId = activeJobId ?: return
            val current = activeJobRecord ?: jobStore.load(jobId) ?: return
            if (current.info.isTerminal) return
            val now = System.currentTimeMillis()
            val updated = current.copy(
                info = current.info.copy(
                    progressPercent = snapshot.progressPercent,
                    decodedBytes = snapshot.decodedBytes,
                    sentBytes = snapshot.sentBytes,
                    totalEstimatedBytes = snapshot.totalEstimatedBytes,
                    segmentCount = snapshot.segmentCount,
                    confirmedChars = snapshot.confirmedChars,
                    eofSent = snapshot.eofSent,
                    updatedAtMs = now,
                    statusMessage = snapshot.statusText.lineSequence().firstOrNull().orEmpty(),
                    resultUri = if (snapshot.confirmedChars > 0) {
                        TranscriptContentProvider.transcriptUriString(jobId)
                    } else {
                        current.info.resultUri
                    }
                )
            )
            activeJobRecord = updated
            // Persist metadata at a throttled cadence to avoid 2x/sec flash writes on multi-hour jobs.
            if (now - lastProgressPersistMs >= PROGRESS_PERSIST_INTERVAL_MS ||
                updated.info.eofSent != current.info.eofSent
            ) {
                lastProgressPersistMs = now
                jobStore.save(updated)
            }
            broadcastUpdate(updated)
            enterOrUpdateForeground(updated.info, force = false)
        }

        override fun onSegment(text: String, segmentCount: Int, confirmedChars: Int, afterEof: Boolean) {
            val jobId = activeJobId ?: return
            // Once the new attempt has confirmed output, any backup from an interrupted prior attempt is obsolete.
            runCatching { jobStore.previousTranscriptFile(jobId).delete() }
            val current = activeJobRecord ?: jobStore.load(jobId) ?: return
            val now = System.currentTimeMillis()
            val updated = current.copy(
                info = current.info.copy(
                    segmentCount = segmentCount,
                    confirmedChars = confirmedChars,
                    updatedAtMs = now,
                    resultUri = TranscriptContentProvider.transcriptUriString(jobId)
                )
            )
            activeJobRecord = updated
            lastProgressPersistMs = now
            jobStore.save(updated)
            broadcastUpdate(updated)
        }

        override fun onFinished(outcome: TranscriptionEngine.Outcome) {
            val jobId = activeJobId ?: return
            val current = activeJobRecord ?: jobStore.load(jobId)
            val diagnostics = activeDiagnostics
            activeJobId = null
            activeJobRecord = null
            activeDiagnostics = null
            ActiveSessionCoordinator.release(ActiveSessionCoordinator.Owner.SERVICE)

            if (current != null) {
                val transcriptFile = jobStore.transcriptFile(jobId)
                val prevFile = jobStore.previousTranscriptFile(jobId)
                if ((!transcriptFile.isFile || transcriptFile.length() == 0L) &&
                    prevFile.isFile && prevFile.length() > 0L
                ) {
                    runCatching { prevFile.renameTo(transcriptFile) }
                } else {
                    runCatching { prevFile.delete() }
                }

                val hasTranscript = transcriptFile.isFile && transcriptFile.length() > 0L
                val diagFile = jobStore.diagnosticsFile(jobId)
                if (diagnostics != null) {
                    runCatching {
                        diagFile.writeText(diagnostics.fullText(), Charsets.UTF_8)
                    }
                }
                val hasDiag = diagFile.isFile && diagFile.length() > 0L

                val finalState = when {
                    outcome.cancelled -> TranscriptionJobInfo.STATE_CANCELLED
                    outcome.complete -> TranscriptionJobInfo.STATE_SUCCEEDED
                    hasTranscript -> TranscriptionJobInfo.STATE_INCOMPLETE
                    else -> TranscriptionJobInfo.STATE_FAILED
                }
                val now = System.currentTimeMillis()
                val finalRecord = current.copy(
                    stagedInputPath = null,
                    info = current.info.copy(
                        state = finalState,
                        progressPercent = if (finalState == TranscriptionJobInfo.STATE_SUCCEEDED) 100 else current.info.progressPercent,
                        sentBytes = outcome.sentBytes,
                        totalEstimatedBytes = outcome.totalBytes,
                        segmentCount = outcome.segmentCount,
                        confirmedChars = outcome.confirmedChars,
                        eofSent = outcome.eofSent,
                        updatedAtMs = now,
                        finishedAtMs = now,
                        resultUri = if (hasTranscript) TranscriptContentProvider.transcriptUriString(jobId) else null,
                        diagnosticsUri = if (hasDiag) TranscriptContentProvider.diagnosticsUriString(jobId) else null,
                        statusMessage = outcome.reason,
                        errorMessage = if (finalState == TranscriptionJobInfo.STATE_SUCCEEDED || finalState == TranscriptionJobInfo.STATE_CANCELLED) {
                            null
                        } else {
                            outcome.reason
                        }
                    )
                )
                jobStore.deleteStagedInput(jobId)
                jobStore.save(finalRecord)
                jobStore.pruneOldTerminal()
                broadcastUpdate(finalRecord)
            }
            mainHandler.post { processNext() }
        }
    }

    private fun failJobImmediately(
        record: JobStore.JobRecord,
        diagnostics: DiagnosticsLogger,
        reason: String
    ) {
        diagnostics.log("失敗: $reason")
        val jobId = record.info.jobId
        val diagFile = jobStore.diagnosticsFile(jobId)
        runCatching { diagFile.writeText(diagnostics.fullText(), Charsets.UTF_8) }
        val hasDiag = diagFile.isFile && diagFile.length() > 0L
        val now = System.currentTimeMillis()
        val failed = record.copy(
            stagedInputPath = null,
            info = record.info.copy(
                state = TranscriptionJobInfo.STATE_FAILED,
                updatedAtMs = now,
                finishedAtMs = now,
                diagnosticsUri = if (hasDiag) TranscriptContentProvider.diagnosticsUriString(jobId) else null,
                statusMessage = reason,
                errorMessage = reason
            )
        )
        jobStore.deleteStagedInput(jobId)
        jobStore.save(failed)
        jobStore.pruneOldTerminal()
        ActiveSessionCoordinator.release(ActiveSessionCoordinator.Owner.SERVICE)
        broadcastUpdate(failed)
        mainHandler.post { processNext() }
    }

    private fun requestCancelJob(jobId: String, reason: String): Boolean {
        val current = jobStore.load(jobId) ?: return false
        if (current.info.isTerminal) return false
        if (current.info.state == TranscriptionJobInfo.STATE_QUEUED) {
            val now = System.currentTimeMillis()
            val cancelled = current.copy(
                stagedInputPath = null,
                info = current.info.copy(
                    state = TranscriptionJobInfo.STATE_CANCELLED,
                    updatedAtMs = now,
                    finishedAtMs = now,
                    statusMessage = reason
                )
            )
            jobStore.deleteStagedInput(jobId)
            jobStore.save(cancelled)
            broadcastUpdate(cancelled)
            mainHandler.post {
                if (activeJobId == null && !jobStore.hasPendingOrRunning()) {
                    leaveForegroundIfIdle()
                }
            }
            return true
        }
        if (current.info.state == TranscriptionJobInfo.STATE_RUNNING) {
            mainHandler.post {
                if (activeJobId == jobId && engine.isRunning) {
                    engine.cancel(reason)
                }
            }
            return true
        }
        return false
    }

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }.getOrNull()

    private fun stageInputStream(jobId: String, displayName: String, input: InputStream): String {
        val target = jobStore.stagedInputFile(jobId, displayName)
        target.parentFile?.mkdirs()
        var total = 0L
        try {
            FileOutputStream(target).use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n > 0) {
                        out.write(buf, 0, n)
                        total += n
                    }
                }
                out.flush()
            }
            require(total > 0L) { "入力音声が空です" }
            return target.absolutePath
        } catch (e: Exception) {
            runCatching { target.delete() }
            throw e
        }
    }

    private fun resolveInputUri(record: JobStore.JobRecord): Uri? {
        record.stagedInputPath?.let { path ->
            val file = File(path)
            if (file.isFile && file.length() > 0L) return Uri.fromFile(file)
        }
        return record.sourceUriString?.let { Uri.parse(it) }
    }

    private fun canAccess(record: JobStore.JobRecord, callerUid: Int): Boolean =
        callerUid == Process.myUid() || record.callerUid == callerUid

    private fun grantReadToUid(callerUid: Int, uri: Uri) {
        val packages = packageManager.getPackagesForUid(callerUid) ?: return
        for (pkg in packages) {
            grantUriPermission(pkg, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private fun broadcastUpdate(record: JobStore.JobRecord) {
        val count = callbacks.beginBroadcast()
        try {
            for (i in 0 until count) {
                val cookieUid = callbacks.getBroadcastCookie(i) as? Int ?: -1
                if (canAccess(record, cookieUid)) {
                    runCatching {
                        callbacks.getBroadcastItem(i).onJobUpdated(record.info)
                    }
                }
            }
        } finally {
            callbacks.finishBroadcast()
        }
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            "バックグラウンド文字起こし",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "外部アプリから依頼された文字起こしジョブの進捗を表示します"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun enterOrUpdateForeground(job: TranscriptionJobInfo, force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && inForeground && now - lastNotificationUpdateMs < 1_000L) return
        lastNotificationUpdateMs = now

        val notification = buildNotification(job)
        if (!inForeground) {
            val started = runCatching {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                )
                true
            }.getOrDefault(false)
            inForeground = started
        }
        if (inForeground) {
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(job: TranscriptionJobInfo): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val cancelIntent = PendingIntent.getService(
            this,
            job.jobId.hashCode(),
            cancelJobIntent(this, job.jobId),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val detail = buildString {
            append(job.displayName)
            if (job.segmentCount > 0) {
                append(" / 確定 ")
                append(job.segmentCount)
                append(" 件")
            }
            if (job.eofSent) {
                append(" (EOF後認識中)")
            }
        }
        return Notification.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_transcribe)
            .setContentTitle("Local Transcriber: 文字起こし処理中")
            .setContentText(detail)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .setProgress(100, job.progressPercent.coerceIn(0, 100), job.eofSent || job.progressPercent == 0)
            .addAction(
                Notification.Action.Builder(null, "中断", cancelIntent).build()
            )
            .build()
    }

    private fun leaveForegroundIfIdle() {
        if (inForeground) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            inForeground = false
        }
        stopSelf()
    }

    companion object {
        const val ACTION_BIND = "jp.oquno.localtranscriber.action.TRANSCRIBE_SERVICE"
        const val ACTION_RESUME_QUEUE = "jp.oquno.localtranscriber.action.RESUME_QUEUE"
        const val ACTION_CANCEL_JOB = "jp.oquno.localtranscriber.action.CANCEL_JOB"
        const val EXTRA_JOB_ID = "jp.oquno.localtranscriber.extra.JOB_ID"

        private const val NOTIFICATION_CHANNEL_ID = "transcription_jobs"
        private const val NOTIFICATION_ID = 1001
        private const val PROGRESS_PERSIST_INTERVAL_MS = 10_000L

        fun resumeQueueIntent(context: Context): Intent =
            Intent(context, TranscriptionService::class.java).setAction(ACTION_RESUME_QUEUE)

        fun cancelJobIntent(context: Context, jobId: String): Intent =
            Intent(context, TranscriptionService::class.java)
                .setAction(ACTION_CANCEL_JOB)
                .putExtra(EXTRA_JOB_ID, jobId)
    }
}
