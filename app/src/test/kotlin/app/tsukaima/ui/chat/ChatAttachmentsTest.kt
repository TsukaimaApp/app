package app.tsukaima.ui.chat

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import app.tsukaima.data.api.HermesJson
import app.tsukaima.data.gateway.GatewaySession
import app.tsukaima.data.gateway.PdfPagesUnavailable
import app.tsukaima.data.gateway.RpcException
import app.tsukaima.data.gateway.RpcTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.Base64

/** PDFs go through `pdf.attach`: the pages are queued as images, so the chip carries page paths and no text ref. */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatAttachmentsTest {
    private val live = "d4fb0dea"

    private class Transport : RpcTransport {
        val calls = mutableListOf<Pair<String, JsonObject>>()
        val results = mutableMapOf<String, JsonObject>()
        val errors = mutableMapOf<String, RpcException>()
        var gate: CompletableDeferred<Unit>? = null

        /** 1-based calls of `image.detach` that fail. */
        val failingDetaches = mutableSetOf<Int>()
        val timeouts = mutableMapOf<String, Long>()

        /** Hermes 1.0's gateway wire: `pdf.attach` is not served there ([PdfPagesUnavailable]). */
        var noPdfPages = false

        override suspend fun requestSlow(method: String, params: JsonObject, timeoutMs: Long): JsonObject {
            timeouts[method] = timeoutMs
            return request(method, params)
        }

        fun last(method: String) = calls.last { it.first == method }.second
        fun count(method: String) = calls.count { it.first == method }

        override suspend fun request(method: String, params: JsonObject): JsonObject {
            calls += method to params
            if (method == "pdf.attach") gate?.await()
            if (method == "pdf.attach" && noPdfPages) throw PdfPagesUnavailable()
            errors.remove(method)?.let { throw it }
            if (method == "image.detach" && count(method) in failingDetaches) throw RpcException(4040, "not queued")
            return results[method] ?: JsonObject(emptyMap())
        }

        override fun respond(id: String, result: JsonObject) = true
        override fun respondError(id: String, code: Int, message: String) = true
    }

    private class File(val name: String, val mime: String?, val bytes: ByteArray) : PickedFile {
        override fun describe() = FileInfo(name, mime, bytes.size.toLong())
        override fun open() = java.io.ByteArrayInputStream(bytes)
    }

    private val pdfBytes = "%PDF-1.7\n1 0 obj\n".toByteArray()
    private val pdf = File("report.pdf", "application/pdf", pdfBytes)

    private fun obj(s: String): JsonObject = HermesJson.parseToJsonElement(s).jsonObject

    private fun pdfResult(pages: Int) = obj(
        """{"attached":true,"filename":"report.pdf","pages_attached":$pages,
           "pages":[${(1..pages).joinToString(",") { """{"path":"/h/images/pdf_p$it.png","page":$it,"width":1275,"height":1650}""" }}],
           "count":$pages,"text":"[User attached PDF: report.pdf ($pages page(s))]"}""",
    )

    private class Harness(scope: TestScope, live: String, onReleased: (PickedFile) -> Unit = {}) {
        val transport = Transport()
        val toasts = mutableListOf<String>()
        val state = MutableStateFlow(ChatUiState())
        private val backend = Proxy.newProxyInstance(ChatBackend::class.java.classLoader, arrayOf(ChatBackend::class.java)) { _, m, args ->
            if (m.name == "toast") toasts += args[0] as String else error("unexpected ChatBackend.${m.name}")
        } as ChatBackend
        val dispatcher = StandardTestDispatcher(scope.testScheduler)
        val attachments = ChatAttachments(GatewaySession(transport), backend, scope, dispatcher, state, onReleased) { live }
        val chips get() = state.value.attachments
    }

    private val imageAttached = """{"attached":true,"path":"/h/images/upload_1.png","count":1,"width":1,"height":1}"""

    @Test
    fun theComposerTakesAtMostTenImagesAndSaysSo() = runTest {
        val released = mutableListOf<PickedFile>()
        val h = Harness(this, live) { released += it }
        h.transport.results["image.attach_bytes"] = obj(imageAttached)
        h.transport.results["file.attach"] = obj("""{"attached":true,"name":"notes.txt","path":"/w/notes.txt","ref_text":"@file:notes.txt"}""")

        val shots = (1..12).map { File("shot$it.png", "image/png", byteArrayOf(1)) }
        h.attachments.attach(shots + File("notes.txt", "text/plain", byteArrayOf(2)))
        advanceUntilIdle()

        assertEquals((1..10).map { "shot$it.png" } + "notes.txt", h.chips.map { it.name })
        assertTrue(h.chips.all { it.status == AttachmentStatus.Ready })
        assertEquals(10, h.transport.count("image.attach_bytes"))
        assertEquals(listOf("shot11.png", "shot12.png"), released.map { (it as File).name })
        assertEquals(listOf(Attachments.TOO_MANY_IMAGES), h.toasts)
    }

    @Test
    fun aScreenPictureInTheComposerCountsAsOneOfTheTenButAPdfDoesNot() = runTest {
        val h = Harness(this, live)
        h.transport.results["image.attach_bytes"] = obj(imageAttached)
        h.transport.results["pdf.attach"] = pdfResult(2)
        // A failed send put its screen picture back in the composer, next to eight picked images.
        val screen = PendingAttachment("screen-1", "screen.jpg", AttachmentKind.Image, 9, AttachmentStatus.Ready, serverPath = "/h/images/s.jpg", liveSessionId = live)
        h.state.value = ChatUiState(attachments = listOf(screen) + (1..8).map { PendingAttachment("p$it", "p$it.png", AttachmentKind.Image, 9, AttachmentStatus.Ready) })

        h.attachments.attach(listOf(File("a.png", "image/png", byteArrayOf(1)), pdf, File("b.png", "image/png", byteArrayOf(1))))
        advanceUntilIdle()

        assertEquals(listOf("a.png", "report.pdf"), h.chips.drop(9).map { it.name })
        assertEquals(listOf(Attachments.TOO_MANY_IMAGES), h.toasts)
    }

    @Test
    fun aPdfBecomesAFileWhereTheServerRendersNoPages() = runTest {
        val h = Harness(this, live)
        h.transport.noPdfPages = true
        h.transport.results["file.attach"] = obj("""{"attached":true,"name":"report.pdf","path":"/w/.hermes/attachments/report.pdf","ref_text":"@file:.hermes/attachments/report.pdf"}""")

        h.attachments.attach(listOf(pdf))
        advanceUntilIdle()

        val params = h.transport.last("file.attach")
        assertEquals("data:application/pdf;base64," + Base64.getEncoder().encodeToString(pdfBytes), params["data_url"]!!.jsonPrimitive.content)
        assertEquals("report.pdf", params["name"]!!.jsonPrimitive.content)
        val chip = h.chips.single()
        assertEquals(AttachmentKind.File, chip.kind)
        assertEquals(AttachmentStatus.Ready, chip.status)
        assertEquals("@file:.hermes/attachments/report.pdf", chip.refText)
        assertTrue(chip.pagePaths.isEmpty())
        assertTrue(h.toasts.isEmpty())
    }

    @Test
    fun aBmpTheServerRefusesAsAnImageBecomesAFile() = runTest {
        val h = Harness(this, live)
        // Hermes 1.0's gateway stages no BMP: `image.attach_bytes` answers 4001 `invalid_params`.
        h.transport.errors["image.attach_bytes"] = RpcException(4001, "invalid_params")
        h.transport.results["file.attach"] = obj("""{"attached":true,"name":"scan.bmp","path":"/w/.hermes/attachments/scan.bmp","ref_text":"@file:.hermes/attachments/scan.bmp"}""")
        val bmpBytes = byteArrayOf(0x42, 0x4d, 1, 2)

        h.attachments.attach(listOf(File("scan", "image/bmp", bmpBytes)))
        advanceUntilIdle()

        assertEquals("scan.bmp", h.transport.last("image.attach_bytes")["filename"]!!.jsonPrimitive.content)
        val params = h.transport.last("file.attach")
        assertEquals("data:image/bmp;base64," + Base64.getEncoder().encodeToString(bmpBytes), params["data_url"]!!.jsonPrimitive.content)
        assertEquals("scan.bmp", params["name"]!!.jsonPrimitive.content)
        val chip = h.chips.single()
        assertEquals(AttachmentKind.File, chip.kind)
        assertEquals(AttachmentStatus.Ready, chip.status)
        assertEquals("@file:.hermes/attachments/scan.bmp", chip.refText)
        assertFalse("a workspace file is not queued for the turn", chip.queued)
        assertTrue(h.toasts.isEmpty())
    }

    @Test
    fun aBmpTheServerTakesStaysAQueuedImageAndOtherRefusalsStillFail() = runTest {
        val h = Harness(this, live)
        h.transport.results["image.attach_bytes"] = obj(imageAttached)
        h.attachments.attach(listOf(File("old.bmp", "image/bmp", byteArrayOf(1))))
        advanceUntilIdle()
        assertEquals(AttachmentKind.Image, h.chips.single().kind)
        assertEquals(AttachmentStatus.Ready, h.chips.single().status)

        // Only a BMP's `invalid_params` falls back: a PNG refused, or a BMP refused for another reason, fails as before.
        h.transport.errors["image.attach_bytes"] = RpcException(4001, "invalid_params")
        h.attachments.attach(listOf(File("shot.png", "image/png", byteArrayOf(1))))
        advanceUntilIdle()
        h.transport.errors["image.attach_bytes"] = RpcException(4001, "storage_unavailable")
        h.attachments.attach(listOf(File("scan.bmp", "image/bmp", byteArrayOf(1))))
        advanceUntilIdle()

        assertEquals(listOf(AttachmentStatus.Ready, AttachmentStatus.Failed, AttachmentStatus.Failed), h.chips.map { it.status })
        assertEquals(0, h.transport.count("file.attach"))
        assertEquals(listOf("Couldn’t attach shot.png: invalid_params", "Couldn’t attach scan.bmp: storage_unavailable"), h.toasts)
    }

    @Test
    fun pdfIsRoutedToPdfAttach() = runTest {
        val h = Harness(this, live)
        h.transport.results["pdf.attach"] = pdfResult(3)

        h.attachments.attach(listOf(pdf))
        advanceUntilIdle()

        val params = h.transport.last("pdf.attach")
        assertEquals(setOf("session_id", "content_base64", "filename"), params.keys)
        assertEquals(live, params["session_id"]!!.jsonPrimitive.content)
        assertEquals(Base64.getEncoder().encodeToString(pdfBytes), params["content_base64"]!!.jsonPrimitive.content)
        assertEquals("report.pdf", params["filename"]!!.jsonPrimitive.content)
        assertEquals(0, h.transport.count("file.attach") + h.transport.count("image.attach_bytes"))

        val chip = h.chips.single()
        assertEquals(AttachmentKind.Pdf, chip.kind)
        assertEquals(AttachmentStatus.Ready, chip.status)
        assertEquals(3, chip.pages)
        assertNull("a stock server line is not a note", chip.note)
        assertEquals((1..3).map { "/h/images/pdf_p$it.png" }, chip.pagePaths)
        assertEquals(live, chip.liveSessionId)
        assertNull("the pages ride as queued images", chip.refText)
        assertTrue(chip.queued)
        assertEquals("rendering needs longer than the default deadline", GatewaySession.PDF_TIMEOUT_MS, h.transport.timeouts["pdf.attach"])
    }

    @Test
    fun pageCountFallsBackToThePagePaths() = runTest {
        val h = Harness(this, live)
        h.transport.results["pdf.attach"] = obj(pdfResult(2).toString().replace("\"pages_attached\":2", "\"pages_attached\":0"))
        h.attachments.attach(listOf(pdf))
        advanceUntilIdle()
        assertEquals(2, h.chips.single().pages)
        assertEquals(AttachmentStatus.Ready, h.chips.single().status)
    }

    @Test
    fun aFailedPageDetachStillDetachesTheRest() = runTest {
        val h = Harness(this, live)
        h.transport.results["pdf.attach"] = pdfResult(4)
        h.transport.failingDetaches += 2
        h.attachments.attach(listOf(pdf))
        advanceUntilIdle()

        h.attachments.remove(h.chips.single().localId)
        advanceUntilIdle()
        assertEquals(
            (1..4).map { "/h/images/pdf_p$it.png" },
            h.transport.calls.filter { it.first == "image.detach" }.map { it.second["path"]!!.jsonPrimitive.content },
        )
        assertEquals(listOf("Couldn’t remove 1 page of report.pdf"), h.toasts)
    }

    @Test
    fun pdfKindFromMimeOrName() {
        assertEquals(AttachmentKind.Pdf, Attachments.kindFor("application/pdf", "x"))
        assertEquals(AttachmentKind.Pdf, Attachments.kindFor("application/x-pdf", "x"))
        assertEquals(AttachmentKind.Pdf, Attachments.kindFor(null, "Scan.PDF"))
        assertEquals(AttachmentKind.Pdf, Attachments.kindFor("application/octet-stream", "scan.pdf"))
        assertEquals(AttachmentKind.File, Attachments.kindFor("text/plain", "notes.pdf"))
        assertEquals(AttachmentKind.File, Attachments.kindFor(null, "notes.txt"))
        assertEquals(AttachmentKind.Image, Attachments.kindFor("image/png", "shot.png"))
    }

    @Test
    fun pdfPageCapNote() {
        val stock = "[User attached PDF: report.pdf (25 page(s))]"
        assertEquals("First 25 pages attached", Attachments.pdfPageCapNote(Attachments.PDF_MAX_PAGES, stock))
        assertNull(Attachments.pdfPageCapNote(3, "[User attached PDF: report.pdf (3 page(s))]"))
        assertNull(Attachments.pdfPageCapNote(3, null))
        assertNull(Attachments.pdfPageCapNote(3, " "))
        assertEquals("Pages 2–4 only", Attachments.pdfPageCapNote(3, "Pages 2–4 only"))
        assertEquals("1 page", Attachments.pageCount(1))
        assertEquals("3 pages", Attachments.pageCount(3))
    }

    @Test
    fun pdfAtThePageCapCarriesANote() = runTest {
        val h = Harness(this, live)
        h.transport.results["pdf.attach"] = pdfResult(Attachments.PDF_MAX_PAGES)
        h.attachments.attach(listOf(pdf))
        advanceUntilIdle()
        assertEquals("First 25 pages attached", h.chips.single().note)
    }

    @Test
    fun removingAPdfDetachesEveryPage() = runTest {
        val h = Harness(this, live)
        h.transport.results["pdf.attach"] = pdfResult(3)
        h.attachments.attach(listOf(pdf))
        advanceUntilIdle()

        h.attachments.remove(h.chips.single().localId)
        advanceUntilIdle()
        val detached = h.transport.calls.filter { it.first == "image.detach" }.map { it.second }
        assertEquals((1..3).map { "/h/images/pdf_p$it.png" }, detached.map { it["path"]!!.jsonPrimitive.content })
        assertTrue(detached.all { it["session_id"]!!.jsonPrimitive.content == live })
        assertTrue(h.chips.isEmpty())
    }

    @Test
    fun promptTextAddsNoRefForAPdf() {
        val chip = PendingAttachment("a1", "report.pdf", AttachmentKind.Pdf, 9, AttachmentStatus.Ready, pages = 2, pagePaths = listOf("/a", "/b"))
        val notes = PendingAttachment("a2", "notes.txt", AttachmentKind.File, 9, AttachmentStatus.Ready, refText = "@file:notes.txt")
        val image = PendingAttachment("a3", "shot.png", AttachmentKind.Image, 9, AttachmentStatus.Ready)
        assertEquals("hi", Attachments.promptText("hi", listOf(chip)))
        assertEquals("@file:notes.txt\n\nhi", Attachments.promptText("hi", listOf(chip, notes)))
        assertEquals("See the attached PDF.", Attachments.promptText("", listOf(chip)))
        assertEquals("See the attached PDFs.", Attachments.promptText("", listOf(chip, chip.copy(localId = "a4"))))
        assertEquals("See the attachments.", Attachments.promptText("", listOf(chip, image)))
        assertEquals("See the attached image.", Attachments.promptText("", listOf(image)))
    }

    @Test
    fun serverErrorMarksThePdfFailedAndRetryReuploads() = runTest {
        val h = Harness(this, live)
        h.transport.errors["pdf.attach"] = RpcException(5028, "pdftoppm produced no pages (corrupt PDF?)")
        h.attachments.attach(listOf(pdf))
        advanceUntilIdle()
        assertEquals(AttachmentStatus.Failed, h.chips.single().status)
        assertEquals(1, h.toasts.size)
        assertTrue(h.toasts.single(), h.toasts.single().startsWith("Couldn’t attach report.pdf"))

        h.transport.results["pdf.attach"] = pdfResult(2)
        h.attachments.retry(h.chips.single().localId)
        advanceUntilIdle()
        assertEquals(AttachmentStatus.Ready, h.chips.single().status)
        assertEquals(2, h.chips.single().pages)
        assertEquals(2, h.transport.count("pdf.attach"))
    }

    @Test
    fun oversizedPdfRejectedWithTheFileCap() = runTest {
        val h = Harness(this, live)
        h.attachments.attach(listOf(File("big.pdf", "application/pdf", ByteArray(Attachments.MAX_BYTES + 1))))
        advanceUntilIdle()
        assertEquals(listOf(Attachments.TOO_LARGE), h.toasts)
        assertTrue(h.chips.isEmpty())
        assertEquals(0, h.transport.count("pdf.attach"))
    }

    @Test
    fun newLiveSessionFailsAQueuedPdf() = runTest {
        val h = Harness(this, live)
        h.transport.results["pdf.attach"] = pdfResult(2)
        h.attachments.attach(listOf(pdf))
        advanceUntilIdle()

        h.attachments.onLiveSession("beef0001")
        val chip = h.chips.single()
        assertEquals(AttachmentStatus.Failed, chip.status)
        assertTrue(chip.pagePaths.isEmpty())
        assertNull(chip.liveSessionId)
    }

    @Test
    fun removedWhileUploadingDetachesThePages() = runTest {
        val h = Harness(this, live)
        h.transport.results["pdf.attach"] = pdfResult(2)
        h.transport.gate = CompletableDeferred()
        h.attachments.attach(listOf(pdf))
        advanceUntilIdle()
        assertEquals(1, h.transport.count("pdf.attach"))
        h.attachments.remove(h.chips.single().localId)
        h.transport.gate!!.complete(Unit)
        advanceUntilIdle()
        assertTrue(h.chips.isEmpty())
        assertEquals(listOf("/h/images/pdf_p1.png", "/h/images/pdf_p2.png"),
            h.transport.calls.filter { it.first == "image.detach" }.map { it.second["path"]!!.jsonPrimitive.content })
        assertFalse(h.transport.calls.any { it.first == "file.attach" })
    }
}
