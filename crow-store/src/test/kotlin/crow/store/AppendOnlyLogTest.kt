package crow.store

import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AppendOnlyLogTest {

    @Test
    fun inMemoryAndFileLogSupportAppendBatchReadCodecCompactionAndRestore() {
        val dir = Files.createTempDirectory("crow-log-basic-").toFile()
        try {
            val logs =
                listOf<AppendOnlyLog>(
                    InMemoryAppendOnlyLog(),
                    FileAppendOnlyLog(File(dir, "events.log")),
                )
            for (log in logs) {
                log.use { l ->
                    assertEquals(0L, l.lastSequence())
                    assertEquals(emptyList(), l.readFrom())

                    val s1 = l.append("first".encodeToByteArray(), timestampMillis = 100L)
                    assertEquals(1L, s1)
                    val batch =
                        l.appendBatch(
                            listOf("second".encodeToByteArray(), "third".encodeToByteArray()),
                            timestampMillis = 200L,
                        )
                    assertEquals(listOf(2L, 3L), batch)
                    assertEquals(3L, l.lastSequence())

                    val s4 = l.append("fourth", StoreCodecs.StringCodec, timestampMillis = 300L)
                    assertEquals(4L, s4)

                    val all = l.readFrom(afterSeq = 0L)
                    assertEquals(4, all.size)
                    assertEquals(listOf(1L, 2L, 3L, 4L), all.map { it.sequence })
                    assertEquals(listOf(100L, 200L, 200L, 300L), all.map { it.timestampMillis })
                    assertContentEquals("second".encodeToByteArray(), all[1].payload)

                    // Limit & pagination
                    val page = l.readFrom(afterSeq = 1L, limit = 2)
                    assertEquals(listOf(2L, 3L), page.map { it.sequence })

                    val decoded = l.readDecodedFrom(StoreCodecs.StringCodec, afterSeq = 2L)
                    assertEquals(listOf("third", "fourth"), decoded.map { it.value })

                    // Compact before sequence 3: keeps 3 and 4, preserves lastSequence = 4
                    l.truncateBefore(3L)
                    assertEquals(4L, l.lastSequence())
                    assertEquals(listOf(3L, 4L), l.readFrom().map { it.sequence })
                    val s5 = l.append("fifth".encodeToByteArray(), timestampMillis = 400L)
                    assertEquals(5L, s5)

                    // Compact past everything: empty entries, monotonic sequence continues at 6
                    l.truncateBefore(10L)
                    assertEquals(5L, l.lastSequence())
                    assertTrue(l.readFrom().isEmpty())
                    assertEquals(6L, l.append("sixth".encodeToByteArray(), timestampMillis = 500L))

                    // Restore replaces contents cleanly
                    val snapshot =
                        listOf(
                            LogEntry(10L, 1000L, "ten".encodeToByteArray()),
                            LogEntry(11L, 1001L, "eleven".encodeToByteArray()),
                        )
                    l.restore(snapshot, lastSequence = 11L)
                    assertEquals(11L, l.lastSequence())
                    assertEquals(listOf(10L, 11L), l.readFrom().map { it.sequence })
                    assertEquals(12L, l.append("twelve".encodeToByteArray(), timestampMillis = 1002L))
                }
                // Operations after close throw
                assertFailsWith<IllegalStateException> { log.lastSequence() }
                assertFailsWith<IllegalStateException> { log.append("x".encodeToByteArray()) }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun fileLogRecoversCleanlyFromTornTailAtEverySingleByteOffset() {
        val dir = Files.createTempDirectory("crow-log-chaos-").toFile()
        try {
            val baseFile = File(dir, "base.log")
            val payload1 = "committed-record-one".encodeToByteArray()
            val payload2 = "committed-record-two-with-more-bytes".encodeToByteArray()
            val payload3 = "third-record-that-crashes-mid-write-0123456789".encodeToByteArray()

            FileAppendOnlyLog(baseFile).use { log ->
                assertEquals(1L, log.append(payload1, timestampMillis = 10L))
                assertEquals(2L, log.append(payload2, timestampMillis = 20L))
            }
            val sizeAfterTwo = baseFile.length()

            FileAppendOnlyLog(baseFile).use { log ->
                assertEquals(3L, log.append(payload3, timestampMillis = 30L))
            }
            val sizeAfterThree = baseFile.length()
            assertTrue(sizeAfterThree > sizeAfterTwo)
            assertTrue(FileAppendOnlyLog.verify(baseFile).isValid)

            val fullBytes = baseFile.readBytes()

            // Simulate crash at EVERY byte boundary inside record #3
            for (cutSize in (sizeAfterTwo + 1L) until sizeAfterThree) {
                val torn = File(dir, "torn-$cutSize.log")
                torn.writeBytes(fullBytes.copyOf(cutSize.toInt()))

                val check = FileAppendOnlyLog.verify(torn)
                assertFalse(check.isValid, "Expected verify() to flag torn tail at cutSize=$cutSize")
                assertEquals(2, check.validEntryCount)
                assertEquals(sizeAfterTwo, check.validBytes)
                assertEquals(2L, check.lastValidSequence)

                FileAppendOnlyLog(torn).use { recovered ->
                    assertEquals(sizeAfterThree - sizeAfterTwo - (sizeAfterThree - cutSize), recovered.recoveredTruncatedBytes)
                    assertEquals(2L, recovered.lastSequence())
                    val entries = recovered.readFrom()
                    assertEquals(2, entries.size)
                    assertContentEquals(payload1, entries[0].payload)
                    assertContentEquals(payload2, entries[1].payload)

                    // Subsequent appends continue cleanly at seq 3
                    assertEquals(3L, recovered.append("after-recovery".encodeToByteArray(), timestampMillis = 40L))
                }
                assertTrue(FileAppendOnlyLog.verify(torn).isValid)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun fileLogDetectsBitFlipCorruptionAndTrailingZeros() {
        val dir = Files.createTempDirectory("crow-log-crc-").toFile()
        try {
            val file = File(dir, "crc.log")
            FileAppendOnlyLog(file).use { log ->
                log.append("alpha".encodeToByteArray(), 1L)
                log.append("beta".encodeToByteArray(), 2L)
            }
            val sizeAfterTwo = file.length()
            FileAppendOnlyLog(file).use { log ->
                log.append("gamma-corrupt-me".encodeToByteArray(), 3L)
            }

            // Flip 1 bit inside record #3's payload
            RandomAccessFile(file, "rw").use { raf ->
                val targetPos = sizeAfterTwo + 26L
                raf.seek(targetPos)
                val b = raf.readByte()
                raf.seek(targetPos)
                raf.writeByte(b.toInt() xor 0x01)
            }

            val verifyResult = FileAppendOnlyLog.verify(file)
            assertFalse(verifyResult.isValid)
            assertEquals(2, verifyResult.validEntryCount)

            FileAppendOnlyLog(file).use { recovered ->
                assertTrue(recovered.recoveredTruncatedBytes > 0L)
                assertEquals(2L, recovered.lastSequence())
                assertEquals(listOf("alpha", "beta"), recovered.readDecodedFrom(StoreCodecs.StringCodec).map { it.value })
            }

            // Append trailing NUL bytes (simulating preallocated filesystem tail)
            file.appendBytes(ByteArray(64))
            FileAppendOnlyLog(file).use { recovered ->
                assertEquals(64L, recovered.recoveredTruncatedBytes)
                assertEquals(2L, recovered.lastSequence())
            }
            assertTrue(FileAppendOnlyLog.verify(file).isValid)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun fileLogHandlesConcurrentAppendsWithStrictMonotonicSequences() {
        val dir = Files.createTempDirectory("crow-log-conc-").toFile()
        val pool = Executors.newFixedThreadPool(4)
        try {
            val file = File(dir, "concurrent.log")
            val threads = 4
            val perThread = 25
            FileAppendOnlyLog(file, syncOnWrite = false).use { log ->
                val tasks =
                    (0 until threads).map { t ->
                        Callable {
                            (0 until perThread).map { i ->
                                log.append("t$t-$i".encodeToByteArray(), timestampMillis = i.toLong())
                            }
                        }
                    }
                val allSeqs = pool.invokeAll(tasks).flatMap { it.get() }.sorted()
                assertEquals((1L..(threads * perThread).toLong()).toList(), allSeqs)
                log.flush()
            }
            FileAppendOnlyLog(file).use { reopened ->
                assertEquals((threads * perThread).toLong(), reopened.lastSequence())
                assertEquals(threads * perThread, reopened.readFrom().size)
            }
        } finally {
            pool.shutdownNow()
            dir.deleteRecursively()
        }
    }
}
