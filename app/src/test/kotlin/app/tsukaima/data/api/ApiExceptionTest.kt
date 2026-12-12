package app.tsukaima.data.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.IOException

/**
 * [ApiException.fromResponse] and [userMessage]: the strings the user sees in toasts and inline errors when
 * Hermes answers with a non-2xx status.
 */
class ApiExceptionTest {

    @Test
    fun aFastApiValidationListJoinsTheMessagesAndSkipsEntriesWithoutOne() {
        val e = ApiException.fromResponse(422, """{"detail":[{"msg":"field required"},{"loc":[]},{"msg":"not an int"}]}""")
        assertEquals(422, e.code)
        assertEquals("field required; not an int", e.detail)
    }

    @Test
    fun aBlankBodyGivesTheBareStatusAndNoDetail() {
        val e = ApiException.fromResponse(500, "  ")
        assertEquals("HTTP 500", e.message)
        assertNull(e.detail)
    }

    @Test
    fun theBodyInTheMessageIsCappedAtThreeHundredCharacters() {
        val e = ApiException.fromResponse(502, "x".repeat(1000))
        assertEquals("HTTP 502: ".length + 300, e.message!!.length)
        assertEquals("HTTP 502: " + "x".repeat(300), e.message)
    }

    @Test
    fun anObjectDetailIsNotADetail() {
        assertNull(ApiException.fromResponse(400, """{"detail":{"a":1}}""").detail)
    }

    @Test
    fun aBlankDetailIsNotADetail() {
        assertNull(ApiException.fromResponse(400, """{"detail":"  "}""").detail)
    }

    @Test
    fun aNullDetailIsNotADetail() {
        assertNull(ApiException.fromResponse(400, """{"detail":null}""").detail)
    }

    @Test
    fun aJsonArrayBodyHasNoDetail() {
        assertNull(ApiException.fromResponse(400, "[1,2]").detail)
    }

    @Test
    fun anHtmlBodyHasNoDetailButStaysInTheMessage() {
        val e = ApiException.fromResponse(502, "<html>")
        assertNull(e.detail)
        assertEquals("HTTP 502: <html>", e.message)
    }

    @Test
    fun userMessagePrefersTheServersDetail() {
        assertEquals("bad", ApiException(400, "HTTP 400", "bad").userMessage())
    }

    @Test
    fun userMessageFallsBackToTheMessageWithoutADetail() {
        assertEquals("HTTP 400", ApiException(400, "HTTP 400").userMessage())
    }

    @Test
    fun userMessageIsNullForABlankMessage() {
        assertNull(IOException(" ").userMessage())
    }

    @Test
    fun userMessageIsThePlainMessageOfAnyOtherFailure() {
        assertEquals("x", IOException("x").userMessage())
    }
}
