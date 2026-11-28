package io.github.odnwks.mimir.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import io.github.odnwks.mimir.data.ExampleData
import io.github.odnwks.mimir.data.FakeStation
import io.github.odnwks.mimir.nav.Navigator
import io.github.odnwks.mimir.nav.Screen
import io.github.odnwks.mimir.ui.theme.MimirTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * S2 (owner, 2026-11-28 07:08, S25): "a hidden button between the model and the send button that should not be
 * there": in a task, a tap in the empty part of the reply box's row asked for the microphone. The chat stays built
 * under an open page, and its mic sat right there. A page takes every touch on it: nothing underneath answers.
 */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w384dp-h832dp-xxhdpi")
class S2NothingUnderAPageTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val tmp = TemporaryFolder()
    private val nav = Navigator()

    private fun settle() { compose.waitForIdle(); compose.mainClock.advanceTimeBy(700); compose.waitForIdle() }

    private fun start() {
        val engine = testEngine(tmp.newFolder(), ready = true)
        compose.setContent {
            CompositionLocalProvider(LocalPhoneEngine provides engine) {
                MimirTheme(reduceMotion = true) { AppRoot(FakeStation(ExampleData.awake().copy(pcTalks = true, chat = emptyList())), nav) }
            }
        }
        settle()
    }

    private fun asked() = shadowOf(compose.activity).lastRequestedPermission

    /** Where the chat's own buttons are, taken while the chat is on top. */
    private fun chatButtons(): Map<String, Offset> = listOf(MIC, "Attach", "Send").associateWith { label ->
        val box = compose.onNodeWithContentDescription(label, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        box.center
    }

    /** True when one of the page's own buttons covers [at]: a tap there is the page's, by rights. */
    private fun pageHasAButtonAt(at: Offset) = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.OnClick))
        .fetchSemanticsNodes().any { it.boundsInRoot.contains(at) }

    @Test fun theMicUnderAPageIsThereOnTheChatItself() {
        start()
        val mic = chatButtons().getValue(MIC)
        compose.onRoot().performTouchInput { click(mic) }; settle()
        assertNotNull("the chat's own mic did not ask for the microphone: the test below would prove nothing", asked())
    }

    @Test fun aTapOnATaskNeverReachesTheChatsMicUnderneath() {
        start()
        val mic = chatButtons().getValue(MIC)
        compose.runOnUiThread { nav.open(Screen.Task(ExampleData.TASK_ALLOW)) }; settle()
        assertEquals(Screen.Task(ExampleData.TASK_ALLOW), nav.current)
        // Every spot along the height of the chat's mic that is not one of the task's own buttons.
        val spots = (-48..48 step 8).map { Offset(mic.x, mic.y + it * 3f) }.filterNot(::pageHasAButtonAt)
        assertTrue("no empty spot to tap", spots.isNotEmpty())
        for (at in spots) { compose.onRoot().performTouchInput { click(at) }; settle() }
        assertNull("a tap on the task asked for the microphone: the chat underneath answered", asked())
        assertEquals("the task is no longer in front", Screen.Task(ExampleData.TASK_ALLOW), nav.current)
    }

    @Test fun aTapOnSettingsNeverReachesTheChatUnderneath() {
        start()
        val buttons = chatButtons()
        compose.runOnUiThread { nav.open(Screen.Settings) }; settle()
        for (at in buttons.values.filterNot(::pageHasAButtonAt)) { compose.onRoot().performTouchInput { click(at) }; settle() }
        assertNull("a tap on Settings asked for the microphone", asked())
        assertNull("a tap on Settings opened a sheet of the chat underneath", nav.sheet)
    }

    private companion object { const val MIC = "Talk instead of typing" }
}

/** S2 (owner, 2026-11-28 07:11): the line "Claude use left this week: 100% · resets in 5 d" above the chat's box is gone everywhere. */
@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w384dp-h832dp-xxhdpi")
class S2NoUseLineOnTheChatTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val tmp = TemporaryFolder()

    private fun show(turns: List<io.github.odnwks.mimir.standalone.Turn>) {
        val engine = testEngine(tmp.newFolder(), ready = true, turns = turns)
        val state = ExampleData.awake().copy(pcTalks = true, usage = io.github.odnwks.mimir.data.Usage("0%", 0, "resets in 5 d"))
        compose.setContent {
            CompositionLocalProvider(LocalPhoneEngine provides engine) { MimirTheme(reduceMotion = true) { AppRoot(FakeStation(state), Navigator()) } }
        }
        compose.waitForIdle(); compose.mainClock.advanceTimeBy(700); compose.waitForIdle()
    }

    private fun assertNoUseLine() {
        compose.onNodeWithContentDescription("Message $AI_NAME").assertExists()
        assertEquals(0, compose.onAllNodes(androidx.compose.ui.test.hasText("use left this week", substring = true, ignoreCase = true), useUnmergedTree = true).fetchSemanticsNodes().size)
        assertEquals(0, compose.onAllNodes(androidx.compose.ui.test.hasText("resets in", substring = true), useUnmergedTree = true).fetchSemanticsNodes().size)
    }

    @Test fun anEmptyChatShowsNoClaudeUseLine() { show(emptyList()); assertNoUseLine() }

    /** The chat read the line from the real link, which no test has: so the words themselves must be gone from the app. */
    @Test fun theAppNoLongerHasTheWords() {
        val main = java.io.File("src/main/java")
        assertTrue("the app's sources were not found at ${main.absolutePath}", main.isDirectory)
        val kept = main.walkTopDown().filter { it.extension == "kt" && it.readText().contains("use left this week", ignoreCase = true) }.map { it.name }.toList()
        assertEquals("the line's words are still in the app", emptyList<String>(), kept)
    }

    @Test fun aChatWithMessagesShowsNoClaudeUseLine() {
        show(listOf(io.github.odnwks.mimir.standalone.Turn(true, "A question"), io.github.odnwks.mimir.standalone.Turn(false, "An answer.")))
        assertNoUseLine()
    }
}
