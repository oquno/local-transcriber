package jp.oquno.localtranscriber

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Reusable streaming on-device transcription engine shared between the interactive UI
 * ([MainActivity]) and the background AIDL service ([TranscriptionService]).
 *
 * All public methods and [Listener] callbacks run on the Android main looper because
 * [SpeechRecognizer] requires main-thread ownership.
 */
internal class TranscriptionEngine(
    private val context: Context,
    private val listener: Listener
) {
    interface Listener {
        fun onProgress(snapshot: ProgressSnapshot)
        fun onSegment(text: String, segmentCount: Int, confirmedChars: Int, afterEof: Boolean)
        fun onPartial(text: String) {}
        fun onLogUpdated() {}
        fun onFinished(outcome: Outcome)
    }

    data class Config(
        val audioUri: Uri,
        val language: String = DEFAULT_LANGUAGE,
        val paced: Boolean = false,
        val transcriptWriter: TranscriptStore.SessionWriter,
        val diagnostics: DiagnosticsLogger
    )

    data class ProgressSnapshot(
        val statusText: String,
        val progressPercent: Int,
        val decodedBytes: Long,
        val sentBytes: Long,
        val totalEstimatedBytes: Long,
        val segmentCount: Int,
        val afterEofSegmentCount: Int,
        val confirmedChars: Int,
        val eofSent: Boolean
    )

    data class Outcome(
        val complete: Boolean,
        val cancelled: Boolean,
        val segmentedEnd: Boolean,
        val reason: String,
        val segmentCount: Int,
        val afterEofSegmentCount: Int,
        val confirmedChars: Int,
        val totalBytes: Long,
        val sentBytes: Long,
        val eofSent: Boolean,
        val totalTimeSec: Double
    )

    private class Run(val config: Config) {
        val cancelled = AtomicBoolean(false)
        val userCancelled = AtomicBoolean(false)
        val decodeFailed = AtomicBoolean(false)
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

    private val handler = Handler(Looper.getMainLooper())
    private var active: Run? = null
    private var pendingTick: Runnable? = null

    val isRunning: Boolean
        get() = active != null

    fun start(config: Config): Boolean {
        if (active != null) return false
        val run = Run(config)
        active = run
        config.diagnostics.resetSessionCounters()

        log(run, "----- 開始 (ストリーミング): ${if (config.paced) "実時間相当" else "最速送信"} / 言語=${config.language} -----")
        log(run, "逐次保存先: ${config.transcriptWriter.file.absolutePath}")
        listener.onProgress(
            ProgressSnapshot(
                statusText = "音声ファイルを解析中...",
                progressPercent = 0,
                decodedBytes = 0L,
                sentBytes = 0L,
                totalEstimatedBytes = 0L,
                segmentCount = 0,
                afterEofSegmentCount = 0,
                confirmedChars = 0,
                eofSent = false
            )
        )

        Thread({
            try {
                val info = PcmDecoder.probe(context, config.audioUri)
                if (run.cancelled.get()) return@Thread
                run.durationUs = info.durationUs
                run.estimatedPcmBytes = info.estimatedPcmBytes
                handler.post {
                    if (active === run) {
                        val durStr = if (info.durationUs > 0L) formatDuration(info.durationUs / 1_000_000.0) else "不明"
                        log(run, "解析完了: ${info.mime}, 推定音声長=$durStr (推定PCM=${formatBytes(info.estimatedPcmBytes)})")
                        startStreamingRecognition(run)
                    }
                }
            } catch (e: Exception) {
                handler.post {
                    if (active === run) finishRun(run, "音声解析失敗: ${e.message}", segmentedEnd = false)
                }
            }
        }, "pcm-probe").start()
        return true
    }

    fun cancel(reason: String = "ユーザーによる中断") {
        val run = active ?: return
        run.userCancelled.set(true)
        finishRun(run, reason, segmentedEnd = false)
    }

    private fun startStreamingRecognition(run: Run) {
        var writer: ParcelFileDescriptor? = null
        try {
            val pipe = ParcelFileDescriptor.createPipe()
            run.reader = pipe[0]
            val writeEnd = pipe[1]
            writer = writeEnd

            val r = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            run.recognizer = r
            r.setRecognitionListener(recognitionListener(run))
            val request = buildRecognitionIntent(run.config.language).apply {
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
            log(run, "startListening: on-device / EXTRA_AUDIO_SOURCE / EXTRA_SEGMENTED_SESSION / ストリーミング並行処理")

            Thread({ decodeToQueue(run) }, "pcm-decoder").start()
            Thread({ feedFromQueue(run, writeEnd) }, "pcm-pipe").start()
            writer = null
            tick(run)
        } catch (e: Exception) {
            runCatching { writer?.close() }
            run.queue.cancel()
            finishRun(run, "認識開始失敗: ${e.message}", segmentedEnd = false)
        }
    }

    private fun decodeToQueue(run: Run) {
        try {
            val decoded = PcmDecoder.decodeStream(
                context = context,
                uri = run.config.audioUri,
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
                log = { message -> handler.post { if (active === run) log(run, message) } }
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
                        run,
                        "PCM変換完了: ${decoded.bytes} bytes (${seconds(decoded.bytes)} 秒) / " +
                            "変換 $decodeSec 秒 / キュー最大 ${formatBytes(run.queue.peakBufferedBytes())}"
                    )
                }
            }
        } catch (e: Exception) {
            run.decodeFailed.set(true)
            run.queue.fail(e)
            if (!run.cancelled.get()) {
                handler.post {
                    if (active === run) finishRun(run, "PCM変換失敗: ${e.message}", segmentedEnd = false)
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
                        if (run.config.paced) {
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
                        run.config.diagnostics.flushSummary("EOF前集約", extra = "PCM転送=${seconds(run.sent)}秒")
                        log(run, "PCM送信完了・EOF: ${run.sent}/${run.totalDecodedBytes} bytes (終了通知 onEndOfSegmentedSession 待ち)")
                    }
                }
            }
        } catch (e: Exception) {
            run.queue.cancel()
            if (!run.cancelled.get() && !run.decodeFailed.get()) {
                handler.post {
                    if (active === run) finishRun(run, "PCM送信失敗: ${e.message}", segmentedEnd = false)
                }
            }
        }
    }

    private fun tick(run: Run) {
        if (active !== run) return
        val now = SystemClock.elapsedRealtime()

        if (now - run.lastSummaryAt >= SUMMARY_INTERVAL_MS && run.config.diagnostics.hasPendingAggregates()) {
            run.lastSummaryAt = now
            val phase = if (run.eofAt > 0L) "認識継続中(EOF後)" else "転送・認識中"
            run.config.diagnostics.flushSummary(
                "定期集約($phase)",
                extra = "PCM変換=${seconds(run.decodedBytes)}秒, 転送=${seconds(run.sent)}秒, キュー=${formatBytes(run.queue.currentBufferedBytes())}"
            )
            listener.onLogUpdated()
        }

        listener.onProgress(buildSnapshot(run, now))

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
            is TimeoutPolicy.Decision.Timeout -> finishRun(run, decision.reason, segmentedEnd = false)
            TimeoutPolicy.Decision.Continue -> {
                val next = Runnable { tick(run) }
                pendingTick = next
                handler.postDelayed(next, 500)
            }
        }
    }

    private fun buildSnapshot(run: Run, now: Long): ProgressSnapshot {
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

        val effectiveTotal = run.effectiveTotalBytes()
        val transferPct = if (run.eofAt > 0L) {
            100
        } else if (effectiveTotal > 0L) {
            ((100.0 * run.sent) / effectiveTotal).toInt().coerceIn(0, 99)
        } else {
            0
        }

        val transferLine = buildString {
            append("PCM転送: ")
            if (run.eofAt > 0L) {
                val totalSec = run.sent / PcmDecoder.BYTES_PER_SECOND.toDouble()
                val afterEofSec = (now - run.eofAt) / 1000.0
                append("完了 100% (${formatDuration(totalSec)} / EOF送信から ${formatDuration(afterEofSec)})")
            } else {
                val sentSec = run.sent / PcmDecoder.BYTES_PER_SECOND.toDouble()
                append("$transferPct% (${formatDuration(sentSec)} 送信済 / バッファ ${formatBytes(run.queue.currentBufferedBytes())})")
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
        // Reserve 100% for final completion so progress bar distinguishes EOF transfer from final recognition end.
        val progressPercent = if (run.eofAt > 0L) 99 else (transferPct * 95 / 100).coerceIn(0, 95)

        return ProgressSnapshot(
            statusText = "$phaseLine\n$decodeLine\n$transferLine\n$recognitionLine\n$timeLine",
            progressPercent = progressPercent,
            decodedBytes = run.decodedBytes,
            sentBytes = run.sent,
            totalEstimatedBytes = effectiveTotal,
            segmentCount = run.segmentCount,
            afterEofSegmentCount = run.afterEofSegmentCount,
            confirmedChars = run.confirmedChars,
            eofSent = run.eofAt > 0L
        )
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

    private fun recognitionListener(run: Run) = object : RecognitionListener {
        private fun current() = active === run
        private fun markActivity() {
            run.lastRecognitionActivityAt = SystemClock.elapsedRealtime()
        }

        override fun onReadyForSpeech(params: Bundle?) {
            if (!current()) return
            run.ready = true
            markActivity()
            log(run, "onReadyForSpeech")
        }

        override fun onBeginningOfSpeech() {
            if (!current()) return
            markActivity()
            run.config.diagnostics.recordSpeechStart()
            listener.onLogUpdated()
        }

        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}

        override fun onEndOfSpeech() {
            if (!current()) return
            markActivity()
            run.config.diagnostics.recordSpeechEnd(run.sent, run.effectiveTotalBytes())
            listener.onLogUpdated()
        }

        override fun onError(error: Int) {
            if (current()) finishRun(run, "onError: ${errorName(error)} ($error)", segmentedEnd = false)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            if (!current()) return
            val text = best(partialResults)
            run.config.diagnostics.recordPartial()
            if (text.isNotBlank() && text != run.lastPartialText) {
                run.lastPartialText = text
                markActivity()
            }
            listener.onPartial(text)
        }

        override fun onResults(results: Bundle?) {
            if (!current()) return
            markActivity()
            val text = best(results)
            if (run.segmentCount == 0) {
                appendResult(run, text, afterEof = run.eofAt > 0L)
            } else {
                log(run, "onResults（既にセグメント受信済み。重複防止のため追加せず）: ${text.take(80)}")
            }
            finishRun(run, "onResults: 通常終了（segmented sessionの終了通知なし）", segmentedEnd = false)
        }

        override fun onSegmentResults(segmentResults: Bundle) {
            if (!current()) return
            markActivity()
            run.segmentCount++
            run.lastPartialText = ""
            val afterEof = run.eofAt > 0L
            if (afterEof) run.afterEofSegmentCount++
            val text = best(segmentResults)
            appendResult(run, text, afterEof)
            listener.onPartial("")
            run.config.diagnostics.recordSegment(run.segmentCount, seconds(run.sent), afterEof, text.trim().length)
            listener.onLogUpdated()
        }

        override fun onEndOfSegmentedSession() {
            if (current()) finishRun(run, "onEndOfSegmentedSession", segmentedEnd = true)
        }

        override fun onEvent(eventType: Int, params: Bundle?) {
            if (!current()) return
            run.config.diagnostics.recordEvent(eventType)
            listener.onLogUpdated()
        }
    }

    private fun best(bundle: Bundle?) =
        bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()

    private fun appendResult(run: Run, s: String, afterEof: Boolean) {
        val trimmed = s.trim()
        if (trimmed.isEmpty()) return
        run.confirmedChars += trimmed.length
        runCatching {
            run.config.transcriptWriter.appendSegment(trimmed)
        }.onFailure { e ->
            log(run, "逐次保存失敗: ${e.message}")
        }
        listener.onSegment(trimmed, run.segmentCount, run.confirmedChars, afterEof)
    }

    private fun finishRun(run: Run, reason: String, segmentedEnd: Boolean) {
        if (active !== run) return
        val totalBytes = if (run.decodeFinishedAt > 0L) run.totalDecodedBytes else run.decodedBytes
        val complete = segmentedEnd && run.decodeFinishedAt > 0L && run.sent == run.totalDecodedBytes &&
            run.eofAt > 0L && run.confirmedChars > 0
        active = null
        pendingTick?.let { handler.removeCallbacks(it) }
        pendingTick = null
        run.cancelled.set(true)
        run.queue.cancel()
        runCatching { run.recognizer?.cancel() }
        runCatching { run.recognizer?.destroy() }
        runCatching { run.reader?.close() }
        run.config.transcriptWriter.deleteIfEmpty()
        listener.onPartial("")

        val now = SystemClock.elapsedRealtime()
        val diagnostics = run.config.diagnostics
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

        log(run, "終了理由: $reason")
        log(run, "送信 ${run.sent}/$totalBytes bytes; EOF=${run.eofAt > 0L}; ready=${run.ready}; segments=${run.segmentCount} (EOF後=${run.afterEofSegmentCount})")
        log(run, diagnostics.sessionTotalsLine())
        log(
            run,
            "ストリーミング統計: 一時PCMファイル=0 bytes; " +
                "キュー最大=${formatBytes(run.queue.peakBufferedBytes())} / ${formatBytes(run.queue.capacity.toLong())}"
        )
        log(run, "総時間 ${elapsed(run.started)} 秒 / 変換 $decodeTime 秒 / 認識 $recognitionTime 秒 / 音声÷総時間 $rtTotal / 音声÷認識 $rtRecog")
        if (run.config.transcriptWriter.savedSegments > 0) {
            log(run, "逐次保存ファイル: ${run.config.transcriptWriter.file.name} (${run.config.transcriptWriter.savedSegments}セグメント保存済み・回収可能)")
        }
        log(run, "判定: ${if (complete) "セグメント終了・全PCM送信・結果あり" else "不完全または要確認"}。ファイル内容の認識かは結果を照合してください。")

        listener.onFinished(
            Outcome(
                complete = complete,
                cancelled = run.userCancelled.get(),
                segmentedEnd = segmentedEnd,
                reason = reason,
                segmentCount = run.segmentCount,
                afterEofSegmentCount = run.afterEofSegmentCount,
                confirmedChars = run.confirmedChars,
                totalBytes = totalBytes,
                sentBytes = run.sent,
                eofSent = run.eofAt > 0L,
                totalTimeSec = totalTimeSec
            )
        )
    }

    private fun log(run: Run, message: String) {
        run.config.diagnostics.log(message)
        listener.onLogUpdated()
    }

    companion object {
        const val DEFAULT_LANGUAGE = "ja-JP"
        private const val SUMMARY_INTERVAL_MS = 30_000L

        fun buildRecognitionIntent(language: String = DEFAULT_LANGUAGE) =
            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, language.ifBlank { DEFAULT_LANGUAGE })
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            }

        fun seconds(bytes: Long): String =
            String.format(Locale.US, "%.2f", bytes / PcmDecoder.BYTES_PER_SECOND.toDouble())

        fun elapsed(start: Long): String =
            String.format(Locale.US, "%.2f", (SystemClock.elapsedRealtime() - start) / 1000.0)

        fun formatDuration(totalSeconds: Double): String {
            val sec = totalSeconds.toLong().coerceAtLeast(0L)
            val h = sec / 3600
            val m = (sec % 3600) / 60
            val s = sec % 60
            return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
            else String.format(Locale.US, "%02d:%02d", m, s)
        }

        fun formatBytes(bytes: Long): String = when {
            bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
            bytes >= 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
            else -> "$bytes B"
        }

        fun errorName(code: Int): String = when (code) {
            1 -> "NETWORK_TIMEOUT"; 2 -> "NETWORK"; 3 -> "AUDIO"; 4 -> "SERVER"
            5 -> "CLIENT"; 6 -> "SPEECH_TIMEOUT"; 7 -> "NO_MATCH"; 8 -> "RECOGNIZER_BUSY"
            9 -> "INSUFFICIENT_PERMISSIONS"; 10 -> "TOO_MANY_REQUESTS"; 11 -> "SERVER_DISCONNECTED"
            12 -> "LANGUAGE_NOT_SUPPORTED"; 13 -> "LANGUAGE_UNAVAILABLE"; 14 -> "CANNOT_CHECK_SUPPORT"
            15 -> "CANNOT_LISTEN_TO_DOWNLOAD_EVENTS"; else -> "UNKNOWN"
        }
    }
}
