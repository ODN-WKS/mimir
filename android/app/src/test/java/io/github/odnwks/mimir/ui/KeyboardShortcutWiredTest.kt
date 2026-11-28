package io.github.odnwks.mimir.ui

import io.github.odnwks.mimir.nav.Navigator
import io.github.odnwks.mimir.nav.Screen
import io.github.odnwks.mimir.ui.adaptive.Shortcut
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** PHU-15: what each keyboard shortcut does at the app's root ([navShortcut]). */
class KeyboardShortcutWiredTest {

    /** Presses [cut] on a fresh app that stands on [start]; the navigator it left, and whether it was handled. */
    private fun fire(cut: Shortcut, paired: Boolean = true, start: Screen = Screen.Chat): Pair<Boolean, Navigator> {
        val nav = Navigator(start)
        return navShortcut(cut, nav, paired) to nav
    }

    private fun goesTo(cut: Shortcut, screen: Screen, start: Screen = Screen.Chat) {
        val (handled, nav) = fire(cut, start = start)
        assertTrue("$cut is handled", handled)
        assertEquals("$cut", screen, nav.current)
    }

    private fun asksForTheBox(cut: Shortcut) {
        val (handled, nav) = fire(cut, start = Screen.Status)
        assertTrue("$cut is handled", handled)
        assertEquals(Screen.Chat, nav.current)
        assertEquals(1, nav.askTick)
    }

    private fun doesNothing(cut: Shortcut, paired: Boolean = true) {
        val (handled, nav) = fire(cut, paired, start = Screen.Status)
        assertFalse("$cut is not handled", handled)
        assertEquals(Screen.Status, nav.current)
        assertEquals(0, nav.askTick)
    }

    @Test
    fun each_shortcut_triggers_its_documented_action() {
        goesTo(Shortcut.Chat, Screen.Chat, start = Screen.Status)
        goesTo(Shortcut.Status, Screen.Status)
        goesTo(Shortcut.Updates, Screen.Updates)
        goesTo(Shortcut.Settings, Screen.Settings)
        asksForTheBox(Shortcut.AskClaude)
        asksForTheBox(Shortcut.MessageBox)
        goesTo(Shortcut.Search, Screen.AllTasks())
        goesTo(Shortcut.NextNeedsYou, Screen.NeedsYou)
    }

    /** The root doesn't act on these: the key is left for whatever is on screen. */
    @Test
    fun the_rest_are_left_alone() {
        listOf(Shortcut.Allow, Shortcut.DontAllow, Shortcut.Pause, Shortcut.Talk, Shortcut.Keys, Shortcut.Send)
            .forEach { doesNothing(it) }
    }

    @Test
    fun shortcuts_blocked_before_pairing() {
        // Before pairing, only Chat / Status / Updates / Settings are allowed.
        assertTrue(fire(Shortcut.Chat, paired = false).first)
        assertTrue(fire(Shortcut.Settings, paired = false).first)
        doesNothing(Shortcut.AskClaude, paired = false)
        doesNothing(Shortcut.Search, paired = false)
    }
}
