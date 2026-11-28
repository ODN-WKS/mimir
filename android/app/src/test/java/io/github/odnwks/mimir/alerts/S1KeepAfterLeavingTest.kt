package io.github.odnwks.mimir.alerts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * S1 (owner, 2026-11-28: "the Android app keeps disconnecting from my PC when I swipe off of the app"): Android
 * cuts the app's network about 20 s after it leaves the screen unless the link-keeping service runs, so the
 * service also runs for 10 minutes after the app leaves, with nothing working.
 */
class S1KeepAfterLeavingTest {
    private var t = 1_000_000L

    @Test fun leavingTheScreenStartsItForAnyPairedPcWithNothingWorking() {
        assertTrue(Keep.shouldStart(true, true, 0, 0, leaving = true))
        assertTrue("an older PC too: this is about the link, not its finished events", Keep.shouldStart(true, false, 0, 0, leaving = true))
        assertFalse("not paired", Keep.shouldStart(false, true, 0, 0, leaving = true))
        assertFalse("the person switched the ongoing note off", Keep.shouldStart(true, true, 0, 0, showWorking = false, leaving = true))
        assertFalse("not leaving, nothing working: as before", Keep.shouldStart(true, true, 0, 0))
    }

    @Test fun theLinkIsHeldForTenMinutesAfterLeavingThenLetGo() {
        val left = t
        val k = Keep { t }
        t += Keep.GRACE_MS + 1
        assertTrue("past the two-minute grace, still held", k.tick(true, 0, 0, leftAt = left))
        t = left + Keep.AFTER_LEAVING_MS - 1
        assertTrue(k.tick(false, 0, 0, leftAt = left))
        t = left + Keep.AFTER_LEAVING_MS
        assertFalse("ten minutes away: let go", k.tick(true, 0, 0, leftAt = left))
    }

    @Test fun leavingAgainHoldsItAgainAndOnScreenItIsNotHeld() {
        val k = Keep { t }
        t += 9 * 60_000L
        val leftAgain = t
        t += 5 * 60_000L
        assertTrue("five minutes after the second leave", k.tick(true, 0, 0, leftAt = leftAgain))
        assertFalse("back on screen (no leave counted), nothing working", k.tick(true, 0, 0, leftAt = 0))
    }

    @Test fun theNoteSaysWhatIsTrue() {
        assertEquals("Mímir is following your tasks", LinkKeepService.keepTitle(2))
        assertEquals("Mímir is staying connected to your PC", LinkKeepService.keepTitle(0))
    }
}
