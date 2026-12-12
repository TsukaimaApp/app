package app.tsukaima.data.prefs

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * What [ServerUrl.normalize] makes of a server address at the host's root, which support for addresses with a path
 * (a reverse-proxy sub-path such as `https://host/hermes`, D20) must leave exactly as it is: `scheme://host[:port]`,
 * no trailing slash (every REST, media, ticket and socket URL is built on top of it), the scheme and host lowercased,
 * a default port dropped, userinfo, query and fragment dropped, `http://` added when no scheme was typed.
 *
 * Only root addresses are pinned here: what an address with a path becomes is what D20 changes.
 */
class ServerUrlRootBaselineTest {

    @Test
    fun aRootAddressBecomesSchemeHostAndPortWithNoTrailingSlash() {
        val cases = listOf(
            "hermes" to "http://hermes",
            "localhost" to "http://localhost",
            "hermes:9119" to "http://hermes:9119",
            "10.0.0.2:9119" to "http://10.0.0.2:9119",
            "http://hermes:9119" to "http://hermes:9119",
            "http://hermes:9119/" to "http://hermes:9119",
            "https://hermes.example.com" to "https://hermes.example.com",
            "https://hermes.example.com/" to "https://hermes.example.com",
            "HTTP://HERMES:9119" to "http://hermes:9119",
            "Https://Hermes.Example.com:8443/" to "https://hermes.example.com:8443",
        )
        for ((input, expected) in cases) assertEquals(input, expected, ServerUrl.normalize(input))
    }

    @Test
    fun aRootAddressLosesItsQueryFragmentAndUserinfo() {
        val cases = listOf(
            "http://hermes:9119/?x=1" to "http://hermes:9119",
            "http://hermes:9119?x=1" to "http://hermes:9119",
            "http://hermes:9119#top" to "http://hermes:9119",
            "https://hermes.example.com/?next=%2F#f" to "https://hermes.example.com",
            "http://user:secret@hermes:9119" to "http://hermes:9119",
            "https://user@hermes.example.com/" to "https://hermes.example.com",
        )
        for ((input, expected) in cases) assertEquals(input, expected, ServerUrl.normalize(input))
    }

    @Test
    fun onlyTheSchemesOwnDefaultPortIsDropped() {
        val cases = listOf(
            "http://hermes:80" to "http://hermes",
            "https://hermes:443/" to "https://hermes",
            "https://hermes:80" to "https://hermes:80",
            "http://hermes:443" to "http://hermes:443",
            // No scheme typed: http, so 443 is not its default and stays.
            "hermes:443" to "http://hermes:443",
        )
        for ((input, expected) in cases) assertEquals(input, expected, ServerUrl.normalize(input))
    }

    @Test
    fun anIpv6RootKeepsItsBrackets() {
        assertEquals("http://[::1]:9119", ServerUrl.normalize("http://[::1]:9119/"))
        assertEquals("https://[::1]", ServerUrl.normalize("https://[::1]:443"))
    }

    @Test
    fun surroundingWhitespaceIsTrimmedBeforeTheRootIsRead() {
        assertEquals("https://hermes", ServerUrl.normalize("  https://hermes/  "))
        assertEquals("http://hermes:9119", ServerUrl.normalize("\thermes:9119\n"))
    }

    @Test
    fun whatIsNoHttpAddressIsRefused() {
        for (input in listOf("", "   ", "http://", "https://", "ftp://hermes", "http://hermes:99999", "http://hermes:0x")) {
            assertNull(input, ServerUrl.normalize(input))
        }
    }

    @Test
    fun aNormalizedRootIsItsOwnNormalForm() {
        // Settings compares the form's text, normalized, with the stored address: a stored root must read as unchanged.
        val inputs = listOf(
            "hermes", "hermes:9119", "https://Hermes.Example.com:8443/", "http://[::1]:9119", "http://user@hermes:80/?x#y",
        )
        for (input in inputs) {
            val once = ServerUrl.normalize(input)!!
            assertEquals(input, once, ServerUrl.normalize(once))
        }
    }
}
