package app.tsukaima.data.prefs

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerUrlTest {
    @Test
    fun addsHttpScheme() {
        assertEquals("http://hermes:9119", ServerUrl.normalize("hermes:9119"))
    }

    @Test
    fun stripsTrailingSlashAndQueryButKeepsAPath() {
        assertEquals("http://hermes:9119", ServerUrl.normalize("http://hermes:9119/"))
        // D20: a path is kept (a reverse-proxy sub-path); a pasted dashboard page falls back to the root at sign-in.
        assertEquals("http://hermes:9119/login", ServerUrl.normalize("http://hermes:9119/login?x=1"))
    }

    @Test
    fun aPathIsKeptWithoutEmptySegmentsQueryOrFragmentAndInItsOwnCase() {
        val cases = listOf(
            "https://host/hermes" to "https://host/hermes",
            "https://host/hermes/" to "https://host/hermes",
            "https://host/hermes//" to "https://host/hermes",
            "https://host//" to "https://host",
            "https://HOST:443/Hermes/Api/?q=1#f" to "https://host/Hermes/Api",
            "host:8080/a//b/" to "http://host:8080/a/b",
            "https://user:pw@host/hermes" to "https://host/hermes",
            "https://host/a/../hermes/./x" to "https://host/hermes/x",
            "https://host/my%20hermes/" to "https://host/my%20hermes",
            "https://host/my hermes" to "https://host/my%20hermes",
            "http://[::1]:9119/hermes/" to "http://[::1]:9119/hermes",
        )
        for ((input, expected) in cases) assertEquals(input, expected, ServerUrl.normalize(input))
    }

    @Test
    fun aNormalizedAddressWithAPathIsItsOwnNormalForm() {
        val inputs = listOf(
            "https://host/hermes/", "host:8080//a//b/", "https://host/my%20hermes", "https://host/my hermes/?x#y",
            "https://host/%E2%9C%93/", "http://[::1]/Hermes",
        )
        for (input in inputs) {
            val once = ServerUrl.normalize(input)!!
            assertEquals(input, once, ServerUrl.normalize(once))
        }
    }

    @Test
    fun keepsHttpsAndPort() {
        assertEquals(
            "https://hermes.example.com:8443",
            ServerUrl.normalize("HTTPS://Hermes.Example.com:8443"),
        )
    }

    @Test
    fun rejectsEmptyHost() {
        assertNull(ServerUrl.normalize("http://"))
    }

    @Test
    fun dropsDefaultPorts() {
        assertEquals("http://hermes", ServerUrl.normalize("http://hermes:80"))
        assertEquals("https://hermes", ServerUrl.normalize("https://hermes:443/"))
    }

    @Test
    fun trimsWhitespaceAndRejectsBlank() {
        assertEquals("http://hermes:9119", ServerUrl.normalize("  hermes:9119  "))
        assertNull(ServerUrl.normalize("   "))
    }

    private fun covers(base: String, target: String) = ServerUrl.covers(base.toHttpUrl(), target.toHttpUrl())

    @Test
    fun aBaseWithAPathCoversItselfAndWhatIsUnderItSegmentBySegment() {
        val base = "https://host/hermes"
        assertTrue(covers(base, "https://host/hermes"))
        assertTrue(covers(base, "https://host/hermes/"))
        assertTrue(covers(base, "https://host/hermes/api/x?y=1"))
        assertTrue("host case and default port", covers(base, "https://HOST:443/hermes/api/x"))
        assertTrue("trailing slash on the base", covers("https://host/hermes/", "https://host/hermes/api/x"))
        assertTrue("nested base", covers("https://host/a/b", "https://host/a/b/api/ws"))
    }

    @Test
    fun aBaseWithAPathDoesNotCoverSiblingsPrefixesOtherCaseOrOtherOrigins() {
        val base = "https://host/hermes"
        assertFalse("sibling with the base as a prefix", covers(base, "https://host/hermes-evil"))
        assertFalse("longer first segment", covers(base, "https://host/hermesx/api"))
        assertFalse("case-sensitive", covers(base, "https://host/Hermes/api/x"))
        assertFalse("dot-dot is resolved first", covers(base, "https://host/hermes/../other"))
        assertFalse("the root", covers(base, "https://host/"))
        assertFalse("a parent of a nested base", covers("https://host/a/b", "https://host/a/c"))
        assertFalse("another port", covers(base, "https://host:8443/hermes/api"))
        assertFalse("another scheme", covers(base, "http://host/hermes/api"))
        assertFalse("another host", covers(base, "https://other/hermes/api"))
        assertFalse("userinfo is not the host", covers(base, "https://host@evil.example/hermes/api"))
    }

    @Test
    fun aRootBaseCoversEveryPathOfItsOriginAndNothingElse() {
        val base = "http://hermes:9119"
        assertTrue(covers(base, "http://hermes:9119/"))
        assertTrue(covers(base, "http://hermes:9119/api/sessions"))
        assertTrue(covers(base, "http://hermes:9119/other/deep/a.png"))
        assertTrue(covers("$base/", "http://hermes:9119/x"))
        assertFalse(covers(base, "http://hermes:9120/api"))
        assertFalse(covers(base, "https://hermes:9119/api"))
    }
}
