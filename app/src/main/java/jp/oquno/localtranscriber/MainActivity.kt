package jp.oquno.localtranscriber

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.SpeechRecognizer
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
    private lateinit var jobsButton: Button
    private lateinit var cancelButton: Button
    private lateinit var copyButton: Button
    private lateinit var saveButton: Button
    private lateinit var logButton: Button
    private lateinit var checkButton: Button
    private lateinit var pace: CheckBox
    private var source: Uri? = null
    private var sourceName = "audio"
    private lateinit var engine: TranscriptionEngine
    private lateinit var jobStore: JobStore
    private lateinit var diagnostics: DiagnosticsLogger
    private var activeWriter: TranscriptStore.SessionWriter? = null
    private var pendingExport: String? = null
    private var supportRecognizer: SpeechRecognizer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Clean up legacy temporary PCM files left by older versions.
        cacheDir.listFiles()?.filter { it.name.startsWith("transcribe-") && it.extension == "pcm" }
            ?.forEach { it.delete() }
        TranscriptStore.pruneOld(filesDir)

        diagnostics = DiagnosticsLogger()
        jobStore = JobStore(filesDir)
        engine = TranscriptionEngine(this, engineListener)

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
        val lightBars = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
            WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        window.insetsController?.setSystemBarsAppearance(lightBars, lightBars)
        scroll.setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsets.CONSUMED
        }
        scroll.requestApplyInsets()

        val dp = resources.displayMetrics.density
        fun label(text: String, size: Float = 14f, topMarginDp: Int = 0, bold: Boolean = false): TextView =
            TextView(this).apply {
                this.text = text
                textSize = size
                if (bold) setTypeface(typeface, Typeface.BOLD)
                if (topMarginDp > 0) {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = (topMarginDp * dp).toInt() }
                }
                root.addView(this)
            }
        fun button(text: String, action: () -> Unit): Button =
            Button(this).apply { this.text = text; setOnClickListener { action() }; root.addView(this) }

        label("Local Transcriber", 25f, bold = true).setTextColor(getColor(R.color.brand_primary_dark))
        label("標準オンデバイス音声認識 / 日本語 (ja-JP)")
        label("検証用：機内モードで、マイクに話しかけずに実行してください。", topMarginDp = 4)
        sourceView = label("音声ファイル未選択", topMarginDp = 10, bold = true)
        pickButton = button("音声ファイルを選択") { pick() }
        checkButton = button("オンデバイス・日本語の対応状態を確認") { checkSupport() }
        recoverButton = button("保存済みの結果を回収") { showSavedTranscriptsDialog() }
        jobsButton = button("外部連携ジョブ一覧 (AIDL)") { showBackgroundJobsDialog() }
        pace = CheckBox(this).apply {
            text = "実時間相当の速度でPCMを送る（低速互換モード）"
            root.addView(this)
        }
        startButton = button("文字起こし開始") { requestStart() }
        cancelButton = button("中断") { engine.cancel("ユーザーによる中断") }
        status = label("待機中", 15f, topMarginDp = 10)
        label("確定した文字起こし", 18f, topMarginDp = 14, bold = true).setTextColor(getColor(R.color.brand_primary_dark))
        autosaveView = label("逐次自動保存: 待機中", 12f)
        resultView = label("", topMarginDp = 4).apply { setTextIsSelectable(true); minLines = 3 }
        partialView = label("")
        copyButton = button("文字起こしをコピー") { copyTranscript() }
        saveButton = button("文字起こしをTXTに保存") { export(resultView.text.toString(), baseName() + ".txt") }
        label("診断ログ", 18f, topMarginDp = 14, bold = true).setTextColor(getColor(R.color.brand_primary_dark))
        logView = label("", topMarginDp = 4).apply { setTextIsSelectable(true) }
        logButton = button("診断ログをTXTに保存") { export(diagnostics.fullText(), baseName() + ".diagnostics.txt") }

        log("端末: ${Build.MANUFACTURER} ${Build.MODEL}; Android ${Build.VERSION.RELEASE}; API ${Build.VERSION.SDK_INT}")
        log("オンデバイス利用可: ${SpeechRecognizer.isOnDeviceRecognitionAvailable(this)}")
        val savedCount = TranscriptStore.listSaved(filesDir).size
        if (savedCount > 0) {
            log("回収可能な逐次保存ファイルが $savedCount 件あります（「保存済みの結果を回収」から復元可能）")
        }
        val bgJobs = jobStore.loadAll()
        if (bgJobs.isNotEmpty()) {
            val activeBg = bgJobs.count { !it.info.isTerminal }
            log("外部連携ジョブ: 全 ${bgJobs.size} 件 (未完了 $activeBg 件)")
        }
        updateButtons()
        receive(intent)
    }

    override fun onResume() {
        super.onResume()
        updateButtons()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        receive(intent)
    }

    private fun receive(intent: Intent) {
        val uri = when (intent.action) {
            Intent.ACTION_SEND ->
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                    ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
            Intent.ACTION_VIEW -> intent.data
            else -> null
        }
        if (uri != null && !engine.isRunning) select(uri)
    }

    private fun copyTranscript() {
        val text = resultView.text.toString()
        if (text.isBlank()) return
        val cm = getSystemService(ClipboardManager::class.java) ?: return
        cm.setPrimaryClip(ClipData.newPlainText(baseName(), text))
        Toast.makeText(this, "クリップボードにコピーしました", Toast.LENGTH_SHORT).show()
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
        if (engine.isRunning) return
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
            "${item.displayName}\n  $dt / ${item.lineCount}行 / ${TranscriptionEngine.formatBytes(item.sizeBytes)}$preview"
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
                    log("逐次保存結果を回収: ${chosen.displayName} (${chosen.lineCount}行, ${TranscriptionEngine.formatBytes(chosen.sizeBytes)})")
                    updateButtons()
                } else {
                    log("保存結果の読み込み失敗: ${chosen.displayName}")
                }
            }
            .setNegativeButton("閉じる", null)
            .show()
    }

    private fun showBackgroundJobsDialog() {
        val jobs = jobStore.loadAll()
        if (jobs.isEmpty()) {
            Toast.makeText(this, "外部連携ジョブはまだありません", Toast.LENGTH_SHORT).show()
            return
        }
        val fmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)
        val labels = jobs.map { record ->
            val info = record.info
            val dt = fmt.format(Date(info.updatedAtMs))
            "${info.displayName} [${info.stateLabel()}]\n  $dt / 進捗 ${info.progressPercent}% / 確定 ${info.segmentCount}件 (${info.confirmedChars}文字)"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("外部連携ジョブ一覧 (AIDL)")
            .setItems(labels) { _, which ->
                val chosen = jobs[which]
                showJobActionDialog(chosen)
            }
            .setNeutralButton("待機ジョブを再開") { _, _ ->
                startService(TranscriptionService.resumeQueueIntent(this))
                Toast.makeText(this, "キュー処理を確認しました", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("閉じる", null)
            .show()
    }

    private fun showJobActionDialog(record: JobStore.JobRecord) {
        val info = record.info
        val transcriptFile = jobStore.transcriptFile(info.jobId)
        val hasResult = transcriptFile.isFile && transcriptFile.length() > 0L
        val detail = buildString {
            appendLine("ジョブID: ${info.jobId}")
            appendLine("ファイル名: ${info.displayName}")
            appendLine("状態: ${info.stateLabel()} (${info.progressPercent}%)")
            appendLine("確定: ${info.segmentCount} セグメント / ${info.confirmedChars} 文字")
            appendLine("メッセージ: ${info.statusMessage}")
            info.errorMessage?.let { appendLine("エラー: $it") }
            info.resultUri?.let { appendLine("結果URI: $it") }
        }
        val builder = AlertDialog.Builder(this)
            .setTitle(info.displayName)
            .setMessage(detail)
            .setNegativeButton("閉じる", null)

        if (hasResult && !engine.isRunning) {
            builder.setPositiveButton("結果を画面に読み込む") { _, _ ->
                val text = runCatching { transcriptFile.readText(Charsets.UTF_8) }.getOrNull()
                if (text != null) {
                    resultView.text = text
                    partialView.text = ""
                    sourceName = info.displayName
                    autosaveView.text = "外部ジョブ結果: ${info.jobId}"
                    status.text = "外部連携ジョブの結果を読み込みました"
                    log("外部ジョブ結果を読み込み: ${info.jobId} (${info.confirmedChars}文字)")
                    updateButtons()
                }
            }
        }
        if (!info.isTerminal) {
            builder.setNeutralButton("このジョブを中断") { _, _ ->
                startService(TranscriptionService.cancelJobIntent(this, info.jobId))
                Toast.makeText(this, "中断を要求しました", Toast.LENGTH_SHORT).show()
            }
        }
        builder.show()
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

    private fun checkSupport() {
        if (supportRecognizer != null || engine.isRunning) return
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
            r.checkRecognitionSupport(
                TranscriptionEngine.buildRecognitionIntent(),
                mainExecutor,
                object : RecognitionSupportCallback {
                    override fun onSupportResult(s: RecognitionSupport) {
                        done(
                            "言語対応: installed=${s.installedOnDeviceLanguages}; " +
                                "supported=${s.supportedOnDeviceLanguages}; pending=${s.pendingOnDeviceLanguages}"
                        )
                    }
                    override fun onError(error: Int) =
                        done("対応確認エラー: ${TranscriptionEngine.errorName(error)} ($error)")
                }
            )
            handler.postDelayed({ done("対応確認: タイムアウト") }, 15_000)
        } catch (e: Exception) {
            supportRecognizer?.destroy()
            supportRecognizer = null
            log("対応確認失敗: ${e.message}")
            updateButtons()
        }
    }

    private fun requestStart() {
        if (engine.isRunning || source == null) return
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
        if (engine.isRunning || supportRecognizer != null) return
        if (!ActiveSessionCoordinator.tryAcquire(ActiveSessionCoordinator.Owner.UI)) {
            val msg = "バックグラウンドの外部連携ジョブが処理中です。完了または中断後に実行してください。"
            log(msg)
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            updateButtons()
            return
        }
        val writer = try {
            TranscriptStore.startSession(filesDir, baseName())
        } catch (e: Exception) {
            ActiveSessionCoordinator.release(ActiveSessionCoordinator.Owner.UI)
            log("逐次保存ファイル準備失敗: ${e.message}")
            return
        }

        activeWriter = writer
        resultView.text = ""
        partialView.text = ""
        autosaveView.text = "逐次自動保存先: ${writer.file.name} (確定セグメントごとに保存)"
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val started = engine.start(
            TranscriptionEngine.Config(
                audioUri = uri,
                language = TranscriptionEngine.DEFAULT_LANGUAGE,
                paced = pace.isChecked,
                transcriptWriter = writer,
                diagnostics = diagnostics
            )
        )
        if (!started) {
            activeWriter = null
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            ActiveSessionCoordinator.release(ActiveSessionCoordinator.Owner.UI)
        }
        updateButtons()
    }

    private val engineListener = object : TranscriptionEngine.Listener {
        override fun onProgress(snapshot: TranscriptionEngine.ProgressSnapshot) {
            status.text = snapshot.statusText
        }

        override fun onSegment(text: String, segmentCount: Int, confirmedChars: Int, afterEof: Boolean) {
            resultView.append(text + "\n")
            val writer = activeWriter
            if (writer != null) {
                autosaveView.text = "逐次自動保存済み: ${writer.file.name} (${writer.savedSegments}セグメント / ${writer.savedChars}文字)"
            }
        }

        override fun onPartial(text: String) {
            partialView.text = if (text.isNotBlank()) "暫定: $text" else ""
        }

        override fun onLogUpdated() {
            renderLog()
        }

        override fun onFinished(outcome: TranscriptionEngine.Outcome) {
            activeWriter = null
            ActiveSessionCoordinator.release(ActiveSessionCoordinator.Owner.UI)
            TranscriptStore.pruneOld(filesDir)
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            partialView.text = ""
            status.text = if (outcome.complete) {
                "完了（結果の照合が必要）\n確定 ${outcome.segmentCount} セグメント (${outcome.confirmedChars} 文字) / 総時間 ${TranscriptionEngine.formatDuration(outcome.totalTimeSec)}"
            } else {
                "要確認: ${outcome.reason}\n確定 ${outcome.segmentCount} セグメント (${outcome.confirmedChars} 文字) / 総時間 ${TranscriptionEngine.formatDuration(outcome.totalTimeSec)}"
            }
            renderLog()
            updateButtons()
        }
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
        val idle = !engine.isRunning && supportRecognizer == null
        val savedCount = TranscriptStore.listSaved(filesDir).size
        val jobs = jobStore.loadAll()
        val activeJobs = jobs.count { !it.info.isTerminal }

        pickButton.isEnabled = idle
        startButton.isEnabled = idle && source != null
        checkButton.isEnabled = idle
        recoverButton.isEnabled = idle && savedCount > 0
        recoverButton.text = if (savedCount > 0) "保存済みの結果を回収 ($savedCount 件)" else "保存済みの結果を回収"
        jobsButton.text = when {
            activeJobs > 0 -> "外部連携ジョブ一覧 (AIDL: ${jobs.size}件 / 処理中 $activeJobs 件)"
            jobs.isNotEmpty() -> "外部連携ジョブ一覧 (AIDL: ${jobs.size}件)"
            else -> "外部連携ジョブ一覧 (AIDL)"
        }
        pace.isEnabled = idle
        cancelButton.isEnabled = engine.isRunning
        val hasResult = !engine.isRunning && resultView.text.isNotBlank()
        copyButton.isEnabled = hasResult
        saveButton.isEnabled = hasResult
        logButton.isEnabled = diagnostics.isNotEmpty()
    }

    override fun onDestroy() {
        if (engine.isRunning) {
            engine.cancel("Activity終了")
        }
        ActiveSessionCoordinator.release(ActiveSessionCoordinator.Owner.UI)
        supportRecognizer?.destroy()
        supportRecognizer = null
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    companion object {
        private const val PICK = 1
        private const val EXPORT = 2
        private const val MIC = 3
    }
}
