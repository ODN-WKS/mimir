package io.github.odnwks.mimir.ui

import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import io.github.odnwks.mimir.data.ExampleData
import io.github.odnwks.mimir.data.FakeStation
import io.github.odnwks.mimir.data.Usage
import io.github.odnwks.mimir.nav.Navigator
import io.github.odnwks.mimir.nav.Screen
import io.github.odnwks.mimir.nav.Tab
import io.github.odnwks.mimir.ui.theme.MimirTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Owner, 2026-11-28 07:07, about the weekly use line: "can we finally get rid of this everywhere please". */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w384dp-h832dp-xxhdpi")
class NoWeeklyUseAnywhereTest {
    @get:Rule val compose = createComposeRule()
    private val nav = Navigator()
    private val state = ExampleData.awake().copy(paidOn = true, usage = Usage("62%", 62, "resets in 5 d"))

    private fun assertNoUseWords() {
        compose.waitForIdle()
        for (words in listOf("use left", "use this week", "Online use on", "resets in")) {
            assertEquals(words, 0, compose.onAllNodes(hasText(words, substring = true, ignoreCase = true), useUnmergedTree = true).fetchSemanticsNodes().size)
        }
    }

    private fun open(go: () -> Unit) {
        compose.setContent { MimirTheme(reduceMotion = true) { AppRoot(FakeStation(state), nav) } }
        compose.waitForIdle()
        compose.runOnUiThread { go() }
    }

    @Test fun theSideMenuShowsNoWeeklyUse() {
        compose.setContent { MimirTheme(reduceMotion = true) { SideMenu(state, null, FakeStation(state), null, nav, MenuFold(null)) } }
        assertNoUseWords()
    }

    @Test fun statusShowsNoWeeklyUse() {
        open { nav.selectTab(Tab.Status) }
        assertNoUseWords()
    }

    @Test fun modelsShowsNoWeeklyUse() {
        open { nav.open(Screen.Models) }
        assertNoUseWords()
    }
}
