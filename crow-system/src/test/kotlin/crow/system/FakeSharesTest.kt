package crow.system

import crow.runtime.TestProcessHost
import crow.signals.detachedRoot
import java.io.File
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FakeSharesTest {

    @Test
    fun autoInstallsFakeSharesOnTestProcessHost() {
        val host = TestProcessHost()
        assertIs<FakeShares>(host.shares)
        host.owner.dispose()
    }

    @Test
    fun holdsOneUndeliveredShareAndDeliversOnceOnFirstAttach() {
        val host = TestProcessHost()
        val fake = host.shares as FakeShares

        val first = IncomingShare(id = "s-1", mimeType = "text/plain", text = "first")
        val second = IncomingShare(id = "s-2", mimeType = "text/plain", text = "second")
        fake.send(first)
        assertEquals(first, fake.heldUndeliveredShare)
        assertFalse(first.isReleased)

        // Second undelivered share replaces and releases the first.
        fake.send(second)
        assertEquals(second, fake.heldUndeliveredShare)
        assertTrue(first.isReleased)
        assertEquals(listOf("s-1"), fake.releasedIds)

        val receivedA = ArrayList<IncomingShare>()
        val unsubA = fake.onShare { receivedA += it }
        assertEquals(listOf(second), receivedA)
        assertNull(fake.heldUndeliveredShare)

        // A second handler attaching later does NOT replay the already-delivered share.
        val receivedB = ArrayList<IncomingShare>()
        val unsubB = fake.onShare { receivedB += it }
        assertTrue(receivedB.isEmpty())

        // Live warm share delivers to all attached handlers.
        val third = IncomingShare(id = "s-3", mimeType = "text/plain", text = "third")
        fake.send(third)
        assertEquals(listOf(second, third), receivedA)
        assertEquals(listOf(third), receivedB)

        // Calling release() records id once (idempotent).
        third.release()
        third.release()
        assertTrue(third.isReleased)
        assertEquals(listOf("s-1", "s-3"), fake.releasedIds)

        unsubA()
        unsubB()
        host.owner.dispose()
    }

    @Test
    fun ownerCleanupUnsubscribesAndDirectShareReportsShortcutUsed() {
        val host = TestProcessHost()
        val shortcuts = host.shortcuts as FakeShortcuts
        val fake = host.shares as FakeShares

        val received = ArrayList<IncomingShare>()
        val childOwner =
            detachedRoot {
                fake.onShare { received += it }
                crow.signals.currentOwner()!!
            }

        val direct =
            IncomingShare(
                id = "d-1",
                mimeType = "text/plain",
                text = "hello",
                shortcutId = "raven:primary",
            )
        fake.send(direct)
        assertEquals(listOf(direct), received)
        assertEquals(listOf("raven:primary"), shortcuts.usedIds)

        childOwner.dispose()

        // After owner cleanup, a new share is held rather than sent to the disposed handler.
        val afterDispose = IncomingShare(id = "d-2", mimeType = "text/plain", text = "held")
        fake.send(afterDispose)
        assertEquals(listOf(direct), received)
        assertEquals(afterDispose, fake.heldUndeliveredShare)

        host.owner.dispose()
        assertTrue(afterDispose.isReleased)
    }

    @Test
    fun urlExtractionAcceptsSingleHttpAndHttpsOnly() {
        assertEquals("https://crow.build/docs?a=1#top", extractSingleWebUrl("  https://crow.build/docs?a=1#top  "))
        assertEquals("http://example.com", extractSingleWebUrl("http://example.com"))
        assertNull(extractSingleWebUrl(null))
        assertNull(extractSingleWebUrl("   "))
        assertNull(extractSingleWebUrl("check out https://crow.build"))
        assertNull(extractSingleWebUrl("https://a.com https://b.com"))
        assertNull(extractSingleWebUrl("javascript:alert(1)"))
        assertNull(extractSingleWebUrl("file:///etc/passwd"))
        assertNull(extractSingleWebUrl("content://com.example/1"))
        assertNull(extractSingleWebUrl("intent://scan/#Intent;end"))
        assertNull(extractSingleWebUrl("https:///no-host"))
    }

    @Test
    fun displayNameSanitizerAndCapsRespectInvariantsAcrossRandomInputs() {
        assertEquals("photo.jpg", sanitizeDisplayName("photo.jpg"))
        assertEquals("____etc_passwd", sanitizeDisplayName("../../etc/passwd"))
        assertEquals("a_b_c", sanitizeDisplayName("a/b\\c\u0000\n\r\t"))
        assertNull(sanitizeDisplayName("   \n\t  "))

        val rng = Random(42)
        val alphabet = "abcXYZ012/\\.\n\r\t\u0000\u007F-_ "
        repeat(200) {
            val rawName = CharArray(rng.nextInt(0, 260)) { alphabet[rng.nextInt(alphabet.length)] }.concatToString()
            val clean = sanitizeDisplayName(rawName)
            if (clean != null) {
                assertTrue(clean.length <= IncomingShare.MAX_DISPLAY_NAME_LENGTH)
                assertFalse('/' in clean)
                assertFalse('\\' in clean)
                assertFalse(".." in clean)
                assertTrue(clean.none { it.code < 0x20 || it.code == 0x7F })
            }

            val rawText = "x".repeat(rng.nextInt(0, IncomingShare.MAX_TEXT_LENGTH + 512))
            val capped = capShareText(rawText, IncomingShare.MAX_TEXT_LENGTH)
            if (rawText.isEmpty()) {
                assertNull(capped.value)
                assertFalse(capped.truncated)
            } else {
                assertTrue(capped.value!!.length <= IncomingShare.MAX_TEXT_LENGTH)
                assertEquals(rawText.length > IncomingShare.MAX_TEXT_LENGTH, capped.truncated)
            }
        }
    }

    @Test
    fun magicByteSniffingRecognizesCommonMediaFormats() {
        assertEquals(
            "image/png",
            sniffMimeType(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0)),
        )
        assertEquals(
            "image/jpeg",
            sniffMimeType(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())),
        )
        assertEquals("image/gif", sniffMimeType("GIF89a1234".toByteArray()))
        assertEquals("image/webp", sniffMimeType("RIFF1234WEBPvp8 ".toByteArray()))
        assertEquals("application/pdf", sniffMimeType("%PDF-1.7\n".toByteArray()))
        assertEquals(
            "image/heic",
            sniffMimeType(byteArrayOf(0, 0, 0, 24) + "ftypheic".toByteArray()),
        )
        assertEquals(
            "image/avif",
            sniffMimeType(byteArrayOf(0, 0, 0, 24) + "ftypavif".toByteArray()),
        )
        assertEquals(
            "video/mp4",
            sniffMimeType(byteArrayOf(0, 0, 0, 24) + "ftypisom".toByteArray()),
        )
        assertNull(sniffMimeType("<html><body>hi</body></html>".toByteArray()))
        assertEquals("jpg", extensionForMimeType("image/jpeg"))
        assertEquals("bin", extensionForMimeType(null))
        assertEquals(0L, SharedStream(File("a.bin")).sizeBytes)
    }
}
