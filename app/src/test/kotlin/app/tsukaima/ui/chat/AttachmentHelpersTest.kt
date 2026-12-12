package app.tsukaima.ui.chat

import java.io.ByteArrayInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The small pure [Attachments] helpers: the composer chip's size line, the image filename Hermes picks the type
 * from, the 12 MB read cap that keeps one upload inside OkHttp's frame queue, and the data URL for files.
 * ([Attachments.tooLarge] is covered in ChatViewModelTest.)
 */
class AttachmentHelpersTest {
    @Test
    fun humanSizeShowsBytesThenRoundedKilobytesThenOneDecimalMegabytes() {
        assertEquals("0 B", Attachments.humanSize(0))
        assertEquals("999 B", Attachments.humanSize(999))
        assertEquals("1 KB", Attachments.humanSize(1_000))
        assertEquals("1 KB", Attachments.humanSize(1_499))
        assertEquals("2 KB", Attachments.humanSize(1_500))
        assertEquals("999 KB", Attachments.humanSize(999_499))
        assertEquals("1.0 MB", Attachments.humanSize(1_000_000))
        assertEquals("12.0 MB", Attachments.humanSize(12_000_000))
    }

    @Test
    fun imageFilenameKeepsAKnownExtensionAndOtherwiseAddsOneFromTheMimeType() {
        assertEquals("shot.PNG", Attachments.imageFilename("shot.PNG", "image/png"))
        assertEquals("photo.jpg", Attachments.imageFilename("photo", "image/jpeg"))
        assertEquals("photo.webp", Attachments.imageFilename("photo", "IMAGE/WEBP"))
        assertEquals("photo.png", Attachments.imageFilename("photo", null))
    }

    @Test
    fun readCappedReturnsUpToTheCapAndNullPastIt() {
        val empty = Attachments.readCapped(ByteArrayInputStream(ByteArray(0)))
        assertNotNull(empty)
        assertEquals(0, empty!!.size)
        val atCap = Attachments.readCapped(ByteArrayInputStream(ByteArray(Attachments.MAX_BYTES)))
        assertNotNull(atCap)
        assertEquals(Attachments.MAX_BYTES, atCap!!.size)
        assertNull(Attachments.readCapped(ByteArrayInputStream(ByteArray(Attachments.MAX_BYTES + 1))))
    }

    @Test
    fun dataUrlFallsBackToOctetStreamWithoutAMimeType() {
        assertEquals("data:application/octet-stream;base64,QQ==", Attachments.dataUrl(null, "QQ=="))
        assertEquals("data:text/plain;base64,QQ==", Attachments.dataUrl("text/plain", "QQ=="))
    }
}
