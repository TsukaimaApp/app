package app.tsukaima.ui.settings

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** [pairingEntry]'s key fallbacks: they decide what a pairing card shows and which id is approved or revoked. */
class PairingEntryTest {
    @Test
    fun idAndUsernameStandInForUserIdAndUserName() {
        val o = buildJsonObject { put("platform", "telegram"); put("id", "42"); put("username", "bob") }
        assertEquals(PairingEntry("telegram", "bob", "", "42"), pairingEntry(o))
    }

    @Test
    fun withNoNameTheUserIdIsShown() {
        val o = buildJsonObject { put("platform", "x"); put("user_id", "7") }
        assertEquals(PairingEntry("x", "7", "", "7"), pairingEntry(o))
    }

    @Test
    fun aBlankUserNameFallsThroughToNameAndTheRequestIdIsKept() {
        val o = buildJsonObject { put("platform", "x"); put("user_name", ""); put("name", "Ann"); put("request_id", "r1") }
        val entry = pairingEntry(o)!!
        assertEquals("Ann", entry.who)
        assertEquals("r1", entry.requestId)
        assertEquals("", entry.userId)
    }

    @Test
    fun aBlankOrMissingPlatformGivesNoEntry() {
        assertNull(pairingEntry(buildJsonObject { put("platform", " "); put("user_id", "7") }))
        assertNull(pairingEntry(buildJsonObject {}))
    }
}
