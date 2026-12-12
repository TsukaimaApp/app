package app.tsukaima.domain.voice

import org.junit.Assert.assertEquals
import org.junit.Test

/** The process-wide phone voice claim: the newest owner wins, the old one is told once, stale releases free nothing. */
class PhoneVoiceOwnerTest {
    private val owner = PhoneVoiceOwner()
    private val first = Any()
    private val second = Any()

    @Test fun theFirstClaimCallsNothing() {
        var calls = 0
        owner.claim(first) { calls++ }
        assertEquals(0, calls)
    }

    @Test fun aSecondOwnersClaimCallsTheFirstOwnersCallbackOnceBeforeItReturns() {
        val log = mutableListOf<String>()
        owner.claim(first) { log += "first taken over" }
        owner.claim(second) { log += "second taken over" }
        log += "second claimed"
        assertEquals(listOf("first taken over", "second claimed"), log)
    }

    @Test fun aStaleReleaseByTheOldOwnerDoesNotFreeTheNewClaim() {
        var secondTakenOver = 0
        owner.claim(first) {}
        owner.claim(second) { secondTakenOver++ }
        owner.release(first)
        owner.claim(Any()) {}
        assertEquals(1, secondTakenOver) // second still held the claim, so the third owner took it over
    }

    @Test fun aReleaseByTheHolderLetsTheNextClaimCallNothing() {
        var firstTakenOver = 0
        owner.claim(first) { firstTakenOver++ }
        owner.release(first)
        owner.claim(second) {}
        assertEquals(0, firstTakenOver)
    }

    @Test fun aReclaimByTheHolderDoesNotCallItsOwnCallback() {
        var calls = 0
        owner.claim(first) { calls++ }
        owner.claim(first) { calls++ }
        assertEquals(0, calls)
        owner.claim(second) {}
        assertEquals(1, calls) // only the latest callback of the holder, once
    }

    @Test fun aReleaseFromInsideTheTakeoverCallbackIsSafeAndKeepsTheNewClaim() {
        var thirdTookOverSecond = 0
        owner.claim(first) { owner.release(first) } // as ChatVoice.close does when it is taken over
        owner.claim(second) { thirdTookOverSecond++ }
        owner.claim(Any()) {}
        assertEquals(1, thirdTookOverSecond)
    }
}
