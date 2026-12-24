package jp.oquno.localtranscriber

import android.Manifest
import android.app.Activity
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
import android.view.View
import android.view.WindowManager
import android.widget.*
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var sourceView: TextView
    private lateinit var status: TextView
    private lateinit var logView: TextView
    private lateinit var resultView: TextView
    private lateinit var partialView: TextView
    private lateinit var startButton: Button
    private lateinit var pickButton: Button
    private lateinit var cancelButton: Button
    private lateinit var saveButton: Button
    private lateinit var logButton: Button
    private lateinit var checkButton: Button
    private lateinit var pace: CheckBox
    private var source: Uri? = null
    private var sourceName = "audio"
    private var active: Run? = null
    private lateinit var diagnostics: StringBuilder
    private var pendingExport: String? = null
    private var supportRecognizer: SpeechRecognizer? = null

    private class Run(val file: File, val paced: Boolean) {
        val cancelled = AtomicBoolean(false)
        val started = SystemClock.elapsedRealtime()
        var recognizeStarted = 0L
        @Volatile var sent = 0L
        @Volatile var lastWrite = started
        @Volatile var eofAt = 0L
        @Volatile var size = 0L
        var reader: ParcelFileDescriptor? = null
        var recognizer: SpeechRecognizer? = null
        var segmentCount = 0
        var ready = false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Cache only; remove PCM left by a previously killed process.
        cacheDir.listFiles()?.filter { it.name.startsWith("transcribe-") && it.extension == "pcm" }
            ?.forEach { it.delete() }
        diagnostics = StringBuilder()
        val scroll = ScrollView(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = (16 * resources.displayMetrics.density).toInt()
            setPadding(p, p, p, p)
        }
        scroll.addView(root)
        setContentView(scroll)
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
        pace = CheckBox(this).apply {
            text = "実時間相当の速度でPCMを送る（低速互換モード）"
            root.addView(this)
        }
        startButton = button("文字起こし開始") { requestStart() }
        cancelButton = button("中断") { active?.let { finishRun(it, "ユーザーによる中断", false) } }
        status = label("待機中", 16f)
        label("確定した文字起こし", 18f)
        resultView = label("").apply { setTextIsSelectable(true); minLines = 3 }
        partialView = label("")
        saveButton = button("文字起こしをTXTに保存") { export(resultView.text.toString(), baseName() + ".txt") }
        label("診断ログ", 18f)
        logView = label("").apply { setTextIsSelectable(true) }
        logButton = button("診断ログをTXTに保存") { export(diagnostics.toString(), baseName() + ".diagnostics.txt") }
        log("端末: ${Build.MANUFACTURER} ${Build.MODEL}; Android ${Build.VERSION.RELEASE}; API ${Build.VERSION.SDK_INT}")
        log("オンデバイス利用可: ${SpeechRecognizer.isOnDeviceRecognitionAvailable(this)}")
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
        resultView.text = ""; partialView.text = ""
        status.text = "選択済み"
        log("選択: $sourceName")
        updateButtons()
    }
    private fun baseName() = sourceName.substringBeforeLast('.', sourceName)
        .replace(Regex("[/\\\\]"), "_").ifBlank { "audio" }

    private fun export(text: String, name: String) {
        pendingExport = text
        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            type = "text/plain"; addCategory(Intent.CATEGORY_OPENABLE)
            putExtra(Intent.EXTRA_TITLE, name)
        }, EXPORT)
    }
    @Deprecated("Platform Activity result API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == PICK && resultCode == RESULT_OK) {
            data?.data?.let { uri ->
                runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                select(uri)
            }
        } else if (requestCode == EXPORT) {
            val snapshot = pendingExport; pendingExport = null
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
                r.destroy(); supportRecognizer = null; updateButtons()
            }
            r.checkRecognitionSupport(intentForRecognition(), mainExecutor, object : RecognitionSupportCallback {
                override fun onSupportResult(s: RecognitionSupport) {
                    done("言語対応: installed=${s.installedOnDeviceLanguages}; " +
                        "supported=${s.supportedOnDeviceLanguages}; pending=${s.pendingOnDeviceLanguages}")
                }
                override fun onError(error: Int) = done("対応確認エラー: ${errorName(error)} ($error)")
            })
            handler.postDelayed({ done("対応確認: タイムアウト") }, 15_000)
        } catch (e: Exception) {
            supportRecognizer?.destroy(); supportRecognizer = null
            log("対応確認失敗: ${e.message}"); updateButtons()
        }
    }
    private fun requestStart() {
        if (active != null || source == null) return
        if (!SpeechRecognizer.isOnDeviceRecognitionAvailable(this)) {
            log("端末内認識サービスなし。クラウドへのフォールバックはしません。"); return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MIC); return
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
        val file = try { File.createTempFile("transcribe-", ".pcm", cacheDir) }
            catch (e: Exception) { log("一時ファイル作成失敗: ${e.message}"); return }
        val run = Run(file, pace.isChecked)
        active = run
        resultView.text = ""; partialView.text = ""
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        status.text = "PCM変換中"
        log("----- 開始: ${if (run.paced) "実時間相当" else "最速送信"} -----")
        updateButtons()
        Thread({
            try {
                val decoded = PcmDecoder.decode(this, uri, file, { run.cancelled.get() }) {
                    message -> handler.post { if (active === run) log(message) }
                }
                run.size = decoded.bytes
                handler.post {
                    if (active === run) {
                        log("PCM: ${decoded.bytes} bytes, ${seconds(decoded.bytes)} 秒; 変換 ${elapsed(run.started)} 秒")
                        recognize(run)
                    } else file.delete()
                }
            } catch (e: Exception) {
                file.delete()
                handler.post { if (active === run) finishRun(run, "PCM変換失敗: ${e.message}", false) }
            }
        }, "pcm-decoder").start()
    }
    private fun recognize(run: Run) {
        var writer: ParcelFileDescriptor? = null
        try {
            val pipe = ParcelFileDescriptor.createPipe()
            run.reader = pipe[0]
            val writeEnd = pipe[1]; writer = writeEnd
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
            run.recognizeStarted = SystemClock.elapsedRealtime()
            run.lastWrite = run.recognizeStarted
            r.startListening(request)
            log("startListening: on-device / EXTRA_AUDIO_SOURCE / EXTRA_SEGMENTED_SESSION")
            Thread({ feed(run, writeEnd) }, "pcm-pipe").start()
            writer = null // Worker owns it from here.
            tick(run)
        } catch (e: Exception) {
            runCatching { writer?.close() }
            finishRun(run, "認識開始失敗: ${e.message}", false)
        }
    }

    private fun feed(run: Run, fd: ParcelFileDescriptor) {
        try {
            fd.use { writeEnd ->
                val raw = writeEnd.fileDescriptor
                val flags = Os.fcntlInt(raw, OsConstants.F_GETFL, 0)
                Os.fcntlInt(raw, OsConstants.F_SETFL, flags or OsConstants.O_NONBLOCK)
                run.file.inputStream().buffered().use { input ->
                    val buffer = ByteArray(3200) // 100 ms PCM.
                    while (!run.cancelled.get()) {
                        val n = input.read(buffer)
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
                                    offset += written; run.sent += written
                                    run.lastWrite = SystemClock.elapsedRealtime()
                                } else Thread.sleep(20)
                            } catch (e: ErrnoException) {
                                if (e.errno == OsConstants.EAGAIN || e.errno == OsConstants.EINTR) Thread.sleep(20)
                                else throw e
                            }
                        }
                    }
                }
                // Set before closing the writer, which can immediately trigger a terminal callback.
                if (!run.cancelled.get() && run.sent == run.size) run.eofAt = SystemClock.elapsedRealtime()
            }
            if (!run.cancelled.get()) handler.post {
                if (active === run) log("PCM送信完了・EOF: ${run.sent}/${run.size} bytes")
            }
        } catch (e: Exception) {
            handler.post { if (active === run) finishRun(run, "PCM送信失敗: ${e.message}", false) }
        } finally { run.file.delete() }
    }

    private fun tick(run: Run) {
        if (active !== run) return
        val now = SystemClock.elapsedRealtime()
        val pct = (100.0 * run.sent / run.size.coerceAtLeast(1)).toInt()
        status.text = "認識中: PCM送信 $pct% / ${seconds(run.sent)} 秒 / 経過 ${elapsed(run.started)} 秒"
        if (run.eofAt > 0 && now - run.eofAt > 60_000)
            finishRun(run, "EOF後60秒間終了コールバックなし", false)
        else if (run.eofAt == 0L && now - run.lastWrite > 30_000)
            finishRun(run, "PCM送信が30秒停止（外部音声入力非対応の可能性）", false)
        else handler.postDelayed({ tick(run) }, 500)
    }

    private fun listener(run: Run) = object : RecognitionListener {
        private fun current() = active === run
        override fun onReadyForSpeech(params: Bundle?) {
            if (current()) { run.ready = true; log("onReadyForSpeech") }
        }
        override fun onBeginningOfSpeech() { if (current()) log("onBeginningOfSpeech") }
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() { if (current()) log("onEndOfSpeech (PCM ${run.sent}/${run.size})") }
        override fun onError(error: Int) {
            if (current()) finishRun(run, "onError: ${errorName(error)} ($error)", false)
        }
        override fun onPartialResults(partialResults: Bundle?) {
            if (current()) partialView.text = "暫定: " + best(partialResults)
        }
        override fun onResults(results: Bundle?) {
            if (!current()) return
            if (run.segmentCount == 0) appendResult(best(results))
            else log("onResults（既にセグメント受信済み。重複防止のため追加せず）: ${best(results)}")
            finishRun(run, "onResults: 通常終了（segmented sessionの終了通知なし）", false)
        }
        override fun onSegmentResults(segmentResults: Bundle) {
            if (!current()) return
            run.segmentCount++
            appendResult(best(segmentResults))
            partialView.text = ""
            log("onSegmentResults #${run.segmentCount} / PCM ${seconds(run.sent)} 秒")
        }
        override fun onEndOfSegmentedSession() {
            if (current()) finishRun(run, "onEndOfSegmentedSession", true)
        }
        override fun onEvent(eventType: Int, params: Bundle?) {
            if (current()) log("onEvent: $eventType")
        }
    }
    private fun best(bundle: Bundle?) =
        bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
    private fun appendResult(s: String) {
        if (s.isNotBlank()) resultView.append(s.trim() + "\n")
    }
    private fun finishRun(run: Run, reason: String, segmentedEnd: Boolean) {
        if (active !== run) return
        val complete = segmentedEnd && run.sent == run.size && run.eofAt > 0 && resultView.text.isNotBlank()
        active = null
        run.cancelled.set(true)
        runCatching { run.recognizer?.cancel() }
        runCatching { run.recognizer?.destroy() }
        runCatching { run.reader?.close() }
        // Decoder/feed worker also cleans up, including cancellation during conversion.
        run.file.delete()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        partialView.text = ""
        val recognitionTime = if (run.recognizeStarted > 0) elapsed(run.recognizeStarted) else "-"
        val rt = if (run.recognizeStarted > 0 && run.size > 0)
            String.format(Locale.US, "%.2fx", (run.size / PcmDecoder.BYTES_PER_SECOND.toDouble()) /
                ((SystemClock.elapsedRealtime() - run.recognizeStarted).coerceAtLeast(1) / 1000.0)) else "-"
        log("終了理由: $reason")
        log("送信 ${run.sent}/${run.size} bytes; EOF=${run.eofAt > 0}; ready=${run.ready}; segments=${run.segmentCount}")
        log("総時間 ${elapsed(run.started)} 秒 / 認識 $recognitionTime 秒 / 音声時間÷認識時間 $rt")
        log("判定: ${if (complete) "セグメント終了・全PCM送信・結果あり" else "不完全または要確認"}。ファイル内容の認識かは結果を照合してください。")
        status.text = if (complete) "完了（結果の照合が必要）" else "要確認: $reason"
        updateButtons()
    }

    private fun log(s: String) {
        val ts = java.text.SimpleDateFormat("HH:mm:ss", Locale.US).format(java.util.Date())
        diagnostics.append("[$ts] $s\n")
        logView.text = diagnostics.toString()
        logButton.isEnabled = true
    }
    private fun updateButtons() {
        val idle = active == null && supportRecognizer == null
        pickButton.isEnabled = idle; startButton.isEnabled = idle && source != null
        checkButton.isEnabled = idle; pace.isEnabled = idle
        cancelButton.isEnabled = active != null
        saveButton.isEnabled = active == null && resultView.text.isNotBlank()
        logButton.isEnabled = diagnostics.isNotEmpty()
    }
    override fun onDestroy() {
        active?.let { finishRun(it, "Activity終了", false) }
        supportRecognizer?.destroy(); supportRecognizer = null
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
    private fun seconds(bytes: Long) = String.format(Locale.US, "%.2f", bytes / PcmDecoder.BYTES_PER_SECOND.toDouble())
    private fun elapsed(start: Long) = String.format(Locale.US, "%.2f", (SystemClock.elapsedRealtime() - start) / 1000.0)
    private fun errorName(code: Int) = when (code) {
        1 -> "NETWORK_TIMEOUT"; 2 -> "NETWORK"; 3 -> "AUDIO"; 4 -> "SERVER"
        5 -> "CLIENT"; 6 -> "SPEECH_TIMEOUT"; 7 -> "NO_MATCH"; 8 -> "RECOGNIZER_BUSY"
        9 -> "INSUFFICIENT_PERMISSIONS"; 10 -> "TOO_MANY_REQUESTS"; 11 -> "SERVER_DISCONNECTED"
        12 -> "LANGUAGE_NOT_SUPPORTED"; 13 -> "LANGUAGE_UNAVAILABLE"; 14 -> "CANNOT_CHECK_SUPPORT"
        15 -> "CANNOT_LISTEN_TO_DOWNLOAD_EVENTS"; else -> "UNKNOWN"
    }
    companion object { private const val PICK = 1; private const val EXPORT = 2; private const val MIC = 3 }
}
