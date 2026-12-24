package jp.oquno.localtranscriber

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.BufferedOutputStream
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

/** Converts the first audio track to headerless signed PCM16 LE, 16 kHz mono. */
object PcmDecoder {
    const val RATE = 16_000
    const val BYTES_PER_SECOND = RATE * 2
    data class Result(val bytes: Long, val source: String)

    fun decode(context: Context, uri: Uri, target: File, cancelled: () -> Boolean,
               log: (String) -> Unit): Result {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(context, uri, null)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: error("音声トラックが見つかりません")
            extractor.selectTrack(track)
            val input = extractor.getTrackFormat(track)
            val mime = input.getString(MediaFormat.KEY_MIME) ?: error("MIME 不明")
            log("入力: $input")
            BufferedOutputStream(target.outputStream()).use { out ->
                var converter = Converter(input, out)
                if (mime == "audio/raw") {
                    val buffer = ByteBuffer.allocate(1024 * 1024)
                    while (!cancelled()) {
                        buffer.clear()
                        val n = extractor.readSampleData(buffer, 0)
                        if (n < 0) break
                        buffer.position(0); buffer.limit(n)
                        converter.consume(buffer)
                        extractor.advance()
                    }
                } else {
                    val decoder = MediaCodec.createDecoderByType(mime)
                    codec = decoder
                    decoder.configure(input, null, null, 0)
                    decoder.start()
                    var inputEnded = false
                    var outputEnded = false
                    val info = MediaCodec.BufferInfo()
                    var lastProgress = android.os.SystemClock.elapsedRealtime()
                    while (!outputEnded && !cancelled()) {
                        if (!inputEnded) {
                            val i = decoder.dequeueInputBuffer(10_000)
                            if (i >= 0) {
                                val buf = decoder.getInputBuffer(i) ?: error("入力バッファなし")
                                buf.clear()
                                val size = extractor.readSampleData(buf, 0)
                                if (size < 0) {
                                    decoder.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                    inputEnded = true
                                } else {
                                    decoder.queueInputBuffer(i, 0, size, extractor.sampleTime, 0)
                                    extractor.advance()
                                }
                                lastProgress = android.os.SystemClock.elapsedRealtime()
                            }
                        }
                        when (val i = decoder.dequeueOutputBuffer(info, 10_000)) {
                            MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                val format = decoder.outputFormat
                                converter = Converter(format, out)
                                log("デコード出力: $format")
                                lastProgress = android.os.SystemClock.elapsedRealtime()
                            }
                            else -> if (i >= 0) {
                                try {
                                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                                        val buf = decoder.getOutputBuffer(i) ?: error("出力バッファなし")
                                        buf.position(info.offset); buf.limit(info.offset + info.size)
                                        converter.consume(buf.slice())
                                    }
                                    outputEnded = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                                } finally { decoder.releaseOutputBuffer(i, false) }
                                lastProgress = android.os.SystemClock.elapsedRealtime()
                            }
                        }
                        check(android.os.SystemClock.elapsedRealtime() - lastProgress < 30_000) {
                            "PCM デコード: 30秒間進捗なし"
                        }
                    }
                }
                check(!cancelled()) { "中断" }
            }
            check(target.length() > 0) { "PCMが空です" }
            return Result(target.length(), mime)
        } finally {
            codec?.let { runCatching { it.stop() }; runCatching { it.release() } }
            extractor.release()
        }
    }

    // Streaming channel averaging and box-filter resampling; fractional phase survives buffers.
    internal class Converter(format: MediaFormat, private val out: OutputStream) {
        private val rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        private val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        private val encoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING))
            format.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
        private val sampleBytes = when (encoding) {
            AudioFormat.ENCODING_PCM_8BIT -> 1
            AudioFormat.ENCODING_PCM_16BIT -> 2
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
            AudioFormat.ENCODING_PCM_32BIT, AudioFormat.ENCODING_PCM_FLOAT -> 4
            else -> error("未対応PCM encoding=$encoding")
        }
        private var phase = 0
        private var sum = 0.0
        init { require(rate in 1..384_000 && channels in 1..32) }
        fun consume(data: ByteBuffer) {
            data.order(ByteOrder.LITTLE_ENDIAN)
            val frameBytes = channels * sampleBytes
            require(data.remaining() % frameBytes == 0) { "PCM フレーム境界不正" }
            while (data.remaining() >= frameBytes) {
                var sample = 0.0
                repeat(channels) {
                    sample += when (encoding) {
                        AudioFormat.ENCODING_PCM_8BIT -> ((data.get().toInt() and 255) - 128) * 256.0
                        AudioFormat.ENCODING_PCM_16BIT -> data.short.toDouble()
                        AudioFormat.ENCODING_PCM_24BIT_PACKED ->
                            ((data.get().toInt() and 255) or ((data.get().toInt() and 255) shl 8) or
                                (data.get().toInt() shl 16)) / 256.0
                        AudioFormat.ENCODING_PCM_32BIT -> data.int / 65536.0
                        else -> data.float.toDouble().let { if (it.isFinite()) it.coerceIn(-1.0, 1.0) * 32768 else 0.0 }
                    }
                }
                sample /= channels
                var remaining = RATE
                while (remaining > 0) {
                    val take = min(remaining, rate - phase)
                    sum += sample * take
                    phase += take
                    remaining -= take
                    if (phase == rate) {
                        val s = (sum / rate).toInt().coerceIn(-32768, 32767)
                        out.write(s and 255); out.write((s shr 8) and 255)
                        phase = 0; sum = 0.0
                    }
                }
            }
        }
    }
}
