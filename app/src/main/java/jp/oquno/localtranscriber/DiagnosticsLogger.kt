package jp.oquno.localtranscriber

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Lightweight diagnostics logger that aggregates high-frequency recognition callbacks
 * (speech start/end, partials, repeated events, bulk segments) into periodic summaries
 * while keeping full logs compact for both UI display and TXT export.
 */
internal class DiagnosticsLogger(
    private val maxDisplayLines: Int = DEFAULT_MAX_DISPLAY_LINES,
    private val timeProvider: () -> String = {
        SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
    }
) {
    private val lock = Any()
    private val lines = ArrayList<String>()

    // Per-session aggregated counters (reset on startSession).
    private var totalSpeechStarts = 0
    private var totalSpeechEnds = 0
    private var totalPartials = 0
    private var totalSegments = 0
    private var totalAfterEofSegments = 0
    private val totalEvents = LinkedHashMap<Int, Int>()

    // Delta counters since last summary flush.
    private var pendingSpeechStarts = 0
    private var pendingSpeechEnds = 0
    private var pendingPartials = 0
    private var pendingSegments = 0
    private val pendingEvents = LinkedHashMap<Int, Int>()

    fun log(message: String) = synchronized(lock) {
        lines.add("[${timeProvider()}] $message")
    }

    fun resetSessionCounters() = synchronized(lock) {
        totalSpeechStarts = 0
        totalSpeechEnds = 0
        totalPartials = 0
        totalSegments = 0
        totalAfterEofSegments = 0
        totalEvents.clear()
        clearPending()
    }

    fun recordSpeechStart() = synchronized(lock) {
        totalSpeechStarts++
        if (totalSpeechStarts == 1) {
            log("onBeginningOfSpeech (初回; 以降は集約)")
        } else {
            pendingSpeechStarts++
        }
    }

    fun recordSpeechEnd(sentBytes: Long, totalOrEstimatedBytes: Long) = synchronized(lock) {
        totalSpeechEnds++
        if (totalSpeechEnds == 1) {
            val totalStr = if (totalOrEstimatedBytes > 0L) "$totalOrEstimatedBytes" else "不明"
            log("onEndOfSpeech (初回, PCM $sentBytes/$totalStr; 以降は集約)")
        } else {
            pendingSpeechEnds++
        }
    }

    fun recordPartial() = synchronized(lock) {
        totalPartials++
        pendingPartials++
    }

    fun recordSegment(segmentIndex: Int, sentSeconds: String, afterEof: Boolean, textLength: Int) = synchronized(lock) {
        totalSegments++
        if (afterEof) totalAfterEofSegments++
        // Log the first 3 segments, the first 5 post-EOF segments, and every 10th segment directly.
        val shouldLogDetail = segmentIndex <= 3 ||
            (afterEof && totalAfterEofSegments <= 5) ||
            segmentIndex % 10 == 0
        if (shouldLogDetail) {
            val suffix = if (afterEof) " [EOF後 #$totalAfterEofSegments]" else ""
            log("onSegmentResults #$segmentIndex ($textLength 文字) / PCM送信 $sentSeconds 秒$suffix")
        } else {
            pendingSegments++
        }
    }

    fun recordEvent(eventType: Int) = synchronized(lock) {
        val next = (totalEvents[eventType] ?: 0) + 1
        totalEvents[eventType] = next
        if (next == 1) {
            log("onEvent: $eventType (初回; 以降は集約)")
        } else {
            pendingEvents[eventType] = (pendingEvents[eventType] ?: 0) + 1
        }
    }

    fun hasPendingAggregates(): Boolean = synchronized(lock) {
        pendingSpeechStarts > 0 || pendingSpeechEnds > 0 || pendingPartials > 0 ||
            pendingSegments > 0 || pendingEvents.isNotEmpty()
    }

    /**
     * Flushes aggregated delta counts as a single compact summary line.
     */
    fun flushSummary(label: String, extra: String = "", force: Boolean = false) = synchronized(lock) {
        if (!force && !hasPendingAggregates()) return@synchronized
        val parts = ArrayList<String>()
        if (pendingSegments > 0) parts.add("segments+$pendingSegments")
        if (pendingSpeechStarts > 0) parts.add("speechStart+$pendingSpeechStarts")
        if (pendingSpeechEnds > 0) parts.add("speechEnd+$pendingSpeechEnds")
        if (pendingPartials > 0) parts.add("partials+$pendingPartials")
        if (pendingEvents.isNotEmpty()) {
            val ev = pendingEvents.entries.joinToString(",") { "${it.key}x${it.value}" }
            parts.add("events[$ev]")
        }
        if (extra.isNotBlank()) parts.add(extra)
        if (parts.isNotEmpty()) {
            log("$label: ${parts.joinToString(", ")}")
        }
        clearPending()
    }

    fun sessionTotalsLine(): String = synchronized(lock) {
        val eventStr = if (totalEvents.isEmpty()) "0" else {
            totalEvents.entries.joinToString(",") { "${it.key}x${it.value}" }
        }
        "イベント合計: segments=$totalSegments (EOF後=$totalAfterEofSegments), " +
            "speechStart=$totalSpeechStarts, speechEnd=$totalSpeechEnds, " +
            "partials=$totalPartials, events=$eventStr"
    }

    fun isNotEmpty(): Boolean = synchronized(lock) { lines.isNotEmpty() }

    fun lineCount(): Int = synchronized(lock) { lines.size }

    fun fullText(): String = synchronized(lock) {
        buildString {
            for (line in lines) {
                append(line)
                append('\n')
            }
        }
    }

    fun recentText(limit: Int = maxDisplayLines): String = synchronized(lock) {
        if (lines.size <= limit) return@synchronized fullText()
        val omitted = lines.size - limit
        buildString {
            append("... (過去 ")
            append(omitted)
            append(" 行を画面表示から省略。全件は「診断ログをTXTに保存」で取得可能) ...\n")
            for (i in omitted until lines.size) {
                append(lines[i])
                append('\n')
            }
        }
    }

    private fun clearPending() {
        pendingSpeechStarts = 0
        pendingSpeechEnds = 0
        pendingPartials = 0
        pendingSegments = 0
        pendingEvents.clear()
    }

    companion object {
        const val DEFAULT_MAX_DISPLAY_LINES = 150
    }
}
