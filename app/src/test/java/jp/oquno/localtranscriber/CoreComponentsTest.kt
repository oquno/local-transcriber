package jp.oquno.localtranscriber

import android.media.AudioFormat
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory

class CoreComponentsTest {

    @Test
    fun boundedPcmQueue_streamsWithBackpressureAndExactBytes() {
        val queue = BoundedPcmQueue(capacity = 64)
        val total = ByteArray(4096) { (it * 31 + 7).toByte() }
        val received = ByteArrayOutputStream()

        val producer = Thread {
            var pos = 0
            while (pos < total.size) {
                val len = minOf(37, total.size - pos)
                assertTrue(queue.write(total, pos, len))
                pos += len
            }
            queue.finish()
        }
        val consumer = Thread {
            val buf = ByteArray(29)
            while (true) {
                val n = queue.read(buf, 0, buf.size)
                if (n < 0) break
                received.write(buf, 0, n)
                Thread.sleep(1)
            }
        }

        producer.start()
        consumer.start()
        producer.join(5000)
        consumer.join(5000)

        assertFalse(producer.isAlive)
        assertFalse(consumer.isAlive)
        assertArrayEquals(total, received.toByteArray())
        assertTrue(queue.peakBufferedBytes() <= 64L)
        assertEquals(total.size.toLong(), queue.totalWrittenBytes())
        assertEquals(total.size.toLong(), queue.totalReadBytes())
    }

    @Test
    fun boundedPcmQueue_cancelUnblocksBlockedProducerAndConsumer() {
        val queue = BoundedPcmQueue(capacity = 16)
        assertTrue(queue.write(ByteArray(16)))
        val writerEntered = CountDownLatch(1)
        val writerDone = CountDownLatch(1)
        var writeResult = true

        Thread {
            writerEntered.countDown()
            writeResult = queue.write(ByteArray(16))
            writerDone.countDown()
        }.start()

        assertTrue(writerEntered.await(1, TimeUnit.SECONDS))
        Thread.sleep(30)
        queue.cancel()
        assertTrue(writerDone.await(2, TimeUnit.SECONDS))
        assertFalse(writeResult)
        assertEquals(-1, queue.read(ByteArray(8)))
    }

    @Test
    fun boundedPcmQueue_propagatesProducerFailureAfterDraining() {
        val queue = BoundedPcmQueue(capacity = 32)
        val payload = byteArrayOf(1, 2, 3, 4)
        assertTrue(queue.write(payload))
        queue.fail(IllegalStateException("decode boom"))

        val buf = ByteArray(8)
        assertEquals(4, queue.read(buf))
        assertArrayEquals(payload, buf.copyOf(4))

        try {
            queue.read(buf)
            fail("Expected failure to propagate")
        } catch (e: IllegalStateException) {
            assertEquals("decode boom", e.message)
        }
    }

    @Test
    fun timeoutPolicy_allowsPostEofProgressBeyond60Seconds() {
        // EOF at 100s; last segment arrived at 250s; now is 290s (190s after EOF, 40s since last activity).
        val decision = TimeoutPolicy.evaluate(
            TimeoutPolicy.Snapshot(
                nowMs = 290_000L,
                recognizeStartedMs = 0L,
                sentBytes = 3_200_000L,
                lastWriteMs = 100_000L,
                eofAtMs = 100_000L,
                lastRecognitionActivityMs = 250_000L,
                audioDurationMs = 6_780_000L
            )
        )
        assertTrue(decision is TimeoutPolicy.Decision.Continue)
    }

    @Test
    fun timeoutPolicy_timesOutAfterPostEofInactivity() {
        val decision = TimeoutPolicy.evaluate(
            TimeoutPolicy.Snapshot(
                nowMs = 311_000L,
                recognizeStartedMs = 0L,
                sentBytes = 3_200_000L,
                lastWriteMs = 100_000L,
                eofAtMs = 100_000L,
                lastRecognitionActivityMs = 250_000L,
                audioDurationMs = 6_780_000L
            )
        )
        assertTrue(decision is TimeoutPolicy.Decision.Timeout)
    }

    @Test
    fun timeoutPolicy_enforcesPostEofAbsoluteCap() {
        val cap = TimeoutPolicy.maxPostEofWaitMs(audioDurationMs = 60_000L) // 30 min floor
        val eofAt = 100_000L
        val now = eofAt + cap + 1_000L
        val decision = TimeoutPolicy.evaluate(
            TimeoutPolicy.Snapshot(
                nowMs = now,
                recognizeStartedMs = 0L,
                sentBytes = 1_920_000L,
                lastWriteMs = eofAt,
                eofAtMs = eofAt,
                lastRecognitionActivityMs = now - 5_000L,
                audioDurationMs = 60_000L
            )
        )
        assertTrue(decision is TimeoutPolicy.Decision.Timeout)
    }

    @Test
    fun timeoutPolicy_detectsInitialStallAt30Seconds() {
        val decision = TimeoutPolicy.evaluate(
            TimeoutPolicy.Snapshot(
                nowMs = 31_000L,
                recognizeStartedMs = 0L,
                sentBytes = 0L,
                lastWriteMs = 0L,
                eofAtMs = 0L,
                lastRecognitionActivityMs = 0L,
                audioDurationMs = 120_000L
            )
        )
        assertTrue(decision is TimeoutPolicy.Decision.Timeout)
    }

    @Test
    fun diagnosticsLogger_aggregatesHighFrequencyEventsCompactly() {
        val logger = DiagnosticsLogger(maxDisplayLines = 5, timeProvider = { "12:00:00" })
        logger.resetSessionCounters()
        repeat(200) {
            logger.recordSpeechStart()
            logger.recordSpeechEnd(it * 1000L, 200_000L)
            logger.recordPartial()
            logger.recordEvent(99)
        }
        // Only the first occurrence of each repeating event should have emitted a line before flush.
        assertEquals(3, logger.lineCount())
        assertTrue(logger.hasPendingAggregates())

        logger.flushSummary("定期集約")
        assertFalse(logger.hasPendingAggregates())
        assertEquals(4, logger.lineCount())
        val totals = logger.sessionTotalsLine()
        assertTrue(totals.contains("speechStart=200"))
        assertTrue(totals.contains("speechEnd=200"))
        assertTrue(totals.contains("partials=200"))
        assertTrue(totals.contains("99x200"))
    }

    @Test
    fun transcriptStore_persistsIncrementallyAndListsRecoverableFiles() {
        val tempDir = createTempDirectory("transcript-store-test").toFile()
        try {
            val writer = TranscriptStore.startSession(tempDir, "meeting_01")
            assertTrue(writer.appendSegment("最初のセグメント"))
            assertTrue(writer.appendSegment("二番目のセグメント"))
            assertEquals("最初のセグメント\n二番目のセグメント\n", writer.readAll())

            val saved = TranscriptStore.listSaved(tempDir)
            assertEquals(1, saved.size)
            assertEquals(2, saved[0].lineCount)
            assertEquals("最初のセグメント", saved[0].preview)

            val emptyWriter = TranscriptStore.startSession(tempDir, "empty")
            emptyWriter.deleteIfEmpty()
            assertEquals(1, TranscriptStore.listSaved(tempDir).size)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun pcmConverter_passthroughAndDownsampleProduceExpectedBytes() {
        // 1) Passthrough 16kHz 1ch PCM16
        val passthroughOut = ByteArrayOutputStream()
        val passConverter = PcmDecoder.Converter(
            rate = 16_000,
            channels = 1,
            encoding = AudioFormat.ENCODING_PCM_16BIT,
            sink = { data, off, len -> passthroughOut.write(data, off, len); true }
        )
        val raw = ByteArray(100) { it.toByte() }
        assertTrue(passConverter.consume(ByteBuffer.wrap(raw)))
        assertTrue(passConverter.flush())
        assertArrayEquals(raw, passthroughOut.toByteArray())

        // 2) 48kHz stereo PCM16 -> 16kHz mono PCM16 (ratio 3:1, 6 input samples -> 2 output samples)
        val downOut = ByteArrayOutputStream()
        val downConverter = PcmDecoder.Converter(
            rate = 48_000,
            channels = 2,
            encoding = AudioFormat.ENCODING_PCM_16BIT,
            sink = { data, off, len -> downOut.write(data, off, len); true }
        )
        val bb = ByteBuffer.allocate(6 * 2 * 2).order(ByteOrder.LITTLE_ENDIAN)
        // First 3 stereo frames: L=1000, R=3000 -> avg=2000
        repeat(3) { bb.putShort(1000); bb.putShort(3000) }
        // Next 3 stereo frames: L=-4000, R=-2000 -> avg=-3000
        repeat(3) { bb.putShort(-4000); bb.putShort(-2000) }
        bb.flip()
        assertTrue(downConverter.consume(bb))
        assertTrue(downConverter.flush())

        val outBuf = ByteBuffer.wrap(downOut.toByteArray()).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(4, outBuf.remaining())
        assertEquals(2000.toShort(), outBuf.short)
        assertEquals((-3000).toShort(), outBuf.short)
    }

    @Test
    fun jobStore_persistsQueueFifoAndRecoversInterruptedJobs() {
        val tempDir = createTempDirectory("job-store-test").toFile()
        try {
            val store = JobStore(tempDir)
            val staged1 = store.stagedInputFile("job-1").apply {
                parentFile?.mkdirs()
                writeBytes(byteArrayOf(1, 2, 3, 4))
            }
            val j1 = store.createJob(
                callerUid = 10123,
                displayName = "first.m4a",
                language = "ja-JP",
                paced = false,
                sourceUriString = null,
                stagedInputPath = staged1.absolutePath,
                nowMs = 1000L,
                jobId = "job-1"
            )
            val j2 = store.createJob(
                callerUid = 10123,
                displayName = "second.m4a",
                language = "ja-JP",
                paced = true,
                sourceUriString = "content://example/audio/2",
                stagedInputPath = null,
                nowMs = 2000L,
                jobId = "job-2"
            )

            // FIFO selection
            assertEquals("job-1", store.nextQueuedJob()?.info?.jobId)

            // Simulate job-1 running when process died (attempt 1 of 3)
            val running1 = j1.copy(
                attemptCount = 1,
                info = j1.info.copy(state = TranscriptionJobInfo.STATE_RUNNING)
            )
            store.save(running1)

            // Reload from a fresh JobStore instance (simulating process restart)
            val restarted = JobStore(tempDir)
            val recovered = restarted.recoverInterruptedJobs(maxAttempts = 3, nowMs = 5000L)
            assertEquals(1, recovered.size)
            assertEquals(TranscriptionJobInfo.STATE_QUEUED, recovered[0].info.state)
            assertEquals("job-1", restarted.nextQueuedJob()?.info?.jobId)

            // Simulate hitting maxAttempts with a partial transcript saved -> STATE_INCOMPLETE
            restarted.transcriptFile("job-1").writeText("途中まで認識できた文章\n", Charsets.UTF_8)
            restarted.save(
                recovered[0].copy(
                    attemptCount = 3,
                    info = recovered[0].info.copy(state = TranscriptionJobInfo.STATE_RUNNING)
                )
            )
            val exhausted = restarted.recoverInterruptedJobs(maxAttempts = 3, nowMs = 9000L)
            assertEquals(1, exhausted.size)
            assertEquals(TranscriptionJobInfo.STATE_INCOMPLETE, exhausted[0].info.state)
            assertEquals(
                TranscriptContentProvider.transcriptUriString("job-1"),
                exhausted[0].info.resultUri
            )
            // Internal staged audio copy should be cleaned up once terminal
            assertFalse(staged1.exists())
            // Next queued job should now be job-2
            assertEquals("job-2", restarted.nextQueuedJob()?.info?.jobId)
            assertEquals(true, restarted.load("job-2")?.info?.paced)
            assertEquals(10123, restarted.load("job-2")?.callerUid)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun jobStore_recoversInterruptedJobWithoutTranscriptAsFailedAndPrunesOldTerminal() {
        val tempDir = createTempDirectory("job-store-prune-test").toFile()
        try {
            val store = JobStore(tempDir)
            val j = store.createJob(
                callerUid = 20001,
                displayName = "lost.wav",
                language = "ja-JP",
                paced = false,
                sourceUriString = null,
                stagedInputPath = File(tempDir, "missing.bin").absolutePath,
                nowMs = 100L,
                jobId = "job-missing"
            )
            store.save(j.copy(attemptCount = 1, info = j.info.copy(state = TranscriptionJobInfo.STATE_RUNNING)))
            val recovered = store.recoverInterruptedJobs(maxAttempts = 3, nowMs = 200L)
            assertEquals(1, recovered.size)
            assertEquals(TranscriptionJobInfo.STATE_FAILED, recovered[0].info.state)

            // Create 5 terminal jobs and prune to keep 2
            for (i in 1..5) {
                val r = store.createJob(
                    callerUid = 20001,
                    displayName = "done-$i.wav",
                    language = "ja-JP",
                    paced = false,
                    sourceUriString = null,
                    stagedInputPath = null,
                    nowMs = i * 1000L,
                    jobId = "done-$i"
                )
                store.save(
                    r.copy(
                        info = r.info.copy(
                            state = TranscriptionJobInfo.STATE_SUCCEEDED,
                            finishedAtMs = i * 1000L
                        )
                    )
                )
            }
            store.pruneOldTerminal(keepCount = 2)
            val remainingIds = store.loadAll().map { it.info.jobId }.toSet()
            assertEquals(setOf("done-4", "done-5"), remainingIds)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun contentProviderPathParser_validatesStrictJobIdsAndKinds() {
        assertEquals(
            TranscriptContentProvider.ParsedPath("abc-123_DEF", "transcript"),
            TranscriptContentProvider.parsePathSegments(listOf("jobs", "abc-123_DEF", "transcript"))
        )
        assertEquals(
            TranscriptContentProvider.ParsedPath("abc-123_DEF", "diagnostics"),
            TranscriptContentProvider.parsePathSegments(listOf("jobs", "abc-123_DEF", "diagnostics"))
        )
        // Reject path traversal, unknown kinds, or malformed paths
        assertEquals(null, TranscriptContentProvider.parsePathSegments(listOf("jobs", "..", "transcript")))
        assertEquals(null, TranscriptContentProvider.parsePathSegments(listOf("jobs", "a/b", "transcript")))
        assertEquals(null, TranscriptContentProvider.parsePathSegments(listOf("jobs", "abc", "source.bin")))
        assertEquals(null, TranscriptContentProvider.parsePathSegments(listOf("other", "abc", "transcript")))
        assertEquals(null, TranscriptContentProvider.parsePathSegments(listOf("jobs", "abc")))
    }

    @Test
    fun pcmConverter_handles24BitUnalignedChunkBoundaries() {
        // 16kHz 1ch 24-bit packed PCM: 3 bytes per frame; feed 2 samples (6 bytes) split as 4 + 2 bytes.
        val out = ByteArrayOutputStream()
        val converter = PcmDecoder.Converter(
            rate = 16_000,
            channels = 1,
            encoding = AudioFormat.ENCODING_PCM_24BIT_PACKED,
            sink = { data, off, len -> out.write(data, off, len); true }
        )
        assertEquals(3, converter.frameBytes)
        // Sample 1: +0x100000 (1048576 / 256 = +4096) -> LE bytes: 0x00, 0x00, 0x10
        // Sample 2: -0x080000 (-524288 / 256 = -2048) -> LE bytes: 0x00, 0x00, 0xF8
        val raw = byteArrayOf(0x00, 0x00, 0x10, 0x00, 0x00, 0xF8.toByte())
        assertTrue(converter.consume(ByteBuffer.wrap(raw, 0, 4)))
        assertTrue(converter.consume(ByteBuffer.wrap(raw, 4, 2)))
        assertTrue(converter.flush())

        val result = ByteBuffer.wrap(out.toByteArray()).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(4, result.remaining())
        assertEquals(4096.toShort(), result.short)
        assertEquals((-2048).toShort(), result.short)
    }

    @Test
    fun activeSessionCoordinator_enforcesMutualExclusionAndNotifiesOnRelease() {
        ActiveSessionCoordinator.resetForTest()
        var releaseCount = 0
        val listener: () -> Unit = { releaseCount++ }
        ActiveSessionCoordinator.addOnReleaseListener(listener)
        try {
            assertTrue(ActiveSessionCoordinator.tryAcquire(ActiveSessionCoordinator.Owner.UI))
            assertFalse(ActiveSessionCoordinator.tryAcquire(ActiveSessionCoordinator.Owner.SERVICE))
            // Re-acquiring by the same owner is idempotent.
            assertTrue(ActiveSessionCoordinator.tryAcquire(ActiveSessionCoordinator.Owner.UI))

            ActiveSessionCoordinator.release(ActiveSessionCoordinator.Owner.SERVICE) // wrong owner: no-op
            assertEquals(0, releaseCount)
            assertEquals(ActiveSessionCoordinator.Owner.UI, ActiveSessionCoordinator.owner())

            ActiveSessionCoordinator.release(ActiveSessionCoordinator.Owner.UI)
            assertEquals(1, releaseCount)
            assertTrue(ActiveSessionCoordinator.tryAcquire(ActiveSessionCoordinator.Owner.SERVICE))
            ActiveSessionCoordinator.release(ActiveSessionCoordinator.Owner.SERVICE)
            assertEquals(2, releaseCount)
        } finally {
            ActiveSessionCoordinator.removeOnReleaseListener(listener)
            ActiveSessionCoordinator.resetForTest()
        }
    }

    @Test
    fun jobStore_preservesSafeExtensionOnStagedInputAndCleansUp() {
        val tempDir = createTempDirectory("job-store-ext-test").toFile()
        try {
            val store = JobStore(tempDir)
            val m4a = store.stagedInputFile("job-ext", "meeting.M4A")
            assertEquals("source.m4a", m4a.name)
            m4a.parentFile?.mkdirs()
            m4a.writeBytes(byteArrayOf(1, 2, 3))

            val unsafe = store.stagedInputFile("job-ext2", "weird.foo/bar")
            assertEquals("source.bin", unsafe.name)

            store.deleteStagedInput("job-ext")
            assertFalse(m4a.exists())
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
