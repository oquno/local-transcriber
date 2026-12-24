package jp.oquno.localtranscriber

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.OpenableColumns
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var sourceView: TextView
    private lateinit var status: TextView
    private lateinit var autosaveView: TextView
    private lateinit var logView: TextView
    private lateinit var resultView: TextView
    private lateinit var partialView: TextView
    private lateinit var startButton: Button
    private lateinit var pickButton: Button
    private lateinit var recoverButton: Button
    private lateinit var cancelButton: Button
    private lateinit var saveButton: Button
    private lateinit var logButton: Button
    private lateinit var checkButton: Button
    private lateinit var pace: CheckBox
    private var source: Uri? = null
    private var sourceName = "audio"
    private var active: Run? = null
    private lateinit var diagnostics: DiagnosticsLogger
    private var pendingExport: String? = null
    private var supportRecognizer: SpeechRecognizer? = null

    private class Run(
        val paced: Boolean,
        val transcriptWriter: TranscriptStore.SessionWriter
    ) {
        val cancelled = AtomicBoolean(false)
        val queue = BoundedPcmQueue()
        val started = SystemClock.elapsedRealtime()
        @Volatile var decodeStarted = 0L
        @Volatile var decodeFinishedAt = 0L
        @Volatile var recognizeStarted = 0L
        @Volatile var durationUs = 0L
        @Volatile var estimatedPcmBytes = 0L
        @Volatile var decodedBytes = 0L
        @Volatile var decodedMediaUs = 0L
        @Volatile var totalDecodedBytes = 0L
        @Volatile var sent = 0L
        @Volatile var lastWrite = started
        @Volatile var eofAt = 0L
        @Volatile var lastRecognitionActivityAt = started
        var lastSummaryAt = started
        var lastPartialText = ""
        var reader: ParcelFileDescriptor? = null
        var recognizer: SpeechRecognizer? = null
        var segmentCount = 0
        var afterEofSegmentCount = 0
        var confirmedChars = 0
        var ready = false

        fun effectiveTotalBytes(): Long = when {
            decodeFinishedAt > 0L -> totalDecodedBytes
            estimatedPcmBytes > 0L -> maxOf(estimatedPcmBytes, decodedBytes, sent)
            else -> maxOf(decodedBytes, sent)
        }

        fun audioDurationMs(): Long = when {
            totalDecodedBytes > 0L -> (totalDecodedBytes * 1000L) / PcmDecoder.BYTES_PER_SECOND
            durationUs > 0L -> durationUs / 1000L
            decodedBytes > 0L -> (decodedBytes * 1000L) / PcmDecoder.BYTES_PER_SECOND
            else -> 0L
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Clean up legacy temporary PCM files left by older versions.
        cacheDir.listFiles()?.filter { it.name.startsWith("transcribe-") && it.extension == "pcm" }
            ?.forEach { it.delete() }
        TranscriptStore.pruneOld(filesDir)

        diagnostics = DiagnosticsLogger()
        val basePadding = (16 * resources.displayMetrics.density).toInt()
        val scroll = ScrollView(this).apply {
            clipToPadding = false
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(basePadding, basePadding, basePadding, basePadding)
        }
        scroll.addView(root)
        setContentView(scroll)

        // Prevent top/bottom content from being obscured by status/navigation bars or display cutouts
        // under edge-to-edge enforcement (Android 15/16/17+).
        window.insetsController?.setSystemBarsAppearance(
            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS,
            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
        )
        scroll.setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsets.CONSUMED
        }
        scroll.requestApplyInsets()

        fun label(text: String, size: Float = 14f): TextView =
            TextView(this).apply { this.text = text; textSize = size; root.addView(this) }
        fun button(text: String, action: () -> Unit): Button =
            Button(this).apply { this.text = text; setOnClickListener { action() }; root.addView(this) }

        label("Local Transcriber", 25f)
        label("標準オンデバイス音声認識 / 日本語 (ja-JP)")
        label("検証用：機内モードで、マイクに話しかけずに実行してください。")
        sourceView = label("音声ファイル未選択")
        pickButton = button("音声ファイルを選択") { pick() }
        checkButton = button("オンデバイス・日本語の対応状態を確認") { checkSupport() }
        recoverButton = button("保存済みの結果を回収") { showSavedTranscriptsDialog() }
        pace = CheckBox(this).apply {
            text = "実時間相当の速度でPCMを送る（低速互換モード）"
            root.addView(this)
        }
        startButton = button("文字起こし開始") { requestStart() }
        cancelButton = button("中断") { active?.let { finishRun(it, "ユーザーによる中断", false) } }
        status = label("待機中", 15f)
        label("確定した文字起こし", 18f)
        autosaveView = label("逐次自動保存: 待機中", 12f)
        resultView = label("").apply { setTextIsSelectable(true); minLines = 3 }
        partialView = label("")
        saveButton = button("文字起こしをTXTに保存") { export(resultView.text.toString(), baseName() + ".txt") }
        label("診断ログ", 18f)
        logView = label("").apply { setTextIsSelectable(true) }
        logButton = button("診断ログをTXTに保存") { export(diagnostics.fullText(), baseName() + ".diagnostics.txt") }

        log("端末: ${Build.MANUFACTURER} ${Build.MODEL}; Android ${Build.VERSION.RELEASE}; API ${Build.VERSION.SDK_INT}")
        log("オンデバイス利用可: ${SpeechRecognizer.isOnDeviceRecognitionAvailable(this)}")
        val savedCount = TranscriptStore.listSaved(filesDir).size
        if (savedCount > 0) {
            log("回収可能な逐次保存ファイルが $savedCount 件あります（「保存済みの結果を回収」から復元可能）")
        }
        updateButtons()
        receive(intent)
    }

    private fun receive(intent: Intent) {
        if (intent.action == Intent.ACTION_SEND) {
            val uri = intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            if (uri != null && active == null) select(uri)
        }
    }

    private fun pick() {
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            type = "audio/*"
            addCategory(Intent.CATEGORY_OPENABLE)
            // Some providers mislabel audio; allow all files and validate by media track.
            type = "*/*"
        }, PICK)
    }

    private fun select(uri: Uri) {
        source = uri
        sourceName = runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        }.getOrNull() ?: "audio"
        sourceView.text = sourceName
        resultView.text = ""
        partialView.text = ""
        autosaveView.text = "逐次自動保存: 開始時に自動作成されます"
        status.text = "選択済み"
        log("選択: $sourceName")
        updateButtons()
    }

    private fun baseName() = sourceName.substringBeforeLast('.', sourceName)
        .replace(Regex("[/\\\\]"), "_").ifBlank { "audio" }

    private fun export(text: String, name: String) {
        pendingExport = text
        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            type = "text/plain"
            addCategory(Intent.CATEGORY_OPENABLE)
            putExtra(Intent.EXTRA_TITLE, name)
        }, EXPORT)
    }

    private fun showSavedTranscriptsDialog() {
        if (active != null) return
        val saved = TranscriptStore.listSaved(filesDir)
        if (saved.isEmpty()) {
            Toast.makeText(this, "保存済みの結果はありません", Toast.LENGTH_SHORT).show()
            updateButtons()
            return
        }
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val labels = saved.map { item ->
            val dt = fmt.format(Date(item.lastModified))
            val preview = if (item.preview.isNotEmpty()) "\n  「${item.preview}」" else ""
            "${item.displayName}\n  $dt / ${item.lineCount}行 / ${formatBytes(item.sizeBytes)}$preview"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("逐次保存された結果を回収")
            .setItems(labels) { _, which ->
                val chosen = saved[which]
                val content = runCatching { chosen.file.readText(Charsets.UTF_8) }.getOrNull()
                if (content != null) {
                    resultView.text = content
                    partialView.text = ""
                    sourceName = chosen.displayName.substringAfter('_', chosen.displayName)
                    autosaveView.text = "回収済み: ${chosen.displayName} (${chosen.lineCount}行)"
                    status.text = "保存済みの結果を読み込みました（「文字起こしをTXTに保存」で外部出力可能）"
                    log("逐次保存結果を回収: ${chosen.displayName} (${chosen.lineCount}行, ${formatBytes(chosen.sizeBytes)})")
                    updateButtons()
                } else {
                    log("保存結果の読み込み失敗: ${chosen.displayName}")
                }
            }
            .setNegativeButton("閉じる", null)
            .show()
    }

    @Deprecated("Platform Activity result API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == PICK && resultCode == RESULT_OK) {
            data?.data?.let { uri ->
                runCatching {
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                select(uri)
            }
        } else if (requestCode == EXPORT) {
            val snapshot = pendingExport
            pendingExport = null
            if (resultCode == RESULT_OK && data?.data != null && snapshot != null) {
                runCatching {
                    contentResolver.openOutputStream(data.data!!, "wt")?.use {
                        it.write(snapshot.toByteArray(Charsets.UTF_8))
                    } ?: error("出力先を開けません")
                }.onSuccess { Toast.makeText(this, "保存しました", Toast.LENGTH_SHORT).show() }
                    .onFailure { log("保存失敗: ${it.message}") }
            }
        }
    }

    private fun intentForRecognition() = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ja-JP")
        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
    }

    private fun checkSupport() {
        if (supportRecognizer != null || active != null) return
        if (!SpeechRecognizer.isOnDeviceRecognitionAvailable(this)) {
            log("オンデバイス認識サービスが見つかりません")
            return
        }
        try {
            val r = SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
            supportRecognizer = r
            updateButtons()
            fun done(message: String) {
                if (supportRecognizer !== r) return
                log(message)
                r.destroy()
                supportRecognizer = null
                updateButtons()
            }
            r.checkRecognitionSupport(intentForRecognition(), mainExecutor, object : RecognitionSupportCallback {
                override fun onSupportResult(s: RecognitionSupport) {
                    done(
                        "言語対応: installed=${s.installedOnDeviceLanguages}; " +
                            "supported=${s.supportedOnDeviceLanguages}; pending=${s.pendingOnDeviceLanguages}"
                    )
                }
                override fun onError(error: Int) = done("対応確認エラー: ${errorName(error)} ($error)")
            })
            handler.postDelayed({ done("対応確認: タイムアウト") }, 15_000)
        } catch (e: Exception) {
            supportRecognizer?.destroy()
            supportRecognizer = null
            log("対応確認失敗: ${e.message}")
            updateButtons()
        }
    }

    private fun requestStart() {
        if (active != null || source == null) return
        if (!SpeechRecognizer.isOnDeviceRecognitionAvailable(this)) {
            log("端末内認識サービスなし。クラウドへのフォールバックはしません。")
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MIC)
            return
        }
        startRun()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == MIC) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startRun()
            else log("RECORD_AUDIO が拒否されました。SpeechRecognizer の利用に必要です。")
        }
    }

    private fun startRun() {
        val uri = source ?: return
        if (active != null || supportRecognizer != null) return
        val writer = try {
            TranscriptStore.startSession(filesDir, baseName())
        } catch (e: Exception) {
            log("逐次保存ファイル準備失敗: ${e.message}")
            return
        }

        val run = Run(pace.isChecked, writer)
        active = run
        diagnostics.resetSessionCounters()
        resultView.text = ""
        partialView.text = ""
        autosaveView.text = "逐次自動保存先: ${writer.file.name} (確定セグメントごとに保存)"
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        status.text = "音声ファイルを解析中..."
        log("----- 開始 (ストリーミング): ${if (run.paced) "実時間相当" else "最速送信"} -----")
        log("逐次保存先: ${writer.file.absolutePath}")
        updateButtons()

        Thread({
            try {
                val info = PcmDecoder.probe(this, uri)
                if (run.cancelled.get()) return@Thread
                run.durationUs = info.durationUs
                run.estimatedPcmBytes = info.estimatedPcmBytes
                handler.post {
                    if (active === run) {
                        val durStr = if (info.durationUs > 0L) formatDuration(info.durationUs / 1_000_000.0) else "不明"
                        log("解析完了: ${info.mime}, 推定音声長=$durStr (推定PCM=${formatBytes(info.estimatedPcmBytes)})")
                        startStreamingRecognition(run, uri)
                    }
                }
            } catch (e: Exception) {
                handler.post {
                    if (active === run) finishRun(run, "音声解析失敗: ${e.message}", false)
                }
            }
        }, "pcm-probe").start()
    }

    private fun startStreamingRecognition(run: Run, uri: Uri) {
        var writer: ParcelFileDescriptor? = null
        try {
            val pipe = ParcelFileDescriptor.createPipe()
            run.reader = pipe[0]
            val writeEnd = pipe[1]
            writer = writeEnd

            val r = SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
            run.recognizer = r
            r.setRecognitionListener(listener(run))
            val request = intentForRecognition().apply {
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0])
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, PcmDecoder.RATE)
                putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
            }
            val now = SystemClock.elapsedRealtime()
            run.recognizeStarted = now
            run.decodeStarted = now
            run.lastWrite = now
            run.lastRecognitionActivityAt = now
            run.lastSummaryAt = now
            r.startListening(request)
            log("startListening: on-device / EXTRA_AUDIO_SOURCE / EXTRA_SEGMENTED_SESSION / ストリーミング並行処理")

            Thread({ decodeToQueue(run, uri) }, "pcm-decoder").start()
            Thread({ feedFromQueue(run, writeEnd) }, "pcm-pipe").start()
            writer = null // Feed worker owns the write end from here.
            tick(run)
        } catch (e: Exception) {
            runCatching { writer?.close() }
            run.queue.cancel()
            finishRun(run, "認識開始失敗: ${e.message}", false)
        }
    }

    private fun decodeToQueue(run: Run, uri: Uri) {
        try {
            val decoded = PcmDecoder.decodeStream(
                context = this,
                uri = uri,
                sink = { data, offset, length ->
                    if (run.cancelled.get()) false else run.queue.write(data, offset, length)
                },
                cancelled = { run.cancelled.get() },
                onProgress = { progress ->
                    run.decodedBytes = progress.decodedBytes
                    if (progress.mediaPositionUs > run.decodedMediaUs) {
                        run.decodedMediaUs = progress.mediaPositionUs
                    }
                },
                log = { message -> handler.post { if (active === run) log(message) } }
            )
            // Publish totals before queue.finish() so the consumer observes them via queue lock happens-before.
            run.decodedBytes = decoded.bytes
            run.totalDecodedBytes = decoded.bytes
            run.decodeFinishedAt = SystemClock.elapsedRealtime()
            run.queue.finish()

            val decodeSec = elapsed(run.decodeStarted)
            handler.post {
                if (active === run) {
                    log(
                        "PCM変換完了: ${decoded.bytes} bytes (${seconds(decoded.bytes)} 秒) / " +
                            "変換 $decodeSec 秒 / キュー最大 ${formatBytes(run.queue.peakBufferedBytes())}"
                    )
                }
            }
        } catch (e: Exception) {
            run.queue.fail(e)
            if (!run.cancelled.get()) {
                handler.post {
                    if (active === run) finishRun(run, "PCM変換失敗: ${e.message}", false)
                }
            }
        }
    }

    private fun feedFromQueue(run: Run, fd: ParcelFileDescriptor) {
        try {
            fd.use { writeEnd ->
                val raw = writeEnd.fileDescriptor
                val flags = Os.fcntlInt(raw, OsConstants.F_GETFL, 0)
                Os.fcntlInt(raw, OsConstants.F_SETFL, flags or OsConstants.O_NONBLOCK)
                val buffer = ByteArray(3200) // 100 ms PCM.
                while (!run.cancelled.get()) {
                    val n = run.queue.read(buffer, 0, buffer.size)
                    if (n < 0) break
                    var offset = 0
                    while (offset < n && !run.cancelled.get()) {
                        if (run.paced) {
                            val due = run.recognizeStarted + run.sent * 1000 / PcmDecoder.BYTES_PER_SECOND
                            val wait = due - SystemClock.elapsedRealtime()
                            if (wait > 0) Thread.sleep(minOf(wait, 100))
                            if (SystemClock.elapsedRealtime() < due) continue
                        }
                        try {
                            val written = Os.write(raw, buffer, offset, n - offset)
                            if (written > 0) {
                                offset += written
                                run.sent += written
                                run.lastWrite = SystemClock.elapsedRealtime()
                            } else {
                                Thread.sleep(20)
                            }
                        } catch (e: ErrnoException) {
                            if (e.errno == OsConstants.EAGAIN || e.errno == OsConstants.EINTR) {
                                Thread.sleep(20)
                            } else {
                                throw e
                            }
                        }
                    }
                }
                // Set before closing the writer, which can immediately trigger a terminal callback.
                if (!run.cancelled.get() && run.decodeFinishedAt > 0L && run.sent == run.totalDecodedBytes) {
                    run.eofAt = SystemClock.elapsedRealtime()
                }
            }
            if (!run.cancelled.get() && run.eofAt > 0L) {
                handler.post {
                    if (active === run) {
                        diagnostics.flushSummary("EOF前集約", extra = "PCM転送=${seconds(run.sent)}秒")
                        log("PCM送信完了・EOF: ${run.sent}/${run.totalDecodedBytes} bytes (終了通知 onEndOfSegmentedSession 待ち)")
                        renderLog()
                    }
                }
            }
        } catch (e: Exception) {
            run.queue.cancel()
            if (!run.cancelled.get()) {
                handler.post {
                    if (active === run) finishRun(run, "PCM送信失敗: ${e.message}", false)
                }
            }
        }
    }

    private fun tick(run: Run) {
        if (active !== run) return
        val now = SystemClock.elapsedRealtime()

        // Periodically flush aggregated recognition event counts to keep logs compact and informative.
        if (now - run.lastSummaryAt >= SUMMARY_INTERVAL_MS && diagnostics.hasPendingAggregates()) {
            run.lastSummaryAt = now
            val phase = if (run.eofAt > 0L) "認識継続中(EOF後)" else "転送・認識中"
            diagnostics.flushSummary(
                "定期集約($phase)",
                extra = "PCM変換=${seconds(run.decodedBytes)}秒, 転送=${seconds(run.sent)}秒, キュー=${formatBytes(run.queue.currentBufferedBytes())}"
            )
            renderLog()
        }

        status.text = buildProgressText(run, now)

        val decision = TimeoutPolicy.evaluate(
            TimeoutPolicy.Snapshot(
                nowMs = now,
                recognizeStartedMs = run.recognizeStarted,
                sentBytes = run.sent,
                lastWriteMs = run.lastWrite,
                eofAtMs = run.eofAt,
                lastRecognitionActivityMs = run.lastRecognitionActivityAt,
                audioDurationMs = run.audioDurationMs()
            )
        )
        when (decision) {
            is TimeoutPolicy.Decision.Timeout -> finishRun(run, decision.reason, false)
            TimeoutPolicy.Decision.Continue -> handler.postDelayed({ tick(run) }, 500)
        }
    }

    private fun buildProgressText(run: Run, now: Long): String {
        val elapsedSec = (now - run.started) / 1000.0
        val phaseLine = when {
            run.eofAt > 0L -> "状態: PCM転送完了・音声認識処理中（終了通知待ち）"
            run.decodeFinishedAt > 0L -> "状態: PCM変換完了・パイプ転送/音声認識中"
            else -> "状態: PCM変換・転送・音声認識を並行処理中"
        }

        val decodeLine = buildString {
            append("PCM変換: ")
            if (run.decodeFinishedAt > 0L) {
                val totalSec = run.totalDecodedBytes / PcmDecoder.BYTES_PER_SECOND.toDouble()
                val decodeDur = (run.decodeFinishedAt - run.decodeStarted) / 1000.0
                append("完了 (${formatDuration(totalSec)}, ${formatBytes(run.totalDecodedBytes)}, 所要 ${formatDuration(decodeDur)})")
            } else {
                val decodedSec = run.decodedBytes / PcmDecoder.BYTES_PER_SECOND.toDouble()
                val ratio = computeDecodeRatio(run)
                if (ratio != null) {
                    val pct = (ratio * 100.0).toInt().coerceIn(0, 99)
                    val totalSec = run.durationUs / 1_000_000.0
                    val decodeElapsed = ((now - run.decodeStarted).coerceAtLeast(1L)) / 1000.0
                    append("$pct% (${formatDuration(decodedSec)} / ${formatDuration(totalSec)})")
                    if (ratio >= 0.01) {
                        val etaSec = decodeElapsed * (1.0 - ratio) / ratio
                        append(" / 残り約 ${formatDuration(etaSec)}")
                    }
                } else {
                    append("${formatDuration(decodedSec)} 変換済")
                }
                if (run.queue.isWriterBlocked()) {
                    append(" [認識側待ち]")
                }
            }
        }

        val transferLine = buildString {
            append("PCM転送: ")
            if (run.eofAt > 0L) {
                val totalSec = run.sent / PcmDecoder.BYTES_PER_SECOND.toDouble()
                val afterEofSec = (now - run.eofAt) / 1000.0
                append("完了 100% (${formatDuration(totalSec)} / EOF送信から ${formatDuration(afterEofSec)})")
            } else {
                val denom = run.effectiveTotalBytes().coerceAtLeast(1L)
                val pct = ((100.0 * run.sent) / denom).toInt().coerceIn(0, 100)
                val sentSec = run.sent / PcmDecoder.BYTES_PER_SECOND.toDouble()
                append("$pct% (${formatDuration(sentSec)} 送信済 / バッファ ${formatBytes(run.queue.currentBufferedBytes())})")
            }
        }

        val recognitionLine = buildString {
            append("音声認識: 確定 ${run.segmentCount} セグメント (${run.confirmedChars} 文字)")
            if (run.eofAt > 0L) {
                val lastAct = maxOf(run.eofAt, run.lastRecognitionActivityAt)
                val idleSec = ((now - lastAct).coerceAtLeast(0L)) / 1000L
                append(" / EOF後追加 ${run.afterEofSegmentCount} 件 / 最終進捗 ${idleSec}秒前")
            }
        }

        val timeLine = "経過時間: ${formatDuration(elapsedSec)}"
        return "$phaseLine\n$decodeLine\n$transferLine\n$recognitionLine\n$timeLine"
    }

    private fun computeDecodeRatio(run: Run): Double? {
        if (run.durationUs > 0L) {
            val byMedia = if (run.decodedMediaUs > 0L) {
                run.decodedMediaUs.toDouble() / run.durationUs.toDouble()
            } else -1.0
            val byBytes = if (run.estimatedPcmBytes > 0L) {
                run.decodedBytes.toDouble() / run.estimatedPcmBytes.toDouble()
            } else -1.0
            val r = maxOf(byMedia, byBytes)
            if (r >= 0.0) return r.coerceIn(0.0, 1.0)
        }
        return null
    }

    private fun listener(run: Run) = object : RecognitionListener {
        private fun current() = active === run
        private fun markActivity() {
            run.lastRecognitionActivityAt = SystemClock.elapsedRealtime()
        }

        override fun onReadyForSpeech(params: Bundle?) {
            if (!current()) return
            run.ready = true
            markActivity()
            log("onReadyForSpeech")
        }

        override fun onBeginningOfSpeech() {
            if (!current()) return
            markActivity()
            diagnostics.recordSpeechStart()
            renderLog()
        }

        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}

        override fun onEndOfSpeech() {
            if (!current()) return
            markActivity()
            diagnostics.recordSpeechEnd(run.sent, run.effectiveTotalBytes())
            renderLog()
        }

        override fun onError(error: Int) {
            if (current()) finishRun(run, "onError: ${errorName(error)} ($error)", false)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            if (!current()) return
            val text = best(partialResults)
            diagnostics.recordPartial()
            if (text.isNotBlank() && text != run.lastPartialText) {
                run.lastPartialText = text
                markActivity()
            }
            partialView.text = if (text.isNotBlank()) "暫定: $text" else ""
        }

        override fun onResults(results: Bundle?) {
            if (!current()) return
            markActivity()
            val text = best(results)
            if (run.segmentCount == 0) {
                appendResult(run, text)
            } else {
                log("onResults（既にセグメント受信済み。重複防止のため追加せず）: ${text.take(80)}")
            }
            finishRun(run, "onResults: 通常終了（segmented sessionの終了通知なし）", false)
        }

        override fun onSegmentResults(segmentResults: Bundle) {
            if (!current()) return
            markActivity()
            run.segmentCount++
            run.lastPartialText = ""
            val afterEof = run.eofAt > 0L
            if (afterEof) run.afterEofSegmentCount++
            val text = best(segmentResults)
            appendResult(run, text)
            partialView.text = ""
            diagnostics.recordSegment(run.segmentCount, seconds(run.sent), afterEof, text.trim().length)
            renderLog()
        }

        override fun onEndOfSegmentedSession() {
            if (current()) finishRun(run, "onEndOfSegmentedSession", true)
        }

        override fun onEvent(eventType: Int, params: Bundle?) {
            if (!current()) return
            diagnostics.recordEvent(eventType)
            renderLog()
        }
    }

    private fun best(bundle: Bundle?) =
        bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()

    private fun appendResult(run: Run, s: String) {
        val trimmed = s.trim()
        if (trimmed.isEmpty()) return
        resultView.append(trimmed + "\n")
        run.confirmedChars += trimmed.length
        runCatching {
            run.transcriptWriter.appendSegment(trimmed)
            autosaveView.text = "逐次自動保存済み: ${run.transcriptWriter.file.name} (${run.transcriptWriter.savedSegments}セグメント / ${run.transcriptWriter.savedChars}文字)"
        }.onFailure { e ->
            log("逐次保存失敗: ${e.message}")
        }
    }

    private fun finishRun(run: Run, reason: String, segmentedEnd: Boolean) {
        if (active !== run) return
        val totalBytes = if (run.decodeFinishedAt > 0L) run.totalDecodedBytes else run.decodedBytes
        val complete = segmentedEnd && run.decodeFinishedAt > 0L && run.sent == run.totalDecodedBytes &&
            run.eofAt > 0L && resultView.text.isNotBlank()
        active = null
        run.cancelled.set(true)
        run.queue.cancel()
        runCatching { run.recognizer?.cancel() }
        runCatching { run.recognizer?.destroy() }
        runCatching { run.reader?.close() }
        run.transcriptWriter.deleteIfEmpty()
        TranscriptStore.pruneOld(filesDir)
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        partialView.text = ""

        val now = SystemClock.elapsedRealtime()
        diagnostics.flushSummary("終了前集約")
        val decodeTime = when {
            run.decodeStarted <= 0L -> "-"
            run.decodeFinishedAt > 0L -> String.format(Locale.US, "%.2f", (run.decodeFinishedAt - run.decodeStarted) / 1000.0)
            else -> elapsed(run.decodeStarted) + "(未完了)"
        }
        val recognitionTime = if (run.recognizeStarted > 0L) elapsed(run.recognizeStarted) else "-"
        val totalTimeSec = (now - run.started).coerceAtLeast(1L) / 1000.0
        val audioSec = totalBytes / PcmDecoder.BYTES_PER_SECOND.toDouble()
        val rtRecog = if (run.recognizeStarted > 0L && totalBytes > 0L) {
            String.format(Locale.US, "%.2fx", audioSec / ((now - run.recognizeStarted).coerceAtLeast(1L) / 1000.0))
        } else "-"
        val rtTotal = if (totalBytes > 0L) {
            String.format(Locale.US, "%.2fx", audioSec / totalTimeSec)
        } else "-"

        log("終了理由: $reason")
        log("送信 ${run.sent}/$totalBytes bytes; EOF=${run.eofAt > 0L}; ready=${run.ready}; segments=${run.segmentCount} (EOF後=${run.afterEofSegmentCount})")
        log(diagnostics.sessionTotalsLine())
        log(
            "ストリーミング統計: 一時PCMファイル=0 bytes; " +
                "キュー最大=${formatBytes(run.queue.peakBufferedBytes())} / ${formatBytes(run.queue.capacity.toLong())}"
        )
        log("総時間 ${elapsed(run.started)} 秒 / 変換 $decodeTime 秒 / 認識 $recognitionTime 秒 / 音声÷総時間 $rtTotal / 音声÷認識 $rtRecog")
        if (run.transcriptWriter.savedSegments > 0) {
            log("逐次保存ファイル: ${run.transcriptWriter.file.name} (${run.transcriptWriter.savedSegments}セグメント保存済み・回収可能)")
        }
        log("判定: ${if (complete) "セグメント終了・全PCM送信・結果あり" else "不完全または要確認"}。ファイル内容の認識かは結果を照合してください。")
        status.text = if (complete) {
            "完了（結果の照合が必要）\n確定 ${run.segmentCount} セグメント (${run.confirmedChars} 文字) / 総時間 ${formatDuration(totalTimeSec)}"
        } else {
            "要確認: $reason\n確定 ${run.segmentCount} セグメント (${run.confirmedChars} 文字) / 総時間 ${formatDuration(totalTimeSec)}"
        }
        updateButtons()
    }

    private fun log(s: String) {
        diagnostics.log(s)
        renderLog()
    }

    private fun renderLog() {
        logView.text = diagnostics.recentText()
        logButton.isEnabled = diagnostics.isNotEmpty()
    }

    private fun updateButtons() {
        val idle = active == null && supportRecognizer == null
        pickButton.isEnabled = idle
        startButton.isEnabled = idle && source != null
        checkButton.isEnabled = idle
        recoverButton.isEnabled = idle && TranscriptStore.listSaved(filesDir).isNotEmpty()
        pace.isEnabled = idle
        cancelButton.isEnabled = active != null
        saveButton.isEnabled = active == null && resultView.text.isNotBlank()
        logButton.isEnabled = diagnostics.isNotEmpty()
    }

    override fun onDestroy() {
        active?.let { finishRun(it, "Activity終了", false) }
        supportRecognizer?.destroy()
        supportRecognizer = null
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun seconds(bytes: Long) =
        String.format(Locale.US, "%.2f", bytes / PcmDecoder.BYTES_PER_SECOND.toDouble())

    private fun elapsed(start: Long) =
        String.format(Locale.US, "%.2f", (SystemClock.elapsedRealtime() - start) / 1000.0)

    private fun formatDuration(totalSeconds: Double): String {
        val sec = totalSeconds.toLong().coerceAtLeast(0L)
        val h = sec / 3600
        val m = (sec % 3600) / 60
        val s = sec % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%02d:%02d", m, s)
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    private fun errorName(code: Int) = when (code) {
        1 -> "NETWORK_TIMEOUT"; 2 -> "NETWORK"; 3 -> "AUDIO"; 4 -> "SERVER"
        5 -> "CLIENT"; 6 -> "SPEECH_TIMEOUT"; 7 -> "NO_MATCH"; 8 -> "RECOGNIZER_BUSY"
        9 -> "INSUFFICIENT_PERMISSIONS"; 10 -> "TOO_MANY_REQUESTS"; 11 -> "SERVER_DISCONNECTED"
        12 -> "LANGUAGE_NOT_SUPPORTED"; 13 -> "LANGUAGE_UNAVAILABLE"; 14 -> "CANNOT_CHECK_SUPPORT"
        15 -> "CANNOT_LISTEN_TO_DOWNLOAD_EVENTS"; else -> "UNKNOWN"
    }

    companion object {
        private const val PICK = 1
        private const val EXPORT = 2
        private const val MIC = 3
        private const val SUMMARY_INTERVAL_MS = 30_000L
    }
}
