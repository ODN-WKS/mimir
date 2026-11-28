package io.github.odnwks.mimir.alerts

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/**
 * S1 (owner, 2026-11-28: "the Android app keeps disconnecting from my PC when I swipe off of the app"): Android
 * cuts the app's network about 20 s after it leaves the screen unless the link-keeping service runs, so the
 * service also runs for 10 minutes after the app leaves, with nothing working.
 * S9: that hold does not depend on "Show Working", and has its own silent note.
 */
@RunWith(RobolectricTestRunner::class)
class S1KeepAfterLeavingTest {
    private var t = 1_000_000L

    @Test fun leavingTheScreenStartsItForAnyPairedPcWithNothingWorking() {
        assertTrue(Keep.shouldStart(true, true, 0, 0, leaving = true))
        assertTrue("an older PC too: this is about the link, not its finished events", Keep.shouldStart(true, false, 0, 0, leaving = true))
        assertFalse("not paired", Keep.shouldStart(false, true, 0, 0, leaving = true))
        assertTrue("\"Show Working\" off: leaving still holds the link (S9)", Keep.shouldStart(true, true, 0, 0, showWorking = false, leaving = true))
        assertFalse("off and not leaving: work does not start it", Keep.shouldStart(true, true, 2, 1, showWorking = false))
        assertFalse("off, leaving, not paired", Keep.shouldStart(false, true, 2, 1, showWorking = false, leaving = true))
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

    @Test fun withTheSwitchOffTheLinkIsHeldForTheTenMinutesOnly() {
        val left = t
        val k = Keep { t }
        assertTrue(k.tick(true, 0, 0, leftAt = left, showWorking = false))
        t = left + Keep.AFTER_LEAVING_MS - 1
        assertTrue(k.tick(true, 0, 0, leftAt = left, showWorking = false))
        t = left + Keep.AFTER_LEAVING_MS
        assertFalse("hold over: the switch decides, even with work going on", k.tick(true, 1, 0, leftAt = left, showWorking = false))
        assertFalse("off and on screen: no hold", Keep { t }.tick(true, 1, 0, showWorking = false))
    }

    private val app: Application get() = ApplicationProvider.getApplicationContext()

    @Test fun theHoldOnlyNoteIsSilentLowestAndOffTheLockScreen() {
        for ((on, count) in listOf(false to 0, false to 2, true to 0)) {
            val n = LinkKeepService.note(app, on, count)
            assertEquals(Notifier.HOLD, n.channelId)
            assertEquals("Mímir is staying connected to your PC", n.extras.getString(Notification.EXTRA_TITLE))
            assertEquals(Notification.VISIBILITY_SECRET, n.visibility)
        }
        val c = app.getSystemService(NotificationManager::class.java).getNotificationChannel(Notifier.HOLD)
        assertEquals(NotificationManager.IMPORTANCE_MIN, c.importance)
        assertNull(c.sound)
        assertFalse(c.canShowBadge())
        assertFalse(c.shouldVibrate())
    }

    @Test fun withTheSwitchOnAndWorkTheNoteIsAsBefore() {
        val n = LinkKeepService.note(app, true, 1)
        assertEquals(Notifier.KEEP, n.channelId)
        assertEquals("Mímir is following your tasks", n.extras.getString(Notification.EXTRA_TITLE))
    }

    @Test fun comingBackStopsTheHoldAtOnce() {
        Notifier.foreground = false
        val service = Robolectric.buildService(LinkKeepService::class.java).create()
        assertTrue(LinkKeepService.running)
        LinkKeepService.backInFront(app)
        assertNotNull(shadowOf(app).nextStoppedService)
        assertFalse("leaving again straight away starts a new one", LinkKeepService.running)
        service.destroy()
    }

    @Test fun backBeforeTheServiceCameUpItStopsItself() {
        Notifier.foreground = true
        try {
            val service = Robolectric.buildService(LinkKeepService::class.java).create()
            assertTrue(shadowOf(service.get()).isStoppedBySelf)
            service.destroy()
        } finally {
            Notifier.foreground = false
        }
    }
}
